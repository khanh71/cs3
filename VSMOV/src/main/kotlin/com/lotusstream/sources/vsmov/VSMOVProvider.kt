package com.lotusstream.sources.vsmov

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SeasonData
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lotusstream.LocalHlsProxy
import com.lotusstream.NguonCApi
import com.lotusstream.NguonCFilmItem
import com.lotusstream.NguonCMovieDetail
import com.lotusstream.NguonCParser
import com.lotusstream.NguonCServerSource
import com.lotusstream.PreparedCatalogPageCache
import com.lotusstream.adapter.AdapterBackedProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.Locale

/**
 * Independent Cloudstream Provider for VSMOV (`https://vsmov.com` / `https://vsmov.com/api`).
 *
 * Key VSMOV-specific guarantees on top of [AdapterBackedProvider]:
 * 1. Compact List Poster Honesty:
 *    - VSMOV list/search endpoints return compact film cards without `lang` or `episode_current`.
 *    - Avoids rendering false `"Trailer"` badges when badge fields are omitted by the list API, while
 *      still routing cards through [LocalHlsProxy.buildPosterUrl] whenever real `language`/`currentEpisode`
 *      status fields exist.
 * 2. True [com.lagradost.cloudstream3.MovieLoadResponse] for Phim lẻ:
 *    - Every single-feature movie (`!isSeries`) maps strictly to `MovieLoadResponse` (zero fake episodes),
 *      even when VSMOV provides multiple servers (e.g. `"4K"` + `"Vietsub #1"`). All servers and external
 *      subtitles are resolved in `loadLinks()` for seamless in-player switching.
 * 3. Cross-Server Subtitle Continuity for Phim bộ (`TvSeriesLoadResponse`):
 *    - Exposes sorted episodes per server tab (`SeasonData`) while also bundling sibling servers for the
 *      same canonical episode into [VSMOVLinkPayload] (`preserveLeadingSource = true`).
 *    - Clicking a specific server tab plays that server first while still resolving external `.vtt`/`.srt`
 *      subtitles from sibling Vietsub servers so switching servers never loses subtitles.
 */
