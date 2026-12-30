package com.lotusstream

import android.content.ComponentCallbacks2
import com.lagradost.cloudstream3.app
import com.lotusstream.hls.HlsAdFilter
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.IOException
import java.io.OutputStream
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight loopback HTTP/1.1 Keep-Alive proxy (`127.0.0.1`) strictly for HLS video playback
 * (`NguonC` & `KKPhim`), powered by the shared [LoopbackHttpServer].
 *
 * 1. Rewrites disguised `.png`/image MPEG-TS segments (StreamC) to `.ts` with `Content-Type: video/mp2t`
 *    so Media3 / ExoPlayer never rejects them with `ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED (3003)`.
 * 2. Supports lazy Master `.m3u8` registration ([registerLazyPlaylist]) so multi-server providers
 *    (such as KKPhim) only fetch & filter the Master/Variant `.m3u8` via [HlsAdFilter] when ExoPlayer
 *    actually opens the stream — zero upfront `.m3u8` downloads during `loadLinks()` and zero startup
 *    during `getMainPage()` / `search()`.
 * 3. Pre-caches UTF-8 `ByteArray` payloads for all rewritten playlists, coalesces concurrent
 *    sub-playlist materializations, and reuses per-worker `32 KB` buffers over HTTP/1.1 Keep-Alive sockets.
 */
object LocalHlsProxy : FastHttpClient.MemoryTrimmable {

    const val PORT_NGUONC = 43829
    const val PORT_KKPHIM = 43830

