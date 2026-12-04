/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.7.0 3D Living Interactive Companion)
 */

package ai.sol.next.pet

import ai.sol.next.R
import ai.sol.next.ui.theme.SolTheme
import androidx.annotation.DrawableRes
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

private val APPROVAL_AMBER = Color(0xFFF5A524)
private val FOCUS_CYAN = Color(0xFF3E8BFF)
private val ORBIT_CYAN = Color(0xFF4BE3FF)
private val ORBIT_CYAN_CORE = Color(0xFFE8FCFF)
private val SLEEP_BLUE_LIGHT = Color(0xFF6B8FD6)
private val SLEEP_BLUE_DARK = Color(0xFFA7D3FF)
private val HEART_GOLD = Color(0xFFFFCA58)
private val HEART_ROSE = Color(0xFFFF8BA7)
private val SPARKLE_GOLD = Color(0xFFFFDF7E)

private class OverlayPaths {
    val heart = Path()
    val sparkle = Path()
    val zzz = Path()
}

private class AnimJobHolder(
    var bounce: Job? = null,
    var burst: Job? = null,
    var lastLocalTriggerMs: Long = 0L,
)

/**
 * Single source of truth mapping each 3D Living Companion [StarPetSkin] and [StarPetMood]
 * to its studio-rendered zero-halo transparent 3D WebP drawable resource.
 */
@DrawableRes
internal fun resolvePet3dDrawableRes(skin: StarPetSkin, mood: StarPetMood): Int = when (skin) {
    StarPetSkin.SPIRIT_FOX -> when (mood) {
        StarPetMood.SLEEPING -> R.drawable.sol_pet_3d_shuo_sleep
        StarPetMood.THINKING,
        StarPetMood.WORKING,
        StarPetMood.FOCUSING,
        -> R.drawable.sol_pet_3d_shuo_work
        else -> R.drawable.sol_pet_3d_shuo_idle
    }
    StarPetSkin.CLOUD_CAPYBARA -> when (mood) {
        StarPetMood.SLEEPING -> R.drawable.sol_pet_3d_capybara_sleep
        StarPetMood.WORKING,
        StarPetMood.THINKING,
        StarPetMood.CELEBRATING,
        StarPetMood.HAPPY,
        -> R.drawable.sol_pet_3d_capybara_happy
        else -> R.drawable.sol_pet_3d_capybara_idle
    }
    StarPetSkin.OBSIDIAN_CAT -> R.drawable.sol_pet_3d_mo_idle
    StarPetSkin.LUMINA_JELLY -> R.drawable.sol_pet_3d_xi_idle
}

/**
 * **Sol Next v9.7.0 — Pixar / HyperOS / Muse-Grade 3D Living Interactive Companion Avatar**
 *
 * Renders our studio-grade transparent 3D plush/ceramic/glass WebP figurines with:
 * - Smooth [Crossfade] mood-pose morphing (`idle` / `sleep` / `work` / `happy`)
 * - Real-time 3D perspective camera physics (`cameraDistance = 12f * density`, gentle ambient sway & breathing)
 * - Interactive touch drag / finger petting (`interactive = true`) tilting up to ±22° toward the user's finger
 * - Pixar volume-preserving squash-and-stretch spring bounce + floating golden hearts & sparkles burst
 * - Dynamic feathered 3D ground contact shadow responding live to hover height & jump lift
 * - Live mood halos: concentric voice-RMS soundwaves, volumetric 3D tilted holographic cyan orbital ring,
 *   drifting `z Z z` sleep bubbles, circular focus progress ring, and warm amber approval ring
 * - Full [SolTheme.reduceMotion] accessibility compliance
 */
