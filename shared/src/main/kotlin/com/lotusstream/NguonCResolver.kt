package com.lotusstream

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.base64DecodeArray
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getAndUnpack
import com.lagradost.cloudstream3.utils.getPacked
import com.lagradost.cloudstream3.utils.httpsify
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cloudstream native [ExtractorApi] registration for StreamC (`*.streamc.xyz`) embed hosts.
 * Enables `loadExtractor()` compatibility across Cloudstream's extractor pipeline.
 */
open class StreamCExtractor(
    private val resolver: NguonCResolver = NguonCResolver(),
) : ExtractorApi() {
    override val name: String = "StreamC"
    override val mainUrl: String = "https://embed.streamc.xyz"
    override val requiresReferer: Boolean = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val movieSlug = NguonCParser.extractSlug(referer).orEmpty()
        val resolved = resolver.resolveStreamCEmbed(url, movieSlug) ?: return
        resolved.subtitles.forEach { (langLabel, subUrl) ->
            subtitleCallback.invoke(newSubtitleFile(langLabel, subUrl))
        }
        callback.invoke(
            newExtractorLink(
                source = name,
                name = name,
                url = resolved.url,
                type = resolved.type,
            ) {
                this.referer = resolved.referer
                this.quality = Qualities.P1080.value
                this.headers = resolved.headers
            }
        )
    }
}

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
 *    - Extracts any external subtitle tracks included in the bootstrap response.
 * 3. StreamC Legacy HTML & Redirect Fallback:
 *    - Follows redirects across StreamC mirror domains and retries bootstrap on the redirected host.
 *    - Parses `<script id="stream-bootstrap">` in case the bootstrap API endpoint differs from the embed URL.
 *    - Parses legacy `data-obf` Base64 JSON (`sUb`, `hD`) and `#ENC-AESGCM` playlist encryption.
 *    - Unpacks Dean Edwards packed JS via Cloudstream's [getPacked]/[getAndUnpack] or extracts inline `.m3u8` URLs.
 * 4. Built-in Cloudstream [loadExtractor] for third-party embed hosts (Okru, Dood, Filemoon, etc.).
 *
 * Guarantees:
 * - NEVER emits an HTML `embed.php` URL as a fake `ExtractorLink`.
 * - NEVER caches resolved stream URLs across playback sessions (tokens expire in 3600s),
 *   while coalescing concurrent identical in-flight calls so duplicate probes never double-fetch.
 * - Bounded timeouts and zero infinite retries.
 */
