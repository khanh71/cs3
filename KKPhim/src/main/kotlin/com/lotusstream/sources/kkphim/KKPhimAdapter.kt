package com.lotusstream.sources.kkphim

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
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Source Adapter for KKPhim (`https://kkphim1.com` / REST API `https://phimapi.com`).
 *
 * Verified against official documentation (`https://kkphim1.com/api-document`) and live API payloads:
 * - Supports all documented KKPhim endpoints:
 *   1. Homepage & Latest updates: `/v1/api/home`, `/v1/api/danh-sach`, `/danh-sach/phim-moi-cap-nhat-v3`
 *   2. Catalogs & Audio lists: `/v1/api/danh-sach/{type}` (`phim-le`, `phim-bo`, `tv-shows`, `hoat-hinh`,
 *      `phim-vietsub`, `phim-thuyet-minh`, `phim-long-tieng`, `phim-chieu-rap`, etc.) with filter params
 *   3. Genres: `/the-loai`, `/v1/api/the-loai/{slug}`
 *   4. Countries: `/quoc-gia`, `/v1/api/quoc-gia/{slug}` (verified `au-my` for Âu Mỹ)
 *   5. Release years: `/nam-phat-hanh`, `/v1/api/nam/{year}`
 *   6. Search: `/v1/api/tim-kiem?keyword={keyword}&page={page}&limit={limit}`
 *   7. Film detail: `/phim/{slug}` (with `/v1/api/phim/{slug}`, `/phim/id/{id}`, `/tmdb/{type}/{id}`, `/imdb/title/{id}` support)
 * - Verified Image Orientation Swap:
 *   On KKPhim (`phimimg.com`), `poster_url` is vertical 2:3 (`500x750` / `2000x3000`) and `thumb_url`
 *   is horizontal 16:9 (`780x439` / `1920x1080`). Per `SOURCE_ADAPTER_GUIDE.md`, maps KKPhim `poster_url`
 *   -> shared `thumbUrl` (vertical card poster) and KKPhim `thumb_url` -> shared `posterUrl` (backdrop).
 * - Applies official KKPhim video domain migrations (`a.kvp1202.com` -> `a.kvp1226.com`,
 *   `v7.kkphimplayer7.com` -> `v7.kkphimplayer261206.com`) documented on 06/12/2026 & 26/12/2026.
 * - Bounded LRU + TTL cache, in-flight request deduplication, 15s timeout, and max 1 retry on 5xx/IOException.
 */
