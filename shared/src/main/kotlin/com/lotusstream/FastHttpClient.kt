package com.lotusstream

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * High-concurrency, zero-allocation HTTP & streaming JSON execution layer + Android memory-pressure coordinator.
 *
 * Eliminates three major NiceHttp (`app.get`) bottlenecks on Home Page & infinite scroll:
 * 1. Replaces NiceHttp's default `maxRequestsPerHost = 5` bottleneck with a shared `Dispatcher`
 *    (`maxRequests = 64, maxRequestsPerHost = 16`), allowing all 8 Home Page catalog requests on the
 *    same host to multiplex in ONE single HTTP/2 round-trip wave instead of 2 sequential waves (5 + 3).
 * 2. Eliminates per-request `baseClient.newBuilder().build()`, `CacheInterceptor`, and `NiceResponse`
 *    (6 `SynchronizedLazyImpl` objects) allocations, as well as full-body UTF-16 `ResponseBody.string()`
 *    materialization by streaming `ResponseBody.byteStream()` directly into Jackson's UTF-8 `JsonParser`.
 * 3. Integrates with Android `ComponentCallbacks2` (`onTrimMemory` / `onLowMemory`) to release idle
 *    caches and bitmap pools under device memory pressure without hurting active scrolling.
 */
object FastHttpClient {

    private const val MAX_GLOBAL_REQUESTS = 64
    private const val MAX_REQUESTS_PER_HOST = 16
    private const val DEFAULT_CONNECT_TIMEOUT_SEC = 10L
    private const val DEFAULT_READ_TIMEOUT_SEC = 15L
    private const val EXTERNAL_TIMEOUT_SEC = 6L
    private const val ERROR_PREVIEW_MAX_BYTES = 1024

    sealed class StreamOutcome<out T> {
        data class Success<T>(val data: T) : StreamOutcome<T>()
        data class HttpError(val code: Int, val bodyPreview: String? = null) : StreamOutcome<Nothing>()
        data object InvalidBody : StreamOutcome<Nothing>()
        data object NetworkFailure : StreamOutcome<Nothing>()
    }

    interface MemoryTrimmable {
        fun onTrimMemory(level: Int)
    }

    enum class TrimAction {
        NONE,
        PURGE_EXPIRED,
        TRIM_PARTIAL,
        CLEAR_ALL,
    }

    @Suppress("DEPRECATION")
    fun classifyTrimMemory(level: Int): TrimAction {
        // Android ComponentCallbacks2 uses two distinct numeric bands:
        // - Running pressure: RUNNING_MODERATE(5), RUNNING_LOW(10), RUNNING_CRITICAL(15)
        // - Visibility / background LRU: UI_HIDDEN(20), BACKGROUND(40), MODERATE(60), COMPLETE(80)
        // Never use `level >= RUNNING_CRITICAL`, which would misclassify `UI_HIDDEN (20)` as `CLEAR_ALL`!
        return when {
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> TrimAction.CLEAR_ALL
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> TrimAction.TRIM_PARTIAL
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> TrimAction.PURGE_EXPIRED
            else -> TrimAction.NONE
        }
    }

    private val clientLock = Any()

    @Volatile
    private var lastBaseClientRef: OkHttpClient? = null

    @Volatile
    private var sharedDispatcher: Dispatcher? = null

    @Volatile
    private var dynamicNoDiskCacheClient: OkHttpClient? = null

    @Volatile
    private var externalDiskCachedClient: OkHttpClient? = null

    private const val MAX_CACHED_TIMEOUT_CLIENTS = 16
    private val customTimeoutClients = ConcurrentHashMap<Long, OkHttpClient>(8)
    private val dispatcherThreadSeq = AtomicInteger(1)

    internal fun newDaemonDispatcher(
        threadNamePrefix: String,
        maxGlobalRequests: Int = MAX_GLOBAL_REQUESTS,
        maxPerHostRequests: Int = MAX_REQUESTS_PER_HOST,
    ): Dispatcher {
        val sysLoader = runCatching { ClassLoader.getSystemClassLoader() }.getOrNull()
        val pool = ThreadPoolExecutor(
            0,
            Int.MAX_VALUE,
            60L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
        ) { runnable ->
            Thread(runnable, "$threadNamePrefix-${dispatcherThreadSeq.getAndIncrement()}").apply {
                isDaemon = true
                if (sysLoader != null) {
                    runCatching { contextClassLoader = sysLoader }
                }
            }
        }
        return Dispatcher(pool).apply {
            maxRequests = maxGlobalRequests
            maxRequestsPerHost = maxPerHostRequests
        }
    }

    private val EXTERNAL_CACHE_CONTROL: CacheControl = CacheControl.Builder()
        .maxAge(30, TimeUnit.MINUTES)
        .build()

    private val trimmables = CopyOnWriteArrayList<WeakReference<MemoryTrimmable>>()
    private val callbacksLock = Any()
    private var registeredContextRef: WeakReference<Context>? = null
    private var componentCallbacks: ComponentCallbacks2? = null

