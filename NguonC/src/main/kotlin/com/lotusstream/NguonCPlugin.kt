package com.lotusstream

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class NguonCPlugin : Plugin() {
    private var activeApi: NguonCApi? = null
    private var activeResolver: NguonCResolver? = null
    private var activeProvider: NguonCProvider? = null

    override fun load(context: Context) {
        FastHttpClient.bindApplicationContext(context)
        PosterBadgeOverlay.install(context, PLUGIN_ID)
        LocalHlsProxy.configurePreferredPort(LocalHlsProxy.PORT_NGUONC)
        val api = NguonCApi()
        val resolver = NguonCResolver()
        val provider = NguonCProvider(api = api, resolver = resolver)
        activeApi = api
        activeResolver = resolver
        activeProvider = provider

        registerExtractorAPI(StreamCExtractor(resolver))
        registerMainAPI(provider)
    }

    override fun beforeUnload() {
        PosterBadgeOverlay.uninstall(PLUGIN_ID)
        LocalHlsProxy.stop()
        activeProvider?.close()
        activeResolver?.close()
        activeApi?.close()
        FastHttpClient.unbindApplicationContext()
        activeProvider = null
        activeResolver = null
        activeApi = null
    }

    companion object {
        private const val PLUGIN_ID = "nguonc"
    }
}
