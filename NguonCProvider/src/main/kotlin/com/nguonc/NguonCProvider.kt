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
import java.util.Calendar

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

    private val currentYear: Int = Calendar.getInstance().get(Calendar.YEAR).coerceAtLeast(2025)

    override val mainPage = mainPageOf(
        // 1. Latest & Core Catalogs (/films/phim-moi-cap-nhat & /films/danh-sach/{slug})
        "films/phim-moi-cap-nhat" to "Phim mới cập nhật",
        "films/danh-sach/phim-bo" to "Phim bộ",
        "films/danh-sach/phim-le" to "Phim lẻ",
        "films/the-loai/hoat-hinh" to "Hoạt hình",
        "films/danh-sach/tv-shows" to "TV Shows",
        // 2. Audio / Subtitle Tracks (/films/ngon-ngu/{slug})
        "films/ngon-ngu/thuyet-minh" to "Phim Thuyết minh",
        "films/ngon-ngu/long-tieng" to "Phim Lồng tiếng",
        "films/ngon-ngu/vietsub" to "Phim Vietsub",
        // 3. Popular Genres (/films/the-loai/{slug})
        "films/the-loai/hanh-dong" to "Hành Động",
        "films/the-loai/co-trang" to "Cổ Trang",
        "films/the-loai/tinh-cam" to "Tình Cảm",
        "films/the-loai/kinh-di" to "Kinh Dị",
        "films/the-loai/khoa-hoc-vien-tuong" to "Khoa Học Viễn Tưởng",
        "films/the-loai/hinh-su" to "Hình Sự",
        "films/the-loai/phim-hai" to "Phim Hài",
        "films/the-loai/tam-ly" to "Tâm Lý",
        // 4. Countries (/films/quoc-gia/{slug})
        "films/quoc-gia/han-quoc" to "Phim Hàn Quốc",
        "films/quoc-gia/trung-quoc" to "Phim Trung Quốc",
        "films/quoc-gia/my" to "Phim Âu Mỹ",
        "films/quoc-gia/nhat-ban" to "Phim Nhật Bản",
        "films/quoc-gia/viet-nam" to "Phim Việt Nam",
        "films/quoc-gia/thai-lan" to "Phim Thái Lan",
        // 5. Release Year (/films/nam-phat-hanh/{year})
        "films/nam-phat-hanh/$currentYear" to "Phim Năm $currentYear",
        "films/nam-phat-hanh/${currentYear - 1}" to "Phim Năm ${currentYear - 1}",
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest,
    ): HomePageResponse {
        val safePage = page.coerceAtLeast(1)
        val response = api.getFilmsByEndpointPath(request.data, safePage)
        val rawItems = response?.items.orEmpty()
        val mapped = rawItems
            .distinctBy { it.slug }
            .mapNotNull { toSearchResponse(it, fromSearch = false) }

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

    override suspend fun quickSearch(query: String): List<SearchResponse> {
        return search(query)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val response = api.searchFilms(query, page = 1) ?: return emptyList()
        return response.items.orEmpty()
            .distinctBy { it.slug }
            .mapNotNull { toSearchResponse(it, fromSearch = true) }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val safePage = page.coerceAtLeast(1)
        val response = api.searchFilms(query, page = safePage)
        val mapped = response?.items.orEmpty()
            .distinctBy { it.slug }
            .mapNotNull { toSearchResponse(it, fromSearch = true) }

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
        val sources = payload.sources
        if (sources.isEmpty()) return false

        // Resolve all servers for the chosen episode concurrently (e.g. Vietsub #1 + Thuyết minh #1 + Lồng Tiếng #1)
        // Each server runs isolated so one broken mirror never breaks playback on healthy mirrors.
        val results = coroutineScope {
            sources.map { source ->
                async {
                    try {
                        resolver.resolveSourceAndEmit(
                            providerName = name,
                            movieSlug = payload.movieSlug,
                            qualityHint = payload.quality,
                            source = source,
                            subtitleCallback = subtitleCallback,
                            callback = callback,
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        false
                    }
                }
            }.awaitAll()
        }

        return results.any { it }
    }
}
