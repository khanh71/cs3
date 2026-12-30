package com.lotusstream.sources.khophim

import android.content.ComponentCallbacks2
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.mvvm.logError
import com.lotusstream.CinemetaMeta
import com.lotusstream.CinemetaResponse
import com.lotusstream.FastHttpClient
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
import java.io.InputStream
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
) : FastHttpClient.MemoryTrimmable {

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

    private val inFlightLock = Any()
    private val inFlightEnrich = HashMap<String, FastHttpClient.CoalescedFlight<EnrichedMeta>>()
    private val inFlightHttp = HashMap<String, FastHttpClient.CoalescedFlight<ParsedHttpEntry?>>()

    @Volatile
    private var ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val headers = mapOf(
        "Accept" to "application/json",
        "User-Agent" to NguonCApi.USER_AGENT,
    )
    private val okHeaders = FastHttpClient.buildHeaders(headers)

    init {
        FastHttpClient.registerTrimmable(this)
    }

    private fun ensureIoScope(): CoroutineScope {
        val current = ioScope
        if (current.isActive) return current
        synchronized(inFlightLock) {
            val recheck = ioScope
            if (recheck.isActive) return recheck
            return CoroutineScope(SupervisorJob() + Dispatchers.IO).also { ioScope = it }
        }
    }

    override fun onTrimMemory(level: Int) {
        when (FastHttpClient.classifyTrimMemory(level)) {
            FastHttpClient.TrimAction.CLEAR_ALL -> {
                synchronized(enrichCacheLock) { enrichCache.clear() }
                synchronized(httpCacheLock) { httpCache.clear() }
            }
            FastHttpClient.TrimAction.TRIM_PARTIAL -> {
                purgeExpiredCaches()
                synchronized(enrichCacheLock) {
                    val keepEnrich = MAX_ENRICH_CACHE_ENTRIES / 3
                    val it = enrichCache.entries.iterator()
                    while (enrichCache.size > keepEnrich && it.hasNext()) {
                        it.next()
                        it.remove()
                    }
                }
                synchronized(httpCacheLock) {
                    val keepHttp = MAX_HTTP_CACHE_ENTRIES / 3
                    val it = httpCache.entries.iterator()
                    while (httpCache.size > keepHttp && it.hasNext()) {
                        it.next()
                        it.remove()
                    }
                }
            }
            FastHttpClient.TrimAction.PURGE_EXPIRED -> purgeExpiredCaches()
            FastHttpClient.TrimAction.NONE -> {}
        }
    }

    private fun purgeExpiredCaches(nowMs: Long = System.currentTimeMillis()) {
        synchronized(enrichCacheLock) {
            val it = enrichCache.entries.iterator()
            while (it.hasNext()) {
                if (nowMs >= it.next().value.expiresAtMs) it.remove()
            }
        }
        synchronized(httpCacheLock) {
            val it = httpCache.entries.iterator()
            while (it.hasNext()) {
                if (nowMs >= it.next().value.expiresAtMs) it.remove()
            }
        }
    }

    fun close() {
        FastHttpClient.unregisterTrimmable(this)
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
    }

    /**
     * Overlaps TMDB search, `vi-VN` media details, `en-US`/Cinemeta metadata, AND primary TV season episodes
     * concurrently while KhoPhim's `GET /movies/{raw_movie_id}/episodes` is still in flight.
     * Checks [enrichCache] and coalesces via [inFlightEnrich] BEFORE calling [findBestTmdbMatch],
     * using structured `async` (zero unattached `launch`) for season overlap.
     */
    internal suspend fun fetchEnrichedMetaConcurrent(
        detail: KhoPhimMovieDetailDto,
        preliminaryIsSeries: Boolean,
        preparedEpisodesDeferred: Deferred<List<KhoPhimParser.PreparedKhoPhimEpisode>>,
        skipSeasonEpisodes: Boolean = KhoPhimParser.hasSpecificScheduleEpisodeTitles(detail),
    ): Pair<Boolean, EnrichedMeta> {
        if (preparedEpisodesDeferred.isCompleted) {
            val completedEps = preparedEpisodesDeferred.await()
            val finalSeries = KhoPhimParser.classifyDetailIsSeriesPrepared(detail, completedEps)
            return finalSeries to fetchEnrichedMetaPrepared(
                detail = detail,
                preparedEpisodes = completedEps,
                isSeries = finalSeries,
                skipSeasonEpisodes = skipSeasonEpisodes,
            )
        }

        val slugLower = detail.slug?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val targetSeason = inferKhoPhimTargetSeason(detail)
        val epMarker = detail.episodeCurrent ?: detail.episodeTotal ?: -1
        val prelimCacheKey = "$slugLower|prelim=$preliminaryIsSeries|s$targetSeason|epHint=$epMarker|skipS=$skipSeasonEpisodes"

        // 1. Early cache check BEFORE firing any TMDB `/search` request!
        if (slugLower.isNotEmpty()) {
            val now = System.currentTimeMillis()
            val earlyHit = synchronized(enrichCacheLock) {
                enrichCache[prelimCacheKey]?.takeIf { now < it.expiresAtMs }?.value
            }
            if (earlyHit != null) {
                val preparedEpisodes = preparedEpisodesDeferred.await()
                val finalIsSeries = KhoPhimParser.classifyDetailIsSeriesPrepared(detail, preparedEpisodes)
                return finalIsSeries to earlyHit
            }
        }

        // 2. Coalesce concurrent identical enrichments through `inFlightEnrich` before `findBestTmdbMatch`!
        val resolvedMeta = FastHttpClient.awaitCoalescedFlight(
            key = prelimCacheKey,
            lock = inFlightLock,
            map = inFlightEnrich,
            scopeProvider = ::ensureIoScope,
            fastPathCheck = if (slugLower.isNotEmpty()) {
                {
                    val recheckNow = System.currentTimeMillis()
                    synchronized(enrichCacheLock) {
                        enrichCache[prelimCacheKey]?.takeIf { recheckNow < it.expiresAtMs }?.value
                    }
                }
            } else {
                null
            },
        ) {
            coroutineScope {
                val preferredType = if (preliminaryIsSeries) "tv" else "movie"
                val alternateType = if (preliminaryIsSeries) "movie" else "tv"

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
                val preloadedMediaVi = match?.let { (resolvedType, resolvedTmdbId) ->
                    fetchRichTmdbMedia(resolvedType, resolvedTmdbId, "vi-VN", includeCredits = !khoPhimHasActors)
                }

                // Structured `async` pre-fetch of primary season while waiting on `preparedEpisodesDeferred.await()`
                // (never an unattached `ensureIoScope().launch`!).
                var prewarmedSeasonNum: Int? = null
                val prewarmedSeasonViDeferred: Deferred<TmdbSeasonDetailResponse?>? =
                    if (!skipSeasonEpisodes && match != null && match.first == "tv" && preloadedMediaVi != null) {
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
                            prewarmedSeasonNum = resolvedSeasonNum
                            async { fetchTmdbSeason(match.second, resolvedSeasonNum, "vi-VN") }
                        } else {
                            null
                        }
                    } else {
                        null
                    }

                val preparedEpisodes = preparedEpisodesDeferred.await()
                val finalIsSeries = KhoPhimParser.classifyDetailIsSeriesPrepared(detail, preparedEpisodes)
                if (!finalIsSeries) {
                    prewarmedSeasonViDeferred?.cancel()
                }

                val exactCacheKey = "$slugLower|$finalIsSeries|s$targetSeason|e${preparedEpisodes.size}|skipS=$skipSeasonEpisodes"
                val checkNow = System.currentTimeMillis()
                synchronized(enrichCacheLock) {
                    val hit = enrichCache[exactCacheKey]
                    if (hit != null && checkNow < hit.expiresAtMs) {
                        prewarmedSeasonViDeferred?.cancel()
                        return@coroutineScope hit.value
                    }
                }

                val computed = finishEnrichedMetaWithPreloaded(
                    detail = detail,
                    preparedEpisodes = preparedEpisodes,
                    isSeries = finalIsSeries,
                    targetSeason = targetSeason,
                    detailYear = detailYear,
                    match = match,
                    mediaVi = preloadedMediaVi,
                    khoPhimHasActors = khoPhimHasActors,
                    skipSeasonEpisodes = skipSeasonEpisodes,
                    prewarmedSeasonNum = prewarmedSeasonNum,
                    prewarmedSeasonViDeferred = prewarmedSeasonViDeferred,
                )
                val expiry = System.currentTimeMillis() + ENRICH_TTL_MS
                val cachedEntry = CachedEnrichment(value = computed, expiresAtMs = expiry)
                if (slugLower.isNotEmpty()) {
                    synchronized(enrichCacheLock) {
                        enrichCache[exactCacheKey] = cachedEntry
                        enrichCache[prelimCacheKey] = cachedEntry
                    }
                }
                computed
            }
        }

        val preparedEpisodes = preparedEpisodesDeferred.await()
        val finalIsSeries = KhoPhimParser.classifyDetailIsSeriesPrepared(detail, preparedEpisodes)
        return finalIsSeries to resolvedMeta
    }

    suspend fun fetchEnrichedMeta(
        detail: KhoPhimMovieDetailDto,
        episodes: List<KhoPhimEpisodeDto>,
        isSeries: Boolean,
    ): EnrichedMeta {
        val prepared = KhoPhimParser.prepareSortedEpisodes(episodes)
        return fetchEnrichedMetaPrepared(
            detail = detail,
            preparedEpisodes = prepared,
            isSeries = isSeries,
            skipSeasonEpisodes = KhoPhimParser.hasSpecificScheduleEpisodeTitles(detail),
        )
    }

    internal suspend fun fetchEnrichedMetaPrepared(
        detail: KhoPhimMovieDetailDto,
        preparedEpisodes: List<KhoPhimParser.PreparedKhoPhimEpisode>,
        isSeries: Boolean,
        skipSeasonEpisodes: Boolean = KhoPhimParser.hasSpecificScheduleEpisodeTitles(detail),
    ): EnrichedMeta {
        val slug = detail.slug?.trim().orEmpty()
        val targetSeason = inferKhoPhimTargetSeason(detail)
        val maxEpCount = preparedEpisodes.size
        val cacheKey = "${slug.lowercase(Locale.ROOT)}|$isSeries|s$targetSeason|e$maxEpCount|skipS=$skipSeasonEpisodes"

        val now = System.currentTimeMillis()
        synchronized(enrichCacheLock) {
            val hit = enrichCache[cacheKey]
            if (hit != null && now < hit.expiresAtMs) {
                return hit.value
            }
        }

        return try {
            FastHttpClient.awaitCoalescedFlight(
                key = cacheKey,
                lock = inFlightLock,
                map = inFlightEnrich,
                scopeProvider = ::ensureIoScope,
                fastPathCheck = {
                    val recheckNow = System.currentTimeMillis()
                    synchronized(enrichCacheLock) {
                        val hit = enrichCache[cacheKey]
                        if (hit != null && recheckNow < hit.expiresAtMs) hit.value else null
                    }
                },
            ) {
                resolveEnrichedMetaPrepared(detail, preparedEpisodes, isSeries, targetSeason, skipSeasonEpisodes).also { res ->
                    synchronized(enrichCacheLock) {
                        enrichCache[cacheKey] = CachedEnrichment(
                            value = res,
                            expiresAtMs = System.currentTimeMillis() + ENRICH_TTL_MS,
                        )
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            logError(e)
            EnrichedMeta()
        }
    }

    private suspend fun resolveEnrichedMetaPrepared(
        detail: KhoPhimMovieDetailDto,
        preparedEpisodes: List<KhoPhimParser.PreparedKhoPhimEpisode>,
        isSeries: Boolean,
        targetSeason: Int,
        skipSeasonEpisodes: Boolean,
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
            skipSeasonEpisodes = skipSeasonEpisodes,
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
        skipSeasonEpisodes: Boolean = false,
        prewarmedSeasonNum: Int? = null,
        prewarmedSeasonViDeferred: Deferred<TmdbSeasonDetailResponse?>? = null,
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
                if (isSeries && resolvedType == "tv" && !skipSeasonEpisodes) {
                    fetchTvSeasonEpisodesBilingual(
                        detail = detail,
                        preparedEpisodes = preparedEpisodes,
                        tmdbId = resolvedTmdbId,
                        mediaVi = mediaVi,
                        targetSeason = targetSeason,
                        detailYear = detailYear,
                        allowEnglishFallback = !skipEnAndCinemeta,
                        eagerEnglishSeasonParallel = !skipEnAndCinemeta && viOverview == null,
                        prewarmedSeasonNum = prewarmedSeasonNum,
                        prewarmedSeasonViDeferred = prewarmedSeasonViDeferred,
                    )
                } else {
                    prewarmedSeasonViDeferred?.cancel()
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

        val mergedEpisodes = if (isSeries && resolvedType == "tv" && !skipSeasonEpisodes) {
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
        val queries = buildSearchQueryCandidates(cleanOrigin, cleanTitle).toList()

        if (queries.isEmpty()) return null

        // 1. Search with primary query first (`detail.originName` when present) instead of blasting
        //    3 parallel `/search` requests up front; return immediately on a confident match.
        val seenPrimaryIds = HashSet<Int>(24)
        val firstCandidates = searchTmdbCandidates(preferredType, queries[0])
        val bestFirst = scoreAndPickBestCandidate(
            candidates = firstCandidates,
            cleanOrigin = cleanOrigin,
            cleanTitle = cleanTitle,
            knownImageHashes = knownImageHashes,
            detailYear = detailYear,
            season1Year = season1Year,
            targetSeason = targetSeason,
            seenIds = seenPrimaryIds,
        )
        if (bestFirst != null && bestFirst.second >= CONFIDENT_MATCH_SCORE) {
            return preferredType to bestFirst.first
        }

        // 2. Fallback to remaining primary title variants only if the first query was not confident;
        //    `seenPrimaryIds` prevents re-scoring `firstCandidates` in Wave 2!
        val remainingPrimaryQueries = queries.drop(1).take(2)
        val bestPrimary = if (remainingPrimaryQueries.isNotEmpty()) {
            val extraPrimaryCandidates = coroutineScope {
                remainingPrimaryQueries.map { q ->
                    async { searchTmdbCandidates(preferredType, q) }
                }.map { it.await() }.flatten()
            }
            val bestExtra = scoreAndPickBestCandidate(
                candidates = extraPrimaryCandidates,
                cleanOrigin = cleanOrigin,
                cleanTitle = cleanTitle,
                knownImageHashes = knownImageHashes,
                detailYear = detailYear,
                season1Year = season1Year,
                targetSeason = targetSeason,
                seenIds = seenPrimaryIds,
            )
            when {
                bestFirst == null -> bestExtra
                bestExtra == null -> bestFirst
                bestExtra.second > bestFirst.second -> bestExtra
                else -> bestFirst
            }
        } else {
            bestFirst
        }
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
        val seenAltIds = HashSet<Int>(24)

        for ((type, list) in secondaryCandidates) {
            val seenSet = if (type == preferredType) seenPrimaryIds else seenAltIds
            val picked = scoreAndPickBestCandidate(
                candidates = list,
                cleanOrigin = cleanOrigin,
                cleanTitle = cleanTitle,
                knownImageHashes = knownImageHashes,
                detailYear = detailYear,
                season1Year = season1Year,
                targetSeason = targetSeason,
                seenIds = seenSet,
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
        seenIds: MutableSet<Int> = HashSet(),
    ): Pair<Int, Int>? {
        if (candidates.isEmpty()) return null
        val foldedOrigin = NguonCParser.foldVietnameseAscii(cleanOrigin)
        val foldedTitle = NguonCParser.foldVietnameseAscii(cleanTitle)
        val targetTitles = listOf(foldedOrigin, foldedTitle).filter { it.isNotEmpty() }

        var bestId: Int? = null
        var bestScore = Int.MIN_VALUE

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
        eagerEnglishSeasonParallel: Boolean = false,
        prewarmedSeasonNum: Int? = null,
        prewarmedSeasonViDeferred: Deferred<TmdbSeasonDetailResponse?>? = null,
    ): Map<Int, NguonCParser.EpisodeMeta> = coroutineScope {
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
        if (prewarmedSeasonViDeferred != null && prewarmedSeasonNum != resolvedSeasonNum) {
            prewarmedSeasonViDeferred.cancel()
        }

        var maxKhoPhimEp = 0
        var hasInlineSubtitles = false
        for (prep in preparedEpisodes) {
            val n = prep.spec.episodeNumber
            if (n != null && n > maxKhoPhimEp) maxKhoPhimEp = n
            if (!prep.inlineSubtitle.isNullOrBlank()) hasInlineSubtitles = true
        }
        if (maxKhoPhimEp <= 0) maxKhoPhimEp = preparedEpisodes.size

        val hasSpecialsSummary = mediaVi.seasons.orEmpty().any { it.seasonNumber == 0 && (it.episodeCount ?: 0) > 0 }
        // Overlap season/0 specials fetch in parallel when inline subtitles exist or primary season is missing!
        val eagerSpecialsDeferred = if (hasSpecialsSummary && (resolvedSeasonNum == null || hasInlineSubtitles)) {
            async { fetchSpecialsByTitleMatch(tmdbId, preparedEpisodes, allowEnglishFallback) }
        } else {
            null
        }

        val loadedPrimary = resolvedSeasonNum?.let { sNum ->
            fetchSingleSeasonMergedBilingual(
                tmdbId = tmdbId,
                seasonNumber = sNum,
                allowEnglishFallback = allowEnglishFallback,
                eagerEnglishParallel = eagerEnglishSeasonParallel,
                prewarmedViDeferred = if (prewarmedSeasonNum == sNum) prewarmedSeasonViDeferred else null,
            )
        }
        val result = LinkedHashMap<Int, NguonCParser.EpisodeMeta>()

        if (loadedPrimary != null && loadedPrimary.isNotEmpty()) {
            result.putAll(loadedPrimary)
            val highestPrimary = loadedPrimary.keys.maxOrNull() ?: 0

            // Continuous episode numbering across TMDB seasons (e.g. KhoPhim lists 1..24 while TMDB splits S1=1..12, S2=1..12)
            if (resolvedSeasonNum == 1 && highestPrimary > 0 && maxKhoPhimEp > highestPrimary) {
                val nextCandidates = positiveSeasonNums.filter { it > 1 }.take(2)
                if (nextCandidates.isNotEmpty()) {
                    val nextLoadedList = nextCandidates.map { nextSeason ->
                        async {
                            fetchSingleSeasonMergedBilingual(
                                tmdbId = tmdbId,
                                seasonNumber = nextSeason,
                                allowEnglishFallback = allowEnglishFallback,
                                eagerEnglishParallel = eagerEnglishSeasonParallel,
                            )
                        }
                    }
                    var offset = highestPrimary
                    for (deferredSeason in nextLoadedList) {
                        if (offset >= maxKhoPhimEp) {
                            deferredSeason.cancel()
                            continue
                        }
                        val nextLoaded = deferredSeason.await() ?: break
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
        }

        // Fallback to TMDB Season 0 (Specials) when an upcoming/special season (e.g. Family Guy Season 25 Holiday Specials)
        // is not yet in `season/25` or has episodes with inline subtitles matching `season/0`!
        if (hasSpecialsSummary && (result.isEmpty() || hasInlineSubtitles)) {
            val specialsSeason = eagerSpecialsDeferred?.await()
                ?: fetchSpecialsByTitleMatch(tmdbId, preparedEpisodes, allowEnglishFallback)
            for ((epN, specialMeta) in specialsSeason) {
                result[epN] = specialMeta
            }
        } else {
            eagerSpecialsDeferred?.cancel()
        }

        result
    }

    private suspend fun fetchSingleSeasonMergedBilingual(
        tmdbId: Int,
        seasonNumber: Int,
        allowEnglishFallback: Boolean = true,
        eagerEnglishParallel: Boolean = false,
        prewarmedViDeferred: Deferred<TmdbSeasonDetailResponse?>? = null,
    ): LinkedHashMap<Int, NguonCParser.EpisodeMeta>? = coroutineScope {
        val eagerEnDeferred = if (allowEnglishFallback && eagerEnglishParallel) {
            async { fetchTmdbSeason(tmdbId, seasonNumber, "en-US") }
        } else {
            null
        }

        val viSeason = (prewarmedViDeferred?.await() ?: fetchTmdbSeason(tmdbId, seasonNumber, "vi-VN"))
        if (viSeason == null) {
            eagerEnDeferred?.cancel()
            return@coroutineScope null
        }
        val viEpisodes = viSeason.episodes.orEmpty()
        if (viEpisodes.isEmpty()) {
            eagerEnDeferred?.cancel()
            return@coroutineScope LinkedHashMap()
        }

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
            val enEps = (eagerEnDeferred?.await() ?: fetchTmdbSeason(tmdbId, seasonNumber, "en-US"))?.episodes.orEmpty()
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
            eagerEnDeferred?.cancel()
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
        out
    }

    private suspend fun fetchSpecialsByTitleMatch(
        tmdbId: Int,
        preparedEpisodes: List<KhoPhimParser.PreparedKhoPhimEpisode>,
        allowEnglishFallback: Boolean = true,
    ): Map<Int, NguonCParser.EpisodeMeta> = coroutineScope {
        val (specialsVi, specialsEn) = if (allowEnglishFallback) {
            val viDeferred = async { fetchTmdbSeason(tmdbId, 0, "vi-VN")?.episodes.orEmpty() }
            val enDeferred = async { fetchTmdbSeason(tmdbId, 0, "en-US")?.episodes.orEmpty() }
            viDeferred.await() to enDeferred.await()
        } else {
            val vi = fetchTmdbSeason(tmdbId, 0, "vi-VN")?.episodes.orEmpty()
            val en = if (vi.isEmpty()) fetchTmdbSeason(tmdbId, 0, "en-US")?.episodes.orEmpty() else emptyList()
            vi to en
        }
        val primaryList = specialsEn.ifEmpty { specialsVi }
        if (primaryList.isEmpty()) return@coroutineScope emptyMap()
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
        result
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
        val out = ArrayList<ActorData>(MAX_CAST_MEMBERS)
        val seen = HashSet<String>()

        for (c in mediaVi.credits?.cast.orEmpty().sortedBy { it.order ?: 999 }.take(MAX_CAST_MEMBERS)) {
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
        val (withPhoto, withoutPhoto) = out.partition { !it.actor.image.isNullOrBlank() }
        return if (withPhoto.isNotEmpty()) withPhoto + withoutPhoto else out
    }

    private suspend fun searchTmdbCandidates(mediaType: String, query: String): List<RichTmdbSearchItem> {
        val cleanQ = query.trim()
        if (cleanQ.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(cleanQ, "UTF-8")
        val url = "$TMDB_API_BASE_URL/search/$mediaType?api_key=$TMDB_API_KEY&language=vi-VN&query=$encoded"
        return getParsedCached(
            url = url,
            streamParser = { stream ->
                runCatching { NguonCParser.mapper.readValue<RichTmdbSearchResponse>(stream).results.orEmpty() }.getOrNull()
            },
            stringParser = { body ->
                runCatching { NguonCParser.mapper.readValue<RichTmdbSearchResponse>(body).results.orEmpty() }.getOrNull()
            },
        ).orEmpty()
    }

    private fun trimRichMediaCast(parsed: RichTmdbMediaDto?): RichTmdbMediaDto? {
        if (parsed == null) return null
        val cast = parsed.credits?.cast
        return if (cast != null && cast.size > MAX_CAST_MEMBERS) {
            parsed.copy(credits = TmdbCreditsResponse(cast = cast.sortedBy { it.order ?: 999 }.take(MAX_CAST_MEMBERS)))
        } else {
            parsed
        }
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
        return getParsedCached(
            url = url,
            streamParser = { stream ->
                trimRichMediaCast(runCatching { NguonCParser.mapper.readValue<RichTmdbMediaDto>(stream) }.getOrNull())
            },
            stringParser = { body ->
                trimRichMediaCast(runCatching { NguonCParser.mapper.readValue<RichTmdbMediaDto>(body) }.getOrNull())
            },
        )
    }

    private fun toCreditsOnlyMedia(tmdbId: Int, credits: TmdbCreditsResponse?): RichTmdbMediaDto? {
        if (credits == null) return null
        val trimmedCast = credits.cast?.let { list ->
            if (list.size > MAX_CAST_MEMBERS) list.sortedBy { it.order ?: 999 }.take(MAX_CAST_MEMBERS) else list
        }
        return RichTmdbMediaDto(id = tmdbId, credits = TmdbCreditsResponse(cast = trimmedCast))
    }

    private suspend fun fetchTmdbCreditsOnly(
        mediaType: String,
        tmdbId: Int,
        language: String,
    ): RichTmdbMediaDto? {
        val url = "$TMDB_API_BASE_URL/$mediaType/$tmdbId/credits?api_key=$TMDB_API_KEY&language=$language"
        return getParsedCached(
            url = url,
            streamParser = { stream ->
                toCreditsOnlyMedia(tmdbId, runCatching { NguonCParser.mapper.readValue<TmdbCreditsResponse>(stream) }.getOrNull())
            },
            stringParser = { body ->
                toCreditsOnlyMedia(tmdbId, runCatching { NguonCParser.mapper.readValue<TmdbCreditsResponse>(body) }.getOrNull())
            },
        )
    }

    private suspend fun fetchTmdbSeason(tmdbId: Int, seasonNumber: Int, language: String): TmdbSeasonDetailResponse? {
        val url = "$TMDB_API_BASE_URL/tv/$tmdbId/season/$seasonNumber?api_key=$TMDB_API_KEY&language=$language"
        return getParsedCached(
            url = url,
            streamParser = { stream ->
                runCatching { NguonCParser.mapper.readValue<TmdbSeasonDetailResponse>(stream) }.getOrNull()
            },
            stringParser = { body ->
                runCatching { NguonCParser.mapper.readValue<TmdbSeasonDetailResponse>(body) }.getOrNull()
            },
        )
    }

    private suspend fun fetchRichCinemeta(imdbId: String, isSeries: Boolean): RichCinemetaMeta? {
        val type = if (isSeries) "series" else "movie"
        val url = "$CINEMETA_BASE_URL/meta/$type/$imdbId.json"
        return getParsedCached(
            url = url,
            timeoutSec = CINEMETA_TIMEOUT_SECONDS,
            streamParser = { stream ->
                runCatching { NguonCParser.mapper.readValue<RichCinemetaEnvelope>(stream).meta }.getOrNull()
            },
            stringParser = { body ->
                runCatching { NguonCParser.mapper.readValue<RichCinemetaEnvelope>(body).meta }.getOrNull()
            },
        )
    }

    private suspend fun <T : Any> getParsedCached(
        url: String,
        timeoutSec: Long = EXTERNAL_TIMEOUT_SECONDS,
        streamParser: (InputStream) -> T?,
        stringParser: (String) -> T?,
    ): T? {
        val now = System.currentTimeMillis()
        synchronized(httpCacheLock) {
            val hit = httpCache[url]
            if (hit != null) {
                if (now < hit.expiresAtMs) {
                    @Suppress("UNCHECKED_CAST")
                    (hit.parsed as? T)?.let { return it }
                } else {
                    httpCache.remove(url)
                }
            }
        }

        val entry = try {
            FastHttpClient.awaitCoalescedFlight(
                key = url,
                lock = inFlightLock,
                map = inFlightHttp,
                scopeProvider = ::ensureIoScope,
                fastPathCheck = {
                    val recheckNow = System.currentTimeMillis()
                    synchronized(httpCacheLock) {
                        val hit = httpCache[url]
                        if (hit != null && recheckNow < hit.expiresAtMs) hit else null
                    }
                },
            ) {
                val custom = httpFetcher
                if (custom != null) {
                    val resp = runCatching { custom(url, headers, timeoutSec) }.getOrNull()
                    val parsedObj = if (resp != null && resp.code == 200 && resp.body.isNotBlank()) {
                        stringParser(resp.body)
                    } else {
                        null
                    }
                    if (parsedObj != null) {
                        val created = ParsedHttpEntry(
                            body = null,
                            expiresAtMs = System.currentTimeMillis() + HTTP_CACHE_TTL_MS,
                            parsed = parsedObj,
                        )
                        synchronized(httpCacheLock) {
                            httpCache[url] = created
                        }
                        created
                    } else {
                        null
                    }
                } else {
                    when (
                        val outcome = FastHttpClient.executeStreamingGet(
                            url = url,
                            headers = okHeaders,
                            timeoutSec = timeoutSec,
                            allowDiskCache = true,
                            streamParser = streamParser,
                        )
                    ) {
                        is FastHttpClient.StreamOutcome.Success -> {
                            val created = ParsedHttpEntry(
                                body = null,
                                expiresAtMs = System.currentTimeMillis() + HTTP_CACHE_TTL_MS,
                                parsed = outcome.data,
                            )
                            synchronized(httpCacheLock) {
                                httpCache[url] = created
                            }
                            created
                        }
                        else -> null
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        } ?: return null

        @Suppress("UNCHECKED_CAST")
        return entry.parsed as? T
    }

    companion object {
        private const val EXTERNAL_TIMEOUT_SECONDS = 6L
        private const val CINEMETA_TIMEOUT_SECONDS = 3L
        private const val ENRICH_TTL_MS = 30 * 60 * 1000L
        private const val HTTP_CACHE_TTL_MS = 30 * 60 * 1000L
        private const val MAX_ENRICH_CACHE_ENTRIES = 64
        private const val MAX_HTTP_CACHE_ENTRIES = 160
        internal const val MAX_CAST_MEMBERS = 10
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
            extractImageFilename(detail.posterUrl)?.let { out.add(it) }
            extractImageFilename(detail.thumbUrl)?.let { out.add(it) }
            extractImageFilename(detail.backdropUrl)?.let { out.add(it) }
            for (g in detail.gallery.orEmpty()) {
                extractImageFilename(g.url)?.let { out.add(it) }
            }
            for (s in detail.otherSeasons.orEmpty()) {
                extractImageFilename(s.posterUrl)?.let { out.add(it) }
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
