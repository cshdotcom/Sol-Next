// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedDisplayReadTest {
    @Test fun isolatedPublicationUsesTimeAlreadySpentOnSafetyChecks() {
        assertEquals(0L, SolVirtualDisplay.sharedProducerGrace(100L, 800L, 821L))
        assertEquals(6L, SolVirtualDisplay.sharedProducerGrace(100L, 800L, 812L))
        assertEquals(0L, SolVirtualDisplay.sharedProducerGrace(783L, 800L, 848L))
    }

    @Test fun activeOrUnknownProducerKeepsItsNormalFrameAllowance() {
        assertEquals(34L, SolVirtualDisplay.sharedProducerGrace(783L, 800L, 812L))
        assertEquals(34L, SolVirtualDisplay.sharedProducerGrace(0L, 800L, 821L))
        assertEquals(34L, SolVirtualDisplay.sharedProducerGrace(100L, 800L, 790L))
    }
    private class DumpProcess(private val status: Int, block: Boolean = false) : Process() {
        val output = "window\n".repeat(20_000)
        private val input = output.byteInputStream()
        private val complete = java.util.concurrent.CountDownLatch(if (block) 1 else 0)
        var destroyed = false
        override fun getOutputStream() = java.io.ByteArrayOutputStream()
        override fun getInputStream() = input
        override fun getErrorStream() = "".byteInputStream()
        override fun waitFor(timeout: Long, unit: java.util.concurrent.TimeUnit): Boolean =
            error("Avoid polling waitFor")
        override fun waitFor(): Int {
            check(input.available() == 0)
            complete.await()
            return status
        }
        override fun isAlive() = complete.count > 0
        override fun exitValue(): Int = if (isAlive) throw IllegalThreadStateException() else status
        override fun destroy() {
            destroyed = true
            complete.countDown()
        }
    }

    @Test fun secureProbeDrainsFullOutputWithoutTimedProcessPolling() {
        val proc = DumpProcess(0)
        assertEquals(0 to proc.output, readWindowDump(proc, 2_000L))
        assertFalse(proc.destroyed)
    }

    @Test fun secureProbePropagatesFailureEvenWithNonemptyOutput() {
        assertEquals(2, readWindowDump(DumpProcess(2), 2_000L).first)
    }

    @Test fun secureProbeDiscardsTimedOutOutputAndTerminatesProcess() {
        val proc = DumpProcess(0, block = true)
        assertEquals(-1 to "", readWindowDump(proc, 30L))
        assertTrue(proc.destroyed)
    }

    @Test fun protectedWindowFormatsStayBoundToTheRightDisplay() {
        for (marker in listOf("mDisplayId", "displayId")) {
            for (flag in listOf("fl=FLAG_SECURE", "fl=LAYOUT_IN_SCREEN SECURE", "fl=[FLAG_SECURE]",
                    "fl=#2100", "isSecure=true", "mSecureLocked=true")) {
                val dump = "Window #1\n  $marker=12\n  isVisible=true\n  $flag\nWindow #2\n  $marker=1\n  isVisible=true"
                assertTrue(flag, SolVirtualDisplay.hasExplicitSecureFlagForDisplay(dump, 12))
                assertFalse(flag, SolVirtualDisplay.hasExplicitSecureFlagForDisplay(dump, 1))
            }
        }
    }

    @Test fun sharingNeedsPositiveEvidenceOfTheVisibleTargetWindow() {
        val window = "Window #0\n  mDisplayId=2\n  isVisible=true\n  fl=NOT_FOCUSABLE"
        val probe = SolVirtualDisplay.Companion::checkedWindowProtection
        assertEquals(false, probe(window, 2))
        assertNull(probe(window, 1))
        assertNull(probe(window, 0))
        assertNull(probe("", 2))
        assertNull(probe("Permission Denial: can't dump WindowManager", 2))
        assertNull(probe("Window #0\n  mDisplayId=2", 2))
        assertNull(probe(window.replace("isVisible=true", "isVisible=false"), 2))
        assertEquals(true, probe(window + "\nWindow #1\n  mDisplayId=2\n  mHasSurface=true\n  fl=SECURE", 2))
        assertEquals(false, probe(window + "\nWindow #1\n  mDisplayId=20\n  mHasSurface=true\n  fl=SECURE", 2))
    }

    @Test fun timestampReplaysDoNotCountAsPublishedFrames() {
        val clock = SolVirtualDisplay.SharedFrameClock()
        assertTrue(clock.advance(12_001L))
        assertFalse(clock.advance(12_001L))
        assertTrue(clock.advance(12_002L))
        // New reader surfaces may restart the timestamp counter.
        assertTrue(clock.advance(1L))
        assertFalse(clock.advance(1L))
    }

    @Test fun timestampUnavailableUsesTheProducerSequence() {
        val clock = SolVirtualDisplay.SharedFrameClock()
        repeat(3) { assertTrue(clock.advance(0L)) }
    }

    @Test fun onlyCollapsedPreviewsWaitForAPooledSlot() {
        val due = SolVirtualDisplay.sharedPreviewDeadline(100L, 116L, expanded = false)
        assertTrue(due > 116L)
        // Pacing reserves at least one spare during the ring's reuse fence.
        assertTrue((due - 100L) * (SolVirtualDisplay.MAX_RING_SLOTS - 1) >=
            SolVirtualDisplay.RING_REUSE_COOLDOWN_MS)
        assertEquals(due, SolVirtualDisplay.sharedPreviewDeadline(100L, 133L, expanded = false))
        assertEquals(116L, SolVirtualDisplay.sharedPreviewDeadline(100L, 116L, expanded = true))
        assertEquals(116L, SolVirtualDisplay.sharedPreviewDeadline(0L, 116L, expanded = false))
        assertEquals(333L, SolVirtualDisplay.sharedPreviewDeadline(100L, 333L, expanded = false))
    }
}
