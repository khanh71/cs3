package com.nguonc

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Resolves playable video streams from Nguồn C episode sources (primarily StreamC `*.streamc.xyz`).
 *
 * Resolution pipeline:
 * 1. Direct HLS (.m3u8) or MP4 URL if provided by API (`m3u8` field or direct URL).
 * 2. StreamC (`*.streamc.xyz/embed.php?hash=...`) Native HLS Bootstrap API:
 *    - Sends HTTP/2 POST `{"action":"bootstrap", ...}` (without `aesgcm-v2` playlist lock) so StreamC
 *      issues a signed 1-hour standard `#EXTM3U` VOD URL (`playlistFormat = "hls"`).
 *    - Transparently decrypts `aesgcm-v1` sealed bootstrap envelopes (`SHA-256("stream-bootstrap-v1\n" + apiUrl)`)
 *      if the server wraps the JSON response.
 *    - Also extracts any subtitle tracks if included in the bootstrap response.
 * 3. StreamC Legacy HTML Fallback:
 *    - Parses `<script id="stream-bootstrap">` in case the bootstrap API endpoint differs from the embed URL.
 *    - Parses legacy `data-obf` Base64 JSON (`sUb`, `hD`), supporting `#ENC-AESGCM` playlist decryption
 *      via `HMAC-SHA256("stream-derive-v1", videoHash)` + `AES/GCM/NoPadding` into a local `.m3u8` file
 *      with absolute segment URLs.
 *    - Parses Dean Edwards packed JS (`JsUnpacker`) or inline `.m3u8` URLs.
 * 4. Built-in Cloudstream `loadExtractor()` for any third-party embed hosts (Okru, Dood, Filemoon, etc.).
 *
 * Guarantees:
 * - NEVER emits an HTML `embed.php` URL as a fake `ExtractorLink`.
 * - NEVER caches resolved stream URLs across playback sessions (tokens expire in 3600s).
 * - Bounded timeouts and zero infinite retries.
 */
