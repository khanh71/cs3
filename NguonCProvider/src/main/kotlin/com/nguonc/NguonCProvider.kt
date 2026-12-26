package com.nguonc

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
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.nguonc.NguonCParser.toLoadResponse
import com.nguonc.NguonCParser.toSearchResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Direct Cloudstream Provider for Nguồn C (https://phim.nguonc.com).
 *
 * Uses the official Nguồn C JSON API (`https://phim.nguonc.com/api`) across all 8 documented
 * endpoint families:
 * - `/films/phim-moi-cap-nhat`
 * - `/films/danh-sach/{slug}`
 * - `/films/the-loai/{slug}`
 * - `/films/quoc-gia/{slug}`
 * - `/films/nam-phat-hanh/{year}`
 * - `/films/ngon-ngu/{slug}`
 * - `/films/search?keyword={keyword}&page={page}`
 * - `/film/{slug}`
 */
class NguonCProvider(
    internal val api: NguonCApi = NguonCApi(),
    internal val resolver: NguonCResolver = NguonCResolver(),
) : MainAPI() {

    override var mainUrl: String = NguonCApi.DEFAULT_SITE_URL
    override var name: String = "Nguồn C"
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

    override val mainPage = mainPageOf(
        "films/danh-sach/phim-le" to "Phim lẻ",
        "films/danh-sach/phim-bo" to "Phim bộ",
        "films/danh-sach/tv-shows" to "TV Shows",
        "films/danh-sach/hoat-hinh" to "Hoạt hình",
        "films/quoc-gia/viet-nam" to "Phim Việt Nam",
        "films/quoc-gia/trung-quoc" to "Phim Trung Quốc",
        "films/quoc-gia/han-quoc" to "Phim Hàn Quốc",
        "films/quoc-gia/my" to "Phim Âu Mỹ",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest,
    ): HomePageResponse {
        val safePage = page.coerceAtLeast(1)
        val response = api.getFilmsByEndpointPath(request.data, safePage)
        val mapped = mapItems(response?.items.orEmpty(), fromSearch = false, catalogPath = request.data)

        val hasNext = NguonCParser.hasNextPage(
            paginate = response?.paginate,
            requestedPage = safePage,
            itemCount = mapped.size,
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

    /** Maps items concurrently, enriching each with real per-server detail (cached, 5s cap) for dub/sub badges. */
    private suspend fun mapItems(
        items: List<NguonCFilmItem>,
        fromSearch: Boolean,
        catalogPath: String?,
    ): List<SearchResponse> = coroutineScope {
        items.distinctBy { it.slug }.map { item ->
            async {
                val detail = item.slug?.let { s ->
                    runCatching { withTimeoutOrNull(5_000L) { api.getFilmDetail(s)?.movie } }.getOrNull()
                }
                this@NguonCProvider.toSearchResponse(item, fromSearch, catalogPath, detail)
            }
        }.awaitAll().filterNotNull()
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        return search(query)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val response = api.searchFilms(query, page = 1) ?: return emptyList()
        return mapItems(response.items.orEmpty(), fromSearch = true, catalogPath = null)
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val safePage = page.coerceAtLeast(1)
        val response = api.searchFilms(query, page = safePage)
        val mapped = mapItems(response?.items.orEmpty(), fromSearch = true, catalogPath = null)

        val hasNext = NguonCParser.hasNextPage(
            paginate = response?.paginate,
            requestedPage = safePage,
            itemCount = mapped.size,
        )
        return newSearchResponseList(mapped, hasNext)
    }

    override suspend fun load(url: String): LoadResponse? {
        val detail = api.getFilmDetail(url)?.movie ?: return null
        return toLoadResponse(detail)
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val payload = NguonCParser.parseLinkPayload(data) ?: return false
        val orderedSources = NguonCParser.sortServerSourcesByPriority(payload.sources)
        if (orderedSources.isEmpty()) return false

        data class SourceResolution(
            val succeeded: Boolean,
            val subtitles: List<SubtitleFile>,
            val links: List<ExtractorLink>,
        )

        // Resolve all servers concurrently, then emit in deterministic priority order:
        // Lồng tiếng -> Thuyết minh -> Phụ đề (Vietsub) -> other servers.
        // Each server runs isolated so one broken mirror never breaks playback on healthy mirrors.
        val resolutions = coroutineScope {
            orderedSources.map { source ->
                async {
                    val localSubs = mutableListOf<SubtitleFile>()
                    val localLinks = mutableListOf<ExtractorLink>()
                    val ok = try {
                        resolver.resolveSourceAndEmit(
                            providerName = name,
                            movieSlug = payload.movieSlug,
                            qualityHint = payload.quality,
                            source = source,
                            subtitleCallback = { synchronized(localSubs) { localSubs.add(it) } },
                            callback = { synchronized(localLinks) { localLinks.add(it) } },
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        false
                    }
                    SourceResolution(ok && localLinks.isNotEmpty(), localSubs, localLinks)
                }
            }.awaitAll()
        }

        var emittedAny = false
        for (res in resolutions) {
            if (res.succeeded) {
                emittedAny = true
                res.subtitles.forEach(subtitleCallback)
                res.links.forEach(callback)
            }
        }

        return emittedAny
    }
}
