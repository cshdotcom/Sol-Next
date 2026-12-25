/* SPDX-License-Identifier: Apache-2.0 */
package ai.sol.next.skydive

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Test

class SkydiveHttpBodyTest {
    @Test fun limitCapsReadWithoutConsumingNextByte() {
        val stream = ByteArrayInputStream("ABC".toByteArray())
        assertEquals("", stream.readSkydiveUtf8(0))
        assertEquals("AB", stream.readSkydiveUtf8(2))
        assertEquals('C'.code, stream.read())
        assertEquals("", stream.readSkydiveUtf8(8192))
    }

    @Test fun shortReadsReassembleUtf8BeforeDecoding() {
        val body = """{"message":"请稍后重试"}"""
        val stream = object : ByteArrayInputStream(body.toByteArray()) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(1, len))
        }
        assertEquals(body, stream.readSkydiveUtf8(131_072))
    }
}
