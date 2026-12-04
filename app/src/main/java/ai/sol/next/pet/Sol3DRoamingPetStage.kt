/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.pet

import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolZeroBlindspotLocalizer
import ai.sol.next.i18n.solTr
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolTheme
import ai.sol.next.ui.theme.SolType
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Autonomous & Interactive 3D Companion Activities inspired by best-in-class Shimeji / Bongo Cat /
 * Oneko physics & state machines:
 *  - [ROAM_WALK]: Free roaming along the safe lower corridor & side margins with soft footprints
 *  - [PLAY_SOCCER]: Rigid-body bouncing 3D soccer ball chase, wind-up kick & pass-back with user
 *  - [DANCE]: Stage spotlight, musical notes, groove bounce & 3D sway
 *  - [PLAY_COMPUTER]: Holographic mini laptop with scrolling code & Bongo-Cat paw typing
 *  - [OPERATE_PHONE]: Glowing mini smartphone with animated paw taps, swipes & live task ripples
 *  - [NAP]: Cozy rest with gently floating sleep bubbles
 */
enum class RoamingPetActivity(val emoji: String, val labelZh: String, val labelEn: String) {
    ROAM_WALK("🐾", "自由奔跑", "Roam Free"),
    PLAY_SOCCER("⚽", "踢球", "Soccer"),
    DANCE("🎵", "跳舞", "Dance"),
    PLAY_COMPUTER("💻", "玩电脑", "Code/PC"),
    OPERATE_PHONE("📱", "操作手机", "Using Phone"),
    NAP("💤", "打盹", "Nap"),
    ;

    fun nextFunActivity(): RoamingPetActivity = when (this) {
        ROAM_WALK -> PLAY_SOCCER
        PLAY_SOCCER -> DANCE
        DANCE -> PLAY_COMPUTER
        PLAY_COMPUTER -> OPERATE_PHONE
        OPERATE_PHONE -> ROAM_WALK
        NAP -> PLAY_SOCCER
    }
}

private data class PawTrailDot(val x: Float, val y: Float, val bornSec: Float)

private const val PET_STAGE_PREFS = "sol_roaming_pet_stage_v1"
private const val KEY_HIDDEN_TO_EDGE = "hidden_to_edge"
private const val HEART_BURST_DURATION_SEC = 1.2f

/**
 * **Full-Stage 3D Roaming Interactive Pet Playground (`主界面全屏 3D 自由奔跑宠物舞台`)**.
 *
 * Engineered for zero crashes on compact/split-screen bounds and **< 5% idle CPU**:
 *  - Gated strictly by [StarPetState.floatingPetEnabled] and respects [SolTheme.reduceMotion].
 *  - Zero per-frame composition reads: all kinematic floats live in non-delegated `MutableFloatState`
 *    holders read exclusively inside `.offset {}`, `.graphicsLayer {}`, and `Canvas {}`.
 *  - Adaptive frame pacing (~15–20fps calm roaming/idle, 60fps only while dragged/flung/soccer).
 *  - Unified `awaitEachGesture` + `VelocityTracker` for rock-solid 60–144Hz tap/double-tap/long-press/fling.
 */
