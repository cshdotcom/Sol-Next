// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class SharedControlRateTest {
    @Test fun sampledSwipePreservesEndpointsAndUsesShellGrid() {
        for (hz in listOf(1, 30, 60, 72, 90, 120, 144)) {
            val grid = SolTouchTimeline.Cadence(hz)
            for (ms in 80L..1500L) {
                val times = SolVirtualDisplay.swipeKnots(ms, hz)
                assertEquals(0L, times.first())
                assertEquals(ms, times.last())
                assertTrue(times.size in 2..16)
                for (i in 1 until times.size) {
                    assertTrue(times[i] > times[i - 1])
                    if (i != times.lastIndex) assertEquals(times[i], grid.nextAfter(times[i] - 1L))
                }
            }
        }
    }

    @Test fun noCoalescingAcrossOwnersAndStop() {
        val tasks = mutableListOf<Runnable>()
        val queue = LiveFrameQueue(Executor { tasks.add(it) })
        val vd = Any()
        val seen = mutableListOf<Int>()
        repeat(3) { session ->
            repeat(144) { i ->
                assertTrue(queue.offer(vd, intArrayOf(3), 0, true, session.toLong()) { seen.add(session * 144 + i) })
            }
        }
        assertTrue(queue.offer(vd, intArrayOf(), -1, false) { seen.add(-1) })
        assertTrue(queue.offer(vd, intArrayOf(3), 0, true, 2L) { seen.add(432) })
        tasks.forEach { it.run() }
        assertEquals(listOf(143,287,431,-1,432), seen)
    }
}
