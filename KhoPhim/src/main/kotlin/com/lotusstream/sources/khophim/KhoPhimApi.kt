package com.lotusstream.sources.khophim

import android.content.ComponentCallbacks2
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.StringUtils.encodeUri
import com.lotusstream.FastHttpClient
import com.lotusstream.NguonCApi
import com.lotusstream.NguonCParser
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coroutine-safe REST client for official KhoPhim Publisher API (`https://kp.streamhub.solutions/publisher`).
 *
 * Integrates all documented endpoints:
 * - `GET /movies` (`sort=newest|hot`, `page`, `page_size`)
 * - `GET /updated` (`hours`, `order=desc|asc`, `page`, `page_size`, `since`)
 * - `GET /search` (`q`, `page`, `page_size`)
 * - `GET /movies/tmdb/{tmdb_id}` (`tmdb_type=movie|tv`)
 * - `GET /categories` and `GET /categories/{type}` (`genre`, `country`, `movie_type`, `tag`)
 * - `GET /category/{type}/{slug}` (`sort=newest|hot`, `page`, `page_size`)
 * - `GET /movies/{slug}`
 * - `GET /movies/{raw_movie_id}/episodes` (short 45s burst buffer only — never cached past 5-min signature window)
 * - `GET /blocks` and `GET /blocks/{keyword}`
 */
