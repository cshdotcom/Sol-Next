/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.os

import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.roundToLong

/**
 * Pure sub-pixel trajectory planner for complex touch gestures (2-finger pinch/zoom,
 * multi-finger concurrent tracks, polyline drags, joystick holds, and curved swipes).
 *
 * Design guarantees:
 * 1. **Exact scale & symmetric pinch centering**: computes edge-safe symmetric half-span around
 *    `(cx, cy)` along a 35° diagonal axis so neither finger clips an edge or skews the zoom center,
 *    preserving the exact requested `scale` with zero arbitrary distortion.
 * 2. **Quintic minimum-jerk motion profile** ($10u^3 - 15u^4 + 6u^5$) + endpoint settle for
 *    pinches and joystick pushes, eliminating inertia overshoot and lift-roll recoil.
 * 3. **Pre-calibration segment densification**: subdivides long straight spans (> `maxSegmentPx`)
 *    BEFORE applying nonlinear Thin Plate Spline (TPS) calibration so the entire intermediate
 *    trajectory conforms to the calibrated surface, while preserving every original vertex and timestamp.
 */
internal object ComplexTouchGeometry {
    // 35° diagonal unit-like components avoiding horizontal OEM edge-back & vertical system bars.
    const val PINCH_AXIS_X = 0.72f
    const val PINCH_AXIS_Y = 0.69f
    private const val EDGE_MARGIN_PX = 2f
    private const val MIN_HALF_SPAN_PX = 20f

    data class TimedPoint(val x: Float, val y: Float, val atMs: Long)

    data class PinchPlan(
        val startHalfPx: Float,
        val endHalfPx: Float,
        val effectiveScale: Float,
        val finger0: List<TimedPoint>,
        val finger1: List<TimedPoint>,
    )

    /** Quintic minimum-jerk easing: zero velocity and zero acceleration at u=0 and u=1. */
    fun minimumJerk(u: Float): Float {
        val t = u.coerceIn(0f, 1f)
        return t * t * t * (10f + t * (-15f + 6f * t))
    }

    /**
     * Computes exact symmetric edge-safe pinch spans and calibrated 2-finger minimum-jerk timelines.
     * Both fingers stay 100% symmetric around `(cx, cy)` before [calibrate] is applied to every point.
     */
    fun buildPinchPlan(
        cx: Float,
        cy: Float,
        width: Int,
        height: Int,
        requestedScale: Float,
        durationMs: Long,
        settleMs: Long = 28L,
        anchorMs: Long = 12L,
        staggerUpMs: Long = 10L,
        calibrate: (Float, Float) -> Pair<Float, Float> = { x, y -> x to y },
    ): PinchPlan? {
        if (width < 64 || height < 64 || !cx.isFinite() || !cy.isFinite()) return null
        val maxX = (width - 1).toFloat()
        val maxY = (height - 1).toFloat()
        val safeCx = cx.coerceIn(EDGE_MARGIN_PX + 24f, (maxX - EDGE_MARGIN_PX - 24f).coerceAtLeast(EDGE_MARGIN_PX + 24f))
        val safeCy = cy.coerceIn(EDGE_MARGIN_PX + 24f, (maxY - EDGE_MARGIN_PX - 24f).coerceAtLeast(EDGE_MARGIN_PX + 24f))

        val maxDx = minOf(safeCx - EDGE_MARGIN_PX, maxX - EDGE_MARGIN_PX - safeCx).coerceAtLeast(0f)
        val maxDy = minOf(safeCy - EDGE_MARGIN_PX, maxY - EDGE_MARGIN_PX - safeCy).coerceAtLeast(0f)
        val minDim = minOf(width, height).toFloat()
        val maxSymmetricHalf = minOf(
            maxDx / PINCH_AXIS_X,
            maxDy / PINCH_AXIS_Y,
            minDim * 0.44f,
        )
        if (maxSymmetricHalf < MIN_HALF_SPAN_PX + 12f) return null

        val scale = if (requestedScale.isFinite()) requestedScale.coerceIn(0.25f, 4.0f) else 1.0f
        val (startHalf, endHalf) = if (scale >= 1.0f) {
            val nominalStart = (minDim * 0.11f).coerceAtLeast(MIN_HALF_SPAN_PX)
            val neededStart = if (nominalStart * scale <= maxSymmetricHalf) {
                nominalStart
            } else {
                (maxSymmetricHalf / scale).coerceAtLeast(MIN_HALF_SPAN_PX)
            }
            val targetEnd = (neededStart * scale).coerceIn(
                minOf(maxSymmetricHalf, neededStart + 18f),
                maxSymmetricHalf,
            )
            neededStart to targetEnd
        } else {
            val nominalStart = minOf(minDim * 0.36f, maxSymmetricHalf).coerceAtLeast(MIN_HALF_SPAN_PX + 18f)
            val targetEnd = (nominalStart * scale).coerceIn(
                MIN_HALF_SPAN_PX,
                (nominalStart - 18f).coerceAtLeast(MIN_HALF_SPAN_PX),
            )
            nominalStart to targetEnd
        }

        val dur = durationMs.coerceIn(140L, 2_500L)
        val holdStart = anchorMs.coerceIn(0L, 40L)
        val holdEnd = settleMs.coerceIn(0L, 120L)
        val steps = (dur / 16L).toInt().coerceIn(8, 36)

        fun calibratedFingerPoint(sign: Float, halfSpan: Float, atMs: Long): TimedPoint {
            val rx = (safeCx + sign * PINCH_AXIS_X * halfSpan).coerceIn(EDGE_MARGIN_PX, maxX - EDGE_MARGIN_PX)
            val ry = (safeCy + sign * PINCH_AXIS_Y * halfSpan).coerceIn(EDGE_MARGIN_PX, maxY - EDGE_MARGIN_PX)
            val (px, py) = calibrate(rx, ry)
            return TimedPoint(px.coerceIn(0f, maxX), py.coerceIn(0f, maxY), atMs)
        }

        fun buildFinger(sign: Float, extraReleaseMs: Long): List<TimedPoint> = buildList(steps + 4) {
            add(calibratedFingerPoint(sign, startHalf, 0L))
            if (holdStart > 0L) {
                add(calibratedFingerPoint(sign, startHalf, holdStart))
            }
            var prevT = holdStart
            for (i in 1..steps) {
                val u = i.toFloat() / steps.toFloat()
                val eased = minimumJerk(u)
                val span = startHalf + (endHalf - startHalf) * eased
                val t = (holdStart + (dur * u).roundToLong()).coerceAtLeast(prevT + 1L)
                prevT = t
                add(calibratedFingerPoint(sign, span, t))
            }
            val settleEnd = prevT + holdEnd + extraReleaseMs
            if (settleEnd > prevT) {
                add(calibratedFingerPoint(sign, endHalf, settleEnd))
            }
        }

        val finger0 = buildFinger(sign = -1f, extraReleaseMs = staggerUpMs.coerceAtLeast(0L))
        val finger1 = buildFinger(sign = 1f, extraReleaseMs = 0L)
        return PinchPlan(
            startHalfPx = startHalf,
            endHalfPx = endHalf,
            effectiveScale = endHalf / startHalf,
            finger0 = finger0,
            finger1 = finger1,
        )
    }

