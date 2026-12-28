package com.lotusstream.sources.khophim

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.JsonNode

/**
 * Jackson DTOs for official KhoPhim Publisher API v1 (`https://kp.streamhub.solutions/publisher`,
 * documented at `https://khophim.top/tai-lieu-api`) and StreamHub embed player (`window.__EMBED_DATA__`).
 *
 * Uses defensive nullable fields and [JsonNode] tolerances so missing or unexpected field types
 * on individual movie records never fail an entire catalog page or crash the extension.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimPagedMoviesResponse(
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("page") val page: Int? = null,
    @JsonProperty("page_size") val pageSize: Int? = null,
    @JsonProperty("total") val total: Int? = null,
    @JsonProperty("items") val items: List<KhoPhimMovieListItemDto>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimMovieListItemDto(
    @JsonProperty("item_type") val itemType: String? = null,
    @JsonProperty("id") val id: Long? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("content_kind") val contentKind: String? = null,
    @JsonProperty("orientation") val orientation: String? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("origin_name") val originName: String? = null,
    @JsonProperty("languages") val languages: List<String>? = null,
    @JsonProperty("track_langs") val trackLangs: JsonNode? = null,
    @JsonProperty("poster_url") val posterUrl: JsonNode? = null,
    @JsonProperty("thumb_url") val thumbUrl: JsonNode? = null,
    @JsonProperty("backdrop_url") val backdropUrl: JsonNode? = null,
    @JsonProperty("backdrop_width") val backdropWidth: Int? = null,
    @JsonProperty("backdrop_height") val backdropHeight: Int? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("year") val year: Any? = null,
    @JsonProperty("genres") val genres: List<KhoPhimTaxonomyRefDto>? = null,
    @JsonProperty("quality") val quality: String? = null,
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("vote_average") val voteAverage: Double? = null,
    @JsonProperty("has_seasons") val hasSeasons: Boolean? = null,
    @JsonProperty("episode_total") val episodeTotal: Int? = null,
    @JsonProperty("episode_current") val episodeCurrent: Int? = null,
    @JsonProperty("latest_episode") val latestEpisode: String? = null,
    @JsonProperty("duration") val duration: String? = null,
    @JsonProperty("views") val views: Long? = null,
    @JsonProperty("updated_at") val updatedAt: String? = null,
    @JsonProperty("synced_at") val syncedAt: String? = null,
    @JsonProperty("last_change") val lastChange: KhoPhimLastChangeDto? = null,
    @JsonProperty("schedule") val schedule: KhoPhimScheduleDto? = null,
    @JsonProperty("image_url") val imageUrl: JsonNode? = null,
    @JsonProperty("link_url") val linkUrl: JsonNode? = null,
    @JsonProperty("image_ratio") val imageRatio: String? = null,
    @Transient val rawPosterUrl: String? = null,
    @Transient val rawThumbUrl: String? = null,
    @Transient val rawBackdropUrl: String? = null,
    @Transient val rawImageUrl: String? = null,
) {
    fun resolvedPosterString(): String? = rawPosterUrl ?: KhoPhimParser.extractJsonString(posterUrl)
    fun resolvedThumbString(): String? = rawThumbUrl ?: KhoPhimParser.extractJsonString(thumbUrl)
    fun resolvedBackdropString(): String? = rawBackdropUrl ?: KhoPhimParser.extractJsonString(backdropUrl)
    fun resolvedImageString(): String? = rawImageUrl ?: KhoPhimParser.extractJsonString(imageUrl)
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimLastChangeDto(
    @JsonProperty("at") val at: String? = null,
    @JsonProperty("kind") val kind: String? = null,
    @JsonProperty("episodes_added") val episodesAdded: List<String>? = null,
    @JsonProperty("quality_from") val qualityFrom: String? = null,
    @JsonProperty("quality_to") val qualityTo: String? = null,
    @JsonProperty("changed_fields") val changedFields: List<String>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimCategoriesResponse(
    @JsonProperty("genres") val genres: List<KhoPhimCategoryDto>? = null,
    @JsonProperty("countries") val countries: List<KhoPhimCategoryDto>? = null,
    @JsonProperty("movie_types") val movieTypes: List<KhoPhimCategoryDto>? = null,
    @JsonProperty("tags") val tags: List<KhoPhimCategoryDto>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimCategoryDto(
    @JsonProperty("id") val id: Long? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("is_group") val isGroup: Boolean? = null,
    @JsonProperty("members") val members: List<Long>? = null,
    @JsonProperty("image_url") val imageUrl: JsonNode? = null,
    @JsonProperty("content_kind") val contentKind: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimTaxonomyRefDto(
    @JsonProperty("id") val id: Long? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("is_group") val isGroup: Boolean? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimMovieDetailDto(
    @JsonProperty("raw_movie_id") val rawMovieId: Long? = null,
    @JsonProperty("id") val fallbackId: Long? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("origin_name") val originName: String? = null,
    @JsonProperty("languages") val languages: List<String>? = null,
    @JsonProperty("track_langs") val trackLangs: JsonNode? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("poster_url") val posterUrl: JsonNode? = null,
    @JsonProperty("thumb_url") val thumbUrl: JsonNode? = null,
    @JsonProperty("backdrop_url") val backdropUrl: JsonNode? = null,
    @JsonProperty("backdrop_width") val backdropWidth: Int? = null,
    @JsonProperty("backdrop_height") val backdropHeight: Int? = null,
    @JsonProperty("gallery") val gallery: List<KhoPhimGalleryImageDto>? = null,
    @JsonProperty("year") val year: Any? = null,
    @JsonProperty("quality") val quality: String? = null,
    @JsonProperty("vote_average") val voteAverage: Double? = null,
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("has_seasons") val hasSeasons: Boolean? = null,
    @JsonProperty("episode_total") val episodeTotal: Int? = null,
    @JsonProperty("episode_current") val episodeCurrent: Int? = null,
    @JsonProperty("views") val views: Long? = null,
    @JsonProperty("trailer_url") val trailerUrl: JsonNode? = null,
    @JsonProperty("is_cinema") val isCinema: Boolean? = null,
    @JsonProperty("duration") val duration: String? = null,
    @JsonProperty("genres") val genres: List<KhoPhimTaxonomyRefDto>? = null,
    @JsonProperty("countries") val countries: List<KhoPhimTaxonomyRefDto>? = null,
    @JsonProperty("movie_types") val movieTypes: List<KhoPhimTaxonomyRefDto>? = null,
    @JsonProperty("tags") val tags: List<KhoPhimTaxonomyRefDto>? = null,
    @JsonProperty("actors") val actors: List<KhoPhimPersonDto>? = null,
    @JsonProperty("directors") val directors: List<KhoPhimPersonDto>? = null,
    @JsonProperty("other_seasons") val otherSeasons: List<KhoPhimOtherSeasonDto>? = null,
    @JsonProperty("schedule") val schedule: KhoPhimScheduleDto? = null,
    @JsonProperty("content_kind") val contentKind: String? = null,
    @JsonProperty("orientation") val orientation: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimGalleryImageDto(
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("width") val width: Int? = null,
    @JsonProperty("height") val height: Int? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimPersonDto(
    @JsonProperty("id") val id: Long? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("character") val character: String? = null,
    @JsonProperty("image_url") val imageUrl: JsonNode? = null,
    @JsonProperty("image_url_b2") val imageUrlB2: JsonNode? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimOtherSeasonDto(
    @JsonProperty("id") val id: Long? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("year") val year: Any? = null,
    @JsonProperty("poster_url") val posterUrl: JsonNode? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimScheduleDto(
    @JsonProperty("next_air_date") val nextAirDate: String? = null,
    @JsonProperty("next_episode") val nextEpisode: Int? = null,
    @JsonProperty("air_weekdays") val airWeekdays: List<String>? = null,
    @JsonProperty("finale_date") val finaleDate: String? = null,
    @JsonProperty("total") val total: Int? = null,
    @JsonProperty("aired") val aired: Int? = null,
    @JsonProperty("episodes") val episodes: List<KhoPhimScheduleEpisodeDto>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimScheduleEpisodeDto(
    @JsonProperty("season") val season: Int? = null,
    @JsonProperty("episode") val episode: Int? = null,
    @JsonProperty("air_date") val airDate: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("runtime") val runtime: Int? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("aired") val aired: Boolean? = null,
    @JsonProperty("has_source") val hasSource: Boolean? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimEpisodeDto(
    @JsonProperty("id") val id: Long? = null,
    @JsonProperty("episode_label") val episodeLabel: String? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("order_index") val orderIndex: Int? = null,
    @JsonProperty("image_url") val imageUrl: JsonNode? = null,
    @JsonProperty("sources") val sources: List<KhoPhimEpisodeSourceDto>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimEpisodeSourceDto(
    @JsonProperty("video_source_id") val videoSourceId: Long? = null,
    @JsonProperty("language_name") val languageName: String? = null,
    @JsonProperty("embed_url") val embedUrl: String? = null,
    @JsonProperty("play_url") val playUrl: JsonNode? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimBlockDto(
    @JsonProperty("keyword") val keyword: String? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("block_type") val blockType: String? = null,
    @JsonProperty("image_url") val imageUrl: JsonNode? = null,
    @JsonProperty("image_ratio") val imageRatio: String? = null,
    @JsonProperty("link") val link: KhoPhimBlockLinkDto? = null,
    @JsonProperty("items") val items: List<KhoPhimMovieListItemDto>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimBlockLinkDto(
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("value") val value: String? = null,
    @JsonProperty("name") val name: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimApiErrorDto(
    @JsonProperty("detail") val detail: JsonNode? = null,
)

/**
 * Parsed `window.__EMBED_DATA__` object injected into StreamHub `/embed/{siteId}/{videoSourceId}` HTML.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimEmbedDataDto(
    @JsonProperty("siteId") val siteId: Long? = null,
    @JsonProperty("videoSourceId") val videoSourceId: Long? = null,
    @JsonProperty("embedToken") val embedToken: String? = null,
    @JsonProperty("keyId") val keyId: Long? = null,
    @JsonProperty("availability") val availability: KhoPhimEmbedAvailabilityDto? = null,
    @JsonProperty("subtitles") val subtitles: List<KhoPhimSubtitleTrackDto>? = null,
    @JsonProperty("tracks") val tracks: List<KhoPhimSubtitleTrackDto>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimEmbedAvailabilityDto(
    @JsonProperty("has_clean") val hasClean: Boolean? = null,
    @JsonProperty("has_cdn") val hasCdn: Boolean? = null,
    @JsonProperty("has_m3u8") val hasM3u8: Boolean? = null,
    @JsonProperty("has_b2") val hasB2: Boolean? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimSubtitleTrackDto(
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("file") val file: String? = null,
    @JsonProperty("src") val src: String? = null,
    @JsonProperty("label") val label: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("lang") val lang: String? = null,
    @JsonProperty("srclang") val srclang: String? = null,
    @JsonProperty("kind") val kind: String? = null,
)

/**
 * Playback reference serialized into `MovieLoadResponse.dataUrl` / `Episode.data`.
 *
 * Intentionally stores NO expiring signed `embed_url` or stream URL:
 * `loadLinks()` uses `rawMovieId` + episode/source identifiers to fetch fresh 5-minute signed
 * `embed_url`s from `GET /movies/{raw_movie_id}/episodes` at actual playback time.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class KhoPhimLinkPayload(
    @JsonProperty("rawMovieId") val rawMovieId: Long,
    @JsonProperty("movieSlug") val movieSlug: String,
    @JsonProperty("isMovie") val isMovie: Boolean,
    @JsonProperty("episodeId") val episodeId: Long? = null,
    @JsonProperty("episodeSlug") val episodeSlug: String? = null,
    @JsonProperty("episodeOrderIndex") val episodeOrderIndex: Int? = null,
    @JsonProperty("episodeLabel") val episodeLabel: String? = null,
    @JsonProperty("preferredLanguage") val preferredLanguage: String? = null,
    @JsonProperty("preferredVideoSourceId") val preferredVideoSourceId: Long? = null,
    @JsonProperty("qualityHint") val qualityHint: String? = null,
)