@Composable
fun SolStarPetAvatar(
    state: StarPetState,
    size: Dp = 68.dp,
    modifier: Modifier = Modifier,
    voiceLevel: Float = state.voiceAmplitude,
    interactive: Boolean = false,
    onPet: (() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    lowPowerIdle: Boolean = false,
) {
    val mood = state.mood
    val skin = state.skin
    val density = LocalDensity.current
    val reduceMotion = SolTheme.reduceMotion
    val isDark = SolTheme.colors.bg.luminance() < 0.5f
    val scope = rememberCoroutineScope()

    val currentOnPet by rememberUpdatedState(onPet)
    val currentOnClick by rememberUpdatedState(onClick)

    val drawableRes = resolvePet3dDrawableRes(skin, mood)

    val smoothVoice by animateFloatAsState(
        targetValue = if (reduceMotion) 0f else voiceLevel.coerceIn(0f, 1f),
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow,
        ),
        label = "pet3dVoiceRms",
    )

    val showOrbitalRing = mood == StarPetMood.WORKING || mood == StarPetMood.THINKING
    val showVoiceRipples = smoothVoice > 0.05f || mood == StarPetMood.LISTENING
    val showSleepZzz = mood == StarPetMood.SLEEPING

    // Zero-recomposition ambient motion:
    // - Tiny badge/pill/chat avatars (<= 44.dp) and lowPowerIdle mode stay completely static at 0 FPS / 0% GPU.
    // - Active hero avatars defer ALL State<Float> reads into graphicsLayer {} & Canvas {} DrawScope
    //   so Compose recomposition stays at 0/sec even on 120Hz displays!
    val runHeroLivingMotion = !reduceMotion && !lowPowerIdle && size > 44.dp
    val staticBreath = remember { mutableFloatStateOf(0.4f) }
    val staticZero = remember { mutableFloatStateOf(0f) }
    val staticOrbit = remember { mutableFloatStateOf(0.25f) }
    val staticSleep = remember { mutableFloatStateOf(0.35f) }
    val staticRipple = remember { mutableFloatStateOf(0.35f) }

    val breathState: androidx.compose.runtime.State<Float>
    val swayState: androidx.compose.runtime.State<Float>
    val orbitState: androidx.compose.runtime.State<Float>
    val sleepState: androidx.compose.runtime.State<Float>
    val rippleState: androidx.compose.runtime.State<Float>

    if (!runHeroLivingMotion) {
        breathState = staticBreath
        swayState = staticZero
        orbitState = staticOrbit
        sleepState = staticSleep
        rippleState = staticRipple
    } else {
        val motion = rememberInfiniteTransition(label = "pet3dLivingMotion")
        breathState = motion.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                tween(
                    durationMillis = when (mood) {
                        StarPetMood.WORKING, StarPetMood.CELEBRATING -> 1_150
                        StarPetMood.LISTENING -> 1_350
                        StarPetMood.SLEEPING -> 3_800
                        StarPetMood.FOCUSING -> 3_200
                        else -> 2_600
                    },
                    easing = FastOutSlowInEasing,
                ),
                RepeatMode.Reverse,
            ),
            label = "breath",
        )
        swayState = motion.animateFloat(
            initialValue = 0f,
            targetValue = (2.0 * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                tween(
                    durationMillis = when (mood) {
                        StarPetMood.SLEEPING -> 7_200
                        StarPetMood.WORKING, StarPetMood.CELEBRATING -> 3_400
                        else -> 5_200
                    },
                    easing = LinearEasing,
                ),
                RepeatMode.Restart,
            ),
            label = "sway",
        )
        orbitState = if (showOrbitalRing) {
            motion.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    tween(durationMillis = 2_800, easing = LinearEasing),
                    RepeatMode.Restart,
                ),
                label = "orbit",
            )
        } else staticOrbit
        sleepState = if (showSleepZzz) {
            motion.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    tween(durationMillis = 3_600, easing = LinearEasing),
                    RepeatMode.Restart,
                ),
                label = "sleepDrift",
            )
        } else staticSleep
        rippleState = if (showVoiceRipples) {
            motion.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    tween(durationMillis = 1_650, easing = LinearEasing),
                    RepeatMode.Restart,
                ),
                label = "voiceRipple",
            )
        } else staticRipple
    }

    // Interactive touch 3D tilt targets (up to ±22° toward user's finger)
    var targetTouchRotY by remember { mutableFloatStateOf(0f) }
    var targetTouchRotX by remember { mutableFloatStateOf(0f) }
    var isFingerPressed by remember { mutableFloatStateOf(0f) }

    val touchRotY by animateFloatAsState(
        targetValue = if (reduceMotion) 0f else targetTouchRotY,
        animationSpec = spring(dampingRatio = 0.62f, stiffness = Spring.StiffnessMediumLow),
        label = "touchRotY",
    )
    val touchRotX by animateFloatAsState(
        targetValue = if (reduceMotion) 0f else targetTouchRotX,
        animationSpec = spring(dampingRatio = 0.62f, stiffness = Spring.StiffnessMediumLow),
        label = "touchRotX",
    )
    val pressSquash by animateFloatAsState(
        targetValue = if (reduceMotion) 0f else isFingerPressed,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium),
        label = "pressSquash",
    )

    // Pixar volume-preserving squash-and-stretch spring bounce + floating hearts/sparkles burst
    val squashX = remember { Animatable(1f) }
    val squashY = remember { Animatable(1f) }
    val jumpLift = remember { Animatable(0f) }
    val errorShake = remember { Animatable(0f) }
    val burstProgress = remember { Animatable(1f) }
    var burstSeed by remember { mutableIntStateOf(0) }
    val animJobs = remember { AnimJobHolder() }

    fun triggerPetHeartsAndBounce(withHearts: Boolean, fromLocalGesture: Boolean = false) {
        if (reduceMotion) return
        if (fromLocalGesture) {
            animJobs.lastLocalTriggerMs = System.currentTimeMillis()
        }
        animJobs.bounce?.cancel()
        animJobs.bounce = scope.launch {
            // Phase 1: Anticipation squash (1.14 / 0.88)
            val s1 = launch { squashX.animateTo(1.14f, tween(85, easing = FastOutSlowInEasing)) }
            val s2 = launch { squashY.animateTo(0.88f, tween(85, easing = FastOutSlowInEasing)) }
            val s3 = launch { jumpLift.animateTo(-0.18f, tween(85, easing = FastOutSlowInEasing)) }
            s1.join()
            s2.join()
            s3.join()

            // Phase 2: Joyful Pixar elastic stretch + upward hop (0.94 / 1.07)
            val r1 = launch {
                squashX.animateTo(
                    0.94f,
                    spring(dampingRatio = 0.56f, stiffness = Spring.StiffnessMedium),
                )
            }
            val r2 = launch {
                squashY.animateTo(
                    1.07f,
                    spring(dampingRatio = 0.56f, stiffness = Spring.StiffnessMedium),
                )
            }
            val r3 = launch {
                jumpLift.animateTo(
                    1.0f,
                    spring(dampingRatio = 0.54f, stiffness = Spring.StiffnessMedium),
                )
            }
            r1.join()
            r2.join()
            r3.join()

            // Phase 3: Volume-preserving settle back to rest (1.0 / 1.0)
            launch { squashX.animateTo(1.0f, spring(dampingRatio = 0.48f, stiffness = Spring.StiffnessMediumLow)) }
            launch { squashY.animateTo(1.0f, spring(dampingRatio = 0.48f, stiffness = Spring.StiffnessMediumLow)) }
            launch { jumpLift.animateTo(0f, spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMediumLow)) }
        }
        if (withHearts) {
            burstSeed += 1
            animJobs.burst?.cancel()
            animJobs.burst = scope.launch {
                burstProgress.snapTo(0f)
                burstProgress.animateTo(1f, tween(durationMillis = 920, easing = FastOutSlowInEasing))
            }
        }
    }

    // Respond organically to mood changes & store interactions
    LaunchedEffect(mood, state.lastInteractionMs, reduceMotion) {
        if (reduceMotion) {
            squashX.snapTo(1f)
            squashY.snapTo(1f)
            jumpLift.snapTo(0f)
            errorShake.snapTo(0f)
            burstProgress.snapTo(1f)
            return@LaunchedEffect
        }
        when (mood) {
            StarPetMood.HAPPY, StarPetMood.CELEBRATING -> {
                val recentlyTriggeredLocally = System.currentTimeMillis() - animJobs.lastLocalTriggerMs < 350L
                if (!recentlyTriggeredLocally && (state.lastInteractionMs > 0L || mood == StarPetMood.CELEBRATING)) {
                    triggerPetHeartsAndBounce(withHearts = true, fromLocalGesture = false)
                }
            }
            StarPetMood.ERROR -> {
                errorShake.snapTo(0f)
                errorShake.animateTo(
                    0f,
                    keyframes {
                        durationMillis = 420
                        -1f at 60 using LinearEasing
                        1f at 140 using LinearEasing
                        -0.6f at 220 using LinearEasing
                        0.6f at 300 using LinearEasing
                        0f at 420
                    },
                )
            }
            else -> {
                errorShake.snapTo(0f)
            }
        }
    }

    // Pre-compute static mood/size parameters (actual animated breath/sway reads are deferred into
    // graphicsLayer {} and Canvas {} DrawScope for 0 recompositions/sec on 120Hz displays!)
    val ampY = when (mood) {
        StarPetMood.SLEEPING -> 2.4f
        StarPetMood.FOCUSING -> 4.0f
        StarPetMood.WORKING, StarPetMood.CELEBRATING -> 8.5f
        StarPetMood.LISTENING -> 6.2f
        else -> 7.0f
    }
    val ampX = when (mood) {
        StarPetMood.SLEEPING -> 1.2f
        StarPetMood.FOCUSING -> 1.8f
        else -> 3.0f
    }
    val pressScaleX = 1f + 0.045f * pressSquash
    val pressScaleY = 1f - 0.040f * pressSquash
    val sizeScale = (size.value / 96f).coerceIn(0.45f, 1.6f)
    val hoverAmpDp = when {
        !runHeroLivingMotion -> 0f
        mood == StarPetMood.SLEEPING -> 0.9f
        skin == StarPetSkin.LUMINA_JELLY -> 4.2f
        mood == StarPetMood.WORKING || mood == StarPetMood.CELEBRATING -> 3.6f
        mood == StarPetMood.LISTENING -> 2.8f
        else -> 2.6f
    } * sizeScale
    val vocalBounceDp = if (reduceMotion) 0f else smoothVoice * 4.4f * sizeScale
    val maxExpectedLift = (hoverAmpDp + 5.8f * sizeScale + 4.4f * sizeScale).coerceAtLeast(1f)

    val focusActive = state.isFocusActive || mood == StarPetMood.FOCUSING
    val focusRemainingFraction = if (state.isFocusActive) {
        (1f - state.focusProgress()).coerceIn(0.04f, 1f)
    } else if (mood == StarPetMood.FOCUSING) {
        0.75f
    } else {
        0f
    }
    val needsApproval = mood == StarPetMood.NEEDS_APPROVAL || mood == StarPetMood.WAITING || state.hasPendingApproval

    val overlayPaths = remember { OverlayPaths() }
    val interactionSource = remember { MutableInteractionSource() }

    val gestureModifier = when {
        interactive -> {
            val tapSlopPx = with(density) { 12.dp.toPx() }
            val rubTriggerPx = with(density) { 28.dp.toPx() }
            Modifier.pointerInput(reduceMotion) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val boxW = this.size.width.toFloat().coerceAtLeast(1f)
                    val boxH = this.size.height.toFloat().coerceAtLeast(1f)

                    fun updateTiltFor(pos: Offset) {
                        if (reduceMotion) return
                        val nx = ((pos.x / boxW) * 2f - 1f).coerceIn(-1f, 1f)
                        val ny = ((pos.y / boxH) * 2f - 1f).coerceIn(-1f, 1f)
                        targetTouchRotY = nx * 22f
                        targetTouchRotX = -ny * 22f
                    }

                    isFingerPressed = 1f
                    updateTiltFor(down.position)

                    var lastPos = down.position
                    var totalDrag = 0f
                    var rubPetTriggered = false

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            change.consume()
                            break
                        }
                        val pos = change.position
                        val delta = hypot(pos.x - lastPos.x, pos.y - lastPos.y)
                        totalDrag += delta
                        lastPos = pos
                        updateTiltFor(pos)

                        if (totalDrag > 4f) {
                            change.consume()
                        }
                        if (!rubPetTriggered && totalDrag >= rubTriggerPx) {
                            rubPetTriggered = true
                            triggerPetHeartsAndBounce(withHearts = true, fromLocalGesture = true)
                            currentOnPet?.invoke() ?: currentOnClick?.invoke()
                        }
                    }

                    // Smooth spring release back to neutral 3D pose
                    isFingerPressed = 0f
                    targetTouchRotY = 0f
                    targetTouchRotX = 0f

                    if (!rubPetTriggered) {
                        triggerPetHeartsAndBounce(withHearts = true, fromLocalGesture = true)
                        if (totalDrag <= tapSlopPx) {
                            currentOnClick?.invoke() ?: currentOnPet?.invoke()
                        } else {
                            currentOnPet?.invoke() ?: currentOnClick?.invoke()
                        }
                    }
                }
            }
        }
        onClick != null -> {
            Modifier.clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = {
                    triggerPetHeartsAndBounce(withHearts = true, fromLocalGesture = true)
                    currentOnClick?.invoke()
                },
            )
        }
        else -> Modifier
    }

    Box(
        modifier = modifier
            .size(size)
            .then(gestureModifier),
        contentAlignment = Alignment.Center,
    ) {
        // Layer 0 + 1: Studio ambient glow, voice ripples, focus/approval rings,
        // back half of 3D holographic cyan orbital ring, and dynamic feathered ground contact shadow
        Canvas(modifier = Modifier.fillMaxSize()) {
            if (this.size.width <= 1f || this.size.height <= 1f) return@Canvas
            val curBreath = breathState.value
            val curSway = swayState.value
            val curIdleRotY = if (runHeroLivingMotion) sin(curSway) * ampY else 0f
            val curCombinedRotY = (curIdleRotY + touchRotY).coerceIn(-25f, 25f)
            val curJumpDp = if (reduceMotion) 0f else jumpLift.value * 5.8f * sizeScale
            val curTotalLiftDp = hoverAmpDp * curBreath + vocalBounceDp + curJumpDp
            val curLiftFrac = (curTotalLiftDp / maxExpectedLift).coerceIn(-0.15f, 1f)
            drawBackHaloAndShadow(
                skin = skin,
                mood = mood,
                isDark = isDark,
                breath = curBreath,
                voice = smoothVoice,
                ripplePhase = rippleState.value,
                orbitPhase = orbitState.value,
                liftFraction = curLiftFrac,
                tiltRotYDeg = curCombinedRotY,
                focusActive = focusActive,
                focusRemainingFraction = focusRemainingFraction,
                needsApproval = needsApproval,
                showOrbitalRing = showOrbitalRing,
                showVoiceRipples = showVoiceRipples,
            )
        }

        // Layer 2: 3D Studio WebP Figurine + Equipped Accessory in 3D lockstep (0 Compose recompositions!)
        val accessory = state.accessory
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = size * 0.065f)
                .graphicsLayer {
                    val curBreath = breathState.value
                    val curSway = swayState.value
                    val curIdleRotY = if (runHeroLivingMotion) sin(curSway) * ampY else 0f
                    val curIdleRotX = if (runHeroLivingMotion) cos(curSway) * ampX else 0f
                    val curBreathScaleY = if (!runHeroLivingMotion) 1f else 1f + 0.030f * curBreath + 0.042f * smoothVoice
                    val curBreathScaleX = if (!runHeroLivingMotion) 1f else 1f + 0.012f * curBreath - 0.016f * smoothVoice
                    val curJumpDp = if (reduceMotion) 0f else jumpLift.value * 5.8f * sizeScale
                    val curTotalLiftDp = hoverAmpDp * curBreath + vocalBounceDp + curJumpDp
                    cameraDistance = 12f * this.density
                    transformOrigin = TransformOrigin(0.5f, 0.72f)
                    rotationX = (curIdleRotX + touchRotX).coerceIn(-24f, 24f)
                    rotationY = (curIdleRotY + touchRotY).coerceIn(-25f, 25f)
                    scaleX = (curBreathScaleX * pressScaleX * squashX.value).coerceIn(0.84f, 1.22f)
                    scaleY = (curBreathScaleY * pressScaleY * squashY.value).coerceIn(0.82f, 1.20f)
                    translationY = (-curTotalLiftDp).dp.toPx()
                    translationX = (3.2f * sizeScale).dp.toPx() * errorShake.value
                },
            contentAlignment = Alignment.Center,
        ) {
            if (accessory == StarPetAccessory.STAR_CAPE) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    if (this.size.width <= 1f || this.size.height <= 1f) return@Canvas
                    drawStarCapeBack(breath = breathState.value, accentHex = skin.accentHex)
                }
            }
            Crossfade(
                targetState = drawableRes,
                animationSpec = tween(
                    durationMillis = if (reduceMotion) 0 else 360,
                    easing = FastOutSlowInEasing,
                ),
                label = "pet3dPoseCrossfade",
            ) { resId ->
                Image(
                    painter = painterResource(id = resId),
                    contentDescription = state.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (accessory != StarPetAccessory.NONE) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    if (this.size.width <= 1f || this.size.height <= 1f) return@Canvas
                    drawEquippedAccessoryFront(
                        accessory = accessory,
                        breath = breathState.value,
                        accentColor = Color(skin.accentHex),
                    )
                }
            }
        }

        // Layer 3: Foreground 3D overlays (front half of cyan holographic orbit, drifting sleep zZz,
        // and golden 3D petting hearts + star sparkles burst — reads all states inside DrawScope!)
        Canvas(modifier = Modifier.fillMaxSize()) {
            if (this.size.width <= 1f || this.size.height <= 1f) return@Canvas
            if (showOrbitalRing) {
                drawHolographicOrbitHalf(
                    orbitPhase = orbitState.value,
                    isFrontHalf = true,
                    isDark = isDark,
                )
            }
            if (showSleepZzz) {
                drawDriftingSleepZzz(
                    sleepPhase = sleepState.value,
                    isDark = isDark,
                    zzzPath = overlayPaths.zzz,
                )
            }
            val bp = burstProgress.value
            if (bp < 0.995f) {
                drawPettingHeartsAndSparkles(
                    progress = bp,
                    seed = burstSeed,
                    paths = overlayPaths,
                )
            }
        }
    }
}

