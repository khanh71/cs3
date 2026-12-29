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

    internal const val INTERCEPTOR_MARKER_PREFIX = "lotus_poster_badge_interceptor:"
    private const val ENGINE_INTERCEPTOR_CLASS_NAME = "coil3.intercept.EngineInterceptor"

    // Reference Cloudstream card width in dp (standard ~110dp poster card)
    private const val REF_CARD_WIDTH_DP = 110f
    private const val BASE_INSET_DP = 4.5f
    private const val BASE_PILL_HEIGHT_DP = 16.5f
    private const val BASE_TEXT_SIZE_DP = 9.5f
    private const val BASE_MIN_TEXT_SIZE_DP = 6.5f
    private const val BASE_PAD_X_DP = 6.0f
    private const val BASE_GAP_Y_DP = 2.8f
    private const val BASE_BORDER_STROKE_DP = 0.65f
    private const val BASE_SHADOW_OFFSET_DP = 0.85f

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
                        candidate !== existingOwned &&
                            candidate.toString() != marker &&
                            candidate.javaClass.classLoader !== myClassLoader
                    },
                    appendInterceptor = newInterceptor,
                )

                val rebuiltLoader = currentLoader.newBuilder()
                    .components(updatedRegistry)
                    .build()
                SingletonImageLoader.setUnsafe(rebuiltLoader)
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
            val firstLotus = runCatching {
                loader.components.interceptors.firstOrNull {
                    it.toString().startsWith(INTERCEPTOR_MARKER_PREFIX)
                }
            }.getOrNull() ?: return true
            val isLeader = firstLotus === this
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

            if (imageView == null) {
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

        private val pillCount = badges.size
        private val pillColors = IntArray(pillCount) { idx ->
            when (badges[idx].kind) {
                NguonCParser.AudioServerKind.LONG_TIENG -> 0xF6C2410C.toInt()  // Rich Deep Orange
                NguonCParser.AudioServerKind.THUYET_MINH -> 0xF61D4ED8.toInt() // Crisp Royal Blue
                NguonCParser.AudioServerKind.PHU_DE -> 0xF618181B.toInt()      // Solid Charcoal Black
                NguonCParser.AudioServerKind.TRAILER -> 0xF6BE123C.toInt()     // Vivid Crimson
                NguonCParser.AudioServerKind.OTHER -> 0xF618181B.toInt()
            }
        }
        private val pillTextSizes = FloatArray(pillCount)
        private val pillTextWidths = FloatArray(pillCount)
        private val pillWidths = FloatArray(pillCount)
        private val pillBaselines = FloatArray(pillCount)

        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0x5C000000
        }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0x58FFFFFF
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            boldSansTypeface?.let { typeface = it }
            hinting = Paint.HINTING_ON
        }

        private val pillRect = RectF()
        private val shadowRect = RectF()
        private val borderRect = RectF()

        private var cachedWidth = -1
        private var cachedHeight = -1
        private var cachedPadLeft = -1
        private var cachedPadTop = -1
        private var cachedPadRight = -1
        private var cachedPadBottom = -1
        private var cachedDensity = -1f

        private var rightAnchorX = 0f
        private var minLeftX = 0f
        private var startTopY = 0f
        private var maxBottomY = 0f
        private var pillHeight = 0f
        private var cornerRadius = 0f
        private var gapY = 0f
        private var shadowOffset = 0f
        private var borderHalfInset = 0f
        private var borderRadius = 0f
        private var detachScheduled = false

        override fun toString(): String = "lotus_poster_badge_drawable:$badgeMask"

        private fun ensureMetrics(view: ImageView, w: Int, h: Int) {
            val density = view.resources?.displayMetrics?.density?.takeIf { it > 0f } ?: 2.75f
            val padL = view.paddingLeft
            val padT = view.paddingTop
            val padR = view.paddingRight
            val padB = view.paddingBottom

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

            cachedWidth = w
            cachedHeight = h
            cachedPadLeft = padL
            cachedPadTop = padT
            cachedPadRight = padR
            cachedPadBottom = padB
            cachedDensity = density

            if (bounds.width() != w || bounds.height() != h) {
                setBounds(0, 0, w, h)
            }

            val contentLeft = padL.toFloat()
            val contentTop = padT.toFloat()
            val contentRight = (w - padR).toFloat().coerceAtLeast(contentLeft + 1f)
            val contentBottom = (h - padB).toFloat().coerceAtLeast(contentTop + 1f)
            val availW = (contentRight - contentLeft).coerceAtLeast(1f)
            val availH = (contentBottom - contentTop).coerceAtLeast(1f)

            // Scale smoothly with actual ImageView card width while anchored to dp density
            val refWidthPx = REF_CARD_WIDTH_DP * density
            val cardScale = (availW / refWidthPx).coerceIn(0.72f, 1.45f)
            val unit = density * cardScale

            val inset = kotlin.math.round(BASE_INSET_DP * unit).coerceAtLeast(2f)
            rightAnchorX = contentRight - inset
            minLeftX = contentLeft + inset
            startTopY = contentTop + inset
            maxBottomY = contentTop + availH * 0.85f

            pillHeight = kotlin.math.round(BASE_PILL_HEIGHT_DP * unit).coerceAtLeast(14f)
            cornerRadius = pillHeight * 0.5f
            gapY = kotlin.math.round(BASE_GAP_Y_DP * unit).coerceAtLeast(2f)
            val padX = kotlin.math.round(BASE_PAD_X_DP * unit).coerceAtLeast(4f)
            shadowOffset = kotlin.math.round(BASE_SHADOW_OFFSET_DP * unit).coerceAtLeast(1f)

            val strokeW = (BASE_BORDER_STROKE_DP * unit).coerceAtLeast(1f)
            borderPaint.strokeWidth = strokeW
            borderHalfInset = strokeW * 0.5f
            borderRadius = (cornerRadius - borderHalfInset).coerceAtLeast(0f)

            val baseTextPx = BASE_TEXT_SIZE_DP * unit
            val minTextPx = BASE_MIN_TEXT_SIZE_DP * unit
            val maxPillWidth = ((availW - inset * 2f) * 0.94f).coerceAtLeast(pillHeight)
            val maxTextWidth = (maxPillWidth - padX * 2f).coerceAtLeast(16f)

            textPaint.setShadowLayer(0.9f * unit, 0f, 0.5f * unit, 0x88000000.toInt())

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
                val fm = textPaint.fontMetrics
                pillTextSizes[i] = textSize
                pillTextWidths[i] = measured
                pillWidths[i] = kotlin.math.ceil((measured + padX * 2f).toDouble()).toFloat()
                    .coerceAtMost(maxPillWidth)
                pillBaselines[i] = pillHeight * 0.5f - (fm.ascent + fm.descent) * 0.5f
            }
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            cachedWidth = -1
        }

        override fun draw(canvas: Canvas) {
            if (pillCount == 0) return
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
                val leftX = (rightAnchorX - pillW).coerceAtLeast(minLeftX)
                val rightX = leftX + pillW
                val bottomY = curY + pillHeight

                shadowRect.set(leftX, curY + shadowOffset, rightX, bottomY + shadowOffset)
                pillRect.set(leftX, curY, rightX, bottomY)
                borderRect.set(
                    leftX + borderHalfInset,
                    curY + borderHalfInset,
                    rightX - borderHalfInset,
                    bottomY - borderHalfInset,
                )

                bgPaint.color = pillColors[i]
                canvas.drawRoundRect(shadowRect, cornerRadius, cornerRadius, shadowPaint)
                canvas.drawRoundRect(pillRect, cornerRadius, cornerRadius, bgPaint)
                canvas.drawRoundRect(borderRect, borderRadius, borderRadius, borderPaint)

                textPaint.textSize = pillTextSizes[i]
                val textX = leftX + (pillW - pillTextWidths[i]) * 0.5f
                val baselineY = curY + pillBaselines[i]
                canvas.drawText(label, textX, baselineY, textPaint)

                curY += pillHeight + gapY
            }
        }

        override fun setAlpha(alpha: Int) {}

        override fun setColorFilter(colorFilter: ColorFilter?) {}

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
