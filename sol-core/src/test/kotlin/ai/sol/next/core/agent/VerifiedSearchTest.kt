package ai.sol.next.core.agent

import ai.sol.next.core.graph.OsDriverPort
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class VerifiedSearchTest {
    private val field=UiElement(2,"input","搜索",hint="搜索商品",resourceId="search_input",
        bounds=UiBounds(40,80,860,145),clickable=true,editable=true)
    private val other=field.copy(id=1,hint="请输入地址",label="输入地址",resourceId="address")
    private val focus=field.copy(focused=true)
    private val typed=focus.copy(label="耳机",value="耳机")
    private val item=UiElement(8,"button","耳机 蓝色 199 元",bounds=UiBounds(40,320,680,465),clickable=true)
    private fun frame(vararg elements:UiElement)=UiSnapshot(1,7,pkg="app.shop",activity="Shop",elements=elements.toList(),
        focusedInput=elements.singleOrNull { it.focused }?.let {FocusedInputSnapshot(it.id,it.value,it.hint)})
    private class Port(val snapshots:List<UiSnapshot>):OsDriverPort {
        val clicks=mutableListOf<Int?>()
        var writes=0;var enters=0;var reads=0
        override fun isConnected()=true
        override fun currentForegroundPackage()="app.shop"
        override fun readUiGraphSummary()=""
        override suspend fun tap(xNorm:Int,yNorm:Int):String=error("no coordinate fallback")
        override suspend fun swipe(x1:Int,y1:Int,x2:Int,y2:Int,durationMs:Long)=""
        override suspend fun openApp(query:String)=""
        override suspend fun globalAction(action:String):String=error("no blind submit")
        override suspend fun awaitForegroundChange(timeoutMs:Long) {}
        override suspend fun captureGroundedSnapshot(includeAnnotatedImage:Boolean,encodeImage:Boolean):UiSnapshot =
            snapshots[(reads++).coerceAtMost(snapshots.lastIndex)]
        override suspend fun groundedClick(id:Int?,text:String?,xNorm:Int?,yNorm:Int?,longPress:Boolean,longPressDurationMs:Long):GroundedActionResult {
            clicks+=id;return GroundedActionResult(true,"dispatched")
        }
        override suspend fun groundedType(id:Int?,target:String?,text:String,clear:Boolean,submit:Boolean):GroundedActionResult {
            assertFalse(submit);assertEquals(2,id);writes++
            return GroundedActionResult(true,"typed",verifiedReadback=text)
        }
        suspend fun run(initial:UiSnapshot,gate:()->Boolean={true})=
            VerifiedSearch.run(initial,"耳机",this,{gate()},enter={enters++;true})
    }
    @Test fun anUnconfirmedSearchIsNeverReplayedByTheNextExecutor() = runBlocking {
        val port=Port(listOf(frame(typed)))
        val result=port.run(frame(focus))
        assertNull(result.evidence)
        assertTrue(result.dispatchUncertain)
        assertEquals(1,port.writes)
        assertEquals(1,port.enters)
        assertFalse(port.run(frame(other)).dispatchUncertain)
    }

    @Test fun onlyExplicitSearchFieldIsUsedAndResultsAreReadOnce()=runBlocking {
        val port=Port(listOf(frame(other,focus),frame(other,typed),frame(item)))
        val result=port.run(frame(other,field))
        assertEquals(item.label,result.evidence)
        assertEquals(listOf(2),port.clicks);assertEquals(1,port.writes);assertEquals(1,port.enters)
    }
    @Test fun rejectsAmbiguousEditorsPasswordsAndMessageFields()=runBlocking {
        for(snapshot in listOf(frame(field,field.copy(id=3)),frame(other),
            frame(field.copy(resourceId="pwd",hint="搜索密码")),frame(field.copy(resourceId="chat_message")),
            frame(focus).copy(focusedInput=FocusedInputSnapshot(2,"","搜索",true)))) {
            val port=Port(listOf(snapshot))
            assertNull(port.run(snapshot).evidence)
            assertTrue(port.clicks.isEmpty());assertEquals(0,port.writes);assertEquals(0,port.enters)
        }
    }
    @Test fun foreignFocusOrTakeoverAfterClickStopsBeforeTyping()=runBlocking {
        for(after in listOf(frame(other.copy(focused=true)),frame(focus).copy(displayId=8),frame(focus).copy(pkg="other.app"))) {
            val port=Port(listOf(after))
            assertNull(port.run(frame(field)).evidence)
            assertEquals(0,port.writes);assertEquals(0,port.enters);assertEquals(listOf(2),port.clicks)
        }
    }
    @Test fun aSteerDuringWriteOrMismatchedReadbackPreventsSubmit()=runBlocking {
        val port=Port(listOf(frame(typed)))
        assertNull(port.run(frame(focus)){port.writes==0}.evidence)
        assertEquals(0,port.enters)
        val mismatch=Port(listOf(frame(typed.copy(value="耳机旧词"))))
        assertNull(mismatch.run(frame(focus)).evidence)
        assertEquals(0,mismatch.enters)
    }
    @Test fun unchangedContentAndKeywordEchoAreNotResults()=runBlocking {
        val port=Port(listOf(frame(typed,item),frame(typed,item,item.copy(id=9,label="耳机"))))
        assertNull(port.run(frame(focus,item)).evidence)
        assertEquals(1,port.enters);assertEquals(1,port.writes)
    }
    @Test fun decoratedSearchEntranceOpensAnObfuscatedEditor()=runBlocking {
        val entry=UiElement(10,"button","搜你喜欢的",resourceId="entry_a7",bounds=UiBounds(30,65,940,150),clickable=true)
        val editor=focus.copy(label="",hint="",resourceId="a12",className="android.widget.EditText")
        val readback=editor.copy(label="耳机",value="耳机")
        val port=Port(listOf(frame(editor),frame(readback),frame(item)))
        val result=port.run(frame(entry))
        assertEquals(item.label,result.evidence)
        assertEquals(listOf(10),port.clicks);assertEquals(1,port.writes);assertEquals(1,port.enters)
    }
    @Test fun aSearchBarAndNestedIconAreOneEntrance()=runBlocking {
        val outer=UiElement(10,"button","热门商品",resourceId="search_bar",bounds=UiBounds(30,65,940,150),clickable=true)
        val icon=UiElement(11,"button","搜索",resourceId="search_icon",bounds=UiBounds(60,80,100,125),clickable=true)
        val port=Port(listOf(frame(focus),frame(typed),frame(item)))
        val result=port.run(frame(outer,icon))
        assertEquals(item.label,result.evidence)
        assertEquals(listOf(10),port.clicks);assertEquals(1,port.writes);assertEquals(1,port.enters)
    }
    @Test fun distinctSearchEntrancesAreNeverGuessed()=runBlocking {
        val left=UiElement(10,"button","搜索商品",bounds=UiBounds(30,65,440,150),clickable=true)
        val right=UiElement(11,"button","搜索店铺",bounds=UiBounds(540,65,940,150),clickable=true)
        val port=Port(listOf(frame(left,right)))
        assertNull(port.run(frame(left,right)).evidence)
        assertTrue(port.clicks.isEmpty());assertEquals(0,port.writes);assertEquals(0,port.enters)
    }
    @Test fun waitsForEntranceAndEditorWithoutRepeatingClick()=runBlocking {
        val entry=UiElement(10,"button","搜索宝贝",bounds=UiBounds(30,65,940,150),clickable=true)
        val empty=frame()
        val port=Port(listOf(empty,empty,frame(entry),empty,empty,empty,empty,empty,frame(focus),frame(typed),frame(item)))
        assertEquals(item.label,port.run(empty).evidence)
        assertEquals(listOf(10),port.clicks);assertEquals(1,port.writes);assertEquals(1,port.enters)
    }
    @Test fun aUniqueEditorOnAnExplicitSearchPageNeedsNoResourceName()=runBlocking {
        val editor=focus.copy(label="",hint="",resourceId="a12",className="android.widget.EditText")
        fun page(e:UiElement)=frame(e).copy(activity="SearchActivity")
        val port=Port(listOf(page(editor.copy(label="耳机",value="耳机")),frame(item)))
        assertEquals(item.label,port.run(page(editor)).evidence)
        assertTrue(port.clicks.isEmpty());assertEquals(1,port.writes);assertEquals(1,port.enters)
    }
    @Test fun aGenericEditorWithoutSearchContextIsNotUsed()=runBlocking {
        val editor=focus.copy(label="",hint="",resourceId="a12",className="android.widget.EditText")
        val port=Port(listOf(frame(editor)))
        assertNull(port.run(frame(editor)).evidence)
        assertTrue(port.clicks.isEmpty());assertEquals(0,port.writes);assertEquals(0,port.enters)
    }
    @Test fun openingSearchDoesNotAuthorizeALoginField()=runBlocking {
        val entry=UiElement(10,"button","搜索宝贝",bounds=UiBounds(30,65,940,150),clickable=true)
        val login=focus.copy(label="请输入手机号",hint="手机号",resourceId="a12")
        val port=Port(listOf(frame(login)))
        assertNull(port.run(frame(entry)).evidence)
        assertEquals(listOf(10),port.clicks);assertEquals(0,port.writes);assertEquals(0,port.enters)
    }
    @Test fun aDirectSearchLandingIsReadWithoutAnotherSubmission()=runBlocking {
        val page=frame(typed.copy(focused=false),item.copy(clickable=false,resourceId="search_result_title"))
        val port=Port(listOf(page))
        val result=port.run(page)
        assertEquals(item.label,result.evidence)
        assertFalse(result.started);assertFalse(result.submitted)
        assertTrue(port.clicks.isEmpty());assertEquals(0,port.writes);assertEquals(0,port.enters);assertEquals(0,port.reads)
    }
    @Test fun aReadOnlyQueryHeaderAndMatchingProductsVerifySearchLanding() {
        val header=UiElement(9,"button","5090",resourceId="search_query",bounds=UiBounds(40,80,860,145),clickable=true)
        val result=item.copy(label="RTX 5090 显卡 32GB",clickable=false,resourceId="auction_title")
        assertEquals(result.label,VerifiedSearch.resultEvidence(frame(header,result),"5090"))
        assertNull(VerifiedSearch.resultEvidence(frame(header.copy(label="4090"),result),"5090"))
        assertNull(VerifiedSearch.resultEvidence(frame(result),"5090"))
    }
    @Test fun keywordEchoHistoryAndLiveSuggestionsCannotVerifyAResult() {
        val header=typed.copy(focused=false)
        val history=item.copy(label="耳机 搜索历史",resourceId="search_history")
        assertNull(VerifiedSearch.resultEvidence(frame(header,history),"耳机"))
        assertNull(VerifiedSearch.resultEvidence(frame(header,item.copy(label="耳机")),"耳机"))
        assertNull(VerifiedSearch.resultEvidence(frame(header,item).copy(imeVisible=true),"耳机"))
    }
    @Test fun explicitEmptyResultsCompleteASearchWithoutAnotherSubmit()=runBlocking {
        val page=frame(typed.copy(focused=false),item.copy(label="暂无相关商品",clickable=false))
        val port=Port(listOf(page))
        val result=port.run(page)
        assertEquals("搜索「耳机」 · 暂无相关商品",result.evidence)
        assertFalse(result.submitted);assertTrue(port.clicks.isEmpty());assertEquals(0,port.enters)
    }
    @Test fun homeSearchFieldMayOpenAnotherActivityWithANewEditor()=runBlocking {
        val next=focus.copy(resourceId="actual_search_edit")
        val port=Port(listOf(frame(next).copy(activity="SearchActivity"),
            frame(next.copy(label="耳机",value="耳机")).copy(activity="SearchActivity"),frame(item)))
        assertEquals(item.label,port.run(frame(field)).evidence)
        assertEquals(listOf(2),port.clicks);assertEquals(1,port.writes);assertEquals(1,port.enters)
    }
    @Test fun homeRecommendationsDoNotProveAPreviousQueryWasSubmitted() {
        val header=UiElement(9,"button","5090",resourceId="search_query",bounds=UiBounds(40,80,860,145),clickable=true)
        val recommendation=item.copy(label="RTX 5090 显卡 32GB",resourceId="recommendation_title")
        assertNull(VerifiedSearch.resultEvidence(frame(header,recommendation),"5090"))
        val sorting=UiElement(11,"button","综合",bounds=UiBounds(30,180,180,220),clickable=true)
        val filter=sorting.copy(id=12,label="筛选",bounds=UiBounds(750,180,920,220))
        assertEquals(recommendation.label,VerifiedSearch.resultEvidence(frame(header,sorting,filter,recommendation),"5090"))
    }

    @Test fun delayedLandingNeverClicksTheTransientHomeEntry()=runBlocking {
        val stale=frame(field)
        val loading=frame(typed.copy(focused=false))
        val ready=frame(typed.copy(focused=false),item.copy(resourceId="product_title")).copy(activity="SearchResults")
        val port=Port(listOf(stale,stale,loading,loading,ready))
        val r=VerifiedSearch.run(stale,"耳机",port,{true},directRequested=true)
        assertEquals(item.label,r.evidence)
        assertEquals(0,port.writes);assertTrue(port.clicks.isEmpty())
    }
    @Test fun aDirectSearchMayNotSubmitAgainOnAnEchoOrTypeAfterLeavingTheHost()=runBlocking {
        val echo=frame(typed.copy(focused=false))
        val port=Port(listOf(echo))
        assertNull(VerifiedSearch.run(echo,"耳机",port,{true},directRequested=true).evidence)
        assertTrue(port.clicks.isEmpty());assertEquals(0,port.writes)
        val chat=Port(listOf(frame(focus).copy(activity="Chat")))
        val blocked=VerifiedSearch.run(frame(field),"耳机",chat,{true},screenAllowed={it.activity=="Shop"})
        assertNull(blocked.evidence);assertEquals(0,chat.writes)
    }
    @Test fun directLaunchRequiresAnExplicitPairAndPreservesNonProductQueries() {
        for((prompt,q) in listOf("打开淘宝搜索5090" to "5090","你帮我打开京东，然后搜索 USB C" to "USB C",
            "打开飞船商城检索蓝色雨伞" to "蓝色雨伞","打开哔哩哔哩，搜索天文" to "天文")) {
            assertEquals(prompt,q,LocalScreenAgent.parse(prompt)?.directQuery)
        }
        assertNull(LocalScreenAgent.parse("打开商场，搜索风衣，然后查看当前页面")?.directQuery)
        assertNull(LocalScreenAgent.parse("点击商场，然后搜索风衣")?.directQuery)
    }
}
