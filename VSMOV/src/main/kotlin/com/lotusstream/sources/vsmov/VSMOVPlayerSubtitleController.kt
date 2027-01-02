package com.lotusstream.sources.vsmov

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.ui.player.CSPlayerEvent
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.IPlayer
import com.lagradost.cloudstream3.ui.player.PlayerAttachedEvent
import com.lagradost.cloudstream3.ui.player.PlayerEvent
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitlesUpdatedEvent
import com.lagradost.cloudstream3.ui.player.TracksChangedEvent
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lotusstream.NguonCParser
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap

/**
 * Zero-polling, event-driven Cloudstream player subtitle synchronizer for VSMOV.
 *
 * Why this is needed:
 * - Cloudstream stores all external `SubtitleFile` tracks (`SubtitleOrigin.URL`) in a single episode-wide
 *   set (`GeneratorPlayer.currentSubs`), shared across every `ExtractorLink` of a movie/episode.
 * - Without active synchronization, switching in-player from `VSMOV - Phụ đề` to `VSMOV - Thuyết minh` or
 *   `VSMOV - Lồng tiếng` (or resolving `VSMOV - Phụ đề` in the background while `Lồng tiếng` is already
 *   playing) leaves soft subtitles enabled on top of dubbed/voiceover audio — and background subtitle
 *   arrival even triggers an unnecessary mid-playback `player.reloadPlayer()` inside `GeneratorPlayer`.
 *
 * Key performance & safety properties:
 * 1. Zero Polling & Zero Extra Network I/O:
 *    - Reacts strictly to `GeneratorPlayer` lifecycle events (`PlayerAttachedEvent`, `TracksChangedEvent`,
 *      `SubtitlesUpdatedEvent`, and `viewModel.currentSubs` / `currentLinks` `LiveData` updates).
 * 2. O(1) In-Place Track Toggle (`setPreferredSubtitles(null)` / `IS_ACTIVE`):
 *    - Disables text tracks directly on Media3 `DefaultTrackSelector` (`setPreferredSubtitles(null)`) with
 *      zero `reloadPlayer()` calls, and temporarily pauses `GeneratorPlayer.preferredAutoSelectSubtitles`
 *      in memory (never mutating persistent `SharedPreferences`) while a non-subtitle VSMOV audio source is
 *      active so background `.vtt` arrivals never force a mid-buffer player reload.
 * 3. Strict VSMOV Isolation & Clean `PathClassLoader` Unload:
 *    - Non-VSMOV links (`VsmovLinkSubMode.NOT_VSMOV`) immediately restore any paused in-memory preference
 *      and run zero track mutations.
 *    - `uninstall()` detaches all `ActivityLifecycleCallbacks`, `FragmentLifecycleCallbacks`, and wrapped
 *      `CS3IPlayer.eventHandler` references cleanly on `VSMOVPlugin.beforeUnload()`.
 */
object VSMOVPlayerSubtitleController {

    internal enum class VsmovLinkSubMode {
        NOT_VSMOV,
        SUB_ON,
        SUB_OFF,
    }

    internal enum class SyncTrigger {
        PLAYER_ATTACHED,
        SUBS_UPDATED,
        TRACKS_CHANGED,
    }

