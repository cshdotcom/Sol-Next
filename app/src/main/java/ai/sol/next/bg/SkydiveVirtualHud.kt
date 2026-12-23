/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Portions of cursor rocking, overshoot press-bounce, rimmed ink strokes, and translucent
 * caption bubbles aligned with fun.inc Joyride (MIT License).
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Skydive live visual HUD bus & zero-idle-cost Compose renderer aligned with Official Skydive
 * and Joyride (`SolSkydivePointer`, `SolCursorIdle`, `SolScreenInkOverlay`, `SolSkydiveBubble`).
 *
 * Features rendered over virtual screen PiP & Wall previews (normalized `0..1000` coordinates):
 * 1. Gliding Joyride cursor with continuous sinusoidal idle rocking, right/bottom edge flipping,
 *    overshoot press-bounce, dark-ink-rimmed white pulse ring, and soft contact shadow.
 * 2. High-contrast luminance-rimmed ink polylines, circles, highlights, double-tap ripples,
 *    pinch arcs, and directional swipe arrows with superseded-mark fade decay.
 * 3. Translucent Joyride floating caption pills beside annotated targets and top status banner.
 * 4. Zero frame ticks when idle (`hasActiveAnimations == false`).
 */
object SkydiveVirtualHud {
    enum class Kind { TAP, DOUBLE_TAP, LONG_PRESS, SWIPE, PINCH, TYPE, HIGHLIGHT, CIRCLE, POINTER, POLYLINE }

    data class Event(
        val kind: Kind,
        val nx1: Float,
        val ny1: Float,
        val nx2: Float,
        val ny2: Float,
        val label: String,
        val startMs: Long,
        val durationMs: Long,
        val color: Long,
        val points: FloatArray? = null,
        val strokeWidthNorm: Float = 2.6f,
        val scale: Float = 1f,
        @Volatile var expiresAtMs: Long = startMs + durationMs,
    ) {
        fun expired(nowMs: Long): Boolean = nowMs >= expiresAtMs
    }

    internal class DisplayState(val version: MutableStateFlow<Long> = MutableStateFlow(0L)) {
        val events = CopyOnWriteArrayList<Event>()
        @Volatile var cursorX: Float = 500f
        @Volatile var cursorY: Float = 500f
        @Volatile var fromX: Float = 500f
        @Volatile var fromY: Float = 500f
        @Volatile var moveStartMs: Long = 0L
        @Volatile var moveDurationMs: Long = 180L
        @Volatile var lastPressMs: Long = 0L
        @Volatile var cursorActiveUntil: Long = 0L
        @Volatile var statusPill: String = ""
        @Volatile var statusPillStartMs: Long = 0L
        @Volatile var statusPillUntil: Long = 0L
        // Joyride SolCursorIdle smooth rocking state
        @Volatile var idleRiseAt: Long = 0L
        @Volatile var idleFallAt: Long = 0L
        @Volatile var idleResumeAt: Long = 0L
    }

    private const val CYAN = 0xFF38BDF8L
    private const val COBALT = 0xFF5A8CFFL
    private const val EMERALD = 0xFF2DD4BFL
    private const val AMBER = 0xFFF59E0BL
    private const val INK_DARK = 0xFF161522L
    private const val SUPERSEDED_INK_MS = 1_400L
    private const val IDLE_PERIOD_MS = 4_800L
    private const val IDLE_FADE_OUT_MS = 150f
    private const val IDLE_REST_MS = 240L
    private const val IDLE_FADE_IN_MS = 480f
    private const val PRESS_BOUNCE_MS = 190L

    private val states = ConcurrentHashMap<Int, DisplayState>()
    // Keep these tiny generation flows stable across clear/re-create cycles while an overlay
    // for the same Android display remains composed.
    private val displayVersions = ConcurrentHashMap<Int, MutableStateFlow<Long>>()
    private val seq = AtomicLong(0L)
    private val _version = MutableStateFlow(0L)
    // Keep the legacy aggregate for non-Compose observers, while overlays subscribe only
    // to the display they render so another screen's pointer traffic cannot restart them.
    val version: StateFlow<Long> = _version.asStateFlow()

    fun versionFor(displayId: Int): StateFlow<Long> = displayVersions
        .computeIfAbsent(displayId) { MutableStateFlow(0L) }
        .asStateFlow()

    private fun clamp(v: Float): Float = v.coerceIn(0f, 1000f)

    private fun state(displayId: Int): DisplayState =
        states.computeIfAbsent(displayId) {
            DisplayState(displayVersions.computeIfAbsent(it) { MutableStateFlow(0L) })
        }

    internal fun stateOrNull(displayId: Int): DisplayState? = states[displayId]

    /** Updates the translucent Joyride announcement pill rendered near the top of the virtual screen preview. */
    fun emitStatus(displayId: Int, text: String, durationMs: Long = 2_800L) {
        emitStatusAt(displayId, text, durationMs, SystemClock.uptimeMillis())
    }

