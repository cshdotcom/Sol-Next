package ai.sol.next.os

import org.junit.Assert.*
import org.junit.Test

class CapsuleDraftPolicyTest {
    private val selected=CapsuleDraftTarget("account/thread","slot1","worker1",null)
    @Test fun changedAccountScreenWorkerOrQuestionInvalidatesDrop() {
        assertTrue(CapsuleDraftPolicy.sameTarget(selected,selected.copy()))
        for(other in listOf(selected.copy(owner="other/thread"),selected.copy(slot="slot2"),
            selected.copy(key="worker2"),selected.copy(question="approval"),selected.copy(turn="new-task"))) {
            assertFalse(CapsuleDraftPolicy.sameTarget(selected,other))
        }
    }
    @Test fun previewReducesWorkWhenHiddenStableOrPowerSaving() {
        assertEquals(120L,CapsuleDraftPolicy.previewDelay(true,true,false))
        assertEquals(350L,CapsuleDraftPolicy.previewDelay(true,false,false))
        assertEquals(500L,CapsuleDraftPolicy.previewDelay(true,true,true))
        assertEquals(750L,CapsuleDraftPolicy.previewDelay(false,true,false))
    }
}