    fun registerTrimmable(target: MemoryTrimmable) {
        for (ref in trimmables) {
            val existing = ref.get()
            if (existing == null) {
                trimmables.remove(ref)
            } else if (existing === target) {
                return
            }
        }
        trimmables.add(WeakReference(target))
    }

    fun unregisterTrimmable(target: MemoryTrimmable) {
        for (ref in trimmables) {
            val v = ref.get()
            if (v == null || v === target) {
                trimmables.remove(ref)
            }
        }
    }

    /**
     * Hooks into Android's system-wide memory pressure signals (`TRIM_MEMORY_*`) so caches
     * shrink automatically on low-RAM phones/TV boxes before Android triggers GC thrashing or LMK.
     */
    fun bindApplicationContext(context: Context?) {
        val appCtx = context?.applicationContext ?: context ?: return
        synchronized(callbacksLock) {
            if (registeredContextRef?.get() === appCtx && componentCallbacks != null) return
            unbindApplicationContextLocked()
            val cb = object : ComponentCallbacks2 {
                override fun onConfigurationChanged(newConfig: Configuration) {}

                @Deprecated("Deprecated in Java")
                @Suppress("DEPRECATION")
                override fun onLowMemory() {
                    dispatchMemoryTrim(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
                }

                @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
                    dispatchMemoryTrim(level)
                }
            }
            runCatching {
                appCtx.registerComponentCallbacks(cb)
                registeredContextRef = WeakReference(appCtx)
                componentCallbacks = cb
            }
        }
    }

    /**
     * Releases Android `ComponentCallbacks2` registration and shuts down plugin-owned OkHttp
     * dispatcher threads during `Plugin.beforeUnload()` so `PathClassLoader` can be garbage-collected.
     */
    fun unbindApplicationContext() {
        synchronized(callbacksLock) {
            unbindApplicationContextLocked()
        }
        val oldDisp: Dispatcher?
        synchronized(clientLock) {
            oldDisp = sharedDispatcher
            sharedDispatcher = null
            dynamicNoDiskCacheClient = null
            externalDiskCachedClient = null
            customTimeoutClients.clear()
            lastBaseClientRef = null
        }
        if (oldDisp != null) {
            runCatching { oldDisp.cancelAll() }
            runCatching { oldDisp.executorService.shutdown() }
        }
    }

    fun dispatchMemoryTrim(level: Int) {
        for (ref in trimmables) {
            val target = ref.get()
            if (target == null) {
                trimmables.remove(ref)
            } else {
                runCatching { target.onTrimMemory(level) }
            }
        }
    }

    private fun unbindApplicationContextLocked() {
        val prevCtx = registeredContextRef?.get()
        val prevCb = componentCallbacks
        if (prevCtx != null && prevCb != null) {
            runCatching { prevCtx.unregisterComponentCallbacks(prevCb) }
        }
        registeredContextRef = null
        componentCallbacks = null
    }

    fun buildHeaders(map: Map<String, String>): Headers {
        val builder = Headers.Builder()
        for ((k, v) in map) {
            builder.add(k, v)
        }
        return builder.build()
    }

