package ai.sol.next.bg

import ai.sol.next.bg.SolTouchTimeline.Event
import ai.sol.next.bg.SolTouchTimeline.Kind
import ai.sol.next.bg.SolTouchTimeline.Path
import ai.sol.next.bg.SolTouchTimeline.Plan
import ai.sol.next.bg.SolTouchTimeline.Point
import org.junit.Assert.*
import org.junit.Test

class SolTouchTimelineTest {
    private val bent = Path(listOf(Point(0f, 10f, 3),Point(102.5f, 16.25f, 19),Point(4f,0f,37)))
    private fun path(a:Long,b:Long) = Path(listOf(Point(5f,1f,a),Point(90f,12f,b)))

    @Test fun subpixelPacketAndLegacyAbi() {
        val plan = Plan(3, listOf(bent, path(0,45)))
        val packet = SolTouchTimeline.encode(plan)!!
        assertEquals(plan,SolTouchTimeline.decode(packet))
        assertNull(SolTouchTimeline.decode(packet.copyOf(packet.size-1)))
        assertNull(SolTouchTimeline.decode(packet + 0))
        assertEquals(5,SolTouchTimeline.decode(IntArray(30))!!.paths.size)
        assertNull(SolTouchTimeline.decode(IntArray(36)))
        assertNull(SolTouchTimeline.encode(Plan(0,List(6){bent})))
        assertNull(SolTouchTimeline.encode(Plan(0,listOf(path(3,3)))))
    }

    @Test fun staggeredFivePointersRetainKnotsAndReleasePositionsEvenWhenLate() {
        var now = 850L
        val records = mutableListOf<Event>()
        val plan = Plan(1, listOf(bent,path(4,37),path(5,22),path(6,25),path(7,33)))
        assertTrue(SolTouchTimeline.play(plan,{now},{now+=it},{true}) { event ->
            records += event
            if (event.at == 7L) now+=20
            true
        })
        assertEquals(5,records.maxOf { it.fingers.size })
        assertEquals(listOf(3L,4L,5L,6L,7L),records.filter { it.kind==Kind.DOWN }.map { it.at })
        assertEquals(102.5f,records.first { it.at==19L }.fingers.first().point.x)
        assertEquals(5,records.count { it.kind==Kind.UP })
        assertEquals(Point(4f,0f,37),records.last().fingers.single().point)
        assertEquals(887L,now)
        assertTrue(records.zipWithNext().all { (a,b) -> b.at>=a.at })
    }

    @Test fun failedDispatchOrLostDisplayCancelsOnlyTheHeldPointers() {
        for (cause in listOf("screen","failedUp","failedMove")) {
            val records=mutableListOf<Event>()
            var now=0L
            val ok=SolTouchTimeline.play(Plan(0,listOf(bent)),{now},{now+=it},{cause!="screen" || now<11}) {
                records+=it
                !(cause=="failedUp" && it.kind==Kind.UP || cause=="failedMove" && it.kind==Kind.MOVE)
            }
            assertFalse(ok)
            assertEquals(Kind.CANCEL,records.last().kind)
            assertEquals(1,records.count { it.kind==Kind.CANCEL })
        }
    }

