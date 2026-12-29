package com.lotusstream.sources.khophim

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lotusstream.LocalHlsProxy
import com.lotusstream.PosterBadgeOverlay

@CloudstreamPlugin
class KhoPhimPlugin : Plugin() {

    private var activeApi: KhoPhimApi? = null
    private var activeResolver: KhoPhimResolver? = null
    private var activeEnricher: KhoPhimEnricher? = null
    private var activeProvider: KhoPhimProvider? = null

    override fun load(context: Context) {
        KhoPhimConfig.bindContext(context)
        PosterBadgeOverlay.install(context, KhoPhimParser.SOURCE_ID)
        LocalHlsProxy.configurePreferredPort(LocalHlsProxy.PORT_KHOPHIM)
        KhoPhimConfig.prewarmCredentialsAsync()

        val api = KhoPhimApi()
        val resolver = KhoPhimResolver(siteUrl = api.siteUrl)
        val enricher = KhoPhimEnricher()
        val provider = KhoPhimProvider(api = api, resolver = resolver, enricher = enricher)

        activeApi = api
        activeResolver = resolver
        activeEnricher = enricher
        activeProvider = provider

        openSettings = { activityCtx ->
            showKhoPhimSettingsDialog(activityCtx)
        }

        registerExtractorAPI(KhoPhimStreamExtractor(resolver))
        registerMainAPI(provider)
    }

    override fun beforeUnload() {
        PosterBadgeOverlay.uninstall(KhoPhimParser.SOURCE_ID)
        KhoPhimStreamProxy.stop()
        LocalHlsProxy.stop()
        activeProvider?.close()
        activeEnricher?.close()
        activeResolver?.close()
        activeApi?.close()
        activeProvider = null
        activeEnricher = null
        activeResolver = null
        activeApi = null
    }

    /**
     * Programmatic Android Settings dialog (requires zero XML resources so `requiresResources = false` holds).
     * Allows publishers/users to set or clear a custom Publisher API Bearer token and API Base URL.
     */
    private fun showKhoPhimSettingsDialog(context: Context) {
        val density = context.resources.displayMetrics.density
        val pad = (18 * density).toInt()
        val gap = (10 * density).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad / 2)
        }

        val keyLabel = TextView(context).apply {
            text = "Publisher API Key (để trống để tự động dùng khóa công khai từ khophim.top):"
        }
        val keyInput = EditText(context).apply {
            hint = "pk_live_..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setSingleLine(true)
            setText(KhoPhimConfig.getUserConfiguredApiKey(context).orEmpty())
        }

        val baseLabel = TextView(context).apply {
            text = "API Base URL (tuỳ chọn):"
            setPadding(0, gap, 0, 0)
        }
        val baseInput = EditText(context).apply {
            hint = KhoPhimConfig.DEFAULT_API_BASE_URL
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setText(KhoPhimConfig.getUserConfiguredApiBaseUrl(context).orEmpty())
        }

        container.addView(keyLabel)
        container.addView(keyInput)
        container.addView(baseLabel)
        container.addView(baseInput)

        AlertDialog.Builder(context)
            .setTitle("Cấu hình KhoPhim API")
            .setView(container)
            .setPositiveButton("Lưu") { _, _ ->
                KhoPhimConfig.setUserConfiguredApiKey(context, keyInput.text?.toString())
                KhoPhimConfig.setUserConfiguredApiBaseUrl(context, baseInput.text?.toString())
                activeApi?.clearCache()
                Toast.makeText(context, "Đã lưu cấu hình KhoPhim", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Mặc định") { _, _ ->
                KhoPhimConfig.setUserConfiguredApiKey(context, null)
                KhoPhimConfig.setUserConfiguredApiBaseUrl(context, null)
                KhoPhimConfig.invalidateDiscoveredPublicKey()
                activeApi?.clearCache()
                KhoPhimConfig.prewarmCredentialsAsync()
                Toast.makeText(context, "Đã khôi phục cấu hình mặc định", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Huỷ", null)
            .show()
    }
}
