package com.lotusstream.sources.vsmov

import android.content.ComponentCallbacks2
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.StringUtils.encodeUri
import com.lagradost.cloudstream3.utils.httpsify
import com.lotusstream.FastHttpClient
import com.lotusstream.NguonCApi
import com.lotusstream.NguonCDetailResponse
import com.lotusstream.NguonCEpisodeItem
import com.lotusstream.NguonCEpisodeServer
import com.lotusstream.NguonCFilmItem
import com.lotusstream.NguonCImdbInfo
import com.lotusstream.NguonCListResponse
import com.lotusstream.NguonCMovieDetail
import com.lotusstream.NguonCPaginate
import com.lotusstream.NguonCParser
import com.lotusstream.NguonCTmdbInfo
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
 * Source Adapter for VSMOV (`https://vsmov.com` / REST API `https://vsmov.com/api`).
 *
 * Verified against official documentation (`https://vsmov.com/api-document`) and live API responses:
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
 * - Verified Image Orientation on VSMOV (`vsmov.com/storage/images` & `team.vsmov.com/storage/images`):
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

    data class ParsedDetailBundle(
        val detailResponse: NguonCDetailResponse,
        /** Map of `"${normalizedServerName}|${episodeSlug}|${embedUrl}"` -> API-provided subtitle tracks (if any). */
        val apiSubtitlesBySourceKey: Map<String, List<VSMOVSubtitleTrackDto>>,
        val movieLevelSubtitles: List<VSMOVSubtitleTrackDto>,
    )

    private class CacheEntry(
        @Volatile var body: String?,
        val expiresAtMs: Long,
        @Volatile var parsed: Any? = null,
    )

    private val cacheLock = Any()
    private val metadataCache = object : LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    private val inFlightLock = Any()
    private val inFlightRequests = HashMap<String, Deferred<CacheEntry?>>()

    @Volatile
    private var ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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

    override suspend fun getFilmsByCatalog(endpointPath: String, page: Int): NguonCListResponse? {
        val cleanPath = endpointPath.trim('/').removePrefix("api/")
        if (cleanPath.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val separator = if (cleanPath.contains('?')) '&' else '?'
        val isFixed24Latest = cleanPath.startsWith("danh-sach/phim-moi-cap-nhat", ignoreCase = true)
        val limitSuffix = if (isFixed24Latest || cleanPath.contains("limit=")) "" else "&limit=$DEFAULT_PAGE_LIMIT"
        val url = "$apiBaseUrl/$cleanPath${separator}page=$safePage$limitSuffix"
        val ttl = if (safePage == 1) HOME_LIST_CACHE_TTL_MS else LIST_CACHE_TTL_MS
        return getListResponseCached(url, ttl)
    }

    /** `GET /api/danh-sach/phim-moi-cap-nhat?page={page}` (fixed 24 items/page per VSMOV docs). */
    suspend fun getLatestFilms(page: Int = 1): NguonCListResponse? {
        val safePage = page.coerceAtLeast(1)
        return getListResponseCached("$apiBaseUrl/danh-sach/phim-moi-cap-nhat?page=$safePage", LIST_CACHE_TTL_MS)
    }

    /** `GET /api/danh-sach` or `GET /api/danh-sach/{slug}` with full VSMOV query filters. */
    suspend fun getCatalogFilms(
        catalogSlug: String? = null,
        page: Int = 1,
        filters: FilterOptions? = null,
    ): NguonCListResponse? {
        val cleanSlug = catalogSlug?.trim('/').orEmpty()
        val path = if (cleanSlug.isEmpty()) "danh-sach" else "danh-sach/${encodePathSegment(cleanSlug)}"
        return getFilteredList(path, page, filters)
    }

    /** `GET /api/danh-sach/subteam?page={page}&limit={limit}` */
    suspend fun getSubteamFilms(page: Int = 1, filters: FilterOptions? = null): NguonCListResponse? {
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
    ): NguonCListResponse? {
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
    ): NguonCListResponse? {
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
    ): NguonCListResponse? {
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
    ): NguonCListResponse? {
        val cleanCode = code.trim()
        if (cleanCode.isBlank()) return null
        return getFilteredList("code/${encodePathSegment(cleanCode)}", page, filters)
    }

    /** `GET /api/dien-vien` */
    suspend fun getActors(): List<VSMOVTaxonomyItem> {
        return fetchTaxonomyList("$apiBaseUrl/dien-vien")
    }

    override suspend fun searchFilms(keyword: String, page: Int): NguonCListResponse? {
        return searchFilms(keyword, page, limit = DEFAULT_PAGE_LIMIT)
    }

    suspend fun searchFilms(
        keyword: String,
        page: Int = 1,
        limit: Int = DEFAULT_PAGE_LIMIT,
    ): NguonCListResponse? {
        val normalized = keyword.trim().replace(WHITESPACE_REGEX, " ")
        if (normalized.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val safeLimit = limit.coerceIn(1, 64)
        val encodedKeyword = URLEncoder.encode(normalized, "UTF-8")
        val url = "$apiBaseUrl/tim-kiem?keyword=$encodedKeyword&page=$safePage&limit=$safeLimit"
        return getListResponseCached(url, SEARCH_CACHE_TTL_MS)
    }

    override suspend fun getFilmDetail(slugOrUrl: String): NguonCDetailResponse? {
        return getFilmDetailBundle(slugOrUrl)?.detailResponse
    }

    suspend fun getFilmDetailBundle(slugOrUrl: String): ParsedDetailBundle? {
        val slug = extractSlug(slugOrUrl, siteUrl, apiBaseUrl) ?: return null
        val encodedSlug = encodePathSegment(slug)
        val url = "$apiBaseUrl/phim/$encodedSlug"
        val entry = getJsonEntryCached(url, DETAIL_CACHE_TTL_MS)
        return parseCachedDetailBundle(entry)
    }

    override fun getCachedFilmDetail(slugOrUrl: String): NguonCDetailResponse? {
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
        return parseCachedDetailBundle(cachedEntry)?.detailResponse
    }

    override fun prefetchCatalogPage(endpointPath: String, page: Int) {
        ensureIoScope().launch { runCatching { getFilmsByCatalog(endpointPath, page) } }
    }

    override fun prefetchSearchPage(keyword: String, page: Int) {
        ensureIoScope().launch { runCatching { searchFilms(keyword, page) } }
    }

    fun clearCache() {
        cacheGen.incrementAndGet()
        synchronized(cacheLock) {
            metadataCache.clear()
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> clearCache()
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> {
                val now = System.currentTimeMillis()
                synchronized(cacheLock) {
                    val it = metadataCache.entries.iterator()
                    while (it.hasNext()) {
                        if (now >= it.next().value.expiresAtMs) it.remove()
                    }
                }
            }
        }
    }

    override fun close() {
        FastHttpClient.unregisterTrimmable(this)
        synchronized(inFlightLock) {
            inFlightRequests.clear()
            ioScope.cancel()
        }
        clearCache()
    }

    private suspend fun fetchTaxonomyList(url: String): List<VSMOVTaxonomyItem> {
        val entry = getJsonEntryCached(url, TAXONOMY_CACHE_TTL_MS) ?: return emptyList()
        (entry.parsed as? List<*>)?.filterIsInstance<VSMOVTaxonomyItem>()?.let { return it }
        synchronized(entry) {
            (entry.parsed as? List<*>)?.filterIsInstance<VSMOVTaxonomyItem>()?.let { return it }
            val raw = entry.body ?: return emptyList()
            return runCatching {
                val env = NguonCParser.mapper.readValue<VSMOVTaxonomyEnvelope>(raw)
                if (!isEnvelopeSuccessful(env.status)) emptyList() else env.data?.items.orEmpty()
            }.getOrDefault(emptyList()).also {
                entry.parsed = it
                entry.body = null
            }
        }
    }

    private suspend fun getFilteredList(
        basePath: String,
        page: Int,
        filters: FilterOptions?,
    ): NguonCListResponse? {
        val safePage = page.coerceAtLeast(1)
        val effectiveFilters = filters ?: FilterOptions(limit = DEFAULT_PAGE_LIMIT)
        val querySuffix = buildFilterQuerySuffix(
            if (effectiveFilters.limit == null) effectiveFilters.copy(limit = DEFAULT_PAGE_LIMIT) else effectiveFilters
        )
        val url = "$apiBaseUrl/${basePath.trim('/')}?page=$safePage$querySuffix"
        return getListResponseCached(url, LIST_CACHE_TTL_MS)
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

    private fun parseCachedList(entry: CacheEntry?): NguonCListResponse? {
        if (entry == null) return null
        (entry.parsed as? NguonCListResponse)?.let { return it }
        synchronized(entry) {
            (entry.parsed as? NguonCListResponse)?.let { return it }
            val raw = entry.body ?: return null
            return parseListJson(raw, imageCdnUrl)?.also {
                entry.parsed = it
                entry.body = null
            }
        }
    }

    private fun parseCachedDetailBundle(entry: CacheEntry?): ParsedDetailBundle? {
        if (entry == null) return null
        (entry.parsed as? ParsedDetailBundle)?.let { return it }
        synchronized(entry) {
            (entry.parsed as? ParsedDetailBundle)?.let { return it }
            val raw = entry.body ?: return null
            return parseDetailBundleJson(raw, imageCdnUrl)?.also {
                entry.parsed = it
                entry.body = null
            }
        }
    }

    private suspend fun getListResponseCached(
        url: String,
        ttlMs: Long,
    ): NguonCListResponse? {
        if (httpFetcher != null) {
            return parseCachedList(getJsonEntryCached(url, ttlMs))
        }

        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val hit = metadataCache[url]
            if (hit != null) {
                if (now < hit.expiresAtMs) {
                    return parseCachedList(hit)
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

        return parseCachedList(immediateHit ?: deferred?.await())
    }

    private suspend fun fetchListStreamWithSingleRetry(url: String): NguonCListResponse? {
        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            when (
                val outcome = FastHttpClient.executeStreamingGet(
                    url = url,
                    headers = okRequestHeaders,
                    timeoutSec = REQUEST_TIMEOUT_SECONDS,
                    allowDiskCache = false,
                    streamParser = { stream -> parseListStream(stream, imageCdnUrl) },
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
        const val DEFAULT_SITE_URL = "https://vsmov.com"
        const val DEFAULT_API_BASE_URL = "https://vsmov.com/api"
        const val DEFAULT_IMAGE_CDN_URL = "https://vsmov.com/storage/images"

        private const val DEFAULT_PAGE_LIMIT = 24
        private const val REQUEST_TIMEOUT_SECONDS = 15L
        private const val MAX_ATTEMPTS = 2
        private const val RETRY_DELAY_MS = 450L
        private const val MAX_CACHE_ENTRIES = 64
        private const val HOME_LIST_CACHE_TTL_MS = 3 * 60 * 1000L
        private const val LIST_CACHE_TTL_MS = 2 * 60 * 1000L
        private const val SEARCH_CACHE_TTL_MS = 90 * 1000L
        private const val DETAIL_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val TAXONOMY_CACHE_TTL_MS = 30 * 60 * 1000L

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
                normalized.removePrefix(apiBaseUrl).removePrefix(siteUrl)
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

        internal fun jsonNodeAsCleanString(node: JsonNode?): String? {
            if (node == null || node.isNull || node.isObject || node.isArray) return null
            val text = node.asText()?.trim() ?: return null
            if (text.isEmpty() ||
                text.equals("null", ignoreCase = true) ||
                text.equals("undefined", ignoreCase = true) ||
                text.equals("N/A", ignoreCase = true)
            ) {
                return null
            }
            return text
        }

        internal fun resolveImageUrl(
            node: JsonNode?,
            cdnBaseUrl: String = DEFAULT_IMAGE_CDN_URL,
        ): String? = resolveImageUrlString(jsonNodeAsCleanString(node), cdnBaseUrl)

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

        private class StreamRawVsmovItem(
            val id: String?,
            val slug: String,
            val name: String,
            val originName: String?,
            val rawThumbUrl: String?,
            val rawPosterUrl: String?,
            val inferredTotalEps: Any?,
            val currentEpisode: String?,
            val quality: String?,
            val language: String?,
            val year: Any?,
            val tmdb: NguonCTmdbInfo?,
            val imdb: NguonCImdbInfo?,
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
        ): NguonCListResponse? {
            return try {
                NguonCParser.mapper.factory.createParser(inputStream).use { p ->
                    parseListStream(p, defaultCdnUrl)
                }
            } catch (e: Exception) {
                logError(e)
                null
            }
        }

        internal fun parseListJson(
            json: String?,
            defaultCdnUrl: String = DEFAULT_IMAGE_CDN_URL,
        ): NguonCListResponse? {
            if (json.isNullOrBlank()) return null
            return try {
                NguonCParser.mapper.factory.createParser(json).use { p ->
                    parseListStream(p, defaultCdnUrl)
                }
            } catch (e: Exception) {
                logError(e)
                null
            }
        }

        /**
         * Single-pass UTF-8 streaming parser for VSMOV list & search responses.
         * Skips `{}` malformed image objects without allocating `JsonNode` trees and skips bulky
         * unused fields (`content`, `actor`, `director`, `category`, `country`, `subtitles`, `created`, `modified`).
         */
        internal fun parseListStream(
            p: JsonParser,
            defaultCdnUrl: String = DEFAULT_IMAGE_CDN_URL,
        ): NguonCListResponse? {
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

            while (p.nextToken() != JsonToken.END_OBJECT) {
                val field = p.currentName ?: continue
                val tok = p.nextToken() ?: break
                when (field) {
                    "status" -> {
                        statusOk = FastHttpClient.readEnvelopeStatusOk(p, tok)
                        if (!statusOk) return null
                    }
                    "msg" -> msg = NguonCParser.readTrimmedScalar(p, tok)
                    "message" -> message = NguonCParser.readTrimmedScalar(p, tok)
                    "pathImage" -> topPathImage = NguonCParser.readTrimmedScalar(p, tok)
                    "items" -> topItems = parseStreamVsmovItemsArray(p, tok)
                    "pagination" -> topPag = parseStreamVsmovPagination(p, tok)
                    "data" -> {
                        if (tok == JsonToken.START_OBJECT) {
                            while (p.nextToken() != JsonToken.END_OBJECT) {
                                val df = p.currentName ?: continue
                                val dt = p.nextToken() ?: break
                                when (df) {
                                    "APP_DOMAIN_CDN_IMAGE" -> dataAppDomainCdn = NguonCParser.readTrimmedScalar(p, dt)
                                    "pathImage" -> dataPathImage = NguonCParser.readTrimmedScalar(p, dt)
                                    "items" -> dataItems = parseStreamVsmovItemsArray(p, dt)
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

            if (!statusOk) return null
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
                NguonCPaginate(
                    currentPage = currentPage,
                    totalPage = totalPages,
                    totalItems = totalItems,
                    itemsPerPage = perPage,
                )
            } else {
                null
            }

            val mappedItems = ArrayList<NguonCFilmItem>(rawItems.size)
            for (r in rawItems) {
                val verticalPoster = resolveImageUrlString(r.rawThumbUrl, cdnBase)
                val horizontalBackdrop = resolveImageUrlString(r.rawPosterUrl, cdnBase)
                mappedItems.add(
                    NguonCFilmItem(
                        id = r.id,
                        name = r.name,
                        slug = r.slug,
                        originalName = r.originName,
                        thumbUrl = verticalPoster ?: horizontalBackdrop,
                        posterUrl = horizontalBackdrop ?: verticalPoster,
                        totalEpisodes = r.inferredTotalEps,
                        currentEpisode = r.currentEpisode,
                        quality = r.quality,
                        language = r.language,
                        year = r.year,
                        tmdb = r.tmdb,
                        imdb = r.imdb,
                    )
                )
            }

            return NguonCListResponse(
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
            while (p.nextToken() != JsonToken.END_OBJECT) {
                val f = p.currentName ?: continue
                val t = p.nextToken() ?: break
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

        private fun parseStreamVsmovItemsArray(p: JsonParser, tok: JsonToken): List<StreamRawVsmovItem>? {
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
                    parseSingleStreamVsmovItem(p)?.let { out.add(it) }
                } else if (t == JsonToken.START_ARRAY) {
                    p.skipChildren()
                }
            }
            return out
        }

        private fun parseSingleStreamVsmovItem(p: JsonParser): StreamRawVsmovItem? {
            var id: String? = null
            var name: String? = null
            var originName: String? = null
            var slug: String? = null
            var type: String? = null
            var status: String? = null
            var posterUrl: String? = null
            var thumbUrl: String? = null
            var episodeCurrent: String? = null
            var episodeTotal: Any? = null
            var quality: String? = null
            var lang: String? = null
            var year: Any? = null
            var tmdbId: Int? = null
            var tmdbType: String? = null
            var tmdbSeason: Int? = null
            var hasTmdbObj = false
            var imdbId: String? = null

            while (p.nextToken() != JsonToken.END_OBJECT) {
                val f = p.currentName ?: continue
                val t = p.nextToken() ?: break
                when (f) {
                    "_id" -> id = NguonCParser.readTrimmedScalar(p, t)
                    "name" -> name = NguonCParser.readTrimmedScalar(p, t)
                    "origin_name" -> originName = NguonCParser.readTrimmedScalar(p, t)
                    "slug" -> slug = NguonCParser.readTrimmedScalar(p, t)
                    "type" -> type = NguonCParser.readTrimmedScalar(p, t)
                    "status" -> status = NguonCParser.readTrimmedScalar(p, t)
                    "poster_url" -> posterUrl = FastHttpClient.readNullableCleanString(p, t)
                    "thumb_url" -> thumbUrl = FastHttpClient.readNullableCleanString(p, t)
                    "episode_current" -> episodeCurrent = NguonCParser.readTrimmedScalar(p, t)
                    "episode_total" -> episodeTotal = FastHttpClient.readTotalEpisodesScalar(p, t)
                    "quality" -> quality = NguonCParser.readTrimmedScalar(p, t)
                    "lang" -> lang = NguonCParser.readTrimmedScalar(p, t)
                    "year" -> year = FastHttpClient.readYearOrRawScalar(p, t)
                    "tmdb" -> {
                        if (t == JsonToken.START_OBJECT) {
                            hasTmdbObj = true
                            while (p.nextToken() != JsonToken.END_OBJECT) {
                                val tf = p.currentName ?: continue
                                val tt = p.nextToken() ?: break
                                when (tf) {
                                    "id" -> tmdbId = FastHttpClient.readNullableInt(p, tt)
                                    "type" -> tmdbType = NguonCParser.readTrimmedScalar(p, tt)
                                    "season" -> tmdbSeason = FastHttpClient.readNullableInt(p, tt)
                                    else -> if (tt == JsonToken.START_OBJECT || tt == JsonToken.START_ARRAY) p.skipChildren()
                                }
                            }
                        } else if (t == JsonToken.START_ARRAY) {
                            p.skipChildren()
                        }
                    }
                    "imdb" -> {
                        if (t == JsonToken.START_OBJECT) {
                            while (p.nextToken() != JsonToken.END_OBJECT) {
                                val inf = p.currentName ?: continue
                                val intok = p.nextToken() ?: break
                                if (inf == "id") {
                                    imdbId = NguonCParser.readTrimmedScalar(p, intok)
                                } else if (intok == JsonToken.START_OBJECT || intok == JsonToken.START_ARRAY) {
                                    p.skipChildren()
                                }
                            }
                        } else if (t == JsonToken.START_ARRAY) {
                            p.skipChildren()
                        }
                    }
                    else -> if (t == JsonToken.START_OBJECT || t == JsonToken.START_ARRAY) p.skipChildren()
                }
            }

            val cleanSlug = slug ?: return null
            val cleanName = name ?: originName ?: return null

            val tmdbDto = if (hasTmdbObj) VSMOVTmdbDto(id = tmdbId, type = tmdbType, season = tmdbSeason) else null
            val tmdbInfo = mapTmdbInfo(tmdbDto, type)
            val imdbInfo = if (imdbId != null && imdbId.startsWith("tt", ignoreCase = true)) NguonCImdbInfo(id = imdbId) else null

            val normalizedType = type?.lowercase(Locale.ROOT).orEmpty()
            val explicitTotalEps = NguonCParser.parsePositiveInt(episodeTotal)
            val inferredTotalEps: Any? = when {
                explicitTotalEps != null -> explicitTotalEps
                normalizedType == "single" -> 1
                else -> episodeTotal
            }

            return StreamRawVsmovItem(
                id = id,
                slug = cleanSlug,
                name = cleanName,
                originName = originName,
                rawThumbUrl = thumbUrl,
                rawPosterUrl = posterUrl,
                inferredTotalEps = inferredTotalEps,
                currentEpisode = resolveCurrentEpisodeStatus(episodeCurrent, status),
                quality = quality,
                language = lang,
                year = year,
                tmdb = tmdbInfo,
                imdb = imdbInfo,
            )
        }

        internal fun parseDetailJson(
            json: String?,
            defaultCdnUrl: String = DEFAULT_IMAGE_CDN_URL,
        ): NguonCDetailResponse? = parseDetailBundleJson(json, defaultCdnUrl)?.detailResponse

        internal fun parseDetailBundleJson(
            json: String?,
            defaultCdnUrl: String = DEFAULT_IMAGE_CDN_URL,
        ): ParsedDetailBundle? {
            if (json.isNullOrBlank()) return null
            return try {
                val env = NguonCParser.mapper.readValue<VSMOVDetailEnvelope>(json)
                if (!isEnvelopeSuccessful(env.status)) return null

                val rawMovie = env.movie ?: env.data?.movie ?: env.data?.item ?: return null
                if (rawMovie.slug.isNullOrBlank() && rawMovie.name.isNullOrBlank()) return null

                val cdnBase = env.pathImage?.trim()?.takeIf { it.isNotEmpty() } ?: defaultCdnUrl
                val rawServers = env.episodes?.takeIf { it.isNotEmpty() }
                    ?: env.data?.episodes?.takeIf { it.isNotEmpty() }
                    ?: rawMovie.episodes.orEmpty()

                val movieLevelSubs = extractApiSubtitleDtos(rawMovie.subtitle, rawMovie.sub, rawMovie.subtitles)
                val subsBySourceKey = HashMap<String, List<VSMOVSubtitleTrackDto>>()
                val mappedServers = mapServers(rawServers, subsBySourceKey)

                val mappedDetail = mapToMovieDetail(rawMovie, mappedServers, cdnBase) ?: return null
                ParsedDetailBundle(
                    detailResponse = NguonCDetailResponse(
                        status = "success",
                        message = env.message ?: env.msg,
                        movie = mappedDetail,
                    ),
                    apiSubtitlesBySourceKey = subsBySourceKey,
                    movieLevelSubtitles = movieLevelSubs,
                )
            } catch (e: Exception) {
                logError(e)
                null
            }
        }

        internal fun mapToFilmItem(
            dto: VSMOVMovieDto,
            cdnBaseUrl: String,
        ): NguonCFilmItem? {
            val slug = dto.slug?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val name = dto.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: dto.originName?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null

            // Verified on live vsmov.com & team.vsmov.com:
            // - `thumb_url` is 2:3 vertical poster (720x1080 / 2000x3000) -> shared `thumbUrl`
            // - `poster_url` is 16:9 horizontal backdrop (1920x1080 / 3840x2160) -> shared `posterUrl`
            val verticalPoster = resolveImageUrl(dto.thumbUrl, cdnBaseUrl)
            val horizontalBackdrop = resolveImageUrl(dto.posterUrl, cdnBaseUrl)

            val tmdbInfo = mapTmdbInfo(dto.tmdb, dto.type)
            val imdbInfo = mapImdbInfo(dto.imdb)
            val normalizedType = dto.type?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val explicitTotalEps = NguonCParser.parsePositiveInt(dto.episodeTotal)
            val inferredTotalEps: Any? = when {
                explicitTotalEps != null -> explicitTotalEps
                normalizedType == "single" -> 1
                else -> dto.episodeTotal
            }

            return NguonCFilmItem(
                id = dto.id?.toString(),
                name = name,
                slug = slug,
                originalName = dto.originName?.trim()?.takeIf { it.isNotEmpty() },
                thumbUrl = verticalPoster ?: horizontalBackdrop,
                posterUrl = horizontalBackdrop ?: verticalPoster,
                created = dto.created?.time,
                modified = dto.modified?.time,
                description = dto.content,
                totalEpisodes = inferredTotalEps,
                currentEpisode = resolveCurrentEpisodeStatus(dto.episodeCurrent, dto.status),
                time = dto.time,
                quality = dto.quality,
                language = dto.lang?.trim()?.takeIf { it.isNotEmpty() },
                director = joinCleanPeople(dto.director),
                casts = joinCleanPeople(dto.actor),
                year = dto.year,
                tmdb = tmdbInfo,
                imdb = imdbInfo,
            )
        }

        internal fun mapToMovieDetail(
            dto: VSMOVMovieDto,
            mappedServers: List<NguonCEpisodeServer>,
            cdnBaseUrl: String,
        ): NguonCMovieDetail? {
            val slug = dto.slug?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val name = dto.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: dto.originName?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null

            val verticalPoster = resolveImageUrl(dto.thumbUrl, cdnBaseUrl)
            val horizontalBackdrop = resolveImageUrl(dto.posterUrl, cdnBaseUrl)
            val tmdbInfo = mapTmdbInfo(dto.tmdb, dto.type)
            val imdbInfo = mapImdbInfo(dto.imdb)

            val normalizedType = dto.type?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val explicitTotalEps = NguonCParser.parsePositiveInt(dto.episodeTotal)
            val maxItemsInAnyServer = mappedServers.maxOfOrNull { it.items?.size ?: 0 } ?: 0
            val inferredTotalEps: Any? = when {
                explicitTotalEps != null -> explicitTotalEps
                normalizedType == "single" && maxItemsInAnyServer <= 1 -> 1
                else -> dto.episodeTotal
            }

            val categoryMap = buildCategoryMap(
                rawType = normalizedType,
                genres = dto.category.orEmpty(),
                countries = dto.country.orEmpty(),
                year = dto.year,
                explicitTotalEps = explicitTotalEps,
                episodeCurrent = dto.episodeCurrent,
                maxItemsInAnyServer = maxItemsInAnyServer,
                tmdbType = tmdbInfo?.type,
            )

            return NguonCMovieDetail(
                id = dto.id?.toString(),
                name = name,
                slug = slug,
                originalName = dto.originName?.trim()?.takeIf { it.isNotEmpty() },
                thumbUrl = verticalPoster ?: horizontalBackdrop,
                posterUrl = horizontalBackdrop ?: verticalPoster,
                created = dto.created?.time,
                modified = dto.modified?.time,
                description = dto.content,
                totalEpisodes = inferredTotalEps,
                currentEpisode = resolveCurrentEpisodeStatus(dto.episodeCurrent, dto.status),
                time = dto.time,
                quality = dto.quality,
                language = dto.lang?.trim()?.takeIf { it.isNotEmpty() },
                director = joinCleanPeople(dto.director),
                casts = joinCleanPeople(dto.actor),
                year = dto.year,
                category = null,
                tmdb = tmdbInfo,
                imdb = imdbInfo,
                episodes = mappedServers,
                parsedCategories = categoryMap,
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
        ): List<NguonCEpisodeServer> {
            if (servers.isEmpty()) return emptyList()
            val mapped = ArrayList<NguonCEpisodeServer>(servers.size)
            for (srv in servers) {
                val cleanServerName = normalizeVsmovServerName(srv.serverName)
                val episodes = srv.serverData.orEmpty()
                if (episodes.isEmpty()) continue
                val items = ArrayList<NguonCEpisodeItem>(episodes.size)
                for (ep in episodes) {
                    val embed = VSMOVStreamResolver.normalizeHttpCandidate(
                        jsonNodeAsCleanString(ep.linkEmbed) ?: jsonNodeAsCleanString(ep.embed)
                    )
                    val m3u8 = VSMOVStreamResolver.normalizeHttpCandidate(jsonNodeAsCleanString(ep.linkM3u8))
                    if (embed == null && m3u8 == null) continue

                    val epName = ep.name?.trim()?.takeIf { it.isNotEmpty() }
                        ?: ep.filename?.trim()?.takeIf { it.isNotEmpty() }
                    val epSlug = ep.slug?.trim()

                    val epSubs = extractApiSubtitleDtos(ep.subtitle, ep.sub, ep.subtitles)
                    if (epSubs.isNotEmpty()) {
                        subsOut[buildSourceSubLookupKey(epSlug, embed, m3u8)] = epSubs
                    }

                    items.add(
                        NguonCEpisodeItem(
                            name = epName,
                            slug = epSlug,
                            embed = embed,
                            m3u8 = m3u8,
                        )
                    )
                }
                if (items.isNotEmpty()) {
                    mapped.add(
                        NguonCEpisodeServer(
                            serverName = cleanServerName,
                            items = items,
                        )
                    )
                }
            }
            return mapped
        }

        internal fun extractApiSubtitleDtos(vararg nodes: JsonNode?): List<VSMOVSubtitleTrackDto> {
            val out = ArrayList<VSMOVSubtitleTrackDto>(2)
            for (node in nodes) {
                collectSubtitleNode(node, out)
            }
            return out
        }

        private fun collectSubtitleNode(node: JsonNode?, out: MutableList<VSMOVSubtitleTrackDto>) {
            if (node == null || node.isNull) return
            when {
                node.isTextual -> {
                    val url = node.asText().trim()
                    if (url.isNotEmpty() && !url.equals("null", ignoreCase = true)) {
                        out.add(VSMOVSubtitleTrackDto(url = url))
                    }
                }
                node.isArray -> {
                    val iter = node.elements()
                    while (iter.hasNext()) {
                        collectSubtitleNode(iter.next(), out)
                    }
                }
                node.isObject -> {
                    val urlField = node.get("url") ?: node.get("file") ?: node.get("src")
                    if (urlField != null && urlField.isTextual) {
                        runCatching {
                            NguonCParser.mapper.treeToValue(node, VSMOVSubtitleTrackDto::class.java)
                        }.getOrNull()?.let { out.add(it) }
                    } else {
                        // Support map form {"vie": "https://.../vi.vtt", "eng": "https://.../en.vtt"}
                        val fields = node.fields()
                        while (fields.hasNext()) {
                            val entry = fields.next()
                            val v = entry.value
                            if (v != null && v.isTextual) {
                                val u = v.asText().trim()
                                if (u.isNotEmpty()) {
                                    out.add(VSMOVSubtitleTrackDto(code = entry.key, url = u))
                                }
                            }
                        }
                    }
                }
            }
        }

        private fun buildCategoryMap(
            rawType: String,
            genres: List<VSMOVTaxonomyItem>,
            countries: List<VSMOVTaxonomyItem>,
            year: Any?,
            explicitTotalEps: Int?,
            episodeCurrent: String?,
            maxItemsInAnyServer: Int,
            tmdbType: String?,
        ): Map<String, List<String>> {
            val out = LinkedHashMap<String, List<String>>(4)

            fun addGroup(groupName: String, values: List<String>) {
                if (values.isEmpty()) return
                val cleanValues = ArrayList<String>(values.size)
                for (raw in values) {
                    val v = raw.trim()
                    if (v.isNotEmpty() && !cleanValues.contains(v)) {
                        cleanValues.add(v)
                    }
                }
                if (cleanValues.isNotEmpty()) {
                    out[groupName] = cleanValues
                }
            }

            val formatNames = when (rawType) {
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

            addGroup("Định dạng", formatNames)
            if (genres.isNotEmpty()) addGroup("Thể loại", genres.mapNotNull { it.name })
            if (countries.isNotEmpty()) addGroup("Quốc gia", countries.mapNotNull { it.name })
            NguonCParser.parseYear(year)?.let { y ->
                out["Năm"] = listOf(y.toString())
            }
            return out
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

        private fun mapTmdbInfo(dto: VSMOVTmdbDto?, filmType: String?): NguonCTmdbInfo? {
            if (dto == null && filmType.isNullOrBlank()) return null
            val parsedId = parseAnyInt(dto?.id)?.takeIf { it > 0 }
            val resolvedType = dto?.type?.trim()?.lowercase(Locale.ROOT)?.takeIf { it == "movie" || it == "tv" }
                ?: when (filmType?.trim()?.lowercase(Locale.ROOT)) {
                    "single" -> "movie"
                    "series", "tvshows" -> "tv"
                    else -> null
                }
            val parsedSeason = parseAnyInt(dto?.season)?.takeIf { it > 0 }
            if (parsedId == null && resolvedType == null && parsedSeason == null) return null
            return NguonCTmdbInfo(
                id = parsedId,
                type = resolvedType,
                season = parsedSeason,
            )
        }

        private fun mapImdbInfo(dto: VSMOVImdbDto?): NguonCImdbInfo? {
            val id = dto?.id?.trim()?.takeIf { it.startsWith("tt", ignoreCase = true) } ?: return null
            return NguonCImdbInfo(id = id)
        }

        private fun joinCleanPeople(people: List<String>?): String? {
            if (people.isNullOrEmpty()) return null
            val cleaned = people.map { it.trim() }.filter {
                it.isNotEmpty() &&
                    !it.equals("Đang cập nhật", ignoreCase = true) &&
                    !it.equals("N/A", ignoreCase = true) &&
                    !it.equals("null", ignoreCase = true)
            }
            return cleaned.takeIf { it.isNotEmpty() }?.joinToString(", ")
        }
    }
}
