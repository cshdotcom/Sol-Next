package ai.sol.next.core.agent

import ai.sol.next.core.graph.OsDriverPort
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class VerifiedSearchLearningTest {
    private class Port(ambiguous:Boolean=false,val succeeds:Boolean=true):OsDriverPort {
        private fun button(id:Int,label:String,rid:String,x:Int)=UiElement(id,"button",label,resourceId=rid,
            className="android.widget.Button",bounds=UiBounds(x,80,x+200,130),clickable=true)
        private val entry=button(1,"搜索","search_primary",30)
        private val alternate=button(2,if(ambiguous)"搜索" else "帮助","alternate_control",650)
        private val editor=UiElement(10,"input","搜索",hint="搜索商品",resourceId="search_input",
            bounds=UiBounds(30,80,700,130),editable=true,clickable=true,focused=true)
        var page=UiSnapshot(1,7,pkg="app.shop",activity="ShopHome",elements=listOf(entry,alternate))
        val initial=page
        val clicks=mutableListOf<Int?>()
        var writes=0
        var query=""
        override fun isConnected()=true
        override fun currentForegroundPackage()="app.shop"
        override fun readUiGraphSummary()=""
        override suspend fun tap(xNorm:Int,yNorm:Int):String=error("No coordinate guessing")
        override suspend fun swipe(x1:Int,y1:Int,x2:Int,y2:Int,durationMs:Long):String=error("No exploration")
        override suspend fun openApp(query:String):String=error("Already on the selected app")
        override suspend fun globalAction(action:String):String=error("No backtracking")
        override suspend fun awaitForegroundChange(timeoutMs:Long) {}
        override suspend fun captureControlPage()=page
        override suspend fun groundedClick(id:Int?,text:String?,xNorm:Int?,yNorm:Int?,longPress:Boolean,longPressDurationMs:Long):GroundedActionResult {
            clicks+=id
            when(id) {
                1 -> page=page.copy(snapshotId=2,activity="SearchActivity",elements=listOf(editor,button(20,"搜索","search_submit",760)),imeVisible=true)
                20 -> page=page.copy(snapshotId=4,elements=listOf(editor.copy(label=query,value=query,focused=false))+
                    if(succeeds)listOf(button(100,"$query 白色商品","result_item",50).copy(bounds=UiBounds(30,300,900,450))) else emptyList(),imeVisible=false)
                else -> error("Unexpected entrance $id")
            }
            return GroundedActionResult(true,"received")
        }
        override suspend fun groundedType(id:Int?,target:String?,text:String,clear:Boolean,submit:Boolean):GroundedActionResult {
            writes++;query=text
            page=page.copy(snapshotId=3,elements=page.elements.map {if(it.id==10)it.copy(label=text,value=text) else it},
                focusedInput=FocusedInputSnapshot(10,text,"搜索商品"))
            return GroundedActionResult(true,"readback",verifiedReadback=text)
        }
    }
    @Test fun threeCompleteSearchReceiptsTeachAnEntranceWithoutSavingTheQueries()=runBlocking {
        val memory=AppEntryMemory();val c=memory.context("app.shop","1")!!
        for(q in listOf("耳机","键盘","鼠标")) {
            val p=Port();val result=VerifiedSearch.run(p.initial,q,p,gate={true},learning=c)
            assertNotNull(result.reason,result.evidence)
        }
        assertEquals(3,memory.export().entries.single().successes)
        val p=Port(ambiguous=true)
        assertNotNull(VerifiedSearch.run(p.initial,"显示器",p,gate={true},learning=c).evidence)
        assertEquals(listOf(1,20),p.clicks)
        assertEquals(1,p.writes)
    }
    @Test fun failedResultInvalidatesLearnedSelectionAndNewVersionsDoNotExplore()=runBlocking {
        val memory=AppEntryMemory();val c=memory.context("app.shop","1")!!
        repeat(3) {val p=Port();assertNotNull(VerifiedSearch.run(p.initial,"耳机",p,gate={true},learning=c).evidence)}
        val upgraded=Port(ambiguous=true)
        assertNull(VerifiedSearch.run(upgraded.initial,"耳机",upgraded,gate={true},learning=memory.context("app.shop","2")).evidence)
        assertTrue(upgraded.clicks.isEmpty());assertEquals(0,upgraded.writes)
        val failed=Port(ambiguous=true,succeeds=false)
        assertNull(VerifiedSearch.run(failed.initial,"耳机",failed,gate={true},learning=c).evidence)
        assertEquals(listOf(1,20),failed.clicks)
        assertTrue(memory.export().entries.isEmpty())
    }
}
