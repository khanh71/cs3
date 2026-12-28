package com.lotusstream.sources.khophim

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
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
import com.lotusstream.LocalHlsProxy
import com.lotusstream.NguonCParser
import java.util.Locale

/**
 * Deterministic mapper between KhoPhim Publisher API v1 payloads and Cloudstream domain models.
 *
 * Guarantees 100% UI & metadata parity with `NguonC`, `KKPhim`, and `VSMOV`:
 * - Pure Genre Tags (`extractPureGenreTags`): `LoadResponse.tags` contains strictly normalized genre
 *   names only — zero quality (`FHD`/`4K`), zero countries, zero episode counts, zero movie types or SEO tags.
 * - Standardized Vietnamese Age Rating (`contentRating`: `P`, `K`, `T13`, `T16`, `T18`) via [KhoPhimEnricher].
 * - Standardized Episode Naming (`normalizeKhoPhimEpisodeSpec` + [NguonCParser.resolveEpisodeDisplayName]):
 *   - Standard numbered episodes (`"Tập 01"`, `"Tập 001"`, `"Tập 12 (Cuối)"`) set `episode = N` and
 *     use the external/inline episode title when available (`"1. <Tên tập>"`), or `name = null` when
 *     untitled so Cloudstream natively renders uniform `"Tập 1"`, `"Tập 2"`, ... without `"1. Tập 01"` duplication.
 *   - Enriches every episode with bilingual (`vi-VN` -> `en-US` -> Cinemeta) episode title, synopsis
 *     `description`, 16:9 `w500` still thumbnail, rating `score`, `airDate`, and `runTime`.
 * - Movie/Series `plot` fallback to TMDB/Cinemeta when KhoPhim returns null or `"Nội dung đang được cập nhật"`.
 */
object KhoPhimParser {

    const val SOURCE_ID = "khophim"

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

