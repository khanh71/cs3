package com.lotusstream.sources.khophim

import android.content.ComponentCallbacks2
import com.lagradost.cloudstream3.app
import com.lotusstream.FastHttpClient
import com.lotusstream.LoopbackHttpServer
import com.lotusstream.NguonCApi
import com.lotusstream.NguonCResolver
import com.lotusstream.hls.HlsAdFilter
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Dedicated loopback HTTP/1.1 Keep-Alive proxy (`127.0.0.1`) for KhoPhim / StreamHub HLS playback,
 * powered by the shared [LoopbackHttpServer].
 *
 * Handles all 3 StreamHub PNG-disguised MPEG-TS segment formats verified in `player.js`
 * (`tier=cdn` on `*.ibyteimg.com`, plus `OBF1` and `0x7c`/`0xbc` PNG header formats) with
 * streaming `32 KB` buffer unwrapping, pre-encoded playlist `ByteArray` caching, coalesced
 * `/sub/{subId}.m3u8` materialization, and HTTP `Range` support across both PNG and clean segments.
 */
object KhoPhimStreamProxy : FastHttpClient.MemoryTrimmable {

    private const val PLAYLIST_TTL_MS = 3 * 60 * 60 * 1000L
    private const val CLEANUP_INTERVAL_MS = 30_000L
    private const val MAX_STORED_PLAYLISTS = 48
    private const val STREAM_BUFFER_BYTES = LoopbackHttpServer.STREAM_BUFFER_BYTES
    private const val MAX_PRE_TSXD_BUFFER_BYTES = 256 * 1024
    private const val LEGACY_LOOKAHEAD_AFTER_IEND_BYTES = 4096
    private const val PROXY_MAX_WORKER_THREADS = 20
    private const val PROXY_QUEUE_CAPACITY = 256
    private val PREFERRED_PORTS = intArrayOf(43851, 43852, 43853, 43854)
    private val EMPTY_BYTES = ByteArray(0)

    private fun acquireWorkerBuffer(): ByteArray = LoopbackHttpServer.acquireStreamBuffer()

    private class DirectByteArrayOutputStream(initialCapacity: Int) : ByteArrayOutputStream(initialCapacity) {
        fun rawBuffer(): ByteArray = buf
    }

