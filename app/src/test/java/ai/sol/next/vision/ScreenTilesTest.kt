package ai.sol.next.vision

import org.junit.Assert.*
import org.junit.Test

class ScreenTilesTest {
    @Test fun everyPixelIncludingLastRowAndColumnInvalidatesItsRasterKey() {
        val width=97;val height=103
        val original=IntArray(width*height){-1}
        val baseline=ScreenTiles.fromPixels(width,height,original)
        assertTrue(ScreenTiles.fromPixels(width,height,original).dirty(baseline)!!.isEmpty())
        for(index in listOf(0,1,47,48,96,width*47+47,width*48+48,original.lastIndex)) {
            val pixels=original.copyOf();pixels[index]=0xff112233.toInt()
            val changed=ScreenTiles.fromPixels(width,height,pixels)
            assertNotEquals(baseline.signature(),changed.signature())
            val dirty=changed.dirty(baseline)
            assertTrue(dirty==null || dirty.isNotEmpty())
        }
    }
    @Test fun orientationOrLargeChangesRequireFullRefresh() {
        val a=ScreenTiles.fromPixels(96,144,IntArray(96*144){1})
        val rotated=ScreenTiles.fromPixels(144,96,IntArray(96*144){1})
        assertNotEquals(a.signature(),rotated.signature());assertNull(rotated.dirty(a))
        val changed=ScreenTiles.fromPixels(96,144,IntArray(96*144){2})
        assertNull(changed.dirty(a))
    }
}
