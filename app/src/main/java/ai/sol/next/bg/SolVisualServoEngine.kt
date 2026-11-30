/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.bg

import ai.sol.next.core.graph.MultiTouchTrack
import ai.sol.next.core.graph.RealtimePlayParams
import ai.sol.next.kernel.SolNativeKernel
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.vision.OcrBox
import ai.sol.next.vision.SolVisionEngine
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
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

    private data class YawCalibration(val yawSign: Float, val pitchSign: Float, val sensitivity: Float)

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

    private data class MobaLayout(
        val vp: SolNativeKernel.ViewportRect,
        val joyX: Float,
        val joyY: Float,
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

    suspend fun run(
        vd: SolVirtualDisplay,
        config: Config,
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

        vd.setReflexMode(true)
        delay(60L)

        var initFrame: Bitmap? = null
        var initFrameOwned = false
        try {
            // 1. Acquire first live GPU frame safely (ZERO bitmap leak on owned fallback copies!)
            for (attempt in 0 until 25) {
                val preview = vd.peekLivePreviewImmutable()
                val cand: Bitmap?
                val owned: Boolean
                if (preview != null) {
                    cand = preview
                    owned = false
                } else {
                    cand = vd.latestFullBitmapCopy()
                    owned = cand != null
                }
                if (cand != null) {
                    val probeVp = SolNativeKernel.detectActiveViewport(cand)
                    if (probeVp.width >= 180f && probeVp.height >= 120f) {
                        initFrame = cand
                        initFrameOwned = owned
                        break
                    } else if (owned && !cand.isRecycled) {
                        cand.recycle()
                    }
                }
                delay(120L)
            }
            val firstBmp = initFrame
                ?: return@withContext "统一视动主神经未能获取后台屏画面，请确认目标应用已启动。"

            var vp = SolNativeKernel.detectActiveViewport(firstBmp)
            if (initFrameOwned && !firstBmp.isRecycled) {
                firstBmp.recycle()
                initFrame = null
                initFrameOwned = false
            }

            // 2. End-to-End 1-Step Menu / Matchmaking / Intro-Dialogue Reflex (Chinese + English!)
            var initOcr = runHudAndButtonScan(vd, vp, stopKeywords, fullViewport = true)
            var menuClicks = 0
            val preCombatDeadline = minOf(deadline, SystemClock.elapsedRealtime() + 12_000L)
            while (!initOcr.first.hasCombatHud &&
                !initOcr.first.hasMobaHud &&
                !initOcr.first.hasRunnerHud &&
                !initOcr.first.hasRhythmHud &&
                initOcr.first.matchedStopKeyword == null &&
                SystemClock.elapsedRealtime() < preCombatDeadline
            ) {
                val tapTarget = pickMenuTarget(initOcr.second, menuKeywords, config.autoRetry)
                if (tapTarget != null) {
                    Log.i(TAG, "1-Step Menu Reflex -> tap '${tapTarget.text}' @(${tapTarget.xNorm},${tapTarget.yNorm})")
                    vd.injectTapNorm(tapTarget.xNorm, tapTarget.yNorm)
                    menuClicks++
                    delay(460L)
                } else {
                    // No menu text left -> gameplay canvas is likely already live!
                    break
                }
                vd.peekLivePreviewImmutable()?.let { fresh ->
                    vp = SolNativeKernel.detectActiveViewport(fresh)
                }
                initOcr = runHudAndButtonScan(vd, vp, stopKeywords, fullViewport = true)
            }

            vd.peekLivePreviewImmutable()?.let { fresh -> vp = SolNativeKernel.detectActiveViewport(fresh) }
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
                GameGenre.FPS -> runFpsServo(vd, config, vp, pkgKey, initOcr, stopKeywords, startedAt, deadline, menuClicks)
                GameGenre.MOBA_ARPG -> runMobaArpgServo(vd, config, vp, initOcr, stopKeywords, menuKeywords, startedAt, deadline, menuClicks)
                GameGenre.ARCADE_RUNNER -> runArcadeRunnerServo(vd, config, vp, initOcr, stopKeywords, menuKeywords, startedAt, deadline, menuClicks)
                GameGenre.TAP_RHYTHM -> runTapRhythmServo(vd, config, vp, initOcr, stopKeywords, menuKeywords, startedAt, deadline, menuClicks)
            }
        } finally {
            if (initFrameOwned && initFrame != null && !initFrame.isRecycled) {
                initFrame.recycle()
            }
            vd.setReflexFrameListener(null)
            vd.releaseTouchFrame()
            vd.setReflexMode(false)
        }
    }

    // =========================================================================
    // CONTROLLER 1: 60Hz FPS / 3D Shooter (Rust UnifiedNerve + Nyquist Cal)
    // =========================================================================
    private suspend fun runFpsServo(
        vd: SolVirtualDisplay,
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
        val layout = buildLayout(vp, config)
        refineButtonCoords(layout, initOcr.second, config)
        val initialHud = initOcr.first
        val hudRef = AtomicReference(initialHud)
        val stopRequested = AtomicBoolean(false)
        val stopTextHit = AtomicReference<String?>(null)
        var hudMonitorJob: Job? = null
        var nerveHandle = 0L
        val nerveLock = Any()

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
                weaponSwitches += ensureBestAutoWeapon(vd, layout, stopKeywords, hudRef.get()) { u ->
                    hudRef.set(mergeHud(hudRef.get(), u))
                }
            }

            val cachedCal = verifiedCalCache[pkgKey]
            val useDedicatedFireBtn = fireMode == "tap_button" && config.fireX in 0..999 && config.fireY in 0..999
            val cfg20 = floatArrayOf(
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
            )
            nerveHandle = SolNativeKernel.createUnifiedNerve(cfg20)
            if (nerveHandle == 0L) {
                return "统一视动主神经初始化失败（native library unavailable）。"
            }

            var finalYawSign = cachedCal?.yawSign ?: -1f
            var finalPitchSign = cachedCal?.pitchSign ?: 1f
            var finalLiveSens = cachedCal?.sensitivity ?: 0.44f
            var loggedCal = cachedCal != null

            coroutineScope {
                hudMonitorJob = launch(Dispatchers.IO) {
                    while (isActive && !stopRequested.get() && SystemClock.elapsedRealtime() < deadline) {
                        val (scan, boxes) = runHudAndButtonScan(vd, vp, stopKeywords, fullViewport = false)
                        refineButtonCoords(layout, boxes, config)
                        synchronized(nerveLock) {
                            if (nerveHandle != 0L) {
                                SolNativeKernel.updateUnifiedNerveButtons(nerveHandle, layout.jumpX.toFloat(), layout.jumpY.toFloat())
                            }
                        }
                        hudRef.set(mergeHud(hudRef.get(), scan))
                        if (scan.matchedStopKeyword != null) {
                            stopTextHit.set(scan.matchedStopKeyword)
                            stopRequested.set(true)
                            break
                        }
                        delay(900L)
                    }
                }

                val out17 = FloatArray(17)
                var lastTickAt = SystemClock.elapsedRealtime()
                var lastActionTapAt = 0L
                var lastRespawnSeen = false
                var continuousFireMs = 0L
                var emptyReloadStrikes = 0
                var autoWeaponUpgrades = 0

                fun stepNerveInline(curBmp: Bitmap?, sameFrame: Boolean) {
                    synchronized(nerveLock) {
                        if (nerveHandle == 0L || stopRequested.get()) return
                        val tickStart = SystemClock.elapsedRealtime()
                        if (tickStart >= deadline) {
                            stopRequested.set(true)
                            return
                        }
                        val dtMs = (tickStart - lastTickAt).coerceIn(8L, 60L)
                        lastTickAt = tickStart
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
                                    pulseX = layout.prevWeaponX.toFloat(); pulseY = layout.prevWeaponY.toFloat()
                                    weaponSwitches++
                                    autoWeaponUpgrades++
                                    lastActionTapAt = tickStart + 700L
                                }
                                !hud.respawning && !hud.noWeapon && fireMode != "track_only" && hud.ammoCur == 0 -> {
                                    if (hud.clips == 0 || emptyReloadStrikes >= 2) {
                                        pulseX = layout.prevWeaponX.toFloat(); pulseY = layout.prevWeaponY.toFloat()
                                        weaponSwitches++
                                        emptyReloadStrikes = 0
                                    } else {
                                        pulseX = layout.reloadX.toFloat(); pulseY = layout.reloadY.toFloat()
                                        reloads++
                                        emptyReloadStrikes++
                                    }
                                    continuousFireMs = 0L
                                    lastActionTapAt = tickStart + 550L
                                }
                                !hud.respawning && !hud.noWeapon && fireMode != "track_only" && continuousFireMs >= 5_800L -> {
                                    pulseX = layout.reloadX.toFloat(); pulseY = layout.reloadY.toFloat()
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
                            sameFrame = sameFrame || curBmp == null,
                            dtMs = dtMs.toFloat(),
                            hudFlags = flags,
                            extPulseX = pulseX,
                            extPulseY = pulseY,
                            out16 = out17,
                        )
                        if (!ok) return

                        vd.commitTouchFrameNorm(
                            activeMask = out17[0].roundToInt(),
                            p0x = out17[1],
                            p0y = out17[2],
                            p1x = out17[3],
                            p1y = out17[4],
                            p2x = out17[5],
                            p2y = out17[6],
                        )

                        if (!sameFrame && curBmp != null) framesProcessed++
                        val isCal = out17[7] >= 0.5f
                        finalYawSign = out17[8]
                        finalLiveSens = out17[9]
                        finalPitchSign = out17[16]
                        if (isCal && !loggedCal) {
                            loggedCal = true
                            verifiedCalCache[pkgKey] = YawCalibration(finalYawSign, finalPitchSign, finalLiveSens)
                        }
                        if (out17[10] >= 0.99f) targetLocks++
                        else if (out17[10] >= 0.45f) coastFrames++
                        if (out17[11] >= 0.5f) {
                            firingTicks++
                            continuousFireMs += dtMs
                        }
                        if (out17[15] >= 0.5f) stuckAvoids++
                    }
                }

                vd.setReflexFrameListener { freshBmp -> stepNerveInline(freshBmp, sameFrame = false) }
                try {
                    while (currentCoroutineContext().isActive && !stopRequested.get() && SystemClock.elapsedRealtime() < deadline) {
                        delay(16L)
                        if (SystemClock.elapsedRealtime() - lastTickAt >= 18L) {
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
            val finalScan = runHudAndButtonScan(vd, vp, stopKeywords, fullViewport = true).first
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
            vd.releaseTouchFrame()
            synchronized(nerveLock) {
                if (nerveHandle != 0L) {
                    SolNativeKernel.destroyUnifiedNerve(nerveHandle)
                    nerveHandle = 0L
                }
            }
        }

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
            yawSign = verifiedCalCache[pkgKey]?.yawSign ?: -1f,
            liveSens = verifiedCalCache[pkgKey]?.sensitivity ?: 0.44f,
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
        config: Config,
        vp: SolNativeKernel.ViewportRect,
        initOcr: Pair<HudSnapshot, List<OcrBox>>,
        stopKeywords: List<String>,
        menuKeywords: List<String>,
        startedAt: Long,
        deadline: Long,
        menuClicks: Int,
    ): String {
        val layout = buildMobaLayout(vp, config, initOcr.second)
        val hudRef = AtomicReference(initOcr.first)
        val stopRequested = AtomicBoolean(false)
        val stopTextHit = AtomicReference<String?>(null)
        val pendingMenuTap = AtomicReference<Pair<Float, Float>?>(null)
        var hudMonitorJob: Job? = null

        var framesProcessed = 0
        var targetLocks = 0
        var skillCasts = 0
        var hazardDodges = 0
        var healsTriggered = 0
        var stopReason = "BUDGET_COMPLETE"

        val gridCols = 18
        val gridRows = 10
        val prevLuma = IntArray(gridCols * gridRows) { -1 }
        var smoothDirX = 0.72f
        var smoothDirY = -0.55f // Default MOBA lane advance toward enemy top-right nexus
        var skillIdx = 0
        var lastSkillCastAt = 0L
        var lastDashAt = 0L
        var lastHealAt = 0L
        var orbitSign = 1f
        var lastOrbitFlipAt = startedAt

        val lock = Any()

        try {
            coroutineScope {
                hudMonitorJob = launch(Dispatchers.IO) {
                    while (isActive && !stopRequested.get() && SystemClock.elapsedRealtime() < deadline) {
                        val (scan, boxes) = runHudAndButtonScan(vd, vp, stopKeywords, fullViewport = true)
                        refineMobaLayout(layout, boxes, config)
                        hudRef.set(mergeHud(hudRef.get(), scan))
                        if (scan.matchedStopKeyword != null) {
                            stopTextHit.set(scan.matchedStopKeyword)
                            stopRequested.set(true)
                            break
                        }
                        val menuBtn = pickMenuTarget(boxes, menuKeywords, config.autoRetry)
                        if (menuBtn != null && !scan.hasMobaHud) {
                            pendingMenuTap.set(menuBtn.xNorm.toFloat() to menuBtn.yNorm.toFloat())
                        }
                        delay(850L)
                    }
                }

                vd.setReflexFrameListener { bmp ->
                    synchronized(lock) {
                        if (stopRequested.get() || bmp.isRecycled) return@synchronized
                        val now = SystemClock.elapsedRealtime()
                        if (now >= deadline) {
                            stopRequested.set(true)
                            return@synchronized
                        }
                        framesProcessed++

                        // Check pending menu/popup tap first
                        val menuPt = pendingMenuTap.getAndSet(null)
                        if (menuPt != null) {
                            vd.commitTouchFrameNorm(0b001, menuPt.first, menuPt.second, -1f, -1f, -1f, -1f)
                            return@synchronized
                        }

                        val bw = bmp.width
                        val bh = bmp.height
                        if (bw < 32 || bh < 32) return@synchronized

                        var enemyWeightedX = 0f
                        var enemyWeightedY = 0f
                        var enemyWeight = 0f
                        var hazardX = 0f
                        var hazardY = 0f
                        var hazardScore = 0f
                        var heroGreenPx = 0
                        var heroHpSamples = 0

                        val x0Px = ((vp.left / 999f) * bw).roundToInt().coerceIn(0, bw - 1)
                        val y0Px = ((vp.top / 999f) * bh).roundToInt().coerceIn(0, bh - 1)
                        val spanW = ((vp.width / 999f) * bw).roundToInt().coerceIn(16, bw - x0Px)
                        val spanH = ((vp.height / 999f) * bh).roundToInt().coerceIn(16, bh - y0Px)

                        for (gy in 0 until gridRows) {
                            val fy = (gy + 0.5f) / gridRows
                            val py = (y0Px + (fy * spanH).toInt()).coerceIn(0, bh - 1)
                            for (gx in 0 until gridCols) {
                                val fx = (gx + 0.5f) / gridCols
                                // Mask joystick (bottom-left), skill fan (bottom-right), minimap (top-left)
                                if (fx < 0.25f && fy > 0.55f) continue
                                if (fx > 0.62f && fy > 0.52f) continue
                                if (fx < 0.24f && fy < 0.28f) continue
                                val px = (x0Px + (fx * spanW).toInt()).coerceIn(0, bw - 1)
                                val argb = bmp.getPixel(px, py)
                                val r = Color.red(argb)
                                val g = Color.green(argb)
                                val b = Color.blue(argb)
                                val luma = (r * 77 + g * 150 + b * 29) shr 8
                                val cellIdx = gy * gridCols + gx
                                val prev = prevLuma[cellIdx]
                                prevLuma[cellIdx] = luma
                                val motion = if (prev >= 0) abs(luma - prev) else 0

                                // Enemy crimson HP bar / red highlight cluster
                                val isEnemyRed = r > 175 && r - g > 65 && r - b > 65
                                // Bright orange/red ground danger telegraph near hero center
                                val nearCenter = fx in 0.36f..0.64f && fy in 0.36f..0.66f
                                val isHazardTelegraph = nearCenter && r > 195 && g < 130 && b < 75 && (r - b) > 110
                                if (isHazardTelegraph) {
                                    hazardScore += 1f
                                    hazardX += (fx - 0.5f)
                                    hazardY += (fy - 0.5f)
                                }
                                // Hero HP bar region (slightly above center hero sprite)
                                if (fx in 0.44f..0.56f && fy in 0.34f..0.46f) {
                                    heroHpSamples++
                                    if (g > r + 28 && g > b + 20 && g > 110) heroGreenPx++
                                }

                                val cellScore = (if (isEnemyRed) 3.5f else 0f) + (if (motion > 28) motion / 45f else 0f)
                                if (cellScore > 0.9f) {
                                    enemyWeightedX += (fx - 0.5f) * cellScore
                                    enemyWeightedY += (fy - 0.5f) * cellScore
                                    enemyWeight += cellScore
                                }
                            }
                        }

                        val lowHp = heroHpSamples >= 4 && heroGreenPx == 0 && (now - startedAt) > 2_000L
                        val hazardAlert = hazardScore >= 2.0f
                        val hasEnemy = enemyWeight >= 3.2f
                        if (hasEnemy) targetLocks++
                        if (now - lastOrbitFlipAt >= 2_400L) {
                            orbitSign = -orbitSign
                            lastOrbitFlipAt = now
                        }

                        // Compute desired left-thumb joystick unit direction (dx, dy)
                        var targetDx: Float
                        var targetDy: Float
                        when {
                            hazardAlert -> {
                                // Steer orthogonally + away from red/orange telegraph hazard ring!
                                val hLen = hypot(hazardX.toDouble(), hazardY.toDouble()).toFloat().coerceAtLeast(0.05f)
                                targetDx = (-hazardX / hLen) * 0.75f + (-hazardY / hLen) * 0.65f * orbitSign
                                targetDy = (-hazardY / hLen) * 0.75f + (hazardX / hLen) * 0.65f * orbitSign
                                hazardDodges++
                            }
                            lowHp -> {
                                // Retreat toward bottom-left friendly turret/base
                                targetDx = -0.78f
                                targetDy = 0.62f
                            }
                            hasEnemy -> {
                                val ex = enemyWeightedX / enemyWeight
                                val ey = enemyWeightedY / enemyWeight
                                val dist = hypot(ex.toDouble(), ey.toDouble()).toFloat().coerceAtLeast(0.01f)
                                if (dist < 0.14f) {
                                    // Optimal kite orbit around close-range enemy
                                    targetDx = (-ey / dist) * orbitSign * 0.85f - (ex / dist) * 0.35f
                                    targetDy = (ex / dist) * orbitSign * 0.85f - (ey / dist) * 0.35f
                                } else {
                                    targetDx = ex / dist
                                    targetDy = ey / dist
                                }
                            }
                            else -> {
                                // Roam/push lane gently with sinusoidal weave so hero never stalls
                                val wave = sin((now - startedAt) / 1_400.0).toFloat()
                                targetDx = 0.72f
                                targetDy = -0.45f + wave * 0.35f
                            }
                        }

                        val len = hypot(targetDx.toDouble(), targetDy.toDouble()).toFloat().coerceAtLeast(0.001f)
                        smoothDirX = smoothDirX * 0.68f + (targetDx / len) * 0.32f
                        smoothDirY = smoothDirY * 0.68f + (targetDy / len) * 0.32f
                        val p0x = (layout.joyX + smoothDirX * layout.joyRx).coerceIn(vp.left + 8f, vp.right - 8f)
                        val p0y = (layout.joyY + smoothDirY * layout.joyRy).coerceIn(vp.top + 8f, vp.bottom - 8f)

                        // Finger 1: Adaptive Right-Thumb Attack & Skill Combo Rotation
                        var mask = 0b001 // Finger 0 (left joystick) always smooth & continuous
                        var p1x = layout.attackX
                        var p1y = layout.attackY
                        val cyclePhase = (now - startedAt) % 190L
                        val castSkillNow = hasEnemy && layout.skills.isNotEmpty() && (now - lastSkillCastAt >= 1_050L)
                        if (castSkillNow) {
                            val sk = layout.skills[skillIdx % layout.skills.size]
                            skillIdx++
                            lastSkillCastAt = now
                            skillCasts++
                            // Aim skill slightly toward enemy vector for directional skillshots!
                            p1x = (sk.first + smoothDirX * 26f).coerceIn(vp.left + 8f, vp.right - 8f)
                            p1y = (sk.second + smoothDirY * 26f).coerceIn(vp.top + 8f, vp.bottom - 8f)
                            mask = mask or 0b010
                        } else if (hasEnemy && cyclePhase < 120L) {
                            // Rapid basic-attack pulse while moving!
                            p1x = layout.attackX
                            p1y = layout.attackY
                            mask = mask or 0b010
                        }

                        // Finger 2: Reactive Dash/Flash on hazard OR Heal on low HP!
                        var p2x = -1f
                        var p2y = -1f
                        if (hazardAlert && now - lastDashAt >= 2_500L) {
                            lastDashAt = now
                            p2x = layout.dashX
                            p2y = layout.dashY
                            mask = mask or 0b100
                        } else if (lowHp && now - lastHealAt >= 3_500L) {
                            lastHealAt = now
                            healsTriggered++
                            p2x = layout.healX
                            p2y = layout.healY
                            mask = mask or 0b100
                        }

                        vd.commitTouchFrameNorm(mask, p0x, p0y, p1x, p1y, p2x, p2y)
                    }
                }

                try {
                    while (currentCoroutineContext().isActive && !stopRequested.get() && SystemClock.elapsedRealtime() < deadline) {
                        delay(32L)
                    }
                } finally {
                    vd.setReflexFrameListener(null)
                    stopRequested.set(true)
                    hudMonitorJob?.cancel()
                }
            }
            stopTextHit.get()?.let { stopReason = "STOP_TEXT_MATCHED:$it" }
        } catch (t: Throwable) {
            Log.w(TAG, "MOBA/ARPG servo ended with ${t.javaClass.simpleName}: ${t.message}")
            stopReason = "ERROR:${t.javaClass.simpleName}"
        } finally {
            vd.setReflexFrameListener(null)
            stopRequested.set(true)
            hudMonitorJob?.cancel()
            vd.releaseTouchFrame()
        }

        val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
        val fps = framesProcessed * 1000f / elapsed
        return buildString {
            appendLine("[通用实时游戏引擎 · MOBA/ARPG 双指60Hz闭环报告]")
            appendLine("- 结束状态：$stopReason | 耗时：${elapsed}ms | 帧率：${"%.1f".format(fps)} FPS ($framesProcessed 帧)")
            appendLine("- 实战操作：锁敌走位=$targetLocks 帧 | 技能连招=$skillCasts 次 | 红圈闪避=$hazardDodges 次 | 低血治疗=$healsTriggered 次 | 自动过菜单=$menuClicks 次")
            hudRef.get().rawText.takeIf { it.isNotBlank() }?.let { appendLine("- 终态 OCR：$it") }
        }.trim()
    }

    // =========================================================================
    // CONTROLLER 3: 60Hz Arcade Runner / Racing 3-Lane Obstacle & Drift Engine
    // (地铁跑酷 / QQ飞车 / 躲避类横竖屏游戏)
    // =========================================================================
    private suspend fun runArcadeRunnerServo(
        vd: SolVirtualDisplay,
        config: Config,
        vp: SolNativeKernel.ViewportRect,
        initOcr: Pair<HudSnapshot, List<OcrBox>>,
        stopKeywords: List<String>,
        menuKeywords: List<String>,
        startedAt: Long,
        deadline: Long,
        menuClicks: Int,
    ): String {
        val isLandscapeRacer = vp.width > vp.height * 1.15f
        val hudRef = AtomicReference(initOcr.first)
        val stopRequested = AtomicBoolean(false)
        val stopTextHit = AtomicReference<String?>(null)
        var hudMonitorJob: Job? = null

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

        val prevBand = IntArray(3 * 6) { -1 }
        val customBtns = parseCustomCoords(config.skillCoords)
        val lock = Any()

        try {
            coroutineScope {
                hudMonitorJob = launch(Dispatchers.IO) {
                    while (isActive && !stopRequested.get() && SystemClock.elapsedRealtime() < deadline) {
                        val (scan, boxes) = runHudAndButtonScan(vd, vp, stopKeywords, fullViewport = true)
                        hudRef.set(mergeHud(hudRef.get(), scan))
                        if (scan.matchedStopKeyword != null) {
                            stopTextHit.set(scan.matchedStopKeyword)
                            stopRequested.set(true)
                            break
                        }
                        if (config.autoRetry && scan.retryX in 0..999) {
                            vd.injectTapNorm(scan.retryX, scan.retryY)
                        } else {
                            val menuBtn = pickMenuTarget(boxes, menuKeywords, config.autoRetry)
                            if (menuBtn != null && !scan.hasRunnerHud) {
                                vd.injectTapNorm(menuBtn.xNorm, menuBtn.yNorm)
                            }
                        }
                        delay(850L)
                    }
                }

                vd.setReflexFrameListener { bmp ->
                    synchronized(lock) {
                        if (stopRequested.get() || bmp.isRecycled) return@synchronized
                        val now = SystemClock.elapsedRealtime()
                        if (now >= deadline) {
                            stopRequested.set(true)
                            return@synchronized
                        }
                        framesProcessed++

                        // Complete any in-flight reactive swipe cleanly across 3-5 frames
                        if (now < swipeActiveUntil) {
                            val t = ((now - swipeStartAt).toFloat() / (swipeActiveUntil - swipeStartAt).coerceAtLeast(1L)).coerceIn(0f, 1f)
                            val cx = swX1 + (swX2 - swX1) * t
                            val cy = swY1 + (swY2 - swY1) * t
                            vd.commitTouchFrameNorm(0b001, cx, cy, -1f, -1f, -1f, -1f)
                            return@synchronized
                        } else if (swipeActiveUntil > 0L) {
                            swipeActiveUntil = 0L
                            vd.commitTouchFrameNorm(0, -1f, -1f, -1f, -1f, -1f, -1f)
                        }

                        val bw = bmp.width
                        val bh = bmp.height
                        if (bw < 32 || bh < 32) return@synchronized
                        val x0Px = ((vp.left / 999f) * bw).roundToInt().coerceIn(0, bw - 1)
                        val y0Px = ((vp.top / 999f) * bh).roundToInt().coerceIn(0, bh - 1)
                        val spanW = ((vp.width / 999f) * bw).roundToInt().coerceIn(16, bw - x0Px)
                        val spanH = ((vp.height / 999f) * bh).roundToInt().coerceIn(16, bh - y0Px)

                        // Compute 3-lane obstacle contrast + motion energy in look-ahead band (y=26%..66%)
                        val laneDanger = FloatArray(3)
                        var topBandDanger = 0f
                        var lowBandDanger = 0f

                        for (lane in 0 until 3) {
                            val fxCenter = 0.22f + lane * 0.28f
                            for (row in 0 until 6) {
                                val fy = 0.26f + row * 0.075f
                                val px = (x0Px + (fxCenter * spanW).toInt()).coerceIn(2, bw - 3)
                                val py = (y0Px + (fy * spanH).toInt()).coerceIn(2, bh - 3)
                                val c0 = bmp.getPixel(px, py)
                                val cR = bmp.getPixel((px + 2).coerceAtMost(bw - 1), py)
                                val cD = bmp.getPixel(px, (py + 2).coerceAtMost(bh - 1))
                                val r = Color.red(c0); val g = Color.green(c0); val b = Color.blue(c0)
                                val luma = (r * 77 + g * 150 + b * 29) shr 8
                                val edge = abs(r - Color.red(cR)) + abs(g - Color.green(cR)) + abs(b - Color.blue(cR)) +
                                    abs(r - Color.red(cD)) + abs(g - Color.green(cD)) + abs(b - Color.blue(cD))
                                val idx = lane * 6 + row
                                val prev = prevBand[idx]
                                prevBand[idx] = luma
                                val motion = if (prev >= 0) abs(luma - prev) else 0
                                val warnColor = if (r > 180 && (r - b) > 75) 0.55f else 0f
                                val score = (edge / 180f) + (motion / 70f) + warnColor
                                laneDanger[lane] += score
                                if (row <= 1) topBandDanger += score
                                if (row >= 4) lowBandDanger += score
                            }
                        }

                        if (isLandscapeRacer) {
                            // Landscape racing: steer toward lowest-danger lane + periodic drift/nitro boost tap!
                            val bestLane = (0..2).minByOrNull { laneDanger[it] } ?: 1
                            var mask = 0
                            var p0x = -1f; var p0y = -1f
                            if (bestLane == 0) {
                                p0x = vp.left + vp.width * 0.10f
                                p0y = vp.top + vp.height * 0.78f
                                mask = mask or 0b001
                            } else if (bestLane == 2) {
                                p0x = vp.left + vp.width * 0.24f
                                p0y = vp.top + vp.height * 0.78f
                                mask = mask or 0b001
                            }
                            var p1x = -1f; var p1y = -1f
                            val boostBtn = customBtns.firstOrNull()
                                ?: ((vp.left + vp.width * 0.88f) to (vp.top + vp.height * 0.74f))
                            if (now - lastBoostAt >= 2_200L) {
                                lastBoostAt = now
                                boosts++
                                p1x = boostBtn.first
                                p1y = boostBtn.second
                                mask = mask or 0b010
                            }
                            vd.commitTouchFrameNorm(mask, p0x, p0y, p1x, p1y, -1f, -1f)
                        } else if (now - lastSwipeAt >= 210L) {
                            // Portrait 3-lane runner: reactive swipe left/right/jump/slide
                            val curD = laneDanger[currentLane]
                            val safestLane = (0..2).minByOrNull { laneDanger[it] } ?: currentLane
                            val cx = vp.left + vp.width * 0.50f
                            val cy = vp.top + vp.height * 0.62f
                            when {
                                curD > 6.8f && safestLane != currentLane && laneDanger[safestLane] + 1.1f < curD -> {
                                    val dir = if (safestLane > currentLane) 1 else -1
                                    currentLane = (currentLane + dir).coerceIn(0, 2)
                                    laneSwitches++
                                    swX1 = cx; swY1 = cy
                                    swX2 = (cx + dir * vp.width * 0.28f).coerceIn(vp.left + 20f, vp.right - 20f)
                                    swY2 = cy
                                    swipeStartAt = now
                                    swipeActiveUntil = now + 85L
                                    lastSwipeAt = now
                                    vd.commitTouchFrameNorm(0b001, swX1, swY1, -1f, -1f, -1f, -1f)
                                }
                                lowBandDanger > 12.5f && lowBandDanger > topBandDanger * 1.15f -> {
                                    jumps++
                                    swX1 = cx; swY1 = cy
                                    swX2 = cx; swY2 = (cy - vp.height * 0.22f).coerceIn(vp.top + 20f, vp.bottom - 20f)
                                    swipeStartAt = now
                                    swipeActiveUntil = now + 85L
                                    lastSwipeAt = now
                                    vd.commitTouchFrameNorm(0b001, swX1, swY1, -1f, -1f, -1f, -1f)
                                }
                                topBandDanger > 12.5f && lowBandDanger < 8.0f -> {
                                    slides++
                                    swX1 = cx; swY1 = cy
                                    swX2 = cx; swY2 = (cy + vp.height * 0.22f).coerceIn(vp.top + 20f, vp.bottom - 20f)
                                    swipeStartAt = now
                                    swipeActiveUntil = now + 85L
                                    lastSwipeAt = now
                                    vd.commitTouchFrameNorm(0b001, swX1, swY1, -1f, -1f, -1f, -1f)
                                }
                            }
                        }
                    }
                }

                try {
                    while (currentCoroutineContext().isActive && !stopRequested.get() && SystemClock.elapsedRealtime() < deadline) {
                        delay(24L)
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
            vd.releaseTouchFrame()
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
        config: Config,
        vp: SolNativeKernel.ViewportRect,
        initOcr: Pair<HudSnapshot, List<OcrBox>>,
        stopKeywords: List<String>,
        menuKeywords: List<String>,
        startedAt: Long,
        deadline: Long,
        menuClicks: Int,
    ): String {
        val zones = parseCustomCoords(config.skillCoords).ifEmpty {
            val jy = vp.top + vp.height * 0.80f
            listOf(
                (vp.left + vp.width * 0.18f) to jy,
                (vp.left + vp.width * 0.39f) to jy,
                (vp.left + vp.width * 0.61f) to jy,
                (vp.left + vp.width * 0.82f) to jy,
            )
        }.take(6)

        val hudRef = AtomicReference(initOcr.first)
        val stopRequested = AtomicBoolean(false)
        val stopTextHit = AtomicReference<String?>(null)
        var hudMonitorJob: Job? = null

        var framesProcessed = 0
        var totalHits = 0
        var multiChordHits = 0
        var stopReason = "BUDGET_COMPLETE"

        val baseEnergy = FloatArray(zones.size) { -1f }
        val lastHitAt = LongArray(zones.size)
        val lock = Any()

        try {
            coroutineScope {
                hudMonitorJob = launch(Dispatchers.IO) {
                    while (isActive && !stopRequested.get() && SystemClock.elapsedRealtime() < deadline) {
                        val (scan, boxes) = runHudAndButtonScan(vd, vp, stopKeywords, fullViewport = true)
                        hudRef.set(mergeHud(hudRef.get(), scan))
                        if (scan.matchedStopKeyword != null) {
                            stopTextHit.set(scan.matchedStopKeyword)
                            stopRequested.set(true)
                            break
                        }
                        val menuBtn = pickMenuTarget(boxes, menuKeywords, config.autoRetry)
                        if (menuBtn != null && !scan.hasRhythmHud) {
                            vd.injectTapNorm(menuBtn.xNorm, menuBtn.yNorm)
                        }
                        delay(900L)
                    }
                }

                vd.setReflexFrameListener { bmp ->
                    synchronized(lock) {
                        if (stopRequested.get() || bmp.isRecycled) return@synchronized
                        val now = SystemClock.elapsedRealtime()
                        if (now >= deadline) {
                            stopRequested.set(true)
                            return@synchronized
                        }
                        framesProcessed++
                        val bw = bmp.width
                        val bh = bmp.height
                        if (bw < 32 || bh < 32) return@synchronized

                        val triggered = ArrayList<Pair<Float, Float>>(3)
                        for (i in zones.indices) {
                            val (zx, zy) = zones[i]
                            val cx = ((zx / 999f) * (bw - 1)).roundToInt().coerceIn(4, bw - 5)
                            val cy = ((zy / 999f) * (bh - 1)).roundToInt().coerceIn(4, bh - 5)
                            var sumEnergy = 0f
                            for (dy in -3..3 step 3) {
                                for (dx in -3..3 step 3) {
                                    val c = bmp.getPixel(cx + dx, cy + dy)
                                    val r = Color.red(c); val g = Color.green(c); val b = Color.blue(c)
                                    val luma = (r * 77 + g * 150 + b * 29) shr 8
                                    val chroma = maxOf(r, g, b) - minOf(r, g, b)
                                    sumEnergy += luma + chroma * 0.7f
                                }
                            }
                            val energy = sumEnergy / 9f
                            val prev = baseEnergy[i]
                            if (prev < 0f) {
                                baseEnergy[i] = energy
                            } else {
                                val delta = abs(energy - prev)
                                baseEnergy[i] = prev * 0.88f + energy * 0.12f
                                if (delta >= 34f && now - lastHitAt[i] >= 75L) {
                                    lastHitAt[i] = now
                                    triggered += zx to zy
                                    totalHits++
                                }
                            }
                        }

                        if (triggered.isNotEmpty()) {
                            if (triggered.size >= 2) multiChordHits++
                            val p0 = triggered[0]
                            val p1 = triggered.getOrNull(1)
                            val p2 = triggered.getOrNull(2)
                            var mask = 0b001
                            if (p1 != null) mask = mask or 0b010
                            if (p2 != null) mask = mask or 0b100
                            vd.commitTouchFrameNorm(
                                mask,
                                p0.first, p0.second,
                                p1?.first ?: -1f, p1?.second ?: -1f,
                                p2?.first ?: -1f, p2?.second ?: -1f,
                            )
                        } else {
                            vd.commitTouchFrameNorm(0, -1f, -1f, -1f, -1f, -1f, -1f)
                        }
                    }
                }

                try {
                    while (currentCoroutineContext().isActive && !stopRequested.get() && SystemClock.elapsedRealtime() < deadline) {
                        delay(20L)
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
            vd.releaseTouchFrame()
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

        while (currentCoroutineContext().isActive && SystemClock.elapsedRealtime() < deadline) {
            val bmp = localVs?.peekLatestFrameCopy() ?: a11y?.captureRawBitmap()
            val boxes: List<OcrBox>
            val vp: SolNativeKernel.ViewportRect
            if (bmp != null) {
                frames++
                try {
                    vp = SolNativeKernel.detectActiveViewport(bmp)
                    boxes = runCatching { SolVisionEngine.analyzeOcrBoxes(bmp, maxSide = 720).first }.getOrDefault(emptyList())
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

            detectedGenre = detectGenre(config.genre, topPkgProvider().ifBlank { config.app }, vp, hud)

            val menuHit = pickMenuTarget(boxes, menuKeywords, config.autoRetry)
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
                    val ml = buildMobaLayout(vp, config, boxes)
                    val angle = ((stepIdx % 6) - 2.5) * 0.35 - 0.55
                    val jx = (ml.joyX + cos(angle).toFloat() * ml.joyRx).roundToInt().coerceIn(10, 989)
                    val jy = (ml.joyY + sin(angle).toFloat() * ml.joyRy).roundToInt().coerceIn(10, 989)
                    val sk = ml.skills[stepIdx % ml.skills.size]
                    val tracks = listOf(
                        MultiTouchTrack(ml.joyX.roundToInt(), ml.joyY.roundToInt(), jx, jy, startMs = 0L, endMs = 780L),
                        MultiTouchTrack(ml.attackX.roundToInt(), ml.attackY.roundToInt(), ml.attackX.roundToInt(), ml.attackY.roundToInt(), startMs = 80L, endMs = 240L),
                        MultiTouchTrack(sk.first.roundToInt(), sk.second.roundToInt(), sk.first.roundToInt(), sk.second.roundToInt(), startMs = 360L, endMs = 540L),
                    )
                    a11y.performMultiTouchNorm(tracks)
                    cycles++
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
        val custom = parseCustomCoords(config.skillCoords)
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
        boxes.firstOrNull { it.text.contains("普攻") || it.text.equals("攻击", true) || it.text.equals("Attack", true) }?.let {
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
            vd.injectTapNorm(layout.prevWeaponX, layout.prevWeaponY)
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
    ): Pair<HudSnapshot, List<OcrBox>> {
        // Always acquire an owned copy so concurrent preview recycling can never race with async ML Kit OCR!
        val bmp = if (fullViewport) {
            vd.latestFullBitmapCopy() ?: vd.latestPreviewBitmapCopy()
        } else {
            vd.latestPreviewBitmapCopy()
        } ?: return HudSnapshot() to emptyList()
        return try {
            val boxes = if (fullViewport) {
                runCatching { SolVisionEngine.analyzeOcrBoxes(bmp).first }.getOrDefault(emptyList())
            } else {
                val w = bmp.width
                val h = bmp.height
                val y0 = ((vp.top / 999f) * h).roundToInt().coerceIn(0, (h - 24).coerceAtLeast(0))
                val y1 = (((vp.top + vp.height * 0.72f) / 999f) * h).roundToInt().coerceIn(y0 + 24, h)
                val crop = runCatching { Bitmap.createBitmap(bmp, 0, y0, w, y1 - y0) }.getOrNull()
                if (crop != null) {
                    try {
                        val raw = runCatching { SolVisionEngine.analyzeOcrBoxes(crop).first }.getOrDefault(emptyList())
                        val yFrac0 = y0.toFloat() / h.coerceAtLeast(1)
                        val ySpanFrac = (y1 - y0).toFloat() / h.coerceAtLeast(1)
                        raw.map { b ->
                            val fullY = ((yFrac0 + (b.yNorm / 999f) * ySpanFrac) * 999f).roundToInt().coerceIn(0, 999)
                            b.copy(yNorm = fullY)
                        }
                    } finally {
                        if (!crop.isRecycled) crop.recycle()
                    }
                } else {
                    runCatching { SolVisionEngine.analyzeOcrBoxes(bmp).first }.getOrDefault(emptyList())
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
