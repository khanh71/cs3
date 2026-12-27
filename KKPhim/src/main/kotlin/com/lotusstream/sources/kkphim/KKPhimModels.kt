package com.lotusstream.sources.kkphim

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty

/**
 * Jackson DTOs for official KKPhim / PhimAPI (`https://phimapi.com`, documented at `https://kkphim1.com/api-document`).
 *
 * Covers both envelope formats documented by KKPhim:
 * - Format v1 (`/v1/api/danh-sach/...`, `/v1/api/the-loai/...`, `/v1/api/quoc-gia/...`, `/v1/api/nam/...`,
 *   `/v1/api/tim-kiem`, `/v1/api/phim/{slug}`, `/v1/api/home`): payload inside `data` (`items`, `item`,
 *   `params.pagination`, `APP_DOMAIN_CDN_IMAGE`).
 * - Classic/Direct Format (`/phim/{slug}`, `/phim/id/{id}`, `/tmdb/{type}/{id}`, `/imdb/title/{id}`,
 *   `/danh-sach/phim-moi-cap-nhat*`, `/danh-sach/{type}`): top-level `movie` + `episodes`, or top-level
 *   `items` + `pagination` + `pathImage`.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class KKPhimListEnvelope(
    @JsonProperty("status") val status: Any? = null,
    @JsonProperty("msg") val msg: String? = null,
    @JsonProperty("message") val message: String? = null,
    @JsonProperty("pathImage") val pathImage: String? = null,
    @JsonProperty("items") val items: List<KKPhimMovieDto>? = null,
    @JsonProperty("pagination") val pagination: KKPhimPaginationDto? = null,
    @JsonProperty("data") val data: KKPhimListDataDto? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KKPhimListDataDto(
    @JsonProperty("APP_DOMAIN_CDN_IMAGE") val appDomainCdnImage: String? = null,
    @JsonProperty("items") val items: List<KKPhimMovieDto>? = null,
    @JsonProperty("params") val params: KKPhimParamsDto? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KKPhimParamsDto(
    @JsonProperty("type_slug") val typeSlug: String? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("keyword") val keyword: String? = null,
    @JsonProperty("pagination") val pagination: KKPhimPaginationDto? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KKPhimPaginationDto(
    @JsonProperty("totalItems") val totalItems: Int? = null,
    @JsonProperty("totalItemsPerPage") val totalItemsPerPage: Int? = null,
    @JsonProperty("currentPage") val currentPage: Int? = null,
    @JsonProperty("totalPages") val totalPages: Int? = null,
    @JsonProperty("pageRanges") val pageRanges: Int? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KKPhimDetailEnvelope(
    @JsonProperty("status") val status: Any? = null,
    @JsonProperty("msg") val msg: String? = null,
    @JsonProperty("message") val message: String? = null,
    @JsonProperty("movie") val movie: KKPhimMovieDto? = null,
    @JsonProperty("episodes") val episodes: List<KKPhimServerDto>? = null,
    @JsonProperty("data") val data: KKPhimDetailDataDto? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KKPhimDetailDataDto(
    @JsonProperty("APP_DOMAIN_CDN_IMAGE") val appDomainCdnImage: String? = null,
    @JsonProperty("item") val item: KKPhimMovieDto? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KKPhimMovieDto(
    @JsonProperty("_id") val id: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("origin_name") val originName: String? = null,
    @JsonProperty("alternative_names") val alternativeNames: List<String>? = null,
    @JsonProperty("content") val content: String? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("thumb_url") val thumbUrl: String? = null,
    @JsonProperty("poster_url") val posterUrl: String? = null,
    @JsonProperty("chieurap") val chieuRap: Boolean? = null,
    @JsonProperty("trailer_url") val trailerUrl: String? = null,
    @JsonProperty("time") val time: String? = null,
    @JsonProperty("episode_current") val episodeCurrent: String? = null,
    @JsonProperty("episode_total") val episodeTotal: Any? = null,
    @JsonProperty("quality") val quality: String? = null,
    @JsonProperty("lang") val lang: String? = null,
    @JsonProperty("year") val year: Any? = null,
    @JsonProperty("actor") val actor: List<String>? = null,
    @JsonProperty("director") val director: List<String>? = null,
    @JsonProperty("category") val category: List<KKPhimTaxonomyItem>? = null,
    @JsonProperty("country") val country: List<KKPhimTaxonomyItem>? = null,
    @JsonProperty("tmdb") val tmdb: KKPhimTmdbDto? = null,
    @JsonProperty("imdb") val imdb: KKPhimImdbDto? = null,
    @JsonProperty("created") val created: KKPhimTimeDto? = null,
    @JsonProperty("modified") val modified: KKPhimTimeDto? = null,
    @JsonProperty("last_episodes") val lastEpisodes: List<KKPhimLastEpisodeDto>? = null,
    @JsonProperty("episodes") val episodes: List<KKPhimServerDto>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KKPhimTimeDto(
    @JsonProperty("time") val time: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KKPhimTaxonomyItem(
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("_id") val underscoreId: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("slug") val slug: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KKPhimTmdbDto(
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("season") val season: Int? = null,
    @JsonProperty("vote_average") val voteAverage: Double? = null,
    @JsonProperty("vote_count") val voteCount: Int? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KKPhimImdbDto(
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("vote_average") val voteAverage: Double? = null,
    @JsonProperty("vote_count") val voteCount: Int? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KKPhimLastEpisodeDto(
    @JsonProperty("server_name") val serverName: String? = null,
    @JsonProperty("is_ai") val isAi: Boolean? = null,
    @JsonProperty("name") val name: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KKPhimServerDto(
    @JsonProperty("server_name") val serverName: String? = null,
    @JsonProperty("is_ai") val isAi: Boolean? = null,
    @JsonProperty("server_data") val serverData: List<KKPhimEpisodeDto>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KKPhimEpisodeDto(
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("filename") val filename: String? = null,
    @JsonProperty("link_embed") val linkEmbed: String? = null,
    @JsonProperty("link_m3u8") val linkM3u8: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KKPhimTaxonomyEnvelope(
    @JsonProperty("status") val status: Any? = null,
    @JsonProperty("data") val data: KKPhimTaxonomyDataDto? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KKPhimTaxonomyDataDto(
    @JsonProperty("items") val items: List<KKPhimTaxonomyItem>? = null,
)
