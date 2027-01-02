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
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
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
import com.lotusstream.FilmDetail
import com.lotusstream.FilmItem
import com.lotusstream.NguonCApi
import com.lotusstream.NguonCParser
import com.lotusstream.PosterBadgeOverlay
import com.lotusstream.PreparedCatalogPageCache
import com.lotusstream.adapter.AdapterBackedProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Independent Cloudstream Provider for VSMOV (`https://vsmov.me` / `https://vsmov.me/api`).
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
    init {
        vsmovAdapter.bindHintSink(enrichmentApi)
    }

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
            currentItemCount = mapped.size,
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
            currentItemCount = mapped.size,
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
        )
        val hasNext = NguonCParser.hasNextPage(
            paginate = response.paginate,
            requestedPage = targetPage,
            itemCount = mapped.size,
        )
        return PreparedCatalogPageCache.PreparedPage(items = mapped, hasNext = hasNext)
    }

    override suspend fun load(url: String): LoadResponse? {
        // Only prewarm TMDB when detail is not already cached in memory;
        // cancel any mismatched speculative prewarm immediately once detail reveals actual media type & completeness.
        val cachedBundle = vsmovAdapter.getCachedFilmDetailBundle(url)
        val prewarmHandle = if (cachedBundle == null) {
            enrichmentApi.prewarmExternalMetaBySlug(
                slugOrUrl = url,
                sourceSiteUrl = vsmovAdapter.siteUrl,
                sourceApiBaseUrl = vsmovAdapter.apiBaseUrl,
                seriesOnly = true,
            )
        } else {
            null
        }

        val bundle = cachedBundle ?: vsmovAdapter.getFilmDetailBundle(url)
        if (bundle == null) {
            prewarmHandle?.cancel()
            return null
        }
        val detail = bundle.detailResponse.movie
        if (detail == null) {
            prewarmHandle?.cancel()
            return null
        }
        val extra = bundle.extra
        val preparsed = NguonCParser.preparseDetail(detail, tmdbTypeHint = extra.tmdbType)

        val apiScore = extra.voteAverage?.takeIf {
            it in 0.1..10.0 && (extra.voteCount == null || extra.voteCount > 0)
        }
        val hasDescription = preparsed.cleanedDescription != null
        val hasActors = extra.actors.isNotEmpty()
        val tmdbId = extra.tmdbId?.takeIf { it > 0 }
        val hasImages = !detail.thumbUrl.isNullOrBlank() || !detail.posterUrl.isNullOrBlank()

        val skipExternalEnrichment = !preparsed.isSeries &&
            apiScore != null &&
            hasDescription &&
            (hasActors || tmdbId != null) &&
            hasImages

        val externalMeta = if (skipExternalEnrichment) {
            if (prewarmHandle != null &&
                (prewarmHandle.kind != NguonCApi.PrewarmKind.MOVIE_CREDITS_ONLY || prewarmHandle.tmdbId != (tmdbId ?: 0))
            ) {
                prewarmHandle.cancel()
            }
            if (tmdbId != null) {
                val tmdbActors = enrichmentApi.fetchTmdbCastOnly(
                    tmdbId = tmdbId,
                    isSeries = false,
                    tmdbType = extra.tmdbType,
                )
                if (tmdbActors.isNotEmpty()) NguonCParser.ExternalMeta(actors = tmdbActors) else null
            } else {
                null
            }
        } else {
            if (prewarmHandle != null) {
                val mismatched = prewarmHandle.kind == NguonCApi.PrewarmKind.MOVIE_CREDITS_ONLY ||
                    (!preparsed.isSeries && prewarmHandle.kind == NguonCApi.PrewarmKind.FULL_SERIES_BUNDLE)
                if (mismatched) {
                    prewarmHandle.cancel()
                }
            }
            enrichmentApi.fetchExternalMeta(
                detail = detail,
                isSeries = preparsed.isSeries,
                preparsed = preparsed,
                externalRefs = NguonCParser.SourceExternalRefs(
                    tmdbId = extra.tmdbId,
                    tmdbType = extra.tmdbType,
                    tmdbSeason = extra.tmdbSeason,
                    imdbId = extra.imdbId,
                    knownScoreOutOf10 = apiScore,
                ),
            )
        }
        return buildVsmovLoadResponse(detail, bundle, externalMeta, preparsed, apiScore)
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

        val emitLock = Any()
        val seenSubUrls = HashSet<String>()
        val seenLinkUrls = HashSet<String>()
        val emittedAnyLink = AtomicBoolean(false)
        val emittedVietnameseSub = AtomicBoolean(false)

        val immediateSubtitleCallback: (SubtitleFile) -> Unit = { sub ->
            if (sub.url.isNotBlank()) {
                val canonicalKey = VSMOVStreamProxy.canonicalSubtitleKey(sub.url)
                val shouldEmit = synchronized(emitLock) { seenSubUrls.add(canonicalKey) }
                if (shouldEmit) {
                    if (isVietnameseSubtitleLanguage(sub.lang)) {
                        emittedVietnameseSub.set(true)
                    }
                    subtitleCallback(sub)
                }
            }
        }
        val immediateLinkCallback: (ExtractorLink) -> Unit = { link ->
            if (link.url.isNotBlank()) {
                val shouldEmit = synchronized(emitLock) { seenLinkUrls.add(link.url) }
                if (shouldEmit) {
                    emittedAnyLink.set(true)
                    callback(link)
                }
            }
        }

        if (orderedSources.size == 1) {
            val source = orderedSources[0]
            if (!vsmovResolver.canHandle(source)) return false
            return try {
                val ok = vsmovResolver.resolveVsmovSourceAndEmit(
                    providerName = name,
                    movieSlug = payload.movieSlug,
                    qualityHint = payload.quality,
                    source = source,
                    isCasting = isCasting,
                    subtitleCallback = immediateSubtitleCallback,
                    callback = immediateLinkCallback,
                )
                ok && emittedAnyLink.get()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                logError(e)
                emittedAnyLink.get()
            }
        }

        // For 4K episode payloads that attached a sibling Vietsub source (`preserveLeadingSource == true`),
        // resolve the selected 4K server first; only resolve the sibling Vietsub server if 4K failed
        // or genuinely lacks Vietnamese subtitles.
        if (payload.preserveLeadingSource) {
            val primary = orderedSources[0]
            if (vsmovResolver.canHandle(primary)) {
                try {
                    vsmovResolver.resolveVsmovSourceAndEmit(
                        providerName = name,
                        movieSlug = payload.movieSlug,
                        qualityHint = payload.quality,
                        source = primary,
                        isCasting = isCasting,
                        subtitleCallback = immediateSubtitleCallback,
                        callback = immediateLinkCallback,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    logError(e)
                }
            }

            if (emittedAnyLink.get() && emittedVietnameseSub.get()) {
                return true
            }

            for (idx in 1 until orderedSources.size) {
                val fallbackSource = orderedSources[idx]
                if (!vsmovResolver.canHandle(fallbackSource)) continue
                try {
                    vsmovResolver.resolveVsmovSourceAndEmit(
                        providerName = name,
                        movieSlug = payload.movieSlug,
                        qualityHint = payload.quality,
                        source = fallbackSource,
                        isCasting = isCasting,
                        subtitleCallback = immediateSubtitleCallback,
                        callback = immediateLinkCallback,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    logError(e)
                }
                if (emittedAnyLink.get() && emittedVietnameseSub.get()) {
                    break
                }
            }
            return emittedAnyLink.get()
        }

        // Emit each server's ExtractorLink & SubtitleFiles immediately upon completion without
        // waiting for the slowest server in `amap` to finish.
        val concurrencyGate = Semaphore(MAX_CONCURRENT_RESOLUTIONS)
        orderedSources.amap { source ->
            concurrencyGate.withPermit {
                if (!vsmovResolver.canHandle(source)) return@withPermit
                try {
                    vsmovResolver.resolveVsmovSourceAndEmit(
                        providerName = name,
                        movieSlug = payload.movieSlug,
                        qualityHint = payload.quality,
                        source = source,
                        isCasting = isCasting,
                        subtitleCallback = immediateSubtitleCallback,
                        callback = immediateLinkCallback,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    logError(e)
                }
            }
        }

        return emittedAnyLink.get()
    }

    private fun mapVsmovSearchResponses(
        items: List<FilmItem>?,
        fromSearch: Boolean,
        catalogPath: String? = null,
    ): List<SearchResponse> {
        if (items.isNullOrEmpty()) return emptyList()
        val mainUrlClean = mainUrl.trimEnd('/')
        val posterHeaders = PosterBadgeOverlay.buildRefererHeaders(mainUrlClean)
        val catalogIsMovie = catalogPath?.contains("phim-le", ignoreCase = true) == true
        val catalogIsSeries = catalogPath?.contains("phim-bo", ignoreCase = true) == true ||
            catalogPath?.contains("truyen-hinh-thuc-te", ignoreCase = true) == true ||
            catalogPath?.contains("tv-shows", ignoreCase = true) == true
        val seenSlugs = HashSet<String>(items.size * 2)
        val result = ArrayList<SearchResponse>(items.size)

        for (item in items) {
            val slug = item.slug?.trim()?.takeIf { it.isNotBlank() } ?: continue
            val slugLower = slug.lowercase(Locale.ROOT)
            if (!seenSlugs.add(slugLower)) continue

            val primaryName = item.name?.trim()?.takeIf { it.isNotBlank() }
                ?: item.originalName?.trim()?.takeIf { it.isNotBlank() }
                ?: continue
            val displayTitle = if (fromSearch) {
                val origName = item.originalName?.trim()?.takeIf {
                    it.isNotBlank() && !it.equals(primaryName, ignoreCase = true)
                }
                if (origName != null && !primaryName.contains(origName, ignoreCase = true)) {
                    "$primaryName ($origName)"
                } else {
                    primaryName
                }
            } else {
                primaryName
            }

            val itemUrl = "$mainUrlClean/phim/$slug"
            val verticalPoster = NguonCParser.normalizeHttpUrl(item.thumbUrl, mainUrlClean)
                ?: NguonCParser.normalizeHttpUrl(item.posterUrl, mainUrlClean)
            val isCam = NguonCParser.hasCamQualityFast(item.quality, item.currentEpisode)
            val foldedCur = NguonCParser.foldVietnameseAscii(item.currentEpisode)
            val isSeries = NguonCParser.isSeriesFromListItemWithFoldedCur(
                item = item,
                foldedCur = foldedCur,
                catalogIsMovie = catalogIsMovie,
                catalogIsSeries = catalogIsSeries,
                tmdbTypeHint = item.tmdbType,
            )

            // Only attach audio badges when list item genuinely includes language or episode status
            // (never start LocalHlsProxy or render false "Trailer" badges when VSMOV omits status fields).
            val hasExplicitBadgeFields = !item.language.isNullOrBlank() || !item.currentEpisode.isNullOrBlank()
            val finalPosterUrl = when {
                verticalPoster == null -> null
                hasExplicitBadgeFields -> {
                    val badgeMask = NguonCParser.computePosterBadgeMaskFromFoldedCur(item.language, foldedCur, isCam = isCam)
                    PosterBadgeOverlay.buildPosterUrl(rawPosterUrl = verticalPoster, badgeMask = badgeMask)
                }
                isCam -> PosterBadgeOverlay.buildPosterUrl(
                    rawPosterUrl = verticalPoster,
                    badgeMask = NguonCParser.BADGE_BIT_NO_AUDIO or NguonCParser.BADGE_BIT_CAM,
                )
                else -> verticalPoster
            }
            val itemScore = item.score

            val card = if (isSeries) {
                newAnimeSearchResponse(
                    name = displayTitle,
                    url = itemUrl,
                    type = TvType.TvSeries,
                    fix = false,
                ) {
                    this.posterUrl = finalPosterUrl
                    this.posterHeaders = posterHeaders
                    this.score = itemScore
                }
            } else {
                newMovieSearchResponse(
                    name = displayTitle,
                    url = itemUrl,
                    type = TvType.Movie,
                    fix = false,
                ) {
                    this.posterUrl = finalPosterUrl
                    this.posterHeaders = posterHeaders
                    this.score = itemScore
                }
            }
            result.add(card)
        }

        return result
    }

    private suspend fun buildVsmovLoadResponse(
        detail: FilmDetail,
        bundle: VSMOVAdapter.ParsedDetailBundle,
        externalMeta: NguonCParser.ExternalMeta?,
        state: NguonCParser.PreparsedDetail,
        apiScoreOutOf10: Double? = null,
    ): LoadResponse? {
        val slug = detail.slug?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val title = NguonCParser.formatDetailTitle(detail.name, detail.originalName) ?: return null
        val canonicalUrl = fixUrlNull("/phim/$slug") ?: "$mainUrl/phim/$slug"
        val extra = bundle.extra

        val verticalPoster = NguonCParser.resolveVerticalPoster(
            detail.thumbUrl,
            detail.posterUrl,
            baseUrl = mainUrl,
        )
        val horizontalBackdrop = NguonCParser.resolveHorizontalBackdrop(
            detail.posterUrl,
            detail.thumbUrl,
            baseUrl = mainUrl,
        )

        val yearValue = NguonCParser.parseYear(detail.year)
        val durationMinutes = NguonCParser.parseDurationMinutes(detail.time)
        val contentRatingValue = externalMeta?.contentRating
            ?: NguonCParser.extractNormalizedContentRating(media = null, genres = state.genres)
        val tags = NguonCParser.extractGenreTagsOnly(state.genres)
        val plot = state.cleanedDescription
        val actorDataList = NguonCParser.mergeActorAndDirectorData(
            externalActors = externalMeta?.actors.orEmpty(),
            cleanActorNames = extra.actors,
            cleanDirectorNames = extra.directors,
        )
        val resolvedScore = externalMeta?.scoreOutOf10?.takeIf { it in 0.1..10.0 }
            ?: apiScoreOutOf10?.takeIf { it in 0.1..10.0 }
        val scoreValue = resolvedScore?.let { Score.from10(it) }
        val imdbId = extra.imdbId?.trim()?.takeIf { it.startsWith("tt", ignoreCase = true) }
        val tmdbId = extra.tmdbId?.takeIf { it > 0 }?.toString()
        val trailerUrl = NguonCParser.normalizeHttpUrl(extra.trailerUrl, mainUrl)

        fun toVsmovSource(section: NguonCParser.ServerSeasonSection, epEntry: NguonCParser.ServerEpisodeEntry): VSMOVServerSource {
            val src = epEntry.source
            val displayServer = if (section.rawServerName.trim().equals("4K", ignoreCase = true)) {
                "4K"
            } else {
                section.displayName
            }
            val allowSubs = VSMOVStreamResolver.isSubtitleAudioSource(section.rawServerName, displayServer)
            val mergedApiSubs = if (!allowSubs) {
                emptyList()
            } else {
                val lookupKey = VSMOVAdapter.buildSourceSubLookupKey(epEntry.rawSlug, src.embed, src.m3u8)
                val epApiSubs = bundle.apiSubtitlesBySourceKey[lookupKey].orEmpty()
                if (bundle.movieLevelSubtitles.isEmpty()) {
                    epApiSubs
                } else {
                    epApiSubs + bundle.movieLevelSubtitles
                }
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

        // Pre-serialize `movieLevelSubtitles` JSON elements ONCE per load() instead of per-episode reflection
        val preSerializedMovieLevelSubsElements: String? = if (bundle.movieLevelSubtitles.isEmpty()) {
            null
        } else {
            val subSb = StringBuilder(bundle.movieLevelSubtitles.size * 96)
            appendVsmovSubtitleTrackListElements(subSb, bundle.movieLevelSubtitles)
            subSb.toString().takeIf { it.isNotEmpty() }
        }

        // 1. Phim lẻ (!isSeries): ALWAYS map to MovieLoadResponse (TvType.Movie)
        if (!state.isSeries) {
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
                type = TvType.Movie,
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
                if (trailerUrl != null) addTrailer(trailerUrl)
            }
        }

        // 2. Phim bộ (isSeries -> TvType.TvSeries): Each episode embeds only its own server source by default
        //    (avoiding O(S^2 * N) cross-server JSON duplication across every tab). Only when a "4K" server tab
        //    has no API subtitles of its own do we attach at most 1 sibling Vietsub source for subtitle continuity.
        data class PreparedSectionEpisode(
            val seasonNumber: Int,
            val is4kWithoutApiSubs: Boolean,
            val epEntry: NguonCParser.ServerEpisodeEntry,
            val canonicalKey: String,
            val sourceJson: String,
        )

        val hasAny4kSection = state.serverSeasons.any { it.rawServerName.trim().equals("4K", ignoreCase = true) }
        val totalEpEntries = state.serverSeasons.sumOf { it.episodes.size }
        val preparedEntries = ArrayList<PreparedSectionEpisode>(totalEpEntries)
        val firstVietsubJsonByKey = if (hasAny4kSection) HashMap<String, String>() else null
        val srcBuilder = StringBuilder(256)

        for (section in state.serverSeasons) {
            val seasonNum = section.seasonNumber
            val is4kSection = section.rawServerName.trim().equals("4K", ignoreCase = true)
            val displayServer = if (is4kSection) "4K" else section.displayName
            val allowSectionSubs = VSMOVStreamResolver.isSubtitleAudioSource(section.rawServerName, displayServer)
            val isVietsubSection = !is4kSection && allowSectionSubs && section.kind == NguonCParser.AudioServerKind.PHU_DE
            val sectionMovieSubsElements = if (allowSectionSubs) preSerializedMovieLevelSubsElements else null
            for (epEntry in section.episodes) {
                val src = epEntry.source
                val epApiSubs = if (allowSectionSubs) {
                    val lookupKey = VSMOVAdapter.buildSourceSubLookupKey(epEntry.rawSlug, src.embed, src.m3u8)
                    bundle.apiSubtitlesBySourceKey[lookupKey].orEmpty()
                } else {
                    emptyList()
                }
                val hasAnyApiSubs = epApiSubs.isNotEmpty() || sectionMovieSubsElements != null

                srcBuilder.setLength(0)
                appendVsmovServerSourceJsonFast(
                    sb = srcBuilder,
                    serverName = displayServer,
                    rawServerName = section.rawServerName,
                    episodeName = src.episodeName,
                    episodeSlug = src.episodeSlug,
                    embed = src.embed,
                    m3u8 = src.m3u8,
                    episodeSubtitles = epApiSubs,
                    preSerializedMovieSubsElements = sectionMovieSubsElements,
                )
                val sourceJson = srcBuilder.toString()

                val canonicalKey = if (hasAny4kSection) canonicalEpisodeMatchKey(epEntry) else ""
                if (firstVietsubJsonByKey != null && isVietsubSection && !firstVietsubJsonByKey.containsKey(canonicalKey)) {
                    firstVietsubJsonByKey[canonicalKey] = sourceJson
                }
                preparedEntries.add(
                    PreparedSectionEpisode(
                        seasonNumber = seasonNum,
                        is4kWithoutApiSubs = is4kSection && !hasAnyApiSubs,
                        epEntry = epEntry,
                        canonicalKey = canonicalKey,
                        sourceJson = sourceJson,
                    )
                )
            }
        }

        val fallbackEpisodePoster = externalMeta?.backdropUrl ?: horizontalBackdrop
        val csEpisodes = ArrayList<Episode>(totalEpEntries)
        val episodesByNumber = externalMeta?.episodesByNumber
        val payloadBuilder = StringBuilder(384)
        payloadBuilder.append("{\"movieSlug\":")
        NguonCParser.appendJsonQuoted(payloadBuilder, slug)
        payloadBuilder.append(",\"quality\":")
        NguonCParser.appendJsonNullableString(payloadBuilder, detail.quality)
        val prefixLength = payloadBuilder.length

        for (prep in preparedEntries) {
            val epEntry = prep.epEntry
            val primaryJson = prep.sourceJson
            val fallbackVietsubJson = if (prep.is4kWithoutApiSubs) {
                firstVietsubJsonByKey?.get(prep.canonicalKey)?.takeIf { it != primaryJson }
            } else {
                null
            }

            payloadBuilder.setLength(prefixLength)
            if (fallbackVietsubJson != null) {
                payloadBuilder.append(",\"preserveLeadingSource\":true,\"sources\":[")
                    .append(primaryJson)
                    .append(',')
                    .append(fallbackVietsubJson)
                    .append("]}")
            } else {
                payloadBuilder.append(",\"sources\":[").append(primaryJson).append("]}")
            }
            val payloadJson = payloadBuilder.toString()

            val epNum = epEntry.spec.episodeNumber
            val epMeta = if (epNum != null && episodesByNumber != null) episodesByNumber[epNum] else null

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

        return newTvSeriesLoadResponse(
            name = title,
            url = canonicalUrl,
            type = TvType.TvSeries,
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
            if (trailerUrl != null) addTrailer(trailerUrl)
        }
    }

    private fun serializeVsmovMoviePayload(
        movieSlug: String,
        quality: String?,
        sources: List<VSMOVServerSource>,
    ): String {
        val sb = StringBuilder(160 + sources.size * 200)
        sb.append("{\"movieSlug\":")
        NguonCParser.appendJsonQuoted(sb, movieSlug)
        sb.append(",\"quality\":")
        NguonCParser.appendJsonNullableString(sb, quality)
        sb.append(",\"sources\":[")
        for (i in sources.indices) {
            if (i > 0) sb.append(',')
            appendVsmovServerSourceJson(sb, sources[i])
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun appendVsmovServerSourceJson(sb: StringBuilder, src: VSMOVServerSource) {
        appendVsmovServerSourceJsonFast(
            sb = sb,
            serverName = src.serverName,
            rawServerName = src.rawServerName,
            episodeName = src.episodeName,
            episodeSlug = src.episodeSlug,
            embed = src.embed,
            m3u8 = src.m3u8,
            episodeSubtitles = src.apiSubtitles,
            preSerializedMovieSubsElements = null,
        )
    }

    private fun appendVsmovServerSourceJsonFast(
        sb: StringBuilder,
        serverName: String,
        rawServerName: String,
        episodeName: String,
        episodeSlug: String,
        embed: String?,
        m3u8: String?,
        episodeSubtitles: List<VSMOVSubtitleTrackDto>,
        preSerializedMovieSubsElements: String?,
    ) {
        sb.append("{\"serverName\":")
        NguonCParser.appendJsonQuoted(sb, serverName)
        if (rawServerName != serverName) {
            sb.append(",\"rawServerName\":")
            NguonCParser.appendJsonQuoted(sb, rawServerName)
        }
        sb.append(",\"episodeName\":")
        NguonCParser.appendJsonQuoted(sb, episodeName)
        sb.append(",\"episodeSlug\":")
        NguonCParser.appendJsonQuoted(sb, episodeSlug)
        sb.append(",\"embed\":")
        NguonCParser.appendJsonNullableString(sb, embed)
        sb.append(",\"m3u8\":")
        NguonCParser.appendJsonNullableString(sb, m3u8)
        if (episodeSubtitles.isNotEmpty() || preSerializedMovieSubsElements != null) {
            sb.append(",\"apiSubtitles\":[")
            var wroteAny = false
            if (episodeSubtitles.isNotEmpty()) {
                wroteAny = appendVsmovSubtitleTrackListElements(sb, episodeSubtitles)
            }
            if (!preSerializedMovieSubsElements.isNullOrEmpty()) {
                if (wroteAny) sb.append(',')
                sb.append(preSerializedMovieSubsElements)
            }
            sb.append(']')
        }
        sb.append('}')
    }

    private fun appendVsmovSubtitleTrackListElements(
        sb: StringBuilder,
        tracks: List<VSMOVSubtitleTrackDto>,
    ): Boolean {
        var count = 0
        for (t in tracks) {
            if (count > 0) sb.append(',')
            sb.append('{')
            var fieldCount = 0
            fun writeOpt(name: String, v: String?) {
                if (v.isNullOrEmpty()) return
                if (fieldCount > 0) sb.append(',')
                sb.append('"').append(name).append("\":")
                NguonCParser.appendJsonQuoted(sb, v)
                fieldCount++
            }
            writeOpt("name", t.name)
            writeOpt("label", t.label)
            writeOpt("type", t.type)
            writeOpt("url", t.url)
            writeOpt("file", t.file)
            writeOpt("src", t.src)
            writeOpt("code", t.code)
            writeOpt("lang", t.lang)
            writeOpt("srclang", t.srclang)
            writeOpt("filename", t.filename)
            sb.append('}')
            count++
        }
        return count > 0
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

        private fun isVietnameseSubtitleLanguage(rawLang: String?): Boolean {
            val folded = NguonCParser.foldVietnameseAscii(rawLang)
            if (folded.isEmpty()) return false
            return folded == "vi" ||
                folded == "vie" ||
                folded.contains("tieng viet") ||
                folded.contains("vietnamese") ||
                folded.contains("vietsub")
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
    }
}