class NguonCResolver(
    private val siteUrl: String = NguonCApi.DEFAULT_SITE_URL,
    @Suppress("UNUSED_PARAMETER")
    tempDirProvider: () -> File = { File(System.getProperty("java.io.tmpdir") ?: ".") },
    private val customHttpTransport: HttpTransport? = null,
) {
    interface HttpTransport {
        suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): TransportResponse
        suspend fun postJson(url: String, jsonBody: String, headers: Map<String, String>, timeoutSec: Long): TransportResponse
    }

    data class TransportResponse(
        val code: Int,
        val body: String,
        val finalUrl: String = "",
    ) {
        constructor(code: Int, body: String) : this(code, body, "")
    }

    data class ResolvedStream(
        val url: String,
        val type: ExtractorLinkType,
        val referer: String,
        val headers: Map<String, String>,
        val subtitles: List<Pair<String, String>> = emptyList(),
    )

    private val inFlightLock = Any()
    private val inFlightEmbeds = HashMap<String, FastHttpClient.CoalescedFlight<ResolvedStream?>>()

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

    suspend fun resolveSourceAndEmit(
        providerName: String,
        movieSlug: String,
        qualityHint: String?,
        source: FilmServerSource,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        isCasting: Boolean = false,
    ): Boolean {
        val qualityValue = NguonCParser.parseQualityPixelValue(qualityHint)
        val linkLabel = "$providerName - ${NguonCParser.normalizeServerDisplayName(source.serverName)}"
        var emitted = false

        // 1. Direct m3u8 stream if present in API response
        val directM3u8 = normalizeCandidateUrl(source.m3u8)
        if (directM3u8 != null && !isEmbedHtmlUrl(directM3u8)) {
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

        // 2. Embed URL resolution (skip if identical to already-emitted directM3u8)
        val embedUrl = normalizeCandidateUrl(source.embed) ?: return emitted
        if (directM3u8 != null && embedUrl.equals(directM3u8, ignoreCase = true)) {
            return emitted
        }

        // Case A: Embed field itself is already a direct .m3u8 / .mp4 / .mkv file
        if (isDirectMediaFileUrl(embedUrl)) {
            val mediaOrigin = extractOrigin(embedUrl) ?: siteUrl
            callback.invoke(
                newExtractorLink(
                    source = linkLabel,
                    name = linkLabel,
                    url = embedUrl,
                    type = inferDirectType(embedUrl),
                ) {
                    this.referer = "$siteUrl/"
                    this.quality = qualityValue
                    this.headers = mapOf(
                        "User-Agent" to NguonCApi.USER_AGENT,
                        "Origin" to mediaOrigin,
                    )
                }
            )
            return true
        }

        // Case B: StreamC host (`*.streamc.xyz` or `/embed.php?hash=...`)
        if (isStreamCEmbed(embedUrl)) {
            val resolved = resolveStreamCEmbed(embedUrl, movieSlug, isCasting)
            if (resolved != null) {
                emitResolvedStream(linkLabel, qualityValue, resolved, subtitleCallback, callback)
                return true
            }
            return emitted
        }

        // Case C: Non-StreamC third-party embed hosts -> delegate to Cloudstream built-in extractors
        // and fallback to generic HTML m3u8/bootstrap inspection if unknown to Cloudstream.
        val extractedByBuiltIn = try {
            if (customHttpTransport == null) {
                loadExtractor(embedUrl, "$siteUrl/", subtitleCallback, callback)
            } else {
                false
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            logError(e)
            false
        }

        if (extractedByBuiltIn) {
            return true
        }

        val fallbackResolved = resolveStreamCEmbed(embedUrl, movieSlug, isCasting)
        if (fallbackResolved != null) {
            emitResolvedStream(linkLabel, qualityValue, fallbackResolved, subtitleCallback, callback)
            return true
        }

        return emitted
    }

    /**
     * Emits a zero-HTTP lazy loopback HLS link for a secondary distinct-language StreamC/HLS source
     * on multi-audio single movies (`!isCasting`), deferring StreamC bootstrap + AES-GCM playlist
     * decryption until the user explicitly selects that audio track in ExoPlayer.
     */
    suspend fun emitLazyStreamCSourceIfEligible(
        providerName: String,
        movieSlug: String,
        qualityHint: String?,
        source: FilmServerSource,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = emitLazyAudioSourcesIfEligible(
        providerName = providerName,
        movieSlug = movieSlug,
        qualityHint = qualityHint,
        sources = listOf(source),
        callback = callback,
    )

    /**
     * Emits a single zero-HTTP lazy loopback link representing a secondary audio language group
     * (`Lồng Tiếng` / `Thuyết Minh` / `Phụ Đề`), preserving backup servers of that same language
     * for automatic on-demand failover if the user selects that audio track in the player.
     */
    suspend fun emitLazyAudioSourcesIfEligible(
        providerName: String,
        movieSlug: String,
        qualityHint: String?,
        sources: List<FilmServerSource>,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val playableCandidates = sources.filter(::hasLazyPlayableCandidate)
        if (playableCandidates.isEmpty()) return false

        val primaryCandidate = playableCandidates.first()
        val qualityValue = NguonCParser.parseQualityPixelValue(qualityHint)
        val linkLabel = "$providerName - ${NguonCParser.normalizeServerDisplayName(primaryCandidate.serverName)}"

        // Zero-HTTP direct progressive video (.mp4 / .mkv) fast path when no HLS proxy is needed
        if (playableCandidates.size == 1) {
            val directM3u8 = normalizeCandidateUrl(primaryCandidate.m3u8)?.takeIf { !isEmbedHtmlUrl(it) }
            val embedUrl = normalizeCandidateUrl(primaryCandidate.embed)
            val singleDirectVideo = when {
                directM3u8 != null && inferDirectType(directM3u8) == ExtractorLinkType.VIDEO -> directM3u8 to (extractOrigin(directM3u8) ?: siteUrl)
                directM3u8 == null && embedUrl != null && isDirectMediaFileUrl(embedUrl) && inferDirectType(embedUrl) == ExtractorLinkType.VIDEO -> embedUrl to siteUrl
                else -> null
            }
            if (singleDirectVideo != null) {
                val (videoUrl, refBase) = singleDirectVideo
                val mediaOrigin = extractOrigin(videoUrl) ?: siteUrl
                callback.invoke(
                    newExtractorLink(
                        source = linkLabel,
                        name = linkLabel,
                        url = videoUrl,
                        type = ExtractorLinkType.VIDEO,
                    ) {
                        this.referer = "$refBase/"
                        this.quality = qualityValue
                        this.headers = mapOf(
                            "User-Agent" to NguonCApi.USER_AGENT,
                            "Origin" to mediaOrigin,
                        )
                    }
                )
                return true
            }
        }

        val movieReferrer = if (movieSlug.isNotBlank()) "$siteUrl/phim/$movieSlug" else "$siteUrl/"
        val dedupSignature = playableCandidates.joinToString("||") { cand ->
            "${cand.m3u8?.trim().orEmpty()}|${cand.embed?.trim().orEmpty()}"
        }
        val lazyUrl = LocalHlsProxy.registerLazyDelegateResolved(
            dedupKey = "$movieSlug|$dedupSignature",
            referer = movieReferrer,
            userAgent = NguonCApi.USER_AGENT,
        ) {
            runBlocking {
                resolveLazyAudioGroupForProxy(playableCandidates, movieSlug)
            }
        }
        callback.invoke(
            newExtractorLink(
                source = linkLabel,
                name = linkLabel,
                url = lazyUrl,
                type = ExtractorLinkType.M3U8,
            ) {
                this.referer = ""
                this.quality = qualityValue
                this.headers = emptyMap()
            }
        )
        return true
    }

    private fun hasLazyPlayableCandidate(source: FilmServerSource): Boolean {
        val directM3u8 = normalizeCandidateUrl(source.m3u8)?.takeIf { !isEmbedHtmlUrl(it) }
        if (directM3u8 != null) return true
        return normalizeCandidateUrl(source.embed) != null
    }

    private suspend fun resolveLazyAudioGroupForProxy(
        candidates: List<FilmServerSource>,
        movieSlug: String,
    ): LocalHlsProxy.LazyDelegateResolution? {
        val multiCandidate = candidates.size > 1
        for (candidate in candidates) {
            val resolved = if (multiCandidate) {
                withTimeoutOrNull(LAZY_FAILOVER_CANDIDATE_TIMEOUT_MS) {
                    resolveSingleCandidateForLazyProxy(candidate, movieSlug)
                }
            } else {
                resolveSingleCandidateForLazyProxy(candidate, movieSlug)
            }
            if (resolved != null) return resolved
        }
        return null
    }

    private suspend fun resolveSingleCandidateForLazyProxy(
        source: FilmServerSource,
        movieSlug: String,
    ): LocalHlsProxy.LazyDelegateResolution? {
        val movieReferrer = if (movieSlug.isNotBlank()) "$siteUrl/phim/$movieSlug" else "$siteUrl/"

        // 1. Direct m3u8 URL if provided by API
        val directM3u8 = normalizeCandidateUrl(source.m3u8)?.takeIf { !isEmbedHtmlUrl(it) }
        if (directM3u8 != null && inferDirectType(directM3u8) == ExtractorLinkType.M3U8) {
            val origin = extractOrigin(directM3u8) ?: siteUrl
            verifyOrDecryptPlaylistUrl(
                playlistUrl = directM3u8,
                origin = origin,
                embedUrl = movieReferrer,
                videoHash = "",
                subtitles = emptyList(),
                isCasting = false,
            )?.let { resolved ->
                return toLazyDelegateResolution(resolved)
            }
        }

        val embedUrl = normalizeCandidateUrl(source.embed) ?: return null
        if (directM3u8 != null && embedUrl.equals(directM3u8, ignoreCase = true)) {
            return null
        }

        // 2. Direct .m3u8 inside embed field
        if (isDirectMediaFileUrl(embedUrl) && inferDirectType(embedUrl) == ExtractorLinkType.M3U8) {
            val origin = extractOrigin(embedUrl) ?: siteUrl
            verifyOrDecryptPlaylistUrl(
                playlistUrl = embedUrl,
                origin = origin,
                embedUrl = "$siteUrl/",
                videoHash = "",
                subtitles = emptyList(),
                isCasting = false,
            )?.let { resolved ->
                return toLazyDelegateResolution(resolved)
            }
        }

        // 3. StreamC host (`*.streamc.xyz` or `/embed.php?hash=...`)
        if (isStreamCEmbed(embedUrl)) {
            val resolved = resolveStreamCEmbed(embedUrl, movieSlug, isCasting = false) ?: return null
            return toLazyDelegateResolution(resolved)
        }

        // 4. Third-party embed host fallback (built-in HLS extractor, then generic StreamC/HTML fallback)
        if (customHttpTransport == null) {
            var builtInM3u8: ExtractorLink? = null
            val extracted = try {
                loadExtractor(
                    embedUrl,
                    "$siteUrl/",
                    {},
                    { link ->
                        if (builtInM3u8 == null && link.url.isNotBlank() && link.type == ExtractorLinkType.M3U8) {
                            builtInM3u8 = link
                        }
                    },
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logError(e)
                false
            }
            val matched = builtInM3u8
            if (extracted && matched != null) {
                val ua = matched.headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
                    ?: NguonCApi.USER_AGENT
                return LocalHlsProxy.LazyDelegateResolution(
                    url = matched.url,
                    referer = matched.referer.ifBlank { "$siteUrl/" },
                    userAgent = ua,
                    extraPlaylistHeaders = matched.headers,
                )
            }
        }

        val fallbackResolved = resolveStreamCEmbed(embedUrl, movieSlug, isCasting = false) ?: return null
        return toLazyDelegateResolution(fallbackResolved)
    }

    private fun toLazyDelegateResolution(resolved: ResolvedStream): LocalHlsProxy.LazyDelegateResolution {
        val ua = resolved.headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
            ?: NguonCApi.USER_AGENT
        return LocalHlsProxy.LazyDelegateResolution(
            url = resolved.url,
            referer = resolved.referer,
            userAgent = ua,
            extraPlaylistHeaders = resolved.headers,
        )
    }

    private suspend fun emitResolvedStream(
        linkLabel: String,
        qualityValue: Int,
        resolved: ResolvedStream,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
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
    }

    /**
     * Resolves a StreamC embed URL into a verified playable HLS stream, coalescing concurrent
     * identical in-flight calls without persisting expiring tokens across sessions.
     */
    suspend fun resolveStreamCEmbed(
        embedUrl: String,
        movieSlug: String = "",
        isCasting: Boolean = false,
    ): ResolvedStream? {
        val cleanEmbedUrl = normalizeCandidateUrl(embedUrl) ?: return null
        val key = "$isCasting|$cleanEmbedUrl|$movieSlug"
        return FastHttpClient.awaitCoalescedFlight(
            key = key,
            lock = inFlightLock,
            map = inFlightEmbeds,
            scopeProvider = ::ensureResolveScope,
        ) {
            resolveStreamCEmbedInternal(cleanEmbedUrl, movieSlug, isCasting)
        }
    }

    private suspend fun resolveStreamCEmbedInternal(
        embedUrl: String,
        movieSlug: String,
        isCasting: Boolean,
    ): ResolvedStream? {
        val initialOrigin = extractOrigin(embedUrl) ?: return null
        val initialHash = extractQueryParam(embedUrl, "hash").orEmpty()
        val movieReferrer = if (movieSlug.isNotBlank()) {
            "$siteUrl/phim/$movieSlug"
        } else {
            "$siteUrl/"
        }

        // Fast path: 1-RTT direct bootstrap POST against embedUrl
        tryBootstrapPost(
            apiUrl = embedUrl,
            embedUrl = embedUrl,
            origin = initialOrigin,
            movieReferrer = movieReferrer,
            fallbackVideoHash = initialHash,
            isCasting = isCasting,
        )?.let { return it }

        // Fallback path: GET embed HTML (following redirects across StreamC mirror domains)
        val htmlResp = try {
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
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: IOException) {
            return null
        } catch (e: Exception) {
            logError(e)
            return null
        }

        if (htmlResp.code != 200 || htmlResp.body.isBlank()) return null
        val effectiveEmbedUrl = htmlResp.finalUrl.takeIf { isHttpUrl(it) } ?: embedUrl
        val effectiveOrigin = extractOrigin(effectiveEmbedUrl) ?: initialOrigin
        val videoHash = extractQueryParam(effectiveEmbedUrl, "hash")?.takeIf { it.isNotBlank() } ?: initialHash
        val html = htmlResp.body

        // If embedUrl redirected (e.g. 301/302 downgraded initial POST to GET), retry bootstrap POST on redirected URL
        if (!effectiveEmbedUrl.equals(embedUrl, ignoreCase = true) && isStreamCEmbed(effectiveEmbedUrl)) {
            tryBootstrapPost(
                apiUrl = effectiveEmbedUrl,
                embedUrl = effectiveEmbedUrl,
                origin = effectiveOrigin,
                movieReferrer = movieReferrer,
                fallbackVideoHash = videoHash,
                isCasting = isCasting,
            )?.let { return it }
        }

        // Check if HTML specifies a different bootstrap `api` endpoint (absolute or relative)
        BOOTSTRAP_SCRIPT_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { seedJson ->
            val rawSeedApi = runCatching {
                NguonCParser.mapper.readValue<StreamCBootstrapSeed>(seedJson.trim()).api?.trim()
            }.getOrNull()
            val resolvedSeedApi = resolveRelativeOrHttpUrl(effectiveEmbedUrl, effectiveOrigin, rawSeedApi)
            if (resolvedSeedApi != null &&
                !resolvedSeedApi.equals(effectiveEmbedUrl, ignoreCase = true) &&
                extractOrigin(resolvedSeedApi) == effectiveOrigin
            ) {
                tryBootstrapPost(
                    apiUrl = resolvedSeedApi,
                    embedUrl = effectiveEmbedUrl,
                    origin = effectiveOrigin,
                    movieReferrer = movieReferrer,
                    fallbackVideoHash = videoHash,
                    isCasting = isCasting,
                )?.let { return it }
            }
        }

        // Legacy StreamC `data-obf` Base64 JSON: {"sUb": "...", "hD": "..."}
        DATA_OBF_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { obfB64 ->
            resolveLegacyDataObf(obfB64, effectiveOrigin, effectiveEmbedUrl, videoHash, isCasting)?.let { return it }
        }

        // Cloudstream built-in Dean Edwards unpacker (`eval(function(p,a,c,k,e,d/r)...)`)
        if (!getPacked(html).isNullOrBlank()) {
            val unpacked = runCatching { getAndUnpack(html) }.getOrNull()
            if (!unpacked.isNullOrBlank() && unpacked != html) {
                extractDirectM3u8FromText(unpacked, effectiveOrigin)?.let { return it }
            }
        }

        // Direct .m3u8 link inside HTML
        extractDirectM3u8FromText(html, effectiveOrigin)?.let { return it }

        return null
    }

    private suspend fun tryBootstrapPost(
        apiUrl: String,
        embedUrl: String,
        origin: String,
        movieReferrer: String,
        fallbackVideoHash: String,
        isCasting: Boolean,
    ): ResolvedStream? {
        // StreamC R25 (`SECURITY 02F`) requires `playlist_format: "aesgcm-v2"` for Android/non-Apple User-Agents
        // (returning HTTP 403 `{"error":"native_unsupported"}` when omitted) and issues `preissued.s02d`
        // (`X-Stream-Proof` + `X-Stream-Ticket`) required on the signed playlist GET.
        // For Chromecast / external casting (`isCasting == true`), use iOS Safari UA + `playlist_format: "hls"`
        // so StreamC issues a direct unencrypted `#EXTM3U` manifest without `127.0.0.1` loopback dependence.
        val requestUa = if (isCasting) IOS_SAFARI_USER_AGENT else NguonCApi.USER_AGENT
        val requestedFormat = if (isCasting) "hls" else "aesgcm-v2"

        val postResp = executeBootstrapPostAttempt(
            apiUrl = apiUrl,
            embedUrl = embedUrl,
            origin = origin,
            movieReferrer = movieReferrer,
            userAgent = requestUa,
            playlistFormat = requestedFormat,
        )?.let { firstResp ->
            if (firstResp.code == 403 && !isCasting && firstResp.body.contains("unsupported", ignoreCase = true)) {
                executeBootstrapPostAttempt(
                    apiUrl = apiUrl,
                    embedUrl = embedUrl,
                    origin = origin,
                    movieReferrer = movieReferrer,
                    userAgent = requestUa,
                    playlistFormat = null,
                ) ?: firstResp
            } else {
                firstResp
            }
        } ?: return null

        if (postResp.code != 200 || postResp.body.isBlank()) return null

        val effectiveApiUrl = postResp.finalUrl.takeIf { isHttpUrl(it) } ?: apiUrl
        val envelope = parseAndOpenBootstrapEnvelope(postResp.body, effectiveApiUrl)
            ?: if (effectiveApiUrl != apiUrl) parseAndOpenBootstrapEnvelope(postResp.body, apiUrl) else null
        if (envelope == null) return null

        // Never attempt to bypass Turnstile/anti-bot if required without a preissued playlist
        val rawPlaylist = envelope.preissued?.playlist?.trim()
        val playlistUrl = resolveRelativeOrHttpUrl(effectiveApiUrl, origin, rawPlaylist) ?: return null
        val resolvedHash = envelope.video?.takeIf { it.isNotBlank() } ?: fallbackVideoHash
        val subtitles = extractSubtitles(envelope, origin)

        val proof = envelope.preissued?.s02d?.proof?.trim()?.takeIf { it.isNotEmpty() }
        val ticket = envelope.preissued?.s02d?.ticket?.trim()?.takeIf { it.isNotEmpty() }
        val sessionHeaders = if (proof != null && ticket != null) {
            mapOf(
                "X-Stream-Proof" to proof,
                "X-Stream-Ticket" to ticket,
            )
        } else {
            emptyMap()
        }

        return verifyOrDecryptPlaylistUrl(
            playlistUrl = playlistUrl,
            origin = origin,
            embedUrl = embedUrl,
            videoHash = resolvedHash,
            subtitles = subtitles,
            isCasting = isCasting,
            userAgent = requestUa,
            sessionHeaders = sessionHeaders,
        )
    }

    private suspend fun executeBootstrapPostAttempt(
        apiUrl: String,
        embedUrl: String,
        origin: String,
        movieReferrer: String,
        userAgent: String,
        playlistFormat: String?,
    ): TransportResponse? {
        val payloadMap = LinkedHashMap<String, Any>(8).apply {
            put("action", "bootstrap")
            put("referrer", movieReferrer.take(4096))
            put("frame_origins", listOf(siteUrl))
            put("request_grant", true)
            if (playlistFormat != null) {
                put("playlist_format", playlistFormat)
            }
            put("pretty_url", true)
            put("path_chunks", true)
        }
        return try {
            httpPostJson(
                url = apiUrl,
                jsonBody = payloadMap.toJson(),
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Accept" to "application/json",
                    "Origin" to origin,
                    "Referer" to embedUrl,
                ),
                timeoutSec = RESOLVE_TIMEOUT_SECONDS,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: IOException) {
            null
        } catch (e: Exception) {
            logError(e)
            null
        }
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
        isCasting: Boolean,
    ): ResolvedStream? {
        val decodedJson = runCatching {
            String(base64DecodeBytes(obfBase64), StandardCharsets.UTF_8)
        }.getOrNull() ?: return null

        val obf = runCatching {
            NguonCParser.mapper.readValue<StreamCLegacyObf>(decodedJson)
        }.getOrNull() ?: return null

        val subToken = obf.sub?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val suffix = if (subToken.endsWith(".m3u8", ignoreCase = true)) subToken else "$subToken.m3u8"
        val playlistUrl = resolveRelativeOrHttpUrl(embedUrl, origin, suffix) ?: "$origin/${suffix.trimStart('/')}"
        val videoHash = obf.hd?.takeIf { it.isNotBlank() } ?: fallbackHash

        return verifyOrDecryptPlaylistUrl(
            playlistUrl = playlistUrl,
            origin = origin,
            embedUrl = embedUrl,
            videoHash = videoHash,
            subtitles = emptyList(),
            isCasting = isCasting,
        )
    }

    private suspend fun verifyOrDecryptPlaylistUrl(
        playlistUrl: String,
        origin: String,
        embedUrl: String,
        videoHash: String,
        subtitles: List<Pair<String, String>>,
        isCasting: Boolean,
        userAgent: String = NguonCApi.USER_AGENT,
        sessionHeaders: Map<String, String> = emptyMap(),
    ): ResolvedStream? {
        val getHeaders = LinkedHashMap<String, String>(4 + sessionHeaders.size).apply {
            put("User-Agent", userAgent)
            put("Referer", embedUrl)
            put("Origin", origin)
            putAll(sessionHeaders)
        }
        val plResp = try {
            httpGet(
                url = playlistUrl,
                headers = getHeaders,
                timeoutSec = RESOLVE_TIMEOUT_SECONDS,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: IOException) {
            return null
        } catch (e: Exception) {
            logError(e)
            return null
        }

        if (plResp.code != 200 || plResp.body.isBlank()) return null
        val effectivePlaylistUrl = plResp.finalUrl.takeIf { isHttpUrl(it) } ?: playlistUrl
        val body = plResp.body.trim()

        val playbackHeaders = LinkedHashMap<String, String>(2 + sessionHeaders.size).apply {
            put("User-Agent", userAgent)
            put("Origin", origin)
            if (isCasting && sessionHeaders.isNotEmpty()) {
                putAll(sessionHeaders)
            }
        }

        if (body.contains("#ENC-AESGCM")) {
            // Chromecast / external cast receivers cannot reach local 127.0.0.1 decrypted proxy
            if (isCasting || videoHash.isBlank()) return null
            val decrypted = runCatching { Companion.decryptAesGcmPlaylist(body, videoHash) }.getOrNull() ?: return null
            if (!decrypted.startsWith("#EXTM3U")) return null
            val proxiedUrl = LocalHlsProxy.registerPlaylist(
                rawM3u8 = decrypted,
                basePlaylistUrl = effectivePlaylistUrl,
                referer = "$origin/",
                userAgent = userAgent,
                videoHash = videoHash,
                extraPlaylistHeaders = sessionHeaders,
            )
            return ResolvedStream(
                url = proxiedUrl,
                type = ExtractorLinkType.M3U8,
                referer = "$origin/",
                headers = emptyMap(),
                subtitles = subtitles,
            )
        }

        if (body.startsWith("#EXTM3U")) {
            val playbackUrl = if (isCasting) {
                effectivePlaylistUrl
            } else {
                LocalHlsProxy.registerPlaylist(
                    rawM3u8 = body,
                    basePlaylistUrl = effectivePlaylistUrl,
                    referer = "$origin/",
                    userAgent = userAgent,
                    videoHash = videoHash,
                    extraPlaylistHeaders = sessionHeaders,
                )
            }
            return ResolvedStream(
                url = playbackUrl,
                type = ExtractorLinkType.M3U8,
                referer = if (isCasting) embedUrl else "$origin/",
                headers = if (isCasting) playbackHeaders else emptyMap(),
                subtitles = subtitles,
            )
        }

        return null
    }

    internal fun decryptAesGcmPlaylist(encryptedPlaylist: String, videoHash: String): String =
        Companion.decryptAesGcmPlaylist(encryptedPlaylist, videoHash)

    private fun extractDirectM3u8FromText(text: String, origin: String): ResolvedStream? {
        val unescaped = text.replace("""\/""", "/")
        val m3u8Url = DIRECT_M3U8_REGEX.find(unescaped)?.groupValues?.getOrNull(1)?.let { httpsify(it) }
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
        val tracks = envelope.tracks.orEmpty()
        val subs = envelope.subtitles.orEmpty()
        if (tracks.isEmpty() && subs.isEmpty()) return emptyList()

        val seenUrls = HashSet<String>()
        val result = ArrayList<Pair<String, String>>(tracks.size + subs.size)

        fun collect(list: List<StreamCSubtitleTrack>) {
            for (track in list) {
                val kind = track.kind?.lowercase(Locale.ROOT)
                if (kind != null && kind != "captions" && kind != "subtitles") continue
                val rawFile = track.file?.trim()?.takeIf { it.isNotBlank() } ?: continue
                val subUrl = when {
                    rawFile.startsWith("//") -> httpsify(rawFile)
                    isHttpUrl(rawFile) -> rawFile
                    rawFile.startsWith("/") -> "$origin$rawFile"
                    else -> "$origin/$rawFile"
                }
                if (isHttpUrl(subUrl) && seenUrls.add(subUrl)) {
                    val label = track.label?.trim()?.takeIf { it.isNotBlank() } ?: "Tiếng Việt"
                    result.add(label to subUrl)
                }
            }
        }

        collect(tracks)
        collect(subs)
        return result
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

    private suspend fun httpPostJson(
        url: String,
        jsonBody: String,
        headers: Map<String, String>,
        timeoutSec: Long,
    ): TransportResponse {
        customHttpTransport?.let { return it.postJson(url, jsonBody, headers, timeoutSec) }
        val requestBody = jsonBody.toRequestBody(JSON_MEDIA_TYPE)
        val resp = FastHttpClient.executeHttpPost(
            url = url,
            headers = FastHttpClient.buildHeaders(headers),
            requestBody = requestBody,
            timeoutSec = timeoutSec,
        )
        return TransportResponse(code = resp.code, body = resp.body, finalUrl = resp.finalUrl)
    }

    companion object {
        private const val RESOLVE_TIMEOUT_SECONDS = 15L
        private const val LAZY_FAILOVER_CANDIDATE_TIMEOUT_MS = 9_000L
        private const val IOS_SAFARI_USER_AGENT =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_6 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.6 Mobile/15E148 Safari/604.1"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val STREAM_DERIVE_KEY = "stream-derive-v1".toByteArray(StandardCharsets.UTF_8)

        private val BOOTSTRAP_SCRIPT_REGEX = Regex(
            """<script\s+id=["'](?:stream-bootstrap|html04-pending)["'][^>]*>([\s\S]*?)</script>""",
            RegexOption.IGNORE_CASE,
        )
        private val DATA_OBF_REGEX = Regex("""data-obf=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val ENC_IV_REGEX = Regex("""iv=([0-9a-fA-F]+)""")
        private val DIRECT_M3U8_REGEX = Regex("""(https?://[^"'\s<>\\]+\.m3u8[^"'\s<>\\]*)""", RegexOption.IGNORE_CASE)
        private val RELATIVE_TOKEN_REGEX = Regex("""["'](eyJ[A-Za-z0-9+/=_-]{24,})["']""")

        internal fun normalizeCandidateUrl(raw: String?): String? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val normalized = httpsify(trimmed)
            return normalized.takeIf { isHttpUrl(it) }
        }

        internal fun resolveRelativeOrHttpUrl(baseUrl: String, origin: String, candidate: String?): String? {
            val trimmed = candidate?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (trimmed.startsWith("//")) return httpsify(trimmed).takeIf { isHttpUrl(it) }
            if (isHttpUrl(trimmed)) return trimmed
            if (trimmed.startsWith("/")) return "$origin$trimmed"
            return baseUrl.toHttpUrlOrNull()?.resolve(trimmed)?.toString()
                ?: "$origin/${trimmed.trimStart('/')}"
        }

        fun isHttpUrl(url: String?): Boolean {
            if (url.isNullOrBlank()) return false
            return url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)
        }

        fun isEmbedHtmlUrl(url: String): Boolean {
            val path = url.toHttpUrlOrNull()?.encodedPath?.lowercase(Locale.ROOT)
                ?: runCatching { URI(url).path?.lowercase(Locale.ROOT) }.getOrNull()
                ?: url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
            return path.endsWith("/embed.php") || path.contains("/embed/")
        }

        fun isDirectMediaFileUrl(url: String): Boolean {
            if (isEmbedHtmlUrl(url)) return false
            val clean = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
            return clean.endsWith(".m3u8") || clean.endsWith(".mp4") || clean.endsWith(".mkv")
        }

        fun inferDirectType(url: String): ExtractorLinkType {
            val clean = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
            return when {
                clean.endsWith(".mp4") || clean.endsWith(".mkv") -> ExtractorLinkType.VIDEO
                else -> ExtractorLinkType.M3U8
            }
        }

        fun isStreamCEmbed(url: String): Boolean {
            val httpUrl = httpsify(url).toHttpUrlOrNull()
            if (httpUrl != null) {
                val host = httpUrl.host.lowercase(Locale.ROOT)
                val path = httpUrl.encodedPath.lowercase(Locale.ROOT)
                return host.endsWith("streamc.xyz") ||
                    (path.endsWith("/embed.php") && !httpUrl.queryParameter("hash").isNullOrBlank())
            }
            val uri = runCatching { URI(url) }.getOrNull() ?: return false
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
            val query = uri.query?.lowercase(Locale.ROOT).orEmpty()
            return host.endsWith("streamc.xyz") ||
                (path.endsWith("/embed.php") && query.contains("hash="))
        }

        fun extractOrigin(url: String): String? {
            val httpUrl = url.toHttpUrlOrNull()
            if (httpUrl != null) {
                val isDefaultPort = (httpUrl.scheme == "http" && httpUrl.port == 80) ||
                    (httpUrl.scheme == "https" && httpUrl.port == 443)
                val portPart = if (isDefaultPort) "" else ":${httpUrl.port}"
                return "${httpUrl.scheme}://${httpUrl.host}$portPart"
            }
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            val scheme = uri.scheme?.takeIf { it.isNotBlank() } ?: return null
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
            val portPart = if (uri.port != -1 && uri.port != 80 && uri.port != 443) ":${uri.port}" else ""
            return "$scheme://$host$portPart"
        }

        fun extractQueryParam(url: String, paramName: String): String? {
            url.toHttpUrlOrNull()?.let { httpUrl ->
                for (name in httpUrl.queryParameterNames) {
                    if (name.equals(paramName, ignoreCase = true)) {
                        return httpUrl.queryParameter(name)
                    }
                }
            }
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

        internal fun decryptAesGcmPlaylist(encryptedPlaylist: String, videoHash: String): String {
            var ivHex: String? = null
            var singleLineB64: String? = null
            var multiLineB64: StringBuilder? = null

            for (line in encryptedPlaylist.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.contains("#ENC-AESGCM")) {
                    ENC_IV_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { ivHex = it }
                } else if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                    if (singleLineB64 == null && multiLineB64 == null) {
                        singleLineB64 = trimmed
                    } else {
                        val sb = multiLineB64 ?: StringBuilder(singleLineB64!!.length + trimmed.length + 64)
                            .append(singleLineB64)
                            .also {
                                multiLineB64 = it
                                singleLineB64 = null
                            }
                        sb.append(trimmed)
                    }
                }
            }

            val validIv = ivHex?.takeIf { it.length >= 24 } ?: throw IllegalArgumentException("Missing AES-GCM IV")
            val validData = singleLineB64 ?: multiLineB64?.toString()
                ?: throw IllegalArgumentException("Missing AES-GCM ciphertext")

            val key = hmacSha256(
                key = STREAM_DERIVE_KEY,
                data = videoHash.toByteArray(StandardCharsets.UTF_8),
            )
            return aesGcmDecrypt(
                key = key,
                iv = hexToBytes(validIv.substring(0, 24)),
                ciphertext = base64DecodeBytes(validData),
                aad = null,
            )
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

        /**
         * Uses Cloudstream's built-in [base64DecodeArray] (backed by Kotlin stdlib Base64)
         * instead of `java.util.Base64` (which is unavailable on Android 5.0–7.1 / API 21–25).
         */
        internal fun base64DecodeBytes(b64: String): ByteArray {
            val stripped = buildString(b64.length) {
                for (ch in b64) {
                    if (!ch.isWhitespace()) {
                        append(
                            when (ch) {
                                '-' -> '+'
                                '_' -> '/'
                                else -> ch
                            }
                        )
                    }
                }
            }
            val mod = stripped.length % 4
            val normalized = if (mod == 0) stripped else stripped + "=".repeat(4 - mod)
            return base64DecodeArray(normalized)
        }
    }
}


@JsonIgnoreProperties(ignoreUnknown = true)
data class StreamCBootstrapSeed(
    @JsonProperty("api") val api: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class StreamCBootstrapEnvelope(
    @JsonProperty("format") val format: String? = null,
    @JsonProperty("iv") val iv: String? = null,
    @JsonProperty("data") val data: String? = null,
    @JsonProperty("video") val video: String? = null,
    @JsonProperty("turnstileEnabled") val turnstileEnabled: Boolean? = null,
    @JsonProperty("preissued") val preissued: StreamCPreissued? = null,
    @JsonProperty("tracks") val tracks: List<StreamCSubtitleTrack>? = null,
    @JsonProperty("subtitles") val subtitles: List<StreamCSubtitleTrack>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class StreamCPreissued(
    @JsonProperty("playlist") val playlist: String? = null,
    @JsonProperty("playlistFormat") val playlistFormat: String? = null,
    @JsonProperty("issuedAt") val issuedAt: Long? = null,
    @JsonProperty("expiresAt") val expiresAt: Long? = null,
    @JsonProperty("s02d") val s02d: StreamCS02d? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class StreamCS02d(
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("proof") val proof: String? = null,
    @JsonProperty("ticket") val ticket: String? = null,
    @JsonProperty("seconds") val seconds: Int? = null,
    @JsonProperty("native") val native: Boolean? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class StreamCSubtitleTrack(
    @JsonProperty("file") val file: String? = null,
    @JsonProperty("label") val label: String? = null,
    @JsonProperty("kind") val kind: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class StreamCLegacyObf(
    @JsonProperty("sUb") val sub: String? = null,
    @JsonProperty("hD") val hd: String? = null,
)