    internal fun emitStatusAt(displayId: Int, text: String, durationMs: Long, now: Long) {
        if (displayId <= 0) return
        val clean = text.trim().take(48)
        if (clean.isEmpty()) return
        val st = state(displayId)
        st.statusPill = clean
        st.statusPillStartMs = now
        st.statusPillUntil = now + durationMs.coerceIn(900L, 10_000L)
        pruneAndBump(st, now)
    }

    /** Moves only the gliding Joyride cursor without creating a highlight box (for hover / drag tracking). */
    fun emitPointer(displayId: Int, nx: Float, ny: Float, label: String = "", holdMs: Long = 2_400L) {
        if (displayId <= 0) return
        val now = SystemClock.uptimeMillis()
        val st = state(displayId)
        moveCursor(st, nx, ny, now, holdMs.coerceIn(800L, 12_000L), travelMs = 130L)
        if (label.isNotBlank()) setStatusPill(st, label, now, 2_200L)
        pruneAndBump(st, now)
    }

    fun emitTap(displayId: Int, nx: Float, ny: Float, longPress: Boolean = false, label: String = "") {
        if (displayId <= 0) return
        val now = SystemClock.uptimeMillis()
        val st = state(displayId)
        moveCursor(st, nx, ny, now, 3_200L, travelMs = 150L, isPress = true)
        if (label.isNotBlank()) setStatusPill(st, label, now, 2_200L)
        st.events.add(
            Event(
                kind = if (longPress) Kind.LONG_PRESS else Kind.TAP,
                nx1 = clamp(nx),
                ny1 = clamp(ny),
                nx2 = clamp(nx),
                ny2 = clamp(ny),
                label = label.take(28),
                startMs = now,
                durationMs = if (longPress) 1_500L else 1_050L,
                color = if (longPress) AMBER else CYAN,
            ),
        )
        pruneAndBump(st, now)
    }

    fun emitDoubleTap(displayId: Int, nx: Float, ny: Float, label: String = "双击") {
        if (displayId <= 0) return
        val now = SystemClock.uptimeMillis()
        val st = state(displayId)
        moveCursor(st, nx, ny, now, 3_200L, travelMs = 140L, isPress = true)
        if (label.isNotBlank()) setStatusPill(st, label, now, 2_200L)
        st.events.add(
            Event(
                kind = Kind.DOUBLE_TAP,
                nx1 = clamp(nx),
                ny1 = clamp(ny),
                nx2 = clamp(nx),
                ny2 = clamp(ny),
                label = label.take(28),
                startMs = now,
                durationMs = 1_200L,
                color = CYAN,
            ),
        )
        pruneAndBump(st, now)
    }

    fun emitSwipe(
        displayId: Int,
        nx1: Float,
        ny1: Float,
        nx2: Float,
        ny2: Float,
        gestureMs: Long = 260L,
        label: String = "",
    ) {
        if (displayId <= 0) return
        val now = SystemClock.uptimeMillis()
        val st = state(displayId)
        val travel = gestureMs.coerceIn(140L, 900L)
        st.fromX = clamp(nx1)
        st.fromY = clamp(ny1)
        st.cursorX = clamp(nx2)
        st.cursorY = clamp(ny2)
        st.moveStartMs = now
        st.moveDurationMs = travel
        st.cursorActiveUntil = now + max(2_400L, gestureMs + 1_500L)
        pauseIdle(st, now, travel)
        if (label.isNotBlank()) setStatusPill(st, label, now, 2_200L)
        st.events.add(
            Event(
                kind = Kind.SWIPE,
                nx1 = clamp(nx1),
                ny1 = clamp(ny1),
                nx2 = clamp(nx2),
                ny2 = clamp(ny2),
                label = label.take(28),
                startMs = now,
                durationMs = max(1_200L, gestureMs + 800L),
                color = COBALT,
            ),
        )
        pruneAndBump(st, now)
    }

    fun emitPinch(
        displayId: Int,
        cx: Float,
        cy: Float,
        scale: Float,
        gestureMs: Long = 320L,
        label: String = "",
    ) {
        if (displayId <= 0) return
        val now = SystemClock.uptimeMillis()
        val st = state(displayId)
        moveCursor(st, cx, cy, now, max(2_400L, gestureMs + 1_400L), travelMs = 150L)
        val lbl = label.ifBlank { if (scale >= 1f) "双指放大" else "双指缩小" }
        setStatusPill(st, lbl, now, 2_200L)
        st.events.add(
            Event(
                kind = Kind.PINCH,
                nx1 = clamp(cx),
                ny1 = clamp(cy),
                nx2 = clamp(cx),
                ny2 = clamp(cy),
                label = lbl.take(28),
                startMs = now,
                durationMs = max(1_250L, gestureMs + 850L),
                color = COBALT,
                scale = scale.coerceIn(0.25f, 4.0f),
            ),
        )
        pruneAndBump(st, now)
    }