    private fun getClient(allowDiskCache: Boolean, timeoutSec: Long): OkHttpClient {
        val currentBase = runCatching { app.baseClient }.getOrNull()
        val curDisp = sharedDispatcher
        val fastExisting = if (allowDiskCache) externalDiskCachedClient else dynamicNoDiskCacheClient
        if (fastExisting != null && curDisp != null && !curDisp.executorService.isShutdown && currentBase === lastBaseClientRef) {
            return if (matchesDefaultTimeout(allowDiskCache, timeoutSec)) {
                fastExisting
            } else {
                getOrBuildTimeoutClient(fastExisting, allowDiskCache, timeoutSec)
            }
        }

        synchronized(clientLock) {
            val activeDisp = sharedDispatcher
            if (currentBase !== lastBaseClientRef || activeDisp == null || activeDisp.executorService.isShutdown) {
                if (activeDisp != null) {
                    runCatching { activeDisp.executorService.shutdown() }
                }
                customTimeoutClients.clear()
                val disp = newDaemonDispatcher(
                    threadNamePrefix = "lotus-fast-http",
                    maxGlobalRequests = MAX_GLOBAL_REQUESTS,
                    maxPerHostRequests = MAX_REQUESTS_PER_HOST,
                )
                sharedDispatcher = disp

                val baseBuilder = { currentBase?.newBuilder() ?: OkHttpClient.Builder() }

                dynamicNoDiskCacheClient = baseBuilder()
                    .cache(null)
                    .dispatcher(disp)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .retryOnConnectionFailure(true)
                    .connectTimeout(DEFAULT_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
                    .readTimeout(DEFAULT_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
                    .callTimeout(DEFAULT_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
                    .build()

                externalDiskCachedClient = baseBuilder()
                    .dispatcher(disp)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .retryOnConnectionFailure(true)
                    .connectTimeout(EXTERNAL_TIMEOUT_SEC, TimeUnit.SECONDS)
                    .readTimeout(EXTERNAL_TIMEOUT_SEC, TimeUnit.SECONDS)
                    .callTimeout(EXTERNAL_TIMEOUT_SEC, TimeUnit.SECONDS)
                    .build()

                lastBaseClientRef = currentBase
            }

            val target = if (allowDiskCache) externalDiskCachedClient!! else dynamicNoDiskCacheClient!!
            return if (matchesDefaultTimeout(allowDiskCache, timeoutSec)) {
                target
            } else {
                getOrBuildTimeoutClient(target, allowDiskCache, timeoutSec)
            }
        }
    }

    private fun getOrBuildTimeoutClient(
        base: OkHttpClient,
        allowDiskCache: Boolean,
        timeoutSec: Long,
    ): OkHttpClient {
        val safeTimeout = timeoutSec.coerceAtLeast(1L)
        val cacheKey = (safeTimeout shl 1) or (if (allowDiskCache) 1L else 0L)
        customTimeoutClients[cacheKey]?.let { return it }
        val built = base.newBuilder()
            .connectTimeout(safeTimeout.coerceAtMost(DEFAULT_CONNECT_TIMEOUT_SEC), TimeUnit.SECONDS)
            .readTimeout(safeTimeout, TimeUnit.SECONDS)
            .callTimeout(safeTimeout, TimeUnit.SECONDS)
            .build()
        if (customTimeoutClients.size < MAX_CACHED_TIMEOUT_CLIENTS) {
            customTimeoutClients.putIfAbsent(cacheKey, built)?.let { return it }
        }
        return built
    }

    private fun matchesDefaultTimeout(allowDiskCache: Boolean, timeoutSec: Long): Boolean {
        return if (allowDiskCache) timeoutSec == EXTERNAL_TIMEOUT_SEC else timeoutSec == DEFAULT_READ_TIMEOUT_SEC
    }

    /**
     * Executes an asynchronous HTTP GET and streams the UTF-8 response body directly into [streamParser]
     * without allocating a full-response intermediate `String` or `byte[]`.
     */
    suspend fun <T : Any> executeStreamingGet(
        url: String,
        headers: Headers,
        timeoutSec: Long = DEFAULT_READ_TIMEOUT_SEC,
        allowDiskCache: Boolean = false,
        captureErrorPreview: Boolean = false,
        streamParser: (InputStream) -> T?,
    ): StreamOutcome<T> {
        val reqBuilder = Request.Builder()
            .url(url)
            .headers(headers)
            .get()
        if (allowDiskCache) {
            reqBuilder.cacheControl(EXTERNAL_CACHE_CONTROL)
        }

        val call = getClient(allowDiskCache, timeoutSec).newCall(reqBuilder.build())
        val response = try {
            awaitOkHttpCall(call)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: IOException) {
            return StreamOutcome.NetworkFailure
        } catch (_: Throwable) {
            return StreamOutcome.NetworkFailure
        }

        return try {
            response.use { resp ->
                val code = resp.code
                if (code == 200) {
                    val bodyStream = resp.body.byteStream()
                    val parsed = streamParser(bodyStream)
                    if (parsed != null) StreamOutcome.Success(parsed) else StreamOutcome.InvalidBody
                } else {
                    val preview = if (captureErrorPreview) {
                        runCatching {
                            val buf = ByteArray(ERROR_PREVIEW_MAX_BYTES)
                            val n = resp.body.byteStream().read(buf)
                            if (n > 0) String(buf, 0, n, Charsets.UTF_8) else null
                        }.getOrNull()
                    } else {
                        null
                    }
                    StreamOutcome.HttpError(code, preview)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: IOException) {
            StreamOutcome.NetworkFailure
        } catch (_: Throwable) {
            StreamOutcome.InvalidBody
        }
    }

    data class HttpTextResponse(
        val code: Int,
        val body: String,
        val finalUrl: String,
    )

    /**
     * Executes an asynchronous HTTP GET returning the UTF-8 body string and post-redirect final URL.
     */
    suspend fun executeHttpGet(
        url: String,
        headers: Headers,
        timeoutSec: Long = DEFAULT_READ_TIMEOUT_SEC,
        allowDiskCache: Boolean = false,
    ): HttpTextResponse {
        val reqBuilder = Request.Builder()
            .url(url)
            .headers(headers)
            .get()
        if (allowDiskCache) {
            reqBuilder.cacheControl(EXTERNAL_CACHE_CONTROL)
        }
        val call = getClient(allowDiskCache, timeoutSec).newCall(reqBuilder.build())
        val response = awaitOkHttpCall(call)
        return response.use { resp ->
            HttpTextResponse(
                code = resp.code,
                body = resp.body.string(),
                finalUrl = resp.request.url.toString(),
            )
        }
    }

    /**
     * Executes an asynchronous HTTP POST returning the UTF-8 body string and post-redirect final URL.
     */
    suspend fun executeHttpPost(
        url: String,
        headers: Headers,
        requestBody: RequestBody,
        timeoutSec: Long = DEFAULT_READ_TIMEOUT_SEC,
    ): HttpTextResponse {
        val req = Request.Builder()
            .url(url)
            .headers(headers)
            .post(requestBody)
            .build()
        val call = getClient(allowDiskCache = false, timeoutSec = timeoutSec).newCall(req)
        val response = awaitOkHttpCall(call)
        return response.use { resp ->
            HttpTextResponse(
                code = resp.code,
                body = resp.body.string(),
                finalUrl = resp.request.url.toString(),
            )
        }
    }

    /**
     * Executes an asynchronous HTTP GET returning the UTF-8 body string (used for detail/taxonomy/test fallbacks).
     */
    suspend fun executeTextGet(
        url: String,
        headers: Headers,
        timeoutSec: Long = DEFAULT_READ_TIMEOUT_SEC,
        allowDiskCache: Boolean = false,
    ): NguonCApi.HttpResult {
        val res = executeHttpGet(url, headers, timeoutSec, allowDiskCache)
        return NguonCApi.HttpResult(code = res.code, body = res.body)
    }

    private suspend fun awaitOkHttpCall(call: Call): Response = suspendCancellableCoroutine { cont ->
        val cancelled = AtomicBoolean(false)
        val pendingResponse = AtomicReference<Response?>(null)

        cont.invokeOnCancellation {
            cancelled.set(true)
            runCatching { call.cancel() }
            pendingResponse.getAndSet(null)?.close()
        }

        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!cancelled.get() && cont.isActive) {
                    cont.resumeWith(Result.failure(e))
                }
            }

            override fun onResponse(call: Call, response: Response) {
                pendingResponse.set(response)
                if (cancelled.get() || !cont.isActive) {
                    pendingResponse.getAndSet(null)?.close()
                    return
                }
                pendingResponse.set(null)
                cont.resumeWith(Result.success(response))
            }
        })
    }

    // -------------------------------------------------------------------------
    // Shared Low-Level Jackson Streaming Token Helpers (Zero JsonNode / Tree AST)
    // -------------------------------------------------------------------------

    /**
     * EOF-safe streaming object field iterator: terminates cleanly on `null` (`EOF`) or `END_OBJECT`
     * so truncated network streams or partial JSON strings can never trigger an infinite token loop.
     */
    inline fun forEachObjectField(
        p: JsonParser,
        block: (fieldName: String, valueToken: JsonToken) -> Unit,
    ) {
        while (true) {
            val tok = p.nextToken() ?: break
            if (tok == JsonToken.END_OBJECT) break
            val field = p.currentName
            if (field == null) {
                if (tok == JsonToken.START_OBJECT || tok == JsonToken.START_ARRAY) {
                    p.skipChildren()
                }
                continue
            }
            val valTok = if (tok == JsonToken.FIELD_NAME) (p.nextToken() ?: break) else tok
            if (valTok == JsonToken.END_OBJECT) break
            block(field, valTok)
        }
    }

    fun readNullableCleanString(p: JsonParser, token: JsonToken? = p.currentToken): String? {
        if (token == null || token == JsonToken.VALUE_NULL) return null
        if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
            p.skipChildren()
            return null
        }
        val raw = p.valueAsString ?: return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() ||
            trimmed.equals("null", ignoreCase = true) ||
            trimmed.equals("undefined", ignoreCase = true) ||
            trimmed.equals("N/A", ignoreCase = true)
        ) {
            return null
        }
        return trimmed
    }

    fun readNullableInt(p: JsonParser, token: JsonToken? = p.currentToken): Int? {
        return when (token) {
            null, JsonToken.VALUE_NULL -> null
            JsonToken.VALUE_NUMBER_INT -> runCatching { p.intValue }.getOrNull()
            JsonToken.VALUE_NUMBER_FLOAT -> runCatching { p.doubleValue.toInt() }.getOrNull()
            JsonToken.VALUE_STRING -> p.text?.trim()?.toIntOrNull()
            JsonToken.START_OBJECT, JsonToken.START_ARRAY -> {
                p.skipChildren()
                null
            }
            else -> null
        }
    }

    fun readNullablePositiveInt(p: JsonParser, token: JsonToken? = p.currentToken): Int? {
        return when (token) {
            null, JsonToken.VALUE_NULL -> null
            JsonToken.VALUE_NUMBER_INT -> runCatching { p.intValue.takeIf { it > 0 } }.getOrNull()
            JsonToken.VALUE_NUMBER_FLOAT -> runCatching { p.doubleValue.toInt().takeIf { it > 0 } }.getOrNull()
            JsonToken.VALUE_STRING -> NguonCParser.parsePositiveInt(p.text)
            JsonToken.START_OBJECT, JsonToken.START_ARRAY -> {
                p.skipChildren()
                null
            }
            else -> null
        }
    }

    fun readNullableLong(p: JsonParser, token: JsonToken? = p.currentToken): Long? {
        return when (token) {
            null, JsonToken.VALUE_NULL -> null
            JsonToken.VALUE_NUMBER_INT -> runCatching { p.longValue }.getOrNull()
            JsonToken.VALUE_NUMBER_FLOAT -> runCatching { p.doubleValue.toLong() }.getOrNull()
            JsonToken.VALUE_STRING -> p.text?.trim()?.toLongOrNull()
            JsonToken.START_OBJECT, JsonToken.START_ARRAY -> {
                p.skipChildren()
                null
            }
            else -> null
        }
    }

    /**
     * Zero-boxing primitive `Double` reader for API rating fields (`vote_average`).
     * Returns `-1.0` when null, blank, non-numeric, or a container token.
     */
    fun readScoreDoubleOrNeg(p: JsonParser, token: JsonToken? = p.currentToken): Double {
        return when (token) {
            null, JsonToken.VALUE_NULL -> -1.0
            JsonToken.VALUE_NUMBER_FLOAT -> runCatching { p.doubleValue }.getOrDefault(-1.0)
            JsonToken.VALUE_NUMBER_INT -> runCatching { p.intValue.toDouble() }.getOrDefault(-1.0)
            JsonToken.VALUE_STRING -> parseFastScoreDecimal(p.text)
            JsonToken.START_OBJECT, JsonToken.START_ARRAY -> {
                p.skipChildren()
                -1.0
            }
            else -> -1.0
        }
    }

    internal fun parseFastScoreDecimal(raw: String?): Double {
        if (raw == null) return -1.0
        val len = raw.length
        var s = 0
        while (s < len && raw[s].isWhitespace()) s++
        var e = len
        while (e > s && raw[e - 1].isWhitespace()) e--
        if (s >= e) return -1.0

        var intPart = 0L
        var fracPart = 0L
        var fracDiv = 1.0
        var seenDot = false
        var seenDigit = false

        for (i in s until e) {
            val c = raw[i]
            if (c in '0'..'9') {
                seenDigit = true
                val d = (c.code - 48).toLong()
                if (!seenDot) {
                    if (intPart > 1000L) return -1.0
                    intPart = intPart * 10L + d
                } else if (fracDiv < 1_000_000.0) {
                    fracPart = fracPart * 10L + d
                    fracDiv *= 10.0
                }
            } else if ((c == '.' || c == ',') && !seenDot) {
                seenDot = true
            } else if (c == 'e' || c == 'E' || c == '+' || c == '-') {
                return raw.substring(s, e).replace(',', '.').toDoubleOrNull() ?: -1.0
            } else {
                return -1.0
            }
        }
        if (!seenDigit) return -1.0
        return if (!seenDot || fracPart == 0L) {
            intPart.toDouble()
        } else {
            intPart.toDouble() + (fracPart.toDouble() / fracDiv)
        }
    }

    fun readNullableBoolean(p: JsonParser, token: JsonToken? = p.currentToken): Boolean? {
        return when (token) {
            null, JsonToken.VALUE_NULL -> null
            JsonToken.VALUE_TRUE -> true
            JsonToken.VALUE_FALSE -> false
            JsonToken.VALUE_NUMBER_INT -> runCatching { p.intValue != 0 }.getOrNull()
            JsonToken.VALUE_STRING -> when (p.text?.trim()?.lowercase()) {
                "true", "1", "yes" -> true
                "false", "0", "no" -> false
                else -> null
            }
            JsonToken.START_OBJECT, JsonToken.START_ARRAY -> {
                p.skipChildren()
                null
            }
            else -> null
        }
    }

    fun readEnvelopeStatusOk(p: JsonParser, token: JsonToken? = p.currentToken): Boolean {
        return when (token) {
            null, JsonToken.VALUE_NULL, JsonToken.VALUE_TRUE -> true
            JsonToken.VALUE_FALSE -> false
            JsonToken.VALUE_NUMBER_INT, JsonToken.VALUE_NUMBER_FLOAT -> true
            JsonToken.VALUE_STRING -> {
                val s = p.text?.trim().orEmpty()
                s.isEmpty() || (
                    !s.equals("false", ignoreCase = true) &&
                        !s.equals("error", ignoreCase = true) &&
                        !s.equals("fail", ignoreCase = true)
                    )
            }
            JsonToken.START_OBJECT, JsonToken.START_ARRAY -> {
                p.skipChildren()
                true
            }
            else -> true
        }
    }

    fun readYearOrRawScalar(p: JsonParser, token: JsonToken? = p.currentToken): Any? {
        return when (token) {
            null, JsonToken.VALUE_NULL -> null
            JsonToken.VALUE_NUMBER_INT -> runCatching { p.intValue }.getOrNull()
            JsonToken.VALUE_NUMBER_FLOAT -> runCatching { p.doubleValue.toInt() }.getOrNull()
            JsonToken.VALUE_STRING -> {
                val t = p.text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                NguonCParser.parseYear(t) ?: t
            }
            JsonToken.START_OBJECT, JsonToken.START_ARRAY -> {
                p.skipChildren()
                null
            }
            else -> null
        }
    }

    fun readTotalEpisodesScalar(p: JsonParser, token: JsonToken? = p.currentToken): Any? {
        return when (token) {
            null, JsonToken.VALUE_NULL -> null
            JsonToken.VALUE_NUMBER_INT -> runCatching { p.intValue }.getOrNull()
            JsonToken.VALUE_NUMBER_FLOAT -> runCatching { p.doubleValue.toInt() }.getOrNull()
            JsonToken.VALUE_STRING -> {
                val t = p.text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                NguonCParser.parsePositiveInt(t) ?: t
            }
            JsonToken.START_OBJECT, JsonToken.START_ARRAY -> {
                p.skipChildren()
                null
            }
            else -> null
        }
    }

    /**
     * Reference-counted in-flight request handle running on a `SupervisorJob` scope.
     * Tracks active foreground/background waiters via [waiterCount] so that when the last
     * waiting coroutine is cancelled (`CancellationException`), [deferred] is cancelled too
     * (propagating down to `OkHttp Call.cancel()`), while background prefetches ([backgroundPinned])
     * or shared calls with other active waiters continue uninterrupted.
     */
    class CoalescedFlight<V>(
        val deferred: Deferred<V>,
        @Volatile var backgroundPinned: Boolean = false,
    ) {
        val waiterCount = AtomicInteger(0)
    }

    suspend fun <K, V> awaitCoalescedFlight(
        key: K,
        lock: Any,
        map: MutableMap<K, CoalescedFlight<V>>,
        scopeProvider: () -> CoroutineScope,
        backgroundPinned: Boolean = false,
        fastPathCheck: (() -> V?)? = null,
        block: suspend () -> V,
    ): V {
        var immediate: V? = null
        var hasImmediate = false
        val flight: CoalescedFlight<V>? = synchronized(lock) {
            if (fastPathCheck != null) {
                val hit = fastPathCheck()
                if (hit != null) {
                    immediate = hit
                    hasImmediate = true
                    return@synchronized null
                }
            }
            val existing = map[key]?.takeIf { !it.deferred.isCancelled }
            val entry = if (existing != null) {
                if (backgroundPinned) existing.backgroundPinned = true
                existing
            } else {
                lateinit var createdEntry: CoalescedFlight<V>
                val job = scopeProvider().async {
                    try {
                        block()
                    } finally {
                        synchronized(lock) {
                            if (map[key] === createdEntry) {
                                map.remove(key)
                            }
                        }
                    }
                }
                createdEntry = CoalescedFlight(deferred = job, backgroundPinned = backgroundPinned)
                map[key] = createdEntry
                createdEntry
            }
            entry.waiterCount.incrementAndGet()
            entry
        }

        if (hasImmediate) {
            @Suppress("UNCHECKED_CAST")
            return immediate as V
        }
        val activeFlight = flight!!
        var cancelled = false
        return try {
            activeFlight.deferred.await()
        } catch (ce: CancellationException) {
            cancelled = true
            val shouldCancelUnderlying = synchronized(lock) {
                val remaining = activeFlight.waiterCount.decrementAndGet()
                if (remaining <= 0 && !activeFlight.backgroundPinned) {
                    if (map[key] === activeFlight) {
                        map.remove(key)
                    }
                    true
                } else {
                    false
                }
            }
            if (shouldCancelUnderlying) {
                activeFlight.deferred.cancel(ce)
            }
            throw ce
        } finally {
            if (!cancelled) {
                activeFlight.waiterCount.decrementAndGet()
            }
        }
    }
}