    private val SLUG_PATH_EXTRACT_REGEX = Regex("""/(?:phim|movies)/([^/?#]+)""", RegexOption.IGNORE_CASE)
    private val PAREN_TITLED_EPISODE_REGEX = Regex(
        """^(?:tập|tap|ep|episode)\.?\s*#?\s*0*(\d+)\s*\((.+)\)\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val LEADING_SPECIAL_SUBTITLE_REGEX = Regex(
        """^(?:special|đặc\s*biệt|dac\s*biet)\s*[-–:]+\s*(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val LEADING_PHIM_GENRE_PREFIX_REGEX = Regex(
        """^phim\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val END_MARKER_TOKENS = setOf(
        "end",
        "cuoi",
        "tap cuoi",
        "final",
        "hoan tat",
    )
    private val EXTRA_NON_GENRE_FOLDED = setOf(
        "phim le",
        "phim bo",
        "phim dai tap",
        "phim ngan",
        "phim chieu rap",
        "chieu rap",
        "phim 18",
        "phim 18+",
        "18+",
        "tv show",
        "tv shows",
        "phim thuyet minh",
        "phim long tieng",
        "phim vietsub",
        "vietsub",
        "thuyet minh",
        "long tieng",
        "phu de",
        "raw",
        "nosub",
        "dang chieu",
        "sap chieu",
        "hoan tat",
        "trailer",
        "full",
    )
    private val KNOWN_COUNTRY_NAMES_FOLDED = setOf(
        "viet nam",
        "trung quoc",
        "han quoc",
        "nhat ban",
        "thai lan",
        "au my",
        "my",
        "hoa ky",
        "anh",
        "phap",
        "duc",
        "y",
        "tay ban nha",
        "bo dao nha",
        "nga",
        "an do",
        "dai loan",
        "hong kong",
        "philippines",
        "indonesia",
        "malaysia",
        "singapore",
        "canada",
        "uc",
        "australia",
        "new zealand",
        "brazil",
        "mexico",
        "argentina",
        "chile",
        "colombia",
        "thuy dien",
        "thuy si",
        "dan mach",
        "na uy",
        "phan lan",
        "ha lan",
        "bi",
        "ao",
        "ba lan",
        "sec",
        "hungary",
        "hy lap",
        "ireland",
        "scotland",
        "uk",
        "usa",
        "tho nhi ky",
        "iran",
        "israel",
        "a rap xe ut",
        "uae",
        "ai cap",
        "nam phi",
        "nigeria",
        "quoc gia khac",
        "chau a",
        "chau au",
        "chau phi",
        "bac my",
        "nam my",
        "quoc te",
    )
    private val NON_GENRE_EPISODE_OR_RUNTIME_REGEX = Regex(
        """^(?:\d+\s*/\s*\d+(?:\s*(?:tập|tap|ep))?|(?:tập|tap|ep|episode)\.?\s*#?\s*\d+.*|\d+\s*(?:tập|tap|ep|episodes|phần|phan|season|seasons|mùa|mua|phút|phut|p|min|mins)|full(?:\s*\d+\s*/\s*\d+)?|hoàn\s*tất.*)$""",
        RegexOption.IGNORE_CASE,
    )
    private val NON_GENRE_YEAR_OR_AGE_REGEX = Regex(
        """^(?:(?:19|20)\d{2}|p|k|t13|t16|t18|c13|c16|c18|12\+|13\+|15\+|16\+|18\+|pg|pg-?13|nc-?17|tv-?ma|tv-?14|tv-?pg|tv-?g|tv-?y7?)$""",
        RegexOption.IGNORE_CASE,
    )
    private val NON_GENRE_QUALITY_REGEX = Regex(
        """^(?:sd|hd|fhd|full\s*hd|uhd|qhd|2k|4k|8k|360p|480p|720p|1080p|1440p|2160p|cam|hdcam|camrip|hdtc|hdts|ts|tc|bluray|blu-ray|bdrip|brrip|web-?dl|webrip|hdrip|dvdrip|remux|hevc|x264|x265|h\.?264|h\.?265|hdr|hdr10\+?|dolby\s*vision)$""",
        RegexOption.IGNORE_CASE,
    )
    private val PLACEHOLDER_DESCRIPTION_FOLDED = setOf(
        "dang cap nhat",
        "noi dung dang duoc cap nhat",
        "noi dung dang cap nhat",
        "chua co noi dung",
        "chua co mo ta",
        "chua cap nhat",
        "updating",
        "updating...",
        "tba",
        "tbd",
        "n/a",
        "null",
    )

    private const val MAX_DISPLAY_ACTORS = 36

    enum class TmdbImageSize(val pathToken: String) {
        CARD_POSTER("w500"),
        DETAIL_POSTER("w780"),
        BACKDROP("w1280"),
        EPISODE_STILL("w500"),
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
     * Cleans HTML description and rejects KhoPhim placeholder strings such as
     * `"Nội dung đang được cập nhật"` so external TMDB/Cinemeta synopses can fill in cleanly.
     */
    fun cleanKhoPhimDescription(raw: String?): String? {
        val cleaned = NguonCParser.cleanHtmlDescription(raw) ?: return null
        val folded = NguonCParser.foldVietnameseAscii(cleaned).trimEnd('.')
        return if (folded.isEmpty() || folded in PLACEHOLDER_DESCRIPTION_FOLDED) null else cleaned
    }

    /**
     * Extracts strictly pure genre tags — guaranteed free of quality (`FHD`, `4K`), country (`Hàn Quốc`),
     * episode counts (`12/12 tập`), movie format (`Phim Bộ`, `Phim Chiếu Rạp`, `Phim dài tập`),
     * audio labels (`Thuyết Minh`, `Lồng Tiếng`, `Vietsub`), or age tags (`Phim 18+`).
     */
    fun extractPureGenreTags(
        rawGenres: List<String>,
        countryNamesToExclude: List<String> = emptyList(),
    ): List<String> {
        if (rawGenres.isEmpty()) return emptyList()
        val excludedCountriesFolded = countryNamesToExclude
            .map { NguonCParser.foldVietnameseAscii(it) }
            .filter { it.isNotEmpty() }
            .toSet()

        fun isForbiddenNonGenre(rawLabel: String, foldedLabel: String): Boolean {
            if (foldedLabel.isEmpty()) return true
            if (foldedLabel in EXTRA_NON_GENRE_FOLDED) return true
            if (foldedLabel in KNOWN_COUNTRY_NAMES_FOLDED) return true
            if (foldedLabel in excludedCountriesFolded) return true
            if (NON_GENRE_EPISODE_OR_RUNTIME_REGEX.matches(rawLabel)) return true
            if (NON_GENRE_YEAR_OR_AGE_REGEX.matches(rawLabel)) return true
            if (NON_GENRE_QUALITY_REGEX.matches(rawLabel)) return true
            return false
        }

        val preCleaned = ArrayList<String>(rawGenres.size)
        rawLoop@ for (raw in rawGenres) {
            var g = raw.trim()
            if (g.isEmpty()) continue
            val initialFolded = NguonCParser.foldVietnameseAscii(g)
            if (isForbiddenNonGenre(g, initialFolded)) continue

            // Strip redundant leading "Phim " on genre names (e.g. "Phim Hành Động" -> "Hành Động", "Phim Chính Kịch" -> "Chính Kịch")
            LEADING_PHIM_GENRE_PREFIX_REGEX.matchEntire(g)?.groupValues?.getOrNull(1)?.trim()?.let { remainder ->
                val remFolded = NguonCParser.foldVietnameseAscii(remainder)
                if (!isForbiddenNonGenre(remainder, remFolded)) {
                    g = remainder
                } else {
                    continue@rawLoop
                }
            }

            // Fix upstream KhoPhim genre typo "Gia Đinh" -> "Gia Đình"
            if (g.equals("Gia Đinh", ignoreCase = true)) {
                g = "Gia Đình"
            }

            val finalFolded = NguonCParser.foldVietnameseAscii(g)
            if (!isForbiddenNonGenre(g, finalFolded)) {
                preCleaned.add(g)
            }
        }
        return NguonCParser.extractGenreTagsOnly(preCleaned)
    }

    /**
     * Normalizes KhoPhim `episode_label` + `slug` using the exact same [NguonCParser.NormalizedEpisodeSpec]
     * standard as `NguonC`, `KKPhim`, and `VSMOV`, while also extracting inline parenthesized episode titles
     * such as `"Tập 01 (Special - Happy Hell-o-ween)"`.
     */
    fun normalizeKhoPhimEpisodeSpec(
        rawLabel: String?,
        rawSlug: String?,
        fallbackIndex: Int = 0,
    ): Pair<NguonCParser.NormalizedEpisodeSpec, String?> {
        val cleanLabel = rawLabel?.trim().orEmpty()
        val cleanSlug = rawSlug?.trim().orEmpty()

        PAREN_TITLED_EPISODE_REGEX.matchEntire(cleanLabel)?.let { m ->
            val epNum = m.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
            val insideParens = m.groupValues[2].trim()
            val insideFolded = NguonCParser.foldVietnameseAscii(insideParens)
            if (epNum != null && insideFolded.isNotEmpty() && insideFolded !in END_MARKER_TOKENS) {
                val strippedSpecial = LEADING_SPECIAL_SUBTITLE_REGEX.matchEntire(insideParens)
                    ?.groupValues?.getOrNull(1)?.trim()
                    ?: insideParens
                val normalizedInline = NguonCParser.normalizeExternalEpisodeTitle(strippedSpecial, epNum)
                val spec = NguonCParser.NormalizedEpisodeSpec(
                    episodeNumber = epNum,
                    cloudstreamName = null,
                    canonicalLabel = "Tập $epNum",
                    sortWeight = epNum.toDouble(),
                )
                return spec to normalizedInline
            }
        }

        val effectiveName = cleanLabel.ifEmpty { cleanSlug.ifEmpty { "${fallbackIndex.coerceAtLeast(1)}" } }
        val effectiveSlug = cleanSlug.ifEmpty { "tap-${fallbackIndex.coerceAtLeast(1)}" }
        val spec = NguonCParser.normalizeEpisodeSpec(effectiveName, effectiveSlug, fallbackIndex)
        return spec to null
    }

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
                it.isNotBlank() && !it.equals(primaryTitle, ignoreCase = true)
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

    internal fun classifyDetailIsSeries(
        detail: KhoPhimMovieDetailDto,
        episodes: List<KhoPhimEpisodeDto>,
    ): Boolean {
        if (episodes.size > 1) return true
        val movieTypeNames = detail.movieTypes.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }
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

    /**
     * Maps `GET /movies/{slug}` + `GET /movies/{raw_movie_id}/episodes` + [KhoPhimEnricher.EnrichedMeta]
     * into [MovieLoadResponse] (Phim lẻ) or [TvSeriesLoadResponse] (Phim bộ / TV Shows / Anime).
     */
    suspend fun MainAPI.buildKhoPhimLoadResponse(
        detail: KhoPhimMovieDetailDto,
        episodes: List<KhoPhimEpisodeDto>,
        enrichedMeta: KhoPhimEnricher.EnrichedMeta? = null,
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
            ?: enrichedMeta?.backdropUrl
            ?: verticalPoster

        val yearVal = NguonCParser.parseYear(detail.year)

        // Description fallback: KhoPhim cleaned HTML -> TMDB vi-VN -> TMDB en-US -> Cinemeta
        val plot = cleanKhoPhimDescription(detail.description) ?: enrichedMeta?.overview

        val scoreDouble = detail.voteAverage?.takeIf { it in 0.1..10.0 }
            ?: enrichedMeta?.scoreOutOf10?.takeIf { it in 0.1..10.0 }
        val scoreVal = scoreDouble?.let { Score.from10(it) }

        val rawGenreNames = detail.genres.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }
        val countryNames = detail.countries.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }
        val movieTypeNames = detail.movieTypes.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }

        val sortedEpisodes = sortEpisodesDeterministically(episodes)
        val isSeries = classifyDetailIsSeries(detail, sortedEpisodes)

        val effectiveGenres = if (rawGenreNames.isNotEmpty()) rawGenreNames else enrichedMeta?.genres.orEmpty()
        // Pure genre tags ONLY (zero quality, country, episode count, movie type, or SEO tags!)
        val pureGenreTags = extractPureGenreTags(
            rawGenres = effectiveGenres,
            countryNamesToExclude = countryNames,
        )

        val isAnime = effectiveGenres.any {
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
        val durationMinutes = NguonCParser.resolveNormalizedDurationMinutes(
            rawTime = detail.duration,
            tmdbDurationMinutes = enrichedMeta?.durationMinutes ?: scheduleRuntime,
            isSeries = isSeries,
        )

        // Standardized Vietnamese Age Rating (P, K, T13, T16, T18)
        val contentRating = enrichedMeta?.contentRating
            ?: NguonCParser.extractNormalizedContentRating(media = null, genres = effectiveGenres + movieTypeNames)

        val actorsList = buildActorAndDirectorList(detail.directors, detail.actors, mainUrlClean)
            .ifEmpty { enrichedMeta?.actors.orEmpty() }
        val otherSeasonRecs = buildOtherSeasonRecommendations(detail.otherSeasons, mainUrlClean)
        val trailerUrl = NguonCParser.normalizeHttpUrl(extractJsonString(detail.trailerUrl), mainUrlClean)
        val imdbId = enrichedMeta?.imdbId?.takeIf { it.startsWith("tt", ignoreCase = true) }
        val tmdbId = enrichedMeta?.tmdbId?.takeIf { it > 0 }?.toString()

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
                this.tags = pureGenreTags.takeIf { it.isNotEmpty() }
                this.duration = durationMinutes
                this.comingSoon = playableMovieEpisode == null
                this.actors = actorsList.takeIf { it.isNotEmpty() }
                this.recommendations = otherSeasonRecs.takeIf { it.isNotEmpty() }
                if (imdbId != null) addImdbId(imdbId)
                if (tmdbId != null) addTMDbId(tmdbId)
                if (trailerUrl != null) addTrailer(trailerUrl)
            }
        }

        // 2. Phim bộ / TV Shows / Anime (isSeries): TvSeriesLoadResponse with standardized episode naming & full per-episode metadata
        val scheduleByEpNum = HashMap<Int, KhoPhimScheduleEpisodeDto>()
        for (schEp in detail.schedule?.episodes.orEmpty()) {
            val n = schEp.episode ?: continue
            if (n > 0 && !scheduleByEpNum.containsKey(n)) {
                scheduleByEpNum[n] = schEp
            }
        }

        data class PreparedTabEpisode(
            val ep: KhoPhimEpisodeDto,
            val src: KhoPhimEpisodeSourceDto,
            val spec: NguonCParser.NormalizedEpisodeSpec,
            val inlineSubtitle: String?,
            val encounterIndex: Int,
        )

        data class LanguageTabGroup(
            val canonicalDisplay: String,
            val priority: Int,
            val entries: MutableList<PreparedTabEpisode>,
        )

        val tabMap = LinkedHashMap<String, LanguageTabGroup>()
        for ((epIdx, ep) in sortedEpisodes.withIndex()) {
            val validSources = ep.sources.orEmpty().filter { src ->
                !src.embedUrl.isNullOrBlank() || extractJsonString(src.playUrl) != null
            }
            if (validSources.isEmpty()) continue

            val (spec, inlineSubtitle) = normalizeKhoPhimEpisodeSpec(
                rawLabel = ep.episodeLabel,
                rawSlug = ep.slug,
                fallbackIndex = ep.orderIndex ?: (epIdx + 1),
            )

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
                        priority = NguonCParser.classifyServerKind(src.languageName).priority,
                        entries = ArrayList(),
                    )
                }
                group.entries.add(
                    PreparedTabEpisode(
                        ep = ep,
                        src = src,
                        spec = spec,
                        inlineSubtitle = inlineSubtitle,
                        encounterIndex = epIdx,
                    )
                )
            }
        }

        val orderedTabs = tabMap.values.sortedBy { it.priority }
        val fallbackEpPoster = enrichedMeta?.backdropUrl ?: horizontalBackdrop
        val csEpisodes = ArrayList<Episode>(sortedEpisodes.size * orderedTabs.size.coerceAtLeast(1))
        val seasonNamesList = ArrayList<SeasonData>(orderedTabs.size)

        for ((tabIdx, tab) in orderedTabs.withIndex()) {
            val seasonNum = tabIdx + 1
            seasonNamesList.add(SeasonData(season = seasonNum, name = tab.canonicalDisplay))

            val sortedTabEntries = tab.entries.sortedWith(
                compareBy<PreparedTabEpisode> { it.ep.orderIndex ?: Int.MAX_VALUE }
                    .thenBy { it.spec.sortWeight }
                    .thenBy { it.encounterIndex }
            )

            for (item in sortedTabEntries) {
                val ep = item.ep
                val src = item.src
                val spec = item.spec
                val numericEp = spec.episodeNumber
                val externalEpMeta = numericEp?.let { enrichedMeta?.episodesByNumber?.get(it) }
                val schMeta = numericEp?.let { scheduleByEpNum[it] }

                // Resolve normalized episode display name identical to Nguồn C / KKPhim / VSMOV:
                // - Uses TMDB (vi-VN -> en-US) / Cinemeta / inline / schedule title when genuinely titled ("1. <Tên tập>").
                // - Leaves `name = null` when untitled so Cloudstream renders uniform "Tập 1", "Tập 2", ...
                val candidateTitle = externalEpMeta?.name
                    ?: item.inlineSubtitle
                    ?: schMeta?.name?.let { NguonCParser.normalizeExternalEpisodeTitle(it, numericEp) }
                val normalizedDisplayName = NguonCParser.resolveEpisodeDisplayName(
                    spec = spec,
                    externalEpisodeName = candidateTitle,
                    isSeries = true,
                )

                val epStillUrl = externalEpMeta?.posterUrl
                    ?: normalizeImageUrl(ep.imageUrl, TmdbImageSize.EPISODE_STILL, mainUrlClean)
                    ?: fallbackEpPoster

                val epDescription = externalEpMeta?.description
                val epScore = externalEpMeta?.scoreOutOf10
                    ?.takeIf { it in 0.1..10.0 }
                    ?.let { Score.from10(it) }
                val epAirDateMs = externalEpMeta?.airDateEpochMs
                    ?: NguonCParser.parseIsoDateToEpochMs(schMeta?.airDate)
                val epRunTime = externalEpMeta?.runTimeMinutes
                    ?: schMeta?.runtime?.takeIf { it in 1..300 }

                val payloadJson = toJson(
                    KhoPhimLinkPayload(
                        rawMovieId = rawMovieId,
                        movieSlug = slug,
                        isMovie = false,
                        episodeId = ep.id,
                        episodeSlug = ep.slug,
                        episodeOrderIndex = ep.orderIndex,
                        episodeLabel = ep.episodeLabel,
                        preferredLanguage = src.languageName,
                        preferredVideoSourceId = src.videoSourceId,
                        qualityHint = detail.quality,
                    )
                )

                csEpisodes.add(
                    newEpisode(data = payloadJson) {
                        this.name = normalizedDisplayName
                        this.episode = numericEp
                        this.season = seasonNum
                        this.posterUrl = epStillUrl
                        this.description = epDescription
                        this.score = epScore
                        this.date = epAirDateMs
                        this.runTime = epRunTime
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
            this.tags = pureGenreTags.takeIf { it.isNotEmpty() }
            this.duration = durationMinutes
            this.seasonNames = seasonNamesList.takeIf { it.isNotEmpty() }
            this.showStatus = mapShowStatus(detail.status, sortedEpisodes.size, detail.episodeTotal)
            this.comingSoon = csEpisodes.isEmpty()
            this.actors = actorsList.takeIf { it.isNotEmpty() }
            this.recommendations = otherSeasonRecs.takeIf { it.isNotEmpty() }
            if (imdbId != null) addImdbId(imdbId)
            if (tmdbId != null) addTMDbId(tmdbId)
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
            }.thenBy { (idx, ep) ->
                normalizeKhoPhimEpisodeSpec(ep.episodeLabel, ep.slug, idx + 1).first.sortWeight
            }.thenBy { (idx, _) ->
                idx
            }
        ).map { it.value }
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
                val role = NguonCParser.cleanCharacterRoleName(p.character)
                candidates.add(Candidate(name, role, img, isDirector = false, index = idx))
            }
        }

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
}
