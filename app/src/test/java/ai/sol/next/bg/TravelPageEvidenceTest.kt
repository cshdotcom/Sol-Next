package ai.sol.next.bg

import ai.sol.next.core.agent.UiBounds
import ai.sol.next.core.agent.UiElement
import ai.sol.next.core.agent.UiSnapshot
import org.junit.Assert.*
import org.junit.Test

class TravelPageEvidenceTest {
    private val action=UiElement(5,"button","开始查询",resourceId="search",
        bounds=UiBounds(100,180,350,210),clickable=true)
    private val page=UiSnapshot(1,9,pkg="app.transit",activity="Routes",elements=listOf(action))

    @Test fun changedOrdinalRequiresUniqueStableControlOnSamePage() {
        val same=action.copy(id=6)
        assertEquals(same,TravelPageEvidence.relocate(action,listOf(same)))
        assertNull(TravelPageEvidence.relocate(action,listOf(action,same)))
        assertNull(TravelPageEvidence.relocate(action,listOf(action.copy(label="马上购买"))))
        assertNull(TravelPageEvidence.relocate(action,listOf(action.copy(selected=true))))
        assertNull(TravelPageEvidence.relocate(action,listOf(action.copy(bounds=UiBounds(100,250,350,280)))))
        assertNull(TravelPageEvidence.relocate(action.copy(resourceId=""),listOf(same.copy(resourceId=""))))
        assertFalse(TravelPageEvidence.sameWindow(page,page.copy(activity="Other")))
        assertFalse(TravelPageEvidence.sameWindow(page,page.copy(displayId=0)))
        assertFalse(TravelPageEvidence.sameWindow(page,page.copy(pkg="another.app")))
    }

    @Test fun onlyExactKnownRouteEndpointsCanContributeEditableText() {
        val input=action.copy(role="input",editable=true,label="",hint="起点",value="青岛站")
        val end=input.copy(id=6,hint="终点",value="公园")
        val note=input.copy(id=7,hint="其他",value="私人备注")
        val pass=input.copy(id=8,resourceId="password",value="密码")
        val fields=TravelPageEvidence.visible(page.copy(elements=listOf(input,end,note,pass,action)))
        assertFalse(pass in fields)
        assertEquals("开始查询",TravelPageEvidence.screenText(fields,null))
        assertEquals("青岛站\n公园\n开始查询",TravelPageEvidence.screenText(fields,"青岛站" to "公园"))
        assertEquals("起点",TravelPageEvidence.label(input))
        assertFalse(TravelPageEvidence.label(note).contains(note.value))
    }

    @Test fun idChangeOrAnimationIsNotEvidenceOfACompletedTap() {
        val receipt=TravelPageEvidence.PendingTap(page,action)
        val same=action.copy(id=22)
        assertTrue(receipt.unresolved(page.copy(frameDHash="different"),listOf(same)))
        assertTrue(receipt.unresolved(page.copy(displayId=10),listOf(action.copy(label="结果"))))
        assertTrue(receipt.unresolved(page,emptyList()))
        assertFalse(receipt.unresolved(page,listOf(action.copy(selected=true))))
        assertFalse(receipt.unresolved(page,listOf(action.copy(label="查询结果"))))
    }
}
