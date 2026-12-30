// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class MobileTurnActionsTest {
    private val actions = MobileTurnActions("00000000-0000-4000-8000-000000000000")
    private val thread = "test-thread"
    private val turn = "test-turn"
    private val key = actions.key(thread, turn)

    @Test fun steerRevokesBatchAndOrdinaryJobsButNotAnotherTurnOrOwner() = runTest {
        val batch = actions.claim(thread, turn)
        val tool = actions.claim(thread, turn)
        val job = launch(batch.job, start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }
        val otherThread = actions.claim("other", turn)
        val otherTurn = actions.claim(thread, "other")
        val foreign = MobileTurnActions()
        val otherSession = foreign.claim(thread, turn)
        actions.receive("SOL_ACTION steer $key")
        foreign.receive("SOL_ACTION steer $key")
        assertTrue(batch.job.isCancelled)
        assertTrue(job.isCancelled)
        assertTrue(tool.job.isCancelled)
        assertTrue(otherThread.job.isActive)
        assertTrue(otherTurn.job.isActive)
        assertTrue(otherSession.job.isActive)
        job.join()
        listOf(batch, tool, otherThread, otherTurn, otherSession).forEach { it.close() }
    }

    @Test fun deliveryAdmitsANewGenerationWithoutRevivingOldActions() {
        val old = actions.claim(thread, turn)
        actions.receive("SOL_ACTION steer $key")
        assertTrue(actions.claim(thread, turn).job.isCancelled)
        actions.receive("SOL_ACTION resume $key")
        val next = actions.claim(thread, turn)
        old.close()
        assertTrue(old.job.isCancelled)
        assertTrue(next.job.isActive)
        actions.receive("SOL_ACTION steer $key")
        assertTrue(next.job.isCancelled)
        next.close()
    }

    @Test fun interruptCannotBeUndoneAndClosingRejectsLaterCalls() {
        val job = actions.claim(thread, turn)
        actions.receive("SOL_ACTION steer $key")
        actions.receive("SOL_ACTION interrupt $key")
        actions.receive("SOL_ACTION resume $key")
        assertTrue(job.job.isCancelled)
        assertTrue(actions.claim(thread, turn).job.isCancelled)
        val other = actions.claim(thread, "next")
        assertTrue(other.job.isActive)
        actions.close()
        assertTrue(other.job.isCancelled)
        assertTrue(actions.claim("new", "new").job.isCancelled)
    }

    @Test fun malformedControlRecordsAndUnrelatedOutputCannotAbortWork() {
        val job = actions.claim(thread, turn)
        for (bad in listOf("SOL_ACTION steer $key extra", "SOL_ACTION unknown $key",
            "SOL_ACTION interrupt", "SOL_ACTION steer", "log: SOL_ACTION steer $key")) {
            actions.receive(bad)
        }
        assertTrue(job.job.isActive)
        job.close()
        assertFalse(job.job.isCancelled)
        assertTrue(MobileTurnActions.CHANGED.contains("可能已经执行"))
        assertTrue(MobileTurnActions.CHANGED.contains("勿重复"))
    }
}
