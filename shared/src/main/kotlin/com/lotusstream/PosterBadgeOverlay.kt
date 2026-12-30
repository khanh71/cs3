package com.lotusstream

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.widget.ImageView
import coil3.ComponentRegistry
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.SuccessResult
import coil3.target.ViewTarget
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

/**
 * Vector `ViewOverlay` poster badge renderer hooked directly into Cloudstream's shared Coil 3
 * [SingletonImageLoader], replacing the legacy loopback HTTP `/poster` bitmap re-encoding proxy.
 *
 * Key architectural properties:
 * 1. Zero Bitmap Decoding / Re-encoding Overhead:
 *    - Cards keep their original CDN HTTPS URLs with a `#lotus_badge=<badgeMask>` fragment suffix.
 *    - [LotusBadgeCoilInterceptor] strips `#lotus_badge=<mask>` before Coil's Mapper/Keyer/Engine stages
 *      so Coil downloads, decodes (`HardwareBitmap` on API 28+), and caches the unmodified CDN image once.
 * 2. Exact Frame-Bound Vector Pills:
 *    - Draws `Lồng tiếng`, `Thuyết minh`, `Phụ đề`, `Trailer` vector pills onto `imageView.overlay`
 *      aligned directly to the live `imageView.width x imageView.height` and screen density (`dp`),
 *      never clipped by `centerCrop` aspect-ratio differences across 2:3, 9:16, or 3:4 source posters.
 * 3. Multi-Plugin & `PathClassLoader` Safety:
 *    - All 4 plugins (`NguonC`, `KKPhim`, `VSMOV`, `KhoPhim`) run in separate `PathClassLoader`s sharing
 *      Cloudstream's host `SingletonImageLoader`.
 *    - Coordinates via `synchronized(SingletonImageLoader::class.java)`, preserves Cloudstream's original
 *      `RealImageLoader.options.componentRegistry` (`OkHttpNetworkFetcher`, `MemoryCache`, `DiskCache`),
 *      elects a single active leader interceptor so work is never duplicated when 2..4 plugins are loaded,
 *      and removes this plugin's interceptor + active drawables cleanly in `beforeUnload()`.
 * 4. Zero Ghost Badges on `RecyclerView` ViewHolder Recycling:
 *    - Clears `imageView.overlay` immediately when a non-badged URL is requested or a new request starts.
 *    - Binds each [PosterBadgeDrawable] to the exact `imageView.drawable` installed by Coil (`onSuccess`),
 *      and verifies `imageView.drawable === expectedDrawable` inside [PosterBadgeDrawable.draw] so cards
 *      with `posterUrl == null` (where Cloudstream calls `imageView.setImageResource(R.drawable.default_cover)`
 *      bypassing Coil) never display a stale badge for even a single frame.
 */
object PosterBadgeOverlay {

    const val BADGE_FRAGMENT_KEY = "lotus_badge="
    private const val BADGE_FRAGMENT_PREFIX = "#lotus_badge="

    // Application-scoped View tag key ((0x7E4C5453 >>> 24) == 0x7E >= 2 per Android View.setTag contract),
    // identical across all 4 plugin PathClassLoaders and disjoint from 0x7F****** AAPT resource IDs.
    internal const val LOTUS_BADGE_VIEW_TAG = 0x7E4C5453

    internal const val CURRENT_INTERCEPTOR_VERSION = 3
    internal const val INTERCEPTOR_MARKER_PREFIX = "lotus_poster_badge_v3_interceptor:"
    private const val LEGACY_INTERCEPTOR_FAMILY_PREFIX = "lotus_poster_badge_"
    private const val ENGINE_INTERCEPTOR_CLASS_NAME = "coil3.intercept.EngineInterceptor"

    internal fun parseLotusInterceptorVersion(markerStr: String): Int? {
        if (!markerStr.startsWith(LEGACY_INTERCEPTOR_FAMILY_PREFIX)) return null
        val after = markerStr.substring(LEGACY_INTERCEPTOR_FAMILY_PREFIX.length)
        if (!after.startsWith('v')) return 0
        val sep = after.indexOf("_interceptor:")
        if (sep <= 1) return 0
        return after.substring(1, sep).toIntOrNull() ?: 0
    }

    internal fun isOlderLegacyLotusMarker(markerStr: String): Boolean {
        val ver = parseLotusInterceptorVersion(markerStr) ?: return false
        return ver < CURRENT_INTERCEPTOR_VERSION
    }