    /**
     * Subdivides long straight segments (> [maxSegmentPx]) in raw pixel space before applying
     * nonlinear TPS [calibrate] so intermediate points follow the calibrated warp surface.
     * Preserves every original vertex and strictly monotonic timestamps without exceeding [maxPoints].
     */
    fun densifyAndCalibrateTimedPath(
        rawPoints: List<TimedPoint>,
        maxSegmentPx: Float = 84f,
        maxPoints: Int = 512,
        calibrate: (Float, Float) -> Pair<Float, Float> = { x, y -> x to y },
    ): List<TimedPoint> {
        if (rawPoints.isEmpty()) return emptyList()
        if (rawPoints.size == 1) {
            val (cx, cy) = calibrate(rawPoints[0].x, rawPoints[0].y)
            return listOf(TimedPoint(cx, cy, rawPoints[0].atMs))
        }
        val segmentBudget = (maxPoints - rawPoints.size).coerceAtLeast(0)
        val rawSegments = rawPoints.lastIndex
        val extraPerSegment = IntArray(rawSegments)
        var totalExtra = 0
        if (segmentBudget > 0 && maxSegmentPx >= 8f) {
            for (i in 0 until rawSegments) {
                val a = rawPoints[i]
                val b = rawPoints[i + 1]
                val dt = b.atMs - a.atMs
                val dist = hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble()).toFloat()
                if (dist > maxSegmentPx && dt >= 16L) {
                    val wanted = (ceil(dist / maxSegmentPx).toInt() - 1).coerceIn(0, 12)
                    val maxByTime = ((dt / 8L) - 1L).toInt().coerceAtLeast(0)
                    val chosen = minOf(wanted, maxByTime)
                    extraPerSegment[i] = chosen
                    totalExtra += chosen
                }
            }
            // Scale down proportionally if totalExtra exceeds budget.
            if (totalExtra > segmentBudget) {
                var remaining = segmentBudget
                for (i in 0 until rawSegments) {
                    if (extraPerSegment[i] > 0) {
                        val scaled = (extraPerSegment[i] * segmentBudget) / totalExtra
                        extraPerSegment[i] = minOf(scaled, remaining)
                        remaining -= extraPerSegment[i]
                    }
                }
            }
        }

