package com.lotusstream.sources.vsmov

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.JsonNode

/**
 * Jackson DTOs for official VSMOV REST API (`https://vsmov.com/api`, documented at `https://vsmov.com/api-document`).
 *
 * Designed defensively against live VSMOV payload variations:
 * - `poster_url` / `thumb_url` may occasionally be an empty JSON object `{}` instead of a string or null.
 * - `pagination.totalItemsPerPage` / `totalItems` / `currentPage` / `totalPages` may be Int or numeric String.
 * - `_id`, `tmdb.id`, `tmdb.season`, `tmdb.vote_average`, `episode_total`, `year` may be Int, Double, or String.
 * - Supports optional API-level subtitle fields (`subtitle`, `sub`, `subtitles`) on movies and episodes
 *   in addition to embed-level `playerOptions.subtitles`.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class VSMOVListEnvelope(
    @JsonProperty("status") val status: Any? = null,
    @JsonProperty("msg") val msg: String? = null,
    @JsonProperty("message") val message: String? = null,
    @JsonProperty("pathImage") val pathImage: String? = null,
    @JsonProperty("items") val items: List<VSMOVMovieDto>? = null,
    @JsonProperty("pagination") val pagination: VSMOVPaginationDto? = null,
    @JsonProperty("data") val data: VSMOVListDataDto? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class VSMOVListDataDto(
    @JsonProperty("APP_DOMAIN_CDN_IMAGE") val appDomainCdnImage: String? = null,
    @JsonProperty("pathImage") val pathImage: String? = null,
    @JsonProperty("items") val items: List<VSMOVMovieDto>? = null,
    @JsonProperty("pagination") val pagination: VSMOVPaginationDto? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class VSMOVPaginationDto(
    @JsonProperty("totalItems") val totalItems: Any? = null,
    @JsonProperty("totalItemsPerPage") val totalItemsPerPage: Any? = null,
    @JsonProperty("currentPage") val currentPage: Any? = null,
    @JsonProperty("totalPages") val totalPages: Any? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class VSMOVDetailEnvelope(
    @JsonProperty("status") val status: Any? = null,
    @JsonProperty("msg") val msg: String? = null,
    @JsonProperty("message") val message: String? = null,
    @JsonProperty("pathImage") val pathImage: String? = null,
    @JsonProperty("movie") val movie: VSMOVMovieDto? = null,
    @JsonProperty("episodes") val episodes: List<VSMOVServerDto>? = null,
    @JsonProperty("data") val data: VSMOVDetailDataDto? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class VSMOVDetailDataDto(
    @JsonProperty("item") val item: VSMOVMovieDto? = null,
    @JsonProperty("movie") val movie: VSMOVMovieDto? = null,
    @JsonProperty("episodes") val episodes: List<VSMOVServerDto>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class VSMOVMovieDto(
    @JsonProperty("_id") val id: Any? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("origin_name") val originName: String? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("content") val content: String? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("status") val status: String? = null,
    /** Kept as [JsonNode] because live VSMOV occasionally returns `"poster_url": {}` on older records. */
    @JsonProperty("poster_url") val posterUrl: JsonNode? = null,
    /** Kept as [JsonNode] so malformed `{}` objects degrade gracefully to null without failing page parse. */
    @JsonProperty("thumb_url") val thumbUrl: JsonNode? = null,
    @JsonProperty("trailer_url") val trailerUrl: JsonNode? = null,
    @JsonProperty("time") val time: String? = null,
    @JsonProperty("episode_current") val episodeCurrent: String? = null,
    @JsonProperty("episode_total") val episodeTotal: Any? = null,
    @JsonProperty("quality") val quality: String? = null,
    @JsonProperty("lang") val lang: String? = null,
    @JsonProperty("notify") val notify: String? = null,
    @JsonProperty("showtimes") val showtimes: String? = null,
    @JsonProperty("year") val year: Any? = null,
    @JsonProperty("view") val view: Any? = null,
    @JsonProperty("chieurap") val chieuRap: Boolean? = null,
    @JsonProperty("sub_docquyen") val subDocQuyen: Boolean? = null,
    @JsonProperty("actor") val actor: List<String>? = null,
    @JsonProperty("director") val director: List<String>? = null,
    @JsonProperty("category") val category: List<VSMOVTaxonomyItem>? = null,
    @JsonProperty("country") val country: List<VSMOVTaxonomyItem>? = null,
    @JsonProperty("tmdb") val tmdb: VSMOVTmdbDto? = null,
    @JsonProperty("imdb") val imdb: VSMOVImdbDto? = null,
    @JsonProperty("created") val created: VSMOVTimeDto? = null,
    @JsonProperty("modified") val modified: VSMOVTimeDto? = null,
    @JsonProperty("episodes") val episodes: List<VSMOVServerDto>? = null,
    @JsonProperty("subtitle") val subtitle: JsonNode? = null,
    @JsonProperty("sub") val sub: JsonNode? = null,
    @JsonProperty("subtitles") val subtitles: JsonNode? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class VSMOVTimeDto(
    @JsonProperty("time") val time: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class VSMOVTaxonomyItem(
    @JsonProperty("id") val id: Any? = null,
    @JsonProperty("_id") val underscoreId: Any? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("thumb_url") val thumbUrl: JsonNode? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class VSMOVTmdbDto(
    @JsonProperty("id") val id: Any? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("season") val season: Any? = null,
    @JsonProperty("vote_average") val voteAverage: Any? = null,
    @JsonProperty("vote_count") val voteCount: Any? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class VSMOVImdbDto(
    @JsonProperty("id") val id: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class VSMOVServerDto(
    @JsonProperty("server_name") val serverName: String? = null,
    @JsonProperty("server_data") val serverData: List<VSMOVEpisodeDto>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class VSMOVEpisodeDto(
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("filename") val filename: String? = null,
    @JsonProperty("link_embed") val linkEmbed: JsonNode? = null,
    @JsonProperty("embed") val embed: JsonNode? = null,
    @JsonProperty("link_m3u8") val linkM3u8: JsonNode? = null,
    @JsonProperty("subtitle") val subtitle: JsonNode? = null,
    @JsonProperty("sub") val sub: JsonNode? = null,
    @JsonProperty("subtitles") val subtitles: JsonNode? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class VSMOVTaxonomyEnvelope(
    @JsonProperty("status") val status: Any? = null,
    @JsonProperty("message") val message: String? = null,
    @JsonProperty("data") val data: VSMOVTaxonomyDataDto? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class VSMOVTaxonomyDataDto(
    @JsonProperty("items") val items: List<VSMOVTaxonomyItem>? = null,
)

/**
 * Subtitle descriptor parsed from VSMOV embed `playerOptions.subtitles` or API `subtitle`/`sub` fields.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class VSMOVSubtitleTrackDto(
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("label") val label: String? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("file") val file: String? = null,
    @JsonProperty("src") val src: String? = null,
    @JsonProperty("code") val code: String? = null,
    @JsonProperty("lang") val lang: String? = null,
    @JsonProperty("srclang") val srclang: String? = null,
    @JsonProperty("filename") val filename: String? = null,
)

/**
 * Extended link payload for VSMOV playback, backwards-compatible with [com.lotusstream.NguonCLinkPayload]
 * while preserving per-source API subtitles (if present) and distinguishing tab-selected episode
 * clicks from movie-level play requests.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class VSMOVLinkPayload(
    @JsonProperty("movieSlug") val movieSlug: String,
    @JsonProperty("quality") val quality: String? = null,
    @JsonProperty("preserveLeadingSource") val preserveLeadingSource: Boolean = false,
    @JsonProperty("sources") val sources: List<VSMOVServerSource> = emptyList(),
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class VSMOVServerSource(
    @JsonProperty("serverName") val serverName: String,
    @JsonProperty("rawServerName") val rawServerName: String = serverName,
    @JsonProperty("episodeName") val episodeName: String,
    @JsonProperty("episodeSlug") val episodeSlug: String,
    @JsonProperty("embed") val embed: String? = null,
    @JsonProperty("m3u8") val m3u8: String? = null,
    @JsonProperty("apiSubtitles") val apiSubtitles: List<VSMOVSubtitleTrackDto> = emptyList(),
)
