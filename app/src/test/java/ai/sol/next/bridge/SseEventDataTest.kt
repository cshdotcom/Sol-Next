// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.nio.charset.CharacterCodingException
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SseEventDataTest {
    @Test fun decodeAcrossScratchAndSegmentBoundariesWithoutReadingAhead() {
        val reader = SseEventData()
        val lines = listOf(
            "\uFEFFdata: 你好🌈", "", "a".repeat(1024), "\r", "a".repeat(1020) + "🌈",
            "b".repeat(1021) + "🌈", "中文".repeat(2_000), "event: message", ": é", "短",
        )
        for (delimiter in listOf("\r", "\n")) {
            for (line in lines) {
                val source = Buffer().writeUtf8("x".repeat(8191)).writeUtf8(line).writeUtf8(delimiter + "next")
                source.skip(8191)
                assertEquals(line.removeSuffix("\r"), reader.readLine(source, line.encodeToByteArray().size.toLong()))
                assertEquals("next", source.readUtf8())
            }
        }
    }

    @Test fun rejectInvalidUtf8AtLineEndEvenInCommentsAndResetBetweenReads() {
        val reader = SseEventData()
        val invalid = listOf("80", "c0af", "eda080", "f4908080", "e4b8", "f09f8c")
        for (size in listOf(16, 1024, 1025)) {
            for (hex in invalid) {
                val tail = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                val source = Buffer().writeUtf8(":".padEnd(size - tail.size)).write(tail).writeUtf8("\ndata: 好\n")
                assertThrows(CharacterCodingException::class.java) { reader.readLine(source, size.toLong()) }
                assertEquals("data: 好", reader.readLine(source, 9))
            }
        }
    }

    @Test fun decodingAnotherLineCannotMutateEarlierEventText() {
        val reader = SseEventData()
        val first = "data: 片段🙂"
        val second = "data:续"
        val source = Buffer().writeUtf8("$first\n$second\n")
        reader.append(reader.readLine(source, first.encodeToByteArray().size.toLong()))
        reader.append(reader.readLine(source, second.encodeToByteArray().size.toLong()))
        assertEquals(0, reader.offset)
        assertEquals("片段🙂\n续", reader.take())
    }
}