    fun emitType(displayId: Int, nx: Float = -1f, ny: Float = -1f, preview: String = "") {
        if (displayId <= 0) return
        val now = SystemClock.uptimeMillis()
        val st = state(displayId)
        if (nx >= 0f && ny >= 0f) moveCursor(st, nx, ny, now, 2_800L, travelMs = 150L)
        val lbl = if (preview.isBlank()) "输入文字"
        else "输入: ${if (preview.length > 14) preview.take(14) + "…" else preview}"
        setStatusPill(st, lbl, now, 2_400L)
        st.events.add(
            Event(
                kind = Kind.TYPE,
                nx1 = st.cursorX,
                ny1 = st.cursorY,
                nx2 = st.cursorX,
                ny2 = st.cursorY,
                label = lbl,
                startMs = now,
                durationMs = 1_500L,
                color = EMERALD,
            ),
        )
        pruneAndBump(st, now)
    }

    fun emitHighlight(
        displayId: Int,
        nx1: Float,
        ny1: Float,
        nx2: Float,
        ny2: Float,
        label: String = "",
        style: String = "box",
        durationMs: Long = 3_500L,
        colorArgb: Long = EMERALD,
    ) {
        if (displayId <= 0) return
        val now = SystemClock.uptimeMillis()
        val st = state(displayId)
        val k = when (style.lowercase()) {
            "circle" -> Kind.CIRCLE
            "pointer" -> Kind.POINTER
            else -> Kind.HIGHLIGHT
        }
        val cx = (clamp(nx1) + clamp(nx2)) * 0.5f
        val cy = (clamp(ny1) + clamp(ny2)) * 0.5f
        val dur = durationMs.coerceIn(1_000L, 15_000L)
        moveCursor(st, cx, cy, now, max(2_200L, dur), travelMs = 160L)
        if (k == Kind.POINTER) {
            if (label.isNotBlank()) setStatusPill(st, label, now, 2_400L)
            pruneAndBump(st, now)
            return
        }
        supersedeOldInk(st, now)
        if (label.isNotBlank()) setStatusPill(st, label, now, min(dur, 3_600L))
        st.events.add(
            Event(
                kind = k,
                nx1 = clamp(nx1),
                ny1 = clamp(ny1),
                nx2 = clamp(nx2),
                ny2 = clamp(ny2),
                label = label.take(40),
                startMs = now,
                durationMs = dur,
                color = colorArgb,
            ),
        )
        pruneAndBump(st, now)
    }

    /** Renders Joyride/Official Skydive `ink` freehand polylines (`xy` normalized `0..1000`) on the virtual screen HUD. */
    fun emitPolyline(
        displayId: Int,
        normalizedPoints: FloatArray,
        colorArgb: Long = 0xFFFF383CL,
        label: String = "",
        strokeWidthNorm: Float = 2.8f,
        durationMs: Long = 4_500L,
    ) {
        if (displayId <= 0 || normalizedPoints.size < 2 || normalizedPoints.size % 2 != 0) return
        val now = SystemClock.uptimeMillis()
        val st = state(displayId)
        supersedeOldInk(st, now)
        val clamped = FloatArray(normalizedPoints.size) { i -> clamp(normalizedPoints[i]) }
        val lastX = clamped[clamped.size - 2]
        val lastY = clamped[clamped.size - 1]
        val dur = durationMs.coerceIn(1_000L, 15_000L)
        moveCursor(st, lastX, lastY, now, max(2_200L, dur), travelMs = 170L)
        if (label.isNotBlank()) setStatusPill(st, label, now, min(dur, 3_600L))
        st.events.add(
            Event(
                kind = Kind.POLYLINE,
                nx1 = clamped[0],
                ny1 = clamped[1],
                nx2 = lastX,
                ny2 = lastY,
                label = label.take(40),
                startMs = now,
                durationMs = dur,
                color = colorArgb,
                points = clamped,
                strokeWidthNorm = strokeWidthNorm.coerceIn(1.2f, 8f),
            ),
        )
        pruneAndBump(st, now)
    }

    fun clear(displayId: Int) {
        val removed = states.remove(displayId)
        if (removed != null) {
            removed.version.value = removed.version.value + 1L
            _version.value = seq.incrementAndGet()
        }
    }

    fun hasActiveAnimations(displayId: Int, nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        val st = states[displayId] ?: return false
        if (nowMs < st.cursorActiveUntil || nowMs < st.statusPillUntil) return true
        return st.events.any { !it.expired(nowMs) }
    }

    private fun setStatusPill(st: DisplayState, text: String, now: Long, durMs: Long) {
        val clean = text.trim().take(48)
        if (clean.isEmpty()) return
        st.statusPill = clean
        st.statusPillStartMs = now
        st.statusPillUntil = now + durMs
    }

