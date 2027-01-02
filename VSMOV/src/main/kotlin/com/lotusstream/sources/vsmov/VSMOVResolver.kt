package com.lotusstream.sources.vsmov

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.httpsify
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lotusstream.FastHttpClient
import com.lotusstream.FilmServerSource
import com.lotusstream.NguonCApi
import com.lotusstream.NguonCParser
import com.lotusstream.NguonCResolver
import com.lotusstream.adapter.SourceStreamResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.net.URI
import java.util.Locale

/**
 * Cloudstream native [ExtractorApi] registration for VSMOV's broadcast player (`*.streamvsmov.com`).
 */
open class StreamVsmovExtractor(
    private val resolver: VSMOVStreamResolver = VSMOVStreamResolver(),
) : ExtractorApi() {
    override val name: String = "StreamVSMOV"
    override val mainUrl: String = "https://v1.streamvsmov.com"
    override val requiresReferer: Boolean = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val movieSlug = VSMOVAdapter.extractSlug(referer).orEmpty()
        val resolved = resolver.resolveVsmovEmbed(url, movieSlug) ?: return
        for (sub in resolved.subtitles) {
            val subUrl = VSMOVStreamProxy.registerSubtitle(sub.url, resolved.referer)
            subtitleCallback.invoke(newSubtitleFile(sub.displayLanguage, subUrl))
        }
        val proxiedM3u8 = if (resolved.type == ExtractorLinkType.M3U8 && resolved.rawPlaylist != null) {
            VSMOVStreamProxy.registerPlaylist(
                rawM3u8 = resolved.rawPlaylist,
                basePlaylistUrl = resolved.directUrl,
                referer = resolved.referer,
            )
        } else {
            resolved.directUrl
        }
        callback.invoke(
            newExtractorLink(
                source = name,
                name = name,
                url = proxiedM3u8,
                type = resolved.type,
            ) {
                this.referer = resolved.referer
                this.quality = resolved.detectedQuality ?: Qualities.P1080.value
                this.headers = resolved.headers
                this.extractorData = VSMOVStreamResolver.EXTRACTOR_DATA_SUB_ON
            }
        )
    }
}

/**
 * Dedicated stream & external subtitle resolver for VSMOV (`https://vsmov.me` / `*.streamvsmov.com`).
 *
 * Verified live architecture across `v1..v15.streamvsmov.com` and `s*.streamvsmov.com`:
 * 1. Fetches the `/video/{uuid}` broadcast-player HTML with `Referer: https://vsmov.me/`.
 * 2. Extracts `playerOptions` (`enableSignedUrl`, `signedMasterUrl`, `subtitles`), `baseUrl`, and `videoHash`:
 *    - Signed mode (`enableSignedUrl: true`): uses `signedMasterUrl` (`.../master.m3u8?expires=...&signature=...`).
 *    - Basic mode (`enableSignedUrl: false`): constructs `${baseUrl}/stream/${videoHash}/master.m3u8`.
 * 3. Verifies HTTP 200 & `#EXTM3U` on the HLS playlist WITHOUT modifying any HLS segments or filtering ads
 *    (VSMOV streams are ad-free per upstream specification).
 * 4. Registers verified HLS playlists and external `.vtt`/`.srt` subtitles in [VSMOVStreamProxy] so:
 *    - Variable-length prepended PNG disguise headers (`260..637+` bytes) on `p*.streamvsmov.com/.../file-tiktok_N.png`
 *      are stripped before Media3 `TsExtractor.sniff()`.
 *    - Comma-formatted WebVTT cue timestamps (`00:00:53,916`) are normalized to WebVTT dots (`00:00:53.916`).
 *    - When `isCasting = true`, emits verified direct HTTPS URLs for Chromecast / external renderers.
 * 5. Never emits raw HTML embed URLs as video links and never caches expiring signed stream tokens across sessions.
 */
