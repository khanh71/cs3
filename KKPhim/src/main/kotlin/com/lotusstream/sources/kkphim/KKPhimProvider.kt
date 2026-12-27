package com.lotusstream.sources.kkphim

import com.lotusstream.NguonCApi
import com.lotusstream.adapter.AdapterBackedProvider

/**
 * Cloudstream Provider for KKPhim (`https://kkphim1.com` / `https://phimapi.com`).
 *
 * Built strictly on the Source Adapter architecture (`SOURCE_ADAPTER_GUIDE.md`), sharing 100% of
 * `NguonCParser`, `LocalHlsProxy /poster` badge rendering, TMDB/Cinemeta metadata enrichment,
 * server priority ordering, and ExoPlayer playback experience with `NguonCProvider`.
 */
class KKPhimProvider(
    val kkPhimAdapter: KKPhimAdapter = KKPhimAdapter(),
    val kkPhimResolver: KKPhimStreamResolver = KKPhimStreamResolver(siteUrl = kkPhimAdapter.siteUrl),
    enrichmentApi: NguonCApi = NguonCApi(),
) : AdapterBackedProvider(
    adapter = kkPhimAdapter,
    streamResolver = kkPhimResolver,
    enrichmentApi = enrichmentApi,
)