class NguonCResolver(
    private val siteUrl: String = NguonCApi.DEFAULT_SITE_URL,
    private val tempDirProvider: () -> File = { File(System.getProperty("java.io.tmpdir") ?: ".") },
    private val customHttpTransport: HttpTransport? = null,
) {
    interface HttpTransport {
        suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): TransportResponse
        suspend fun postJson(url: String, jsonBody: String, headers: Map<String, String>, timeoutSec: Long): TransportResponse
    }

    data class TransportResponse(
        val code: Int,
        val body: String,
    )

    data class ResolvedStream(
        val url: String,
        val type: ExtractorLinkType,
        val referer: String,
        val headers: Map<String, String>,
        val subtitles: List<Pair<String, String>> = emptyList(),
    )

    suspend fun resolveSourceAndEmit(
        providerName: String,
        movieSlug: String,
        qualityHint: String?,
        source: NguonCServerSource,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val qualityValue = NguonCParser.parseQualityPixelValue(qualityHint)
        val linkLabel = "$providerName - ${NguonCParser.normalizeServerDisplayName(source.serverName)}"
        var emitted = false

        // 1. Direct m3u8 stream if present in API response
        val directM3u8 = source.m3u8?.trim().orEmpty()
        if (isHttpUrl(directM3u8) && !isEmbedHtmlUrl(directM3u8)) {
            val origin = extractOrigin(directM3u8) ?: siteUrl
            callback.invoke(
                newExtractorLink(
                    source = linkLabel,
                    name = linkLabel,
                    url = directM3u8,
                    type = inferDirectType(directM3u8),
                ) {
                    this.referer = "$origin/"
                    this.quality = qualityValue
                    this.headers = mapOf(
                        "User-Agent" to NguonCApi.USER_AGENT,
                        "Origin" to origin,
                    )
                }
            )
            emitted = true
        }

        // 2. Embed URL resolution
        val embedUrl = source.embed?.trim().orEmpty()
        if (!isHttpUrl(embedUrl)) {
            return emitted
        }

        // Case A: Embed field itself is already a direct .m3u8 / .mp4 file
        if (isDirectMediaFileUrl(embedUrl)) {
            val origin = extractOrigin(embedUrl) ?: siteUrl
            callback.invoke(
                newExtractorLink(
                    source = linkLabel,
                    name = linkLabel,
                    url = embedUrl,
                    type = inferDirectType(embedUrl),
                ) {
                    this.referer = "$siteUrl/"
                    this.quality = qualityValue
                    this.headers = mapOf("User-Agent" to NguonCApi.USER_AGENT)
                }
            )
            return true
        }

        // Case B: StreamC host (`*.streamc.xyz` or `/embed.php?hash=...`)
        if (isStreamCEmbed(embedUrl)) {
            val resolved = resolveStreamCEmbed(embedUrl, movieSlug)
            if (resolved != null) {
                resolved.subtitles.forEach { (langLabel, subUrl) ->
                    subtitleCallback.invoke(newSubtitleFile(langLabel, subUrl))
                }
                callback.invoke(
                    newExtractorLink(
                        source = linkLabel,
                        name = linkLabel,
                        url = resolved.url,
                        type = resolved.type,
                    ) {
                        this.referer = resolved.referer
                        this.quality = qualityValue
                        this.headers = resolved.headers
                    }
                )
                return true
            }
            return emitted
        }

        // Case C: Non-StreamC third-party embed hosts -> delegate to Cloudstream built-in extractors
        // and fallback to generic HTML m3u8/bootstrap inspection if unknown to Cloudstream.
        val extractedByBuiltIn = runCatching {
            if (customHttpTransport == null) {
                loadExtractor(embedUrl, "$siteUrl/", subtitleCallback, callback)
            } else {
                false
            }
        }.onFailure { if (it is CancellationException) throw it }
            .getOrDefault(false)

        if (extractedByBuiltIn) {
            return true
        }

        val fallbackResolved = resolveStreamCEmbed(embedUrl, movieSlug)
        if (fallbackResolved != null) {
            fallbackResolved.subtitles.forEach { (langLabel, subUrl) ->
                subtitleCallback.invoke(newSubtitleFile(langLabel, subUrl))
            }
            callback.invoke(
                newExtractorLink(
                    source = linkLabel,
                    name = linkLabel,
                    url = fallbackResolved.url,
                    type = fallbackResolved.type,
                ) {
                    this.referer = fallbackResolved.referer
                    this.quality = qualityValue
                    this.headers = fallbackResolved.headers
                }
            )
            return true
        }

        return emitted
    }

    /**
     * Resolves a StreamC embed URL into a verified playable HLS stream.
     */
    suspend fun resolveStreamCEmbed(embedUrl: String, movieSlug: String = ""): ResolvedStream? {
        val origin = extractOrigin(embedUrl) ?: return null
        val videoHash = extractQueryParam(embedUrl, "hash").orEmpty()
        val movieReferrer = if (movieSlug.isNotBlank()) {
            "$siteUrl/phim/$movieSlug"
        } else {
            "$siteUrl/"
        }

        // Fast path: 1-RTT direct bootstrap POST against embedUrl
        tryBootstrapPost(
            apiUrl = embedUrl,
            embedUrl = embedUrl,
            origin = origin,
            movieReferrer = movieReferrer,
            fallbackVideoHash = videoHash,
        )?.let { return it }

        // Fallback path: GET embed HTML to inspect `<script id="stream-bootstrap">`, `data-obf`, packed JS, or inline m3u8
        val htmlResp = runCatching {
            httpGet(
                url = embedUrl,
                headers = mapOf(
                    "User-Agent" to NguonCApi.USER_AGENT,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
                    "Referer" to movieReferrer,
                    "Sec-Fetch-Dest" to "iframe",
                    "Sec-Fetch-Mode" to "navigate",
                    "Sec-Fetch-Site" to "cross-site",
                ),
                timeoutSec = RESOLVE_TIMEOUT_SECONDS,
            )
        }.onFailure { if (it is CancellationException) throw it }
            .getOrNull() ?: return null

        if (htmlResp.code != 200 || htmlResp.body.isBlank()) return null
        val html = htmlResp.body

        // Check if HTML specifies a different bootstrap `api` endpoint
        BOOTSTRAP_SCRIPT_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { seedJson ->
            val seedApi = runCatching {
                NguonCParser.mapper.readValue<StreamCBootstrapSeed>(seedJson.trim()).api
            }.getOrNull()
            if (!seedApi.isNullOrBlank() && seedApi != embedUrl && extractOrigin(seedApi) == origin) {
                tryBootstrapPost(
                    apiUrl = seedApi,
                    embedUrl = embedUrl,
                    origin = origin,
                    movieReferrer = movieReferrer,
                    fallbackVideoHash = videoHash,
                )?.let { return it }
            }
        }

        // Legacy StreamC `data-obf` Base64 JSON: {"sUb": "...", "hD": "..."}
        DATA_OBF_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { obfB64 ->
            resolveLegacyDataObf(obfB64, origin, embedUrl, videoHash)?.let { return it }
        }

        // Dean Edwards packed JS `eval(function(p,a,c,k,e,d)...)`
        if (html.contains("eval(function(p,a,c,k,e,d)")) {
            val unpacked = runCatching { JsUnpacker(html).unpack() }.getOrNull()
            if (!unpacked.isNullOrBlank()) {
                extractDirectM3u8FromText(unpacked, origin, embedUrl)?.let { return it }
            }
        }

        // Direct .m3u8 link inside HTML
        extractDirectM3u8FromText(html, origin, embedUrl)?.let { return it }

        return null
    }

    private suspend fun tryBootstrapPost(
        apiUrl: String,
        embedUrl: String,
        origin: String,
        movieReferrer: String,
        fallbackVideoHash: String,
    ): ResolvedStream? {
        // Request standard native HLS playlist (omitting `playlist_format: "aesgcm-v2"` so StreamC
        // returns `playlistFormat: "hls"` directly playable by Android ExoPlayer).
        val payloadMap = mapOf(
            "action" to "bootstrap",
            "referrer" to movieReferrer.take(4096),
            "frame_origins" to listOf(siteUrl),
            "request_grant" to true,
            "pretty_url" to true,
            "path_chunks" to true,
        )
        val jsonBody = NguonCParser.toJson(payloadMap)

        val postResp = runCatching {
            httpPostJson(
                url = apiUrl,
                jsonBody = jsonBody,
                headers = mapOf(
                    "User-Agent" to NguonCApi.USER_AGENT,
                    "Accept" to "application/json",
                    "Origin" to origin,
                    "Referer" to embedUrl,
                ),
                timeoutSec = RESOLVE_TIMEOUT_SECONDS,
            )
        }.onFailure { if (it is CancellationException) throw it }
            .getOrNull() ?: return null

        if (postResp.code != 200 || postResp.body.isBlank()) return null

        val envelope = parseAndOpenBootstrapEnvelope(postResp.body, apiUrl) ?: return null
        // Never attempt to bypass Turnstile/anti-bot if required without a preissued playlist
        val playlistUrl = envelope.preissued?.playlist?.trim()?.takeIf { isHttpUrl(it) } ?: return null
        val resolvedHash = envelope.video?.takeIf { it.isNotBlank() } ?: fallbackVideoHash

        val playbackHeaders = mapOf(
            "User-Agent" to NguonCApi.USER_AGENT,
            "Origin" to origin,
        )
        val playbackReferer = "$origin/"
        val subtitles = extractSubtitles(envelope, origin)

        val playlistFormat = envelope.preissued.playlistFormat?.lowercase()
        if (playlistFormat == "hls" || playlistFormat == "aesgcm-v2" || playlistFormat == null) {
            return verifyOrDecryptPlaylistUrl(
                playlistUrl = playlistUrl,
                origin = origin,
                embedUrl = embedUrl,
                videoHash = resolvedHash,
                subtitles = subtitles,
            )
        }

        // If playlistFormat is unknown or encrypted (`aesgcm-v2`), fetch & inspect/decrypt playlist
        return verifyOrDecryptPlaylistUrl(
            playlistUrl = playlistUrl,
            origin = origin,
            embedUrl = embedUrl,
            videoHash = resolvedHash,
            subtitles = subtitles,
        )
    }

    internal fun parseAndOpenBootstrapEnvelope(rawJson: String, apiUrl: String): StreamCBootstrapEnvelope? {
        val outer = runCatching {
            NguonCParser.mapper.readValue<StreamCBootstrapEnvelope>(rawJson)
        }.getOrNull() ?: return null

        if (outer.format == "aesgcm-v1") {
            val ivHex = outer.iv?.trim().orEmpty()
            val dataB64 = outer.data?.trim().orEmpty()
            if (ivHex.length != 24 || dataB64.isEmpty()) return null
            return runCatching {
                val aad = ("stream-bootstrap-v1\n$apiUrl").toByteArray(StandardCharsets.UTF_8)
                val key = sha256(aad)
                val plaintext = aesGcmDecrypt(
                    key = key,
                    iv = hexToBytes(ivHex),
                    ciphertext = base64DecodeBytes(dataB64),
                    aad = aad,
                )
                NguonCParser.mapper.readValue<StreamCBootstrapEnvelope>(plaintext)
            }.getOrNull()
        }

        return outer
    }

    private suspend fun resolveLegacyDataObf(
        obfBase64: String,
        origin: String,
        embedUrl: String,
        fallbackHash: String,
    ): ResolvedStream? {
        val decodedJson = runCatching {
            String(base64DecodeBytes(obfBase64), StandardCharsets.UTF_8)
        }.getOrNull() ?: return null

        val obf = runCatching {
            NguonCParser.mapper.readValue<StreamCLegacyObf>(decodedJson)
        }.getOrNull() ?: return null

        val subToken = obf.sub?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val suffix = if (subToken.endsWith(".m3u8", ignoreCase = true)) subToken else "$subToken.m3u8"
        val playlistUrl = "$origin/${suffix.trimStart('/')}"
        val videoHash = obf.hd?.takeIf { it.isNotBlank() } ?: fallbackHash

        return verifyOrDecryptPlaylistUrl(
            playlistUrl = playlistUrl,
            origin = origin,
            embedUrl = embedUrl,
            videoHash = videoHash,
            subtitles = emptyList(),
        )
    }

    private suspend fun verifyOrDecryptPlaylistUrl(
        playlistUrl: String,
        origin: String,
        embedUrl: String,
        videoHash: String,
        subtitles: List<Pair<String, String>>,
    ): ResolvedStream? {
        val plResp = runCatching {
            httpGet(
                url = playlistUrl,
                headers = mapOf(
                    "User-Agent" to NguonCApi.USER_AGENT,
                    "Referer" to embedUrl,
                    "Origin" to origin,
                ),
                timeoutSec = RESOLVE_TIMEOUT_SECONDS,
            )
        }.onFailure { if (it is CancellationException) throw it }
            .getOrNull() ?: return null

        if (plResp.code != 200 || plResp.body.isBlank()) return null
        val body = plResp.body.trim()

        val playbackHeaders = mapOf(
            "User-Agent" to NguonCApi.USER_AGENT,
            "Origin" to origin,
        )

        if (body.contains("#ENC-AESGCM")) {
            if (videoHash.isBlank()) return null
            val decrypted = runCatching { decryptAesGcmPlaylist(body, videoHash) }.getOrNull() ?: return null
            if (!decrypted.startsWith("#EXTM3U")) return null
            val proxiedUrl = LocalHlsProxy.registerPlaylist(
                rawM3u8 = decrypted,
                basePlaylistUrl = playlistUrl,
                referer = "$origin/",
                userAgent = NguonCApi.USER_AGENT,
                videoHash = videoHash,
            )
            return ResolvedStream(
                url = proxiedUrl,
                type = ExtractorLinkType.M3U8,
                referer = "$origin/",
                headers = playbackHeaders,
                subtitles = subtitles,
            )
        }

        if (body.startsWith("#EXTM3U")) {
            val proxiedUrl = LocalHlsProxy.registerPlaylist(
                rawM3u8 = body,
                basePlaylistUrl = playlistUrl,
                referer = "$origin/",
                userAgent = NguonCApi.USER_AGENT,
                videoHash = videoHash,
            )
            return ResolvedStream(
                url = proxiedUrl,
                type = ExtractorLinkType.M3U8,
                referer = "$origin/",
                headers = playbackHeaders,
                subtitles = subtitles,
            )
        }

        return null
    }

    internal fun decryptAesGcmPlaylist(encryptedPlaylist: String, videoHash: String): String {
        var ivHex: String? = null
        var dataB64: String? = null

        for (line in encryptedPlaylist.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.contains("#ENC-AESGCM")) {
                ENC_IV_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { ivHex = it }
            } else if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                dataB64 = trimmed
            }
        }

        val validIv = ivHex?.takeIf { it.length >= 24 } ?: throw IllegalArgumentException("Missing AES-GCM IV")
        val validData = dataB64 ?: throw IllegalArgumentException("Missing AES-GCM ciphertext")

        val key = hmacSha256(
            key = "stream-derive-v1".toByteArray(StandardCharsets.UTF_8),
            data = videoHash.toByteArray(StandardCharsets.UTF_8),
        )
        return aesGcmDecrypt(
            key = key,
            iv = hexToBytes(validIv),
            ciphertext = base64DecodeBytes(validData),
            aad = null,
        )
    }

    private fun absolutizePlaylistUrls(m3u8Text: String, basePlaylistUrl: String): String {
        val baseUri = runCatching { URI(basePlaylistUrl) }.getOrNull() ?: return m3u8Text
        return m3u8Text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> {
                    URI_ATTR_REGEX.replace(line) { match ->
                        val rawUri = match.groupValues[1]
                        val resolved = if (rawUri.startsWith("http", ignoreCase = true)) {
                            rawUri
                        } else {
                            runCatching { baseUri.resolve(rawUri).toString() }.getOrDefault(rawUri)
                        }
                        """URI="$resolved""""
                    }
                }
                trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) -> trimmed
                else -> runCatching { baseUri.resolve(trimmed).toString() }.getOrDefault(trimmed)
            }
        }
    }

    private fun writeTempPlaylistUri(m3u8Content: String): String? {
        return runCatching {
            val dir = tempDirProvider()
            if (!dir.exists()) dir.mkdirs()
            cleanupStaleTempPlaylists(dir)
            val tempFile = File.createTempFile("nguonc_hls_", ".m3u8", dir)
            tempFile.writeText(m3u8Content, StandardCharsets.UTF_8)
            tempFile.toURI().toString()
        }.getOrNull()
    }

    private fun cleanupStaleTempPlaylists(dir: File) {
        val cutoff = System.currentTimeMillis() - 2 * 60 * 60 * 1000L
        dir.listFiles { f -> f.name.startsWith("nguonc_hls_") && f.name.endsWith(".m3u8") }
            ?.forEach { file ->
                if (file.lastModified() < cutoff) {
                    runCatching { file.delete() }
                }
            }
    }

    private fun extractDirectM3u8FromText(text: String, origin: String, embedUrl: String): ResolvedStream? {
        val unescaped = text.replace("""\/""", "/")
        val m3u8Url = DIRECT_M3U8_REGEX.find(unescaped)?.groupValues?.getOrNull(1)
            ?: RELATIVE_TOKEN_REGEX.find(unescaped)?.groupValues?.getOrNull(1)?.let { "$origin/$it" }
            ?: return null

        if (!isHttpUrl(m3u8Url) || isEmbedHtmlUrl(m3u8Url)) return null
        return ResolvedStream(
            url = m3u8Url,
            type = ExtractorLinkType.M3U8,
            referer = "$origin/",
            headers = mapOf(
                "User-Agent" to NguonCApi.USER_AGENT,
                "Origin" to origin,
            ),
        )
    }

    private fun extractSubtitles(
        envelope: StreamCBootstrapEnvelope,
        origin: String,
    ): List<Pair<String, String>> {
        val allTracks = envelope.tracks.orEmpty() + envelope.subtitles.orEmpty()
        if (allTracks.isEmpty()) return emptyList()

        return allTracks.mapNotNull { track ->
            val kind = track.kind?.lowercase()
            if (kind != null && kind != "captions" && kind != "subtitles") return@mapNotNull null
            val rawFile = track.file?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val subUrl = when {
                rawFile.startsWith("http://", ignoreCase = true) || rawFile.startsWith("https://", ignoreCase = true) -> rawFile
                rawFile.startsWith("/") -> "$origin$rawFile"
                else -> "$origin/$rawFile"
            }
            val label = track.label?.trim()?.takeIf { it.isNotBlank() } ?: "Tiếng Việt"
            label to subUrl
        }.distinctBy { it.second }
    }

    private suspend fun httpGet(
        url: String,
        headers: Map<String, String>,
        timeoutSec: Long,
    ): TransportResponse {
        customHttpTransport?.let { return it.get(url, headers, timeoutSec) }
        val resp = app.get(url = url, headers = headers, timeout = timeoutSec)
        return TransportResponse(code = resp.code, body = resp.text)
    }

    private suspend fun httpPostJson(
        url: String,
        jsonBody: String,
        headers: Map<String, String>,
        timeoutSec: Long,
    ): TransportResponse {
        customHttpTransport?.let { return it.postJson(url, jsonBody, headers, timeoutSec) }
        val requestBody = jsonBody.toRequestBody(JSON_MEDIA_TYPE)
        val resp = app.post(
            url = url,
            headers = headers,
            requestBody = requestBody,
            timeout = timeoutSec,
        )
        return TransportResponse(code = resp.code, body = resp.text)
    }

    companion object {
        private const val RESOLVE_TIMEOUT_SECONDS = 15L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val BOOTSTRAP_SCRIPT_REGEX = Regex(
            """<script\s+id=["']stream-bootstrap["'][^>]*>([\s\S]*?)</script>""",
            RegexOption.IGNORE_CASE,
        )
        private val DATA_OBF_REGEX = Regex("""data-obf=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val ENC_IV_REGEX = Regex("""iv=([0-9a-fA-F]+)""")
        private val DIRECT_M3U8_REGEX = Regex("""(https?://[^"'\s<>\\]+\.m3u8[^"'\s<>\\]*)""", RegexOption.IGNORE_CASE)
        private val RELATIVE_TOKEN_REGEX = Regex("""["'](eyJ[A-Za-z0-9+/=_-]{24,})["']""")
        private val URI_ATTR_REGEX = Regex("""URI="([^"]+)"""")

        fun isHttpUrl(url: String?): Boolean {
            if (url.isNullOrBlank()) return false
            return url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)
        }

        fun isEmbedHtmlUrl(url: String): Boolean {
            val path = runCatching { URI(url).path.lowercase() }.getOrDefault(url.lowercase())
            return path.endsWith("/embed.php") || path.contains("/embed/")
        }

        fun isDirectMediaFileUrl(url: String): Boolean {
            if (isEmbedHtmlUrl(url)) return false
            val clean = url.substringBefore('?').substringBefore('#').lowercase()
            return clean.endsWith(".m3u8") || clean.endsWith(".mp4") || clean.endsWith(".mkv")
        }

        fun inferDirectType(url: String): ExtractorLinkType {
            val clean = url.substringBefore('?').substringBefore('#').lowercase()
            return when {
                clean.endsWith(".mp4") || clean.endsWith(".mkv") -> ExtractorLinkType.VIDEO
                else -> ExtractorLinkType.M3U8
            }
        }

        fun isStreamCEmbed(url: String): Boolean {
            val uri = runCatching { URI(url) }.getOrNull() ?: return false
            val host = uri.host?.lowercase().orEmpty()
            val path = uri.path?.lowercase().orEmpty()
            val query = uri.query?.lowercase().orEmpty()
            return host.endsWith("streamc.xyz") ||
                (path.endsWith("/embed.php") && query.contains("hash="))
        }

        fun extractOrigin(url: String): String? {
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            val scheme = uri.scheme?.takeIf { it.isNotBlank() } ?: return null
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
            val portPart = if (uri.port != -1 && uri.port != 80 && uri.port != 443) ":${uri.port}" else ""
            return "$scheme://$host$portPart"
        }

        fun extractQueryParam(url: String, paramName: String): String? {
            val query = runCatching { URI(url).rawQuery }.getOrNull() ?: return null
            for (pair in query.split('&')) {
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    val key = pair.substring(0, idx)
                    if (key.equals(paramName, ignoreCase = true)) {
                        return pair.substring(idx + 1)
                    }
                }
            }
            return null
        }

        internal fun sha256(input: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(input)

        internal fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }

        internal fun aesGcmDecrypt(
            key: ByteArray,
            iv: ByteArray,
            ciphertext: ByteArray,
            aad: ByteArray?,
        ): String {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            if (aad != null) {
                cipher.updateAAD(aad)
            }
            return String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
        }

        internal fun hexToBytes(hex: String): ByteArray {
            val clean = hex.trim()
            require(clean.length % 2 == 0) { "Invalid hex length" }
            return ByteArray(clean.length / 2) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }

        internal fun base64DecodeBytes(b64: String): ByteArray {
            val normalized = b64.trim()
                .replace('-', '+')
                .replace('_', '/')
                .let { s ->
                    val mod = s.length % 4
                    if (mod == 0) s else s + "=".repeat(4 - mod)
                }
            return java.util.Base64.getDecoder().decode(normalized)
        }
    }
}
