package ai.sol.next.core.agent

import ai.sol.next.core.graph.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalDecisionTest {
    private fun node(id:Int, label:String, res:String) =
        UiElement(id,"button",label,resourceId=res,clickable=true,bounds=UiBounds(40,id*100,360,id*100+55))
    private val sample = UiSnapshot(1,4,pkg="test.calendar",activity="Main",
        elements=listOf(node(1,"日程","calendar/button"),node(2,"日程","calendar/nav")))

    @Test fun learnsFromVerifiedOutcomesAndSurvivesRestart() {
        val model=LocalActionRanker()
        assertNull(model.choose(sample,"日程"))
        val options=model.candidates(sample,"日程")
        repeat(4) { model.feedback(options[0],false); model.feedback(options[1],true) }
        assertEquals(2,model.choose(sample,"日程")?.element?.id)
        val bytes=Json.encodeToString(model.export())
        assertFalse(bytes.contains("calendar"))
        assertFalse(bytes.contains("日程"))
        val next=LocalActionRanker().apply { restore(Json.decodeFromString(bytes)) }
        assertEquals(8L,next.export().observations)
        val moved=sample.copy(elements=sample.elements.reversed().map { it.copy(id=it.id+9) })
        assertEquals(11,next.choose(moved,"日程")?.element?.id)
        assertNull(next.choose(sample.copy(pkg="test.other"),"日程"))
        repeat(18) { next.feedback(options[0],true);next.feedback(options[1],false) }
        assertEquals(1,next.choose(sample,"日程")?.element?.id)
        assertNull(next.choose(sample,"消息"))
        assertNull(next.choose(sample.copy(elements=sample.elements.map {it.copy(enabled=false)}),"日程"))
    }
    @Test fun replayRiskDiffersFromConnectivity() {
        val barrier=RetryBarrier("打开相册")
        assertEquals(450L,ExecutionPolicy.retryDelay("socket timeout",0,barrier.uncertainWrite))
        assertNull(ExecutionPolicy.retryDelay("401 unauthorized",0,false))
        assertNull(ExecutionPolicy.retryDelay("not found",0,false))
        assertEquals(4000L,ExecutionPolicy.retryDelay("429",0,false))
        barrier.steer("发送这张图片")
        barrier.start("ui_click")
        assertNull(ExecutionPolicy.retryDelay("timeout",0,barrier.uncertainWrite))
        assertFalse(ExecutionPolicy.shouldRetryScheduled("网络超时","帮我提交",true))
        assertFalse(ExecutionPolicy.shouldRetryScheduled("已停止","查看日历",true))
        assertFalse(ExecutionPolicy.shouldRetryScheduled("已启动","查询",true))
        assertTrue(ExecutionPolicy.shouldRetryScheduled("网络超时","查询天气",true))
    }
    @Test fun onlyUnfinishedAssignmentsCanResume() {
        val records=listOf(TeamEntry("t","x","1","打开日历",10,"done"),
            TeamEntry("t","x","2","打开时钟",11,"interrupted"))
        val goals=records.map{it.goal}
        assertEquals(listOf(records[1]),ResumePlan.recover(records,"t",goals,20))
        assertTrue(ResumePlan.recover(records,"other",goals,20).isEmpty())
        assertTrue(ResumePlan.recover(records,"t",goals,SolTeamJournal.TTL+21).isEmpty())
        assertTrue(ResumePlan.recover(records.map{it.copy(state="running")},"t",goals,20).isEmpty())
        assertEquals(listOf("收集数据","整理摘要"),SolMultiTaskSplitter.splitRelay("接力：收集数据；整理摘要"))
        assertTrue(SolMultiTaskSplitter.splitParallelTasks("接力：打开淘宝；打开京东").isEmpty())
    }
    @Test fun allOrNothingParser() {
        assertEquals(3,LocalScreenAgent.parse("打开日历，然后点击日程，读取页面")?.steps?.size)
        assertEquals(2,LocalScreenAgent.parse("打开淘宝搜索无线耳机")?.steps?.size)
        assertNull(LocalScreenAgent.parse("打开微信，然后随便发一条消息"))
        assertNull(LocalScreenAgent.parse("点击付款"))
        assertNull(LocalScreenAgent.parse("点击第一个"))
    }

    @Test fun directSearchCannotExtractAnActionFromAQuestionNegationOrCondition() {
        for (goal in listOf("打开淘宝不要搜索耳机", "在淘宝里别搜索耳机", "打开淘宝后搜索耳机吗。",
            "打开淘宝搜索耳机？", "打开淘宝如果有搜索框就搜索耳机", "搜索耳机并截图",
            "打开淘宝搜索耳机并点开详情", "打开淘宝搜索耳机并读取页面",
            "open Maps then search for Coffee?", "open Maps then search for Coffee unless busy",
            "open Maps then search for Coffee and read the page", "search for Coffee if available",
            "open Maps and don't search for Coffee")) {
            assertNull(goal, LocalScreenAgent.parse(goal))
        }
        for ((goal, expected) in listOf("打开日历后搜索开会" to "开会",
            "open Maps and search for Coffee" to "Coffee", "launch Maps then SEARCH  FOR Central Park" to "Central Park",
            "在淘宝上搜索耳机" to "耳机", "打开淘宝搜索怎么打开微信" to "怎么打开微信")) {
            assertEquals(goal, expected, LocalScreenAgent.parse(goal)?.directQuery)
        }
        val multi = checkNotNull(LocalScreenAgent.parse("打开淘宝搜索耳机后读取页面"))
        assertNull(multi.directQuery)
        assertEquals(listOf(LocalScreenAgent.Verb.OPEN, LocalScreenAgent.Verb.SEARCH, LocalScreenAgent.Verb.READ),
            multi.steps.map { it.verb })
    }

    @Test fun naturalLanguageCalendarReadRequestsStayOnTheLocalSafePath() {
        assertEquals(
            listOf(LocalScreenAgent.Step(LocalScreenAgent.Verb.OPEN,"日历"),
                LocalScreenAgent.Step(LocalScreenAgent.Verb.FIND,"日程")),
            LocalScreenAgent.parse("在日历里查找日程")?.steps,
        )
        assertEquals(
            listOf(LocalScreenAgent.Step(LocalScreenAgent.Verb.OPEN,"日历"),
                LocalScreenAgent.Step(LocalScreenAgent.Verb.FIND,"日程")),
            LocalScreenAgent.parse("打开日历，查找日程")?.steps,
        )
        assertEquals(
            listOf(LocalScreenAgent.Step(LocalScreenAgent.Verb.OPEN,"日历"),
                LocalScreenAgent.Step(LocalScreenAgent.Verb.CHECK,"日程")),
            LocalScreenAgent.parse("打开日历后确认显示日程")?.steps,
        )
    }

    private class Port(private val changes:Boolean=true,private val preset:UiSnapshot?=null,
                       private val slow:Boolean=false):OsDriverPort {
        var presses=0
        override fun isConnected()=true
        override fun currentForegroundPackage()="test.calendar"
        override fun readUiGraphSummary()=""
        override suspend fun tap(xNorm:Int,yNorm:Int)=""
        override suspend fun swipe(x1:Int,y1:Int,x2:Int,y2:Int,durationMs:Long)=""
        override suspend fun openApp(query:String)=""
        override suspend fun globalAction(action:String)=""
        override suspend fun captureGroundedSnapshot(includeAnnotatedImage:Boolean,encodeImage:Boolean):UiSnapshot {
            if(preset!=null) return preset
            val switched=presses>0 && changes
            return UiSnapshot(if(switched)2 else 1,7,pkg="test.calendar",activity=if(switched)"detail" else "main",
                elements=listOf(UiElement(1,"button",if(switched && slow && !includeAnnotatedImage)"加载中" else if(switched)"已安排" else "日程",bounds=UiBounds(20,20,80,80),clickable=true),
                    UiElement(2,"text","日期",bounds=UiBounds(20,100,80,180))))
        }
        override suspend fun groundedClick(id:Int?,text:String?,xNorm:Int?,yNorm:Int?,longPress:Boolean,longPressDurationMs:Long):GroundedActionResult {
            presses++
            return GroundedActionResult(true,"ok")
        }
    }
    @Test fun doNotReplayAnAlreadySatisfiedNavigation() = runBlocking {
        val frame=sample.copy(displayId=7,elements=listOf(
            node(1,"Timer","title").copy(bounds=UiBounds(0,0,250,90)),
            node(2,"Timer","tab").copy(bounds=UiBounds(460,880,580,980)),
            node(3,"00","display")))
        val model=LocalActionRanker()
        val port=Port(preset=frame)
        val outcome=LocalScreenAgent.run(LocalScreenAgent.parse("tap Timer, verify 00, read screen")!!,
            port,model,SolSensitiveGuard.SensitivePolicy(),"test.calendar",7)!!
        assertTrue(outcome.verified)
        assertEquals(0,port.presses)
        assertEquals(0L,model.export().observations)
    }

    @Test fun lateContentIsReadAgainWithoutRepeatingThePress() = runBlocking {
        val p=Port(slow=true)
        val m=LocalActionRanker()
        val res=LocalScreenAgent.run(LocalScreenAgent.parse("点击日程，确认显示已安排")!!,p,m,
            SolSensitiveGuard.SensitivePolicy(),"test.calendar",7)!!
        assertTrue(res.verified)
        assertEquals(1,p.presses)
        assertEquals(1L,m.export().observations)
    }
    private class SequencePort(val frames:List<UiSnapshot>,val source:Port=Port()): OsDriverPort by source {
        var reads=0
        // Both paths must advance this sequence. Delegating the default method
        // would read the source's independent page instead of these frames.
        override suspend fun captureControlPage()=captureGroundedSnapshot(false,false)
        override suspend fun captureGroundedSnapshot(includeAnnotatedImage:Boolean,encodeImage:Boolean):UiSnapshot {
            return frames[(reads++).coerceAtMost(frames.lastIndex)]
        }
        override suspend fun awaitForegroundChange(timeoutMs:Long) {}
    }

    @Test fun waitPastOldFramesClockAndUnrelatedAnimationBeforeLearning() = runBlocking {
        val first=sample.copy(displayId=7,elements=listOf(node(1,"Timer","tab"),node(2,"10:00 PM","clock")))
        val later=first.copy(elements=first.elements+node(3,"Loading","hint"))
        val final=later.copy(elements=listOf(node(1,"Timer","tab").copy(selected=true),node(2,"00","digits")))
        val p=SequencePort(listOf(first,first,later,first,final))
        val m=LocalActionRanker()
        val out=LocalScreenAgent.run(LocalScreenAgent.parse("tap Timer, verify 00, read screen")!!,
            p,m,SolSensitiveGuard.SensitivePolicy(),"test.calendar",7)!!
        assertTrue(out.verified)
        assertTrue("已找到 00" in out.reply)
        assertEquals(5,p.reads)
        assertEquals(1,p.source.presses)
        assertEquals(1L,m.export().observations)
    }

    @Test fun sameTextFromAnOldPageOrAnotherDisplayIsNotEvidence() = runBlocking {
        val first=sample.copy(displayId=7,elements=listOf(node(1,"列表","tab"),node(2,"5090","query")))
        val loading=first.copy(elements=first.elements+node(3,"加载中","spinner"))
        val results=first.copy(elements=listOf(node(1,"列表","tab"),node(2,"RTX5090","result")))
        for(last in listOf(loading,results.copy(displayId=3),results.copy(pkg="test.other"),
            results.copy(elements=listOf(node(1,"列表","tab"),node(2,"50900","amount"))))) {
            val p=SequencePort(listOf(first,loading,last))
            val m=LocalActionRanker()
            val res=LocalScreenAgent.run(LocalScreenAgent.parse("点击列表，确认显示5090")!!,
                p,m,SolSensitiveGuard.SensitivePolicy(),"test.calendar",7)!!
            assertFalse(res.verified)
            assertEquals(1,p.source.presses)
            assertEquals(0L,m.export().observations)
        }
    }

    @Test fun verifiesLiveReadbackInsteadOfDispatchAcknowledgement() = runBlocking {
        val plan=LocalScreenAgent.parse("点击日程，确认显示已安排，读取页面")!!
        for (success in listOf(true,false)) {
            val port=Port(success)
            val outcome=LocalScreenAgent.run(plan,port,LocalActionRanker(),SolSensitiveGuard.SensitivePolicy(),"test.calendar",7)!!
            assertEquals(success,outcome.verified)
            assertEquals(1,port.presses)
            if(success)assertTrue(outcome.reply.contains("已安排"))
        }
    }
}
