package ai.sol.next.core.agent

import org.junit.Assert.*
import org.junit.Test

class UiSpatialFactsTest {
    private fun node(id:Int,text:String,b:UiBounds,click:Boolean=false,ocr:Boolean=false,role:String="text")=
        UiElement(id,role,text,bounds=b,clickable=click,fromOcr=ocr)
    private fun page()=UiSnapshot(41,7,pkg="test.shop",elements=listOf(
        node(1,"商品 Alpha",UiBounds(0,100,450,460),true,role="card"),
        node(2,"¥129",UiBounds(20,170,150,220),ocr=true),node(3,"View",UiBounds(230,350,430,410),true),
        node(4,"Карточка Бета",UiBounds(510,100,990,460),true,role="card"),
        node(5,"1490 руб",UiBounds(530,170,700,220),ocr=true),node(6,"Открыть",UiBounds(750,350,970,410),true)))
    @Test fun mixedLanguageCardsKeepTheirOwnPriceAndControlIds() {
        val text=UiSpatialFacts.describe(page(),1000)
        assertTrue(text.contains("box#1 contains price=#2 controls=#3"))
        assertTrue(text.contains("box#4 contains price=#5 controls=#6"))
        assertFalse(text.contains("price=#2 controls=#6"))
        assertFalse(text.contains("¥129"))
        assertTrue(text.contains("d=7 snapshot=41 geometry-only"))
    }
    @Test fun overlappingContainersStayAmbiguousWithoutInventingZOrder() {
        val base=page()
        val changed=base.copy(elements=base.elements+node(8,"Overlap",UiBounds(10,120,460,470),true,role="card"))
        val text=UiSpatialFacts.describe(changed,1000)
        assertTrue(text.contains("ambiguous-box="))
        assertFalse(text.contains("box#1 contains price=#2"))
    }
    @Test fun selectionDisabledAndKeyboardOverlapRemainExplicit() {
        val base=page()
        val snap=base.copy(imeVisible=true,imeTopNorm=300,elements=base.elements.map {when(it.id){3->it.copy(enabled=false);6->it.copy(selected=true);else->it}})
        val text=UiSpatialFacts.describe(snap,1200)
        assertTrue("disabled=#3" in text)
        assertTrue("selected=#6" in text)
        assertTrue("IME-overlap=" in text)
    }
    @Test fun passwordValuesCannotEscapeThroughNodesFocusOrOcrCopies() {
        val secret="hiddenProbeSecret"
        val base=page()
        val snap=base.copy(focusedInput=FocusedInputSnapshot(7,secret,isPassword=true),
            ocrSummary="【端侧通用视觉场景图】 $secret",
            elements=base.elements+node(7,"Password",UiBounds(50,600,500,670)).copy(editable=true,value=secret,resourceId="password")+
                node(8,secret,UiBounds(50,600,500,670),ocr=true))
        val text=snap.formatForAgent(4000,includeSpatialFacts=true)
        assertFalse(text.contains(secret))
        assertTrue(text.contains("[private]") || text.contains("***"))
    }
    @Test fun optOutSmallBudgetsAndSnapshotIsolationArePreserved() {
        assertFalse(page().formatForAgent(1000).contains("SPATIAL"))
        assertFalse(page().formatForAgent(4000,includeSpatialFacts=false).contains("SPATIAL"))
        assertTrue(page().copy(displayId=9,snapshotId=99).formatForAgent(4000,true).contains("d=9 snapshot=99"))
        val many=page().copy(elements=(1..10000).map { node(it,"row",UiBounds(20,20,70,60),true) })
        assertTrue(UiSpatialFacts.describe(many,160).length<=160)
    }
}