private fun DrawScope.drawStarCapeBack(breath: Float, accentHex: Long) {
    if (size.width <= 1f || size.height <= 1f) return
    val w = size.width
    val h = size.height
    val flutter = (breath - 0.5f) * w * 0.03f
    val cape = Path().apply {
        moveTo(w * 0.28f, h * 0.54f)
        quadraticTo(w * 0.14f - flutter, h * 0.74f, w * 0.16f - flutter, h * 0.88f)
        quadraticTo(w * 0.50f, h * 0.94f, w * 0.84f + flutter, h * 0.88f)
        quadraticTo(w * 0.86f + flutter, h * 0.74f, w * 0.72f, h * 0.54f)
        close()
    }
    drawPath(
        path = cape,
        brush = Brush.verticalGradient(
            colors = listOf(
                Color(0xFF2B2366).copy(alpha = 0.90f),
                Color(accentHex).copy(alpha = 0.58f),
                Color(0xFF141236).copy(alpha = 0.92f),
            ),
            startY = h * 0.52f,
            endY = h * 0.92f,
        ),
    )
    drawPath(
        path = cape,
        color = SPARKLE_GOLD.copy(alpha = 0.65f),
        style = Stroke(width = (w * 0.014f).coerceAtLeast(1.1.dp.toPx())),
    )
    // Starlight dots woven into the cape hem
    val stars = listOf(0.24f to 0.78f, 0.34f to 0.84f, 0.66f to 0.84f, 0.76f to 0.77f)
    stars.forEach { (sx, sy) ->
        drawCircle(
            color = SPARKLE_GOLD.copy(alpha = 0.70f + breath * 0.25f),
            radius = (w * 0.013f).coerceAtLeast(1.2.dp.toPx()),
            center = Offset(w * sx, h * sy),
        )
    }
}