    /** Joyride `SolInkMarks`-style decay: older ink marks gently fade out once newer annotations arrive. */
    private fun supersedeOldInk(st: DisplayState, now: Long) {
        val cap = now + SUPERSEDED_INK_MS
        for (e in st.events) {
            if (e.kind == Kind.POLYLINE || e.kind == Kind.CIRCLE || e.kind == Kind.HIGHLIGHT) {
                if (e.expiresAtMs > cap) e.expiresAtMs = cap
            }
        }
    }

    private fun pauseIdle(st: DisplayState, now: Long, durationMs: Long) {
        if (now >= st.idleResumeAt) {
            st.idleRiseAt = st.idleResumeAt
            st.idleFallAt = now
        }
        st.idleResumeAt = max(st.idleResumeAt, now + durationMs + IDLE_REST_MS)
    }

    internal fun idleRockAngle(st: DisplayState, now: Long): Float {
        fun smooth(x: Float): Float {
            val c = x.coerceIn(0f, 1f)
            return c * c * (3f - 2f * c)
        }
        val strength = if (now >= st.idleResumeAt) {
            smooth((now - st.idleResumeAt) / IDLE_FADE_IN_MS)
        } else {
            smooth((now - st.idleRiseAt) / IDLE_FADE_IN_MS) *
                (1f - smooth((now - st.idleFallAt) / IDLE_FADE_OUT_MS))
        }
        val phase = (now % IDLE_PERIOD_MS) * (2.0 * PI / IDLE_PERIOD_MS)
        return (strength * (-3.5 * sin(phase) - 0.75 * sin(2.0 * phase))).toFloat()
    }

    private fun moveCursor(
        st: DisplayState,
        nx: Float,
        ny: Float,
        now: Long,
        holdMs: Long,
        travelMs: Long = 180L,
        isPress: Boolean = false,
    ) {
        val prevDur = st.moveDurationMs.coerceAtLeast(1L).toFloat()
        val t = ((now - st.moveStartMs) / prevDur).coerceIn(0f, 1f)
        val ease = 1f - (1f - t) * (1f - t)
        st.fromX += (st.cursorX - st.fromX) * ease
        st.fromY += (st.cursorY - st.fromY) * ease
        st.cursorX = clamp(nx)
        st.cursorY = clamp(ny)
        st.moveStartMs = now
        st.moveDurationMs = travelMs.coerceIn(60L, 600L)
        if (isPress) st.lastPressMs = now
        pauseIdle(st, now, if (isPress) max(st.moveDurationMs, PRESS_BOUNCE_MS) else st.moveDurationMs)
        st.cursorActiveUntil = max(st.cursorActiveUntil, now + holdMs)
    }

    private fun pruneAndBump(st: DisplayState, now: Long) {
        while (st.events.size > 10) st.events.removeAt(0)
        st.events.removeIf { it.expired(now) }
        st.version.value = st.version.value + 1L
        _version.value = seq.incrementAndGet()
    }

    internal fun rimColorFor(baseColor: Color): Color =
        if (baseColor.luminance() > 0.55f) Color(0x99000000) else Color(0xD8FFFFFF)

    /**
     * Exact two-stage ContentScale.Fit rectangle matching `SolFittedActionPointer`:
     * fits `(contentW, contentH)` inside `(boxW, boxH)`, then fits `(inputW, inputH)` inside that
     * frame so landscape letterboxed apps/games keep 1:1 exact cursor/ink coordinates.
     * Returns `(left, top, width, height)`.
     */
    internal fun computeFittedInputRect(
        boxW: Float,
        boxH: Float,
        contentW: Int,
        contentH: Int,
        inputW: Int,
        inputH: Int,
    ): FloatArray {
        val srcW = contentW.coerceAtLeast(1).toFloat()
        val srcH = contentH.coerceAtLeast(1).toFloat()
        val frameScale = min(boxW / srcW, boxH / srcH)
        val frameW = srcW * frameScale
        val frameH = srcH * frameScale
        val inW = inputW.coerceAtLeast(1).toFloat()
        val inH = inputH.coerceAtLeast(1).toFloat()
        val inScale = min(frameW / inW, frameH / inH)
        val dstW = inW * inScale
        val dstH = inH * inScale
        val dstLeft = (boxW - dstW) * 0.5f
        val dstTop = (boxH - dstH) * 0.5f
        return floatArrayOf(dstLeft, dstTop, dstW, dstH)
    }
}

/**
 * Lightweight zero-idle-overhead Joyride / Skydive visual HUD overlay for Compose virtual-screen previews.
 * Maps normalized `0..1000` events into the exact fitted input rectangle (including letterboxed landscape apps).
 */
