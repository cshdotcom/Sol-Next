package ai.sol.next.core.graph

import ai.sol.next.core.agent.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import org.junit.Assert.*

class DependencyRoutingTest {
    @Test fun independentStepsRunEvenWhenEarlierResultIsUnverified()=runBlocking {
        val plan=PlanDependencies.compile(listOf("[after:none] read A","[after:none] read B","[after:1,2] compare","[after:2] check B"))
        assertTrue(plan.valid)
        assertEquals(plan.steps,PlanDependencies.compile(PlanDependencies.serialize(plan.steps).lines()).steps)
        val runner=StepExecution.open(StepExecution.create("t","owner","report",plan.steps),persist={},currentOwner={"owner"})
        val seen=mutableListOf<String>()
        runner.runReviewed(1,awaitSlot={}) { step,_->
            seen+=step.instruction
            if(step.instruction=="read A")StepOutcome.Failed("pending")
            else StepOutcome.Completed(StepEvidence(step.id,"local","seen",10L,true))
        }
        assertEquals(listOf("read A","read B","check B"),seen)
        val state=runner.progress.value
        assertEquals(2,PlanDependencies.evidence(state,plan.steps.last(),100L).size)
        assertTrue(runCatching{PlanDependencies.evidence(state,plan.steps[2],100L)}.isFailure)
    }
    @Test fun invalidReferencesAreNotExecuted() {
        for(key in listOf("0","2","3","1,1","-1","unknown",""))
            assertFalse(PlanDependencies.compile(listOf("one","[after:$key] two")).valid)
        assertEquals(listOf("step-0","step-1"),PlanDependencies.compile(listOf("A","B","[after:all] C")).steps.last().dependsOn)
    }
    @Test fun clickIdentitySurvivesRenumberingAndNewRationale() {
        val item=UiElement(id=1,role="button",label="Next",bounds=UiBounds(1,1,401,201))
        val page=UiSnapshot(snapshotId=1L,pkg="demo",structuralHash="s",elements=listOf(item))
        fun key(raw:String,s:UiSnapshot)=ObservedTarget.key("ui_click",Json.parseToJsonElement(raw).jsonObject,s)
        assertEquals(key("""{"id":1,"reason":"a"}""",page),key("""{"reason":"b","id":8}""",page.copy(elements=listOf(item.copy(id=8)))))
        assertFalse(ObservedTarget.stillSame(page,page.copy(displayId=4)))
        assertFalse(ObservedTarget.stillSame(page,page.copy(activity="other")))
        assertFalse(ObservedTarget.stillSame(page,page.copy(imeVisible=true)))
        assertTrue(ObservedTarget.stopOnNoChange("ui_click",0,1))
        assertTrue(ObservedTarget.stopOnNoChange("ui_navigate",0,1))
    }
}
