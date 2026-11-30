/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.pet

import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.media.OpenMediaState
import ai.sol.next.media.SolOpenMediaEngine
import ai.sol.next.session.SolSessionHub
import ai.sol.next.ui.theme.SolTheme
import android.content.Context
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Self-contained visibility preference store for the 3D Living Dynamic Island.
 * Persists cleanly in `sol_dynamic_island_prefs` so the Dynamic Island, Pet Center,
 * and Settings can all toggle it reactively without modifying `SolStarPetStore`.
 */
object SolDynamicIslandPrefs {
    private const val PREFS_NAME = "sol_dynamic_island_prefs"
    private const val KEY_ENABLED = "dynamic_island_enabled"

    @Volatile
    private var hydrated = false

    private val _enabledFlow = MutableStateFlow(true)
    val enabledFlow: StateFlow<Boolean> = _enabledFlow.asStateFlow()

    fun hydrate(context: Context) {
        if (hydrated) return
        synchronized(this) {
            if (hydrated) return
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            _enabledFlow.value = prefs.getBoolean(KEY_ENABLED, true)
            hydrated = true
        }
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        synchronized(this) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
            _enabledFlow.value = enabled
            hydrated = true
        }
    }
}

private enum class IslandPatrolPhase {
    WALK_RIGHT,
    PAUSE_RIGHT,
    WALK_LEFT,
    PAUSE_LEFT,
}

private val OBSIDIAN_TOP = Color(0xFF151C2F)
private val OBSIDIAN_CORE = Color(0xFF0B0F1A)
private val OBSIDIAN_BOTTOM = Color(0xFF070A12)
private val ISLAND_CYAN = Color(0xFF5CE1FF)
private val ISLAND_BLUE = Color(0xFF4F96FF)
private val ISLAND_AMBER = Color(0xFFF5A524)
private val ISLAND_MINT = Color(0xFF6EF5E5)
private val ISLAND_ROSE = Color(0xFFFF8BA7)
private val ISLAND_INK = Color(0xFFF5F8FF)
private val ISLAND_INK_SUB = Color(0xB8D4E0F5)

/**
 * Maps the active pet skin id + emotional pose to our studio-rendered 3D WebP drawable.
 * Supports all 4 flagship companions (`spirit_fox`, `cloud_capybara`, `obsidian_cat`, `lumina_jelly`)
 * plus graceful fallback to `sol_pet_3d_shuo_idle`.
 */
@DrawableRes
private fun resolveIslandPetDrawable(skinId: String, mood: StarPetMood): Int {
    return when (skinId.trim().lowercase(Locale.ROOT)) {
        "spirit_fox" -> when (mood) {
            StarPetMood.SLEEPING -> R.drawable.sol_pet_3d_shuo_sleep
            StarPetMood.WORKING,
            StarPetMood.THINKING,
            StarPetMood.FOCUSING,
            -> R.drawable.sol_pet_3d_shuo_work
            else -> R.drawable.sol_pet_3d_shuo_idle
        }
        "cloud_capybara" -> when (mood) {
            StarPetMood.SLEEPING -> R.drawable.sol_pet_3d_capybara_sleep
            StarPetMood.WORKING,
            StarPetMood.THINKING,
            StarPetMood.HAPPY,
            StarPetMood.CELEBRATING,
            -> R.drawable.sol_pet_3d_capybara_happy
            else -> R.drawable.sol_pet_3d_capybara_idle
        }
        "obsidian_cat" -> R.drawable.sol_pet_3d_mo_idle
        "lumina_jelly" -> R.drawable.sol_pet_3d_xi_idle
        else -> when (mood) {
            StarPetMood.SLEEPING -> R.drawable.sol_pet_3d_shuo_sleep
            StarPetMood.WORKING, StarPetMood.THINKING -> R.drawable.sol_pet_3d_shuo_work
            else -> R.drawable.sol_pet_3d_shuo_idle
        }
    }
}

@DrawableRes
private fun resolveSwitcherThumbDrawable(skin: StarPetSkin): Int = when (skin) {
    StarPetSkin.SPIRIT_FOX -> R.drawable.sol_pet_3d_shuo_idle
    StarPetSkin.CLOUD_CAPYBARA -> R.drawable.sol_pet_3d_capybara_idle
    StarPetSkin.OBSIDIAN_CAT -> R.drawable.sol_pet_3d_mo_idle
    StarPetSkin.LUMINA_JELLY -> R.drawable.sol_pet_3d_xi_idle
}

/**
 * **Sol Next — 3D Living Dynamic Island (`Sol3DPetDynamicIslandBar`)**
 *
 * Signature sleek obsidian liquid-glass Dynamic Island where the user's selected 3D companion
 * (`灵狐 · 朔`, `云豚 · 悠`, `玄猫 · 墨`, `浮光水母 · 汐`) strolls back and forth with bouncy footsteps,
 * turns smoothly (`scaleX = +1f / -1f`), pauses curiously to peek or snooze, expands on tap into
 * a Live Activity control card with 1-tap 3D pet switching, and can be hidden in 1 tap.
 */
