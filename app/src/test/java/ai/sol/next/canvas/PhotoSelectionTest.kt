package ai.sol.next.canvas

import org.junit.Assert.*
import org.junit.Test

class PhotoSelectionTest {
    @Test fun reversedFractionalEdgesCoverEverySelectedPixel(){
        assertEquals(PixelSelection(12,17,189,260),PixelSelection.resolve(200,300,100,100,94.2f,86.5f,6.3f,5.9f))
    }
    @Test fun dragBeyondImageIsClipped(){
        assertEquals(PixelSelection(0,0,200,300),PixelSelection.resolve(200,300,300,450,-10f,490f,330f,-20f))
    }
    @Test fun zeroAreaOrInvalidDataIsNotAnEdit(){
        assertNull(PixelSelection.resolve(500,400,100,80,3.5f,1f,3.5f,77f))
        assertNull(PixelSelection.resolve(100,400,0,80,3f,4f,5f,6f))
        assertNull(PixelSelection.resolve(100,400,1,80,Float.NaN,4f,5f,6f))
        assertNull(PixelSelection.resolve(100,400,100,80,103f,1f,117f,5f))
    }
}
