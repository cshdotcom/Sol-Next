/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import ai.sol.next.core.agent.GameFrameWindow

import ai.sol.next.core.graph.MultiTouchTrack
import ai.sol.next.core.graph.RealtimePlayParams
import ai.sol.next.kernel.SolNativeKernel
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.vision.OcrBox
import ai.sol.next.vision.SolVisionEngine
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Universal Multi-Genre 60Hz Real-Time Game Engine (`realtime_play`).
 *
 * Supports ALL real-time mobile game genres on BOTH Background Virtual Display (`60Hz` zero-hop
 * `ImageReader -> commitTouchFrameNorm`) AND Foreground Accessibility Fallback:
 *  - `fps`: Rust v4.00 `UnifiedNerve` optical-flow + Nyquist X/Y yaw/pitch calibration + strafe/aim/fire/reload.
 *  - `moba_arpg`: 60Hz dual-thumb + 3rd-finger concurrent controller (left thumb steers virtual joystick
 *    toward salient enemy clusters while actively dodging red/orange telegraph hazard rings & retreating on
 *    low HP; right thumb executes adaptive `basic_attack` + `skill1..3` + `dash/flash` + `heal` combos).
 *  - `arcade_runner`: 60Hz 3-lane obstacle contrast + motion-energy detector -> instant swipe left/right/jump/slide
 *    (portrait runners) or steering + drift/nitro boost taps (landscape racers).
 *  - `tap_rhythm`: 60Hz multi-zone onset detector -> low-latency concurrent multi-finger tap/hold.
 *  - `auto`: inspects package name, OCR HUD cues, and aspect ratio to select the best controller automatically.
 */
object SolVisualServoEngine {
    private const val TAG = "SolUnifiedNerve"
    private const val MAX_RHYTHM_POINTERS = 5
    private const val MULTI_TOUCH_STATE_DOWN = 0
    private const val MULTI_TOUCH_STATE_UP = 2
    private const val MENU_TAP_POINTER_ID = 7

    enum class GameGenre(val wireName: String) {
        FPS("fps"),
        MOBA_ARPG("moba_arpg"),
        ARCADE_RUNNER("arcade_runner"),
        TAP_RHYTHM("tap_rhythm"),
    }

    data class Config(
        val app: String = "",
        val menuPath: String = RealtimePlayParams.DEFAULT_MENU_PATH,
        val autoRetry: Boolean = true,
        val durationMs: Long = 160_000L,
        val fireMode: String = "double_tap_hold", // double_tap_hold | tap_button | track_only
        val cueMode: String = "auto",             // auto | contrast | warm | green
        val fireX: Int = -1,
        val fireY: Int = -1,
        val reloadX: Int = -1,
        val reloadY: Int = -1,
        val switchWeaponX: Int = -1,
        val switchWeaponY: Int = -1,
        val preferAutoWeapon: Boolean = true,
        val strafe: Boolean = true,
        val stopOnText: String = RealtimePlayParams.DEFAULT_STOP_ON_TEXT,
        val genre: String = "auto",               // auto | fps | moba_arpg | arcade_runner | tap_rhythm
        val skillCoords: String = "",             // optional "x1,y1;x2,y2;..."
        val isSessionActive: () -> Boolean = { true },
        val isTargetWindow: () -> Boolean = { true },
    )

    data class HudSnapshot(
        val rawText: String = "",
        val health: Float? = null,
        val remaining: Int? = null,
        val ammoCur: Int? = null,
        val ammoMax: Int? = null,
        val clips: Int? = null,
        val bossHealth: Float? = null,
        val weaponHint: String = "",
        val matchedStopKeyword: String? = null,
        val respawning: Boolean = false,
        val noWeapon: Boolean = false,
        val pauseMenu: Boolean = false,
        val resumeX: Int = -1,
        val resumeY: Int = -1,
        val nextDialogueX: Int = -1,
        val nextDialogueY: Int = -1,
        val retryX: Int = -1,
        val retryY: Int = -1,
        val hasCombatHud: Boolean = false,
        val hasMobaHud: Boolean = false,
        val hasRunnerHud: Boolean = false,
        val hasRhythmHud: Boolean = false,
    )

    private data class YawCalibration(
        val yawSign: Float,
        val pitchSign: Float,
        val sensitivity: Float,
        val pitchSens: Float = 2.2f,
    )

    private fun calCacheKey(pkgKey: String, isLandscape: Boolean): String =
        "$pkgKey:${if (isLandscape) "L" else "P"}"

    private fun viewportShifted(
        a: SolNativeKernel.ViewportRect,
        b: SolNativeKernel.ViewportRect,
    ): Boolean = abs(a.left - b.left) > 30f ||
        abs(a.top - b.top) > 30f ||
        abs(a.right - b.right) > 30f ||
        abs(a.bottom - b.bottom) > 30f

    private fun buildNerveCfg21(
        vp: SolNativeKernel.ViewportRect,
        layout: ControlLayout,
        useDedicatedFireBtn: Boolean,
        cueCode: Int,
        cachedCal: YawCalibration?,
    ): FloatArray = floatArrayOf(
        vp.left, vp.top, vp.right, vp.bottom,
        layout.joyX.toFloat(), layout.joyY.toFloat(), layout.joyRx, layout.joyRy,
        layout.aimMinX.toFloat(), layout.aimMaxX.toFloat(),
        layout.aimMinY.toFloat(), layout.aimMaxY.toFloat(),
        layout.jumpX.toFloat(), layout.jumpY.toFloat(),
        if (useDedicatedFireBtn) layout.fireBtnX.toFloat() else -1f,
        if (useDedicatedFireBtn) layout.fireBtnY.toFloat() else -1f,
        cueCode.toFloat(),
        cachedCal?.yawSign ?: 0f,
        cachedCal?.sensitivity ?: 0f,
        cachedCal?.pitchSign ?: 0f,
        cachedCal?.pitchSens ?: 0f,
    )

    /**
     * Maps upright `0..999` touch coordinates into commit `0..999` space for [SolVirtualDisplay]:
     * - When `rotatesWithContent == false` and the display's active input surface uses unrotated
     *   physical buffer orientation, projects via [SolDisplayGeometry.mapUprightPointToBuffer].
     * - When `rotatesWithContent == false` and a sideways rotation (`rotation == 1 || 3`) delivers
     *   an upright letterboxed frame inside a portrait buffer while `InputDispatcher` uses landscape
     *   `inputWidth × inputHeight`, un-letterboxes [activeViewport] (from `detectActiveViewport(bmp)`,
     *   or analytical centered aspect-fit fallback) cleanly into `0..999` BEFORE scaling!
     */
    internal fun mapUprightNormToCommitNorm(
        xNorm: Float,
        yNorm: Float,
        rotatesWithContent: Boolean,
        geometry: SolDisplayGeometry,
        inputWidth: Int,
        inputHeight: Int,
        activeViewport: SolNativeKernel.ViewportRect? = null,
    ): Pair<Float, Float> {
        if (!xNorm.isFinite() || !yNorm.isFinite() || xNorm < 0f || yNorm < 0f) {
            return xNorm to yNorm
        }
        val rot = geometry.normalizedRotation
        if (rotatesWithContent || rot == 0) {
            return xNorm.coerceIn(0f, 999f) to yNorm.coerceIn(0f, 999f)
        }
        val isSideways = rot == 1 || rot == 3
        val inputMatchesBuffer = isSideways &&
            geometry.bufferWidth != geometry.bufferHeight &&
            (inputWidth > inputHeight) == (geometry.bufferWidth > geometry.bufferHeight)
        val needsBufferProjection = inputMatchesBuffer || (rot == 2 && !rotatesWithContent)
        if (needsBufferProjection) {
            val ux = (xNorm.coerceIn(0f, 999f) / 999f) * (geometry.width - 1).coerceAtLeast(1)
            val uy = (yNorm.coerceIn(0f, 999f) / 999f) * (geometry.height - 1).coerceAtLeast(1)
            val (bx, by) = geometry.mapUprightPointToBuffer(ux, uy)
            val bwSpan = (geometry.bufferWidth - 1).coerceAtLeast(1).toFloat()
            val bhSpan = (geometry.bufferHeight - 1).coerceAtLeast(1).toFloat()
            return ((bx / bwSpan) * 999f).coerceIn(0f, 999f) to ((by / bhSpan) * 999f).coerceIn(0f, 999f)
        }
        val isLetterboxedSideways = isSideways &&
            geometry.bufferWidth != geometry.bufferHeight &&
            inputWidth > 0 && inputHeight > 0 &&
            (inputWidth > inputHeight) != (geometry.bufferWidth > geometry.bufferHeight)
        if (isLetterboxedSideways) {
            val vp = activeViewport?.takeIf { it.width >= 100f && it.height >= 100f }
                ?: run {
                    val bufW = geometry.bufferWidth.coerceAtLeast(1).toFloat()
                    val bufH = geometry.bufferHeight.coerceAtLeast(1).toFloat()
                    val inW = inputWidth.toFloat()
                    val inH = inputHeight.toFloat()
                    val scale = minOf(bufW / inW, bufH / inH)
                    val fitW = inW * scale
                    val fitH = inH * scale
                    val leftNorm = (((bufW - fitW) * 0.5f) / bufW) * 999f
                    val topNorm = (((bufH - fitH) * 0.5f) / bufH) * 999f
                    SolNativeKernel.ViewportRect(
                        left = leftNorm,
                        top = topNorm,
                        right = leftNorm + (fitW / bufW) * 999f,
                        bottom = topNorm + (fitH / bufH) * 999f,
                    )
                }
            val unboxedX = (((xNorm - vp.left) / vp.width) * 999f).coerceIn(0f, 999f)
            val unboxedY = (((yNorm - vp.top) / vp.height) * 999f).coerceIn(0f, 999f)
            return unboxedX to unboxedY
        }
        return xNorm.coerceIn(0f, 999f) to yNorm.coerceIn(0f, 999f)
    }

    /**
     * Strictly monotonic `seq`-ordered touch commit gate:
     *  - Drops out-of-order / stale frames (`seq <= lastCommittedSeq`) across listener & watchdog threads.
     *  - Guarantees zero late commits after `closeAndRelease()` teardown.
     *  - Caches display geometry & active viewport off `URGENT_DISPLAY` to project `rotatesWithContent == false` coords with zero IPC.
     */
    private class ServoTouchCommitGate(
        private val vd: SolVirtualDisplay,
        private val lease: ServoInputEpoch.Lease,
        initialActiveVp: SolNativeKernel.ViewportRect? = null,
    ) {
        private val commitLock = Any()
        private val seqCounter = AtomicLong(0L)
        @Volatile
        private var lastCommittedSeq = 0L
        @Volatile
        private var closed = false
        private var hasActiveContacts = false
        @Volatile
        private var cachedGeometry: SolDisplayGeometry = vd.geometry
        @Volatile
        private var cachedInputW: Int = vd.viewportFlow.value?.inputWidth ?: vd.width
        @Volatile
        private var cachedInputH: Int = vd.viewportFlow.value?.inputHeight ?: vd.height
        @Volatile
        private var cachedActiveVp: SolNativeKernel.ViewportRect? = initialActiveVp
        private val rotatesWithContent: Boolean = vd.rotatesWithContent

        fun nextSeq(): Long = seqCounter.incrementAndGet()

        fun refreshGeometry(activeVp: SolNativeKernel.ViewportRect? = cachedActiveVp) {
            runCatching {
                val g = vd.geometry
                val vp = vd.viewportFlow.value
                cachedGeometry = g
                cachedInputW = vp?.inputWidth ?: g.width
                cachedInputH = vp?.inputHeight ?: g.height
                if (activeVp != null) cachedActiveVp = activeVp
            }
        }

        fun commitOrdered(
            seq: Long,
            activeMask: Int,
            p0x: Float,
            p0y: Float,
            p1x: Float,
            p1y: Float,
            p2x: Float,
            p2y: Float,
        ): Boolean = synchronized(commitLock) {
            if (closed || seq <= lastCommittedSeq) return false
            lastCommittedSeq = seq
            if (activeMask != 0 && !frameStillUsable()) {
                releaseStalledContacts()
                return false
            }
            hasActiveContacts = activeMask != 0
            val g = cachedGeometry
            val inW = cachedInputW
            val inH = cachedInputH
            val avp = cachedActiveVp
            val m0 = if ((activeMask and 0b001) != 0) mapUprightNormToCommitNorm(p0x, p0y, rotatesWithContent, g, inW, inH, avp) else (p0x to p0y)
            val m1 = if ((activeMask and 0b010) != 0) mapUprightNormToCommitNorm(p1x, p1y, rotatesWithContent, g, inW, inH, avp) else (p1x to p1y)
            val m2 = if ((activeMask and 0b100) != 0) mapUprightNormToCommitNorm(p2x, p2y, rotatesWithContent, g, inW, inH, avp) else (p2x to p2y)
            lease.send { vd.commitTouchFrameNorm(
                activeMask = activeMask,
                p0x = m0.first,
                p0y = m0.second,
                p1x = m1.first,
                p1y = m1.second,
                p2x = m2.first,
                p2y = m2.second,
            ) }
        }

        /**
         * Strictly monotonic 5-pointer sub-pixel commit using [SolVirtualDisplay.commitMultiTouchFrameNorm].
         * Converts upright `0..999` coordinates through [mapUprightNormToCommitNorm] into `0f..1f` fractions.
         */
        fun commitMultiTouchOrdered(
            seq: Long,
            pointerIds: IntArray,
            normXs999: FloatArray,
            normYs999: FloatArray,
            states: IntArray,
            count: Int,
        ): Boolean = synchronized(commitLock) {
            if (closed || seq <= lastCommittedSeq) return false
            lastCommittedSeq = seq
            if (count > 0 && !frameStillUsable()) {
                releaseStalledContacts()
                return false
            }
            hasActiveContacts = count > 0
            val n = minOf(
                count.coerceIn(0, MAX_RHYTHM_POINTERS),
                pointerIds.size,
                normXs999.size,
                normYs999.size,
                states.size,
            )
            if (n == 0) {
                return lease.send { vd.commitMultiTouchFrameNorm(
                    pointerIds = IntArray(0),
                    normXs = FloatArray(0),
                    normYs = FloatArray(0),
                    states = IntArray(0),
                    count = 0,
                ) }
            }
            val g = cachedGeometry
            val inW = cachedInputW
            val inH = cachedInputH
            val avp = cachedActiveVp
            val fracXs = FloatArray(n)
            val fracYs = FloatArray(n)
            for (i in 0 until n) {
                val mapped = mapUprightNormToCommitNorm(normXs999[i], normYs999[i], rotatesWithContent, g, inW, inH, avp)
                fracXs[i] = (mapped.first / 999f).coerceIn(0f, 1f)
                fracYs[i] = (mapped.second / 999f).coerceIn(0f, 1f)
            }
            lease.send { vd.commitMultiTouchFrameNorm(
                pointerIds = pointerIds,
                normXs = fracXs,
                normYs = fracYs,
                states = states,
                count = n,
            ) }
        }

        private fun frameStillUsable(): Boolean =
            GameFrameWindow.mayContinue(vd.lastNonBlackFrameMs, SystemClock.uptimeMillis())

        private fun releaseStalledContacts() {
            if (hasActiveContacts) {
                hasActiveContacts = false
                lease.cancel()
            }
        }

        // Invoked by the watchdog even when no new frame callback arrives.
        fun releaseIfStalled() = synchronized(commitLock) {
            if (!closed && !frameStillUsable()) releaseStalledContacts()
        }

        fun closeAndRelease() = synchronized(commitLock) {
            closed = true
            lastCommittedSeq = Long.MAX_VALUE
            lease.cancel()
        }
    }

