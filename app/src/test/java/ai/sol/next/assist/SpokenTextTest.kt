package ai.sol.next.assist
import org.junit.Assert.*
import org.junit.Test

class SpokenTextTest {
    @Test fun boundaries(){
        val input="123🙂中文。abc\n"+"🙂".repeat(42)
        for(limit in 4..15) {
            val parts=SpokenText.chunks(input,limit)
            assertEquals(input,parts.joinToString(""))
            assertTrue(parts.all{ it.length<=limit && !it.last().isHighSurrogate() && !it.first().isLowSurrogate() })
        }
    }
    @Test fun lengths(){
        for(hz in listOf(8000,16000,44100,48000,96000)) {
            val resampler=SpokenResampler(hz)
            val output=mutableListOf<Short>()
            repeat(hz){resampler.sample(1234){output+=it}}
            resampler.finish{output+=it}
            assertEquals(16000,output.size)
            assertTrue(output.all{it.toInt()==1234})
        }
    }
    @Test fun verbatim(){
        val lines=listOf("决定继续。","明天交付。","We agreed.","Нужно проверить.")
        val recap=SpokenText.recap("[00:00] "+lines.joinToString("\n"))
        assertEquals(listOf(lines[0],lines[2]),recap.decisions)
        assertEquals(listOf(lines[1],lines[3]),recap.actions)
        assertTrue(recap.summary.all {it in lines})
    }
    @Test fun language(){
        assertTrue(SpokenText.canUseLocalAsr("zh-CN"))
        assertFalse(SpokenText.canUseLocalAsr("fr"))
        assertNotEquals(SpokenText.translationKey("a","en","ru"), SpokenText.translationKey("a","ru","en"))
        assertEquals("01:01:03",SpokenText.stamp(3663))
    }
}
