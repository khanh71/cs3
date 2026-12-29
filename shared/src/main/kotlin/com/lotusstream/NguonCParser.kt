package com.lotusstream

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import java.io.InputStream
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SeasonData
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mapper as cloudstreamMapper
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.cloudstream3.utils.AppUtils.toJson as appToJson
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.httpsify
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLDecoder
import java.text.Normalizer
import java.util.Locale
import java.util.TimeZone

/**
 * Stateless, deterministic parser & mapper between Nguồn C JSON schemas and Cloudstream models.
 */
object NguonCParser {

    /**
     * Clones Cloudstream's pre-initialized Jackson [ObjectMapper] (reusing its registered KotlinModule)
     * and adds PHP-backend array/object coercion tolerances required by Nguồn C responses.
     */
    val mapper: ObjectMapper = cloudstreamMapper.copy().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        configure(DeserializationFeature.ACCEPT_SINGLE_VALUE_AS_ARRAY, true)
        configure(DeserializationFeature.ACCEPT_EMPTY_ARRAY_AS_NULL_OBJECT, true)
    }

    private val UTC_TIME_ZONE: TimeZone = TimeZone.getTimeZone("UTC")
    private val DIGITS_REGEX = Regex("""\d+""")
    private val SLUG_PART_SUFFIX_REGEX = Regex("""\d+[a-z]+$""")
    private val NON_ALPHANUM_SLUG_REGEX = Regex("""[^a-z0-9]+""")

    private val YEAR_REGEX = Regex("""\b(19\d{2}|20\d{2})\b""")
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val SERIES_EPISODE_TOKEN_REGEX = Regex("""\b(?:tap|ep|episode)\s*\d+""")
    private val ANY_LETTER_REGEX = Regex("""\p{L}""")
    private val LATIN_LETTER_REGEX = Regex("""\p{IsLatin}""")
    private val CJK_KANA_HANGUL_REGEX = Regex("""[\p{IsHan}\p{IsHangul}\p{IsHiragana}\p{IsKatakana}]""")
    private val VOICE_ROLE_SUFFIX_REGEX =
        Regex("""\s*\((?:voice|lồng\s*tiếng|long\s*tieng|uncredited)\)\s*$""", RegexOption.IGNORE_CASE)
    private val SERVER_HASH_TOKEN_REGEX = Regex("""(?:\(\s*#\s*\d+\s*\)|\[\s*#\s*\d+\s*\]|#\s*\d+)""")
    private val SERVER_EMPTY_PARENS_REGEX = Regex("""\(\s*\)|\[\s*\]""")
    private val SERVER_LEADING_GENERIC_REGEX =
        Regex("""^(?:server|sv|máy\s*chủ|may\s*chu)\s*#?\s*\d*\s*[:\-–|/]+\s*""", RegexOption.IGNORE_CASE)
    private val SERVER_ONLY_GENERIC_REGEX =
        Regex("""^(?:server|sv|máy\s*chủ|may\s*chu)(?:\s*#?\s*\d+)?$""", RegexOption.IGNORE_CASE)
    private val SERVER_BASE_PREFIX_REGEX =
        Regex("""^(lồng\s*tiếng|long\s*tieng|thuyết\s*minh|thuyet\s*minh|viet\s*sub|vietsub|phụ\s*đề|phu\s*de|sub)(?=$|\s|\(|\[|[-–:|/])(.*)$""", RegexOption.IGNORE_CASE)
    private val PURE_DIGITS_REGEX = Regex("""^0*\d+$""")
    private val FULL_EPISODE_REGEX =
        Regex("""^(?:(?:tap|ban|phim)[\s_-]*)?full(?:[\s_-]*hd)?$""", RegexOption.IGNORE_CASE)
    private val TRAILER_EPISODE_REGEX =
        Regex("""^(?:tap[\s_-]*)?(?:trailer|teaser|preview)(?:[\s_#:-]*0*(\d+))?$""", RegexOption.IGNORE_CASE)
    private val SPECIAL_EPISODE_REGEX =
        Regex("""^(?:tap[\s_-]*)?(ova|oad|ona|special|sp|dac\s*biet)(?:[\s_#:-]*0*(\d+))?(?:\s*[-–:]?\s*(.+))?$""", RegexOption.IGNORE_CASE)
    private val STANDARD_INT_EPISODE_REGEX =
        Regex("""^(?:(?:tập|tap|ep|episode)\.?\s*#?\s*)?0*(\d+)(?:\s*(?:[-–:(/\[]*\s*(?:end|cuối|cuoi|tập\s*cuối|tap\s*cuoi|final)\s*[\])]*))?$""", RegexOption.IGNORE_CASE)
    private val FRACTIONAL_EPISODE_REGEX =
        Regex("""^(?:(?:tập|tap|ep|episode)\.?\s*#?\s*)?0*(\d+)\.(\d+)$""", RegexOption.IGNORE_CASE)
    private val PART_LETTER_EPISODE_REGEX =
        Regex("""^(?:(?:tập|tap|ep|episode)\.?\s*#?\s*)?0*(\d+)\s*([a-dA-D])$""", RegexOption.IGNORE_CASE)
    private val SLUG_PART_LETTER_REGEX =
        Regex("""^(?:tap|ep|episode)-0*(\d+)([a-d])$""", RegexOption.IGNORE_CASE)
    private val PART_NUMBER_EPISODE_REGEX =
        Regex("""^(?:(?:tập|tap|ep|episode)\.?\s*#?\s*)?0*(\d+)\s*[-–:]?\s*(?:phần|phan|part)\s*0*(\d+)$""", RegexOption.IGNORE_CASE)
    private val TITLED_EPISODE_REGEX =
        Regex("""^(?:tập|tap|ep|episode)\.?\s*#?\s*0*(\d+)\s*[:\-–]\s*(.+)$""", RegexOption.IGNORE_CASE)
    private val SPLIT_PART_DISPLAY_REGEX =
        Regex("""^Phần\s+(?:\d+|[A-D])$""", RegexOption.IGNORE_CASE)
    private val EXTERNAL_EP_LEADING_LABEL_REGEX =
        Regex("""^(?:tập|tap|ep|eps|episode|épisode|chương|chuong|chapter|capítulo|capitulo|folge|episodio|bölüm|bolum|серия|эпизод)\.?\s*#?\s*0*(\d+)\s*[:\-–—.]+\s*(.+)$""", RegexOption.IGNORE_CASE)
    private val EXTERNAL_EP_LEADING_NUM_DOT_REGEX =
        Regex("""^#?\s*0*(\d+)\s*[:.]\s*(.+)$""")
    private val EXTERNAL_GENERIC_BARE_NUM_REGEX =
        Regex("""^(?:#|no\.?\s*)?0*\d+(?:\.\d+)?$""", RegexOption.IGNORE_CASE)
    private val EXTERNAL_GENERIC_SXXEXX_REGEX =
        Regex("""^(?:s0*\d+\s*e0*\d+|0*\d+x0*\d+)$""", RegexOption.IGNORE_CASE)
    private val EXTERNAL_GENERIC_LATIN_EP_REGEX =
        Regex("""^(?:(?:season|s|phần|phan|mùa|mua)\s*0*\d+\s*[:,\-–—/]?\s*)?(?:tập|tap|ep|eps|episode|épisode|chương|chuong|chapter|capítulo|capitulo|folge|episodio|bölüm|bolum|серия|эпизод|e)\.?\s*(?:thứ\s*|thu\s*)?#?\s*0*\d+(?:\.\d+)?(?:\s*(?:[-–:(/\[]*\s*(?:end|cuối|cuoi|tập\s*cuối|tap\s*cuoi|final)\s*[\])]*))?$""", RegexOption.IGNORE_CASE)
    private val EXTERNAL_GENERIC_CJK_EP_REGEX =
        Regex("""^第\s*[0-9０-９一二三四五六七八九十百千万零〇两]+\s*[集話话回幕章]$""")
    private val EXTERNAL_GENERIC_KATAKANA_EP_REGEX =
        Regex("""^エピソード\s*#?\s*[0-9０-９]+$""")
    private val EXTERNAL_GENERIC_KOREAN_EP_REGEX =
        Regex("""^(?:제\s*)?[0-9０-９]+\s*[화회부]$""")
    private val EXTERNAL_GENERIC_THAI_EP_REGEX =
        Regex("""^ตอน(?:ที่)?\s*[0-9]+$""")
    private val EXTERNAL_PLACEHOLDER_TITLES = setOf(
        "tba",
        "tbd",
        "n/a",
        "na",
        "null",
        "none",
        "undefined",
        "unknown",
        "untitled",
        "dang cap nhat",
        "chua cap nhat",
        "?",
        "-",
    )
    private val NON_GENRE_TAGS = setOf(
        "phim le",
        "phim bo",
        "tv show",
        "tv shows",
        "vietsub",
        "viet sub",
        "thuyet minh",
        "long tieng",
        "phu de",
        "raw",
        "nosub",
        "hd",
        "fhd",
        "fullhd",
        "full hd",
        "uhd",
        "4k",
        "2k",
        "1080p",
        "720p",
        "480p",
        "360p",
        "sd",
        "cam",
        "hdcam",
        "hd-cam",
        "hdtc",
        "hdts",
        "camrip",
        "bluray",
        "blu-ray",
        "webdl",
        "web-dl",
        "trailer",
    )
    private val COLON_HMS_REGEX = Regex("""^0*(\d{1,2}):([0-5]\d):([0-5]\d)$""")
    private val HOUR_MIN_EXPLICIT_REGEX =
        Regex("""(\d+)\s*(?:h|g|giờ|gio|tiếng|tieng|hr|hrs|hour|hours)\s*(\d{1,2})(?:\s*(?:phút|phut|min|mins|minute|minutes|m|p|'))?(?!\d)""", RegexOption.IGNORE_CASE)
    private val DECIMAL_HOUR_REGEX =
        Regex("""(\d+)[.,](\d+)\s*(?:h|g|giờ|gio|tiếng|tieng|hr|hrs|hour|hours)(?=$|\s|/|[^\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
    private val MIN_RANGE_REGEX =
        Regex("""(\d+)\s*[-–~]\s*(\d+)\s*(?:phút|phut|min|mins|minute|minutes|m|p|')(?:\s*/\s*(?:tập|tap|ep))?(?=$|\s|/|[^\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
    private val HOUR_MIN_REGEX =
        Regex("""(?:(\d+)\s*(?:h|g|giờ|gio|tiếng|tieng|hr|hrs|hour|hours))?\s*(\d+)\s*(?:phút|phut|min|mins|minute|minutes|m|p|')(?:\s*/\s*(?:tập|tap|ep))?(?=$|\s|/|[^\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
    private val HOUR_ONLY_REGEX =
        Regex("""(\d+)\s*(?:h|g|giờ|gio|tiếng|tieng|hr|hrs|hour|hours)(?=$|\s|/|[^\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
    private val SECONDS_DURATION_REGEX =
        Regex("""(\d+)\s*(?:s|sec|secs|second|seconds|giây|giay)(?=$|\s|/|[^\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
    private val ISO_DATE_REGEX = Regex("""^(\d{4})-(\d{2})-(\d{2})""")
    private val TITLE_SEASON_REGEX =
        Regex("""(?:phần|phan|mùa|mua|season|ss)\s*0*(\d+)""", RegexOption.IGNORE_CASE)
    private val SLUG_SEASON_REGEX =
        Regex("""(?:^|-)(?:phan|mua|season|ss)-0*(\d+)(?:$|\b)""", RegexOption.IGNORE_CASE)
    private val CONTENT_RATING_COUNTRY_PRIORITY = listOf(
        "VN", "US", "KR", "JP", "SG", "GB", "AU", "CA", "TW", "HK", "DE", "FR", "ES", "BR", "PL", "TH", "PH", "ID", "MY"
    )
    private val COMPLETED_RATIO_REGEX = Regex("""\((\d+)\s*/\s*(\d+)\)""")
    private val EPISODE_NUMBER_REGEX = Regex("""(?:tập|tap|ep|episode)?\s*0*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    private val PURE_NUMBER_REGEX = Regex("""^0*(\d+(?:\.\d+)?)$""")
    private val SPECIAL_TOKEN_REGEX = Regex("""\b(ova|oad|ona|special|sp|trailer|preview|recap|movie|đặc biệt)\b""", RegexOption.IGNORE_CASE)
    private val SLUG_NUMBER_REGEX = Regex("""^(?:tap|ep|episode)-0*(\d+(?:\.\d+)?)$""", RegexOption.IGNORE_CASE)
    private val HDCAM_REGEX = Regex("""\b(?:hd\s*-?\s*cam|hdtc|hdts)\b""", RegexOption.IGNORE_CASE)
    private val CAMRIP_REGEX = Regex("""\bcam\s*-?\s*rip\b""", RegexOption.IGNORE_CASE)
    private val CAM_REGEX = Regex("""\bcam\b""", RegexOption.IGNORE_CASE)
    private val DIACRITICS_REGEX = Regex("""\p{InCombiningDiacriticalMarks}+""")
    private val DUB_TOKEN_REGEX = Regex("""\bdub(?:bed)?\b""", RegexOption.IGNORE_CASE)
    private val SUB_TOKEN_REGEX = Regex("""\bsub(?:bed)?\b""", RegexOption.IGNORE_CASE)
    private val PURE_TRAILER_REGEX = Regex("""^(?:tap-)?(?:trailer|preview|teaser)(?:[\s_-]*\d+)?$""", RegexOption.IGNORE_CASE)
    private val ZERO_EPISODE_CURRENT_REGEX = Regex("""^tap\s*0+(?:$|[^\p{L}\p{N}.])""")

    private const val HEX_CHARS = "0123456789abcdef"

    /**
     * Precomputed single-char ASCII fold tables for precomposed Latin (`0x0080..0x024F`, including `Đ/đ`, `Ơ/ơ`, `Ư/ư`)
     * and Vietnamese Latin Extended Additional (`0x1EA0..0x1EFF`). Computed directly from the canonical NFD formula
     * so single-pass `CharArray` folding is 100% bit-identical to `Normalizer.normalize(NFD) + DIACRITICS_REGEX`.
     */
    private val LATIN_EXT_FOLD: CharArray = CharArray(0x0250 - 0x0080) { offset ->
        computeSingleAsciiFold((0x0080 + offset).toChar())
    }
    private val VIET_EXT_FOLD: CharArray = CharArray(0x1F00 - 0x1EA0) { offset ->
        computeSingleAsciiFold((0x1EA0 + offset).toChar())
    }

    private fun computeSingleAsciiFold(ch: Char): Char {
        if (Character.getType(ch) == Character.NON_SPACING_MARK.toInt()) return '\u0000'
        val folded = DIACRITICS_REGEX.replace(Normalizer.normalize(ch.toString(), Normalizer.Form.NFD), "")
            .replace('đ', 'd')
            .replace('Đ', 'D')
            .lowercase(Locale.ROOT)
        return if (folded.length == 1 && folded[0].code in 1..0x7F) folded[0] else '\u0000'
    }

    /** Flyweight pool for standard integer episode specs `1..512` (zero allocations across multi-server TV series). */
    private val STANDARD_EPISODE_SPECS: Array<NormalizedEpisodeSpec?> = Array(513) { i ->
        if (i == 0) {
            null
        } else {
            NormalizedEpisodeSpec(
                episodeNumber = i,
                cloudstreamName = null,
                canonicalLabel = "Tập $i",
                sortWeight = i.toDouble(),
            )
        }
    }

    private fun standardEpisodeSpec(epNum: Int): NormalizedEpisodeSpec {
        return if (epNum in 1..512) {
            STANDARD_EPISODE_SPECS[epNum]!!
        } else {
            NormalizedEpisodeSpec(
                episodeNumber = epNum,
                cloudstreamName = null,
                canonicalLabel = "Tập $epNum",
                sortWeight = epNum.toDouble(),
            )
        }
    }

    enum class AudioServerKind(val priority: Int, val defaultLabel: String) {
        LONG_TIENG(0, "Lồng tiếng"),
        THUYET_MINH(1, "Thuyết minh"),
        PHU_DE(2, "Phụ đề"),
        TRAILER(3, "Trailer"),
        OTHER(4, "Phụ đề"),
    }

    data class PosterBadge(
        val kind: AudioServerKind,
        val label: String,
    ) {
        val displayText: String
            get() = label
    }

    data class EpisodeMeta(
        val name: String? = null,
        val posterUrl: String? = null,
        val description: String? = null,
        val scoreOutOf10: Double? = null,
        val airDateEpochMs: Long? = null,
        val runTimeMinutes: Int? = null,
    )

    data class SourceExternalRefs(
        val tmdbId: Int? = null,
        val tmdbType: String? = null,
        val tmdbSeason: Int? = null,
        val imdbId: String? = null,
        val knownScoreOutOf10: Double? = null,
    )

    data class NguonCParsedDetailBundle(
        val detailResponse: FilmDetailResponse,
        val externalRefs: SourceExternalRefs,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class RawNguonCTmdbDto(
        @JsonProperty("id") val id: Int? = null,
        @JsonProperty("type") val type: String? = null,
        @JsonProperty("season") val season: Int? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class RawNguonCImdbDto(
        @JsonProperty("id") val id: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class RawNguonCMovieDto(
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("original_name") val originalName: String? = null,
        @JsonProperty("thumb_url") val thumbUrl: String? = null,
        @JsonProperty("thumb_url_webp") val thumbUrlWebp: String? = null,
        @JsonProperty("poster_url") val posterUrl: String? = null,
        @JsonProperty("poster_url_webp") val posterUrlWebp: String? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("total_episodes") val totalEpisodes: Any? = null,
        @JsonProperty("current_episode") val currentEpisode: String? = null,
        @JsonProperty("time") val time: String? = null,
        @JsonProperty("quality") val quality: String? = null,
        @JsonProperty("director") val director: String? = null,
        @JsonProperty("casts") val casts: String? = null,
        @JsonProperty("year") val year: Any? = null,
        @JsonProperty("category") val category: JsonNode? = null,
        @JsonProperty("tmdb") val tmdb: RawNguonCTmdbDto? = null,
        @JsonProperty("imdb") val imdb: RawNguonCImdbDto? = null,
        @JsonProperty("episodes") val episodes: List<FilmEpisodeServer>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class RawNguonCDetailEnvelope(
        @JsonProperty("status") val status: String? = null,
        @JsonProperty("message") val message: String? = null,
        @JsonProperty("movie") val movie: RawNguonCMovieDto? = null,
    )

    data class ExternalMeta(
        val actors: List<ActorData> = emptyList(),
        val scoreOutOf10: Double? = null,
        val contentRating: String? = null,
        val backdropUrl: String? = null,
        val episodesByNumber: Map<Int, EpisodeMeta> = emptyMap(),
    )

    data class NormalizedEpisodeSpec(
        val episodeNumber: Int?,
        val cloudstreamName: String?,
        val canonicalLabel: String,
        val sortWeight: Double,
    )

    data class ServerEpisodeEntry(
        val rawName: String,
        val rawSlug: String,
        val spec: NormalizedEpisodeSpec,
        val firstSeenIndex: Int,
        val source: FilmServerSource,
    )

    data class ServerSeasonSection(
        val seasonNumber: Int,
        val displayName: String,
        val rawServerName: String,
        val kind: AudioServerKind,
        val episodes: List<ServerEpisodeEntry>,
    )

    /**
     * Single-pass pre-parsed detail state shared across [NguonCProvider.load],
     * [NguonCApi.fetchExternalMeta], and [toLoadResponse] so episode counts,
     * series classification, and normalized server episode specs are never recomputed.
     */
    data class PreparsedDetail(
        val formats: List<String>,
        val genres: List<String>,
        val countries: List<String>,
        val totalEpisodes: Int?,
        val distinctEpisodeCount: Int,
        val distinctNonTrailerEpisodeCount: Int,
        val isSeries: Boolean,
        val serverSeasons: List<ServerSeasonSection>,
        val minEpisodeNumber: Int,
        val maxEpisodeNumber: Int,
        val hasSourceEpisodeTitles: Boolean = false,
    )

    fun parseListResponse(json: String?): FilmListResponse? =
        parseListResponse(json, catalogPath = null, hintSink = null, includeOriginName = true)

    internal fun parseListResponse(
        json: String?,
        catalogPath: String? = null,
        hintSink: NguonCApi? = null,
        includeOriginName: Boolean = true,
    ): FilmListResponse? {
        if (json.isNullOrBlank()) return null
        return try {
            mapper.factory.createParser(json).use { p ->
                parseListStream(p, catalogPath, hintSink, includeOriginName)
            }
        } catch (e: Exception) {
            logError(e)
            null
        }
    }

    fun parseListStream(inputStream: InputStream): FilmListResponse? =
        parseListStream(inputStream, catalogPath = null, hintSink = null, includeOriginName = true)

    internal fun parseListStream(
        inputStream: InputStream,
        catalogPath: String? = null,
        hintSink: NguonCApi? = null,
        includeOriginName: Boolean = true,
    ): FilmListResponse? {
        return try {
            mapper.factory.createParser(inputStream).use { p ->
                parseListStream(p, catalogPath, hintSink, includeOriginName)
            }
        } catch (e: Exception) {
            logError(e)
            null
        }
    }

    /**
     * Single-pass UTF-8 streaming parser for Nguồn C catalog & search responses.
     * Reads strictly the minimal card fields (`slug`, `name`, 1 WebP-first vertical poster URL,
     * `quality`, `total_episodes`, `current_episode`, `language`, and compact integer TMDB/IMDb hint),
     * skipping `cat`, `year`, horizontal `poster_url`s (when vertical `thumb_url` is present), and
     * `original_name` (on non-search catalog pages when `name` is non-empty).
     */
    fun parseListStream(p: JsonParser): FilmListResponse? =
        parseListStream(p, catalogPath = null, hintSink = null, includeOriginName = true)

    internal fun parseListStream(
        p: JsonParser,
        catalogPath: String? = null,
        hintSink: NguonCApi? = null,
        includeOriginName: Boolean = true,
    ): FilmListResponse? {
        if (p.nextToken() != JsonToken.START_OBJECT) return null

        val catalogIsMovie = catalogPath?.contains("phim-le", ignoreCase = true) == true
        val catalogIsSeries = catalogPath?.contains("phim-bo", ignoreCase = true) == true ||
            catalogPath?.contains("tv-shows", ignoreCase = true) == true

        var status: String? = null
        var message: String? = null
        var paginate: FilmPaginate? = null
        var items: List<FilmItem>? = null

        val hintBuffer = if (hintSink != null) CompactHintCollector() else null

        while (p.nextToken() != JsonToken.END_OBJECT) {
            val field = p.currentName ?: continue
            val tok = p.nextToken() ?: break
            when (field) {
                "status" -> {
                    status = readTrimmedScalar(p, tok)
                    if (status.equals("error", ignoreCase = true)) return null
                }
                "message" -> message = readTrimmedScalar(p, tok)
                "paginate" -> paginate = parseStreamPaginate(p, tok)
                "items" -> items = parseStreamFilmItems(p, tok, catalogIsMovie, catalogIsSeries, includeOriginName, hintBuffer)
                else -> if (tok == JsonToken.START_OBJECT || tok == JsonToken.START_ARRAY) p.skipChildren()
            }
        }

        if (status.equals("error", ignoreCase = true)) return null
        if (hintSink != null && hintBuffer != null && hintBuffer.size > 0) {
            hintSink.recordBatchHints(hintBuffer.slugs, hintBuffer.packedHints, hintBuffer.rawImdbIds, hintBuffer.size)
        }
        return FilmListResponse(
            status = status,
            message = message,
            paginate = paginate,
            cat = null,
            items = items,
        )
    }

    internal class CompactHintCollector(initialCapacity: Int = 24) {
        val slugs = ArrayList<String>(initialCapacity)
        var packedHints = LongArray(initialCapacity)
        var rawImdbIds: Array<String?>? = null
        var size = 0

        fun add(slugLower: String, packedHint: Long, rawImdbId: String? = null) {
            val idx = size
            if (idx >= packedHints.size) {
                val newCap = packedHints.size * 2
                packedHints = packedHints.copyOf(newCap)
                rawImdbIds = rawImdbIds?.copyOf(newCap)
            }
            slugs.add(slugLower)
            packedHints[idx] = packedHint
            if (!rawImdbId.isNullOrEmpty()) {
                val arr = rawImdbIds ?: arrayOfNulls<String>(packedHints.size).also { rawImdbIds = it }
                arr[idx] = rawImdbId
            }
            size = idx + 1
        }
    }

    internal fun readTrimmedScalar(p: JsonParser, tok: JsonToken? = p.currentToken): String? {
        if (tok == null || tok == JsonToken.VALUE_NULL) return null
        if (tok == JsonToken.START_OBJECT || tok == JsonToken.START_ARRAY) {
            p.skipChildren()
            return null
        }
        val raw = p.valueAsString ?: return null
        val t = raw.trim()
        return t.ifEmpty { null }
    }

    private fun skipIfContainer(p: JsonParser, tok: JsonToken) {
        if (tok == JsonToken.START_OBJECT || tok == JsonToken.START_ARRAY) {
            p.skipChildren()
        }
    }

    private fun parseStreamPaginate(p: JsonParser, tok: JsonToken): FilmPaginate? {
        if (tok != JsonToken.START_OBJECT) {
            if (tok == JsonToken.START_ARRAY) p.skipChildren()
            return null
        }
        var currentPage: Int? = null
        var totalPage: Int? = null
        var totalItems: Int? = null
        var itemsPerPage: Int? = null
        while (p.nextToken() != JsonToken.END_OBJECT) {
            val f = p.currentName ?: continue
            val t = p.nextToken() ?: break
            when (f) {
                "current_page" -> currentPage = FastHttpClient.readNullableInt(p, t)
                "total_page" -> totalPage = FastHttpClient.readNullableInt(p, t)
                "total_items" -> totalItems = FastHttpClient.readNullableInt(p, t)
                "items_per_page" -> itemsPerPage = FastHttpClient.readNullableInt(p, t)
                else -> if (t == JsonToken.START_OBJECT || t == JsonToken.START_ARRAY) p.skipChildren()
            }
        }
        return FilmPaginate(
            currentPage = currentPage,
            totalPage = totalPage,
            totalItems = totalItems,
            itemsPerPage = itemsPerPage,
        )
    }

    private fun parseStreamFilmItems(
        p: JsonParser,
        tok: JsonToken,
        catalogIsMovie: Boolean,
        catalogIsSeries: Boolean,
        includeOriginName: Boolean,
        hintCollector: CompactHintCollector?,
    ): List<FilmItem>? {
        if (tok == JsonToken.VALUE_NULL) return null
        if (tok == JsonToken.START_OBJECT) {
            return listOf(parseSingleStreamFilmItem(p, catalogIsMovie, catalogIsSeries, includeOriginName, hintCollector))
        }
        if (tok != JsonToken.START_ARRAY) return null
        val out = ArrayList<FilmItem>(16)
        while (true) {
            val elemTok = p.nextToken() ?: break
            if (elemTok == JsonToken.END_ARRAY) break
            if (elemTok == JsonToken.START_OBJECT) {
                out.add(parseSingleStreamFilmItem(p, catalogIsMovie, catalogIsSeries, includeOriginName, hintCollector))
            } else if (elemTok == JsonToken.START_ARRAY) {
                p.skipChildren()
            }
        }
        return out
    }

    private fun parseSingleStreamFilmItem(
        p: JsonParser,
        catalogIsMovie: Boolean,
        catalogIsSeries: Boolean,
        includeOriginName: Boolean,
        hintCollector: CompactHintCollector?,
    ): FilmItem {
        var name: String? = null
        var slug: String? = null
        var originalName: String? = null
        var thumbUrlWebp: String? = null
        var thumbUrl: String? = null
        var fallbackPosterWebp: String? = null
        var fallbackPoster: String? = null
        var totalEpisodes: Any? = null
        var currentEpisode: String? = null
        var quality: String? = null
        var language: String? = null
        var tmdbId = 0
        var tmdbType: String? = null
        var tmdbSeason = 0
        var tmdbVoteAvg = -1.0
        var tmdbVoteCount = -1
        var rawImdbId: String? = null
        var imdbVoteAvg = -1.0
        var imdbVoteCount = -1
        var topVoteAvg = -1.0

        while (p.nextToken() != JsonToken.END_OBJECT) {
            val f = p.currentName ?: continue
            val t = p.nextToken() ?: break
            when (f) {
                "name" -> name = readTrimmedScalar(p, t)
                "slug" -> slug = readTrimmedScalar(p, t)
                "original_name" -> {
                    if (includeOriginName || name == null) {
                        originalName = readTrimmedScalar(p, t)
                    } else {
                        skipIfContainer(p, t)
                    }
                }
                "thumb_url_webp" -> thumbUrlWebp = readTrimmedScalar(p, t)
                "thumb_url" -> {
                    if (thumbUrlWebp == null) {
                        thumbUrl = readTrimmedScalar(p, t)
                    } else {
                        skipIfContainer(p, t)
                    }
                }
                "poster_url_webp" -> {
                    if (thumbUrlWebp == null && thumbUrl == null) {
                        fallbackPosterWebp = readTrimmedScalar(p, t)
                    } else {
                        skipIfContainer(p, t)
                    }
                }
                "poster_url" -> {
                    if (thumbUrlWebp == null && thumbUrl == null && fallbackPosterWebp == null) {
                        fallbackPoster = readTrimmedScalar(p, t)
                    } else {
                        skipIfContainer(p, t)
                    }
                }
                "total_episodes" -> totalEpisodes = FastHttpClient.readTotalEpisodesScalar(p, t)
                "current_episode" -> currentEpisode = readTrimmedScalar(p, t)
                "quality" -> quality = readTrimmedScalar(p, t)
                "language" -> language = readTrimmedScalar(p, t)
                "vote_average" -> topVoteAvg = FastHttpClient.readScoreDoubleOrNeg(p, t)
                "tmdb" -> {
                    if (t == JsonToken.START_OBJECT) {
                        while (p.nextToken() != JsonToken.END_OBJECT) {
                            val tf = p.currentName ?: continue
                            val tt = p.nextToken() ?: break
                            when (tf) {
                                "id" -> tmdbId = FastHttpClient.readNullableInt(p, tt) ?: 0
                                "type" -> tmdbType = readTrimmedScalar(p, tt)
                                "season" -> tmdbSeason = FastHttpClient.readNullableInt(p, tt) ?: 0
                                "vote_average" -> tmdbVoteAvg = FastHttpClient.readScoreDoubleOrNeg(p, tt)
                                "vote_count" -> tmdbVoteCount = FastHttpClient.readNullableInt(p, tt) ?: -1
                                else -> skipIfContainer(p, tt)
                            }
                        }
                    } else {
                        skipIfContainer(p, t)
                    }
                }
                "imdb" -> {
                    val needImdbId = hintCollector != null && tmdbId <= 0
                    val hasTmdbScore = tmdbVoteAvg in 0.1..10.0 && tmdbVoteCount != 0
                    if ((needImdbId || !hasTmdbScore) && t == JsonToken.START_OBJECT) {
                        while (p.nextToken() != JsonToken.END_OBJECT) {
                            val imf = p.currentName ?: continue
                            val imt = p.nextToken() ?: break
                            when (imf) {
                                "id" -> if (needImdbId) rawImdbId = readTrimmedScalar(p, imt) else skipIfContainer(p, imt)
                                "vote_average" -> imdbVoteAvg = FastHttpClient.readScoreDoubleOrNeg(p, imt)
                                "vote_count" -> imdbVoteCount = FastHttpClient.readNullableInt(p, imt) ?: -1
                                else -> skipIfContainer(p, imt)
                            }
                        }
                    } else {
                        skipIfContainer(p, t)
                    }
                }
                else -> skipIfContainer(p, t)
            }
        }

        val resolvedName = name ?: originalName
        val keptOriginName = if (includeOriginName) originalName else null
        val singleVerticalPoster = thumbUrlWebp ?: thumbUrl ?: fallbackPosterWebp ?: fallbackPoster
        val cleanTmdbType = tmdbType?.lowercase(Locale.ROOT)?.takeIf { it == "tv" || it == "movie" }
        val resolvedScore = resolveApiVoteScore(tmdbVoteAvg, tmdbVoteCount, imdbVoteAvg, imdbVoteCount)
            ?: scoreFrom10Fast(topVoteAvg)

        val item = FilmItem(
            slug = slug,
            name = resolvedName,
            originalName = keptOriginName,
            thumbUrl = singleVerticalPoster,
            posterUrl = null,
            year = null,
            quality = quality,
            totalEpisodes = totalEpisodes,
            currentEpisode = currentEpisode,
            language = language,
            tmdbType = cleanTmdbType,
            score = resolvedScore,
        )

        if (hintCollector != null && !slug.isNullOrBlank() && (tmdbId > 0 || !rawImdbId.isNullOrEmpty())) {
            val foldedCur = foldVietnameseAscii(currentEpisode)
            val likelySeries = isSeriesFromListItemWithFoldedCur(
                item = item,
                foldedCur = foldedCur,
                catalogIsMovie = catalogIsMovie,
                catalogIsSeries = catalogIsSeries,
                tmdbTypeHint = cleanTmdbType,
            )
            val packed = NguonCApi.packTmdbHint(
                tmdbId = tmdbId,
                likelyIsSeries = likelySeries,
                tmdbType = cleanTmdbType,
                tmdbSeason = tmdbSeason,
            )
            hintCollector.add(slug.lowercase(Locale.ROOT), packed, if (tmdbId > 0) null else rawImdbId)
        }

        return item
    }

    fun parseDetailBundleStream(inputStream: InputStream): NguonCParsedDetailBundle? {
        return try {
            val env = mapper.readValue<RawNguonCDetailEnvelope>(inputStream)
            mapRawNguonCDetailEnvelope(env)
        } catch (e: Exception) {
            logError(e)
            null
        }
    }

    fun parseDetailBundle(json: String?): NguonCParsedDetailBundle? {
        if (json.isNullOrBlank()) return null
        return try {
            val env = mapper.readValue<RawNguonCDetailEnvelope>(json)
            mapRawNguonCDetailEnvelope(env)
        } catch (e: Exception) {
            logError(e)
            null
        }
    }

    private fun mapRawNguonCDetailEnvelope(env: RawNguonCDetailEnvelope): NguonCParsedDetailBundle? {
        val raw = env.movie ?: return null
        if (env.status.equals("error", ignoreCase = true)) return null

        val categories = extractCategories(raw.category)
        var formats: List<String> = emptyList()
        var genres: List<String> = emptyList()
        var countries: List<String> = emptyList()
        var categoryYears: List<String> = emptyList()
        for ((key, values) in categories) {
            when (foldVietnameseAscii(key)) {
                "dinh dang" -> if (formats.isEmpty()) formats = values
                "the loai" -> if (genres.isEmpty()) genres = values
                "quoc gia" -> if (countries.isEmpty()) countries = values
                "nam" -> if (categoryYears.isEmpty()) categoryYears = values
            }
        }

        val resolvedYear: Any? = raw.year
            ?: categoryYears.firstNotNullOfOrNull { parseYear(it) }

        val cleanMovie = FilmDetail(
            slug = raw.slug,
            name = raw.name,
            originalName = raw.originalName,
            thumbUrl = raw.thumbUrlWebp ?: raw.thumbUrl,
            posterUrl = raw.posterUrlWebp ?: raw.posterUrl,
            description = raw.description,
            year = resolvedYear,
            time = raw.time,
            quality = raw.quality,
            totalEpisodes = raw.totalEpisodes,
            currentEpisode = raw.currentEpisode,
            genres = genres,
            countries = countries,
            formats = formats,
            casts = raw.casts,
            director = raw.director,
            episodes = raw.episodes,
        )

        val externalRefs = SourceExternalRefs(
            tmdbId = raw.tmdb?.id?.takeIf { it > 0 },
            tmdbType = raw.tmdb?.type?.trim()?.lowercase(Locale.ROOT),
            tmdbSeason = raw.tmdb?.season?.takeIf { it > 0 },
            imdbId = raw.imdb?.id?.trim()?.takeIf { isValidImdbIdFast(it) },
        )

        return NguonCParsedDetailBundle(
            detailResponse = FilmDetailResponse(
                status = env.status,
                message = env.message,
                movie = cleanMovie,
            ),
            externalRefs = externalRefs,
        )
    }

    fun parseDetailResponse(json: String?): FilmDetailResponse? {
        return parseDetailBundle(json)?.detailResponse
    }

    fun toJson(value: Any): String = value.appToJson()

    fun parseLinkPayload(data: String?): FilmLinkPayload? {
        if (data.isNullOrBlank()) return null
        val trimmed = data.trim()
        if (trimmed.startsWith("{")) {
            runCatching { return mapper.readValue<FilmLinkPayload>(trimmed) }
        }
        if (trimmed.startsWith("[")) {
            runCatching {
                val sources = mapper.readValue<List<FilmServerSource>>(trimmed)
                return FilmLinkPayload(movieSlug = "", sources = sources)
            }
        }
        return null
    }

    /**
     * Normalizes absolute, protocol-relative (`//...`), or root-relative (`/...`) HTTP URLs
     * using Cloudstream's [httpsify] while rejecting placeholder or non-HTTP schemes.
     */
    fun normalizeHttpUrl(rawUrl: String?, baseUrl: String = NguonCApi.DEFAULT_SITE_URL): String? {
        val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.equals("null", ignoreCase = true) ||
            trimmed.equals("undefined", ignoreCase = true) ||
            trimmed.equals("N/A", ignoreCase = true) ||
            trimmed == "#" ||
            trimmed.startsWith("javascript:", ignoreCase = true) ||
            trimmed.startsWith("data:", ignoreCase = true) ||
            trimmed.startsWith("about:", ignoreCase = true)
        ) {
            return null
        }
        val httpsified = httpsify(trimmed)
        if (httpsified.startsWith("http://", ignoreCase = true) ||
            httpsified.startsWith("https://", ignoreCase = true)
        ) {
            return httpsified
        }
        if (httpsified.startsWith("/")) {
            val base = baseUrl.trimEnd('/')
            return if (base.isNotEmpty()) "$base$httpsified" else null
        }
        return null
    }

    /**
     * Extracts clean movie slug from any URL form:
     * - https://phim.nguonc.com/api/film/{slug}
     * - https://phim.nguonc.com/phim/{slug}
     * - /film/{slug}, percent-encoded URLs, or raw {slug}
     */
    fun extractSlug(
        input: String?,
        siteUrl: String = NguonCApi.DEFAULT_SITE_URL,
        apiBaseUrl: String = NguonCApi.DEFAULT_API_BASE_URL,
    ): String? {
        val raw = input?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val normalized = httpsify(raw)
        val path = if (normalized.startsWith("http://", ignoreCase = true) ||
            normalized.startsWith("https://", ignoreCase = true)
        ) {
            normalized.toHttpUrlOrNull()?.encodedPath
                ?: runCatching { URI(normalized).path }.getOrNull()
                ?: normalized.substringAfter("://").substringAfter('/', "")
        } else {
            normalized.removePrefix(apiBaseUrl).removePrefix(siteUrl)
        }
        val clean = path
            .substringBefore('?')
            .substringBefore('#')
            .trim('/')
            .removePrefix("api/film/")
            .removePrefix("film/")
            .removePrefix("phim/")
            .trim('/')
        if (clean.isBlank() || clean.contains('/')) return null
        val decoded = if (clean.contains('%')) {
            runCatching { URLDecoder.decode(clean, "UTF-8").trim() }.getOrDefault(clean)
        } else {
            clean
        }
        return decoded.takeIf { it.isNotBlank() && !it.contains('/') }
    }

    fun parseYear(raw: Any?): Int? {
        if (raw == null) return null
        if (raw is Int) return if (raw in 1900..2100) raw else null
        if (raw is Number) {
            val v = raw.toInt()
            return if (v in 1900..2100) v else null
        }
        val str = raw.toString()
        val len = str.length
        var s = 0
        while (s < len && str[s].isWhitespace()) s++
        var e = len
        while (e > s && str[e - 1].isWhitespace()) e--
        val trimmedLen = e - s
        if (trimmedLen <= 0) return null

        // Fast O(1) zero-allocation exact 4-digit check ("2025")
        if (trimmedLen == 4) {
            val d0 = str[s].code - 48
            val d1 = str[s + 1].code - 48
            val d2 = str[s + 2].code - 48
            val d3 = str[s + 3].code - 48
            if ((d0 or d1 or d2 or d3) >= 0 && d0 <= 9 && d1 <= 9 && d2 <= 9 && d3 <= 9) {
                val yr = d0 * 1000 + d1 * 100 + d2 * 10 + d3
                if (yr in 1900..2100) return yr
            }
        } else {
            var digitIdx = s
            if (str[digitIdx] == '+') digitIdx++
            if (digitIdx < e) {
                var acc = 0L
                var allDigits = true
                for (i in digitIdx until e) {
                    val d = str[i].code - 48
                    if (d !in 0..9) {
                        allDigits = false
                        break
                    }
                    if (acc <= 2100L) acc = acc * 10L + d
                }
                if (allDigits && acc in 1900L..2100L) return acc.toInt()
            }
        }

        // Zero-allocation word-bounded scan equivalent to `\b(19\d{2}|20\d{2})\b`
        if (trimmedLen >= 4) {
            var i = s
            val limit = e - 4
            while (i <= limit) {
                val c0 = str[i]
                val c1 = str[i + 1]
                if (((c0 == '1' && c1 == '9') || (c0 == '2' && c1 == '0')) &&
                    (i == s || !isRegexWordChar(str[i - 1])) &&
                    (i + 4 == e || !isRegexWordChar(str[i + 4]))
                ) {
                    val d2 = str[i + 2].code - 48
                    val d3 = str[i + 3].code - 48
                    if (d2 in 0..9 && d3 in 0..9) {
                        return (c0.code - 48) * 1000 + (c1.code - 48) * 100 + d2 * 10 + d3
                    }
                }
                i++
            }
        }
        return null
    }

    fun parsePositiveInt(raw: Any?): Int? {
        if (raw == null) return null
        if (raw is Int) return if (raw > 0) raw else null
        if (raw is Number) {
            val v = raw.toInt()
            return if (v > 0) v else null
        }
        val str = raw.toString()
        val len = str.length
        var i = 0
        while (i < len && str[i] !in '0'..'9') i++
        if (i >= len) return null
        var acc = 0L
        while (i < len) {
            val d = str[i].code - 48
            if (d !in 0..9) break
            acc = acc * 10L + d
            if (acc > Int.MAX_VALUE) return null
            i++
        }
        return if (acc > 0L) acc.toInt() else null
    }

    internal fun isValidImdbIdFast(raw: String?): Boolean {
        if (raw == null) return false
        val len = raw.length
        var s = 0
        while (s < len && raw[s].isWhitespace()) s++
        var e = len
        while (e > s && raw[e - 1].isWhitespace()) e--
        if (e - s < 3) return false
        val c0 = raw[s]
        val c1 = raw[s + 1]
        if ((c0 != 't' && c0 != 'T') || (c1 != 't' && c1 != 'T')) return false
        for (idx in (s + 2) until e) {
            if (raw[idx] !in '0'..'9') return false
        }
        return true
    }

    private fun isRegexWordChar(c: Char): Boolean {
        val code = c.code
        return if (code < 0x80) {
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'
        } else {
            Character.isLetterOrDigit(c) || c == '_'
        }
    }

    /**
     * Parses and normalizes Vietnamese/English/numeric duration text into integer minutes:
     * - Bare minutes: "118" -> 118 (rejecting <= 0 or bogus > 600 values such as years like "2026")
     * - Standard/abbreviated units: "113 phút" -> 113, "67 phút/tập" -> 67, "45p/tập" -> 45, "90 mins" -> 90, "90'" -> 90
     * - Ranges: "45 - 50 phút/tập" -> 48
     * - Compound hours+minutes: "1 giờ 45 phút" -> 105, "1h30p" -> 90, "1h45" -> 105
     * - Decimal/whole hours: "1.5 giờ" / "1,5 tiếng" -> 90, "2 giờ" -> 120
     * - HH:MM:SS & seconds: "01:58:00" -> 118, "5400 giây" / "5400s" -> 90
     */
    fun parseDurationMinutes(time: String?): Int? {
        val text = Normalizer.normalize(time?.trim().orEmpty(), Normalizer.Form.NFC)
            .replace(WHITESPACE_REGEX, " ")
            .takeIf { it.isNotBlank() } ?: return null
        val folded = foldVietnameseAscii(text)
        if (folded == "0" ||
            folded.startsWith("0 ") ||
            folded == "?" ||
            folded.contains("dang cap nhat") ||
            folded == "undefined" ||
            folded == "n/a" ||
            folded == "null"
        ) {
            return null
        }

        // 1. Pure integer minutes (bounded to 1..600 so bogus years like "2026" or raw seconds > 600 are never misread)
        text.toIntOrNull()?.let { bare ->
            return bare.takeIf { it in 1..600 }
        }

        // 2. HH:MM:SS
        COLON_HMS_REGEX.matchEntire(text)?.let { m ->
            val h = m.groupValues[1].toIntOrNull() ?: 0
            val min = m.groupValues[2].toIntOrNull() ?: 0
            val sec = m.groupValues[3].toIntOrNull() ?: 0
            val total = h * 60 + min + if (sec >= 30) 1 else 0
            return total.takeIf { it in 1..600 }
        }

        // 3. Explicit hours + minutes (including "1h30p", "1g30p", "1h45", "1 giờ 45 phút")
        HOUR_MIN_EXPLICIT_REGEX.find(text)?.let { m ->
            val hours = m.groupValues[1].toIntOrNull() ?: 0
            val mins = m.groupValues[2].toIntOrNull() ?: 0
            val total = hours * 60 + mins
            return total.takeIf { it in 1..600 }
        }

        // 4. Decimal hours ("1.5 giờ", "1,5 tiếng", "1.5h")
        DECIMAL_HOUR_REGEX.find(text)?.let { m ->
            val whole = m.groupValues[1].toIntOrNull() ?: 0
            val fracStr = m.groupValues[2]
            val hoursDecimal = "$whole.$fracStr".toDoubleOrNull() ?: 0.0
            val total = kotlin.math.round(hoursDecimal * 60.0).toInt()
            return total.takeIf { it in 1..600 }
        }

        // 5. Minute range ("45 - 50 phút/tập", "40~45p")
        MIN_RANGE_REGEX.find(text)?.let { m ->
            val low = m.groupValues[1].toIntOrNull() ?: 0
            val high = m.groupValues[2].toIntOrNull() ?: 0
            if (low > 0 && high >= low) {
                val avg = kotlin.math.round((low + high) / 2.0).toInt()
                return avg.takeIf { it in 1..600 }
            }
        }

        // 6. Minutes (with optional leading hours)
        HOUR_MIN_REGEX.find(text)?.let { match ->
            val hours = match.groupValues[1].toIntOrNull() ?: 0
            val mins = match.groupValues[2].toIntOrNull() ?: 0
            val total = hours * 60 + mins
            return total.takeIf { it in 1..600 }
        }

        // 7. Whole hours only ("2 giờ", "2 tiếng", "2h")
        HOUR_ONLY_REGEX.find(text)?.let { match ->
            val hours = match.groupValues[1].toIntOrNull() ?: 0
            return (hours * 60).takeIf { it in 1..600 }
        }

        // 8. Seconds ("5400 giây", "5400s")
        SECONDS_DURATION_REGEX.find(text)?.let { match ->
            val secs = match.groupValues[1].toIntOrNull() ?: 0
            val mins = kotlin.math.round(secs / 60.0).toInt()
            return mins.takeIf { it in 1..600 }
        }

        return null
    }

    /**
     * Parses ISO-8601 date prefix ("yyyy-MM-dd") into UTC noon epoch milliseconds so local timezone
     * offsets never shift the displayed calendar day backward or forward.
     * Uses O(1) zero-allocation Rata Die / Gregorian integer arithmetic (no Regex or Calendar allocations).
     */
    fun parseIsoDateToEpochMs(rawDate: String?): Long? {
        if (rawDate == null) return null
        val len = rawDate.length
        var s = 0
        while (s < len && rawDate[s].isWhitespace()) s++
        if (s + 10 > len) return null
        if (rawDate[s + 4] != '-' || rawDate[s + 7] != '-') return null

        val y0 = rawDate[s].code - 48
        val y1 = rawDate[s + 1].code - 48
        val y2 = rawDate[s + 2].code - 48
        val y3 = rawDate[s + 3].code - 48
        val m0 = rawDate[s + 5].code - 48
        val m1 = rawDate[s + 6].code - 48
        val d0 = rawDate[s + 8].code - 48
        val d1 = rawDate[s + 9].code - 48
        if ((y0 or y1 or y2 or y3 or m0 or m1 or d0 or d1) < 0 ||
            y0 > 9 || y1 > 9 || y2 > 9 || y3 > 9 ||
            m0 > 9 || m1 > 9 || d0 > 9 || d1 > 9
        ) {
            return null
        }

        val year = y0 * 1000 + y1 * 100 + y2 * 10 + y3
        val month = m0 * 10 + m1
        val day = d0 * 10 + d1
        if (year !in 1900..2100 || month !in 1..12) return null

        val maxDay = when (month) {
            1, 3, 5, 7, 8, 10, 12 -> 31
            4, 6, 9, 11 -> 30
            2 -> if ((year and 3) == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
            else -> return null
        }
        if (day !in 1..maxDay) return null

        val adjY = if (month <= 2) year - 1 else year
        val era = if (adjY >= 0) adjY / 400 else (adjY - 399) / 400
        val yoe = adjY - era * 400
        val doy = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        val epochDays = era * 146097L + doe - 719468L
        return epochDays * 86_400_000L + 43_200_000L
    }

    /**
     * Returns true when metadata explicitly specifies a season number (`tmdbSeasonHint`,
     * title `"Phần 2"` / `"Mùa 2"` / `"Season 2"`, or slug `"-phan-2"`).
     */
    fun hasExplicitSeasonMarker(detail: FilmDetail, tmdbSeasonHint: Int? = null): Boolean {
        if (tmdbSeasonHint?.takeIf { it > 0 } != null) return true
        for (candidate in listOfNotNull(detail.name, detail.originalName)) {
            if (TITLE_SEASON_REGEX.containsMatchIn(candidate)) return true
        }
        if (detail.slug?.let { SLUG_SEASON_REGEX.containsMatchIn(it) } == true) return true
        return false
    }

    /**
     * Infers target TMDB season number when `tmdbSeasonHint` is absent (e.g. "Phần 2", "Mùa 2", "-phan-2").
     */
    fun inferTargetSeasonNumber(detail: FilmDetail, tmdbSeasonHint: Int? = null): Int {
        tmdbSeasonHint?.takeIf { it > 0 }?.let { return it }
        for (candidate in listOfNotNull(detail.name, detail.originalName)) {
            TITLE_SEASON_REGEX.find(candidate)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }?.let {
                return it
            }
        }
        detail.slug?.let { slug ->
            SLUG_SEASON_REGEX.find(slug)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }?.let {
                return it
            }
        }
        return 1
    }

    /**
     * Cleans and validates an episode title from external metadata (TMDB / Cinemeta):
     * - Strips redundant leading `"Tập N:"` / `"Episode N -"` / `"N."` prefixes so Cloudstream's
     *   native `"${episode}. ${name}"` formatter never renders `"1. Tập 1: ..."` duplication.
     * - Rejects generic placeholder episode names (`"Tập 1"`, `"Episode 1"`, `"Ep. 01"`, `"S01E01"`,
     *   `"第1集"`, `"第1話"`, `"제1화"`, `"TBA"`, etc.) so untitled episodes cleanly fall back to
     *   Cloudstream's default `"Tập 1"`, `"Tập 2"`, ...
     */
    fun normalizeExternalEpisodeTitle(
        rawTitle: String?,
        episodeNumber: Int? = null,
    ): String? {
        if (rawTitle.isNullOrBlank()) return null
        var cleaned = collapseWhitespaceNfc(rawTitle)
        if (cleaned.isEmpty()) return null

        val firstChar = cleaned[0]
        if (firstChar.isLetter() || firstChar == '#') {
            EXTERNAL_EP_LEADING_LABEL_REGEX.matchEntire(cleaned)?.let { m ->
                val prefixEp = m.groupValues[1].toIntOrNull()
                val remainder = m.groupValues[2].trim()
                if (remainder.isNotEmpty() && (episodeNumber == null || prefixEp == null || prefixEp == episodeNumber)) {
                    cleaned = remainder
                }
            }
        }

        if (episodeNumber != null && cleaned.isNotEmpty()) {
            val lead = cleaned[0]
            if (lead in '0'..'9' || lead == '#') {
                EXTERNAL_EP_LEADING_NUM_DOT_REGEX.matchEntire(cleaned)?.let { m ->
                    val prefixEp = m.groupValues[1].toIntOrNull()
                    val remainder = m.groupValues[2].trim()
                    if (prefixEp == episodeNumber && remainder.isNotEmpty()) {
                        cleaned = remainder
                    }
                }
            }
        }

        val folded = foldVietnameseAscii(cleaned)
        if (folded.isEmpty() || folded in EXTERNAL_PLACEHOLDER_TITLES) return null

        val c0 = cleaned[0]
        val cLast = cleaned[cleaned.length - 1]
        if (((c0 in '0'..'9' || c0 == '#' || c0 == 'n' || c0 == 'N') && EXTERNAL_GENERIC_BARE_NUM_REGEX.matches(cleaned)) ||
            ((folded[0] == 's' || folded[0] in '0'..'9') && EXTERNAL_GENERIC_SXXEXX_REGEX.matches(folded)) ||
            EXTERNAL_GENERIC_LATIN_EP_REGEX.matches(cleaned) ||
            (cleaned != folded && EXTERNAL_GENERIC_LATIN_EP_REGEX.matches(folded)) ||
            (c0 == '第' && EXTERNAL_GENERIC_CJK_EP_REGEX.matches(cleaned)) ||
            (c0 == 'エ' && EXTERNAL_GENERIC_KATAKANA_EP_REGEX.matches(cleaned)) ||
            ((cLast == '화' || cLast == '회' || cLast == '부') && EXTERNAL_GENERIC_KOREAN_EP_REGEX.matches(cleaned)) ||
            (c0 == 'ต' && EXTERNAL_GENERIC_THAI_EP_REGEX.matches(cleaned))
        ) {
            return null
        }

        return cleaned
    }

    /**
     * Resolves the final `Episode.name` passed to Cloudstream:
     * - Standard numbered episodes (`spec.cloudstreamName == null`, which render default `"Tập 1"`, `"Tập 2"`, ...)
     *   are replaced by the external episode title when available (rendering `"1. <Tên tập>"`).
     * - Split-part episodes (`"Phần 1"`, `"Phần A"`) append the part suffix to the external title
     *   (`"<Tên tập> (Phần 1)"`) so multi-part episodes stay distinguishable.
     * - Non-standard specials (`"OVA 1"`, `"Tập 12.5"`, `"Trailer"`, `"Full"`) keep their canonical label.
     */
    fun resolveEpisodeDisplayName(
        spec: NormalizedEpisodeSpec,
        externalEpisodeName: String?,
        isSeries: Boolean,
        externalTitleAlreadyNormalized: Boolean = false,
    ): String? {
        val cleanExternal = if (!isSeries || externalEpisodeName.isNullOrBlank()) {
            null
        } else if (externalTitleAlreadyNormalized) {
            externalEpisodeName
        } else {
            normalizeExternalEpisodeTitle(externalEpisodeName, spec.episodeNumber)
        }
        val baseName = spec.cloudstreamName
        return when {
            baseName == null -> cleanExternal
            cleanExternal != null && SPLIT_PART_DISPLAY_REGEX.matches(baseName) -> "$cleanExternal ($baseName)"
            else -> baseName
        }
    }

    private fun collapseWhitespaceNfc(raw: String): String {
        val len = raw.length
        var start = 0
        while (start < len && raw[start].isWhitespace()) start++
        var end = len
        while (end > start && raw[end - 1].isWhitespace()) end--
        if (start >= end) return ""

        var hasNonAscii = false
        var needsSpaceCollapse = false
        var prevSpace = false
        for (i in start until end) {
            val c = raw[i]
            if (c.code >= 0x80) hasNonAscii = true
            val isWs = c.isWhitespace()
            if (isWs) {
                if (c != ' ' || prevSpace) needsSpaceCollapse = true
                prevSpace = true
            } else {
                prevSpace = false
            }
        }

        val sliced = if (start == 0 && end == len) raw else raw.substring(start, end)
        if (!hasNonAscii && !needsSpaceCollapse) return sliced
        val normalized = if (hasNonAscii && !Normalizer.isNormalized(sliced, Normalizer.Form.NFC)) {
            Normalizer.normalize(sliced, Normalizer.Form.NFC)
        } else {
            sliced
        }
        if (!needsSpaceCollapse && normalized === sliced) return normalized
        val sb = StringBuilder(normalized.length)
        var inWs = false
        for (i in 0 until normalized.length) {
            val c = normalized[i]
            if (c.isWhitespace()) {
                if (!inWs && sb.isNotEmpty()) {
                    sb.append(' ')
                }
                inWs = true
            } else {
                sb.append(c)
                inWs = false
            }
        }
        if (sb.isNotEmpty() && sb[sb.length - 1] == ' ') {
            sb.setLength(sb.length - 1)
        }
        return sb.toString()
    }

    /**
     * Maps international & Vietnamese age/content certification codes into Vietnam's official
     * standardized classification labels (`P`, `K`, `T13`, `T16`, `T18`).
     */
    fun normalizeAgeRatingLabel(rawCert: String?): String? {
        val cleaned = rawCert?.trim()?.uppercase()
            ?.replace("FSK", "")
            ?.replace("USK", "")
            ?.replace("น", "")
            ?.replace("ฉ", "")
            ?.replace(WHITESPACE_REGEX, " ")
            ?.trim(' ', '-', ':', '/', '.')
            ?.takeIf { it.isNotEmpty() } ?: return null

        if (cleaned in setOf("NR", "NOT RATED", "UNRATED", "NONE", "UNKNOWN", "N/A", "TBD", "NA")) {
            return null
        }

        val compact = cleaned.replace(" ", "").replace("-", "")
        return when (compact) {
            "P", "G", "TVG", "TVY", "ALL", "U", "0", "A", "AA", "ATP", "TP", "TODOS", "L", "SU", "AL" -> "P"
            "K", "PG", "TVPG", "TVY7", "TVY7FV", "6", "6+", "7", "7+", "8", "9", "10", "11" -> "K"
            "T13", "C13", "PG13", "TV14", "12", "12+", "12A", "13", "13+", "14", "14+", "14A", "M", "R13", "K12", "N13" -> "T13"
            "T16", "C16", "15", "15+", "15A", "R15", "R15+", "MA15", "MA15+", "MA", "16", "16+", "NC16", "R16", "M16", "N16", "VM14", "B15", "K16" -> "T16"
            "T18", "C18", "R", "NC17", "TVMA", "17", "17+", "18", "18+", "19", "19+", "20", "20+", "21", "21+", "M18", "R18", "R18+", "R21", "X", "RESTRICTED", "III", "CATIII", "K18" -> "T18"
            else -> {
                val ageDigits = DIGITS_REGEX.find(compact)?.value?.toIntOrNull() ?: return null
                when {
                    ageDigits <= 5 -> "P"
                    ageDigits in 6..11 -> "K"
                    ageDigits in 12..14 -> "T13"
                    ageDigits in 15..16 -> "T16"
                    else -> "T18"
                }
            }
        }
    }

    fun extractNormalizedContentRating(
        media: TmdbMediaResponse?,
        genres: List<String> = emptyList(),
    ): String? {
        if (media != null) {
            val byCountry = LinkedHashMap<String, MutableList<String>>()

            for (entry in media.contentRatings?.results.orEmpty()) {
                val cc = entry.iso31661?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: continue
                val cert = entry.rating?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                byCountry.getOrPut(cc) { mutableListOf() }.add(cert)
            }

            for (country in media.releaseDates?.results.orEmpty()) {
                val cc = country.iso31661?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: continue
                // Prefer theatrical (3) and digital/TV (4, 6) release certifications before festival/physical
                val orderedCerts = country.releaseDates.orEmpty()
                    .sortedBy { rd ->
                        when (rd.type) {
                            3 -> 0
                            4 -> 1
                            6 -> 2
                            else -> 3
                        }
                    }
                    .mapNotNull { it.certification?.trim()?.takeIf { c -> c.isNotEmpty() } }
                if (orderedCerts.isNotEmpty()) {
                    byCountry.getOrPut(cc) { mutableListOf() }.addAll(orderedCerts)
                }
            }

            for (priorityCc in CONTENT_RATING_COUNTRY_PRIORITY) {
                val certs = byCountry[priorityCc] ?: continue
                for (raw in certs) {
                    normalizeAgeRatingLabel(raw)?.let { return it }
                }
            }
            for ((_, certs) in byCountry) {
                for (raw in certs) {
                    normalizeAgeRatingLabel(raw)?.let { return it }
                }
            }

            if (media.adult == true) return "T18"
        }

        if (genres.any { it.contains("18+") }) return "T18"
        return null
    }

    /** Flyweight pool of 100 pre-allocated `Score` instances (`0.1`..`10.0` at 0.1 resolution) for zero-allocation list mapping. */
    private val SCORE_TENTHS_POOL: Array<Score?> = Array(101) { tenths ->
        if (tenths == 0) null else Score.from10(tenths / 10.0)
    }

    fun scoreFrom10Fast(value: Double): Score? {
        if (value.isNaN() || value < 0.1 || value > 10.0) return null
        val tenths = ((value * 10.0) + 0.5).toInt()
        return if (tenths in 1..100) SCORE_TENTHS_POOL[tenths] else null
    }

    fun resolveApiVoteScore(
        tmdbVoteAvg: Double,
        tmdbVoteCount: Int = -1,
        imdbVoteAvg: Double = -1.0,
        imdbVoteCount: Int = -1,
    ): Score? {
        if (tmdbVoteCount != 0) {
            scoreFrom10Fast(tmdbVoteAvg)?.let { return it }
        }
        if (imdbVoteCount != 0) {
            scoreFrom10Fast(imdbVoteAvg)?.let { return it }
        }
        return null
    }

    /**
     * Zero-allocation, zero-Regex check for theater-cam releases (`CAM`, `HDCAM`, `HD-CAM`, `CAMRIP`, `HDTC`, `HDTS`).
     */
    fun hasCamQualityFast(quality: String?, currentEpisode: String? = null): Boolean {
        return containsCamTokenFast(quality) || containsCamTokenFast(currentEpisode)
    }

    internal fun containsCamTokenFast(text: String?): Boolean {
        if (text == null) return false
        val len = text.length
        if (len < 3) return false
        var i = 0
        val limit = len - 3
        while (i <= limit) {
            val c0 = text[i].code or 0x20
            if ((c0 == 'c'.code || c0 == 'h'.code) && (i == 0 || !isRegexWordChar(text[i - 1]))) {
                if (c0 == 'c'.code) {
                    if ((text[i + 1].code or 0x20) == 'a'.code &&
                        (text[i + 2].code or 0x20) == 'm'.code
                    ) {
                        val after3 = i + 3
                        if (after3 == len || !isRegexWordChar(text[after3])) return true
                        if (after3 + 3 <= len &&
                            (text[after3].code or 0x20) == 'r'.code &&
                            (text[after3 + 1].code or 0x20) == 'i'.code &&
                            (text[after3 + 2].code or 0x20) == 'p'.code &&
                            (after3 + 3 == len || !isRegexWordChar(text[after3 + 3]))
                        ) {
                            return true
                        }
                    }
                } else if (i + 4 <= len && (text[i + 1].code or 0x20) == 'd'.code) {
                    val c2 = text[i + 2].code or 0x20
                    if (c2 == 't'.code) {
                        val c3 = text[i + 3].code or 0x20
                        if ((c3 == 'c'.code || c3 == 's'.code) &&
                            (i + 4 == len || !isRegexWordChar(text[i + 4]))
                        ) {
                            return true
                        }
                    } else if (c2 == 'c'.code &&
                        i + 5 <= len &&
                        (text[i + 3].code or 0x20) == 'a'.code &&
                        (text[i + 4].code or 0x20) == 'm'.code &&
                        (i + 5 == len || !isRegexWordChar(text[i + 5]))
                    ) {
                        return true
                    }
                }
            }
            i++
        }
        return false
    }

    /**
     * Only return a SearchQuality when the film is a CAM / theater-rip release.
     * Standard qualities (HD, FHD, 4K, WebDL, BluRay, SD) return null so no quality badge is shown on the poster.
     */
    fun parseSearchQuality(quality: String?, currentEpisode: String? = null): SearchQuality? {
        if (!hasCamQualityFast(quality, currentEpisode)) return null
        val combined = when {
            quality.isNullOrBlank() -> currentEpisode!!.trim()
            currentEpisode.isNullOrBlank() -> quality.trim()
            else -> "$quality $currentEpisode".trim()
        }
        return when {
            HDCAM_REGEX.containsMatchIn(combined) -> SearchQuality.HdCam
            CAMRIP_REGEX.containsMatchIn(combined) -> SearchQuality.CamRip
            CAM_REGEX.containsMatchIn(combined) -> SearchQuality.Cam
            else -> null
        }
    }

    fun foldVietnameseAscii(input: String?): String {
        if (input == null) return ""
        val len = input.length
        var start = 0
        while (start < len && input[start].isWhitespace()) start++
        var end = len
        while (end > start && input[end - 1].isWhitespace()) end--
        if (start >= end) return ""

        var hasUpperAscii = false
        var hasNonAscii = false
        for (i in start until end) {
            val code = input[i].code
            if (code >= 0x80) {
                hasNonAscii = true
                break
            }
            if (code in 65..90) {
                hasUpperAscii = true
            }
        }

        if (!hasNonAscii) {
            if (!hasUpperAscii) {
                return if (start == 0 && end == len) input else input.substring(start, end)
            }
            val out = CharArray(end - start)
            for (i in start until end) {
                val c = input[i]
                out[i - start] = if (c in 'A'..'Z') (c.code + 32).toChar() else c
            }
            return String(out)
        }

        val out = CharArray(end - start)
        for (i in start until end) {
            val c = input[i]
            val code = c.code
            val mapped: Char = when {
                code < 0x80 -> if (c in 'A'..'Z') (code + 32).toChar() else c
                code in 0x1EA0..0x1EFF -> VIET_EXT_FOLD[code - 0x1EA0]
                code in 0x0080..0x024F -> LATIN_EXT_FOLD[code - 0x0080]
                else -> '\u0000'
            }
            if (mapped == '\u0000') {
                return foldVietnameseAsciiSlow(input.substring(start, end))
            }
            out[i - start] = mapped
        }
        return String(out)
    }

    private fun foldVietnameseAsciiSlow(trimmed: String): String {
        val decomposed = Normalizer.normalize(trimmed, Normalizer.Form.NFD)
        return DIACRITICS_REGEX.replace(decomposed, "")
            .replace('đ', 'd')
            .replace('Đ', 'D')
            .lowercase(Locale.ROOT)
    }

    fun classifyServerKind(serverOrLangName: String?): AudioServerKind {
        val folded = foldVietnameseAscii(serverOrLangName)
        if (folded.isEmpty()) return AudioServerKind.OTHER
        return when {
            folded.contains("long tieng") || folded.contains("longtieng") || containsSubOrDubWordFast(folded, 'd') ->
                AudioServerKind.LONG_TIENG
            folded.contains("thuyet minh") || folded.contains("thuyetminh") || folded.contains("voiceover") ->
                AudioServerKind.THUYET_MINH
            folded.contains("vietsub") || folded.contains("viet sub") || folded.contains("phu de") ||
                folded.contains("phude") || containsSubOrDubWordFast(folded, 's') ->
                AudioServerKind.PHU_DE
            else -> AudioServerKind.OTHER
        }
    }

    /** Zero-allocation match for `\bdub(?:bed)?\b` (`lead == 'd'`) or `\bsub(?:bed)?\b` (`lead == 's'`). */
    private fun containsSubOrDubWordFast(folded: String, lead: Char): Boolean {
        val len = folded.length
        if (len < 3) return false
        var i = 0
        val limit = len - 3
        while (i <= limit) {
            if (folded[i] == lead &&
                folded[i + 1] == 'u' &&
                folded[i + 2] == 'b' &&
                (i == 0 || !isRegexWordChar(folded[i - 1]))
            ) {
                val after3 = i + 3
                if (after3 == len || !isRegexWordChar(folded[after3])) return true
                if (after3 + 3 <= len &&
                    folded[after3] == 'b' &&
                    folded[after3 + 1] == 'e' &&
                    folded[after3 + 2] == 'd' &&
                    (after3 + 3 == len || !isRegexWordChar(folded[after3 + 3]))
                ) {
                    return true
                }
            }
            i++
        }
        return false
    }

    fun sortServerSourcesByPriority(sources: List<FilmServerSource>): List<FilmServerSource> {
        if (sources.size <= 1) return sources
        return sources.withIndex()
            .sortedWith(
                compareBy<IndexedValue<FilmServerSource>> { classifyServerKind(it.value.serverName).priority }
                    .thenBy { it.index }
            )
            .map { it.value }
    }

    private fun isPureTrailerItem(name: String?, slug: String?): Boolean {
        val foldedName = foldVietnameseAscii(name)
        val foldedSlug = foldVietnameseAscii(slug)
        return isPureTrailerFolded(foldedName, foldedSlug)
    }

    private fun isPureTrailerFolded(foldedName: String, foldedSlug: String): Boolean {
        if (foldedName.isEmpty() && foldedSlug.isEmpty()) return false
        val nameIsTrailer = foldedName.isEmpty() || PURE_TRAILER_REGEX.matches(foldedName)
        if (!nameIsTrailer) return false
        return foldedSlug.isEmpty() || PURE_TRAILER_REGEX.matches(foldedSlug)
    }

    private fun countDistinctEpisodesFast(
        servers: List<FilmEpisodeServer>?,
        stopNonTrailerAfter: Int = Int.MAX_VALUE,
    ): Pair<Int, Int> {
        if (servers.isNullOrEmpty()) return 0 to 0
        val allKeys = HashSet<String>()
        val nonTrailerKeys = HashSet<String>()
        val seenInServer = HashSet<String>()

        for (server in servers) {
            val items = server.items ?: continue
            seenInServer.clear()
            for ((itemIdx, ep) in items.withIndex()) {
                val hasEmbed = normalizeHttpUrl(ep.embed) != null
                val hasM3u8 = normalizeHttpUrl(ep.m3u8) != null
                if (!hasEmbed && !hasM3u8) continue

                val rawName = ep.episodeName?.trim()?.takeIf { it.isNotBlank() }
                    ?: ep.episodeSlug?.trim()?.takeIf { it.isNotBlank() }
                    ?: "${itemIdx + 1}"
                val rawSlug = ep.episodeSlug?.trim()?.takeIf { it.isNotBlank() }
                    ?: normalizeSlugFallback(rawName, itemIdx)
                val numericOrder = parseEpisodeNumericValue(rawName, rawSlug)
                val baseKey = buildCanonicalEpisodeKey(rawName, rawSlug, numericOrder)
                val finalKey = if (seenInServer.add(baseKey)) {
                    baseKey
                } else {
                    "$baseKey#${rawSlug.lowercase(Locale.ROOT)}#$itemIdx"
                }
                allKeys.add(finalKey)
                if (!isPureTrailerItem(rawName, rawSlug)) {
                    nonTrailerKeys.add(finalKey)
                    if (nonTrailerKeys.size > stopNonTrailerAfter) {
                        return allKeys.size to nonTrailerKeys.size
                    }
                }
            }
        }
        return allKeys.size to nonTrailerKeys.size
    }

    private const val BADGE_BIT_LONG_TIENG = 1
    private const val BADGE_BIT_THUYET_MINH = 2
    private const val BADGE_BIT_PHU_DE = 4
    private const val BADGE_BIT_TRAILER = 8
    const val BADGE_BIT_CAM = 16
    const val BADGE_BIT_NO_AUDIO = 32
    const val BADGE_MASK_TRAILER = BADGE_BIT_TRAILER

    private val BADGE_LIST_BY_MASK: Array<List<PosterBadge>> = Array(16) { mask ->
        if (mask == 0 || (mask and BADGE_BIT_TRAILER) != 0) {
            listOf(PosterBadge(kind = AudioServerKind.TRAILER, label = AudioServerKind.TRAILER.defaultLabel))
        } else {
            buildList(3) {
                if ((mask and BADGE_BIT_LONG_TIENG) != 0) {
                    add(PosterBadge(kind = AudioServerKind.LONG_TIENG, label = AudioServerKind.LONG_TIENG.defaultLabel))
                }
                if ((mask and BADGE_BIT_THUYET_MINH) != 0) {
                    add(PosterBadge(kind = AudioServerKind.THUYET_MINH, label = AudioServerKind.THUYET_MINH.defaultLabel))
                }
                if ((mask and BADGE_BIT_PHU_DE) != 0) {
                    add(PosterBadge(kind = AudioServerKind.PHU_DE, label = AudioServerKind.PHU_DE.defaultLabel))
                }
            }
        }
    }

    private val BADGE_HEADER_BY_MASK: Array<String> = Array(16) { mask ->
        BADGE_LIST_BY_MASK[mask].joinToString("|") {
            java.net.URLEncoder.encode(it.displayText, "UTF-8")
        }
    }

    private fun normalizeAudioPart(rawMask: Int): Int {
        val masked = rawMask and 0x0F
        return if (masked == 0 || (masked and BADGE_BIT_TRAILER) != 0) BADGE_BIT_TRAILER else masked
    }

    fun normalizeBadgeMask(rawMask: Int): Int {
        val camBit = rawMask and BADGE_BIT_CAM
        if ((rawMask and BADGE_BIT_NO_AUDIO) != 0) {
            return if (camBit != 0) (BADGE_BIT_NO_AUDIO or BADGE_BIT_CAM) else 0
        }
        return normalizeAudioPart(rawMask) or camBit
    }

    fun hasCamBadge(mask: Int): Boolean = (mask and BADGE_BIT_CAM) != 0

    fun badgesFromMask(mask: Int): List<PosterBadge> {
        if ((mask and BADGE_BIT_NO_AUDIO) != 0) return emptyList()
        return BADGE_LIST_BY_MASK[normalizeAudioPart(mask)]
    }

    fun badgeHeaderFromMask(mask: Int): String {
        if ((mask and BADGE_BIT_NO_AUDIO) != 0) return ""
        return BADGE_HEADER_BY_MASK[normalizeAudioPart(mask)]
    }

    /**
     * Zero-allocation bitmask computation for list-level poster badges (`Lồng tiếng`, `Thuyết minh`, `Phụ đề`, `Trailer`)
     * plus optional bottom-center `CAM` quality bit (`BADGE_BIT_CAM`).
     */
    fun computePosterBadgeMask(
        language: String?,
        currentEpisode: String?,
        isCam: Boolean = false,
    ): Int {
        return computePosterBadgeMaskFromFoldedCur(language, foldVietnameseAscii(currentEpisode), isCam = isCam)
    }

    internal fun computePosterBadgeMaskFromFoldedCur(
        language: String?,
        foldedCur: String,
        isCam: Boolean = false,
    ): Int {
        val camBit = if (isCam) BADGE_BIT_CAM else 0
        if (foldedCur.isEmpty() ||
            foldedCur.contains("trailer") ||
            foldedCur.contains("sap chieu") ||
            foldedCur.contains("preview") ||
            foldedCur.contains("teaser") ||
            foldedCur == "0" ||
            matchesZeroEpisodeCurrentFast(foldedCur)
        ) {
            return BADGE_BIT_TRAILER or camBit
        }

        val foldedLang = foldVietnameseAscii(language)
        var mask = 0
        if (foldedLang.isNotEmpty()) {
            if (foldedLang.contains("long tieng") || foldedLang.contains("longtieng") || containsSubOrDubWordFast(foldedLang, 'd')) {
                mask = mask or BADGE_BIT_LONG_TIENG
            }
            if (foldedLang.contains("thuyet minh") || foldedLang.contains("thuyetminh")) {
                mask = mask or BADGE_BIT_THUYET_MINH
            }
            if (foldedLang.contains("vietsub") || foldedLang.contains("viet sub") || foldedLang.contains("phu de") ||
                foldedLang.contains("phude") || containsSubOrDubWordFast(foldedLang, 's')
            ) {
                mask = mask or BADGE_BIT_PHU_DE
            }
        }

        if (mask == 0) {
            val hasPlayableMarker = foldedCur.contains("full") || hasSeriesCurrentEpisodeMarkerFolded(foldedCur)
            val fallbackAudio = if (hasPlayableMarker) BADGE_BIT_PHU_DE else BADGE_BIT_TRAILER
            return fallbackAudio or camBit
        }
        return mask or camBit
    }

    /** Zero-allocation match for `^tap\s*0+(?:$|[^\p{L}\p{N}.])`. */
    private fun matchesZeroEpisodeCurrentFast(folded: String): Boolean {
        val len = folded.length
        if (len < 4 || !folded.startsWith("tap")) return false
        var k = 3
        while (k < len && folded[k].isWhitespace()) k++
        if (k >= len || folded[k] != '0') return false
        while (k < len && folded[k] == '0') k++
        if (k == len) return true
        val ch = folded[k]
        return !Character.isLetterOrDigit(ch) && ch != '.'
    }

    /**
     * Computes poster server badges strictly from list-level fields (`language`, `current_episode`),
     * displaying only server names (`Lồng tiếng`, `Thuyết minh`, `Phụ đề`, `Trailer`) without episode counts.
     */
    fun computePosterBadgesFromListItem(
        language: String?,
        currentEpisode: String?,
    ): List<PosterBadge> = badgesFromMask(computePosterBadgeMask(language, currentEpisode))

    fun parseQualityPixelValue(quality: String?): Int {
        val q = quality?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (q.isEmpty()) return Qualities.P1080.value
        return when {
            q.contains("4k") || q.contains("2160") || q.contains("uhd") -> Qualities.P2160.value
            q.contains("2k") || q.contains("1440") -> Qualities.P1440.value
            q.contains("fhd") || q.contains("fullhd") || q.contains("full hd") || q.contains("1080") || q == "hd" -> Qualities.P1080.value
            q.contains("720") -> Qualities.P720.value
            q.contains("sd") || q.contains("480") -> Qualities.P480.value
            q.contains("360") || q.contains("cam") -> Qualities.P360.value
            else -> getQualityFromName(q).takeIf { it != Qualities.Unknown.value } ?: Qualities.P1080.value
        }
    }

    fun formatDetailTitle(name: String?, originalName: String?): String? {
        val primary = name?.trim()?.replace(WHITESPACE_REGEX, " ")?.takeIf { it.isNotBlank() }
        val original = originalName?.trim()?.replace(WHITESPACE_REGEX, " ")?.takeIf { it.isNotBlank() }
        return when {
            primary != null && original != null -> {
                if (primary.equals(original, ignoreCase = true)) {
                    primary
                } else {
                    "$primary - $original"
                }
            }
            primary != null -> primary
            original != null -> original
            else -> null
        }
    }

    fun cleanHtmlDescription(raw: String?): String? {
        val text = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
        // Fast path: skip Jsoup HTML DOM construction when text contains no HTML tags or entities
        val cleaned = if (!text.contains('<') && !text.contains('&')) {
            if (!text.contains('\n') && !text.contains('\r')) {
                text.replace(WHITESPACE_REGEX, " ").trim()
            } else {
                text.lines()
                    .map { it.replace(WHITESPACE_REGEX, " ").trim() }
                    .filter { it.isNotBlank() }
                    .joinToString("\n\n")
            }
        } else {
            val doc = Jsoup.parse(text)
            doc.select("br").append("\\n")
            doc.select("p").prepend("\\n")
            doc.text()
                .replace("\\n", "\n")
                .lines()
                .map { it.replace(WHITESPACE_REGEX, " ").trim() }
                .filter { it.isNotBlank() }
                .joinToString("\n\n")
                .trim()
        }
        return cleaned.takeIf {
            it.isNotBlank() &&
                !it.equals("Đang cập nhật", ignoreCase = true) &&
                !it.equals("N/A", ignoreCase = true) &&
                !it.equals("null", ignoreCase = true)
        }
    }

    private fun hasSeriesCurrentEpisodeMarker(currentEpisode: String?): Boolean {
        return hasSeriesCurrentEpisodeMarkerFolded(foldVietnameseAscii(currentEpisode))
    }

    internal fun hasSeriesCurrentEpisodeMarkerFolded(folded: String): Boolean {
        if (folded.isEmpty()) return false
        return folded.contains("hoan tat") ||
            containsCompletedRatioFast(folded) ||
            containsSeriesEpisodeTokenFast(folded)
    }

    private fun hasFullMovieCurrentEpisodeMarker(currentEpisode: String?): Boolean {
        val folded = foldVietnameseAscii(currentEpisode)
        return hasFullMovieCurrentEpisodeMarkerFolded(folded, hasSeriesCurrentEpisodeMarkerFolded(folded))
    }

    private fun hasFullMovieCurrentEpisodeMarkerFolded(
        folded: String,
        curIndicatesSeries: Boolean,
    ): Boolean {
        if (folded.isEmpty() || curIndicatesSeries) return false
        return folded == "full" || folded.startsWith("full ") || folded.endsWith(" full")
    }

    // Zero-allocation match for `(digits / digits)` completed episode ratio
    private fun containsCompletedRatioFast(folded: String): Boolean {
        val len = folded.length
        if (len < 5) return false
        var i = folded.indexOf('(')
        while (i >= 0 && i + 4 < len) {
            var j = i + 1
            if (folded[j] in '0'..'9') {
                while (j < len && folded[j] in '0'..'9') j++
                while (j < len && folded[j].isWhitespace()) j++
                if (j < len && folded[j] == '/') {
                    j++
                    while (j < len && folded[j].isWhitespace()) j++
                    if (j < len && folded[j] in '0'..'9') {
                        while (j < len && folded[j] in '0'..'9') j++
                        if (j < len && folded[j] == ')') return true
                    }
                }
            }
            i = folded.indexOf('(', i + 1)
        }
        return false
    }

    /** Zero-allocation match for `\b(?:tap|ep|episode)\s*\d+`. */
    private fun containsSeriesEpisodeTokenFast(folded: String): Boolean {
        val len = folded.length
        if (len < 3) return false
        var i = 0
        while (i < len) {
            val c = folded[i]
            if ((c == 't' || c == 'e') && (i == 0 || !isRegexWordChar(folded[i - 1]))) {
                val kwEnd = when {
                    c == 't' && i + 3 <= len && folded[i + 1] == 'a' && folded[i + 2] == 'p' -> i + 3
                    c == 'e' && i + 7 <= len && folded.regionMatches(i, "episode", 0, 7, ignoreCase = false) -> i + 7
                    c == 'e' && i + 2 <= len && folded[i + 1] == 'p' -> i + 2
                    else -> -1
                }
                if (kwEnd > 0) {
                    var k = kwEnd
                    while (k < len && folded[k].isWhitespace()) k++
                    if (k < len && folded[k] in '0'..'9') return true
                }
            }
            i++
        }
        return false
    }

    private fun isSeriesFromCounts(
        detail: FilmDetail,
        formats: List<String>,
        totalEpisodes: Int?,
        nonTrailerEpisodeCount: Int,
        catalogPath: String? = null,
        tmdbTypeHint: String? = null,
    ): Boolean {
        val formatSaysMovie = formats.any { foldVietnameseAscii(it).contains("phim le") } ||
            catalogPath?.contains("phim-le", ignoreCase = true) == true
        val formatSaysSeries = formats.any {
            val f = foldVietnameseAscii(it)
            f.contains("phim bo") || f.contains("tv show") || f == "tv"
        } || catalogPath?.contains("phim-bo", ignoreCase = true) == true ||
            catalogPath?.contains("tv-shows", ignoreCase = true) == true

        val curIndicatesSeries = hasSeriesCurrentEpisodeMarker(detail.currentEpisode)
        val curIndicatesFullMovie = hasFullMovieCurrentEpisodeMarker(detail.currentEpisode)
        val tmdbType = tmdbTypeHint?.trim()?.lowercase(Locale.ROOT)

        return when {
            nonTrailerEpisodeCount > 1 -> true
            formatSaysMovie && !formatSaysSeries && (totalEpisodes == null || totalEpisodes <= 1) && !curIndicatesSeries -> false
            formatSaysSeries && !formatSaysMovie -> true
            (totalEpisodes ?: 0) > 1 -> true
            curIndicatesSeries -> true
            (totalEpisodes == 1 || nonTrailerEpisodeCount == 1) && curIndicatesFullMovie -> false
            totalEpisodes == 1 -> false
            tmdbType == "movie" -> false
            tmdbType == "tv" -> true
            else -> false
        }
    }

    internal fun isSeriesFromDetail(
        detail: FilmDetail,
        formats: List<String>,
        totalEpisodes: Int?,
        mappedEpisodes: List<MappedEpisodeEntry>,
        catalogPath: String? = null,
        tmdbTypeHint: String? = null,
    ): Boolean {
        val nonTrailerEpisodeCount = mappedEpisodes.count { !isPureTrailerItem(it.rawName, it.rawSlug) }
        return isSeriesFromCounts(
            detail = detail,
            formats = formats,
            totalEpisodes = totalEpisodes,
            nonTrailerEpisodeCount = nonTrailerEpisodeCount,
            catalogPath = catalogPath,
            tmdbTypeHint = tmdbTypeHint,
        )
    }

    internal fun isSeriesFromListItem(
        item: FilmItem,
        catalogPath: String? = null,
        tmdbTypeHint: String? = null,
    ): Boolean {
        val catalogIsMovie = catalogPath?.contains("phim-le", ignoreCase = true) == true
        val catalogIsSeries = catalogPath?.contains("phim-bo", ignoreCase = true) == true ||
            catalogPath?.contains("tv-shows", ignoreCase = true) == true
        return isSeriesFromListItemFlags(item, catalogIsMovie, catalogIsSeries, tmdbTypeHint)
    }

    private fun isSeriesFromListItemFlags(
        item: FilmItem,
        catalogIsMovie: Boolean,
        catalogIsSeries: Boolean,
        tmdbTypeHint: String? = null,
    ): Boolean {
        return isSeriesFromListItemWithFoldedCur(
            item = item,
            foldedCur = foldVietnameseAscii(item.currentEpisode),
            catalogIsMovie = catalogIsMovie,
            catalogIsSeries = catalogIsSeries,
            tmdbTypeHint = tmdbTypeHint,
        )
    }

    internal fun isSeriesFromListItemWithFoldedCur(
        item: FilmItem,
        foldedCur: String,
        catalogIsMovie: Boolean,
        catalogIsSeries: Boolean,
        tmdbTypeHint: String? = null,
    ): Boolean {
        val totalEps = parsePositiveInt(item.totalEpisodes)
        val curIndicatesSeries = hasSeriesCurrentEpisodeMarkerFolded(foldedCur)
        val curIndicatesFullMovie = hasFullMovieCurrentEpisodeMarkerFolded(foldedCur, curIndicatesSeries)
        val tmdbType = tmdbTypeHint?.trim()?.lowercase(Locale.ROOT)

        return when {
            catalogIsMovie && (totalEps == null || totalEps <= 1) && !curIndicatesSeries -> false
            totalEps == 1 && curIndicatesFullMovie && tmdbType == "movie" -> false
            catalogIsSeries -> true
            (totalEps ?: 0) > 1 -> true
            curIndicatesSeries -> true
            totalEps == 1 && curIndicatesFullMovie -> false
            totalEps == 1 -> false
            tmdbType == "movie" -> false
            tmdbType == "tv" -> true
            else -> false
        }
    }

    internal fun extractGenreTagsOnly(genres: List<String>): List<String> {
        if (genres.isEmpty()) return emptyList()
        return buildList {
            for (raw in genres) {
                val clean = raw.trim().replace(WHITESPACE_REGEX, " ")
                if (clean.isBlank()) continue
                val folded = foldVietnameseAscii(clean)
                if (folded in NON_GENRE_TAGS) continue
                if (classifyServerKind(clean) != AudioServerKind.OTHER) continue
                if (none { it.equals(clean, ignoreCase = true) }) {
                    add(clean)
                }
            }
        }
    }

    fun preparseDetail(
        detail: FilmDetail,
        catalogPath: String? = null,
        tmdbTypeHint: String? = null,
    ): PreparsedDetail {
        val formats = detail.formats
        val genres = detail.genres
        val countries = detail.countries
        val totalEpisodes = parsePositiveInt(detail.totalEpisodes)
        val servers = detail.episodes
        if (servers.isNullOrEmpty()) {
            val isSeriesEmpty = isSeriesFromCounts(
                detail = detail,
                formats = formats,
                totalEpisodes = totalEpisodes,
                nonTrailerEpisodeCount = 0,
                catalogPath = catalogPath,
                tmdbTypeHint = tmdbTypeHint,
            )
            return PreparsedDetail(
                formats = formats,
                genres = genres,
                countries = countries,
                totalEpisodes = totalEpisodes,
                distinctEpisodeCount = 0,
                distinctNonTrailerEpisodeCount = 0,
                isSeries = isSeriesEmpty,
                serverSeasons = emptyList(),
                minEpisodeNumber = 1,
                maxEpisodeNumber = 0,
                hasSourceEpisodeTitles = false,
            )
        }

        data class RawPreSeason(
            val originalIndex: Int,
            val rawServerName: String,
            val displayName: String,
            val kind: AudioServerKind,
            val entries: ArrayList<ServerEpisodeEntry>,
            val trailerFlags: BooleanArray,
        )

        // Single-pass scan over all servers & episode items: normalizes URLs, specs, trailer flags,
        // and distinct canonical episode counts in one pass instead of scanning episodes 3 separate times.
        val allKeys = HashSet<String>()
        val nonTrailerKeys = HashSet<String>()
        val seenInServer = HashSet<String>()
        val rawPreSeasons = ArrayList<RawPreSeason>(servers.size)

        for ((serverIdx, server) in servers.withIndex()) {
            val items = server.items
            if (items.isNullOrEmpty()) continue

            val rawServerName = server.serverName?.trim().orEmpty()
            val displayName = normalizeServerDisplayName(rawServerName)
            val kind = classifyServerKind(rawServerName)

            val entries = ArrayList<ServerEpisodeEntry>(items.size)
            var trailerFlags = BooleanArray(items.size)
            var hasAnyTrailer = false
            seenInServer.clear()

            for ((itemIdx, ep) in items.withIndex()) {
                val embed = normalizeHttpUrl(ep.embed)
                val m3u8 = normalizeHttpUrl(ep.m3u8)
                if (embed == null && m3u8 == null) continue

                val rawName = ep.episodeName?.trim()?.takeIf { it.isNotBlank() }
                    ?: ep.episodeSlug?.trim()?.takeIf { it.isNotBlank() }
                    ?: "${itemIdx + 1}"
                val rawSlug = ep.episodeSlug?.trim()?.takeIf { it.isNotBlank() }
                    ?: normalizeSlugFallback(rawName, itemIdx)
                val spec = normalizeEpisodeSpec(rawName, rawSlug, itemIdx)

                val numericOrder = if (spec.episodeNumber != null && spec.cloudstreamName == null) {
                    spec.sortWeight
                } else {
                    parseEpisodeNumericValue(rawName, rawSlug)
                }
                val baseKey = buildCanonicalEpisodeKey(rawName, rawSlug, numericOrder)
                val finalKey = if (seenInServer.add(baseKey)) {
                    baseKey
                } else {
                    "$baseKey#${rawSlug.lowercase(Locale.ROOT)}#$itemIdx"
                }
                allKeys.add(finalKey)

                // Items with a resolved positive episodeNumber can never match PURE_TRAILER_REGEX
                val isTrailer = spec.episodeNumber == null && isPureTrailerItem(rawName, rawSlug)
                if (!isTrailer) {
                    nonTrailerKeys.add(finalKey)
                } else {
                    hasAnyTrailer = true
                }

                val entryPos = entries.size
                if (entryPos >= trailerFlags.size) {
                    trailerFlags = trailerFlags.copyOf(maxOf(trailerFlags.size * 2, entryPos + 1))
                }
                trailerFlags[entryPos] = isTrailer

                entries.add(
                    ServerEpisodeEntry(
                        rawName = rawName,
                        rawSlug = rawSlug,
                        spec = spec,
                        firstSeenIndex = itemIdx,
                        source = FilmServerSource(
                            serverName = displayName,
                            episodeName = spec.canonicalLabel,
                            episodeSlug = rawSlug,
                            embed = embed,
                            m3u8 = m3u8,
                        ),
                    )
                )
            }

            if (entries.isNotEmpty()) {
                rawPreSeasons.add(
                    RawPreSeason(
                        originalIndex = serverIdx,
                        rawServerName = rawServerName,
                        displayName = displayName,
                        kind = kind,
                        entries = entries,
                        trailerFlags = if (hasAnyTrailer) trailerFlags else EMPTY_BOOLEAN_ARRAY,
                    )
                )
            }
        }

        val distinctEpisodeCount = allKeys.size
        val distinctNonTrailerCount = nonTrailerKeys.size
        val isSeries = isSeriesFromCounts(
            detail = detail,
            formats = formats,
            totalEpisodes = totalEpisodes,
            nonTrailerEpisodeCount = distinctNonTrailerCount,
            catalogPath = catalogPath,
            tmdbTypeHint = tmdbTypeHint,
        )

        var minEp = Int.MAX_VALUE
        var maxEp = 0
        var hasSourceEpisodeTitles = false
        val serverSeasons: List<ServerSeasonSection> = if (rawPreSeasons.isEmpty()) {
            emptyList()
        } else {
            if (rawPreSeasons.size > 1) {
                rawPreSeasons.sortWith(
                    compareBy<RawPreSeason> { it.kind.priority }
                        .thenBy { it.originalIndex }
                )
            }
            val preferNonTrailer = !isSeries
            val built = ArrayList<ServerSeasonSection>(rawPreSeasons.size)
            for ((idx, pre) in rawPreSeasons.withIndex()) {
                val filtered: List<ServerEpisodeEntry> = if (preferNonTrailer && pre.trailerFlags.isNotEmpty()) {
                    val nonTrailers = ArrayList<ServerEpisodeEntry>(pre.entries.size)
                    for (i in 0 until pre.entries.size) {
                        if (!pre.trailerFlags[i]) nonTrailers.add(pre.entries[i])
                    }
                    nonTrailers.ifEmpty { pre.entries }
                } else {
                    pre.entries
                }
                val sorted = sortServerEpisodesIfNeeded(filtered)
                for (ep in sorted) {
                    val n = ep.spec.episodeNumber
                    if (n != null && n > 0) {
                        if (n < minEp) minEp = n
                        if (n > maxEp) maxEp = n
                        val csName = ep.spec.cloudstreamName
                        if (!csName.isNullOrBlank() &&
                            !csName.equals("Full", ignoreCase = true) &&
                            !SPLIT_PART_DISPLAY_REGEX.matches(csName)
                        ) {
                            hasSourceEpisodeTitles = true
                        }
                    }
                }
                built.add(
                    ServerSeasonSection(
                        seasonNumber = idx + 1,
                        displayName = pre.displayName,
                        rawServerName = pre.rawServerName,
                        kind = pre.kind,
                        episodes = sorted,
                    )
                )
            }
            built
        }

        return PreparsedDetail(
            formats = formats,
            genres = genres,
            countries = countries,
            totalEpisodes = totalEpisodes,
            distinctEpisodeCount = distinctEpisodeCount,
            distinctNonTrailerEpisodeCount = distinctNonTrailerCount,
            isSeries = isSeries,
            serverSeasons = serverSeasons,
            minEpisodeNumber = if (minEp == Int.MAX_VALUE) 1 else minEp,
            maxEpisodeNumber = maxEp,
            hasSourceEpisodeTitles = hasSourceEpisodeTitles,
        )
    }

    private val EMPTY_BOOLEAN_ARRAY = BooleanArray(0)

    private fun sortServerEpisodesIfNeeded(entries: List<ServerEpisodeEntry>): List<ServerEpisodeEntry> {
        val size = entries.size
        if (size <= 1) return entries
        var alreadySorted = true
        var prevWeight = entries[0].spec.sortWeight
        for (i in 1 until size) {
            val w = entries[i].spec.sortWeight
            // firstSeenIndex is strictly increasing (0, 1, ...), so prevWeight <= w preserves stable tie-break
            if (w < prevWeight) {
                alreadySorted = false
                break
            }
            prevWeight = w
        }
        if (alreadySorted) return entries
        return entries.sortedWith(
            compareBy<ServerEpisodeEntry> { it.spec.sortWeight }
                .thenBy { it.firstSeenIndex }
        )
    }

    fun detectIsSeries(
        detail: FilmDetail,
        catalogPath: String? = null,
        tmdbTypeHint: String? = null,
    ): Boolean {
        val totalEpisodes = parsePositiveInt(detail.totalEpisodes)
        val (_, nonTrailerCount) = countDistinctEpisodesFast(detail.episodes, stopNonTrailerAfter = 1)
        return isSeriesFromCounts(
            detail = detail,
            formats = detail.formats,
            totalEpisodes = totalEpisodes,
            nonTrailerEpisodeCount = nonTrailerCount,
            catalogPath = catalogPath,
            tmdbTypeHint = tmdbTypeHint,
        )
    }

    fun needsLatinScriptFallback(text: String?): Boolean {
        if (text == null) return false
        val len = text.length
        if (len == 0) return false

        // Fast O(N) zero-allocation scan: any string composed purely of ASCII + precomposed Latin/Vietnamese
        // ranges (without CJK/Hangul/Kana/Cyrillic/Thai/Greek/etc.) never needs Latin script fallback.
        var hasHighNonLatin = false
        for (i in 0 until len) {
            val c = text[i]
            val code = c.code
            if (code < 0x80 || code in 0x00C0..0x024F || code in 0x1E00..0x1EFF) {
                continue
            }
            if (!c.isWhitespace()) {
                hasHighNonLatin = true
                break
            }
        }
        if (!hasHighNonLatin) return false

        val s = text.trim()
        if (s.isEmpty() || !ANY_LETTER_REGEX.containsMatchIn(s)) return false
        return CJK_KANA_HANGUL_REGEX.containsMatchIn(s) || !LATIN_LETTER_REGEX.containsMatchIn(s)
    }

    fun cleanCharacterRoleName(raw: String?): String? {
        val text = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val cleaned = VOICE_ROLE_SUFFIX_REGEX.replace(text, "")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
            .trim('/', '-', '–', ':')
            .trim()
        return cleaned.takeIf {
            it.isNotBlank() &&
                !it.equals("TBA", ignoreCase = true) &&
                !it.equals("N/A", ignoreCase = true) &&
                !it.equals("Unknown", ignoreCase = true)
        }
    }

    /**
     * Normalizes raw Nguồn C server names by removing redundant index markers (`#1`, `#2`, bare index numbers)
     * while preserving platform/provider suffixes (`(FPTPlay)`, `(VieON)`, `(TV360)`, `- Netflix`, etc.).
     */
    fun normalizeServerDisplayName(rawServerName: String?): String {
        var s = Normalizer.normalize(rawServerName?.trim().orEmpty(), Normalizer.Form.NFC)
        if (s.isEmpty()) return "Máy chủ"

        s = SERVER_HASH_TOKEN_REGEX.replace(s, " ")
        s = SERVER_EMPTY_PARENS_REGEX.replace(s, " ")
        s = s.replace(WHITESPACE_REGEX, " ").trim()

        if (SERVER_ONLY_GENERIC_REGEX.matches(s)) return "Máy chủ"
        val withoutGenericPrefix = SERVER_LEADING_GENERIC_REGEX.replace(s, "").trim()
        if (withoutGenericPrefix.isNotEmpty()) {
            s = withoutGenericPrefix
        }
        s = s.trim { it in charArrayOf(' ', '-', '–', '—', ':', '|', '/', ',') }
        if (s.isEmpty() || SERVER_ONLY_GENERIC_REGEX.matches(s)) return "Máy chủ"

        SERVER_BASE_PREFIX_REGEX.matchEntire(s)?.let { m ->
            val foldedBase = foldVietnameseAscii(m.groupValues[1]).replace(WHITESPACE_REGEX, " ")
            val canonicalBase = when {
                foldedBase.startsWith("long") -> "Lồng Tiếng"
                foldedBase.startsWith("thuyet") -> "Thuyết Minh"
                else -> "Phụ Đề"
            }
            val rawSuffix = m.groupValues[2].replace(WHITESPACE_REGEX, " ").trim()
            val strippedSuffixIndex = rawSuffix.trim { it in charArrayOf(' ', '-', '–', '—', ':', '|', '/') }
            if (strippedSuffixIndex.isEmpty() || PURE_DIGITS_REGEX.matches(strippedSuffixIndex)) {
                return canonicalBase
            }
            return if (rawSuffix.startsWith("-") || rawSuffix.startsWith("–") || rawSuffix.startsWith(":")) {
                "$canonicalBase - $strippedSuffixIndex"
            } else {
                "$canonicalBase $rawSuffix"
            }
        }

        return s
    }

    /**
     * Normalizes all raw episode naming variations across servers (`"1"`, `"01"`, `"Tập 1"`, `"Tập 01"`,
     * `"Tap 1"`, `"EP 01"`, `"Episode 1"`, `"12 End"`, `"Tập 12 (Cuối)"`, `"FULL"`, `"OVA 01"`, `"1.5"`, etc.)
     * into one single deterministic standard:
     * - Standard integer episodes set `episodeNumber = N` and `cloudstreamName = null` so Cloudstream's
     *   native `EpisodeAdapter` renders uniform `"Tập 1"`, `"Tập 2"`, ..., `"Tập N"` without `"1. Tập 1"` duplication.
     * - Full/special/fractional/split-part episodes use clean, zero-padded-stripped canonical labels.
     */
    fun normalizeEpisodeSpec(
        rawName: String,
        rawSlug: String,
        fallbackIndex: Int = 0,
    ): NormalizedEpisodeSpec {
        tryFastStandardIntEpisodeSpec(rawName, rawSlug)?.let { return it }

        val cleanName = collapseWhitespaceNfc(rawName)
        val cleanSlug = rawSlug.trim()
        val foldedName = foldVietnameseAscii(cleanName)
        val foldedSlug = foldVietnameseAscii(cleanSlug)

        // 1. Full movie / full single-part episode
        if (FULL_EPISODE_REGEX.matches(foldedName) || foldedSlug == "full" || foldedSlug == "tap-full") {
            return NormalizedEpisodeSpec(
                episodeNumber = 1,
                cloudstreamName = "Full",
                canonicalLabel = "Full",
                sortWeight = 1.0,
            )
        }

        // 2. Trailer / Preview / Teaser
        TRAILER_EPISODE_REGEX.matchEntire(foldedName)?.let { m ->
            val n = m.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
            val label = if (n != null) "Trailer $n" else "Trailer"
            return NormalizedEpisodeSpec(
                episodeNumber = null,
                cloudstreamName = label,
                canonicalLabel = label,
                sortWeight = 900_000.0 + (n ?: fallbackIndex),
            )
        }
        if (isPureTrailerFolded(foldedName, foldedSlug)) {
            return NormalizedEpisodeSpec(
                episodeNumber = null,
                cloudstreamName = "Trailer",
                canonicalLabel = "Trailer",
                sortWeight = 900_000.0 + fallbackIndex,
            )
        }

        // 3. OVA / OAD / ONA / Special / Đặc biệt
        SPECIAL_EPISODE_REGEX.matchEntire(foldedName)?.let { m ->
            val rawType = m.groupValues[1].replace(WHITESPACE_REGEX, " ")
            val canonicalType = when (rawType) {
                "ova" -> "OVA"
                "oad" -> "OAD"
                "ona" -> "ONA"
                else -> "Đặc biệt"
            }
            val n = m.groupValues[2].toIntOrNull()?.takeIf { it > 0 }
            val tailFolded = m.groupValues[3].trim()
            val label = when {
                n != null -> "$canonicalType $n"
                tailFolded.isNotEmpty() && canonicalType != "Đặc biệt" && tailFolded == "dac biet" ->
                    "$canonicalType Đặc biệt"
                else -> canonicalType
            }
            return NormalizedEpisodeSpec(
                episodeNumber = null,
                cloudstreamName = label,
                canonicalLabel = label,
                sortWeight = 500_000.0 + (n ?: fallbackIndex),
            )
        }

        // 4. Split-part episode with part number (e.g. "Tập 05 Phần 2")
        PART_NUMBER_EPISODE_REGEX.matchEntire(cleanName)?.let { m ->
            val epNum = m.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
            val partNum = m.groupValues[2].toIntOrNull()?.takeIf { it > 0 }
            if (epNum != null && partNum != null) {
                val label = "Tập $epNum - Phần $partNum"
                return NormalizedEpisodeSpec(
                    episodeNumber = epNum,
                    cloudstreamName = "Phần $partNum",
                    canonicalLabel = label,
                    sortWeight = epNum + (partNum * 0.01),
                )
            }
        }

        // 5. Split-part episode with letter suffix (e.g. "12A", "Tập 05B", or slug "tap-12a")
        val letterMatch = PART_LETTER_EPISODE_REGEX.matchEntire(cleanName)
            ?: if (STANDARD_INT_EPISODE_REGEX.matches(cleanName)) SLUG_PART_LETTER_REGEX.matchEntire(cleanSlug) else null
        if (letterMatch != null) {
            val epNum = letterMatch.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
            val partLetter = letterMatch.groupValues[2].uppercase()
            if (epNum != null && partLetter.isNotEmpty()) {
                val offset = (partLetter[0] - 'A' + 1).coerceAtLeast(1) * 0.01
                val label = "Tập $epNum$partLetter"
                return NormalizedEpisodeSpec(
                    episodeNumber = epNum,
                    cloudstreamName = "Phần $partLetter",
                    canonicalLabel = label,
                    sortWeight = epNum + offset,
                )
            }
        }

        // 6. Fractional episode (e.g. "01.5", "Tập 12.5")
        FRACTIONAL_EPISODE_REGEX.matchEntire(cleanName)?.let { m ->
            val major = m.groupValues[1].toIntOrNull()
            val minor = m.groupValues[2]
            if (major != null && minor.isNotEmpty()) {
                val label = "Tập $major.$minor"
                val weight = "$major.$minor".toDoubleOrNull() ?: major.toDouble()
                return NormalizedEpisodeSpec(
                    episodeNumber = major.takeIf { it > 0 },
                    cloudstreamName = label,
                    canonicalLabel = label,
                    sortWeight = weight,
                )
            }
        }

        // 7. Standard integer episode ("1", "01", "Tập 1", "Tập 01", "Tap 1", "Episode 1", "12 End", "Tập 12 (Cuối)")
        STANDARD_INT_EPISODE_REGEX.matchEntire(cleanName)?.let { m ->
            val epNum = m.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
            if (epNum != null) {
                return standardEpisodeSpec(epNum)
            }
        }

        // 8. Titled episode ("Tập 03: Khởi Đầu Mới")
        TITLED_EPISODE_REGEX.matchEntire(cleanName)?.let { m ->
            val epNum = m.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
            val subtitle = m.groupValues[2].trim()
            val subtitleFolded = foldVietnameseAscii(subtitle)
            if (epNum != null) {
                val cleanedSubtitle = if (
                    subtitleFolded == "end" ||
                    subtitleFolded == "cuoi" ||
                    subtitleFolded == "tap cuoi" ||
                    subtitleFolded == "final"
                ) {
                    null
                } else {
                    normalizeExternalEpisodeTitle(subtitle, epNum)
                }
                if (cleanedSubtitle == null) {
                    return standardEpisodeSpec(epNum)
                }
                return NormalizedEpisodeSpec(
                    episodeNumber = epNum,
                    cloudstreamName = cleanedSubtitle,
                    canonicalLabel = "Tập $epNum: $cleanedSubtitle",
                    sortWeight = epNum.toDouble(),
                )
            }
        }

        // 9. Slug numeric fallback (e.g. slug = "tap-07")
        SLUG_NUMBER_REGEX.matchEntire(cleanSlug)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }?.let { epNum ->
            if (!SPECIAL_TOKEN_REGEX.containsMatchIn(cleanName)) {
                return standardEpisodeSpec(epNum)
            }
        }

        val fallbackLabel = cleanName.ifBlank { "Tập ${fallbackIndex + 1}" }
        return NormalizedEpisodeSpec(
            episodeNumber = null,
            cloudstreamName = fallbackLabel,
            canonicalLabel = fallbackLabel,
            sortWeight = 1_000_000.0 + fallbackIndex,
        )
    }

    /**
     * Zero-regex, zero-allocation fast path for the 99% standard integer episode cases
     * (`"1"`, `"01"`, `"Tập 1"`, `"Tập 01"`, `"Tap 1"`, `"EP 01"`, `"Episode 1"`).
     * Strictly preserves full precedence of `"full"`/`"tap-full"` slugs and `"tap-12a"` split-part slugs.
     */
    private fun tryFastStandardIntEpisodeSpec(
        rawName: String,
        rawSlug: String,
    ): NormalizedEpisodeSpec? {
        var nStart = 0
        val nTotal = rawName.length
        while (nStart < nTotal && rawName[nStart].isWhitespace()) nStart++
        var nEnd = nTotal
        while (nEnd > nStart && rawName[nEnd - 1].isWhitespace()) nEnd--
        val nLen = nEnd - nStart
        if (nLen <= 0) return null

        var sStart = 0
        val sTotal = rawSlug.length
        while (sStart < sTotal && rawSlug[sStart].isWhitespace()) sStart++
        var sEnd = sTotal
        while (sEnd > sStart && rawSlug[sEnd - 1].isWhitespace()) sEnd--
        val sLen = sEnd - sStart
        if (sLen == 4 && rawSlug.regionMatches(sStart, "full", 0, 4, ignoreCase = true)) return null
        if (sLen == 8 && rawSlug.regionMatches(sStart, "tap-full", 0, 8, ignoreCase = true)) return null
        if (sLen >= 2 && rawSlug[sEnd - 2] in '0'..'9') {
            val tail = rawSlug[sEnd - 1]
            if (tail in 'a'..'d' || tail in 'A'..'D') return null
        }

        var digitStart: Int
        val first = rawName[nStart]
        if (first in '0'..'9') {
            digitStart = nStart
        } else if (nLen > 4 && (
                rawName.regionMatches(nStart, "Tập ", 0, 4, ignoreCase = true) ||
                    rawName.regionMatches(nStart, "Tap ", 0, 4, ignoreCase = true)
                )
        ) {
            digitStart = nStart + 4
        } else if (nLen > 3 && rawName.regionMatches(nStart, "ep ", 0, 3, ignoreCase = true)) {
            digitStart = nStart + 3
        } else if (nLen > 8 && rawName.regionMatches(nStart, "episode ", 0, 8, ignoreCase = true)) {
            digitStart = nStart + 8
        } else {
            return null
        }

        while (digitStart < nEnd && rawName[digitStart] == ' ') digitStart++
        val digitCount = nEnd - digitStart
        if (digitCount !in 1..8) return null

        var acc = 0L
        for (i in digitStart until nEnd) {
            val d = rawName[i].code - 48
            if (d !in 0..9) return null
            acc = acc * 10L + d
        }
        if (acc <= 0L || acc > Int.MAX_VALUE) return null
        return standardEpisodeSpec(acc.toInt())
    }

    /**
     * Builds separate, unmerged selectable server sections (mapped to Cloudstream `SeasonData` tabs).
     * Ordered by priority: Lồng Tiếng -> Thuyết Minh -> Vietsub/Phụ Đề -> Other, preserving relative server order.
     */
    fun buildServerSeasons(
        servers: List<FilmEpisodeServer>?,
        preferNonTrailerForMovie: Boolean = false,
    ): List<ServerSeasonSection> {
        if (servers.isNullOrEmpty()) return emptyList()

        data class PreSeason(
            val originalIndex: Int,
            val rawServerName: String,
            val displayName: String,
            val kind: AudioServerKind,
            val episodes: List<ServerEpisodeEntry>,
        )

        val preSeasons = mutableListOf<PreSeason>()
        for ((serverIdx, server) in servers.withIndex()) {
            val rawServerName = server.serverName?.trim().orEmpty()
            val displayName = normalizeServerDisplayName(rawServerName)
            val kind = classifyServerKind(rawServerName)

            val entries = mutableListOf<ServerEpisodeEntry>()
            for ((itemIdx, ep) in server.items.orEmpty().withIndex()) {
                val embed = normalizeHttpUrl(ep.embed)
                val m3u8 = normalizeHttpUrl(ep.m3u8)
                if (embed == null && m3u8 == null) continue

                val rawName = ep.episodeName?.trim()?.takeIf { it.isNotBlank() }
                    ?: ep.episodeSlug?.trim()?.takeIf { it.isNotBlank() }
                    ?: "${itemIdx + 1}"
                val rawSlug = ep.episodeSlug?.trim()?.takeIf { it.isNotBlank() }
                    ?: normalizeSlugFallback(rawName, itemIdx)
                val spec = normalizeEpisodeSpec(rawName, rawSlug, itemIdx)

                entries.add(
                    ServerEpisodeEntry(
                        rawName = rawName,
                        rawSlug = rawSlug,
                        spec = spec,
                        firstSeenIndex = itemIdx,
                        source = FilmServerSource(
                            serverName = displayName,
                            episodeName = spec.canonicalLabel,
                            episodeSlug = rawSlug,
                            embed = embed,
                            m3u8 = m3u8,
                        ),
                    )
                )
            }

            if (entries.isEmpty()) continue

            val filteredEntries = if (preferNonTrailerForMovie) {
                entries.filterNot { isPureTrailerItem(it.rawName, it.rawSlug) }.ifEmpty { entries }
            } else {
                entries
            }

            val sortedEntries = sortServerEpisodesIfNeeded(filteredEntries)

            preSeasons.add(
                PreSeason(
                    originalIndex = serverIdx,
                    rawServerName = rawServerName,
                    displayName = displayName,
                    kind = kind,
                    episodes = sortedEntries,
                )
            )
        }

        if (preSeasons.isEmpty()) return emptyList()

        return preSeasons
            .sortedWith(
                compareBy<PreSeason> { it.kind.priority }
                    .thenBy { it.originalIndex }
            )
            .mapIndexed { idx, pre ->
                ServerSeasonSection(
                    seasonNumber = idx + 1,
                    displayName = pre.displayName,
                    rawServerName = pre.rawServerName,
                    kind = pre.kind,
                    episodes = pre.episodes,
                )
            }
    }

    /**
     * Extracts category groups safely whether `category` is a JSON Object `{"1": ...}`
     * or a JSON Array `[...]` or null.
     * Uses Android API 21-safe `while (it.hasNext())` iteration without intermediate list allocations.
     */
    fun extractCategories(categoryNode: JsonNode?): Map<String, List<String>> {
        if (categoryNode == null || categoryNode.isNull) return emptyMap()
        val result = LinkedHashMap<String, MutableList<String>>()

        fun collectEntry(entry: JsonNode?) {
            if (entry == null || !entry.isObject) return
            val groupName = entry.get("group")?.get("name")?.asText()?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return
            val listNode = entry.get("list")
            if (listNode != null && listNode.isArray) {
                val bucket = result.getOrPut(groupName) { mutableListOf() }
                val itemIter = listNode.elements()
                while (itemIter.hasNext()) {
                    val itemNode = itemIter.next()
                    val name = itemNode.get("name")?.asText()?.trim()
                    if (!name.isNullOrEmpty() && !bucket.contains(name)) {
                        bucket.add(name)
                    }
                }
            }
        }

        when {
            categoryNode.isObject -> {
                val fieldIter = categoryNode.fields()
                while (fieldIter.hasNext()) {
                    collectEntry(fieldIter.next().value)
                }
            }
            categoryNode.isArray -> {
                val elemIter = categoryNode.elements()
                while (elemIter.hasNext()) {
                    collectEntry(elemIter.next())
                }
            }
            else -> return emptyMap()
        }
        return result
    }

    fun parseShowStatus(
        currentEpisode: String?,
        totalEpisodes: Int?,
        actualEpisodeCount: Int,
    ): ShowStatus? {
        val cur = currentEpisode?.trim().orEmpty()
        val lower = cur.lowercase()
        if (lower.contains("trailer") || lower.contains("sắp chiếu") || lower.contains("sap chieu")) {
            return ShowStatus.Ongoing
        }
        if (lower.contains("hoàn tất") || lower.contains("hoan tat") || lower == "full" || lower.startsWith("full ")) {
            return ShowStatus.Completed
        }
        COMPLETED_RATIO_REGEX.find(cur)?.let { m ->
            val current = m.groupValues[1].toIntOrNull()
            val total = m.groupValues[2].toIntOrNull()
            if (current != null && total != null && total > 0) {
                return if (current >= total) ShowStatus.Completed else ShowStatus.Ongoing
            }
        }
        if (totalEpisodes != null && totalEpisodes > 1 && actualEpisodeCount > 0) {
            return if (actualEpisodeCount >= totalEpisodes && !lower.contains("tập")) {
                ShowStatus.Completed
            } else {
                ShowStatus.Ongoing
            }
        }
        if (lower.contains("tập") || lower.contains("tap")) {
            return ShowStatus.Ongoing
        }
        return null
    }

    fun hasNextPage(paginate: FilmPaginate?, requestedPage: Int, itemCount: Int): Boolean {
        if (itemCount <= 0) return false
        val safeRequested = requestedPage.coerceAtLeast(1)
        // Guard against buggy backend pages echoing current_page < requestedPage (prevents infinite load-more loops)
        val effectiveCurrent = maxOf(safeRequested, paginate?.currentPage ?: safeRequested)
        val total = paginate?.totalPage?.takeIf { it > 0 }
            ?: run {
                val totalItems = paginate?.totalItems?.takeIf { it > 0 }
                val perPage = paginate?.itemsPerPage?.takeIf { it > 0 }
                if (totalItems != null && perPage != null) {
                    (totalItems + perPage - 1) / perPage
                } else {
                    null
                }
            }
        return total != null && effectiveCurrent < total
    }

    /**
     * Single-pass mapping for catalog/search pages, hoisting per-page constants (`mainUrlClean`,
     * `posterHeaders`, `catalogIsMovie`, `catalogIsSeries`) out of the item loop without starting `LocalHlsProxy`.
     */
    fun MainAPI.mapDistinctSearchResponses(
        items: List<FilmItem>?,
        fromSearch: Boolean,
        catalogPath: String? = null,
    ): List<SearchResponse> {
        if (items.isNullOrEmpty()) return emptyList()
        val mainUrlClean = this.mainUrl.trimEnd('/')
        val posterHeaders = PosterBadgeOverlay.buildRefererHeaders(mainUrlClean)
        val catalogIsMovie = catalogPath?.contains("phim-le", ignoreCase = true) == true
        val catalogIsSeries = catalogPath?.contains("phim-bo", ignoreCase = true) == true ||
            catalogPath?.contains("tv-shows", ignoreCase = true) == true
        val result = ArrayList<SearchResponse>(items.size)

        for (item in items) {
            if (item.slug.isNullOrBlank()) continue
            toSearchResponseInternal(
                item = item,
                fromSearch = fromSearch,
                mainUrlClean = mainUrlClean,
                posterHeaders = posterHeaders,
                catalogIsMovie = catalogIsMovie,
                catalogIsSeries = catalogIsSeries,
            )?.let { result.add(it) }
        }

        return result
    }

    /**
     * Verified image orientation on phim.nguonc.com:
     * - `thumb_url` is 336x504 (2:3 vertical poster -> Cloudstream `posterUrl`)
     * - `poster_url` is 1280x720 (16:9 horizontal backdrop -> Cloudstream `backgroundPosterUrl`)
     */
    fun resolveVerticalPoster(
        thumbUrl: String?,
        posterUrl: String?,
        baseUrl: String = NguonCApi.DEFAULT_SITE_URL,
    ): String? {
        return firstValidHttpUrl(baseUrl, thumbUrl, posterUrl)
    }

    fun resolveHorizontalBackdrop(
        posterUrl: String?,
        thumbUrl: String?,
        baseUrl: String = NguonCApi.DEFAULT_SITE_URL,
    ): String? {
        return firstValidHttpUrl(baseUrl, posterUrl, thumbUrl)
    }

    private fun firstValidHttpUrl(baseUrl: String, vararg candidates: String?): String? {
        for (candidate in candidates) {
            val normalized = normalizeHttpUrl(candidate, baseUrl)
            if (normalized != null) return normalized
        }
        return null
    }

    /**
     * Maps a list/search item into a Cloudstream SearchResponse.
     */
    fun MainAPI.toSearchResponse(
        item: FilmItem,
        fromSearch: Boolean = false,
        catalogPath: String? = null,
    ): SearchResponse? {
        val mainUrlClean = this.mainUrl.trimEnd('/')
        return toSearchResponseInternal(
            item = item,
            fromSearch = fromSearch,
            mainUrlClean = mainUrlClean,
            posterHeaders = PosterBadgeOverlay.buildRefererHeaders(mainUrlClean),
            catalogIsMovie = catalogPath?.contains("phim-le", ignoreCase = true) == true,
            catalogIsSeries = catalogPath?.contains("phim-bo", ignoreCase = true) == true ||
                catalogPath?.contains("tv-shows", ignoreCase = true) == true,
        )
    }

    private fun MainAPI.toSearchResponseInternal(
        item: FilmItem,
        fromSearch: Boolean,
        mainUrlClean: String,
        posterHeaders: Map<String, String>,
        catalogIsMovie: Boolean,
        catalogIsSeries: Boolean,
    ): SearchResponse? {
        val slug = item.slug?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val primaryName = item.name?.trim()?.takeIf { it.isNotBlank() }
            ?: item.originalName?.trim()?.takeIf { it.isNotBlank() }
            ?: return null

        // Only parse/merge originalName in search mode so users searching by English/Romaji recognize the film.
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

        val itemUrl = if (mainUrlClean.isNotEmpty()) {
            "$mainUrlClean/phim/$slug"
        } else {
            fixUrlNull("/phim/$slug") ?: "${this.mainUrl}/phim/$slug"
        }
        val verticalPoster = normalizeHttpUrl(item.thumbUrl, mainUrlClean)
            ?: normalizeHttpUrl(item.posterUrl, mainUrlClean)
        val isCam = hasCamQualityFast(item.quality, item.currentEpisode)
        val foldedCur = foldVietnameseAscii(item.currentEpisode)
        val isSeries = isSeriesFromListItemWithFoldedCur(
            item = item,
            foldedCur = foldedCur,
            catalogIsMovie = catalogIsMovie,
            catalogIsSeries = catalogIsSeries,
            tmdbTypeHint = item.tmdbType,
        )

        val badgeMask = computePosterBadgeMaskFromFoldedCur(item.language, foldedCur, isCam = isCam)
        val badgedPosterUrl = verticalPoster?.let { rawUrl ->
            PosterBadgeOverlay.buildPosterUrl(rawPosterUrl = rawUrl, badgeMask = badgeMask)
        }
        val itemScore = item.score

        return if (isSeries) {
            newAnimeSearchResponse(
                name = displayTitle,
                url = itemUrl,
                type = TvType.TvSeries,
                fix = false,
            ) {
                this.posterUrl = badgedPosterUrl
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
                this.posterUrl = badgedPosterUrl
                this.posterHeaders = posterHeaders
                this.score = itemScore
            }
        }
    }

    data class MappedEpisodeEntry(
        val key: String,
        val rawName: String,
        val rawSlug: String,
        val episodeNumber: Int?,
        val sortWeight: Double,
        val firstSeenIndex: Int,
        val sources: MutableList<FilmServerSource>,
    )

    /**
     * Groups and sorts episodes across all servers (Vietsub, Thuyết minh, Lồng tiếng, backup servers)
     * without losing episode names, slugs, seasons, or server separation.
     */
    fun groupAndSortEpisodes(servers: List<FilmEpisodeServer>?): List<MappedEpisodeEntry> {
        if (servers.isNullOrEmpty()) return emptyList()

        val grouped = LinkedHashMap<String, MappedEpisodeEntry>()
        var encounterCounter = 0

        for ((serverIdx, server) in servers.withIndex()) {
            val serverName = server.serverName?.trim()?.takeIf { it.isNotBlank() }
                ?: "Server #${serverIdx + 1}"
            val seenKeysInThisServer = HashSet<String>()

            for ((itemIdx, ep) in server.items.orEmpty().withIndex()) {
                val embed = normalizeHttpUrl(ep.embed)
                val m3u8 = normalizeHttpUrl(ep.m3u8)
                if (embed == null && m3u8 == null) continue

                val rawName = ep.episodeName?.trim()?.takeIf { it.isNotBlank() }
                    ?: ep.episodeSlug?.trim()?.takeIf { it.isNotBlank() }
                    ?: "${itemIdx + 1}"
                val rawSlug = ep.episodeSlug?.trim()?.takeIf { it.isNotBlank() }
                    ?: normalizeSlugFallback(rawName, itemIdx)

                val numericOrder = parseEpisodeNumericValue(rawName, rawSlug)
                val baseKey = buildCanonicalEpisodeKey(rawName, rawSlug, numericOrder)
                // Guarantee two distinct items inside the SAME server never overwrite or merge
                val finalKey = if (seenKeysInThisServer.add(baseKey)) {
                    baseKey
                } else {
                    "$baseKey#${rawSlug.lowercase()}#$itemIdx"
                }

                val entry = grouped.getOrPut(finalKey) {
                    MappedEpisodeEntry(
                        key = finalKey,
                        rawName = rawName,
                        rawSlug = rawSlug,
                        episodeNumber = numericOrder?.toInt()?.takeIf {
                            it > 0 && numericOrder == it.toDouble()
                        },
                        sortWeight = numericOrder ?: (1_000_000.0 + encounterCounter),
                        firstSeenIndex = encounterCounter++,
                        sources = mutableListOf(),
                    )
                }

                entry.sources.add(
                    FilmServerSource(
                        serverName = serverName,
                        episodeName = rawName,
                        episodeSlug = rawSlug,
                        embed = embed,
                        m3u8 = m3u8,
                    )
                )
            }
        }

        return grouped.values
            .onEach { entry ->
                if (entry.sources.size > 1) {
                    val ordered = sortServerSourcesByPriority(entry.sources)
                    entry.sources.clear()
                    entry.sources.addAll(ordered)
                }
            }
            .sortedWith(
                compareBy<MappedEpisodeEntry> { it.sortWeight }
                    .thenBy { it.firstSeenIndex }
            )
    }

    private fun parseEpisodeNumericValue(rawName: String, rawSlug: String): Double? {
        val trimmed = rawName.trim()
        PURE_NUMBER_REGEX.matchEntire(trimmed)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let {
            return it
        }
        if (!SPECIAL_TOKEN_REGEX.containsMatchIn(trimmed) && !trimmed.equals("full", ignoreCase = true)) {
            EPISODE_NUMBER_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let {
                return it
            }
        }
        SLUG_NUMBER_REGEX.matchEntire(rawSlug.trim())?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let {
            return it
        }
        return null
    }

    private fun buildCanonicalEpisodeKey(rawName: String, rawSlug: String, numericOrder: Double?): String {
        val trimmedName = rawName.trim()
        val lowerSlug = rawSlug.trim().lowercase()

        // Only merge across servers by numeric episode when neither name nor slug carries a distinct part/special suffix
        if (numericOrder != null && !SPECIAL_TOKEN_REGEX.containsMatchIn(trimmedName)) {
            val slugHasPartSuffix = SLUG_PART_SUFFIX_REGEX.containsMatchIn(lowerSlug) ||
                lowerSlug.contains("phan-") ||
                lowerSlug.contains("part-") ||
                lowerSlug.contains("end-")
            if (!slugHasPartSuffix) {
                val formatted = if (numericOrder == numericOrder.toLong().toDouble()) {
                    numericOrder.toLong().toString()
                } else {
                    numericOrder.toString()
                }
                return "ep:$formatted"
            }
        }

        if (trimmedName.equals("full", ignoreCase = true) || lowerSlug == "tap-full" || lowerSlug == "full") {
            return "ep:full"
        }

        return "slug:$lowerSlug"
    }

    private fun normalizeSlugFallback(rawName: String, index: Int): String {
        val ascii = rawName.lowercase(Locale.ROOT).replace(NON_ALPHANUM_SLUG_REGEX, "-").trim('-')
        return ascii.ifBlank { "ep-${index + 1}" }
    }

    /**
     * Maps a full FilmDetail into MovieLoadResponse (`TvType.Movie`) or TvSeriesLoadResponse (`TvType.TvSeries`)
     * with strictly real API metadata (zero fabricated fields).
     */
    suspend fun MainAPI.toLoadResponse(
        detail: FilmDetail,
        externalMeta: ExternalMeta? = null,
        preparsed: PreparsedDetail? = null,
        tmdbId: Int? = null,
        imdbId: String? = null,
        trailerUrl: String? = null,
        fallbackScoreOutOf10: Double? = null,
        extraActors: List<ActorData>? = null,
        cleanActorNames: List<String>? = null,
        cleanDirectorNames: List<String>? = null,
    ): LoadResponse? {
        val slug = detail.slug?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val title = formatDetailTitle(detail.name, detail.originalName) ?: return null

        val canonicalUrl = fixUrlNull("/phim/$slug") ?: "${this.mainUrl}/phim/$slug"
        val verticalPoster = resolveVerticalPoster(
            detail.thumbUrl,
            detail.posterUrl,
            baseUrl = this.mainUrl,
        )
        val horizontalBackdrop = resolveHorizontalBackdrop(
            detail.posterUrl,
            detail.thumbUrl,
            baseUrl = this.mainUrl,
        )

        val state = preparsed ?: preparseDetail(detail)
        val genres = state.genres
        val totalEpisodes = state.totalEpisodes
        val isSeries = state.isSeries
        val serverSeasons = state.serverSeasons

        val yearValue = parseYear(detail.year)
        val durationMinutes = parseDurationMinutes(detail.time)
        val contentRatingValue = externalMeta?.contentRating
            ?: extractNormalizedContentRating(media = null, genres = genres)

        val tags = extractGenreTagsOnly(genres)
        val plot = cleanHtmlDescription(detail.description)
        val actorDataList = mergeActorAndDirectorData(
            externalActors = externalMeta?.actors.orEmpty(),
            extraActors = extraActors,
            castsCsv = detail.casts,
            directorCsv = detail.director,
            cleanActorNames = cleanActorNames,
            cleanDirectorNames = cleanDirectorNames,
        )
        val resolvedScore = externalMeta?.scoreOutOf10?.takeIf { it in 0.1..10.0 }
            ?: fallbackScoreOutOf10?.takeIf { it in 0.1..10.0 }
        val scoreValue = resolvedScore?.let { Score.from10(it) }
        val cleanImdbId = imdbId?.trim()?.takeIf { it.startsWith("tt", ignoreCase = true) }
        val cleanTmdbId = tmdbId?.takeIf { it > 0 }?.toString()
        val cleanTrailerUrl = normalizeHttpUrl(trailerUrl, this.mainUrl)

        // Phim lẻ (single or multi-server): always a MovieLoadResponse (TvType.Movie) carrying ALL server sources,
        // so loadLinks() emits every server (Lồng tiếng / Thuyết minh / Phụ đề) and the player can switch between them.
        if (!isSeries) {
            val totalMovieSources = serverSeasons.sumOf { it.episodes.size }
            val movieSources = ArrayList<FilmServerSource>(totalMovieSources)
            for (section in serverSeasons) {
                for (epEntry in section.episodes) {
                    movieSources.add(epEntry.source)
                }
            }
            val payloadJson = if (movieSources.isEmpty()) {
                ""
            } else {
                serializeFilmLinkPayload(
                    movieSlug = slug,
                    quality = detail.quality,
                    sources = movieSources,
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
                this.comingSoon = movieSources.isEmpty()
                this.actors = actorDataList.takeIf { it.isNotEmpty() }
                if (cleanImdbId != null) addImdbId(cleanImdbId)
                if (cleanTmdbId != null) addTMDbId(cleanTmdbId)
                if (cleanTrailerUrl != null) addTrailer(cleanTrailerUrl)
            }
        }

        // Phim bộ (TvType.TvSeries): direct RFC-8259 JSON serialization with hoisted movie prefix
        // avoids 1,000+ Jackson reflection `writeValueAsString` calls on long series.
        val fallbackEpisodePoster = externalMeta?.backdropUrl ?: horizontalBackdrop
        val totalEpEntries = serverSeasons.sumOf { it.episodes.size }
        val csEpisodes = ArrayList<Episode>(totalEpEntries)
        val episodesByNumber = externalMeta?.episodesByNumber
        val payloadBuilder = StringBuilder(320)
        payloadBuilder.append("{\"movieSlug\":")
        appendJsonQuoted(payloadBuilder, slug)
        payloadBuilder.append(",\"quality\":")
        appendJsonNullableString(payloadBuilder, detail.quality)
        payloadBuilder.append(",\"sources\":[")
        val prefixLength = payloadBuilder.length

        for (section in serverSeasons) {
            val seasonNum = section.seasonNumber
            for (epEntry in section.episodes) {
                payloadBuilder.setLength(prefixLength)
                appendFilmServerSourceJson(payloadBuilder, epEntry.source)
                payloadBuilder.append("]}")
                val payloadJson = payloadBuilder.toString()

                val epNum = epEntry.spec.episodeNumber
                val epMeta = if (epNum != null && episodesByNumber != null) episodesByNumber[epNum] else null

                csEpisodes.add(
                    newEpisode(data = payloadJson) {
                        this.name = resolveEpisodeDisplayName(
                            spec = epEntry.spec,
                            externalEpisodeName = epMeta?.name,
                            isSeries = true,
                            externalTitleAlreadyNormalized = true,
                        )
                        this.episode = epNum
                        this.season = seasonNum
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
        }

        val seasonNamesList = ArrayList<SeasonData>(serverSeasons.size)
        for (section in serverSeasons) {
            seasonNamesList.add(
                SeasonData(
                    season = section.seasonNumber,
                    name = section.displayName,
                )
            )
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
            this.showStatus = parseShowStatus(detail.currentEpisode, totalEpisodes, state.distinctEpisodeCount)
            this.comingSoon = csEpisodes.isEmpty()
            this.actors = actorDataList.takeIf { it.isNotEmpty() }
            if (cleanImdbId != null) addImdbId(cleanImdbId)
            if (cleanTmdbId != null) addTMDbId(cleanTmdbId)
            if (cleanTrailerUrl != null) addTrailer(cleanTrailerUrl)
        }
    }

    internal fun serializeFilmLinkPayload(
        movieSlug: String,
        quality: String?,
        sources: List<FilmServerSource>,
    ): String {
        val sb = StringBuilder(128 + sources.size * 180)
        sb.append("{\"movieSlug\":")
        appendJsonQuoted(sb, movieSlug)
        sb.append(",\"quality\":")
        appendJsonNullableString(sb, quality)
        sb.append(",\"sources\":[")
        for (i in sources.indices) {
            if (i > 0) sb.append(',')
            appendFilmServerSourceJson(sb, sources[i])
        }
        sb.append("]}")
        return sb.toString()
    }

    private fun appendFilmServerSourceJson(sb: StringBuilder, src: FilmServerSource) {
        sb.append("{\"serverName\":")
        appendJsonQuoted(sb, src.serverName)
        sb.append(",\"episodeName\":")
        appendJsonQuoted(sb, src.episodeName)
        sb.append(",\"episodeSlug\":")
        appendJsonQuoted(sb, src.episodeSlug)
        sb.append(",\"embed\":")
        appendJsonNullableString(sb, src.embed)
        sb.append(",\"m3u8\":")
        appendJsonNullableString(sb, src.m3u8)
        sb.append('}')
    }

    fun appendJsonNullableString(sb: StringBuilder, value: String?) {
        if (value == null) {
            sb.append("null")
        } else {
            appendJsonQuoted(sb, value)
        }
    }

    fun appendJsonQuoted(sb: StringBuilder, value: String) {
        sb.append('"')
        var lastCopied = 0
        val len = value.length
        for (i in 0 until len) {
            val c = value[i]
            val esc: String? = when {
                c == '"' -> "\\\""
                c == '\\' -> "\\\\"
                c == '\b' -> "\\b"
                c == '\u000C' -> "\\f"
                c == '\n' -> "\\n"
                c == '\r' -> "\\r"
                c == '\t' -> "\\t"
                c.code < 0x20 -> null
                else -> continue
            }
            if (i > lastCopied) {
                sb.append(value, lastCopied, i)
            }
            if (esc != null) {
                sb.append(esc)
            } else {
                val code = c.code
                sb.append("\\u00")
                sb.append(HEX_CHARS[(code ushr 4) and 0xF])
                sb.append(HEX_CHARS[code and 0xF])
            }
            lastCopied = i + 1
        }
        if (lastCopied < len) {
            sb.append(value, lastCopied, len)
        }
        sb.append('"')
    }

    internal fun mergeActorAndDirectorData(
        externalActors: List<ActorData>,
        extraActors: List<ActorData>? = null,
        castsCsv: String? = null,
        directorCsv: String? = null,
        cleanActorNames: List<String>? = null,
        cleanDirectorNames: List<String>? = null,
    ): List<ActorData> {
        val maxActors = NguonCApi.MAX_CAST_MEMBERS
        if (externalActors.isNotEmpty()) {
            if (externalActors.size >= maxActors) {
                return if (externalActors.size == maxActors) externalActors else externalActors.take(maxActors)
            }
            val directors = cleanDirectorNames ?: splitPeople(directorCsv)
            if (directors.isEmpty()) {
                return externalActors
            }
            val seen = HashSet<String>(externalActors.size * 2 + directors.size)
            for (a in externalActors) {
                seen.add(a.actor.name.lowercase(Locale.ROOT))
            }
            val merged = ArrayList<ActorData>(minOf(maxActors, externalActors.size + directors.size))
            merged.addAll(externalActors)
            for (d in directors) {
                if (merged.size >= maxActors) break
                if (seen.add(d.lowercase(Locale.ROOT))) {
                    merged.add(ActorData(actor = Actor(d), roleString = "Đạo diễn"))
                }
            }
            return merged
        }

        if (!extraActors.isNullOrEmpty()) {
            return if (extraActors.size <= maxActors) extraActors else extraActors.take(maxActors)
        }

        if (!cleanActorNames.isNullOrEmpty() || !cleanDirectorNames.isNullOrEmpty()) {
            return buildActorDataFromCleanNames(
                cleanActors = cleanActorNames.orEmpty(),
                cleanDirectors = cleanDirectorNames.orEmpty(),
            )
        }

        val directors = splitPeople(directorCsv)
        val casts = splitPeople(castsCsv)
        if (directors.isEmpty() && casts.isEmpty()) return emptyList()
        return buildActorDataFromCleanNames(casts, directors)
    }

    /**
     * Converts already-cleaned & deduplicated actor/director name lists directly to [ActorData]
     * in a single bounded pass (`<= MAX_CAST_MEMBERS`) with zero CSV splitting.
     */
    internal fun buildActorDataFromCleanNames(
        cleanActors: List<String>,
        cleanDirectors: List<String>,
    ): List<ActorData> {
        if (cleanActors.isEmpty() && cleanDirectors.isEmpty()) return emptyList()
        val maxActors = NguonCApi.MAX_CAST_MEMBERS
        val out = ArrayList<ActorData>(minOf(maxActors, cleanDirectors.size + cleanActors.size))
        for (d in cleanDirectors) {
            if (out.size >= maxActors) break
            out.add(ActorData(actor = Actor(d), roleString = "Đạo diễn"))
        }
        for (a in cleanActors) {
            if (out.size >= maxActors) break
            out.add(ActorData(actor = Actor(a)))
        }
        return out
    }

    private fun splitPeople(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',', ';', '/')
            .map { it.trim() }
            .filter {
                it.isNotBlank() &&
                    !it.equals("Đang cập nhật", ignoreCase = true) &&
                    !it.equals("N/A", ignoreCase = true) &&
                    !it.equals("null", ignoreCase = true)
            }
    }
}