    // Reference Cloudstream card width in dp (standard ~110dp poster card)
    private const val REF_CARD_WIDTH_DP = 110f
    // Matches Cloudstream @style/SearchBox (layout_marginTop=1dp, layout_marginLeft=1dp) so top-left
    // audio pills sit flush against the top/left edge at the exact level of top-right native Score.
    internal const val EDGE_INSET_DP = 1.0f
    internal const val BOTTOM_CAM_INSET_DP = 1.5f
    internal const val CAM_BADGE_LABEL = "CAM"
    internal const val PHU_DE_PILL_COLOR = 0xF615803D.toInt() // Emerald Green (#15803D)
    internal const val CAM_PILL_COLOR = 0xF8CA8A04.toInt()    // Vivid Golden Yellow (#CA8A04) with crisp white text
    private const val BASE_PILL_HEIGHT_DP = 16.5f
    private const val BASE_TEXT_SIZE_DP = 9.5f
    private const val BASE_MIN_TEXT_SIZE_DP = 6.5f
    private const val BASE_PAD_X_DP = 6.0f
    private const val BASE_GAP_Y_DP = 2.8f

    private val mainHandler: Handler? by lazy {
        runCatching {
            val looper = Looper.getMainLooper()
            if (looper != null) Handler(looper) else null
        }.getOrNull()
    }

    internal val boldSansTypeface: Typeface? by lazy {
        runCatching { Typeface.create("sans-serif", Typeface.BOLD) }.getOrNull()
    }

    @Volatile
    private var appContextRef: WeakReference<Context>? = null

    @Volatile
    private var registeredInterceptor: Interceptor? = null

    @Volatile
    private var cachedLeaderLoaderRef: ImageLoader? = null

    @Volatile
    private var cachedLeaderResult: Boolean = true

    // Set true ONLY if hooking SingletonImageLoader threw an unexpected LinkageError/Throwable on an exotic fork
    @Volatile
    private var hookFailedOnIncompatibleHost: Boolean = false

    // Tracks views carrying a drawable created by THIS plugin's ClassLoader so beforeUnload() detaches them cleanly
    private val trackedViewsLock = Any()
    private val trackedViews = Collections.newSetFromMap(WeakHashMap<ImageView, Boolean>())

    data class ParsedPosterBadgeUrl(
        val cleanUrl: String,
        val badgeMask: Int,
    )

    /**
     * Registers this plugin's Coil 3 [Interceptor] into Cloudstream's [SingletonImageLoader].
     * Safe to call repeatedly and when all 4 plugins are installed simultaneously.
     */
    @OptIn(coil3.annotation.DelicateCoilApi::class)
    fun install(context: Context?, pluginId: String): Boolean {
        val appCtx = context?.applicationContext ?: context ?: return false
        appContextRef = WeakReference(appCtx)
        val cleanPluginId = pluginId.trim().lowercase()
        if (cleanPluginId.isEmpty()) return false

        return runCatching {
            synchronized(SingletonImageLoader::class.java) {
                val currentLoader = SingletonImageLoader.get(appCtx)
                val baseRegistry = extractUserComponentRegistry(currentLoader)
                val marker = "$INTERCEPTOR_MARKER_PREFIX$cleanPluginId"
                val myClassLoader = PosterBadgeOverlay::class.java.classLoader

                val existingOwned = registeredInterceptor
                if (existingOwned != null && currentLoader.components.interceptors.any { it === existingOwned }) {
                    hookFailedOnIncompatibleHost = false
                    return@synchronized true
                }

                val newInterceptor = LotusBadgeCoilInterceptor(cleanPluginId, marker)
                val updatedRegistry = rebuildComponentRegistry(
                    base = baseRegistry,
                    filterInterceptor = { candidate ->
                        val candStr = candidate.toString()
                        candidate !== existingOwned &&
                            candStr != marker &&
                            !isOlderLegacyLotusMarker(candStr) &&
                            candidate.javaClass.classLoader !== myClassLoader
                    },
                    appendInterceptor = newInterceptor,
                )

                val rebuiltLoader = currentLoader.newBuilder()
                    .components(updatedRegistry)
                    .build()
                SingletonImageLoader.setUnsafe(rebuiltLoader)
                if (rebuiltLoader !== currentLoader) {
                    releaseOrphanedSystemCallbacks(currentLoader)
                }
                registeredInterceptor = newInterceptor
                cachedLeaderLoaderRef = null
                hookFailedOnIncompatibleHost = false
                true
            }
        }.getOrElse {
            hookFailedOnIncompatibleHost = true
            false
        }
    }