    @Test fun simultaneousEndAndStartAreOrderedAndHoldsHaveNoSyntheticJitter() {
        var now=0L
        val still=Path(listOf(Point(9f,10f,0),Point(9f,10f,15)))
        val events=mutableListOf<Event>()
        assertTrue(SolTouchTimeline.play(Plan(0,listOf(still,path(15,18))),{now},{now+=it},{true}){events+=it;true})
        assertEquals(listOf(Kind.DOWN,Kind.UP,Kind.DOWN,Kind.UP),events.map{it.kind})
        assertEquals(listOf(0L,15L,15L,18L),events.map{it.at})
    }
    @Test fun twelveSecondHoldAndDragRetainTheirWholeDuration() {
        var now=0L
        val events=mutableListOf<Event>()
        val plan=Plan(0,listOf(Path(listOf(Point(40f,60f,0),Point(40f,60f,3000),
            Point(210f,350f,9000),Point(210f,350f,12000)))))
        assertEquals(plan,SolTouchTimeline.decode(SolTouchTimeline.encode(plan)!!))
        assertTrue(SolTouchTimeline.play(plan,{now},{now+=it},{true}){events+=it;true})
        assertEquals(12000L,now)
        assertEquals(listOf(Kind.DOWN),events.filter{it.at<3000}.map{it.kind})
        assertEquals(Point(210f,350f,9000),events.first{it.at==9000L}.fingers.single().point)
        assertEquals(Kind.UP,events.last().kind)
        assertEquals(12000L,events.last().at)
    }
    @Test fun delayedPointerDownNeverShortensItsHold() {
        var now=0L
        val records=mutableListOf<Pair<Long,Event>>()
        val plan=Plan(0,listOf(path(0,200),Path(listOf(Point(20f,20f,20),Point(20f,20f,120)))))
        assertTrue(SolTouchTimeline.play(plan,{now},{now+=it},{true}) {
            records+=now to it
            if(it.kind==Kind.DOWN && it.index==0 && it.at==0L)now+=70
            true
        })
        val down=records.single {it.second.kind==Kind.DOWN && it.second.fingers.last().id==1}
        val up=records.single {it.second.kind==Kind.UP && it.second.fingers[it.second.index].id==1}
        assertEquals(70L,down.first)
        assertEquals(100L,up.first-down.first)
        assertEquals(250L,now)
    }
    @Test fun failureCancelsImmediatelyInsteadOfWaitingForThePlannedRelease() {
        var now=0L
        val events=mutableListOf<Event>()
        assertFalse(SolTouchTimeline.play(Plan(0,listOf(path(0,12000))),{now},{now+=it},{true}) {
            events+=it
            it.kind!=Kind.MOVE
        })
        assertEquals(SolTouchTimeline.TICK,now)
        assertEquals(listOf(Kind.DOWN,Kind.MOVE,Kind.CANCEL),events.map{it.kind})
    }
    @Test fun cancelledLongHoldReleasesWithinOneSchedulingTick() {
        var now=0L
        val events=mutableListOf<Event>()
        val still=Path(listOf(Point(20f,30f,0),Point(20f,30f,12000)))
        assertFalse(SolTouchTimeline.play(Plan(0,listOf(still)),{now},{now+=it},{now<41}){events+=it;true})
        assertEquals(42L,now)
        assertEquals(listOf(Kind.DOWN,Kind.CANCEL),events.map{it.kind})
    }
    @Test fun lateSamplesDoNotFloodTheQueueOrDropExplicitCorners() {
        var now=0L
        val events=mutableListOf<Event>()
        val corners=Path(listOf(Point(10f,10f,0),Point(10f,80f,80),Point(120f,80f,200)))
        assertTrue(SolTouchTimeline.play(Plan(0,listOf(corners)),{now},{now+=it},{true}) {
            events+=it
            if(it.kind==Kind.MOVE && it.at==7L)now+=140
            true
        })
        assertEquals(Point(10f,80f,80),events.single{it.at==80L}.fingers.single().point)
        assertTrue(events.none{it.kind==Kind.MOVE && it.at in 14L..77L})
        assertEquals(200L,now)
        assertEquals(Kind.UP,events.last().kind)
    }
    @Test fun legacyStrokePreservesEveryExplicitPointAndDoesNotClampDuration() {
        val xs=IntArray(1024){it};val ys=IntArray(1024){it/2};val times=LongArray(1024){it*12_000L/1023}
        val plan=SolTouchTimeline.stroke(xs,ys,times)!!
        assertEquals(1024,plan.paths.single().points.size)
        assertEquals(12000L,plan.paths.single().end)
        assertEquals(1023f,plan.paths.single().points.last().x)
        assertNull(SolTouchTimeline.stroke(xs,ys,times.copyOf().apply{this[lastIndex]=12001}))
        assertNull(SolTouchTimeline.stroke(intArrayOf(0,30),intArrayOf(0,50),longArrayOf(0,0)))
        assertNotNull(SolTouchTimeline.stroke(intArrayOf(0,0,30),intArrayOf(0,0,50),longArrayOf(0,0,12000)))
        val legacy=intArrayOf(20,30,20,30,0,8000)
        assertEquals(8000L,SolTouchTimeline.decode(legacy)!!.paths.single().end)
        assertNull(SolTouchTimeline.decode(legacy.copyOf().apply{this[5]=12001}))
    }
    @Test fun failedDownStillProducesOneCancellation() {
        var now=0L
        val events=mutableListOf<Event>()
        assertFalse(SolTouchTimeline.play(Plan(0,listOf(path(0,100))),{now},{now+=it},{true}) {
            events+=it
            it.kind!=Kind.DOWN
        })
        assertEquals(listOf(Kind.DOWN,Kind.CANCEL),events.map{it.kind})
        assertEquals(0L,now)
    }
}