private fun DrawScope.drawEquippedAccessoryFront(
    accessory: StarPetAccessory,
    breath: Float,
    accentColor: Color,
) {
    if (size.width <= 1f || size.height <= 1f) return
    val w = size.width
    val h = size.height
    val cx = w * 0.50f
    when (accessory) {
        StarPetAccessory.NONE -> Unit

        StarPetAccessory.HALO_RING -> {
            val haloY = h * 0.11f - breath * h * 0.018f
            val rx = w * 0.22f
            val ry = h * 0.055f
            val topLeft = Offset(cx - rx, haloY - ry)
            val ovalSize = Size(rx * 2f, ry * 2f)
            // Soft outer aura
            drawOval(
                color = SPARKLE_GOLD.copy(alpha = 0.28f),
                topLeft = Offset(topLeft.x - w * 0.02f, topLeft.y - h * 0.01f),
                size = Size(ovalSize.width + w * 0.04f, ovalSize.height + h * 0.02f),
                style = Stroke(width = (w * 0.05f).coerceAtLeast(3.dp.toPx())),
            )
            // Main luminous halo ellipse
            drawOval(
                brush = Brush.horizontalGradient(
                    colors = listOf(SPARKLE_GOLD, Color.White, ORBIT_CYAN, SPARKLE_GOLD),
                    startX = cx - rx,
                    endX = cx + rx,
                ),
                topLeft = topLeft,
                size = ovalSize,
                style = Stroke(width = (w * 0.028f).coerceAtLeast(1.8.dp.toPx())),
            )
            // Specular star glint on the ring
            val gx = cx + rx * 0.72f
            val gy = haloY - ry * 0.35f
            val arm = (w * 0.045f).coerceAtLeast(2.5.dp.toPx())
            drawLine(Color.White, Offset(gx - arm, gy), Offset(gx + arm, gy), strokeWidth = 1.4.dp.toPx(), cap = StrokeCap.Round)
            drawLine(Color.White, Offset(gx, gy - arm), Offset(gx, gy + arm), strokeWidth = 1.4.dp.toPx(), cap = StrokeCap.Round)
        }

        StarPetAccessory.GEEK_HEADSET -> {
            // Curved metallic headband arching over the crown
            val bandTop = h * 0.14f
            val bandRectW = w * 0.60f
            val bandRectH = h * 0.44f
            drawArc(
                color = Color(0xFF1E293B),
                startAngle = 195f,
                sweepAngle = 150f,
                useCenter = false,
                topLeft = Offset(cx - bandRectW * 0.5f, bandTop),
                size = Size(bandRectW, bandRectH),
                style = Stroke(width = (w * 0.036f).coerceAtLeast(2.2.dp.toPx()), cap = StrokeCap.Round),
            )
            // Translucent cyan holographic visor across eye band
            val visorW = w * 0.44f
            val visorH = h * 0.115f
            val visorTopLeft = Offset(cx - visorW * 0.5f, h * 0.35f)
            drawRoundRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(
                        ORBIT_CYAN.copy(alpha = 0.52f),
                        Color(0xFF60A5FA).copy(alpha = 0.38f),
                        ORBIT_CYAN.copy(alpha = 0.52f),
                    ),
                    startX = visorTopLeft.x,
                    endX = visorTopLeft.x + visorW,
                ),
                topLeft = visorTopLeft,
                size = Size(visorW, visorH),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(visorH * 0.45f, visorH * 0.45f),
            )
            drawRoundRect(
                color = ORBIT_CYAN_CORE.copy(alpha = 0.85f),
                topLeft = visorTopLeft,
                size = Size(visorW, visorH),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(visorH * 0.45f, visorH * 0.45f),
                style = Stroke(width = (w * 0.015f).coerceAtLeast(1.1.dp.toPx())),
            )
            // Left & right glowing earcup pods
            val podW = w * 0.095f
            val podH = h * 0.16f
            val podY = h * 0.33f
            listOf(cx - bandRectW * 0.51f, cx + bandRectW * 0.51f - podW).forEach { px ->
                drawRoundRect(
                    color = Color(0xFF111827),
                    topLeft = Offset(px, podY),
                    size = Size(podW, podH),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(podW * 0.5f, podW * 0.5f),
                )
                drawRoundRect(
                    color = ORBIT_CYAN.copy(alpha = 0.85f),
                    topLeft = Offset(px, podY),
                    size = Size(podW, podH),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(podW * 0.5f, podW * 0.5f),
                    style = Stroke(width = (w * 0.014f).coerceAtLeast(1.dp.toPx())),
                )
            }
        }

        StarPetAccessory.STAR_CAPE -> {
            // Golden collar clasp medallion resting on the chest
            val claspY = h * 0.62f
            drawLine(
                color = SPARKLE_GOLD.copy(alpha = 0.88f),
                start = Offset(w * 0.34f, claspY - h * 0.02f),
                end = Offset(w * 0.66f, claspY - h * 0.02f),
                strokeWidth = (w * 0.022f).coerceAtLeast(1.5.dp.toPx()),
                cap = StrokeCap.Round,
            )
            drawCircle(
                color = SPARKLE_GOLD,
                radius = (w * 0.048f).coerceAtLeast(3.dp.toPx()),
                center = Offset(cx, claspY),
            )
            drawCircle(
                color = accentColor,
                radius = (w * 0.024f).coerceAtLeast(1.6.dp.toPx()),
                center = Offset(cx, claspY),
            )
        }

        StarPetAccessory.CROWN -> {
            val baseY = h * 0.21f - breath * h * 0.012f
            val crownW = w * 0.28f
            val crownH = h * 0.135f
            val leftX = cx - crownW * 0.5f
            val rightX = cx + crownW * 0.5f
            val crownPath = Path().apply {
                moveTo(leftX + crownW * 0.06f, baseY)
                lineTo(leftX, baseY - crownH * 0.72f)
                lineTo(cx - crownW * 0.18f, baseY - crownH * 0.36f)
                lineTo(cx, baseY - crownH)
                lineTo(cx + crownW * 0.18f, baseY - crownH * 0.36f)
                lineTo(rightX, baseY - crownH * 0.72f)
                lineTo(rightX - crownW * 0.06f, baseY)
                close()
            }
            drawPath(
                path = crownPath,
                brush = Brush.verticalGradient(
                    colors = listOf(Color(0xFFFFF3B0), SPARKLE_GOLD, Color(0xFFD97706)),
                    startY = baseY - crownH,
                    endY = baseY,
                ),
            )
            drawPath(
                path = crownPath,
                color = Color(0xFF92400E).copy(alpha = 0.55f),
                style = Stroke(width = (w * 0.012f).coerceAtLeast(0.9.dp.toPx()), join = StrokeJoin.Round),
            )
            // Pearl / gem tips on the 3 peaks
            val gemR = (w * 0.022f).coerceAtLeast(1.6.dp.toPx())
            drawCircle(Color.White, radius = gemR, center = Offset(cx, baseY - crownH))
            drawCircle(ORBIT_CYAN, radius = gemR * 0.85f, center = Offset(leftX, baseY - crownH * 0.72f))
            drawCircle(ORBIT_CYAN, radius = gemR * 0.85f, center = Offset(rightX, baseY - crownH * 0.72f))
        }
    }
}

