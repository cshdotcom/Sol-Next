// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class SolRgbaPlaneReaderTest {
    @Test fun reusingScratchPreservesChannelsAtOddOffsetsWithNoFinalPadding() {
        val reader = SolRgbaPlaneReader()
        val width = 17
        val height = 9
        for (direct in listOf(false, true)) {
            for (stride in listOf(4, 5, 7, 8, 12, 4)) {
                val row = width * stride + 11
                val first = 3
                val size = first + (height - 1) * row + (width - 1) * stride + 4
                val source = if (direct) ByteBuffer.allocateDirect(size) else ByteBuffer.allocate(size)
                val expected = ByteArray(width * height * 4)
                for (y in 0 until height) for (x in 0 until width) for (c in 0..3) {
                    val i = (y * width + x) * 4 + c
                    val value = (i * 13 + stride).toByte()
                    source.put(first + y * row + x * stride + c, value)
                    expected[i] = value
                }
                val view = source.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN)
                view.position(first)
                val result = requireNotNull(reader.pixels(view, width, height, row, stride))
                assertEquals(first, view.position())
                assertEquals(size, view.limit())
                assertEquals(ByteOrder.LITTLE_ENDIAN, view.order())
                assertEquals(0, result.position())
                assertEquals(expected.size, result.remaining())
                assertArrayEquals(expected, ByteArray(result.remaining()).also { result.get(it) })
                result.order(ByteOrder.LITTLE_ENDIAN)
                view.limit(size - 1)
                assertNull(reader.pixels(view, width, height, row, stride))
            }
        }
    }

    @Test fun packedRowsStillUseTheSourceViewWithoutConsumingIt() {
        val source = ByteBuffer.allocateDirect(40)
        source.position(5)
        val output = requireNotNull(SolRgbaPlaneReader().pixels(source, 4, 2, 16, 4))
        source.put(5, 42.toByte())
        assertEquals(32, output.remaining())
        assertEquals(42, output.get().toInt())
        assertEquals(5, source.position())
        assertEquals(40, source.limit())
    }
}
