package com.lotusstream

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared high-throughput HTTP/1.1 loopback server core (`127.0.0.1`) powering
 * [LocalHlsProxy], `VSMOVStreamProxy`, and `KhoPhimStreamProxy`.
 *
 * Key optimizations over per-proxy socket servers:
 * 1. HTTP/1.1 Persistent Connections (`Keep-Alive`):
 *    - Reuses accepted loopback TCP sockets across sequential playlist, variant `.m3u8`, subtitle,
 *      and `.ts` segment requests with a short idle timeout (`4s`), eliminating per-segment socket
 *      handshake / `TIME_WAIT` churn during ExoPlayer playback and scrubbing.
 *    - Automatically downgrades to `Connection: close` whenever response framing is indeterminate
 *      (`Content-Length < 0`), when the client requests `Connection: close` / `HTTP/1.0`, or when
 *      worker pool concurrency approaches capacity (preventing idle Keep-Alive sockets from starving new connections).
 * 2. Zero-Lock Bulk Byte-Array HTTP Header Parser:
 *    - Replaces 250–400 `synchronized` `BufferedInputStream.read()` single-byte calls per request
 *      with direct `rawInput.read(byteArray)` bulk reads into a reusable per-worker `4 KB` buffer.
 * 3. Shared `ThreadLocal` `32 KB` Streaming Buffer Pool:
 *    - Single per-worker `32 KB` byte buffer shared across segment streaming, PNG header stripping,
 *      and XOR unwrapping with zero per-request `ByteArray(32768)` heap allocations.
 */
