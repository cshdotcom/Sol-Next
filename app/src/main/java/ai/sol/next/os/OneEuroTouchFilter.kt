/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import androidx.compose.ui.geometry.Offset
import kotlin.math.PI
import kotlin.math.hypot

/**
 * Per-pointer 2D Adaptive 1€ Filter (Casiez et al., CHI 2012) with stationary tap lift-roll guard.
 *
 * - **Zero lag on DOWN**: initial contact passes through verbatim.
 * - **Micro-jitter suppression when slow/stationary**: prevents fingertip wobble on small PiP buttons.
 * - **Low latency when moving fast**: adaptive cutoff scales linearly with speed in dp/s so swipes
 *   and game joysticks stay responsive at 60–120Hz.
 * - **Anti-lift-roll on UP**: for stationary taps (total travel below tap slop), ignores capacitive
 *   centroid roll during the final lift-off frame.
 */
internal class OneEuroTouchFilter(
    density: Float,
    private val minCutoffHz: Double = 2.2,
    private val beta: Double = 0.05,
    private val dCutoffHz: Double = 1.0,
    tapSlopDp: Float = 6f,
) {
    private val safeDensity: Double = density.takeIf { it.isFinite() && it > 0f }?.coerceIn(0.5f, 8f)?.toDouble() ?: 1.0
    private val tapSlopPx: Double = tapSlopDp.coerceAtLeast(1f) * safeDensity
    private val liftRollThresholdPx: Double = 1.5 * safeDensity

    private class Track(
        var x: Double,
        var y: Double,
        val downX: Double,
        val downY: Double,
        var dx: Double = 0.0,
        var dy: Double = 0.0,
        var lastTimeMs: Long,
        var maxTravelPx: Double = 0.0,
    )

    private val tracks = HashMap<Long, Track>(8)

    private fun alpha(cutoffHz: Double, dtSec: Double): Double {
        val tau = 1.0 / (2.0 * PI * cutoffHz.coerceAtLeast(0.01))
        return 1.0 / (1.0 + tau / dtSec)
    }

    fun down(pointerId: Long, point: Offset, timestampMs: Long): Offset {
        if (!point.x.isFinite() || !point.y.isFinite()) return point
        tracks[pointerId] = Track(
            x = point.x.toDouble(),
            y = point.y.toDouble(),
            downX = point.x.toDouble(),
            downY = point.y.toDouble(),
            lastTimeMs = timestampMs,
        )
        return point
    }

    fun move(pointerId: Long, point: Offset, timestampMs: Long): Offset {
        if (!point.x.isFinite() || !point.y.isFinite()) return point
        val tr = tracks[pointerId] ?: return down(pointerId, point, timestampMs)
        val rawX = point.x.toDouble()
        val rawY = point.y.toDouble()
        val travel = hypot(rawX - tr.downX, rawY - tr.downY)
        if (travel > tr.maxTravelPx) tr.maxTravelPx = travel

        val dtMs = timestampMs - tr.lastTimeMs
        if (dtMs <= 0L) {
            return Offset(tr.x.toFloat(), tr.y.toFloat())
        }
        val dtSec = (dtMs / 1000.0).coerceIn(0.001, 0.25)
        tr.lastTimeMs = timestampMs

        val vx = (rawX - tr.x) / dtSec
        val vy = (rawY - tr.y) / dtSec
        val aD = alpha(dCutoffHz, dtSec)
        tr.dx = aD * vx + (1.0 - aD) * tr.dx
        tr.dy = aD * vy + (1.0 - aD) * tr.dy

        val speedDp = hypot(tr.dx, tr.dy) / safeDensity
        val cutoff = minCutoffHz + beta * speedDp
        val a = alpha(cutoff, dtSec)
        tr.x = a * rawX + (1.0 - a) * tr.x
        tr.y = a * rawY + (1.0 - a) * tr.y
        return Offset(tr.x.toFloat(), tr.y.toFloat())
    }

    fun up(pointerId: Long, point: Offset, timestampMs: Long): Offset {
        val tr = tracks.remove(pointerId) ?: return point
        if (!point.x.isFinite() || !point.y.isFinite()) return Offset(tr.x.toFloat(), tr.y.toFloat())
        val rawX = point.x.toDouble()
        val rawY = point.y.toDouble()
        val liftShift = hypot(rawX - tr.x, rawY - tr.y)
        // Stationary tap anti-lift-roll: fingertip lifting off glass often shifts centroid on the final frame.
        if (tr.maxTravelPx < tapSlopPx && liftShift >= liftRollThresholdPx && liftShift <= tapSlopPx * 4.0) {
            return Offset(tr.x.toFloat(), tr.y.toFloat())
        }
        val dtMs = timestampMs - tr.lastTimeMs
        if (dtMs <= 0L) {
            return if (tr.maxTravelPx < tapSlopPx) Offset(tr.x.toFloat(), tr.y.toFloat()) else point
        }
        val dtSec = (dtMs / 1000.0).coerceIn(0.001, 0.25)
        val vx = (rawX - tr.x) / dtSec
        val vy = (rawY - tr.y) / dtSec
        val aD = alpha(dCutoffHz, dtSec)
        val dx = aD * vx + (1.0 - aD) * tr.dx
        val dy = aD * vy + (1.0 - aD) * tr.dy
        val speedDp = hypot(dx, dy) / safeDensity
        val a = alpha(minCutoffHz + beta * speedDp, dtSec)
        return Offset((a * rawX + (1.0 - a) * tr.x).toFloat(), (a * rawY + (1.0 - a) * tr.y).toFloat())
    }

    fun remove(pointerId: Long) {
        tracks.remove(pointerId)
    }

    fun clear() {
        tracks.clear()
    }
}
