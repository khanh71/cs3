package com.nguonc

import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URLEncoder
import java.util.LinkedHashMap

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
) {
    data class HttpResult(
        val code: Int,
        val body: String,
    )

    private data class CacheEntry(
        val body: String,
        val expiresAtMs: Long,
    )

    private val cacheLock = Any()
    private val metadataCache = object : LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    private val inFlightMutex = Mutex()
    private val inFlightRequests = HashMap<String, Deferred<String?>>()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 1. GET /films/phim-moi-cap-nhat?page={page}
     */
    suspend fun getLatestFilms(page: Int = 1): NguonCListResponse? {
        val safePage = page.coerceAtLeast(1)
        val body = getJsonCached("$apiBaseUrl/films/phim-moi-cap-nhat?page=$safePage", LIST_CACHE_TTL_MS)
        return NguonCParser.parseListResponse(body)
    }

    /**
     * 2. GET /films/danh-sach/{slug}?page={page}
     * Official slugs: phim-bo, phim-le, tv-shows, hoat-hinh
     */
    suspend fun getCatalogBySlug(slug: String, page: Int = 1): NguonCListResponse? {
        val cleanSlug = slug.trim('/')
        if (cleanSlug.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val body = getJsonCached("$apiBaseUrl/films/danh-sach/$cleanSlug?page=$safePage", LIST_CACHE_TTL_MS)
        return NguonCParser.parseListResponse(body)
    }

    /**
     * 3. GET /films/the-loai/{slug}?page={page}
     */
    suspend fun getFilmsByGenre(slug: String, page: Int = 1): NguonCListResponse? {
        val cleanSlug = slug.trim('/')
        if (cleanSlug.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val body = getJsonCached("$apiBaseUrl/films/the-loai/$cleanSlug?page=$safePage", LIST_CACHE_TTL_MS)
        return NguonCParser.parseListResponse(body)
    }

    /**
     * 4. GET /films/quoc-gia/{slug}?page={page}
     */
    suspend fun getFilmsByCountry(slug: String, page: Int = 1): NguonCListResponse? {
        val cleanSlug = slug.trim('/')
        if (cleanSlug.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val body = getJsonCached("$apiBaseUrl/films/quoc-gia/$cleanSlug?page=$safePage", LIST_CACHE_TTL_MS)
        return NguonCParser.parseListResponse(body)
    }

    /**
     * 5. GET /films/nam-phat-hanh/{year}?page={page}
     * Note: Verified against official documentation (/films/nam/{year} returns HTTP 404).
     */
    suspend fun getFilmsByYear(year: Int, page: Int = 1): NguonCListResponse? {
        if (year < 1900 || year > 2100) return null
        val safePage = page.coerceAtLeast(1)
        val body = getJsonCached("$apiBaseUrl/films/nam-phat-hanh/$year?page=$safePage", LIST_CACHE_TTL_MS)
        return NguonCParser.parseListResponse(body)
    }

    /**
     * 6. GET /films/ngon-ngu/{slug}?page={page}
     * Official slugs: vietsub, thuyet-minh, long-tieng
     */
    suspend fun getFilmsByLanguage(slug: String, page: Int = 1): NguonCListResponse? {
        val cleanSlug = slug.trim('/')
        if (cleanSlug.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val body = getJsonCached("$apiBaseUrl/films/ngon-ngu/$cleanSlug?page=$safePage", LIST_CACHE_TTL_MS)
        return NguonCParser.parseListResponse(body)
    }

    /**
     * Generic endpoint loader for MainPageRequest paths relative to apiBaseUrl
     * (e.g. "films/phim-moi-cap-nhat", "films/danh-sach/phim-bo").
     */
    suspend fun getFilmsByEndpointPath(endpointPath: String, page: Int = 1): NguonCListResponse? {
        val cleanPath = endpointPath.trim('/')
        if (cleanPath.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val separator = if (cleanPath.contains('?')) '&' else '?'
        val url = "$apiBaseUrl/$cleanPath${separator}page=$safePage"
        val body = getJsonCached(url, LIST_CACHE_TTL_MS)
        return NguonCParser.parseListResponse(body)
    }

    /**
     * 7. GET /films/search?keyword={keyword}&page={page}
     */
    suspend fun searchFilms(keyword: String, page: Int = 1): NguonCListResponse? {
        val normalized = keyword.trim().replace(WHITESPACE_REGEX, " ")
        if (normalized.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val encodedKeyword = URLEncoder.encode(normalized, "UTF-8")
        val url = "$apiBaseUrl/films/search?keyword=$encodedKeyword&page=$safePage"
        val body = getJsonCached(url, SEARCH_CACHE_TTL_MS)
        return NguonCParser.parseListResponse(body)
    }

    /**
     * 8. GET /film/{slug}
     */
    suspend fun getFilmDetail(slugOrUrl: String): NguonCDetailResponse? {
        val slug = NguonCParser.extractSlug(slugOrUrl, siteUrl, apiBaseUrl) ?: return null
        val encodedSlug = URLEncoder.encode(slug, "UTF-8")
        val url = "$apiBaseUrl/film/$encodedSlug"
        val body = getJsonCached(url, DETAIL_CACHE_TTL_MS)
        return NguonCParser.parseDetailResponse(body)
    }

    fun getCachedFilmDetail(slugOrUrl: String): NguonCDetailResponse? {
        val slug = NguonCParser.extractSlug(slugOrUrl, siteUrl, apiBaseUrl) ?: return null
        val encodedSlug = URLEncoder.encode(slug, "UTF-8")
        val url = "$apiBaseUrl/film/$encodedSlug"
        val now = System.currentTimeMillis()
        val cachedBody = synchronized(cacheLock) {
            val hit = metadataCache[url]
            if (hit != null && now < hit.expiresAtMs) {
                hit.body
            } else {
                null
            }
        } ?: return null
        return NguonCParser.parseDetailResponse(cachedBody)
    }

    fun clearCache() {
        synchronized(cacheLock) {
            metadataCache.clear()
        }
    }

    private suspend fun getJsonCached(url: String, ttlMs: Long): String? {
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val hit = metadataCache[url]
            if (hit != null) {
                if (now < hit.expiresAtMs) {
                    return hit.body
                } else {
                    metadataCache.remove(url)
                }
            }
        }

        val deferred = inFlightMutex.withLock {
            // Re-check cache after acquiring lock
            synchronized(cacheLock) {
                val hit = metadataCache[url]
                if (hit != null && System.currentTimeMillis() < hit.expiresAtMs) {
                    return@withLock null
                }
            }
            inFlightRequests[url] ?: ioScope.async {
                try {
                    fetchWithSingleRetry(url)
                } finally {
                    inFlightMutex.withLock {
                        inFlightRequests.remove(url)
                    }
                }
            }.also { created ->
                inFlightRequests[url] = created
            }
        }

        if (deferred == null) {
            synchronized(cacheLock) {
                return metadataCache[url]?.body
            }
        }

        val fetched = deferred.await() ?: return null
        if (ttlMs > 0L) {
            synchronized(cacheLock) {
                metadataCache[url] = CacheEntry(
                    body = fetched,
                    expiresAtMs = System.currentTimeMillis() + ttlMs,
                )
            }
        }
        return fetched
    }

    private suspend fun fetchWithSingleRetry(url: String): String? {
        val headers = mapOf(
            "Accept" to "application/json",
            "User-Agent" to USER_AGENT,
            "Referer" to "$siteUrl/",
        )

        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            attempt++
            try {
                val result = performGet(url, headers, REQUEST_TIMEOUT_SECONDS)
                when (result.code) {
                    200 -> {
                        val text = result.body.trim()
                        return text.takeIf { it.startsWith("{") || it.startsWith("[") }
                    }
                    // Client errors (404 missing movie/filter, 422 invalid param) or rate limit 429: do not hammer
                    400, 401, 403, 404, 422, 429 -> return null
                    500, 502, 503, 504 -> {
                        if (attempt < MAX_ATTEMPTS) {
                            delay(RETRY_DELAY_MS)
                        }
                    }
                    else -> return null
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                if (attempt < MAX_ATTEMPTS) {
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
    ): HttpResult {
        val custom = httpFetcher
        if (custom != null) {
            return custom(url, headers, timeoutSec)
        }
        val response = app.get(
            url = url,
            headers = headers,
            timeout = timeoutSec,
        )
        return HttpResult(code = response.code, body = response.text)
    }

    companion object {
        const val DEFAULT_SITE_URL = "https://phim.nguonc.com"
        const val DEFAULT_API_BASE_URL = "https://phim.nguonc.com/api"
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        private const val REQUEST_TIMEOUT_SECONDS = 15L
        private const val MAX_ATTEMPTS = 2
        private const val RETRY_DELAY_MS = 450L
        private const val MAX_CACHE_ENTRIES = 300
        private const val LIST_CACHE_TTL_MS = 2 * 60 * 1000L
        private const val SEARCH_CACHE_TTL_MS = 90 * 1000L
        private const val DETAIL_CACHE_TTL_MS = 5 * 60 * 1000L

        private val WHITESPACE_REGEX = Regex("""\s+""")
    }
}
