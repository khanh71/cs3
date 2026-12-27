package com.lotusstream.sources.khophim

import com.lagradost.cloudstream3.app
import com.lotusstream.NguonCApi
import com.lotusstream.NguonCResolver
import com.lotusstream.hls.HlsAdFilter
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dedicated loopback HTTP proxy (`127.0.0.1`) for KhoPhim / StreamHub HLS playback.
 *
 * Handles all 3 StreamHub PNG-disguised MPEG-TS segment formats verified in `player.js`
 * (`tier=cdn` on `*.ibyteimg.com`, plus `OBF1` and `0x7c`/`0xbc` PNG header formats) with
 * streaming `32 KB` buffer unwrapping:
 * 1. `tsXd` PNG custom chunk (`0x74 0x73 0x58 0x64`):
 *    - Skips preceding PNG chunks (`IHDR`, `iCCP`, `IDAT`, etc.), reads the 1-byte XOR key at
 *      `chunkData[0]`, and streams `chunkLen - 1` bytes XORed in-place as `video/mp2t` (`0x47` sync).
 * 2. `OBF1` PNG header (`bytes[0x46..0x49] == "OBF1"`):
 *    - Reads 1-byte XOR key at `0x4A` and streams payload from offset `0xBC` (188) XORed in-place.
 * 3. Plain 124-byte (`0x7C`) or 188-byte (`0xBC`) PNG header prefix before `0x47` MPEG-TS sync byte.
 * 4. Standard `0x47` `.ts` segments (`tier=clean` / `tier=b2`): left as direct CDN HTTPS URLs
 *    in the rewritten playlist when `proxyDisguisedSegmentsOnly = true`, or streamed untouched.
 *
 * Crash-safety & seeking guarantees:
 * - Installs `silentUncaughtHandler` on all accept/worker threads and immediately `Call.cancel()`s
 *   upstream OkHttp streams when ExoPlayer closes segment sockets during rapid seeking, preventing
 *   Cloudstream Safe Mode triggers.
 */
object KhoPhimStreamProxy {