@Composable
fun Sol3DRoamingPetStage(
    petState: StarPetState,
    isDark: Boolean,
    isTaskRunning: Boolean,
    liveStepHint: String = "",
    liveStepCount: Int = 0,
    imeOpen: Boolean = false,
    onPetHead: () -> String,
    onFeedPet: () -> String,
    onOpenPetPanel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Immediately disable the roaming stage when user turns off floating pet in Settings!
    if (!petState.floatingPetEnabled) return

    val context = LocalContext.current
    val density = LocalDensity.current
    val reduceMotion = SolTheme.reduceMotion
    val activeLang = LocalSolLanguage.current
    val scope = rememberCoroutineScope()

    val petSizeDp = 82.dp
    val petSizePx = with(density) { petSizeDp.toPx() }
    val ballVisualSizeDp = 28.dp
    val ballVisualSizePx = with(density) { ballVisualSizeDp.toPx() }
    val ballTouchSizeDp = 48.dp
    val ballTouchPadPx = with(density) { ((ballTouchSizeDp - ballVisualSizeDp) / 2f).toPx() }
    val bubbleMaxWidthPx = with(density) { 186.dp.toPx() }
    val bubbleOffsetXPx = with(density) { 42.dp.toPx() }
    val bubbleOffsetYPx = with(density) { 36.dp.toPx() }
    val bubbleTopMarginPx = with(density) { 20.dp.toPx() }

    val prefs = remember(context) {
        context.applicationContext.getSharedPreferences(PET_STAGE_PREFS, Context.MODE_PRIVATE)
    }
    var hiddenToEdge by remember(prefs) {
        mutableStateOf(prefs.getBoolean(KEY_HIDDEN_TO_EDGE, false))
    }
    fun setHiddenToEdgePersisted(hidden: Boolean) {
        hiddenToEdge = hidden
        prefs.edit().putBoolean(KEY_HIDDEN_TO_EDGE, hidden).apply()
    }

    var activity by remember { mutableStateOf(RoamingPetActivity.ROAM_WALK) }
    var preTaskActivity by remember { mutableStateOf(RoamingPetActivity.ROAM_WALK) }
    var dockOpen by remember { mutableStateOf(false) }
    var bubbleText by remember { mutableStateOf<String?>(null) }
    var bubbleExpiresAt by remember { mutableLongStateOf(0L) }
    var wasTaskRunning by remember { mutableStateOf(false) }
    var highFpsActive by remember { mutableStateOf(false) }

    // Non-delegated kinematic state holders (NEVER read directly in BoxWithConstraints composition!)
    val petXState = remember { mutableFloatStateOf(-1f) }
    val petYState = remember { mutableFloatStateOf(-1f) }
    val petVxState = remember { mutableFloatStateOf(0f) }
    val petVyState = remember { mutableFloatStateOf(0f) }
    val facingRightState = remember { mutableStateOf(true) }
    val isDraggingState = remember { mutableStateOf(false) }
    val isFlungState = remember { mutableStateOf(false) }
    val targetXState = remember { mutableFloatStateOf(-1f) }
    val targetYState = remember { mutableFloatStateOf(-1f) }

    // Soccer ball physics holders
    val ballXState = remember { mutableFloatStateOf(-1f) }
    val ballYState = remember { mutableFloatStateOf(-1f) }
    val ballVxState = remember { mutableFloatStateOf(160f) }
    val ballVyState = remember { mutableFloatStateOf(-220f) }
    val ballAngleState = remember { mutableFloatStateOf(0f) }

    // Phase clock, heart-sparkle expiration & pawprint trail
    val animSecState = remember { mutableFloatStateOf(0f) }
    val stateSwitchAtSecState = remember { mutableFloatStateOf(9f) }
    val heartBurstStartedSecState = remember { mutableFloatStateOf(-10f) }
    val pawTrails = remember { mutableStateListOf<PawTrailDot>() }
    val lastTrailSecState = remember { mutableFloatStateOf(0f) }

    val jumpSquash = remember { Animatable(0f) }

    // Latest-value holders to eliminate stale closures in gesture & animation coroutines
    val latestIsTaskRunning by rememberUpdatedState(isTaskRunning)
    val latestOnPetHead by rememberUpdatedState(onPetHead)
    val latestOnFeedPet by rememberUpdatedState(onFeedPet)
    val latestImeOpen by rememberUpdatedState(imeOpen)
    val latestActivity by rememberUpdatedState(activity)
    val latestDockOpen by rememberUpdatedState(dockOpen)
    val latestLang by rememberUpdatedState(activeLang)
    val latestReduceMotion by rememberUpdatedState(reduceMotion)

    fun tr(zh: String, en: String): String = SolZeroBlindspotLocalizer.tr(latestLang, zh, en)

    fun showBubble(msg: String, durationMs: Long = 2_800L) {
        if (msg.isBlank()) return
        bubbleText = msg
        bubbleExpiresAt = System.currentTimeMillis() + durationMs
    }

    fun triggerHeartBurst() {
        heartBurstStartedSecState.floatValue = animSecState.floatValue
    }

    fun triggerJumpBounce() {
        if (latestReduceMotion) return
        scope.launch {
            jumpSquash.snapTo(0f)
            jumpSquash.animateTo(1f, tween(130, easing = FastOutSlowInEasing))
            jumpSquash.animateTo(0f, spring(dampingRatio = 0.42f, stiffness = Spring.StiffnessMedium))
        }
    }

    // System Back dismisses the open floating pet dock cleanly
    BackHandler(enabled = dockOpen) {
        dockOpen = false
    }

    // Automatically couple to live phone task execution
    LaunchedEffect(isTaskRunning) {
        if (isTaskRunning && !wasTaskRunning) {
            wasTaskRunning = true
            if (activity != RoamingPetActivity.OPERATE_PHONE) {
                preTaskActivity = activity
            }
            activity = RoamingPetActivity.OPERATE_PHONE
            dockOpen = false
            showBubble(
                liveStepHint.trim().take(24).ifBlank { tr("正在帮你操作手机…", "Operating your phone…") },
                durationMs = 3_600L,
            )
            triggerJumpBounce()
        } else if (!isTaskRunning && wasTaskRunning) {
            wasTaskRunning = false
            triggerHeartBurst()
            triggerJumpBounce()
            showBubble(tr("任务完成啦 ✦", "Task complete ✦"), durationMs = 3_200L)
            delay(2_200L)
            if (!latestIsTaskRunning) {
                activity = preTaskActivity.takeIf { it != RoamingPetActivity.OPERATE_PHONE } ?: RoamingPetActivity.ROAM_WALK
            }
        }
    }

    LaunchedEffect(liveStepCount, liveStepHint) {
        if (isTaskRunning && liveStepHint.isNotBlank()) {
            showBubble(liveStepHint.trim().take(24), durationMs = 3_000L)
        }
    }

    // Auto-hide speech bubble cleanly
    LaunchedEffect(bubbleText, bubbleExpiresAt) {
        if (bubbleText != null) {
            val wait = (bubbleExpiresAt - System.currentTimeMillis()).coerceAtLeast(300L)
            delay(wait)
            if (System.currentTimeMillis() >= bubbleExpiresAt - 40L) {
                bubbleText = null
            }
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .testTag("sol-3d-roaming-pet-stage"),
    ) {
        if (constraints.maxWidth <= 0 || constraints.maxHeight <= 0) {
            return@BoxWithConstraints
        }

        val stageW = constraints.maxWidth.toFloat()
        val stageH = constraints.maxHeight.toFloat()
        val minX = with(density) { 10.dp.toPx() }
        val maxPetX = (stageW - petSizePx - minX).coerceAtLeast(minX)
        val topSafeY = with(density) { 78.dp.toPx() }.coerceAtMost((stageH - petSizePx).coerceAtLeast(0f))
        val bottomReservePx = with(density) { if (imeOpen) 136.dp.toPx() else 156.dp.toPx() }
        val bottomSafeY = (stageH - bottomReservePx - petSizePx).coerceAtLeast(topSafeY)
        val maxPetY = bottomSafeY.coerceAtLeast(topSafeY)
        val maxBallX = (stageW - ballVisualSizePx - minX).coerceAtLeast(minX)
        val maxBallY = (stageH - ballVisualSizePx - minX).coerceAtLeast(topSafeY)
        val lowerCorridorHeightPx = with(density) { 72.dp.toPx() }
        val sideMarginWidthPx = with(density) { 44.dp.toPx() }

        val latestMinX by rememberUpdatedState(minX)
        val latestMaxPetX by rememberUpdatedState(maxPetX)
        val latestTopSafeY by rememberUpdatedState(topSafeY)
        val latestBottomSafeY by rememberUpdatedState(maxPetY)
        val latestStageW by rememberUpdatedState(stageW)
        val latestStageH by rememberUpdatedState(stageH)
        val latestMaxBallX by rememberUpdatedState(maxBallX)
        val latestMaxBallY by rememberUpdatedState(maxBallY)

        fun pickCorridorTarget(): Pair<Float, Float> {
            val loX = latestMinX
            val hiX = latestMaxPetX.coerceAtLeast(loX)
            val loY = latestTopSafeY
            val hiY = latestBottomSafeY.coerceAtLeast(loY)
            // Keep pet roaming in the lower safe corridor or side margins so welcome cards stay unobstructed
            return if (Random.nextFloat() < 0.65f) {
                val tx = loX + Random.nextFloat() * (hiX - loX)
                val corridorTop = (hiY - lowerCorridorHeightPx).coerceIn(loY, hiY)
                val ty = corridorTop + Random.nextFloat() * (hiY - corridorTop)
                tx to ty
            } else {
                val onLeft = Random.nextBoolean()
                val band = sideMarginWidthPx.coerceAtMost((hiX - loX) * 0.3f)
                val tx = if (onLeft) {
                    loX + Random.nextFloat() * band
                } else {
                    (hiX - Random.nextFloat() * band).coerceIn(loX, hiX)
                }
                val midStart = (loY + (hiY - loY) * 0.42f).coerceIn(loY, hiY)
                val ty = midStart + Random.nextFloat() * (hiY - midStart)
                tx to ty
            }
        }

        // Initialize or clamp coordinates inside LaunchedEffect (never mutate state during composition!)
        LaunchedEffect(stageW, stageH, maxPetX, topSafeY, maxPetY) {
            if (petXState.floatValue < 0f || petYState.floatValue < 0f) {
                petXState.floatValue = (maxPetX * 0.88f).coerceIn(minX, maxPetX)
                petYState.floatValue = maxPetY.coerceIn(topSafeY, maxPetY)
                val (tx, ty) = pickCorridorTarget()
                targetXState.floatValue = tx
                targetYState.floatValue = ty
            } else {
                petXState.floatValue = petXState.floatValue.coerceIn(minX, maxPetX)
                petYState.floatValue = petYState.floatValue.coerceIn(topSafeY, maxPetY)
                targetXState.floatValue = targetXState.floatValue.coerceIn(minX, maxPetX)
                targetYState.floatValue = targetYState.floatValue.coerceIn(topSafeY, maxPetY)
            }
            if (ballXState.floatValue < 0f || ballYState.floatValue < 0f) {
                ballXState.floatValue = (stageW * 0.35f).coerceIn(minX, maxBallX)
                ballYState.floatValue = (maxPetY + petSizePx - ballVisualSizePx).coerceIn(topSafeY, maxBallY)
            } else {
                ballXState.floatValue = ballXState.floatValue.coerceIn(minX, maxBallX)
                ballYState.floatValue = ballYState.floatValue.coerceIn(topSafeY, maxBallY)
            }
        }

        // If user tucked the pet to the side edge, show a compact peek tab to summon it back in 1 tap!
        if (hiddenToEdge && !isTaskRunning) {
            val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            Surface(
                onClick = {
                    setHiddenToEdgePersisted(false)
                    triggerJumpBounce()
                    showBubble(tr("我回来啦 ✦", "I'm back ✦"), 2_200L)
                },
                shape = RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp),
                color = if (isDark) Color(0xD81A2233) else Color(0xEEFFFFFF),
                border = BorderStroke(0.9.dp, Color(petState.skin.accentHex).copy(alpha = 0.55f)),
                shadowElevation = 6.dp,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(bottom = 164.dp)
                    .testTag("sol-roaming-pet-summon-tab"),
            ) {
                Row(
                    modifier = Modifier.padding(start = 8.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    SolStarPetAvatar(state = petState, size = 26.dp, lowPowerIdle = true)
                    Text(
                        text = if (isRtl) "›" else "‹",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(petState.skin.accentHex),
                    )
                }
            }
            return@BoxWithConstraints
        }

        // Adaptive-FPS Physics, Roaming FSM, Soccer Ball Kinematics & Trail Loop:
        // - Paused cleanly when SolTheme.reduceMotion is true (0% idle CPU)
        // - 60fps ONLY when actively dragged, flung, kicking/playing soccer, or sparkles active
        // - ~16–20fps gentle pacing during idle roaming/dance/computer/phone, ~4fps during NAP (< 2% idle CPU!)
        LaunchedEffect(reduceMotion, hiddenToEdge) {
            if (reduceMotion) {
                highFpsActive = false
                return@LaunchedEffect
            }
            var lastNs = 0L
            while (true) {
                val curAct = latestActivity
                val curDragging = isDraggingState.value
                val curFlung = isFlungState.value
                val heartActive = (animSecState.floatValue - heartBurstStartedSecState.floatValue) in 0f..HEART_BURST_DURATION_SEC
                val needsHighFps = curDragging ||
                    curFlung ||
                    curAct == RoamingPetActivity.PLAY_SOCCER ||
                    heartActive ||
                    jumpSquash.isRunning
                if (highFpsActive != needsHighFps) {
                    highFpsActive = needsHighFps
                }

                if (!needsHighFps) {
                    val paceMs = when {
                        latestDockOpen -> 90L
                        curAct == RoamingPetActivity.NAP -> 200L
                        else -> 52L // ~18fps gentle roaming/dance/laptop/phone -> < 2% idle CPU
                    }
                    delay(paceMs)
                }

                withFrameNanos { nowNs ->
                    if (lastNs == 0L) {
                        lastNs = nowNs
                        return@withFrameNanos
                    }
                    val dt = ((nowNs - lastNs) / 1_000_000_000f).coerceIn(0.001f, 0.12f)
                    lastNs = nowNs
                    val nowSec = animSecState.floatValue + dt
                    animSecState.floatValue = nowSec

                    val loX = latestMinX
                    val hiX = latestMaxPetX.coerceAtLeast(loX)
                    val loY = latestTopSafeY
                    val hiY = latestBottomSafeY.coerceAtLeast(loY)
                    val curStageW = latestStageW
                    val curMaxBallX = latestMaxBallX.coerceAtLeast(loX)
                    val curMaxBallY = latestMaxBallY.coerceAtLeast(loY)

                    // Expire old pawprints
                    while (pawTrails.isNotEmpty() && nowSec - pawTrails.first().bornSec > 1.85f) {
                        pawTrails.removeAt(0)
                    }

                    // Autonomous calm activity rotation when idle (NEVER auto-enters high-FPS PLAY_SOCCER;
                    // soccer is strictly user-triggered from the dock or ball tap to keep idle CPU < 2%!).
                    if (!latestIsTaskRunning && !isDraggingState.value && !isFlungState.value && !latestDockOpen && nowSec >= stateSwitchAtSecState.floatValue) {
                        val pool = listOf(
                            RoamingPetActivity.ROAM_WALK,
                            RoamingPetActivity.DANCE,
                            RoamingPetActivity.PLAY_COMPUTER,
                            RoamingPetActivity.NAP,
                            RoamingPetActivity.ROAM_WALK,
                        )
                        val next = pool.filterNot { it == latestActivity }.randomOrNull() ?: RoamingPetActivity.ROAM_WALK
                        activity = next
                        stateSwitchAtSecState.floatValue = nowSec + Random.nextFloat() * 8f + 11f
                        if (next == RoamingPetActivity.ROAM_WALK) {
                            val (tx, ty) = pickCorridorTarget()
                            targetXState.floatValue = tx
                            targetYState.floatValue = ty
                        }
                    }

                    // 1) Dragged / Flung Shimeji Physics
                    if (isDraggingState.value) {
                        // Position controlled directly by unified drag gesture
                    } else if (isFlungState.value) {
                        val gravity = 1_450f
                        var vx = petVxState.floatValue
                        var vy = petVyState.floatValue + gravity * dt
                        var px = petXState.floatValue + vx * dt
                        var py = petYState.floatValue + vy * dt
                        vx *= (1f - 0.8f * dt).coerceIn(0.5f, 1f)
                        if (px < loX) {
                            px = loX
                            vx = abs(vx) * 0.68f
                        } else if (px > hiX) {
                            px = hiX
                            vx = -abs(vx) * 0.68f
                        }
                        if (py < loY) {
                            py = loY
                            vy = abs(vy) * 0.55f
                        } else if (py >= hiY) {
                            py = hiY
                            if (abs(vy) > 190f) {
                                vy = -abs(vy) * 0.48f
                            } else {
                                vy = 0f
                                vx *= 0.82f
                                if (abs(vx) < 35f) {
                                    vx = 0f
                                    isFlungState.value = false
                                }
                            }
                        }
                        petXState.floatValue = px.coerceIn(loX, hiX)
                        petYState.floatValue = py.coerceIn(loY, hiY)
                        petVxState.floatValue = vx
                        petVyState.floatValue = vy
                    } else if (latestImeOpen) {
                        // Tuck politely to top-right safe spot when keyboard is up so user sees every chat line!
                        val safeX = hiX
                        val safeY = (loY + 6f).coerceIn(loY, hiY)
                        petXState.floatValue = (petXState.floatValue + (safeX - petXState.floatValue) * (6f * dt).coerceAtMost(1f)).coerceIn(loX, hiX)
                        petYState.floatValue = (petYState.floatValue + (safeY - petYState.floatValue) * (6f * dt).coerceAtMost(1f)).coerceIn(loY, hiY)
                    } else {
                        // 2) Activity-specific smooth 2D steering & soccer ball physics
                        when (latestActivity) {
                            RoamingPetActivity.ROAM_WALK -> {
                                val dx = targetXState.floatValue - petXState.floatValue
                                val dy = targetYState.floatValue - petYState.floatValue
                                val dist = hypot(dx, dy)
                                if (dist < 16f) {
                                    val (tx, ty) = pickCorridorTarget()
                                    targetXState.floatValue = tx
                                    targetYState.floatValue = ty
                                } else {
                                    val speed = 108f
                                    val stepX = (dx / dist) * speed * dt
                                    val stepY = (dy / dist) * speed * dt
                                    petXState.floatValue = (petXState.floatValue + stepX).coerceIn(loX, hiX)
                                    petYState.floatValue = (petYState.floatValue + stepY).coerceIn(loY, hiY)
                                    if (abs(dx) > 4f) facingRightState.value = dx >= 0f
                                    if (nowSec - lastTrailSecState.floatValue > 0.34f) {
                                        lastTrailSecState.floatValue = nowSec
                                        pawTrails.add(
                                            PawTrailDot(
                                                petXState.floatValue + petSizePx * 0.5f,
                                                petYState.floatValue + petSizePx * 0.86f,
                                                nowSec,
                                            ),
                                        )
                                        if (pawTrails.size > 10) pawTrails.removeAt(0)
                                    }
                                }
                            }

                            RoamingPetActivity.PLAY_SOCCER -> {
                                val floorY = (hiY + petSizePx - ballVisualSizePx).coerceIn(loY, curMaxBallY)
                                var bVx = ballVxState.floatValue
                                var bVy = ballVyState.floatValue + 920f * dt
                                var bx = ballXState.floatValue + bVx * dt
                                var by = ballYState.floatValue + bVy * dt
                                ballAngleState.floatValue += bVx * dt * 1.9f
                                if (bx < loX) {
                                    bx = loX
                                    bVx = abs(bVx) * 0.82f
                                } else if (bx > curMaxBallX) {
                                    bx = curMaxBallX
                                    bVx = -abs(bVx) * 0.82f
                                }
                                if (by < loY) {
                                    by = loY
                                    bVy = abs(bVy) * 0.72f
                                } else if (by > floorY) {
                                    by = floorY
                                    bVy = if (abs(bVy) > 95f) -abs(bVy) * 0.72f else 0f
                                    bVx *= (1f - 0.55f * dt).coerceIn(0.6f, 1f)
                                }
                                ballXState.floatValue = bx.coerceIn(loX, curMaxBallX)
                                ballYState.floatValue = by.coerceIn(loY, curMaxBallY)
                                ballVxState.floatValue = bVx
                                ballVyState.floatValue = bVy

                                // Pet sprints toward the soccer ball and kicks it
                                val desiredPetX = (ballXState.floatValue - petSizePx * 0.35f).coerceIn(loX, hiX)
                                val desiredPetY = (ballYState.floatValue - petSizePx * 0.55f).coerceIn(loY, hiY)
                                val dx = desiredPetX - petXState.floatValue
                                val dy = desiredPetY - petYState.floatValue
                                val dist = hypot(dx, dy)
                                if (dist > 14f) {
                                    val chaseSpeed = 235f
                                    petXState.floatValue = (petXState.floatValue + (dx / dist) * chaseSpeed * dt).coerceIn(loX, hiX)
                                    petYState.floatValue = (petYState.floatValue + (dy / dist) * chaseSpeed * dt).coerceIn(loY, hiY)
                                    if (abs(dx) > 3f) facingRightState.value = dx >= 0f
                                } else {
                                    val kickDir = if (petXState.floatValue < curStageW * 0.5f) 1f else -1f
                                    facingRightState.value = kickDir > 0f
                                    ballVxState.floatValue = kickDir * (310f + Random.nextFloat() * 190f)
                                    ballVyState.floatValue = -(340f + Random.nextFloat() * 170f)
                                }
                            }

                            RoamingPetActivity.OPERATE_PHONE -> {
                                // Glide cleanly into lower-right corner so task cards stay fully unobstructed
                                val anchorX = (hiX * 0.96f).coerceIn(loX, hiX)
                                val anchorY = (hiY * 0.96f).coerceIn(loY, hiY)
                                petXState.floatValue = (petXState.floatValue + (anchorX - petXState.floatValue) * (4.5f * dt).coerceAtMost(1f)).coerceIn(loX, hiX)
                                petYState.floatValue = (petYState.floatValue + (anchorY - petYState.floatValue) * (4.5f * dt).coerceAtMost(1f)).coerceIn(loY, hiY)
                                facingRightState.value = false
                            }

                            RoamingPetActivity.DANCE,
                            RoamingPetActivity.PLAY_COMPUTER,
                            RoamingPetActivity.NAP,
                            -> {
                                petXState.floatValue = petXState.floatValue.coerceIn(loX, hiX)
                                petYState.floatValue = petYState.floatValue.coerceIn(loY, hiY)
                            }
                        }
                    }
                }
            }
        }

        val accentCol = Color(petState.skin.accentHex)
        val glowCol = Color(petState.skin.secondaryGlowHex)

        // Layer 1: Non-touchable luminous pawprint trail & dance spotlight canvas.
        // Skipped completely when idle (pawTrails empty && not dancing) so animSecState is NEVER read full-screen!
        if (pawTrails.isNotEmpty() || activity == RoamingPetActivity.DANCE) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val nowSec = animSecState.floatValue
                pawTrails.forEach { dot ->
                    val age = (nowSec - dot.bornSec).coerceIn(0f, 1.85f)
                    val alpha = (1f - age / 1.85f) * 0.35f
                    if (alpha > 0.02f) {
                        drawCircle(accentCol.copy(alpha = alpha), radius = 4.2.dp.toPx(), center = Offset(dot.x, dot.y))
                        drawCircle(accentCol.copy(alpha = alpha * 0.75f), radius = 2.0.dp.toPx(), center = Offset(dot.x - 4.5.dp.toPx(), dot.y - 4.dp.toPx()))
                        drawCircle(accentCol.copy(alpha = alpha * 0.75f), radius = 2.0.dp.toPx(), center = Offset(dot.x, dot.y - 5.5.dp.toPx()))
                        drawCircle(accentCol.copy(alpha = alpha * 0.75f), radius = 2.0.dp.toPx(), center = Offset(dot.x + 4.5.dp.toPx(), dot.y - 4.dp.toPx()))
                    }
                }

                if (activity == RoamingPetActivity.DANCE && !isDraggingState.value) {
                    val cx = petXState.floatValue + petSizePx * 0.5f
                    val floorCy = petYState.floatValue + petSizePx * 0.94f
                    val pulse = 0.85f + 0.15f * sin(nowSec * 6.5f)
                    drawOval(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                glowCol.copy(alpha = 0.36f * pulse),
                                accentCol.copy(alpha = 0.16f * pulse),
                                Color.Transparent,
                            ),
                            center = Offset(cx, floorCy),
                            radius = petSizePx * 0.65f,
                        ),
                        topLeft = Offset(cx - petSizePx * 0.58f, floorCy - 12.dp.toPx()),
                        size = Size(petSizePx * 1.16f, 24.dp.toPx()),
                    )
                }
            }
        }

        // Layer 2: Interactive 3D Shaded Soccer Ball with 48.dp touch target padding
        if (activity == RoamingPetActivity.PLAY_SOCCER && !imeOpen) {
            Box(
                modifier = Modifier
                    .offset {
                        IntOffset(
                            (ballXState.floatValue - ballTouchPadPx).roundToInt(),
                            (ballYState.floatValue - ballTouchPadPx).roundToInt(),
                        )
                    }
                    .size(ballTouchSizeDp)
                    .pointerInput(Unit) {
                        detectTapGestures {
                            ballVxState.floatValue = (if (ballXState.floatValue < petXState.floatValue) 1f else -1f) * 340f
                            ballVyState.floatValue = -380f
                            showBubble(tr("传得好！接球 ⚽", "Nice pass! ⚽"), 1_800L)
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.size(ballVisualSizeDp)) {
                    drawSoccerBall3D(rotationDeg = ballAngleState.floatValue)
                }
            }
        }

        // Layer 3: The Living 3D Pet + Contextual Props
        val effectiveMood = when {
            isTaskRunning || activity == RoamingPetActivity.OPERATE_PHONE -> StarPetMood.WORKING
            activity == RoamingPetActivity.PLAY_COMPUTER -> StarPetMood.THINKING
            activity == RoamingPetActivity.DANCE || activity == RoamingPetActivity.PLAY_SOCCER -> StarPetMood.HAPPY
            activity == RoamingPetActivity.NAP -> StarPetMood.SLEEPING
            else -> petState.mood
        }

        Box(
            modifier = Modifier
                .offset {
                    val nowSec = animSecState.floatValue
                    val strideHopY = when {
                        reduceMotion || isDraggingState.value -> 0f
                        activity == RoamingPetActivity.ROAM_WALK -> -abs(sin(nowSec * 7.5f)) * 9f
                        activity == RoamingPetActivity.PLAY_SOCCER -> -abs(sin(nowSec * 11f)) * 12f
                        activity == RoamingPetActivity.DANCE -> -abs(sin(nowSec * 8.4f)) * 14f
                        activity == RoamingPetActivity.OPERATE_PHONE -> -abs(sin(nowSec * 5.2f)) * 3.5f
                        else -> 0f
                    }
                    val squashVal = jumpSquash.value
                    IntOffset(
                        petXState.floatValue.roundToInt(),
                        (petYState.floatValue + strideHopY - squashVal * 26f).roundToInt(),
                    )
                }
                .size(petSizeDp)
                .pointerInput(petState.name) {
                    var lastTapUpMs = 0L
                    var pendingSingleTapJob: Job? = null
                    val touchSlop = viewConfiguration.touchSlop
                    val longPressTimeoutMs = viewConfiguration.longPressTimeoutMillis
                    val doubleTapTimeoutMs = viewConfiguration.doubleTapTimeoutMillis

                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var dragging = false
                        var longPressFired = false
                        var totalDx = 0f
                        var totalDy = 0f
                        val tracker = VelocityTracker()
                        tracker.addPosition(down.uptimeMillis, Offset(petXState.floatValue, petYState.floatValue))

                        val longPressJob = scope.launch {
                            delay(longPressTimeoutMs)
                            if (!dragging) {
                                longPressFired = true
                                pendingSingleTapJob?.cancel()
                                pendingSingleTapJob = null
                                dockOpen = !latestDockOpen
                                triggerJumpBounce()
                            }
                        }

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                if (change.positionChanged()) {
                                    // Use positionChange() (root-invariant frame delta) instead of subtracting cached
                                    // local coordinates across an offset-shifted Box, eliminating +/- drag oscillation!
                                    val delta = change.positionChange()
                                    totalDx += delta.x
                                    totalDy += delta.y

                                    if (longPressFired) {
                                        // Ignore micro-jitter after long-press so floating dock stays open!
                                        change.consume()
                                        continue
                                    }

                                    if (!dragging && hypot(totalDx, totalDy) > touchSlop) {
                                        dragging = true
                                        longPressJob.cancel()
                                        pendingSingleTapJob?.cancel()
                                        pendingSingleTapJob = null
                                        isDraggingState.value = true
                                        isFlungState.value = false
                                        dockOpen = false
                                        petVxState.floatValue = 0f
                                        petVyState.floatValue = 0f
                                    }

                                    if (dragging) {
                                        change.consume()
                                        val loX = latestMinX
                                        val hiX = latestMaxPetX.coerceAtLeast(loX)
                                        val loY = latestTopSafeY
                                        val hiY = latestBottomSafeY.coerceAtLeast(loY)
                                        petXState.floatValue = (petXState.floatValue + delta.x).coerceIn(loX, hiX)
                                        petYState.floatValue = (petYState.floatValue + delta.y).coerceIn(loY, hiY)
                                        if (abs(delta.x) > 1.5f) {
                                            facingRightState.value = delta.x >= 0f
                                        }
                                        tracker.addPosition(
                                            change.uptimeMillis,
                                            Offset(petXState.floatValue, petYState.floatValue),
                                        )
                                    }
                                }
                            }
                        } finally {
                            longPressJob.cancel()
                        }

                        if (dragging) {
                            isDraggingState.value = false
                            val vel = tracker.calculateVelocity()
                            val vx = vel.x.coerceIn(-1_600f, 1_600f)
                            val vy = vel.y.coerceIn(-1_600f, 1_600f)
                            petVxState.floatValue = vx
                            petVyState.floatValue = vy
                            val flung = hypot(vx, vy) > 200f
                            isFlungState.value = flung
                            if (flung) {
                                showBubble(tr("起飞啦~ ✦", "Wheee! ✦"), 1_600L)
                            }
                        } else if (!longPressFired) {
                            val nowMs = android.os.SystemClock.uptimeMillis()
                            if (latestDockOpen) {
                                dockOpen = false
                                lastTapUpMs = 0L
                            } else if (nowMs - lastTapUpMs in 1L..doubleTapTimeoutMs) {
                                pendingSingleTapJob?.cancel()
                                pendingSingleTapJob = null
                                lastTapUpMs = 0L
                                if (!latestIsTaskRunning) {
                                    val nextAct = latestActivity.nextFunActivity()
                                    activity = nextAct
                                    stateSwitchAtSecState.floatValue = animSecState.floatValue + 14f
                                    triggerJumpBounce()
                                    showBubble("${nextAct.emoji} ${tr(nextAct.labelZh, nextAct.labelEn)}!", 2_000L)
                                }
                            } else {
                                lastTapUpMs = nowMs
                                pendingSingleTapJob?.cancel()
                                pendingSingleTapJob = scope.launch {
                                    delay(doubleTapTimeoutMs)
                                    triggerHeartBurst()
                                    triggerJumpBounce()
                                    val reply = latestOnPetHead()
                                    val localizedReply = SolZeroBlindspotLocalizer.tr(
                                        latestLang,
                                        reply,
                                        tr("喵~ 心情变更好啦 ✦", "Feeling happier! ✦"),
                                    )
                                    showBubble(localizedReply.take(28), 2_600L)
                                }
                            }
                        }
                    }
                }
                .testTag("sol-roaming-pet-body"),
        ) {
            // Core Pixar 3D Avatar: never horizontally mirror when SLEEPING so "z Z z" glyphs NEVER render backwards!
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val nowSec = animSecState.floatValue
                        val squashVal = jumpSquash.value
                        val allowMirror = effectiveMood != StarPetMood.SLEEPING && activity != RoamingPetActivity.NAP
                        val flipSign = if (!allowMirror || facingRightState.value) 1f else -1f
                        val tiltZ = when {
                            reduceMotion -> 0f
                            isDraggingState.value -> (petVxState.floatValue * 0.022f).coerceIn(-18f, 18f)
                            activity == RoamingPetActivity.DANCE -> sin(nowSec * 4.2f) * 14f
                            activity == RoamingPetActivity.ROAM_WALK -> sin(nowSec * 7.5f) * 5.5f
                            activity == RoamingPetActivity.PLAY_SOCCER -> sin(nowSec * 11f) * 8.5f
                            activity == RoamingPetActivity.PLAY_COMPUTER -> sin(nowSec * 9f) * 2.5f
                            else -> 0f
                        }
                        scaleX = flipSign * (1f - squashVal * 0.12f)
                        scaleY = 1f + squashVal * 0.16f
                        rotationZ = tiltZ
                        cameraDistance = 12f * density.density
                    },
            ) {
                SolStarPetAvatar(
                    state = petState.copy(mood = effectiveMood),
                    size = petSizeDp,
                    lowPowerIdle = !highFpsActive,
                )
            }

            // Contextual 3D Animated Props (only composed when active prop or affection sparkle needs drawing)
            val showPropsCanvas = activity == RoamingPetActivity.OPERATE_PHONE ||
                activity == RoamingPetActivity.PLAY_COMPUTER ||
                activity == RoamingPetActivity.DANCE ||
                highFpsActive
            if (showPropsCanvas) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val nowSec = animSecState.floatValue
                    val right = facingRightState.value
                    when (activity) {
                        RoamingPetActivity.OPERATE_PHONE -> drawAnimatedMiniPhoneProp(
                            phase = nowSec,
                            accent = accentCol,
                            facingRight = right,
                        )
                        RoamingPetActivity.PLAY_COMPUTER -> drawAnimatedMiniLaptopProp(
                            phase = nowSec,
                            accent = accentCol,
                            facingRight = right,
                        )
                        RoamingPetActivity.DANCE -> drawFloatingMusicNotes(
                            phase = nowSec,
                            accent = accentCol,
                            glow = glowCol,
                        )
                        else -> Unit
                    }
                    val burstAge = nowSec - heartBurstStartedSecState.floatValue
                    if (burstAge in 0f..HEART_BURST_DURATION_SEC) {
                        drawTinyAffectionSparkles(
                            progress = (burstAge / HEART_BURST_DURATION_SEC).coerceIn(0f, 1f),
                            accent = Color(0xFFFF8BA7),
                        )
                    }
                }
            }
        }

        // Layer 4: Floating Speech / Status Bubble right above the pet (offset computed inside layout lambda -> 0 recompositions!)
        val bubbleDisplay = bubbleText ?: if (isTaskRunning) solTr("正在帮你操作手机…", "Operating your phone…") else null
        if (bubbleDisplay != null && !dockOpen) {
            Surface(
                shape = SolShapes.Pill,
                color = if (isDark) Color(0xEB151D2E) else Color(0xF5FFFFFF),
                border = BorderStroke(0.9.dp, accentCol.copy(alpha = 0.55f)),
                shadowElevation = 6.dp,
                modifier = Modifier
                    .offset {
                        val maxBubbleX = (stageW - bubbleMaxWidthPx - minX).coerceAtLeast(minX)
                        val bx = (petXState.floatValue - bubbleOffsetXPx).coerceIn(minX, maxBubbleX)
                        val minBubbleY = (topSafeY - bubbleTopMarginPx).coerceAtLeast(0f)
                        val maxBubbleY = maxPetY.coerceAtLeast(minBubbleY)
                        val by = (petYState.floatValue - bubbleOffsetYPx).coerceIn(minBubbleY, maxBubbleY)
                        IntOffset(bx.roundToInt(), by.roundToInt())
                    }
                    .widthIn(max = 180.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(activity.emoji, fontSize = 11.5.sp)
                    Text(
                        text = bubbleDisplay,
                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                        color = if (isDark) Color(0xFFF1F5F9) else Color(0xFF0F172A),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Outside-tap dismiss scrim behind the floating dock
        if (dockOpen) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { dockOpen = false },
                    ),
            )
        }

        // Layer 5: Floating Interactive Action Dock (triggered on Long-Press!)
        AnimatedVisibility(
            visible = dockOpen,
            enter = fadeIn(tween(150)) + scaleIn(initialScale = 0.88f),
            exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.90f),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 14.dp, vertical = 148.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = if (isDark) Color(0xF0151B2B) else Color(0xFAFFFFFF),
                border = BorderStroke(1.dp, accentCol.copy(alpha = 0.45f)),
                shadowElevation = 12.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "${petState.name} · ${solTr(activity.labelZh, activity.labelEn)}",
                            style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                            color = if (isDark) Color.White else Color(0xFF0F172A),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = solTr("换装/面板", "Studio"),
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                color = accentCol,
                                modifier = Modifier
                                    .clip(SolShapes.Pill)
                                    .clickable {
                                        dockOpen = false
                                        onOpenPetPanel()
                                    }
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                            Text(
                                text = solTr("收起到边缘", "Hide"),
                                style = SolType.Micro.copy(fontSize = 11.5.sp),
                                color = if (isDark) Color(0xFF94A3B8) else Color(0xFF64748B),
                                modifier = Modifier
                                    .clip(SolShapes.Pill)
                                    .clickable {
                                        dockOpen = false
                                        setHiddenToEdgePersisted(true)
                                    }
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            RoamingPetActivity.PLAY_SOCCER,
                            RoamingPetActivity.DANCE,
                            RoamingPetActivity.PLAY_COMPUTER,
                            RoamingPetActivity.OPERATE_PHONE,
                            RoamingPetActivity.ROAM_WALK,
                            RoamingPetActivity.NAP,
                        ).forEach { act ->
                            val sel = activity == act
                            Surface(
                                onClick = {
                                    activity = act
                                    if (act == RoamingPetActivity.PLAY_SOCCER) {
                                        ballVxState.floatValue = if (Random.nextBoolean()) 210f else -210f
                                        ballVyState.floatValue = -260f
                                    }
                                    stateSwitchAtSecState.floatValue = animSecState.floatValue + 18f
                                    dockOpen = false
                                    triggerJumpBounce()
                                    showBubble("${act.emoji} ${tr(act.labelZh, act.labelEn)}", 2_200L)
                                },
                                shape = SolShapes.Pill,
                                color = if (sel) accentCol else if (isDark) Color(0xFF1E293B) else Color(0xFFF1F5F9),
                            ) {
                                Text(
                                    text = "${act.emoji} ${solTr(act.labelZh, act.labelEn)}",
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                    color = if (sel) Color(0xFF0A1020) else if (isDark) Color(0xFFE2E8F0) else Color(0xFF0F172A),
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }
                        }
                        Surface(
                            onClick = {
                                dockOpen = false
                                triggerHeartBurst()
                                triggerJumpBounce()
                                val feedMsg = SolZeroBlindspotLocalizer.tr(
                                    latestLang,
                                    latestOnFeedPet(),
                                    tr("星尘小零食真好吃 ✦", "Yummy stardust treat! ✦"),
                                )
                                showBubble(feedMsg.take(26), 2_500L)
                            },
                            shape = SolShapes.Pill,
                            color = if (isDark) Color(0xFFFFB74D).copy(alpha = 0.22f) else Color(0xFFFFB74D).copy(alpha = 0.18f),
                        ) {
                            Text(
                                text = "🍪 ${solTr("投喂", "Feed")}",
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                color = if (isDark) Color(0xFFFFD180) else Color(0xFF92400E),
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Compact inline animated card shown in the Task Execution screen while Sol is actively operating the phone:
 * displays the user's 3D pet holding & tapping a glowing miniature smartphone with animated touch ripples!
 */
@Composable
fun SolPetOperatingPhoneBanner(
    petState: StarPetState,
    stepHint: String,
    isDark: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val reduceMotion = SolTheme.reduceMotion
    val staticPhase = remember { mutableFloatStateOf(0.5f) }
    val phaseState = if (reduceMotion) {
        staticPhase
    } else {
        val transition = rememberInfiniteTransition(label = "petOpPhoneBanner")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = (2.0 * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                tween(durationMillis = 2_200, easing = LinearEasing),
                RepeatMode.Restart,
            ),
            label = "phonePhase",
        )
    }
    val accent = Color(petState.skin.accentHex)
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = if (isDark) Color(0xFF141C2B) else Color(0xFFF3F8FF),
        border = BorderStroke(0.9.dp, accent.copy(alpha = 0.42f)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.size(54.dp), contentAlignment = Alignment.Center) {
                SolStarPetAvatar(
                    state = petState.copy(mood = StarPetMood.WORKING),
                    size = 52.dp,
                )
                Canvas(Modifier.fillMaxSize()) {
                    drawAnimatedMiniPhoneProp(phase = phaseState.value, accent = accent, facingRight = true)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "${petState.name} · ${solTr("正在帮你操作手机…", "Operating your phone…")}",
                    style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                    color = if (isDark) Color.White else Color(0xFF0F172A),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stepHint.ifBlank { solTr("精准视觉定位与手势触控执行中", "Visual grounding & gesture control active") },
                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                    color = if (isDark) Color(0xFF94A3B8) else Color(0xFF475569),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // Mini animated touch indicator dot (zero recomposition via graphicsLayer alpha)
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .graphicsLayer { alpha = 0.55f + 0.45f * abs(sin(phaseState.value)) }
                    .clip(CircleShape)
                    .background(accent),
            )
        }
    }
}

private fun DrawScope.drawAnimatedMiniPhoneProp(
    phase: Float,
    accent: Color,
    facingRight: Boolean,
) {
    val w = size.width
    val h = size.height
    val phoneW = w * 0.28f
    val phoneH = h * 0.44f
    val px = if (facingRight) w * 0.66f else w * 0.06f
    val py = h * 0.46f + sin(phase * 3.5f) * 2.2f

    drawRoundRect(
        color = accent.copy(alpha = 0.28f),
        topLeft = Offset(px - 3f, py - 3f),
        size = Size(phoneW + 6f, phoneH + 6f),
        cornerRadius = CornerRadius(7f, 7f),
    )
    drawRoundRect(
        color = Color(0xFF0F172A),
        topLeft = Offset(px, py),
        size = Size(phoneW, phoneH),
        cornerRadius = CornerRadius(5.5f, 5.5f),
    )
    drawRoundRect(
        brush = Brush.verticalGradient(
            colors = listOf(Color(0xFF38BDF8), Color(0xFF6366F1)),
            startY = py,
            endY = py + phoneH,
        ),
        topLeft = Offset(px + 2f, py + 3f),
        size = Size(phoneW - 4f, phoneH - 6f),
        cornerRadius = CornerRadius(3.5f, 3.5f),
    )
    drawRoundRect(
        color = Color.White.copy(alpha = 0.72f),
        topLeft = Offset(px + 4f, py + 7f),
        size = Size(phoneW - 8f, phoneH * 0.16f),
        cornerRadius = CornerRadius(2f, 2f),
    )
    drawRoundRect(
        color = Color.White.copy(alpha = 0.45f),
        topLeft = Offset(px + 4f, py + phoneH * 0.36f),
        size = Size((phoneW - 8f) * 0.68f, phoneH * 0.14f),
        cornerRadius = CornerRadius(2f, 2f),
    )

    val tapCycle = (phase * 2.2f) % 1f
    val tapX = px + phoneW * (0.35f + 0.32f * sin(phase * 1.4f))
    val tapY = py + phoneH * (0.48f + 0.22f * cos(phase * 1.9f))
    drawCircle(
        color = Color.White.copy(alpha = (1f - tapCycle) * 0.9f),
        radius = (2f + tapCycle * phoneW * 0.45f),
        center = Offset(tapX, tapY),
        style = Stroke(width = 1.6f),
    )
    val pawDip = abs(sin(phase * 6.5f)) * 4.5f
    val pawX = if (facingRight) px + 2f + pawDip else px + phoneW - 2f - pawDip
    val pawY = tapY + 2f
    drawCircle(color = Color(0xFFFFF7ED), radius = w * 0.062f, center = Offset(pawX, pawY))
    drawCircle(color = Color(0xFFFF9FB5), radius = w * 0.028f, center = Offset(pawX, pawY))
}

private fun DrawScope.drawAnimatedMiniLaptopProp(
    phase: Float,
    accent: Color,
    facingRight: Boolean,
) {
    val w = size.width
    val h = size.height
    val lx = if (facingRight) w * 0.56f else w * 0.04f
    val ly = h * 0.56f
    val lw = w * 0.40f
    val lh = h * 0.27f

    drawRoundRect(
        color = Color(0xFF1E293B),
        topLeft = Offset(lx, ly),
        size = Size(lw, lh),
        cornerRadius = CornerRadius(4f, 4f),
    )
    drawRoundRect(
        color = Color(0xFF0F172A),
        topLeft = Offset(lx + 2f, ly + 2f),
        size = Size(lw - 4f, lh - 4f),
        cornerRadius = CornerRadius(2.5f, 2.5f),
    )
    val lineColors = listOf(Color(0xFF38BDF8), Color(0xFF34D399), Color(0xFFFBBF24), Color(0xFFA78BFA))
    for (i in 0..3) {
        val barW = ((lw - 10f) * (0.35f + 0.55f * abs(sin(phase * 2.4f + i * 1.1f))))
        drawLine(
            color = lineColors[i],
            start = Offset(lx + 4.5f, ly + 5.5f + i * (lh * 0.20f)),
            end = Offset(lx + 4.5f + barW, ly + 5.5f + i * (lh * 0.20f)),
            strokeWidth = 2.1f,
            cap = StrokeCap.Round,
        )
    }
    drawRoundRect(
        color = Color(0xFFCBD5E1),
        topLeft = Offset(lx - 3f, ly + lh),
        size = Size(lw + 6f, 4.5f),
        cornerRadius = CornerRadius(2f, 2f),
    )
    val leftUp = sin(phase * 14f) > 0f
    val p1Y = ly + lh - if (leftUp) 3.5f else 0.5f
    val p2Y = ly + lh - if (!leftUp) 3.5f else 0.5f
    drawCircle(Color(0xFFFFF7ED), radius = w * 0.048f, center = Offset(lx + lw * 0.28f, p1Y))
    drawCircle(Color(0xFFFFF7ED), radius = w * 0.048f, center = Offset(lx + lw * 0.72f, p2Y))
    drawCircle(accent.copy(alpha = 0.25f), radius = lw * 0.35f, center = Offset(lx + lw * 0.5f, ly + lh * 0.5f))
}

private fun DrawScope.drawFloatingMusicNotes(
    phase: Float,
    accent: Color,
    glow: Color,
) {
    val w = size.width
    val h = size.height
    for (i in 0..2) {
        val t = (phase * 0.55f + i * 0.33f) % 1f
        val x = w * (0.20f + i * 0.30f) + sin(t * 6f + i) * 7f
        val y = h * (0.38f - t * 0.42f)
        val alpha = (1f - t) * 0.92f
        val col = if (i % 2 == 0) accent.copy(alpha = alpha) else glow.copy(alpha = alpha)
        drawCircle(col, radius = 3.2f, center = Offset(x, y))
        drawLine(col, Offset(x + 2.8f, y), Offset(x + 2.8f, y - 10f), strokeWidth = 1.9f, cap = StrokeCap.Round)
        drawLine(col, Offset(x + 2.8f, y - 10f), Offset(x + 8.5f, y - 7.5f), strokeWidth = 1.9f, cap = StrokeCap.Round)
    }
}

private fun DrawScope.drawTinyAffectionSparkles(progress: Float, accent: Color) {
    val w = size.width
    val h = size.height
    val t = progress.coerceIn(0f, 1f)
    val alpha = ((1f - t) * 0.85f).coerceIn(0f, 0.85f)
    if (alpha < 0.03f) return
    val y = h * (0.24f - t * 0.22f)
    drawCircle(accent.copy(alpha = alpha), radius = 3.6f * (1f - t * 0.3f), center = Offset(w * 0.24f, y))
    drawCircle(Color(0xFFFFDF7E).copy(alpha = alpha), radius = 3.0f * (1f - t * 0.25f), center = Offset(w * 0.76f, y + 6f))
    drawCircle(accent.copy(alpha = alpha * 0.8f), radius = 2.4f, center = Offset(w * 0.50f, y - 5f))
}

private fun DrawScope.drawSoccerBall3D(rotationDeg: Float) {
    val r = size.minDimension * 0.48f
    val c = Offset(size.width * 0.5f, size.height * 0.5f)
    drawCircle(Color(0x33000000), radius = r * 0.92f, center = Offset(c.x, c.y + r * 0.22f))
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(Color.White, Color(0xFFE2E8F0), Color(0xFF94A3B8)),
            center = Offset(c.x - r * 0.28f, c.y - r * 0.28f),
            radius = r * 1.35f,
        ),
        radius = r,
        center = c,
    )
    rotate(rotationDeg, pivot = c) {
        val patchColor = Color(0xFF1E293B)
        drawCircle(patchColor, radius = r * 0.30f, center = c)
        for (i in 0 until 5) {
            val rad = (i * 72.0 - 90.0) * PI / 180.0
            val px = c.x + (cos(rad) * r * 0.78f).toFloat()
            val py = c.y + (sin(rad) * r * 0.78f).toFloat()
            drawCircle(patchColor, radius = r * 0.22f, center = Offset(px, py))
            drawLine(
                color = patchColor.copy(alpha = 0.65f),
                start = c,
                end = Offset(px, py),
                strokeWidth = r * 0.08f,
            )
        }
    }
    drawCircle(Color(0x330F172A), radius = r, center = c, style = Stroke(width = 1.2f))
}
