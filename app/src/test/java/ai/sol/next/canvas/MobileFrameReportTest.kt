// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.assertEquals
import org.junit.Test

class MobileFrameReportTest {
    @Test fun percentilesExcludeFirstDrawAndUseUpperBoundOfEachMillisecondBucket() {
        val count=MobileFrameCounter(0)
        count.add(5_000_000_000L,0,true,0)
        assertEquals(0,count.percentileMs(50))
        repeat(95) { count.add(8_000_000L,0,false,0) }
        repeat(4) { count.add(15_100_000L,0,false,0) }
        count.add(1_500_000_000L,0,false,0)
        assertEquals(8,count.percentileMs(95))
        assertEquals(16,count.percentileMs(99))
        assertEquals(1001,count.percentileMs(100))
    }
    @Test fun firstDrawIsSeparateFromInteractiveFrames() {
        val counter = MobileFrameCounter(100)
        counter.add(200_000_000, 10_000_000, true, 2)
        counter.add(220_000_000, 10_000_000, true, 0)
        counter.add(10_000_000, 10_000_000, false, 0)
        assertEquals(MobileFrameCounter.Snapshot(500, 200_000_000, 1, 0, 0, 10_000_000, 0, 2),
            counter.snapshot(600))
    }

    @Test fun perFrameDeadlinesAndSlowThresholdUseStrictBoundaries() {
        val counter = MobileFrameCounter(0)
        counter.add(12_000_000, 8_333_333, false, 0)
        counter.add(12_000_000, 16_666_667, false, 0)
        counter.add(100_000_000, 16_666_667, false, 0)
        counter.add(100_000_001, 16_666_667, false, 0)
        assertEquals(MobileFrameCounter.Snapshot(10, 0, 4, 3, 1, 100_000_001, 0, 0), counter.snapshot(10))
    }

    @Test fun invalidSamplesAndDroppedReportsAreNotCountedAsJank() {
        val counter = MobileFrameCounter(20)
        counter.add(-1, 0, false, 4)
        counter.add(16_666_667, -1, false, -1)
        counter.add(16_666_668, 0, false, 0)
        val result = counter.snapshot(30)
        assertEquals(MobileFrameCounter.Snapshot(10, 0, 2, 1, 0, 16_666_668, 2, 4), result)
        assertEquals(result, counter.snapshot(30))
        assertEquals(0L, MobileFrameCounter(31).snapshot(32).samples)
    }

    @Test fun longestFramePhasesStayTogetherAndIgnoreFirstDraw() {
        val counter = MobileFrameCounter(0)
        counter.add(500, 100, true, 0, 30, 40, 100, 7)
        counter.add(250, 100, false, 0, 25, 35, 98, 5, 1, 2, 3)
        counter.add(150, 100, false, 0, 35, 45, 99, 8)
        val snap = counter.snapshot(1)
        assertEquals(listOf(1L, 2L, 3L), listOf(snap.delayNs, snap.animationNs, snap.syncNs))
        assertEquals(listOf(250L, 25L, 35L, 98L, 5L),
            listOf(snap.longestNs, snap.layoutNs, snap.drawNs, snap.commandsNs, snap.gpuNs))
    }
}
