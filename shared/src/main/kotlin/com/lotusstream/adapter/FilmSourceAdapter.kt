package com.lotusstream.adapter

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lotusstream.LocalHlsProxy
import com.lotusstream.NguonCApi
import com.lotusstream.NguonCDetailResponse
import com.lotusstream.NguonCListResponse
import com.lotusstream.NguonCParser
import com.lotusstream.NguonCParser.mapDistinctSearchResponses
import com.lotusstream.NguonCParser.toLoadResponse
import com.lotusstream.NguonCServerSource
import com.lotusstream.PreparedCatalogPageCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.Locale

/**
 * Contract for catalog listing, search, and film detail retrieval.
 * Normalizes source-specific schemas into shared DTOs ([NguonCListResponse] / [NguonCDetailResponse]).
 */
interface FilmSourceAdapter {
    val sourceId: String
    val displayName: String
    val siteUrl: String
    val catalogPaths: List<Pair<String, String>>

    suspend fun getFilmsByCatalog(endpointPath: String, page: Int): NguonCListResponse?
    suspend fun searchFilms(keyword: String, page: Int): NguonCListResponse?
    suspend fun getFilmDetail(slugOrUrl: String): NguonCDetailResponse?
    fun getCachedFilmDetail(slugOrUrl: String): NguonCDetailResponse?

    /** Optional fire-and-forget warm-up of the next page (must share in-flight/TTL cache with normal calls). */
    fun prefetchCatalogPage(endpointPath: String, page: Int) {}
    fun prefetchSearchPage(keyword: String, page: Int) {}

    /** Monotonic cache generation token used to invalidate prepared page memoization when `clearCache()` runs. */
    fun cacheVersion(): Int = 0

    fun close() {}
}

/**
 * Contract for source-specific stream resolution (direct M3U8, custom HLS proxy/filtering, or embed fallback).
 */
interface SourceStreamResolver {
    fun canHandle(source: NguonCServerSource): Boolean

