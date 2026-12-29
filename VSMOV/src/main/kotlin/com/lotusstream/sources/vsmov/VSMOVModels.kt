package com.lotusstream.sources.vsmov

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.JsonDeserializer
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import com.lotusstream.FastHttpClient
import com.lotusstream.RelaxedCleanStringDeserializer

/**
 * Compact Jackson DTOs for official VSMOV REST API (`https://vsmov.com/api`, documented at `https://vsmov.com/api-document`).
 *
 * Uses zero `JsonNode` AST trees: polymorphic image fields (`"poster_url": {}`) and flexible API subtitle
 * fields (`"subtitle"` as String, Array, Object, or language-code Map) are deserialized directly from
 * Jackson's streaming [JsonParser] via [RelaxedCleanStringDeserializer] and [VsmovSubtitleListDeserializer].
 */
class VsmovSubtitleListDeserializer : JsonDeserializer<List<VSMOVSubtitleTrackDto>?>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext?): List<VSMOVSubtitleTrackDto>? {
        val out = ArrayList<VSMOVSubtitleTrackDto>(2)
        collectFromParser(p, p.currentToken, out)
        return out.ifEmpty { null }
    }

    companion object {
        internal fun collectFromParser(
            p: JsonParser,
            tok: JsonToken?,
            out: MutableList<VSMOVSubtitleTrackDto>,
        ) {
            when (tok) {
                null, JsonToken.VALUE_NULL -> return
                JsonToken.VALUE_STRING -> {
                    val url = p.text?.trim()
                    if (!url.isNullOrEmpty() && !url.equals("null", ignoreCase = true)) {
                        out.add(VSMOVSubtitleTrackDto(url = url))
                    }
                }
                JsonToken.START_ARRAY -> {
                    while (true) {
                        val elemTok = p.nextToken() ?: break
                        if (elemTok == JsonToken.END_ARRAY) break
                        collectFromParser(p, elemTok, out)
                    }
                }
                JsonToken.START_OBJECT -> {
                    var name: String? = null
                    var label: String? = null
                    var type: String? = null
                    var url: String? = null
                    var file: String? = null
                    var src: String? = null
                    var code: String? = null
                    var lang: String? = null
                    var srclang: String? = null
                    var filename: String? = null
                    var mapPairs: ArrayList<Pair<String, String>>? = null

                    while (p.nextToken() != JsonToken.END_OBJECT) {
                        val field = p.currentName ?: continue
                        val valTok = p.nextToken() ?: break
                        val strVal = FastHttpClient.readNullableCleanString(p, valTok) ?: continue
                        when (field) {
                            "name" -> name = strVal
                            "label" -> label = strVal
                            "type" -> type = strVal
                            "url" -> url = strVal
                            "file" -> file = strVal
                            "src" -> src = strVal
                            "code" -> code = strVal
                            "lang" -> lang = strVal
                            "srclang" -> srclang = strVal
                            "filename" -> filename = strVal
                            else -> {
                                val list = mapPairs ?: ArrayList<Pair<String, String>>(2).also { mapPairs = it }
                                list.add(field to strVal)
                            }
                        }
                    }

                    if (url != null || file != null || src != null) {
                        out.add(
                            VSMOVSubtitleTrackDto(
                                name = name,
                                label = label,
                                type = type,
                                url = url,
                                file = file,
                                src = src,
                                code = code,
                                lang = lang,
                                srclang = srclang,
                                filename = filename,
                            )
                        )
                    } else if (!mapPairs.isNullOrEmpty()) {
                        // Support map form {"vie": "https://.../vi.vtt", "eng": "https://.../en.vtt"}
                        for ((k, u) in mapPairs) {
                            out.add(VSMOVSubtitleTrackDto(code = k, url = u))
                        }
                    }
                }
                else -> {}
            }
        }
    }
}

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
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("origin_name") val originName: String? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("content") val content: String? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("poster_url")
    @JsonDeserialize(using = RelaxedCleanStringDeserializer::class)
    val posterUrl: String? = null,
    @JsonProperty("thumb_url")
    @JsonDeserialize(using = RelaxedCleanStringDeserializer::class)
    val thumbUrl: String? = null,
    @JsonProperty("trailer_url")
    @JsonDeserialize(using = RelaxedCleanStringDeserializer::class)
    val trailerUrl: String? = null,
    @JsonProperty("time") val time: String? = null,
    @JsonProperty("episode_current") val episodeCurrent: String? = null,
    @JsonProperty("episode_total") val episodeTotal: Any? = null,
    @JsonProperty("quality") val quality: String? = null,
    @JsonProperty("lang") val lang: String? = null,
    @JsonProperty("year") val year: Any? = null,
    @JsonProperty("actor") val actor: List<String>? = null,
    @JsonProperty("director") val director: List<String>? = null,
    @JsonProperty("category") val category: List<VSMOVTaxonomyItem>? = null,
    @JsonProperty("country") val country: List<VSMOVTaxonomyItem>? = null,
    @JsonProperty("tmdb") val tmdb: VSMOVTmdbDto? = null,
    @JsonProperty("imdb") val imdb: VSMOVImdbDto? = null,
    @JsonProperty("episodes") val episodes: List<VSMOVServerDto>? = null,
    @JsonProperty("subtitle")
    @JsonDeserialize(using = VsmovSubtitleListDeserializer::class)
    val subtitle: List<VSMOVSubtitleTrackDto>? = null,
    @JsonProperty("sub")
    @JsonDeserialize(using = VsmovSubtitleListDeserializer::class)
    val sub: List<VSMOVSubtitleTrackDto>? = null,
    @JsonProperty("subtitles")
    @JsonDeserialize(using = VsmovSubtitleListDeserializer::class)
    val subtitles: List<VSMOVSubtitleTrackDto>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class VSMOVTaxonomyItem(
    @JsonProperty("id") val id: Any? = null,
    @JsonProperty("_id") val underscoreId: Any? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("thumb_url")
    @JsonDeserialize(using = RelaxedCleanStringDeserializer::class)
    val thumbUrl: String? = null,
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
    @JsonProperty("link_embed")
    @JsonDeserialize(using = RelaxedCleanStringDeserializer::class)
    val linkEmbed: String? = null,
    @JsonProperty("embed")
    @JsonDeserialize(using = RelaxedCleanStringDeserializer::class)
    val embed: String? = null,
    @JsonProperty("link_m3u8")
    @JsonDeserialize(using = RelaxedCleanStringDeserializer::class)
    val linkM3u8: String? = null,
    @JsonProperty("subtitle")
    @JsonDeserialize(using = VsmovSubtitleListDeserializer::class)
    val subtitle: List<VSMOVSubtitleTrackDto>? = null,
    @JsonProperty("sub")
    @JsonDeserialize(using = VsmovSubtitleListDeserializer::class)
    val sub: List<VSMOVSubtitleTrackDto>? = null,
    @JsonProperty("subtitles")
    @JsonDeserialize(using = VsmovSubtitleListDeserializer::class)
    val subtitles: List<VSMOVSubtitleTrackDto>? = null,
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
 * Extended link payload for VSMOV playback, backwards-compatible with [com.lotusstream.FilmLinkPayload]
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
