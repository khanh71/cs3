package com.lotusstream.sources.vsmov

import android.content.ComponentCallbacks2
import com.lagradost.cloudstream3.app
import com.lotusstream.FastHttpClient
import com.lotusstream.LoopbackHttpServer
import com.lotusstream.NguonCApi
import com.lotusstream.NguonCResolver
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.LinkedHashMap
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLong

/**
 * Dedicated loopback HTTP/1.1 Keep-Alive transport proxy for VSMOV HLS streams and external subtitles (`127.0.0.1`),
 * powered by the shared [LoopbackHttpServer].
 *
 * 1. PNG-Prefixed MPEG-TS Segments (`p*.streamvsmov.com/.../file-tiktok_N.png`):
 *    - Strips variable-length prepended PNG disguise headers (`260..637+` bytes) before the verified
 *      188-byte-stride `0x47` MPEG-TS sync boundary while keeping 100% of HLS segments and tags intact.
 * 2. WebVTT Timestamp Normalization (`/video/{uuid}/subtitle/{track}.vtt`):
 *    - Normalizes SRT comma cue timestamps (`00:00:53,916 --> 00:00:56,531`) to WebVTT dots (`00:00:53.916`)
 *      with fast `"-->"` pre-filtering, zero String round-trip on clean `.srt` payloads, true LRU byte
 *      caching, canonical upstream subtitle deduplication, and coalesced concurrent materialization.
 */
object VSMOVStreamProxy : FastHttpClient.MemoryTrimmable {

    private const val PLAYLIST_TTL_MS = 3 * 60 * 60 * 1000L
    private const val SUBTITLE_TTL_MS = 60 * 60 * 1000L
    private const val CLEANUP_INTERVAL_MS = 30_000L
    private const val MAX_STORED_PLAYLISTS = 48
    private const val MAX_STORED_SUBTITLES = 64
    private const val MAX_CACHED_SUBTITLE_BYTES = 6L * 1024 * 1024
    private const val MAX_HEADER_SCAN_BYTES = 32 * 1024
    private const val INITIAL_PEEK_CHUNK_BYTES = 4096
    private const val TS_PACKET_SIZE = 188
    private const val TS_SYNC_BYTE: Byte = 0x47
    private const val PROXY_MAX_WORKER_THREADS = 20
    private const val PROXY_QUEUE_CAPACITY = 256
    private val PREFERRED_PORTS = intArrayOf(43841, 43842, 43843, 43844)