    /**
     * Removes this plugin's [Interceptor] from [SingletonImageLoader] and detaches any overlay drawables
     * owned by this plugin's `PathClassLoader` so plugin unload/update leaks zero classes.
     */
    @OptIn(coil3.annotation.DelicateCoilApi::class)
    fun uninstall(pluginId: String, context: Context? = null) {
        val cleanPluginId = pluginId.trim().lowercase()
        val marker = "$INTERCEPTOR_MARKER_PREFIX$cleanPluginId"
        val myClassLoader = PosterBadgeOverlay::class.java.classLoader
        val owned = registeredInterceptor
        registeredInterceptor = null

        val appCtx = context?.applicationContext ?: context ?: appContextRef?.get()
        if (appCtx != null) {
            runCatching {
                synchronized(SingletonImageLoader::class.java) {
                    val currentLoader = SingletonImageLoader.get(appCtx)
                    val baseRegistry = extractUserComponentRegistry(currentLoader)
                    val hadMatch = baseRegistry.interceptors.any { candidate ->
                        candidate === owned ||
                            candidate.toString() == marker ||
                            candidate.javaClass.classLoader === myClassLoader
                    }
                    if (hadMatch) {
                        val cleanedRegistry = rebuildComponentRegistry(
                            base = baseRegistry,
                            filterInterceptor = { candidate ->
                                candidate !== owned &&
                                    candidate.toString() != marker &&
                                    candidate.javaClass.classLoader !== myClassLoader
                            },
                            appendInterceptor = null,
                        )
                        val rebuiltLoader = currentLoader.newBuilder()
                            .components(cleanedRegistry)
                            .build()
                        SingletonImageLoader.setUnsafe(rebuiltLoader)
                        if (rebuiltLoader !== currentLoader) {
                            releaseOrphanedSystemCallbacks(currentLoader)
                        }
                        cachedLeaderLoaderRef = null
                    }
                }
            }
        }

        val snapshot: List<ImageView> = synchronized(trackedViewsLock) {
            val list = ArrayList<ImageView>(trackedViews.size)
            list.addAll(trackedViews)
            trackedViews.clear()
            list
        }
        if (snapshot.isNotEmpty()) {
            runOnMainThread {
                for (view in snapshot) {
                    val tagged = view.getTag(LOTUS_BADGE_VIEW_TAG) as? Drawable ?: continue
                    if (tagged.javaClass.classLoader === myClassLoader) {
                        runCatching { view.overlay.remove(tagged) }
                        view.setTag(LOTUS_BADGE_VIEW_TAG, null)
                        view.invalidate()
                    }
                }
            }
        }
    }

    /**
     * Appends `#lotus_badge=<normalizedBadgeMask>` to a valid HTTP/HTTPS CDN poster URL
     * without starting any background socket or modifying the host/path/query.
     * Falls back to raw [rawPosterUrl] if hooking [SingletonImageLoader] failed on an incompatible fork.
     */
    fun buildPosterUrl(
        rawPosterUrl: String,
        badgeMask: Int,
    ): String {
        val len = rawPosterUrl.length
        val isHttp = (len > 8 && rawPosterUrl.regionMatches(0, "https://", 0, 8, ignoreCase = true)) ||
            (len > 7 && rawPosterUrl.regionMatches(0, "http://", 0, 7, ignoreCase = true))
        if (!isHttp || hookFailedOnIncompatibleHost) return rawPosterUrl

        val normalizedMask = NguonCParser.normalizeBadgeMask(badgeMask)
        if (normalizedMask == 0) return rawPosterUrl
        val existingHash = rawPosterUrl.indexOf('#')
        val basePart = if (existingHash >= 0) rawPosterUrl.substring(0, existingHash) else rawPosterUrl
        return StringBuilder(basePart.length + 16)
            .append(basePart)
            .append(BADGE_FRAGMENT_PREFIX)
            .append(normalizedMask)
            .toString()
    }

    /**
     * Reusable immutable `Referer` header map helper for `SearchResponse.posterHeaders`.
     */
    fun buildRefererHeaders(siteUrl: String): Map<String, String> {
        val clean = siteUrl.trim().trimEnd('/')
        return if (clean.isEmpty()) emptyMap() else Collections.singletonMap("Referer", "$clean/")
    }

