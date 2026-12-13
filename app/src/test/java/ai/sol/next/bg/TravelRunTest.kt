package ai.sol.next.bg

import ai.sol.next.core.agent.*
import ai.sol.next.core.graph.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

/** Exercise the actual worker loop with a scripted driver. No network or installed travel apps. */
class TravelRunTest {
    private val ticket = "成都东站 重庆北站 D555 08:00 10:00 ¥88"
    private val ticketResult = """{"op":"result","ids":[2],"values":["成都东站","重庆北站","D555","08:00","10:00","¥88"]}"""
    private val lunch = "重庆 某某面馆 午餐 10:00-20:00 人均¥22"
    private val lunchResult = """{"op":"result","ids":[1],"values":["某某面馆","¥22"]}"""
    private val tap = """{"op":"tap","id":1}"""
    private fun item(id: Int, label: String) = UiElement(id, "text", label,
        bounds = UiBounds(40, id*60, 850, id*60+45), resourceId="line$id", clickable=true)
    private fun page(vararg words: String) = UiSnapshot(1, 8, pkg = "test.tickets",
        elements = words.mapIndexed { index, word -> item(index+1, word) })
    private fun ticketPage() = page("2031-06-11", ticket)
    private fun workflow(local: Boolean = false) = TravelWorkflow(ItineraryPlan(listOf(
        TravelLeg("成都", "重庆", LocalDate.of(2031,6,11), 0, if(local) "公园" else "")
    ), true, "tickets", "maps", false, local))

    private class Host : TravelHost {
        override var account:String? = "tester"
        override var screenReady = true
        override var modelReady = true
        var absent = ""
        var reads = 0
        var infer: suspend (String) -> String = { error("unexpected model request") }
        var prompt: suspend (Boolean) -> String? = { error("unexpected user prompt") }
        override fun launchablePackage(name:String) = if (name == absent) null else "test.$name"
        override fun needsConfirmation(label:String,pkg:String,summary:String) = false
        override suspend fun read(system:String, page:String):String { reads++;return infer(page) }
        override suspend fun ask(id:String,title:String,question:String,manual:Boolean) = prompt(manual)
    }

    private class Phone(var page: UiSnapshot) : OsDriverPort {
        var reads=0
        var clicks=0
        var snapshot:(Int)->UiSnapshot? = { page }
        var click:(Int)->GroundedActionResult = { error("unexpected click") }
        override fun isConnected()=true
        override fun currentForegroundPackage()=page.pkg
        override fun readUiGraphSummary()=""
        override suspend fun tap(xNorm:Int,yNorm:Int):String=error("no ungrounded tap")
        override suspend fun swipe(x1:Int,y1:Int,x2:Int,y2:Int,durationMs:Long):String=error("no ungrounded swipe")
        override suspend fun globalAction(action:String):String=error("no global action")
        override suspend fun openApp(query:String):String=error("use the app-bound activation gate")
        override suspend fun awaitForegroundChange(timeoutMs:Long) { yield() }
        override suspend fun captureGroundedSnapshot(includeAnnotatedImage:Boolean,encodeImage:Boolean)=snapshot(++reads)
        override suspend fun groundedClick(id:Int?,text:String?,xNorm:Int?,yNorm:Int?,longPress:Boolean,
            longPressDurationMs:Long):GroundedActionResult { clicks++;return click(requireNotNull(id)) }
    }

    private suspend fun runTrip(run: TravelRun, phone: Phone, activate:suspend (String)->String? = { null }): Boolean =
        withTimeout(3000) {
            val goals=run.prepare()
            if(goals.size>1) run.useSingleScreen()
            val key=run.goals.single()
            run.beginBatch(run.goals,null,this)
            try { run.process(key,phone,8,"v1",gate={true},progress={},generation={0L},activate=activate) }
            finally { run.endBatch("test ended") }
        }

