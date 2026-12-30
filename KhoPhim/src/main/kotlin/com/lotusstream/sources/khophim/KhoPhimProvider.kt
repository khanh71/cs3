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
import com.lotusstream.PreparedCatalogPageCache
import com.lotusstream.sources.khophim.KhoPhimParser.buildKhoPhimLoadResponsePrepared
import com.lotusstream.sources.khophim.KhoPhimParser.mapKhoPhimSearchResponses
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Independent Cloudstream Extension Provider for KhoPhim (`https://khophim.top` / `https://kp.streamhub.solutions/publisher`).
 */
class KhoPhimProvider(
    val api: KhoPhimApi = KhoPhimApi(),
    val resolver: KhoPhimResolver = KhoPhimResolver(siteUrl = api.siteUrl),
    val enricher: KhoPhimEnricher = KhoPhimEnricher(),
) : MainAPI() {

    val sourceId: String = KhoPhimParser.SOURCE_ID
    val displayName: String = "KhoPhim"
    val siteUrl: String = api.siteUrl
    val catalogPaths: List<Pair<String, String>> = KhoPhimParser.MANDATORY_HOME_CATALOGS

    internal val pageCache = PreparedCatalogPageCache(
        versionSupplier = api.cacheVersion::get,
    )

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
            currentItemCount = mapped.size,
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
            idHintSink = api,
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
        val cleanQuery = normalizeSearchKey(query)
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
        val cleanQuery = normalizeSearchKey(query)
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
            currentItemCount = mapped.size,
            pageKeyBuilder = { p -> "kp_search|$cleanQuery|$p" },
            pageLoader = { p -> loadPreparedSearchPage(cleanQuery, p) },
        )
        return newSearchResponseList(mapped, hasNext)
    }

    private fun normalizeSearchKey(raw: String): String {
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

    private suspend fun loadPreparedSearchPage(
        query: String,
        targetPage: Int,
    ): PreparedCatalogPageCache.PreparedPage? {
        val response = api.searchMovies(query = query, page = targetPage) ?: return null
        val mapped = mapKhoPhimSearchResponses(
            items = response.items,
            fromSearch = true,
            idHintSink = api,
        )
        val hasNext = KhoPhimParser.hasNextPage(
            response = response,
            requestedPage = targetPage,
            mappedItemCount = mapped.size,
        )
        return PreparedCatalogPageCache.PreparedPage(items = mapped, hasNext = hasNext)
    }

    override suspend fun load(url: String): LoadResponse? = coroutineScope {
        val signedIdHint = api.lookupMovieIdHint(url)
        val hintedRawId = signedIdHint?.let { kotlin.math.abs(it) }?.takeIf { it > 0L }
        val hintSaysClearlySingleMovie = signedIdHint != null && signedIdHint < 0L

        // If we know rawMovieId from the list/search item and it is NOT clearly a single movie,
        // launch GET /movies/{rawMovieId}/episodes immediately in parallel with GET /movies/{slug}
        // without firing any blind TMDB search before knowing if detail metadata is already complete.
        val earlyPreparedEpsDeferred: Deferred<List<KhoPhimParser.PreparedKhoPhimEpisode>>? =
            if (hintedRawId != null && !hintSaysClearlySingleMovie) {
                async {
                    val rawEps = api.getMovieEpisodes(hintedRawId, forceRefresh = false).orEmpty()
                    KhoPhimParser.prepareSortedEpisodes(rawEps)
                }
            } else {
                null
            }

        val detail = api.getMovieDetail(url)
        if (detail == null) {
            earlyPreparedEpsDeferred?.cancel()
            return@coroutineScope null
        }

        val rawMovieId = detail.rawMovieId ?: detail.fallbackId ?: hintedRawId
        if (rawMovieId == null) {
            earlyPreparedEpsDeferred?.cancel()
            return@coroutineScope null
        }

        val precleanedDesc = KhoPhimParser.cleanKhoPhimDescription(detail.description)

        // Fast-path for clear Phim lẻ (`movie_types` == "Phim lẻ", `has_seasons != true`, `episode_total <= 1`):
        // omit GET /movies/{raw_movie_id}/episodes in load() completely (deferring /episodes until loadLinks),
        // and derive comingSoon directly from detail.status (trailer/upcoming).
        if (KhoPhimParser.isClearlySingleMovie(detail)) {
            earlyPreparedEpsDeferred?.cancel()
            val enrichedMeta = if (KhoPhimParser.hasCompleteMovieMetadata(detail, precleanedDesc, hasPrecleanedDescription = true)) {
                null
            } else {
                enricher.fetchEnrichedMetaPrepared(
                    detail = detail,
                    preparedEpisodes = emptyList(),
                    isSeries = false,
                    skipSeasonEpisodes = true,
                )
            }
            return@coroutineScope buildKhoPhimLoadResponsePrepared(
                detail = detail,
                preparedEpisodes = emptyList(),
                isSeries = false,
                enrichedMeta = enrichedMeta,
                skipEpisodesForSingleMovie = true,
                precleanedDescription = precleanedDesc,
                hasPrecleanedDescription = true,
            )
        }

        val preparedEpsDeferred: Deferred<List<KhoPhimParser.PreparedKhoPhimEpisode>> =
            if (earlyPreparedEpsDeferred != null && hintedRawId == rawMovieId) {
                earlyPreparedEpsDeferred
            } else {
                earlyPreparedEpsDeferred?.cancel()
                async {
                    val rawEps = api.getMovieEpisodes(rawMovieId, forceRefresh = false).orEmpty()
                    KhoPhimParser.prepareSortedEpisodes(rawEps)
                }
            }

        val scheduleHasEpisodeTitles = KhoPhimParser.hasSpecificScheduleEpisodeTitles(detail)
        val detailHasCompleteMeta = KhoPhimParser.hasCompleteMovieMetadata(detail, precleanedDesc, hasPrecleanedDescription = true)

        // When detail already has full movie/show metadata AND schedule.episodes already carries specific
        // episode titles (or the item turns out to be a single movie), skip TMDB/Cinemeta calls completely.
        if (detailHasCompleteMeta && scheduleHasEpisodeTitles) {
            val preparedEpisodes = preparedEpsDeferred.await()
            val finalIsSeries = KhoPhimParser.classifyDetailIsSeriesPrepared(detail, preparedEpisodes)
            return@coroutineScope buildKhoPhimLoadResponsePrepared(
                detail = detail,
                preparedEpisodes = preparedEpisodes,
                isSeries = finalIsSeries,
                enrichedMeta = null,
                precleanedDescription = precleanedDesc,
                hasPrecleanedDescription = true,
            )
        }

        val preliminaryIsSeries = KhoPhimParser.classifyDetailIsSeries(detail, emptyList())
        if (!preliminaryIsSeries && detailHasCompleteMeta) {
            val preparedEpisodes = preparedEpsDeferred.await()
            val finalIsSeries = KhoPhimParser.classifyDetailIsSeriesPrepared(detail, preparedEpisodes)
            val enrichedMeta = if (finalIsSeries && !scheduleHasEpisodeTitles) {
                enricher.fetchEnrichedMetaPrepared(
                    detail = detail,
                    preparedEpisodes = preparedEpisodes,
                    isSeries = true,
                    skipSeasonEpisodes = false,
                )
            } else {
                null
            }
            return@coroutineScope buildKhoPhimLoadResponsePrepared(
                detail = detail,
                preparedEpisodes = preparedEpisodes,
                isSeries = finalIsSeries,
                enrichedMeta = enrichedMeta,
                precleanedDescription = precleanedDesc,
                hasPrecleanedDescription = true,
            )
        }

        val enrichDeferred = async {
            enricher.fetchEnrichedMetaConcurrent(
                detail = detail,
                preliminaryIsSeries = preliminaryIsSeries,
                preparedEpisodesDeferred = preparedEpsDeferred,
                skipSeasonEpisodes = scheduleHasEpisodeTitles,
            )
        }
        val preparedEpisodes = preparedEpsDeferred.await()
        val (finalIsSeries, enrichedMeta) = enrichDeferred.await()

        buildKhoPhimLoadResponsePrepared(
            detail = detail,
            preparedEpisodes = preparedEpisodes,
            isSeries = finalIsSeries,
            enrichedMeta = enrichedMeta,
            precleanedDescription = precleanedDesc,
            hasPrecleanedDescription = true,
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

    fun close() {
        pageCache.close()
        enricher.close()
        resolver.close()
        api.close()
    }
}