    /**
     * Pure, deterministic subtitle-selection state machine decoupled from Android UI classes so unit tests
     * can verify every source-switch, background-sub-arrival, manual-override, and non-VSMOV transition.
     */
    internal class SubtitleSyncEngine<Sub : Any>(
        initialUserAutoSelectLang: String?,
        private val subNameOf: (Sub) -> String?,
        private val subLangOf: (Sub) -> String?,
        private val subMatchesCode: ((Sub, String) -> Boolean)? = null,
    ) {
        interface HostBridge<Sub : Any> {
            fun getPreferredAutoSelectLang(): String?
            fun setPreferredAutoSelectLang(lang: String?)
            fun getCurrentPreferredSubtitle(): Sub?
            fun setGeneratorSelectedSubtitle(sub: Sub?)
            /** Applies subtitle to `IPlayer.setPreferredSubtitles(sub)`; returns `true` iff `REQUIRES_RELOAD`. */
            fun applyPlayerPreferredSubtitle(sub: Sub?): Boolean
            fun reloadPlayerForLateSubtitle()
            fun getAvailableSubtitles(): Collection<Sub>
        }

        var savedUserAutoSelectLang: String? = initialUserAutoSelectLang?.takeIf { it.isNotEmpty() }
            private set
        var autoSelectPausedByVsmov: Boolean = false
            private set
        var lastLinkIdentity: String? = null
            private set
        var autoSelectedForCurrentLink: Boolean = false
            private set
        var reloadedOnceForCurrentLink: Boolean = false
            private set
        var activeTargetSub: Sub? = null
            private set
        private var inSyncCall: Boolean = false

        fun sync(
            linkIdentity: String?,
            mode: VsmovLinkSubMode,
            trigger: SyncTrigger,
            host: HostBridge<Sub>,
        ) {
            if (inSyncCall) return
            inSyncCall = true
            try {
                val linkChanged = linkIdentity != lastLinkIdentity
                if (linkChanged) {
                    lastLinkIdentity = linkIdentity
                    autoSelectedForCurrentLink = false
                    reloadedOnceForCurrentLink = false
                    activeTargetSub = null
                }

                when (mode) {
                    VsmovLinkSubMode.NOT_VSMOV -> {
                        restorePausedAutoSelectIfNeeded(host)
                    }

                    VsmovLinkSubMode.SUB_OFF -> {
                        val currentPref = host.getPreferredAutoSelectLang()
                        if (!autoSelectPausedByVsmov) {
                            if (!currentPref.isNullOrEmpty()) {
                                savedUserAutoSelectLang = currentPref
                            }
                            host.setPreferredAutoSelectLang("")
                            autoSelectPausedByVsmov = true
                        } else if (!currentPref.isNullOrEmpty()) {
                            // `GeneratorPlayer.setSubtitles(sub, save = true)` wrote a non-empty IETF tag
                            // because the user manually picked a subtitle on this active link.
                            savedUserAutoSelectLang = currentPref
                            if (!linkChanged) {
                                return
                            }
                            host.setPreferredAutoSelectLang("")
                        }

                        if (linkChanged || host.getCurrentPreferredSubtitle() != null) {
                            host.setGeneratorSelectedSubtitle(null)
                            host.applyPlayerPreferredSubtitle(null)
                        }
                    }

                    VsmovLinkSubMode.SUB_ON -> {
                        restorePausedAutoSelectIfNeeded(host)
                        val currentPref = host.getPreferredAutoSelectLang()
                        if (!currentPref.isNullOrEmpty()) {
                            savedUserAutoSelectLang = currentPref
                        }

                        if (!autoSelectedForCurrentLink) {
                            val available = host.getAvailableSubtitles()
                            val existing = host.getCurrentPreferredSubtitle()
                            if (existing != null && available.contains(existing)) {
                                activeTargetSub = existing
                                autoSelectedForCurrentLink = true
                                host.setGeneratorSelectedSubtitle(existing)
                                host.applyPlayerPreferredSubtitle(existing)
                            } else if (available.isNotEmpty()) {
                                val chosen = choosePreferredSubtitle(
                                    candidates = available,
                                    preferredLangCode = savedUserAutoSelectLang,
                                    nameOf = subNameOf,
                                    langOf = subLangOf,
                                    matchesCode = subMatchesCode,
                                )
                                if (chosen != null) {
                                    activeTargetSub = chosen
                                    autoSelectedForCurrentLink = true
                                    host.setGeneratorSelectedSubtitle(chosen)
                                    val needsReload = host.applyPlayerPreferredSubtitle(chosen)
                                    if (needsReload && !reloadedOnceForCurrentLink) {
                                        reloadedOnceForCurrentLink = true
                                        host.reloadPlayerForLateSubtitle()
                                    }
                                }
                            }
                        } else if (trigger == SyncTrigger.TRACKS_CHANGED) {
                            val target = activeTargetSub
                            if (target != null) {
                                val current = host.getCurrentPreferredSubtitle()
                                if (current == target) {
                                    // Ensure TrackSelectionOverride is applied once ExoPlayer populates currentTracks
                                    host.applyPlayerPreferredSubtitle(target)
                                } else {
                                    // User manually changed or disabled subtitles on this active SUB_ON link
                                    activeTargetSub = null
                                }
                            }
                        }
                    }
                }
            } finally {
                inSyncCall = false
            }
        }

        fun onCleanup(host: HostBridge<Sub>) {
            restorePausedAutoSelectIfNeeded(host)
        }

        private fun restorePausedAutoSelectIfNeeded(host: HostBridge<Sub>) {
            if (autoSelectPausedByVsmov) {
                host.setPreferredAutoSelectLang(savedUserAutoSelectLang)
                autoSelectPausedByVsmov = false
            }
        }
    }

