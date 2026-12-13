package ai.sol.next.os

import ai.sol.next.core.graph.MultiTouchTrack
import ai.sol.next.core.graph.MultiTouchPoint
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

class AccessibilityTouchPlanTest {
    @Test fun fiveStaggeredFingersUseOneNativeDispatch() {
        val tracks=List(5){MultiTouchTrack(0,it,999,it,it*30L,4500L-it*30)}
        val phase=AccessibilityTouchPlan.build(tracks,1080,2400).phases.single()
        assertEquals(tracks.map{it.startMs},phase.strokes.map{it.start})
        assertEquals(tracks.map{it.endMs},phase.strokes.map{it.end})
        assertEquals(1079f,phase.strokes.first().path.last().x,0f)
        assertTrue(phase.strokes.none {it.fromPrevious || it.continues})
    }
    @Test fun holdsAndCurvesKeepEveryOtherPointerContinuous() {
        val a=MultiTouchTrack(100,100,500,500,0,600,listOf(MultiTouchPoint(100,100,200),MultiTouchPoint(500,100,400)))
        val b=MultiTouchTrack(900,900,500,500,100,550)
        val plan=AccessibilityTouchPlan.build(listOf(a,b),1000,1000)
        assertEquals(200L,plan.phases.first().end)
        assertEquals(2,plan.phases.first().strokes.size)
        for((prev,next) in plan.phases.zipWithNext())for(part in prev.strokes.filter {it.continues}) {
            val continued=next.strokes.single {it.finger==part.finger}
            assertTrue(continued.fromPrevious)
            assertEquals(part.path.last(),continued.path.first())
            assertEquals(part.end,continued.start)
        }
        assertFalse(plan.phases.last().strokes.any {it.continues})
    }
    @Test fun twoFingerRotationAndScaleKeepsWaypoints() {
        val tracks=listOf(-1,1).map {sign->MultiTouchTrack(500+100*sign,500,500,500+200*sign,0,600,
            listOf(MultiTouchPoint(500+110*sign,500+110*sign,300)))}
        val phases=AccessibilityTouchPlan.build(tracks,1000,1000).phases
        for(i in 0..1) {
            val points=phases.flatMap {it.strokes.single {s->s.finger==i}.path}
            assertTrue(points.any {it.x==tracks[i].points.single().x.toFloat() && it.y==tracks[i].points.single().y.toFloat()})
        }
    }
    @Test fun rejectsInvalidInputWithoutTruncating() {
        val a=MultiTouchTrack(100,100,900,900)
        for(bad in listOf(List(6){a},listOf(a.copy(x1=-1)),listOf(a.copy(endMs=4501)),listOf(a.copy(startMs=350)),
            listOf(a.copy(points=listOf(MultiTouchPoint(200,200,90),MultiTouchPoint(300,300,40))))))
            assertThrows(IllegalArgumentException::class.java){AccessibilityTouchPlan.build(bad,1080,1920)}
    }

    @Test fun longPressMoveAndSettleShareExactEndpoints() {
        val start=AccessibilityTouchPlan.Pixel(0f,410.25f)
        val finish=AccessibilityTouchPlan.Pixel(1079f,1999.75f)
        val phases=AccessibilityTouchPlan.drag(listOf(start,finish),901,187,203).phases
        assertEquals(listOf(901L,187L,203L),phases.map {it.end-it.start})
        assertEquals(listOf(start,start),phases[0].strokes.single().path)
        assertEquals(listOf(finish,finish),phases[2].strokes.single().path)
        for((before,after) in phases.zipWithNext()) {
            val a=before.strokes.single();val b=after.strokes.single()
            assertTrue(a.continues)
            assertTrue(b.fromPrevious)
            assertEquals(a.path.last(),b.path.first())
        }
        assertFalse(phases.last().strokes.single().continues)
    }

    @Test fun zeroHoldAndZeroSettleOnlyDispatchRequestedMovement() {
        val phase=AccessibilityTouchPlan.drag(listOf(
            AccessibilityTouchPlan.Pixel(12f,80f),AccessibilityTouchPlan.Pixel(120f,180f)),0,37,0).phases.single()
        assertEquals(37L,phase.end)
        assertFalse(phase.strokes.single().fromPrevious)
        assertFalse(phase.strokes.single().continues)
        assertEquals(AccessibilityTouchPlan.Timing(0,37),phase.timing(phase.strokes.single()))
    }

    @Test fun everyRequestedWaypointIncludingNinetySeventhIsKept() {
        val points=MutableList(97) {AccessibilityTouchPlan.Pixel(it*9f,(it%2)*100f)}
        val expected=points.toList()
        val plan=AccessibilityTouchPlan.drag(points,300,2000,0)
        points[0]=AccessibilityTouchPlan.Pixel(200f,300f)
        assertEquals(expected,plan.phases.last().strokes.single().path)
        assertEquals(expected.last(),plan.phases.last().strokes.single().path.last())
    }