@Composable
fun SkydiveHudOverlay(
    displayId: Int,
    contentWidth: Int,
    contentHeight: Int,
    modifier: Modifier = Modifier,
    inputWidth: Int = contentWidth,
    inputHeight: Int = contentHeight,
) {
    if (displayId <= 0) return
    val view = LocalView.current
    val displayVersion = remember(displayId) { SkydiveVirtualHud.versionFor(displayId) }
    val ver by displayVersion.collectAsState()
    var frameNowMs by remember(displayId) { mutableLongStateOf(0L) }

    LaunchedEffect(displayId, ver, view) {
        fun viewVisible(): Boolean = view.isAttachedToWindow && view.isShown &&
            view.windowVisibility == View.VISIBLE && view.alpha > 0f
        if (!SkydiveVirtualHud.hasActiveAnimations(displayId) || !viewVisible()) {
            frameNowMs = 0L
            return@LaunchedEffect
        }
        while (SkydiveVirtualHud.hasActiveAnimations(displayId) && viewVisible()) {
            withFrameNanos {
                frameNowMs = SystemClock.uptimeMillis()
            }
        }
        frameNowMs = 0L
    }

    val now = frameNowMs
    if (now <= 0L) return
    val st = SkydiveVirtualHud.stateOrNull(displayId) ?: return

    // Remembered native Paints and Skia Paths so zero heap allocations occur per animation frame.
    val bubbleFillPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xF2111116.toInt()
        }
    }
    val bubbleOutlinePaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0x38FFFFFF
        }
    }
    val bubbleTextPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    }
    val bubbleRect = remember { RectF() }
    val scratchPath = remember { Path() }
    val cursorShadowPath = remember { Path() }
    val cursorPath = remember { Path() }

    Canvas(modifier = modifier) {
        val cw = size.width
        val ch = size.height
        if (cw <= 1f || ch <= 1f) return@Canvas
        val rect = SkydiveVirtualHud.computeFittedInputRect(
            boxW = cw,
            boxH = ch,
            contentW = contentWidth,
            contentH = contentHeight,
            inputW = inputWidth,
            inputH = inputHeight,
        )
        val dstLeft = rect[0]
        val dstTop = rect[1]
        val dstW = rect[2]
        val dstH = rect[3]
        val dstRight = dstLeft + dstW
        val dstBottom = dstTop + dstH
        val u = (dstW / 180f).coerceIn(0.6f, 2.2f)

        fun easeOut(x: Float): Float {
            val inv = 1f - x.coerceIn(0f, 1f)
            return 1f - inv * inv * inv
        }

        fun overshoot(x: Float, tension: Float = 2.0f): Float {
            val t = x.coerceIn(0f, 1f) - 1f
            return t * t * ((tension + 1f) * t + tension) + 1f
        }

        fun drawBubblePill(
            text: String,
            anchorX: Float,
            anchorY: Float,
            alpha: Float,
            centeredX: Boolean = true,
            sizeScale: Float = 1f,
        ) {
            if (text.isBlank() || alpha <= 0.02f || dstW < 110f) return
            val fontPx = (8.8f * u * sizeScale).coerceIn(10f, 28f)
            bubbleTextPaint.textSize = fontPx
            bubbleTextPaint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
            bubbleFillPaint.alpha = (alpha * 238f).toInt().coerceIn(0, 238)
            bubbleOutlinePaint.alpha = (alpha * 68f).toInt().coerceIn(0, 68)
            bubbleOutlinePaint.strokeWidth = max(1f, 0.7f * u)

            val padH = 6.5f * u * sizeScale
            val padV = 3.5f * u * sizeScale
            val maxTextW = (dstW - 2f * (padH + 6f * u)).coerceAtLeast(36f)
            var displayTxt = text
            var textW = bubbleTextPaint.measureText(displayTxt)
            if (textW > maxTextW && displayTxt.length > 4) {
                val keep = ((displayTxt.length * (maxTextW / textW)).toInt() - 1).coerceAtLeast(3)
                displayTxt = displayTxt.take(keep) + "…"
                textW = bubbleTextPaint.measureText(displayTxt)
            }
            val fm = bubbleTextPaint.fontMetrics
            val textH = fm.descent - fm.ascent
            val pillW = textW + padH * 2f
            val pillH = textH + padV * 2f
            val margin = 5f * u
            val rawLeft = if (centeredX) anchorX - pillW * 0.5f else anchorX
            val left = rawLeft.coerceIn(dstLeft + margin, (dstRight - margin - pillW).coerceAtLeast(dstLeft + margin))
            val top = anchorY.coerceIn(dstTop + margin, (dstBottom - margin - pillH).coerceAtLeast(dstTop + margin))
            val radius = pillH * 0.5f

            drawIntoCanvas { canvas ->
                val nc = canvas.nativeCanvas
                bubbleRect.set(left, top, left + pillW, top + pillH)
                nc.drawRoundRect(bubbleRect, radius, radius, bubbleFillPaint)
                nc.drawRoundRect(bubbleRect, radius, radius, bubbleOutlinePaint)
                val baseline = top + padV - fm.ascent
                nc.drawText(displayTxt, left + padH, baseline, bubbleTextPaint)
            }
        }

        for (e in st.events) {
            val age = now - e.startMs
            val effectiveDur = (e.expiresAtMs - e.startMs).coerceAtLeast(1L)
            if (age < 0L || now >= e.expiresAtMs) continue
            val p = (age.toFloat() / effectiveDur.toFloat()).coerceIn(0f, 1f)
            val fade = if (p < 0.72f) 1f else ((1f - p) / 0.28f).coerceIn(0f, 1f)
            val baseColor = Color(e.color)
            val rimColor = SkydiveVirtualHud.rimColorFor(baseColor)
            val x1 = dstLeft + (e.nx1 / 1000f) * dstW
            val y1 = dstTop + (e.ny1 / 1000f) * dstH
            val x2 = dstLeft + (e.nx2 / 1000f) * dstW
            val y2 = dstTop + (e.ny2 / 1000f) * dstH

            when (e.kind) {
                SkydiveVirtualHud.Kind.TAP,
                SkydiveVirtualHud.Kind.DOUBLE_TAP,
                SkydiveVirtualHud.Kind.LONG_PRESS,
                SkydiveVirtualHud.Kind.TYPE -> {
                    val maxR = (if (e.kind == SkydiveVirtualHud.Kind.LONG_PRESS) 22f else 17f) * u
                    // Joyride signature dark-ink-rimmed white pulse ring (first 340ms)
                    if (age <= 340L) {
                        val rp = (age / 340f).coerceIn(0f, 1f)
                        val pulseR = maxR * (0.28f + 0.88f * easeOut(rp))
                        val pulseA = (1f - rp).coerceIn(0f, 1f)
                        drawCircle(
                            color = Color(0xFF161522).copy(alpha = pulseA * 0.90f),
                            radius = pulseR,
                            center = Offset(x1, y1),
                            style = Stroke(width = 3.2f * u),
                        )
                        drawCircle(
                            color = Color.White.copy(alpha = pulseA * 0.96f),
                            radius = pulseR,
                            center = Offset(x1, y1),
                            style = Stroke(width = 1.9f * u),
                        )
                    }
                    // Accent feedback ring
                    val r1 = maxR * (0.24f + 0.76f * easeOut(min(1f, p * 1.45f)))
                    drawCircle(
                        color = baseColor.copy(alpha = fade * 0.22f),
                        radius = r1 * 0.56f,
                        center = Offset(x1, y1),
                    )
                    drawCircle(
                        color = baseColor.copy(alpha = fade * 0.88f),
                        radius = r1,
                        center = Offset(x1, y1),
                        style = Stroke(width = 1.9f * u),
                    )
                    // Second delayed pulse ring for DOUBLE_TAP
                    if (e.kind == SkydiveVirtualHud.Kind.DOUBLE_TAP && age >= 110L && age <= 520L) {
                        val rp2 = ((age - 110L) / 410f).coerceIn(0f, 1f)
                        val r2 = maxR * 1.38f * (0.30f + 0.70f * easeOut(rp2))
                        drawCircle(
                            color = Color.White.copy(alpha = (1f - rp2) * 0.88f),
                            radius = r2,
                            center = Offset(x1, y1),
                            style = Stroke(width = 1.7f * u),
                        )
                    }
                }
                SkydiveVirtualHud.Kind.PINCH -> {
                    val prog = easeOut(min(1f, p * 1.9f))
                    val startOff = if (e.scale >= 1f) 11f * u else 28f * u
                    val endOff = if (e.scale >= 1f) 30f * u else 10f * u
                    val curOff = startOff + (endOff - startOff) * prog
                    for (sign in floatArrayOf(-1f, 1f)) {
                        val sx = x1 + sign * startOff * 0.78f
                        val sy = y1 + sign * startOff * 0.62f
                        val ex = x1 + sign * curOff * 0.78f
                        val ey = y1 + sign * curOff * 0.62f
                        drawLine(
                            color = rimColor.copy(alpha = fade * 0.75f),
                            start = Offset(sx, sy),
                            end = Offset(ex, ey),
                            strokeWidth = 3.6f * u,
                            cap = StrokeCap.Round,
                        )
                        drawLine(
                            color = baseColor.copy(alpha = fade * 0.92f),
                            start = Offset(sx, sy),
                            end = Offset(ex, ey),
                            strokeWidth = 2.2f * u,
                            cap = StrokeCap.Round,
                        )
                        drawCircle(
                            color = Color.White.copy(alpha = fade * 0.94f),
                            radius = 3.6f * u,
                            center = Offset(ex, ey),
                        )
                    }
                }
                SkydiveVirtualHud.Kind.SWIPE -> {
                    val prog = easeOut(min(1f, p * 2.0f))
                    val cx = x1 + (x2 - x1) * prog
                    val cy = y1 + (y2 - y1) * prog
                    drawLine(
                        color = rimColor.copy(alpha = fade * 0.75f),
                        start = Offset(x1, y1),
                        end = Offset(cx, cy),
                        strokeWidth = 4.2f * u,
                        cap = StrokeCap.Round,
                    )
                    drawLine(
                        color = baseColor.copy(alpha = fade * 0.92f),
                        start = Offset(x1, y1),
                        end = Offset(cx, cy),
                        strokeWidth = 2.8f * u,
                        cap = StrokeCap.Round,
                    )
                    drawCircle(
                        color = Color(0xFF38BDF8).copy(alpha = fade * 0.94f),
                        radius = 4.0f * u,
                        center = Offset(cx, cy),
                    )
                    val ang = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
                    val ah = 7.2f * u
                    scratchPath.reset()
                    scratchPath.moveTo(cx, cy)
                    scratchPath.lineTo(cx - ah * cos(ang - 0.5).toFloat(), cy - ah * sin(ang - 0.5).toFloat())
                    scratchPath.moveTo(cx, cy)
                    scratchPath.lineTo(cx - ah * cos(ang + 0.5).toFloat(), cy - ah * sin(ang + 0.5).toFloat())
                    drawPath(
                        path = scratchPath,
                        color = rimColor.copy(alpha = fade * 0.75f),
                        style = Stroke(width = 3.6f * u, cap = StrokeCap.Round, join = StrokeJoin.Round),
                    )
                    drawPath(
                        path = scratchPath,
                        color = baseColor.copy(alpha = fade * 0.96f),
                        style = Stroke(width = 2.2f * u, cap = StrokeCap.Round, join = StrokeJoin.Round),
                    )
                }
                SkydiveVirtualHud.Kind.POLYLINE -> {
                    val pts = e.points
                    var topY = y1
                    var midX = x1
                    if (pts != null && pts.size >= 4) {
                        var minY = Float.MAX_VALUE
                        var minX = Float.MAX_VALUE
                        var maxX = -Float.MAX_VALUE
                        scratchPath.reset()
                        val sx0 = dstLeft + (pts[0] / 1000f) * dstW
                        val sy0 = dstTop + (pts[1] / 1000f) * dstH
                        scratchPath.moveTo(sx0, sy0)
                        minY = min(minY, sy0)
                        minX = min(minX, sx0)
                        maxX = max(maxX, sx0)
                        for (i in 2 until pts.size step 2) {
                            val sx = dstLeft + (pts[i] / 1000f) * dstW
                            val sy = dstTop + (pts[i + 1] / 1000f) * dstH
                            scratchPath.lineTo(sx, sy)
                            minY = min(minY, sy)
                            minX = min(minX, sx)
                            maxX = max(maxX, sx)
                        }
                        topY = minY
                        midX = (minX + maxX) * 0.5f
                        val sw = e.strokeWidthNorm * u
                        drawPath(
                            path = scratchPath,
                            color = rimColor.copy(alpha = fade * 0.85f),
                            style = Stroke(width = sw + 1.6f * u, cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                        drawPath(
                            path = scratchPath,
                            color = baseColor.copy(alpha = fade * 0.96f),
                            style = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                    } else {
                        drawCircle(
                            color = rimColor.copy(alpha = fade * 0.85f),
                            radius = 5.5f * u,
                            center = Offset(x1, y1),
                        )
                        drawCircle(
                            color = baseColor.copy(alpha = fade * 0.96f),
                            radius = 4.0f * u,
                            center = Offset(x1, y1),
                        )
                    }
                    if (e.label.isNotBlank()) {
                        drawBubblePill(e.label, midX, topY - 20f * u, fade)
                    }
                }
                SkydiveVirtualHud.Kind.HIGHLIGHT,
                SkydiveVirtualHud.Kind.CIRCLE,
                SkydiveVirtualHud.Kind.POINTER -> {
                    var left = min(x1, x2)
                    var right = max(x1, x2)
                    var top = min(y1, y2)
                    var bottom = max(y1, y2)
                    if (right - left < 12f * u) {
                        left -= 10f * u
                        right += 10f * u
                    }
                    if (bottom - top < 12f * u) {
                        top -= 10f * u
                        bottom += 10f * u
                    }
                    val pulse = 0.85f + 0.15f * sin(now * 0.01).toFloat()
                    if (e.kind == SkydiveVirtualHud.Kind.CIRCLE) {
                        drawOval(
                            color = baseColor.copy(alpha = fade * 0.14f * pulse),
                            topLeft = Offset(left, top),
                            size = Size(right - left, bottom - top),
                        )
                        drawOval(
                            color = rimColor.copy(alpha = fade * 0.82f),
                            topLeft = Offset(left, top),
                            size = Size(right - left, bottom - top),
                            style = Stroke(width = 3.5f * u),
                        )
                        drawOval(
                            color = baseColor.copy(alpha = fade * 0.96f),
                            topLeft = Offset(left, top),
                            size = Size(right - left, bottom - top),
                            style = Stroke(width = 2.1f * u),
                        )
                    } else {
                        val rad = CornerRadius(6f * u, 6f * u)
                        drawRoundRect(
                            color = baseColor.copy(alpha = fade * 0.14f * pulse),
                            topLeft = Offset(left, top),
                            size = Size(right - left, bottom - top),
                            cornerRadius = rad,
                        )
                        drawRoundRect(
                            color = rimColor.copy(alpha = fade * 0.80f),
                            topLeft = Offset(left, top),
                            size = Size(right - left, bottom - top),
                            cornerRadius = rad,
                            style = Stroke(width = 3.4f * u),
                        )
                        drawRoundRect(
                            color = baseColor.copy(alpha = fade * 0.96f),
                            topLeft = Offset(left, top),
                            size = Size(right - left, bottom - top),
                            cornerRadius = rad,
                            style = Stroke(width = 2.1f * u),
                        )
                    }
                    if (e.label.isNotBlank()) {
                        drawBubblePill(e.label, (left + right) * 0.5f, top - 20f * u, fade)
                    }
                }
            }
        }

        // Joyride translucent top announcement pill (shown on full PiP / Stage previews, skipped on tiny cards)
        if (now < st.statusPillUntil && st.statusPill.isNotBlank() && dstW >= 150f) {
            val rem = st.statusPillUntil - now
            val pillAlpha = if (rem < 300L) (rem / 300f).coerceIn(0f, 1f) else 1f
            drawBubblePill(
                text = st.statusPill,
                anchorX = dstLeft + dstW * 0.5f,
                anchorY = dstTop + 8f * u,
                alpha = pillAlpha,
                centeredX = true,
                sizeScale = 0.94f,
            )
        }

        // Joyride gliding cursor: idle rocking + edge-flip + Overshoot press-bounce + dark-ink rim
        if (now < st.cursorActiveUntil) {
            val durF = st.moveDurationMs.coerceAtLeast(1L).toFloat()
            val moveP = easeOut(((now - st.moveStartMs) / durF).coerceIn(0f, 1f))
            val nx = st.fromX + (st.cursorX - st.fromX) * moveP
            val ny = st.fromY + (st.cursorY - st.fromY) * moveP
            val cx = dstLeft + (nx / 1000f) * dstW
            val cy = dstTop + (ny / 1000f) * dstH
            val rem = st.cursorActiveUntil - now
            val alpha = if (rem < 420L) (rem / 420f).coerceIn(0f, 1f) else 1f

            val flipX = if (cx + 16f * u > dstRight) -1f else 1f
            val flipY = if (cy + 16f * u > dstBottom) -1f else 1f
            val pressAge = now - st.lastPressMs
            val bounceT = if (pressAge in 0L..190L) overshoot(pressAge / 190f, 2.0f) else 1f
            val pressScaleX = if (pressAge in 0L..190L) 0.82f + 0.18f * bounceT else 1f
            val pressScaleY = if (pressAge in 0L..190L) 0.74f + 0.26f * bounceT else 1f
            val rockDeg = SkydiveVirtualHud.idleRockAngle(st, now)

            drawCircle(
                color = Color(0xFF38BDF8).copy(alpha = alpha * 0.22f),
                radius = 7.5f * u,
                center = Offset(cx, cy),
            )
            withTransform({
                translate(left = cx, top = cy)
                rotate(degrees = rockDeg, pivot = Offset.Zero)
                scale(scaleX = flipX * pressScaleX, scaleY = flipY * pressScaleY, pivot = Offset.Zero)
            }) {
                cursorShadowPath.reset()
                cursorShadowPath.moveTo(0f, 1.2f * u)
                cursorShadowPath.lineTo(2.4f * u, 15.2f * u)
                cursorShadowPath.lineTo(6.3f * u, 11.2f * u)
                cursorShadowPath.lineTo(12.2f * u, 10.2f * u)
                cursorShadowPath.close()

                cursorPath.reset()
                cursorPath.moveTo(0f, 0f)
                cursorPath.lineTo(2.4f * u, 14.0f * u)
                cursorPath.lineTo(6.3f * u, 10.0f * u)
                cursorPath.lineTo(12.2f * u, 9.0f * u)
                cursorPath.close()

                drawPath(cursorShadowPath, color = Color(0x5A10142C).copy(alpha = alpha * 0.55f))
                drawPath(cursorPath, color = Color(0xFF161522).copy(alpha = alpha * 0.96f))
                drawPath(
                    cursorPath,
                    color = Color.White.copy(alpha = alpha * 0.98f),
                    style = Stroke(width = 1.6f * u, join = StrokeJoin.Round),
                )
            }
        }
    }
}
