/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.pow

/**
 * Critically-damped spring & velocity-projected 4-corner magnetic snapping physics
 * for the floating Background Virtual Phone PiP window.
 *
 * Units are pixels and seconds (pure math, UI-independent and directly unit-testable):
 * - Release projects resting position from fling velocity (exponential deceleration 0.998/ms).
 * - Settles via sub-stepped critically-damped spring (`response = 0.4f`, `dampingRatio = 1f`):
 *   zero bounce, frame-rate independent across 60/90/120Hz, preserves release velocity seamlessly,
 *   and is interruptible mid-flight.
 */
object SolPipPhysics {
    enum class Corner { TopStart, TopEnd, BottomStart, BottomEnd }

    /** Default non-intrusive resting anchor in the bottom-right safe zone above composer & mode pills. */
    val DEFAULT_CORNER: Corner = Corner.BottomEnd

    data class Bounds(
        val width: Float,
        val height: Float,
        val pipWidth: Float,
        val pipHeight: Float,
        val margin: Float,
        val top: Float,
        val bottom: Float,
        val left: Float = 0f,
        val right: Float = 0f,
    ) {
        private fun axisRanges(): FloatArray {
            val safeMargin = if (margin.isFinite()) margin.coerceAtLeast(0f) else 0f
            val safeLeft = if (left.isFinite()) left.coerceAtLeast(0f) else 0f
            val safeRight = if (right.isFinite()) right.coerceAtLeast(0f) else 0f
            val safeTop = if (top.isFinite()) top.coerceAtLeast(0f) else 0f
            val safeBottom = if (bottom.isFinite()) bottom.coerceAtLeast(0f) else 0f
            val safeW = if (width.isFinite()) width.coerceAtLeast(0f) else 0f
            val safeH = if (height.isFinite()) height.coerceAtLeast(0f) else 0f
            val safePipW = if (pipWidth.isFinite()) pipWidth.coerceAtLeast(0f) else 0f
            val safePipH = if (pipHeight.isFinite()) pipHeight.coerceAtLeast(0f) else 0f
            val loX = safeLeft + safeMargin
            val hiX = maxOf(loX, safeW - safePipW - safeRight - safeMargin)
            val loY = safeTop + safeMargin
            val hiY = maxOf(loY, safeH - safePipH - safeBottom - safeMargin)
            return floatArrayOf(loX, hiX, loY, hiY)
        }

        /** Computes resting anchor for [c], clamping cleanly when space is tight (e.g. IME open or landscape). */
        fun position(c: Corner): Pair<Float, Float> {
            val r = axisRanges()
            val loX = r[0]
            val hiX = r[1]
            val upper = r[2]
            val lower = r[3]
            return when (c) {
                Corner.TopStart -> loX to upper
                Corner.TopEnd -> hiX to upper
                Corner.BottomStart -> loX to lower
                Corner.BottomEnd -> hiX to lower
            }
        }

        /** Clamps an arbitrary `(x, y)` offset strictly within valid on-screen bounds (eliminates off-screen drag debt). */
        fun clamp(x: Float, y: Float): Pair<Float, Float> {
            val r = axisRanges()
            val cx = if (x.isFinite()) x.coerceIn(r[0], r[1]) else r[0]
            val cy = if (y.isFinite()) y.coerceIn(r[2], r[3]) else r[2]
            return cx to cy
        }

        /** Computes default expanded centered anchor within 4-sided safe insets, strictly clamped on-screen. */
        fun centeredPosition(): Pair<Float, Float> {
            val safeLeft = if (left.isFinite()) left.coerceAtLeast(0f) else 0f
            val safeRight = if (right.isFinite()) right.coerceAtLeast(0f) else 0f
            val safeTop = if (top.isFinite()) top.coerceAtLeast(0f) else 0f
            val safeBottom = if (bottom.isFinite()) bottom.coerceAtLeast(0f) else 0f
            val safeW = if (width.isFinite()) width.coerceAtLeast(0f) else 0f
            val safeH = if (height.isFinite()) height.coerceAtLeast(0f) else 0f
            val safePipW = if (pipWidth.isFinite()) pipWidth.coerceAtLeast(0f) else 0f
            val safePipH = if (pipHeight.isFinite()) pipHeight.coerceAtLeast(0f) else 0f
            val rawX = safeLeft + ((safeW - safeLeft - safeRight) - safePipW) / 2f
            val rawY = safeTop + ((safeH - safeTop - safeBottom) - safePipH) / 2f
            return clamp(rawX, rawY)
        }
    }

