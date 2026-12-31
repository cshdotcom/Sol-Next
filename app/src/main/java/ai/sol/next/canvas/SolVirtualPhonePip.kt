/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolDualDisplayDriver
import ai.sol.next.bg.SolMultiVirtualScreenPool.PipPreview
import ai.sol.next.bg.matchesTarget
import ai.sol.next.bg.SharedFrameStream.Pace
import ai.sol.next.bridge.MobileComputerUseShare
import ai.sol.next.bg.SolVirtualDisplay
import ai.sol.next.i18n.solTr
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
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.TextureView
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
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
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.hypot
import kotlin.math.roundToInt
import java.util.concurrent.atomic.AtomicBoolean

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

private val CollapsedWidth = 96.dp
private val ExpandedWidth = 284.dp
private val ExpandedHeaderHeight = 44.dp
private val ExpandedDockHeight = 42.dp
private const val PipMorphDurationMs = 280
private const val ChatExpandDurationMs = 140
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
 * Draw only on the input rectangle: the preview can be letterboxed by its tile, and the input
 * can in turn be letterboxed inside that upright frame. Use the same fit as the touch mapper.
 * This modifier participates only in measurement and clipping, never in pointer dispatch.
 */
@Composable
internal fun SolFittedActionPointer(
    displayId: Int,
    frameWidth: Int,
    frameHeight: Int,
    inputWidth: Int,
    inputHeight: Int,
    modifier: Modifier,
) {
    if (displayId <= Display.DEFAULT_DISPLAY || minOf(frameWidth, frameHeight, inputWidth, inputHeight) <= 0) return
    key(displayId, frameWidth, frameHeight, inputWidth, inputHeight) {
        val bounds = remember(frameWidth, frameHeight, inputWidth, inputHeight) {
            Modifier.layout { child, constraints ->
                val w = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth
                val h = if (constraints.hasBoundedHeight) constraints.maxHeight else constraints.minHeight
                val frame = SolPipSizing.computeContentFitRect(
                    frameWidth.toFloat(), frameHeight.toFloat(), w.toFloat(), h.toFloat(),
                )
                val input = SolPipSizing.computeContentFitRect(
                    inputWidth.toFloat(), inputHeight.toFloat(), frame.drawnW, frame.drawnH,
                )
                val width = input.drawnW.roundToInt().coerceIn(0, w)
                val height = input.drawnH.roundToInt().coerceIn(0, h)
                val placeable = child.measure(Constraints.fixed(width, height))
                layout(w, h) {
                    // Screen coordinates are physical, not mirrored by the interface language.
                    placeable.place((w - width) / 2, (h - height) / 2)
                }
            }
        }
        SolActionPointer(displayId, modifier.then(bounds))
    }
}

/**
 * Pixel changes invalidate the painter. Only frame availability and geometry affect layout.
 */
@Composable
private fun PipLiveFrameSurface(
    frames: MobilePreviewFrames,
    mustClearFrame: Boolean,
    contentDescription: String,
    pointerDisplayId: Int?,
    preview: SolPipSizing.PreviewGeometry,
    modifier: Modifier = Modifier,
) {
    val image = frames.dimensions
    if (!mustClearFrame && image.width > 0 && image.height > 0) {
        Image(
            painter = frames.painter(),
            contentDescription = contentDescription,
            alignment = Alignment.Center,
            contentScale = ContentScale.Fit,
            modifier = modifier,
        )
        // A loading placeholder or an older, differently oriented bitmap is not a live target.
        if (pointerDisplayId != null && ai.sol.next.bg.SlotPreviewPolicy.matches(
                image.width, image.height, preview.width, preview.height,
            )) {
            SolFittedActionPointer(pointerDisplayId, image.width, image.height,
                preview.inputWidth, preview.inputHeight, Modifier.fillMaxSize())
        }
    } else {
        Box(modifier, contentAlignment = Alignment.Center) {
            androidx.compose.material3.CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
        }
    }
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
    VirtualPhoneOverlayContent(app, topInsetPx, bottomInsetPx, backHandlingEnabled,
        onCloseVirtualDisplay, onToast, modifier)
}

