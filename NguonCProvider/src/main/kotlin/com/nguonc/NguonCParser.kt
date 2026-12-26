package com.nguonc

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.addDubStatus
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import org.jsoup.Jsoup
import java.net.URI
import java.text.Normalizer

/**
 * Stateless, deterministic parser & mapper between Nguồn C JSON schemas and Cloudstream models.
 */
object NguonCParser {

    val mapper: ObjectMapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        configure(DeserializationFeature.ACCEPT_SINGLE_VALUE_AS_ARRAY, true)
        configure(DeserializationFeature.ACCEPT_EMPTY_ARRAY_AS_NULL_OBJECT, true)
    }

    private val YEAR_REGEX = Regex("""\b(19\d{2}|20\d{2})\b""")
    private val HOUR_MIN_REGEX = Regex("""(?:(\d+)\s*(?:h|giờ|tiếng))?\s*(\d+)\s*(?:phút|phut|min|m)\b""", RegexOption.IGNORE_CASE)
    private val HOUR_ONLY_REGEX = Regex("""(\d+)\s*(?:h|giờ|tiếng)\b""", RegexOption.IGNORE_CASE)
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
    private val MIRROR_SUFFIX_REGEX = Regex("""\s*(?:#\d+|-\s*\d+|\(\d+\))\s*$""")
    private val PURE_TRAILER_REGEX = Regex("""^(?:tap-)?(?:trailer|preview|teaser)(?:[\s_-]*\d+)?$""", RegexOption.IGNORE_CASE)

    enum class AudioServerKind(val priority: Int, val defaultLabel: String) {
        LONG_TIENG(0, "Lồng tiếng"),
        THUYET_MINH(1, "Thuyết minh"),
        PHU_DE(2, "Phụ đề"),
        OTHER(3, "Máy chủ"),
    }

    data class PosterBadge(
        val kind: AudioServerKind,
        val label: String,
        val episodeCount: Int? = null,
    ) {
        val displayText: String
            get() = if (episodeCount != null && episodeCount > 0) "$label $episodeCount" else label
    }

    fun parseListResponse(json: String?): NguonCListResponse? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val parsed = mapper.readValue<NguonCListResponse>(json)
            if (parsed.status.equals("error", ignoreCase = true)) null else parsed
        }.getOrNull()
    }

    fun parseDetailResponse(json: String?): NguonCDetailResponse? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val parsed = mapper.readValue<NguonCDetailResponse>(json)
            if (parsed.status.equals("error", ignoreCase = true) || parsed.movie == null) null else parsed
        }.getOrNull()
    }

    fun toJson(value: Any): String = mapper.writeValueAsString(value)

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
     * Extracts clean movie slug from any URL form:
     * - https://phim.nguonc.com/api/film/{slug}
     * - https://phim.nguonc.com/phim/{slug}
     * - /film/{slug} or raw {slug}
     */
    fun extractSlug(
        input: String?,
        siteUrl: String = NguonCApi.DEFAULT_SITE_URL,
        apiBaseUrl: String = NguonCApi.DEFAULT_API_BASE_URL,
    ): String? {
        val raw = input?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val path = if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            runCatching { URI(raw).path }.getOrNull() ?: raw
        } else {
            raw.removePrefix(apiBaseUrl).removePrefix(siteUrl)
        }
        val clean = path
            .substringBefore('?')
            .substringBefore('#')
            .trim('/')
            .removePrefix("api/film/")
            .removePrefix("film/")
            .removePrefix("phim/")
            .trim('/')
        return clean.takeIf { it.isNotBlank() && !it.contains('/') }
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
        val digits = Regex("""\d+""").find(raw.toString())?.value?.toIntOrNull()
        return digits?.takeIf { it > 0 }
    }

    /**
     * Parses Vietnamese/English duration text into minutes (e.g., "113 phút" -> 113,
     * "67 phút/tập" -> 67, "1 giờ 45 phút" -> 105). Returns null when missing/0/invalid.
     */
    fun parseDurationMinutes(time: String?): Int? {
        val text = time?.trim()?.takeIf { it.isNotBlank() } ?: return null
        HOUR_MIN_REGEX.find(text)?.let { match ->
            val hours = match.groupValues[1].toIntOrNull() ?: 0
            val mins = match.groupValues[2].toIntOrNull() ?: 0
            val total = hours * 60 + mins
            return total.takeIf { it > 0 }
        }
        HOUR_ONLY_REGEX.find(text)?.let { match ->
            val hours = match.groupValues[1].toIntOrNull() ?: 0
            return (hours * 60).takeIf { it > 0 }
        }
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
        val decomposed = Normalizer.normalize(raw, Normalizer.Form.NFD)
        return DIACRITICS_REGEX.replace(decomposed, "")
            .replace('đ', 'd')
            .replace('Đ', 'D')
            .lowercase()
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

    fun cleanCustomServerLabel(rawServerName: String?): String {
        val cleaned = rawServerName?.trim().orEmpty().replace(MIRROR_SUFFIX_REGEX, "").trim()
        return cleaned.ifBlank { AudioServerKind.OTHER.defaultLabel }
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

    /**
     * Computes poster server badges from real `/api/film/{slug}` detail data:
     * - Ordered strictly by: Lồng tiếng -> Thuyết minh -> Phụ đề -> other servers.
     * - For series (Phim bộ / TV Shows / Hoạt hình bộ): each server shows its actual playable episode count.
     * - For movies (Phim lẻ): shows which servers exist without episode count.
     */
    fun computePosterBadgesFromDetail(
        detail: NguonCMovieDetail,
        catalogPath: String? = null,
    ): List<PosterBadge> {
        val categories = extractCategories(detail.category)
        val formats = categories.entries
            .firstOrNull { it.key.equals("Định dạng", ignoreCase = true) }
            ?.value.orEmpty()
        val totalEpisodes = parsePositiveInt(detail.totalEpisodes)
        val mappedEpisodes = groupAndSortEpisodes(detail.episodes)

        val formatSaysMovie = formats.any { it.contains("Phim lẻ", ignoreCase = true) } ||
            catalogPath?.contains("phim-le", ignoreCase = true) == true
        val formatSaysSeries = formats.any {
            it.contains("Phim bộ", ignoreCase = true) || it.contains("TV", ignoreCase = true)
        } || catalogPath?.contains("phim-bo", ignoreCase = true) == true ||
            catalogPath?.contains("tv-shows", ignoreCase = true) == true
        val tmdbType = detail.tmdb?.type?.lowercase()

        val isSeries = when {
            mappedEpisodes.size > 1 -> true
            formatSaysMovie && (totalEpisodes == null || totalEpisodes <= 1) -> false
            formatSaysSeries -> true
            tmdbType == "tv" -> true
            (totalEpisodes ?: 0) > 1 -> true
            !formatSaysMovie && detail.currentEpisode?.contains("Tập", ignoreCase = true) == true -> true
            else -> false
        }

        val servers = detail.episodes.orEmpty()
        if (servers.isEmpty()) return emptyList()

        data class ServerBucket(
            val kind: AudioServerKind,
            val label: String,
            val firstSeenIndex: Int,
            val servers: MutableList<NguonCEpisodeServer> = mutableListOf(),
        )

        val buckets = LinkedHashMap<String, ServerBucket>()
        for ((idx, server) in servers.withIndex()) {
            val playableItems = server.items.orEmpty().filter { ep ->
                val hasEmbed = ep.embed?.trim()?.startsWith("http", ignoreCase = true) == true
                val hasM3u8 = ep.m3u8?.trim()?.startsWith("http", ignoreCase = true) == true
                hasEmbed || hasM3u8
            }
            if (playableItems.isEmpty()) continue

            val rawName = server.serverName?.trim()?.takeIf { it.isNotBlank() } ?: "Máy chủ #${idx + 1}"
            val kind = classifyServerKind(rawName)
            val label = if (kind == AudioServerKind.OTHER) cleanCustomServerLabel(rawName) else kind.defaultLabel
            val bucketKey = if (kind == AudioServerKind.OTHER) "OTHER:${label.lowercase()}" else kind.name

            val bucket = buckets.getOrPut(bucketKey) {
                ServerBucket(kind = kind, label = label, firstSeenIndex = idx)
            }
            bucket.servers.add(server.copy(items = playableItems))
        }

        if (buckets.isEmpty()) return emptyList()

        val badges = mutableListOf<Pair<Int, PosterBadge>>()
        for (bucket in buckets.values) {
            if (!isSeries) {
                val nonTrailerHasPlayable = bucket.servers.any { sv ->
                    sv.items.orEmpty().any { ep -> !isPureTrailerItem(ep.name, ep.slug) }
                }
                if (nonTrailerHasPlayable) {
                    badges.add(
                        bucket.firstSeenIndex to PosterBadge(
                            kind = bucket.kind,
                            label = bucket.label,
                            episodeCount = null,
                        )
                    )
                }
            } else {
                val filteredServers = bucket.servers.map { sv ->
                    sv.copy(
                        items = sv.items.orEmpty().filterNot { ep -> isPureTrailerItem(ep.name, ep.slug) }
                    )
                }
                // Badge number = highest episode number of this server (usually the last element), not item count.
                val maxEpisode = filteredServers
                    .flatMap { it.items.orEmpty() }
                    .mapNotNull { ep ->
                        val n = parseEpisodeNumericValue(
                            ep.name?.trim().orEmpty(),
                            ep.slug?.trim().orEmpty(),
                        )
                        n?.toInt()?.takeIf { it > 0 }
                    }
                    .maxOrNull()
                val hasPlayable = filteredServers.any { it.items.orEmpty().isNotEmpty() }
                if (hasPlayable) {
                    badges.add(
                        bucket.firstSeenIndex to PosterBadge(
                            kind = bucket.kind,
                            label = bucket.label,
                            episodeCount = maxEpisode,
                        )
                    )
                }
            }
        }

        return badges
            .sortedWith(
                compareBy<Pair<Int, PosterBadge>> { it.second.kind.priority }
                    .thenBy { it.first }
            )
            .map { it.second }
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
        val foldedCur = foldVietnameseAscii(currentEpisode)
        if (foldedCur.contains("trailer") || foldedCur.contains("sap chieu")) {
            return emptyList()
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

        return detectedKinds.map { kind ->
            PosterBadge(
                kind = kind,
                label = kind.defaultLabel,
                episodeCount = epCount,
            )
        }
    }

    fun parseQualityPixelValue(quality: String?): Int {
        val q = quality?.trim()?.lowercase().orEmpty()
        return when {
            q.contains("4k") || q.contains("2160") || q.contains("uhd") -> 2160
            q.contains("fhd") || q.contains("fullhd") || q.contains("1080") || q == "hd" -> 1080
            q.contains("720") -> 720
            q.contains("sd") || q.contains("480") -> 480
            q.contains("360") || q.contains("cam") -> 360
            else -> 1080
        }
    }

    fun cleanHtmlDescription(raw: String?): String? {
        val text = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val cleaned = Jsoup.parse(text).text().trim()
        return cleaned.takeIf { it.isNotBlank() }
    }

    /**
     * Extracts category groups safely whether `category` is a JSON Object `{"1": ...}`
     * or a JSON Array `[...]` or null.
     * Returns Map<GroupName, List<ItemName>> preserving order.
     */
    fun extractCategories(categoryNode: JsonNode?): Map<String, List<String>> {
        if (categoryNode == null || categoryNode.isNull) return emptyMap()
        val entries = mutableListOf<JsonNode>()
        when {
            categoryNode.isObject -> categoryNode.fields().forEachRemaining { entries.add(it.value) }
            categoryNode.isArray -> categoryNode.elements().forEachRemaining { entries.add(it) }
            else -> return emptyMap()
        }

        val result = LinkedHashMap<String, MutableList<String>>()
        for (entry in entries) {
            val groupName = entry.get("group")?.get("name")?.asText()?.trim()
                ?.takeIf { it.isNotEmpty() } ?: continue
            val listNode = entry.get("list")
            if (listNode != null && listNode.isArray) {
                val bucket = result.getOrPut(groupName) { mutableListOf() }
                listNode.elements().forEachRemaining { itemNode ->
                    val name = itemNode.get("name")?.asText()?.trim()
                    if (!name.isNullOrEmpty() && !bucket.contains(name)) {
                        bucket.add(name)
                    }
                }
            }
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
        val current = paginate?.currentPage ?: requestedPage
        val total = paginate?.totalPage
        if (total != null) {
            return current < total && itemCount > 0
        }
        return false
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
    ): String? {
        return firstValidHttpUrl(thumbUrl, thumbUrlWebp, posterUrl, posterUrlWebp)
    }

    fun resolveHorizontalBackdrop(
        posterUrl: String?,
        posterUrlWebp: String?,
        thumbUrl: String?,
        thumbUrlWebp: String?,
    ): String? {
        return firstValidHttpUrl(posterUrl, posterUrlWebp, thumbUrl, thumbUrlWebp)
    }

    private fun firstValidHttpUrl(vararg candidates: String?): String? {
        return candidates.firstOrNull { !it.isNullOrBlank() && it.trim().startsWith("http", ignoreCase = true) }?.trim()
    }

    /**
     * Maps a list/search item into a Cloudstream SearchResponse.
     */
    fun MainAPI.toSearchResponse(
        item: NguonCFilmItem,
        fromSearch: Boolean = false,
        catalogPath: String? = null,
        detail: NguonCMovieDetail? = null,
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

        val itemUrl = "${this.mainUrl}/phim/$slug"
        val verticalPoster = resolveVerticalPoster(item.thumbUrl, item.thumbUrlWebp, item.posterUrl, item.posterUrlWebp)
        val parsedYear = parseYear(item.year)
        val searchQuality = parseSearchQuality(item.quality, item.currentEpisode)
        val totalEps = parsePositiveInt(item.totalEpisodes)

        val tmdbType = item.tmdb?.type?.lowercase()
        val catalogIsMovie = catalogPath?.contains("phim-le", ignoreCase = true) == true
        val catalogIsSeries = catalogPath?.contains("phim-bo", ignoreCase = true) == true ||
            catalogPath?.contains("tv-shows", ignoreCase = true) == true
        val isSeries = when {
            catalogIsMovie && (totalEps == null || totalEps <= 1) -> false
            catalogIsSeries -> true
            tmdbType == "movie" && (totalEps == null || totalEps <= 1) -> false
            tmdbType == "tv" -> true
            (totalEps ?: 0) > 1 -> true
            item.currentEpisode?.contains("Tập", ignoreCase = true) == true -> true
            item.currentEpisode?.contains("Hoàn tất", ignoreCase = true) == true -> true
            else -> false
        }

        // Real per-server data when detail is available, otherwise list-level fallback.
        // Cloudstream only has 2 badge slots (Dub / Sub): keep the first 2 by priority, drop the rest.
        val badges = (if (detail != null) {
            computePosterBadgesFromDetail(detail, catalogPath)
        } else {
            computePosterBadgesFromListItem(item.language, item.currentEpisode, isSeries)
        }).take(2)

        return newAnimeSearchResponse(
            name = displayTitle,
            url = itemUrl,
            type = if (isSeries) TvType.TvSeries else TvType.Movie,
            fix = false,
        ) {
            this.posterUrl = verticalPoster
            this.year = parsedYear
            this.otherName = origName
            this.quality = searchQuality
            when (badges.size) {
                1 -> {
                    val b = badges[0]
                    val status = if (b.kind == AudioServerKind.PHU_DE) DubStatus.Subbed else DubStatus.Dubbed
                    addDubStatus(status, b.episodeCount)
                }
                2 -> {
                    addDubStatus(DubStatus.Dubbed, badges[0].episodeCount)
                    addDubStatus(DubStatus.Subbed, badges[1].episodeCount)
                }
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
            return Regex("""\d+""").find(text)?.value?.toIntOrNull()?.takeIf { it > 0 }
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
                val embed = ep.embed?.trim()?.takeIf { it.startsWith("http", ignoreCase = true) }
                val m3u8 = ep.m3u8?.trim()?.takeIf { it.startsWith("http", ignoreCase = true) }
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
            val slugHasPartSuffix = Regex("""\d+[a-z]+$""").containsMatchIn(lowerSlug) ||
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
        val ascii = rawName.lowercase().replace(Regex("""[^a-z0-9]+"""), "-").trim('-')
        return ascii.ifBlank { "ep-${index + 1}" }
    }

    /**
     * Maps a full NguonCMovieDetail into MovieLoadResponse or TvSeriesLoadResponse
     * with strictly real API metadata (zero fabricated fields).
     */
    suspend fun MainAPI.toLoadResponse(detail: NguonCMovieDetail): LoadResponse? {
        val slug = detail.slug?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val title = detail.name?.trim()?.takeIf { it.isNotBlank() }
            ?: detail.originalName?.trim()?.takeIf { it.isNotBlank() }
            ?: return null

        val canonicalUrl = "${this.mainUrl}/phim/$slug"
        val verticalPoster = resolveVerticalPoster(
            detail.thumbUrl,
            detail.thumbUrlWebp,
            detail.posterUrl,
            detail.posterUrlWebp,
        )
        val horizontalBackdrop = resolveHorizontalBackdrop(
            detail.posterUrl,
            detail.posterUrlWebp,
            detail.thumbUrl,
            detail.thumbUrlWebp,
        )

        val categories = extractCategories(detail.category)
        val formats = categories.entries
            .firstOrNull { it.key.equals("Định dạng", ignoreCase = true) }
            ?.value.orEmpty()
        val genres = categories.entries
            .firstOrNull { it.key.equals("Thể loại", ignoreCase = true) }
            ?.value.orEmpty()
        val countries = categories.entries
            .firstOrNull { it.key.equals("Quốc gia", ignoreCase = true) }
            ?.value.orEmpty()
        val categoryYears = categories.entries
            .firstOrNull { it.key.equals("Năm", ignoreCase = true) }
            ?.value.orEmpty()

        val yearValue = parseYear(detail.year)
            ?: categoryYears.firstNotNullOfOrNull { parseYear(it) }
        val durationMinutes = parseDurationMinutes(detail.time)
        val totalEpisodes = parsePositiveInt(detail.totalEpisodes)

        val mappedEpisodes = groupAndSortEpisodes(detail.episodes)

        val isAnime = genres.any {
            it.contains("Hoạt hình", ignoreCase = true) || it.contains("Anime", ignoreCase = true)
        } || formats.any {
            it.contains("Hoạt hình", ignoreCase = true)
        }
        val isAsianDrama = !isAnime && countries.any {
            it.equals("Hàn Quốc", ignoreCase = true) ||
                it.equals("Trung Quốc", ignoreCase = true) ||
                it.equals("Nhật Bản", ignoreCase = true) ||
                it.equals("Thái Lan", ignoreCase = true) ||
                it.equals("Đài Loan", ignoreCase = true) ||
                it.equals("Hồng Kông", ignoreCase = true)
        }

        val formatSaysMovie = formats.any { it.contains("Phim lẻ", ignoreCase = true) }
        val formatSaysSeries = formats.any {
            it.contains("Phim bộ", ignoreCase = true) || it.contains("TV", ignoreCase = true)
        }
        val tmdbType = detail.tmdb?.type?.lowercase()

        val isSeries = when {
            mappedEpisodes.size > 1 -> true
            formatSaysSeries -> true
            tmdbType == "tv" -> true
            (totalEpisodes ?: 0) > 1 -> true
            !formatSaysMovie && detail.currentEpisode?.contains("Tập", ignoreCase = true) == true -> true
            else -> false
        }

        val tags = buildList {
            detail.quality?.trim()?.takeIf { it.isNotBlank() }?.let { add(it) }
            detail.language?.trim()?.takeIf { it.isNotBlank() }?.let { add(it) }
            formats.forEach { f -> if (f.isNotBlank() && !contains(f)) add(f) }
            genres.forEach { g -> if (g.isNotBlank() && !contains(g)) add(g) }
            countries.forEach { c -> if (c.isNotBlank() && !contains(c)) add(c) }
        }

        val plot = buildRichPlot(detail, countries, totalEpisodes)
        val actorDataList = buildActorData(detail.director, detail.casts)
        val imdbId = detail.imdb?.id?.trim()?.takeIf { it.startsWith("tt", ignoreCase = true) }
        val tmdbId = detail.tmdb?.id?.takeIf { it > 0 }?.toString()

        if (!isSeries) {
            val movieSources = sortServerSourcesByPriority(mappedEpisodes.flatMap { it.sources })
            val payloadJson = if (movieSources.isEmpty()) {
                ""
            } else {
                toJson(
                    NguonCLinkPayload(
                        movieSlug = slug,
                        quality = detail.quality,
                        sources = movieSources,
                    )
                )
            }
            val movieType = if (isAnime) TvType.AnimeMovie else TvType.Movie
            return newMovieLoadResponse(
                name = title,
                url = canonicalUrl,
                type = movieType,
                dataUrl = payloadJson,
            ) {
                this.posterUrl = verticalPoster
                this.backgroundPosterUrl = horizontalBackdrop
                this.year = yearValue
                this.plot = plot
                this.tags = tags.takeIf { it.isNotEmpty() }
                this.duration = durationMinutes
                this.comingSoon = movieSources.isEmpty()
                this.actors = actorDataList.takeIf { it.isNotEmpty() }
                if (imdbId != null) addImdbId(imdbId)
                if (tmdbId != null) addTMDbId(tmdbId)
            }
        }

        // Series / Anime / TV Show
        // Only assign an explicit season number if TMDB specifies a season (Note: season == 0 on NguonC means Specials)
        val seasonNum = detail.tmdb?.season?.takeIf { it >= 0 }
        val csEpisodes: List<Episode> = mappedEpisodes.map { entry ->
            val payloadJson = toJson(
                NguonCLinkPayload(
                    movieSlug = slug,
                    quality = detail.quality,
                    sources = entry.sources,
                )
            )
            val serverBadge = entry.sources
                .map { it.serverName }
                .distinct()
                .takeIf { it.size > 1 }
                ?.joinToString(" · ")

            newEpisode(
                url = payloadJson,
                fix = false,
                initializer = {
                    // Keep exact episode name from API (prefixed with "Tập " only when bare digits for readability,
                    // while preserving exact raw name and slug in description/payload)
                    this.name = formatEpisodeDisplayName(entry.rawName, entry.rawSlug)
                    this.episode = entry.episodeNumber
                    if (seasonNum != null && seasonNum != 1) {
                        this.season = seasonNum
                    }
                    this.description = buildString {
                        append("Slug: ${entry.rawSlug}")
                        if (serverBadge != null) {
                            append(" • Máy chủ: $serverBadge")
                        }
                    }
                },
            )
        }

        val seriesType = when {
            isAnime -> TvType.Anime
            isAsianDrama -> TvType.AsianDrama
            else -> TvType.TvSeries
        }

        return newTvSeriesLoadResponse(
            name = title,
            url = canonicalUrl,
            type = seriesType,
            episodes = csEpisodes,
        ) {
            this.posterUrl = verticalPoster
            this.backgroundPosterUrl = horizontalBackdrop
            this.year = yearValue
            this.plot = plot
            this.tags = tags.takeIf { it.isNotEmpty() }
            this.duration = durationMinutes
            this.showStatus = parseShowStatus(detail.currentEpisode, totalEpisodes, mappedEpisodes.size)
            this.comingSoon = csEpisodes.isEmpty()
            this.actors = actorDataList.takeIf { it.isNotEmpty() }
            if (imdbId != null) addImdbId(imdbId)
            if (tmdbId != null) addTMDbId(tmdbId)
        }
    }

    fun formatEpisodeDisplayName(rawName: String, rawSlug: String): String {
        val clean = rawName.trim()
        val label = if (PURE_NUMBER_REGEX.matches(clean)) {
            "Tập $clean"
        } else {
            clean
        }
        return label
    }

    private fun buildRichPlot(
        detail: NguonCMovieDetail,
        countries: List<String>,
        totalEpisodes: Int?,
    ): String? {
        val metaLines = mutableListOf<String>()

        detail.originalName?.trim()?.takeIf {
            it.isNotBlank() && !it.equals(detail.name?.trim(), ignoreCase = true)
        }?.let {
            metaLines.add("Tên gốc: $it")
        }

        val statusParts = mutableListOf<String>()
        detail.currentEpisode?.trim()?.takeIf { it.isNotBlank() }?.let { statusParts.add(it) }
        if (totalEpisodes != null && totalEpisodes > 1) {
            val cur = detail.currentEpisode.orEmpty()
            if (!cur.contains("/$totalEpisodes")) {
                statusParts.add("Tổng: $totalEpisodes tập")
            }
        }
        detail.quality?.trim()?.takeIf { it.isNotBlank() }?.let { statusParts.add(it) }
        detail.language?.trim()?.takeIf { it.isNotBlank() }?.let { statusParts.add(it) }
        if (statusParts.isNotEmpty()) {
            metaLines.add("Trạng thái: ${statusParts.joinToString(" • ")}")
        }

        detail.time?.trim()?.takeIf {
            it.isNotBlank() && !it.startsWith("0 ") && !it.equals("Đang cập nhật", ignoreCase = true)
        }?.let {
            metaLines.add("Thời lượng: $it")
        }

        if (countries.isNotEmpty()) {
            metaLines.add("Quốc gia: ${countries.joinToString(", ")}")
        }

        detail.director?.trim()?.takeIf {
            it.isNotBlank() && !it.equals("Đang cập nhật", ignoreCase = true)
        }?.let {
            metaLines.add("Đạo diễn: $it")
        }

        val cleanDesc = cleanHtmlDescription(detail.description)
        return when {
            metaLines.isNotEmpty() && cleanDesc != null -> metaLines.joinToString("\n") + "\n\n" + cleanDesc
            cleanDesc != null -> cleanDesc
            metaLines.isNotEmpty() -> metaLines.joinToString("\n")
            else -> null
        }
    }

    private fun buildActorData(director: String?, casts: String?): List<ActorData> {
        val list = mutableListOf<ActorData>()
        val seen = HashSet<String>()

        splitPeople(director).forEach { name ->
            if (seen.add("dir:${name.lowercase()}")) {
                list.add(ActorData(actor = Actor(name), roleString = "Đạo diễn"))
            }
        }
        splitPeople(casts).forEach { name ->
            if (seen.add("cast:${name.lowercase()}")) {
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