    @Test fun appFailedToLaunchOnSharedDisplayStillQueriesIndependentApp() = runBlocking {
        val host=Host().apply { infer={ lunchResult } }
        val run=TravelRun(host,workflow(local=true))
        val phone=Phone(page(lunch).copy(pkg="test.maps"))
        val opened=mutableListOf<String>()
        assertFalse(runTrip(run,phone) { pkg ->
            opened+=pkg
            if(pkg=="test.tickets") "应用被占用" else null
        })
        assertEquals(listOf("test.tickets","test.maps"),opened)
        assertEquals("应用被占用",run.flow.graph.row("T1").reason)
        assertEquals(WorkGraph.State.DONE,run.flow.graph.row("F1-0午餐").state)
        assertEquals(WorkGraph.State.BLOCKED,run.flow.graph.row("A1").state)
        assertTrue(run.progressLine().contains("1/3"))
    }

    @Test fun oneInstalledAppLeavesOnlyItsReadyQueries() = runBlocking {
        val host=Host().apply { absent="tickets";infer={ lunchResult } }
        val run=TravelRun(host,workflow(local=true))
        val phone=Phone(page(lunch).copy(pkg="test.maps"))
        assertFalse(runTrip(run,phone) { assertEquals("test.maps",it);null })
        assertEquals(1,host.reads)
        assertEquals(WorkGraph.State.DONE,run.flow.graph.row("F1-0午餐").state)
        assertTrue(run.flow.graph.row("T1").reason.contains("未安装"))
    }

    @Test fun firstUsePromptIsHandledManuallyAndMustRecheckPage() = runBlocking {
        val phone=Phone(page("用户协议","同意","拒绝"))
        val host=Host().apply {
            prompt={ manual -> assertTrue(manual);phone.page=ticketPage();"我已处理，继续" }
            infer={ question -> assertFalse("同意" in question);ticketResult }
        }
        val run=TravelRun(host,workflow())
        assertTrue(runTrip(run,phone))
        assertEquals(0,phone.clicks)
        assertEquals(1,host.reads)
    }

    @Test fun userAcknowledgementCannotStandInForLoginOrForAPrice() = runBlocking {
        val phone=Phone(page("请先登录"))
        val host=Host().apply { prompt={ "我已处理，继续" } }
        val run=TravelRun(host,workflow())
        assertFalse(runTrip(run,phone))
        assertTrue(run.flow.graph.row("T1").reason.contains("登录"))
        assertEquals(0,host.reads)
        assertEquals(0,phone.clicks)
    }

    @Test fun systemDialogCanOnlyBeResolvedManuallyOnTheExpectedDisplay() = runBlocking {
        val phone=Phone(page("允许使用定位").copy(pkg="com.android.permissioncontroller"))
        val host=Host().apply {
            prompt={ manual -> assertTrue(manual);phone.page=ticketPage();"我已处理，继续" }
            infer={ question -> assertFalse("允许使用定位" in question);ticketResult }
        }
        val run=TravelRun(host,workflow())
        assertTrue(runTrip(run,phone) { if(phone.page.pkg==it) null else "应用未就绪" })
        assertEquals(1,host.reads)
        assertEquals(0,phone.clicks)
    }

    @Test fun readSlowPageWithOneInferenceOnly() = runBlocking {
        val phone=Phone(ticketPage())
        phone.snapshot={ when(it) { 1 -> null; 2,3 -> page("加载中…");else -> phone.page } }
        val host=Host().apply { infer={ ticketResult } }
        assertTrue(runTrip(TravelRun(host,workflow()),phone))
        assertEquals(1,host.reads)
        assertTrue(phone.reads>=5)
    }

    @Test fun navigatingBeyondTwentyDistinctPagesCanStillVerifyTheTicket() = runBlocking {
        val phone=Phone(page("第0页"))
        phone.click={
            phone.page=if(phone.clicks==22) ticketPage() else page("第${phone.clicks}页")
            GroundedActionResult(true,"screen changed","native")
        }
        val host=Host().apply { infer={ if(ticket in it) ticketResult else tap } }
        assertTrue(runTrip(TravelRun(host,workflow()),phone))
        assertEquals(22,phone.clicks)
        assertEquals(23,host.reads)
    }

