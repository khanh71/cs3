package com.lotusstream.sources.khophim

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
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
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lotusstream.FastHttpClient
import com.lotusstream.NguonCParser
import com.lotusstream.PosterBadgeOverlay
import java.io.InputStream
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
        "category/genre/chuong-trinh-truyen-hinh" to "TV Shows",
        "category/genre/hoat-hinh" to "Hoạt hình",
        "category/country/viet-nam" to "Phim Việt Nam",
        "category/country/trung-quoc" to "Phim Trung Quốc",
        "category/country/han-quoc" to "Phim Hàn Quốc",
        "category/country/au-my" to "Phim Âu Mỹ",
        "category/movie_type/phim-chieu-rap" to "Phim chiếu rạp",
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
        "viet sub",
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
        "fullhd",
        "webdl",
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

    private const val MAX_DISPLAY_ACTORS = 10
    private const val TMDB_ORIGINAL_PATH_SEGMENT = "image.tmdb.org/t/p/original/"

    internal data class PreparedKhoPhimEpisode(
        val dto: KhoPhimEpisodeDto,
        val spec: NguonCParser.NormalizedEpisodeSpec,
        val inlineSubtitle: String?,
    )

    enum class TmdbImageSize(val pathToken: String) {
        CARD_POSTER("w500"),
        DETAIL_POSTER("w780"),
        BACKDROP("w1280"),
        EPISODE_STILL("w500"),
        AVATAR("w342"),
    }

    fun normalizeImageUrl(
        rawUrl: String?,
        size: TmdbImageSize,
        baseUrl: String = KhoPhimConfig.DEFAULT_SITE_URL,
    ): String? {
        return normalizeImageUrlString(rawUrl, size, baseUrl)
    }

    fun normalizeImageUrlString(
        rawUrl: String?,
        size: TmdbImageSize,
        baseUrl: String = KhoPhimConfig.DEFAULT_SITE_URL,
    ): String? {
        val normalized = NguonCParser.normalizeHttpUrl(rawUrl, baseUrl) ?: return null
        val idx = normalized.indexOf(TMDB_ORIGINAL_PATH_SEGMENT, ignoreCase = true)
        if (idx < 0) return normalized
        val afterIdx = idx + TMDB_ORIGINAL_PATH_SEGMENT.length
        return buildString(normalized.length) {
            append(normalized, 0, idx)
            append("image.tmdb.org/t/p/")
            append(size.pathToken)
            append('/')
            append(normalized, afterIdx, normalized.length)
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
        val excludedCountriesFolded = if (countryNamesToExclude.isEmpty()) {
            emptySet()
        } else {
            val s = HashSet<String>(countryNamesToExclude.size * 2)
            for (c in countryNamesToExclude) {
                val fc = NguonCParser.foldVietnameseAscii(c)
                if (fc.isNotEmpty()) s.add(fc)
            }
            s
        }

        fun isForbiddenNonGenre(rawLabel: String, foldedLabel: String): Boolean {
            if (foldedLabel.isEmpty()) return true
            if (foldedLabel in EXTRA_NON_GENRE_FOLDED) return true
            if (foldedLabel in KNOWN_COUNTRY_NAMES_FOLDED) return true
            if (excludedCountriesFolded.isNotEmpty() && foldedLabel in excludedCountriesFolded) return true
            if (NON_GENRE_YEAR_OR_AGE_REGEX.matches(foldedLabel)) return true
            if (NON_GENRE_QUALITY_REGEX.matches(foldedLabel)) return true
            if (NON_GENRE_EPISODE_OR_RUNTIME_REGEX.matches(rawLabel)) return true
            if (NguonCParser.classifyServerKind(foldedLabel) != NguonCParser.AudioServerKind.OTHER) return true
            return false
        }

        val out = ArrayList<String>(rawGenres.size)
        val seenFolded = HashSet<String>(rawGenres.size * 2)
        for (raw in rawGenres) {
            var g = raw.trim()
            if (g.isEmpty()) continue
            var folded = NguonCParser.foldVietnameseAscii(g)
            if (isForbiddenNonGenre(g, folded)) continue

            // Strip redundant leading "Phim " on genre names (e.g. "Phim Hành Động" -> "Hành Động")
            if (folded.startsWith("phim ") && folded.length > 5) {
                val remainder = LEADING_PHIM_GENRE_PREFIX_REGEX.matchEntire(g)?.groupValues?.getOrNull(1)?.trim()
                if (!remainder.isNullOrEmpty()) {
                    val remFolded = folded.substring(5).trimStart()
                    if (isForbiddenNonGenre(remainder, remFolded)) continue
                    g = remainder
                    folded = remFolded
                }
            }

            // Fix upstream KhoPhim genre typo "Gia Đinh" -> "Gia Đình"
            if (folded == "gia dinh" && g.equals("Gia Đinh", ignoreCase = true)) {
                g = "Gia Đình"
            }

            if (seenFolded.add(folded)) {
                out.add(g)
            }
        }
        return out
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

    fun parsePagedMoviesJson(
        json: String?,
        includeOriginName: Boolean = true,
    ): KhoPhimPagedMoviesResponse? {
        if (json.isNullOrBlank()) return null
        return try {
            NguonCParser.mapper.factory.createParser(json).use { p ->
                parsePagedMoviesStream(p, includeOriginName)
            }
        } catch (e: Exception) {
            logError(e)
            null
        }
    }

    fun parsePagedMoviesStream(
        inputStream: InputStream,
        includeOriginName: Boolean = true,
    ): KhoPhimPagedMoviesResponse? {
        return try {
            NguonCParser.mapper.factory.createParser(inputStream).use { p ->
                parsePagedMoviesStream(p, includeOriginName)
            }
        } catch (e: Exception) {
            logError(e)
            null
        }
    }

    /**
     * Single-pass UTF-8 streaming parser for KhoPhim `/movies`, `/updated`, `/search`, and `/category` pages.
     * Reads strictly the minimal card fields (`id`, `slug`, `title`, 1 vertical poster URL, `languages`,
     * `quality`, `has_seasons`, `episode_total`, `episode_current`, `latest_episode`), skipping `year`,
     * horizontal `backdrop_url`, and `origin_name` (on non-search catalog pages when `title` exists).
     */
    fun parsePagedMoviesStream(
        p: JsonParser,
        includeOriginName: Boolean = true,
    ): KhoPhimPagedMoviesResponse? {
        if (p.nextToken() != JsonToken.START_OBJECT) return null

        var status: String? = null
        var page: Int? = null
        var pageSize: Int? = null
        var total: Int? = null
        var items: List<KhoPhimMovieListItemDto>? = null

        FastHttpClient.forEachObjectField(p) { f, t ->
            when (f) {
                "status" -> status = NguonCParser.readTrimmedScalar(p, t)
                "page" -> page = FastHttpClient.readNullableInt(p, t)
                "page_size" -> pageSize = FastHttpClient.readNullableInt(p, t)
                "total" -> total = FastHttpClient.readNullableInt(p, t)
                "items" -> items = parseStreamKhoPhimListItems(p, t, includeOriginName)
                else -> if (t == JsonToken.START_OBJECT || t == JsonToken.START_ARRAY) p.skipChildren()
            }
        }

        return KhoPhimPagedMoviesResponse(
            status = status,
            page = page,
            pageSize = pageSize,
            total = total,
            items = items,
        )
    }

    private fun parseStreamKhoPhimListItems(
        p: JsonParser,
        tok: JsonToken,
        includeOriginName: Boolean,
    ): List<KhoPhimMovieListItemDto>? {
        if (tok == JsonToken.VALUE_NULL) return null
        if (tok != JsonToken.START_ARRAY) {
            if (tok == JsonToken.START_OBJECT) p.skipChildren()
            return null
        }
        val out = ArrayList<KhoPhimMovieListItemDto>(24)
        while (true) {
            val t = p.nextToken() ?: break
            if (t == JsonToken.END_ARRAY) break
            if (t == JsonToken.START_OBJECT) {
                out.add(parseSingleStreamKhoPhimListItem(p, includeOriginName))
            } else if (t == JsonToken.START_ARRAY) {
                p.skipChildren()
            }
        }
        return out
    }

    private fun skipIfContainer(p: JsonParser, tok: JsonToken) {
        if (tok == JsonToken.START_OBJECT || tok == JsonToken.START_ARRAY) {
            p.skipChildren()
        }
    }

    private fun parseSingleStreamKhoPhimListItem(
        p: JsonParser,
        includeOriginName: Boolean,
    ): KhoPhimMovieListItemDto {
        var itemType: String? = null
        var id: Long? = null
        var slug: String? = null
        var title: String? = null
        var originName: String? = null
        var languages: ArrayList<String>? = null
        var rawPosterUrl: String? = null
        var fallbackThumbUrl: String? = null
        var fallbackImageUrl: String? = null
        var quality: String? = null
        var voteAvg = -1.0
        var hasSeasons: Boolean? = null
        var episodeTotal: Int? = null
        var episodeCurrent: Int? = null
        var latestEpisode: String? = null

        FastHttpClient.forEachObjectField(p) { f, t ->
            when (f) {
                "item_type" -> itemType = NguonCParser.readTrimmedScalar(p, t)
                "id" -> id = FastHttpClient.readNullableLong(p, t)
                "slug" -> slug = NguonCParser.readTrimmedScalar(p, t)
                "title" -> title = NguonCParser.readTrimmedScalar(p, t)
                "origin_name" -> {
                    if (includeOriginName || title == null) {
                        originName = NguonCParser.readTrimmedScalar(p, t)
                    } else {
                        skipIfContainer(p, t)
                    }
                }
                "languages" -> {
                    if (t == JsonToken.START_ARRAY) {
                        while (true) {
                            val lt = p.nextToken() ?: break
                            if (lt == JsonToken.END_ARRAY) break
                            val langStr = NguonCParser.readTrimmedScalar(p, lt)
                            if (langStr != null) {
                                (languages ?: ArrayList<String>(2).also { languages = it }).add(langStr)
                            }
                        }
                    } else {
                        skipIfContainer(p, t)
                    }
                }
                "poster_url" -> rawPosterUrl = FastHttpClient.readNullableCleanString(p, t)
                "thumb_url" -> {
                    if (rawPosterUrl == null) {
                        fallbackThumbUrl = FastHttpClient.readNullableCleanString(p, t)
                    } else {
                        skipIfContainer(p, t)
                    }
                }
                "image_url" -> {
                    if (rawPosterUrl == null && fallbackThumbUrl == null) {
                        fallbackImageUrl = FastHttpClient.readNullableCleanString(p, t)
                    } else {
                        skipIfContainer(p, t)
                    }
                }
                "quality" -> quality = NguonCParser.readTrimmedScalar(p, t)
                "vote_average" -> voteAvg = FastHttpClient.readScoreDoubleOrNeg(p, t)
                "has_seasons" -> hasSeasons = FastHttpClient.readNullableBoolean(p, t)
                "episode_total" -> episodeTotal = FastHttpClient.readNullableInt(p, t)
                "episode_current" -> episodeCurrent = FastHttpClient.readNullableInt(p, t)
                "latest_episode" -> latestEpisode = NguonCParser.readTrimmedScalar(p, t)
                else -> skipIfContainer(p, t)
            }
        }

        val resolvedTitle = title ?: originName
        val keptOriginName = if (includeOriginName) originName else null
        val singleVerticalPoster = rawPosterUrl ?: fallbackThumbUrl ?: fallbackImageUrl

        return KhoPhimMovieListItemDto(
            itemType = itemType,
            id = id,
            slug = slug,
            title = resolvedTitle,
            originName = keptOriginName,
            languages = languages,
            posterUrl = singleVerticalPoster,
            year = null,
            quality = quality,
            hasSeasons = hasSeasons,
            episodeTotal = episodeTotal,
            episodeCurrent = episodeCurrent,
            latestEpisode = latestEpisode,
            precomputedScore = NguonCParser.scoreFrom10Fast(voteAvg),
        )
    }

    fun MainAPI.mapKhoPhimSearchResponses(
        items: List<KhoPhimMovieListItemDto>?,
        fromSearch: Boolean,
        catalogPath: String? = null,
        idHintSink: KhoPhimApi? = null,
    ): List<SearchResponse> {
        if (items.isNullOrEmpty()) return emptyList()
        val mainUrlClean = this.mainUrl.trimEnd('/')
        val posterHeaders = PosterBadgeOverlay.buildRefererHeaders(mainUrlClean)
        val catalogLower = catalogPath?.lowercase(Locale.ROOT).orEmpty()
        val catalogIsMovie = catalogLower.contains("movie_type/phim-le")
        val catalogIsSeries = catalogLower.contains("movie_type/phim-bo") ||
            catalogLower.contains("chuong-trinh-truyen-h") ||
            catalogLower.contains("talk-show")

        val seenSlugs = HashSet<String>(items.size * 2)
        val out = ArrayList<SearchResponse>(items.size)
        val hintSlugs = if (idHintSink != null) ArrayList<String>(items.size) else null
        val hintIds = if (idHintSink != null) LongArray(items.size) else null
        var hintCount = 0

        for (item in items) {
            if (item.itemType != null &&
                !item.itemType.equals("movie", ignoreCase = true) &&
                item.slug.isNullOrBlank()
            ) {
                continue
            }
            val slug = item.slug?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val slugLower = slug.lowercase(Locale.ROOT)
            if (!seenSlugs.add(slugLower)) continue

            val primaryTitle = item.title?.trim()?.takeIf { it.isNotEmpty() }
                ?: item.originName?.trim()?.takeIf { it.isNotEmpty() }
                ?: continue
            val displayTitle = if (fromSearch) {
                val origTitle = item.originName?.trim()?.takeIf {
                    it.isNotBlank() && !it.equals(primaryTitle, ignoreCase = true)
                }
                if (origTitle != null && !primaryTitle.contains(origTitle, ignoreCase = true)) {
                    "$primaryTitle ($origTitle)"
                } else {
                    primaryTitle
                }
            } else {
                primaryTitle
            }

            val itemUrl = "$mainUrlClean/phim/$slug"
            val singleRawPoster = item.resolvedPosterString()
                ?: item.resolvedThumbString()
                ?: item.resolvedImageString()
            val verticalPoster = normalizeImageUrlString(singleRawPoster, TmdbImageSize.CARD_POSTER, mainUrlClean)

            val languageJoined = joinNonBlankLanguagesFast(item.languages)
            val currentEpMarker = deriveListCurrentEpisodeMarker(item)
            val hasExplicitBadgeData = languageJoined != null || currentEpMarker != null
            val isCam = NguonCParser.hasCamQualityFast(item.quality, item.latestEpisode)

            val finalPosterUrl = when {
                verticalPoster == null -> null
                hasExplicitBadgeData -> {
                    val badgeMask = NguonCParser.computePosterBadgeMask(languageJoined, currentEpMarker, isCam = isCam)
                    PosterBadgeOverlay.buildPosterUrl(rawPosterUrl = verticalPoster, badgeMask = badgeMask)
                }
                isCam -> PosterBadgeOverlay.buildPosterUrl(
                    rawPosterUrl = verticalPoster,
                    badgeMask = NguonCParser.BADGE_BIT_NO_AUDIO or NguonCParser.BADGE_BIT_CAM,
                )
                else -> verticalPoster
            }

            val cardScore = item.precomputedScore ?: item.voteAverage?.let { NguonCParser.scoreFrom10Fast(it) }
            val isSeries = classifyListItemIsSeriesFlags(item, catalogIsMovie, catalogIsSeries)

            val rawId = item.id
            if (hintSlugs != null && hintIds != null && rawId != null && rawId > 0L) {
                val clearlySingleFromList = !isSeries && (
                    catalogIsMovie ||
                        (item.hasSeasons != true && (item.episodeTotal ?: 1) <= 1 &&
                            (item.episodeCurrent == 1 || item.latestEpisode.equals("Full", ignoreCase = true)))
                    )
                hintSlugs.add(slugLower)
                hintIds[hintCount++] = if (clearlySingleFromList) -rawId else rawId
            }

            val card = if (isSeries) {
                newAnimeSearchResponse(
                    name = displayTitle,
                    url = itemUrl,
                    type = TvType.TvSeries,
                    fix = false,
                ) {
                    this.posterUrl = finalPosterUrl
                    this.posterHeaders = posterHeaders
                    this.score = cardScore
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
                    this.score = cardScore
                }
            }
            out.add(card)
        }

        if (idHintSink != null && hintSlugs != null && hintIds != null && hintCount > 0) {
            idHintSink.recordBatchMovieIdHints(hintSlugs, hintIds, hintCount)
        }
        return out
    }

    private fun joinNonBlankLanguagesFast(langs: List<String>?): String? {
        if (langs.isNullOrEmpty()) return null
        if (langs.size == 1) {
            return langs[0].trim().takeIf { it.isNotEmpty() }
        }
        var sb: StringBuilder? = null
        var single: String? = null
        for (raw in langs) {
            val clean = raw.trim()
            if (clean.isEmpty()) continue
            if (single == null && sb == null) {
                single = clean
            } else {
                if (sb == null) {
                    sb = StringBuilder(single!!.length + clean.length + 8).append(single)
                    single = null
                }
                sb.append(", ").append(clean)
            }
        }
        return single ?: sb?.toString()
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

    internal fun isClearlySingleMovie(detail: KhoPhimMovieDetailDto): Boolean {
        if (detail.hasSeasons == true) return false
        if ((detail.episodeTotal ?: 1) > 1) return false
        val movieTypeNames = detail.movieTypes.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }
        var hasPhimLe = false
        for (name in movieTypeNames) {
            val folded = NguonCParser.foldVietnameseAscii(name)
            if (folded.contains("phim bo")) return false
            if (folded.contains("phim le")) hasPhimLe = true
        }
        return hasPhimLe
    }

    internal fun isComingSoonStatus(status: String?): Boolean {
        return when (status?.trim()?.lowercase(Locale.ROOT)) {
            "trailer", "upcoming" -> true
            else -> false
        }
    }

    internal fun hasSpecificScheduleEpisodeTitles(detail: KhoPhimMovieDetailDto): Boolean {
        val scheduleEps = detail.schedule?.episodes ?: return false
        for (sch in scheduleEps) {
            val epNum = sch.episode?.takeIf { it > 0 } ?: continue
            if (NguonCParser.normalizeExternalEpisodeTitle(sch.name, epNum) != null) {
                return true
            }
        }
        return false
    }

    internal fun hasAnyNamedPerson(detail: KhoPhimMovieDetailDto): Boolean {
        return detail.actors?.any { !it.name?.trim().isNullOrEmpty() } == true ||
            detail.directors?.any { !it.name?.trim().isNullOrEmpty() } == true
    }

    internal fun hasCompleteMovieMetadata(
        detail: KhoPhimMovieDetailDto,
        precleanedDescription: String? = null,
        hasPrecleanedDescription: Boolean = false,
    ): Boolean {
        val hasVoteAverage = (detail.voteAverage ?: 0.0) in 0.1..10.0
        if (!hasVoteAverage) return false
        val hasActors = detail.actors?.any { !it.name?.trim().isNullOrEmpty() } == true
        if (!hasActors) return false
        if (detail.backdropUrl == null) return false
        val cleanedDesc = if (hasPrecleanedDescription) precleanedDescription else cleanKhoPhimDescription(detail.description)
        if (cleanedDesc == null) return false
        if (NguonCParser.parseDurationMinutes(detail.duration) == null) return false
        return true
    }

    internal fun classifyDetailIsSeriesPrepared(
        detail: KhoPhimMovieDetailDto,
        preparedEpisodes: List<PreparedKhoPhimEpisode>,
    ): Boolean {
        if (preparedEpisodes.size > 1) return true
        val movieTypeNames = detail.movieTypes.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }
        val typeSaysPhimLe = movieTypeNames.any { NguonCParser.foldVietnameseAscii(it).contains("phim le") }
        val typeSaysPhimBo = movieTypeNames.any { NguonCParser.foldVietnameseAscii(it).contains("phim bo") }
        if (typeSaysPhimLe && !typeSaysPhimBo && detail.hasSeasons != true && (detail.episodeTotal ?: 1) <= 1) {
            return false
        }
        if (typeSaysPhimBo || detail.hasSeasons == true || (detail.episodeTotal ?: 0) > 1) {
            return true
        }
        if (preparedEpisodes.size == 1) {
            val onlyEp = preparedEpisodes[0].dto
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
        val prepared = prepareSortedEpisodes(episodes)
        val isSeries = classifyDetailIsSeriesPrepared(detail, prepared)
        return buildKhoPhimLoadResponsePrepared(detail, prepared, isSeries, enrichedMeta)
    }

    internal suspend fun MainAPI.buildKhoPhimLoadResponsePrepared(
        detail: KhoPhimMovieDetailDto,
        preparedEpisodes: List<PreparedKhoPhimEpisode>,
        isSeries: Boolean,
        enrichedMeta: KhoPhimEnricher.EnrichedMeta? = null,
        skipEpisodesForSingleMovie: Boolean = false,
        precleanedDescription: String? = null,
        hasPrecleanedDescription: Boolean = false,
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
        val cleanedDetailDesc = if (hasPrecleanedDescription) precleanedDescription else cleanKhoPhimDescription(detail.description)
        val plot = cleanedDetailDesc ?: enrichedMeta?.overview

        val scoreDouble = detail.voteAverage?.takeIf { it in 0.1..10.0 }
            ?: enrichedMeta?.scoreOutOf10?.takeIf { it in 0.1..10.0 }
        val scoreVal = scoreDouble?.let { Score.from10(it) }

        val rawGenreNames = detail.genres.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }
        val countryNames = detail.countries.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }
        val movieTypeNames = detail.movieTypes.orEmpty().mapNotNull { it.name?.trim()?.takeIf { s -> s.isNotEmpty() } }

        val effectiveGenres = if (rawGenreNames.isNotEmpty()) rawGenreNames else enrichedMeta?.genres.orEmpty()
        // Pure genre tags ONLY (zero quality, country, episode count, movie type, or SEO tags!)
        val pureGenreTags = extractPureGenreTags(
            rawGenres = effectiveGenres,
            countryNamesToExclude = countryNames,
        )

        val durationMinutes = NguonCParser.parseDurationMinutes(detail.duration)

        // Standardized Vietnamese Age Rating (P, K, T13, T16, T18)
        val contentRating = enrichedMeta?.contentRating
            ?: NguonCParser.extractNormalizedContentRating(media = null, genres = effectiveGenres + movieTypeNames)

        val actorsList = buildActorAndDirectorList(detail.directors, detail.actors, mainUrlClean)
            .ifEmpty { enrichedMeta?.actors.orEmpty() }
        val otherSeasonRecs = buildOtherSeasonRecommendations(detail.otherSeasons, mainUrlClean)
        val trailerUrl = NguonCParser.normalizeHttpUrl(detail.trailerUrl, mainUrlClean)
        val imdbId = enrichedMeta?.imdbId?.takeIf { it.startsWith("tt", ignoreCase = true) }
        val tmdbId = enrichedMeta?.tmdbId?.takeIf { it > 0 }?.toString()

        // 1. Phim lẻ (!isSeries): Strictly MovieLoadResponse (TvType.Movie) with zero fake episodes.
        //    When skipEpisodesForSingleMovie == true (clear Phim lẻ), omits GET /episodes in load() completely,
        //    deriving comingSoon directly from detail.status (trailer/upcoming) and resolving /episodes in loadLinks().
        if (!isSeries) {
            val isComingSoon: Boolean
            val payloadJson: String
            if (skipEpisodesForSingleMovie && preparedEpisodes.isEmpty()) {
                isComingSoon = isComingSoonStatus(detail.status)
                payloadJson = if (isComingSoon) {
                    ""
                } else {
                    toJson(
                        KhoPhimLinkPayload(
                            rawMovieId = rawMovieId,
                            movieSlug = slug,
                            isMovie = true,
                            qualityHint = detail.quality,
                        )
                    )
                }
            } else {
                val playableMovieEpisode = preparedEpisodes.firstOrNull { prep ->
                    prep.dto.sources.orEmpty().any { !it.embedUrl.isNullOrBlank() || !it.playUrl.isNullOrBlank() }
                }?.dto
                isComingSoon = playableMovieEpisode == null
                payloadJson = if (playableMovieEpisode == null) {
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
            }

            return newMovieLoadResponse(
                name = title,
                url = canonicalUrl,
                type = TvType.Movie,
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
                this.comingSoon = isComingSoon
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

        val fallbackEpPoster = enrichedMeta?.backdropUrl ?: horizontalBackdrop
        val episodesByNumber = enrichedMeta?.episodesByNumber

        // Precompute UI metadata ONCE per episode (instead of O(Tabs × Episodes)), and memoize
        // language display/classification per distinct `language_name` string (typically 1..3 entries).
        data class PrecomputedEpisodeUi(
            val prep: PreparedKhoPhimEpisode,
            val displayName: String?,
            val numericEp: Int?,
            val stillUrl: String?,
            val description: String?,
            val score: Score?,
            val airDateMs: Long?,
            val runTime: Int?,
        )

        data class MemoizedLangSpec(
            val displayLang: String,
            val baseFolded: String,
            val priority: Int,
        )

        data class PreparedTabEpisode(
            val ui: PrecomputedEpisodeUi,
            val src: KhoPhimEpisodeSourceDto,
        )

        data class LanguageTabGroup(
            val canonicalDisplay: String,
            val priority: Int,
            val entries: ArrayList<PreparedTabEpisode>,
        )

        val langMemo = HashMap<String, MemoizedLangSpec>(4)
        val tabMap = LinkedHashMap<String, LanguageTabGroup>()
        val seenLangInEp = HashSet<String>(4)

        for (prep in preparedEpisodes) {
            val ep = prep.dto
            val sources = ep.sources
            if (sources.isNullOrEmpty()) continue

            var episodeUi: PrecomputedEpisodeUi? = null
            seenLangInEp.clear()

            for (src in sources) {
                if (src.embedUrl.isNullOrBlank() && src.playUrl.isNullOrBlank()) continue

                if (episodeUi == null) {
                    val spec = prep.spec
                    val numericEp = spec.episodeNumber
                    val externalEpMeta = if (numericEp != null && episodesByNumber != null) episodesByNumber[numericEp] else null
                    val schMeta = if (numericEp != null && scheduleByEpNum.isNotEmpty()) scheduleByEpNum[numericEp] else null
                    val candidateTitle = externalEpMeta?.name
                        ?: prep.inlineSubtitle
                        ?: schMeta?.name?.let { NguonCParser.normalizeExternalEpisodeTitle(it, numericEp) }
                    val normalizedDisplayName = NguonCParser.resolveEpisodeDisplayName(
                        spec = spec,
                        externalEpisodeName = candidateTitle,
                        isSeries = true,
                        externalTitleAlreadyNormalized = true,
                    )
                    val epStillUrl = externalEpMeta?.posterUrl
                        ?: normalizeImageUrlString(ep.imageUrl, TmdbImageSize.EPISODE_STILL, mainUrlClean)
                        ?: fallbackEpPoster
                    val epScore = externalEpMeta?.scoreOutOf10
                        ?.takeIf { it in 0.1..10.0 }
                        ?.let { Score.from10(it) }
                    val epAirDateMs = externalEpMeta?.airDateEpochMs
                        ?: NguonCParser.parseIsoDateToEpochMs(schMeta?.airDate)
                    val epRunTime = externalEpMeta?.runTimeMinutes
                        ?: schMeta?.runtime?.takeIf { it in 1..300 }
                    episodeUi = PrecomputedEpisodeUi(
                        prep = prep,
                        displayName = normalizedDisplayName,
                        numericEp = numericEp,
                        stillUrl = epStillUrl,
                        description = externalEpMeta?.description,
                        score = epScore,
                        airDateMs = epAirDateMs,
                        runTime = epRunTime,
                    )
                }

                val rawLangKey = src.languageName.orEmpty()
                val langSpec = langMemo.getOrPut(rawLangKey) {
                    val display = KhoPhimResolver.formatLanguageDisplayName(src.languageName)
                    val folded = NguonCParser.foldVietnameseAscii(display).ifEmpty { "phu de" }
                    val prio = NguonCParser.classifyServerKind(src.languageName).priority
                    MemoizedLangSpec(display, folded, prio)
                }

                val tabKey = if (seenLangInEp.add(langSpec.baseFolded)) {
                    langSpec.baseFolded
                } else {
                    "${langSpec.baseFolded}#${seenLangInEp.size + 1}"
                }
                val group = tabMap.getOrPut(tabKey) {
                    val suffixIdx = tabKey.substringAfter('#', "").toIntOrNull()
                    val tabTitle = if (suffixIdx != null) "${langSpec.displayLang} #$suffixIdx" else langSpec.displayLang
                    LanguageTabGroup(
                        canonicalDisplay = tabTitle,
                        priority = langSpec.priority,
                        entries = ArrayList(preparedEpisodes.size),
                    )
                }
                group.entries.add(PreparedTabEpisode(ui = episodeUi, src = src))
            }
        }

        val orderedTabs = tabMap.values.sortedBy { it.priority }
        val totalTabEpisodes = orderedTabs.sumOf { it.entries.size }
        val csEpisodes = ArrayList<Episode>(totalTabEpisodes)
        val seasonNamesList = ArrayList<SeasonData>(orderedTabs.size)
        val payloadBuilder = StringBuilder(256)

        for ((tabIdx, tab) in orderedTabs.withIndex()) {
            val seasonNum = tabIdx + 1
            seasonNamesList.add(SeasonData(season = seasonNum, name = tab.canonicalDisplay))

            for (item in tab.entries) {
                val ui = item.ui
                val ep = ui.prep.dto
                val src = item.src

                payloadBuilder.setLength(0)
                appendKhoPhimLinkPayloadJson(
                    sb = payloadBuilder,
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
                val payloadJson = payloadBuilder.toString()

                csEpisodes.add(
                    newEpisode(data = payloadJson) {
                        this.name = ui.displayName
                        this.episode = ui.numericEp
                        this.season = seasonNum
                        this.posterUrl = ui.stillUrl
                        this.description = ui.description
                        this.score = ui.score
                        this.date = ui.airDateMs
                        this.runTime = ui.runTime
                    }
                )
            }
        }

        return newTvSeriesLoadResponse(
            name = title,
            url = canonicalUrl,
            type = TvType.TvSeries,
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
            this.showStatus = mapShowStatus(detail.status, preparedEpisodes.size, detail.episodeTotal)
            this.comingSoon = csEpisodes.isEmpty()
            this.actors = actorsList.takeIf { it.isNotEmpty() }
            this.recommendations = otherSeasonRecs.takeIf { it.isNotEmpty() }
            if (imdbId != null) addImdbId(imdbId)
            if (tmdbId != null) addTMDbId(tmdbId)
            if (trailerUrl != null) addTrailer(trailerUrl)
        }
    }

    internal fun toJson(payload: KhoPhimLinkPayload): String {
        val sb = StringBuilder(220)
        appendKhoPhimLinkPayloadJson(
            sb = sb,
            rawMovieId = payload.rawMovieId,
            movieSlug = payload.movieSlug,
            isMovie = payload.isMovie,
            episodeId = payload.episodeId,
            episodeSlug = payload.episodeSlug,
            episodeOrderIndex = payload.episodeOrderIndex,
            episodeLabel = payload.episodeLabel,
            preferredLanguage = payload.preferredLanguage,
            preferredVideoSourceId = payload.preferredVideoSourceId,
            qualityHint = payload.qualityHint,
        )
        return sb.toString()
    }

    private fun appendKhoPhimLinkPayloadJson(
        sb: StringBuilder,
        rawMovieId: Long,
        movieSlug: String,
        isMovie: Boolean,
        episodeId: Long? = null,
        episodeSlug: String? = null,
        episodeOrderIndex: Int? = null,
        episodeLabel: String? = null,
        preferredLanguage: String? = null,
        preferredVideoSourceId: Long? = null,
        qualityHint: String? = null,
    ) {
        sb.append("{\"rawMovieId\":").append(rawMovieId)
        sb.append(",\"movieSlug\":")
        NguonCParser.appendJsonQuoted(sb, movieSlug)
        sb.append(",\"isMovie\":").append(isMovie)
        sb.append(",\"episodeId\":").append(episodeId?.toString() ?: "null")
        sb.append(",\"episodeSlug\":")
        NguonCParser.appendJsonNullableString(sb, episodeSlug)
        sb.append(",\"episodeOrderIndex\":").append(episodeOrderIndex?.toString() ?: "null")
        sb.append(",\"episodeLabel\":")
        NguonCParser.appendJsonNullableString(sb, episodeLabel)
        sb.append(",\"preferredLanguage\":")
        NguonCParser.appendJsonNullableString(sb, preferredLanguage)
        sb.append(",\"preferredVideoSourceId\":").append(preferredVideoSourceId?.toString() ?: "null")
        sb.append(",\"qualityHint\":")
        NguonCParser.appendJsonNullableString(sb, qualityHint)
        sb.append('}')
    }

    internal fun parseLinkPayload(data: String?): KhoPhimLinkPayload? {
        val trimmed = data?.trim()?.takeIf { it.startsWith("{") } ?: return null
        return runCatching {
            NguonCParser.mapper.readValue<KhoPhimLinkPayload>(trimmed)
                .takeIf { it.rawMovieId > 0L }
        }.getOrNull()
    }

    /**
     * Schwartzian single-pass episode normalization + monotonic O(N) pre-sorted check:
     * computes [normalizeKhoPhimEpisodeSpec] ONCE per episode (never inside an O(N log N) Comparator)
     * and skips sorting completely when KhoPhim returns `order_index` in ascending order.
     */
    internal fun prepareSortedEpisodes(episodes: List<KhoPhimEpisodeDto>): List<PreparedKhoPhimEpisode> {
        val size = episodes.size
        if (size == 0) return emptyList()
        if (size == 1) {
            val only = episodes[0]
            val (spec, inline) = normalizeKhoPhimEpisodeSpec(only.episodeLabel, only.slug, only.orderIndex ?: 1)
            return listOf(PreparedKhoPhimEpisode(only, spec, inline))
        }

        data class IndexedPrep(
            val originalIndex: Int,
            val orderKey: Int,
            val prep: PreparedKhoPhimEpisode,
        )

        val preps = ArrayList<PreparedKhoPhimEpisode>(size)
        var alreadySorted = true
        var prevOrderKey = Int.MIN_VALUE
        var prevWeight = Double.NEGATIVE_INFINITY

        for (i in 0 until size) {
            val ep = episodes[i]
            val orderKey = ep.orderIndex ?: Int.MAX_VALUE
            val (spec, inline) = normalizeKhoPhimEpisodeSpec(ep.episodeLabel, ep.slug, ep.orderIndex ?: (i + 1))
            if (alreadySorted) {
                if (orderKey < prevOrderKey || (orderKey == prevOrderKey && spec.sortWeight < prevWeight)) {
                    alreadySorted = false
                } else {
                    prevOrderKey = orderKey
                    prevWeight = spec.sortWeight
                }
            }
            preps.add(PreparedKhoPhimEpisode(ep, spec, inline))
        }

        if (alreadySorted) return preps

        val indexed = ArrayList<IndexedPrep>(size)
        for (i in 0 until size) {
            val p = preps[i]
            indexed.add(IndexedPrep(i, p.dto.orderIndex ?: Int.MAX_VALUE, p))
        }
        indexed.sortWith(
            compareBy<IndexedPrep> { it.orderKey }
                .thenBy { it.prep.spec.sortWeight }
                .thenBy { it.originalIndex }
        )
        val sortedOut = ArrayList<PreparedKhoPhimEpisode>(size)
        for (item in indexed) {
            sortedOut.add(item.prep)
        }
        return sortedOut
    }

    internal fun sortEpisodesDeterministically(episodes: List<KhoPhimEpisodeDto>): List<KhoPhimEpisodeDto> {
        if (episodes.size <= 1) return episodes
        return prepareSortedEpisodes(episodes).map { it.dto }
    }

    internal fun isListItemLikelySeries(
        item: KhoPhimMovieListItemDto,
        catalogPath: String? = null,
    ): Boolean {
        val catalogLower = catalogPath?.lowercase(Locale.ROOT).orEmpty()
        val catalogIsMovie = catalogLower.contains("movie_type/phim-le")
        val catalogIsSeries = catalogLower.contains("movie_type/phim-bo") ||
            catalogLower.contains("chuong-trinh-truyen-h") ||
            catalogLower.contains("talk-show")
        return classifyListItemIsSeriesFlags(item, catalogIsMovie, catalogIsSeries)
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

    internal fun classifyListItemIsSeriesFlags(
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

        data class PreparsedSeason(
            val dto: KhoPhimOtherSeasonDto,
            val slug: String,
            val parsedYear: Int?,
        )

        val seen = HashSet<String>(otherSeasons.size * 2)
        val candidates = ArrayList<PreparsedSeason>(otherSeasons.size)
        for (s in otherSeasons) {
            val slug = s.slug?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (!seen.add(slug.lowercase(Locale.ROOT))) continue
            candidates.add(PreparsedSeason(s, slug, NguonCParser.parseYear(s.year)))
        }
        if (candidates.size > 1) {
            candidates.sortWith(
                compareBy<PreparsedSeason> { it.dto.seasonNumber ?: Int.MAX_VALUE }
                    .thenBy { it.parsedYear ?: Int.MAX_VALUE }
            )
        }
        val out = ArrayList<SearchResponse>(candidates.size)
        for (c in candidates) {
            val s = c.dto
            val title = s.name?.trim()?.takeIf { it.isNotEmpty() }
                ?: s.seasonNumber?.let { "Phần $it" }
                ?: continue
            val poster = normalizeImageUrlString(s.posterUrl, TmdbImageSize.CARD_POSTER, mainUrlClean)
            out.add(
                newAnimeSearchResponse(
                    name = title,
                    url = "$mainUrlClean/phim/${c.slug}",
                    type = TvType.TvSeries,
                    fix = false,
                ) {
                    this.posterUrl = poster
                    this.year = c.parsedYear
                }
            )
        }
        return out
    }
}
