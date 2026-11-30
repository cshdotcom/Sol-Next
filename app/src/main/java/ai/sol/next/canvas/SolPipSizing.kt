/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.canvas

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
        val safeChrome = (if (chromeHeight.isFinite()) chromeHeight else 0f)
            .coerceIn(0f, (availH * 0.65f).coerceAtLeast(0f))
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