    private val URI_ATTR_REGEX = Regex("""URI="([^"]+)"""")
    private val VTT_TIMING_LINE_REGEX = Regex(
        """^(\s*)((?:\d{1,2}:)?\d{2}:\d{2})[,.](\d{1,3})(\s*-->\s*)((?:\d{1,2}:)?\d{2}:\d{2})[,.](\d{1,3})(.*)$"""
    )

    private class StoredPlaylist(
        val contentBytes: ByteArray,
        val segments: List<String>,
        val segmentOffsets: AtomicIntegerArray,
        val referer: String,
        val origin: String,
        val userAgent: String,
        @Volatile var lastAccessedAtMs: Long = System.currentTimeMillis(),
    ) {
        fun touch() {
            lastAccessedAtMs = System.currentTimeMillis()
        }
    }

    private class StoredSubtitle(
        val targetUrl: String,
        val canonicalKey: String,
        val referer: String,
        val origin: String,
        val userAgent: String,
        val isSrt: Boolean,
        @Volatile var cachedBytes: ByteArray? = null,
        @Volatile var lastAccessedAtMs: Long = System.currentTimeMillis(),
    ) {
        fun touch() {
            lastAccessedAtMs = System.currentTimeMillis()
        }
    }

    private val playlists = ConcurrentHashMap<String, StoredPlaylist>()
    private val subPlaylistIds = ConcurrentHashMap<String, String>()
    // Fixed 16-way striped locks: Android API 21 safe (zero `computeIfAbsent` / `java.util.function.Function`)
    // and zero orphaned lock retention on failed sub-playlist requests.
    private val subPlaylistStripedLocks = Array(16) { Any() }
    private val subtitles = ConcurrentHashMap<String, StoredSubtitle>()

    private fun subPlaylistLockFor(key: String): Any =
        subPlaylistStripedLocks[(key.hashCode() and 0x7FFF_FFFF) and 15]
    private val subtitleUrlToId = ConcurrentHashMap<String, String>()
    private val subtitleByteCacheLock = Any()
    private val subtitleByteLru = LinkedHashMap<String, Int>(32, 0.75f, true)
    private var totalCachedSubtitleBytes = 0L
    private val lastCleanupAtMs = AtomicLong(0L)

    private val server = LoopbackHttpServer(
        threadNamePrefix = "vsmov-hls-proxy",
        maxWorkerThreads = PROXY_MAX_WORKER_THREADS,
        queueCapacity = PROXY_QUEUE_CAPACITY,
        handler = ::dispatchRequest,
    )

    private val proxyClientLock = Any()

    @Volatile
    private var lastBaseClientRef: OkHttpClient? = null

    @Volatile
    private var cachedProxyClient: OkHttpClient? = null

    @Volatile
    internal var customClientOverride: OkHttpClient? = null

    private fun getProxyClient(): OkHttpClient {
        customClientOverride?.let { return it }
        val currentBase = runCatching { app.baseClient }.getOrNull()
        val existing = cachedProxyClient
        if (existing != null && !existing.dispatcher.executorService.isShutdown && currentBase === lastBaseClientRef) {
            return existing
        }
        synchronized(proxyClientLock) {
            val recheck = cachedProxyClient
            if (recheck != null && !recheck.dispatcher.executorService.isShutdown && currentBase === lastBaseClientRef) {
                return recheck
            }
            val dispatcher = FastHttpClient.newDaemonDispatcher(
                threadNamePrefix = "vsmov-hls-http",
                maxGlobalRequests = 64,
                maxPerHostRequests = 24,
            )
            val builder = currentBase?.newBuilder() ?: OkHttpClient.Builder()
            val built = builder
                .cache(null)
                .dispatcher(dispatcher)
                .followRedirects(true)
                .followSslRedirects(true)
                .retryOnConnectionFailure(true)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build()
            lastBaseClientRef = currentBase
            cachedProxyClient = built
            return built
        }
    }

    fun start(): Int = runCatching { ensureStarted() }.getOrDefault(-1)

    override fun onTrimMemory(level: Int) {
        when (FastHttpClient.classifyTrimMemory(level)) {
            FastHttpClient.TrimAction.CLEAR_ALL -> {
                trimPlaylistsToMax(keepCount = 2)
                clearCachedSubtitleBytes()
            }
            FastHttpClient.TrimAction.TRIM_PARTIAL -> {
                trimPlaylistsToMax(keepCount = 6)
                trimSubtitleByteCacheTo(MAX_CACHED_SUBTITLE_BYTES / 4)
            }
            FastHttpClient.TrimAction.PURGE_EXPIRED -> cleanupExpired(force = true)
            FastHttpClient.TrimAction.NONE -> {}
        }
    }

    private fun trimPlaylistsToMax(keepCount: Int) {
        cleanupExpired(force = true)
        val safeKeep = keepCount.coerceAtLeast(0)
        while (playlists.size > safeKeep) {
            val oldestKey = playlists.entries.minByOrNull { it.value.lastAccessedAtMs }?.key ?: break
            if (playlists.remove(oldestKey) == null) break
        }
        val subPlIter = subPlaylistIds.entries.iterator()
        while (subPlIter.hasNext()) {
            if (!playlists.containsKey(subPlIter.next().value)) {
                subPlIter.remove()
            }
        }
    }

    private fun clearCachedSubtitleBytes() {
        synchronized(subtitleByteCacheLock) {
            for (subId in subtitleByteLru.keys) {
                subtitles[subId]?.cachedBytes = null
            }
            subtitleByteLru.clear()
            totalCachedSubtitleBytes = 0L
        }
    }

    private fun trimSubtitleByteCacheTo(maxBytes: Long) {
        synchronized(subtitleByteCacheLock) {
            val iter = subtitleByteLru.entries.iterator()
            while (totalCachedSubtitleBytes > maxBytes && iter.hasNext()) {
                val eldest = iter.next()
                totalCachedSubtitleBytes = (totalCachedSubtitleBytes - eldest.value).coerceAtLeast(0L)
                subtitles[eldest.key]?.cachedBytes = null
                iter.remove()
            }
        }
    }

    fun stop() {
        FastHttpClient.unregisterTrimmable(this)
        server.stop()
        val oldClient: OkHttpClient?
        synchronized(proxyClientLock) {
            oldClient = cachedProxyClient
            cachedProxyClient = null
            lastBaseClientRef = null
        }
        if (oldClient != null && oldClient !== customClientOverride) {
            runCatching { oldClient.dispatcher.cancelAll() }
            runCatching { oldClient.dispatcher.executorService.shutdown() }
        }
        playlists.clear()
        subPlaylistIds.clear()
        subtitles.clear()
        subtitleUrlToId.clear()
        synchronized(subtitleByteCacheLock) {
            subtitleByteLru.clear()
            totalCachedSubtitleBytes = 0L
        }
    }

    private fun ensureStarted(): Int {
        FastHttpClient.registerTrimmable(this)
        return server.ensureStarted(PREFERRED_PORTS)
    }

    /**
     * Resolves a subtitle URL (either direct HTTPS or `http://127.0.0.1:<port>/sub/<id>.<ext>`)
     * to its canonical upstream subtitle key so cross-server subtitle deduplication works identically
     * in both local-proxy and casting modes.
     */
    internal fun canonicalSubtitleKey(urlOrProxyUrl: String): String {
        val trimmed = urlOrProxyUrl.trim()
        if (trimmed.startsWith("http://127.0.0.1:", ignoreCase = true)) {
            val subIdx = trimmed.indexOf("/sub/")
            if (subIdx > 0) {
                val fileName = trimmed.substring(subIdx + 5).substringBefore('?').substringBefore('#')
                val id = fileName.substringBefore('.')
                subtitles[id]?.let { return it.canonicalKey }
            }
        }
        return normalizeSubtitleUpstreamKey(trimmed)
    }

    private fun normalizeSubtitleUpstreamKey(rawUrl: String): String {
        return rawUrl.trim().substringBefore('#').lowercase(Locale.ROOT)
    }

    /**
     * Registers an HLS playlist without altering or removing any HLS tags, cues, or segments,
     * pre-encoding the rewritten UTF-8 manifest once into [StoredPlaylist.contentBytes].
     */
    fun registerPlaylist(
        rawM3u8: String,
        basePlaylistUrl: String,
        referer: String,
        userAgent: String = NguonCApi.USER_AGENT,
    ): String {
        val localPort = ensureStarted()
        cleanupExpired(force = false)

        val id = UUID.randomUUID().toString().replace("-", "")
        val baseHttpUrl = basePlaylistUrl.toHttpUrlOrNull()
        val baseUri = if (baseHttpUrl == null) runCatching { URI(basePlaylistUrl) }.getOrNull() else null
        val effectiveUa = userAgent.ifBlank { NguonCApi.USER_AGENT }
        val origin = NguonCResolver.extractOrigin(referer)
            ?: NguonCResolver.extractOrigin(basePlaylistUrl)
            ?: ""

        val segments = ArrayList<String>(256)
        val out = StringBuilder(rawM3u8.length + 1024)
        var expectVariantStream = false
        var firstLine = true

        for (line in rawM3u8.lineSequence()) {
            if (!firstLine) out.append('\n')
            firstLine = false

            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> out.append(line)
                trimmed.startsWith("#") -> {
                    if (trimmed.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                        expectVariantStream = true
                    }
                    val isSubPlaylistTag = trimmed.startsWith("#EXT-X-MEDIA", ignoreCase = true) ||
                        trimmed.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true)

                    if (trimmed.contains("URI=\"")) {
                        val rewrittenTag = URI_ATTR_REGEX.replace(line) { match ->
                            val rawUri = match.groupValues[1]
                            val absUri = resolveUrl(baseHttpUrl, baseUri, rawUri)
                            val encUrl = URLEncoder.encode(absUri, "UTF-8")
                            val route = if (isSubPlaylistTag || isM3u8Path(absUri)) {
                                "http://127.0.0.1:$localPort/sub.m3u8?id=$id&u=$encUrl"
                            } else {
                                "http://127.0.0.1:$localPort/asset?id=$id&u=$encUrl"
                            }
                            "URI=\"$route\""
                        }
                        out.append(rewrittenTag)
                    } else {
                        out.append(line)
                    }
                }
                else -> {
                    val isVariant = expectVariantStream || isM3u8Path(trimmed)
                    expectVariantStream = false
                    val absUrl = resolveUrl(baseHttpUrl, baseUri, trimmed)
                    if (isVariant) {
                        val encUrl = URLEncoder.encode(absUrl, "UTF-8")
                        out.append("http://127.0.0.1:").append(localPort)
                            .append("/sub.m3u8?id=").append(id).append("&u=").append(encUrl)
                    } else {
                        val segIdx = segments.size
                        segments.add(absUrl)
                        out.append("http://127.0.0.1:").append(localPort)
                            .append("/seg/").append(id).append('/').append(segIdx).append(".ts")
                    }
                }
            }
        }

