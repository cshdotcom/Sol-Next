package ai.sol.next.core.agent

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*
import kotlin.random.Random

class TouchFitTest {
    private fun samples(seed:Int=4,n:Int=20,density:Float=1f,
        offset:(Float,Float)->Pair<Float,Float> = {_,_->5f to -3f}):List<TouchFit.Sample> {
        val r=Random(seed)
        return List(n) {
            val x=30f+r.nextFloat()*900;val y=30f+r.nextFloat()*1400
            val (dx,dy)=offset(x,y)
            TouchFit.Sample(x*density,y*density,(x+dx)*density,(y+dy)*density)
        }
    }
    private fun magnitude(a:Pair<Float,Float>,x:Float,y:Float)=hypot((a.first-x).toDouble(),(a.second-y).toDouble())
    @Test fun constantBiasImprovesIndependentDensePointsAtMultiplePixelDensities() {
        for(d in listOf(.75f,1f,2f,3f,4f)) {
            val report=TouchFit.fit(samples(density=d),d)
            assertTrue("density=$d ${report.reason}",report.accepted)
            assertEquals(15,report.trainingCount);assertEquals(5,report.validationCount)
            assertTrue(report.after<.01*d);assertTrue(report.maxAfter<=report.maxBefore)
            for(s in samples(seed=93,n=4000,density=d)) {
                val mapped=TouchFit.correct(report,s.x,s.y)
                assertTrue(magnitude(mapped,s.targetX,s.targetY)<.02*d)
            }
        }
    }
    @Test fun affineErrorsGeneralizeAcrossRandomCoordinates() {
        val shift:(Float,Float)->Pair<Float,Float> = {x,y->(2+.006f*x-.002f*y) to (-3+.003f*x+.003f*y)}
        for(seed in 0..6) {
            val report=TouchFit.fit(samples(seed,n=40,offset=shift),1f)
            assertTrue("seed=$seed ${report.reason}",report.accepted)
            var raw=0.0;var fixed=0.0
            for(s in samples(seed+100,n=2000,offset=shift)) {
                raw+=hypot((s.x-s.targetX).toDouble(),(s.y-s.targetY).toDouble())
                fixed+=magnitude(TouchFit.correct(report,s.x,s.y),s.targetX,s.targetY)
            }
            assertTrue("seed=$seed raw=$raw fixed=$fixed",fixed<raw*.25)
        }
    }
    @Test fun locallyVaryingBiasIsEvaluatedWithoutMemorizingTheTargets() {
        val shift:(Float,Float)->Pair<Float,Float> = {x,y->(4f+2f*sin(x/180f)*cos(y/350f)) to (-3f+1.5f*sin(y/260f))}
        val report=TouchFit.fit(samples(37,n=80,offset=shift),1f)
        assertTrue(report.reason,report.accepted)
        var raw=0.0;var corrected=0.0
        for(s in samples(90,n=3000,offset=shift)) {
            raw+=hypot((s.x-s.targetX).toDouble(),(s.y-s.targetY).toDouble())
            corrected+=magnitude(TouchFit.correct(report,s.x,s.y),s.targetX,s.targetY)
        }
        assertTrue(corrected<raw*.5)
        assertTrue(report.maxAfter<=report.maxBefore)
    }
    @Test fun zeroBiasAndUnbiasedNoiseKeepTheIdentityMapping() {
        val exact=TouchFit.fit(samples(offset={_,_->0f to 0f}),1f)
        assertFalse(exact.accepted);assertEquals(77f to 121f,TouchFit.correct(exact,77f,121f))
        for(seed in 0..12) {
            val rng=Random(seed+30)
            val data=samples(seed,n=40,offset={_,_->(rng.nextFloat()-.5f)*.4f to (rng.nextFloat()-.5f)*.4f})
            assertFalse("seed=$seed",TouchFit.fit(data,1f).accepted)
        }
    }
    @Test fun alternatingDirectionCannotLearnAStableSpatialCorrection() {
        var at=0
        val data=samples(offset={_,_->(if(at++%2==0)7f else -7f) to 0f})
        val report=TouchFit.fit(data,1f)
        assertFalse(report.accepted)
        assertEquals(report.before,report.after,0.0)
    }
    @Test fun outlierTrainingTapsAreDownWeightedAndMaximumValidationErrorDoesNotIncrease() {
        val data=samples().toMutableList()
        for(i in listOf(0,6,10))data[i]=data[i].copy(targetX=data[i].x-17,targetY=data[i].y+12)
        val report=TouchFit.fit(data,1f)
        assertTrue(report.reason,report.accepted)
        assertTrue(report.after<.5)
        assertTrue(report.maxAfter<=report.maxBefore)
    }
    @Test fun changingHeldOutOffsetsCannotChangeFittedCoefficients() {
        val training=samples()
        val alternate=training.mapIndexed{i,s->if((i+1)%4==0)s.copy(targetX=s.targetX+1,targetY=s.targetY-1) else s}
        val a=TouchFit.fit(training,1f);val b=TouchFit.fit(alternate,1f)
        assertTrue(a.accepted);assertTrue(b.accepted)
        assertEquals(a.xCoefficients,b.xCoefficients);assertEquals(a.yCoefficients,b.yCoefficients)
        assertEquals(a.nodes,b.nodes);assertEquals(a.mode,b.mode)
    }
    @Test fun heldOutRegressionRejectsTheWholeCalibration() {
        val data=samples().mapIndexed{i,s->if((i+1)%4==0)s.copy(targetX=s.x-5,targetY=s.y+3) else s}
        val report=TouchFit.fit(data,1f)
        assertFalse(report.accepted)
        assertTrue(report.reason.contains("独立验证"))
        assertEquals(320f to 640f,TouchFit.correct(report,320f,640f))
    }
    @Test fun insufficientEvidenceInvalidDensityAndNarrowCoverageStayIdentity() {
        assertFalse(TouchFit.fit(samples(n=19),1f).accepted)
        for(d in listOf(0f,-1f,Float.NaN,Float.POSITIVE_INFINITY))assertFalse(TouchFit.fit(samples(),d).accepted)
        assertFalse(TouchFit.fit(List(20){TouchFit.Sample(100f,100f,105f,97f)},1f).accepted)
        val bad=samples().toMutableList().also{it[2]=it[2].copy(x=Float.NaN)}
        val report=TouchFit.fit(bad,1f)
        assertFalse(report.accepted);assertEquals(1,report.discarded)
    }
    @Test fun rejectedSamplesDoNotMoveTheEveryFourthValidationBoundary() {
        val data=samples(n=40).toMutableList()
        data[0]=data[0].copy(targetX=data[0].x+24f,targetY=data[0].y)
        val report=TouchFit.fit(data,1f)
        assertTrue(report.reason,report.accepted)
        assertEquals(29,report.trainingCount);assertEquals(10,report.validationCount)
        assertEquals(1,report.discarded)
    }
    @Test fun targetBoundsAndFarOutsideCoordinatesAreProtected() {
        val report=TouchFit.fit(samples(),1f)
        assertTrue(report.accepted)
        val center=TouchFit.correctWithin(report,300f,500f,299f,499f,301f,501f)
        assertTrue(center.first in 299f..301f);assertTrue(center.second in 499f..501f)
        assertEquals(50000f to 50000f,TouchFit.correct(report,50000f,50000f))
        assertEquals(-1f to 5f,TouchFit.correct(report,-1f,5f))
        assertEquals(300f to 500f,TouchFit.correctWithin(report,300f,500f,10f,10f,20f,20f))
        val edge=TouchFit.correct(report,0f,0f)
        assertTrue(edge.first>=0 && edge.second>=0)
    }
    @Test fun evenLargeAcceptedBiasCannotExceedTheShiftLimit() {
        val report=TouchFit.fit(samples(offset={_,_->20f to 0f}),1f)
        assertTrue(report.reason,report.accepted)
        for(s in samples(55,n=1000))assertTrue(magnitude(TouchFit.correct(report,s.x,s.y),s.x,s.y)<=12.001)
    }
    @Test fun serializingCalibrationPreservesItsPixelMapping() {
        val original=TouchFit.fit(samples(density=3f),3f)
        val encoded=Json.encodeToString(original)
        val restored=Json.decodeFromString<TouchFit.Report>(encoded)
        assertEquals(original,restored)
        assertEquals(TouchFit.correct(original,900f,1200f),TouchFit.correct(restored,900f,1200f))
    }
    @Test fun regularizedThinPlateSplineCapturesNonlinearCurvedEdgeDistortion() {
        // Curved/barrel edge distortion where linear affine leaves large residual error.
        val warp:(Float,Float)->Pair<Float,Float> = {x,y->
            val u=(x-480f)/480f;val v=(y-730f)/730f
            val r2=u*u+v*v
            (6f*u*r2+2.5f*sin(v*3f)) to (7f*v*r2-3f*cos(u*2.5f))
        }
        val report=TouchFit.fit(samples(seed=19,n=48,offset=warp),1f)
        assertTrue(report.reason,report.accepted)
        assertEquals("tps",report.mode)
        var raw=0.0;var fixed=0.0
        for(s in samples(seed=219,n=2000,offset=warp)) {
            raw+=hypot((s.x-s.targetX).toDouble(),(s.y-s.targetY).toDouble())
            fixed+=magnitude(TouchFit.correct(report,s.x,s.y),s.targetX,s.targetY)
        }
        assertTrue("Expected TPS to slash nonlinear warp error: raw=$raw fixed=$fixed",fixed<raw*0.25)
        // Serialization round-trip + outside-domain taper remain exact and bounded
        val restored=Json.decodeFromString<TouchFit.Report>(Json.encodeToString(report))
        assertEquals(TouchFit.correct(report,250f,900f),TouchFit.correct(restored,250f,900f))
        assertEquals(50000f to 50000f,TouchFit.correct(report,50000f,50000f))
    }
}
