/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas

import ai.sol.next.bg.SolDisplayGeometry
import ai.sol.next.bg.SolVirtualDisplay.DisplayContentState
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.min

/**
 * Exact aspect-ratio preserving PiP sizing, orientation classification, frame fitting,
 * and 1:1 sub-pixel touch normalization math.
 *
 * Guarantees zero pixel stretching, zero cropping, and zero off-screen overflow across
 * portrait (`720×1600`), landscape (`1600×720`), and foldable/square (`1800×1800`, `2152×2076`)
 * virtual displays on both portrait and landscape host screens.
 */
object SolPipSizing {
    internal data class Controls(val showRefresh: Boolean, val showZoom: Boolean)

    /** Back, handoff and the menu always have a stable position. A narrow preview
     * moves secondary controls into the menu instead of cropping the button row. */
    internal fun controls(widthDp: Float, handoff: Boolean, fontScale: Float): Controls {
        val reserve = if (handoff) 28f + 42f * fontScale.coerceIn(1f, 2f) else 0f
        val available = widthDp - reserve
        return Controls(showRefresh = available >= 134f, showZoom = available >= 238f)
    }

    internal data class ChatStage(val top: Float, val bottom: Float, val canExpand: Boolean)

    // The renderer measures only its own inset viewport. The keyboard replaces the
    // navigation inset, while the entire draft (including attachments) sits above it.
    internal fun chatStage(
        height: Float, safeTop: Float, navBottom: Float, imeBottom: Float,
        header: Float, composer: Float, minExpandedHeight: Float,
    ): ChatStage {
        val top = safeTop + header.coerceAtLeast(0f)
        val bottom = maxOf(navBottom, imeBottom) + composer.coerceAtLeast(0f)
        return ChatStage(top, bottom, height - top - bottom >= minExpandedHeight)
    }

    internal fun chatFrameStatus(state: DisplayContentState): String? = when (state) {
        DisplayContentState.ACTIVE -> null
        DisplayContentState.SECURE_CONTENT -> "安全保护"
        DisplayContentState.STANDBY_EMPTY -> "待命"
        DisplayContentState.AWAITING_FIRST_FRAME -> "加载中"
        DisplayContentState.TASK_MOVED_OR_EMPTY -> "已移出"
        DisplayContentState.FRAME_UNAVAILABLE -> "取帧中"
        DisplayContentState.RECOVERING_SURFACE -> "恢复中"
        DisplayContentState.DISPLAY_POWER_OFF -> "已息屏"
    }

    internal data class PreviewGeometry(
        val width: Int,
        val height: Int,
        val inputWidth: Int,
        val inputHeight: Int,
        val rotation: Int,
    )

    /**
     * Direct rendering may suppress CPU snapshots for the whole lifetime of the surface.
     * The renderer already applied its rotation, so never swap the logical dimensions again.
     * Some displays contain an upright letterbox inside the buffer. The input dimensions
     * describe that inner content, while the layout still fits the whole visible buffer.
     */
    internal fun previewGeometry(
        bitmapWidth: Int,
        bitmapHeight: Int,
        viewport: SolDisplayGeometry.RenderAndInputViewport?,
        directActive: Boolean,
        clear: Boolean,
    ): PreviewGeometry? {
        if (clear) return null
        val vp = viewport?.takeIf { it.logicalWidth > 0 && it.logicalHeight > 0 }
        val direct = directActive && vp != null
        val width = if (direct) vp.logicalWidth else bitmapWidth
        val height = if (direct) vp.logicalHeight else bitmapHeight
        if (width <= 0 || height <= 0) return null
        val letterbox = vp?.takeIf {
            it.skipRotation && it.inputWidth > 0 && it.inputHeight > 0 &&
                (it.logicalWidth != it.inputWidth || it.logicalHeight != it.inputHeight)
        }
        return PreviewGeometry(width, height, letterbox?.inputWidth ?: width,
            letterbox?.inputHeight ?: height, vp?.rotation ?: 0)
    }

    /** EGL attachment alone is insufficient. A previous TextureView can deliver a late callback. */
    internal fun directFrameVisible(active: Boolean, attached: Any?, painted: Any?): Boolean =
        active && attached != null && attached === painted

    /** Wait for all three morph tracks on entry. A mounted texture can resize in place. */
    internal fun admitDirectPreview(
        expanded: Boolean, mounted: Boolean, width: Dp, height: Dp, inset: Dp,
        targetWidth: Dp, targetHeight: Dp, targetInset: Dp,
    ): Boolean = expanded && (mounted ||
        width == targetWidth && height == targetHeight && inset == targetInset)

    const val MIN_SCALE = 0.65f
    const val MAX_SCALE = 1.85f
    const val DEFAULT_ASPECT = 2.2f

    enum class FrameKind { Portrait, Landscape, Square }

    fun scale(value: Float): Float =
        if (value.isFinite()) value.coerceIn(MIN_SCALE, MAX_SCALE) else 1f

