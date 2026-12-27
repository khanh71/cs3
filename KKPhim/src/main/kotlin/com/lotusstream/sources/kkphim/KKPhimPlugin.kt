package com.lotusstream.sources.kkphim

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lotusstream.LocalHlsProxy
import com.lotusstream.NguonCApi

@CloudstreamPlugin
class KKPhimPlugin : Plugin() {
    private var activeEnrichmentApi: NguonCApi? = null
    private var activeKKPhimAdapter: KKPhimAdapter? = null
    private var activeKKPhimResolver: KKPhimStreamResolver? = null

    override fun load(context: Context) {
        LocalHlsProxy.start()
        val enrichmentApi = NguonCApi()
        val kkPhimAdapter = KKPhimAdapter()
        val kkPhimResolver = KKPhimStreamResolver(siteUrl = kkPhimAdapter.siteUrl)

        activeEnrichmentApi = enrichmentApi
        activeKKPhimAdapter = kkPhimAdapter
        activeKKPhimResolver = kkPhimResolver

        registerMainAPI(
            KKPhimProvider(
                kkPhimAdapter = kkPhimAdapter,
                kkPhimResolver = kkPhimResolver,
                enrichmentApi = enrichmentApi,
            )
        )
    }

    override fun beforeUnload() {
        LocalHlsProxy.unregisterAdapter(KKPhimAdapter.SOURCE_ID)
        LocalHlsProxy.stop()
        activeKKPhimResolver?.close()
        activeKKPhimAdapter?.close()
        activeEnrichmentApi?.close()
        activeKKPhimResolver = null
        activeKKPhimAdapter = null
        activeEnrichmentApi = null
    }
}
