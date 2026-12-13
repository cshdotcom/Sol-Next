package ai.sol.next.vision

import org.junit.Assert.*
import org.junit.Test

/** Pure JVM fixtures: no Context, Bitmap, models, external data, or network. */
class CircleLocatorTest {
    private val red = 0xffed1515.toInt()
    private val blue = 0xff1a56dc.toInt()
    private val white = 0xfffafafa.toInt()
    private val left=CircleBox(8,11,32,44)
    private val right=CircleBox(127,50,157,93)
    private val center=CircleBox(66,34,96,68)
    private fun raster(vararg items:Pair<CircleBox,Int>):CircleRaster {
        val pixels=IntArray(160*100){white}
        items.forEach { (b,c) -> for(y in b.top until b.bottom) for(x in b.left until b.right) pixels[160*y+x]=c }
        return CircleRaster(160,100,pixels)
    }
    private fun find(text:String,r:CircleRaster,detected:List<CircleObservation> = emptyList()) =
        CircleMatcher.locate(r,CircleQuery.parse(text),detected)
    @Test fun fullAndLastPixelProjectionRemainHalfOpen() {
        assertEquals(CircleBox(0,0,4031,3023),CircleBox(0,0,448,336).project(448,336,4031,3023))
        val b=CircleBox(447,335,448,336).project(448,336,4031,3023)
        assertEquals(4031,b.right); assertEquals(3023,b.bottom)
        assertTrue(b.w>0 && b.h>0)
        assertEquals(CircleBox(0,0,1,1),CircleBox(-2,-2,1,1).project(160,100,160,100))
    }
    @Test fun onlyAnUnambiguousMatchingComponentIsSuggested() {
        val r=raster(left to red,right to red,center to blue)
        assertEquals(2,find("red object",r).size)
        assertFalse(find("red object",r).any {it.suggested})
        for(query in listOf("左上方的红色方块","red object on the left","красный квадрат слева","左の赤い")) {
            val got=find(query,r)
            assertEquals(query,left,got.single().box)
            assertTrue(query,got.single().suggested)
        }
        assertTrue(find("green object",r).isEmpty())
    }
    @Test fun relativeLocationInDifferentLanguagesUsesTheOtherObject() {
        val r=raster(left to red,right to red,center to blue)
        for(query in listOf("蓝色方块左边的红色方块","the red square left of the blue box","красный квадрат слева от синего")) {
            val hit=find(query,r).single()
            assertEquals(query,left,hit.box)
            assertTrue(query,hit.related && hit.suggested)
        }
        assertFalse(find("red object near the green box",r).any { it.suggested })
    }
    @Test fun contentLabelsMustCorroborateSpecificRequests() {
        val r=raster(left to red)
        val query=CircleQuery.parse("red car")
        assertFalse(CircleMatcher.locate(r,query,emptyList()).single().suggested)
        val tags=mapOf(left to listOf("car" to 89))
        assertTrue(CircleMatcher.locate(r,query,emptyList(),tags).single().suggested)
        assertFalse(CircleMatcher.locate(r,CircleQuery.parse("red sedan X99"),emptyList(),tags).any{it.suggested})
        val ml=CircleObservation(left,CircleSource.OBJECT,"汽车",90)
        assertEquals(1,find("红色汽车",r,listOf(ml)).size)
        assertTrue(find("red car",r,listOf(ml)).single().suggested)
    }
    @Test fun noGuessWhenBlankUniformNoisyOrTransparent() {
        assertTrue(find("blue",raster()).isEmpty())
        assertTrue(find("blue",raster(CircleBox(0,0,160,100) to blue)).isEmpty())
        assertTrue(find("blue",raster(CircleBox(7,6,8,7) to blue)).isEmpty())
        assertTrue(find("blue",raster(left to 0x000000fe)).isEmpty())
        assertTrue(find("unknown animal",raster()).isEmpty())
        assertFalse(find("unknown gadget",raster(right to blue)).any{it.suggested})
    }
    @Test fun quotedTextIsNotTreatedAsAColorAndNoMoreThanFourResults() {
        val ocr=CircleObservation(right,CircleSource.TEXT,"RED")
        assertEquals(right,find("find “RED”",raster(left to red),listOf(ocr)).single().box)
        val r=raster(*(0..5).map { CircleBox(4+it*25,5,14+it*25,20) to red }.toTypedArray())
        val candidates=find("red",r)
        assertEquals(4,candidates.size)
        assertFalse(candidates.any {it.suggested})
    }
}
