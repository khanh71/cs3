package com.lotusstream

import android.content.ComponentCallbacks2
import com.lagradost.cloudstream3.app
import com.lotusstream.hls.HlsAdFilter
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
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight loopback HTTP proxy (`127.0.0.1`) strictly for HLS video playback:
 * 1. Rewrites disguised `.png`/image MPEG-TS segments (StreamC) to `.ts` with `Content-Type: video/mp2t`
 *    so Media3 / ExoPlayer never rejects them with `ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED (3003)`.
 * 2. Supports lazy Master `.m3u8` registration ([registerLazyPlaylist]) so multi-server providers
 *    (such as KKPhim) only fetch & filter the Master/Variant `.m3u8` via [HlsAdFilter] when ExoPlayer
 *    actually opens the stream — zero upfront `.m3u8` downloads during `loadLinks()` and zero startup
 *    during `getMainPage()` / `search()`.
 *
 * Seeking & crash-safety guarantees:
 * - All accept/worker threads install a silent `UncaughtExceptionHandler`, catch all `Throwable`s,
 *   and immediately `Call.cancel()` upstream HTTP streams when ExoPlayer aborts a socket during seek,
 *   preventing Cloudstream's global `UncaughtExceptionHandler` from triggering Safe Mode.
 */
object LocalHlsProxy : FastHttpClient.MemoryTrimmable {

    const val PORT_NGUONC = 43829
    const val PORT_KKPHIM = 43830
    const val PORT_VSMOV = 43831
    const val PORT_KHOPHIM = 43832

    private const val PLAYLIST_TTL_MS = 6 * 60 * 60 * 1000L
    private const val MAX_STORED_PLAYLISTS = 64
    private const val STREAM_BUFFER_BYTES = 32 * 1024
    private const val PROXY_MAX_WORKER_THREADS = 16
    private const val PROXY_QUEUE_CAPACITY = 256
    private val PREFERRED_PORTS = intArrayOf(43829, 43830, 43831, 43832, 43833, 43834, 43835, 43836)

    @Volatile
    private var preferredPrimaryPort: Int = PORT_NGUONC

    @Volatile
    internal var customClientOverride: OkHttpClient? = null

    init {
        FastHttpClient.registerTrimmable(this)
    }

    fun configurePreferredPort(preferredPort: Int) {
        if (preferredPort in 1024..65535) {
            preferredPrimaryPort = preferredPort
        }
    }

    fun isRunning(): Boolean {
        val active = serverSocket
        return port > 0 && active != null && !active.isClosed && active.isBound
    }