    private data class ControlLayout(
        val vp: SolNativeKernel.ViewportRect,
        val joyX: Int,
        val joyY: Int,
        val joyRx: Float,
        val joyRy: Float,
        val aimMinX: Int,
        val aimMaxX: Int,
        val aimMinY: Int,
        val aimMaxY: Int,
        var reloadX: Int,
        var reloadY: Int,
        var prevWeaponX: Int,
        var prevWeaponY: Int,
        var jumpX: Int,
        var jumpY: Int,
        val fireBtnX: Int,
        val fireBtnY: Int,
    )

    internal data class MobaLayout(
        val vp: SolNativeKernel.ViewportRect,
        var joyX: Float,
        var joyY: Float,
        val joyRx: Float,
        val joyRy: Float,
        var attackX: Float,
        var attackY: Float,
        val skills: MutableList<Pair<Float, Float>>,
        var dashX: Float,
        var dashY: Float,
        var healX: Float,
        var healY: Float,
    )

    private val verifiedCalCache = ConcurrentHashMap<String, YawCalibration>()

    private val HEALTH_REGEX = Regex("""Health[:\s]+(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    private val REMAINING_REGEX = Regex("""Remaining[:\s]+(\d+)""", RegexOption.IGNORE_CASE)
    private val AMMO_REGEX = Regex("""Ammo[:\s]+(\d+)\s*/\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val CLIPS_REGEX = Regex("""Clips[:\s]+(\d+)""", RegexOption.IGNORE_CASE)
    private val BOSS_HEALTH_REGEX = Regex("""Boss\s*Health[:\s]+(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    private val MOBA_HUD_REGEX = Regex("""技能|冷却|回城|治疗|恢复|普攻|攻击|大招|闪现|惩击|元素|冲刺|Skill|Attack|Ultimate|Recall|Heal""", RegexOption.IGNORE_CASE)
    private val RUNNER_HUD_REGEX = Regex("""分数|得分|米\b|km/h|氮气|漂移|加速|Score|Meters|Nitro|Boost|Drift|Lap""", RegexOption.IGNORE_CASE)
    private val RHYTHM_HUD_REGEX = Regex("""Combo|Perfect|Great|Miss|BPM|连击|判定""", RegexOption.IGNORE_CASE)

    /** Resolves active real-time game controller from explicit genre, package hint, OCR HUD cues, and viewport aspect. */
    internal fun detectGenre(
        requestedGenre: String,
        pkgName: String,
        vp: SolNativeKernel.ViewportRect,
        hud: HudSnapshot,
    ): GameGenre {
        when (requestedGenre.trim().lowercase()) {
            "fps", "shooter", "3d" -> return GameGenre.FPS
            "moba", "arpg", "moba_arpg", "action", "rpg" -> return GameGenre.MOBA_ARPG
            "runner", "arcade", "racing", "arcade_runner", "dodge" -> return GameGenre.ARCADE_RUNNER
            "rhythm", "tap", "tap_rhythm", "music" -> return GameGenre.TAP_RHYTHM
        }
        val pkg = pkgName.lowercase()
        when {
            pkg.contains("natural_revenge") || pkg.contains("pubgmhd") || pkg.contains("hyxd") ||
                pkg.contains("codm") || pkg.contains("cfmobile") || pkg.contains("standoff") -> return GameGenre.FPS
            pkg.contains("sgame") || pkg.contains("lolm") || pkg.contains("yuanshen") ||
                pkg.contains("genshin") || pkg.contains("zzz") || pkg.contains("nap") ||
                pkg.contains("naruto") || pkg.contains("dwrg") || pkg.contains("party") -> return GameGenre.MOBA_ARPG
            pkg.contains("subwaysurf") || pkg.contains("speedmobile") || pkg.contains("templerun") ||
                pkg.contains("kart") || pkg.contains("asphalt") || pkg.contains("runner") -> return GameGenre.ARCADE_RUNNER
            pkg.contains("phigros") || pkg.contains("cytus") || pkg.contains("deemo") ||
                pkg.contains("arcaea") || pkg.contains("piano") || pkg.contains("rhythm") -> return GameGenre.TAP_RHYTHM
        }
        return when {
            hud.hasCombatHud -> GameGenre.FPS
            hud.hasMobaHud -> GameGenre.MOBA_ARPG
            hud.hasRhythmHud -> GameGenre.TAP_RHYTHM
            hud.hasRunnerHud -> GameGenre.ARCADE_RUNNER
            vp.height > vp.width * 1.15f -> GameGenre.ARCADE_RUNNER
            else -> GameGenre.MOBA_ARPG
        }
    }

    internal fun parseCustomCoords(raw: String): List<Pair<Float, Float>> {
        if (raw.isBlank()) return emptyList()
        return raw.split(';', '；', '|').mapNotNull { token ->
            val parts = token.trim().split(',', '，', ':')
            val x = parts.getOrNull(0)?.trim()?.toFloatOrNull() ?: return@mapNotNull null
            val y = parts.getOrNull(1)?.trim()?.toFloatOrNull() ?: return@mapNotNull null
            x.coerceIn(0f, 999f) to y.coerceIn(0f, 999f)
        }
    }

    private fun mobaTarget(requested: String, observed: String): String {
        val app = requested.trim()
        if (app.isEmpty()) return observed.trim()
        if (app.equals(observed.trim(), ignoreCase = true)) return app
        val service = SolOsAccessibilityService.instance ?: return app
        return runCatching { SolOsAccessibilityService.resolveInstalledPackage(service, app)?.first }
            .getOrNull() ?: app
    }

    private fun hasMobaControls(vp: SolNativeKernel.ViewportRect, hud: HudSnapshot, boxes: List<OcrBox>): Boolean =
        !MobaTouchPlanner.blocked(hud) && boxes.any {
            MobaTouchPlanner.actionLabel(it.text, (it.xNorm - vp.left) / vp.width, (it.yNorm - vp.top) / vp.height)
        }

    suspend fun run(
        vd: SolVirtualDisplay,
        config: Config,
    ): String = runEngine(vd, config, null)

    internal suspend fun runTraining(vd: SolVirtualDisplay, config: Config): TrainingSessionGuard.Result {
        // All early returns (no display, no lease, stopped at entry, etc.) fail closed.
        var completed = false
        val report = runEngine(vd, config.copy(genre = "moba", autoRetry = false, menuPath = "")) {
            completed = it
        }
        return TrainingSessionGuard.Result(report, completed)
    }

    private suspend fun runEngine(
        vd: SolVirtualDisplay,
        config: Config,
        onTrainingEnd: ((Boolean) -> Unit)?,
    ): String = withContext(Dispatchers.Default) {
        val clampedDuration = config.durationMs.coerceIn(2_500L, 180_000L)
        val stopKeywords = config.stopOnText
            .split('|', ',', '，', ';', '；')
            .map { it.trim() }
            .filter { it.length >= 2 }
        val menuKeywords = config.menuPath
            .split('|', ',', '，', ';', '；')
            .map { it.trim() }
            .filter { it.length >= 2 }
        val startedAt = SystemClock.elapsedRealtime()
        val deadline = startedAt + clampedDuration

        val lease = vd.servoInput.start() ?: return@withContext "该屏幕已有操作正在进行。"
        try {
            if (!config.isSessionActive()) return@withContext "控制权已移交。"
            vd.setReflexMode(true)
            val training = onTrainingEnd != null
            if (!training) delay(60L)
            // 1. Acquire first live GPU viewport safely via pinned preview (fallback to owned full copy)
            var initialVp: SolNativeKernel.ViewportRect? = null
            var attempts = 0
            while (training || attempts++ < 25) {
                if (training) {
                    if (!lease.valid() || !config.isSessionActive() || vd.isSecureProtected)
                        return@withContext "控制权已移交或画面不可用，未派发触控。"
                    val pause = TrainingSessionGuard.probePauseMs(startedAt, deadline, SystemClock.elapsedRealtime())
                    if (pause == 0L) break
                    if (!GameFrameWindow.mayContinue(vd.lastNonBlackFrameMs, SystemClock.uptimeMillis())) {
                        delay(pause)
                        continue
                    }
                }
                val probeVp = vd.withPinnedLivePreview { preview ->
                    if (!preview.isRecycled && preview.width > 0 && preview.height > 0) {
                        SolNativeKernel.detectActiveViewport(preview)
                    } else {
                        null
                    }
                } ?: vd.latestFullBitmapCopy()?.let { full ->
                    try {
                        SolNativeKernel.detectActiveViewport(full)
                    } finally {
                        if (!full.isRecycled) full.recycle()
                    }
                }
                if (probeVp != null && probeVp.width >= 180f && probeVp.height >= 120f) {
                    initialVp = probeVp
                    break
                }
                if (training) delay(TrainingSessionGuard.probePauseMs(startedAt, deadline, SystemClock.elapsedRealtime()))
                else delay(120L)
            }
            var vp = initialVp
                ?: return@withContext "统一视动主神经未能获取后台屏画面，请确认目标应用已启动。"

            // The dedicated training path has no menus or genre selection. Its first
            // full OCR scan checks stop text, practice evidence and controls together.
            if (onTrainingEnd != null) {
                if (!lease.valid() || !config.isSessionActive() || !config.isTargetWindow() ||
                    vd.isSecureProtected || SystemClock.elapsedRealtime() >= deadline)
                    return@withContext "训练窗口已变化或时间已到，未派发触控。"
                return@withContext runMobaArpgServo(vd, lease, config, vp, stopKeywords, config.app,
                    startedAt, deadline, 0, onTrainingEnd)
            }

            // 2. End-to-End 1-Step Menu / Matchmaking / Intro-Dialogue Reflex (Chinese + English!)
            var initOcr = runHudAndButtonScan(vd, vp, stopKeywords, fullViewport = true)
            var menuClicks = 0
            val preCombatDeadline = minOf(deadline, SystemClock.elapsedRealtime() + 12_000L)
            // A generic "Continue", "Confirm" or "Play" is never a combat control.
            val originalTop = vd.topPackage().trim()
            val moba = detectGenre(config.genre, originalTop.ifBlank { config.app }, vp, initOcr.first) == GameGenre.MOBA_ARPG
            while (lease.valid() && !moba && !initOcr.first.hasCombatHud &&
                !initOcr.first.hasMobaHud &&
                !initOcr.first.hasRunnerHud &&
                !initOcr.first.hasRhythmHud &&
                initOcr.first.matchedStopKeyword == null &&
                SystemClock.elapsedRealtime() < preCombatDeadline
            ) {
                val tapTarget = pickMenuTarget(initOcr.second, menuKeywords, config.autoRetry)
                if (tapTarget != null) {
                    Log.i(TAG, "1-Step Menu Reflex -> tap '${tapTarget.text}' @(${tapTarget.xNorm},${tapTarget.yNorm})")
                    if (!lease.send { vd.injectTapNorm(tapTarget.xNorm, tapTarget.yNorm) }) break
                    menuClicks++
                    delay(460L)
                } else {
                    // No menu text left -> gameplay canvas is likely already live!
                    break
                }
                vd.withPinnedLivePreview { fresh ->
                    if (!fresh.isRecycled && fresh.width > 0 && fresh.height > 0) {
                        SolNativeKernel.detectActiveViewport(fresh)
                    } else {
                        null
                    }
                }?.let { vp = it }
                initOcr = runHudAndButtonScan(vd, vp, stopKeywords, fullViewport = true)
            }

            vd.withPinnedLivePreview { fresh ->
                if (!fresh.isRecycled && fresh.width > 0 && fresh.height > 0) {
                    SolNativeKernel.detectActiveViewport(fresh)
                } else {
                    null
                }
            }?.let { vp = it }
            val pkgKey = vd.topPackage().ifBlank { config.app.ifBlank { "default" } }
            val genre = detectGenre(config.genre, pkgKey, vp, initOcr.first)
            Log.i(TAG, "Realtime Game Engine selected genre=${genre.wireName} pkg=$pkgKey vp=${vp.width.toInt()}x${vp.height.toInt()}")

            if (initOcr.first.matchedStopKeyword != null) {
                return@withContext formatReport(
                    SystemClock.elapsedRealtime() - startedAt, 0, 0, 0, 0, 0, 0, 0, 0, menuClicks,
                    -1f, 0.44f, initOcr.first, initOcr.first, "STOP_TEXT_MATCHED:${initOcr.first.matchedStopKeyword}", genre,
                )
            }

            when (genre) {
                GameGenre.FPS -> runFpsServo(vd, lease, config, vp, pkgKey, initOcr, stopKeywords, startedAt, deadline, menuClicks)
                GameGenre.MOBA_ARPG -> runMobaArpgServo(vd, lease, config, vp, stopKeywords, mobaTarget(config.app, originalTop), startedAt, deadline, menuClicks, null)
                GameGenre.ARCADE_RUNNER -> runArcadeRunnerServo(vd, lease, config, vp, initOcr, stopKeywords, menuKeywords, startedAt, deadline, menuClicks)
                GameGenre.TAP_RHYTHM -> runTapRhythmServo(vd, lease, config, vp, initOcr, stopKeywords, menuKeywords, startedAt, deadline, menuClicks)
            }
        } finally {
            try {
                vd.setReflexFrameListener(null)
                vd.setReflexMode(false)
            } finally {
                lease.close()
            }
        }
    }

    // =========================================================================
    // CONTROLLER 1: 60Hz FPS / 3D Shooter (Rust UnifiedNerve + Nyquist Cal)
    // =========================================================================
    private suspend fun runFpsServo(
        vd: SolVirtualDisplay,
        lease: ServoInputEpoch.Lease,
        config: Config,
        vp: SolNativeKernel.ViewportRect,
        pkgKey: String,
        initOcr: Pair<HudSnapshot, List<OcrBox>>,
        stopKeywords: List<String>,
        startedAt: Long,
        deadline: Long,
        menuClicks: Int,
    ): String {
        val cueCode = when (config.cueMode.trim().lowercase()) {
            "contrast", "entity", "salient" -> 1
            "warm", "red" -> 2
            "green", "bio" -> 3
            else -> 0
        }
        val fireMode = config.fireMode.trim().lowercase().ifEmpty { "double_tap_hold" }
        var activeVp = vp
        var activeLandscape = vp.width >= vp.height
        var activeLayout = buildLayout(activeVp, config)
        refineButtonCoords(activeLayout, initOcr.second, config)
        val activeVpRef = AtomicReference(activeVp)
        val initialHud = initOcr.first
        val hudRef = AtomicReference(initialHud)
        val stopRequested = AtomicBoolean(false)
        val stopTextHit = AtomicReference<String?>(null)
        var hudMonitorJob: Job? = null
        var nerveHandle = 0L
        val nerveLock = Any()
        val touchGate = ServoTouchCommitGate(vd, lease, initialActiveVp = activeVp)

        var framesProcessed = 0
        var targetLocks = 0
        var coastFrames = 0
        var firingTicks = 0
        var stuckAvoids = 0
        var reloads = 0
        var weaponSwitches = 0
        var respawns = 0
        var stopReason = "BUDGET_COMPLETE"

        try {
            if (initialHud.respawning) {
                respawns++
                delay(2_400L)
            }
            if (config.preferAutoWeapon && fireMode != "track_only") {
                weaponSwitches += ensureBestAutoWeapon(vd, lease, activeLayout, stopKeywords, hudRef.get()) { u ->
                    hudRef.set(mergeHud(hudRef.get(), u))
                }
            }

            val cachedCal = verifiedCalCache[calCacheKey(pkgKey, activeLandscape)] ?: verifiedCalCache[pkgKey]
            val useDedicatedFireBtn = fireMode == "tap_button" && config.fireX in 0..999 && config.fireY in 0..999
            val cfg21 = buildNerveCfg21(activeVp, activeLayout, useDedicatedFireBtn, cueCode, cachedCal)
            nerveHandle = SolNativeKernel.createUnifiedNerve(cfg21)
            if (nerveHandle == 0L) {
                return "统一视动主神经初始化失败（native library unavailable）。"
            }

            var finalYawSign = cachedCal?.yawSign ?: -1f
            var finalPitchSign = cachedCal?.pitchSign ?: 1f
            var finalLiveSens = cachedCal?.sensitivity ?: 0.44f
            var finalPitchSens = cachedCal?.pitchSens ?: 2.2f
            var loggedCal = cachedCal != null

            coroutineScope {
                hudMonitorJob = launch(Dispatchers.IO) {
                    while (isActive && !stopRequested.get() && SystemClock.elapsedRealtime() < deadline) {
                        val curVp = activeVpRef.get()
                        touchGate.refreshGeometry(curVp)
                        val (scan, boxes) = runHudAndButtonScan(
                            vd,
                            curVp,
                            stopKeywords,
                            fullViewport = false,
                            highRecall = false,
                            maxSide = 720,
                        )
                        synchronized(nerveLock) {
                            refineButtonCoords(activeLayout, boxes, config)
                            if (nerveHandle != 0L) {
                                SolNativeKernel.updateUnifiedNerveButtons(
                                    nerveHandle,
                                    activeLayout.jumpX.toFloat(),
                                    activeLayout.jumpY.toFloat(),
                                )
                            }
                        }
                        hudRef.set(mergeHud(hudRef.get(), scan))
                        if (scan.matchedStopKeyword != null) {
                            stopTextHit.set(scan.matchedStopKeyword)
                            stopRequested.set(true)
                            break
                        }
                        delay(1_500L)
                    }
                }

                val out18 = FloatArray(18)
                var lastTickAt = SystemClock.elapsedRealtime()
                var lastFreshFrameAt = 0L
                var lastActionTapAt = 0L
                var lastRespawnSeen = false
                var continuousFireMs = 0L
                var emptyReloadStrikes = 0
                var autoWeaponUpgrades = 0
                var lastBmpLandscape: Boolean? = null
                var lastVpCheckAt = startedAt

                fun stepNerveInline(curBmp: Bitmap?, sameFrame: Boolean) {
                    val seq = touchGate.nextSeq()
                    synchronized(nerveLock) {
                        if (nerveHandle == 0L || stopRequested.get()) return
                        val tickStart = SystemClock.elapsedRealtime()
                        if (tickStart >= deadline) {
                            stopRequested.set(true)
                            return
                        }
                        val isFreshFrame = !sameFrame && curBmp != null && !curBmp.isRecycled

                        // Runtime portrait <-> landscape & letterbox auto-reconfiguration
                        if (isFreshFrame && curBmp != null) {
                            val bmpLandscape = curBmp.width > curBmp.height
                            val orientationFlipped = lastBmpLandscape != null && bmpLandscape != lastBmpLandscape
                            if (orientationFlipped || tickStart - lastVpCheckAt >= 3_000L) {
                                lastVpCheckAt = tickStart
                                val detectedVp = SolNativeKernel.detectActiveViewport(curBmp)
                                if (detectedVp.width >= 180f && detectedVp.height >= 120f) {
                                    val vpLandscape = detectedVp.width >= detectedVp.height
                                    val aspectChanged = orientationFlipped || vpLandscape != activeLandscape
                                    if (aspectChanged || viewportShifted(activeVp, detectedVp)) {
                                        activeVp = detectedVp
                                        activeLandscape = vpLandscape
                                        activeVpRef.set(detectedVp)
                                        activeLayout = buildLayout(detectedVp, config)
                                        touchGate.refreshGeometry(detectedVp)
                                        val nextCal = verifiedCalCache[calCacheKey(pkgKey, activeLandscape)]
                                        val updatedCfg = buildNerveCfg21(
                                            activeVp,
                                            activeLayout,
                                            useDedicatedFireBtn,
                                            cueCode,
                                            nextCal,
                                        )
                                        SolNativeKernel.updateUnifiedNerveLayout(
                                            handle = nerveHandle,
                                            cfg = updatedCfg,
                                            resetCalibration = aspectChanged && nextCal == null,
                                        )
                                        if (aspectChanged && nextCal == null) {
                                            loggedCal = false
                                        }
                                        Log.i(
                                            TAG,
                                            "FPS runtime layout reconfigured: landscape=$activeLandscape vp=${detectedVp.width.toInt()}x${detectedVp.height.toInt()}",
                                        )
                                    }
                                }
                            }
                            lastBmpLandscape = bmpLandscape
                        }

                        val dtMs = (tickStart - lastTickAt).coerceIn(8L, 60L)
                        lastTickAt = tickStart
                        val obsDtMs = if (isFreshFrame) {
                            val prevObsAt = lastFreshFrameAt
                            lastFreshFrameAt = tickStart
                            if (prevObsAt > 0L) (tickStart - prevObsAt).coerceIn(8L, 500L).toFloat() else dtMs.toFloat()
                        } else {
                            -1f
                        }
                        val hud = hudRef.get()

                        if (hud.respawning && !lastRespawnSeen) {
                            respawns++
                            lastRespawnSeen = true
                            continuousFireMs = 0L
                            autoWeaponUpgrades = 0
                        } else if (!hud.respawning && lastRespawnSeen) {
                            lastRespawnSeen = false
                        }

                        val inDialogueCutscene = hud.nextDialogueX in 0..999
                        var pulseX = -1f
                        var pulseY = -1f
                        if (tickStart - lastActionTapAt >= 680L) {
                            when {
                                hud.pauseMenu && hud.resumeX in 0..999 -> {
                                    pulseX = hud.resumeX.toFloat(); pulseY = hud.resumeY.toFloat(); lastActionTapAt = tickStart
                                }
                                config.autoRetry && hud.retryX in 0..999 -> {
                                    pulseX = hud.retryX.toFloat(); pulseY = hud.retryY.toFloat(); lastActionTapAt = tickStart + 500L
                                }
                                inDialogueCutscene -> {
                                    pulseX = hud.nextDialogueX.toFloat(); pulseY = hud.nextDialogueY.toFloat(); lastActionTapAt = tickStart
                                }
                                config.preferAutoWeapon && !hud.respawning && !hud.noWeapon && fireMode != "track_only" &&
                                    (hud.ammoMax ?: 30) in 1..8 && autoWeaponUpgrades < 2 -> {
                                    pulseX = activeLayout.prevWeaponX.toFloat(); pulseY = activeLayout.prevWeaponY.toFloat()
                                    weaponSwitches++
                                    autoWeaponUpgrades++
                                    lastActionTapAt = tickStart + 700L
                                }
                                !hud.respawning && !hud.noWeapon && fireMode != "track_only" && hud.ammoCur == 0 -> {
                                    if (hud.clips == 0 || emptyReloadStrikes >= 2) {
                                        pulseX = activeLayout.prevWeaponX.toFloat(); pulseY = activeLayout.prevWeaponY.toFloat()
                                        weaponSwitches++
                                        emptyReloadStrikes = 0
                                    } else {
                                        pulseX = activeLayout.reloadX.toFloat(); pulseY = activeLayout.reloadY.toFloat()
                                        reloads++
                                        emptyReloadStrikes++
                                    }
                                    continuousFireMs = 0L
                                    lastActionTapAt = tickStart + 550L
                                }
                                !hud.respawning && !hud.noWeapon && fireMode != "track_only" && continuousFireMs >= 5_800L -> {
                                    pulseX = activeLayout.reloadX.toFloat(); pulseY = activeLayout.reloadY.toFloat()
                                    reloads++
                                    continuousFireMs = 0L
                                    lastActionTapAt = tickStart + 700L
                                }
                            }
                            if ((hud.ammoCur ?: 1) > 0) emptyReloadStrikes = 0
                        }

                        var flags = if (inDialogueCutscene) 0 else SolNativeKernel.NERVE_FLAG_COMBAT_READY
                        if (config.strafe) flags = flags or SolNativeKernel.NERVE_FLAG_STRAFE
                        if (fireMode != "track_only") flags = flags or SolNativeKernel.NERVE_FLAG_FIRE_ENABLED
                        if (useDedicatedFireBtn) flags = flags or SolNativeKernel.NERVE_FLAG_DEDICATED_FIRE_BTN
                        if (hud.respawning) flags = flags or SolNativeKernel.NERVE_FLAG_RESPAWNING
                        if (hud.noWeapon) flags = flags or SolNativeKernel.NERVE_FLAG_NO_WEAPON
                        if ((hud.ammoMax ?: 30) in 1..10) flags = flags or SolNativeKernel.NERVE_FLAG_SEMI_AUTO
                        if (hud.bossHealth != null) flags = flags or SolNativeKernel.NERVE_FLAG_BOSS_ACTIVE

                        val ok = SolNativeKernel.stepUnifiedNerve(
                            handle = nerveHandle,
                            bitmap = curBmp,
                            sameFrame = !isFreshFrame,
                            dtMs = dtMs.toFloat(),
                            hudFlags = flags,
                            extPulseX = pulseX,
                            extPulseY = pulseY,
                            out16 = out18,
                            obsDtMs = obsDtMs,
                        )
                        if (!ok) return

                        touchGate.commitOrdered(
                            seq = seq,
                            activeMask = out18[0].roundToInt(),
                            p0x = out18[1],
                            p0y = out18[2],
                            p1x = out18[3],
                            p1y = out18[4],
                            p2x = out18[5],
                            p2y = out18[6],
                        )

                        if (isFreshFrame) framesProcessed++
                        val isCal = out18[7] >= 0.5f
                        finalYawSign = out18[8]
                        finalLiveSens = out18[9]
                        finalPitchSign = out18[16]
                        val stepPitchSens = out18[17]
                        if (stepPitchSens.isFinite() && stepPitchSens > 0.1f) {
                            finalPitchSens = stepPitchSens
                        }
                        if (isCal && !loggedCal) {
                            loggedCal = true
                            val cal = YawCalibration(finalYawSign, finalPitchSign, finalLiveSens, finalPitchSens)
                            verifiedCalCache[calCacheKey(pkgKey, activeLandscape)] = cal
                            verifiedCalCache[pkgKey] = cal
                        }
                        if (out18[10] >= 0.99f) targetLocks++
                        else if (out18[10] >= 0.45f) coastFrames++
                        if (out18[11] >= 0.5f) {
                            firingTicks++
                            continuousFireMs += dtMs
                        }
                        if (out18[15] >= 0.5f) stuckAvoids++
                    }
                }

                vd.setReflexFrameListener { freshBmp -> stepNerveInline(freshBmp, sameFrame = false) }
                try {
                    while (lease.valid() && currentCoroutineContext().isActive && !stopRequested.get() && SystemClock.elapsedRealtime() < deadline) {
                        delay(16L)
                        touchGate.releaseIfStalled()
                        val sinceLastTick = synchronized(nerveLock) { SystemClock.elapsedRealtime() - lastTickAt }
                        if (sinceLastTick >= 18L) {
                            stepNerveInline(null, sameFrame = true)
                        }
                    }
                } finally {
                    vd.setReflexFrameListener(null)
                    stopRequested.set(true)
                    hudMonitorJob?.cancel()
                }
            }

            stopTextHit.get()?.let { hit -> stopReason = "STOP_TEXT_MATCHED:$hit" }
            val finalScan = runHudAndButtonScan(vd, activeVpRef.get(), stopKeywords, fullViewport = true).first
            hudRef.set(mergeHud(hudRef.get(), finalScan))
            if (finalScan.matchedStopKeyword != null && stopReason == "BUDGET_COMPLETE") {
                stopReason = "STOP_TEXT_MATCHED:${finalScan.matchedStopKeyword}"
            }
        } catch (t: Throwable) {
            Log.w(TAG, "FPS UnifiedNerve ended with ${t.javaClass.simpleName}: ${t.message}")
            stopReason = "ERROR:${t.javaClass.simpleName}"
        } finally {
            vd.setReflexFrameListener(null)
            stopRequested.set(true)
            hudMonitorJob?.cancel()
            touchGate.closeAndRelease()
            synchronized(nerveLock) {
                if (nerveHandle != 0L) {
                    SolNativeKernel.destroyUnifiedNerve(nerveHandle)
                    nerveHandle = 0L
                }
            }
        }

        val finalCal = verifiedCalCache[calCacheKey(pkgKey, activeLandscape)] ?: verifiedCalCache[pkgKey]
        return formatReport(
            elapsedMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L),
            frames = framesProcessed,
            locks = targetLocks,
            coasts = coastFrames,
            firingTicks = firingTicks,
            stuckAvoids = stuckAvoids,
            reloads = reloads,
            switches = weaponSwitches,
            respawns = respawns,
            menuClicks = menuClicks,
            yawSign = finalCal?.yawSign ?: -1f,
            liveSens = finalCal?.sensitivity ?: 0.44f,
            startHud = initialHud,
            endHud = hudRef.get(),
            stopReason = stopReason,
            genre = GameGenre.FPS,
        )
    }

    // =========================================================================
    // CONTROLLER 2: 60Hz MOBA / ARPG Dual-Thumb + 3rd-Finger Skill & Dodge Engine
    // (王者荣耀 / 英雄联盟手游 / 原神 / 绝区零 / 任意摇杆+技能动作游戏)
    // =========================================================================
    private suspend fun runMobaArpgServo(
        vd: SolVirtualDisplay,
        lease: ServoInputEpoch.Lease,
        config: Config,
        vp: SolNativeKernel.ViewportRect,
        stopKeywords: List<String>,
        expectedPackage: String,
        startedAt: Long,
        deadline: Long,
        menuClicks: Int,
        onTrainingEnd: ((Boolean) -> Unit)?,
    ): String {
        if (expectedPackage.isBlank() || !expectedPackage.equals(vd.topPackage().trim(), true)) {
            return "目标应用尚未在虚拟屏前台，未派发触控。"
        }
        val lock = Any()
        val touchGate = ServoTouchCommitGate(vd, lease, initialActiveVp = vp)
        val stopRequested = AtomicBoolean(false)
        var activeVp = vp
        var layout = buildMobaLayout(vp, config, emptyList())
        val mayAttack = config.fireMode != "track_only"
        val servoJob = currentCoroutineContext()[Job]
        var plan = MobaTouchPlanner(layout, config.strafe, mayAttack)
        val targetRefiner = MobaTargetRefiner()
        var receivedFrames = 0
        var confirmedScans = 0
        var rejectedCommits = 0
        var successfulCommits = 0
        var firstCommitMs = -1L
        var lastCommitAt = -1L
        var lastCallbackAt = -1L
        var stallCancels = 0
        var calibrated = false
        var hudAt = -1L
        var checkedAt = -1L
        var lastVpCheckAt = -1L
        var lastSize = 0L
        var framesProcessed = 0
        var targetLocks = 0
        var aimCancels = 0
        var skillCasts = 0
        var hazardDodges = 0
        var healsTriggered = 0
        var stopReason = "BUDGET_COMPLETE"
        val prevLuma = FloatArray(18 * 10) { -1f }

        // All contact transitions and cancellations share this lock. An ordinary UP
        // here would accidentally fire a pending release-to-cast skill.
        fun cancelGesture(forceRelease: Boolean = false) {
            if (forceRelease || plan.touching) lease.cancel()
            plan.cancel()
        }
        fun cancelTouches(forceRelease: Boolean = false) {
            cancelGesture(forceRelease)
            targetRefiner.reset()
            prevLuma.fill(-1f)
        }
        fun cancelStalled(now: Long): Boolean {
            if (!TrainingSessionGuard.stalledContact(plan.touching, lastCallbackAt, now)) return false
            stallCancels++
            cancelTouches()
            return true
        }
        fun stop(reason: String) {
            if (stopRequested.compareAndSet(false, true)) stopReason = reason
            cancelTouches(forceRelease = true)
        }
        fun allowed(now: Long): Boolean {
            if (onTrainingEnd != null && lastCommitAt < 0L && now - startedAt >= 4_000L) {
                stop(if (confirmedScans == 0) "NO_CONFIRMED_HUD" else "NO_INITIAL_INPUT")
                return false
            }
            if (onTrainingEnd != null && TrainingSessionGuard.lostControlStream(lastCommitAt, now)) {
                stop("CONTROL_STREAM_LOST")
                return false
            }
            if (!lease.valid()) {
                stop("CONTROL_LOST")
                return false
            }
            if (servoJob?.isActive == false || !config.isSessionActive()) {
                stop("SESSION_ENDED")
                return false
            }
            val current = vd.cachedTopPackage()
            if (!expectedPackage.equals(current, true)) stop("TARGET_CHANGED")
            return !stopRequested.get() && MobaTouchPlanner.permitted(expectedPackage, current, hudAt, checkedAt, now)
        }

        try {
            coroutineScope {
                // Keep Binder queries and OCR off the frame callback. Expire both
                // independently, including when either worker stalls.
                val topJob = launch(Dispatchers.IO) {
                    while (isActive && lease.valid() && !stopRequested.get()) {
                        val sampled = SystemClock.elapsedRealtime()
                        val fresh = vd.topPackage().trim()
                        val targetWindow = config.isTargetWindow()
                        synchronized(lock) {
                            if (!targetWindow || !config.isSessionActive()) stop("WINDOW_CHANGED")
                            if (!expectedPackage.equals(fresh, true)) stop("TARGET_CHANGED")
                            else checkedAt = sampled
                        }
                        delay(90L)
                    }
                }
                val hudJob = launch(Dispatchers.IO) {
                    var pixels = IntArray(0)
                    while (isActive && lease.valid() && !stopRequested.get()) {
                        val current = synchronized(lock) { activeVp }
                        val sampled = SystemClock.elapsedRealtime()
                        val budget = TrainingSessionGuard.scanBudgetMs(deadline, sampled)
                        if (budget == 0L) break
                        val fullCheck = onTrainingEnd != null && synchronized(lock) { hudAt < 0L }
                        var icons: MobaHudGeometry.Layout? = null
                        suspend fun scan() = runHudAndButtonScan(
                            vd, current, stopKeywords, fullViewport = true, maxSide = 960,
                            fullCheck = fullCheck,
                        ) { bmp ->
                            // Retain no image. Inspect the same owned frame as the pause/menu check.
                            val w = minOf(800, bmp.width)
                            val h = (bmp.height.toFloat() * w / bmp.width).roundToInt()
                            if (w > h && h > 0) {
                                val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
                                try {
                                    if (pixels.size != w * h) pixels = IntArray(w * h)
                                    scaled.getPixels(pixels, 0, w, 0, 0, w, h)
                                    icons = MobaHudGeometry.detect(pixels, w, h)
                                } finally {
                                    if (scaled !== bmp) scaled.recycle()
                                }
                            }
                        }
                        val (hud, boxes) = if (onTrainingEnd == null) scan() else
                            withTimeoutOrNull(budget) { scan() } ?: (HudSnapshot() to emptyList<OcrBox>())
                        currentCoroutineContext().ensureActive()
                        val geometry = icons?.takeIf { found ->
                            (found.skills + found.attack + found.joystick).all {
                                it.x in current.left..current.right && it.y in current.top..current.bottom
                            }
                        }
                        val actionLabel = hasMobaControls(current, hud, boxes)
                        val controls = if (onTrainingEnd != null)
                            TrainingSessionGuard.allowsControls(hud, actionLabel, geometry != null)
                        else actionLabel || MobaTouchPlanner.allowsIconLayout(hud, geometry != null)
                        synchronized(lock) {
                            if (stopRequested.get() || current !== activeVp) return@synchronized
                            when {
                                hud.matchedStopKeyword != null -> stop("STOP_TEXT_MATCHED:" + hud.matchedStopKeyword)
                                hud.pauseMenu -> stop("PAUSED")
                                onTrainingEnd != null && MobaTouchPlanner.blocked(hud) -> stop("TRAINING_INTERRUPTED")
                                !controls || SystemClock.elapsedRealtime() - sampled > TrainingSessionGuard.HUD_VALID_MS -> {
                                    hudAt = -1L
                                    cancelTouches()
                                }
                                else -> {
                                    confirmedScans++
                                    if (!calibrated && geometry != null && !plan.touching &&
                                        config.skillCoords.isBlank() && config.fireX !in 0..999 && config.fireY !in 0..999) {
                                        layout.joyX = geometry.joystick.x
                                        layout.joyY = geometry.joystick.y
                                        layout.attackX = geometry.attack.x
                                        layout.attackY = geometry.attack.y
                                        layout.skills.clear()
                                        geometry.skills.mapTo(layout.skills) { it.x to it.y }
                                        calibrated = true
                                    }
                                    refineMobaLayout(layout, boxes, config)
                                    hudAt = sampled
                                }
                            }
                        }
                        delay(260L)
                    }
                }
                vd.setReflexFrameListener { bmp ->
                    synchronized(lock) {
                        val now = SystemClock.elapsedRealtime()
                        if (stopRequested.get()) return@synchronized
                        receivedFrames++
                        if (now >= deadline) {
                            stop("BUDGET_COMPLETE")
                            return@synchronized
                        }
                        val stalled = cancelStalled(now)
                        lastCallbackAt = now
                        if (stalled) return@synchronized
                        if (bmp.isRecycled || bmp.width < 32 || bmp.height < 32) {
                            cancelTouches()
                            return@synchronized
                        }
                        val size = (bmp.width.toLong() shl 32) or bmp.height.toLong()
                        if (lastSize != size || now - lastVpCheckAt >= 1000L) {
                            val fresh = SolNativeKernel.detectActiveViewport(bmp)
                            if (fresh.width < 180f || fresh.height < 120f) {
                                hudAt = -1L
                                cancelTouches()
                                return@synchronized
                            }
                            if (lastSize != 0L && lastSize != size || viewportShifted(activeVp, fresh)) {
                                cancelTouches()
                                hudAt = -1L
                                activeVp = fresh
                                layout = buildMobaLayout(fresh, config, emptyList())
                                calibrated = false
                                plan = MobaTouchPlanner(layout, config.strafe, mayAttack)
                            }
                            lastSize = size
                            lastVpCheckAt = now
                        }
                        if (!allowed(now)) {
                            if (plan.touching) cancelTouches()
                            return@synchronized
                        }
                        val obs = SolNativeKernel.analyzeMobaServoFrame(bmp, activeVp, prevLuma)?.let {
                            targetRefiner.forControl(bmp, activeVp, it, now)
                        }
                        val aspect = (bmp.width * activeVp.width) / (bmp.height * activeVp.height)
                        if (obs == null) {
                            cancelTouches()
                            return@synchronized
                        }
                        if (!plan.stepVisible(now, obs, aspect, targetRefiner.generation, targetRefiner.reliable)) {
                            // Cancel the entire pointer group without erasing visual
                            // history. A merged target must not trigger UP or force
                            // an immediate handoff to a different visible body.
                            aimCancels++
                            cancelGesture()
                            return@synchronized
                        }
                        // Native frame analysis may overrun the time budget on a busy device.
                        val beforeCommit = SystemClock.elapsedRealtime()
                        if (beforeCommit >= deadline) {
                            stop("BUDGET_COMPLETE")
                            return@synchronized
                        }
                        if (servoJob?.isActive == false || !lease.valid() ||
                            !MobaTouchPlanner.permitted(expectedPackage, vd.cachedTopPackage(), hudAt, checkedAt, beforeCommit)) {
                            cancelTouches(forceRelease = true)
                            return@synchronized
                        }
                        if (plan.count > 0 && !touchGate.commitMultiTouchOrdered(
                                touchGate.nextSeq(), plan.ids, plan.xs, plan.ys, plan.states, plan.count)) {
                            rejectedCommits++
                            cancelTouches(forceRelease = true)
                            return@synchronized
                        }
                        if (plan.count > 0) {
                            lastCommitAt = SystemClock.elapsedRealtime()
                            if (successfulCommits == 0) firstCommitMs = lastCommitAt - startedAt
                            successfulCommits++
                        }
                        framesProcessed++
                        if (plan.locked) targetLocks++
                        if (plan.cast) skillCasts++
                        if (plan.dodge) hazardDodges++
                        if (plan.healing) healsTriggered++
                    }
                }
                try {
                    while (lease.valid() && currentCoroutineContext().isActive && !stopRequested.get() && SystemClock.elapsedRealtime() < deadline) {
                        delay(synchronized(lock) {
                            TrainingSessionGuard.watchdogDelayMs(plan.touching, lastCallbackAt,
                                SystemClock.elapsedRealtime(), deadline)
                        })
                        val current = synchronized(lock) { activeVp }
                        touchGate.refreshGeometry(current)
                        synchronized(lock) {
                            val now = SystemClock.elapsedRealtime()
                            if (now >= deadline) stop("BUDGET_COMPLETE")
                            else if (cancelStalled(now) || !allowed(now) ||
                                !GameFrameWindow.mayContinue(vd.lastNonBlackFrameMs, SystemClock.uptimeMillis())) {
                                if (plan.touching) cancelTouches()
                            }
                        }
                    }
                } finally {
                    vd.setReflexFrameListener(null)
                    synchronized(lock) { stop(stopReason) }
                    topJob.cancel()
                    hudJob.cancel()
                }
            }
            if (stopReason == "BUDGET_COMPLETE" && !lease.valid()) stopReason = "CONTROL_LOST"
            if (onTrainingEnd != null && stopReason == "BUDGET_COMPLETE" &&
                TrainingSessionGuard.lostControlStream(lastCommitAt, SystemClock.elapsedRealtime()))
                stopReason = "CONTROL_STREAM_LOST"
            if ((framesProcessed == 0 || onTrainingEnd != null && successfulCommits == 0) &&
                stopReason == "BUDGET_COMPLETE") stopReason = when {
                receivedFrames == 0 -> "NO_LIVE_FRAMES"
                confirmedScans == 0 -> "NO_CONFIRMED_HUD"
                rejectedCommits > 0 -> "INPUT_REJECTED"
                framesProcessed > 0 -> "NO_INPUT"
                else -> "NO_VALID_TARGET_FRAME"
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (t: Exception) {
            stopReason = "ERROR:" + t.javaClass.simpleName
        } finally {
            vd.setReflexFrameListener(null)
            synchronized(lock) {
                stopRequested.set(true)
                touchGate.closeAndRelease()
            }
        }

        val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
        val fps = framesProcessed * 1000f / elapsed
        // Live scans are periodic. Only a new frame after contact release can describe final counters.
        fun sameGame() = lease.valid() && config.isSessionActive() && config.isTargetWindow() &&
            !vd.isSecureProtected && vd.topPackage().trim() == expectedPackage
        // Games often batch score updates. Wait only after releasing all contacts, and
        // never resume a read if the window or input lease is lost during this interval.
        suspend fun waitForTrainingHud(): Boolean {
            val until = SystemClock.elapsedRealtime() + 160L
            while (true) {
                currentCoroutineContext().ensureActive()
                if (!sameGame()) return false
                val remaining = until - SystemClock.elapsedRealtime()
                if (remaining <= 0L) return true
                delay(minOf(24L, remaining))
            }
        }
        if (onTrainingEnd != null && stopReason == "BUDGET_COMPLETE" && !waitForTrainingHud())
            stopReason = "CONTROL_LOST"
        val finalHud = if (stopReason == "BUDGET_COMPLETE" && sameGame()) {
            val previous = vd.frameEpoch
            if (vd.requestImmediateFrameAndAwait() && vd.frameEpoch > previous && sameGame()) {
                runHudAndButtonScan(vd, activeVp, stopKeywords, fullViewport = true, maxSide = 960)
                    .first.rawText.takeIf { it.isNotBlank() && sameGame() }
            } else null
        } else null
        currentCoroutineContext().ensureActive()
        if (stopReason == "BUDGET_COMPLETE" && !sameGame()) stopReason = "CONTROL_LOST"
        onTrainingEnd?.invoke(TrainingSessionGuard.completed(
            stopReason, successfulCommits, lease.valid(), startedAt + elapsed >= deadline,
        ))
        return buildString {
            appendLine("[通用实时游戏引擎 · MOBA/ARPG 训练场触控报告]")
            appendLine("- 已提交触控帧=$successfulCommits")
            if (firstCommitMs >= 0L) appendLine("- 首次触控提交耗时=${firstCommitMs}ms | 长断帧撤销=$stallCancels | 瞄准撤销=$aimCancels")
            appendLine("- 收帧=$receivedFrames | 控件确认=$confirmedScans | 图标定位=$calibrated | 触控拒绝=$rejectedCommits")
            appendLine("- 结束状态：$stopReason | 耗时：${elapsed}ms | 帧率：${"%.1f".format(fps)} FPS ($framesProcessed 帧)")
            appendLine("- 实战操作：锁敌走位=$targetLocks 帧 | 技能释放=$skillCasts 次 | 闪避走位=$hazardDodges 帧 | 低血治疗=$healsTriggered 次 | 自动过菜单=$menuClicks 次")
            if (finalHud != null) appendLine("- 结束后画面：$finalHud")
            else appendLine("- 结束后计数未核实，请以最新画面为准。")
        }.trim()
    }

    // =========================================================================
    // CONTROLLER 3: 60Hz Arcade Runner / Racing 3-Lane Obstacle & Drift Engine
    // (地铁跑酷 / QQ飞车 / 躲避类横竖屏游戏)
    // =========================================================================
    private suspend fun runArcadeRunnerServo(
        vd: SolVirtualDisplay,
        lease: ServoInputEpoch.Lease,
        config: Config,
        vp: SolNativeKernel.ViewportRect,
        initOcr: Pair<HudSnapshot, List<OcrBox>>,
        stopKeywords: List<String>,
        menuKeywords: List<String>,
        startedAt: Long,
        deadline: Long,
        menuClicks: Int,
    ): String {
        var activeVp = vp
        var isLandscapeRacer = vp.width > vp.height * 1.15f
        val activeVpRef = AtomicReference(activeVp)
        val hudRef = AtomicReference(initOcr.first)
        val stopRequested = AtomicBoolean(false)
        val stopTextHit = AtomicReference<String?>(null)
        val pendingMenuTap = AtomicReference<Pair<Float, Float>?>(null)
        var hudMonitorJob: Job? = null
        val touchGate = ServoTouchCommitGate(vd, lease, initialActiveVp = activeVp)

        var framesProcessed = 0
        var laneSwitches = 0
        var jumps = 0
        var slides = 0
        var boosts = 0
        var currentLane = 1 // 0=Left, 1=Center, 2=Right
        var lastSwipeAt = 0L
        var lastBoostAt = 0L
        var stopReason = "BUDGET_COMPLETE"

        // Multi-frame non-blocking swipe state machine executed inside 60Hz commitTouchFrameNorm!
        var swipeActiveUntil = 0L
        var swipeStartAt = 0L
        var swX1 = 500f; var swY1 = 620f; var swX2 = 500f; var swY2 = 620f
        var menuTapReleaseNextFrame = false
        var lastBmpLandscape: Boolean? = null
        var lastVpCheckAt = startedAt

        val prevBand = FloatArray(3 * 6) { -1f }
        val customBtns = parseCustomCoords(config.skillCoords)
        val lock = Any()

        try {
            coroutineScope {
                hudMonitorJob = launch(Dispatchers.IO) {
                    while (isActive && !stopRequested.get() && SystemClock.elapsedRealtime() < deadline) {
                        val curVp = activeVpRef.get()
                        touchGate.refreshGeometry(curVp)
                        val (scan, boxes) = runHudAndButtonScan(
                            vd,
                            curVp,
                            stopKeywords,
                            fullViewport = true,
                            highRecall = false,
                            maxSide = 720,
                        )
                        hudRef.set(mergeHud(hudRef.get(), scan))
                        if (scan.matchedStopKeyword != null) {
                            stopTextHit.set(scan.matchedStopKeyword)
                            stopRequested.set(true)
                            break
                        }
                        if (config.autoRetry && scan.retryX in 0..999) {
                            pendingMenuTap.set(scan.retryX.toFloat() to scan.retryY.toFloat())
                        } else {
                            val menuBtn = pickMenuTarget(boxes, menuKeywords, config.autoRetry)
                            if (menuBtn != null && !scan.hasRunnerHud) {
                                pendingMenuTap.set(menuBtn.xNorm.toFloat() to menuBtn.yNorm.toFloat())
                            }
                        }
                        delay(1_500L)
                    }
                }

                vd.setReflexFrameListener { bmp ->
                    val seq = touchGate.nextSeq()
                    synchronized(lock) {
                        if (stopRequested.get() || bmp.isRecycled) return@synchronized
                        val now = SystemClock.elapsedRealtime()
                        if (now >= deadline) {
                            stopRequested.set(true)
                            return@synchronized
                        }
                        framesProcessed++

                        // Complete clean tap-up release after a unified menu/retry tap
                        if (menuTapReleaseNextFrame) {
                            menuTapReleaseNextFrame = false
                            touchGate.commitOrdered(seq, 0, -1f, -1f, -1f, -1f, -1f, -1f)
                            return@synchronized
                        }

                        // Strictly serialize menu/retry taps via commitTouchFrame (ZERO concurrent injectTapNorm!)
                        val menuPt = pendingMenuTap.getAndSet(null)
                        if (menuPt != null) {
                            swipeActiveUntil = 0L
                            menuTapReleaseNextFrame = true
                            touchGate.commitOrdered(seq, 0b001, menuPt.first, menuPt.second, -1f, -1f, -1f, -1f)
                            return@synchronized
                        }

                        // Complete any in-flight reactive swipe cleanly across 3-5 frames
                        if (now < swipeActiveUntil) {
                            val t = ((now - swipeStartAt).toFloat() / (swipeActiveUntil - swipeStartAt).coerceAtLeast(1L)).coerceIn(0f, 1f)
                            val cx = swX1 + (swX2 - swX1) * t
                            val cy = swY1 + (swY2 - swY1) * t
                            touchGate.commitOrdered(seq, 0b001, cx, cy, -1f, -1f, -1f, -1f)
                            return@synchronized
                        } else if (swipeActiveUntil > 0L) {
                            swipeActiveUntil = 0L
                            touchGate.commitOrdered(seq, 0, -1f, -1f, -1f, -1f, -1f, -1f)
                        }

                        val bw = bmp.width
                        val bh = bmp.height
                        if (bw < 32 || bh < 32) return@synchronized

                        // Runtime portrait <-> landscape & letterbox auto-reconfiguration
                        val bmpLandscape = bw > bh
                        val orientationFlipped = lastBmpLandscape != null && bmpLandscape != lastBmpLandscape
                        if (orientationFlipped || now - lastVpCheckAt >= 3_000L) {
                            lastVpCheckAt = now
                            val detectedVp = SolNativeKernel.detectActiveViewport(bmp)
                            if (detectedVp.width >= 180f && detectedVp.height >= 120f) {
                                val nextRacer = detectedVp.width > detectedVp.height * 1.15f
                                if (orientationFlipped || nextRacer != isLandscapeRacer || viewportShifted(activeVp, detectedVp)) {
                                    activeVp = detectedVp
                                    isLandscapeRacer = nextRacer
                                    activeVpRef.set(detectedVp)
                                    prevBand.fill(-1f)
                                    touchGate.refreshGeometry(detectedVp)
                                    Log.i(
                                        TAG,
                                        "Runner runtime layout reconfigured: landscapeRacer=$isLandscapeRacer vp=${detectedVp.width.toInt()}x${detectedVp.height.toInt()}",
                                    )
                                }
                            }
                        }
                        lastBmpLandscape = bmpLandscape

                        // Zero-copy Rust NEON / bulk-read 3-lane obstacle detector (<0.15ms, zero getPixel loops!)
                        val obs = SolNativeKernel.analyzeRunnerServoFrame(bmp, activeVp, prevBand) ?: return@synchronized
                        val topBandDanger = obs.topBandDanger
                        val lowBandDanger = obs.lowBandDanger

                        if (isLandscapeRacer) {
                            // Landscape racing: steer toward lowest-danger lane + periodic drift/nitro boost tap!
                            val bestLane = (0..2).minByOrNull { obs.laneDanger(it) } ?: 1
                            var mask = 0
                            var p0x = -1f; var p0y = -1f
                            if (bestLane == 0) {
                                p0x = activeVp.left + activeVp.width * 0.10f
                                p0y = activeVp.top + activeVp.height * 0.78f
                                mask = mask or 0b001
                            } else if (bestLane == 2) {
                                p0x = activeVp.left + activeVp.width * 0.24f
                                p0y = activeVp.top + activeVp.height * 0.78f
                                mask = mask or 0b001
                            }
                            var p1x = -1f; var p1y = -1f
                            val boostBtn = customBtns.firstOrNull()
                                ?: ((activeVp.left + activeVp.width * 0.88f) to (activeVp.top + activeVp.height * 0.74f))
                            if (now - lastBoostAt >= 2_200L) {
                                lastBoostAt = now
                                boosts++
                                p1x = boostBtn.first
                                p1y = boostBtn.second
                                mask = mask or 0b010
                            }
                            touchGate.commitOrdered(seq, mask, p0x, p0y, p1x, p1y, -1f, -1f)
                        } else if (now - lastSwipeAt >= 210L) {
                            // Portrait 3-lane runner: reactive swipe left/right/jump/slide
                            val curD = obs.laneDanger(currentLane)
                            val safestLane = (0..2).minByOrNull { obs.laneDanger(it) } ?: currentLane
                            val cx = activeVp.left + activeVp.width * 0.50f
                            val cy = activeVp.top + activeVp.height * 0.62f
                            when {
                                curD > 6.8f && safestLane != currentLane && obs.laneDanger(safestLane) + 1.1f < curD -> {
                                    val dir = if (safestLane > currentLane) 1 else -1
                                    currentLane = (currentLane + dir).coerceIn(0, 2)
                                    laneSwitches++
                                    swX1 = cx; swY1 = cy
                                    swX2 = (cx + dir * activeVp.width * 0.28f).coerceIn(activeVp.left + 20f, activeVp.right - 20f)
                                    swY2 = cy
                                    swipeStartAt = now
                                    swipeActiveUntil = now + 85L
                                    lastSwipeAt = now
                                    touchGate.commitOrdered(seq, 0b001, swX1, swY1, -1f, -1f, -1f, -1f)
                                }
                                lowBandDanger > 12.5f && lowBandDanger > topBandDanger * 1.15f -> {
                                    jumps++
                                    swX1 = cx; swY1 = cy
                                    swX2 = cx; swY2 = (cy - activeVp.height * 0.22f).coerceIn(activeVp.top + 20f, activeVp.bottom - 20f)
                                    swipeStartAt = now
                                    swipeActiveUntil = now + 85L
                                    lastSwipeAt = now
                                    touchGate.commitOrdered(seq, 0b001, swX1, swY1, -1f, -1f, -1f, -1f)
                                }
                                topBandDanger > 12.5f && lowBandDanger < 8.0f -> {
                                    slides++
                                    swX1 = cx; swY1 = cy
                                    swX2 = cx; swY2 = (cy + activeVp.height * 0.22f).coerceIn(activeVp.top + 20f, activeVp.bottom - 20f)
                                    swipeStartAt = now
                                    swipeActiveUntil = now + 85L
                                    lastSwipeAt = now
                                    touchGate.commitOrdered(seq, 0b001, swX1, swY1, -1f, -1f, -1f, -1f)
                                }
                            }
                        }
                    }
                }

                try {
                    while (lease.valid() && currentCoroutineContext().isActive && !stopRequested.get() && SystemClock.elapsedRealtime() < deadline) {
                        delay(24L)
                        touchGate.releaseIfStalled()
                    }
                } finally {
                    vd.setReflexFrameListener(null)
                    stopRequested.set(true)
                    hudMonitorJob?.cancel()
                }
            }
            stopTextHit.get()?.let { stopReason = "STOP_TEXT_MATCHED:$it" }
        } catch (t: Throwable) {
            Log.w(TAG, "Arcade runner servo ended with ${t.javaClass.simpleName}: ${t.message}")
            stopReason = "ERROR:${t.javaClass.simpleName}"
        } finally {
            vd.setReflexFrameListener(null)
            stopRequested.set(true)
            hudMonitorJob?.cancel()
            touchGate.closeAndRelease()
        }

        val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
        val fps = framesProcessed * 1000f / elapsed
        return buildString {
            appendLine("[通用实时游戏引擎 · 跑酷/竞速 60Hz 闭环报告]")
            appendLine("- 结束状态：$stopReason | 耗时：${elapsed}ms | 帧率：${"%.1f".format(fps)} FPS ($framesProcessed 帧)")
            appendLine("- 实战操作：变道闪避=$laneSwitches 次 | 跳跃=$jumps 次 | 下滑=$slides 次 | 氮气/加速=$boosts 次 | 自动过菜单=$menuClicks 次")
            hudRef.get().rawText.takeIf { it.isNotBlank() }?.let { appendLine("- 终态 OCR：$it") }
        }.trim()
    }

    // =========================================================================
    // CONTROLLER 4: 60Hz Multi-Zone Tap / Rhythm Onset Detector
    // (音游 / 反应类 / 连点关卡)
    // =========================================================================
    private suspend fun runTapRhythmServo(
        vd: SolVirtualDisplay,
        lease: ServoInputEpoch.Lease,
        config: Config,
        vp: SolNativeKernel.ViewportRect,
        initOcr: Pair<HudSnapshot, List<OcrBox>>,
        stopKeywords: List<String>,
        menuKeywords: List<String>,
        startedAt: Long,
        deadline: Long,
        menuClicks: Int,
    ): String {
        val customZones = parseCustomCoords(config.skillCoords).take(6)
        fun buildRhythmZones(curVp: SolNativeKernel.ViewportRect): Pair<List<Pair<Float, Float>>, FloatArray> {
            val list = customZones.ifEmpty {
                val jy = curVp.top + curVp.height * 0.80f
                listOf(
                    (curVp.left + curVp.width * 0.18f) to jy,
                    (curVp.left + curVp.width * 0.39f) to jy,
                    (curVp.left + curVp.width * 0.61f) to jy,
                    (curVp.left + curVp.width * 0.82f) to jy,
                )
            }.take(6)
            val packed = FloatArray(list.size * 2)
            list.forEachIndexed { idx, (zx, zy) ->
                packed[idx * 2] = zx
                packed[idx * 2 + 1] = zy
            }
            return list to packed
        }

        var activeVp = vp
        var activeLandscape = vp.width >= vp.height
        val activeVpRef = AtomicReference(activeVp)
        var (zones, zoneCoords) = buildRhythmZones(activeVp)

        val hudRef = AtomicReference(initOcr.first)
        val stopRequested = AtomicBoolean(false)
        val stopTextHit = AtomicReference<String?>(null)
        val pendingMenuTap = AtomicReference<Pair<Float, Float>?>(null)
        var hudMonitorJob: Job? = null
        val touchGate = ServoTouchCommitGate(vd, lease, initialActiveVp = activeVp)

        var framesProcessed = 0
        var totalHits = 0
        var multiChordHits = 0
        var stopReason = "BUDGET_COMPLETE"

        val baseEnergy = FloatArray(zones.size) { -1f }
        val lastHitAt = LongArray(zones.size)
        val activeLaneCoords = LinkedHashMap<Int, Pair<Float, Float>>(MAX_RHYTHM_POINTERS)
        var menuTapReleaseNextFrame = false
        var menuTapCoord: Pair<Float, Float>? = null
        var lastBmpLandscape: Boolean? = null
        var lastVpCheckAt = startedAt
        val lock = Any()

        fun releaseActiveLanesLocked(seq: Long) {
            if (activeLaneCoords.isEmpty()) return
            val n = activeLaneCoords.size.coerceAtMost(MAX_RHYTHM_POINTERS)
            val ids = IntArray(n)
            val xs = FloatArray(n)
            val ys = FloatArray(n)
            val states = IntArray(n)
            var idx = 0
            for ((laneId, coord) in activeLaneCoords) {
                if (idx >= n) break
                ids[idx] = laneId
                xs[idx] = coord.first
                ys[idx] = coord.second
                states[idx] = MULTI_TOUCH_STATE_UP
                idx++
            }
            activeLaneCoords.clear()
            touchGate.commitMultiTouchOrdered(seq, ids, xs, ys, states, idx)
        }

        try {
            coroutineScope {
                hudMonitorJob = launch(Dispatchers.IO) {
                    while (isActive && !stopRequested.get() && SystemClock.elapsedRealtime() < deadline) {
                        val curVp = activeVpRef.get()
                        touchGate.refreshGeometry(curVp)
                        val (scan, boxes) = runHudAndButtonScan(
                            vd,
                            curVp,
                            stopKeywords,
                            fullViewport = true,
                            highRecall = false,
                            maxSide = 720,
                        )
                        hudRef.set(mergeHud(hudRef.get(), scan))
                        if (scan.matchedStopKeyword != null) {
                            stopTextHit.set(scan.matchedStopKeyword)
                            stopRequested.set(true)
                            break
                        }
                        if (config.autoRetry && scan.retryX in 0..999) {
                            pendingMenuTap.set(scan.retryX.toFloat() to scan.retryY.toFloat())
                        } else {
                            val menuBtn = pickMenuTarget(boxes, menuKeywords, config.autoRetry)
                            if (menuBtn != null && !scan.hasRhythmHud) {
                                pendingMenuTap.set(menuBtn.xNorm.toFloat() to menuBtn.yNorm.toFloat())
                            }
                        }
                        delay(1_500L)
                    }
                }

                vd.setReflexFrameListener { bmp ->
                    var frameSeq = touchGate.nextSeq()
                    synchronized(lock) {
                        if (stopRequested.get() || bmp.isRecycled) return@synchronized
                        val now = SystemClock.elapsedRealtime()
                        if (now >= deadline) {
                            stopRequested.set(true)
                            return@synchronized
                        }
                        framesProcessed++

                        // Complete clean tap-up release after a unified menu/retry tap
                        if (menuTapReleaseNextFrame) {
                            menuTapReleaseNextFrame = false
                            val releasePt = menuTapCoord
                            menuTapCoord = null
                            activeLaneCoords.clear()
                            if (releasePt != null) {
                                touchGate.commitMultiTouchOrdered(
                                    seq = frameSeq,
                                    pointerIds = intArrayOf(MENU_TAP_POINTER_ID),
                                    normXs999 = floatArrayOf(releasePt.first),
                                    normYs999 = floatArrayOf(releasePt.second),
                                    states = intArrayOf(MULTI_TOUCH_STATE_UP),
                                    count = 1,
                                )
                            } else {
                                touchGate.commitMultiTouchOrdered(frameSeq, IntArray(0), FloatArray(0), FloatArray(0), IntArray(0), 0)
                            }
                            return@synchronized
                        }

                        // Strictly serialize menu/retry taps via 5-pointer multi-touch commit (ZERO concurrent injectTapNorm!)
                        val menuPt = pendingMenuTap.getAndSet(null)
                        if (menuPt != null) {
                            if (activeLaneCoords.isNotEmpty()) {
                                releaseActiveLanesLocked(frameSeq)
                                frameSeq = touchGate.nextSeq()
                            }
                            menuTapReleaseNextFrame = true
                            menuTapCoord = menuPt
                            touchGate.commitMultiTouchOrdered(
                                seq = frameSeq,
                                pointerIds = intArrayOf(MENU_TAP_POINTER_ID),
                                normXs999 = floatArrayOf(menuPt.first),
                                normYs999 = floatArrayOf(menuPt.second),
                                states = intArrayOf(MULTI_TOUCH_STATE_DOWN),
                                count = 1,
                            )
                            return@synchronized
                        }

                        val bw = bmp.width
                        val bh = bmp.height
                        if (bw < 32 || bh < 32) return@synchronized

                        // Runtime portrait <-> landscape & letterbox auto-reconfiguration
                        val bmpLandscape = bw > bh
                        val orientationFlipped = lastBmpLandscape != null && bmpLandscape != lastBmpLandscape
                        if (orientationFlipped || now - lastVpCheckAt >= 3_000L) {
                            lastVpCheckAt = now
                            val detectedVp = SolNativeKernel.detectActiveViewport(bmp)
                            if (detectedVp.width >= 180f && detectedVp.height >= 120f) {
                                val vpLandscape = detectedVp.width >= detectedVp.height
                                if (orientationFlipped || vpLandscape != activeLandscape || viewportShifted(activeVp, detectedVp)) {
                                    if (activeLaneCoords.isNotEmpty()) {
                                        releaseActiveLanesLocked(frameSeq)
                                        frameSeq = touchGate.nextSeq()
                                    }
                                    activeVp = detectedVp
                                    activeLandscape = vpLandscape
                                    activeVpRef.set(detectedVp)
                                    val rebuilt = buildRhythmZones(detectedVp)
                                    zones = rebuilt.first
                                    zoneCoords = rebuilt.second
                                    baseEnergy.fill(-1f)
                                    touchGate.refreshGeometry(detectedVp)
                                    Log.i(
                                        TAG,
                                        "Rhythm runtime layout reconfigured: landscape=$activeLandscape vp=${detectedVp.width.toInt()}x${detectedVp.height.toInt()}",
                                    )
                                }
                            }
                        }
                        lastBmpLandscape = bmpLandscape

                        // Zero-copy Rust NEON / bulk-read multi-zone onset energy (<0.12ms, zero getPixel loops!)
                        val energies = SolNativeKernel.analyzeRhythmZones(bmp, zoneCoords) ?: return@synchronized
                        val triggeredLanes = ArrayList<Int>(zones.size)
                        val count = minOf(zones.size, energies.size)
                        for (i in 0 until count) {
                            val energy = energies[i]
                            val prev = baseEnergy[i]
                            if (prev < 0f) {
                                baseEnergy[i] = energy
                            } else {
                                val delta = abs(energy - prev)
                                baseEnergy[i] = prev * 0.88f + energy * 0.12f
                                if (delta >= 34f && now - lastHitAt[i] >= 75L) {
                                    triggeredLanes += i
                                }
                            }
                        }

                        // Pack up to 5 simultaneous lanes via commitMultiTouchFrameNorm with stable per-lane pointer IDs
                        // and explicit UP releases; increment hit counters strictly by notes actually dispatched!
                        val toDispatch = triggeredLanes.take(MAX_RHYTHM_POINTERS)
                        if (toDispatch.isNotEmpty()) {
                            val canCoalesceRelease = activeLaneCoords.isNotEmpty() &&
                                activeLaneCoords.size + toDispatch.size <= MAX_RHYTHM_POINTERS &&
                                toDispatch.none { it in activeLaneCoords }
                            val dispatchedOk: Boolean
                            if (canCoalesceRelease) {
                                val totalN = activeLaneCoords.size + toDispatch.size
                                val ids = IntArray(totalN)
                                val xs = FloatArray(totalN)
                                val ys = FloatArray(totalN)
                                val states = IntArray(totalN)
                                var idx = 0
                                for ((laneId, coord) in activeLaneCoords) {
                                    ids[idx] = laneId
                                    xs[idx] = coord.first
                                    ys[idx] = coord.second
                                    states[idx] = MULTI_TOUCH_STATE_UP
                                    idx++
                                }
                                for (laneId in toDispatch) {
                                    val pt = zones[laneId]
                                    ids[idx] = laneId
                                    xs[idx] = pt.first
                                    ys[idx] = pt.second
                                    states[idx] = MULTI_TOUCH_STATE_DOWN
                                    idx++
                                }
                                activeLaneCoords.clear()
                                dispatchedOk = touchGate.commitMultiTouchOrdered(frameSeq, ids, xs, ys, states, idx)
                            } else {
                                if (activeLaneCoords.isNotEmpty()) {
                                    releaseActiveLanesLocked(frameSeq)
                                    frameSeq = touchGate.nextSeq()
                                }
                                val n = toDispatch.size
                                val ids = IntArray(n)
                                val xs = FloatArray(n)
                                val ys = FloatArray(n)
                                val states = IntArray(n)
                                for (idx in 0 until n) {
                                    val laneId = toDispatch[idx]
                                    val pt = zones[laneId]
                                    ids[idx] = laneId
                                    xs[idx] = pt.first
                                    ys[idx] = pt.second
                                    states[idx] = MULTI_TOUCH_STATE_DOWN
                                }
                                dispatchedOk = touchGate.commitMultiTouchOrdered(frameSeq, ids, xs, ys, states, n)
                            }
                            if (dispatchedOk) {
                                for (laneId in toDispatch) {
                                    lastHitAt[laneId] = now
                                    activeLaneCoords[laneId] = zones[laneId]
                                }
                                totalHits += toDispatch.size
                                if (toDispatch.size >= 2) multiChordHits++
                            }
                        } else if (activeLaneCoords.isNotEmpty()) {
                            releaseActiveLanesLocked(frameSeq)
                        }
                    }
                }

                try {
                    while (lease.valid() && currentCoroutineContext().isActive && !stopRequested.get() && SystemClock.elapsedRealtime() < deadline) {
                        delay(20L)
                        touchGate.releaseIfStalled()
                    }
                } finally {
                    vd.setReflexFrameListener(null)
                    stopRequested.set(true)
                    hudMonitorJob?.cancel()
                }
            }
            stopTextHit.get()?.let { stopReason = "STOP_TEXT_MATCHED:$it" }
        } catch (t: Throwable) {
            Log.w(TAG, "Tap rhythm servo ended with ${t.javaClass.simpleName}: ${t.message}")
            stopReason = "ERROR:${t.javaClass.simpleName}"
        } finally {
            vd.setReflexFrameListener(null)
            stopRequested.set(true)
            hudMonitorJob?.cancel()
            touchGate.closeAndRelease()
        }

        val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
        val fps = framesProcessed * 1000f / elapsed
        return buildString {
            appendLine("[通用实时游戏引擎 · 音游/反应连点 60Hz 闭环报告]")
            appendLine("- 结束状态：$stopReason | 耗时：${elapsed}ms | 帧率：${"%.1f".format(fps)} FPS ($framesProcessed 帧)")
            appendLine("- 实战操作：精准触发=$totalHits 次 | 多指同押=$multiChordHits 次 | 自动过菜单=$menuClicks 次")
            hudRef.get().rawText.takeIf { it.isNotBlank() }?.let { appendLine("- 终态 OCR：$it") }
        }.trim()
    }

    // =========================================================================
    // FOREGROUND FALLBACK: Multi-Genre Real-Time Loop via Accessibility Multi-Touch
    // (When Background Virtual Display isn't active/connected — NEVER hard-fail!)
    // =========================================================================
    suspend fun runForegroundFallback(
        a11y: SolOsAccessibilityService?,
        localVs: SolLocalVirtualScreen?,
        topPkgProvider: () -> String,
        config: Config,
    ): String = withContext(Dispatchers.Default) {
        val durationMs = config.durationMs.coerceIn(3_000L, 60_000L)
        val stopKeywords = config.stopOnText.split('|', ',', '，', ';', '；').map { it.trim() }.filter { it.length >= 2 }
        val menuKeywords = config.menuPath.split('|', ',', '，', ';', '；').map { it.trim() }.filter { it.length >= 2 }
        val startedAt = SystemClock.elapsedRealtime()
        val deadline = startedAt + durationMs

        var frames = 0
        var cycles = 0
        var menuClicks = 0
        var detectedGenre = GameGenre.MOBA_ARPG
        var stopReason = "BUDGET_COMPLETE"
        var lastOcrText = ""
        var stepIdx = 0
        val initialTop = topPkgProvider().trim()
        val expected = mobaTarget(config.app, initialTop)
        var mobaActive = false
        val prevMobaLuma = FloatArray(180) { -1f }
        var priorTarget = false

        while (currentCoroutineContext().isActive && SystemClock.elapsedRealtime() < deadline) {
            val sampled = SystemClock.elapsedRealtime()
            val localState = localVs?.state?.value
            val display = if (localState?.isTrueOffscreen == true) localState.displayId else 0
            val localFrame = localVs?.peekLatestFrameCopy()
            val bmp = localFrame ?: a11y?.captureRawBitmap()
            var observation: SolNativeKernel.MobaServoObservation? = null
            var aspect = 1f
            val boxes: List<OcrBox>
            val vp: SolNativeKernel.ViewportRect
            if (bmp != null) {
                frames++
                try {
                    vp = SolNativeKernel.detectActiveViewport(bmp)
                    boxes = runCatching {
                        SolVisionEngine.analyzeOcrBoxes(bmp, maxSide = 1280, highRecall = true).first
                    }.getOrDefault(emptyList())
                    if (hasMobaControls(vp, parseHud(boxes, stopKeywords), boxes)) {
                        aspect = bmp.width * vp.width / (bmp.height * vp.height)
                        observation = SolNativeKernel.analyzeMobaServoFrame(bmp, vp, prevMobaLuma)
                    }
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            } else {
                vp = SolNativeKernel.ViewportRect(0f, 0f, 999f, 999f)
                boxes = emptyList()
            }

            val hud = parseHud(boxes, stopKeywords)
            if (hud.rawText.isNotBlank()) lastOcrText = hud.rawText
            if (hud.matchedStopKeyword != null) {
                stopReason = "STOP_TEXT_MATCHED:${hud.matchedStopKeyword}"
                break
            }

            detectedGenre = if (mobaActive) GameGenre.MOBA_ARPG else
                detectGenre(config.genre, initialTop.ifBlank { config.app }, vp, hud)
            if (detectedGenre == GameGenre.MOBA_ARPG) {
                mobaActive = true
                if (hud.pauseMenu) {
                    stopReason = "PAUSED"
                    break
                }
                if (expected.isEmpty() || !expected.equals(topPkgProvider().trim(), true) ||
                    display != 0 && localFrame == null) {
                    stopReason = "TARGET_CHANGED"
                    break
                }
                if (observation == null || SystemClock.elapsedRealtime() - sampled > 850L) {
                    priorTarget = false
                    delay(200L)
                    continue
                }
            }

            val menuHit = if (mobaActive) null else pickMenuTarget(boxes, menuKeywords, config.autoRetry)
            if (menuHit != null && !hud.hasCombatHud && !hud.hasMobaHud && !hud.hasRunnerHud && a11y != null) {
                a11y.performTapNorm(menuHit.xNorm, menuHit.yNorm)
                menuClicks++
                delay(420L)
                continue
            }

            if (a11y == null) {
                delay(300L)
                continue
            }

            // Execute multi-stroke foreground real-time control burst matched to genre!
            when (detectedGenre) {
                GameGenre.MOBA_ARPG -> {
                    val obs = observation ?: continue
                    val ex = obs.enemyWeightedX * aspect
                    val ey = obs.enemyWeightedY
                    val len = hypot(ex, ey)
                    val target = obs.enemyWeight >= 3.2f && len / obs.enemyWeight in 0.025f..2f
                    val locked = priorTarget && target
                    priorTarget = target
                    if (!locked) {
                        delay(120L)
                        continue
                    }
                    val ml = buildMobaLayout(vp, config, boxes)
                    val dx = ex / len
                    val dy = ey / len
                    val tracks = mutableListOf<MultiTouchTrack>()
                    if (config.strafe) {
                        tracks += MultiTouchTrack(ml.joyX.roundToInt(), ml.joyY.roundToInt(),
                            (ml.joyX + dx * ml.joyRx).roundToInt().coerceIn(0, 999),
                            (ml.joyY + dy * ml.joyRy).roundToInt().coerceIn(0, 999), endMs = 225L)
                    }
                    if (config.fireMode != "track_only") {
                        if (stepIdx % 3 == 0 && ml.skills.isNotEmpty()) {
                            val sk = ml.skills[stepIdx / 3 % ml.skills.size]
                            tracks += MultiTouchTrack(sk.first.roundToInt(), sk.second.roundToInt(),
                                (sk.first + dx * ml.joyRx * 0.8f).roundToInt().coerceIn(0, 999),
                                (sk.second + dy * ml.joyRy * 0.8f).roundToInt().coerceIn(0, 999),
                                startMs = 30L, endMs = 190L)
                        } else {
                            tracks += MultiTouchTrack(ml.attackX.roundToInt(), ml.attackY.roundToInt(),
                                ml.attackX.roundToInt(), ml.attackY.roundToInt(), startMs = 30L, endMs = 122L)
                        }
                    }
                    val observed = if (display == 0) a11y.foregroundPackageOnDefaultDisplay()
                        else a11y.rootOnDisplay(display)?.packageName?.toString()
                    if (!expected.equals(observed, true) || localVs?.state?.value != localState) {
                        stopReason = "TARGET_CHANGED"
                        break
                    }
                    if (tracks.isNotEmpty()) {
                        a11y.performMultiTouchNorm(tracks, displayId = display)
                        cycles++
                    }
                }
                GameGenre.FPS -> {
                    val fl = buildLayout(vp, config)
                    val strafeDir = if (stepIdx % 2 == 0) 1 else -1
                    val jx = (fl.joyX + strafeDir * fl.joyRx * 0.8f).roundToInt().coerceIn(10, 989)
                    val jy = (fl.joyY - fl.joyRy * 0.6f).roundToInt().coerceIn(10, 989)
                    val fireX = if (fl.fireBtnX in 0..999) fl.fireBtnX else (vp.left + vp.width * 0.84f).roundToInt()
                    val fireY = if (fl.fireBtnY in 0..999) fl.fireBtnY else (vp.top + vp.height * 0.72f).roundToInt()
                    val tracks = listOf(
                        MultiTouchTrack(fl.joyX, fl.joyY, jx, jy, startMs = 0L, endMs = 720L),
                        MultiTouchTrack(fireX, fireY, fireX, fireY, startMs = 120L, endMs = 640L),
                    )
                    a11y.performMultiTouchNorm(tracks)
                    cycles++
                }
                GameGenre.ARCADE_RUNNER -> {
                    val cx = (vp.left + vp.width * 0.50f).roundToInt()
                    val cy = (vp.top + vp.height * 0.62f).roundToInt()
                    when (stepIdx % 4) {
                        0 -> a11y.performSwipeNorm(cx, cy, (cx - vp.width * 0.25f).roundToInt().coerceIn(20, 979), cy, 120L)
                        1 -> a11y.performSwipeNorm(cx, cy, cx, (cy - vp.height * 0.22f).roundToInt().coerceIn(20, 979), 120L)
                        2 -> a11y.performSwipeNorm(cx, cy, (cx + vp.width * 0.25f).roundToInt().coerceIn(20, 979), cy, 120L)
                        else -> a11y.performSwipeNorm(cx, cy, cx, (cy + vp.height * 0.20f).roundToInt().coerceIn(20, 979), 120L)
                    }
                    cycles++
                }
                GameGenre.TAP_RHYTHM -> {
                    val zones = parseCustomCoords(config.skillCoords).ifEmpty {
                        val jy = vp.top + vp.height * 0.80f
                        listOf((vp.left + vp.width * 0.25f) to jy, (vp.left + vp.width * 0.75f) to jy)
                    }
                    val z = zones[stepIdx % zones.size]
                    a11y.performTapNorm(z.first.roundToInt(), z.second.roundToInt())
                    cycles++
                }
            }
            stepIdx++
            delay(180L)
        }

        val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
        buildString {
            appendLine("[通用实时游戏引擎 · 主屏无障碍多指实时闭环 (${detectedGenre.wireName})]")
            appendLine("- 结束状态：$stopReason | 耗时：${elapsed}ms | 画面采集=$frames 帧 | 并发控制周期=$cycles 轮 | 自动过菜单=$menuClicks 次")
            if (lastOcrText.isNotBlank()) appendLine("- 终态 OCR：$lastOcrText")
        }.trim()
    }

    private fun buildMobaLayout(
        vp: SolNativeKernel.ViewportRect,
        config: Config,
        boxes: List<OcrBox>,
    ): MobaLayout {
        val custom = parseCustomCoords(config.skillCoords).filter {
            it.first in vp.left..vp.right && it.second in vp.top..vp.bottom
        }
        val skills = if (custom.size >= 2) {
            custom.drop(1).toMutableList()
        } else {
            mutableListOf(
                (vp.left + vp.width * 0.73f) to (vp.top + vp.height * 0.85f), // Skill 1
                (vp.left + vp.width * 0.78f) to (vp.top + vp.height * 0.67f), // Skill 2
                (vp.left + vp.width * 0.88f) to (vp.top + vp.height * 0.56f), // Skill 3 (Ult)
            )
        }
        val atk = custom.firstOrNull()
            ?: if (config.fireX in 0..999 && config.fireY in 0..999) config.fireX.toFloat() to config.fireY.toFloat()
            else (vp.left + vp.width * 0.89f) to (vp.top + vp.height * 0.80f)
        val layout = MobaLayout(
            vp = vp,
            joyX = vp.left + vp.width * 0.145f,
            joyY = vp.top + vp.height * 0.74f,
            joyRx = (vp.width * 0.085f).coerceIn(28f, 110f),
            joyRy = (vp.height * 0.175f).coerceIn(28f, 125f),
            attackX = atk.first,
            attackY = atk.second,
            skills = skills,
            dashX = vp.left + vp.width * 0.64f,
            dashY = vp.top + vp.height * 0.86f,
            healX = vp.left + vp.width * 0.57f,
            healY = vp.top + vp.height * 0.86f,
        )
        refineMobaLayout(layout, boxes, config)
        return layout
    }

    private fun refineMobaLayout(layout: MobaLayout, boxes: List<OcrBox>, config: Config) {
        if (config.skillCoords.isNotBlank()) return
        if (config.fireX !in 0..999 || config.fireY !in 0..999) boxes.firstOrNull { it.text.contains("普攻") || it.text.equals("攻击", true) || it.text.equals("Attack", true) }?.let {
            if (it.xNorm >= 550 && it.yNorm >= 450) {
                layout.attackX = it.xNorm.toFloat()
                layout.attackY = it.yNorm.toFloat()
            }
        }
        boxes.firstOrNull { it.text.contains("治疗") || it.text.contains("恢复") || it.text.equals("Heal", true) }?.let {
            if (it.xNorm >= 400 && it.yNorm >= 550) {
                layout.healX = it.xNorm.toFloat()
                layout.healY = it.yNorm.toFloat()
            }
        }
        boxes.firstOrNull { it.text.contains("闪现") || it.text.contains("冲刺") || it.text.contains("疾跑") || it.text.equals("Dash", true) }?.let {
            if (it.xNorm >= 450 && it.yNorm >= 500) {
                layout.dashX = it.xNorm.toFloat()
                layout.dashY = it.yNorm.toFloat()
            }
        }
    }

    private fun pickMenuTarget(boxes: List<OcrBox>, menuKeywords: List<String>, autoRetry: Boolean): OcrBox? {
        val searchOrder = buildList {
            add("开始游戏")
            add("开始匹配")
            add("确认")
            add("进入")
            add("跳过")
            add("继续")
            add("点击继续")
            add("下一步")
            add("Resume")
            add("Next")
            add("Start Game")
            add("Play")
            add("Continue")
            addAll(menuKeywords)
            if (autoRetry) {
                add("再来一局")
                add("重新开始")
                add("Play Again")
                add("Try Again")
                add("Retry")
            }
        }.distinctBy { it.lowercase() }
        for (kw in searchOrder) {
            val exact = boxes.firstOrNull { it.text.trim().equals(kw, ignoreCase = true) }
            if (exact != null) return exact
        }
        for (kw in searchOrder) {
            val minLen = if (kw.any { it.code > 127 }) 2 else 4
            if (kw.length < minLen) continue
            val partial = boxes.firstOrNull { b ->
                val t = b.text.trim()
                t.contains(kw, ignoreCase = true) &&
                    t.length <= kw.length + 10 &&
                    !t.contains('.') &&
                    !t.contains(',') &&
                    !t.contains('!')
            }
            if (partial != null) return partial
        }
        return null
    }

    private fun buildLayout(vp: SolNativeKernel.ViewportRect, config: Config): ControlLayout = ControlLayout(
        vp = vp,
        joyX = (vp.left + vp.width * 0.115f).roundToInt().coerceIn(20, 979),
        joyY = (vp.top + vp.height * 0.74f).roundToInt().coerceIn(20, 979),
        joyRx = (vp.width * 0.072f).coerceIn(24f, 95f),
        joyRy = (vp.height * 0.165f).coerceIn(26f, 120f),
        aimMinX = (vp.left + vp.width * 0.34f).roundToInt().coerceIn(140, 620),
        aimMaxX = (vp.left + vp.width * 0.76f).roundToInt().coerceIn(320, 820),
        aimMinY = (vp.top + vp.height * 0.44f).roundToInt().coerceIn(120, 760),
        aimMaxY = (vp.top + vp.height * 0.84f).roundToInt().coerceIn(220, 940),
        reloadX = if (config.reloadX in 0..999) config.reloadX else (vp.left + vp.width * 0.058f).roundToInt(),
        reloadY = if (config.reloadY in 0..999) config.reloadY else (vp.top + vp.height * 0.425f).roundToInt(),
        prevWeaponX = if (config.switchWeaponX in 0..999) config.switchWeaponX else (vp.left + vp.width * 0.892f).roundToInt(),
        prevWeaponY = if (config.switchWeaponY in 0..999) config.switchWeaponY else (vp.top + vp.height * 0.352f).roundToInt(),
        jumpX = (vp.left + vp.width * 0.935f).roundToInt().coerceIn(40, 985),
        jumpY = (vp.top + vp.height * 0.89f).roundToInt().coerceIn(40, 985),
        fireBtnX = if (config.fireX in 0..999) config.fireX else (vp.left + vp.width * 0.84f).roundToInt(),
        fireBtnY = if (config.fireY in 0..999) config.fireY else (vp.top + vp.height * 0.72f).roundToInt(),
    )

    private fun refineButtonCoords(layout: ControlLayout, boxes: List<OcrBox>, config: Config) {
        boxes.firstOrNull { it.text.equals("RELOAD", ignoreCase = true) || it.text.contains("换弹") }?.let {
            if (config.reloadX !in 0..999) { layout.reloadX = it.xNorm; layout.reloadY = it.yNorm }
        }
        boxes.firstOrNull { it.text.equals("PREV", ignoreCase = true) }?.let {
            if (config.switchWeaponX !in 0..999) { layout.prevWeaponX = it.xNorm; layout.prevWeaponY = it.yNorm }
        }
        boxes.firstOrNull { it.text.equals("JUMP", ignoreCase = true) || it.text.contains("跳跃") }?.let {
            layout.jumpX = it.xNorm; layout.jumpY = it.yNorm
        }
    }

    private suspend fun ensureBestAutoWeapon(
        vd: SolVirtualDisplay,
        lease: ServoInputEpoch.Lease,
        layout: ControlLayout,
        stopKeywords: List<String>,
        currentHud: HudSnapshot,
        onUpdate: (HudSnapshot) -> Unit,
    ): Int {
        var switches = 0
        var hud = currentHud
        val looksSmall = hud.weaponHint.contains("pistol", ignoreCase = true) || ((hud.ammoMax ?: 0) in 1..10)
        if (!looksSmall) return 0
        repeat(2) {
            if ((hud.ammoMax ?: 0) >= 15) return@repeat
            if (!lease.send { vd.injectTapNorm(layout.prevWeaponX, layout.prevWeaponY) }) return switches
            switches++
            delay(180L)
            val refreshed = runHudAndButtonScan(vd, layout.vp, stopKeywords, fullViewport = false).first
            hud = mergeHud(hud, refreshed)
            onUpdate(hud)
        }
        return switches
    }

    private suspend fun runHudAndButtonScan(
        vd: SolVirtualDisplay,
        vp: SolNativeKernel.ViewportRect,
        stopKeywords: List<String>,
        fullViewport: Boolean,
        highRecall: Boolean = false,
        maxSide: Int = 720,
        fullCheck: Boolean = false,
        inspectControls: ((Bitmap) -> Unit)? = null,
    ): Pair<HudSnapshot, List<OcrBox>> {
        // Always acquire an owned copy so concurrent preview recycling can never race with async ML Kit OCR!
        val bmp = if (fullViewport) {
            vd.latestFullBitmapCopy() ?: vd.latestPreviewBitmapCopy()
        } else {
            vd.latestPreviewBitmapCopy()
        } ?: return HudSnapshot() to emptyList()
        return try {
            inspectControls?.invoke(bmp)
            val boxes = if (fullViewport) {
                runCatching {
                    SolVisionEngine.analyzeOcrBoxes(
                        bmp, maxSide = maxSide, highRecall = highRecall, fastRegion = inspectControls != null && !fullCheck,
                    ).first
                }.getOrDefault(emptyList())
            } else {
                val w = bmp.width
                val h = bmp.height
                val hSpan = (h - 1).coerceAtLeast(1).toFloat()
                val y0 = ((vp.top / 999f) * hSpan).roundToInt().coerceIn(0, (h - 24).coerceAtLeast(0))
                val y1 = (((vp.top + vp.height * 0.72f) / 999f) * hSpan).roundToInt().coerceIn((y0 + 24).coerceAtMost(h), h)
                val cropH = (y1 - y0).coerceAtLeast(1)
                val crop = if (cropH >= 2) runCatching { Bitmap.createBitmap(bmp, 0, y0, w, cropH) }.getOrNull() else null
                if (crop != null) {
                    try {
                        val raw = runCatching {
                            SolVisionEngine.analyzeOcrBoxes(crop, maxSide = maxSide, highRecall = highRecall).first
                        }.getOrDefault(emptyList())
                        val cropSpanH = (cropH - 1).coerceAtLeast(1).toFloat()
                        raw.map { b ->
                            val fullTop = (((y0 + (b.topNorm / 999f) * cropSpanH) / hSpan) * 999f)
                                .roundToInt().coerceIn(0, 998)
                            val fullBot = (((y0 + (b.bottomNorm / 999f) * cropSpanH) / hSpan) * 999f)
                                .roundToInt().coerceIn(fullTop + 1, 999)
                            val fullY = (((y0 + (b.yNorm / 999f) * cropSpanH) / hSpan) * 999f)
                                .roundToInt().coerceIn(0, 999)
                            b.copy(
                                yNorm = fullY,
                                topNorm = fullTop,
                                bottomNorm = fullBot,
                                centerYFrac = fullY / 999f,
                            )
                        }
                    } finally {
                        if (!crop.isRecycled) crop.recycle()
                    }
                } else {
                    runCatching {
                        SolVisionEngine.analyzeOcrBoxes(bmp, maxSide = maxSide, highRecall = highRecall).first
                    }.getOrDefault(emptyList())
                }
            }
            parseHud(boxes, stopKeywords) to boxes
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    private fun parseHud(boxes: List<OcrBox>, stopKeywords: List<String>): HudSnapshot {
        if (boxes.isEmpty()) return HudSnapshot()
        val joined = boxes.joinToString(" | ") { it.text.trim() }
        val health = HEALTH_REGEX.find(joined)?.groupValues?.getOrNull(1)?.toFloatOrNull()
        val remaining = REMAINING_REGEX.find(joined)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val ammoMatch = AMMO_REGEX.find(joined)
        val ammoCur = ammoMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
        val ammoMax = ammoMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
        val clips = CLIPS_REGEX.find(joined)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val bossHealth = BOSS_HEALTH_REGEX.find(joined)?.groupValues?.getOrNull(1)?.toFloatOrNull()
        val weaponHint = boxes.firstOrNull { b ->
            val t = b.text.lowercase()
            t.contains("pistol") || t.contains("rifle") || t.contains("shotgun") || t.contains("smg") || t.contains("gun")
        }?.text.orEmpty()
        val respawning = joined.contains("Respawning", ignoreCase = true) ||
            joined.contains("You Died", ignoreCase = true) ||
            joined.contains("复活中")
        val noWeapon = joined.contains("No Weapon", ignoreCase = true) || joined.contains("Delivery in", ignoreCase = true)
        val resumeBox = boxes.firstOrNull {
            it.text.equals("Resume", ignoreCase = true) || it.text.equals("继续游戏", ignoreCase = true)
        }
        val pauseMenu = joined.contains("Pause Menu", ignoreCase = true) || joined.contains("暂停") || resumeBox != null
        val nextBox = boxes.firstOrNull {
            it.text.equals("Next", ignoreCase = true) || it.text.equals("下一步", ignoreCase = true)
        }
        val retryBox = boxes.firstOrNull { b ->
            val t = b.text.trim()
            t.equals("Play Again", ignoreCase = true) || t.equals("Try Again", ignoreCase = true) ||
                t.equals("Retry", ignoreCase = true) || t == "再来一局" || t == "重新开始"
        }
        val matchedStop = stopKeywords.firstOrNull { kw ->
            joined.contains(kw, ignoreCase = true) && !(kw.equals("You Died", ignoreCase = true) && respawning)
        }
        val hasDialogueNext = nextBox != null && health == null && remaining == null && ammoCur == null && bossHealth == null
        val hasCombatHud = !hasDialogueNext &&
            (health != null || remaining != null || ammoCur != null || bossHealth != null || noWeapon || respawning)
        val hasMobaHud = MOBA_HUD_REGEX.containsMatchIn(joined)
        val hasRunnerHud = RUNNER_HUD_REGEX.containsMatchIn(joined)
        val hasRhythmHud = RHYTHM_HUD_REGEX.containsMatchIn(joined)
        return HudSnapshot(
            rawText = joined.take(260),
            health = health,
            remaining = remaining,
            ammoCur = ammoCur,
            ammoMax = ammoMax,
            clips = clips,
            bossHealth = bossHealth,
            weaponHint = weaponHint,
            matchedStopKeyword = matchedStop,
            respawning = respawning,
            noWeapon = noWeapon,
            pauseMenu = pauseMenu,
            resumeX = resumeBox?.xNorm ?: -1,
            resumeY = resumeBox?.yNorm ?: -1,
            nextDialogueX = if (hasDialogueNext) nextBox?.xNorm ?: -1 else -1,
            nextDialogueY = if (hasDialogueNext) nextBox?.yNorm ?: -1 else -1,
            retryX = retryBox?.xNorm ?: -1,
            retryY = retryBox?.yNorm ?: -1,
            hasCombatHud = hasCombatHud,
            hasMobaHud = hasMobaHud,
            hasRunnerHud = hasRunnerHud,
            hasRhythmHud = hasRhythmHud,
        )
    }

    private fun mergeHud(prev: HudSnapshot, fresh: HudSnapshot): HudSnapshot = HudSnapshot(
        rawText = fresh.rawText.ifBlank { prev.rawText },
        health = fresh.health ?: prev.health,
        remaining = fresh.remaining ?: prev.remaining,
        ammoCur = fresh.ammoCur ?: prev.ammoCur,
        ammoMax = fresh.ammoMax ?: prev.ammoMax,
        clips = fresh.clips ?: prev.clips,
        bossHealth = fresh.bossHealth,
        weaponHint = fresh.weaponHint.ifBlank { prev.weaponHint },
        matchedStopKeyword = fresh.matchedStopKeyword ?: prev.matchedStopKeyword,
        respawning = fresh.respawning,
        noWeapon = fresh.noWeapon,
        pauseMenu = fresh.pauseMenu,
        resumeX = fresh.resumeX,
        resumeY = fresh.resumeY,
        nextDialogueX = fresh.nextDialogueX,
        nextDialogueY = fresh.nextDialogueY,
        retryX = fresh.retryX,
        retryY = fresh.retryY,
        hasCombatHud = fresh.hasCombatHud || prev.hasCombatHud,
        hasMobaHud = fresh.hasMobaHud || prev.hasMobaHud,
        hasRunnerHud = fresh.hasRunnerHud || prev.hasRunnerHud,
        hasRhythmHud = fresh.hasRhythmHud || prev.hasRhythmHud,
    )

    private fun formatReport(
        elapsedMs: Long,
        frames: Int,
        locks: Int,
        coasts: Int,
        firingTicks: Int,
        stuckAvoids: Int,
        reloads: Int,
        switches: Int,
        respawns: Int,
        menuClicks: Int,
        yawSign: Float,
        liveSens: Float,
        startHud: HudSnapshot,
        endHud: HudSnapshot,
        stopReason: String,
        genre: GameGenre = GameGenre.FPS,
    ): String {
        val fps = if (elapsedMs > 0) (frames * 1000f / elapsedMs) else 0f
        return buildString {
            appendLine("[通用实时游戏引擎 · ${genre.wireName} 60Hz 单步闭环报告]")
            appendLine("- 结束状态：$stopReason | 耗时：${elapsedMs}ms | 帧率：${"%.1f".format(fps)} FPS ($frames 帧)")
            appendLine("- 物理标定：yawSign=$yawSign | 灵敏度=${"%.2f".format(liveSens)} | 自动过菜单=$menuClicks 次")
            appendLine("- 战况动作：锁敌=$locks 帧（惯性续航=$coasts）| 持续开火=$firingTicks 帧 | 避障跳脱=$stuckAvoids | 换弹=$reloads | 切枪=$switches | 复活=$respawns")
            if (startHud.rawText.isNotBlank()) {
                appendLine("- 开战 HUD：HP=${startHud.health ?: "?"} Rem=${startHud.remaining ?: "?"} Ammo=${startHud.ammoCur ?: "?"}/${startHud.ammoMax ?: "?"}")
            }
            if (endHud.rawText.isNotBlank()) {
                appendLine("- 终态 HUD：HP=${endHud.health ?: "?"} Rem=${endHud.remaining ?: "?"} Ammo=${endHud.ammoCur ?: "?"}/${endHud.ammoMax ?: "?"} Boss=${endHud.bossHealth ?: "-"}")
                appendLine("- 终态 OCR：${endHud.rawText}")
            }
        }.trim()
    }
}