    @Test fun humanTakeoverDuringInferenceDiscardsTheOldClick() = runBlocking {
        val phone=Phone(page("待选择"))
        var generation=0L
        val host=Host().apply {
            infer={
                if(ticket in it) ticketResult
                else { generation++;phone.page=ticketPage();tap }
            }
        }
        val run=TravelRun(host,workflow())
        val key=run.prepare().single()
        run.beginBatch(run.goals,null,this)
        try {
            assertTrue(run.process(key,phone,8,"v1",gate={true},progress={},generation={generation},activate={null}))
        } finally { run.endBatch("test ended") }
        assertEquals(0,phone.clicks)
        assertEquals(2,host.reads)
    }

    @Test fun preferenceQuestionDoesNotBlockAnotherAppAndAnswerResumesOnlyItsItem() = runBlocking {
        val phone=Phone(ticketPage())
        val mealReady=CompletableDeferred<Unit>()
        val host=Host().apply {
            prompt={ manual -> assertFalse(manual);mealReady.await();"上午" }
            infer={ message ->
                when {
                    "用户补充：上午" in message -> ticketResult
                    "用餐" in message -> { mealReady.complete(Unit);lunchResult }
                    "城际" in message -> """{"op":"ask","question":"希望什么时候出发？"}"""
                    else -> """{"op":"unavailable"}"""
                }
            }
        }
        val run=TravelRun(host,workflow(local=true))
        assertFalse(runTrip(run,phone) { pkg ->
            phone.page=if(pkg=="test.maps") page(lunch).copy(pkg=pkg) else ticketPage()
            null
        })
        assertEquals(WorkGraph.State.DONE,run.flow.graph.row("T1").state)
        assertEquals(WorkGraph.State.DONE,run.flow.graph.row("F1-0午餐").state)
        assertEquals(WorkGraph.State.BLOCKED,run.flow.graph.row("A1").state)
        assertEquals(4,host.reads)
    }

    @Test fun pendingTapDoesNotReplayEvenIfModelAsksAgain() = runBlocking {
        val phone=Phone(page("查询"))
        phone.click={ GroundedActionResult(true,"dispatched","accepted_pending_verification") }
        val run=TravelRun(Host().apply { infer={tap} },workflow())
        assertFalse(runTrip(run,phone))
        assertEquals(1,phone.clicks)
        assertTrue(run.flow.graph.row("T1").reason.contains("未重复"))
    }

    @Test fun delayedResultIsReadWithoutAnotherTap() = runBlocking {
        val phone=Phone(page("查询"))
        phone.click={ GroundedActionResult(true,"dispatched","accepted_pending_verification") }
        phone.snapshot={ if(it<6) phone.page else ticketPage() }
        val host=Host().apply { infer={ if(ticket in it) ticketResult else tap } }
        assertTrue(runTrip(TravelRun(host,workflow()),phone))
        assertEquals(1,phone.clicks)
        assertEquals(2,host.reads)
    }

    @Test fun staleHandleWasNeverSentSoReadAgainBeforeDispatching() = runBlocking {
        val phone=Phone(page("查询"))
        phone.click={
            if(phone.clicks==1) GroundedActionResult(false,"stale","stale_handle_blocked")
            else { phone.page=ticketPage();GroundedActionResult(true,"dispatched","accepted_pending_verification") }
        }
        val host=Host().apply { infer={ if(ticket in it) ticketResult else tap } }
        assertTrue(runTrip(TravelRun(host,workflow()),phone))
        assertEquals(2,phone.clicks)
        assertTrue(phone.reads>=6)
    }

    @Test fun wrongDisplayNeverReachesInferenceOrResultValidation() = runBlocking {
        val phone=Phone(ticketPage().copy(displayId=0))
        val host=Host()
        val run=TravelRun(host,workflow())
        assertFalse(runTrip(run,phone))
        assertEquals(0,host.reads)
        assertNull(run.flow.graph.row("T1").result)
    }

    @Test fun wrongDayRetainsSpecificValidationError() = runBlocking {
        val phone=Phone(page("2031-06-12",ticket))
        val run=TravelRun(Host().apply { infer={ticketResult} },workflow())
        assertFalse(runTrip(run,phone))
        assertTrue(run.flow.graph.row("T1").reason.contains("日期"))
    }

