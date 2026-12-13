package ai.sol.next.os

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.*
import org.junit.Test

class PersonalFingerOffsetsTest {
    @Test fun nonuniformFitIsEvaluatedOnlyAtPhysicalDown() {
        val state=PersonalFingerOffsets()
        var calls=0
        val start=Offset(100f,200f)
        assertEquals(Offset(110f,220f),state.down(1,start){calls++;Offset(it.x*1.1f,it.y*1.1f)})
        assertEquals(Offset(310f,420f),state.point(1,Offset(300f,400f)))
        assertEquals(Offset(210f,320f),state.point(1,Offset(200f,300f)))
        assertEquals(1,calls)
    }
    @Test fun fivePointersKeepIndependentTranslations() {
        val state=PersonalFingerOffsets()
        for(id in 0L..4L)state.down(id,Offset(id*100f,300f)){it+Offset(id*2f,-id*3f)}
        for(id in 0L..4L)assertEquals(Offset(id*100f+80f+id*2f,500f-id*3f),state.point(id,Offset(id*100f+80f,500f)))
    }
    @Test fun releasingOneFingerDoesNotChangeOtherFingers() {
        val state=PersonalFingerOffsets()
        state.down(1,Offset.Zero){Offset(3f,4f)}
        state.down(2,Offset.Zero){Offset(5f,6f)}
        state.remove(1)
        assertEquals(Offset(30f,40f),state.point(1,Offset(30f,40f)))
        assertEquals(Offset(35f,46f),state.point(2,Offset(30f,40f)))
    }
    @Test fun reusedPointerIdGetsNewDownCalibration() {
        val state=PersonalFingerOffsets()
        state.down(9,Offset(5f,6f)){it+Offset(10f,20f)}
        state.remove(9)
        state.down(9,Offset(100f,200f)){it+Offset(-4f,-8f)}
        assertEquals(Offset(196f,292f),state.point(9,Offset(200f,300f)))
        state.clear()
        assertEquals(Offset(200f,300f),state.point(9,Offset(200f,300f)))
    }
    @Test fun invalidCorrectionKeepsThePhysicalContact() {
        val state=PersonalFingerOffsets()
        assertEquals(Offset(12f,34f),state.down(1,Offset(12f,34f)){Offset(Float.NaN,5f)})
        assertEquals(Offset(56f,78f),state.point(1,Offset(56f,78f)))
    }
    @Test fun translationPreservesSwipeSegmentsAndPinchMotion() {
        val state=PersonalFingerOffsets()
        state.down(1,Offset(20f,30f)){it+Offset(9f,-6f)}
        val a=Offset(40f,55f);val b=Offset(110f,80f)
        assertEquals(b-a,state.point(1,b)-state.point(1,a))
    }
}
