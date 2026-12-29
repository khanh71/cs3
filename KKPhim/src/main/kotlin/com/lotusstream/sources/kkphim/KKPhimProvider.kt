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
        // Only prewarm TMDB when `/phim/{slug}` is not already cached in memory;
        // keep a handle so any mismatched speculative prewarm is cancelled immediately upon detail arrival.
        val cachedBundle = kkPhimAdapter.getCachedFilmDetailBundle(url)
        val prewarmHandle = if (cachedBundle == null) {
            enrichmentApi.prewarmExternalMetaBySlug(
                slugOrUrl = url,
                sourceSiteUrl = kkPhimAdapter.siteUrl,
                sourceApiBaseUrl = kkPhimAdapter.apiBaseUrl,
                seriesOnly = true,
            )
        } else {
            null
        }

        val bundle = cachedBundle ?: kkPhimAdapter.getFilmDetailBundle(url)
        if (bundle == null) {
            prewarmHandle?.cancel()
            return null
        }
        val detail = bundle.detailResponse.movie
        if (detail == null) {
            prewarmHandle?.cancel()
            return null
        }
        val extra = bundle.extra
        val preparsed = NguonCParser.preparseDetail(detail, tmdbTypeHint = extra.tmdbType)

        val apiScore = extra.voteAverage?.takeIf {
            it in 0.1..10.0 && (extra.voteCount == null || extra.voteCount > 0)
        }
        val hasDescription = NguonCParser.cleanHtmlDescription(detail.description) != null
        val hasActors = extra.actors.isNotEmpty()
        val tmdbId = extra.tmdbId?.takeIf { it > 0 }
        val hasImages = !detail.thumbUrl.isNullOrBlank() || !detail.posterUrl.isNullOrBlank()

        val skipExternalEnrichment = !preparsed.isSeries &&
            apiScore != null &&
            hasDescription &&
            (hasActors || tmdbId != null) &&
            hasImages

        val externalMeta = if (skipExternalEnrichment) {
            if (prewarmHandle != null &&
                (prewarmHandle.kind != NguonCApi.PrewarmKind.MOVIE_CREDITS_ONLY || prewarmHandle.tmdbId != (tmdbId ?: 0))
            ) {
                prewarmHandle.cancel()
            }
            if (tmdbId != null) {
                val tmdbActors = enrichmentApi.fetchTmdbCastOnly(
                    tmdbId = tmdbId,
                    isSeries = false,
                    tmdbType = extra.tmdbType,
                )
                if (tmdbActors.isNotEmpty()) NguonCParser.ExternalMeta(actors = tmdbActors) else null
            } else {
                null
            }
        } else {
            if (prewarmHandle != null) {
                val mismatched = prewarmHandle.kind == NguonCApi.PrewarmKind.MOVIE_CREDITS_ONLY ||
                    (!preparsed.isSeries && prewarmHandle.kind == NguonCApi.PrewarmKind.FULL_SERIES_BUNDLE)
                if (mismatched) {
                    prewarmHandle.cancel()
                }
            }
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

        return toLoadResponse(
            detail = detail,
            externalMeta = externalMeta,
            preparsed = preparsed,
            tmdbId = extra.tmdbId,
            imdbId = extra.imdbId,
            trailerUrl = extra.trailerUrl,
            fallbackScoreOutOf10 = apiScore,
            cleanActorNames = extra.actors,
            cleanDirectorNames = extra.directors,
        )
    }
}