    /** Classifies upright frame geometry into Portrait, Landscape, or Foldable Square. */
    fun classifyFrame(frameW: Int, frameH: Int): FrameKind {
        if (frameW <= 0 || frameH <= 0) return FrameKind.Portrait
        val ratio = frameH.toFloat() / frameW.toFloat()
        return when {
            ratio < 0.85f -> FrameKind.Landscape
            ratio <= 1.18f -> FrameKind.Square
            else -> FrameKind.Portrait
        }
    }

    /** Computes safe `height / width` ratio for a live frame or fallback display aspect. */
    fun frameAspect(frameW: Int, frameH: Int, fallback: Float = DEFAULT_ASPECT): Float {
        if (frameW > 0 && frameH > 0) {
            val r = frameH.toFloat() / frameW.toFloat()
            if (r.isFinite() && r > 0f) return r.coerceIn(0.2f, 5.0f)
        }
        val fb = if (fallback.isFinite() && fallback > 0f) fallback else DEFAULT_ASPECT
        return fb.coerceIn(0.2f, 5.0f)
    }

    data class Size(val width: Float, val height: Float)

    data class FitRect(
        val offsetX: Float,
        val offsetY: Float,
        val drawnW: Float,
        val drawnH: Float,
    )

    /** Exact ContentScale.Fit rendered rectangle inside integer PointerInputScope container (0.000px drift). */
    fun computeContentFitRect(
        contentW: Float,
        contentH: Float,
        containerW: Float,
        containerH: Float,
    ): FitRect {
        val cw = contentW.takeIf { it.isFinite() && it > 0f } ?: 1f
        val ch = contentH.takeIf { it.isFinite() && it > 0f } ?: 1f
        val bw = containerW.takeIf { it.isFinite() && it > 0f } ?: 1f
        val bh = containerH.takeIf { it.isFinite() && it > 0f } ?: 1f
        val scale = minOf(bw / cw, bh / ch)
        val dw = (cw * scale).coerceAtLeast(1f)
        val dh = (ch * scale).coerceAtLeast(1f)
        return FitRect(
            offsetX = (bw - dw) * 0.5f,
            offsetY = (bh - dh) * 0.5f,
            drawnW = dw,
            drawnH = dh,
        )
    }

    /**
     * Maps local viewport touch `(x, y)` inside container `(containerW x containerH)` rendering
     * `(contentW x contentH)` via `ContentScale.Fit` to normalized `[0f..1f]` coordinates.
     * - Initial `DOWN`/`POINTER_DOWN`: pass `requireInside = true` (rejects taps on dark letterbox pillars!).
     * - Active `MOVE`/`UP`: pass `requireInside = false` (clamps cleanly so joysticks hold 100% deflection at edges!).
     */
    fun mapViewportTouchToFraction(
        x: Float,
        y: Float,
        contentW: Float,
        contentH: Float,
        containerW: Float,
        containerH: Float,
        requireInside: Boolean,
    ): Pair<Float, Float>? {
        if (!x.isFinite() || !y.isFinite()) return null
        if (!contentW.isFinite() || !contentH.isFinite() || contentW <= 0f || contentH <= 0f) return null
        if (!containerW.isFinite() || !containerH.isFinite() || containerW <= 0f || containerH <= 0f) return null
        val r = computeContentFitRect(contentW, contentH, containerW, containerH)
        if (requireInside) {
            if (x < r.offsetX || x > r.offsetX + r.drawnW || y < r.offsetY || y > r.offsetY + r.drawnH) {
                return null
            }
        }
        val fx = ((x - r.offsetX) / r.drawnW).coerceIn(0f, 1f)
        val fy = ((y - r.offsetY) / r.drawnH).coerceIn(0f, 1f)
        return fx to fy
    }

    /** Exact scale ceiling where card reaches availableWidth or availableHeight — eliminates zoom dead-zone hysteresis! */
    fun computeEffectiveMaxScale(
        baseWidthPx: Float,
        aspect: Float,
        availableWidth: Float,
        availableHeight: Float,
        inset: Float,
        chromeHeight: Float,
    ): Float {
        val ratio = (if (aspect.isFinite() && aspect > 0f) aspect else DEFAULT_ASPECT).coerceIn(0.2f, 5.0f)
        val availW = (if (availableWidth.isFinite()) availableWidth else 1f).coerceAtLeast(1f)
        val availH = (if (availableHeight.isFinite()) availableHeight else 1f).coerceAtLeast(1f)
        val safeInset = if (inset.isFinite()) inset.coerceAtLeast(0f) else 0f
        val safeChrome = (if (chromeHeight.isFinite()) chromeHeight else 0f)
            .coerceIn(0f, (availH - safeInset - 1f).coerceAtLeast(0f))
        val screenAvailH = (availH - safeChrome).coerceAtLeast(1f)
        val pad = min(safeInset, min(availW / 2f, screenAvailH / 2f))
        val maxContent = min(availW - pad, (screenAvailH - pad) / ratio).coerceAtLeast(0f)
        val maxOuterW = maxContent + pad
        if (!baseWidthPx.isFinite() || baseWidthPx <= 1f) return MIN_SCALE
        return (maxOuterW / baseWidthPx).coerceIn(MIN_SCALE, MAX_SCALE)
    }

