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
        val durationMinutes: Int? = null,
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

    private data class cachedJson(
        val body: String,
        val expiresAtMs: Long,
    )

    private val enrichCacheLock = Any()
    private val enrichCache = object : LinkedHashMap<String, CachedEnrichment>(48, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedEnrichment>?): Boolean {
            return size > MAX_ENRICH_CACHE_ENTRIES
        }
    }

    private val httpCacheLock = Any()
    private val httpCache = object : LinkedHashMap<String, cachedJson>(96, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, cachedJson>?): Boolean {
            return size > MAX_HTTP_CACHE_ENTRIES
        }
    }

    private val inFlightLock = Any()
    private val inFlightEnrich = HashMap<String, Deferred<EnrichedMeta>>()
    private val inFlightHttp = HashMap<String, Deferred<String?>>()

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
    }

    suspend fun fetchEnrichedMeta(
        detail: KhoPhimMovieDetailDto,
        episodes: List<KhoPhimEpisodeDto>,
        isSeries: Boolean,
    ): EnrichedMeta {
        val slug = detail.slug?.trim().orEmpty()
        val targetSeason = inferKhoPhimTargetSeason(detail)
        val maxEpCount = episodes.size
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
                        resolveEnrichedMetaInternal(detail, episodes, isSeries, targetSeason).also { res ->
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

    private suspend fun resolveEnrichedMetaInternal(
        detail: KhoPhimMovieDetailDto,
        episodes: List<KhoPhimEpisodeDto>,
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

        val rawGenreNames = detail.genres.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }
        val rawMovieTypeNames = detail.movieTypes.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }
        val ratingHintLabels = rawGenreNames + rawMovieTypeNames
        if (match == null) {
            val fallbackRating = NguonCParser.extractNormalizedContentRating(null, ratingHintLabels)
            return EnrichedMeta(contentRating = fallbackRating)
        }

        val (resolvedType, resolvedTmdbId) = match
        val mediaVi = fetchRichTmdbMedia(resolvedType, resolvedTmdbId, "vi-VN")
        if (mediaVi == null) {
            val fallbackRating = NguonCParser.extractNormalizedContentRating(null, ratingHintLabels)
            return EnrichedMeta(tmdbId = resolvedTmdbId, contentRating = fallbackRating)
        }

        val sharedMediaVi = mediaVi.toSharedTmdbMedia()
        val imdbId = (mediaVi.externalIds?.imdbId ?: mediaVi.imdbId)
            ?.trim()
            ?.takeIf { IMDB_ID_REGEX.matches(it) }

        val viOverview = KhoPhimParser.cleanKhoPhimDescription(mediaVi.overview)
        val khoPhimHasDescription = KhoPhimParser.cleanKhoPhimDescription(detail.description) != null
        val needsEnOverview = !khoPhimHasDescription && viOverview == null
        val khoPhimHasActors = !detail.actors.isNullOrEmpty() || !detail.directors.isNullOrEmpty()

        val (mediaEn, seasonEpisodes, cinemeta) = coroutineScope {
            val enDeferred = async {
                if (needsEnOverview || !khoPhimHasActors) {
                    fetchRichTmdbMedia(resolvedType, resolvedTmdbId, "en-US")
                } else {
                    null
                }
            }
            val epsDeferred = async {
                if (resolvedType == "tv") {
                    fetchTvSeasonEpisodesBilingual(
                        detail = detail,
                        episodes = episodes,
                        tmdbId = resolvedTmdbId,
                        mediaVi = mediaVi,
                        targetSeason = targetSeason,
                        detailYear = detailYear,
                    )
                } else {
                    emptyMap()
                }
            }
            val cmDeferred = async {
                if (imdbId != null) {
                    fetchRichCinemeta(imdbId, isSeries = resolvedType == "tv")
                } else {
                    null
                }
            }
            Triple(enDeferred.await(), epsDeferred.await(), cmDeferred.await())
        }

        val mergedEpisodes = mergeCinemetaAndInlineEpisodeFallbacks(
            base = seasonEpisodes,
            cinemeta = if (resolvedType == "tv") cinemeta else null,
            khoPhimEpisodes = episodes,
            targetSeason = targetSeason,
        )

        val tmdbGenres = mediaVi.genres.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }
        val combinedGenresForRating = (if (rawGenreNames.isNotEmpty()) rawGenreNames else tmdbGenres) + rawMovieTypeNames
        val contentRating = NguonCParser.extractNormalizedContentRating(sharedMediaVi, combinedGenresForRating)
            ?: NguonCParser.normalizeAgeRatingLabel(cinemeta?.certification)

        val bestOverview = viOverview
            ?: KhoPhimParser.cleanKhoPhimDescription(mediaEn?.overview)
            ?: KhoPhimParser.cleanKhoPhimDescription(cinemeta?.description)

        val tmdbScore = mediaVi.voteAverage?.takeIf { it in 0.1..10.0 && (mediaVi.voteCount ?: 0) > 0 }
        val cmScore = cinemeta?.imdbRating?.trim()?.toDoubleOrNull()?.takeIf { it in 0.1..10.0 }
        val finalScore = tmdbScore ?: cmScore

        val backdropUrl = mediaVi.backdropPath?.trim()?.takeIf { it.isNotBlank() }?.let { p ->
            if (p.startsWith("http", ignoreCase = true)) p else "$TMDB_EPISODE_STILL_BASE_URL/${p.trimStart('/')}"
        }

        val tmdbDuration: Int? = when (resolvedType) {
            "movie" -> mediaVi.runtime?.takeIf { it in 1..600 }
            "tv" -> {
                val epRuntimes = mergedEpisodes.values.mapNotNull { it.runTimeMinutes?.takeIf { r -> r in 1..300 } }
                val showRuntimes = mediaVi.episodeRunTime.orEmpty().filter { it in 1..300 }
                when {
                    epRuntimes.isNotEmpty() -> kotlin.math.round(epRuntimes.average()).toInt()
                    showRuntimes.isNotEmpty() -> kotlin.math.round(showRuntimes.average()).toInt()
                    else -> mediaVi.lastEpisodeToAir?.runtime?.takeIf { it in 1..300 }
                }
            }
            else -> null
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
            durationMinutes = tmdbDuration,
            backdropUrl = backdropUrl,
            actors = fallbackActors,
            episodesByNumber = mergedEpisodes,
        )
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
        episodes: List<KhoPhimEpisodeDto>,
        tmdbId: Int,
        mediaVi: RichTmdbMediaDto,
        targetSeason: Int,
        detailYear: Int?,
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

        val loadedPrimary = resolvedSeasonNum?.let { fetchSingleSeasonMergedBilingual(tmdbId, it) }
        val result = LinkedHashMap<Int, NguonCParser.EpisodeMeta>()

        val parsedSpecs = episodes.mapIndexed { idx, ep ->
            KhoPhimParser.normalizeKhoPhimEpisodeSpec(
                rawLabel = ep.episodeLabel,
                rawSlug = ep.slug,
                fallbackIndex = ep.orderIndex ?: (idx + 1),
            )
        }
        val epNums = parsedSpecs.mapNotNull { it.first.episodeNumber?.takeIf { n -> n > 0 } }
        val maxKhoPhimEp = epNums.maxOrNull() ?: episodes.size

        if (loadedPrimary != null && loadedPrimary.isNotEmpty()) {
            result.putAll(loadedPrimary)
            val highestPrimary = loadedPrimary.keys.maxOrNull() ?: 0

            // Continuous episode numbering across TMDB seasons (e.g. KhoPhim lists 1..24 while TMDB splits S1=1..12, S2=1..12)
            if (resolvedSeasonNum == 1 && highestPrimary > 0 && maxKhoPhimEp > highestPrimary) {
                var offset = highestPrimary
                for (nextSeason in positiveSeasonNums.filter { it > 1 }.take(2)) {
                    if (offset >= maxKhoPhimEp) break
                    val nextLoaded = fetchSingleSeasonMergedBilingual(tmdbId, nextSeason) ?: break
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
        val hasInlineSubtitles = parsedSpecs.any { !it.second.isNullOrBlank() }
        if (hasSpecialsSummary && (result.isEmpty() || hasInlineSubtitles)) {
            val specialsSeason = fetchSpecialsByTitleMatch(tmdbId, episodes)
            for ((epN, specialMeta) in specialsSeason) {
                result[epN] = specialMeta
            }
        }

        return result
    }

    private suspend fun fetchSingleSeasonMergedBilingual(
        tmdbId: Int,
        seasonNumber: Int,
    ): LinkedHashMap<Int, NguonCParser.EpisodeMeta>? {
        val viSeason = fetchTmdbSeason(tmdbId, seasonNumber, "vi-VN") ?: return null
        val viEpisodes = viSeason.episodes.orEmpty()
        if (viEpisodes.isEmpty()) return LinkedHashMap()

        // Fetch en-US season whenever ANY episode in vi-VN is missing a real title, overview description, or still image!
        val needsEnglishFallback = viEpisodes.any { ep ->
            val epNum = ep.episodeNumber?.takeIf { it > 0 } ?: return@any false
            val cleanViTitle = NguonCParser.normalizeExternalEpisodeTitle(ep.name, epNum)
            val cleanViDesc = KhoPhimParser.cleanKhoPhimDescription(ep.overview)
            cleanViTitle == null ||
                NguonCParser.needsLatinScriptFallback(cleanViTitle) ||
                cleanViDesc == null ||
                ep.stillPath.isNullOrBlank()
        }

        val enByEpNum: Map<Int, TmdbEpisodeItem> = if (needsEnglishFallback) {
            fetchTmdbSeason(tmdbId, seasonNumber, "en-US")
                ?.episodes
                .orEmpty()
                .mapNotNull { ep -> ep.episodeNumber?.takeIf { it > 0 }?.let { it to ep } }
                .toMap()
        } else {
            emptyMap()
        }

        val out = LinkedHashMap<Int, NguonCParser.EpisodeMeta>(viEpisodes.size)
        for (epVi in viEpisodes) {
            val epNum = epVi.episodeNumber?.takeIf { it > 0 } ?: continue
            val epEn = enByEpNum[epNum]
            out[epNum] = mergeBilingualTmdbEpisode(epVi, epEn)
        }
        return out
    }

    private suspend fun fetchSpecialsByTitleMatch(
        tmdbId: Int,
        khoPhimEpisodes: List<KhoPhimEpisodeDto>,
    ): Map<Int, NguonCParser.EpisodeMeta> {
        val specialsEn = fetchTmdbSeason(tmdbId, 0, "en-US")?.episodes.orEmpty()
        if (specialsEn.isEmpty()) return emptyMap()
        val specialsViByNum = fetchTmdbSeason(tmdbId, 0, "vi-VN")?.episodes.orEmpty()
            .mapNotNull { ep -> ep.episodeNumber?.let { it to ep } }
            .toMap()

        val result = HashMap<Int, NguonCParser.EpisodeMeta>()
        for ((idx, kpEp) in khoPhimEpisodes.withIndex()) {
            val (spec, inlineSubtitle) = KhoPhimParser.normalizeKhoPhimEpisodeSpec(
                rawLabel = kpEp.episodeLabel,
                rawSlug = kpEp.slug,
                fallbackIndex = kpEp.orderIndex ?: (idx + 1),
            )
            val epNum = spec.episodeNumber ?: continue
            val subtitleClean = inlineSubtitle
                ?.replace(SPECIAL_PREFIX_CLEAN_REGEX, "")
                ?.trim()
                ?.takeIf { it.length >= 4 }
                ?: continue
            val foldedTarget = NguonCParser.foldVietnameseAscii(subtitleClean)

            val matchedEn = specialsEn.firstOrNull { sp ->
                val spFolded = NguonCParser.foldVietnameseAscii(sp.name)
                spFolded.isNotEmpty() && (spFolded == foldedTarget || spFolded.contains(foldedTarget) || foldedTarget.contains(spFolded))
            } ?: continue
            val matchedVi = matchedEn.episodeNumber?.let { specialsViByNum[it] } ?: matchedEn
            result[epNum] = mergeBilingualTmdbEpisode(matchedVi, matchedEn, overrideEpNum = epNum)
        }
        return result
    }

    private fun mergeBilingualTmdbEpisode(
        epVi: TmdbEpisodeItem,
        epEn: TmdbEpisodeItem?,
        overrideEpNum: Int? = null,
    ): NguonCParser.EpisodeMeta {
        val epNum = overrideEpNum ?: epVi.episodeNumber?.takeIf { it > 0 }
        val cleanViTitle = NguonCParser.normalizeExternalEpisodeTitle(epVi.name, epNum)
        val cleanEnTitle = NguonCParser.normalizeExternalEpisodeTitle(epEn?.name, epNum)
        val resolvedTitle = when {
            cleanViTitle != null && !NguonCParser.needsLatinScriptFallback(cleanViTitle) -> cleanViTitle
            cleanEnTitle != null && !NguonCParser.needsLatinScriptFallback(cleanEnTitle) -> cleanEnTitle
            else -> cleanViTitle ?: cleanEnTitle
        }

        // Field-level description fallback: Vietnamese overview first, English overview when Vietnamese is empty!
        val resolvedDescription = KhoPhimParser.cleanKhoPhimDescription(epVi.overview)
            ?: KhoPhimParser.cleanKhoPhimDescription(epEn?.overview)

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
        khoPhimEpisodes: List<KhoPhimEpisodeDto>,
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
        for ((idx, kpEp) in khoPhimEpisodes.withIndex()) {
            val (spec, inlineSubtitle) = KhoPhimParser.normalizeKhoPhimEpisodeSpec(
                rawLabel = kpEp.episodeLabel,
                rawSlug = kpEp.slug,
                fallbackIndex = kpEp.orderIndex ?: (idx + 1),
            )
            val epNum = spec.episodeNumber ?: continue
            val cleanInline = inlineSubtitle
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

            // Search Cinemeta (including Season 0 Specials) by exact/substring title match
            val matchedCm = allVideos.firstOrNull { v ->
                val vf = NguonCParser.foldVietnameseAscii(v.name ?: v.title)
                vf.isNotEmpty() && (vf == foldedInline || vf.contains(foldedInline) || foldedInline.contains(vf))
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
            } else if (!curMatchesInline && kpEp.episodeLabel?.contains("Special", ignoreCase = true) == true) {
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
        val body = getJsonCached(url) ?: return emptyList()
        return runCatching { NguonCParser.mapper.readValue<RichTmdbSearchResponse>(body).results.orEmpty() }
            .getOrDefault(emptyList())
    }

    private suspend fun fetchRichTmdbMedia(mediaType: String, tmdbId: Int, language: String): RichTmdbMediaDto? {
        val append = if (mediaType == "movie") {
            "credits,release_dates,external_ids"
        } else {
            "credits,aggregate_credits,content_ratings,external_ids"
        }
        val url = "$TMDB_API_BASE_URL/$mediaType/$tmdbId?api_key=$TMDB_API_KEY&language=$language&append_to_response=$append"
        val body = getJsonCached(url) ?: return null
        return runCatching { NguonCParser.mapper.readValue<RichTmdbMediaDto>(body) }.getOrNull()
    }

    private suspend fun fetchTmdbSeason(tmdbId: Int, seasonNumber: Int, language: String): TmdbSeasonDetailResponse? {
        val url = "$TMDB_API_BASE_URL/tv/$tmdbId/season/$seasonNumber?api_key=$TMDB_API_KEY&language=$language"
        val body = getJsonCached(url) ?: return null
        return runCatching { NguonCParser.mapper.readValue<TmdbSeasonDetailResponse>(body) }.getOrNull()
    }

    private suspend fun fetchRichCinemeta(imdbId: String, isSeries: Boolean): RichCinemetaMeta? {
        val type = if (isSeries) "series" else "movie"
        val url = "$CINEMETA_BASE_URL/meta/$type/$imdbId.json"
        val body = getJsonCached(url) ?: return null
        return runCatching { NguonCParser.mapper.readValue<RichCinemetaEnvelope>(body).meta }.getOrNull()
    }

    private suspend fun getJsonCached(url: String): String? {
        val now = System.currentTimeMillis()
        synchronized(httpCacheLock) {
            val hit = httpCache[url]
            if (hit != null) {
                if (now < hit.expiresAtMs) return hit.body else httpCache.remove(url)
            }
        }

        var immediate: String? = null
        val deferred: Deferred<String?>? = synchronized(inFlightLock) {
            val recheckNow = System.currentTimeMillis()
            synchronized(httpCacheLock) {
                val hit = httpCache[url]
                if (hit != null && recheckNow < hit.expiresAtMs) {
                    immediate = hit.body
                    return@synchronized null
                }
            }
            inFlightHttp[url] ?: run {
                lateinit var created: Deferred<String?>
                created = ensureIoScope().async {
                    try {
                        val resp = performGet(url)
                        if (resp != null && resp.code == 200 && resp.body.isNotBlank()) {
                            synchronized(httpCacheLock) {
                                httpCache[url] = cachedJson(resp.body, System.currentTimeMillis() + HTTP_CACHE_TTL_MS)
                            }
                            resp.body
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

    private suspend fun performGet(url: String): NguonCApi.HttpResult? {
        return try {
            val custom = httpFetcher
            if (custom != null) {
                custom(url, headers, EXTERNAL_TIMEOUT_SECONDS)
            } else {
                val r = app.get(
                    url = url,
                    headers = headers,
                    cacheTime = 30,
                    cacheUnit = TimeUnit.MINUTES,
                    timeout = EXTERNAL_TIMEOUT_SECONDS,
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
        private const val ENRICH_TTL_MS = 30 * 60 * 1000L
        private const val HTTP_CACHE_TTL_MS = 30 * 60 * 1000L
        private const val MAX_ENRICH_CACHE_ENTRIES = 64
        private const val MAX_HTTP_CACHE_ENTRIES = 160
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