    internal fun classifyExtractorLinkMode(link: ExtractorLink?): VsmovLinkSubMode {
        if (link == null) return VsmovLinkSubMode.NOT_VSMOV
        when (link.extractorData) {
            VSMOVStreamResolver.EXTRACTOR_DATA_SUB_ON -> return VsmovLinkSubMode.SUB_ON
            VSMOVStreamResolver.EXTRACTOR_DATA_SUB_OFF -> return VsmovLinkSubMode.SUB_OFF
        }
        val source = link.source
        val name = link.name
        if (source.equals("StreamVSMOV", ignoreCase = true) || name.equals("StreamVSMOV", ignoreCase = true)) {
            return VsmovLinkSubMode.SUB_ON
        }
        val label = extractVsmovServerSuffix(name) ?: extractVsmovServerSuffix(source) ?: return VsmovLinkSubMode.NOT_VSMOV
        return if (VSMOVStreamResolver.isSubtitleAudioSource(label, label)) {
            VsmovLinkSubMode.SUB_ON
        } else {
            VsmovLinkSubMode.SUB_OFF
        }
    }

    private fun extractVsmovServerSuffix(rawLabel: String?): String? {
        if (rawLabel.isNullOrBlank()) return null
        val trimmed = rawLabel.trim()
        if (!trimmed.regionMatches(0, VSMOV_LINK_PREFIX, 0, VSMOV_LINK_PREFIX.length, ignoreCase = true)) {
            return null
        }
        return trimmed.substring(VSMOV_LINK_PREFIX.length).trim().takeIf { it.isNotEmpty() }
    }