private fun DrawScope.drawBackHaloAndShadow(
    skin: StarPetSkin,
    mood: StarPetMood,
    isDark: Boolean,
    breath: Float,
    voice: Float,
    ripplePhase: Float,
    orbitPhase: Float,
    liftFraction: Float,
    tiltRotYDeg: Float,
    focusActive: Boolean,
    focusRemainingFraction: Float,
    needsApproval: Boolean,
    showOrbitalRing: Boolean,
    showVoiceRipples: Boolean,
) {
    if (size.width <= 1f || size.height <= 1f) return
    val w = size.width
    val h = size.height
    val cx = w * 0.5f
    val cy = h * 0.48f
    val r = minOf(w, h) * 0.45f

    val accentColor = when {
        needsApproval -> APPROVAL_AMBER
        focusActive -> FOCUS_CYAN
        else -> Color(skin.accentHex)
    }
    val secondaryGlow = Color(skin.secondaryGlowHex)

    // 1. Soft studio ambient radial halo behind figurine
    val auraAlpha = when {
        needsApproval -> 0.26f + 0.14f * breath
        showVoiceRipples -> (0.22f + 0.14f * breath + 0.22f * voice).coerceAtMost(0.54f)
        mood == StarPetMood.WORKING || mood == StarPetMood.CELEBRATING -> 0.24f + 0.12f * breath
        mood == StarPetMood.SLEEPING -> 0.10f + 0.04f * breath
        else -> if (isDark) 0.22f + 0.08f * breath else 0.15f + 0.06f * breath
    }
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                accentColor.copy(alpha = auraAlpha),
                secondaryGlow.copy(alpha = auraAlpha * 0.42f),
                Color.Transparent,
            ),
            center = Offset(cx, cy),
            radius = r * (1.16f + 0.12f * voice),
        ),
        radius = r * (1.16f + 0.12f * voice),
        center = Offset(cx, cy),
    )

    // 2. Voice-RMS expanding luminous concentric soundwave ripples
    if (showVoiceRipples) {
        val voiceBoost = 0.35f + 0.65f * voice
        for (i in 0 until 3) {
            val p = (ripplePhase + i / 3f) % 1f
            val rippleRadius = r * (0.54f + 0.56f * p)
            val rippleAlpha = ((1f - p) * (1f - p) * 0.62f * voiceBoost).coerceIn(0f, 0.78f)
            if (rippleAlpha > 0.01f) {
                drawCircle(
                    color = accentColor.copy(alpha = rippleAlpha),
                    radius = rippleRadius,
                    center = Offset(cx, cy),
                    style = Stroke(width = (w * (0.022f - 0.010f * p)).coerceAtLeast(1.2f)),
                )
            }
        }
    }

    // 3. Crisp circular focus progress halo ring
    if (focusActive && focusRemainingFraction > 0f) {
        val inset = w * 0.032f
        val ringSize = Size(w - inset * 2f, h - inset * 2f)
        val strokeW = (w * 0.028f).coerceAtLeast(2f)
        drawArc(
            color = FOCUS_CYAN.copy(alpha = if (isDark) 0.24f else 0.14f),
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = ringSize,
            style = Stroke(width = strokeW, cap = StrokeCap.Round),
        )
        drawArc(
            color = (if (isDark) Color(0xFF7CB8FF) else FOCUS_CYAN).copy(alpha = 0.78f + 0.20f * breath),
            startAngle = -90f,
            sweepAngle = 360f * focusRemainingFraction,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = ringSize,
            style = Stroke(width = strokeW, cap = StrokeCap.Round),
        )
    }

    // 4. Pulsing warm amber confirmation ring when awaiting user approval
    if (needsApproval) {
        val inset = w * 0.042f
        val ringSize = Size(w - inset * 2f, h - inset * 2f)
        val pulseStroke = (w * (0.024f + 0.008f * breath)).coerceAtLeast(2f)
        drawArc(
            color = APPROVAL_AMBER.copy(alpha = 0.20f + 0.16f * breath),
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = ringSize,
            style = Stroke(width = pulseStroke * 2.1f, cap = StrokeCap.Round),
        )
        drawArc(
            color = APPROVAL_AMBER.copy(alpha = 0.62f + 0.34f * breath),
            startAngle = -115f,
            sweepAngle = 310f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = ringSize,
            style = Stroke(width = pulseStroke, cap = StrokeCap.Round),
        )
    }

    // 5. Back half of volumetric tilted 3D holographic cyan orbital ring (behind figurine)
    if (showOrbitalRing) {
        drawHolographicOrbitHalf(
            orbitPhase = orbitPhase,
            isFrontHalf = false,
            isDark = isDark,
        )
    }

    // 6. Dynamic 3D Ground Contact Shadow (shrinks & lightens smoothly as the pet hovers or jumps!)
    val clampedLift = liftFraction.coerceIn(-0.15f, 1f)
    val shadowShiftX = (tiltRotYDeg / 25f) * w * 0.035f
    val shadowCx = cx + shadowShiftX
    val shadowCy = h * 0.915f
    val baseRadiusX = w * 0.31f
    val shadowRadius = (baseRadiusX * (1f - 0.22f * clampedLift)).coerceAtLeast(w * 0.14f)
    val baseShadowAlpha = if (isDark) 0.44f else 0.24f
    val shadowAlpha = (baseShadowAlpha * (1f - 0.36f * clampedLift)).coerceIn(0.08f, 0.50f)
    val shadowColor = if (isDark) Color(0xFF04060D) else Color(0xFF151C30)

    scale(scaleX = 1f, scaleY = 0.26f, pivot = Offset(shadowCx, shadowCy)) {
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    shadowColor.copy(alpha = shadowAlpha),
                    shadowColor.copy(alpha = shadowAlpha * 0.46f),
                    Color.Transparent,
                ),
                center = Offset(shadowCx, shadowCy),
                radius = shadowRadius,
            ),
            radius = shadowRadius,
            center = Offset(shadowCx, shadowCy),
        )
        // Subtle ambient rim bounce-light reflection on ground beneath the 3D figurine
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    accentColor.copy(alpha = (if (isDark) 0.16f else 0.08f) * (1f - 0.4f * clampedLift)),
                    Color.Transparent,
                ),
                center = Offset(shadowCx, shadowCy),
                radius = shadowRadius * 1.18f,
            ),
            radius = shadowRadius * 1.18f,
            center = Offset(shadowCx, shadowCy),
        )
    }
}

