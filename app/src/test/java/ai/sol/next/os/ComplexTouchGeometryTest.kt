/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */
package ai.sol.next.os

import ai.sol.next.bg.SolTouchTimeline
import ai.sol.next.core.agent.TouchFit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot

class ComplexTouchGeometryTest {

    @Test
    fun `minimum jerk is smooth monotonic with zero endpoint velocity`() {
        assertEquals(0f, ComplexTouchGeometry.minimumJerk(0f), 1e-6f)
        assertEquals(0.5f, ComplexTouchGeometry.minimumJerk(0.5f), 1e-6f)
        assertEquals(1f, ComplexTouchGeometry.minimumJerk(1f), 1e-6f)

        var prev = -1f
        for (i in 0..100) {
            val u = i / 100f
            val v = ComplexTouchGeometry.minimumJerk(u)
            assertTrue("Must be non-decreasing at u=$u", v >= prev)
            prev = v
        }
        // Zero start/end slope: step from u=0->0.02 and 0.98->1.0 must be tiny compared to center u=0.49->0.51
        val startSlope = ComplexTouchGeometry.minimumJerk(0.02f) - ComplexTouchGeometry.minimumJerk(0f)
        val midSlope = ComplexTouchGeometry.minimumJerk(0.51f) - ComplexTouchGeometry.minimumJerk(0.49f)
        val endSlope = ComplexTouchGeometry.minimumJerk(1f) - ComplexTouchGeometry.minimumJerk(0.98f)
        assertTrue("Start slope ($startSlope) must be << mid slope ($midSlope)", startSlope < midSlope * 0.01f)
        assertTrue("End slope ($endSlope) must be << mid slope ($midSlope)", endSlope < midSlope * 0.01f)
    }

    @Test
    fun `pinch preserves exact requested scale and symmetric center even near edges`() {
        val w = 1080
        val h = 2400

        // Center zoom-in 2.0x
        val zoomIn = checkNotNull(
            ComplexTouchGeometry.buildPinchPlan(
                cx = 540f, cy = 1200f, width = w, height = h,
                requestedScale = 2.0f, durationMs = 320L,
            ),
        )
        assertEquals(2.0f, zoomIn.effectiveScale, 0.01f)
        assertEquals(540f, (zoomIn.finger0.first().x + zoomIn.finger1.first().x) / 2f, 0.5f)
        assertEquals(1200f, (zoomIn.finger0.first().y + zoomIn.finger1.first().y) / 2f, 0.5f)
        assertEquals(540f, (zoomIn.finger0.last().x + zoomIn.finger1.last().x) / 2f, 0.5f)
        assertEquals(1200f, (zoomIn.finger0.last().y + zoomIn.finger1.last().y) / 2f, 0.5f)

        // Center zoom-out 0.55x (no arbitrary 0.72x distortion!)
        val zoomOut = checkNotNull(
            ComplexTouchGeometry.buildPinchPlan(
                cx = 540f, cy = 1200f, width = w, height = h,
                requestedScale = 0.55f, durationMs = 300L,
            ),
        )
        assertEquals(0.55f, zoomOut.effectiveScale, 0.01f)

        // Near-edge pinch at (140, 220): must remain symmetric & inside screen bounds
        val edgePinch = checkNotNull(
            ComplexTouchGeometry.buildPinchPlan(
                cx = 140f, cy = 220f, width = w, height = h,
                requestedScale = 1.8f, durationMs = 300L,
            ),
        )
        assertEquals(1.8f, edgePinch.effectiveScale, 0.02f)
        for (pt in edgePinch.finger0 + edgePinch.finger1) {
            assertTrue("x=${pt.x} must stay inside [0, ${w - 1}]", pt.x in 0f..(w - 1).toFloat())
            assertTrue("y=${pt.y} must stay inside [0, ${h - 1}]", pt.y in 0f..(h - 1).toFloat())
        }
        assertEquals(140f, (edgePinch.finger0.last().x + edgePinch.finger1.last().x) / 2f, 0.5f)
        assertEquals(220f, (edgePinch.finger0.last().y + edgePinch.finger1.last().y) / 2f, 0.5f)

        // Must encode/decode cleanly in SolTouchTimeline with strictly increasing timestamps
        val paths = listOf(
            SolTouchTimeline.Path(zoomIn.finger0.map { SolTouchTimeline.Point(it.x, it.y, it.atMs) }),
            SolTouchTimeline.Path(zoomIn.finger1.map { SolTouchTimeline.Point(it.x, it.y, it.atMs) }),
        )
        val encoded = SolTouchTimeline.encode(SolTouchTimeline.Plan(0, paths))
        assertNotNull("Pinch timeline must encode cleanly", encoded)
        assertEquals(2, SolTouchTimeline.decode(encoded!!)!!.paths.size)
    }

