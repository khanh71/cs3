package com.lotusstream.sources.vsmov

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lotusstream.FastHttpClient
import com.lotusstream.LocalHlsProxy
import com.lotusstream.NguonCApi
import com.lotusstream.PosterBadgeOverlay

@CloudstreamPlugin
class VSMOVPlugin : Plugin() {
    private var activeEnrichmentApi: NguonCApi? = null
    private var activeVsmovAdapter: VSMOVAdapter? = null
    private var activeVsmovResolver: VSMOVStreamResolver? = null
    private var activeProvider: VSMOVProvider? = null

    override fun load(context: Context) {
        FastHttpClient.bindApplicationContext(context)
        PosterBadgeOverlay.install(context, VSMOVAdapter.SOURCE_ID)
        LocalHlsProxy.configurePreferredPort(LocalHlsProxy.PORT_VSMOV)

        val enrichmentApi = NguonCApi()
        val vsmovAdapter = VSMOVAdapter()
        val vsmovResolver = VSMOVStreamResolver(siteUrl = vsmovAdapter.siteUrl)
        val provider = VSMOVProvider(
            vsmovAdapter = vsmovAdapter,
            vsmovResolver = vsmovResolver,
            enrichmentApi = enrichmentApi,
        )

        activeEnrichmentApi = enrichmentApi
        activeVsmovAdapter = vsmovAdapter
        activeVsmovResolver = vsmovResolver
        activeProvider = provider

        registerExtractorAPI(StreamVsmovExtractor(vsmovResolver))
        registerMainAPI(provider)
    }

    override fun beforeUnload() {
        PosterBadgeOverlay.uninstall(VSMOVAdapter.SOURCE_ID)
        VSMOVStreamProxy.stop()
        LocalHlsProxy.stop()
        activeProvider?.close()
        activeVsmovResolver?.close()
        activeVsmovAdapter?.close()
        activeEnrichmentApi?.close()
        activeProvider = null
        activeVsmovResolver = null
        activeVsmovAdapter = null
        activeEnrichmentApi = null
    }
}
