package com.lotusstream.sources.vsmov

import com.lagradost.cloudstream3.app
import com.lotusstream.NguonCApi
import com.lotusstream.NguonCResolver
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.LinkedHashMap
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dedicated loopback transport proxy for VSMOV HLS streams and external subtitles (`127.0.0.1`).
 *
 * Why VSMOV needs a specialized transport layer (without modifying HLS playlists/tags or filtering ads):
 * 1. PNG-Prefixed MPEG-TS Segments (`p*.streamvsmov.com/.../file-tiktok_N.png`):
 *    - Unlike simple `.png` extension renaming, VSMOV prepends a variable-length real PNG image
 *      (`260..637+` bytes: `89 50 4E 47 ... IEND` + `0xFF` padding) in front of the 188-byte MPEG-TS
 *      packets (`0x47` sync byte).
 *    - Android Media3 1.8.0 `TsExtractor.sniff()` only scans `startPosCandidate` in `0..187` (`< 188`).
 *      Any prefix `>= 188` bytes causes `TsExtractor.sniff()` to return `false` and fail playback with
 *      `ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED (3003)`.
 *    - This proxy strips ONLY the prepended disguise image bytes before the verified 188-byte-stride
 *      `0x47` MPEG-TS sync boundary while keeping 100% of all HLS segments, tags, and MPEG-TS packets intact.
 * 2. WebVTT Timestamp Normalization (`/video/{uuid}/subtitle/{track}.vtt`):
 *    - VSMOV serves `.vtt` subtitle files with a `WEBVTT` header combined with SRT comma timestamps
 *      (`00:00:53,916 --> 00:00:56,531`).
 *    - Android Media3 `WebvttParserUtil.parseTimestampUs()` splits strictly on `.` (`\\.`) and throws
 *      `NumberFormatException` on comma timestamps, dropping all cues.
 *    - The `/sub/{id}.vtt` route normalizes cue timing commas to WebVTT dots (`00:00:53.916 --> 00:00:56.531`)
 *      with 3-digit milliseconds so ExoPlayer / Media3 renders 100% of external subtitles cleanly.
 */
object VSMOVStreamProxy {

    private const val PLAYLIST_TTL_MS = 3 * 60 * 60 * 1000L
    private const val SUBTITLE_TTL_MS = 60 * 60 * 1000L
    private const val MAX_STORED_PLAYLISTS = 48
    private const val MAX_STORED_SUBTITLES = 64
    private const val MAX_CACHED_SUBTITLE_BYTES = 6L * 1024 * 1024
    private const val STREAM_BUFFER_BYTES = 32 * 1024
    // Max prefix peek buffer for detecting variable-length prepended PNG/image headers before 0x47 MPEG-TS packets
    private const val MAX_HEADER_SCAN_BYTES = 32 * 1024
    private const val TS_PACKET_SIZE = 188
    private const val TS_SYNC_BYTE: Byte = 0x47
    private const val PROXY_MAX_WORKER_THREADS = 20
    private const val PROXY_QUEUE_CAPACITY = 256
    private val PREFERRED_PORTS = intArrayOf(43841, 43842, 43843, 43844)

