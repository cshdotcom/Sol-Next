package ai.sol.next.core.agent

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class GroundedClickEvidenceTest {
    private val rows = UiSnapshot(1, pkg="demo.shop", activity="List", structuralHash="stable", elements=listOf(
        UiElement(1,"text","甲", bounds=UiBounds(50,100,450,160)),
        UiElement(2,"button","查看", bounds=UiBounds(700,100,900,160),clickable=true),
        UiElement(3,"text","乙", bounds=UiBounds(50,600,450,660)),
        UiElement(4,"button","查看", bounds=UiBounds(700,600,900,660),clickable=true),
    ))
    private fun args(s:String)=Json.parseToJsonElement(s).jsonObject
    private fun rejected(s:String)=SolGroundedActionValidator.validateAndHeal("ui_click",args(s),rows) is SolGroundedActionValidator.Verdict.Rejected

    @Test fun conflictingRowTextOrCoordinatesCannotLaunch() {
        assertTrue(rejected("""{"id":2,"text":"查看","near_text":"乙"}"""))
        assertTrue(rejected("""{"id":2,"text":"乙"}"""))
        assertTrue(rejected("""{"id":2,"text":"查看","x":800,"y":630}"""))
        assertTrue(rejected("""{"text":"查看","near_text":"不存在"}"""))
        assertTrue(rejected("""{"text":"查看"}"""))
        assertFalse(rejected("""{"id":4,"text":"查看","near_text":"乙"}"""))
        assertFalse(rejected("""{"id":4}"""))
    }

    @Test fun duplicateButtonsNeedAnActualAnchorOrAContainingCoordinate() {
        val e=SolPrecisionGroundingEngine
        assertNull(e.disambiguateElementByText("查看",rows))
        assertNull(e.disambiguateElementByText("查看",rows,nearText="没有这行"))
        assertEquals(4,e.disambiguateElementByText("查看",rows,nearText="乙")?.id)
        assertEquals(4,e.disambiguateElementByText("查看",rows,800,632)?.id)
        assertEquals(2,e.disambiguateElementByText("查看",rows.copy(elements=rows.elements.take(2)))?.id)
    }

    @Test fun semanticAndCoordinateAliasesCannotRepeatTheSameClick() {
        fun key(json:String)=GroundedClickEvidence.key("ui_click",args(json),rows)
        val expected=key("""{"id":4}""")
        assertEquals(expected,key("""{"text":"查看","near_text":"乙"}"""))
        assertEquals(expected,key("""{"x":800,"y":630,"reason":"retry"}"""))
        assertEquals(expected,GroundedClickEvidence.key("ui_action_chain",
            args("""{"steps":[{"op":"click","id":4}]}"""),rows))
        assertNotEquals(expected,key("""{"id":2}"""))
    }

    @Test fun navigationWithoutAnExplicitActionOrStableObservationDoesNotDispatch() = runBlocking {
        assertNull(GroundedClickEvidence.navigation("",rows){error("no capture")})
        assertNull(GroundedClickEvidence.navigation("back",rows){null})
        assertNull(GroundedClickEvidence.navigation("back",rows){rows.copy(displayId=2)})
        assertNull(GroundedClickEvidence.navigation("back",rows){rows.copy(structuralHash="changed")})
        assertEquals("back",GroundedClickEvidence.navigation("返回",rows){rows})
        assertEquals("wait",GroundedClickEvidence.navigation("wait",rows){error("unnecessary capture")})
    }
    @org.junit.Test fun oldObservationCannotClickReusedHandle() {
        val target=UiElement(id=4,role="button",label="View",bounds=UiBounds(1,1,42,52),clickable=true)
        val s=UiSnapshot(snapshotId=70,displayId=2,pkg="demo",activity="list",elements=listOf(target))
        val proof=ClickOriginProof.from(s,4)
        org.junit.Assert.assertTrue(proof.matches(70,2,"demo","list",1080,2400,4,target))
        org.junit.Assert.assertFalse(proof.matches(71,2,"demo","list",1080,2400,4,target))
        org.junit.Assert.assertFalse(proof.matches(70,3,"demo","list",1080,2400,4,target))
        org.junit.Assert.assertFalse(proof.matches(70,2,"demo","list",1080,2400,4,target.copy(label="Other")))
    }
}
