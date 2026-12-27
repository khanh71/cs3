package com.nguonc

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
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
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight loopback HTTP proxy for ExoPlayer / Media3 compatibility and resilient HLS seeking.
 *
 * Why this exists:
 * - StreamC serves MPEG-TS segments with `.png` extensions and `Content-Type: image/png`.
 * - Media3 / ExoPlayer rejects `image/png` HLS segments with
 *   `ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED (3003)`.
 * - Rewrites `.m3u8` playlists so segments are served as clean `.ts` paths with
 *   `Content-Type: video/mp2t` over `127.0.0.1`.
 *
 * Seeking & crash-safety guarantees:
 * - During HLS seeking ("tua phim"), ExoPlayer abruptly closes in-flight segment sockets, causing
 *   `SocketException: Broken pipe` / `Connection reset` on proxy worker threads.
 * - Cloudstream's global `UncaughtExceptionHandler` forces Safe Mode ("Chế độ an toàn được bật") if
 *   ANY background thread throws an uncaught exception.
 * - All accept/worker threads install a silent `UncaughtExceptionHandler`, catch all `Throwable`s,
 *   and immediately `Call.cancel()` upstream HTTP streams when the local player aborts a socket.
 * - Supports HTTP `Range` / `206 Partial Content`, `HEAD`, master/variant `.m3u8` playlists,
 *   `#EXT-X-KEY` / `#EXT-X-MAP` assets, dedicated high-concurrency OkHttp dispatcher, and 6h sliding TTL.
 */
object LocalHlsProxy {

    private const val PLAYLIST_TTL_MS = 6 * 60 * 60 * 1000L
    private const val MAX_STORED_PLAYLISTS = 64
    private const val STREAM_BUFFER_BYTES = 32 * 1024
    private const val POSTER_CACHE_TTL_MS = 5 * 60 * 1000L
    private const val MAX_CACHED_POSTERS = 36
    private const val POSTER_DETAIL_TIMEOUT_MS = 6_000L
    // Minimum render width so 1.5x vector badge pills & glyphs are drawn at native FHD/Retina sharpness
    // (eliminates upscaling blur on 180px-336px source thumbnails even on 1440p phones & 4K TVs)
    internal const val BADGE_SIZE_SCALE = 1.5f
    private const val BASE_PILL_HEIGHT = 52f
    private const val BASE_TEXT_SIZE = 33f
    private const val BASE_MIN_TEXT_SIZE = 21f
    private const val BASE_PAD_X = 20f
    private const val BASE_GAP_Y = 9f
    private const val BASE_BORDER_STROKE = 1.6f
    private const val BASE_SHADOW_OFFSET = 2.5f
    private const val MIN_CRISP_POSTER_WIDTH = 720
    private const val MAX_CRISP_POSTER_WIDTH = 1080
    // Cloudstream vertical poster CardView display aspect ratio (~110dp x 174dp = 0.632)
    private const val CLOUDSTREAM_CARD_ASPECT = 0.632f
    private const val POSTER_RENDER_VERSION = "v9"
    private val PREFERRED_PORTS = intArrayOf(43829, 43830, 43831, 43832)

    private data class CachedPoster(
        val bytes: ByteArray,
        val contentType: String,
        val badgeHeader: String,
        val expiresAtMs: Long,
    )

    @Volatile
    private var boundApi: NguonCApi = NguonCApi()

