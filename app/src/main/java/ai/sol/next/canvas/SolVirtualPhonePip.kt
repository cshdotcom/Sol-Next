/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.core.brain.SolDualMindTelemetry
import ai.sol.next.ui.theme.SolButton
import ai.sol.next.ui.theme.SolButtonKind
import ai.sol.next.ui.theme.SolButtonSize
import ai.sol.next.ui.theme.SolIcons
import ai.sol.next.ui.theme.SolRadius
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolTheme
import ai.sol.next.ui.theme.SolType
import android.content.Context
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.math.roundToInt

@Immutable
private data class PipColors(
    val isDark: Boolean,
    val glass: Color,
    val glassEdge: Color,
    val well: Color,
    val chipBg: Color,
    val chipEdge: Color,
    val scrim: Color,
    val shadow: Color,
    val ink: Color,
    val ink2: Color,
    val ink3: Color,
    val accent: Color,
    val accentSoft: Color,
    val live: Color,
    val liveSoft: Color,
    val warnSolid: Color,
    val warn: Color,
    val bad: Color,
    val badSoft: Color,
)

@Composable
private fun pipColors(): PipColors {
    val s = SolTheme.colors
    return remember(s) {
        PipColors(
            isDark = s.isDark,
            glass = if (s.isDark) Color(0xFF1E2026) else Color(0xFFFFFFFF),
            glassEdge = if (s.isDark) Color(0xFF3E434F) else Color(0xFFCBD5E1),
            well = if (s.isDark) Color(0xFF101216) else Color(0xFFEEF2F7),
            chipBg = if (s.isDark) Color(0xFF2A2E37) else Color(0xFFF1F5F9),
            chipEdge = if (s.isDark) Color(0xFF454B58) else Color(0xFFD5DCE6),
            scrim = if (s.isDark) Color(0x66000000) else Color(0x260F172A),
            shadow = if (s.isDark) Color(0xB3000000) else Color(0x420F172A),
            ink = s.ink,
            ink2 = s.ink2,
            ink3 = s.ink3,
            accent = s.accent,
            accentSoft = s.accentSoft,
            live = s.ok,
            liveSoft = s.okSoft,
            warnSolid = s.warnSolid,
            warn = s.warn,
            bad = s.bad,
            badSoft = s.badSoft,
        )
    }
}

private fun Modifier.pipShadow(c: PipColors, shape: Shape, elevation: Dp = 18.dp): Modifier =
    this.shadow(elevation, shape, clip = false, ambientColor = c.shadow, spotColor = c.shadow)

private enum class TouchFeedbackKind { TAP, SWIPE, LONG_PRESS, DRAG }

private data class TouchFeedback(
    val start: Offset,
    val end: Offset,
    val kind: TouchFeedbackKind,
    val id: Long,
)

@Immutable
private data class LiveFrameSnapshot(
    val width: Int = 0,
    val height: Int = 0,
    val image: ImageBitmap? = null,
) {
    val hasImage: Boolean get() = image != null && width > 0 && height > 0
}

private val CollapsedWidth = 96.dp
private val ExpandedWidth = 284.dp
private val ExpandedHeaderHeight = 44.dp
private val ExpandedDockHeight = 42.dp
private const val PipMorphDurationMs = 280
private val PipMorphEase = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

private fun mainScreenAspect(context: Context): Float {
    val m = DisplayMetrics()
    @Suppress("DEPRECATION")
    context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.getRealMetrics(m)
    val shortSide = minOf(m.widthPixels, m.heightPixels)
    val longSide = maxOf(m.widthPixels, m.heightPixels)
    return if (shortSide > 0 && longSide > 0) {
        (longSide.toFloat() / shortSide.toFloat()).coerceIn(1.2f, 2.6f)
    } else {
        SolPipSizing.DEFAULT_ASPECT
    }
}

internal data class ImeSafePipLayout(
    val collapsedTop: Float,
    val collapsedBottom: Float,
    val expandedSafeBottom: Float,
    val scrimBottomClearancePx: Float,
)

/**
 * Pure geometry solver keeping both collapsed and expanded virtual screen PiP visible and cleanly
 * lifted above the bottom composer + active soft keyboard so tapping the input box after a task
 * never hides, collapses, or overlaps the composer.
 */
internal fun computeImeSafePipLayout(
    areaHeight: Float,
    safeTop: Float,
    navBottom: Float,
    imeBottom: Float,
    topChromePx: Float,
    bottomChromePx: Float,
    minStagePx: Float,
    expanded: Boolean,
): ImeSafePipLayout {
    val safeH = areaHeight.coerceAtLeast(1f)
    val safeTopClamped = safeTop.coerceAtLeast(0f)
    val navClamped = navBottom.coerceAtLeast(0f)
    val imeClamped = imeBottom.coerceAtLeast(0f)
    val imeOpen = imeClamped > 0f
    val bottomAnchor = maxOf(navClamped, imeClamped)
    val composerClearBottom = bottomAnchor + bottomChromePx.coerceAtLeast(0f)
    val stageMin = minStagePx.coerceAtLeast(1f)
    val maxCollapsedBottom = (safeH - safeTopClamped - stageMin).coerceAtLeast(navClamped)
    val collapsedBottom = composerClearBottom.coerceAtMost(maxCollapsedBottom)
    val rawCollapsedTop = safeTopClamped + topChromePx.coerceAtLeast(0f)
    val collapsedTop = if (safeH - rawCollapsedTop - collapsedBottom >= stageMin) {
        rawCollapsedTop
    } else {
        maxOf(safeTopClamped, safeH - collapsedBottom - stageMin)
    }
    val expandedSafeBottom = if (expanded) {
        if (imeOpen) collapsedBottom else navClamped
    } else {
        bottomAnchor
    }
    return ImeSafePipLayout(
        collapsedTop = collapsedTop,
        collapsedBottom = collapsedBottom,
        expandedSafeBottom = expandedSafeBottom,
        scrimBottomClearancePx = collapsedBottom,
    )
}

/**
 * Collects 15–30 FPS [StateFlow] frames strictly inside a leaf-scoped state holder so parent
 * [SolCanvasRoot] and outer PiP chrome never recompose on frame updates.
 */
