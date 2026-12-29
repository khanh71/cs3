package com.lotusstream.sources.kkphim

import com.lagradost.cloudstream3.LoadResponse
import com.lotusstream.NguonCApi
import com.lotusstream.NguonCParser
import com.lotusstream.NguonCParser.toLoadResponse
import com.lotusstream.adapter.AdapterBackedProvider

/**
 * Cloudstream Provider for KKPhim (`https://kkphim1.com` / `https://phimapi.com`).
 *
 * Preserves KKPhim-specific detail metadata (`tmdb.vote_average`, `tmdb.vote_count`, `trailer_url`,
 * `actor`, `director`) directly from `/phim/{slug}` and skips external TMDB/Cinemeta HTTP requests
 * for single movies (`Phim lẻ`) that already supply rating, synopsis, cast, and images.
 */
class KKPhimProvider(
    val kkPhimAdapter: KKPhimAdapter = KKPhimAdapter(),
    val kkPhimResolver: KKPhimStreamResolver = KKPhimStreamResolver(siteUrl = kkPhimAdapter.siteUrl),
    enrichmentApi: NguonCApi = NguonCApi(),
) : AdapterBackedProvider(
    adapter = kkPhimAdapter,
    streamResolver = kkPhimResolver,
    enrichmentApi = enrichmentApi,
) {
    init {
        kkPhimAdapter.bindHintSink(enrichmentApi)
    }

    override suspend fun load(url: String): LoadResponse? {
        // Only prewarm TMDB when list hint indicates a TV Series (single movies already carry full metadata on KKPhim)
        enrichmentApi.prewarmExternalMetaBySlug(
            slugOrUrl = url,
            sourceSiteUrl = kkPhimAdapter.siteUrl,
            sourceApiBaseUrl = kkPhimAdapter.apiBaseUrl,
            seriesOnly = true,
        )
        val bundle = kkPhimAdapter.getFilmDetailBundle(url) ?: return null
        val detail = bundle.detailResponse.movie ?: return null
        val extra = bundle.extra
        val preparsed = NguonCParser.preparseDetail(detail, tmdbTypeHint = extra.tmdbType)

        val apiScore = extra.voteAverage?.takeIf {
            it in 0.1..10.0 && (extra.voteCount == null || extra.voteCount > 0)
        }
        val hasDescription = NguonCParser.cleanHtmlDescription(detail.description) != null
        val hasActors = extra.actors.isNotEmpty()
        val hasImages = !detail.thumbUrl.isNullOrBlank() || !detail.posterUrl.isNullOrBlank()

        val skipExternalEnrichment = !preparsed.isSeries &&
            apiScore != null &&
            hasDescription &&
            hasActors &&
            hasImages

        val externalMeta = if (skipExternalEnrichment) {
            null
        } else {
            enrichmentApi.fetchExternalMeta(
                detail = detail,
                isSeries = preparsed.isSeries,
                preparsed = preparsed,
                externalRefs = NguonCParser.SourceExternalRefs(
                    tmdbId = extra.tmdbId,
                    tmdbType = extra.tmdbType,
                    tmdbSeason = extra.tmdbSeason,
                    imdbId = extra.imdbId,
                    knownScoreOutOf10 = apiScore,
                ),
            )
        }

        val fallbackActors = NguonCParser.buildActorDataFromNames(
            actors = extra.actors,
            directors = extra.directors,
        )

        return toLoadResponse(
            detail = detail,
            externalMeta = externalMeta,
            preparsed = preparsed,
            tmdbId = extra.tmdbId,
            imdbId = extra.imdbId,
            trailerUrl = extra.trailerUrl,
            fallbackScoreOutOf10 = apiScore,
            extraActors = fallbackActors,
        )
    }
}