    private val posterCacheLock = Any()
    private val posterCache = object : LinkedHashMap<String, CachedPoster>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPoster>?): Boolean {
            return size > MAX_CACHED_POSTERS
        }
    }
    private val detailFetchSemaphore = Semaphore(6)

    fun bindApi(api: NguonCApi) {
        boundApi = api
        synchronized(posterCacheLock) {
            posterCache.clear()
        }
    }

    fun start(): Int = runCatching { ensureStarted() }.getOrDefault(-1)

    private val silentUncaughtHandler = Thread.UncaughtExceptionHandler { _, _ ->
        // Never allow client socket aborts or background I/O exceptions to hit Cloudstream's
        // global UncaughtExceptionHandler (which triggers Safe Mode).
    }

    private class StoredPlaylist(
        val content: String,
        val segments: List<String>,
        val referer: String,
        val origin: String,
        val userAgent: String,
        val videoHash: String,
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
    private val threadCounter = AtomicInteger(1)

    private val executor = Executors.newCachedThreadPool { r ->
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
    }

    /**
     * Dedicated high-concurrency client for segment streaming so rapid seeking (aborted calls)
     * never stalls behind OkHttp's default `maxRequestsPerHost = 5` limit on `app.baseClient`.
     */
    private val proxyClient: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 24
        }
        val builder = runCatching { app.baseClient.newBuilder() }
            .getOrElse { OkHttpClient.Builder() }
        builder
            .dispatcher(dispatcher)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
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
                                executor.execute {
                                    try {
                                        handleClient(client)
                                    } catch (_: Throwable) {
                                        // Expected when ExoPlayer aborts in-flight segments during seek
                                    } finally {
                                        runCatching { client.close() }
                                    }
                                }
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
        for (candidate in PREFERRED_PORTS) {
            try {
                return ServerSocket(candidate, 128, loopback)
            } catch (_: IOException) {
                // Preferred port busy, try next
            }
        }
        return ServerSocket(0, 128, loopback)
    }

    fun buildPosterUrl(
        slug: String,
        rawPosterUrl: String,
        fallbackLanguage: String? = null,
        fallbackCurrentEpisode: String? = null,
        isSeriesHint: Boolean = false,
        catalogPath: String? = null,
    ): String {
        if (!rawPosterUrl.startsWith("http://", ignoreCase = true) &&
            !rawPosterUrl.startsWith("https://", ignoreCase = true)
        ) {
            return rawPosterUrl
        }
        val localPort = runCatching { ensureStarted() }.getOrDefault(-1)
        if (localPort <= 0) return rawPosterUrl

        val sb = StringBuilder(256)
            .append("http://127.0.0.1:").append(localPort).append("/poster")
            .append("?v=").append(POSTER_RENDER_VERSION)
            .append("&s=").append(URLEncoder.encode(slug, "UTF-8"))
            .append("&u=").append(URLEncoder.encode(rawPosterUrl, "UTF-8"))
            .append("&m=").append(if (isSeriesHint) "0" else "1")
        if (!fallbackLanguage.isNullOrBlank()) {
            sb.append("&l=").append(URLEncoder.encode(fallbackLanguage, "UTF-8"))
        }
        if (!fallbackCurrentEpisode.isNullOrBlank()) {
            sb.append("&e=").append(URLEncoder.encode(fallbackCurrentEpisode, "UTF-8"))
        }
        if (!catalogPath.isNullOrBlank()) {
            sb.append("&c=").append(URLEncoder.encode(catalogPath, "UTF-8"))
        }
        return sb.toString()
    }

    fun registerPlaylist(
        rawM3u8: String,
        basePlaylistUrl: String,
        referer: String,
        userAgent: String,
        videoHash: String = "",
    ): String {
        val localPort = ensureStarted()
        cleanupExpired()

        val id = java.util.UUID.randomUUID().toString().replace("-", "")
        val baseUri = runCatching { URI(basePlaylistUrl) }.getOrNull()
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
                            val absUri = resolveUrl(baseUri, rawUri)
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
                    val absUrl = resolveUrl(baseUri, trimmed)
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

        playlists[id] = StoredPlaylist(
            content = rewritten,
            segments = segments,
            referer = referer,
            origin = origin,
            userAgent = effectiveUa,
            videoHash = videoHash,
        )
        return "http://127.0.0.1:$localPort/pl.m3u8?id=$id"
    }

    private fun resolveUrl(baseUri: URI?, raw: String): String {
        if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            return raw
        }
        return runCatching { baseUri?.resolve(raw)?.toString() }.getOrNull() ?: raw
    }

    private fun isM3u8Path(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#').lowercase()
        return clean.endsWith(".m3u8")
    }

    private fun cleanupExpired() {
        val now = System.currentTimeMillis()
        val cutoff = now - PLAYLIST_TTL_MS
        playlists.entries.removeIf { it.value.lastAccessedAtMs < cutoff }

        // Keep memory strictly bounded if user browses dozens of episodes in one session
        while (playlists.size > MAX_STORED_PLAYLISTS) {
            val oldestKey = playlists.entries.minByOrNull { it.value.lastAccessedAtMs }?.key ?: break
            playlists.remove(oldestKey)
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
                    path == "/seg.ts" -> handleLegacyQuerySegmentRequest(output, query, reqHead.headers, headOnly)
                    path == "/sub.m3u8" -> handleSubPlaylistRequest(output, query, headOnly)
                    path == "/asset" -> handleAssetRequest(output, query, reqHead.headers, headOnly)
                    path == "/poster" -> handlePosterRequest(output, query, headOnly)
                    else -> writeSimpleResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "Not found".toByteArray(StandardCharsets.UTF_8), headOnly)
                }
            }
        } catch (_: Throwable) {
            // Silently ignore Broken pipe / Connection reset / SocketTimeout when ExoPlayer seeks or closes playback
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

    private fun handleIndexedSegmentRequest(
        output: OutputStream,
        path: String,
        clientHeaders: Map<String, String>,
        headOnly: Boolean,
    ) {
        // Format: /seg/{playlistId}/{segIndex}.ts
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
        val targetUrl = entry.segments[segIndex]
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

        proxyClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                writeSimpleResponse(output, resp.code, "Upstream Error", "text/plain; charset=utf-8", "Upstream playlist error".toByteArray(StandardCharsets.UTF_8), headOnly)
                return
            }
            val rawText = (resp.body as ResponseBody?)?.string()?.trim().orEmpty()
            val plainM3u8 = if (rawText.contains("#ENC-AESGCM") && videoHash.isNotBlank()) {
                runCatching { NguonCResolver().decryptAesGcmPlaylist(rawText, videoHash) }.getOrNull().orEmpty()
            } else {
                rawText
            }
            if (!plainM3u8.startsWith("#EXTM3U")) {
                writeSimpleResponse(output, 502, "Bad Gateway", "text/plain; charset=utf-8", "Invalid upstream M3U8".toByteArray(StandardCharsets.UTF_8), headOnly)
                return
            }

            val childProxyUrl = registerPlaylist(
                rawM3u8 = plainM3u8,
                basePlaylistUrl = targetUrl,
                referer = referer,
                userAgent = ua,
                videoHash = videoHash,
            )
            val childId = parseQuery(childProxyUrl.substringAfter('?', ""))["id"].orEmpty()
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
            // Up to 2 attempts BEFORE sending response headers so transient CDN resets on seek recover transparently
            var attempt = 0
            var lastError: IOException? = null
            while (attempt < 2) {
                attempt++
                val reqBuilder = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", userAgent)
                    // Prevent transparent gzip decompression so Content-Length and Range byte offsets remain exact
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

                val call = proxyClient.newCall(reqBuilder.build())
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
                    // Unbuffered direct socket write: detects ExoPlayer seek/socket close on the very next write
                    output.write(buf, 0, read)
                }
                output.flush()
                completed = true
            } finally {
                if (!completed) {
                    // Client closed socket mid-segment (e.g. user seeked) -> abort upstream download immediately
                    runCatching { activeCall?.cancel() }
                }
            }
        } catch (_: IOException) {
            runCatching { activeCall?.cancel() }
        } finally {
            runCatching { activeResp?.close() }
        }
    }

    private fun handlePosterRequest(
        output: OutputStream,
        query: String,
        headOnly: Boolean,
    ) {
        val params = parseQuery(query)
        val slug = params["s"].orEmpty().trim()
        val targetUrl = params["u"].orEmpty().trim()
        if (!targetUrl.startsWith("http://", ignoreCase = true) &&
            !targetUrl.startsWith("https://", ignoreCase = true)
        ) {
            writeSimpleResponse(
                output = output,
                code = 400,
                reason = "Bad Request",
                contentType = "text/plain; charset=utf-8",
                body = "Invalid poster URL".toByteArray(StandardCharsets.UTF_8),
                headOnly = headOnly,
            )
            return
        }

        val isSeriesHint = params["m"] != "1"
        val fallbackLang = params["l"]
        val fallbackEp = params["e"]
        val catalogPath = params["c"]
        val cacheKey = "$slug|$targetUrl|${catalogPath.orEmpty()}"

        val now = System.currentTimeMillis()
        synchronized(posterCacheLock) {
            val hit = posterCache[cacheKey]
            if (hit != null) {
                if (now < hit.expiresAtMs) {
                    writePosterResponse(output, hit.bytes, hit.contentType, hit.badgeHeader, headOnly)
                    return
                } else {
                    posterCache.remove(cacheKey)
                }
            }
        }

        // Launch detail metadata resolution in parallel with upstream poster download
        val badgesFuture = executor.submit(
            Callable<List<NguonCParser.PosterBadge>> {
                resolvePosterBadges(
                    slug = slug,
                    catalogPath = catalogPath,
                    fallbackLang = fallbackLang,
                    fallbackEp = fallbackEp,
                    isSeriesHint = isSeriesHint,
                )
            }
        )

        val upstreamImage = fetchUpstreamImageBytes(targetUrl)
        if (upstreamImage == null) {
            badgesFuture.cancel(true)
            writeSimpleResponse(
                output = output,
                code = 502,
                reason = "Bad Gateway",
                contentType = "text/plain; charset=utf-8",
                body = "Poster upstream unreachable".toByteArray(StandardCharsets.UTF_8),
                headOnly = headOnly,
            )
            return
        }

        val badges = runCatching {
            badgesFuture.get(POSTER_DETAIL_TIMEOUT_MS + 500L, TimeUnit.MILLISECONDS)
        }.getOrElse {
            NguonCParser.computePosterBadgesFromListItem(fallbackLang, fallbackEp, isSeriesHint)
        }

        val badgeHeader = badges.joinToString("|") { URLEncoder.encode(it.displayText, "UTF-8") }
        val (finalBytes, finalContentType) = if (badges.isEmpty()) {
            upstreamImage.first to upstreamImage.second
        } else {
            renderBadgesOntoPoster(upstreamImage.first, badges)
                ?: (upstreamImage.first to upstreamImage.second)
        }

        synchronized(posterCacheLock) {
            posterCache[cacheKey] = CachedPoster(
                bytes = finalBytes,
                contentType = finalContentType,
                badgeHeader = badgeHeader,
                expiresAtMs = System.currentTimeMillis() + POSTER_CACHE_TTL_MS,
            )
        }

        writePosterResponse(output, finalBytes, finalContentType, badgeHeader, headOnly)
    }

    private fun resolvePosterBadges(
        slug: String,
        catalogPath: String?,
        fallbackLang: String?,
        fallbackEp: String?,
        isSeriesHint: Boolean,
    ): List<NguonCParser.PosterBadge> {
        if (slug.isBlank()) {
            return NguonCParser.computePosterBadgesFromListItem(fallbackLang, fallbackEp, isSeriesHint)
        }
        val api = boundApi
        api.getCachedFilmDetail(slug)?.movie?.let { cachedMovie ->
            return NguonCParser.computePosterBadgesFromDetail(cachedMovie, catalogPath)
        }

        var acquired = false
        val detail = try {
            acquired = detailFetchSemaphore.tryAcquire(POSTER_DETAIL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!acquired) {
                null
            } else {
                runBlocking {
                    withTimeoutOrNull(POSTER_DETAIL_TIMEOUT_MS) {
                        api.getFilmDetail(slug)?.movie
                    }
                }
            }
        } catch (_: Throwable) {
            null
        } finally {
            if (acquired) {
                detailFetchSemaphore.release()
            }
        }

        return if (detail != null) {
            NguonCParser.computePosterBadgesFromDetail(detail, catalogPath)
        } else {
            NguonCParser.computePosterBadgesFromListItem(fallbackLang, fallbackEp, isSeriesHint)
        }
    }

    private fun fetchUpstreamImageBytes(targetUrl: String): Pair<ByteArray, String>? {
        var attempt = 0
        while (attempt < 2) {
            attempt++
            val req = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", NguonCApi.USER_AGENT)
                .header("Referer", "${NguonCApi.DEFAULT_SITE_URL}/")
                .get()
                .build()
            try {
                proxyClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        if (resp.code in 502..504 && attempt < 2) {
                            Thread.sleep(120)
                            continue
                        }
                        return null
                    }
                    val bytes = (resp.body as ResponseBody?)?.bytes() ?: return null
                    if (bytes.isEmpty()) return null
                    val ct = resp.header("Content-Type")?.takeIf { it.isNotBlank() } ?: "image/jpeg"
                    return bytes to ct
                }
            } catch (_: IOException) {
                if (attempt < 2) {
                    runCatching { Thread.sleep(120) }
                }
            }
        }
        return null
    }

    internal data class SafeViewport(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    internal fun computeTopRightSafeViewport(
        bitmapWidth: Int,
        bitmapHeight: Int,
        targetCardAspect: Float = CLOUDSTREAM_CARD_ASPECT,
    ): SafeViewport {
        val w = bitmapWidth.toFloat().coerceAtLeast(1f)
        val h = bitmapHeight.toFloat().coerceAtLeast(1f)
        val imgAspect = w / h

        // Compensate for ImageView centerCrop so badges never get clipped at left/right/top/bottom
        val cropX = if (imgAspect > targetCardAspect) {
            ((w - h * targetCardAspect) * 0.5f).coerceAtLeast(0f)
        } else {
            0f
        }
        val cropY = if (imgAspect < targetCardAspect) {
            ((h - w / targetCardAspect) * 0.5f).coerceAtLeast(0f)
        } else {
            0f
        }

        return SafeViewport(
            left = cropX,
            top = cropY,
            right = w - cropX,
            bottom = h - cropY,
        )
    }

    internal fun computeCrispCanvasDimensions(
        srcWidth: Int,
        srcHeight: Int,
        minWidth: Int = MIN_CRISP_POSTER_WIDTH,
        maxWidth: Int = MAX_CRISP_POSTER_WIDTH,
    ): Pair<Int, Int> {
        if (srcWidth <= 0 || srcHeight <= 0) return srcWidth to srcHeight
        return when {
            srcWidth < minWidth -> {
                val factor = minWidth.toFloat() / srcWidth.toFloat()
                minWidth to (srcHeight * factor).toInt().coerceAtLeast(1)
            }
            srcWidth > maxWidth -> {
                val factor = maxWidth.toFloat() / srcWidth.toFloat()
                maxWidth to (srcHeight * factor).toInt().coerceAtLeast(1)
            }
            else -> srcWidth to srcHeight
        }
    }

    internal data class BadgeLayoutMetrics(
        val safeBox: SafeViewport,
        val scale: Float,
        val badgeScale: Float,
        val marginRight: Float,
        val marginTop: Float,
        val gapY: Float,
        val padX: Float,
        val pillHeight: Float,
        val cornerRadius: Float,
        val maxPillWidth: Float,
        val baseTextSize: Float,
        val minTextSize: Float,
        val borderStrokeWidth: Float,
        val shadowOffset: Float,
    )

    internal fun computeBadgeLayoutMetrics(
        targetWidth: Int,
        targetHeight: Int,
        badgeSizeMultiplier: Float = BADGE_SIZE_SCALE,
    ): BadgeLayoutMetrics {
        val safeBox = computeTopRightSafeViewport(targetWidth, targetHeight)
        val visibleWidth = safeBox.width.coerceAtLeast(120f)
        // Reference visible card width = 568px (corresponding to a 600x900 2:3 poster inside 0.632 card)
        val viewportScale = (visibleWidth / 568f).coerceIn(0.6f, 2.5f)
        val badgeScale = viewportScale * badgeSizeMultiplier

        // Inset from visible top-right corner so CardView's rounded corner never clips the top pill
        val marginRight = kotlin.math.round(16f * viewportScale).coerceAtLeast(8f)
        val marginTop = kotlin.math.round(16f * viewportScale).coerceAtLeast(8f)
        val gapY = kotlin.math.round(BASE_GAP_Y * badgeScale).coerceAtLeast(6f)
        val padX = kotlin.math.round(BASE_PAD_X * badgeScale).coerceAtLeast(12f)
        val pillHeight = kotlin.math.round(BASE_PILL_HEIGHT * badgeScale).coerceAtLeast(36f)
        val cornerRadius = pillHeight * 0.5f
        // Wide horizontal budget so 1.5x badges (e.g. "Thuyết minh 120") keep their full 1.5x font size
        val maxPillWidth = ((visibleWidth - marginRight * 2f) * 0.94f).coerceAtLeast(pillHeight)
        val baseTextSize = BASE_TEXT_SIZE * badgeScale
        val minTextSize = BASE_MIN_TEXT_SIZE * badgeScale
        val borderStrokeWidth = (BASE_BORDER_STROKE * badgeScale).coerceAtLeast(1.5f)
        val shadowOffset = kotlin.math.round(BASE_SHADOW_OFFSET * badgeScale).coerceAtLeast(1.5f)

        return BadgeLayoutMetrics(
            safeBox = safeBox,
            scale = viewportScale,
            badgeScale = badgeScale,
            marginRight = marginRight,
            marginTop = marginTop,
            gapY = gapY,
            padX = padX,
            pillHeight = pillHeight,
            cornerRadius = cornerRadius,
            maxPillWidth = maxPillWidth,
            baseTextSize = baseTextSize,
            minTextSize = minTextSize,
            borderStrokeWidth = borderStrokeWidth,
            shadowOffset = shadowOffset,
        )
    }

    private fun renderBadgesOntoPoster(
        sourceBytes: ByteArray,
        badges: List<NguonCParser.PosterBadge>,
    ): Pair<ByteArray, String>? {
        if (badges.isEmpty()) return null
        var decoded: Bitmap? = null
        var workBitmap: Bitmap? = null
        return try {
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            }
            decoded = BitmapFactory.decodeByteArray(sourceBytes, 0, sourceBytes.size, opts) ?: return null
            val srcW = decoded.width
            val srcH = decoded.height
            if (srcW <= 0 || srcH <= 0) return null

            // Upscale low-resolution thumbnails (e.g. 200x300 or 336x504) to at least 720px FHD vertical width
            // BEFORE drawing 1.5x vector pills and typography so badge edges and glyphs stay razor-sharp.
            val (targetW, targetH) = computeCrispCanvasDimensions(srcW, srcH)
            val created = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            @Suppress("SENSELESS_COMPARISON")
            if (created == null) return null // Guard against JVM unit-test stub returning null
            workBitmap = created
            val canvas = Canvas(workBitmap)

            val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
            canvas.drawBitmap(
                decoded,
                null,
                RectF(0f, 0f, targetW.toFloat(), targetH.toFloat()),
                bitmapPaint,
            )

            val layout = computeBadgeLayoutMetrics(targetW, targetH)
            val safeBox = layout.safeBox
            val visibleHeight = safeBox.height.coerceAtLeast(180f)
            val rightAnchorX = kotlin.math.round(safeBox.right - layout.marginRight)
            var currentY = kotlin.math.round(safeBox.top + layout.marginTop)

            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                color = 0xFFFFFFFF.toInt()
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                hinting = Paint.HINTING_ON
                textSize = layout.baseTextSize
                setShadowLayer(2.2f * layout.badgeScale, 0f, 1.2f * layout.badgeScale, 0x88000000.toInt())
            }
            val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = 0x5C000000
            }
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
            }
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = layout.borderStrokeWidth
                color = 0x58FFFFFF
            }
            val borderHalfInset = layout.borderStrokeWidth * 0.5f

            for (badge in badges) {
                val label = badge.displayText
                if (label.isBlank()) continue

                textPaint.textSize = layout.baseTextSize
                var textWidth = textPaint.measureText(label)
                val maxTextWidth = (layout.maxPillWidth - layout.padX * 2f).coerceAtLeast(56f * layout.badgeScale)
                if (textWidth > maxTextWidth && textWidth > 0f) {
                    textPaint.textSize = (layout.baseTextSize * (maxTextWidth / textWidth)).coerceAtLeast(layout.minTextSize)
                    textWidth = textPaint.measureText(label)
                }

                val pillWidth = kotlin.math.ceil((textWidth + layout.padX * 2f).toDouble()).toFloat()
                    .coerceAtMost(layout.maxPillWidth)
                val leftX = kotlin.math.round(rightAnchorX - pillWidth).coerceAtLeast(safeBox.left + layout.marginRight)
                val topY = currentY
                val bottomY = topY + layout.pillHeight
                val centerY = (topY + bottomY) * 0.5f
                val centerX = (leftX + rightAnchorX) * 0.5f
                val rect = RectF(leftX, topY, rightAnchorX, bottomY)
                // Inset border by half stroke width so outer edge has zero translucent halo bleed
                val borderRect = RectF(
                    leftX + borderHalfInset,
                    topY + borderHalfInset,
                    rightAnchorX - borderHalfInset,
                    bottomY - borderHalfInset,
                )
                val borderRadius = (layout.cornerRadius - borderHalfInset).coerceAtLeast(0f)
                val shadowRect = RectF(leftX, topY + layout.shadowOffset, rightAnchorX, bottomY + layout.shadowOffset)

                // High-contrast, near-opaque colors so white text stays crisp over bright/busy poster art
                bgPaint.color = when (badge.kind) {
                    NguonCParser.AudioServerKind.LONG_TIENG -> 0xF6C2410C.toInt()  // Rich Deep Orange
                    NguonCParser.AudioServerKind.THUYET_MINH -> 0xF61D4ED8.toInt() // Crisp Royal Blue
                    NguonCParser.AudioServerKind.PHU_DE -> 0xF618181B.toInt()      // Solid Charcoal Black
                    NguonCParser.AudioServerKind.TRAILER -> 0xF6BE123C.toInt()     // Vivid Crimson
                    NguonCParser.AudioServerKind.OTHER -> 0xF618181B.toInt()
                }

                canvas.drawRoundRect(shadowRect, layout.cornerRadius, layout.cornerRadius, shadowPaint)
                canvas.drawRoundRect(rect, layout.cornerRadius, layout.cornerRadius, bgPaint)
                canvas.drawRoundRect(borderRect, borderRadius, borderRadius, borderPaint)

                val fm = textPaint.fontMetrics
                val baseline = kotlin.math.round(centerY - (fm.ascent + fm.descent) * 0.5f)
                val textX = kotlin.math.round(centerX - textWidth * 0.5f)
                canvas.drawText(label, textX, baseline, textPaint)

                currentY = bottomY + layout.gapY
                if (currentY + layout.pillHeight > safeBox.top + visibleHeight * 0.85f) break
            }

            // Encode as lossless PNG so colored pills & white glyphs have zero JPEG 4:2:0 chroma blur or ringing
            val out = ByteArrayOutputStream(128 * 1024)
            if (workBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                val pngBytes = out.toByteArray()
                if (pngBytes.isNotEmpty()) {
                    return pngBytes to "image/png"
                }
            }
            out.reset()
            if (!workBitmap.compress(Bitmap.CompressFormat.JPEG, 98, out)) {
                return null
            }
            out.toByteArray().takeIf { it.isNotEmpty() }?.let { it to "image/jpeg" }
        } catch (_: Throwable) {
            null
        } finally {
            if (workBitmap != null && workBitmap !== decoded) {
                runCatching { workBitmap.recycle() }
            }
            if (decoded != null) {
                runCatching { decoded.recycle() }
            }
        }
    }

    private fun writePosterResponse(
        output: OutputStream,
        body: ByteArray,
        contentType: String,
        badgeHeader: String,
        headOnly: Boolean,
    ) {
        val sb = StringBuilder(256)
            .append("HTTP/1.1 200 OK\r\n")
            .append("Content-Type: ").append(contentType).append("\r\n")
            .append("Content-Length: ").append(body.size).append("\r\n")
            .append("Cache-Control: public, max-age=300\r\n")
        if (badgeHeader.isNotEmpty()) {
            sb.append("X-NguonC-Badges: ").append(badgeHeader).append("\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
        if (!headOnly && body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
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
