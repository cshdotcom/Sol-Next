// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.session

import org.junit.Assert.*
import org.junit.Test

class StreamRenderBufferTest {
    @Test fun voicePreviewLimitsCopiesButNeverShortensTheSpokenBufferOrSplitsEmoji() {
        val preview = StreamRenderBuffer.VoicePreview(120f)
        val reply = StringBuilder("你")
        assertEquals("你", preview.snapshot(reply, 0L))
        assertNull(preview.snapshot(reply.append("好"), 1L))
        assertEquals("你好", preview.snapshot(reply, 2L, final = true))
        preview.reset()
        reply.clear().append("好".repeat(259)).append("🚀")
        assertEquals("好".repeat(259), preview.snapshot(reply, 3L))
        repeat(1000) { assertNull(preview.snapshot(reply.append("呀"), 4L + it * 10000000L)) }
        assertEquals(1261, reply.length)
        assertTrue(reply.endsWith("呀".repeat(1000)))
    }

    @Test fun firstTokenIsImmediateAndBothRefreshRatesKeepTheExactTail() {
        for (hz in listOf(60, 120)) {
            val buffer = StreamRenderBuffer(hz.toFloat())
            val renders = mutableListOf<String>()
            repeat(1000) { i -> buffer.append("界", i * 1_000_000L)?.let(renders::add) }
            assertEquals("界", renders.first())
            assertTrue(renders.size in (hz * 9 / 10)..hz)
            buffer.flush(1_000_000_000L)?.let(renders::add)
            assertEquals("界".repeat(1000), renders.last())
            assertNull(buffer.flush(1_000_000_000L))
        }
    }

    @Test fun largeResponsesAndInterruptionDoNotLosePendingText() {
        val buffer = StreamRenderBuffer(120f)
        val initial = "a".repeat(8192)
        assertEquals(initial, buffer.append(initial, 0L))
        assertNull(buffer.append("b", 20_000_000L))
        assertEquals(initial + "b", buffer.flush(20_000_000L))
        assertNull(buffer.append("c", 21_000_000L))
        assertEquals(initial + "bc", buffer.toString())
    }
}