class LoopbackHttpServer(
    private val threadNamePrefix: String,
    private val maxWorkerThreads: Int = 20,
    private val queueCapacity: Int = 256,
    private val firstReadTimeoutMs: Int = 20_000,
    private val keepAliveIdleTimeoutMs: Int = 4_000,
    private val maxRequestsPerConnection: Int = 64,
    private val handler: (req: HttpRequestHead, output: OutputStream, keepAliveAllowed: Boolean) -> Boolean,
) {

    data class HttpRequestHead(
        val method: String,
        val rawTarget: String,
        val path: String,
        val query: String,
        val httpVersion: String,
        val headers: Map<String, String>,
    ) {
        val isHead: Boolean
            get() = method == "HEAD"

        fun hasRequestBody(): Boolean {
            val cl = headers["content-length"]?.trim()
            if (!cl.isNullOrEmpty() && cl != "0") return true
            val te = headers["transfer-encoding"]?.trim()
            return !te.isNullOrEmpty() && !te.equals("identity", ignoreCase = true)
        }

        fun wantsKeepAlive(): Boolean {
            if (hasRequestBody()) return false
            val conn = headers["connection"]
            return if (httpVersion.equals("HTTP/1.0", ignoreCase = true)) {
                conn != null && conn.contains("keep-alive", ignoreCase = true)
            } else {
                conn == null || !conn.contains("close", ignoreCase = true)
            }
        }
    }

    data class ByteRangeSpec(
        val start: Long,
        val endInclusive: Long?,
    )

    private class ClientTask(
        val server: LoopbackHttpServer,
        val socket: Socket,
    ) : Runnable {
        override fun run() {
            try {
                server.handleConnection(socket)
            } catch (_: Throwable) {
            } finally {
                runCatching { socket.close() }
            }
        }
    }

    /**
     * Unsynchronized bulk-read socket reader that preserves any pipelined bytes in [buf]
     * across HTTP/1.1 Keep-Alive requests on the same TCP connection.
     */
    private class FastConnectionReader(
        private val rawIn: InputStream,
        private val buf: ByteArray,
    ) {
        private var pos = 0
        private var limit = 0

        fun readRequestHead(): HttpRequestHead? {
            val requestLine = readAsciiLine(MAX_LINE_BYTES) ?: return null
            if (requestLine.isEmpty()) return null

            val sp1 = requestLine.indexOf(' ')
            if (sp1 <= 0) return null
            var tStart = sp1 + 1
            while (tStart < requestLine.length && requestLine[tStart] == ' ') tStart++
            if (tStart >= requestLine.length) return null
            val sp2 = requestLine.indexOf(' ', tStart)
            val method = uppercaseAscii(requestLine, 0, sp1)
            val rawTarget: String
            val version: String
            if (sp2 > tStart) {
                rawTarget = requestLine.substring(tStart, sp2)
                version = requestLine.substring(sp2 + 1).trim().ifEmpty { "HTTP/1.1" }
            } else {
                rawTarget = requestLine.substring(tStart)
                version = "HTTP/1.1"
            }
            if (method.isEmpty() || rawTarget.isEmpty()) return null

            val qIdx = rawTarget.indexOf('?')
            val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
            val query = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""

            val headers = HashMap<String, String>(8)
            var headerCount = 0
            while (headerCount < MAX_HEADER_LINES) {
                val line = readAsciiLine(MAX_LINE_BYTES) ?: break
                if (line.isEmpty()) break
                headerCount++
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = lowercaseTrimmedAscii(line, 0, colon)
                    val value = trimAscii(line, colon + 1, line.length)
                    if (key.isNotEmpty()) {
                        headers[key] = value
                    }
                }
            }

            return HttpRequestHead(
                method = method,
                rawTarget = rawTarget,
                path = path,
                query = query,
                httpVersion = version,
                headers = headers,
            )
        }

        private fun readAsciiLine(maxLen: Int): String? {
            // Fast path: full line already buffered inside `buf[pos..limit)`
            var scan = pos
            while (scan < limit) {
                if (buf[scan] == LF_BYTE) {
                    val lineEnd = if (scan > pos && buf[scan - 1] == CR_BYTE) scan - 1 else scan
                    val len = (lineEnd - pos).coerceAtMost(maxLen)
                    val str = asciiStringFromBytes(buf, pos, len)
                    pos = scan + 1
                    return str
                }
                scan++
            }

            // Slow path: line spans across buffer refill or starts with an empty buffer
            var sb: StringBuilder? = null
            var sawAny = false
            while (true) {
                if (pos < limit) {
                    sawAny = true
                    var idx = pos
                    while (idx < limit) {
                        if (buf[idx] == LF_BYTE) {
                            val lineStart = pos
                            val segEnd = if (idx > lineStart && buf[idx - 1] == CR_BYTE) idx - 1 else idx
                            val segLen = segEnd - lineStart
                            pos = idx + 1
                            if (sb == null) {
                                return asciiStringFromBytes(buf, lineStart, segLen.coerceAtMost(maxLen))
                            }
                            appendAsciiBytesBounded(sb, buf, lineStart, segLen, maxLen)
                            if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                                sb.setLength(sb.length - 1)
                            }
                            return sb.toString()
                        }
                        idx++
                    }
                    // No LF yet in current buffer chunk -> move bytes into StringBuilder
                    val chunkLen = limit - pos
                    if (chunkLen > 0) {
                        val builder = sb ?: StringBuilder(minOf(maxLen, chunkLen + 64)).also { sb = it }
                        appendAsciiBytesBounded(builder, buf, pos, chunkLen, maxLen)
                    }
                    pos = 0
                    limit = 0
                }

                val read = rawIn.read(buf, 0, buf.size)
                if (read < 0) {
                    if (!sawAny) return null
                    val out = sb ?: return ""
                    if (out.isNotEmpty() && out[out.length - 1] == '\r') {
                        out.setLength(out.length - 1)
                    }
                    return out.toString()
                }
                if (read == 0) continue
                pos = 0
                limit = read
            }
        }
    }

    private val threadCounter = AtomicInteger(1)

    @Volatile
    private var executor: ThreadPoolExecutor? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var port: Int = -1

    fun isRunning(): Boolean {
        val active = serverSocket
        return port > 0 && active != null && !active.isClosed && active.isBound
    }

    fun currentPort(): Int = port

    fun ensureStarted(preferredPorts: IntArray, primaryPreferredPort: Int = -1): Int {
        val active = serverSocket
        if (port > 0 && active != null && !active.isClosed && active.isBound) return port
        synchronized(this) {
            val current = serverSocket
            if (port > 0 && current != null && !current.isClosed && current.isBound) return port

            val workerPool = getOrCreateExecutor()
            val loopback = InetAddress.getByName("127.0.0.1")
            val ss = bindLoopbackSocket(loopback, preferredPorts, primaryPreferredPort)
            serverSocket = ss
            port = ss.localPort
            val sysLoader = runCatching { ClassLoader.getSystemClassLoader() }.getOrNull()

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
                                workerPool.execute(ClientTask(this, client))
                            } catch (_: Throwable) {
                                runCatching { client.close() }
                            }
                        }
                    } catch (_: Throwable) {
                    } finally {
                        synchronized(this@LoopbackHttpServer) {
                            if (serverSocket === ss) {
                                runCatching { ss.close() }
                                serverSocket = null
                                port = -1
                            }
                        }
                    }
                },
                "$threadNamePrefix-accept",
            ).apply {
                isDaemon = true
                uncaughtExceptionHandler = SILENT_UNCAUGHT_HANDLER
                if (sysLoader != null) {
                    runCatching { contextClassLoader = sysLoader }
                }
                start()
            }
            return port
        }
    }

    fun stop() {
        val oldExecutor: ThreadPoolExecutor?
        synchronized(this) {
            runCatching { serverSocket?.close() }
            serverSocket = null
            port = -1
            oldExecutor = executor
            executor = null
        }
        runCatching { oldExecutor?.shutdownNow() }
    }

    private fun getOrCreateExecutor(): ThreadPoolExecutor {
        val existing = executor
        if (existing != null && !existing.isShutdown) return existing
        synchronized(this) {
            val recheck = executor
            if (recheck != null && !recheck.isShutdown) return recheck
            val sysLoader = runCatching { ClassLoader.getSystemClassLoader() }.getOrNull()
            return ThreadPoolExecutor(
                maxWorkerThreads,
                maxWorkerThreads,
                30L,
                TimeUnit.SECONDS,
                LinkedBlockingQueue(queueCapacity),
                { r ->
                    Thread(
                        {
                            try {
                                r.run()
                            } catch (_: Throwable) {
                            }
                        },
                        "$threadNamePrefix-worker-${threadCounter.getAndIncrement()}",
                    ).apply {
                        isDaemon = true
                        uncaughtExceptionHandler = SILENT_UNCAUGHT_HANDLER
                        if (sysLoader != null) {
                            runCatching { contextClassLoader = sysLoader }
                        }
                    }
                },
                { r, _ ->
                    if (r is ClientTask) {
                        runCatching { r.socket.close() }
                    }
                },
            ).apply {
                allowCoreThreadTimeOut(true)
            }.also { executor = it }
        }
    }

    private fun bindLoopbackSocket(
        loopback: InetAddress,
        preferredPorts: IntArray,
        primaryPreferredPort: Int,
    ): ServerSocket {
        if (primaryPreferredPort in 1024..65535) {
            try {
                return ServerSocket(primaryPreferredPort, 128, loopback)
            } catch (_: IOException) {
            }
        }
        for (candidate in preferredPorts) {
            if (candidate == primaryPreferredPort) continue
            try {
                return ServerSocket(candidate, 128, loopback)
            } catch (_: IOException) {
            }
        }
        return ServerSocket(0, 128, loopback)
    }

    private fun canOfferKeepAlive(requestsServedOnConn: Int): Boolean {
        if (!isRunning()) return false
        if (requestsServedOnConn >= maxRequestsPerConnection) return false
        val pool = executor ?: return false
        // Leave headroom so idle Keep-Alive sockets never block new concurrent segment connections
        return pool.activeCount < (maxWorkerThreads - 2).coerceAtLeast(2)
    }

    private fun handleConnection(socket: Socket) {
        runCatching { socket.tcpNoDelay = true }
        socket.soTimeout = firstReadTimeoutMs
        val rawIn = socket.getInputStream()
        val rawOut = socket.getOutputStream()
        val reader = FastConnectionReader(rawIn, acquireHeaderBuffer())

        var served = 0
        while (isRunning() && !socket.isClosed) {
            if (served > 0) {
                socket.soTimeout = keepAliveIdleTimeoutMs
            }
            val req = try {
                reader.readRequestHead()
            } catch (_: SocketTimeoutException) {
                break
            } catch (_: IOException) {
                break
            } ?: break

            if (served > 0) {
                socket.soTimeout = firstReadTimeoutMs
            }
            served++

            val keepAliveAllowed = req.wantsKeepAlive() && canOfferKeepAlive(served)
            if (req.method != "GET" && req.method != "HEAD") {
                writeSimpleStatus(rawOut, 405, "Method Not Allowed", headOnly = false, keepAlive = false)
                break
            }

            val keepOpen = try {
                handler(req, rawOut, keepAliveAllowed)
            } catch (_: Throwable) {
                false
            }
            if (!keepOpen || !keepAliveAllowed) {
                break
            }
        }
    }

    companion object {
        const val STREAM_BUFFER_BYTES = 32 * 1024
        private const val HEADER_READ_BUFFER_BYTES = 4096
        private const val MAX_LINE_BYTES = 8192
        private const val MAX_HEADER_LINES = 64
        private const val CR_BYTE: Byte = 13
        private const val LF_BYTE: Byte = 10
        private const val KEEP_ALIVE_HEADER_LINE = "Connection: keep-alive\r\nKeep-Alive: timeout=4, max=64\r\n\r\n"
        private const val CLOSE_HEADER_LINE = "Connection: close\r\n\r\n"

        val SILENT_UNCAUGHT_HANDLER = Thread.UncaughtExceptionHandler { _, _ ->
            // Never allow socket aborts during ExoPlayer seeking to trigger Cloudstream Safe Mode.
        }

        private val streamBufferLocal = object : ThreadLocal<ByteArray>() {
            override fun initialValue(): ByteArray = ByteArray(STREAM_BUFFER_BYTES)
        }

        private val headerBufferLocal = object : ThreadLocal<ByteArray>() {
            override fun initialValue(): ByteArray = ByteArray(HEADER_READ_BUFFER_BYTES)
        }

        fun acquireStreamBuffer(): ByteArray =
            streamBufferLocal.get() ?: ByteArray(STREAM_BUFFER_BYTES).also { streamBufferLocal.set(it) }

        private fun acquireHeaderBuffer(): ByteArray =
            headerBufferLocal.get() ?: ByteArray(HEADER_READ_BUFFER_BYTES).also { headerBufferLocal.set(it) }

        private fun asciiStringFromBytes(buf: ByteArray, offset: Int, length: Int): String {
            if (length <= 0) return ""
            return String(buf, offset, length, StandardCharsets.ISO_8859_1)
        }

        private fun appendAsciiBytesBounded(
            sb: StringBuilder,
            buf: ByteArray,
            offset: Int,
            length: Int,
            maxLen: Int,
        ) {
            val room = maxLen - sb.length
            if (room <= 0) return
            val count = minOf(length, room)
            for (i in 0 until count) {
                sb.append((buf[offset + i].toInt() and 0xFF).toChar())
            }
        }

        private fun uppercaseAscii(s: String, start: Int, end: Int): String {
            var hasLower = false
            for (i in start until end) {
                if (s[i] in 'a'..'z') {
                    hasLower = true
                    break
                }
            }
            if (!hasLower) return s.substring(start, end)
            val chars = CharArray(end - start)
            for (i in start until end) {
                val c = s[i]
                chars[i - start] = if (c in 'a'..'z') (c.code - 32).toChar() else c
            }
            return String(chars)
        }

        private fun lowercaseTrimmedAscii(s: String, start: Int, end: Int): String {
            var a = start
            var b = end
            while (a < b && s[a] <= ' ') a++
            while (b > a && s[b - 1] <= ' ') b--
            if (a >= b) return ""
            val chars = CharArray(b - a)
            for (i in a until b) {
                val c = s[i]
                chars[i - a] = if (c in 'A'..'Z') (c.code + 32).toChar() else c
            }
            return String(chars)
        }

        private fun trimAscii(s: String, start: Int, end: Int): String {
            var a = start
            var b = end
            while (a < b && s[a] <= ' ') a++
            while (b > a && s[b - 1] <= ' ') b--
            return if (a >= b) "" else s.substring(a, b)
        }

        fun parseByteRange(rangeHeader: String?): ByteRangeSpec? {
            val raw = rangeHeader?.trim()?.takeIf { it.startsWith("bytes=", ignoreCase = true) } ?: return null
            val spec = raw.substring(6).substringBefore(',').trim()
            val dashIdx = spec.indexOf('-')
            if (dashIdx <= 0) return null
            val start = spec.substring(0, dashIdx).trim().toLongOrNull()?.takeIf { it >= 0L } ?: return null
            val endPart = spec.substring(dashIdx + 1).trim()
            val end = if (endPart.isEmpty()) {
                null
            } else {
                endPart.toLongOrNull()?.takeIf { it >= start } ?: return null
            }
            return ByteRangeSpec(start = start, endInclusive = end)
        }

        fun parseQuery(query: String): Map<String, String> {
            if (query.isEmpty()) return emptyMap()
            val map = HashMap<String, String>(4)
            var start = 0
            val len = query.length
            while (start < len) {
                val amp = query.indexOf('&', start).let { if (it < 0) len else it }
                if (amp > start) {
                    val eq = query.indexOf('=', start)
                    if (eq in (start + 1) until amp) {
                        val rawK = query.substring(start, eq)
                        val rawV = query.substring(eq + 1, amp)
                        val k = decodeComponentFast(rawK)
                        val v = decodeComponentFast(rawV)
                        map[k] = v
                    }
                }
                start = amp + 1
            }
            return map
        }

        private fun decodeComponentFast(raw: String): String {
            if (!raw.contains('%') && !raw.contains('+')) return raw
            return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        }

        /**
         * Writes HTTP response headers. Returns `true` ONLY when `Connection: keep-alive` was emitted
         * (which requires [keepAlive] == `true` AND exact framing via `headOnly` or `contentLength >= 0L`).
         */
        fun writeResponseHeaders(
            output: OutputStream,
            code: Int,
            reason: String,
            contentType: String,
            contentLength: Long,
            keepAlive: Boolean,
            headOnly: Boolean = false,
            acceptRanges: String? = "bytes",
            contentRange: String? = null,
            noStoreCache: Boolean = false,
        ): Boolean {
            val useKeepAlive = keepAlive && (headOnly || contentLength >= 0L)
            val sb = StringBuilder(256)
                .append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
                .append("Content-Type: ").append(contentType).append("\r\n")
            if (!acceptRanges.isNullOrEmpty()) {
                sb.append("Accept-Ranges: ").append(acceptRanges).append("\r\n")
            }
            if (!contentRange.isNullOrBlank()) {
                sb.append("Content-Range: ").append(contentRange).append("\r\n")
            }
            if (contentLength >= 0L) {
                sb.append("Content-Length: ").append(contentLength).append("\r\n")
            }
            if (noStoreCache) {
                sb.append("Cache-Control: no-store\r\n")
            }
            sb.append(if (useKeepAlive) KEEP_ALIVE_HEADER_LINE else CLOSE_HEADER_LINE)
            output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
            return useKeepAlive
        }

        fun writeBytesResponse(
            output: OutputStream,
            code: Int,
            reason: String,
            contentType: String,
            body: ByteArray,
            headOnly: Boolean,
            keepAlive: Boolean,
            noStoreCache: Boolean = false,
        ): Boolean {
            val usedKeepAlive = writeResponseHeaders(
                output = output,
                code = code,
                reason = reason,
                contentType = contentType,
                contentLength = body.size.toLong(),
                keepAlive = keepAlive,
                headOnly = headOnly,
                acceptRanges = "bytes",
                contentRange = null,
                noStoreCache = noStoreCache,
            )
            if (!headOnly && body.isNotEmpty()) {
                output.write(body)
            }
            output.flush()
            return usedKeepAlive
        }

        fun writeSimpleStatus(
            output: OutputStream,
            code: Int,
            reason: String,
            headOnly: Boolean = false,
            keepAlive: Boolean = false,
            message: String? = null,
        ): Boolean {
            val text = message ?: "$code $reason"
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            return writeBytesResponse(
                output = output,
                code = code,
                reason = reason,
                contentType = "text/plain; charset=utf-8",
                body = bytes,
                headOnly = headOnly,
                keepAlive = keepAlive,
            )
        }
    }
}
