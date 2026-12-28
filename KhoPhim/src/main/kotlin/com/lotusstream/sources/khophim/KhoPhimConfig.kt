package com.lotusstream.sources.khophim

import android.content.Context
import com.lotusstream.BuildConfig
import com.lotusstream.FastHttpClient
import com.lotusstream.NguonCApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * Secure configuration and Bearer token resolver for KhoPhim Publisher API.
 *
 * Resolution precedence (zero secret/sample tokens hardcoded in source code or Git):
 * 1. Explicit constructor override (for isolated unit tests or custom programmatic wiring).
 * 2. User-configured API key saved in Android `SharedPreferences` via Cloudstream Plugin Settings UI.
 * 3. Build-time / environment configuration (`BuildConfig.KHOPHIM_DEFAULT_API_KEY`, `khophim.api.key`
 *    in gitignored `local.properties`, `-PkhophimApiKey`, `KHOPHIM_API_KEY`, or `PUBLISHER_API_KEY`).
 * 4. Runtime discovery of the official public publishable key (`pk_live_*`) published on
 *    `https://khophim.top/tai-lieu-api`, cached in memory with TTL and automatically refreshed once on HTTP 401.
 */
object KhoPhimConfig {

    const val DEFAULT_SITE_URL = "https://khophim.top"
    const val DEFAULT_DOCS_URL = "https://khophim.top/tai-lieu-api"
    const val DEFAULT_API_BASE_URL = "https://kp.streamhub.solutions/publisher"
    const val DEFAULT_EMBED_ORIGIN = "https://kp.streamhub.solutions"

    private const val PREFS_NAME = "khophim_plugin_prefs"
    private const val PREF_KEY_API_TOKEN = "publisher_api_key"
    private const val PREF_KEY_API_BASE = "publisher_api_base"
    private const val PREF_KEY_DISCOVERED_PUBLIC_TOKEN = "discovered_public_api_key"
    private const val PREF_KEY_DISCOVERED_PUBLIC_TS = "discovered_public_api_key_ts"
    private const val DISCOVERED_KEY_TTL_MS = 30 * 60 * 1000L
    private const val PERSISTED_DISCOVERED_KEY_TTL_MS = 12 * 60 * 60 * 1000L

    private val PUBLIC_KEY_REGEX = Regex("""\b(pk_live_[A-Za-z0-9_-]{20,128})\b""")
    private val BEARER_REDACT_REGEX = Regex("""(?i)(Bearer\s+)[A-Za-z0-9._~+/-]+=*""")
    private val KEY_TOKEN_REDACT_REGEX = Regex("""\b(?:pk|sk)_(?:live|test)_[A-Za-z0-9_-]+""")
    private val QUERY_SECRET_REDACT_REGEX = Regex("""(?i)((?:embed_token|sig|token|api_key)=)[^&\s"']+""")

    data class ResolvedCredentials(
        val token: String,
        val isAutoDiscoveredPublicKey: Boolean,
    )

    private data class DiscoveredKeyEntry(
        val token: String,
        val expiresAtMs: Long,
    )

    @Volatile
    private var appContextRef: WeakReference<Context>? = null

    private val discoveryLock = Any()

    @Volatile
    private var cachedDiscoveredKey: DiscoveredKeyEntry? = null

    @Volatile
    private var inFlightDiscovery: Deferred<String?>? = null

    @Volatile
    private var discoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun bindContext(context: Context) {
        val appCtx = context.applicationContext ?: context
        appContextRef = WeakReference(appCtx)
        FastHttpClient.bindApplicationContext(appCtx)
        hydratePersistedDiscoveredKey(appCtx)
    }

    /**
     * Asynchronously pre-warms the public publishable key in the background during plugin load
     * so cold-start Home Page rendering never stalls waiting on `khophim.top/tai-lieu-api`.
     */
    fun prewarmCredentialsAsync() {
        if (resolveStaticApiKey(null) != null) return
        val now = System.currentTimeMillis()
        val cur = cachedDiscoveredKey
        if (cur != null && now < cur.expiresAtMs) return
        ensureDiscoveryScope().launch {
            runCatching { discoverPublicPublishableKey(DEFAULT_DOCS_URL, forceRefresh = false, httpFetcher = null) }
        }
    }