    private const val PLAYLIST_TTL_MS = 6 * 60 * 60 * 1000L
    private const val CLEANUP_INTERVAL_MS = 30_000L
    private const val MAX_STORED_PLAYLISTS = 48
    private const val PROXY_MAX_WORKER_THREADS = 16
    private const val PROXY_QUEUE_CAPACITY = 256
    private val PREFERRED_PORTS = intArrayOf(43829, 43830, 43831, 43832, 43833, 43834, 43835, 43836)
    private val EMPTY_BYTES = ByteArray(0)
    private val URI_ATTR_REGEX = Regex("""URI="([^"]+)"""")

    @Volatile
    private var preferredPrimaryPort: Int = PORT_NGUONC

    @Volatile
    internal var customClientOverride: OkHttpClient? = null

    private val lastCleanupAtMs = AtomicLong(0L)

    private val server = LoopbackHttpServer(
        threadNamePrefix = "nguonc-hls-proxy",
        maxWorkerThreads = PROXY_MAX_WORKER_THREADS,
        queueCapacity = PROXY_QUEUE_CAPACITY,
        handler = ::dispatchRequest,
    )

    init {
        FastHttpClient.registerTrimmable(this)
    }

    fun configurePreferredPort(preferredPort: Int) {
        if (preferredPort in 1024..65535) {
            preferredPrimaryPort = preferredPort
        }
    }

    fun isRunning(): Boolean = server.isRunning()

    fun start(): Int = runCatching { ensureStarted() }.getOrDefault(-1)

    override fun onTrimMemory(level: Int) {
        when (FastHttpClient.classifyTrimMemory(level)) {
            FastHttpClient.TrimAction.CLEAR_ALL -> trimPlaylistsToMax(keepCount = 8)
            FastHttpClient.TrimAction.TRIM_PARTIAL -> trimPlaylistsToMax(keepCount = 12)
            FastHttpClient.TrimAction.PURGE_EXPIRED -> cleanupExpired(force = true)
            FastHttpClient.TrimAction.NONE -> {}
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
        lazyPlaylistIds.clear()
    }

    data class LazyDelegateResolution(
        val url: String,
        val referer: String = "",
        val userAgent: String = NguonCApi.USER_AGENT,
        val videoHash: String = "",
        val adFilterEnabled: Boolean = false,
        val proxyDisguisedSegmentsOnly: Boolean = false,
        val extraPlaylistHeaders: Map<String, String> = emptyMap(),
    )

    private class StoredPlaylist(
        @Volatile var contentBytes: ByteArray,
        @Volatile var segments: List<String>,
        @Volatile var referer: String,
        @Volatile var origin: String,
        @Volatile var userAgent: String,
        @Volatile var videoHash: String,
        @Volatile var adFilterEnabled: Boolean = false,
        @Volatile var proxyDisguisedSegmentsOnly: Boolean = false,
        @Volatile var lazyTargetUrl: String? = null,
        @Volatile var lazyDelegateSupplier: (() -> LazyDelegateResolution?)? = null,
        @Volatile var extraPlaylistHeaders: Map<String, String> = emptyMap(),
        @Volatile var lastAccessedAtMs: Long = System.currentTimeMillis(),
    ) {
        fun touch() {
            lastAccessedAtMs = System.currentTimeMillis()
        }
    }

    private val playlists = ConcurrentHashMap<String, StoredPlaylist>()
    private val subPlaylistIds = ConcurrentHashMap<String, String>()
    // Fixed 16-way lock striping: 100% Android API 21 compatible (zero `computeIfAbsent` / `java.util.function.Function`)
    // and zero orphaned lock leaks on failed sub-playlist fetches.
    private val subPlaylistStripedLocks = Array(16) { Any() }
    private val lazyPlaylistIds = ConcurrentHashMap<String, String>()

    private fun subPlaylistLockFor(key: String): Any =
        subPlaylistStripedLocks[(key.hashCode() and 0x7FFF_FFFF) and 15]

    private val proxyClientLock = Any()

    @Volatile
    private var lastBaseClientRef: OkHttpClient? = null

    @Volatile
    private var cachedProxyClient: OkHttpClient? = null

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
                threadNamePrefix = "nguonc-hls-http",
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

    private fun ensureStarted(): Int {
        FastHttpClient.registerTrimmable(this)
        return server.ensureStarted(PREFERRED_PORTS, preferredPrimaryPort)
    }

    fun registerPlaylist(
        rawM3u8: String,
        basePlaylistUrl: String,
        referer: String,
        userAgent: String,
        videoHash: String = "",
        adFilterEnabled: Boolean = false,
        proxyDisguisedSegmentsOnly: Boolean = false,
        extraPlaylistHeaders: Map<String, String> = emptyMap(),
    ): String {
        val localPort = ensureStarted()
        cleanupExpired(force = false)

        val id = UUID.randomUUID().toString().replace("-", "")
        val effectiveUa = userAgent.ifBlank { NguonCApi.USER_AGENT }
        val origin = NguonCResolver.extractOrigin(referer)
            ?: NguonCResolver.extractOrigin(basePlaylistUrl)
            ?: ""

        val (rewrittenBytes, segments) = rewritePlaylistContentBytes(
            id = id,
            localPort = localPort,
            rawM3u8 = rawM3u8,
            basePlaylistUrl = basePlaylistUrl,
            adFilterEnabled = adFilterEnabled,
            proxyDisguisedSegmentsOnly = proxyDisguisedSegmentsOnly,
        )

        playlists[id] = StoredPlaylist(
            contentBytes = rewrittenBytes,
            segments = segments,
            referer = referer,
            origin = origin,
            userAgent = effectiveUa,
            videoHash = videoHash,
            adFilterEnabled = adFilterEnabled,
            proxyDisguisedSegmentsOnly = proxyDisguisedSegmentsOnly,
            extraPlaylistHeaders = extraPlaylistHeaders,
        )
        return "http://127.0.0.1:$localPort/pl.m3u8?id=$id"
    }

    fun registerLazyPlaylist(
        targetPlaylistUrl: String,
        referer: String,
        userAgent: String = NguonCApi.USER_AGENT,
        videoHash: String = "",
        adFilterEnabled: Boolean = true,
        proxyDisguisedSegmentsOnly: Boolean = true,
    ): String {
        val localPort = ensureStarted()
        cleanupExpired(force = false)

        val effectiveUa = userAgent.ifBlank { NguonCApi.USER_AGENT }
        val dedupKey = "$targetPlaylistUrl|$referer|$adFilterEnabled|$proxyDisguisedSegmentsOnly"
        lazyPlaylistIds[dedupKey]?.let { existingId ->
            val existing = playlists[existingId]
            if (existing != null) {
                existing.touch()
                return "http://127.0.0.1:$localPort/pl.m3u8?id=$existingId"
            } else {
                lazyPlaylistIds.remove(dedupKey, existingId)
            }
        }

        val id = UUID.randomUUID().toString().replace("-", "")
        val origin = NguonCResolver.extractOrigin(targetPlaylistUrl)
            ?: NguonCResolver.extractOrigin(referer)
            ?: ""

        playlists[id] = StoredPlaylist(
            contentBytes = EMPTY_BYTES,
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

    /**
     * Registers a zero-HTTP lazy StreamC/embed resolver callback that is only invoked if ExoPlayer
     * actually selects and opens this secondary audio track (`Lồng Tiếng` / `Thuyết Minh` / `Phụ Đề`).
     */
    fun registerLazyDelegate(
        dedupKey: String,
        referer: String,
        userAgent: String = NguonCApi.USER_AGENT,
        delegateUrlSupplier: () -> String?,
    ): String {
        val effectiveUa = userAgent.ifBlank { NguonCApi.USER_AGENT }
        return registerLazyDelegateResolved(
            dedupKey = dedupKey,
            referer = referer,
            userAgent = effectiveUa,
        ) {
            val resolvedUrl = delegateUrlSupplier.invoke()?.takeIf { it.isNotBlank() } ?: return@registerLazyDelegateResolved null
            LazyDelegateResolution(
                url = resolvedUrl,
                referer = referer,
                userAgent = effectiveUa,
            )
        }
    }

    fun registerLazyDelegateResolved(
        dedupKey: String,
        referer: String,
        userAgent: String = NguonCApi.USER_AGENT,
        delegateSupplier: () -> LazyDelegateResolution?,
    ): String {
        val localPort = ensureStarted()
        cleanupExpired(force = false)

        val effectiveUa = userAgent.ifBlank { NguonCApi.USER_AGENT }
        val fullKey = "delegate|$dedupKey"
        lazyPlaylistIds[fullKey]?.let { existingId ->
            val existing = playlists[existingId]
            if (existing != null && existing.contentBytes.isEmpty() && existing.lazyDelegateSupplier != null) {
                existing.lazyDelegateSupplier = delegateSupplier
                existing.touch()
                return "http://127.0.0.1:$localPort/pl.m3u8?id=$existingId"
            } else {
                lazyPlaylistIds.remove(fullKey, existingId)
            }
        }

        val id = UUID.randomUUID().toString().replace("-", "")
        val origin = NguonCResolver.extractOrigin(referer).orEmpty()
        playlists[id] = StoredPlaylist(
            contentBytes = EMPTY_BYTES,
            segments = emptyList(),
            referer = referer,
            origin = origin,
            userAgent = effectiveUa,
            videoHash = "",
            lazyDelegateSupplier = delegateSupplier,
        )
        lazyPlaylistIds[fullKey] = id
        return "http://127.0.0.1:$localPort/pl.m3u8?id=$id"
    }

    private fun rewritePlaylistContentBytes(
        id: String,
        localPort: Int,
        rawM3u8: String,
        basePlaylistUrl: String,
        adFilterEnabled: Boolean,
        proxyDisguisedSegmentsOnly: Boolean,
    ): Pair<ByteArray, List<String>> {
        val filteredM3u8 = if (adFilterEnabled) {
            HlsAdFilter.filterAds(rawM3u8, basePlaylistUrl)
        } else {
            rawM3u8
        }

        val baseHttpUrl = basePlaylistUrl.toHttpUrlOrNull()
        val baseUri = if (baseHttpUrl == null) runCatching { URI(basePlaylistUrl) }.getOrNull() else null
        val segments = ArrayList<String>(256)
        val out = StringBuilder(filteredM3u8.length + 1024)
        var expectVariantStream = false
        var firstLine = true

        for (line in filteredM3u8.lineSequence()) {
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
                    } else if (proxyDisguisedSegmentsOnly && !isDisguisedImageSegmentPath(absUrl)) {
                        out.append(absUrl)
                    } else {
                        val segIdx = segments.size
                        segments.add(absUrl)
                        out.append("http://127.0.0.1:").append(localPort)
                            .append("/seg/").append(id).append('/').append(segIdx).append(".ts")
                    }
                }
            }
        }
        return out.toString().toByteArray(StandardCharsets.UTF_8) to segments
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

    private fun isDisguisedImageSegmentPath(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#')
        val dot = clean.lastIndexOf('.')
        if (dot < 0) return false
        return when (clean.substring(dot + 1).lowercase(Locale.ROOT)) {
            "png", "jpg", "jpeg", "webp", "gif", "bmp", "ico" -> true
            else -> false
        }
    }

    private fun cleanupExpired(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && playlists.size < MAX_STORED_PLAYLISTS) {
            val prev = lastCleanupAtMs.get()
            if (now - prev < CLEANUP_INTERVAL_MS || !lastCleanupAtMs.compareAndSet(prev, now)) {
                return
            }
        } else {
            lastCleanupAtMs.set(now)
        }

        val cutoff = now - PLAYLIST_TTL_MS
        val iter = playlists.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().value.lastAccessedAtMs < cutoff) {
                iter.remove()
            }
        }