    private const val PLAYLIST_TTL_MS = 3 * 60 * 60 * 1000L
    private const val MAX_STORED_PLAYLISTS = 48
    private const val STREAM_BUFFER_BYTES = 32 * 1024
    private const val MAX_PRE_TSXD_BUFFER_BYTES = 256 * 1024
    private const val PROXY_MAX_WORKER_THREADS = 20
    private const val PROXY_QUEUE_CAPACITY = 256
    private val PREFERRED_PORTS = intArrayOf(43851, 43852, 43853, 43854)

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )
    private val URI_ATTR_REGEX = Regex("""URI="([^"]+)"""")

    private val silentUncaughtHandler = Thread.UncaughtExceptionHandler { _, _ ->
        // Never allow socket aborts during ExoPlayer seeking to trigger Cloudstream Safe Mode.
    }

    private class StoredPlaylist(
        val content: String,
        val segments: List<String>,
        val referer: String,
        val origin: String,
        val userAgent: String,
        val adFilterEnabled: Boolean,
        val proxyDisguisedSegmentsOnly: Boolean,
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

    @Volatile
    internal var customClientOverride: OkHttpClient? = null

    private val playlists = ConcurrentHashMap<String, StoredPlaylist>()
    private val subPlaylistIds = ConcurrentHashMap<String, String>()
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
                "khophim-stream-proxy-${threadCounter.getAndIncrement()}",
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
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var port: Int = -1

    fun start(): Int = ensureStarted()

    fun stop() {
        synchronized(this) {
            runCatching { serverSocket?.close() }
            serverSocket = null
            port = -1
        }
        playlists.clear()
        subPlaylistIds.clear()
    }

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
                        synchronized(KhoPhimStreamProxy) {
                            if (serverSocket === ss) {
                                runCatching { ss.close() }
                                serverSocket = null
                                port = -1
                            }
                        }
                    }
                },
                "khophim-stream-accept",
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
        cleanupExpired()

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

        val segments = ArrayList<String>(256)
        val out = StringBuilder(filteredM3u8.length + 1024)
        val lines = filteredM3u8.lines()

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                out.append('\n')
                continue
            }
            if (trimmed.startsWith("#")) {
                if (trimmed.contains("URI=\"")) {
                    val rewrittenTag = URI_ATTR_REGEX.replace(trimmed) { m ->
                        val resolvedAttrUrl = resolveRelativeUrl(basePlaylistUrl, m.groupValues[1])
                        if (isNestedPlaylistUrl(resolvedAttrUrl)) {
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

            val resolvedUrl = resolveRelativeUrl(basePlaylistUrl, trimmed)
            if (isNestedPlaylistUrl(resolvedUrl)) {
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
            content = out.toString(),
            segments = segments,
            referer = referer,
            origin = origin,
            userAgent = userAgent,
            adFilterEnabled = adFilterEnabled,
            proxyDisguisedSegmentsOnly = proxyDisguisedSegmentsOnly,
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
        // Store placeholder meta entry keyed by "SUB:$subId" target encoded in segments[0]
        val origin = NguonCResolver.extractOrigin(parentReferer) ?: KhoPhimConfig.DEFAULT_EMBED_ORIGIN
        playlists[subId] = StoredPlaylist(
            content = "",
            segments = listOf(targetUrl),
            referer = parentReferer,
            origin = origin,
            userAgent = userAgent,
            adFilterEnabled = adFilterEnabled,
            proxyDisguisedSegmentsOnly = proxyDisguisedSegmentsOnly,
        )
        subPlaylistIds[key] = subId
        return subId
    }

    private fun handleClient(socket: Socket) {
        socket.soTimeout = 20_000
        socket.tcpNoDelay = true
        val input = BufferedInputStream(socket.getInputStream(), 4096)
        val output = socket.getOutputStream()

        val req = readHttpRequestHead(input) ?: return
        if (req.method != "GET" && req.method != "HEAD") {
            writeSimpleStatus(output, 405, "Method Not Allowed")
            return
        }
        val headOnly = req.method == "HEAD"
        val cleanPath = req.rawTarget.substringBefore('?').trim()

        when {
            cleanPath.startsWith("/pl/") && cleanPath.endsWith(".m3u8") -> {
                val id = cleanPath.removePrefix("/pl/").removeSuffix(".m3u8")
                val pl = playlists[id]
                if (pl == null || pl.content.isEmpty()) {
                    writeSimpleStatus(output, 404, "Playlist Not Found")
                    return
                }
                pl.touch()
                val bytes = pl.content.toByteArray(StandardCharsets.UTF_8)
                writeBytesResponse(output, 200, "OK", "application/vnd.apple.mpegurl; charset=utf-8", bytes, headOnly)
            }
            cleanPath.startsWith("/sub/") && cleanPath.endsWith(".m3u8") -> {
                val subId = cleanPath.removePrefix("/sub/").removeSuffix(".m3u8")
                val meta = playlists[subId]
                if (meta == null) {
                    writeSimpleStatus(output, 404, "Sub-Playlist Not Found")
                    return
                }
                meta.touch()
                if (meta.content.isNotEmpty()) {
                    val bytes = meta.content.toByteArray(StandardCharsets.UTF_8)
                    writeBytesResponse(output, 200, "OK", "application/vnd.apple.mpegurl; charset=utf-8", bytes, headOnly)
                    return
                }
                val targetUrl = meta.segments.firstOrNull()
                if (targetUrl.isNullOrBlank()) {
                    writeSimpleStatus(output, 404, "Missing Target")
                    return
                }
                serveAndMaterializeSubPlaylist(subId, targetUrl, meta, output, headOnly)
            }
            cleanPath.startsWith("/seg/") -> {
                val parts = cleanPath.removePrefix("/seg/").split('/')
                if (parts.size < 2) {
                    writeSimpleStatus(output, 400, "Bad Segment Path")
                    return
                }
                val plId = parts[0]
                val segIdx = parts[1].substringBefore('.').toIntOrNull()
                val pl = playlists[plId]
                if (pl == null || segIdx == null || segIdx !in pl.segments.indices) {
                    writeSimpleStatus(output, 404, "Segment Not Found")
                    return
                }
                pl.touch()
                val segUrl = pl.segments[segIdx]
                val isKeyOrMap = parts[1].endsWith(".bin")
                val rangeHeader = req.headers["range"]
                streamUnwrappedSegment(
                    segUrl = segUrl,
                    playlist = pl,
                    rangeHeader = rangeHeader,
                    isBinaryAsset = isKeyOrMap,
                    headOnly = headOnly,
                    output = output,
                )
            }
            else -> writeSimpleStatus(output, 404, "Not Found")
        }
    }

    private fun serveAndMaterializeSubPlaylist(
        subId: String,
        targetUrl: String,
        meta: StoredPlaylist,
        output: OutputStream,
        headOnly: Boolean,
    ) {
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
                    writeSimpleStatus(output, resp.code, "Upstream Error")
                    return
                }
                val rawBody = resp.body.string().trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                if (!rawBody.startsWith("#EXTM3U", ignoreCase = true)) {
                    writeSimpleStatus(output, 502, "Invalid Sub-Playlist")
                    return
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
                val bytes = materialized.content.toByteArray(StandardCharsets.UTF_8)
                writeBytesResponse(output, 200, "OK", "application/vnd.apple.mpegurl; charset=utf-8", bytes, headOnly)
            }
        } catch (_: Throwable) {
            call.cancel()
        }
    }

    internal fun probeSegmentHeaderBytes(
        segUrl: String,
        headers: Map<String, String>,
        byteCount: Int = 16,
        timeoutSec: Long = 8L,
    ): Pair<Int, ByteArray>? {
        val client = getProxyClient().newBuilder()
            .connectTimeout(timeoutSec, TimeUnit.SECONDS)
            .readTimeout(timeoutSec, TimeUnit.SECONDS)
            .build()
        val reqBuilder = Request.Builder()
            .url(segUrl)
            .get()
            .header("Range", "bytes=0-${(byteCount - 1).coerceAtLeast(3)}")
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        val call = client.newCall(reqBuilder.build())
        return try {
            call.execute().use { resp ->
                val buf = ByteArray(byteCount)
                val n = readUpTo(resp.body.byteStream(), buf, 0, byteCount)
                val slice = if (n == byteCount) buf else if (n > 0) buf.copyOf(n) else ByteArray(0)
                // Abort remainder immediately if server ignored Range and started sending 200 full body
                call.cancel()
                resp.code to slice
            }
        } catch (_: Throwable) {
            call.cancel()
            null
        }
    }

    private fun isCorruptedImageOrHtmlMagic(magic: ByteArray, len: Int): Boolean {
        if (len < 3) return true
        val b0 = magic[0].toInt() and 0xFF
        val b1 = magic[1].toInt() and 0xFF
        val b2 = magic[2].toInt() and 0xFF
        val b3 = if (len >= 4) magic[3].toInt() and 0xFF else 0
        // JPEG (FF D8 FF) — e.g. ibyteimg.com re-encoded PNG stripping tsXd chunk
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return true
        // GIF ("GIF8" — note 'G' is 0x47, so must check I, F, 8!)
        if (len >= 4 && b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return true
        // RIFF / WebP ("RIFF")
        if (len >= 4 && b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46) return true
        // HTML error body ("<!DO", "<htm", "<HTM")
        if (b0 == '<'.code && (b1 == '!'.code || b1 == 'h'.code || b1 == 'H'.code)) return true
        return false
    }

    private fun streamUnwrappedSegment(
        segUrl: String,
        playlist: StoredPlaylist,
        rangeHeader: String?,
        isBinaryAsset: Boolean,
        headOnly: Boolean,
        output: OutputStream,
    ) {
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

        val parsedRange = parseByteRange(rangeHeader)
        val call: Call = getProxyClient().newCall(reqBuilder.build())
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    writeSimpleStatus(output, resp.code, "Segment Upstream Error")
                    return
                }
                val body = resp.body
                val contentType = if (isBinaryAsset) "application/octet-stream" else "video/mp2t"

                if (isBinaryAsset) {
                    val rawBytes = body.bytes()
                    writeRangeOrFullBytes(output, rawBytes, 0, rawBytes.size, contentType, parsedRange, headOnly)
                    return
                }

                val upstreamIn = BufferedInputStream(body.byteStream(), STREAM_BUFFER_BYTES)
                val magic = ByteArray(8)
                val magicRead = readUpTo(upstreamIn, magic, 0, 8)
                if (magicRead < 8 || !matchesPngSignature(magic)) {
                    if (isCorruptedImageOrHtmlMagic(magic, magicRead)) {
                        writeSimpleStatus(output, 502, "Corrupted Non-Video Segment")
                        return
                    }
                    // Clean direct MPEG-TS / fMP4 segment: stream directly without PNG unwrapping!
                    val upstreamLen = body.contentLength().takeIf { it >= magicRead }
                    writeStreamingHeader(output, 200, "OK", contentType, upstreamLen)
                    if (!headOnly && magicRead > 0) {
                        output.write(magic, 0, magicRead)
                        val buf = ByteArray(STREAM_BUFFER_BYTES)
                        while (true) {
                            val n = upstreamIn.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                        }
                        output.flush()
                    }
                    return
                }

                // PNG-disguised segment (`89 50 4E 47 0D 0A 1A 0A`):
                // Walk PNG chunks; keep pre-tsXd bytes (up to 256 KB) in case it is legacy 188-byte OBF1 / 0x7c / 0xbc.
                val preBuffer = ByteArrayOutputStream(2048).apply { write(magic, 0, 8) }
                val chunkHeader = ByteArray(8)

                while (true) {
                    val hdrRead = readUpTo(upstreamIn, chunkHeader, 0, 8)
                    if (hdrRead < 8) break
                    if (preBuffer.size() <= MAX_PRE_TSXD_BUFFER_BYTES) {
                        preBuffer.write(chunkHeader, 0, 8)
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
                            writeSimpleStatus(output, 502, "Empty tsXd Chunk")
                            return
                        }
                        val xorKey = upstreamIn.read()
                        if (xorKey < 0) {
                            writeSimpleStatus(output, 502, "Truncated tsXd Key")
                            return
                        }
                        val payloadTotal = (chunkLen - 1).toLong()
                        streamXorPayload(
                            upstreamIn = upstreamIn,
                            payloadTotal = payloadTotal,
                            xorKey = xorKey and 0xFF,
                            contentType = contentType,
                            range = parsedRange,
                            headOnly = headOnly,
                            output = output,
                        )
                        return
                    }

                    // Check for "IEND" (0x49, 0x45, 0x4E, 0x44)
                    if (c0 == 0x49 && c1 == 0x45 && c2 == 0x4E && c3 == 0x44) {
                        // Drain remaining bytes (e.g. appended TS after IEND or OBF1 inside preBuffer)
                        val buf = ByteArray(STREAM_BUFFER_BYTES)
                        while (true) {
                            val n = upstreamIn.read(buf)
                            if (n <= 0) break
                            preBuffer.write(buf, 0, n)
                        }
                        break
                    }

                    // Skip chunk data + 4-byte CRC (saving to preBuffer only while small)
                    val toSkip = chunkLen.toLong() + 4L
                    skipOrBuffer(upstreamIn, toSkip, preBuffer)
                }

                // Fallback for non-tsXd PNG wrappers: OBF1 at 0x46..0x49 or raw TS starting at 0x7C / 0xBC / 188-stride
                val fullPngBytes = preBuffer.toByteArray()
                val unwrapped = unwrapLegacyPngPayload(fullPngBytes)
                if (unwrapped != null) {
                    writeRangeOrFullBytes(
                        output = output,
                        data = unwrapped.bytes,
                        offset = unwrapped.offset,
                        length = unwrapped.length,
                        contentType = contentType,
                        range = parsedRange,
                        headOnly = headOnly,
                    )
                } else {
                    writeSimpleStatus(output, 502, "Unrecognized PNG Segment Format")
                }
            }
        } catch (_: Throwable) {
            call.cancel()
        }
    }

    private fun streamXorPayload(
        upstreamIn: InputStream,
        payloadTotal: Long,
        xorKey: Int,
        contentType: String,
        range: ByteRangeSpec?,
        headOnly: Boolean,
        output: OutputStream,
    ) {
        if (range != null) {
            if (range.start >= payloadTotal) {
                writeSimpleStatus(output, 416, "Range Not Satisfiable")
                return
            }
            val endInclusive = (range.endInclusive ?: (payloadTotal - 1L)).coerceAtMost(payloadTotal - 1L)
            if (endInclusive < range.start) {
                writeSimpleStatus(output, 416, "Range Not Satisfiable")
                return
            }
            val sliceLen = endInclusive - range.start + 1L
            val hdr = buildString(192) {
                append("HTTP/1.1 206 Partial Content\r\n")
                append("Content-Type: ").append(contentType).append("\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Content-Range: bytes ").append(range.start).append('-').append(endInclusive).append('/').append(payloadTotal).append("\r\n")
                append("Content-Length: ").append(sliceLen).append("\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
            if (!headOnly) {
                skipFully(upstreamIn, range.start)
                pipeXorExact(upstreamIn, output, sliceLen, xorKey)
            }
            output.flush()
            return
        }

        writeStreamingHeader(output, 200, "OK", contentType, payloadTotal)
        if (!headOnly) {
            pipeXorExact(upstreamIn, output, payloadTotal, xorKey)
        }
        output.flush()
    }

    private fun pipeXorExact(
        upstreamIn: InputStream,
        output: OutputStream,
        byteCount: Long,
        xorKey: Int,
    ) {
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        var remaining = byteCount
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
        }
    }

    internal class ByteSlice(
        val bytes: ByteArray,
        val offset: Int,
        val length: Int,
    )

    /**
     * Pure in-memory unwrapper supporting all 3 StreamHub PNG formats (`tsXd`, `OBF1`, `0x7c`/`0xbc`/188-stride).
     * Used both as a fallback for small non-streaming segments and for deterministic unit tests.
     */
    internal fun unwrapPngSegmentBytes(raw: ByteArray): ByteSlice? {
        if (raw.size >= 8 && !matchesPngSignature(raw)) {
            return ByteSlice(raw, 0, raw.size)
        }
        if (raw.size < 16) return null

        // 1. Check PNG chunks for "tsXd"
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
                val out = ByteArray(payloadLen)
                System.arraycopy(raw, off + 9, out, 0, payloadLen)
                if (xorKey != 0) {
                    for (i in 0 until payloadLen) {
                        out[i] = (out[i].toInt() xor xorKey).toByte()
                    }
                }
                return ByteSlice(out, 0, payloadLen)
            }
            if (c0 == 0x49 && c1 == 0x45 && c2 == 0x4E && c3 == 0x44) break
            off += 12 + chunkLen
        }

        // 2. Fallback to legacy OBF1 / 0x7c / 0xbc / 188-stride
        return unwrapLegacyPngPayload(raw)
    }

    private fun unwrapLegacyPngPayload(raw: ByteArray): ByteSlice? {
        if (raw.size <= 0xBC) return null

        // OBF1 header at 0x46..0x49 ('O', 'B', 'F', '1'), XOR key at 0x4A, TS starts at 0xBC (188)
        if ((raw[0x46].toInt() and 0xFF) == 0x4F &&
            (raw[0x47].toInt() and 0xFF) == 0x42 &&
            (raw[0x48].toInt() and 0xFF) == 0x46 &&
            (raw[0x49].toInt() and 0xFF) == 0x31
        ) {
            val xorKey = raw[0x4A].toInt() and 0xFF
            val len = raw.size - 0xBC
            val out = ByteArray(len)
            System.arraycopy(raw, 0xBC, out, 0, len)
            if (xorKey != 0) {
                for (i in 0 until len) {
                    out[i] = (out[i].toInt() xor xorKey).toByte()
                }
            }
            return ByteSlice(out, 0, len)
        }

        // Fixed offset 0x7C (124) or 0xBC (188)
        if (raw[0x7C] == 0x47.toByte() && (0x7C + 188 >= raw.size || raw[0x7C + 188] == 0x47.toByte())) {
            return ByteSlice(raw, 0x7C, raw.size - 0x7C)
        }
        if (raw[0xBC] == 0x47.toByte() && (0xBC + 188 >= raw.size || raw[0xBC + 188] == 0x47.toByte())) {
            return ByteSlice(raw, 0xBC, raw.size - 0xBC)
        }

        // Generic 188-byte MPEG-TS sync scan after PNG IEND
        val scanLimit = minOf(raw.size - 376, 32 * 1024)
        for (i in 8..scanLimit) {
            if (raw[i] == 0x47.toByte() && raw[i + 188] == 0x47.toByte() && raw[i + 376] == 0x47.toByte()) {
                return ByteSlice(raw, i, raw.size - i)
            }
        }
        return null
    }

    private fun isNestedPlaylistUrl(url: String): Boolean {
        val clean = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return clean.endsWith(".m3u8") || clean.endsWith(".m3u")
    }

    private fun isLikelyDisguisedSegmentUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        val cleanPath = lower.substringBefore('?').substringBefore('#')
        if (cleanPath.endsWith(".ts") || cleanPath.endsWith(".m4s") || cleanPath.endsWith(".mp4")) {
            return false
        }
        return true
    }

    private fun resolveRelativeUrl(baseUrl: String, ref: String): String {
        val trimmed = ref.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return trimmed
        }
        if (trimmed.startsWith("//")) {
            val scheme = baseUrl.substringBefore("://", "https")
            return "$scheme:$trimmed"
        }
        baseUrl.toHttpUrlOrNull()?.resolve(trimmed)?.toString()?.let { return it }
        return runCatching { URI(baseUrl).resolve(trimmed).toString() }.getOrDefault(trimmed)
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
        val buf = ByteArray(8192)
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

    private fun skipOrBuffer(input: InputStream, count: Long, buffer: ByteArrayOutputStream) {
        val buf = ByteArray(8192)
        var rem = count
        while (rem > 0L) {
            val want = minOf(rem, buf.size.toLong()).toInt()
            val n = input.read(buf, 0, want)
            if (n <= 0) break
            if (buffer.size() + n <= MAX_PRE_TSXD_BUFFER_BYTES) {
                buffer.write(buf, 0, n)
            }
            rem -= n.toLong()
        }
    }

    private fun parseByteRange(rangeHeader: String?): ByteRangeSpec? {
        val raw = rangeHeader?.trim()?.takeIf { it.startsWith("bytes=", ignoreCase = true) } ?: return null
        val spec = raw.substring(6).substringBefore(',').trim()
        val dashIdx = spec.indexOf('-')
        if (dashIdx <= 0) return null
        val start = spec.substring(0, dashIdx).trim().toLongOrNull()?.takeIf { it >= 0L } ?: return null
        val endStr = spec.substring(dashIdx + 1).trim()
        val end = if (endStr.isEmpty()) null else endStr.toLongOrNull()
        return ByteRangeSpec(start = start, endInclusive = end)
    }

    private fun readHttpRequestHead(input: InputStream): HttpRequestHead? {
        val lineBuf = ByteArrayOutputStream(256)
        fun readLine(): String? {
            lineBuf.reset()
            while (true) {
                val b = input.read()
                if (b < 0) return if (lineBuf.size() == 0) null else lineBuf.toString("ISO-8859-1")
                if (b == '\n'.code) break
                if (b != '\r'.code) {
                    if (lineBuf.size() < 8192) lineBuf.write(b)
                }
            }
            return lineBuf.toString("ISO-8859-1")
        }

        val requestLine = readLine()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase(Locale.ROOT)
        val target = parts[1]

        val headers = HashMap<String, String>(8)
        while (true) {
            val hLine = readLine() ?: break
            if (hLine.isEmpty()) break
            val colon = hLine.indexOf(':')
            if (colon > 0) {
                headers[hLine.substring(0, colon).trim().lowercase(Locale.ROOT)] = hLine.substring(colon + 1).trim()
            }
        }
        return HttpRequestHead(method = method, rawTarget = target, headers = headers)
    }

    private fun writeStreamingHeader(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        contentLength: Long?,
    ) {
        val hdr = buildString(192) {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (contentLength != null && contentLength >= 0L) {
                append("Content-Length: ").append(contentLength).append("\r\n")
            }
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
    }

    private fun writeRangeOrFullBytes(
        output: OutputStream,
        data: ByteArray,
        offset: Int,
        length: Int,
        contentType: String,
        range: ByteRangeSpec?,
        headOnly: Boolean,
    ) {
        if (range != null) {
            if (range.start >= length.toLong()) {
                writeSimpleStatus(output, 416, "Range Not Satisfiable")
                return
            }
            val endInclusive = (range.endInclusive ?: (length.toLong() - 1L)).coerceAtMost(length.toLong() - 1L)
            if (endInclusive < range.start) {
                writeSimpleStatus(output, 416, "Range Not Satisfiable")
                return
            }
            val sliceLen = (endInclusive - range.start + 1L).toInt()
            val hdr = buildString(192) {
                append("HTTP/1.1 206 Partial Content\r\n")
                append("Content-Type: ").append(contentType).append("\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Content-Range: bytes ").append(range.start).append('-').append(endInclusive).append('/').append(length).append("\r\n")
                append("Content-Length: ").append(sliceLen).append("\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
            if (!headOnly) {
                output.write(data, offset + range.start.toInt(), sliceLen)
            }
            output.flush()
            return
        }

        writeStreamingHeader(output, 200, "OK", contentType, length.toLong())
        if (!headOnly && length > 0) {
            output.write(data, offset, length)
        }
        output.flush()
    }

    private fun writeBytesResponse(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        bytes: ByteArray,
        headOnly: Boolean,
    ) {
        writeStreamingHeader(output, code, reason, contentType, bytes.size.toLong())
        if (!headOnly && bytes.isNotEmpty()) {
            output.write(bytes)
        }
        output.flush()
    }

    private fun writeSimpleStatus(output: OutputStream, code: Int, reason: String) {
        val body = "$code $reason".toByteArray(StandardCharsets.UTF_8)
        writeBytesResponse(output, code, reason, "text/plain; charset=utf-8", body, headOnly = false)
    }

    private fun cleanupExpired() {
        if (playlists.size <= MAX_STORED_PLAYLISTS) return
        val now = System.currentTimeMillis()
        for ((k, v) in playlists.entries) {
            if (now - v.lastAccessedAtMs > PLAYLIST_TTL_MS) {
                playlists.remove(k)
            }
        }
        if (playlists.size > MAX_STORED_PLAYLISTS) {
            val oldest = playlists.entries.minByOrNull { it.value.lastAccessedAtMs }?.key
            if (oldest != null) playlists.remove(oldest)
        }
    }
}
