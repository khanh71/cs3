package com.nguonc

import com.lagradost.cloudstream3.app
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Lightweight loopback HTTP proxy for ExoPlayer / Media3 compatibility.
 *
 * StreamC serves MPEG-TS segments with `.png` extensions and `Content-Type: image/png`.
 * Newer Media3/ExoPlayer versions reject `image/png` with
 * `ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED (3003)`.
 *
 * This proxy rewrites `.m3u8` playlists so segments are served as `.ts` with
 * `Content-Type: video/mp2t` over `127.0.0.1`.
 */
object LocalHlsProxy {

    private data class StoredPlaylist(
        val content: String,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    private val playlists = ConcurrentHashMap<String, StoredPlaylist>()
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "nguonc-hls-proxy").apply { isDaemon = true }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var port: Int = -1

    private fun ensureStarted(): Int {
        if (port > 0 && serverSocket?.isClosed == false) return port
        synchronized(this) {
            if (port > 0 && serverSocket?.isClosed == false) return port
            val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            port = ss.localPort
            Thread({
                while (!ss.isClosed) {
                    try {
                        val client = ss.accept()
                        executor.execute { handleClient(client) }
                    } catch (_: Exception) {
                        if (ss.isClosed) break
                    }
                }
            }, "nguonc-hls-accept").apply {
                isDaemon = true
                start()
            }
            return port
        }
    }

    fun registerPlaylist(
        rawM3u8: String,
        basePlaylistUrl: String,
        referer: String,
        userAgent: String,
    ): String {
        val localPort = ensureStarted()
        cleanupExpired()

        val baseUri = runCatching { URI(basePlaylistUrl) }.getOrNull()
        val encRef = URLEncoder.encode(referer, "UTF-8")
        val encUa = URLEncoder.encode(userAgent, "UTF-8")

        val rewritten = rawM3u8.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() || trimmed.startsWith("#") -> line
                else -> {
                    val absUrl = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
                        trimmed
                    } else {
                        baseUri?.resolve(trimmed)?.toString() ?: trimmed
                    }
                    val encUrl = URLEncoder.encode(absUrl, "UTF-8")
                    "http://127.0.0.1:$localPort/seg.ts?u=$encUrl&r=$encRef&ua=$encUa"
                }
            }
        }

        val id = java.util.UUID.randomUUID().toString().replace("-", "")
        playlists[id] = StoredPlaylist(rewritten)
        return "http://127.0.0.1:$localPort/pl.m3u8?id=$id"
    }

    private fun cleanupExpired() {
        val cutoff = System.currentTimeMillis() - 2 * 60 * 60 * 1000L
        playlists.entries.removeIf { it.value.createdAtMs < cutoff }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = 20_000
            val input = BufferedInputStream(sock.getInputStream())
            val output = BufferedOutputStream(sock.getOutputStream())

            val requestLine = readLine(input) ?: return
            // Drain headers
            while (true) {
                val h = readLine(input) ?: break
                if (h.isEmpty()) break
            }

            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val pathAndQuery = parts[1]
            val path = pathAndQuery.substringBefore('?')
            val query = pathAndQuery.substringAfter('?', "")
            val params = parseQuery(query)

            when (path) {
                "/pl.m3u8" -> {
                    val id = params["id"].orEmpty()
                    val entry = playlists[id]
                    if (entry == null) {
                        writeError(output, 404, "Playlist not found")
                        return
                    }
                    val bytes = entry.content.toByteArray(StandardCharsets.UTF_8)
                    val header = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/vnd.apple.mpegurl\r\n" +
                        "Content-Length: ${bytes.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    output.write(header.toByteArray(StandardCharsets.US_ASCII))
                    output.write(bytes)
                    output.flush()
                }

                "/seg.ts" -> {
                    val targetUrl = params["u"].orEmpty()
                    val referer = params["r"].orEmpty()
                    val ua = params["ua"].orEmpty().ifBlank { NguonCApi.USER_AGENT }
                    if (!targetUrl.startsWith("http")) {
                        writeError(output, 400, "Invalid segment URL")
                        return
                    }

                    val client: OkHttpClient = app.baseClient
                    val reqBuilder = Request.Builder()
                        .url(targetUrl)
                        .header("User-Agent", ua)
                        .get()
                    if (referer.isNotBlank()) {
                        reqBuilder.header("Referer", referer)
                    }

                    client.newCall(reqBuilder.build()).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            writeError(output, resp.code, "Upstream error")
                            return
                        }
                        val body = resp.body ?: run {
                            writeError(output, 502, "Empty body")
                            return
                        }
                        val contentLen = body.contentLength()
                        val headerBuilder = StringBuilder()
                            .append("HTTP/1.1 200 OK\r\n")
                            .append("Content-Type: video/mp2t\r\n")
                        if (contentLen >= 0) {
                            headerBuilder.append("Content-Length: ").append(contentLen).append("\r\n")
                        }
                        headerBuilder.append("Connection: close\r\n\r\n")
                        output.write(headerBuilder.toString().toByteArray(StandardCharsets.US_ASCII))

                        val buf = ByteArray(16 * 1024)
                        val stream = body.byteStream()
                        while (true) {
                            val read = stream.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                        }
                        output.flush()
                    }
                }

                else -> writeError(output, 404, "Not found")
            }
        }
    }

    private fun writeError(output: BufferedOutputStream, code: Int, msg: String) {
        val bytes = msg.toByteArray(StandardCharsets.UTF_8)
        val header = "HTTP/1.1 $code Error\r\n" +
            "Content-Type: text/plain\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(StandardCharsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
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
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }
}
