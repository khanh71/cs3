package com.lotusstream.sources.khophim

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SeasonData
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.httpsify
import com.lotusstream.LocalHlsProxy
import com.lotusstream.NguonCParser
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Deterministic mapper between KhoPhim Publisher API v1 payloads and Cloudstream domain models.
 *
 * Verified against live `https://kp.streamhub.solutions/publisher` responses:
 * - Image orientation on KhoPhim:
 *   - `poster_url` is vertical 2:3 (`500x750` / `2000x3000`) -> Cloudstream vertical card/detail `posterUrl`.
 *   - `backdrop_url` & `thumb_url` are horizontal 16:9 (`1920x1080` / `500x281`) -> `backgroundPosterUrl`.
 *   - Rewrites oversized `image.tmdb.org/t/p/original/` URLs to size-appropriate `w500` (cards),
 *     `w780` (detail poster), `w1280` (backdrop), and `w342` (actor avatars) to avoid multi-megabyte downloads.
 * - Preserves `episode_label` verbatim and sorts episodes strictly by `order_index`.
 * - Maps `other_seasons` into `LoadResponse.recommendations` so multi-season titles remain separate from normal episodes.
 * - Maps Phim lẻ strictly to `MovieLoadResponse` (zero fabricated episodes).
 */
object KhoPhimParser {

    const val SOURCE_ID = "khophim"

    /**
     * Exact 8 mandatory homepage categories in required display order, mapped to official
     * `/category/{type}/{slug}` slugs verified from `GET /categories`:
     * 1. Phim lẻ        -> `movie_type/phim-le`
     * 2. Phim bộ        -> `movie_type/phim-bo`
     * 3. TV Shows       -> `genre/chuong-trinh-truyen-hnh` (`Chương Trình Truyền Hình`, group [25, 30])
     * 4. Hoạt hình      -> `genre/hoat-hinh` (`Hoạt Hình`, group [12, 50])
     * 5. Phim Việt Nam  -> `country/viet-nam` (`Việt Nam`, group [1, 98])
     * 6. Phim Trung Quốc -> `country/trung-quoc` (`Trung Quốc`)
     * 7. Phim Hàn Quốc  -> `country/han-quoc` (`Hàn Quốc`)
     * 8. Phim Âu Mỹ     -> `country/au-my` (`Âu Mỹ`)
     */
    val MANDATORY_HOME_CATALOGS: List<Pair<String, String>> = listOf(
        "category/movie_type/phim-le" to "Phim lẻ",
        "category/movie_type/phim-bo" to "Phim bộ",
        "category/genre/chuong-trinh-truyen-hnh" to "TV Shows",
        "category/genre/hoat-hinh" to "Hoạt hình",
        "category/country/viet-nam" to "Phim Việt Nam",
        "category/country/trung-quoc" to "Phim Trung Quốc",
        "category/country/han-quoc" to "Phim Hàn Quốc",
        "category/country/au-my" to "Phim Âu Mỹ",
    )

    private val EPISODE_DIGITS_REGEX = Regex("""(?:tập|tap|ep|episode)?\s*#?\s*0*(\d+)""", RegexOption.IGNORE_CASE)
    private val SLUG_PATH_EXTRACT_REGEX = Regex("""/(?:phim|movies)/([^/?#]+)""", RegexOption.IGNORE_CASE)
    private val ISO_DATE_ONLY_REGEX = Regex("""^(\d{4}-\d{2}-\d{2})""")
    private const val MAX_DISPLAY_ACTORS = 36

    enum class TmdbImageSize(val pathToken: String) {
        CARD_POSTER("w500"),
        DETAIL_POSTER("w780"),
        BACKDROP("w1280"),
        AVATAR("w342"),
    }

    fun extractJsonString(node: JsonNode?): String? {
        if (node == null || node.isNull || node.isObject || node.isArray) return null
        val text = node.asText(null)?.trim() ?: return null
        if (text.isEmpty() || text.equals("null", ignoreCase = true) || text.equals("undefined", ignoreCase = true)) {
            return null
        }
        return text
    }

