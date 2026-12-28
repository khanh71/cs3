package com.lotusstream.sources.khophim

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lotusstream.FilmDetailResponse
import com.lotusstream.FilmListResponse
import com.lotusstream.LocalHlsProxy
import com.lotusstream.PreparedCatalogPageCache
import com.lotusstream.adapter.FilmSourceAdapter
import com.lotusstream.sources.khophim.KhoPhimParser.buildKhoPhimLoadResponsePrepared
import com.lotusstream.sources.khophim.KhoPhimParser.mapKhoPhimSearchResponses
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Independent Cloudstream Extension Provider for KhoPhim (`https://khophim.top` / `https://kp.streamhub.solutions/publisher`).
 *
 * Implements [FilmSourceAdapter] solely to register its `siteUrl` (`https://khophim.top`) with
 * [LocalHlsProxy] for `/poster` badge `Referer` resolution — completely independent of `NguonC`,
 * `KKPhim`, and `VSMOV`.
 */
class KhoPhimProvider(
    val api: KhoPhimApi = KhoPhimApi(),
    val resolver: KhoPhimResolver = KhoPhimResolver(siteUrl = api.siteUrl),
    val enricher: KhoPhimEnricher = KhoPhimEnricher(),
) : MainAPI(), FilmSourceAdapter {

    override val sourceId: String = KhoPhimParser.SOURCE_ID
    override val displayName: String = "KhoPhim"
    override val siteUrl: String = api.siteUrl
    override val catalogPaths: List<Pair<String, String>> = KhoPhimParser.MANDATORY_HOME_CATALOGS

    internal val pageCache = PreparedCatalogPageCache(
        versionSupplier = api.cacheVersion::get,
    )

    override fun cacheVersion(): Int = api.cacheVersion.get()

    init {
        LocalHlsProxy.registerAdapter(this)
    }

    override var mainUrl: String = api.siteUrl
    override var name: String = displayName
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

    override val mainPage = mainPageOf(*catalogPaths.toTypedArray())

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
        val prepared = pageCache.getOrLoad("kp_cat|$cleanCatalog|$safePage", ttl) {
            loadPreparedCatalogPage(request.data, request.name, safePage)
        }
        val mapped = prepared?.items.orEmpty()
        val hasNext = prepared?.hasNext ?: false

        pageCache.scheduleAdaptivePrefetch(
            streamNamespace = "kp_cat|$cleanCatalog",
            currentPage = safePage,
            hasNext = hasNext,
            ttlMs = PreparedCatalogPageCache.SCROLL_PAGE_TTL_MS,
            pageKeyBuilder = { p -> "kp_cat|$cleanCatalog|$p" },
            pageLoader = { p -> loadPreparedCatalogPage(request.data, request.name, p) },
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
        expectedTitle: String,
        targetPage: Int,
    ): PreparedCatalogPageCache.PreparedPage? {
        val response = api.getCatalogByPath(
            catalogPath = catalogPath,
            page = targetPage,
            expectedCategoryTitle = expectedTitle,
        ) ?: return null
        val mapped = mapKhoPhimSearchResponses(
            items = response.items,
            fromSearch = false,
            catalogPath = catalogPath,
            hintSink = enricher,
        )
        val hasNext = KhoPhimParser.hasNextPage(
            response = response,
            requestedPage = targetPage,
            mappedItemCount = mapped.size,
        )
        return PreparedCatalogPageCache.PreparedPage(items = mapped, hasNext = hasNext)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        return search(query)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return emptyList()
        val prepared = pageCache.getOrLoad(
            cacheKey = "kp_search|$cleanQuery|1",
            ttlMs = PreparedCatalogPageCache.SEARCH_PAGE_TTL_MS,
        ) {
            loadPreparedSearchPage(cleanQuery, 1)
        }
        return prepared?.items.orEmpty()
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return newSearchResponseList(emptyList(), false)
        val safePage = page.coerceAtLeast(1)
        val prepared = pageCache.getOrLoad(
            cacheKey = "kp_search|$cleanQuery|$safePage",
            ttlMs = PreparedCatalogPageCache.SEARCH_PAGE_TTL_MS,
        ) {
            loadPreparedSearchPage(cleanQuery, safePage)
        }
        val mapped = prepared?.items.orEmpty()
        val hasNext = prepared?.hasNext ?: false

        pageCache.scheduleAdaptivePrefetch(
            streamNamespace = "kp_search|$cleanQuery",
            currentPage = safePage,
            hasNext = hasNext,
            ttlMs = PreparedCatalogPageCache.SEARCH_PAGE_TTL_MS,
            pageKeyBuilder = { p -> "kp_search|$cleanQuery|$p" },
            pageLoader = { p -> loadPreparedSearchPage(cleanQuery, p) },
        )
        return newSearchResponseList(mapped, hasNext)
    }

    private suspend fun loadPreparedSearchPage(
        query: String,
        targetPage: Int,
    ): PreparedCatalogPageCache.PreparedPage? {
        val response = api.searchMovies(query = query, page = targetPage) ?: return null
        val mapped = mapKhoPhimSearchResponses(
            items = response.items,
            fromSearch = true,
            hintSink = enricher,
        )
        val hasNext = KhoPhimParser.hasNextPage(
            response = response,
            requestedPage = targetPage,
            mappedItemCount = mapped.size,
        )
        return PreparedCatalogPageCache.PreparedPage(items = mapped, hasNext = hasNext)
    }

    override suspend fun load(url: String): LoadResponse? {
        enricher.prewarmFromListHint(url)
        val detail = api.getMovieDetail(url) ?: return null
        val rawMovieId = detail.rawMovieId ?: detail.fallbackId ?: return null

        val preliminaryIsSeries = KhoPhimParser.classifyDetailIsSeries(detail, emptyList())

        // Fast-path for Phim lẻ: when KhoPhim's detail endpoint already provides vote_average, actors,
        // backdrop_url, description, and duration, skip KhoPhimEnricher completely (zero TMDB/Cinemeta HTTP calls).
        if (!preliminaryIsSeries && KhoPhimParser.hasCompleteMovieMetadata(detail)) {
            val rawEps = api.getMovieEpisodes(rawMovieId, forceRefresh = false).orEmpty()
            val preparedEpisodes = KhoPhimParser.prepareSortedEpisodes(rawEps)
            val finalIsSeries = KhoPhimParser.classifyDetailIsSeriesPrepared(detail, preparedEpisodes)
            val enrichedMeta = if (finalIsSeries) {
                enricher.fetchEnrichedMetaPrepared(detail, preparedEpisodes, isSeries = true)
            } else {
                null
            }
            return buildKhoPhimLoadResponsePrepared(
                detail = detail,
                preparedEpisodes = preparedEpisodes,
                isSeries = finalIsSeries,
                enrichedMeta = enrichedMeta,
            )
        }

        // Run KhoPhim `/episodes` AND external TMDB/Cinemeta enrichment concurrently,
        // preparing and sorting episode specs once across the entire load() pipeline.
        val (preparedEpisodes, finalPair) = coroutineScope {
            val preparedEpsDeferred = async {
                val rawEps = api.getMovieEpisodes(rawMovieId, forceRefresh = false).orEmpty()
                KhoPhimParser.prepareSortedEpisodes(rawEps)
            }
            val enrichDeferred = async {
                enricher.fetchEnrichedMetaConcurrent(
                    detail = detail,
                    preliminaryIsSeries = preliminaryIsSeries,
                    preparedEpisodesDeferred = preparedEpsDeferred,
                )
            }
            preparedEpsDeferred.await() to enrichDeferred.await()
        }

        val (finalIsSeries, enrichedMeta) = finalPair
        return buildKhoPhimLoadResponsePrepared(
            detail = detail,
            preparedEpisodes = preparedEpisodes,
            isSeries = finalIsSeries,
            enrichedMeta = enrichedMeta,
        )
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (data.isBlank()) return false

        return try {
            val payload = KhoPhimParser.parseLinkPayload(data)
            if (payload != null) {
                return resolver.resolvePayloadAndEmit(
                    providerName = name,
                    api = api,
                    payload = payload,
                    isCasting = isCasting,
                    subtitleCallback = subtitleCallback,
                    callback = callback,
                )
            }

            if (data.startsWith("http://", ignoreCase = true) || data.startsWith("https://", ignoreCase = true)) {
                return resolver.resolveSingleEmbedOrDirectUrl(
                    providerName = name,
                    serverLabel = "Phụ Đề",
                    embedUrl = data.trim(),
                    playUrl = null,
                    qualityHint = null,
                    isCasting = isCasting,
                    subtitleCallback = subtitleCallback,
                    callback = callback,
                )
            }
            false
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val safe = KhoPhimConfig.redactSecrets(e.message)
            logError(RuntimeException("${e.javaClass.simpleName}: $safe"))
            false
        }
    }

    override suspend fun getFilmsByCatalog(endpointPath: String, page: Int): FilmListResponse? = null
    override suspend fun searchFilms(keyword: String, page: Int): FilmListResponse? = null
    override suspend fun getFilmDetail(slugOrUrl: String): FilmDetailResponse? = null
    override fun getCachedFilmDetail(slugOrUrl: String): FilmDetailResponse? = null

    override fun close() {
        pageCache.close()
        enricher.close()
        resolver.close()
        api.close()
    }
}
