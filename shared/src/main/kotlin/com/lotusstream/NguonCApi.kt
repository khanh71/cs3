package com.lotusstream

import android.content.ComponentCallbacks2
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.USER_AGENT as CLOUDSTREAM_USER_AGENT
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.StringUtils.encodeUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.io.InputStream
import java.net.URLEncoder
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coroutine-safe HTTP client for Nguồn C official API (https://phim.nguonc.com/api).
 *
 * Features:
 * - Supports all 8 official Nguồn C REST endpoints.
 * - Bounded LRU + TTL metadata cache (lists/search: 2 min, details: 5 min).
 *   Stream URLs are NEVER cached here because StreamC tokens expire.
 * - In-flight request deduplication so concurrent identical calls (e.g. quickSearch + search)
 *   share a single HTTP request.
 * - Strict 15s HTTP timeout and at most 1 short retry on transient network/502/503/504 errors.
 */
class NguonCApi(
    val siteUrl: String = DEFAULT_SITE_URL,
    val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val httpFetcher: (suspend (url: String, headers: Map<String, String>, timeoutSec: Long) -> HttpResult)? = null,
) : FastHttpClient.MemoryTrimmable {
    data class HttpResult(
        val code: Int,
        val body: String,
    )

    internal val cacheVersion = AtomicInteger(1)

    private class CacheEntry(
        @Volatile var body: String?,
        val expiresAtMs: Long,
        @Volatile var parsed: Any? = null,
    )

    private data class ExternalMetaCacheEntry(
        val meta: NguonCParser.ExternalMeta,
        val expiresAtMs: Long,
    )

    private data class ParsedTmdbMedia(
        val media: TmdbMediaResponse,
        val topCast: List<RawCastEntry>,
    )

    private data class ParsedTmdbCredits(
        val topCast: List<RawCastEntry>,
        val byPersonId: Map<Int, RawCastEntry>,
    )

    private val cacheLock = Any()
    private val metadataCache = object : LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    private val externalMetaCacheLock = Any()
    private val externalMetaCache = object : LinkedHashMap<String, ExternalMetaCacheEntry>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ExternalMetaCacheEntry>?): Boolean {
            return size > MAX_EXTERNAL_META_CACHE_ENTRIES
        }
    }

    private val hintLock = Any()
    // Compact primitive-Long hint table: packs tmdbId (bits 0..30), isSeries (bit 32),
    // tmdbType (bits 33..34), and tmdbSeason (bits 40..55) into a single Long without wrapper objects.
    private val tmdbHints = object : LinkedHashMap<String, Long>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean {
            return size > MAX_DETAIL_HINTS
        }
    }
    // Raw IMDb hint fallback (populated only when tmdbId is absent; no regex run during list parsing)
    private val rawImdbHints = object : LinkedHashMap<String, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            return size > MAX_IMDB_FALLBACK_HINTS
        }
    }

    enum class PrewarmKind {
        MOVIE_CREDITS_ONLY,
        FULL_SERIES_BUNDLE,
        FULL_MOVIE_BUNDLE,
        IMDB_FIND,
    }

    class PrewarmHandle(
        val kind: PrewarmKind,
        val tmdbId: Int,
        private val job: kotlinx.coroutines.Job,
    ) {
        fun cancel() {
            job.cancel()
        }
    }

    private val inFlightLock = Any()
    private val inFlightRequests = HashMap<String, FastHttpClient.CoalescedFlight<CacheEntry?>>()
    private val inFlightListRequests = HashMap<String, FastHttpClient.CoalescedFlight<FilmListResponse?>>()
    private val inFlightExternalMeta = HashMap<String, FastHttpClient.CoalescedFlight<NguonCParser.ExternalMeta>>()

    @Volatile
    private var ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val nguonCHeaders: Map<String, String> = mapOf(
        "Accept" to "application/json",
        "User-Agent" to USER_AGENT,
        "Referer" to "$siteUrl/",
    )

    private val externalApiHeaders: Map<String, String> = mapOf(
        "Accept" to "application/json",
        "User-Agent" to USER_AGENT,
    )

    private val nguonCOkHeaders = FastHttpClient.buildHeaders(nguonCHeaders)
    private val externalOkHeaders = FastHttpClient.buildHeaders(externalApiHeaders)

    init {
        FastHttpClient.registerTrimmable(this)
    }

    private fun ensureIoScope(): CoroutineScope {
        val current = ioScope
        if (current.isActive) return current
        synchronized(inFlightLock) {
            val recheck = ioScope
            if (recheck.isActive) return recheck
            return CoroutineScope(SupervisorJob() + Dispatchers.IO).also { ioScope = it }
        }
    }

    fun recordPackedTmdbHint(
        slugLower: String,
        packedHint: Long,
        rawImdbId: String? = null,
    ) {
        if (slugLower.isEmpty()) return
        synchronized(hintLock) {
            if (unpackTmdbId(packedHint) > 0) {
                tmdbHints[slugLower] = packedHint
            } else if (!rawImdbId.isNullOrEmpty()) {
                tmdbHints[slugLower] = packedHint
                rawImdbHints[slugLower] = rawImdbId
            }
        }
    }

    internal fun recordBatchHints(
        slugs: List<String>,
        packedHints: LongArray,
        rawImdbIds: Array<String?>?,
        count: Int,
    ) {
        if (count <= 0) return
        synchronized(hintLock) {
            for (i in 0 until count) {
                val slug = slugs[i]
                val packed = packedHints[i]
                val imdb = rawImdbIds?.get(i)
                if (unpackTmdbId(packed) > 0) {
                    tmdbHints[slug] = packed
                } else if (!imdb.isNullOrEmpty()) {
                    tmdbHints[slug] = packed
                    rawImdbHints[slug] = imdb
                }
            }
        }
    }

    /**
     * Speculatively warms TMDB metadata in parallel with `getFilmDetail(url)` whenever the user taps
     * a card previously seen in `getMainPage` or `search`:
     * - When [seriesOnly] is `true` (used by KKPhim & VSMOV where single movies already carry full
     *   rating/synopsis/poster metadata) and the card is a single movie with `tmdbId > 0`, prewarms
     *   only the lightweight `/movie/{tmdbId}/credits` cast endpoint.
     * - For TV Series (or when [seriesOnly] is `false`), prewarms `/{type}/{tmdbId}?append_to_response=...`
     *   (plus primary TV season `vi-VN`).
     */
    fun prewarmExternalMetaBySlug(
        slugOrUrl: String,
        sourceSiteUrl: String = siteUrl,
        sourceApiBaseUrl: String = apiBaseUrl,
        seriesOnly: Boolean = false,
    ): PrewarmHandle? {
        val slug = NguonCParser.extractSlug(slugOrUrl, sourceSiteUrl, sourceApiBaseUrl)
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() } ?: return null

        var packedHint = 0L
        var rawImdb: String? = null
        synchronized(hintLock) {
            val found = tmdbHints[slug] ?: return null
            packedHint = found
            if (unpackTmdbId(found) <= 0) {
                rawImdb = rawImdbHints[slug]
            }
        }

        val tmdbId = unpackTmdbId(packedHint)
        // Do not speculatively hit /movie/{id}/credits or /tv/{id} if list item had no reliable media-type signal
        if (tmdbId > 0 && !unpackIsTypeKnown(packedHint)) {
            return null
        }

        val likelyIsSeries = unpackIsSeries(packedHint)
        val tmdbType = unpackTmdbType(packedHint)
        if (seriesOnly && !likelyIsSeries) {
            if (tmdbId > 0) {
                val mediaType = tmdbType ?: "movie"
                val job = ensureIoScope().launch {
                    runCatching { fetchTmdbCreditsParsed(mediaType, tmdbId, "vi-VN") }
                }
                return PrewarmHandle(PrewarmKind.MOVIE_CREDITS_ONLY, tmdbId, job)
            }
            return null
        }

        val tmdbSeason = unpackTmdbSeason(packedHint)
        val validImdb = rawImdb?.trim()?.takeIf { NguonCParser.isValidImdbIdFast(it) }

        val cacheKey = "$slug|$likelyIsSeries|$tmdbId|${validImdb.orEmpty()}"
        val now = System.currentTimeMillis()
        synchronized(externalMetaCacheLock) {
            val hit = externalMetaCache[cacheKey]
            if (hit != null && now < hit.expiresAtMs) return null
        }

        val scope = ensureIoScope()
        if (tmdbId > 0) {
            val preferredType = if (likelyIsSeries) "tv" else "movie"
            val seasonGuess = if (likelyIsSeries && (tmdbType == null || tmdbType == "tv")) {
                if (tmdbSeason > 0) tmdbSeason else inferSeasonFromSlug(slug)
            } else {
                0
            }
            val job = scope.launch {
                coroutineScope {
                    launch { runCatching { fetchTmdbMediaBundle(preferredType, tmdbId, "vi-VN") } }
                    if (seasonGuess > 0) {
                        launch { runCatching { fetchTmdbSeason(tmdbId, seasonGuess, "vi-VN") } }
                    }
                }
            }
            val kind = if (likelyIsSeries) PrewarmKind.FULL_SERIES_BUNDLE else PrewarmKind.FULL_MOVIE_BUNDLE
            return PrewarmHandle(kind, tmdbId, job)
        } else if (validImdb != null) {
            val findUrl = "$TMDB_API_BASE_URL/find/$validImdb?api_key=$TMDB_API_KEY&external_source=imdb_id&language=vi-VN"
            val job = scope.launch {
                runCatching {
                    getParsedExternalCached(
                        url = findUrl,
                        ttlMs = EXTERNAL_META_CACHE_TTL_MS,
                        streamParser = { stream -> runCatching { NguonCParser.mapper.readValue<TmdbFindResponse>(stream) }.getOrNull() },
                        stringParser = { raw -> runCatching { NguonCParser.mapper.readValue<TmdbFindResponse>(raw) }.getOrNull() },
                    )
                }
            }
            return PrewarmHandle(PrewarmKind.IMDB_FIND, 0, job)
        }
        return null
    }

    private fun inferSeasonFromSlug(slug: String): Int {
        val markerIdx = slug.lastIndexOf("-phan-")
            .takeIf { it >= 0 }
            ?: slug.lastIndexOf("-mua-").takeIf { it >= 0 }
            ?: slug.lastIndexOf("-season-").takeIf { it >= 0 }
            ?: return 1
        val after = slug.substring(markerIdx + 1).substringAfter('-')
        val digits = after.takeWhile { it in '0'..'9' }
        return digits.toIntOrNull()?.takeIf { it > 0 } ?: 1
    }

    private fun parseCachedDetailBundle(entry: CacheEntry?): NguonCParser.NguonCParsedDetailBundle? {
        if (entry == null) return null
        (entry.parsed as? NguonCParser.NguonCParsedDetailBundle)?.let { return it }
        synchronized(entry) {
            (entry.parsed as? NguonCParser.NguonCParsedDetailBundle)?.let { return it }
            val raw = entry.body ?: return null
            return NguonCParser.parseDetailBundle(raw)?.also {
                entry.parsed = it
                entry.body = null // Release raw JSON string once parsed to cut heap usage
            }
        }
    }

    private fun encodePathSegment(segment: String): String {
        return runCatching { segment.encodeUri().replace("+", "%20") }
            .getOrElse { URLEncoder.encode(segment, "UTF-8").replace("+", "%20") }
    }

    /**
     * 1. GET /films/phim-moi-cap-nhat?page={page}
     */
    suspend fun getLatestFilms(page: Int = 1): FilmListResponse? {
        val safePage = page.coerceAtLeast(1)
        return fetchListCoalesced("$apiBaseUrl/films/phim-moi-cap-nhat?page=$safePage", includeOriginName = false)
    }

    /**
     * 2. GET /films/danh-sach/{slug}?page={page}
     * Official slugs: phim-bo, phim-le, tv-shows, hoat-hinh
     */
    suspend fun getCatalogBySlug(slug: String, page: Int = 1): FilmListResponse? {
        val cleanSlug = slug.trim('/')
        if (cleanSlug.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        return fetchListCoalesced("$apiBaseUrl/films/danh-sach/$cleanSlug?page=$safePage", catalogPath = "films/danh-sach/$cleanSlug", includeOriginName = false)
    }

    /**
     * 3. GET /films/the-loai/{slug}?page={page}
     */
    suspend fun getFilmsByGenre(slug: String, page: Int = 1): FilmListResponse? {
        val cleanSlug = slug.trim('/')
        if (cleanSlug.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        return fetchListCoalesced("$apiBaseUrl/films/the-loai/$cleanSlug?page=$safePage", includeOriginName = false)
    }

    /**
     * 4. GET /films/quoc-gia/{slug}?page={page}
     */
    suspend fun getFilmsByCountry(slug: String, page: Int = 1): FilmListResponse? {
        val cleanSlug = slug.trim('/')
        if (cleanSlug.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        return fetchListCoalesced("$apiBaseUrl/films/quoc-gia/$cleanSlug?page=$safePage", includeOriginName = false)
    }

    /**
     * 5. GET /films/nam-phat-hanh/{year}?page={page}
     * Note: Verified against official documentation (/films/nam/{year} returns HTTP 404).
     */
    suspend fun getFilmsByYear(year: Int, page: Int = 1): FilmListResponse? {
        if (year < 1900 || year > 2100) return null
        val safePage = page.coerceAtLeast(1)
        return fetchListCoalesced("$apiBaseUrl/films/nam-phat-hanh/$year?page=$safePage", includeOriginName = false)
    }

    /**
     * 6. GET /films/ngon-ngu/{slug}?page={page}
     * Official slugs: vietsub, thuyet-minh, long-tieng
     */
    suspend fun getFilmsByLanguage(slug: String, page: Int = 1): FilmListResponse? {
        val cleanSlug = slug.trim('/')
        if (cleanSlug.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        return fetchListCoalesced("$apiBaseUrl/films/ngon-ngu/$cleanSlug?page=$safePage", includeOriginName = false)
    }

    /**
     * Generic endpoint loader for MainPageRequest paths relative to apiBaseUrl
     * (e.g. "films/phim-moi-cap-nhat", "films/danh-sach/phim-bo").
     */
    suspend fun getFilmsByEndpointPath(
        endpointPath: String,
        page: Int = 1,
        recordHints: Boolean = true,
    ): FilmListResponse? {
        val cleanPath = endpointPath.trim('/')
        if (cleanPath.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val separator = if (cleanPath.contains('?')) '&' else '?'
        val url = "$apiBaseUrl/$cleanPath${separator}page=$safePage"
        return fetchListCoalesced(
            url = url,
            catalogPath = cleanPath,
            recordHints = recordHints,
            includeOriginName = false,
        )
    }

    /** Fire-and-forget warm-up of the next catalog page; shares in-flight coalescing. */
    fun prefetchCatalogPage(endpointPath: String, page: Int) {
        val cleanPath = endpointPath.trim('/')
        if (cleanPath.isBlank()) return
        val safePage = page.coerceAtLeast(1)
        val separator = if (cleanPath.contains('?')) '&' else '?'
        val url = "$apiBaseUrl/$cleanPath${separator}page=$safePage"
        ensureIoScope().launch {
            runCatching {
                fetchListCoalesced(
                    url = url,
                    catalogPath = cleanPath,
                    recordHints = true,
                    includeOriginName = false,
                    isPrefetch = true,
                )
            }
        }
    }

    fun prefetchSearchPage(keyword: String, page: Int) {
        val normalized = keyword.trim().replace(WHITESPACE_REGEX, " ")
        if (normalized.isBlank()) return
        val safePage = page.coerceAtLeast(1)
        val encodedKeyword = URLEncoder.encode(normalized, "UTF-8")
        val url = "$apiBaseUrl/films/search?keyword=$encodedKeyword&page=$safePage"
        ensureIoScope().launch {
            runCatching {
                fetchListCoalesced(
                    url = url,
                    catalogPath = null,
                    recordHints = true,
                    includeOriginName = true,
                    isPrefetch = true,
                )
            }
        }
    }

    /**
     * 7. GET /films/search?keyword={keyword}&page={page}
     */
    suspend fun searchFilms(
        keyword: String,
        page: Int = 1,
        recordHints: Boolean = true,
    ): FilmListResponse? {
        val normalized = keyword.trim().replace(WHITESPACE_REGEX, " ")
        if (normalized.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val encodedKeyword = URLEncoder.encode(normalized, "UTF-8")
        val url = "$apiBaseUrl/films/search?keyword=$encodedKeyword&page=$safePage"
        return fetchListCoalesced(
            url = url,
            catalogPath = null,
            recordHints = recordHints,
            includeOriginName = true,
        )
    }

    /**
     * 8. GET /film/{slug} (NguonC bundle including NguonC-specific tmdb/imdb refs)
     */
    suspend fun getFilmDetailBundle(slugOrUrl: String): NguonCParser.NguonCParsedDetailBundle? {
        val slug = NguonCParser.extractSlug(slugOrUrl, siteUrl, apiBaseUrl) ?: return null
        val encodedSlug = encodePathSegment(slug)
        val url = "$apiBaseUrl/film/$encodedSlug"
        val entry = getParsedOrStreamEntryCached(
            url = url,
            ttlMs = DETAIL_CACHE_TTL_MS,
            timeoutSec = REQUEST_TIMEOUT_SECONDS,
            maxAttempts = MAX_ATTEMPTS,
            allowDiskCache = false,
            streamParser = { stream -> NguonCParser.parseDetailBundleStream(stream) },
            stringParser = { raw -> NguonCParser.parseDetailBundle(raw) },
        )
        return parseCachedDetailBundle(entry)
    }

    suspend fun getFilmDetail(slugOrUrl: String): FilmDetailResponse? {
        return getFilmDetailBundle(slugOrUrl)?.detailResponse
    }

    fun getCachedFilmDetail(slugOrUrl: String): FilmDetailResponse? {
        val slug = NguonCParser.extractSlug(slugOrUrl, siteUrl, apiBaseUrl) ?: return null
        val encodedSlug = encodePathSegment(slug)
        val url = "$apiBaseUrl/film/$encodedSlug"
        val now = System.currentTimeMillis()
        val cachedEntry = synchronized(cacheLock) {
            val hit = metadataCache[url]
            if (hit != null) {
                if (now < hit.expiresAtMs) {
                    hit
                } else {
                    metadataCache.remove(url)
                    null
                }
            } else {
                null
            }
        } ?: return null
        return parseCachedDetailBundle(cachedEntry)?.detailResponse
    }

    fun clearCache() {
        cacheVersion.incrementAndGet()
        synchronized(cacheLock) {
            metadataCache.clear()
        }
        synchronized(externalMetaCacheLock) {
            externalMetaCache.clear()
        }
        synchronized(hintLock) {
            tmdbHints.clear()
            rawImdbHints.clear()
        }
    }

    fun purgeExpiredCaches(nowMs: Long = System.currentTimeMillis()) {
        synchronized(cacheLock) {
            val it = metadataCache.entries.iterator()
            while (it.hasNext()) {
                if (nowMs >= it.next().value.expiresAtMs) it.remove()
            }
        }
        synchronized(externalMetaCacheLock) {
            val it = externalMetaCache.entries.iterator()
            while (it.hasNext()) {
                if (nowMs >= it.next().value.expiresAtMs) it.remove()
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                synchronized(cacheLock) { metadataCache.clear() }
                synchronized(externalMetaCacheLock) { externalMetaCache.clear() }
                synchronized(hintLock) {
                    tmdbHints.clear()
                    rawImdbHints.clear()
                }
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                purgeExpiredCaches()
                synchronized(cacheLock) {
                    val keep = MAX_CACHE_ENTRIES / 3
                    val it = metadataCache.entries.iterator()
                    while (metadataCache.size > keep && it.hasNext()) {
                        it.next()
                        it.remove()
                    }
                }
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> purgeExpiredCaches()
        }
    }

    fun close() {
        FastHttpClient.unregisterTrimmable(this)
        synchronized(inFlightLock) {
            inFlightRequests.clear()
            inFlightListRequests.clear()
            inFlightExternalMeta.clear()
            ioScope.cancel()
        }
        clearCache()
    }

    /**
     * Lightweight cast-only TMDB lookup (`GET /{movie|tv}/{tmdbId}/credits?language=vi-VN`) for single
     * movies that already carry complete source metadata (rating, synopsis, poster/backdrop).
     *
     * - Parses at most [MAX_CAST_MEMBERS] (10) cast members and shares [getParsedExternalCached] with prewarm.
     * - Falls back to `en-US` `/credits` only when a top-10 actor name or role requires Latin fallback.
     * - Prioritizes photo-bearing actors first so CloudStream always renders circular cast avatars.
     * - Never throws; returns `emptyList()` on missing `tmdbId` or network/timeout failure.
     */
    suspend fun fetchTmdbCastOnly(
        tmdbId: Int?,
        isSeries: Boolean = false,
        tmdbType: String? = null,
    ): List<ActorData> {
        val validId = tmdbId?.takeIf { it > 0 } ?: return emptyList()
        val resolvedType = tmdbType?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it == "tv" || it == "movie" }
            ?: if (isSeries) "tv" else "movie"
        return try {
            val viCredits = fetchTmdbCreditsParsed(resolvedType, validId, "vi-VN") ?: return emptyList()
            val rawCast = viCredits.topCast
            if (rawCast.isEmpty()) return emptyList()

            val needsEnCast = rawCast.any {
                NguonCParser.needsLatinScriptFallback(it.name) ||
                    NguonCParser.needsLatinScriptFallback(it.character)
            }
            val enCastById = if (needsEnCast) {
                fetchTmdbCreditsMapOnly(resolvedType, validId, "en-US")
            } else {
                emptyMap()
            }
            buildTmdbActorsList(rawCast, enCastById)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            logError(e)
            emptyList()
        }
    }

    /**
     * Enriches film details with cast avatars, localized actor names, character role names,
     * and audience rating (0..10 scale) from TMDB (with Cinemeta IMDb rating fallback).
     * Memoizes resolved [NguonCParser.ExternalMeta] and deduplicates concurrent requests.
     * Never throws; returns empty metadata if external APIs are unreachable.
     */
    suspend fun fetchExternalMeta(
        detail: FilmDetail,
        isSeries: Boolean,
        preparsed: NguonCParser.PreparsedDetail? = null,
        externalRefs: NguonCParser.SourceExternalRefs? = null,
        allowTitleSearch: Boolean = false,
    ): NguonCParser.ExternalMeta {
        val slugKey = detail.slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val effectiveRefs = externalRefs ?: slugKey?.let { key ->
            var packed = 0L
            var found = false
            var rawImdb: String? = null
            synchronized(hintLock) {
                val p = tmdbHints[key]
                if (p != null) {
                    packed = p
                    found = true
                    if (unpackTmdbId(p) <= 0) rawImdb = rawImdbHints[key]
                }
            }
            if (found) {
                NguonCParser.SourceExternalRefs(
                    tmdbId = unpackTmdbId(packed).takeIf { it > 0 },
                    tmdbType = unpackTmdbType(packed),
                    tmdbSeason = unpackTmdbSeason(packed).takeIf { it > 0 },
                    imdbId = rawImdb?.trim()?.takeIf { NguonCParser.isValidImdbIdFast(it) },
                )
            } else {
                null
            }
        }

        val hasDirectTmdbId = (effectiveRefs?.tmdbId ?: 0) > 0
        val hasValidImdbId = effectiveRefs?.imdbId?.trim()?.let { IMDB_ID_REGEX.matches(it) } == true
        if (!hasDirectTmdbId && !hasValidImdbId && !allowTitleSearch) {
            val genres = preparsed?.genres ?: detail.genres
            return NguonCParser.ExternalMeta(
                scoreOutOf10 = effectiveRefs?.knownScoreOutOf10?.takeIf { it in 0.1..10.0 },
                contentRating = NguonCParser.extractNormalizedContentRating(null, genres),
            )
        }

        val cacheKey = if (slugKey != null) {
            val searchSuffix = if (allowTitleSearch) "|ts" else ""
            "$slugKey|$isSeries|${effectiveRefs?.tmdbId ?: 0}|${effectiveRefs?.imdbId.orEmpty()}$searchSuffix"
        } else {
            null
        }

        if (cacheKey != null) {
            val now = System.currentTimeMillis()
            synchronized(externalMetaCacheLock) {
                val hit = externalMetaCache[cacheKey]
                if (hit != null) {
                    if (now < hit.expiresAtMs) return hit.meta
                    externalMetaCache.remove(cacheKey)
                }
            }
        }

        return try {
            if (cacheKey == null) {
                resolveExternalMetaInternal(detail, isSeries, preparsed, effectiveRefs, allowTitleSearch)
            } else {
                FastHttpClient.awaitCoalescedFlight(
                    key = cacheKey,
                    lock = inFlightLock,
                    map = inFlightExternalMeta,
                    scopeProvider = ::ensureIoScope,
                    fastPathCheck = {
                        val now = System.currentTimeMillis()
                        synchronized(externalMetaCacheLock) {
                            val hit = externalMetaCache[cacheKey]
                            if (hit != null && now < hit.expiresAtMs) hit.meta else null
                        }
                    },
                ) {
                    val resolved = resolveExternalMetaInternal(
                        detail = detail,
                        isSeries = isSeries,
                        preparsed = preparsed,
                        externalRefs = effectiveRefs,
                        allowTitleSearch = allowTitleSearch,
                    )
                    synchronized(externalMetaCacheLock) {
                        externalMetaCache[cacheKey] = ExternalMetaCacheEntry(
                            meta = resolved,
                            expiresAtMs = System.currentTimeMillis() + EXTERNAL_META_CACHE_TTL_MS,
                        )
                    }
                    resolved
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            logError(e)
            NguonCParser.ExternalMeta()
        }
    }

    private suspend fun resolveExternalMetaInternal(
        detail: FilmDetail,
        isSeries: Boolean,
        preparsed: NguonCParser.PreparsedDetail? = null,
        externalRefs: NguonCParser.SourceExternalRefs? = null,
        allowTitleSearch: Boolean = false,
    ): NguonCParser.ExternalMeta {
        val preferredType = if (isSeries) "tv" else "movie"
        val alternateType = if (isSeries) "movie" else "tv"
        val rawTmdbId = externalRefs?.tmdbId?.takeIf { it > 0 }
        val rawTmdbType = externalRefs?.tmdbType?.trim()?.lowercase(Locale.ROOT)
        val tmdbSeasonHint = externalRefs?.tmdbSeason?.takeIf { it > 0 }
        val imdbId = externalRefs?.imdbId?.trim()?.takeIf { IMDB_ID_REGEX.matches(it) }
        val expectedYear = NguonCParser.parseYear(detail.year)

        var resolvedType: String? = null
        var resolvedId: Int? = null
        var mediaBundleVi: ParsedTmdbMedia? = null

        // 1. Try direct TMDB ID on preferredType first; only call alternateType when preferredType 404s (primary == null)
        //    instead of firing an extra alternateType request just to fall back to primary anyway.
        if (rawTmdbId != null) {
            val primary = if (isSeries && (rawTmdbType == null || rawTmdbType == "tv")) {
                val inferredSeason = NguonCParser.inferTargetSeasonNumber(detail, tmdbSeasonHint)
                coroutineScope {
                    val seasonWarmJob = async { fetchTmdbSeason(rawTmdbId, inferredSeason, "vi-VN") }
                    val mediaRes = fetchTmdbMediaBundle(preferredType, rawTmdbId, "vi-VN")
                    if (mediaRes == null) seasonWarmJob.cancel()
                    mediaRes
                }
            } else {
                fetchTmdbMediaBundle(preferredType, rawTmdbId, "vi-VN")
            }

            if (primary != null) {
                resolvedType = preferredType
                resolvedId = rawTmdbId
                mediaBundleVi = primary
            } else {
                val secondary = fetchTmdbMediaBundle(alternateType, rawTmdbId, "vi-VN")
                if (secondary != null && isPlausibleTmdbMatch(secondary.media, detail, imdbId, expectedYear, strictWhenTypeDiffers = false)) {
                    resolvedType = alternateType
                    resolvedId = rawTmdbId
                    mediaBundleVi = secondary
                }
            }
        }

        // 2. Fallback to IMDb -> TMDB /find/{imdb_id}
        if (mediaBundleVi == null && imdbId != null) {
            val findUrl = "$TMDB_API_BASE_URL/find/$imdbId?api_key=$TMDB_API_KEY&external_source=imdb_id&language=vi-VN"
            val findResp = getParsedExternalCached(
                url = findUrl,
                ttlMs = EXTERNAL_META_CACHE_TTL_MS,
                streamParser = { stream -> runCatching { NguonCParser.mapper.readValue<TmdbFindResponse>(stream) }.getOrNull() },
                stringParser = { raw -> runCatching { NguonCParser.mapper.readValue<TmdbFindResponse>(raw) }.getOrNull() },
            )
            val hitPair: Pair<String, Int>? = if (isSeries) {
                findResp?.tvResults?.firstOrNull()?.id?.let { "tv" to it }
                    ?: findResp?.movieResults?.firstOrNull()?.id?.let { "movie" to it }
            } else {
                findResp?.movieResults?.firstOrNull()?.id?.let { "movie" to it }
                    ?: findResp?.tvResults?.firstOrNull()?.id?.let { "tv" to it }
            }
            if (hitPair != null) {
                mediaBundleVi = if (hitPair.first == "tv") {
                    val inferredSeason = NguonCParser.inferTargetSeasonNumber(detail, tmdbSeasonHint)
                    coroutineScope {
                        val seasonWarmJob = async { fetchTmdbSeason(hitPair.second, inferredSeason, "vi-VN") }
                        val res = fetchTmdbMediaBundle("tv", hitPair.second, "vi-VN")
                        if (res == null) seasonWarmJob.cancel()
                        res
                    }
                } else {
                    fetchTmdbMediaBundle(hitPair.first, hitPair.second, "vi-VN")
                }
                if (mediaBundleVi != null) {
                    resolvedType = hitPair.first
                    resolvedId = hitPair.second
                }
            }
        }

        // 3. Optional title + year search (disabled by default to prevent blind guessing and extra latency when tmdbId is absent)
        if (mediaBundleVi == null && allowTitleSearch) {
            val queryTitle = detail.originalName?.trim()?.takeIf { it.isNotBlank() }
                ?: detail.name?.trim()?.takeIf { it.isNotBlank() }
            if (queryTitle != null) {
                val encodedQ = URLEncoder.encode(queryTitle, "UTF-8")
                val yearParam = when {
                    expectedYear == null -> ""
                    preferredType == "movie" -> "&year=$expectedYear"
                    else -> "&first_air_date_year=$expectedYear"
                }
                val searchUrl = "$TMDB_API_BASE_URL/search/$preferredType?api_key=$TMDB_API_KEY&language=vi-VN&query=$encodedQ$yearParam"
                val firstId = getParsedExternalCached(
                    url = searchUrl,
                    ttlMs = EXTERNAL_META_CACHE_TTL_MS,
                    streamParser = { stream -> runCatching { NguonCParser.mapper.readValue<TmdbSearchResponse>(stream) }.getOrNull() },
                    stringParser = { raw -> runCatching { NguonCParser.mapper.readValue<TmdbSearchResponse>(raw) }.getOrNull() },
                )?.results?.firstOrNull()?.id
                if (firstId != null && firstId > 0) {
                    mediaBundleVi = if (preferredType == "tv") {
                        val inferredSeason = NguonCParser.inferTargetSeasonNumber(detail, tmdbSeasonHint)
                        coroutineScope {
                            val seasonWarmJob = async { fetchTmdbSeason(firstId, inferredSeason, "vi-VN") }
                            val res = fetchTmdbMediaBundle("tv", firstId, "vi-VN")
                            if (res == null) seasonWarmJob.cancel()
                            res
                        }
                    } else {
                        fetchTmdbMediaBundle(preferredType, firstId, "vi-VN")
                    }
                    if (mediaBundleVi != null) {
                        resolvedType = preferredType
                        resolvedId = firstId
                    }
                }
            }
        }

        val mediaVi = mediaBundleVi?.media
        val rawCast = mediaBundleVi?.topCast.orEmpty()
        val tmdbScore = mediaVi?.voteAverage?.takeIf {
            it in 0.1..10.0 && (mediaVi.voteCount ?: 0) > 0
        }
        val knownSourceScore = externalRefs?.knownScoreOutOf10?.takeIf { it in 0.1..10.0 }
        val hasKnownScore = tmdbScore != null || knownSourceScore != null
        val countries = preparsed?.countries ?: detail.countries
        val isAsianSeries = isSeries && isAsianContentCountries(countries)
        val sourceHasEpisodeTitles = preparsed?.hasSourceEpisodeTitles == true

        val needsEnCast = resolvedType != null &&
            resolvedId != null &&
            rawCast.any { NguonCParser.needsLatinScriptFallback(it.name) || NguonCParser.needsLatinScriptFallback(it.character) }
        val needsEagerCinemeta = imdbId != null &&
            !isAsianSeries &&
            (!hasKnownScore || (isSeries && resolvedType != "tv" && !sourceHasEpisodeTitles))
        val finalResolvedType = resolvedType
        val finalResolvedId = resolvedId
        val finalMediaVi = mediaVi

        // Execute independent post-mediaVi requests (en-US cast localization, TMDB season episodes,
        // and Cinemeta score/episode fallback) concurrently instead of waiting sequentially.
        val (englishCastById, tmdbEpisodesByNumber, eagerCinemeta) = coroutineScope {
            val enCastDeferred = async {
                if (needsEnCast) {
                    fetchTmdbCreditsMapOnly(finalResolvedType, finalResolvedId, "en-US")
                } else {
                    emptyMap()
                }
            }
            val seasonEpisodesDeferred = async {
                if (finalResolvedType == "tv" && finalResolvedId != null && finalMediaVi != null) {
                    fetchTvSeasonEpisodesMeta(detail, finalResolvedId, finalMediaVi, expectedYear, preparsed, tmdbSeasonHint)
                } else {
                    emptyMap()
                }
            }
            val cinemetaDeferred = async {
                if (needsEagerCinemeta) {
                    fetchCinemetaMeta(imdbId, isSeries)
                } else {
                    null
                }
            }
            Triple(enCastDeferred.await(), seasonEpisodesDeferred.await(), cinemetaDeferred.await())
        }

        val actors = buildTmdbActorsList(rawCast, englishCastById)
        val finalScore = tmdbScore ?: knownSourceScore ?: extractCinemetaImdbScore(eagerCinemeta)

        val genres = preparsed?.genres ?: detail.genres
        val contentRating = NguonCParser.extractNormalizedContentRating(mediaVi, genres)

        val backdropUrl = mediaVi?.backdropPath?.trim()?.takeIf { it.isNotBlank() }?.let { path ->
            if (path.startsWith("http", ignoreCase = true)) {
                path
            } else {
                "$TMDB_EPISODE_STILL_BASE_URL/${path.trimStart('/')}"
            }
        }

        val episodesByNumber: Map<Int, NguonCParser.EpisodeMeta> = if (
            isSeries &&
            !isAsianSeries &&
            !sourceHasEpisodeTitles &&
            imdbId != null &&
            (tmdbEpisodesByNumber.isEmpty() || tmdbEpisodesByNumber.values.none { !it.name.isNullOrBlank() })
        ) {
            val cm = eagerCinemeta ?: fetchCinemetaMeta(imdbId, isSeries = true)
            mergeCinemetaEpisodesFallback(detail, tmdbEpisodesByNumber, cm, tmdbSeasonHint)
        } else {
            tmdbEpisodesByNumber
        }

        return NguonCParser.ExternalMeta(
            actors = actors,
            scoreOutOf10 = finalScore,
            contentRating = contentRating,
            backdropUrl = backdropUrl,
            episodesByNumber = episodesByNumber,
        )
    }

    private fun isAsianContentCountries(countries: List<String>): Boolean {
        if (countries.isEmpty()) return false
        for (c in countries) {
            when (NguonCParser.foldVietnameseAscii(c)) {
                "trung quoc", "han quoc", "nhat ban", "thai lan", "dai loan", "hong kong", "viet nam",
                "china", "korea", "south korea", "japan", "thailand", "taiwan", "vietnam" -> return true
            }
        }
        return false
    }

    private suspend fun fetchTvSeasonEpisodesMeta(
        detail: FilmDetail,
        tmdbId: Int,
        mediaVi: TmdbMediaResponse,
        expectedYear: Int?,
        preparsed: NguonCParser.PreparsedDetail? = null,
        tmdbSeasonHint: Int? = null,
    ): Map<Int, NguonCParser.EpisodeMeta> {
        val positiveSeasonSummaries = mediaVi.seasons.orEmpty()
            .filter { (it.seasonNumber ?: 0) > 0 }
            .sortedBy { it.seasonNumber }
        val positiveSeasons = positiveSeasonSummaries
            .mapNotNull { it.seasonNumber }
            .distinct()
        val targetSeason = resolveTargetTmdbSeason(
            detail = detail,
            mediaVi = mediaVi,
            positiveSeasonSummaries = positiveSeasonSummaries,
            positiveSeasons = positiveSeasons,
            expectedYear = expectedYear,
            tmdbSeasonHint = tmdbSeasonHint,
        )

        val minNguonCEp: Int
        val maxNguonCEp: Int
        if (preparsed != null) {
            minNguonCEp = preparsed.minEpisodeNumber
            maxNguonCEp = preparsed.maxEpisodeNumber
        } else {
            val nguonCEpNums = detail.episodes.orEmpty()
                .flatMap { it.items.orEmpty() }
                .mapNotNull { item ->
                    NguonCParser.normalizeEpisodeSpec(
                        item.episodeName?.trim().orEmpty(),
                        item.episodeSlug?.trim().orEmpty(),
                    ).episodeNumber?.takeIf { it > 0 }
                }
            minNguonCEp = nguonCEpNums.minOrNull() ?: 1
            maxNguonCEp = nguonCEpNums.maxOrNull() ?: 0
        }

        val primaryLoaded = fetchTmdbSeasonWithLanguageFallback(tmdbId, targetSeason) ?: return emptyMap()
        val arcStartEp = detectContinuousSeasonArcStartEpisode(
            detail = detail,
            targetSeason = targetSeason,
            expectedYear = expectedYear,
            minNguonCEp = minNguonCEp,
            maxNguonCEp = maxNguonCEp,
            rawViEpisodes = primaryLoaded.rawViEpisodes,
            tmdbSeasonHint = tmdbSeasonHint,
        )

        val result = LinkedHashMap<Int, NguonCParser.EpisodeMeta>()
        if (arcStartEp > 1) {
            for ((epNum, meta) in primaryLoaded.mappedByEpNum) {
                if (epNum >= arcStartEp) {
                    result[epNum - arcStartEp + 1] = meta
                }
            }
            return result
        }

        var highestEpInPrimary = 0
        for ((epNum, meta) in primaryLoaded.mappedByEpNum) {
            if (epNum > highestEpInPrimary) highestEpInPrimary = epNum
            result[epNum] = meta
        }

        // Handle continuous numbering across TMDB seasons (e.g. Nguồn C lists Ep 1..24 continuously while TMDB split S1=1..12, S2=1..12)
        if (targetSeason == 1 && highestEpInPrimary > 0 && maxNguonCEp > highestEpInPrimary) {
            var offset = highestEpInPrimary
            val nextSeasons = positiveSeasons.filter { it > 1 }.take(2)
            for (nextSeasonNum in nextSeasons) {
                if (offset >= maxNguonCEp) break
                val nextLoaded = fetchTmdbSeasonWithLanguageFallback(tmdbId, nextSeasonNum) ?: break
                var maxInThis = 0
                for ((epNum, meta) in nextLoaded.mappedByEpNum) {
                    if (epNum > maxInThis) maxInThis = epNum
                    val continuousNum = offset + epNum
                    if (!result.containsKey(continuousNum)) {
                        result[continuousNum] = meta
                    }
                }
                if (maxInThis <= 0) break
                offset += maxInThis
            }
        }

        return result
    }

    private fun resolveTargetTmdbSeason(
        detail: FilmDetail,
        mediaVi: TmdbMediaResponse,
        positiveSeasonSummaries: List<TmdbSeasonSummary>,
        positiveSeasons: List<Int>,
        expectedYear: Int?,
        tmdbSeasonHint: Int? = null,
    ): Int {
        val inferredSeason = NguonCParser.inferTargetSeasonNumber(detail, tmdbSeasonHint)
        if (positiveSeasons.isEmpty()) return inferredSeason
        if (NguonCParser.hasExplicitSeasonMarker(detail, tmdbSeasonHint)) {
            return when {
                inferredSeason in positiveSeasons -> inferredSeason
                1 in positiveSeasons -> 1
                else -> positiveSeasons.first()
            }
        }

        // When title uses an arc subtitle without "Phần N"/"Season N", match multi-season shows by arc name or release year
        if (positiveSeasonSummaries.size > 1 && expectedYear != null) {
            val s1Summary = positiveSeasonSummaries.firstOrNull { it.seasonNumber == 1 }
            val s1Year = NguonCParser.parseYear(s1Summary?.airDate) ?: NguonCParser.parseYear(mediaVi.firstAirDate)
            if (s1Year != null && expectedYear - s1Year >= 2) {
                val foldedTitles = listOfNotNull(detail.name, detail.originalName)
                    .map { NguonCParser.foldVietnameseAscii(it) }
                    .filter { it.isNotEmpty() }
                val byNameAndYear = positiveSeasonSummaries.firstOrNull { s ->
                    val sn = s.seasonNumber ?: 0
                    val foldedSeasonName = NguonCParser.foldVietnameseAscii(s.name)
                    sn > 1 &&
                        foldedSeasonName.length >= 4 &&
                        !foldedSeasonName.startsWith("season ") &&
                        !foldedSeasonName.startsWith("mua ") &&
                        !foldedSeasonName.startsWith("phan ") &&
                        foldedTitles.any { t -> t.contains(foldedSeasonName) }
                }
                if (byNameAndYear?.seasonNumber != null) return byNameAndYear.seasonNumber

                val byExactYear = positiveSeasonSummaries.filter { s ->
                    (s.seasonNumber ?: 0) > 1 && NguonCParser.parseYear(s.airDate) == expectedYear
                }
                if (byExactYear.size == 1 && byExactYear.first().seasonNumber != null) {
                    return byExactYear.first().seasonNumber!!
                }
            }
        }

        return when {
            inferredSeason in positiveSeasons -> inferredSeason
            1 in positiveSeasons -> 1
            else -> positiveSeasons.first()
        }
    }

    private fun detectContinuousSeasonArcStartEpisode(
        detail: FilmDetail,
        targetSeason: Int,
        expectedYear: Int?,
        minNguonCEp: Int,
        maxNguonCEp: Int,
        rawViEpisodes: List<TmdbEpisodeItem>,
        tmdbSeasonHint: Int? = null,
    ): Int {
        if (targetSeason != 1 || expectedYear == null || NguonCParser.hasExplicitSeasonMarker(detail, tmdbSeasonHint)) return 1
        val declaredTotal = NguonCParser.parsePositiveInt(detail.totalEpisodes) ?: maxNguonCEp
        val arcSpan = maxOf(maxNguonCEp, declaredTotal)
        if (minNguonCEp != 1 || arcSpan !in 1..30 || rawViEpisodes.size < arcSpan + 10) return 1

        val ordered = rawViEpisodes
            .filter { (it.episodeNumber ?: 0) > 0 }
            .sortedBy { it.episodeNumber }
        if (ordered.size < arcSpan + 10) return 1

        val ep1Year = NguonCParser.parseYear(ordered.first().airDate) ?: return 1
        if (expectedYear - ep1Year < 2) return 1

        val minBreakMs = 60L * 24L * 60L * 60L * 1000L
        for (idx in 1 until ordered.size) {
            val prev = ordered[idx - 1]
            val curr = ordered[idx]
            val currEpNum = curr.episodeNumber ?: continue
            val currYear = NguonCParser.parseYear(curr.airDate) ?: continue
            if (currYear != expectedYear) continue
            val prevMs = NguonCParser.parseIsoDateToEpochMs(prev.airDate)
            val currMs = NguonCParser.parseIsoDateToEpochMs(curr.airDate)
            val hasSeasonBreak = prevMs != null && currMs != null && (currMs - prevMs) >= minBreakMs
            val remainingCount = ordered.size - idx
            if (hasSeasonBreak && remainingCount >= maxNguonCEp.coerceAtLeast(1)) {
                return currEpNum
            }
        }
        return 1
    }

    private data class LoadedTmdbSeason(
        val rawViEpisodes: List<TmdbEpisodeItem>,
        val mappedByEpNum: LinkedHashMap<Int, NguonCParser.EpisodeMeta>,
    )

    private suspend fun fetchTmdbSeasonWithLanguageFallback(
        tmdbId: Int,
        seasonNumber: Int,
    ): LoadedTmdbSeason? {
        val viSeason = fetchTmdbSeason(tmdbId, seasonNumber, "vi-VN") ?: return null
        val viEpisodes = viSeason.episodes.orEmpty()
        if (viEpisodes.isEmpty()) {
            return LoadedTmdbSeason(rawViEpisodes = emptyList(), mappedByEpNum = LinkedHashMap())
        }

        // Normalize each vi-VN episode title ONCE (instead of twice) and decide en-US fallback in the same pass.
        val preCleanedViTitles = arrayOfNulls<String>(viEpisodes.size)
        val viNeedsLatinFlags = BooleanArray(viEpisodes.size)
        var needsEnglishTitles = false

        for (i in viEpisodes.indices) {
            val ep = viEpisodes[i]
            val epNum = ep.episodeNumber?.takeIf { it > 0 } ?: continue
            val cleanVi = NguonCParser.normalizeExternalEpisodeTitle(ep.name, epNum)
            preCleanedViTitles[i] = cleanVi
            val needsLatin = cleanVi == null || NguonCParser.needsLatinScriptFallback(cleanVi)
            viNeedsLatinFlags[i] = needsLatin
            if (needsLatin) needsEnglishTitles = true
        }

        val enByEpNum: Map<Int, TmdbEpisodeItem> = if (needsEnglishTitles) {
            val enEps = fetchTmdbSeason(tmdbId, seasonNumber, "en-US")?.episodes.orEmpty()
            if (enEps.isEmpty()) {
                emptyMap()
            } else {
                val map = HashMap<Int, TmdbEpisodeItem>(enEps.size * 2)
                for (ep in enEps) {
                    val n = ep.episodeNumber
                    if (n != null && n > 0 && !map.containsKey(n)) {
                        map[n] = ep
                    }
                }
                map
            }
        } else {
            emptyMap()
        }

        val mapped = LinkedHashMap<Int, NguonCParser.EpisodeMeta>(viEpisodes.size)
        for (i in viEpisodes.indices) {
            val epVi = viEpisodes[i]
            val epNum = epVi.episodeNumber?.takeIf { it > 0 } ?: continue
            val epEn = if (enByEpNum.isEmpty()) null else enByEpNum[epNum]
            mapped[epNum] = mapTmdbEpisodeItem(
                epVi = epVi,
                epNum = epNum,
                cleanViTitle = preCleanedViTitles[i],
                viNeedsLatin = viNeedsLatinFlags[i],
                epEn = epEn,
            )
        }
        return LoadedTmdbSeason(rawViEpisodes = viEpisodes, mappedByEpNum = mapped)
    }

    private fun mapTmdbEpisodeItem(
        epVi: TmdbEpisodeItem,
        epNum: Int,
        cleanViTitle: String?,
        viNeedsLatin: Boolean,
        epEn: TmdbEpisodeItem? = null,
    ): NguonCParser.EpisodeMeta {
        val resolvedTitle = if (cleanViTitle != null && !viNeedsLatin) {
            cleanViTitle
        } else {
            val cleanEnTitle = if (epEn != null) NguonCParser.normalizeExternalEpisodeTitle(epEn.name, epNum) else null
            if (cleanEnTitle != null && !NguonCParser.needsLatinScriptFallback(cleanEnTitle)) cleanEnTitle else null
        }

        val stillPath = epVi.stillPath?.trim()?.takeIf { it.isNotBlank() }
            ?: epEn?.stillPath?.trim()?.takeIf { it.isNotBlank() }
        val stillUrl = stillPath?.let { path ->
            if (path.startsWith("http", ignoreCase = true)) {
                path
            } else {
                "$TMDB_EPISODE_STILL_BASE_URL/${path.trimStart('/')}"
            }
        }
        val epScore = epVi.voteAverage?.takeIf {
            it in 0.1..10.0 && (epVi.voteCount ?: 0) > 0
        }
        return NguonCParser.EpisodeMeta(
            name = resolvedTitle,
            posterUrl = stillUrl,
            description = NguonCParser.cleanHtmlDescription(epVi.overview),
            scoreOutOf10 = epScore,
            airDateEpochMs = NguonCParser.parseIsoDateToEpochMs(epVi.airDate),
            runTimeMinutes = epVi.runtime?.takeIf { it in 1..300 }
                ?: epEn?.runtime?.takeIf { it in 1..300 },
        )
    }

    private fun mergeCinemetaEpisodesFallback(
        detail: FilmDetail,
        baseEpisodes: Map<Int, NguonCParser.EpisodeMeta>,
        cinemetaMeta: CinemetaMeta?,
        tmdbSeasonHint: Int? = null,
    ): Map<Int, NguonCParser.EpisodeMeta> {
        val videos = cinemetaMeta?.videos?.takeIf { it.isNotEmpty() } ?: return baseEpisodes
        val targetSeason = NguonCParser.inferTargetSeasonNumber(detail, tmdbSeasonHint)
        val seasonVideos = videos.filter { (it.season ?: 1) == targetSeason }
            .ifEmpty { videos.filter { (it.season ?: 0) > 0 } }
        if (seasonVideos.isEmpty()) return baseEpisodes

        val merged = LinkedHashMap<Int, NguonCParser.EpisodeMeta>(baseEpisodes)
        for (v in seasonVideos) {
            val epNum = (v.episode ?: v.number)?.takeIf { it > 0 } ?: continue
            val rawTitle = v.name?.trim()?.takeIf { it.isNotBlank() }
                ?: v.title?.trim()?.takeIf { it.isNotBlank() }
            val cleanTitle = NguonCParser.normalizeExternalEpisodeTitle(rawTitle, epNum)
                ?.takeIf { !NguonCParser.needsLatinScriptFallback(it) }
            val thumb = v.thumbnail?.trim()?.takeIf { it.startsWith("http", ignoreCase = true) }
            val airMs = NguonCParser.parseIsoDateToEpochMs(v.released)
            val existing = merged[epNum]
            if (existing == null) {
                merged[epNum] = NguonCParser.EpisodeMeta(
                    name = cleanTitle,
                    posterUrl = thumb,
                    description = NguonCParser.cleanHtmlDescription(v.overview),
                    airDateEpochMs = airMs,
                )
            } else if (existing.name.isNullOrBlank() && cleanTitle != null) {
                merged[epNum] = existing.copy(
                    name = cleanTitle,
                    posterUrl = existing.posterUrl ?: thumb,
                    airDateEpochMs = existing.airDateEpochMs ?: airMs,
                )
            }
        }
        return merged
    }

    private suspend fun fetchTmdbSeason(
        tmdbId: Int,
        seasonNumber: Int,
        language: String,
    ): TmdbSeasonDetailResponse? {
        val url = "$TMDB_API_BASE_URL/tv/$tmdbId/season/$seasonNumber?api_key=$TMDB_API_KEY&language=$language"
        return getParsedExternalCached(
            url = url,
            ttlMs = EXTERNAL_META_CACHE_TTL_MS,
            streamParser = { stream -> runCatching { NguonCParser.mapper.readValue<TmdbSeasonDetailResponse>(stream) }.getOrNull() },
            stringParser = { body -> runCatching { NguonCParser.mapper.readValue<TmdbSeasonDetailResponse>(body) }.getOrNull() },
        )
    }

    private data class RawCastEntry(
        val personId: Int,
        val name: String,
        val profilePath: String?,
        val character: String?,
        val order: Int,
    )

    private fun extractMergedTmdbCast(media: TmdbMediaResponse?): List<RawCastEntry> {
        if (media == null) return emptyList()
        val regularCast = media.credits?.cast
        val aggregateCast = media.aggregateCredits?.cast
        if (regularCast.isNullOrEmpty() && aggregateCast.isNullOrEmpty()) return emptyList()

        val merged = LinkedHashMap<Int, RawCastEntry>(48)
        val topOrders = IntArray(MAX_CAST_MEMBERS) { Int.MAX_VALUE }
        var topCount = 0
        var syntheticId = -1

        fun recordOrder(candOrder: Int) {
            if (topCount < MAX_CAST_MEMBERS) {
                var pos = topCount
                while (pos > 0 && topOrders[pos - 1] > candOrder) {
                    topOrders[pos] = topOrders[pos - 1]
                    pos--
                }
                topOrders[pos] = candOrder
                topCount++
            } else if (candOrder < topOrders[MAX_CAST_MEMBERS - 1]) {
                var pos = MAX_CAST_MEMBERS - 1
                while (pos > 0 && topOrders[pos - 1] > candOrder) {
                    topOrders[pos] = topOrders[pos - 1]
                    pos--
                }
                topOrders[pos] = candOrder
            }
        }

        if (!regularCast.isNullOrEmpty()) {
            for ((idx, c) in regularCast.withIndex()) {
                val candOrder = c.order ?: idx
                val existingPid = c.id
                val isUpdate = existingPid != null && merged.containsKey(existingPid)
                if (!isUpdate && topCount >= MAX_CAST_MEMBERS && candOrder >= topOrders[MAX_CAST_MEMBERS - 1]) {
                    continue
                }
                val name = c.name?.trim()?.takeIf { it.isNotBlank() }
                    ?: c.originalName?.trim()?.takeIf { it.isNotBlank() }
                    ?: continue
                val pid = existingPid ?: syntheticId--
                merged[pid] = RawCastEntry(
                    personId = pid,
                    name = name,
                    profilePath = c.profilePath?.trim()?.takeIf { it.isNotBlank() },
                    character = NguonCParser.cleanCharacterRoleName(c.character),
                    order = candOrder,
                )
                if (!isUpdate) recordOrder(candOrder)
            }
        }

        if (!aggregateCast.isNullOrEmpty()) {
            for ((idx, ac) in aggregateCast.withIndex()) {
                val existing = if (ac.id != null) merged[ac.id] else null
                if (existing != null) {
                    if (existing.character.isNullOrBlank()) {
                        val roleChar = ac.roles.orEmpty()
                            .firstNotNullOfOrNull { r -> NguonCParser.cleanCharacterRoleName(r.character) }
                        if (!roleChar.isNullOrBlank()) {
                            merged[existing.personId] = existing.copy(character = roleChar)
                        }
                    }
                    continue
                }

                val candOrder = ac.order ?: (1000 + idx)
                // Top-K stable-sort cutoff: once 24 earlier cast members have order <= K, any later guest
                // with candOrder >= K is mathematically guaranteed to fall outside `.sortedBy { it.order }.take(24)`.
                if (topCount >= MAX_CAST_MEMBERS && candOrder >= topOrders[MAX_CAST_MEMBERS - 1]) {
                    continue
                }

                val name = ac.name?.trim()?.takeIf { it.isNotBlank() }
                    ?: ac.originalName?.trim()?.takeIf { it.isNotBlank() }
                    ?: continue
                val pid = ac.id ?: syntheticId--
                val roleChar = ac.roles.orEmpty()
                    .firstNotNullOfOrNull { r -> NguonCParser.cleanCharacterRoleName(r.character) }
                merged[pid] = RawCastEntry(
                    personId = pid,
                    name = name,
                    profilePath = ac.profilePath?.trim()?.takeIf { it.isNotBlank() },
                    character = roleChar,
                    order = candOrder,
                )
                recordOrder(candOrder)
            }
        }

        return merged.values
            .sortedBy { it.order }
            .take(MAX_CAST_MEMBERS)
    }

    private fun buildTmdbActorsList(
        viCast: List<RawCastEntry>,
        enCastById: Map<Int, RawCastEntry>,
    ): List<ActorData> {
        if (viCast.isEmpty()) return emptyList()

        val localized = viCast.map { entry ->
            val en = enCastById[entry.personId]
            val finalName = if (NguonCParser.needsLatinScriptFallback(entry.name) &&
                en != null &&
                !NguonCParser.needsLatinScriptFallback(en.name)
            ) {
                en.name
            } else {
                entry.name
            }

            val finalRole = when {
                !entry.character.isNullOrBlank() && !NguonCParser.needsLatinScriptFallback(entry.character) ->
                    entry.character
                en != null && !en.character.isNullOrBlank() && !NguonCParser.needsLatinScriptFallback(en.character) ->
                    en.character
                else -> entry.character
            }

            val imageUrl = entry.profilePath?.let { path ->
                if (path.startsWith("http", ignoreCase = true)) {
                    path
                } else {
                    "$TMDB_IMAGE_BASE_URL/${path.trimStart('/')}"
                }
            }

            ActorData(
                actor = Actor(name = finalName, image = imageUrl),
                roleString = finalRole,
            )
        }

        // Cloudstream's ResultViewModel2Kt.toResultData ONLY renders the circular ActorAdaptor carousel
        // when `actors.firstOrNull()?.actor?.image?.isNotBlank() == true`.
        // Putting photo-bearing cast ahead of photo-less extras guarantees the avatar UI is always enabled.
        val (withPhoto, withoutPhoto) = localized.partition { !it.actor.image.isNullOrBlank() }
        return if (withPhoto.isNotEmpty()) {
            withPhoto + withoutPhoto
        } else {
            localized
        }
    }

    private fun toParsedTmdbMedia(parsed: TmdbMediaResponse?): ParsedTmdbMedia? {
        val valid = parsed?.takeIf { (it.id ?: 0) > 0 } ?: return null
        val topCast = extractMergedTmdbCast(valid)
        // Drop credits trees from cached heap once top-10 cast is extracted
        return ParsedTmdbMedia(
            media = valid.copy(credits = null, aggregateCredits = null),
            topCast = topCast,
        )
    }

    private suspend fun fetchTmdbMediaBundle(
        mediaType: String,
        tmdbId: Int,
        language: String,
    ): ParsedTmdbMedia? {
        val append = if (mediaType == "tv") {
            "credits,content_ratings"
        } else {
            "credits,release_dates"
        }
        val url = "$TMDB_API_BASE_URL/$mediaType/$tmdbId?api_key=$TMDB_API_KEY&language=$language&append_to_response=$append"
        return getParsedExternalCached(
            url = url,
            ttlMs = EXTERNAL_META_CACHE_TTL_MS,
            streamParser = { stream -> toParsedTmdbMedia(runCatching { NguonCParser.mapper.readValue<TmdbMediaResponse>(stream) }.getOrNull()) },
            stringParser = { body -> toParsedTmdbMedia(runCatching { NguonCParser.mapper.readValue<TmdbMediaResponse>(body) }.getOrNull()) },
        )
    }

    private fun toParsedTmdbCredits(tmdbId: Int, credits: TmdbCreditsResponse?): ParsedTmdbCredits? {
        if (credits == null) return null
        val topCast = extractMergedTmdbCast(TmdbMediaResponse(id = tmdbId, credits = credits))
        return ParsedTmdbCredits(
            topCast = topCast,
            byPersonId = if (topCast.isEmpty()) emptyMap() else topCast.associateBy { it.personId },
        )
    }

    private suspend fun fetchTmdbCreditsParsed(
        mediaType: String,
        tmdbId: Int,
        language: String,
    ): ParsedTmdbCredits? {
        val normalizedType = if (mediaType == "tv") "tv" else "movie"
        val url = "$TMDB_API_BASE_URL/$normalizedType/$tmdbId/credits?api_key=$TMDB_API_KEY&language=$language"
        return getParsedExternalCached(
            url = url,
            ttlMs = EXTERNAL_META_CACHE_TTL_MS,
            streamParser = { stream -> toParsedTmdbCredits(tmdbId, runCatching { NguonCParser.mapper.readValue<TmdbCreditsResponse>(stream) }.getOrNull()) },
            stringParser = { body -> toParsedTmdbCredits(tmdbId, runCatching { NguonCParser.mapper.readValue<TmdbCreditsResponse>(body) }.getOrNull()) },
        )
    }

    private suspend fun fetchTmdbCreditsMapOnly(
        mediaType: String,
        tmdbId: Int,
        language: String,
    ): Map<Int, RawCastEntry> {
        return fetchTmdbCreditsParsed(mediaType, tmdbId, language)?.byPersonId.orEmpty()
    }

    private suspend fun fetchCinemetaMeta(
        imdbId: String?,
        isSeries: Boolean,
    ): CinemetaMeta? {
        if (imdbId.isNullOrBlank()) return null
        val typePath = if (isSeries) "series" else "movie"
        val url = "$CINEMETA_BASE_URL/meta/$typePath/$imdbId.json"
        return getParsedExternalCached(
            url = url,
            ttlMs = EXTERNAL_META_CACHE_TTL_MS,
            timeoutSec = CINEMETA_TIMEOUT_SECONDS,
            streamParser = { stream -> runCatching { NguonCParser.mapper.readValue<CinemetaResponse>(stream) }.getOrNull()?.meta },
            stringParser = { body -> runCatching { NguonCParser.mapper.readValue<CinemetaResponse>(body) }.getOrNull()?.meta },
        )
    }

    private fun extractCinemetaImdbScore(meta: CinemetaMeta?): Double? {
        return meta?.imdbRating?.trim()?.toDoubleOrNull()?.takeIf { it in 0.1..10.0 }
    }

    private fun isPlausibleTmdbMatch(
        tmdb: TmdbMediaResponse,
        detail: FilmDetail,
        imdbId: String?,
        expectedYear: Int?,
        strictWhenTypeDiffers: Boolean,
    ): Boolean {
        if (!imdbId.isNullOrBlank() && !tmdb.imdbId.isNullOrBlank()) {
            return tmdb.imdbId.equals(imdbId, ignoreCase = true)
        }
        if (!strictWhenTypeDiffers) return true

        val tmdbYear = NguonCParser.parseYear(tmdb.releaseDate ?: tmdb.firstAirDate)
        if (expectedYear != null && tmdbYear != null && kotlin.math.abs(expectedYear - tmdbYear) <= 1) {
            return true
        }

        val detailTitles = listOfNotNull(detail.name, detail.originalName)
            .map { NguonCParser.foldVietnameseAscii(it) }
            .filter { it.isNotEmpty() }
        val tmdbTitles = listOfNotNull(tmdb.title, tmdb.originalTitle, tmdb.name, tmdb.originalName)
            .map { NguonCParser.foldVietnameseAscii(it) }
            .filter { it.isNotEmpty() }

        return detailTitles.any { dt -> tmdbTitles.any { tt -> dt == tt || dt.contains(tt) || tt.contains(dt) } }
    }

    private suspend fun <T : Any> getParsedExternalCached(
        url: String,
        ttlMs: Long,
        timeoutSec: Long = EXTERNAL_META_TIMEOUT_SECONDS,
        maxAttempts: Int = 1,
        streamParser: (InputStream) -> T?,
        stringParser: (String) -> T?,
    ): T? {
        val entry = getParsedOrStreamEntryCached(
            url = url,
            ttlMs = ttlMs,
            timeoutSec = timeoutSec,
            maxAttempts = maxAttempts,
            allowDiskCache = true,
            streamParser = streamParser,
            stringParser = stringParser,
        ) ?: return null
        @Suppress("UNCHECKED_CAST")
        return entry.parsed as? T
    }

    /**
     * Fetches and stream-parses a list/search endpoint with in-flight deduplication ONLY
     * (does not duplicate list storage in [metadataCache], as [PreparedCatalogPageCache] already
     * memoizes final mapped `List<SearchResponse>` + `hasNext`).
     */
    private suspend fun fetchListCoalesced(
        url: String,
        catalogPath: String? = null,
        recordHints: Boolean = true,
        includeOriginName: Boolean = false,
        isPrefetch: Boolean = false,
    ): FilmListResponse? {
        return FastHttpClient.awaitCoalescedFlight(
            key = url,
            lock = inFlightLock,
            map = inFlightListRequests,
            scopeProvider = ::ensureIoScope,
            backgroundPinned = isPrefetch,
        ) {
            val hintSink = if (recordHints) this@NguonCApi else null
            if (httpFetcher != null) {
                val raw = fetchWithSingleRetry(url, REQUEST_TIMEOUT_SECONDS, MAX_ATTEMPTS)
                NguonCParser.parseListResponse(
                    json = raw,
                    catalogPath = catalogPath,
                    hintSink = hintSink,
                    includeOriginName = includeOriginName,
                )
            } else {
                fetchListStreamWithSingleRetry(
                    url = url,
                    catalogPath = catalogPath,
                    hintSink = hintSink,
                    includeOriginName = includeOriginName,
                )
            }
        }
    }

    private suspend fun fetchListStreamWithSingleRetry(
        url: String,
        catalogPath: String? = null,
        hintSink: NguonCApi? = null,
        includeOriginName: Boolean = false,
    ): FilmListResponse? {
        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            when (
                val outcome = FastHttpClient.executeStreamingGet(
                    url = url,
                    headers = nguonCOkHeaders,
                    timeoutSec = REQUEST_TIMEOUT_SECONDS,
                    allowDiskCache = false,
                    streamParser = { stream ->
                        NguonCParser.parseListStream(
                            inputStream = stream,
                            catalogPath = catalogPath,
                            hintSink = hintSink,
                            includeOriginName = includeOriginName,
                        )
                    },
                )
            ) {
                is FastHttpClient.StreamOutcome.Success -> return outcome.data
                is FastHttpClient.StreamOutcome.HttpError -> {
                    when (outcome.code) {
                        500, 502, 503, 504 -> if (attempt < MAX_ATTEMPTS) delay(RETRY_DELAY_MS)
                        else -> return null
                    }
                }
                FastHttpClient.StreamOutcome.InvalidBody -> return null
                FastHttpClient.StreamOutcome.NetworkFailure -> {
                    if (attempt < MAX_ATTEMPTS) delay(RETRY_DELAY_MS)
                }
            }
        }
        return null
    }

    private suspend fun <T : Any> getParsedOrStreamEntryCached(
        url: String,
        ttlMs: Long,
        timeoutSec: Long,
        maxAttempts: Int,
        allowDiskCache: Boolean,
        streamParser: (InputStream) -> T?,
        stringParser: (String) -> T?,
    ): CacheEntry? {
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val hit = metadataCache[url]
            if (hit != null) {
                if (now < hit.expiresAtMs) {
                    return hit
                } else {
                    metadataCache.remove(url)
                }
            }
        }

        return FastHttpClient.awaitCoalescedFlight(
            key = url,
            lock = inFlightLock,
            map = inFlightRequests,
            scopeProvider = ::ensureIoScope,
            fastPathCheck = {
                val recheckNow = System.currentTimeMillis()
                synchronized(cacheLock) {
                    val hit = metadataCache[url]
                    if (hit != null && recheckNow < hit.expiresAtMs) hit else null
                }
            },
        ) {
            val parsedObj: T? = if (httpFetcher != null) {
                val fetched = fetchWithSingleRetry(url, timeoutSec, maxAttempts)
                if (fetched != null) stringParser(fetched) else null
            } else {
                fetchStreamObjectWithRetry(
                    url = url,
                    okHeaders = if (allowDiskCache) externalOkHeaders else nguonCOkHeaders,
                    timeoutSec = timeoutSec,
                    maxAttempts = maxAttempts,
                    allowDiskCache = allowDiskCache,
                    streamParser = streamParser,
                )
            }
            if (parsedObj != null) {
                val entry = CacheEntry(
                    body = null,
                    expiresAtMs = System.currentTimeMillis() + ttlMs.coerceAtLeast(0L),
                    parsed = parsedObj,
                )
                if (ttlMs > 0L) {
                    synchronized(cacheLock) {
                        metadataCache[url] = entry
                    }
                }
                entry
            } else {
                null
            }
        }
    }

    private suspend fun <T : Any> fetchStreamObjectWithRetry(
        url: String,
        okHeaders: okhttp3.Headers,
        timeoutSec: Long,
        maxAttempts: Int,
        allowDiskCache: Boolean,
        streamParser: (InputStream) -> T?,
    ): T? {
        var attempt = 0
        while (attempt < maxAttempts) {
            attempt++
            when (
                val outcome = FastHttpClient.executeStreamingGet(
                    url = url,
                    headers = okHeaders,
                    timeoutSec = timeoutSec,
                    allowDiskCache = allowDiskCache,
                    streamParser = streamParser,
                )
            ) {
                is FastHttpClient.StreamOutcome.Success -> return outcome.data
                is FastHttpClient.StreamOutcome.HttpError -> {
                    when (outcome.code) {
                        500, 502, 503, 504 -> if (attempt < maxAttempts) delay(RETRY_DELAY_MS)
                        else -> return null
                    }
                }
                FastHttpClient.StreamOutcome.InvalidBody -> return null
                FastHttpClient.StreamOutcome.NetworkFailure -> {
                    if (attempt < maxAttempts) delay(RETRY_DELAY_MS)
                }
            }
        }
        return null
    }

    private suspend fun fetchWithSingleRetry(
        url: String,
        timeoutSec: Long = REQUEST_TIMEOUT_SECONDS,
        maxAttempts: Int = MAX_ATTEMPTS,
    ): String? {
        val isExternalApi = !url.startsWith(apiBaseUrl, ignoreCase = true)
        val headers = if (isExternalApi) externalApiHeaders else nguonCHeaders

        var attempt = 0
        while (attempt < maxAttempts) {
            attempt++
            try {
                val result = performGet(url, headers, timeoutSec, allowDiskCache = isExternalApi)
                when (result.code) {
                    200 -> {
                        val raw = result.body
                        return raw.takeIf { isLikelyJsonBody(it) }
                    }
                    // Client errors (404 missing movie/filter, 422 invalid param) or rate limit 429: do not hammer
                    400, 401, 403, 404, 422, 429 -> return null
                    500, 502, 503, 504 -> {
                        if (attempt < maxAttempts) {
                            delay(RETRY_DELAY_MS)
                        }
                    }
                    else -> return null
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                if (attempt < maxAttempts) {
                    delay(RETRY_DELAY_MS)
                }
            }
        }
        return null
    }

    private suspend fun performGet(
        url: String,
        headers: Map<String, String>,
        timeoutSec: Long,
        allowDiskCache: Boolean = false,
    ): HttpResult {
        val custom = httpFetcher
        if (custom != null) {
            return custom(url, headers, timeoutSec)
        }
        val okHeaders = if (allowDiskCache) externalOkHeaders else nguonCOkHeaders
        return FastHttpClient.executeTextGet(
            url = url,
            headers = okHeaders,
            timeoutSec = timeoutSec,
            allowDiskCache = allowDiskCache,
        )
    }

    companion object {
        const val DEFAULT_SITE_URL = "https://phim.nguonc.com"
        const val DEFAULT_API_BASE_URL = "https://phim.nguonc.com/api"
        val USER_AGENT: String = CLOUDSTREAM_USER_AGENT.ifBlank {
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        }

        private const val REQUEST_TIMEOUT_SECONDS = 15L
        private const val EXTERNAL_META_TIMEOUT_SECONDS = 6L
        private const val CINEMETA_TIMEOUT_SECONDS = 3L
        private const val MAX_ATTEMPTS = 2
        private const val RETRY_DELAY_MS = 450L
        private const val MAX_CACHE_ENTRIES = 64
        private const val MAX_EXTERNAL_META_CACHE_ENTRIES = 48
        private const val MAX_DETAIL_HINTS = 256
        private const val MAX_IMDB_FALLBACK_HINTS = 64
        private const val DETAIL_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val EXTERNAL_META_CACHE_TTL_MS = 30 * 60 * 1000L
        const val MAX_CAST_MEMBERS = 10

        private const val HINT_TMDB_ID_MASK = 0x7FFF_FFFFL
        private const val HINT_FLAG_IS_SERIES = 1L shl 32
        private const val HINT_FLAG_TYPE_TV = 1L shl 33
        private const val HINT_FLAG_TYPE_MOVIE = 1L shl 34
        private const val HINT_FLAG_TYPE_UNKNOWN = 1L shl 35
        private const val HINT_SEASON_SHIFT = 40
        private const val HINT_SEASON_MASK = 0xFFFFL

        fun packTmdbHint(
            tmdbId: Int,
            likelyIsSeries: Boolean,
            tmdbType: String? = null,
            tmdbSeason: Int = 0,
            typeKnown: Boolean = true,
        ): Long {
            var packed = (tmdbId.coerceAtLeast(0).toLong()) and HINT_TMDB_ID_MASK
            if (likelyIsSeries) packed = packed or HINT_FLAG_IS_SERIES
            if (!typeKnown) packed = packed or HINT_FLAG_TYPE_UNKNOWN
            when {
                tmdbType.equals("tv", ignoreCase = true) -> packed = packed or HINT_FLAG_TYPE_TV
                tmdbType.equals("movie", ignoreCase = true) -> packed = packed or HINT_FLAG_TYPE_MOVIE
            }
            if (tmdbSeason > 0) {
                packed = packed or ((tmdbSeason.coerceAtMost(0xFFFF).toLong()) shl HINT_SEASON_SHIFT)
            }
            return packed
        }

        internal fun unpackTmdbId(packed: Long): Int = (packed and HINT_TMDB_ID_MASK).toInt()
        internal fun unpackIsSeries(packed: Long): Boolean = (packed and HINT_FLAG_IS_SERIES) != 0L
        internal fun unpackIsTypeKnown(packed: Long): Boolean = (packed and HINT_FLAG_TYPE_UNKNOWN) == 0L
        internal fun unpackTmdbSeason(packed: Long): Int = ((packed ushr HINT_SEASON_SHIFT) and HINT_SEASON_MASK).toInt()
        internal fun unpackTmdbType(packed: Long): String? = when {
            (packed and HINT_FLAG_TYPE_TV) != 0L -> "tv"
            (packed and HINT_FLAG_TYPE_MOVIE) != 0L -> "movie"
            else -> null
        }

        // Same built-in public TMDB v3 client key bundled by Cloudstream's TmdbProvider
        private const val TMDB_API_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"
        private const val TMDB_API_BASE_URL = "https://api.themoviedb.org/3"
        private const val TMDB_IMAGE_BASE_URL = "https://image.tmdb.org/t/p/w342"
        private const val TMDB_EPISODE_STILL_BASE_URL = "https://image.tmdb.org/t/p/w500"
        private const val CINEMETA_BASE_URL = "https://v3-cinemeta.strem.io"

        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val IMDB_ID_REGEX = Regex("""^tt\d+$""", RegexOption.IGNORE_CASE)

        private fun isLikelyJsonBody(body: String): Boolean {
            for (i in 0 until body.length) {
                val c = body[i]
                if (!c.isWhitespace()) {
                    return c == '{' || c == '['
                }
            }
            return false
        }
    }
}