    fun normalizeImageUrl(
        node: JsonNode?,
        size: TmdbImageSize,
        baseUrl: String = KhoPhimConfig.DEFAULT_SITE_URL,
    ): String? {
        return normalizeImageUrlString(extractJsonString(node), size, baseUrl)
    }

    fun normalizeImageUrlString(
        rawUrl: String?,
        size: TmdbImageSize,
        baseUrl: String = KhoPhimConfig.DEFAULT_SITE_URL,
    ): String? {
        val normalized = NguonCParser.normalizeHttpUrl(rawUrl, baseUrl) ?: return null
        return if (normalized.contains("image.tmdb.org/t/p/original/", ignoreCase = true)) {
            normalized.replace(
                Regex("""image\.tmdb\.org/t/p/original/""", RegexOption.IGNORE_CASE),
                "image.tmdb.org/t/p/${size.pathToken}/",
            )
        } else {
            normalized
        }
    }

    fun extractMovieSlug(slugOrUrl: String?): String? {
        val trimmed = slugOrUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        SLUG_PATH_EXTRACT_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.trim('/')?.takeIf { it.isNotEmpty() }?.let {
            return it
        }
        val withoutQuery = trimmed.substringBefore('?').substringBefore('#').trimEnd('/')
        val lastSeg = withoutQuery.substringAfterLast('/').trim()
        return lastSeg.takeIf { it.isNotEmpty() && !it.equals("phim", ignoreCase = true) && !it.equals("movies", ignoreCase = true) }
    }

    /**
     * Computes accurate pagination `hasNext` from KhoPhim `{ page, page_size, total, items }`.
     */
    fun hasNextPage(
        response: KhoPhimPagedMoviesResponse?,
        requestedPage: Int,
        mappedItemCount: Int,
    ): Boolean {
        if (response == null || mappedItemCount <= 0) return false
        val safeRequested = requestedPage.coerceAtLeast(1)
        val effectivePage = maxOf(safeRequested, response.page ?: safeRequested)
        val pageSize = (response.pageSize ?: KhoPhimApi.DEFAULT_PAGE_SIZE).coerceAtLeast(1)
        val total = response.total ?: return false
        if (total <= 0) return false
        return (effectivePage.toLong() * pageSize.toLong()) < total.toLong()
    }

    /**
     * Formats `last_change` information returned by `GET /updated` (new episodes, quality upgrade, new movie).
     */
    fun formatLastChangeSummary(lastChange: KhoPhimLastChangeDto?): String? {
        if (lastChange == null) return null
        return when (lastChange.kind?.trim()?.lowercase(Locale.ROOT)) {
            "new_episode" -> {
                val added = lastChange.episodesAdded?.filter { it.isNotBlank() }.orEmpty()
                if (added.isNotEmpty()) "Mới thêm: ${added.joinToString(", ")}" else "Tập mới"
            }
            "quality" -> {
                val from = lastChange.qualityFrom?.trim()?.takeIf { it.isNotEmpty() }
                val to = lastChange.qualityTo?.trim()?.takeIf { it.isNotEmpty() }
                when {
                    from != null && to != null -> "Nâng chất lượng: $from -> $to"
                    to != null -> "Chất lượng mới: $to"
                    else -> "Cập nhật chất lượng"
                }
            }
            "new_movie" -> "Phim mới"
            "updated", "metadata" -> "Mới cập nhật"
            else -> null
        }
    }

