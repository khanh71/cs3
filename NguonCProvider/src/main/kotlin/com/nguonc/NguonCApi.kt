package com.nguonc

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URLEncoder
import java.util.LinkedHashMap

/**
 * Coroutine-safe HTTP client for Nguồn C official API (https://phim.nguonc.com/api).
 *
 * Features:
 * - Supports all 8 official Nguồn C REST endpoints.
 * - Bounded LRU + TTL metadata cache (lists/search: 2 min, details: 5 min).
 *   Stream URLs are NEVER cached here because StreamC tokens expire.
 * - In-flight request deduplication so concurrent identical calls (e.g. quickSearch + search)
 *   share a single HTTP request.
 * - Strict 15s HTTP timeout and at most 1 short retry on transient network/502/503/504 errors.
 */
class NguonCApi(
    val siteUrl: String = DEFAULT_SITE_URL,
    val apiBaseUrl: String = DEFAULT_API_BASE_URL,
    private val httpFetcher: (suspend (url: String, headers: Map<String, String>, timeoutSec: Long) -> HttpResult)? = null,
) {
    data class HttpResult(
        val code: Int,
        val body: String,
    )

    private data class CacheEntry(
        val body: String,
        val expiresAtMs: Long,
    )

    private val cacheLock = Any()
    private val metadataCache = object : LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    private val inFlightMutex = Mutex()
    private val inFlightRequests = HashMap<String, Deferred<String?>>()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 1. GET /films/phim-moi-cap-nhat?page={page}
     */
    suspend fun getLatestFilms(page: Int = 1): NguonCListResponse? {
        val safePage = page.coerceAtLeast(1)
        val body = getJsonCached("$apiBaseUrl/films/phim-moi-cap-nhat?page=$safePage", LIST_CACHE_TTL_MS)
        return NguonCParser.parseListResponse(body)
    }

    /**
     * 2. GET /films/danh-sach/{slug}?page={page}
     * Official slugs: phim-bo, phim-le, tv-shows, hoat-hinh
     */
    suspend fun getCatalogBySlug(slug: String, page: Int = 1): NguonCListResponse? {
        val cleanSlug = slug.trim('/')
        if (cleanSlug.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val body = getJsonCached("$apiBaseUrl/films/danh-sach/$cleanSlug?page=$safePage", LIST_CACHE_TTL_MS)
        return NguonCParser.parseListResponse(body)
    }

    /**
     * 3. GET /films/the-loai/{slug}?page={page}
     */
    suspend fun getFilmsByGenre(slug: String, page: Int = 1): NguonCListResponse? {
        val cleanSlug = slug.trim('/')
        if (cleanSlug.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val body = getJsonCached("$apiBaseUrl/films/the-loai/$cleanSlug?page=$safePage", LIST_CACHE_TTL_MS)
        return NguonCParser.parseListResponse(body)
    }

    /**
     * 4. GET /films/quoc-gia/{slug}?page={page}
     */
    suspend fun getFilmsByCountry(slug: String, page: Int = 1): NguonCListResponse? {
        val cleanSlug = slug.trim('/')
        if (cleanSlug.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val body = getJsonCached("$apiBaseUrl/films/quoc-gia/$cleanSlug?page=$safePage", LIST_CACHE_TTL_MS)
        return NguonCParser.parseListResponse(body)
    }

    /**
     * 5. GET /films/nam-phat-hanh/{year}?page={page}
     * Note: Verified against official documentation (/films/nam/{year} returns HTTP 404).
     */
    suspend fun getFilmsByYear(year: Int, page: Int = 1): NguonCListResponse? {
        if (year < 1900 || year > 2100) return null
        val safePage = page.coerceAtLeast(1)
        val body = getJsonCached("$apiBaseUrl/films/nam-phat-hanh/$year?page=$safePage", LIST_CACHE_TTL_MS)
        return NguonCParser.parseListResponse(body)
    }

    /**
     * 6. GET /films/ngon-ngu/{slug}?page={page}
     * Official slugs: vietsub, thuyet-minh, long-tieng
     */
    suspend fun getFilmsByLanguage(slug: String, page: Int = 1): NguonCListResponse? {
        val cleanSlug = slug.trim('/')
        if (cleanSlug.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val body = getJsonCached("$apiBaseUrl/films/ngon-ngu/$cleanSlug?page=$safePage", LIST_CACHE_TTL_MS)
        return NguonCParser.parseListResponse(body)
    }

    /**
     * Generic endpoint loader for MainPageRequest paths relative to apiBaseUrl
     * (e.g. "films/phim-moi-cap-nhat", "films/danh-sach/phim-bo").
     */
    suspend fun getFilmsByEndpointPath(endpointPath: String, page: Int = 1): NguonCListResponse? {
        val cleanPath = endpointPath.trim('/')
        if (cleanPath.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val separator = if (cleanPath.contains('?')) '&' else '?'
        val url = "$apiBaseUrl/$cleanPath${separator}page=$safePage"
        val body = getJsonCached(url, LIST_CACHE_TTL_MS)
        return NguonCParser.parseListResponse(body)
    }

    /**
     * 7. GET /films/search?keyword={keyword}&page={page}
     */
    suspend fun searchFilms(keyword: String, page: Int = 1): NguonCListResponse? {
        val normalized = keyword.trim().replace(WHITESPACE_REGEX, " ")
        if (normalized.isBlank()) return null
        val safePage = page.coerceAtLeast(1)
        val encodedKeyword = URLEncoder.encode(normalized, "UTF-8")
        val url = "$apiBaseUrl/films/search?keyword=$encodedKeyword&page=$safePage"
        val body = getJsonCached(url, SEARCH_CACHE_TTL_MS)
        return NguonCParser.parseListResponse(body)
    }

    /**
     * 8. GET /film/{slug}
     */
    suspend fun getFilmDetail(slugOrUrl: String): NguonCDetailResponse? {
        val slug = NguonCParser.extractSlug(slugOrUrl, siteUrl, apiBaseUrl) ?: return null
        val encodedSlug = URLEncoder.encode(slug, "UTF-8")
        val url = "$apiBaseUrl/film/$encodedSlug"
        val body = getJsonCached(url, DETAIL_CACHE_TTL_MS)
        return NguonCParser.parseDetailResponse(body)
    }

    fun getCachedFilmDetail(slugOrUrl: String): NguonCDetailResponse? {
        val slug = NguonCParser.extractSlug(slugOrUrl, siteUrl, apiBaseUrl) ?: return null
        val encodedSlug = URLEncoder.encode(slug, "UTF-8")
        val url = "$apiBaseUrl/film/$encodedSlug"
        val now = System.currentTimeMillis()
        val cachedBody = synchronized(cacheLock) {
            val hit = metadataCache[url]
            if (hit != null && now < hit.expiresAtMs) {
                hit.body
            } else {
                null
            }
        } ?: return null
        return NguonCParser.parseDetailResponse(cachedBody)
    }

    fun clearCache() {
        synchronized(cacheLock) {
            metadataCache.clear()
        }
    }

    /**
     * Enriches film details with cast avatars, localized actor names, character role names,
     * and audience rating (0..10 scale) from TMDB (with Cinemeta IMDb rating fallback).
     * Never throws; returns empty metadata if external APIs are unreachable.
     */
    suspend fun fetchExternalMeta(
        detail: NguonCMovieDetail,
        isSeries: Boolean,
    ): NguonCParser.ExternalMeta {
        return try {
            resolveExternalMetaInternal(detail, isSeries)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            NguonCParser.ExternalMeta()
        }
    }

    private suspend fun resolveExternalMetaInternal(
        detail: NguonCMovieDetail,
        isSeries: Boolean,
    ): NguonCParser.ExternalMeta {
        val preferredType = if (isSeries) "tv" else "movie"
        val alternateType = if (isSeries) "movie" else "tv"
        val rawTmdbId = detail.tmdb?.id?.takeIf { it > 0 }
        val rawTmdbType = detail.tmdb?.type?.trim()?.lowercase()
        val imdbId = detail.imdb?.id?.trim()?.takeIf { IMDB_ID_REGEX.matches(it) }
        val expectedYear = NguonCParser.parseYear(detail.year)

        var resolvedType: String? = null
        var resolvedId: Int? = null
        var mediaVi: TmdbMediaResponse? = null

        // 1. Try direct TMDB ID (preferring verified isSeries mediaType so NguonC's mis-tagged movie/tv type doesn't 404)
        if (rawTmdbId != null) {
            val primary = fetchTmdbMedia(preferredType, rawTmdbId, "vi-VN")
            if (primary != null && isPlausibleTmdbMatch(primary, detail, imdbId, expectedYear, strictWhenTypeDiffers = rawTmdbType != null && rawTmdbType != preferredType)) {
                resolvedType = preferredType
                resolvedId = rawTmdbId
                mediaVi = primary
            } else {
                val secondary = fetchTmdbMedia(alternateType, rawTmdbId, "vi-VN")
                if (secondary != null && isPlausibleTmdbMatch(secondary, detail, imdbId, expectedYear, strictWhenTypeDiffers = false)) {
                    resolvedType = alternateType
                    resolvedId = rawTmdbId
                    mediaVi = secondary
                } else if (primary != null) {
                    resolvedType = preferredType
                    resolvedId = rawTmdbId
                    mediaVi = primary
                }
            }
        }

        // 2. Fallback to IMDb -> TMDB /find/{imdb_id}
        if (mediaVi == null && imdbId != null) {
            val findUrl = "$TMDB_API_BASE_URL/find/$imdbId?api_key=$TMDB_API_KEY&external_source=imdb_id&language=vi-VN"
            val findJson = getJsonCached(findUrl, EXTERNAL_META_CACHE_TTL_MS, EXTERNAL_META_TIMEOUT_SECONDS, maxAttempts = 1)
            val findResp = findJson?.let { runCatching { NguonCParser.mapper.readValue<TmdbFindResponse>(it) }.getOrNull() }
            val hitPair: Pair<String, Int>? = if (isSeries) {
                findResp?.tvResults?.firstOrNull()?.id?.let { "tv" to it }
                    ?: findResp?.movieResults?.firstOrNull()?.id?.let { "movie" to it }
            } else {
                findResp?.movieResults?.firstOrNull()?.id?.let { "movie" to it }
                    ?: findResp?.tvResults?.firstOrNull()?.id?.let { "tv" to it }
            }
            if (hitPair != null) {
                mediaVi = fetchTmdbMedia(hitPair.first, hitPair.second, "vi-VN")
                if (mediaVi != null) {
                    resolvedType = hitPair.first
                    resolvedId = hitPair.second
                }
            }
        }

        // 3. Fallback to TMDB title + year search when neither tmdb.id nor imdb.id resolved
        if (mediaVi == null) {
            val queryTitle = detail.originalName?.trim()?.takeIf { it.isNotBlank() }
                ?: detail.name?.trim()?.takeIf { it.isNotBlank() }
            if (queryTitle != null) {
                val encodedQ = URLEncoder.encode(queryTitle, "UTF-8")
                val yearParam = when {
                    expectedYear == null -> ""
                    preferredType == "movie" -> "&year=$expectedYear"
                    else -> "&first_air_date_year=$expectedYear"
                }
                val searchUrl = "$TMDB_API_BASE_URL/search/$preferredType?api_key=$TMDB_API_KEY&language=vi-VN&query=$encodedQ$yearParam"
                val searchJson = getJsonCached(searchUrl, EXTERNAL_META_CACHE_TTL_MS, EXTERNAL_META_TIMEOUT_SECONDS, maxAttempts = 1)
                val firstId = searchJson
                    ?.let { runCatching { NguonCParser.mapper.readValue<TmdbSearchResponse>(it) }.getOrNull() }
                    ?.results
                    ?.firstOrNull()
                    ?.id
                if (firstId != null && firstId > 0) {
                    mediaVi = fetchTmdbMedia(preferredType, firstId, "vi-VN")
                    if (mediaVi != null) {
                        resolvedType = preferredType
                        resolvedId = firstId
                    }
                }
            }
        }

        val rawCast = extractMergedTmdbCast(mediaVi)
        // If any top cast member in vi-VN fell back to non-Latin script (Hangul/Hanzi/Kana), fetch en-US credits for clean Romanized names
        val englishCastById: Map<Int, RawCastEntry> = if (
            resolvedType != null &&
            resolvedId != null &&
            rawCast.any { NguonCParser.needsLatinScriptFallback(it.name) || NguonCParser.needsLatinScriptFallback(it.character) }
        ) {
            val mediaEn = fetchTmdbCreditsOnly(resolvedType, resolvedId, "en-US")
            extractMergedTmdbCast(mediaEn).associateBy { it.personId }
        } else {
            emptyMap()
        }

        val actors = buildTmdbActorsList(rawCast, englishCastById)

        val tmdbScore = mediaVi?.voteAverage?.takeIf {
            it in 0.1..10.0 && (mediaVi.voteCount ?: 0) > 0
        }
        val finalScore = tmdbScore ?: fetchCinemetaImdbScore(imdbId, isSeries)

        val genres = NguonCParser.extractCategories(detail.category)
            .entries
            .firstOrNull { NguonCParser.foldVietnameseAscii(it.key) == "the loai" }
            ?.value.orEmpty()
        val contentRating = NguonCParser.extractNormalizedContentRating(mediaVi, genres)

        val backdropUrl = mediaVi?.backdropPath?.trim()?.takeIf { it.isNotBlank() }?.let { path ->
            if (path.startsWith("http", ignoreCase = true)) {
                path
            } else {
                "$TMDB_EPISODE_STILL_BASE_URL/${path.trimStart('/')}"
            }
        }

        val episodesByNumber: Map<Int, NguonCParser.EpisodeMeta> = if (resolvedType == "tv" && resolvedId != null && mediaVi != null) {
            fetchTvSeasonEpisodesMeta(detail, resolvedId, mediaVi)
        } else {
            emptyMap()
        }

        val tmdbDurationMinutes: Int? = when (resolvedType) {
            "movie" -> mediaVi?.runtime?.takeIf { it in 1..600 }
            "tv" -> {
                val seasonRuntimes = episodesByNumber.values.mapNotNull { it.runTimeMinutes?.takeIf { r -> r in 1..300 } }
                val showRuntimes = mediaVi?.episodeRunTime.orEmpty().filter { it in 1..300 }
                when {
                    seasonRuntimes.isNotEmpty() -> kotlin.math.round(seasonRuntimes.average()).toInt()
                    showRuntimes.isNotEmpty() -> kotlin.math.round(showRuntimes.average()).toInt()
                    else -> mediaVi?.lastEpisodeToAir?.runtime?.takeIf { it in 1..300 }
                }
            }
            else -> null
        }

        val movieEpisodeMeta = if (resolvedType == "movie" && mediaVi != null) {
            NguonCParser.EpisodeMeta(
                posterUrl = backdropUrl,
                description = NguonCParser.cleanHtmlDescription(mediaVi.overview),
                scoreOutOf10 = finalScore,
                airDateEpochMs = NguonCParser.parseIsoDateToEpochMs(mediaVi.releaseDate),
                runTimeMinutes = tmdbDurationMinutes,
            )
        } else {
            null
        }

        return NguonCParser.ExternalMeta(
            actors = actors,
            scoreOutOf10 = finalScore,
            contentRating = contentRating,
            durationMinutes = tmdbDurationMinutes,
            backdropUrl = backdropUrl,
            episodesByNumber = episodesByNumber,
            movieEpisodeMeta = movieEpisodeMeta,
        )
    }

    private suspend fun fetchTvSeasonEpisodesMeta(
        detail: NguonCMovieDetail,
        tmdbId: Int,
        mediaVi: TmdbMediaResponse,
    ): Map<Int, NguonCParser.EpisodeMeta> {
        val positiveSeasons = mediaVi.seasons.orEmpty()
            .mapNotNull { it.seasonNumber?.takeIf { s -> s > 0 } }
            .sorted()
            .distinct()
        val inferredSeason = NguonCParser.inferTargetSeasonNumber(detail)
        val targetSeason = when {
            positiveSeasons.isEmpty() -> inferredSeason
            inferredSeason in positiveSeasons -> inferredSeason
            1 in positiveSeasons -> 1
            else -> positiveSeasons.first()
        }

        val result = LinkedHashMap<Int, NguonCParser.EpisodeMeta>()
        val primarySeason = fetchTmdbSeason(tmdbId, targetSeason, "vi-VN") ?: return emptyMap()
        var highestEpInPrimary = 0
        for (ep in primarySeason.episodes.orEmpty()) {
            val epNum = ep.episodeNumber?.takeIf { it > 0 } ?: continue
            if (epNum > highestEpInPrimary) highestEpInPrimary = epNum
            result[epNum] = mapTmdbEpisodeItem(ep)
        }

        // Handle continuous numbering across TMDB seasons (e.g. Nguồn C lists Ep 1..24 continuously while TMDB split S1=1..12, S2=1..12)
        val maxNguonCEp = detail.episodes.orEmpty()
            .flatMap { it.items.orEmpty() }
            .mapNotNull { item ->
                NguonCParser.normalizeEpisodeSpec(
                    item.name?.trim().orEmpty(),
                    item.slug?.trim().orEmpty(),
                ).episodeNumber
            }
            .maxOrNull() ?: 0

        if (targetSeason == 1 && highestEpInPrimary > 0 && maxNguonCEp > highestEpInPrimary) {
            var offset = highestEpInPrimary
            val nextSeasons = positiveSeasons.filter { it > 1 }.take(2)
            for (nextSeasonNum in nextSeasons) {
                if (offset >= maxNguonCEp) break
                val nextSeason = fetchTmdbSeason(tmdbId, nextSeasonNum, "vi-VN") ?: break
                var maxInThis = 0
                for (ep in nextSeason.episodes.orEmpty()) {
                    val epNum = ep.episodeNumber?.takeIf { it > 0 } ?: continue
                    if (epNum > maxInThis) maxInThis = epNum
                    val continuousNum = offset + epNum
                    if (!result.containsKey(continuousNum)) {
                        result[continuousNum] = mapTmdbEpisodeItem(ep)
                    }
                }
                if (maxInThis <= 0) break
                offset += maxInThis
            }
        }

        return result
    }

    private fun mapTmdbEpisodeItem(ep: TmdbEpisodeItem): NguonCParser.EpisodeMeta {
        val stillUrl = ep.stillPath?.trim()?.takeIf { it.isNotBlank() }?.let { path ->
            if (path.startsWith("http", ignoreCase = true)) {
                path
            } else {
                "$TMDB_EPISODE_STILL_BASE_URL/${path.trimStart('/')}"
            }
        }
        val epScore = ep.voteAverage?.takeIf {
            it in 0.1..10.0 && (ep.voteCount ?: 0) > 0
        }
        return NguonCParser.EpisodeMeta(
            posterUrl = stillUrl,
            description = NguonCParser.cleanHtmlDescription(ep.overview),
            scoreOutOf10 = epScore,
            airDateEpochMs = NguonCParser.parseIsoDateToEpochMs(ep.airDate),
            runTimeMinutes = ep.runtime?.takeIf { it in 1..300 },
        )
    }

    private suspend fun fetchTmdbSeason(
        tmdbId: Int,
        seasonNumber: Int,
        language: String,
    ): TmdbSeasonDetailResponse? {
        val url = "$TMDB_API_BASE_URL/tv/$tmdbId/season/$seasonNumber?api_key=$TMDB_API_KEY&language=$language"
        val body = getJsonCached(url, EXTERNAL_META_CACHE_TTL_MS, EXTERNAL_META_TIMEOUT_SECONDS, maxAttempts = 1)
            ?: return null
        return runCatching { NguonCParser.mapper.readValue<TmdbSeasonDetailResponse>(body) }.getOrNull()
    }

    private data class RawCastEntry(
        val personId: Int,
        val name: String,
        val profilePath: String?,
        val character: String?,
        val order: Int,
    )

    private fun extractMergedTmdbCast(media: TmdbMediaResponse?): List<RawCastEntry> {
        if (media == null) return emptyList()
        val merged = LinkedHashMap<Int, RawCastEntry>()
        var syntheticId = -1

        for ((idx, c) in media.credits?.cast.orEmpty().withIndex()) {
            val name = c.name?.trim()?.takeIf { it.isNotBlank() }
                ?: c.originalName?.trim()?.takeIf { it.isNotBlank() }
                ?: continue
            val pid = c.id ?: syntheticId--
            merged[pid] = RawCastEntry(
                personId = pid,
                name = name,
                profilePath = c.profilePath?.trim()?.takeIf { it.isNotBlank() },
                character = NguonCParser.cleanCharacterRoleName(c.character),
                order = c.order ?: idx,
            )
        }

        for ((idx, ac) in media.aggregateCredits?.cast.orEmpty().withIndex()) {
            val name = ac.name?.trim()?.takeIf { it.isNotBlank() }
                ?: ac.originalName?.trim()?.takeIf { it.isNotBlank() }
                ?: continue
            val pid = ac.id ?: syntheticId--
            val roleChar = ac.roles.orEmpty()
                .mapNotNull { r -> NguonCParser.cleanCharacterRoleName(r.character) }
                .firstOrNull()
            val existing = merged[pid]
            if (existing == null) {
                merged[pid] = RawCastEntry(
                    personId = pid,
                    name = name,
                    profilePath = ac.profilePath?.trim()?.takeIf { it.isNotBlank() },
                    character = roleChar,
                    order = ac.order ?: (1000 + idx),
                )
            } else if (existing.character.isNullOrBlank() && !roleChar.isNullOrBlank()) {
                merged[pid] = existing.copy(character = roleChar)
            }
        }

        return merged.values
            .sortedBy { it.order }
            .take(MAX_CAST_MEMBERS)
    }

    private fun buildTmdbActorsList(
        viCast: List<RawCastEntry>,
        enCastById: Map<Int, RawCastEntry>,
    ): List<ActorData> {
        if (viCast.isEmpty()) return emptyList()

        val localized = viCast.map { entry ->
            val en = enCastById[entry.personId]
            val finalName = if (NguonCParser.needsLatinScriptFallback(entry.name) &&
                en != null &&
                !NguonCParser.needsLatinScriptFallback(en.name)
            ) {
                en.name
            } else {
                entry.name
            }

            val finalRole = when {
                !entry.character.isNullOrBlank() && !NguonCParser.needsLatinScriptFallback(entry.character) ->
                    entry.character
                en != null && !en.character.isNullOrBlank() && !NguonCParser.needsLatinScriptFallback(en.character) ->
                    en.character
                else -> entry.character
            }

            val imageUrl = entry.profilePath?.let { path ->
                if (path.startsWith("http", ignoreCase = true)) {
                    path
                } else {
                    "$TMDB_IMAGE_BASE_URL/${path.trimStart('/')}"
                }
            }

            ActorData(
                actor = Actor(name = finalName, image = imageUrl),
                roleString = finalRole,
            )
        }

        // Cloudstream's ResultViewModel2Kt.toResultData ONLY renders the circular ActorAdaptor carousel
        // when `actors.firstOrNull()?.actor?.image?.isNotBlank() == true`.
        // Putting photo-bearing cast ahead of photo-less extras guarantees the avatar UI is always enabled.
        val (withPhoto, withoutPhoto) = localized.partition { !it.actor.image.isNullOrBlank() }
        return if (withPhoto.isNotEmpty()) {
            withPhoto + withoutPhoto
        } else {
            localized
        }
    }

    private suspend fun fetchTmdbMedia(
        mediaType: String,
        tmdbId: Int,
        language: String,
    ): TmdbMediaResponse? {
        val append = if (mediaType == "tv") {
            "credits,aggregate_credits,content_ratings"
        } else {
            "credits,release_dates"
        }
        val url = "$TMDB_API_BASE_URL/$mediaType/$tmdbId?api_key=$TMDB_API_KEY&language=$language&append_to_response=$append"
        val body = getJsonCached(url, EXTERNAL_META_CACHE_TTL_MS, EXTERNAL_META_TIMEOUT_SECONDS, maxAttempts = 1)
            ?: return null
        return runCatching { NguonCParser.mapper.readValue<TmdbMediaResponse>(body) }.getOrNull()
            ?.takeIf { (it.id ?: 0) > 0 }
    }

    private suspend fun fetchTmdbCreditsOnly(
        mediaType: String,
        tmdbId: Int,
        language: String,
    ): TmdbMediaResponse? {
        if (mediaType == "tv") {
            val url = "$TMDB_API_BASE_URL/tv/$tmdbId?api_key=$TMDB_API_KEY&language=$language&append_to_response=credits,aggregate_credits"
            val body = getJsonCached(url, EXTERNAL_META_CACHE_TTL_MS, EXTERNAL_META_TIMEOUT_SECONDS, maxAttempts = 1)
                ?: return null
            return runCatching { NguonCParser.mapper.readValue<TmdbMediaResponse>(body) }.getOrNull()
        }
        val url = "$TMDB_API_BASE_URL/movie/$tmdbId/credits?api_key=$TMDB_API_KEY&language=$language"
        val body = getJsonCached(url, EXTERNAL_META_CACHE_TTL_MS, EXTERNAL_META_TIMEOUT_SECONDS, maxAttempts = 1)
            ?: return null
        val credits = runCatching { NguonCParser.mapper.readValue<TmdbCreditsResponse>(body) }.getOrNull()
            ?: return null
        return TmdbMediaResponse(id = tmdbId, credits = credits)
    }

    private suspend fun fetchCinemetaImdbScore(
        imdbId: String?,
        isSeries: Boolean,
    ): Double? {
        if (imdbId.isNullOrBlank()) return null
        val typePath = if (isSeries) "series" else "movie"
        val url = "$CINEMETA_BASE_URL/meta/$typePath/$imdbId.json"
        val body = getJsonCached(url, EXTERNAL_META_CACHE_TTL_MS, EXTERNAL_META_TIMEOUT_SECONDS, maxAttempts = 1)
            ?: return null
        val parsed = runCatching { NguonCParser.mapper.readValue<CinemetaResponse>(body) }.getOrNull()
        return parsed?.meta?.imdbRating?.trim()?.toDoubleOrNull()?.takeIf { it in 0.1..10.0 }
    }

    private fun isPlausibleTmdbMatch(
        tmdb: TmdbMediaResponse,
        detail: NguonCMovieDetail,
        imdbId: String?,
        expectedYear: Int?,
        strictWhenTypeDiffers: Boolean,
    ): Boolean {
        if (!imdbId.isNullOrBlank() && !tmdb.imdbId.isNullOrBlank()) {
            return tmdb.imdbId.equals(imdbId, ignoreCase = true)
        }
        if (!strictWhenTypeDiffers) return true

        val tmdbYear = NguonCParser.parseYear(tmdb.releaseDate ?: tmdb.firstAirDate)
        if (expectedYear != null && tmdbYear != null && kotlin.math.abs(expectedYear - tmdbYear) <= 1) {
            return true
        }

        val detailTitles = listOfNotNull(detail.name, detail.originalName)
            .map { NguonCParser.foldVietnameseAscii(it) }
            .filter { it.isNotEmpty() }
        val tmdbTitles = listOfNotNull(tmdb.title, tmdb.originalTitle, tmdb.name, tmdb.originalName)
            .map { NguonCParser.foldVietnameseAscii(it) }
            .filter { it.isNotEmpty() }

        return detailTitles.any { dt -> tmdbTitles.any { tt -> dt == tt || dt.contains(tt) || tt.contains(dt) } }
    }

    private suspend fun getJsonCached(
        url: String,
        ttlMs: Long,
        timeoutSec: Long = REQUEST_TIMEOUT_SECONDS,
        maxAttempts: Int = MAX_ATTEMPTS,
    ): String? {
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val hit = metadataCache[url]
            if (hit != null) {
                if (now < hit.expiresAtMs) {
                    return hit.body
                } else {
                    metadataCache.remove(url)
                }
            }
        }

        val deferred = inFlightMutex.withLock {
            // Re-check cache after acquiring lock
            synchronized(cacheLock) {
                val hit = metadataCache[url]
                if (hit != null && System.currentTimeMillis() < hit.expiresAtMs) {
                    return@withLock null
                }
            }
            inFlightRequests[url] ?: ioScope.async {
                try {
                    fetchWithSingleRetry(url, timeoutSec, maxAttempts)
                } finally {
                    inFlightMutex.withLock {
                        inFlightRequests.remove(url)
                    }
                }
            }.also { created ->
                inFlightRequests[url] = created
            }
        }

        if (deferred == null) {
            synchronized(cacheLock) {
                return metadataCache[url]?.body
            }
        }

        val fetched = deferred.await() ?: return null
        if (ttlMs > 0L) {
            synchronized(cacheLock) {
                metadataCache[url] = CacheEntry(
                    body = fetched,
                    expiresAtMs = System.currentTimeMillis() + ttlMs,
                )
            }
        }
        return fetched
    }

    private suspend fun fetchWithSingleRetry(
        url: String,
        timeoutSec: Long = REQUEST_TIMEOUT_SECONDS,
        maxAttempts: Int = MAX_ATTEMPTS,
    ): String? {
        val isExternalApi = !url.startsWith(apiBaseUrl, ignoreCase = true)
        val headers = buildMap {
            put("Accept", "application/json")
            put("User-Agent", USER_AGENT)
            if (!isExternalApi) {
                put("Referer", "$siteUrl/")
            }
        }

        var attempt = 0
        while (attempt < maxAttempts) {
            attempt++
            try {
                val result = performGet(url, headers, timeoutSec)
                when (result.code) {
                    200 -> {
                        val text = result.body.trim()
                        return text.takeIf { it.startsWith("{") || it.startsWith("[") }
                    }
                    // Client errors (404 missing movie/filter, 422 invalid param) or rate limit 429: do not hammer
                    400, 401, 403, 404, 422, 429 -> return null
                    500, 502, 503, 504 -> {
                        if (attempt < maxAttempts) {
                            delay(RETRY_DELAY_MS)
                        }
                    }
                    else -> return null
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                if (attempt < maxAttempts) {
                    delay(RETRY_DELAY_MS)
                }
            }
        }
        return null
    }

    private suspend fun performGet(
        url: String,
        headers: Map<String, String>,
        timeoutSec: Long,
    ): HttpResult {
        val custom = httpFetcher
        if (custom != null) {
            return custom(url, headers, timeoutSec)
        }
        val response = app.get(
            url = url,
            headers = headers,
            timeout = timeoutSec,
        )
        return HttpResult(code = response.code, body = response.text)
    }

    companion object {
        const val DEFAULT_SITE_URL = "https://phim.nguonc.com"
        const val DEFAULT_API_BASE_URL = "https://phim.nguonc.com/api"
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        private const val REQUEST_TIMEOUT_SECONDS = 15L
        private const val EXTERNAL_META_TIMEOUT_SECONDS = 6L
        private const val MAX_ATTEMPTS = 2
        private const val RETRY_DELAY_MS = 450L
        private const val MAX_CACHE_ENTRIES = 300
        private const val LIST_CACHE_TTL_MS = 2 * 60 * 1000L
        private const val SEARCH_CACHE_TTL_MS = 90 * 1000L
        private const val DETAIL_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val EXTERNAL_META_CACHE_TTL_MS = 30 * 60 * 1000L
        private const val MAX_CAST_MEMBERS = 24

        // Same built-in public TMDB v3 client key bundled by Cloudstream's TmdbProvider
        private const val TMDB_API_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"
        private const val TMDB_API_BASE_URL = "https://api.themoviedb.org/3"
        private const val TMDB_IMAGE_BASE_URL = "https://image.tmdb.org/t/p/w342"
        private const val TMDB_EPISODE_STILL_BASE_URL = "https://image.tmdb.org/t/p/w500"
        private const val CINEMETA_BASE_URL = "https://v3-cinemeta.strem.io"

        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val IMDB_ID_REGEX = Regex("""^tt\d+$""", RegexOption.IGNORE_CASE)
    }
}
