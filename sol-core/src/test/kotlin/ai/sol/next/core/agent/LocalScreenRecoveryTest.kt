package ai.sol.next.core.agent

import ai.sol.next.core.graph.OsDriverPort
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class LocalScreenRecoveryTest {
    private fun element(id:Int,label:String,clickable:Boolean=false)=UiElement(
        id,"button",label,resourceId=if(clickable) "probe/schedule" else "probe/item_$id",clickable=clickable,
        bounds=if(clickable) UiBounds(100,250,450,340) else UiBounds(100,70,650,150))
    private fun frame(id:Long,targetId:Int?=null,display:Int=7,activity:String="Main",empty:Boolean=false)=UiSnapshot(
        snapshotId=id,displayId=display,pkg="test.calendar",activity=activity,
        elements=if(empty) listOf(element(90,""),element(91,""))
        else listOf(element(90,"日历首页"),element(91,"日期"))+
            listOfNotNull(targetId?.let { element(it,"日程",true) }))
    private val arrived=UiSnapshot(100,7,pkg="test.calendar",activity="Detail",
        elements=listOf(element(70,"已安排"),element(71,"下一页内容")))

    private class Port(
        val frames:List<UiSnapshot>,
        val after:UiSnapshot,
        val firstFailure:GroundedActionResult?=null,
    ):OsDriverPort {
        var reads=0
        var visualReads=0
        val attemptedIds=mutableListOf<Int?>()
        val coordinateAttempts=mutableListOf<Pair<Int?,Int?>>()
        var appliedClicks=0
        var lastSnapshot:UiSnapshot?=null
        override fun isConnected()=true
        override fun currentForegroundPackage()="test.calendar"
        override fun readUiGraphSummary()=""
        override suspend fun tap(xNorm:Int,yNorm:Int):String {
            coordinateAttempts+=xNorm to yNorm
            return "unexpected coordinate fallback"
        }
        override suspend fun swipe(x1:Int,y1:Int,x2:Int,y2:Int,durationMs:Long)=""
        override suspend fun openApp(query:String)=""
        override suspend fun globalAction(action:String)=""
        override suspend fun awaitForegroundChange(timeoutMs:Long) {}
        override suspend fun captureGroundedSnapshot(includeAnnotatedImage:Boolean,encodeImage:Boolean):UiSnapshot {
            val snapshot=if(appliedClicks>0)after else frames[reads.coerceAtMost(frames.lastIndex)]
            if(includeAnnotatedImage)visualReads++
            reads++
            lastSnapshot=snapshot
            return snapshot
        }
        override suspend fun groundedClick(id:Int?,text:String?,xNorm:Int?,yNorm:Int?,longPress:Boolean,longPressDurationMs:Long):GroundedActionResult {
            attemptedIds+=id
            if(xNorm!=null || yNorm!=null)coordinateAttempts+=xNorm to yNorm
            if(attemptedIds.size==1 && firstFailure!=null) return firstFailure
            val live=lastSnapshot
            if(live?.displayId!=7 || live.activity!="Main" || live.elements.none { it.id==id && it.label=="日程" }) {
                return GroundedActionResult(false,"old or foreign handle",method="missing_handle")
            }
            appliedClicks++
            return GroundedActionResult(true,"dispatched",method="native_handle")
        }
    }

    private suspend fun execute(port:Port,goal:String="点击日程，确认显示已安排，读取页面")=
        withTimeout(7000) {
            checkNotNull(LocalScreenAgent.run(checkNotNull(LocalScreenAgent.parse(goal)),port,LocalActionRanker(),
                SolSensitiveGuard.SensitivePolicy(),"test.calendar",pinnedDisplay=7))
        }

    @Test fun exactNativeReadbackOnSecondProbeSkipsOcr() = runBlocking {
        val before = frame(1,1)
        val port = Port(listOf(before, before, arrived), arrived)
        val out = execute(port, "确认显示已安排")
        assertTrue(out.reply, out.verified)
        assertEquals(3,port.reads)
        assertEquals(0,port.visualReads)
        assertEquals(0,port.appliedClicks)
    }

    @Test fun aSingleMatchingNativeNodeSkipsVisualCapture() = runBlocking {
        val nativeOnly = UiSnapshot(
            snapshotId = 1,
            displayId = 7,
            pkg = "test.calendar",
            activity = "Detail",
            elements = listOf(element(70,"已安排")),
        )
        val port = Port(listOf(nativeOnly), nativeOnly)
        val out = execute(port, "确认显示已安排")
        assertTrue(out.reply, out.verified)
        assertEquals(0, port.visualReads)
        assertEquals(0, port.appliedClicks)
    }

    @Test fun visualReadbackStillWorksWhenTheTreeNeverShowsTheExpectedText() = runBlocking {
        val before = frame(1,1)
        val port = Port(listOf(before, before, before, arrived), arrived)
        val out = execute(port, "确认显示已安排")
        assertTrue(out.reply, out.verified)
        assertEquals(1,port.visualReads)
        assertEquals(0,port.appliedClicks)
    }

    @Test fun findChecksSparseCanvasTextBeforeScrollingPastIt() = runBlocking {
        val before = frame(1,1)
        val visual = before.copy(elements=before.elements + element(88,"已安排").copy(fromOcr=true))
        val port = Port(listOf(before,visual), visual)
        val out = execute(port, "找到已安排")
        assertTrue(out.reply, out.verified)
        assertEquals(2,port.reads)
        assertEquals(1,port.visualReads)
        assertEquals(0,port.appliedClicks)
    }

    @Test fun animationAloneDoesNotVerifyATapOrCauseItToRepeat() = runBlocking {
        val before=frame(1,1).copy(frameDHash="pixels1",structuralHash="layout1")
        val port=Port(listOf(before),before.copy(snapshotId=2,frameDHash="pixels2",structuralHash="layout2"))
        val out=execute(port,"点击日程，读取页面")
        assertFalse(out.verified)
        assertEquals(0,out.completed)
        assertEquals(1,port.appliedClicks)
        assertFalse(out.canContinue)
    }

    @Test fun openingTheRightAppDoesNotVerifyTheRequestedMissingEntry() = runBlocking {
        val goal="打开日历确认显示不存在的条目98736"
        val plan=checkNotNull(LocalScreenAgent.parse(goal))
        assertEquals(listOf(LocalScreenAgent.Step(LocalScreenAgent.Verb.OPEN,"日历"),
            LocalScreenAgent.Step(LocalScreenAgent.Verb.CHECK,"不存在的条目98736")),plan.steps)
        val before=frame(1,1)
        val port=Port(listOf(before),before)
        val out=execute(port,goal)
        assertFalse(out.verified)
        assertEquals(1,out.completed)
        assertEquals(0,port.appliedClicks)
    }

    @Test fun allAppsAreCheckedBeforeLaunchAndCancellationStopsTheNextLeg() = runBlocking {
        val parts=checkNotNull(LocalScreenAgent.sequence("打开日历，读取页面，再打开时钟，读取页面"))
        var calls=0
        suspend fun run(resolve:(String)->String?)=LocalScreenAgent.runSequence(parts,resolve,
            SolSensitiveGuard.SensitivePolicy(),gate={calls==0},progress={}) { part,_,_,_ ->
            calls++
            LocalScreenAgent.Outcome(true,"已读取",part.steps.size,7)
        }
        assertNull(run { if(it=="日历") "demo.calendar" else null })
        assertEquals(0,calls)
        val stopped=checkNotNull(run { if(it=="日历") "demo.calendar" else "demo.clock" })
        assertFalse(stopped.verified)
        assertEquals(1,calls)
    }

    @Test fun aMissingLaterControlOnlyPassesTheRemainingUserSteps() = runBlocking {
        val goal="点击日程，确认显示已安排，点击筛选，读取页面"
        val port=Port(listOf(frame(1,targetId=1)),arrived)
        val out=execute(port,goal)
        assertFalse(out.verified)
        assertEquals(1,port.appliedClicks)
        val next=checkNotNull(LocalScreenAgent.continuation(LocalScreenAgent.parse(goal)!!.steps,out))
        assertEquals("点击筛选，读取页面",next.remaining)
        assertEquals(2,next.completed)
        assertTrue(next.matches(arrived))
        assertFalse(next.matches(arrived.copy(displayId=8)))
        assertFalse(next.matches(arrived.copy(pkg="other")))
        assertTrue(next.report("已筛选").contains("已安排"))
        assertFalse(next.report("已筛选").contains("无法唯一定位"))
    }

    @Test fun uncertainTapCannotBecomeASecondExecution() = runBlocking {
        val port=Port(listOf(frame(1,targetId=1)),arrived,GroundedActionResult(false,"timeout",method="gesture"))
        val goal="点击日程，读取页面"
        val out=execute(port,goal)
        assertEquals(1,port.attemptedIds.size)
        assertFalse(out.canContinue)
        assertNull(LocalScreenAgent.continuation(LocalScreenAgent.parse(goal)!!.steps,out))
    }

    @Test fun aTargetAppearingOnRefreshIsClickedExactlyOnceAndReadBack() = runBlocking {
        val port=Port(listOf(frame(1),frame(2,targetId=42)),arrived)
        val result=execute(port)
        assertTrue(result.reply,result.verified)
        assertEquals(3,result.completed)
        assertEquals(listOf(42),port.attemptedIds)
        assertEquals(1,port.appliedClicks)
        assertTrue(port.coordinateAttempts.isEmpty())
        assertTrue("已安排" in result.reply && "下一页内容" in result.reply)
        assertTrue(port.reads>=3)
    }

    @Test fun definitelyMissingHandleRefreshesAndRelocatesOnceBeforeRetry() = runBlocking {
        val port=Port(listOf(frame(1,targetId=1),frame(2,targetId=42)),arrived,
            GroundedActionResult(false,"not dispatched",method="missing_handle",tappedCoord=null))
        val result=execute(port)
        assertTrue(result.reply,result.verified)
        assertEquals(listOf(1,42),port.attemptedIds)
        assertEquals(1,port.appliedClicks)
        assertTrue(port.coordinateAttempts.isEmpty())
        assertTrue("下一页内容" in result.reply)
    }

    @Test fun expiredSnapshotCanRebindTheSameIdOnAFreshFrameOnly() = runBlocking {
        val blocked=GroundedActionResult(false,"blocked before dispatch",method="stale_handle_blocked")
        val port=Port(listOf(frame(1,1),frame(2,1)),arrived,blocked)
        assertTrue(execute(port).verified)
        assertEquals(1,port.appliedClicks)
        val stale=Port(listOf(frame(1,1)),arrived,blocked)
        assertFalse(execute(stale).verified)
        assertEquals(1,stale.attemptedIds.size)
        val switched=Port(listOf(frame(1,1),frame(2,1,display=8)),arrived,blocked)
        assertFalse(execute(switched).verified)
        assertEquals(1,switched.attemptedIds.size)
    }

    @Test fun uncertainDeliveryDoesNotInjectAnotherTap() = runBlocking {
        val port=Port(listOf(frame(1,targetId=1),frame(2,targetId=42)),arrived,
            GroundedActionResult(false,"delivery uncertain",method="shell_handle_click",tappedCoord=275 to 295))
        val result=execute(port)
        assertFalse(result.verified)
        assertEquals(listOf(1),port.attemptedIds)
        assertEquals(0,port.appliedClicks)
        assertTrue(port.coordinateAttempts.isEmpty())
    }

    @Test fun identicalLabelOnAnotherDisplayCannotSatisfyTargetRecovery() = runBlocking {
        val port=Port(listOf(frame(1),frame(2,targetId=42,display=9)),arrived)
        val result=execute(port)
        assertFalse(result.verified)
        assertTrue(port.attemptedIds.isEmpty())
        assertEquals(0,port.appliedClicks)
        assertTrue(port.coordinateAttempts.isEmpty())
    }

    @Test fun anInitiallyUnreadablePageCanBeReadAfterASameDisplayRefresh() = runBlocking {
        // The initial native observation and its visual fallback both have only empty labels.
        val readable=frame(3).copy(elements=listOf(element(50,"已经加载的页面正文"),element(51,"第二段内容")))
        val port=Port(listOf(frame(1,empty=true),frame(2,empty=true),readable),arrived)
        val result=execute(port,"读取页面")
        assertTrue(result.reply,result.verified)
        assertEquals(1,result.completed)
        assertTrue("已经加载的页面正文" in result.reply && "第二段内容" in result.reply)
        assertTrue(port.reads>=3)
        assertTrue(port.attemptedIds.isEmpty() && port.coordinateAttempts.isEmpty())
    }

    @Test fun aMissingHandleMustNotBeRetriedAfterTheActivityChanges() = runBlocking {
        val port=Port(listOf(frame(1,targetId=1),frame(2,targetId=42,activity="DifferentActivity")),arrived,
            GroundedActionResult(false,"not dispatched",method="missing_handle"))
        val result=execute(port)
        assertFalse(result.verified)
        assertEquals(listOf(1),port.attemptedIds)
        assertEquals(0,port.appliedClicks)
    }

    @Test fun missingHandleWithPossibleTapCoordinatesIsNotSafeToReplay() = runBlocking {
        val port=Port(listOf(frame(1,targetId=1),frame(2,targetId=42)),arrived,
            GroundedActionResult(false,"possibly dispatched",method="missing_handle",tappedCoord=275 to 295))
        val result=execute(port)
        assertFalse(result.verified)
        assertEquals(listOf(1),port.attemptedIds)
        assertEquals(0,port.appliedClicks)
    }
}
