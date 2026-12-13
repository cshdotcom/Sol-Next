package ai.sol.next.canvas
import org.junit.Assert.*
import org.junit.Test

class CircleSearchSheetTest {
    private val first=CircleRegion(PixelSelection(30,20,80,70),"first",suggested=true)
    private val second=CircleRegion(PixelSelection(50,50,65,65),"second",suggested=true)
    private val manual=CircleRegion(PixelSelection(30,30,60,60),hand=true)

    @Test fun keepsPortraitAndLandscapeWithinLetterboxing() {
        val rotated=CircleFit.fit(1000,2000,1200,600)!!
        assertEquals(CircleFit(1000,2000,450,0,300,600),rotated)
        assertFalse(rotated.inside(449f,0f));assertFalse(rotated.inside(750f,599f))
        assertTrue(rotated.inside(450f,0f))
        assertEquals(PixelSelection(0,0,1000,2000),rotated.selection(450f,0f,750f,600f))
        val wide=CircleFit.fit(2000,1000,600,1200)!!
        assertEquals(CircleFit(2000,1000,0,450,600,300),wide)
        assertEquals(PixelSelection(500,0,1500,500),wide.selection(450f,600f,150f,450f))
    }
    @Test fun preciseEdgesAndInvalidSizes() {
        val fit=CircleFit.fit(1000,1000,333,333)!!
        assertEquals(PixelSelection(3,3,7,7),fit.selection(1f,1f,2f,2f))
        assertNull(fit.selection(Float.NaN,1f,2f,2f))
        assertNull(CircleFit.fit(0,5,10,50));assertNull(CircleFit.fit(100,200,0,20))
        assertNull(fit.selection(2f,0f,2f,4f))
        assertNull(fit.selection(14f,6f,15f,6f))
    }
    @Test fun smallestRegionWinsAndRightBottomAreExclusive() {
        val f=CircleFit.fit(100,100,200,200)!!
        assertEquals(second,f.hit(100f,100f,listOf(first,second)))
        assertEquals(first,f.hit(130f,130f,listOf(first,second)))
        assertNull(f.hit(160f,140f,listOf(first,second)))
    }
    @Test fun closedFreehandPathRetainsAllExtremaWhileBoxUsesJustEndpoints() {
        val f=CircleFit.fit(100,100,200,200)!!
        val free=CircleTrace(f,true,50f,100f)
        val box=CircleTrace(f,false,50f,100f)
        for(trace in listOf(free,box)) {
            trace.move(150f,12f);trace.move(223f,130f);trace.move(90f,218f);trace.move(50f,100f)
        }
        assertTrue(free.dragged(4f))
        assertEquals(PixelSelection(25,6,100,100),free.selection(1f))
        assertNull(box.selection(1f))
        box.move(16f,4f)
        assertEquals(PixelSelection(8,2,25,50),box.selection(1f))
    }
    @Test fun onlySingleSuggestedEntryIsPreselected() {
        val state=CircleSelectionState()
        assertNull(state.arrived(0,listOf(first,second)).selected)
        assertNull(state.arrived(0,listOf(first.copy(suggested=false))).selected)
        assertNull(state.arrived(0,emptyList()).selected)
        assertEquals(first,state.arrived(0,listOf(second.copy(suggested=false),first)).selected)
    }
    @Test fun handsOnChoicesUndoAndClearWinOverLateRecognition() {
        val pending=CircleSelectionState()
        assertEquals(manual,pending.choose(manual).arrived(0,listOf(first)).selected)
        assertNull(pending.touched().arrived(0,listOf(first)).selected)
        assertNull(pending.choose(manual).undo().arrived(0,listOf(first)).selected)
        assertNull(pending.clear().arrived(0,listOf(first)).selected)
        val s=pending.arrived(0,listOf(first)).choose(manual)
        assertEquals(first,s.undo().selected)
        assertEquals(manual,s.rerun().arrived(1,listOf(second)).selected)
        val rerun=pending.rerun()
        assertSame(rerun,rerun.arrived(0,listOf(first)))
        assertEquals(second,rerun.arrived(1,listOf(second)).selected)
    }
    @Test fun manyViewportSizesStayInsideAndReturnSourceBounds() {
        var cases=0
        for(w in listOf(1,37,111,1920,2161,4096))for(h in listOf(1,233,1080,2257))
          for(vw in listOf(1,35,270,768,1080))for(vh in listOf(1,317,675,840,2200)) {
            val f=CircleFit.fit(w,h,vw,vh)!!
            assertTrue(f.left>=0 && f.top>=0 && f.left+f.width<=vw && f.top+f.height<=vh)
            assertEquals(PixelSelection(0,0,w,h),f.selection(f.x(0),f.y(0),f.x(w),f.y(h)))
            cases++
          }
        assertEquals(600,cases)
    }
}