    private val URI_ATTR_REGEX = Regex("""URI="([^"]+)"""")
    private val VTT_TIMING_LINE_REGEX = Regex(
        """^(\s*)((?:\d{1,2}:)?\d{2}:\d{2})[,.](\d{1,3})(\s*-->\s*)((?:\d{1,2}:)?\d{2}:\d{2})[,.](\d{1,3})(.*)$"""
    )

    private val silentUncaughtHandler = Thread.UncaughtExceptionHandler { _, _ ->
        // Never allow socket aborts during ExoPlayer seeking to trigger Cloudstream Safe Mode.
    }

    private class StoredPlaylist(
        val content: String,
        val segments: List<String>,
        val segmentOffsets: IntArray,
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

    private data class HttpRequestHead(
        val method: String,
        val rawTarget: String,
        val headers: Map<String, String>,
    )

    private data class ByteRangeSpec(
        val start: Long,
        val endInclusive: Long?,
    )

    private val playlists = ConcurrentHashMap<String, StoredPlaylist>()
    private val subPlaylistIds = ConcurrentHashMap<String, String>()
    private val subtitles = ConcurrentHashMap<String, StoredSubtitle>()
    private val subtitleUrlToId = ConcurrentHashMap<String, String>()
    private val subtitleByteCacheLock = Any()
    private val subtitleByteLru = LinkedHashMap<String, Int>(32, 0.75f, true)
    private var totalCachedSubtitleBytes = 0L

    private val threadCounter = AtomicInteger(1)

    private class ClientTask(val socket: Socket) : Runnable {
        override fun run() {
            try {
                handleClient(socket)
            } catch (_: Throwable) {
            } finally {
                runCatching { socket.close() }
            }
        }
    }

    private val executor: ThreadPoolExecutor = ThreadPoolExecutor(
        PROXY_MAX_WORKER_THREADS,
        PROXY_MAX_WORKER_THREADS,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(PROXY_QUEUE_CAPACITY),
        { r ->
            Thread(
                {
                    try {
                        r.run()
                    } catch (_: Throwable) {
                    }
                },
                "vsmov-hls-proxy-${threadCounter.getAndIncrement()}",
            ).apply {
                isDaemon = true
                uncaughtExceptionHandler = silentUncaughtHandler
            }
        },
        { r, _ ->
            if (r is ClientTask) {
                runCatching { r.socket.close() }
            }
        },
    ).apply {
        allowCoreThreadTimeOut(true)
    }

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
        if (existing != null && currentBase === lastBaseClientRef) {
            return existing
        }
        synchronized(proxyClientLock) {
            val recheck = cachedProxyClient
            if (recheck != null && currentBase === lastBaseClientRef) {
                return recheck
            }
            val dispatcher = Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 24
            }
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

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var port: Int = -1

    fun start(): Int = runCatching { ensureStarted() }.getOrDefault(-1)

    fun stop() {
        synchronized(this) {
            runCatching { serverSocket?.close() }
            serverSocket = null
            port = -1
            runCatching { cachedProxyClient?.dispatcher?.cancelAll() }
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
        val active = serverSocket
        if (port > 0 && active != null && !active.isClosed && active.isBound) return port
        synchronized(this) {
            val current = serverSocket
            if (port > 0 && current != null && !current.isClosed && current.isBound) return port

            val loopback = InetAddress.getByName("127.0.0.1")
            val ss = bindLoopbackSocket(loopback)
            serverSocket = ss
            port = ss.localPort

            Thread(
                {
                    try {
                        while (!ss.isClosed) {
                            val client = try {
                                ss.accept()
                            } catch (_: Throwable) {
                                if (ss.isClosed) break
                                continue
                            }
                            try {
                                executor.execute(ClientTask(client))
                            } catch (_: Throwable) {
                                runCatching { client.close() }
                            }
                        }
                    } catch (_: Throwable) {
                    } finally {
                        synchronized(VSMOVStreamProxy) {
                            if (serverSocket === ss) {
                                runCatching { ss.close() }
                                serverSocket = null
                                port = -1
                            }
                        }
                    }
                },
                "vsmov-hls-accept",
            ).apply {
                isDaemon = true
                uncaughtExceptionHandler = silentUncaughtHandler
                start()
            }
            return port
        }
    }

    private fun bindLoopbackSocket(loopback: InetAddress): ServerSocket {
        for (candidate in PREFERRED_PORTS) {
            try {
                return ServerSocket(candidate, 128, loopback)
            } catch (_: IOException) {
            }
        }
        return ServerSocket(0, 128, loopback)
    }

    /**
     * Registers an HLS playlist without altering or removing any HLS tags, cues, or segments.
     * Only maps transport URIs to loopback `.ts`/`.m3u8` endpoints so disguised `.png` segments
     * have their prepended image header stripped for Media3 `TsExtractor`.
     */
    fun registerPlaylist(
        rawM3u8: String,
        basePlaylistUrl: String,
        referer: String,
        userAgent: String = NguonCApi.USER_AGENT,
    ): String {
        val localPort = ensureStarted()
        cleanupExpired()

        val id = UUID.randomUUID().toString().replace("-", "")
        val baseHttpUrl = basePlaylistUrl.toHttpUrlOrNull()
        val baseUri = if (baseHttpUrl == null) runCatching { URI(basePlaylistUrl) }.getOrNull() else null
        val effectiveUa = userAgent.ifBlank { NguonCApi.USER_AGENT }
        val origin = NguonCResolver.extractOrigin(referer)
            ?: NguonCResolver.extractOrigin(basePlaylistUrl)
            ?: ""

        val segments = ArrayList<String>(256)
        var expectVariantStream = false

        val rewritten = rawM3u8.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> {
                    if (trimmed.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                        expectVariantStream = true
                    }
                    val isSubPlaylistTag = trimmed.startsWith("#EXT-X-MEDIA", ignoreCase = true) ||
                        trimmed.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true)

                    if (trimmed.contains("URI=\"")) {
                        URI_ATTR_REGEX.replace(line) { match ->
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
                    } else {
                        line
                    }
                }
                else -> {
                    val isVariant = expectVariantStream || isM3u8Path(trimmed)
                    expectVariantStream = false
                    val absUrl = resolveUrl(baseHttpUrl, baseUri, trimmed)
                    if (isVariant) {
                        val encUrl = URLEncoder.encode(absUrl, "UTF-8")
                        "http://127.0.0.1:$localPort/sub.m3u8?id=$id&u=$encUrl"
                    } else {
                        val segIdx = segments.size
                        segments.add(absUrl)
                        "http://127.0.0.1:$localPort/seg/$id/$segIdx.ts"
                    }
                }
            }
        }

        val offsets = IntArray(segments.size) { -1 }
        playlists[id] = StoredPlaylist(
            content = rewritten,
            segments = segments,
            segmentOffsets = offsets,
            referer = referer,
            origin = origin,
            userAgent = effectiveUa,
        )
        return "http://127.0.0.1:$localPort/pl.m3u8?id=$id"
    }

    /**
     * Registers an external subtitle URL (`.vtt` or `.srt`) so loopback requests attach proper
     * upstream headers and normalize comma-formatted WebVTT timestamps for Media3 `WebvttParser`.
     */
    fun registerSubtitle(
        targetUrl: String,
        referer: String,
        userAgent: String = NguonCApi.USER_AGENT,
    ): String {
        val localPort = runCatching { ensureStarted() }.getOrDefault(-1)
        if (localPort <= 0) return targetUrl
        cleanupExpired()

        val cleanPath = targetUrl.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        val isSrt = cleanPath.endsWith(".srt")
        val ext = if (isSrt) "srt" else "vtt"
        val dedupKey = "$targetUrl|$referer"

        subtitleUrlToId[dedupKey]?.let { existingId ->
            val existing = subtitles[existingId]
            if (existing != null) {
                existing.touch()
                return "http://127.0.0.1:$localPort/sub/$existingId.$ext"
            } else {
                subtitleUrlToId.remove(dedupKey, existingId)
            }
        }

        val id = UUID.randomUUID().toString().replace("-", "")
        val origin = NguonCResolver.extractOrigin(referer)
            ?: NguonCResolver.extractOrigin(targetUrl)
            ?: ""
        subtitles[id] = StoredSubtitle(
            targetUrl = targetUrl,
            referer = referer,
            origin = origin,
            userAgent = userAgent.ifBlank { NguonCApi.USER_AGENT },
            isSrt = isSrt,
        )
        subtitleUrlToId[dedupKey] = id
        return "http://127.0.0.1:$localPort/sub/$id.$ext"
    }

    /**
     * Finds the exact byte offset where valid 188-byte MPEG-TS packets (`0x47` sync byte) begin.
     *
     * Handles:
     * - Standard `.ts` segments starting at offset `0`.
     * - VSMOV `.png`-disguised segments that prepend a real PNG image (`89 50 4E 47 ... IEND` + padding)
     *   of arbitrary length (`260`, `478`, `499`, `501`, `637`, etc.) before the MPEG-TS stream.
     * - Other disguised image headers (JPEG, GIF, WebP, BMP) prepended before MPEG-TS packets.
     */
    internal fun findMpegTsSyncOffset(buf: ByteArray, length: Int): Int {
        if (length <= 0) return 0
        if (isMpegTsSyncAt(buf, length, 0)) return 0

        var scanStart = 0
        // Fast, exact PNG chunk skip (`89 50 4E 47 0D 0A 1A 0A` ... `IEND` + 4-byte CRC)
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
                val isIend = buf[pos + 4] == 0x49.toByte() && // 'I'
                    buf[pos + 5] == 0x45.toByte() &&          // 'E'
                    buf[pos + 6] == 0x4E.toByte() &&          // 'N'
                    buf[pos + 7] == 0x44.toByte()             // 'D'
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
     * Normalizes WebVTT text so Media3 `WebvttParserUtil.parseTimestampUs()` never fails on
     * VSMOV's SRT-style comma timestamps (`00:00:53,916 --> 00:00:56,531`) or variable millisecond digits.
     */
    internal fun normalizeToWebVtt(rawText: String): String {
        val stripped = rawText.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (stripped.isEmpty()) return "WEBVTT\n\n"

        val normalizedNewlines = stripped.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalizedNewlines.split('\n')
        val sb = StringBuilder(normalizedNewlines.length + 16)

        val hasWebVttHeader = lines.firstOrNull()?.trim()?.startsWith("WEBVTT", ignoreCase = true) == true
        if (!hasWebVttHeader) {
            sb.append("WEBVTT\n\n")
        }

        for (i in lines.indices) {
            val line = lines[i]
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
            } else if (i == 0 && hasWebVttHeader && !line.startsWith("WEBVTT")) {
                sb.append("WEBVTT").append(line.substring(6))
            } else {
                sb.append(line)
            }
            if (i < lines.lastIndex) {
                sb.append('\n')
            }
        }
        return sb.toString()
    }

    private fun resolveUrl(baseHttpUrl: HttpUrl?, baseUri: URI?, raw: String): String {
        if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            return raw
        }
        baseHttpUrl?.resolve(raw)?.toString()?.let { return it }
        return runCatching { baseUri?.resolve(raw)?.toString() }.getOrNull() ?: raw
    }

