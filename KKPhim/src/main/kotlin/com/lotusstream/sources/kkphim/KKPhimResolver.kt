package com.lotusstream.sources.kkphim

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lotusstream.FastHttpClient
import com.lotusstream.FilmServerSource
import com.lotusstream.LocalHlsProxy
import com.lotusstream.NguonCApi
import com.lotusstream.NguonCParser
import com.lotusstream.NguonCResolver
import com.lotusstream.adapter.SourceStreamResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/**
 * Stream resolver dedicated to KKPhim (`https://kkphim1.com` / `https://phimapi.com`).
 *
 * Production path registers lazy Master `.m3u8` URLs directly in [LocalHlsProxy] with zero
 * `CoroutineScope` / `inFlightPlaylists` heap allocations, zero duplicate URL normalization,
 * and zero redundant loopback header maps on `127.0.0.1` `ExtractorLink`s.
 */
class KKPhimStreamResolver(
    private val siteUrl: String = KKPhimAdapter.DEFAULT_SITE_URL,
    private val customHttpTransport: HttpTransport? = null,
) : SourceStreamResolver {

    interface HttpTransport {
        suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): TransportResponse
    }

    data class TransportResponse(
        val code: Int,
        val body: String,
        val finalUrl: String = "",
    )

    private data class VerifiedHlsStream(
        val proxiedUrl: String,
        val directEffectiveUrl: String,
        val referer: String,
        val directHeaders: Map<String, String>,
        val detectedQuality: Int?,
    )

    override fun close() {
        // Stateless in production (`LocalHlsProxy` owns lazy playlist lifecycle).
    }

    override fun canHandle(source: FilmServerSource): Boolean {
        return !source.m3u8.isNullOrBlank() || !source.embed.isNullOrBlank()
    }

    override suspend fun resolveAndEmit(
        providerName: String,
        movieSlug: String,
        qualityHint: String?,
        source: FilmServerSource,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = resolveAndEmit(
        providerName = providerName,
        movieSlug = movieSlug,
        qualityHint = qualityHint,
        source = source,
        isCasting = false,
        subtitleCallback = subtitleCallback,
        callback = callback,
    )

    override suspend fun resolveAndEmit(
        providerName: String,
        movieSlug: String,
        qualityHint: String?,
        source: FilmServerSource,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val fallbackQuality = NguonCParser.parseQualityPixelValue(qualityHint)
        val linkLabel = "$providerName - ${NguonCParser.normalizeServerDisplayName(source.serverName)}"

        // `source.m3u8` and `source.embed` are already normalized once by `KKPhimAdapter.mapServers`
        val primaryDirect = source.m3u8?.trim()?.takeIf { it.isNotEmpty() }
        val embedCandidate = source.embed?.trim()?.takeIf { it.isNotEmpty() }
        val extractedFromWrapper = extractDirectUrlFromPhimApiPlayer(embedCandidate)

        val directCandidates = buildList(2) {
            if (primaryDirect != null && !isHtmlPlayerWrapperUrl(primaryDirect)) {
                add(primaryDirect)
            }
            if (extractedFromWrapper != null &&
                !isHtmlPlayerWrapperUrl(extractedFromWrapper) &&
                none { it.equals(extractedFromWrapper, ignoreCase = true) }
            ) {
                add(extractedFromWrapper)
            }
            if (embedCandidate != null &&
                extractedFromWrapper == null &&
                NguonCResolver.isDirectMediaFileUrl(embedCandidate) &&
                none { it.equals(embedCandidate, ignoreCase = true) }
            ) {
                add(embedCandidate)
            }
        }

        for (candidateUrl in directCandidates) {
            if (isDirectProgressiveVideoUrl(candidateUrl)) {
                val origin = NguonCResolver.extractOrigin(candidateUrl) ?: siteUrl
                callback.invoke(
                    newExtractorLink(
                        source = linkLabel,
                        name = linkLabel,
                        url = candidateUrl,
                        type = ExtractorLinkType.VIDEO,
                    ) {
                        this.referer = "$origin/"
                        this.quality = fallbackQuality
                        this.headers = mapOf(
                            "User-Agent" to NguonCApi.USER_AGENT,
                            "Origin" to origin,
                        )
                    }
                )
                return true
            }

            if (customHttpTransport == null) {
                val origin = NguonCResolver.extractOrigin(candidateUrl) ?: siteUrl
                val playbackUrl = if (isCasting) {
                    candidateUrl
                } else {
                    LocalHlsProxy.registerLazyPlaylist(
                        targetPlaylistUrl = candidateUrl,
                        referer = "$siteUrl/",
                        userAgent = NguonCApi.USER_AGENT,
                        adFilterEnabled = true,
                        proxyDisguisedSegmentsOnly = true,
                    )
                }
                callback.invoke(
                    newExtractorLink(
                        source = linkLabel,
                        name = linkLabel,
                        url = playbackUrl,
                        type = ExtractorLinkType.M3U8,
                    ) {
                        this.referer = if (isCasting) "$origin/" else ""
                        this.quality = fallbackQuality
                        if (isCasting) {
                            this.headers = mapOf(
                                "User-Agent" to NguonCApi.USER_AGENT,
                                "Origin" to origin,
                            )
                        }
                    }
                )
                return true
            }

            val verified = verifyAndRegisterHlsPlaylistInternal(candidateUrl)
            if (verified != null) {
                val playbackUrl = if (isCasting) verified.directEffectiveUrl else verified.proxiedUrl
                callback.invoke(
                    newExtractorLink(
                        source = linkLabel,
                        name = linkLabel,
                        url = playbackUrl,
                        type = ExtractorLinkType.M3U8,
                    ) {
                        this.referer = if (isCasting) verified.referer else ""
                        this.quality = verified.detectedQuality ?: fallbackQuality
                        if (isCasting) {
                            this.headers = verified.directHeaders
                        }
                    }
                )
                return true
            }
        }

        // Fallback ONLY for genuine third-party embed hosts (never `player.phimapi.com` HTML wrapper)
        if (embedCandidate != null &&
            !isHtmlPlayerWrapperUrl(embedCandidate) &&
            directCandidates.none { it.equals(embedCandidate, ignoreCase = true) }
        ) {
            return try {
                if (customHttpTransport == null) {
                    loadExtractor(embedCandidate, "$siteUrl/", subtitleCallback, callback)
                } else {
                    false
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logError(e)
                false
            }
        }

        return false
    }

    private suspend fun verifyAndRegisterHlsPlaylistInternal(playlistUrl: String): VerifiedHlsStream? {
        val initialOrigin = NguonCResolver.extractOrigin(playlistUrl) ?: siteUrl
        val requestHeaders = mapOf(
            "User-Agent" to NguonCApi.USER_AGENT,
            "Accept" to "application/vnd.apple.mpegurl,application/x-mpegURL,*/*",
            "Referer" to "$siteUrl/",
        )

        val resp = fetchPlaylistWithSingleRetry(playlistUrl, requestHeaders) ?: return null
        if (resp.code != 200 || resp.body.isBlank()) return null

        val trimmedBody = resp.body.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (!trimmedBody.startsWith("#EXTM3U", ignoreCase = true)) return null

        val effectiveUrl = resp.finalUrl.takeIf { NguonCResolver.isHttpUrl(it) } ?: playlistUrl
        val effectiveOrigin = NguonCResolver.extractOrigin(effectiveUrl) ?: initialOrigin
        val referer = "$effectiveOrigin/"
        val detectedQuality = detectHighestResolutionQuality(trimmedBody)

        val proxiedUrl = LocalHlsProxy.registerPlaylist(
            rawM3u8 = trimmedBody,
            basePlaylistUrl = effectiveUrl,
            referer = referer,
            userAgent = NguonCApi.USER_AGENT,
            adFilterEnabled = true,
            proxyDisguisedSegmentsOnly = true,
        )

        return VerifiedHlsStream(
            proxiedUrl = proxiedUrl,
            directEffectiveUrl = effectiveUrl,
            referer = referer,
            directHeaders = mapOf(
                "User-Agent" to NguonCApi.USER_AGENT,
                "Origin" to effectiveOrigin,
            ),
            detectedQuality = detectedQuality,
        )
    }

    private suspend fun fetchPlaylistWithSingleRetry(
        url: String,
        headers: Map<String, String>,
    ): TransportResponse? {
        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            try {
                val resp = httpGet(url, headers, RESOLVE_TIMEOUT_SECONDS)
                when (resp.code) {
                    200 -> return resp
                    400, 401, 403, 404, 410, 422, 429 -> return null
                    500, 502, 503, 504 -> {
                        if (attempt < MAX_ATTEMPTS) {
                            delay(RETRY_DELAY_MS)
                        }
                    }
                    else -> return null
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: IOException) {
                if (attempt < MAX_ATTEMPTS) {
                    delay(RETRY_DELAY_MS)
                }
            } catch (e: Exception) {
                logError(e)
                return null
            }
        }
        return null
    }

    private suspend fun httpGet(
        url: String,
        headers: Map<String, String>,
        timeoutSec: Long,
    ): TransportResponse {
        customHttpTransport?.let { return it.get(url, headers, timeoutSec) }
        val resp = FastHttpClient.executeHttpGet(
            url = url,
            headers = FastHttpClient.buildHeaders(headers),
            timeoutSec = timeoutSec,
            allowDiskCache = false,
        )
        return TransportResponse(code = resp.code, body = resp.body, finalUrl = resp.finalUrl)
    }

    companion object {
        private const val RESOLVE_TIMEOUT_SECONDS = 15L
        private const val MAX_ATTEMPTS = 2
        private const val RETRY_DELAY_MS = 350L

        private val STREAM_RESOLUTION_REGEX = Regex("""RESOLUTION=\s*(\d+)\s*x\s*(\d+)""", RegexOption.IGNORE_CASE)

        internal fun extractDirectUrlFromPhimApiPlayer(embedUrl: String?): String? {
            if (embedUrl.isNullOrBlank()) return null
            val httpUrl = embedUrl.toHttpUrlOrNull()
            if (httpUrl != null) {
                val host = httpUrl.host.lowercase(Locale.ROOT)
                val path = httpUrl.encodedPath.lowercase(Locale.ROOT)
                if (host.endsWith("phimapi.com") || path.contains("/player")) {
                    val inner = httpUrl.queryParameter("url")?.trim()
                    val normalizedInner = KKPhimAdapter.normalizePlaybackUrl(inner)
                    if (normalizedInner != null && !isHtmlPlayerWrapperUrl(normalizedInner)) {
                        return normalizedInner
                    }
                }
                return null
            }

            val rawQuery = runCatching { URI(embedUrl).rawQuery }.getOrNull() ?: return null
            for (pair in rawQuery.split('&')) {
                val idx = pair.indexOf('=')
                if (idx > 0 && pair.substring(0, idx).equals("url", ignoreCase = true)) {
                    val rawVal = pair.substring(idx + 1)
                    val decoded = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
                    return KKPhimAdapter.normalizePlaybackUrl(decoded)?.takeIf { !isHtmlPlayerWrapperUrl(it) }
                }
            }
            return null
        }

        internal fun isHtmlPlayerWrapperUrl(url: String): Boolean {
            val httpUrl = url.toHttpUrlOrNull()
            val host = httpUrl?.host?.lowercase(Locale.ROOT)
                ?: runCatching { URI(url).host?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
            val path = httpUrl?.encodedPath?.lowercase(Locale.ROOT)
                ?: runCatching { URI(url).path?.lowercase(Locale.ROOT) }.getOrNull()
                ?: url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)

            return host == "player.phimapi.com" ||
                path.endsWith("/embed.php") ||
                path.contains("/embed/") ||
                path.startsWith("/player/") ||
                path == "/player"
        }

        private fun isDirectProgressiveVideoUrl(url: String): Boolean {
            val clean = url.substringBefore('?').substringBefore('#')
            return clean.endsWith(".mp4", ignoreCase = true) ||
                clean.endsWith(".mkv", ignoreCase = true) ||
                clean.endsWith(".webm", ignoreCase = true)
        }

        internal fun detectHighestResolutionQuality(m3u8: String): Int? {
            var bestPixels = 0
            for (match in STREAM_RESOLUTION_REGEX.findAll(m3u8)) {
                val w = match.groupValues[1].toIntOrNull() ?: 0
                val h = match.groupValues[2].toIntOrNull() ?: 0
                val shortEdge = when {
                    w >= 3600 || h >= 2000 -> Qualities.P2160.value
                    w >= 2400 || h >= 1350 -> Qualities.P1440.value
                    w >= 1800 || h >= 1000 -> Qualities.P1080.value
                    w >= 1200 || h >= 680 -> Qualities.P720.value
                    w >= 800 || h >= 460 -> Qualities.P480.value
                    w > 0 && h > 0 -> Qualities.P360.value
                    else -> 0
                }
                if (shortEdge > bestPixels) bestPixels = shortEdge
            }
            return bestPixels.takeIf { it > 0 }
        }
    }
}