@Composable
private fun rememberLiveFrameSnapshot(
    frameFlow: StateFlow<Bitmap?>,
    active: Boolean,
): State<LiveFrameSnapshot> {
    val rawFrame by frameFlow.collectAsState()
    var lastValidFrame by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(active) {
        if (!active) lastValidFrame = null
    }
    val incoming = rawFrame?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
    if (incoming != null && incoming !== lastValidFrame) {
        lastValidFrame = incoming
    }
    val valid = if (active) {
        incoming ?: lastValidFrame?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
    } else {
        incoming
    }
    val snapshot = remember(valid) {
        if (valid == null) {
            LiveFrameSnapshot()
        } else {
            val img = runCatching { valid.asImageBitmap() }.getOrNull()
            if (img != null) LiveFrameSnapshot(width = valid.width, height = valid.height, image = img)
            else LiveFrameSnapshot()
        }
    }
    return rememberUpdatedState(snapshot)
}

/**
 * Unified Floating Virtual-Phone PiP Overlay.
 *
 * Key ergonomics & visual guarantees:
 *  - Smoothly morphs in-place between compact (`96dp`) and expanded (`284dp`, pinch/button resizable `0.65x..1.85x`)
 *    with exact aspect-ratio `ContentScale.Fit` (zero stretching, zero cropping, seamless portrait ↔ landscape ↔ foldable).
 *  - Anchors by default in the bottom-right safe zone (above composer & mode pills so chat bubbles stay 100% unobstructed),
 *    following other corners only when explicitly dragged by the user.
 *  - Theme-adaptive dim scrim when expanded so chat remains visible underneath; tap outside, Back, or `×` to collapse.
 *  - Hide button (`EyeOff` or collapsed `×`) tucks cleanly into a bottom-right `显示画面` pill (tap anytime to reopen).
 *  - Direct 1:1 sub-pixel touch, long-press, swipe, and drag-and-drop mapped on the exact fitted inner display box.
 *  - Zero parent recompositions during 15–30 FPS frame streaming and zero 120Hz animation recomposition churn.
 */
@Composable
fun SolVirtualPhoneOverlay(
    app: SolNextApp,
    topInsetPx: Float = 0f,
    bottomInsetPx: Float = 0f,
    backHandlingEnabled: Boolean = true,
    onCloseVirtualDisplay: (() -> Unit)? = null,
    onToast: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val c = pipColors()
    val context = LocalContext.current
    val active by app.session.virtualDisplayActive.collectAsState()
    val topApp by app.session.virtualDisplayTopApp.collectAsState()
    val expanded by app.session.virtualPhonePipExpanded.collectAsState()
    val hidden by app.session.virtualPhonePipHidden.collectAsState()
    val liveTurn by app.session.liveTurn.collectAsState()
    val dualMind by SolDualMindTelemetry.global.snapshot.collectAsState()

    val reduceMotion = SolTheme.reduceMotion
    val isTaskRunning = liveTurn?.active == true && liveTurn?.conversational != true
    val hasLiveDisplay = active || expanded
    val isConcurrent = dualMind.concurrentOverlapActive || (isTaskRunning && active)
    val needsAttention = false

    val emitToast: (String) -> Unit = remember(onToast, context) {
        onToast ?: { msg ->
            if (msg.isNotBlank()) {
                runCatching { Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
            }
        }
    }

    BackHandler(enabled = backHandlingEnabled && hasLiveDisplay && !hidden && expanded) {
        app.session.setVirtualPhoneExpanded(false)
    }

    val fade = if (reduceMotion) tween<Float>(140) else tween<Float>(220)

    BoxWithConstraints(modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val areaWidth = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val areaHeight = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val hostLandscape = areaWidth > areaHeight
        val safeTop = WindowInsets.statusBars.getTop(density).toFloat()
        val navBottom = WindowInsets.navigationBars.getBottom(density).toFloat()
        val imeBottom = WindowInsets.ime.getBottom(density).toFloat()
        val imeOpen = imeBottom > 0f

        val topChromePx = maxOf(topInsetPx, with(density) { (if (hostLandscape) 52.dp else 58.dp).toPx() })
        val bottomChromePx = maxOf(bottomInsetPx, with(density) { (if (hostLandscape) 118.dp else 126.dp).toPx() })
        val minCollapsedStagePx = with(density) { 84.dp.toPx() }
        // Always keep the live virtual screen visible and cleanly lifted ABOVE the composer + active IME keyboard
        // so tapping the input box after a task NEVER hides, collapses, or shrinks away the virtual screen!
        val imeLayout = computeImeSafePipLayout(
            areaHeight = areaHeight,
            safeTop = safeTop,
            navBottom = navBottom,
            imeBottom = imeBottom,
            topChromePx = topChromePx,
            bottomChromePx = bottomChromePx,
            minStagePx = minCollapsedStagePx,
            expanded = expanded,
        )
        val collapsedTop = imeLayout.collapsedTop
        val collapsedBottom = imeLayout.collapsedBottom
        val effectiveSafeBottom = imeLayout.expandedSafeBottom
        val scrimBottomPadDp = with(density) { imeLayout.scrimBottomClearancePx.toDp() }

        // 1. Hidden-to-Pill compact button at bottom-right ("显示画面" / "等你处理") — stays lifted above composer & IME!
        AnimatedVisibility(
            visible = hasLiveDisplay && hidden,
            modifier = Modifier.align(Alignment.BottomEnd),
            enter = fadeIn(fade),
            exit = fadeOut(fade),
        ) {
            val bottomDp = with(density) { collapsedBottom.toDp() }
            HiddenPipPill(
                colors = c,
                needsAttention = needsAttention,
                reduceMotion = reduceMotion,
                modifier = Modifier.padding(end = 12.dp, bottom = bottomDp + 6.dp),
                onReopen = { app.session.setVirtualPhoneHidden(false) },
            )
        }

        // 2. Theme-adaptive dim scrim behind expanded floating PiP — leaves the bottom composer clear so tapping
        //    the input box directly opens the keyboard WITHOUT collapsing the virtual screen!
        AnimatedVisibility(
            visible = hasLiveDisplay && !hidden && expanded,
            enter = fadeIn(fade),
            exit = fadeOut(fade),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(bottom = scrimBottomPadDp)
                    .background(c.scrim)
                    .pointerInput(Unit) {
                        detectTapGestures { app.session.setVirtualPhoneExpanded(false) }
                    },
            )
        }

        // 3. Unified Smoothly-Morphing Floating Virtual Phone PiP — stays visible above composer & keyboard even when IME is open!
        AnimatedVisibility(
            visible = hasLiveDisplay && !hidden,
            enter = fadeIn(fade),
            exit = fadeOut(fade),
        ) {
            val frameState = rememberLiveFrameSnapshot(app.session.virtualPhoneFrames, active)
            FloatingVirtualPhonePip(
                colors = c,
                frameState = frameState,
                active = active,
                topApp = topApp,
                specProvider = { app.dualDriver.activeVirtualDisplaySpec() },
                expanded = expanded,
                imeOpen = imeOpen,
                isTaskRunning = isTaskRunning,
                isConcurrent = isConcurrent,
                needsAttention = needsAttention,
                reduceMotion = reduceMotion,
                areaWidth = areaWidth,
                areaHeight = areaHeight,
                collapsedTop = collapsedTop,
                collapsedBottom = collapsedBottom,
                safeTop = safeTop,
                safeBottom = effectiveSafeBottom,
                onExpand = { app.session.setVirtualPhoneExpanded(true) },
                onCollapse = { app.session.setVirtualPhoneExpanded(false) },
                onHide = { app.session.setVirtualPhoneHidden(true) },
                onBack = { app.session.backVirtualPhone() },
                onRefreshFrame = { app.session.refreshVirtualPhoneFrame() },
                onTestLaunch = { app.session.testVirtualDisplay { msg -> emitToast(msg) } },
                onBringToFront = {
                    app.session.bringVirtualPhoneToFront()
                    app.session.setVirtualPhoneExpanded(false)
                },
                onCloseDisplay = {
                    if (isTaskRunning) {
                        app.session.stopCurrent()
                    } else if (onCloseVirtualDisplay != null) {
                        onCloseVirtualDisplay()
                    } else {
                        app.session.closeVirtualDisplay()
                    }
                },
                onTapNorm = { x, y -> app.session.tapVirtualPhone(x, y) },
                onLongPressNorm = { x, y, ms -> app.session.longPressVirtualPhone(x, y, ms) },
                onSwipeNorm = { x1, y1, x2, y2, ms -> app.session.swipeVirtualPhone(x1, y1, x2, y2, ms) },
                onDragNorm = { x1, y1, x2, y2, holdMs, moveMs ->
                    app.session.dragVirtualPhone(x1, y1, x2, y2, holdMs, moveMs, settleMs = 120L)
                },
            )
        }
    }
}

