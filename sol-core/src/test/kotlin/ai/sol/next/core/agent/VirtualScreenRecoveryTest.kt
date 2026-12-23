// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.core.agent

import ai.sol.next.core.net.SolMeshClient
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class VirtualScreenRecoveryTest {
    private val page = UiSnapshot(1L, displayId = 7, mode = "shell_vd", pkg = "sample.maps",
        activity = "Results", structuralHash = "list", elements = listOf(
            UiElement(1, "button", "路线", bounds = UiBounds(60, 80, 240, 140), clickable = true),
        ))

    @Test fun transientFailureNeverStartsAnotherPassOverTheSameRoutes() {
        for (backup in listOf("", "main", " MAIN ")) {
            assertFalse(VirtualModelAttempts("main", backup).switchAfter(IOException(), false))
        }
        val policy = VirtualModelAttempts("main", "backup")
        assertFalse(policy.switchAfter(SolMeshClient.MissingApiKeyException(), false))
        assertFalse(policy.switchAfter(CancellationException(), false))
        assertFalse(policy.switchAfter(IOException(), true))
        assertEquals("main", policy.candidate)
        assertTrue(policy.switchAfter(IOException(), false))
        assertEquals("backup", policy.candidate)
        assertFalse(policy.switchAfter(IOException(), false))
    }

    @Test fun sameRejectedTargetRechecksTheOriginalDisplayAndStopsWithoutReplaying() = runTest {
        val recovery = VirtualScreenRecovery()
        var reads = 0
        repeat(3) { index ->
            val result = recovery.observe("target", page, 1, { false }) {
                reads++
                page.copy(snapshotId = 2L + index)
            }!!
            assertEquals(index == 2, result.failure != null)
        }
        assertEquals(3, reads)
    }

    @Test fun legitimatePagingAndDifferentGoalsOnTheSamePageRemainUsable() = runTest {
        val recovery = VirtualScreenRecovery()
        repeat(100) { index ->
            val current = page.copy(snapshotId = index.toLong(), ocrSummary = "结果 $index")
            assertNull(recovery.observe("down", current, 1, { false }) { current }!!.failure)
        }
        repeat(20) { milestone ->
            repeat(2) {
                assertNull(recovery.observe("target", page, milestone, { false }) { page }!!.failure)
            }
        }
        assertNull(recovery.observe("target", page, 19, { false }) { page.copy(ocrSummary = "已加载") }!!.failure)
    }

    @Test fun pausesManualHandoffsLoadingAndOtherActionsBreakTheStreak() = runTest {
        val recovery = VirtualScreenRecovery()
        repeat(12) {
            repeat(2) { assertNull(recovery.observe("target", page, 1, { false }) { page }!!.failure) }
            recovery.reset()
            assertNull(recovery.observe("target", page, 1, { true }) { page }!!.failure)
            assertNull(recovery.observe(null, page, 1, { false }) { error("not a blocked step") })
        }
    }

    @Test fun neverFallsBackToThePhysicalDisplayOrUsesAReplacement() = runTest {
        val recovery = VirtualScreenRecovery()
        for (fresh in listOf(null, page.copy(displayId = 0), page.copy(displayId = 9), page.copy(mode = "other"))) {
            val result = recovery.observe("target", page, 1, { false }) { fresh }!!
            assertNull(result.frame)
            assertNotNull(result.failure)
        }
        assertNull(recovery.observe("target", page.copy(displayId = 0), 1, { false }) { error("not virtual") })
        try {
            recovery.observe("target", page, 1, { false }) { throw CancellationException("stop") }
            fail("stop was swallowed")
        } catch (expected: CancellationException) {
            assertEquals("stop", expected.message)
        }
    }
}