        val offsets = AtomicIntegerArray(segments.size).apply {
            for (i in 0 until segments.size) {
                set(i, -1)
            }
        }
        playlists[id] = StoredPlaylist(
            contentBytes = out.toString().toByteArray(StandardCharsets.UTF_8),
            segments = segments,
            segmentOffsets = offsets,
            referer = referer,
            origin = origin,
            userAgent = effectiveUa,
        )
        return "http://127.0.0.1:$localPort/pl.m3u8?id=$id"
    }

    /**
     * Registers an external subtitle URL (`.vtt` or `.srt`), deduplicated by canonical upstream URL
     * without scanning all 4 expiry maps on every batch subtitle registration.
     */
    fun registerSubtitle(
        targetUrl: String,
        referer: String,
        userAgent: String = NguonCApi.USER_AGENT,
    ): String {
        val localPort = runCatching { ensureStarted() }.getOrDefault(-1)
        if (localPort <= 0) return targetUrl

        val cleanPath = targetUrl.substringBefore('?').substringBefore('#')
        val isSrt = cleanPath.endsWith(".srt", ignoreCase = true)
        val ext = if (isSrt) "srt" else "vtt"
        val canonicalKey = normalizeSubtitleUpstreamKey(targetUrl)

        subtitleUrlToId[canonicalKey]?.let { existingId ->
            val existing = subtitles[existingId]
            if (existing != null) {
                existing.touch()
                return "http://127.0.0.1:$localPort/sub/$existingId.$ext"
            } else {
                subtitleUrlToId.remove(canonicalKey, existingId)
            }
        }

        if (subtitles.size >= MAX_STORED_SUBTITLES) {
            cleanupExpired(force = false)
        }

        val id = UUID.randomUUID().toString().replace("-", "")
        val origin = NguonCResolver.extractOrigin(referer)
            ?: NguonCResolver.extractOrigin(targetUrl)
            ?: ""
        val created = StoredSubtitle(
            targetUrl = targetUrl,
            canonicalKey = canonicalKey,
            referer = referer,
            origin = origin,
            userAgent = userAgent.ifBlank { NguonCApi.USER_AGENT },
            isSrt = isSrt,
        )
        subtitles[id] = created
        val winnerId = subtitleUrlToId.putIfAbsent(canonicalKey, id)
        if (winnerId != null && winnerId != id) {
            val winner = subtitles[winnerId]
            if (winner != null) {
                subtitles.remove(id, created)
                winner.touch()
                return "http://127.0.0.1:$localPort/sub/$winnerId.$ext"
            }
            subtitleUrlToId[canonicalKey] = id
        }
        return "http://127.0.0.1:$localPort/sub/$id.$ext"
    }

    internal fun findMpegTsSyncOffset(buf: ByteArray, length: Int): Int {
        if (length <= 0) return 0
        if (isMpegTsSyncAt(buf, length, 0)) return 0

        var scanStart = 0
        if (length >= 20 &&
            buf[0] == 0x89.toByte() &&
            buf[1] == 0x50.toByte() &&
            buf[2] == 0x4E.toByte() &&
            buf[3] == 0x47.toByte() &&
            buf[4] == 0x0D.toByte() &&
            buf[5] == 0x0A.toByte() &&
            buf[6] == 0x1A.toByte() &&
            buf[7] == 0x0A.toByte()
        ) {
            var pos = 8
            while (pos + 12 <= length) {
                val chunkLen = ((buf[pos].toInt() and 0xFF) shl 24) or
                    ((buf[pos + 1].toInt() and 0xFF) shl 16) or
                    ((buf[pos + 2].toInt() and 0xFF) shl 8) or
                    (buf[pos + 3].toInt() and 0xFF)
                if (chunkLen < 0 || pos + 12L + chunkLen > length.toLong()) break
                val isIend = buf[pos + 4] == 0x49.toByte() &&
                    buf[pos + 5] == 0x45.toByte() &&
                    buf[pos + 6] == 0x4E.toByte() &&
                    buf[pos + 7] == 0x44.toByte()
                pos += 12 + chunkLen
                if (isIend) {
                    scanStart = pos
                    break
                }
            }
        }

        val maxCandidate = (length - TS_PACKET_SIZE).coerceAtLeast(scanStart)
        for (candidate in scanStart..maxCandidate) {
            if (buf[candidate] == TS_SYNC_BYTE && isMpegTsSyncAt(buf, length, candidate)) {
                return candidate
            }
        }
        return 0
    }

    private fun tryFindMpegTsSyncOffsetIncremental(buf: ByteArray, length: Int, isEof: Boolean): Int {
        if (length <= 0) return if (isEof) 0 else -1
        if (buf[0] == TS_SYNC_BYTE) {
            if (length >= 2 * TS_PACKET_SIZE + 1 && isMpegTsSyncAt(buf, length, 0)) return 0
            if (isEof && isMpegTsSyncAt(buf, length, 0)) return 0
        }

        var scanStart = 0
        val isPng = length >= 8 &&
            buf[0] == 0x89.toByte() &&
            buf[1] == 0x50.toByte() &&
            buf[2] == 0x4E.toByte() &&
            buf[3] == 0x47.toByte() &&
            buf[4] == 0x0D.toByte() &&
            buf[5] == 0x0A.toByte() &&
            buf[6] == 0x1A.toByte() &&
            buf[7] == 0x0A.toByte()

        if (isPng) {
            if (length < 20 && !isEof) return -1
            var pos = 8
            var sawIend = false
            while (pos + 12 <= length) {
                val chunkLen = ((buf[pos].toInt() and 0xFF) shl 24) or
                    ((buf[pos + 1].toInt() and 0xFF) shl 16) or
                    ((buf[pos + 2].toInt() and 0xFF) shl 8) or
                    (buf[pos + 3].toInt() and 0xFF)
                if (chunkLen < 0) break
                if (pos + 12L + chunkLen > length.toLong()) {
                    if (!isEof && length < MAX_HEADER_SCAN_BYTES) return -1
                    break
                }
                val isIend = buf[pos + 4] == 0x49.toByte() &&
                    buf[pos + 5] == 0x45.toByte() &&
                    buf[pos + 6] == 0x4E.toByte() &&
                    buf[pos + 7] == 0x44.toByte()
                pos += 12 + chunkLen
                if (isIend) {
                    sawIend = true
                    scanStart = pos
                    break
                }
            }
            if (!sawIend && !isEof && length < MAX_HEADER_SCAN_BYTES) return -1
        }

        val minNeededTrailing = if (isEof) TS_PACKET_SIZE else (2 * TS_PACKET_SIZE + 1)
        if (length - scanStart < minNeededTrailing) {
            return if (isEof || length >= MAX_HEADER_SCAN_BYTES) findMpegTsSyncOffset(buf, length) else -1
        }

        val maxCandidate = length - minNeededTrailing
        for (candidate in scanStart..maxCandidate) {
            if (buf[candidate] == TS_SYNC_BYTE && isMpegTsSyncAt(buf, length, candidate)) {
                return candidate
            }
        }
        return if (isEof || length >= MAX_HEADER_SCAN_BYTES) findMpegTsSyncOffset(buf, length) else -1
    }

    private fun isMpegTsSyncAt(buf: ByteArray, length: Int, offset: Int): Boolean {
        if (offset < 0 || offset >= length || buf[offset] != TS_SYNC_BYTE) return false
        val remaining = length - offset
        val availablePackets = remaining / TS_PACKET_SIZE
        if (availablePackets <= 1) {
            return remaining == TS_PACKET_SIZE
        }
        val requiredSyncs = minOf(5, availablePackets)
        for (k in 1 until requiredSyncs) {
            if (buf[offset + k * TS_PACKET_SIZE] != TS_SYNC_BYTE) {
                return false
            }
        }
        return true
    }

    /**
     * Normalizes WebVTT text without full-string `.replace().split()` allocations, checking
     * `line.contains("-->")` before invoking [VTT_TIMING_LINE_REGEX].
     */
    internal fun normalizeToWebVtt(rawText: String): String {
        val stripped = rawText.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (stripped.isEmpty()) return "WEBVTT\n\n"

        val sb = StringBuilder(stripped.length + 16)
        var lineIndex = 0
        var hasWebVttHeader = false

        for (line in stripped.lineSequence()) {
            if (lineIndex == 0) {
                hasWebVttHeader = line.trim().startsWith("WEBVTT", ignoreCase = true)
                if (!hasWebVttHeader) {
                    sb.append("WEBVTT\n\n")
                }
            } else {
                sb.append('\n')
            }

            if (line.contains("-->")) {
                val match = VTT_TIMING_LINE_REGEX.matchEntire(line)
                if (match != null) {
                    val lead = match.groupValues[1]
                    val startHms = match.groupValues[2]
                    val startMs = match.groupValues[3].padEnd(3, '0').take(3)
                    val arrow = match.groupValues[4]
                    val endHms = match.groupValues[5]
                    val endMs = match.groupValues[6].padEnd(3, '0').take(3)
                    val tail = match.groupValues[7]
                    sb.append(lead)
                        .append(startHms).append('.').append(startMs)
                        .append(arrow)
                        .append(endHms).append('.').append(endMs)
                        .append(tail)
                } else {
                    sb.append(line)
                }
            } else if (lineIndex == 0 && hasWebVttHeader && !line.startsWith("WEBVTT")) {
                val trimmedFirst = line.trimStart()
                sb.append("WEBVTT").append(trimmedFirst.substring(6))
            } else {
                sb.append(line)
            }
            lineIndex++
        }
        return sb.toString()
    }

    private fun stripUtf8BomBytesFast(rawBytes: ByteArray): ByteArray {
        return if (rawBytes.size >= 3 &&
            rawBytes[0] == 0xEF.toByte() &&
            rawBytes[1] == 0xBB.toByte() &&
            rawBytes[2] == 0xBF.toByte()
        ) {
            rawBytes.copyOfRange(3, rawBytes.size)
        } else {
            rawBytes
        }
    }

    private fun resolveUrl(baseHttpUrl: HttpUrl?, baseUri: URI?, raw: String): String {
        if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            return raw
        }
        baseHttpUrl?.resolve(raw)?.toString()?.let { return it }
        return runCatching { baseUri?.resolve(raw)?.toString() }.getOrNull() ?: raw
    }

    private fun isM3u8Path(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#')
        return clean.endsWith(".m3u8", ignoreCase = true)
    }

    private fun cleanupExpired(force: Boolean) {
        val now = System.currentTimeMillis()
        val overCapacity = playlists.size > MAX_STORED_PLAYLISTS || subtitles.size > MAX_STORED_SUBTITLES
        if (!force && !overCapacity) {
            val prev = lastCleanupAtMs.get()
            if (now - prev < CLEANUP_INTERVAL_MS || !lastCleanupAtMs.compareAndSet(prev, now)) {
                return
            }
        } else {
            lastCleanupAtMs.set(now)
        }

        val plCutoff = now - PLAYLIST_TTL_MS
        val plIter = playlists.entries.iterator()
        while (plIter.hasNext()) {
            if (plIter.next().value.lastAccessedAtMs < plCutoff) {
                plIter.remove()
            }
        }
        while (playlists.size > MAX_STORED_PLAYLISTS) {
            val oldestKey = playlists.entries.minByOrNull { it.value.lastAccessedAtMs }?.key ?: break
            if (playlists.remove(oldestKey) == null) break
        }
        val subPlIter = subPlaylistIds.entries.iterator()
        while (subPlIter.hasNext()) {
            val entry = subPlIter.next()
            if (!playlists.containsKey(entry.value)) {
                subPlIter.remove()
            }
        }

        val subCutoff = now - SUBTITLE_TTL_MS
        val subIter = subtitles.entries.iterator()
        while (subIter.hasNext()) {
            val entry = subIter.next()
            if (entry.value.lastAccessedAtMs < subCutoff) {
                evictSubtitleBytes(entry.key)
                subIter.remove()
            }
        }
        while (subtitles.size > MAX_STORED_SUBTITLES) {
            val oldestKey = subtitles.entries.minByOrNull { it.value.lastAccessedAtMs }?.key ?: break
            evictSubtitleBytes(oldestKey)
            if (subtitles.remove(oldestKey) == null) break
        }
        val mapIter = subtitleUrlToId.entries.iterator()
        while (mapIter.hasNext()) {
            if (!subtitles.containsKey(mapIter.next().value)) {
                mapIter.remove()
            }
        }
    }

    private fun touchSubtitleBytesLru(subId: String) {
        synchronized(subtitleByteCacheLock) {
            // LinkedHashMap(..., accessOrder = true): get() promotes subId to most-recently-used
            subtitleByteLru[subId]
        }
    }

    private fun cacheSubtitleBytes(subId: String, entry: StoredSubtitle, bytes: ByteArray) {
        if (bytes.size > 2 * 1024 * 1024) return
        synchronized(subtitleByteCacheLock) {
            subtitleByteLru.remove(subId)?.let { totalCachedSubtitleBytes -= it }
            entry.cachedBytes = bytes
            subtitleByteLru[subId] = bytes.size
            totalCachedSubtitleBytes += bytes.size
            val iter = subtitleByteLru.entries.iterator()
            while (totalCachedSubtitleBytes > MAX_CACHED_SUBTITLE_BYTES && iter.hasNext()) {
                val eldest = iter.next()
                if (eldest.key == subId) continue
                totalCachedSubtitleBytes -= eldest.value
                subtitles[eldest.key]?.cachedBytes = null
                iter.remove()
            }
        }
    }

    private fun evictSubtitleBytes(subId: String) {
        synchronized(subtitleByteCacheLock) {
            subtitleByteLru.remove(subId)?.let { totalCachedSubtitleBytes -= it }
            subtitles[subId]?.cachedBytes = null
        }
    }

    private fun dispatchRequest(
        req: LoopbackHttpServer.HttpRequestHead,
        output: OutputStream,
        keepAlive: Boolean,
    ): Boolean {
        val headOnly = req.isHead
        val path = req.path
        val query = req.query

        return when {
            path == "/pl.m3u8" -> handlePlaylistRequest(output, query, headOnly, keepAlive)
            path.startsWith("/seg/") -> handleIndexedSegmentRequest(output, path, req.headers, headOnly, keepAlive)
            path == "/sub.m3u8" -> handleSubPlaylistRequest(output, query, headOnly, keepAlive)
            path == "/asset" -> handleAssetRequest(output, query, req.headers, headOnly, keepAlive)
            path.startsWith("/sub/") -> handleSubtitleRequest(output, path, headOnly, keepAlive)
            else -> LoopbackHttpServer.writeSimpleStatus(output, 404, "Not Found", headOnly, keepAlive, "Not found")
        }
    }

    private fun handlePlaylistRequest(
        output: OutputStream,
        query: String,
        headOnly: Boolean,
        keepAlive: Boolean,
    ): Boolean {
        val id = LoopbackHttpServer.parseQuery(query)["id"].orEmpty()
        val entry = playlists[id]
            ?: return LoopbackHttpServer.writeSimpleStatus(output, 404, "Not Found", headOnly, keepAlive, "Playlist not found")
        entry.touch()
        return LoopbackHttpServer.writeBytesResponse(
            output = output,
            code = 200,
            reason = "OK",
            contentType = "application/vnd.apple.mpegurl",
            body = entry.contentBytes,
            headOnly = headOnly,
            keepAlive = keepAlive,
        )
    }

    private class UpstreamHttpException(val code: Int, message: String) : IOException(message)

    private fun handleSubPlaylistRequest(
        output: OutputStream,
        query: String,
        headOnly: Boolean,
        keepAlive: Boolean,
    ): Boolean {
        val params = LoopbackHttpServer.parseQuery(query)
        val parentId = params["id"].orEmpty()
        val targetUrl = params["u"].orEmpty()
        if (!targetUrl.startsWith("http://", ignoreCase = true) && !targetUrl.startsWith("https://", ignoreCase = true)) {
            return LoopbackHttpServer.writeSimpleStatus(output, 400, "Bad Request", headOnly, keepAlive, "Invalid sub-playlist URL")
        }

        val parent = playlists[parentId]
        parent?.touch()
        val subCacheKey = "$parentId|$targetUrl"

        subPlaylistIds[subCacheKey]?.let { existingChildId ->
            val existingChild = playlists[existingChildId]
            if (existingChild != null) {
                existingChild.touch()
                return LoopbackHttpServer.writeBytesResponse(output, 200, "OK", "application/vnd.apple.mpegurl", existingChild.contentBytes, headOnly, keepAlive)
            } else {
                subPlaylistIds.remove(subCacheKey, existingChildId)
            }
        }

        val keyLock = subPlaylistLockFor(subCacheKey)
        val materializedResult: Result<ByteArray> = synchronized(keyLock) {
            subPlaylistIds[subCacheKey]?.let { existingChildId ->
                playlists[existingChildId]?.let { existingChild ->
                    existingChild.touch()
                    return@synchronized Result.success(existingChild.contentBytes)
                }
            }

            val referer = parent?.referer.orEmpty()
            val origin = parent?.origin ?: NguonCResolver.extractOrigin(targetUrl).orEmpty()
            val ua = parent?.userAgent ?: NguonCApi.USER_AGENT

            val reqBuilder = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", ua)
                .get()
            if (referer.isNotBlank()) reqBuilder.header("Referer", referer)
            if (origin.isNotBlank()) reqBuilder.header("Origin", origin)

            getProxyClient().newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@synchronized Result.failure(UpstreamHttpException(resp.code, "Upstream playlist error"))
                }
                val plainM3u8 = (resp.body as ResponseBody?)?.string()?.trimStart('\uFEFF', ' ', '\t', '\r', '\n').orEmpty()
                if (!plainM3u8.startsWith("#EXTM3U", ignoreCase = true)) {
                    return@synchronized Result.failure(UpstreamHttpException(502, "Invalid upstream M3U8"))
                }

                val effectiveBaseUrl = resp.request.url.toString().ifBlank { targetUrl }
                val childProxyUrl = registerPlaylist(
                    rawM3u8 = plainM3u8,
                    basePlaylistUrl = effectiveBaseUrl,
                    referer = referer,
                    userAgent = ua,
                )
                val childId = LoopbackHttpServer.parseQuery(childProxyUrl.substringAfter('?', ""))["id"].orEmpty()
                if (childId.isNotEmpty()) {
                    subPlaylistIds[subCacheKey] = childId
                }
                val bytes = playlists[childId]?.contentBytes ?: plainM3u8.toByteArray(StandardCharsets.UTF_8)
                Result.success(bytes)
            }
        }

        return materializedResult.fold(
            onSuccess = { bytes ->
                LoopbackHttpServer.writeBytesResponse(output, 200, "OK", "application/vnd.apple.mpegurl", bytes, headOnly, keepAlive)
            },
            onFailure = { err ->
                val code = (err as? UpstreamHttpException)?.code ?: 502
                LoopbackHttpServer.writeSimpleStatus(output, code, if (code == 502) "Bad Gateway" else "Upstream Error", headOnly, keepAlive, err.message ?: "Upstream error")
            },
        )
    }

    private fun handleIndexedSegmentRequest(
        output: OutputStream,
        path: String,
        clientHeaders: Map<String, String>,
        headOnly: Boolean,
        keepAlive: Boolean,
    ): Boolean {
        val rest = path.removePrefix("/seg/")
        val slashIdx = rest.indexOf('/')
        if (slashIdx <= 0) {
            return LoopbackHttpServer.writeSimpleStatus(output, 400, "Bad Request", headOnly, keepAlive, "Malformed segment path")
        }
        val id = rest.substring(0, slashIdx)
        val idxStr = rest.substring(slashIdx + 1).removeSuffix(".ts")
        val segIndex = idxStr.toIntOrNull()
        val entry = playlists[id]
        if (entry == null || segIndex == null || segIndex !in entry.segments.indices) {
            return LoopbackHttpServer.writeSimpleStatus(output, 404, "Not Found", headOnly, keepAlive, "Segment not found")
        }
        entry.touch()
        return streamStrippedMpegTsSegment(
            output = output,
            entry = entry,
            segIndex = segIndex,
            clientHeaders = clientHeaders,
            headOnly = headOnly,
            keepAlive = keepAlive,
        )
    }

    private fun streamStrippedMpegTsSegment(
        output: OutputStream,
        entry: StoredPlaylist,
        segIndex: Int,
        clientHeaders: Map<String, String>,
        headOnly: Boolean,
        keepAlive: Boolean,
    ): Boolean {
        val targetUrl = entry.segments[segIndex]
        if (!targetUrl.startsWith("http://", ignoreCase = true) && !targetUrl.startsWith("https://", ignoreCase = true)) {
            return LoopbackHttpServer.writeSimpleStatus(output, 400, "Bad Request", headOnly, keepAlive, "Invalid segment URL")
        }

        val clientRange = LoopbackHttpServer.parseByteRange(clientHeaders["range"])
        val knownOffset = entry.segmentOffsets.get(segIndex)
        var activeCall: Call? = null
        var activeResp: Response? = null

        try {
            if (headOnly) {
                val headReqBuilder = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", entry.userAgent)
                    .header("Accept-Encoding", "identity")
                    .head()
                if (entry.referer.isNotBlank()) headReqBuilder.header("Referer", entry.referer)
                if (entry.origin.isNotBlank()) headReqBuilder.header("Origin", entry.origin)

                val headCall = getProxyClient().newCall(headReqBuilder.build())
                activeCall = headCall
                headCall.execute().use { headResp ->
                    if (!headResp.isSuccessful && headResp.code != 206) {
                        return LoopbackHttpServer.writeBytesResponse(output, headResp.code, "Upstream Error", "text/plain; charset=utf-8", ByteArray(0), headOnly = true, keepAlive = keepAlive)
                    }
                    val upLen = headResp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val strippedLen = if (knownOffset >= 0 && upLen > knownOffset) upLen - knownOffset else -1L
                    val usedKa = if (clientRange != null && strippedLen > 0L) {
                        if (clientRange.start >= strippedLen) {
                            LoopbackHttpServer.writeResponseHeaders(output, 416, "Range Not Satisfiable", "text/plain; charset=utf-8", 0L, keepAlive, headOnly = true, contentRange = "bytes */$strippedLen")
                        } else {
                            val endInc = (clientRange.endInclusive ?: (strippedLen - 1L)).coerceAtMost(strippedLen - 1L)
                            val sliceLen = (endInc - clientRange.start + 1L).coerceAtLeast(0L)
                            LoopbackHttpServer.writeResponseHeaders(output, 206, "Partial Content", "video/mp2t", sliceLen, keepAlive, headOnly = true, contentRange = "bytes ${clientRange.start}-$endInc/$strippedLen")
                        }
                    } else {
                        LoopbackHttpServer.writeResponseHeaders(output, 200, "OK", "video/mp2t", strippedLen, keepAlive, headOnly = true)
                    }
                    output.flush()
                    return usedKa
                }
            }

            val forwardUpstreamRange = clientRange != null && knownOffset >= 0
            var attempt = 0
            var lastError: IOException? = null
            while (attempt < 2) {
                attempt++
                val reqBuilder = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", entry.userAgent)
                    .header("Accept-Encoding", "identity")
                if (entry.referer.isNotBlank()) reqBuilder.header("Referer", entry.referer)
                if (entry.origin.isNotBlank()) reqBuilder.header("Origin", entry.origin)

                if (forwardUpstreamRange) {
                    val upStart = clientRange.start + knownOffset
                    val upEnd = clientRange.endInclusive?.plus(knownOffset)
                    val rangeVal = if (upEnd != null) "bytes=$upStart-$upEnd" else "bytes=$upStart-"
                    reqBuilder.header("Range", rangeVal)
                }

                reqBuilder.get()
                val call = getProxyClient().newCall(reqBuilder.build())
                activeCall = call
                try {
                    val resp = call.execute()
                    if (resp.code in 502..504 && attempt < 2) {
                        resp.close()
                        Thread.sleep(150)
                        continue
                    }
                    activeResp = resp
                    break
                } catch (ioe: IOException) {
                    call.cancel()
                    lastError = ioe
                    if (attempt < 2) {
                        Thread.sleep(150)
                    }
                }
            }

            val resp = activeResp
                ?: return LoopbackHttpServer.writeSimpleStatus(output, 502, "Bad Gateway", false, keepAlive, lastError?.message ?: "Upstream unreachable")
            if (!resp.isSuccessful && resp.code != 206) {
                return LoopbackHttpServer.writeSimpleStatus(output, resp.code, "Upstream Error", false, keepAlive, "Upstream HTTP ${resp.code}")
            }

            val body = resp.body as ResponseBody?
                ?: return LoopbackHttpServer.writeSimpleStatus(output, 502, "Bad Gateway", false, keepAlive, "Empty upstream body")

            val upstreamStream = body.byteStream()
            val upstreamBodyLen = resp.header("Content-Length")?.toLongOrNull() ?: body.contentLength()

            if (forwardUpstreamRange && resp.code == 206) {
                val totalUpstream = parseTotalFromContentRange(resp.header("Content-Range"))
                val totalStripped = if (totalUpstream != null && totalUpstream > knownOffset) totalUpstream - knownOffset else null
                val sliceLen = upstreamBodyLen.takeIf { it >= 0L }
                val actualEnd = when {
                    sliceLen != null && sliceLen > 0L -> clientRange.start + sliceLen - 1L
                    clientRange.endInclusive != null -> clientRange.endInclusive
                    totalStripped != null -> totalStripped - 1L
                    else -> clientRange.start
                }
                val contentRangeValue = if (totalStripped != null) {
                    "bytes ${clientRange.start}-$actualEnd/$totalStripped"
                } else {
                    "bytes ${clientRange.start}-$actualEnd/*"
                }
                val expectedLen = sliceLen ?: -1L
                val usedKa = LoopbackHttpServer.writeResponseHeaders(
                    output = output,
                    code = 206,
                    reason = "Partial Content",
                    contentType = "video/mp2t",
                    contentLength = expectedLen,
                    keepAlive = keepAlive,
                    contentRange = contentRangeValue,
                )
                val piped = pipeStreamToClient(upstreamStream, output, activeCall, maxBytes = -1L)
                return usedKa && expectedLen >= 0L && piped == expectedLen
            }

            val peekBuf = LoopbackHttpServer.acquireStreamBuffer()
            var peekLen = 0
            var resolvedOffset = -1

            if (knownOffset in 0 until peekBuf.size) {
                val targetConfirmBytes = knownOffset + 1
                while (peekLen < targetConfirmBytes) {
                    val toRead = minOf(INITIAL_PEEK_CHUNK_BYTES, peekBuf.size - peekLen)
                    val n = upstreamStream.read(peekBuf, peekLen, toRead)
                    if (n < 0) break
                    if (n == 0) continue
                    peekLen += n
                }
                if (peekLen > knownOffset && peekBuf[knownOffset] == TS_SYNC_BYTE) {
                    resolvedOffset = knownOffset
                }
            }

            if (resolvedOffset < 0) {
                var hitEof = false
                while (resolvedOffset < 0 && peekLen < peekBuf.size) {
                    if (peekLen > 0) {
                        val candidate = tryFindMpegTsSyncOffsetIncremental(peekBuf, peekLen, isEof = false)
                        if (candidate >= 0) {
                            resolvedOffset = candidate
                            break
                        }
                    }
                    val step = minOf(INITIAL_PEEK_CHUNK_BYTES, peekBuf.size - peekLen)
                    val n = upstreamStream.read(peekBuf, peekLen, step)
                    if (n < 0) {
                        hitEof = true
                        break
                    }
                    if (n == 0) continue
                    peekLen += n
                    val candidate = tryFindMpegTsSyncOffsetIncremental(peekBuf, peekLen, isEof = false)
                    if (candidate >= 0) {
                        resolvedOffset = candidate
                        break
                    }
                }
                if (resolvedOffset < 0) {
                    resolvedOffset = tryFindMpegTsSyncOffsetIncremental(peekBuf, peekLen, isEof = hitEof || peekLen >= peekBuf.size)
                        .coerceAtLeast(0)
                }
                entry.segmentOffsets.set(segIndex, resolvedOffset)
            }

            val syncOffset = resolvedOffset
            val totalStrippedLen = if (upstreamBodyLen > syncOffset) upstreamBodyLen - syncOffset else -1L

            if (clientRange != null && totalStrippedLen > 0L) {
                if (clientRange.start >= totalStrippedLen) {
                    runCatching { activeCall?.cancel() }
                    val usedKa = LoopbackHttpServer.writeResponseHeaders(
                        output = output,
                        code = 416,
                        reason = "Range Not Satisfiable",
                        contentType = "text/plain; charset=utf-8",
                        contentLength = 0L,
                        keepAlive = keepAlive,
                        contentRange = "bytes */$totalStrippedLen",
                    )
                    output.flush()
                    return usedKa
                }
                val endInclusive = (clientRange.endInclusive ?: (totalStrippedLen - 1L))
                    .coerceAtMost(totalStrippedLen - 1L)
                val sliceLen = endInclusive - clientRange.start + 1L
                val usedKa = LoopbackHttpServer.writeResponseHeaders(
                    output = output,
                    code = 206,
                    reason = "Partial Content",
                    contentType = "video/mp2t",
                    contentLength = sliceLen,
                    keepAlive = keepAlive,
                    contentRange = "bytes ${clientRange.start}-$endInclusive/$totalStrippedLen",
                )

                val targetUpstreamStart = syncOffset.toLong() + clientRange.start
                var remainingToWrite = sliceLen
                var totalWritten = 0L
                var completed = false
                try {
                    if (targetUpstreamStart < peekLen) {
                        val availableInPeek = (peekLen - targetUpstreamStart.toInt()).toLong()
                        val fromPeek = minOf(availableInPeek, remainingToWrite).toInt()
                        output.write(peekBuf, targetUpstreamStart.toInt(), fromPeek)
                        remainingToWrite -= fromPeek
                        totalWritten += fromPeek
                    } else {
                        var toSkip = targetUpstreamStart - peekLen
                        while (toSkip > 0L) {
                            val r = upstreamStream.read(peekBuf, 0, minOf(peekBuf.size.toLong(), toSkip).toInt())
                            if (r < 0) break
                            toSkip -= r
                        }
                    }
                    if (remainingToWrite > 0L) {
                        totalWritten += pipeStreamToClient(
                            upstreamStream = upstreamStream,
                            output = output,
                            activeCall = activeCall,
                            maxBytes = remainingToWrite,
                            endBeforeUpstreamEof = endInclusive < totalStrippedLen - 1L,
                        )
                    } else {
                        output.flush()
                        if (endInclusive < totalStrippedLen - 1L) {
                            runCatching { activeCall?.cancel() }
                        }
                    }
                    completed = true
                } finally {
                    if (!completed) {
                        runCatching { activeCall?.cancel() }
                    }
                }
                return usedKa && totalWritten == sliceLen
            }

            val usedKa = LoopbackHttpServer.writeResponseHeaders(
                output = output,
                code = 200,
                reason = "OK",
                contentType = "video/mp2t",
                contentLength = totalStrippedLen,
                keepAlive = keepAlive,
            )

            var totalWritten = 0L
            var completed = false
            try {
                val peekRemaining = peekLen - syncOffset
                if (peekRemaining > 0) {
                    output.write(peekBuf, syncOffset, peekRemaining)
                    totalWritten += peekRemaining
                }
                totalWritten += pipeStreamToClient(upstreamStream, output, activeCall, maxBytes = -1L)
                completed = true
            } finally {
                if (!completed) {
                    runCatching { activeCall?.cancel() }
                }
            }
            return usedKa && totalStrippedLen >= 0L && totalWritten == totalStrippedLen
        } catch (_: IOException) {
            runCatching { activeCall?.cancel() }
            return false
        } finally {
            runCatching { activeResp?.close() }
        }
    }

    private fun pipeStreamToClient(
        upstreamStream: InputStream,
        output: OutputStream,
        activeCall: Call?,
        maxBytes: Long,
        endBeforeUpstreamEof: Boolean = maxBytes > 0L,
    ): Long {
        val buf = LoopbackHttpServer.acquireStreamBuffer()
        var remaining = maxBytes
        var written = 0L
        var completed = false
        try {
            while (remaining != 0L) {
                val toRead = if (remaining > 0L) minOf(buf.size.toLong(), remaining).toInt() else buf.size
                val read = upstreamStream.read(buf, 0, toRead)
                if (read < 0) break
                if (read == 0) continue
                output.write(buf, 0, read)
                written += read
                if (remaining > 0L) {
                    remaining -= read
                }
            }
            output.flush()
            if (endBeforeUpstreamEof) {
                runCatching { activeCall?.cancel() }
            }
            completed = true
            return written
        } finally {
            if (!completed) {
                runCatching { activeCall?.cancel() }
            }
        }
    }

    private fun handleAssetRequest(
        output: OutputStream,
        query: String,
        clientHeaders: Map<String, String>,
        headOnly: Boolean,
        keepAlive: Boolean,
    ): Boolean {
        val params = LoopbackHttpServer.parseQuery(query)
        val id = params["id"].orEmpty()
        val targetUrl = params["u"].orEmpty()
        if (!targetUrl.startsWith("http://", ignoreCase = true) && !targetUrl.startsWith("https://", ignoreCase = true)) {
            return LoopbackHttpServer.writeSimpleStatus(output, 400, "Bad Request", headOnly, keepAlive, "Invalid asset URL")
        }
        val parent = playlists[id]
        parent?.touch()
        val reqBuilder = Request.Builder()
            .url(targetUrl)
            .header("User-Agent", parent?.userAgent ?: NguonCApi.USER_AGENT)
            .header("Accept-Encoding", "identity")
        if (!parent?.referer.isNullOrBlank()) reqBuilder.header("Referer", parent.referer)
        if (!parent?.origin.isNullOrBlank()) reqBuilder.header("Origin", parent.origin)
        clientHeaders["range"]?.let { reqBuilder.header("Range", it) }

        var activeCall: Call? = null
        try {
            val call = getProxyClient().newCall(if (headOnly) reqBuilder.head().build() else reqBuilder.get().build())
            activeCall = call
            call.execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) {
                    return LoopbackHttpServer.writeSimpleStatus(output, resp.code, "Upstream Error", headOnly, keepAlive, "Upstream HTTP ${resp.code}")
                }
                val contentType = resp.header("Content-Type")?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
                val len = resp.header("Content-Length")?.toLongOrNull() ?: (resp.body as ResponseBody?)?.contentLength() ?: -1L
                val usedKa = LoopbackHttpServer.writeResponseHeaders(
                    output = output,
                    code = resp.code,
                    reason = if (resp.code == 206) "Partial Content" else "OK",
                    contentType = contentType,
                    contentLength = len,
                    keepAlive = keepAlive,
                    headOnly = headOnly,
                    contentRange = resp.header("Content-Range"),
                )
                if (headOnly) {
                    output.flush()
                    return usedKa
                }
                val body = resp.body as ResponseBody? ?: return false
                val piped = pipeStreamToClient(body.byteStream(), output, activeCall, maxBytes = -1L)
                return usedKa && len >= 0L && piped == len
            }
        } catch (_: IOException) {
            runCatching { activeCall?.cancel() }
            return false
        }
    }

    private fun handleSubtitleRequest(
        output: OutputStream,
        path: String,
        headOnly: Boolean,
        keepAlive: Boolean,
    ): Boolean {
        val fileName = path.removePrefix("/sub/")
        val id = fileName.substringBefore('.')
        val entry = subtitles[id]
            ?: return LoopbackHttpServer.writeSimpleStatus(output, 404, "Not Found", headOnly, keepAlive, "Subtitle not found")
        entry.touch()
        val contentType = if (entry.isSrt) "application/x-subrip; charset=utf-8" else "text/vtt; charset=utf-8"

        entry.cachedBytes?.let { hit ->
            touchSubtitleBytesLru(id)
            return LoopbackHttpServer.writeBytesResponse(output, 200, "OK", contentType, hit, headOnly, keepAlive)
        }

        // Coalesce concurrent requests for the same `/sub/{id}.vtt` or `.srt`
        val resolvedResult: Result<ByteArray> = synchronized(entry) {
            entry.cachedBytes?.let { recheck ->
                touchSubtitleBytesLru(id)
                return@synchronized Result.success(recheck)
            }

            val reqBuilder = Request.Builder()
                .url(entry.targetUrl)
                .header("User-Agent", entry.userAgent)
                .get()
            if (entry.referer.isNotBlank()) reqBuilder.header("Referer", entry.referer)
            if (entry.origin.isNotBlank()) reqBuilder.header("Origin", entry.origin)

            getProxyClient().newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@synchronized Result.failure(UpstreamHttpException(resp.code, "Subtitle upstream HTTP ${resp.code}"))
                }
                val rawBytes = (resp.body as ResponseBody?)?.bytes() ?: ByteArray(0)
                val finalBytes = if (entry.isSrt) {
                    // Zero String round-trip when .srt has no UTF-8 BOM
                    stripUtf8BomBytesFast(rawBytes)
                } else {
                    val rawText = String(rawBytes, StandardCharsets.UTF_8)
                    normalizeToWebVtt(rawText).toByteArray(StandardCharsets.UTF_8)
                }
                cacheSubtitleBytes(id, entry, finalBytes)
                Result.success(finalBytes)
            }
        }

        return resolvedResult.fold(
            onSuccess = { bytes ->
                LoopbackHttpServer.writeBytesResponse(output, 200, "OK", contentType, bytes, headOnly, keepAlive)
            },
            onFailure = { err ->
                val code = (err as? UpstreamHttpException)?.code ?: 502
                LoopbackHttpServer.writeSimpleStatus(output, code, "Upstream Error", headOnly, keepAlive, err.message ?: "Subtitle upstream error")
            },
        )
    }

    private fun parseTotalFromContentRange(contentRange: String?): Long? {
        if (contentRange.isNullOrBlank()) return null
        val slash = contentRange.lastIndexOf('/')
        if (slash < 0 || slash + 1 >= contentRange.length) return null
        return contentRange.substring(slash + 1).trim().toLongOrNull()
    }
}