    /**
     * Fits a card of requested outer [baseWidth] and inner `height / width` [aspect] (plus total
     * two-sided border [inset]) strictly inside `[availableWidth] x [availableHeight]`.
     */
    fun fit(
        baseWidth: Float,
        aspect: Float,
        availableWidth: Float,
        availableHeight: Float,
        inset: Float,
    ): Size {
        val ratio = (if (aspect.isFinite() && aspect > 0f) aspect else DEFAULT_ASPECT).coerceIn(0.2f, 5.0f)
        val width = (if (availableWidth.isFinite()) availableWidth else 1f).coerceAtLeast(1f)
        val height = (if (availableHeight.isFinite()) availableHeight else 1f).coerceAtLeast(1f)
        val safeInset = if (inset.isFinite()) inset.coerceAtLeast(0f) else 0f
        val padding = min(safeInset, min(width / 2f, height / 2f))
        val requestedContent = ((if (baseWidth.isFinite() && baseWidth > 0f) baseWidth else width) - padding)
            .coerceAtLeast(0.1f)
        val maxContent = min(width - padding, (height - padding) / ratio).coerceAtLeast(0f)
        val content = min(requestedContent, maxContent)
        return Size(content + padding, content * ratio + padding)
    }

    /**
     * Computes outer floating window dimensions accounting for non-frame chrome (header + dock)
     * and minimum readable chrome width while guaranteeing zero overflow beyond `[availableWidth] x [availableHeight]`.
     */
    fun computeWindowSize(
        requestedWidth: Float,
        aspect: Float,
        availableWidth: Float,
        availableHeight: Float,
        inset: Float,
        chromeHeight: Float = 0f,
        minWidth: Float = 0f,
    ): Size {
        val availW = (if (availableWidth.isFinite()) availableWidth else 1f).coerceAtLeast(1f)
        val availH = (if (availableHeight.isFinite()) availableHeight else 1f).coerceAtLeast(1f)
        val safeInset = if (inset.isFinite()) inset.coerceAtLeast(0f) else 0f
        val safeChrome = (if (chromeHeight.isFinite()) chromeHeight else 0f)
            .coerceIn(0f, (availH - safeInset - 1f).coerceAtLeast(0f))
        val screenAvailH = (availH - safeChrome).coerceAtLeast(1f)
        val fitted = fit(
            baseWidth = requestedWidth,
            aspect = aspect,
            availableWidth = availW,
            availableHeight = screenAvailH,
            inset = inset,
        )
        val floorW = (if (minWidth.isFinite()) minWidth else 0f).coerceIn(0f, availW)
        val finalW = maxOf(fitted.width, floorW).coerceAtMost(availW)
        val finalH = (fitted.height + safeChrome).coerceAtMost(availH)
        return Size(finalW, finalH)
    }

    /** Pure pixel/float exact fitted size of `frameW x frameH` inside `innerW x innerH` with zero stretch/crop. */
    fun fittedFrameSizePx(frameW: Int, frameH: Int, innerW: Float, innerH: Float): Size {
        if (!innerW.isFinite() || !innerH.isFinite() || innerW <= 0f || innerH <= 0f) {
            return Size(0f, 0f)
        }
        if (frameW <= 0 || frameH <= 0) return Size(innerW, innerH)
        val a = frameW.toFloat() / frameH.toFloat()
        if (!a.isFinite() || a <= 0f) return Size(innerW, innerH)
        return if (innerW / a <= innerH) {
            Size(innerW, (innerW / a).coerceIn(0f, innerH))
        } else {
            Size((innerH * a).coerceIn(0f, innerW), innerH)
        }
    }

    /** Exact size of a `frameW x frameH` bitmap fitted inside `innerW x innerH` with zero crop/stretch. */
    fun fittedFrameSize(frameW: Int, frameH: Int, innerW: Dp, innerH: Dp): Pair<Dp, Dp> {
        if (innerW <= 0.dp || innerH <= 0.dp) return 0.dp to 0.dp
        if (frameW <= 0 || frameH <= 0) return innerW to innerH
        val fitted = fittedFrameSizePx(frameW, frameH, innerW.value, innerH.value)
        return fitted.width.dp.coerceAtMost(innerW) to fitted.height.dp.coerceAtMost(innerH)
    }

    /**
     * Maps a local touch point `(x, y)` inside the fitted `boxWidth x boxHeight` frame box
     * to normalized `0f..1f` virtual display coordinates, or `null` if the box is degenerate.
     */
    fun normalizeTouch(x: Float, y: Float, boxWidth: Float, boxHeight: Float): Pair<Float, Float>? {
        if (!x.isFinite() || !y.isFinite() || !boxWidth.isFinite() || !boxHeight.isFinite()) return null
        if (boxWidth <= 0f || boxHeight <= 0f) return null
        return (x / boxWidth).coerceIn(0f, 1f) to (y / boxHeight).coerceIn(0f, 1f)
    }
}
