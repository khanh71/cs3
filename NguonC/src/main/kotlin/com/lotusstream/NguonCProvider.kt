package com.lotusstream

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
import com.lotusstream.NguonCParser.mapDistinctSearchResponses
import com.lotusstream.NguonCParser.toLoadResponse
import kotlinx.coroutines.CancellationException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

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

    internal val pageCache = PreparedCatalogPageCache(
        versionSupplier = api.cacheVersion::get,
    )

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
            currentItemCount = mapped.size,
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
        val response = api.getFilmsByEndpointPath(catalogPath, targetPage, recordHints = true) ?: return null
        val mapped = mapDistinctSearchResponses(
            items = response.items,
            fromSearch = false,
            catalogPath = catalogPath,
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
            currentItemCount = mapped.size,
            pageKeyBuilder = { p -> "search|$normQuery|$p" },
            pageLoader = { p -> loadPreparedSearchPage(normQuery, p) },
        )
        return newSearchResponseList(mapped, hasNext)
    }

    private suspend fun loadPreparedSearchPage(
        query: String,
        targetPage: Int,
    ): PreparedCatalogPageCache.PreparedPage? {
        val response = api.searchFilms(query, page = targetPage, recordHints = true) ?: return null
        val mapped = mapDistinctSearchResponses(
            items = response.items,
            fromSearch = true,
        )
        val hasNext = NguonCParser.hasNextPage(
            paginate = response.paginate,
            requestedPage = targetPage,
            itemCount = mapped.size,
        )
        return PreparedCatalogPageCache.PreparedPage(items = mapped, hasNext = hasNext)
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

    fun close() {
        pageCache.close()
    }

    override suspend fun load(url: String): LoadResponse? {
        val cachedBundle = api.getCachedFilmDetailBundle(url)
        val prewarmHandle = if (cachedBundle == null) {
            api.prewarmExternalMetaBySlug(url)
        } else {
            null
        }
        val bundle = cachedBundle ?: api.getFilmDetailBundle(url)
        if (bundle == null) {
            prewarmHandle?.cancel()
            return null
        }
        val detail = bundle.detailResponse.movie
        if (detail == null) {
            prewarmHandle?.cancel()
            return null
        }
        val refs = bundle.externalRefs
        val preparsed = NguonCParser.preparseDetail(detail, tmdbTypeHint = refs.tmdbType)
        if (prewarmHandle != null) {
            val mismatched = (preparsed.isSeries && prewarmHandle.kind == NguonCApi.PrewarmKind.FULL_MOVIE_BUNDLE) ||
                (!preparsed.isSeries && prewarmHandle.kind == NguonCApi.PrewarmKind.FULL_SERIES_BUNDLE)
            if (mismatched) {
                prewarmHandle.cancel()
            }
        }
        val externalMeta = api.fetchExternalMeta(detail, preparsed.isSeries, preparsed, refs)
        return toLoadResponse(
            detail = detail,
            externalMeta = externalMeta,
            preparsed = preparsed,
            tmdbId = refs.tmdbId,
            imdbId = refs.imdbId,
        )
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

        val emitLock = Any()
        val emittedSubUrls = HashSet<String>()
        val emittedLinkUrls = HashSet<String>()
        val emittedAny = AtomicBoolean(false)

        val immediateSubtitleCallback: (SubtitleFile) -> Unit = { sub ->
            if (sub.url.isNotBlank()) {
                val shouldEmit = synchronized(emitLock) { emittedSubUrls.add(sub.url) }
                if (shouldEmit) {
                    subtitleCallback(sub)
                }
            }
        }
        val immediateLinkCallback: (ExtractorLink) -> Unit = { link ->
            if (link.url.isNotBlank()) {
                val shouldEmit = synchronized(emitLock) { emittedLinkUrls.add(link.url) }
                if (shouldEmit) {
                    emittedAny.set(true)
                    callback(link)
                }
            }
        }

        // Decode only the highest-priority / selected source first and emit immediately upon resolution;
        // lazily fall back to secondary/backup servers only if the primary source fails to yield a playable link.
        // For multi-audio single movies (`!isCasting`), any remaining distinct audio tracks (`Lồng Tiếng` /
        // `Thuyết Minh` / `Phụ Đề`) are exposed via zero-HTTP lazy loopback links so ExoPlayer can switch audio.
        for ((idx, source) in orderedSources.withIndex()) {
            try {
                val ok = resolver.resolveSourceAndEmit(
                    providerName = name,
                    movieSlug = payload.movieSlug,
                    qualityHint = payload.quality,
                    source = source,
                    isCasting = isCasting,
                    subtitleCallback = immediateSubtitleCallback,
                    callback = immediateLinkCallback,
                )
                if (ok && emittedAny.get()) {
                    if (!isCasting && idx + 1 < orderedSources.size) {
                        val primaryKind = NguonCParser.classifyServerKind(source.serverName)
                        val secondaryGroups = LinkedHashMap<NguonCParser.AudioServerKind, ArrayList<FilmServerSource>>(4)
                        for (nextIdx in (idx + 1) until orderedSources.size) {
                            val altSource = orderedSources[nextIdx]
                            val altKind = NguonCParser.classifyServerKind(altSource.serverName)
                            if (altKind != primaryKind && altKind != NguonCParser.AudioServerKind.TRAILER) {
                                secondaryGroups.getOrPut(altKind) { ArrayList(2) }.add(altSource)
                            }
                        }
                        for ((_, candidates) in secondaryGroups) {
                            resolver.emitLazyAudioSourcesIfEligible(
                                providerName = name,
                                movieSlug = payload.movieSlug,
                                qualityHint = payload.quality,
                                sources = candidates,
                                callback = immediateLinkCallback,
                            )
                        }
                    }
                    return true
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logError(e)
                if (emittedAny.get()) return true
            }
        }

        return emittedAny.get()
    }

    private fun deduplicateSourcesPreservingPriority(sources: List<FilmServerSource>): List<FilmServerSource> {
        if (sources.size <= 1) return sources
        val seenKeys = HashSet<String>(sources.size * 2)
        val unique = ArrayList<FilmServerSource>(sources.size)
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
}