    private data class LegacyPngHeaderInfo(
        val payloadOffset: Int,
        val xorKey: Int,
    )

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )
    private val URI_ATTR_REGEX = Regex("""URI="([^"]+)"""")

    private class StoredPlaylist(
        val contentBytes: ByteArray,
        val segments: List<String>,
        val referer: String,
        val origin: String,
        val userAgent: String,
        val adFilterEnabled: Boolean,
        val proxyDisguisedSegmentsOnly: Boolean,
        val isMaterialized: Boolean = true,
        @Volatile var lastAccessedAtMs: Long = System.currentTimeMillis(),
    ) {
        fun touch() {
            lastAccessedAtMs = System.currentTimeMillis()
        }
    }

    @Volatile
    internal var customClientOverride: OkHttpClient? = null

    private val playlists = ConcurrentHashMap<String, StoredPlaylist>()
    private val subPlaylistIds = ConcurrentHashMap<String, String>()
    private val lastCleanupAtMs = AtomicLong(0L)

    private val server = LoopbackHttpServer(
        threadNamePrefix = "khophim-stream-proxy",
        maxWorkerThreads = PROXY_MAX_WORKER_THREADS,
        queueCapacity = PROXY_QUEUE_CAPACITY,
        handler = ::dispatchRequest,
    )

    private val proxyClientLock = Any()

    @Volatile
    private var lastBaseClientRef: OkHttpClient? = null

    @Volatile
    private var cachedProxyClient: OkHttpClient? = null

    private val probeClientsByTimeout = ConcurrentHashMap<Long, OkHttpClient>(4)

    fun start(): Int = ensureStarted()

    override fun onTrimMemory(level: Int) {
        when (FastHttpClient.classifyTrimMemory(level)) {
            FastHttpClient.TrimAction.CLEAR_ALL -> trimPlaylistsToMax(keepCount = 2)
            FastHttpClient.TrimAction.TRIM_PARTIAL -> trimPlaylistsToMax(keepCount = 6)
            FastHttpClient.TrimAction.PURGE_EXPIRED -> cleanupExpired(force = true)
            FastHttpClient.TrimAction.NONE -> {}
        }
    }

    private fun trimPlaylistsToMax(keepCount: Int) {
        cleanupExpired(force = true)
        val safeKeep = keepCount.coerceAtLeast(0)
        while (playlists.size > safeKeep) {
            val oldest = playlists.entries.minByOrNull { it.value.lastAccessedAtMs }?.key ?: break
            if (playlists.remove(oldest) == null) break
        }
        val subIter = subPlaylistIds.entries.iterator()
        while (subIter.hasNext()) {
            if (!playlists.containsKey(subIter.next().value)) {
                subIter.remove()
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
            probeClientsByTimeout.clear()
            lastBaseClientRef = null
        }
        if (oldClient != null && oldClient !== customClientOverride) {
            runCatching { oldClient.dispatcher.cancelAll() }
            runCatching { oldClient.dispatcher.executorService.shutdown() }
        }
        playlists.clear()
        subPlaylistIds.clear()
    }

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
            probeClientsByTimeout.clear()
            val dispatcher = FastHttpClient.newDaemonDispatcher(
                threadNamePrefix = "khophim-proxy-http",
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

    private fun getProbeClient(timeoutSec: Long): OkHttpClient {
        val safeTimeout = timeoutSec.coerceAtLeast(1L)
        val base = getProxyClient()
        if (customClientOverride != null) {
            return base.newBuilder()
                .connectTimeout(safeTimeout, TimeUnit.SECONDS)
                .readTimeout(safeTimeout, TimeUnit.SECONDS)
                .build()
        }
        probeClientsByTimeout[safeTimeout]?.let { return it }
        val built = base.newBuilder()
            .connectTimeout(safeTimeout, TimeUnit.SECONDS)
            .readTimeout(safeTimeout, TimeUnit.SECONDS)
            .build()
        if (probeClientsByTimeout.size < 8) {
            probeClientsByTimeout.putIfAbsent(safeTimeout, built)?.let { return it }
        }
        return built
    }

    private fun ensureStarted(): Int {
        FastHttpClient.registerTrimmable(this)
        return server.ensureStarted(PREFERRED_PORTS)
    }

    /**
     * Registers a verified `#EXTM3U` playlist and returns a local `http://127.0.0.1:<port>/pl/<id>.m3u8` URL.
     */
    fun registerPlaylist(
        rawM3u8: String,
        basePlaylistUrl: String,
        referer: String,
        userAgent: String = NguonCApi.USER_AGENT,
        adFilterEnabled: Boolean = false,
        proxyDisguisedSegmentsOnly: Boolean = false,
    ): String {
        val localPort = ensureStarted()
        cleanupExpired(force = false)

        val id = UUID.randomUUID().toString().replace("-", "")
        val stored = buildStoredPlaylist(
            id = id,
            localPort = localPort,
            rawM3u8 = rawM3u8,
            basePlaylistUrl = basePlaylistUrl,
            referer = referer,
            userAgent = userAgent,
            adFilterEnabled = adFilterEnabled,
            proxyDisguisedSegmentsOnly = proxyDisguisedSegmentsOnly,
        )
        playlists[id] = stored
        return "http://127.0.0.1:$localPort/pl/$id.m3u8"
    }

    private fun buildStoredPlaylist(
        id: String,
        localPort: Int,
        rawM3u8: String,
        basePlaylistUrl: String,
        referer: String,
        userAgent: String,
        adFilterEnabled: Boolean,
        proxyDisguisedSegmentsOnly: Boolean,
    ): StoredPlaylist {
        val filteredM3u8 = if (adFilterEnabled) {
            HlsAdFilter.filterAds(rawM3u8, basePlaylistUrl)
        } else {
            rawM3u8
        }

        // Parse base URL ONCE before iterating segments instead of re-parsing per line!
        val baseHttpUrl = basePlaylistUrl.toHttpUrlOrNull()
        val baseUri = if (baseHttpUrl == null) runCatching { URI(basePlaylistUrl) }.getOrNull() else null
        val baseScheme = baseHttpUrl?.scheme ?: basePlaylistUrl.substringBefore("://", "https")

        val segments = ArrayList<String>(256)
        val out = StringBuilder(filteredM3u8.length + 1024)
        var expectVariantStream = false

        for (line in filteredM3u8.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                out.append('\n')
                continue
            }
            if (trimmed.startsWith("#")) {
                if (trimmed.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                    expectVariantStream = true
                }
                val isSubPlaylistTag = trimmed.startsWith("#EXT-X-MEDIA", ignoreCase = true) ||
                    trimmed.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true)

                if (trimmed.contains("URI=\"")) {
                    val rewrittenTag = URI_ATTR_REGEX.replace(trimmed) { m ->
                        val resolvedAttrUrl = resolveRelativeUrl(baseHttpUrl, baseUri, baseScheme, m.groupValues[1])
                        if (isSubPlaylistTag || isNestedPlaylistUrl(resolvedAttrUrl)) {
                            val subId = registerSubPlaylistTarget(
                                targetUrl = resolvedAttrUrl,
                                parentReferer = referer,
                                userAgent = userAgent,
                                adFilterEnabled = adFilterEnabled,
                                proxyDisguisedSegmentsOnly = proxyDisguisedSegmentsOnly,
                            )
                            "URI=\"http://127.0.0.1:$localPort/sub/$subId.m3u8\""
                        } else if (!proxyDisguisedSegmentsOnly || isLikelyDisguisedSegmentUrl(resolvedAttrUrl)) {
                            val idx = segments.size
                            segments.add(resolvedAttrUrl)
                            "URI=\"http://127.0.0.1:$localPort/seg/$id/$idx.bin\""
                        } else {
                            "URI=\"$resolvedAttrUrl\""
                        }
                    }
                    out.append(rewrittenTag).append('\n')
                } else {
                    out.append(trimmed).append('\n')
                }
                continue
            }

            val isVariant = expectVariantStream || isNestedPlaylistUrl(trimmed)
            expectVariantStream = false
            val resolvedUrl = resolveRelativeUrl(baseHttpUrl, baseUri, baseScheme, trimmed)
            if (isVariant || isNestedPlaylistUrl(resolvedUrl)) {
                val subId = registerSubPlaylistTarget(
                    targetUrl = resolvedUrl,
                    parentReferer = referer,
                    userAgent = userAgent,
                    adFilterEnabled = adFilterEnabled,
                    proxyDisguisedSegmentsOnly = proxyDisguisedSegmentsOnly,
                )
                out.append("http://127.0.0.1:").append(localPort).append("/sub/").append(subId).append(".m3u8\n")
            } else if (!proxyDisguisedSegmentsOnly || isLikelyDisguisedSegmentUrl(resolvedUrl)) {
                val idx = segments.size
                segments.add(resolvedUrl)
                out.append("http://127.0.0.1:").append(localPort).append("/seg/").append(id).append('/').append(idx).append(".ts\n")
            } else {
                out.append(resolvedUrl).append('\n')
            }
        }

        val origin = NguonCResolver.extractOrigin(referer)
            ?: NguonCResolver.extractOrigin(basePlaylistUrl)
            ?: KhoPhimConfig.DEFAULT_EMBED_ORIGIN

        return StoredPlaylist(
            contentBytes = out.toString().toByteArray(StandardCharsets.UTF_8),
            segments = segments,
            referer = referer,
            origin = origin,
            userAgent = userAgent,
            adFilterEnabled = adFilterEnabled,
            proxyDisguisedSegmentsOnly = proxyDisguisedSegmentsOnly,
            isMaterialized = true,
        )
    }

    private fun registerSubPlaylistTarget(
        targetUrl: String,
        parentReferer: String,
        userAgent: String,
        adFilterEnabled: Boolean,
        proxyDisguisedSegmentsOnly: Boolean,
    ): String {
        val key = "$targetUrl|$parentReferer|$adFilterEnabled|$proxyDisguisedSegmentsOnly"
        subPlaylistIds[key]?.let { existingId ->
            if (playlists.containsKey(existingId)) return existingId
        }
        val subId = UUID.randomUUID().toString().replace("-", "")
        val origin = NguonCResolver.extractOrigin(parentReferer) ?: KhoPhimConfig.DEFAULT_EMBED_ORIGIN
        val placeholder = StoredPlaylist(
            contentBytes = EMPTY_BYTES,
            segments = listOf(targetUrl),
            referer = parentReferer,
            origin = origin,
            userAgent = userAgent,
            adFilterEnabled = adFilterEnabled,
            proxyDisguisedSegmentsOnly = proxyDisguisedSegmentsOnly,
            isMaterialized = false,
        )
        playlists[subId] = placeholder
        val winnerId = subPlaylistIds.putIfAbsent(key, subId)
        if (winnerId != null && winnerId != subId && playlists.containsKey(winnerId)) {
            playlists.remove(subId, placeholder)
            return winnerId
        }
        return subId
    }

    private fun dispatchRequest(
        req: LoopbackHttpServer.HttpRequestHead,
        output: OutputStream,
        keepAlive: Boolean,
    ): Boolean {
        val headOnly = req.isHead
        val cleanPath = req.path.trim()

        return when {
            cleanPath.startsWith("/pl/") && cleanPath.endsWith(".m3u8") -> {
                val id = cleanPath.removePrefix("/pl/").removeSuffix(".m3u8")
                val pl = playlists[id]
                if (pl == null || !pl.isMaterialized || pl.contentBytes.isEmpty()) {
                    LoopbackHttpServer.writeSimpleStatus(output, 404, "Playlist Not Found", headOnly, keepAlive)
                } else {
                    pl.touch()
                    LoopbackHttpServer.writeBytesResponse(
                        output = output,
                        code = 200,
                        reason = "OK",
                        contentType = "application/vnd.apple.mpegurl; charset=utf-8",
                        body = pl.contentBytes,
                        headOnly = headOnly,
                        keepAlive = keepAlive,
                        noStoreCache = true,
                    )
                }
            }
            cleanPath.startsWith("/sub/") && cleanPath.endsWith(".m3u8") -> {
                val subId = cleanPath.removePrefix("/sub/").removeSuffix(".m3u8")
                val meta = playlists[subId]
                    ?: return LoopbackHttpServer.writeSimpleStatus(output, 404, "Sub-Playlist Not Found", headOnly, keepAlive)
                meta.touch()
                if (meta.isMaterialized && meta.contentBytes.isNotEmpty()) {
                    return LoopbackHttpServer.writeBytesResponse(
                        output = output,
                        code = 200,
                        reason = "OK",
                        contentType = "application/vnd.apple.mpegurl; charset=utf-8",
                        body = meta.contentBytes,
                        headOnly = headOnly,
                        keepAlive = keepAlive,
                        noStoreCache = true,
                    )
                }
                val targetUrl = meta.segments.firstOrNull()
                if (targetUrl.isNullOrBlank()) {
                    LoopbackHttpServer.writeSimpleStatus(output, 404, "Missing Target", headOnly, keepAlive)
                } else {
                    serveAndMaterializeSubPlaylist(subId, targetUrl, meta, output, headOnly, keepAlive)
                }
            }
            cleanPath.startsWith("/seg/") -> {
                val rest = cleanPath.removePrefix("/seg/")
                val slashIdx = rest.indexOf('/')
                if (slashIdx <= 0) {
                    return LoopbackHttpServer.writeSimpleStatus(output, 400, "Bad Segment Path", headOnly, keepAlive)
                }
                val plId = rest.substring(0, slashIdx)
                val segFile = rest.substring(slashIdx + 1)
                val segIdx = segFile.substringBefore('.').toIntOrNull()
                val pl = playlists[plId]
                if (pl == null || !pl.isMaterialized || segIdx == null || segIdx !in pl.segments.indices) {
                    return LoopbackHttpServer.writeSimpleStatus(output, 404, "Segment Not Found", headOnly, keepAlive)
                }
                pl.touch()
                val segUrl = pl.segments[segIdx]
                val isKeyOrMap = segFile.endsWith(".bin")
                val rangeHeader = req.headers["range"]
                streamUnwrappedSegment(
                    segUrl = segUrl,
                    playlist = pl,
                    rangeHeader = rangeHeader,
                    isBinaryAsset = isKeyOrMap,
                    headOnly = headOnly,
                    keepAlive = keepAlive,
                    output = output,
                )
            }
            else -> LoopbackHttpServer.writeSimpleStatus(output, 404, "Not Found", headOnly, keepAlive)
        }
    }

    private class UpstreamStatusException(val code: Int, val reason: String) : IOException("$code $reason")

    /**
     * Coalesces concurrent `HEAD` + `GET` requests for the same `subId` via `synchronized(meta)`
     * so upstream variant `.m3u8` download & ad-filtering execute strictly once per sub-playlist.
     */
    private fun serveAndMaterializeSubPlaylist(
        subId: String,
        targetUrl: String,
        meta: StoredPlaylist,
        output: OutputStream,
        headOnly: Boolean,
        keepAlive: Boolean,
    ): Boolean {
        val result: Result<ByteArray> = synchronized(meta) {
            val current = playlists[subId]
            if (current != null && current.isMaterialized && current.contentBytes.isNotEmpty()) {
                current.touch()
                return@synchronized Result.success(current.contentBytes)
            }

            val req = Request.Builder()
                .url(targetUrl)
                .get()
                .header("User-Agent", meta.userAgent)
                .header("Referer", meta.referer)
                .header("Accept", "application/vnd.apple.mpegurl,application/x-mpegURL,*/*")
                .build()

            val call = getProxyClient().newCall(req)
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        return@synchronized Result.failure(UpstreamStatusException(resp.code, "Upstream Error"))
                    }
                    val rawBody = resp.body.string().trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                    if (!rawBody.startsWith("#EXTM3U", ignoreCase = true)) {
                        return@synchronized Result.failure(UpstreamStatusException(502, "Invalid Sub-Playlist"))
                    }
                    val effectiveBase = resp.request.url.toString()
                    val materialized = buildStoredPlaylist(
                        id = subId,
                        localPort = ensureStarted(),
                        rawM3u8 = rawBody,
                        basePlaylistUrl = effectiveBase,
                        referer = meta.referer,
                        userAgent = meta.userAgent,
                        adFilterEnabled = meta.adFilterEnabled,
                        proxyDisguisedSegmentsOnly = meta.proxyDisguisedSegmentsOnly,
                    )
                    playlists[subId] = materialized
                    Result.success(materialized.contentBytes)
                }
            } catch (t: Throwable) {
                call.cancel()
                Result.failure(t)
            }
        }

        return result.fold(
            onSuccess = { bytes ->
                LoopbackHttpServer.writeBytesResponse(
                    output = output,
                    code = 200,
                    reason = "OK",
                    contentType = "application/vnd.apple.mpegurl; charset=utf-8",
                    body = bytes,
                    headOnly = headOnly,
                    keepAlive = keepAlive,
                    noStoreCache = true,
                )
            },
            onFailure = { err ->
                if (err is UpstreamStatusException) {
                    LoopbackHttpServer.writeSimpleStatus(output, err.code, err.reason, headOnly, keepAlive)
                } else {
                    false
                }
            },
        )
    }

    internal suspend fun probeSegmentHeaderBytes(
        segUrl: String,
        headers: Map<String, String>,
        byteCount: Int = 16,
        timeoutSec: Long = 8L,
    ): Pair<Int, ByteArray>? {
        val safeCount = byteCount.coerceIn(4, 4096)
        val client = getProbeClient(timeoutSec)
        val reqBuilder = Request.Builder()
            .url(segUrl)
            .get()
            .header("Range", "bytes=0-${safeCount - 1}")
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        val call = client.newCall(reqBuilder.build())
        val response = try {
            awaitProbeCall(call)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return null
        }

        return try {
            response.use { resp ->
                val stream = resp.body.byteStream()
                val buf = ByteArray(safeCount)
                val n = readUpTo(stream, buf, 0, safeCount)
                val slice = if (n == safeCount) buf else if (n > 0) buf.copyOf(n) else ByteArray(0)

                val contentLen = resp.body.contentLength()
                if (resp.code == 206 || (contentLen in 0L..(safeCount + 64L))) {
                    var leftover = 0
                    while (leftover < 64 && stream.read() >= 0) {
                        leftover++
                    }
                } else {
                    call.cancel()
                }
                resp.code to slice
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            call.cancel()
            throw ce
        } catch (_: Throwable) {
            call.cancel()
            null
        }
    }

    private suspend fun awaitProbeCall(call: Call): Response = suspendCancellableCoroutine { cont ->
        val cancelled = AtomicBoolean(false)
        val pendingResponse = AtomicReference<Response?>(null)

        cont.invokeOnCancellation {
            cancelled.set(true)
            runCatching { call.cancel() }
            pendingResponse.getAndSet(null)?.close()
        }

        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!cancelled.get() && cont.isActive) {
                    cont.resumeWith(Result.failure(e))
                }
            }

            override fun onResponse(call: Call, response: Response) {
                pendingResponse.set(response)
                if (cancelled.get() || !cont.isActive) {
                    pendingResponse.getAndSet(null)?.close()
                    return
                }
                pendingResponse.set(null)
                cont.resumeWith(Result.success(response))
            }
        })
    }

    private fun isCorruptedImageOrHtmlMagic(magic: ByteArray, len: Int): Boolean {
        if (len <= 0) return true
        if (len < 3) return false
        val b0 = magic[0].toInt() and 0xFF
        val b1 = magic[1].toInt() and 0xFF
        val b2 = magic[2].toInt() and 0xFF
        val b3 = if (len >= 4) magic[3].toInt() and 0xFF else 0
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return true
        if (len >= 4 && b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return true
        if (len >= 4 && b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46) return true
        if (b0 == '<'.code && (b1 == '!'.code || b1 == 'h'.code || b1 == 'H'.code)) return true
        return false
    }

    private fun isExplicitCleanMediaExtension(url: String): Boolean {
        val cleanPath = url.substringBefore('?').substringBefore('#')
        val dot = cleanPath.lastIndexOf('.')
        if (dot < 0) return false
        return when (cleanPath.substring(dot + 1).lowercase(Locale.ROOT)) {
            "ts", "m4s", "mp4", "aac", "cmfv", "cmfa" -> true
            else -> false
        }
    }

    private fun streamUnwrappedSegment(
        segUrl: String,
        playlist: StoredPlaylist,
        rangeHeader: String?,
        isBinaryAsset: Boolean,
        headOnly: Boolean,
        keepAlive: Boolean,
        output: OutputStream,
    ): Boolean {
        val isThirdPartyImageCdn = segUrl.contains("ibyteimg.com", ignoreCase = true) ||
            segUrl.contains("tiktokcdn", ignoreCase = true)
        val reqBuilder = Request.Builder()
            .url(segUrl)
            .get()
            .header("User-Agent", playlist.userAgent)
            .header("Accept", "*/*")

        if (!isThirdPartyImageCdn) {
            reqBuilder.header("Referer", playlist.referer)
            reqBuilder.header("Origin", playlist.origin)
        }

        val parsedRange = LoopbackHttpServer.parseByteRange(rangeHeader)
        val canForwardRangeDirectly = isBinaryAsset || isExplicitCleanMediaExtension(segUrl)
        if (canForwardRangeDirectly) {
            if (parsedRange != null && !headOnly) {
                val rangeVal = if (parsedRange.endInclusive != null) {
                    "bytes=${parsedRange.start}-${parsedRange.endInclusive}"
                } else {
                    "bytes=${parsedRange.start}-"
                }
                reqBuilder.header("Range", rangeVal)
            }
            if (headOnly && parsedRange == null) {
                reqBuilder.head()
            }
        }

        val call: Call = getProxyClient().newCall(reqBuilder.build())
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) {
                    return LoopbackHttpServer.writeSimpleStatus(output, resp.code, "Segment Upstream Error", headOnly, keepAlive)
                }
                val body = resp.body
                val contentType = if (isBinaryAsset) "application/octet-stream" else "video/mp2t"

                // Direct passthrough for `.bin` assets AND clean segments where upstream already honored `206` or `HEAD`
                if (isBinaryAsset || resp.code == 206 || (headOnly && canForwardRangeDirectly && parsedRange == null)) {
                    return streamDirectOrSlicedAssetResponse(resp, contentType, parsedRange, headOnly, keepAlive, call, output)
                }

                val upstreamContentLen = resp.header("Content-Length")?.toLongOrNull() ?: body.contentLength()
                val upstreamIn = BufferedInputStream(body.byteStream(), STREAM_BUFFER_BYTES)
                val magic = ByteArray(8)
                val magicRead = readUpTo(upstreamIn, magic, 0, 8)
                if (magicRead < 8 || !matchesPngSignature(magic)) {
                    if (isCorruptedImageOrHtmlMagic(magic, magicRead)) {
                        return LoopbackHttpServer.writeSimpleStatus(output, 502, "Corrupted Non-Video Segment", headOnly, keepAlive)
                    }
                    // Clean direct MPEG-TS / fMP4 segment: supports both full `200 OK` and `206 Partial Content` Range slicing!
                    val payloadTotal = upstreamContentLen.takeIf { it >= magicRead }
                    return streamBufferedPrefixAndRemainingXor(
                        prefixBuf = magic,
                        prefixOffset = 0,
                        prefixLength = magicRead,
                        upstreamIn = upstreamIn,
                        payloadTotal = payloadTotal,
                        xorKey = 0,
                        contentType = contentType,
                        range = parsedRange,
                        headOnly = headOnly,
                        keepAlive = keepAlive,
                        activeCall = call,
                        output = output,
                    )
                }

                // PNG-disguised segment (`89 50 4E 47 0D 0A 1A 0A`):
                val preBuffer = DirectByteArrayOutputStream(2048).apply { write(magic, 0, 8) }
                var totalUpstreamConsumed = 8L
                var preBufferOverflowed = false
                val chunkHeader = ByteArray(8)

                while (true) {
                    val hdrRead = readUpTo(upstreamIn, chunkHeader, 0, 8)
                    if (hdrRead < 8) {
                        if (hdrRead > 0) {
                            totalUpstreamConsumed += hdrRead
                            if (!preBufferOverflowed && preBuffer.size() + hdrRead <= MAX_PRE_TSXD_BUFFER_BYTES) {
                                preBuffer.write(chunkHeader, 0, hdrRead)
                            } else {
                                preBufferOverflowed = true
                            }
                        }
                        break
                    }
                    totalUpstreamConsumed += 8L
                    if (!preBufferOverflowed && preBuffer.size() + 8 <= MAX_PRE_TSXD_BUFFER_BYTES) {
                        preBuffer.write(chunkHeader, 0, 8)
                    } else {
                        preBufferOverflowed = true
                    }

                    val chunkLen = readBigEndianInt(chunkHeader, 0)
                    if (chunkLen < 0) break
                    val c0 = chunkHeader[4].toInt() and 0xFF
                    val c1 = chunkHeader[5].toInt() and 0xFF
                    val c2 = chunkHeader[6].toInt() and 0xFF
                    val c3 = chunkHeader[7].toInt() and 0xFF

                    // Check for "tsXd" (0x74, 0x73, 0x58, 0x64)
                    if (c0 == 0x74 && c1 == 0x73 && c2 == 0x58 && c3 == 0x64) {
                        if (chunkLen < 1) {
                            return LoopbackHttpServer.writeSimpleStatus(output, 502, "Empty tsXd Chunk", headOnly, keepAlive)
                        }
                        val xorKey = upstreamIn.read()
                        if (xorKey < 0) {
                            return LoopbackHttpServer.writeSimpleStatus(output, 502, "Truncated tsXd Key", headOnly, keepAlive)
                        }
                        val payloadTotal = (chunkLen - 1).toLong()
                        return streamXorPayload(
                            upstreamIn = upstreamIn,
                            payloadTotal = payloadTotal,
                            xorKey = xorKey and 0xFF,
                            contentType = contentType,
                            range = parsedRange,
                            headOnly = headOnly,
                            keepAlive = keepAlive,
                            activeCall = call,
                            output = output,
                        )
                    }

                    // Check for "IEND" (0x49, 0x45, 0x4E, 0x44)
                    if (c0 == 0x49 && c1 == 0x45 && c2 == 0x4E && c3 == 0x44) {
                        val iendSkip = chunkLen.toLong() + 4L
                        val consumedIend = skipOrBufferBounded(upstreamIn, iendSkip, preBuffer, !preBufferOverflowed)
                        totalUpstreamConsumed += consumedIend.first
                        if (consumedIend.second) preBufferOverflowed = true

                        if (!preBufferOverflowed) {
                            val room = minOf(
                                LEGACY_LOOKAHEAD_AFTER_IEND_BYTES,
                                (MAX_PRE_TSXD_BUFFER_BYTES - preBuffer.size()).coerceAtLeast(0),
                            )
                            if (room > 0) {
                                val scratch = acquireWorkerBuffer()
                                val n = readUpTo(upstreamIn, scratch, 0, room)
                                if (n > 0) {
                                    preBuffer.write(scratch, 0, n)
                                    totalUpstreamConsumed += n
                                }
                            }
                        } else {
                            val tailBuf = acquireWorkerBuffer()
                            val tailLen = readUpTo(upstreamIn, tailBuf, 0, LEGACY_LOOKAHEAD_AFTER_IEND_BYTES)
                            val tsOff = findMpegTsSyncInSlice(tailBuf, 0, tailLen)
                            if (tsOff >= 0) {
                                val headerTotal = totalUpstreamConsumed + tsOff
                                val payloadTotal = if (upstreamContentLen > headerTotal) upstreamContentLen - headerTotal else null
                                return streamBufferedPrefixAndRemainingXor(
                                    prefixBuf = tailBuf,
                                    prefixOffset = tsOff,
                                    prefixLength = tailLen - tsOff,
                                    upstreamIn = upstreamIn,
                                    payloadTotal = payloadTotal,
                                    xorKey = 0,
                                    contentType = contentType,
                                    range = parsedRange,
                                    headOnly = headOnly,
                                    keepAlive = keepAlive,
                                    activeCall = call,
                                    output = output,
                                )
                            }
                        }
                        break
                    }

                    val toSkip = chunkLen.toLong() + 4L
                    val consumed = skipOrBufferBounded(upstreamIn, toSkip, preBuffer, !preBufferOverflowed)
                    totalUpstreamConsumed += consumed.first
                    if (consumed.second) preBufferOverflowed = true
                }

                if (!preBufferOverflowed && preBuffer.size() < 0xBC + 377) {
                    val needed = (0xBC + 377) - preBuffer.size()
                    val scratch = acquireWorkerBuffer()
                    val n = readUpTo(upstreamIn, scratch, 0, needed)
                    if (n > 0) {
                        preBuffer.write(scratch, 0, n)
                        totalUpstreamConsumed += n
                    }
                }

                val rawPre = preBuffer.rawBuffer()
                val preLen = preBuffer.size()
                val legacyInfo = detectLegacyPngHeader(rawPre, preLen)
                return if (legacyInfo != null && !preBufferOverflowed) {
                    val payloadTotal = if (upstreamContentLen > legacyInfo.payloadOffset) {
                        upstreamContentLen - legacyInfo.payloadOffset
                    } else {
                        null
                    }
                    streamBufferedPrefixAndRemainingXor(
                        prefixBuf = rawPre,
                        prefixOffset = legacyInfo.payloadOffset,
                        prefixLength = preLen - legacyInfo.payloadOffset,
                        upstreamIn = upstreamIn,
                        payloadTotal = payloadTotal,
                        xorKey = legacyInfo.xorKey,
                        contentType = contentType,
                        range = parsedRange,
                        headOnly = headOnly,
                        keepAlive = keepAlive,
                        activeCall = call,
                        output = output,
                    )
                } else {
                    call.cancel()
                    LoopbackHttpServer.writeSimpleStatus(output, 502, "Unrecognized PNG Segment Format", headOnly, keepAlive)
                }
            }
        } catch (_: Throwable) {
            call.cancel()
            return false
        }
    }

    private fun streamDirectOrSlicedAssetResponse(
        resp: Response,
        contentType: String,
        range: LoopbackHttpServer.ByteRangeSpec?,
        headOnly: Boolean,
        keepAlive: Boolean,
        activeCall: Call,
        output: OutputStream,
    ): Boolean {
        val body = resp.body
        val upstreamLen = resp.header("Content-Length")?.toLongOrNull() ?: body.contentLength()
        val buf = acquireWorkerBuffer()

        if (resp.code == 206) {
            val contentRange = resp.header("Content-Range")
            val usedKa = LoopbackHttpServer.writeResponseHeaders(
                output = output,
                code = 206,
                reason = "Partial Content",
                contentType = contentType,
                contentLength = upstreamLen,
                keepAlive = keepAlive,
                headOnly = headOnly,
                contentRange = contentRange,
                noStoreCache = true,
            )
            var written = 0L
            if (!headOnly) {
                val stream = body.byteStream()
                while (true) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    written += n
                }
            } else {
                activeCall.cancel()
            }
            output.flush()
            return usedKa && (headOnly || (upstreamLen >= 0L && written == upstreamLen))
        }

        if (range != null && upstreamLen >= 0L) {
            if (range.start >= upstreamLen) {
                activeCall.cancel()
                return LoopbackHttpServer.writeSimpleStatus(output, 416, "Range Not Satisfiable", headOnly, keepAlive)
            }
            val endInclusive = (range.endInclusive ?: (upstreamLen - 1L)).coerceAtMost(upstreamLen - 1L)
            if (endInclusive < range.start) {
                activeCall.cancel()
                return LoopbackHttpServer.writeSimpleStatus(output, 416, "Range Not Satisfiable", headOnly, keepAlive)
            }
            val sliceLen = endInclusive - range.start + 1L
            val usedKa = LoopbackHttpServer.writeResponseHeaders(
                output = output,
                code = 206,
                reason = "Partial Content",
                contentType = contentType,
                contentLength = sliceLen,
                keepAlive = keepAlive,
                headOnly = headOnly,
                contentRange = "bytes ${range.start}-$endInclusive/$upstreamLen",
                noStoreCache = true,
            )
            var written = 0L
            if (!headOnly) {
                val stream = body.byteStream()
                skipFully(stream, range.start)
                written = pipeXorExact(stream, output, sliceLen, xorKey = 0)
                if (endInclusive < upstreamLen - 1L) {
                    activeCall.cancel()
                }
            } else {
                activeCall.cancel()
            }
            output.flush()
            return usedKa && (headOnly || written == sliceLen)
        }

        val usedKa = LoopbackHttpServer.writeResponseHeaders(
            output = output,
            code = 200,
            reason = "OK",
            contentType = contentType,
            contentLength = upstreamLen,
            keepAlive = keepAlive,
            headOnly = headOnly,
            noStoreCache = true,
        )
        var written = 0L
        if (!headOnly) {
            val stream = body.byteStream()
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                output.write(buf, 0, n)
                written += n
            }
        }
        output.flush()
        return usedKa && (headOnly || (upstreamLen >= 0L && written == upstreamLen))
    }

    private fun streamBufferedPrefixAndRemainingXor(
        prefixBuf: ByteArray,
        prefixOffset: Int,
        prefixLength: Int,
        upstreamIn: InputStream,
        payloadTotal: Long?,
        xorKey: Int,
        contentType: String,
        range: LoopbackHttpServer.ByteRangeSpec?,
        headOnly: Boolean,
        keepAlive: Boolean,
        activeCall: Call,
        output: OutputStream,
    ): Boolean {
        if (xorKey != 0 && prefixLength > 0) {
            val keyByte = xorKey.toByte()
            for (i in prefixOffset until (prefixOffset + prefixLength)) {
                prefixBuf[i] = (prefixBuf[i].toInt() xor keyByte.toInt()).toByte()
            }
        }

        if (range != null && payloadTotal != null && payloadTotal >= 0L) {
            if (range.start >= payloadTotal) {
                activeCall.cancel()
                return LoopbackHttpServer.writeSimpleStatus(output, 416, "Range Not Satisfiable", headOnly, keepAlive)
            }
            val endInclusive = (range.endInclusive ?: (payloadTotal - 1L)).coerceAtMost(payloadTotal - 1L)
            if (endInclusive < range.start) {
                activeCall.cancel()
                return LoopbackHttpServer.writeSimpleStatus(output, 416, "Range Not Satisfiable", headOnly, keepAlive)
            }
            val sliceLen = endInclusive - range.start + 1L
            val usedKa = LoopbackHttpServer.writeResponseHeaders(
                output = output,
                code = 206,
                reason = "Partial Content",
                contentType = contentType,
                contentLength = sliceLen,
                keepAlive = keepAlive,
                headOnly = headOnly,
                contentRange = "bytes ${range.start}-$endInclusive/$payloadTotal",
                noStoreCache = true,
            )
            var totalWritten = 0L
            if (!headOnly) {
                var remaining = sliceLen
                if (range.start < prefixLength) {
                    val startInPrefix = range.start.toInt()
                    val fromPrefix = minOf((prefixLength - startInPrefix).toLong(), remaining).toInt()
                    output.write(prefixBuf, prefixOffset + startInPrefix, fromPrefix)
                    remaining -= fromPrefix.toLong()
                    totalWritten += fromPrefix
                } else {
                    skipFully(upstreamIn, range.start - prefixLength.toLong())
                }
                if (remaining > 0L) {
                    totalWritten += pipeXorExact(upstreamIn, output, remaining, xorKey)
                }
                if (endInclusive < payloadTotal - 1L) {
                    activeCall.cancel()
                }
            } else {
                activeCall.cancel()
            }
            output.flush()
            return usedKa && (headOnly || totalWritten == sliceLen)
        }

        val expectedLen = payloadTotal ?: -1L
        val usedKa = LoopbackHttpServer.writeResponseHeaders(
            output = output,
            code = 200,
            reason = "OK",
            contentType = contentType,
            contentLength = expectedLen,
            keepAlive = keepAlive,
            headOnly = headOnly,
            noStoreCache = true,
        )
        var totalWritten = 0L
        if (!headOnly) {
            if (prefixLength > 0) {
                output.write(prefixBuf, prefixOffset, prefixLength)
                totalWritten += prefixLength
            }
            if (payloadTotal != null && payloadTotal >= 0L) {
                val rem = (payloadTotal - prefixLength.toLong()).coerceAtLeast(0L)
                if (rem > 0L) {
                    totalWritten += pipeXorExact(upstreamIn, output, rem, xorKey)
                }
            } else {
                pipeXorUntilEof(upstreamIn, output, xorKey)
            }
        } else {
            activeCall.cancel()
        }
        output.flush()
        return usedKa && (headOnly || (expectedLen >= 0L && totalWritten == expectedLen))
    }

    private fun streamXorPayload(
        upstreamIn: InputStream,
        payloadTotal: Long,
        xorKey: Int,
        contentType: String,
        range: LoopbackHttpServer.ByteRangeSpec?,
        headOnly: Boolean,
        keepAlive: Boolean,
        activeCall: Call,
        output: OutputStream,
    ): Boolean {
        if (range != null) {
            if (range.start >= payloadTotal) {
                activeCall.cancel()
                return LoopbackHttpServer.writeSimpleStatus(output, 416, "Range Not Satisfiable", headOnly, keepAlive)
            }
            val endInclusive = (range.endInclusive ?: (payloadTotal - 1L)).coerceAtMost(payloadTotal - 1L)
            if (endInclusive < range.start) {
                activeCall.cancel()
                return LoopbackHttpServer.writeSimpleStatus(output, 416, "Range Not Satisfiable", headOnly, keepAlive)
            }
            val sliceLen = endInclusive - range.start + 1L
            val usedKa = LoopbackHttpServer.writeResponseHeaders(
                output = output,
                code = 206,
                reason = "Partial Content",
                contentType = contentType,
                contentLength = sliceLen,
                keepAlive = keepAlive,
                headOnly = headOnly,
                contentRange = "bytes ${range.start}-$endInclusive/$payloadTotal",
                noStoreCache = true,
            )
            var written = 0L
            if (!headOnly) {
                skipFully(upstreamIn, range.start)
                written = pipeXorExact(upstreamIn, output, sliceLen, xorKey)
                if (endInclusive < payloadTotal - 1L) {
                    activeCall.cancel()
                }
            } else {
                activeCall.cancel()
            }
            output.flush()
            return usedKa && (headOnly || written == sliceLen)
        }

        val usedKa = LoopbackHttpServer.writeResponseHeaders(
            output = output,
            code = 200,
            reason = "OK",
            contentType = contentType,
            contentLength = payloadTotal,
            keepAlive = keepAlive,
            headOnly = headOnly,
            noStoreCache = true,
        )
        var written = 0L
        if (!headOnly) {
            written = pipeXorExact(upstreamIn, output, payloadTotal, xorKey)
        } else {
            activeCall.cancel()
        }
        output.flush()
        return usedKa && (headOnly || written == payloadTotal)
    }

    private fun pipeXorExact(
        upstreamIn: InputStream,
        output: OutputStream,
        byteCount: Long,
        xorKey: Int,
    ): Long {
        val buf = acquireWorkerBuffer()
        var remaining = byteCount
        var written = 0L
        val keyByte = xorKey.toByte()
        while (remaining > 0L) {
            val want = minOf(remaining, buf.size.toLong()).toInt()
            val n = upstreamIn.read(buf, 0, want)
            if (n <= 0) break
            if (xorKey != 0) {
                for (i in 0 until n) {
                    buf[i] = (buf[i].toInt() xor keyByte.toInt()).toByte()
                }
            }
            output.write(buf, 0, n)
            remaining -= n.toLong()
            written += n.toLong()
        }
        return written
    }

    private fun pipeXorUntilEof(
        upstreamIn: InputStream,
        output: OutputStream,
        xorKey: Int,
    ) {
        val buf = acquireWorkerBuffer()
        val keyByte = xorKey.toByte()
        while (true) {
            val n = upstreamIn.read(buf)
            if (n <= 0) break
            if (xorKey != 0) {
                for (i in 0 until n) {
                    buf[i] = (buf[i].toInt() xor keyByte.toInt()).toByte()
                }
            }
            output.write(buf, 0, n)
        }
    }

    internal class ByteSlice(
        val bytes: ByteArray,
        val offset: Int,
        val length: Int,
    )

    internal fun unwrapPngSegmentBytes(raw: ByteArray): ByteSlice? {
        if (raw.size >= 8 && !matchesPngSignature(raw)) {
            return ByteSlice(raw, 0, raw.size)
        }
        if (raw.size < 16) return null

        var off = 8
        while (off + 8 < raw.size) {
            val chunkLen = readBigEndianInt(raw, off)
            if (chunkLen < 0 || off + 8 + chunkLen > raw.size) break
            val c0 = raw[off + 4].toInt() and 0xFF
            val c1 = raw[off + 5].toInt() and 0xFF
            val c2 = raw[off + 6].toInt() and 0xFF
            val c3 = raw[off + 7].toInt() and 0xFF
            if (c0 == 0x74 && c1 == 0x73 && c2 == 0x58 && c3 == 0x64) {
                if (chunkLen < 1) return null
                val xorKey = raw[off + 8].toInt() and 0xFF
                val payloadLen = chunkLen - 1
                if (xorKey == 0) {
                    return ByteSlice(raw, off + 9, payloadLen)
                }
                val out = ByteArray(payloadLen) { idx ->
                    (raw[off + 9 + idx].toInt() xor xorKey).toByte()
                }
                return ByteSlice(out, 0, payloadLen)
            }
            if (c0 == 0x49 && c1 == 0x45 && c2 == 0x4E && c3 == 0x44) break
            off += 12 + chunkLen
        }

        val info = detectLegacyPngHeader(raw, raw.size) ?: return null
        val len = raw.size - info.payloadOffset
        if (info.xorKey == 0) {
            return ByteSlice(raw, info.payloadOffset, len)
        }
        val out = ByteArray(len) { idx ->
            (raw[info.payloadOffset + idx].toInt() xor info.xorKey).toByte()
        }
        return ByteSlice(out, 0, len)
    }

    private fun detectLegacyPngHeader(raw: ByteArray, length: Int): LegacyPngHeaderInfo? {
        if (length <= 0xBC) return null

        if ((raw[0x46].toInt() and 0xFF) == 0x4F &&
            (raw[0x47].toInt() and 0xFF) == 0x42 &&
            (raw[0x48].toInt() and 0xFF) == 0x46 &&
            (raw[0x49].toInt() and 0xFF) == 0x31
        ) {
            val xorKey = raw[0x4A].toInt() and 0xFF
            return LegacyPngHeaderInfo(payloadOffset = 0xBC, xorKey = xorKey)
        }

        if (raw[0x7C] == 0x47.toByte() && (0x7C + 188 >= length || raw[0x7C + 188] == 0x47.toByte())) {
            return LegacyPngHeaderInfo(payloadOffset = 0x7C, xorKey = 0)
        }
        if (raw[0xBC] == 0x47.toByte() && (0xBC + 188 >= length || raw[0xBC + 188] == 0x47.toByte())) {
            return LegacyPngHeaderInfo(payloadOffset = 0xBC, xorKey = 0)
        }

        val detected = findMpegTsSyncInSlice(raw, 8, length)
        return if (detected >= 0) LegacyPngHeaderInfo(payloadOffset = detected, xorKey = 0) else null
    }

    private fun findMpegTsSyncInSlice(raw: ByteArray, startOffset: Int, length: Int): Int {
        val scanLimit = minOf(length - 377, 32 * 1024)
        if (scanLimit < startOffset) return -1
        for (i in startOffset..scanLimit) {
            if (raw[i] == 0x47.toByte() && raw[i + 188] == 0x47.toByte() && raw[i + 376] == 0x47.toByte()) {
                return i
            }
        }
        return -1
    }

    private fun isNestedPlaylistUrl(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#')
        return clean.endsWith(".m3u8", ignoreCase = true) || clean.endsWith(".m3u", ignoreCase = true)
    }

    /**
     * Strips `?` and `#` BEFORE lowercasing only the filename extension, and returns `true` strictly
     * for disguised image / fake non-media extensions (`.png`, `.jpg`, `.webp`, etc.), never routing
     * clean `.ts`/`.m4s`/`.mp4` or extensionless clean CDN segments unnecessarily through `127.0.0.1`.
     */
    internal fun isLikelyDisguisedSegmentUrl(url: String): Boolean {
        val cleanPath = url.substringBefore('?').substringBefore('#')
        val lastSeg = cleanPath.substringAfterLast('/')
        val dotIdx = lastSeg.lastIndexOf('.')
        if (dotIdx < 0 || dotIdx == lastSeg.length - 1) return false
        return when (lastSeg.substring(dotIdx + 1).lowercase(Locale.ROOT)) {
            "png", "jpg", "jpeg", "webp", "gif", "bmp", "ico", "svg", "html", "htm", "js", "css", "txt" -> true
            else -> false
        }
    }

    private fun resolveRelativeUrl(
        baseHttpUrl: HttpUrl?,
        baseUri: URI?,
        baseScheme: String,
        ref: String,
    ): String {
        val trimmed = ref.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return trimmed
        }
        if (trimmed.startsWith("//")) {
            return "$baseScheme:$trimmed"
        }
        baseHttpUrl?.resolve(trimmed)?.toString()?.let { return it }
        return runCatching { baseUri?.resolve(trimmed)?.toString() }.getOrNull() ?: trimmed
    }

    private fun matchesPngSignature(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        for (i in 0 until 8) {
            if (bytes[i] != PNG_SIGNATURE[i]) return false
        }
        return true
    }

    private fun readBigEndianInt(buf: ByteArray, off: Int): Int {
        return ((buf[off].toInt() and 0xFF) shl 24) or
            ((buf[off + 1].toInt() and 0xFF) shl 16) or
            ((buf[off + 2].toInt() and 0xFF) shl 8) or
            (buf[off + 3].toInt() and 0xFF)
    }

    private fun readUpTo(input: InputStream, dst: ByteArray, offset: Int, length: Int): Int {
        var total = 0
        while (total < length) {
            val n = input.read(dst, offset + total, length - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun skipFully(input: InputStream, count: Long) {
        val buf = acquireWorkerBuffer()
        var rem = count
        while (rem > 0L) {
            val skipped = input.skip(rem)
            if (skipped > 0L) {
                rem -= skipped
                continue
            }
            val n = input.read(buf, 0, minOf(rem, buf.size.toLong()).toInt())
            if (n <= 0) throw EOFException()
            rem -= n.toLong()
        }
    }

    private fun skipOrBufferBounded(
        input: InputStream,
        count: Long,
        buffer: ByteArrayOutputStream,
        allowBuffering: Boolean,
    ): Pair<Long, Boolean> {
        val buf = acquireWorkerBuffer()
        var rem = count
        var consumed = 0L
        var overflowed = !allowBuffering
        while (rem > 0L) {
            if (overflowed) {
                val skipped = input.skip(rem)
                if (skipped > 0L) {
                    rem -= skipped
                    consumed += skipped
                    continue
                }
            }
            val want = minOf(rem, buf.size.toLong()).toInt()
            val n = input.read(buf, 0, want)
            if (n <= 0) break
            if (!overflowed) {
                if (buffer.size() + n <= MAX_PRE_TSXD_BUFFER_BYTES) {
                    buffer.write(buf, 0, n)
                } else {
                    overflowed = true
                }
            }
            rem -= n.toLong()
            consumed += n.toLong()
        }
        return consumed to overflowed
    }

    internal fun cleanupExpired(nowMs: Long = System.currentTimeMillis(), force: Boolean = true) {
        if (!force && playlists.size < MAX_STORED_PLAYLISTS) {
            val prev = lastCleanupAtMs.get()
            if (nowMs - prev < CLEANUP_INTERVAL_MS || !lastCleanupAtMs.compareAndSet(prev, nowMs)) {
                return
            }
        } else {
            lastCleanupAtMs.set(nowMs)
        }

        val cutoff = nowMs - PLAYLIST_TTL_MS
        val plIter = playlists.entries.iterator()
        while (plIter.hasNext()) {
            if (plIter.next().value.lastAccessedAtMs < cutoff) {
                plIter.remove()
            }
        }
        while (playlists.size > MAX_STORED_PLAYLISTS) {
            val oldest = playlists.entries.minByOrNull { it.value.lastAccessedAtMs }?.key ?: break
            if (playlists.remove(oldest) == null) break
        }
        val subIter = subPlaylistIds.entries.iterator()
        while (subIter.hasNext()) {
            if (!playlists.containsKey(subIter.next().value)) {
                subIter.remove()
            }
        }
    }
}