    @Test fun oneMillisecondContactIsNotLostAtLongPressBoundary() {
        val held=MultiTouchTrack(100,100,900,900,0,810,
            listOf(MultiTouchPoint(100,100,799)))
        val tap=MultiTouchTrack(800,200,800,200,799,800)
        val plan=AccessibilityTouchPlan.build(listOf(held,tap),1080,2400)
        val phase=plan.phases.single {it.strokes.any {s->s.finger==1}}
        val one=phase.strokes.single {it.finger==1}
        assertEquals(1L,phase.timing(one).durationMs)
        assertEquals(0L,phase.timing(one).delayMs)
        val initialHold=plan.phases.first().strokes.single()
        assertEquals(799L,plan.phases.first().timing(initialHold).durationMs)
    }

    @Test fun fiveShortStaggeredWindowsKeepTheirRelativeStartTimes() {
        val tracks=List(5) { MultiTouchTrack(100+it*100,200,100+it*100,200,100L+it*2,101L+it*2) }
        val phase=AccessibilityTouchPlan.build(tracks,1080,2400).phases.single()
        assertEquals(listOf(100L,102L,104L,106L,108L),phase.strokes.map {phase.timing(it).delayMs})
        assertTrue(phase.strokes.all {phase.timing(it).durationMs==1L})
    }

    @Test fun noArtificialTravelOrJitterIsAddedToStationaryDrag() {
        val point=AccessibilityTouchPlan.Pixel(350.75f,800.125f)
        val plan=AccessibilityTouchPlan.drag(listOf(point,point),700,12,80)
        assertTrue(plan.phases.flatMap {it.strokes}.flatMap {it.path}.all {it==point})
        assertEquals(792L,plan.phases.last().end)
    }

    @Test fun oneMillisecondMovementIsNotExtendedToDefaultSwipeDuration() {
        val phase=AccessibilityTouchPlan.drag(listOf(
            AccessibilityTouchPlan.Pixel(1f,2f),AccessibilityTouchPlan.Pixel(3f,4f)),0,1,0).phases.single()
        assertEquals(AccessibilityTouchPlan.Timing(0,1),phase.timing(phase.strokes.single()))
    }

    @Test fun invalidDragTimesAndPointsAreRejectedBeforeInjection() {
        val points=listOf(AccessibilityTouchPlan.Pixel(0f,0f),AccessibilityTouchPlan.Pixel(200f,200f))
        for(times in listOf(Triple(-1L,400L,0L),Triple(0L,0L,0L),Triple(0L,4501L,0L),
            Triple(3501L,400L,0L),Triple(0L,400L,-1L),Triple(0L,400L,6001L)))
            assertThrows(IllegalArgumentException::class.java) {
                AccessibilityTouchPlan.drag(points,times.first,times.second,times.third)
            }
        for(bad in listOf(points.take(1),List(98){points.first()},
            listOf(AccessibilityTouchPlan.Pixel(Float.NaN,0f),points.last()),
            listOf(AccessibilityTouchPlan.Pixel(0f,Float.POSITIVE_INFINITY),points.last()),
            listOf(AccessibilityTouchPlan.Pixel(-1f,0f),points.last())))
            assertThrows(IllegalArgumentException::class.java) {AccessibilityTouchPlan.drag(bad,0,400,0)}
    }

    @Test fun earlyNativeCompletionStillHoldsFor650Milliseconds() = runBlocking {
        var now=100L
        var sends=0
        val waits=mutableListOf<Long>()
        assertTrue(AccessibilityTouchPlan.awaitPhase(650,{now},{true},send={accepted->
            sends++;accepted();true
        },wait={waits+=it;now+=it}))
        assertEquals(listOf(650L),waits)
        assertEquals(750L,now)
        assertEquals(1,sends)
    }

    @Test fun callbackLatencyOnlyWaitsForUnspentHoldTime() = runBlocking {
        var now=100L
        val waits=mutableListOf<Long>()
        assertTrue(AccessibilityTouchPlan.awaitPhase(650,{now},{true},send={accepted->
            accepted();now+=300;true
        },wait={waits+=it;now+=it}))
        assertEquals(listOf(350L),waits)
        assertEquals(750L,now)
    }

    @Test fun callbackAfterDeadlineAddsNoExtraPause() = runBlocking {
        var now=0L
        assertTrue(AccessibilityTouchPlan.awaitPhase(180,{now},{true},send={accepted->
            accepted();now=193;true
        },wait={fail("A completed moving interval must not be slept again")}))
        assertEquals(193L,now)
    }

