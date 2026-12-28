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
import com.lotusstream.LocalHlsProxy
import com.lotusstream.NguonCDetailResponse
import com.lotusstream.NguonCListResponse
import com.lotusstream.adapter.FilmSourceAdapter
import com.lotusstream.sources.khophim.KhoPhimParser.buildKhoPhimLoadResponse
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
        val response = api.getCatalogByPath(
            catalogPath = request.data,
            page = safePage,
            expectedCategoryTitle = request.name,
        )
        val mapped = mapKhoPhimSearchResponses(
            items = response?.items,
            fromSearch = false,
            catalogPath = request.data,
        )

        val hasNext = KhoPhimParser.hasNextPage(
            response = response,
            requestedPage = safePage,
            mappedItemCount = mapped.size,
        )
        if (hasNext && safePage >= 2) {
            api.prefetchCatalogPage(request.data, safePage + 1, request.name)
        }

        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = mapped,
                isHorizontalImages = false,
            ),
            hasNext = hasNext,
        )
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        return search(query)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val response = api.searchMovies(query = query, page = 1) ?: return emptyList()
        return mapKhoPhimSearchResponses(
            items = response.items,
            fromSearch = true,
        )
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        val safePage = page.coerceAtLeast(1)
        val response = api.searchMovies(query = query, page = safePage)
        val mapped = mapKhoPhimSearchResponses(
            items = response?.items,
            fromSearch = true,
        )
        val hasNext = KhoPhimParser.hasNextPage(
            response = response,
            requestedPage = safePage,
            mappedItemCount = mapped.size,
        )
        if (hasNext && safePage >= 2) {
            api.prefetchSearchPage(query, safePage + 1)
        }
        return newSearchResponseList(mapped, hasNext)
    }

    override suspend fun load(url: String): LoadResponse? {
        val detail = api.getMovieDetail(url) ?: return null
        val rawMovieId = detail.rawMovieId ?: detail.fallbackId ?: return null

        // Fetch KhoPhim episodes and external TMDB/Cinemeta metadata concurrently for minimal load() latency
        val preliminaryIsSeries = KhoPhimParser.classifyDetailIsSeries(detail, emptyList())
        val (episodes, initialEnriched) = coroutineScope {
            val epsDeferred = async { api.getMovieEpisodes(rawMovieId, forceRefresh = false).orEmpty() }
            val enrichDeferred = async {
                if (preliminaryIsSeries) null else enricher.fetchEnrichedMeta(detail, emptyList(), isSeries = false)
            }
            epsDeferred.await() to enrichDeferred.await()
        }

        val sortedEpisodes = KhoPhimParser.sortEpisodesDeterministically(episodes)
        val finalIsSeries = KhoPhimParser.classifyDetailIsSeries(detail, sortedEpisodes)
        val enrichedMeta = if (!finalIsSeries && initialEnriched != null) {
            initialEnriched
        } else {
            enricher.fetchEnrichedMeta(detail, sortedEpisodes, isSeries = finalIsSeries)
        }

        return buildKhoPhimLoadResponse(detail, sortedEpisodes, enrichedMeta)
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

    override suspend fun getFilmsByCatalog(endpointPath: String, page: Int): NguonCListResponse? = null
    override suspend fun searchFilms(keyword: String, page: Int): NguonCListResponse? = null
    override suspend fun getFilmDetail(slugOrUrl: String): NguonCDetailResponse? = null
    override fun getCachedFilmDetail(slugOrUrl: String): NguonCDetailResponse? = null

    override fun close() {
        enricher.close()
        resolver.close()
        api.close()
    }
}
