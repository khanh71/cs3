package com.lotusstream.sources.vsmov

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lotusstream.LocalHlsProxy
import com.lotusstream.NguonCApi

@CloudstreamPlugin
class VSMOVPlugin : Plugin() {
    private var activeEnrichmentApi: NguonCApi? = null
    private var activeVsmovAdapter: VSMOVAdapter? = null
    private var activeVsmovResolver: VSMOVStreamResolver? = null

    override fun load(context: Context) {
        LocalHlsProxy.start()
        VSMOVStreamProxy.start()

        val enrichmentApi = NguonCApi()
        val vsmovAdapter = VSMOVAdapter()
        val vsmovResolver = VSMOVStreamResolver(siteUrl = vsmovAdapter.siteUrl)

        activeEnrichmentApi = enrichmentApi
        activeVsmovAdapter = vsmovAdapter
        activeVsmovResolver = vsmovResolver

        registerExtractorAPI(StreamVsmovExtractor(vsmovResolver))
        registerMainAPI(
            VSMOVProvider(
                vsmovAdapter = vsmovAdapter,
                vsmovResolver = vsmovResolver,
                enrichmentApi = enrichmentApi,
            )
        )
    }

    override fun beforeUnload() {
        LocalHlsProxy.unregisterAdapter(VSMOVAdapter.SOURCE_ID)
        VSMOVStreamProxy.stop()
        LocalHlsProxy.stop()
        activeVsmovResolver?.close()
        activeVsmovAdapter?.close()
        activeEnrichmentApi?.close()
        activeVsmovResolver = null
        activeVsmovAdapter = null
        activeEnrichmentApi = null
    }
}
