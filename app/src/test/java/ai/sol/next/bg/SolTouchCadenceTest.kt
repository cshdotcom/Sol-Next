// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class SolTouchCadenceTest {
    @Test fun twoFingerMotionUsesTheDisplayClockAndHoldAddsNoMoves() {
        val paths = listOf(10f, 20f).map { y ->
            SolTouchTimeline.Path(listOf(
                SolTouchTimeline.Point(0f, y, 0), SolTouchTimeline.Point(500f, y, 500),
                SolTouchTimeline.Point(500f, y, 800)))
        }
        for (hz in listOf(60, 90, 120, 144)) {
            var clock = 0L
            val frames = mutableListOf<SolTouchTimeline.Event>()
            assertTrue(SolTouchTimeline.play(SolTouchTimeline.Plan(0, paths),
                { clock }, { clock += it }, { true }, hz) { frames.add(it) })
            val moves = frames.filter { it.kind == SolTouchTimeline.Kind.MOVE }
            assertEquals(hz / 2, moves.size)
            assertEquals(500L, moves.last().at)
            assertEquals(800L, clock)
            assertTrue(moves.all { it.fingers.map { f -> f.id } == listOf(0, 1) })
            assertEquals(2, frames.count { it.kind == SolTouchTimeline.Kind.UP })
        }
    }

    @Test fun lateWakeUsesFreshCoordinatesAndReturnsToTheSameGrid() {
        val plan = SolTouchTimeline.stroke(intArrayOf(0, 100), intArrayOf(0, 0),
            longArrayOf(0, 100))!!
        var clock = 0L
        val moves = mutableListOf<SolTouchTimeline.Event>()
        assertTrue(SolTouchTimeline.play(plan, { clock }, { delay ->
            clock += delay
            if (clock == 17L) clock += 5L
        }, { true }, 60) {
            if (it.kind == SolTouchTimeline.Kind.MOVE) moves.add(it)
            true
        })
        assertEquals(listOf(22L, 33L, 50L, 67L, 83L), moves.map { it.at })
        assertEquals(22f, moves.first().fingers.single().point.x, 0.0001f)
        assertEquals(100L, clock)
    }

    @Test fun aSecondFingerBoundarySupersedesStaleSharedInterpolation() {
        val first = SolTouchTimeline.Path(listOf(SolTouchTimeline.Point(0f, 1f, 0),
            SolTouchTimeline.Point(100f, 1f, 100)))
        val second = SolTouchTimeline.Path(listOf(SolTouchTimeline.Point(4f, 2f, 26),
            SolTouchTimeline.Point(4f, 2f, 80)))
        var clock = 0L
        val frames = mutableListOf<SolTouchTimeline.Event>()
        assertTrue(SolTouchTimeline.play(SolTouchTimeline.Plan(0, listOf(first, second)),
            { clock }, { delay ->
                clock += delay
                if (clock == 17L) clock += 9L
            }, { true }, 60) { frames.add(it) })
        assertEquals(SolTouchTimeline.Kind.DOWN, frames[1].kind)
        assertEquals(26L, frames[1].at)
        assertEquals(26f, frames[1].fingers.first().point.x, 0.0001f)
        assertEquals(100L, clock)
    }

    @Test fun vsyncChangesOnlyInterpolationAndNeverDelaysRelease() {
        val ns = 1_000_000L
        val start = 5_000L * ns
        val plan = SolTouchTimeline.stroke(intArrayOf(10, 500, 900), intArrayOf(9, 5, 7),
            longArrayOf(0, 500, 1000))!!
        for (hz in listOf(60, 90, 120, 144)) {
            val period = 1_000_000_000L / hz
            var clock = start
            val events = mutableMapOf<Long, Long>()
            assertTrue(SolTouchTimeline.playTimed(plan, { clock }, { clock += it }, { true },
                hz, false, true, { start }) {
                events[it.at] = clock - start
                true
            })
            assertEquals(0L, events.getValue(0L))
            assertEquals(period + period / 3, events.values.elementAt(1))
            assertEquals(500 * ns, events.getValue(500L))
            assertEquals(1000 * ns, events.getValue(1000L))
            assertTrue(events.values.zipWithNext().all { (a,b) -> a < b })
        }
    }

    @Test fun missingOrStaleFrameHintDoesNotBlockAndRevocationCancels() {
        val plan = SolTouchTimeline.stroke(intArrayOf(1, 300), intArrayOf(4, 70), longArrayOf(0, 800))!!
        val start = 2_000_000_000L
        for (hint in listOf(0L, start - 101_000_000L, start + 100_000_000L)) {
            var clock = start
            val events = mutableListOf<SolTouchTimeline.Kind>()
            assertFalse(SolTouchTimeline.playTimed(plan, { clock }, { clock += it },
                { clock - start < 30_000_000L }, 144, false, true, { hint }) {
                if (it.kind != SolTouchTimeline.Kind.CANCEL)
                    assertEquals(it.at * 1_000_000L, clock - start)
                events.add(it.kind)
            })
            assertEquals(SolTouchTimeline.Kind.DOWN, events.first())
            assertEquals(SolTouchTimeline.Kind.CANCEL, events.last())
            assertEquals(1, events.count { it == SolTouchTimeline.Kind.CANCEL })
        }
    }

    @Test fun actualRefreshClampedAndRounded() {
        assertEquals(60, SolTouchTimeline.refreshHz(Float.NaN))
        assertEquals(60, SolTouchTimeline.refreshHz(59.94f))
        assertEquals(90, SolTouchTimeline.refreshHz(89.96f))
        assertEquals(120, SolTouchTimeline.refreshHz(119.88f))
        assertEquals(144, SolTouchTimeline.refreshHz(165f))
    }

    @Test fun nativeRatesRemainPhaseLockedForTwelveSeconds() {
        for (hz in listOf(60, 90, 120, 144)) {
            val plan = SolTouchTimeline.stroke(intArrayOf(3, 600), intArrayOf(2, 80), longArrayOf(0, 12_000))!!
            var now = 0L
            var steps = 0L
            assertTrue(SolTouchTimeline.play(plan, { now }, { now += it }, { true }, hz) {
                assertEquals((steps * 1000 + hz / 2) / hz, now)
                assertEquals(now, it.at)
                steps++
                true
            })
            assertEquals(12L * hz + 1, steps)
        }
    }

    @Test fun twoFingersUseOneClockAndStopCancelsBoth() {
        val fingers = listOf(0L, 12L).map { start ->
            SolTouchTimeline.Path(listOf(SolTouchTimeline.Point(1f, 2f, start),
                SolTouchTimeline.Point(410f, 610f, 2000)))
        }
        var now = 0L
        val events = mutableListOf<SolTouchTimeline.Event>()
        assertFalse(SolTouchTimeline.play(SolTouchTimeline.Plan(0, fingers), { now }, { now += it },
            { now < 1000L }, hz = 120, smooth = true) { events.add(it) })
        assertEquals(SolTouchTimeline.Kind.CANCEL, events.last().kind)
        assertEquals(2, events.last().fingers.size)
        assertTrue(events.count { it.kind == SolTouchTimeline.Kind.MOVE } in 117..120)
        assertTrue(now in 1000L..1006L)
    }

    @Test fun lateInterpolationDoesNotReplayABurst() {
        val plan = SolTouchTimeline.stroke(intArrayOf(10, 600), intArrayOf(35, 60), longArrayOf(0, 1000))!!
        var now = 0L
        val sent = mutableListOf<Long>()
        assertTrue(SolTouchTimeline.play(plan, { now }, { now += it }, { true }, 144) {
            sent.add(now)
            if (it.at == 7L) now += 199
            true
        })
        assertTrue(sent.zipWithNext().all { (a, b) -> b - a >= 3 })
        assertTrue(sent.none { it in 8..205 })
        assertEquals(1000L, now)
    }
}
