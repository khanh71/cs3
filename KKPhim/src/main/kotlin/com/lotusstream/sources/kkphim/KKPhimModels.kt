package com.lotusstream.sources.kkphim

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty

/**
 * Compact Jackson DTOs for official KKPhim / PhimAPI (`https://phimapi.com`, documented at `https://kkphim1.com/api-document`)
 * detail and taxonomy endpoints. List and search endpoints use single-pass UTF-8 streaming via `KKPhimAdapter.parseListStream`.
 */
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
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("origin_name") val originName: String? = null,
    @JsonProperty("alternative_names") val alternativeNames: List<String>? = null,
    @JsonProperty("content") val content: String? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("thumb_url") val thumbUrl: String? = null,
    @JsonProperty("poster_url") val posterUrl: String? = null,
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
    @JsonProperty("episodes") val episodes: List<KKPhimServerDto>? = null,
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
data class KKPhimServerDto(
    @JsonProperty("server_name") val serverName: String? = null,
    @JsonProperty("is_ai") val isAi: Boolean? = null,
    @JsonProperty("server_data") val serverData: List<KKPhimEpisodeDto>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class KKPhimEpisodeDto(
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("slug") val slug: String? = null,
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