        while (playlists.size > MAX_STORED_PLAYLISTS) {
            val oldestKey = playlists.entries.minByOrNull { it.value.lastAccessedAtMs }?.key ?: break
            if (playlists.remove(oldestKey) == null) break
        }

        pruneSecondaryIndexes()
    }

    private fun trimPlaylistsToMax(keepCount: Int) {
        cleanupExpired(force = true)
        val safeKeep = keepCount.coerceAtLeast(0)
        while (playlists.size > safeKeep) {
            val oldestKey = playlists.entries.minByOrNull { it.value.lastAccessedAtMs }?.key ?: break
            if (playlists.remove(oldestKey) == null) break
        }
        pruneSecondaryIndexes()
    }

    private fun pruneSecondaryIndexes() {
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
            path == "/seg.ts" -> handleLegacyQuerySegmentRequest(output, query, req.headers, headOnly, keepAlive)
            path == "/sub.m3u8" -> handleSubPlaylistRequest(output, query, headOnly, keepAlive)
            path == "/asset" -> handleAssetRequest(output, query, req.headers, headOnly, keepAlive)
            else -> LoopbackHttpServer.writeSimpleStatus(output, 404, "Not Found", headOnly, keepAlive, "Not found")
        }
    }

    private fun handlePlaylistRequest(
        output: OutputStream,
        query: String,
        headOnly: Boolean,
        keepAlive: Boolean,
    ): Boolean {
        val params = LoopbackHttpServer.parseQuery(query)
        val id = params["id"].orEmpty()
        val entry = playlists[id]
            ?: return LoopbackHttpServer.writeSimpleStatus(output, 404, "Not Found", headOnly, keepAlive, "Playlist not found")
        entry.touch()

        if (entry.contentBytes.isEmpty() && (!entry.lazyTargetUrl.isNullOrBlank() || entry.lazyDelegateSupplier != null)) {
            val statusError = materializeLazyPlaylist(id, entry)
            if (statusError != null) {
                return LoopbackHttpServer.writeSimpleStatus(output, statusError.first, "Upstream Error", headOnly, keepAlive, statusError.second)
            }
        }

        return LoopbackHttpServer.writeBytesResponse(
            output = output,
            code = 200,
            reason = "OK",
            contentType = "application/vnd.apple.mpegurl",
            body = entry.contentBytes,
            headOnly = headOnly,
            keepAlive = keepAlive,
            noStoreCache = true,
        )
    }

    private fun rebindPlaylistIdBytes(
        contentBytes: ByteArray,
        fromId: String,
        toId: String,
    ): ByteArray {
        if (fromId.isEmpty() || fromId == toId || contentBytes.isEmpty()) return contentBytes
        val manifest = String(contentBytes, StandardCharsets.UTF_8)
        val rebound = manifest
            .replace("/seg/$fromId/", "/seg/$toId/")
            .replace("?id=$fromId&", "?id=$toId&")
        return if (rebound === manifest) contentBytes else rebound.toByteArray(StandardCharsets.UTF_8)
    }

    private fun materializeLazyPlaylist(id: String, entry: StoredPlaylist): Pair<Int, String>? {
        if (entry.contentBytes.isNotEmpty()) return null
        synchronized(entry) {
            if (entry.contentBytes.isNotEmpty()) return null

            var resolvedUpstreamUrl: String? = entry.lazyTargetUrl
            val delegateSupplier = entry.lazyDelegateSupplier
            if (delegateSupplier != null) {
                val resolution = runCatching { delegateSupplier.invoke() }.getOrNull()
                    ?: return 502 to "Upstream stream unavailable"
                val resolvedUrl = resolution.url.trim()
                if (resolvedUrl.isEmpty()) {
                    return 502 to "Upstream stream unavailable"
                }

                val isLocalLoopback = resolvedUrl.startsWith("http://127.0.0.1:", ignoreCase = true) &&
                    resolvedUrl.contains("/pl.m3u8?")
                if (isLocalLoopback) {
                    val delegatedId = LoopbackHttpServer.parseQuery(resolvedUrl.substringAfter('?', ""))["id"].orEmpty()
                    val delegated = when {
                        delegatedId.isEmpty() -> null
                        delegatedId == id -> playlists[id]
                        else -> playlists.remove(delegatedId)
                    }
                    if (delegated != null && delegated.contentBytes.isNotEmpty()) {
                        entry.referer = delegated.referer
                        entry.origin = delegated.origin
                        entry.userAgent = delegated.userAgent
                        entry.videoHash = delegated.videoHash
                        entry.adFilterEnabled = delegated.adFilterEnabled
                        entry.proxyDisguisedSegmentsOnly = delegated.proxyDisguisedSegmentsOnly
                        entry.extraPlaylistHeaders = delegated.extraPlaylistHeaders
                        entry.segments = delegated.segments
                        entry.contentBytes = rebindPlaylistIdBytes(
                            contentBytes = delegated.contentBytes,
                            fromId = delegatedId,
                            toId = id,
                        )
                        entry.lazyDelegateSupplier = null
                        entry.touch()
                        return null
                    }
                    return 502 to "Upstream playlist materialization failed"
                }

                if (!resolvedUrl.startsWith("http://", ignoreCase = true) &&
                    !resolvedUrl.startsWith("https://", ignoreCase = true)
                ) {
                    return 502 to "Invalid resolved upstream playlist URL"
                }

                if (resolution.referer.isNotBlank()) {
                    entry.referer = resolution.referer
                }
                val resolvedOrigin = NguonCResolver.extractOrigin(resolution.referer)
                    ?: NguonCResolver.extractOrigin(resolvedUrl)
                if (!resolvedOrigin.isNullOrBlank()) {
                    entry.origin = resolvedOrigin
                }
                if (resolution.userAgent.isNotBlank()) {
                    entry.userAgent = resolution.userAgent
                }
                if (resolution.videoHash.isNotBlank()) {
                    entry.videoHash = resolution.videoHash
                }
                entry.adFilterEnabled = resolution.adFilterEnabled
                entry.proxyDisguisedSegmentsOnly = resolution.proxyDisguisedSegmentsOnly
                if (resolution.extraPlaylistHeaders.isNotEmpty()) {
                    entry.extraPlaylistHeaders = resolution.extraPlaylistHeaders
                }
                resolvedUpstreamUrl = resolvedUrl
            }

            val targetUrl = resolvedUpstreamUrl ?: return 404 to "Missing playlist URL"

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
                if (entry.origin.isNotBlank()) reqBuilder.header("Origin", entry.origin)
                for ((hk, hv) in entry.extraPlaylistHeaders) {
                    if (!hk.equals("User-Agent", ignoreCase = true) &&
                        !hk.equals("Referer", ignoreCase = true) &&
                        !hk.equals("Origin", ignoreCase = true)
                    ) {
                        reqBuilder.header(hk, hv)
                    }
                }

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
                            val (rewrittenBytes, segments) = rewritePlaylistContentBytes(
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
                            entry.lazyTargetUrl = effectiveBaseUrl
                            entry.lazyDelegateSupplier = null
                            entry.segments = segments
                            entry.contentBytes = rewrittenBytes
                            entry.touch()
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
        val segs = entry?.segments
        if (entry == null || segs == null || segIndex == null || segIndex !in segs.indices) {
            return LoopbackHttpServer.writeSimpleStatus(output, 404, "Not Found", headOnly, keepAlive, "Segment not found")
        }
        entry.touch()
        return streamUpstreamResource(
            output = output,
            targetUrl = segs[segIndex],
            referer = entry.referer,
            origin = entry.origin,
            userAgent = entry.userAgent,
            clientHeaders = clientHeaders,
            forcedContentType = "video/mp2t",
            headOnly = headOnly,
            keepAlive = keepAlive,
        )
    }

    private fun handleLegacyQuerySegmentRequest(
        output: OutputStream,
        query: String,
        clientHeaders: Map<String, String>,
        headOnly: Boolean,
        keepAlive: Boolean,
    ): Boolean {
        val params = LoopbackHttpServer.parseQuery(query)
        val targetUrl = params["u"].orEmpty()
        val referer = params["r"].orEmpty()
        val ua = params["ua"].orEmpty().ifBlank { NguonCApi.USER_AGENT }
        val origin = NguonCResolver.extractOrigin(referer).orEmpty()

        return streamUpstreamResource(
            output = output,
            targetUrl = targetUrl,
            referer = referer,
            origin = origin,
            userAgent = ua,
            clientHeaders = clientHeaders,
            forcedContentType = "video/mp2t",
            headOnly = headOnly,
            keepAlive = keepAlive,
        )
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
        val parent = playlists[id]
        parent?.touch()

        return streamUpstreamResource(
            output = output,
            targetUrl = targetUrl,
            referer = parent?.referer.orEmpty(),
            origin = parent?.origin.orEmpty(),
            userAgent = parent?.userAgent ?: NguonCApi.USER_AGENT,
            clientHeaders = clientHeaders,
            forcedContentType = null,
            headOnly = headOnly,
            keepAlive = keepAlive,
        )
    }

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
                return LoopbackHttpServer.writeBytesResponse(output, 200, "OK", "application/vnd.apple.mpegurl", existingChild.contentBytes, headOnly, keepAlive, noStoreCache = true)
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
            val targetOrigin = NguonCResolver.extractOrigin(targetUrl).orEmpty()
            val origin = parent?.origin?.takeIf { it.isNotBlank() } ?: targetOrigin
            val ua = parent?.userAgent ?: NguonCApi.USER_AGENT
            val videoHash = parent?.videoHash.orEmpty()
            val extraHeaders = if (parent != null &&
                parent.extraPlaylistHeaders.isNotEmpty() &&
                targetOrigin.isNotEmpty() &&
                targetOrigin.equals(parent.origin, ignoreCase = true)
            ) {
                parent.extraPlaylistHeaders
            } else {
                emptyMap()
            }

            val reqBuilder = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", ua)
                .get()
            if (referer.isNotBlank()) reqBuilder.header("Referer", referer)
            if (origin.isNotBlank()) reqBuilder.header("Origin", origin)
            for ((hk, hv) in extraHeaders) {
                reqBuilder.header(hk, hv)
            }

            getProxyClient().newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@synchronized Result.failure(UpstreamHttpException(resp.code, "Upstream playlist error"))
                }
                val rawText = (resp.body as ResponseBody?)?.string()?.trim().orEmpty()
                val plainM3u8 = if (rawText.contains("#ENC-AESGCM") && videoHash.isNotBlank()) {
                    runCatching { NguonCResolver.decryptAesGcmPlaylist(rawText, videoHash) }.getOrNull().orEmpty()
                } else {
                    rawText
                }
                if (!plainM3u8.startsWith("#EXTM3U", ignoreCase = true)) {
                    return@synchronized Result.failure(UpstreamHttpException(502, "Invalid upstream M3U8"))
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
                    extraPlaylistHeaders = extraHeaders,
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
                LoopbackHttpServer.writeBytesResponse(output, 200, "OK", "application/vnd.apple.mpegurl", bytes, headOnly, keepAlive, noStoreCache = true)
            },
            onFailure = { err ->
                val code = (err as? UpstreamHttpException)?.code ?: 502
                LoopbackHttpServer.writeSimpleStatus(output, code, "Upstream Error", headOnly, keepAlive, err.message ?: "Upstream error")
            },
        )
    }

    private class UpstreamHttpException(val code: Int, message: String) : IOException(message)

    private fun streamUpstreamResource(
        output: OutputStream,
        targetUrl: String,
        referer: String,
        origin: String,
        userAgent: String,
        clientHeaders: Map<String, String>,
        forcedContentType: String?,
        headOnly: Boolean,
        keepAlive: Boolean,
    ): Boolean {
        if (!targetUrl.startsWith("http://", ignoreCase = true) && !targetUrl.startsWith("https://", ignoreCase = true)) {
            return LoopbackHttpServer.writeSimpleStatus(output, 400, "Bad Request", headOnly, keepAlive, "Invalid segment URL")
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

                if (headOnly) reqBuilder.head() else reqBuilder.get()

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
                ?: return LoopbackHttpServer.writeSimpleStatus(output, 502, "Bad Gateway", headOnly, keepAlive, lastError?.message ?: "Upstream unreachable")

            if (!resp.isSuccessful && resp.code != 206) {
                return LoopbackHttpServer.writeSimpleStatus(output, resp.code, "Upstream Error", headOnly, keepAlive, "Upstream HTTP ${resp.code}")
            }

            val body = resp.body as ResponseBody?
            if (body == null && !headOnly) {
                return LoopbackHttpServer.writeSimpleStatus(output, 502, "Bad Gateway", false, keepAlive, "Empty upstream body")
            }

            val statusCode = resp.code
            val statusReason = if (statusCode == 206) "Partial Content" else "OK"
            val contentType = forcedContentType
                ?: resp.header("Content-Type")?.takeIf { it.isNotBlank() }
                ?: "application/octet-stream"
            val contentLength = resp.header("Content-Length")?.toLongOrNull() ?: body?.contentLength() ?: -1L
            val contentRange = resp.header("Content-Range")
            val acceptRanges = resp.header("Accept-Ranges") ?: "bytes"

            val usedKeepAlive = LoopbackHttpServer.writeResponseHeaders(
                output = output,
                code = statusCode,
                reason = statusReason,
                contentType = contentType,
                contentLength = contentLength,
                keepAlive = keepAlive,
                headOnly = headOnly,
                acceptRanges = acceptRanges,
                contentRange = contentRange,
            )
            if (headOnly || body == null) {
                output.flush()
                return usedKeepAlive
            }

            val buf = LoopbackHttpServer.acquireStreamBuffer()
            val upstreamStream = body.byteStream()
            var totalWritten = 0L
            var completed = false
            try {
                while (true) {
                    val read = upstreamStream.read(buf)
                    if (read < 0) break
                    if (read == 0) continue
                    output.write(buf, 0, read)
                    totalWritten += read
                }
                output.flush()
                completed = true
            } finally {
                if (!completed) {
                    runCatching { activeCall?.cancel() }
                }
            }
            return usedKeepAlive && (contentLength < 0L || totalWritten == contentLength)
        } catch (_: IOException) {
            runCatching { activeCall?.cancel() }
            return false
        } finally {
            runCatching { activeResp?.close() }
        }
    }
}
