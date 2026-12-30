package com.lotusstream.sources.khophim

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.base64DecodeArray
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
import com.lotusstream.NguonCApi
import com.lotusstream.NguonCParser
import com.lotusstream.NguonCResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException
import java.io.StringReader
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * Cloudstream native [ExtractorApi] registration for KhoPhim's StreamHub embed host (`kp.streamhub.solutions`).
 */
open class KhoPhimStreamExtractor(
    private val resolver: KhoPhimResolver = KhoPhimResolver(),
) : ExtractorApi() {
    override val name: String = "KhoPhimStreamHub"
    override val mainUrl: String = KhoPhimConfig.DEFAULT_EMBED_ORIGIN
    override val requiresReferer: Boolean = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        resolver.resolveSingleEmbedOrDirectUrl(
            providerName = "KhoPhim",
            serverLabel = "Vietsub",
            embedUrl = url,
            playUrl = null,
            qualityHint = null,
            isCasting = false,
            subtitleCallback = subtitleCallback,
            callback = callback,
        )
    }
}

/**
 * Dedicated Embed & HLS Stream Resolver for KhoPhim (`https://kp.streamhub.solutions`).
 *
 * Implements the complete fresh-token playback pipeline:
 * 1. Receives `KhoPhimLinkPayload` (`rawMovieId` + episode/language mapping — zero stale cached `embed_url`).
 * 2. Calls `KhoPhimApi.getMovieEpisodes(rawMovieId)` to obtain fresh 5-minute signed `embed_url`s.
 * 3. Orders available episode sources so the user's selected audio tab (`preferredVideoSourceId` /
 *    `preferredLanguage`) is resolved first, followed by sibling audio tracks (`Lồng tiếng`, `Thuyết minh`, `Vietsub`).
 * 4. Inspects host:
 *    - Direct `.m3u8` / `.mp4` in `play_url` (if provided).
 *    - StreamHub (`*.streamhub.solutions/embed/{siteId}/{videoSourceId}?ts=...&sig=...`):
 *      - Fetches embed HTML with consistent `User-Agent` (StreamHub binds `"ua"` hash inside `embedToken` JWT)
 *        and `Referer: https://khophim.top/`.
 *      - If HTTP 401/403/410 indicates an expired 5-minute signature, refreshes `/episodes` once (`forceRefresh = true`).
 *      - Parses `window.__EMBED_DATA__` (`siteId`, `videoSourceId`, `embedToken`, `availability`).
 *      - Evaluates available tiers (`cdn` -> `clean` -> `b2` -> `m3u8` for ExoPlayer;
 *        `clean` -> `b2` -> `m3u8` with `&native=1` for Chromecast `isCasting = true`).
 *      - Decrypts `ENC1:<base64>` playlists using `SHA-256(embedToken)` repeating-key XOR.
 *      - Verifies real `#EXTM3U` content and registers in [KhoPhimStreamProxy] so `tier=cdn` PNG `tsXd`/`OBF1`
 *        segments unwrap cleanly into `video/mp2t` (`0x47` sync) while `tier=clean`/`b2` `.ts` segments stream direct!
 *    - Third-party embed hosts: delegates safely to Cloudstream's built-in [loadExtractor].
 * 5. Never emits raw HTML embed URLs as video streams, never caches expiring tokens across sessions,
 *    and never enters infinite retry loops.
 */