class VSMOVStreamResolver(
    private val siteUrl: String = VSMOVAdapter.DEFAULT_SITE_URL,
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

    data class ResolvedSubtitle(
        val url: String,
        val languageCode: String,
        val displayLanguage: String,
        val priority: Int,
    )

    data class ResolvedVsmovStream(
        val directUrl: String,
        val rawPlaylist: String?,
        val type: ExtractorLinkType,
        val referer: String,
        val origin: String,
        val headers: Map<String, String>,
        val detectedQuality: Int?,
        val subtitles: List<ResolvedSubtitle>,
    )

    private val inFlightLock = Any()
    private val inFlightEmbeds = HashMap<String, FastHttpClient.CoalescedFlight<ResolvedVsmovStream?>>()

    @Volatile
    private var resolveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var streamCFallbackResolver: NguonCResolver? = null

    private fun ensureResolveScope(): CoroutineScope {
        val current = resolveScope
        if (current.isActive) return current
        synchronized(inFlightLock) {
            val recheck = resolveScope
            if (recheck.isActive) return recheck
            return CoroutineScope(SupervisorJob() + Dispatchers.IO).also { resolveScope = it }
        }
    }

    override fun close() {
        synchronized(inFlightLock) {
            inFlightEmbeds.clear()
            resolveScope.cancel()
        }
        streamCFallbackResolver?.close()
        streamCFallbackResolver = null
    }

    override fun canHandle(source: FilmServerSource): Boolean {
        return !source.embed.isNullOrBlank() || !source.m3u8.isNullOrBlank()
    }

    fun canHandle(source: VSMOVServerSource): Boolean {
        return !source.embed.isNullOrBlank() || !source.m3u8.isNullOrBlank()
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
    ): Boolean = resolveVsmovSourceAndEmit(
        providerName = providerName,
        movieSlug = movieSlug,
        qualityHint = qualityHint,
        source = VSMOVServerSource(
            serverName = source.serverName,
            rawServerName = source.serverName,
            episodeName = source.episodeName,
            episodeSlug = source.episodeSlug,
            embed = source.embed,
            m3u8 = source.m3u8,
        ),
        isCasting = isCasting,
        subtitleCallback = subtitleCallback,
        callback = callback,
    )

    suspend fun resolveVsmovSourceAndEmit(
        providerName: String,
        movieSlug: String,
        qualityHint: String?,
        source: VSMOVServerSource,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val serverQuality = inferQualityFromServerOrHint(source.rawServerName, source.serverName, qualityHint)
        val displayServer = formatVsmovServerLabel(source.serverName)
        val linkLabel = "$providerName - $displayServer"
        val allowSubtitles = isSubtitleAudioSource(source.rawServerName, displayServer)
        val extractorSubTag = if (allowSubtitles) EXTRACTOR_DATA_SUB_ON else EXTRACTOR_DATA_SUB_OFF
        val effectiveSubtitleCallback: (SubtitleFile) -> Unit = if (allowSubtitles) subtitleCallback else NOOP_SUBTITLE_CALLBACK
        val taggedLinkCallback: (ExtractorLink) -> Unit = { emitted ->
            if (emitted.extractorData.isNullOrEmpty()) {
                emitted.extractorData = extractorSubTag
            }
            callback(emitted)
        }

        // Emit API-level external subtitles ONLY for subtitle audio sources (never for Lồng tiếng / Thuyết minh / Raw)
        if (allowSubtitles && source.apiSubtitles.isNotEmpty()) {
            val apiSubs = normalizeSubtitleTracks(
                tracks = source.apiSubtitles,
                baseOrigin = siteUrl,
            )
            emitResolvedSubtitles(apiSubs, "$siteUrl/", isCasting, effectiveSubtitleCallback)
        }

        // 1. Direct M3U8 / MP4 URL if provided directly by API
        val directCandidate = normalizeHttpCandidate(source.m3u8)
        if (directCandidate != null && !isEmbedPageUrl(directCandidate)) {
            if (isDirectProgressiveVideoUrl(directCandidate)) {
                val origin = NguonCResolver.extractOrigin(directCandidate) ?: siteUrl
                callback.invoke(
                    newExtractorLink(
                        source = linkLabel,
                        name = linkLabel,
                        url = directCandidate,
                        type = ExtractorLinkType.VIDEO,
                    ) {
                        this.referer = "$origin/"
                        this.quality = serverQuality
                        this.headers = mapOf(
                            "User-Agent" to NguonCApi.USER_AGENT,
                            "Origin" to origin,
                        )
                        this.extractorData = extractorSubTag
                    }
                )
                return true
            }

            val verifiedDirect = verifyHlsPlaylist(directCandidate, "$siteUrl/")
            if (verifiedDirect != null) {
                emitVerifiedStream(
                    linkLabel = linkLabel,
                    fallbackQuality = serverQuality,
                    resolved = verifiedDirect,
                    isCasting = isCasting,
                    allowSubtitles = allowSubtitles,
                    extractorSubTag = extractorSubTag,
                    subtitleCallback = effectiveSubtitleCallback,
                    callback = callback,
                )
                return true
            }
        }

        // 2. Embed URL resolution
        val embedUrl = normalizeHttpCandidate(source.embed) ?: return false

        // 2a. If embed field itself points directly to a media file (.m3u8 / .mp4)
        if (NguonCResolver.isDirectMediaFileUrl(embedUrl) && !isEmbedPageUrl(embedUrl)) {
            if (isDirectProgressiveVideoUrl(embedUrl)) {
                val origin = NguonCResolver.extractOrigin(embedUrl) ?: siteUrl
                callback.invoke(
                    newExtractorLink(
                        source = linkLabel,
                        name = linkLabel,
                        url = embedUrl,
                        type = ExtractorLinkType.VIDEO,
                    ) {
                        this.referer = "$siteUrl/"
                        this.quality = serverQuality
                        this.headers = mapOf(
                            "User-Agent" to NguonCApi.USER_AGENT,
                            "Origin" to origin,
                        )
                        this.extractorData = extractorSubTag
                    }
                )
                return true
            }
            val verifiedDirect = verifyHlsPlaylist(embedUrl, "$siteUrl/")
            if (verifiedDirect != null) {
                emitVerifiedStream(
                    linkLabel = linkLabel,
                    fallbackQuality = serverQuality,
                    resolved = verifiedDirect,
                    isCasting = isCasting,
                    allowSubtitles = allowSubtitles,
                    extractorSubTag = extractorSubTag,
                    subtitleCallback = effectiveSubtitleCallback,
                    callback = callback,
                )
                return true
            }
        }

        // 2b. VSMOV primary embed cluster (`*.streamvsmov.com` / `*.streamvsmov.me` or `/video/{uuid}`)
        if (isVsmovBroadcastEmbedUrl(embedUrl)) {
            val resolved = resolveVsmovEmbed(embedUrl, movieSlug) ?: return false
            emitVerifiedStream(
                linkLabel = linkLabel,
                fallbackQuality = serverQuality,
                resolved = resolved,
                isCasting = isCasting,
                allowSubtitles = allowSubtitles,
                extractorSubTag = extractorSubTag,
                subtitleCallback = effectiveSubtitleCallback,
                callback = callback,
            )
            return true
        }

        // 2c. StreamC embed host if ever referenced
        if (NguonCResolver.isStreamCEmbed(embedUrl)) {
            val sc = streamCFallbackResolver ?: NguonCResolver(siteUrl = siteUrl).also { streamCFallbackResolver = it }
            return sc.resolveSourceAndEmit(
                providerName = providerName,
                movieSlug = movieSlug,
                qualityHint = qualityHint,
                source = FilmServerSource(
                    serverName = source.serverName,
                    episodeName = source.episodeName,
                    episodeSlug = source.episodeSlug,
                    embed = embedUrl,
                    m3u8 = source.m3u8,
                ),
                subtitleCallback = effectiveSubtitleCallback,
                callback = taggedLinkCallback,
                isCasting = isCasting,
            )
        }

        // 2d. Built-in Cloudstream extractors for third-party hosts (Okru, Dood, Filemoon, etc.)
        val extractedByBuiltIn = try {
            if (customHttpTransport == null) {
                loadExtractor(embedUrl, "$siteUrl/", effectiveSubtitleCallback, taggedLinkCallback)
            } else {
                false
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            logError(e)
            false
        }
        if (extractedByBuiltIn) return true

        // 2e. Generic HTML inspection fallback ONLY for unknown domains (never re-fetch known third-party hosts
        //     after `loadExtractor` already tried and failed), using a short 5s single-attempt probe timeout.
        if (!isKnownThirdPartyEmbedHost(embedUrl)) {
            val genericResolved = resolveVsmovEmbed(
                embedUrl = embedUrl,
                movieSlug = movieSlug,
                timeoutSec = FALLBACK_MIRROR_TIMEOUT_SECONDS,
                maxAttempts = 1,
            )
            if (genericResolved != null) {
                emitVerifiedStream(
                    linkLabel = linkLabel,
                    fallbackQuality = serverQuality,
                    resolved = genericResolved,
                    isCasting = isCasting,
                    allowSubtitles = allowSubtitles,
                    extractorSubTag = extractorSubTag,
                    subtitleCallback = effectiveSubtitleCallback,
                    callback = callback,
                )
                return true
            }
        }

        return false
    }

    private suspend fun emitVerifiedStream(
        linkLabel: String,
        fallbackQuality: Int,
        resolved: ResolvedVsmovStream,
        isCasting: Boolean,
        allowSubtitles: Boolean,
        extractorSubTag: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        if (allowSubtitles && resolved.subtitles.isNotEmpty()) {
            emitResolvedSubtitles(resolved.subtitles, resolved.referer, isCasting, subtitleCallback)
        }

        val playbackUrl = if (!isCasting && resolved.type == ExtractorLinkType.M3U8 && resolved.rawPlaylist != null) {
            VSMOVStreamProxy.registerPlaylist(
                rawM3u8 = resolved.rawPlaylist,
                basePlaylistUrl = resolved.directUrl,
                referer = resolved.referer,
            )
        } else {
            resolved.directUrl
        }

        callback.invoke(
            newExtractorLink(
                source = linkLabel,
                name = linkLabel,
                url = playbackUrl,
                type = resolved.type,
            ) {
                this.referer = resolved.referer
                this.quality = maxOf(resolved.detectedQuality ?: 0, fallbackQuality).takeIf { it > 0 } ?: Qualities.P1080.value
                this.headers = resolved.headers
                this.extractorData = extractorSubTag
            }
        )
    }

    private suspend fun emitResolvedSubtitles(
        subtitles: List<ResolvedSubtitle>,
        referer: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
    ) {
        if (subtitles.isEmpty()) return
        val labelCounts = HashMap<String, Int>(subtitles.size)
        for (sub in subtitles) {
            val count = (labelCounts[sub.displayLanguage] ?: 0) + 1
            labelCounts[sub.displayLanguage] = count
            val finalLabel = if (count == 1) sub.displayLanguage else "${sub.displayLanguage} #$count"
            val emitUrl = if (isCasting) {
                sub.url
            } else {
                VSMOVStreamProxy.registerSubtitle(sub.url, referer)
            }
            subtitleCallback.invoke(newSubtitleFile(finalLabel, emitUrl))
        }
    }

    /**
     * Resolves a VSMOV embed page into a verified playable HLS/MP4 stream and external subtitle tracks.
     * Coalesces concurrent identical in-flight requests without caching expiring signed tokens across sessions.
     */
    suspend fun resolveVsmovEmbed(
        embedUrl: String,
        movieSlug: String = "",
        timeoutSec: Long = RESOLVE_TIMEOUT_SECONDS,
        maxAttempts: Int = MAX_ATTEMPTS,
    ): ResolvedVsmovStream? {
        val cleanEmbedUrl = normalizeHttpCandidate(embedUrl) ?: return null
        val key = "$cleanEmbedUrl|$movieSlug"
        return FastHttpClient.awaitCoalescedFlight(
            key = key,
            lock = inFlightLock,
            map = inFlightEmbeds,
            scopeProvider = ::ensureResolveScope,
        ) {
            resolveVsmovEmbedInternal(cleanEmbedUrl, movieSlug, timeoutSec, maxAttempts)
        }
    }

    private suspend fun resolveVsmovEmbedInternal(
        embedUrl: String,
        movieSlug: String,
        timeoutSec: Long = RESOLVE_TIMEOUT_SECONDS,
        maxAttempts: Int = MAX_ATTEMPTS,
    ): ResolvedVsmovStream? {
        val initialOrigin = NguonCResolver.extractOrigin(embedUrl) ?: return null
        val movieReferrer = if (movieSlug.isNotBlank()) "$siteUrl/phim/$movieSlug" else "$siteUrl/"

        val htmlResp = fetchWithSingleRetry(
            url = embedUrl,
            headers = mapOf(
                "User-Agent" to NguonCApi.USER_AGENT,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
                "Referer" to movieReferrer,
            ),
            timeoutSec = timeoutSec,
            maxAttempts = maxAttempts,
        ) ?: return null

        if (htmlResp.code != 200 || htmlResp.body.isBlank()) return null

        val effectiveEmbedUrl = htmlResp.finalUrl.takeIf { NguonCResolver.isHttpUrl(it) } ?: embedUrl
        val effectiveOrigin = NguonCResolver.extractOrigin(effectiveEmbedUrl) ?: initialOrigin
        val html = htmlResp.body

        val parsedPage = parseEmbedHtml(html, effectiveEmbedUrl, effectiveOrigin) ?: return null
        val embedReferer = "$effectiveOrigin/"

        if (isDirectProgressiveVideoUrl(parsedPage.streamUrl)) {
            return ResolvedVsmovStream(
                directUrl = parsedPage.streamUrl,
                rawPlaylist = null,
                type = ExtractorLinkType.VIDEO,
                referer = embedReferer,
                origin = effectiveOrigin,
                headers = mapOf(
                    "User-Agent" to NguonCApi.USER_AGENT,
                    "Origin" to effectiveOrigin,
                ),
                detectedQuality = parsedPage.titleQualityHint,
                subtitles = parsedPage.subtitles,
            )
        }

        val verified = verifyHlsPlaylist(
            playlistUrl = parsedPage.streamUrl,
            referer = embedReferer,
            extraSubtitles = parsedPage.subtitles,
            titleQualityHint = parsedPage.titleQualityHint,
        )
        if (verified != null) return verified

        // If signedMasterUrl failed or was stale and a basic unsigned master path differs, try basic fallback once
        val fallbackBasicUrl = parsedPage.fallbackUnsignedUrl
        if (fallbackBasicUrl != null && !fallbackBasicUrl.equals(parsedPage.streamUrl, ignoreCase = true)) {
            return verifyHlsPlaylist(
                playlistUrl = fallbackBasicUrl,
                referer = embedReferer,
                extraSubtitles = parsedPage.subtitles,
                titleQualityHint = parsedPage.titleQualityHint,
            )
        }
        return null
    }

    private suspend fun verifyHlsPlaylist(
        playlistUrl: String,
        referer: String,
        extraSubtitles: List<ResolvedSubtitle> = emptyList(),
        titleQualityHint: Int? = null,
    ): ResolvedVsmovStream? {
        val origin = NguonCResolver.extractOrigin(referer)
            ?: NguonCResolver.extractOrigin(playlistUrl)
            ?: siteUrl

        val m3u8Resp = fetchWithSingleRetry(
            url = playlistUrl,
            headers = mapOf(
                "User-Agent" to NguonCApi.USER_AGENT,
                "Accept" to "application/vnd.apple.mpegurl,application/x-mpegURL,*/*",
                "Referer" to referer,
                "Origin" to origin,
            ),
        ) ?: return null

        if (m3u8Resp.code != 200 || m3u8Resp.body.isBlank()) return null
        val trimmedM3u8 = m3u8Resp.body.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (!trimmedM3u8.startsWith("#EXTM3U", ignoreCase = true)) return null

        val effectiveM3u8Url = m3u8Resp.finalUrl.takeIf { NguonCResolver.isHttpUrl(it) } ?: playlistUrl
        val m3u8Quality = detectHighestResolutionQuality(trimmedM3u8) ?: titleQualityHint

        return ResolvedVsmovStream(
            directUrl = effectiveM3u8Url,
            rawPlaylist = trimmedM3u8,
            type = ExtractorLinkType.M3U8,
            referer = referer,
            origin = origin,
            headers = mapOf(
                "User-Agent" to NguonCApi.USER_AGENT,
                "Origin" to origin,
            ),
            detectedQuality = m3u8Quality,
            subtitles = extraSubtitles,
        )
    }

    private suspend fun fetchWithSingleRetry(
        url: String,
        headers: Map<String, String>,
        timeoutSec: Long = RESOLVE_TIMEOUT_SECONDS,
        maxAttempts: Int = MAX_ATTEMPTS,
    ): TransportResponse? {
        var attempt = 0
        while (attempt < maxAttempts) {
            attempt++
            try {
                val resp = httpGet(url, headers, timeoutSec)
                when (resp.code) {
                    200 -> return resp
                    400, 401, 403, 404, 410, 422, 429 -> return null
                    500, 502, 503, 504 -> {
                        if (attempt < maxAttempts) {
                            delay(RETRY_DELAY_MS)
                        }
                    }
                    else -> return null
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: IOException) {
                if (attempt < maxAttempts) {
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

    internal data class ParsedEmbedPage(
        val streamUrl: String,
        val fallbackUnsignedUrl: String?,
        val subtitles: List<ResolvedSubtitle>,
        val titleQualityHint: Int?,
    )

    companion object {
        const val EXTRACTOR_DATA_SUB_ON = "vsmov:sub_on"
        const val EXTRACTOR_DATA_SUB_OFF = "vsmov:sub_off"
        private val NOOP_SUBTITLE_CALLBACK: (SubtitleFile) -> Unit = {}

        private const val RESOLVE_TIMEOUT_SECONDS = 15L
        private const val FALLBACK_MIRROR_TIMEOUT_SECONDS = 5L
        private const val MAX_ATTEMPTS = 2
        private const val RETRY_DELAY_MS = 350L

        private val BASE_URL_REGEX = Regex("""\bbaseUrl\s*=\s*["']([^"']+)["']""")
        private val VIDEO_HASH_VAR_REGEX = Regex("""\bvideoHash\s*=\s*["']([0-9a-fA-F-]{16,64})["']""")
        private val DATA_HASH_ATTR_REGEX = Regex("""\bdata-hash\s*=\s*["']([0-9a-fA-F-]{16,64})["']""")
        private val URL_VIDEO_HASH_REGEX = Regex("""/video/([0-9a-fA-F-]{16,64})(?:[/?#]|$)""")
        private val ENABLE_SIGNED_REGEX = Regex("""\benableSignedUrl\s*:\s*(true|false)\b""", RegexOption.IGNORE_CASE)
        private val SIGNED_MASTER_REGEX = Regex("""\bsignedMasterUrl\s*:\s*["']([^"']*)["']""")
        private val WINDOW_VIDEO_SRC_REGEX = Regex("""\bwindow\.videoSrc\s*=\s*["']([^"']+)["']""")
        private val INLINE_M3U8_REGEX = Regex("""https?://[^\s"'<>\\]+\.m3u8(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
        private val SUBTITLES_KEY_REGEX = Regex("""\bsubtitles\s*:\s*\[""")
        private val TITLE_TAG_REGEX = Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
        private val STREAM_RESOLUTION_REGEX = Regex("""RESOLUTION=\s*(\d+)\s*x\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val ISO_3_PREFIX_REGEX = Regex("""^([a-z]{3})\b""")
        private val ISO_2_PREFIX_REGEX = Regex("""^([a-z]{2})\b""")
        private val AUTO_GENERATED_SUB_NAME_REGEX = Regex("""^[a-z]{2,3}\s+\d{10,}.*$""", RegexOption.IGNORE_CASE)

        private val KNOWN_THIRD_PARTY_EMBED_MARKERS = arrayOf(
            "ok.ru",
            "odnoklassniki.ru",
            "dood",
            "ds2play",
            "filemoon",
            "streamtape",
            "voe.sx",
            "mixdrop",
            "uqload",
            "vidhide",
            "luluvdo",
            "lulustream",
            "abyss.to",
            "hydrax",
            "streamwish",
            "wishembed",
            "vidmoly",
            "mp4upload",
            "youtube.com",
            "youtu.be",
            "dailymotion.com",
            "vimeo.com",
            "facebook.com",
            "drive.google.com",
        )

        private fun isKnownThirdPartyEmbedHost(url: String): Boolean {
            val host = url.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT)
                ?: runCatching { URI(url).host?.lowercase(Locale.ROOT) }.getOrNull()
                ?: return false
            return KNOWN_THIRD_PARTY_EMBED_MARKERS.any { marker -> host.contains(marker) }
        }

        private data class LanguageSpec(val displayName: String, val priority: Int)

        /**
         * Complete ISO-639-2 / ISO-639-1 language table aligned with VSMOV `origin.js` `languageMap`.
         * Guarantees Vietnamese (`vie`/`vi`) always sorts first (`priority = 1`) while keeping all other
         * available subtitle languages selectable in Cloudstream.
         */
        private val LANGUAGE_MAP: Map<String, LanguageSpec> = mapOf(
            "vie" to LanguageSpec("Tiếng Việt", 1),
            "vi" to LanguageSpec("Tiếng Việt", 1),
            "eng" to LanguageSpec("Tiếng Anh", 2),
            "en" to LanguageSpec("Tiếng Anh", 2),
            "jpn" to LanguageSpec("Tiếng Nhật", 3),
            "ja" to LanguageSpec("Tiếng Nhật", 3),
            "kor" to LanguageSpec("Tiếng Hàn", 4),
            "ko" to LanguageSpec("Tiếng Hàn", 4),
            "chi" to LanguageSpec("Tiếng Trung", 5),
            "zho" to LanguageSpec("Tiếng Trung", 5),
            "zh" to LanguageSpec("Tiếng Trung", 5),
            "tha" to LanguageSpec("Tiếng Thái", 10),
            "th" to LanguageSpec("Tiếng Thái", 10),
            "ind" to LanguageSpec("Tiếng Indonesia", 11),
            "id" to LanguageSpec("Tiếng Indonesia", 11),
            "msa" to LanguageSpec("Tiếng Mã Lai", 12),
            "ms" to LanguageSpec("Tiếng Mã Lai", 12),
            "khm" to LanguageSpec("Tiếng Khmer", 13),
            "km" to LanguageSpec("Tiếng Khmer", 13),
            "lao" to LanguageSpec("Tiếng Lào", 14),
            "lo" to LanguageSpec("Tiếng Lào", 14),
            "mya" to LanguageSpec("Tiếng Myanmar", 15),
            "may" to LanguageSpec("Tiếng Myanmar", 15),
            "hin" to LanguageSpec("Tiếng Hindi", 16),
            "hi" to LanguageSpec("Tiếng Hindi", 16),
            "tam" to LanguageSpec("Tiếng Tamil", 17),
            "tel" to LanguageSpec("Tiếng Telugu", 18),
            "fre" to LanguageSpec("Tiếng Pháp", 20),
            "fra" to LanguageSpec("Tiếng Pháp", 20),
            "fr" to LanguageSpec("Tiếng Pháp", 20),
            "spa" to LanguageSpec("Tiếng Tây Ban Nha", 21),
            "es" to LanguageSpec("Tiếng Tây Ban Nha", 21),
            "ger" to LanguageSpec("Tiếng Đức", 22),
            "deu" to LanguageSpec("Tiếng Đức", 22),
            "de" to LanguageSpec("Tiếng Đức", 22),
            "ita" to LanguageSpec("Tiếng Ý", 23),
            "it" to LanguageSpec("Tiếng Ý", 23),
            "por" to LanguageSpec("Tiếng Bồ Đào Nha", 24),
            "pt" to LanguageSpec("Tiếng Bồ Đào Nha", 24),
            "rus" to LanguageSpec("Tiếng Nga", 25),
            "ru" to LanguageSpec("Tiếng Nga", 25),
            "ukr" to LanguageSpec("Tiếng Ukraina", 26),
            "pol" to LanguageSpec("Tiếng Ba Lan", 27),
            "nld" to LanguageSpec("Tiếng Hà Lan", 28),
            "dut" to LanguageSpec("Tiếng Hà Lan", 28),
            "swe" to LanguageSpec("Tiếng Thụy Điển", 29),
            "nor" to LanguageSpec("Tiếng Na Uy", 30),
            "dan" to LanguageSpec("Tiếng Đan Mạch", 31),
            "fin" to LanguageSpec("Tiếng Phần Lan", 32),
            "ces" to LanguageSpec("Tiếng Séc", 33),
            "cze" to LanguageSpec("Tiếng Séc", 33),
            "hun" to LanguageSpec("Tiếng Hungary", 34),
            "ell" to LanguageSpec("Tiếng Hy Lạp", 35),
            "ara" to LanguageSpec("Tiếng Ả Rập", 40),
            "ar" to LanguageSpec("Tiếng Ả Rập", 40),
            "heb" to LanguageSpec("Tiếng Do Thái", 41),
        )

        /**
         * Returns `true` ONLY for VSMOV audio sources that require external soft subtitles
         * (`Phụ đề` / `Vietsub` / `Sub` and non-dubbed `4K`), and `false` for all other audio
         * sources (`Lồng tiếng`, `Thuyết minh`, `Raw` / `Nosub`, `Trailer`) so non-subtitle audio
         * streams never emit or auto-select overlapping subtitles.
         */
        internal fun isSubtitleAudioSource(
            rawServerName: String?,
            displayServerName: String? = null,
        ): Boolean {
            if (isNonSubtitleAudioFolded(NguonCParser.foldVietnameseAscii(rawServerName))) return false
            if (displayServerName != null && displayServerName != rawServerName) {
                if (isNonSubtitleAudioFolded(NguonCParser.foldVietnameseAscii(displayServerName))) return false
            }
            return true
        }

        private fun isNonSubtitleAudioFolded(folded: String): Boolean {
            if (folded.isEmpty()) return false
            return folded.contains("long tieng") ||
                folded.contains("longtieng") ||
                folded.contains("thuyet minh") ||
                folded.contains("thuyetminh") ||
                folded.contains("voiceover") ||
                folded.contains("nosub") ||
                folded.contains("no sub") ||
                folded.contains("khong phu de") ||
                folded.contains("ban goc") ||
                folded.contains("trailer") ||
                folded.contains("teaser") ||
                containsAsciiWordFast(folded, "dub") ||
                containsAsciiWordFast(folded, "dubbed") ||
                containsAsciiWordFast(folded, "lt") ||
                containsAsciiWordFast(folded, "tm") ||
                containsAsciiWordFast(folded, "raw")
        }

        private fun containsAsciiWordFast(text: String, word: String): Boolean {
            val wLen = word.length
            val tLen = text.length
            if (tLen < wLen) return false
            var idx = text.indexOf(word)
            while (idx >= 0) {
                val beforeOk = idx == 0 || !isAsciiAlphaNum(text[idx - 1])
                val end = idx + wLen
                val afterOk = end == tLen || !isAsciiAlphaNum(text[end])
                if (beforeOk && afterOk) return true
                idx = text.indexOf(word, idx + 1)
            }
            return false
        }

        private fun isAsciiAlphaNum(c: Char): Boolean {
            return c in 'a'..'z' || c in '0'..'9' || c in 'A'..'Z' || c == '_'
        }

        internal fun isVsmovBroadcastEmbedUrl(url: String?): Boolean {
            if (url.isNullOrBlank()) return false
            val httpUrl = url.toHttpUrlOrNull()
            val host = httpUrl?.host?.lowercase(Locale.ROOT)
                ?: runCatching { URI(url).host?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
            val path = httpUrl?.encodedPath?.lowercase(Locale.ROOT)
                ?: runCatching { URI(url).path?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
            return host == "streamvsmov.com" ||
                host.endsWith(".streamvsmov.com") ||
                host == "streamvsmov.me" ||
                host.endsWith(".streamvsmov.me") ||
                URL_VIDEO_HASH_REGEX.containsMatchIn(path)
        }

        internal fun isEmbedPageUrl(url: String): Boolean {
            if (isVsmovBroadcastEmbedUrl(url)) return true
            val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
            return path.endsWith("/embed.php") ||
                path.contains("/embed/") ||
                path.contains("/player/") ||
                path.endsWith("/player")
        }

        private fun isDirectProgressiveVideoUrl(url: String): Boolean {
            val clean = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
            return clean.endsWith(".mp4") || clean.endsWith(".mkv") || clean.endsWith(".webm")
        }

        internal fun normalizeHttpCandidate(rawUrl: String?): String? {
            val trimmed = rawUrl?.trim()?.takeIf {
                it.isNotEmpty() &&
                    !it.equals("null", ignoreCase = true) &&
                    !it.equals("undefined", ignoreCase = true)
            } ?: return null
            val normalized = httpsify(trimmed)
            return normalized.takeIf {
                it.startsWith("http://", ignoreCase = true) ||
                    it.startsWith("https://", ignoreCase = true)
            }
        }

        internal fun resolveRelativeOrAbsoluteUrl(
            rawPath: String?,
            baseOrigin: String,
            referenceUrl: String? = null,
        ): String? {
            val trimmed = rawPath?.trim()?.takeIf {
                it.isNotEmpty() &&
                    !it.equals("null", ignoreCase = true) &&
                    !it.equals("undefined", ignoreCase = true)
            } ?: return null

            val clean = trimmed.replace("\\/", "/")
            if (clean.startsWith("http://", ignoreCase = true) || clean.startsWith("https://", ignoreCase = true)) {
                return clean
            }
            if (clean.startsWith("//")) {
                return httpsify(clean)
            }
            val originClean = baseOrigin.trim().trimEnd('/')
            if (clean.startsWith("/")) {
                return if (originClean.isNotEmpty()) "$originClean$clean" else null
            }
            referenceUrl?.toHttpUrlOrNull()?.resolve(clean)?.toString()?.let { return it }
            return if (originClean.isNotEmpty()) "$originClean/$clean" else null
        }

        /**
         * Parses VSMOV broadcast-player HTML (`playerOptions`, `baseUrl`, `videoHash`, `subtitles`)
         * into a verified stream target and sorted external subtitle list.
         */
        internal fun parseEmbedHtml(
            html: String,
            embedUrl: String,
            effectiveOrigin: String,
        ): ParsedEmbedPage? {
            if (html.isBlank()) return null

            val rawBaseUrl = BASE_URL_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
            val resolvedBaseOrigin = rawBaseUrl
                ?.let { normalizeHttpCandidate(it.replace("\\/", "/")) }
                ?.trimEnd('/')
                ?: effectiveOrigin.trimEnd('/')

            val videoHash = VIDEO_HASH_VAR_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
                ?: DATA_HASH_ATTR_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
                ?: URL_VIDEO_HASH_REGEX.find(embedUrl)?.groupValues?.getOrNull(1)?.trim()
                ?: ""

            val enableSigned = ENABLE_SIGNED_REGEX.find(html)?.groupValues?.getOrNull(1)
                ?.equals("true", ignoreCase = true) ?: false
            val rawSignedMaster = SIGNED_MASTER_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()
            val resolvedSignedMaster = resolveRelativeOrAbsoluteUrl(rawSignedMaster, resolvedBaseOrigin, embedUrl)

            val basicMasterUrl = if (videoHash.isNotEmpty() && resolvedBaseOrigin.isNotEmpty()) {
                "$resolvedBaseOrigin/stream/$videoHash/master.m3u8"
            } else {
                null
            }

            val primaryStreamUrl = when {
                enableSigned && !resolvedSignedMaster.isNullOrBlank() -> resolvedSignedMaster
                !basicMasterUrl.isNullOrBlank() -> basicMasterUrl
                !resolvedSignedMaster.isNullOrBlank() -> resolvedSignedMaster
                else -> {
                    // Only scan fallback window.videoSrc / inline .m3u8 regexes when both signed & basic master URLs are empty
                    WINDOW_VIDEO_SRC_REGEX.find(html)?.groupValues?.getOrNull(1)
                        ?.let { resolveRelativeOrAbsoluteUrl(it, resolvedBaseOrigin, embedUrl) }
                        ?.takeIf { it.isNotBlank() }
                        ?: INLINE_M3U8_REGEX.find(html)?.value
                            ?.let { normalizeHttpCandidate(it.replace("\\/", "/")) }
                            ?.takeIf { it.isNotBlank() }
                }
            } ?: return null

            val rawSubtitlesJson = extractBalancedJsonArray(html, SUBTITLES_KEY_REGEX)
            val parsedSubDtos: List<VSMOVSubtitleTrackDto> = if (!rawSubtitlesJson.isNullOrBlank()) {
                runCatching {
                    NguonCParser.mapper.readValue<List<VSMOVSubtitleTrackDto>>(rawSubtitlesJson)
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }

            val subtitles = normalizeSubtitleTracks(parsedSubDtos, resolvedBaseOrigin, embedUrl)
            val titleText = TITLE_TAG_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            val titleQualityHint = detectQualityFromTitleText(titleText)

            return ParsedEmbedPage(
                streamUrl = primaryStreamUrl,
                fallbackUnsignedUrl = basicMasterUrl,
                subtitles = subtitles,
                titleQualityHint = titleQualityHint,
            )
        }

        /**
         * Quote-aware bracket matcher extracting `[...]` JSON arrays from JS object literals
         * without breaking on brackets inside string values or arbitrary property ordering.
         */
        internal fun extractBalancedJsonArray(source: String, keyAndOpenBracketRegex: Regex): String? {
            val match = keyAndOpenBracketRegex.find(source) ?: return null
            val openBracketIdx = source.indexOf('[', match.range.first)
            if (openBracketIdx < 0) return null

            var depth = 0
            var inString = false
            var quoteChar = '"'
            var escaped = false

            for (i in openBracketIdx until source.length) {
                val c = source[i]
                if (escaped) {
                    escaped = false
                    continue
                }
                if (inString) {
                    if (c == '\\') {
                        escaped = true
                    } else if (c == quoteChar) {
                        inString = false
                    }
                    continue
                }
                when (c) {
                    '"', '\'' -> {
                        inString = true
                        quoteChar = c
                    }
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) {
                            return source.substring(openBracketIdx, i + 1)
                        }
                    }
                }
            }
            return null
        }

        /**
         * Maps raw subtitle track DTOs into deduplicated, language-labeled [ResolvedSubtitle] entries
         * sorted with Vietnamese (`Tiếng Việt`, priority 1) first while keeping all other languages.
         */
        internal fun normalizeSubtitleTracks(
            tracks: List<VSMOVSubtitleTrackDto>,
            baseOrigin: String,
            referenceUrl: String? = null,
        ): List<ResolvedSubtitle> {
            if (tracks.isEmpty()) return emptyList()
            val seenUrls = HashSet<String>(tracks.size * 2)
            val resolved = ArrayList<ResolvedSubtitle>(tracks.size)

            for (track in tracks) {
                val rawUrl = track.url ?: track.file ?: track.src ?: continue
                val absUrl = resolveRelativeOrAbsoluteUrl(rawUrl, baseOrigin, referenceUrl) ?: continue
                // Guard against accidentally treating video playlists/segments as subtitles
                val lowerPath = absUrl.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
                if (lowerPath.endsWith(".m3u8") ||
                    lowerPath.endsWith(".mp4") ||
                    lowerPath.endsWith(".ts") ||
                    lowerPath.endsWith(".mkv")
                ) {
                    continue
                }
                if (!seenUrls.add(absUrl.lowercase(Locale.ROOT))) continue

                val langSpec = resolveSubtitleLanguage(
                    code = track.code ?: track.lang ?: track.srclang,
                    name = track.label ?: track.name ?: track.filename,
                    urlPath = lowerPath,
                )
                resolved.add(
                    ResolvedSubtitle(
                        url = absUrl,
                        languageCode = (track.code ?: track.lang ?: track.srclang).orEmpty().trim().lowercase(Locale.ROOT),
                        displayLanguage = langSpec.displayName,
                        priority = langSpec.priority,
                    )
                )
            }

            return resolved.sortedBy { it.priority }
        }

        private fun resolveSubtitleLanguage(
            code: String?,
            name: String?,
            urlPath: String,
        ): LanguageSpec {
            val rawCode = code?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (rawCode.isNotEmpty()) {
                LANGUAGE_MAP[rawCode]?.let { return it }
                ISO_3_PREFIX_REGEX.find(rawCode)?.groupValues?.getOrNull(1)?.let { iso3 ->
                    LANGUAGE_MAP[iso3]?.let { return it }
                }
                ISO_2_PREFIX_REGEX.find(rawCode)?.groupValues?.getOrNull(1)?.let { iso2 ->
                    LANGUAGE_MAP[iso2]?.let { return it }
                }
            }

            val combined = "${name.orEmpty()} ${urlPath.substringAfterLast('/')}".trim()
            val lower = combined.lowercase(Locale.ROOT)
            return when {
                lower.contains("tiếng việt") || lower.contains("tieng viet") || lower.contains("vietsub") ||
                    lower.contains("vietnamese") || lower.startsWith("vie") || lower.contains("/vie_") ->
                    LanguageSpec("Tiếng Việt", 1)
                lower.contains("tiếng anh") || lower.contains("tieng anh") || lower.contains("english") ||
                    lower.startsWith("eng") || lower.contains("/eng_") ->
                    LanguageSpec("Tiếng Anh", 2)
                lower.contains("tiếng nhật") || lower.contains("japanese") || lower.startsWith("jpn") || lower.contains("/jpn_") ->
                    LanguageSpec("Tiếng Nhật", 3)
                lower.contains("tiếng hàn") || lower.contains("korean") || lower.startsWith("kor") || lower.contains("/kor_") ->
                    LanguageSpec("Tiếng Hàn", 4)
                lower.contains("tiếng trung") || lower.contains("chinese") || lower.startsWith("chi") || lower.startsWith("zho") ->
                    LanguageSpec("Tiếng Trung", 5)
                lower.contains("tiếng thái") || lower.contains("thai") || lower.startsWith("tha") ->
                    LanguageSpec("Tiếng Thái", 10)
                else -> {
                    val cleanCustom = name?.trim()?.takeIf {
                        it.isNotEmpty() && !AUTO_GENERATED_SUB_NAME_REGEX.matches(it)
                    } ?: rawCode.takeIf { it.isNotEmpty() }?.uppercase(Locale.ROOT) ?: "Phụ đề"
                    LanguageSpec(cleanCustom, 50)
                }
            }
        }

        private fun inferQualityFromServerOrHint(
            rawServerName: String,
            displayServerName: String,
            qualityHint: String?,
        ): Int {
            val combined = "$rawServerName $displayServerName".lowercase(Locale.ROOT)
            return when {
                combined.contains("4k") || combined.contains("2160") || combined.contains("uhd") -> Qualities.P2160.value
                combined.contains("2k") || combined.contains("1440") -> Qualities.P1440.value
                combined.contains("1080") || combined.contains("fhd") -> Qualities.P1080.value
                combined.contains("720") -> Qualities.P720.value
                else -> NguonCParser.parseQualityPixelValue(qualityHint)
            }
        }

        private fun detectQualityFromTitleText(titleText: String): Int? {
            if (titleText.isBlank()) return null
            val lower = titleText.lowercase(Locale.ROOT)
            return when {
                lower.contains("2160p") || lower.contains("4k") -> Qualities.P2160.value
                lower.contains("1440p") || lower.contains("2k") -> Qualities.P1440.value
                lower.contains("1080p") -> Qualities.P1080.value
                lower.contains("720p") -> Qualities.P720.value
                else -> null
            }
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

        internal fun formatVsmovServerLabel(rawServerName: String): String {
            val collapsed = collapseWhitespaceFast(rawServerName)
            if (collapsed.equals("4K", ignoreCase = true)) return "4K"
            return NguonCParser.normalizeServerDisplayName(collapsed)
        }

        private fun collapseWhitespaceFast(s: String): String {
            val len = s.length
            var start = 0
            while (start < len && s[start].isWhitespace()) start++
            var end = len
            while (end > start && s[end - 1].isWhitespace()) end--
            if (start >= end) return ""
            var needsCollapse = false
            var prevWs = false
            for (i in start until end) {
                val ws = s[i].isWhitespace()
                if (ws) {
                    if (s[i] != ' ' || prevWs) {
                        needsCollapse = true
                        break
                    }
                    prevWs = true
                } else {
                    prevWs = false
                }
            }
            if (!needsCollapse) return if (start == 0 && end == len) s else s.substring(start, end)
            val sb = StringBuilder(end - start)
            prevWs = false
            for (i in start until end) {
                val c = s[i]
                if (c.isWhitespace()) {
                    if (!prevWs) sb.append(' ')
                    prevWs = true
                } else {
                    sb.append(c)
                    prevWs = false
                }
            }
            return sb.toString()
        }
    }
}
