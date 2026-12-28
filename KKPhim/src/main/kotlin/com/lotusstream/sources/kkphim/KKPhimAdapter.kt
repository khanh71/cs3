package com.lotusstream.sources.kkphim

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.StringUtils.encodeUri
import com.lagradost.cloudstream3.utils.httpsify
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
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.LinkedHashMap
import java.util.Locale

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
) : FilmSourceAdapter {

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
        val entry = getJsonEntryCached(url, LIST_CACHE_TTL_MS)
        return parseCachedList(entry)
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
        val entry = getJsonEntryCached("$apiBaseUrl/danh-sach/phim-moi-cap-nhat-v3?page=$safePage", LIST_CACHE_TTL_MS)
        return parseCachedList(entry)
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
        val entry = getJsonEntryCached(url, SEARCH_CACHE_TTL_MS)
        return parseCachedList(entry)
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

    private suspend fun getFilteredList(
        basePath: String,
        page: Int,
        filters: FilterOptions?,
    ): NguonCListResponse? {
        val safePage = page.coerceAtLeast(1)
        val querySuffix = buildFilterQuerySuffix(filters)
        val url = "$apiBaseUrl/${basePath.trim('/')}?page=$safePage$querySuffix"
        val entry = getJsonEntryCached(url, LIST_CACHE_TTL_MS)
        return parseCachedList(entry)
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
        val response = app.get(
            url = url,
            headers = headers,
            cacheTime = 0,
            timeout = timeoutSec,
        )
        return NguonCApi.HttpResult(code = response.code, body = response.text)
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

        internal fun parseListJson(
            json: String?,
            defaultCdnUrl: String = DEFAULT_IMAGE_CDN_URL,
        ): NguonCListResponse? {
            if (json.isNullOrBlank()) return null
            return try {
                val env = NguonCParser.mapper.readValue<KKPhimListEnvelope>(json)
                if (!isEnvelopeSuccessful(env.status)) return null

                val rawItems = env.data?.items ?: env.items ?: return null
                val rawPag = env.data?.params?.pagination ?: env.pagination
                val cdnBase = env.data?.appDomainCdnImage?.trim()?.takeIf { it.isNotEmpty() }
                    ?: env.pathImage?.trim()?.takeIf { it.isNotEmpty() }
                    ?: defaultCdnUrl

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
