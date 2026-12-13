package ai.sol.next.core.agent

import ai.sol.next.core.graph.OsDriverPort
import ai.sol.next.core.graph.SolInstantIntentLauncher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class HostedGameEntryTest {
    private val goal="你给我打开微信，然后玩一把斗地主"
    private val request=HostedGameEntry.parse(goal)!!
    private fun item(id:Int,name:String,y:Int=400,selected:Boolean=false)=UiElement(id,"button",name,
        resourceId="view_$id",bounds=UiBounds(120,y,480,y+45),clickable=true,selected=selected)
    private fun frame(vararg nodes:UiElement,activity:String="LauncherUI",display:Int=7)=UiSnapshot(
        snapshotId=1,displayId=display,pkg="com.tencent.mm",activity=activity,elements=nodes.toList())
    private fun home()=frame(item(1,"微信",900),item(2,"通讯录",900),item(3,"发现",900),item(4,"我",900))
    private fun discover()=home().copy(elements=home().elements.map {if(it.id==3)it.copy(selected=true) else it}+
        listOf(item(6,"朋友圈"),item(7,"小程序",700)))
    private fun library()=frame(item(8,"我的小程序",70),item(9,"最近使用",150),item(10,"斗地主",340))
    private fun game()=frame(item(11,"斗地主",30),item(12,"开始游戏",760),activity="com.tencent.mm.plugin.appbrand.ui.AppBrandUI")
    private class Port(private val frames:List<UiSnapshot>):OsDriverPort {
        var reads=0
        val clicks=mutableListOf<Int?>()
        override fun isConnected()=true
        override fun currentForegroundPackage()="com.tencent.mm"
        override fun readUiGraphSummary()=""
        override suspend fun tap(xNorm:Int,yNorm:Int):String=error("no guessed coordinates")
        override suspend fun swipe(x1:Int,y1:Int,x2:Int,y2:Int,durationMs:Long):String=error("no guessed swipe")
        override suspend fun openApp(query:String):String=error("never reopen host")
        override suspend fun globalAction(action:String):String=error("no back or home")
        override suspend fun awaitForegroundChange(timeoutMs:Long) {}
        override suspend fun captureGroundedSnapshot(includeAnnotatedImage:Boolean,encodeImage:Boolean):UiSnapshot =
            frames[(reads++).coerceAtMost(frames.lastIndex)]
        override suspend fun groundedClick(id:Int?,text:String?,xNorm:Int?,yNorm:Int?,longPress:Boolean,longPressDurationMs:Long):GroundedActionResult {
            clicks+=id
            return GroundedActionResult(true,"received")
        }
    }
    @Test fun openingHostRetainsTheFullGameObjective() {
        for(s in listOf(goal,"打开微信玩一把斗地主","在微信里玩一局欢乐斗地主","用微信玩两把五子棋","微信打开《欢乐斗地主》小游戏")) {
            val p=HostedGameEntry.parse(s)
            assertNotNull(s,p)
            assertEquals("com.tencent.mm",p!!.packageName)
            assertEquals(s,p.goal)
            val plan=SolInstantIntentLauncher.plan(s,"ai.sol.next")
            assertTrue(s,plan is SolInstantIntentLauncher.InstantPlan.PrelaunchForLlm)
            assertEquals("微信",(plan as SolInstantIntentLauncher.InstantPlan.PrelaunchForLlm).app)
            assertEquals("",plan.searchDeepLinkQuery)
            assertNull(SolInstantIntentLauncher.plan(s,"com.tencent.mm"))
        }
        assertEquals("斗地主",request.game)
        assertEquals("欢乐斗地主",HostedGameEntry.parse("打开微信玩一把欢乐斗地主，然后赢下这一局")!!.game)
        assertEquals("欢乐斗地主",HostedGameEntry.parse("微信打开《欢乐斗地主》小游戏")!!.game)
        assertEquals("小岛探险",HostedGameEntry.parse("在微信里玩两局《小岛探险》")!!.game)
        assertEquals("在微信里玩两局《小岛探险》",HostedGameEntry.parse("在微信里玩两局《小岛探险》")!!.goal)
    }
    @Test fun explanationsAndOtherWechatActionsAreUnchanged() {
        for(s in listOf("如何打开微信玩斗地主","请解释微信小游戏","不要打开微信玩斗地主","打开微信","微信发消息给斗地主群", "打开微信查看游戏公众号","打开欢乐斗地主玩一局","微信打开支付","在微信里玩一局斗地主，不要操作"))
            assertNull(s,HostedGameEntry.parse(s))
    }
    @Test fun followsVisibleEntrancesOnceAndKeepsTheMatchPending()=runTest {
        val p=Port(listOf(home(),home(),discover(),discover(),library(),library(),game()))
        val result=HostedGameEntry.prepare(request,p)
        assertEquals(listOf(3,7,10),p.clicks)
        assertEquals(3,result.actions)
        assertTrue(result.entered)
        assertTrue(result.note.contains(goal))
        assertTrue(result.note.contains("核验结算画面"))
    }
    @Test fun alreadyInTheGameNeverReturnsToTheHost()=runTest {
        val p=Port(listOf(game()))
        val result=HostedGameEntry.prepare(request,p)
        assertTrue(result.entered)
        assertTrue(p.clicks.isEmpty())
        assertEquals(1,p.reads)
    }
    @Test fun currentRecentAppCanBeOpenedWithoutDiscoverRoundTrip()=runTest {
        val p=Port(listOf(library(),library(),game()))
        assertTrue(HostedGameEntry.prepare(request,p).entered)
        assertEquals(listOf(10),p.clicks)
    }
    @Test fun sameNamedChatAndAnotherGameDoNotCountAsTheRequestedGame()=runTest {
        val chat=home().copy(elements=home().elements+item(10,"斗地主"))
        assertEquals(3,HostedGameEntry.target(request,chat)?.id)
        val wrong=library().copy(elements=listOf(item(8,"我的小程序"),item(10,"JJ斗地主")))
        val p=Port(listOf(wrong))
        assertFalse(HostedGameEntry.prepare(request,p).entered)
        assertTrue(p.clicks.isEmpty())
        val activeUnknown=game().copy(elements=listOf(item(13,"开始游戏")))
        val q=Port(listOf(activeUnknown))
        assertFalse(HostedGameEntry.prepare(request,q).entered)
        assertTrue(q.clicks.isEmpty())
    }
    @Test fun aPendingLaunchIsObservedWithoutRepeatingTheClick()=runTest {
        val p=Port(listOf(library()))
        val result=HostedGameEntry.prepare(request,p)
        assertEquals(listOf(10),p.clicks)
        assertFalse(result.entered)
        assertTrue(result.note.contains("等待页面变化"))
    }
    @Test fun taskSteeringAndDisplayChangesPreventTheNextAction()=runTest {
        val p=Port(listOf(home(),home().copy(displayId=12)))
        assertFalse(HostedGameEntry.prepare(request,p).entered)
        assertTrue(p.clicks.isEmpty())
        val q=Port(listOf(library()))
        assertFalse(HostedGameEntry.prepare(request,q,gate={false}).entered)
        assertTrue(q.clicks.isEmpty())
    }
    @Test fun ambiguousOrMovedEntrancesRequireFreshObservation()=runTest {
        val duplicated=library().copy(elements=library().elements+item(20,"斗地主",600))
        assertNull(HostedGameEntry.target(request,duplicated))
        val moved=library().copy(elements=library().elements.map {it.copy(bounds=UiBounds(300,350,500,450))})
        val p=Port(listOf(library(),moved))
        assertFalse(HostedGameEntry.prepare(request,p).entered)
        assertTrue(p.clicks.isEmpty())
    }
    @Test fun allResultsAndChatsAreNotMiniProgramSearchScope()=runTest {
        val mixed=frame(item(30,"综合",160,true),item(31,"小程序",160),item(32,"公众号",160),item(10,"斗地主"),activity="SearchUI")
        val p=Port(listOf(mixed))
        assertFalse(HostedGameEntry.prepare(request,p).entered)
        assertTrue(p.clicks.isEmpty())
        assertNull(HostedGameEntry.target(request,mixed))
        val mini=mixed.copy(elements=mixed.elements.map {it.copy(selected=it.id==31)})
        assertEquals(10,HostedGameEntry.target(request,mini)?.id)
    }
    @Test fun existingCatalogAliasesRetainExplicitGameChoices() {
        val alternatives=frame(item(8,"我的小程序"),item(10,"欢乐斗地主"),item(11,"腾讯欢乐斗地主"),
            item(12,"欢乐麻将"),item(13,"每日天气"),item(14,"游戏大厅"))
        assertEquals(10,HostedGameEntry.target(request,alternatives)?.id)
        val brand=alternatives.copy(elements=alternatives.elements.filter {it.id!=10})
        assertEquals(11,HostedGameEntry.target(request,brand)?.id)
        val specific=HostedGameEntry.parse("微信玩一局JJ斗地主")!!
        assertNull(HostedGameEntry.target(specific,alternatives))
        assertEquals(20,HostedGameEntry.target(specific,alternatives.copy(elements=alternatives.elements+item(20,"JJ斗地主")))?.id)
        val ambiguous=alternatives.copy(elements=alternatives.elements+item(21,"欢乐斗地主",650))
        assertNull(HostedGameEntry.target(request,ambiguous))
        assertEquals(listOf("小岛探险"),HostedGameEntry.titles(HostedGameEntry.parse("微信玩一把小岛探险")!!))
    }
    private inner class SearchPort(val wrongScope:Boolean=false):OsDriverPort {
        private val search=UiElement(30,"input","搜索",hint="搜索小程序",resourceId="search_input",
            bounds=UiBounds(80,80,720,140),clickable=true,editable=true)
        var page=frame(item(8,"我的小程序",30),search)
        var writes=0
        var submits=0
        val clicks=mutableListOf<Int?>()
        override fun isConnected()=true
        override fun currentForegroundPackage()="com.tencent.mm"
        override fun readUiGraphSummary()=""
        override suspend fun tap(xNorm:Int,yNorm:Int):String=error("no coordinate guess")
        override suspend fun swipe(x1:Int,y1:Int,x2:Int,y2:Int,durationMs:Long):String=error("no swipe")
        override suspend fun openApp(query:String):String=error("no reopen")
        override suspend fun globalAction(action:String):String=error("no backtracking")
        override suspend fun awaitForegroundChange(timeoutMs:Long) {}
        override suspend fun captureGroundedSnapshot(includeAnnotatedImage:Boolean,encodeImage:Boolean)=page
        override suspend fun groundedClick(id:Int?,text:String?,xNorm:Int?,yNorm:Int?,longPress:Boolean,longPressDurationMs:Long):GroundedActionResult {
            clicks+=id
            when(id) {
                30 -> page=frame(item(8,if(wrongScope)"搜一搜" else "搜索小程序",30),search.copy(focused=true),
                    item(31,"搜索",85).copy(bounds=UiBounds(800,80,980,140)),activity="SearchUI")
                31 -> {
                    submits++
                    page=frame(item(8,"搜索小程序",30),search.copy(value=request.game,label=request.game),
                        item(10,"欢乐斗地主",380),activity="SearchUI")
                }
                10 -> page=game().copy(elements=game().elements.map {if(it.id==11)it.copy(label="欢乐斗地主") else it})
                else -> error("unexpected target $id")
            }
            return GroundedActionResult(true,"ack")
        }
        override suspend fun groundedType(id:Int?,target:String?,text:String,clear:Boolean,submit:Boolean):GroundedActionResult {
            writes++
            assertEquals(30,id)
            assertFalse(submit)
            page=page.copy(elements=page.elements.map {if(it.id==30)it.copy(value=text,label=text) else it},
                focusedInput=FocusedInputSnapshot(30,text,"搜索小程序"))
            return GroundedActionResult(true,"read back",verifiedReadback=text)
        }
    }
    @Test fun dedicatedSearchSubmitsOnceAndOpensOnlyTheMatchingMiniProgram()=runTest {
        val p=SearchPort()
        val result=HostedGameEntry.prepare(request,p)
        assertTrue(result.note,result.entered)
        assertEquals(listOf(30,31,10),p.clicks)
        assertEquals(1,p.writes)
        assertEquals(1,p.submits)
    }
    @Test fun leavingMiniProgramScopeNeverTypesOrSubmits()=runTest {
        val p=SearchPort(wrongScope=true)
        val result=HostedGameEntry.prepare(request,p)
        assertFalse(result.entered)
        assertEquals(listOf(30),p.clicks)
        assertEquals(0,p.writes)
        assertEquals(0,p.submits)
    }
}
