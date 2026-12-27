package com.nguonc.sources.vsmov

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.StringUtils.encodeUri
import com.lagradost.cloudstream3.utils.httpsify
import com.nguonc.NguonCApi
import com.nguonc.NguonCDetailResponse
import com.nguonc.NguonCEpisodeItem
import com.nguonc.NguonCEpisodeServer
import com.nguonc.NguonCFilmItem
import com.nguonc.NguonCImdbInfo
import com.nguonc.NguonCListResponse
import com.nguonc.NguonCMovieDetail
import com.nguonc.NguonCPaginate
import com.nguonc.NguonCParser
import com.nguonc.NguonCTmdbInfo
import com.nguonc.adapter.FilmSourceAdapter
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
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.LinkedHashMap
import java.util.Locale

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
) : FilmSourceAdapter {

    override val sourceId: String = SOURCE_ID
    override val displayName: String = "VSMOV"

    override val catalogPaths: List<Pair<String, String>> = listOf(
        "danh-sach/phim-moi-cap-nhat" to "Phim mới cập nhật",
        "danh-sach/phim-le" to "Phim lẻ",
        "danh-sach/phim-bo" to "Phim bộ",
        "danh-sach/thinh-hanh" to "Phim thịnh hành",
        "danh-sach/subteam" to "VSMOV Subteam",
        "the-loai/hoat-hinh" to "Hoạt hình",
        "the-loai/hanh-dong" to "Phim Hành động",
        "the-loai/co-trang" to "Phim Cổ trang",
        "quoc-gia/han-quoc" to "Phim Hàn Quốc",
        "quoc-gia/trung-quoc" to "Phim Trung Quốc",
        "quoc-gia/au-my" to "Phim Âu Mỹ",
        "quoc-gia/viet-nam" to "Phim Việt Nam",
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
        val entry = getJsonEntryCached(url, LIST_CACHE_TTL_MS)
        return parseCachedList(entry)
    }

    /** `GET /api/danh-sach/phim-moi-cap-nhat?page={page}` (fixed 24 items/page per VSMOV docs). */
    suspend fun getLatestFilms(page: Int = 1): NguonCListResponse? {
        val safePage = page.coerceAtLeast(1)
        val entry = getJsonEntryCached("$apiBaseUrl/danh-sach/phim-moi-cap-nhat?page=$safePage", LIST_CACHE_TTL_MS)
        return parseCachedList(entry)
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
        val entry = getJsonEntryCached(url, SEARCH_CACHE_TTL_MS)
        return parseCachedList(entry)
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
        synchronized(cacheLock) {
            metadataCache.clear()
        }
    }

    override fun close() {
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
        val entry = getJsonEntryCached(url, LIST_CACHE_TTL_MS)
        return parseCachedList(entry)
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
        val response = app.get(
            url = url,
            headers = headers,
            cacheTime = 0,
            timeout = timeoutSec,
        )
        return NguonCApi.HttpResult(code = response.code, body = response.text)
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
        private const val MAX_CACHE_ENTRIES = 128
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
        ): String? {
            val rawPath = jsonNodeAsCleanString(node) ?: return null
            // Reject non-image HTML share viewer pages (e.g. `drive.google.com/file/d/.../view`)
            if (rawPath.contains("drive.google.com/file/", ignoreCase = true) &&
                rawPath.contains("/view", ignoreCase = true)
            ) {
                return null
            }
            if (rawPath.startsWith("http://", ignoreCase = true) ||
                rawPath.startsWith("https://", ignoreCase = true)
            ) {
                return rawPath
            }
            if (rawPath.startsWith("//")) {
                return httpsify(rawPath)
            }
            val base = cdnBaseUrl.trim().trimEnd('/').ifEmpty { DEFAULT_IMAGE_CDN_URL }
            return "$base/${rawPath.trimStart('/')}"
        }

        private fun parseAnyInt(value: Any?): Int? {
            return when (value) {
                null -> null
                is Number -> value.toInt()
                is String -> value.trim().toIntOrNull()
                else -> value.toString().trim().toIntOrNull()
            }
        }

        internal fun parseListJson(
            json: String?,
            defaultCdnUrl: String = DEFAULT_IMAGE_CDN_URL,
        ): NguonCListResponse? {
            if (json.isNullOrBlank()) return null
            return try {
                val env = NguonCParser.mapper.readValue<VSMOVListEnvelope>(json)
                if (!isEnvelopeSuccessful(env.status)) return null

                val rawItems = env.items ?: env.data?.items ?: return null
                val rawPag = env.pagination ?: env.data?.pagination
                val cdnBase = env.pathImage?.trim()?.takeIf { it.isNotEmpty() }
                    ?: env.data?.pathImage?.trim()?.takeIf { it.isNotEmpty() }
                    ?: env.data?.appDomainCdnImage?.trim()?.takeIf { it.isNotEmpty() }
                    ?: defaultCdnUrl

                val perPage = parseAnyInt(rawPag?.totalItemsPerPage)?.takeIf { it > 0 }
                val totalItems = parseAnyInt(rawPag?.totalItems)?.takeIf { it >= 0 }
                val totalPages = parseAnyInt(rawPag?.totalPages)?.takeIf { it > 0 }
                    ?: if (totalItems != null && perPage != null && totalItems > 0) {
                        (totalItems + perPage - 1) / perPage
                    } else {
                        null
                    }
                val currentPage = parseAnyInt(rawPag?.currentPage)?.takeIf { it > 0 } ?: 1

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

                NguonCListResponse(
                    status = "success",
                    message = env.message ?: env.msg,
                    paginate = paginate,
                    items = rawItems.mapNotNull { mapToFilmItem(it, cdnBase) },
                )
            } catch (e: Exception) {
                logError(e)
                null
            }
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

            val categoryNode = buildCategoryJsonNode(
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
                category = categoryNode,
                tmdb = tmdbInfo,
                imdb = imdbInfo,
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

        private fun buildCategoryJsonNode(
            rawType: String,
            genres: List<VSMOVTaxonomyItem>,
            countries: List<VSMOVTaxonomyItem>,
            year: Any?,
            explicitTotalEps: Int?,
            episodeCurrent: String?,
            maxItemsInAnyServer: Int,
            tmdbType: String?,
        ): JsonNode {
            val mapper = NguonCParser.mapper
            val root = mapper.createObjectNode()

            fun addGroup(key: String, groupName: String, values: List<String>) {
                val cleanValues = values.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                if (cleanValues.isEmpty()) return
                val entryNode = root.putObject(key)
                entryNode.putObject("group").put("name", groupName)
                val listNode = entryNode.putArray("list")
                for (v in cleanValues) {
                    listNode.addObject().put("name", v)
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

            addGroup("1", "Định dạng", formatNames)
            addGroup("2", "Thể loại", genres.mapNotNull { it.name })
            addGroup("3", "Quốc gia", countries.mapNotNull { it.name })
            NguonCParser.parseYear(year)?.let { y ->
                addGroup("4", "Năm", listOf(y.toString()))
            }
            return root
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