    suspend fun resolveAndEmit(
        providerName: String,
        movieSlug: String,
        qualityHint: String?,
        source: NguonCServerSource,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean

    suspend fun resolveAndEmit(
        providerName: String,
        movieSlug: String,
        qualityHint: String?,
        source: NguonCServerSource,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = resolveAndEmit(
        providerName = providerName,
        movieSlug = movieSlug,
        qualityHint = qualityHint,
        source = source,
        subtitleCallback = subtitleCallback,
        callback = callback,
    )

    fun close() {}
}

/**
 * Reusable [MainAPI] base implementation backed by any [FilmSourceAdapter] and [SourceStreamResolver].
 * Preserves 100% of the UI, badge rendering, TMDB/Cinemeta enrichment, server tab priority, and
 * bounded-concurrency `loadLinks` behavior of [com.lotusstream.NguonCProvider].
 */
open class AdapterBackedProvider(
    internal val adapter: FilmSourceAdapter,
    internal val streamResolver: SourceStreamResolver,
    internal val enrichmentApi: NguonCApi = NguonCApi(),
) : MainAPI() {

    internal val pageCache = PreparedCatalogPageCache(
        versionSupplier = { adapter.cacheVersion() xor enrichmentApi.cacheVersion.get() },
    )

    init {
        LocalHlsProxy.registerAdapter(adapter)
    }

    override var mainUrl: String = adapter.siteUrl
    override var name: String = adapter.displayName
    override var lang: String = "vi"
    override val hasMainPage: Boolean = true
    override val hasQuickSearch: Boolean = true
    override val hasDownloadSupport: Boolean = true

    override val supportedTypes: Set<TvType> = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.AsianDrama,
    )

    override val mainPage = mainPageOf(*adapter.catalogPaths.toTypedArray())

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest,
    ): HomePageResponse {
        val safePage = page.coerceAtLeast(1)
        val cleanCatalog = request.data.trim('/')
        val ttl = if (safePage == 1) {
            PreparedCatalogPageCache.HOME_FIRST_PAGE_TTL_MS
        } else {
            PreparedCatalogPageCache.SCROLL_PAGE_TTL_MS
        }
        val prepared = pageCache.getOrLoad("cat|$cleanCatalog|$safePage", ttl) {
            loadPreparedCatalogPage(request.data, safePage)
        }
        val mapped = prepared?.items.orEmpty()
        val hasNext = prepared?.hasNext ?: false

        pageCache.scheduleAdaptivePrefetch(
            streamNamespace = "cat|$cleanCatalog",
            currentPage = safePage,
            hasNext = hasNext,
            ttlMs = PreparedCatalogPageCache.SCROLL_PAGE_TTL_MS,
            pageKeyBuilder = { p -> "cat|$cleanCatalog|$p" },
            pageLoader = { p -> loadPreparedCatalogPage(request.data, p) },
        )

        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = mapped,
                isHorizontalImages = false,
            ),
            hasNext = hasNext,
        )
    }

    private suspend fun loadPreparedCatalogPage(
        catalogPath: String,
        targetPage: Int,
    ): PreparedCatalogPageCache.PreparedPage? {
        val response = adapter.getFilmsByCatalog(catalogPath, targetPage) ?: return null
        val mapped = mapDistinctSearchResponses(
            items = response.items,
            fromSearch = false,
            catalogPath = catalogPath,
            hintSink = enrichmentApi,
        )
        val hasNext = NguonCParser.hasNextPage(
            paginate = response.paginate,
            requestedPage = targetPage,
            itemCount = mapped.size,
        )
        return PreparedCatalogPageCache.PreparedPage(items = mapped, hasNext = hasNext)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        return search(query)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val normQuery = normalizeSearchKey(query)
        if (normQuery.isEmpty()) return emptyList()
        val prepared = pageCache.getOrLoad(
            cacheKey = "search|$normQuery|1",
            ttlMs = PreparedCatalogPageCache.SEARCH_PAGE_TTL_MS,
        ) {
            loadPreparedSearchPage(normQuery, 1)
        }
        return prepared?.items.orEmpty()
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val normQuery = normalizeSearchKey(query)
        if (normQuery.isEmpty()) return newSearchResponseList(emptyList(), false)
        val safePage = page.coerceAtLeast(1)
        val prepared = pageCache.getOrLoad(
            cacheKey = "search|$normQuery|$safePage",
            ttlMs = PreparedCatalogPageCache.SEARCH_PAGE_TTL_MS,
        ) {
            loadPreparedSearchPage(normQuery, safePage)
        }
        val mapped = prepared?.items.orEmpty()
        val hasNext = prepared?.hasNext ?: false

        pageCache.scheduleAdaptivePrefetch(
            streamNamespace = "search|$normQuery",
            currentPage = safePage,
            hasNext = hasNext,
            ttlMs = PreparedCatalogPageCache.SEARCH_PAGE_TTL_MS,
            pageKeyBuilder = { p -> "search|$normQuery|$p" },
            pageLoader = { p -> loadPreparedSearchPage(normQuery, p) },
        )
        return newSearchResponseList(mapped, hasNext)
    }

    private suspend fun loadPreparedSearchPage(
        query: String,
        targetPage: Int,
    ): PreparedCatalogPageCache.PreparedPage? {
        val response = adapter.searchFilms(query, page = targetPage) ?: return null
        val mapped = mapDistinctSearchResponses(
            items = response.items,
            fromSearch = true,
            hintSink = enrichmentApi,
        )
        val hasNext = NguonCParser.hasNextPage(
            paginate = response.paginate,
            requestedPage = targetPage,
            itemCount = mapped.size,
        )
        return PreparedCatalogPageCache.PreparedPage(items = mapped, hasNext = hasNext)
    }

    protected fun normalizeSearchKey(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val sb = StringBuilder(trimmed.length)
        var prevSpace = false
        for (i in trimmed.indices) {
            val c = trimmed[i]
            if (c.isWhitespace()) {
                if (!prevSpace) sb.append(' ')
                prevSpace = true
            } else {
                sb.append(c)
                prevSpace = false
            }
        }
        return sb.toString()
    }

    open fun close() {
        pageCache.close()
    }

    override suspend fun load(url: String): LoadResponse? {
        enrichmentApi.prewarmExternalMetaBySlug(url, sourceSiteUrl = adapter.siteUrl, sourceApiBaseUrl = adapter.siteUrl)
        val detail = adapter.getFilmDetail(url)?.movie ?: return null
        val preparsed = NguonCParser.preparseDetail(detail)
        val externalMeta = enrichmentApi.fetchExternalMeta(detail, preparsed.isSeries, preparsed)
        return toLoadResponse(detail, externalMeta, preparsed)
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val payload = NguonCParser.parseLinkPayload(data) ?: return false
        val orderedSources = deduplicateSourcesPreservingPriority(
            NguonCParser.sortServerSourcesByPriority(payload.sources)
        )
        if (orderedSources.isEmpty()) return false

        if (orderedSources.size == 1) {
            val source = orderedSources[0]
            if (!streamResolver.canHandle(source)) return false
            val emittedSubUrls = HashSet<String>()
            val emittedLinkUrls = HashSet<String>()
            return try {
                streamResolver.resolveAndEmit(
                    providerName = name,
                    movieSlug = payload.movieSlug,
                    qualityHint = payload.quality,
                    source = source,
                    isCasting = isCasting,
                    subtitleCallback = { sub ->
                        if (sub.url.isNotBlank() && emittedSubUrls.add(sub.url)) {
                            subtitleCallback(sub)
                        }
                    },
                    callback = { link ->
                        if (link.url.isNotBlank() && emittedLinkUrls.add(link.url)) {
                            callback(link)
                        }
                    },
                ) && emittedLinkUrls.isNotEmpty()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logError(e)
                false
            }
        }

        data class SourceResolution(
            val succeeded: Boolean,
            val subtitles: List<SubtitleFile>,
            val links: List<ExtractorLink>,
        )

        val concurrencyGate = Semaphore(MAX_CONCURRENT_LINK_RESOLUTIONS)
        val resolutions = orderedSources.amap { source ->
            concurrencyGate.withPermit {
                if (!streamResolver.canHandle(source)) {
                    return@withPermit SourceResolution(false, emptyList(), emptyList())
                }
                val localSubs = ArrayList<SubtitleFile>(2)
                val localLinks = ArrayList<ExtractorLink>(2)
                val ok = try {
                    streamResolver.resolveAndEmit(
                        providerName = name,
                        movieSlug = payload.movieSlug,
                        qualityHint = payload.quality,
                        source = source,
                        isCasting = isCasting,
                        subtitleCallback = { synchronized(localSubs) { localSubs.add(it) } },
                        callback = { synchronized(localLinks) { localLinks.add(it) } },
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    logError(e)
                    false
                }
                SourceResolution(ok && localLinks.isNotEmpty(), localSubs, localLinks)
            }
        }

        var emittedAny = false
        val emittedSubUrls = HashSet<String>()
        val emittedLinkUrls = HashSet<String>()
        for (res in resolutions) {
            if (res.succeeded) {
                for (sub in res.subtitles) {
                    if (sub.url.isNotBlank() && emittedSubUrls.add(sub.url)) {
                        subtitleCallback(sub)
                    }
                }
                for (link in res.links) {
                    if (link.url.isNotBlank() && emittedLinkUrls.add(link.url)) {
                        emittedAny = true
                        callback(link)
                    }
                }
            }
        }

        return emittedAny
    }

    private fun deduplicateSourcesPreservingPriority(sources: List<NguonCServerSource>): List<NguonCServerSource> {
        if (sources.size <= 1) return sources
        val seenKeys = HashSet<String>(sources.size * 2)
        val unique = ArrayList<NguonCServerSource>(sources.size)
        for (src in sources) {
            val m3u8Norm = src.m3u8?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val embedNorm = src.embed?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (m3u8Norm.isEmpty() && embedNorm.isEmpty()) continue
            val key = if (m3u8Norm.isNotEmpty()) "m3u8:$m3u8Norm" else "embed:$embedNorm"
            if (seenKeys.add(key)) {
                unique.add(src)
            }
        }
        return unique
    }

    companion object {
        private const val MAX_CONCURRENT_LINK_RESOLUTIONS = 4
    }
}