    private const val DECELERATION = 0.998f
    private const val MAX_FLING_VELOCITY = 8_000f
    private const val MAX_DT = 0.064f
    private const val SUB_STEP_DT = 0.008f
    private const val REST_DISTANCE = 0.5f
    private const val REST_VELOCITY = 5f

    /** Interpolates vertical insets smoothly between collapsed (clearing top bar & composer) and expanded (safe system bars). */
    fun restingInsets(
        collapsedTop: Float,
        collapsedBottom: Float,
        safeTop: Float,
        safeBottom: Float,
        collapsedShare: Float,
    ): Pair<Float, Float> {
        val s = (if (collapsedShare.isFinite()) collapsedShare else 1f).coerceIn(0f, 1f)
        val st = if (safeTop.isFinite()) safeTop else 0f
        val sb = if (safeBottom.isFinite()) safeBottom else 0f
        val ct = if (collapsedTop.isFinite()) collapsedTop else st
        val cb = if (collapsedBottom.isFinite()) collapsedBottom else sb
        fun lerp(safe: Float, collapsed: Float): Float = safe + (collapsed - safe) * s
        return lerp(st, ct) to lerp(sb, cb)
    }

    /** Clamps raw fling velocity (px/s) to a physical bound and guards against NaN/Infinity spikes. */
    fun clampVelocity(velocity: Float): Float =
        if (velocity.isFinite()) velocity.coerceIn(-MAX_FLING_VELOCITY, MAX_FLING_VELOCITY) else 0f

    /** Distance (px) projected from fling [velocity] (px/s) under exponential friction. */
    fun project(velocity: Float): Float =
        (clampVelocity(velocity) / 1000f) * DECELERATION / (1f - DECELERATION)

    /** Picks the nearest resting corner given release position and velocity. */
    fun snapCorner(x: Float, y: Float, vx: Float, vy: Float, bounds: Bounds): Corner {
        val (clampedX, clampedY) = bounds.clamp(x, y)
        val sx = if (x.isFinite()) x else clampedX
        val sy = if (y.isFinite()) y else clampedY
        val px = sx + project(vx)
        val py = sy + project(vy)
        return Corner.entries.minBy { c ->
            val (cx, cy) = bounds.position(c)
            hypot(cx - px, cy - py)
        }
    }

    data class Motion(val position: Float, val velocity: Float)

    class Spring(response: Float = 0.4f, dampingRatio: Float = 1f) {
        private val safeResponse = (if (response.isFinite()) response else 0.4f).coerceAtLeast(0.05f)
        private val safeDampingRatio = (if (dampingRatio.isFinite()) dampingRatio else 1f).coerceAtLeast(0f)
        private val stiffness = (2.0 * PI / safeResponse).pow(2).toFloat()
        private val damping = (4.0 * PI * safeDampingRatio / safeResponse).toFloat()

        /** Advances 1D critically-damped spring via sub-stepped semi-implicit Euler (`<= 8ms` slices). */
        fun step(m: Motion, target: Float, dt: Float): Motion {
            val safeTarget = if (target.isFinite()) target else 0f
            var pos = if (m.position.isFinite()) m.position else safeTarget
            var vel = if (m.velocity.isFinite()) m.velocity else 0f
            var remaining = (if (dt.isFinite()) dt else 0f).coerceIn(0f, MAX_DT)
            while (remaining > 0f) {
                val h = min(remaining, SUB_STEP_DT)
                vel += (-stiffness * (pos - safeTarget) - damping * vel) * h
                pos += vel * h
                remaining -= h
            }
            return Motion(pos, vel)
        }

        fun settled(m: Motion, target: Float): Boolean {
            if (!m.position.isFinite() || !m.velocity.isFinite() || !target.isFinite()) return true
            return abs(m.position - target) < REST_DISTANCE && abs(m.velocity) < REST_VELOCITY
        }
    }
}
