package com.lotusstream

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import com.lagradost.cloudstream3.app
import com.lotusstream.adapter.FilmSourceAdapter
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
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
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
object LocalHlsProxy : FastHttpClient.MemoryTrimmable {

    const val PORT_NGUONC = 43829
    const val PORT_KKPHIM = 43830
    const val PORT_VSMOV = 43831
    const val PORT_KHOPHIM = 43832

    private const val PLAYLIST_TTL_MS = 6 * 60 * 60 * 1000L
    private const val MAX_STORED_PLAYLISTS = 64
    private const val STREAM_BUFFER_BYTES = 32 * 1024
    // Short 2-min / 2.5 MB hot-burst deduplication buffer for simultaneous multi-row cards:
    // Coil 3 already persists decoded HardwareBitmaps in MemoryCache and compressed bytes in DiskCache,
    // avoiding redundant 16 MB x 4 plugins = 64 MB long-lived byte[] duplication in JVM heap.
    private const val POSTER_CACHE_TTL_MS = 2 * 60 * 1000L
    private const val MAX_CACHED_POSTERS = 48
    private const val MAX_POSTER_CACHE_BYTES = 2_560_000L
    // Poster URLs embed `?v=v15&u=<posterUrl>&b=<badgeMask>` (changing automatically whenever badgeMask updates),
    // so 24h immutable HTTP caching lets Coil serve repeat cards from disk in <0.5ms across app restarts.
    private const val POSTER_CACHE_MAX_AGE_SECONDS = 86_400
    private const val POSTER_INFLIGHT_WAIT_MS = 10_000L
    private const val POSTER_KEEP_ALIVE_TIMEOUT_MS = 4_000
    private const val POSTER_MAX_KEEP_ALIVE_REQUESTS = 64
    private const val PROXY_MAX_WORKER_THREADS = 16
    private const val PROXY_QUEUE_CAPACITY = 256
    // Fixed canonical 2:3 card canvas (480x720):
    // Matches/exceeds full pixel density of Cloudstream's 110dp x 174dp cards on FHD+ & QHD+ displays while
    // processing 2.25x fewer pixels, subsampling 2000x3000 art at inSampleSize=4 (4x less decode RAM),
    // and outputting ~45 KB JPEGs (3.8x less device flash storage in Coil DiskCache than 720x1080 @ q92).
    internal const val CANONICAL_POSTER_WIDTH = 480
    internal const val CANONICAL_POSTER_HEIGHT = 720
    private const val POSTER_JPEG_QUALITY = 86
    internal const val BADGE_SIZE_SCALE = 1.5f
    private const val BASE_PILL_HEIGHT = 52f
    private const val BASE_TEXT_SIZE = 33f
    private const val BASE_MIN_TEXT_SIZE = 21f
    private const val BASE_PAD_X = 20f
    private const val BASE_GAP_Y = 9f
    private const val BASE_BORDER_STROKE = 1.6f
    private const val BASE_SHADOW_OFFSET = 2.5f
    // Cloudstream vertical poster CardView display aspect ratio range:
    // - Narrowest card (~110dp x 174dp = 0.632) drives horizontal centerCrop safety (cropX)
    // - Widest card (~2:3 to 0.690 in 3-col grids) drives vertical centerCrop safety (cropY)
    private const val CLOUDSTREAM_CARD_ASPECT = 0.632f
    private const val CLOUDSTREAM_CARD_MAX_ASPECT = 0.690f
    private const val POSTER_RENDER_VERSION = "v15"
    private const val UPPER_HEX = "0123456789ABCDEF"
    private val PREFERRED_PORTS = intArrayOf(43829, 43830, 43831, 43832, 43833, 43834, 43835, 43836)

    @Volatile
    private var preferredPrimaryPort: Int = PORT_NGUONC

    private data class CachedPoster(
        val bytes: ByteArray,
        val contentType: String,
        val badgeHeader: String,
        val etag: String,
        val expiresAtMs: Long,
    )

    private class InFlightPosterJob {
        val latch = CountDownLatch(1)
        @Volatile var result: CachedPoster? = null
    }

    @Volatile
    private var boundApi: NguonCApi = NguonCApi()
    private val registeredAdapters = ConcurrentHashMap<String, FilmSourceAdapter>()
    private val sourceIdByMainUrl = ConcurrentHashMap<String, String>()