    fun start(): Int = runCatching { ensureStarted() }.getOrDefault(-1)

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            cleanupExpired()
        }
    }

    /**
     * Cleanly releases the loopback ServerSocket, active proxy HTTP calls, and stored playlists
     * when Cloudstream unloads or updates the plugin.
     */
    fun stop() {
        synchronized(this) {
            runCatching { serverSocket?.close() }
            serverSocket = null
            port = -1
            runCatching { cachedProxyClient?.dispatcher?.cancelAll() }
        }
        playlists.clear()
        subPlaylistIds.clear()
        lazyPlaylistIds.clear()
    }

    private val silentUncaughtHandler = Thread.UncaughtExceptionHandler { _, _ ->
        // Never allow client socket aborts or background I/O exceptions to hit Cloudstream's
        // global UncaughtExceptionHandler (which triggers Safe Mode).
    }

    private class StoredPlaylist(
        @Volatile var content: String,
        @Volatile var segments: List<String>,
        @Volatile var referer: String,
        @Volatile var origin: String,
        val userAgent: String,
        val videoHash: String,
        val adFilterEnabled: Boolean = false,
        val proxyDisguisedSegmentsOnly: Boolean = false,
        val lazyTargetUrl: String? = null,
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

    private val playlists = ConcurrentHashMap<String, StoredPlaylist>()
    private val subPlaylistIds = ConcurrentHashMap<String, String>()
    private val lazyPlaylistIds = ConcurrentHashMap<String, String>()
    private val threadCounter = AtomicInteger(1)

    private class ClientTask(val socket: Socket) : Runnable {
        override fun run() {
            try {
                handleClient(socket)
            } catch (_: Throwable) {
                // Expected when ExoPlayer aborts in-flight segments during seek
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
                "nguonc-hls-proxy-${threadCounter.getAndIncrement()}",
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

    /**
     * Dedicated high-concurrency client sharing Cloudstream's `app.baseClient` connection pool,
     * TLS config, and user DNS-over-HTTPS settings while disabling OkHttp disk `.cache(null)`
     * so HLS video segments never pollute or thrash Cloudstream's 50 MB `http_cache`.
     */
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
                        synchronized(LocalHlsProxy) {
                            if (serverSocket === ss) {
                                runCatching { ss.close() }
                                serverSocket = null
                                port = -1
                            }
                        }
                    }
                },
                "nguonc-hls-accept",
            ).apply {
                isDaemon = true
                uncaughtExceptionHandler = silentUncaughtHandler
                start()
            }
            return port
        }
    }

    private fun bindLoopbackSocket(loopback: InetAddress): ServerSocket {
        val primary = preferredPrimaryPort
        if (primary in 1024..65535) {
            try {
                return ServerSocket(primary, 128, loopback)
            } catch (_: IOException) {
            }
        }
        for (candidate in PREFERRED_PORTS) {
            if (candidate == primary) continue
            try {
                return ServerSocket(candidate, 128, loopback)
            } catch (_: IOException) {
                // Preferred port busy, try next
            }
        }
        return ServerSocket(0, 128, loopback)
    }

    fun registerPlaylist(
        rawM3u8: String,
        basePlaylistUrl: String,
        referer: String,
        userAgent: String,
        videoHash: String = "",
        adFilterEnabled: Boolean = false,
        proxyDisguisedSegmentsOnly: Boolean = false,
    ): String {
        val localPort = ensureStarted()
        cleanupExpired()

        val id = UUID.randomUUID().toString().replace("-", "")
        val effectiveUa = userAgent.ifBlank { NguonCApi.USER_AGENT }
        val origin = NguonCResolver.extractOrigin(referer)
            ?: NguonCResolver.extractOrigin(basePlaylistUrl)
            ?: ""

        val (rewritten, segments) = rewritePlaylistContent(
            id = id,
            localPort = localPort,
            rawM3u8 = rawM3u8,
            basePlaylistUrl = basePlaylistUrl,
            adFilterEnabled = adFilterEnabled,
            proxyDisguisedSegmentsOnly = proxyDisguisedSegmentsOnly,
        )

        playlists[id] = StoredPlaylist(
            content = rewritten,
            segments = segments,
            referer = referer,
            origin = origin,
            userAgent = effectiveUa,
            videoHash = videoHash,
            adFilterEnabled = adFilterEnabled,
            proxyDisguisedSegmentsOnly = proxyDisguisedSegmentsOnly,
        )
        return "http://127.0.0.1:$localPort/pl.m3u8?id=$id"
    }

    /**
     * Registers a remote Master/Media `.m3u8` URL lazily without downloading it upfront.
     * The upstream `.m3u8` is fetched, validated (`#EXTM3U`), ad-filtered via [HlsAdFilter], and
     * rewritten on the fly only when ExoPlayer actually opens the returned loopback URL.
     */
    fun registerLazyPlaylist(
        targetPlaylistUrl: String,
        referer: String,
        userAgent: String = NguonCApi.USER_AGENT,
        videoHash: String = "",
        adFilterEnabled: Boolean = true,
        proxyDisguisedSegmentsOnly: Boolean = true,
    ): String {
        val localPort = ensureStarted()
        cleanupExpired()

        val effectiveUa = userAgent.ifBlank { NguonCApi.USER_AGENT }
        val dedupKey = "$targetPlaylistUrl|$referer|$adFilterEnabled|$proxyDisguisedSegmentsOnly"
        lazyPlaylistIds[dedupKey]?.let { existingId ->
            val existing = playlists[existingId]
            if (existing != null) {
                existing.touch()
                return "http://127.0.0.1:$localPort/pl.m3u8?id=$existingId"
            } else {
                if (lazyPlaylistIds[dedupKey] == existingId) {
                    lazyPlaylistIds.remove(dedupKey)
                }
            }
        }

        val id = UUID.randomUUID().toString().replace("-", "")
        val origin = NguonCResolver.extractOrigin(targetPlaylistUrl)
            ?: NguonCResolver.extractOrigin(referer)
            ?: ""

        playlists[id] = StoredPlaylist(
            content = "",
            segments = emptyList(),
            referer = referer,
            origin = origin,
            userAgent = effectiveUa,
            videoHash = videoHash,
            adFilterEnabled = adFilterEnabled,
            proxyDisguisedSegmentsOnly = proxyDisguisedSegmentsOnly,
            lazyTargetUrl = targetPlaylistUrl,
        )
        lazyPlaylistIds[dedupKey] = id
        return "http://127.0.0.1:$localPort/pl.m3u8?id=$id"
    }

    private fun rewritePlaylistContent(
        id: String,
        localPort: Int,
        rawM3u8: String,
        basePlaylistUrl: String,
        adFilterEnabled: Boolean,
        proxyDisguisedSegmentsOnly: Boolean,
    ): Pair<String, List<String>> {
        val filteredM3u8 = if (adFilterEnabled) {
            HlsAdFilter.filterAds(rawM3u8, basePlaylistUrl)
        } else {
            rawM3u8
        }

        val baseHttpUrl = basePlaylistUrl.toHttpUrlOrNull()
        val baseUri = if (baseHttpUrl == null) runCatching { URI(basePlaylistUrl) }.getOrNull() else null
        val segments = ArrayList<String>(256)
        var expectVariantStream = false

        val rewritten = filteredM3u8.lineSequence().joinToString("\n") { line ->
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
                    } else if (proxyDisguisedSegmentsOnly && !isDisguisedImageSegmentPath(absUrl)) {
                        absUrl
                    } else {
                        val segIdx = segments.size
                        segments.add(absUrl)
                        "http://127.0.0.1:$localPort/seg/$id/$segIdx.ts"
                    }
                }
            }
        }
        return rewritten to segments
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

    private fun isDisguisedImageSegmentPath(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return clean.endsWith(".png") ||
            clean.endsWith(".jpg") ||
            clean.endsWith(".jpeg") ||
            clean.endsWith(".webp") ||
            clean.endsWith(".gif") ||
            clean.endsWith(".bmp") ||
            clean.endsWith(".ico")
    }

    private fun cleanupExpired() {
        val now = System.currentTimeMillis()
        val cutoff = now - PLAYLIST_TTL_MS
        val iter = playlists.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value.lastAccessedAtMs < cutoff) {
                iter.remove()
            }
        }

        while (playlists.size > MAX_STORED_PLAYLISTS) {
            val oldestKey = playlists.entries.minByOrNull { it.value.lastAccessedAtMs }?.key ?: break
            if (playlists.remove(oldestKey) == null) break
        }

        val subIter = subPlaylistIds.entries.iterator()
        while (subIter.hasNext()) {
            if (!playlists.containsKey(subIter.next().value)) {
                subIter.remove()
            }
        }

        val lazyIter = lazyPlaylistIds.entries.iterator()
        while (lazyIter.hasNext()) {
            if (!playlists.containsKey(lazyIter.next().value)) {
                lazyIter.remove()
            }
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
                val qIdx = reqHead.rawTarget.indexOf('?')
                val path = if (qIdx >= 0) reqHead.rawTarget.substring(0, qIdx) else reqHead.rawTarget
                val query = if (qIdx >= 0) reqHead.rawTarget.substring(qIdx + 1) else ""

                when {
                    path == "/pl.m3u8" -> handlePlaylistRequest(output, query, headOnly)
                    path.startsWith("/seg/") -> handleIndexedSegmentRequest(output, path, reqHead.headers, headOnly)
                    path == "/seg.ts" -> handleLegacyQuerySegmentRequest(output, query, reqHead.headers, headOnly)
                    path == "/sub.m3u8" -> handleSubPlaylistRequest(output, query, headOnly)
                    path == "/asset" -> handleAssetRequest(output, query, reqHead.headers, headOnly)
                    else -> writeSimpleResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "Not found".toByteArray(StandardCharsets.UTF_8), headOnly)
                }
            }
        } catch (_: Throwable) {
            // Silently ignore Broken pipe / Connection reset / SocketTimeout when ExoPlayer seeks
        }
    }

    private fun handlePlaylistRequest(
        output: OutputStream,
        query: String,
        headOnly: Boolean,
    ) {
        val params = parseQuery(query)
        val id = params["id"].orEmpty()
        val entry = playlists[id]
        if (entry == null) {
            writeSimpleResponse(
                output = output,
                code = 404,
                reason = "Not Found",
                contentType = "text/plain; charset=utf-8",
                body = "Playlist not found".toByteArray(StandardCharsets.UTF_8),
                headOnly = headOnly,
            )
            return
        }
        entry.touch()

        if (entry.content.isEmpty() && !entry.lazyTargetUrl.isNullOrBlank()) {
            val statusError = materializeLazyPlaylist(id, entry)
            if (statusError != null) {
                writeSimpleResponse(
                    output = output,
                    code = statusError.first,
                    reason = "Upstream Error",
                    contentType = "text/plain; charset=utf-8",
                    body = statusError.second.toByteArray(StandardCharsets.UTF_8),
                    headOnly = headOnly,
                )
                return
            }
        }

        val bytes = entry.content.toByteArray(StandardCharsets.UTF_8)
        writeSimpleResponse(
            output = output,
            code = 200,
            reason = "OK",
            contentType = "application/vnd.apple.mpegurl",
            body = bytes,
            headOnly = headOnly,
        )
    }

    private fun materializeLazyPlaylist(id: String, entry: StoredPlaylist): Pair<Int, String>? {
        if (entry.content.isNotEmpty()) return null
        val targetUrl = entry.lazyTargetUrl ?: return 404 to "Missing playlist URL"
        synchronized(entry) {
            if (entry.content.isNotEmpty()) return null

            var attempt = 0
            var lastCode = 502
            var lastMessage = "Upstream unreachable"
            while (attempt < 2) {
                attempt++
                val reqBuilder = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", entry.userAgent)
                    .header("Accept", "application/vnd.apple.mpegurl,application/x-mpegURL,*/*")
                    .get()
                if (entry.referer.isNotBlank()) reqBuilder.header("Referer", entry.referer)

                val call = getProxyClient().newCall(reqBuilder.build())
                try {
                    call.execute().use { resp ->
                        if (!resp.isSuccessful) {
                            lastCode = resp.code
                            lastMessage = "Upstream HTTP ${resp.code}"
                            if (resp.code in 500..504 && attempt < 2) {
                                Thread.sleep(150)
                            } else {
                                return lastCode to lastMessage
                            }
                        } else {
                            val rawText = (resp.body as ResponseBody?)?.string()
                                ?.trimStart('\uFEFF', ' ', '\t', '\r', '\n').orEmpty()
                            val plainM3u8 = if (rawText.contains("#ENC-AESGCM") && entry.videoHash.isNotBlank()) {
                                runCatching { NguonCResolver.decryptAesGcmPlaylist(rawText, entry.videoHash) }.getOrNull().orEmpty()
                            } else {
                                rawText
                            }
                            if (!plainM3u8.startsWith("#EXTM3U", ignoreCase = true)) {
                                return 502 to "Invalid upstream M3U8"
                            }
                            val effectiveBaseUrl = resp.request.url.toString().ifBlank { targetUrl }
                            val effectiveOrigin = NguonCResolver.extractOrigin(effectiveBaseUrl) ?: entry.origin
                            val localPort = ensureStarted()
                            val (rewritten, segments) = rewritePlaylistContent(
                                id = id,
                                localPort = localPort,
                                rawM3u8 = plainM3u8,
                                basePlaylistUrl = effectiveBaseUrl,
                                adFilterEnabled = entry.adFilterEnabled,
                                proxyDisguisedSegmentsOnly = entry.proxyDisguisedSegmentsOnly,
                            )
                            if (effectiveOrigin.isNotEmpty()) {
                                entry.origin = effectiveOrigin
                                entry.referer = "$effectiveOrigin/"
                            }
                            entry.segments = segments
                            entry.content = rewritten
                            return null
                        }
                    }
                } catch (ioe: IOException) {
                    call.cancel()
                    lastCode = 502
                    lastMessage = ioe.message ?: "Upstream network error"
                    if (attempt < 2) {
                        runCatching { Thread.sleep(150) }
                    }
                }
            }
            return lastCode to lastMessage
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
        val segs = entry?.segments
        if (entry == null || segs == null || segIndex == null || segIndex !in segs.indices) {
            writeSimpleResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "Segment not found".toByteArray(StandardCharsets.UTF_8), headOnly)
            return
        }
        entry.touch()
        val targetUrl = segs[segIndex]
        streamUpstreamResource(
            output = output,
            targetUrl = targetUrl,
            referer = entry.referer,
            origin = entry.origin,
            userAgent = entry.userAgent,
            clientHeaders = clientHeaders,
            forcedContentType = "video/mp2t",
            headOnly = headOnly,
        )
    }

    private fun handleLegacyQuerySegmentRequest(
        output: OutputStream,
        query: String,
        clientHeaders: Map<String, String>,
        headOnly: Boolean,
    ) {
        val params = parseQuery(query)
        val targetUrl = params["u"].orEmpty()
        val referer = params["r"].orEmpty()
        val ua = params["ua"].orEmpty().ifBlank { NguonCApi.USER_AGENT }
        val origin = NguonCResolver.extractOrigin(referer).orEmpty()

        streamUpstreamResource(
            output = output,
            targetUrl = targetUrl,
            referer = referer,
            origin = origin,
            userAgent = ua,
            clientHeaders = clientHeaders,
            forcedContentType = "video/mp2t",
            headOnly = headOnly,
        )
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
        val parent = playlists[id]
        parent?.touch()

        val referer = parent?.referer.orEmpty()
        val origin = parent?.origin.orEmpty()
        val ua = parent?.userAgent ?: NguonCApi.USER_AGENT

        streamUpstreamResource(
            output = output,
            targetUrl = targetUrl,
            referer = referer,
            origin = origin,
            userAgent = ua,
            clientHeaders = clientHeaders,
            forcedContentType = null,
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
                val bytes = existingChild.content.toByteArray(StandardCharsets.UTF_8)
                writeSimpleResponse(output, 200, "OK", "application/vnd.apple.mpegurl", bytes, headOnly)
                return
            } else {
                if (subPlaylistIds[subCacheKey] == existingChildId) {
                    subPlaylistIds.remove(subCacheKey)
                }
            }
        }

        val referer = parent?.referer.orEmpty()
        val origin = parent?.origin ?: NguonCResolver.extractOrigin(targetUrl).orEmpty()
        val ua = parent?.userAgent ?: NguonCApi.USER_AGENT
        val videoHash = parent?.videoHash.orEmpty()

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
            val rawText = (resp.body as ResponseBody?)?.string()?.trim().orEmpty()
            val plainM3u8 = if (rawText.contains("#ENC-AESGCM") && videoHash.isNotBlank()) {
                runCatching { NguonCResolver.decryptAesGcmPlaylist(rawText, videoHash) }.getOrNull().orEmpty()
            } else {
                rawText
            }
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
                videoHash = videoHash,
                adFilterEnabled = parent?.adFilterEnabled ?: false,
                proxyDisguisedSegmentsOnly = parent?.proxyDisguisedSegmentsOnly ?: false,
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

    private fun streamUpstreamResource(
        output: OutputStream,
        targetUrl: String,
        referer: String,
        origin: String,
        userAgent: String,
        clientHeaders: Map<String, String>,
        forcedContentType: String?,
        headOnly: Boolean,
    ) {
        if (!targetUrl.startsWith("http://", ignoreCase = true) && !targetUrl.startsWith("https://", ignoreCase = true)) {
            writeSimpleResponse(output, 400, "Bad Request", "text/plain; charset=utf-8", "Invalid segment URL".toByteArray(StandardCharsets.UTF_8), headOnly)
            return
        }

        val rangeHeader = clientHeaders["range"]
        val ifRangeHeader = clientHeaders["if-range"]

        var activeCall: Call? = null
        var activeResp: Response? = null

        try {
            var attempt = 0
            var lastError: IOException? = null
            while (attempt < 2) {
                attempt++
                val reqBuilder = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", userAgent)
                    .header("Accept-Encoding", "identity")

                if (referer.isNotBlank()) reqBuilder.header("Referer", referer)
                if (origin.isNotBlank()) reqBuilder.header("Origin", origin)
                if (!rangeHeader.isNullOrBlank()) reqBuilder.header("Range", rangeHeader)
                if (!ifRangeHeader.isNullOrBlank()) reqBuilder.header("If-Range", ifRangeHeader)

                if (headOnly) {
                    reqBuilder.head()
                } else {
                    reqBuilder.get()
                }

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
                writeSimpleResponse(
                    output = output,
                    code = 502,
                    reason = "Bad Gateway",
                    contentType = "text/plain; charset=utf-8",
                    body = (lastError?.message ?: "Upstream unreachable").toByteArray(StandardCharsets.UTF_8),
                    headOnly = headOnly,
                )
                return
            }

            if (!resp.isSuccessful && resp.code != 206) {
                writeSimpleResponse(
                    output = output,
                    code = resp.code,
                    reason = "Upstream Error",
                    contentType = "text/plain; charset=utf-8",
                    body = "Upstream HTTP ${resp.code}".toByteArray(StandardCharsets.UTF_8),
                    headOnly = headOnly,
                )
                return
            }

            val body = resp.body as ResponseBody?
            if (body == null && !headOnly) {
                writeSimpleResponse(output, 502, "Bad Gateway", "text/plain; charset=utf-8", "Empty upstream body".toByteArray(StandardCharsets.UTF_8), headOnly = false)
                return
            }

            val statusCode = resp.code
            val statusReason = if (statusCode == 206) "Partial Content" else "OK"
            val contentType = forcedContentType
                ?: resp.header("Content-Type")?.takeIf { it.isNotBlank() }
                ?: "application/octet-stream"
            val contentLength = resp.header("Content-Length")?.toLongOrNull() ?: body?.contentLength() ?: -1L
            val contentRange = resp.header("Content-Range")
            val acceptRanges = resp.header("Accept-Ranges") ?: "bytes"

            val headerBuilder = StringBuilder(256)
                .append("HTTP/1.1 ").append(statusCode).append(' ').append(statusReason).append("\r\n")
                .append("Content-Type: ").append(contentType).append("\r\n")
                .append("Accept-Ranges: ").append(acceptRanges).append("\r\n")
            if (!contentRange.isNullOrBlank()) {
                headerBuilder.append("Content-Range: ").append(contentRange).append("\r\n")
            }
            if (contentLength >= 0L) {
                headerBuilder.append("Content-Length: ").append(contentLength).append("\r\n")
            }
            headerBuilder.append("Connection: close\r\n\r\n")

            output.write(headerBuilder.toString().toByteArray(StandardCharsets.US_ASCII))
            if (headOnly || body == null) {
                output.flush()
                return
            }

            val buf = ByteArray(STREAM_BUFFER_BYTES)
            val upstreamStream = body.byteStream()
            var completed = false
            try {
                while (true) {
                    val read = upstreamStream.read(buf)
                    if (read < 0) break
                    if (read == 0) continue
                    output.write(buf, 0, read)
                }
                output.flush()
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

    private fun writeSimpleResponse(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        headOnly: Boolean,
    ) {
        val header = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(StandardCharsets.US_ASCII))
        if (!headOnly && body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    private fun readRequestHead(input: InputStream): HttpRequestHead? {
        val requestLine = readLine(input) ?: return null
        val firstSpace = requestLine.indexOf(' ')
        if (firstSpace <= 0) return null
        val secondSpace = requestLine.indexOf(' ', firstSpace + 1)
        val method = requestLine.substring(0, firstSpace).trim()
        val target = if (secondSpace > firstSpace) {
            requestLine.substring(firstSpace + 1, secondSpace).trim()
        } else {
            requestLine.substring(firstSpace + 1).trim()
        }
        if (method.isEmpty() || target.isEmpty()) return null

        val headers = HashMap<String, String>()
        var headerCount = 0
        while (headerCount < 64) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            headerCount++
            val colon = line.indexOf(':')
            if (colon > 0) {
                val name = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                headers[name] = value
            }
        }
        return HttpRequestHead(method = method, rawTarget = target, headers = headers)
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder(128)
        while (sb.length < 16_384) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val map = HashMap<String, String>()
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

    private val URI_ATTR_REGEX = Regex("""URI="([^"]+)"""")
}
