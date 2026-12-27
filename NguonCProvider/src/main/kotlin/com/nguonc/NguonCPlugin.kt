package com.nguonc

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.nguonc.sources.kkphim.KKPhimAdapter
import com.nguonc.sources.kkphim.KKPhimProvider
import com.nguonc.sources.kkphim.KKPhimStreamResolver

@CloudstreamPlugin
class NguonCPlugin : Plugin() {
    private var activeApi: NguonCApi? = null
    private var activeResolver: NguonCResolver? = null
    private var activeKKPhimAdapter: KKPhimAdapter? = null
    private var activeKKPhimResolver: KKPhimStreamResolver? = null

    override fun load(context: Context) {
        LocalHlsProxy.start()
        val api = NguonCApi()
        val resolver = NguonCResolver()
        val kkPhimAdapter = KKPhimAdapter()
        val kkPhimResolver = KKPhimStreamResolver(siteUrl = kkPhimAdapter.siteUrl)

        activeApi = api
        activeResolver = resolver
        activeKKPhimAdapter = kkPhimAdapter
        activeKKPhimResolver = kkPhimResolver

        registerExtractorAPI(StreamCExtractor(resolver))
        registerMainAPI(NguonCProvider(api = api, resolver = resolver))
        registerMainAPI(
            KKPhimProvider(
                kkPhimAdapter = kkPhimAdapter,
                kkPhimResolver = kkPhimResolver,
                enrichmentApi = api,
            )
        )
    }

    override fun beforeUnload() {
        LocalHlsProxy.unregisterAdapter(KKPhimAdapter.SOURCE_ID)
        LocalHlsProxy.stop()
        activeKKPhimResolver?.close()
        activeKKPhimAdapter?.close()
        activeResolver?.close()
        activeApi?.close()
        activeKKPhimResolver = null
        activeKKPhimAdapter = null
        activeResolver = null
        activeApi = null
    }
}