    private fun isM3u8Path(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return clean.endsWith(".m3u8")
    }

    private fun cleanupExpired() {
        val now = System.currentTimeMillis()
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
            if (!playlists.containsKey(subPlIter.next().value)) {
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

    private fun handleClient(socket: Socket) {
        try {
            socket.use { sock ->
                runCatching { sock.tcpNoDelay = true }
                sock.soTimeout = 20_000

                val input = BufferedInputStream(sock.getInputStream(), 4096)
                val output = sock.getOutputStream()

                val reqHead = readRequestHead(input) ?: return
                val headOnly = reqHead.method.equals("HEAD", ignoreCase = true)
                val path = reqHead.rawTarget.substringBefore('?')
                val query = reqHead.rawTarget.substringAfter('?', "")

                when {
                    path == "/pl.m3u8" -> handlePlaylistRequest(output, query, headOnly)
                    path.startsWith("/seg/") -> handleIndexedSegmentRequest(output, path, reqHead.headers, headOnly)
                    path == "/sub.m3u8" -> handleSubPlaylistRequest(output, query, headOnly)
                    path == "/asset" -> handleAssetRequest(output, query, reqHead.headers, headOnly)
                    path.startsWith("/sub/") -> handleSubtitleRequest(output, path, headOnly)
                    else -> writeSimpleResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "Not found".toByteArray(StandardCharsets.UTF_8), headOnly)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun handlePlaylistRequest(
        output: OutputStream,
        query: String,
        headOnly: Boolean,
    ) {
        val id = parseQuery(query)["id"].orEmpty()
        val entry = playlists[id]
        if (entry == null) {
            writeSimpleResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "Playlist not found".toByteArray(StandardCharsets.UTF_8), headOnly)
            return
        }
        entry.touch()
        writeSimpleResponse(
            output = output,
            code = 200,
            reason = "OK",
            contentType = "application/vnd.apple.mpegurl",
            body = entry.content.toByteArray(StandardCharsets.UTF_8),
            headOnly = headOnly,
        )
    }

    private fun handleSubPlaylistRequest(
        output: OutputStream,
        query: String,
        headOnly: Boolean,
    ) {
        val params = parseQuery(query)
        val parentId = params["id"].orEmpty()
        val targetUrl = params["u"].orEmpty()
        if (!targetUrl.startsWith("http://", ignoreCase = true) && !targetUrl.startsWith("https://", ignoreCase = true)) {
            writeSimpleResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", "Invalid sub-playlist URL".toByteArray(StandardCharsets.UTF_8), headOnly)
            return
        }

        val parent = playlists[parentId]
        parent?.touch()
        val subCacheKey = "$parentId|$targetUrl"
        subPlaylistIds[subCacheKey]?.let { existingChildId ->
            val existingChild = playlists[existingChildId]
            if (existingChild != null) {
                existingChild.touch()
                writeSimpleResponse(output, 200, "OK", "application/vnd.apple.mpegurl", existingChild.content.toByteArray(StandardCharsets.UTF_8), headOnly)
                return
            } else {
                subPlaylistIds.remove(subCacheKey, existingChildId)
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
                writeSimpleResponse(output, resp.code, "Upstream Error", "text/plain; charset=utf-8", "Upstream playlist error".toByteArray(StandardCharsets.UTF_8), headOnly)
                return
            }
            val plainM3u8 = (resp.body as ResponseBody?)?.string()?.trimStart('\uFEFF', ' ', '\t', '\r', '\n').orEmpty()
            if (!plainM3u8.startsWith("#EXTM3U", ignoreCase = true)) {
                writeSimpleResponse(output, 502, "Bad Gateway", "text/plain; charset=utf-8", "Invalid upstream M3U8".toByteArray(StandardCharsets.UTF_8), headOnly)
                return
            }

            val effectiveBaseUrl = resp.request.url.toString().ifBlank { targetUrl }
            val childProxyUrl = registerPlaylist(
                rawM3u8 = plainM3u8,
                basePlaylistUrl = effectiveBaseUrl,
                referer = referer,
                userAgent = ua,
            )
            val childId = parseQuery(childProxyUrl.substringAfter('?', ""))["id"].orEmpty()
            if (childId.isNotEmpty()) {
                subPlaylistIds[subCacheKey] = childId
            }
            val childEntry = playlists[childId]
            val bytes = (childEntry?.content ?: plainM3u8).toByteArray(StandardCharsets.UTF_8)
            writeSimpleResponse(output, 200, "OK", "application/vnd.apple.mpegurl", bytes, headOnly)
        }
    }

    private fun handleIndexedSegmentRequest(
        output: OutputStream,
        path: String,
        clientHeaders: Map<String, String>,
        headOnly: Boolean,
    ) {
        val rest = path.removePrefix("/seg/")
        val slashIdx = rest.indexOf('/')
        if (slashIdx <= 0) {
            writeSimpleResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", "Malformed segment path".toByteArray(StandardCharsets.UTF_8), headOnly)
            return
        }
        val id = rest.substring(0, slashIdx)
        val idxStr = rest.substring(slashIdx + 1).removeSuffix(".ts")
        val segIndex = idxStr.toIntOrNull()
        val entry = playlists[id]
        if (entry == null || segIndex == null || segIndex !in entry.segments.indices) {
            writeSimpleResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "Segment not found".toByteArray(StandardCharsets.UTF_8), headOnly)
            return
        }
        entry.touch()
        streamStrippedMpegTsSegment(
            output = output,
            entry = entry,
            segIndex = segIndex,
            clientHeaders = clientHeaders,
            headOnly = headOnly,
        )
    }

    private fun streamStrippedMpegTsSegment(
        output: OutputStream,
        entry: StoredPlaylist,
        segIndex: Int,
        clientHeaders: Map<String, String>,
        headOnly: Boolean,
    ) {
        val targetUrl = entry.segments[segIndex]
        if (!targetUrl.startsWith("http://", ignoreCase = true) && !targetUrl.startsWith("https://", ignoreCase = true)) {
            writeSimpleResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", "Invalid segment URL".toByteArray(StandardCharsets.UTF_8), headOnly)
            return
        }

        val clientRange = parseByteRange(clientHeaders["range"])
        val knownOffset = entry.segmentOffsets[segIndex]
        var activeCall: Call? = null
        var activeResp: Response? = null

        try {
            // Fast path when client sends HTTP Range and we already discovered this segment's prefix offset
            val forwardUpstreamRange = clientRange != null && knownOffset >= 0 && !headOnly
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
            if (resp == null) {
                writeSimpleResponse(output, 502, "Bad Gateway", "text/plain; charset=utf-8", (lastError?.message ?: "Upstream unreachable").toByteArray(StandardCharsets.UTF_8), headOnly)
                return
            }
            if (!resp.isSuccessful && resp.code != 206) {
                writeSimpleResponse(output, resp.code, "Upstream Error", "text/plain; charset=utf-8", "Upstream HTTP ${resp.code}".toByteArray(StandardCharsets.UTF_8), headOnly)
                return
            }

            val body = resp.body as ResponseBody?
            if (body == null) {
                writeSimpleResponse(output, 502, "Bad Gateway", "text/plain; charset=utf-8", "Empty upstream body".toByteArray(StandardCharsets.UTF_8), headOnly)
                return
            }

            val upstreamStream = body.byteStream()
            val upstreamBodyLen = resp.header("Content-Length")?.toLongOrNull() ?: body.contentLength()

            // Case 1: Forwarded upstream 206 Range with already-known syncOffset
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
                writeStreamingHeaders(
                    output = output,
                    statusCode = 206,
                    statusReason = "Partial Content",
                    contentType = "video/mp2t",
                    contentLength = sliceLen ?: -1L,
                    contentRange = contentRangeValue,
                )
                pipeStreamToClient(upstreamStream, output, activeCall, maxBytes = -1L)
                return
            }

            // Case 2: Full upstream stream (peek header buffer to locate exact 0x47 MPEG-TS sync offset)
            val peekBuf = ByteArray(MAX_HEADER_SCAN_BYTES)
            var peekLen = 0
            while (peekLen < peekBuf.size) {
                val n = upstreamStream.read(peekBuf, peekLen, peekBuf.size - peekLen)
                if (n < 0) break
                if (n == 0) continue
                peekLen += n
            }

            val syncOffset = if (knownOffset >= 0 && knownOffset <= peekLen) {
                knownOffset
            } else {
                findMpegTsSyncOffset(peekBuf, peekLen).also { detected ->
                    entry.segmentOffsets[segIndex] = detected
                }
            }

            val totalStrippedLen = if (upstreamBodyLen > syncOffset) upstreamBodyLen - syncOffset else -1L

            if (headOnly) {
                runCatching { activeCall?.cancel() }
                writeStreamingHeaders(
                    output = output,
                    statusCode = 200,
                    statusReason = "OK",
                    contentType = "video/mp2t",
                    contentLength = totalStrippedLen,
                    contentRange = null,
                )
                output.flush()
                return
            }

            // Subcase 2a: Client requested a Range on first touch (before syncOffset was cached)
            if (clientRange != null && totalStrippedLen > 0L) {
                if (clientRange.start >= totalStrippedLen) {
                    runCatching { activeCall?.cancel() }
                    writeStreamingHeaders(
                        output = output,
                        statusCode = 416,
                        statusReason = "Range Not Satisfiable",
                        contentType = "text/plain; charset=utf-8",
                        contentLength = 0L,
                        contentRange = "bytes */$totalStrippedLen",
                    )
                    output.flush()
                    return
                }
                val endInclusive = (clientRange.endInclusive ?: (totalStrippedLen - 1L))
                    .coerceAtMost(totalStrippedLen - 1L)
                if (endInclusive < clientRange.start) {
                    runCatching { activeCall?.cancel() }
                    writeSimpleResponse(output, 416, "Range Not Satisfiable", "text/plain; charset=utf-8", ByteArray(0), headOnly = true)
                    return
                }
                val sliceLen = endInclusive - clientRange.start + 1L
                writeStreamingHeaders(
                    output = output,
                    statusCode = 206,
                    statusReason = "Partial Content",
                    contentType = "video/mp2t",
                    contentLength = sliceLen,
                    contentRange = "bytes ${clientRange.start}-$endInclusive/$totalStrippedLen",
                )

                val targetUpstreamStart = syncOffset.toLong() + clientRange.start
                var remainingToWrite = sliceLen
                var completed = false
                try {
                    if (targetUpstreamStart < peekLen) {
                        val availableInPeek = (peekLen - targetUpstreamStart.toInt()).toLong()
                        val fromPeek = minOf(availableInPeek, remainingToWrite).toInt()
                        output.write(peekBuf, targetUpstreamStart.toInt(), fromPeek)
                        remainingToWrite -= fromPeek
                    } else {
                        var toSkip = targetUpstreamStart - peekLen
                        val skipBuf = ByteArray(STREAM_BUFFER_BYTES)
                        while (toSkip > 0L) {
                            val r = upstreamStream.read(skipBuf, 0, minOf(skipBuf.size.toLong(), toSkip).toInt())
                            if (r < 0) break
                            toSkip -= r
                        }
                    }
                    if (remainingToWrite > 0L) {
                        pipeStreamToClient(upstreamStream, output, activeCall, maxBytes = remainingToWrite)
                    } else {
                        output.flush()
                        runCatching { activeCall?.cancel() }
                    }
                    completed = true
                } finally {
                    if (!completed) {
                        runCatching { activeCall?.cancel() }
                    }
                }
                return
            }

            // Subcase 2b: Standard full segment GET (200 OK)
            writeStreamingHeaders(
                output = output,
                statusCode = 200,
                statusReason = "OK",
                contentType = "video/mp2t",
                contentLength = totalStrippedLen,
                contentRange = null,
            )

            var completed = false
            try {
                val peekRemaining = peekLen - syncOffset
                if (peekRemaining > 0) {
                    output.write(peekBuf, syncOffset, peekRemaining)
                }
                pipeStreamToClient(upstreamStream, output, activeCall, maxBytes = -1L)
                completed = true
            } finally {
                if (!completed) {
                    runCatching { activeCall?.cancel() }
                }
            }
        } catch (_: IOException) {
            runCatching { activeCall?.cancel() }
        } finally {
            runCatching { activeResp?.close() }
        }
    }

    private fun pipeStreamToClient(
        upstreamStream: InputStream,
        output: OutputStream,
        activeCall: Call?,
        maxBytes: Long,
    ) {
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        var remaining = maxBytes
        var completed = false
        try {
            while (remaining != 0L) {
                val toRead = if (remaining > 0L) minOf(buf.size.toLong(), remaining).toInt() else buf.size
                val read = upstreamStream.read(buf, 0, toRead)
                if (read < 0) break
                if (read == 0) continue
                output.write(buf, 0, read)
                if (remaining > 0L) {
                    remaining -= read
                }
            }
            output.flush()
            if (maxBytes > 0L) {
                runCatching { activeCall?.cancel() }
            }
            completed = true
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
    ) {
        val params = parseQuery(query)
        val id = params["id"].orEmpty()
        val targetUrl = params["u"].orEmpty()
        if (!targetUrl.startsWith("http://", ignoreCase = true) && !targetUrl.startsWith("https://", ignoreCase = true)) {
            writeSimpleResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", "Invalid asset URL".toByteArray(StandardCharsets.UTF_8), headOnly)
            return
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
                    writeSimpleResponse(output, resp.code, "Upstream Error", "text/plain; charset=utf-8", "Upstream HTTP ${resp.code}".toByteArray(StandardCharsets.UTF_8), headOnly)
                    return
                }
                val contentType = resp.header("Content-Type")?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
                val len = resp.header("Content-Length")?.toLongOrNull() ?: (resp.body as ResponseBody?)?.contentLength() ?: -1L
                writeStreamingHeaders(
                    output = output,
                    statusCode = resp.code,
                    statusReason = if (resp.code == 206) "Partial Content" else "OK",
                    contentType = contentType,
                    contentLength = len,
                    contentRange = resp.header("Content-Range"),
                )
                if (headOnly) {
                    output.flush()
                    return
                }
                val body = resp.body as ResponseBody? ?: return
                pipeStreamToClient(body.byteStream(), output, activeCall, maxBytes = -1L)
            }
        } catch (_: IOException) {
            runCatching { activeCall?.cancel() }
        }
    }

    private fun handleSubtitleRequest(
        output: OutputStream,
        path: String,
        headOnly: Boolean,
    ) {
        val fileName = path.removePrefix("/sub/")
        val id = fileName.substringBefore('.')
        val entry = subtitles[id]
        if (entry == null) {
            writeSimpleResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "Subtitle not found".toByteArray(StandardCharsets.UTF_8), headOnly)
            return
        }
        entry.touch()
        val contentType = if (entry.isSrt) "application/x-subrip; charset=utf-8" else "text/vtt; charset=utf-8"

        entry.cachedBytes?.let { hit ->
            writeSimpleResponse(output, 200, "OK", contentType, hit, headOnly)
            return
        }

        val reqBuilder = Request.Builder()
            .url(entry.targetUrl)
            .header("User-Agent", entry.userAgent)
            .get()
        if (entry.referer.isNotBlank()) reqBuilder.header("Referer", entry.referer)
        if (entry.origin.isNotBlank()) reqBuilder.header("Origin", entry.origin)

        getProxyClient().newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                writeSimpleResponse(output, resp.code, "Upstream Error", "text/plain; charset=utf-8", "Subtitle upstream HTTP ${resp.code}".toByteArray(StandardCharsets.UTF_8), headOnly)
                return
            }
            val rawBytes = (resp.body as ResponseBody?)?.bytes() ?: ByteArray(0)
            val rawText = String(rawBytes, StandardCharsets.UTF_8)
            val finalBytes = if (entry.isSrt) {
                rawText.trimStart('\uFEFF').toByteArray(StandardCharsets.UTF_8)
            } else {
                normalizeToWebVtt(rawText).toByteArray(StandardCharsets.UTF_8)
            }
            cacheSubtitleBytes(id, entry, finalBytes)
            writeSimpleResponse(output, 200, "OK", contentType, finalBytes, headOnly)
        }
    }

    private fun writeStreamingHeaders(
        output: OutputStream,
        statusCode: Int,
        statusReason: String,
        contentType: String,
        contentLength: Long,
        contentRange: String?,
    ) {
        val sb = StringBuilder(256)
            .append("HTTP/1.1 ").append(statusCode).append(' ').append(statusReason).append("\r\n")
            .append("Content-Type: ").append(contentType).append("\r\n")
            .append("Accept-Ranges: bytes\r\n")
        if (!contentRange.isNullOrBlank()) {
            sb.append("Content-Range: ").append(contentRange).append("\r\n")
        }
        if (contentLength >= 0L) {
            sb.append("Content-Length: ").append(contentLength).append("\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
    }

    private fun writeSimpleResponse(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        headOnly: Boolean,
    ) {
        val header = buildString(192) {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(StandardCharsets.US_ASCII))
        if (!headOnly && body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    private fun parseByteRange(rangeHeader: String?): ByteRangeSpec? {
        val raw = rangeHeader?.trim()?.takeIf { it.startsWith("bytes=", ignoreCase = true) } ?: return null
        val spec = raw.substring(6).substringBefore(',').trim()
        val dashIdx = spec.indexOf('-')
        if (dashIdx <= 0) return null
        val start = spec.substring(0, dashIdx).trim().toLongOrNull()?.takeIf { it >= 0L } ?: return null
        val endPart = spec.substring(dashIdx + 1).trim()
        val end = if (endPart.isEmpty()) null else endPart.toLongOrNull()?.takeIf { it >= start } ?: return null
        return ByteRangeSpec(start, end)
    }

    private fun parseTotalFromContentRange(contentRange: String?): Long? {
        if (contentRange.isNullOrBlank()) return null
        val slash = contentRange.lastIndexOf('/')
        if (slash < 0 || slash + 1 >= contentRange.length) return null
        return contentRange.substring(slash + 1).trim().toLongOrNull()
    }

    private fun readRequestHead(input: InputStream): HttpRequestHead? {
        val requestLine = readAsciiLine(input) ?: return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].trim()
        val target = parts[1].trim()
        val headers = HashMap<String, String>(8)
        while (true) {
            val line = readAsciiLine(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase(Locale.ROOT)] = line.substring(colon + 1).trim()
            }
        }
        return HttpRequestHead(method, target, headers)
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder(128)
        var sawAny = false
        while (true) {
            val b = input.read()
            if (b < 0) return if (sawAny) sb.toString() else null
            sawAny = true
            if (b == '\n'.code) break
            if (b != '\r'.code && sb.length < 8192) {
                sb.append(b.toChar())
            }
        }
        return sb.toString()
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        val map = HashMap<String, String>(4)
        for (pair in query.split('&')) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrDefault(pair.substring(0, idx))
                val v = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrDefault(pair.substring(idx + 1))
                map[k] = v
            }
        }
        return map
    }
}
