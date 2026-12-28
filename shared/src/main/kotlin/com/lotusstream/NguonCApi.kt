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

    internal data class FilmDetailHint(
        val tmdbId: Int?,
        val tmdbType: String?,
        val tmdbSeason: Int?,
        val imdbId: String?,
        val likelyIsSeries: Boolean,
    )

    private data class ParsedTmdbMedia(
        val media: TmdbMediaResponse,
        val topCast: List<RawCastEntry>,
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
    private val filmHints = object : LinkedHashMap<String, FilmDetailHint>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FilmDetailHint>?): Boolean {
            return size > MAX_DETAIL_HINTS
        }
    }

    private val inFlightLock = Any()
    private val inFlightRequests = HashMap<String, Deferred<CacheEntry?>>()
    private val inFlightExternalMeta = HashMap<String, Deferred<NguonCParser.ExternalMeta>>()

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

    private fun parseCachedList(
        entry: CacheEntry?,
        catalogPath: String? = null,
        recordHints: Boolean = true,
    ): NguonCListResponse? {
        if (entry == null) return null
        (entry.parsed as? NguonCListResponse)?.let { return it }
        synchronized(entry) {
            (entry.parsed as? NguonCListResponse)?.let { return it }
            val raw = entry.body ?: return null
            return NguonCParser.parseListResponse(raw)?.also {
                entry.parsed = it
                entry.body = null // Release raw JSON string once parsed to cut heap usage
                if (recordHints) recordFilmHints(it.items, catalogPath)
            }
        }
    }

    internal fun recordPrecomputedHints(hints: List<Pair<String, FilmDetailHint>>) {
        if (hints.isEmpty()) return
        synchronized(hintLock) {
            for ((slug, hint) in hints) {
                filmHints[slug] = hint
            }
        }
    }

    /**
     * Records lightweight TMDB/IMDb hints from list/search cards so tapping a card in `load(url)`
     * can overlap external TMDB HTTP requests concurrently with the primary film detail fetch.
     */
    fun recordFilmHints(items: List<NguonCFilmItem>?, catalogPath: String? = null) {
        if (items.isNullOrEmpty()) return
        val catalogIsMovie = catalogPath?.contains("phim-le", ignoreCase = true) == true
        val catalogIsSeries = catalogPath?.contains("phim-bo", ignoreCase = true) == true ||
            catalogPath?.contains("tv-shows", ignoreCase = true) == true
        synchronized(hintLock) {
            for (item in items) {
                val slug = item.slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: continue
                val tmdbId = item.tmdb?.id?.takeIf { it > 0 }
                val imdbId = item.imdb?.id?.trim()?.takeIf { NguonCParser.isValidImdbIdFast(it) }
                if (tmdbId == null && imdbId == null) continue
                val tmdbType = item.tmdb?.type?.trim()?.lowercase(Locale.ROOT)
                val tmdbSeason = item.tmdb?.season?.takeIf { it > 0 }
                val foldedCur = NguonCParser.foldVietnameseAscii(item.currentEpisode)
                val likelySeries = NguonCParser.isSeriesFromListItemWithFoldedCur(
                    item = item,
                    foldedCur = foldedCur,
                    catalogIsMovie = catalogIsMovie,
                    catalogIsSeries = catalogIsSeries,
                )
                filmHints[slug] = FilmDetailHint(
                    tmdbId = tmdbId,
                    tmdbType = tmdbType,
                    tmdbSeason = tmdbSeason,
                    imdbId = imdbId,
                    likelyIsSeries = likelySeries,
                )
            }
        }
    }

    /**
     * Speculatively warms TMDB media (and primary TV season `vi-VN`) in parallel with `getFilmDetail(url)`
     * whenever the user taps a card previously seen in `getMainPage` or `search`.
     * Coalesces via `inFlightRequests`, guaranteeing zero duplicate requests and 100% identical final output.
     */
    fun prewarmExternalMetaBySlug(
        slugOrUrl: String,
        sourceSiteUrl: String = siteUrl,
        sourceApiBaseUrl: String = apiBaseUrl,
    ) {
        val slug = NguonCParser.extractSlug(slugOrUrl, sourceSiteUrl, sourceApiBaseUrl)
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() } ?: return
        val hint = synchronized(hintLock) { filmHints[slug] } ?: return

        val cacheKey = "$slug|${hint.likelyIsSeries}|${hint.tmdbId ?: 0}|${hint.imdbId.orEmpty()}"
        val now = System.currentTimeMillis()
        synchronized(externalMetaCacheLock) {
            val hit = externalMetaCache[cacheKey]
            if (hit != null && now < hit.expiresAtMs) return
        }

        val scope = ensureIoScope()
        val tmdbId = hint.tmdbId
        if (tmdbId != null && tmdbId > 0) {
            val preferredType = if (hint.likelyIsSeries) "tv" else "movie"
            scope.launch {
                runCatching { fetchTmdbMediaBundle(preferredType, tmdbId, "vi-VN") }
            }
            if (hint.likelyIsSeries && (hint.tmdbType == null || hint.tmdbType == "tv")) {
                val seasonGuess = hint.tmdbSeason ?: inferSeasonFromSlug(slug)
                scope.launch {
                    runCatching { fetchTmdbSeason(tmdbId, seasonGuess, "vi-VN") }
                }
            }
        } else if (hint.imdbId != null) {
            val findUrl = "$TMDB_API_BASE_URL/find/${hint.imdbId}?api_key=$TMDB_API_KEY&external_source=imdb_id&language=vi-VN"
            scope.launch {
                runCatching {
                    getParsedExternalCached(findUrl, EXTERNAL_META_CACHE_TTL_MS) { raw ->
                        runCatching { NguonCParser.mapper.readValue<TmdbFindResponse>(raw) }.getOrNull()
                    }
                }
            }
        }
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

    private fun parseCachedDetail(entry: CacheEntry?): NguonCDetailResponse? {
        if (entry == null) return null
        (entry.parsed as? NguonCDetailResponse)?.let { return it }
        synchronized(entry) {
            (entry.parsed as? NguonCDetailResponse)?.let { return it }
            val raw = entry.body ?: return null
            return NguonCParser.parseDetailResponse(raw)?.also {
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
    suspend fun getLatestFilms(page: Int = 1): NguonCListResponse? {
        val safePage = page.coerceAtLeast(1)
        return getListResponseCached("$apiBaseUrl/films/phim-moi-cap-nhat?page=$safePage", LIST_CACHE_TTL_MS)
    }

    /**
     * 2. GET /films/danh-sach/{slug}?page={page}
     * Official slugs: phim-bo, phim-le, tv-shows, hoat-hinh
     */
    suspend fun getCatalogBySlug(slug: String, page: Int = 1): NguonCListResponse? {
        val cleanSlug = slug.trim('/')
        if (cleanSlug.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        return getListResponseCached("$apiBaseUrl/films/danh-sach/$cleanSlug?page=$safePage", LIST_CACHE_TTL_MS, "films/danh-sach/$cleanSlug")
    }

    /**
     * 3. GET /films/the-loai/{slug}?page={page}
     */
    suspend fun getFilmsByGenre(slug: String, page: Int = 1): NguonCListResponse? {
        val cleanSlug = slug.trim('/')
        if (cleanSlug.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        return getListResponseCached("$apiBaseUrl/films/the-loai/$cleanSlug?page=$safePage", LIST_CACHE_TTL_MS)
    }

    /**
     * 4. GET /films/quoc-gia/{slug}?page={page}
     */
    suspend fun getFilmsByCountry(slug: String, page: Int = 1): NguonCListResponse? {
        val cleanSlug = slug.trim('/')
        if (cleanSlug.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        return getListResponseCached("$apiBaseUrl/films/quoc-gia/$cleanSlug?page=$safePage", LIST_CACHE_TTL_MS)
    }

    /**
     * 5. GET /films/nam-phat-hanh/{year}?page={page}
     * Note: Verified against official documentation (/films/nam/{year} returns HTTP 404).
     */
    suspend fun getFilmsByYear(year: Int, page: Int = 1): NguonCListResponse? {
        if (year < 1900 || year > 2100) return null
        val safePage = page.coerceAtLeast(1)
        return getListResponseCached("$apiBaseUrl/films/nam-phat-hanh/$year?page=$safePage", LIST_CACHE_TTL_MS)
    }

    /**
     * 6. GET /films/ngon-ngu/{slug}?page={page}
     * Official slugs: vietsub, thuyet-minh, long-tieng
     */
    suspend fun getFilmsByLanguage(slug: String, page: Int = 1): NguonCListResponse? {
        val cleanSlug = slug.trim('/')
        if (cleanSlug.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        return getListResponseCached("$apiBaseUrl/films/ngon-ngu/$cleanSlug?page=$safePage", LIST_CACHE_TTL_MS)
    }

    /**
     * Generic endpoint loader for MainPageRequest paths relative to apiBaseUrl
     * (e.g. "films/phim-moi-cap-nhat", "films/danh-sach/phim-bo").
     */
    suspend fun getFilmsByEndpointPath(
        endpointPath: String,
        page: Int = 1,
        recordHints: Boolean = true,
    ): NguonCListResponse? {
        val cleanPath = endpointPath.trim('/')
        if (cleanPath.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val separator = if (cleanPath.contains('?')) '&' else '?'
        val url = "$apiBaseUrl/$cleanPath${separator}page=$safePage"
        val ttl = if (safePage == 1) HOME_LIST_CACHE_TTL_MS else LIST_CACHE_TTL_MS
        return getListResponseCached(url, ttl, cleanPath, recordHints)
    }

    /** Fire-and-forget warm-up of the next catalog page; shares the in-flight/TTL cache, so no duplicate request. */
    fun prefetchCatalogPage(endpointPath: String, page: Int) {
        ensureIoScope().launch { runCatching { getFilmsByEndpointPath(endpointPath, page) } }
    }

    fun prefetchSearchPage(keyword: String, page: Int) {
        ensureIoScope().launch { runCatching { searchFilms(keyword, page) } }
    }

    /**
     * 7. GET /films/search?keyword={keyword}&page={page}
     */
    suspend fun searchFilms(
        keyword: String,
        page: Int = 1,
        recordHints: Boolean = true,
    ): NguonCListResponse? {
        val normalized = keyword.trim().replace(WHITESPACE_REGEX, " ")
        if (normalized.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val encodedKeyword = URLEncoder.encode(normalized, "UTF-8")
        val url = "$apiBaseUrl/films/search?keyword=$encodedKeyword&page=$safePage"
        return getListResponseCached(url, SEARCH_CACHE_TTL_MS, catalogPath = null, recordHints = recordHints)
    }

    /**
     * 8. GET /film/{slug}
     */
    suspend fun getFilmDetail(slugOrUrl: String): NguonCDetailResponse? {
        val slug = NguonCParser.extractSlug(slugOrUrl, siteUrl, apiBaseUrl) ?: return null
        val encodedSlug = encodePathSegment(slug)
        val url = "$apiBaseUrl/film/$encodedSlug"
        val entry = getJsonEntryCached(url, DETAIL_CACHE_TTL_MS)
        return parseCachedDetail(entry)
    }

    fun getCachedFilmDetail(slugOrUrl: String): NguonCDetailResponse? {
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
        return parseCachedDetail(cachedEntry)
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
            filmHints.clear()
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
                synchronized(hintLock) { filmHints.clear() }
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
            inFlightExternalMeta.clear()
            ioScope.cancel()
        }
        clearCache()
    }

    /**
     * Enriches film details with cast avatars, localized actor names, character role names,
     * and audience rating (0..10 scale) from TMDB (with Cinemeta IMDb rating fallback).
     * Memoizes resolved [NguonCParser.ExternalMeta] and deduplicates concurrent requests.
     * Never throws; returns empty metadata if external APIs are unreachable.
     */
    suspend fun fetchExternalMeta(
        detail: NguonCMovieDetail,
        isSeries: Boolean,
        preparsed: NguonCParser.PreparsedDetail? = null,
    ): NguonCParser.ExternalMeta {
        val slugKey = detail.slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val cacheKey = if (slugKey != null) "$slugKey|$isSeries|${detail.tmdb?.id ?: 0}|${detail.imdb?.id.orEmpty()}" else null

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
                resolveExternalMetaInternal(detail, isSeries, preparsed)
            } else {
                var cachedHit: NguonCParser.ExternalMeta? = null
                val deferred: Deferred<NguonCParser.ExternalMeta>? = synchronized(inFlightLock) {
                    val now = System.currentTimeMillis()
                    synchronized(externalMetaCacheLock) {
                        val hit = externalMetaCache[cacheKey]
                        if (hit != null && now < hit.expiresAtMs) {
                            cachedHit = hit.meta
                            return@synchronized null
                        }
                    }
                    inFlightExternalMeta[cacheKey] ?: run {
                        lateinit var created: Deferred<NguonCParser.ExternalMeta>
                        created = ensureIoScope().async {
                            try {
                                val resolved = resolveExternalMetaInternal(detail, isSeries, preparsed)
                                synchronized(externalMetaCacheLock) {
                                    externalMetaCache[cacheKey] = ExternalMetaCacheEntry(
                                        meta = resolved,
                                        expiresAtMs = System.currentTimeMillis() + EXTERNAL_META_CACHE_TTL_MS,
                                    )
                                }
                                resolved
                            } finally {
                                synchronized(inFlightLock) {
                                    inFlightExternalMeta.remove(cacheKey, created)
                                }
                            }
                        }
                        inFlightExternalMeta[cacheKey] = created
                        created
                    }
                }
                cachedHit ?: deferred?.await() ?: NguonCParser.ExternalMeta()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            logError(e)
            NguonCParser.ExternalMeta()
        }
    }

    private suspend fun resolveExternalMetaInternal(
        detail: NguonCMovieDetail,
        isSeries: Boolean,
        preparsed: NguonCParser.PreparsedDetail? = null,
    ): NguonCParser.ExternalMeta {
        val preferredType = if (isSeries) "tv" else "movie"
        val alternateType = if (isSeries) "movie" else "tv"
        val rawTmdbId = detail.tmdb?.id?.takeIf { it > 0 }
        val rawTmdbType = detail.tmdb?.type?.trim()?.lowercase()
        val imdbId = detail.imdb?.id?.trim()?.takeIf { IMDB_ID_REGEX.matches(it) }
        val expectedYear = NguonCParser.parseYear(detail.year)

        var resolvedType: String? = null
        var resolvedId: Int? = null
        var mediaBundleVi: ParsedTmdbMedia? = null

        // 1. Try direct TMDB ID (preferring verified isSeries mediaType so NguonC's mis-tagged movie/tv type doesn't 404).
        //    When loading a TV series with a direct TMDB ID, overlap the primary season vi-VN fetch over HTTP/2
        //    so season metadata resolves simultaneously with mediaVi instead of adding a sequential round-trip.
        if (rawTmdbId != null) {
            val primary = if (isSeries && (rawTmdbType == null || rawTmdbType == "tv")) {
                val inferredSeason = NguonCParser.inferTargetSeasonNumber(detail)
                coroutineScope {
                    val seasonWarmJob = async { fetchTmdbSeason(rawTmdbId, inferredSeason, "vi-VN") }
                    val mediaRes = fetchTmdbMediaBundle(preferredType, rawTmdbId, "vi-VN")
                    if (mediaRes == null) seasonWarmJob.cancel()
                    mediaRes
                }
            } else {
                fetchTmdbMediaBundle(preferredType, rawTmdbId, "vi-VN")
            }

            if (primary != null && isPlausibleTmdbMatch(primary.media, detail, imdbId, expectedYear, strictWhenTypeDiffers = rawTmdbType != null && rawTmdbType != preferredType)) {
                resolvedType = preferredType
                resolvedId = rawTmdbId
                mediaBundleVi = primary
            } else {
                val secondary = fetchTmdbMediaBundle(alternateType, rawTmdbId, "vi-VN")
                if (secondary != null && isPlausibleTmdbMatch(secondary.media, detail, imdbId, expectedYear, strictWhenTypeDiffers = false)) {
                    resolvedType = alternateType
                    resolvedId = rawTmdbId
                    mediaBundleVi = secondary
                } else if (primary != null) {
                    resolvedType = preferredType
                    resolvedId = rawTmdbId
                    mediaBundleVi = primary
                }
            }
        }

        // 2. Fallback to IMDb -> TMDB /find/{imdb_id}
        if (mediaBundleVi == null && imdbId != null) {
            val findUrl = "$TMDB_API_BASE_URL/find/$imdbId?api_key=$TMDB_API_KEY&external_source=imdb_id&language=vi-VN"
            val findResp = getParsedExternalCached(findUrl, EXTERNAL_META_CACHE_TTL_MS) { raw ->
                runCatching { NguonCParser.mapper.readValue<TmdbFindResponse>(raw) }.getOrNull()
            }
            val hitPair: Pair<String, Int>? = if (isSeries) {
                findResp?.tvResults?.firstOrNull()?.id?.let { "tv" to it }
                    ?: findResp?.movieResults?.firstOrNull()?.id?.let { "movie" to it }
            } else {
                findResp?.movieResults?.firstOrNull()?.id?.let { "movie" to it }
                    ?: findResp?.tvResults?.firstOrNull()?.id?.let { "tv" to it }
            }
            if (hitPair != null) {
                mediaBundleVi = if (hitPair.first == "tv") {
                    val inferredSeason = NguonCParser.inferTargetSeasonNumber(detail)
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

        // 3. Fallback to TMDB title + year search when neither tmdb.id nor imdb.id resolved
        if (mediaBundleVi == null) {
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
                val firstId = getParsedExternalCached(searchUrl, EXTERNAL_META_CACHE_TTL_MS) { raw ->
                    runCatching { NguonCParser.mapper.readValue<TmdbSearchResponse>(raw) }.getOrNull()
                }?.results?.firstOrNull()?.id
                if (firstId != null && firstId > 0) {
                    mediaBundleVi = if (preferredType == "tv") {
                        val inferredSeason = NguonCParser.inferTargetSeasonNumber(detail)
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
        val needsEnCast = resolvedType != null &&
            resolvedId != null &&
            rawCast.any { NguonCParser.needsLatinScriptFallback(it.name) || NguonCParser.needsLatinScriptFallback(it.character) }
        val needsEagerCinemeta = imdbId != null && (tmdbScore == null || (isSeries && resolvedType != "tv"))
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
                    fetchTvSeasonEpisodesMeta(detail, finalResolvedId, finalMediaVi, expectedYear, preparsed)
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
        val finalScore = tmdbScore ?: extractCinemetaImdbScore(eagerCinemeta)

        val genres = preparsed?.genres
            ?: (detail.parsedCategories ?: NguonCParser.extractCategories(detail.category))
                .entries
                .firstOrNull { NguonCParser.foldVietnameseAscii(it.key) == "the loai" }
                ?.value.orEmpty()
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
            imdbId != null &&
            (tmdbEpisodesByNumber.isEmpty() || tmdbEpisodesByNumber.values.none { !it.name.isNullOrBlank() })
        ) {
            val cm = eagerCinemeta ?: fetchCinemetaMeta(imdbId, isSeries = true)
            mergeCinemetaEpisodesFallback(detail, tmdbEpisodesByNumber, cm)
        } else {
            tmdbEpisodesByNumber
        }

        val tmdbDurationMinutes: Int? = when (resolvedType) {
            "movie" -> mediaVi?.runtime?.takeIf { it in 1..600 }
            "tv" -> {
                val seasonRuntimes = episodesByNumber.values.mapNotNull { it.runTimeMinutes?.takeIf { r -> r in 1..300 } }
                val showRuntimes = mediaVi?.episodeRunTime.orEmpty().filter { it in 1..300 }
                when {
                    seasonRuntimes.isNotEmpty() -> kotlin.math.round(seasonRuntimes.average()).toInt()
                    showRuntimes.isNotEmpty() -> kotlin.math.round(showRuntimes.average()).toInt()
                    else -> mediaVi?.lastEpisodeToAir?.runtime?.takeIf { it in 1..300 }
                }
            }
            else -> null
        }

        val movieEpisodeMeta = if (resolvedType == "movie" && mediaVi != null) {
            NguonCParser.EpisodeMeta(
                posterUrl = backdropUrl,
                description = NguonCParser.cleanHtmlDescription(mediaVi.overview),
                scoreOutOf10 = finalScore,
                airDateEpochMs = NguonCParser.parseIsoDateToEpochMs(mediaVi.releaseDate),
                runTimeMinutes = tmdbDurationMinutes,
            )
        } else {
            null
        }

        return NguonCParser.ExternalMeta(
            actors = actors,
            scoreOutOf10 = finalScore,
            contentRating = contentRating,
            durationMinutes = tmdbDurationMinutes,
            backdropUrl = backdropUrl,
            episodesByNumber = episodesByNumber,
            movieEpisodeMeta = movieEpisodeMeta,
        )
    }

    private suspend fun fetchTvSeasonEpisodesMeta(
        detail: NguonCMovieDetail,
        tmdbId: Int,
        mediaVi: TmdbMediaResponse,
        expectedYear: Int?,
        preparsed: NguonCParser.PreparsedDetail? = null,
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
                        item.name?.trim().orEmpty(),
                        item.slug?.trim().orEmpty(),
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
        detail: NguonCMovieDetail,
        mediaVi: TmdbMediaResponse,
        positiveSeasonSummaries: List<TmdbSeasonSummary>,
        positiveSeasons: List<Int>,
        expectedYear: Int?,
    ): Int {
        val inferredSeason = NguonCParser.inferTargetSeasonNumber(detail)
        if (positiveSeasons.isEmpty()) return inferredSeason
        if (NguonCParser.hasExplicitSeasonMarker(detail)) {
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
        detail: NguonCMovieDetail,
        targetSeason: Int,
        expectedYear: Int?,
        minNguonCEp: Int,
        maxNguonCEp: Int,
        rawViEpisodes: List<TmdbEpisodeItem>,
    ): Int {
        if (targetSeason != 1 || expectedYear == null || NguonCParser.hasExplicitSeasonMarker(detail)) return 1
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
        detail: NguonCMovieDetail,
        baseEpisodes: Map<Int, NguonCParser.EpisodeMeta>,
        cinemetaMeta: CinemetaMeta?,
    ): Map<Int, NguonCParser.EpisodeMeta> {
        val videos = cinemetaMeta?.videos?.takeIf { it.isNotEmpty() } ?: return baseEpisodes
        val targetSeason = NguonCParser.inferTargetSeasonNumber(detail)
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
        return getParsedExternalCached(url, EXTERNAL_META_CACHE_TTL_MS) { body ->
            runCatching { NguonCParser.mapper.readValue<TmdbSeasonDetailResponse>(body) }.getOrNull()
        }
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

    private suspend fun fetchTmdbMediaBundle(
        mediaType: String,
        tmdbId: Int,
        language: String,
    ): ParsedTmdbMedia? {
        val append = if (mediaType == "tv") {
            "credits,aggregate_credits,content_ratings"
        } else {
            "credits,release_dates"
        }
        val url = "$TMDB_API_BASE_URL/$mediaType/$tmdbId?api_key=$TMDB_API_KEY&language=$language&append_to_response=$append"
        return getParsedExternalCached(url, EXTERNAL_META_CACHE_TTL_MS) { body ->
            val parsed = runCatching { NguonCParser.mapper.readValue<TmdbMediaResponse>(body) }.getOrNull()
                ?.takeIf { (it.id ?: 0) > 0 }
                ?: return@getParsedExternalCached null
            val topCast = extractMergedTmdbCast(parsed)
            // Drop potentially huge (1,000+ guest star) credits/aggregateCredits trees from cached heap
            ParsedTmdbMedia(
                media = parsed.copy(credits = null, aggregateCredits = null),
                topCast = topCast,
            )
        }
    }

    private suspend fun fetchTmdbCreditsMapOnly(
        mediaType: String,
        tmdbId: Int,
        language: String,
    ): Map<Int, RawCastEntry> {
        if (mediaType == "tv") {
            val url = "$TMDB_API_BASE_URL/tv/$tmdbId?api_key=$TMDB_API_KEY&language=$language&append_to_response=credits,aggregate_credits"
            return getParsedExternalCached(url, EXTERNAL_META_CACHE_TTL_MS) { body ->
                val parsed = runCatching { NguonCParser.mapper.readValue<TmdbMediaResponse>(body) }.getOrNull()
                    ?: return@getParsedExternalCached null
                extractMergedTmdbCast(parsed).associateBy { it.personId }
            }.orEmpty()
        }
        val url = "$TMDB_API_BASE_URL/movie/$tmdbId/credits?api_key=$TMDB_API_KEY&language=$language"
        return getParsedExternalCached(url, EXTERNAL_META_CACHE_TTL_MS) { body ->
            val credits = runCatching { NguonCParser.mapper.readValue<TmdbCreditsResponse>(body) }.getOrNull()
                ?: return@getParsedExternalCached null
            extractMergedTmdbCast(TmdbMediaResponse(id = tmdbId, credits = credits)).associateBy { it.personId }
        }.orEmpty()
    }

    private suspend fun fetchCinemetaMeta(
        imdbId: String?,
        isSeries: Boolean,
    ): CinemetaMeta? {
        if (imdbId.isNullOrBlank()) return null
        val typePath = if (isSeries) "series" else "movie"
        val url = "$CINEMETA_BASE_URL/meta/$typePath/$imdbId.json"
        return getParsedExternalCached(url, EXTERNAL_META_CACHE_TTL_MS) { body ->
            runCatching { NguonCParser.mapper.readValue<CinemetaResponse>(body) }.getOrNull()?.meta
        }
    }

    private fun extractCinemetaImdbScore(meta: CinemetaMeta?): Double? {
        return meta?.imdbRating?.trim()?.toDoubleOrNull()?.takeIf { it in 0.1..10.0 }
    }

    private fun isPlausibleTmdbMatch(
        tmdb: TmdbMediaResponse,
        detail: NguonCMovieDetail,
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
        parser: (String) -> T?,
    ): T? {
        val entry = getJsonEntryCached(url, ttlMs, timeoutSec, maxAttempts) ?: return null
        @Suppress("UNCHECKED_CAST")
        (entry.parsed as? T)?.let { return it }
        synchronized(entry) {
            @Suppress("UNCHECKED_CAST")
            (entry.parsed as? T)?.let { return it }
            val raw = entry.body ?: return null
            return parser(raw)?.also { parsedObj ->
                entry.parsed = parsedObj
                entry.body = null // Release raw JSON string immediately to eliminate heap bloat
            }
        }
    }

    private suspend fun getListResponseCached(
        url: String,
        ttlMs: Long,
        catalogPath: String? = null,
        recordHints: Boolean = true,
    ): NguonCListResponse? {
        if (httpFetcher != null) {
            val entry = getJsonEntryCached(url, ttlMs)
            return parseCachedList(entry, catalogPath, recordHints)
        }

        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val hit = metadataCache[url]
            if (hit != null) {
                if (now < hit.expiresAtMs) {
                    return parseCachedList(hit, catalogPath, recordHints)
                } else {
                    metadataCache.remove(url)
                }
            }
        }

        var immediateHit: CacheEntry? = null
        val deferred: Deferred<CacheEntry?>? = synchronized(inFlightLock) {
            val recheckNow = System.currentTimeMillis()
            synchronized(cacheLock) {
                val hit = metadataCache[url]
                if (hit != null && recheckNow < hit.expiresAtMs) {
                    immediateHit = hit
                    return@synchronized null
                }
            }
            inFlightRequests[url] ?: run {
                lateinit var created: Deferred<CacheEntry?>
                created = ensureIoScope().async {
                    try {
                        val parsed = fetchListStreamWithSingleRetry(url)
                        if (parsed != null) {
                            if (recordHints) {
                                recordFilmHints(parsed.items, catalogPath)
                            }
                            val entry = CacheEntry(
                                body = null,
                                expiresAtMs = System.currentTimeMillis() + ttlMs.coerceAtLeast(0L),
                                parsed = parsed,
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
                    } finally {
                        synchronized(inFlightLock) {
                            inFlightRequests.remove(url, created)
                        }
                    }
                }
                inFlightRequests[url] = created
                created
            }
        }

        val finalEntry = immediateHit ?: deferred?.await()
        return parseCachedList(finalEntry, catalogPath, recordHints)
    }

    private suspend fun fetchListStreamWithSingleRetry(url: String): NguonCListResponse? {
        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            when (
                val outcome = FastHttpClient.executeStreamingGet(
                    url = url,
                    headers = nguonCOkHeaders,
                    timeoutSec = REQUEST_TIMEOUT_SECONDS,
                    allowDiskCache = false,
                    streamParser = NguonCParser::parseListStream,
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

    private suspend fun getJsonEntryCached(
        url: String,
        ttlMs: Long,
        timeoutSec: Long = REQUEST_TIMEOUT_SECONDS,
        maxAttempts: Int = MAX_ATTEMPTS,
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

        var immediateHit: CacheEntry? = null
        val deferred: Deferred<CacheEntry?>? = synchronized(inFlightLock) {
            val recheckNow = System.currentTimeMillis()
            synchronized(cacheLock) {
                val hit = metadataCache[url]
                if (hit != null && recheckNow < hit.expiresAtMs) {
                    immediateHit = hit
                    return@synchronized null
                }
            }
            inFlightRequests[url] ?: run {
                lateinit var created: Deferred<CacheEntry?>
                created = ensureIoScope().async {
                    try {
                        val fetched = fetchWithSingleRetry(url, timeoutSec, maxAttempts)
                        if (fetched != null) {
                            val entry = CacheEntry(
                                body = fetched,
                                expiresAtMs = System.currentTimeMillis() + ttlMs.coerceAtLeast(0L),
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
                    } finally {
                        synchronized(inFlightLock) {
                            inFlightRequests.remove(url, created)
                        }
                    }
                }
                inFlightRequests[url] = created
                created
            }
        }

        immediateHit?.let { return it }
        return deferred?.await()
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
        private const val MAX_ATTEMPTS = 2
        private const val RETRY_DELAY_MS = 450L
        private const val MAX_CACHE_ENTRIES = 64
        private const val MAX_EXTERNAL_META_CACHE_ENTRIES = 48
        private const val MAX_DETAIL_HINTS = 192
        private const val HOME_LIST_CACHE_TTL_MS = 3 * 60 * 1000L
        private const val LIST_CACHE_TTL_MS = 2 * 60 * 1000L
        private const val SEARCH_CACHE_TTL_MS = 90 * 1000L
        private const val DETAIL_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val EXTERNAL_META_CACHE_TTL_MS = 30 * 60 * 1000L
        private const val MAX_CAST_MEMBERS = 24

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
