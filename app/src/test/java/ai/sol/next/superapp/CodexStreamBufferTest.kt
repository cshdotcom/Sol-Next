package ai.sol.next.superapp

import org.junit.Assert.*
import org.junit.Test

class CodexStreamBufferTest {
    @Test fun firstIsImmediateAndOnlyOneFrameIsScheduledPerBurst() {
        val stream=CodexStreamBuffer()
        assertEquals(CodexStreamBuffer.Update.FIRST,stream.append("首"))
        assertEquals("首",stream.frame())
        assertEquals(1,(1..4000).count {stream.append("字")==CodexStreamBuffer.Update.SCHEDULE})
        assertEquals("首"+"字".repeat(4000),stream.frame())
        assertEquals(CodexStreamBuffer.Update.SCHEDULE,stream.append("尾"))
        assertTrue(stream.finish()!!.endsWith("尾"))
        assertNull(stream.frame())
        assertEquals(CodexStreamBuffer.Update.MERGED,stream.append("late"))
    }
    @Test fun tailIsBoundedWithoutBreakingSurrogatePairs() {
        val stream=CodexStreamBuffer(4)
        stream.append("0123456789")
        assertEquals("6789",stream.frame())
        stream.append("🙂abc")
        assertEquals("abc",stream.finish())
    }
}
