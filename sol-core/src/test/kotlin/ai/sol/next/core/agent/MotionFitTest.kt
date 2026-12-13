package ai.sol.next.core.agent

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class MotionFitTest {
    private fun planned(index:Int,fingers:Int=1,hold:Boolean=false):List<MotionFit.Point> {
        val result=mutableListOf<MotionFit.Point>()
        val x=80f+(index%4)*150;val y=90f+(index/4)*320
        for(time in 0L..320L step 8)for(id in 0 until fingers) {
            val start=id*8L;val end=320L-id*8L
            if(time !in start..end)continue
            val local=time-start;val duration=end-start
            val (px,py)=when {
                hold || local<=48 -> x to y
                local<=duration/2 -> x+(local-48)*.7f to y+(local-48)*.4f
                local<duration-32 -> x+(duration-local-32)*.45f to y+80
                else -> x to y+80
            }
            result+=MotionFit.Point(id,time,px+id*20,py+id*25,
                if(time==start)"DOWN" else if(time==end)"UP" else "MOVE")
        }
        return result
    }
    private fun measured(expected:List<MotionFit.Point>,sent:List<MotionFit.Point> = expected,
        shift:(Float,Float)->Pair<Float,Float> = {x,y->x+5 to y-3},lag:Long=16,callback:Long=3):MotionFit.Trial =
        MotionFit.Trial(expected,sent.map{p->val q=shift(p.x,p.y);p.copy(x=q.first,y=q.second,atMs=p.atMs+lag,receivedAtMs=p.atMs+lag+callback)},17)
    private fun trials(shift:(Float,Float)->Pair<Float,Float> = {x,y->x+5 to y-3})=
        List(8){i->measured(planned(i,if(i%3==0)5 else 1,i%4==1),shift=shift)}

    @Test fun constantDelayAndBiasProduceACandidateWithoutChangingAnyTimeOrPointer() {
        val data=trials();val fit=MotionFit.fit(data,1f)
        assertTrue(fit.reason,fit.accepted)
        assertEquals(6,fit.trainingCount);assertEquals(2,fit.validationCount)
        assertEquals(19.0,fit.latencyMs,.001);assertEquals(16.0,fit.eventLagMs,.001)
        assertEquals(0.0,fit.jitterMs,.001);assertTrue(fit.after<.001)
        for(trial in data) {
            val sent=MotionFit.apply(fit,trial.expected)
            assertEquals(trial.expected.map{Triple(it.id,it.atMs,it.action)},sent.map{Triple(it.id,it.atMs,it.action)})
            assertEquals(trial.expected.size,sent.size)
        }
    }
    @Test fun affineScaleAndDriftAreCheckedOnWholeHeldOutTrajectories() {
        val forward:(Float,Float)->Pair<Float,Float> = {x,y->(x*1.008f+3) to (y*.994f-2)}
        val data=trials(forward);val fit=MotionFit.fit(data,1f)
        assertTrue(fit.reason,fit.accepted);assertTrue(fit.after<fit.before*.25)
        assertTrue(fit.maxAfter<=fit.maxBefore)
        assertTrue(abs(fit.scaleX-1/1.008)<.006)
        assertTrue(abs(fit.scaleY-1/.994)<.006)
        val baseline=List(4){measured(planned(it+8,5),shift=forward)}
        val candidate=baseline.map{measured(it.expected,MotionFit.apply(fit,it.expected),forward)}
        assertTrue(MotionFit.comparison(baseline,candidate,1f).toString(),MotionFit.compare(baseline,candidate,1f))
    }
    @Test fun realReplayComparisonRequiresOriginalTargetsAndImprovedActualReceipts() {
        val fit=MotionFit.fit(trials(),1f)
        val baseline=List(2){measured(planned(it+8,5))}
        val candidate=baseline.map{measured(it.expected,MotionFit.apply(fit,it.expected))}
        assertTrue(MotionFit.compare(baseline,candidate,1f))
        assertFalse(MotionFit.compare(baseline,baseline,1f))
        val substituted=candidate.map{it.copy(expected=MotionFit.apply(fit,it.expected))}
        assertFalse(MotionFit.compare(baseline,substituted,1f))
        assertFalse(MotionFit.compare(baseline,candidate.map{it.copy(displayId=18)},1f))
    }
    @Test fun missingOrCancelledPointersCannotBeFittedOrPassReplay() {
        val normal=trials()
        val missing=normal.toMutableList()
        missing[0]=missing[0].copy(received=missing[0].received.filter{it.id!=4})
        val fit=MotionFit.fit(missing,1f)
        assertFalse(fit.accepted);assertTrue(fit.missingPointers>0)
        val cancelled=normal.take(2).map{it.copy(received=it.received.map{p->if(p.action=="UP")p.copy(action="CANCEL") else p})}
        assertFalse(MotionFit.compare(normal.take(2),cancelled,1f))
    }
    @Test fun shortenedHoldOrMovingDuringHoldIsRejected() {
        val data=List(8){measured(planned(it,1,true))}.toMutableList()
        data[3]=data[3].copy(received=data[3].received.map{p->p.copy(atMs=16+(p.atMs-16)*9/10,receivedAtMs=null)})
        val short=MotionFit.fit(data,1f)
        assertFalse(short.accepted);assertTrue(short.durationViolations>0)
        val normal=List(8){measured(planned(it,1,true))}.toMutableList()
        normal[1]=normal[1].copy(received=normal[1].received.map{p->if(p.action=="MOVE" && p.atMs==96L)p.copy(x=p.x+4) else p})
        val moving=MotionFit.fit(normal,1f)
        assertFalse(moving.accepted);assertTrue(moving.durationViolations>0)
    }
    @Test fun maximumErrorAndLatencyMustNotRegressInABReplay() {
        val fit=MotionFit.fit(trials(),1f)
        val baseline=List(2){measured(planned(it+8,5))}
        val candidate=baseline.map{measured(it.expected,MotionFit.apply(fit,it.expected))}
        val outlier=candidate.toMutableList()
        outlier[0]=outlier[0].copy(received=outlier[0].received.mapIndexed{i,p->if(i==40)p.copy(x=p.x+20) else p})
        assertFalse(MotionFit.compare(baseline,outlier,1f))
        val slower=candidate.map{it.copy(received=it.received.map{p->p.copy(receivedAtMs=(p.receivedAtMs ?: p.atMs)+40)})}
        assertFalse(MotionFit.compare(baseline,slower,1f))
    }
    @Test fun zeroBiasInsufficientCoverageAndInvalidRecordsStayIdentity() {
        val noBias=trials {x,y->x to y}
        val fit=MotionFit.fit(noBias,1f)
        assertFalse(fit.accepted);assertEquals(noBias[0].expected,MotionFit.apply(fit,noBias[0].expected))
        assertFalse(MotionFit.fit(trials().take(7),1f).accepted)
        assertFalse(MotionFit.fit(trials(),Float.NaN).accepted)
        assertFalse(MotionFit.fit(trials().mapIndexed{i,t->t.copy(displayId=i)},1f).accepted)
        val invalid=trials().toMutableList();invalid[0]=invalid[0].copy(received=invalid[0].received.map{it.copy(x=Float.NaN)})
        assertFalse(MotionFit.fit(invalid,1f).accepted)
    }
    @Test fun validationOffsetsCannotLeakIntoSpatialCoefficients() {
        val data=trials();val changed=data.mapIndexed{i,t->
            if((i+1)%4==0)t.copy(received=t.received.map{it.copy(x=it.x+1)}) else t
        }
        val a=MotionFit.fit(data,1f);val b=MotionFit.fit(changed,1f)
        assertTrue(a.accepted);assertTrue(b.accepted)
        assertEquals(a.spatial!!.xCoefficients,b.spatial!!.xCoefficients)
        assertEquals(a.spatial!!.yCoefficients,b.spatial!!.yCoefficients)
    }
    @Test fun reusedPointerIdsRemainSeparateContactsAndKeepReleaseOrder() {
        val expected=planned(0,1,true)+planned(4,1,true).map{it.copy(atMs=it.atMs+400)}
        val received=measured(expected)
        val set=List(8){i->val shift=i*60f;measured(expected.map{it.copy(x=it.x+shift,y=it.y+shift)})}
        assertTrue(MotionFit.fit(set,1f).accepted)
        assertFalse(MotionFit.fit(set.map{it.copy(received=it.received.filterNot{p->p.action=="UP" && p.atMs<400})},1f).accepted)
        assertEquals(4,received.received.count{it.action!="MOVE"})
    }
    @Test fun fiveFingerTrainingOutlierDoesNotDominateSingleFingerTrials() {
        val data=trials().toMutableList()
        data[0]=measured(data[0].expected,shift={x,y->x-15 to y+10})
        val fit=MotionFit.fit(data,1f)
        assertTrue(fit.reason,fit.accepted);assertTrue(fit.after<1.0)
    }
    @Test fun eachDensityKeepsThePhysicalPixelContractAndSurvivesSerialization() {
        for(d in listOf(.75f,2f,4f)) {
            val data=trials().map{t->t.copy(expected=t.expected.map{it.copy(x=it.x*d,y=it.y*d)},received=t.received.map{it.copy(x=it.x*d,y=it.y*d)})}
            val fit=MotionFit.fit(data,d)
            assertTrue(fit.reason,fit.accepted)
            assertTrue(fit.after<.01*d)
            assertEquals(fit,Json.decodeFromString<MotionFit.Report>(Json.encodeToString(fit)))
        }
    }
    @Test fun replayRejectsReversedNonSimultaneousUps() {
        val baseline=List(2){measured(planned(it+8,5))}
        val reversed=baseline.map{t->
            val up=t.received.filter{it.action=="UP"}.reversed().iterator()
            t.copy(received=t.received.map{if(it.action=="UP")up.next() else it})
        }
        assertFalse(MotionFit.compare(baseline,reversed,1f))
    }
}
