/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.pet

import ai.sol.next.i18n.solTr
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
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
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
 *  - [ROAM_WALK]: Free roaming with stride hops & soft luminous footprints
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

/**
 * **Full-Stage 3D Roaming Interactive Pet Playground (`主界面全屏 3D 自由奔跑宠物舞台`)**.
 *
 * Renders transparently over the main app canvas without ever blocking taps on chat/cards/buttons:
 * ONLY the compact pet figure (`82dp`) and soccer ball (`30dp`) capture touch input.
 * - Single tap: pet head (squash-and-stretch jump, golden hearts, bond XP, friendly bubble)
 * - Double tap: cycle activity (`踢球 → 跳舞 → 玩电脑 → 操作手机 → 自由奔跑`)
 * - Long press: sleek floating action dock right above the pet
 * - Drag & fling: Shimeji-style momentum throw with elastic wall bounce & gentle landing
 * - Auto-coupled to live AI tasks: enters [RoamingPetActivity.OPERATE_PHONE] whenever [isTaskRunning] is true!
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
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val petSizeDp = 82.dp
    val petSizePx = with(density) { petSizeDp.toPx() }
    val ballSizeDp = 28.dp
    val ballSizePx = with(density) { ballSizeDp.toPx() }

    var hiddenToEdge by remember { mutableStateOf(false) }
    var activity by remember { mutableStateOf(RoamingPetActivity.ROAM_WALK) }
    var preTaskActivity by remember { mutableStateOf(RoamingPetActivity.ROAM_WALK) }
    var dockOpen by remember { mutableStateOf(false) }
    var bubbleText by remember { mutableStateOf<String?>(null) }
    var bubbleExpiresAt by remember { mutableLongStateOf(0L) }
    var heartBurstTick by remember { mutableIntStateOf(0) }
    var kickBurstTick by remember { mutableIntStateOf(0) }
    var wasTaskRunning by remember { mutableStateOf(false) }

    // Continuous 60 FPS kinematics state
    var petX by remember { mutableFloatStateOf(-1f) }
    var petY by remember { mutableFloatStateOf(-1f) }
    var petVx by remember { mutableFloatStateOf(0f) }
    var petVy by remember { mutableFloatStateOf(0f) }
    var facingRight by remember { mutableStateOf(true) }
    var isDragging by remember { mutableStateOf(false) }
    var isFlung by remember { mutableStateOf(false) }
    var targetX by remember { mutableFloatStateOf(-1f) }
    var targetY by remember { mutableFloatStateOf(-1f) }

    // Soccer ball physics
    var ballX by remember { mutableFloatStateOf(-1f) }
    var ballY by remember { mutableFloatStateOf(-1f) }
    var ballVx by remember { mutableFloatStateOf(160f) }
    var ballVy by remember { mutableFloatStateOf(-220f) }
    var ballAngle by remember { mutableFloatStateOf(0f) }

    // Continuous phase clock + pawprint trail
    var animSec by remember { mutableFloatStateOf(0f) }
    var stateSwitchAtSec by remember { mutableFloatStateOf(9f) }
    val pawTrails = remember { androidx.compose.runtime.mutableStateListOf<PawTrailDot>() }
    var lastTrailSec by remember { mutableFloatStateOf(0f) }

    val jumpSquash = remember { Animatable(0f) }

    fun showBubble(msg: String, durationMs: Long = 2_800L) {
        bubbleText = msg
        bubbleExpiresAt = System.currentTimeMillis() + durationMs
    }

    fun triggerJumpBounce() {
        scope.launch {
            jumpSquash.snapTo(0f)
            jumpSquash.animateTo(1f, tween(130, easing = FastOutSlowInEasing))
            jumpSquash.animateTo(0f, spring(dampingRatio = 0.42f, stiffness = Spring.StiffnessMedium))
        }
    }

    // Automatically couple to live phone task execution!
    LaunchedEffect(isTaskRunning) {
        if (isTaskRunning && !wasTaskRunning) {
            wasTaskRunning = true
            if (activity != RoamingPetActivity.OPERATE_PHONE) {
                preTaskActivity = activity
            }
            hiddenToEdge = false
            activity = RoamingPetActivity.OPERATE_PHONE
            dockOpen = false
            showBubble(
                liveStepHint.trim().take(22).ifBlank { "正在帮你操作手机…" },
                durationMs = 3_600L,
            )
            triggerJumpBounce()
        } else if (!isTaskRunning && wasTaskRunning) {
            wasTaskRunning = false
            heartBurstTick += 1
            triggerJumpBounce()
            showBubble("任务完成啦 ✦", durationMs = 3_200L)
            delay(2_200L)
            if (!isTaskRunning) {
                activity = preTaskActivity.takeIf { it != RoamingPetActivity.OPERATE_PHONE } ?: RoamingPetActivity.ROAM_WALK
            }
        }
    }

    LaunchedEffect(liveStepCount, liveStepHint) {
        if (isTaskRunning && liveStepHint.isNotBlank()) {
            showBubble(liveStepHint.trim().take(24), durationMs = 3_000L)
        }
    }

    // Auto-hide speech bubble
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
            .testTag("sol-3d-roaming-pet-stage"),
    ) {
        val stageW = constraints.maxWidth.toFloat().coerceAtLeast(360f)
        val stageH = constraints.maxHeight.toFloat().coerceAtLeast(640f)
        val topSafeY = with(density) { 82.dp.toPx() }
        val bottomSafeY = (stageH - with(density) { if (imeOpen) 260.dp.toPx() else 168.dp.toPx() } - petSizePx)
            .coerceAtLeast(topSafeY + 40f)
        val minX = with(density) { 10.dp.toPx() }
        val maxX = (stageW - petSizePx - minX).coerceAtLeast(minX + 10f)

        // Initialize starting coordinates near lower-right playground area
        if (petX < 0f || petY < 0f) {
            petX = (maxX * 0.86f).coerceIn(minX, maxX)
            petY = (bottomSafeY * 0.94f).coerceIn(topSafeY, bottomSafeY)
            targetX = (maxX * 0.25f).coerceIn(minX, maxX)
            targetY = petY
        }
        if (ballX < 0f || ballY < 0f) {
            ballX = (stageW * 0.35f).coerceIn(minX, stageW - ballSizePx - minX)
            ballY = (bottomSafeY + petSizePx - ballSizePx).coerceIn(topSafeY, stageH - ballSizePx)
        }

        // If user tucked the pet to the side edge, show a cute tiny peek tab to summon it back in 1 tap!
        if (hiddenToEdge && !isTaskRunning) {
            Surface(
                onClick = {
                    hiddenToEdge = false
                    triggerJumpBounce()
                    showBubble("我回来啦 ✦", 2_200L)
                },
                shape = RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp),
                color = if (isDark) Color(0xD81A2233) else Color(0xEEFFFFFF),
                border = BorderStroke(0.9.dp, Color(petState.skin.accentHex).copy(alpha = 0.55f)),
                shadowElevation = 6.dp,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(bottom = 172.dp)
                    .testTag("sol-roaming-pet-summon-tab"),
            ) {
                Row(
                    modifier = Modifier.padding(start = 8.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    SolStarPetAvatar(state = petState, size = 26.dp)
                    Text("‹", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color(petState.skin.accentHex))
                }
            }
            return@BoxWithConstraints
        }

        // 60 FPS Real-Time Physics, Roaming FSM, Soccer Ball Kinematics & Trail Loop
        LaunchedEffect(stageW, stageH, imeOpen, hiddenToEdge) {
            var lastNs = 0L
            while (true) {
                withFrameNanos { nowNs ->
                    if (lastNs == 0L) {
                        lastNs = nowNs
                        return@withFrameNanos
                    }
                    val dt = ((nowNs - lastNs) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                    lastNs = nowNs
                    animSec += dt

                    // Expire old pawprints
                    while (pawTrails.isNotEmpty() && animSec - pawTrails.first().bornSec > 1.85f) {
                        pawTrails.removeAt(0)
                    }

                    // Autonomous rich activity rotation when idle (never interrupts task or open dock!)
                    if (!isTaskRunning && !isDragging && !isFlung && !dockOpen && animSec >= stateSwitchAtSec) {
                        val pool = listOf(
                            RoamingPetActivity.ROAM_WALK,
                            RoamingPetActivity.PLAY_SOCCER,
                            RoamingPetActivity.DANCE,
                            RoamingPetActivity.PLAY_COMPUTER,
                            RoamingPetActivity.ROAM_WALK,
                        )
                        val next = pool.filterNot { it == activity }.randomOrNull() ?: RoamingPetActivity.ROAM_WALK
                        activity = next
                        stateSwitchAtSec = animSec + Random.nextFloat() * 7f + 9f
                        if (next == RoamingPetActivity.ROAM_WALK) {
                            targetX = minX + Random.nextFloat() * (maxX - minX)
                            targetY = topSafeY + Random.nextFloat() * (bottomSafeY - topSafeY)
                        } else if (next == RoamingPetActivity.PLAY_SOCCER) {
                            ballX = (stageW * (0.2f + Random.nextFloat() * 0.6f)).coerceIn(minX, stageW - ballSizePx - minX)
                            ballY = (bottomSafeY + petSizePx - ballSizePx * 1.6f).coerceIn(topSafeY, stageH - ballSizePx)
                            ballVx = if (Random.nextBoolean()) 210f else -210f
                            ballVy = -260f
                        }
                    }

                    // 1) Dragged / Flung Shimeji Physics
                    if (isDragging) {
                        // Position controlled directly by drag gesture
                    } else if (isFlung) {
                        val gravity = 1_450f
                        petVy += gravity * dt
                        petX += petVx * dt
                        petY += petVy * dt
                        petVx *= (1f - 0.8f * dt).coerceIn(0.5f, 1f)
                        if (petX < minX) {
                            petX = minX
                            petVx = abs(petVx) * 0.68f
                        } else if (petX > maxX) {
                            petX = maxX
                            petVx = -abs(petVx) * 0.68f
                        }
                        if (petY < topSafeY) {
                            petY = topSafeY
                            petVy = abs(petVy) * 0.55f
                        } else if (petY >= bottomSafeY) {
                            petY = bottomSafeY
                            if (abs(petVy) > 190f) {
                                petVy = -abs(petVy) * 0.48f
                            } else {
                                petVy = 0f
                                petVx *= 0.82f
                                if (abs(petVx) < 35f) {
                                    petVx = 0f
                                    isFlung = false
                                }
                            }
                        }
                    } else if (imeOpen) {
                        // Tuck politely to top-right when keyboard is up so user sees every chat line!
                        val safeX = maxX
                        val safeY = topSafeY + 6f
                        petX += (safeX - petX) * (6f * dt).coerceAtMost(1f)
                        petY += (safeY - petY) * (6f * dt).coerceAtMost(1f)
                    } else {
                        // 2) Activity-specific smooth 2D steering & soccer ball physics
                        when (activity) {
                            RoamingPetActivity.ROAM_WALK -> {
                                val dx = targetX - petX
                                val dy = targetY - petY
                                val dist = hypot(dx, dy)
                                if (dist < 16f) {
                                    targetX = minX + Random.nextFloat() * (maxX - minX)
                                    targetY = topSafeY + Random.nextFloat() * (bottomSafeY - topSafeY)
                                } else {
                                    val speed = 115f
                                    val stepX = (dx / dist) * speed * dt
                                    val stepY = (dy / dist) * speed * dt
                                    petX = (petX + stepX).coerceIn(minX, maxX)
                                    petY = (petY + stepY).coerceIn(topSafeY, bottomSafeY)
                                    if (abs(dx) > 4f) facingRight = dx >= 0f
                                    if (animSec - lastTrailSec > 0.30f) {
                                        lastTrailSec = animSec
                                        pawTrails.add(PawTrailDot(petX + petSizePx * 0.5f, petY + petSizePx * 0.86f, animSec))
                                        if (pawTrails.size > 10) pawTrails.removeAt(0)
                                    }
                                }
                            }

                            RoamingPetActivity.PLAY_SOCCER -> {
                                // Ball physics with gravity, bouncy floor & wall rebounds
                                val floorY = (bottomSafeY + petSizePx - ballSizePx).coerceAtLeast(topSafeY + 60f)
                                ballVy += 920f * dt
                                ballX += ballVx * dt
                                ballY += ballVy * dt
                                ballAngle += ballVx * dt * 1.9f
                                if (ballX < minX) {
                                    ballX = minX
                                    ballVx = abs(ballVx) * 0.82f
                                } else if (ballX > stageW - ballSizePx - minX) {
                                    ballX = stageW - ballSizePx - minX
                                    ballVx = -abs(ballVx) * 0.82f
                                }
                                if (ballY < topSafeY) {
                                    ballY = topSafeY
                                    ballVy = abs(ballVy) * 0.72f
                                } else if (ballY > floorY) {
                                    ballY = floorY
                                    ballVy = if (abs(ballVy) > 95f) -abs(ballVy) * 0.72f else 0f
                                    ballVx *= (1f - 0.55f * dt).coerceIn(0.6f, 1f)
                                }

                                // Pet sprints toward the soccer ball and kicks it!
                                val desiredPetX = (ballX - petSizePx * 0.35f).coerceIn(minX, maxX)
                                val desiredPetY = (ballY - petSizePx * 0.55f).coerceIn(topSafeY, bottomSafeY)
                                val dx = desiredPetX - petX
                                val dy = desiredPetY - petY
                                val dist = hypot(dx, dy)
                                if (dist > 14f) {
                                    val chaseSpeed = 235f
                                    petX = (petX + (dx / dist) * chaseSpeed * dt).coerceIn(minX, maxX)
                                    petY = (petY + (dy / dist) * chaseSpeed * dt).coerceIn(topSafeY, bottomSafeY)
                                    if (abs(dx) > 3f) facingRight = dx >= 0f
                                } else {
                                    // Kick the ball cleanly across the screen!
                                    val kickDir = if (petX < stageW * 0.5f) 1f else -1f
                                    facingRight = kickDir > 0f
                                    ballVx = kickDir * (310f + Random.nextFloat() * 190f)
                                    ballVy = -(340f + Random.nextFloat() * 170f)
                                    kickBurstTick += 1
                                }
                            }

                            RoamingPetActivity.OPERATE_PHONE -> {
                                // During live task execution, glide smoothly near the lower-right side so it accompanies the task without blocking text!
                                val anchorX = (maxX * 0.92f).coerceIn(minX, maxX)
                                val anchorY = (bottomSafeY * 0.92f).coerceIn(topSafeY, bottomSafeY)
                                petX += (anchorX - petX) * (4.5f * dt).coerceAtMost(1f)
                                petY += (anchorY - petY) * (4.5f * dt).coerceAtMost(1f)
                                facingRight = false
                            }

                            RoamingPetActivity.DANCE,
                            RoamingPetActivity.PLAY_COMPUTER,
                            RoamingPetActivity.NAP,
                            -> {
                                // Stay comfortably settled inside safe bounds
                                petX = petX.coerceIn(minX, maxX)
                                petY = petY.coerceIn(topSafeY, bottomSafeY)
                            }
                        }
                    }
                }
            }
        }

        // Layer 1: Non-touchable luminous pawprint trail & stage effects canvas
        val accentCol = Color(petState.skin.accentHex)
        val glowCol = Color(petState.skin.secondaryGlowHex)
        Canvas(modifier = Modifier.fillMaxSize()) {
            // Pawprint trail when roaming
            pawTrails.forEach { dot ->
                val age = (animSec - dot.bornSec).coerceIn(0f, 1.85f)
                val alpha = (1f - age / 1.85f) * 0.35f
                if (alpha > 0.02f) {
                    drawCircle(accentCol.copy(alpha = alpha), radius = 4.2.dp.toPx(), center = Offset(dot.x, dot.y))
                    drawCircle(accentCol.copy(alpha = alpha * 0.75f), radius = 2.0.dp.toPx(), center = Offset(dot.x - 4.5.dp.toPx(), dot.y - 4.dp.toPx()))
                    drawCircle(accentCol.copy(alpha = alpha * 0.75f), radius = 2.0.dp.toPx(), center = Offset(dot.x, dot.y - 5.5.dp.toPx()))
                    drawCircle(accentCol.copy(alpha = alpha * 0.75f), radius = 2.0.dp.toPx(), center = Offset(dot.x + 4.5.dp.toPx(), dot.y - 4.dp.toPx()))
                }
            }

            // Dance spotlight cone under pet feet
            if (activity == RoamingPetActivity.DANCE && !isDragging) {
                val cx = petX + petSizePx * 0.5f
                val floorCy = petY + petSizePx * 0.94f
                val pulse = 0.85f + 0.15f * sin(animSec * 6.5f)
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

        // Layer 2: Interactive 3D Shaded Soccer Ball (tap it to pass with the pet!)
        if (activity == RoamingPetActivity.PLAY_SOCCER && !imeOpen) {
            Box(
                modifier = Modifier
                    .offset { IntOffset(ballX.roundToInt(), ballY.roundToInt()) }
                    .size(ballSizeDp)
                    .pointerInput(Unit) {
                        detectTapGestures {
                            // User kicks/passes the ball!
                            ballVx = (if (ballX < petX) 1f else -1f) * 340f
                            ballVy = -380f
                            kickBurstTick += 1
                            showBubble("传得好！接球 ⚽", 1_800L)
                        }
                    },
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    drawSoccerBall3D(rotationDeg = ballAngle)
                }
            }
        }

        // Layer 3: The Living 3D Pet + Contextual Props (Mini Laptop / Glowing Phone / Musical Notes / Hearts)
        val effectiveMood = when {
            isTaskRunning || activity == RoamingPetActivity.OPERATE_PHONE -> StarPetMood.WORKING
            activity == RoamingPetActivity.PLAY_COMPUTER -> StarPetMood.THINKING
            activity == RoamingPetActivity.DANCE || activity == RoamingPetActivity.PLAY_SOCCER -> StarPetMood.HAPPY
            activity == RoamingPetActivity.NAP -> StarPetMood.SLEEPING
            else -> petState.mood
        }
        val strideHopY = when {
            isDragging -> 0f
            activity == RoamingPetActivity.ROAM_WALK -> -abs(sin(animSec * 7.5f)) * 9f
            activity == RoamingPetActivity.PLAY_SOCCER -> -abs(sin(animSec * 11f)) * 12f
            activity == RoamingPetActivity.DANCE -> -abs(sin(animSec * 8.4f)) * 14f
            activity == RoamingPetActivity.OPERATE_PHONE -> -abs(sin(animSec * 5.2f)) * 3.5f
            else -> 0f
        }
        val bodyTiltZ = when {
            isDragging -> (petVx * 0.03f).coerceIn(-18f, 18f)
            activity == RoamingPetActivity.DANCE -> sin(animSec * 4.2f) * 14f
            activity == RoamingPetActivity.ROAM_WALK -> sin(animSec * 7.5f) * 5.5f
            activity == RoamingPetActivity.PLAY_SOCCER -> sin(animSec * 11f) * 8.5f
            activity == RoamingPetActivity.PLAY_COMPUTER -> sin(animSec * 9f) * 2.5f
            else -> 0f
        }
        val squashVal = jumpSquash.value
        val scaleXAnim = (if (facingRight) 1f else -1f) * (1f - squashVal * 0.12f)
        val scaleYAnim = 1f + squashVal * 0.16f

        Box(
            modifier = Modifier
                .offset { IntOffset(petX.roundToInt(), (petY + strideHopY - squashVal * 26f).roundToInt()) }
                .size(petSizeDp)
                .pointerInput(petState.name) {
                    detectTapGestures(
                        onTap = {
                            if (dockOpen) {
                                dockOpen = false
                            } else {
                                heartBurstTick += 1
                                triggerJumpBounce()
                                val reply = onPetHead()
                                showBubble(reply.take(26), 2_600L)
                            }
                        },
                        onDoubleTap = {
                            if (!isTaskRunning) {
                                activity = activity.nextFunActivity()
                                stateSwitchAtSec = animSec + 14f
                                triggerJumpBounce()
                                showBubble("${activity.emoji} ${activity.labelZh}!", 2_000L)
                            }
                        },
                        onLongPress = {
                            dockOpen = !dockOpen
                            triggerJumpBounce()
                        },
                    )
                }
                .pointerInput(stageW, stageH) {
                    detectDragGestures(
                        onDragStart = {
                            isDragging = true
                            isFlung = false
                            dockOpen = false
                            petVx = 0f
                            petVy = 0f
                        },
                        onDragEnd = {
                            isDragging = false
                            isFlung = hypot(petVx, petVy) > 120f
                            if (isFlung) {
                                showBubble("起飞啦~ ✦", 1_600L)
                            }
                        },
                        onDragCancel = {
                            isDragging = false
                            isFlung = false
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            petX = (petX + dragAmount.x).coerceIn(minX, maxX)
                            petY = (petY + dragAmount.y).coerceIn(topSafeY, bottomSafeY)
                            petVx = (petVx * 0.55f + dragAmount.x * 28f).coerceIn(-1200f, 1200f)
                            petVy = (petVy * 0.55f + dragAmount.y * 28f).coerceIn(-1200f, 1200f)
                            if (abs(dragAmount.x) > 1.5f) facingRight = dragAmount.x >= 0f
                        },
                    )
                }
                .testTag("sol-roaming-pet-body"),
        ) {
            // Core Pixar 3D Avatar with dynamic squash/stretch, facing flip & groove tilt
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scaleXAnim
                        scaleY = scaleYAnim
                        rotationZ = bodyTiltZ
                        cameraDistance = 12f * density.density
                    },
            ) {
                SolStarPetAvatar(
                    state = petState.copy(mood = effectiveMood),
                    size = petSizeDp,
                )
            }

            // Contextual 3D Animated Props (Mini Smartphone / Holographic Laptop / Musical Notes / Sparkles)
            Canvas(modifier = Modifier.fillMaxSize()) {
                when (activity) {
                    RoamingPetActivity.OPERATE_PHONE -> drawAnimatedMiniPhoneProp(
                        phase = animSec,
                        accent = accentCol,
                        facingRight = facingRight,
                    )
                    RoamingPetActivity.PLAY_COMPUTER -> drawAnimatedMiniLaptopProp(
                        phase = animSec,
                        accent = accentCol,
                        facingRight = facingRight,
                    )
                    RoamingPetActivity.DANCE -> drawFloatingMusicNotes(
                        phase = animSec,
                        accent = accentCol,
                        glow = glowCol,
                    )
                    else -> Unit
                }
                if (heartBurstTick > 0) {
                    drawTinyAffectionSparkles(phase = animSec + heartBurstTick * 0.37f, accent = Color(0xFFFF8BA7))
                }
            }
        }

        // Layer 4: Floating Speech / Status Bubble right above the pet
        val bubbleDisplay = bubbleText ?: if (isTaskRunning) solTr("正在帮你操作手机…") else null
        if (bubbleDisplay != null && !dockOpen) {
            val bubbleX = (petX - with(density) { 42.dp.toPx() }).coerceIn(minX, stageW - with(density) { 186.dp.toPx() })
            val bubbleY = (petY - with(density) { 36.dp.toPx() }).coerceAtLeast(topSafeY - 20f)
            Surface(
                shape = SolShapes.Pill,
                color = if (isDark) Color(0xEB151D2E) else Color(0xF5FFFFFF),
                border = BorderStroke(0.9.dp, accentCol.copy(alpha = 0.55f)),
                shadowElevation = 6.dp,
                modifier = Modifier
                    .offset { IntOffset(bubbleX.roundToInt(), bubbleY.roundToInt()) }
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

        // Layer 5: Floating Interactive Action Dock (triggered on Long-Press!)
        AnimatedVisibility(
            visible = dockOpen,
            enter = fadeIn(tween(150)) + scaleIn(initialScale = 0.88f),
            exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.90f),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 14.dp, vertical = 144.dp),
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
                                        hiddenToEdge = true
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
                                    stateSwitchAtSec = animSec + 18f
                                    dockOpen = false
                                    triggerJumpBounce()
                                    showBubble("${act.emoji} ${act.labelZh}", 2_200L)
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
                                heartBurstTick += 1
                                triggerJumpBounce()
                                showBubble(onFeedPet().take(24), 2_500L)
                            },
                            shape = SolShapes.Pill,
                            color = Color(0xFFFFB74D).copy(alpha = 0.22f),
                        ) {
                            Text(
                                text = "🍪 ${solTr("投喂", "Feed")}",
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                color = Color(0xFFD97706),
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
    val transition = rememberInfiniteTransition(label = "petOpPhoneBanner")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            tween(durationMillis = 2_200, easing = LinearEasing),
            RepeatMode.Restart,
        ),
        label = "phonePhase",
    )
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
                    drawAnimatedMiniPhoneProp(phase = phase, accent = accent, facingRight = true)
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
            // Mini animated touch indicator dot
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(accent.copy(alpha = 0.55f + 0.45f * abs(sin(phase)))),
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

    // Holographic glow behind miniature phone
    drawRoundRect(
        color = accent.copy(alpha = 0.28f),
        topLeft = Offset(px - 3f, py - 3f),
        size = Size(phoneW + 6f, phoneH + 6f),
        cornerRadius = CornerRadius(7f, 7f),
    )
    // Sleek dark titanium bezel
    drawRoundRect(
        color = Color(0xFF0F172A),
        topLeft = Offset(px, py),
        size = Size(phoneW, phoneH),
        cornerRadius = CornerRadius(5.5f, 5.5f),
    )
    // Luminous active screen inside mini phone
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
    // Mini UI cards on screen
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

    // Animated paw tap + expanding holographic touch ripple on the miniature screen!
    val tapCycle = (phase * 2.2f) % 1f
    val tapX = px + phoneW * (0.35f + 0.32f * sin(phase * 1.4f))
    val tapY = py + phoneH * (0.48f + 0.22f * cos(phase * 1.9f))
    drawCircle(
        color = Color.White.copy(alpha = (1f - tapCycle) * 0.9f),
        radius = (2f + tapCycle * phoneW * 0.45f),
        center = Offset(tapX, tapY),
        style = Stroke(width = 1.6f),
    )
    // Cute tapping paw orb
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

    // Laptop screen lid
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
    // Live scrolling syntax-highlighted code lines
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
    // Silver keyboard deck
    drawRoundRect(
        color = Color(0xFFCBD5E1),
        topLeft = Offset(lx - 3f, ly + lh),
        size = Size(lw + 6f, 4.5f),
        cornerRadius = CornerRadius(2f, 2f),
    )
    // Bongo-Cat style alternating typing paws!
    val leftUp = sin(phase * 14f) > 0f
    val p1Y = ly + lh - if (leftUp) 3.5f else 0.5f
    val p2Y = ly + lh - if (!leftUp) 3.5f else 0.5f
    drawCircle(Color(0xFFFFF7ED), radius = w * 0.048f, center = Offset(lx + lw * 0.28f, p1Y))
    drawCircle(Color(0xFFFFF7ED), radius = w * 0.048f, center = Offset(lx + lw * 0.72f, p2Y))
    // Tiny glow pulse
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

private fun DrawScope.drawTinyAffectionSparkles(phase: Float, accent: Color) {
    val w = size.width
    val h = size.height
    val t = (phase * 0.9f) % 1f
    val alpha = ((1f - t) * 0.7f).coerceIn(0f, 0.7f)
    if (alpha < 0.05f) return
    val y = h * (0.22f - t * 0.18f)
    drawCircle(accent.copy(alpha = alpha), radius = 3.4f, center = Offset(w * 0.26f, y))
    drawCircle(Color(0xFFFFDF7E).copy(alpha = alpha), radius = 2.8f, center = Offset(w * 0.76f, y + 6f))
}

private fun DrawScope.drawSoccerBall3D(rotationDeg: Float) {
    val r = size.minDimension * 0.48f
    val c = Offset(size.width * 0.5f, size.height * 0.5f)
    // Soft shadow under ball
    drawCircle(Color(0x33000000), radius = r * 0.92f, center = Offset(c.x, c.y + r * 0.22f))
    // 3D lit glossy white soccer sphere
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
        // Classic pentagon soccer patches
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