    internal fun <T : Any> choosePreferredSubtitle(
        candidates: Collection<T>,
        preferredLangCode: String?,
        nameOf: (T) -> String?,
        langOf: (T) -> String?,
        matchesCode: ((T, String) -> Boolean)? = null,
    ): T? {
        if (candidates.isEmpty()) return null
        val cleanPref = preferredLangCode?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanPref != null) {
            for (item in candidates) {
                val matched = runCatching { matchesCode?.invoke(item, cleanPref) }.getOrNull() == true ||
                    matchesLanguageToken(langOf(item), nameOf(item), cleanPref)
                if (matched) return item
            }
        }
        for (item in candidates) {
            if (isVietnameseTrack(langOf(item), nameOf(item))) {
                return item
            }
        }
        return candidates.firstOrNull()
    }

    private fun matchesLanguageToken(rawLang: String?, rawName: String?, pref: String): Boolean {
        val normPref = pref.lowercase(Locale.ROOT)
        if (normPref == "vi" || normPref == "vie" || normPref.startsWith("vi-")) {
            return isVietnameseTrack(rawLang, rawName)
        }
        val langLower = rawLang?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (langLower.isNotEmpty() && (langLower == normPref || langLower.startsWith("$normPref-"))) {
            return true
        }
        val nameFolded = NguonCParser.foldVietnameseAscii(rawName)
        if (normPref == "en" || normPref == "eng" || normPref.startsWith("en-")) {
            return langLower == "en" || langLower == "eng" ||
                nameFolded.contains("tieng anh") || nameFolded.contains("english")
        }
        return nameFolded == normPref
    }

    private fun isVietnameseTrack(rawLang: String?, rawName: String?): Boolean {
        val langLower = rawLang?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (langLower == "vi" || langLower == "vie" || langLower.startsWith("vi-")) return true
        val foldedName = NguonCParser.foldVietnameseAscii(rawName)
        return foldedName == "vi" ||
            foldedName == "vie" ||
            foldedName.contains("tieng viet") ||
            foldedName.contains("vietnamese") ||
            foldedName.contains("vietsub")
    }

    private const val VSMOV_LINK_PREFIX = "VSMOV -"
    private const val CS3_PLAYER_CLASS_NAME = "com.lagradost.cloudstream3.ui.player.CS3IPlayer"

    private class ReflectionHandles {
        val genViewModelField: Field? = findDeclaredField(GeneratorPlayer::class.java, "viewModel")
        val genCurrentSubsField: Field? = findDeclaredField(GeneratorPlayer::class.java, "currentSubs")
        val genCurrentSelectedLinkField: Field? = findDeclaredField(GeneratorPlayer::class.java, "currentSelectedLink")
        val genCurrentSelectedSubsField: Field? = findDeclaredField(GeneratorPlayer::class.java, "currentSelectedSubtitles")
        val genPreferredAutoSelectField: Field? = findDeclaredField(GeneratorPlayer::class.java, "preferredAutoSelectSubtitles")

        @Volatile
        private var cs3ClassResolved = false

        @Volatile
        var cs3CurrentLinkField: Field? = null
            private set

        @Volatile
        var cs3EventHandlerField: Field? = null
            private set

        @Volatile
        var cs3SubtitleHelperField: Field? = null
            private set

        @Volatile
        var subtitleHelperAllSubsField: Field? = null
            private set

        @Volatile
        private var vmClassResolved = false

        @Volatile
        var vmGetCurrentSubsLiveMethod: Method? = null
            private set

        @Volatile
        var vmGetCurrentLinksLiveMethod: Method? = null
            private set

        @Volatile
        var vmGetStateMethod: Method? = null
            private set

        @Volatile
        var videoStateGetSubtitlesMethod: Method? = null
            private set

        @Volatile
        var videoLiveGetValueMethod: Method? = null
            private set

        fun ensureCs3Fields(playerInstance: Any) {
            if (cs3ClassResolved) return
            val cls = playerInstance.javaClass
            if (cls.name == CS3_PLAYER_CLASS_NAME) {
                cs3CurrentLinkField = findDeclaredField(cls, "currentLink")
                cs3EventHandlerField = findDeclaredField(cls, "eventHandler")
                val helperField = findDeclaredField(cls, "subtitleHelper")
                cs3SubtitleHelperField = helperField
                if (helperField != null) {
                    subtitleHelperAllSubsField = findDeclaredField(helperField.type, "allSubtitles")
                }
                cs3ClassResolved = true
            }
        }

        fun ensureViewModelMethods(vmInstance: Any) {
            if (vmClassResolved) return
            val cls = vmInstance.javaClass
            // Cloudstream 2027+ renamed `getCurrentSubs()` -> `getCurrentSubtitles(): LiveData<VideoLive<Set<SubtitleData>>>`
            vmGetCurrentSubsLiveMethod = findZeroArgMethod(cls, "getCurrentSubtitles")
                ?: findZeroArgMethod(cls, "getCurrentSubs")
            vmGetCurrentLinksLiveMethod = findZeroArgMethod(cls, "getCurrentLinks")
            val stateGetter = findZeroArgMethod(cls, "getState")
            vmGetStateMethod = stateGetter
            if (stateGetter != null) {
                videoStateGetSubtitlesMethod = findZeroArgMethod(stateGetter.returnType, "getSubtitles")
            }
            vmClassResolved = true
        }

        fun unwrapLiveValue(raw: Any?): Any? {
            if (raw == null || raw is Collection<*>) return raw
            var getter = videoLiveGetValueMethod
            if (getter == null || !getter.declaringClass.isInstance(raw)) {
                getter = findZeroArgMethod(raw.javaClass, "getValue")
                if (getter != null) {
                    videoLiveGetValueMethod = getter
                }
            }
            return if (getter != null) runCatching { getter.invoke(raw) }.getOrNull() else raw
        }

        private fun findDeclaredField(cls: Class<*>, name: String): Field? {
            return runCatching {
                cls.getDeclaredField(name).apply { isAccessible = true }
            }.getOrNull()
        }

        private fun findZeroArgMethod(cls: Class<*>, name: String): Method? {
            return runCatching {
                cls.getMethod(name).apply { isAccessible = true }
            }.getOrNull()
        }
    }

    private val reflection: ReflectionHandles by lazy(LazyThreadSafetyMode.PUBLICATION) { ReflectionHandles() }

    private class ActivePlayerBinding(
        val fragmentRef: WeakReference<GeneratorPlayer>,
        val hostBridge: SubtitleSyncEngine.HostBridge<SubtitleData>,
        val engine: SubtitleSyncEngine<SubtitleData>,
    ) {
        @Volatile
        var hookedPlayerRef: WeakReference<IPlayer>? = null

        @Volatile
        var originalEventHandler: Function1<PlayerEvent, Unit>? = null

        @Volatile
        var wrapperEventHandler: Function1<PlayerEvent, Unit>? = null
    }

    private val lifecycleLock = Any()

    @Volatile
    private var appRef: WeakReference<Application>? = null

    @Volatile
    private var activityCallbacks: Application.ActivityLifecycleCallbacks? = null

    private val attachedActivities = Collections.newSetFromMap(WeakHashMap<FragmentActivity, Boolean>())
    private val activeBindings = WeakHashMap<GeneratorPlayer, ActivePlayerBinding>()

    private val mainHandler: Handler? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        runCatching {
            val looper = Looper.getMainLooper()
            if (looper != null) Handler(looper) else null
        }.getOrNull()
    }

    private val fragmentCallbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(
            fm: FragmentManager,
            f: Fragment,
            v: View,
            savedInstanceState: Bundle?,
        ) {
            if (f is GeneratorPlayer) {
                runCatching { attachToGeneratorPlayer(f) }
            }
        }

        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
            if (f is GeneratorPlayer) {
                runCatching { detachFromGeneratorPlayer(f) }
            }
        }
    }

    fun install(context: Context?) {
        if (context == null) return
        runCatching {
            val app = resolveApplication(context)
            synchronized(lifecycleLock) {
                if (app != null && activityCallbacks == null) {
                    val cb = object : Application.ActivityLifecycleCallbacks {
                        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                            registerFragmentHookIfNeeded(activity)
                        }

                        override fun onActivityStarted(activity: Activity) {
                            registerFragmentHookIfNeeded(activity)
                        }

                        override fun onActivityResumed(activity: Activity) {
                            registerFragmentHookIfNeeded(activity)
                        }

                        override fun onActivityPaused(activity: Activity) {}
                        override fun onActivityStopped(activity: Activity) {}
                        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
                        override fun onActivityDestroyed(activity: Activity) {}
                    }
                    app.registerActivityLifecycleCallbacks(cb)
                    appRef = WeakReference(app)
                    activityCallbacks = cb
                }
            }

            // Also attach immediately to any already-running MainActivity (supports dynamic plugin install/update)
            val liveActivity = unwrapActivity(context) ?: runCatching { CommonActivity.activity }.getOrNull()
            if (liveActivity != null) {
                runOnMainThread {
                    registerFragmentHookIfNeeded(liveActivity)
                    if (liveActivity is FragmentActivity) {
                        inspectExistingFragments(liveActivity.supportFragmentManager)
                    }
                }
            }
        }
    }

    fun uninstall() {
        runCatching {
            val appToUnregister: Application?
            val cbToUnregister: Application.ActivityLifecycleCallbacks?
            val activitiesSnapshot: List<FragmentActivity>
            val bindingsSnapshot: List<Pair<GeneratorPlayer, ActivePlayerBinding>>

            synchronized(lifecycleLock) {
                appToUnregister = appRef?.get()
                cbToUnregister = activityCallbacks
                appRef = null
                activityCallbacks = null

                activitiesSnapshot = ArrayList(attachedActivities)
                attachedActivities.clear()

                bindingsSnapshot = activeBindings.entries.map { it.key to it.value }
                activeBindings.clear()
            }

            if (appToUnregister != null && cbToUnregister != null) {
                runCatching { appToUnregister.unregisterActivityLifecycleCallbacks(cbToUnregister) }
            }

            runOnMainThread {
                for ((gp, binding) in bindingsSnapshot) {
                    runCatching { restoreBinding(gp, binding) }
                }
                for (act in activitiesSnapshot) {
                    runCatching { act.supportFragmentManager.unregisterFragmentLifecycleCallbacks(fragmentCallbacks) }
                }
            }
        }
    }

    private fun registerFragmentHookIfNeeded(activity: Activity) {
        val fragAct = activity as? FragmentActivity ?: return
        val shouldRegister = synchronized(lifecycleLock) {
            if (activityCallbacks == null && appRef == null) return
            attachedActivities.add(fragAct)
        }
        if (shouldRegister) {
            runCatching {
                fragAct.supportFragmentManager.registerFragmentLifecycleCallbacks(fragmentCallbacks, true)
            }
        }
    }

    private fun inspectExistingFragments(fm: FragmentManager) {
        runCatching {
            for (frag in fm.fragments) {
                if (frag is GeneratorPlayer && frag.view != null) {
                    attachToGeneratorPlayer(frag)
                }
                if (frag.isAdded) {
                    inspectExistingFragments(frag.childFragmentManager)
                }
            }
        }
    }

    private fun attachToGeneratorPlayer(gp: GeneratorPlayer) {
        synchronized(lifecycleLock) {
            if (activeBindings.containsKey(gp)) return
        }

        val handles = reflection
        val initialPref = runCatching { handles.genPreferredAutoSelectField?.get(gp) as? String }.getOrNull()

        val bridge = object : SubtitleSyncEngine.HostBridge<SubtitleData> {
            override fun getPreferredAutoSelectLang(): String? {
                return runCatching { handles.genPreferredAutoSelectField?.get(gp) as? String }.getOrNull()
            }

            override fun setPreferredAutoSelectLang(lang: String?) {
                runCatching { handles.genPreferredAutoSelectField?.set(gp, lang) }
            }

            override fun getCurrentPreferredSubtitle(): SubtitleData? {
                return runCatching { gp.player.getCurrentPreferredSubtitle() }.getOrNull()
            }

            override fun setGeneratorSelectedSubtitle(sub: SubtitleData?) {
                runCatching { handles.genCurrentSelectedSubsField?.set(gp, sub) }
            }

            override fun applyPlayerPreferredSubtitle(sub: SubtitleData?): Boolean {
                return runCatching { gp.player.setPreferredSubtitles(sub) }.getOrDefault(false)
            }

            override fun reloadPlayerForLateSubtitle() {
                runCatching {
                    val ctx = gp.context ?: return
                    val p = gp.player
                    p.saveData()
                    p.reloadPlayer(ctx)
                    p.handleEvent(CSPlayerEvent.Play)
                }
            }

            @Suppress("UNCHECKED_CAST")
            override fun getAvailableSubtitles(): Collection<SubtitleData> {
                val fromField = runCatching {
                    handles.genCurrentSubsField?.get(gp) as? Collection<SubtitleData>
                }.getOrNull()
                if (!fromField.isNullOrEmpty()) return fromField

                val vm = runCatching { handles.genViewModelField?.get(gp) }.getOrNull()
                if (vm != null) {
                    handles.ensureViewModelMethods(vm)
                    val stateObj = runCatching { handles.vmGetStateMethod?.invoke(vm) }.getOrNull()
                    if (stateObj != null) {
                        val stateSubs = runCatching {
                            handles.videoStateGetSubtitlesMethod?.invoke(stateObj) as? Collection<SubtitleData>
                        }.getOrNull()
                        if (!stateSubs.isNullOrEmpty()) return stateSubs
                    }
                    val liveObj = runCatching { handles.vmGetCurrentSubsLiveMethod?.invoke(vm) as? LiveData<*> }.getOrNull()
                    val unwrapped = handles.unwrapLiveValue(liveObj?.value) as? Collection<SubtitleData>
                    if (!unwrapped.isNullOrEmpty()) return unwrapped
                }

                val player = runCatching { gp.player }.getOrNull()
                if (player != null) {
                    handles.ensureCs3Fields(player)
                    val helper = runCatching { handles.cs3SubtitleHelperField?.get(player) }.getOrNull()
                    if (helper != null) {
                        val helperSubs = runCatching {
                            handles.subtitleHelperAllSubsField?.get(helper) as? Collection<SubtitleData>
                        }.getOrNull()
                        if (!helperSubs.isNullOrEmpty()) return helperSubs
                    }
                }

                return emptyList()
            }
        }

        val engine = SubtitleSyncEngine<SubtitleData>(
            initialUserAutoSelectLang = initialPref,
            subNameOf = { it.originalName },
            subLangOf = { it.languageCode ?: it.getIETF_tag() },
            subMatchesCode = { sub, code -> sub.matchesLanguageCode(code) },
        )

        val binding = ActivePlayerBinding(
            fragmentRef = WeakReference(gp),
            hostBridge = bridge,
            engine = engine,
        )

        synchronized(lifecycleLock) {
            activeBindings[gp] = binding
        }

        ensurePlayerEventWrapperInstalled(gp, binding)

        // Observe viewModel subtitles & links LiveData across both legacy (`getCurrentSubs`) and 2027+ (`getCurrentSubtitles`) builds
        val viewOwner = runCatching { gp.viewLifecycleOwner }.getOrNull()
        val vm = runCatching { handles.genViewModelField?.get(gp) }.getOrNull()

        if (viewOwner != null && vm != null) {
            handles.ensureViewModelMethods(vm)
            val subsLiveData = runCatching { handles.vmGetCurrentSubsLiveMethod?.invoke(vm) as? LiveData<*> }.getOrNull()
            @Suppress("UNCHECKED_CAST")
            (subsLiveData as? LiveData<Any?>)?.observe(
                viewOwner,
                Observer {
                    ensurePlayerEventWrapperInstalled(gp, binding)
                    dispatchSync(gp, binding, SyncTrigger.SUBS_UPDATED)
                },
            )

            val linksLiveData = runCatching { handles.vmGetCurrentLinksLiveMethod?.invoke(vm) as? LiveData<*> }.getOrNull()
            @Suppress("UNCHECKED_CAST")
            (linksLiveData as? LiveData<Any?>)?.observe(
                viewOwner,
                Observer {
                    ensurePlayerEventWrapperInstalled(gp, binding)
                },
            )
        }

        dispatchSync(gp, binding, SyncTrigger.PLAYER_ATTACHED)
    }

    private fun detachFromGeneratorPlayer(gp: GeneratorPlayer) {
        val binding = synchronized(lifecycleLock) { activeBindings.remove(gp) } ?: return
        restoreBinding(gp, binding)
    }

    private fun restoreBinding(gp: GeneratorPlayer, binding: ActivePlayerBinding) {
        runCatching { binding.engine.onCleanup(binding.hostBridge) }
        val player = binding.hookedPlayerRef?.get() ?: runCatching { gp.player }.getOrNull() ?: return
        val handles = reflection
        handles.ensureCs3Fields(player)
        val ehField = handles.cs3EventHandlerField ?: return
        runCatching {
            val currentHandler = ehField.get(player)
            if (currentHandler != null && currentHandler === binding.wrapperEventHandler) {
                ehField.set(player, binding.originalEventHandler)
            }
        }
        binding.wrapperEventHandler = null
        binding.originalEventHandler = null
        binding.hookedPlayerRef = null
    }

    @Suppress("UNCHECKED_CAST")
    private fun ensurePlayerEventWrapperInstalled(gp: GeneratorPlayer, binding: ActivePlayerBinding) {
        val player = runCatching { gp.player }.getOrNull() ?: return
        val handles = reflection
        handles.ensureCs3Fields(player)
        val ehField = handles.cs3EventHandlerField ?: return

        val currentHandler = runCatching { ehField.get(player) as? Function1<PlayerEvent, Unit> }.getOrNull()
        if (currentHandler != null && currentHandler === binding.wrapperEventHandler) {
            return
        }

        val downstream = currentHandler
        val wrapper: Function1<PlayerEvent, Unit> = { event ->
            downstream?.invoke(event)
            when (event) {
                is PlayerAttachedEvent -> dispatchSync(gp, binding, SyncTrigger.PLAYER_ATTACHED)
                is TracksChangedEvent, is SubtitlesUpdatedEvent -> dispatchSync(gp, binding, SyncTrigger.TRACKS_CHANGED)
                else -> {}
            }
        }
        runCatching {
            ehField.set(player, wrapper)
            binding.hookedPlayerRef = WeakReference(player)
            binding.originalEventHandler = downstream
            binding.wrapperEventHandler = wrapper
        }
    }

    private fun dispatchSync(
        gp: GeneratorPlayer,
        binding: ActivePlayerBinding,
        trigger: SyncTrigger,
    ) {
        runCatching {
            val link = readActiveExtractorLink(gp)
            val mode = classifyExtractorLinkMode(link)
            val identity = if (link != null) "${link.source}|${link.name}|${link.url}" else null
            binding.engine.sync(
                linkIdentity = identity,
                mode = mode,
                trigger = trigger,
                host = binding.hostBridge,
            )
        }
    }

    private fun readActiveExtractorLink(gp: GeneratorPlayer): ExtractorLink? {
        val handles = reflection
        val player = runCatching { gp.player }.getOrNull()
        if (player != null) {
            handles.ensureCs3Fields(player)
            val fromPlayer = runCatching { handles.cs3CurrentLinkField?.get(player) as? ExtractorLink }.getOrNull()
            if (fromPlayer != null) return fromPlayer
        }
        val selectedPair = runCatching { handles.genCurrentSelectedLinkField?.get(gp) as? Pair<*, *> }.getOrNull()
        return selectedPair?.first as? ExtractorLink
    }

    private fun resolveApplication(context: Context): Application? {
        (context.applicationContext as? Application)?.let { return it }
        var cur: Context? = context
        var depth = 0
        while (cur != null && depth++ < 8) {
            if (cur is Application) return cur
            if (cur is Activity) return cur.application
            cur = (cur as? ContextWrapper)?.baseContext
        }
        return null
    }

    private fun unwrapActivity(context: Context): Activity? {
        var cur: Context? = context
        var depth = 0
        while (cur != null && depth++ < 8) {
            if (cur is Activity) return cur
            cur = (cur as? ContextWrapper)?.baseContext
        }
        return null
    }

    private fun runOnMainThread(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler?.post(block)
        }
    }
}