@Composable
internal fun VirtualPhoneOverlayContent(
    app: SolNextApp,
    topInsetPx: Float,
    bottomInsetPx: Float,
    backHandlingEnabled: Boolean = true,
    onCloseVirtualDisplay: (() -> Unit)? = null,
    onToast: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
    chat: ChatPip? = null,
) {
    val c = pipColors()
    val context = LocalContext.current
    val overlayScope = rememberCoroutineScope()
    val slot = if (chat?.slot == null) null else chat.slot.value ?: return
    val pool = app.vscreenPool
    val active = slot != null || app.session.virtualDisplayActive.collectAsState().value
    val topApp = slot?.appPkg ?: app.session.virtualDisplayTopApp.collectAsState().value
    val requestedExpanded = chat?.expanded ?: app.session.virtualPhonePipExpanded.collectAsState().value
    val hidden = chat?.hidden ?: app.session.virtualPhonePipHidden.collectAsState().value
    val expand = chat?.expand ?: app.session::setVirtualPhoneExpanded
    val hide = chat?.hide ?: app.session::setVirtualPhoneHidden
    val turnFlags by remember(app) {
        app.session.liveTurn
            .map { t ->
                val running = t?.active == true && t.conversational != true
                val hintAttention = t?.statusHint?.let {
                    it.contains("验证") || it.contains("登录") || it.contains("确认") || it.contains("人工") || it.contains("接管")
                } == true
                running to hintAttention
            }
            .distinctUntilChanged()
    }.collectAsState(
        initial = app.session.liveTurn.value.let { t ->
            val running = t?.active == true && t.conversational != true
            val hintAttention = t?.statusHint?.let {
                it.contains("验证") || it.contains("登录") || it.contains("确认") || it.contains("人工") || it.contains("接管")
            } == true
            running to hintAttention
        },
    )
    val pendingConfirmation by app.session.pendingConfirmation.collectAsState()
    val localScreenState by app.localVirtualScreen.state.collectAsState()
    val concurrentOverlap by remember {
        SolDualMindTelemetry.global.snapshot.map { it.concurrentOverlapActive }.distinctUntilChanged()
    }.collectAsState(initial = SolDualMindTelemetry.global.snapshot.value.concurrentOverlapActive)
    val previewSource = if (slot != null) {
        remember(pool, slot.id, slot.displayId, slot.previewEpoch) { pool.pipSource(slot) } ?: return
    } else app.dualDriver.virtualPreviewSource.collectAsState().value
    if (chat != null && (!active || chat.displayId != (previewSource?.displayId
            ?: localScreenState.displayId.takeIf { localScreenState.isTrueOffscreen }))) return
    fun currentSlot() = slot?.let { expected ->
        pool.snapshot.value.slots.firstOrNull { it.matchesTarget(expected) }
    }
    val virtualAudioMuted = slot?.muted ?: app.dualDriver.virtualAudioMuted.collectAsState().value
    val audioNotice = slot?.audioNotice ?: app.dualDriver.virtualAudioNotice.collectAsState().value
    val isPausedForTakeover by app.session.paused.collectAsState()

    val reduceMotion = SolTheme.reduceMotion
    val isTaskRunning = slot?.taskActive ?: turnFlags.first
    val isHumanTakeover = slot?.humanTakeover ?: (isTaskRunning && isPausedForTakeover)
    val hasLiveDisplay = active || requestedExpanded
    val isConcurrent = concurrentOverlap || (isTaskRunning && active)
    val hasShellVd = previewSource != null
    val isTouchInteractive = slot != null || remember(previewSource, active, topApp, localScreenState.mode, localScreenState.displayId) {
        app.dualDriver.isVirtualPhoneTouchInteractive()
    }
    val canMoveToMain = slot?.appPkg?.isNotBlank() ?: remember(previewSource, active, topApp, localScreenState.mode) { app.dualDriver.canMoveVirtualPhoneToMain() }
    val isReadOnlyMirror = !isTouchInteractive && localScreenState.isReadOnlyMirror
    val attentionPending = slot == null && (pendingConfirmation != null || turnFlags.second)

    val emitToast: (String) -> Unit = remember(onToast, context) {
        onToast ?: { msg ->
            if (msg.isNotBlank()) {
                runCatching { Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
            }
        }
    }

    val autoTakeoverOnHumanTouch: () -> Unit = {
        if (isTaskRunning && !app.session.paused.value) {
            app.session.beginHumanTakeover()
            emitToast("✋ 已自动暂停 Sol 由你接管，操作完点「交回 AI」无缝续跑")
        }
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val layoutDirection = LocalLayoutDirection.current
        val areaWidth = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val areaHeight = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val hostLandscape = areaWidth > areaHeight
        val safeTop = maxOf(
            WindowInsets.statusBars.getTop(density),
            WindowInsets.displayCutout.getTop(density),
        ).toFloat()
        val navBottom = maxOf(
            WindowInsets.navigationBars.getBottom(density),
            WindowInsets.displayCutout.getBottom(density),
        ).toFloat()
        val safeLeft = maxOf(
            WindowInsets.navigationBars.getLeft(density, layoutDirection),
            WindowInsets.displayCutout.getLeft(density, layoutDirection),
        ).toFloat()
        val safeRight = maxOf(
            WindowInsets.navigationBars.getRight(density, layoutDirection),
            WindowInsets.displayCutout.getRight(density, layoutDirection),
        ).toFloat()
        val imeBottom = WindowInsets.ime.getBottom(density).toFloat()
        val imeOpen = imeBottom > 0f
        val keyboard = LocalSoftwareKeyboardController.current
        val chatStage = if (chat != null) SolPipSizing.chatStage(
            areaHeight, safeTop, navBottom, imeBottom, topInsetPx, bottomInsetPx,
            // Compact header + dock + inset/margins + 80dp of visible screen.
            with(density) { 184.dp.toPx() },
        ) else null
        val expanded = requestedExpanded && chatStage?.canExpand != false

        BackHandler(enabled = backHandlingEnabled && hasLiveDisplay && !hidden && expanded) {
            expand(false)
        }

        // A chat PiP is an observer of an existing display. It must never claim the full wall,
        // start a new display, or leave an interactive capture running when another panel opens.
        val pip = if (slot != null && previewSource != null) {
            remember(pool, slot.id, previewSource.frames) {
                PipPreview(slot.id, previewSource.displayId, previewSource.frames)
            }
        } else null
        if (pip != null) {
            DisposableEffect(pool, pip) {
                onDispose { pool.setPipPreview(pip, expanded = false, visible = false) }
            }
            LaunchedEffect(pip, expanded, hidden) {
                pool.setPipPreview(pip, expanded, !hidden)
            }
        } else if (chat != null) {
            MobileMainPreviewRequest(previewSource, expanded, hidden)
        } else {
            LaunchedEffect(previewSource, expanded, active, hidden) {
                if (active) app.dualDriver.setVirtualPhoneInteractive(expanded && !hidden)
            }
        }

        val fade = if (reduceMotion) tween<Float>(140) else tween<Float>(220)

        val topChromePx = maxOf(topInsetPx, with(density) { (if (hostLandscape) 52.dp else 58.dp).toPx() })
        val bottomChromePx = maxOf(bottomInsetPx, with(density) { (if (hostLandscape) 118.dp else 126.dp).toPx() })
        val minCollapsedStagePx = with(density) { 84.dp.toPx() }
        val minExpandedStagePx = with(density) { (ExpandedHeaderHeight + ExpandedDockHeight + 104.dp).toPx() }
        val effectiveMinStagePx = if (expanded) {
            minOf(minExpandedStagePx, (areaHeight - safeTop - maxOf(navBottom, imeBottom)).coerceAtLeast(minCollapsedStagePx))
        } else {
            minCollapsedStagePx
        }
        val imeLayout = computeImeSafePipLayout(
            areaHeight = areaHeight,
            safeTop = safeTop,
            navBottom = navBottom,
            imeBottom = imeBottom,
            topChromePx = topChromePx,
            bottomChromePx = bottomChromePx,
            minStagePx = effectiveMinStagePx,
            expanded = expanded,
        )
        val collapsedTop = chatStage?.top ?: imeLayout.collapsedTop
        val collapsedBottom = chatStage?.bottom ?: imeLayout.collapsedBottom
        val composerClearBottom = navBottom + with(density) { (if (hostLandscape) 56.dp else 76.dp).toPx() }
        val maxExpandedSafeBottom = (areaHeight - safeTop - effectiveMinStagePx).coerceAtLeast(navBottom)
        // Reclaim full landscape gaming height when host is landscape and IME is closed!
        val effectiveSafeBottom = when {
            chatStage != null -> chatStage.bottom
            expanded && hostLandscape && !imeOpen -> navBottom
            expanded && imeOpen -> maxOf(imeLayout.expandedSafeBottom, imeBottom).coerceAtMost(maxExpandedSafeBottom)
            expanded -> maxOf(imeLayout.expandedSafeBottom, composerClearBottom).coerceAtMost(maxExpandedSafeBottom)
            else -> imeLayout.expandedSafeBottom
        }
        val scrimBottomPadDp = with(density) { (chatStage?.bottom ?: imeLayout.scrimBottomClearancePx).toDp() }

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
                needsAttention = attentionPending || slot?.isSecureProtected == true ||
                    previewSource?.content?.collectAsState()?.value == SolVirtualDisplay.DisplayContentState.SECURE_CONTENT,
                reduceMotion = reduceMotion,
                modifier = Modifier.padding(end = with(density) { safeRight.toDp() } + 12.dp, bottom = bottomDp + 6.dp),
                onReopen = { hide(false) },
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
                        detectTapGestures { expand(false) }
                    },
            )
        }

        // 3. Unified Smoothly-Morphing Floating Virtual Phone PiP — stays visible above composer & keyboard even when IME is open!
        AnimatedVisibility(
            visible = hasLiveDisplay && !hidden,
            enter = fadeIn(fade),
            exit = fadeOut(fade),
        ) {
            val source = previewSource
            // Collect at the drawing site. The outer measured slot can remain unchanged
            // while a launch replaces the standby card with its first image or the app exits.
            var refreshId by remember(source?.frames) { mutableLongStateOf(0L) }
            val vdContentState = key(source?.content, refreshId) {
                source?.content?.collectAsState()?.value ?: SolVirtualDisplay.DisplayContentState.STANDBY_EMPTY
            }
            val isSecureProtected = slot?.isSecureProtected == true ||
                vdContentState == SolVirtualDisplay.DisplayContentState.SECURE_CONTENT
            val frameStatus = if (chat == null || source == null) null
                else SolPipSizing.chatFrameStatus(if (isSecureProtected)
                    SolVirtualDisplay.DisplayContentState.SECURE_CONTENT else vdContentState)
            val statusBanner = when (vdContentState) {
                SolVirtualDisplay.DisplayContentState.SECURE_CONTENT -> "受安全保护（如验证码/支付页），请移至主屏操作"
                SolVirtualDisplay.DisplayContentState.TASK_MOVED_OR_EMPTY -> "当前应用已移至主屏 · 虚拟屏待命"
                else -> null
            }
            val needsAttention = isSecureProtected || attentionPending
            val frames = rememberMobilePreviewFrames(source?.frames ?: app.localVirtualScreen.liveFrames)
            val refresh: () -> Unit = {
                if (pip != null) pool.refreshPipPreview(pip)
                else if (app.dualDriver.virtualPreviewSource.value === source) app.session.refreshVirtualPhoneFrame()
            }
            // Observe size only. A static app may not draw another frame after the launch read.
            // Direct rendering suppresses bitmaps. Leave the retry branch while it owns
            // the surface so detaching it can restart a missing preview on the same flow.
            val stalled = if (chat != null && !hidden && active && source != null && !isSecureProtected &&
                missingChatPreview(vdContentState, frames.dimensions.width > 0, source.directActive.collectAsState().value)
            ) {
                var timedOut by remember(source.frames, refreshId) { mutableStateOf(false) }
                val refreshCurrent by rememberUpdatedState(refresh)
                LaunchedEffect(source.frames, refreshId) {
                    timedOut = retryMissingChatPreview(
                        waiting = { missingChatPreview(source.content.value,
                            source.frames.value?.isRecycled == false, source.directActive.value) },
                        refresh = { refreshCurrent() },
                    )
                }
                timedOut
            } else false
            // Forget the old TextureView, its painted frame and held pointers together on source changes.
            key(source?.frames, if (source == null) localScreenState.displayId else null) {
                val gesture = remember { PipSlotGesture() }
                val refreshScope = rememberCoroutineScope()
                val touchRefresh = remember { PipTouchRefresh(refreshScope) }
                val passiveMirror = chat?.session?.mirror == true
                val takeoverHint = solTr("当前由 AI 控制，本次触控未发送。点「停止共享」后可手动接管。",
                    "AI has control. Touch not sent. Choose Stop sharing to take control.")
                val missedHint = solTr("本次触控未提交，正在刷新。请先核对当前画面。",
                    "Touch not submitted. Refreshing. Check the screen first.")
                val interruptedHint = solTr("触控已中断，未自动重试。请先核对操作结果。",
                    "Touch interrupted. Check the result before trying again.")
                FloatingVirtualPhonePip(
                    colors = c,
                    previewSource = source,
                    pointerDisplayId = when {
                        frameStatus != null || chat?.sharing == true -> null
                        !active || hidden || isReadOnlyMirror -> null
                        slot != null -> slot.displayId.takeIf { !isSecureProtected && slot.contentReady }
                        source != null -> source.displayId.takeIf {
                            vdContentState == SolVirtualDisplay.DisplayContentState.ACTIVE &&
                                app.dualDriver.virtualPreviewSource.value === source
                        }
                        localScreenState.isTrueOffscreen -> localScreenState.displayId
                        else -> null
                    },
                    frames = frames,
                    displayContentState = vdContentState,
                    chatMode = chat != null,
                    chatCorner = chat?.corner,
                    frameStatus = if (stalled) "暂无画面" else frameStatus,
                    active = active,
                    topApp = topApp,
                    specProvider = { if (slot == null) app.dualDriver.activeVirtualDisplaySpec()
                        else "${slot.frameWidth} × ${slot.frameHeight}" },
                    slotNumber = slot?.index,
                    onNextScreen = chat?.next,
                    onShare = chat?.share,
                    sharingSession = chat?.session,
                    expanded = expanded,
                    imeOpen = imeOpen,
                    isTaskRunning = isTaskRunning,
                    isHumanTakeover = isHumanTakeover,
                    isConcurrent = isConcurrent,
                    needsAttention = needsAttention,
                    isTouchInteractive = isTouchInteractive && frameStatus == null && (chat?.sharing != true || passiveMirror),
                    canMoveToMain = canMoveToMain && chat?.sharing != true,
                    hasShellVd = hasShellVd,
                    isReadOnlyMirror = isReadOnlyMirror,
                    isSecureProtected = isSecureProtected,
                    statusBanner = statusBanner,
                    reduceMotion = reduceMotion,
                    areaWidth = areaWidth,
                    areaHeight = areaHeight,
                    collapsedTop = collapsedTop,
                    collapsedBottom = collapsedBottom,
                    safeTop = chatStage?.top ?: safeTop,
                    safeBottom = effectiveSafeBottom,
                    safeLeft = safeLeft,
                    safeRight = safeRight,
                    virtualAudioMuted = virtualAudioMuted,
                    audioNotice = audioNotice,
                    onExpand = {
                        if (chatStage?.canExpand == false && !imeOpen) emitToast("缩短草稿或切换至竖屏后可展开")
                        else {
                            if (chatStage?.canExpand == false) keyboard?.hide()
                            expand(true)
                        }
                    },
                    onCollapse = { expand(false) },
                    onHide = { hide(true) },
                    onToggleMute = {
                        overlayScope.launch {
                            val (_, msg) = if (slot == null) app.dualDriver.toggleVirtualDisplayAudioMute()
                                else withContext(Dispatchers.IO) {
                                    if (currentSlot() != null) pool.toggleSlotAudioMute(slot.id, slot)
                                    else false to "虚拟屏已变化"
                                }
                            emitToast(msg)
                        }
                    },
                    onBack = {
                        if (slot != null) {
                            val ok = currentSlot() != null && (slot.humanTakeover || !slot.taskActive ||
                                pool.setHumanTakeover(slot.id, true, slot).first)
                            if (!ok || !pool.controlSlot(slot.id, "back")) emitToast("虚拟屏已变化，请确认后再操作")
                        } else if (isTouchInteractive) {
                            autoTakeoverOnHumanTouch()
                            app.session.backVirtualPhone()
                        } else {
                            emitToast("免ADB只读镜像不支持跨屏返回，请连接无线调试")
                        }
                    },
                    onToggleHumanTakeover = {
                        if (slot != null) {
                            emitToast(pool.setHumanTakeover(slot.id, !slot.humanTakeover, slot).second)
                        } else if (isHumanTakeover) {
                            app.session.handBackFromHumanTakeover()
                            emitToast("▶ 已交回 Sol，基于最新画面无缝续跑")
                        } else if (isTaskRunning) {
                            app.session.beginHumanTakeover()
                            emitToast("✋ 已接管虚拟屏，Sol 已暂停")
                        }
                    },
                    onRefreshFrame = { refreshId++; refresh() },
                    onTestLaunch = {
                        if (slot == null) app.session.testVirtualDisplay(source) { msg ->
                            refreshId++
                            emitToast(msg)
                        } else if (currentSlot() != null && !slot.taskActive) overlayScope.launch {
                            val result = withContext(Dispatchers.IO) { pool.launchAppOnSlot(slot.id, "系统设置", slot) }
                            // Kick only the original display's subscription, never relaunch the app.
                            if (result.first) refreshId++
                            emitToast(result.second)
                        }
                    },
                    onBringToFront = {
                        if (slot != null) {
                            if (currentSlot() != null && pool.controlSlot(slot.id, "to_main")) expand(false)
                            else emitToast("当前虚拟屏无法移至主屏")
                        } else if (!canMoveToMain) {
                            emitToast("当前虚拟屏暂无可移至主屏的独立应用")
                        } else {
                            overlayScope.launch(Dispatchers.IO) {
                                val moved = app.dualDriver.bringVirtualPhoneToFront()
                                withContext(Dispatchers.Main) {
                                    if (moved) {
                                        expand(false)
                                    } else {
                                        emitToast("当前虚拟屏暂无可移至主屏的独立应用")
                                    }
                                }
                            }
                        }
                    },
                    onCloseDisplay = {
                        if (slot != null) {
                            if (isTaskRunning) {
                                val (ok, message) = pool.stopSlotTask(slot.id, slot)
                                if (!ok) emitToast(message)
                            } else if (!pool.closeSlot(slot.id, slot)) emitToast("虚拟屏已变化，请确认后再关闭")
                        } else if (isTaskRunning) {
                            app.session.stopCurrent()
                        } else if (onCloseVirtualDisplay != null) {
                            onCloseVirtualDisplay()
                        } else {
                            app.session.closeVirtualDisplay()
                        }
                    },
                    onTapNorm = { x, y ->
                        if (slot == null && isTouchInteractive) {
                            autoTakeoverOnHumanTouch()
                            app.session.tapVirtualPhone(x, y)
                        }
                    },
                    onLongPressNorm = { x, y, ms ->
                        if (slot == null && isTouchInteractive) {
                            autoTakeoverOnHumanTouch()
                            app.session.longPressVirtualPhone(x, y, ms)
                        }
                    },
                    onSwipeNorm = { x1, y1, x2, y2, ms ->
                        if (slot == null && isTouchInteractive) {
                            autoTakeoverOnHumanTouch()
                            app.session.swipeVirtualPhone(x1, y1, x2, y2, ms)
                        }
                    },
                    onDragNorm = { x1, y1, x2, y2, holdMs, moveMs ->
                        if (slot == null && isTouchInteractive) {
                            autoTakeoverOnHumanTouch()
                            app.session.dragVirtualPhone(x1, y1, x2, y2, holdMs, moveMs, settleMs = 120L)
                        }
                    },
                    onLiveTouchFrame = { down, x, y ->
                        if (slot == null && isTouchInteractive && hasShellVd && app.dualDriver.virtualPreviewSource.value === source) {
                            if (down) autoTakeoverOnHumanTouch()
                            app.dualDriver.commitVirtualPhoneLiveTouch(down, x, y)
                        }
                    },
                    onMultiTouchFrame = { ids, xFracs, yFracs, states, count ->
                        if (slot != null) {
                            val current = pool.snapshot.value.slots.find { it.id == slot.id }
                            val held = gesture.canCancel(current)
                            val result = gesture.offer(slot, current, chat?.session, app.computerUseShare.state.value, states,
                                submit = { pool.commitSlotMultiTouch(slot.id, ids, xFracs, yFracs, states, count, it) },
                                stopMirror = { app.computerUseShare.stop(it) },
                            )
                            when (result) {
                                PipSlotGesture.Result.REJECTED, PipSlotGesture.Result.INTERRUPTED -> {
                                    val interrupted = result == PipSlotGesture.Result.INTERRUPTED
                                    if (held && current != null) pool.releaseSlotLiveTouch(slot.id, current)
                                    emitToast(if (interrupted) interruptedHint else missedHint)
                                    refresh()
                                }
                                PipSlotGesture.Result.QUEUED -> if (states.all { it == SOL_MULTI_TOUCH_UP }) {
                                    val direct = source?.directActive?.value == true
                                    touchRefresh.released({ frames.revision(direct) }) {
                                        if (source?.content?.value == SolVirtualDisplay.DisplayContentState.ACTIVE &&
                                            current != null && pool.snapshot.value.slots.any { it.isSamePipGesture(current) }) refresh()
                                    }
                                }
                                PipSlotGesture.Result.DROPPED -> Unit
                            }
                        } else if (isTouchInteractive && hasShellVd && app.dualDriver.virtualPreviewSource.value === source) {
                            if (count > 0) autoTakeoverOnHumanTouch()
                            app.dualDriver.commitVirtualPhoneMultiTouch(ids, xFracs, yFracs, states, count)
                        }
                    },
                    onReleaseLiveTouch = {
                        if (slot != null) {
                            val current = pool.snapshot.value.slots.find { it.id == slot.id }
                            if (current != null && gesture.canCancel(current)) pool.releaseSlotLiveTouch(slot.id, current)
                            gesture.clear()
                        } else app.dualDriver.releaseVirtualPhoneLiveTouch()
                    },
                    onReadOnlyTapNotice = {
                        emitToast(if (chat?.sharing == true) takeoverHint
                            else "当前为免ADB只读镜像，连接无线调试后可直接触控后台虚拟屏")
                    },
                    onAttachDirectSurface = { surf, w, h ->
                        if (slot != null) currentSlot() != null &&
                            pool.attachSlotDirectSurface(slot.id, surf, w, h, slot.displayId)
                        else source != null && app.dualDriver.virtualPreviewSource.value === source &&
                            app.session.attachVirtualDirectSurface(surf, w, h)
                    },
                    onResizeDirectSurface = { surface, w, h ->
                        if (slot != null) pool.resizeSlotDirectSurface(slot.id, w, h, surface)
                        else app.dualDriver.resizeVirtualDirectSurface(w, h, surface)
                    },
                    onDetachDirectSurface = { surf, releaseAfterDetach, onReleased ->
                        if (slot != null) pool.detachSlotDirectSurface(slot.id, surf, releaseAfterDetach, onReleased)
                        else app.session.detachVirtualDirectSurface(
                            surface = surf,
                            releaseSurfaceAfterDetach = releaseAfterDetach,
                            onReleased = onReleased,
                        )
                    },
                )
            }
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

// Collect telemetry only where the numbers are visible. Keep the slot controls,
// composer's bounds and preview surface out of the 250 ms statistics update.
@Composable
private fun PipHeaderStatus(
    session: MobileComputerUseShare.State?, label: String?, color: Color, modifier: Modifier,
) {
    val text = label ?: if (session != null) key(session) {
        val mode = if (session.liveReactions) solTr("已共享至 CLI", "Shared with CLI")
            else session.engine.collectAsState().value
        val feed = session.feed
        val rate = feed?.rate?.collectAsState()?.value
        val cadence = when (rate?.pace) {
            null, Pace.STARTING -> null
            Pace.WAITING -> solTr("等待新帧", "Waiting for frames")
            Pace.LOW_INPUT -> solTr("低频更新", "Low input") + " ${rate.fps} fps"
            Pace.CAPTURE_SLOW -> solTr("采集慢", "Capture slow") + " ${rate.fps} fps"
            Pace.THERMAL -> solTr("温控", "Thermal") + " ${rate.fps} fps"
            Pace.LIVE -> {
                val submitted = feed.submittedFps.collectAsState().value
                if (submitted != null && submitted > 0) solTr("GPU 提交", "GPU submissions") + " $submitted fps"
                else {
                    val video = feed.videoFps.collectAsState().value
                    if (video != null && video > 0) "H.264 · $video fps" else "${rate.fps} fps"
                }
            }
        }
        listOfNotNull(mode.takeIf { it.isNotBlank() }, cadence).joinToString(" · ")
            .ifBlank { solTr("共享中", "Sharing") }
    } else solTr("共享中", "Sharing")
    Text(text = text, style = SolType.Micro.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
        color = color, maxLines = 1, modifier = modifier)
}

@Composable
private fun FloatingVirtualPhonePip(
    colors: PipColors,
    previewSource: SolDualDisplayDriver.PreviewSource?,
    pointerDisplayId: Int?,
    frames: MobilePreviewFrames,
    displayContentState: SolVirtualDisplay.DisplayContentState,
    chatMode: Boolean,
    chatCorner: androidx.compose.runtime.MutableState<SolPipPhysics.Corner>?,
    frameStatus: String?,
    active: Boolean,
    topApp: String,
    specProvider: () -> String,
    slotNumber: Int?,
    onNextScreen: (() -> Unit)?,
    onShare: (() -> Unit)?,
    sharingSession: MobileComputerUseShare.State?,
    expanded: Boolean,
    imeOpen: Boolean,
    isTaskRunning: Boolean,
    isHumanTakeover: Boolean,
    isConcurrent: Boolean,
    needsAttention: Boolean,
    isTouchInteractive: Boolean,
    canMoveToMain: Boolean,
    hasShellVd: Boolean,
    isReadOnlyMirror: Boolean,
    isSecureProtected: Boolean,
    statusBanner: String?,
    reduceMotion: Boolean,
    areaWidth: Float,
    areaHeight: Float,
    collapsedTop: Float,
    collapsedBottom: Float,
    safeTop: Float,
    safeBottom: Float,
    safeLeft: Float,
    safeRight: Float,
    virtualAudioMuted: Boolean,
    audioNotice: String,
    onExpand: () -> Unit,
    onCollapse: () -> Unit,
    onHide: () -> Unit,
    onToggleMute: () -> Unit,
    onBack: () -> Unit,
    onToggleHumanTakeover: () -> Unit,
    onRefreshFrame: () -> Unit,
    onTestLaunch: () -> Unit,
    onBringToFront: () -> Unit,
    onCloseDisplay: () -> Unit,
    onTapNorm: (Float, Float) -> Unit,
    onLongPressNorm: (Float, Float, Long) -> Unit,
    onSwipeNorm: (Float, Float, Float, Float, Long) -> Unit,
    onDragNorm: (Float, Float, Float, Float, Long, Long) -> Unit,
    onLiveTouchFrame: (Boolean, Float, Float) -> Unit,
    onMultiTouchFrame: (IntArray, FloatArray, FloatArray, IntArray, Int) -> Unit,
    onReleaseLiveTouch: () -> Unit,
    onReadOnlyTapNotice: () -> Unit,
    onAttachDirectSurface: ((Surface, Int, Int) -> Boolean)? = null,
    onResizeDirectSurface: ((Surface, Int, Int) -> Unit)? = null,
    onDetachDirectSurface: ((Surface?, Boolean, (() -> Unit)?) -> Unit)? = null,
) {
    val density = LocalDensity.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val sharing = sharingSession != null
    val mustClearFrame = !active || isSecureProtected ||
        (chatMode && displayContentState == SolVirtualDisplay.DisplayContentState.AWAITING_FIRST_FRAME) ||
        (previewSource != null && displayContentState == SolVirtualDisplay.DisplayContentState.STANDBY_EMPTY) ||
        displayContentState == SolVirtualDisplay.DisplayContentState.TASK_MOVED_OR_EMPTY ||
        displayContentState == SolVirtualDisplay.DisplayContentState.SECURE_CONTENT

    // CPU preview generation stops when the GPU tee owns the display. Observe viewport
    // changes independently of bitmap publication, including rotations of square displays.
    val viewport = previewSource?.viewport?.collectAsState()?.value
    val directAvailable = previewSource?.directAvailable?.collectAsState()?.value == true
    val directActive = previewSource?.directActive?.collectAsState()?.value == true && expanded
    val frameGeom = frames.dimensions
    val preview = SolPipSizing.previewGeometry(
        frameGeom.width, frameGeom.height, viewport, directActive, mustClearFrame,
    )
    val frameW = preview?.width ?: 0
    val frameH = preview?.height ?: 0
    val hasFrameImage = preview != null
    val aligned = viewport == null || preview == null || ai.sol.next.bg.SlotPreviewPolicy.matches(
        preview.width, preview.height, viewport.logicalWidth, viewport.logicalHeight,
    )
    val frameLabel = when {
        frameStatus != null -> frameStatus
        chatMode && hasShellVd && !hasFrameImage -> "加载中"
        chatMode && !aligned -> "旋转中"
        else -> null
    }
    val transient = frameLabel != null && !isSecureProtected &&
        displayContentState != SolVirtualDisplay.DisplayContentState.TASK_MOVED_OR_EMPTY &&
        displayContentState != SolVirtualDisplay.DisplayContentState.STANDBY_EMPTY

    val screenAspect = remember(areaWidth, areaHeight) { mainScreenAspect(context) }
    val hostLandscape = areaWidth > areaHeight
    val frameKind = remember(frameW, frameH) { SolPipSizing.classifyFrame(frameW, frameH) }
    // Lay out the card during the first read. Geometry alone must never
    // qualify as a presented frame, unlock touch, or reveal protected content.
    val pendingViewport = viewport?.takeIf {
        chatMode && hasShellVd && !hasFrameImage && !isSecureProtected &&
            it.logicalWidth > 0 && it.logicalHeight > 0
    }
    val aspect = remember(frameW, frameH, hasFrameImage, expanded, hostLandscape, screenAspect, pendingViewport) {
        if (hasFrameImage) {
            SolPipSizing.frameAspect(frameW, frameH, screenAspect)
        } else if (pendingViewport != null) {
            SolPipSizing.frameAspect(pendingViewport.logicalWidth, pendingViewport.logicalHeight, screenAspect)
        } else if (expanded) {
            if (hostLandscape) 0.85f else 1.35f
        } else {
            screenAspect.coerceIn(1.45f, 2.15f)
        }
    }
    val specBadge = remember(active, frameW, frameH, viewport) { specProvider() }

    var expandedScale by rememberSaveable { mutableStateOf(1f) }
    var resizingCorner by remember { mutableStateOf(false) }
    var scaleBadgeText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(scaleBadgeText) {
        if (scaleBadgeText != null) {
            delay(1_200L)
            scaleBadgeText = null
        }
    }

    // Compute target size & bounds directly from discrete target state (eliminates double-cascaded tween lag!).
    val (restTop, restBottom) = SolPipPhysics.restingInsets(
        collapsedTop = collapsedTop,
        collapsedBottom = collapsedBottom,
        safeTop = safeTop,
        safeBottom = safeBottom,
        collapsedShare = if (expanded) 0f else 1f,
    )

    val compactChrome = hostLandscape ||
        ((imeOpen || chatMode) && (areaHeight - restTop - restBottom) < with(density) { 320.dp.toPx() })
    val headerHeightDp = if (compactChrome) 36.dp else ExpandedHeaderHeight
    val dockHeightDp = if (compactChrome) 36.dp else ExpandedDockHeight
    val targetInsetDp = if (expanded) 6.dp else 3.5.dp
    val chromeExtraHeightDp = if (expanded) headerHeightDp + dockHeightDp else 0.dp
    val cardMarginPx = with(density) {
        (if (expanded && frameKind == SolPipSizing.FrameKind.Landscape) 6.dp else 10.dp).toPx()
    }
    val availW = (areaWidth - safeLeft - safeRight - 2f * cardMarginPx).coerceAtLeast(1f)
    val availH = (areaHeight - restTop - restBottom - 2f * cardMarginPx).coerceAtLeast(1f)
    val baseDp = when (frameKind) {
        SolPipSizing.FrameKind.Landscape -> when {
            expanded -> if (hostLandscape) 480.dp else 344.dp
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
    val baseWidthPx = with(density) { baseDp.toPx() }
    val insetTotalPx = with(density) { (targetInsetDp * 2).toPx() }
    val chromeExtraPx = with(density) { chromeExtraHeightDp.toPx() }
    val effectiveMaxScale = remember(baseWidthPx, aspect, availW, availH, insetTotalPx, chromeExtraPx, expanded) {
        if (!expanded) {
            1f
        } else {
            SolPipSizing.computeEffectiveMaxScale(
                baseWidthPx = baseWidthPx,
                aspect = aspect,
                availableWidth = availW,
                availableHeight = availH,
                inset = insetTotalPx,
                chromeHeight = chromeExtraPx,
            )
        }
    }
    LaunchedEffect(expanded, effectiveMaxScale, frameKind, areaWidth, areaHeight) {
        if (expanded && expandedScale > effectiveMaxScale + 0.005f) {
            expandedScale = effectiveMaxScale
        }
    }
    val effectiveMaxScaleNow by rememberUpdatedState(effectiveMaxScale)
    val baseWidthPxNow by rememberUpdatedState(baseWidthPx)

    val target = run {
        val activeScale = if (expanded) expandedScale.coerceIn(SolPipSizing.MIN_SCALE, effectiveMaxScale) else 1f
        val minExpandedDp = when {
            imeOpen -> 212.dp
            activeScale < 0.95f -> 188.dp
            else -> 212.dp
        }
        val minWidthPx = when {
            expanded -> with(density) { minExpandedDp.toPx() }.coerceAtMost(availW)
            chatMode -> with(density) { 48.dp.toPx() }.coerceAtMost(availW)
            else -> 0f
        }
        val requestedPx = baseWidthPx * activeScale
        val windowSize = SolPipSizing.computeWindowSize(
            requestedWidth = requestedPx,
            aspect = aspect,
            availableWidth = availW,
            availableHeight = availH,
            inset = insetTotalPx,
            chromeHeight = chromeExtraPx,
            minWidth = minWidthPx,
        )
        with(density) { windowSize.width.toDp() to windowSize.height.toDp() }
    }

    // Direct rendering waits for the final size. Preserve all three synchronized
    // size tracks and never attach a thumbnail-sized surface to a static screen.
    val sizeDuration = if (chatMode && expanded && hasShellVd) ChatExpandDurationMs else PipMorphDurationMs
    val sizeSpec = if (reduceMotion || resizingCorner) snap<Dp>() else tween(sizeDuration, easing = PipMorphEase)
    val animatedWidth by animateDpAsState(target.first, sizeSpec, label = "sol-pip-w")
    val animatedHeight by animateDpAsState(target.second, sizeSpec, label = "sol-pip-h")
    // A shrinking WebView or a rotating host can overtake a running morph.
    val w = if (chatMode) animatedWidth.coerceAtMost(with(density) { availW.toDp() }) else animatedWidth
    val h = if (chatMode) animatedHeight.coerceAtMost(with(density) { availH.toDp() }) else animatedHeight
    val insetDp by animateDpAsState(targetInsetDp, sizeSpec, label = "sol-pip-inset")
    // On re-expansion the header and dock are already present while the card is still
    // thumbnail-sized. A static app may never post another frame to replace that tiny buffer.
    val textureRequested = expanded && hasShellVd && hasFrameImage && !mustClearFrame && onAttachDirectSurface != null
    var textureMounted by remember(textureRequested) { mutableStateOf(false) }
    val allowTexture = SolPipSizing.admitDirectPreview(
        textureRequested, textureMounted, w, h, insetDp, target.first, target.second, targetInsetDp,
    )
    LaunchedEffect(allowTexture) {
        if (allowTexture) textureMounted = true
    }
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
        margin = cardMarginPx,
        top = restTop,
        bottom = restBottom,
        left = safeLeft,
        right = safeRight,
    )
    val currentBounds by rememberUpdatedState(bounds)
    val visibleBounds = if (chatMode) bounds.copy(
        pipWidth = with(density) { w.toPx() }, pipHeight = with(density) { h.toPx() },
    ) else bounds
    val motionOff by rememberUpdatedState(reduceMotion)
    val expandedNow by rememberUpdatedState(expanded)
    val expandAction by rememberUpdatedState(onExpand)

    // Default resting anchor is strictly BottomEnd (73px above composer/mode bar); only changes on explicit user drag!
    val cornerState: androidx.compose.runtime.MutableState<SolPipPhysics.Corner> =
        chatCorner ?: rememberSaveable { mutableStateOf(SolPipPhysics.DEFAULT_CORNER) }
    // Keep rapidly-changing drag/spring/position states UNREAD in composition (read ONLY in Layout Modifier.offset { ... }!)
    val freeState = remember { mutableStateOf<Offset?>(null) }
    val expandedManualPosState = remember { mutableStateOf<Offset?>(null) }
    var settleJob by remember { mutableStateOf<Job?>(null) }

    val restingTargetPos = run {
        val (cx, cy) = if (expanded) bounds.centeredPosition() else bounds.position(cornerState.value)
        Offset(cx, cy)
    }
    val posX = remember { Animatable(restingTargetPos.x) }
    val posY = remember { Animatable(restingTargetPos.y) }

    fun readCurrentVisualPos(): Offset {
        val b = currentBounds
        val f = freeState.value
        if (f != null) {
            val (cx, cy) = b.clamp(f.x, f.y)
            return Offset(cx, cy)
        }
        if (expandedNow) {
            val manual = expandedManualPosState.value
            if (manual != null) {
                val (cx, cy) = b.clamp(manual.x, manual.y)
                return Offset(cx, cy)
            }
        }
        return Offset(posX.value, posY.value)
    }

    // Reset to non-intrusive BottomEnd default anchor whenever a virtual display session closes and reopens fresh!
    LaunchedEffect(active) {
        if (!active) {
            settleJob?.cancel()
            settleJob = null
            freeState.value = null
            expandedManualPosState.value = null
            cornerState.value = SolPipPhysics.DEFAULT_CORNER
        }
    }

    // Keep expandedManualPos smoothly clamped whenever zoom (+/−/pinch), orientation, or safe insets change!
    LaunchedEffect(expanded, expandedScale, targetWPx, targetHPx, restTop, restBottom) {
        if (expanded) {
            expandedManualPosState.value = expandedManualPosState.value?.let { pos ->
                val (cx, cy) = currentBounds.clamp(pos.x, pos.y)
                Offset(cx, cy)
            }
        }
    }

    // Reset any stale free/spring or manual pixel offset when host screen rotates or virtual app flips orientation!
    LaunchedEffect(areaWidth, areaHeight, frameKind) {
        settleJob?.cancel()
        settleJob = null
        freeState.value = null
        expandedManualPosState.value = expandedManualPosState.value?.let { pos ->
            val (cx, cy) = currentBounds.clamp(pos.x, pos.y)
            Offset(cx, cy)
        }
    }

    // Layout-phase position animator (0 recompositions/sec during expand/collapse morphs, drags, and springs!)
    LaunchedEffect(expanded, restingTargetPos, reduceMotion, resizingCorner) {
        if (!expanded) {
            resizingCorner = false
            scaleBadgeText = null
            val prevManual = expandedManualPosState.value
            if (prevManual != null) {
                val (mx, my) = currentBounds.clamp(prevManual.x, prevManual.y)
                posX.snapTo(mx)
                posY.snapTo(my)
                expandedManualPosState.value = null
            }
        } else {
            val prevFree = freeState.value
            if (prevFree != null) {
                settleJob?.cancel()
                settleJob = null
                val (fx, fy) = currentBounds.clamp(prevFree.x, prevFree.y)
                posX.snapTo(fx)
                posY.snapTo(fy)
                freeState.value = null
            }
        }
        if (freeState.value != null) return@LaunchedEffect
        if (expanded && expandedManualPosState.value != null) return@LaunchedEffect
        if (reduceMotion || resizingCorner) {
            posX.snapTo(restingTargetPos.x)
            posY.snapTo(restingTargetPos.y)
        } else {
            val spec = tween<Float>(sizeDuration, easing = PipMorphEase)
            launch { posX.animateTo(restingTargetPos.x, spec) }
            launch { posY.animateTo(restingTargetPos.y, spec) }
        }
    }

    fun springTo(targetCorner: SolPipPhysics.Corner, start: Offset, vx: Float, vy: Float) {
        settleJob?.cancel()
        cornerState.value = targetCorner
        if (motionOff) {
            val (tx, ty) = currentBounds.position(targetCorner)
            scope.launch {
                posX.snapTo(tx)
                posY.snapTo(ty)
                freeState.value = null
            }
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
                freeState.value = Offset(mx.position, my.position)
                if (spring.settled(mx, tx) && spring.settled(my, ty)) break
            }
            val (finalTx, finalTy) = currentBounds.position(targetCorner)
            posX.snapTo(finalTx)
            posY.snapTo(finalTy)
            freeState.value = null
        }
    }

    val outer = RoundedCornerShape(outerCornerDp)
    val inner = RoundedCornerShape(if (expanded) SolRadius.Chip else 11.dp)

    // Keep infinite transition as State<Float>? and read strictly in graphicsLayer (0 recompositions/sec!).
    // Only run the continuous breathing pulse when user attention is actively needed.
    val breathState: State<Float>? = if (needsAttention && !reduceMotion) {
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

    Box(
        Modifier.offset {
            val b = visibleBounds
            val f = freeState.value
            val manual = if (expandedNow) expandedManualPosState.value else null
            val (ox, oy) = when {
                f != null -> b.clamp(f.x, f.y)
                manual != null -> b.clamp(manual.x, manual.y)
                chatMode -> b.clamp(posX.value, posY.value)
                else -> posX.value to posY.value
            }
            IntOffset(ox.roundToInt(), oy.roundToInt())
        },
    ) {
        if (needsAttention) {
            Box(
                Modifier
                    .offset((-4).dp, (-4).dp)
                    .size(w + 8.dp, h + 8.dp)
                    .graphicsLayer { alpha = breathState?.value ?: 1f }
                    .background(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                colors.warnSolid.copy(alpha = 0.34f),
                                colors.warnSolid.copy(alpha = 0.14f),
                                Color.Transparent,
                            ),
                        ),
                        shape = outer,
                    )
                    .border(1.5.dp, colors.warnSolid.copy(alpha = 0.48f), outer),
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
                        // CRITICAL GAME INVARIANT: NO outer 2-finger pinch hijacker!
                        // Simultaneous 2-to-5 finger joystick + skill/pinch touches pass straight to PipLiveFrameViewport
                        // with ZERO ACTION_CANCEL; resizing uses the dedicated bottom-right corner handle & pinned −/+/↺ bar!
                        Modifier
                    } else {
                        // Collapsed PiP: unified single-finger drag (with velocity 4-corner spring snap) + tap-to-expand.
                        Modifier.pointerInput(tapTolerancePx) {
                            val tracker = VelocityTracker()
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val (ox, oy) = freeState.value?.let { currentBounds.clamp(it.x, it.y) }
                                    ?: currentBounds.position(cornerState.value)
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
                                        freeState.value = Offset(nx, ny)
                                        tracker.addPosition(change.uptimeMillis, origin + down.position + total)
                                    }
                                }
                                if (dragging) {
                                    val v = tracker.calculateVelocity()
                                    val start = freeState.value ?: readCurrentVisualPos()
                                    val targetCorner = SolPipPhysics.snapCorner(start.x, start.y, v.x, v.y, currentBounds)
                                    springTo(targetCorner, start, v.x, v.y)
                                } else if (liftedCleanly && !multiTouch && !expandedNow) {
                                    settleJob?.cancel()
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
                            .height(headerHeightDp)
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    val (ox, oy) = (expandedManualPosState.value ?: readCurrentVisualPos()).let {
                                        currentBounds.clamp(it.x, it.y)
                                    }
                                    val origin = Offset(ox, oy)
                                    var total = Offset.Zero
                                    var dragging = false
                                    while (true) {
                                        val ev = awaitPointerEvent()
                                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!ch.pressed) break
                                        total += ch.positionChange()
                                        if (!dragging && total.getDistance() > viewConfiguration.touchSlop) {
                                            dragging = true
                                            settleJob?.cancel()
                                            freeState.value = null
                                        }
                                        if (dragging) {
                                            ch.consume()
                                            val (cx, cy) = currentBounds.clamp(origin.x + total.x, origin.y + total.y)
                                            expandedManualPosState.value = Offset(cx, cy)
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
                                .background(if (frameLabel != null) colors.ink2 else if (isTaskRunning) colors.accent else colors.live, CircleShape),
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = slotNumber?.let { "虚拟屏 $it" } ?: "虚拟屏",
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
                        PipHeaderStatus(
                            session = sharingSession,
                            label = when {
                                isSecureProtected -> "安全保护"
                                frameLabel != null -> frameLabel
                                isReadOnlyMirror -> "只读镜像"
                                sharing -> null
                                isHumanTakeover -> if (isTaskRunning) "已暂停" else "手动"
                                isTaskRunning -> "执行中"
                                else -> "实时"
                            },
                            color = when {
                                isSecureProtected || isReadOnlyMirror || isHumanTakeover || frameLabel != null -> colors.warn
                                isTaskRunning -> colors.accent
                                else -> colors.live
                            },
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .background(
                                    when {
                                        isSecureProtected || isReadOnlyMirror || isHumanTakeover || frameLabel != null -> colors.warnSolid.copy(alpha = 0.16f)
                                        isTaskRunning -> colors.accentSoft
                                        else -> colors.liveSoft
                                    },
                                )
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
                    // Zero-copy 120Hz EGL GPU Tee direct preview when expanded on a live Shell VirtualDisplay
                    // (falls back seamlessly to the 60 FPS ImageReader leaf surface whenever attach returns false!).
                    when {
                        isSecureProtected -> {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(if (expanded) 8.dp else 4.dp),
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            ) {
                                Text(
                                    text = if (expanded) "🔒 受安全保护（验证码/支付页）" else "🔒 安全保护",
                                    style = SolType.Micro.copy(fontWeight = FontWeight.SemiBold),
                                    color = colors.warn,
                                    textAlign = TextAlign.Center,
                                    maxLines = 2,
                                )
                                if (expanded) {
                                    Text(
                                        text = ai.sol.next.i18n.SolLabels.show("系统禁止虚拟屏录制敏感窗口，请移至主屏继续操作"),
                                        style = SolType.Micro.copy(fontSize = 10.5.sp, lineHeight = 14.sp),
                                        color = colors.ink2,
                                        textAlign = TextAlign.Center,
                                        maxLines = 2,
                                    )
                                    if (canMoveToMain) {
                                        SolButton(
                                            text = "移至主屏操作",
                                            onClick = onBringToFront,
                                            kind = SolButtonKind.Secondary,
                                            size = SolButtonSize.Small,
                                        )
                                    }
                                }
                            }
                        }
                        preview != null -> {
                            PipLiveFrameViewport(
                                colors = colors,
                                frames = frames,
                                preview = preview,
                                pointerDisplayId = pointerDisplayId?.takeIf { aligned },
                                directActive = directActive,
                                mustClearFrame = mustClearFrame,
                                expanded = expanded,
                                isTouchInteractive = isTouchInteractive && frameLabel == null,
                                sharing = sharing,
                                videoFeed = sharingSession?.feed,
                                hasShellVd = hasShellVd,
                                isReadOnlyMirror = isReadOnlyMirror,
                                useDirectGpuSurface = allowTexture && (!ai.sol.next.BuildConfig.SOL_CODEX_MOBILE || directAvailable),
                                innerShape = inner,
                                onTapNorm = onTapNorm,
                                onLongPressNorm = onLongPressNorm,
                                onSwipeNorm = onSwipeNorm,
                                onDragNorm = onDragNorm,
                                onLiveTouchFrame = onLiveTouchFrame,
                                onMultiTouchFrame = onMultiTouchFrame,
                                onReleaseLiveTouch = onReleaseLiveTouch,
                                onReadOnlyTapNotice = onReadOnlyTapNotice,
                                onAttachDirectSurface = onAttachDirectSurface,
                                onResizeDirectSurface = onResizeDirectSurface,
                                onDetachDirectSurface = onDetachDirectSurface,
                            )
                        }
                        transient -> Unit
                        else -> {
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
                                    text = when {
                                        isReadOnlyMirror && expanded -> "只读镜像待命中"
                                        isReadOnlyMirror -> "只读镜像"
                                        statusBanner != null && expanded -> statusBanner
                                        frameLabel != null -> frameLabel
                                        expanded -> "独立虚拟屏已就绪"
                                        else -> "虚拟屏就绪"
                                    },
                                    style = SolType.Micro.copy(fontWeight = FontWeight.SemiBold),
                                    color = colors.ink,
                                    textAlign = TextAlign.Center,
                                    maxLines = 2,
                                )
                                if (expanded) {
                                    Text(
                                        text = if (isReadOnlyMirror) {
                                            "切至目标应用后自动采集画面（防镜中镜） · 连接无线调试可解锁直接触控"
                                        } else {
                                            "下达任务后将在此独立运行，不打扰主屏"
                                        },
                                        style = SolType.Micro.copy(fontSize = 10.5.sp, lineHeight = 14.sp),
                                        color = colors.ink2,
                                        textAlign = TextAlign.Center,
                                        maxLines = 2,
                                    )
                                    if (!isReadOnlyMirror && (slotNumber == null || !isTaskRunning)) {
                                        SolButton(
                                            text = "打开系统设置预览",
                                            onClick = onTestLaunch,
                                            kind = SolButtonKind.Secondary,
                                            size = SolButtonSize.Small,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Keep an existing texture mounted during short capture interruptions.
                    // The opaque themed cover prevents stale pixels and input leaking through.
                    if (transient) {
                        Box(Modifier.fillMaxSize().background(colors.glass.copy(alpha = 1f))
                            .then(if (expanded) Modifier.pointerInput(Unit) { detectTapGestures {} } else Modifier),
                            contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(frameLabel.orEmpty(), style = SolType.Micro, color = colors.ink,
                                    textAlign = TextAlign.Center, maxLines = 2)
                                if (expanded && frameStatus == "暂无画面") {
                                    SolButton(text = "重试预览", onClick = onRefreshFrame,
                                        kind = SolButtonKind.Secondary, size = SolButtonSize.Small)
                                }
                            }
                        }
                    }
                    // Transient scale feedback pill during + / − / pinch resize
                    if (expanded && scaleBadgeText != null) {
                        Text(
                            text = scaleBadgeText!!,
                            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                            color = Color.White,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 8.dp)
                                .clip(SolShapes.Pill)
                                .background(Color(0xCC111827))
                                .padding(horizontal = 10.dp, vertical = 3.dp),
                        )
                    }

                    // Collapsed-only high-contrast top status pill + bottom tap affordance (touch-transparent)
                    if (!expanded && frameLabel == null) {
                        val compactLandscape = h < 82.dp
                        if (isTaskRunning || sharing) {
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
                                    text = if (sharing) solTr("共享中", "Sharing")
                                        else if (slotNumber == null) friendlyVirtualAppName(topApp).take(4) else "屏 $slotNumber · " + friendlyVirtualAppName(topApp).take(4),
                                    style = SolType.Micro.copy(fontSize = 9.sp, lineHeight = 11.sp, fontWeight = FontWeight.SemiBold),
                                    color = colors.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("点此展开"),
                            style = SolType.Micro.copy(fontSize = 9.sp, lineHeight = 11.sp, fontWeight = FontWeight.SemiBold),
                            color = colors.ink,
                            maxLines = 1,
                            modifier = Modifier
                                .align(if (compactLandscape) Alignment.BottomEnd else Alignment.BottomCenter)
                                .padding(
                                    end = if (compactLandscape) 4.dp else 0.dp,
                                    bottom = if (compactLandscape) 3.dp else 4.dp,
                                )
                                .pipShadow(colors, SolShapes.Pill, elevation = 3.dp)
                                .background(colors.glass.copy(alpha = 0.94f), SolShapes.Pill)
                                .border(0.85.dp, colors.glassEdge, SolShapes.Pill)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }

                // Controls stay outside the live surface, including during human takeover.
                if (expanded) {
                    val handoff = isTaskRunning || isHumanTakeover
                    val controls = SolPipSizing.controls(w.value, handoff, density.fontScale)
                    var menu by remember(previewSource, slotNumber, handoff) { mutableStateOf(false) }
                    val muteLabel = when {
                        virtualAudioMuted -> "解除静音"
                        audioNotice == "failed" -> "重试静音"
                        audioNotice == "shared" -> "共享声音"
                        audioNotice == "protected" -> "手机优先"
                        else -> "静音"
                    }
                    val smaller: () -> Unit = {
                        val maxNow = effectiveMaxScale
                        val next = SolPipSizing.scale((expandedScale.coerceAtMost(maxNow)) / 1.18f)
                        expandedScale = next
                        scaleBadgeText = if (next <= SolPipSizing.MIN_SCALE + 0.01f) {
                            "已达最小 ${(next * 100f).roundToInt()}%"
                        } else {
                            "${(next * 100f).roundToInt()}%"
                        }
                    }
                    val larger: () -> Unit = {
                        val maxNow = effectiveMaxScale
                        if (expandedScale >= maxNow - 0.015f) {
                            expandedScale = maxNow
                            scaleBadgeText = "已达最大 ${(maxNow * 100f).roundToInt()}%"
                        } else {
                            val next = SolPipSizing.scale(expandedScale * 1.18f).coerceAtMost(maxNow)
                            expandedScale = next
                            scaleBadgeText = if (next >= maxNow - 0.015f) {
                                "已达最大 ${(next * 100f).roundToInt()}%"
                            } else {
                                "${(next * 100f).roundToInt()}%"
                            }
                        }
                    }
                    val resetSize: () -> Unit = {
                        val resetScale = 1f.coerceAtMost(effectiveMaxScale)
                        expandedScale = resetScale
                        val prevManual = expandedManualPosState.value
                        if (prevManual != null) {
                            scope.launch {
                                val (mx, my) = currentBounds.clamp(prevManual.x, prevManual.y)
                                posX.snapTo(mx)
                                posY.snapTo(my)
                                expandedManualPosState.value = null
                                val (cx, cy) = currentBounds.centeredPosition()
                                if (motionOff) {
                                    posX.snapTo(cx)
                                    posY.snapTo(cy)
                                } else {
                                    val spec = tween<Float>(PipMorphDurationMs, easing = PipMorphEase)
                                    launch { posX.animateTo(cx, spec) }
                                    launch { posY.animateTo(cy, spec) }
                                }
                            }
                        }
                        scaleBadgeText = "${(resetScale * 100f).roundToInt()}%"
                    }
                    Row(
                        Modifier.fillMaxWidth().height(dockHeightDp)
                            .padding(start = 1.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (isTouchInteractive && !sharing) PipIconButton(colors, SolIcons.Back, "返回", "sol-pip-back", onBack)
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            if (sharing && onShare != null) {
                                PipActionChip(colors, SolIcons.Spark, solTr("停止共享", "Stop sharing"), "sol-pip-chat-share-active", onShare, highlighted = true)
                            } else if (handoff) {
                                PipActionChip(
                                    colors, if (isHumanTakeover) SolIcons.Spark else SolIcons.Phone,
                                    if (isHumanTakeover) "交回 AI" else "接管", "sol-pip-takeover",
                                    onToggleHumanTakeover, highlighted = isHumanTakeover,
                                )
                            } else if (onNextScreen != null) {
                                PipActionChip(colors, SolIcons.Phone, "切屏", "sol-pip-switch", onNextScreen)
                            }
                        }
                        if (controls.showRefresh) PipIconButton(colors, SolIcons.Refresh, "刷新", "sol-pip-refresh", onRefreshFrame)
                        if (controls.showZoom) {
                            PipResizeButton(colors, "−", "缩小", "sol-pip-smaller", onClick = smaller)
                            PipResizeButton(colors, "+", "放大", "sol-pip-larger", onClick = larger)
                            PipResizeButton(colors, "↺", "重置大小", "sol-pip-reset", onClick = resetSize)
                        }
                        Box {
                            PipIconButton(colors, SolIcons.Menu, "更多操作", "sol-pip-menu", { menu = true })
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = colors.glass) {
                                @Composable
                                fun item(label: String, tag: String, run: () -> Unit, destructive: Boolean = false) {
                                    DropdownMenuItem(
                                        text = { Text(label, color = if (destructive) colors.bad else colors.ink) },
                                        modifier = Modifier.testTag(tag),
                                        onClick = { menu = false; run() },
                                    )
                                }
                                if (handoff && onNextScreen != null) item("切换虚拟屏", "sol-pip-switch", onNextScreen)
                                if (onShare != null) item(
                                    if (sharing) solTr("停止向聊天共享", "Stop sharing with chat")
                                    else solTr("共享至当前聊天", "Share with current chat"),
                                    "sol-pip-chat-share", onShare,
                                )
                                if (!controls.showRefresh) item("刷新画面", "sol-pip-refresh", onRefreshFrame)
                                if (!controls.showZoom) {
                                    item("缩小", "sol-pip-smaller", smaller)
                                    item("放大", "sol-pip-larger", larger)
                                    item("重置大小", "sol-pip-reset", resetSize)
                                }
                                if (hasShellVd) item(muteLabel, "sol-pip-mute", onToggleMute)
                                if (canMoveToMain) item("切到主屏", "sol-pip-popout", onBringToFront)
                                item(if (sharing) solTr("停止共享并隐藏", "Stop sharing and hide") else "隐藏预览", "sol-pip-hide", onHide)
                                if (!sharing && (slotNumber == null || !isTaskRunning)) {
                                    item(if (isTaskRunning) "停止任务" else "关闭虚拟屏", "sol-pip-close-display", onCloseDisplay, true)
                                }
                            }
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

        // Dedicated Bottom-Right Corner Resize Handle when Expanded (replaces conflicting 2-finger pinch!)
        if (expanded) {
            val expandedScaleNow by rememberUpdatedState(expandedScale)
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .offset(x = 5.dp, y = 5.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(colors.glass.copy(alpha = 0.92f))
                    .border(0.9.dp, colors.glassEdge, CircleShape)
                    .testTag("sol-pip-corner-resize")
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            down.consume()
                            val startScale = expandedScaleNow.coerceIn(SolPipSizing.MIN_SCALE, effectiveMaxScaleNow)
                            val startBaseW = baseWidthPxNow.coerceAtLeast(120f)
                            var accumDeltaX = 0f
                            var accumDeltaY = 0f
                            resizingCorner = true
                            try {
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!ch.pressed) break
                                    val d = ch.positionChange()
                                    accumDeltaX += d.x
                                    accumDeltaY += d.y
                                    ch.consume()
                                    // Project diagonal drag onto width scale smoothly
                                    val diagDeltaPx = accumDeltaX * 0.72f + accumDeltaY * 0.45f
                                    val rawNext = startScale + (diagDeltaPx / startBaseW)
                                    val maxNow = effectiveMaxScaleNow
                                    val next = SolPipSizing.scale(rawNext).coerceAtMost(maxNow)
                                    if (kotlin.math.abs(next - expandedScaleNow) >= 0.004f) {
                                        expandedScale = next
                                    }
                                    scaleBadgeText = if (next >= maxNow - 0.015f) {
                                        "已达最大 ${(next * 100f).roundToInt()}%"
                                    } else if (next <= SolPipSizing.MIN_SCALE + 0.01f) {
                                        "已达最小 ${(next * 100f).roundToInt()}%"
                                    } else {
                                        "${(next * 100f).roundToInt()}%"
                                    }
                                }
                            } finally {
                                resizingCorner = false
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.size(10.dp)) {
                    val stroke = 1.4.dp.toPx()
                    val ink = colors.ink2
                    drawLine(
                        color = ink,
                        start = Offset(size.width * 0.18f, size.height * 0.88f),
                        end = Offset(size.width * 0.88f, size.height * 0.18f),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                    drawLine(
                        color = ink,
                        start = Offset(size.width * 0.52f, size.height * 0.88f),
                        end = Offset(size.width * 0.88f, size.height * 0.52f),
                        strokeWidth = stroke,
                        cap = StrokeCap.Round,
                    )
                }
            }
        }

        // Top-right 1-tap × hide button when collapsed (never collides with TopStart pill or screen margin)
        if (!expanded) {
            val closeLabel = if (sharing) solTr("停止共享并隐藏", "Stop sharing and hide") else "隐藏悬浮画面"
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 2.dp, y = (-2).dp)
                    .size(30.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClickLabel = closeLabel, onClick = onHide)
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
                    Icon(SolIcons.Close, closeLabel, Modifier.size(11.dp), tint = colors.ink)
                }
            }
        }
    }
}

/**
 * Viewport that maps 1:1 sub-pixel touches strictly inside the exact fitted `fitW x fitH` frame box
 * (zero letterbox coordinate skew). [PipLiveFrameSurface] shares the geometry observer.
 */
@Composable
private fun PipLiveFrameViewport(
    colors: PipColors,
    frames: MobilePreviewFrames,
    preview: SolPipSizing.PreviewGeometry,
    pointerDisplayId: Int?,
    directActive: Boolean,
    mustClearFrame: Boolean,
    expanded: Boolean,
    isTouchInteractive: Boolean,
    sharing: Boolean,
    videoFeed: ai.sol.next.bg.SharedFrameStream?,
    hasShellVd: Boolean,
    isReadOnlyMirror: Boolean,
    useDirectGpuSurface: Boolean,
    innerShape: Shape,
    onTapNorm: (Float, Float) -> Unit,
    onLongPressNorm: (Float, Float, Long) -> Unit,
    onSwipeNorm: (Float, Float, Float, Float, Long) -> Unit,
    onDragNorm: (Float, Float, Float, Float, Long, Long) -> Unit,
    onLiveTouchFrame: (Boolean, Float, Float) -> Unit,
    onMultiTouchFrame: (IntArray, FloatArray, FloatArray, IntArray, Int) -> Unit,
    onReleaseLiveTouch: () -> Unit,
    onReadOnlyTapNotice: () -> Unit,
    onAttachDirectSurface: ((Surface, Int, Int) -> Boolean)? = null,
    onResizeDirectSurface: ((Surface, Int, Int) -> Unit)? = null,
    onDetachDirectSurface: ((Surface?, Boolean, (() -> Unit)?) -> Unit)? = null,
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val personalTouch = ai.sol.next.os.rememberPersonalTouchCoordinates(LocalContext.current.applicationContext as? SolNextApp)
    if (mustClearFrame) return

    var touchFeedback by remember { mutableStateOf<TouchFeedback?>(null) }
    val multiTouchFeedback = remember { SolMultiTouchFeedbackState() }
    var gpuDirectReady by remember(useDirectGpuSurface) { mutableStateOf(false) }
    var paintedSurface by remember { mutableStateOf<Surface?>(null) }
    var directSurfaceRef by remember { mutableStateOf<Surface?>(null) }

    val interactiveNow by rememberUpdatedState(isTouchInteractive)
    val hasShellVdNow by rememberUpdatedState(hasShellVd)
    val tapNormAction by rememberUpdatedState(onTapNorm)
    val longPressNormAction by rememberUpdatedState(onLongPressNorm)
    val swipeNormAction by rememberUpdatedState(onSwipeNorm)
    val dragNormAction by rememberUpdatedState(onDragNorm)
    val liveTouchFrameAction by rememberUpdatedState(onLiveTouchFrame)
    val multiTouchFrameAction by rememberUpdatedState(onMultiTouchFrame)
    val releaseLiveTouchAction by rememberUpdatedState(onReleaseLiveTouch)
    val readOnlyNoticeAction by rememberUpdatedState(onReadOnlyTapNotice)
    val attachAction by rememberUpdatedState(onAttachDirectSurface)
    val directVisible = useDirectGpuSurface && SolPipSizing.directFrameVisible(
        directActive, directSurfaceRef, paintedSurface,
    )
    var sawDirectFrame by remember { mutableStateOf(false) }
    LaunchedEffect(directActive) {
        // A static scene may deliver exactly one TextureView update, just before the EGL
        // success signal reaches Compose. Clear only on loss, never on initial attachment.
        if (sawDirectFrame && !directActive) paintedSurface = null
        sawDirectFrame = directActive
    }
    val resizeAction by rememberUpdatedState(onResizeDirectSurface)
    val detachAction by rememberUpdatedState(onDetachDirectSurface)
    val minMovePx by rememberUpdatedState(with(density) { 10.dp.toPx() })

    DisposableEffect(expanded, isTouchInteractive, hasShellVd, preview) {
        onDispose {
            multiTouchFeedback.clearAll()
            releaseLiveTouchAction()
        }
    }

    DisposableEffect(useDirectGpuSurface) {
        onDispose {
            val prev = directSurfaceRef
            directSurfaceRef = null
            gpuDirectReady = false
            paintedSurface = null
            if (prev != null) {
                // Detach EGL preview surface only (releaseSurfaceAfterDetach = false);
                // TextureView.onSurfaceTextureDestroyed owns the single Surface.release() + deferred st.release().
                detachAction?.invoke(prev, false, null)
            }
        }
    }

    LaunchedEffect(expanded, preview) {
        touchFeedback = null
        multiTouchFeedback.clearAll()
    }

    LaunchedEffect(touchFeedback?.id) {
        if (touchFeedback != null) {
            delay(360L)
            touchFeedback = null
        }
    }

    val effectiveW = preview.width
    val effectiveH = preview.height
    val useNativeMultiTouch = expanded && isTouchInteractive && hasShellVd

    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val (fitW, fitH) = SolPipSizing.fittedFrameSize(effectiveW, effectiveH, maxWidth, maxHeight)
        Box(
            Modifier
                .size(fitW, fitH)
                .clip(innerShape)
                .testTag("sol-pip-frame")
                .onGloballyPositioned { personalTouch.layout = it }
                .then(
                    when {
                        // A control lease requires an explicit stop. A passive mirror owns no
                        // input and can yield on the original DOWN without replaying it.
                        expanded && sharing && !useNativeMultiTouch -> Modifier.pointerInput(Unit) {
                            detectTapGestures { readOnlyNoticeAction() }
                        }
                        useNativeMultiTouch -> {
                            // Forward each native pointer sample, including simultaneous fingers.
                            Modifier.pointerInput(expanded, isTouchInteractive, hasShellVd, preview, personalTouch.key) {
                                runUniversalLiveMultiTouch(
                                    coroutineScope = scope,
                                    imageWidth = { preview.inputWidth },
                                    imageHeight = { preview.inputHeight },
                                    feedbackState = multiTouchFeedback,
                                    onCommitMultiTouch = { ids, xs, ys, states, count ->
                                        multiTouchFrameAction(ids, xs, ys, states, count)
                                    },
                                    onReleaseAll = { releaseLiveTouchAction() },
                                    correctDown = personalTouch::correctDown,
                                )
                            }
                        }
                        expanded -> {
                            // Fallback for read-only mirror / non-Shell virtual display mode
                            Modifier.pointerInput(expanded, isTouchInteractive, hasShellVd, preview, personalTouch.key) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    val startPos = personalTouch.correctDown(down.position)
                                    val personalShift = startPos - down.position
                                    val downTime = SystemClock.uptimeMillis()
                                    var endPos = startPos
                                    var firstMovedAt = -1L
                                    var multiTouch = currentEvent.changes.size > 1
                                    var liftedCleanly = false
                                    var streamingLiveTouch = false
                                    var releasedLiveStream = false
                                    var lastStreamSentAt = 0L
                                    val moveSlopPx = maxOf(viewConfiguration.touchSlop, minMovePx)
                                    if (!multiTouch) {
                                        down.consume()
                                    }
                                    try {
                                        while (true) {
                                            val ev = awaitPointerEvent()
                                            if (ev.changes.size > 1 || ev.changes.count { it.pressed } >= 2) {
                                                multiTouch = true
                                            }
                                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                            endPos = ch.position + personalShift
                                            val nowMs = SystemClock.uptimeMillis()
                                            val distNow = hypot((endPos.x - startPos.x).toDouble(), (endPos.y - startPos.y).toDouble())
                                            if (firstMovedAt < 0L && distNow >= moveSlopPx) {
                                                firstMovedAt = nowMs
                                            }
                                            if (!multiTouch) ch.consume()
                                            if (!multiTouch && ch.pressed && interactiveNow && hasShellVdNow) {
                                                val heldMs = nowMs - downTime
                                                val bw = size.width.toFloat()
                                                val bh = size.height.toFloat()
                                                if (!streamingLiveTouch && firstMovedAt > 0L && heldMs >= 180L) {
                                                    val normStart = SolPipSizing.normalizeTouch(startPos.x, startPos.y, bw, bh)
                                                    val normCur = SolPipSizing.normalizeTouch(endPos.x, endPos.y, bw, bh)
                                                    if (normStart != null && normCur != null) {
                                                        streamingLiveTouch = true
                                                        liveTouchFrameAction(true, normStart.first, normStart.second)
                                                        liveTouchFrameAction(true, normCur.first, normCur.second)
                                                        lastStreamSentAt = nowMs
                                                        touchFeedback = TouchFeedback(
                                                            Offset(startPos.x.coerceIn(0f, bw), startPos.y.coerceIn(0f, bh)),
                                                            Offset(endPos.x.coerceIn(0f, bw), endPos.y.coerceIn(0f, bh)),
                                                            TouchFeedbackKind.DRAG,
                                                            SystemClock.elapsedRealtimeNanos(),
                                                        )
                                                    }
                                                } else if (streamingLiveTouch && (nowMs - lastStreamSentAt) >= 16L) {
                                                    val normCur = SolPipSizing.normalizeTouch(endPos.x, endPos.y, bw, bh)
                                                    if (normCur != null) {
                                                        liveTouchFrameAction(true, normCur.first, normCur.second)
                                                        lastStreamSentAt = nowMs
                                                        touchFeedback = TouchFeedback(
                                                            Offset(startPos.x.coerceIn(0f, bw), startPos.y.coerceIn(0f, bh)),
                                                            Offset(endPos.x.coerceIn(0f, bw), endPos.y.coerceIn(0f, bh)),
                                                            TouchFeedbackKind.DRAG,
                                                            SystemClock.elapsedRealtimeNanos(),
                                                        )
                                                    }
                                                }
                                            }
                                            if (multiTouch && streamingLiveTouch) {
                                                releaseLiveTouchAction()
                                                releasedLiveStream = true
                                                streamingLiveTouch = false
                                            }
                                            if (!ch.pressed) {
                                                liftedCleanly = ev.type == PointerEventType.Release
                                                if (streamingLiveTouch) {
                                                    val bw = size.width.toFloat()
                                                    val bh = size.height.toFloat()
                                                    val normCur = SolPipSizing.normalizeTouch(endPos.x, endPos.y, bw, bh)
                                                    if (liftedCleanly && normCur != null) {
                                                        liveTouchFrameAction(false, normCur.first, normCur.second)
                                                    } else {
                                                        releaseLiveTouchAction()
                                                    }
                                                    releasedLiveStream = true
                                                }
                                                break
                                            }
                                        }
                                    } finally {
                                        if (streamingLiveTouch && !releasedLiveStream) {
                                            releaseLiveTouchAction()
                                        }
                                    }
                                    if (streamingLiveTouch || releasedLiveStream) return@awaitEachGesture
                                    if (multiTouch || !liftedCleanly) return@awaitEachGesture
                                    if (!interactiveNow) {
                                        // Read-only mirror mode: NEVER inject gestures onto Display 0!
                                        val dist = hypot((endPos.x - startPos.x).toDouble(), (endPos.y - startPos.y).toDouble())
                                        if (dist < maxOf(viewConfiguration.touchSlop, minMovePx).toDouble()) {
                                            readOnlyNoticeAction()
                                        }
                                        return@awaitEachGesture
                                    }
                                    val bw = size.width.toFloat()
                                    val bh = size.height.toFloat()
                                    val iw = preview.inputWidth.coerceAtLeast(1).toFloat()
                                    val ih = preview.inputHeight.coerceAtLeast(1).toFloat()
                                    val normStart = SolPipSizing.mapViewportTouchToFraction(
                                        x = startPos.x,
                                        y = startPos.y,
                                        contentW = iw,
                                        contentH = ih,
                                        containerW = bw,
                                        containerH = bh,
                                        requireInside = true,
                                    ) ?: return@awaitEachGesture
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
                                        val (x2, y2) = SolPipSizing.mapViewportTouchToFraction(
                                            x = endPos.x,
                                            y = endPos.y,
                                            contentW = iw,
                                            contentH = ih,
                                            containerW = bw,
                                            containerH = bh,
                                            requireInside = false,
                                        ) ?: return@awaitEachGesture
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
                        }
                        else -> Modifier
                    },
                ),
        ) {
            // Keep the texture mounted behind the opaque CPU layer while waiting for its first
            // frame. Hiding or removing the texture here can prevent Android from drawing it.
            if (useDirectGpuSurface) {
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            isOpaque = false
                            val view = this
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                private var ownedSurface: Surface? = null
                                private var ownedSurfaceReleased: AtomicBoolean = AtomicBoolean(false)
                                private val mainHandler = Handler(Looper.getMainLooper())

                                private fun attachTextureSurface(st: SurfaceTexture, width: Int, height: Int) {
                                    if (width <= 0 || height <= 0) return
                                    if (st.isReleased) return
                                    st.setDefaultBufferSize(width, height)
                                    paintedSurface = null
                                    val old = ownedSurface
                                    val oldReleased = ownedSurfaceReleased
                                    if (old != null) {
                                        ownedSurface = null
                                        if (directSurfaceRef === old) directSurfaceRef = null
                                        detachAction?.invoke(old, oldReleased.compareAndSet(false, true), null)
                                    }
                                    val surf = runCatching { Surface(st) }.getOrNull() ?: run {
                                        gpuDirectReady = false
                                        paintedSurface = null
                                        return
                                    }
                                    val releaseGuard = AtomicBoolean(false)
                                    val attached = attachAction?.invoke(surf, width, height) == true
                                    if (attached) {
                                        ownedSurface = surf
                                        ownedSurfaceReleased = releaseGuard
                                        directSurfaceRef = surf
                                        gpuDirectReady = true
                                    } else {
                                        if (releaseGuard.compareAndSet(false, true)) {
                                            runCatching { surf.release() }
                                        }
                                        ownedSurface = null
                                        if (directSurfaceRef === surf) directSurfaceRef = null
                                        gpuDirectReady = false
                                        paintedSurface = null
                                    }
                                }

                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                    if (width <= 0 || height <= 0) return
                                    attachTextureSurface(st, width, height)
                                }

                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                                    if (width <= 0 || height <= 0 || st.isReleased) return
                                    if (ownedSurface == null) {
                                        attachTextureSurface(st, width, height)
                                    } else if (gpuDirectReady) {
                                        val surface = ownedSurface ?: return
                                        if (surface !== directSurfaceRef || !surface.isValid) return
                                        st.setDefaultBufferSize(width, height)
                                        resizeAction?.invoke(surface, width, height)
                                        // EGL may still report the previous buffer dimensions until one swap.
                                        // Repaint a static scene once more after the last layout change.
                                        view.postOnAnimation {
                                            if (surface === ownedSurface && surface === directSurfaceRef && surface.isValid &&
                                                view.isAttachedToWindow && view.surfaceTexture === st &&
                                                view.width == width && view.height == height) {
                                                resizeAction?.invoke(surface, width, height)
                                            }
                                        }
                                    }
                                }

                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                    val prev = ownedSurface
                                    val prevReleased = ownedSurfaceReleased
                                    ownedSurface = null
                                    if (prev != null && directSurfaceRef === prev) {
                                        directSurfaceRef = null
                                        gpuDirectReady = false
                                        paintedSurface = null
                                    }
                                    if (prev == null) return true
                                    val shouldReleaseSurface = prevReleased.compareAndSet(false, true)
                                    val detach = detachAction
                                    if (detach != null) {
                                        val stReleased = AtomicBoolean(false)
                                        // Return false so Android does not release SurfaceTexture before glThread detaches EGLSurface,
                                        // then defer st.release() onto Main thread (+32ms) so it NEVER runs on glThread!
                                        detach.invoke(prev, shouldReleaseSurface) {
                                            mainHandler.postDelayed(
                                                {
                                                    if (stReleased.compareAndSet(false, true)) {
                                                        runCatching { st.release() }
                                                    }
                                                },
                                                32L,
                                            )
                                        }
                                        return false
                                    }
                                    if (shouldReleaseSurface) {
                                        runCatching { prev.release() }
                                    }
                                    return true
                                }

                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                                    val surface = ownedSurface ?: return
                                    if (surface === directSurfaceRef && gpuDirectReady &&
                                        surface.isValid) {
                                        frames.directPainted()
                                        if (paintedSurface !== surface) paintedSurface = surface
                                    }
                                }
                            }
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            val stream = videoFeed?.takeIf {
                !expanded && sharing && !mustClearFrame && hasShellVd &&
                    preview.rotation == Surface.ROTATION_0 && !isReadOnlyMirror
            }
            var playingVideo by remember(stream) { mutableStateOf(false) }
            if (stream != null) {
                key(stream) {
                    AndroidView(
                        factory = { ctx -> SharedVideoView(ctx, stream) { playingVideo = it } },
                        modifier = Modifier.fillMaxSize(),
                        onReset = null,
                        onRelease = { view -> view.dispose() },
                    )
                }
            }
            if (!directVisible && !playingVideo) {
                PipLiveFrameSurface(
                    frames = frames,
                    mustClearFrame = mustClearFrame,
                    contentDescription = ai.sol.next.i18n.SolLabels.show("后台虚拟手机实时画面"),
                    pointerDisplayId = pointerDisplayId?.takeUnless { directActive },
                    preview = preview,
                    modifier = Modifier.fillMaxSize().background(colors.well.copy(alpha = 1f)),
                )
            } else if (pointerDisplayId != null) {
                key(paintedSurface, preview.rotation) {
                    SolFittedActionPointer(pointerDisplayId, preview.width, preview.height,
                        preview.inputWidth, preview.inputHeight, Modifier.fillMaxSize())
                }
            }
            if (pointerDisplayId != null && !mustClearFrame) {
                ai.sol.next.bg.SkydiveHudOverlay(
                    displayId = pointerDisplayId,
                    contentWidth = preview.width,
                    contentHeight = preview.height,
                    inputWidth = preview.inputWidth,
                    inputHeight = preview.inputHeight,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // 3. Honest Read-Only Mirror Indicator in expanded no-ADB mode
            if (expanded && !isTouchInteractive && !sharing) {
                Text(
                    text = if (isReadOnlyMirror) "只读镜像 · 不可触控" else "只读预览 · 连接无线调试可触控",
                    style = SolType.Micro.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 8.dp)
                        .clip(SolShapes.Pill)
                        .background(Color(0xC0111827))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }

            // 4. Crisp Electric-Cyan (#00E5FF) 0ms multi-pointer visual touch feedback overlay
            if (useNativeMultiTouch) {
                SolCyanTouchFeedbackCanvas(
                    state = multiTouchFeedback,
                    modifier = Modifier.fillMaxSize(),
                )
            }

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
    highlighted: Boolean = false,
) {
    val bg = when {
        destructive -> colors.badSoft
        highlighted -> colors.accentSoft
        else -> colors.chipBg
    }
    val edge = when {
        destructive -> colors.bad.copy(alpha = 0.38f)
        highlighted -> colors.accent.copy(alpha = 0.55f)
        else -> colors.chipEdge
    }
    val fg = when {
        destructive -> colors.bad
        highlighted -> colors.accent
        else -> colors.ink
    }
    Row(
        modifier = Modifier
            .height(29.dp)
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
            .size(30.dp)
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
    sizeDp: Dp = 28.dp,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(sizeDp)
            .background(colors.chipBg, CircleShape)
            .border(0.75.dp, colors.chipEdge, CircleShape)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClickLabel = label, onClick = onClick)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Text(mark, style = SolType.Hint.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = colors.ink)
    }
}

internal fun friendlyVirtualAppName(pkg: String): String {
    val clean = pkg.trim()
    if (clean.isBlank()) return "后台虚拟手机"
    return when {
        clean.contains("settings") -> "系统设置"
        clean.contains("calculator") -> "计算器"
        clean.contains("gbits") || clean.contains("leiting") || clean.contains("wendao") -> "问道"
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

// =================================================================================================
// Shared 0ms 5-Finger 120Hz Live Multi-Touch Engine + Electric-Cyan Visual Feedback Canvas
// Used by both Expanded Floating PiP (PipLiveFrameViewport) and Multi-Screen Focus Mode.
// =================================================================================================

internal const val SOL_MULTI_TOUCH_DOWN = 0
internal const val SOL_MULTI_TOUCH_MOVE = 1
internal const val SOL_MULTI_TOUCH_UP = 2
internal const val SOL_MULTI_TOUCH_CANCEL = 3
internal const val SOL_MAX_LIVE_POINTERS = 5

internal class SolMultiTouchFeedbackState {
    internal class ActiveFinger(
        val slotId: Int,
        var pos: Offset,
        val trail: ArrayDeque<Offset> = ArrayDeque(16),
    )

    internal data class LiftRipple(
        val pos: Offset,
        val startedAtMs: Long,
    )

    internal val activeFingers = LinkedHashMap<Int, ActiveFinger>(SOL_MAX_LIVE_POINTERS)
    internal val ripples = ArrayList<LiftRipple>(12)
    var revision by mutableLongStateOf(0L)
        private set
    var hasActiveRipples by mutableStateOf(false)
        private set

    fun onFingerDown(slotId: Int, pos: Offset) {
        val finger = ActiveFinger(slotId = slotId, pos = pos)
        finger.trail.addLast(pos)
        activeFingers[slotId] = finger
        revision++
    }

    fun onFingerMove(slotId: Int, pos: Offset) {
        val finger = activeFingers[slotId] ?: run {
            onFingerDown(slotId, pos)
            return
        }
        // A MOVE batch also carries stationary fingers. This is visual state only.
        if (finger.pos == pos) return
        finger.pos = pos
        val last = finger.trail.lastOrNull()
        if (last == null || hypot((pos.x - last.x).toDouble(), (pos.y - last.y).toDouble()) >= 4.0) {
            if (finger.trail.size >= 14) finger.trail.removeFirst()
            finger.trail.addLast(pos)
        }
        revision++
    }

    fun onFingerUp(slotId: Int, pos: Offset) {
        activeFingers.remove(slotId)
        if (ripples.size >= 12) ripples.removeAt(0)
        ripples.add(LiftRipple(pos = pos, startedAtMs = SystemClock.uptimeMillis()))
        hasActiveRipples = true
        revision++
    }

    fun pruneExpiredRipples(nowMs: Long) {
        if (ripples.isEmpty()) {
            hasActiveRipples = false
            return
        }
        ripples.removeAll { (nowMs - it.startedAtMs) >= 240L }
        hasActiveRipples = ripples.isNotEmpty()
        revision++
    }

    fun clearAll() {
        activeFingers.clear()
        ripples.clear()
        hasActiveRipples = false
        revision++
    }
}

@Composable
internal fun SolCyanTouchFeedbackCanvas(
    state: SolMultiTouchFeedbackState,
    modifier: Modifier = Modifier,
) {
    // Runs ONLY while lift ripples are fading out (~240ms), 0% idle CPU when untouched!
    LaunchedEffect(state.hasActiveRipples) {
        while (state.hasActiveRipples && isActive) {
            withFrameNanos {
                state.pruneExpiredRipples(SystemClock.uptimeMillis())
            }
        }
    }

    val electricCyan = Color(0xFF00E5FF)
    val deepCyanHalo = Color(0x73003B46)
    val reusablePath = remember { Path() }
    val density = LocalDensity.current
    val halo = remember(density) { Stroke(width = with(density) { 3.2.dp.toPx() }) }
    val ring = remember(density) { Stroke(width = with(density) { 2.5.dp.toPx() }) }
    val core = remember(density) { Stroke(width = with(density) { 1.4.dp.toPx() }) }
    val trail = remember(density) {
        Stroke(width = with(density) { 4.dp.toPx() }, cap = StrokeCap.Round, join = StrokeJoin.Round)
    }

    // Keep moving fingers and fading ripples in their own display list. Don't redraw
    // the frame underneath for each sample, or the trails for each incoming frame.
    Canvas(modifier = modifier.graphicsLayer()) {
        // Subscribe strictly the Canvas draw phase to state.revision (zero parent recomposition!)
        state.revision
        if (state.activeFingers.isEmpty() && state.ripples.isEmpty()) return@Canvas
        val nowMs = SystemClock.uptimeMillis()

        val haloRadius = 21.dp.toPx()
        val ringRadius = 18.dp.toPx()
        val coreRadius = 3.8.dp.toPx()

        for (finger in state.activeFingers.values) {
            if (finger.trail.size >= 2) {
                reusablePath.reset()
                var first = true
                for (pt in finger.trail) {
                    val cx = pt.x.coerceIn(0f, size.width)
                    val cy = pt.y.coerceIn(0f, size.height)
                    if (first) {
                        reusablePath.moveTo(cx, cy)
                        first = false
                    } else {
                        reusablePath.lineTo(cx, cy)
                    }
                }
                drawPath(
                    path = reusablePath,
                    color = electricCyan.copy(alpha = 0.56f),
                    style = trail,
                )
            }
            val center = Offset(
                finger.pos.x.coerceIn(0f, size.width),
                finger.pos.y.coerceIn(0f, size.height),
            )
            // Outer contrast halo (crisp over both bright snow maps and dark UI)
            drawCircle(
                color = deepCyanHalo,
                radius = haloRadius,
                center = center,
                style = halo,
            )
            // Soft electric-cyan fill
            drawCircle(
                color = electricCyan.copy(alpha = 0.18f),
                radius = ringRadius,
                center = center,
            )
            // Primary electric-cyan ring
            drawCircle(
                color = electricCyan,
                radius = ringRadius,
                center = center,
                style = ring,
            )
            // Pinpoint white center crosshair dot
            drawCircle(
                color = Color.White,
                radius = coreRadius,
                center = center,
            )
            drawCircle(
                color = electricCyan,
                radius = coreRadius,
                center = center,
                style = core,
            )
        }

        for (ripple in state.ripples) {
            val progress = ((nowMs - ripple.startedAtMs).toFloat() / 240f).coerceIn(0f, 1f)
            if (progress >= 1f) continue
            val center = Offset(
                ripple.pos.x.coerceIn(0f, size.width),
                ripple.pos.y.coerceIn(0f, size.height),
            )
            val radius = (15.dp + 24.dp * progress).toPx()
            val alpha = (1f - progress) * 0.85f
            drawCircle(
                color = electricCyan.copy(alpha = alpha),
                radius = radius,
                center = center,
                style = Stroke(width = (2.4.dp * (1f - progress * 0.5f)).toPx()),
            )
        }
    }
}

/**
 * 0ms-DOWN, 120Hz-MOVE, up-to-5-finger simultaneous touch streamer for games & apps.
 * - DOWN outside the fitted content rect (e.g., letterbox bars) is ignored (`requireInside = true`).
 * - MOVE/UP for an active finger clamps smoothly to edges (`requireInside = false`) so held joysticks never snap off!
 * - Motionless held fingers emit 150ms keepalive snapshots so game joysticks never time out.
 */
internal suspend fun PointerInputScope.runUniversalLiveMultiTouch(
    coroutineScope: CoroutineScope,
    imageWidth: () -> Int,
    imageHeight: () -> Int,
    feedbackState: SolMultiTouchFeedbackState,
    onCommitMultiTouch: (IntArray, FloatArray, FloatArray, IntArray, Int) -> Unit,
    onReleaseAll: () -> Unit,
    correctDown: (Offset) -> Offset = { it },
) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        val trackedSlots = LinkedHashMap<Long, Int>(SOL_MAX_LIVE_POINTERS)
        val personalOffsets = ai.sol.next.os.PersonalFingerOffsets()
        val touchFilter = ai.sol.next.os.OneEuroTouchFilter(density = this.density)
        val activeNormX = HashMap<Long, Float>(SOL_MAX_LIVE_POINTERS)
        val activeNormY = HashMap<Long, Float>(SOL_MAX_LIVE_POINTERS)
        val releaseIds = IntArray(SOL_MAX_LIVE_POINTERS)
        val releaseXs = FloatArray(SOL_MAX_LIVE_POINTERS)
        val releaseYs = FloatArray(SOL_MAX_LIVE_POINTERS)
        val releaseStates = IntArray(SOL_MAX_LIVE_POINTERS)
        var lastSentMs = 0L

        fun allocateSlot(): Int {
            for (slot in 0 until SOL_MAX_LIVE_POINTERS) {
                if (!trackedSlots.containsValue(slot)) return slot
            }
            return -1
        }

        fun dispatchFrame(
            newlyDownKeys: Set<Long>,
            releaseCount: Int,
            nowMs: Long,
        ) {
            val activeCount = trackedSlots.size
            val total = activeCount + releaseCount
            if (total <= 0) return
            val ids = IntArray(total)
            val xs = FloatArray(total)
            val ys = FloatArray(total)
            val states = IntArray(total)
            var idx = 0
            for ((key, slot) in trackedSlots) {
                ids[idx] = slot
                xs[idx] = activeNormX[key] ?: 0.5f
                ys[idx] = activeNormY[key] ?: 0.5f
                states[idx] = if (newlyDownKeys.contains(key)) SOL_MULTI_TOUCH_DOWN else SOL_MULTI_TOUCH_MOVE
                idx++
            }
            for (r in 0 until releaseCount) {
                ids[idx] = releaseIds[r]
                xs[idx] = releaseXs[r]
                ys[idx] = releaseYs[r]
                states[idx] = releaseStates[r]
                idx++
            }
            lastSentMs = nowMs
            onCommitMultiTouch(ids, xs, ys, states, total)
        }

        fun processChanges(
            changes: List<androidx.compose.ui.input.pointer.PointerInputChange>,
            eventType: PointerEventType,
        ) {
            val containerW = size.width.toFloat()
            val containerH = size.height.toFloat()
            val contentW = imageWidth().coerceAtLeast(1).toFloat()
            val contentH = imageHeight().coerceAtLeast(1).toFloat()
            var topologyChanged = false
            var releaseCount = 0
            val seenKeys = HashSet<Long>(changes.size * 2)
            val newlyDownKeys = HashSet<Long>(SOL_MAX_LIVE_POINTERS)

            for (ch in changes) {
                val key = ch.id.value
                seenKeys.add(key)
                val rawPosition = personalOffsets.point(key, ch.position)
                if (ch.pressed) {
                    val existingSlot = trackedSlots[key]
                    if (existingSlot != null) {
                        val position = touchFilter.move(key, rawPosition, ch.uptimeMillis)
                        val norm = SolPipSizing.mapViewportTouchToFraction(
                            x = position.x,
                            y = position.y,
                            contentW = contentW,
                            contentH = contentH,
                            containerW = containerW,
                            containerH = containerH,
                            requireInside = false,
                        )
                        if (norm != null) {
                            activeNormX[key] = norm.first
                            activeNormY[key] = norm.second
                        }
                        feedbackState.onFingerMove(existingSlot, position)
                        ch.consume()
                    } else if (!ch.previousPressed) {
                        // Reject a down on a letterbox for the entire contact, even after it slides inside.
                        val newSlot = allocateSlot()
                        if (newSlot >= 0) {
                            val norm = SolPipSizing.mapViewportTouchToFraction(
                                x = ch.position.x,
                                y = ch.position.y,
                                contentW = contentW,
                                contentH = contentH,
                                containerW = containerW,
                                containerH = containerH,
                                requireInside = true,
                            )
                            if (norm != null) {
                                val corrected = touchFilter.down(key, personalOffsets.down(key, ch.position, correctDown), ch.uptimeMillis)
                                val fixedNorm = SolPipSizing.mapViewportTouchToFraction(
                                    corrected.x, corrected.y, contentW, contentH, containerW, containerH,
                                    requireInside = false,
                                ) ?: norm
                                trackedSlots[key] = newSlot
                                activeNormX[key] = fixedNorm.first
                                activeNormY[key] = fixedNorm.second
                                newlyDownKeys.add(key)
                                topologyChanged = true
                                feedbackState.onFingerDown(newSlot, corrected)
                                ch.consume()
                            }
                        }
                    }
                } else {
                    val removedSlot = trackedSlots.remove(key)
                    if (removedSlot != null) {
                        val position = touchFilter.up(key, rawPosition, ch.uptimeMillis)
                        val norm = SolPipSizing.mapViewportTouchToFraction(
                            x = position.x,
                            y = position.y,
                            contentW = contentW,
                            contentH = contentH,
                            containerW = containerW,
                            containerH = containerH,
                            requireInside = false,
                        )
                        val nx = norm?.first ?: activeNormX[key] ?: 0.5f
                        val ny = norm?.second ?: activeNormY[key] ?: 0.5f
                        activeNormX.remove(key)
                        activeNormY.remove(key)
                        if (releaseCount < SOL_MAX_LIVE_POINTERS) {
                            releaseIds[releaseCount] = removedSlot
                            releaseXs[releaseCount] = nx
                            releaseYs[releaseCount] = ny
                            releaseStates[releaseCount] = if (eventType == PointerEventType.Release) {
                                SOL_MULTI_TOUCH_UP
                            } else {
                                SOL_MULTI_TOUCH_CANCEL
                            }
                            releaseCount++
                        }
                        topologyChanged = true
                        feedbackState.onFingerUp(removedSlot, position)
                        personalOffsets.remove(key)
                        ch.consume()
                    }
                }
            }

            // Defensively cancel any tracked pointer that vanished from PointerEvent.changes
            val iter = trackedSlots.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (!seenKeys.contains(entry.key)) {
                    val slot = entry.value
                    val nx = activeNormX.remove(entry.key) ?: 0.5f
                    val ny = activeNormY.remove(entry.key) ?: 0.5f
                    iter.remove()
                    personalOffsets.remove(entry.key)
                    touchFilter.remove(entry.key)
                    if (releaseCount < SOL_MAX_LIVE_POINTERS) {
                        releaseIds[releaseCount] = slot
                        releaseXs[releaseCount] = nx
                        releaseYs[releaseCount] = ny
                        releaseStates[releaseCount] = SOL_MULTI_TOUCH_CANCEL
                        releaseCount++
                    }
                    topologyChanged = true
                    feedbackState.activeFingers.remove(slot)
                }
            }

            val nowMs = SystemClock.uptimeMillis()
            // An 8 ms gate discards every other 144 Hz sample (6–7 ms).
            // Only coalesce pending MOVEs when the display worker is busy.
            if (topologyChanged || trackedSlots.isNotEmpty()) {
                dispatchFrame(newlyDownKeys, releaseCount, nowMs)
            }
        }

        // Dispatch initial finger DOWN at 0ms immediately!
        processChanges(currentEvent.changes, currentEvent.type)

        // Motionless joystick keepalive on Main dispatcher (serialized with pointerInput; fresh snapshot arrays)
        val keepaliveJob = coroutineScope.launch {
            while (isActive) {
                delay(80L)
                val nowMs = SystemClock.uptimeMillis()
                if (trackedSlots.isNotEmpty() && (nowMs - lastSentMs) >= 150L) {
                    dispatchFrame(emptySet(), releaseCount = 0, nowMs = nowMs)
                }
            }
        }

        try {
            while (trackedSlots.isNotEmpty() || currentEvent.changes.any { it.pressed }) {
                val ev = awaitPointerEvent()
                processChanges(ev.changes, ev.type)
                if (trackedSlots.isEmpty() && ev.changes.none { it.pressed }) {
                    break
                }
            }
        } finally {
            keepaliveJob.cancel()
            personalOffsets.clear()
            touchFilter.clear()
            if (trackedSlots.isNotEmpty()) {
                trackedSlots.clear()
                activeNormX.clear()
                activeNormY.clear()
                feedbackState.clearAll()
                onReleaseAll()
            }
        }
    }
}