@Composable
fun Sol3DPetDynamicIslandBar(
    app: SolNextApp,
    onOpenPetCenter: () -> Unit,
    onStartVoice: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Hydrate synchronously once per app instance so visibility never flickers on cold start
    remember(app) {
        SolDynamicIslandPrefs.hydrate(app)
        true
    }

    val enabled by SolDynamicIslandPrefs.enabledFlow.collectAsState()
    if (!enabled) return

    val petState by app.starPet.state.collectAsState()
    val liveTurn by app.session.liveTurn.collectAsState()
    val mediaEngine = remember(app) { runCatching { SolOpenMediaEngine.get(app) }.getOrNull() }
    val fallbackMediaFlow = remember { MutableStateFlow(OpenMediaState()) }
    val mediaState by (mediaEngine?.state ?: fallbackMediaFlow).collectAsState()

    val reduceMotion = SolTheme.reduceMotion
    var expanded by remember { mutableStateOf(false) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    // Live 1-second clock while a focus countdown is active
    LaunchedEffect(petState.focusEndsAtMs) {
        nowMs = System.currentTimeMillis()
        while (petState.focusEndsAtMs > System.currentTimeMillis()) {
            delay(1_000L)
            nowMs = System.currentTimeMillis()
        }
    }

    val hasApproval = petState.hasPendingApproval ||
        petState.mood == StarPetMood.NEEDS_APPROVAL ||
        petState.mood == StarPetMood.WAITING
    val isTaskRunning = liveTurn?.active == true ||
        petState.runningGoalsCount > 0 ||
        petState.mood == StarPetMood.WORKING ||
        petState.mood == StarPetMood.THINKING
    val isAudioPlaying = mediaState.isAudioPlaying && mediaState.currentAudio != null
    val isFocusing = petState.isFocusing(nowMs)
    val isListening = petState.mood == StarPetMood.LISTENING
    val isSleeping = petState.mood == StarPetMood.SLEEPING &&
        !isTaskRunning &&
        !hasApproval &&
        !isAudioPlaying &&
        !isFocusing
    val isCelebrating = petState.mood == StarPetMood.CELEBRATING || petState.mood == StarPetMood.HAPPY

    val effectiveMood = when {
        isTaskRunning -> StarPetMood.WORKING
        isSleeping -> StarPetMood.SLEEPING
        isCelebrating -> StarPetMood.CELEBRATING
        else -> petState.mood
    }
    val petDrawableRes = resolveIslandPetDrawable(petState.skin.id, effectiveMood)
    val petAccent = Color(petState.skin.accentHex)
    val statusAccent = when {
        hasApproval -> ISLAND_AMBER
        isTaskRunning -> ISLAND_CYAN
        isAudioPlaying -> ISLAND_MINT
        isFocusing -> ISLAND_BLUE
        isListening -> ISLAND_CYAN
        else -> petAccent
    }

    val collapsedTargetWidth = when {
        hasApproval || isTaskRunning || isAudioPlaying || isFocusing || isListening -> 252.dp
        else -> 232.dp
    }
    val islandWidth by animateDpAsState(
        targetValue = if (expanded) 332.dp else collapsedTargetWidth,
        animationSpec = if (reduceMotion) {
            snap()
        } else {
            spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow)
        },
        label = "islandWidth",
    )
    val islandCornerRadius by animateDpAsState(
        targetValue = if (expanded) 28.dp else 21.dp,
        animationSpec = if (reduceMotion) {
            snap()
        } else {
            spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow)
        },
        label = "islandCorner",
    )
    val islandShape = RoundedCornerShape(islandCornerRadius)

    val glassBrush = remember {
        Brush.verticalGradient(
            colors = listOf(OBSIDIAN_TOP, OBSIDIAN_CORE, OBSIDIAN_BOTTOM),
        )
    }
    val rimBrush = remember(statusAccent, expanded) {
        Brush.verticalGradient(
            colors = listOf(
                Color.White.copy(alpha = if (expanded) 0.22f else 0.16f),
                statusAccent.copy(alpha = if (expanded) 0.24f else 0.14f),
                Color.White.copy(alpha = 0.05f),
            ),
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .wrapContentHeight(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Box(
            modifier = Modifier
                .width(islandWidth)
                .shadow(
                    elevation = if (expanded) 18.dp else 10.dp,
                    shape = islandShape,
                    ambientColor = Color.Black.copy(alpha = 0.62f),
                    spotColor = Color.Black.copy(alpha = 0.72f),
                )
                .clip(islandShape)
                .background(glassBrush)
                .border(width = 0.85.dp, brush = rimBrush, shape = islandShape),
        ) {
            // Subtle specular glass highlight along top inner edge
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .padding(horizontal = 24.dp)
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(
                                Color.Transparent,
                                Color.White.copy(alpha = 0.24f),
                                Color.Transparent,
                            ),
                        ),
                    ),
            )

            AnimatedContent(
                targetState = expanded,
                transitionSpec = {
                    if (reduceMotion) {
                        fadeIn(snap()) togetherWith fadeOut(snap())
                    } else {
                        fadeIn(tween(180)) togetherWith fadeOut(tween(130))
                    }
                },
                label = "islandModeSwitch",
            ) { isExpanded ->
                if (!isExpanded) {
                    CollapsedStrollingIslandContent(
                        petState = petState,
                        petDrawableRes = petDrawableRes,
                        statusAccent = statusAccent,
                        hasApproval = hasApproval,
                        isTaskRunning = isTaskRunning,
                        isAudioPlaying = isAudioPlaying,
                        audioTitle = mediaState.currentAudio?.title.orEmpty(),
                        isFocusing = isFocusing,
                        focusLabel = if (isFocusing) petState.focusRemainingLabel(nowMs) else "",
                        isListening = isListening,
                        isSleeping = isSleeping,
                        isCelebrating = isCelebrating,
                        reduceMotion = reduceMotion,
                        onExpand = { expanded = true },
                    )
                } else {
                    ExpandedDynamicIslandCard(
                        app = app,
                        petState = petState,
                        petDrawableRes = petDrawableRes,
                        statusAccent = statusAccent,
                        liveTurn = liveTurn,
                        mediaState = mediaState,
                        mediaEngine = mediaEngine,
                        nowMs = nowMs,
                        hasApproval = hasApproval,
                        isTaskRunning = isTaskRunning,
                        isAudioPlaying = isAudioPlaying,
                        isFocusing = isFocusing,
                        reduceMotion = reduceMotion,
                        onCollapse = { expanded = false },
                        onStartVoice = {
                            expanded = false
                            onStartVoice()
                        },
                        onOpenPetCenter = {
                            expanded = false
                            onOpenPetCenter()
                        },
                        onHideIsland = {
                            expanded = false
                            SolDynamicIslandPrefs.setEnabled(app, false)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun CollapsedStrollingIslandContent(
    petState: StarPetState,
    @DrawableRes petDrawableRes: Int,
    statusAccent: Color,
    hasApproval: Boolean,
    isTaskRunning: Boolean,
    isAudioPlaying: Boolean,
    audioTitle: String,
    isFocusing: Boolean,
    focusLabel: String,
    isListening: Boolean,
    isSleeping: Boolean,
    isCelebrating: Boolean,
    reduceMotion: Boolean,
    onExpand: () -> Unit,
) {
    val localDensity = LocalDensity.current
    val curSleeping by rememberUpdatedState(isSleeping)
    val curTaskRunning by rememberUpdatedState(isTaskRunning)
    val curAudioPlaying by rememberUpdatedState(isAudioPlaying)
    val curCelebrating by rememberUpdatedState(isCelebrating)

    // Patrol state machine variables driven smoothly by withFrameNanos
    var patrolPhase by remember { mutableStateOf(IslandPatrolPhase.WALK_RIGHT) }
    var xFraction by remember { mutableFloatStateOf(0.08f) }
    var facingTarget by remember { mutableFloatStateOf(1f) }
    var stepPhase by remember { mutableFloatStateOf(0f) }
    var pauseTimer by remember { mutableFloatStateOf(0f) }
    var ambientClock by remember { mutableFloatStateOf(0f) }
    var bounceAmp by remember { mutableFloatStateOf(0f) }
    var tiltDeg by remember { mutableFloatStateOf(0f) }
    var squashX by remember { mutableFloatStateOf(1f) }
    var squashY by remember { mutableFloatStateOf(1f) }
    var peekRotY by remember { mutableFloatStateOf(0f) }

    val facingScaleX by animateFloatAsState(
        targetValue = facingTarget,
        animationSpec = if (reduceMotion) {
            snap()
        } else {
            spring(dampingRatio = 0.72f, stiffness = 360f)
        },
        label = "petTurnFacing",
    )

    // Continuous 60fps patrol choreography loop (cleanly paused when reduceMotion is true)
    LaunchedEffect(reduceMotion) {
        if (reduceMotion) {
            xFraction = 0.08f
            facingTarget = 1f
            bounceAmp = 0f
            tiltDeg = 0f
            squashX = 1f
            squashY = 1f
            peekRotY = 0f
            return@LaunchedEffect
        }

        var lastNanos = 0L
        while (isActive) {
            withFrameNanos { frameNanos ->
                if (lastNanos == 0L) {
                    lastNanos = frameNanos
                    return@withFrameNanos
                }
                val dt = ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                lastNanos = frameNanos
                ambientClock += dt

                if (curSleeping) {
                    // Gently curl up near the left side while snoozing
                    xFraction += (0.09f - xFraction) * (dt * 3.5f).coerceAtMost(1f)
                    facingTarget = 1f
                    val sleepBreath = sin(ambientClock * 1.9f)
                    bounceAmp = 0f
                    tiltDeg = sleepBreath * 1.8f
                    squashX = 1f + sleepBreath * 0.025f
                    squashY = 1f - sleepBreath * 0.02f
                    peekRotY = sleepBreath * 4f
                    return@withFrameNanos
                }

                val walkSpeed = when {
                    curTaskRunning -> 0.21f
                    curAudioPlaying || curCelebrating -> 0.175f
                    else -> 0.145f
                }
                val stepFreq = when {
                    curTaskRunning -> 12.2f
                    curAudioPlaying || curCelebrating -> 10.6f
                    else -> 9.2f
                }

                when (patrolPhase) {
                    IslandPatrolPhase.WALK_RIGHT -> {
                        facingTarget = 1f
                        xFraction += walkSpeed * dt
                        stepPhase += dt * stepFreq
                        val s = sin(stepPhase)
                        val c = cos(stepPhase * 2f)
                        bounceAmp = abs(s)
                        tiltDeg = s * 4.5f
                        squashX = 1f - c * 0.042f
                        squashY = 1f + c * 0.046f
                        peekRotY = 6f * s * 0.35f
                        if (xFraction >= 0.86f) {
                            xFraction = 0.86f
                            patrolPhase = IslandPatrolPhase.PAUSE_RIGHT
                            pauseTimer = 0f
                        }
                    }

                    IslandPatrolPhase.PAUSE_RIGHT -> {
                        pauseTimer += dt
                        val decay = (1f - dt * 9f).coerceIn(0f, 1f)
                        bounceAmp *= decay
                        tiltDeg *= decay
                        val breath = sin(pauseTimer * 3.2f)
                        squashX = 1f + breath * 0.022f
                        squashY = 1f - breath * 0.018f
                        // Gently peek curiously at the user while resting on the right edge
                        peekRotY = sin(pauseTimer * 2.8f) * 14f
                        if (pauseTimer >= 1.6f) {
                            patrolPhase = IslandPatrolPhase.WALK_LEFT
                            facingTarget = -1f
                        }
                    }

                    IslandPatrolPhase.WALK_LEFT -> {
                        facingTarget = -1f
                        xFraction -= walkSpeed * dt
                        stepPhase += dt * stepFreq
                        val s = sin(stepPhase)
                        val c = cos(stepPhase * 2f)
                        bounceAmp = abs(s)
                        tiltDeg = -s * 4.5f
                        squashX = 1f - c * 0.042f
                        squashY = 1f + c * 0.046f
                        peekRotY = -6f * s * 0.35f
                        if (xFraction <= 0.06f) {
                            xFraction = 0.06f
                            patrolPhase = IslandPatrolPhase.PAUSE_LEFT
                            pauseTimer = 0f
                        }
                    }

                    IslandPatrolPhase.PAUSE_LEFT -> {
                        pauseTimer += dt
                        val decay = (1f - dt * 9f).coerceIn(0f, 1f)
                        bounceAmp *= decay
                        tiltDeg *= decay
                        val breath = sin(pauseTimer * 3.2f)
                        squashX = 1f + breath * 0.022f
                        squashY = 1f - breath * 0.018f
                        peekRotY = -sin(pauseTimer * 2.8f) * 14f
                        if (pauseTimer >= 1.6f) {
                            patrolPhase = IslandPatrolPhase.WALK_RIGHT
                            facingTarget = 1f
                        }
                    }
                }
            }
        }
    }

    val interactionSource = remember { MutableInteractionSource() }
    val pulse = if (reduceMotion) 0.75f else (sin(ambientClock * 3.8f) * 0.5f + 0.5f)
    val normalizedPatrol = ((xFraction - 0.06f) / 0.80f).coerceIn(0f, 1f)
    // Softly duck center micro-indicator alpha only as the 3D figurine trots right across the center
    val centerDist = abs(normalizedPatrol - 0.5f)
    val hudAlpha = (0.38f + ((centerDist - 0.06f) / 0.24f).coerceIn(0f, 1f) * 0.58f)

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(42.dp)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onExpand,
            ),
    ) {
        val pillWidthPx = with(localDensity) { maxWidth.toPx() }
        val pillHeightPx = with(localDensity) { 42.dp.toPx() }
        val petSizeDp = 34.dp
        val petSizePx = with(localDensity) { petSizeDp.toPx() }
        val sideInsetPx = with(localDensity) { 9.dp.toPx() }
        val maxTravelPx = (pillWidthPx - petSizePx - sideInsetPx * 2f).coerceAtLeast(0f)
        val petOffsetXPx = sideInsetPx + maxTravelPx * normalizedPatrol
        val petCenterXPx = petOffsetXPx + petSizePx * 0.5f
        val hopOffsetPx = -bounceAmp * 3.5f * localDensity.density

        // 1. Subtle recessed ambient glow + ground contact shadow + footstep stardust / pause sparkle
        Canvas(modifier = Modifier.fillMaxSize()) {
            // Soft ambient obsidian aura following the strolling pet
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        statusAccent.copy(alpha = 0.16f),
                        Color.Transparent,
                    ),
                    center = Offset(petCenterXPx, pillHeightPx * 0.62f),
                    radius = petSizePx * 0.95f,
                ),
                radius = petSizePx * 0.95f,
                center = Offset(petCenterXPx, pillHeightPx * 0.62f),
            )

            // Dynamic feathered ground shadow directly below the strolling 3D figurine
            val shadowScale = (1f - bounceAmp * 0.24f).coerceIn(0.68f, 1f)
            val shadowW = petSizePx * 0.56f * shadowScale
            val shadowH = petSizePx * 0.13f * shadowScale
            drawOval(
                color = Color.Black.copy(alpha = 0.56f * shadowScale),
                topLeft = Offset(petCenterXPx - shadowW * 0.5f, pillHeightPx - shadowH - 2.dp.toPx()),
                size = Size(shadowW, shadowH),
            )

            val isWalking = !reduceMotion && !isSleeping &&
                (patrolPhase == IslandPatrolPhase.WALK_RIGHT || patrolPhase == IslandPatrolPhase.WALK_LEFT)
            if (isWalking) {
                // Playful tiny trailing footstep stardust puff behind the paws
                val dir = if (patrolPhase == IslandPatrolPhase.WALK_RIGHT) -1f else 1f
                val stepTrailAlpha = ((1f - bounceAmp) * 0.55f).coerceIn(0f, 0.55f)
                val puffX = petCenterXPx + dir * (petSizePx * 0.34f + bounceAmp * 4.dp.toPx())
                val puffY = pillHeightPx - 6.dp.toPx() - bounceAmp * 2.dp.toPx()
                drawCircle(
                    color = statusAccent.copy(alpha = stepTrailAlpha),
                    radius = 1.8.dp.toPx(),
                    center = Offset(puffX, puffY),
                )
                drawCircle(
                    color = Color.White.copy(alpha = stepTrailAlpha * 0.7f),
                    radius = 1.1.dp.toPx(),
                    center = Offset(puffX + dir * 4.5.dp.toPx(), puffY - 1.5.dp.toPx()),
                )
            } else if (!reduceMotion && !isSleeping &&
                (patrolPhase == IslandPatrolPhase.PAUSE_RIGHT || patrolPhase == IslandPatrolPhase.PAUSE_LEFT)
            ) {
                // Tiny floating curiosity sparkle when pausing at the pill edge
                val sparkleAlpha = (sin(pauseTimer * 3.8f) * 0.45f + 0.45f).coerceIn(0f, 0.9f)
                val sparkSide = if (patrolPhase == IslandPatrolPhase.PAUSE_RIGHT) -1f else 1f
                val sx = petCenterXPx + sparkSide * (petSizePx * 0.46f)
                val sy = 11.dp.toPx() - sin(pauseTimer * 3.0f) * 2.dp.toPx()
                val arm = 3.2.dp.toPx()
                drawLine(
                    color = statusAccent.copy(alpha = sparkleAlpha),
                    start = Offset(sx - arm, sy),
                    end = Offset(sx + arm, sy),
                    strokeWidth = 1.2.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = Color.White.copy(alpha = sparkleAlpha),
                    start = Offset(sx, sy - arm),
                    end = Offset(sx, sy + arm),
                    strokeWidth = 1.2.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
        }

        // 2. Subtle Live Activity micro-indicator in the pill HUD layer
        Row(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 16.dp)
                .graphicsLayer { alpha = hudAlpha },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            when {
                isAudioPlaying -> {
                    LiveAudioEqualizerBars(
                        clockSec = ambientClock,
                        reduceMotion = reduceMotion,
                        barColor = ISLAND_MINT,
                    )
                    Text(
                        text = audioTitle.take(7).ifBlank { "Hi-Res 播放" },
                        color = ISLAND_INK,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                hasApproval -> {
                    PulsingStatusDot(color = ISLAND_AMBER, pulse = pulse)
                    Text(
                        text = "待你确认",
                        color = ISLAND_AMBER,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }

                isTaskRunning -> {
                    PulsingStatusDot(color = ISLAND_CYAN, pulse = pulse)
                    Text(
                        text = "执行中",
                        color = ISLAND_INK,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }

                isFocusing -> {
                    PulsingStatusDot(color = ISLAND_BLUE, pulse = pulse)
                    Text(
                        text = "专注 $focusLabel",
                        color = ISLAND_INK,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }

                isListening -> {
                    PulsingStatusDot(color = ISLAND_CYAN, pulse = pulse)
                    Text(
                        text = "倾听中",
                        color = ISLAND_INK,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }

                isSleeping -> {
                    PulsingStatusDot(color = Color(0xFF8FB4FF), pulse = pulse * 0.6f)
                    Text(
                        text = "${petState.skin.shortNameZh} · 静息 zZ",
                        color = ISLAND_INK_SUB,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }

                else -> {
                    Box(
                        modifier = Modifier
                            .size(5.5.dp)
                            .clip(CircleShape)
                            .background(statusAccent.copy(alpha = 0.72f + 0.25f * pulse)),
                    )
                    Text(
                        text = petState.name.ifBlank { petState.skin.labelZh },
                        color = ISLAND_INK_SUB,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // 3. Strolling 3D Living Companion Figurine (foreground layer with horizontal turn flip + hop)
        val safeFacingX = when {
            abs(facingScaleX) >= 0.06f -> facingScaleX
            facingScaleX >= 0f -> 0.06f
            else -> -0.06f
        }
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(bottom = 2.dp)
                .offset { IntOffset(petOffsetXPx.roundToInt(), 0) }
                .size(petSizeDp)
                .graphicsLayer {
                    translationY = hopOffsetPx
                    scaleX = safeFacingX * squashX
                    scaleY = squashY
                    rotationZ = tiltDeg
                    rotationY = peekRotY
                    cameraDistance = 12f * density
                    transformOrigin = TransformOrigin(0.5f, 0.85f)
                },
            contentAlignment = Alignment.Center,
        ) {
            Crossfade(
                targetState = petDrawableRes,
                animationSpec = if (reduceMotion) snap() else tween(200),
                label = "islandCollapsedPetCrossfade",
            ) { resId ->
                Image(
                    painter = painterResource(id = resId),
                    contentDescription = petState.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // Tiny drifting zZ badge right beside the snoozing figurine
        if (isSleeping && !reduceMotion) {
            val drift = (ambientClock * 0.55f) % 1f
            Text(
                text = "zZ",
                color = Color(0xFFA7D3FF).copy(alpha = (1f - drift) * 0.88f),
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .offset {
                        IntOffset(
                            (petOffsetXPx + petSizePx * 0.82f).roundToInt(),
                            (10.dp.toPx() - drift * 8.dp.toPx()).roundToInt(),
                        )
                    },
            )
        }
    }
}

@Composable
private fun ExpandedDynamicIslandCard(
    app: SolNextApp,
    petState: StarPetState,
    @DrawableRes petDrawableRes: Int,
    statusAccent: Color,
    liveTurn: SolSessionHub.LiveTurn?,
    mediaState: OpenMediaState,
    mediaEngine: SolOpenMediaEngine?,
    nowMs: Long,
    hasApproval: Boolean,
    isTaskRunning: Boolean,
    isAudioPlaying: Boolean,
    isFocusing: Boolean,
    reduceMotion: Boolean,
    onCollapse: () -> Unit,
    onStartVoice: () -> Unit,
    onOpenPetCenter: () -> Unit,
    onHideIsland: () -> Unit,
) {
    val localDensity = LocalDensity.current
    val scope = rememberCoroutineScope()
    var swayClock by remember { mutableFloatStateOf(0f) }
    var petToast by remember { mutableStateOf("") }
    val petJump = remember { Animatable(0f) }

    LaunchedEffect(reduceMotion) {
        if (reduceMotion) {
            swayClock = 0f
            return@LaunchedEffect
        }
        var lastNanos = 0L
        while (isActive) {
            withFrameNanos { frameNanos ->
                if (lastNanos == 0L) {
                    lastNanos = frameNanos
                    return@withFrameNanos
                }
                val dt = ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                lastNanos = frameNanos
                swayClock += dt
            }
        }
    }

    LaunchedEffect(petToast) {
        if (petToast.isNotBlank()) {
            delay(2_600L)
            petToast = ""
        }
    }

    val badgeLabel = when {
        hasApproval -> "待你确认"
        isTaskRunning -> "执行中"
        isAudioPlaying -> "Hi-Res 音乐"
        isFocusing -> "专注 ${petState.focusRemainingLabel(nowMs)}"
        else -> petState.mood.labelZh
    }
    val subtitleText = when {
        petToast.isNotBlank() -> petToast
        hasApproval -> "待授权：${petState.pendingApprovals.firstOrNull()?.actionTitle ?: "敏感外部操作"}"
        isTaskRunning -> liveTurn?.statusHint?.takeIf { it.isNotBlank() }
            ?: liveTurn?.intentText?.take(24)
            ?: petState.liveHeroSubtitle(nowMs)
        isAudioPlaying -> {
            val track = mediaState.currentAudio
            val artist = track?.artistOrSource?.takeIf { it.isNotBlank() }
            if (artist != null) "${track.title} · $artist" else track?.title.orEmpty()
        }
        isFocusing -> "心流专注守护中 · 剩余 ${petState.focusRemainingLabel(nowMs)}"
        else -> petState.liveHeroSubtitle(nowMs)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 1. Hero Row: Interactive 64.dp 3D Pet + Live Status / Media Controls + Collapse
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Interactive 64.dp 3D figurine with gentle 3D perspective sway & tap-to-pet bounce
            val petTapInteraction = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clickable(
                        interactionSource = petTapInteraction,
                        indication = null,
                    ) {
                        petToast = app.starPet.petHead()
                        if (!reduceMotion) {
                            scope.launch {
                                petJump.snapTo(0f)
                                petJump.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 520f))
                                petJump.animateTo(0f, spring(dampingRatio = 0.65f, stiffness = 280f))
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                // Soft radial halo behind the 3D figurine
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                statusAccent.copy(alpha = 0.28f),
                                Color(petState.skin.secondaryGlowHex).copy(alpha = 0.10f),
                                Color.Transparent,
                            ),
                        ),
                        radius = size.minDimension * 0.52f,
                    )
                }

                val jumpVal = petJump.value
                val rotY = if (reduceMotion) 0f else sin(swayClock * 1.25f) * 11f
                val floatY = if (reduceMotion) 0f else -sin(swayClock * 2.1f) * 2.2f
                val breathScale = if (reduceMotion) 1f else 1f + sin(swayClock * 2.1f) * 0.025f

                Crossfade(
                    targetState = petDrawableRes,
                    animationSpec = if (reduceMotion) snap() else tween(220),
                    label = "islandExpandedPetCrossfade",
                ) { resId ->
                    Image(
                        painter = painterResource(id = resId),
                        contentDescription = petState.name,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .size(60.dp)
                            .graphicsLayer {
                                translationY = (floatY - jumpVal * 6f) * localDensity.density
                                scaleX = breathScale * (1f - jumpVal * 0.06f)
                                scaleY = breathScale * (1f + jumpVal * 0.08f)
                                rotationY = rotY
                                cameraDistance = 12f * density
                            },
                    )
                }
            }

            // Live Activity Telemetry Column
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = petState.name.ifBlank { petState.skin.labelZh },
                        color = ISLAND_INK,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(statusAccent.copy(alpha = 0.18f))
                            .border(0.6.dp, statusAccent.copy(alpha = 0.45f), RoundedCornerShape(99.dp))
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = badgeLabel,
                            color = statusAccent,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                }

                Text(
                    text = subtitleText,
                    color = ISLAND_INK_SUB,
                    fontSize = 11.5.sp,
                    lineHeight = 15.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )

                // Contextual Live Activity Inline Controls (Music / Active Task / Focus)
                when {
                    isAudioPlaying && mediaEngine != null -> {
                        Row(
                            modifier = Modifier.padding(top = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            LiveAudioEqualizerBars(
                                clockSec = swayClock,
                                reduceMotion = reduceMotion,
                                barColor = ISLAND_MINT,
                            )
                            MiniIslandControlChip(
                                label = if (mediaState.isAudioPlaying) "暂停" else "播放",
                                accent = ISLAND_MINT,
                                onClick = { mediaEngine.togglePlayPause() },
                            )
                            MiniIslandControlChip(
                                label = "下一首",
                                accent = Color.White.copy(alpha = 0.85f),
                                onClick = { mediaEngine.nextAudio() },
                            )
                        }
                    }

                    liveTurn?.active == true -> {
                        Row(
                            modifier = Modifier.padding(top = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            MiniIslandControlChip(
                                label = "停止当前任务",
                                accent = ISLAND_ROSE,
                                onClick = { app.session.stopCurrent() },
                            )
                        }
                    }

                    isFocusing -> {
                        Row(
                            modifier = Modifier.padding(top = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            MiniIslandControlChip(
                                label = "结束专注",
                                accent = ISLAND_BLUE,
                                onClick = { app.starPet.stopFocus(completed = false) },
                            )
                        }
                    }
                }
            }

            // Clean Collapse Button
            Box(
                modifier = Modifier
                    .align(Alignment.Top)
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.08f))
                    .border(0.6.dp, Color.White.copy(alpha = 0.14f), CircleShape)
                    .clickable(onClick = onCollapse),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.size(11.dp)) {
                    val path = Path().apply {
                        moveTo(size.width * 0.18f, size.height * 0.64f)
                        lineTo(size.width * 0.50f, size.height * 0.34f)
                        lineTo(size.width * 0.82f, size.height * 0.64f)
                    }
                    drawPath(
                        path = path,
                        color = ISLAND_INK_SUB,
                        style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round),
                    )
                }
            }
        }

        // 2. Quick 4-Dot 1-Tap 3D Pet Switcher (朔 / 悠 / 墨 / 汐)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Color.White.copy(alpha = 0.05f))
                .border(0.6.dp, Color.White.copy(alpha = 0.09f), RoundedCornerShape(16.dp))
                .padding(horizontal = 6.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StarPetSkin.FEATURED_SKINS.forEach { skin ->
                val selected = petState.skin == skin
                val chipAccent = Color(skin.accentHex)
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (selected) chipAccent.copy(alpha = 0.18f) else Color.Transparent,
                        )
                        .border(
                            width = if (selected) 0.9.dp else 0.5.dp,
                            color = if (selected) chipAccent.copy(alpha = 0.68f) else Color.White.copy(alpha = 0.06f),
                            shape = RoundedCornerShape(12.dp),
                        )
                        .clickable {
                            app.starPet.setSkin(skin)
                        }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        painter = painterResource(id = resolveSwitcherThumbDrawable(skin)),
                        contentDescription = skin.labelZh,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.size(21.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = skin.shortNameZh,
                        color = if (selected) ISLAND_INK else ISLAND_INK_SUB,
                        fontSize = 11.5.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                    )
                    if (selected) {
                        Spacer(modifier = Modifier.width(3.dp))
                        Box(
                            modifier = Modifier
                                .size(4.5.dp)
                                .clip(CircleShape)
                                .background(chipAccent),
                        )
                    }
                }
            }
        }

        // 3. 3 Crisp Action Pills: 语音 · 灵宠中控 · × 关闭灵动岛
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IslandActionPill(
                label = "语音",
                tint = ISLAND_CYAN,
                fill = ISLAND_CYAN.copy(alpha = 0.16f),
                border = ISLAND_CYAN.copy(alpha = 0.42f),
                modifier = Modifier.weight(0.9f),
                onClick = onStartVoice,
            )
            IslandActionPill(
                label = "灵宠中控",
                tint = ISLAND_INK,
                fill = Color.White.copy(alpha = 0.10f),
                border = Color.White.copy(alpha = 0.18f),
                modifier = Modifier.weight(1.05f),
                onClick = onOpenPetCenter,
            )
            IslandActionPill(
                label = "× 关闭灵动岛",
                tint = ISLAND_ROSE,
                fill = ISLAND_ROSE.copy(alpha = 0.13f),
                border = ISLAND_ROSE.copy(alpha = 0.34f),
                modifier = Modifier.weight(1.22f),
                onClick = onHideIsland,
            )
        }
    }
}

@Composable
private fun PulsingStatusDot(
    color: Color,
    pulse: Float,
) {
    Box(
        modifier = Modifier.size(9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(9.dp)
                .clip(CircleShape)
                .background(color.copy(alpha = 0.22f + 0.28f * pulse)),
        )
        Box(
            modifier = Modifier
                .size(5.dp)
                .clip(CircleShape)
                .background(color),
        )
    }
}

@Composable
private fun LiveAudioEqualizerBars(
    clockSec: Float,
    reduceMotion: Boolean,
    barColor: Color,
) {
    Canvas(modifier = Modifier.size(width = 16.dp, height = 12.dp)) {
        val barCount = 4
        val gap = 1.6.dp.toPx()
        val barW = ((size.width - gap * (barCount - 1)) / barCount).coerceAtLeast(1.5f)
        val corner = CornerRadius(barW * 0.5f, barW * 0.5f)
        for (i in 0 until barCount) {
            val norm = if (reduceMotion) {
                when (i) {
                    0 -> 0.48f
                    1 -> 0.88f
                    2 -> 0.64f
                    else -> 0.40f
                }
            } else {
                val wave = sin(clockSec * (6.2f + i * 1.4f) + i * 1.35f) * 0.5f + 0.5f
                0.26f + wave * 0.72f
            }
            val barH = size.height * norm
            val left = i * (barW + gap)
            drawRoundRect(
                color = barColor,
                topLeft = Offset(left, size.height - barH),
                size = Size(barW, barH),
                cornerRadius = corner,
            )
        }
    }
}

@Composable
private fun MiniIslandControlChip(
    label: String,
    accent: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(99.dp))
            .background(accent.copy(alpha = 0.14f))
            .border(0.6.dp, accent.copy(alpha = 0.36f), RoundedCornerShape(99.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = accent,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun IslandActionPill(
    label: String,
    tint: Color,
    fill: Color,
    border: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .height(34.dp)
            .clip(RoundedCornerShape(99.dp))
            .background(fill)
            .border(0.75.dp, border, RoundedCornerShape(99.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = tint,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
