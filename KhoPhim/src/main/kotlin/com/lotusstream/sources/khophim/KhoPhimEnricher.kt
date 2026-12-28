package com.lotusstream.sources.khophim

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import com.lotusstream.CinemetaMeta
import com.lotusstream.CinemetaResponse
import com.lotusstream.NguonCApi
import com.lotusstream.NguonCParser
import com.lotusstream.TmdbContentRatingsEnvelope
import com.lotusstream.TmdbCreditsResponse
import com.lotusstream.TmdbAggregateCreditsResponse
import com.lotusstream.TmdbEpisodeItem
import com.lotusstream.TmdbMediaResponse
import com.lotusstream.TmdbReleaseDatesEnvelope
import com.lotusstream.TmdbSeasonDetailResponse
import com.lotusstream.TmdbSeasonSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.URLEncoder
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Dedicated external metadata enricher (TMDB v3 + Cinemeta) for KhoPhim.
 *
 * Solves KhoPhim-specific metadata gaps without modifying `shared/`:
 * 1. Exact TMDB matching even when KhoPhim omits `tmdb_id`:
 *    - Strips `(Season N)` / `(Phần N)` suffixes from `origin_name` and `title`.
 *    - Searches bilingual (`origin_name` + Vietnamese `title`, plus root title before `:`) without
 *      falsely filtering multi-season series by a later season's release year.
 *    - Verifies candidates using exact TMDB image filename hashes (`poster_path` / `backdrop_path`)
 *      from KhoPhim's `poster_url` / `backdrop_url` / `other_seasons`, plus title & premiere year scoring.
 * 2. Standardized Vietnamese Age Rating (`contentRating`: `P`, `K`, `T13`, `T16`, `T18`) via TMDB
 *    `release_dates` (Movies) and `content_ratings` (TV Series).
 * 3. Bilingual Per-Episode Metadata (`vi-VN` + `en-US` + Cinemeta + TMDB `season/0` Specials fallback):
 *    - Fills missing Vietnamese episode titles AND missing Vietnamese episode `overview` descriptions
 *      with `en-US` / Cinemeta synopses so episodes consistently carry titles, descriptions, 16:9 stills,
 *      ratings, air dates, and runtimes.
 * 4. Movie/Series `overview` fallback (`vi-VN` -> `en-US` -> Cinemeta) when KhoPhim's `description`
 *    is null or `"Nội dung đang được cập nhật"`.
 */
