package ai.sol.next.core.agent

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ReadProgressTest {
    private fun page(price:String="199.90",screen:Int=7,time:Long=1)=UiSnapshot(
        snapshotId=time,displayId=screen,pkg="test.publisher",activity="Editor",frameDHash=time.toString(),
        captureMs=time,structuralHash="f"+time,elements=listOf(
            UiElement(1,"text","报价 "+price,bounds=UiBounds(10,215,950,345)),
            UiElement(2,"button","草稿",bounds=UiBounds(600,550,920,690),clickable=true),
            UiElement(3,"text","时间 "+time,resourceId="clock",bounds=UiBounds(10,30,120,75))
        ))
    @Test fun thirtyIdenticalObservationsAreOnePieceOfEvidence() {
        val ledger=ReadProgress()
        val decisions=List(30) { i->ledger.record(page(time=i.toLong()),"screenshot","OCR received in "+i+"ms",true) }
        assertEquals(1,decisions.count{it})
        assertTrue(ledger.record(page("219.90"),"screenshot","",true))
        assertFalse(ledger.record(page(),"screenshot","",true))
        assertTrue(ledger.record(page(screen=12),"screenshot","",true))
    }
    @Test fun emptyReadNeverProvesProgressAndSingleRegionCannotRenewBudget() {
        val ledger=ReadProgress()
        assertFalse(ledger.record(page(),"region","没有文字",false))
        assertTrue(ledger.record(page(),"region","ROI 1\n编号 0011",true))
        assertFalse(ledger.record(page(),"region","ROI 2\n编号 0011",true))
        assertTrue(ledger.record(page(),"region","ROI 1\n编号 0012",true))
        assertFalse(ledger.record(page().copy(elements=emptyList()),"screenshot","",true))
        ledger.clear()
        assertTrue(ledger.record(page(),"region","ROI 1\n编号 0011",true))
    }
    @Test fun switchStrategyButRecoverDelayedPageAndNeverBlindlyDisableObservation() {
        val ledger=ReadProgress()
        val tools=buildJsonArray {
            for(name in listOf("ui_inspect","ui_click","task_finish"))
                add(buildJsonObject {putJsonObject("function"){put("name",name)}})
        }
        repeat(3){ledger.record(page(),"screenshot","",true)}
        assertNotNull(ledger.hint(page()))
        assertEquals(2,ledger.tools(tools,page()).size)
        assertEquals(3,ledger.tools(tools,page("120")).size)
        assertFalse(ledger.shouldProbe("video",page()))
        assertFalse(ledger.shouldProbe("burst",page()))
        assertFalse(ledger.shouldProbe("screenshot",page().copy(hasContinuousFrameFlux=true)))
        assertFalse(ledger.skip(page("99.90")))
        assertTrue(ledger.skip(page()))
        assertTrue(ledger.skip(page()))
        assertFalse(ledger.skip(page()))
        assertTrue(ledger.record(page("99.90"),"screenshot","",true))
        assertNull(ledger.hint(page("99.90")))
    }
}
