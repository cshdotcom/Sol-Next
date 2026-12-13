package ai.sol.next.core.graph

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class WorkflowRevisionTest {
    @Test fun repeatedKeysRenderOnceAndAnswersCannotAddSteps() {
        val steps=listOf("给{{ 城市 }}找{{地点}}","再查{{城市}}")
        assertEquals(listOf("城市","地点"),LocalTeaching.parameters(steps))
        assertNull(LocalTeaching.fill(steps,mapOf("城市" to "杭州")))
        assertNull(LocalTeaching.fill(steps,mapOf("城市" to "上海\n第二行","地点" to "园区")))
        val v=mapOf("城市" to "{{地点}}","地点" to "$1\\road")
        assertEquals(listOf("给{{地点}}找$1\\road","再查{{地点}}"),LocalTeaching.fill(steps,v))
    }
    @Test fun teachingDoesNotLoseDecimalsOrInventStepsFromQuestions() {
        val lesson=LocalTeaching.parse("a","a","教你个流程：审核；1. 核对流水；3.5 元是基准；2、核对流水")!!
        assertEquals(listOf("核对流水","3.5 元是基准","核对流水"),lesson.instructions)
        assertEquals(listOf("Проверить"),LocalTeaching.parse("b","b","Новый навык: Отчёт\nПроверить")!!.instructions)
        assertNull(LocalTeaching.parse("a","a","可以教你一个流程吗？"))
    }
    private suspend fun flow()=StepExecution.open(StepExecution.create("run","owner","review",listOf(
        StepDefinition("a","A"),StepDefinition("b","B",dependsOn=listOf("a"))
    )),persist={},currentOwner={"owner"},now={50L})
    private fun proof(step:StepDefinition)=StepOutcome.Completed(StepEvidence(step.id,"fixture",step.instruction,10,true))
    @Test fun onlyPendingOccurrenceChangesAndOldApprovalCannotCrossRevision()=runBlocking {
        val runner=flow()
        runner.runNext { step,_->proof(step) }
        val prior=runner.progress.value.steps.first()
        assertFalse(runner.amendPending("a",1,"do again"))
        assertTrue(runner.amendPending("b",1,"B2"))
        assertFalse(runner.amendPending("b",1,"stale"))
        runner.runNext { _,_->error("must wait") }
        assertFalse(runner.approve("b",1))
        assertTrue(runner.approve("b",2))
        val work=mutableListOf<String>()
        runner.runReady { step,_->work+=step.instruction;proof(step) }
        assertEquals(listOf("B2"),work)
        assertEquals(prior,runner.progress.value.steps.first())
    }
    @Test fun changingPendingStepDoesNotReplaceInFlightOrUncertainAction()=runBlocking {
        val runner=flow()
        runner.runNext { _,_->
            assertFalse(runner.amendPending("a",1,"replace"))
            assertTrue(runner.amendPending("b",1,"B2"))
            StepOutcome.Failed("unconfirmed")
        }
        assertFalse(runner.amendPending("a",2,"retry"))
        assertEquals(StepStatus.NEEDS_REVIEW,runner.progress.value.steps[0].status)
        assertEquals("B2",runner.progress.value.steps[1].definition.instruction)
    }
}