@Composable
private fun HiddenPipPill(
    colors: PipColors,
    needsAttention: Boolean,
    reduceMotion: Boolean,
    modifier: Modifier,
    onReopen: () -> Unit,
) {
    val shape = SolShapes.Pill
    val breathState: State<Float>? = if (needsAttention && !reduceMotion) {
        rememberInfiniteTransition(label = "sol-closed-breathe").animateFloat(
            initialValue = 1f,
            targetValue = 0.45f,
            animationSpec = infiniteRepeatable(tween(1000), RepeatMode.Reverse),
            label = "sol-closed-breathe-val",
        )
    } else {
        null
    }
    Row(
        modifier = modifier
            .testTag("sol-virtual-phone-hidden-pill")
            .pipShadow(colors, shape, elevation = 12.dp)
            .background(colors.glass, shape)
            .border(
                if (needsAttention) 1.8.dp else 1.dp,
                if (needsAttention) colors.warnSolid else colors.glassEdge,
                shape,
            )
            .clip(shape)
            .clickable(role = Role.Button, onClickLabel = "显示虚拟屏画面", onClick = onReopen)
            .padding(horizontal = 13.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (needsAttention) {
            Box(
                Modifier
                    .size(7.dp)
                    .graphicsLayer { alpha = breathState?.value ?: 1f }
                    .background(colors.warnSolid, CircleShape),
            )
        } else {
            Icon(SolIcons.Phone, null, Modifier.size(14.dp), tint = colors.accent)
        }
        Text(
            text = if (needsAttention) "等你处理" else "显示画面",
            style = SolType.Hint.copy(fontWeight = FontWeight.SemiBold),
            color = if (needsAttention) colors.warn else colors.ink,
        )
    }
}

@Composable
private fun FloatingVirtualPhonePip(
    colors: PipColors,
    frameState: State<LiveFrameSnapshot>,
    active: Boolean,
    topApp: String,
    specProvider: () -> String,
    expanded: Boolean,
    imeOpen: Boolean,
    isTaskRunning: Boolean,
    isConcurrent: Boolean,
    needsAttention: Boolean,
    reduceMotion: Boolean,
    areaWidth: Float,
    areaHeight: Float,
    collapsedTop: Float,
    collapsedBottom: Float,
    safeTop: Float,
    safeBottom: Float,
    onExpand: () -> Unit,
    onCollapse: () -> Unit,
    onHide: () -> Unit,
    onBack: () -> Unit,
    onRefreshFrame: () -> Unit,
    onTestLaunch: () -> Unit,
    onBringToFront: () -> Unit,
    onCloseDisplay: () -> Unit,
    onTapNorm: (Float, Float) -> Unit,
    onLongPressNorm: (Float, Float, Long) -> Unit,
    onSwipeNorm: (Float, Float, Float, Float, Long) -> Unit,
    onDragNorm: (Float, Float, Float, Float, Long, Long) -> Unit,
) {
    val density = LocalDensity.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // Read ONLY geometry ints here via derivedStateOf so 30 FPS Bitmap swaps NEVER recompose outer PiP chrome!
    val frameGeom by remember(frameState) {
        derivedStateOf {
            val snap = frameState.value
            Triple(snap.width, snap.height, snap.hasImage)
        }
    }
    val frameW = frameGeom.first
    val frameH = frameGeom.second
    val hasFrameImage = frameGeom.third

    val screenAspect = remember(areaWidth, areaHeight) { mainScreenAspect(context) }
    val hostLandscape = areaWidth > areaHeight
    val frameKind = remember(frameW, frameH) { SolPipSizing.classifyFrame(frameW, frameH) }
    val aspect = remember(frameW, frameH, hasFrameImage, expanded, hostLandscape, screenAspect) {
        if (hasFrameImage) {
            SolPipSizing.frameAspect(frameW, frameH, screenAspect)
        } else if (expanded) {
            if (hostLandscape) 0.85f else 1.35f
        } else {
            screenAspect.coerceIn(1.45f, 2.15f)
        }
    }
    val specBadge = remember(active, frameW, frameH) { specProvider() }

    var expandedScale by rememberSaveable { mutableStateOf(1f) }
    var pinching by remember { mutableStateOf(false) }
    var expandedManualPos by remember { mutableStateOf<Offset?>(null) }

    LaunchedEffect(expanded, areaWidth, areaHeight, frameKind) {
        if (!expanded) expandedManualPos = null
    }

    // Compute target size & bounds directly from discrete target state (eliminates double-cascaded tween lag!).
    val (restTop, restBottom) = SolPipPhysics.restingInsets(
        collapsedTop = collapsedTop,
        collapsedBottom = collapsedBottom,
        safeTop = safeTop,
        safeBottom = safeBottom,
        collapsedShare = if (expanded) 0f else 1f,
    )

    val targetInsetDp = if (expanded) 6.dp else 3.5.dp
    val chromeExtraHeightDp = if (expanded) ExpandedHeaderHeight + ExpandedDockHeight else 0.dp
    val target = run {
        val marginPx = with(density) { 20.dp.toPx() }
        val chromeExtraPx = with(density) { chromeExtraHeightDp.toPx() }
        val availW = (areaWidth - marginPx).coerceAtLeast(1f)
        val availH = (areaHeight - restTop - restBottom - marginPx).coerceAtLeast(1f)
        val baseDp = when (frameKind) {
            SolPipSizing.FrameKind.Landscape -> when {
                expanded -> if (hostLandscape) 420.dp else 348.dp
                else -> if (hostLandscape) 148.dp else 156.dp
            }
            SolPipSizing.FrameKind.Square -> when {
                expanded -> if (hostLandscape) 276.dp else 296.dp
                else -> if (hostLandscape) 96.dp else 108.dp
            }
            SolPipSizing.FrameKind.Portrait -> when {
                expanded -> if (hostLandscape) 236.dp else ExpandedWidth
                else -> if (hostLandscape) 82.dp else CollapsedWidth
            }
        }
        val activeScale = if (expanded) SolPipSizing.scale(expandedScale) else 1f
        val minExpandedDp = when {
            imeOpen -> 256.dp
            activeScale < 0.95f -> 188.dp
            else -> 220.dp
        }
        val minWidthPx = if (expanded) with(density) { minExpandedDp.toPx() }.coerceAtMost(availW) else 0f
        val requestedPx = with(density) { (baseDp * activeScale).toPx() }
        val windowSize = SolPipSizing.computeWindowSize(
            requestedWidth = requestedPx,
            aspect = aspect,
            availableWidth = availW,
            availableHeight = availH,
            inset = with(density) { (targetInsetDp * 2).toPx() },
            chromeHeight = chromeExtraPx,
            minWidth = minWidthPx,
        )
        with(density) { windowSize.width.toDp() to windowSize.height.toDp() }
    }

    val sizeSpec = if (reduceMotion || pinching) snap<Dp>() else tween(PipMorphDurationMs, easing = PipMorphEase)
    val w by animateDpAsState(target.first, sizeSpec, label = "sol-pip-w")
    val h by animateDpAsState(target.second, sizeSpec, label = "sol-pip-h")
    val insetDp by animateDpAsState(targetInsetDp, sizeSpec, label = "sol-pip-inset")
    val outerCornerDp by animateDpAsState(
        if (expanded) SolRadius.Sheet else SolRadius.Card,
        sizeSpec,
        label = "sol-pip-corner",
    )
    val targetWPx = with(density) { target.first.toPx() }
    val targetHPx = with(density) { target.second.toPx() }

    val bounds = SolPipPhysics.Bounds(
        width = areaWidth,
        height = areaHeight,
        pipWidth = targetWPx,
        pipHeight = targetHPx,
        margin = with(density) { 10.dp.toPx() },
        top = restTop,
        bottom = restBottom,
    )
    val currentBounds by rememberUpdatedState(bounds)
    val motionOff by rememberUpdatedState(reduceMotion)
    val expandedNow by rememberUpdatedState(expanded)
    val expandAction by rememberUpdatedState(onExpand)

    // Default resting anchor is strictly BottomEnd (73px above composer/mode bar); only changes on explicit user drag!
    var corner by rememberSaveable { mutableStateOf(SolPipPhysics.DEFAULT_CORNER) }
    var userPinnedCorner by rememberSaveable { mutableStateOf(false) }
    var free by remember { mutableStateOf<Offset?>(null) }
    var settleJob by remember { mutableStateOf<Job?>(null) }

    // Reset to non-intrusive BottomEnd default anchor whenever a virtual display session closes and reopens fresh!
    LaunchedEffect(active) {
        if (!active) {
            settleJob?.cancel()
            settleJob = null
            free = null
            corner = SolPipPhysics.DEFAULT_CORNER
            userPinnedCorner = false
        } else if (!userPinnedCorner) {
            corner = SolPipPhysics.DEFAULT_CORNER
        }
    }

    // Reset any stale free/spring or manual pixel offset when host screen rotates or virtual app flips orientation!
    LaunchedEffect(areaWidth, areaHeight, frameKind) {
        settleJob?.cancel()
        settleJob = null
        free = null
        if (!userPinnedCorner) {
            corner = SolPipPhysics.DEFAULT_CORNER
        }
        expandedManualPos = expandedManualPos?.let { pos ->
            val (cx, cy) = currentBounds.clamp(pos.x, pos.y)
            Offset(cx, cy)
        }
    }

    fun springTo(targetCorner: SolPipPhysics.Corner, start: Offset, vx: Float, vy: Float, byUserDrag: Boolean) {
        settleJob?.cancel()
        corner = targetCorner
        if (byUserDrag) {
            userPinnedCorner = targetCorner != SolPipPhysics.DEFAULT_CORNER
        }
        if (motionOff) {
            free = null
            return
        }
        val (clampedStartX, clampedStartY) = currentBounds.clamp(start.x, start.y)
        val safeVx = SolPipPhysics.clampVelocity(vx)
        val safeVy = SolPipPhysics.clampVelocity(vy)
        settleJob = scope.launch {
            val spring = SolPipPhysics.Spring(response = 0.4f, dampingRatio = 1f)
            var mx = SolPipPhysics.Motion(clampedStartX, safeVx)
            var my = SolPipPhysics.Motion(clampedStartY, safeVy)
            var last = withFrameNanos { it }
            while (true) {
                val now = withFrameNanos { it }
                val dt = (now - last) / 1e9f
                last = now
                val (tx, ty) = currentBounds.position(targetCorner)
                mx = spring.step(mx, tx, dt)
                my = spring.step(my, ty, dt)
                free = Offset(mx.position, my.position)
                if (spring.settled(mx, tx) && spring.settled(my, ty)) break
            }
            free = null
        }
    }

    val activeCorner = if (userPinnedCorner) corner else SolPipPhysics.DEFAULT_CORNER
    val targetPos = run {
        val (cx, cy) = when {
            free != null -> bounds.clamp(free!!.x, free!!.y)
            expanded -> {
                val manual = expandedManualPos
                if (manual != null) bounds.clamp(manual.x, manual.y) else bounds.centeredPosition()
            }
            else -> bounds.position(activeCorner)
        }
        Offset(cx, cy)
    }
    val posSpec = if (reduceMotion || pinching || free != null || (expanded && expandedManualPos != null)) {
        snap<Float>()
    } else {
        tween(PipMorphDurationMs, easing = PipMorphEase)
    }
    val animX by animateFloatAsState(targetPos.x, posSpec, label = "sol-pip-x")
    val animY by animateFloatAsState(targetPos.y, posSpec, label = "sol-pip-y")
    val clampedPos = Offset(animX, animY)
    val currentClampedPos by rememberUpdatedState(clampedPos)
    val outer = RoundedCornerShape(outerCornerDp)
    val inner = RoundedCornerShape(if (expanded) SolRadius.Chip else 11.dp)

    // Keep infinite transition as State<Float>? and read strictly in graphicsLayer (0 recompositions/sec!).
    val breathState: State<Float>? = if ((needsAttention || isConcurrent) && !reduceMotion) {
        rememberInfiniteTransition(label = "sol-pip-breathe").animateFloat(
            initialValue = 1f,
            targetValue = 0.48f,
            animationSpec = infiniteRepeatable(tween(920), RepeatMode.Reverse),
            label = "sol-pip-breathe-val",
        )
    } else {
        null
    }

    val tapTolerancePx = with(density) { 12.dp.toPx() }

    Box(Modifier.offset { IntOffset(clampedPos.x.roundToInt(), clampedPos.y.roundToInt()) }) {
        if (needsAttention) {
            Box(
                Modifier
                    .offset((-5).dp, (-5).dp)
                    .size(w + 10.dp, h + 10.dp)
                    .graphicsLayer { alpha = breathState?.value ?: 1f }
                    .blur(10.dp)
                    .background(colors.warnSolid.copy(alpha = 0.55f), outer),
            )
        }

        Box(
            Modifier
                .testTag(if (expanded) "sol-virtual-phone-expanded" else "sol-virtual-phone-pip")
                .size(w, h)
                .pipShadow(colors, outer, elevation = if (expanded) 22.dp else 16.dp)
                .background(colors.glass, outer)
                .border(1.dp, colors.glassEdge, outer)
                .then(
                    if (expanded) {
                        // Expanded card: 2-finger pinch-to-resize works anywhere without competing with 1-finger touches.
                        Modifier.pointerInput(Unit) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false)
                                try {
                                    while (true) {
                                        val ev = awaitPointerEvent()
                                        if (ev.changes.count { it.pressed } >= 2) {
                                            pinching = true
                                            settleJob?.cancel()
                                            free = null
                                            val zoom = ev.calculateZoom()
                                            if (zoom.isFinite() && zoom > 0f) {
                                                expandedScale = SolPipSizing.scale(expandedScale * zoom)
                                            }
                                            ev.changes.forEach { it.consume() }
                                        }
                                        if (ev.changes.none { it.pressed }) break
                                    }
                                } finally {
                                    pinching = false
                                }
                            }
                        }
                    } else {
                        // Collapsed PiP: unified single-finger drag (with velocity 4-corner spring snap) + tap-to-expand.
                        Modifier.pointerInput(tapTolerancePx) {
                            val tracker = VelocityTracker()
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val (ox, oy) = free?.let { currentBounds.clamp(it.x, it.y) }
                                    ?: currentBounds.position(if (userPinnedCorner) corner else SolPipPhysics.DEFAULT_CORNER)
                                val origin = Offset(ox, oy)
                                var total = Offset.Zero
                                var dragging = false
                                var multiTouch = currentEvent.changes.size > 1
                                val dragThreshold = maxOf(viewConfiguration.touchSlop * 1.4f, tapTolerancePx)
                                tracker.resetTracking()
                                tracker.addPosition(down.uptimeMillis, origin + down.position)
                                var liftedCleanly = false
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    if (ev.changes.size > 1 || ev.changes.count { it.pressed } >= 2) {
                                        multiTouch = true
                                    }
                                    val change = ev.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!change.pressed) {
                                        liftedCleanly = true
                                        change.consume()
                                        break
                                    }
                                    total += change.positionChange()
                                    if (!dragging && total.getDistance() > dragThreshold) {
                                        dragging = true
                                        settleJob?.cancel()
                                    }
                                    if (dragging) {
                                        change.consume()
                                        val (nx, ny) = currentBounds.clamp(origin.x + total.x, origin.y + total.y)
                                        free = Offset(nx, ny)
                                        tracker.addPosition(change.uptimeMillis, origin + down.position + total)
                                    }
                                }
                                if (dragging) {
                                    val v = tracker.calculateVelocity()
                                    val start = free ?: currentClampedPos
                                    val targetCorner = SolPipPhysics.snapCorner(start.x, start.y, v.x, v.y, currentBounds)
                                    springTo(targetCorner, start, v.x, v.y, byUserDrag = true)
                                } else if (liftedCleanly && !multiTouch && !expandedNow) {
                                    settleJob?.cancel()
                                    free = null
                                    expandAction()
                                }
                            }
                        }
                    },
                )
                .padding(insetDp),
        ) {
            Column(Modifier.fillMaxSize()) {
                // 1. Dedicated Top Drag Header when Expanded (never overlaps the virtual display!)
                if (expanded) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(ExpandedHeaderHeight)
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    val (ox, oy) = (expandedManualPos ?: currentClampedPos).let {
                                        currentBounds.clamp(it.x, it.y)
                                    }
                                    val origin = Offset(ox, oy)
                                    var total = Offset.Zero
                                    var dragging = false
                                    while (true) {
                                        val ev = awaitPointerEvent()
                                        // Yield immediately to parent 2-finger pinch-to-resize!
                                        if (ev.changes.count { it.pressed } >= 2) break
                                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!ch.pressed) break
                                        total += ch.positionChange()
                                        if (!dragging && total.getDistance() > viewConfiguration.touchSlop) {
                                            dragging = true
                                            settleJob?.cancel()
                                            free = null
                                        }
                                        if (dragging) {
                                            ch.consume()
                                            val (cx, cy) = currentBounds.clamp(origin.x + total.x, origin.y + total.y)
                                            expandedManualPos = Offset(cx, cy)
                                        }
                                    }
                                }
                            }
                            .padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .graphicsLayer { alpha = breathState?.value ?: 1f }
                                .background(if (isTaskRunning) colors.accent else colors.live, CircleShape),
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "虚拟屏实时画面",
                                style = SolType.Caption.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                                color = colors.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = friendlyVirtualAppName(topApp) + " · " + specBadge.substringBefore(" · "),
                                style = SolType.Micro.copy(fontSize = 10.sp, lineHeight = 12.sp),
                                color = colors.ink2,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = if (isTaskRunning) "执行中" else "实时",
                            style = SolType.Micro.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                            color = if (isTaskRunning) colors.accent else colors.live,
                            maxLines = 1,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .background(if (isTaskRunning) colors.accentSoft else colors.liveSoft)
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                        PipIconButton(
                            colors = colors,
                            icon = SolIcons.Close,
                            label = "收起",
                            tag = "sol-pip-collapse",
                            onClick = onCollapse,
                        )
                    }
                }

                // 2. Center 1:1 Exact Aspect-Ratio Virtual Display Surface
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(inner)
                        .background(colors.well),
                    contentAlignment = Alignment.Center,
                ) {
                    if (hasFrameImage) {
                        PipLiveFrameViewport(
                            colors = colors,
                            frameState = frameState,
                            expanded = expanded,
                            pinching = pinching,
                            innerShape = inner,
                            onTapNorm = onTapNorm,
                            onLongPressNorm = onLongPressNorm,
                            onSwipeNorm = onSwipeNorm,
                            onDragNorm = onDragNorm,
                        )
                    } else {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(if (expanded) 7.dp else 5.dp),
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            Icon(
                                SolIcons.Phone,
                                null,
                                Modifier.size(if (expanded) 26.dp else 18.dp),
                                tint = colors.accent,
                            )
                            Text(
                                text = if (expanded) "独立虚拟屏已就绪" else "虚拟屏就绪",
                                style = SolType.Micro.copy(fontWeight = FontWeight.SemiBold),
                                color = colors.ink,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                            )
                            if (expanded) {
                                Text(
                                    text = "下达任务后将在此独立运行，不打扰主屏",
                                    style = SolType.Micro.copy(fontSize = 10.5.sp, lineHeight = 14.sp),
                                    color = colors.ink2,
                                    textAlign = TextAlign.Center,
                                    maxLines = 2,
                                )
                                SolButton(
                                    text = "打开系统设置预览",
                                    onClick = onTestLaunch,
                                    kind = SolButtonKind.Secondary,
                                    size = SolButtonSize.Small,
                                )
                            }
                        }
                    }

                    // Collapsed-only high-contrast top status pill + bottom tap affordance (touch-transparent)
                    if (!expanded) {
                        val compactLandscape = h < 78.dp
                        if (isTaskRunning) {
                            Row(
                                Modifier
                                    .align(Alignment.TopStart)
                                    .padding(start = 4.dp, top = if (compactLandscape) 3.dp else 4.dp, end = 24.dp)
                                    .pipShadow(colors, SolShapes.Pill, elevation = 3.dp)
                                    .background(colors.glass.copy(alpha = 0.94f), SolShapes.Pill)
                                    .border(0.85.dp, colors.accent.copy(alpha = 0.72f), SolShapes.Pill)
                                    .padding(horizontal = 5.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Box(
                                    Modifier
                                        .size(5.dp)
                                        .graphicsLayer { alpha = breathState?.value ?: 1f }
                                        .background(colors.accent, CircleShape),
                                )
                                Text(
                                    text = friendlyVirtualAppName(topApp).take(4),
                                    style = SolType.Micro.copy(fontSize = 9.sp, lineHeight = 11.sp, fontWeight = FontWeight.SemiBold),
                                    color = colors.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Text(
                            text = "点此展开",
                            style = SolType.Micro.copy(fontSize = 9.sp, lineHeight = 11.sp, fontWeight = FontWeight.SemiBold),
                            color = colors.ink,
                            maxLines = 1,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = if (compactLandscape) 3.dp else 4.dp)
                                .pipShadow(colors, SolShapes.Pill, elevation = 3.dp)
                                .background(colors.glass.copy(alpha = 0.94f), SolShapes.Pill)
                                .border(0.85.dp, colors.glassEdge, SolShapes.Pill)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }

                // 3. Dedicated Bottom Labeled Action Options Bar when Expanded (zero clipping in portrait OR landscape!)
                if (expanded) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(ExpandedDockHeight)
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 1.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.5.dp),
                    ) {
                        PipActionChip(colors, SolIcons.Back, "返回", "sol-pip-back", onBack)
                        PipActionChip(colors, SolIcons.Refresh, "刷新", "sol-pip-refresh", onRefreshFrame)
                        PipActionChip(colors, SolIcons.PopOut, "切主屏", "sol-pip-popout", onBringToFront)
                        PipActionChip(colors, SolIcons.EyeOff, "隐藏", "sol-pip-hide", onHide)
                        PipActionChip(
                            colors = colors,
                            icon = SolIcons.Trash,
                            label = if (isTaskRunning) "停止" else "关闭",
                            tag = "sol-pip-close-display",
                            onClick = onCloseDisplay,
                            destructive = true,
                        )
                        PipResizeButton(colors, "−", "缩小", "sol-pip-smaller") {
                            expandedScale = SolPipSizing.scale(expandedScale / 1.2f)
                        }
                        PipResizeButton(colors, "+", "放大", "sol-pip-larger") {
                            expandedScale = SolPipSizing.scale(expandedScale * 1.2f)
                        }
                        PipResizeButton(colors, "↺", "重置大小", "sol-pip-reset") {
                            expandedScale = 1f
                            expandedManualPos = null
                        }
                    }
                }
            }
        }

        // Crisp status border ring around the outer frame
        val glowColor = when {
            needsAttention -> colors.warnSolid
            isTaskRunning -> colors.accent.copy(alpha = 0.78f)
            else -> null
        }
        if (glowColor != null) {
            Box(
                Modifier
                    .size(w, h)
                    .graphicsLayer { if (needsAttention) alpha = breathState?.value ?: 1f }
                    .border(2.dp, glowColor, outer),
            )
        }

        // Top-right 1-tap × hide button when collapsed (never collides with TopStart pill or screen margin)
        if (!expanded) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 6.dp, y = (-6).dp)
                    .size(30.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClickLabel = "隐藏悬浮画面", onClick = onHide)
                    .testTag("sol-pip-collapsed-hide"),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(22.dp)
                        .pipShadow(colors, CircleShape, elevation = 6.dp)
                        .background(colors.glass, CircleShape)
                        .border(1.dp, colors.glassEdge, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(SolIcons.Close, "隐藏悬浮画面", Modifier.size(11.dp), tint = colors.ink)
                }
            }
        }
    }
}

