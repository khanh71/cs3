package com.lotusstream.sources.kkphim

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
        val cleanPath = endpointPath.trim('/')
        if (cleanPath.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val separator = if (cleanPath.contains('?')) '&' else '?'
        val url = "$apiBaseUrl/$cleanPath${separator}page=$safePage"
        val ttl = if (safePage == 1) HOME_LIST_CACHE_TTL_MS else LIST_CACHE_TTL_MS
        return getListResponseCached(url, ttl)
    }

    /**
     * Supports `/v1/api/danh-sach/{type}` with full KKPhim query filters (`category`, `country`, `year`,
     * `sort_field`, `sort_type`, `sort_lang`, `limit`).
     */
    suspend fun getCatalogByType(
        typeSlug: String,
        page: Int = 1,
        filters: FilterOptions? = null,
    ): NguonCListResponse? {
        val cleanType = typeSlug.trim('/')
        val basePath = if (cleanType.isEmpty()) "v1/api/danh-sach" else "v1/api/danh-sach/$cleanType"
        return getFilteredList(basePath, page, filters)
    }

    suspend fun getLatestFilms(page: Int = 1): NguonCListResponse? {
        val safePage = page.coerceAtLeast(1)
        return getListResponseCached("$apiBaseUrl/danh-sach/phim-moi-cap-nhat-v3?page=$safePage", LIST_CACHE_TTL_MS)
    }

    suspend fun getFilmsByGenre(
        genreSlug: String,
        page: Int = 1,
        filters: FilterOptions? = null,
    ): NguonCListResponse? {
        val cleanSlug = genreSlug.trim('/')
        if (cleanSlug.isBlank()) return null
        return getFilteredList("v1/api/the-loai/$cleanSlug", page, filters)
    }

    suspend fun getFilmsByCountry(
        countrySlug: String,
        page: Int = 1,
        filters: FilterOptions? = null,
    ): NguonCListResponse? {
        val cleanSlug = countrySlug.trim('/')
        if (cleanSlug.isBlank()) return null
        return getFilteredList("v1/api/quoc-gia/$cleanSlug", page, filters)
    }

    suspend fun getFilmsByYear(
        year: Int,
        page: Int = 1,
        filters: FilterOptions? = null,
    ): NguonCListResponse? {
        if (year !in 1900..2100) return null
        return getFilteredList("v1/api/nam/$year", page, filters)
    }

    suspend fun getGenres(): List<KKPhimTaxonomyItem> {
        val entry = getJsonEntryCached("$apiBaseUrl/the-loai", TAXONOMY_CACHE_TTL_MS) ?: return emptyList()
        val body = entry.body ?: return emptyList()
        return runCatching {
            NguonCParser.mapper.readValue<KKPhimTaxonomyEnvelope>(body).data?.items.orEmpty()
        }.getOrDefault(emptyList())
    }

    suspend fun getCountries(): List<KKPhimTaxonomyItem> {
        val entry = getJsonEntryCached("$apiBaseUrl/quoc-gia", TAXONOMY_CACHE_TTL_MS) ?: return emptyList()
        val body = entry.body ?: return emptyList()
        return runCatching {
            NguonCParser.mapper.readValue<KKPhimTaxonomyEnvelope>(body).data?.items.orEmpty()
        }.getOrDefault(emptyList())
    }

    override suspend fun searchFilms(keyword: String, page: Int): NguonCListResponse? {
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
    ): NguonCListResponse? {
        val normalized = keyword.trim().replace(WHITESPACE_REGEX, " ")
        if (normalized.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val encodedKeyword = URLEncoder.encode(normalized, "UTF-8")
        val limit = (filters?.limit ?: DEFAULT_SEARCH_LIMIT).coerceIn(1, 64)
        val querySuffix = buildFilterQuerySuffix(filters?.copy(limit = null))
        val url = "$apiBaseUrl/v1/api/tim-kiem?keyword=$encodedKeyword&page=$safePage&limit=$limit$querySuffix"
        return getListResponseCached(url, SEARCH_CACHE_TTL_MS)
    }

    override suspend fun getFilmDetail(slugOrUrl: String): NguonCDetailResponse? {
        val slug = extractSlug(slugOrUrl, siteUrl, apiBaseUrl) ?: return null
        val encodedSlug = encodePathSegment(slug)
        val primaryUrl = "$apiBaseUrl/phim/$encodedSlug"
        val primaryEntry = getJsonEntryCached(primaryUrl, DETAIL_CACHE_TTL_MS)
        parseCachedDetail(primaryEntry)?.let { return it }

        // Fallback to v1 detail endpoint if primary endpoint returned empty/unmatched envelope
        val fallbackUrl = "$apiBaseUrl/v1/api/phim/$encodedSlug"
        val fallbackEntry = getJsonEntryCached(fallbackUrl, DETAIL_CACHE_TTL_MS)
        return parseCachedDetail(fallbackEntry)
    }

    override fun getCachedFilmDetail(slugOrUrl: String): NguonCDetailResponse? {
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
        return parseCachedDetail(cachedEntry)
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

    private suspend fun getFilteredList(
        basePath: String,
        page: Int,
        filters: FilterOptions?,
    ): NguonCListResponse? {
        val safePage = page.coerceAtLeast(1)
        val querySuffix = buildFilterQuerySuffix(filters)
        val url = "$apiBaseUrl/${basePath.trim('/')}?page=$safePage$querySuffix"
        return getListResponseCached(url, LIST_CACHE_TTL_MS)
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

    private fun parseCachedList(entry: CacheEntry?): NguonCListResponse? {
        if (entry == null) return null
        (entry.parsed as? NguonCListResponse)?.let { return it }
        synchronized(entry) {
            (entry.parsed as? NguonCListResponse)?.let { return it }
            val raw = entry.body ?: return null
            return parseListJson(raw, imageCdnUrl)?.also {
                entry.parsed = it
                entry.body = null // Release raw JSON string once parsed to cut heap usage
            }
        }
    }

    private fun parseCachedDetail(entry: CacheEntry?): NguonCDetailResponse? {
        if (entry == null) return null
        (entry.parsed as? NguonCDetailResponse)?.let { return it }
        synchronized(entry) {
            (entry.parsed as? NguonCDetailResponse)?.let { return it }
            val raw = entry.body ?: return null
            return parseDetailJson(raw, imageCdnUrl)?.also {
                entry.parsed = it
                entry.body = null // Release raw JSON string once parsed to cut heap usage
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
            val id: String?,
            val slug: String,
            val name: String,
            val resolvedOriginName: String?,
            val rawPosterUrl: String?,
            val rawThumbUrl: String?,
            val inferredTotalEps: Any?,
            val currentEpisode: String?,
            val quality: String?,
            val language: String?,
            val year: Any?,
            val tmdb: NguonCTmdbInfo?,
            val imdb: NguonCImdbInfo?,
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
         * Single-pass UTF-8 streaming parser for KKPhim v1 & classic list responses.
         * Skips bulky unused fields (`content`, `actor`, `director`, `category`, `country`,
         * `seoOnPage`, `breadCrumb`, `created`, `modified`) at the byte-stream level.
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
            var dataCdnImage: String? = null
            var topItems: List<StreamRawKKItem>? = null
            var dataItems: List<StreamRawKKItem>? = null
            var topPag: KKPhimPaginationDto? = null
            var dataPag: KKPhimPaginationDto? = null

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
                    "items" -> topItems = parseStreamKKItemsArray(p, tok)
                    "pagination" -> topPag = parseStreamKKPagination(p, tok)
                    "data" -> {
                        if (tok == JsonToken.START_OBJECT) {
                            while (p.nextToken() != JsonToken.END_OBJECT) {
                                val df = p.currentName ?: continue
                                val dt = p.nextToken() ?: break
                                when (df) {
                                    "APP_DOMAIN_CDN_IMAGE" -> dataCdnImage = NguonCParser.readTrimmedScalar(p, dt)
                                    "items" -> dataItems = parseStreamKKItemsArray(p, dt)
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
            val rawPag = dataPag ?: topPag
            val cdnBase = dataCdnImage ?: topPathImage ?: defaultCdnUrl

            val perPage = rawPag?.totalItemsPerPage?.takeIf { it > 0 }
            val totalItems = rawPag?.totalItems?.takeIf { it >= 0 }
            val totalPages = rawPag?.totalPages?.takeIf { it > 0 }
                ?: if (totalItems != null && perPage != null && totalItems > 0) {
                    (totalItems + perPage - 1) / perPage
                } else {
                    null
                }

            val paginate = if (rawPag != null) {
                NguonCPaginate(
                    currentPage = rawPag.currentPage?.takeIf { it > 0 } ?: 1,
                    totalPage = totalPages,
                    totalItems = totalItems,
                    itemsPerPage = perPage,
                )
            } else {
                null
            }

            val mappedItems = ArrayList<NguonCFilmItem>(rawItems.size)
            for (r in rawItems) {
                val verticalPoster = resolveImageUrl(r.rawPosterUrl, cdnBase)
                val horizontalBackdrop = resolveImageUrl(r.rawThumbUrl, cdnBase)
                mappedItems.add(
                    NguonCFilmItem(
                        id = r.id,
                        name = r.name,
                        slug = r.slug,
                        originalName = r.resolvedOriginName,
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

        private fun parseStreamKKPagination(p: JsonParser, tok: JsonToken): KKPhimPaginationDto? {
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
            return KKPhimPaginationDto(
                totalItems = totalItems,
                totalItemsPerPage = totalItemsPerPage,
                currentPage = currentPage,
                totalPages = totalPages,
            )
        }

        private fun parseStreamKKItemsArray(p: JsonParser, tok: JsonToken): List<StreamRawKKItem>? {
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
                    parseSingleStreamKKItem(p)?.let { out.add(it) }
                } else if (t == JsonToken.START_ARRAY) {
                    p.skipChildren()
                }
            }
            return out
        }

        private fun parseSingleStreamKKItem(p: JsonParser): StreamRawKKItem? {
            var id: String? = null
            var name: String? = null
            var slug: String? = null
            var originName: String? = null
            var altNames: ArrayList<String>? = null
            var type: String? = null
            var status: String? = null
            var thumbUrl: String? = null
            var posterUrl: String? = null
            var episodeCurrent: String? = null
            var episodeTotal: Any? = null
            var quality: String? = null
            var lang: String? = null
            var year: Any? = null
            var tmdbId: String? = null
            var tmdbType: String? = null
            var tmdbSeason: Int? = null
            var hasTmdbObj = false
            var imdbId: String? = null
            var lastEpServers: ArrayList<String>? = null

            while (p.nextToken() != JsonToken.END_OBJECT) {
                val f = p.currentName ?: continue
                val t = p.nextToken() ?: break
                when (f) {
                    "_id" -> id = NguonCParser.readTrimmedScalar(p, t)
                    "name" -> name = NguonCParser.readTrimmedScalar(p, t)
                    "slug" -> slug = NguonCParser.readTrimmedScalar(p, t)
                    "origin_name" -> originName = NguonCParser.readTrimmedScalar(p, t)
                    "alternative_names" -> {
                        if (t == JsonToken.START_ARRAY) {
                            while (true) {
                                val at = p.nextToken() ?: break
                                if (at == JsonToken.END_ARRAY) break
                                val s = NguonCParser.readTrimmedScalar(p, at)
                                if (s != null) {
                                    (altNames ?: ArrayList<String>(2).also { altNames = it }).add(s)
                                }
                            }
                        } else if (t == JsonToken.START_OBJECT) {
                            p.skipChildren()
                        }
                    }
                    "type" -> type = NguonCParser.readTrimmedScalar(p, t)
                    "status" -> status = NguonCParser.readTrimmedScalar(p, t)
                    "thumb_url" -> thumbUrl = NguonCParser.readTrimmedScalar(p, t)
                    "poster_url" -> posterUrl = NguonCParser.readTrimmedScalar(p, t)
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
                                    "id" -> tmdbId = NguonCParser.readTrimmedScalar(p, tt)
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
                    "last_episodes" -> {
                        if (t == JsonToken.START_ARRAY) {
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
                                                val list = lastEpServers ?: ArrayList<String>(3).also { lastEpServers = it }
                                                if (!list.contains(sv)) list.add(sv)
                                            }
                                        } else if (lvt == JsonToken.START_OBJECT || lvt == JsonToken.START_ARRAY) {
                                            p.skipChildren()
                                        }
                                    }
                                } else if (lt == JsonToken.START_ARRAY) {
                                    p.skipChildren()
                                }
                            }
                        } else if (t == JsonToken.START_OBJECT) {
                            p.skipChildren()
                        }
                    }
                    else -> if (t == JsonToken.START_OBJECT || t == JsonToken.START_ARRAY) p.skipChildren()
                }
            }

            val cleanSlug = slug ?: return null
            val cleanName = name ?: originName ?: return null

            val tmdbDto = if (hasTmdbObj) KKPhimTmdbDto(id = tmdbId, type = tmdbType, season = tmdbSeason) else null
            val tmdbInfo = mapTmdbInfo(tmdbDto, type)
            val imdbInfo = if (imdbId != null && imdbId.startsWith("tt", ignoreCase = true)) NguonCImdbInfo(id = imdbId) else null

            val normalizedType = type?.lowercase(Locale.ROOT).orEmpty()
            val explicitTotalEps = NguonCParser.parsePositiveInt(episodeTotal)
            val inferredTotalEps: Any? = when {
                explicitTotalEps != null -> explicitTotalEps
                normalizedType == "single" -> 1
                normalizedType == "hoathinh" &&
                    episodeCurrent?.equals("Full", ignoreCase = true) == true &&
                    tmdbInfo?.type != "tv" -> 1
                else -> episodeTotal
            }

            val languageLabel = lang ?: lastEpServers?.takeIf { it.isNotEmpty() }?.joinToString(" + ")
            val resolvedOriginName = originName
                ?: altNames?.firstOrNull { !it.equals(cleanName, ignoreCase = true) }

            return StreamRawKKItem(
                id = id,
                slug = cleanSlug,
                name = cleanName,
                resolvedOriginName = resolvedOriginName,
                rawPosterUrl = posterUrl,
                rawThumbUrl = thumbUrl,
                inferredTotalEps = inferredTotalEps,
                currentEpisode = resolveCurrentEpisodeStatus(episodeCurrent, status),
                quality = quality,
                language = languageLabel,
                year = year,
                tmdb = tmdbInfo,
                imdb = imdbInfo,
            )
        }

        internal fun parseDetailJson(
            json: String?,
            defaultCdnUrl: String = DEFAULT_IMAGE_CDN_URL,
        ): NguonCDetailResponse? {
            if (json.isNullOrBlank()) return null
            return try {
                val env = NguonCParser.mapper.readValue<KKPhimDetailEnvelope>(json)
                if (!isEnvelopeSuccessful(env.status)) return null

                val rawMovie = env.movie ?: env.data?.item ?: return null
                if (rawMovie.slug.isNullOrBlank() && rawMovie.name.isNullOrBlank()) return null

                val cdnBase = env.data?.appDomainCdnImage?.trim()?.takeIf { it.isNotEmpty() }
                    ?: defaultCdnUrl
                val rawServers = env.episodes?.takeIf { it.isNotEmpty() }
                    ?: rawMovie.episodes.orEmpty()

                val mappedDetail = mapToMovieDetail(rawMovie, rawServers, cdnBase) ?: return null
                NguonCDetailResponse(
                    status = "success",
                    message = env.message ?: env.msg,
                    movie = mappedDetail,
                )
            } catch (e: Exception) {
                logError(e)
                null
            }
        }

        internal fun mapToFilmItem(
            dto: KKPhimMovieDto,
            cdnBaseUrl: String,
        ): NguonCFilmItem? {
            val slug = dto.slug?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val name = dto.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: dto.originName?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null

            // Verified on live phimimg.com:
            // - KKPhim `poster_url` is 2:3 vertical poster -> maps to shared `thumbUrl`
            // - KKPhim `thumb_url` is 16:9 horizontal backdrop -> maps to shared `posterUrl`
            val verticalPoster = resolveImageUrl(dto.posterUrl, cdnBaseUrl)
            val horizontalBackdrop = resolveImageUrl(dto.thumbUrl, cdnBaseUrl)

            val tmdbInfo = mapTmdbInfo(dto.tmdb, dto.type)
            val imdbInfo = mapImdbInfo(dto.imdb)
            val normalizedType = dto.type?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val explicitTotalEps = NguonCParser.parsePositiveInt(dto.episodeTotal)
            val inferredTotalEps: Any? = when {
                explicitTotalEps != null -> explicitTotalEps
                normalizedType == "single" -> 1
                normalizedType == "hoathinh" &&
                    dto.episodeCurrent?.trim()?.equals("Full", ignoreCase = true) == true &&
                    tmdbInfo?.type != "tv" -> 1
                else -> dto.episodeTotal
            }

            val languageLabel = dto.lang?.trim()?.takeIf { it.isNotEmpty() }
                ?: dto.lastEpisodes.orEmpty()
                    .mapNotNull { it.serverName?.trim()?.takeIf { s -> s.isNotEmpty() } }
                    .distinct()
                    .joinToString(" + ")
                    .takeIf { it.isNotEmpty() }

            val resolvedOriginName = dto.originName?.trim()?.takeIf { it.isNotEmpty() }
                ?: dto.alternativeNames.orEmpty()
                    .map { it.trim() }
                    .firstOrNull { it.isNotEmpty() && !it.equals(name, ignoreCase = true) }

            return NguonCFilmItem(
                id = dto.id,
                name = name,
                slug = slug,
                originalName = resolvedOriginName,
                thumbUrl = verticalPoster ?: horizontalBackdrop,
                posterUrl = horizontalBackdrop ?: verticalPoster,
                created = dto.created?.time,
                modified = dto.modified?.time,
                description = dto.content,
                totalEpisodes = inferredTotalEps,
                currentEpisode = resolveCurrentEpisodeStatus(dto.episodeCurrent, dto.status),
                time = dto.time,
                quality = dto.quality,
                language = languageLabel,
                director = joinCleanPeople(dto.director),
                casts = joinCleanPeople(dto.actor),
                year = dto.year,
                tmdb = tmdbInfo,
                imdb = imdbInfo,
            )
        }

        internal fun mapToMovieDetail(
            dto: KKPhimMovieDto,
            servers: List<KKPhimServerDto>,
            cdnBaseUrl: String,
        ): NguonCMovieDetail? {
            val slug = dto.slug?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val name = dto.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: dto.originName?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null

            val verticalPoster = resolveImageUrl(dto.posterUrl, cdnBaseUrl)
            val horizontalBackdrop = resolveImageUrl(dto.thumbUrl, cdnBaseUrl)
            val mappedServers = mapServers(servers)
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

            val resolvedOriginName = dto.originName?.trim()?.takeIf { it.isNotEmpty() }
                ?: dto.alternativeNames.orEmpty()
                    .map { it.trim() }
                    .firstOrNull { it.isNotEmpty() && !it.equals(name, ignoreCase = true) }

            return NguonCMovieDetail(
                id = dto.id,
                name = name,
                slug = slug,
                originalName = resolvedOriginName,
                thumbUrl = verticalPoster ?: horizontalBackdrop,
                posterUrl = horizontalBackdrop ?: verticalPoster,
                created = dto.created?.time,
                modified = dto.modified?.time,
                description = dto.content,
                totalEpisodes = inferredTotalEps,
                currentEpisode = resolveCurrentEpisodeStatus(dto.episodeCurrent, dto.status),
                time = dto.time,
                quality = dto.quality,
                language = dto.lang,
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

        private fun mapServers(servers: List<KKPhimServerDto>): List<NguonCEpisodeServer> {
            if (servers.isEmpty()) return emptyList()
            val mapped = ArrayList<NguonCEpisodeServer>(servers.size)
            for (srv in servers) {
                val episodes = srv.serverData.orEmpty()
                if (episodes.isEmpty()) continue
                val items = ArrayList<NguonCEpisodeItem>(episodes.size)
                for (ep in episodes) {
                    val m3u8 = normalizePlaybackUrl(ep.linkM3u8)
                    val embed = normalizePlaybackUrl(ep.linkEmbed)
                    if (m3u8 == null && embed == null) continue
                    items.add(
                        NguonCEpisodeItem(
                            name = ep.name?.trim(),
                            slug = ep.slug?.trim(),
                            embed = embed,
                            m3u8 = m3u8,
                        )
                    )
                }
                if (items.isNotEmpty()) {
                    mapped.add(
                        NguonCEpisodeServer(
                            serverName = normalizeKKPhimServerName(srv.serverName, srv.isAi),
                            items = items,
                        )
                    )
                }
            }
            return mapped
        }

        private fun buildCategoryMap(
            rawType: String,
            genres: List<KKPhimTaxonomyItem>,
            countries: List<KKPhimTaxonomyItem>,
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
                else -> null
            }
        }

        private fun mapTmdbInfo(dto: KKPhimTmdbDto?, filmType: String?): NguonCTmdbInfo? {
            if (dto == null && filmType.isNullOrBlank()) return null
            val parsedId = dto?.id?.trim()?.toIntOrNull()?.takeIf { it > 0 }
            val resolvedType = dto?.type?.trim()?.lowercase(Locale.ROOT)?.takeIf { it == "movie" || it == "tv" }
                ?: when (filmType?.trim()?.lowercase(Locale.ROOT)) {
                    "single" -> "movie"
                    "series", "tvshows" -> "tv"
                    else -> null
                }
            if (parsedId == null && resolvedType == null && dto?.season == null) return null
            return NguonCTmdbInfo(
                id = parsedId,
                type = resolvedType,
                season = dto?.season?.takeIf { it > 0 },
            )
        }

        private fun mapImdbInfo(dto: KKPhimImdbDto?): NguonCImdbInfo? {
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