    @Test fun completedWithoutAcceptanceIsNeverReportedSuccessful() = runBlocking {
        assertFalse(AccessibilityTouchPlan.awaitPhase(650,{0L},{true},send={true},
            wait={fail("No accepted contact exists")}))
    }

    @Test fun changedPageDuringHoldPreventsContinuation() = runBlocking {
        var now=0L
        var current=true
        var sends=0
        assertFalse(AccessibilityTouchPlan.awaitPhase(650,{now},{current},send={accepted->
            sends++;accepted();true
        },wait={now+=it;current=false}))
        assertEquals(1,sends)
    }

    @Test fun cancelledHoldIsNotReplayedOrDeclaredComplete() {
        var sends=0
        assertThrows(CancellationException::class.java) {
            runBlocking {
                AccessibilityTouchPlan.awaitPhase(650,{0L},{true},send={accepted->
                    sends++;accepted();true
                },wait={throw CancellationException("Task cancelled during hold")})
            }
        }
        assertEquals(1,sends)
    }

    @Test fun fiveCornerPathRemainsBetweenRealHoldAndRealSettle() = runBlocking {
        val points=listOf(AccessibilityTouchPlan.Pixel(130f,260f),AccessibilityTouchPlan.Pixel(700f,260f),
            AccessibilityTouchPlan.Pixel(700f,800f),AccessibilityTouchPlan.Pixel(890f,800f),AccessibilityTouchPlan.Pixel(890f,322f))
        val plan=AccessibilityTouchPlan.drag(points,650,180,300)
        var now=0L
        val sent=mutableListOf<List<AccessibilityTouchPlan.Pixel>>()
        for(phase in plan.phases) {
            assertTrue(AccessibilityTouchPlan.awaitPhase(phase.end-phase.start,{now},{true},send={accepted->
                sent+=phase.strokes.single().path;accepted()
                if(phase.strokes.single().path.first()!=phase.strokes.single().path.last())now+=phase.end-phase.start
                true
            },wait={now+=it}))
        }
        assertEquals(1130L,now)
        assertEquals(6,sent.size)
        assertEquals(points,sent.drop(1).dropLast(1).map {it.first()}+sent[sent.lastIndex-1].last())
        for((a,b) in sent.zipWithNext())assertEquals(a.last(),b.first())
    }

    @Test fun sparseRightAnglesAreAnchoredWithProportionalOriginalDuration() {
        val p=listOf(AccessibilityTouchPlan.Pixel(0f,0f),AccessibilityTouchPlan.Pixel(100f,0f),
            AccessibilityTouchPlan.Pixel(100f,200f),AccessibilityTouchPlan.Pixel(400f,200f))
        val phases=AccessibilityTouchPlan.drag(p,420,600,48).phases
        val moves=phases.drop(1).dropLast(1)
        assertEquals(listOf(100L,200L,300L),moves.map {it.end-it.start})
        assertEquals(listOf(p[1],p[2],p[3]),moves.map {it.strokes.single().path.last()})
        assertEquals(1068L,phases.last().end)
        for((a,b) in phases.zipWithNext()) {
            assertTrue(a.strokes.single().continues)
            assertTrue(b.strokes.single().fromPrevious)
            assertEquals(a.strokes.single().path.last(),b.strokes.single().path.first())
        }
        assertFalse(phases.last().strokes.single().continues)
    }

    @Test fun straightIntermediateWaypointsDoNotAddDispatches() {
        val points=List(16){AccessibilityTouchPlan.Pixel(it*40f,it*60f)}
        val phase=AccessibilityTouchPlan.drag(points,0,300,0).phases.single()
        assertEquals(points,phase.strokes.single().path)
    }

    @Test fun callbackBudgetAndShortSegmentsKeepOriginalWholePath() {
        val turns=List(10){AccessibilityTouchPlan.Pixel((it/2)*100f,((it+1)/2)*100f)}
        val budget=AccessibilityTouchPlan.drag(turns,400,1800,100).phases
        assertEquals(3,budget.size)
        assertEquals(turns,budget[1].strokes.single().path)
        val quick=listOf(AccessibilityTouchPlan.Pixel(0f,0f),AccessibilityTouchPlan.Pixel(100f,0f),AccessibilityTouchPlan.Pixel(100f,100f))
        val phase=AccessibilityTouchPlan.drag(quick,0,25,0).phases.single()
        assertEquals(25L,phase.end)
        assertEquals(quick,phase.strokes.single().path)
    }

    @Test fun failedNativeReceiptDoesNotWaitOrRetry() = runBlocking {
        var sends=0
        assertFalse(AccessibilityTouchPlan.awaitPhase(650,{0L},{true},send={accepted->
            sends++;accepted();false
        },wait={fail("Cancelled native phases must finish immediately")}))
        assertEquals(1,sends)
    }
}