    /**
     * Parses and strips `#lotus_badge=<mask>` from [rawData] (`String` or URI `.toString()`).
     * Returns `null` when no `#lotus_badge=` fragment is present.
     */
    fun parseBadgeUrl(rawData: Any?): ParsedPosterBadgeUrl? {
        val urlStr: String = when (rawData) {
            null -> return null
            is String -> rawData
            is Int, is ByteArray -> return null
            else -> {
                // Handle coil3.Uri or android.net.Uri if passed instead of String
                val clsName = rawData.javaClass.name
                if (clsName == "coil3.Uri" || clsName.startsWith("android.net.Uri")) {
                    rawData.toString()
                } else {
                    return null
                }
            }
        }

        val hashIdx = urlStr.indexOf('#')
        if (hashIdx <= 0) return null

        val fragment = urlStr.substring(hashIdx + 1)
        val keyIdx = fragment.indexOf(BADGE_FRAGMENT_KEY)
        if (keyIdx < 0) return null
        if (keyIdx > 0 && fragment[keyIdx - 1] != '&') return null

        val valueStart = keyIdx + BADGE_FRAGMENT_KEY.length
        if (valueStart >= fragment.length) return null
        var valueEnd = valueStart
        while (valueEnd < fragment.length && fragment[valueEnd] in '0'..'9') {
            valueEnd++
        }
        if (valueEnd == valueStart) return null
        val parsedInt = fragment.substring(valueStart, valueEnd).toIntOrNull() ?: return null
        val cleanBase = urlStr.substring(0, hashIdx)
        if (cleanBase.isEmpty()) return null

        return ParsedPosterBadgeUrl(
            cleanUrl = cleanBase,
            badgeMask = NguonCParser.normalizeBadgeMask(parsedInt),
        )
    }

    internal fun clearBadgeOverlay(imageView: ImageView) {
        val prev = imageView.getTag(LOTUS_BADGE_VIEW_TAG) as? Drawable
        if (prev != null) {
            runCatching { imageView.overlay.remove(prev) }
            imageView.setTag(LOTUS_BADGE_VIEW_TAG, null)
            synchronized(trackedViewsLock) {
                trackedViews.remove(imageView)
            }
            imageView.invalidate()
        }
    }

    internal fun attachBadgeOverlay(
        imageView: ImageView,
        badgeMask: Int,
        boundDrawable: Drawable?,
    ) {
        val prev = imageView.getTag(LOTUS_BADGE_VIEW_TAG) as? Drawable
        if (prev != null) {
            runCatching { imageView.overlay.remove(prev) }
        }
        if (boundDrawable == null) {
            imageView.setTag(LOTUS_BADGE_VIEW_TAG, null)
            synchronized(trackedViewsLock) {
                trackedViews.remove(imageView)
            }
            return
        }
        val badgeDrawable = PosterBadgeDrawable(
            badgeMask = badgeMask,
            imageView = imageView,
            expectedDrawable = boundDrawable,
        )
        badgeDrawable.setBounds(0, 0, imageView.width.coerceAtLeast(0), imageView.height.coerceAtLeast(0))
        runCatching {
            imageView.overlay.add(badgeDrawable)
            imageView.setTag(LOTUS_BADGE_VIEW_TAG, badgeDrawable)
            synchronized(trackedViewsLock) {
                trackedViews.add(imageView)
            }
            imageView.invalidate()
        }
    }

    internal fun runOnMainThread(action: () -> Unit) {
        val looper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (looper == null || Looper.myLooper() === looper) {
            action()
        } else {
            val h = mainHandler
            if (h != null) {
                h.post(action)
            } else {
                action()
            }
        }
    }

    /**
     * Unregisters `ComponentCallbacks2` and `ConnectivityManager.NetworkCallback` on a superseded
     * `RealImageLoader` without calling `RealImageLoader.shutdown()` (which would clear the shared `MemoryCache`).
     */
    private fun releaseOrphanedSystemCallbacks(oldLoader: ImageLoader) {
        runCatching {
            val field = oldLoader.javaClass.getDeclaredField("systemCallbacks")
            field.isAccessible = true
            val sysCallbacks = field.get(oldLoader) ?: return
            sysCallbacks.javaClass.getMethod("shutdown").invoke(sysCallbacks)
        }
    }

    /**
     * Extracts the user-configured [ComponentRegistry] from `RealImageLoader.getOptions().getComponentRegistry()`
     * so rebuilding the [ImageLoader] preserves Cloudstream's custom `OkHttpNetworkFetcher` without duplicating
     * `RealImageLoader`'s auto-appended platform components and `EngineInterceptor`.
     */
    private fun extractUserComponentRegistry(loader: ImageLoader): ComponentRegistry {
        runCatching {
            val options = loader.javaClass.getMethod("getOptions").invoke(loader)
            if (options != null) {
                val reg = options.javaClass.getMethod("getComponentRegistry").invoke(options) as? ComponentRegistry
                if (reg != null) return reg
            }
        }
        return loader.components
    }

