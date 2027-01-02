package com.lotusstream.sources.vsmov

import android.content.ComponentCallbacks2
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.StringUtils.encodeUri
import com.lagradost.cloudstream3.utils.httpsify
import com.lotusstream.FastHttpClient
import com.lotusstream.NguonCApi
import com.lotusstream.FilmDetailResponse
import com.lotusstream.FilmEpisodeItem
import com.lotusstream.FilmEpisodeServer
import com.lotusstream.FilmItem
import com.lotusstream.FilmListResponse
import com.lotusstream.FilmDetail
import com.lotusstream.FilmPaginate
import com.lotusstream.NguonCParser
import com.lotusstream.adapter.FilmSourceAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Source Adapter for VSMOV (`https://vsmov.me` / REST API `https://vsmov.me/api`).
 *
 * Verified against official documentation (`https://vsmov.me/api-document`) and live API responses:
 * - Official Endpoints Integrated:
 *   1. Latest Updates: `GET /api/danh-sach/phim-moi-cap-nhat?page={page}`
 *   2. All Films & Filtered Catalogs: `GET /api/danh-sach?page={page}&limit={limit}&type=...`
 *      and `GET /api/danh-sach/{slug}?page={page}&limit={limit}` (`phim-le`, `phim-bo`, `thinh-hanh`, `subteam`, `phim-moi`)
 *   3. Search: `GET /api/tim-kiem?keyword={keyword}&page={page}&limit={limit}`
 *   4. Film Detail: `GET /api/phim/{slug}`
 *   5. Genres: `GET /api/the-loai` and `GET /api/the-loai/{slug}?page={page}&limit={limit}&...`
 *   6. Countries: `GET /api/quoc-gia` and `GET /api/quoc-gia/{slug}?page={page}&limit={limit}&...`
 *   7. Release Years: `GET /api/nam` and `GET /api/nam/{year}?page={page}&limit={limit}&...`
 *   8. Codes (Showtimes): `GET /api/code` and `GET /api/code/{code}?page={page}&limit={limit}&...`
 *   9. Actors Directory: `GET /api/dien-vien`
 * - Verified Image Orientation on VSMOV (`vsmov.me/storage/images` & `team.vsmov.me/storage/images`):
 *   - `thumb_url` is vertical 2:3 (`720x1080` / `2000x3000`) -> maps directly to shared `thumbUrl`.
 *   - `poster_url` is horizontal 16:9 (`1920x1080` / `3840x2160`) -> maps directly to shared `posterUrl`.
 * - Bounded LRU + TTL metadata cache, concurrent in-flight request deduplication, 15s timeout,
 *   and max 1 retry on 5xx / transient network errors (zero retry on 4xx).
 */