/**
 * Draws either the rear half (behind figurine) or front half (in front of figurine) of a
 * smoothly rotating tilted 3D holographic cyan orbital ring + glowing leading orbital spark.
 */
private fun DrawScope.drawHolographicOrbitHalf(
    orbitPhase: Float,
    isFrontHalf: Boolean,
    isDark: Boolean,
) {
    if (size.width <= 1f || size.height <= 1f) return
    val w = size.width
    val h = size.height
    val cx = w * 0.5f
    val cy = h * 0.52f
    val rx = w * 0.45f
    val ry = h * 0.155f
    val tiltDeg = -17f
    val angleRad = orbitPhase * (2.0 * PI).toFloat()

    rotate(degrees = tiltDeg, pivot = Offset(cx, cy)) {
        val startAngle = if (isFrontHalf) 0f else 180f
        val topLeft = Offset(cx - rx, cy - ry)
        val arcSize = Size(rx * 2f, ry * 2f)
        val ringAlpha = if (isFrontHalf) {
            if (isDark) 0.80f else 0.72f
        } else {
            if (isDark) 0.34f else 0.26f
        }
        val strokeW = (w * (if (isFrontHalf) 0.022f else 0.016f)).coerceAtLeast(1.4f)

        // Outer soft holographic bloom
        drawArc(
            color = ORBIT_CYAN.copy(alpha = ringAlpha * 0.32f),
            startAngle = startAngle,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokeW * 2.5f, cap = StrokeCap.Round),
        )
        // Crisp cyan orbital filament
        drawArc(
            color = ORBIT_CYAN.copy(alpha = ringAlpha),
            startAngle = startAngle,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokeW, cap = StrokeCap.Round),
        )

        // Glowing orbital spark traveling smoothly along the 3D ellipse
        val sinA = sin(angleRad)
        val dotIsFront = sinA >= 0f
        if (dotIsFront == isFrontHalf) {
            val dotX = cx + cos(angleRad) * rx
            val dotY = cy + sinA * ry
            val depthScale = 0.75f + 0.35f * ((sinA + 1f) * 0.5f)
            val dotR = (w * 0.032f * depthScale).coerceAtLeast(2.2f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(ORBIT_CYAN.copy(alpha = 0.75f), Color.Transparent),
                    center = Offset(dotX, dotY),
                    radius = dotR * 2.8f,
                ),
                radius = dotR * 2.8f,
                center = Offset(dotX, dotY),
            )
            drawCircle(
                color = ORBIT_CYAN_CORE,
                radius = dotR * 0.75f,
                center = Offset(dotX, dotY),
            )
        }
    }
}