    private fun hydratePersistedDiscoveredKey(context: Context) {
        if (cachedDiscoveredKey != null) return
        runCatching {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedKey = prefs.getString(PREF_KEY_DISCOVERED_PUBLIC_TOKEN, null)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return
            val savedAt = prefs.getLong(PREF_KEY_DISCOVERED_PUBLIC_TS, 0L)
            val now = System.currentTimeMillis()
            if (savedAt > 0L && (now - savedAt) in 0 until PERSISTED_DISCOVERED_KEY_TTL_MS) {
                synchronized(discoveryLock) {
                    if (cachedDiscoveredKey == null) {
                        cachedDiscoveredKey = DiscoveredKeyEntry(
                            token = savedKey,
                            expiresAtMs = savedAt + PERSISTED_DISCOVERED_KEY_TTL_MS,
                        )
                    }
                }
            }
        }
    }

    private fun persistDiscoveredKey(key: String) {
        val ctx = appContextRef?.get() ?: return
        val now = System.currentTimeMillis()
        runCatching {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_KEY_DISCOVERED_PUBLIC_TOKEN, key)
                .putLong(PREF_KEY_DISCOVERED_PUBLIC_TS, now)
                .apply()
        }
    }

    fun getUserConfiguredApiKey(context: Context? = appContextRef?.get()): String? {
        val ctx = context ?: return null
        return runCatching {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PREF_KEY_API_TOKEN, null)
                ?.trim()
                ?.removePrefix("Bearer ")
                ?.removePrefix("bearer ")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    fun setUserConfiguredApiKey(context: Context, apiKey: String?) {
        val cleaned = apiKey?.trim()
            ?.removePrefix("Bearer ")
            ?.removePrefix("bearer ")
            ?.trim()
            .orEmpty()
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .apply {
                    if (cleaned.isEmpty()) remove(PREF_KEY_API_TOKEN) else putString(PREF_KEY_API_TOKEN, cleaned)
                }
                .apply()
        }
    }

    fun getUserConfiguredApiBaseUrl(context: Context? = appContextRef?.get()): String? {
        val ctx = context ?: return null
        return runCatching {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PREF_KEY_API_BASE, null)
                ?.trim()
                ?.trimEnd('/')
                ?.takeIf { it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }
        }.getOrNull()
    }

    fun setUserConfiguredApiBaseUrl(context: Context, baseUrl: String?) {
        val cleaned = baseUrl?.trim()?.trimEnd('/').orEmpty()
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .apply {
                    if (cleaned.isEmpty()) remove(PREF_KEY_API_BASE) else putString(PREF_KEY_API_BASE, cleaned)
                }
                .apply()
        }
    }

    fun resolveEffectiveApiBaseUrl(explicitBaseUrl: String? = null): String {
        explicitBaseUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }?.let { return it }
        getUserConfiguredApiBaseUrl()?.let { return it }
        BuildConfig.KHOPHIM_DEFAULT_API_BASE.trim().trimEnd('/').takeIf { it.isNotEmpty() }?.let { return it }
        return DEFAULT_API_BASE_URL
    }

    fun resolveStaticApiKey(explicitApiKey: String? = null): String? {
        explicitApiKey?.trim()?.takeIf { it.isNotEmpty() }?.let { return stripBearerPrefix(it) }
        getUserConfiguredApiKey()?.let { return it }
        BuildConfig.KHOPHIM_DEFAULT_API_KEY.trim().takeIf { it.isNotEmpty() }?.let { return stripBearerPrefix(it) }
        System.getProperty("khophim.api.key")?.trim()?.takeIf { it.isNotEmpty() }?.let { return stripBearerPrefix(it) }
        System.getenv("KHOPHIM_API_KEY")?.trim()?.takeIf { it.isNotEmpty() }?.let { return stripBearerPrefix(it) }
        System.getenv("PUBLISHER_API_KEY")?.trim()?.takeIf { it.isNotEmpty() }?.let { return stripBearerPrefix(it) }
        return null
    }

    /**
     * Resolves the active Bearer token without blocking the main thread or hardcoding tokens.
     */
    suspend fun resolveCredentials(
        explicitApiKey: String? = null,
        docsUrl: String = DEFAULT_DOCS_URL,
        forceRefreshDiscovery: Boolean = false,
        httpFetcher: (suspend (url: String, headers: Map<String, String>, timeoutSec: Long) -> NguonCApi.HttpResult)? = null,
    ): ResolvedCredentials? {
        // If explicitApiKey was explicitly passed (even if non-empty custom value), honor it directly without fallback
        if (explicitApiKey != null) {
            val cleaned = stripBearerPrefix(explicitApiKey)
            return if (cleaned.isNotEmpty()) {
                ResolvedCredentials(token = cleaned, isAutoDiscoveredPublicKey = false)
            } else {
                null
            }
        }

        resolveStaticApiKey(null)?.let { configured ->
            return ResolvedCredentials(token = configured, isAutoDiscoveredPublicKey = false)
        }

        val discovered = discoverPublicPublishableKey(
            docsUrl = docsUrl,
            forceRefresh = forceRefreshDiscovery,
            httpFetcher = httpFetcher,
        ) ?: return null

        return ResolvedCredentials(token = discovered, isAutoDiscoveredPublicKey = true)
    }

    fun invalidateDiscoveredPublicKey() {
        synchronized(discoveryLock) {
            cachedDiscoveredKey = null
        }
        val ctx = appContextRef?.get()
        if (ctx != null) {
            runCatching {
                ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .remove(PREF_KEY_DISCOVERED_PUBLIC_TOKEN)
                    .remove(PREF_KEY_DISCOVERED_PUBLIC_TS)
                    .apply()
            }
        }
    }

    internal fun extractPublicPublishableKeyFromHtml(htmlOrJs: String?): String? {
        if (htmlOrJs.isNullOrBlank()) return null
        return PUBLIC_KEY_REGEX.find(htmlOrJs)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun redactSecrets(message: String?): String {
        if (message.isNullOrBlank()) return ""
        return message
            .replace(BEARER_REDACT_REGEX, "$1[REDACTED]")
            .replace(KEY_TOKEN_REDACT_REGEX, "[REDACTED_KEY]")
            .replace(QUERY_SECRET_REDACT_REGEX, "$1[REDACTED]")
    }

    private fun stripBearerPrefix(raw: String): String {
        return raw.trim()
            .removePrefix("Bearer ")
            .removePrefix("bearer ")
            .trim()
    }

    private fun ensureDiscoveryScope(): CoroutineScope {
        val current = discoveryScope
        if (current.isActive) return current
        synchronized(discoveryLock) {
            val recheck = discoveryScope
            if (recheck.isActive) return recheck
            return CoroutineScope(SupervisorJob() + Dispatchers.IO).also { discoveryScope = it }
        }
    }

    private suspend fun discoverPublicPublishableKey(
        docsUrl: String,
        forceRefresh: Boolean,
        httpFetcher: (suspend (url: String, headers: Map<String, String>, timeoutSec: Long) -> NguonCApi.HttpResult)?,
    ): String? {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            cachedDiscoveredKey?.let { entry ->
                if (now < entry.expiresAtMs) return entry.token
            }
        }

        var immediate: String? = null
        val deferred: Deferred<String?>? = synchronized(discoveryLock) {
            if (forceRefresh) {
                cachedDiscoveredKey = null
            } else {
                val recheckNow = System.currentTimeMillis()
                cachedDiscoveredKey?.let { entry ->
                    if (recheckNow < entry.expiresAtMs) {
                        immediate = entry.token
                        return@synchronized null
                    }
                }
            }

            inFlightDiscovery ?: run {
                lateinit var created: Deferred<String?>
                created = ensureDiscoveryScope().async {
                    try {
                        fetchPublicKeyFromDocs(docsUrl, httpFetcher)?.also { key ->
                            synchronized(discoveryLock) {
                                cachedDiscoveredKey = DiscoveredKeyEntry(
                                    token = key,
                                    expiresAtMs = System.currentTimeMillis() + DISCOVERED_KEY_TTL_MS,
                                )
                            }
                            persistDiscoveredKey(key)
                        }
                    } finally {
                        synchronized(discoveryLock) {
                            if (inFlightDiscovery === created) {
                                inFlightDiscovery = null
                            }
                        }
                    }
                }
                inFlightDiscovery = created
                created
            }
        }

        immediate?.let { return it }
        return try {
            deferred?.await()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private val docsOkHeaders = FastHttpClient.buildHeaders(
        mapOf(
            "User-Agent" to NguonCApi.USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        )
    )

    private suspend fun fetchPublicKeyFromDocs(
        docsUrl: String,
        httpFetcher: (suspend (url: String, headers: Map<String, String>, timeoutSec: Long) -> NguonCApi.HttpResult)?,
    ): String? {
        return try {
            val resp = if (httpFetcher != null) {
                val headers = mapOf(
                    "User-Agent" to NguonCApi.USER_AGENT,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                )
                httpFetcher(docsUrl, headers, 12L)
            } else {
                FastHttpClient.executeTextGet(
                    url = docsUrl,
                    headers = docsOkHeaders,
                    timeoutSec = 12L,
                    allowDiskCache = false,
                )
            }
            if (resp.code != 200 || resp.body.isBlank()) return null
            extractPublicPublishableKeyFromHtml(resp.body)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }
}
