/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import ai.sol.next.core.agent.GameFrameWindow
import ai.sol.next.core.agent.GroundedActionResult
import ai.sol.next.core.brain.SolDualMindTelemetry
import ai.sol.next.core.graph.DirectSystemApiOutcome
import ai.sol.next.core.graph.MultiTouchTrack
import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.graph.RealtimePlayParams
import ai.sol.next.core.graph.ScreenSnapshot
import ai.sol.next.core.graph.SolDeepLinkCatalog
import ai.sol.next.core.graph.SolSystemReadIntent
import ai.sol.next.core.graph.SomElement
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.os.MainScreenClickGuard
import ai.sol.next.os.GroundedClickSafety
import ai.sol.next.os.SolSystemApiBridge
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.vision.SolVisionEngine
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Bundle
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.Surface
import java.io.File
import java.text.Normalizer
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.roundToInt

/**
 * 3-Layer Universal Game Runtime Classifier (Native Engines + WeChat/Douyin/QQ Mini-Games + WebGL/Cloud Games):
 *  - Layer 1 (Static APK Probe, cached 0ms): CATEGORY_GAME, FLAG_IS_GAME, package heuristics, and native `.so` engine scan
 *    (`libunity`, `libil2cpp`, `libUE4`, `libcocos*`, `libgodot`, `libfmod`, `libSDL2/3`, `libmagicbrush`, `libminigame`, ...).
 *  - Layer 2 (Live Activity Probe): `AppBrandUI`, `WAGame`, `MiniGame`, `MicroGame`, `UnityPlayerActivity`, `Cocos2dx`, etc.
 *  - Layer 3 (Dynamic Canvas / Continuous Render Surface Probe): fullscreen SurfaceView/TextureView/WebView + sparse A11y
 *    nodes + landscape/continuous-render surface, with sticky per-display hysteresis until exit!
 */
object SolGameRuntimeClassifier {
    private val ENGINE_SO_MARKERS = arrayOf(
        "libunity.so", "libil2cpp.so", "libue4.so", "libunreal.so",
        "libcocos", "libgodot", "libgdx.so", "libfmod", "libsdl2.so", "libsdl3.so",
        "liblaya", "libegret", "libdefold", "libwwise", "libcri_", "libopenal.so",
        "libmagicbrush", "libminigame",
    )

    private val GAME_ACTIVITY_MARKERS = arrayOf(
        "unityplayeractivity", "cocos2dx", "sdlactivity", "godotapp", "nativeactivity",
        "unrealactivity", "gameactivity", "minigame", "microgame", "wagame",
        "bdpgame", "tmagame", "starkgame", "cloudgame", "appbrandgame",
    )

    private val MINI_GAME_HOST_PACKAGES = setOf(
        "com.tencent.mm", "com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme.lite",
        "com.tencent.mobileqq", "com.eg.android.AlipayGphone",
        "com.android.chrome", "com.tencent.mtt", "com.quark.browser", "com.UCMobile",
    )

    private val LIKELY_GAME_GOAL_RE = Regex(
        """(玩(?:一下|一局|一把|游戏)?|打(?:游戏|一局|一把|排位|匹配|副本)|问道|王者荣耀|和平精英|原神|崩坏|金铲铲|斗地主|麻将|消消乐|跳一跳|羊了个羊|小游戏|微信小游戏|抖音小游戏|手游|挂机刷|自动战斗|刷副本|打怪)""",
        RegexOption.IGNORE_CASE,
    )

    data class DynamicGameState(
        val pkg: String,
        val activity: String,
        val reason: String,
        val detectedAtMs: Long,
    )

    private val staticPkgCache = ConcurrentHashMap<String, Boolean>()
    private val dynamicGameByDisplay = ConcurrentHashMap<Int, DynamicGameState>()

    fun matchesEngineNativeLibName(fileName: String): Boolean {
        val base = fileName.substringAfterLast('/').trim().lowercase()
        if (!base.endsWith(".so")) return false
        return ENGINE_SO_MARKERS.any { base.contains(it) }
    }

    fun isMiniGameHostPackage(pkg: String): Boolean = pkg.trim().lowercase() in MINI_GAME_HOST_PACKAGES

    fun isGameActivityClass(activityClass: String): Boolean {
        val low = activityClass.trim().lowercase()
        if (low.isEmpty()) return false
        return GAME_ACTIVITY_MARKERS.any { low.contains(it) }
    }

    fun isLikelyGameGoal(goal: String): Boolean =
        LIKELY_GAME_GOAL_RE.containsMatchIn(goal.trim())

    private val NETEASE_GAME_PACKAGE_RE = Regex(
        """^com\.netease\.(?:g\d+|l\d+|ma\d+|h\d+|party|dwrg|onmyoji|my(?:\.|$)|nsh|hyxd|mrzh|yysl|dhxy|tx(?:\.|$)|stzb|tom|ko|pes|aceracer|sky|idv|egg)""",
    )

    private fun isExplicitMiniGameContainerActivity(pkg: String, activityClass: String): Boolean {
        val cleanAct = activityClass.trim()
        if (cleanAct.isEmpty()) return false
        if (isGameActivityClass(cleanAct)) return true
        val lowPkg = pkg.trim().lowercase()
        val lowAct = cleanAct.lowercase()
        if (lowPkg == "com.tencent.mm" && lowAct.contains("appbrand")) return true
        return isMiniGameHostPackage(lowPkg) &&
            (lowAct.contains("appbrand") || lowAct.contains("minigame") || lowAct.contains("microgame") || lowAct.contains("wagame"))
    }

    fun isStaticGamePackageByNameOnly(pkg: String): Boolean {
        val clean = pkg.trim()
        if (clean.isEmpty()) return false
        val low = clean.lowercase()
        if (low in MINI_GAME_HOST_PACKAGES) return false
        return ai.sol.next.core.agent.UiSnapshot.isGamePackage(clean) ||
            low.contains("unity") ||
            low.contains("cocos") ||
            low.contains("gbits") ||
            low.contains("leiting") ||
            low.contains("wendao") ||
            low.contains("tmgp") ||
            NETEASE_GAME_PACKAGE_RE.containsMatchIn(low) ||
            low.contains("mihoyo") ||
            low.contains("hypergryph") ||
            low.contains("kurogame") ||
            low.contains("lilithgame") ||
            low.contains("pwrd") ||
            low.contains("wanmei") ||
            low.contains("duoyi") ||
            low.contains("cyou") ||
            low.contains("ztgame") ||
            low.contains("shandagames") ||
            low.contains("supercell")
    }

    @Suppress("DEPRECATION")
    fun isStaticGamePackage(context: Context, pkg: String): Boolean {
        val clean = pkg.trim()
        if (clean.isEmpty()) return false
        staticPkgCache[clean]?.let { return it }
        val low = clean.lowercase()
        val detected = when {
            low in MINI_GAME_HOST_PACKAGES -> false // Never blanket-classify WeChat/Douyin/Chrome; use Layers 2+3!
            isStaticGamePackageByNameOnly(clean) -> true
            else -> runCatching {
                val ai = context.packageManager.getApplicationInfo(clean, 0)
                val byCat = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                    ai.category == android.content.pm.ApplicationInfo.CATEGORY_GAME
                val byFlag = (ai.flags and android.content.pm.ApplicationInfo.FLAG_IS_GAME) != 0
                if (byCat || byFlag) true else hasGameEngineNativeLib(ai)
            }.getOrDefault(false)
        }
        if (staticPkgCache.size > 256) staticPkgCache.clear()
        staticPkgCache[clean] = detected
        return detected
    }

    private fun hasGameEngineNativeLib(ai: android.content.pm.ApplicationInfo): Boolean {
        ai.nativeLibraryDir?.let { dirPath ->
            val files = File(dirPath).list()
            if (files != null && files.any { matchesEngineNativeLibName(it) }) return true
        }
        val apkPaths = buildList {
            ai.sourceDir?.let(::add)
            ai.splitSourceDirs?.forEach(::add)
        }
        for (path in apkPaths) {
            val hit = runCatching {
                ZipFile(path).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val name = entries.nextElement().name
                        if (name.startsWith("lib/") && matchesEngineNativeLibName(name)) {
                            return@use true
                        }
                    }
                    false
                }
            }.getOrDefault(false)
            if (hit) return true
        }
        return false
    }

    /**
     * Layer 2 + Layer 3 live update: detects WeChat/Douyin/QQ Mini-Games (`AppBrandUI`/`WAGame`/`MiniGame`),
     * WebGL/Cloud games, and continuous-render game canvases with sticky per-display hysteresis.
     */
    fun updateDynamicDisplaySignal(
        displayId: Int,
        pkg: String,
        activityClass: String = "",
        hasFullscreenCanvasSurface: Boolean = false,
        sparseClickableTextNodes: Int = Int.MAX_VALUE,
        isLandscape: Boolean = false,
        isContinuousRenderSurface: Boolean = false,
        nowMs: Long = 0L,
        hasBusinessUiCues: Boolean = false,
    ): Boolean {
        val cleanPkg = pkg.trim()
        val cleanAct = activityClass.trim()
        val byActivity = isGameActivityClass(cleanAct)
        val isMiniGameContainer = isExplicitMiniGameContainerActivity(cleanPkg, cleanAct)
        val isWeChatMiniGame = cleanPkg.equals("com.tencent.mm", ignoreCase = true) &&
            cleanAct.contains("AppBrand", ignoreCase = true) &&
            !hasBusinessUiCues &&
            (hasFullscreenCanvasSurface || isContinuousRenderSurface || isLandscape) &&
            sparseClickableTextNodes <= 6
        val isHostMiniGame = isMiniGameHostPackage(cleanPkg) &&
            !hasBusinessUiCues &&
            (byActivity || (isMiniGameContainer && (hasFullscreenCanvasSurface || isContinuousRenderSurface || isLandscape) && sparseClickableTextNodes <= 6))
        val byContinuousCanvas = !isMiniGameHostPackage(cleanPkg) &&
            !hasBusinessUiCues &&
            isContinuousRenderSurface &&
            hasFullscreenCanvasSurface &&
            sparseClickableTextNodes <= 2 &&
            isLandscape

        if (byActivity || isWeChatMiniGame || isHostMiniGame || byContinuousCanvas) {
            val reason = when {
                byActivity -> "activity:$cleanAct"
                isWeChatMiniGame -> "wechat_minigame"
                isHostMiniGame -> "host_minigame"
                else -> "continuous_canvas"
            }
            dynamicGameByDisplay[displayId] = DynamicGameState(cleanPkg, cleanAct, reason, nowMs)
            return true
        }
        val prev = dynamicGameByDisplay[displayId]
        val richNormalA11yReturned = (sparseClickableTextNodes in 8 until Int.MAX_VALUE) || hasBusinessUiCues
        if (prev != null && (
                richNormalA11yReturned ||
                    (cleanPkg.isNotEmpty() && !prev.pkg.equals(cleanPkg, ignoreCase = true)) ||
                    (cleanAct.isNotEmpty() && !cleanAct.equals(prev.activity, ignoreCase = true) && !isMiniGameContainer) ||
                    (!hasFullscreenCanvasSurface && !isContinuousRenderSurface && sparseClickableTextNodes in 7 until Int.MAX_VALUE)
                )
        ) {
            dynamicGameByDisplay.remove(displayId)
        }
        return dynamicGameByDisplay.containsKey(displayId)
    }

    fun isDisplayRunningGame(
        context: Context,
        displayId: Int,
        topPkg: String,
        topActivity: String = "",
        @Suppress("UNUSED_PARAMETER") isContinuousRenderSurface: Boolean = false,
        sparseClickableTextNodes: Int = Int.MAX_VALUE,
        hasBusinessUiCues: Boolean = false,
    ): Boolean {
        if (isStaticGamePackage(context, topPkg)) return true
        if (isGameActivityClass(topActivity)) return true
        // Never blindly treat WeChat/Douyin/Alipay/Chrome/QQ video or animated feeds as games!
        // Require explicit mini-game container activity (`AppBrandUI`/mini-game) + sparse native text nodes (<= 6, covering Android 16 capsule chrome) + no business UI cues.
        if (isMiniGameHostPackage(topPkg) &&
            isExplicitMiniGameContainerActivity(topPkg, topActivity) &&
            sparseClickableTextNodes <= 6 &&
            !hasBusinessUiCues
        ) {
            return true
        }
        val richNormalA11yReturned = (sparseClickableTextNodes in 8 until Int.MAX_VALUE) || hasBusinessUiCues
        if (richNormalA11yReturned) {
            dynamicGameByDisplay.remove(displayId)
            return false
        }
        val dyn = dynamicGameByDisplay[displayId] ?: return false
        if (topPkg.isNotBlank() && !dyn.pkg.equals(topPkg, ignoreCase = true)) {
            dynamicGameByDisplay.remove(displayId)
            return false
        }
        if (topActivity.isNotBlank() &&
            dyn.activity.isNotBlank() &&
            !topActivity.equals(dyn.activity, ignoreCase = true) &&
            !isExplicitMiniGameContainerActivity(topPkg, topActivity)
        ) {
            dynamicGameByDisplay.remove(displayId)
            return false
        }
        return true
    }

    fun hasDynamicGameOnDisplay(displayId: Int): Boolean = dynamicGameByDisplay.containsKey(displayId)

    fun clearDisplay(displayId: Int) {
        dynamicGameByDisplay.remove(displayId)
    }
}

/** Writes and release checks run under the driver's displayLock. Reads never require IPC. */
internal class DriverDisplayBinding<T : Any>(private val isolated: Boolean) {
    @Volatile var current: T? = null
    val required: Boolean get() = isolated || current != null

    fun accepts(expected: T, connected: Boolean, verified: Boolean) =
        connected && verified && current === expected

    // Explicit user release has no expected instance. Deferred cleanup always supplies one.
    fun canRelease(expected: T?) = expected == null || current === expected
}

/**
 * Dual-Mode Android 16 OS Driver implementing [OsDriverPort].
 *
 * - **Background Virtual Display Mode (Preferred)**: When [SolBgHelperHub.connected] is true AND
 *   [SolSettingsStore.backgroundVirtualDisplay] is enabled, automatically creates/reuses a real
 *   [SolVirtualDisplay] (`720x1600 @ 320dpi`) so EVERY phone task runs completely off Display 0
 *   while live preview frames stream to [ai.sol.next.session.SolSessionHub.virtualPhoneFrames].
 * - **Zero-Setup Accessibility Fallback**: When the background shell helper is not yet connected,
 *   seamlessly falls back to [SolOsAccessibilityService] so Sol Next works out of the box.
 */
class SolDualDisplayDriver(
    context: Context,
    private val helperHub: SolBgHelperHub,
    private val settings: SolSettingsStore,
    private val localVirtualScreen: SolLocalVirtualScreen? = null,
    private val onVirtualFramesSource: (StateFlow<Bitmap?>?) -> Unit = {},
    private val onVirtualStateChanged: (active: Boolean, topApp: String) -> Unit = { _, _ -> },
    private val onRequestConfirmation: suspend (title: String, detail: String) -> Boolean = { _, _ -> false },
    private val onReconnectHelper: suspend () -> Boolean = { false },
    private val callRuntimeProvider: () -> ai.sol.next.calls.SolCallRuntime? = { null },
    private val meshProvider: () -> ai.sol.next.core.net.SolMeshClient? = { null },
    private val anchorCache: ai.sol.next.core.graph.SolUiAnchorCache = ai.sol.next.core.graph.SolUiAnchorCache(
        java.io.File(context.applicationContext.filesDir, "ui_anchor_cache_v2.json"),
    ),
    private val credentialVault: ai.sol.next.personal.SolCredentialVault = ai.sol.next.personal.SolCredentialVault(
        context.applicationContext,
    ),
    private val foldableTracker: ai.sol.next.os.SolFoldableBucketTracker = ai.sol.next.os.SolFoldableBucketTracker(
        context.applicationContext,
    ),
    private val negativeStore: ai.sol.next.core.graph.SolNegativeSampleStore = ai.sol.next.core.graph.SolNegativeSampleStore(
        java.io.File(context.applicationContext.filesDir, "sol_negative_samples_v1.json"),
    ),
    private val pinnedVirtualDisplayProvider: (() -> SolVirtualDisplay?)? = null,
    private val isIsolatedPoolSlot: Boolean = false,
    private val slotBeforeActionGate: (suspend () -> Unit)? = null,
    private val slotRespawnProvider: (suspend (SolVirtualDisplay, String) -> SolVirtualDisplay?)? = null,
    private val slotObservationProvider: (() -> SolVirtualDisplay?)? = null,
    private val onSlotObserved: ((SolVirtualDisplay, String) -> Boolean)? = null,
    private val slotLaunchGuard: (suspend (SolVirtualDisplay, String) -> String?)? = null,
    private val slotAllowsWechat: ((Boolean) -> Boolean)? = null,
) : OsDriverPort {
    internal val sharedAnchorCache: ai.sol.next.core.graph.SolUiAnchorCache get() = anchorCache
    internal val sharedCredentialVault: ai.sol.next.personal.SolCredentialVault get() = credentialVault
    internal val sharedFoldableTracker: ai.sol.next.os.SolFoldableBucketTracker get() = foldableTracker
    internal val sharedNegativeStore: ai.sol.next.core.graph.SolNegativeSampleStore get() = negativeStore

    private val app = context.applicationContext
    private val bgReconnectExceptionHandler = CoroutineExceptionHandler { _, t ->
        Log.e(TAG, "Uncaught bgReconnectScope failure", t)
    }
    private val bgReconnectScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + bgReconnectExceptionHandler)
    private val closingVirtualDisplays: MutableSet<SolVirtualDisplay> =
        Collections.newSetFromMap(ConcurrentHashMap<SolVirtualDisplay, Boolean>())
    @Volatile
    private var bgReconnectInFlight = false
    @Volatile
    private var consecutiveReconnectFailures = 0
    private val contractVerifier = ai.sol.next.core.graph.SolActionContractVerifier(negativeStore)
    private val tapZeroDeltaStreak = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var lastCropRefineWindow: SolVisionEngine.CropRefinePatch? = null
    @Volatile
    private var lastActivityLaunchUptimeMs: Long = 0L
    @Volatile
    private var lastSnapshotWasGameCanvas: Boolean = false
    private val lastSnapshotWasGameCanvasByDisplay = ConcurrentHashMap<Int, Boolean>()

    // Anti-Freeze Fresh-Frame & Stage-3 Transparent Respawn State
    private val lastActionTimestampMs = AtomicLong(0L)
    private val lastUiActionDispatchedAtMs = AtomicLong(0L)
    private val lastUiChangeEventAtMs = AtomicLong(0L)
    private val lastActionPixelHash = AtomicLong(0L)
    private val lastActionDisplayId = AtomicInteger(-1)
    @Volatile
    private var virtualPreviewInteractive: Boolean = false
    private val respawnInFlight = AtomicBoolean(false)
    private val recentRespawnTimestamps = ArrayDeque<Long>(4)
    private val respawnRateLock = Any()
    private val _virtualDisplayState = MutableStateFlow(SolVirtualDisplay.DisplayContentState.STANDBY_EMPTY)
    /** Stable display-content state flow that seamlessly survives Stage-3 VirtualDisplay respawns! */
    val virtualDisplayState: StateFlow<SolVirtualDisplay.DisplayContentState> = _virtualDisplayState.asStateFlow()
    /** Identity is per display lifetime. Android can reuse an id after a display is replaced. */
    internal class PreviewSource(vd: SolVirtualDisplay) {
        val displayId = vd.displayId
        val frames = vd.liveFrames
        val viewport = vd.viewportFlow
        val directActive = vd.directGpuActive
        val directAvailable = vd.directAvailable
        val content = vd.displayState
    }
    private val _virtualPreviewSource = MutableStateFlow<PreviewSource?>(null)
    internal val virtualPreviewSource = _virtualPreviewSource.asStateFlow()
    private var vdStateForwardJob: Job? = null
    @Volatile
    private var holdingGameVdKeepAlive = false

    // Pooled Zero-GC Dual-Scale Post-Tap Visual Delta Verifier (< 460 KB total RAM, < 4ms NEON CPU)
    private data class TapVisualDelta(
        val globalDelta: Float,
        val roiDelta: Float,
        val maxBlockDelta: Float,
        val ambientGlobal: Float,
        val ambientRoi: Float,
        val elapsedMs: Long,
        val hasPixelSamples: Boolean,
        val tileReport: ai.sol.next.os.SolHyperExecBridge.TileDeltaReport? = null,
    )

    private data class GameZeroDeltaState(
        val pkg: String,
        val xNorm: Int,
        val yNorm: Int,
        val uptimeMs: Long,
        val streak: Int,
    )

    private val gameTapVerificationMutex = Mutex()
    private val tapVerifyPoolLock = Any()
    private var roiBefore160: Bitmap? = null
    private var roiAfter160: Bitmap? = null
    private var roiAmbient160: Bitmap? = null
    private var globalBeforeBuf: Bitmap? = null
    private var globalAfterBuf: Bitmap? = null
    private var globalAmbientBuf: Bitmap? = null
    private var lastAmbientGlobalAtMs: Long = 0L
    private val verifyCanvas = Canvas()
    private val verifyPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val verifySrcRect = Rect()
    private val verifyDstRect = Rect()
    @Volatile
    private var lastGameZeroDelta: GameZeroDeltaState? = null

    private fun registerVirtualDisplayInputGeometry(vd: SolVirtualDisplay) {
        val vp = vd.viewportFlow.value
        val regW = vp?.inputWidth?.takeIf { it > 0 } ?: vd.width
        val regH = vp?.inputHeight?.takeIf { it > 0 } ?: vd.height
        SolOsAccessibilityService.registerVirtualDisplayGeometry(vd.displayId, regW, regH)
    }

    private val livePrewarmJob = java.util.concurrent.atomic.AtomicReference<kotlinx.coroutines.Job?>(null)

    private val pendingVisualRead = java.util.concurrent.atomic.AtomicReference<LiveScreenObservation?>(null)
    @Volatile private var nativeReadAction: LiveScreenObservation? = null
    private val lastPrewarmedAt = AtomicLong(0L)

    private fun scheduleLiveStreamPrewarm(vd: SolVirtualDisplay, action: LiveScreenObservation?) {
        livePrewarmJob.getAndSet(null)?.cancel()
        if (vd.isSecureProtected || lastSnapshotWasGameCanvasByDisplay[vd.displayId] == true ||
            isIsolatedPoolSlot && action == null) return
        val job = bgReconnectScope.launch(ai.sol.next.os.SolAdpfEngine.perceptionDispatcher) {
            fun current() = isActive && !vd.isSecureProtected && vd.aliveCached &&
                (action == null || vd.inputObservation === action && nativeReadAction !== action) &&
                (if (isIsolatedPoolSlot) pinnedVirtualDisplayProvider?.invoke() === vd else virtualDisplay === vd)
            if (action != null) {
                // Frame signals are conflated. Only a still-current changed image warrants a copy.
                withTimeoutOrNull(420L) {
                    action.awaitQuietChange(vd.frameSequence, 16L) { vd.changedPixels(action) }
                } ?: return@launch
            } else delay(130L)
            val now = android.os.SystemClock.uptimeMillis()
            val last = lastPrewarmedAt.get()
            // The vision engine also checks thermals. Avoid a Binder lookup and a
            // full-size bitmap allocation for work it would immediately reject.
            if (last > 0L && now - last < 180L || !current() ||
                ai.sol.next.os.SolAdpfEngine.thermalTier.value != ai.sol.next.os.SolAdpfEngine.ThermalTier.COOL ||
                isGameOnVirtualDisplay(vd) || !current()) return@launch
            val epoch = vd.frameEpoch
            if (action != null && vd.changedPixels(action) == 0L) return@launch
            val bmp = vd.latestFullBitmapCopy() ?: return@launch
            try {
                if (vd.frameEpoch != epoch || !current()) return@launch
                lastPrewarmedAt.set(now)
                ai.sol.next.vision.SolVisionEngine.prewarmLiveDisplayFrame(bmp, vd.displayId, gameCanvasMode = false)
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
        livePrewarmJob.getAndSet(job)?.cancel()
    }

    private fun recordActionDispatched(vd: SolVirtualDisplay?, expectedInput: LiveScreenObservation? = null) {
        val now = android.os.SystemClock.uptimeMillis()
        lastActionTimestampMs.set(now)
        lastUiActionDispatchedAtMs.set(now)
        if (vd != null) {
            lastActionDisplayId.set(vd.displayId)
            lastActionPixelHash.set(runCatching { vd.computeCurrentPixelHash() }.getOrDefault(0L))
            val origin = vd.inputObservation?.takeIf {
                isIsolatedPoolSlot && (expectedInput == null || expectedInput === it) &&
                    now - it.atMs in 0L..750L && lastSnapshotWasGameCanvasByDisplay[vd.displayId] != true
            }
            pendingVisualRead.set(origin)
            scheduleLiveStreamPrewarm(vd, origin)
        } else {
            pendingVisualRead.set(null)
            livePrewarmJob.getAndSet(null)?.cancel()
            lastActionDisplayId.set(Display.DEFAULT_DISPLAY)
            lastActionPixelHash.set(0L)
        }
    }

    private fun bindVirtualDisplayStateForwarder(vd: SolVirtualDisplay?) {
        if (virtualDisplay !== vd) return
        vdStateForwardJob?.cancel()
        vdStateForwardJob = null
        _virtualPreviewSource.value = vd?.let(::PreviewSource)
        _virtualAudioMuted.value = false
        _virtualAudioNotice.value = ""
        if (vd == null) {
            _virtualDisplayState.value = SolVirtualDisplay.DisplayContentState.STANDBY_EMPTY
            _virtualDirectGpuActive.value = false
            return
        }
        _virtualDisplayState.value = vd.displayState.value
        _virtualDirectGpuActive.value = vd.directGpuActive.value
        vdStateForwardJob = bgReconnectScope.launch {
            if (!isIsolatedPoolSlot) vd.audio.observe(this, app) { state ->
                if (virtualDisplay === vd) {
                    _virtualAudioMuted.value = state == VirtualAudioGuard.State.QUIET
                    _virtualAudioNotice.value = state.notice
                }
            }
            launch {
                vd.displayState.collect { st ->
                    if (virtualDisplay === vd) {
                        _virtualDisplayState.value = st
                    }
                }
            }
            launch {
                vd.directGpuActive.collect { active ->
                    if (virtualDisplay === vd) {
                        _virtualDirectGpuActive.value = active
                    }
                }
            }
            launch {
                vd.viewportFlow.collect {
                    if (virtualDisplay === vd) {
                        registerVirtualDisplayInputGeometry(vd)
                        refreshTopPackageAsync(vd)
                    }
                }
            }
        }
    }

    private fun syncHostedGameKeepAlive(vd: SolVirtualDisplay?, pkg: String) {
        val cleanPkg = pkg.trim()
        val isContinuous = vd?.let { runCatching { it.isContinuousRenderSurface() }.getOrDefault(false) } == true
        val isGame = vd != null && cleanPkg.isNotBlank() &&
            SolGameRuntimeClassifier.isDisplayRunningGame(app, vd.displayId, cleanPkg, isContinuousRenderSurface = isContinuous)
        if (vd != null) {
            syncDisplayGameVetoAsync(vd.displayId, isGame)
        }
        if (isGame && vd != null) {
            bgReconnectScope.launch {
                vd.audio.refresh()
                if (SAFE_PACKAGE_REGEX.matches(cleanPkg)) {
                    runCatching { helperHub.runShellCommand("__sol_antifreeze_keepalive__:$cleanPkg") }
                }
            }
            if (!isIsolatedPoolSlot) {
                if (!holdingGameVdKeepAlive) {
                    holdingGameVdKeepAlive = true
                    runCatching {
                        SolBgTaskService.start(app, VD_GAME_KEEPALIVE_TOKEN, "虚拟屏游戏防冻结保活", "正在后台稳定运行 $cleanPkg")
                    }
                } else {
                    runCatching { SolBgTaskService.renewLocks(app, VD_GAME_KEEPALIVE_TOKEN) }
                }
            }
        } else if (vd != null && cleanPkg.isNotBlank() && cleanPkg != app.packageName && SAFE_PACKAGE_REGEX.matches(cleanPkg)) {
            bgReconnectScope.launch {
                runCatching { helperHub.runShellCommand("__sol_antifreeze_keepalive__:$cleanPkg") }
            }
        } else if (!isIsolatedPoolSlot && holdingGameVdKeepAlive && vd == null) {
            holdingGameVdKeepAlive = false
            runCatching { SolBgTaskService.stop(app, VD_GAME_KEEPALIVE_TOKEN) }
        }
    }

    fun hasHostedExternalAppOnVirtualDisplay(): Boolean {
        val vd = virtualDisplay?.takeUnless { it.confirmedLost } ?: return false
        val pkg = lastVirtualTopPkg.trim().ifBlank { vd.cachedTopPackage() }.ifBlank {
            if (isOnMainLooper()) "" else runCatching { vd.topPackage().trim() }.getOrDefault("")
        }
        return (!vd.aliveCached && !vd.confirmedLost) || (pkg.isNotBlank() && pkg != app.packageName)
    }

    private fun isGamePackageOrEngine(pkg: String): Boolean =
        SolGameRuntimeClassifier.isStaticGamePackage(app, pkg)

    private fun isGameOnVirtualDisplay(vd: SolVirtualDisplay): Boolean {
        if (lastSnapshotWasGameCanvasByDisplay[vd.displayId] == true) return true
        val topPkg = runCatching { vd.topPackage().trim() }.getOrDefault("").ifBlank { lastVirtualTopPkg }
        val isContinuous = runCatching { vd.isContinuousRenderSurface() }.getOrDefault(false)
        return SolGameRuntimeClassifier.isDisplayRunningGame(
            context = app,
            displayId = vd.displayId,
            topPkg = topPkg,
            isContinuousRenderSurface = isContinuous,
        )
    }

    private fun isFastGameCanvasActive(pkgHint: String = ""): Boolean {
        val vd = activeVirtualDisplay()
        if (vd != null) {
            if (lastSnapshotWasGameCanvasByDisplay[vd.displayId] == true) return true
            val topPkg = pkgHint.ifBlank { runCatching { vd.topPackage().trim() }.getOrDefault("").ifBlank { lastVirtualTopPkg } }
            val isContinuous = runCatching { vd.isContinuousRenderSurface() }.getOrDefault(false)
            return SolGameRuntimeClassifier.isDisplayRunningGame(
                context = app,
                displayId = vd.displayId,
                topPkg = topPkg,
                isContinuousRenderSurface = isContinuous,
            )
        }
        val pkg = pkgHint.ifBlank { currentForegroundPackage() }
        return lastSnapshotWasGameCanvas ||
            SolGameRuntimeClassifier.isDisplayRunningGame(app, Display.DEFAULT_DISPLAY, pkg)
    }

    private fun clearTapVerifyBuffersLocked() {
        listOf(roiBefore160, roiAfter160, roiAmbient160, globalBeforeBuf, globalAfterBuf, globalAmbientBuf)
            .forEach { b -> if (b != null && !b.isRecycled) runCatching { b.recycle() } }
        roiBefore160 = null
        roiAfter160 = null
        roiAmbient160 = null
        globalBeforeBuf = null
        globalAfterBuf = null
        globalAmbientBuf = null
        lastAmbientGlobalAtMs = 0L
    }

    private fun ensureTapVerifyBuffersLocked(srcW: Int, srcH: Int): Boolean {
        return try {
            if (roiBefore160 == null || roiBefore160!!.isRecycled) {
                roiBefore160 = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
            }
            if (roiAfter160 == null || roiAfter160!!.isRecycled) {
                roiAfter160 = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
            }
            if (roiAmbient160 == null || roiAmbient160!!.isRecycled) {
                roiAmbient160 = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
            }
            val safeW = srcW.coerceAtLeast(1)
            val safeH = srcH.coerceAtLeast(1)
            val scale = 320f / maxOf(safeW, safeH).toFloat()
            val gw = (safeW * scale).roundToInt().coerceIn(64, 320)
            val gh = (safeH * scale).roundToInt().coerceIn(64, 320)
            if (globalBeforeBuf == null || globalBeforeBuf!!.isRecycled || globalBeforeBuf!!.width != gw || globalBeforeBuf!!.height != gh) {
                runCatching { globalBeforeBuf?.recycle() }
                runCatching { globalAfterBuf?.recycle() }
                runCatching { globalAmbientBuf?.recycle() }
                globalBeforeBuf = null
                globalAfterBuf = null
                globalAmbientBuf = null
                globalBeforeBuf = Bitmap.createBitmap(gw, gh, Bitmap.Config.ARGB_8888)
                globalAfterBuf = Bitmap.createBitmap(gw, gh, Bitmap.Config.ARGB_8888)
                globalAmbientBuf = Bitmap.createBitmap(gw, gh, Bitmap.Config.ARGB_8888)
                lastAmbientGlobalAtMs = 0L
            }
            roiBefore160 != null && roiAfter160 != null && roiAmbient160 != null &&
                globalBeforeBuf != null && globalAfterBuf != null && globalAmbientBuf != null
        } catch (_: OutOfMemoryError) {
            clearTapVerifyBuffersLocked()
            false
        } catch (_: Throwable) {
            clearTapVerifyBuffersLocked()
            false
        }
    }

    private fun copyRegionIntoPooledLocked(
        src: Bitmap,
        dst: Bitmap,
        cropL: Int,
        cropT: Int,
        cropR: Int,
        cropB: Int,
    ) {
        val l = cropL.coerceIn(0, (src.width - 1).coerceAtLeast(0))
        val t = cropT.coerceIn(0, (src.height - 1).coerceAtLeast(0))
        val r = cropR.coerceIn(l + 1, src.width.coerceAtLeast(l + 1))
        val b = cropB.coerceIn(t + 1, src.height.coerceAtLeast(t + 1))
        val nativeOk = ai.sol.next.kernel.SolNativeKernel.resizeCropBitmapZeroCopy(src, dst, l, t, r, b)
        if (!nativeOk) {
            verifySrcRect.set(l, t, r, b)
            verifyDstRect.set(0, 0, dst.width, dst.height)
            verifyCanvas.setBitmap(dst)
            verifyCanvas.drawBitmap(src, verifySrcRect, verifyDstRect, verifyPaint)
            verifyCanvas.setBitmap(null)
        }
    }

    private fun diffPooledBitmapsLocked(
        a: Bitmap,
        b: Bitmap,
    ): ai.sol.next.kernel.SolNativeKernel.BitmapDiffResult? {
        ai.sol.next.kernel.SolNativeKernel.diffBitmapsZeroCopy(a, b)?.let { return it }
        if (a.isRecycled || b.isRecycled || a.width != b.width || a.height != b.height) return null
        val w = a.width
        val h = a.height
        val step = if (w >= 200) 4 else 2
        var total = 0
        var changed = 0
        var diffSum = 0L
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val p1 = a.getPixel(x, y)
                val p2 = b.getPixel(x, y)
                val dr = kotlin.math.abs(((p1 ushr 16) and 0xFF) - ((p2 ushr 16) and 0xFF))
                val dg = kotlin.math.abs(((p1 ushr 8) and 0xFF) - ((p2 ushr 8) and 0xFF))
                val db = kotlin.math.abs((p1 and 0xFF) - (p2 and 0xFF))
                val d = (dr + dg + db) / 3
                diffSum += d
                if (d >= 18) changed++
                total++
                x += step
            }
            y += step
        }
        val denom = total.coerceAtLeast(1).toFloat()
        val ratio = changed / denom
        return ai.sol.next.kernel.SolNativeKernel.BitmapDiffResult(
            changedRatio = ratio,
            maxBlockChangeRatio = ratio,
            meanAbsDiff = diffSum / denom,
            changedPixels = changed,
        )
    }

    private fun roiBoundsForNorm(w: Int, h: Int, xNorm: Int, yNorm: Int): IntArray {
        val cx = ((xNorm.coerceIn(0, 999) / 999.0) * (w - 1).coerceAtLeast(0)).roundToInt()
        val cy = ((yNorm.coerceIn(0, 999) / 999.0) * (h - 1).coerceAtLeast(0)).roundToInt()
        val half = 80
        val l = (cx - half).coerceIn(0, (w - 160).coerceAtLeast(0))
        val t = (cy - half).coerceIn(0, (h - 160).coerceAtLeast(0))
        val r = (l + 160).coerceAtMost(w)
        val b = (t + 160).coerceAtMost(h)
        return intArrayOf(l, t, r, b)
    }

    private fun acquireVerificationFrame(vd: SolVirtualDisplay?): Pair<Bitmap, Boolean>? {
        if (vd != null) {
            val previewCopy = vd.withPinnedLivePreview { preview ->
                if (!preview.isRecycled && minOf(preview.width, preview.height) >= 540) {
                    runCatching { preview.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                } else {
                    null
                }
            }
            if (previewCopy != null && !previewCopy.isRecycled) {
                return previewCopy to true
            }
            val full = vd.latestFullBitmapCopy()
            if (full != null && !full.isRecycled) return full to true
            val smallPreviewCopy = vd.withPinnedLivePreview { preview ->
                if (!preview.isRecycled && preview.width > 0 && preview.height > 0) {
                    runCatching { preview.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                } else {
                    null
                }
            }
            if (smallPreviewCopy != null && !smallPreviewCopy.isRecycled) return smallPreviewCopy to true
        }
        localVirtualScreen?.peekLatestFrameCopy()?.takeIf { !it.isRecycled }?.let { return it to true }
        return null
    }

    /**
     * Post-tap ROI and global delta observation with a monotonic 150 ms deadline.
     * An arriving frame is observed immediately. A successful injection is never replayed for a missing delta.
     * These observations indicate visual changes and do not establish a semantic game outcome.
     */
    private suspend fun dispatchVerifiedGameTap(
        vd: SolVirtualDisplay?,
        a11y: SolOsAccessibilityService?,
        targetDisp: Int,
        xNorm: Int,
        yNorm: Int,
        pkgHint: String = "",
    ): Pair<Boolean, String> {
        return gameTapVerificationMutex.withLock {
            slotBeforeActionGate?.invoke()
            if (vd != null && (vd.displayId != targetDisp || activeVirtualDisplay() !== vd)) {
                false to "游戏显示已变化，请重新读取画面。"
            } else {
                dispatchGameTapInOrder(vd, a11y, targetDisp, xNorm, yNorm, pkgHint)
            }
        }
    }

    private suspend fun dispatchGameTapInOrder(
        vd: SolVirtualDisplay?, a11y: SolOsAccessibilityService?, targetDisp: Int,
        xNorm: Int, yNorm: Int, pkgHint: String,
    ): Pair<Boolean, String> {
        val nx = xNorm.coerceIn(0, 999)
        val ny = yNorm.coerceIn(0, 999)
        val pkg = pkgHint.ifBlank { currentForegroundPackage() }

        // 1. Pre-tap dual-scale snapshot (< 1.2ms NEON) + ambient VFX motion baseline
        var hasPreSamples = false
        var hadRecentBaseline = false
        var ambientGlobal = 0f
        var ambientRoi = 0f
        var frameW = vd?.width?.coerceAtLeast(1) ?: 1080
        var frameH = vd?.height?.coerceAtLeast(1) ?: 2400
        val preCap = acquireVerificationFrame(vd)
        if (preCap != null) {
            val (preBmp, preRec) = preCap
            val nowPre = android.os.SystemClock.uptimeMillis()
            try {
                frameW = preBmp.width.coerceAtLeast(1)
                frameH = preBmp.height.coerceAtLeast(1)
                val roiRect = roiBoundsForNorm(frameW, frameH, nx, ny)
                synchronized(tapVerifyPoolLock) {
                    if (ensureTapVerifyBuffersLocked(frameW, frameH)) {
                        val gBefore = globalBeforeBuf ?: return@synchronized
                        val rBefore = roiBefore160 ?: return@synchronized
                        val gAmb = globalAmbientBuf ?: return@synchronized
                        val rAmb = roiAmbient160 ?: return@synchronized
                        // Measure zero-wait ambient motion if we have a recent previous frame (40..600ms old)
                        hadRecentBaseline = lastAmbientGlobalAtMs > 0L && (nowPre - lastAmbientGlobalAtMs) in 40L..600L
                        copyRegionIntoPooledLocked(preBmp, gBefore, 0, 0, frameW, frameH)
                        copyRegionIntoPooledLocked(preBmp, rBefore, roiRect[0], roiRect[1], roiRect[2], roiRect[3])
                        if (hadRecentBaseline) {
                            ambientGlobal = diffPooledBitmapsLocked(gAmb, gBefore)?.changedRatio?.coerceIn(0f, 0.25f) ?: 0f
                        }
                        // Refresh ambient cache slot for next probe
                        copyRegionIntoPooledLocked(preBmp, gAmb, 0, 0, frameW, frameH)
                        copyRegionIntoPooledLocked(preBmp, rAmb, roiRect[0], roiRect[1], roiRect[2], roiRect[3])
                        lastAmbientGlobalAtMs = nowPre
                        hasPreSamples = true
                    }
                }
            } finally {
                if (preRec && !preBmp.isRecycled) preBmp.recycle()
            }
            // Skip the redundant 45ms pre-tap ambient wait whenever the VD frame or baseline is already recent!
            val vdFrameIsRecent = vd != null && vd.lastNonBlackFrameMs > 0L && (nowPre - vd.lastNonBlackFrameMs) <= 500L
            if (hasPreSamples && !hadRecentBaseline && !vdFrameIsRecent && ambientGlobal == 0f && vd != null && runCatching { vd.isContinuousRenderSurface() }.getOrDefault(false)) {
                val baseSeq = vd.frameSequence.value
                val arrived = withTimeoutOrNull(35L) { vd.frameSequence.first { it != baseSeq } } != null
                if (arrived) {
                    val ambCap = acquireVerificationFrame(vd)
                    if (ambCap != null) {
                        val (ambBmp, ambRec) = ambCap
                        try {
                            if (ambBmp.width == frameW && ambBmp.height == frameH) {
                                val roiRect = roiBoundsForNorm(frameW, frameH, nx, ny)
                                synchronized(tapVerifyPoolLock) {
                                    val gBefore = globalBeforeBuf?.takeIf { !it.isRecycled } ?: return@synchronized
                                    val rBefore = roiBefore160?.takeIf { !it.isRecycled } ?: return@synchronized
                                    val gAfter = globalAfterBuf?.takeIf { !it.isRecycled } ?: return@synchronized
                                    val rAfter = roiAfter160?.takeIf { !it.isRecycled } ?: return@synchronized
                                    copyRegionIntoPooledLocked(ambBmp, gAfter, 0, 0, frameW, frameH)
                                    copyRegionIntoPooledLocked(ambBmp, rAfter, roiRect[0], roiRect[1], roiRect[2], roiRect[3])
                                    ambientGlobal = diffPooledBitmapsLocked(gBefore, gAfter)?.changedRatio?.coerceIn(0f, 0.25f) ?: 0f
                                    ambientRoi = diffPooledBitmapsLocked(rBefore, rAfter)?.changedRatio?.coerceIn(0f, 0.25f) ?: 0f
                                    // Update pre-tap reference to the latest frame right before injecting tap!
                                    copyRegionIntoPooledLocked(ambBmp, gBefore, 0, 0, frameW, frameH)
                                    copyRegionIntoPooledLocked(ambBmp, rBefore, roiRect[0], roiRect[1], roiRect[2], roiRect[3])
                                }
                            }
                        } finally {
                            if (ambRec && !ambBmp.isRecycled) ambBmp.recycle()
                        }
                    }
                }
            }
        }

        // 2. Dispatch primary tap & run fast frame-arrival event-driven delta checks (~35ms -> ~80ms -> ~150ms max)
        val tapTs = android.os.SystemClock.uptimeMillis()
        val preSeq = vd?.frameSequence?.value ?: 0L
        val preEpoch = vd?.frameEpoch ?: 0L
        var primaryOk = dispatchFastRawTap(vd, a11y, targetDisp, nx, ny, settleMs = 0L)
        var usedShellFallback = false
        if (!primaryOk && vd != null && activeVirtualDisplay() === vd && !vd.isSecureProtected) {
            // Retry injection ONLY when primary delivery itself definitively failed (never on an accepted tap!).
            val vp = vd.viewportFlow.value
            val dispW = (vp?.inputWidth?.takeIf { it > 0 } ?: vd.width).coerceAtLeast(1)
            val dispH = (vp?.inputHeight?.takeIf { it > 0 } ?: vd.height).coerceAtLeast(1)
            val centerPxX = ((nx / 999.0) * (dispW - 1)).roundToInt().coerceIn(0, dispW - 1)
            val centerPxY = ((ny / 999.0) * (dispH - 1)).roundToInt().coerceIn(0, dispH - 1)
            val shellOk = helperHub.runShellCommand("input -d ${vd.displayId} tap $centerPxX $centerPxY")?.first == 0
            if (shellOk) {
                primaryOk = true
                usedShellFallback = true
            }
        }
        if (!primaryOk) {
            return false to "执行失败：游戏坐标点击失败 ($nx,$ny)"
        }
        recordActionDispatched(vd)
        vd?.requestImmediateFrame()

        suspend fun measureDeltaWindow(
            actionStartMs: Long,
            initialSeq: Long,
            timeoutMs: Long,
            probeXNorm: Int,
            probeYNorm: Int,
        ): TapVisualDelta {
            if (!hasPreSamples) {
                return TapVisualDelta(0f, 0f, 0f, ambientGlobal, ambientRoi, android.os.SystemClock.uptimeMillis() - actionStartMs, false)
            }
            var bestGlobal = 0f
            var bestRoi = 0f
            var bestBlk = 0f
            var lastTileReport: ai.sol.next.os.SolHyperExecBridge.TileDeltaReport? = null
            var lastSeenSeq = initialSeq
            var observedPostFrame = false
            val window = GameFrameWindow(targetDisp, actionStartMs, preEpoch, timeoutMs)
            while (window.remainingMs(android.os.SystemClock.uptimeMillis()) > 0L) {
                val now = android.os.SystemClock.uptimeMillis()
                val rem = window.remainingMs(now).coerceAtMost(35L)
                if (rem > 0L) {
                    if (vd != null) {
                        val nextSeq = withTimeoutOrNull(rem) {
                            vd.frameSequence.first { it != lastSeenSeq }
                        }
                        if (nextSeq != null) {
                            lastSeenSeq = nextSeq
                        }
                    } else {
                        delay(rem)
                    }
                }
                if (vd != null && !window.accept(vd.displayId, vd.frameEpoch,
                        vd.lastNonBlackFrameMs, android.os.SystemClock.uptimeMillis())) continue
                val postCap = acquireVerificationFrame(vd) ?: continue
                observedPostFrame = true
                val (postBmp, postRec) = postCap
                try {
                    val pw = postBmp.width.coerceAtLeast(1)
                    val ph = postBmp.height.coerceAtLeast(1)
                    val roiRect = roiBoundsForNorm(pw, ph, probeXNorm, probeYNorm)
                    synchronized(tapVerifyPoolLock) {
                        val gBefore = globalBeforeBuf?.takeIf { !it.isRecycled } ?: return@synchronized
                        val rBefore = roiBefore160?.takeIf { !it.isRecycled } ?: return@synchronized
                        val gAfter = globalAfterBuf?.takeIf { !it.isRecycled } ?: return@synchronized
                        val rAfter = roiAfter160?.takeIf { !it.isRecycled } ?: return@synchronized
                        val gAmb = globalAmbientBuf?.takeIf { !it.isRecycled } ?: return@synchronized
                        if (pw != frameW || ph != frameH) {
                            // Re-ground after a rotation. Unrelated geometry changes cannot confirm a hit.
                            observedPostFrame = false
                            return TapVisualDelta(0f, 0f, 0f, ambientGlobal, ambientRoi,
                                android.os.SystemClock.uptimeMillis() - actionStartMs, false)
                        }
                        copyRegionIntoPooledLocked(postBmp, gAfter, 0, 0, pw, ph)
                        copyRegionIntoPooledLocked(postBmp, rAfter, roiRect[0], roiRect[1], roiRect[2], roiRect[3])
                        val gDiff = diffPooledBitmapsLocked(gBefore, gAfter)
                        val rDiff = diffPooledBitmapsLocked(rBefore, rAfter)
                        val adjG = ((gDiff?.changedRatio ?: 0f) - 1.15f * ambientGlobal).coerceAtLeast(0f)
                        val adjR = ((rDiff?.changedRatio ?: 0f) - 1.25f * ambientRoi).coerceAtLeast(0f)
                        val blk = gDiff?.maxBlockChangeRatio ?: 0f
                        if (adjG > bestGlobal) bestGlobal = adjG
                        if (adjR > bestRoi) bestRoi = adjR
                        if (blk > bestBlk) bestBlk = blk
                        // Black Tech #1: <80us Rust 16x16 dirty-tile spatial classifier (modal/shimmer/scroll)
                        if (bestGlobal >= 0.008f || bestRoi >= 0.025f || bestBlk >= 0.12f) {
                            lastTileReport = runCatching {
                                ai.sol.next.os.SolHyperExecBridge.analyzeBitmapsTileDelta(gBefore, gAfter)
                            }.getOrNull()
                        }
                        // Update ambient baseline for next tap
                        copyRegionIntoPooledLocked(postBmp, gAmb, 0, 0, pw, ph)
                        lastAmbientGlobalAtMs = android.os.SystemClock.uptimeMillis()
                    }
                } finally {
                    if (postRec && !postBmp.isRecycled) postBmp.recycle()
                }
                // Bail out the millisecond ANY settled positive frame delta arrives!
                // If Rust detected a transient center LOADING_SHIMMER spinner, allow one more settle tick.
                if (bestGlobal >= 0.008f || bestRoi >= 0.025f || bestBlk >= 0.12f) {
                    val shimmerStillLoading = lastTileReport?.settledReady == false &&
                        window.remainingMs(android.os.SystemClock.uptimeMillis()) > 35L
                    if (!shimmerStillLoading) {
                        break
                    }
                }
                vd?.requestImmediateFrame()
            }
            return TapVisualDelta(
                globalDelta = bestGlobal,
                roiDelta = bestRoi,
                maxBlockDelta = bestBlk,
                ambientGlobal = ambientGlobal,
                ambientRoi = ambientRoi,
                elapsedMs = (android.os.SystemClock.uptimeMillis() - actionStartMs).coerceAtLeast(1L),
                hasPixelSamples = observedPostFrame,
                tileReport = lastTileReport,
            )
        }

        val delta = measureDeltaWindow(tapTs, preSeq, 150L, nx, ny)
        val fallbackTag = if (usedShellFallback) " [shell input -d fallback]" else ""
        if (!delta.hasPixelSamples) {
            return false to "tap($nx,$ny) 已下发$fallbackTag，缺少可核验的新画面（${delta.elapsedMs}ms），请读回画面后继续。"
        }
        val fmtG = "%.3f".format(delta.globalDelta)
        val fmtR = "%.3f".format(delta.roiDelta)
        val tileTag = delta.tileReport?.formatTagZh().orEmpty()
        if (delta.globalDelta >= 0.05f || delta.roiDelta >= 0.10f || delta.maxBlockDelta >= 0.12f) {
            lastGameZeroDelta = null
            tapZeroDeltaStreak.set(0)
            return true to "✓ tap($nx,$ny) OK$fallbackTag$tileTag — screen changed strongly (Δ=$fmtG, ROIΔ=$fmtR, ${delta.elapsedMs}ms)"
        }
        if (delta.globalDelta >= 0.008f || delta.roiDelta >= 0.025f) {
            lastGameZeroDelta = null
            tapZeroDeltaStreak.set(0)
            return true to "✓ tap($nx,$ny) OK$fallbackTag$tileTag — local UI change detected (Δ=$fmtG, ROIΔ=$fmtR, ${delta.elapsedMs}ms)"
        }

        // 3. ZERO VISUAL CHANGE after an ACCEPTED tap:
        //    DO NOT fire blind extra shell / ±14px offset taps. Skip slow ROI OCR on a single miss;
        //    only run bounded local ROI OCR diagnostic hint on repeated zero-delta (`nextStreak >= 2`).
        val nowMs = android.os.SystemClock.uptimeMillis()
        val prevZero = lastGameZeroDelta
        val nearPrev = prevZero != null &&
            prevZero.pkg.equals(pkg, ignoreCase = true) &&
            (nowMs - prevZero.uptimeMs) < 15_000L &&
            kotlin.math.abs(prevZero.xNorm - nx) <= 28 &&
            kotlin.math.abs(prevZero.yNorm - ny) <= 28
        val nextStreak = if (nearPrev) prevZero!!.streak + 1 else (tapZeroDeltaStreak.incrementAndGet())
        lastGameZeroDelta = GameZeroDeltaState(pkg, nx, ny, nowMs, nextStreak)

        var nearbyHint = ""
        if (nextStreak >= 2) {
            val hintCap = acquireVerificationFrame(vd)
            if (hintCap != null) {
                val (hintBmp, hintRec) = hintCap
                try {
                    val lNorm = (nx - 120).coerceIn(0, 998)
                    val tNorm = (ny - 120).coerceIn(0, 998)
                    val rNorm = (nx + 120).coerceIn(lNorm + 1, 999)
                    val bNorm = (ny + 120).coerceIn(tNorm + 1, 999)
                    val boxes = withTimeoutOrNull(120L) {
                        SolVisionEngine.analyzeOcrInRegion(hintBmp, lNorm, tNorm, rNorm, bNorm)
                    }.orEmpty()
                    if (boxes.isNotEmpty()) {
                        val formatted = boxes.take(5).joinToString(" | ") { "\"${it.text.take(14)}\"@(${it.xNorm},${it.yNorm})" }
                        nearbyHint = " 附近文字: $formatted"
                    }
                } finally {
                    if (hintRec && !hintBmp.isRecycled) hintBmp.recycle()
                }
            }
        }
        return false to "⚠ tap($nx,$ny) WARN — ZERO visual change (Δ=$fmtG, ROIΔ=$fmtR, ${delta.elapsedMs}ms)! Target may be offset, obscured, audio-only, or non-clickable.$nearbyHint"
    }

    private suspend fun dispatchFastRawTap(
        vd: SolVirtualDisplay?,
        a11y: SolOsAccessibilityService?,
        targetDisp: Int,
        xNorm: Int,
        yNorm: Int,
        settleMs: Long = 65L,
    ): Boolean {
        val nx = xNorm.coerceIn(0, 999)
        val ny = yNorm.coerceIn(0, 999)
        val ok = if (vd != null) {
            val injected = vd.injectTapNorm(nx, ny)
            refreshTopPackageAsync(vd)
            injected
        } else {
            val res = a11y?.performTapNorm(nx, ny, targetDisp).orEmpty()
            res.isNotBlank() && !res.contains("失败") && !res.contains("取消") && !res.contains("未连接")
        }
        if (ok && settleMs > 0L) delay(settleMs)
        return ok
    }
    private val systemApi = SolSystemApiBridge(
        context = app,
        shellRunner = { cmd -> helperHub.runShellCommand(cmd) },
        launchAppPreferringBg = launch@{ pkg ->
            val vd = if (shouldUseVirtualDisplay()) ensureVirtualDisplay() else null
            if (pkg == VirtualWechat.PKG && (isIsolatedPoolSlot || vd != null &&
                    (vd.isSecureProtected || wechatBinding(vd) != VirtualWechat.Binding.PRIMARY))) {
                // This bridge only has a package, so it cannot choose an Android profile.
                return@launch VirtualWechat.UNVERIFIED
            }
            if (vd != null && vd.startApp(pkg)) {
                val top = vd.topPackage().ifBlank { pkg }
                onVirtualStateChanged(true, top)
                SolDualMindTelemetry.global.setBackgroundDisplayActive(true, top)
                "已在后台虚拟屏直接启动「$pkg」"
            } else null
        },
        launchUriPreferringBg = { action, uri ->
            val vd = if (shouldUseVirtualDisplay()) ensureVirtualDisplay() else null
            if (vd != null && vd.startUri(action, uri)) {
                refreshTopPackageAsync(vd)
                true
            } else false
        },
    )

    @Volatile
    var termuxExecHandler: (suspend (command: String, cwd: String, timeoutSec: Int) -> String)? = null

    override suspend fun execTermuxCommand(command: String, cwd: String, timeoutSec: Int): String {
        val handler = termuxExecHandler ?: return "内置 Termux 终端未绑定"
        return handler(command, cwd, timeoutSec)
    }

    suspend fun querySystemAdminStatus(domains: List<String> = listOf("admin", "usage", "device", "storage", "battery")): String =
        systemApi.query(domains)

    suspend fun runSystemAdminAction(action: String, value: Int? = null): String =
        if (isIsolatedPoolSlot) "执行失败：独立虚拟屏不能操作主屏或全局系统控件"
        else systemApi.control(action, value)

    data class VirtualScreenKernelStatus(
        val channel: String, // "shell_vd" | "local_vd" | "display_0"
        val virtualActive: Boolean,
        val displayId: Int,
        val topPackage: String,
        val labelZh: String,
    )

    /** Ensures and reports the active Virtual Screen Execution Kernel channel (never stalls offline). */
    suspend fun prepareVirtualScreenKernel(): VirtualScreenKernelStatus = withContext(Dispatchers.IO) {
        if (shouldUseVirtualDisplay()) {
            val vd = runCatching { ensureVirtualDisplay() }.getOrNull()
            if (vd != null && vd.isAlive()) {
                val top = vd.topPackage().ifBlank { lastVirtualTopPkg }
                onVirtualStateChanged(true, top)
                return@withContext VirtualScreenKernelStatus(
                    channel = "shell_vd",
                    virtualActive = true,
                    displayId = vd.displayId,
                    topPackage = top,
                    labelZh = "后台独立虚拟屏内核 (display=${vd.displayId})",
                )
            }
        }
        val localBgId = activeLocalBgDisplayId()
        if (localBgId > Display.DEFAULT_DISPLAY) {
            val top = SolOsAccessibilityService.instance?.rootOnDisplay(localBgId)?.packageName?.toString().orEmpty()
            return@withContext VirtualScreenKernelStatus(
                channel = "local_vd",
                virtualActive = true,
                displayId = localBgId,
                topPackage = top,
                labelZh = "本地离屏虚拟屏内核 (display=$localBgId)",
            )
        }
        VirtualScreenKernelStatus(
            channel = "display_0",
            virtualActive = false,
            displayId = Display.DEFAULT_DISPLAY,
            topPackage = currentForegroundPackage(),
            labelZh = "主屏执行内核（连接无线调试后自动切入独立虚拟屏）",
        )
    }
    private val displayLock = Any()
    private val displayBinding = DriverDisplayBinding<SolVirtualDisplay>(isIsolatedPoolSlot)
    private val virtualDisplay get() = displayBinding.current
    // A temporarily unreachable screen still owns its task and coordinates. Only a
    // driver without a bound screen can target the local display or Display 0.
    private val requiresBoundDisplay get() = displayBinding.required

    private fun connectedTo(vd: SolVirtualDisplay) =
        helperHub.connected.value && vd.belongsTo(helperHub.currentShell())

    private fun currentAndVerified(vd: SolVirtualDisplay) =
        displayBinding.accepts(vd, connectedTo(vd), vd.aliveCached)

    @Volatile
    private var lastReconnectAttemptMs: Long = 0L

    enum class ZeroAnimScaleMode { RESTORED, GAME_SAFE_TRANSITION_ONLY, FULL_ZERO }

    private val _zeroAnimationActive: MutableStateFlow<Boolean>
        get() = sharedZeroAnimationActive
    val zeroAnimationActive: StateFlow<Boolean>
        get() = sharedZeroAnimationActive.asStateFlow()
    private val zeroAnimPrefs by lazy {
        app.getSharedPreferences(ZERO_ANIM_PREFS_NAME, Context.MODE_PRIVATE)
    }
    init {
        if (!isIsolatedPoolSlot) {
            bgReconnectScope.launch {
                helperHub.connected.collect { connected ->
                    if (connected) {
                        runCatching { restoreIdleAnimationScalesIfNeeded() }
                    } else {
                        _zeroAnimationActive.value = false
                    }
                }
            }
        }
    }

    private val _eventDrivenWakes = MutableStateFlow(0L)
    val eventDrivenWakes: StateFlow<Long> = _eventDrivenWakes.asStateFlow()

    private val _zeroA11yDirectActive = MutableStateFlow(false)
    val zeroA11yDirectActive: StateFlow<Boolean> = _zeroA11yDirectActive.asStateFlow()

    private val _uclampStatus = MutableStateFlow("免 Root · ADPF 144Hz")
    val uclampStatus: StateFlow<String> = _uclampStatus.asStateFlow()

    private val shellPrunedNodesByDisplay = java.util.concurrent.ConcurrentHashMap<Int, List<ai.sol.next.kernel.SolNativeKernel.PrunedUiNode>>()
    private val shellExpandedElementsByDisplay = java.util.concurrent.ConcurrentHashMap<Int, List<ai.sol.next.core.agent.UiElement>>()
    private val topPkgExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "sol-top-pkg-async").apply { isDaemon = true }
    }
    private val livePipTouchExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
                if (!isIsolatedPoolSlot) {
                    ai.sol.next.os.SolAdpfEngine.registerHotThread(android.os.Process.myTid())
                }
            }
            r.run()
        }, "sol-pip-live-touch").apply { isDaemon = true }
    }

    private val liveFrames=LiveFrameQueue(livePipTouchExecutor)

    private fun executeSafely(exec: ExecutorService, block: () -> Unit) {
        if (exec.isShutdown) return
        runCatching { exec.execute(block) }
    }

    private data class CachedTreeEntry(
        val displayId: Int,
        val frameSig: String,
        val capturedAtMs: Long,
        val summary: String,
    )
    @Volatile
    private var cachedTree: CachedTreeEntry? = null
    @Volatile
    private var rootUclampAvailable: Boolean? = null

    private fun invalidateTreeCache(clearSom: Boolean = false) {
        cachedTree = null
        if (clearSom) {
            cachedSomElements.clear()
            cachedSomDisplayId = -1
        }
        SolOsAccessibilityService.instance?.invalidateHierarchyHashCache()
    }

    /**
     * Route B+ Zero-Accessibility Direct Node Tree via `UiAutomationConnection` inside `SolBgShellService`
     * + Rust v3.10 extreme pruning (`[1], [2]` numeric indices). Works even when ALL system Accessibility
     * services are completely disabled in Android Settings, and reconstructs proportional bounds + roles!
     */
    fun readShellUiTreePruned(displayId: Int, width: Int, height: Int, vd: SolVirtualDisplay? = null,
        expanded: Boolean = false): String? {
        // A failed refresh invalidates the preceding tree, including its numerical indices.
        shellPrunedNodesByDisplay.remove(displayId)
        shellExpandedElementsByDisplay.remove(displayId)
        val safeW = width.coerceAtLeast(1)
        val safeH = height.coerceAtLeast(1)
        val raw = if (vd != null) {
            vd.dumpShellUiTreeTsv()
        } else {
            runCatching { helperHub.currentShell()?.dumpUiTreeTsv(displayId, safeW, safeH).orEmpty() }.getOrDefault("")
        }
        if (raw.isBlank()) return null
        val nl = raw.indexOf('\n')
        val header = if (nl >= 0) raw.substring(0, nl) else raw
        val pkg = if (header.startsWith("#PKG=")) header.removePrefix("#PKG=").trim() else ""
        val tsvBody = if (header.startsWith("#PKG=") && nl >= 0) raw.substring(nl + 1) else raw
        if (tsvBody.isBlank()) return null
        if (expanded && isIsolatedPoolSlot && vd != null && vd.displayId == displayId && displayId > 0) {
            val nodes = CliShellIndex.read(tsvBody)
            if (nodes.isEmpty()) return null
            shellPrunedNodesByDisplay[displayId] = nodes
            shellExpandedElementsByDisplay[displayId] = buildRichElementsFromShellTsv(tsvBody, nodes, safeW, safeH, true)
            return "d=$displayId pkg=$pkg ${safeW}x${safeH} controls=${nodes.size}"
        }
        val pruned = ai.sol.next.kernel.SolNativeKernel.pruneUiTreeTsv(tsvBody, maxNodes = 48)
        if (pruned.nodes.isEmpty()) return null
        _zeroA11yDirectActive.value = true
        shellPrunedNodesByDisplay[displayId] = pruned.nodes
        shellExpandedElementsByDisplay[displayId] = buildRichElementsFromShellTsv(tsvBody, pruned.nodes, safeW, safeH)
        SolOsAccessibilityService.recordExternalPruneStats(pruned)

        val out = StringBuilder(pruned.compactChars + 112)
        out.append("d=").append(displayId)
            .append(" pkg=").append(pkg.ifBlank { "unknown" })
            .append(' ').append(safeW).append('x').append(safeH)
            .append(" (无障碍直通·Rust剪枝 ").append(pruned.rawNodes).append("->").append(pruned.keptNodes)
            .append(" -").append(pruned.savedPct).append('%')
            .append(' ').append(pruned.elapsedUs).append("us)")
        for (n in pruned.nodes) {
            out.append('\n')
                .append('[').append(n.index).append(']')
                .append(n.tag)
                .append('"').append(n.label).append('"')
            if (n.selected) out.append('*')
            out.append('@').append(n.cx).append(',').append(n.cy)
        }
        return out.toString()
    }

    private fun buildRichElementsFromShellTsv(
        tsvBody: String,
        prunedNodes: List<ai.sol.next.kernel.SolNativeKernel.PrunedUiNode>,
        widthPx: Int,
        heightPx: Int,
        ordered: Boolean = false,
    ): List<ai.sol.next.core.agent.UiElement> {
        data class RawRow(
            val cls: String,
            val txt: String,
            val hint: String,
            val shortId: String,
            val clickable: Boolean,
            val editable: Boolean,
            val checkable: Boolean,
            val checked: Boolean,
            val scrollable: Boolean,
            val selected: Boolean,
            val cx: Int,
            val cy: Int,
            val areaPx: Int,
            val parentMarker: Int,
            val caption: String,
        )
        val rawRows = ArrayList<RawRow>(128)
        for (line in tsvBody.lineSequence()) {
            if (line.isBlank()) continue
            val p = line.split('\t')
            if (p.size < 16) continue
            if (p[11] != "1" || p[12] == "1") continue
            val cx = p[13].toIntOrNull() ?: continue
            val cy = p[14].toIntOrNull() ?: continue
            val area = p[15].toIntOrNull() ?: 0
            if (cx < 0 || cy < 0 || area <= 0) continue
            if (ordered && (p[12] != "0" || cx > 999 || cy > 999)) continue
            rawRows += RawRow(
                cls = p[0].substringAfterLast('.'),
                txt = p[1].trim(),
                hint = p[3].trim(),
                shortId = p[4].substringAfterLast('/').trim(),
                clickable = p[5] == "1",
                editable = p[6] == "1",
                checkable = p[7] == "1",
                checked = p[8] == "1",
                scrollable = p[9] == "1",
                selected = p[10] == "1",
                cx = cx.coerceIn(0, 999),
                cy = cy.coerceIn(0, 999),
                areaPx = area,
                parentMarker = if (isIsolatedPoolSlot) CliTreeElements.shellMarker(p) else 0,
                caption = p[1].ifBlank { p[2] }.ifBlank { p[3] }.trim(),
            )
        }
        val screenAreaPx = (widthPx.toLong() * heightPx.toLong()).coerceAtLeast(1L).toDouble()
        // A fuzzy match is enough for the old approximate bounds but must
        // never transfer grouping evidence between adjacent nodes.
        val parents = if (rawRows.any { it.parentMarker != 0 }) ArrayList<Int>(prunedNodes.size) else null
        val byCenter = if (parents == null || ordered) null else rawRows.groupBy { it.cx * 1000 + it.cy }
        val elements = prunedNodes.map { n ->
            // A transparent wrapper may have exactly the same centre as its child.
            // Ignore only rows with provably different source fields. Ambiguous
            // rows still have the traditional bounds fallback, never a card ID.
            val exact = if (ordered) rawRows.getOrNull(n.index - 1)?.takeIf {
                it.cx == n.cx && it.cy == n.cy && it.shortId == n.resId
            } else byCenter?.get(n.cx * 1000 + n.cy)?.singleOrNull { r ->
                r.caption.isNotBlank() || r.editable || r.checkable || r.clickable || r.scrollable
            }?.takeIf { r ->
                !r.editable && !r.scrollable && r.selected == n.selected &&
                    n.tag == (if (r.checkable) (if (r.checked) "S1" else "S0") else if (r.clickable) "C" else "T") &&
                    CliTreeElements.matchesPrunedField(r.shortId, n.resId, 28) &&
                    CliTreeElements.matchesPrunedField(r.caption, n.label, 36)
            }
            val proved = exact?.takeIf { it.parentMarker > 0 && !it.editable && !it.scrollable &&
                it.caption.length in 1..512 && (!ordered || it.caption == n.label) }
            val matched = if (ordered || proved != null) exact else rawRows.firstOrNull { r ->
                kotlin.math.abs(r.cx - n.cx) <= 8 && kotlin.math.abs(r.cy - n.cy) <= 8 &&
                    (r.shortId == n.resId || r.txt.startsWith(n.label.take(12)))
            } ?: rawRows.firstOrNull { r -> kotlin.math.abs(r.cx - n.cx) <= 12 && kotlin.math.abs(r.cy - n.cy) <= 12 }
            parents?.add(proved?.parentMarker ?: 0)
            val caption = proved?.caption ?: n.label
            val areaNorm = if (matched != null) {
                ((matched.areaPx.toDouble() / screenAreaPx) * 1_000_000.0).coerceIn(400.0, 900_000.0)
            } else {
                3200.0
            }
            val aspect = when {
                matched?.scrollable == true -> 0.75
                n.tag == "I" -> 5.5
                n.tag in setOf("S0", "S1") -> 1.8
                else -> 2.6
            }
            val halfW = (kotlin.math.sqrt(areaNorm * aspect) * 0.5).roundToInt().coerceIn(18, 480)
            val halfH = (kotlin.math.sqrt(areaNorm / aspect) * 0.5).roundToInt().coerceIn(14, 460)
            val bounds = ai.sol.next.core.agent.UiBounds(
                left = (n.cx - halfW).coerceIn(0, 999),
                top = (n.cy - halfH).coerceIn(0, 999),
                right = (n.cx + halfW).coerceIn(0, 999),
                bottom = (n.cy + halfH).coerceIn(0, 999),
            )
            val clickable = matched?.clickable ?: (n.tag in setOf("C", "I", "S0", "S1"))
            val editable = matched?.editable ?: (n.tag == "I")
            val checkable = matched?.checkable ?: (n.tag in setOf("S0", "S1"))
            val checked = matched?.checked ?: (n.tag == "S1")
            val scrollable = matched?.scrollable ?: (n.tag == "R")
            val cls = matched?.cls.orEmpty()
            ai.sol.next.core.agent.UiElement(
                id = n.index,
                role = ai.sol.next.core.agent.UiSnapshot.inferRole(
                    className = cls,
                    clickable = clickable,
                    editable = editable,
                    checkable = checkable,
                    scrollable = scrollable,
                    label = caption,
                    bounds = bounds,
                ),
                label = caption,
                hint = matched?.hint.orEmpty().take(36),
                value = if (editable && matched != null && matched.txt != matched.hint) matched.txt.take(64) else "",
                resourceId = n.resId,
                className = cls,
                bounds = bounds,
                clickable = clickable,
                editable = editable,
                scrollable = scrollable,
                checkable = checkable,
                checked = checked,
                selected = n.selected,
            )
        }
        return if (parents == null) elements else CliTreeElements.complete(elements, parents)
    }

    private fun findShellPrunedNodeCenter(
        displayId: Int,
        query: String,
        width: Int,
        height: Int,
        vd: SolVirtualDisplay? = null,
    ): Pair<Int, Int>? {
        val clean = query.trim()
        if (clean.isEmpty()) return null
        val idxMatch = Regex("""^(?:#|\[)(\d+)\]?$""").matchEntire(clean)
        val previous = idxMatch?.groupValues?.get(1)?.toIntOrNull()?.let { id ->
            shellPrunedNodesByDisplay[displayId]?.singleOrNull { it.index == id }
        }
        readShellUiTreePruned(displayId, width, height, vd) ?: return null
        val nodes = shellPrunedNodesByDisplay[displayId].orEmpty()
        if (nodes.isEmpty()) return null
        if (idxMatch != null) {
            val expected = previous ?: return null
            val live = nodes.singleOrNull { it.index == expected.index && it == expected } ?: return null
            return live.cx to live.cy
        }
        val bare = clean.removePrefix("#")
        var bestNode: ai.sol.next.kernel.SolNativeKernel.PrunedUiNode? = null
        var bestScore = -1
        for (n in nodes) {
            val baseScore = when {
                n.label.equals(bare, ignoreCase = true) -> 120
                n.resId.equals(bare, ignoreCase = true) -> 115
                n.label.startsWith(bare, ignoreCase = true) -> 95
                n.label.contains(bare, ignoreCase = true) -> 78
                n.resId.contains(bare, ignoreCase = true) -> 68
                else -> {
                    val sim = ai.sol.next.kernel.SolNativeKernel.fuzzyScore(bare, n.label)
                    if (sim >= 0.72f) (sim * 80f).roundToInt() else -1
                }
            }
            if (baseScore > 0) {
                val clickBoost = if (n.tag in setOf("C", "I", "S1", "S0")) 20 else 0
                if (baseScore + clickBoost > bestScore) {
                    bestScore = baseScore + clickBoost
                    bestNode = n
                }
            }
        }
        return bestNode?.let { it.cx to it.cy }
    }

    /**
     * Route B+ Kernel `uclamp` + `top-app` Transient Compute Pulse:
     * When running with `uid=0` Root (KernelSU / Magisk), temporarily raises `uclamp.min` and moves
     * Sol Next + active background App PIDs into `top-app` during task execution, then zeroes immediately
     * when the task completes (< 1s) for zero idle power overhead. Gracefully no-ops on non-Root devices.
     */
    suspend fun pulseUclampBoost(active: Boolean): String = withContext(Dispatchers.IO) {
        val isRootShell = helperHub.connected.value && helperHub.status.value.helperUid == 0
        if (!isRootShell) {
            val checked = rootUclampAvailable ?: run {
                val ok = runCatching {
                    val p = ProcessBuilder("su", "-c", "id -u").redirectErrorStream(true).start()
                    try {
                        runCatching { p.outputStream.close() }
                        val exited = p.waitFor(1_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
                        if (!exited) {
                            runCatching { p.destroyForcibly() }
                            false
                        } else {
                            val out = p.inputStream.bufferedReader().use { it.readText().trim() }
                            out == "0"
                        }
                    } finally {
                        runCatching { p.outputStream.close() }
                        runCatching { p.inputStream.close() }
                        runCatching { p.errorStream.close() }
                        runCatching { if (p.isAlive) p.destroyForcibly() }
                    }
                }.getOrDefault(false)
                rootUclampAvailable = ok
                ok
            }
            if (!checked) {
                _uclampStatus.value = "免 Root · ADPF 120Hz"
                return@withContext _uclampStatus.value
            }
        }
        val myPid = android.os.Process.myPid()
        val rawTopPkg = activeVirtualDisplay()?.topPackage().orEmpty().trim()
        val topPkg = rawTopPkg.takeIf { SAFE_PACKAGE_REGEX.matches(it) }.orEmpty()
        val cmd = if (active) {
            buildString {
                append("PIDS=\"$myPid\"; ")
                if (topPkg.isNotBlank()) {
                    append("TP=\$(pidof $topPkg 2>/dev/null); PIDS=\"\$PIDS \$TP\"; ")
                }
                append("for p in \$PIDS; do ")
                append("echo \$p > /dev/cpuctl/top-app/cgroup.procs 2>/dev/null || true; ")
                append("uclampset -p \$p -m 640 2>/dev/null || true; ")
                append("done")
            }
        } else {
            buildString {
                append("PIDS=\"$myPid\"; ")
                if (topPkg.isNotBlank()) {
                    append("TP=\$(pidof $topPkg 2>/dev/null); PIDS=\"\$PIDS \$TP\"; ")
                }
                append("for p in \$PIDS; do ")
                append("uclampset -p \$p -m 0 2>/dev/null || true; ")
                append("done")
            }
        }
        val ok = if (isRootShell) {
            helperHub.runShellCommand(cmd)?.first == 0
        } else {
            runCatching {
                val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
                try {
                    runCatching { p.outputStream.close() }
                    val exited = p.waitFor(1_200L, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (!exited) {
                        runCatching { p.destroyForcibly() }
                        false
                    } else {
                        runCatching { p.inputStream.bufferedReader().use { it.readText() } }
                        p.exitValue() == 0
                    }
                } finally {
                    runCatching { p.outputStream.close() }
                    runCatching { p.inputStream.close() }
                    runCatching { p.errorStream.close() }
                    runCatching { if (p.isAlive) p.destroyForcibly() }
                }
            }.getOrDefault(false)
        }
        _uclampStatus.value = when {
            active && ok -> "⚡ Root uclamp.min=640 脉冲中"
            !active && ok -> "Root uclamp 就绪 (空闲已归零)"
            else -> "Root uclamp 待权限"
        }
        _uclampStatus.value
    }

    private fun isZeroAnimScale(raw: String): Boolean {
        val v = raw.trim().toFloatOrNull() ?: return false
        return v.isFinite() && v == 0f
    }

    private fun isPositiveAnimScale(raw: String): Boolean {
        val v = raw.trim().toFloatOrNull() ?: return false
        return v.isFinite() && v in 0.05f..10.0f
    }

    private fun normalizeExactSavedScale(raw: String?): String? {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty()) return null
        if (clean.equals("null", ignoreCase = true)) return "null"
        val v = clean.toFloatOrNull() ?: return null
        if (!v.isFinite() || v !in 0f..10.0f) return null
        return clean
    }

    private fun cancelPendingCoalescedRestoreLocked() {
        zeroAnimTransitionSeq.incrementAndGet()
        pendingCoalescedRestoreJob?.cancel()
        pendingCoalescedRestoreJob = null
    }

    private fun scheduleCoalescedRestoreLocked() {
        val mySeq = zeroAnimTransitionSeq.incrementAndGet()
        pendingCoalescedRestoreJob?.cancel()
        pendingCoalescedRestoreJob = bgReconnectScope.launch(Dispatchers.IO) {
            delay(ZERO_ANIM_RESTORE_COALESCE_MS)
            withContext(NonCancellable) {
                zeroAnimMutex.withLock {
                    if (zeroAnimTransitionSeq.get() != mySeq) return@withLock
                    if (taskZeroAnimDepth.get() > 0) return@withLock
                    pendingCoalescedRestoreJob = null
                    reconcileZeroAnimationLocked(allowCoalescedRestore = false)
                }
            }
        }
    }

    private fun isZeroAnimAppliedBySol(): Boolean =
        runCatching { zeroAnimPrefs.getBoolean(KEY_ZERO_ANIM_APPLIED_BY_SOL, false) }.getOrDefault(false)

    private fun setZeroAnimAppliedBySol(applied: Boolean) {
        runCatching {
            zeroAnimPrefs.edit().putBoolean(KEY_ZERO_ANIM_APPLIED_BY_SOL, applied).commit()
        }
    }

    private fun saveExactOriginalAnimationScalesIfUnapplied(before: List<String>) {
        if (before.size < 3) return
        if (isZeroAnimAppliedBySol()) return
        val w = normalizeExactSavedScale(before[0]) ?: return
        val t = normalizeExactSavedScale(before[1]) ?: return
        val a = normalizeExactSavedScale(before[2]) ?: return
        cachedOriginalAnimScales = Triple(w, t, a)
        runCatching {
            zeroAnimPrefs.edit()
                .putString(KEY_ORIG_WIN, w)
                .putString(KEY_ORIG_TRANS, t)
                .putString(KEY_ORIG_ANIM, a)
                .commit()
        }
        if (before.take(3).any { isPositiveAnimScale(it) }) {
            settings.saveOriginalAnimationScalesOnce(before[0], before[1], before[2])
        }
    }

    private fun loadExactSavedAnimationScales(): Triple<String, String, String> {
        cachedOriginalAnimScales?.let { return it }
        val exactW = runCatching { normalizeExactSavedScale(zeroAnimPrefs.getString(KEY_ORIG_WIN, null)) }.getOrNull()
        val exactT = runCatching { normalizeExactSavedScale(zeroAnimPrefs.getString(KEY_ORIG_TRANS, null)) }.getOrNull()
        val exactA = runCatching { normalizeExactSavedScale(zeroAnimPrefs.getString(KEY_ORIG_ANIM, null)) }.getOrNull()
        if (exactW != null && exactT != null && exactA != null) {
            return Triple(exactW, exactT, exactA).also { cachedOriginalAnimScales = it }
        }
        return settings.getSavedAnimationScales()
    }

    private fun buildRestoreScaleCommand(key: String, rawValue: String): String {
        val clean = normalizeExactSavedScale(rawValue) ?: "1.0"
        return if (clean.equals("null", ignoreCase = true)) {
            "settings delete global $key"
        } else {
            "settings put global $key $clean"
        }
    }

    private fun readCurrentAnimationScales(): List<String> =
        helperHub.runShellCommand(
            "settings get global window_animation_scale; settings get global transition_animation_scale; settings get global animator_duration_scale",
        )?.second.orEmpty().lines().map(String::trim).filter(String::isNotEmpty)

    private fun scalesMatchRestored(observed: String, expected: String): Boolean {
        val obs = observed.trim()
        val exp = (normalizeExactSavedScale(expected) ?: "1.0").trim()
        if (exp.equals("null", ignoreCase = true)) {
            return obs.equals("null", ignoreCase = true) || !isZeroAnimScale(obs)
        }
        if (obs.equals(exp, ignoreCase = true)) return true
        val ov = obs.toFloatOrNull()
        val ev = exp.toFloatOrNull()
        return ov != null && ev != null && kotlin.math.abs(ov - ev) <= 0.01f
    }

    private fun enableZeroAnimationScalesLocked(mode: ZeroAnimScaleMode = ZeroAnimScaleMode.FULL_ZERO): Pair<Boolean, String> {
        if (mode == ZeroAnimScaleMode.RESTORED) {
            return restoreOriginalAnimationScalesLocked()
        }
        if (!helperHub.connected.value) {
            _zeroAnimationActive.value = false
            currentZeroAnimMode = ZeroAnimScaleMode.RESTORED
            return false to "未连接助手"
        }
        // Crash-safe WAL persistence: durably commit applied_by_sol=true AND all 3 exact original scale strings
        // BEFORE executing the first `settings put global ... 0` write; abort if reading or committing fails!
        if (!isZeroAnimAppliedBySol()) {
            val before = readCurrentAnimationScales()
            if (before.size < 3) {
                return false to "读取原始动画缩放失败，已中止启用零动画"
            }
            val w = normalizeExactSavedScale(before[0]) ?: return false to "原始窗口动画缩放值无效"
            val t = normalizeExactSavedScale(before[1]) ?: return false to "原始过渡动画缩放值无效"
            val a = normalizeExactSavedScale(before[2]) ?: return false to "原始动画程序时长缩放值无效"
            val committed = runCatching {
                zeroAnimPrefs.edit()
                    .putString(KEY_ORIG_WIN, w)
                    .putString(KEY_ORIG_TRANS, t)
                    .putString(KEY_ORIG_ANIM, a)
                    .putBoolean(KEY_ZERO_ANIM_APPLIED_BY_SOL, true)
                    .commit()
            }.getOrDefault(false)
            if (!committed) {
                return false to "持久化原始动画缩放失败，已中止启用零动画"
            }
            cachedOriginalAnimScales = Triple(w, t, a)
            if (before.take(3).any { isPositiveAnimScale(it) }) {
                settings.saveOriginalAnimationScalesOnce(before[0], before[1], before[2])
            }
        } else {
            val hasSaved = runCatching {
                normalizeExactSavedScale(zeroAnimPrefs.getString(KEY_ORIG_WIN, null)) != null &&
                    normalizeExactSavedScale(zeroAnimPrefs.getString(KEY_ORIG_TRANS, null)) != null &&
                    normalizeExactSavedScale(zeroAnimPrefs.getString(KEY_ORIG_ANIM, null)) != null
            }.getOrDefault(false)
            if (!hasSaved) {
                return false to "缺少已保存的原始动画缩放，已中止启用零动画"
            }
        }
        // FOREGROUND & GAME-SAFE INVARIANT: NEVER zero global `animator_duration_scale`!
        // Zeroing `animator_duration_scale` freezes Sol Next's own foreground 120Hz Compose springs,
        // PiP transitions, and ValueAnimator-driven game loops. Only speed up window & transition scales!
        val cmd = if (mode == ZeroAnimScaleMode.GAME_SAFE_TRANSITION_ONLY) {
            val (_, _, origAnim) = loadExactSavedAnimationScales()
            "settings put global window_animation_scale 0 && " +
                "settings put global transition_animation_scale 0 && " +
                buildRestoreScaleCommand("animator_duration_scale", origAnim)
        } else {
            "settings put global window_animation_scale 0 && settings put global transition_animation_scale 0"
        }
        val res = helperHub.runShellCommand(cmd)
        val ok = res?.first == 0
        if (!ok) {
            val afterFail = readCurrentAnimationScales()
            val anyZero = afterFail.size >= 3 && afterFail.take(3).any { isZeroAnimScale(it) }
            if (!anyZero) {
                setZeroAnimAppliedBySol(false)
            }
        } else {
            currentZeroAnimMode = mode
        }
        _zeroAnimationActive.value = ok && mode != ZeroAnimScaleMode.RESTORED
        return ok to res?.second.orEmpty().take(80)
    }

    private fun restoreOriginalAnimationScalesLocked(): Pair<Boolean, String> {
        if (!helperHub.connected.value) {
            _zeroAnimationActive.value = false
            currentZeroAnimMode = ZeroAnimScaleMode.RESTORED
            return false to "未连接助手"
        }
        val (w, t, a) = loadExactSavedAnimationScales()
        val cmd = listOf(
            buildRestoreScaleCommand("window_animation_scale", w),
            buildRestoreScaleCommand("transition_animation_scale", t),
            buildRestoreScaleCommand("animator_duration_scale", a),
        ).joinToString(" && ")
        val res = helperHub.runShellCommand(cmd)
        val cmdOk = res?.first == 0
        // Only clear applied_by_sol AFTER verified readback confirms the original scales were restored!
        val verified = if (cmdOk) {
            val after = readCurrentAnimationScales()
            after.size >= 3 &&
                scalesMatchRestored(after[0], w) &&
                scalesMatchRestored(after[1], t) &&
                scalesMatchRestored(after[2], a)
        } else {
            false
        }
        if (verified) {
            setZeroAnimAppliedBySol(false)
            _zeroAnimationActive.value = false
            currentZeroAnimMode = ZeroAnimScaleMode.RESTORED
        }
        return verified to "$w/$t/$a|${res?.second.orEmpty().take(80)}"
    }

    private fun reconcileZeroAnimationLocked(
        turboEnabledOverride: Boolean? = null,
        allowCoalescedRestore: Boolean = false,
    ): Pair<Boolean, String> {
        val turbo = !ai.sol.next.BuildConfig.SOL_CODEX_MOBILE && (turboEnabledOverride ?: settings.zeroAnimationTurbo.value)
        val desired = resolveDesiredZeroAnimMode(
            turboEnabled = turbo,
            activeUiLeaseCount = taskZeroAnimDepth.get(),
            activeGameVetoCount = activeGameZeroAnimVetoes.size,
            allowHybridTransitionOnlyDuringParallelGame = true,
        )
        return when (desired) {
            ZeroAnimScaleMode.RESTORED -> {
                if (allowCoalescedRestore &&
                    (isZeroAnimAppliedBySol() || currentZeroAnimMode != ZeroAnimScaleMode.RESTORED || _zeroAnimationActive.value)
                ) {
                    // Coalesce brief inter-task/pause-resume handoffs (350ms) so consecutive runs NEVER
                    // thrash WindowManager global scales back and forth mid-transition!
                    scheduleCoalescedRestoreLocked()
                    true to "scheduled_coalesced_restore"
                } else {
                    cancelPendingCoalescedRestoreLocked()
                    if (isZeroAnimAppliedBySol() || currentZeroAnimMode != ZeroAnimScaleMode.RESTORED || _zeroAnimationActive.value) {
                        restoreOriginalAnimationScalesLocked()
                    } else {
                        _zeroAnimationActive.value = false
                        currentZeroAnimMode = ZeroAnimScaleMode.RESTORED
                        true to "already_restored"
                    }
                }
            }
            ZeroAnimScaleMode.GAME_SAFE_TRANSITION_ONLY, ZeroAnimScaleMode.FULL_ZERO -> {
                // Immediately abort any pending deferred restore so the new/resumed run stays silky zero-anim with 0ms gap!
                cancelPendingCoalescedRestoreLocked()
                if (currentZeroAnimMode == desired && _zeroAnimationActive.value) {
                    true to "already_${desired.name}"
                } else {
                    enableZeroAnimationScalesLocked(desired)
                }
            }
        }
    }

    private fun restoreIdleAnimationScalesIfNeededLocked(): Boolean {
        if (!helperHub.connected.value) {
            _zeroAnimationActive.value = false
            currentZeroAnimMode = ZeroAnimScaleMode.RESTORED
            return false
        }
        if (taskZeroAnimDepth.get() > 0) return false
        if (!isZeroAnimAppliedBySol()) {
            _zeroAnimationActive.value = false
            currentZeroAnimMode = ZeroAnimScaleMode.RESTORED
            return false
        }
        val cur = readCurrentAnimationScales()
        val stuckAtZero = cur.size >= 3 && cur.take(3).any { isZeroAnimScale(it) }
        if (stuckAtZero) {
            return restoreOriginalAnimationScalesLocked().first
        }
        setZeroAnimAppliedBySol(false)
        _zeroAnimationActive.value = false
        currentZeroAnimMode = ZeroAnimScaleMode.RESTORED
        return false
    }

    private fun releaseTaskZeroAnimationInternalLocked(immediate: Boolean = false) {
        val prev = taskZeroAnimDepth.get()
        if (prev <= 0) {
            taskZeroAnimDepth.set(0)
            reconcileZeroAnimationLocked(allowCoalescedRestore = !immediate)
            return
        }
        val next = (prev - 1).coerceAtLeast(0)
        taskZeroAnimDepth.set(next)
        reconcileZeroAnimationLocked(allowCoalescedRestore = !immediate && next == 0)
    }

    /**
     * Global Game-Veto Ref-Count: ANY running native game OR WeChat/Douyin/QQ mini-game acquires a veto
     * token so `animator_duration_scale` is NEVER zeroed anywhere on the device while that game is alive!
     * Immediately reconciles active scales (<40ms) if another parallel screen previously enabled FULL_ZERO.
     */
    suspend fun acquireGameZeroAnimVeto(ownerToken: String) {
        val token = ownerToken.trim()
        if (token.isEmpty()) return
        val displayIdFromToken = token.takeIf { it.startsWith("display_game_") }
            ?.removePrefix("display_game_")
            ?.toIntOrNull()
        if (displayIdFromToken != null) {
            desiredDisplayGameVeto[displayIdFromToken] = true
        }
        withContext(NonCancellable + Dispatchers.IO) {
            zeroAnimMutex.withLock {
                val shouldHold = if (displayIdFromToken != null) {
                    desiredDisplayGameVeto[displayIdFromToken] != false
                } else {
                    true
                }
                if (shouldHold && activeGameZeroAnimVetoes.add(token)) {
                    reconcileZeroAnimationLocked()
                }
            }
        }
    }

    /** Releases a game zero-animation veto token and reconciles back cleanly if non-game UI tasks remain active. */
    suspend fun releaseGameZeroAnimVeto(ownerToken: String?) {
        val token = ownerToken?.trim().orEmpty()
        if (token.isEmpty()) return
        val displayIdFromToken = token.takeIf { it.startsWith("display_game_") }
            ?.removePrefix("display_game_")
            ?.toIntOrNull()
        if (displayIdFromToken != null) {
            desiredDisplayGameVeto[displayIdFromToken] = false
        }
        withContext(NonCancellable + Dispatchers.IO) {
            zeroAnimMutex.withLock {
                val shouldRelease = if (displayIdFromToken != null) {
                    desiredDisplayGameVeto[displayIdFromToken] != true
                } else {
                    true
                }
                if (shouldRelease) {
                    if (displayIdFromToken != null) {
                        desiredDisplayGameVeto.remove(displayIdFromToken, false)
                    }
                    if (activeGameZeroAnimVetoes.remove(token)) {
                        reconcileZeroAnimationLocked()
                    }
                }
            }
        }
    }

    /**
     * Race-free non-blocking display-scoped game veto sync for VirtualDisplay/Display 0 game transitions.
     * Records the latest desired boolean synchronously in [desiredDisplayGameVeto] and coalesces reconciliation
     * inside a single serialized coroutine under [zeroAnimMutex] so rapid true->false flips can NEVER leak a veto.
     */
    fun syncDisplayGameVetoAsync(displayId: Int, isGame: Boolean) {
        desiredDisplayGameVeto[displayId] = isGame
        displayGameVetoDirty.set(true)
        if (displayGameVetoWorkerRunning.compareAndSet(false, true)) {
            bgReconnectScope.launch(Dispatchers.IO) {
                try {
                    while (true) {
                        displayGameVetoDirty.set(false)
                        reconcileDesiredDisplayGameVetoes()
                        if (!displayGameVetoDirty.get()) {
                            displayGameVetoWorkerRunning.set(false)
                            if (displayGameVetoDirty.get() && displayGameVetoWorkerRunning.compareAndSet(false, true)) {
                                continue
                            }
                            break
                        }
                    }
                } catch (ce: CancellationException) {
                    displayGameVetoWorkerRunning.set(false)
                    throw ce
                } catch (t: Throwable) {
                    displayGameVetoWorkerRunning.set(false)
                    Log.w(TAG, "syncDisplayGameVetoAsync reconcile failed: ${t.message}")
                }
            }
        }
    }

    private suspend fun reconcileDesiredDisplayGameVetoes() {
        withContext(NonCancellable + Dispatchers.IO) {
            zeroAnimMutex.withLock {
                var changed = false
                val displayIds = desiredDisplayGameVeto.keys().toList()
                for (displayId in displayIds) {
                    val desired = desiredDisplayGameVeto[displayId] ?: continue
                    val token = "display_game_$displayId"
                    if (desired) {
                        if (activeGameZeroAnimVetoes.add(token)) changed = true
                    } else {
                        if (activeGameZeroAnimVetoes.remove(token)) changed = true
                        desiredDisplayGameVeto.remove(displayId, false)
                    }
                }
                if (changed) {
                    reconcileZeroAnimationLocked()
                }
            }
        }
    }

    fun hasActiveGameZeroAnimVeto(): Boolean = activeGameZeroAnimVetoes.isNotEmpty()

    /**
     * Token-tracked Scoped Task-Only Zero-Animation lease (`零动画只在执行任务时静默开启`):
     * Registers [ownerToken] atomically under `NonCancellable + Dispatchers.IO` + `zeroAnimMutex`.
     * Respects global Game-Veto ref-count: never zeroes `animator_duration_scale` while ANY game runs!
     */
    suspend fun acquireTaskZeroAnimationLease(ownerToken: String): Boolean {
        if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) return false
        val token = ownerToken.trim()
        if (token.isEmpty() || !settings.zeroAnimationTurbo.value || !helperHub.connected.value) return false
        val callerContext = currentCoroutineContext()
        if (!callerContext.isActive) throw CancellationException("Caller cancelled before zero-anim lease")
        return withContext(NonCancellable + Dispatchers.IO) {
            zeroAnimMutex.withLock {
                if (!callerContext.isActive || !settings.zeroAnimationTurbo.value || !helperHub.connected.value) {
                    return@withLock false
                }
                if (!activeZeroAnimOwners.add(token)) {
                    return@withLock true
                }
                val next = taskZeroAnimDepth.incrementAndGet()
                val (ok, _) = reconcileZeroAnimationLocked()
                if (!ok && next == 1) {
                    activeZeroAnimOwners.remove(token)
                    val rolled = (taskZeroAnimDepth.decrementAndGet()).coerceAtLeast(0)
                    taskZeroAnimDepth.set(rolled)
                    return@withLock false
                }
                if (!callerContext.isActive) {
                    if (activeZeroAnimOwners.remove(token)) {
                        releaseTaskZeroAnimationInternalLocked()
                    }
                    return@withLock false
                }
                true
            }
        }
    }

    /** Idempotently releases a token-tracked lease registered via [acquireTaskZeroAnimationLease]. */
    suspend fun releaseTaskZeroAnimationLease(ownerToken: String?, immediate: Boolean = false) {
        val token = ownerToken?.trim().orEmpty()
        if (token.isEmpty()) return
        withContext(NonCancellable + Dispatchers.IO) {
            zeroAnimMutex.withLock {
                if (activeZeroAnimOwners.remove(token)) {
                    releaseTaskZeroAnimationInternalLocked(immediate = immediate)
                }
            }
        }
    }

    /**
     * Scoped Task-Only Zero-Animation lease (`零动画只在执行任务时静默开启`):
     * Backwards-compatible Boolean overload hardened against cross-dispatcher resume cancellation leaks.
     */
    suspend fun acquireTaskZeroAnimationLease(): Boolean {
        if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) return false
        if (!settings.zeroAnimationTurbo.value || !helperHub.connected.value) return false
        val callerContext = currentCoroutineContext()
        if (!callerContext.isActive) throw CancellationException("Caller cancelled before zero-anim lease")
        val callerJob = callerContext[Job]
        val autoToken = "anon_${zeroAnimTokenSeq.incrementAndGet()}"
        val pendingReturn = AtomicBoolean(true)
        var completionHandle: kotlinx.coroutines.DisposableHandle? = null
        val acquired = withContext(NonCancellable + Dispatchers.IO) {
            zeroAnimMutex.withLock {
                if (!callerContext.isActive || !settings.zeroAnimationTurbo.value || !helperHub.connected.value) {
                    return@withLock false
                }
                activeZeroAnimOwners.add(autoToken)
                val next = taskZeroAnimDepth.incrementAndGet()
                val (ok, _) = reconcileZeroAnimationLocked()
                if (!ok && next == 1) {
                    activeZeroAnimOwners.remove(autoToken)
                    val rolled = (taskZeroAnimDepth.decrementAndGet()).coerceAtLeast(0)
                    taskZeroAnimDepth.set(rolled)
                    return@withLock false
                }
                if (!callerContext.isActive) {
                    if (activeZeroAnimOwners.remove(autoToken)) {
                        releaseTaskZeroAnimationInternalLocked()
                    }
                    return@withLock false
                }
                completionHandle = callerJob?.invokeOnCompletion {
                    if (pendingReturn.compareAndSet(true, false)) {
                        bgReconnectScope.launch {
                            releaseTaskZeroAnimationLease(autoToken)
                        }
                    }
                }
                true
            }
        }
        if (!acquired) {
            completionHandle?.dispose()
            if (!callerContext.isActive) throw CancellationException("Caller cancelled during zero-anim lease")
            return false
        }
        completionHandle?.dispose()
        if (!pendingReturn.compareAndSet(true, false)) {
            throw CancellationException("Caller cancelled during zero-anim lease handoff")
        }
        activeZeroAnimOwners.remove(autoToken)
        return true
    }

    /**
     * Releases a scoped lease returned by [acquireTaskZeroAnimationLease]. No-ops cleanly when
     * [acquired] is `false`, guaranteeing mismatched releases can never decrement another task's lease.
     * Pass [immediate] = `true` when pausing for human takeover so native animations resume instantly;
     * leave `false` on normal task completion to coalesce back-to-back task transitions smoothly (350ms).
     */
    suspend fun releaseTaskZeroAnimationLease(acquired: Boolean, immediate: Boolean = false) {
        if (!acquired) return
        withContext(NonCancellable + Dispatchers.IO) {
            zeroAnimMutex.withLock {
                releaseTaskZeroAnimationInternalLocked(immediate = immediate)
            }
        }
    }

    /**
     * Silent Task-Only Zero-Animation (`零动画只在执行任务时静默开启`):
     * Ref-counted acquire delegating to [acquireTaskZeroAnimationLease] for legacy callers.
     */
    suspend fun acquireTaskZeroAnimation() {
        val acquired = acquireTaskZeroAnimationLease()
        if (acquired) {
            legacyZeroAnimAcquires.incrementAndGet()
        }
    }

    /**
     * Silent Task-Only Zero-Animation release for legacy callers paired with [acquireTaskZeroAnimation].
     * Never decrements leases held by [acquireTaskZeroAnimationLease] callers.
     */
    suspend fun releaseTaskZeroAnimation() {
        withContext(NonCancellable + Dispatchers.IO) {
            zeroAnimMutex.withLock {
                val prevLegacy = legacyZeroAnimAcquires.get()
                if (prevLegacy <= 0) {
                    legacyZeroAnimAcquires.set(0)
                    return@withLock
                }
                legacyZeroAnimAcquires.set(prevLegacy - 1)
                releaseTaskZeroAnimationInternalLocked()
            }
        }
    }

    /**
     * Self-healing idle animation check: when no task is actively running (`taskZeroAnimDepth == 0`)
     * and the shell helper is connected, silently restores saved original scales if Sol left them
     * at `0` from an earlier crash, ensuring idle phone usage ALWAYS keeps the user's exact animations.
     */
    suspend fun restoreIdleAnimationScalesIfNeeded() {
        if (!helperHub.connected.value) {
            _zeroAnimationActive.value = false
            return
        }
        if (taskZeroAnimDepth.get() > 0) return
        withContext(Dispatchers.IO) {
            zeroAnimMutex.withLock {
                if (taskZeroAnimDepth.get() == 0) {
                    restoreIdleAnimationScalesIfNeededLocked()
                }
            }
        }
    }

    /**
     * Optimization #3A: Configures Silent Task-Only Zero-Animation preference via ADB `uid=2000`.
     * Enabling while idle never alters global scales (restoring if stuck at 0 from an earlier crash)
     * and only sets scales to `0` while a task actively holds [acquireTaskZeroAnimationLease].
     */
    suspend fun applyZeroAnimationMode(enabled: Boolean): String = withContext(Dispatchers.IO) {
        if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE && enabled) return@withContext "为避免影响其他应用，虚拟屏保留系统动画设置"
        if (!helperHub.connected.value) {
            _zeroAnimationActive.value = false
            return@withContext if (enabled) {
                "✓ 已开启任务期静默零动画 · 连接无线调试助手后执行任务时自动生效"
            } else {
                "✓ 已关闭系统零动画极速模式（将保持手机原始动画）"
            }
        }
        zeroAnimMutex.withLock {
            if (enabled) {
                if (taskZeroAnimDepth.get() > 0) {
                    val (ok, err) = reconcileZeroAnimationLocked(turboEnabledOverride = true)
                    if (ok) {
                        if (activeGameZeroAnimVetoes.isNotEmpty()) {
                            "⚡ 任务执行中 · 检测到游戏运行，已启用游戏安全零过渡（保留游戏动画时长）"
                        } else {
                            "⚡ 任务执行中 · 已静默启用零动画（任务结束后自动恢复原动画）"
                        }
                    } else {
                        "设置零动画失败：$err"
                    }
                } else {
                    restoreIdleAnimationScalesIfNeededLocked()
                    "✓ 已开启任务期静默零动画（仅在执行任务时自动极速，空闲保持手机原始动画）"
                }
            } else {
                // Always reconcile to RESTORED without corrupting activeZeroAnimOwners / taskZeroAnimDepth!
                if (!isZeroAnimAppliedBySol() && currentZeroAnimMode == ZeroAnimScaleMode.RESTORED && !_zeroAnimationActive.value) {
                    _zeroAnimationActive.value = false
                    "✓ 已关闭系统零动画极速模式（已保持手机原始动画）"
                } else {
                    val (w, t, a) = loadExactSavedAnimationScales()
                    val (ok, detail) = reconcileZeroAnimationLocked(turboEnabledOverride = false)
                    if (ok) "已恢复系统原始动画缩放 ($w/$t/$a)"
                    else "恢复动画缩放失败：${detail.substringAfter('|')}"
                }
            }
        }
    }

    suspend fun inspectAnimationScales(): String = withContext(Dispatchers.IO) {
        if (!helperHub.connected.value) return@withContext "未连接助手"
        val out = helperHub.runShellCommand(
            "settings get global window_animation_scale; settings get global transition_animation_scale; settings get global animator_duration_scale",
        )?.second.orEmpty().lines().map(String::trim).filter(String::isNotEmpty)
        if (out.size >= 3) {
            val winTransZero = out.take(2).all { it == "0" || it == "0.0" }
            _zeroAnimationActive.value = winTransZero
            "win=${out[0]} / trans=${out[1]} / anim=${out[2]}"
        } else {
            "未知"
        }
    }

    /**
     * Optimization #3B: Event-driven Accessibility state machine waiter — listens to
     * `TYPE_WINDOW_STATE_CHANGED` & `TYPE_WINDOW_CONTENT_CHANGED` directly instead of fixed `sleep()`.
     */
    private suspend fun awaitUiChangeEvent(targetDisplayId: Int, timeoutMs: Long): Boolean {
        if (timeoutMs <= 0L || SolOsAccessibilityService.instance == null) return false
        val ev = withTimeoutOrNull(timeoutMs.coerceAtMost(2_000L)) {
            SolOsAccessibilityService.uiEvents.first { it.displayId == targetDisplayId || it.displayId == -1 }
        }
        if (ev != null) {
            lastUiChangeEventAtMs.set(android.os.SystemClock.uptimeMillis())
            _eventDrivenWakes.value = _eventDrivenWakes.value + 1L
            return true
        }
        return false
    }

    /**
     * Optimization #4: Non-intrusive wakeup background UI tree prefetch (uses active VirtualDisplay or
     * Display 0 Rust-pruned tree; never spawns an empty black VirtualDisplay).
     */
    suspend fun prefetchUiTreeForWakeup(): String = withContext(Dispatchers.IO) {
        val a11y = SolOsAccessibilityService.instance
        val vd = activeVirtualDisplay()
        if (vd != null) {
            val dump = a11y?.dumpUiGraphForDisplay(vd.displayId, vd.width, vd.height)
            if (hasMeaningfulUiTree(dump)) return@withContext "mode=background_virtual_display\n$dump"
            val shellDump = readShellUiTreePruned(vd.displayId, vd.width, vd.height, vd)
            if (hasMeaningfulUiTree(shellDump)) return@withContext "mode=background_virtual_display\n$shellDump"
        }
        if (requiresBoundDisplay) return@withContext ""
        val mainDump = a11y?.dumpUiGraph()
        if (hasMeaningfulUiTree(mainDump)) return@withContext mainDump!!
        if (helperHub.connected.value) {
            val (rw, rh, _) = resolveVirtualDisplayMetrics()
            val directMain = readShellUiTreePruned(Display.DEFAULT_DISPLAY, rw, rh)
            if (hasMeaningfulUiTree(directMain)) return@withContext directMain!!
        }
        ""
    }

    /** Active independent off-screen VirtualDisplay ID on Zero-ADB HarmonyOS (`> 0`), or `DEFAULT_DISPLAY`. */
    private fun activeLocalBgDisplayId(): Int =
        localVirtualScreen?.activeIndependentDisplayId() ?: Display.DEFAULT_DISPLAY

    private suspend fun trySilentReconnectHelper(blockForResult: Boolean = false): Boolean {
        if (helperHub.connected.value) {
            consecutiveReconnectFailures = 0
            return true
        }
        val now = android.os.SystemClock.elapsedRealtime()
        val backoffMultiplier = (consecutiveReconnectFailures + 1).coerceAtMost(3)
        val cooldownMs = 20_000L * backoffMultiplier
        if (now - lastReconnectAttemptMs < cooldownMs) return helperHub.connected.value
        if (!blockForResult) {
            // Never stall foreground actions (openApp/click/capture) waiting 4.5s for a dropped wireless ADB helper!
            if (!bgReconnectInFlight) {
                lastReconnectAttemptMs = now
                bgReconnectInFlight = true
                bgReconnectScope.launch {
                    try {
                        val ok = runCatching { withTimeoutOrNull(1_800L) { onReconnectHelper() } ?: false }.getOrDefault(false)
                        if (ok || helperHub.connected.value) consecutiveReconnectFailures = 0
                        else consecutiveReconnectFailures++
                    } finally {
                        bgReconnectInFlight = false
                    }
                }
            }
            return helperHub.connected.value
        }
        lastReconnectAttemptMs = now
        val ok = runCatching {
            withTimeoutOrNull(800L) { onReconnectHelper() } ?: false
        }.getOrDefault(false) || helperHub.connected.value
        if (ok) consecutiveReconnectFailures = 0 else consecutiveReconnectFailures++
        return ok
    }

    private suspend fun awaitAccessibilityReady(maxWaitMs: Long = 1_200L): SolOsAccessibilityService? =
        SolOsAccessibilityService.awaitConnected(maxWaitMs)

    /** Cleanly shuts down per-slot executors & pooled verify bitmaps when an isolated multi-screen agent run ends. */
    fun shutdownIsolatedSlot() {
        if (!isIsolatedPoolSlot) return
        pendingVisualRead.set(null)
        livePrewarmJob.getAndSet(null)?.cancel()
        runCatching { bgReconnectScope.coroutineContext[Job]?.cancel() }
        runCatching { topPkgExecutor.shutdownNow() }
        runCatching { livePipTouchExecutor.shutdownNow() }
        synchronized(tapVerifyPoolLock) {
            clearTapVerifyBuffersLocked()
        }
    }

    private fun shouldUseVirtualDisplay(): Boolean =
        if (isIsolatedPoolSlot) {
            val vd = pinnedVirtualDisplayProvider?.invoke()
            helperHub.connected.value && vd != null && (if (isOnMainLooper()) vd.aliveCached else vd.isAlive())
        } else {
            settings.backgroundVirtualDisplay.value && helperHub.connected.value
        }

    /**
     * Strictly clones the phone's real physical Display 0 dimensions & DPI 1:1 (ZERO downscaling,
     * ZERO rounding drift), querying the authoritative `uid=2000` `DisplayManagerGlobal.getDisplayInfo(0)`
     * first so resolution, DPI, and refresh rate match the native panel pixel-for-pixel across all
     * phones (including 2K/4K Xiaomi Ultra, Foldables, and high-DPI 640+ displays).
     */
    @Volatile private var cachedDisplayMetrics: Triple<Int, Int, Int>? = null
    @Volatile private var cachedDisplayMetricsAtMs: Long = 0L

    internal fun calibrationSpec():Triple<Int,Int,Int> = resolveVirtualDisplayMetrics()

    private fun resolveVirtualDisplayMetrics(): Triple<Int, Int, Int> {
        val now = android.os.SystemClock.uptimeMillis()
        cachedDisplayMetrics?.let { cached ->
            if (now - cachedDisplayMetricsAtMs < 30_000L) return cached
        }
        val shellSpec = runCatching { helperHub.currentShell()?.getDefaultDisplaySpec() }.getOrNull()
        if (shellSpec != null && shellSpec.size >= 3) {
            val sw = shellSpec[0]
            val sh = shellSpec[1]
            val sdpi = shellSpec[2]
            if (sw in 320..4096 && sh in 320..4096 && sdpi in 120..840) {
                return SolDisplayGeometry.computeOptimalVirtualDisplaySpec(sw, sh, sdpi).also {
                    cachedDisplayMetrics = it
                    cachedDisplayMetricsAtMs = now
                }
            }
        }
        val dm = app.getSystemService(DisplayManager::class.java)
        val main = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        if (main != null) {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            main.getRealMetrics(m)
            val rot = main.rotation
            val sideways = rot == android.view.Surface.ROTATION_90 || rot == android.view.Surface.ROTATION_270
            val mode = main.mode
            val rawW = if (m.widthPixels > 0) m.widthPixels else mode.physicalWidth
            val rawH = if (m.heightPixels > 0) m.heightPixels else mode.physicalHeight
            val naturalW = if (sideways) rawH else rawW
            val naturalH = if (sideways) rawW else rawH
            val realDpi = m.densityDpi
            if (naturalW in 320..4096 && naturalH in 320..4096 && realDpi in 120..840) {
                return SolDisplayGeometry.computeOptimalVirtualDisplaySpec(naturalW, naturalH, realDpi).also {
                    cachedDisplayMetrics = it
                    cachedDisplayMetricsAtMs = now
                }
            }
        }
        return SolDisplayGeometry.computeOptimalVirtualDisplaySpec(
            SolVirtualDisplay.DEFAULT_WIDTH,
            SolVirtualDisplay.DEFAULT_HEIGHT,
            SolVirtualDisplay.DEFAULT_DPI,
        )
    }

    @Volatile
    private var cachedVirtualDisplaySpec: String = ""

    /** Human-readable 1:1 native display spec for UI badges (e.g. `1080×2400 · 420dpi`), zero Main-thread IPC. */
    fun activeVirtualDisplaySpec(): String {
        val vd = activeVirtualDisplay()
        if (vd != null) {
            val spec = vd.nativeSpecLabel
            cachedVirtualDisplaySpec = spec
            return spec
        }
        if (isOnMainLooper()) {
            val cached = cachedVirtualDisplaySpec
            if (cached.isNotBlank()) return cached
            cachedDisplayMetrics?.let { (w, h, dpi) -> return "${w}×${h} · ${dpi}dpi" }
            return "${SolVirtualDisplay.DEFAULT_WIDTH}×${SolVirtualDisplay.DEFAULT_HEIGHT} · ${SolVirtualDisplay.DEFAULT_DPI}dpi"
        }
        val (w, h, dpi) = resolveVirtualDisplayMetrics()
        return "${w}×${h} · ${dpi}dpi".also { cachedVirtualDisplaySpec = it }
    }

    /** Native hardware buffer `(width, height)` for sizing direct GPU TextureView surfaces 1:1. */
    fun activeVirtualDisplayBufferSize(): Pair<Int, Int> {
        val vd = activeVirtualDisplay()
        if (vd != null) return vd.bufferWidth to vd.bufferHeight
        val (w, h, _) = resolveVirtualDisplayMetrics()
        return w to h
    }

    /** Ensures a live 1:1 [SolVirtualDisplay] exists matching Display 0's exact native resolution & DPI. */
    fun ensureVirtualDisplay(): SolVirtualDisplay? {
        if (isIsolatedPoolSlot) return activeVirtualDisplay()
        if (!shouldUseVirtualDisplay()) return null
        // Fast-path short-circuit BEFORE cross-process Binder IPC when virtual display is already alive!
        val fastExisting = virtualDisplay
        if (fastExisting != null && !fastExisting.confirmedLost) {
            if (!fastExisting.isAlive() || !currentAndVerified(fastExisting)) return null
            registerVirtualDisplayInputGeometry(fastExisting)
            return fastExisting
        }
        synchronized(displayLock) {
            val current = virtualDisplay
            if (!shouldUseVirtualDisplay()) return null
            val shell = helperHub.currentShell() ?: return null
            if (current != null && !current.confirmedLost) {
                if (!current.isAlive() || !currentAndVerified(current)) return null
                registerVirtualDisplayInputGeometry(current)
                return current
            }
            val (vdW, vdH, vdDpi) = resolveVirtualDisplayMetrics()
            if (current != null) {
                SolOsAccessibilityService.clearDisplayState(current.displayId)
                runCatching { current.destroy() }
                displayBinding.current = null
                bindVirtualDisplayStateForwarder(null)
            }
            val dm = app.getSystemService(DisplayManager::class.java)
            val created = runCatching {
                SolVirtualDisplay(
                    shell = shell,
                    bufferWidth = vdW,
                    bufferHeight = vdH,
                    dpi = vdDpi,
                    calibration=(app as? ai.sol.next.SolNextApp)?.touchCalibration,
                    displayManager = dm,
                )
            }.onFailure {
                Log.w(TAG, "Failed to create 1:1 SolVirtualDisplay (${vdW}x${vdH}@${vdDpi}dpi)", it)
            }.getOrNull() ?: return null

            invalidateTreeCache(clearSom = true)
            val initW = created.width
            val initH = created.height
            cachedVirtualDisplaySpec = "${initW}×${initH} · ${created.dpi}dpi"
            registerVirtualDisplayInputGeometry(created)
            created.onDisplayRecoveryNeeded = {
                bgReconnectScope.launch {
                    respawnVirtualDisplayPreservingTask(created, "surface_watchdog")
                }
            }
            displayBinding.current = created
            bindVirtualDisplayStateForwarder(created)
            onVirtualFramesSource(created.liveFrames)
            val top = created.topPackage()
            SolDualMindTelemetry.global.setBackgroundDisplayActive(true, top)
            onVirtualStateChanged(true, top)
            return created.takeIf(::currentAndVerified)
        }
    }

    /**
     * Stage-3 Self-Healing Transparent Respawn:
     *  1. Creates a brand-new VirtualDisplay FIRST (while old display + game task are still alive!).
     *  2. Evacuates the hosted task (`__sol_display_evacuate__:<oldId>:<newId>`) BEFORE destroying `old`
     *     so games like 《问道》 survive with zero restart!
     *  3. Re-binds PiP `liveFrames`, stable `virtualDisplayState`, A11y geometry, and anti-freeze keepalive.
     *  4. Rate-limited to max 3 respawns / 60s.
     */
    private suspend fun respawnVirtualDisplayPreservingTask(
        stalledVd: SolVirtualDisplay,
        reason: String,
    ): SolVirtualDisplay? = withContext(Dispatchers.IO) {
        if (!respawnInFlight.compareAndSet(false, true)) return@withContext null
        try {
            if (virtualDisplay !== stalledVd) return@withContext virtualDisplay
            if (!stalledVd.aliveCached && !stalledVd.confirmedLost) return@withContext null
            val now = android.os.SystemClock.uptimeMillis()
            val allowed = synchronized(respawnRateLock) {
                while (recentRespawnTimestamps.isNotEmpty() && now - recentRespawnTimestamps.first() > 60_000L) {
                    recentRespawnTimestamps.removeFirst()
                }
                if (recentRespawnTimestamps.size >= MAX_RESPAWNS_PER_MIN) {
                    false
                } else {
                    recentRespawnTimestamps.addLast(now)
                    true
                }
            }
            if (!allowed) {
                Log.w(TAG, "Stage-3 respawn rate limit exceeded ($MAX_RESPAWNS_PER_MIN/min) for VD #${stalledVd.displayId}")
                if (stalledVd.confirmedLost) releaseVirtualDisplayIfCurrent(stalledVd)
                return@withContext null
            }
            if (!helperHub.connected.value && !trySilentReconnectHelper(blockForResult = true)) {
                Log.w(TAG, "Stage-3 respawn aborted: shell helper offline (reason=$reason)")
                if (stalledVd.confirmedLost) releaseVirtualDisplayIfCurrent(stalledVd)
                return@withContext null
            }
            val shell = helperHub.currentShell() ?: return@withContext null
            val pkgHint = runCatching { stalledVd.topPackage().trim() }.getOrDefault("").ifBlank { lastVirtualTopPkg.trim() }
            if (!stalledVd.confirmedLost && !currentAndVerified(stalledVd)) return@withContext null
            val dm = app.getSystemService(DisplayManager::class.java)

            val fresh = runCatching {
                SolVirtualDisplay(
                    shell = shell,
                    bufferWidth = stalledVd.bufferWidth,
                    bufferHeight = stalledVd.bufferHeight,
                    dpi = stalledVd.dpi,
                    calibration=(app as? ai.sol.next.SolNextApp)?.touchCalibration,
                    displayManager = dm,
                )
            }.onFailure {
                Log.e(TAG, "Stage-3 failed to spawn replacement VirtualDisplay (reason=$reason)", it)
            }.getOrNull() ?: return@withContext null

            fresh.onDisplayRecoveryNeeded = {
                bgReconnectScope.launch {
                    respawnVirtualDisplayPreservingTask(fresh, "surface_watchdog")
                }
            }

            // Evacuate live task from stalledVd -> fresh BEFORE destroying stalledVd, and VERIFY arrival!
            val safePkgHint = pkgHint.takeIf { SAFE_PACKAGE_REGEX.matches(it) }.orEmpty()
            val evacuateCmd = if (safePkgHint.isNotEmpty()) {
                "__sol_display_evacuate__:${stalledVd.displayId}:${fresh.displayId}:$safePkgHint"
            } else {
                "__sol_display_evacuate__:${stalledVd.displayId}:${fresh.displayId}"
            }
            val evacuation = helperHub.runShellCommand(evacuateCmd)
            val evacuated = evacuation?.first == 0
            val relaunched = if (evacuation != null && !evacuated && safePkgHint.isNotEmpty() && safePkgHint != VirtualWechat.PKG) {
                runCatching { fresh.startApp(safePkgHint) }.getOrDefault(false)
            } else {
                false
            }
            var freshTopPkg = if (evacuated || relaunched) {
                runCatching { fresh.topPackage().trim() }.getOrDefault("")
            } else {
                ""
            }
            if ((evacuated || relaunched) && freshTopPkg.isBlank()) {
                for (attempt in 0 until 3) {
                    delay(100L)
                    freshTopPkg = runCatching { fresh.topPackage().trim() }.getOrDefault("")
                    if (freshTopPkg.isNotBlank()) break
                }
            }
            val taskReachedFresh = fresh.isAlive() && (evacuated || relaunched) && freshTopPkg.isNotBlank()
            if (!taskReachedFresh) {
                val oldTopPkg = if (stalledVd.isAlive()) {
                    runCatching { stalledVd.topPackage().trim() }.getOrDefault("")
                } else {
                    ""
                }
                val hadHostedTask = pkgHint.isNotBlank() || oldTopPkg.isNotBlank()
                val oldStillOwnsTask = !stalledVd.confirmedLost &&
                    (oldTopPkg.isNotBlank() || (!evacuated && !relaunched &&
                        (hadHostedTask || evacuation == null || !currentAndVerified(stalledVd))))
                if (oldStillOwnsTask) {
                    Log.w(
                        TAG,
                        "Stage-3 respawn aborted (reason=$reason): hosted task did not reach d#${fresh.displayId} " +
                            "(evacuated=$evacuated relaunched=$relaunched freshTop='$freshTopPkg' oldTop='$oldTopPkg'); " +
                            "destroying empty replacement and retaining live d#${stalledVd.displayId}",
                    )
                    runCatching { fresh.destroy() }
                    return@withContext stalledVd.takeIf(::currentAndVerified)
                }
            }

            val resolvedPkg = freshTopPkg.ifBlank { pkgHint }
            val surfaceToReattach = attachedPreviewSurface?.takeIf { it.isValid }
            synchronized(displayLock) {
                if (virtualDisplay !== stalledVd) {
                    runCatching { fresh.destroy() }
                    return@withContext virtualDisplay
                }
                closingVirtualDisplays.add(stalledVd)
                displayBinding.current = fresh
            }
            try {
                _virtualDirectGpuActive.value = false
                val detachCompleted = AtomicBoolean(false)
                if (surfaceToReattach != null) {
                    runCatching {
                        stalledVd.detachDirectSurface(
                            surface = surfaceToReattach,
                            releaseSurfaceAfterDetach = false,
                            onReleased = { detachCompleted.set(true) },
                        )
                    }
                }
                SolOsAccessibilityService.clearDisplayState(stalledVd.displayId)
                SolGameRuntimeClassifier.clearDisplay(stalledVd.displayId)
                lastSnapshotWasGameCanvasByDisplay.remove(stalledVd.displayId)
                syncDisplayGameVetoAsync(stalledVd.displayId, false)
                registerVirtualDisplayInputGeometry(fresh)
                bindVirtualDisplayStateForwarder(fresh)
                onVirtualFramesSource(fresh.liveFrames)
                // Preserve existing interactive state on silent background respawn instead of forcing high-FPS mode when PiP isn't expanded!
                fresh.setInteractive(virtualPreviewInteractive)
                // Only re-attach if stalledVd's glThread cleanly detached the Surface first (prevents double-producer UAF!)
                // Synchronized under previewSurfaceLock with detachVirtualDirectSurface so Main cannot release surfaceToReattach
                // concurrently with fresh.attachDirectSurface!
                synchronized(previewSurfaceLock) {
                    if (detachCompleted.get() &&
                        surfaceToReattach != null &&
                        surfaceToReattach.isValid &&
                        attachedPreviewSurface === surfaceToReattach
                    ) {
                        val w = attachedPreviewWidth
                        val h = attachedPreviewHeight
                        if (w > 0 && h > 0) {
                            runCatching { fresh.attachDirectSurface(surfaceToReattach, w, h) }
                        } else {
                            runCatching { fresh.attachDirectSurface(surfaceToReattach) }
                        }
                    }
                }
                syncHostedGameKeepAlive(fresh, resolvedPkg)
                onVirtualStateChanged(true, resolvedPkg.ifBlank { "后台虚拟屏" })
                if (!isIsolatedPoolSlot) {
                    SolDualMindTelemetry.global.setBackgroundDisplayActive(true, resolvedPkg.ifBlank { "后台虚拟屏" })
                }

                runCatching { stalledVd.destroy() }
            } finally {
                closingVirtualDisplays.remove(stalledVd)
            }
            fresh.requestImmediateFrame()
            Log.i(
                TAG,
                "Stage-3 respawn succeeded (reason=$reason): d#${stalledVd.displayId} -> d#${fresh.displayId} pkg=$resolvedPkg evacuated=$evacuated relaunched=$relaunched",
            )
            fresh
        } finally {
            respawnInFlight.set(false)
        }
    }

    private suspend fun ensureFreshFrameBeforeCapture(
        vd: SolVirtualDisplay,
        timeoutMs: Long = 90L,
    ): SolVirtualDisplay {
        val now = android.os.SystemClock.uptimeMillis()
        val actionTs = maxOf(lastUiActionDispatchedAtMs.get(), lastActionTimestampMs.get())
        val hasRecentUiAction = actionTs > 0L && (now - actionTs) <= 500L && lastActionDisplayId.get() == vd.displayId
        val hasValidActiveFrame = vd.lastNonBlackFrameMs > 0L &&
            vd.displayState.value == SolVirtualDisplay.DisplayContentState.ACTIVE
        // Static UI zero-wait fast path: if the virtual display ALREADY has a valid non-black ACTIVE frame
        // and no UI action was dispatched in the last 500ms, return immediately (0ms)!
        if (hasValidActiveFrame && !hasRecentUiAction) {
            return vd
        }
        val effectiveTimeoutMs = timeoutMs.coerceAtMost(90L)
        val a11yAlreadyUpdated = actionTs > 0L && lastUiChangeEventAtMs.get() >= actionTs
        val sinceMs = if (hasRecentUiAction) actionTs else (now - 1_500L).coerceAtLeast(0L)
        val prevHash = if (hasRecentUiAction && !a11yAlreadyUpdated) lastActionPixelHash.get() else 0L
        val freshOk = runCatching {
            vd.waitForFreshFrameResultSince(
                actionTimestampMs = sinceMs,
                previousPixelHash = prevHash,
                requireVisualDelta = hasRecentUiAction && !a11yAlreadyUpdated && prevHash != 0L,
                timeoutMs = effectiveTimeoutMs,
            ).fresh
        }.getOrDefault(false)
        if (!freshOk && !vd.isSecureProtected && !vd.isAlive() && vd.confirmedLost) {
            val healed = if (isIsolatedPoolSlot) {
                slotRespawnProvider?.invoke(vd, "stale_ai_capture")
            } else {
                respawnVirtualDisplayPreservingTask(vd, "stale_ai_capture")
            }
            // An isolated read started on the old display. Never pair its node tree with
            // the replacement's pixels. Only a new capturePage can rebind that driver.
            if (healed != null && !isIsolatedPoolSlot) {
                runCatching { healed.waitForFreshFrameSince(android.os.SystemClock.uptimeMillis() - 100L, 0L, 650L) }
                return healed
            }
        }
        return vd
    }

    // Never recreate a lost display or fall back to the main phone between app launches.
    internal fun stillOnDisplay(id:Int):Boolean =
        if(requiresBoundDisplay || shouldUseVirtualDisplay()) activeVirtualDisplay()?.displayId==id else activeLocalBgDisplayId()==id

    fun activeVirtualDisplay(): SolVirtualDisplay? {
        val onMain = isOnMainLooper()
        if (isIsolatedPoolSlot && pinnedVirtualDisplayProvider == null) return null
        pinnedVirtualDisplayProvider?.let { provider ->
            val pinned = provider()?.takeIf {
                it.displayId > Display.DEFAULT_DISPLAY && connectedTo(it) &&
                    (if (onMain) it.aliveCached else it.isAlive())
            } ?: return null
            val w = pinned.width
            val h = pinned.height
            cachedVirtualDisplaySpec = "${w}×${h} · ${pinned.dpi}dpi"
            if (!onMain) {
                registerVirtualDisplayInputGeometry(pinned)
            }
            return pinned
        }
        val current = virtualDisplay ?: return null
        val alive = (onMain && current.aliveCached) || current.isAlive()
        if (!alive || !currentAndVerified(current)) {
            if (current.confirmedLost) {
                if (onMain) bgReconnectScope.launch { releaseVirtualDisplayIfCurrent(current) }
                else releaseVirtualDisplayIfCurrent(current)
            }
            return null
        }
        val w = current.width
        val h = current.height
        cachedVirtualDisplaySpec = "${w}×${h} · ${current.dpi}dpi"
        if (!onMain) {
            registerVirtualDisplayInputGeometry(current)
        }
        return current
    }

    /**
     * Strict Display-0 Isolation Gate for isolated multi-virtual-screen pool slots:
     * Invokes `slotBeforeActionGate` and returns a non-null failure message if an isolated pool slot's
     * VirtualDisplay is null/dead — blocking ALL Display-0 fallbacks across every `OsDriverPort` method!
     */
    private suspend fun requireIsolatedSlotVdOrFail(allowEnsure: Boolean = false): Pair<SolVirtualDisplay?, String?> {
        if (isIsolatedPoolSlot) {
            slotBeforeActionGate?.invoke()
        }
        val vd = if (allowEnsure) {
            if (shouldUseVirtualDisplay()) ensureVirtualDisplay() else activeVirtualDisplay()
        } else {
            activeOrReconnectVirtualDisplay()
        }
        if (requiresBoundDisplay && vd == null) {
            return null to "执行失败：当前独立虚拟屏未就绪或已断开，已阻止回退主屏"
        }
        if (vd != null && !allowEnsure && ai.sol.next.BuildConfig.SOL_CODEX_MOBILE && wechatBinding(vd) == null) {
            return null to VirtualWechat.UNVERIFIED
        }
        return vd to null
    }

    private fun wechatBinding(vd: SolVirtualDisplay): VirtualWechat.Binding? =
        VirtualWechat.binding(helperHub.runShellCommand(VirtualWechat.STATE + vd.displayId))

    /**
     * Returns the live virtual display, lazily creating one via [ensureVirtualDisplay] whenever
     * `backgroundVirtualDisplay` is enabled and `bgHelper` is connected so tasks that don't start
     * with `openApp` still default to the Background Virtual Display. If the helper briefly dropped
     * mid-task, silently reconnects (rate-limited) and restores the 1:1 virtual display.
     */
    private suspend fun activeOrReconnectVirtualDisplay(): SolVirtualDisplay? {
        // Only the owning slot may rebind its display after a disconnect.
        if (isIsolatedPoolSlot) return activeVirtualDisplay()
        activeVirtualDisplay()?.let { return it }
        if (shouldUseVirtualDisplay()) {
            ensureVirtualDisplay()?.let { return it }
        }
        if (settings.backgroundVirtualDisplay.value && !helperHub.connected.value) {
            if (trySilentReconnectHelper()) {
                return ensureVirtualDisplay()
            }
        }
        return activeVirtualDisplay()
    }

    override fun consumeDisplaySwitchSignal(): String? = pendingDisplaySwitchNotice.getAndSet(null)

    private val _virtualAudioMuted = MutableStateFlow(false)
    val virtualAudioMuted: StateFlow<Boolean> = _virtualAudioMuted.asStateFlow()
    private val _virtualAudioNotice = MutableStateFlow("")
    val virtualAudioNotice: StateFlow<String> = _virtualAudioNotice.asStateFlow()

    suspend fun toggleVirtualDisplayAudioMute(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val vd = activeVirtualDisplay() ?: return@withContext false to "当前未运行后台虚拟屏"
        if (!helperHub.connected.value) return@withContext false to "未连接虚拟屏助手"
        vd.audio.toggle(app, bgReconnectScope, !_virtualAudioMuted.value)
    }

    fun releaseVirtualDisplay(stopLocalScreen: Boolean = false) =
        releaseVirtualDisplayIfCurrent(expected = null, stopLocalScreen = stopLocalScreen)

    private fun releaseVirtualDisplayIfCurrent(expected: SolVirtualDisplay?, stopLocalScreen: Boolean = false) {
        val old = synchronized(displayLock) {
            if (!displayBinding.canRelease(expected)) return
            virtualDisplay.also {
                // Track old BEFORE clearing virtualDisplay so detachVirtualDirectSurface() routes Surface
                // release onto old's glThread instead of releasing synchronously on Main mid-blit!
                if (it != null) closingVirtualDisplays.add(it)
                displayBinding.current = null
            }
        }
        var oldDestroyHandled = false
        try {
            val onMain = isOnMainLooper()
            // Immediately invalidate ONLY the released Virtual Display's element caches, game veto & A11y handles
            // so sibling Multi-Screen VirtualDisplays remain 100% isolated and untouched!
            old?.let {
                SolOsAccessibilityService.clearDisplayState(it.displayId)
                SolGameRuntimeClassifier.clearDisplay(it.displayId)
                shellPrunedNodesByDisplay.remove(it.displayId)
                shellExpandedElementsByDisplay.remove(it.displayId)
                lastSnapshotWasGameCanvasByDisplay.remove(it.displayId)
                syncDisplayGameVetoAsync(it.displayId, false)
            }
            bindVirtualDisplayStateForwarder(null)
            _virtualAudioMuted.value = false
            if (holdingGameVdKeepAlive) {
                holdingGameVdKeepAlive = false
                runCatching { SolBgTaskService.stop(app, VD_GAME_KEEPALIVE_TOKEN) }
            }
            invalidateTreeCache(clearSom = true)
            if (stopLocalScreen) {
                if (old != null) {
                    oldDestroyHandled = true
                    if (onMain) {
                        bgReconnectScope.launch(Dispatchers.IO) {
                            try {
                                runCatching { old.destroy() }
                            } finally {
                                closingVirtualDisplays.remove(old)
                            }
                        }
                    } else {
                        try {
                            runCatching { old.destroy() }
                        } finally {
                            closingVirtualDisplays.remove(old)
                        }
                    }
                }
                runCatching { localVirtualScreen?.stop() }
                SolDualMindTelemetry.global.setBackgroundDisplayActive(false, "")
                onVirtualStateChanged(false, "")
                return
            }
            if (old != null) {
                val fallbackPkg = lastVirtualTopPkg
                val localVs = localVirtualScreen
                val hasLocalLive = localVs != null && localVs.hasLiveCapture()
                if (onMain) {
                    if (hasLocalLive) {
                        onVirtualFramesSource(localVs!!.liveFrames)
                        val label = if (localVs.state.value.isTrueOffscreen) "后台独立屏幕" else "本地独立屏幕"
                        SolDualMindTelemetry.global.setBackgroundDisplayActive(true, label)
                        onVirtualStateChanged(true, label)
                    } else {
                        handlesInvalidatedOnMain = true
                        val initialNotice =
                            "[DISPLAY_SWITCHED_TO_MAIN] 后台虚拟屏已断开并切换至主屏（原后台应用=${fallbackPkg.ifBlank { "未知" }}），" +
                                "旧画面元素编号与坐标已全部清空失效，请先重新获取主屏画面或重新打开目标应用后再操作！"
                        pendingDisplaySwitchNotice.set(initialNotice)
                        onVirtualFramesSource(null)
                        SolDualMindTelemetry.global.setBackgroundDisplayActive(false)
                        onVirtualStateChanged(false, "")
                        oldDestroyHandled = true
                        bgReconnectScope.launch(Dispatchers.IO) {
                            try {
                                val prevPkg = runCatching { old.topPackage() }.getOrDefault("").ifBlank { fallbackPkg }
                                if (prevPkg.isNotBlank() && prevPkg != fallbackPkg) {
                                    pendingDisplaySwitchNotice.compareAndSet(
                                        initialNotice,
                                        "[DISPLAY_SWITCHED_TO_MAIN] 后台虚拟屏已断开并切换至主屏（原后台应用=$prevPkg），" +
                                            "旧画面元素编号与坐标已全部清空失效，请先重新获取主屏画面或重新打开目标应用后再操作！",
                                    )
                                }
                                runCatching { old.destroy() }
                            } finally {
                                closingVirtualDisplays.remove(old)
                            }
                        }
                        return
                    }
                    oldDestroyHandled = true
                    bgReconnectScope.launch(Dispatchers.IO) {
                        try {
                            runCatching { old.topPackage() }
                            runCatching { old.destroy() }
                        } finally {
                            closingVirtualDisplays.remove(old)
                        }
                    }
                    return
                }
                oldDestroyHandled = true
                val prevPkg = try {
                    runCatching { old.topPackage() }.getOrDefault("").ifBlank { fallbackPkg }
                } finally {
                    try {
                        runCatching { old.destroy() }
                    } finally {
                        closingVirtualDisplays.remove(old)
                    }
                }
                if (hasLocalLive) {
                    onVirtualFramesSource(localVs!!.liveFrames)
                    val label = if (localVs.state.value.isTrueOffscreen) "后台独立屏幕" else "本地独立屏幕"
                    SolDualMindTelemetry.global.setBackgroundDisplayActive(true, label)
                    onVirtualStateChanged(true, label)
                    return
                }
                handlesInvalidatedOnMain = true
                pendingDisplaySwitchNotice.set(
                    "[DISPLAY_SWITCHED_TO_MAIN] 后台虚拟屏已断开并切换至主屏（原后台应用=${prevPkg.ifBlank { "未知" }}），" +
                        "旧画面元素编号与坐标已全部清空失效，请先重新获取主屏画面或重新打开目标应用后再操作！",
                )
                onVirtualFramesSource(null)
                SolDualMindTelemetry.global.setBackgroundDisplayActive(false)
                onVirtualStateChanged(false, "")
                return
            }
            val localVs = localVirtualScreen
            if (localVs != null && localVs.hasLiveCapture()) {
                onVirtualFramesSource(localVs.liveFrames)
                val label = if (localVs.state.value.isTrueOffscreen) "后台独立屏幕" else "本地独立屏幕"
                SolDualMindTelemetry.global.setBackgroundDisplayActive(true, label)
                onVirtualStateChanged(true, label)
            }
        } finally {
            if (old != null && !oldDestroyHandled) {
                closingVirtualDisplays.remove(old)
            }
        }
    }

    fun setInteractivePreview(active: Boolean) {
        virtualPreviewInteractive = active
        activeVirtualDisplay()?.setInteractive(active)
    }

    fun setVirtualPhoneInteractive(active: Boolean) {
        setInteractivePreview(active)
    }

    fun setVirtualDisplayInteractive(active: Boolean) {
        setInteractivePreview(active)
    }

    fun setVirtualPreviewHidden(hidden: Boolean) {
        activeVirtualDisplay()?.setPreviewVisible(!hidden)
    }

    private fun isOnMainLooper(): Boolean =
        android.os.Looper.myLooper() == android.os.Looper.getMainLooper()

    /**
     * Secondary-display Accessibility gesture dispatch (`GestureDescription.Builder.setDisplayId`)
     * was introduced in Android 11 (API 30 / `Build.VERSION_CODES.R`). On Android 10 (API 29),
     * forwarding a local secondary-display PiP gesture to Accessibility silently drops `displayId`
     * and injects onto Display 0, so report secondary-display local PiP as non-interactive on API < 30!
     */
    private fun isolatedInteractiveLocalDisplayIdOrNull(): Int? {
        if (requiresBoundDisplay) return null
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return null
        return localVirtualScreen?.isolatedVirtualDisplayIdOrNull()
    }

    fun isVirtualPhoneTouchInteractive(): Boolean =
        activeVirtualDisplay() != null || isolatedInteractiveLocalDisplayIdOrNull() != null

    fun hasShellVirtualDisplay(): Boolean = activeVirtualDisplay() != null

    fun canMoveVirtualPhoneToMain(): Boolean = activeVirtualDisplay() != null

    fun isVirtualDisplaySecureProtected(): Boolean = activeVirtualDisplay()?.isSecureProtected == true

    fun activeVirtualDisplayStatusBanner(): String? = activeVirtualDisplay()?.statusBanner

    fun activeVirtualDisplayStateFlow(): StateFlow<SolVirtualDisplay.DisplayContentState> =
        virtualDisplayState

    fun tapVirtualPhone(xNorm: Int, yNorm: Int): Boolean {
        val vd = activeVirtualDisplay()
        if (vd != null) {
            invalidateTreeCache()
            if (isOnMainLooper()) {
                executeSafely(livePipTouchExecutor) {
                    runCatching { vd.injectTapNorm(xNorm, yNorm) }
                    refreshTopPackageAsync(vd)
                }
                return true
            }
            val ok = vd.injectTapNorm(xNorm, yNorm)
            refreshTopPackageAsync(vd)
            return ok
        }
        // NEVER dispatch expanded PiP taps onto Display 0 (including API 29 where A11y lacks setDisplayId!).
        val isolatedId = isolatedInteractiveLocalDisplayIdOrNull() ?: return false
        val a11y = SolOsAccessibilityService.instance ?: return false
        bgReconnectScope.launch {
            runCatching { a11y.performTapNorm(xNorm, yNorm, isolatedId) }
        }
        return true
    }

    /** Sub-pixel 1:1 fraction tap directly from expanded PiP with ZERO intermediate rounding and ZERO UI thread block. */
    fun tapVirtualPhoneFraction(xFrac: Float, yFrac: Float): Boolean {
        val vd = activeVirtualDisplay()
        if (vd != null) {
            invalidateTreeCache()
            if (isOnMainLooper()) {
                executeSafely(livePipTouchExecutor) {
                    runCatching { vd.injectTapFraction(xFrac, yFrac) }
                    refreshTopPackageAsync(vd)
                }
                return true
            }
            val ok = vd.injectTapFraction(xFrac, yFrac)
            refreshTopPackageAsync(vd)
            return ok
        }
        return tapVirtualPhone(
            (xFrac.coerceIn(0f, 1f) * 999f).roundToInt(),
            (yFrac.coerceIn(0f, 1f) * 999f).roundToInt(),
        )
    }

    fun longPressVirtualPhoneFraction(xFrac: Float, yFrac: Float, durationMs: Long = 750L): Boolean {
        val vd = activeVirtualDisplay()
        if (vd != null) {
            invalidateTreeCache()
            if (isOnMainLooper()) {
                executeSafely(livePipTouchExecutor) {
                    runCatching { vd.injectLongPressFraction(xFrac, yFrac, durationMs) }
                    refreshTopPackageAsync(vd)
                }
                return true
            }
            val ok = vd.injectLongPressFraction(xFrac, yFrac, durationMs)
            refreshTopPackageAsync(vd)
            return ok
        }
        val isolatedId = isolatedInteractiveLocalDisplayIdOrNull() ?: return false
        val a11y = SolOsAccessibilityService.instance ?: return false
        val nx = (xFrac.coerceIn(0f, 1f) * 999f).roundToInt()
        val ny = (yFrac.coerceIn(0f, 1f) * 999f).roundToInt()
        bgReconnectScope.launch {
            runCatching { a11y.performLongPressNorm(nx, ny, durationMs, isolatedId) }
        }
        return true
    }

    fun dragVirtualPhoneFraction(
        x1Frac: Float,
        y1Frac: Float,
        x2Frac: Float,
        y2Frac: Float,
        holdMs: Long = 0L,
        moveMs: Long = 420L,
        settleMs: Long = 120L,
    ): Boolean {
        val vd = activeVirtualDisplay()
        if (vd != null) {
            invalidateTreeCache()
            if (isOnMainLooper()) {
                executeSafely(livePipTouchExecutor) {
                    runCatching { vd.injectDragFraction(x1Frac, y1Frac, x2Frac, y2Frac, holdMs, moveMs, settleMs) }
                    refreshTopPackageAsync(vd)
                }
                return true
            }
            val ok = vd.injectDragFraction(x1Frac, y1Frac, x2Frac, y2Frac, holdMs, moveMs, settleMs)
            refreshTopPackageAsync(vd)
            return ok
        }
        val isolatedId = isolatedInteractiveLocalDisplayIdOrNull() ?: return false
        val a11y = SolOsAccessibilityService.instance ?: return false
        val x1 = (x1Frac.coerceIn(0f, 1f) * 999f).roundToInt()
        val y1 = (y1Frac.coerceIn(0f, 1f) * 999f).roundToInt()
        val x2 = (x2Frac.coerceIn(0f, 1f) * 999f).roundToInt()
        val y2 = (y2Frac.coerceIn(0f, 1f) * 999f).roundToInt()
        bgReconnectScope.launch {
            runCatching { a11y.performDragNorm(x1, y1, x2, y2, holdMs, moveMs, settleMs, isolatedId) }
        }
        return true
    }

    fun swipeVirtualPhone(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 320L): Boolean {
        val vd = activeVirtualDisplay()
        if (vd != null) {
            invalidateTreeCache()
            if (isOnMainLooper()) {
                executeSafely(livePipTouchExecutor) {
                    runCatching { vd.injectSwipeNorm(x1, y1, x2, y2, durationMs) }
                    refreshTopPackageAsync(vd)
                }
                return true
            }
            val ok = vd.injectSwipeNorm(x1, y1, x2, y2, durationMs)
            refreshTopPackageAsync(vd)
            return ok
        }
        val isolatedId = isolatedInteractiveLocalDisplayIdOrNull() ?: return false
        val a11y = SolOsAccessibilityService.instance ?: return false
        bgReconnectScope.launch {
            runCatching { a11y.performSwipeNorm(x1, y1, x2, y2, durationMs, isolatedId) }
        }
        return true
    }

    /** Sub-pixel 1:1 fraction swipe directly from expanded PiP with ZERO intermediate rounding and ZERO UI thread block. */
    fun swipeVirtualPhoneFraction(
        x1Frac: Float,
        y1Frac: Float,
        x2Frac: Float,
        y2Frac: Float,
        durationMs: Long = 320L,
    ): Boolean {
        val vd = activeVirtualDisplay()
        if (vd != null) {
            invalidateTreeCache()
            if (isOnMainLooper()) {
                executeSafely(livePipTouchExecutor) {
                    runCatching { vd.injectSwipeFraction(x1Frac, y1Frac, x2Frac, y2Frac, durationMs) }
                    refreshTopPackageAsync(vd)
                }
                return true
            }
            val ok = vd.injectSwipeFraction(x1Frac, y1Frac, x2Frac, y2Frac, durationMs)
            refreshTopPackageAsync(vd)
            return ok
        }
        return swipeVirtualPhone(
            (x1Frac.coerceIn(0f, 1f) * 999f).roundToInt(),
            (y1Frac.coerceIn(0f, 1f) * 999f).roundToInt(),
            (x2Frac.coerceIn(0f, 1f) * 999f).roundToInt(),
            (y2Frac.coerceIn(0f, 1f) * 999f).roundToInt(),
            durationMs,
        )
    }

    /** Strict FIFO 144Hz (6.94ms) real-time live-touch streaming for enlarged PiP held joysticks & continuous drags (zero UI block, zero per-event Binder isAlive). */
    fun commitVirtualPhoneLiveTouch(active: Boolean, xFrac: Float, yFrac: Float): Boolean {
        val vd = (pinnedVirtualDisplayProvider?.invoke() ?: virtualDisplay)
            ?.takeIf { it.aliveCached && connectedTo(it) }
            ?: return false
        invalidateTreeCache()
        recordActionDispatched(vd)
        val nx = if (active) (xFrac.coerceIn(0f, 1f) * 999f) else -1f
        val ny = if (active) (yFrac.coerceIn(0f, 1f) * 999f) else -1f
        val mask = if (active) 0b001 else 0
        if (isOnMainLooper()) {
            executeSafely(livePipTouchExecutor) {
                val t0 = System.nanoTime()
                runCatching { vd.commitTouchFrameNorm(mask, nx, ny, -1f, -1f, -1f, -1f) }
                ai.sol.next.os.SolAdpfEngine.reportHotWork(System.nanoTime() - t0)
            }
            return true
        }
        val t0 = System.nanoTime()
        return vd.commitTouchFrameNorm(mask, nx, ny, -1f, -1f, -1f, -1f).also {
            ai.sol.next.os.SolAdpfEngine.reportHotWork(System.nanoTime() - t0)
        }
    }

    /**
     * Strict single-thread FIFO 144Hz (6.94ms) 5-pointer sub-pixel game touch streaming for Enlarged PiP.
     * Forwards normalized upright fractions (`0f..1f`) and 4-state touch protocol (`0=DOWN, 1=MOVE, 2=UP, 3=CANCEL`)
     * directly into `SolVirtualDisplay.commitMultiTouchFrameNorm` with zero per-event Binder `isAlive()` IPC.
     */
    fun commitVirtualPhoneMultiTouch(
        pointerIds: IntArray,
        xFracs: FloatArray,
        yFracs: FloatArray,
        states: IntArray,
        count: Int,
    ): Boolean {
        val vd = (pinnedVirtualDisplayProvider?.invoke() ?: virtualDisplay)
            ?.takeIf { it.aliveCached && connectedTo(it) }
            ?: return false
        if(count !in 0..5 || pointerIds.size<count || xFracs.size<count || yFracs.size<count ||
            states.size<count || (0 until count).any { states[it] !in 0..3 ||
                states[it] < 2 && (!xFracs[it].isFinite() || !yFracs[it].isFinite()) }) {
            releaseVirtualPhoneLiveTouch()
            return false
        }
        val ids=pointerIds.copyOf(count)
        val xs=xFracs.copyOf(count)
        val ys=yFracs.copyOf(count)
        val actions=states.copyOf(count)
        val move=count>0 && actions.all { it==1 }
        if(!move)invalidateTreeCache()
        val observed=vd.viewportFlow.value
        return liveFrames.offer(vd,ids,observed?.rotation ?: -1,move) {
            val t0=System.nanoTime()
            if(!vd.aliveCached || !connectedTo(vd) || observed!=vd.viewportFlow.value ||
                (pinnedVirtualDisplayProvider?.invoke() ?: virtualDisplay)!==vd)vd.releaseTouchFrame()
            else vd.commitMultiTouchFrameNorm(ids,xs,ys,actions,count)
            ai.sol.next.os.SolAdpfEngine.reportHotWork(System.nanoTime()-t0)
        }
    }

    /** Guaranteed FIFO release of any live pointer held by [commitVirtualPhoneLiveTouch] or [commitVirtualPhoneMultiTouch]. */
    fun releaseVirtualPhoneLiveTouch() {
        val vd = pinnedVirtualDisplayProvider?.invoke() ?: virtualDisplay ?: return
        liveFrames.offer(vd,IntArray(0),-1,false) { vd.releaseTouchFrame() }
    }

    private val _virtualDirectGpuActive = MutableStateFlow(false)
    val virtualDirectGpuActive: StateFlow<Boolean> = _virtualDirectGpuActive.asStateFlow()
    private val previewSurfaceLock = Any()
    @Volatile
    private var attachedPreviewSurface: Surface? = null
    @Volatile
    private var attachedPreviewWidth: Int = 0
    @Volatile
    private var attachedPreviewHeight: Int = 0

    /** Cached Set-of-Mark visual element map (`#V1..#V28`) from the most recent `os_see_screen`, tagged by displayId. */
    private val cachedSomElements = ConcurrentHashMap<Int, SomElement>()
    @Volatile
    private var cachedSomDisplayId: Int = -1
    private val pendingDisplaySwitchNotice = java.util.concurrent.atomic.AtomicReference<String?>(null)
    @Volatile
    private var handlesInvalidatedOnMain: Boolean = false
    @Volatile
    private var lastVirtualTopPkg: String = ""

    /** Returns the last known external package active on the virtual display for multi-turn task continuity. */
    fun lastKnownExternalVirtualPackage(): String {
        val pkg = lastVirtualTopPkg.trim()
        return if (pkg.isNotEmpty() && pkg != app.packageName) pkg else ""
    }

    fun attachVirtualDirectSurface(surface: Surface, width: Int = 0, height: Int = 0): Boolean {
        if (!surface.isValid || width <= 0 || height <= 0) return false
        return synchronized(previewSurfaceLock) {
            val vd = activeVirtualDisplay() ?: return@synchronized false
            attachedPreviewSurface = surface
            attachedPreviewWidth = width
            attachedPreviewHeight = height
            val ok = vd.attachDirectSurface(surface, width, height)
            if (!ok) {
                if (attachedPreviewSurface === surface) {
                    attachedPreviewSurface = null
                    attachedPreviewWidth = 0
                    attachedPreviewHeight = 0
                }
                _virtualDirectGpuActive.value = false
            }
            ok
        }
    }

    fun resizeVirtualDirectSurface(width: Int, height: Int, expected: Surface? = null) {
        if (width <= 0 || height <= 0) return
        synchronized(previewSurfaceLock) {
            if (expected != null && attachedPreviewSurface !== expected) return
            attachedPreviewWidth = width
            attachedPreviewHeight = height
            activeVirtualDisplay()?.resizeDirectSurface(width, height, expected)
        }
    }

    fun detachVirtualDirectSurface(
        surface: Surface? = null,
        releaseSurfaceAfterDetach: Boolean = false,
        onReleased: (() -> Unit)? = null,
    ) {
        val (matchedCurrent, vd) = synchronized(previewSurfaceLock) {
            val matched = surface == null || attachedPreviewSurface === surface
            if (matched) {
                attachedPreviewSurface = null
                attachedPreviewWidth = 0
                attachedPreviewHeight = 0
            }
            val activeVd = activeVirtualDisplay()
            val closingMatch = if (surface != null) {
                closingVirtualDisplays.firstOrNull { it.attachedDirectSurfaceSnapshot()?.first === surface }
            } else {
                null
            }
            val resolvedVd = when {
                closingMatch != null -> closingMatch
                surface != null && activeVd != null && activeVd.attachedDirectSurfaceSnapshot()?.first === surface -> activeVd
                surface != null && activeVd != null && closingVirtualDisplays.isNotEmpty() -> closingVirtualDisplays.firstOrNull() ?: activeVd
                activeVd != null -> activeVd
                else -> closingVirtualDisplays.firstOrNull()
            }
            matched to resolvedVd
        }
        if (vd != null) {
            vd.detachDirectSurface(
                surface = surface,
                releaseSurfaceAfterDetach = releaseSurfaceAfterDetach,
                onReleased = onReleased,
            )
            if (matchedCurrent) {
                _virtualDirectGpuActive.value = false
            }
        } else {
            if (releaseSurfaceAfterDetach && surface != null) runCatching { surface.release() }
            runCatching { onReleased?.invoke() }
            if (matchedCurrent) {
                _virtualDirectGpuActive.value = false
            }
        }
    }

    fun backVirtualPhone(): Boolean {
        val vd = activeVirtualDisplay()
        if (vd != null) {
            invalidateTreeCache()
            if (isOnMainLooper()) {
                executeSafely(livePipTouchExecutor) {
                    runCatching { vd.injectBack() }
                    refreshTopPackageAsync(vd)
                }
                return true
            }
            val ok = vd.injectBack()
            refreshTopPackageAsync(vd)
            return ok
        }
        // NEVER invoke GLOBAL_ACTION_BACK on Display 0 in no-ADB mode (that folds the PiP itself!).
        return false
    }

    fun bringVirtualPhoneToFront(): Boolean {
        val vd = activeVirtualDisplay() ?: return false
        val ok = vd.moveToMainScreen()
        if (ok) {
            invalidateTreeCache()
            refreshTopPackageAsync(vd)
        }
        return ok
    }

    fun refreshVirtualDisplayFrame() {
        val vd = activeVirtualDisplay()
        if (vd != null) {
            vd.requestImmediateFrame()
        } else {
            localVirtualScreen?.refreshPreviewFrame()
        }
    }

    /**
     * Pulls up the Background Independent Virtual Display strictly OFFSCREEN for Task Mode (`任务模式`),
     * NEVER kicking the user off Display 0 and NEVER creating a broken zero-frame placeholder display
     * when neither Wireless ADB nor MediaProjection is active.
     */
    suspend fun ensureTaskVirtualDisplaySilent(expandWhenReady: Boolean = false): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (helperHub.connected.value) {
            val vd = ensureVirtualDisplay()
            if (vd != null) {
                if (expandWhenReady) {
                    virtualPreviewInteractive = true
                    vd.setInteractive(true)
                } else {
                    vd.setInteractive(virtualPreviewInteractive)
                }
                val top = vd.topPackage().ifBlank { "后台虚拟屏" }
                onVirtualStateChanged(true, top)
                SolDualMindTelemetry.global.setBackgroundDisplayActive(true, top)
                return@withContext true to "后台独立虚拟屏 #${vd.displayId} 已就绪，任务将在虚拟屏独立运行"
            }
        }
        val localVs = localVirtualScreen
        if (localVs != null && localVs.hasLiveCapture()) {
            onVirtualFramesSource(localVs.liveFrames)
            onVirtualStateChanged(true, "后台独立虚拟屏")
            SolDualMindTelemetry.global.setBackgroundDisplayActive(true, "后台独立虚拟屏")
            return@withContext true to "免ADB后台独立虚拟屏已就绪"
        }
        false to "任务模式已开启 · 连接无线调试可解锁 100% 后台独立虚拟屏"
    }

    suspend fun testVirtualDisplay(): String = testVirtualDisplay(virtualPreviewSource.value)

    internal suspend fun testVirtualDisplay(expected: PreviewSource?): String = withContext(Dispatchers.IO) {
        val changed = "虚拟屏或连接已变化，或画面受保护。请核对当前屏幕。"
        // Only an unbound test may provision a screen. A PiP click belongs to the displayed
        // instance, even if a replacement receives the same Android display number.
        if (expected != null && (virtualPreviewSource.value !== expected || !helperHub.connected.value))
            return@withContext changed
        if (helperHub.connected.value) {
            val vd = if (expected != null) {
                virtualDisplay?.takeIf { it.liveFrames === expected.frames && it.isAlive() }
                    ?: return@withContext changed
            } else ensureVirtualDisplay() ?: return@withContext "创建后台虚拟屏失败，请重试。"
            fun ownsDisplay() = currentAndVerified(vd) && !vd.isSecureProtected &&
                (expected == null || virtualPreviewSource.value === expected)
            if (!ownsDisplay()) return@withContext changed
            vd.setInteractive(true)
            if (!ownsDisplay()) return@withContext changed
            val launched = vd.startUri(Settings.ACTION_SETTINGS, null) ||
                (!ai.sol.next.BuildConfig.SOL_CODEX_MOBILE && ownsDisplay() && vd.startApp("com.android.settings"))
            delay(350L)
            if (!ownsDisplay()) return@withContext changed
            val top = vd.topPackage().trim()
            val dimensions = "${vd.width}×${vd.height}"
            synchronized(displayLock) {
                if (!ownsDisplay()) return@withContext changed
                onVirtualStateChanged(true, top)
                SolDualMindTelemetry.global.setBackgroundDisplayActive(true, top)
            }
            if (launched && top != "com.android.settings")
                return@withContext "已请求打开系统设置，尚未核实虚拟屏 #${vd.displayId} 的前台应用。"
            return@withContext if (launched) {
                "后台虚拟屏 #${vd.displayId} 已激活（$dimensions），正在后台运行「系统设置」，主屏完全不受打扰。"
            } else {
                "后台虚拟屏 #${vd.displayId} 已创建，但启动测试页返回异常。"
            }
        }
        if (expected != null) return@withContext changed
        val localVs = localVirtualScreen
        if (localVs != null) {
            if (!localVs.hasLiveCapture()) {
                localVs.startHeadlessIndependentDisplay()
            }
            val ch = localVs.launchIntentInBackground(Intent(Settings.ACTION_SETTINGS), preferFreeform = true)
            if (ch == SolLocalVirtualScreen.LaunchChannel.INDEPENDENT_OFFSCREEN && localVs.hasLiveCapture()) {
                onVirtualFramesSource(localVs.liveFrames)
                delay(350L)
                val stillAlive = localVs.hasLiveCapture() && localVs.isolatedVirtualDisplayIdOrNull() != null
                if (stillAlive) {
                    val hasFrame = localVs.liveFrames.value != null
                    onVirtualStateChanged(true, "com.android.settings")
                    SolDualMindTelemetry.global.setBackgroundDisplayActive(true, "com.android.settings")
                    return@withContext if (hasFrame) {
                        "🟢 本地免ADB后台独立虚拟屏 #${localVs.activeIndependentDisplayId()} 已激活并输出实时画面，正在后台运行「系统设置」。"
                    } else {
                        "🟡 本地免ADB后台独立屏 #${localVs.activeIndependentDisplayId()} 已启动「系统设置」，但当前系统尚未输出截屏帧（连接无线调试可解锁完整虚拟屏与触控）。"
                    }
                }
            }
            // Do NOT fake a live virtual-display PiP when the app opened in freeform or main display!
            onVirtualFramesSource(null)
            onVirtualStateChanged(false, "")
            SolDualMindTelemetry.global.setBackgroundDisplayActive(false, "")
            return@withContext when (ch) {
                SolLocalVirtualScreen.LaunchChannel.HARMONY_MINI_FREEFORM ->
                    "🟡 当前 ROM 限制免ADB后台离屏，已用系统自由小窗打开「系统设置」（未产生独立虚拟屏画面；连接无线调试可解锁 100% 独立后台虚拟屏）"
                else ->
                    "当前 ROM 限制免ADB跨屏启动，已在主屏打开「系统设置」（未创建独立虚拟屏；开启无线调试后可解锁 100% 后台独立屏）"
            }
        }
        "后台手机助手尚未连接，请先开启无线调试或免ADB本地虚拟屏。"
    }

    // -------------------------------------------------------------------------
    // OsDriverPort implementation
    // -------------------------------------------------------------------------

    override fun isConnected(): Boolean =
        if (isIsolatedPoolSlot) activeVirtualDisplay() != null
        else helperHub.connected.value ||
            SolOsAccessibilityService.instance != null ||
            localVirtualScreen?.isActive() == true

    override fun isBackgroundDisplayActive(): Boolean =
        activeVirtualDisplay() != null || localVirtualScreen?.isActive() == true

    override fun isZeroAnimationActive(): Boolean =
        _zeroAnimationActive.value

    override fun currentFrameSignature(): String {
        val signature = activeVirtualDisplay()?.currentFrameSignature().orEmpty()
        if (requiresBoundDisplay || signature.isNotEmpty()) return signature
        return localVirtualScreen?.currentFrameSignature().orEmpty()
    }

    override fun supportsOcrCoordinateClick(): Boolean = true

    private fun readVirtualForeground(vd: SolVirtualDisplay): String {
        val top = vd.topPackage()
        if (top.isNotBlank()) onVirtualStateChanged(true, top)
        return top
    }

    // activeVirtualDisplay() already validates the worker, display binding, helper
    // connection and liveness. On WeChat it also checks the requested profile.
    // Re-resolving it for each predicate would repeat the same IPCs.
    internal fun isCliForeground(expected: SolVirtualDisplay, pkg: String): Boolean =
        isIsolatedPoolSlot && pkg.isNotBlank() && expected.displayId > Display.DEFAULT_DISPLAY &&
            activeVirtualDisplay() === expected && !expected.isSecureProtected &&
            readVirtualForeground(expected) == pkg && !expected.isSecureProtected

    override fun currentForegroundPackage(): String {
        val vd = activeVirtualDisplay()
        if (vd != null) {
            val top = readVirtualForeground(vd)
            if (top.isNotBlank()) return top
        }
        // A previous package is not evidence that a resumed slot is still in it.
        if (requiresBoundDisplay) return ""
        val localBgId = activeLocalBgDisplayId()
        if (localBgId > Display.DEFAULT_DISPLAY) {
            val bgPkg = SolOsAccessibilityService.instance?.rootOnDisplay(localBgId)?.packageName?.toString()
            if (!bgPkg.isNullOrBlank()) return bgPkg
        }
        val a11yFg = SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay()
            ?.takeIf { it.isNotBlank() }
            ?: SolOsAccessibilityService.foregroundPkg.value.takeIf { it.isNotBlank() }
        if (!a11yFg.isNullOrBlank()) return a11yFg
        return systemApi.queryLatestForegroundPackageViaUsageStats()
    }

    /**
     * Event-Driven Adaptive UI Settle Engine (180–260ms typical early-exit instead of 900ms blind sleeps!):
     * - Wakes immediately on A11y UI events, then polls ultra-fast 64-bit frame dHash + A11y fingerprint every 80ms.
     * - Exits the exact instant UI has changed from `(prevFrameDHash, prevTreeFp)` AND held steady for
     *   `steadyTicksRequired` consecutive ticks (`2 × 80ms = 160ms` steady state).
     */
    suspend fun awaitAdaptiveUiSettle(
        displayId: Int,
        prevFrameDHash: String = "",
        prevTreeFp: String = "",
        maxWaitMs: Long = 950L,
        pollIntervalMs: Long = 80L,
        steadyTicksRequired: Int = 2,
    ): Long = withContext(Dispatchers.IO) {
        val t0 = android.os.SystemClock.uptimeMillis()
        val deadline = t0 + maxWaitMs.coerceIn(120L, 1_800L)
        val a11y = SolOsAccessibilityService.instance
        val vd = activeVirtualDisplay()?.takeIf { it.displayId == displayId }

        var sawChange = prevFrameDHash.isEmpty() && prevTreeFp.isEmpty()
        var lastDHash = prevFrameDHash
        var lastFp = prevTreeFp
        var steadyTicks = 0

        if (a11y != null) {
            val woke = awaitUiChangeEvent(displayId, minOf(pollIntervalMs, maxWaitMs))
            if (woke) sawChange = true
        }

        while (android.os.SystemClock.uptimeMillis() < deadline) {
            val curDHash = vd?.currentFrameSignature()?.takeLast(16).orEmpty()
            val curFp = a11y?.captureLiveStateFingerprint(displayId).orEmpty()

            val movedFromPrev = (prevFrameDHash.isNotEmpty() && curDHash.isNotEmpty() &&
                ai.sol.next.core.graph.SolActionContractVerifier.dHashHammingDistance(prevFrameDHash, curDHash) >= 2) ||
                (prevTreeFp.isNotEmpty() && curFp.isNotEmpty() && curFp != prevTreeFp)
            if (movedFromPrev) sawChange = true

            val frameSteady = curDHash.isEmpty() || lastDHash.isEmpty() ||
                ai.sol.next.core.graph.SolActionContractVerifier.dHashHammingDistance(lastDHash, curDHash) <= 1
            val treeSteady = curFp.isEmpty() || lastFp.isEmpty() || curFp == lastFp

            if (sawChange && frameSteady && treeSteady) {
                steadyTicks++
                if (steadyTicks >= steadyTicksRequired) break
            } else {
                steadyTicks = 0
            }
            lastDHash = curDHash
            lastFp = curFp

            val remaining = deadline - android.os.SystemClock.uptimeMillis()
            if (remaining <= 0L) break
            delay(minOf(pollIntervalMs, remaining))
        }
        (android.os.SystemClock.uptimeMillis() - t0).coerceAtLeast(1L)
    }

    override suspend fun awaitForegroundChange(timeoutMs: Long) {
        val vd = activeVirtualDisplay()
        val displayId = vd?.displayId ?: activeLocalBgDisplayId()
        if (isIsolatedPoolSlot && displayId <= Display.DEFAULT_DISPLAY) return
        val action = pendingVisualRead.getAndSet(null)
        if (isIsolatedPoolSlot && vd != null &&
            action?.pendingFor(vd.inputObservation, android.os.SystemClock.uptimeMillis()) == true) {
            action.awaitRead(vd.frameSequence, if (_zeroAnimationActive.value) 16L else 28L,
                sample = { vd.changedPixels(action) },
                ordinary = { awaitAccessibilityOrSettle(displayId, timeoutMs) })
        } else awaitAccessibilityOrSettle(displayId, timeoutMs)
    }

    private suspend fun awaitAccessibilityOrSettle(displayId: Int, timeoutMs: Long) {
        if (SolOsAccessibilityService.instance != null && !isFastGameCanvasActive()) {
            val deadline = android.os.SystemClock.uptimeMillis() + timeoutMs.coerceIn(50L, 1_500L)
            val ownPkg = app.packageName
            while (true) {
                val remaining = deadline - android.os.SystemClock.uptimeMillis()
                if (remaining <= 0L) break
                val ev = withTimeoutOrNull(remaining) {
                    SolOsAccessibilityService.uiEvents.first {
                        (it.displayId == displayId || it.displayId == -1) &&
                            it.pkg != "com.android.systemui" &&
                            (it.pkg != ownPkg || it.eventType == android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
                    }
                } ?: break
                val curFg = currentForegroundPackage()
                if (curFg.isNotBlank() && curFg != ownPkg && curFg != "com.android.systemui") {
                    delay(if (_zeroAnimationActive.value) 16L else 28L) // Fast post-event layout settle
                    break
                }
                if (ev.pkg == ownPkg) continue
            }
        } else {
            val vd = activeVirtualDisplay()?.takeIf { it.displayId == displayId }
            awaitAdaptiveUiSettle(
                displayId = displayId,
                prevFrameDHash = vd?.currentFrameSignature()?.takeLast(16).orEmpty(),
                prevTreeFp = SolOsAccessibilityService.instance?.captureLiveStateFingerprint(displayId).orEmpty(),
                maxWaitMs = timeoutMs.coerceIn(120L, 1_500L),
            )
        }
    }

    internal fun isNativeRead(goal:String)=systemApi.isNativeRead(goal)
    internal suspend fun directRead(goal:String)=systemApi.localRead(goal)

    // The general resolver can start activities without a display or fall back
    // to the foreground. Route non-reads through the slot's normal UI actions.
    override suspend fun tryDirectSystemApi(userIntent: String): DirectSystemApiOutcome? =
        if (isIsolatedPoolSlot && SolSystemReadIntent.parse(userIntent.trim()) == null) null
        else systemApi.tryDirectResolve(userIntent)

    override suspend fun systemApi(op: String, domain: String, value: Int?): String =
        when (op.trim().lowercase()) {
            "control" -> runSystemAdminAction(domain, value)
            else -> systemApi.query(domain.split(',', '+', ' ', '、').filter { it.isNotBlank() })
        }

    override suspend fun runSystemShell(command: String): String = withContext(Dispatchers.IO) {
        val clean = command.trim()
        if (clean.isEmpty()) return@withContext "执行失败：系统命令不能为空"
        if (!isSafeReadOnlyShellCommand(clean)) {
            return@withContext "执行失败：安全策略已拦截该 Shell 指令（仅允许安全的只读系统查询命令，拒绝任意修改或破坏性指令）"
        }
        var res = helperHub.runShellCommand(clean)
        if (res == null && trySilentReconnectHelper(blockForResult = true)) {
            res = helperHub.runShellCommand(clean)
        }
        if (res == null) {
            return@withContext "执行失败：当前未连接系统后台助手"
        }
        if (res.first == 0) {
            if (res.second.isBlank()) "系统查询执行成功：$clean" else res.second.take(1_600)
        } else {
            "执行失败 (exit=${res.first})：${res.second.take(400)}"
        }
    }

    override suspend fun awaitSettledAndReadScreen(previousSignature: String, maxWaitMs: Long): String =
        withContext(Dispatchers.IO) {
            val (vd, slotErr) = requireIsolatedSlotVdOrFail()
            if (slotErr != null) return@withContext slotErr
            val zeroAnim = _zeroAnimationActive.value
            if (vd != null) {
                val wait = VirtualFrameWait(maxWaitMs, android.os.SystemClock::uptimeMillis)
                // Avoid double-waiting after openApp/openDeepLink when a fresh post-launch tree is already settled!
                val nowUptime = android.os.SystemClock.uptimeMillis()
                val curSig = vd.currentFrameSignature()
                val hit = cachedTree
                if (hit != null && hit.displayId == vd.displayId &&
                    (nowUptime - hit.capturedAtMs) <= 120L &&
                    hasMeaningfulUiTree(hit.summary) &&
                    (previousSignature.isEmpty() || curSig.isEmpty() || curSig != previousSignature)
                ) {
                    return@withContext hit.summary
                }
                val a11y = SolOsAccessibilityService.instance
                if (a11y != null) {
                    // Optimization #3B: Event-driven Accessibility state machine (zero blind sleep!).
                    // Wakes the exact millisecond TYPE_WINDOW_STATE_CHANGED / TYPE_WINDOW_CONTENT_CHANGED fires.
                    val capMs = if (zeroAnim) 120L else 240L
                    val burstDrainMs = if (zeroAnim) 16L else 24L
                    val wokeFirst = awaitUiChangeEvent(vd.displayId, wait.untilElapsed(if (zeroAnim) 75L else 120L))
                    if (wokeFirst) {
                        awaitUiChangeEvent(vd.displayId, minOf(burstDrainMs, wait.untilElapsed(capMs)))
                    }
                    var bestDump = a11y.dumpUiGraphForDisplay(vd.displayId, vd.width, vd.height)
                    if (!wokeFirst && !hasMeaningfulUiTree(bestDump)) {
                        val rem = wait.untilElapsed(capMs)
                        if (rem > 15L && awaitUiChangeEvent(vd.displayId, rem)) {
                            val next = a11y.dumpUiGraphForDisplay(vd.displayId, vd.width, vd.height)
                            if (hasMeaningfulUiTree(next)) bestDump = next
                        }
                    }
                    if (hasMeaningfulUiTree(bestDump)) {
                        if (isIsolatedPoolSlot && pinnedVirtualDisplayProvider?.invoke() !== vd)
                            return@withContext "执行失败：目标屏幕已切换，请重新读取画面。"
                        val result = "mode=background_virtual_display\n$bestDump"
                        cachedTree = CachedTreeEntry(vd.displayId, vd.currentFrameSignature(), android.os.SystemClock.uptimeMillis(), result)
                        refreshTopPackageAsync(vd)
                        return@withContext result
                    }
                }
                // On SOL_CODEX_MOBILE use Skydive's zero-alloc 8x8 luminance grid ripple-immune settle
                // instead of heavy BEV occupancy bitmap locks.
                if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) {
                    val rem = wait.remaining(maxWaitMs.coerceIn(120L, SkydiveFrameGrid.FASTEST_MAX_WAIT_MS))
                    if (rem >= 30L) {
                        val (baseHash, baseGrid) = vd.captureLumaBaseline()
                        vd.skydiveSettle(
                            beforeHash = baseHash,
                            beforeGrid = baseGrid,
                            minWaitMs = SkydiveFrameGrid.FASTEST_MIN_WAIT_MS,
                            quietWindowMs = SkydiveFrameGrid.FASTEST_QUIET_WINDOW_MS,
                            maxWaitMs = rem,
                        )
                    }
                    if (isIsolatedPoolSlot && pinnedVirtualDisplayProvider?.invoke() !== vd)
                        return@withContext "执行失败：目标屏幕已切换，请重新读取画面。"
                    return@withContext readVirtualDisplaySummarySuspend(vd)
                }
                // Accessibility, motion analysis and signature stability share the caller's budget.
                // Re-analyzing the same publication cannot prove that the screen has settled.
                if (wait.remaining() > 0L) vd.requestImmediateFrame()
                val motion = VirtualFrameWait(wait.remaining(if (zeroAnim) 130L else maxWaitMs), android.os.SystemClock::uptimeMillis)
                var bevSettled = false
                var analyzed = -1L
                var triedDismiss = false
                while (motion.remaining() > 0L && wait.remaining() > 0L) {
                    val seq = vd.frameSequence.value
                    if (seq == analyzed) break
                    analyzed = seq
                    val bev = vd.withPinnedLivePreview { liveBmp ->
                        ai.sol.next.kernel.SolNativeKernel.analyzeBevOccupancy(liveBmp)
                    }
                    if (bev != null) {
                        if (!triedDismiss && bev.modalEmergence >= 0.68f) {
                            triedDismiss = true
                            runCatching { dismissTransientSplashPopups(vd) }
                        }
                        if (bev.settled) {
                            bevSettled = true
                            break
                        }
                        delay(minOf(wait.remaining(), motion.remaining(bev.recommendedWaitMs.coerceIn(24L, 75L))))
                    } else {
                        break
                    }
                }
                val remaining = wait.remaining(if (zeroAnim) 90L else 140L)
                if (!bevSettled && remaining >= 60L) {
                    vd.awaitFrameSettled(previousSignature = previousSignature, maxWaitMs = remaining)
                }
                if (isIsolatedPoolSlot && pinnedVirtualDisplayProvider?.invoke() !== vd)
                    return@withContext "执行失败：目标屏幕已切换，请重新读取画面。"
                return@withContext readVirtualDisplaySummarySuspend(vd)
            }
            val a11y = SolOsAccessibilityService.instance ?: return@withContext "OS 驱动未连接"
            val localBgId = activeLocalBgDisplayId()
            val recentLaunch = (android.os.SystemClock.uptimeMillis() - lastActivityLaunchUptimeMs) <= 1_500L
            val maxCap = when {
                recentLaunch -> maxOf(maxWaitMs, 650L).coerceAtMost(900L)
                zeroAnim -> 180L
                else -> 450L
            }
            val cap = maxWaitMs.coerceIn(45L, maxCap)
            val deadline = android.os.SystemClock.uptimeMillis() + cap
            awaitUiChangeEvent(localBgId, minOf(cap, if (zeroAnim) 95L else 220L))
            if (localBgId > Display.DEFAULT_DISPLAY) {
                val st = localVirtualScreen?.state?.value
                val bgDump = a11y.dumpUiGraphForDisplay(localBgId, st?.width ?: 720, st?.height ?: 1600)
                if (hasMeaningfulUiTree(bgDump)) {
                    handlesInvalidatedOnMain = false
                    return@withContext "mode=harmony_offscreen_virtual_display\n$bgDump"
                }
            }
            var dump = a11y.dumpUiGraph()
            while (android.os.SystemClock.uptimeMillis() < deadline &&
                (!hasMeaningfulUiTree(dump) || dump.contains("pkg=com.android.systemui") || dump == "当前无活动窗口")
            ) {
                val rem = (deadline - android.os.SystemClock.uptimeMillis()).coerceAtMost(180L)
                if (rem <= 20L) break
                awaitUiChangeEvent(localBgId, rem)
                val next = a11y.dumpUiGraph()
                if (hasMeaningfulUiTree(next) && !next.contains("pkg=com.android.systemui")) {
                    dump = next
                    break
                }
            }
            if (dump.isNotBlank() && dump != "当前无活动窗口" && dump != "OS 驱动未连接") {
                handlesInvalidatedOnMain = false
            }
            dump
        }

    override suspend fun scrollFindClick(query: String, maxScrolls: Int): String = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isEmpty()) return@withContext "未找到目标：关键词为空"
        val tries = maxScrolls.coerceIn(1, 8)
        val (vd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) return@withContext slotErr
        val targetDisplayId = vd?.displayId ?: activeLocalBgDisplayId()
        for (attempt in 0..tries) {
            val res = clickText(clean)
            if (!res.startsWith("未找到") && !res.startsWith("后台虚拟屏未找到") && !res.startsWith("OS 驱动未连接")) {
                return@withContext if (attempt == 0) res else "已自动滚动 $attempt 次并直击：$res"
            }
            if (attempt < tries) {
                invalidateTreeCache()
                val a11y = SolOsAccessibilityService.instance
                val beforeFp = a11y?.captureLiveStateFingerprint(targetDisplayId).orEmpty()
                val beforeFrame = vd?.currentFrameSignature().orEmpty()
                val scrolledNative = a11y?.performGroundedScrollOnDisplay(targetDisplayId, "down") == true
                val settleCap = if (_zeroAnimationActive.value) 110L else 200L
                if (scrolledNative) {
                    awaitUiChangeEvent(targetDisplayId, settleCap)
                }
                val afterNativeFp = a11y?.captureLiveStateFingerprint(targetDisplayId).orEmpty()
                val afterNativeFrame = vd?.currentFrameSignature().orEmpty()
                val nativeMoved = scrolledNative && (
                    (beforeFp.isNotEmpty() && afterNativeFp != beforeFp) ||
                        (beforeFrame.isNotEmpty() && afterNativeFrame != beforeFrame)
                    )
                if (!nativeMoved) {
                    performControlledScrollDrag("down")
                    if (!awaitUiChangeEvent(targetDisplayId, settleCap)) {
                        delay(if (_zeroAnimationActive.value) 40L else 70L)
                    }
                    val postDragFp = a11y?.captureLiveStateFingerprint(targetDisplayId).orEmpty()
                    val postDragFrame = vd?.currentFrameSignature().orEmpty()
                    val dragMoved = (beforeFp.isNotEmpty() && postDragFp != beforeFp) ||
                        (beforeFrame.isNotEmpty() && ai.sol.next.core.graph.SolActionContractVerifier.dHashHammingDistance(beforeFrame, postDragFrame) >= 2) ||
                        (beforeFp.isEmpty() && beforeFrame.isEmpty())
                    if (!dragMoved) {
                        return@withContext "已到达列表底部边缘，未找到包含「$clean」的控件（共滚动 ${attempt + 1} 次）"
                    }
                }
            }
        }
        "未找到包含「$clean」的控件（已自动本地滚动查找 $tries 次）"
    }

    override suspend fun waitForText(text: String, timeoutMs: Long): String = withContext(Dispatchers.IO) {
        val clean = text.trim()
        if (clean.isEmpty()) return@withContext "等待关键词为空"
        val (vd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) return@withContext slotErr
        val cap = timeoutMs.coerceIn(200L, 4_000L)
        val initial = readUiGraphSummarySuspend()
        if (initial.contains(clean, ignoreCase = true)) {
            return@withContext "已等到「$clean」出现\n[屏幕]\n${initial.take(900)}"
        }
        val targetDisplayId = vd?.displayId ?: activeLocalBgDisplayId()
        val deadline = android.os.SystemClock.uptimeMillis() + cap
        val hasA11y = SolOsAccessibilityService.instance != null
        while (true) {
            val remaining = deadline - android.os.SystemClock.uptimeMillis()
            if (remaining <= 0L) break
            if (hasA11y) {
                val woke = awaitUiChangeEvent(targetDisplayId, remaining.coerceAtMost(350L))
                val dump = readUiGraphSummarySuspend()
                if (dump.contains(clean, ignoreCase = true)) {
                    return@withContext "⚡ 事件驱动秒命中「$clean」\n[屏幕]\n${dump.take(900)}"
                }
                if (!woke && android.os.SystemClock.uptimeMillis() >= deadline) break
            } else {
                delay(minOf(60L, remaining))
                val dump = readUiGraphSummarySuspend()
                if (dump.contains(clean, ignoreCase = true)) {
                    return@withContext "已等到「$clean」出现\n[屏幕]\n${dump.take(900)}"
                }
            }
        }
        "等待「$clean」超时 (${cap}ms)"
    }

    override fun capabilitySummary(): String {
        val shellOk = if (helperHub.connected.value) "uid2000=ON" else "uid2000=OFF"
        val a11yOk = if (SolOsAccessibilityService.instance != null) "a11y=ON" else "a11y=OFF"
        val bgOk = when {
            activeVirtualDisplay() != null -> "bgScreen=ACTIVE"
            shouldUseVirtualDisplay() -> "bgScreen=READY"
            activeLocalBgDisplayId() > Display.DEFAULT_DISPLAY -> "bgScreen=HARMONY_OFFSCREEN#${activeLocalBgDisplayId()}"
            localVirtualScreen?.hasLiveCapture() == true -> "bgScreen=LOCAL_PROJECTION"
            localVirtualScreen?.isActive() == true -> "bgScreen=LOCAL_SANDBOX"
            else -> "bgScreen=MAIN"
        }
        val rom = ai.sol.next.os.SolRomAdapter.detect()
        return "$shellOk, $a11yOk, $bgOk, rom=${rom.family.name}, fg=${currentForegroundPackage().ifBlank { "unknown" }}"
    }

    private fun currentScreenBucket(): String {
        val vd = activeVirtualDisplay()
        if (vd != null) return foldableTracker.bucketKeyFor(vd.width, vd.height, vd.displayId)
        val localBgId = activeLocalBgDisplayId()
        if (localBgId > Display.DEFAULT_DISPLAY) {
            val st = localVirtualScreen?.state?.value
            return foldableTracker.bucketKeyFor(st?.width ?: 720, st?.height ?: 1600, localBgId)
        }
        val dm = app.resources.displayMetrics
        return foldableTracker.bucketKeyFor(dm.widthPixels, dm.heightPixels, Display.DEFAULT_DISPLAY)
    }

    override fun currentFoldableScreenBucket(): String = currentScreenBucket()

    override fun readActivityAndHierarchyHash(): Triple<String, String, String> {
        val vd = activeVirtualDisplay()
        if (requiresBoundDisplay && vd == null) {
            return Triple("", "", "")
        }
        val dispId = vd?.displayId ?: activeLocalBgDisplayId()
        SolOsAccessibilityService.instance?.readActivityAndHierarchyHash(dispId)?.let { (pkg, act, hash) ->
            if (hash.isNotEmpty()) return Triple(pkg, act, hash)
        }
        val pkg = currentForegroundPackage()
        val act = if (isIsolatedPoolSlot) "" else SolOsAccessibilityService.foregroundActivity.value
        val summary = cachedTree?.takeIf { !isIsolatedPoolSlot || it.displayId == dispId }?.summary.orEmpty()
        val hash = if (summary.isNotBlank()) {
            shellHierarchyHash(pkg, act, summary)
        } else ""
        return Triple(pkg, act, hash)
    }

    override suspend fun clickByResourceIdOrTopology(resourceId: String, relativeTopology: String): Boolean =
        withContext(Dispatchers.IO) {
            invalidateTreeCache()
            val (vd, slotErr) = requireIsolatedSlotVdOrFail()
            if (slotErr != null) return@withContext false
            val dispId = vd?.displayId ?: activeLocalBgDisplayId()
            SolOsAccessibilityService.instance?.performClickByResourceIdOrTopology(dispId, resourceId, relativeTopology) == true
        }

    override fun negativeSampleSummary(): String = negativeStore.summaryLine()

    private suspend fun captureLiveBitmapForPerception(
        preferFullResolution: Boolean = false, snapshotDisplay: SolVirtualDisplay? = null,
    ): Pair<Bitmap, Boolean>? {
        val rawVd = snapshotDisplay ?: activeVirtualDisplay()
        if (rawVd != null) {
            val vd = ensureFreshFrameBeforeCapture(rawVd, timeoutMs = 140L)
            if (preferFullResolution) {
                val full = vd.latestFullBitmapCopy()
                if (full != null) return full to true
            }
            val pinnedCopy = vd.withPinnedLivePreview { preview ->
                if (!preview.isRecycled && preview.width > 0 && preview.height > 0) {
                    runCatching { preview.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                } else {
                    null
                }
            }
            if (pinnedCopy != null && !pinnedCopy.isRecycled) return pinnedCopy to true
            val full = vd.latestFullBitmapCopy()
            if (full != null) return full to true
            return null
        }
        if (requiresBoundDisplay) return null
        localVirtualScreen?.peekLatestFrameCopy()?.let { return it to true }
        SolOsAccessibilityService.instance?.captureRawBitmap()?.let { return it to true }
        return null
    }

    private suspend fun buildVisualBoxesForBitmap(
        bmp: Bitmap,
        highRes: Boolean = false,
    ): Triple<List<ai.sol.next.core.graph.SolHybridPerceptionFusion.VisualBox>, String, Long> {
        // 1. Optional fast OmniParser-v2.0 (skip JPEG encode completely when no OmniParser endpoint is configured!)
        val mesh = meshProvider()
        if (mesh != null && mesh.hasOmniParserEndpoint()) {
            val b64Pair = runCatching { SolVisionEngine.encodeCompactImageBase64(bmp, quality = 74) }.getOrNull()
            if (b64Pair != null) {
                val omni = withTimeoutOrNull(480L) {
                    runCatching { mesh.parseUiWithOmniParser(b64Pair.first, maxElements = 56) }.getOrNull()
                }
                if (omni != null && omni.ok && omni.elements.isNotEmpty()) {
                    val boxes = omni.elements.mapIndexed { idx, el ->
                        val id = if (el.id > 0) el.id else (idx + 1)
                        ai.sol.next.core.graph.SolHybridPerceptionFusion.VisualBox(
                            id = id,
                            kind = el.kind.ifBlank { "ui" },
                            role = el.role,
                            text = el.text,
                            xNorm = el.cx.coerceIn(0, 999),
                            yNorm = el.cy.coerceIn(0, 999),
                            conf = el.conf,
                        )
                    }
                    cachedSomElements.clear()
                    cachedSomDisplayId = activeVirtualDisplay()?.displayId ?: activeLocalBgDisplayId()
                    boxes.forEach { b ->
                        cachedSomElements[b.id] = SomElement(
                            id = b.id,
                            label = b.text.ifBlank { b.role.ifBlank { b.kind } }.take(32),
                            xNorm = b.xNorm,
                            yNorm = b.yNorm,
                        )
                    }
                    return Triple(boxes, omni.engine.ifBlank { "OmniParser-v2.0" }, omni.latencyMs)
                }
            }
        }
        // 2. 100% Standalone Built-in Device Path: fast 960p inline OCR (~120ms) or 1600p explicit reground!
        val ocrMaxSide = if (highRes) 1600 else 960
        val ocrRes = withTimeoutOrNull(if (highRes) 750L else 420L) { SolVisionEngine.analyzeOcrBoxes(bmp, maxSide = ocrMaxSide) }
            ?: return Triple(emptyList(), "Local-${ocrMaxSide}p-SoM", 0L)
        val (ocrBoxes, ocrMs) = ocrRes
        val boxes = ocrBoxes.take(40).mapIndexed { idx, b ->
            ai.sol.next.core.graph.SolHybridPerceptionFusion.VisualBox(
                id = idx + 1,
                kind = "ocr",
                role = "text",
                text = b.text,
                xNorm = b.xNorm.coerceIn(0, 999),
                yNorm = b.yNorm.coerceIn(0, 999),
                conf = 0.90,
            )
        }
        if (boxes.isNotEmpty()) {
            cachedSomElements.clear()
            cachedSomDisplayId = activeVirtualDisplay()?.displayId ?: activeLocalBgDisplayId()
            boxes.forEach { b ->
                cachedSomElements[b.id] = SomElement(
                    id = b.id,
                    label = b.text.take(32),
                    xNorm = b.xNorm,
                    yNorm = b.yNorm,
                )
            }
        }
        return Triple(boxes, "Local-1600p-SoM", ocrMs)
    }

    private suspend fun fuseSparseTreeIfNeeded(treeSummary: String, pkg: String): String {
        if (!ai.sol.next.core.graph.SolHybridPerceptionFusion.isSparseOrCanvasTree(treeSummary, pkg)) {
            return treeSummary
        }
        val cap = captureLiveBitmapForPerception() ?: return treeSummary
        val (bmp, shouldRecycle) = cap
        return try {
            val (boxes, engine, ms) = buildVisualBoxesForBitmap(bmp)
            if (boxes.isEmpty()) treeSummary
            else ai.sol.next.core.graph.SolHybridPerceptionFusion.fuseTreeWithVisualBoxes(
                treeSummary = treeSummary,
                visualBoxes = boxes,
                engineTag = engine,
                latencyMs = ms,
            )
        } finally {
            if (shouldRecycle && !bmp.isRecycled) bmp.recycle()
        }
    }

    override fun readUiGraphSummary(): String {
        // Guard against Main-looper runBlocking deadlocks: if called synchronously on Main thread,
        // return fast in-memory Accessibility tree directly without blocking on OCR/Binder!
        if (isOnMainLooper()) {
            val vd = activeVirtualDisplay()
            if (vd != null) {
                val hit = cachedTree
                if (hit != null && hit.displayId == vd.displayId) return hit.summary
                val a11yDump = SolOsAccessibilityService.instance?.dumpUiGraphForDisplay(vd.displayId, vd.inputWidth, vd.inputHeight)
                if (!a11yDump.isNullOrBlank()) return "mode=background_virtual_display\n$a11yDump"
                return "mode=background_virtual_display display=${vd.displayId} screen=${vd.inputWidth}x${vd.inputHeight}"
            }
            if (requiresBoundDisplay) {
                return "执行失败：当前独立虚拟屏未就绪或已断开，已阻止回退主屏"
            }
            return SolOsAccessibilityService.instance?.dumpUiGraph() ?: "OS 驱动未连接"
        }
        return runCatching {
            runBlocking(Dispatchers.IO) { readUiGraphSummarySuspend() }
        }.getOrElse {
            if (requiresBoundDisplay) {
                "执行失败：当前独立虚拟屏未就绪或已断开，已阻止回退主屏"
            } else {
                SolOsAccessibilityService.instance?.dumpUiGraph() ?: "OS 驱动未连接"
            }
        }
    }

    private suspend fun readUiGraphSummarySuspend(): String {
        // Never spawn an empty black VirtualDisplay just to read the screen; only use an already-active display!
        val vd = activeVirtualDisplay()
        if (requiresBoundDisplay && vd == null) {
            return "执行失败：当前独立虚拟屏未就绪或已断开，已阻止回退主屏"
        }
        if (vd != null) {
            val sig = vd.currentFrameSignature()
            val now = android.os.SystemClock.uptimeMillis()
            val hit = cachedTree
            if (hit != null && hit.displayId == vd.displayId &&
                sig.isNotEmpty() && hit.frameSig == sig && (now - hit.capturedAtMs) <= 350L
            ) {
                return hit.summary
            }
            refreshTopPackageAsync(vd)
            val top = vd.topPackage()
            val vdInW = vd.inputWidth
            val vdInH = vd.inputHeight
            val a11yDump = SolOsAccessibilityService.instance?.dumpUiGraphForDisplay(vd.displayId, vdInW, vdInH)
            if (hasMeaningfulUiTree(a11yDump)) {
                val base = "mode=background_virtual_display\n$a11yDump"
                val fused = withTimeoutOrNull(850L) { fuseSparseTreeIfNeeded(base, top) } ?: base
                cachedTree = CachedTreeEntry(vd.displayId, sig, now, fused)
                return fused
            }
            val shellDirectTree = readShellUiTreePruned(vd.displayId, vdInW, vdInH, vd)
            if (hasMeaningfulUiTree(shellDirectTree)) {
                val base = "mode=background_virtual_display\n$shellDirectTree"
                val fused = withTimeoutOrNull(850L) { fuseSparseTreeIfNeeded(base, top) } ?: base
                cachedTree = CachedTreeEntry(vd.displayId, sig, now, fused)
                return fused
            }
            val ocrSummary = withTimeoutOrNull(900L) { readVirtualDisplayOcrBoxesSummary(vd, top) }
            if (!ocrSummary.isNullOrBlank()) {
                cachedTree = CachedTreeEntry(vd.displayId, sig, now, ocrSummary)
                return ocrSummary
            }
            if (!a11yDump.isNullOrBlank()) {
                return "mode=background_virtual_display\n$a11yDump"
            }
            return "mode=background_virtual_display display=${vd.displayId} foreground=$top screen=${vd.width}x${vd.height}\n(未解析到文字树，请调用 os_see_screen 查看视觉画面)"
        }
        val localBgId = activeLocalBgDisplayId()
        if (localBgId > Display.DEFAULT_DISPLAY) {
            val st = localVirtualScreen?.state?.value
            val bgA11y = SolOsAccessibilityService.instance?.dumpUiGraphForDisplay(
                localBgId,
                st?.width ?: 720,
                st?.height ?: 1600,
            )
            if (hasMeaningfulUiTree(bgA11y)) {
                handlesInvalidatedOnMain = false
                return "mode=harmony_offscreen_virtual_display\n$bgA11y"
            }
        }
        val mainA11y = SolOsAccessibilityService.instance?.dumpUiGraph()
        val fgPkg = currentForegroundPackage()
        if (hasMeaningfulUiTree(mainA11y)) {
            handlesInvalidatedOnMain = false
            val base = mainA11y!!
            return if (ai.sol.next.core.graph.SolHybridPerceptionFusion.isSparseOrCanvasTree(base, fgPkg)) {
                withTimeoutOrNull(850L) { fuseSparseTreeIfNeeded(base, fgPkg) } ?: base
            } else {
                base
            }
        }
        if (helperHub.connected.value) {
            val (rw, rh, _) = resolveVirtualDisplayMetrics()
            val directMain = readShellUiTreePruned(Display.DEFAULT_DISPLAY, rw, rh)
            if (hasMeaningfulUiTree(directMain)) {
                handlesInvalidatedOnMain = false
                return directMain!!
            }
        }
        if (!mainA11y.isNullOrBlank() && mainA11y != "当前无活动窗口") {
            handlesInvalidatedOnMain = false
        }
        return mainA11y ?: "OS 驱动未连接"
    }

    private suspend fun readVirtualDisplaySummarySuspend(vd: SolVirtualDisplay): String {
        val top = vd.topPackage()
        if (top.isNotBlank()) onVirtualStateChanged(true, top)
        val vdInW = vd.inputWidth
        val vdInH = vd.inputHeight
        val a11yDump = SolOsAccessibilityService.instance?.dumpUiGraphForDisplay(vd.displayId, vdInW, vdInH)
        if (hasMeaningfulUiTree(a11yDump)) {
            return fuseSparseTreeIfNeeded("mode=background_virtual_display\n$a11yDump", top)
        }
        val shellDirectTree = readShellUiTreePruned(vd.displayId, vdInW, vdInH, vd)
        if (hasMeaningfulUiTree(shellDirectTree)) {
            return fuseSparseTreeIfNeeded("mode=background_virtual_display\n$shellDirectTree", top)
        }
        // Tier 2 (~90ms): Live GPU frame 1600p dark-mode OCR / OmniParser with clickable [#V] coordinates
        val ocrSummary = readVirtualDisplayOcrBoxesSummary(vd, top)
        if (!ocrSummary.isNullOrBlank()) {
            return ocrSummary
        }
        if (!a11yDump.isNullOrBlank()) {
            return "mode=background_virtual_display\n$a11yDump"
        }
        return "mode=background_virtual_display display=${vd.displayId} foreground=$top screen=${vd.width}x${vd.height}\n(未解析到文字树，请调用 os_see_screen 查看视觉画面)"
    }

    private suspend fun readVirtualDisplayOcrBoxesSummary(vd: SolVirtualDisplay, topPkg: String): String? {
        val isGame = isGameOnVirtualDisplay(vd)
        val fullFirst = if (isGame) vd.latestFullBitmapCopy() else null
        val pinnedPreviewCopy = if (fullFirst == null) {
            vd.withPinnedLivePreview { preview ->
                if (!preview.isRecycled && preview.width > 0 && preview.height > 0) {
                    runCatching { preview.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                } else {
                    null
                }
            }
        } else null
        val bmp = fullFirst ?: pinnedPreviewCopy ?: vd.latestFullBitmapCopy() ?: return null
        val ocrResult = try {
            val targetMaxSide = SolVisionEngine.computeOptimalScreenshotMaxSide(bmp.width, bmp.height, isGame)
            withTimeoutOrNull(650L) {
                SolVisionEngine.analyzeOcrBoxes(bmp, maxSide = targetMaxSide, highRecall = isGame)
            }
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        } ?: return null
        val (boxes, ocrMs) = ocrResult
        val ocrLines = SolVisionEngine.formatOcrBoxesForSummary(boxes, maxLines = 36)
        if (ocrLines.isBlank()) return null
        return buildString {
            appendLine("mode=background_virtual_display display=${vd.displayId} foreground=$topPkg screen=${vd.width}x${vd.height} ocrMs=$ocrMs")
            append(ocrLines)
        }.trim()
    }

    private suspend fun readCurrentDHashHex(): String {
        val vd = activeVirtualDisplay()
        if (vd != null) {
            val sig = vd.currentFrameSignature()
            if (sig.length >= 16) return sig.takeLast(16)
        }
        val cap = captureLiveBitmapForPerception() ?: return ""
        val (bmp, shouldRecycle) = cap
        return try {
            ai.sol.next.kernel.SolNativeKernel.analyzeBitmapZeroCopy(bmp)?.signatureHex.orEmpty()
        } finally {
            if (shouldRecycle && !bmp.isRecycled) bmp.recycle()
        }
    }

    override suspend fun tap(xNorm: Int, yNorm: Int): String = withContext(Dispatchers.IO) {
        invalidateTreeCache()
        val (vd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) return@withContext slotErr
        if (vd!=null && (!vd.alignFirstGesture() || activeVirtualDisplay()!==vd))
            return@withContext "执行失败：窗口或方向已变化，请重新读取画面。"
        if (vd == null && handlesInvalidatedOnMain) {
            return@withContext consumeDisplaySwitchSignal()
                ?: "执行失败：[DISPLAY_SWITCHED_TO_MAIN] 后台虚拟屏已断开并切换至主屏，旧坐标已失效，请先重新获取画面后再点击。"
        }
        val a11y = if (vd == null) awaitAccessibilityReady() else SolOsAccessibilityService.instance
        if (vd == null && a11y == null) return@withContext "OS 驱动未连接"

        val (pkg, act, _) = readActivityAndHierarchyHash()
        val targetDisp = vd?.displayId ?: activeLocalBgDisplayId()
        // Zero-Accessibility OpenGL/Unity/Cocos/Mini-Game Canvas: run closed-loop <25ms dual-scale
        // post-tap visual delta verification (`160x160` ROI + `320px` global + ambient VFX subtraction
        // + automatic `input -d` / `±14px` micro-offset self-healing on zero-delta taps!).
        if (isFastGameCanvasActive(pkg)) {
            val (_, detail) = dispatchVerifiedGameTap(vd, a11y, targetDisp, xNorm, yNorm, pkgHint = pkg)
            return@withContext detail
        }
        val bucket = currentScreenBucket()
        val ctx = ai.sol.next.core.graph.SolActionContractVerifier.ActionContext(
            pkg = pkg,
            activity = act,
            screenBucket = bucket,
            targetKey = "tap_${xNorm}_${yNorm}",
        )
        val outcome = contractVerifier.verifyTapAndBreakDeadlock(
            xNorm = xNorm,
            yNorm = yNorm,
            priorZeroDeltaStreak = tapZeroDeltaStreak.get(),
            ctx = ctx,
            settleMs = 0L, // Event-driven settle handled directly below inside performTap (wakes in ~15ms, up to 140ms for One UI!)
            exec = object : ai.sol.next.core.graph.SolActionContractVerifier.TapExecutors {
                override suspend fun performTap(xNorm: Int, yNorm: Int): Boolean {
                    val dispatched = if (vd != null) {
                        val ok = tapVdCoordImeSafe(vd, xNorm, yNorm)
                        refreshTopPackageAsync(vd)
                        ok
                    } else {
                        val res = a11y?.performTapNorm(xNorm, yNorm, targetDisp).orEmpty()
                        !res.contains("失败") && !res.contains("未连接")
                    }
                    if (dispatched) {
                        awaitUiChangeEvent(targetDisp, if (_zeroAnimationActive.value) 65L else 140L)
                    }
                    return dispatched
                }
                // Zero-cost frame dHash from live VirtualDisplay GPU ring buffer (< 1µs); NEVER burn +400ms on Display-0 double screenshots!
                override suspend fun readFrameDHashHex(): String = vd?.currentFrameSignature()?.takeLast(16).orEmpty()
                override suspend fun readTreeSignature(): String =
                    a11y?.captureLiveStateFingerprint(targetDisp)?.takeIf { it.isNotBlank() }
                        ?: readActivityAndHierarchyHash().third
                override suspend fun forceVisualReground(): String = forceVisualRegroundSummary()
                override suspend fun tryDismissModal(): Boolean =
                    if (vd != null) dismissBlockingPopupOnVd(vd)
                    else (a11y != null && dismissBlockingPopupOnDisplay(a11y, targetDisp))
                override suspend fun tryScrollForward(): Boolean =
                    if (vd != null) {
                        if (isGameOnVirtualDisplay(vd)) {
                            false
                        } else {
                            SolOsAccessibilityService.instance?.performScrollOnDisplay(vd.displayId, forward = true) == true
                        }
                    } else {
                        a11y?.performScrollOnDisplay(targetDisp, forward = true) == true
                    }
                // Never silently press BACK behind the LLM's back during a tap; let modal dismiss + scroll + visual reground recover safely!
                override suspend fun tryNavigateBack(): Boolean = false
                override suspend fun tryDeepLinkReroute(): String? = null
            },
        )
        if (outcome.verified) {
            tapZeroDeltaStreak.set(0)
        } else if (outcome.winningMethod == "HARD_BREAKAWAY") {
            tapZeroDeltaStreak.set(0)
        } else if (outcome.winningMethod == "TAP_ZERO_DELTA_WARN") {
            tapZeroDeltaStreak.incrementAndGet()
        }
        if (outcome.recoveryScreen.isNotBlank()) {
            "${outcome.detail}\n${outcome.recoveryScreen}"
        } else {
            outcome.detail
        }
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): String = withContext(Dispatchers.IO) {
        invalidateTreeCache()
        val (vd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) return@withContext slotErr
        if (vd!=null && (!vd.alignFirstGesture() || activeVirtualDisplay()!==vd))
            return@withContext "执行失败：窗口或方向已变化，请重新读取画面。"
        if (vd != null) {
            // Android <= 13 Anti-IME-Theft: try zero-MotionEvent Accessibility/Shell scroll FIRST for
            // vertical scrolls on normal native apps ONLY (NEVER bypass hardware MotionEvents on games!).
            if (isLegacyFocusStealingVd(vd.displayId) &&
                !isGameOnVirtualDisplay(vd) &&
                kotlin.math.abs(y2 - y1) >= 180 &&
                kotlin.math.abs(x2 - x1) <= 220
            ) {
                val scrollForward = y2 < y1 // finger swipes up -> scroll content forward/down
                val preSig = vd.currentFrameSignature()
                val preFp = SolOsAccessibilityService.instance?.captureLiveStateFingerprint(vd.displayId).orEmpty()
                val pureScrolled = SolOsAccessibilityService.instance?.performScrollOnDisplay(
                    vd.displayId, forward = scrollForward) == true
                if (pureScrolled) {
                    vd.requestImmediateFrame()
                    awaitUiChangeEvent(vd.displayId, if (_zeroAnimationActive.value) 130L else 190L)
                    val afterFp = SolOsAccessibilityService.instance?.captureLiveStateFingerprint(vd.displayId).orEmpty()
                    val afterSig = vd.currentFrameSignature()
                    if ((preFp.isNotEmpty() && afterFp != preFp) || (preSig.isNotEmpty() && afterSig != preSig)) {
                        refreshTopPackageAsync(vd)
                        return@withContext "已在后台虚拟屏免触控滚动（防抢输入法）"
                    }
                }
            }
            awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
            val ok = vd.injectSwipeNorm(x1, y1, x2, y2, durationMs)
            refreshTopPackageAsync(vd)
            return@withContext if (ok) "已在后台虚拟屏滑动 ($x1,$y1)->($x2,$y2)" else "后台虚拟屏滑动失败"
        }
        awaitAccessibilityReady()?.performSwipeNorm(x1, y1, x2, y2, durationMs, activeLocalBgDisplayId()) ?: "OS 驱动未连接"
    }

    override suspend fun longPress(xNorm: Int, yNorm: Int, durationMs: Long): String = withContext(Dispatchers.IO) {
        invalidateTreeCache()
        val (vd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) return@withContext slotErr
        if (vd != null) {
            val ok = tapVdCoordImeSafe(vd, xNorm, yNorm, longPress = true, durationMs = durationMs)
            refreshTopPackageAsync(vd)
            return@withContext if (ok) "已在后台虚拟屏精准长按 ($xNorm, $yNorm) ${durationMs.coerceIn(1L, 12_000L)}ms" else "后台虚拟屏长按失败"
        }
        awaitAccessibilityReady()?.performLongPressNorm(xNorm, yNorm, durationMs, activeLocalBgDisplayId()) ?: "OS 驱动未连接"
    }

    private fun resolveSomElement(query: String, targetDisp: Int = activeVirtualDisplay()?.displayId ?: activeLocalBgDisplayId()): SomElement? {
        if (cachedSomDisplayId != targetDisp) return null
        val m = Regex("""^#?[vV](\d{1,2})$""").matchEntire(query.trim()) ?: return null
        val id = m.groupValues[1].toIntOrNull() ?: return null
        return cachedSomElements[id]
    }

    /** Resolves `#V<id>` / text / `#index` / `#viewId` to exact 0.0px raw pixel center `(px, py)` across all 5 tiers. */
    private suspend fun resolveElementCenterPx(vd: SolVirtualDisplay, query: String): Pair<Int, Int>? {
        val clean = query.trim()
        if (clean.isEmpty()) return null
        val w = vd.width.coerceAtLeast(2)
        val h = vd.height.coerceAtLeast(2)
        // Tier 0: Set-of-Mark visual badge ID (`#V3` / `V3`) from latest Rust v3.40 screenshot
        resolveSomElement(clean)?.let { som ->
            return ((som.xNorm.coerceIn(0, 999) * (w - 1)) / 999.0).roundToInt() to
                ((som.yNorm.coerceIn(0, 999) * (h - 1)) / 999.0).roundToInt()
        }
        // Tier 1: Accessibility raw pixel bounds (0.0px drift)
        SolOsAccessibilityService.instance?.findTextCenterPxOnDisplay(vd.displayId, clean)?.let { return it }
        // Tier 1B: Zero-Accessibility Shell UiAutomation pruned node center
        findShellPrunedNodeCenter(vd.displayId, clean, w, h, vd)?.let { (nx, ny) ->
            return ((nx.coerceIn(0, 999) * (w - 1)) / 999.0).roundToInt() to
                ((ny.coerceIn(0, 999) * (h - 1)) / 999.0).roundToInt()
        }
        // Tier 2: Live 1:1 GPU Frame ML Kit OCR sub-pixel center
        val bmp = vd.latestFullBitmapCopy()
        if (bmp != null) {
            val box = try {
                withTimeoutOrNull(650L) { SolVisionEngine.findTextBoxOnBitmap(bmp, clean) }
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
            if (box != null) {
                return (box.centerXFrac.coerceIn(0f, 1f).toDouble() * (w - 1)).roundToInt() to
                    (box.centerYFrac.coerceIn(0f, 1f).toDouble() * (h - 1)).roundToInt()
            }
        }
        // Tier 3: XML fallback
        findTextCenterInXml(vd.dumpUiXml(), clean, w, h)?.let { (nx, ny) ->
            return ((nx.coerceIn(0, 999) * (w - 1)) / 999.0).roundToInt() to
                ((ny.coerceIn(0, 999) * (h - 1)) / 999.0).roundToInt()
        }
        return null
    }

    override suspend fun longPressTarget(
        query: String,
        xNorm: Int,
        yNorm: Int,
        durationMs: Long,
        nativeFirst: Boolean,
    ): String = withContext(Dispatchers.IO) {
        invalidateTreeCache()
        val clean = query.trim()
        val dur = durationMs.coerceIn(1L, 12_000L)
        val (vd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) return@withContext slotErr
        if (vd != null) {
            if (clean.isNotEmpty()) {
                // Tier 0: Direct native ACTION_LONG_CLICK (3ms) when nativeFirst=true and standard duration (bypassed for games!)
                if (nativeFirst && dur <= 950L && !isGameOnVirtualDisplay(vd)) {
                    SolOsAccessibilityService.instance?.performLongClickTextOnDisplay(vd.displayId, clean)?.let {
                        refreshTopPackageAsync(vd)
                        return@withContext "$it（后台虚拟屏）"
                    }
                    if (!clean.startsWith("[") && !Regex("""^#\d+$""").matches(clean) &&
                        vd.performNodeAction(clean, SolShellUiTree.ACTION_LONG_CLICK) == 1
                    ) {
                        refreshTopPackageAsync(vd)
                        return@withContext "已通过无障碍直通内核原生一步长按「$clean」"
                    }
                }
                // Tier 1-3: Exact raw pixel hardware long-press with Rust v3.20 keepalive heartbeats
                val px = resolveElementCenterPx(vd, clean)
                if (px != null) {
                    val ok = vd.injectLongPressPx(px.first, px.second, dur)
                    refreshTopPackageAsync(vd)
                    return@withContext if (ok) {
                        "已在后台虚拟屏一步精准长按「$clean」@px(${px.first},${px.second}) ${dur}ms"
                    } else {
                        "后台虚拟屏长按「$clean」失败"
                    }
                }
                if (xNorm !in 0..999 || yNorm !in 0..999) {
                    return@withContext "未找到包含「$clean」的可长按元素，请调用 os_see_screen 定位坐标"
                }
            }
            if (xNorm in 0..999 && yNorm in 0..999) {
                val ok = vd.injectLongPressNorm(xNorm, yNorm, dur)
                refreshTopPackageAsync(vd)
                return@withContext if (ok) "已在后台虚拟屏精准长按 ($xNorm,$yNorm) ${dur}ms" else "后台虚拟屏长按失败"
            }
            return@withContext "长按参数无效：需提供 query 或 (x, y) 坐标"
        }
        val a11y = awaitAccessibilityReady() ?: return@withContext "OS 驱动未连接"
        val localBgId = activeLocalBgDisplayId()
        if (clean.isNotEmpty()) a11y.performLongPressText(clean, dur, nativeFirst, localBgId)
        else if (xNorm in 0..999 && yNorm in 0..999) a11y.performLongPressNorm(xNorm, yNorm, dur, localBgId)
        else "长按参数无效：需提供 query 或 (x, y) 坐标"
    }

    override suspend fun drag(
        fromQuery: String,
        toQuery: String,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        holdMs: Long,
        durationMs: Long,
        settleMs: Long,
        longPressFirst: Boolean,
    ): String = withContext(Dispatchers.IO) {
        invalidateTreeCache()
        val effectiveHold = if (longPressFirst) maxOf(holdMs, 580L) else holdMs
        val effectiveMove = durationMs.coerceAtLeast(1L)
        val effectiveSettle = settleMs
        if(effectiveHold !in 0L..12000L || effectiveMove>12000L || effectiveSettle !in 0L..12000L ||
            effectiveHold+effectiveMove+effectiveSettle>12000L)return@withContext "执行失败：拖动时间超出范围"
        val fQuery = fromQuery.trim()
        val tQuery = toQuery.trim()
        val (vd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) return@withContext slotErr
        if (vd!=null && (!vd.alignFirstGesture() || activeVirtualDisplay()!==vd))
            return@withContext "执行失败：窗口或方向已变化，请重新读取画面。"
        if (vd != null) {
            if (fQuery.isEmpty() && tQuery.isEmpty() && x1 in 0..999 && y1 in 0..999 && x2 in 0..999 && y2 in 0..999) {
                // Uses live rotated display geometry (handles landscape games cleanly on VirtualDisplay!)
                val ok = vd.injectDragNorm(
                    x1 = x1,
                    y1 = y1,
                    x2 = x2,
                    y2 = y2,
                    holdMs = effectiveHold,
                    moveMs = effectiveMove,
                    settleMs = effectiveSettle,
                )
                refreshTopPackageAsync(vd)
                return@withContext if (ok) {
                    "已在后台虚拟屏一步精准拖动 ($x1,$y1) -> ($x2,$y2) [hold=${effectiveHold}ms,move=${effectiveMove}ms,settle=${effectiveSettle}ms]"
                } else {
                    "后台虚拟屏拖动失败 ($x1,$y1) -> ($x2,$y2)"
                }
            }
            val g = vd.geometry
            val w = g.width.coerceAtLeast(2)
            val h = g.height.coerceAtLeast(2)
            val startPx: Pair<Int, Int>? = when {
                fQuery.isNotEmpty() -> resolveElementCenterPx(vd, fQuery)
                x1 in 0..999 && y1 in 0..999 ->
                    ((x1 * (w - 1)) / 999.0).roundToInt() to ((y1 * (h - 1)) / 999.0).roundToInt()
                else -> null
            }
            if (startPx == null) {
                return@withContext if (fQuery.isNotEmpty()) {
                    "未找到拖动起点元素「$fQuery」，请调用 os_see_screen 定位起点坐标"
                } else {
                    "拖动参数无效：缺少起点 fromQuery 或 (x1, y1)"
                }
            }
            val endPx: Pair<Int, Int>? = when {
                tQuery.isNotEmpty() -> resolveElementCenterPx(vd, tQuery)
                x2 in 0..999 && y2 in 0..999 ->
                    ((x2 * (w - 1)) / 999.0).roundToInt() to ((y2 * (h - 1)) / 999.0).roundToInt()
                else -> null
            }
            if (endPx == null) {
                return@withContext if (tQuery.isNotEmpty()) {
                    "未找到拖动终点元素「$tQuery」，请调用 os_see_screen 定位终点坐标"
                } else {
                    "拖动参数无效：缺少终点 toQuery 或 (x2, y2)"
                }
            }
            if(activeVirtualDisplay()!==vd || vd.geometry!=g)
                return@withContext "执行失败：拖动前屏幕或方向发生变化"
            val ok = vd.injectDragPx(
                x1 = startPx.first,
                y1 = startPx.second,
                x2 = endPx.first,
                y2 = endPx.second,
                holdMs = effectiveHold,
                moveMs = effectiveMove,
                settleMs = effectiveSettle,
            )
            refreshTopPackageAsync(vd)
            val fromDesc = fQuery.ifBlank { "($x1,$y1)" }
            val toDesc = tQuery.ifBlank { "($x2,$y2)" }
            return@withContext if (ok) {
                "已在后台虚拟屏一步精准拖动 $fromDesc@px(${startPx.first},${startPx.second}) -> $toDesc@px(${endPx.first},${endPx.second}) [hold=${effectiveHold}ms,move=${effectiveMove}ms,settle=${effectiveSettle}ms]"
            } else {
                "后台虚拟屏拖动失败 $fromDesc -> $toDesc"
            }
        }
        val a11y = awaitAccessibilityReady() ?: return@withContext "OS 驱动未连接"
        val localBgId = activeLocalBgDisplayId()
        val startPx = if (fQuery.isNotEmpty()) a11y.findTextCenterPxOnDisplay(localBgId, fQuery) else null
        val endPx = if (tQuery.isNotEmpty()) a11y.findTextCenterPxOnDisplay(localBgId, tQuery) else null
        if (startPx != null && endPx != null) {
            val ok = a11y.performDragPx(
                startPx.first.toFloat(), startPx.second.toFloat(),
                endPx.first.toFloat(), endPx.second.toFloat(),
                effectiveHold, effectiveMove, effectiveSettle,
                displayId = localBgId,
            )
            return@withContext if (ok) "已一步精准拖动「$fQuery」->「$tQuery」" else "拖动被系统取消"
        }
        if (x1 in 0..999 && y1 in 0..999 && x2 in 0..999 && y2 in 0..999) {
            return@withContext a11y.performDragNorm(x1, y1, x2, y2, effectiveHold, effectiveMove, effectiveSettle, displayId = localBgId)
        }
        "未找到拖动目标元素，请调用 os_see_screen 定位坐标"
    }

    /**
     * Android 13 (`SDK_INT <= 33`, TIRAMISU) and below lack `VIRTUAL_DISPLAY_FLAG_OWN_FOCUS` and
     * `FLAG_STEAL_TOP_FOCUS_DISABLED`: injecting any `MotionEvent` or `KeyEvent` onto a secondary
     * VirtualDisplay causes `InputDispatcher` to move `mTopFocusedDisplayId` away from Display 0
     * and collapse the user's active soft keyboard. Pure Accessibility actions (`ACTION_CLICK`,
     * `ACTION_SET_TEXT`, `ACTION_IME_ENTER`) bypass `InputDispatcher` completely.
     */
    private fun isLegacyFocusStealingVd(targetDisp: Int): Boolean =
        targetDisp != Display.DEFAULT_DISPLAY &&
            android.os.Build.VERSION.SDK_INT <= android.os.Build.VERSION_CODES.TIRAMISU

    /**
     * Android 13 Active-Typing Grace Yield:
     * When an unavoidable focus-stealing operation (`MotionEvent`, `KeyEvent`, or `startActivity`) must fire
     * on a secondary VirtualDisplay on Android <= 13 while the user is actively typing in a 3rd-party app
     * on Display 0 (e.g. WeChat/Notes with iFlytek / Sogou open), pause cleanly in 120ms slices (capped at
     * 2.2s) until the user's natural inter-word typing pause (>= 800ms) or keyboard dismissal so we never
     * rip the keyboard away mid-keystroke! Zero delay on Android 14+ or when Display 0 IME is closed.
     */
    private suspend fun awaitDisplay0TypingPauseIfLegacyVd(targetDisp: Int) {
        if (!isLegacyFocusStealingVd(targetDisp)) return
        val a11y = SolOsAccessibilityService.instance ?: return
        var elapsed = 0L
        while (elapsed < LEGACY_TYPING_YIELD_MAX_MS) {
            val now = android.os.SystemClock.uptimeMillis()
            val lastTypingAny = a11y.lastAnyDisplay0TypingAtMs()
            val lastTyping3p = a11y.lastDefaultDisplayTypingAtMs()
            val effectiveLast = if (lastTypingAny > 0L) lastTypingAny else lastTyping3p
            val sinceTyping = if (effectiveLast > 0L) (now - effectiveLast).coerceAtLeast(0L) else Long.MAX_VALUE
            val waitMs = computeAndroid13ImeShieldYieldMs(
                sdkInt = android.os.Build.VERSION.SDK_INT,
                targetDisplayId = targetDisp,
                imeVisibleOnDisplay0 = a11y.isDefaultDisplayImeVisible(),
                msSinceLastTyping = sinceTyping,
                elapsedYieldMs = elapsed,
            )
            if (waitMs <= 0L) break
            delay(waitMs)
            elapsed += waitMs
        }
    }

    /**
     * IME-Safe VirtualDisplay coordinate tap:
     * On Android <= 13, for non-game native apps ONLY, tries pure zero-MotionEvent Accessibility
     * `ACTION_CLICK` / Shell UiAutomation `ACTION_CLICK_AT_COORD` FIRST and verifies an explicit live
     * UI/frame transition; on games/canvases (Unity/Cocos/GLSurfaceView such as 《问道》), ALWAYS
     * bypasses Accessibility/Shell node-click shortcuts and injects real hardware `MotionEvent`s!
     */
    private suspend fun tapVdCoordImeSafe(
        vd: SolVirtualDisplay,
        xNorm: Int,
        yNorm: Int,
        longPress: Boolean = false,
        durationMs: Long = 750L,
    ): Boolean {
        if (isLegacyFocusStealingVd(vd.displayId)) {
            if (!isGameOnVirtualDisplay(vd)) {
                val a11y = SolOsAccessibilityService.instance
                val inW = vd.inputWidth.coerceAtLeast(2)
                val inH = vd.inputHeight.coerceAtLeast(2)
                val px = ((xNorm.coerceIn(0, 999) * (inW - 1)) / 999.0).roundToInt()
                val py = ((yNorm.coerceIn(0, 999) * (inH - 1)) / 999.0).roundToInt()
                val pureDispatched = (a11y?.performPureActionClickAtCoordOnDisplay(vd.displayId, xNorm, yNorm, longPress = longPress) != null) ||
                    (vd.performNodeAction(
                        "$px,$py",
                        if (longPress) SolShellUiTree.ACTION_LONG_CLICK_AT_COORD else SolShellUiTree.ACTION_CLICK_AT_COORD,
                    ) == 1)
                if (pureDispatched) {
                    vd.requestImmediateFrame()
                    return true // Accepted. Lack of visual change never authorizes a second dispatch.
                }
            }
            awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
        }
        if (activeVirtualDisplay() !== vd || vd.isSecureProtected) return false
        return if (longPress) {
            vd.injectLongPressNorm(xNorm, yNorm, durationMs)
        } else {
            vd.injectTapNorm(xNorm, yNorm)
        }
    }

    private suspend fun tapVdPxImeSafe(
        vd: SolVirtualDisplay,
        px: Int,
        py: Int,
        longPress: Boolean = false,
        durationMs: Long = 750L,
    ): Boolean {
        if (isLegacyFocusStealingVd(vd.displayId)) {
            if (!isGameOnVirtualDisplay(vd)) {
                val w = vd.inputWidth.coerceAtLeast(2)
                val h = vd.inputHeight.coerceAtLeast(2)
                val xNorm = ((px.toDouble() / (w - 1)) * 999.0).roundToInt().coerceIn(0, 999)
                val yNorm = ((py.toDouble() / (h - 1)) * 999.0).roundToInt().coerceIn(0, 999)
                val a11y = SolOsAccessibilityService.instance
                val pureDispatched = (a11y?.performPureActionClickAtCoordOnDisplay(vd.displayId, xNorm, yNorm, longPress = longPress) != null) ||
                    (vd.performNodeAction(
                        "$px,$py",
                        if (longPress) SolShellUiTree.ACTION_LONG_CLICK_AT_COORD else SolShellUiTree.ACTION_CLICK_AT_COORD,
                    ) == 1)
                if (pureDispatched) {
                    vd.requestImmediateFrame()
                    return true // Accepted. Lack of visual change never authorizes a second dispatch.
                }
            }
            awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
        }
        if (activeVirtualDisplay() !== vd || vd.isSecureProtected) return false
        return if (longPress) {
            vd.injectLongPressPx(px, py, durationMs)
        } else {
            vd.injectTapPx(px, py)
        }
    }

    private suspend fun submitAfterTypeOnDisplay(
        vd: SolVirtualDisplay?,
        a11y: SolOsAccessibilityService?,
        targetDisp: Int,
        preferredHandleId: Int? = null,
    ): Boolean {
        val preSubmitFrame = vd?.currentFrameSignature().orEmpty()
        val preSubmitSig = a11y?.captureLiveStateFingerprint(targetDisp).orEmpty()
        fun hasTransitioned(): Boolean {
            val afterFrame = vd?.currentFrameSignature().orEmpty()
            if (preSubmitFrame.isNotEmpty() && afterFrame.isNotEmpty() && afterFrame != preSubmitFrame) {
                return true
            }
            val afterSig = a11y?.captureLiveStateFingerprint(targetDisp).orEmpty()
            return preSubmitSig.isNotEmpty() && afterSig.isNotEmpty() && afterSig != preSubmitSig
        }

        // 1) Pure Accessibility ACTION_IME_ENTER first (zero MotionEvent, zero KeyEvent, zero focus theft!)
        val imeSubmitted = a11y?.performImeSubmitOnDisplay(targetDisp, preferredHandleId) == true
        if (imeSubmitted) {
            awaitUiChangeEvent(targetDisp, if (_zeroAnimationActive.value) 100L else 155L)
            if (hasTransitioned()) return true
        }

        // 2) On Android 13 VirtualDisplays, try pure Accessibility / UiAutomation ACTION_CLICK on search buttons
        // BEFORE injecting KeyEvent(KEYCODE_ENTER) through InputDispatcher!
        if (isLegacyFocusStealingVd(targetDisp)) {
            if (clickSearchSubmitButtonPureA11y(vd, a11y, targetDisp)) {
                awaitUiChangeEvent(targetDisp, if (_zeroAnimationActive.value) 100L else 155L)
                if (hasTransitioned() || (preSubmitSig.isEmpty() && preSubmitFrame.isEmpty())) return true
            }
        }

        // 3) KeyEvent(KEYCODE_ENTER) + Search-Button fallback for super-apps (Taobao/Qunar/Meituan/Amap/etc.):
        // NEVER short-circuit KEYCODE_ENTER just because ACTION_IME_ENTER returned `true` as a no-op!
        if (vd != null) awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
        val keyEnterSent = if (vd != null) {
            vd.injectKey(KeyEvent.KEYCODE_ENTER)
        } else if (helperHub.connected.value) {
            helperHub.runShellCommand("input keyevent 66")?.first == 0
        } else {
            false
        }
        var dispatched = imeSubmitted || keyEnterSent
        if (keyEnterSent) {
            awaitUiChangeEvent(targetDisp, if (_zeroAnimationActive.value) 105L else 160L)
            if (hasTransitioned()) return true
        }
        val clickedBtn = clickSearchSubmitButton(vd, a11y, targetDisp)
        if (clickedBtn) {
            dispatched = true
            awaitUiChangeEvent(targetDisp, if (_zeroAnimationActive.value) 100L else 150L)
        }
        return dispatched
    }

    override suspend fun clickAndType(query: String, text: String, submit: Boolean): String =
        clickAndType(query, text, submit, clearFirst = false)

    override suspend fun clickAndType(query: String, text: String, submit: Boolean, clearFirst: Boolean): String = withContext(Dispatchers.IO) {
        invalidateTreeCache()
        val cleanQ = query.trim()
        if (text.isEmpty()) return@withContext "输入内容为空"
        val (vd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) return@withContext slotErr
        val targetDisp = vd?.displayId ?: activeLocalBgDisplayId()
        val isSettingsSearch = cleanQ.equals("Search Settings", ignoreCase = true) || cleanQ == "搜索设置"
        val a11y = SolOsAccessibilityService.instance

        // Zero-MotionEvent Direct Set-Text Fast Path on VirtualDisplays (Android 13 anti-IME-theft!):
        // When the target on a VirtualDisplay is ALREADY a genuine `isEditable == true` input (never a fake
        // TextView search bar), skip `injectTap` completely and write via `ACTION_SET_TEXT` directly; fall back
        // only after a rejected write. An accepted write may not yet be visible to the tree.
        if (targetDisp != Display.DEFAULT_DISPLAY && a11y != null) {
            val direct = a11y.tryDirectSetTextOnDisplay(
                displayId = targetDisp,
                text = text,
                clearFirst = clearFirst,
                query = cleanQ,
            )
            if (direct.dispatched && !direct.verified)
                return@withContext "执行失败：文字已送达但未能核实，已停止重复输入，请确认当前内容。"
            if (direct.targetFoundEditable && direct.verified) {
                val tag = direct.label.ifBlank { cleanQ.ifBlank { "输入框" } }
                if (!submit) {
                    return@withContext "⚡ 已免触控直填「$tag」 -> ✓ 写入后验断言通过[VD_DIRECT_SET_TEXT]（${text.length}字）"
                }
                val liveA11y = SolOsAccessibilityService.instance ?: a11y
                val submitted = submitAfterTypeOnDisplay(vd, liveA11y, targetDisp)
                if (!submitted) return@withContext "执行失败：文字已输入，未触发提交"
                return@withContext "⚡ 已免触控直填「$tag」（${text.length}字） -> 已触发提交，结果待核验"
            }
        }

        var hitDirectEditable = false
        val clickRes = when {
            isSettingsSearch && a11y?.isSettingsSearchEditorFocused(targetDisp) == true -> {
                hitDirectEditable = true
                "已聚焦设置搜索框"
            }
            cleanQ.isEmpty() -> {
                hitDirectEditable = true
                "已聚焦"
            }
            else -> {
                val hit = a11y?.performClickTextOnDisplay(targetDisp, cleanQ, preferEditable = true)
                // Only treat as already-editable when an actual editor is immediately focused; clicking a
                // fake TextView search bar (Taobao/Qunar/Meituan/Amap) launches a new search Activity and
                // must NEVER slash focusDeadline down to 250ms!
                hitDirectEditable = hit != null &&
                    a11y.readFocusedInputReadback(targetDisp, allowUniqueEditableFallback = false).available
                hit ?: clickText(cleanQ)
            }
        }
        val hasClick = clickRes.startsWith("已") || clickRes.startsWith("⚡")
        if (!hasClick && !isSettingsSearch) return@withContext "执行失败：$clickRes"
        // The entry control can be a button that launches a new search activity.
        // Wait event-driven for the editor itself (breaks immediately in ~20-40ms once ready!).
        val focusWaitStartMs = android.os.SystemClock.uptimeMillis()
        val focusDeadline = focusWaitStartMs + if (hitDirectEditable) 250L else 950L
        while (true) {
            val liveA11y = SolOsAccessibilityService.instance
            val elapsedWaitMs = android.os.SystemClock.uptimeMillis() - focusWaitStartMs
            val allowUnique = targetDisp != Display.DEFAULT_DISPLAY || !hitDirectEditable || elapsedWaitMs >= 140L
            val a11yFocused = if (isSettingsSearch) {
                liveA11y?.isSettingsSearchEditorFocused(targetDisp) == true
            } else {
                liveA11y?.readFocusedInputReadback(
                    displayId = targetDisp,
                    allowUniqueEditableFallback = allowUnique,
                )?.available == true
            }
            val shellFocused = !a11yFocused && vd != null &&
                (!isSettingsSearch || vd.topPackage() in setOf("com.android.settings", "com.google.android.settings.intelligence", "com.android.settings.intelligence")) &&
                runCatching { helperHub.currentShell()?.readFocusedInputText(targetDisp) != null }.getOrDefault(false)
            if (a11yFocused || shellFocused) break
            val remaining = focusDeadline - android.os.SystemClock.uptimeMillis()
            if (remaining <= 0L) return@withContext "执行失败：未找到已聚焦的可编辑输入框"
            if (SolOsAccessibilityService.instance != null) {
                awaitUiChangeEvent(targetDisp, minOf(85L, remaining))
            } else {
                delay(minOf(30L, remaining))
            }
        }
        val typeRes = typeText(text, clearFirst = clearFirst)
        if (!typeRes.startsWith("✓")) return@withContext "执行失败：$typeRes"
        if (!submit) return@withContext "$clickRes -> $typeRes"

        val dispatched = submitAfterTypeOnDisplay(vd, SolOsAccessibilityService.instance, targetDisp)
        if (!dispatched) return@withContext "执行失败：文字已输入，未触发提交"
        "$clickRes -> $typeRes -> 已触发提交，结果待核验"
    }

    private fun isChatSendButtonQuery(clean: String): Boolean =
        clean.trim().lowercase() in setOf("发送", "send", "发送消息", "发出")

    private suspend fun executeSendClickContract(
        a11y: SolOsAccessibilityService,
        vd: SolVirtualDisplay?,
        targetDisp: Int,
        cleanLabel: String,
        preInput: String,
        handleId: Int? = null,
        expectedHandle: SolOsAccessibilityService.LiveElementHandle? = null,
    ): ai.sol.next.core.graph.SolActionContractVerifier.ContractOutcome {
        val preBubbles = a11y.snapshotRightSideBubbles(targetDisp)
        val (pkg, act, _) = a11y.readActivityAndHierarchyHash(targetDisp, bypassCache = true)
        val bucket = currentScreenBucket()
        val candidates = expandBilingualUiQueries(cleanLabel.ifBlank { "发送" })
        val ctx = ai.sol.next.core.graph.SolActionContractVerifier.ActionContext(
            pkg = pkg,
            activity = act,
            screenBucket = bucket,
            targetKey = "send_btn",
        )
        return contractVerifier.verifyAndHealSendClick(
            preInputText = preInput,
            preBubbles = preBubbles,
            ctx = ctx,
            settleMs = 60L,
            exec = object : ai.sol.next.core.graph.SolActionContractVerifier.SendExecutors {
                override fun isSolImeAvailable(): Boolean = false

                override suspend fun clickSendPrimary(): Boolean {
                    if (handleId != null) {
                        val attempt = a11y.attemptGroundedHandleClick(targetDisp, handleId, longPress = false,
                            expected = expectedHandle)
                        if (attempt != null) {
                            if (attempt.stale) return false
                            // An ambiguous Binder reply consumes this dispatch.
                            // Only the read-only receipt can establish success.
                            if (attempt.method == MainScreenClickGuard.UNCERTAIN) return true
                            if (attempt.dispatched) return true
                            val px = attempt.centerPx
                            if (px != null) {
                                return if (vd != null) tapVdPxImeSafe(vd, px.first, px.second)
                                else a11y.performTapPx(px.first, px.second, targetDisp)
                            }
                        }
                        return false
                    }
                    // Strictly single-shot send dispatch: NEVER fall into multi-tier coordinate retries once any tap fires!
                    // Try pure zero-MotionEvent ACTION_CLICK channels first before falling back to coordinate taps!
                    if (vd != null) {
                        if (tryFastA11yCandidatesOnVd(vd, candidates, allowCoordFallback = false) != null) return true
                        for (q in candidates) {
                            if (vd.performNodeAction(q, SolShellUiTree.ACTION_CLICK) == 1) {
                                refreshTopPackageAsync(vd)
                                return true
                            }
                        }
                        if (tryFastA11yCandidatesOnVd(vd, candidates, allowCoordFallback = true) != null) return true
                        for (q in candidates) {
                            val center = findShellPrunedNodeCenter(vd.displayId, q, vd.width, vd.height, vd)
                            if (center != null) {
                                val ok = tapVdCoordImeSafe(vd, center.first, center.second)
                                refreshTopPackageAsync(vd)
                                return ok
                            }
                        }
                        return false
                    }
                    return a11y.performClickTextCandidates(candidates, displayId = targetDisp) != null
                }

                override suspend fun submitViaSolImeSend(): Boolean = false

                override suspend fun submitViaImeEnter(): Boolean {
                    if (handleId != null) return false
                    if (a11y.performImeSubmitOnDisplay(targetDisp)) return true
                    if (vd != null && vd.performNodeAction(null, SolShellUiTree.ACTION_IME_ENTER) == 1) return true
                    if (vd != null) awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
                    return vd?.injectKey(KeyEvent.KEYCODE_ENTER) == true
                }

                override suspend fun clickSendVisualFallback(): Boolean {
                    if (handleId != null) return false
                    val cap = captureLiveBitmapForPerception() ?: return false
                    val (bmp, shouldRecycle) = cap
                    val hit = try {
                        val (boxes, _, _) = buildVisualBoxesForBitmap(bmp)
                        ai.sol.next.core.graph.SolHybridPerceptionFusion.matchBestVisualBox(boxes, candidates)
                    } finally {
                        if (shouldRecycle && !bmp.isRecycled) bmp.recycle()
                    } ?: return false
                    return if (vd != null) tapVdCoordImeSafe(vd, hit.xNorm, hit.yNorm)
                    else !a11y.performTapNorm(hit.xNorm, hit.yNorm, targetDisp).contains("失败")
                }

                override suspend fun readFocusedInputText(): String? =
                    a11y.readFocusedInputReadback(targetDisp, allowUniqueEditableFallback = true)
                        .takeIf { it.available }?.text

                override suspend fun snapshotRightBubbles(): ai.sol.next.core.graph.SolActionContractVerifier.ChatBubbleSnapshot =
                    a11y.snapshotRightSideBubbles(targetDisp)
            },
        )
    }

    override suspend fun clickText(query: String): String = withContext(Dispatchers.IO) {
        invalidateTreeCache()
        val clean = query.trim()
        if (clean.isEmpty()) return@withContext "未找到目标：点击关键词为空"
        val (vd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) return@withContext slotErr
        val targetDisp = vd?.displayId ?: activeLocalBgDisplayId()

        // Module 1 Formal `click(发送)` Post-Action Contract (Input Cleared + New Right Bubble):
        if (isChatSendButtonQuery(clean)) {
            val a11y = SolOsAccessibilityService.instance
            val preInput = a11y?.readFocusedInputReadback(targetDisp, allowUniqueEditableFallback = true)?.text.orEmpty()
            if (preInput.isNotBlank() && a11y != null) {
                val sendOutcome = executeSendClickContract(a11y, vd, targetDisp, clean, preInput)
                return@withContext sendOutcome.detail
            }
        }
        if (vd != null) {
            // Tier 0-SoM (~2ms, 100% pinpoint on icons/mini-programs/games): Set-of-Mark `#V<id>` click!
            resolveSomElement(clean)?.let { som ->
                val ok = tapVdCoordImeSafe(vd, som.xNorm, som.yNorm)
                refreshTopPackageAsync(vd)
                return@withContext if (ok) {
                    "已通过视觉编号 [#V${som.id}] 精准点击「${som.label}」@(${som.xNorm},${som.yNorm})"
                } else {
                    "后台虚拟屏点击视觉编号 [#V${som.id}] 失败"
                }
            }

            // FSD On-Device UI Reflex Nerve (Accuracy-First!):
            // 1) Try primary query + bilingual CN<->EN aliases across fast native/tree/480p-OCR tiers
            val candidates = expandBilingualUiQueries(clean)
            val isCommitAction = clean.lowercase() in setOf("保存", "完成", "确定", "提交", "save", "done", "confirm")
            tryClickCandidatesOnVd(vd, candidates)?.let { hit ->
                if (isCommitAction) {
                    awaitUiChangeEvent(vd.displayId, 85L)
                }
                return@withContext hit
            }

            // 2) Reflexive Popup/Permission Shield: if a surprise dialog is blocking the target, clear it & retry!
            // NEVER silently scroll the screen away on a missed clickText (destroys LLM screen context; use os_scroll_find_click for scrolling!)
            val isLiteralIndex = clean.startsWith("#") || clean.startsWith("[")
            if (!isLiteralIndex && dismissBlockingPopupOnVd(vd)) {
                awaitUiChangeEvent(vd.displayId, if (_zeroAnimationActive.value) 75L else 140L)
                invalidateTreeCache()
                tryClickCandidatesOnVd(vd, candidates)?.let {
                    return@withContext "⚡端侧自动清弹窗并直击：$it"
                }
            }
            return@withContext "后台虚拟屏未找到包含「$clean」的控件，请调用 os_scroll_find_click 或 os_see_screen 使用视觉编号 [#V] 定位点击"
        }
        // Tier 2 (Zero-ADB / Display 0 Full-Speed Accuracy Path): SoM #V + Multi-Display A11y + Smart Inflate Wait + Popup Shield!
        val localBgId = activeLocalBgDisplayId()
        val candidates = expandBilingualUiQueries(clean)
        val a11y = awaitAccessibilityReady(maxWaitMs = 500L)
        if (a11y != null) {
            resolveSomElement(clean)?.let { som ->
                val tapRes = a11y.performTapNorm(som.xNorm, som.yNorm, localBgId)
                return@withContext "已通过视觉编号 [#V${som.id}] 精准点击「${som.label}」@(${som.xNorm},${som.yNorm}) -> $tapRes"
            }
            a11y.performClickTextCandidates(candidates, displayId = localBgId)?.let { return@withContext it }
            // Only wait for Activity inflation if an app/deeplink/semantic launch occurred within the last 1000ms!
            val recentLaunch = (android.os.SystemClock.uptimeMillis() - lastActivityLaunchUptimeMs) <= 1_000L
            if (recentLaunch && awaitUiChangeEvent(localBgId, 140L)) {
                a11y.performClickTextCandidates(candidates, displayId = localBgId)?.let { return@withContext it }
            }
            // Dismiss blocking permission / ad dialog on Display 0 too (NEVER silently scroll away on a missed click!)
            val isLiteralIndex = clean.startsWith("#") || clean.startsWith("[")
            if (!isLiteralIndex && dismissBlockingPopupOnDisplay(a11y, localBgId)) {
                awaitUiChangeEvent(localBgId, 140L)
                a11y.performClickTextCandidates(candidates, displayId = localBgId)?.let {
                    return@withContext "⚡自动清弹窗并直击：$it"
                }
            }
            // Local Virtual Screen MediaProjection 480p OCR click fallback (works on Unity/WebView/Canvas games without ADB!)
            val localBmp = localVirtualScreen?.peekLatestFrameCopy()
            if (localBmp != null) {
                val ocrHit = try {
                    withTimeoutOrNull(550L) {
                        val boxes = SolVisionEngine.analyzeOcrBoxes(localBmp).first
                        candidates.firstNotNullOfOrNull { q -> boxes.firstOrNull { it.text.trim().equals(q, ignoreCase = true) } }
                            ?: candidates.firstNotNullOfOrNull { q -> boxes.firstOrNull { it.text.contains(q, ignoreCase = true) } }
                    }
                } finally {
                    if (!localBmp.isRecycled) localBmp.recycle()
                }
                if (ocrHit != null) {
                    val tapOut = a11y.performTapNorm(ocrHit.xNorm, ocrHit.yNorm, localBgId)
                    return@withContext "⚡免ADB 本地虚拟屏视觉OCR点击「${ocrHit.text}」@(${ocrHit.xNorm},${ocrHit.yNorm}) -> $tapOut"
                }
            }
            return@withContext a11y.performClickText(clean, displayId = localBgId)
        }
        // Route B+ fallback on Display 0 even when system Accessibility is completely turned OFF!
        if (helperHub.connected.value && localBgId == Display.DEFAULT_DISPLAY) {
            val (rw, rh, _) = resolveVirtualDisplayMetrics()
            val center = findShellPrunedNodeCenter(Display.DEFAULT_DISPLAY, clean, rw, rh)
            if (center != null) {
                val px = ((center.first.coerceIn(0, 999) * (rw - 1)) / 999f).roundToInt()
                val py = ((center.second.coerceIn(0, 999) * (rh - 1)) / 999f).roundToInt()
                val ok = ai.sol.next.os.SolTouchGuardOverlay.withActivePassThrough {
                    helperHub.runShellCommand("input tap $px $py")?.first == 0
                }
                if (ok) return@withContext "已通过无障碍直通内核点击「$clean」@(${center.first},${center.second})"
            }
        }
        "未找到控件「$clean」（当前为免权限直达模式，建议使用语义直达或 Deep-Link，或在设置开启无障碍）"
    }

    private fun tryFastA11yCandidatesOnVd(
        vd: SolVirtualDisplay,
        candidates: List<String>,
        allowCoordFallback: Boolean = true,
    ): String? {
        val a11y = SolOsAccessibilityService.instance ?: return null
        // Ultra-fast Tier A (~1-2ms TOTAL across ALL bilingual aliases, zero Binder tree dump, zero OCR!)
        for (q in candidates) {
            val directTreeClick = a11y.performClickTextOnDisplay(vd.displayId, q)
            if (directTreeClick != null) {
                refreshTopPackageAsync(vd)
                return "$directTreeClick（后台虚拟屏）"
            }
        }
        if (!allowCoordFallback) return null
        for (q in candidates) {
            val a11yPx = a11y.findTextCenterPxOnDisplay(vd.displayId, q)
            if (a11yPx != null && vd.injectTapPx(a11yPx.first, a11yPx.second)) {
                refreshTopPackageAsync(vd)
                return "已在后台虚拟屏精确像素点击「$q」@px(${a11yPx.first},${a11yPx.second})"
            }
        }
        return null
    }

    private fun matchNodesByQuery(
        nodes: List<ai.sol.next.kernel.SolNativeKernel.PrunedUiNode>,
        query: String,
    ): Pair<Int, Int>? {
        val clean = query.trim()
        if (clean.isEmpty() || nodes.isEmpty()) return null
        val idxMatch = Regex("""^(?:#|\[)(\d+)\]?$""").matchEntire(clean)
        if (idxMatch != null) {
            val idx = idxMatch.groupValues[1].toIntOrNull()
            val hit = idx?.let { id -> nodes.firstOrNull { it.index == id } }
            if (hit != null) return hit.cx to hit.cy
        }
        val bare = clean.removePrefix("#")
        var bestNode: ai.sol.next.kernel.SolNativeKernel.PrunedUiNode? = null
        var bestScore = -1
        for (n in nodes) {
            val baseScore = when {
                n.label.equals(bare, ignoreCase = true) -> 120
                n.resId.equals(bare, ignoreCase = true) -> 115
                n.label.startsWith(bare, ignoreCase = true) -> 95
                n.label.contains(bare, ignoreCase = true) -> 78
                n.resId.contains(bare, ignoreCase = true) -> 68
                else -> {
                    val sim = ai.sol.next.kernel.SolNativeKernel.fuzzyScore(bare, n.label)
                    if (sim >= 0.72f) (sim * 80f).roundToInt() else -1
                }
            }
            if (baseScore > 0) {
                val clickBoost = if (n.tag in setOf("C", "I", "S1", "S0")) 20 else 0
                if (baseScore + clickBoost > bestScore) {
                    bestScore = baseScore + clickBoost
                    bestNode = n
                }
            }
        }
        return bestNode?.let { it.cx to it.cy }
    }

    private suspend fun tryClickCandidatesOnVd(vd: SolVirtualDisplay, candidates: List<String>): String? {
        val isGameVd = isGameOnVirtualDisplay(vd)
        // Android 13 (SDK_INT <= 33) Anti-IME-Theft Path:
        // Execute pure Accessibility / UiAutomation ACTION_CLICK channels FIRST on non-game native apps ONLY
        // (NEVER bypass real MotionEvent injection for games like 《问道》!).
        if (isLegacyFocusStealingVd(vd.displayId) && !isGameVd) {
            val prevSig = vd.currentFrameSignature()
            val prevTreeFp = SolOsAccessibilityService.instance?.captureLiveStateFingerprint(vd.displayId).orEmpty()
            suspend fun verifyPureClickChange(): Boolean {
                vd.requestImmediateFrame()
                val woke = awaitUiChangeEvent(vd.displayId, if (_zeroAnimationActive.value) 155L else 220L)
                if (woke) delay(20L)
                SolOsAccessibilityService.instance?.invalidateHierarchyHashCache()
                val afterTreeFp = SolOsAccessibilityService.instance?.captureLiveStateFingerprint(vd.displayId).orEmpty()
                val afterSig = vd.currentFrameSignature()
                return GroundedClickSafety.changed(prevTreeFp, afterTreeFp) ||
                    GroundedClickSafety.changed(prevSig, afterSig)
            }

            tryFastA11yCandidatesOnVd(vd, candidates, allowCoordFallback = false)?.let { hit ->
                return if (!ai.sol.next.os.TouchOcclusion.acceptedReply(hit)) hit
                    else if (verifyPureClickChange()) hit else GroundedClickSafety.PENDING
            }
            val recentlyLaunchedLegacy = (android.os.SystemClock.uptimeMillis() - lastActivityLaunchUptimeMs) <= 1_000L
            if (recentlyLaunchedLegacy && SolOsAccessibilityService.instance != null) {
                if (awaitUiChangeEvent(vd.displayId, 110L)) {
                    tryFastA11yCandidatesOnVd(vd, candidates, allowCoordFallback = false)?.let { hit ->
                        return if (!ai.sol.next.os.TouchOcclusion.acceptedReply(hit)) hit
                    else if (verifyPureClickChange()) hit else GroundedClickSafety.PENDING
                    }
                }
            }
            for (q in candidates) {
                if (!q.startsWith("[") && !Regex("""^#\d+$""").matches(q) &&
                    vd.performNodeAction(q, SolShellUiTree.ACTION_CLICK) == 1
                ) {
                    refreshTopPackageAsync(vd)
                    return if (verifyPureClickChange()) "已通过无障碍直通内核原生点击「$q」"
                        else GroundedClickSafety.PENDING
                }
            }
            // No native action accepted -> fall through to exact pixel/coordinate touch!
            val a11yFallback = SolOsAccessibilityService.instance
            if (a11yFallback != null) {
                for (q in candidates) {
                    val a11yPx = a11yFallback.findTextCenterPxOnDisplay(vd.displayId, q)
                    if (a11yPx != null) {
                        awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
                        if (activeVirtualDisplay() !== vd || vd.isSecureProtected ||
                            a11yFallback.findTextCenterPxOnDisplay(vd.displayId, q) != a11yPx)
                            return "执行失败：目标位置已变化，请重新读取画面。"
                        if (vd.injectTapPx(a11yPx.first, a11yPx.second)) {
                            refreshTopPackageAsync(vd)
                            return "已在后台虚拟屏精确像素点击「$q」@px(${a11yPx.first},${a11yPx.second})"
                        }
                    }
                }
            }
        } else if (!isGameVd) {
            // Tier A (~1.5ms): Check ALL bilingual aliases via in-process Accessibility BEFORE any Binder IPC/OCR!
            tryFastA11yCandidatesOnVd(vd, candidates)?.let { return it }
        }

        // A historical anchor is not proof that a control is still at that location.
        val topPkgForAnchor = vd.topPackage()
        val bucket = foldableTracker.bucketKeyFor(vd.width, vd.height, vd.displayId)
        if (!isLegacyFocusStealingVd(vd.displayId) && !isGameVd) {
            // Tier A2 (Smart event-driven inflate wait): ONLY wait 110ms when a new Activity was launched < 1s ago!
            // Eliminates 330ms wasted stall on already-settled pages!
            val recentlyLaunched = (android.os.SystemClock.uptimeMillis() - lastActivityLaunchUptimeMs) <= 1_000L
            if (recentlyLaunched && SolOsAccessibilityService.instance != null) {
                if (awaitUiChangeEvent(vd.displayId, 110L)) {
                    tryFastA11yCandidatesOnVd(vd, candidates)?.let { return it }
                }
            }

            // Tier B (~15ms): Native Shell UiAutomation ACTION_CLICK across all bilingual aliases
            for (q in candidates) {
                if (!q.startsWith("[") && !Regex("""^#\d+$""").matches(q) &&
                    vd.performNodeAction(q, SolShellUiTree.ACTION_CLICK) == 1
                ) {
                    refreshTopPackageAsync(vd)
                    return "已通过无障碍直通内核原生点击「$q」"
                }
            }
        }

        // Tier C (~45ms, SINGLE dump!): Dump Shell pruned tree ONCE and match all aliases against it
        readShellUiTreePruned(vd.displayId, vd.width, vd.height, vd)
        val cachedNodes = shellPrunedNodesByDisplay[vd.displayId].orEmpty()
        if (cachedNodes.isNotEmpty()) {
            for (q in candidates) {
                val center = matchNodesByQuery(cachedNodes, q)
                if (center != null && tapVdCoordImeSafe(vd, center.first, center.second)) {
                    refreshTopPackageAsync(vd)
                    return "已通过无障碍直通内核点击「$q」@(${center.first},${center.second})"
                }
            }
        }

        // Tier D (~110ms): Fast 960p Dark-Mode Enhanced OCR matched against ALL bilingual + icon-semantic candidates!
        val pinnedPreviewCopy = vd.withPinnedLivePreview { preview ->
            if (!preview.isRecycled && preview.width > 0 && preview.height > 0) {
                runCatching { preview.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
            } else {
                null
            }
        }
        val bmp = pinnedPreviewCopy ?: vd.latestFullBitmapCopy()
        if (bmp != null) {
            val visualHit = try {
                val (visualBoxes, _, _) = buildVisualBoxesForBitmap(bmp, highRes = false)
                ai.sol.next.core.graph.SolHybridPerceptionFusion.matchBestVisualBox(
                    elements = visualBoxes,
                    candidates = candidates,
                ) { a, b -> ai.sol.next.kernel.SolNativeKernel.fuzzyScore(a, b) }
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
            if (visualHit != null && !anchorCache.isDeadTapMasked(topPkgForAnchor, bucket, visualHit.xNorm, visualHit.yNorm)) {
                if (tapVdCoordImeSafe(vd, visualHit.xNorm, visualHit.yNorm)) {
                    refreshTopPackageAsync(vd)
                    return "已在后台虚拟屏视觉融合精确点击「${visualHit.label}」[#V${visualHit.id}]@(${visualHit.xNorm},${visualHit.yNorm})"
                }
            }
        }

        // Tier E: Compact fuzzy match (skip expensive 250ms full XML dump whenever pruned tree already succeeded!)
        if (cachedNodes.isNotEmpty()) {
            for (q in candidates) {
                val compact = q.replace(Regex("""[\s·•:：,，。!！?？\-_]+"""), "")
                if (compact.length >= 2 && compact != q) {
                    val fuzzyCenter = matchNodesByQuery(cachedNodes, compact)
                    if (fuzzyCenter != null && tapVdCoordImeSafe(vd, fuzzyCenter.first, fuzzyCenter.second)) {
                        refreshTopPackageAsync(vd)
                        return "已通过端侧自愈模糊点击「$q」@(${fuzzyCenter.first},${fuzzyCenter.second})"
                    }
                }
            }
        }
        if (cachedNodes.size < 5) {
            val xml = vd.dumpUiXml()
            for (q in candidates) {
                val xmlCenter = findTextCenterInXml(xml, q, vd.width, vd.height)
                if (xmlCenter != null && tapVdCoordImeSafe(vd, xmlCenter.first, xmlCenter.second)) {
                    refreshTopPackageAsync(vd)
                    return "已在后台虚拟屏点击「$q」@(${xmlCenter.first},${xmlCenter.second})"
                }
            }
        }
        return null
    }

    private fun dismissBlockingPopupOnVd(vd: SolVirtualDisplay): Boolean {
        for (term in REFLEX_POPUP_DISMISS_TERMS) {
            SolOsAccessibilityService.instance?.performClickTextOnDisplay(vd.displayId, term)?.let {
                return ai.sol.next.os.TouchOcclusion.acceptedReply(it)
            }
            if (vd.performNodeAction(term, SolShellUiTree.ACTION_CLICK) == 1) return true
        }
        return false
    }

    private fun dismissBlockingPopupOnDisplay(a11y: SolOsAccessibilityService, displayId: Int): Boolean {
        for (term in REFLEX_POPUP_DISMISS_TERMS) {
            a11y.performClickTextOnDisplay(displayId, term)?.let {
                return ai.sol.next.os.TouchOcclusion.acceptedReply(it)
            }
        }
        return false
    }

    override suspend fun typeText(text: String): String = typeText(text, clearFirst = false)

    override suspend fun typeText(text: String, clearFirst: Boolean): String =
        typeTextInternal(text, clearFirst = clearFirst, preferredHandleId = null)

    @Volatile
    private var cachedSolAdbImeId: String? = null
    private val solAdbImeCheckedOnce = AtomicBoolean(false)

    private fun resolveSolAdbImeIdIfAvailable(targetDisp: Int): String? {
        // SolAdbIme attaches strictly to Display 0; NEVER switch Display 0 IME for an off-screen VirtualDisplay!
        if (targetDisp != Display.DEFAULT_DISPLAY || !helperHub.connected.value) return null
        if (solAdbImeCheckedOnce.compareAndSet(false, true)) {
            val found = runCatching {
                val intent = Intent("android.view.InputMethod").setPackage(app.packageName)
                @Suppress("DEPRECATION")
                val services = app.packageManager.queryIntentServices(intent, 0)
                services.firstOrNull { ri ->
                    val name = ri.serviceInfo?.name.orEmpty()
                    name.contains("SolAdbIme", ignoreCase = true) || name.contains("ime", ignoreCase = true)
                }?.serviceInfo?.let { si -> "${si.packageName}/${si.name}" }
            }.getOrNull()
            cachedSolAdbImeId = found
        }
        return cachedSolAdbImeId
    }

    /**
     * Executes the strictly allowlisted self-OTA silent installation internal command
     * (`__sol_self_ota_install__:<sha256>:<stagedApkPath>`) when UID-2000 background shell is active.
     */
    fun runInternalSelfOtaShellCommand(command: String): String? {
        if (!helperHub.connected.value) return null
        if (!command.startsWith("__sol_self_ota_install__:")) return null
        return runCatching { helperHub.runShellCommand(command)?.second }.getOrNull()
    }

    private fun canonicalizeReadbackText(raw: String): String =
        Normalizer.normalize(raw, Normalizer.Form.NFKC)
            .replace(ZERO_WIDTH_CHARS_REGEX, "")
            .trim()

    private fun isMaskedPasswordText(raw: String): Boolean {
        val obs = canonicalizeReadbackText(raw)
        if (obs.isEmpty()) return false
        return obs.all { it == '•' || it == '*' || it == '●' || it == '·' || it == '\u2022' || it == '\u25CF' }
    }

    private fun readbackMatchesExpected(
        observed: String,
        expected: String,
        isPassword: Boolean = false,
    ): Boolean {
        val exp = canonicalizeReadbackText(expected)
        if (exp.isEmpty()) return true
        val obs = canonicalizeReadbackText(observed)
        if (obs.isEmpty()) return false
        if ((isPassword || isMaskedPasswordText(obs)) && obs.length == exp.length) return true
        return obs == exp || obs.contains(exp, ignoreCase = true)
    }

    private suspend fun typeTextInternal(
        text: String,
        clearFirst: Boolean,
        preferredHandleId: Int?,
    ): String = withContext(Dispatchers.IO) {
        invalidateTreeCache()
        if (text.isEmpty()) return@withContext "输入内容为空"
        val (vd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) return@withContext slotErr
        val a11y = SolOsAccessibilityService.instance ?: if (vd == null) awaitAccessibilityReady() else null
        if (vd == null && a11y == null && !helperHub.connected.value) return@withContext "OS 驱动未连接"

        val targetDisp = vd?.displayId ?: activeLocalBgDisplayId()
        recordActionDispatched(vd)
        val (pkg, act, _) = readActivityAndHierarchyHash()
        val bucket = currentScreenBucket()

        val incomingText = text
        val preserveExisting = !clearFirst

        suspend fun readFocusedInputReadbackFull(): ai.sol.next.core.graph.SolActionContractVerifier.FocusedNodeReadback {
            a11y?.readFocusedInputReadback(
                displayId = targetDisp,
                preferredHandleId = preferredHandleId,
                allowUniqueEditableFallback = true,
            )?.takeIf { it.available }?.let { rb ->
                val canon = canonicalizeReadbackText(rb.text)
                return rb.copy(text = canon, isPassword = rb.isPassword || isMaskedPasswordText(canon))
            }
            val shellText = if (helperHub.connected.value) {
                runCatching { helperHub.currentShell()?.readFocusedInputText(targetDisp) }.getOrNull()
            } else null
            val canon = canonicalizeReadbackText(shellText.orEmpty())
            return ai.sol.next.core.graph.SolActionContractVerifier.FocusedNodeReadback(
                available = shellText != null,
                text = canon,
                isPassword = isMaskedPasswordText(canon),
            )
        }

        suspend fun readCurrentInputText(): String = readFocusedInputReadbackFull().text

        val initialReadback = readFocusedInputReadbackFull()
        val initialReadbackAvailable = !clearFirst && initialReadback.available
        val initialExistingText = if (!clearFirst) initialReadback.text else ""
        val isPasswordTarget = initialReadback.isPassword
        val ctx = ai.sol.next.core.graph.SolActionContractVerifier.ActionContext(
            pkg = pkg,
            activity = act,
            screenBucket = bucket,
            targetKey = "focused_input",
            isPasswordField = isPasswordTarget,
        )
        val expectedFullText = if (!clearFirst && initialExistingText.isNotEmpty()) {
            initialExistingText + incomingText
        } else {
            incomingText
        }

        suspend fun tryClearFocusedBeforePaste(forceClear: Boolean = clearFirst) {
            if (!forceClear) return
            val cur = readCurrentInputText()
            if (cur.isBlank()) return
            val clearedA11y = a11y?.performTypeTextOnDisplay(
                displayId = targetDisp,
                text = "",
                clearFirst = true,
                preferredHandleId = preferredHandleId,
            ) == true
            if (clearedA11y && readCurrentInputText().isBlank()) return
            if (vd != null) {
                awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
                vd.performNodeAction(null, SolShellUiTree.ACTION_SET_TEXT, "")
                if (readCurrentInputText().isBlank()) return
                vd.clearFocusedText()
                delay(18L)
                if (readCurrentInputText().isBlank()) return
            } else if (helperHub.connected.value) {
                helperHub.currentShell()?.performNodeAction(targetDisp, null, SolShellUiTree.ACTION_SET_TEXT, "")
                if (readCurrentInputText().isBlank()) return
                helperHub.runShellCommand("input keycombination 113 29 && input keyevent 67")
                delay(22L)
            }
        }

        suspend fun moveCursorToEndForAppend() {
            if (vd != null) {
                awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
                vd.injectKey(KeyEvent.KEYCODE_MOVE_END)
            } else if (helperHub.connected.value) {
                helperHub.runShellCommand("input keyevent ${KeyEvent.KEYCODE_MOVE_END}")
            }
        }

        suspend fun resolveIncrementalWritePlan(targetText: String): Pair<Boolean, String> {
            if (clearFirst) return true to incomingText
            if (initialReadbackAvailable && initialExistingText.isNotEmpty()) {
                val curNow = readCurrentInputText()
                if (canonicalizeReadbackText(curNow) == canonicalizeReadbackText(initialExistingText)) {
                    return false to incomingText
                }
                return true to targetText
            }
            return false to incomingText
        }

        var writeAccepted = false
        val binding = if (vd != null && ai.sol.next.BuildConfig.SOL_CODEX_MOBILE)
            wechatBinding(vd) ?: return@withContext VirtualWechat.UNVERIFIED
        else VirtualWechat.Binding.NONE
        val protectedProfile = binding != VirtualWechat.Binding.NONE
        if (vd != null && pkg == VirtualWechat.PKG && ai.sol.next.BuildConfig.SOL_CODEX_MOBILE && !protectedProfile)
            return@withContext VirtualWechat.UNVERIFIED
        val outcome = contractVerifier.verifyAndHealType(
            expectedText = expectedFullText,
            clearFirst = clearFirst,
            submit = false,
            ctx = ctx,
            tierSettleMs = 14L,
            exec = object : ai.sol.next.core.graph.SolActionContractVerifier.TypeExecutors {
                // Tier 2: SolAdbIme (Display 0 ONLY — never touches VirtualDisplay focus!)
                override fun isSolImeAvailable(): Boolean =
                    resolveSolAdbImeIdIfAvailable(targetDisp) != null

                // Tier 1: Zero-Focus-Theft Native ACTION_SET_TEXT across ALL Android SDKs 29–37!
                // When `!clearFirst`: NEVER pass bare `incomingText` to ACTION_SET_TEXT (which wipes existing text!).
                // If existing text could not be read, skip ACTION_SET_TEXT in favor of cursor-end insertion/paste!
                override suspend fun writeViaActionSetText(text: String, clearFirst: Boolean): Boolean {
                    if (preserveExisting && !initialReadbackAvailable) {
                        return false
                    }
                    val completeText = text
                    val a11yOk = !protectedProfile && a11y?.performTypeTextOnDisplay(
                        displayId = targetDisp,
                        text = completeText,
                        clearFirst = true, // completeText already includes any preserved prefix
                        preferredHandleId = preferredHandleId,
                    ) == true
                    if (a11yOk) {
                        writeAccepted = true
                        awaitUiChangeEvent(targetDisp, 18L)
                        return true
                    }
                    // Shell UiAutomation ACTION_SET_TEXT across ALL SDKs 29..37 (BOTH VD & Display 0!)
                    val shellSetOk = if (vd != null) {
                        if (protectedProfile && wechatBinding(vd) != binding) return false
                        vd.performNodeAction(null, SolShellUiTree.ACTION_SET_TEXT, completeText) == 1
                    } else if (helperHub.connected.value) {
                        val sh = helperHub.currentShell()
                        sh?.performNodeAction(targetDisp, null, SolShellUiTree.ACTION_SET_TEXT, completeText) == 1
                    } else {
                        false
                    }
                    if (shellSetOk) {
                        writeAccepted = true
                        awaitUiChangeEvent(targetDisp, 30L)
                    }
                    return shellSetOk
                }

                // Tier 2: Display-0 SolAdbIme InputConnection.commitText (UTF-8 Chinese/English/Emoji)
                override suspend fun writeViaSolIme(text: String, clearFirst: Boolean, submit: Boolean): Boolean {
                    if (writeAccepted || protectedProfile) return false
                    val imeId = resolveSolAdbImeIdIfAvailable(targetDisp) ?: return false
                    val (shouldClearNow, commitPayload) = resolveIncrementalWritePlan(text)
                    val prevIme = helperHub.runShellCommand("settings get secure default_input_method")?.second?.trim().orEmpty()
                    val b64 = runCatching {
                        Base64.encodeToString(commitPayload.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                    }.getOrNull() ?: return false
                    return try {
                        helperHub.runShellCommand("ime enable $imeId && ime set $imeId")
                        delay(45L)
                        if (shouldClearNow) {
                            tryClearFocusedBeforePaste(forceClear = true)
                        } else {
                            moveCursorToEndForAppend()
                        }
                        val sent = helperHub.runShellCommand(
                            "am broadcast -a ai.sol.next.ACTION_IME_COMMIT_B64 --es text_b64 $b64 --ez submit $submit -p ${app.packageName}",
                        )?.first == 0
                        if (sent) {
                            writeAccepted = true
                            awaitUiChangeEvent(targetDisp, 40L)
                            val rb = readFocusedInputReadbackFull()
                            rb.text.isNotEmpty() && readbackMatchesExpected(rb.text, text, isPassword = isPasswordTarget || rb.isPassword)
                        } else {
                            false
                        }
                    } finally {
                        if (prevIme.isNotBlank() && prevIme != imeId && !prevIme.equals("null", ignoreCase = true)) {
                            helperHub.runShellCommand("ime set $prevIme")
                        }
                    }
                }

                // One scoped paste attempt. The recipient owns the original clip and restores it
                // only while its own temporary clip is still active.
                override suspend fun writeViaClipboardPaste(text: String, clearFirst: Boolean): Boolean {
                    if (writeAccepted || protectedProfile || isPasswordTarget) return false
                    val (replace, payload) = resolveIncrementalWritePlan(text)
                    val accepted = if (vd != null) {
                        if (activeVirtualDisplay() !== vd || vd.isSecureProtected) return false
                        if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE && wechatBinding(vd) != VirtualWechat.Binding.NONE)
                            return false
                        // Do not clear before paste: failure to acquire the clipboard must leave
                        // the existing editor intact. A replacement needs an atomic SET_TEXT.
                        if (replace && (!initialReadback.available || initialReadback.text.isNotEmpty())) return false
                        awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
                        vd.injectText(payload)
                    } else {
                        a11y?.performClipboardPasteOnDisplay(
                            displayId = targetDisp, text = payload, clearFirst = replace,
                            preferredHandleId = preferredHandleId,
                        ) == true
                    }
                    if (accepted) writeAccepted = true
                    return accepted
                }

                override suspend fun readFocusedNode(): ai.sol.next.core.graph.SolActionContractVerifier.FocusedNodeReadback =
                    readFocusedInputReadbackFull()
            },
        )
        outcome.detail
    }

    override suspend fun pinch(cxNorm: Int, cyNorm: Int, scale: Float, durationMs: Long): String = withContext(Dispatchers.IO) {
        invalidateTreeCache()
        val (vd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) return@withContext slotErr
        if (vd != null) {
            val ok = vd.injectPinchNorm(cxNorm, cyNorm, scale, durationMs)
            refreshTopPackageAsync(vd)
            val dir = if (scale >= 1f) "放大 ${"%.2f".format(scale)}x" else "缩小 ${"%.2f".format(scale)}x"
            return@withContext if (ok) "已在后台虚拟屏执行硬件双指缩放（中心 $cxNorm,$cyNorm · $dir · ${durationMs}ms）"
            else "后台虚拟屏双指缩放失败"
        }
        awaitAccessibilityReady(400L)?.performPinchNorm(cxNorm, cyNorm, scale, durationMs, displayId = activeLocalBgDisplayId())
            ?: "双指缩放需要后台虚拟屏或无障碍服务"
    }

    override suspend fun refreshObservedPage(frame:ai.sol.next.core.agent.UiSnapshot) = withContext(Dispatchers.IO) {
        val vd=activeVirtualDisplay()
        if(requiresBoundDisplay && vd==null || frame.displayId!=(vd?.displayId ?: activeLocalBgDisplayId()) ||
            currentForegroundPackage()!=frame.pkg) return@withContext
        SolOsAccessibilityService.instance?.refreshPageNodes(frame.displayId,frame.pkg)
        vd?.requestImmediateFrame()
        Unit
    }

    // A feed often has a horizontal tab strip and a vertical pager. ACTION_SCROLL_FORWARD
    // has no axis. Dispatch one straight track to the exact surface observed by the caller.
    override suspend fun advanceFeed(frame: ai.sol.next.core.agent.UiSnapshot, track: MultiTouchTrack) =
        withContext(Dispatchers.IO) {
            fun result(ok:Boolean) = ai.sol.next.core.agent.GroundedActionResult(
                ok, if(ok) "已上滑，等待视频切换" else "画面已变化或手势未完成",method="vertical_feed")
            slotBeforeActionGate?.invoke()
            val origin = clickOrigin ?: return@withContext result(false)
            val vd = origin.vd
            val display = frame.displayId
            fun sameSurface() = origin === clickOrigin && origin.snapshotId == frame.snapshotId &&
                origin.display == display && origin.pkg == frame.pkg && !handlesInvalidatedOnMain &&
                activeVirtualDisplay() === vd && (vd?.displayId ?: activeLocalBgDisplayId()) == display &&
                (vd != null || !requiresBoundDisplay) && currentForegroundPackage() == frame.pkg
            if (track.x1 != track.x2 || track.y1 <= track.y2 || track.points.isNotEmpty() || !sameSurface())
                return@withContext result(false)
            val tracks = listOf(track)
            val ok = if (vd != null) {
                awaitDisplay0TypingPauseIfLegacyVd(display)
                if (!vd.alignFirstGesture() || !sameSurface()) return@withContext result(false)
                val viewport = vd.viewportFlow.value ?: return@withContext result(false)
                if (viewport.inputWidth != origin.width || viewport.inputHeight != origin.height)
                    return@withContext result(false)
                vd.injectTimedMultiTouchNorm(tracks)
            } else {
                val service = awaitAccessibilityReady(400L) ?: return@withContext result(false)
                if (!sameSurface()) return@withContext result(false)
                service.performMultiTouchNorm(tracks,display).startsWith("已通过无障碍派发")
            }
            invalidateTreeCache()
            if (ok) recordActionDispatched(vd)
            result(ok)
        }

    override suspend fun multiTouch(tracks: List<MultiTouchTrack>): String = withContext(Dispatchers.IO) {
        invalidateTreeCache()
        if (tracks.size !in 1..5) return@withContext "执行失败：多点触控需要 1 至 5 条轨迹。"
        val original = activeVirtualDisplay()
        val localId = activeLocalBgDisplayId()
        val (vd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) return@withContext slotErr
        if ((original != null && original !== vd) || (vd != null && (!vd.alignFirstGesture() || activeVirtualDisplay() !== vd)))
            return@withContext "执行失败：窗口或方向已变化，请重新读取画面。"
        if (vd != null) {
            val ok = vd.injectTimedMultiTouchNorm(tracks)
            if (activeVirtualDisplay() !== vd) return@withContext "执行失败：虚拟屏已切换，触控未重放。"
            refreshTopPackageAsync(vd)
            return@withContext if (ok) "已在后台虚拟屏执行 ${tracks.size} 指并发触控（最大时长 ${tracks.maxOf { it.endMs }}ms）"
            else "执行失败：后台虚拟屏多指触控未完成，请核对画面与助手连接。"
        }
        val service = awaitAccessibilityReady(400L) ?: return@withContext "多指并发触控需要后台虚拟屏或无障碍服务"
        if (activeLocalBgDisplayId() != localId || requiresBoundDisplay)
            return@withContext "执行失败：目标屏幕已切换，请重新读取画面。"
        service.performMultiTouchNorm(tracks, displayId = localId)
    }

    override suspend fun recoverVirtualDisplaySurface(): Boolean = withContext(Dispatchers.IO) {
        if (isIsolatedPoolSlot) slotBeforeActionGate?.invoke()
        val vd = activeVirtualDisplay() ?: if (isIsolatedPoolSlot) null else ensureVirtualDisplay()
        if (vd == null) return@withContext false
        val since = android.os.SystemClock.uptimeMillis()
        if (isIsolatedPoolSlot) {
            if (vd.isSecureProtected) return@withContext false
            clickOrigin = null
            invalidateTreeCache(clearSom = true)
        }
        var replaced = false
        val restored = try {
            vd.recoverFrozenSurface { reason ->
                replaced = true
                if (isIsolatedPoolSlot) {
                    val recovered = slotRespawnProvider?.invoke(vd, "agent_$reason")
                    recovered != null && recovered !== vd && recovered.displayId > 0 &&
                        recovered.displayId != vd.displayId && slotObservationProvider?.invoke() === recovered
                } else {
                    respawnVirtualDisplayPreservingTask(vd, "agent_$reason") != null
                }
            }
        } catch (cancelled: CancellationException) {
            // Destroying the display also cancels its own health probe. Do not cancel
            // the entire task for that, but always propagate a caller cancellation.
            if (!currentCoroutineContext().isActive) throw cancelled
            false
        } catch (_: Exception) {
            false
        }
        restored && (replaced || !isIsolatedPoolSlot ||
            (activeVirtualDisplay() === vd && !vd.isSecureProtected && vd.lastNonBlackFrameMs >= since))
    }

    override suspend fun joystickHold(
        cx: Int,
        cy: Int,
        tx: Int,
        ty: Int,
        holdMs: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        invalidateTreeCache()
        val (vd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) return@withContext false
        val clampedHold = holdMs.coerceIn(80L, 12_000L)
        if (vd != null) {
            recordActionDispatched(vd)
            val ok = runCatching {
                vd.injectJoystickHoldNorm(
                    cx.coerceIn(0, 999),
                    cy.coerceIn(0, 999),
                    tx.coerceIn(0, 999),
                    ty.coerceIn(0, 999),
                    clampedHold,
                )
            }.getOrDefault(false)
            if (ok) refreshTopPackageAsync(vd)
            return@withContext ok
        }
        val a11y = awaitAccessibilityReady(400L) ?: return@withContext false
        val out = a11y.performDragNorm(
            x1 = cx.coerceIn(0, 999),
            y1 = cy.coerceIn(0, 999),
            x2 = tx.coerceIn(0, 999),
            y2 = ty.coerceIn(0, 999),
            holdMs = 0L,
            moveMs = 120L,
            settleMs = clampedHold,
            displayId = activeLocalBgDisplayId(),
        )
        !out.contains("失败") && !out.contains("取消")
    }

    override suspend fun inspectRegionOcr(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
    ): String = withContext(Dispatchers.IO) {
        val left = minOf(x1, x2).coerceIn(0, 998)
        val top = minOf(y1, y2).coerceIn(0, 998)
        val right = maxOf(x1, x2).coerceIn(left + 1, 999)
        val bottom = maxOf(y1, y2).coerceIn(top + 1, 999)
        val cap = captureLiveBitmapForPerception(preferFullResolution = true)
            ?: return@withContext "区域 OCR 失败：无法获取当前画面"
        val (bmp, shouldRecycle) = cap
        try {
            val boxes = SolVisionEngine.analyzeOcrInRegion(bmp, left, top, right, bottom)
            if (boxes.isEmpty()) {
                "区域 [$left,$top,$right,$bottom] 未识别到文字"
            } else {
                buildString {
                    appendLine("[ROI_OCR $left,$top,$right,$bottom] 共 ${boxes.size} 项：")
                    boxes.take(32).forEach { b ->
                        appendLine("\"${b.text}\" @(${b.xNorm},${b.yNorm}) [${b.leftNorm},${b.topNorm},${b.rightNorm},${b.bottomNorm}]")
                    }
                }.trim()
            }
        } finally {
            if (shouldRecycle && !bmp.isRecycled) bmp.recycle()
        }
    }

    override suspend fun pathDrag(
        points: List<Pair<Int, Int>>,
        holdMs: Long,
        durationMs: Long,
        settleMs: Long,
    ): String = withContext(Dispatchers.IO) {
        if (points.size < 2) return@withContext "路径拖动至少需要 2 个坐标点"
        invalidateTreeCache()
        val (vd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) return@withContext slotErr
        if (vd!=null && (!vd.alignFirstGesture() || activeVirtualDisplay()!==vd))
            return@withContext "执行失败：窗口或方向已变化，请重新读取画面。"
        if (vd != null) {
            recordActionDispatched(vd)
            // Keep pathDrag strictly continuous (single DOWN -> hold -> MOVE -> settle -> UP) even when holdMs > 0!
            val nativeOk = runCatching {
                vd.injectPathDragNorm(
                    points = points,
                    durationMs = durationMs.coerceIn(1L, 12_000L),
                    holdMs = holdMs,
                    settleMs = settleMs,
                )
            }.getOrDefault(false)
            if (nativeOk) {
                refreshTopPackageAsync(vd)
                return@withContext "已在后台虚拟屏执行 ${points.size} 航点平滑连续拖拽 (${points.first().first},${points.first().second})->(${points.last().first},${points.last().second})"
            }
            refreshTopPackageAsync(vd)
            return@withContext "执行失败：连续拖动的回执未确认，先核对画面，未分段重放。"
        }
        awaitAccessibilityReady(400L)?.performPathDragNorm(
            points = points,
            holdMs = holdMs,
            durationMs = durationMs,
            settleMs = settleMs,
            displayId = activeLocalBgDisplayId(),
        ) ?: "多航点连续拖拽需要后台虚拟屏或无障碍服务"
    }

    override suspend fun doubleTap(xNorm: Int, yNorm: Int): String = withContext(Dispatchers.IO) {
        invalidateTreeCache()
        val (vd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) return@withContext slotErr
        if (vd != null) {
            val ok1 = vd.injectTapNorm(xNorm, yNorm)
            delay(80L)
            val ok2 = vd.injectTapNorm(xNorm, yNorm)
            refreshTopPackageAsync(vd)
            return@withContext if (ok1 && ok2) "已在后台虚拟屏精准双击 ($xNorm,$yNorm)" else "后台虚拟屏双击失败"
        }
        awaitAccessibilityReady(400L)?.performDoubleTapNorm(xNorm, yNorm, displayId = activeLocalBgDisplayId())
            ?: "双击需要后台虚拟屏或无障碍服务"
    }

    override suspend fun realtimePlay(params: RealtimePlayParams): String = withContext(Dispatchers.Default) {
        val vetoToken = "realtime_play_${System.nanoTime()}"
        acquireGameZeroAnimVeto(vetoToken)
        try {
            invalidateTreeCache()
            if (!isIsolatedPoolSlot && settings.backgroundVirtualDisplay.value && !helperHub.connected.value) {
                trySilentReconnectHelper()
            }
            val (vd, slotErr) = requireIsolatedSlotVdOrFail(allowEnsure = true)
            if (slotErr != null) return@withContext slotErr
            val requestedApp = params.app.trim()
            val resolved = requestedApp.takeIf { it.isNotEmpty() }?.let {
                SolOsAccessibilityService.resolveInstalledPackage(app, it)
            }
            val cfg = SolVisualServoEngine.Config(
                app = resolved?.first ?: requestedApp,
                menuPath = params.menuPath,
                autoRetry = params.autoRetry,
                durationMs = params.durationMs,
                fireMode = params.fireMode,
                cueMode = params.cueMode,
                fireX = params.fireX,
                fireY = params.fireY,
                reloadX = params.reloadX,
                reloadY = params.reloadY,
                switchWeaponX = params.switchWeaponX,
                switchWeaponY = params.switchWeaponY,
                preferAutoWeapon = params.preferAutoWeapon,
                strafe = params.strafe,
                stopOnText = params.stopOnText,
                genre = params.genre,
                skillCoords = params.skillCoords,
            )
            if (vd == null) {
                val localVs = localVirtualScreen
                val a11y = awaitAccessibilityReady(800L)
                if (a11y == null && (localVs == null || !localVs.isActive())) {
                    return@withContext "实时游戏引擎需要后台独立屏或无障碍服务，请先开启无障碍权限后重试。"
                }
                if (requestedApp.isNotEmpty()) {
                    val targetPkg = resolved?.first ?: requestedApp
                    val curFg = currentForegroundPackage()
                    if (!curFg.equals(targetPkg, ignoreCase = true)) {
                        openApp(requestedApp)
                        delay(500L)
                    }
                }
                return@withContext SolVisualServoEngine.runForegroundFallback(
                    a11y = a11y,
                    localVs = localVs,
                    topPkgProvider = { currentForegroundPackage() },
                    config = cfg,
                )
            }
            if (requestedApp.isNotEmpty()) {
                val pkg = resolved?.first ?: requestedApp
                val curTop = vd.topPackage()
                if (!curTop.equals(pkg, ignoreCase = true)) {
                    val ok = vd.startApp(pkg)
                    if (ok) {
                        lastVirtualTopPkg = pkg
                        syncHostedGameKeepAlive(vd, pkg)
                        onVirtualStateChanged(true, pkg)
                        if (!isIsolatedPoolSlot) {
                            SolDualMindTelemetry.global.setBackgroundDisplayActive(true, pkg)
                        }
                        refreshTopPackageAsync(vd)
                    } else if (isIsolatedPoolSlot || !currentAndVerified(vd)) {
                        return@withContext "执行失败：独立虚拟屏 #${vd.displayId} 启动「$requestedApp」失败，已阻止回退主屏"
                    } else if (resolved != null) {
                        val a11y = awaitAccessibilityReady(800L)
                        if (a11y != null) {
                            SolOsAccessibilityService.openAppOnMain(app, requestedApp)
                            delay(750L)
                            return@withContext SolVisualServoEngine.runForegroundFallback(
                                a11y = a11y,
                                localVs = localVirtualScreen,
                                topPkgProvider = { currentForegroundPackage() },
                                config = cfg,
                            )
                        }
                    }
                }
            }
            SolVisualServoEngine.run(vd = vd, config = cfg)
        } finally {
            releaseGameZeroAnimVeto(vetoToken)
        }
    }

    override suspend fun discoverAppFunctions(packageHint: String): String = withContext(Dispatchers.IO) {
        ai.sol.next.os.SolAppFunctionBridge.discoverSummary(app, packageHint)
    }

    override suspend fun openApp(query: String): String = withContext(Dispatchers.IO) {
        invalidateTreeCache(clearSom = true)
        lastActivityLaunchUptimeMs = android.os.SystemClock.uptimeMillis()
        val clean = query.trim()
        if (clean.isEmpty()) return@withContext "未提供应用名称"
        if (!isIsolatedPoolSlot && settings.backgroundVirtualDisplay.value && !helperHub.connected.value) {
            trySilentReconnectHelper()
        }
        if (VirtualWechat.ambiguous(clean)) return@withContext "执行失败：请单独指定主微信或微信分身。"
        val cloned = VirtualWechat.wantsClone(clean)
        if (cloned && !VirtualWechat.cloneLabel(clean)) return@withContext VirtualWechat.UNAVAILABLE
        val resolved = if (cloned) VirtualWechat.PKG to "微信分身"
            else SolOsAccessibilityService.resolveInstalledPackage(
                app, VirtualWechat.normalized(clean), allowPartial = !isIsolatedPoolSlot,
            )
        if (isIsolatedPoolSlot && resolved == null)
            return@withContext "执行失败：未找到唯一匹配的已安装应用，未切换应用。"
        val (vd, slotErr) = requireIsolatedSlotVdOrFail(allowEnsure = true)
        if (slotErr != null) return@withContext slotErr
        if (cloned && vd == null) return@withContext VirtualWechat.UNAVAILABLE
        if (vd != null) {
            val pkg = resolved?.first ?: clean
            val label = resolved?.second ?: clean
            if (pkg == VirtualWechat.PKG && isIsolatedPoolSlot && slotAllowsWechat?.invoke(cloned) != true)
                return@withContext VirtualWechat.UNVERIFIED
            if (isIsolatedPoolSlot) {
                val d0Fg = SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay()
                    ?.takeIf { it.isNotBlank() } ?: SolOsAccessibilityService.foregroundPkg.value
                if (d0Fg.equals(pkg, ignoreCase = true)) {
                    return@withContext "「$label」正在主屏前台运行，已避免抢占主屏"
                }
            }
            awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
            if (isIsolatedPoolSlot) {
                slotLaunchGuard?.invoke(vd, pkg)?.let { return@withContext "执行失败：$it" }
                if (activeVirtualDisplay() !== vd || vd.isSecureProtected)
                    return@withContext "执行失败：目标虚拟屏已变化或受保护，未启动应用。"
            }
            val wechat = pkg == VirtualWechat.PKG
            val alreadyForeground = if (wechat) !cloned && vd.primaryWechatOnTop()
                else isIsolatedPoolSlot && vd.topPackage().equals(pkg, true)
            if ((isIsolatedPoolSlot || wechat) && (activeVirtualDisplay() !== vd || vd.isSecureProtected))
                return@withContext "执行失败：目标虚拟屏已变化或受保护，未启动应用。"
            val startedAt = android.os.SystemClock.uptimeMillis()
            val ok = alreadyForeground || if (cloned) vd.startWechatClone() else vd.startApp(pkg)
            if (wechat && !ok) return@withContext if (cloned) VirtualWechat.UNAVAILABLE else VirtualWechat.UNVERIFIED
            if (ok) {
                if (!alreadyForeground) recordActionDispatched(vd)
                if (SolGameRuntimeClassifier.isStaticGamePackage(app, pkg)) {
                    acquireGameZeroAnimVeto("display_game_${vd.displayId}")
                }
                syncHostedGameKeepAlive(vd, pkg)
                registerVirtualDisplayInputGeometry(vd)
                // An already visible static window need not emit another accessibility event.
                // Skip only the event wait, retaining all live display and package checks below.
                val reuse = isIsolatedPoolSlot && SlotLaunchPolicy.canSkipWindowEvent(
                    foreground = alreadyForeground,
                    active = vd.displayState.value == SolVirtualDisplay.DisplayContentState.ACTIVE,
                    protected = vd.isSecureProtected, frameMs = vd.lastNonBlackFrameMs,
                    now = android.os.SystemClock.uptimeMillis(), maxAgeMs = SolVirtualDisplay.MAX_AI_FRAME_AGE_MS,
                )
                if (!reuse) awaitUiChangeEvent(vd.displayId, if (_zeroAnimationActive.value) 95L else 180L)
                if (isIsolatedPoolSlot) {
                    val deadline = startedAt + 2400L
                    while (activeVirtualDisplay() === vd && !vd.isSecureProtected &&
                        android.os.SystemClock.uptimeMillis() < deadline) {
                        val observed = vd.frameSequence.value
                        if (vd.topPackage().equals(pkg, true)) break
                        val left = deadline - android.os.SystemClock.uptimeMillis()
                        if (left > 0L) VirtualFrameWait(minOf(80L, left), android.os.SystemClock::uptimeMillis)
                            .awaitForegroundRetry(vd.frameSequence, observed)
                    }
                    if (activeVirtualDisplay() !== vd || !vd.topPackage().equals(pkg, true) || vd.isSecureProtected)
                        return@withContext "执行失败：未能核实「$label」在目标屏前台，未继续操作。"
                }
                if (wechat && (activeVirtualDisplay() !== vd || vd.isSecureProtected ||
                    !VirtualWechat.matches(wechatBinding(vd), cloned))) return@withContext VirtualWechat.UNVERIFIED
                val dismissed = if (wechat || alreadyForeground) null else dismissTransientSplashPopupsOnDisplay(vd.displayId, vd, pkg)
                if (isIsolatedPoolSlot) {
                    val painted = !vd.isSecureProtected && (if (alreadyForeground) vd.lastNonBlackFrameMs > 0L
                        else vd.waitForFreshFrameSince(startedAt, 0L, 900L))
                    if (!SlotLaunchPolicy.confirmed(pkg, vd.topPackage(), activeVirtualDisplay() === vd,
                            painted && !vd.isSecureProtected)) {
                        return@withContext "执行失败：启动后未核实「$label」的前台窗口和画面，请检查当前屏幕。"
                    }
                }
                if (wechat && !VirtualWechat.matches(wechatBinding(vd), cloned)) return@withContext VirtualWechat.UNVERIFIED
                lastVirtualTopPkg = pkg
                handlesInvalidatedOnMain = false
                registerVirtualDisplayInputGeometry(vd)
                onVirtualStateChanged(true, pkg)
                if (!isIsolatedPoolSlot) {
                    SolDualMindTelemetry.global.setBackgroundDisplayActive(true, pkg)
                }
                refreshTopPackageAsync(vd)
                val adNote = if (dismissed != null) " · 已自动跳过「$dismissed」" else ""
                return@withContext "已在后台独立屏 #${vd.displayId} 启动「$label」($pkg)$adNote"
            }
            if (resolved == null) {
                return@withContext "未找到匹配「$clean」的已安装应用"
            }
            if (isIsolatedPoolSlot || ai.sol.next.BuildConfig.SOL_CODEX_MOBILE || !currentAndVerified(vd)) {
                return@withContext "独立虚拟屏 #${vd.displayId} 暂未能直接启动「$label」（请确认未被主屏或其他虚拟屏占用）"
            }
            // Virtual Display launch failed for an installed app -> release empty VD & fall back cleanly to Display 0!
            Log.w(TAG, "vd.startApp($pkg) failed on display #${vd.displayId}; releasing VD & falling back cleanly to Display 0")
            releaseVirtualDisplayIfCurrent(vd)
            if (requiresBoundDisplay) return@withContext "执行失败：目标屏幕已切换，请重新读取画面。"
            handlesInvalidatedOnMain = false
            pendingDisplaySwitchNotice.set(null)
            val fallbackRes = SolOsAccessibilityService.openAppOnMain(app, clean)
            if (isGamePackageOrEngine(pkg)) {
                delay(750L)
            }
            val fallbackOk = !fallbackRes.contains("失败") && !fallbackRes.startsWith("未找到")
            return@withContext if (fallbackOk) {
                "后台独立屏暂不支持直接启动「$label」，已自动切换主屏打开：$fallbackRes"
            } else {
                fallbackRes
            }
        }
        // HarmonyOS / HyperOS Zero-ADB Background Launch (Independent Offscreen VirtualDisplay -> HarmonyOS Mini-Freeform!)
        val localVs = localVirtualScreen
        if (localVs != null && localVs.isActive() && resolved != null) {
            val launchIntent = app.packageManager.getLaunchIntentForPackage(resolved.first)
            if (launchIntent != null) {
                val ch = localVs.launchIntentInBackground(launchIntent, preferFreeform = true)
                val targetDisp = activeLocalBgDisplayId()
                awaitUiChangeEvent(targetDisp, if (_zeroAnimationActive.value) 140L else 260L)
                handlesInvalidatedOnMain = false
                pendingDisplaySwitchNotice.set(null)
                if (ch != SolLocalVirtualScreen.LaunchChannel.MAIN_DISPLAY_FALLBACK) {
                    lastVirtualTopPkg = resolved.first
                    onVirtualStateChanged(true, resolved.first)
                    SolDualMindTelemetry.global.setBackgroundDisplayActive(true, resolved.first)
                } else {
                    // Never emit virtual-active=true when launch fell back to main Display 0!
                    onVirtualStateChanged(false, "")
                    SolDualMindTelemetry.global.setBackgroundDisplayActive(false)
                }
                val chTag = when (ch) {
                    SolLocalVirtualScreen.LaunchChannel.INDEPENDENT_OFFSCREEN -> "后台独立屏#$targetDisp"
                    SolLocalVirtualScreen.LaunchChannel.HARMONY_MINI_FREEFORM -> "后台小窗"
                    SolLocalVirtualScreen.LaunchChannel.MAIN_DISPLAY_FALLBACK -> "主屏直达"
                }
                return@withContext "$chTag 已启动「${resolved.second}」(${resolved.first})"
            }
        }
        val mainRes = SolOsAccessibilityService.openAppOnMain(app, clean)
        val launchedPkg = resolved?.first ?: clean
        val mainOk = !mainRes.contains("失败") && !mainRes.startsWith("未找到")
        if (mainOk) {
            handlesInvalidatedOnMain = false
            pendingDisplaySwitchNotice.set(null)
            // Bounded event-driven settle wait on Display 0 so the target app is actually on screen before the
            // very next snapshot (wakes immediately in ~80-180ms on warm launch; eliminates wasted blank/Sol Next turns!).
            if (SolOsAccessibilityService.instance != null && !isGamePackageOrEngine(launchedPkg)) {
                val deadline = android.os.SystemClock.uptimeMillis() + if (_zeroAnimationActive.value) 380L else 720L
                while (android.os.SystemClock.uptimeMillis() < deadline) {
                    val fg = SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay().orEmpty()
                    if (fg.equals(launchedPkg, ignoreCase = true) ||
                        (fg.isNotBlank() && fg != app.packageName && launchedPkg == clean)
                    ) break
                    awaitUiChangeEvent(Display.DEFAULT_DISPLAY, (deadline - android.os.SystemClock.uptimeMillis()).coerceIn(55L, 180L))
                }
                val dismissed = dismissTransientSplashPopupsOnDisplay(Display.DEFAULT_DISPLAY, vd = null)
                if (dismissed != null) {
                    return@withContext "$mainRes · 已自动跳过「$dismissed」"
                }
            }
        }
        if (isGamePackageOrEngine(launchedPkg)) {
            // Landscape games trigger Android 14-16 fixed-rotation transition (ROTATION_0 -> ROTATION_90):
            // wait 750ms for the display rotation to commit so the VERY FIRST screenshot is 100% upright!
            delay(750L)
        }
        mainRes
    }

    /**
     * Top Mainstream App & System Settings Deep-Link Instant Teleport:
     * Launches URI schemes and `android-settings://` subpages directly onto the background virtual display (~250ms),
     * auto-dismisses safe splash ads/permission dialogs via the on-device reflex arc, and falls back to openApp if unhandled.
     */
    override suspend fun launchSearch(appName:String, packageName:String, query:String):Boolean = withContext(Dispatchers.IO) {
        val intent=SolSearchLaunch.intent(app,appName,packageName,query) ?: return@withContext false
        if (!isIsolatedPoolSlot && settings.backgroundVirtualDisplay.value && !helperHub.connected.value)
            trySilentReconnectHelper()
        val (vd,err)=requireIsolatedSlotVdOrFail(allowEnsure=true)
        if(err!=null)return@withContext false
        invalidateTreeCache(clearSom=true)
        lastActivityLaunchUptimeMs=android.os.SystemClock.uptimeMillis()
        val launched=if(vd!=null) {
            awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
            activeVirtualDisplay()===vd && SolSearchLaunch.launch(vd,intent)
        } else {
            if(isIsolatedPoolSlot || settings.backgroundVirtualDisplay.value || activeLocalBgDisplayId()!=Display.DEFAULT_DISPLAY)
                return@withContext false
            try {
                (SolOsAccessibilityService.instance ?: app).startActivity(intent)
                true
            } catch(_:android.content.ActivityNotFoundException) { false }
              catch(_:SecurityException) { false }
        }
        if(launched) {
            handlesInvalidatedOnMain=false
            if(vd!=null) {
                registerVirtualDisplayInputGeometry(vd)
                refreshTopPackageAsync(vd)
            }
        }
        launched
    }

    override suspend fun openDeepLink(target: String, query: String): String = withContext(Dispatchers.IO) {
        invalidateTreeCache(clearSom = true)
        lastActivityLaunchUptimeMs = android.os.SystemClock.uptimeMillis()
        val resolved = SolDeepLinkCatalog.resolve(target, query)
            ?: return@withContext openApp(target)
        if (!isIsolatedPoolSlot && settings.backgroundVirtualDisplay.value && !helperHub.connected.value) {
            trySilentReconnectHelper()
        }
        val isSettingsAction = resolved.uri.startsWith("android-settings://")
        val settingsAct = if (isSettingsAction) resolved.uri.removePrefix("android-settings://").trim() else ""
        val (vd, slotErr) = requireIsolatedSlotVdOrFail(allowEnsure = true)
        if (slotErr != null) return@withContext slotErr
        if (vd != null) {
            awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
            val launched = if (isSettingsAction) {
                vd.startUri(settingsAct, null) ||
                    (!ai.sol.next.BuildConfig.SOL_CODEX_MOBILE && settingsAct != Settings.ACTION_SETTINGS &&
                        vd.startUri(Settings.ACTION_SETTINGS, null))
            } else {
                vd.startUri(Intent.ACTION_VIEW, resolved.uri)
            }
            if (launched) {
                handlesInvalidatedOnMain = false
                registerVirtualDisplayInputGeometry(vd)
                awaitUiChangeEvent(vd.displayId, if (_zeroAnimationActive.value) 95L else 180L)
                val dismissed = dismissTransientSplashPopups(vd)
                registerVirtualDisplayInputGeometry(vd)
                refreshTopPackageAsync(vd)
                val adNote = if (dismissed != null) " · ⚡端侧自动跳过「$dismissed」" else ""
                return@withContext "⚡ Deep-Link 直达成功：${resolved.description}$adNote"
            }
        } else if (!isIsolatedPoolSlot) {
            val mainOk = runCatching {
                val intent = if (isSettingsAction) {
                    Intent(settingsAct).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                } else {
                    Intent(Intent.ACTION_VIEW, Uri.parse(resolved.uri)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                val localVs = localVirtualScreen
                if (localVs != null && localVs.isActive()) {
                    localVs.launchIntentInBackground(intent, preferFreeform = true)
                    awaitUiChangeEvent(activeLocalBgDisplayId(), 260L)
                } else {
                    // Use SolOsAccessibilityService context first to bypass Android 14–16 BAL blocks from overlay/voice!
                    val launcherCtx: Context = SolOsAccessibilityService.instance ?: app
                    runCatching { launcherCtx.startActivity(intent) }.onFailure { app.startActivity(intent) }
                    // Bounded event-driven settle wait until target app leaves Sol Next's own foreground (typically 60-180ms warm)
                    val deadline = android.os.SystemClock.uptimeMillis() + if (_zeroAnimationActive.value) 320L else 680L
                    while (android.os.SystemClock.uptimeMillis() < deadline) {
                        val fg = SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay().orEmpty()
                        if (fg.isNotBlank() && fg != app.packageName) break
                        awaitUiChangeEvent(Display.DEFAULT_DISPLAY, (deadline - android.os.SystemClock.uptimeMillis()).coerceIn(60L, 220L))
                    }
                }
                true
            }.getOrDefault(false)
            if (mainOk) {
                handlesInvalidatedOnMain = false
                return@withContext "⚡ Deep-Link 直达成功：${resolved.description}"
            }
        }
        if (vd != null && ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) {
            return@withContext "未能核实链接已在该虚拟屏打开，请先检查屏幕。"
        }
        if (resolved.fallbackAppQuery.isNotBlank()) {
            return@withContext openApp(resolved.fallbackAppQuery)
        }
        "Deep-Link 打开失败：${resolved.uri}"
    }

    /**
     * Launches an App Store `market://` or store web URI directly onto whichever display the agent is
     * currently watching (Background Virtual Display first; if an OEM App Store refuses non-default
     * displays, cleanly transitions to Display 0 so the agent's real-time eyes immediately see the Store
     * install button without getting stranded on a blank Virtual Display!).
     */
    suspend fun launchStoreUriOnActiveDisplay(uri: String): Boolean = withContext(Dispatchers.IO) {
        val cleanUri = uri.trim()
        if (cleanUri.isEmpty()) return@withContext false
        invalidateTreeCache(clearSom = true)
        lastActivityLaunchUptimeMs = android.os.SystemClock.uptimeMillis()
        val vd = activeVirtualDisplay()
        if (requiresBoundDisplay && vd == null) return@withContext false
        if (vd != null) {
            awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
            val prevTop = vd.topPackage().orEmpty()
            val started = runCatching { vd.startUri(Intent.ACTION_VIEW, cleanUri) }.getOrDefault(false)
            if (started) {
                recordActionDispatched(vd)
                registerVirtualDisplayInputGeometry(vd)
                awaitUiChangeEvent(vd.displayId, if (_zeroAnimationActive.value) 140L else 260L)
                val newTop = vd.topPackage().orEmpty()
                if (newTop.isNotBlank() &&
                    newTop != app.packageName &&
                    (newTop != prevTop || ai.sol.next.os.SolUniversalAppInstaller.isOfficialAppStorePackage(newTop))
                ) {
                    lastVirtualTopPkg = newTop
                    handlesInvalidatedOnMain = false
                    refreshTopPackageAsync(vd)
                    return@withContext true
                }
            }
            if (isIsolatedPoolSlot || !currentAndVerified(vd)) return@withContext false
            // OEM App Store refused non-default Virtual Display -> release VD cleanly so Display 0 takes over seamlessly!
            releaseVirtualDisplayIfCurrent(vd)
            if (requiresBoundDisplay) return@withContext false
            handlesInvalidatedOnMain = false
            pendingDisplaySwitchNotice.set(null)
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(cleanUri)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launcherCtx: Context = SolOsAccessibilityService.instance ?: app
        val mainOk = runCatching {
            launcherCtx.startActivity(intent)
            true
        }.getOrElse {
            runCatching {
                app.startActivity(intent)
                true
            }.getOrDefault(false)
        }
        if (mainOk) {
            handlesInvalidatedOnMain = false
            awaitUiChangeEvent(Display.DEFAULT_DISPLAY, if (_zeroAnimationActive.value) 140L else 260L)
        }
        mainOk
    }

    /**
     * On-Device <2ms Splash-Ad & Permission-Popup Reflex Arc:
     * Only explicitly labelled ad controls are eligible. Permission and setup prompts require the user.
     */
    private suspend fun dismissTransientSplashPopups(vd: SolVirtualDisplay): String? =
        dismissTransientSplashPopupsOnDisplay(vd.displayId, vd = vd)

    private suspend fun dismissTransientSplashPopupsOnDisplay(
        displayId: Int, vd: SolVirtualDisplay?, expectedPackage: String? = null,
    ): String? {
        val dismissedLabels = mutableListOf<String>()
        val (dw, dh) = if (vd != null) {
            vd.width to vd.height
        } else {
            SolOsAccessibilityService.instance?.inputDisplaySize(displayId) ?: (1080 to 2400)
        }
        for (pass in 0 until 2) {
            // Strictly use raw ~2ms A11y tree — NEVER trigger 420-850ms OCR during a cold splash screen!
            val rawDump = runCatching {
                SolOsAccessibilityService.instance?.dumpUiGraphForDisplay(displayId, dw, dh)
            }.getOrNull().orEmpty()
            if (rawDump.isBlank()) break
            var matchedLabel: String? = null
            for (line in rawDump.lineSequence()) {
                // Never match input boxes [I] or checkboxes/switches [S0]/[S1]!
                if (line.contains("]I\"") || line.contains("]S0\"") || line.contains("]S1\"")) continue
                val qMatch = Regex("\"([^\"]{1,16})\"").find(line) ?: continue
                val label = qMatch.groupValues[1].trim()
                if (label.isEmpty() || label.length > 14) continue
                if (SlotLaunchPolicy.isExplicitAdDismiss(label)) {
                    matchedLabel = label
                    break
                }
            }
            if (matchedLabel == null) {
                if (vd != null && hasMeaningfulUiTree(rawDump)) {
                    cachedTree = CachedTreeEntry(
                        displayId = vd.displayId,
                        frameSig = vd.currentFrameSignature(),
                        capturedAtMs = android.os.SystemClock.uptimeMillis(),
                        summary = "mode=background_virtual_display\n$rawDump",
                    )
                }
                break
            }
            if (vd != null && (activeVirtualDisplay() !== vd || vd.isSecureProtected ||
                expectedPackage != null && !vd.topPackage().equals(expectedPackage, true))) break
            // Try ~1ms in-process Accessibility click BEFORE cross-process Binder UiAutomation!
            val clicked = runCatching {
                SolOsAccessibilityService.instance
                    ?.performClickTextOnDisplay(displayId, matchedLabel)
                    ?.let { it.isNotBlank() && !it.startsWith("未找到") && !it.startsWith("无障碍") && !it.startsWith("失败") } == true ||
                    (vd != null && vd.performNodeAction(matchedLabel, SolShellUiTree.ACTION_CLICK) == 1)
            }.getOrDefault(false)
            if (!clicked) break
            invalidateTreeCache()
            SolDualMindTelemetry.global.recordStep(
                decision = "⚡端侧反射自动跳过「$matchedLabel」",
                success = true,
                mode = ai.sol.next.core.brain.DualMindMode.SYSTEM0_SKILL,
                activeApp = vd?.topPackage() ?: SolOsAccessibilityService.foregroundPackageForDisplay(displayId),
                engines = listOf("SplashReflex"),
            )
            dismissedLabels += matchedLabel
            awaitUiChangeEvent(displayId, if (_zeroAnimationActive.value) 55L else 95L)
        }
        return dismissedLabels.takeIf { it.isNotEmpty() }?.joinToString(" + ")
    }

    override suspend fun semanticAction(kind: String, target: String): String = withContext(Dispatchers.IO) {
        invalidateTreeCache(clearSom = true)
        lastActivityLaunchUptimeMs = android.os.SystemClock.uptimeMillis()
        val k = kind.trim().lowercase()
        val t = target.trim()
        val deepLink = resolveSemanticDeepLink(k, t)
        if (!isIsolatedPoolSlot && settings.backgroundVirtualDisplay.value && !helperHub.connected.value) {
            trySilentReconnectHelper()
        }
        val (vd, slotErr) = requireIsolatedSlotVdOrFail(allowEnsure = true)
        if (slotErr != null) return@withContext slotErr
        // On Zero-ADB HarmonyOS (vd == null), run alarm/timer silently via AlarmClock.EXTRA_SKIP_UI = true
        // so creating an alarm or countdown NEVER hijacks the user's foreground screen!
        val silentBg = vd == null
        val extras = buildSemanticExtras(k, t, silentBackground = silentBg)
        if (vd != null && deepLink != null) {
            awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
            val launched = vd.startIntent(deepLink.primaryAction, deepLink.uri, extras) ||
                (deepLink.fallbackAction != null && vd.startIntent(deepLink.fallbackAction, deepLink.fallbackUri, extras))
            if (launched) {
                // Clock HandleApiCalls posts TWO window events (1: HandleSetApiCalls trampoline, 2: DeskClock):
                // event-driven 2-phase await wakes the exact ms DeskClock renders with zero race against next App!
                if (k == "alarm" || k == "timer") {
                    awaitUiChangeEvent(vd.displayId, 160L)
                    awaitUiChangeEvent(vd.displayId, 200L)
                } else {
                    val settleMs = when {
                        k == "contact" || k == "contacts" || k == "calendar" -> 220L
                        _zeroAnimationActive.value -> 80L
                        else -> 140L
                    }
                    awaitUiChangeEvent(vd.displayId, settleMs)
                }
                refreshTopPackageAsync(vd)
                val desc = if (t.isNotEmpty()) " ($t)" else ""
                return@withContext "⚡已在后台虚拟屏一步直达并执行系统语义：$k$desc"
            }
        }
        if (isIsolatedPoolSlot || vd != null && !currentAndVerified(vd)) {
            return@withContext "执行失败：独立虚拟屏暂不支持该系统语义动作 ($k)，已阻止回退主屏"
        }
        if (deepLink != null) {
            val ch = launchSemanticDeepLinkOnMain(deepLink, k, extras)
            if (ch != null) {
                val targetDisp = activeLocalBgDisplayId()
                if (k == "alarm" || k == "timer") {
                    // Silent background AlarmClock.EXTRA_SKIP_UI=true needs only a brief commit settle (no UI pop!)
                    delay(140L)
                } else {
                    awaitUiChangeEvent(targetDisp, if (k == "contact" || k == "contacts") 240L else 140L)
                }
                val modeTag = when {
                    silentBg && (k == "alarm" || k == "timer") -> "（🟢 鸿蒙后台静默直达 · 主屏零打扰）"
                    ch == SolLocalVirtualScreen.LaunchChannel.INDEPENDENT_OFFSCREEN -> "（🟢 免ADB后台独立虚拟屏#$targetDisp）"
                    ch == SolLocalVirtualScreen.LaunchChannel.HARMONY_MINI_FREEFORM -> "（🟡 鸿蒙免ADB自由小窗）"
                    else -> ""
                }
                return@withContext "⚡已直达并执行系统语义：$k" + (if (t.isNotEmpty()) " ($t)" else "") + modeTag
            }
        }
        SolOsAccessibilityService.executeSemanticIntentOnMain(app, kind, target)
    }

    private fun launchSemanticDeepLinkOnMain(
        link: SemanticDeepLink,
        kind: String,
        extras: Bundle? = null,
    ): SolLocalVirtualScreen.LaunchChannel? {
        val mime = extras?.getString("__sol_mime_type__")?.takeIf { it.isNotBlank() }
        val cleanExtras = extras?.let { Bundle(it).apply { remove("__sol_mime_type__") } }
        fun tryLaunch(action: String, uri: String?): SolLocalVirtualScreen.LaunchChannel? = runCatching {
            val intent = Intent(action).apply {
                when {
                    !uri.isNullOrBlank() && mime != null -> setDataAndType(Uri.parse(uri), mime)
                    !uri.isNullOrBlank() -> data = Uri.parse(uri)
                    mime != null -> type = mime
                }
                if (cleanExtras != null && !cleanExtras.isEmpty) putExtras(cleanExtras)
                if (kind == "notifications" && action == Settings.ACTION_APP_NOTIFICATION_SETTINGS) {
                    putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName)
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            val localVs = localVirtualScreen
            if (localVs != null && localVs.isActive() && kind !in setOf("alarm", "timer")) {
                localVs.launchIntentInBackground(intent, preferFreeform = true)
            } else {
                app.startActivity(intent)
                SolLocalVirtualScreen.LaunchChannel.MAIN_DISPLAY_FALLBACK
            }
        }.getOrNull()
        return tryLaunch(link.primaryAction, link.uri)
            ?: link.fallbackAction?.let { tryLaunch(it, link.fallbackUri) }
    }

    override suspend fun globalAction(action: String): String = withContext(Dispatchers.IO) {
        invalidateTreeCache(clearSom = true)
        val act = action.trim().lowercase()
        val (vd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) return@withContext slotErr
        if (vd != null) {
            if (act == "back") {
                // Race-proof 3-tier Back on VirtualDisplay:
                // Snapshot BEFORE synchronous Binder injectBack() so <5ms window transitions are NEVER missed
                // (preventing accidental double-Back exits!).
                val a11y = SolOsAccessibilityService.instance
                val beforeSig = vd.currentFrameSignature()
                val beforeTreeFp = a11y?.captureLiveStateFingerprint(vd.displayId).orEmpty()
                val beforeTopPkg = vd.topPackage()
                val transition = CliBackTransition {
                    // Read the local signature before walking the live accessibility tree.
                    fun differs(before: String, read: () -> String): Boolean =
                        before.isNotEmpty() && read().let { it.isNotEmpty() && it != before }
                    differs(beforeSig, vd::currentFrameSignature) ||
                        differs(beforeTreeFp) { a11y?.captureLiveStateFingerprint(vd.displayId).orEmpty() } ||
                        differs(beforeTopPkg, vd::topPackage)
                }
                // Android 13 (API <= 33) Anti-IME-Theft Back Path:
                // Try pure zero-KeyEvent, zero-MotionEvent Accessibility Back button click FIRST on non-game apps!
                if (isLegacyFocusStealingVd(vd.displayId) && !isGameOnVirtualDisplay(vd)) {
                    var hit = if (a11y?.performPureBackClickOnDisplay(vd.displayId, vd.width, vd.height) != null) 1 else 0
                    // Skip an unavailable shell channel before attempting the action.
                    // A lost reply after dispatch must not turn into a second navigation.
                    if (hit == 0 && (!isIsolatedPoolSlot || runCatching {
                            helperHub.currentShell()?.isUiAutomationReady() == true
                        }.getOrDefault(false))) {
                        hit = vd.performNodeAction("Navigate up", SolShellUiTree.ACTION_CLICK)
                        if (hit == 0 || hit < 0 && !isIsolatedPoolSlot)
                            hit = vd.performNodeAction("返回", SolShellUiTree.ACTION_CLICK)
                    }
                    if (hit == 1 || hit < 0 && isIsolatedPoolSlot) {
                        val changed = transition.await(event = {
                            awaitUiChangeEvent(vd.displayId, if (_zeroAnimationActive.value) 130L else 190L)
                        })
                        refreshTopPackageAsync(vd)
                        return@withContext when {
                            changed -> "已在后台虚拟屏通过免触控导航控件执行返回（防抢输入法）"
                            hit == 1 -> CliBackTransition.PENDING
                            else -> CliBackTransition.UNCERTAIN
                        }
                    }
                    awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
                    if (isIsolatedPoolSlot) {
                        slotBeforeActionGate?.invoke()
                        if (activeVirtualDisplay() !== vd || vd.isSecureProtected) return@withContext CliBackTransition.UNCERTAIN
                    }
                }
                val keyOk = vd.injectBack()
                if (CliBackTransition.stopAfterKey(keyOk, isIsolatedPoolSlot)) {
                    val changed = transition.await(
                        event = { awaitUiChangeEvent(vd.displayId, if (_zeroAnimationActive.value) 105L else 155L) },
                        settle = if (beforeSig.isEmpty()) null else ({ vd.awaitFrameSettled(beforeSig, 120L) }),
                    )
                    refreshTopPackageAsync(vd)
                    return@withContext when {
                        changed -> "已在后台虚拟屏执行导航动作：back"
                        keyOk -> CliBackTransition.PENDING
                        else -> CliBackTransition.UNCERTAIN
                    }
                }
                if (transition.changed()) return@withContext "已观察到后台虚拟屏返回后的画面变化"
                // Tier 2: Top-left Back affordance (using live rotated vd.width/vd.height) or Navigate up
                val affordance = a11y?.findBackAffordancePxOnDisplay(vd.displayId, vd.width, vd.height)
                if (affordance != null && tapVdPxImeSafe(vd, affordance.first, affordance.second)) {
                    val changed = transition.await(event = { awaitUiChangeEvent(vd.displayId, 140L) })
                    refreshTopPackageAsync(vd)
                    return@withContext if (changed) "已在后台虚拟屏通过左上角返回控件执行返回（HyperOS兼容降级）"
                        else CliBackTransition.PENDING
                }
                if (vd.performNodeAction("Navigate up", SolShellUiTree.ACTION_CLICK) == 1 ||
                    vd.performNodeAction("返回", SolShellUiTree.ACTION_CLICK) == 1
                ) {
                    awaitUiChangeEvent(vd.displayId, 130L)
                    refreshTopPackageAsync(vd)
                    return@withContext "已在后台虚拟屏通过导航返回控件执行返回"
                }
                // Tier 3: Left-edge system back gesture swipe
                awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
                val swiped = vd.injectSwipeFraction(0.015f, 0.50f, 0.36f, 0.50f, 165L)
                refreshTopPackageAsync(vd)
                return@withContext if (swiped) {
                    "已在后台虚拟屏执行手势返回（back 降级通道）"
                } else {
                    "后台虚拟屏导航动作失败：back"
                }
            }
            awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
            val ok = when (act) {
                "recents" -> vd.injectKey(KeyEvent.KEYCODE_APP_SWITCH)
                else -> vd.injectHome()
            }
            refreshTopPackageAsync(vd)
            return@withContext if (ok) "已在后台虚拟屏执行导航动作：$act" else "后台虚拟屏导航动作失败：$act"
        }
        val svc = SolOsAccessibilityService.instance
        if (svc != null) {
            val code = when (act) {
                "back" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
                "recents" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
                else -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
            }
            return@withContext if (svc.performGlobalAction(code)) "已执行系统动作：$act" else "系统动作失败：$act"
        }
        if (helperHub.connected.value) {
            val keyCode = when (act) {
                "back" -> 4
                "recents" -> 187
                else -> 3
            }
            if (helperHub.runShellCommand("input keyevent $keyCode")?.first == 0) {
                return@withContext "已通过系统底层通道执行导航动作：$act"
            }
        }
        "OS 驱动未连接"
    }

    override suspend fun listApps(): String = withContext(Dispatchers.IO) {
        SolOsAccessibilityService.listInstalledAppsSummary(app)
    }

    override suspend fun captureScreenSnapshot(): ScreenSnapshot? {
        val (rawVd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) return null
        if (rawVd != null) {
            val vd = ensureFreshFrameBeforeCapture(rawVd, timeoutMs = 140L)
            val topPkg = vd.topPackage().lowercase()
            val isContinuous = runCatching { vd.isContinuousRenderSurface() }.getOrDefault(false)
            val isGameOrCanvas = SolGameRuntimeClassifier.isDisplayRunningGame(
                context = app,
                displayId = vd.displayId,
                topPkg = topPkg,
                isContinuousRenderSurface = isContinuous,
            )
            syncHostedGameKeepAlive(vd, topPkg)
            val cachedTreeStr = cachedTree?.summary.orEmpty()
            val nodeCount = cachedTreeStr.lineSequence().count { it.startsWith("[") }
            val needsGrid = isGameOrCanvas || nodeCount < 6
            lastSnapshotWasGameCanvas = isGameOrCanvas
            lastSnapshotWasGameCanvasByDisplay[vd.displayId] = isGameOrCanvas
            val skipOcr = false
            var snap = vd.captureScreenSnapshot(overlayCoordGrid = needsGrid, skipOcrAndQr = skipOcr, overlaySomBoxes = true)
            if (snap == null) {
                runCatching { vd.waitForFreshFrameSince(android.os.SystemClock.uptimeMillis() - 100L, 0L, 260L) }
                snap = vd.captureScreenSnapshot(overlayCoordGrid = needsGrid, skipOcrAndQr = skipOcr, overlaySomBoxes = true)
            }
            if (snap != null) {
                handlesInvalidatedOnMain = false
                cachedSomElements.clear()
                cachedSomDisplayId = vd.displayId
                snap.somMarks.forEach { cachedSomElements[it.id] = it }
                return snap
            }
            return null
        }
        if (requiresBoundDisplay) return null
        // Tier 2 (Zero-ADB HarmonyOS / HyperOS): live 60Hz Local VirtualDisplay snapshot WITH `#V` Set-of-Mark!
        val localBgId = activeLocalBgDisplayId()
        localVirtualScreen?.captureScreenSnapshot()?.let { snap ->
            handlesInvalidatedOnMain = false
            if (snap.somMarks.isNotEmpty()) {
                cachedSomElements.clear()
                cachedSomDisplayId = localBgId
                snap.somMarks.forEach { cachedSomElements[it.id] = it }
            }
            return snap
        }
        return SolOsAccessibilityService.instance?.captureScreenSnapshot()?.also { snap ->
            handlesInvalidatedOnMain = false
            if (snap.somMarks.isNotEmpty()) {
                cachedSomElements.clear()
                cachedSomDisplayId = Display.DEFAULT_DISPLAY
                snap.somMarks.forEach { cachedSomElements[it.id] = it }
            }
        }
    }

    override fun readInputMatching(expected: String): ai.sol.next.core.graph.SolActionContractVerifier.FocusedNodeReadback? {
        val vd = activeVirtualDisplay()
        if (requiresBoundDisplay && vd == null) return null
        val displayId = vd?.displayId ?: activeLocalBgDisplayId()
        return SolOsAccessibilityService.instance?.readInputMatching(displayId, currentForegroundPackage(), expected)
    }

    override suspend fun forceVisualRegroundSummary(): String = withContext(Dispatchers.IO) {
        invalidateTreeCache()
        val cap = captureLiveBitmapForPerception(preferFullResolution = true) ?: return@withContext ""
        val (bmp, shouldRecycle) = cap
        try {
            val (boxes, engine, ms) = buildVisualBoxesForBitmap(bmp, highRes = true)
            if (boxes.isEmpty()) return@withContext ""
            ai.sol.next.core.graph.SolHybridPerceptionFusion.fuseTreeWithVisualBoxes(
                treeSummary = "",
                visualBoxes = boxes,
                engineTag = engine,
                latencyMs = ms,
            )
        } finally {
            if (shouldRecycle && !bmp.isRecycled) bmp.recycle()
        }
    }

    override suspend fun captureCropRefinePatch(xNorm: Int, yNorm: Int, patchSize: Int): Pair<String, String>? =
        withContext(Dispatchers.IO) {
            val cap = captureLiveBitmapForPerception(preferFullResolution = true) ?: return@withContext null
            val (bmp, shouldRecycle) = cap
            try {
                val patch = SolVisionEngine.extractCropRefinePatchWithWindow(bmp, xNorm, yNorm, patchSize.coerceAtLeast(128))
                lastCropRefineWindow = patch
                patch?.let { it.base64 to it.mime }
            } finally {
                if (shouldRecycle && !bmp.isRecycled) bmp.recycle()
            }
        }

    override fun invertLastCropRefineCoord(cropXNorm: Int, cropYNorm: Int): Pair<Int, Int>? =
        lastCropRefineWindow?.mapCropNormToGlobalNorm(cropXNorm, cropYNorm)

    override suspend fun replyNotification(senderHint: String, message: String): String = withContext(Dispatchers.IO) {
        ai.sol.next.personal.SolNoticeListenerService.replyToNotification(app, senderHint, message)
            ?: "未在通知栏找到来自「$senderHint」的可直回消息，请打开对应 App 回复"
    }

    override suspend fun readVerificationCode(sourceHint: String): String = withContext(Dispatchers.IO) {
        systemApi.zeroGui.readOtpUnified(sourceHint)
    }

    override suspend fun zeroGuiAction(kind: String, query: String, extra: String): String = withContext(Dispatchers.IO) {
        when (kind.trim().lowercase()) {
            "contacts", "contact", "phone" -> systemApi.zeroGui.queryContacts(query)
            "calendar", "schedule", "events" -> systemApi.zeroGui.queryCalendarEvents(query.toIntOrNull() ?: 3)
            "sms", "messages" -> systemApi.zeroGui.readRecentSms(query)
            "otp", "code" -> systemApi.zeroGui.readOtpUnified(query)
            // LauncherApps.startShortcut and its unscoped deep-link fallback
            // both target the default display. Never issue either from a slot.
            "shortcut", "shortcuts", "app_shortcut" -> if (isIsolatedPoolSlot) {
                "执行失败：该快捷方式不能指定独立虚拟屏，请在当前虚拟屏内打开应用后操作"
            } else systemApi.zeroGui.launchAppShortcut(query, extra)
            "mcp", "web_api" -> systemApi.zeroGui.callMcpWebApi(query, extra.substringBefore('|'), extra.substringAfter('|', "{}"))
            else -> "不支持的零界面类型：$kind（支持 contacts | calendar | sms | otp | shortcut | mcp）"
        }
    }

    override suspend fun accessKeychainVault(
        op: String,
        service: String,
        account: String,
        secret: String,
        note: String,
    ): String = withContext(Dispatchers.IO) {
        when (op.trim().lowercase()) {
            "list", "ls", "dir" -> credentialVault.listServiceDirectory()
            "save", "put", "add", "set" -> {
                if (service.isBlank() || secret.isBlank()) {
                    "失败：保存凭据需要提供 service 和 secret"
                } else {
                    val rec = credentialVault.save(service, account, secret, note)
                    "✓ 已硬件加密保存「${rec.service}」账号=${rec.account.ifBlank { "-" }} (id=${rec.id})"
                }
            }
            "get", "read", "lookup" -> {
                val rec = credentialVault.lookup(service.ifBlank { account })
                    ?: return@withContext "未在本机加密钥匙串找到「${service.ifBlank { account }}」"
                val handle = "vault://${rec.id}"
                val secretLen = rec.secret.length
                "✓ 钥匙串命中「${rec.service}」| 句柄=$handle | 账号=${rec.account.ifBlank { "-" }} | 凭据已加密保护（长度=${secretLen}位，不返回明文）${if (rec.note.isNotBlank()) " | 备注=${rec.note}" else ""}"
            }
            "delete", "del", "remove" -> {
                if (credentialVault.delete(service)) "✓ 已从加密钥匙串删除「$service」"
                else "未找到要删除的条目「$service」"
            }
            else -> "失败：未知钥匙串操作「$op」，支持 list/get/save/delete"
        }
    }

    override fun recordDeadTap(xNorm: Int, yNorm: Int): Boolean {
        val (pkg, act, hash) = readActivityAndHierarchyHash()
        val frameSig = activeVirtualDisplay()?.currentFrameSignature().orEmpty()
        val pageScopedAct = ai.sol.next.os.GroundedClickSafety.pageScopedActivityKey(act, hash, frameSig)
        val bucket = currentScreenBucket()
        anchorCache.recordDeadTap(pkg, xNorm, yNorm, "$bucket|$pageScopedAct")
        return negativeStore.recordDeadTap(pkg, pageScopedAct, bucket, xNorm, yNorm)
    }

    override fun isDeadTapMasked(xNorm: Int, yNorm: Int): Boolean {
        val (pkg, act, hash) = readActivityAndHierarchyHash()
        val frameSig = activeVirtualDisplay()?.currentFrameSignature().orEmpty()
        val pageScopedAct = ai.sol.next.os.GroundedClickSafety.pageScopedActivityKey(act, hash, frameSig)
        val bucket = currentScreenBucket()
        return negativeStore.isTapBlacklisted(pkg, pageScopedAct, bucket, xNorm, yNorm) ||
            anchorCache.isDeadTapMasked(pkg, "$bucket|$pageScopedAct", xNorm, yNorm)
    }

    /**
     * Zero-penalty pre-tap motion-stability micro-settle:
     * returns in 0ms on static screens; only when within 360ms of a recent transition on a non-game
     * Virtual Display, verifies frames have stopped sliding (<= 1 bit dHash drift, max 135ms wait)
     * so coordinate/OCR taps never land where a button was mid-animation.
     */
    private suspend fun awaitVirtualDisplayMotionSettleIfRecent(vd: SolVirtualDisplay?) {
        if (vd == null || _zeroAnimationActive.value) return
        val sinceLastMs = android.os.SystemClock.uptimeMillis() - lastUiActionDispatchedAtMs.get()
        if (sinceLastMs !in 0L..320L) return
        var prev = vd.currentFrameSignature()
        if (prev.isBlank()) return
        repeat(2) {
            delay(26L)
            val curr = vd.currentFrameSignature()
            if (curr.isBlank() || ai.sol.next.os.GroundedClickSafety.frameStillMatches(prev, curr, maxHamming = 2)) {
                return
            }
            prev = curr
        }
    }

    override suspend fun captureRawImageBase64(): String? {
        val (rawVd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) return null
        if (rawVd != null) {
            val vd = ensureFreshFrameBeforeCapture(rawVd, timeoutMs = 140L)
            vd.captureJpegBase64()?.let { return it }
            return null
        }
        if (requiresBoundDisplay) return null
        localVirtualScreen?.captureScreenSnapshot()?.imageBase64?.let { return it }
        return SolOsAccessibilityService.instance?.captureScreenSnapshot()?.imageBase64
    }

    override suspend fun requestUserConfirmation(title: String, detail: String): Boolean =
        onRequestConfirmation(title, detail)

    override suspend fun phoneCallState(): String {
        val calls = callRuntimeProvider() ?: return "AI 电话模块未初始化"
        return calls.formatAgentState()
    }

    // -------------------------------------------------------------------------
    // Sol Next 8.0 Grounded Multimodal OS Agent Driver Primitives
    // -------------------------------------------------------------------------

    private data class ClickOrigin(
        val snapshotId: Long, val activity:String, val display: Int, val vd: SolVirtualDisplay?, val pkg: String, val width: Int, val height: Int,
        val elements: Map<Int, ai.sol.next.core.agent.UiElement>,
        val shell: Map<Int, ai.sol.next.kernel.SolNativeKernel.PrunedUiNode>,
        val signature: String, val captured: Long,
    )
    @Volatile private var clickOrigin: ClickOrigin? = null

    override suspend fun captureGroundedSnapshot(
        includeAnnotatedImage: Boolean,
    ): ai.sol.next.core.agent.UiSnapshot? = captureGroundedSnapshot(
        includeAnnotatedImage = includeAnnotatedImage,
        encodeImage = includeAnnotatedImage,
    )

    override suspend fun captureGroundedSnapshot(
        includeAnnotatedImage: Boolean,
        encodeImage: Boolean,
    ): ai.sol.next.core.agent.UiSnapshot? = capturePage(includeAnnotatedImage,encodeImage,false)

    override suspend fun captureControlPage() = capturePage(false,false,true)

    private suspend fun capturePage(
        includeAnnotatedImage:Boolean,encodeImage:Boolean,nativeFirst:Boolean,
    ):ai.sol.next.core.agent.UiSnapshot? = withContext(Dispatchers.IO) {
            val cli = kotlin.coroutines.coroutineContext[CliDisplayScope]
            fun rejectRead(): Nothing? {
                if (cli != null) {
                    clickOrigin = null
                    cli.blockRead()
                }
                return null
            }
            if (cli?.read == CliDisplayScope.Read.BLOCKED) return@withContext rejectRead()
            slotBeforeActionGate?.invoke()
            val replacement = if (isIsolatedPoolSlot) slotObservationProvider?.invoke() else null
            if (replacement != null) {
                clickOrigin = null
                invalidateTreeCache(clearSom = true)
                shellPrunedNodesByDisplay.clear()
                shellExpandedElementsByDisplay.clear()
                lastActionDisplayId.set(-1)
                lastVirtualTopPkg = ""
            }
            val vd = replacement ?: if (shouldUseVirtualDisplay()) {
                activeVirtualDisplay() ?: ensureVirtualDisplay()
            } else {
                activeVirtualDisplay()
            }
            if (requiresBoundDisplay && vd == null ||
                isIsolatedPoolSlot && vd != null && (vd.displayId <= Display.DEFAULT_DISPLAY || vd.isSecureProtected))
                return@withContext rejectRead()
            if (cli != null && !cli.accepts(isIsolatedPoolSlot, vd?.displayId, vd?.isSecureProtected != false))
                return@withContext rejectRead()
            if (vd == null) {
                // Fresh Display 0 snapshot re-grounds A11y/SoM handles cleanly after a VD disconnect!
                handlesInvalidatedOnMain = false
            } else {
                handlesInvalidatedOnMain = false
                registerVirtualDisplayInputGeometry(vd)
            }
            val localBgId = activeLocalBgDisplayId()
            val displayId = vd?.displayId ?: localBgId
            val inputAtRead = if (cli != null) vd?.inputObservation else null
            // Sample before the Binder read so a changed frame arriving inside
            // that call is not missed. There is no subscription on a ready page.
            var readOrigin = if (cli != null) vd?.readObservation() else null
            clickOrigin = null
            var shellSource = false
            fun bindClick(snapshot: ai.sol.next.core.agent.UiSnapshot): ai.sol.next.core.agent.UiSnapshot? {
                if (cli != null && (!cli.acceptsTree(snapshot) || vd?.isSecureProtected != false)) return rejectRead()
                if (isIsolatedPoolSlot && (vd == null || snapshot.displayId != vd.displayId)) return rejectRead()
                if (replacement != null && (!replacement.isAlive() || replacement.isSecureProtected ||
                    snapshot.pkg.isBlank() || snapshot.pkg != replacement.topPackage().trim() ||
                    onSlotObserved?.invoke(replacement, snapshot.pkg) != true)) return rejectRead()
                if (isIsolatedPoolSlot && activeVirtualDisplay() !== vd) return rejectRead()
                val shell = if (shellSource) shellPrunedNodesByDisplay[displayId].orEmpty().associateBy { it.index } else emptyMap()
                clickOrigin = ClickOrigin(snapshot.snapshotId,snapshot.activity,displayId,vd,snapshot.pkg,snapshot.widthPx,snapshot.heightPx,
                    snapshot.elements.associateBy { it.id },shell,vd?.currentFrameSignature().orEmpty(),
                    android.os.SystemClock.uptimeMillis())
                return snapshot
            }
            val mode = when {
                vd != null -> "background_virtual_display"
                localBgId > Display.DEFAULT_DISPLAY -> "harmony_offscreen"
                else -> "main_display"
            }
            val a11y = SolOsAccessibilityService.instance
            val vdVp = vd?.viewportFlow?.value
            val explicitW = vdVp?.inputWidth?.takeIf { it > 0 }
                ?: vd?.width
                ?: if (localBgId > Display.DEFAULT_DISPLAY) localVirtualScreen?.state?.value?.width else null
            val explicitH = vdVp?.inputHeight?.takeIf { it > 0 }
                ?: vd?.height
                ?: if (localBgId > Display.DEFAULT_DISPLAY) localVirtualScreen?.state?.value?.height else null

            // Multi-Core Parallel Perception Fusion (SolSwarmCoreEngine PERCEPTION_CORE):
            // When `includeAnnotatedImage == true` and no recent activity launch settle is needed,
            // overlap Accessibility UI-tree capture AND full-resolution HardwareBuffer screen capture
            // concurrently on dedicated ADPF perception threads — cutting 30-40% off EVERY visual step!
            val recentLaunch = (android.os.SystemClock.uptimeMillis() - lastActivityLaunchUptimeMs) <= 2_600L
            val hasZeroCooldownLiveStream = vd != null || localVirtualScreen?.hasLiveCapture() == true
            var prefetchedCap: Pair<Bitmap, Boolean>? = null
            val cap: Pair<Bitmap, Boolean>?
            var cliVisual = false
            var snap: ai.sol.next.core.agent.UiSnapshot?
            try {
                // Only parallel-prefetch frame from zero-cooldown 60Hz RAM streams (VirtualDisplay / MediaProjection);
                // NEVER speculatively invoke slow traditional AccessibilityService.takeScreenshot() (1000ms OS cooldown)
                // before checking whether the ~2ms real-time Accessibility event tree already covers the screen!
                snap = if (includeAnnotatedImage && !recentLaunch && a11y != null && hasZeroCooldownLiveStream) {
                    val (s, capPair) = ai.sol.next.core.hyper.SolSwarmCoreEngine.fuseParallel2(
                        core = ai.sol.next.core.hyper.SolSwarmCoreEngine.EngineeringCore.PERCEPTION_CORE,
                        dispatcherA = ai.sol.next.os.SolAdpfEngine.perceptionDispatcher,
                        dispatcherB = ai.sol.next.os.SolAdpfEngine.perceptionDispatcher,
                        blockA = { a11y.captureGroundedUiSnapshot(displayId, mode, explicitW, explicitH,
                            cli?.pkg, cli?.expanded == true) },
                        blockB = { captureLiveBitmapForPerception(preferFullResolution = true, snapshotDisplay = replacement) },
                    )
                    prefetchedCap = capPair
                    s
                } else {
                    a11y?.captureGroundedUiSnapshot(displayId, mode, explicitW, explicitH, cli?.pkg, cli?.expanded == true)
                }
                // A foreign accessibility root returns a zero-ID sentinel. Do not
                // let a launch settle retry or OCR replace that refusal.
                if (cli?.acceptsTree(snap) == false) return@withContext rejectRead()
                // Only trigger settle retry when `recentLaunch` is true OR explicit loading/skeleton labels matched —
                // NEVER discard `prefetchedCap` and sleep 520ms on steady-state 0-A11y/WebView/canvas screens!
                val explicitLoadingSkeleton = hasExplicitLoadingSkeletonLabels(snap)
                val needsLaunchSettle = recentLaunch && (snap == null || snap.elements.size <= 1 || isTransientLoadingSnapshot(snap))
                if (a11y != null && (needsLaunchSettle || explicitLoadingSkeleton)) {
                    // Recycle any stale prefetched frame before capturing post-settle frame
                    prefetchedCap?.let { (b, rec) -> if (rec && !b.isRecycled) b.recycle() }
                    prefetchedCap = null
                    val timeoutMs = if (_zeroAnimationActive.value) 180L else 320L
                    val origin = readOrigin
                    if (origin == null || vd == null || cli == null) {
                        awaitUiChangeEvent(displayId, timeoutMs)
                    } else {
                        origin.awaitRead(vd.frameSequence, if (_zeroAnimationActive.value) 16L else 28L,
                            sample = { vd.observedChange(origin, loading = true) },
                            ordinary = { awaitUiChangeEvent(displayId, timeoutMs) })
                    }
                    if (cli != null) {
                        if (vd == null || vd.isSecureProtected || activeVirtualDisplay() !== vd)
                            return@withContext rejectRead()
                        // A subsequent condition wait must start at the retry,
                        // never consume the same launch transition twice.
                        readOrigin = vd.readObservation()
                    }
                    snap = a11y.captureGroundedUiSnapshot(displayId, mode, explicitW, explicitH,
                        cli?.pkg, cli?.expanded == true) ?: snap
                }

                if (cli?.acceptsTree(snap) == false) return@withContext rejectRead()
                val wake = cli?.wake
                val origin = readOrigin
                if (wake != null && vd != null && origin != null) {
                    // Only a still-current action has its own frame observer in
                    // awaitForegroundChange. A stale action must not mask this one.
                    val pending = pendingVisualRead.get()
                    if (pending?.pendingFor(vd.inputObservation, android.os.SystemClock.uptimeMillis()) != true) {
                        wake.arm(vd.displayId, vd.frameSequence, origin, if (_zeroAnimationActive.value) 16L else 28L) {
                            vd.observedChange(origin)
                        }
                    }
                }
                // Rich Shell UiAutomation pruned tree fallback when Accessibility service is temporarily unavailable or returned empty tree
                if ((snap == null || (snap.elements.isEmpty() && !snap.isGameOrCanvas)) && helperHub.connected.value) {
                    val (rw, rh, _) = if (vd != null) Triple(vd.inputWidth, vd.inputHeight, vd.dpi) else resolveVirtualDisplayMetrics()
                    val shellSummary = readShellUiTreePruned(displayId, rw, rh, vd, cli?.expanded == true)
                    if (cli != null && shellSummary != null && !shellSummary.startsWith("d=$displayId pkg=${cli.pkg} "))
                        return@withContext rejectRead()
                    shellSource = !shellSummary.isNullOrBlank()
                    val elements = if (shellSource) shellExpandedElementsByDisplay[displayId].orEmpty() else emptyList()
                    val scrollIds = elements.filter { it.scrollable }.map { it.id }
                    // Probe after collecting the tree. A speculative pre-settle Binder read cannot validate it.
                    val observedPkg = vd?.topPackage().orEmpty()
                    if (observedPkg.isNotBlank()) lastVirtualTopPkg = observedPkg
                    val topPkg = observedPkg.ifBlank { currentForegroundPackage() }
                    val sHash = if (!shellSummary.isNullOrBlank()) {
                        shellHierarchyHash(topPkg, "", shellSummary)
                    } else ""
                    snap = ai.sol.next.core.agent.UiSnapshot(
                        snapshotId = android.os.SystemClock.uptimeMillis(),
                        displayId = displayId,
                        mode = mode,
                        pkg = topPkg,
                        widthPx = rw,
                        heightPx = rh,
                        elements = elements,
                        scrollableIds = scrollIds,
                        structuralHash = sHash,
                        frameDHash = vd?.currentFrameSignature()?.takeLast(16).orEmpty(),
                    )
                } else if (vd != null) {
                    snap?.pkg?.takeIf { it.isNotBlank() }?.let { lastVirtualTopPkg = it }
                }

                val fgPkgNow = snap?.pkg?.takeIf { it.isNotBlank() } ?: currentForegroundPackage()
                if (cli != null && (fgPkgNow != cli.pkg || !cli.acceptsTree(snap))) return@withContext rejectRead()
                val preliminaryGameCanvas = (snap?.isGameOrCanvas == true) ||
                    isGamePackageOrEngine(fgPkgNow)
                lastSnapshotWasGameCanvas = preliminaryGameCanvas

                // A sparse CLI page already has the current display's settled tree.
                // Ask the owner whether it needs OCR before discarding that acquisition.
                if (nativeFirst && cli != null && snap != null) {
                    when (cli.inspectNative(snap)) {
                        CliDisplayScope.Read.BLOCKED -> return@withContext rejectRead()
                        CliDisplayScope.Read.VISUAL -> {
                            slotBeforeActionGate?.invoke()
                            if (vd == null || activeVirtualDisplay() !== vd || vd.isSecureProtected)
                                return@withContext rejectRead()
                            cliVisual = true
                        }
                        else -> Unit
                    }
                }
                if (!cliVisual && !includeAnnotatedImage && snap != null && snap.elements.isNotEmpty() && (nativeFirst || !snap.isSparseOrVisual)) {
                    // Keep cachedSomElements strictly synced to the live snapshot & displayId so stale #id handles never hijack future clicks!
                    cachedSomElements.clear()
                    cachedSomDisplayId = displayId
                    snap.elements.forEach { el ->
                        cachedSomElements[el.id] = SomElement(
                            id = el.id,
                            label = el.displayName.take(32),
                            xNorm = el.bounds.centerX,
                            yNorm = el.bounds.centerY,
                        )
                    }
                    val liveFrameDHash = vd?.currentFrameSignature()?.takeLast(16).orEmpty()
                    val bound = bindClick(if (snap.frameDHash.isEmpty() && liveFrameDHash.isNotEmpty()) {
                        snap.copy(frameDHash = liveFrameDHash)
                    } else {
                        snap
                    })
                    // A verified native result for this very input has no need for
                    // speculative vision. Explicit OCR and visual reads are unaffected.
                    if (bound != null && inputAtRead != null && cli?.read == CliDisplayScope.Read.NATIVE &&
                        vd?.inputObservation === inputAtRead && !bound.isSparseOrVisual)
                        nativeReadAction = inputAtRead
                    return@withContext bound
                }

                // CRITICAL: Hand ownership of parallel-prefetched FULL-RESOLUTION frame to `cap` before exiting try!
                cap = prefetchedCap.also { prefetchedCap = null } ?:
                    captureLiveBitmapForPerception(preferFullResolution = true, snapshotDisplay = replacement)
            } finally {
                prefetchedCap?.let { (b, rec) -> if (rec && !b.isRecycled) b.recycle() }
                prefetchedCap = null
            }
            val fgPkgNow = snap?.pkg?.takeIf { it.isNotBlank() } ?: currentForegroundPackage()
            val preliminaryGameCanvas = (snap?.isGameOrCanvas == true) || isGamePackageOrEngine(fgPkgNow)
            if (cap != null) {
                val (bmp, shouldRecycle) = cap
                try {
                    val liveAuth = vd?.viewportFlow?.value?.takeIf { it.inputWidth > 0 && it.inputHeight > 0 }
                        ?.let { it.inputWidth to it.inputHeight }
                        ?: if (explicitW != null && explicitH != null && explicitW > 0 && explicitH > 0) explicitW to explicitH
                        else a11y?.inputDisplaySize(displayId)?.takeIf { it.first > 0 && it.second > 0 }
                    val (resolvedW, resolvedH) = ai.sol.next.os.TouchAdaptationPolicy.resolveSnapshotInputSize(
                        snapWidth = snap?.widthPx ?: 0,
                        snapHeight = snap?.heightPx ?: 0,
                        authoritativeWidth = liveAuth?.first,
                        authoritativeHeight = liveAuth?.second,
                        bitmapWidth = bmp.width,
                        bitmapHeight = bmp.height,
                    )
                    val base = (snap ?: ai.sol.next.core.agent.UiSnapshot(
                        snapshotId = android.os.SystemClock.uptimeMillis(),
                        displayId = displayId,
                        mode = mode,
                        pkg = fgPkgNow,
                        widthPx = resolvedW,
                        heightPx = resolvedH,
                    )).let { s ->
                        if (s.widthPx != resolvedW || s.heightPx != resolvedH) {
                            s.copy(widthPx = resolvedW, heightPx = resolvedH)
                        } else {
                            s
                        }
                    }
                    val isContinuousSurface = vd?.let { runCatching { it.isContinuousRenderSurface() }.getOrDefault(false) } == true
                    val midViewportNativeCount = base.elements.count { el ->
                        !el.fromOcr &&
                            el.bounds.centerY in 180..860 &&
                            el.bounds.area < 450_000 &&
                            (el.displayName.isNotBlank() || el.isInteractive)
                    }
                    // On Android 16 WeChat AppBrandUI / Mini-Games, the WebGL MagicBrush SurfaceView is often
                    // hidden from Accessibility while only 1-6 top-bar capsule nodes appear -> treat empty mid-viewport as canvas!
                    val hasFullscreenCanvas = base.elements.any { el ->
                        val c = el.className.lowercase()
                        (c.contains("surfaceview") || c.contains("textureview") || c.contains("webview") || c.contains("xweb") || c.contains("canvas")) &&
                            el.bounds.area >= 450_000
                    } || base.elements.isEmpty() || (midViewportNativeCount == 0 && base.elements.size <= 8)
                    val clickableTextCount = base.elements.count { !it.fromOcr && it.isInteractive && it.displayName.isNotBlank() }
                    val hasBusinessUiCues = base.elements.any { !it.fromOcr && BUSINESS_APP_UI_CUE_REGEX.containsMatchIn(it.displayName) }
                    val dynamicGame = SolGameRuntimeClassifier.updateDynamicDisplaySignal(
                        displayId = displayId,
                        pkg = base.pkg,
                        activityClass = base.activity,
                        hasFullscreenCanvasSurface = hasFullscreenCanvas,
                        sparseClickableTextNodes = clickableTextCount,
                        isLandscape = base.widthPx > base.heightPx,
                        isContinuousRenderSurface = isContinuousSurface,
                        nowMs = android.os.SystemClock.uptimeMillis(),
                        hasBusinessUiCues = hasBusinessUiCues,
                    )
                    var isGameCanvas = base.isGameOrCanvas ||
                        SolGameRuntimeClassifier.isDisplayRunningGame(
                            context = app,
                            displayId = displayId,
                            topPkg = base.pkg,
                            topActivity = base.activity,
                            isContinuousRenderSurface = isContinuousSurface,
                            sparseClickableTextNodes = clickableTextCount,
                            hasBusinessUiCues = hasBusinessUiCues,
                        ) ||
                        dynamicGame
                    lastSnapshotWasGameCanvas = isGameCanvas
                    lastSnapshotWasGameCanvasByDisplay[displayId] = isGameCanvas
                    syncDisplayGameVetoAsync(displayId, isGameCanvas)
                    if (vd != null) {
                        syncHostedGameKeepAlive(vd, base.pkg)
                    }
                    val visionStart = System.nanoTime()
                    val frame = try {
                        SolVisionEngine.annotateGroundedSnapshot(
                            source = bmp,
                            elements = base.elements,
                            includeOcrAugment = !isGameCanvas && (cliVisual || includeAnnotatedImage ||
                                base.interactiveCount < 6 || base.hasSparseMidViewport),
                            gameCanvasMode = isGameCanvas,
                            encodeImage = encodeImage,
                            displayId = displayId,
                        ).let { annotated ->
                            if (cli == null || encodeImage) annotated
                            else annotated.copy(augmentedElements = CliVisualTargets.refine(
                                annotated.augmentedElements, bmp.width, bmp.height, argb = bmp::getPixel,
                            ) { x, y ->
                                val argb = bmp.getPixel(x, y)
                                (((argb ushr 16) and 255) * 3 + ((argb ushr 8) and 255) * 6 + (argb and 255)) / 10
                            })
                        }
                    } finally {
                        cli?.timing?.let {
                            it.visual++
                            it.visualNs += System.nanoTime() - visionStart
                        }
                    }
                    if (frame.augmentedElements.isNotEmpty()) {
                        a11y?.registerAugmentedOcrHandles(
                            displayId = displayId,
                            elements = frame.augmentedElements,
                            widthPx = base.widthPx,
                            heightPx = base.heightPx,
                            pkg = base.pkg,
                            structuralHash = base.structuralHash,
                            activity = base.activity,
                        )
                    }
                    cachedSomElements.clear()
                    cachedSomDisplayId = displayId
                    frame.augmentedElements.forEach { el ->
                        cachedSomElements[el.id] = SomElement(
                            id = el.id,
                            label = el.displayName.take(32),
                            xNorm = el.bounds.centerX,
                            yNorm = el.bounds.centerY,
                        )
                    }
                    val temporal=if(isGameCanvas || base.isSparseOrVisual) {
                        ai.sol.next.vision.TemporalSceneObservation.describe(bmp,displayId,base.pkg,
                            vd?.lastNonBlackFrameMs?.takeIf { it>0 } ?: android.os.SystemClock.uptimeMillis())
                    } else ""
                    val finalSnap = base.copy(
                        elements = frame.augmentedElements,
                        imageBase64 = frame.imageBase64.takeIf { it.isNotBlank() },
                        imageMime = frame.imageMime,
                        ocrSummary = listOf(frame.ocrSummary,temporal).filter {it.isNotBlank()}.joinToString("\n"),
                        qrCodes = frame.qrCodes,
                        captureMs = base.captureMs + frame.captureMs,
                        frameDHash = frame.frameDHash,
                    )
                    // Post-OCR promotion: if fresh OCR revealed a WeChat/Douyin Mini-Game lobby (e.g. 欢乐斗地主/开始游戏)
                    // that wasn't visible pre-OCR, IMMEDIATELY activate Game Veto (`animator_duration_scale = 1.0`) & keepalive!
                    if (!isGameCanvas && finalSnap.isGameOrCanvas) {
                        isGameCanvas = true
                        lastSnapshotWasGameCanvas = true
                        lastSnapshotWasGameCanvasByDisplay[displayId] = true
                        SolGameRuntimeClassifier.updateDynamicDisplaySignal(
                            displayId = displayId,
                            pkg = finalSnap.pkg,
                            activityClass = finalSnap.activity,
                            hasFullscreenCanvasSurface = true,
                            sparseClickableTextNodes = clickableTextCount.coerceAtMost(6),
                            isLandscape = finalSnap.widthPx > finalSnap.heightPx,
                            isContinuousRenderSurface = isContinuousSurface,
                            nowMs = android.os.SystemClock.uptimeMillis(),
                            hasBusinessUiCues = false,
                        )
                        syncDisplayGameVetoAsync(displayId, true)
                        if (vd != null) {
                            syncHostedGameKeepAlive(vd, finalSnap.pkg)
                        }
                    }
                    return@withContext bindClick(finalSnap)
                } finally {
                    if (shouldRecycle && !bmp.isRecycled) bmp.recycle()
                }
            }
            if (cliVisual) null else snap?.let(::bindClick)
        }

    override suspend fun groundedClick(
        id: Int?,
        text: String?,
        xNorm: Int?,
        yNorm: Int?,
        longPress: Boolean,
        longPressDurationMs: Long,
    ): ai.sol.next.core.agent.GroundedActionResult = withContext(Dispatchers.IO) {
        slotBeforeActionGate?.invoke()
        invalidateTreeCache()
        val vd = activeOrReconnectVirtualDisplay()
        if (vd!=null && (!vd.alignFirstGesture() || activeVirtualDisplay()!==vd)) {
            return@withContext ai.sol.next.core.agent.GroundedActionResult(false,"窗口已变化，请重新定位。",method="window_changed")
        }
        if (requiresBoundDisplay && vd == null) {
            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                ok = false,
                summary = "当前独立虚拟屏未就绪或已断开，已阻止回退主屏",
                method = "slot_vd_unavailable",
            )
        }
        if (vd == null && handlesInvalidatedOnMain) {
            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                ok = false,
                summary = consumeDisplaySwitchSignal()
                    ?: "[DISPLAY_SWITCHED_TO_MAIN] 后台虚拟屏已断开并切换至主屏，旧元素编号与坐标已失效，请重新获取当前画面后再操作。",
                method = "display_switched_guard",
            )
        }
        val targetDisp = vd?.displayId ?: activeLocalBgDisplayId()
        if (vd != null) {
            registerVirtualDisplayInputGeometry(vd)
        }
        val a11y = SolOsAccessibilityService.instance
        val lpDur = longPressDurationMs.coerceIn(450L, 4_000L)

        fun blocked(reason:String="目标已变化，请重新读取画面并定位。") =
            ai.sol.next.core.agent.GroundedActionResult(false,reason,method="stale_handle_blocked")
        val source=clickOrigin
        val proof=kotlin.coroutines.coroutineContext[ai.sol.next.core.agent.ClickOriginProof]
        val cli = kotlin.coroutines.coroutineContext[CliDisplayScope]
        if (cli != null && (!cli.accepts(isIsolatedPoolSlot, vd?.displayId, vd?.isSecureProtected != false) ||
                source?.pkg != cli.pkg || proof == null || id == null || longPress || text != null ||
                xNorm != null || yNorm != null)) return@withContext blocked()
        if(proof!=null && (source==null || !proof.matches(source.snapshotId,source.display,source.pkg,
                source.activity,source.width,source.height,id,id?.let{source.elements[it]}))) {
            return@withContext blocked("当前控件与选择目标时的快照不一致，未发出点击。")
        }
        fun sameScreen(): Boolean = if(vd!=null) activeVirtualDisplay() === vd && !vd.isSecureProtected
            else !requiresBoundDisplay && activeLocalBgDisplayId()==targetDisp
        if (!GroundedClickSafety.validPoint(xNorm,yNorm)) return@withContext blocked("坐标无效，请重新定位。")
        if (!sameScreen()) return@withContext blocked()
        val prePeekedHandle = if (id != null && a11y != null && source?.shell?.get(id) == null) {
            a11y.peekGroundedHandle(targetDisp, id)
        } else {
            null
        }
        // Only run pre-flight `touchObstruction` here when NOT handled immediately by `attemptGroundedHandleClick`
        // (which checks `touchObstruction` on the exact occlusion-safe `safePt` with `handle.pkg, handle.windowId`),
        // eliminating redundant full-Binder window-list IPC walks on every A11y #id click!
        if(source!=null && a11y!=null && prePeekedHandle==null) {
            val target=id?.let {source.elements[it]}
            val point=if(target!=null)target.bounds.centerX to target.bounds.centerY
                else if(xNorm!=null && yNorm!=null)xNorm to yNorm else null
            if(point!=null) {
                val px=(point.first*(source.width-1)/999.0).roundToInt()
                val py=(point.second*(source.height-1)/999.0).roundToInt()
                a11y.touchObstruction(targetDisp,px,py,source.pkg,null)?.let {reason->
                    return@withContext ai.sol.next.core.agent.GroundedActionResult(false,reason,method="target_occluded")
                }
            }
        }
        if ((id!=null || xNorm!=null) && source!=null) {
            val livePkg=vd?.topPackage().orEmpty().ifBlank { SolOsAccessibilityService.foregroundPackageForDisplay(targetDisp) }
            val viewport=vd?.viewportFlow?.value
            val pkgDialogCoexists = source.pkg.isNotBlank() && livePkg.isNotBlank() && (
                isTransientSystemDialogPkg(source.pkg) || isTransientSystemDialogPkg(livePkg)
            )
            val orientationFlipped = viewport != null &&
                viewport.inputWidth > 0 && viewport.inputHeight > 0 &&
                source.width > 0 && source.height > 0 &&
                ((viewport.inputWidth > viewport.inputHeight) != (source.width > source.height))
            if (source.vd !== vd || source.display!=targetDisp ||
                (source.pkg.isNotBlank() && livePkg.isNotBlank() && source.pkg!=livePkg && !pkgDialogCoexists) ||
                orientationFlipped) {
                return@withContext blocked()
            }
        }
        // Path 1: Exact Live Element Handle #id (supports BOTH Accessibility handles AND Shell/SoM fallback handles!)
        // CLI accessibility and shell clicks never enter the game fallback. Avoid
        // a second top-package Binder read unless a gesture actually needs it.
        val isGameVd by lazy(LazyThreadSafetyMode.NONE) { vd != null && isGameOnVirtualDisplay(vd) }
        if (id != null) {
            val expected=source?.elements?.get(id) ?: return@withContext blocked("当前快照没有控件 #$id，请重新定位。")
            if (!expected.enabled) return@withContext blocked("控件 #$id 当前不可用。")
            suspend fun cliTap(x: Int, y: Int, normalized: Boolean, center: Pair<Int, Int>?): GroundedActionResult {
                if (vd == null || cli == null || !sameScreen() || clickOrigin !== source) return blocked()
                val connected = helperHub.currentShell()
                if (!vd.supportsCliInput(connected, CliSingleInput.TAP_ONCE))
                    return GroundedActionResult(false, "请重新连接虚拟屏助手，再核对画面。", method = "cli_helper_required")
                val context = currentCoroutineContext()
                var mark: LiveScreenObservation? = null
                fun current() = sameScreen() && source === clickOrigin &&
                    helperHub.currentShell()?.asBinder() === connected?.asBinder()
                val result = vd.cliTapOnce(x, y, normalized, source.width, source.height) {
                    context.ensureActive()
                    if (!current() || !cli.claimClick() || !current()) false
                    else {
                        context.ensureActive()
                        mark = vd.beginObservedInput()
                        true
                    }
                }
                if (result == CliSingleInput.BLOCKED) return blocked()
                if (result != CliSingleInput.ACCEPTED || !current() || mark !== vd.inputObservation)
                    return GroundedActionResult(false, "点击结果未确认，请勿重放。", method = "cli_click_uncertain")
                recordActionDispatched(vd, mark)
                vd.requestImmediateFrame()
                a11y?.invalidateHierarchyHashCache()
                return GroundedActionResult(true, GroundedClickSafety.PENDING, method = "accepted_pending_verification",
                    escalatedToGesture = true, tappedCoord = center)
            }
            val peeked = a11y?.peekGroundedHandle(targetDisp,id)
            if (a11y != null && peeked != null && source.shell[id]==null) {
                val actual=peeked.element
                // Tolerate OCR-enriched labels (when raw A11y label was blank), ticking countdown digits
                // (e.g. "跳过 3s" -> "跳过 2s"), and live list/banner shifts up to 48 norm units!
                val labelCompatible = expected.label == actual.label ||
                    actual.label.isBlank() ||
                    expected.label.isBlank() ||
                    normalizeVolatileDigits(expected.label).equals(normalizeVolatileDigits(actual.label), ignoreCase = true) ||
                    (expected.resourceId.isNotBlank() && expected.resourceId == actual.resourceId && expected.editable)
                if (!labelCompatible ||
                    (expected.resourceId.isNotBlank() && actual.resourceId.isNotBlank() && expected.resourceId != actual.resourceId) ||
                    (expected.className.isNotBlank() && actual.className.isNotBlank() && expected.className != actual.className) ||
                    expected.bounds.centerDistanceTo(actual.bounds) > 48) return@withContext blocked()
                val peekLabel = peeked.element.label
                if (cli == null && isGameVd && vd != null) {
                    val (cx,cy)=a11y.liveGroundedCenter(targetDisp,id,peeked) ?: return@withContext blocked()
                    if (!sameScreen() || clickOrigin !== source) return@withContext blocked()
                    val normX = ((cx * 999.0) / (source.width-1).coerceAtLeast(1)).roundToInt().coerceIn(0,999)
                    val normY = ((cy * 999.0) / (source.height-1).coerceAtLeast(1)).roundToInt().coerceIn(0,999)
                    if (longPress) {
                        recordActionDispatched(vd)
                        val ok = vd.injectLongPressPx(cx, cy, lpDur)
                        if (ok) {
                            delay(65L)
                            refreshTopPackageAsync(vd)
                        }
                        return@withContext ai.sol.next.core.agent.GroundedActionResult(
                            ok = ok,
                            summary = if (ok) "✓ 已硬件长按游戏元素 #$id「${peeked.element.displayName.take(20)}」@px($cx,$cy)" else "执行失败：游戏元素 #$id 长按失败",
                            method = "game_handle_long_press",
                            escalatedToGesture = true,
                            tappedCoord = normX to normY,
                        )
                    }
                    val (verifiedOk, detail) = dispatchVerifiedGameTap(vd, a11y, targetDisp, normX, normY)
                    return@withContext ai.sol.next.core.agent.GroundedActionResult(
                        ok = verifiedOk,
                        summary = "#$id「${peeked.element.displayName.take(20)}」 $detail",
                        method = if (verifiedOk) "game_handle_tap_verified" else "game_handle_tap_zero_delta",
                        escalatedToGesture = true,
                        tappedCoord = normX to normY,
                    )
                }
                if (cli == null && !longPress && isChatSendButtonQuery(peekLabel)) {
                    if (a11y.liveGroundedCenter(targetDisp,id,peeked)==null) return@withContext blocked()
                    val preInput = a11y.readFocusedInputReadback(targetDisp, allowUniqueEditableFallback = true).text
                    if (preInput.isNotBlank()) {
                        val sendOutcome = executeSendClickContract(
                            a11y = a11y,
                            vd = vd,
                            targetDisp = targetDisp,
                            cleanLabel = peekLabel.ifBlank { text.orEmpty().ifBlank { "发送" } },
                            preInput = preInput,
                            handleId = id,
                            expectedHandle = peeked,
                        )
                        if (vd != null) refreshTopPackageAsync(vd)
                        return@withContext ai.sol.next.core.agent.GroundedActionResult(
                            ok = sendOutcome.verified,
                            summary = sendOutcome.detail,
                            method = if (targetDisp == Display.DEFAULT_DISPLAY && !sendOutcome.verified &&
                                sendOutcome.detail == ai.sol.next.core.graph.SolActionContractVerifier.SEND_CONFIRMATION_PENDING)
                                "accepted_pending_verification" else "send_${sendOutcome.winningMethod.lowercase()}",
                        )
                    }
                }

                val beforeStateSig = if (cli == null) a11y.captureLiveStateFingerprint(targetDisp) else ""
                val preFrameSig = if (cli == null) vd?.currentFrameSignature().orEmpty() else ""
                if(!sameScreen() || clickOrigin !== source) return@withContext blocked()
                val actionContext = currentCoroutineContext()
                var clickMark: LiveScreenObservation? = null
                val attempt = a11y.attemptGroundedHandleClick(targetDisp, id, longPress = longPress, expected = peeked,
                    claimOnce = cli?.let { scope -> {
                        actionContext.ensureActive()
                        if (vd == null || !scope.claimClick() || !sameScreen() || clickOrigin !== source) false
                        else {
                            clickMark = vd.beginObservedInput()
                            true
                        }
                    } })
                if (attempt != null) {
                    if (attempt.method == MainScreenClickGuard.UNCERTAIN) {
                        recordActionDispatched(vd)
                        a11y.invalidateHierarchyHashCache()
                        return@withContext GroundedActionResult(false, GroundedClickSafety.PENDING,
                            method = "accepted_pending_verification")
                    }
                    if (attempt.method == "cli_click_uncertain") return@withContext ai.sol.next.core.agent.GroundedActionResult(
                        false, "尚未核实点击结果，请读取当前画面。", method = attempt.method)
                    attempt.blockedReason?.let {reason->
                        return@withContext ai.sol.next.core.agent.GroundedActionResult(false,reason,method="target_occluded")
                    }
                    if (attempt.stale) {
                        return@withContext ai.sol.next.core.agent.GroundedActionResult(
                            ok = false,
                            summary = "⚡ 零误点防护：${attempt.label} 已不在当前实时画面（页面或弹窗已变化），已拦截旧坐标盲点，请按最新画面重新定位。",
                            method = "stale_handle_blocked",
                        )
                    }
                    val elem = peeked?.element
                    val isToggle = elem?.checkable == true ||
                        elem?.role in setOf("switch", "check") ||
                        attempt.isToggle
                    val occNote = if (attempt.avoidedOcclusion) "·避让遮挡" else ""
                    if (attempt.dispatched) {
                        if (cli != null && (clickMark !== vd?.inputObservation || !sameScreen()))
                            return@withContext GroundedActionResult(false, "点击结果未确认，请勿重放。", method = "cli_click_uncertain")
                        recordActionDispatched(vd, clickMark)
                        if (cli != null) {
                            // The CLI already reads a fresh page (and optionally
                            // waits for a condition). Do not run a second verifier
                            // that can escalate an accepted tap or submission.
                            vd?.requestImmediateFrame()
                            a11y.invalidateHierarchyHashCache()
                            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                                true, GroundedClickSafety.PENDING, method = "accepted_pending_verification",
                                tappedCoord = attempt.centerNorm,
                            )
                        }
                        val waitMs = when {
                            isToggle -> 90L
                            isLegacyFocusStealingVd(targetDisp) -> 110L
                            _zeroAnimationActive.value -> 65L
                            else -> 95L
                        }
                        if (vd != null) vd.requestImmediateFrame()
                        val woke = awaitUiChangeEvent(targetDisp, waitMs)
                        if (woke) {
                            delay(if (_zeroAnimationActive.value) 10L else 18L)
                        }
                        a11y.invalidateHierarchyHashCache()
                        val frameChanged = GroundedClickSafety.changed(preFrameSig, vd?.currentFrameSignature().orEmpty())
                        var changed = frameChanged || a11y.hasGroundedHandleCheckFlipped(targetDisp, id, attempt.preChecked)
                        if (!changed) {
                            val afterStateSig = a11y.captureLiveStateFingerprint(targetDisp)
                            changed = GroundedClickSafety.changed(beforeStateSig, afterStateSig)
                        }
                        // If Android Accessibility ALREADY fired a window/content event (`woke == true`), the click
                        // registered and the app is mid-transition: wait 55ms for render commit instead of firing a
                        // dangerous duplicate physical tap onto the newly opening page!
                        if (!changed && woke) {
                            awaitUiChangeEvent(targetDisp, if (_zeroAnimationActive.value) 35L else 60L)
                            a11y.invalidateHierarchyHashCache()
                            changed = GroundedClickSafety.changed(preFrameSig, vd?.currentFrameSignature().orEmpty()) ||
                                GroundedClickSafety.changed(beforeStateSig, a11y.captureLiveStateFingerprint(targetDisp))
                        }
                        // Zero-LLM Silent ACTION_CLICK Escalation:
                        // ONLY escalate when ZERO Accessibility event fired (`!woke`) AND ZERO UI/pixel delta occurred
                        // (classic WebView/Flutter/CustomView silent-true no-op ACTION_CLICK)!
                        val centerPx = attempt.centerPx
                        var escalatedPhysically = false
                        if (targetDisp != Display.DEFAULT_DISPLAY && !changed && !woke && centerPx != null &&
                            GroundedClickSafety.shouldEscalateSilentClick(peekLabel, isToggle, longPress, changed) &&
                            sameScreen() && clickOrigin === source &&
                            a11y.liveGroundedCenter(targetDisp, id, peeked, centerPx) != null
                        ) {
                            val physOk = if (vd != null) {
                                tapVdPxImeSafe(vd, centerPx.first, centerPx.second, longPress = false, durationMs = lpDur)
                            } else {
                                a11y.performTapPx(
                                    centerPx.first,
                                    centerPx.second,
                                    targetDisp,
                                    targetPackage = source.pkg,
                                    targetWindow = peeked.windowId,
                                    skipObstructionCheck = true,
                                )
                            }
                            if (physOk) {
                                escalatedPhysically = true
                                recordActionDispatched(vd)
                                if (vd != null) vd.requestImmediateFrame()
                                awaitUiChangeEvent(targetDisp, if (_zeroAnimationActive.value) 24L else 42L)
                                a11y.invalidateHierarchyHashCache()
                                changed = GroundedClickSafety.changed(preFrameSig, vd?.currentFrameSignature().orEmpty()) ||
                                    GroundedClickSafety.changed(beforeStateSig, a11y.captureLiveStateFingerprint(targetDisp))
                            }
                        }
                        if (vd != null) refreshTopPackageAsync(vd)
                        return@withContext ai.sol.next.core.agent.GroundedActionResult(
                            ok = true,
                            summary = if (changed) {
                                if (escalatedPhysically) "已物理精校补点 ${attempt.label}$occNote，检测到界面变化。"
                                else "已点击 ${attempt.label}，检测到界面变化。"
                            } else GroundedClickSafety.PENDING,
                            method = when {
                                escalatedPhysically && changed -> "a11y_escalated_physical_tap"
                                changed -> attempt.method
                                else -> "accepted_pending_verification"
                            },
                            escalatedToGesture = escalatedPhysically,
                            tappedCoord = attempt.centerNorm,
                        )
                    }
                    // Handle exists (e.g. OCR element or non-ACTION_CLICK custom view) -> exact occlusion-safe pixel hardware gesture!
                    val centerPx = attempt.centerPx
                    if (centerPx != null) {
                        if (!sameScreen() || clickOrigin!==source ||
                            a11y.liveGroundedCenter(targetDisp,id,peeked,centerPx)==null) return@withContext blocked()
                        if (cli != null) return@withContext cliTap(centerPx.first, centerPx.second, false, attempt.centerNorm)
                        val ok = if (vd != null) {
                            tapVdPxImeSafe(vd, centerPx.first, centerPx.second, longPress = longPress, durationMs = lpDur)
                        } else {
                            if (longPress) a11y.performLongPressPx(centerPx.first.toFloat(), centerPx.second.toFloat(), lpDur, targetDisp)
                            else a11y.performTapPx(
                                centerPx.first,
                                centerPx.second,
                                targetDisp,
                                targetPackage = source.pkg,
                                targetWindow = peeked.windowId,
                                skipObstructionCheck = true,
                            )
                        }
                        if (ok) {
                            recordActionDispatched(vd)
                            awaitUiChangeEvent(targetDisp, if (_zeroAnimationActive.value) 35L else 55L)
                            if (vd != null) refreshTopPackageAsync(vd)
                        }
                        return@withContext ai.sol.next.core.agent.GroundedActionResult(
                            ok = ok,
                            summary = if (ok) "${attempt.label}$occNote · ${GroundedClickSafety.PENDING}" else "执行失败：手势点击 ${attempt.label} 被取消",
                            method = if (ok) "accepted_pending_verification" else attempt.method,
                            escalatedToGesture = true,
                            tappedCoord = attempt.centerNorm,
                        )
                    }
                }
            }

            // An ordinal belongs only to its source snapshot. Never reinterpret a missing ID as text or coordinates.
            val shellNode = source.shell[id]
            if (shellNode != null) {
                if (vd == null && targetDisp != Display.DEFAULT_DISPLAY) return@withContext blocked()
                val fresh = readShellUiTreePruned(targetDisp,source.width,source.height,vd,cli?.expanded == true)
                    ?: return@withContext blocked()
                val live = shellPrunedNodesByDisplay[targetDisp]?.singleOrNull { it.index==id }
                if(live != shellNode || (source.pkg.isNotBlank() && !fresh.contains("pkg=${source.pkg} ")) ||
                    !sameScreen() || source!==clickOrigin) return@withContext blocked()
                val nx=live.cx
                val ny=live.cy
                if(!GroundedClickSafety.validPoint(nx,ny)) return@withContext blocked()
                if (cli != null) return@withContext cliTap(nx, ny, true, nx to ny)
                val ok=if(vd!=null) {
                    if(longPress) vd.injectLongPressNorm(nx,ny,lpDur) else vd.injectTapNorm(nx,ny)
                } else {
                    val px=(nx*(source.width-1)/999.0).roundToInt()
                    val py=(ny*(source.height-1)/999.0).roundToInt()
                    val cmd=if(longPress)"input -d 0 swipe $px $py $px $py $lpDur" else "input -d 0 tap $px $py"
                    ai.sol.next.os.SolTouchGuardOverlay.withActivePassThrough {
                        sameScreen() && helperHub.runShellCommand(cmd)?.first == 0
                    }
                }
                if(ok) recordActionDispatched(vd)
                return@withContext ai.sol.next.core.agent.GroundedActionResult(ok,
                    if(ok)GroundedClickSafety.PENDING else "执行失败：点击 #$id 未受理。",
                    method=if(ok)"accepted_pending_verification" else "shell_handle_failed",tappedCoord=nx to ny)
            }
            // A visual-only OCR / L1 affordance element can dispatch 1:1 occlusion-safe taps on BOTH
            // Virtual Display (dHash Hamming <= 3 verified) AND Main Display (fresh same-package A11y gesture).
            val ocrFresh = expected.fromOcr &&
                android.os.SystemClock.uptimeMillis() - source.captured in 0L..GroundedClickSafety.SNAPSHOT_FRESH_WINDOW_MS &&
                sameScreen() && source === clickOrigin
            if (ocrFresh) {
                val siblingBoxes = source.elements.values
                    .asSequence()
                    .filter { it.id != id && it.bounds.isValid && (it.clickable || it.editable || it.checkable || it.fromOcr) }
                    .map { ai.sol.next.core.agent.SolPrecisionGroundingEngine.IntBox(it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom) }
                    .toList()
                val safeNorm = ai.sol.next.core.agent.SolPrecisionGroundingEngine.computeSafeTapPoint(
                    target = ai.sol.next.core.agent.SolPrecisionGroundingEngine.IntBox(
                        expected.bounds.left, expected.bounds.top, expected.bounds.right, expected.bounds.bottom,
                    ),
                    occluders = siblingBoxes,
                    screenW = 1000,
                    screenH = 1000,
                )
                val nx = safeNorm.x.coerceIn(0, 999)
                val ny = safeNorm.y.coerceIn(0, 999)
                if (vd != null && source.signature.isNotBlank()) {
                    if (!isGameVd) awaitVirtualDisplayMotionSettleIfRecent(vd)
                    val liveSig = vd.currentFrameSignature()
                    // Generous Hamming tolerance (<= 22) allows banners, maps, videos, and carousels to animate
                    // while still blocking genuine full-page transitions or geometry flips.
                    if (GroundedClickSafety.frameStillMatches(source.signature, liveSig, maxHamming = 22)) {
                        if (cli != null) return@withContext cliTap(nx, ny, true, nx to ny)
                        val ok = if (longPress) vd.injectLongPressNorm(nx, ny, lpDur) else vd.injectTapNorm(nx, ny)
                        if (ok) recordActionDispatched(vd)
                        return@withContext ai.sol.next.core.agent.GroundedActionResult(
                            ok,
                            if (ok) GroundedClickSafety.PENDING else "执行失败：视觉点击未受理。",
                            method = if (ok) "accepted_pending_verification" else "visual_handle_failed",
                            tappedCoord = nx to ny,
                        )
                    }
                }
                if (vd == null && a11y != null) {
                    val px = (nx * (source.width - 1).coerceAtLeast(1) / 999.0).roundToInt()
                    val py = (ny * (source.height - 1).coerceAtLeast(1) / 999.0).roundToInt()
                    val ok = if (longPress) {
                        a11y.performLongPressPx(px.toFloat(), py.toFloat(), lpDur, targetDisp)
                    } else {
                        a11y.performTapPx(
                            px,
                            py,
                            targetDisp,
                            targetPackage = source.pkg,
                            skipObstructionCheck = true,
                        )
                    }
                    if (ok) recordActionDispatched(null)
                    return@withContext ai.sol.next.core.agent.GroundedActionResult(
                        ok,
                        if (ok) GroundedClickSafety.PENDING else "执行失败：主屏视觉点击未受理。",
                        method = if (ok) "accepted_pending_verification" else "main_visual_handle_failed",
                        escalatedToGesture = true,
                        tappedCoord = nx to ny,
                    )
                }
            }
            return@withContext blocked()
        }

        // Path 2: Text label click (with Send-button contract verification & bilingual aliases)
        if (!text.isNullOrBlank()) {
            val raw = if (longPress) longPressTarget(query = text, durationMs = lpDur) else clickText(text)
            val ok = ai.sol.next.os.TouchOcclusion.acceptedReply(raw)
            if (ok) {
                recordActionDispatched(vd)
                awaitUiChangeEvent(targetDisp, if (_zeroAnimationActive.value) 25L else 40L)
            }
            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                ok = ok,
                summary = if(ok)GroundedClickSafety.PENDING+"\n"+raw else raw,
                method = if(ok)"accepted_pending_verification" else if("目标被" in raw)"target_occluded" else "text_click_not_accepted",
            )
        }

        // Path 3: Direct normalized coordinates (e.g. from visual screenshot / 0..999 game ruler grid)
        if (xNorm != null && yNorm != null) {
            val nx = xNorm
            val ny = yNorm
            if (source==null || source!==clickOrigin || !sameScreen()) return@withContext blocked()
            if (!longPress && isFastGameCanvasActive()) {
                val (verifiedOk, detail) = dispatchVerifiedGameTap(vd, a11y, targetDisp, nx, ny)
                return@withContext ai.sol.next.core.agent.GroundedActionResult(
                    ok = verifiedOk,
                    summary = detail,
                    method = if (verifiedOk) "game_coord_tap_verified" else "game_coord_tap_zero_delta",
                    tappedCoord = nx to ny,
                )
            }
            if (!longPress && isDeadTapMasked(nx, ny)) {
                return@withContext ai.sol.next.core.agent.GroundedActionResult(
                    ok = false,
                    summary = "⚡ 零误点负样本拦截：坐标 ($nx,$ny) 历史连续无响应已加入黑名单，请改用 #id、文字定位、滚动或 ui_inspect(mode=\"crop\") 重新精校！",
                    method = "dead_tap_blocked",
                    tappedCoord = nx to ny,
                )
            }
            if (android.os.SystemClock.uptimeMillis() - source.captured !in 0L..GroundedClickSafety.SNAPSHOT_FRESH_WINDOW_MS) {
                return@withContext blocked()
            }
            if (vd != null && !isGameVd) {
                awaitVirtualDisplayMotionSettleIfRecent(vd)
            }
            val ok = if(vd!=null) tapVdCoordImeSafe(vd,nx,ny,longPress,lpDur) else if(a11y!=null) {
                if(longPress) a11y.performLongPressPx((nx*(source.width-1)/999f),(ny*(source.height-1)/999f),lpDur,targetDisp)
                else a11y.performTapPx(
                    (nx*(source.width-1)/999.0).roundToInt(),
                    (ny*(source.height-1)/999.0).roundToInt(),
                    targetDisp,
                    targetPackage = source.pkg,
                    skipObstructionCheck = true,
                )
            } else false
            if (ok) recordActionDispatched(vd)
            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                ok = ok,
                summary = if(ok)GroundedClickSafety.PENDING else "执行失败：坐标触控未受理。",
                method = if(ok)"accepted_pending_verification" else "coord_failed",
                tappedCoord = nx to ny,
            )
        }

        ai.sol.next.core.agent.GroundedActionResult(
            ok = false,
            summary = "执行失败：ui_click 缺少 id、text 或 (x,y) 坐标",
            method = "invalid_args",
        )
    }

    override suspend fun groundedTapSequence(
        points: List<ai.sol.next.core.agent.TapPoint>,
    ): ai.sol.next.core.agent.GroundedActionResult = withContext(Dispatchers.IO) {
        slotBeforeActionGate?.invoke()
        invalidateTreeCache()
        if (points.isEmpty()) {
            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                ok = false,
                summary = "执行失败：ui_tap_sequence 缺少有效坐标点",
                method = "tap_seq_empty",
            )
        }
        val vd = activeOrReconnectVirtualDisplay()
        if (requiresBoundDisplay && vd == null) {
            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                ok = false,
                summary = "当前独立虚拟屏未就绪或已断开，已阻止回退主屏",
                method = "slot_vd_unavailable",
            )
        }
        if (vd == null && handlesInvalidatedOnMain) {
            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                ok = false,
                summary = consumeDisplaySwitchSignal()
                    ?: "[DISPLAY_SWITCHED_TO_MAIN] 后台虚拟屏已断开并切换至主屏，旧坐标已失效，请先重新获取画面后再连点。",
                method = "display_switched_guard",
            )
        }
        val a11y = if (vd == null) awaitAccessibilityReady() else SolOsAccessibilityService.instance
        if (vd == null && a11y == null) {
            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                ok = false,
                summary = "OS 驱动未连接",
                method = "tap_seq_disconnected",
            )
        }
        val targetDisp = vd?.displayId ?: activeLocalBgDisplayId()
        val clamped = points.take(12)
        val labels = ArrayList<String>(clamped.size)
        for ((idx, pt) in clamped.withIndex()) {
            val nx = pt.xNorm.coerceIn(0, 999)
            val ny = pt.yNorm.coerceIn(0, 999)
            val gap = if (idx < clamped.lastIndex) pt.delayAfterMs.coerceIn(50L, 350L) else 120L
            val ok = dispatchFastRawTap(vd, a11y, targetDisp, nx, ny, settleMs = gap)
            if (!ok) {
                return@withContext ai.sol.next.core.agent.GroundedActionResult(
                    ok = false,
                    summary = "连点第 ${idx + 1}/${clamped.size} 步 ($nx,$ny) 下发失败",
                    method = "tap_seq_partial",
                )
            }
            labels += pt.label.ifBlank { "($nx,$ny)" }
        }
        ai.sol.next.core.agent.GroundedActionResult(
            ok = true,
            summary = "已下发 ${labels.size} 次点击，效果待核验：${labels.joinToString(" → ")}",
            method = "game_tap_sequence",
            tappedCoord = clamped.last().let { it.xNorm.coerceIn(0, 999) to it.yNorm.coerceIn(0, 999) },
        )
    }

    private fun rejectedCliInput() =
        GroundedActionResult(false, "目标或焦点已变化，请重新读取画面。", method = "stale_handle_blocked")

    /** The CLI will read and verify the next page itself. Dispatch at most one
     * operation on its inspected page, without the generic driver's recovery loop. */
    private suspend fun cliInput(
        cli: CliDisplayScope, vd: SolVirtualDisplay?, id: Int?, text: String? = null, direction: String? = null,
        back: Boolean = false,
    ): GroundedActionResult {
        val ctx = currentCoroutineContext()
        val proof = ctx[ai.sol.next.core.agent.ClickOriginProof] ?: return rejectedCliInput()
        val source = clickOrigin ?: return rejectedCliInput()
        if (vd == null || !cli.accepts(isIsolatedPoolSlot, vd.displayId, vd.isSecureProtected) ||
            source.vd !== vd || source.pkg != cli.pkg || source.display != vd.displayId ||
            !proof.matches(source.snapshotId, source.display, source.pkg, source.activity, source.width, source.height,
                id, id?.let(source.elements::get))) return rejectedCliInput()
        val display = vd.displayId
        val a11y = SolOsAccessibilityService.instance
        var mark: LiveScreenObservation? = null
        fun current(): Boolean {
            ctx.ensureActive()
            val vp = vd.viewportFlow.value
            return activeVirtualDisplay() === vd && !vd.isSecureProtected && clickOrigin === source &&
                SolOsAccessibilityService.instance === a11y &&
                (vp == null || vp.inputWidth == source.width && vp.inputHeight == source.height)
        }
        fun claim(): Boolean {
            if (!current() || !cli.claimClick() || !current()) return false
            mark = vd.beginObservedInput()
            return true
        }
        if (!current()) return rejectedCliInput()
        fun reconnect() = GroundedActionResult(false, "请重新连接虚拟屏助手，再核对画面。", method = "cli_helper_required")
        val result = if (back) {
            // On Android 13 and earlier, an explicit, verified navigation node
            // avoids disturbing the main display's IME. Never click a guessed icon.
            val target = if (isLegacyFocusStealingVd(display) && a11y != null && !isGameOnVirtualDisplay(vd))
                CliSingleInput.backTarget(source.elements.values) else null
            if (target != null && a11y != null && source.shell[target.id] == null) {
                a11y.attemptCliBack(display, cli.pkg, target, ::claim)
            } else {
                awaitDisplay0TypingPauseIfLegacyVd(display)
                if (!vd.supportsCliInput(helperHub.currentShell(), CliSingleInput.BACK_ONCE)) return reconnect()
                if (source.signature.isNotBlank() &&
                    !GroundedClickSafety.frameStillMatches(source.signature, vd.currentFrameSignature(), maxHamming = 22))
                    return rejectedCliInput()
                CliSingleInput.send(::claim) { vd.cliBackOnce(cli.pkg) }
            }
        } else if (text != null) {
            val field = source.elements[id] ?: return rejectedCliInput()
            val focus = cli.expectedFocus ?: return rejectedCliInput()
            if (a11y == null || text.isEmpty() || !CliSingleInput.focused(field, focus)) return rejectedCliInput()
            if (cli.pkg == VirtualWechat.PKG &&
                !vd.supportsCliInput(helperHub.currentShell(), CliSingleInput.FOCUSED_TEXT)) return reconnect()
            val binding = wechatBinding(vd) ?: return rejectedCliInput()
            if ((binding != VirtualWechat.Binding.NONE) != (cli.pkg == VirtualWechat.PKG)) return rejectedCliInput()
            val profileWrite: ((String) -> Boolean)? = if (binding == VirtualWechat.Binding.NONE) null else { key ->
                wechatBinding(vd) == binding && current() &&
                    vd.performNodeAction(key, SolShellUiTree.ACTION_SET_FOCUSED_TEXT, text) == 1
            }
            a11y.attemptCliType(display, cli.pkg, field, focus.text, text, ::claim, profileWrite)
        } else {
            if (direction == null || direction !in setOf("up", "down", "left", "right")) return rejectedCliInput()
            val target = CliSingleInput.scrollTarget(source.elements.values, id, direction)
            if (id != null && target == null) return rejectedCliInput()
            val shell = target?.let { source.shell[it.id] }
            val native = when {
                shell != null || target == null -> CliSingleInput.UNSUPPORTED
                a11y == null -> CliSingleInput.BLOCKED
                else -> a11y.attemptCliScroll(display, cli.pkg, target, direction, ::claim)
            }
            native.orDrag {
                if (!vd.alignFirstGesture() || !current()) return rejectedCliInput()
                awaitDisplay0TypingPauseIfLegacyVd(display)
                if (shell != null) {
                    val live = readShellUiTreePruned(display, source.width, source.height, vd, cli.expanded)
                    if (live?.startsWith("d=$display pkg=" + cli.pkg + " ") != true ||
                        shellPrunedNodesByDisplay[display]?.singleOrNull { it.index == shell.index } != shell)
                        return rejectedCliInput()
                }
                if (source.signature.isNotBlank() &&
                    !GroundedClickSafety.frameStillMatches(source.signature, vd.currentFrameSignature(), maxHamming = 22))
                    return rejectedCliInput()
                val ime = SolOsAccessibilityService.isImeVisibleForDisplay(display)
                val top = if (ime) SolOsAccessibilityService.imeTopNormForDisplay(display) else 1000
                val bounds = target?.bounds?.let { intArrayOf(it.left, it.top, it.right, it.bottom) }
                val segment = GroundedClickSafety.computeScrollDragSegment(direction, bounds, ime, top)
                if (!CliSingleInput.withinTarget(segment, target, top)) return rejectedCliInput()
                vd.injectCliScrollDrag(segment, source.width, source.height, ::claim)
            }
        }
        if (result == CliSingleInput.BLOCKED || result == CliSingleInput.UNSUPPORTED) return rejectedCliInput()
        val action = mark
        val method = if (back) "cli_back" else if (text == null) "cli_scroll" else "cli_type"
        if (result != CliSingleInput.ACCEPTED || !current() || action !== vd.inputObservation)
            return GroundedActionResult(false, "结果未确认，请勿重放。", method = method + "_uncertain")
        recordActionDispatched(vd, action)
        a11y?.invalidateHierarchyHashCache()
        vd.requestImmediateFrame()
        val timeout = when {
            back -> if (_zeroAnimationActive.value) 105L else 155L
            text != null -> 30L
            _zeroAnimationActive.value -> 75L
            else -> 130L
        }
        if (action != null) {
            action.awaitRead(vd.frameSequence, if (_zeroAnimationActive.value) 16L else 28L,
                sample = { vd.changedPixels(action) },
                ordinary = { if (a11y != null) awaitUiChangeEvent(display, timeout) else delay(timeout) })
        } else awaitUiChangeEvent(display, timeout)
        if (!current() || action !== vd.inputObservation)
            return GroundedActionResult(false, "结果未确认，请勿重放。", method = method + "_uncertain")
        return GroundedActionResult(true, "已派发，等待新画面核验。", method = method)
    }

    override suspend fun groundedType(
        id: Int?,
        target: String?,
        text: String,
        clear: Boolean,
        submit: Boolean,
    ): ai.sol.next.core.agent.GroundedActionResult = withContext(Dispatchers.IO) {
        slotBeforeActionGate?.invoke()
        invalidateTreeCache()
        val vd = activeOrReconnectVirtualDisplay()
        if (requiresBoundDisplay && vd == null) {
            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                ok = false,
                summary = "当前独立虚拟屏未就绪或已断开，已阻止回退主屏",
                method = "slot_vd_unavailable",
            )
        }
        if (vd == null && handlesInvalidatedOnMain) {
            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                ok = false,
                summary = consumeDisplaySwitchSignal()
                    ?: "[DISPLAY_SWITCHED_TO_MAIN] 后台虚拟屏已断开并切换至主屏，旧输入框句柄已失效，请重新获取画面后再输入。",
                method = "display_switched_guard",
            )
        }
        val targetDisp = vd?.displayId ?: activeLocalBgDisplayId()
        val a11y = SolOsAccessibilityService.instance

        kotlin.coroutines.coroutineContext[CliDisplayScope]?.let { cli ->
            if (id != null || target != null || !clear || submit) return@withContext rejectedCliInput()
            return@withContext cliInput(cli, vd, cli.expectedFocus?.elementId, text = text)
        }

        if (id != null && a11y != null) {
            // Zero-MotionEvent Direct Set-Text Fast Path on VirtualDisplays (Android 13 anti-IME-theft!):
            // If handle #id is ALREADY a live genuine `isEditable == true` input (not a fake TextView search bar),
            // bypass `attemptGroundedHandleClick` and `injectTapPx` completely so InputDispatcher never steals
            // mTopFocusedDisplayId or collapses Display 0's soft keyboard. Fall back to click + paste ONLY if
            // only when ACTION_SET_TEXT was rejected, never on an unverified accepted dispatch.
            if (targetDisp != Display.DEFAULT_DISPLAY) {
                val direct = a11y.tryDirectSetTextOnDisplay(
                    displayId = targetDisp,
                    text = text,
                    clearFirst = clear,
                    preferredHandleId = id,
                )
                if (direct.dispatched && !direct.verified) {
                    return@withContext ai.sol.next.core.agent.GroundedActionResult(
                        ok = false, summary = "输入已送达但未能核实，已暂停以免重复输入。", method = "unverified_set_text",
                    )
                }
                if (direct.targetFoundEditable && direct.verified) {
                    if (!submit) {
                        return@withContext ai.sol.next.core.agent.GroundedActionResult(
                            ok = true,
                            summary = "✓ 已免触控直填 ${direct.label}（${text.length}字，零触控防抢输入法）",
                            method = "vd_direct_set_text",
                            verifiedReadback = direct.readback,
                        )
                    }
                    val dispatched = submitAfterTypeOnDisplay(vd, a11y, targetDisp, preferredHandleId = id)
                    return@withContext ai.sol.next.core.agent.GroundedActionResult(
                        ok = dispatched,
                        summary = if (dispatched) "✓ 已免触控直填 ${direct.label}（${text.length}字） -> 已提交" else "执行失败：已输入但提交失败",
                        method = "vd_direct_set_text_submit",
                        verifiedReadback = direct.readback,
                    )
                }
            }

            val clickAttempt = a11y.attemptGroundedHandleClick(targetDisp, id, longPress = false, preferEditable = true)
            if (clickAttempt != null) {
                if (clickAttempt.stale) {
                    return@withContext ai.sol.next.core.agent.GroundedActionResult(
                        ok = false,
                        summary = "⚡ 零误点防护：${clickAttempt.label} 已不在当前实时画面（页面或弹窗已变化），已拦截旧输入框句柄，请按最新画面重新定位。",
                        method = "stale_handle_blocked",
                    )
                }
                if (!clickAttempt.dispatched && clickAttempt.centerPx != null) {
                    val (px, py) = clickAttempt.centerPx
                    if (vd != null) tapVdPxImeSafe(vd, px, py) else a11y.performTapPx(px, py, targetDisp)
                }
                // Event-driven focus wait WITH fake-search-bar dynamic takeover:
                // Many super-apps (Taobao/Meituan/Xiaohongshu) show a fake TextView search bar that opens a NEW
                // activity with a fresh EditText upon tap. Checking `allowUniqueEditableFallback = true` catches
                // the new live EditText in ~40ms instead of burning an 850ms timeout on the stale handle!
                val deadline = android.os.SystemClock.uptimeMillis() + 780L
                val firstWaitMs = if (isLegacyFocusStealingVd(targetDisp) && clickAttempt.dispatched) 180L else 50L
                var escalated = false
                var firstPass = true
                while (android.os.SystemClock.uptimeMillis() < deadline) {
                    if (a11y.readFocusedInputReadback(targetDisp, preferredHandleId = id, allowUniqueEditableFallback = true).available) break
                    awaitUiChangeEvent(targetDisp, if (firstPass) firstWaitMs else 50L)
                    firstPass = false
                    if (!escalated && !a11y.readFocusedInputReadback(targetDisp, preferredHandleId = id, allowUniqueEditableFallback = true).available && clickAttempt.centerPx != null) {
                        escalated = true
                        val (px, py) = clickAttempt.centerPx
                        if (vd != null) {
                            awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
                            vd.injectTapPx(px, py)
                        } else {
                            a11y.performTapPx(px, py, targetDisp)
                        }
                    }
                }
                val origStillEditable = a11y.readFocusedInputReadback(targetDisp, preferredHandleId = id, allowUniqueEditableFallback = false).available
                val effectiveHandleId = if (origStillEditable) id else null
                val typeOut = typeTextInternal(text, clearFirst = clear, preferredHandleId = effectiveHandleId)
                if (!typeOut.startsWith("✓")) {
                    return@withContext ai.sol.next.core.agent.GroundedActionResult(
                        ok = false,
                        summary = "执行失败：$typeOut",
                        method = "handle_type_failed",
                    )
                }
                val readback = a11y.readFocusedInputReadback(targetDisp, preferredHandleId = effectiveHandleId, allowUniqueEditableFallback = true).text
                if (!submit) {
                    return@withContext ai.sol.next.core.agent.GroundedActionResult(
                        ok = true,
                        summary = "✓ 已聚焦 ${clickAttempt.label} -> $typeOut",
                        method = "handle_type_verified",
                        verifiedReadback = readback,
                    )
                }
                val dispatched = submitAfterTypeOnDisplay(vd, a11y, targetDisp, preferredHandleId = effectiveHandleId)
                return@withContext ai.sol.next.core.agent.GroundedActionResult(
                    ok = dispatched,
                    summary = if (dispatched) "✓ 已聚焦 ${clickAttempt.label} -> $typeOut -> 已提交" else "执行失败：已输入但提交失败",
                    method = "handle_type_submit",
                    verifiedReadback = readback,
                )
            }
            // OCR / L1 visual search-bar fallback: if `#id` is a visual-only box without an A11y handle
            // (e.g. Taobao/Qunar/WebView custom search bar), tap its exact coordinates first, wait for the
            // resulting EditText to focus, then write + verify readback + submit!
            val visualEl = clickOrigin?.takeIf { it.display == targetDisp }?.elements?.get(id)
            if (visualEl != null && visualEl.bounds.isValid) {
                val nx = visualEl.bounds.centerX.coerceIn(0, 999)
                val ny = visualEl.bounds.centerY.coerceIn(0, 999)
                val tapped = if (vd != null) {
                    tapVdCoordImeSafe(vd, nx, ny)
                } else {
                    val tapMsg = a11y.performTapNorm(nx, ny, targetDisp)
                    tapMsg.startsWith("已")
                }
                if (tapped) {
                    recordActionDispatched(vd)
                    val deadline = android.os.SystemClock.uptimeMillis() + 750L
                    while (android.os.SystemClock.uptimeMillis() < deadline) {
                        if (a11y.readFocusedInputReadback(targetDisp, allowUniqueEditableFallback = true).available) break
                        awaitUiChangeEvent(targetDisp, 80L)
                    }
                    val typeOut = typeTextInternal(text, clearFirst = clear, preferredHandleId = null)
                    if (typeOut.startsWith("✓")) {
                        val readback = a11y.readFocusedInputReadback(targetDisp, allowUniqueEditableFallback = true).text
                        if (!submit) {
                            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                                ok = true,
                                summary = "✓ 已点击视觉输入框 #$id -> $typeOut",
                                method = "visual_handle_type_verified",
                                verifiedReadback = readback,
                            )
                        }
                        val dispatched = submitAfterTypeOnDisplay(vd, a11y, targetDisp, preferredHandleId = null)
                        return@withContext ai.sol.next.core.agent.GroundedActionResult(
                            ok = dispatched,
                            summary = if (dispatched) "✓ 已点击视觉输入框 #$id -> $typeOut -> 已提交" else "执行失败：已输入但提交失败",
                            method = "visual_handle_type_submit",
                            verifiedReadback = readback,
                        )
                    }
                }
            }
        }

        // Shell-only #id focus + type fallback when Accessibility is temporarily unavailable
        if (id != null && a11y == null) {
            val shellHit = shellPrunedNodesByDisplay[targetDisp]?.firstOrNull { it.index == id }
            val somHit = if (cachedSomDisplayId == targetDisp) cachedSomElements[id] else null
            val cx = shellHit?.cx ?: somHit?.xNorm
            val cy = shellHit?.cy ?: somHit?.yNorm
            val lbl = shellHit?.label ?: somHit?.label ?: "#$id"
            if (cx != null && cy != null) {
                // Android <= 13 Shell-Only Zero-MotionEvent Fast Path: try direct ACTION_SET_TEXT + ACTION_IME_ENTER FIRST!
                // Respect `clear == false`: only use ACTION_SET_TEXT when clearing OR when existing text is readable so we append cleanly!
                if (vd != null && isLegacyFocusStealingVd(vd.displayId)) {
                    val existingTxt = if (!clear) runCatching { helperHub.currentShell()?.readFocusedInputText(targetDisp) }.getOrNull() else ""
                    val payloadForSetText = if (clear) text else existingTxt?.let { it + text }
                    val directSet = payloadForSetText != null &&
                        vd.performNodeAction(lbl.takeIf { !it.startsWith("#") }, SolShellUiTree.ACTION_SET_TEXT, payloadForSetText) == 1
                    if (directSet) {
                        val readback = runCatching { helperHub.currentShell()?.readFocusedInputText(targetDisp) }.getOrNull().orEmpty()
                        if (!submit) {
                            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                                ok = true,
                                summary = "⚡ 已免触控内核直填 #$id「$lbl」",
                                method = "shell_direct_set_text",
                                verifiedReadback = readback,
                            )
                        }
                        val imeSub = vd.performNodeAction(null, SolShellUiTree.ACTION_IME_ENTER) == 1 ||
                            clickSearchSubmitButtonPureA11y(vd, null, targetDisp)
                        if (imeSub) {
                            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                                ok = true,
                                summary = "⚡ 已免触控内核直填 #$id「$lbl」-> 已提交",
                                method = "shell_direct_set_text_submit",
                                verifiedReadback = readback,
                            )
                        }
                    }
                }
                val tapped = if (vd != null) {
                    tapVdCoordImeSafe(vd, cx, cy)
                } else if (helperHub.connected.value) {
                    val (rw, rh, _) = resolveVirtualDisplayMetrics()
                    val px = ((cx.coerceIn(0, 999) * (rw - 1)) / 999f).roundToInt()
                    val py = ((cy.coerceIn(0, 999) * (rh - 1)) / 999f).roundToInt()
                    ai.sol.next.os.SolTouchGuardOverlay.withActivePassThrough {
                        helperHub.runShellCommand("input tap $px $py")?.first == 0
                    }
                } else {
                    false
                }
                if (tapped) {
                    val deadline = android.os.SystemClock.uptimeMillis() + 320L
                    while (android.os.SystemClock.uptimeMillis() < deadline) {
                        val fTxt = runCatching { helperHub.currentShell()?.readFocusedInputText(targetDisp) }.getOrNull()
                        if (fTxt != null) break
                        delay(35L)
                    }
                    val typeOut = typeTextInternal(text, clearFirst = clear, preferredHandleId = null)
                    if (!typeOut.startsWith("✓")) {
                        return@withContext ai.sol.next.core.agent.GroundedActionResult(
                            ok = false,
                            summary = "执行失败：$typeOut",
                            method = "shell_handle_type_failed",
                        )
                    }
                    val readback = runCatching { helperHub.currentShell()?.readFocusedInputText(targetDisp) }.getOrNull().orEmpty()
                    if (!submit) {
                        return@withContext ai.sol.next.core.agent.GroundedActionResult(
                            ok = true,
                            summary = "✓ 已聚焦 #$id「$lbl」 -> $typeOut",
                            method = "shell_handle_type_verified",
                            verifiedReadback = readback,
                        )
                    }
                    val preFrame = vd?.currentFrameSignature().orEmpty()
                    var submitted = if (vd != null && vd.performNodeAction(null, SolShellUiTree.ACTION_IME_ENTER) == 1) {
                        true
                    } else if (vd != null) {
                        awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
                        vd.injectKey(KeyEvent.KEYCODE_ENTER)
                    } else helperHub.runShellCommand("input keyevent 66")?.first == 0
                    if (submitted) {
                        delay(if (_zeroAnimationActive.value) 110L else 180L)
                        val postFrame = vd?.currentFrameSignature().orEmpty()
                        if (preFrame.isNotEmpty() && postFrame == preFrame) {
                            clickSearchSubmitButton(vd, null, targetDisp)
                        }
                    } else {
                        submitted = clickSearchSubmitButton(vd, null, targetDisp)
                    }
                    return@withContext ai.sol.next.core.agent.GroundedActionResult(
                        ok = submitted,
                        summary = if (submitted) "✓ 已聚焦 #$id「$lbl」 -> $typeOut -> 已提交" else "执行失败：已输入但提交失败",
                        method = "shell_handle_type_submit",
                        verifiedReadback = readback,
                    )
                }
            }
        }

        val fallbackQuery = target?.trim().orEmpty()
        val raw = if (fallbackQuery.isNotBlank() || submit) {
            clickAndType(fallbackQuery, text, submit = submit, clearFirst = clear)
        } else {
            typeText(text, clearFirst = clear)
        }
        val ok = !raw.startsWith("执行失败") && !raw.startsWith("未找到") && !raw.startsWith("OS 驱动未连接")
        if (ok) recordActionDispatched(vd)
        if (ok && submit) {
            awaitUiChangeEvent(targetDisp, if (_zeroAnimationActive.value) 55L else 95L)
        }
        ai.sol.next.core.agent.GroundedActionResult(
            ok = ok,
            summary = raw,
            method = if (raw.startsWith("⚡ 已免触控直填")) "vd_direct_set_text" else "click_and_type",
            verifiedReadback = a11y?.readFocusedInputReadback(
                displayId = targetDisp,
                allowUniqueEditableFallback = targetDisp != Display.DEFAULT_DISPLAY,
            )?.text.orEmpty(),
        )
    }

    override suspend fun groundedScroll(
        direction: String,
        id: Int?,
        findText: String?,
        maxPages: Int,
    ): ai.sol.next.core.agent.GroundedActionResult = withContext(Dispatchers.IO) {
        slotBeforeActionGate?.invoke()
        invalidateTreeCache()
        val vd = activeOrReconnectVirtualDisplay()
        if (requiresBoundDisplay && vd == null) {
            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                ok = false,
                summary = "当前独立虚拟屏未就绪或已断开，已阻止回退主屏",
                method = "slot_vd_unavailable",
            )
        }
        if (vd == null && handlesInvalidatedOnMain) {
            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                ok = false,
                summary = consumeDisplaySwitchSignal()
                    ?: "[DISPLAY_SWITCHED_TO_MAIN] 后台虚拟屏已断开并切换至主屏，请先重新获取画面后再滚动。",
                method = "display_switched_guard",
            )
        }
        val targetDisp = vd?.displayId ?: activeLocalBgDisplayId()
        if (vd != null) {
            registerVirtualDisplayInputGeometry(vd)
        }
        val a11y = SolOsAccessibilityService.instance
        val dir = direction.trim().lowercase().ifBlank { "down" }

        kotlin.coroutines.coroutineContext[CliDisplayScope]?.let { cli ->
            if (findText != null || maxPages != 1 || direction.isBlank()) return@withContext rejectedCliInput()
            return@withContext cliInput(cli, vd, id, direction = dir)
        }

        // Deterministic multi-page scroll-and-find stopping immediately on match OR scroll edge!
        // Uses lightweight `captureLiveStateFingerprint` + `currentFrameSignature` instead of full
        // 1200-node `captureGroundedUiSnapshot` so scrolling stays <2ms and NEVER wipes OCR `#id` handles!
        if (!findText.isNullOrBlank()) {
            val clean = findText.trim()
            val pages = maxPages.coerceIn(1, 6)
            for (page in 0..pages) {
                val clickRes = clickText(clean)
                if (!clickRes.startsWith("未找到") && !clickRes.startsWith("后台虚拟屏未找到") && !clickRes.startsWith("OS 驱动未连接")) {
                    return@withContext ai.sol.next.core.agent.GroundedActionResult(
                        ok = true,
                        summary = if (page == 0) clickRes else "✓ 滚动 $page 屏后找到并点击：$clickRes",
                        method = "grounded_scroll_find",
                        scrollState = if (page == 0) "" else "MOVED",
                    )
                }
                if (page < pages) {
                    val beforeFp = a11y?.captureLiveStateFingerprint(targetDisp).orEmpty()
                    val beforeFrame = vd?.currentFrameSignature().orEmpty()
                    val (scrolled, usedNativeScroll) = performSingleGroundedScroll(vd, a11y, targetDisp, dir, id)
                    if (scrolled) recordActionDispatched(vd)
                    if (vd != null) vd.requestImmediateFrame()
                    awaitUiChangeEvent(targetDisp, if (_zeroAnimationActive.value) 75L else 130L)
                    var afterFp = a11y?.captureLiveStateFingerprint(targetDisp).orEmpty()
                    var afterFrame = vd?.currentFrameSignature().orEmpty()
                    var pageMoved = scrolled && didScrollMovePage(null, null, beforeFp, afterFp, beforeFrame, afterFrame)
                    // Escalate silent ACTION_SCROLL_FORWARD no-ops (WebView/Compose/nested lists) to zero-overshoot physical drag!
                    if (!pageMoved && usedNativeScroll) {
                        val dragged = performControlledScrollDrag(dir, id, targetDisp)
                        if (dragged) {
                            recordActionDispatched(vd)
                            if (vd != null) vd.requestImmediateFrame()
                            awaitUiChangeEvent(targetDisp, if (_zeroAnimationActive.value) 75L else 130L)
                            afterFp = a11y?.captureLiveStateFingerprint(targetDisp).orEmpty()
                            afterFrame = vd?.currentFrameSignature().orEmpty()
                            pageMoved = didScrollMovePage(null, null, beforeFp, afterFp, beforeFrame, afterFrame)
                        }
                    }
                    if (!pageMoved) {
                        return@withContext ai.sol.next.core.agent.GroundedActionResult(
                            ok = false,
                            summary = "已滑到列表边缘，未找到「$clean」（共滚动 ${page + 1} 次）",
                            method = "grounded_scroll_edge",
                            scrollState = "AT_EDGE",
                        )
                    }
                }
            }
            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                ok = false,
                summary = "滚动 $pages 屏后仍未找到「$clean」",
                method = "grounded_scroll_miss",
                scrollState = "MOVED",
            )
        }

        val beforeFp = a11y?.captureLiveStateFingerprint(targetDisp).orEmpty()
        val beforeFrame = vd?.currentFrameSignature().orEmpty()
        val (firstScrolled, usedNativeScroll) = performSingleGroundedScroll(vd, a11y, targetDisp, dir, id)
        if (firstScrolled) recordActionDispatched(vd)
        if (vd != null) vd.requestImmediateFrame()
        awaitUiChangeEvent(targetDisp, if (_zeroAnimationActive.value) 75L else 130L)
        var afterFp = a11y?.captureLiveStateFingerprint(targetDisp).orEmpty()
        var afterFrame = vd?.currentFrameSignature().orEmpty()
        var moved = firstScrolled && didScrollMovePage(null, null, beforeFp, afterFp, beforeFrame, afterFrame)
        var escalated = false
        // Auto-escalate silent Accessibility scroll no-ops to zero-overshoot physical drag
        if (!moved && usedNativeScroll) {
            val dragged = performControlledScrollDrag(dir, id, targetDisp)
            if (dragged) {
                recordActionDispatched(vd)
                escalated = true
                if (vd != null) vd.requestImmediateFrame()
                awaitUiChangeEvent(targetDisp, if (_zeroAnimationActive.value) 75L else 130L)
                afterFp = a11y?.captureLiveStateFingerprint(targetDisp).orEmpty()
                afterFrame = vd?.currentFrameSignature().orEmpty()
                moved = didScrollMovePage(null, null, beforeFp, afterFp, beforeFrame, afterFrame)
            }
        }
        val state = if (moved) "MOVED" else "AT_EDGE"
        ai.sol.next.core.agent.GroundedActionResult(
            ok = firstScrolled || escalated,
            summary = if (moved) "✓ 已向 $dir 滚动（内容已移动）" else "已向 $dir 滚动（已到达列表边缘）",
            method = if (escalated) "grounded_scroll_swipe_escalated" else "grounded_scroll",
            escalatedToGesture = escalated,
            scrollState = state,
        )
    }

    override suspend fun groundedScrollCollect(
        direction: String,
        maxPages: Int,
        stopText: String?,
    ): ai.sol.next.core.agent.GroundedActionResult = withContext(Dispatchers.IO) {
        invalidateTreeCache()
        val (vd, slotErr) = requireIsolatedSlotVdOrFail()
        if (slotErr != null) {
            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                ok = false,
                summary = slotErr,
                method = "slot_vd_unavailable",
            )
        }
        if (vd == null && handlesInvalidatedOnMain) {
            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                ok = false,
                summary = consumeDisplaySwitchSignal()
                    ?: "[DISPLAY_SWITCHED_TO_MAIN] 后台虚拟屏已断开并切换至主屏，请先重新获取画面后再采集。",
                method = "display_switched_guard",
            )
        }
        val targetDisp = vd?.displayId ?: activeLocalBgDisplayId()
        val a11y = SolOsAccessibilityService.instance
        if (vd == null && a11y == null) {
            return@withContext ai.sol.next.core.agent.GroundedActionResult(
                ok = false,
                summary = "OS 驱动未连接",
                method = "scroll_collect_disconnected",
            )
        }
        val dir = direction.trim().lowercase().ifBlank { "down" }
        val pages = maxPages.coerceIn(1, 6)
        val stopNeedle = stopText?.trim().orEmpty()
        val navNoise = setOf("返回", "首页", "我的", "个人中心", "消息", "聊天", "搜索", "分享", "更多", "关闭", "确定", "取消", "全部")
        val seenLines = LinkedHashSet<String>()
        val pageDigests = mutableListOf<String>()
        var hitStop = false
        var hitEdge = false

        fun collectFromSnap(snap: ai.sol.next.core.agent.UiSnapshot?, pageIdx: Int): Boolean {
            if (snap == null) return false
            val newlyAdded = mutableListOf<String>()
            var matchedStop = false
            for (el in snap.elements) {
                val txt = el.displayName.replace('\n', ' ').trim()
                if (txt.length < 2 || txt in navNoise) continue
                if (stopNeedle.isNotEmpty() && txt.contains(stopNeedle, ignoreCase = true)) {
                    matchedStop = true
                }
                if (seenLines.add(txt)) {
                    newlyAdded += txt.take(72)
                }
            }
            if (newlyAdded.isNotEmpty()) {
                pageDigests += "【第${pageIdx}屏】" + newlyAdded.take(18).joinToString(" | ").take(460)
            }
            return matchedStop
        }

        var prevSnap = captureGroundedSnapshot(includeAnnotatedImage = false, encodeImage = false)
        var prevFp = a11y?.captureLiveStateFingerprint(targetDisp).orEmpty()
        var prevFrame = vd?.currentFrameSignature().orEmpty()
        if (collectFromSnap(prevSnap, 1)) {
            hitStop = true
        }
        var scrolledCount = 0
        if (!hitStop) {
            for (p in 1..pages) {
                val (scrolled, usedNative) = performSingleGroundedScroll(vd, a11y, targetDisp, dir, null)
                if (vd != null) vd.requestImmediateFrame()
                awaitUiChangeEvent(targetDisp, if (_zeroAnimationActive.value) 120L else 240L)
                var nextSnap = captureGroundedSnapshot(includeAnnotatedImage = false, encodeImage = false)
                var nextFp = a11y?.captureLiveStateFingerprint(targetDisp).orEmpty()
                var nextFrame = vd?.currentFrameSignature().orEmpty()
                var moved = scrolled && didScrollMovePage(prevSnap, nextSnap, prevFp, nextFp, prevFrame, nextFrame)
                if (!moved && usedNative) {
                    val dragged = performControlledScrollDrag(dir, null, targetDisp)
                    if (dragged) {
                        if (vd != null) vd.requestImmediateFrame()
                        awaitUiChangeEvent(targetDisp, if (_zeroAnimationActive.value) 130L else 260L)
                        nextSnap = captureGroundedSnapshot(includeAnnotatedImage = false, encodeImage = false)
                        nextFp = a11y?.captureLiveStateFingerprint(targetDisp).orEmpty()
                        nextFrame = vd?.currentFrameSignature().orEmpty()
                        moved = didScrollMovePage(prevSnap, nextSnap, prevFp, nextFp, prevFrame, nextFrame)
                    }
                }
                if (!moved) {
                    hitEdge = true
                    break
                }
                scrolledCount++
                prevSnap = nextSnap
                prevFp = nextFp
                prevFrame = nextFrame
                if (collectFromSnap(nextSnap, scrolledCount + 1)) {
                    hitStop = true
                    break
                }
            }
        }
        val statusTag = when {
            hitStop -> "已命中终止词「$stopNeedle」停止"
            hitEdge -> "已滑至列表边缘停止"
            else -> "已完成 $scrolledCount 屏连续翻采"
        }
        val body = buildString {
            append("⚡ 批量滚动采集完成（共 ${scrolledCount + 1} 屏 · 去重捕获 ${seenLines.size} 条 · $statusTag）")
            if (pageDigests.isNotEmpty()) {
                append('\n').append(pageDigests.joinToString("\n").take(2_400))
            }
        }
        ai.sol.next.core.agent.GroundedActionResult(
            ok = true,
            summary = body,
            method = "grounded_scroll_collect",
            scrollState = if (hitEdge) "AT_EDGE" else if (scrolledCount > 0) "MOVED" else "",
        )
    }

    private suspend fun performSingleGroundedScroll(
        vd: SolVirtualDisplay?,
        a11y: SolOsAccessibilityService?,
        targetDisp: Int,
        dir: String,
        id: Int?,
    ): Pair<Boolean, Boolean> {
        val isGame = vd != null && isGameOnVirtualDisplay(vd)
        if (!isGame) {
            if (a11y?.performGroundedScrollOnDisplay(targetDisp, dir, id) == true) {
                return true to true
            }
            // Shell ACTION_SCROLL_FORWARD has no axis and can open a side panel.
            // Fall through to a directional gesture when the tree has no matching axis.
        }
        if (vd != null) awaitDisplay0TypingPauseIfLegacyVd(vd.displayId)
        return performControlledScrollDrag(dir, id, targetDisp) to false
    }

    /**
     * Zero-Overshoot Container-Aware & IME-Safe Controlled Scroll Drag (`holdMs = 0, moveMs = 290, settleMs = 90`):
     * Stays strictly inside the targeted scrollable container (sidebars, bottom sheets, carousels) AND
     * strictly above any visible soft keyboard, holding stationary for 90ms before UP so VelocityTracker
     * measures 0.0 px/s release velocity — zero multi-page overshoot, zero modal dismissal, zero keyboard swipes!
     */
    private suspend fun performControlledScrollDrag(
        dir: String,
        targetContainerId: Int? = null,
        targetDisp: Int = activeVirtualDisplay()?.displayId ?: activeLocalBgDisplayId(),
    ): Boolean {
        val containerBounds = targetContainerId?.let { cid ->
            clickOrigin?.takeIf { it.display == targetDisp }?.elements?.get(cid)?.bounds?.takeIf { it.isValid }?.let {
                intArrayOf(it.left, it.top, it.right, it.bottom)
            }
        }
        val imeVisible = SolOsAccessibilityService.isImeVisibleForDisplay(targetDisp)
        val imeTopNorm = SolOsAccessibilityService.imeTopNormForDisplay(targetDisp)
        val seg = GroundedClickSafety.computeScrollDragSegment(
            direction = dir,
            containerBoundsNorm = containerBounds,
            imeVisible = imeVisible,
            imeTopNorm = imeTopNorm,
        )
        val x1 = seg[0]
        val y1 = seg[1]
        val x2 = seg[2]
        val y2 = seg[3]
        val vd = activeVirtualDisplay()
        if (vd != null) {
            val ok = vd.injectDragNorm(x1 = x1, y1 = y1, x2 = x2, y2 = y2, holdMs = 0L, moveMs = 230L, settleMs = 65L)
            refreshTopPackageAsync(vd)
            return ok
        }
        if (requiresBoundDisplay) return false
        val a11y = awaitAccessibilityReady(350L)
        if (a11y != null) {
            val out = a11y.performDragNorm(x1, y1, x2, y2, holdMs = 0L, moveMs = 230L, settleMs = 65L, displayId = activeLocalBgDisplayId())
            return !out.contains("失败") && !out.contains("取消")
        }
        val out = swipe(x1, y1, x2, y2, 260L)
        return !out.contains("失败") && !out.contains("取消") && !out.startsWith("OS 驱动未连接")
    }

    /**
     * Detects genuine list movement vs `AT_EDGE` reliably across RecyclerView, Jetpack Compose LazyColumn, and WebView:
     *  1. Checks `SolUiStateDiff` (added/removed items, 2+ shifted items, state/hash changes)
     *  2. Checks single-card / duplicate-button bounds shift (`>= 22` norm units) for tall LazyColumn cards
     *  3. Checks live content+position fingerprint (`captureLiveStateFingerprint`)
     *  4. On WebView / sparse / Shell-only screens, checks 64-bit frame `dHash` Hamming distance `>= 2`
     *     (while ignoring 1-bit cursor/animation noise on rich native RecyclerViews at true edge!).
     */
    private fun didScrollMovePage(
        beforeSnap: ai.sol.next.core.agent.UiSnapshot?,
        afterSnap: ai.sol.next.core.agent.UiSnapshot?,
        beforeFp: String,
        afterFp: String,
        beforeFrame: String,
        afterFrame: String,
    ): Boolean {
        if (beforeFp.isNotEmpty() && afterFp.isNotEmpty() && beforeFp != afterFp) return true
        if (beforeSnap != null && afterSnap != null) {
            if (ai.sol.next.core.agent.SolUiStateDiff.compute(beforeSnap, afterSnap).changed) return true
            if (hasSingleOrDuplicateItemBoundsShift(beforeSnap.elements, afterSnap.elements)) return true
            val isWebOrSparse = beforeSnap.isSparseOrVisual || afterSnap.isSparseOrVisual || beforeSnap.nativeElementCount < 4
            if (isWebOrSparse && beforeFrame.isNotEmpty() && afterFrame.isNotEmpty()) {
                val dist = ai.sol.next.core.graph.SolActionContractVerifier.dHashHammingDistance(beforeFrame, afterFrame)
                return if (dist >= 0) dist >= 2 else beforeFrame != afterFrame
            }
            return false
        }
        if (beforeFrame.isNotEmpty() && afterFrame.isNotEmpty()) {
            val dist = ai.sol.next.core.graph.SolActionContractVerifier.dHashHammingDistance(beforeFrame, afterFrame)
            return if (dist >= 0) dist >= 2 else beforeFrame != afterFrame
        }
        return beforeFp.isEmpty() && beforeSnap == null
    }

    private fun hasSingleOrDuplicateItemBoundsShift(
        before: List<ai.sol.next.core.agent.UiElement>,
        after: List<ai.sol.next.core.agent.UiElement>,
    ): Boolean {
        if (before.isEmpty() || after.isEmpty()) return false
        for (cur in after) {
            if (cur.scrollable) continue
            val key = cur.label.ifBlank { cur.resourceId }
            if (key.isBlank()) continue
            val candidates = before.filter { !it.scrollable && (it.label.ifBlank { it.resourceId }) == key && it.role == cur.role }
            if (candidates.size == 1) {
                val prev = candidates[0]
                if (kotlin.math.abs(cur.bounds.centerY - prev.bounds.centerY) >= 22 ||
                    kotlin.math.abs(cur.bounds.centerX - prev.bounds.centerX) >= 22
                ) {
                    return true
                }
            }
        }
        return false
    }

    override suspend fun groundedNavigate(action: String): ai.sol.next.core.agent.GroundedActionResult =
        withContext(Dispatchers.IO) {
            slotBeforeActionGate?.invoke()
            if (requiresBoundDisplay && activeVirtualDisplay() == null) {
                return@withContext ai.sol.next.core.agent.GroundedActionResult(
                    ok = false,
                    summary = "当前独立虚拟屏未就绪或已断开",
                    method = "slot_vd_unavailable",
                )
            }
            val clean = action.trim().lowercase()
            kotlin.coroutines.coroutineContext[CliDisplayScope]?.let { cli ->
                if (clean != "back") return@withContext rejectedCliInput()
                invalidateTreeCache(clearSom = true)
                return@withContext cliInput(cli, activeVirtualDisplay(), id = null, back = true)
            }
            if (clean == "wait") {
                val targetDisp = activeVirtualDisplay()?.displayId ?: activeLocalBgDisplayId()
                if (isFastGameCanvasActive()) {
                    delay(900L)
                } else {
                    awaitUiChangeEvent(targetDisp, 650L)
                }
                return@withContext ai.sol.next.core.agent.GroundedActionResult(
                    ok = true,
                    summary = "✓ 已等待界面稳定",
                    method = "wait",
                )
            }
            val out = globalAction(clean)
            val vd = activeVirtualDisplay()
            if (clean == "back" && out == CliBackTransition.UNCERTAIN) {
                return@withContext ai.sol.next.core.agent.GroundedActionResult(
                    ok = false, summary = out, method = "back_uncertain",
                )
            }
            val ok = !out.contains("失败") && !out.startsWith("执行失败") && !out.startsWith("OS 驱动未连接")
            if (ok) recordActionDispatched(vd)
            // `globalAction("back")` already waits for UI transition / frame settle on VirtualDisplay —
            // skip the duplicate 220ms `awaitUiChangeEvent` stall!
            if (clean != "back") {
                val targetDisp = vd?.displayId ?: activeLocalBgDisplayId()
                awaitUiChangeEvent(targetDisp, if (_zeroAnimationActive.value) 75L else 130L)
            }
            ai.sol.next.core.agent.GroundedActionResult(
                ok = ok,
                summary = out,
                method = clean,
            )
        }

    override suspend fun phoneCallDial(
        number: String,
        simId: String?,
        goal: String,
        questions: List<String>,
        constraints: String,
        context: String,
    ): String {
        val calls = callRuntimeProvider() ?: return "AI 电话模块未初始化"
        val task = goal.trim().takeIf { it.isNotEmpty() }?.let {
            ai.sol.next.calls.CallTaskBrief(
                goal = it,
                questions = questions,
                context = context,
                constraints = constraints,
            )
        }
        return calls.dial(number = number, simId = simId, taskBrief = task)
    }

    override suspend fun phoneCallAnswer(callId: String): String {
        val calls = callRuntimeProvider() ?: return "AI 电话模块未初始化"
        return calls.answerWithAi(callId.takeIf { it.isNotBlank() })
    }

    override suspend fun phoneCallHangup(callId: String): String {
        val calls = callRuntimeProvider() ?: return "AI 电话模块未初始化"
        return calls.hangup(callId.takeIf { it.isNotBlank() })
    }

    override suspend fun phoneCallTakeover(): String {
        val calls = callRuntimeProvider() ?: return "AI 电话模块未初始化"
        return calls.takeover()
    }

    private fun clickSearchSubmitButtonPureA11y(
        vd: SolVirtualDisplay?,
        a11y: SolOsAccessibilityService?,
        targetDisp: Int,
    ): Boolean {
        if (a11y?.performPureClickTextCandidatesOnDisplay(targetDisp, SEARCH_SUBMIT_LABELS) != null) return true
        if (vd != null) {
            for (lbl in SEARCH_SUBMIT_LABELS) {
                if (vd.performNodeAction(lbl, SolShellUiTree.ACTION_CLICK) == 1) return true
            }
        }
        return false
    }

    private suspend fun clickSearchSubmitButton(
        vd: SolVirtualDisplay?,
        a11y: SolOsAccessibilityService?,
        targetDisp: Int,
    ): Boolean {
        if (clickSearchSubmitButtonPureA11y(vd, a11y, targetDisp)) return true
        if (vd != null && a11y != null) {
            for (lbl in SEARCH_SUBMIT_LABELS) {
                val px = a11y.findTextCenterPxOnDisplay(targetDisp, lbl)
                if (px != null && vd.injectTapPx(px.first, px.second)) return true
            }
        }
        return a11y?.performClickTextCandidates(SEARCH_SUBMIT_LABELS, displayId = targetDisp) != null
    }

    private fun refreshTopPackageAsync(vd: SolVirtualDisplay) {
        executeSafely(topPkgExecutor) {
            runCatching {
                val top = vd.topPackage()
                if (top.isNotBlank()) {
                    if (top != app.packageName) lastVirtualTopPkg = top
                    onVirtualStateChanged(true, top)
                    if (!isIsolatedPoolSlot) {
                        SolDualMindTelemetry.global.setBackgroundDisplayActive(true, top)
                    }
                }
            }
        }
    }

    companion object {
        internal val SEARCH_SUBMIT_LABELS = listOf(
            "搜索", "搜一下", "查询", "查找", "开始搜索", "搜索商品", "查票", "查酒店", "Search", "前往", "Go",
        )
        private val VOLATILE_DIGITS_RE = Regex("""\d+\s*[s秒]?""")

        internal fun normalizeVolatileDigits(raw: String): String =
            VOLATILE_DIGITS_RE.replace(raw.trim(), "").replace(Regex("\\s+"), "")

        internal fun isTransientSystemDialogPkg(pkg: String): Boolean {
            val low = pkg.trim().lowercase()
            return low == "android" ||
                low == "com.android.systemui" ||
                low.contains("permissioncontroller") ||
                low.contains("packageinstaller") ||
                low.contains("safecenter") ||
                low.contains("securitycenter") ||
                low.contains("lbe.security")
        }
        private const val TAG = "SolDualDisplayDriver"

        // Process-wide shared Zero-Animation lease & game-veto state so isolated Multi-Screen Pool slots
        // NEVER overwrite active zero-anim scales or drop game vetoes from sibling displays!
        private val sharedZeroAnimationActive = MutableStateFlow(false)
        private val zeroAnimMutex = Mutex()
        private val taskZeroAnimDepth = AtomicInteger(0)
        private val legacyZeroAnimAcquires = AtomicInteger(0)
        private val activeZeroAnimOwners = ConcurrentHashMap.newKeySet<String>()
        private val activeGameZeroAnimVetoes = ConcurrentHashMap.newKeySet<String>()
        private val desiredDisplayGameVeto = ConcurrentHashMap<Int, Boolean>()
        private val displayGameVetoDirty = AtomicBoolean(false)
        private val displayGameVetoWorkerRunning = AtomicBoolean(false)
        @Volatile
        private var currentZeroAnimMode: ZeroAnimScaleMode = ZeroAnimScaleMode.RESTORED
        private val zeroAnimTokenSeq = AtomicLong(0L)
        @Volatile
        private var cachedOriginalAnimScales: Triple<String, String, String>? = null
        @Volatile
        private var pendingCoalescedRestoreJob: Job? = null
        private val zeroAnimTransitionSeq = AtomicLong(0L)
        private val BOUNDS_REGEX = Regex("""\[(\d+),(\d+)\]\[(\d+),(\d+)\]""")
        private val LOADING_SKELETON_REGEX = Regex(
            """^(?:加载中|正在加载|请稍候|请稍等|拼命加载中|努力加载中|loading|please wait)[.。…]*$""",
            RegexOption.IGNORE_CASE,
        )

        private val BUSINESS_APP_UI_CUE_REGEX = Regex(
            "(首页|推荐|关注|粉丝|购物车|订单|消息|通讯录|发现|搜索|评论|点赞|分享|收藏|我的|支付|账单|外卖|打车|导航|设置|客服|店铺|销量|商品|热搜|视频|直播)",
        )

        /**
         * Returns true ONLY when the snapshot explicitly displays loading/skeleton labels (e.g. `加载中`,
         * `Loading`, `请稍候`) — never on steady-state 0-A11y/WebView/canvas screens!
         */
        internal fun hasExplicitLoadingSkeletonLabels(snap: ai.sol.next.core.agent.UiSnapshot?): Boolean {
            if (snap == null || snap.isGameOrCanvas || snap.focusedInput != null) return false
            val labels = snap.elements.map { it.displayName.trim() }.filter { it.isNotEmpty() }
            return labels.isNotEmpty() && labels.size <= 3 && labels.all { LOADING_SKELETON_REGEX.matches(it) }
        }

        /**
         * Detects transient cold-start / loading-spinner frames (non-game screens with <= 3 elements or
         * exclusively loading labels) so we perform one bounded event-driven settle wait instead of
         * burning an entire 2-second LLM turn on an empty loading indicator.
         */
        internal fun isTransientLoadingSnapshot(snap: ai.sol.next.core.agent.UiSnapshot?): Boolean {
            if (snap == null || snap.isGameOrCanvas) return false
            if (snap.focusedInput != null) return false
            if (snap.elements.isEmpty()) return true
            val labels = snap.elements.map { it.displayName.trim() }.filter { it.isNotEmpty() }
            if (labels.isEmpty()) return snap.elements.size <= 3
            return labels.size <= 3 && labels.all { LOADING_SKELETON_REGEX.matches(it) }
        }

        internal data class SemanticDeepLink(
            val primaryAction: String,
            val uri: String? = null,
            val fallbackAction: String? = null,
            val fallbackUri: String? = null,
        )

        internal val SUPPORTED_SEMANTIC_KINDS: Set<String> = setOf(
            "settings",
            "about",
            "device",
            "battery",
            "wifi",
            "bluetooth",
            "storage",
            "display",
            "sound",
            "apps",
            "notifications",
            "alarm",
            "timer",
            "calendar",
            "contact",
            "contacts",
            "dial",
            "sms",
            "url",
            "camera",
        )

        private val REFLEX_POPUP_DISMISS_TERMS = listOf(
            "While using the app", "Allow", "仅在使用中允许", "始终允许", "允许",
            "Got it", "知道了", "我知道了", "Skip", "跳过", "Not now",
            "以后再说", "稍后再说", "暂不更新", "暂不升级", "暂不开通", "暂不开启",
        )

        private val BILINGUAL_UI_SYNONYMS: List<List<String>> = listOf(
            listOf("关于手机", "关于本机", "关于设备", "About emulated device", "About phone", "About device"),
            listOf("显示", "显示与亮度", "Display"),
            listOf("深色主题", "深色模式", "暗色模式", "Dark theme", "Dark mode"),
            listOf("电池", "Battery"),
            listOf("网络", "网络和互联网", "WLAN", "Wi-Fi", "Network & internet", "Internet"),
            listOf("蓝牙", "已连接的设备", "Bluetooth", "Connected devices"),
            listOf("存储", "存储空间", "Storage"),
            listOf("声音", "声音与振动", "Sound & vibration", "Sound"),
            listOf("应用", "应用管理", "Apps"),
            listOf("通知", "Notifications"),
            listOf("系统", "System"),
            listOf("时钟", "Clock"),
            listOf("闹钟", "Alarm", "Alarms"),
            listOf("计时器", "Timer"),
            listOf("保存", "完成", "Save", "Done"),
            listOf("确定", "好的", "OK", "Confirm"),
            listOf("取消", "Cancel"),
            listOf("添加", "新建", "Add", "Create", "New"),
            listOf("搜索", "搜索设置", "Search Settings", "Search"),
            listOf("返回", "Back", "Navigate up"),
            listOf("设置", "Settings"),
        )

        private val EXACT_ONLY_BILINGUAL_TERMS: Set<String> = setOf(
            "保存", "完成", "确定", "取消", "添加", "搜索", "返回", "显示", "应用", "系统", "设置",
            "save", "done", "ok", "confirm", "cancel", "add", "create", "new", "search", "back", "display", "apps", "system", "settings",
        )

        internal fun expandBilingualUiQueries(raw: String): List<String> {
            val clean = raw.trim()
            if (clean.isEmpty() || clean.startsWith("#") || clean.startsWith("[")) return listOf(clean)
            val out = LinkedHashSet<String>()
            out += clean
            for (group in BILINGUAL_UI_SYNONYMS) {
                val matched = group.any { term ->
                    if (term.lowercase() in EXACT_ONLY_BILINGUAL_TERMS) {
                        term.equals(clean, ignoreCase = true)
                    } else {
                        term.equals(clean, ignoreCase = true) || (term.length >= 2 && clean.contains(term, ignoreCase = true))
                    }
                }
                if (matched) {
                    out.addAll(group)
                }
            }
            return out.toList()
        }

        private val TIME_HH_MM_REGEX = Regex("""(\d{1,2})\s*[:：点时]\s*(半|一刻|三刻|\d{1,2})?""")
        private val DURATION_UNIT_REGEX = Regex("""(\d+)\s*(小时|时|h|hr|分钟|分|m|min|秒|s|sec)?""", RegexOption.IGNORE_CASE)

        internal fun buildSemanticExtras(kind: String, target: String, silentBackground: Boolean = false): Bundle? {
            val k = kind.trim().lowercase()
            val t = target.trim()
            if (t.isEmpty()) return null
            val b = Bundle()
            when (k) {
                "alarm" -> {
                    val m = TIME_HH_MM_REGEX.find(t)
                    if (m != null) {
                        var h = (m.groupValues[1].toIntOrNull() ?: 8).coerceIn(0, 23)
                        val min = when (val minTok = m.groupValues[2]) {
                            "半" -> 30
                            "一刻" -> 15
                            "三刻" -> 45
                            else -> (minTok.toIntOrNull() ?: 0).coerceIn(0, 59)
                        }
                        val lower = t.lowercase()
                        if ((lower.contains("pm") || lower.contains("下午") || lower.contains("晚上")) && h in 1..11) {
                            h += 12
                        }
                        b.putInt(AlarmClock.EXTRA_HOUR, h)
                        b.putInt(AlarmClock.EXTRA_MINUTES, min)
                        b.putBoolean(AlarmClock.EXTRA_SKIP_UI, silentBackground)
                        val parts = t.split('|', '｜').map(String::trim).filter(String::isNotEmpty)
                        val label = if (parts.size >= 2) {
                            parts.drop(1).joinToString(" ")
                        } else {
                            t.replace(m.value, "")
                                .replace(Regex("""(am|pm|早上|上午|下午|晚上|每天|备注|标签|[:：|｜])""", RegexOption.IGNORE_CASE), "")
                                .trim()
                        }
                        if (label.isNotEmpty()) b.putString(AlarmClock.EXTRA_MESSAGE, label)
                    }
                }
                "timer" -> {
                    val parts = t.split('|', '｜').map(String::trim).filter(String::isNotEmpty)
                    val durPart = parts.firstOrNull().orEmpty()
                    var totalSec = 0
                    for (m in DURATION_UNIT_REGEX.findAll(durPart)) {
                        val v = m.groupValues[1].toIntOrNull() ?: continue
                        val u = m.groupValues[2].lowercase()
                        totalSec += when {
                            u in setOf("小时", "时", "h", "hr") -> v * 3600
                            u in setOf("分钟", "分", "m", "min") -> v * 60
                            else -> v
                        }
                    }
                    if (totalSec > 0) {
                        b.putInt(AlarmClock.EXTRA_LENGTH, totalSec.coerceIn(1, 86_400))
                        b.putBoolean(AlarmClock.EXTRA_SKIP_UI, silentBackground)
                        val label = parts.drop(1).joinToString(" ").trim()
                        if (label.isNotEmpty()) b.putString(AlarmClock.EXTRA_MESSAGE, label)
                    }
                }
                "calendar" -> {
                    val parts = t.split('|', '｜').map(String::trim).filter(String::isNotEmpty)
                    parts.firstOrNull()?.let { b.putString(CalendarContract.Events.TITLE, it) }
                }
                "contact", "contacts" -> {
                    b.putString("__sol_mime_type__", ContactsContract.RawContacts.CONTENT_TYPE)
                    val parts = t.split('|', '｜').map(String::trim).filter(String::isNotEmpty)
                    parts.getOrNull(0)?.let { b.putString(ContactsContract.Intents.Insert.NAME, it) }
                    parts.getOrNull(1)?.let { b.putString(ContactsContract.Intents.Insert.PHONE, sanitizePhoneAddress(it)) }
                }
                "sms" -> {
                    val parts = t.split('|', '｜').map(String::trim).filter(String::isNotEmpty)
                    if (parts.size >= 2) b.putString("sms_body", parts.drop(1).joinToString(" "))
                }
            }
            return if (b.isEmpty) null else b
        }

        private val MAIN_DIRECT_FALLBACK_KINDS: Set<String> = setOf(
            "about",
            "device",
            "storage",
            "display",
            "sound",
            "apps",
            "notifications",
            "calendar",
            "contact",
            "contacts",
            "sms",
        )

        internal fun resolveSemanticDeepLink(kind: String, target: String = ""): SemanticDeepLink? {
            val k = kind.trim().lowercase()
            val t = target.trim()
            return when (k) {
                "settings" -> SemanticDeepLink(Settings.ACTION_SETTINGS)
                "about", "device", "device_info" -> SemanticDeepLink(Settings.ACTION_DEVICE_INFO_SETTINGS, fallbackAction = Settings.ACTION_SETTINGS)
                "battery" -> SemanticDeepLink(Intent.ACTION_POWER_USAGE_SUMMARY, fallbackAction = Settings.ACTION_BATTERY_SAVER_SETTINGS)
                "wifi" -> SemanticDeepLink(Settings.ACTION_WIFI_SETTINGS)
                "bluetooth" -> SemanticDeepLink(Settings.ACTION_BLUETOOTH_SETTINGS)
                "storage" -> SemanticDeepLink(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
                "display" -> SemanticDeepLink(Settings.ACTION_DISPLAY_SETTINGS)
                "sound" -> SemanticDeepLink(Settings.ACTION_SOUND_SETTINGS)
                "apps" -> SemanticDeepLink(Settings.ACTION_APPLICATION_SETTINGS)
                "notifications" -> {
                    val wantsListener = t.contains("listener", ignoreCase = true) || t.contains("监听") || t.contains("权限")
                    if (wantsListener) {
                        SemanticDeepLink(
                            primaryAction = Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
                            fallbackAction = Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                        )
                    } else {
                        SemanticDeepLink(
                            primaryAction = Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                            fallbackAction = Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
                        )
                    }
                }
                "alarm" -> if (t.isNotEmpty()) {
                    SemanticDeepLink(
                        primaryAction = AlarmClock.ACTION_SET_ALARM,
                        fallbackAction = AlarmClock.ACTION_SHOW_ALARMS,
                    )
                } else {
                    SemanticDeepLink(
                        primaryAction = AlarmClock.ACTION_SHOW_ALARMS,
                        fallbackAction = AlarmClock.ACTION_SET_ALARM,
                    )
                }
                "timer" -> if (t.isNotEmpty()) {
                    SemanticDeepLink(
                        primaryAction = AlarmClock.ACTION_SET_TIMER,
                        fallbackAction = AlarmClock.ACTION_SHOW_TIMERS,
                    )
                } else {
                    SemanticDeepLink(
                        primaryAction = AlarmClock.ACTION_SHOW_TIMERS,
                        fallbackAction = AlarmClock.ACTION_SET_TIMER,
                    )
                }
                "calendar" -> if (t.isNotEmpty()) {
                    SemanticDeepLink(
                        primaryAction = Intent.ACTION_INSERT,
                        uri = "content://com.android.calendar/events",
                        fallbackAction = Intent.ACTION_VIEW,
                        fallbackUri = "content://com.android.calendar/time",
                    )
                } else {
                    SemanticDeepLink(
                        primaryAction = Intent.ACTION_VIEW,
                        uri = "content://com.android.calendar/time",
                        fallbackAction = Intent.ACTION_INSERT,
                        fallbackUri = "content://com.android.calendar/events",
                    )
                }
                "contact", "contacts" -> SemanticDeepLink(
                    primaryAction = ContactsContract.Intents.Insert.ACTION,
                    uri = null,
                    fallbackAction = Intent.ACTION_VIEW,
                    fallbackUri = "content://${ContactsContract.AUTHORITY}/contacts",
                )
                "dial" -> {
                    val num = sanitizePhoneAddress(t)
                    SemanticDeepLink(Intent.ACTION_DIAL, uri = "tel:$num")
                }
                "sms" -> {
                    val num = sanitizePhoneAddress(t.substringBefore('|').substringBefore('｜'))
                    SemanticDeepLink(Intent.ACTION_SENDTO, uri = "smsto:$num")
                }
                "url" -> {
                    val url = when {
                        t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true) -> t
                        t.isNotEmpty() -> "https://$t"
                        else -> "https://www.google.com"
                    }
                    SemanticDeepLink(Intent.ACTION_VIEW, uri = url)
                }
                "camera" -> SemanticDeepLink(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
                else -> null
            }
        }

        internal fun hasMeaningfulUiTree(a11yDump: String?): Boolean {
            if (a11yDump.isNullOrBlank()) return false
            return a11yDump.lineSequence().count { it.isNotBlank() } > 1
        }

        private fun sanitizePhoneAddress(raw: String): String =
            raw.filter { it.isDigit() || it in "+#*,-" }

        private fun parseNodeElements(xml: String): List<Element> {
            val trimmed = xml.trim()
            if (trimmed.isEmpty()) return emptyList()
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                isExpandEntityReferences = false
            }
            val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(trimmed)))
            val nodes = doc.getElementsByTagName("node")
            val result = ArrayList<Element>(nodes.length)
            for (i in 0 until nodes.length) {
                val item = nodes.item(i)
                if (item is Element) result += item
            }
            return result
        }

        internal fun parseUiXmlToSummary(
            xml: String,
            width: Int,
            height: Int,
            displayId: Int,
            topPkg: String,
        ): String {
            if (xml.isBlank()) return ""
            val lines = mutableListOf<String>()
            lines += "mode=background_virtual_display display=$displayId foreground=$topPkg screen=${width}x${height}"
            runCatching {
                for (el in parseNodeElements(xml)) {
                    if (lines.size >= 46) break
                    val isPwd = el.getAttribute("password") == "true"
                    if (isPwd) continue
                    val text = el.getAttribute("text").orEmpty().trim()
                    val desc = el.getAttribute("content-desc").orEmpty().trim()
                    val label = text.ifEmpty { desc }
                    val bounds = el.getAttribute("bounds").orEmpty()
                    if (label.isNotEmpty() && bounds.isNotEmpty()) {
                        val center = parseBoundsCenterNorm(bounds, width, height)
                        if (center != null) {
                            val clickable = el.getAttribute("clickable") == "true"
                            val clazz = el.getAttribute("class").orEmpty()
                            val tag = when {
                                clazz.contains("EditText", ignoreCase = true) -> "INPUT"
                                clickable -> "CLICK"
                                else -> "TXT"
                            }
                            lines += "[$tag] \"${label.take(40)}\" @(${center.first},${center.second})"
                        }
                    }
                }
            }
            return if (lines.size > 1) lines.joinToString("\n") else ""
        }

        internal fun findTextCenterInXml(
            xml: String,
            query: String,
            width: Int,
            height: Int,
        ): Pair<Int, Int>? {
            if (xml.isBlank() || query.isBlank()) return null
            var bestScore = -1
            var bestCenter: Pair<Int, Int>? = null
            runCatching {
                for (el in parseNodeElements(xml)) {
                    val isPwd = el.getAttribute("password") == "true"
                    if (isPwd) continue
                    val text = el.getAttribute("text").orEmpty().trim()
                    val desc = el.getAttribute("content-desc").orEmpty().trim()
                    val score = when {
                        text.equals(query, ignoreCase = true) || desc.equals(query, ignoreCase = true) -> 100
                        text.contains(query, ignoreCase = true) || desc.contains(query, ignoreCase = true) -> 70
                        else -> -1
                    }
                    if (score > 0) {
                        val clickableBoost = if (el.getAttribute("clickable") == "true") 15 else 0
                        val center = parseBoundsCenterNorm(
                            el.getAttribute("bounds").orEmpty(),
                            width,
                            height,
                        )
                        if (center != null && score + clickableBoost > bestScore) {
                            bestScore = score + clickableBoost
                            bestCenter = center
                        }
                    }
                }
            }
            return bestCenter
        }

        internal fun parseBoundsCenterNorm(bounds: String, width: Int, height: Int): Pair<Int, Int>? {
            val m = BOUNDS_REGEX.find(bounds) ?: return null
            val left = m.groupValues[1].toIntOrNull() ?: return null
            val top = m.groupValues[2].toIntOrNull() ?: return null
            val right = m.groupValues[3].toIntOrNull() ?: return null
            val bottom = m.groupValues[4].toIntOrNull() ?: return null
            if (right <= left || bottom <= top || width <= 0 || height <= 0) return null
            val cx = (((left + right) / 2f) / width * 999f).roundToInt().coerceIn(0, 999)
            val cy = (((top + bottom) / 2f) / height * 999f).roundToInt().coerceIn(0, 999)
            return cx to cy
        }

        internal const val LEGACY_TYPING_YIELD_SLICE_MS = 120L
        internal const val LEGACY_TYPING_ACTIVE_WINDOW_MS = 850L
        internal const val LEGACY_TYPING_YIELD_MAX_MS = 2_200L

        /**
         * Pure scheduling helper for Android <= 13 IME-aware active-typing yield.
         * Returns the next yield slice in milliseconds (`0L` = dispatch immediately without waiting).
         */
        internal fun computeLegacyTypingYieldMs(
            sdkInt: Int,
            targetDisplayId: Int,
            imeVisibleOnDisplay0: Boolean,
            thirdPartyOnDisplay0: Boolean,
            msSinceLastTyping: Long,
            elapsedYieldMs: Long,
        ): Long {
            if (sdkInt > android.os.Build.VERSION_CODES.TIRAMISU) return 0L
            if (targetDisplayId <= Display.DEFAULT_DISPLAY) return 0L
            if (!imeVisibleOnDisplay0 || !thirdPartyOnDisplay0) return 0L
            if (elapsedYieldMs >= LEGACY_TYPING_YIELD_MAX_MS) return 0L
            if (msSinceLastTyping > LEGACY_TYPING_ACTIVE_WINDOW_MS) return 0L
            return minOf(LEGACY_TYPING_YIELD_SLICE_MS, LEGACY_TYPING_YIELD_MAX_MS - elapsedYieldMs)
        }

        /**
         * Upgraded Android <= 13 Full-App IME Shield Yield:
         * Protects Display 0's open soft keyboard across **ALL** apps (3rd-party apps like WeChat/Douyin/Notes
         * AND Sol Next's own chat/floating composer!) whenever the user is actively typing (`<= 1200ms`),
         * without ever delaying Android 14+ or idle screens when the keyboard is closed.
         */
        internal fun computeAndroid13ImeShieldYieldMs(
            sdkInt: Int,
            targetDisplayId: Int,
            imeVisibleOnDisplay0: Boolean,
            msSinceLastTyping: Long,
            elapsedYieldMs: Long,
        ): Long {
            if (sdkInt > android.os.Build.VERSION_CODES.TIRAMISU) return 0L
            if (targetDisplayId <= Display.DEFAULT_DISPLAY) return 0L
            if (!imeVisibleOnDisplay0) return 0L
            if (elapsedYieldMs >= LEGACY_TYPING_YIELD_MAX_MS) return 0L
            if (msSinceLastTyping > 1_200L) return 0L
            return minOf(LEGACY_TYPING_YIELD_SLICE_MS, LEGACY_TYPING_YIELD_MAX_MS - elapsedYieldMs)
        }

        internal val SAFE_PACKAGE_REGEX = Regex("^[A-Za-z0-9_.]+$")
        private val ZERO_WIDTH_CHARS_REGEX = Regex("[\u200B\u200C\u200D\uFEFF\u2060\u00A0]")
        private const val VD_GAME_KEEPALIVE_TOKEN = "vd_active_game"
        private const val MAX_RESPAWNS_PER_MIN = 3
        private const val ZERO_ANIM_PREFS_NAME = "sol_zero_anim_state_v1"

        /**
         * Pure JVM-testable zero-animation global Game-Veto policy resolver:
         * - Whenever `activeGameVetoCount > 0`, `animator_duration_scale` is NEVER zeroed!
         * - Single-screen/idle game (`activeUiLeaseCount == 0`) -> `RESTORED` (exact saved scales untouched!).
         * - Parallel multi-screen (Screen 1 = Game, Screen 2 = UI task) -> `GAME_SAFE_TRANSITION_ONLY`
         *   (zeros ONLY window/transition scale while keeping exact original `animator_duration_scale`!).
         * - Non-game UI task (`activeGameVetoCount == 0`, `activeUiLeaseCount > 0`) -> `FULL_ZERO`.
         */
        internal fun resolveDesiredZeroAnimMode(
            turboEnabled: Boolean,
            activeUiLeaseCount: Int,
            activeGameVetoCount: Int,
            allowHybridTransitionOnlyDuringParallelGame: Boolean = true,
        ): ZeroAnimScaleMode = when {
            !turboEnabled || activeUiLeaseCount <= 0 -> ZeroAnimScaleMode.RESTORED
            activeGameVetoCount > 0 ->
                if (allowHybridTransitionOnlyDuringParallelGame) ZeroAnimScaleMode.GAME_SAFE_TRANSITION_ONLY
                else ZeroAnimScaleMode.RESTORED
            else -> ZeroAnimScaleMode.FULL_ZERO
        }
        private const val KEY_ZERO_ANIM_APPLIED_BY_SOL = "applied_by_sol"
        private const val KEY_ORIG_WIN = "orig_win"
        private const val KEY_ORIG_TRANS = "orig_trans"
        private const val KEY_ORIG_ANIM = "orig_anim"
        private const val ZERO_ANIM_RESTORE_COALESCE_MS = 350L
        private val SHELL_METACHAR_REGEX = Regex("""[;&|`$><\r\n\\]""")
        private val SAFE_ARG_REGEX = Regex("^[A-Za-z0-9_./:-]+$")
        private val SAFE_DUMPSYS_SERVICES = setOf(
            "battery", "activity", "window", "display", "meminfo", "cpuinfo",
            "wifi", "connectivity", "power", "audio", "notification", "package", "surfaceflinger",
        )

        /**
         * Strict read-only shell allowlist for `sys_action(op="shell")`.
         * Rejects any metacharacters, redirection, piping, subshells, or destructive/mutating commands.
         */
        internal fun isSafeReadOnlyShellCommand(raw: String): Boolean {
            val cmd = raw.trim()
            if (cmd.isEmpty() || cmd.length > 160 || SHELL_METACHAR_REGEX.containsMatchIn(cmd)) return false
            val tokens = cmd.split(Regex("""\s+""")).filter(String::isNotBlank)
            if (tokens.isEmpty() || tokens.size > 6) return false
            if (!tokens.all { SAFE_ARG_REGEX.matches(it) }) return false
            return when (tokens[0].lowercase()) {
                "getprop" -> tokens.size <= 2
                "dumpsys" -> tokens.size in 2..3 && tokens[1].lowercase() in SAFE_DUMPSYS_SERVICES
                "settings" -> tokens.size == 4 &&
                    tokens[1].equals("get", ignoreCase = true) &&
                    tokens[2].lowercase() in setOf("system", "secure", "global")
                "pm" -> (tokens.size in 3..4 && tokens[1].equals("list", true) && tokens[2].equals("packages", true)) ||
                    (tokens.size == 3 && tokens[1].equals("path", true) && SAFE_PACKAGE_REGEX.matches(tokens[2]))
                "wm" -> tokens.size == 2 && tokens[1].lowercase() in setOf("size", "density")
                "date", "uptime", "uname", "id", "df" -> tokens.size <= 2
                else -> false
            }
        }
    }
}