/**
 * Draws 3 gently drifting translucent `z Z z` sleep bubbles floating upward near the sleeping 3D figurine.
 */
private fun DrawScope.drawDriftingSleepZzz(
    sleepPhase: Float,
    isDark: Boolean,
    zzzPath: Path,
) {
    if (size.width <= 1f || size.height <= 1f) return
    val w = size.width
    val h = size.height
    val tint = if (isDark) SLEEP_BLUE_DARK else SLEEP_BLUE_LIGHT
    val strokeBase = (w * 0.020f).coerceAtLeast(1.3f)

    for (i in 0 until 3) {
        val p = (sleepPhase + i * 0.33f) % 1f
        val fadeIn = (p / 0.22f).coerceIn(0f, 1f)
        val fadeOut = ((1f - p) / 0.30f).coerceIn(0f, 1f)
        val alpha = (fadeIn * fadeOut * 0.88f).coerceIn(0f, 0.9f)
        if (alpha <= 0.02f) continue

        val x = w * (0.68f + 0.14f * p) + sin((p * 2.0 * PI).toFloat() + i * 1.4f) * w * 0.035f
        val y = h * (0.44f - 0.34f * p)
        val glyphSize = w * (0.048f + 0.038f * p)
        val bubbleR = glyphSize * 1.12f

        // Translucent frosted sleep bubble aura
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color.White.copy(alpha = alpha * (if (isDark) 0.20f else 0.55f)),
                    tint.copy(alpha = alpha * 0.22f),
                    Color.Transparent,
                ),
                center = Offset(x, y),
                radius = bubbleR * 1.35f,
            ),
            radius = bubbleR * 1.35f,
            center = Offset(x, y),
        )
        drawCircle(
            color = tint.copy(alpha = alpha * 0.35f),
            radius = bubbleR,
            center = Offset(x, y),
            style = Stroke(width = (strokeBase * 0.55f).coerceAtLeast(1f)),
        )

        // Crisp miniature vector 'Z' glyph inside the bubble
        val half = glyphSize * 0.48f
        zzzPath.reset()
        zzzPath.moveTo(x - half, y - half * 0.9f)
        zzzPath.lineTo(x + half, y - half * 0.9f)
        zzzPath.lineTo(x - half, y + half * 0.9f)
        zzzPath.lineTo(x + half, y + half * 0.9f)
        drawPath(
            path = zzzPath,
            color = tint.copy(alpha = alpha),
            style = Stroke(
                width = strokeBase * (0.75f + 0.35f * p),
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
            ),
        )
    }
}