class KhoPhimResolver(
    private val siteUrl: String = KhoPhimConfig.DEFAULT_SITE_URL,
    private val customHttpTransport: HttpTransport? = null,
) {

    interface HttpTransport {
        suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): TransportResponse
        suspend fun probeFirstBytes(
            url: String,
            headers: Map<String, String>,
            maxBytes: Int,
            timeoutSec: Long,
        ): Pair<Int, ByteArray>? = null
    }

    data class TransportResponse(
        val code: Int,
        val body: String,
        val finalUrl: String = "",
    )

    sealed class EmbedFetchOutcome {
        data class Resolved(val stream: ResolvedKhoPhimStream) : EmbedFetchOutcome()
        data object SignatureExpired : EmbedFetchOutcome()
        data object Failed : EmbedFetchOutcome()
    }

    data class ResolvedKhoPhimStream(
        val playbackUrl: String,
        val directPlaylistUrl: String,
        val type: ExtractorLinkType,
        val tier: String,
        val referer: String,
        val headers: Map<String, String>,
        val detectedQuality: Int?,
        val subtitles: List<SubtitleFile>,
    )

    private val inFlightLock = Any()
    private val inFlightEmbeds = HashMap<String, FastHttpClient.CoalescedFlight<EmbedFetchOutcome>>()
    private val sourceConcurrencyGate = Semaphore(MAX_CONCURRENT_SOURCE_RESOLUTIONS)

    @Volatile
    private var resolveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun ensureResolveScope(): CoroutineScope {
        val current = resolveScope
        if (current.isActive) return current
        synchronized(inFlightLock) {
            val recheck = resolveScope
            if (recheck.isActive) return recheck
            return CoroutineScope(SupervisorJob() + Dispatchers.IO).also { resolveScope = it }
        }
    }

    fun close() {
        synchronized(inFlightLock) {
            inFlightEmbeds.clear()
            resolveScope.cancel()
        }
    }

    /**
     * Full `loadLinks()` execution: fetches fresh signed `embed_url`s for `payload.rawMovieId`,
     * resolves ONLY the user's selected/highest-priority episode source first (`preferredVideoSourceId` /
     * `preferredLanguage`), refreshes `/episodes` once if the 5-minute signature just expired, and lazily
     * falls back to sibling language tabs only when the selected source fails.
     */
    suspend fun resolvePayloadAndEmit(
        providerName: String,
        api: KhoPhimApi,
        payload: KhoPhimLinkPayload,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var refreshedAfterExpiry = false
        var forceRefresh = false
        val fallbackQuality = NguonCParser.parseQualityPixelValue(payload.qualityHint)
        val seenSubUrls = HashSet<String>()
        val seenLinkUrls = HashSet<String>()
        val usedLabels = HashMap<String, Int>()
        var emittedAnyLink = false

        val emitDistinctMovieLanguages = payload.isMovie &&
            payload.preferredVideoSourceId == null &&
            payload.preferredLanguage.isNullOrBlank()
        val emittedAudioKinds = if (emitDistinctMovieLanguages) HashSet<NguonCParser.AudioServerKind>(4) else null

        while (true) {
            val episodes = api.getMovieEpisodes(
                rawMovieId = payload.rawMovieId,
                forceRefresh = forceRefresh,
            ) ?: return emittedAnyLink

            if (episodes.isEmpty()) return emittedAnyLink

            val candidateSources = selectAndOrderEpisodeSources(episodes, payload)
            if (candidateSources.isEmpty()) return emittedAnyLink

            var shouldRetryWithFreshEpisodes = false

            for ((srcIdx, src) in candidateSources.withIndex()) {
                val srcKind = NguonCParser.classifyServerKind(src.languageName)
                if (emittedAudioKinds != null && emittedAnyLink && srcKind in emittedAudioKinds) {
                    continue
                }

                val attempt = sourceConcurrencyGate.withPermit {
                    resolveCandidateEpisodeSource(src, providerName, isCasting)
                }

                if (attempt.outcome is EmbedFetchOutcome.SignatureExpired && !refreshedAfterExpiry) {
                    // Refresh `/movies/{raw_movie_id}/episodes` immediately so the user's chosen tab
                    // is retried with a fresh signature before falling back to a different language tab.
                    refreshedAfterExpiry = true
                    forceRefresh = true
                    shouldRetryWithFreshEpisodes = true
                    break
                }

                val baseLabel = "$providerName - ${formatLanguageDisplayName(src.languageName)}"
                val count = (usedLabels[baseLabel] ?: 0) + 1
                usedLabels[baseLabel] = count
                val finalLabel = if (count == 1) baseLabel else "$baseLabel #$count"

                when (val outcome = attempt.outcome) {
                    is EmbedFetchOutcome.Resolved -> {
                        val stream = outcome.stream
                        for (sub in stream.subtitles) {
                            if (sub.url.isNotBlank() && seenSubUrls.add(sub.url)) {
                                subtitleCallback(sub)
                            }
                        }
                        if (stream.playbackUrl.isNotBlank() && seenLinkUrls.add(stream.playbackUrl)) {
                            emittedAnyLink = true
                            emittedAudioKinds?.add(srcKind)
                            callback(
                                newExtractorLink(
                                    source = finalLabel,
                                    name = finalLabel,
                                    url = stream.playbackUrl,
                                    type = stream.type,
                                ) {
                                    this.referer = stream.referer
                                    this.quality = stream.detectedQuality ?: fallbackQuality
                                    this.headers = stream.headers
                                }
                            )
                        }
                        if (emittedAnyLink) {
                            val hasMoreDistinctKinds = emittedAudioKinds != null &&
                                ((srcIdx + 1) until candidateSources.size).any { nextIdx ->
                                    NguonCParser.classifyServerKind(candidateSources[nextIdx].languageName) !in emittedAudioKinds
                                }
                            if (!hasMoreDistinctKinds) {
                                return true
                            }
                        }
                    }
                    else -> {
                        if (attempt.delegatedEmitted) {
                            for (sub in attempt.delegatedSubs) {
                                if (sub.url.isNotBlank() && seenSubUrls.add(sub.url)) {
                                    subtitleCallback(sub)
                                }
                            }
                            for (link in attempt.delegatedLinks) {
                                if (link.url.isNotBlank() && seenLinkUrls.add(link.url)) {
                                    emittedAnyLink = true
                                    emittedAudioKinds?.add(srcKind)
                                    callback(link)
                                }
                            }
                            if (emittedAnyLink) {
                                val hasMoreDistinctKinds = emittedAudioKinds != null &&
                                    ((srcIdx + 1) until candidateSources.size).any { nextIdx ->
                                        NguonCParser.classifyServerKind(candidateSources[nextIdx].languageName) !in emittedAudioKinds
                                    }
                                if (!hasMoreDistinctKinds) {
                                    return true
                                }
                            }
                        }
                    }
                }
            }

            if (shouldRetryWithFreshEpisodes) {
                continue
            }
            return emittedAnyLink
        }
    }

    private data class CandidateSourceAttempt(
        val outcome: EmbedFetchOutcome,
        val delegatedEmitted: Boolean,
        val delegatedSubs: List<SubtitleFile>,
        val delegatedLinks: List<ExtractorLink>,
    )

    private suspend fun resolveCandidateEpisodeSource(
        src: KhoPhimEpisodeSourceDto,
        providerName: String,
        isCasting: Boolean,
    ): CandidateSourceAttempt {
        val serverLabel = formatLanguageDisplayName(src.languageName)
        val playDirect = src.playUrl
        val embedUrl = normalizeHttpUrl(src.embedUrl)

        // 1. Direct play_url (.m3u8 / .mp4) if provided by API
        if (!playDirect.isNullOrBlank()) {
            val directNorm = normalizeHttpUrl(playDirect)
            if (directNorm != null && !isHtmlEmbedUrl(directNorm)) {
                val directOutcome = resolveDirectMediaUrl(directNorm, isCasting)
                if (directOutcome is EmbedFetchOutcome.Resolved) {
                    return CandidateSourceAttempt(directOutcome, false, emptyList(), emptyList())
                }
            }
        }

        if (embedUrl == null) {
            return CandidateSourceAttempt(EmbedFetchOutcome.Failed, false, emptyList(), emptyList())
        }

        // 2. StreamHub signed embed host (`*.streamhub.solutions/embed/...`)
        if (isStreamHubEmbedUrl(embedUrl)) {
            val outcome = resolveStreamHubEmbedCoalesced(embedUrl, isCasting)
            return CandidateSourceAttempt(outcome, false, emptyList(), emptyList())
        }

        // 3. Direct media file inside embed_url
        if (NguonCResolver.isDirectMediaFileUrl(embedUrl)) {
            val directOutcome = resolveDirectMediaUrl(embedUrl, isCasting)
            return CandidateSourceAttempt(directOutcome, false, emptyList(), emptyList())
        }

        // 4. Third-party embed host fallback via Cloudstream built-in extractors
        val localSubs = ArrayList<SubtitleFile>(2)
        val rawLinks = ArrayList<ExtractorLink>(2)
        val ok = try {
            if (customHttpTransport == null) {
                loadExtractor(
                    embedUrl,
                    "${siteUrl.trimEnd('/')}/",
                    { synchronized(localSubs) { localSubs.add(it) } },
                    { link -> synchronized(rawLinks) { rawLinks.add(link) } },
                )
            } else {
                false
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            logSafeError(e)
            false
        }
        val localLinks = rawLinks.map { link ->
            relabelExtractorLink(link, "$providerName - $serverLabel")
        }
        return CandidateSourceAttempt(
            outcome = EmbedFetchOutcome.Failed,
            delegatedEmitted = ok && localLinks.isNotEmpty(),
            delegatedSubs = localSubs,
            delegatedLinks = localLinks,
        )
    }

    /**
     * Direct entry point for [KhoPhimStreamExtractor] or standalone URL resolution tests.
     */
    suspend fun resolveSingleEmbedOrDirectUrl(
        providerName: String,
        serverLabel: String,
        embedUrl: String?,
        playUrl: String?,
        qualityHint: String?,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val fallbackQuality = NguonCParser.parseQualityPixelValue(qualityHint)
        val linkLabel = "$providerName - ${formatLanguageDisplayName(serverLabel)}"

        val directPlay = normalizeHttpUrl(playUrl)
        if (directPlay != null && !isHtmlEmbedUrl(directPlay)) {
            val outcome = resolveDirectMediaUrl(directPlay, isCasting)
            if (outcome is EmbedFetchOutcome.Resolved) {
                emitSingleResolvedStream(linkLabel, fallbackQuality, outcome.stream, subtitleCallback, callback)
                return true
            }
        }

        val normEmbed = normalizeHttpUrl(embedUrl) ?: return false
        if (isStreamHubEmbedUrl(normEmbed)) {
            val outcome = resolveStreamHubEmbedCoalesced(normEmbed, isCasting)
            if (outcome is EmbedFetchOutcome.Resolved) {
                emitSingleResolvedStream(linkLabel, fallbackQuality, outcome.stream, subtitleCallback, callback)
                return true
            }
            return false
        }

        if (NguonCResolver.isDirectMediaFileUrl(normEmbed)) {
            val outcome = resolveDirectMediaUrl(normEmbed, isCasting)
            if (outcome is EmbedFetchOutcome.Resolved) {
                emitSingleResolvedStream(linkLabel, fallbackQuality, outcome.stream, subtitleCallback, callback)
                return true
            }
            return false
        }

        return try {
            if (customHttpTransport == null) {
                loadExtractor(normEmbed, "${siteUrl.trimEnd('/')}/", subtitleCallback, callback)
            } else {
                false
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            logSafeError(e)
            false
        }
    }

    private suspend fun emitSingleResolvedStream(
        linkLabel: String,
        fallbackQuality: Int,
        stream: ResolvedKhoPhimStream,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        for (sub in stream.subtitles) {
            if (sub.url.isNotBlank()) subtitleCallback(sub)
        }
        callback(
            newExtractorLink(
                source = linkLabel,
                name = linkLabel,
                url = stream.playbackUrl,
                type = stream.type,
            ) {
                this.referer = stream.referer
                this.quality = stream.detectedQuality ?: fallbackQuality
                this.headers = stream.headers
            }
        )
    }

    private fun hasPlayableSource(ep: KhoPhimEpisodeDto): Boolean {
        return ep.sources.orEmpty().any { !it.embedUrl.isNullOrBlank() || !it.playUrl.isNullOrBlank() }
    }

    private fun isTrailerEpisode(ep: KhoPhimEpisodeDto): Boolean {
        val labelFolded = NguonCParser.foldVietnameseAscii(ep.episodeLabel)
        val slugFolded = NguonCParser.foldVietnameseAscii(ep.slug)
        return labelFolded.contains("trailer") || slugFolded.contains("trailer")
    }

    private fun selectAndOrderEpisodeSources(
        episodes: List<KhoPhimEpisodeDto>,
        payload: KhoPhimLinkPayload,
    ): List<KhoPhimEpisodeSourceDto> {
        val matchedEpisode: KhoPhimEpisodeDto? = if (payload.isMovie && episodes.size == 1) {
            episodes.first()
        } else {
            // Match strictly in specificity order: episodeId -> episodeSlug -> orderIndex -> episodeLabel
            (payload.episodeId?.let { id -> episodes.firstOrNull { it.id == id } })
                ?: (payload.episodeSlug?.trim()?.takeIf { it.isNotEmpty() }?.let { slug ->
                    episodes.firstOrNull { it.slug?.trim().equals(slug, ignoreCase = true) }
                })
                ?: (payload.episodeOrderIndex?.let { idx ->
                    episodes.firstOrNull { it.orderIndex == idx }
                })
                ?: (payload.episodeLabel?.trim()?.takeIf { it.isNotEmpty() }?.let { label ->
                    episodes.firstOrNull { it.episodeLabel?.trim().equals(label, ignoreCase = true) }
                })
                ?: if (payload.isMovie) {
                    episodes.firstOrNull { hasPlayableSource(it) && !isTrailerEpisode(it) }
                        ?: episodes.firstOrNull { hasPlayableSource(it) }
                        ?: episodes.firstOrNull()
                } else {
                    null
                }
        }

        val rawSources = matchedEpisode?.sources.orEmpty().filter { src ->
            !src.embedUrl.isNullOrBlank() || !src.playUrl.isNullOrBlank()
        }
        if (rawSources.isEmpty()) return emptyList()

        // Deduplicate by videoSourceId or normalized embedUrl while preserving selected source priority
        val prefVid = payload.preferredVideoSourceId
        val prefLangFolded = NguonCParser.foldVietnameseAscii(payload.preferredLanguage)

        val sorted = rawSources.withIndex().sortedWith(
            compareBy<IndexedValue<KhoPhimEpisodeSourceDto>> { (_, src) ->
                when {
                    prefVid != null && src.videoSourceId == prefVid -> -2
                    prefLangFolded.isNotEmpty() && NguonCParser.foldVietnameseAscii(src.languageName) == prefLangFolded -> -1
                    else -> NguonCParser.classifyServerKind(src.languageName).priority
                }
            }.thenBy { it.index }
        ).map { it.value }

        val seenKeys = HashSet<String>(sorted.size * 2)
        val unique = ArrayList<KhoPhimEpisodeSourceDto>(sorted.size)
        for (src in sorted) {
            val key = src.videoSourceId?.let { "vid:$it" }
                ?: "url:${src.embedUrl?.trim()?.lowercase(Locale.ROOT).orEmpty()}|${src.playUrl.orEmpty()}"
            if (seenKeys.add(key)) {
                unique.add(src)
            }
        }
        return unique
    }

    /**
     * Coalesces concurrent identical in-flight embed resolutions without caching expiring signed tokens across sessions.
     */
    private suspend fun resolveStreamHubEmbedCoalesced(
        embedUrl: String,
        isCasting: Boolean,
    ): EmbedFetchOutcome {
        val key = "$isCasting|$embedUrl"
        return FastHttpClient.awaitCoalescedFlight(
            key = key,
            lock = inFlightLock,
            map = inFlightEmbeds,
            scopeProvider = ::ensureResolveScope,
        ) {
            resolveStreamHubEmbedInternal(embedUrl, isCasting)
        }
    }

    private suspend fun resolveStreamHubEmbedInternal(
        embedUrl: String,
        isCasting: Boolean,
    ): EmbedFetchOutcome {
        val userAgent = NguonCApi.USER_AGENT
        val embedHeaders = mapOf(
            "User-Agent" to userAgent,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Referer" to "${siteUrl.trimEnd('/')}/",
        )

        val htmlResp = fetchWithSingleRetry(embedUrl, embedHeaders) ?: return EmbedFetchOutcome.Failed
        if (htmlResp.code == 401 || htmlResp.code == 403 || htmlResp.code == 410) {
            return EmbedFetchOutcome.SignatureExpired
        }
        if (htmlResp.code != 200 || htmlResp.body.isBlank()) {
            return EmbedFetchOutcome.Failed
        }

        val effectiveEmbedUrl = htmlResp.finalUrl.takeIf { NguonCResolver.isHttpUrl(it) } ?: embedUrl
        val embedOrigin = NguonCResolver.extractOrigin(effectiveEmbedUrl) ?: KhoPhimConfig.DEFAULT_EMBED_ORIGIN
        val html = htmlResp.body

        // 1. Parse `window.__EMBED_DATA__ = {...};` (zero regex backtracking) and lazily share at most 1 Jsoup DOM parse
        var cachedDom: Document? = null
        fun getOrParseDom(): Document? {
            cachedDom?.let { return it }
            return runCatching { Jsoup.parse(html, embedOrigin) }.getOrNull()?.also { cachedDom = it }
        }

        val embedData = extractEmbedDataFromHtml(html)
        val subtitles = extractSubtitlesFromHtmlAndData(html, embedData, embedOrigin, ::getOrParseDom)

        if (embedData != null &&
            embedData.siteId != null &&
            embedData.videoSourceId != null &&
            !embedData.embedToken.isNullOrBlank()
        ) {
            val tiersToTry = selectCandidateTiers(embedData.availability, isCasting)
            val encodedToken = KhoPhimApi.encodeQueryValue(embedData.embedToken)

            for (tier in tiersToTry) {
                val nativeParam = if (isCasting) "&native=1" else ""
                val streamUrl = "$embedOrigin/embed/${embedData.siteId}/${embedData.videoSourceId}/stream?tier=$tier$nativeParam&embed_token=$encodedToken"
                val playlistHeaders = mapOf(
                    "User-Agent" to userAgent,
                    "Accept" to "application/vnd.apple.mpegurl,application/x-mpegURL,text/plain,*/*",
                    "Referer" to effectiveEmbedUrl,
                    "Origin" to embedOrigin,
                )

                val plResp = fetchWithSingleRetry(streamUrl, playlistHeaders) ?: continue
                if (plResp.code == 401 || plResp.code == 403 || plResp.code == 410) {
                    continue
                }
                if (plResp.code != 200 || plResp.body.isBlank()) continue

                val decodedPlaylist = decodePlaylistBody(plResp.body, embedData.embedToken)
                    ?.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                    ?: continue

                if (!isValidPlayableHlsManifest(decodedPlaylist)) continue

                val effectivePlaylistUrl = plResp.finalUrl.takeIf { NguonCResolver.isHttpUrl(it) } ?: streamUrl
                // Only run the 16-byte first-segment magic probe for `tier=cdn` (where ibyteimg.com may
                // accidentally transcode PNG->JPEG and strip tsXd chunks); skip this extra RTT for clean/b2!
                if (tier.equals("cdn", ignoreCase = true) &&
                    !verifyFirstPlaylistSegmentHealthy(
                        manifest = decodedPlaylist,
                        basePlaylistUrl = effectivePlaylistUrl,
                        tier = tier,
                        referer = effectiveEmbedUrl,
                        origin = embedOrigin,
                        userAgent = userAgent,
                        embedToken = embedData.embedToken,
                    )
                ) {
                    continue
                }
                val detectedQuality = detectHighestResolutionQuality(decodedPlaylist)

                val playbackUrl = if (isCasting) {
                    // Chromecast requires direct HTTPS #EXTM3U (`&native=1` on clean/b2/m3u8 tiers)
                    if (!plResp.body.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("#EXTM3U", ignoreCase = true)) {
                        // Upstream returned ENC1: even with native=1; try next native-compatible tier
                        continue
                    }
                    effectivePlaylistUrl
                } else {
                    // Proxy disguised PNG segments (`tier=cdn`) while leaving clean `.ts` (`tier=clean`/`b2`) direct on CDN
                    val isCdnPngTier = tier.equals("cdn", ignoreCase = true)
                    KhoPhimStreamProxy.registerPlaylist(
                        rawM3u8 = decodedPlaylist,
                        basePlaylistUrl = effectivePlaylistUrl,
                        referer = effectiveEmbedUrl,
                        userAgent = userAgent,
                        adFilterEnabled = tier.equals("m3u8", ignoreCase = true),
                        proxyDisguisedSegmentsOnly = !isCdnPngTier,
                    )
                }

                return EmbedFetchOutcome.Resolved(
                    ResolvedKhoPhimStream(
                        playbackUrl = playbackUrl,
                        directPlaylistUrl = effectivePlaylistUrl,
                        type = ExtractorLinkType.M3U8,
                        tier = tier,
                        referer = effectiveEmbedUrl,
                        headers = mapOf(
                            "User-Agent" to userAgent,
                            "Origin" to embedOrigin,
                        ),
                        detectedQuality = detectedQuality,
                        subtitles = subtitles,
                    )
                )
            }
        }

        // 2. Fallback: Check for nested `<iframe src="...">` or direct `<video>/<source src="...m3u8|.mp4">` in HTML
        val nestedUrl = extractFallbackMediaOrIframeFromHtml(html, embedOrigin, ::getOrParseDom)
        if (nestedUrl != null && !nestedUrl.equals(effectiveEmbedUrl, ignoreCase = true)) {
            if (!isHtmlEmbedUrl(nestedUrl)) {
                return resolveDirectMediaUrl(nestedUrl, isCasting, refererOverride = effectiveEmbedUrl, extraSubtitles = subtitles)
            }
        }

        return EmbedFetchOutcome.Failed
    }

    internal suspend fun verifyFirstPlaylistSegmentHealthy(
        manifest: String,
        basePlaylistUrl: String,
        tier: String,
        referer: String,
        origin: String,
        userAgent: String,
        embedToken: String? = null,
    ): Boolean {
        var expectVariantUri = false
        var firstRef: String? = null
        var firstRefIsVariant = false
        var hasSegmentEncryption = false

        for (rawLine in manifest.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                    expectVariantUri = true
                } else if (line.startsWith("#EXT-X-KEY", ignoreCase = true) &&
                    !line.contains("METHOD=NONE", ignoreCase = true)
                ) {
                    hasSegmentEncryption = true
                }
                continue
            }
            firstRef = line
            firstRefIsVariant = expectVariantUri
            break
        }
        val ref = firstRef ?: return false

        val resolvedFirst = resolveManifestUri(basePlaylistUrl, ref)
        val cleanLower = resolvedFirst.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        // Nested variant .m3u8 master manifest (including extensionless #EXT-X-STREAM-INF variants or ENC1:-encoded sub-playlists)
        if (firstRefIsVariant || cleanLower.endsWith(".m3u8") || cleanLower.endsWith(".m3u")) {
            val subResp = fetchWithSingleRetry(
                resolvedFirst,
                mapOf(
                    "User-Agent" to userAgent,
                    "Accept" to "application/vnd.apple.mpegurl,application/x-mpegURL,*/*",
                    "Referer" to referer,
                ),
            ) ?: return false
            if (subResp.code != 200 || subResp.body.isBlank()) return false
            val subDecoded = (if (!embedToken.isNullOrBlank()) {
                decodePlaylistBody(subResp.body, embedToken)
            } else {
                subResp.body
            })?.trimStart('\uFEFF', ' ', '\t', '\r', '\n').orEmpty()
            return isValidPlayableHlsManifest(subDecoded)
        }

        val isThirdPartyImageCdn = resolvedFirst.contains("ibyteimg.com", ignoreCase = true) ||
            resolvedFirst.contains("tiktokcdn", ignoreCase = true)
        val probeHeaders = buildMap {
            put("User-Agent", userAgent)
            put("Accept", "*/*")
            if (!isThirdPartyImageCdn) {
                put("Referer", referer)
                put("Origin", origin)
            }
        }

        val probeResult: Pair<Int, ByteArray> = if (customHttpTransport != null) {
            // Synthetic unit tests without probeFirstBytes return null -> treat synthetic segment URL as valid
            customHttpTransport.probeFirstBytes(resolvedFirst, probeHeaders, 16, 8L) ?: return true
        } else {
            KhoPhimStreamProxy.probeSegmentHeaderBytes(resolvedFirst, probeHeaders, 16, 8L) ?: return false
        }

        val (statusCode, magic) = probeResult
        if (statusCode != 200 && statusCode != 206) return false
        if (magic.size < 4) return false

        val b0 = magic[0].toInt() and 0xFF
        val b1 = magic[1].toInt() and 0xFF
        val b2 = magic[2].toInt() and 0xFF
        val b3 = magic[3].toInt() and 0xFF

        // Reject JPEG (`FF D8 FF` — e.g. ibyteimg.com recompressed PNG that stripped the tsXd video chunk),
        // GIF (`GIF8`), WebP (`RIFF`), or HTML (`<!`, `<h`)
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return false
        if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return false
        if (b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46) return false
        if (b0 == '<'.code) return false

        // Valid PNG wrapper (`89 50 4E 47`) for tier=cdn
        val isPng = b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47
        if (isPng) return !tier.equals("clean", ignoreCase = true)

        // AES-128 / SAMPLE-AES encrypted segments start with pseudo-random 16-byte ciphertext blocks (not 0x47)
        if (hasSegmentEncryption) return true

        // Valid MPEG-TS (`0x47`) or fMP4 (`ftyp` / `styp` at bytes 4..7)
        if (b0 == 0x47) return true
        if (magic.size >= 8) {
            val box = String(magic, 4, 4, StandardCharsets.US_ASCII)
            if (box == "ftyp" || box == "styp" || box == "moof") return true
        }
        return false
    }

    private fun resolveManifestUri(baseUrl: String, ref: String): String {
        if (ref.startsWith("http://", ignoreCase = true) || ref.startsWith("https://", ignoreCase = true)) {
            return ref
        }
        if (ref.startsWith("//")) {
            val scheme = baseUrl.substringBefore("://", "https")
            return "$scheme:$ref"
        }
        baseUrl.toHttpUrlOrNull()?.resolve(ref)?.toString()?.let { return it }
        return runCatching { URI(baseUrl).resolve(ref).toString() }.getOrDefault(ref)
    }

    private suspend fun resolveDirectMediaUrl(
        mediaUrl: String,
        isCasting: Boolean,
        refererOverride: String? = null,
        extraSubtitles: List<SubtitleFile> = emptyList(),
    ): EmbedFetchOutcome {
        val origin = NguonCResolver.extractOrigin(mediaUrl) ?: siteUrl.trimEnd('/')
        val referer = refererOverride ?: "${siteUrl.trimEnd('/')}/"
        val userAgent = NguonCApi.USER_AGENT

        if (isDirectProgressiveVideoUrl(mediaUrl)) {
            return EmbedFetchOutcome.Resolved(
                ResolvedKhoPhimStream(
                    playbackUrl = mediaUrl,
                    directPlaylistUrl = mediaUrl,
                    type = ExtractorLinkType.VIDEO,
                    tier = "direct",
                    referer = referer,
                    headers = mapOf(
                        "User-Agent" to userAgent,
                        "Origin" to origin,
                    ),
                    detectedQuality = null,
                    subtitles = extraSubtitles,
                )
            )
        }

        val headers = mapOf(
            "User-Agent" to userAgent,
            "Accept" to "application/vnd.apple.mpegurl,application/x-mpegURL,*/*",
            "Referer" to referer,
        )
        val resp = fetchWithSingleRetry(mediaUrl, headers) ?: return EmbedFetchOutcome.Failed
        if (resp.code == 401 || resp.code == 403 || resp.code == 410) return EmbedFetchOutcome.SignatureExpired
        if (resp.code != 200 || resp.body.isBlank()) return EmbedFetchOutcome.Failed

        val trimmed = resp.body.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (!isValidPlayableHlsManifest(trimmed)) return EmbedFetchOutcome.Failed

        val effectiveUrl = resp.finalUrl.takeIf { NguonCResolver.isHttpUrl(it) } ?: mediaUrl
        val effectiveOrigin = NguonCResolver.extractOrigin(effectiveUrl) ?: origin
        val detectedQuality = detectHighestResolutionQuality(trimmed)

        val playbackUrl = if (isCasting) {
            effectiveUrl
        } else {
            KhoPhimStreamProxy.registerPlaylist(
                rawM3u8 = trimmed,
                basePlaylistUrl = effectiveUrl,
                referer = "$effectiveOrigin/",
                userAgent = userAgent,
                adFilterEnabled = true,
                proxyDisguisedSegmentsOnly = true,
            )
        }

        return EmbedFetchOutcome.Resolved(
            ResolvedKhoPhimStream(
                playbackUrl = playbackUrl,
                directPlaylistUrl = effectiveUrl,
                type = ExtractorLinkType.M3U8,
                tier = "direct_hls",
                referer = "$effectiveOrigin/",
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Origin" to effectiveOrigin,
                ),
                detectedQuality = detectedQuality,
                subtitles = extraSubtitles,
            )
        )
    }

    private suspend fun fetchWithSingleRetry(
        url: String,
        headers: Map<String, String>,
    ): TransportResponse? {
        var attempt = 0
        while (attempt < MAX_HTTP_ATTEMPTS) {
            attempt++
            try {
                val resp = httpGet(url, headers, RESOLVE_TIMEOUT_SECONDS)
                when (resp.code) {
                    200, 401, 403, 410 -> return resp
                    400, 404, 422, 429 -> return null
                    500, 502, 503, 504 -> {
                        if (attempt < MAX_HTTP_ATTEMPTS) delay(RETRY_DELAY_MS)
                    }
                    else -> return null
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: IOException) {
                if (attempt < MAX_HTTP_ATTEMPTS) delay(RETRY_DELAY_MS)
            } catch (e: Exception) {
                logSafeError(e)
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

    private suspend fun relabelExtractorLink(link: ExtractorLink, label: String): ExtractorLink {
        return newExtractorLink(
            source = label,
            name = label,
            url = link.url,
            type = link.type,
        ) {
            this.referer = link.referer
            this.quality = link.quality
            this.headers = link.headers
            this.extractorData = link.extractorData
        }
    }

    private fun logSafeError(t: Throwable) {
        val redacted = KhoPhimConfig.redactSecrets(t.message)
        logError(RuntimeException("${t.javaClass.simpleName}: $redacted"))
    }

    companion object {
        private const val RESOLVE_TIMEOUT_SECONDS = 15L
        private const val MAX_HTTP_ATTEMPTS = 2
        private const val RETRY_DELAY_MS = 350L
        private const val MAX_CONCURRENT_SOURCE_RESOLUTIONS = 3
        private const val ENC1_PREFIX = "ENC1:"
        private const val EMBED_DATA_MARKER = "window.__EMBED_DATA__"

        private val STREAM_RESOLUTION_REGEX = Regex("""RESOLUTION=\s*(\d+)\s*x\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val STREAMHUB_EMBED_PATH_REGEX = Regex("""^/embed/\d+/\d+""", RegexOption.IGNORE_CASE)

        internal fun isStreamHubEmbedUrl(url: String?): Boolean {
            if (url.isNullOrBlank()) return false
            val httpUrl = url.toHttpUrlOrNull()
            val host = httpUrl?.host?.lowercase(Locale.ROOT)
                ?: runCatching { URI(url).host?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
            val path = httpUrl?.encodedPath
                ?: runCatching { URI(url).path }.getOrNull().orEmpty()
            return host.endsWith("streamhub.solutions") || STREAMHUB_EMBED_PATH_REGEX.containsMatchIn(path)
        }

        internal fun isHtmlEmbedUrl(url: String): Boolean {
            if (isStreamHubEmbedUrl(url)) return true
            val clean = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
            return clean.contains("/embed/") || clean.endsWith("/embed") || clean.endsWith("/embed.php")
        }

        internal fun isDirectProgressiveVideoUrl(url: String): Boolean {
            val clean = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
            return clean.endsWith(".mp4") || clean.endsWith(".mkv") || clean.endsWith(".webm")
        }

        internal fun extractEmbedDataFromHtml(html: String): KhoPhimEmbedDataDto? {
            var searchFrom = 0
            while (searchFrom < html.length) {
                val markerIdx = html.indexOf(EMBED_DATA_MARKER, searchFrom)
                if (markerIdx < 0) return null
                var pos = markerIdx + EMBED_DATA_MARKER.length
                while (pos < html.length && html[pos].isWhitespace()) pos++
                if (pos >= html.length || html[pos] != '=') {
                    searchFrom = pos
                    continue
                }
                pos++
                while (pos < html.length && html[pos].isWhitespace()) pos++
                if (pos >= html.length || html[pos] != '{') {
                    searchFrom = pos
                    continue
                }
                // Stream directly from the opening '{' via Jackson's quote-aware JsonParser:
                // stops cleanly at the matching '}' without O(N^2) regex backtracking or truncation on "};" inside strings.
                return runCatching {
                    StringReader(html.substring(pos)).use { reader ->
                        NguonCParser.mapper.factory.createParser(reader).use { parser ->
                            NguonCParser.mapper.readValue(parser, KhoPhimEmbedDataDto::class.java)
                        }
                    }
                }.getOrNull()
            }
            return null
        }

        /**
         * Selects StreamHub playback tiers in reliability order for Cloudstream Android / Android TV:
         * - Native `.ts` tiers (`"clean"`, `"b2"`) are prioritized first because segments stream directly
         *   over HTTPS/HTTP2 (`0x47` MPEG-TS) without risk of mid-movie ByteDance `ibyteimg.com` PNG->JPEG
         *   transcoding stripping `tsXd` chunks.
         * - `"cdn"` (`ibyteimg.com` PNG `tsXd`/`OBF1` unwrapped via [KhoPhimStreamProxy]) and `"m3u8"`
         *   serve as verified fallbacks when `"clean"` / `"b2"` are unavailable (except when `isCasting = true`,
         *   where Chromecast requires direct HTTPS `.ts` streams without `127.0.0.1` proxy).
         */
        internal fun selectCandidateTiers(
            availability: KhoPhimEmbedAvailabilityDto?,
            isCasting: Boolean,
        ): List<String> {
            val order = if (isCasting) {
                listOf("clean", "b2", "m3u8")
            } else {
                listOf("clean", "b2", "cdn", "m3u8")
            }
            if (availability == null) return order

            val filtered = order.filter { tier ->
                when (tier) {
                    "cdn" -> availability.hasCdn != false
                    "clean" -> availability.hasClean != false
                    "b2" -> availability.hasB2 != false
                    "m3u8" -> availability.hasM3u8 != false
                    else -> true
                }
            }
            return filtered.ifEmpty { order }
        }

        /**
         * Decrypts StreamHub `ENC1:<base64>` playlist strings using `SHA-256(embedToken)` repeating-key XOR.
         * Passes plain `#EXTM3U` strings through untouched.
         */
        internal fun decodePlaylistBody(rawBody: String, embedToken: String): String? {
            val trimmed = rawBody.trim()
            if (trimmed.isEmpty()) return null
            if (!trimmed.startsWith(ENC1_PREFIX)) return trimmed

            val b64Payload = trimmed.substring(ENC1_PREFIX.length).trim()
            if (b64Payload.isEmpty()) return null

            return try {
                val cipherBytes = base64DecodeArray(b64Payload)
                if (cipherBytes.isEmpty()) return null
                val keyBytes = MessageDigest.getInstance("SHA-256")
                    .digest(embedToken.toByteArray(StandardCharsets.UTF_8))
                val keyLen = keyBytes.size
                // In-place XOR on cipherBytes avoids allocating a second full playlist byte[]
                for (i in cipherBytes.indices) {
                    cipherBytes[i] = (cipherBytes[i].toInt() xor keyBytes[i % keyLen].toInt()).toByte()
                }
                String(cipherBytes, StandardCharsets.UTF_8)
            } catch (_: Exception) {
                null
            }
        }

        internal fun isValidPlayableHlsManifest(manifest: String): Boolean {
            if (!manifest.startsWith("#EXTM3U", ignoreCase = true)) return false
            var hasMediaOrVariant = false
            for (line in manifest.lineSequence()) {
                val t = line.trim()
                if (t.isEmpty()) continue
                if (t.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                    hasMediaOrVariant = true
                    break
                }
                if (!t.startsWith("#")) {
                    hasMediaOrVariant = true
                    break
                }
            }
            return hasMediaOrVariant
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

        internal fun formatLanguageDisplayName(rawLanguage: String?): String {
            val cleaned = rawLanguage?.trim()?.takeIf { it.isNotEmpty() } ?: return "Phụ Đề"
            return NguonCParser.normalizeServerDisplayName(cleaned)
        }

        private suspend fun extractSubtitlesFromHtmlAndData(
            html: String,
            embedData: KhoPhimEmbedDataDto?,
            baseOrigin: String,
            domProvider: (() -> Document?)? = null,
        ): List<SubtitleFile> {
            val result = ArrayList<SubtitleFile>(4)
            val seen = HashSet<String>()

            for (tracks in arrayOf(embedData?.subtitles, embedData?.tracks)) {
                if (tracks.isNullOrEmpty()) continue
                for (t in tracks) {
                    if (t.kind != null &&
                        !t.kind.equals("subtitles", ignoreCase = true) &&
                        !t.kind.equals("captions", ignoreCase = true)
                    ) {
                        continue
                    }
                    val u = normalizeHttpUrl(t.url ?: t.file ?: t.src, baseOrigin) ?: continue
                    if (seen.add(u)) {
                        val label = t.label?.trim()?.takeIf { it.isNotEmpty() }
                            ?: t.name?.trim()?.takeIf { it.isNotEmpty() }
                            ?: t.lang?.trim()?.takeIf { it.isNotEmpty() }
                            ?: "Tiếng Việt"
                        result.add(newSubtitleFile(label, u))
                    }
                }
            }

            if (html.contains("<track", ignoreCase = true)) {
                runCatching {
                    val doc = domProvider?.invoke() ?: Jsoup.parse(html, baseOrigin)
                    for (trackEl in doc.select("track[src]")) {
                        val kind = trackEl.attr("kind").trim()
                        if (kind.isNotEmpty() &&
                            !kind.equals("subtitles", ignoreCase = true) &&
                            !kind.equals("captions", ignoreCase = true)
                        ) {
                            continue
                        }
                        val u = normalizeHttpUrl(trackEl.attr("src"), baseOrigin) ?: continue
                        if (seen.add(u)) {
                            val label = trackEl.attr("label").trim().takeIf { it.isNotEmpty() }
                                ?: trackEl.attr("srclang").trim().takeIf { it.isNotEmpty() }
                                ?: "Tiếng Việt"
                            result.add(newSubtitleFile(label, u))
                        }
                    }
                }
            }
            return result
        }

        private fun extractFallbackMediaOrIframeFromHtml(
            html: String,
            baseOrigin: String,
            domProvider: (() -> Document?)? = null,
        ): String? {
            if (!html.contains("<iframe", ignoreCase = true) &&
                !html.contains("<source", ignoreCase = true) &&
                !html.contains("<video", ignoreCase = true)
            ) {
                return null
            }
            return runCatching {
                val doc = domProvider?.invoke() ?: Jsoup.parse(html, baseOrigin)
                doc.select("video source[src], video[src], iframe[src]")
                    .firstNotNullOfOrNull { el -> normalizeHttpUrl(el.attr("src"), baseOrigin) }
            }.getOrNull()
        }

        internal fun normalizeHttpUrl(raw: String?, baseOrigin: String = KhoPhimConfig.DEFAULT_SITE_URL): String? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (trimmed.equals("null", ignoreCase = true) ||
                trimmed.equals("undefined", ignoreCase = true) ||
                trimmed.startsWith("javascript:", ignoreCase = true) ||
                trimmed.startsWith("data:", ignoreCase = true)
            ) {
                return null
            }
            if (trimmed.startsWith("/")) {
                return "${baseOrigin.trimEnd('/')}$trimmed"
            }
            val fixed = httpsify(trimmed)
            return fixed.takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
        }
    }
}