class VSMOVAdapter(
    override val siteUrl: String = DEFAULT_SITE_URL,
    val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    val imageCdnUrl: String = DEFAULT_IMAGE_CDN_URL,
    private val httpFetcher: (suspend (url: String, headers: Map<String, String>, timeoutSec: Long) -> NguonCApi.HttpResult)? = null,
) : FilmSourceAdapter, FastHttpClient.MemoryTrimmable {

    private val cacheGen = AtomicInteger(1)
    override fun cacheVersion(): Int = cacheGen.get()

    override val sourceId: String = SOURCE_ID
    override val displayName: String = "VSMOV"

    override val catalogPaths: List<Pair<String, String>> = listOf(
        "danh-sach/phim-le" to "Phim lẻ",
        "danh-sach/phim-bo" to "Phim bộ",
        "the-loai/truyen-hinh-thuc-te" to "TV Shows",
        "the-loai/hoat-hinh" to "Hoạt hình",
        "quoc-gia/viet-nam" to "Phim Việt Nam",
        "quoc-gia/trung-quoc" to "Phim Trung Quốc",
        "quoc-gia/han-quoc" to "Phim Hàn Quốc",
        "quoc-gia/au-my" to "Phim Âu Mỹ",
        "danh-sach/chieu-rap" to "Phim chiếu rạp",
    )

    /**
     * Documented VSMOV filter parameters supported across `/api/danh-sach`, `/api/danh-sach/{slug}`,
     * `/api/the-loai/{slug}`, `/api/quoc-gia/{slug}`, `/api/nam/{year}`, and `/api/code/{code}`.
     */
    data class FilterOptions(
        val limit: Int? = null,
        val year: String? = null,
        val country: String? = null,
        val category: String? = null,
        /** `single`, `series`, `hoathinh`, `tvshows` */
        val type: String? = null,
        /** `trailer`, `ongoing`, `completed` */
        val status: String? = null,
    )

    data class VSMOVExtraDetail(
        val tmdbId: Int? = null,
        val tmdbType: String? = null,
        val tmdbSeason: Int? = null,
        val imdbId: String? = null,
        val voteAverage: Double? = null,
        val voteCount: Int? = null,
        val trailerUrl: String? = null,
        val actors: List<String> = emptyList(),
        val directors: List<String> = emptyList(),
    )

    data class ParsedDetailBundle(
        val detailResponse: FilmDetailResponse,
        /** Map of `"${episodeSlug}|${embedOrM3u8Url}"` -> API-provided subtitle tracks (if any). */
        val apiSubtitlesBySourceKey: Map<String, List<VSMOVSubtitleTrackDto>>,
        val movieLevelSubtitles: List<VSMOVSubtitleTrackDto>,
        val extra: VSMOVExtraDetail = VSMOVExtraDetail(),
    )

    private class CacheEntry(
        @Volatile var body: String?,
        @Volatile var expiresAtMs: Long,
        @Volatile var parsed: Any? = null,
    )

    private val cacheLock = Any()
    private val metadataCache = object : LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    private val inFlightLock = Any()
    private val inFlightRequests = HashMap<String, FastHttpClient.CoalescedFlight<CacheEntry?>>()
    private val inFlightListRequests = HashMap<String, FastHttpClient.CoalescedFlight<FilmListResponse?>>()

    @Volatile
    private var ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var boundHintSink: NguonCApi? = null

    internal fun bindHintSink(api: NguonCApi?) {
        boundHintSink = api
    }

    private val requestHeaders: Map<String, String> = mapOf(
        "Accept" to "application/json",
        "User-Agent" to NguonCApi.USER_AGENT,
        "Referer" to "$siteUrl/",
    )
    private val okRequestHeaders = FastHttpClient.buildHeaders(requestHeaders)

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

    private fun encodePathSegment(segment: String): String {
        return runCatching { segment.encodeUri().replace("+", "%20") }
            .getOrElse { URLEncoder.encode(segment, "UTF-8").replace("+", "%20") }
    }

    override suspend fun getFilmsByCatalog(endpointPath: String, page: Int): FilmListResponse? {
        val cleanPath = endpointPath.trim('/').removePrefix("api/")
        if (cleanPath.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val separator = if (cleanPath.contains('?')) '&' else '?'
        val isFixed24Latest = cleanPath.startsWith("danh-sach/phim-moi-cap-nhat", ignoreCase = true)
        val limitSuffix = if (isFixed24Latest || cleanPath.contains("limit=")) "" else "&limit=$DEFAULT_PAGE_LIMIT"
        val url = "$apiBaseUrl/$cleanPath${separator}page=$safePage$limitSuffix"
        return fetchListCoalesced(url, catalogPath = cleanPath, includeOriginName = false)
    }

    /** `GET /api/danh-sach/phim-moi-cap-nhat?page={page}` (fixed 24 items/page per VSMOV docs). */
    suspend fun getLatestFilms(page: Int = 1): FilmListResponse? {
        val safePage = page.coerceAtLeast(1)
        return fetchListCoalesced("$apiBaseUrl/danh-sach/phim-moi-cap-nhat?page=$safePage", includeOriginName = false)
    }

    /** `GET /api/danh-sach` or `GET /api/danh-sach/{slug}` with full VSMOV query filters. */
    suspend fun getCatalogFilms(
        catalogSlug: String? = null,
        page: Int = 1,
        filters: FilterOptions? = null,
    ): FilmListResponse? {
        val cleanSlug = catalogSlug?.trim('/').orEmpty()
        val path = if (cleanSlug.isEmpty()) "danh-sach" else "danh-sach/${encodePathSegment(cleanSlug)}"
        return getFilteredList(path, page, filters)
    }

    /** `GET /api/danh-sach/subteam?page={page}&limit={limit}` */
    suspend fun getSubteamFilms(page: Int = 1, filters: FilterOptions? = null): FilmListResponse? {
        return getCatalogFilms("subteam", page, filters)
    }

    /** `GET /api/the-loai` */
    suspend fun getGenres(): List<VSMOVTaxonomyItem> {
        return fetchTaxonomyList("$apiBaseUrl/the-loai")
    }

    /** `GET /api/the-loai/{slug}` */
    suspend fun getFilmsByGenre(
        genreSlug: String,
        page: Int = 1,
        filters: FilterOptions? = null,
    ): FilmListResponse? {
        val cleanSlug = genreSlug.trim('/')
        if (cleanSlug.isBlank()) return null
        return getFilteredList("the-loai/${encodePathSegment(cleanSlug)}", page, filters)
    }

    /** `GET /api/quoc-gia` */
    suspend fun getCountries(): List<VSMOVTaxonomyItem> {
        return fetchTaxonomyList("$apiBaseUrl/quoc-gia")
    }

    /** `GET /api/quoc-gia/{slug}` */
    suspend fun getFilmsByCountry(
        countrySlug: String,
        page: Int = 1,
        filters: FilterOptions? = null,
    ): FilmListResponse? {
        val cleanSlug = countrySlug.trim('/')
        if (cleanSlug.isBlank()) return null
        return getFilteredList("quoc-gia/${encodePathSegment(cleanSlug)}", page, filters)
    }

    /** `GET /api/nam` */
    suspend fun getYears(): List<VSMOVTaxonomyItem> {
        return fetchTaxonomyList("$apiBaseUrl/nam")
    }

    /** `GET /api/nam/{year}` */
    suspend fun getFilmsByYear(
        year: Int,
        page: Int = 1,
        filters: FilterOptions? = null,
    ): FilmListResponse? {
        if (year !in 1900..2100) return null
        return getFilteredList("nam/$year", page, filters)
    }

    /** `GET /api/code` */
    suspend fun getCodes(): List<VSMOVTaxonomyItem> {
        return fetchTaxonomyList("$apiBaseUrl/code")
    }

    /** `GET /api/code/{code}` */
    suspend fun getFilmsByCode(
        code: String,
        page: Int = 1,
        filters: FilterOptions? = null,
    ): FilmListResponse? {
        val cleanCode = code.trim()
        if (cleanCode.isBlank()) return null
        return getFilteredList("code/${encodePathSegment(cleanCode)}", page, filters)
    }

    /** `GET /api/dien-vien` */
    suspend fun getActors(): List<VSMOVTaxonomyItem> {
        return fetchTaxonomyList("$apiBaseUrl/dien-vien")
    }

    override suspend fun searchFilms(keyword: String, page: Int): FilmListResponse? {
        return searchFilms(keyword, page, limit = DEFAULT_PAGE_LIMIT)
    }

    suspend fun searchFilms(
        keyword: String,
        page: Int = 1,
        limit: Int = DEFAULT_PAGE_LIMIT,
    ): FilmListResponse? {
        val normalized = keyword.trim().replace(WHITESPACE_REGEX, " ")
        if (normalized.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val safeLimit = limit.coerceIn(1, 64)
        val encodedKeyword = URLEncoder.encode(normalized, "UTF-8")
        val url = "$apiBaseUrl/tim-kiem?keyword=$encodedKeyword&page=$safePage&limit=$safeLimit"
        return fetchListCoalesced(url, catalogPath = null, includeOriginName = true)
    }

    override suspend fun getFilmDetail(slugOrUrl: String): FilmDetailResponse? {
        return getFilmDetailBundle(slugOrUrl)?.detailResponse
    }

    suspend fun getFilmDetailBundle(slugOrUrl: String): ParsedDetailBundle? {
        val slug = extractSlug(slugOrUrl, siteUrl, apiBaseUrl) ?: return null
        val encodedSlug = encodePathSegment(slug)
        val url = "$apiBaseUrl/phim/$encodedSlug"
        val entry = getParsedOrStreamEntryCached(
            url = url,
            ttlMs = DETAIL_CACHE_TTL_MS,
            streamParser = { stream -> parseDetailOutcomeStream(stream, imageCdnUrl, siteUrl) },
            stringParser = { raw -> parseDetailOutcomeJson(raw, imageCdnUrl, siteUrl) },
            negativeTtlMs = NEGATIVE_DETAIL_CACHE_TTL_MS,
        ) ?: return null
        if (entry.parsed === NEGATIVE_DETAIL_SENTINEL) return null
        return entry.parsed as? ParsedDetailBundle
    }

    override fun getCachedFilmDetail(slugOrUrl: String): FilmDetailResponse? {
        return getCachedFilmDetailBundle(slugOrUrl)?.detailResponse
    }

    fun getCachedFilmDetailBundle(slugOrUrl: String): ParsedDetailBundle? {
        val slug = extractSlug(slugOrUrl, siteUrl, apiBaseUrl) ?: return null
        val encodedSlug = encodePathSegment(slug)
        val url = "$apiBaseUrl/phim/$encodedSlug"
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
        return parseCachedDetailBundle(cachedEntry)
    }

    fun clearCache() {
        cacheGen.incrementAndGet()
        synchronized(cacheLock) {
            metadataCache.clear()
        }
    }

    override fun onTrimMemory(level: Int) {
        when (FastHttpClient.classifyTrimMemory(level)) {
            FastHttpClient.TrimAction.CLEAR_ALL -> clearCache()
            FastHttpClient.TrimAction.TRIM_PARTIAL -> {
                val now = System.currentTimeMillis()
                synchronized(cacheLock) {
                    val expIt = metadataCache.entries.iterator()
                    while (expIt.hasNext()) {
                        if (now >= expIt.next().value.expiresAtMs) expIt.remove()
                    }
                    val keep = MAX_CACHE_ENTRIES / 3
                    val lruIt = metadataCache.entries.iterator()
                    while (metadataCache.size > keep && lruIt.hasNext()) {
                        lruIt.next()
                        lruIt.remove()
                    }
                }
            }
            FastHttpClient.TrimAction.PURGE_EXPIRED -> {
                val now = System.currentTimeMillis()
                synchronized(cacheLock) {
                    val it = metadataCache.entries.iterator()
                    while (it.hasNext()) {
                        if (now >= it.next().value.expiresAtMs) it.remove()
                    }
                }
            }
            FastHttpClient.TrimAction.NONE -> {}
        }
    }

    override fun close() {
        FastHttpClient.unregisterTrimmable(this)
        boundHintSink = null
        synchronized(inFlightLock) {
            inFlightRequests.clear()
            inFlightListRequests.clear()
            ioScope.cancel()
        }
        clearCache()
    }

    private suspend fun fetchTaxonomyList(url: String): List<VSMOVTaxonomyItem> {
        val entry = getParsedOrStreamEntryCached(
            url = url,
            ttlMs = TAXONOMY_CACHE_TTL_MS,
            streamParser = { stream ->
                val env = runCatching { NguonCParser.mapper.readValue<VSMOVTaxonomyEnvelope>(stream) }.getOrNull()
                if (env == null || !isEnvelopeSuccessful(env.status)) emptyList() else env.data?.items.orEmpty()
            },
            stringParser = { raw ->
                val env = runCatching { NguonCParser.mapper.readValue<VSMOVTaxonomyEnvelope>(raw) }.getOrNull()
                if (env == null || !isEnvelopeSuccessful(env.status)) emptyList() else env.data?.items.orEmpty()
            },
        ) ?: return emptyList()
        @Suppress("UNCHECKED_CAST")
        return (entry.parsed as? List<VSMOVTaxonomyItem>).orEmpty()
    }

    private suspend fun getFilteredList(
        basePath: String,
        page: Int,
        filters: FilterOptions?,
    ): FilmListResponse? {
        val safePage = page.coerceAtLeast(1)
        val cleanBase = basePath.trim('/')
        val effectiveFilters = filters ?: FilterOptions(limit = DEFAULT_PAGE_LIMIT)
        val querySuffix = buildFilterQuerySuffix(
            if (effectiveFilters.limit == null) effectiveFilters.copy(limit = DEFAULT_PAGE_LIMIT) else effectiveFilters
        )
        val url = "$apiBaseUrl/$cleanBase?page=$safePage$querySuffix"
        return fetchListCoalesced(url, catalogPath = cleanBase, includeOriginName = false)
    }

    private fun buildFilterQuerySuffix(filters: FilterOptions?): String {
        if (filters == null) return ""
        val sb = StringBuilder()
        filters.limit?.takeIf { it in 1..64 }?.let { sb.append("&limit=").append(it) }
        fun appendParam(name: String, rawValue: String?) {
            val v = rawValue?.trim()?.takeIf { it.isNotEmpty() } ?: return
            sb.append('&').append(name).append('=').append(URLEncoder.encode(v, "UTF-8"))
        }
        appendParam("year", filters.year)
        appendParam("country", filters.country)
        appendParam("category", filters.category)
        appendParam("type", filters.type)
        appendParam("status", filters.status)
        return sb.toString()
    }

    private fun parseCachedDetailBundle(entry: CacheEntry?): ParsedDetailBundle? {
        if (entry == null) return null
        if (entry.parsed === NEGATIVE_DETAIL_SENTINEL) return null
        (entry.parsed as? ParsedDetailBundle)?.let { return it }
        synchronized(entry) {
            if (entry.parsed === NEGATIVE_DETAIL_SENTINEL) return null
            (entry.parsed as? ParsedDetailBundle)?.let { return it }
            val raw = entry.body ?: return null
            val outcome = parseDetailOutcomeJson(raw, imageCdnUrl, siteUrl)
            entry.body = null
            return if (outcome === NEGATIVE_DETAIL_SENTINEL || outcome == null) {
                entry.parsed = NEGATIVE_DETAIL_SENTINEL
                val shortExp = System.currentTimeMillis() + NEGATIVE_DETAIL_CACHE_TTL_MS
                if (shortExp < entry.expiresAtMs) entry.expiresAtMs = shortExp
                null
            } else {
                val bundle = outcome as ParsedDetailBundle
                entry.parsed = bundle
                bundle
            }
        }
    }

    /**
     * Fetches and stream-parses a VSMOV list/search page with in-flight deduplication only
     * (avoiding duplicate Tier-2 [metadataCache] storage on top of `PreparedCatalogPageCache`).
     */
    private suspend fun fetchListCoalesced(
        url: String,
        catalogPath: String? = null,
        includeOriginName: Boolean = false,
    ): FilmListResponse? {
        return FastHttpClient.awaitCoalescedFlight(
            key = url,
            lock = inFlightLock,
            map = inFlightListRequests,
            scopeProvider = ::ensureIoScope,
        ) {
            val hintSink = boundHintSink
            if (httpFetcher != null) {
                val raw = fetchWithSingleRetry(url, REQUEST_TIMEOUT_SECONDS, MAX_ATTEMPTS)
                parseListJson(
                    json = raw,
                    defaultCdnUrl = imageCdnUrl,
                    catalogPath = catalogPath,
                    includeOriginName = includeOriginName,
                    hintSink = hintSink,
                )
            } else {
                fetchListStreamWithSingleRetry(
                    url = url,
                    catalogPath = catalogPath,
                    includeOriginName = includeOriginName,
                    hintSink = hintSink,
                )
            }
        }
    }

    private suspend fun fetchListStreamWithSingleRetry(
        url: String,
        catalogPath: String? = null,
        includeOriginName: Boolean = false,
        hintSink: NguonCApi? = null,
    ): FilmListResponse? {
        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            when (
                val outcome = FastHttpClient.executeStreamingGet(
                    url = url,
                    headers = okRequestHeaders,
                    timeoutSec = REQUEST_TIMEOUT_SECONDS,
                    allowDiskCache = false,
                    streamParser = { stream ->
                        parseListStream(
                            inputStream = stream,
                            defaultCdnUrl = imageCdnUrl,
                            catalogPath = catalogPath,
                            includeOriginName = includeOriginName,
                            hintSink = hintSink,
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

    private suspend fun getParsedOrStreamEntryCached(
        url: String,
        ttlMs: Long,
        streamParser: (InputStream) -> Any?,
        stringParser: (String) -> Any?,
        negativeTtlMs: Long = 0L,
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
            val parsedResult: Any? = if (httpFetcher != null) {
                val fetched = fetchWithSingleRetry(url, REQUEST_TIMEOUT_SECONDS, MAX_ATTEMPTS)
                if (fetched != null) stringParser(fetched) else null
            } else {
                fetchStreamWithSingleRetry(url, streamParser)
            }

            if (parsedResult != null) {
                val effectiveTtl = if (parsedResult === NEGATIVE_DETAIL_SENTINEL) {
                    negativeTtlMs
                } else {
                    ttlMs
                }
                val entry = CacheEntry(
                    body = null,
                    expiresAtMs = System.currentTimeMillis() + effectiveTtl.coerceAtLeast(0L),
                    parsed = parsedResult,
                )
                if (effectiveTtl > 0L) {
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

    private suspend fun <T : Any> fetchStreamWithSingleRetry(
        url: String,
        streamParser: (InputStream) -> T?,
    ): T? {
        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            when (
                val outcome = FastHttpClient.executeStreamingGet(
                    url = url,
                    headers = okRequestHeaders,
                    timeoutSec = REQUEST_TIMEOUT_SECONDS,
                    allowDiskCache = false,
                    streamParser = streamParser,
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

    private suspend fun fetchWithSingleRetry(
        url: String,
        timeoutSec: Long,
        maxAttempts: Int,
    ): String? {
        var attempt = 0
        while (attempt < maxAttempts) {
            attempt++
            try {
                val result = performGet(url, requestHeaders, timeoutSec)
                when (result.code) {
                    200 -> return result.body.takeIf { isLikelyJsonBody(it) }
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
    ): NguonCApi.HttpResult {
        httpFetcher?.let { return it(url, headers, timeoutSec) }
        return FastHttpClient.executeTextGet(
            url = url,
            headers = okRequestHeaders,
            timeoutSec = timeoutSec,
            allowDiskCache = false,
        )
    }

    companion object {
        const val SOURCE_ID = "vsmov"
        const val DEFAULT_SITE_URL = "https://vsmov.me"
        const val DEFAULT_API_BASE_URL = "https://vsmov.me/api"
        const val DEFAULT_IMAGE_CDN_URL = "https://vsmov.me/storage/images"
        private const val LEGACY_SITE_URL = "https://vsmov.com"
        private const val LEGACY_API_BASE_URL = "https://vsmov.com/api"

        private const val DEFAULT_PAGE_LIMIT = 24
        private const val REQUEST_TIMEOUT_SECONDS = 15L
        private const val MAX_ATTEMPTS = 2
        private const val RETRY_DELAY_MS = 450L
        private const val MAX_CACHE_ENTRIES = 64
        private const val DETAIL_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val NEGATIVE_DETAIL_CACHE_TTL_MS = 30 * 1000L
        private const val TAXONOMY_CACHE_TTL_MS = 30 * 60 * 1000L
        private val NEGATIVE_DETAIL_SENTINEL = Any()

        private val WHITESPACE_REGEX = Regex("""\s+""")

        private fun isLikelyJsonBody(body: String): Boolean {
            for (i in 0 until body.length) {
                val c = body[i]
                if (!c.isWhitespace()) {
                    return c == '{' || c == '['
                }
            }
            return false
        }

        internal fun extractSlug(
            input: String?,
            siteUrl: String = DEFAULT_SITE_URL,
            apiBaseUrl: String = DEFAULT_API_BASE_URL,
        ): String? {
            val raw = input?.trim()?.takeIf { it.isNotBlank() } ?: return null
            val normalized = httpsify(raw)
            val path = if (normalized.startsWith("http://", ignoreCase = true) ||
                normalized.startsWith("https://", ignoreCase = true)
            ) {
                normalized.toHttpUrlOrNull()?.encodedPath
                    ?: runCatching { URI(normalized).path }.getOrNull()
                    ?: normalized.substringAfter("://").substringAfter('/', "")
            } else {
                normalized
                    .removePrefix(apiBaseUrl)
                    .removePrefix(siteUrl)
                    .removePrefix(LEGACY_API_BASE_URL)
                    .removePrefix(LEGACY_SITE_URL)
            }
            val clean = path
                .substringBefore('?')
                .substringBefore('#')
                .trim('/')
                .removePrefix("api/phim/")
                .removePrefix("api/film/")
                .removePrefix("phim/")
                .removePrefix("film/")
                .trim('/')
            if (clean.isBlank() || clean.contains('/')) return null
            val decoded = if (clean.contains('%')) {
                runCatching { URLDecoder.decode(clean, "UTF-8").trim() }.getOrDefault(clean)
            } else {
                clean
            }
            return decoded.takeIf { it.isNotBlank() && !it.contains('/') }
        }

        internal fun isEnvelopeSuccessful(status: Any?): Boolean {
            if (status == null) return true
            if (status is Boolean) return status
            val text = status.toString().trim()
            if (text.isEmpty()) return true
            return !text.equals("false", ignoreCase = true) &&
                !text.equals("error", ignoreCase = true) &&
                !text.equals("fail", ignoreCase = true)
        }

        internal fun resolveImageUrlString(
            rawPath: String?,
            cdnBaseUrl: String = DEFAULT_IMAGE_CDN_URL,
        ): String? {
            val cleaned = rawPath?.trim()?.takeIf {
                it.isNotEmpty() &&
                    !it.equals("null", ignoreCase = true) &&
                    !it.equals("undefined", ignoreCase = true) &&
                    !it.equals("N/A", ignoreCase = true)
            } ?: return null
            // Reject non-image HTML share viewer pages (e.g. `drive.google.com/file/d/.../view`)
            if (cleaned.contains("drive.google.com/file/", ignoreCase = true) &&
                cleaned.contains("/view", ignoreCase = true)
            ) {
                return null
            }
            if (cleaned.startsWith("http://", ignoreCase = true) ||
                cleaned.startsWith("https://", ignoreCase = true)
            ) {
                return cleaned
            }
            if (cleaned.startsWith("//")) {
                return httpsify(cleaned)
            }
            val base = cdnBaseUrl.trim().trimEnd('/').ifEmpty { DEFAULT_IMAGE_CDN_URL }
            return "$base/${cleaned.trimStart('/')}"
        }

        private fun parseAnyInt(value: Any?): Int? {
            return when (value) {
                null -> null
                is Number -> value.toInt()
                is String -> value.trim().toIntOrNull()
                else -> value.toString().trim().toIntOrNull()
            }
        }

        private fun parseAnyDouble(value: Any?): Double? {
            return when (value) {
                null -> null
                is Number -> value.toDouble()
                is String -> value.trim().toDoubleOrNull()
                else -> value.toString().trim().toDoubleOrNull()
            }
        }

        private class StreamRawVsmovItem(
            val slug: String,
            val name: String,
            val originName: String?,
            val rawVerticalUrl: String?,
            val quality: String?,
            val tmdbId: Int,
            val tmdbType: String?,
            val tmdbSeason: Int,
            val rawImdbId: String?,
            val score: com.lagradost.cloudstream3.Score?,
        )

        private data class StreamVsmovPag(
            val totalItems: Int?,
            val totalItemsPerPage: Int?,
            val currentPage: Int?,
            val totalPages: Int?,
        )

        internal fun parseListStream(
            inputStream: InputStream,
            defaultCdnUrl: String = DEFAULT_IMAGE_CDN_URL,
            catalogPath: String? = null,
            includeOriginName: Boolean = true,
            hintSink: NguonCApi? = null,
        ): FilmListResponse? {
            return try {
                NguonCParser.mapper.factory.createParser(inputStream).use { p ->
                    parseListStream(p, defaultCdnUrl, catalogPath, includeOriginName, hintSink)
                }
            } catch (e: Exception) {
                logError(e)
                null
            }
        }

        internal fun parseListJson(
            json: String?,
            defaultCdnUrl: String = DEFAULT_IMAGE_CDN_URL,
            catalogPath: String? = null,
            includeOriginName: Boolean = true,
            hintSink: NguonCApi? = null,
        ): FilmListResponse? {
            if (json.isNullOrBlank()) return null
            return try {
                NguonCParser.mapper.factory.createParser(json).use { p ->
                    parseListStream(p, defaultCdnUrl, catalogPath, includeOriginName, hintSink)
                }
            } catch (e: Exception) {
                logError(e)
                null
            }
        }

        /**
         * Single-pass UTF-8 streaming parser tailored strictly to the 10 real fields of VSMOV's list API:
         * reads `slug`, `name`, `origin_name` (search/fallback only), 1 vertical `thumb_url` (with `poster_url`
         * fallback only if `thumb_url` is absent), and `tmdb.id`/`tmdb.type`/`tmdb.season` (plus raw `imdb.id`)
         * for accurate `TvSeries`/`Movie` classification and detail prewarming.
         */
        internal fun parseListStream(
            p: JsonParser,
            defaultCdnUrl: String = DEFAULT_IMAGE_CDN_URL,
            catalogPath: String? = null,
            includeOriginName: Boolean = true,
            hintSink: NguonCApi? = null,
        ): FilmListResponse? {
            if (p.nextToken() != JsonToken.START_OBJECT) return null

            var statusOk = true
            var msg: String? = null
            var message: String? = null
            var topPathImage: String? = null
            var dataPathImage: String? = null
            var dataAppDomainCdn: String? = null
            var topItems: List<StreamRawVsmovItem>? = null
            var dataItems: List<StreamRawVsmovItem>? = null
            var topPag: StreamVsmovPag? = null
            var dataPag: StreamVsmovPag? = null

            val collectHints = hintSink != null
            var abortedByError = false

            FastHttpClient.forEachObjectField(p) { field, tok ->
                if (abortedByError) {
                    if (tok == JsonToken.START_OBJECT || tok == JsonToken.START_ARRAY) p.skipChildren()
                    return@forEachObjectField
                }
                when (field) {
                    "status" -> {
                        statusOk = FastHttpClient.readEnvelopeStatusOk(p, tok)
                        if (!statusOk) abortedByError = true
                    }
                    "msg" -> msg = NguonCParser.readTrimmedScalar(p, tok)
                    "message" -> message = NguonCParser.readTrimmedScalar(p, tok)
                    "pathImage" -> topPathImage = NguonCParser.readTrimmedScalar(p, tok)
                    "items" -> topItems = parseStreamVsmovItemsArray(p, tok, includeOriginName, collectHints)
                    "pagination" -> topPag = parseStreamVsmovPagination(p, tok)
                    "data" -> {
                        if (tok == JsonToken.START_OBJECT) {
                            FastHttpClient.forEachObjectField(p) { df, dt ->
                                when (df) {
                                    "APP_DOMAIN_CDN_IMAGE" -> dataAppDomainCdn = NguonCParser.readTrimmedScalar(p, dt)
                                    "pathImage" -> dataPathImage = NguonCParser.readTrimmedScalar(p, dt)
                                    "items" -> dataItems = parseStreamVsmovItemsArray(p, dt, includeOriginName, collectHints)
                                    "pagination" -> dataPag = parseStreamVsmovPagination(p, dt)
                                    else -> if (dt == JsonToken.START_OBJECT || dt == JsonToken.START_ARRAY) p.skipChildren()
                                }
                            }
                        } else if (tok == JsonToken.START_ARRAY) {
                            p.skipChildren()
                        }
                    }
                    else -> if (tok == JsonToken.START_OBJECT || tok == JsonToken.START_ARRAY) p.skipChildren()
                }
            }

            if (abortedByError || !statusOk) return null
            val rawItems = topItems ?: dataItems ?: return null
            val rawPag = topPag ?: dataPag
            val cdnBase = topPathImage ?: dataPathImage ?: dataAppDomainCdn ?: defaultCdnUrl

            val perPage = rawPag?.totalItemsPerPage?.takeIf { it > 0 }
            val totalItems = rawPag?.totalItems?.takeIf { it >= 0 }
            val totalPages = rawPag?.totalPages?.takeIf { it > 0 }
                ?: if (totalItems != null && perPage != null && totalItems > 0) {
                    (totalItems + perPage - 1) / perPage
                } else {
                    null
                }
            val currentPage = rawPag?.currentPage?.takeIf { it > 0 } ?: 1

            val paginate = if (rawPag != null) {
                FilmPaginate(
                    currentPage = currentPage,
                    totalPage = totalPages,
                    totalItems = totalItems,
                    itemsPerPage = perPage,
                )
            } else {
                null
            }

            val catalogIsMovie = catalogPath?.contains("phim-le", ignoreCase = true) == true
            val catalogIsSeries = catalogPath?.contains("phim-bo", ignoreCase = true) == true ||
                catalogPath?.contains("truyen-hinh-thuc-te", ignoreCase = true) == true ||
                catalogPath?.contains("tv-shows", ignoreCase = true) == true
            val hintCollector = if (hintSink != null) NguonCParser.CompactHintCollector(rawItems.size) else null

            val mappedItems = ArrayList<FilmItem>(rawItems.size)
            for (r in rawItems) {
                val singleVerticalPoster = resolveImageUrlString(r.rawVerticalUrl, cdnBase)
                val item = FilmItem(
                    slug = r.slug,
                    name = r.name,
                    originalName = r.originName,
                    thumbUrl = singleVerticalPoster,
                    posterUrl = null,
                    year = null,
                    quality = r.quality,
                    tmdbType = r.tmdbType,
                    score = r.score,
                )
                mappedItems.add(item)

                if (hintCollector != null && (r.tmdbId > 0 || !r.rawImdbId.isNullOrEmpty())) {
                    // VSMOV list items omit `type` / `episode_current` / `episode_total`: never assume a card
                    // without `tmdb.type` outside `phim-le`/`phim-bo` is a single movie (prevents 404 `/movie/{tvId}/credits`).
                    val inferredType = r.tmdbType ?: when {
                        catalogIsMovie -> "movie"
                        catalogIsSeries || r.tmdbSeason > 0 -> "tv"
                        else -> null
                    }
                    val likelySeries = inferredType == "tv"
                    val packed = NguonCApi.packTmdbHint(
                        tmdbId = r.tmdbId,
                        likelyIsSeries = likelySeries,
                        tmdbType = inferredType,
                        tmdbSeason = r.tmdbSeason,
                        typeKnown = inferredType != null,
                    )
                    hintCollector.add(r.slug.lowercase(Locale.ROOT), packed, if (r.tmdbId > 0) null else r.rawImdbId)
                }
            }

            if (hintSink != null && hintCollector != null && hintCollector.size > 0) {
                hintSink.recordBatchHints(hintCollector.slugs, hintCollector.packedHints, hintCollector.rawImdbIds, hintCollector.size)
            }

            return FilmListResponse(
                status = "success",
                message = message ?: msg,
                paginate = paginate,
                items = mappedItems,
            )
        }

        private fun parseStreamVsmovPagination(p: JsonParser, tok: JsonToken): StreamVsmovPag? {
            if (tok != JsonToken.START_OBJECT) {
                if (tok == JsonToken.START_ARRAY) p.skipChildren()
                return null
            }
            var totalItems: Int? = null
            var totalItemsPerPage: Int? = null
            var currentPage: Int? = null
            var totalPages: Int? = null
            FastHttpClient.forEachObjectField(p) { f, t ->
                when (f) {
                    "totalItems" -> totalItems = FastHttpClient.readNullableInt(p, t)
                    "totalItemsPerPage" -> totalItemsPerPage = FastHttpClient.readNullableInt(p, t)
                    "currentPage" -> currentPage = FastHttpClient.readNullableInt(p, t)
                    "totalPages" -> totalPages = FastHttpClient.readNullableInt(p, t)
                    else -> if (t == JsonToken.START_OBJECT || t == JsonToken.START_ARRAY) p.skipChildren()
                }
            }
            return StreamVsmovPag(
                totalItems = totalItems,
                totalItemsPerPage = totalItemsPerPage,
                currentPage = currentPage,
                totalPages = totalPages,
            )
        }

        private fun parseStreamVsmovItemsArray(
            p: JsonParser,
            tok: JsonToken,
            includeOriginName: Boolean,
            collectHints: Boolean,
        ): List<StreamRawVsmovItem>? {
            if (tok == JsonToken.VALUE_NULL) return null
            if (tok != JsonToken.START_ARRAY) {
                if (tok == JsonToken.START_OBJECT) p.skipChildren()
                return null
            }
            val out = ArrayList<StreamRawVsmovItem>(24)
            while (true) {
                val t = p.nextToken() ?: break
                if (t == JsonToken.END_ARRAY) break
                if (t == JsonToken.START_OBJECT) {
                    parseSingleStreamVsmovItem(p, includeOriginName, collectHints)?.let { out.add(it) }
                } else if (t == JsonToken.START_ARRAY) {
                    p.skipChildren()
                }
            }
            return out
        }

        private fun skipIfContainer(p: JsonParser, tok: JsonToken) {
            if (tok == JsonToken.START_OBJECT || tok == JsonToken.START_ARRAY) {
                p.skipChildren()
            }
        }

        private fun parseSingleStreamVsmovItem(
            p: JsonParser,
            includeOriginName: Boolean,
            collectHints: Boolean,
        ): StreamRawVsmovItem? {
            var name: String? = null
            var originName: String? = null
            var slug: String? = null
            var thumbUrl: String? = null
            var fallbackPosterUrl: String? = null
            var quality: String? = null
            var tmdbId = 0
            var tmdbType: String? = null
            var tmdbSeason = 0
            var tmdbVoteAvg = -1.0
            var tmdbVoteCount = -1
            var rawImdbId: String? = null
            var imdbVoteAvg = -1.0
            var imdbVoteCount = -1

            FastHttpClient.forEachObjectField(p) { f, t ->
                when (f) {
                    "name" -> name = NguonCParser.readTrimmedScalar(p, t)
                    "origin_name" -> {
                        if (includeOriginName || name == null) {
                            originName = NguonCParser.readTrimmedScalar(p, t)
                        } else {
                            skipIfContainer(p, t)
                        }
                    }
                    "slug" -> slug = NguonCParser.readTrimmedScalar(p, t)
                    "thumb_url" -> thumbUrl = FastHttpClient.readNullableCleanString(p, t)
                    "poster_url" -> {
                        // On VSMOV thumb_url is vertical 2:3; only read horizontal poster_url if thumb_url is absent
                        if (thumbUrl == null) {
                            fallbackPosterUrl = FastHttpClient.readNullableCleanString(p, t)
                        } else {
                            skipIfContainer(p, t)
                        }
                    }
                    "quality" -> quality = NguonCParser.readTrimmedScalar(p, t)
                    "tmdb" -> {
                        if (t == JsonToken.START_OBJECT) {
                            FastHttpClient.forEachObjectField(p) { tf, tt ->
                                when (tf) {
                                    "id" -> tmdbId = FastHttpClient.readNullableInt(p, tt) ?: 0
                                    "type" -> tmdbType = NguonCParser.readTrimmedScalar(p, tt)
                                    "season" -> tmdbSeason = FastHttpClient.readNullableInt(p, tt) ?: 0
                                    "vote_average" -> tmdbVoteAvg = FastHttpClient.readScoreDoubleOrNeg(p, tt)
                                    "vote_count" -> tmdbVoteCount = FastHttpClient.readNullableInt(p, tt) ?: -1
                                    else -> skipIfContainer(p, tt)
                                }
                            }
                        } else {
                            skipIfContainer(p, t)
                        }
                    }
                    "imdb" -> {
                        val needImdbId = collectHints && tmdbId <= 0
                        val hasTmdbScore = tmdbVoteAvg in 0.1..10.0 && tmdbVoteCount != 0
                        if ((needImdbId || !hasTmdbScore) && t == JsonToken.START_OBJECT) {
                            FastHttpClient.forEachObjectField(p) { imf, imt ->
                                when (imf) {
                                    "id" -> if (needImdbId) rawImdbId = NguonCParser.readTrimmedScalar(p, imt) else skipIfContainer(p, imt)
                                    "vote_average" -> imdbVoteAvg = FastHttpClient.readScoreDoubleOrNeg(p, imt)
                                    "vote_count" -> imdbVoteCount = FastHttpClient.readNullableInt(p, imt) ?: -1
                                    else -> skipIfContainer(p, imt)
                                }
                            }
                        } else {
                            skipIfContainer(p, t)
                        }
                    }
                    else -> skipIfContainer(p, t)
                }
            }

            val cleanSlug = slug ?: return null
            val cleanName = name ?: originName ?: return null
            val keptOriginName = if (includeOriginName) originName else null
            val cleanTmdbType = tmdbType?.lowercase(Locale.ROOT)?.takeIf { it == "tv" || it == "movie" }

            return StreamRawVsmovItem(
                slug = cleanSlug,
                name = cleanName,
                originName = keptOriginName,
                rawVerticalUrl = thumbUrl ?: fallbackPosterUrl,
                quality = quality,
                tmdbId = tmdbId,
                tmdbType = cleanTmdbType,
                tmdbSeason = tmdbSeason,
                rawImdbId = rawImdbId,
                score = NguonCParser.resolveApiVoteScore(tmdbVoteAvg, tmdbVoteCount, imdbVoteAvg, imdbVoteCount),
            )
        }

        internal fun parseDetailJson(
            json: String?,
            defaultCdnUrl: String = DEFAULT_IMAGE_CDN_URL,
            siteBaseUrl: String = DEFAULT_SITE_URL,
        ): FilmDetailResponse? = parseDetailBundleJson(json, defaultCdnUrl, siteBaseUrl)?.detailResponse

        internal fun parseDetailBundleJson(
            json: String?,
            defaultCdnUrl: String = DEFAULT_IMAGE_CDN_URL,
            siteBaseUrl: String = DEFAULT_SITE_URL,
        ): ParsedDetailBundle? {
            return parseDetailOutcomeJson(json, defaultCdnUrl, siteBaseUrl) as? ParsedDetailBundle
        }

        private fun parseDetailOutcomeStream(
            inputStream: InputStream,
            defaultCdnUrl: String,
            siteBaseUrl: String,
        ): Any? {
            return try {
                val env = NguonCParser.mapper.readValue<VSMOVDetailEnvelope>(inputStream)
                mapDetailEnvelopeOutcome(env, defaultCdnUrl, siteBaseUrl)
            } catch (e: Exception) {
                logError(e)
                null
            }
        }

        private fun parseDetailOutcomeJson(
            json: String?,
            defaultCdnUrl: String,
            siteBaseUrl: String,
        ): Any? {
            if (json.isNullOrBlank()) return null
            return try {
                val env = NguonCParser.mapper.readValue<VSMOVDetailEnvelope>(json)
                mapDetailEnvelopeOutcome(env, defaultCdnUrl, siteBaseUrl)
            } catch (e: Exception) {
                logError(e)
                null
            }
        }

        private fun mapDetailEnvelopeOutcome(
            env: VSMOVDetailEnvelope,
            defaultCdnUrl: String,
            siteBaseUrl: String,
        ): Any {
            if (!isEnvelopeSuccessful(env.status)) return NEGATIVE_DETAIL_SENTINEL

            val rawMovie = env.movie ?: env.data?.movie ?: env.data?.item ?: return NEGATIVE_DETAIL_SENTINEL
            if (rawMovie.slug.isNullOrBlank() && rawMovie.name.isNullOrBlank()) return NEGATIVE_DETAIL_SENTINEL

            val cdnBase = env.pathImage?.trim()?.takeIf { it.isNotEmpty() } ?: defaultCdnUrl
            val rawServers = env.episodes?.takeIf { it.isNotEmpty() }
                ?: env.data?.episodes?.takeIf { it.isNotEmpty() }
                ?: rawMovie.episodes.orEmpty()

            val movieLevelSubs = mergeSubtitleLists(rawMovie.subtitle, rawMovie.sub, rawMovie.subtitles)
            val subsBySourceKey = HashMap<String, List<VSMOVSubtitleTrackDto>>()
            val mappedServers = mapServers(rawServers, subsBySourceKey)

            val mappedDetail = mapToMovieDetail(rawMovie, mappedServers, cdnBase) ?: return NEGATIVE_DETAIL_SENTINEL
            val extra = extractExtraDetail(rawMovie, siteBaseUrl)
            return ParsedDetailBundle(
                detailResponse = FilmDetailResponse(
                    status = "success",
                    message = env.message ?: env.msg,
                    movie = mappedDetail,
                ),
                apiSubtitlesBySourceKey = subsBySourceKey,
                movieLevelSubtitles = movieLevelSubs,
                extra = extra,
            )
        }

        internal fun extractExtraDetail(
            dto: VSMOVMovieDto,
            siteBaseUrl: String = DEFAULT_SITE_URL,
        ): VSMOVExtraDetail {
            val tmdbId = parseAnyInt(dto.tmdb?.id)?.takeIf { it > 0 }
            val tmdbType = resolveTmdbType(dto.tmdb?.type, dto.type)
            val tmdbSeason = parseAnyInt(dto.tmdb?.season)?.takeIf { it > 0 }
            val imdbId = dto.imdb?.id?.trim()?.takeIf { it.startsWith("tt", ignoreCase = true) }

            val rawVoteCount = parseAnyInt(dto.tmdb?.voteCount)
            val rawVoteAvg = parseAnyDouble(dto.tmdb?.voteAverage)?.takeIf {
                it in 0.1..10.0 && (rawVoteCount ?: 1) > 0
            }
            val trailerUrl = NguonCParser.normalizeHttpUrl(dto.trailerUrl, siteBaseUrl)
            val actors = cleanPeopleList(dto.actor)
            val directors = cleanPeopleList(dto.director)

            return VSMOVExtraDetail(
                tmdbId = tmdbId,
                tmdbType = tmdbType,
                tmdbSeason = tmdbSeason,
                imdbId = imdbId,
                voteAverage = rawVoteAvg,
                voteCount = rawVoteCount,
                trailerUrl = trailerUrl,
                actors = actors,
                directors = directors,
            )
        }

        internal fun mapToMovieDetail(
            dto: VSMOVMovieDto,
            mappedServers: List<FilmEpisodeServer>,
            cdnBaseUrl: String,
        ): FilmDetail? {
            val slug = dto.slug?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val name = dto.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: dto.originName?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null

            val verticalPoster = resolveImageUrlString(dto.thumbUrl, cdnBaseUrl)
            val horizontalBackdrop = resolveImageUrlString(dto.posterUrl, cdnBaseUrl)
            val resolvedTmdbType = resolveTmdbType(dto.tmdb?.type, dto.type)

            val normalizedType = dto.type?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val explicitTotalEps = NguonCParser.parsePositiveInt(dto.episodeTotal)
            val maxItemsInAnyServer = mappedServers.maxOfOrNull { it.items?.size ?: 0 } ?: 0
            val inferredTotalEps: Any? = when {
                explicitTotalEps != null -> explicitTotalEps
                normalizedType == "single" && maxItemsInAnyServer <= 1 -> 1
                else -> dto.episodeTotal
            }

            val formats = buildFormatNames(
                rawType = normalizedType,
                explicitTotalEps = explicitTotalEps,
                episodeCurrent = dto.episodeCurrent,
                maxItemsInAnyServer = maxItemsInAnyServer,
                tmdbType = resolvedTmdbType,
            )
            val genres = cleanDistinctLabels(dto.category.orEmpty().mapNotNull { it.name })
            val countries = cleanDistinctLabels(dto.country.orEmpty().mapNotNull { it.name })

            return FilmDetail(
                slug = slug,
                name = name,
                originalName = dto.originName?.trim()?.takeIf { it.isNotEmpty() },
                thumbUrl = verticalPoster ?: horizontalBackdrop,
                posterUrl = horizontalBackdrop ?: verticalPoster,
                description = dto.content,
                year = dto.year,
                time = dto.time,
                quality = dto.quality,
                totalEpisodes = inferredTotalEps,
                currentEpisode = resolveCurrentEpisodeStatus(dto.episodeCurrent, dto.status),
                genres = genres,
                countries = countries,
                formats = formats,
                casts = null,
                director = null,
                episodes = mappedServers,
            )
        }

        internal fun normalizeVsmovServerName(rawServerName: String?): String {
            val cleaned = rawServerName?.replace(WHITESPACE_REGEX, " ")?.trim().orEmpty()
            return cleaned.ifEmpty { "Vietsub" }
        }

        internal fun buildSourceSubLookupKey(
            episodeSlug: String?,
            embedUrl: String?,
            m3u8Url: String?,
        ): String {
            val slugPart = episodeSlug?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val urlPart = (embedUrl ?: m3u8Url)?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return "$slugPart|$urlPart"
        }

        private fun mapServers(
            servers: List<VSMOVServerDto>,
            subsOut: MutableMap<String, List<VSMOVSubtitleTrackDto>>,
        ): List<FilmEpisodeServer> {
            if (servers.isEmpty()) return emptyList()
            val mapped = ArrayList<FilmEpisodeServer>(servers.size)
            for (srv in servers) {
                val cleanServerName = normalizeVsmovServerName(srv.serverName)
                val episodes = srv.serverData.orEmpty()
                if (episodes.isEmpty()) continue
                val items = ArrayList<FilmEpisodeItem>(episodes.size)
                for (ep in episodes) {
                    val embed = VSMOVStreamResolver.normalizeHttpCandidate(ep.linkEmbed ?: ep.embed)
                    val m3u8 = VSMOVStreamResolver.normalizeHttpCandidate(ep.linkM3u8)
                    if (embed == null && m3u8 == null) continue

                    val epName = ep.name?.trim()?.takeIf { it.isNotEmpty() }
                        ?: ep.filename?.trim()?.takeIf { it.isNotEmpty() }
                    val epSlug = ep.slug?.trim()

                    val epSubs = mergeSubtitleLists(ep.subtitle, ep.sub, ep.subtitles)
                    if (epSubs.isNotEmpty()) {
                        subsOut[buildSourceSubLookupKey(epSlug, embed, m3u8)] = epSubs
                    }

                    items.add(
                        FilmEpisodeItem(
                            episodeName = epName,
                            episodeSlug = epSlug,
                            embed = embed,
                            m3u8 = m3u8,
                        )
                    )
                }
                if (items.isNotEmpty()) {
                    mapped.add(
                        FilmEpisodeServer(
                            serverName = cleanServerName,
                            items = items,
                        )
                    )
                }
            }
            return mapped
        }

        private fun mergeSubtitleLists(
            a: List<VSMOVSubtitleTrackDto>?,
            b: List<VSMOVSubtitleTrackDto>?,
            c: List<VSMOVSubtitleTrackDto>?,
        ): List<VSMOVSubtitleTrackDto> {
            val size = (a?.size ?: 0) + (b?.size ?: 0) + (c?.size ?: 0)
            if (size == 0) return emptyList()
            if (b.isNullOrEmpty() && c.isNullOrEmpty()) return a.orEmpty()
            if (a.isNullOrEmpty() && c.isNullOrEmpty()) return b.orEmpty()
            if (a.isNullOrEmpty() && b.isNullOrEmpty()) return c.orEmpty()
            val out = ArrayList<VSMOVSubtitleTrackDto>(size)
            if (!a.isNullOrEmpty()) out.addAll(a)
            if (!b.isNullOrEmpty()) out.addAll(b)
            if (!c.isNullOrEmpty()) out.addAll(c)
            return out
        }

        private fun cleanDistinctLabels(values: List<String>): List<String> {
            if (values.isEmpty()) return emptyList()
            val out = ArrayList<String>(values.size)
            for (raw in values) {
                val v = raw.trim()
                if (v.isNotEmpty() && !out.contains(v)) {
                    out.add(v)
                }
            }
            return out
        }

        private fun buildFormatNames(
            rawType: String,
            explicitTotalEps: Int?,
            episodeCurrent: String?,
            maxItemsInAnyServer: Int,
            tmdbType: String?,
        ): List<String> {
            return when (rawType) {
                "single" -> listOf("Phim lẻ")
                "series" -> listOf("Phim bộ")
                "tvshows" -> listOf("TV Shows", "Phim bộ")
                "hoathinh" -> {
                    val isSingleAnime = (explicitTotalEps == 1 && maxItemsInAnyServer <= 1) ||
                        (explicitTotalEps == null &&
                            maxItemsInAnyServer <= 1 &&
                            episodeCurrent?.trim()?.equals("Full", ignoreCase = true) == true &&
                            tmdbType != "tv")
                    if (isSingleAnime) {
                        listOf("Hoạt hình", "Phim lẻ")
                    } else if ((explicitTotalEps ?: 0) > 1 || maxItemsInAnyServer > 1 || tmdbType == "tv") {
                        listOf("Hoạt hình", "Phim bộ")
                    } else {
                        listOf("Hoạt hình")
                    }
                }
                else -> emptyList()
            }
        }

        private fun resolveCurrentEpisodeStatus(
            episodeCurrent: String?,
            status: String?,
        ): String? {
            val cur = episodeCurrent?.trim()?.takeIf { it.isNotEmpty() }
            if (cur != null) return cur
            return when (status?.trim()?.lowercase(Locale.ROOT)) {
                "trailer" -> "Trailer"
                "completed" -> "Hoàn tất"
                "ongoing" -> "Đang chiếu"
                else -> null
            }
        }

        private fun resolveTmdbType(rawTmdbType: String?, filmType: String?): String? {
            return rawTmdbType?.trim()?.lowercase(Locale.ROOT)?.takeIf { it == "movie" || it == "tv" }
                ?: when (filmType?.trim()?.lowercase(Locale.ROOT)) {
                    "single" -> "movie"
                    "series", "tvshows" -> "tv"
                    else -> null
                }
        }

        private fun cleanPeopleList(people: List<String>?): List<String> {
            if (people.isNullOrEmpty()) return emptyList()
            val out = ArrayList<String>(people.size)
            val seen = HashSet<String>(people.size * 2)
            for (raw in people) {
                for (part in raw.split(',', ';')) {
                    val clean = part.trim()
                    if (clean.isNotEmpty() &&
                        !clean.equals("Đang cập nhật", ignoreCase = true) &&
                        !clean.equals("N/A", ignoreCase = true) &&
                        !clean.equals("null", ignoreCase = true) &&
                        seen.add(clean.lowercase(Locale.ROOT))
                    ) {
                        out.add(clean)
                    }
                }
            }
            return out
        }
    }
}