class VSMOVProvider(
    val vsmovAdapter: VSMOVAdapter = VSMOVAdapter(),
    val vsmovResolver: VSMOVStreamResolver = VSMOVStreamResolver(siteUrl = vsmovAdapter.siteUrl),
    enrichmentApi: NguonCApi = NguonCApi(),
) : AdapterBackedProvider(
    adapter = vsmovAdapter,
    streamResolver = vsmovResolver,
    enrichmentApi = enrichmentApi,
) {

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
        val prepared = pageCache.getOrLoad("vsmov_cat|$cleanCatalog|$safePage", ttl) {
            loadPreparedVsmovCatalogPage(request.data, safePage)
        }
        val mapped = prepared?.items.orEmpty()
        val hasNext = prepared?.hasNext ?: false

        pageCache.scheduleAdaptivePrefetch(
            streamNamespace = "vsmov_cat|$cleanCatalog",
            currentPage = safePage,
            hasNext = hasNext,
            ttlMs = PreparedCatalogPageCache.SCROLL_PAGE_TTL_MS,
            pageKeyBuilder = { p -> "vsmov_cat|$cleanCatalog|$p" },
            pageLoader = { p -> loadPreparedVsmovCatalogPage(request.data, p) },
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

    private suspend fun loadPreparedVsmovCatalogPage(
        catalogPath: String,
        targetPage: Int,
    ): PreparedCatalogPageCache.PreparedPage? {
        val response = vsmovAdapter.getFilmsByCatalog(catalogPath, targetPage) ?: return null
        val mapped = mapVsmovSearchResponses(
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

    override suspend fun search(query: String): List<SearchResponse> {
        val normQuery = normalizeSearchKey(query)
        if (normQuery.isEmpty()) return emptyList()
        val prepared = pageCache.getOrLoad(
            cacheKey = "vsmov_search|$normQuery|1",
            ttlMs = PreparedCatalogPageCache.SEARCH_PAGE_TTL_MS,
        ) {
            loadPreparedVsmovSearchPage(normQuery, 1)
        }
        return prepared?.items.orEmpty()
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val normQuery = normalizeSearchKey(query)
        if (normQuery.isEmpty()) return newSearchResponseList(emptyList(), false)
        val safePage = page.coerceAtLeast(1)
        val prepared = pageCache.getOrLoad(
            cacheKey = "vsmov_search|$normQuery|$safePage",
            ttlMs = PreparedCatalogPageCache.SEARCH_PAGE_TTL_MS,
        ) {
            loadPreparedVsmovSearchPage(normQuery, safePage)
        }
        val mapped = prepared?.items.orEmpty()
        val hasNext = prepared?.hasNext ?: false

        pageCache.scheduleAdaptivePrefetch(
            streamNamespace = "vsmov_search|$normQuery",
            currentPage = safePage,
            hasNext = hasNext,
            ttlMs = PreparedCatalogPageCache.SEARCH_PAGE_TTL_MS,
            pageKeyBuilder = { p -> "vsmov_search|$normQuery|$p" },
            pageLoader = { p -> loadPreparedVsmovSearchPage(normQuery, p) },
        )
        return newSearchResponseList(mapped, hasNext)
    }

    private suspend fun loadPreparedVsmovSearchPage(
        query: String,
        targetPage: Int,
    ): PreparedCatalogPageCache.PreparedPage? {
        val response = vsmovAdapter.searchFilms(query, page = targetPage) ?: return null
        val mapped = mapVsmovSearchResponses(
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

    override suspend fun load(url: String): LoadResponse? {
        enrichmentApi.prewarmExternalMetaBySlug(
            url,
            sourceSiteUrl = vsmovAdapter.siteUrl,
            sourceApiBaseUrl = vsmovAdapter.apiBaseUrl,
        )
        val bundle = vsmovAdapter.getFilmDetailBundle(url) ?: return null
        val detail = bundle.detailResponse.movie ?: return null
        val preparsed = NguonCParser.preparseDetail(detail)
        val externalMeta = enrichmentApi.fetchExternalMeta(detail, preparsed.isSeries, preparsed)
        return buildVsmovLoadResponse(detail, bundle, externalMeta, preparsed)
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val payload = parseVsmovLinkPayload(data) ?: return false
        val orderedSources = orderAndDeduplicateVsmovSources(
            sources = payload.sources,
            preserveLeadingSource = payload.preserveLeadingSource,
        )
        if (orderedSources.isEmpty()) return false

        if (orderedSources.size == 1) {
            val source = orderedSources[0]
            if (!vsmovResolver.canHandle(source)) return false
            val collectedSubs = ArrayList<SubtitleFile>(4)
            val emittedLinkUrls = HashSet<String>()
            val ok = try {
                vsmovResolver.resolveVsmovSourceAndEmit(
                    providerName = name,
                    movieSlug = payload.movieSlug,
                    qualityHint = payload.quality,
                    source = source,
                    isCasting = isCasting,
                    subtitleCallback = { sub ->
                        if (sub.url.isNotBlank()) collectedSubs.add(sub)
                    },
                    callback = { link ->
                        if (link.url.isNotBlank() && emittedLinkUrls.add(link.url)) {
                            callback(link)
                        }
                    },
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logError(e)
                false
            }
            if (ok && emittedLinkUrls.isNotEmpty()) {
                emitPrioritizedDistinctSubtitles(collectedSubs, subtitleCallback)
                return true
            }
            return false
        }

        data class SourceResolution(
            val succeeded: Boolean,
            val subtitles: List<SubtitleFile>,
            val links: List<ExtractorLink>,
        )

        val concurrencyGate = Semaphore(MAX_CONCURRENT_RESOLUTIONS)
        val resolutions = orderedSources.amap { source ->
            concurrencyGate.withPermit {
                if (!vsmovResolver.canHandle(source)) {
                    return@withPermit SourceResolution(false, emptyList(), emptyList())
                }
                val localSubs = ArrayList<SubtitleFile>(4)
                val localLinks = ArrayList<ExtractorLink>(2)
                val ok = try {
                    vsmovResolver.resolveVsmovSourceAndEmit(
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
                SourceResolution(
                    succeeded = ok && localLinks.isNotEmpty(),
                    subtitles = localSubs,
                    links = localLinks,
                )
            }
        }

        // Collect all subtitles across ALL sibling servers (even if user switches servers in-player!)
        val allSubtitles = ArrayList<SubtitleFile>(8)
        for (res in resolutions) {
            allSubtitles.addAll(res.subtitles)
        }
        emitPrioritizedDistinctSubtitles(allSubtitles, subtitleCallback)

        var emittedAnyLink = false
        val emittedLinkUrls = HashSet<String>()
        for (res in resolutions) {
            if (res.succeeded) {
                for (link in res.links) {
                    if (link.url.isNotBlank() && emittedLinkUrls.add(link.url)) {
                        emittedAnyLink = true
                        callback(link)
                    }
                }
            }
        }
        return emittedAnyLink
    }

    private fun mapVsmovSearchResponses(
        items: List<NguonCFilmItem>?,
        fromSearch: Boolean,
        catalogPath: String? = null,
        hintSink: NguonCApi? = null,
    ): List<SearchResponse> {
        if (items.isNullOrEmpty()) return emptyList()
        val mainUrlClean = mainUrl.trimEnd('/')
        val sourceId = LocalHlsProxy.resolveSourceIdForMainUrl(mainUrlClean) ?: VSMOVAdapter.SOURCE_ID
        val catalogIsMovie = catalogPath?.contains("phim-le", ignoreCase = true) == true
        val catalogIsSeries = catalogPath?.contains("phim-bo", ignoreCase = true) == true
        val catalogIsSeriesForParser = catalogIsSeries || catalogPath?.contains("tv-shows", ignoreCase = true) == true
        val seenSlugs = HashSet<String>(items.size * 2)
        val result = ArrayList<SearchResponse>(items.size)
        val collectedHints = if (hintSink != null) ArrayList<Pair<String, NguonCApi.FilmDetailHint>>(items.size) else null
        var proxyPort = -1

        for (item in items) {
            val slug = item.slug?.trim()?.takeIf { it.isNotBlank() } ?: continue
            val slugLower = slug.lowercase(Locale.ROOT)
            if (!seenSlugs.add(slugLower)) continue

            val primaryName = item.name?.trim()?.takeIf { it.isNotBlank() }
                ?: item.originalName?.trim()?.takeIf { it.isNotBlank() }
                ?: continue
            val origName = item.originalName?.trim()?.takeIf {
                it.isNotBlank() && !it.equals(primaryName, ignoreCase = true)
            }
            val displayTitle = if (fromSearch && origName != null && !primaryName.contains(origName, ignoreCase = true)) {
                "$primaryName ($origName)"
            } else {
                primaryName
            }

            val itemUrl = "$mainUrlClean/phim/$slug"
            val verticalPoster = NguonCParser.resolveVerticalPoster(
                item.thumbUrl,
                item.thumbUrlWebp,
                item.posterUrl,
                item.posterUrlWebp,
                baseUrl = mainUrlClean,
            )
            val parsedYear = NguonCParser.parseYear(item.year)
            val searchQuality = NguonCParser.parseSearchQuality(item.quality, item.currentEpisode)
            val foldedCur = NguonCParser.foldVietnameseAscii(item.currentEpisode)
            val parserIsSeries = NguonCParser.isSeriesFromListItemWithFoldedCur(
                item = item,
                foldedCur = foldedCur,
                catalogIsMovie = catalogIsMovie,
                catalogIsSeries = catalogIsSeriesForParser,
            )
            val isSeries = parserIsSeries || (!catalogIsMovie && catalogIsSeries)

            if (collectedHints != null) {
                val tmdbId = item.tmdb?.id?.takeIf { it > 0 }
                val imdbId = item.imdb?.id?.trim()?.takeIf { NguonCParser.isValidImdbIdFast(it) }
                if (tmdbId != null || imdbId != null) {
                    collectedHints.add(
                        slugLower to NguonCApi.FilmDetailHint(
                            tmdbId = tmdbId,
                            tmdbType = item.tmdb?.type?.trim()?.lowercase(Locale.ROOT),
                            tmdbSeason = item.tmdb?.season?.takeIf { it > 0 },
                            imdbId = imdbId,
                            likelyIsSeries = parserIsSeries,
                        )
                    )
                }
            }

            // Only render server/trailer badge overlay when list item genuinely includes language or episode status;
            // lazily start LocalHlsProxy ONLY if at least one card actually needs a rendered badge!
            val hasExplicitBadgeFields = !item.language.isNullOrBlank() || !item.currentEpisode.isNullOrBlank()
            val finalPosterUrl = if (verticalPoster != null && hasExplicitBadgeFields) {
                if (proxyPort <= 0) proxyPort = LocalHlsProxy.start()
                val badgeMask = NguonCParser.computePosterBadgeMaskFromFoldedCur(item.language, foldedCur)
                LocalHlsProxy.buildPosterUrlFast(
                    rawPosterUrl = verticalPoster,
                    badgeMask = badgeMask,
                    sourceId = sourceId,
                    knownPort = proxyPort,
                )
            } else {
                verticalPoster
            }

            val card = if (isSeries) {
                newAnimeSearchResponse(
                    name = displayTitle,
                    url = itemUrl,
                    type = TvType.TvSeries,
                    fix = false,
                ) {
                    this.posterUrl = finalPosterUrl
                    this.year = parsedYear
                    this.otherName = origName
                    this.quality = searchQuality
                }
            } else {
                newMovieSearchResponse(
                    name = displayTitle,
                    url = itemUrl,
                    type = TvType.Movie,
                    fix = false,
                ) {
                    this.posterUrl = finalPosterUrl
                    this.year = parsedYear
                    this.quality = searchQuality
                }
            }
            result.add(card)
        }

        if (hintSink != null && !collectedHints.isNullOrEmpty()) {
            hintSink.recordPrecomputedHints(collectedHints)
        }
        return result
    }

    private suspend fun buildVsmovLoadResponse(
        detail: NguonCMovieDetail,
        bundle: VSMOVAdapter.ParsedDetailBundle,
        externalMeta: NguonCParser.ExternalMeta,
        state: NguonCParser.PreparsedDetail,
    ): LoadResponse? {
        val slug = detail.slug?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val title = NguonCParser.formatDetailTitle(detail.name, detail.originalName) ?: return null
        val canonicalUrl = fixUrlNull("/phim/$slug") ?: "$mainUrl/phim/$slug"

        val verticalPoster = NguonCParser.resolveVerticalPoster(
            detail.thumbUrl,
            detail.thumbUrlWebp,
            detail.posterUrl,
            detail.posterUrlWebp,
            baseUrl = mainUrl,
        )
        val horizontalBackdrop = NguonCParser.resolveHorizontalBackdrop(
            detail.posterUrl,
            detail.posterUrlWebp,
            detail.thumbUrl,
            detail.thumbUrlWebp,
            baseUrl = mainUrl,
        )

        val yearValue = NguonCParser.parseYear(detail.year)
            ?: state.categoryYears.firstNotNullOfOrNull { NguonCParser.parseYear(it) }

        val isAnime = state.genres.any {
            val l = it.lowercase(Locale.ROOT)
            l.contains("hoạt hình") || l.contains("hoat hinh") || l.contains("anime")
        } || state.formats.any {
            it.contains("Hoạt hình", ignoreCase = true)
        }

        val isAsianDrama = !isAnime && state.countries.any { c ->
            val l = c.lowercase(Locale.ROOT)
            l.contains("hàn quốc") || l.contains("trung quốc") || l.contains("nhật bản") ||
                l.contains("thái lan") || l.contains("đài loan") || l.contains("hồng kông") ||
                l == "china" || l == "korea" || l == "japan"
        }

        val durationMinutes = NguonCParser.resolveNormalizedDurationMinutes(
            rawTime = detail.time,
            tmdbDurationMinutes = externalMeta.durationMinutes,
            isSeries = state.isSeries,
        )
        val contentRatingValue = externalMeta.contentRating
            ?: NguonCParser.extractNormalizedContentRating(media = null, genres = state.genres)
        val tags = NguonCParser.extractGenreTagsOnly(state.genres)
        val plot = NguonCParser.cleanHtmlDescription(detail.description)
        val actorDataList = externalMeta.actors.takeIf { it.isNotEmpty() }
            ?: buildFallbackActors(detail.casts)
        val scoreValue = externalMeta.scoreOutOf10
            ?.takeIf { it in 0.1..10.0 }
            ?.let { Score.from10(it) }
        val imdbId = detail.imdb?.id?.trim()?.takeIf { it.startsWith("tt", ignoreCase = true) }
        val tmdbId = detail.tmdb?.id?.takeIf { it > 0 }?.toString()

        fun toVsmovSource(section: NguonCParser.ServerSeasonSection, epEntry: NguonCParser.ServerEpisodeEntry): VSMOVServerSource {
            val src = epEntry.source
            val lookupKey = VSMOVAdapter.buildSourceSubLookupKey(epEntry.rawSlug, src.embed, src.m3u8)
            val epApiSubs = bundle.apiSubtitlesBySourceKey[lookupKey].orEmpty()
            val mergedApiSubs = if (bundle.movieLevelSubtitles.isEmpty()) {
                epApiSubs
            } else {
                epApiSubs + bundle.movieLevelSubtitles
            }
            val displayServer = if (section.rawServerName.trim().equals("4K", ignoreCase = true)) {
                "4K"
            } else {
                section.displayName
            }
            return VSMOVServerSource(
                serverName = displayServer,
                rawServerName = section.rawServerName,
                episodeName = src.episodeName,
                episodeSlug = src.episodeSlug,
                embed = src.embed,
                m3u8 = src.m3u8,
                apiSubtitles = mergedApiSubs,
            )
        }

        // 1. Phim lẻ (!isSeries): ALWAYS map to MovieLoadResponse (never fabricate fake episodes even with 2+ servers)
        if (!state.isSeries) {
            val movieType = if (isAnime) TvType.AnimeMovie else TvType.Movie
            val totalMovieSources = state.serverSeasons.sumOf { it.episodes.size }
            val allMovieSources = ArrayList<VSMOVServerSource>(totalMovieSources)
            for (section in state.serverSeasons) {
                for (epEntry in section.episodes) {
                    allMovieSources.add(toVsmovSource(section, epEntry))
                }
            }
            val payloadJson = if (allMovieSources.isEmpty()) {
                ""
            } else {
                serializeVsmovMoviePayload(
                    movieSlug = slug,
                    quality = detail.quality,
                    sources = allMovieSources,
                )
            }
            return newMovieLoadResponse(
                name = title,
                url = canonicalUrl,
                type = movieType,
                dataUrl = payloadJson,
            ) {
                this.posterUrl = verticalPoster
                this.backgroundPosterUrl = horizontalBackdrop
                this.year = yearValue
                this.plot = plot
                this.score = scoreValue
                this.contentRating = contentRatingValue
                this.tags = tags.takeIf { it.isNotEmpty() }
                this.duration = durationMinutes
                this.comingSoon = allMovieSources.isEmpty()
                this.actors = actorDataList.takeIf { it.isNotEmpty() }
                if (imdbId != null) addImdbId(imdbId)
                if (tmdbId != null) addTMDbId(tmdbId)
            }
        }

        // 2. Phim bộ (isSeries): Pre-compute each VSMOVServerSource and its JSON fragment ONCE (instead of twice + O(S^2 * N)
        //    Jackson reflection calls) while keeping sorted server tabs and sibling-server subtitle continuity intact.
        data class PreparedSectionEpisode(
            val seasonNumber: Int,
            val epEntry: NguonCParser.ServerEpisodeEntry,
            val canonicalKey: String,
            val sourceJson: String,
        )

        val totalEpEntries = state.serverSeasons.sumOf { it.episodes.size }
        val preparedEntries = ArrayList<PreparedSectionEpisode>(totalEpEntries)
        val sourceJsonsByCanonicalKey = LinkedHashMap<String, ArrayList<String>>()
        val srcBuilder = StringBuilder(256)

        for (section in state.serverSeasons) {
            val seasonNum = section.seasonNumber
            for (epEntry in section.episodes) {
                val source = toVsmovSource(section, epEntry)
                srcBuilder.setLength(0)
                appendVsmovServerSourceJson(srcBuilder, source)
                val sourceJson = srcBuilder.toString()

                val canonicalKey = canonicalEpisodeMatchKey(epEntry)
                sourceJsonsByCanonicalKey.getOrPut(canonicalKey) { ArrayList(3) }.add(sourceJson)
                preparedEntries.add(
                    PreparedSectionEpisode(
                        seasonNumber = seasonNum,
                        epEntry = epEntry,
                        canonicalKey = canonicalKey,
                        sourceJson = sourceJson,
                    )
                )
            }
        }

        val fallbackEpisodePoster = externalMeta.backdropUrl ?: horizontalBackdrop
        val csEpisodes = ArrayList<Episode>(totalEpEntries)
        val episodesByNumber = externalMeta.episodesByNumber
        val payloadBuilder = StringBuilder(512)
        payloadBuilder.append("{\"movieSlug\":")
        NguonCParser.appendJsonQuoted(payloadBuilder, slug)
        payloadBuilder.append(",\"quality\":")
        NguonCParser.appendJsonNullableString(payloadBuilder, detail.quality)
        payloadBuilder.append(",\"preserveLeadingSource\":true,\"sources\":[")
        val prefixLength = payloadBuilder.length

        for (prep in preparedEntries) {
            val epEntry = prep.epEntry
            val primaryJson = prep.sourceJson
            val siblingJsons = sourceJsonsByCanonicalKey[prep.canonicalKey].orEmpty()

            payloadBuilder.setLength(prefixLength)
            payloadBuilder.append(primaryJson)
            for (i in siblingJsons.indices) {
                val sibJson = siblingJsons[i]
                if (sibJson != primaryJson) {
                    payloadBuilder.append(',').append(sibJson)
                }
            }
            payloadBuilder.append("]}")
            val payloadJson = payloadBuilder.toString()

            val epNum = epEntry.spec.episodeNumber
            val epMeta = if (epNum != null) episodesByNumber[epNum] else null

            csEpisodes.add(
                newEpisode(data = payloadJson) {
                    this.name = NguonCParser.resolveEpisodeDisplayName(
                        spec = epEntry.spec,
                        externalEpisodeName = epMeta?.name,
                        isSeries = true,
                        externalTitleAlreadyNormalized = true,
                    )
                    this.episode = epNum
                    this.season = prep.seasonNumber
                    this.posterUrl = epMeta?.posterUrl ?: fallbackEpisodePoster
                    this.description = epMeta?.description
                    this.score = epMeta?.scoreOutOf10
                        ?.takeIf { it in 0.1..10.0 }
                        ?.let { Score.from10(it) }
                    this.date = epMeta?.airDateEpochMs
                    this.runTime = epMeta?.runTimeMinutes
                }
            )
        }

        val seasonNamesList = state.serverSeasons.map { section ->
            val label = if (section.rawServerName.trim().equals("4K", ignoreCase = true)) {
                "4K"
            } else {
                section.displayName
            }
            SeasonData(season = section.seasonNumber, name = label)
        }

        val resolvedSeriesType = when {
            isAnime -> TvType.Anime
            isAsianDrama -> TvType.AsianDrama
            else -> TvType.TvSeries
        }

        return newTvSeriesLoadResponse(
            name = title,
            url = canonicalUrl,
            type = resolvedSeriesType,
            episodes = csEpisodes,
        ) {
            this.posterUrl = verticalPoster
            this.backgroundPosterUrl = horizontalBackdrop
            this.year = yearValue
            this.plot = plot
            this.score = scoreValue
            this.contentRating = contentRatingValue
            this.tags = tags.takeIf { it.isNotEmpty() }
            this.duration = durationMinutes
            this.seasonNames = seasonNamesList.takeIf { it.isNotEmpty() }
            this.showStatus = NguonCParser.parseShowStatus(detail.currentEpisode, state.totalEpisodes, state.distinctEpisodeCount)
            this.comingSoon = csEpisodes.isEmpty()
            this.actors = actorDataList.takeIf { it.isNotEmpty() }
            if (imdbId != null) addImdbId(imdbId)
            if (tmdbId != null) addTMDbId(tmdbId)
        }
    }

    private fun serializeVsmovMoviePayload(
        movieSlug: String,
        quality: String?,
        sources: List<VSMOVServerSource>,
    ): String {
        val sb = StringBuilder(160 + sources.size * 220)
        sb.append("{\"movieSlug\":")
        NguonCParser.appendJsonQuoted(sb, movieSlug)
        sb.append(",\"quality\":")
        NguonCParser.appendJsonNullableString(sb, quality)
        sb.append(",\"preserveLeadingSource\":false,\"sources\":[")
        for (i in sources.indices) {
            if (i > 0) sb.append(',')
            appendVsmovServerSourceJson(sb, sources[i])
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun appendVsmovServerSourceJson(sb: StringBuilder, src: VSMOVServerSource) {
        sb.append("{\"serverName\":")
        NguonCParser.appendJsonQuoted(sb, src.serverName)
        sb.append(",\"rawServerName\":")
        NguonCParser.appendJsonQuoted(sb, src.rawServerName)
        sb.append(",\"episodeName\":")
        NguonCParser.appendJsonQuoted(sb, src.episodeName)
        sb.append(",\"episodeSlug\":")
        NguonCParser.appendJsonQuoted(sb, src.episodeSlug)
        sb.append(",\"embed\":")
        NguonCParser.appendJsonNullableString(sb, src.embed)
        sb.append(",\"m3u8\":")
        NguonCParser.appendJsonNullableString(sb, src.m3u8)
        sb.append(",\"apiSubtitles\":")
        if (src.apiSubtitles.isEmpty()) {
            sb.append("[]")
        } else {
            sb.append(NguonCParser.mapper.writeValueAsString(src.apiSubtitles))
        }
        sb.append('}')
    }

    private fun canonicalEpisodeMatchKey(epEntry: NguonCParser.ServerEpisodeEntry): String {
        val epNum = epEntry.spec.episodeNumber
        val csName = epEntry.spec.cloudstreamName
        return if (epNum != null && csName == null) {
            "num:$epNum"
        } else {
            "label:${epEntry.spec.canonicalLabel.lowercase(Locale.ROOT)}"
        }
    }

    private fun buildFallbackActors(casts: String?): List<ActorData> {
        if (casts.isNullOrBlank()) return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<ActorData>()
        for (raw in casts.split(',', ';', '/')) {
            val clean = raw.trim()
            if (clean.isNotEmpty() &&
                !clean.equals("Đang cập nhật", ignoreCase = true) &&
                !clean.equals("N/A", ignoreCase = true) &&
                seen.add(clean.lowercase(Locale.ROOT))
            ) {
                out.add(ActorData(actor = Actor(clean)))
            }
        }
        return out
    }

    companion object {
        private const val MAX_CONCURRENT_RESOLUTIONS = 4

        internal fun parseVsmovLinkPayload(data: String?): VSMOVLinkPayload? {
            if (data.isNullOrBlank()) return null
            val trimmed = data.trim()
            if (trimmed.startsWith("{")) {
                runCatching {
                    val parsed = NguonCParser.mapper.readValue<VSMOVLinkPayload>(trimmed)
                    if (parsed.sources.isNotEmpty() || parsed.movieSlug.isNotEmpty()) return parsed
                }
            }
            val legacy = NguonCParser.parseLinkPayload(trimmed) ?: return null
            return VSMOVLinkPayload(
                movieSlug = legacy.movieSlug,
                quality = legacy.quality,
                preserveLeadingSource = false,
                sources = legacy.sources.map { src ->
                    VSMOVServerSource(
                        serverName = src.serverName,
                        rawServerName = src.serverName,
                        episodeName = src.episodeName,
                        episodeSlug = src.episodeSlug,
                        embed = src.embed,
                        m3u8 = src.m3u8,
                    )
                },
            )
        }

        internal fun orderAndDeduplicateVsmovSources(
            sources: List<VSMOVServerSource>,
            preserveLeadingSource: Boolean,
        ): List<VSMOVServerSource> {
            if (sources.isEmpty()) return emptyList()
            val sorted = if (sources.size <= 1) {
                sources
            } else if (preserveLeadingSource) {
                val head = sources.first()
                val tail = sources.drop(1).sortedBy { serverPriority(it) }
                listOf(head) + tail
            } else {
                sources.sortedBy { serverPriority(it) }
            }

            val seenKeys = HashSet<String>(sorted.size * 2)
            val unique = ArrayList<VSMOVServerSource>(sorted.size)
            for (src in sorted) {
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

        private fun serverPriority(source: VSMOVServerSource): Int {
            val combined = "${source.rawServerName} ${source.serverName}".lowercase(Locale.ROOT)
            return when {
                combined.contains("4k") || combined.contains("2160") -> 0
                combined.contains("vietsub") || combined.contains("phụ đề") || combined.contains("phu de") -> 1
                combined.contains("lồng tiếng") || combined.contains("long tieng") -> 2
                combined.contains("thuyết minh") || combined.contains("thuyet minh") -> 3
                else -> 4
            }
        }

        internal fun emitPrioritizedDistinctSubtitles(
            subtitles: List<SubtitleFile>,
            subtitleCallback: (SubtitleFile) -> Unit,
        ) {
            if (subtitles.isEmpty()) return
            val ordered = subtitles.sortedBy { sub ->
                val langLower = sub.lang.lowercase(Locale.ROOT)
                when {
                    langLower.contains("tiếng việt") || langLower.contains("tieng viet") || langLower == "vi" -> 1
                    langLower.contains("tiếng anh") || langLower.contains("tieng anh") || langLower == "en" -> 2
                    langLower.contains("tiếng nhật") -> 3
                    langLower.contains("tiếng hàn") -> 4
                    langLower.contains("tiếng trung") -> 5
                    else -> 20
                }
            }
            val seenUrls = HashSet<String>(ordered.size * 2)
            for (sub in ordered) {
                if (sub.url.isNotBlank() && seenUrls.add(sub.url)) {
                    subtitleCallback(sub)
                }
            }
        }
    }
}