    @Test fun accessDenialDoesNotTriggerMoreSearchesOrModelCalls() = runBlocking {
        val host=Host()
        val run=TravelRun(host,workflow())
        assertFalse(runTrip(run,Phone(page("访问被拒绝","你的操作过于频繁，请稍后再试"))))
        assertEquals(0,host.reads)
        assertTrue(run.flow.graph.row("T1").reason.contains("访问受限"))
    }

    @Test fun twoScriptedAppsDrainToOneDisplayWithoutRepeatingAResult() = runBlocking {
        val home="青岛"
        val legs=listOf("济南","威海","临沂","淄博").flatMapIndexed { i,city ->
            val day=LocalDate.of(2031,6,11).plusDays(i.toLong())
            listOf(TravelLeg(home,city,day,1,if(i==1) "" else city+"公园"),
                TravelLeg(city,home,day.plusDays(1),0,""))
        }
        val flow=TravelWorkflow(ItineraryPlan(legs,true,"tickets","maps",true,true))
        val control=BatchScreenControl()
        val responses=mutableMapOf<String,String>()
        val visited=mutableListOf<String>()
        val displays=mutableListOf<Int>()
        fun simulatePage(task:TravelWorkflow.Task,display:Int):UiSnapshot {
            val leg=legs[task.index]
            val fields=when(task.kind) {
                TravelWorkflow.Kind.TICKET -> listOf(leg.from+"站",leg.to+"站","D${101+task.index}",
                    if(task.deps.isEmpty()) "08:00" else "13:00",
                    if(task.deps.isEmpty()) "10:00" else "15:00","¥188")
                TravelWorkflow.Kind.HOTEL -> listOf(leg.to+"示例旅店","¥260")
                TravelWorkflow.Kind.EAT -> listOf(leg.to+"示例餐馆","¥28")
                TravelWorkflow.Kind.ROUTE -> listOf("公交8路","25分钟")
                TravelWorkflow.Kind.CHANGE -> error("same-station transfers should use verified times")
            }
            val marker="sample=${task.id}/$display"
            val values=fields.joinToString(",") { JsonPrimitive(it).toString() }
            responses[marker]="""{"op":"result","ids":[2],"values":[$values]}"""
            val link=flow.endpoints(task)?.let { "${it.first} 至 ${it.second}" }.orEmpty()
            val context="$marker ${leg.to} ${leg.day} ${leg.day.plusDays(leg.nights.toLong())} $link"
            val hours=if(task.kind==TravelWorkflow.Kind.EAT) " 06:00-22:00" else ""
            return page(context,fields.joinToString(" ")+hours).copy(pkg="test.${task.lane}",displayId=display)
        }
        val host=Host().apply {
            infer={ message ->
                val marker=message.substringAfter("1 sample=").substringBefore(' ')
                visited+=marker.substringBefore('/')
                displays+=marker.substringAfter('/').toInt()
                if(reads==2) control.requestSingle()
                yield()
                responses.getValue("sample=$marker")
            }
        }
        val run=TravelRun(host,flow)
        val goals=run.prepare()
        assertEquals(2,goals.size)
        withTimeout(5000) {
            run.beginBatch(goals,control,this)
            try {
                goals.mapIndexed { i,goal -> launch {
                    val display=8+i
                    val phone=Phone(page().copy(pkg=run.packageFor(goal),displayId=display))
                    phone.snapshot={
                        val node=flow.tasks.single { t -> "test."+t.lane==phone.page.pkg &&
                            flow.graph.row(t.id).state==WorkGraph.State.RUNNING }
                        simulatePage(node,display)
                    }
                    run.process(goal,phone,display,"v$i",gate={true},progress={},generation={0L},
                        activate={ pkg -> phone.page=phone.page.copy(pkg=pkg);null })
                    run.release(goal,"worker ended",true)
                } }.joinAll()
            } finally { run.endBatch("test ended") }
        }
        assertTrue(flow.report(),run.complete())
        assertEquals(41,flow.tasks.size)
        assertEquals(38,visited.size)
        assertEquals(visited.size,visited.distinct().size)
        assertEquals(listOf(8,9),displays.take(2))
        assertEquals(setOf(8),displays.drop(2).toSet())
        assertTrue(run.progressLine().contains("41/41"))
    }
}
