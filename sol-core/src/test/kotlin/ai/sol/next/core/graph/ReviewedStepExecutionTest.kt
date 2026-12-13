package ai.sol.next.core.graph

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReviewedStepExecutionTest {
    private fun initial()=StepExecution.create("run","owner","goal",listOf(
        StepDefinition("first","read",confirmationRequired=true),
        StepDefinition("second","write",dependsOn=listOf("first"),confirmationRequired=true)
    ))
    private fun done(id:String)=StepOutcome.Completed(StepEvidence(id,"screen","observed",1000,true))

    @Test fun editDuringDispatchFinishesOnlyTheCurrentStepAndRequiresReviewOfNewRevision() = runTest {
        var disk=initial()
        val runner=StepExecution.open(disk,{disk=it},{"owner"},{1000})
        val release=CompletableDeferred<Unit>()
        val calls=mutableListOf<String>()
        val job=launch { runner.runReviewed(1,{}) { step,_ ->
            calls+=step.instruction
            release.await()
            done(step.id)
        } }
        runCurrent()
        assertEquals(StepStatus.DISPATCHED,disk.steps.first().status)
        assertTrue(runner.amendPending("second",1,"new instruction"))
        release.complete(Unit)
        job.join()
        assertEquals(listOf("read"),calls)
        assertEquals(StepStatus.VERIFIED,disk.steps.first().status)
        assertEquals(StepStatus.PENDING,disk.steps.last().status)
        assertFalse(disk.steps.last().approved)
        runner.runReviewed(1,{error("stale approval")}) { _,_->error("stale revision dispatched") }
        runner.runReviewed(2,{}) { step,_ -> calls+=step.instruction;done(step.id) }
        assertEquals(listOf("read","new instruction"),calls)
        assertTrue(disk.steps.all { it.status==StepStatus.VERIFIED && it.attempts==1 && it.approved })
    }

    @Test fun stoppingWhileQueuedLeavesNoDispatchIntentOrAttemptAfterRestart() = runTest {
        var disk=initial()
        val runner=StepExecution.open(disk,{disk=it},{"owner"},{1000})
        val queued=CompletableDeferred<Unit>()
        val job=launch { runner.runReviewed(1,{queued.complete(Unit);awaitCancellation()}) { _,_->error("no display") } }
        queued.await()
        job.cancelAndJoin()
        assertEquals(initial(),disk)
        val reopened=StepExecution.open(disk,{disk=it},{"owner"},{1000})
        reopened.runReviewed(1,{}) { step,_ ->done(step.id) }
        assertTrue(disk.steps.all { it.status==StepStatus.VERIFIED && it.attempts==1 })
    }

    @Test fun editWhileWaitingForDisplayCannotUseEarlierApproval() = runTest {
        var disk=initial()
        val runner=StepExecution.open(disk,{disk=it},{"owner"},{1000})
        val display=CompletableDeferred<Unit>()
        val job=launch { runner.runReviewed(1,{display.await()}) { _,_->error("changed while queued") } }
        runCurrent()
        assertTrue(runner.amendPending("first",1,"changed"))
        display.complete(Unit)
        job.join()
        assertEquals(2,disk.revision)
        assertTrue(disk.steps.all { it.status==StepStatus.PENDING && it.attempts==0 && !it.approved })
    }
}