/**
 * Leaf viewport that reads [frameState] at 15–30 FPS and maps 1:1 sub-pixel touches strictly
 * inside the exact fitted `fitW x fitH` frame box (zero letterbox coordinate skew, zero parent recomposition).
 */
@Composable
private fun PipLiveFrameViewport(
    colors: PipColors,
    frameState: State<LiveFrameSnapshot>,
    expanded: Boolean,
    pinching: Boolean,
    innerShape: Shape,
    onTapNorm: (Float, Float) -> Unit,
    onLongPressNorm: (Float, Float, Long) -> Unit,
    onSwipeNorm: (Float, Float, Float, Float, Long) -> Unit,
    onDragNorm: (Float, Float, Float, Float, Long, Long) -> Unit,
) {
    val density = LocalDensity.current
    val snap = frameState.value
    val image = snap.image ?: return

    var touchFeedback by remember { mutableStateOf<TouchFeedback?>(null) }
    val pinchingNow by rememberUpdatedState(pinching)
    val tapNormAction by rememberUpdatedState(onTapNorm)
    val longPressNormAction by rememberUpdatedState(onLongPressNorm)
    val swipeNormAction by rememberUpdatedState(onSwipeNorm)
    val dragNormAction by rememberUpdatedState(onDragNorm)
    val minMovePx = with(density) { 10.dp.toPx() }

    LaunchedEffect(expanded, snap.width, snap.height) {
        touchFeedback = null
    }

    LaunchedEffect(touchFeedback?.id) {
        if (touchFeedback != null) {
            delay(360L)
            touchFeedback = null
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val (fitW, fitH) = SolPipSizing.fittedFrameSize(snap.width, snap.height, maxWidth, maxHeight)
        Box(
            Modifier
                .size(fitW, fitH)
                .clip(innerShape)
                .testTag("sol-pip-frame")
                .then(
                    if (expanded) {
                        Modifier.pointerInput(snap.width, snap.height, minMovePx) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val startPos = down.position
                                val downTime = SystemClock.uptimeMillis()
                                var endPos = startPos
                                var firstMovedAt = -1L
                                var multiTouch = currentEvent.changes.size > 1 || pinchingNow
                                var liftedCleanly = false
                                val moveSlopPx = maxOf(viewConfiguration.touchSlop, minMovePx)
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    if (ev.changes.size > 1 || ev.changes.count { it.pressed } >= 2 || pinchingNow) {
                                        multiTouch = true
                                    }
                                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                    endPos = ch.position
                                    if (firstMovedAt < 0L) {
                                        val d = hypot((endPos.x - startPos.x).toDouble(), (endPos.y - startPos.y).toDouble())
                                        if (d >= moveSlopPx) {
                                            firstMovedAt = SystemClock.uptimeMillis()
                                        }
                                    }
                                    if (!multiTouch) ch.consume()
                                    if (!ch.pressed) {
                                        liftedCleanly = true
                                        break
                                    }
                                }
                                if (multiTouch || !liftedCleanly) return@awaitEachGesture
                                val bw = size.width.toFloat()
                                val bh = size.height.toFloat()
                                val normStart = SolPipSizing.normalizeTouch(startPos.x, startPos.y, bw, bh)
                                    ?: return@awaitEachGesture
                                val (x1, y1) = normStart
                                val upTime = SystemClock.uptimeMillis()
                                val totalDur = (upTime - downTime).coerceAtLeast(1L)
                                val moveSlop = maxOf(viewConfiguration.touchSlop, minMovePx).toDouble()
                                val dist = hypot((endPos.x - startPos.x).toDouble(), (endPos.y - startPos.y).toDouble())
                                val clampedStart = Offset(startPos.x.coerceIn(0f, bw), startPos.y.coerceIn(0f, bh))
                                val clampedEnd = Offset(endPos.x.coerceIn(0f, bw), endPos.y.coerceIn(0f, bh))
                                if (dist < moveSlop) {
                                    if (totalDur >= 420L) {
                                        longPressNormAction(x1, y1, totalDur.coerceIn(550L, 4_000L))
                                        touchFeedback = TouchFeedback(
                                            clampedStart,
                                            clampedStart,
                                            TouchFeedbackKind.LONG_PRESS,
                                            SystemClock.elapsedRealtimeNanos(),
                                        )
                                    } else {
                                        tapNormAction(x1, y1)
                                        touchFeedback = TouchFeedback(
                                            clampedStart,
                                            clampedStart,
                                            TouchFeedbackKind.TAP,
                                            SystemClock.elapsedRealtimeNanos(),
                                        )
                                    }
                                } else {
                                    val (x2, y2) = SolPipSizing.normalizeTouch(endPos.x, endPos.y, bw, bh)
                                        ?: return@awaitEachGesture
                                    val initialHoldMs = if (firstMovedAt > downTime) (firstMovedAt - downTime) else 0L
                                    if (initialHoldMs >= 320L) {
                                        val moveMs = (upTime - firstMovedAt).coerceIn(180L, 2_500L)
                                        dragNormAction(x1, y1, x2, y2, initialHoldMs.coerceIn(480L, 2_500L), moveMs)
                                        touchFeedback = TouchFeedback(
                                            clampedStart,
                                            clampedEnd,
                                            TouchFeedbackKind.DRAG,
                                            SystemClock.elapsedRealtimeNanos(),
                                        )
                                    } else {
                                        val dur = totalDur.coerceIn(100L, 700L)
                                        swipeNormAction(x1, y1, x2, y2, dur)
                                        touchFeedback = TouchFeedback(
                                            clampedStart,
                                            clampedEnd,
                                            TouchFeedbackKind.SWIPE,
                                            SystemClock.elapsedRealtimeNanos(),
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        Modifier
                    },
                ),
        ) {
            Image(
                bitmap = image,
                contentDescription = "后台虚拟手机实时画面",
                alignment = Alignment.Center,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
            touchFeedback?.let { fb ->
                Canvas(Modifier.fillMaxSize()) {
                    val s = Offset(fb.start.x.coerceIn(0f, size.width), fb.start.y.coerceIn(0f, size.height))
                    val e = Offset(fb.end.x.coerceIn(0f, size.width), fb.end.y.coerceIn(0f, size.height))
                    when (fb.kind) {
                        TouchFeedbackKind.SWIPE -> {
                            drawLine(
                                color = colors.accent.copy(alpha = 0.9f),
                                start = s,
                                end = e,
                                strokeWidth = 6f,
                                cap = StrokeCap.Round,
                            )
                            drawCircle(colors.accent.copy(alpha = 0.92f), radius = 10f, center = e)
                        }
                        TouchFeedbackKind.DRAG -> {
                            drawCircle(colors.warnSolid.copy(alpha = 0.32f), radius = 22f, center = s)
                            drawLine(
                                color = colors.accent.copy(alpha = 0.95f),
                                start = s,
                                end = e,
                                strokeWidth = 7f,
                                cap = StrokeCap.Round,
                            )
                            drawCircle(colors.accent, radius = 13f, center = e)
                        }
                        TouchFeedbackKind.LONG_PRESS -> {
                            drawCircle(colors.warnSolid.copy(alpha = 0.28f), radius = 30f, center = s)
                            drawCircle(colors.warnSolid, radius = 17f, center = s, style = Stroke(width = 4f))
                        }
                        TouchFeedbackKind.TAP -> {
                            drawCircle(colors.accent.copy(alpha = 0.26f), radius = 22f, center = s)
                            drawCircle(colors.accent, radius = 13f, center = s, style = Stroke(width = 3.5f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PipActionChip(
    colors: PipColors,
    icon: ImageVector,
    label: String,
    tag: String,
    onClick: () -> Unit,
    destructive: Boolean = false,
) {
    val bg = if (destructive) colors.badSoft else colors.chipBg
    val edge = if (destructive) colors.bad.copy(alpha = 0.38f) else colors.chipEdge
    val fg = if (destructive) colors.bad else colors.ink
    Row(
        modifier = Modifier
            .height(31.dp)
            .clip(SolShapes.Pill)
            .background(bg)
            .border(0.75.dp, edge, SolShapes.Pill)
            .clickable(role = Role.Button, onClickLabel = label, onClick = onClick)
            .padding(horizontal = 5.5.dp)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.5.dp),
    ) {
        Icon(icon, label, Modifier.size(11.5.dp), tint = fg)
        Text(
            text = label,
            style = SolType.Micro.copy(fontSize = 10.5.sp, lineHeight = 13.sp, fontWeight = FontWeight.Medium),
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
private fun PipIconButton(
    colors: PipColors,
    icon: ImageVector,
    label: String,
    tag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(32.dp)
            .background(colors.chipBg, CircleShape)
            .border(0.85.dp, colors.chipEdge, CircleShape)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClickLabel = label, onClick = onClick)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, Modifier.size(14.dp), tint = colors.ink)
    }
}

@Composable
private fun PipResizeButton(
    colors: PipColors,
    mark: String,
    label: String,
    tag: String,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(32.dp)
            .background(colors.chipBg, CircleShape)
            .border(0.75.dp, colors.chipEdge, CircleShape)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClickLabel = label, onClick = onClick)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Text(mark, style = SolType.Hint.copy(fontWeight = FontWeight.SemiBold), color = colors.ink)
    }
}

internal fun friendlyVirtualAppName(pkg: String): String {
    val clean = pkg.trim()
    if (clean.isBlank()) return "后台虚拟手机"
    return when {
        clean.contains("settings") -> "系统设置"
        clean.contains("calculator") -> "计算器"
        clean.contains("jkchess") -> "金铲铲之战"
        clean.contains("tmgp.sgame") -> "王者荣耀"
        clean.contains("tmgp.pubgmhd") -> "和平精英"
        clean.contains("mihoyo") || clean.contains("yuanshen") -> "原神"
        clean.contains("tencent.mm") -> "微信"
        clean.contains("alipay") -> "支付宝"
        clean.contains("taobao") -> "淘宝"
        clean.contains("jingdong") -> "京东"
        clean.contains("meituan") -> "美团"
        clean.contains("douyin") || clean.contains("aweme") -> "抖音"
        clean.contains("bilibili") -> "哔哩哔哩"
        clean.contains("xhs") || clean.contains("xingin") -> "小红书"
        clean.contains("chrome") -> "Chrome"
        clean.contains("calendar") -> "日历"
        clean.contains("deskclock") || clean.contains("clock") -> "时钟"
        else -> clean.substringAfterLast('.').ifBlank { clean }
    }
}