class KhoPhimApi(
    val siteUrl: String = KhoPhimConfig.DEFAULT_SITE_URL,
    private val explicitApiBaseUrl: String? = null,
    private val explicitApiKey: String? = null,
    private val docsUrl: String = KhoPhimConfig.DEFAULT_DOCS_URL,
    private val httpFetcher: (suspend (url: String, headers: Map<String, String>, timeoutSec: Long) -> NguonCApi.HttpResult)? = null,
) : FastHttpClient.MemoryTrimmable {

    internal val cacheVersion = AtomicInteger(1)
    private val resolvedCategorySlugs = ConcurrentHashMap<String, String>()

    enum class CategoryType(val wireName: String) {
        GENRE("genre"),
        COUNTRY("country"),
        MOVIE_TYPE("movie_type"),
        TAG("tag");

        companion object {
            fun fromWireName(raw: String?): CategoryType? {
                val cleaned = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
                return entries.firstOrNull { it.wireName == cleaned }
            }
        }
    }

    sealed class ApiOutcome<out T> {
        data class Success<T>(val data: T) : ApiOutcome<T>()
        data class HttpError(val code: Int, val detail: String?) : ApiOutcome<Nothing>()
        data object MissingApiKey : ApiOutcome<Nothing>()
        data object NetworkOrParseError : ApiOutcome<Nothing>()
    }

    private class CacheEntry(
        @Volatile var body: String?,
        val expiresAtMs: Long,
        @Volatile var parsed: Any? = null,
    )

    private data class EpisodeBurstEntry(
        val episodes: List<KhoPhimEpisodeDto>,
        val fetchedAtMs: Long,
    )

    private val cacheLock = Any()
    private val metadataCache = object : LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    private val episodeCacheLock = Any()
    private val shortEpisodeBurstCache = object : LinkedHashMap<Long, EpisodeBurstEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, EpisodeBurstEntry>?): Boolean {
            return size > MAX_EPISODE_BURST_ENTRIES
        }
    }

    private val inFlightLock = Any()
    private val inFlightRequests = HashMap<String, Deferred<ApiOutcome<CacheEntry>>>()
    private val inFlightEpisodes = HashMap<Long, Deferred<List<KhoPhimEpisodeDto>?>>()

    // Matches the 8 parallel homepage catalogs so all 8 rows multiplex in 1 single HTTP/2 wave
    private val requestGate = Semaphore(MAX_CONCURRENT_API_REQUESTS)

    @Volatile
    private var ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cachedAuthToken: String? = null

    @Volatile
    private var cachedAuthOkHeaders: okhttp3.Headers? = null

    init {
        FastHttpClient.registerTrimmable(this)
    }

    val apiBaseUrl: String
        get() = KhoPhimConfig.resolveEffectiveApiBaseUrl(explicitApiBaseUrl)

    private fun buildOrReuseAuthOkHeaders(token: String): okhttp3.Headers {
        val existing = cachedAuthOkHeaders
        if (existing != null && cachedAuthToken == token) return existing
        val built = FastHttpClient.buildHeaders(
            mapOf(
                "Authorization" to "Bearer $token",
                "Accept" to "application/json",
                "User-Agent" to NguonCApi.USER_AGENT,
                "Referer" to "${siteUrl.trimEnd('/')}/",
            )
        )
        cachedAuthToken = token
        cachedAuthOkHeaders = built
        return built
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

    fun clearCache() {
        cacheVersion.incrementAndGet()
        synchronized(cacheLock) {
            metadataCache.clear()
        }
        synchronized(episodeCacheLock) {
            shortEpisodeBurstCache.clear()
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
                synchronized(episodeCacheLock) {
                    val it = shortEpisodeBurstCache.entries.iterator()
                    while (it.hasNext()) {
                        if (now - it.next().value.fetchedAtMs >= EPISODE_BURST_TTL_MS) it.remove()
                    }
                }
            }
        }
    }

    fun close() {
        FastHttpClient.unregisterTrimmable(this)
        synchronized(inFlightLock) {
            inFlightRequests.clear()
            inFlightEpisodes.clear()
            ioScope.cancel()
        }
        clearCache()
    }

    /**
     * `GET /movies?sort={newest|hot}&page={page}&page_size={pageSize}`
     */
    suspend fun getMovies(
        sort: String = SORT_NEWEST,
        page: Int = 1,
        pageSize: Int = DEFAULT_PAGE_SIZE,
    ): KhoPhimPagedMoviesResponse? {
        val normalizedSort = if (sort.equals(SORT_HOT, ignoreCase = true)) SORT_HOT else SORT_NEWEST
        val safePage = page.coerceAtLeast(1)
        val safeSize = pageSize.coerceIn(1, MAX_PAGE_SIZE)
        val url = "$apiBaseUrl/movies?sort=$normalizedSort&page=$safePage&page_size=$safeSize"
        val ttl = if (safePage == 1) HOME_LIST_CACHE_TTL_MS else LIST_CACHE_TTL_MS
        return fetchPagedMoviesCached(url, ttl)
    }

    /**
     * `GET /updated?hours={hours}&order={desc|asc}&page={page}&page_size={pageSize}[&since={since}]`
     */
    suspend fun getUpdatedMovies(
        hours: Int? = DEFAULT_UPDATED_HOURS,
        order: String = "desc",
        page: Int = 1,
        pageSize: Int = DEFAULT_PAGE_SIZE,
        since: String? = null,
    ): KhoPhimPagedMoviesResponse? {
        val safePage = page.coerceAtLeast(1)
        val safeSize = pageSize.coerceIn(1, MAX_PAGE_SIZE)
        val safeOrder = if (order.equals("asc", ignoreCase = true)) "asc" else "desc"
        val sb = StringBuilder(160)
            .append(apiBaseUrl)
            .append("/updated?order=").append(safeOrder)
            .append("&page=").append(safePage)
            .append("&page_size=").append(safeSize)
        if (hours != null) {
            sb.append("&hours=").append(hours.coerceIn(1, 720))
        }
        val cleanSince = since?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanSince != null) {
            sb.append("&since=").append(encodeQueryValue(cleanSince))
        }
        return fetchPagedMoviesCached(sb.toString(), UPDATED_CACHE_TTL_MS)
    }

    /**
     * `GET /search?q={query}&page={page}&page_size={pageSize}`
     * Short-circuits blank keywords without issuing an invalid HTTP 422 call.
     */
    suspend fun searchMovies(
        query: String,
        page: Int = 1,
        pageSize: Int = DEFAULT_PAGE_SIZE,
    ): KhoPhimPagedMoviesResponse? {
        val cleaned = query.trim()
        if (cleaned.isEmpty()) {
            return KhoPhimPagedMoviesResponse(
                status = "success",
                page = 1,
                pageSize = pageSize.coerceIn(1, MAX_PAGE_SIZE),
                total = 0,
                items = emptyList(),
            )
        }
        val safePage = page.coerceAtLeast(1)
        val safeSize = pageSize.coerceIn(1, MAX_PAGE_SIZE)
        val encodedQ = encodeQueryValue(cleaned)
        val url = "$apiBaseUrl/search?q=$encodedQ&page=$safePage&page_size=$safeSize"
        return fetchPagedMoviesCached(url, SEARCH_CACHE_TTL_MS)
    }

    /**
     * `GET /movies/tmdb/{tmdb_id}[?tmdb_type=movie|tv]`
     */
    suspend fun getMoviesByTmdb(
        tmdbId: Int,
        tmdbType: String? = null,
    ): List<KhoPhimMovieListItemDto>? {
        if (tmdbId <= 0) return emptyList()
        val typeQuery = tmdbType?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it == "movie" || it == "tv" }
            ?.let { "?tmdb_type=$it" }
            .orEmpty()
        val url = "$apiBaseUrl/movies/tmdb/$tmdbId$typeQuery"
        return fetchParsedCached(url, DETAIL_CACHE_TTL_MS) { raw ->
            NguonCParser.mapper.readValue<List<KhoPhimMovieListItemDto>>(raw)
        }
    }

    /**
     * `GET /categories`
     */
    suspend fun getCategories(): KhoPhimCategoriesResponse? {
        val url = "$apiBaseUrl/categories"
        return fetchParsedCached(url, TAXONOMY_CACHE_TTL_MS) { raw ->
            NguonCParser.mapper.readValue<KhoPhimCategoriesResponse>(raw)
        }
    }

    /**
     * `GET /categories/{type}` (`genre`, `country`, `movie_type`, `tag`)
     */
    suspend fun getCategoriesByType(type: CategoryType): List<KhoPhimCategoryDto>? {
        val url = "$apiBaseUrl/categories/${type.wireName}"
        return fetchParsedCached(url, TAXONOMY_CACHE_TTL_MS) { raw ->
            NguonCParser.mapper.readValue<List<KhoPhimCategoryDto>>(raw)
        }
    }

    /**
     * `GET /category/{type}/{slug}?sort={newest|hot}&page={page}&page_size={pageSize}`
     *
     * If an upstream category slug is ever renamed in the Publisher dashboard (for example, fixing
     * the live typo `chuong-trinh-truyen-hnh` -> `chuong-trinh-truyen-hinh`), automatically checks
     * `GET /categories/{type}` once to resolve the active slug by normalized Vietnamese name.
     */
    suspend fun getMoviesByCategory(
        type: CategoryType,
        slug: String,
        sort: String = SORT_NEWEST,
        page: Int = 1,
        pageSize: Int = DEFAULT_PAGE_SIZE,
        fallbackExpectedName: String? = null,
    ): KhoPhimPagedMoviesResponse? {
        val cleanSlug = slug.trim('/').trim()
        if (cleanSlug.isEmpty()) return null
        val normalizedSort = if (sort.equals(SORT_HOT, ignoreCase = true)) SORT_HOT else SORT_NEWEST
        val safePage = page.coerceAtLeast(1)
        val safeSize = pageSize.coerceIn(1, MAX_PAGE_SIZE)
        val ttl = if (safePage == 1) HOME_LIST_CACHE_TTL_MS else LIST_CACHE_TTL_MS

        val slugCacheKey = "${type.wireName}:$cleanSlug"
        val effectiveSlug = resolvedCategorySlugs[slugCacheKey] ?: cleanSlug
        val primaryUrl = "$apiBaseUrl/category/${type.wireName}/${encodePathSegment(effectiveSlug)}?sort=$normalizedSort&page=$safePage&page_size=$safeSize"
        val primary = fetchPagedMoviesCached(primaryUrl, ttl)
        if (primary != null && (!primary.items.isNullOrEmpty() || (primary.total ?: 0) > 0 || safePage > 1)) {
            return primary
        }

        // Dynamic slug verification fallback against live /categories/{type} if primary returned empty/404 on page 1
        if (safePage == 1) {
            val resolvedSlug = resolveDynamicCategorySlug(type, cleanSlug, fallbackExpectedName)
            if (resolvedSlug != null && !resolvedSlug.equals(effectiveSlug, ignoreCase = true)) {
                resolvedCategorySlugs[slugCacheKey] = resolvedSlug
                val altUrl = "$apiBaseUrl/category/${type.wireName}/${encodePathSegment(resolvedSlug)}?sort=$normalizedSort&page=$safePage&page_size=$safeSize"
                val alt = fetchPagedMoviesCached(altUrl, ttl)
                if (alt != null) return alt
            }
        }
        return primary
    }

    /**
     * Dispatches internal catalog path strings used by Cloudstream's `MainPageRequest.data`:
     * - `category/{type}/{slug}` (e.g. `category/movie_type/phim-le`, `category/country/au-my`)
     * - `movies?sort=newest|hot`
     * - `updated?hours=24`
     * - `blocks/{keyword}`
     */
    suspend fun getCatalogByPath(
        catalogPath: String,
        page: Int = 1,
        pageSize: Int = DEFAULT_PAGE_SIZE,
        expectedCategoryTitle: String? = null,
    ): KhoPhimPagedMoviesResponse? {
        val clean = catalogPath.trim().trim('/')
        if (clean.isEmpty()) return null
        val safePage = page.coerceAtLeast(1)

        val pathPart = clean.substringBefore('?')
        val queryPart = clean.substringAfter('?', "")
        val queryMap = parseSimpleQuery(queryPart)
        val sort = queryMap["sort"] ?: SORT_NEWEST

        if (pathPart.startsWith("category/", ignoreCase = true)) {
            val segments = pathPart.split('/').filter { it.isNotBlank() }
            if (segments.size >= 3) {
                val catType = CategoryType.fromWireName(segments[1]) ?: return null
                val catSlug = segments[2]
                return getMoviesByCategory(
                    type = catType,
                    slug = catSlug,
                    sort = sort,
                    page = safePage,
                    pageSize = pageSize,
                    fallbackExpectedName = expectedCategoryTitle,
                )
            }
        }

        if (pathPart.equals("movies", ignoreCase = true)) {
            return getMovies(sort = sort, page = safePage, pageSize = pageSize)
        }

        if (pathPart.equals("updated", ignoreCase = true)) {
            val hours = queryMap["hours"]?.toIntOrNull() ?: DEFAULT_UPDATED_HOURS
            val order = queryMap["order"] ?: "desc"
            return getUpdatedMovies(hours = hours, order = order, page = safePage, pageSize = pageSize, since = queryMap["since"])
        }

        if (pathPart.startsWith("blocks/", ignoreCase = true)) {
            if (safePage > 1) {
                return KhoPhimPagedMoviesResponse(status = "success", page = safePage, pageSize = pageSize, total = 0, items = emptyList())
            }
            val keyword = pathPart.removePrefix("blocks/").trim('/')
            val block = getBlockByKeyword(keyword) ?: return null
            val blockItems = block.items.orEmpty()
            return KhoPhimPagedMoviesResponse(
                status = "success",
                page = 1,
                pageSize = blockItems.size.coerceAtLeast(1),
                total = blockItems.size,
                items = blockItems,
            )
        }

        return null
    }

    /**
     * `GET /movies/{slug}`
     */
    suspend fun getMovieDetail(slugOrUrl: String): KhoPhimMovieDetailDto? {
        val slug = KhoPhimParser.extractMovieSlug(slugOrUrl) ?: return null
        val url = "$apiBaseUrl/movies/${encodePathSegment(slug)}"
        return fetchParsedCached(url, DETAIL_CACHE_TTL_MS) { raw ->
            NguonCParser.mapper.readValue<KhoPhimMovieDetailDto>(raw)
        }
    }

    /**
     * `GET /movies/{raw_movie_id}/episodes`
     *
     * Signed `embed_url` tokens expire after ~5 minutes.
     * Therefore:
     * - NEVER stored in `metadataCache` or persisted across sessions.
     * - Uses only a 45-second short-lived burst buffer (`EPISODE_BURST_TTL_MS = 45_000L`) so an
     *   immediate `load()` -> `Play` tap avoids a duplicate call, while any playback > 45s later
     *   or `forceRefresh = true` (after an expired embed signature) always fetches brand-new URLs.
     */
    suspend fun getMovieEpisodes(
        rawMovieId: Long,
        forceRefresh: Boolean = false,
    ): List<KhoPhimEpisodeDto>? {
        if (rawMovieId <= 0L) return null
        val now = System.currentTimeMillis()

        if (!forceRefresh) {
            synchronized(episodeCacheLock) {
                val hit = shortEpisodeBurstCache[rawMovieId]
                if (hit != null) {
                    if (now - hit.fetchedAtMs < EPISODE_BURST_TTL_MS && !areEpisodeSignaturesExpiringSoon(hit.episodes)) {
                        return hit.episodes
                    } else {
                        shortEpisodeBurstCache.remove(rawMovieId)
                    }
                }
            }
        } else {
            synchronized(episodeCacheLock) {
                shortEpisodeBurstCache.remove(rawMovieId)
            }
        }

        var immediateHit: List<KhoPhimEpisodeDto>? = null
        val deferred: Deferred<List<KhoPhimEpisodeDto>?>? = synchronized(inFlightLock) {
            if (!forceRefresh) {
                val recheckNow = System.currentTimeMillis()
                synchronized(episodeCacheLock) {
                    val hit = shortEpisodeBurstCache[rawMovieId]
                    if (hit != null && recheckNow - hit.fetchedAtMs < EPISODE_BURST_TTL_MS && !areEpisodeSignaturesExpiringSoon(hit.episodes)) {
                        immediateHit = hit.episodes
                        return@synchronized null
                    }
                }
            }

            val existing = if (!forceRefresh) inFlightEpisodes[rawMovieId] else null
            existing ?: run {
                lateinit var created: Deferred<List<KhoPhimEpisodeDto>?>
                created = ensureIoScope().async {
                    try {
                        val url = "$apiBaseUrl/movies/$rawMovieId/episodes"
                        when (val outcome = executeAuthenticatedJsonGet(url)) {
                            is ApiOutcome.Success -> {
                                val parsed = runCatching {
                                    NguonCParser.mapper.readValue<List<KhoPhimEpisodeDto>>(outcome.data)
                                }.onFailure { logRedactedError(it) }.getOrNull()
                                if (parsed != null) {
                                    synchronized(episodeCacheLock) {
                                        shortEpisodeBurstCache[rawMovieId] = EpisodeBurstEntry(
                                            episodes = parsed,
                                            fetchedAtMs = System.currentTimeMillis(),
                                        )
                                    }
                                }
                                parsed
                            }
                            else -> null
                        }
                    } finally {
                        synchronized(inFlightLock) {
                            if (inFlightEpisodes[rawMovieId] === created) {
                                inFlightEpisodes.remove(rawMovieId)
                            }
                        }
                    }
                }
                inFlightEpisodes[rawMovieId] = created
                created
            }
        }

        immediateHit?.let { return it }
        return deferred?.await()
    }

    /**
     * `GET /blocks`
     */
    suspend fun getBlocks(): List<KhoPhimBlockDto>? {
        val url = "$apiBaseUrl/blocks"
        return fetchParsedCached(url, LIST_CACHE_TTL_MS) { raw ->
            NguonCParser.mapper.readValue<List<KhoPhimBlockDto>>(raw)
        }
    }

    /**
     * `GET /blocks/{keyword}`
     */
    suspend fun getBlockByKeyword(keyword: String): KhoPhimBlockDto? {
        val clean = keyword.trim('/').trim()
        if (clean.isEmpty()) return null
        val url = "$apiBaseUrl/blocks/${encodePathSegment(clean)}"
        return fetchParsedCached(url, LIST_CACHE_TTL_MS) { raw ->
            NguonCParser.mapper.readValue<KhoPhimBlockDto>(raw)
        }
    }

    /**
     * Low-level diagnostic outcome query for testing HTTP 401 / 404 / 422 / missing-key resilience.
     */
    suspend fun probeEndpointOutcome(relativePathWithQuery: String): ApiOutcome<String> {
        val cleanPath = if (relativePathWithQuery.startsWith("/")) relativePathWithQuery else "/$relativePathWithQuery"
        return executeAuthenticatedJsonGet("$apiBaseUrl$cleanPath")
    }

    fun prefetchCatalogPage(catalogPath: String, page: Int, expectedTitle: String? = null) {
        if (page < 2) return
        ensureIoScope().launch {
            runCatching { getCatalogByPath(catalogPath, page = page, expectedCategoryTitle = expectedTitle) }
        }
    }

    fun prefetchSearchPage(query: String, page: Int) {
        if (page < 2 || query.isBlank()) return
        ensureIoScope().launch {
            runCatching { searchMovies(query, page = page) }
        }
    }

    private suspend fun resolveDynamicCategorySlug(
        type: CategoryType,
        requestedSlug: String,
        expectedName: String?,
    ): String? {
        val list = getCategoriesByType(type) ?: return null
        val foldedSlug = NguonCParser.foldVietnameseAscii(requestedSlug).replace('-', ' ').trim()
        val foldedExpected = NguonCParser.foldVietnameseAscii(expectedName).trim()

        // 1. Exact or prefix match on slug (e.g. chuong-trinh-truyen-hnh <-> chuong-trinh-truyen-hinh)
        list.firstOrNull { cat ->
            val s = cat.slug?.trim().orEmpty()
            s.isNotEmpty() && (
                s.equals(requestedSlug, ignoreCase = true) ||
                    NguonCParser.foldVietnameseAscii(cat.name).replace("  ", " ") == foldedSlug
                )
        }?.slug?.let { return it }

        // 2. Match by Vietnamese display category title (e.g. "TV Shows" -> "Chương Trình Truyền Hình" / "Talk Show")
        if (foldedExpected.isNotEmpty()) {
            val tvAliases = if (foldedExpected.contains("tv show")) {
                listOf("chuong trinh truyen hinh", "truyen hinh thuc te", "tv show", "talk show")
            } else {
                listOf(foldedExpected.removePrefix("phim ").trim(), foldedExpected)
            }
            for (alias in tvAliases) {
                if (alias.isEmpty()) continue
                list.firstOrNull { cat ->
                    val foldedCatName = NguonCParser.foldVietnameseAscii(cat.name)
                    foldedCatName == alias || foldedCatName.contains(alias)
                }?.slug?.takeIf { it.isNotBlank() }?.let { return it }
            }
        }
        return null
    }

    private fun areEpisodeSignaturesExpiringSoon(episodes: List<KhoPhimEpisodeDto>): Boolean {
        val nowEpochSec = System.currentTimeMillis() / 1000L
        for (ep in episodes) {
            for (src in ep.sources.orEmpty()) {
                val ts = extractSignedTimestampEpochSec(src.embedUrl) ?: continue
                // KhoPhim embed_url signatures expire ~300s (5 min) after issuance (`ts`).
                // Consider expiring soon if age >= 180s or if `ts` is an expiry timestamp within 60s.
                val delta = nowEpochSec - ts
                if (delta >= 180L) return true
            }
        }
        return false
    }

    private suspend fun fetchPagedMoviesCached(
        url: String,
        ttlMs: Long,
    ): KhoPhimPagedMoviesResponse? {
        if (httpFetcher != null) {
            return fetchParsedCached(url, ttlMs) { raw ->
                KhoPhimParser.parsePagedMoviesJson(raw) ?: error("Invalid KhoPhim paged JSON")
            }
        }

        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val hit = metadataCache[url]
            if (hit != null) {
                if (now < hit.expiresAtMs) {
                    (hit.parsed as? KhoPhimPagedMoviesResponse)?.let { return it }
                    val raw = hit.body
                    if (raw != null) {
                        return KhoPhimParser.parsePagedMoviesJson(raw)?.also {
                            hit.parsed = it
                            hit.body = null
                        }
                    }
                } else {
                    metadataCache.remove(url)
                }
            }
        }

        var immediateHit: KhoPhimPagedMoviesResponse? = null
        val deferred: Deferred<ApiOutcome<CacheEntry>>? = synchronized(inFlightLock) {
            val recheckNow = System.currentTimeMillis()
            synchronized(cacheLock) {
                val hit = metadataCache[url]
                if (hit != null && recheckNow < hit.expiresAtMs) {
                    immediateHit = hit.parsed as? KhoPhimPagedMoviesResponse
                    if (immediateHit != null) return@synchronized null
                }
            }
            inFlightRequests[url] ?: run {
                lateinit var created: Deferred<ApiOutcome<CacheEntry>>
                created = ensureIoScope().async {
                    try {
                        when (
                            val streamed = executeAuthenticatedStreamGet(url) { stream ->
                                KhoPhimParser.parsePagedMoviesStream(stream)
                            }
                        ) {
                            is ApiOutcome.Success -> {
                                val entry = CacheEntry(
                                    body = null,
                                    expiresAtMs = System.currentTimeMillis() + ttlMs.coerceAtLeast(0L),
                                    parsed = streamed.data,
                                )
                                if (ttlMs > 0L) {
                                    synchronized(cacheLock) {
                                        metadataCache[url] = entry
                                    }
                                }
                                ApiOutcome.Success(entry)
                            }
                            is ApiOutcome.HttpError -> streamed
                            ApiOutcome.MissingApiKey -> ApiOutcome.MissingApiKey
                            ApiOutcome.NetworkOrParseError -> ApiOutcome.NetworkOrParseError
                        }
                    } finally {
                        synchronized(inFlightLock) {
                            if (inFlightRequests[url] === created) {
                                inFlightRequests.remove(url)
                            }
                        }
                    }
                }
                inFlightRequests[url] = created
                created
            }
        }

        immediateHit?.let { return it }
        val outcome = deferred?.await() ?: return null
        val entry = (outcome as? ApiOutcome.Success)?.data ?: return null
        (entry.parsed as? KhoPhimPagedMoviesResponse)?.let { return it }
        val raw = entry.body ?: return null
        return KhoPhimParser.parsePagedMoviesJson(raw)?.also {
            entry.parsed = it
            entry.body = null
        }
    }

    private suspend fun <T : Any> executeAuthenticatedStreamGet(
        url: String,
        timeoutSec: Long = REQUEST_TIMEOUT_SECONDS,
        streamParser: (InputStream) -> T?,
    ): ApiOutcome<T> = requestGate.withPermit {
        var credentials = KhoPhimConfig.resolveCredentials(
            explicitApiKey = explicitApiKey,
            docsUrl = docsUrl,
            forceRefreshDiscovery = false,
            httpFetcher = httpFetcher,
        ) ?: return@withPermit ApiOutcome.MissingApiKey

        var refreshedPublicKeyOnce = false
        var attempt = 0

        while (attempt < MAX_ATTEMPTS) {
            attempt++
            val okHeaders = buildOrReuseAuthOkHeaders(credentials.token)
            try {
                when (
                    val result = FastHttpClient.executeStreamingGet(
                        url = url,
                        headers = okHeaders,
                        timeoutSec = timeoutSec,
                        allowDiskCache = false,
                        captureErrorPreview = true,
                        streamParser = streamParser,
                    )
                ) {
                    is FastHttpClient.StreamOutcome.Success -> return@withPermit ApiOutcome.Success(result.data)
                    is FastHttpClient.StreamOutcome.HttpError -> {
                        when (result.code) {
                            401 -> {
                                if (credentials.isAutoDiscoveredPublicKey && !refreshedPublicKeyOnce) {
                                    refreshedPublicKeyOnce = true
                                    KhoPhimConfig.invalidateDiscoveredPublicKey()
                                    val refreshed = KhoPhimConfig.resolveCredentials(
                                        explicitApiKey = explicitApiKey,
                                        docsUrl = docsUrl,
                                        forceRefreshDiscovery = true,
                                        httpFetcher = httpFetcher,
                                    )
                                    if (refreshed != null && refreshed.token != credentials.token) {
                                        credentials = refreshed
                                        attempt = 0
                                        continue
                                    }
                                }
                                return@withPermit ApiOutcome.HttpError(401, extractApiErrorDetail(result.bodyPreview))
                            }
                            500, 502, 503, 504 -> {
                                if (attempt < MAX_ATTEMPTS) {
                                    delay(RETRY_DELAY_MS)
                                } else {
                                    return@withPermit ApiOutcome.HttpError(result.code, extractApiErrorDetail(result.bodyPreview))
                                }
                            }
                            else -> return@withPermit ApiOutcome.HttpError(result.code, extractApiErrorDetail(result.bodyPreview))
                        }
                    }
                    FastHttpClient.StreamOutcome.InvalidBody -> return@withPermit ApiOutcome.NetworkOrParseError
                    FastHttpClient.StreamOutcome.NetworkFailure -> {
                        if (attempt < MAX_ATTEMPTS) delay(RETRY_DELAY_MS)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logRedactedError(e)
                if (attempt < MAX_ATTEMPTS) delay(RETRY_DELAY_MS)
            }
        }
        ApiOutcome.NetworkOrParseError
    }

    private suspend fun <T : Any> fetchParsedCached(
        url: String,
        ttlMs: Long,
        parser: (String) -> T,
    ): T? {
        val entryOutcome = getJsonEntryCached(url, ttlMs)
        val entry = (entryOutcome as? ApiOutcome.Success)?.data ?: return null
        @Suppress("UNCHECKED_CAST")
        (entry.parsed as? T)?.let { return it }

        synchronized(entry) {
            @Suppress("UNCHECKED_CAST")
            (entry.parsed as? T)?.let { return it }
            val raw = entry.body ?: return null
            return try {
                parser(raw).also { parsedObj ->
                    entry.parsed = parsedObj
                    entry.body = null // Release raw JSON string once parsed
                }
            } catch (e: Exception) {
                logRedactedError(e)
                synchronized(cacheLock) {
                    metadataCache.remove(url)
                }
                null
            }
        }
    }

    private suspend fun getJsonEntryCached(
        url: String,
        ttlMs: Long,
    ): ApiOutcome<CacheEntry> {
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val hit = metadataCache[url]
            if (hit != null) {
                if (now < hit.expiresAtMs) {
                    return ApiOutcome.Success(hit)
                } else {
                    metadataCache.remove(url)
                }
            }
        }

        var immediateHit: CacheEntry? = null
        val deferred: Deferred<ApiOutcome<CacheEntry>>? = synchronized(inFlightLock) {
            val recheckNow = System.currentTimeMillis()
            synchronized(cacheLock) {
                val hit = metadataCache[url]
                if (hit != null && recheckNow < hit.expiresAtMs) {
                    immediateHit = hit
                    return@synchronized null
                }
            }
            inFlightRequests[url] ?: run {
                lateinit var created: Deferred<ApiOutcome<CacheEntry>>
                created = ensureIoScope().async {
                    try {
                        when (val fetched = executeAuthenticatedJsonGet(url)) {
                            is ApiOutcome.Success -> {
                                val entry = CacheEntry(
                                    body = fetched.data,
                                    expiresAtMs = System.currentTimeMillis() + ttlMs.coerceAtLeast(0L),
                                )
                                if (ttlMs > 0L) {
                                    synchronized(cacheLock) {
                                        metadataCache[url] = entry
                                    }
                                }
                                ApiOutcome.Success(entry)
                            }
                            is ApiOutcome.HttpError -> fetched
                            ApiOutcome.MissingApiKey -> ApiOutcome.MissingApiKey
                            ApiOutcome.NetworkOrParseError -> ApiOutcome.NetworkOrParseError
                        }
                    } finally {
                        synchronized(inFlightLock) {
                            if (inFlightRequests[url] === created) {
                                inFlightRequests.remove(url)
                            }
                        }
                    }
                }
                inFlightRequests[url] = created
                created
            }
        }

        immediateHit?.let { return ApiOutcome.Success(it) }
        return deferred?.await() ?: ApiOutcome.NetworkOrParseError
    }

    private suspend fun executeAuthenticatedJsonGet(
        url: String,
        timeoutSec: Long = REQUEST_TIMEOUT_SECONDS,
    ): ApiOutcome<String> = requestGate.withPermit {
        var credentials = KhoPhimConfig.resolveCredentials(
            explicitApiKey = explicitApiKey,
            docsUrl = docsUrl,
            forceRefreshDiscovery = false,
            httpFetcher = httpFetcher,
        ) ?: return@withPermit ApiOutcome.MissingApiKey

        var refreshedPublicKeyOnce = false
        var attempt = 0

        while (attempt < MAX_ATTEMPTS) {
            attempt++
            val headers = mapOf(
                "Authorization" to "Bearer ${credentials.token}",
                "Accept" to "application/json",
                "User-Agent" to NguonCApi.USER_AGENT,
                "Referer" to "${siteUrl.trimEnd('/')}/",
            )
            try {
                val result = performGet(url, headers, timeoutSec)
                when (result.code) {
                    200 -> {
                        val raw = result.body
                        return@withPermit if (isLikelyJsonBody(raw)) {
                            ApiOutcome.Success(raw)
                        } else {
                            ApiOutcome.NetworkOrParseError
                        }
                    }
                    401 -> {
                        // If using auto-discovered public key, refresh once from official docs in case it rotated
                        if (credentials.isAutoDiscoveredPublicKey && !refreshedPublicKeyOnce) {
                            refreshedPublicKeyOnce = true
                            KhoPhimConfig.invalidateDiscoveredPublicKey()
                            val refreshed = KhoPhimConfig.resolveCredentials(
                                explicitApiKey = explicitApiKey,
                                docsUrl = docsUrl,
                                forceRefreshDiscovery = true,
                                httpFetcher = httpFetcher,
                            )
                            if (refreshed != null && refreshed.token != credentials.token) {
                                credentials = refreshed
                                attempt = 0 // Run 1 fresh attempt with rotated key
                                continue
                            }
                        }
                        return@withPermit ApiOutcome.HttpError(401, extractApiErrorDetail(result.body))
                    }
                    400, 403, 404, 410, 422, 429 -> {
                        return@withPermit ApiOutcome.HttpError(result.code, extractApiErrorDetail(result.body))
                    }
                    500, 502, 503, 504 -> {
                        if (attempt < MAX_ATTEMPTS) {
                            delay(RETRY_DELAY_MS)
                        } else {
                            return@withPermit ApiOutcome.HttpError(result.code, extractApiErrorDetail(result.body))
                        }
                    }
                    else -> {
                        return@withPermit ApiOutcome.HttpError(result.code, extractApiErrorDetail(result.body))
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: IOException) {
                if (attempt < MAX_ATTEMPTS) {
                    delay(RETRY_DELAY_MS)
                }
            } catch (e: Exception) {
                logRedactedError(e)
                if (attempt < MAX_ATTEMPTS) {
                    delay(RETRY_DELAY_MS)
                }
            }
        }
        ApiOutcome.NetworkOrParseError
    }

    private suspend fun performGet(
        url: String,
        headers: Map<String, String>,
        timeoutSec: Long,
    ): NguonCApi.HttpResult {
        httpFetcher?.let { return it(url, headers, timeoutSec) }
        val token = headers["Authorization"]?.removePrefix("Bearer ")
        val okHeaders = if (token != null) buildOrReuseAuthOkHeaders(token) else FastHttpClient.buildHeaders(headers)
        return FastHttpClient.executeTextGet(
            url = url,
            headers = okHeaders,
            timeoutSec = timeoutSec,
            allowDiskCache = false,
        )
    }

    private fun extractApiErrorDetail(body: String?): String? {
        if (body.isNullOrBlank()) return null
        val parsed = runCatching { NguonCParser.mapper.readValue<KhoPhimApiErrorDto>(body) }.getOrNull()
        val detailNode = parsed?.detail ?: return null
        return when {
            detailNode.isTextual -> KhoPhimConfig.redactSecrets(detailNode.asText())
            detailNode.isArray && detailNode.size() > 0 -> {
                val firstMsg = detailNode[0]?.get("msg")?.asText()
                KhoPhimConfig.redactSecrets(firstMsg ?: detailNode.toString())
            }
            else -> KhoPhimConfig.redactSecrets(detailNode.toString())
        }
    }

    private fun logRedactedError(t: Throwable) {
        val safeMsg = KhoPhimConfig.redactSecrets(t.message)
        logError(RuntimeException("${t.javaClass.simpleName}: $safeMsg"))
    }

    companion object {
        const val SORT_NEWEST = "newest"
        const val SORT_HOT = "hot"
        const val DEFAULT_PAGE_SIZE = 24
        const val MAX_PAGE_SIZE = 60
        const val DEFAULT_UPDATED_HOURS = 24

        private const val REQUEST_TIMEOUT_SECONDS = 15L
        private const val MAX_ATTEMPTS = 2
        private const val RETRY_DELAY_MS = 450L
        private const val MAX_CONCURRENT_API_REQUESTS = 8
        private const val MAX_CACHE_ENTRIES = 64
        private const val MAX_EPISODE_BURST_ENTRIES = 24
        private const val HOME_LIST_CACHE_TTL_MS = 3 * 60 * 1000L
        private const val LIST_CACHE_TTL_MS = 2 * 60 * 1000L
        private const val UPDATED_CACHE_TTL_MS = 60 * 1000L
        private const val SEARCH_CACHE_TTL_MS = 90 * 1000L
        private const val DETAIL_CACHE_TTL_MS = 4 * 60 * 1000L
        private const val TAXONOMY_CACHE_TTL_MS = 30 * 60 * 1000L
        // Strict 45s cap (well below KhoPhim's ~5-minute signed embed_url expiry)
        internal const val EPISODE_BURST_TTL_MS = 45 * 1000L

        private val TS_QUERY_REGEX = Regex("""(?:[?&])ts=(\d{9,12})(?:&|$)""")

        internal fun extractSignedTimestampEpochSec(url: String?): Long? {
            if (url.isNullOrBlank()) return null
            return TS_QUERY_REGEX.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull()
        }

        internal fun encodePathSegment(segment: String): String {
            return runCatching { segment.encodeUri().replace("+", "%20") }
                .getOrElse { URLEncoder.encode(segment, "UTF-8").replace("+", "%20") }
        }

        internal fun encodeQueryValue(value: String): String {
            return URLEncoder.encode(value, "UTF-8").replace("+", "%20")
        }

        private fun parseSimpleQuery(query: String): Map<String, String> {
            if (query.isBlank()) return emptyMap()
            val out = LinkedHashMap<String, String>(4)
            for (part in query.split('&')) {
                val idx = part.indexOf('=')
                if (idx > 0) {
                    val k = part.substring(0, idx).trim().lowercase(Locale.ROOT)
                    val v = part.substring(idx + 1).trim()
                    if (k.isNotEmpty() && v.isNotEmpty()) out[k] = v
                }
            }
            return out
        }

        private fun isLikelyJsonBody(body: String): Boolean {
            for (i in body.indices) {
                val c = body[i]
                if (!c.isWhitespace()) {
                    return c == '{' || c == '['
                }
            }
            return false
        }
    }
}