    @Test
    fun `densify follows nonlinear TPS warp surface across long drag without dropping vertices`() {
        val w = 1080f
        val h = 2400f
        // Construct a realistic nonlinear barrel warp: zero offset at corners, +24px x-bow in middle
        fun trueWarp(x: Float, y: Float): Pair<Float, Float> {
            val nx = x / w
            val ny = y / h
            val bowX = 24f * (4f * nx * (1f - nx))
            val bowY = -18f * (4f * ny * (1f - ny))
            return (x + bowX) to (y + bowY)
        }
        val samples = buildList {
            for (gx in listOf(0.08f, 0.28f, 0.50f, 0.72f, 0.92f)) {
                for (gy in listOf(0.08f, 0.28f, 0.50f, 0.72f, 0.92f)) {
                    val rx = gx * w
                    val ry = gy * h
                    val (tx, ty) = trueWarp(rx, ry)
                    add(TouchFit.Sample(rx, ry, tx, ty))
                }
            }
        }
        val tps = TouchFit.fit(samples, density = 3f)
        assertTrue("TPS fit must be accepted (${tps.reason})", tps.accepted)

        // Long horizontal drag across the center of the screen (2 raw endpoints!)
        val raw = listOf(
            ComplexTouchGeometry.TimedPoint(90f, 1200f, 0L),
            ComplexTouchGeometry.TimedPoint(990f, 1200f, 400L),
        )
        val densified = ComplexTouchGeometry.densifyAndCalibrateTimedPath(
            rawPoints = raw,
            maxSegmentPx = 84f,
            maxPoints = 512,
        ) { rx, ry ->
            TouchFit.correct(tps, rx, ry)
        }

        // Must have subdivided into multiple intermediate waypoints with strictly monotonic timestamps
        assertTrue("Expected densified intermediate waypoints, got ${densified.size}", densified.size >= 8)
        assertEquals(0L, densified.first().atMs)
        assertEquals(400L, densified.last().atMs)
        assertTrue(densified.zipWithNext().all { (a, b) -> a.atMs < b.atMs })

        // Midpoint at t=200ms must hug the nonlinear TPS warp (+24px bow) instead of naive linear endpoint chord!
        val timelinePath = SolTouchTimeline.Path(densified.map { SolTouchTimeline.Point(it.x, it.y, it.atMs) })
        val mid = timelinePath.at(200L)
        val expectedMid = trueWarp(540f, 1200f)
        val errPx = hypot((mid.x - expectedMid.first).toDouble(), (mid.y - expectedMid.second).toDouble())
        assertTrue("Midpoint should track nonlinear TPS surface within 3px (err=$errPx)", errPx < 3.0)
    }

    @Test
    fun `joystick trajectory uses smooth minimum-jerk push and exact calibrated rim hold`() {
        val traj = ComplexTouchGeometry.buildJoystickTrajectory(
            x0 = 200f, y0 = 800f, x1 = 320f, y1 = 740f,
            holdMs = 600L, maxX = 1079f, maxY = 2399f,
        ) { rx, ry -> (rx + 5f) to (ry - 3f) }

        assertTrue(traj.size >= 10)
        assertEquals(0L, traj.first().atMs)
        assertEquals(600L, traj.last().atMs)
        assertTrue(traj.zipWithNext().all { (a, b) -> a.atMs < b.atMs })
        // Calibrated anchor & steady calibrated rim hold
        assertEquals(205f, traj.first().x, 1e-4f)
        assertEquals(797f, traj.first().y, 1e-4f)
        assertEquals(325f, traj.last().x, 1e-4f)
        assertEquals(737f, traj.last().y, 1e-4f)
        // Last several hold frames must stay dead-still on the calibrated rim (0px drift)
        for (pt in traj.takeLast(5)) {
            assertTrue(abs(pt.x - 325f) < 1e-4f && abs(pt.y - 737f) < 1e-4f)
        }
        // Encodes cleanly in SolTouchTimeline
        val path = SolTouchTimeline.Path(traj.map { SolTouchTimeline.Point(it.x, it.y, it.atMs) })
        assertNotNull(SolTouchTimeline.encode(SolTouchTimeline.Plan(0, listOf(path))))
    }
}
