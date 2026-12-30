// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SharedFrameSignatureTest {
    // Original Bitmap.getPixels strip semantics, including a reused partial tail.
    private fun reference(pixels: IntArray, width: Int, height: Int): Long {
        val strip = IntArray(width * 16)
        var result = (width.toLong() shl 32) or height.toLong()
        for (y in 0 until height step 16) {
            System.arraycopy(pixels, y * width, strip, 0, width * minOf(16, height - y))
            result = result * 1_000_003L + strip.contentHashCode()
        }
        return result
    }

    @Test fun passiveAndActionReadsMatchEveryTailLengthAndDoNotModifyTheQrInput() {
        val rng = Random(1114)
        val sizes = buildList {
            for (w in 1..9) for (h in 1..49) add(w to h)
            add(719 to 1281)
            add(1080 to 2400)
            add(2400 to 1080)
        }
        for ((w, h) in sizes) {
            val pixels = IntArray(w * h) { rng.nextInt() }
            val before = pixels.copyOf()
            val expected = reference(pixels, w, h)
            val passive = sharedArgbSignature(pixels, w, h)
            assertEquals("passive ${w}x$h", expected, passive)
            assertArrayEquals(before, pixels)
            var next = 0
            val verification = sharedStripSignature(w, h) { strip, y, rows ->
                assertEquals(next, y)
                assertEquals(minOf(16, h - y), rows)
                pixels.copyInto(strip, 0, y * w, (y + rows) * w)
                next += rows
            }
            assertEquals(h, next)
            assertEquals("verification ${w}x$h", expected, verification)
        }
    }

    @Test fun evenOneChangedPixelIsObservedAtStripBoundariesAndOffThePreviewGrid() {
        val w = 13
        val h = 35
        val pixels = IntArray(w * h) { 0xff348a19.toInt() }
        val baseline = sharedArgbSignature(pixels, w, h)
        for (index in pixels.indices) {
            pixels[index] = pixels[index] xor 1
            val changed = sharedArgbSignature(pixels, w, h)
            assertNotEquals("pixel $index", baseline, changed)
            assertEquals(reference(pixels, w, h), changed)
            pixels[index] = pixels[index] xor 1
        }
        assertEquals(baseline, sharedArgbSignature(pixels, w, h))
    }

    @Test(expected = IllegalArgumentException::class)
    fun noSignatureForTruncatedBuffers() {
        sharedArgbSignature(IntArray(15), 4, 4)
    }
}
