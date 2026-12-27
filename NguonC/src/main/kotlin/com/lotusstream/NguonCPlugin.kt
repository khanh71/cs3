package com.lotusstream

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class NguonCPlugin : Plugin() {
    private var activeApi: NguonCApi? = null
    private var activeResolver: NguonCResolver? = null

    override fun load(context: Context) {
        LocalHlsProxy.start()
        val api = NguonCApi()
        val resolver = NguonCResolver()
        activeApi = api
        activeResolver = resolver

        registerExtractorAPI(StreamCExtractor(resolver))
        registerMainAPI(NguonCProvider(api = api, resolver = resolver))
    }

    override fun beforeUnload() {
        LocalHlsProxy.stop()
        activeResolver?.close()
        activeApi?.close()
        activeResolver = null
        activeApi = null
    }
}