/**
 * Draws warm golden 3D floating hearts and 4-point star sparkles bursting around the figurine on petting/tap.
 */
private fun DrawScope.drawPettingHeartsAndSparkles(
    progress: Float,
    seed: Int,
    paths: OverlayPaths,
) {
    if (size.width <= 1f || size.height <= 1f) return
    val p = progress.coerceIn(0f, 1f)
    if (p >= 0.995f) return

    val w = size.width
    val h = size.height
    val cx = w * 0.5f
    val cy = h * 0.44f

    val alpha = when {
        p < 0.18f -> (p / 0.18f)
        p > 0.62f -> ((1f - p) / 0.38f).coerceIn(0f, 1f)
        else -> 1f
    }
    val scalePop = when {
        p < 0.22f -> 0.4f + 0.72f * (p / 0.22f)
        else -> 1.12f - 0.32f * ((p - 0.22f) / 0.78f)
    }

    val particleCount = 7
    val baseAngleOffset = (seed % 5) * 0.24f
    for (i in 0 until particleCount) {
        val frac = i.toFloat() / particleCount.toFloat()
        val angleDeg = -148f + frac * 116f + baseAngleOffset * 28f * (if (i % 2 == 0) 1f else -1f)
        val angleRad = (angleDeg * PI / 180.0).toFloat()
        val reach = minOf(w, h) * (0.20f + 0.36f * p) * (0.86f + 0.26f * ((i * 37 + seed * 13) % 5) / 4f)
        val px = cx + cos(angleRad) * reach * 1.08f
        val py = cy + sin(angleRad) * reach - h * 0.10f * p * p
        val unit = minOf(w, h) * (if (i % 2 == 0) 0.056f else 0.048f) * scalePop
        if (unit <= 0.1f) continue

        if (i % 2 == 0) {
            // Warm golden-rose floating 3D heart with specular shine
            val heartColor = if (i % 4 == 0) HEART_GOLD else HEART_ROSE
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(heartColor.copy(alpha = alpha * 0.48f), Color.Transparent),
                    center = Offset(px, py),
                    radius = unit * 2.1f,
                ),
                radius = unit * 2.1f,
                center = Offset(px, py),
            )
            paths.heart.reset()
            paths.heart.moveTo(px, py + unit * 0.92f)
            paths.heart.cubicTo(
                px - unit * 1.25f, py + unit * 0.15f,
                px - unit * 1.12f, py - unit * 0.95f,
                px, py - unit * 0.32f,
            )
            paths.heart.cubicTo(
                px + unit * 1.12f, py - unit * 0.95f,
                px + unit * 1.25f, py + unit * 0.15f,
                px, py + unit * 0.92f,
            )
            paths.heart.close()
            drawPath(
                path = paths.heart,
                brush = Brush.linearGradient(
                    colors = listOf(Color.White.copy(alpha = alpha * 0.95f), heartColor.copy(alpha = alpha)),
                    start = Offset(px - unit * 0.6f, py - unit * 0.8f),
                    end = Offset(px + unit * 0.6f, py + unit * 0.9f),
                ),
            )
            // Specular glossy dot on heart lobe
            drawCircle(
                color = Color.White.copy(alpha = alpha * 0.82f),
                radius = unit * 0.20f,
                center = Offset(px - unit * 0.34f, py - unit * 0.28f),
            )
        } else {
            // Crisp 4-point warm golden star sparkle
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(SPARKLE_GOLD.copy(alpha = alpha * 0.55f), Color.Transparent),
                    center = Offset(px, py),
                    radius = unit * 2.0f,
                ),
                radius = unit * 2.0f,
                center = Offset(px, py),
            )
            val rOuter = unit * 1.05f
            val rInner = unit * 0.26f
            paths.sparkle.reset()
            paths.sparkle.moveTo(px, py - rOuter)
            paths.sparkle.quadraticTo(px + rInner * 0.5f, py - rInner * 0.5f, px + rOuter, py)
            paths.sparkle.quadraticTo(px + rInner * 0.5f, py + rInner * 0.5f, px, py + rOuter)
            paths.sparkle.quadraticTo(px - rInner * 0.5f, py + rInner * 0.5f, px - rOuter, py)
            paths.sparkle.quadraticTo(px - rInner * 0.5f, py - rInner * 0.5f, px, py - rOuter)
            paths.sparkle.close()
            drawPath(
                path = paths.sparkle,
                color = SPARKLE_GOLD.copy(alpha = alpha),
            )
            drawCircle(
                color = Color.White.copy(alpha = alpha * 0.90f),
                radius = rInner * 0.65f,
                center = Offset(px, py),
            )
        }
    }
}
