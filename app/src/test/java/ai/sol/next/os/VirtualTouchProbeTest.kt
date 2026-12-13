package ai.sol.next.os

import ai.sol.next.core.graph.MultiTouchPoint
import ai.sol.next.core.graph.MultiTouchTrack
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.*

class VirtualTouchProbeTest {
    @Test fun surfaceTimeLimitIsAnInterruptionNotParentCancellation() = runBlocking {
        val never=CompletableDeferred<Unit>()
        val failure=runCatching { awaitProbeSurface(never,10L) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException && failure !is CancellationException)
        assertTrue(isActive)
        never.complete(Unit)
        awaitProbeSurface(never)
    }

    @Test fun closingPanelStillCancelsPendingSurface() = runBlocking {
        val ready=CompletableDeferred<Unit>()
        val check=async(start=CoroutineStart.UNDISPATCHED) { awaitProbeSurface(ready) }
        check.cancelAndJoin()
        assertTrue(check.isCancelled)
        assertTrue(ready.isActive)
    }

    @Test fun standardCasesHaveSeparateSingleAndMultiTrainingAndABGroups() {
        val cases=VirtualProbePlans.standardCases()
        assertEquals(20,cases.size);assertEquals(20,cases.map {it.id}.toSet().size)
        for(group in listOf(cases.filter {it.tracks.size==1},cases.filter {it.tracks.size>1})) {
            assertEquals(10,group.size)
            assertTrue(group.take(8).none {it.id.startsWith("ab-")})
            assertTrue(group.drop(8).all {it.id.startsWith("ab-")})
            assertTrue(group.all {VirtualProbePlans.freeze(it.tracks)==it.tracks})
        }
        assertTrue(cases.any {it.tracks.size==5 && it.tracks.map {t->t.startMs}.distinct().size==5})
        assertTrue(cases.any {it.tracks.size==5 && it.tracks.all {t->t.startMs==0L}})
    }
    @Test fun expectedUsesOriginalTargetsAndKeepsHoldAndCornerAnchors() {
        val track=MultiTouchTrack(100,200,800,700,0,500,listOf(MultiTouchPoint(100,200,200),MultiTouchPoint(800,200,350)))
        val expected=VirtualProbePlans.expected(VirtualProbePlans.freeze(listOf(track)),1000,1000)
        assertEquals("DOWN",expected.first().action);assertEquals("UP",expected.last().action)
        assertTrue(expected.filter {it.atMs<=200}.all {it.x==100f && it.y==200f})
        assertEquals(800f,expected.single {it.atMs==350L}.x,0f)
        assertEquals(200f,expected.single {it.atMs==350L}.y,0f)
        assertTrue(expected.zipWithNext().all {(a,b)->b.atMs-a.atMs<=8L})
    }
    @Test fun planFreezingDoesNotRetainCallerMutableWaypoints() {
        val points=mutableListOf(MultiTouchPoint(500,100,80))
        val track=MultiTouchTrack(100,100,500,500,0,160,points)
        val saved=VirtualProbePlans.freeze(listOf(track))
        points.clear()
        assertEquals(1,saved.single().points.size)
    }
    @Test fun pointerTransitionsApplyOnlyToActionIndex() {
        fun event(action:Int,index:Int,time:Long,historical:Boolean=false)=VirtualTouchProbe.Event(
            7,action,index,time,1000,1030,listOf(VirtualTouchProbe.Pointer(0,12f,24f),VirtualTouchProbe.Pointer(4,56f,78f)),historical)
        val points=VirtualProbePlans.observed(listOf(event(5,1,1010),event(6,0,1020),event(3,0,1024)),1000)
        assertEquals(listOf("MOVE","DOWN","UP","MOVE","CANCEL","CANCEL"),points.map {it.action})
        assertEquals(listOf(0,4,0,4,0,4),points.map {it.id})
        assertEquals(10L,points.first().atMs);assertEquals(30L,points.first().receivedAtMs)
    }
    @Test fun historyRetainsItsEventTimeAndActualReceiveTime() {
        val event=VirtualTouchProbe.Event(8,2,0,1015,1000,1048,listOf(VirtualTouchProbe.Pointer(3,48.25f,77.75f)),true)
        val point=VirtualProbePlans.observed(listOf(event),1000).single()
        assertEquals("MOVE",point.action);assertEquals(15L,point.atMs);assertEquals(48L,point.receivedAtMs)
        assertEquals(48.25f,point.x,0f);assertEquals(77.75f,point.y,0f)
    }
    @Test fun unexpectedTimesCannotBeSilentlyRemovedBeforeInjection() {
        val good=MultiTouchTrack(100,100,800,800,0,200)
        for(bad in listOf(good.copy(points=listOf(MultiTouchPoint(200,200,300))),
            good.copy(points=listOf(MultiTouchPoint(200,200,150),MultiTouchPoint(300,300,50))),
            good.copy(x1=-1),good.copy(endMs=12001)))
            assertThrows(IllegalArgumentException::class.java){VirtualProbePlans.freeze(listOf(bad))}
    }
    @Test fun standardCasesAreShortAndCoverBothDimensions() {
        val cases=VirtualProbePlans.standardCases()
        assertTrue(cases.all {it.tracks.maxOf {t->t.endMs}<=600L})
        assertTrue(cases.sumOf {it.tracks.maxOf {t->t.endMs}}<9000L)
        val endpoints=cases.filter {it.tracks.size==1}.take(8).flatMap {it.tracks.flatMap {t->listOf(t.x1 to t.y1,t.x2 to t.y2)}}
        assertTrue(endpoints.maxOf {it.first}-endpoints.minOf {it.first}>600)
        assertTrue(endpoints.maxOf {it.second}-endpoints.minOf {it.second}>600)
    }
}