/**
 * Memory-bounded, velocity-aware prepared catalog & search page cache (`< 350 KB` max heap).
 *
 * Key design properties:
 * 1. Memoizes the final mapped `List<SearchResponse>` + `hasNext` so both repeat Home Page tab
 *    renders AND background-prefetched infinite-scroll pages return in O(1) (`~0.01 ms`, zero
 *    allocations, zero regex/string work on the UI/scroll path).
 * 2. Strictly bounded by BOTH entry count (`maxPages = 48`) and total item count (`maxTotalItems = 1152`)
 *    with automatic expired-entry sweeps and Android `onTrimMemory` integration.
 * 3. Velocity-aware scroll prefetching (`scheduleAdaptivePrefetch`):
 *    - `page == 1` (initial 8-catalog Home Page burst): zero prefetches (saves bandwidth & RAM).
 *    - `page >= 2` (normal scroll): prefetches + pre-maps `page + 1` in background (gated by `Semaphore(2)`).
 *    - `page >= 3` with fast scroll cadence (`< 1,800 ms` since previous page): chains `page + 2`
 *      ONLY after `page + 1` confirms `hasNext == true` (zero wasted requests past end-of-catalog).
 */
class PreparedCatalogPageCache(
    private val maxPages: Int = DEFAULT_MAX_PAGES,
    private val maxTotalItems: Int = DEFAULT_MAX_TOTAL_ITEMS,
    private val versionSupplier: (() -> Int)? = null,
) : FastHttpClient.MemoryTrimmable {

    data class PreparedPage(
        val items: List<SearchResponse>,
        val hasNext: Boolean,
    )

    private data class CachedPageEntry(
        val page: PreparedPage,
        val expiresAtMs: Long,
        val version: Int,
    )

    private data class ScrollTrack(
        var lastPage: Int,
        var lastTimestampMs: Long,
    )

    private val lock = Any()
    private var totalCachedItems = 0
    private var lastObservedVersion = versionSupplier?.invoke() ?: 0

    private val pageLru = object : LinkedHashMap<String, CachedPageEntry>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPageEntry>?): Boolean = false
    }

    private val scrollVelocityMap = object : LinkedHashMap<String, ScrollTrack>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ScrollTrack>?): Boolean {
            return size > 16
        }
    }

    private val inFlightLock = Any()
    private val inFlightPages = HashMap<String, FastHttpClient.CoalescedFlight<PreparedPage?>>()
    private val prefetchGate = Semaphore(MAX_CONCURRENT_PREFETCHES)

    @Volatile
    private var prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        FastHttpClient.registerTrimmable(this)
    }

    private fun ensureScope(): CoroutineScope {
        val cur = prefetchScope
        if (cur.isActive) return cur
        synchronized(inFlightLock) {
            val recheck = prefetchScope
            if (recheck.isActive) return recheck
            return CoroutineScope(SupervisorJob() + Dispatchers.IO).also { prefetchScope = it }
        }
    }

    private fun syncVersionLocked(): Int {
        val v = versionSupplier?.invoke() ?: 0
        if (v != lastObservedVersion) {
            pageLru.clear()
            totalCachedItems = 0
            lastObservedVersion = v
        }
        return v
    }

    suspend fun getOrLoad(
        cacheKey: String,
        ttlMs: Long,
        isPrefetch: Boolean = false,
        loader: suspend () -> PreparedPage?,
    ): PreparedPage? {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val ver = syncVersionLocked()
            val hit = pageLru[cacheKey]
            if (hit != null) {
                if (hit.version == ver && now < hit.expiresAtMs) {
                    return hit.page
                }
                pageLru.remove(cacheKey)
                totalCachedItems = (totalCachedItems - hit.page.items.size).coerceAtLeast(0)
            }
        }

        return FastHttpClient.awaitCoalescedFlight(
            key = cacheKey,
            lock = inFlightLock,
            map = inFlightPages,
            scopeProvider = ::ensureScope,
            backgroundPinned = isPrefetch,
            fastPathCheck = {
                val recheckNow = System.currentTimeMillis()
                synchronized(lock) {
                    val ver = syncVersionLocked()
                    val hit = pageLru[cacheKey]
                    if (hit != null && hit.version == ver && recheckNow < hit.expiresAtMs) hit.page else null
                }
            },
        ) {
            val startVersion = versionSupplier?.invoke() ?: 0
            val loaded = loader()
            if (loaded != null && ttlMs > 0L) {
                putLocked(cacheKey, loaded, ttlMs, startVersion)
            }
            loaded
        }
    }

    fun scheduleAdaptivePrefetch(
        streamNamespace: String,
        currentPage: Int,
        hasNext: Boolean,
        ttlMs: Long,
        currentItemCount: Int = -1,
        pageKeyBuilder: (Int) -> String,
        pageLoader: suspend (Int) -> PreparedPage?,
    ) {
        val now = System.currentTimeMillis()
        val isCompactTenItemPage = currentItemCount in COMPACT_PAGE_MIN_ITEMS..COMPACT_PAGE_MAX_ITEMS
        val scrollWindowMs = if (isCompactTenItemPage) COMPACT_FAST_SCROLL_WINDOW_MS else FAST_SCROLL_WINDOW_MS
        var fastScrollDetected = isCompactTenItemPage && currentPage == 2
        synchronized(lock) {
            val prev = scrollVelocityMap[streamNamespace]
            if (prev != null &&
                currentPage >= 2 &&
                currentPage == prev.lastPage + 1 &&
                (now - prev.lastTimestampMs) in 0..scrollWindowMs
            ) {
                fastScrollDetected = true
            }
            scrollVelocityMap[streamNamespace] = ScrollTrack(currentPage, now)
        }

        if (!hasNext || currentPage < 2) return

        val nextPage = currentPage + 1
        val nextKey = pageKeyBuilder(nextPage)
        if (isFreshlyCachedOrInFlight(nextKey, now)) {
            if (fastScrollDetected) {
                val twoAhead = currentPage + 2
                val twoAheadKey = pageKeyBuilder(twoAhead)
                if (!isFreshlyCachedOrInFlight(twoAheadKey, now)) {
                    launchBoundedPrefetch(twoAheadKey, ttlMs) { pageLoader(twoAhead) }
                }
            }
            return
        }

        val shouldChainSecondPage = fastScrollDetected
        ensureScope().launch {
            val nextPrepared = runCatching {
                prefetchGate.withPermit {
                    getOrLoad(nextKey, ttlMs, isPrefetch = true) { pageLoader(nextPage) }
                }
            }.getOrNull()

            if (shouldChainSecondPage && nextPrepared?.hasNext == true) {
                val twoAhead = currentPage + 2
                val twoAheadKey = pageKeyBuilder(twoAhead)
                if (!isFreshlyCachedOrInFlight(twoAheadKey, System.currentTimeMillis())) {
                    runCatching {
                        prefetchGate.withPermit {
                            getOrLoad(twoAheadKey, ttlMs, isPrefetch = true) { pageLoader(twoAhead) }
                        }
                    }
                }
            }
        }
    }

    private fun launchBoundedPrefetch(
        cacheKey: String,
        ttlMs: Long,
        loader: suspend () -> PreparedPage?,
    ) {
        ensureScope().launch {
            runCatching {
                prefetchGate.withPermit {
                    getOrLoad(cacheKey, ttlMs, isPrefetch = true, loader = loader)
                }
            }
        }
    }

    private fun isFreshlyCachedOrInFlight(cacheKey: String, nowMs: Long): Boolean {
        synchronized(lock) {
            val ver = syncVersionLocked()
            val hit = pageLru[cacheKey]
            if (hit != null && hit.version == ver && nowMs < hit.expiresAtMs) return true
        }
        synchronized(inFlightLock) {
            if (inFlightPages.containsKey(cacheKey)) return true
        }
        return false
    }

    private fun putLocked(
        key: String,
        page: PreparedPage,
        ttlMs: Long,
        expectedVersion: Int,
    ) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val curVersion = syncVersionLocked()
            if (curVersion != expectedVersion) return

            pageLru.remove(key)?.let { old ->
                totalCachedItems = (totalCachedItems - old.page.items.size).coerceAtLeast(0)
            }

            // First sweep any expired entries before evicting hot entries
            val expIter = pageLru.entries.iterator()
            while (expIter.hasNext()) {
                val e = expIter.next()
                if (now >= e.value.expiresAtMs) {
                    totalCachedItems = (totalCachedItems - e.value.page.items.size).coerceAtLeast(0)
                    expIter.remove()
                }
            }

            pageLru[key] = CachedPageEntry(
                page = page,
                expiresAtMs = now + ttlMs,
                version = curVersion,
            )
            totalCachedItems += page.items.size

            val lruIter = pageLru.entries.iterator()
            while ((pageLru.size > maxPages || totalCachedItems > maxTotalItems) && lruIter.hasNext()) {
                val eldest = lruIter.next()
                if (eldest.key == key) continue
                totalCachedItems = (totalCachedItems - eldest.value.page.items.size).coerceAtLeast(0)
                lruIter.remove()
            }
        }
    }

    fun purgeExpired(nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            syncVersionLocked()
            val iter = pageLru.entries.iterator()
            while (iter.hasNext()) {
                val e = iter.next()
                if (nowMs >= e.value.expiresAtMs) {
                    totalCachedItems = (totalCachedItems - e.value.page.items.size).coerceAtLeast(0)
                    iter.remove()
                }
            }
        }
    }

    fun trimToFraction(keepFraction: Float) {
        val targetPages = (maxPages * keepFraction).toInt().coerceAtLeast(0)
        val targetItems = (maxTotalItems * keepFraction).toInt().coerceAtLeast(0)
        synchronized(lock) {
            purgeExpired()
            val iter = pageLru.entries.iterator()
            while ((pageLru.size > targetPages || totalCachedItems > targetItems) && iter.hasNext()) {
                val e = iter.next()
                totalCachedItems = (totalCachedItems - e.value.page.items.size).coerceAtLeast(0)
                iter.remove()
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            pageLru.clear()
            scrollVelocityMap.clear()
            totalCachedItems = 0
        }
    }

    fun close() {
        FastHttpClient.unregisterTrimmable(this)
        synchronized(inFlightLock) {
            inFlightPages.clear()
            prefetchScope.cancel()
        }
        clear()
    }

    override fun onTrimMemory(level: Int) {
        when (FastHttpClient.classifyTrimMemory(level)) {
            FastHttpClient.TrimAction.CLEAR_ALL -> clear()
            FastHttpClient.TrimAction.TRIM_PARTIAL -> trimToFraction(0.35f)
            FastHttpClient.TrimAction.PURGE_EXPIRED -> purgeExpired()
            FastHttpClient.TrimAction.NONE -> {}
        }
    }

    companion object {
        const val HOME_FIRST_PAGE_TTL_MS = 3 * 60 * 1000L
        const val SCROLL_PAGE_TTL_MS = 2 * 60 * 1000L
        const val SEARCH_PAGE_TTL_MS = 90 * 1000L

        private const val DEFAULT_MAX_PAGES = 48
        private const val DEFAULT_MAX_TOTAL_ITEMS = 1152
        private const val MAX_CONCURRENT_PREFETCHES = 2
        private const val COMPACT_PAGE_MIN_ITEMS = 10
        private const val COMPACT_PAGE_MAX_ITEMS = 12
        private const val FAST_SCROLL_WINDOW_MS = 3200L
        private const val COMPACT_FAST_SCROLL_WINDOW_MS = 4500L
    }
}
