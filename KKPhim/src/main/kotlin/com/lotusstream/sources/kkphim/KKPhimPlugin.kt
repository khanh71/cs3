package com.lotusstream.sources.kkphim

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lotusstream.FastHttpClient
import com.lotusstream.LocalHlsProxy
import com.lotusstream.NguonCApi
import com.lotusstream.PosterBadgeOverlay

@CloudstreamPlugin
class KKPhimPlugin : Plugin() {
    private var activeEnrichmentApi: NguonCApi? = null
    private var activeKKPhimAdapter: KKPhimAdapter? = null
    private var activeKKPhimResolver: KKPhimStreamResolver? = null
    private var activeProvider: KKPhimProvider? = null

    override fun load(context: Context) {
        FastHttpClient.bindApplicationContext(context)
        PosterBadgeOverlay.install(context, KKPhimAdapter.SOURCE_ID)
        LocalHlsProxy.configurePreferredPort(LocalHlsProxy.PORT_KKPHIM)
        val enrichmentApi = NguonCApi()
        val kkPhimAdapter = KKPhimAdapter()
        val kkPhimResolver = KKPhimStreamResolver(siteUrl = kkPhimAdapter.siteUrl)
        val provider = KKPhimProvider(
            kkPhimAdapter = kkPhimAdapter,
            kkPhimResolver = kkPhimResolver,
            enrichmentApi = enrichmentApi,
        )

        activeEnrichmentApi = enrichmentApi
        activeKKPhimAdapter = kkPhimAdapter
        activeKKPhimResolver = kkPhimResolver
        activeProvider = provider

        registerMainAPI(provider)
    }

    override fun beforeUnload() {
        PosterBadgeOverlay.uninstall(KKPhimAdapter.SOURCE_ID)
        LocalHlsProxy.stop()
        activeProvider?.close()
        activeKKPhimResolver?.close()
        activeKKPhimAdapter?.close()
        activeEnrichmentApi?.close()
        FastHttpClient.unbindApplicationContext()
        activeProvider = null
        activeKKPhimResolver = null
        activeKKPhimAdapter = null
        activeEnrichmentApi = null
    }
}