    /**
     * Maps KhoPhim list/search/updated/block items to Cloudstream [SearchResponse] cards.
     */
    fun MainAPI.mapKhoPhimSearchResponses(
        items: List<KhoPhimMovieListItemDto>?,
        fromSearch: Boolean,
        catalogPath: String? = null,
    ): List<SearchResponse> {
        if (items.isNullOrEmpty()) return emptyList()
        val mainUrlClean = this.mainUrl.trimEnd('/')
        val catalogLower = catalogPath?.lowercase(Locale.ROOT).orEmpty()
        val catalogIsMovie = catalogLower.contains("movie_type/phim-le")
        val catalogIsSeries = catalogLower.contains("movie_type/phim-bo") ||
            catalogLower.contains("chuong-trinh-truyen-h") ||
            catalogLower.contains("talk-show")

        val seenSlugs = HashSet<String>(items.size * 2)
        val out = ArrayList<SearchResponse>(items.size)

        for (item in items) {
            if (item.itemType != null &&
                !item.itemType.equals("movie", ignoreCase = true) &&
                item.slug.isNullOrBlank()
            ) {
                continue
            }
            val slug = item.slug?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (!seenSlugs.add(slug.lowercase(Locale.ROOT))) continue

            val primaryTitle = item.title?.trim()?.takeIf { it.isNotEmpty() }
                ?: item.originName?.trim()?.takeIf { it.isNotEmpty() }
                ?: continue
            val origTitle = item.originName?.trim()?.takeIf {
                it.isNotEmpty() && !it.equals(primaryTitle, ignoreCase = true)
            }

            val displayTitle = if (fromSearch && origTitle != null && !primaryTitle.contains(origTitle, ignoreCase = true)) {
                "$primaryTitle ($origTitle)"
            } else {
                primaryTitle
            }

            val itemUrl = "$mainUrlClean/phim/$slug"
            val verticalPoster = normalizeImageUrl(item.posterUrl, TmdbImageSize.CARD_POSTER, mainUrlClean)
                ?: normalizeImageUrl(item.thumbUrl, TmdbImageSize.CARD_POSTER, mainUrlClean)
                ?: normalizeImageUrl(item.imageUrl, TmdbImageSize.CARD_POSTER, mainUrlClean)

            val languageJoined = item.languages?.filter { it.isNotBlank() }?.joinToString(", ")?.takeIf { it.isNotEmpty() }
            val currentEpMarker = deriveListCurrentEpisodeMarker(item)
            val hasExplicitBadgeData = languageJoined != null || currentEpMarker != null

            val finalPosterUrl = if (verticalPoster != null && hasExplicitBadgeData) {
                val badgeMask = NguonCParser.computePosterBadgeMask(languageJoined, currentEpMarker)
                LocalHlsProxy.buildPosterUrl(
                    rawPosterUrl = verticalPoster,
                    badgeMask = badgeMask,
                    sourceId = SOURCE_ID,
                )
            } else {
                verticalPoster
            }

            val yearVal = NguonCParser.parseYear(item.year)
            val searchQuality = NguonCParser.parseSearchQuality(item.quality, item.latestEpisode)
            val isSeries = classifyListItemIsSeries(item, catalogIsMovie, catalogIsSeries)

            val card = if (isSeries) {
                newAnimeSearchResponse(
                    name = displayTitle,
                    url = itemUrl,
                    type = TvType.TvSeries,
                    fix = false,
                ) {
                    this.posterUrl = finalPosterUrl
                    this.year = yearVal
                    this.otherName = origTitle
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
                    this.year = yearVal
                    this.quality = searchQuality
                }
            }
            out.add(card)
        }
        return out
    }