    private val posterCacheLock = Any()
    private val posterCache = object : LinkedHashMap<String, CachedPoster>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPoster>?): Boolean {
            return false // eviction handled by putPosterLocked (count + byte budget)
        }
    }
    private var posterCacheBytes = 0L

    /** Must be called while holding [posterCacheLock]. Evicts LRU entries until under the byte budget. */
    private fun putPosterLocked(key: String, poster: CachedPoster) {
        posterCache.put(key, poster)?.let { posterCacheBytes -= it.bytes.size }
        posterCacheBytes += poster.bytes.size
        val it = posterCache.entries.iterator()
        while ((posterCacheBytes > MAX_POSTER_CACHE_BYTES || posterCache.size > MAX_CACHED_POSTERS) && it.hasNext()) {
            val e = it.next()
            if (e.key == key) continue
            posterCacheBytes -= e.value.bytes.size
            it.remove()
        }
    }
    // Only 5 AudioServerKind ordinals exist (4 distinct visual badges) on the fixed 720x1080 canonical canvas!
    private val spriteCacheLock = Any()
    private val canonicalBadgeSprites = arrayOfNulls<Bitmap>(NguonCParser.AudioServerKind.entries.size)
    // Precomputed once for the fixed 720x1080 canonical canvas (zero per-poster float/viewport math)
    internal val CANONICAL_BADGE_LAYOUT: BadgeLayoutMetrics by lazy {
        computeBadgeLayoutMetrics(CANONICAL_POSTER_WIDTH, CANONICAL_POSTER_HEIGHT)
    }

    private val inFlightPosters = ConcurrentHashMap<String, InFlightPosterJob>()
    // Caps simultaneous 480x720 ARGB_8888 renders and recycles reusable 480x720 canvas + output buffers (zero GC churn)
    private val bitmapRenderSemaphore = Semaphore(4)
    private val canvasBitmapPool = java.util.concurrent.ConcurrentLinkedQueue<Bitmap>()
    private val reusableEncodeStream = object : ThreadLocal<ByteArrayOutputStream>() {
        override fun initialValue(): ByteArrayOutputStream = ByteArrayOutputStream(56 * 1024)
    }
    private val CANONICAL_DST_RECT = Rect(0, 0, CANONICAL_POSTER_WIDTH, CANONICAL_POSTER_HEIGHT)
    private val reusableScalePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val boldSansTypeface: Typeface? by lazy {
        runCatching { Typeface.create("sans-serif", Typeface.BOLD) }.getOrNull()
    }

    init {
        FastHttpClient.registerTrimmable(this)
    }

    /**
     * Pins a deterministic primary port per extension so Coil's URL-keyed disk cache stays 100% valid
     * across app restarts regardless of plugin load order.
     */
    fun configurePreferredPort(preferredPort: Int) {
        if (preferredPort in 1024..65535) {
            preferredPrimaryPort = preferredPort
        }
    }

    fun bindApi(api: NguonCApi) {
        boundApi = api
        synchronized(posterCacheLock) {
            posterCache.clear(); posterCacheBytes = 0L
        }
    }

    fun registerAdapter(adapter: FilmSourceAdapter) {
        val id = adapter.sourceId.trim().lowercase(Locale.ROOT)
        if (id.isEmpty()) return
        registeredAdapters[id] = adapter
        val cleanMainUrl = adapter.siteUrl.trim().trimEnd('/').lowercase(Locale.ROOT)
        if (cleanMainUrl.isNotEmpty()) {
            sourceIdByMainUrl[cleanMainUrl] = id
        }
    }

    fun unregisterAdapter(sourceId: String) {
        val id = sourceId.trim().lowercase(Locale.ROOT)
        val removed = registeredAdapters.remove(id)
        if (removed != null) {
            val cleanMainUrl = removed.siteUrl.trim().trimEnd('/').lowercase(Locale.ROOT)
            sourceIdByMainUrl.remove(cleanMainUrl, id)
        }
    }

    fun resolveSourceIdForMainUrl(mainUrl: String?): String? {
        val clean = mainUrl?.trim()?.trimEnd('/')?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        return sourceIdByMainUrl[clean]
    }

    fun start(): Int = runCatching { ensureStarted() }.getOrDefault(-1)

    private fun drainCanvasBitmapPool() {
        while (true) {
            val pooled = canvasBitmapPool.poll() ?: break
            runCatching { pooled.recycle() }
        }
    }

    private fun purgeExpiredPosters() {
        val now = System.currentTimeMillis()
        synchronized(posterCacheLock) {
            val it = posterCache.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (now >= e.value.expiresAtMs) {
                    posterCacheBytes -= e.value.bytes.size
                    it.remove()
                }
            }
            if (posterCache.isEmpty()) posterCacheBytes = 0L
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                drainCanvasBitmapPool()
                synchronized(posterCacheLock) {
                    posterCache.clear()
                    posterCacheBytes = 0L
                }
                cleanupExpired()
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> {
                purgeExpiredPosters()
                cleanupExpired()
            }
        }
    }

    /**
     * Cleanly releases the loopback ServerSocket, active proxy HTTP calls, coroutines,
     * and memory caches when Cloudstream unloads or updates the plugin.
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
        inFlightPosters.clear()
        synchronized(spriteCacheLock) {
            for (i in canonicalBadgeSprites.indices) {
                canonicalBadgeSprites[i] = null
            }
        }
        drainCanvasBitmapPool()
        synchronized(posterCacheLock) {
            posterCache.clear(); posterCacheBytes = 0L
        }
    }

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
        val adFilterEnabled: Boolean = false,
        val proxyDisguisedSegmentsOnly: Boolean = false,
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

    /**
     * Bounded worker pool (scales 0..24 threads on demand and shrinks back to 0 when idle)
     * so rapid RecyclerView scrolling or HLS seeking can never trigger unbounded thread OOM.
     * Closes rejected sockets explicitly instead of leaking file descriptors under saturation.
     */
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
     * TLS config, and user DNS-over-HTTPS settings while explicitly disabling OkHttp disk `.cache(null)`
     * so `.png`-disguised MPEG-TS video segments never pollute or thrash Cloudstream's 50 MB `http_cache`.
     */
    private fun getProxyClient(): OkHttpClient {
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
            val builder = if (currentBase != null) {
                currentBase.newBuilder()
            } else {
                OkHttpClient.Builder()
            }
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

    fun buildPosterUrl(
        rawPosterUrl: String,
        language: String? = null,
        currentEpisode: String? = null,
        sourceId: String? = null,
        badgeMask: Int? = null,
    ): String {
        val resolvedMask = badgeMask ?: NguonCParser.computePosterBadgeMask(language, currentEpisode)
        return buildPosterUrlFast(
            rawPosterUrl = rawPosterUrl,
            badgeMask = resolvedMask,
            sourceId = sourceId,
            knownPort = -1,
        )
    }

    /**
     * Zero-intermediate-allocation poster URL builder for hot catalog/search loops.
     * Produces output 100% character-identical to [URLEncoder.encode] while avoiding per-card
     * `ensureStarted()` calls and `CharArrayWriter`/`BitSet` allocations.
     */
    fun buildPosterUrlFast(
        rawPosterUrl: String,
        badgeMask: Int,
        sourceId: String? = null,
        knownPort: Int = -1,
    ): String {
        val len = rawPosterUrl.length
        val isHttp = (len > 8 && rawPosterUrl.regionMatches(0, "https://", 0, 8, ignoreCase = true)) ||
            (len > 7 && rawPosterUrl.regionMatches(0, "http://", 0, 7, ignoreCase = true))
        if (!isHttp) return rawPosterUrl

        val localPort = if (knownPort > 0) knownPort else start()
        if (localPort <= 0) return rawPosterUrl

        val sb = StringBuilder(len + 72)
            .append("http://127.0.0.1:").append(localPort).append("/poster?v=")
            .append(POSTER_RENDER_VERSION)
            .append("&u=")
        appendUrlEncodedFast(sb, rawPosterUrl)
        sb.append("&b=").append(NguonCParser.normalizeBadgeMask(badgeMask))
        if (!sourceId.isNullOrBlank()) {
            sb.append("&src=")
            appendUrlEncodedFast(sb, sourceId)
        }
        return sb.toString()
    }

    internal fun appendUrlEncodedFast(sb: StringBuilder, value: String) {
        val len = value.length
        for (i in 0 until len) {
            if (value[i].code >= 0x80) {
                sb.append(URLEncoder.encode(value, "UTF-8"))
                return
            }
        }
        for (i in 0 until len) {
            val c = value[i]
            val code = c.code
            when {
                (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') ||
                    c == '.' || c == '-' || c == '*' || c == '_' -> sb.append(c)
                c == ' ' -> sb.append('+')
                else -> {
                    sb.append('%')
                    sb.append(UPPER_HEX[(code ushr 4) and 0x0F])
                    sb.append(UPPER_HEX[code and 0x0F])
                }
            }
        }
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

        val filteredM3u8 = if (adFilterEnabled) {
            HlsAdFilter.filterAds(rawM3u8, basePlaylistUrl)
        } else {
            rawM3u8
        }

        val id = java.util.UUID.randomUUID().toString().replace("-", "")
        val baseHttpUrl = basePlaylistUrl.toHttpUrlOrNull()
        val baseUri = if (baseHttpUrl == null) runCatching { URI(basePlaylistUrl) }.getOrNull() else null
        val effectiveUa = userAgent.ifBlank { NguonCApi.USER_AGENT }
        val origin = NguonCResolver.extractOrigin(referer)
            ?: NguonCResolver.extractOrigin(basePlaylistUrl)
            ?: ""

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
        // Android API 21-safe iterator removal (avoids API 24+ Collection.removeIf NoSuchMethodError)
        val iter = playlists.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value.lastAccessedAtMs < cutoff) {
                iter.remove()
            }
        }

        // Keep memory strictly bounded if user browses dozens of episodes in one session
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
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.use { sock ->
                runCatching { sock.tcpNoDelay = true }
                val input = BufferedInputStream(sock.getInputStream(), 4096)
                val output = sock.getOutputStream()

                var requestsHandled = 0
                while (requestsHandled < POSTER_MAX_KEEP_ALIVE_REQUESTS) {
                    sock.soTimeout = if (requestsHandled == 0) 20_000 else POSTER_KEEP_ALIVE_TIMEOUT_MS
                    val reqHead = readRequestHead(input) ?: break
                    if (requestsHandled > 0) {
                        sock.soTimeout = 20_000
                    }
                    requestsHandled++

                    val headOnly = reqHead.method.equals("HEAD", ignoreCase = true)
                    val qIdx = reqHead.rawTarget.indexOf('?')
                    val path = if (qIdx >= 0) reqHead.rawTarget.substring(0, qIdx) else reqHead.rawTarget
                    val query = if (qIdx >= 0) reqHead.rawTarget.substring(qIdx + 1) else ""

                    if (path == "/poster") {
                        val clientWantsClose = reqHead.headers["connection"]?.equals("close", ignoreCase = true) == true
                        val keepAlive = !clientWantsClose && requestsHandled < POSTER_MAX_KEEP_ALIVE_REQUESTS
                        handlePosterRequest(
                            output = output,
                            query = query,
                            ifNoneMatch = reqHead.headers["if-none-match"],
                            headOnly = headOnly,
                            keepAlive = keepAlive,
                        )
                        if (!keepAlive) break
                        continue
                    }

                    when {
                        path == "/pl.m3u8" -> handlePlaylistRequest(output, query, headOnly)
                        path.startsWith("/seg/") -> handleIndexedSegmentRequest(output, path, reqHead.headers, headOnly)
                        path == "/seg.ts" -> handleLegacyQuerySegmentRequest(output, query, reqHead.headers, headOnly)
                        path == "/sub.m3u8" -> handleSubPlaylistRequest(output, query, headOnly)
                        path == "/asset" -> handleAssetRequest(output, query, reqHead.headers, headOnly)
                        else -> writeSimpleResponse(output, 404, "Not Found", "text/plain; charset=utf-8", "Not found".toByteArray(StandardCharsets.UTF_8), headOnly)
                    }
                    break
                }
            }
        } catch (_: Throwable) {
            // Silently ignore Broken pipe / Connection reset / SocketTimeout when ExoPlayer seeks or idle keep-alive expires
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
        val subCacheKey = "$parentId|$targetUrl"
        subPlaylistIds[subCacheKey]?.let { existingChildId ->
            val existingChild = playlists[existingChildId]
            if (existingChild != null) {
                existingChild.touch()
                val bytes = existingChild.content.toByteArray(StandardCharsets.UTF_8)
                writeSimpleResponse(output, 200, "OK", "application/vnd.apple.mpegurl", bytes, headOnly)
                return
            } else {
                subPlaylistIds.remove(subCacheKey, existingChildId)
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
            if (!plainM3u8.startsWith("#EXTM3U")) {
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
        ifNoneMatch: String?,
        headOnly: Boolean,
        keepAlive: Boolean,
    ) {
        var targetUrl = ""
        var rawB: String? = null
        var rawSrc: String? = null
        var rawL: String? = null
        var rawE: String? = null

        var pos = 0
        val qLen = query.length
        while (pos < qLen) {
            val amp = query.indexOf('&', pos).let { if (it < 0) qLen else it }
            val eq = query.indexOf('=', pos)
            if (eq in (pos + 1) until amp) {
                val kLen = eq - pos
                val rawVal = query.substring(eq + 1, amp)
                when {
                    kLen == 1 && query[pos] == 'u' -> targetUrl = decodeUrlComponentFast(rawVal).trim()
                    kLen == 1 && query[pos] == 'b' -> rawB = rawVal
                    kLen == 3 && query.regionMatches(pos, "src", 0, 3) -> rawSrc = decodeUrlComponentFast(rawVal)
                    kLen == 1 && query[pos] == 'l' -> rawL = decodeUrlComponentFast(rawVal)
                    kLen == 1 && query[pos] == 'e' -> rawE = decodeUrlComponentFast(rawVal)
                }
            }
            pos = amp + 1
        }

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
                keepAlive = keepAlive,
            )
            return
        }

        val rawMaskParam = rawB?.toIntOrNull()
        val badgeMask = if (rawMaskParam != null) {
            NguonCParser.normalizeBadgeMask(rawMaskParam)
        } else {
            NguonCParser.computePosterBadgeMask(rawL, rawE)
        }
        val explicitSourceId = rawSrc?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val targetAdapter: FilmSourceAdapter? = if (explicitSourceId != null) {
            registeredAdapters[explicitSourceId]
        } else {
            null
        }
        // Canonical key by badgeMask deduplicates identical image+badge renders even across episode/label variants
        val cacheKey = "${explicitSourceId.orEmpty()}|$targetUrl|$badgeMask"
        val etag = "\"$POSTER_RENDER_VERSION-${Integer.toHexString(cacheKey.hashCode())}\""

        if (!ifNoneMatch.isNullOrBlank() && (ifNoneMatch == "*" || ifNoneMatch.contains(etag))) {
            writeNotModifiedPosterResponse(output, etag, keepAlive)
            return
        }

        val now = System.currentTimeMillis()
        synchronized(posterCacheLock) {
            val hit = posterCache[cacheKey]
            if (hit != null) {
                if (now < hit.expiresAtMs) {
                    writePosterResponse(output, hit.bytes, hit.contentType, hit.badgeHeader, hit.etag, headOnly, keepAlive)
                    return
                } else {
                    posterCache.remove(cacheKey)?.let { posterCacheBytes -= it.bytes.size }
                }
            }
        }

        // Coalesce concurrent identical /poster requests (e.g. same film visible in multiple Home rows)
        val ourJob = InFlightPosterJob()
        val existingJob = inFlightPosters.putIfAbsent(cacheKey, ourJob)
        if (existingJob != null) {
            runCatching { existingJob.latch.await(POSTER_INFLIGHT_WAIT_MS, TimeUnit.MILLISECONDS) }
            val shared = existingJob.result
            if (shared != null) {
                writePosterResponse(output, shared.bytes, shared.contentType, shared.badgeHeader, shared.etag, headOnly, keepAlive)
                return
            }
        }

        try {
            // Compute badges directly from canonical bitmask (O(1) array lookup, zero detail requests)
            val badges = NguonCParser.badgesFromMask(badgeMask)
            val badgeHeader = NguonCParser.badgeHeaderFromMask(badgeMask)

            val posterReferer = "${(targetAdapter?.siteUrl ?: NguonCApi.DEFAULT_SITE_URL).trimEnd('/')}/"
            val upstreamImage = fetchUpstreamImageBytes(targetUrl, posterReferer)
            if (upstreamImage == null) {
                writeSimpleResponse(
                    output = output,
                    code = 502,
                    reason = "Bad Gateway",
                    contentType = "text/plain; charset=utf-8",
                    body = "Poster upstream unreachable".toByteArray(StandardCharsets.UTF_8),
                    headOnly = headOnly,
                    keepAlive = keepAlive,
                )
                return
            }

            val (finalBytes, finalContentType) = if (badges.isEmpty()) {
                upstreamImage.first to upstreamImage.second
            } else {
                renderBadgesOntoPoster(upstreamImage.first, badges)
                    ?: (upstreamImage.first to upstreamImage.second)
            }

            val cachedPoster = CachedPoster(
                bytes = finalBytes,
                contentType = finalContentType,
                badgeHeader = badgeHeader,
                etag = etag,
                expiresAtMs = System.currentTimeMillis() + POSTER_CACHE_TTL_MS,
            )
            synchronized(posterCacheLock) {
                putPosterLocked(cacheKey, cachedPoster)
            }
            if (existingJob == null) {
                ourJob.result = cachedPoster
            }
            writePosterResponse(output, finalBytes, finalContentType, badgeHeader, etag, headOnly, keepAlive)
        } finally {
            if (existingJob == null) {
                inFlightPosters.remove(cacheKey, ourJob)
                ourJob.latch.countDown()
            }
        }
    }

    private fun decodeUrlComponentFast(raw: String): String {
        if (raw.indexOf('%') < 0 && raw.indexOf('+') < 0) return raw
        return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
    }

    private fun fetchUpstreamImageBytes(
        targetUrl: String,
        refererUrl: String = "${NguonCApi.DEFAULT_SITE_URL}/",
    ): Pair<ByteArray, String>? {
        var attempt = 0
        while (attempt < 2) {
            attempt++
            val req = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", NguonCApi.USER_AGENT)
                .header("Referer", refererUrl)
                .get()
                .build()
            try {
                getProxyClient().newCall(req).execute().use { resp ->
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
        maxCardAspect: Float = CLOUDSTREAM_CARD_MAX_ASPECT,
    ): SafeViewport {
        val w = bitmapWidth.toFloat().coerceAtLeast(1f)
        val h = bitmapHeight.toFloat().coerceAtLeast(1f)
        val imgAspect = w / h

        // Compensate for ImageView centerCrop across both narrow (0.632) and wider 3-col (0.690) cards
        // so tall posters (e.g. 9:16 / 338x600) never get top-clipped and wide posters never get right-clipped.
        val minAspect = minOf(targetCardAspect, maxCardAspect)
        val maxAspect = maxOf(targetCardAspect, maxCardAspect)
        val cropX = if (imgAspect > minAspect) {
            ((w - h * minAspect) * 0.5f).coerceAtLeast(0f)
        } else {
            0f
        }
        val cropY = if (imgAspect < maxAspect) {
            ((h - w / maxAspect) * 0.5f).coerceAtLeast(0f)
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

    /**
     * Computes centerCrop source -> destination mapping onto the fixed [CANONICAL_POSTER_WIDTH] x [CANONICAL_POSTER_HEIGHT]
     * (720x1080, 2:3) frame so every poster—whether 336x504 (2:3), 338x600 (9:16), 400x533 (3:4), or 2000x3000—is
     * normalized into the exact same 720x1080 coordinate space before badges are drawn.
     */
    internal data class CenterCropSrcRect(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    internal fun computeCanonicalCenterCropSrcRect(
        srcWidth: Int,
        srcHeight: Int,
        dstWidth: Int = CANONICAL_POSTER_WIDTH,
        dstHeight: Int = CANONICAL_POSTER_HEIGHT,
    ): CenterCropSrcRect {
        if (srcWidth <= 0 || srcHeight <= 0) return CenterCropSrcRect(0, 0, 0, 0)
        // Compare srcWidth / srcHeight vs dstWidth / dstHeight using integer cross-multiplication (exact, zero float drift)
        val lhs = srcWidth.toLong() * dstHeight.toLong()
        val rhs = dstWidth.toLong() * srcHeight.toLong()
        return when {
            lhs > rhs -> {
                // Source is wider than 2:3 -> crop left & right symmetrically
                val croppedW = ((rhs + dstHeight / 2L) / dstHeight.toLong()).toInt().coerceIn(1, srcWidth)
                val offsetX = (srcWidth - croppedW) / 2
                CenterCropSrcRect(offsetX, 0, offsetX + croppedW, srcHeight)
            }
            lhs < rhs -> {
                // Source is taller than 2:3 (e.g. 9:16) -> crop top & bottom symmetrically
                val croppedH = ((lhs + dstWidth / 2L) / dstWidth.toLong()).toInt().coerceIn(1, srcHeight)
                val offsetY = (srcHeight - croppedH) / 2
                CenterCropSrcRect(0, offsetY, srcWidth, offsetY + croppedH)
            }
            else -> CenterCropSrcRect(0, 0, srcWidth, srcHeight)
        }
    }

    internal data class BadgeLayoutMetrics(
        val safeBox: SafeViewport,
        val scale: Float,
        val badgeScale: Float,
        val marginRight: Float,
        val marginTop: Float,
        val rightAnchorX: Float,
        val startTopY: Float,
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
        targetWidth: Int = CANONICAL_POSTER_WIDTH,
        targetHeight: Int = CANONICAL_POSTER_HEIGHT,
        badgeSizeMultiplier: Float = BADGE_SIZE_SCALE,
    ): BadgeLayoutMetrics {
        val safeBox = computeTopRightSafeViewport(targetWidth, targetHeight)
        val visibleWidth = safeBox.width.coerceAtLeast(120f)
        // Reference visible card width = 568px (corresponding to a 600x900 2:3 poster inside 0.632 card)
        val viewportScale = visibleWidth / 568f
        val badgeScale = viewportScale * badgeSizeMultiplier

        // Exact symmetric visual inset (14px @ 568px ref -> 17px on 720x1080 visible frame ≈ 5dp native app margin)
        // measured inward from BOTH top and right visible card edges so every poster aligns identically like a native overlay!
        val uniformInset = kotlin.math.round(14f * viewportScale).coerceAtLeast(10f)
        val marginRight = uniformInset
        val marginTop = uniformInset
        val rightAnchorX = kotlin.math.round(safeBox.right - marginRight)
        val startTopY = kotlin.math.round(safeBox.top + marginTop)
        val gapY = kotlin.math.round(BASE_GAP_Y * badgeScale).coerceAtLeast(6f)
        val padX = kotlin.math.round(BASE_PAD_X * badgeScale).coerceAtLeast(12f)
        val pillHeight = kotlin.math.round(BASE_PILL_HEIGHT * badgeScale).coerceAtLeast(36f)
        val cornerRadius = pillHeight * 0.5f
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
            rightAnchorX = rightAnchorX,
            startTopY = startTopY,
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

    internal fun computeSampleSizeForCanonicalCanvas(
        srcWidth: Int,
        srcHeight: Int,
        dstWidth: Int = CANONICAL_POSTER_WIDTH,
        dstHeight: Int = CANONICAL_POSTER_HEIGHT,
    ): Int {
        if (srcWidth <= 0 || srcHeight <= 0) return 1
        val cropRect = computeCanonicalCenterCropSrcRect(srcWidth, srcHeight, dstWidth, dstHeight)
        var sampleSize = 1
        // Subsample during JPEG/WebP decode until the cropped region is within [1x..2x) of 720x1080:
        // e.g. KKPhim 2000x3000 decodes directly at 1000x1500 (4x less RAM & ~3.5x faster decode) with zero sharpness loss!
        while ((cropRect.width / (sampleSize * 2)) >= dstWidth &&
            (cropRect.height / (sampleSize * 2)) >= dstHeight
        ) {
            sampleSize *= 2
        }
        return sampleSize
    }

    /**
     * Renders each of the 4 server badge pills ONCE for the entire app session at fixed 720x1080 metrics
     * and stores it in [canonicalBadgeSprites] (O(1) array lookup by ordinal, zero allocations per poster).
     */
    private fun getOrRenderCanonicalBadgeSprite(
        layout: BadgeLayoutMetrics,
        badge: NguonCParser.PosterBadge,
    ): Bitmap? {
        val ordinal = badge.kind.ordinal
        canonicalBadgeSprites[ordinal]?.let { return it }
        synchronized(spriteCacheLock) {
            canonicalBadgeSprites[ordinal]?.let { return it }

            val label = badge.displayText
            if (label.isBlank()) return null

            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                color = 0xFFFFFFFF.toInt()
                boldSansTypeface?.let { typeface = it }
                hinting = Paint.HINTING_ON
                textSize = layout.baseTextSize
                setShadowLayer(2.2f * layout.badgeScale, 0f, 1.2f * layout.badgeScale, 0x88000000.toInt())
            }
            var textWidth = textPaint.measureText(label)
            val maxTextWidth = (layout.maxPillWidth - layout.padX * 2f).coerceAtLeast(56f * layout.badgeScale)
            if (textWidth > maxTextWidth && textWidth > 0f) {
                textPaint.textSize = (layout.baseTextSize * (maxTextWidth / textWidth)).coerceAtLeast(layout.minTextSize)
                textWidth = textPaint.measureText(label)
            }

            val pillWidth = kotlin.math.ceil((textWidth + layout.padX * 2f).toDouble()).toFloat()
                .coerceAtMost(layout.maxPillWidth)
            val spriteW = kotlin.math.ceil(pillWidth.toDouble()).toInt().coerceAtLeast(1)
            val spriteH = kotlin.math.ceil((layout.pillHeight + layout.shadowOffset).toDouble()).toInt().coerceAtLeast(1)

            val sprite = Bitmap.createBitmap(spriteW, spriteH, Bitmap.Config.ARGB_8888)
            @Suppress("SENSELESS_COMPARISON")
            if (sprite == null) return null // Guard against JVM unit-test stub returning null

            val canvas = Canvas(sprite)
            val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = 0x5C000000
            }
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = when (badge.kind) {
                    NguonCParser.AudioServerKind.LONG_TIENG -> 0xF6C2410C.toInt()  // Rich Deep Orange
                    NguonCParser.AudioServerKind.THUYET_MINH -> 0xF61D4ED8.toInt() // Crisp Royal Blue
                    NguonCParser.AudioServerKind.PHU_DE -> 0xF618181B.toInt()      // Solid Charcoal Black
                    NguonCParser.AudioServerKind.TRAILER -> 0xF6BE123C.toInt()     // Vivid Crimson
                    NguonCParser.AudioServerKind.OTHER -> 0xF618181B.toInt()
                }
            }
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = layout.borderStrokeWidth
                color = 0x58FFFFFF
            }
            val borderHalfInset = layout.borderStrokeWidth * 0.5f
            val borderRadius = (layout.cornerRadius - borderHalfInset).coerceAtLeast(0f)

            val rect = RectF(0f, 0f, pillWidth, layout.pillHeight)
            val shadowRect = RectF(0f, layout.shadowOffset, pillWidth, layout.pillHeight + layout.shadowOffset)
            val borderRect = RectF(
                borderHalfInset,
                borderHalfInset,
                pillWidth - borderHalfInset,
                layout.pillHeight - borderHalfInset,
            )

            canvas.drawRoundRect(shadowRect, layout.cornerRadius, layout.cornerRadius, shadowPaint)
            canvas.drawRoundRect(rect, layout.cornerRadius, layout.cornerRadius, bgPaint)
            canvas.drawRoundRect(borderRect, borderRadius, borderRadius, borderPaint)

            val fm = textPaint.fontMetrics
            val baseline = kotlin.math.round(layout.pillHeight * 0.5f - (fm.ascent + fm.descent) * 0.5f)
            val textX = kotlin.math.round(pillWidth * 0.5f - textWidth * 0.5f)
            canvas.drawText(label, textX, baseline, textPaint)

            canonicalBadgeSprites[ordinal] = sprite
            return sprite
        }
    }

    private fun acquireCanonicalCanvasBitmap(): Bitmap? {
        while (true) {
            val pooled = canvasBitmapPool.poll() ?: break
            if (!pooled.isRecycled &&
                pooled.isMutable &&
                pooled.width == CANONICAL_POSTER_WIDTH &&
                pooled.height == CANONICAL_POSTER_HEIGHT
            ) {
                return pooled
            }
        }
        return Bitmap.createBitmap(CANONICAL_POSTER_WIDTH, CANONICAL_POSTER_HEIGHT, Bitmap.Config.ARGB_8888)
    }

    private fun releaseCanonicalCanvasBitmap(bitmap: Bitmap?) {
        if (bitmap == null || bitmap.isRecycled || !bitmap.isMutable) return
        if (bitmap.width == CANONICAL_POSTER_WIDTH &&
            bitmap.height == CANONICAL_POSTER_HEIGHT &&
            canvasBitmapPool.size < 4
        ) {
            canvasBitmapPool.offer(bitmap)
        } else {
            runCatching { bitmap.recycle() }
        }
    }

    private fun renderBadgesOntoPoster(
        sourceBytes: ByteArray,
        badges: List<NguonCParser.PosterBadge>,
    ): Pair<ByteArray, String>? {
        if (badges.isEmpty()) return null
        var permitAcquired = false
        var decoded: Bitmap? = null
        var workBitmap: Bitmap? = null
        var borrowedFromPool = false
        return try {
            permitAcquired = bitmapRenderSemaphore.tryAcquire(20, TimeUnit.SECONDS)
            if (!permitAcquired) return null

            // 1. Header-only bounds read + aggressive power-of-2 subsampling toward 720x1080
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(sourceBytes, 0, sourceBytes.size, boundsOpts)
            val rawW = boundsOpts.outWidth
            val rawH = boundsOpts.outHeight
            if (rawW <= 0 || rawH <= 0) return null

            val sampleSize = computeSampleSizeForCanonicalCanvas(rawW, rawH)
            val isExactCanonical = sampleSize == 1 &&
                rawW == CANONICAL_POSTER_WIDTH &&
                rawH == CANONICAL_POSTER_HEIGHT

            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
                inMutable = isExactCanonical
                inSampleSize = sampleSize
            }
            decoded = BitmapFactory.decodeByteArray(sourceBytes, 0, sourceBytes.size, opts) ?: return null
            val srcW = decoded.width
            val srcH = decoded.height
            if (srcW <= 0 || srcH <= 0) return null

            // 2. Normalize EVERY poster into the fixed 720x1080 (2:3) frame using centerCrop + pooled canvas bitmap:
            //    - Zero new 3.1 MB Bitmap allocations after warm-up (reuses max 4 pooled 720x1080 bitmaps)
            //    - Guarantees identical badge coordinates & visual size across 2:3, 9:16, 3:4, and 4:3 source art!
            if (decoded.isMutable && srcW == CANONICAL_POSTER_WIDTH && srcH == CANONICAL_POSTER_HEIGHT) {
                workBitmap = decoded
            } else {
                val pooledOrCreated = acquireCanonicalCanvasBitmap()
                @Suppress("SENSELESS_COMPARISON")
                if (pooledOrCreated == null) return null // Guard against JVM unit-test stub returning null
                workBitmap = pooledOrCreated
                borrowedFromPool = true

                val crop = computeCanonicalCenterCropSrcRect(srcW, srcH)
                val srcRect = Rect(crop.left, crop.top, crop.right, crop.bottom)
                Canvas(workBitmap).drawBitmap(decoded, srcRect, CANONICAL_DST_RECT, reusableScalePaint)
                runCatching { decoded.recycle() }
                decoded = null
            }

            // 3. Blit pre-rendered static badge sprites at locked top-right coordinates (zero float layout math per poster)
            val canvas = Canvas(workBitmap)
            val layout = CANONICAL_BADGE_LAYOUT
            val maxBottomY = layout.safeBox.top + layout.safeBox.height * 0.85f
            val minLeftX = layout.safeBox.left + layout.marginRight
            val rightAnchorX = layout.rightAnchorX
            var currentY = layout.startTopY

            for (badge in badges) {
                val sprite = getOrRenderCanonicalBadgeSprite(layout, badge) ?: continue
                val leftX = (rightAnchorX - sprite.width).coerceAtLeast(minLeftX)
                canvas.drawBitmap(sprite, leftX, currentY, null)

                currentY += layout.pillHeight + layout.gapY
                if (currentY + layout.pillHeight > maxBottomY) break
            }

            // 4. Encode using thread-local reusable 56 KB buffer (zero byte[] resizing churn, Android API 21 compatible)
            val out = reusableEncodeStream.get() ?: ByteArrayOutputStream(56 * 1024)
            out.reset()
            if (workBitmap.compress(Bitmap.CompressFormat.JPEG, POSTER_JPEG_QUALITY, out)) {
                val jpegBytes = out.toByteArray()
                if (jpegBytes.isNotEmpty()) {
                    return jpegBytes to "image/jpeg"
                }
            }
            out.reset()
            if (!workBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                return null
            }
            out.toByteArray().takeIf { it.isNotEmpty() }?.let { it to "image/png" }
        } catch (_: Throwable) {
            null
        } finally {
            if (borrowedFromPool && workBitmap != null) {
                releaseCanonicalCanvasBitmap(workBitmap)
            } else if (workBitmap != null && workBitmap !== decoded) {
                runCatching { workBitmap.recycle() }
            }
            if (decoded != null) {
                runCatching { decoded.recycle() }
            }
            if (permitAcquired) {
                bitmapRenderSemaphore.release()
            }
        }
    }

    private fun writePosterResponse(
        output: OutputStream,
        body: ByteArray,
        contentType: String,
        badgeHeader: String,
        etag: String,
        headOnly: Boolean,
        keepAlive: Boolean,
    ) {
        val sb = StringBuilder(320)
            .append("HTTP/1.1 200 OK\r\n")
            .append("Content-Type: ").append(contentType).append("\r\n")
            .append("Content-Length: ").append(body.size).append("\r\n")
            .append("Cache-Control: public, max-age=").append(POSTER_CACHE_MAX_AGE_SECONDS).append(", immutable\r\n")
            .append("ETag: ").append(etag).append("\r\n")
        if (badgeHeader.isNotEmpty()) {
            sb.append("X-NguonC-Badges: ").append(badgeHeader).append("\r\n")
        }
        if (keepAlive) {
            sb.append("Connection: keep-alive\r\nKeep-Alive: timeout=4, max=").append(POSTER_MAX_KEEP_ALIVE_REQUESTS).append("\r\n\r\n")
        } else {
            sb.append("Connection: close\r\n\r\n")
        }
        output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
        if (!headOnly && body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    private fun writeNotModifiedPosterResponse(
        output: OutputStream,
        etag: String,
        keepAlive: Boolean,
    ) {
        val sb = StringBuilder(220)
            .append("HTTP/1.1 304 Not Modified\r\n")
            .append("Cache-Control: public, max-age=").append(POSTER_CACHE_MAX_AGE_SECONDS).append(", immutable\r\n")
            .append("ETag: ").append(etag).append("\r\n")
        if (keepAlive) {
            sb.append("Connection: keep-alive\r\nKeep-Alive: timeout=4, max=").append(POSTER_MAX_KEEP_ALIVE_REQUESTS).append("\r\n\r\n")
        } else {
            sb.append("Connection: close\r\n\r\n")
        }
        output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
        output.flush()
    }

    private fun writeSimpleResponse(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        headOnly: Boolean,
        keepAlive: Boolean = false,
    ) {
        val connHeader = if (keepAlive) "Connection: keep-alive\r\n\r\n" else "Connection: close\r\n\r\n"
        val header = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            connHeader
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