class KhoPhimEnricher(
    private val httpFetcher: (suspend (url: String, headers: Map<String, String>, timeoutSec: Long) -> NguonCApi.HttpResult)? = null,
) {

    data class EnrichedMeta(
        val tmdbId: Int? = null,
        val imdbId: String? = null,
        val contentRating: String? = null,
        val overview: String? = null,
        val genres: List<String> = emptyList(),
        val scoreOutOf10: Double? = null,
        val backdropUrl: String? = null,
        val actors: List<ActorData> = emptyList(),
        val episodesByNumber: Map<Int, NguonCParser.EpisodeMeta> = emptyMap(),
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class RichTmdbSearchResponse(
        @JsonProperty("results") val results: List<RichTmdbSearchItem>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class RichTmdbSearchItem(
        @JsonProperty("id") val id: Int? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("original_title") val originalTitle: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("original_name") val originalName: String? = null,
        @JsonProperty("poster_path") val posterPath: String? = null,
        @JsonProperty("backdrop_path") val backdropPath: String? = null,
        @JsonProperty("release_date") val releaseDate: String? = null,
        @JsonProperty("first_air_date") val firstAirDate: String? = null,
        @JsonProperty("vote_count") val voteCount: Int? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class TmdbExternalIdsDto(
        @JsonProperty("imdb_id") val imdbId: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class TmdbGenreDto(
        @JsonProperty("id") val id: Int? = null,
        @JsonProperty("name") val name: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class RichTmdbMediaDto(
        @JsonProperty("id") val id: Int? = null,
        @JsonProperty("adult") val adult: Boolean? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("original_title") val originalTitle: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("original_name") val originalName: String? = null,
        @JsonProperty("overview") val overview: String? = null,
        @JsonProperty("poster_path") val posterPath: String? = null,
        @JsonProperty("backdrop_path") val backdropPath: String? = null,
        @JsonProperty("release_date") val releaseDate: String? = null,
        @JsonProperty("first_air_date") val firstAirDate: String? = null,
        @JsonProperty("imdb_id") val imdbId: String? = null,
        @JsonProperty("external_ids") val externalIds: TmdbExternalIdsDto? = null,
        @JsonProperty("genres") val genres: List<TmdbGenreDto>? = null,
        @JsonProperty("runtime") val runtime: Int? = null,
        @JsonProperty("episode_run_time") val episodeRunTime: List<Int>? = null,
        @JsonProperty("last_episode_to_air") val lastEpisodeToAir: TmdbEpisodeItem? = null,
        @JsonProperty("seasons") val seasons: List<TmdbSeasonSummary>? = null,
        @JsonProperty("vote_average") val voteAverage: Double? = null,
        @JsonProperty("vote_count") val voteCount: Int? = null,
        @JsonProperty("credits") val credits: TmdbCreditsResponse? = null,
        @JsonProperty("aggregate_credits") val aggregateCredits: TmdbAggregateCreditsResponse? = null,
        @JsonProperty("release_dates") val releaseDates: TmdbReleaseDatesEnvelope? = null,
        @JsonProperty("content_ratings") val contentRatings: TmdbContentRatingsEnvelope? = null,
    ) {
        fun toSharedTmdbMedia(): TmdbMediaResponse = TmdbMediaResponse(
            id = id,
            adult = adult,
            title = title,
            originalTitle = originalTitle,
            name = name,
            originalName = originalName,
            overview = overview,
            backdropPath = backdropPath,
            releaseDate = releaseDate,
            firstAirDate = firstAirDate,
            imdbId = imdbId ?: externalIds?.imdbId,
            runtime = runtime,
            episodeRunTime = episodeRunTime,
            lastEpisodeToAir = lastEpisodeToAir,
            seasons = seasons,
            voteAverage = voteAverage,
            voteCount = voteCount,
            credits = credits,
            aggregateCredits = aggregateCredits,
            releaseDates = releaseDates,
            contentRatings = contentRatings,
        )
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class RichCinemetaMeta(
        @JsonProperty("imdbRating") val imdbRating: String? = null,
        @JsonProperty("certification") val certification: String? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("videos") val videos: List<com.lotusstream.CinemetaVideoItem>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class RichCinemetaEnvelope(
        @JsonProperty("meta") val meta: RichCinemetaMeta? = null,
    )

    private data class CachedEnrichment(
        val value: EnrichedMeta,
        val expiresAtMs: Long,
    )

    private class ParsedHttpEntry(
        @Volatile var body: String?,
        val expiresAtMs: Long,
        @Volatile var parsed: Any? = null,
    )

    internal data class KhoPhimListHint(
        val title: String?,
        val originName: String?,
        val year: Int?,
        val likelyIsSeries: Boolean,
        val imageHashes: Set<String>,
    )

    private val enrichCacheLock = Any()
    private val enrichCache = object : LinkedHashMap<String, CachedEnrichment>(48, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedEnrichment>?): Boolean {
            return size > MAX_ENRICH_CACHE_ENTRIES
        }
    }

    private val httpCacheLock = Any()
    private val httpCache = object : LinkedHashMap<String, ParsedHttpEntry>(96, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ParsedHttpEntry>?): Boolean {
            return size > MAX_HTTP_CACHE_ENTRIES
        }
    }

    private val hintLock = Any()
    private val listHints = object : LinkedHashMap<String, KhoPhimListHint>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, KhoPhimListHint>?): Boolean {
            return size > MAX_LIST_HINTS
        }
    }

    private val inFlightLock = Any()
    private val inFlightEnrich = HashMap<String, Deferred<EnrichedMeta>>()
    private val inFlightHttp = HashMap<String, Deferred<ParsedHttpEntry?>>()

    @Volatile
    private var ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val headers = mapOf(
        "Accept" to "application/json",
        "User-Agent" to NguonCApi.USER_AGENT,
    )

    private fun ensureIoScope(): CoroutineScope {
        val current = ioScope
        if (current.isActive) return current
        synchronized(inFlightLock) {
            val recheck = ioScope
            if (recheck.isActive) return recheck
            return CoroutineScope(SupervisorJob() + Dispatchers.IO).also { ioScope = it }
        }
    }

    fun close() {
        synchronized(inFlightLock) {
            inFlightEnrich.clear()
            inFlightHttp.clear()
            ioScope.cancel()
        }
        synchronized(enrichCacheLock) {
            enrichCache.clear()
        }
        synchronized(httpCacheLock) {
            httpCache.clear()
        }
        synchronized(hintLock) {
            listHints.clear()
        }
    }

    internal fun buildHintForItem(
        item: KhoPhimMovieListItemDto,
        yearVal: Int?,
        likelyIsSeries: Boolean,
    ): KhoPhimListHint {
        val hashes = HashSet<String>(4)
        extractImageFilename(item.resolvedPosterString())?.let { hashes.add(it) }
        extractImageFilename(item.resolvedThumbString())?.let { hashes.add(it) }
        extractImageFilename(item.resolvedBackdropString())?.let { hashes.add(it) }
        extractImageFilename(item.resolvedImageString())?.let { hashes.add(it) }
        return KhoPhimListHint(
            title = item.title,
            originName = item.originName,
            year = yearVal,
            likelyIsSeries = likelyIsSeries,
            imageHashes = hashes,
        )
    }

    internal fun recordPrecomputedHints(entries: List<Pair<String, KhoPhimListHint>>) {
        if (entries.isEmpty()) return
        synchronized(hintLock) {
            for ((slug, hint) in entries) {
                listHints[slug] = hint
            }
        }
    }

    /**
     * Records lightweight title + TMDB image hash hints from KhoPhim catalog/search items
     * so `load(url)` can overlap TMDB candidate search concurrently with `api.getMovieDetail(url)`.
     */
    fun recordListHints(items: List<KhoPhimMovieListItemDto>?, catalogPath: String? = null) {
        if (items.isNullOrEmpty()) return
        val catalogLower = catalogPath?.lowercase(Locale.ROOT).orEmpty()
        val catalogIsMovie = catalogLower.contains("movie_type/phim-le")
        val catalogIsSeries = catalogLower.contains("movie_type/phim-bo") ||
            catalogLower.contains("chuong-trinh-truyen-h") ||
            catalogLower.contains("talk-show")
        synchronized(hintLock) {
            for (item in items) {
                val slug = item.slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: continue
                val likelySeries = KhoPhimParser.classifyListItemIsSeriesFlags(item, catalogIsMovie, catalogIsSeries)
                listHints[slug] = buildHintForItem(
                    item = item,
                    yearVal = NguonCParser.parseYear(item.year),
                    likelyIsSeries = likelySeries,
                )
            }
        }
    }

    /**
     * Pre-warms TMDB candidate search in parallel with `api.getMovieDetail(url)` when a card hint exists.
     * Shares `httpCache` and `inFlightHttp` so `findBestTmdbMatch` hits 0ms cached responses with zero duplicate requests.
     */
    fun prewarmFromListHint(slugOrUrl: String) {
        val slug = KhoPhimParser.extractMovieSlug(slugOrUrl)?.lowercase(Locale.ROOT) ?: return
        val hint = synchronized(hintLock) { listHints[slug] } ?: return
        if (!hint.likelyIsSeries) return
        val cleanOrigin = stripSeasonSuffix(hint.originName)
        val cleanTitle = stripSeasonSuffix(hint.title)
        val queries = buildSearchQueryCandidates(cleanOrigin, cleanTitle).take(3)
        if (queries.isEmpty()) return

        val scope = ensureIoScope()
        for (q in queries) {
            scope.launch {
                runCatching { searchTmdbCandidates("tv", q) }
            }
        }
    }

    /**
     * Overlaps TMDB search, `vi-VN` media details, `en-US`/Cinemeta metadata, AND primary TV season episodes
     * concurrently while KhoPhim's `GET /movies/{raw_movie_id}/episodes` is still in flight!
     * Awaits [preparedEpisodesDeferred] only at the final episode reconciliation stage.
     */
    internal suspend fun fetchEnrichedMetaConcurrent(
        detail: KhoPhimMovieDetailDto,
        preliminaryIsSeries: Boolean,
        preparedEpisodesDeferred: Deferred<List<KhoPhimParser.PreparedKhoPhimEpisode>>,
    ): Pair<Boolean, EnrichedMeta> {
        if (preparedEpisodesDeferred.isCompleted) {
            val completedEps = preparedEpisodesDeferred.await()
            val finalSeries = KhoPhimParser.classifyDetailIsSeriesPrepared(detail, completedEps)
            return finalSeries to fetchEnrichedMetaPrepared(detail, completedEps, finalSeries)
        }

        val slugLower = detail.slug?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val targetSeason = inferKhoPhimTargetSeason(detail)
        val preferredType = if (preliminaryIsSeries) "tv" else "movie"
        val alternateType = if (preliminaryIsSeries) "movie" else "tv"

        val knownTmdbImageHashes = collectTmdbImageFilenames(detail)
        val detailYear = NguonCParser.parseYear(detail.year)
        val season1Year = detail.otherSeasons
            ?.firstOrNull { it.seasonNumber == 1 }
            ?.let { NguonCParser.parseYear(it.year) }
            ?: if (targetSeason == 1) detailYear else null

        // Stage 1 (runs concurrently with KhoPhim `/episodes` HTTP call!): resolve TMDB ID & `vi-VN` media
        val match = findBestTmdbMatch(
            detail = detail,
            preferredType = preferredType,
            alternateType = alternateType,
            knownImageHashes = knownTmdbImageHashes,
            detailYear = detailYear,
            season1Year = season1Year,
            targetSeason = targetSeason,
        )

        val khoPhimHasActors = KhoPhimParser.hasAnyNamedPerson(detail)
        val preloadedMediaVi = match?.let { (resolvedType, resolvedTmdbId) ->
            fetchRichTmdbMedia(resolvedType, resolvedTmdbId, "vi-VN", includeCredits = !khoPhimHasActors)
        }

        // If `resolvedType == "tv"`, even kick off the primary TMDB season `vi-VN` fetch on ioScope before awaiting episodes!
        if (match != null && match.first == "tv" && preloadedMediaVi != null) {
            val positiveSummaries = preloadedMediaVi.seasons.orEmpty()
                .filter { (it.seasonNumber ?: 0) > 0 }
                .sortedBy { it.seasonNumber }
            val positiveSeasonNums = positiveSummaries.mapNotNull { it.seasonNumber }.distinct()
            val resolvedSeasonNum = resolveBestTmdbSeasonNumber(
                detail = detail,
                targetSeason = targetSeason,
                positiveSummaries = positiveSummaries,
                positiveSeasonNums = positiveSeasonNums,
                detailYear = detailYear,
            )
            if (resolvedSeasonNum != null) {
                ensureIoScope().launch {
                    runCatching { fetchTmdbSeason(match.second, resolvedSeasonNum, "vi-VN") }
                }
            }
        }

        val preparedEpisodes = preparedEpisodesDeferred.await()
        val finalIsSeries = KhoPhimParser.classifyDetailIsSeriesPrepared(detail, preparedEpisodes)

        val cacheKey = "$slugLower|$finalIsSeries|s$targetSeason|e${preparedEpisodes.size}"
        val now = System.currentTimeMillis()
        synchronized(enrichCacheLock) {
            val hit = enrichCache[cacheKey]
            if (hit != null && now < hit.expiresAtMs) {
                return finalIsSeries to hit.value
            }
        }

        val resolvedMeta = finishEnrichedMetaWithPreloaded(
            detail = detail,
            preparedEpisodes = preparedEpisodes,
            isSeries = finalIsSeries,
            targetSeason = targetSeason,
            detailYear = detailYear,
            match = match,
            mediaVi = preloadedMediaVi,
            khoPhimHasActors = khoPhimHasActors,
        )
        synchronized(enrichCacheLock) {
            enrichCache[cacheKey] = CachedEnrichment(
                value = resolvedMeta,
                expiresAtMs = System.currentTimeMillis() + ENRICH_TTL_MS,
            )
        }
        return finalIsSeries to resolvedMeta
    }

    suspend fun fetchEnrichedMeta(
        detail: KhoPhimMovieDetailDto,
        episodes: List<KhoPhimEpisodeDto>,
        isSeries: Boolean,
    ): EnrichedMeta {
        val prepared = KhoPhimParser.prepareSortedEpisodes(episodes)
        return fetchEnrichedMetaPrepared(detail, prepared, isSeries)
    }

    internal suspend fun fetchEnrichedMetaPrepared(
        detail: KhoPhimMovieDetailDto,
        preparedEpisodes: List<KhoPhimParser.PreparedKhoPhimEpisode>,
        isSeries: Boolean,
    ): EnrichedMeta {
        val slug = detail.slug?.trim().orEmpty()
        val targetSeason = inferKhoPhimTargetSeason(detail)
        val maxEpCount = preparedEpisodes.size
        val cacheKey = "${slug.lowercase(Locale.ROOT)}|$isSeries|s$targetSeason|e$maxEpCount"

        val now = System.currentTimeMillis()
        synchronized(enrichCacheLock) {
            val hit = enrichCache[cacheKey]
            if (hit != null && now < hit.expiresAtMs) {
                return hit.value
            }
        }

        var immediate: EnrichedMeta? = null
        val deferred: Deferred<EnrichedMeta>? = synchronized(inFlightLock) {
            val recheckNow = System.currentTimeMillis()
            synchronized(enrichCacheLock) {
                val hit = enrichCache[cacheKey]
                if (hit != null && recheckNow < hit.expiresAtMs) {
                    immediate = hit.value
                    return@synchronized null
                }
            }
            inFlightEnrich[cacheKey] ?: run {
                lateinit var created: Deferred<EnrichedMeta>
                created = ensureIoScope().async {
                    try {
                        resolveEnrichedMetaPrepared(detail, preparedEpisodes, isSeries, targetSeason).also { res ->
                            synchronized(enrichCacheLock) {
                                enrichCache[cacheKey] = CachedEnrichment(
                                    value = res,
                                    expiresAtMs = System.currentTimeMillis() + ENRICH_TTL_MS,
                                )
                            }
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        logError(e)
                        EnrichedMeta()
                    } finally {
                        synchronized(inFlightLock) {
                            if (inFlightEnrich[cacheKey] === created) {
                                inFlightEnrich.remove(cacheKey)
                            }
                        }
                    }
                }
                inFlightEnrich[cacheKey] = created
                created
            }
        }

        immediate?.let { return it }
        return try {
            deferred?.await() ?: EnrichedMeta()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            EnrichedMeta()
        }
    }

    private suspend fun resolveEnrichedMetaPrepared(
        detail: KhoPhimMovieDetailDto,
        preparedEpisodes: List<KhoPhimParser.PreparedKhoPhimEpisode>,
        isSeries: Boolean,
        targetSeason: Int,
    ): EnrichedMeta {
        val preferredType = if (isSeries) "tv" else "movie"
        val alternateType = if (isSeries) "movie" else "tv"

        val knownTmdbImageHashes = collectTmdbImageFilenames(detail)
        val detailYear = NguonCParser.parseYear(detail.year)
        val season1Year = detail.otherSeasons
            ?.firstOrNull { it.seasonNumber == 1 }
            ?.let { NguonCParser.parseYear(it.year) }
            ?: if (targetSeason == 1) detailYear else null

        val match = findBestTmdbMatch(
            detail = detail,
            preferredType = preferredType,
            alternateType = alternateType,
            knownImageHashes = knownTmdbImageHashes,
            detailYear = detailYear,
            season1Year = season1Year,
            targetSeason = targetSeason,
        )

        val khoPhimHasActors = KhoPhimParser.hasAnyNamedPerson(detail)
        val mediaVi = match?.let { (resolvedType, resolvedTmdbId) ->
            fetchRichTmdbMedia(resolvedType, resolvedTmdbId, "vi-VN", includeCredits = !khoPhimHasActors)
        }
        return finishEnrichedMetaWithPreloaded(
            detail = detail,
            preparedEpisodes = preparedEpisodes,
            isSeries = isSeries,
            targetSeason = targetSeason,
            detailYear = detailYear,
            match = match,
            mediaVi = mediaVi,
            khoPhimHasActors = khoPhimHasActors,
        )
    }

    private suspend fun finishEnrichedMetaWithPreloaded(
        detail: KhoPhimMovieDetailDto,
        preparedEpisodes: List<KhoPhimParser.PreparedKhoPhimEpisode>,
        isSeries: Boolean,
        targetSeason: Int,
        detailYear: Int?,
        match: Pair<String, Int>?,
        mediaVi: RichTmdbMediaDto?,
        khoPhimHasActors: Boolean,
    ): EnrichedMeta {
        val rawGenreNames = detail.genres.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }
        val rawMovieTypeNames = detail.movieTypes.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }
        val ratingHintLabels = rawGenreNames + rawMovieTypeNames
        if (match == null) {
            val fallbackRating = NguonCParser.extractNormalizedContentRating(null, ratingHintLabels)
            return EnrichedMeta(contentRating = fallbackRating)
        }

        val (resolvedType, resolvedTmdbId) = match
        if (mediaVi == null) {
            val fallbackRating = NguonCParser.extractNormalizedContentRating(null, ratingHintLabels)
            return EnrichedMeta(tmdbId = resolvedTmdbId, contentRating = fallbackRating)
        }

        val sharedMediaVi = mediaVi.toSharedTmdbMedia()
        val imdbId = (mediaVi.externalIds?.imdbId ?: mediaVi.imdbId)
            ?.trim()
            ?.takeIf { IMDB_ID_REGEX.matches(it) }

        val tmdbGenres = mediaVi.genres.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }
        val combinedGenresForRating = (if (rawGenreNames.isNotEmpty()) rawGenreNames else tmdbGenres) + rawMovieTypeNames
        val tmdbContentRating = NguonCParser.extractNormalizedContentRating(sharedMediaVi, combinedGenresForRating)
        val tmdbScore = mediaVi.voteAverage?.takeIf { it in 0.1..10.0 && (mediaVi.voteCount ?: 0) > 0 }

        val viOverview = KhoPhimParser.cleanKhoPhimDescription(mediaVi.overview)
        val khoPhimHasDescription = KhoPhimParser.cleanKhoPhimDescription(detail.description) != null
        val skipEnAndCinemeta = khoPhimHasActors && khoPhimHasDescription
        val needsEnOverview = !khoPhimHasDescription && viOverview == null
        val hasAnyScore = tmdbScore != null || ((detail.voteAverage ?: 0.0) in 0.1..10.0)
        val needsCinemeta = !skipEnAndCinemeta && imdbId != null && (
            !hasAnyScore ||
                tmdbContentRating == null ||
                needsEnOverview
            )

        val (mediaEn, seasonEpisodes, cinemeta) = coroutineScope {
            val enDeferred = async {
                if (skipEnAndCinemeta) {
                    null
                } else {
                    when {
                        needsEnOverview -> fetchRichTmdbMedia(resolvedType, resolvedTmdbId, "en-US", includeCredits = !khoPhimHasActors)
                        !khoPhimHasActors -> fetchTmdbCreditsOnly(resolvedType, resolvedTmdbId, "en-US")
                        else -> null
                    }
                }
            }
            val epsDeferred = async {
                if (isSeries && resolvedType == "tv") {
                    fetchTvSeasonEpisodesBilingual(
                        detail = detail,
                        preparedEpisodes = preparedEpisodes,
                        tmdbId = resolvedTmdbId,
                        mediaVi = mediaVi,
                        targetSeason = targetSeason,
                        detailYear = detailYear,
                        allowEnglishFallback = !skipEnAndCinemeta,
                    )
                } else {
                    emptyMap()
                }
            }
            val cmDeferred = async {
                if (needsCinemeta) {
                    fetchRichCinemeta(imdbId, isSeries = resolvedType == "tv")
                } else {
                    null
                }
            }
            Triple(enDeferred.await(), epsDeferred.await(), cmDeferred.await())
        }

        val mergedEpisodes = if (isSeries && resolvedType == "tv") {
            mergeCinemetaAndInlineEpisodeFallbacks(
                base = seasonEpisodes,
                cinemeta = cinemeta,
                preparedEpisodes = preparedEpisodes,
                targetSeason = targetSeason,
            )
        } else {
            emptyMap()
        }

        val contentRating = tmdbContentRating
            ?: NguonCParser.normalizeAgeRatingLabel(cinemeta?.certification)

        val bestOverview = viOverview
            ?: KhoPhimParser.cleanKhoPhimDescription(mediaEn?.overview)
            ?: KhoPhimParser.cleanKhoPhimDescription(cinemeta?.description)

        val cmScore = cinemeta?.imdbRating?.trim()?.toDoubleOrNull()?.takeIf { it in 0.1..10.0 }
        val finalScore = tmdbScore ?: cmScore

        val backdropUrl = mediaVi.backdropPath?.trim()?.takeIf { it.isNotBlank() }?.let { p ->
            if (p.startsWith("http", ignoreCase = true)) p else "$TMDB_EPISODE_STILL_BASE_URL/${p.trimStart('/')}"
        }

        val fallbackActors = if (!khoPhimHasActors) {
            buildFallbackTmdbActors(mediaVi, mediaEn)
        } else {
            emptyList()
        }

        return EnrichedMeta(
            tmdbId = resolvedTmdbId,
            imdbId = imdbId,
            contentRating = contentRating,
            overview = bestOverview,
            genres = tmdbGenres,
            scoreOutOf10 = finalScore,
            backdropUrl = backdropUrl,
            actors = fallbackActors,
            episodesByNumber = mergedEpisodes,
        )
    }

    private fun buildSearchQueryCandidates(
        cleanOrigin: String?,
        cleanTitle: String?,
    ): LinkedHashSet<String> {
        val queries = LinkedHashSet<String>(4)
        if (!cleanOrigin.isNullOrBlank()) queries.add(cleanOrigin)
        if (!cleanTitle.isNullOrBlank()) queries.add(cleanTitle)

        // Add root title before ':' if present (e.g. "Harry Potter and the Philosopher's Stone" -> "Harry Potter")
        for (base in listOfNotNull(cleanOrigin, cleanTitle)) {
            for (sep in listOf(":", " - ", " – ")) {
                if (base.contains(sep)) {
                    val prefix = base.substringBefore(sep).trim()
                    if (prefix.length >= 4) queries.add(prefix)
                }
            }
        }
        return queries
    }

    private suspend fun findBestTmdbMatch(
        detail: KhoPhimMovieDetailDto,
        preferredType: String,
        alternateType: String,
        knownImageHashes: Set<String>,
        detailYear: Int?,
        season1Year: Int?,
        targetSeason: Int,
    ): Pair<String, Int>? {
        val cleanOrigin = stripSeasonSuffix(detail.originName)
        val cleanTitle = stripSeasonSuffix(detail.title)
        val queries = buildSearchQueryCandidates(cleanOrigin, cleanTitle)

        if (queries.isEmpty()) return null

        val primaryQueries = queries.take(3)
        val primaryCandidates = coroutineScope {
            primaryQueries.map { q ->
                async { searchTmdbCandidates(preferredType, q) }
            }.map { it.await() }.flatten()
        }

        val bestPrimary = scoreAndPickBestCandidate(
            candidates = primaryCandidates,
            cleanOrigin = cleanOrigin,
            cleanTitle = cleanTitle,
            knownImageHashes = knownImageHashes,
            detailYear = detailYear,
            season1Year = season1Year,
            targetSeason = targetSeason,
        )
        if (bestPrimary != null && bestPrimary.second >= CONFIDENT_MATCH_SCORE) {
            return preferredType to bestPrimary.first
        }

        // Try remaining root-prefix queries + alternate mediaType (e.g. TV Movie / OVA tagged as tv vs movie)
        val secondaryCandidates = coroutineScope {
            val extraPrimary = queries.drop(3).take(2).map { q ->
                async { searchTmdbCandidates(preferredType, q) }
            }
            val altJobs = queries.take(2).map { q ->
                async { searchTmdbCandidates(alternateType, q) }
            }
            val extraRes = extraPrimary.map { preferredType to it.await() }
            val altRes = altJobs.map { alternateType to it.await() }
            extraRes + altRes
        }

        var bestOverallType = preferredType
        var bestOverallId = bestPrimary?.first
        var bestOverallScore = bestPrimary?.second ?: Int.MIN_VALUE

        for ((type, list) in secondaryCandidates) {
            val picked = scoreAndPickBestCandidate(
                candidates = list,
                cleanOrigin = cleanOrigin,
                cleanTitle = cleanTitle,
                knownImageHashes = knownImageHashes,
                detailYear = detailYear,
                season1Year = season1Year,
                targetSeason = targetSeason,
            )
            if (picked != null && picked.second > bestOverallScore) {
                bestOverallType = type
                bestOverallId = picked.first
                bestOverallScore = picked.second
            }
        }

        return if (bestOverallId != null && bestOverallScore >= MIN_PLAUSIBLE_MATCH_SCORE) {
            bestOverallType to bestOverallId
        } else {
            null
        }
    }

    private fun scoreAndPickBestCandidate(
        candidates: List<RichTmdbSearchItem>,
        cleanOrigin: String?,
        cleanTitle: String?,
        knownImageHashes: Set<String>,
        detailYear: Int?,
        season1Year: Int?,
        targetSeason: Int,
    ): Pair<Int, Int>? {
        if (candidates.isEmpty()) return null
        val foldedOrigin = NguonCParser.foldVietnameseAscii(cleanOrigin)
        val foldedTitle = NguonCParser.foldVietnameseAscii(cleanTitle)
        val targetTitles = listOf(foldedOrigin, foldedTitle).filter { it.isNotEmpty() }

        var bestId: Int? = null
        var bestScore = Int.MIN_VALUE
        val seenIds = HashSet<Int>()

        for (c in candidates) {
            val id = c.id?.takeIf { it > 0 } ?: continue
            if (!seenIds.add(id)) continue

            var score = 0

            // 1. Cryptographic TMDB image hash match (100% deterministic match when KhoPhim uses image.tmdb.org)
            val posterHash = extractImageFilename(c.posterPath)
            val backdropHash = extractImageFilename(c.backdropPath)
            if ((posterHash != null && posterHash in knownImageHashes) ||
                (backdropHash != null && backdropHash in knownImageHashes)
            ) {
                score += 1000
            }

            // 2. Normalized title similarity
            val candidateTitles = listOfNotNull(c.title, c.originalTitle, c.name, c.originalName)
                .map { NguonCParser.foldVietnameseAscii(stripSeasonSuffix(it)) }
                .filter { it.isNotEmpty() }

            var bestTitleBonus = 0
            for (dt in targetTitles) {
                for (ct in candidateTitles) {
                    val bonus = when {
                        dt == ct -> 130
                        dt.length >= 4 && ct.length >= 4 && (dt.contains(ct) || ct.contains(dt)) -> 75
                        else -> 0
                    }
                    if (bonus > bestTitleBonus) bestTitleBonus = bonus
                }
            }
            score += bestTitleBonus

            // 3. Release / first_air_date year proximity
            val candYear = NguonCParser.parseYear(c.firstAirDate ?: c.releaseDate)
            val refYear = season1Year ?: if (targetSeason == 1) detailYear else null
            if (candYear != null && refYear != null) {
                val diff = kotlin.math.abs(candYear - refYear)
                score += when {
                    diff == 0 -> 90
                    diff == 1 -> 55
                    diff == 2 -> 15
                    else -> -70
                }
            } else if (candYear != null && detailYear != null && targetSeason > 1) {
                // For Season N > 1, Season 1 premiere must not be years after Season N
                if (candYear <= detailYear + 1) score += 25 else score -= 50
            } else if (candYear == null) {
                score -= 25 // Penalize empty stub records with no air date
            }

            // 4. Non-stub record bonus
            if (!c.posterPath.isNullOrBlank()) score += 10
            if ((c.voteCount ?: 0) > 0) score += 10

            if (score > bestScore) {
                bestScore = score
                bestId = id
            }
        }

        return if (bestId != null) bestId to bestScore else null
    }

    private suspend fun fetchTvSeasonEpisodesBilingual(
        detail: KhoPhimMovieDetailDto,
        preparedEpisodes: List<KhoPhimParser.PreparedKhoPhimEpisode>,
        tmdbId: Int,
        mediaVi: RichTmdbMediaDto,
        targetSeason: Int,
        detailYear: Int?,
        allowEnglishFallback: Boolean = true,
    ): Map<Int, NguonCParser.EpisodeMeta> {
        val positiveSummaries = mediaVi.seasons.orEmpty()
            .filter { (it.seasonNumber ?: 0) > 0 }
            .sortedBy { it.seasonNumber }
        val positiveSeasonNums = positiveSummaries.mapNotNull { it.seasonNumber }.distinct()

        val resolvedSeasonNum = resolveBestTmdbSeasonNumber(
            detail = detail,
            targetSeason = targetSeason,
            positiveSummaries = positiveSummaries,
            positiveSeasonNums = positiveSeasonNums,
            detailYear = detailYear,
        )

        val loadedPrimary = resolvedSeasonNum?.let {
            fetchSingleSeasonMergedBilingual(tmdbId, it, allowEnglishFallback)
        }
        val result = LinkedHashMap<Int, NguonCParser.EpisodeMeta>()

        var maxKhoPhimEp = 0
        var hasInlineSubtitles = false
        for (prep in preparedEpisodes) {
            val n = prep.spec.episodeNumber
            if (n != null && n > maxKhoPhimEp) maxKhoPhimEp = n
            if (!prep.inlineSubtitle.isNullOrBlank()) hasInlineSubtitles = true
        }
        if (maxKhoPhimEp <= 0) maxKhoPhimEp = preparedEpisodes.size

        if (loadedPrimary != null && loadedPrimary.isNotEmpty()) {
            result.putAll(loadedPrimary)
            val highestPrimary = loadedPrimary.keys.maxOrNull() ?: 0

            // Continuous episode numbering across TMDB seasons (e.g. KhoPhim lists 1..24 while TMDB splits S1=1..12, S2=1..12)
            if (resolvedSeasonNum == 1 && highestPrimary > 0 && maxKhoPhimEp > highestPrimary) {
                var offset = highestPrimary
                for (nextSeason in positiveSeasonNums.filter { it > 1 }.take(2)) {
                    if (offset >= maxKhoPhimEp) break
                    val nextLoaded = fetchSingleSeasonMergedBilingual(tmdbId, nextSeason, allowEnglishFallback) ?: break
                    val maxNext = nextLoaded.keys.maxOrNull() ?: break
                    for ((epN, meta) in nextLoaded) {
                        val targetEpNum = offset + epN
                        if (!result.containsKey(targetEpNum)) {
                            result[targetEpNum] = meta
                        }
                    }
                    offset += maxNext
                }
            }
        }

        // Fallback to TMDB Season 0 (Specials) when an upcoming/special season (e.g. Family Guy Season 25 Holiday Specials)
        // is not yet in `season/25` or has episodes with inline subtitles matching `season/0`!
        val hasSpecialsSummary = mediaVi.seasons.orEmpty().any { it.seasonNumber == 0 && (it.episodeCount ?: 0) > 0 }
        if (hasSpecialsSummary && (result.isEmpty() || hasInlineSubtitles)) {
            val specialsSeason = fetchSpecialsByTitleMatch(tmdbId, preparedEpisodes, allowEnglishFallback)
            for ((epN, specialMeta) in specialsSeason) {
                result[epN] = specialMeta
            }
        }

        return result
    }

    private suspend fun fetchSingleSeasonMergedBilingual(
        tmdbId: Int,
        seasonNumber: Int,
        allowEnglishFallback: Boolean = true,
    ): LinkedHashMap<Int, NguonCParser.EpisodeMeta>? {
        val viSeason = fetchTmdbSeason(tmdbId, seasonNumber, "vi-VN") ?: return null
        val viEpisodes = viSeason.episodes.orEmpty()
        if (viEpisodes.isEmpty()) return LinkedHashMap()

        // Normalize vi-VN episode titles & descriptions ONCE in a single pass!
        val cleanViTitles = arrayOfNulls<String>(viEpisodes.size)
        val cleanViDescs = arrayOfNulls<String>(viEpisodes.size)
        val viTitleNeedsLatinFlags = BooleanArray(viEpisodes.size)
        var needsEnglishFallback = false

        for (i in viEpisodes.indices) {
            val ep = viEpisodes[i]
            val epNum = ep.episodeNumber?.takeIf { it > 0 } ?: continue
            val cleanViTitle = NguonCParser.normalizeExternalEpisodeTitle(ep.name, epNum)
            val cleanViDesc = KhoPhimParser.cleanKhoPhimDescription(ep.overview)
            val titleNeedsLatin = cleanViTitle != null && NguonCParser.needsLatinScriptFallback(cleanViTitle)
            cleanViTitles[i] = cleanViTitle
            cleanViDescs[i] = cleanViDesc
            viTitleNeedsLatinFlags[i] = titleNeedsLatin
            if (allowEnglishFallback && (cleanViTitle == null || titleNeedsLatin || cleanViDesc == null || ep.stillPath.isNullOrBlank())) {
                needsEnglishFallback = true
            }
        }

        val enByEpNum: Map<Int, TmdbEpisodeItem> = if (needsEnglishFallback) {
            val enEps = fetchTmdbSeason(tmdbId, seasonNumber, "en-US")?.episodes.orEmpty()
            if (enEps.isEmpty()) {
                emptyMap()
            } else {
                val map = HashMap<Int, TmdbEpisodeItem>(enEps.size * 2)
                for (ep in enEps) {
                    val n = ep.episodeNumber
                    if (n != null && n > 0 && !map.containsKey(n)) {
                        map[n] = ep
                    }
                }
                map
            }
        } else {
            emptyMap()
        }

        val out = LinkedHashMap<Int, NguonCParser.EpisodeMeta>(viEpisodes.size)
        for (i in viEpisodes.indices) {
            val epVi = viEpisodes[i]
            val epNum = epVi.episodeNumber?.takeIf { it > 0 } ?: continue
            val epEn = if (enByEpNum.isEmpty()) null else enByEpNum[epNum]
            out[epNum] = mergeBilingualTmdbEpisodePrecleaned(
                epVi = epVi,
                epEn = epEn,
                epNum = epNum,
                cleanViTitle = cleanViTitles[i],
                viTitleNeedsLatin = viTitleNeedsLatinFlags[i],
                cleanViDesc = cleanViDescs[i],
            )
        }
        return out
    }

    private suspend fun fetchSpecialsByTitleMatch(
        tmdbId: Int,
        preparedEpisodes: List<KhoPhimParser.PreparedKhoPhimEpisode>,
        allowEnglishFallback: Boolean = true,
    ): Map<Int, NguonCParser.EpisodeMeta> {
        val specialsVi = fetchTmdbSeason(tmdbId, 0, "vi-VN")?.episodes.orEmpty()
        val specialsEn = if (allowEnglishFallback || specialsVi.isEmpty()) {
            fetchTmdbSeason(tmdbId, 0, "en-US")?.episodes.orEmpty()
        } else {
            emptyList()
        }
        val primaryList = specialsEn.ifEmpty { specialsVi }
        if (primaryList.isEmpty()) return emptyMap()
        val specialsViByNum = specialsVi
            .mapNotNull { ep -> ep.episodeNumber?.let { it to ep } }
            .toMap()
        val primaryFolded = primaryList.map { NguonCParser.foldVietnameseAscii(it.name) }

        val result = HashMap<Int, NguonCParser.EpisodeMeta>()
        for (prep in preparedEpisodes) {
            val epNum = prep.spec.episodeNumber ?: continue
            val subtitleClean = prep.inlineSubtitle
                ?.replace(SPECIAL_PREFIX_CLEAN_REGEX, "")
                ?.trim()
                ?.takeIf { it.length >= 4 }
                ?: continue
            val foldedTarget = NguonCParser.foldVietnameseAscii(subtitleClean)

            var matchedIdx = -1
            for (i in primaryList.indices) {
                val spFolded = primaryFolded[i]
                if (spFolded.isNotEmpty() && (spFolded == foldedTarget || spFolded.contains(foldedTarget) || foldedTarget.contains(spFolded))) {
                    matchedIdx = i
                    break
                }
            }
            if (matchedIdx < 0) continue
            val matchedPrimary = primaryList[matchedIdx]
            val matchedVi = matchedPrimary.episodeNumber?.let { specialsViByNum[it] } ?: matchedPrimary
            val matchedEn = if (specialsEn.isNotEmpty()) matchedPrimary else null
            val cleanViTitle = NguonCParser.normalizeExternalEpisodeTitle(matchedVi.name, epNum)
            val cleanViDesc = KhoPhimParser.cleanKhoPhimDescription(matchedVi.overview)
            result[epNum] = mergeBilingualTmdbEpisodePrecleaned(
                epVi = matchedVi,
                epEn = matchedEn,
                epNum = epNum,
                cleanViTitle = cleanViTitle,
                viTitleNeedsLatin = cleanViTitle != null && NguonCParser.needsLatinScriptFallback(cleanViTitle),
                cleanViDesc = cleanViDesc,
            )
        }
        return result
    }

    private fun mergeBilingualTmdbEpisodePrecleaned(
        epVi: TmdbEpisodeItem,
        epEn: TmdbEpisodeItem?,
        epNum: Int?,
        cleanViTitle: String?,
        viTitleNeedsLatin: Boolean,
        cleanViDesc: String?,
    ): NguonCParser.EpisodeMeta {
        val resolvedTitle = if (cleanViTitle != null && !viTitleNeedsLatin) {
            cleanViTitle
        } else {
            val cleanEnTitle = if (epEn != null) NguonCParser.normalizeExternalEpisodeTitle(epEn.name, epNum) else null
            when {
                cleanEnTitle != null && !NguonCParser.needsLatinScriptFallback(cleanEnTitle) -> cleanEnTitle
                else -> cleanViTitle ?: cleanEnTitle
            }
        }

        // Field-level description fallback: Vietnamese overview first, English overview when Vietnamese is empty!
        val resolvedDescription = cleanViDesc
            ?: if (epEn != null) KhoPhimParser.cleanKhoPhimDescription(epEn.overview) else null

        val stillPath = epVi.stillPath?.trim()?.takeIf { it.isNotBlank() }
            ?: epEn?.stillPath?.trim()?.takeIf { it.isNotBlank() }
        val stillUrl = stillPath?.let { path ->
            if (path.startsWith("http", ignoreCase = true)) path else "$TMDB_EPISODE_STILL_BASE_URL/${path.trimStart('/')}"
        }

        val score = epVi.voteAverage?.takeIf { it in 0.1..10.0 && (epVi.voteCount ?: 0) > 0 }
            ?: epEn?.voteAverage?.takeIf { it in 0.1..10.0 && (epEn.voteCount ?: 0) > 0 }

        val airDateMs = NguonCParser.parseIsoDateToEpochMs(epVi.airDate)
            ?: NguonCParser.parseIsoDateToEpochMs(epEn?.airDate)

        val runtime = epVi.runtime?.takeIf { it in 1..300 }
            ?: epEn?.runtime?.takeIf { it in 1..300 }

        return NguonCParser.EpisodeMeta(
            name = resolvedTitle,
            posterUrl = stillUrl,
            description = resolvedDescription,
            scoreOutOf10 = score,
            airDateEpochMs = airDateMs,
            runTimeMinutes = runtime,
        )
    }

    private fun mergeCinemetaAndInlineEpisodeFallbacks(
        base: Map<Int, NguonCParser.EpisodeMeta>,
        cinemeta: RichCinemetaMeta?,
        preparedEpisodes: List<KhoPhimParser.PreparedKhoPhimEpisode>,
        targetSeason: Int,
    ): Map<Int, NguonCParser.EpisodeMeta> {
        val merged = LinkedHashMap<Int, NguonCParser.EpisodeMeta>(base)
        val allVideos = cinemeta?.videos.orEmpty()

        // 1. Standard positional merge for targetSeason from Cinemeta
        if (allVideos.isNotEmpty()) {
            val seasonVids = allVideos.filter { (it.season ?: 1) == targetSeason }
                .ifEmpty { if (targetSeason == 1) allVideos.filter { (it.season ?: 0) > 0 } else emptyList() }
            for (v in seasonVids) {
                val epNum = (v.episode ?: v.number)?.takeIf { it > 0 } ?: continue
                val cmTitle = NguonCParser.normalizeExternalEpisodeTitle(v.name ?: v.title, epNum)
                    ?.takeIf { !NguonCParser.needsLatinScriptFallback(it) }
                val cmDesc = KhoPhimParser.cleanKhoPhimDescription(v.overview)
                val cmThumb = v.thumbnail?.trim()?.takeIf { it.startsWith("http", ignoreCase = true) }
                val cmAir = NguonCParser.parseIsoDateToEpochMs(v.released)

                val cur = merged[epNum]
                if (cur == null) {
                    merged[epNum] = NguonCParser.EpisodeMeta(
                        name = cmTitle,
                        posterUrl = cmThumb,
                        description = cmDesc,
                        airDateEpochMs = cmAir,
                    )
                } else {
                    merged[epNum] = cur.copy(
                        name = cur.name ?: cmTitle,
                        posterUrl = cur.posterUrl ?: cmThumb,
                        description = cur.description ?: cmDesc,
                        airDateEpochMs = cur.airDateEpochMs ?: cmAir,
                    )
                }
            }
        }

        // 2. Reconcile episodes where KhoPhim explicitly names an inline Special/episode subtitle
        //    (e.g. "Tập 01 (Special - Happy Hell-o-ween)"): match by title across ALL Cinemeta videos
        //    (including season 0 Specials) and prevent mismatched positional episodes from overwriting it!
        var allVideosFolded: List<String>? = null
        for (prep in preparedEpisodes) {
            val epNum = prep.spec.episodeNumber ?: continue
            val cleanInline = prep.inlineSubtitle
                ?.replace(SPECIAL_PREFIX_CLEAN_REGEX, "")
                ?.trim()
                ?.takeIf { it.length >= 4 }
                ?: continue
            val foldedInline = NguonCParser.foldVietnameseAscii(cleanInline)
            if (foldedInline.isEmpty()) continue

            val cur = merged[epNum]
            val curFolded = NguonCParser.foldVietnameseAscii(cur?.name)
            val curMatchesInline = curFolded.isNotEmpty() &&
                (curFolded == foldedInline || curFolded.contains(foldedInline) || foldedInline.contains(curFolded))

            val foldedList = allVideosFolded ?: allVideos.map { v ->
                NguonCParser.foldVietnameseAscii(v.name ?: v.title)
            }.also { allVideosFolded = it }

            var matchedCm: com.lotusstream.CinemetaVideoItem? = null
            for (i in allVideos.indices) {
                val vf = foldedList[i]
                if (vf.isNotEmpty() && (vf == foldedInline || vf.contains(foldedInline) || foldedInline.contains(vf))) {
                    matchedCm = allVideos[i]
                    break
                }
            }

            if (matchedCm != null) {
                val cmTitle = NguonCParser.normalizeExternalEpisodeTitle(matchedCm.name ?: matchedCm.title, epNum)
                    ?: cleanInline
                val cmDesc = KhoPhimParser.cleanKhoPhimDescription(matchedCm.overview)
                val cmThumb = matchedCm.thumbnail?.trim()?.takeIf { it.startsWith("http", ignoreCase = true) }
                val cmAir = NguonCParser.parseIsoDateToEpochMs(matchedCm.released)
                val baseIfMatching = if (curMatchesInline) cur else null
                merged[epNum] = NguonCParser.EpisodeMeta(
                    name = baseIfMatching?.name ?: cmTitle,
                    posterUrl = baseIfMatching?.posterUrl ?: cmThumb,
                    description = baseIfMatching?.description ?: cmDesc,
                    scoreOutOf10 = baseIfMatching?.scoreOutOf10,
                    airDateEpochMs = baseIfMatching?.airDateEpochMs ?: cmAir,
                    runTimeMinutes = baseIfMatching?.runTimeMinutes,
                )
            } else if (!curMatchesInline && prep.dto.episodeLabel?.contains("Special", ignoreCase = true) == true) {
                // Do not attach a different regular-season episode's title/plot to an explicit Special upload
                merged[epNum] = NguonCParser.EpisodeMeta(name = cleanInline)
            }
        }

        return merged
    }

    private fun resolveBestTmdbSeasonNumber(
        detail: KhoPhimMovieDetailDto,
        targetSeason: Int,
        positiveSummaries: List<TmdbSeasonSummary>,
        positiveSeasonNums: List<Int>,
        detailYear: Int?,
    ): Int? {
        if (positiveSeasonNums.isEmpty()) return null
        if (targetSeason in positiveSeasonNums) return targetSeason

        // If title has no explicit "Phần N" (targetSeason == 1) but year uniquely matches a later season on TMDB
        if (targetSeason == 1) {
            if (positiveSummaries.size > 1 && detailYear != null) {
                val exactYearSeasons = positiveSummaries.filter { s ->
                    (s.seasonNumber ?: 0) > 1 && NguonCParser.parseYear(s.airDate) == detailYear
                }
                if (exactYearSeasons.size == 1 && exactYearSeasons.first().seasonNumber != null) {
                    return exactYearSeasons.first().seasonNumber!!
                }
            }
            return positiveSeasonNums.first()
        }

        // Never fall back from an explicit Season N (e.g. Season 25) to Season N-1 (Season 24),
        // which would attach the wrong season's episode titles and synopses!
        return null
    }

    private fun buildFallbackTmdbActors(
        mediaVi: RichTmdbMediaDto,
        mediaEn: RichTmdbMediaDto?,
    ): List<ActorData> {
        val enById = mediaEn?.credits?.cast.orEmpty()
            .mapNotNull { c -> c.id?.let { it to c } }
            .toMap()
        val out = ArrayList<ActorData>(24)
        val seen = HashSet<String>()

        for (c in mediaVi.credits?.cast.orEmpty().sortedBy { it.order ?: 999 }.take(24)) {
            val en = c.id?.let { enById[it] }
            val rawName = c.name?.trim()?.takeIf { it.isNotEmpty() && !NguonCParser.needsLatinScriptFallback(it) }
                ?: en?.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: c.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: continue
            if (!seen.add(rawName.lowercase(Locale.ROOT))) continue

            val rawRole = NguonCParser.cleanCharacterRoleName(c.character)
                ?.takeIf { !NguonCParser.needsLatinScriptFallback(it) }
                ?: NguonCParser.cleanCharacterRoleName(en?.character)
            val avatar = c.profilePath?.trim()?.takeIf { it.isNotEmpty() }?.let { p ->
                if (p.startsWith("http", ignoreCase = true)) p else "$TMDB_AVATAR_BASE_URL/${p.trimStart('/')}"
            }
            out.add(ActorData(actor = Actor(rawName, avatar), roleString = rawRole))
        }
        return out
    }

    private suspend fun searchTmdbCandidates(mediaType: String, query: String): List<RichTmdbSearchItem> {
        val cleanQ = query.trim()
        if (cleanQ.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(cleanQ, "UTF-8")
        val url = "$TMDB_API_BASE_URL/search/$mediaType?api_key=$TMDB_API_KEY&language=vi-VN&query=$encoded"
        return getParsedCached(url) { body ->
            runCatching { NguonCParser.mapper.readValue<RichTmdbSearchResponse>(body).results.orEmpty() }
                .getOrNull()
        }.orEmpty()
    }

    private suspend fun fetchRichTmdbMedia(
        mediaType: String,
        tmdbId: Int,
        language: String,
        includeCredits: Boolean = true,
    ): RichTmdbMediaDto? {
        // Never request `aggregate_credits` (500 KB - 1.5 MB unused guest cast payload);
        // also omit `credits` when KhoPhim detail already supplies named actors/directors.
        val append = when {
            mediaType == "movie" && includeCredits -> "credits,release_dates,external_ids"
            mediaType == "movie" -> "release_dates,external_ids"
            includeCredits -> "credits,content_ratings,external_ids"
            else -> "content_ratings,external_ids"
        }
        val url = "$TMDB_API_BASE_URL/$mediaType/$tmdbId?api_key=$TMDB_API_KEY&language=$language&append_to_response=$append"
        return getParsedCached(url) { body ->
            val parsed = runCatching { NguonCParser.mapper.readValue<RichTmdbMediaDto>(body) }.getOrNull()
                ?: return@getParsedCached null
            val cast = parsed.credits?.cast
            if (cast != null && cast.size > 24) {
                parsed.copy(
                    credits = TmdbCreditsResponse(cast = cast.sortedBy { it.order ?: 999 }.take(24)),
                    aggregateCredits = null,
                )
            } else if (parsed.aggregateCredits != null) {
                parsed.copy(aggregateCredits = null)
            } else {
                parsed
            }
        }
    }

    private suspend fun fetchTmdbCreditsOnly(
        mediaType: String,
        tmdbId: Int,
        language: String,
    ): RichTmdbMediaDto? {
        val url = "$TMDB_API_BASE_URL/$mediaType/$tmdbId/credits?api_key=$TMDB_API_KEY&language=$language"
        return getParsedCached(url) { body ->
            val credits = runCatching { NguonCParser.mapper.readValue<TmdbCreditsResponse>(body) }.getOrNull()
                ?: return@getParsedCached null
            val trimmedCast = credits.cast?.let { list ->
                if (list.size > 24) list.sortedBy { it.order ?: 999 }.take(24) else list
            }
            RichTmdbMediaDto(id = tmdbId, credits = TmdbCreditsResponse(cast = trimmedCast))
        }
    }

    private suspend fun fetchTmdbSeason(tmdbId: Int, seasonNumber: Int, language: String): TmdbSeasonDetailResponse? {
        val url = "$TMDB_API_BASE_URL/tv/$tmdbId/season/$seasonNumber?api_key=$TMDB_API_KEY&language=$language"
        return getParsedCached(url) { body ->
            runCatching { NguonCParser.mapper.readValue<TmdbSeasonDetailResponse>(body) }.getOrNull()
        }
    }

    private suspend fun fetchRichCinemeta(imdbId: String, isSeries: Boolean): RichCinemetaMeta? {
        val type = if (isSeries) "series" else "movie"
        val url = "$CINEMETA_BASE_URL/meta/$type/$imdbId.json"
        return getParsedCached(url, timeoutSec = CINEMETA_TIMEOUT_SECONDS) { body ->
            runCatching { NguonCParser.mapper.readValue<RichCinemetaEnvelope>(body).meta }.getOrNull()
        }
    }

    private suspend fun <T : Any> getParsedCached(
        url: String,
        timeoutSec: Long = EXTERNAL_TIMEOUT_SECONDS,
        parser: (String) -> T?,
    ): T? {
        val entry = getHttpEntryCached(url, timeoutSec) ?: return null
        @Suppress("UNCHECKED_CAST")
        (entry.parsed as? T)?.let { return it }
        synchronized(entry) {
            @Suppress("UNCHECKED_CAST")
            (entry.parsed as? T)?.let { return it }
            val raw = entry.body ?: return null
            return parser(raw)?.also { parsedObj ->
                entry.parsed = parsedObj
                entry.body = null // Immediately release raw JSON string from heap
            }
        }
    }

    private suspend fun getHttpEntryCached(
        url: String,
        timeoutSec: Long = EXTERNAL_TIMEOUT_SECONDS,
    ): ParsedHttpEntry? {
        val now = System.currentTimeMillis()
        synchronized(httpCacheLock) {
            val hit = httpCache[url]
            if (hit != null) {
                if (now < hit.expiresAtMs) return hit else httpCache.remove(url)
            }
        }

        var immediate: ParsedHttpEntry? = null
        val deferred: Deferred<ParsedHttpEntry?>? = synchronized(inFlightLock) {
            val recheckNow = System.currentTimeMillis()
            synchronized(httpCacheLock) {
                val hit = httpCache[url]
                if (hit != null && recheckNow < hit.expiresAtMs) {
                    immediate = hit
                    return@synchronized null
                }
            }
            inFlightHttp[url] ?: run {
                lateinit var created: Deferred<ParsedHttpEntry?>
                created = ensureIoScope().async {
                    try {
                        val resp = performGet(url, timeoutSec)
                        if (resp != null && resp.code == 200 && resp.body.isNotBlank()) {
                            val entry = ParsedHttpEntry(
                                body = resp.body,
                                expiresAtMs = System.currentTimeMillis() + HTTP_CACHE_TTL_MS,
                            )
                            synchronized(httpCacheLock) {
                                httpCache[url] = entry
                            }
                            entry
                        } else {
                            null
                        }
                    } finally {
                        synchronized(inFlightLock) {
                            if (inFlightHttp[url] === created) {
                                inFlightHttp.remove(url)
                            }
                        }
                    }
                }
                inFlightHttp[url] = created
                created
            }
        }

        immediate?.let { return it }
        return try {
            deferred?.await()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun performGet(
        url: String,
        timeoutSec: Long = EXTERNAL_TIMEOUT_SECONDS,
    ): NguonCApi.HttpResult? {
        return try {
            val custom = httpFetcher
            if (custom != null) {
                custom(url, headers, timeoutSec)
            } else {
                val r = app.get(
                    url = url,
                    headers = headers,
                    cacheTime = 30,
                    cacheUnit = TimeUnit.MINUTES,
                    timeout = timeoutSec,
                )
                NguonCApi.HttpResult(r.code, r.text)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val EXTERNAL_TIMEOUT_SECONDS = 6L
        private const val CINEMETA_TIMEOUT_SECONDS = 3L
        private const val ENRICH_TTL_MS = 30 * 60 * 1000L
        private const val HTTP_CACHE_TTL_MS = 30 * 60 * 1000L
        private const val MAX_ENRICH_CACHE_ENTRIES = 64
        private const val MAX_HTTP_CACHE_ENTRIES = 160
        private const val MAX_LIST_HINTS = 256
        private const val CONFIDENT_MATCH_SCORE = 160
        private const val MIN_PLAUSIBLE_MATCH_SCORE = 95

        // Public TMDB v3 read-only client key shared across Cloudstream's TmdbProvider & shared NguonCApi
        private const val TMDB_API_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"
        private const val TMDB_API_BASE_URL = "https://api.themoviedb.org/3"
        private const val TMDB_AVATAR_BASE_URL = "https://image.tmdb.org/t/p/w342"
        private const val TMDB_EPISODE_STILL_BASE_URL = "https://image.tmdb.org/t/p/w500"
        private const val CINEMETA_BASE_URL = "https://v3-cinemeta.strem.io"

        private val IMDB_ID_REGEX = Regex("""^tt\d+$""", RegexOption.IGNORE_CASE)
        private val SEASON_SUFFIX_REGEX = Regex(
            """\s*(?:[\[(]\s*(?:phần|phan|mùa|mua|season|ss|part)\s*\d+\s*[\])]|[-–:]\s*(?:phần|phan|mùa|mua|season|ss)\s*\d+|\b(?:phần|phan|mùa|mua|season|ss)\s+\d+)\s*$""",
            RegexOption.IGNORE_CASE,
        )
        private val TITLE_SEASON_EXTRACT_REGEX = Regex(
            """(?:phần|phan|mùa|mua|season|ss)\s*0*(\d+)""",
            RegexOption.IGNORE_CASE,
        )
        private val SLUG_SEASON_EXTRACT_REGEX = Regex(
            """(?:^|-)(?:phan|mua|season|ss)-0*(\d+)(?:$|\b)""",
            RegexOption.IGNORE_CASE,
        )
        private val SPECIAL_PREFIX_CLEAN_REGEX = Regex(
            """^(?:special|ova|oad|ona|đặc\s*biệt|dac\s*biet)\s*[-–:]+\s*""",
            RegexOption.IGNORE_CASE,
        )

        internal fun stripSeasonSuffix(rawTitle: String?): String? {
            val trimmed = rawTitle?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val stripped = SEASON_SUFFIX_REGEX.replace(trimmed, "").trim()
            return stripped.ifEmpty { trimmed }
        }

        internal fun inferKhoPhimTargetSeason(detail: KhoPhimMovieDetailDto): Int {
            detail.schedule?.episodes
                ?.firstNotNullOfOrNull { it.season?.takeIf { s -> s > 0 } }
                ?.let { return it }

            for (candidate in listOfNotNull(detail.title, detail.originName)) {
                TITLE_SEASON_EXTRACT_REGEX.find(candidate)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?.takeIf { it > 0 }
                    ?.let { return it }
            }

            detail.slug?.let { slug ->
                SLUG_SEASON_EXTRACT_REGEX.find(slug)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?.takeIf { it > 0 }
                    ?.let { return it }
            }
            return 1
        }

        internal fun collectTmdbImageFilenames(detail: KhoPhimMovieDetailDto): Set<String> {
            val out = HashSet<String>(16)
            fun addNode(node: com.fasterxml.jackson.databind.JsonNode?) {
                extractImageFilename(KhoPhimParser.extractJsonString(node))?.let { out.add(it) }
            }
            addNode(detail.posterUrl)
            addNode(detail.thumbUrl)
            addNode(detail.backdropUrl)
            for (g in detail.gallery.orEmpty()) {
                extractImageFilename(g.url)?.let { out.add(it) }
            }
            for (s in detail.otherSeasons.orEmpty()) {
                addNode(s.posterUrl)
            }
            return out
        }

        internal fun extractImageFilename(urlOrPath: String?): String? {
            val clean = urlOrPath?.trim()?.substringBefore('?')?.substringBefore('#') ?: return null
            if (clean.isEmpty()) return null
            val fileName = clean.substringAfterLast('/').trim()
            if (fileName.length < 8 || !fileName.contains('.')) return null
            return fileName.lowercase(Locale.ROOT)
        }
    }
}