    /**
     * Maps `GET /movies/{slug}` + `GET /movies/{raw_movie_id}/episodes` into [MovieLoadResponse] (Phim lẻ)
     * or [TvSeriesLoadResponse] (Phim bộ / TV Shows / Anime) without creating fake episodes.
     */
    suspend fun MainAPI.buildKhoPhimLoadResponse(
        detail: KhoPhimMovieDetailDto,
        episodes: List<KhoPhimEpisodeDto>,
    ): LoadResponse? {
        val slug = detail.slug?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val rawMovieId = detail.rawMovieId ?: detail.fallbackId ?: return null
        val title = NguonCParser.formatDetailTitle(detail.title, detail.originName) ?: return null
        val mainUrlClean = this.mainUrl.trimEnd('/')
        val canonicalUrl = fixUrlNull("/phim/$slug") ?: "$mainUrlClean/phim/$slug"

        val verticalPoster = normalizeImageUrl(detail.posterUrl, TmdbImageSize.DETAIL_POSTER, mainUrlClean)
            ?: normalizeImageUrl(detail.thumbUrl, TmdbImageSize.DETAIL_POSTER, mainUrlClean)
        val horizontalBackdrop = normalizeImageUrl(detail.backdropUrl, TmdbImageSize.BACKDROP, mainUrlClean)
            ?: normalizeImageUrl(detail.thumbUrl, TmdbImageSize.BACKDROP, mainUrlClean)
            ?: detail.gallery?.firstNotNullOfOrNull { g ->
                normalizeImageUrlString(g.url, TmdbImageSize.BACKDROP, mainUrlClean)
            }
            ?: verticalPoster

        val yearVal = NguonCParser.parseYear(detail.year)
        val plot = NguonCParser.cleanHtmlDescription(detail.description)
        val scoreVal = detail.voteAverage?.takeIf { it in 0.1..10.0 }?.let { Score.from10(it) }

        val genreNames = detail.genres.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }
        val countryNames = detail.countries.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }
        val movieTypeNames = detail.movieTypes.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }
        val tagNames = detail.tags.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }

        val sortedEpisodes = sortEpisodesDeterministically(episodes)
        val isSeries = classifyDetailIsSeries(detail, movieTypeNames, sortedEpisodes)

        val isAnime = genreNames.any {
            val f = NguonCParser.foldVietnameseAscii(it)
            f.contains("hoat hinh") || f.contains("anime")
        } || movieTypeNames.any {
            NguonCParser.foldVietnameseAscii(it).contains("hoat hinh")
        }

        val isAsianDrama = !isAnime && countryNames.any { c ->
            when (NguonCParser.foldVietnameseAscii(c)) {
                "han quoc", "trung quoc", "nhat ban", "thai lan", "dai loan", "hong kong" -> true
                else -> false
            }
        }

        val scheduleRuntime = detail.schedule?.episodes
            ?.firstNotNullOfOrNull { it.runtime?.takeIf { r -> r in 1..600 } }
        val durationMinutes = NguonCParser.parseDurationMinutes(detail.duration)
            ?.takeIf { if (isSeries) it <= 240 else it <= 600 }
            ?: scheduleRuntime

        val contentRating = if (genreNames.any { it.contains("18+") }) "T18" else null
        val tags = buildDetailTags(
            quality = detail.quality,
            isSeries = isSeries,
            playableEpisodeCount = sortedEpisodes.size,
            episodeTotal = detail.episodeTotal,
            movieTypes = movieTypeNames,
            countries = countryNames,
            genres = genreNames,
            extraTags = tagNames,
        )

        val actorsList = buildActorAndDirectorList(detail.directors, detail.actors, mainUrlClean)
        val otherSeasonRecs = buildOtherSeasonRecommendations(detail.otherSeasons, mainUrlClean)
        val trailerUrl = NguonCParser.normalizeHttpUrl(extractJsonString(detail.trailerUrl), mainUrlClean)

        // 1. Phim lẻ (!isSeries): Strictly MovieLoadResponse with zero fake episodes
        if (!isSeries) {
            val movieType = if (isAnime) TvType.AnimeMovie else TvType.Movie
            val playableMovieEpisode = sortedEpisodes.firstOrNull { ep ->
                ep.sources.orEmpty().any { !it.embedUrl.isNullOrBlank() || extractJsonString(it.playUrl) != null }
            }
            val payloadJson = if (playableMovieEpisode == null) {
                ""
            } else {
                toJson(
                    KhoPhimLinkPayload(
                        rawMovieId = rawMovieId,
                        movieSlug = slug,
                        isMovie = true,
                        episodeId = playableMovieEpisode.id,
                        episodeSlug = playableMovieEpisode.slug,
                        episodeOrderIndex = playableMovieEpisode.orderIndex,
                        episodeLabel = playableMovieEpisode.episodeLabel,
                        qualityHint = detail.quality,
                    )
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
                this.year = yearVal
                this.plot = plot
                this.score = scoreVal
                this.contentRating = contentRating
                this.tags = tags.takeIf { it.isNotEmpty() }
                this.duration = durationMinutes
                this.comingSoon = playableMovieEpisode == null
                this.actors = actorsList.takeIf { it.isNotEmpty() }
                this.recommendations = otherSeasonRecs.takeIf { it.isNotEmpty() }
                if (trailerUrl != null) addTrailer(trailerUrl)
            }
        }

        // 2. Phim bộ / TV Shows / Anime (isSeries): TvSeriesLoadResponse preserving episode_label and order_index
        val scheduleByEpNum = HashMap<Int, KhoPhimScheduleEpisodeDto>()
        for (schEp in detail.schedule?.episodes.orEmpty()) {
            val n = schEp.episode ?: continue
            if (n > 0 && !scheduleByEpNum.containsKey(n)) {
                scheduleByEpNum[n] = schEp
            }
        }

        data class LanguageTabGroup(
            val canonicalDisplay: String,
            val rawLanguageKey: String,
            val priority: Int,
            val entries: MutableList<Pair<KhoPhimEpisodeDto, KhoPhimEpisodeSourceDto>>,
        )

        val tabMap = LinkedHashMap<String, LanguageTabGroup>()
        for (ep in sortedEpisodes) {
            val validSources = ep.sources.orEmpty().filter { src ->
                !src.embedUrl.isNullOrBlank() || extractJsonString(src.playUrl) != null
            }
            val seenLangInEp = HashSet<String>()
            for (src in validSources) {
                val displayLang = KhoPhimResolver.formatLanguageDisplayName(src.languageName)
                val baseFolded = NguonCParser.foldVietnameseAscii(displayLang).ifEmpty { "phu de" }
                val tabKey = if (seenLangInEp.add(baseFolded)) {
                    baseFolded
                } else {
                    "$baseFolded#${seenLangInEp.size + 1}"
                }
                val group = tabMap.getOrPut(tabKey) {
                    val suffixIdx = tabKey.substringAfter('#', "").toIntOrNull()
                    val tabTitle = if (suffixIdx != null) "$displayLang #$suffixIdx" else displayLang
                    LanguageTabGroup(
                        canonicalDisplay = tabTitle,
                        rawLanguageKey = src.languageName?.trim().orEmpty(),
                        priority = NguonCParser.classifyServerKind(src.languageName).priority,
                        entries = ArrayList(),
                    )
                }
                group.entries.add(ep to src)
            }
        }

        val orderedTabs = tabMap.values.sortedBy { it.priority }
        val csEpisodes = ArrayList<Episode>(sortedEpisodes.size * orderedTabs.size.coerceAtLeast(1))
        val seasonNamesList = ArrayList<SeasonData>(orderedTabs.size)

        for ((tabIdx, tab) in orderedTabs.withIndex()) {
            val seasonNum = tabIdx + 1
            seasonNamesList.add(SeasonData(season = seasonNum, name = tab.canonicalDisplay))

            for ((entryIdx, pair) in tab.entries.withIndex()) {
                val (ep, src) = pair
                // Preserve exact episode_label from API as required
                val preservedLabel = ep.episodeLabel?.trim()?.takeIf { it.isNotEmpty() }
                    ?: ep.slug?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "Tập ${ep.orderIndex ?: (entryIdx + 1)}"

                val numericEp = parseEpisodeNumber(ep.episodeLabel, ep.slug, ep.orderIndex)
                val schMeta = numericEp?.let { scheduleByEpNum[it] }
                val epThumb = normalizeImageUrl(ep.imageUrl, TmdbImageSize.BACKDROP, mainUrlClean)
                    ?: horizontalBackdrop

                val payloadJson = toJson(
                    KhoPhimLinkPayload(
                        rawMovieId = rawMovieId,
                        movieSlug = slug,
                        isMovie = false,
                        episodeId = ep.id,
                        episodeSlug = ep.slug,
                        episodeOrderIndex = ep.orderIndex,
                        episodeLabel = preservedLabel,
                        preferredLanguage = src.languageName,
                        preferredVideoSourceId = src.videoSourceId,
                        qualityHint = detail.quality,
                    )
                )

                csEpisodes.add(
                    newEpisode(data = payloadJson) {
                        this.name = preservedLabel
                        this.episode = numericEp
                        this.season = seasonNum
                        this.posterUrl = epThumb
                        this.runTime = schMeta?.runtime?.takeIf { it > 0 }
                        this.date = parseIsoDateEpochMs(schMeta?.airDate)
                    }
                )
            }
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
            this.year = yearVal
            this.plot = plot
            this.score = scoreVal
            this.contentRating = contentRating
            this.tags = tags.takeIf { it.isNotEmpty() }
            this.duration = durationMinutes
            this.seasonNames = seasonNamesList.takeIf { it.isNotEmpty() }
            this.showStatus = mapShowStatus(detail.status, sortedEpisodes.size, detail.episodeTotal)
            this.comingSoon = csEpisodes.isEmpty()
            this.actors = actorsList.takeIf { it.isNotEmpty() }
            this.recommendations = otherSeasonRecs.takeIf { it.isNotEmpty() }
            if (trailerUrl != null) addTrailer(trailerUrl)
        }
    }

    internal fun toJson(payload: KhoPhimLinkPayload): String {
        return NguonCParser.mapper.writeValueAsString(payload)
    }

    internal fun parseLinkPayload(data: String?): KhoPhimLinkPayload? {
        val trimmed = data?.trim()?.takeIf { it.startsWith("{") } ?: return null
        return runCatching {
            NguonCParser.mapper.readValue<KhoPhimLinkPayload>(trimmed)
                .takeIf { it.rawMovieId > 0L }
        }.getOrNull()
    }

    internal fun sortEpisodesDeterministically(episodes: List<KhoPhimEpisodeDto>): List<KhoPhimEpisodeDto> {
        if (episodes.size <= 1) return episodes
        return episodes.withIndex().sortedWith(
            compareBy<IndexedValue<KhoPhimEpisodeDto>> { (_, ep) ->
                ep.orderIndex ?: Int.MAX_VALUE
            }.thenBy { (_, ep) ->
                parseEpisodeNumber(ep.episodeLabel, ep.slug, null) ?: Int.MAX_VALUE
            }.thenBy { (idx, _) ->
                idx
            }
        ).map { it.value }
    }

    internal fun parseEpisodeNumber(label: String?, slug: String?, orderIndex: Int?): Int? {
        if (!label.isNullOrBlank()) {
            if (label.trim().equals("full", ignoreCase = true)) {
                return orderIndex?.takeIf { it > 0 } ?: 1
            }
            EPISODE_DIGITS_REGEX.find(label)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }?.let {
                return it
            }
        }
        if (!slug.isNullOrBlank()) {
            EPISODE_DIGITS_REGEX.find(slug.replace('-', ' '))?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }?.let {
                return it
            }
        }
        return orderIndex?.takeIf { it > 0 }
    }

    private fun deriveListCurrentEpisodeMarker(item: KhoPhimMovieListItemDto): String? {
        val epCur = item.episodeCurrent
        if (epCur != null && epCur <= 0) {
            return "Trailer"
        }
        item.latestEpisode?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        if (epCur != null && epCur > 0) {
            return if ((item.episodeTotal ?: 1) <= 1 && item.hasSeasons != true) "Full" else "Tập $epCur"
        }
        return null
    }

    private fun classifyListItemIsSeries(
        item: KhoPhimMovieListItemDto,
        catalogIsMovie: Boolean,
        catalogIsSeries: Boolean,
    ): Boolean {
        if (catalogIsMovie && item.hasSeasons != true && (item.episodeTotal ?: 1) <= 1) return false
        if (item.hasSeasons == true) return true
        if ((item.episodeTotal ?: 0) > 1 || (item.episodeCurrent ?: 0) > 1) return true
        val latestFolded = NguonCParser.foldVietnameseAscii(item.latestEpisode)
        if (latestFolded.startsWith("tap ") && latestFolded != "tap full") return true
        return catalogIsSeries
    }

    private fun classifyDetailIsSeries(
        detail: KhoPhimMovieDetailDto,
        movieTypeNames: List<String>,
        episodes: List<KhoPhimEpisodeDto>,
    ): Boolean {
        if (episodes.size > 1) return true
        val typeSaysPhimLe = movieTypeNames.any { NguonCParser.foldVietnameseAscii(it).contains("phim le") }
        val typeSaysPhimBo = movieTypeNames.any { NguonCParser.foldVietnameseAscii(it).contains("phim bo") }
        if (typeSaysPhimLe && !typeSaysPhimBo && detail.hasSeasons != true && (detail.episodeTotal ?: 1) <= 1) {
            return false
        }
        if (typeSaysPhimBo || detail.hasSeasons == true || (detail.episodeTotal ?: 0) > 1) {
            return true
        }
        if (episodes.size == 1) {
            val onlyEp = episodes[0]
            val labelFolded = NguonCParser.foldVietnameseAscii(onlyEp.episodeLabel)
            val slugFolded = NguonCParser.foldVietnameseAscii(onlyEp.slug)
            if (labelFolded == "full" || slugFolded == "tap-full" || slugFolded == "full") {
                return false
            }
        }
        return false
    }

    private fun mapShowStatus(
        rawStatus: String?,
        playableCount: Int,
        episodeTotal: Int?,
    ): ShowStatus? {
        return when (rawStatus?.trim()?.lowercase(Locale.ROOT)) {
            "completed", "complete", "full" -> ShowStatus.Completed
            "ongoing", "updating", "trailer", "upcoming" -> ShowStatus.Ongoing
            else -> {
                if (episodeTotal != null && episodeTotal > 0 && playableCount >= episodeTotal) {
                    ShowStatus.Completed
                } else if (playableCount > 0) {
                    ShowStatus.Ongoing
                } else {
                    null
                }
            }
        }
    }

    private fun buildDetailTags(
        quality: String?,
        isSeries: Boolean,
        playableEpisodeCount: Int,
        episodeTotal: Int?,
        movieTypes: List<String>,
        countries: List<String>,
        genres: List<String>,
        extraTags: List<String>,
    ): List<String> {
        val out = ArrayList<String>(12)
        val seen = HashSet<String>()

        fun addTag(raw: String?) {
            val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return
            val key = NguonCParser.foldVietnameseAscii(clean)
            if (key.isNotEmpty() && seen.add(key)) {
                out.add(clean)
            }
        }

        quality?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let { addTag(it) }
        if (isSeries) {
            when {
                episodeTotal != null && episodeTotal > 0 && playableEpisodeCount > 0 ->
                    addTag("$playableEpisodeCount/$episodeTotal tập")
                episodeTotal != null && episodeTotal > 0 ->
                    addTag("$episodeTotal tập")
                playableEpisodeCount > 0 ->
                    addTag("$playableEpisodeCount tập")
            }
        }
        for (c in countries) addTag(c)
        for (g in genres) addTag(g)
        for (mt in movieTypes) {
            val f = NguonCParser.foldVietnameseAscii(mt)
            if (f != "phim le" && f != "phim bo") addTag(mt)
        }
        for (t in extraTags) addTag(t)
        return out
    }

    private fun buildActorAndDirectorList(
        directors: List<KhoPhimPersonDto>?,
        actors: List<KhoPhimPersonDto>?,
        baseUrl: String,
    ): List<ActorData> {
        if (directors.isNullOrEmpty() && actors.isNullOrEmpty()) return emptyList()

        data class Candidate(
            val name: String,
            val role: String?,
            val imageUrl: String?,
            val isDirector: Boolean,
            val index: Int,
        )

        val candidates = ArrayList<Candidate>((directors?.size ?: 0) + (actors?.size ?: 0))
        val seen = HashSet<String>()

        directors.orEmpty().forEachIndexed { idx, p ->
            val name = p.name?.trim()?.takeIf { it.isNotEmpty() } ?: return@forEachIndexed
            if (seen.add("dir:${name.lowercase(Locale.ROOT)}")) {
                val img = normalizeImageUrl(p.imageUrlB2, TmdbImageSize.AVATAR, baseUrl)
                    ?: normalizeImageUrl(p.imageUrl, TmdbImageSize.AVATAR, baseUrl)
                candidates.add(Candidate(name, "Đạo diễn", img, isDirector = true, index = idx))
            }
        }

        actors.orEmpty().forEachIndexed { idx, p ->
            val name = p.name?.trim()?.takeIf { it.isNotEmpty() } ?: return@forEachIndexed
            if (seen.add("act:${name.lowercase(Locale.ROOT)}")) {
                val img = normalizeImageUrl(p.imageUrlB2, TmdbImageSize.AVATAR, baseUrl)
                    ?: normalizeImageUrl(p.imageUrl, TmdbImageSize.AVATAR, baseUrl)
                val role = p.character?.trim()?.takeIf { it.isNotEmpty() }
                candidates.add(Candidate(name, role, img, isDirector = false, index = idx))
            }
        }

        // Keep directors with photos & main cast with photos first so Cloudstream's horizontal cast row looks rich
        return candidates
            .sortedWith(
                compareBy<Candidate> { it.imageUrl == null }
                    .thenByDescending { it.isDirector }
                    .thenBy { it.index }
            )
            .take(MAX_DISPLAY_ACTORS)
            .map { c ->
                ActorData(
                    actor = Actor(c.name, c.imageUrl),
                    roleString = c.role,
                )
            }
    }

    private fun MainAPI.buildOtherSeasonRecommendations(
        otherSeasons: List<KhoPhimOtherSeasonDto>?,
        mainUrlClean: String,
    ): List<SearchResponse> {
        if (otherSeasons.isNullOrEmpty()) return emptyList()
        val seen = HashSet<String>(otherSeasons.size * 2)
        return otherSeasons
            .sortedWith(
                compareBy<KhoPhimOtherSeasonDto> { it.seasonNumber ?: Int.MAX_VALUE }
                    .thenBy { NguonCParser.parseYear(it.year) ?: Int.MAX_VALUE }
            )
            .mapNotNull { s ->
                val slug = s.slug?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                if (!seen.add(slug.lowercase(Locale.ROOT))) return@mapNotNull null
                val title = s.name?.trim()?.takeIf { it.isNotEmpty() }
                    ?: s.seasonNumber?.let { "Phần $it" }
                    ?: return@mapNotNull null
                val poster = normalizeImageUrl(s.posterUrl, TmdbImageSize.CARD_POSTER, mainUrlClean)
                val yr = NguonCParser.parseYear(s.year)
                newAnimeSearchResponse(
                    name = title,
                    url = "$mainUrlClean/phim/$slug",
                    type = TvType.TvSeries,
                    fix = false,
                ) {
                    this.posterUrl = poster
                    this.year = yr
                }
            }
    }

    private fun parseIsoDateEpochMs(rawDate: String?): Long? {
        val datePart = rawDate?.trim()?.let { ISO_DATE_ONLY_REGEX.find(it)?.groupValues?.getOrNull(1) } ?: return null
        return runCatching {
            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            sdf.parse(datePart)?.time
        }.getOrNull()
    }
}
