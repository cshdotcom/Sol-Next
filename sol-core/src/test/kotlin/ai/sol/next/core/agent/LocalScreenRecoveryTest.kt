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
