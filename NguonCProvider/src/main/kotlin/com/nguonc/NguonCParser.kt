package com.nguonc

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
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
        val episodeCount: Int? = null,
    ) {
        val displayText: String
            get() = if (episodeCount != null && episodeCount > 0) "$label $episodeCount" else label
    }

    data class EpisodeMeta(
        val name: String? = null,
        val posterUrl: String? = null,
        val description: String? = null,
        val scoreOutOf10: Double? = null,
        val airDateEpochMs: Long? = null,
        val runTimeMinutes: Int? = null,
    )

    data class ExternalMeta(
        val actors: List<ActorData> = emptyList(),
        val scoreOutOf10: Double? = null,
        val contentRating: String? = null,
        val durationMinutes: Int? = null,
        val backdropUrl: String? = null,
        val episodesByNumber: Map<Int, EpisodeMeta> = emptyMap(),
        val movieEpisodeMeta: EpisodeMeta? = null,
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
        val source: NguonCServerSource,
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
     * [NguonCApi.fetchExternalMeta], and [toLoadResponse] so categories, episode counts,
     * series classification, and normalized server episode specs are never recomputed.
     */
    data class PreparsedDetail(
        val categories: Map<String, List<String>>,
        val formats: List<String>,
        val genres: List<String>,
        val countries: List<String>,
        val categoryYears: List<String>,
        val totalEpisodes: Int?,
        val distinctEpisodeCount: Int,
        val distinctNonTrailerEpisodeCount: Int,
        val isSeries: Boolean,
        val serverSeasons: List<ServerSeasonSection>,
        val minEpisodeNumber: Int,
        val maxEpisodeNumber: Int,
    )

    fun parseListResponse(json: String?): NguonCListResponse? {
        if (json.isNullOrBlank()) return null
        return try {
            val parsed = mapper.readValue<NguonCListResponse>(json)
            if (parsed.status.equals("error", ignoreCase = true)) null else parsed
        } catch (e: Exception) {
            logError(e)
            null
        }
    }

    fun parseDetailResponse(json: String?): NguonCDetailResponse? {
        if (json.isNullOrBlank()) return null
        return try {
            val parsed = mapper.readValue<NguonCDetailResponse>(json)
            if (parsed.status.equals("error", ignoreCase = true) || parsed.movie == null) null else parsed
        } catch (e: Exception) {
            logError(e)
            null
        }
    }

    fun toJson(value: Any): String = value.appToJson()

    fun parseLinkPayload(data: String?): NguonCLinkPayload? {
        if (data.isNullOrBlank()) return null
        val trimmed = data.trim()
        if (trimmed.startsWith("{")) {
            runCatching { return mapper.readValue<NguonCLinkPayload>(trimmed) }
        }
        if (trimmed.startsWith("[")) {
            runCatching {
                val sources = mapper.readValue<List<NguonCServerSource>>(trimmed)
                return NguonCLinkPayload(movieSlug = "", sources = sources)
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
        if (raw is Number) {
            val v = raw.toInt()
            return v.takeIf { it in 1900..2100 }
        }
        val str = raw.toString().trim()
        if (str.isEmpty()) return null
        str.toIntOrNull()?.takeIf { it in 1900..2100 }?.let { return it }
        return YEAR_REGEX.find(str)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    fun parsePositiveInt(raw: Any?): Int? {
        if (raw == null) return null
        if (raw is Number) return raw.toInt().takeIf { it > 0 }
        val digits = DIGITS_REGEX.find(raw.toString())?.value?.toIntOrNull()
        return digits?.takeIf { it > 0 }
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
     * Resolves clean standardized duration (in minutes) combining Nguồn C's `time` and TMDB's runtime:
     * - Falls back to TMDB runtime/episode_run_time when Nguồn C `time` is null, "0 phút", or "Đang cập nhật".
     * - Corrects TV series entries where Nguồn C stored total season duration (> 180 min) instead of per-episode duration.
     */
    fun resolveNormalizedDurationMinutes(
        rawTime: String?,
        tmdbDurationMinutes: Int?,
        isSeries: Boolean,
    ): Int? {
        val parsedNguonC = parseDurationMinutes(rawTime)
        val validTmdb = tmdbDurationMinutes?.takeIf { it in 1..600 }
        if (parsedNguonC == null) return validTmdb
        if (isSeries && parsedNguonC > 180 && validTmdb != null && validTmdb in 5..150) {
            return validTmdb
        }
        return parsedNguonC
    }

    /**
     * Parses ISO-8601 date prefix ("yyyy-MM-dd") into UTC noon epoch milliseconds so local timezone
     * offsets never shift the displayed calendar day backward or forward.
     */
    fun parseIsoDateToEpochMs(rawDate: String?): Long? {
        val text = rawDate?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val m = ISO_DATE_REGEX.find(text) ?: return null
        val year = m.groupValues[1].toIntOrNull() ?: return null
        val month = m.groupValues[2].toIntOrNull() ?: return null
        val day = m.groupValues[3].toIntOrNull() ?: return null
        if (year !in 1900..2100 || month !in 1..12 || day !in 1..31) return null
        val cal = java.util.Calendar.getInstance(UTC_TIME_ZONE).apply {
            isLenient = false
            clear()
            set(year, month - 1, day, 12, 0, 0)
        }
        return try {
            cal.timeInMillis
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Returns true when Nguồn C metadata explicitly specifies a season number (`tmdb.season`,
     * title `"Phần 2"` / `"Mùa 2"` / `"Season 2"`, or slug `"-phan-2"`).
     */
    fun hasExplicitSeasonMarker(detail: NguonCMovieDetail): Boolean {
        if (detail.tmdb?.season?.takeIf { it > 0 } != null) return true
        for (candidate in listOfNotNull(detail.name, detail.originalName)) {
            if (TITLE_SEASON_REGEX.containsMatchIn(candidate)) return true
        }
        if (detail.slug?.let { SLUG_SEASON_REGEX.containsMatchIn(it) } == true) return true
        return false
    }

    /**
     * Infers target TMDB season number when `detail.tmdb.season` is absent (e.g. "Phần 2", "Mùa 2", "-phan-2").
     */
    fun inferTargetSeasonNumber(detail: NguonCMovieDetail): Int {
        detail.tmdb?.season?.takeIf { it > 0 }?.let { return it }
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
        var cleaned = Normalizer.normalize(rawTitle?.trim().orEmpty(), Normalizer.Form.NFC)
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        if (cleaned.isEmpty()) return null

        EXTERNAL_EP_LEADING_LABEL_REGEX.matchEntire(cleaned)?.let { m ->
            val prefixEp = m.groupValues[1].toIntOrNull()
            val remainder = m.groupValues[2].trim()
            if (remainder.isNotEmpty() && (episodeNumber == null || prefixEp == null || prefixEp == episodeNumber)) {
                cleaned = remainder
            }
        }

        if (episodeNumber != null) {
            EXTERNAL_EP_LEADING_NUM_DOT_REGEX.matchEntire(cleaned)?.let { m ->
                val prefixEp = m.groupValues[1].toIntOrNull()
                val remainder = m.groupValues[2].trim()
                if (prefixEp == episodeNumber && remainder.isNotEmpty()) {
                    cleaned = remainder
                }
            }
        }

        val folded = foldVietnameseAscii(cleaned)
        if (folded.isEmpty() || folded in EXTERNAL_PLACEHOLDER_TITLES) return null

        if (EXTERNAL_GENERIC_BARE_NUM_REGEX.matches(cleaned) ||
            EXTERNAL_GENERIC_SXXEXX_REGEX.matches(folded) ||
            EXTERNAL_GENERIC_LATIN_EP_REGEX.matches(cleaned) ||
            EXTERNAL_GENERIC_LATIN_EP_REGEX.matches(folded) ||
            EXTERNAL_GENERIC_CJK_EP_REGEX.matches(cleaned) ||
            EXTERNAL_GENERIC_KATAKANA_EP_REGEX.matches(cleaned) ||
            EXTERNAL_GENERIC_KOREAN_EP_REGEX.matches(cleaned) ||
            EXTERNAL_GENERIC_THAI_EP_REGEX.matches(cleaned)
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
    ): String? {
        val cleanExternal = if (isSeries) {
            normalizeExternalEpisodeTitle(externalEpisodeName, spec.episodeNumber)
        } else {
            null
        }
        val baseName = spec.cloudstreamName
        return when {
            baseName == null -> cleanExternal
            cleanExternal != null && SPLIT_PART_DISPLAY_REGEX.matches(baseName) -> "$cleanExternal ($baseName)"
            else -> baseName
        }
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

    /**
     * Only return a SearchQuality when the film is a CAM / theater-rip release.
     * Standard qualities (HD, FHD, 4K, WebDL, BluRay, SD) return null so no quality badge is shown on the poster.
     */
    fun parseSearchQuality(quality: String?, currentEpisode: String? = null): SearchQuality? {
        val combined = listOfNotNull(quality, currentEpisode).joinToString(" ").trim()
        if (combined.isBlank()) return null
        return when {
            HDCAM_REGEX.containsMatchIn(combined) -> SearchQuality.HdCam
            CAMRIP_REGEX.containsMatchIn(combined) -> SearchQuality.CamRip
            CAM_REGEX.containsMatchIn(combined) -> SearchQuality.Cam
            else -> null
        }
    }

    fun foldVietnameseAscii(input: String?): String {
        val raw = input?.trim()?.takeIf { it.isNotEmpty() } ?: return ""
        var isPureAscii = true
        for (i in 0 until raw.length) {
            if (raw[i].code >= 0x80) {
                isPureAscii = false
                break
            }
        }
        if (isPureAscii) {
            return raw.lowercase(Locale.ROOT)
        }
        val decomposed = Normalizer.normalize(raw, Normalizer.Form.NFD)
        return DIACRITICS_REGEX.replace(decomposed, "")
            .replace('đ', 'd')
            .replace('Đ', 'D')
            .lowercase(Locale.ROOT)
    }

    fun classifyServerKind(serverOrLangName: String?): AudioServerKind {
        val folded = foldVietnameseAscii(serverOrLangName)
        if (folded.isEmpty()) return AudioServerKind.OTHER
        return when {
            folded.contains("long tieng") || folded.contains("longtieng") || DUB_TOKEN_REGEX.containsMatchIn(folded) ->
                AudioServerKind.LONG_TIENG
            folded.contains("thuyet minh") || folded.contains("thuyetminh") || folded.contains("voiceover") ->
                AudioServerKind.THUYET_MINH
            folded.contains("vietsub") || folded.contains("viet sub") || folded.contains("phu de") ||
                folded.contains("phude") || SUB_TOKEN_REGEX.containsMatchIn(folded) ->
                AudioServerKind.PHU_DE
            else -> AudioServerKind.OTHER
        }
    }

    fun sortServerSourcesByPriority(sources: List<NguonCServerSource>): List<NguonCServerSource> {
        if (sources.size <= 1) return sources
        return sources.withIndex()
            .sortedWith(
                compareBy<IndexedValue<NguonCServerSource>> { classifyServerKind(it.value.serverName).priority }
                    .thenBy { it.index }
            )
            .map { it.value }
    }

    private fun isPureTrailerItem(name: String?, slug: String?): Boolean {
        val foldedName = foldVietnameseAscii(name)
        val foldedSlug = foldVietnameseAscii(slug)
        if (foldedName.isEmpty() && foldedSlug.isEmpty()) return false
        val nameIsTrailer = foldedName.isEmpty() || PURE_TRAILER_REGEX.matches(foldedName)
        val slugIsTrailer = foldedSlug.isEmpty() || PURE_TRAILER_REGEX.matches(foldedSlug)
        return nameIsTrailer && slugIsTrailer
    }

    private fun resolveCanonicalAudioBadgeKind(
        rawServerName: String?,
        fallbackLanguage: String?,
    ): AudioServerKind {
        val direct = classifyServerKind(rawServerName)
        if (direct == AudioServerKind.LONG_TIENG ||
            direct == AudioServerKind.THUYET_MINH ||
            direct == AudioServerKind.PHU_DE
        ) {
            return direct
        }
        val fromLang = classifyServerKind(fallbackLanguage)
        return if (fromLang == AudioServerKind.LONG_TIENG ||
            fromLang == AudioServerKind.THUYET_MINH ||
            fromLang == AudioServerKind.PHU_DE
        ) {
            fromLang
        } else {
            AudioServerKind.PHU_DE
        }
    }

    private fun countDistinctEpisodesFast(
        servers: List<NguonCEpisodeServer>?,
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

                val rawName = ep.name?.trim()?.takeIf { it.isNotBlank() }
                    ?: ep.slug?.trim()?.takeIf { it.isNotBlank() }
                    ?: "${itemIdx + 1}"
                val rawSlug = ep.slug?.trim()?.takeIf { it.isNotBlank() }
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

    /**
     * Computes poster server badges from real `/api/film/{slug}` detail data without constructing
     * intermediate episode maps or sorting lists.
     */
    fun computePosterBadgesFromDetail(
        detail: NguonCMovieDetail,
        catalogPath: String? = null,
    ): List<PosterBadge> {
        val trailerBadge = listOf(PosterBadge(kind = AudioServerKind.TRAILER, label = AudioServerKind.TRAILER.defaultLabel))
        val servers = detail.episodes
        if (servers.isNullOrEmpty()) return trailerBadge

        val categories = extractCategories(detail.category)
        val formats = categories.entries
            .firstOrNull { foldVietnameseAscii(it.key) == "dinh dang" }
            ?.value.orEmpty()
        val totalEpisodes = parsePositiveInt(detail.totalEpisodes)
        val (_, nonTrailerEpisodeCount) = countDistinctEpisodesFast(servers, stopNonTrailerAfter = 1)
        val isSeries = isSeriesFromCounts(
            detail = detail,
            formats = formats,
            totalEpisodes = totalEpisodes,
            nonTrailerEpisodeCount = nonTrailerEpisodeCount,
            catalogPath = catalogPath,
        )

        val maxEpisodeByKind = LinkedHashMap<AudioServerKind, Int?>()
        for (server in servers) {
            val items = server.items ?: continue
            var hasPlayable = false
            var serverMaxEp: Int? = null

            for (ep in items) {
                val hasEmbed = normalizeHttpUrl(ep.embed) != null
                val hasM3u8 = normalizeHttpUrl(ep.m3u8) != null
                if ((!hasEmbed && !hasM3u8) || isPureTrailerItem(ep.name, ep.slug)) continue

                hasPlayable = true
                if (isSeries) {
                    val n = parseEpisodeNumericValue(
                        ep.name?.trim().orEmpty(),
                        ep.slug?.trim().orEmpty(),
                    )?.toInt()?.takeIf { it > 0 }
                    if (n != null && (serverMaxEp == null || n > serverMaxEp)) {
                        serverMaxEp = n
                    }
                }
            }
            if (!hasPlayable) continue

            val canonicalKind = resolveCanonicalAudioBadgeKind(server.serverName, detail.language)
            if (!isSeries) {
                if (!maxEpisodeByKind.containsKey(canonicalKind)) {
                    maxEpisodeByKind[canonicalKind] = null
                }
            } else {
                val prevMax = maxEpisodeByKind[canonicalKind]
                if (!maxEpisodeByKind.containsKey(canonicalKind) ||
                    (serverMaxEp != null && (prevMax == null || serverMaxEp > prevMax))
                ) {
                    maxEpisodeByKind[canonicalKind] = serverMaxEp
                }
            }
        }

        if (maxEpisodeByKind.isEmpty()) return trailerBadge

        return maxEpisodeByKind.entries
            .map { (kind, maxEp) ->
                PosterBadge(
                    kind = kind,
                    label = kind.defaultLabel,
                    episodeCount = if (isSeries) maxEp else null,
                )
            }
            .sortedBy { it.kind.priority }
    }

    /**
     * Fallback badge computation from list-level fields (`language`, `current_episode`) used only when
     * `/api/film/{slug}` cannot be reached within timeout.
     */
    fun computePosterBadgesFromListItem(
        language: String?,
        currentEpisode: String?,
        isSeries: Boolean,
    ): List<PosterBadge> {
        val trailerBadge = listOf(PosterBadge(kind = AudioServerKind.TRAILER, label = AudioServerKind.TRAILER.defaultLabel))
        val foldedCur = foldVietnameseAscii(currentEpisode)
        if (foldedCur.isEmpty() ||
            foldedCur.contains("trailer") ||
            foldedCur.contains("sap chieu") ||
            foldedCur.contains("preview") ||
            foldedCur.contains("teaser") ||
            foldedCur == "0" ||
            foldedCur.startsWith("tap 0")
        ) {
            return trailerBadge
        }

        val epCount = if (isSeries) extractCurrentEpisodeCount(currentEpisode) else null
        val foldedLang = foldVietnameseAscii(language)

        val detectedKinds = buildList {
            if (foldedLang.contains("long tieng") || foldedLang.contains("longtieng") || DUB_TOKEN_REGEX.containsMatchIn(foldedLang)) {
                add(AudioServerKind.LONG_TIENG)
            }
            if (foldedLang.contains("thuyet minh") || foldedLang.contains("thuyetminh")) {
                add(AudioServerKind.THUYET_MINH)
            }
            if (foldedLang.contains("vietsub") || foldedLang.contains("viet sub") || foldedLang.contains("phu de") ||
                foldedLang.contains("phude") || SUB_TOKEN_REGEX.containsMatchIn(foldedLang)
            ) {
                add(AudioServerKind.PHU_DE)
            }
        }.sortedBy { it.priority }

        if (detectedKinds.isEmpty()) {
            return if (!isSeries && !foldedCur.contains("full") || (isSeries && epCount == null && !foldedCur.contains("hoan tat"))) {
                trailerBadge
            } else {
                listOf(PosterBadge(kind = AudioServerKind.PHU_DE, label = AudioServerKind.PHU_DE.defaultLabel, episodeCount = epCount))
            }
        }

        return detectedKinds.map { kind ->
            PosterBadge(
                kind = kind,
                label = kind.defaultLabel,
                episodeCount = epCount,
            )
        }
    }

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
        val folded = foldVietnameseAscii(currentEpisode)
        if (folded.isEmpty()) return false
        return COMPLETED_RATIO_REGEX.containsMatchIn(folded) ||
            folded.contains("hoan tat") ||
            SERIES_EPISODE_TOKEN_REGEX.containsMatchIn(folded)
    }

    private fun hasFullMovieCurrentEpisodeMarker(currentEpisode: String?): Boolean {
        val folded = foldVietnameseAscii(currentEpisode)
        if (folded.isEmpty() || hasSeriesCurrentEpisodeMarker(currentEpisode)) return false
        return folded == "full" || folded.startsWith("full ") || folded.endsWith(" full")
    }

    private fun isSeriesFromCounts(
        detail: NguonCMovieDetail,
        formats: List<String>,
        totalEpisodes: Int?,
        nonTrailerEpisodeCount: Int,
        catalogPath: String? = null,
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
        val tmdbType = detail.tmdb?.type?.trim()?.lowercase(Locale.ROOT)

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
        detail: NguonCMovieDetail,
        formats: List<String>,
        totalEpisodes: Int?,
        mappedEpisodes: List<MappedEpisodeEntry>,
        catalogPath: String? = null,
    ): Boolean {
        val nonTrailerEpisodeCount = mappedEpisodes.count { !isPureTrailerItem(it.rawName, it.rawSlug) }
        return isSeriesFromCounts(
            detail = detail,
            formats = formats,
            totalEpisodes = totalEpisodes,
            nonTrailerEpisodeCount = nonTrailerEpisodeCount,
            catalogPath = catalogPath,
        )
    }

    internal fun isSeriesFromListItem(
        item: NguonCFilmItem,
        catalogPath: String? = null,
    ): Boolean {
        val totalEps = parsePositiveInt(item.totalEpisodes)
        val catalogIsMovie = catalogPath?.contains("phim-le", ignoreCase = true) == true
        val catalogIsSeries = catalogPath?.contains("phim-bo", ignoreCase = true) == true ||
            catalogPath?.contains("tv-shows", ignoreCase = true) == true
        val curIndicatesSeries = hasSeriesCurrentEpisodeMarker(item.currentEpisode)
        val curIndicatesFullMovie = hasFullMovieCurrentEpisodeMarker(item.currentEpisode)
        val tmdbType = item.tmdb?.type?.trim()?.lowercase()

        return when {
            catalogIsMovie && (totalEps == null || totalEps <= 1) && !curIndicatesSeries -> false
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
        detail: NguonCMovieDetail,
        catalogPath: String? = null,
    ): PreparsedDetail {
        val categories = extractCategories(detail.category)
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

        val totalEpisodes = parsePositiveInt(detail.totalEpisodes)
        val (distinctEpisodeCount, distinctNonTrailerCount) = countDistinctEpisodesFast(detail.episodes)
        val isSeries = isSeriesFromCounts(
            detail = detail,
            formats = formats,
            totalEpisodes = totalEpisodes,
            nonTrailerEpisodeCount = distinctNonTrailerCount,
            catalogPath = catalogPath,
        )
        val serverSeasons = buildServerSeasons(
            servers = detail.episodes,
            preferNonTrailerForMovie = !isSeries,
        )

        var minEp = Int.MAX_VALUE
        var maxEp = 0
        for (section in serverSeasons) {
            for (ep in section.episodes) {
                val n = ep.spec.episodeNumber
                if (n != null && n > 0) {
                    if (n < minEp) minEp = n
                    if (n > maxEp) maxEp = n
                }
            }
        }

        return PreparsedDetail(
            categories = categories,
            formats = formats,
            genres = genres,
            countries = countries,
            categoryYears = categoryYears,
            totalEpisodes = totalEpisodes,
            distinctEpisodeCount = distinctEpisodeCount,
            distinctNonTrailerEpisodeCount = distinctNonTrailerCount,
            isSeries = isSeries,
            serverSeasons = serverSeasons,
            minEpisodeNumber = if (minEp == Int.MAX_VALUE) 1 else minEp,
            maxEpisodeNumber = maxEp,
        )
    }

    fun detectIsSeries(detail: NguonCMovieDetail, catalogPath: String? = null): Boolean {
        val categories = extractCategories(detail.category)
        val formats = categories.entries
            .firstOrNull { foldVietnameseAscii(it.key) == "dinh dang" }
            ?.value.orEmpty()
        val totalEpisodes = parsePositiveInt(detail.totalEpisodes)
        val (_, nonTrailerCount) = countDistinctEpisodesFast(detail.episodes, stopNonTrailerAfter = 1)
        return isSeriesFromCounts(
            detail = detail,
            formats = formats,
            totalEpisodes = totalEpisodes,
            nonTrailerEpisodeCount = nonTrailerCount,
            catalogPath = catalogPath,
        )
    }

    fun needsLatinScriptFallback(text: String?): Boolean {
        val s = text?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (!ANY_LETTER_REGEX.containsMatchIn(s)) return false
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
        val cleanName = Normalizer.normalize(rawName.trim(), Normalizer.Form.NFC)
            .replace(WHITESPACE_REGEX, " ")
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
        if (isPureTrailerItem(cleanName, cleanSlug)) {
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
                return NormalizedEpisodeSpec(
                    episodeNumber = epNum,
                    cloudstreamName = null,
                    canonicalLabel = "Tập $epNum",
                    sortWeight = epNum.toDouble(),
                )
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
                    return NormalizedEpisodeSpec(
                        episodeNumber = epNum,
                        cloudstreamName = null,
                        canonicalLabel = "Tập $epNum",
                        sortWeight = epNum.toDouble(),
                    )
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
                return NormalizedEpisodeSpec(
                    episodeNumber = epNum,
                    cloudstreamName = null,
                    canonicalLabel = "Tập $epNum",
                    sortWeight = epNum.toDouble(),
                )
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
     * Builds separate, unmerged selectable server sections (mapped to Cloudstream `SeasonData` tabs).
     * Ordered by priority: Lồng Tiếng -> Thuyết Minh -> Vietsub/Phụ Đề -> Other, preserving relative server order.
     */
    fun buildServerSeasons(
        servers: List<NguonCEpisodeServer>?,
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

                val rawName = ep.name?.trim()?.takeIf { it.isNotBlank() }
                    ?: ep.slug?.trim()?.takeIf { it.isNotBlank() }
                    ?: "${itemIdx + 1}"
                val rawSlug = ep.slug?.trim()?.takeIf { it.isNotBlank() }
                    ?: normalizeSlugFallback(rawName, itemIdx)
                val spec = normalizeEpisodeSpec(rawName, rawSlug, itemIdx)

                entries.add(
                    ServerEpisodeEntry(
                        rawName = rawName,
                        rawSlug = rawSlug,
                        spec = spec,
                        firstSeenIndex = itemIdx,
                        source = NguonCServerSource(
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

            val sortedEntries = filteredEntries.sortedWith(
                compareBy<ServerEpisodeEntry> { it.spec.sortWeight }
                    .thenBy { it.firstSeenIndex }
            )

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

    fun hasNextPage(paginate: NguonCPaginate?, requestedPage: Int, itemCount: Int): Boolean {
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
     * Single-pass mapping + slug deduplication for catalog/search pages (eliminates intermediate
     * `.distinctBy` list allocation and handles whitespace/case variations in slugs).
     */
    fun MainAPI.mapDistinctSearchResponses(
        items: List<NguonCFilmItem>?,
        fromSearch: Boolean,
        catalogPath: String? = null,
    ): List<SearchResponse> {
        if (items.isNullOrEmpty()) return emptyList()
        val seenSlugs = HashSet<String>(items.size * 2)
        val result = ArrayList<SearchResponse>(items.size)
        for (item in items) {
            val normalizedSlug = item.slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: continue
            if (!seenSlugs.add(normalizedSlug)) continue
            toSearchResponse(item, fromSearch = fromSearch, catalogPath = catalogPath)?.let { result.add(it) }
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
        thumbUrlWebp: String?,
        posterUrl: String?,
        posterUrlWebp: String?,
        baseUrl: String = NguonCApi.DEFAULT_SITE_URL,
    ): String? {
        return firstValidHttpUrl(baseUrl, thumbUrl, thumbUrlWebp, posterUrl, posterUrlWebp)
    }

    fun resolveHorizontalBackdrop(
        posterUrl: String?,
        posterUrlWebp: String?,
        thumbUrl: String?,
        thumbUrlWebp: String?,
        baseUrl: String = NguonCApi.DEFAULT_SITE_URL,
    ): String? {
        return firstValidHttpUrl(baseUrl, posterUrl, posterUrlWebp, thumbUrl, thumbUrlWebp)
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
        item: NguonCFilmItem,
        fromSearch: Boolean = false,
        catalogPath: String? = null,
    ): SearchResponse? {
        val slug = item.slug?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val primaryName = item.name?.trim()?.takeIf { it.isNotBlank() }
            ?: item.originalName?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val origName = item.originalName?.trim()?.takeIf {
            it.isNotBlank() && !it.equals(primaryName, ignoreCase = true)
        }

        // In search mode, expose both Vietnamese and original/alternate title so users searching
        // by English/Romaji/original_name immediately recognize the matched film.
        val displayTitle = if (fromSearch && origName != null && !primaryName.contains(origName, ignoreCase = true)) {
            "$primaryName ($origName)"
        } else {
            primaryName
        }

        val itemUrl = fixUrlNull("/phim/$slug") ?: "${this.mainUrl}/phim/$slug"
        val verticalPoster = resolveVerticalPoster(
            item.thumbUrl,
            item.thumbUrlWebp,
            item.posterUrl,
            item.posterUrlWebp,
            baseUrl = this.mainUrl,
        )
        val parsedYear = parseYear(item.year)
        val searchQuality = parseSearchQuality(item.quality, item.currentEpisode)
        val isSeries = isSeriesFromListItem(item, catalogPath)

        val sourceId = LocalHlsProxy.resolveSourceIdForMainUrl(this.mainUrl)
        val badgedPosterUrl = verticalPoster?.let { rawUrl ->
            LocalHlsProxy.buildPosterUrl(
                slug = slug,
                rawPosterUrl = rawUrl,
                fallbackLanguage = item.language,
                fallbackCurrentEpisode = item.currentEpisode,
                isSeriesHint = isSeries,
                catalogPath = catalogPath,
                sourceId = sourceId,
            )
        }

        return if (isSeries) {
            newAnimeSearchResponse(
                name = displayTitle,
                url = itemUrl,
                type = TvType.TvSeries,
                fix = false,
            ) {
                this.posterUrl = badgedPosterUrl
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
                this.posterUrl = badgedPosterUrl
                this.year = parsedYear
                this.quality = searchQuality
            }
        }
    }

    private fun extractCurrentEpisodeCount(currentEpisode: String?): Int? {
        val text = currentEpisode?.trim()?.takeIf { it.isNotBlank() } ?: return null
        if (text.equals("FULL", ignoreCase = true)) return null
        COMPLETED_RATIO_REGEX.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
            return it.takeIf { n -> n > 0 }
        }
        if (text.contains("Tập", ignoreCase = true) || text.contains("Tap", ignoreCase = true)) {
            return DIGITS_REGEX.find(text)?.value?.toIntOrNull()?.takeIf { it > 0 }
        }
        return null
    }

    data class MappedEpisodeEntry(
        val key: String,
        val rawName: String,
        val rawSlug: String,
        val episodeNumber: Int?,
        val sortWeight: Double,
        val firstSeenIndex: Int,
        val sources: MutableList<NguonCServerSource>,
    )

    /**
     * Groups and sorts episodes across all servers (Vietsub, Thuyết minh, Lồng tiếng, backup servers)
     * without losing episode names, slugs, seasons, or server separation.
     */
    fun groupAndSortEpisodes(servers: List<NguonCEpisodeServer>?): List<MappedEpisodeEntry> {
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

                val rawName = ep.name?.trim()?.takeIf { it.isNotBlank() }
                    ?: ep.slug?.trim()?.takeIf { it.isNotBlank() }
                    ?: "${itemIdx + 1}"
                val rawSlug = ep.slug?.trim()?.takeIf { it.isNotBlank() }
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
                    NguonCServerSource(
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
     * Maps a full NguonCMovieDetail into MovieLoadResponse or TvSeriesLoadResponse
     * with strictly real API metadata (zero fabricated fields).
     */
    suspend fun MainAPI.toLoadResponse(
        detail: NguonCMovieDetail,
        externalMeta: ExternalMeta? = null,
        preparsed: PreparsedDetail? = null,
    ): LoadResponse? {
        val slug = detail.slug?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val title = formatDetailTitle(detail.name, detail.originalName) ?: return null

        val canonicalUrl = fixUrlNull("/phim/$slug") ?: "${this.mainUrl}/phim/$slug"
        val verticalPoster = resolveVerticalPoster(
            detail.thumbUrl,
            detail.thumbUrlWebp,
            detail.posterUrl,
            detail.posterUrlWebp,
            baseUrl = this.mainUrl,
        )
        val horizontalBackdrop = resolveHorizontalBackdrop(
            detail.posterUrl,
            detail.posterUrlWebp,
            detail.thumbUrl,
            detail.thumbUrlWebp,
            baseUrl = this.mainUrl,
        )

        val state = preparsed ?: preparseDetail(detail)
        val formats = state.formats
        val genres = state.genres
        val countries = state.countries
        val categoryYears = state.categoryYears
        val totalEpisodes = state.totalEpisodes
        val isSeries = state.isSeries
        val serverSeasons = state.serverSeasons

        val yearValue = parseYear(detail.year)
            ?: categoryYears.firstNotNullOfOrNull { parseYear(it) }

        val isAnime = genres.any {
            val f = foldVietnameseAscii(it)
            f.contains("hoat hinh") || f.contains("anime")
        } || formats.any {
            foldVietnameseAscii(it).contains("hoat hinh")
        }
        val isAsianDrama = !isAnime && countries.any {
            when (foldVietnameseAscii(it)) {
                "han quoc", "trung quoc", "nhat ban", "thai lan", "dai loan", "hong kong" -> true
                else -> false
            }
        }

        val durationMinutes = resolveNormalizedDurationMinutes(
            rawTime = detail.time,
            tmdbDurationMinutes = externalMeta?.durationMinutes,
            isSeries = isSeries,
        )
        val contentRatingValue = externalMeta?.contentRating
            ?: extractNormalizedContentRating(media = null, genres = genres)

        val tags = extractGenreTagsOnly(genres)
        val plot = cleanHtmlDescription(detail.description)
        val actorDataList = externalMeta?.actors?.takeIf { it.isNotEmpty() }
            ?: buildFallbackActorData(detail.casts)
        val scoreValue = externalMeta?.scoreOutOf10
            ?.takeIf { it in 0.1..10.0 }
            ?.let { Score.from10(it) }
        val imdbId = detail.imdb?.id?.trim()?.takeIf { it.startsWith("tt", ignoreCase = true) }
        val tmdbId = detail.tmdb?.id?.takeIf { it > 0 }?.toString()

        val movieType = if (isAnime) TvType.AnimeMovie else TvType.Movie

        // Single-server (or upcoming 0-server) Movie: render clean Play button with TvType.Movie ("Phim lẻ")
        if (!isSeries && serverSeasons.size <= 1) {
            val movieSources = serverSeasons.firstOrNull()?.episodes?.map { it.source }.orEmpty()
            val payloadData: Any = if (movieSources.isEmpty()) {
                ""
            } else {
                NguonCLinkPayload(
                    movieSlug = slug,
                    quality = detail.quality,
                    sources = movieSources,
                )
            }
            return newMovieLoadResponse(
                name = title,
                url = canonicalUrl,
                type = movieType,
                data = payloadData,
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
                if (imdbId != null) addImdbId(imdbId)
                if (tmdbId != null) addTMDbId(tmdbId)
            }
        }

        // Series / Anime / TV Show, OR Multi-server Movie (keeping movieType = "Phim lẻ" while exposing selectable server tabs!)
        val fallbackEpisodePoster = externalMeta?.backdropUrl ?: horizontalBackdrop
        val totalEpEntries = serverSeasons.sumOf { it.episodes.size }
        val csEpisodes = ArrayList<Episode>(totalEpEntries)

        for (section in serverSeasons) {
            for (epEntry in section.episodes) {
                val payload = NguonCLinkPayload(
                    movieSlug = slug,
                    quality = detail.quality,
                    sources = listOf(epEntry.source),
                )
                val epMeta = if (!isSeries) {
                    externalMeta?.movieEpisodeMeta
                } else {
                    epEntry.spec.episodeNumber?.let { externalMeta?.episodesByNumber?.get(it) }
                }

                csEpisodes.add(
                    newEpisode(data = payload) {
                        this.name = resolveEpisodeDisplayName(
                            spec = epEntry.spec,
                            externalEpisodeName = epMeta?.name,
                            isSeries = isSeries,
                        )
                        this.episode = epEntry.spec.episodeNumber
                        this.season = section.seasonNumber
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

        val seasonNamesList: List<SeasonData> = serverSeasons.map { section ->
            SeasonData(
                season = section.seasonNumber,
                name = section.displayName,
            )
        }

        val resolvedType = if (!isSeries) {
            movieType
        } else {
            when {
                isAnime -> TvType.Anime
                isAsianDrama -> TvType.AsianDrama
                else -> TvType.TvSeries
            }
        }

        return newTvSeriesLoadResponse(
            name = title,
            url = canonicalUrl,
            type = resolvedType,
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
            if (isSeries) {
                this.showStatus = parseShowStatus(detail.currentEpisode, totalEpisodes, state.distinctEpisodeCount)
            }
            this.comingSoon = csEpisodes.isEmpty()
            this.actors = actorDataList.takeIf { it.isNotEmpty() }
            if (imdbId != null) addImdbId(imdbId)
            if (tmdbId != null) addTMDbId(tmdbId)
        }
    }

    private fun buildFallbackActorData(casts: String?): List<ActorData> {
        val list = mutableListOf<ActorData>()
        val seen = HashSet<String>()

        splitPeople(casts).forEach { name ->
            if (seen.add(name.lowercase())) {
                list.add(ActorData(actor = Actor(name)))
            }
        }
        return list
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