    @Suppress("UNCHECKED_CAST")
    private fun rebuildComponentRegistry(
        base: ComponentRegistry,
        filterInterceptor: (Interceptor) -> Boolean,
        appendInterceptor: Interceptor?,
    ): ComponentRegistry {
        val builder = ComponentRegistry.Builder()
        for (interceptor in base.interceptors) {
            if (interceptor.javaClass.name == ENGINE_INTERCEPTOR_CLASS_NAME) continue
            if (filterInterceptor(interceptor)) {
                builder.add(interceptor)
            }
        }
        if (appendInterceptor != null) {
            builder.add(appendInterceptor)
        }
        for ((mapper, type) in base.mappers) {
            builder.add(
                mapper as coil3.map.Mapper<Any, *>,
                type as kotlin.reflect.KClass<Any>,
            )
        }
        for ((keyer, type) in base.keyers) {
            builder.add(
                keyer as coil3.key.Keyer<Any>,
                type as kotlin.reflect.KClass<Any>,
            )
        }
        for ((fetcherFactory, type) in base.fetcherFactories) {
            builder.add(
                fetcherFactory as coil3.fetch.Fetcher.Factory<Any>,
                type as kotlin.reflect.KClass<Any>,
            )
        }
        for (decoderFactory in base.decoderFactories) {
            builder.add(decoderFactory)
        }
        return builder.build()
    }