class KKPhimAdapter(
    override val siteUrl: String = DEFAULT_SITE_URL,
    val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    val imageCdnUrl: String = DEFAULT_IMAGE_CDN_URL,
    private val httpFetcher: (suspend (url: String, headers: Map<String, String>, timeoutSec: Long) -> NguonCApi.HttpResult)? = null,
) : FilmSourceAdapter, FastHttpClient.MemoryTrimmable {

    private val cacheGen = AtomicInteger(1)
    override fun cacheVersion(): Int = cacheGen.get()

    override val sourceId: String = SOURCE_ID
    override val displayName: String = "KKPhim"

    override val catalogPaths: List<Pair<String, String>> = listOf(
        "v1/api/danh-sach/phim-le" to "Phim lẻ",
        "v1/api/danh-sach/phim-bo" to "Phim bộ",
        "v1/api/danh-sach/tv-shows" to "TV Shows",
        "v1/api/danh-sach/hoat-hinh" to "Hoạt hình",
        "v1/api/quoc-gia/viet-nam" to "Phim Việt Nam",
        "v1/api/quoc-gia/trung-quoc" to "Phim Trung Quốc",
        "v1/api/quoc-gia/han-quoc" to "Phim Hàn Quốc",
        "v1/api/quoc-gia/au-my" to "Phim Âu Mỹ",
        "v1/api/danh-sach/phim-chieu-rap" to "Phim chiếu rạp",
    )

    data class FilterOptions(
        val category: String? = null,
        val country: String? = null,
        val year: String? = null,
        val sortField: String? = null,
        val sortType: String? = null,
        val sortLang: String? = null,
        val limit: Int? = null,
    )

    data class KKPhimExtraDetail(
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
        val extra: KKPhimExtraDetail,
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
        val cleanPath = endpointPath.trim('/')
        if (cleanPath.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val separator = if (cleanPath.contains('?')) '&' else '?'
        val url = "$apiBaseUrl/$cleanPath${separator}page=$safePage"
        return fetchListCoalesced(url, catalogPath = cleanPath, includeOriginName = false)
    }

    /**
     * Supports `/v1/api/danh-sach/{type}` with full KKPhim query filters (`category`, `country`, `year`,
     * `sort_field`, `sort_type`, `sort_lang`, `limit`).
     */
    suspend fun getCatalogByType(
        typeSlug: String,
        page: Int = 1,
        filters: FilterOptions? = null,
    ): FilmListResponse? {
        val cleanType = typeSlug.trim('/')
        val basePath = if (cleanType.isEmpty()) "v1/api/danh-sach" else "v1/api/danh-sach/$cleanType"
        return getFilteredList(basePath, page, filters)
    }

    suspend fun getLatestFilms(page: Int = 1): FilmListResponse? {
        val safePage = page.coerceAtLeast(1)
        return fetchListCoalesced("$apiBaseUrl/danh-sach/phim-moi-cap-nhat-v3?page=$safePage", includeOriginName = false)
    }

    suspend fun getFilmsByGenre(
        genreSlug: String,
        page: Int = 1,
        filters: FilterOptions? = null,
    ): FilmListResponse? {
        val cleanSlug = genreSlug.trim('/')
        if (cleanSlug.isBlank()) return null
        return getFilteredList("v1/api/the-loai/$cleanSlug", page, filters)
    }

    suspend fun getFilmsByCountry(
        countrySlug: String,
        page: Int = 1,
        filters: FilterOptions? = null,
    ): FilmListResponse? {
        val cleanSlug = countrySlug.trim('/')
        if (cleanSlug.isBlank()) return null
        return getFilteredList("v1/api/quoc-gia/$cleanSlug", page, filters)
    }

    suspend fun getFilmsByYear(
        year: Int,
        page: Int = 1,
        filters: FilterOptions? = null,
    ): FilmListResponse? {
        if (year !in 1900..2100) return null
        return getFilteredList("v1/api/nam/$year", page, filters)
    }

    suspend fun getGenres(): List<KKPhimTaxonomyItem> {
        return fetchTaxonomyList("$apiBaseUrl/the-loai")
    }

    suspend fun getCountries(): List<KKPhimTaxonomyItem> {
        return fetchTaxonomyList("$apiBaseUrl/quoc-gia")
    }

    private suspend fun fetchTaxonomyList(url: String): List<KKPhimTaxonomyItem> {
        val entry = getParsedOrStreamEntryCached(
            url = url,
            ttlMs = TAXONOMY_CACHE_TTL_MS,
            streamParser = { stream ->
                runCatching {
                    NguonCParser.mapper.readValue<KKPhimTaxonomyEnvelope>(stream).data?.items.orEmpty()
                }.getOrDefault(emptyList())
            },
            stringParser = { body ->
                runCatching {
                    NguonCParser.mapper.readValue<KKPhimTaxonomyEnvelope>(body).data?.items.orEmpty()
                }.getOrDefault(emptyList())
            },
        ) ?: return emptyList()
        @Suppress("UNCHECKED_CAST")
        return (entry.parsed as? List<KKPhimTaxonomyItem>).orEmpty()
    }

    override suspend fun searchFilms(keyword: String, page: Int): FilmListResponse? {
        return searchFilms(keyword, page, filters = null)
    }

    override fun prefetchCatalogPage(endpointPath: String, page: Int) {
        ensureIoScope().launch { runCatching { getFilmsByCatalog(endpointPath, page) } }
    }

    override fun prefetchSearchPage(keyword: String, page: Int) {
        ensureIoScope().launch { runCatching { searchFilms(keyword, page) } }
    }

    suspend fun searchFilms(
        keyword: String,
        page: Int = 1,
        filters: FilterOptions? = null,
    ): FilmListResponse? {
        val normalized = keyword.trim().replace(WHITESPACE_REGEX, " ")
        if (normalized.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val encodedKeyword = URLEncoder.encode(normalized, "UTF-8")
        val limit = (filters?.limit ?: DEFAULT_SEARCH_LIMIT).coerceIn(1, 64)
        val querySuffix = buildFilterQuerySuffix(filters?.copy(limit = null))
        val url = "$apiBaseUrl/v1/api/tim-kiem?keyword=$encodedKeyword&page=$safePage&limit=$limit$querySuffix"
        return fetchListCoalesced(url, catalogPath = null, includeOriginName = true)
    }

    override suspend fun getFilmDetail(slugOrUrl: String): FilmDetailResponse? {
        return getFilmDetailBundle(slugOrUrl)?.detailResponse
    }

    suspend fun getFilmDetailBundle(slugOrUrl: String): ParsedDetailBundle? {
        val slug = extractSlug(slugOrUrl, siteUrl, apiBaseUrl) ?: return null
        val encodedSlug = encodePathSegment(slug)
        val primaryUrl = "$apiBaseUrl/phim/$encodedSlug"
        // Do NOT issue a second fallback request when /phim/{slug} returned HTTP 404 or failed/timed out!
        val primaryEntry = getParsedOrStreamEntryCached(
            url = primaryUrl,
            ttlMs = DETAIL_CACHE_TTL_MS,
            streamParser = { stream -> parseDetailOutcomeStream(stream, imageCdnUrl, siteUrl) },
            stringParser = { raw -> parseDetailOutcomeJson(raw, imageCdnUrl, siteUrl) },
            negativeTtlMs = NEGATIVE_DETAIL_CACHE_TTL_MS,
        ) ?: return null

        val primaryParsed = primaryEntry.parsed
        if (primaryParsed === NEGATIVE_DETAIL_SENTINEL) {
            return null
        }
        (primaryParsed as? ParsedDetailBundle)?.let { return it }

        // Only fallback to /v1/api/phim/{slug} when /phim/{slug} returned HTTP 200 with an unmatched schema
        synchronized(cacheLock) {
            metadataCache.remove(primaryUrl)
        }
        val fallbackUrl = "$apiBaseUrl/v1/api/phim/$encodedSlug"
        val fallbackEntry = getParsedOrStreamEntryCached(
            url = fallbackUrl,
            ttlMs = DETAIL_CACHE_TTL_MS,
            streamParser = { stream -> parseDetailOutcomeStream(stream, imageCdnUrl, siteUrl) },
            stringParser = { raw -> parseDetailOutcomeJson(raw, imageCdnUrl, siteUrl) },
            negativeTtlMs = NEGATIVE_DETAIL_CACHE_TTL_MS,
        ) ?: return null
        return fallbackEntry.parsed as? ParsedDetailBundle
    }

    override fun getCachedFilmDetail(slugOrUrl: String): FilmDetailResponse? {
        return getCachedFilmDetailBundle(slugOrUrl)?.detailResponse
    }

    fun getCachedFilmDetailBundle(slugOrUrl: String): ParsedDetailBundle? {
        val slug = extractSlug(slugOrUrl, siteUrl, apiBaseUrl) ?: return null
        val encodedSlug = encodePathSegment(slug)
        val primaryUrl = "$apiBaseUrl/phim/$encodedSlug"
        val fallbackUrl = "$apiBaseUrl/v1/api/phim/$encodedSlug"
        val now = System.currentTimeMillis()
        val cachedEntry = synchronized(cacheLock) {
            val hit = metadataCache[primaryUrl] ?: metadataCache[fallbackUrl]
            if (hit != null) {
                if (now < hit.expiresAtMs) {
                    hit
                } else {
                    metadataCache.remove(primaryUrl)
                    metadataCache.remove(fallbackUrl)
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
        boundHintSink = null
        synchronized(inFlightLock) {
            inFlightRequests.clear()
            inFlightListRequests.clear()
            ioScope.cancel()
        }
        clearCache()
    }

    private suspend fun getFilteredList(
        basePath: String,
        page: Int,
        filters: FilterOptions?,
    ): FilmListResponse? {
        val safePage = page.coerceAtLeast(1)
        val cleanBase = basePath.trim('/')
        val querySuffix = buildFilterQuerySuffix(filters)
        val url = "$apiBaseUrl/$cleanBase?page=$safePage$querySuffix"
        return fetchListCoalesced(url, catalogPath = cleanBase, includeOriginName = false)
    }

    private fun buildFilterQuerySuffix(filters: FilterOptions?): String {
        if (filters == null) return ""
        val sb = StringBuilder()
        fun appendParam(name: String, rawValue: String?) {
            val v = rawValue?.trim()?.takeIf { it.isNotEmpty() } ?: return
            sb.append('&').append(name).append('=').append(URLEncoder.encode(v, "UTF-8"))
        }
        appendParam("category", filters.category)
        appendParam("country", filters.country)
        appendParam("year", filters.year)
        appendParam("sort_field", filters.sortField)
        appendParam("sort_type", filters.sortType)
        appendParam("sort_lang", filters.sortLang)
        filters.limit?.takeIf { it in 1..64 }?.let { sb.append("&limit=").append(it) }
        return sb.toString()
    }

    private fun parseCachedDetailBundle(entry: CacheEntry?): ParsedDetailBundle? {
        if (entry == null) return null
        val parsed = entry.parsed
        if (parsed === NEGATIVE_DETAIL_SENTINEL || parsed === UNMATCHED_SCHEMA_SENTINEL) return null
        (parsed as? ParsedDetailBundle)?.let { return it }
        synchronized(entry) {
            val recheck = entry.parsed
            if (recheck === NEGATIVE_DETAIL_SENTINEL || recheck === UNMATCHED_SCHEMA_SENTINEL) return null
            (recheck as? ParsedDetailBundle)?.let { return it }
            val raw = entry.body ?: return null
            val outcome = parseDetailOutcomeJson(raw, imageCdnUrl, siteUrl)
            entry.body = null
            return when {
                outcome === NEGATIVE_DETAIL_SENTINEL -> {
                    entry.parsed = NEGATIVE_DETAIL_SENTINEL
                    val shortExpiry = System.currentTimeMillis() + NEGATIVE_DETAIL_CACHE_TTL_MS
                    if (shortExpiry < entry.expiresAtMs) entry.expiresAtMs = shortExpiry
                    null
                }
                outcome is ParsedDetailBundle -> {
                    entry.parsed = outcome
                    outcome
                }
                else -> {
                    entry.parsed = UNMATCHED_SCHEMA_SENTINEL
                    null
                }
            }
        }
    }

    /**
     * Fetches and stream-parses a KKPhim list/search page with in-flight request deduplication only
     * (avoiding redundant Tier-2 [metadataCache] storage on top of `PreparedCatalogPageCache`).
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
            val parsedOutcome: Any? = if (httpFetcher != null) {
                val fetched = fetchWithSingleRetry(url, REQUEST_TIMEOUT_SECONDS, MAX_ATTEMPTS)
                if (fetched != null) stringParser(fetched) else null
            } else {
                fetchStreamWithSingleRetry(url, streamParser)
            }

            if (parsedOutcome != null) {
                val effectiveTtl = when {
                    parsedOutcome === NEGATIVE_DETAIL_SENTINEL -> negativeTtlMs
                    parsedOutcome === UNMATCHED_SCHEMA_SENTINEL -> 0L
                    else -> ttlMs
                }
                val entry = CacheEntry(
                    body = null,
                    expiresAtMs = System.currentTimeMillis() + effectiveTtl.coerceAtLeast(0L),
                    parsed = parsedOutcome,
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
                    200 -> {
                        val raw = result.body
                        return raw.takeIf { isLikelyJsonBody(it) }
                    }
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
        const val SOURCE_ID = "kkphim"
        const val DEFAULT_SITE_URL = "https://kkphim1.com"
        const val DEFAULT_API_BASE_URL = "https://phimapi.com"
        const val DEFAULT_IMAGE_CDN_URL = "https://phimimg.com"

        private const val DEFAULT_SEARCH_LIMIT = 24
        private const val REQUEST_TIMEOUT_SECONDS = 15L
        private const val MAX_ATTEMPTS = 2
        private const val RETRY_DELAY_MS = 450L
        private const val MAX_CACHE_ENTRIES = 64
        private const val DETAIL_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val NEGATIVE_DETAIL_CACHE_TTL_MS = 30 * 1000L
        private const val TAXONOMY_CACHE_TTL_MS = 30 * 60 * 1000L
        private val NEGATIVE_DETAIL_SENTINEL = Any()
        private val UNMATCHED_SCHEMA_SENTINEL = Any()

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
        private val LOCATION_PREFIX_SERVER_REGEX = Regex(
            """^#?\s*([^()\[\]]+?)\s*\(\s*((?:vietsub|viet\s*sub|phụ\s*đề|phu\s*de|thuyết\s*minh|thuyet\s*minh|lồng\s*tiếng|long\s*tieng)[^()]*)\s*\)$""",
            RegexOption.IGNORE_CASE,
        )
        private val GENERIC_LOCATION_REGEX = Regex(
            """^(?:server|sv|vip|máy\s*chủ|may\s*chu|hà\s*nội|ha\s*noi|đà\s*nẵng|da\s*nang|sài\s*gòn|sai\s*gon|tp\.?\s*hcm)(?:\s*#?\s*\d+)?$""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Official KKPhim playback domain migrations announced on https://kkphim1.com/api-document:
         * - 26/12/2026: `a.kvp1202.com` -> `a.kvp1226.com`
         * - 06/12/2026: `v7.kkphimplayer7.com` -> `v7.kkphimplayer261206.com`
         */
        private val LEGACY_PLAYBACK_HOST_MIGRATIONS: Map<String, String> = mapOf(
            "a.kvp1202.com" to "a.kvp1226.com",
            "v7.kkphimplayer7.com" to "v7.kkphimplayer261206.com",
        )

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
                .removePrefix("v1/api/phim/")
                .removePrefix("api/film/")
                .removePrefix("film/")
                .removePrefix("phim/")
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

        internal fun resolveImageUrl(
            rawPath: String?,
            cdnBaseUrl: String = DEFAULT_IMAGE_CDN_URL,
        ): String? {
            val trimmed = rawPath?.trim()?.takeIf {
                it.isNotEmpty() &&
                    !it.equals("null", ignoreCase = true) &&
                    !it.equals("undefined", ignoreCase = true) &&
                    !it.equals("N/A", ignoreCase = true)
            } ?: return null

            if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                return trimmed
            }
            if (trimmed.startsWith("//")) {
                return httpsify(trimmed)
            }
            val base = cdnBaseUrl.trim().trimEnd('/').ifEmpty { DEFAULT_IMAGE_CDN_URL }
            return "$base/${trimmed.trimStart('/')}"
        }

        /**
         * Applies official KKPhim domain migrations on direct `link_m3u8` URLs and inner `url=`
         * parameters of `player.phimapi.com` embed URLs while preserving protocols, paths, and tokens.
         */
        internal fun normalizePlaybackUrl(rawUrl: String?): String? {
            val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val httpsified = httpsify(trimmed)
            if (!httpsified.startsWith("http://", ignoreCase = true) &&
                !httpsified.startsWith("https://", ignoreCase = true)
            ) {
                return null
            }

            var migrated = httpsified
            for ((oldHost, newHost) in LEGACY_PLAYBACK_HOST_MIGRATIONS) {
                if (migrated.contains(oldHost, ignoreCase = true)) {
                    migrated = migrated.replace(oldHost, newHost, ignoreCase = true)
                }
            }
            return migrated
        }

        private class StreamRawKKItem(
            val slug: String,
            val name: String,
            val resolvedOriginName: String?,
            val rawVerticalUrl: String?,
            val inferredTotalEps: Any?,
            val currentEpisode: String?,
            val quality: String?,
            val language: String?,
            val resolvedTmdbType: String?,
            val tmdbId: Int,
            val tmdbSeason: Int,
            val rawImdbId: String?,
            val score: com.lagradost.cloudstream3.Score?,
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
         * Single-pass UTF-8 streaming parser for KKPhim v1 & classic list responses.
         * Reads strictly the minimal card fields (`slug`, `name`, 1 vertical `poster_url`, `quality`,
         * episode/audio status, and compact TMDB ID/type hint), skipping `year`, `alternative_names`,
         * horizontal `thumb_url` (when vertical `poster_url` exists), `last_episodes` (when `lang` is non-empty),
         * and `origin_name` (on non-search catalog pages when `name` exists).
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
            var dataCdnImage: String? = null
            var topItems: List<StreamRawKKItem>? = null
            var dataItems: List<StreamRawKKItem>? = null
            var topPag: FilmPaginate? = null
            var dataPag: FilmPaginate? = null

            val collectHints = hintSink != null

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
                    "items" -> topItems = parseStreamKKItemsArray(p, tok, includeOriginName, collectHints)
                    "pagination" -> topPag = parseStreamKKPagination(p, tok)
                    "data" -> {
                        if (tok == JsonToken.START_OBJECT) {
                            while (p.nextToken() != JsonToken.END_OBJECT) {
                                val df = p.currentName ?: continue
                                val dt = p.nextToken() ?: break
                                when (df) {
                                    "APP_DOMAIN_CDN_IMAGE" -> dataCdnImage = NguonCParser.readTrimmedScalar(p, dt)
                                    "items" -> dataItems = parseStreamKKItemsArray(p, dt, includeOriginName, collectHints)
                                    "params" -> {
                                        if (dt == JsonToken.START_OBJECT) {
                                            while (p.nextToken() != JsonToken.END_OBJECT) {
                                                val pf = p.currentName ?: continue
                                                val pt = p.nextToken() ?: break
                                                if (pf == "pagination") {
                                                    dataPag = parseStreamKKPagination(p, pt)
                                                } else if (pt == JsonToken.START_OBJECT || pt == JsonToken.START_ARRAY) {
                                                    p.skipChildren()
                                                }
                                            }
                                        } else if (dt == JsonToken.START_ARRAY) {
                                            p.skipChildren()
                                        }
                                    }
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
            val rawItems = dataItems ?: topItems ?: return null
            val paginate = dataPag ?: topPag
            val cdnBase = dataCdnImage ?: topPathImage ?: defaultCdnUrl

            val catalogIsMovie = catalogPath?.contains("phim-le", ignoreCase = true) == true
            val catalogIsSeries = catalogPath?.contains("phim-bo", ignoreCase = true) == true ||
                catalogPath?.contains("tv-shows", ignoreCase = true) == true
            val hintCollector = if (hintSink != null) NguonCParser.CompactHintCollector(rawItems.size) else null

            val mappedItems = ArrayList<FilmItem>(rawItems.size)
            for (r in rawItems) {
                val singleVerticalPoster = resolveImageUrl(r.rawVerticalUrl, cdnBase)
                val item = FilmItem(
                    slug = r.slug,
                    name = r.name,
                    originalName = r.resolvedOriginName,
                    thumbUrl = singleVerticalPoster,
                    posterUrl = null,
                    year = null,
                    quality = r.quality,
                    totalEpisodes = r.inferredTotalEps,
                    currentEpisode = r.currentEpisode,
                    language = r.language,
                    tmdbType = r.resolvedTmdbType,
                    score = r.score,
                )
                mappedItems.add(item)

                if (hintCollector != null && (r.tmdbId > 0 || !r.rawImdbId.isNullOrEmpty())) {
                    val foldedCur = NguonCParser.foldVietnameseAscii(r.currentEpisode)
                    val likelySeries = NguonCParser.isSeriesFromListItemWithFoldedCur(
                        item = item,
                        foldedCur = foldedCur,
                        catalogIsMovie = catalogIsMovie,
                        catalogIsSeries = catalogIsSeries,
                        tmdbTypeHint = r.resolvedTmdbType,
                    )
                    val packed = NguonCApi.packTmdbHint(
                        tmdbId = r.tmdbId,
                        likelyIsSeries = likelySeries,
                        tmdbType = r.resolvedTmdbType,
                        tmdbSeason = r.tmdbSeason,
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

        private fun parseStreamKKPagination(p: JsonParser, tok: JsonToken): FilmPaginate? {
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
            val perPage = totalItemsPerPage?.takeIf { it > 0 }
            val validTotalItems = totalItems?.takeIf { it >= 0 }
            val resolvedTotalPages = totalPages?.takeIf { it > 0 }
                ?: if (validTotalItems != null && perPage != null && validTotalItems > 0) {
                    (validTotalItems + perPage - 1) / perPage
                } else {
                    null
                }
            return FilmPaginate(
                currentPage = currentPage?.takeIf { it > 0 } ?: 1,
                totalPage = resolvedTotalPages,
                totalItems = validTotalItems,
                itemsPerPage = perPage,
            )
        }

        private fun parseStreamKKItemsArray(
            p: JsonParser,
            tok: JsonToken,
            includeOriginName: Boolean,
            collectHints: Boolean,
        ): List<StreamRawKKItem>? {
            if (tok == JsonToken.VALUE_NULL) return null
            if (tok != JsonToken.START_ARRAY) {
                if (tok == JsonToken.START_OBJECT) p.skipChildren()
                return null
            }
            val out = ArrayList<StreamRawKKItem>(24)
            while (true) {
                val t = p.nextToken() ?: break
                if (t == JsonToken.END_ARRAY) break
                if (t == JsonToken.START_OBJECT) {
                    parseSingleStreamKKItem(p, includeOriginName, collectHints)?.let { out.add(it) }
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

        private fun parseSingleStreamKKItem(
            p: JsonParser,
            includeOriginName: Boolean,
            collectHints: Boolean,
        ): StreamRawKKItem? {
            var name: String? = null
            var slug: String? = null
            var originName: String? = null
            var type: String? = null
            var status: String? = null
            var posterUrl: String? = null
            var fallbackThumbUrl: String? = null
            var episodeCurrent: String? = null
            var episodeTotal: Any? = null
            var quality: String? = null
            var lang: String? = null
            var tmdbId = 0
            var tmdbType: String? = null
            var tmdbSeason = 0
            var tmdbVoteAvg = -1.0
            var tmdbVoteCount = -1
            var rawImdbId: String? = null
            var imdbVoteAvg = -1.0
            var imdbVoteCount = -1
            var firstLastServer: String? = null
            var joinedLastServers: StringBuilder? = null

            while (p.nextToken() != JsonToken.END_OBJECT) {
                val f = p.currentName ?: continue
                val t = p.nextToken() ?: break
                when (f) {
                    "name" -> name = NguonCParser.readTrimmedScalar(p, t)
                    "slug" -> slug = NguonCParser.readTrimmedScalar(p, t)
                    "origin_name" -> {
                        if (includeOriginName || name == null) {
                            originName = NguonCParser.readTrimmedScalar(p, t)
                        } else {
                            skipIfContainer(p, t)
                        }
                    }
                    "type" -> type = NguonCParser.readTrimmedScalar(p, t)
                    "status" -> status = NguonCParser.readTrimmedScalar(p, t)
                    "poster_url" -> {
                        posterUrl = NguonCParser.readTrimmedScalar(p, t)
                        if (posterUrl != null) fallbackThumbUrl = null
                    }
                    "thumb_url" -> {
                        // On KKPhim poster_url is vertical 2:3; only read horizontal thumb_url if poster_url is absent
                        if (posterUrl == null) {
                            fallbackThumbUrl = NguonCParser.readTrimmedScalar(p, t)
                        } else {
                            skipIfContainer(p, t)
                        }
                    }
                    "episode_current" -> episodeCurrent = NguonCParser.readTrimmedScalar(p, t)
                    "episode_total" -> episodeTotal = FastHttpClient.readTotalEpisodesScalar(p, t)
                    "quality" -> quality = NguonCParser.readTrimmedScalar(p, t)
                    "lang" -> {
                        lang = NguonCParser.readTrimmedScalar(p, t)
                        if (lang != null) {
                            firstLastServer = null
                            joinedLastServers = null
                        }
                    }
                    "tmdb" -> {
                        if (t == JsonToken.START_OBJECT) {
                            while (p.nextToken() != JsonToken.END_OBJECT) {
                                val tf = p.currentName ?: continue
                                val tt = p.nextToken() ?: break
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
                            while (p.nextToken() != JsonToken.END_OBJECT) {
                                val imf = p.currentName ?: continue
                                val imt = p.nextToken() ?: break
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
                    "last_episodes" -> {
                        // Only parse last_episodes when lang is empty
                        if (lang == null && t == JsonToken.START_ARRAY) {
                            while (true) {
                                val lt = p.nextToken() ?: break
                                if (lt == JsonToken.END_ARRAY) break
                                if (lt == JsonToken.START_OBJECT) {
                                    while (p.nextToken() != JsonToken.END_OBJECT) {
                                        val lf = p.currentName ?: continue
                                        val lvt = p.nextToken() ?: break
                                        if (lf == "server_name") {
                                            val sv = NguonCParser.readTrimmedScalar(p, lvt)
                                            if (sv != null) {
                                                if (firstLastServer == null && joinedLastServers == null) {
                                                    firstLastServer = sv
                                                } else if (sv != firstLastServer) {
                                                    val sb = joinedLastServers
                                                        ?: StringBuilder(firstLastServer!!.length + sv.length + 8)
                                                            .append(firstLastServer)
                                                            .also {
                                                                joinedLastServers = it
                                                                firstLastServer = null
                                                            }
                                                    if (!sb.contains(sv)) {
                                                        sb.append(" + ").append(sv)
                                                    }
                                                }
                                            }
                                        } else {
                                            skipIfContainer(p, lvt)
                                        }
                                    }
                                } else if (lt == JsonToken.START_ARRAY) {
                                    p.skipChildren()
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

            val resolvedTmdbType = resolveTmdbType(tmdbType, type)
            val normalizedType = type?.lowercase(Locale.ROOT).orEmpty()
            val explicitTotalEps = NguonCParser.parsePositiveInt(episodeTotal)
            val inferredTotalEps: Any? = when {
                explicitTotalEps != null -> explicitTotalEps
                normalizedType == "single" -> 1
                normalizedType == "hoathinh" &&
                    episodeCurrent?.equals("Full", ignoreCase = true) == true &&
                    resolvedTmdbType != "tv" -> 1
                else -> episodeTotal
            }

            val languageLabel = lang ?: firstLastServer ?: joinedLastServers?.toString()
            val keptOriginName = if (includeOriginName) originName else null

            return StreamRawKKItem(
                slug = cleanSlug,
                name = cleanName,
                resolvedOriginName = keptOriginName,
                rawVerticalUrl = posterUrl ?: fallbackThumbUrl,
                inferredTotalEps = inferredTotalEps,
                currentEpisode = resolveCurrentEpisodeStatus(episodeCurrent, status),
                quality = quality,
                language = languageLabel,
                resolvedTmdbType = resolvedTmdbType,
                tmdbId = tmdbId,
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
                val env = NguonCParser.mapper.readValue<KKPhimDetailEnvelope>(inputStream)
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
                val env = NguonCParser.mapper.readValue<KKPhimDetailEnvelope>(json)
                mapDetailEnvelopeOutcome(env, defaultCdnUrl, siteBaseUrl)
            } catch (e: Exception) {
                logError(e)
                null
            }
        }

        private fun mapDetailEnvelopeOutcome(
            env: KKPhimDetailEnvelope,
            defaultCdnUrl: String,
            siteBaseUrl: String,
        ): Any {
            if (env.status != null && !isEnvelopeSuccessful(env.status)) {
                return NEGATIVE_DETAIL_SENTINEL
            }

            val rawMovie = env.movie ?: env.data?.item ?: return UNMATCHED_SCHEMA_SENTINEL
            if (rawMovie.slug.isNullOrBlank() && rawMovie.name.isNullOrBlank()) {
                return UNMATCHED_SCHEMA_SENTINEL
            }

            val cdnBase = env.data?.appDomainCdnImage?.trim()?.takeIf { it.isNotEmpty() }
                ?: defaultCdnUrl
            val rawServers = env.episodes?.takeIf { it.isNotEmpty() }
                ?: rawMovie.episodes.orEmpty()

            val mappedDetail = mapToMovieDetail(rawMovie, rawServers, cdnBase) ?: return UNMATCHED_SCHEMA_SENTINEL
            val extra = extractExtraDetail(rawMovie, siteBaseUrl)
            return ParsedDetailBundle(
                detailResponse = FilmDetailResponse(
                    status = "success",
                    message = env.message ?: env.msg,
                    movie = mappedDetail,
                ),
                extra = extra,
            )
        }

        internal fun extractExtraDetail(
            dto: KKPhimMovieDto,
            siteBaseUrl: String = DEFAULT_SITE_URL,
        ): KKPhimExtraDetail {
            val tmdbId = dto.tmdb?.id?.trim()?.toIntOrNull()?.takeIf { it > 0 }
            val tmdbType = resolveTmdbType(dto.tmdb?.type, dto.type)
            val tmdbSeason = dto.tmdb?.season?.takeIf { it > 0 }
            val imdbId = dto.imdb?.id?.trim()?.takeIf { it.startsWith("tt", ignoreCase = true) }

            val tmdbVoteAvg = dto.tmdb?.voteAverage?.takeIf {
                it in 0.1..10.0 && (dto.tmdb.voteCount ?: 1) > 0
            }
            val imdbVoteAvg = dto.imdb?.voteAverage?.takeIf {
                it in 0.1..10.0 && (dto.imdb.voteCount ?: 1) > 0
            }
            val resolvedVoteAvg = tmdbVoteAvg ?: imdbVoteAvg
            val resolvedVoteCount = if (tmdbVoteAvg != null) dto.tmdb.voteCount else dto.imdb?.voteCount

            val trailerUrl = NguonCParser.normalizeHttpUrl(dto.trailerUrl, siteBaseUrl)
            val actors = cleanPeopleList(dto.actor)
            val directors = cleanPeopleList(dto.director)

            return KKPhimExtraDetail(
                tmdbId = tmdbId,
                tmdbType = tmdbType,
                tmdbSeason = tmdbSeason,
                imdbId = imdbId,
                voteAverage = resolvedVoteAvg,
                voteCount = resolvedVoteCount,
                trailerUrl = trailerUrl,
                actors = actors,
                directors = directors,
            )
        }

        internal fun mapToMovieDetail(
            dto: KKPhimMovieDto,
            servers: List<KKPhimServerDto>,
            cdnBaseUrl: String,
        ): FilmDetail? {
            val slug = dto.slug?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val name = dto.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: dto.originName?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null

            val verticalPoster = resolveImageUrl(dto.posterUrl, cdnBaseUrl)
            val horizontalBackdrop = resolveImageUrl(dto.thumbUrl, cdnBaseUrl)
            val mappedServers = mapServers(servers)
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

            val resolvedOriginName = dto.originName?.trim()?.takeIf { it.isNotEmpty() }
                ?: dto.alternativeNames.orEmpty()
                    .map { it.trim() }
                    .firstOrNull { it.isNotEmpty() && !it.equals(name, ignoreCase = true) }

            return FilmDetail(
                slug = slug,
                name = name,
                originalName = resolvedOriginName,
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

        internal fun normalizeKKPhimServerName(
            rawServerName: String?,
            isAi: Boolean? = null,
        ): String {
            var cleaned = rawServerName?.trim()?.replace(WHITESPACE_REGEX, " ").orEmpty()
            if (cleaned.isEmpty()) return "Vietsub"

            // Convert legacy KKPhim `#Hà Nội (Vietsub)` / `VIP (Thuyết Minh)` into audio-first form
            // so NguonCParser.normalizeServerDisplayName maps `Vietsub` -> `Phụ Đề` consistently.
            LOCATION_PREFIX_SERVER_REGEX.matchEntire(cleaned)?.let { m ->
                val prefix = m.groupValues[1].trim()
                val audio = m.groupValues[2].trim()
                cleaned = if (prefix.isEmpty() || GENERIC_LOCATION_REGEX.matches(prefix)) {
                    audio
                } else {
                    "$audio ($prefix)"
                }
            }

            if (isAi == true && !cleaned.contains("AI", ignoreCase = true)) {
                cleaned = "$cleaned (AI)"
            }
            return cleaned
        }

        private fun mapServers(servers: List<KKPhimServerDto>): List<FilmEpisodeServer> {
            if (servers.isEmpty()) return emptyList()
            val mapped = ArrayList<FilmEpisodeServer>(servers.size)
            for (srv in servers) {
                val episodes = srv.serverData.orEmpty()
                if (episodes.isEmpty()) continue
                val items = ArrayList<FilmEpisodeItem>(episodes.size)
                for (ep in episodes) {
                    val m3u8 = normalizePlaybackUrl(ep.linkM3u8)
                    val embed = normalizePlaybackUrl(ep.linkEmbed)
                    if (m3u8 == null && embed == null) continue
                    items.add(
                        FilmEpisodeItem(
                            episodeName = ep.name?.trim(),
                            episodeSlug = ep.slug?.trim(),
                            embed = embed,
                            m3u8 = m3u8,
                        )
                    )
                }
                if (items.isNotEmpty()) {
                    mapped.add(
                        FilmEpisodeServer(
                            serverName = normalizeKKPhimServerName(srv.serverName, srv.isAi),
                            items = items,
                        )
                    )
                }
            }
            return mapped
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
