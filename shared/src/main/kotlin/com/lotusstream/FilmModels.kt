package com.lotusstream

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty

@JsonIgnoreProperties(ignoreUnknown = true)
data class FilmListResponse(
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("message") val message: String? = null,
    @JsonProperty("paginate") val paginate: FilmPaginate? = null,
    @JsonProperty("cat") val cat: FilmCatalogMeta? = null,
    @JsonProperty("items") val items: List<FilmItem>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class FilmDetailResponse(
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("message") val message: String? = null,
    @JsonProperty("movie") val movie: FilmDetail? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class FilmPaginate(
    @JsonProperty("current_page") val currentPage: Int? = null,
    @JsonProperty("total_page") val totalPage: Int? = null,
    @JsonProperty("total_items") val totalItems: Int? = null,
    @JsonProperty("items_per_page") val itemsPerPage: Int? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class FilmCatalogMeta(
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("slug") val slug: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class FilmItem(
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("thumb_url") val thumbUrl: String? = null,
    @JsonProperty("poster_url") val posterUrl: String? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("year") val year: Any? = null,
    @JsonProperty("time") val time: String? = null,
    @JsonProperty("quality") val quality: String? = null,
    @JsonProperty("total_episodes") val totalEpisodes: Any? = null,
    @JsonProperty("current_episode") val currentEpisode: String? = null,
    @JsonProperty("language") val language: String? = null,
    @Transient val tmdbType: String? = null,
    @Transient val score: com.lagradost.cloudstream3.Score? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class FilmDetail(
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("thumb_url") val thumbUrl: String? = null,
    @JsonProperty("poster_url") val posterUrl: String? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("year") val year: Any? = null,
    @JsonProperty("time") val time: String? = null,
    @JsonProperty("quality") val quality: String? = null,
    @JsonProperty("total_episodes") val totalEpisodes: Any? = null,
    @JsonProperty("current_episode") val currentEpisode: String? = null,
    @JsonProperty("genres") val genres: List<String> = emptyList(),
    @JsonProperty("countries") val countries: List<String> = emptyList(),
    @JsonProperty("formats") val formats: List<String> = emptyList(),
    @JsonProperty("casts") val casts: String? = null,
    @JsonProperty("director") val director: String? = null,
    @JsonProperty("episodes") val episodes: List<FilmEpisodeServer>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class FilmEpisodeServer(
    @JsonProperty("server_name") val serverName: String? = null,
    @JsonProperty("items") val items: List<FilmEpisodeItem>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class FilmEpisodeItem(
    @JsonProperty("name") val episodeName: String? = null,
    @JsonProperty("slug") val episodeSlug: String? = null,
    @JsonProperty("embed") val embed: String? = null,
    @JsonProperty("m3u8") val m3u8: String? = null,
)

/**
 * Serialized into Episode.data / MovieLoadResponse.dataUrl for loadLinks().
 * Preserves original episode name, episode slug, movie slug, quality hint, and all server sources.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class FilmLinkPayload(
    @JsonProperty("movieSlug") val movieSlug: String,
    @JsonProperty("quality") val quality: String? = null,
    @JsonProperty("sources") val sources: List<FilmServerSource> = emptyList(),
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class FilmServerSource(
    @JsonProperty("serverName") val serverName: String,
    @JsonProperty("episodeName") val episodeName: String,
    @JsonProperty("episodeSlug") val episodeSlug: String,
    @JsonProperty("embed") val embed: String? = null,
    @JsonProperty("m3u8") val m3u8: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbMediaResponse(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("adult") val adult: Boolean? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("overview") val overview: String? = null,
    @JsonProperty("backdrop_path") val backdropPath: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null,
    @JsonProperty("imdb_id") val imdbId: String? = null,
    @JsonProperty("runtime") val runtime: Int? = null,
    @JsonProperty("episode_run_time") val episodeRunTime: List<Int>? = null,
    @JsonProperty("last_episode_to_air") val lastEpisodeToAir: TmdbEpisodeItem? = null,
    @JsonProperty("seasons") val seasons: List<TmdbSeasonSummary>? = null,
    @JsonProperty("vote_average") val voteAverage: Double? = null,
    @JsonProperty("vote_count") val voteCount: Int? = null,
    @JsonProperty("credits") val credits: TmdbCreditsResponse? = null,
    @JsonProperty("aggregate_credits") val aggregateCredits: TmdbAggregateCreditsResponse? = null,
    @JsonProperty("release_dates") val releaseDates: TmdbReleaseDatesEnvelope? = null,
    @JsonProperty("content_ratings") val contentRatings: TmdbContentRatingsEnvelope? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbReleaseDatesEnvelope(
    @JsonProperty("results") val results: List<TmdbReleaseCountry>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbReleaseCountry(
    @JsonProperty("iso_3166_1") val iso31661: String? = null,
    @JsonProperty("release_dates") val releaseDates: List<TmdbReleaseDateEntry>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbReleaseDateEntry(
    @JsonProperty("certification") val certification: String? = null,
    @JsonProperty("type") val type: Int? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbContentRatingsEnvelope(
    @JsonProperty("results") val results: List<TmdbContentRatingEntry>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbContentRatingEntry(
    @JsonProperty("iso_3166_1") val iso31661: String? = null,
    @JsonProperty("rating") val rating: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbSeasonSummary(
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("episode_count") val episodeCount: Int? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("air_date") val airDate: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbSeasonDetailResponse(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("episodes") val episodes: List<TmdbEpisodeItem>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbEpisodeItem(
    @JsonProperty("episode_number") val episodeNumber: Int? = null,
    @JsonProperty("season_number") val seasonNumber: Int? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("overview") val overview: String? = null,
    @JsonProperty("still_path") val stillPath: String? = null,
    @JsonProperty("air_date") val airDate: String? = null,
    @JsonProperty("vote_average") val voteAverage: Double? = null,
    @JsonProperty("vote_count") val voteCount: Int? = null,
    @JsonProperty("runtime") val runtime: Int? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbCreditsResponse(
    @JsonProperty("cast") val cast: List<TmdbCastPerson>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbCastPerson(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("profile_path") val profilePath: String? = null,
    @JsonProperty("character") val character: String? = null,
    @JsonProperty("order") val order: Int? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbAggregateCreditsResponse(
    @JsonProperty("cast") val cast: List<TmdbAggregateCastPerson>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbAggregateCastPerson(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("profile_path") val profilePath: String? = null,
    @JsonProperty("order") val order: Int? = null,
    @JsonProperty("roles") val roles: List<TmdbAggregateRole>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbAggregateRole(
    @JsonProperty("character") val character: String? = null,
    @JsonProperty("episode_count") val episodeCount: Int? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbFindResponse(
    @JsonProperty("movie_results") val movieResults: List<TmdbSearchItem>? = null,
    @JsonProperty("tv_results") val tvResults: List<TmdbSearchItem>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbSearchResponse(
    @JsonProperty("results") val results: List<TmdbSearchItem>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class TmdbSearchItem(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CinemetaResponse(
    @JsonProperty("meta") val meta: CinemetaMeta? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CinemetaMeta(
    @JsonProperty("imdbRating") val imdbRating: String? = null,
    @JsonProperty("videos") val videos: List<CinemetaVideoItem>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CinemetaVideoItem(
    @JsonProperty("season") val season: Int? = null,
    @JsonProperty("episode") val episode: Int? = null,
    @JsonProperty("number") val number: Int? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("thumbnail") val thumbnail: String? = null,
    @JsonProperty("overview") val overview: String? = null,
    @JsonProperty("released") val released: String? = null,
)