    internal class LotusBadgeCoilInterceptor(
        val pluginId: String,
        private val marker: String,
    ) : Interceptor {

        override fun toString(): String = marker

        private fun isActiveLeader(context: Context?): Boolean {
            if (context == null) return true
            val loader = runCatching { SingletonImageLoader.get(context) }.getOrNull() ?: return true
            if (loader === cachedLeaderLoaderRef) return cachedLeaderResult
            val electedLeader = runCatching {
                var best: Interceptor? = null
                var bestVer = -1
                for (cand in loader.components.interceptors) {
                    val ver = parseLotusInterceptorVersion(cand.toString()) ?: continue
                    if (ver >= CURRENT_INTERCEPTOR_VERSION && ver > bestVer) {
                        bestVer = ver
                        best = cand
                    }
                }
                best
            }.getOrNull() ?: return true
            val isLeader = electedLeader === this
            cachedLeaderResult = isLeader
            cachedLeaderLoaderRef = loader
            return isLeader
        }

        override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
            val request = chain.request
            if (!isActiveLeader(request.context)) {
                return chain.proceed()
            }

            val imageView = (request.target as? ViewTarget<*>)?.view as? ImageView
            val parsed = parseBadgeUrl(request.data)

            if (parsed == null) {
                // Fast-path during RecyclerView fling: only post/clear on Main Thread if this ImageView actually carries a badge tag!
                if (imageView != null && imageView.getTag(LOTUS_BADGE_VIEW_TAG) != null) {
                    runOnMainThread { clearBadgeOverlay(imageView) }
                }
                return chain.proceed()
            }

            if (imageView == null || parsed.badgeMask == 0) {
                if (imageView != null && imageView.getTag(LOTUS_BADGE_VIEW_TAG) != null) {
                    runOnMainThread { clearBadgeOverlay(imageView) }
                }
                val strippedRequest = request.newBuilder()
                    .data(parsed.cleanUrl)
                    .build()
                return chain.withRequest(strippedRequest).proceed()
            }

            // Immediately remove any previous card's badge before network/disk fetch begins (skip Main Thread post if already clean)
            if (imageView.getTag(LOTUS_BADGE_VIEW_TAG) != null) {
                runOnMainThread { clearBadgeOverlay(imageView) }
            }

            val viewRef = WeakReference(imageView)
            val badgeMask = parsed.badgeMask
            val delegateListener = request.listener

            val badgeListener = object : ImageRequest.Listener {
                override fun onStart(request: ImageRequest) {
                    delegateListener?.onStart(request)
                }

                override fun onCancel(request: ImageRequest) {
                    viewRef.get()?.let { v -> runOnMainThread { clearBadgeOverlay(v) } }
                    delegateListener?.onCancel(request)
                }

                override fun onError(request: ImageRequest, result: ErrorResult) {
                    viewRef.get()?.let { v -> runOnMainThread { clearBadgeOverlay(v) } }
                    delegateListener?.onError(request, result)
                }

                override fun onSuccess(request: ImageRequest, result: SuccessResult) {
                    // Invoked by RealImageLoader.onSuccess on Main Thread immediately after
                    // target.onSuccess / CrossfadeTransition has installed the new Drawable on ImageView.
                    viewRef.get()?.let { v ->
                        runOnMainThread {
                            attachBadgeOverlay(
                                imageView = v,
                                badgeMask = badgeMask,
                                boundDrawable = v.drawable,
                            )
                        }
                    }
                    delegateListener?.onSuccess(request, result)
                }
            }

            val cleanRequest = request.newBuilder()
                .data(parsed.cleanUrl)
                .listener(badgeListener)
                .build()

            return chain.withRequest(cleanRequest).proceed()
        }
    }

    /**
     * Lightweight, zero-per-frame-allocation vector [Drawable] rendered in `ImageView.overlay`.
     * Scales badge geometry directly from the live `ImageView` pixel bounds and display `density`.
     */
    internal class PosterBadgeDrawable(
        val badgeMask: Int,
        imageView: ImageView,
        expectedDrawable: Drawable,
    ) : Drawable() {

        private val imageViewRef = WeakReference(imageView)
        private val expectedDrawableRef = WeakReference(expectedDrawable)
        private val badges: List<NguonCParser.PosterBadge> = NguonCParser.badgesFromMask(badgeMask)
        internal val hasCamBadge: Boolean = NguonCParser.hasCamBadge(badgeMask)

        private val pillCount = badges.size
        internal val pillColors = IntArray(pillCount) { idx ->
            when (badges[idx].kind) {
                NguonCParser.AudioServerKind.LONG_TIENG -> 0xF6C2410C.toInt()  // Rich Deep Orange
                NguonCParser.AudioServerKind.THUYET_MINH -> 0xF61D4ED8.toInt() // Crisp Royal Blue
                NguonCParser.AudioServerKind.PHU_DE -> PHU_DE_PILL_COLOR       // Emerald Green
                NguonCParser.AudioServerKind.TRAILER -> 0xF6BE123C.toInt()     // Vivid Crimson
                NguonCParser.AudioServerKind.OTHER -> PHU_DE_PILL_COLOR
            }
        }
        private val pillTextSizes = FloatArray(pillCount)
        private val pillTextWidths = FloatArray(pillCount)
        private val pillWidths = FloatArray(pillCount)
        private val pillBaselines = FloatArray(pillCount)

        private var camTextSize = 0f
        private var camTextWidth = 0f
        private var camPillWidth = 0f
        private var camBaseline = 0f

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            boldSansTypeface?.let { typeface = it }
            hinting = Paint.HINTING_ON
        }

        private val pillRect = RectF()
        private val fontMetricsBuf = Paint.FontMetrics()

        private var cachedWidth = -1
        private var cachedHeight = -1
        private var cachedPadLeft = -1
        private var cachedPadTop = -1
        private var cachedPadRight = -1
        private var cachedPadBottom = -1
        private var cachedDensity = -1f

        private var contentLeftX = 0f
        private var contentTopY = 0f
        private var availWidth = 0f
        private var leftAnchorX = 0f
        private var maxRightX = 0f
        private var startTopY = 0f
        private var maxBottomY = 0f
        private var bottomCamY = 0f
        private var pillHeight = 0f
        private var cornerRadius = 0f
        private var gapY = 0f
        private var detachScheduled = false

        override fun toString(): String = "lotus_poster_badge_drawable:$badgeMask"

        internal data class PillBox(
            val left: Float,
            val top: Float,
            val right: Float,
            val bottom: Float,
        )

        internal data class DebugBadgeLayout(
            val topLeftPills: List<PillBox>,
            val bottomCenterCamPill: PillBox?,
        )

        internal fun computeLayoutForBounds(
            w: Int,
            h: Int,
            density: Float,
            padL: Int = 0,
            padT: Int = 0,
            padR: Int = 0,
            padB: Int = 0,
        ): DebugBadgeLayout {
            ensureMetricsRaw(w, h, density, padL, padT, padR, padB)
            val topPills = ArrayList<PillBox>(pillCount)
            var curY = startTopY
            for (i in 0 until pillCount) {
                if (i > 0 && curY + pillHeight > maxBottomY) break
                val label = badges[i].displayText
                if (label.isEmpty()) continue
                val pillW = pillWidths[i]
                val leftX = leftAnchorX
                val rightX = (leftX + pillW).coerceAtMost(maxRightX)
                topPills.add(PillBox(leftX, curY, rightX, curY + pillHeight))
                curY += pillHeight + gapY
            }
            val camRect = if (hasCamBadge && camPillWidth > 0f) {
                val camLeft = (contentLeftX + (availWidth - camPillWidth) * 0.5f).coerceAtLeast(leftAnchorX)
                val camRight = (camLeft + camPillWidth).coerceAtMost(maxRightX)
                val camTop = (bottomCamY - pillHeight).coerceAtLeast(contentTopY)
                PillBox(camLeft, camTop, camRight, bottomCamY)
            } else {
                null
            }
            return DebugBadgeLayout(topLeftPills = topPills, bottomCenterCamPill = camRect)
        }

        private fun ensureMetrics(view: ImageView, w: Int, h: Int) {
            val density = view.resources?.displayMetrics?.density?.takeIf { it > 0f } ?: 2.75f
            ensureMetricsRaw(
                w = w,
                h = h,
                density = density,
                padL = view.paddingLeft,
                padT = view.paddingTop,
                padR = view.paddingRight,
                padB = view.paddingBottom,
            )
        }

        private fun ensureMetricsRaw(
            w: Int,
            h: Int,
            density: Float,
            padL: Int,
            padT: Int,
            padR: Int,
            padB: Int,
        ) {
            if (w == cachedWidth &&
                h == cachedHeight &&
                padL == cachedPadLeft &&
                padT == cachedPadTop &&
                padR == cachedPadRight &&
                padB == cachedPadBottom &&
                density == cachedDensity
            ) {
                return
            }

            val curBounds: Rect? = bounds
            if (curBounds != null) {
                if (curBounds.width() != w || curBounds.height() != h) {
                    curBounds.set(0, 0, w, h)
                }
            } else {
                setBounds(0, 0, w, h)
            }

            cachedWidth = w
            cachedHeight = h
            cachedPadLeft = padL
            cachedPadTop = padT
            cachedPadRight = padR
            cachedPadBottom = padB
            cachedDensity = density

            val contentLeft = padL.toFloat()
            val contentTop = padT.toFloat()
            val contentRight = (w - padR).toFloat().coerceAtLeast(contentLeft + 1f)
            val contentBottom = (h - padB).toFloat().coerceAtLeast(contentTop + 1f)
            val availW = (contentRight - contentLeft).coerceAtLeast(1f)
            val availH = (contentBottom - contentTop).coerceAtLeast(1f)

            contentLeftX = contentLeft
            contentTopY = contentTop
            availWidth = availW

            // Scale pill dimensions smoothly with actual ImageView card width while keeping edge inset
            // pinned to Cloudstream's 1dp native badge margin (flush near top/left edges).
            val refWidthPx = REF_CARD_WIDTH_DP * density
            val cardScale = (availW / refWidthPx).coerceIn(0.72f, 1.45f)
            val unit = density * cardScale

            val edgeInset = kotlin.math.round(EDGE_INSET_DP * density).coerceAtLeast(1f)
            val bottomInset = kotlin.math.round(BOTTOM_CAM_INSET_DP * density).coerceAtLeast(1f)
            leftAnchorX = contentLeft + edgeInset
            maxRightX = (contentRight - edgeInset).coerceAtLeast(leftAnchorX + 1f)
            startTopY = contentTop + edgeInset
            bottomCamY = (contentBottom - bottomInset).coerceAtLeast(startTopY + 1f)

            pillHeight = kotlin.math.round(BASE_PILL_HEIGHT_DP * unit).coerceAtLeast(14f)
            cornerRadius = pillHeight * 0.5f
            gapY = kotlin.math.round(BASE_GAP_Y_DP * unit).coerceAtLeast(2f)
            maxBottomY = if (hasCamBadge) {
                (bottomCamY - pillHeight - gapY).coerceAtLeast(startTopY + pillHeight)
            } else {
                contentTop + availH * 0.85f
            }

            val padX = kotlin.math.round(BASE_PAD_X_DP * unit).coerceAtLeast(4f)

            val baseTextPx = BASE_TEXT_SIZE_DP * unit
            val minTextPx = BASE_MIN_TEXT_SIZE_DP * unit
            val maxPillWidth = ((availW - edgeInset * 2f) * 0.94f).coerceAtLeast(pillHeight)
            val maxTextWidth = (maxPillWidth - padX * 2f).coerceAtLeast(16f)

            for (i in 0 until pillCount) {
                val label = badges[i].displayText
                var textSize = baseTextPx
                textPaint.textSize = textSize
                var measured = textPaint.measureText(label)
                if (measured > maxTextWidth && measured > 0f) {
                    textSize = (baseTextPx * (maxTextWidth / measured)).coerceAtLeast(minTextPx)
                    textPaint.textSize = textSize
                    measured = textPaint.measureText(label)
                }
                textPaint.getFontMetrics(fontMetricsBuf)
                pillTextSizes[i] = textSize
                pillTextWidths[i] = measured
                val effectiveMeasured = if (measured > 0f) measured else (baseTextPx * label.length * 0.55f)
                pillWidths[i] = kotlin.math.ceil((effectiveMeasured + padX * 2f).toDouble()).toFloat()
                    .coerceAtMost(maxPillWidth)
                pillBaselines[i] = pillHeight * 0.5f - (fontMetricsBuf.ascent + fontMetricsBuf.descent) * 0.5f
            }

            if (hasCamBadge) {
                var textSize = baseTextPx
                textPaint.textSize = textSize
                var measured = textPaint.measureText(CAM_BADGE_LABEL)
                if (measured > maxTextWidth && measured > 0f) {
                    textSize = (baseTextPx * (maxTextWidth / measured)).coerceAtLeast(minTextPx)
                    textPaint.textSize = textSize
                    measured = textPaint.measureText(CAM_BADGE_LABEL)
                }
                textPaint.getFontMetrics(fontMetricsBuf)
                camTextSize = textSize
                camTextWidth = measured
                val effectiveMeasured = if (measured > 0f) measured else (baseTextPx * 2.1f)
                camPillWidth = kotlin.math.ceil((effectiveMeasured + padX * 2f).toDouble()).toFloat()
                    .coerceAtMost(maxPillWidth)
                camBaseline = pillHeight * 0.5f - (fontMetricsBuf.ascent + fontMetricsBuf.descent) * 0.5f
            } else {
                camPillWidth = 0f
            }
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            cachedWidth = -1
        }

        private fun drawPill(
            canvas: Canvas,
            leftX: Float,
            topY: Float,
            rightX: Float,
            bottomY: Float,
            bgColor: Int,
            label: String,
            textSize: Float,
            textWidth: Float,
            baselineOffset: Float,
        ) {
            val pillW = rightX - leftX
            pillRect.set(leftX, topY, rightX, bottomY)

            bgPaint.color = bgColor
            canvas.drawRoundRect(pillRect, cornerRadius, cornerRadius, bgPaint)

            textPaint.textSize = textSize
            val textX = leftX + (pillW - textWidth) * 0.5f
            val baselineY = topY + baselineOffset
            canvas.drawText(label, textX, baselineY, textPaint)
        }

        override fun draw(canvas: Canvas) {
            if (pillCount == 0 && !hasCamBadge) return
            val view = imageViewRef.get() ?: return
            val expected = expectedDrawableRef.get()
            val current = view.drawable

            // Guard against RecyclerView recycling where a card with posterUrl == null calls
            // imageView.setImageResource(R.drawable.default_cover) directly without passing through Coil.
            if (expected == null || current == null || current !== expected) {
                if (!detachScheduled) {
                    detachScheduled = true
                    val self = this
                    view.post {
                        if (view.getTag(LOTUS_BADGE_VIEW_TAG) === self) {
                            clearBadgeOverlay(view)
                        } else {
                            runCatching { view.overlay.remove(self) }
                        }
                    }
                }
                return
            }

            val w = view.width
            val h = view.height
            if (w <= 0 || h <= 0) return

            ensureMetrics(view, w, h)

            var curY = startTopY
            for (i in 0 until pillCount) {
                if (i > 0 && curY + pillHeight > maxBottomY) break
                val label = badges[i].displayText
                if (label.isEmpty()) continue

                val pillW = pillWidths[i]
                val leftX = leftAnchorX
                val rightX = (leftX + pillW).coerceAtMost(maxRightX)
                val bottomY = curY + pillHeight

                drawPill(
                    canvas = canvas,
                    leftX = leftX,
                    topY = curY,
                    rightX = rightX,
                    bottomY = bottomY,
                    bgColor = pillColors[i],
                    label = label,
                    textSize = pillTextSizes[i],
                    textWidth = pillTextWidths[i],
                    baselineOffset = pillBaselines[i],
                )

                curY += pillHeight + gapY
            }

            if (hasCamBadge && camPillWidth > 0f) {
                val camLeftX = (contentLeftX + (availWidth - camPillWidth) * 0.5f).coerceAtLeast(leftAnchorX)
                val camRightX = (camLeftX + camPillWidth).coerceAtMost(maxRightX)
                val camTopY = (bottomCamY - pillHeight).coerceAtLeast(contentTopY)
                drawPill(
                    canvas = canvas,
                    leftX = camLeftX,
                    topY = camTopY,
                    rightX = camRightX,
                    bottomY = bottomCamY,
                    bgColor = CAM_PILL_COLOR,
                    label = CAM_BADGE_LABEL,
                    textSize = camTextSize,
                    textWidth = camTextWidth,
                    baselineOffset = camBaseline,
                )
            }
        }

        override fun setAlpha(alpha: Int) {}

        override fun setColorFilter(colorFilter: ColorFilter?) {}

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
