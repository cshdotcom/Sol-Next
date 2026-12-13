package ai.sol.next.core.graph

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StepExecutionTest {
    private fun proof(id:String)=StepEvidence(id,"test-device","真实读回 $id",1000,true)
    private fun definition(id:String,effect:StepEffect=StepEffect.MAY_WRITE,approval:Boolean=false)=
        StepDefinition(id,"重复同一操作",effect=effect,confirmationRequired=approval)
    @Test fun intentionalRepeatedInstructionsAreDifferentOccurrencesAndResumeSkipsOnlyVerifiedOnes() = runTest {
        var disk=StepExecution.create("run","owner","goal",listOf(definition("one"),definition("two")))
        val runner=StepExecution.open(disk,{disk=it},{"owner"},{1000})
        val calls=mutableListOf<String>()
        runner.runReady { step,_ ->
            assertEquals(StepStatus.DISPATCHED,disk.steps.single { it.definition.id==step.id }.status)
            calls+=step.id;StepOutcome.Completed(proof(step.id))
        }
        assertEquals(listOf("one","two"),calls)
        val restored=StepExecution.open(disk,{disk=it},{"owner"},{1000})
        restored.runReady { _,_->error("Verified steps must not run again") }
        assertEquals(2,restored.progress.value.steps.count { it.status==StepStatus.VERIFIED })
    }
    @Test fun uncertainWriteSurvivesRestartWithoutReplayAndNeedsActualObservation() = runTest {
        var disk=StepExecution.create("run","owner","goal",listOf(definition("one")))
        val runner=StepExecution.open(disk,{disk=it},{"owner"},{1000})
        runner.runNext { _,_->throw IllegalStateException("connection lost after dispatch") }
        assertEquals(StepStatus.NEEDS_REVIEW,disk.steps.single().status)
        val restored=StepExecution.open(disk,{disk=it},{"owner"},{1000})
        assertFalse(restored.retry("one"))
        restored.runReady { _,_->error("Do not repeat possibly submitted work") }
        assertFalse(restored.reconcile("one",proof("receipt").copy(kind=StepEvidenceKind.DISPATCH_ACKNOWLEDGEMENT)))
        assertTrue(restored.reconcile("one",proof("actual screen")))
    }
    @Test fun waitingDoesNotStopIndependentStepsAndAnswerWakesRunnerAutomatically() = runTest {
        var disk=StepExecution.create("run","owner","goal",listOf(definition("one",StepEffect.READ_ONLY),definition("two",StepEffect.READ_ONLY)))
        val runner=StepExecution.open(disk,{disk=it},{"owner"},{1000})
        val job=launch { runner.runContinuously { step,answer ->
            if(step.id=="one" && answer.isBlank()) StepOutcome.Waiting("预算") else StepOutcome.Completed(proof(step.id))
        } }
        runCurrent()
        assertEquals(StepStatus.WAITING_INPUT,disk.steps[0].status)
        assertEquals(StepStatus.VERIFIED,disk.steps[1].status)
        assertTrue(job.isActive)
        assertTrue(runner.answer("one","300元"))
        job.join()
        assertTrue(disk.steps.all { it.status==StepStatus.VERIFIED })
    }
    @Test fun explicitConfirmationIsRevisionBoundAndDispatchAloneNeverCompletes() = runTest {
        var disk=StepExecution.create("run","owner","goal",listOf(definition("one",approval=true)))
        val runner=StepExecution.open(disk,{disk=it},{"owner"},{1000})
        var calls=0
        val job=launch { runner.runContinuously { _,_->calls++;StepOutcome.Completed(proof("launched").copy(kind=StepEvidenceKind.DISPATCH_ACKNOWLEDGEMENT)) } }
        runCurrent();assertEquals(0,calls)
        assertFalse(runner.approve("one",2));assertTrue(runner.approve("one",1))
        job.join();assertEquals(1,calls)
        assertEquals(StepStatus.NEEDS_REVIEW,disk.steps.single().status)
    }
    @Test fun persistenceFailurePreventsActionAndOwnerChangesRejectReplies() = runTest {
        val initial=StepExecution.create("run","owner","goal",listOf(definition("one")))
        var saves=0;var actions=0;var owner="owner"
        val runner=StepExecution.open(initial,{if(++saves>1)error("disk unavailable")},{owner},{1000})
        try { runner.runNext { _,_->actions++;StepOutcome.Completed(proof("x")) };fail("must report write failure") } catch(_:IllegalStateException) {}
        assertEquals(0,actions)
        owner="other"
        try { runner.answer("one","ok");fail("owner mismatch") } catch(_:IllegalStateException) {}
    }
    @Test fun cancelledWritesRemainReviewableAndExpiredReadsMayBeRefreshed() = runTest {
        var disk=StepExecution.create("run","owner","goal",listOf(definition("one")))
        val runner=StepExecution.open(disk,{disk=it},{"owner"},{1000})
        val job=launch { runner.runNext { _,_->awaitCancellation() } }
        runCurrent();job.cancelAndJoin()
        assertEquals(StepStatus.NEEDS_REVIEW,disk.steps.single().status)
        val read=StepRecord(definition("read",StepEffect.READ_ONLY),StepStatus.VERIFIED,proof("old").copy(validUntil=999))
        val restored=StepExecution.open(disk.copy(steps=listOf(read)),{disk=it},{"owner"},{1000})
        assertEquals(StepStatus.PENDING,restored.progress.value.steps.single().status)
    }
}
