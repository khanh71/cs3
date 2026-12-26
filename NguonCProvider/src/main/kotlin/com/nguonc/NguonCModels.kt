package com.nguonc

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.JsonNode

@JsonIgnoreProperties(ignoreUnknown = true)
data class NguonCListResponse(
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("message") val message: String? = null,
    @JsonProperty("paginate") val paginate: NguonCPaginate? = null,
    @JsonProperty("cat") val cat: NguonCCatalogMeta? = null,
    @JsonProperty("items") val items: List<NguonCFilmItem>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NguonCDetailResponse(
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("message") val message: String? = null,
    @JsonProperty("movie") val movie: NguonCMovieDetail? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NguonCPaginate(
    @JsonProperty("current_page") val currentPage: Int? = null,
    @JsonProperty("total_page") val totalPage: Int? = null,
    @JsonProperty("total_items") val totalItems: Int? = null,
    @JsonProperty("items_per_page") val itemsPerPage: Int? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NguonCCatalogMeta(
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("slug") val slug: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NguonCTmdbInfo(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("season") val season: Int? = null,
    @JsonProperty("url") val url: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NguonCImdbInfo(
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("url") val url: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NguonCFilmItem(
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("thumb_url") val thumbUrl: String? = null,
    @JsonProperty("thumb_url_webp") val thumbUrlWebp: String? = null,
    @JsonProperty("poster_url") val posterUrl: String? = null,
    @JsonProperty("poster_url_webp") val posterUrlWebp: String? = null,
    @JsonProperty("created") val created: String? = null,
    @JsonProperty("modified") val modified: String? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("total_episodes") val totalEpisodes: Any? = null,
    @JsonProperty("current_episode") val currentEpisode: String? = null,
    @JsonProperty("time") val time: String? = null,
    @JsonProperty("quality") val quality: String? = null,
    @JsonProperty("language") val language: String? = null,
    @JsonProperty("director") val director: String? = null,
    @JsonProperty("casts") val casts: String? = null,
    @JsonProperty("year") val year: Any? = null,
    @JsonProperty("tmdb") val tmdb: NguonCTmdbInfo? = null,
    @JsonProperty("imdb") val imdb: NguonCImdbInfo? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NguonCMovieDetail(
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("thumb_url") val thumbUrl: String? = null,
    @JsonProperty("thumb_url_webp") val thumbUrlWebp: String? = null,
    @JsonProperty("poster_url") val posterUrl: String? = null,
    @JsonProperty("poster_url_webp") val posterUrlWebp: String? = null,
    @JsonProperty("created") val created: String? = null,
    @JsonProperty("modified") val modified: String? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("total_episodes") val totalEpisodes: Any? = null,
    @JsonProperty("current_episode") val currentEpisode: String? = null,
    @JsonProperty("time") val time: String? = null,
    @JsonProperty("quality") val quality: String? = null,
    @JsonProperty("language") val language: String? = null,
    @JsonProperty("director") val director: String? = null,
    @JsonProperty("casts") val casts: String? = null,
    @JsonProperty("year") val year: Any? = null,
    /**
     * Kept as JsonNode because PHP backends may return an object keyed by "1".."4"
     * OR an empty JSON array `[]` when no categories are assigned.
     */
    @JsonProperty("category") val category: JsonNode? = null,
    @JsonProperty("tmdb") val tmdb: NguonCTmdbInfo? = null,
    @JsonProperty("imdb") val imdb: NguonCImdbInfo? = null,
    @JsonProperty("episodes") val episodes: List<NguonCEpisodeServer>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NguonCEpisodeServer(
    @JsonProperty("server_name") val serverName: String? = null,
    @JsonProperty("items") val items: List<NguonCEpisodeItem>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NguonCEpisodeItem(
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("embed") val embed: String? = null,
    @JsonProperty("m3u8") val m3u8: String? = null,
)

/**
 * Serialized into Episode.data / MovieLoadResponse.dataUrl for loadLinks().
 * Preserves original episode name, episode slug, movie slug, quality hint, and all server sources.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class NguonCLinkPayload(
    @JsonProperty("movieSlug") val movieSlug: String,
    @JsonProperty("quality") val quality: String? = null,
    @JsonProperty("sources") val sources: List<NguonCServerSource> = emptyList(),
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class NguonCServerSource(
    @JsonProperty("serverName") val serverName: String,
    @JsonProperty("episodeName") val episodeName: String,
    @JsonProperty("episodeSlug") val episodeSlug: String,
    @JsonProperty("embed") val embed: String? = null,
    @JsonProperty("m3u8") val m3u8: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class StreamCBootstrapSeed(
    @JsonProperty("api") val api: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class StreamCBootstrapEnvelope(
    @JsonProperty("format") val format: String? = null,
    @JsonProperty("iv") val iv: String? = null,
    @JsonProperty("data") val data: String? = null,
    @JsonProperty("video") val video: String? = null,
    @JsonProperty("turnstileEnabled") val turnstileEnabled: Boolean? = null,
    @JsonProperty("preissued") val preissued: StreamCPreissued? = null,
    @JsonProperty("tracks") val tracks: List<StreamCSubtitleTrack>? = null,
    @JsonProperty("subtitles") val subtitles: List<StreamCSubtitleTrack>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class StreamCPreissued(
    @JsonProperty("playlist") val playlist: String? = null,
    @JsonProperty("playlistFormat") val playlistFormat: String? = null,
    @JsonProperty("issuedAt") val issuedAt: Long? = null,
    @JsonProperty("expiresAt") val expiresAt: Long? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class StreamCSubtitleTrack(
    @JsonProperty("file") val file: String? = null,
    @JsonProperty("label") val label: String? = null,
    @JsonProperty("kind") val kind: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class StreamCLegacyObf(
    @JsonProperty("sUb") val sub: String? = null,
    @JsonProperty("hD") val hd: String? = null,
)
