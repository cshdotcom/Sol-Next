// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class VirtualLaunchFramesTest {
    @Test fun copiedOldGpuBufferCannotClaimNextAppEvenWhenPreviewIsAlreadyAhead() {
        val ai = AiFrameProducers()
        val old = ai.record(100, 41)
        val launch = VirtualLaunchFrames.begin(1000, 41, "old.app", "new.app", true)
        val redraw = ai.record(104, 41)
        val fresh = ai.record(110, 42)
        assertTrue(launch.needsFrame(true, ai.source(old)))
        assertTrue(launch.needsFrame(true, ai.source(redraw)))
        assertFalse(launch.needsFrame(true, ai.source(fresh)))
    }

    @Test fun staticFirstFrameDuringStartIsKeptWithoutASecondProducerFrame() {
        val launch = VirtualLaunchFrames.begin(1000, 6, "", "app", false)
        assertTrue(launch.needsFrame(false, 6))
        assertFalse(launch.needsFrame(true, 7))
        assertTrue(launch.needsFrame(false, 7)) // secure, moved or black
    }

    @Test fun samePackageActivePageCanStayStaticButColdLaunchStillNeedsProof() {
        assertFalse(VirtualLaunchFrames.begin(2000, 90, "calendar", "calendar", true).needsFrame(true, 90))
        assertTrue(VirtualLaunchFrames.begin(2000, 90, "calendar", "calendar", false).needsFrame(true, 90))
        assertTrue(VirtualLaunchFrames.begin(2000, 90, "calendar", "clock", true).needsFrame(true, 90))
        assertTrue(VirtualLaunchFrames.begin(2000, 90, "calendar", "calendar", true).needsFrame(false, 90))
    }

    @Test fun directImageReaderUsesItsOwnAcquisitionSequenceWithoutGpuCounters() {
        val launch = VirtualLaunchFrames.begin(5000, 57, "a", "b", true)
        assertTrue(launch.needsFrame(true, 56)) // a read was in flight before Binder dispatch
        assertTrue(launch.needsFrame(true, 57))
        assertFalse(launch.needsFrame(true, 58))
    }

    @Test fun producerIdentitySurvivesEqualOrReversedPresentationTimesAndRingWrap() {
        val ai = AiFrameProducers()
        assertEquals(0L, ai.source(0L))
        repeat(32) { ai.record(it.toLong(), it.toLong()) }
        val first = ai.record(50, 32)
        val again = ai.record(50, 32)
        val next = ai.record(40, 33)
        assertTrue(first < again && again < next)
        assertEquals(32L, ai.source(first))
        assertEquals(32L, ai.source(again))
        assertEquals(33L, ai.source(next))
        assertEquals(33L, ai.source(0L)) // OEM without EGL timestamps
    }
}