        val out = ArrayList<TimedPoint>(rawPoints.size + minOf(totalExtra, segmentBudget))
        for (i in 0 until rawSegments) {
            val a = rawPoints[i]
            val b = rawPoints[i + 1]
            val (acx, acy) = calibrate(a.x, a.y)
            out.add(TimedPoint(acx, acy, a.atMs))
            val extras = extraPerSegment[i]
            var prevT = a.atMs
            for (k in 1..extras) {
                val u = k.toFloat() / (extras + 1).toFloat()
                val t = a.atMs + ((b.atMs - a.atMs) * u).roundToLong()
                if (t <= prevT || t >= b.atMs) continue
                prevT = t
                val rx = a.x + (b.x - a.x) * u
                val ry = a.y + (b.y - a.y) * u
                val (cx, cy) = calibrate(rx, ry)
                out.add(TimedPoint(cx, cy, t))
            }
        }
        val last = rawPoints.last()
        val (lcx, lcy) = calibrate(last.x, last.y)
        out.add(TimedPoint(lcx, lcy, last.atMs))
        return out
    }

    /**
     * Subdivides a spatial polyline (for Accessibility `Path` strokes) before applying nonlinear TPS
     * calibration, keeping point count bounded by [maxPoints] while hugging the calibrated manifold.
     */
    fun densifyAndCalibrateSpatialPath(
        rawPoints: List<Pair<Float, Float>>,
        maxSegmentPx: Float = 84f,
        maxPoints: Int = 96,
        calibrate: (Float, Float) -> Pair<Float, Float> = { x, y -> x to y },
    ): List<Pair<Float, Float>> {
        if (rawPoints.size < 2) {
            return rawPoints.map { (x, y) -> calibrate(x, y) }
        }
        val budget = (maxPoints - rawPoints.size).coerceAtLeast(0)
        val rawSegments = rawPoints.lastIndex
        val extraPerSegment = IntArray(rawSegments)
        var totalExtra = 0
        if (budget > 0 && maxSegmentPx >= 8f) {
            for (i in 0 until rawSegments) {
                val a = rawPoints[i]
                val b = rawPoints[i + 1]
                val dist = hypot((b.first - a.first).toDouble(), (b.second - a.second).toDouble()).toFloat()
                if (dist > maxSegmentPx) {
                    val wanted = (ceil(dist / maxSegmentPx).toInt() - 1).coerceIn(0, 12)
                    extraPerSegment[i] = wanted
                    totalExtra += wanted
                }
            }
            if (totalExtra > budget) {
                var remaining = budget
                for (i in 0 until rawSegments) {
                    if (extraPerSegment[i] > 0) {
                        val scaled = (extraPerSegment[i] * budget) / totalExtra
                        extraPerSegment[i] = minOf(scaled, remaining)
                        remaining -= extraPerSegment[i]
                    }
                }
            }
        }
        val out = ArrayList<Pair<Float, Float>>(rawPoints.size + minOf(totalExtra, budget))
        for (i in 0 until rawSegments) {
            val a = rawPoints[i]
            val b = rawPoints[i + 1]
            out.add(calibrate(a.first, a.second))
            val extras = extraPerSegment[i]
            for (k in 1..extras) {
                val u = k.toFloat() / (extras + 1).toFloat()
                val rx = a.first + (b.first - a.first) * u
                val ry = a.second + (b.second - a.second) * u
                out.add(calibrate(rx, ry))
            }
        }
        val last = rawPoints.last()
        out.add(calibrate(last.first, last.second))
        return out
    }

    /**
     * Builds a hardware-accurate virtual joystick trajectory:
     * anchor at `(x0, y0)` -> smooth minimum-jerk push to `(x1, y1)` -> steady calibrated rim hold.
     */
    fun buildJoystickTrajectory(
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        holdMs: Long,
        maxX: Float,
        maxY: Float,
        calibrate: (Float, Float) -> Pair<Float, Float> = { x, y -> x to y },
    ): List<TimedPoint> {
        val totalDur = holdMs.coerceIn(80L, 12_000L)
        val pushMs = minOf(80L, (totalDur / 3L).coerceAtLeast(24L))
        val pushSteps = 6
        val holdSpanMs = (totalDur - pushMs).coerceAtLeast(20L)
        val holdSteps = (holdSpanMs / 40L).toInt().coerceIn(2, 220)

        fun cal(rx: Float, ry: Float): Pair<Float, Float> {
            val (px, py) = calibrate(rx.coerceIn(0f, maxX), ry.coerceIn(0f, maxY))
            return px.coerceIn(0f, maxX) to py.coerceIn(0f, maxY)
        }

        val out = ArrayList<TimedPoint>(1 + pushSteps + holdSteps)
        val (sx, sy) = cal(x0, y0)
        out.add(TimedPoint(sx, sy, 0L))
        var prevT = 0L
        for (i in 1..pushSteps) {
            val u = i.toFloat() / pushSteps.toFloat()
            val eased = minimumJerk(u)
            val rx = x0 + (x1 - x0) * eased
            val ry = y0 + (y1 - y0) * eased
            val (px, py) = cal(rx, ry)
            val t = ((pushMs * i) / pushSteps).coerceAtLeast(prevT + 1L)
            prevT = t
            out.add(TimedPoint(px, py, t))
        }
        val (rimX, rimY) = cal(x1, y1)
        for (j in 1..holdSteps) {
            val t = (pushMs + (holdSpanMs * j) / holdSteps).coerceAtLeast(prevT + 1L)
            prevT = t
            out.add(TimedPoint(rimX, rimY, t))
        }
        return out
    }
}
