package ai.sol.next.assist

import ai.sol.next.canvas.PixelSelection
import java.nio.*
import kotlin.math.*
import org.junit.Test
import org.junit.Assert.*

class CreativeTests {
    private val white=0xfff1f2f3.toInt()
    private val red=0xffae2743.toInt()
    private fun source()=IntArray(600){i->if(i%30 in 3..8 && i/30 in 4..9)red else white}
    private val box=PixelSelection(1,2,11,12)

    @Test fun foregroundMaskAndErasure() {
        val original=source()
        val mask=CreativePixels.mask(original,30,20,box,true)
        assertEquals(36,mask.count {it})
        val erased=CreativePixels.edit(original,30,20,box,true,null)
        assertTrue(erased.all {it==white})
        assertArrayEquals(source(),original)
    }

    @Test fun subjectMovesAndCopiesStayUnchanged() {
        val original=source()
        val result=CreativePixels.edit(original,30,20,box,true,18 to 8)
        assertEquals(red,result[11*30+20])
        assertEquals(white,result[6*30+5])
        assertEquals(36,result.count {it==red})
        assertArrayEquals(source(),original)
    }

    @Test fun partialEdgesAndInvalidInputs() {
        assertThrows(IllegalArgumentException::class.java){CreativePixels.edit(source(),30,20,box,true,27 to 0)}
        assertThrows(IllegalArgumentException::class.java){CreativePixels.edit(source(),30,20,PixelSelection(0,0,30,20),false,null)}
        assertThrows(IllegalArgumentException::class.java){CreativePixels.mask(IntArray(600){white},30,20,box,true)}
        assertTrue(CreativePixels.edit(source(),30,20,PixelSelection(0,0,11,12),false,null).all{it==white})
    }

    @Test fun stylizedPixelsAreRealDeterministicAndDifferent() {
        val input=source()
        val a=CreativePixels.oil(input,30,20)
        val b=CreativePixels.cartoon(input,30,20)
        assertFalse(a.contentEquals(input));assertFalse(a.contentEquals(b));assertFalse(b.contentEquals(input))
        assertArrayEquals(a,CreativePixels.oil(input,30,20));assertArrayEquals(input,source())
    }

    @Test fun stereoDurationChannelIsolationAndRumbleReduction() {
        val input=ShortArray(96000){i->if(i%2==0)(12000*sin(2*PI*32*i/96000)).toInt().toShort() else 0}
        val result=CreativeSound(48000,2,1f).clean(input)
        assertEquals(input.size,result.size)
        assertTrue(result.indices.filter {it%2==1}.all{result[it]==0.toShort()})
        fun power(a:ShortArray)=a.sumOf {it.toDouble()*it}
        assertTrue(power(result)<power(input)*.2)
        assertArrayEquals(input,CreativeSound(48000,2,0f).clean(input))
    }

    @Test fun supportedAudioEncodingsAndWaveLengths() {
        val source=ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putFloat(0f).putFloat(1.1f).putFloat(Float.NaN)
        source.flip()
        assertArrayEquals(shortArrayOf(0,32767,0),CreativeSound.pcm(source,4))
        assertArrayEquals(shortArrayOf(-32768,0,32512),CreativeSound.pcm(ByteBuffer.wrap(byteArrayOf(0,-128,-1)),3))
        val wave=CreativeSound(44100,2,.7f).header(176400)
        assertEquals("RIFF",wave.copyOfRange(0,4).decodeToString())
        val b=ByteBuffer.wrap(wave).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(176436,b.getInt(4));assertEquals(44100,b.getInt(24))
        assertEquals(176400,b.getInt(40))
        assertThrows(IllegalArgumentException::class.java){CreativeSound(16000,8,1f)}
    }
}
