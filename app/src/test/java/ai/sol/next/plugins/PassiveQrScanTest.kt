// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.plugins

import ai.sol.next.bg.sharedArgbSignature
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Test

class PassiveQrScanTest {
    @Test fun argbHashMatchesBitmapStripReadsIncludingPartialFinalRows() {
        for ((width, height) in listOf(1 to 1, 13 to 16, 43 to 37, 720 to 1600)) {
            val pixels = IntArray(width * height) { it * 0x1000193 }
            val strip = IntArray(width * 16)
            var expected = (width.toLong() shl 32) or height.toLong()
            for (y in 0 until height step 16) {
                System.arraycopy(pixels, y * width, strip, 0, minOf(16, height - y) * width)
                expected = expected * 1_000_003L + strip.contentHashCode()
            }
            assertEquals(expected, sharedArgbSignature(pixels, width, height))
        }
    }

    @Test fun fullResolutionScansMatchOrdinaryDecoderAcrossPolaritiesAndScreenshots() {
        val qr = SolQrEngine.encode("http://192.168.43.1:18990/?pin=4821", SolQrEngine.EccLevel.H)
        val size = 360
        val pixels = SolQrEngine.renderMatrixToPixels(qr, sizePx = size, quietZoneModules = 4)
        val parent = Job()
        fun checkScan(source: IntArray, w: Int, h: Int, expected: Boolean) {
            assertEquals(expected, SolQrEngine.decodeQrPixels(source, w, h) != null)
            assertEquals(expected, runBlocking(parent) { SolQrEngine.containsPassiveQrInPlace(source.copyOf(), w, h) })
        }
        try {
            checkScan(pixels, size, size, true)
            checkScan(IntArray(pixels.size) { pixels[it] xor 0xffffff }, size, size, true)
            val screen = IntArray(640 * 920) { 0xfff3f5f8.toInt() }
            checkScan(screen, 640, 920, false)
            for (row in 0 until size) {
                pixels.copyInto(screen, (260 + row) * 640 + 140, row * size, (row + 1) * size)
            }
            checkScan(screen, 640, 920, true)
        } finally {
            parent.cancel()
        }
    }

    @Test(expected = CancellationException::class)
    fun revokedCaptureIsNeverTreatedAsAnEmptyScreen() {
        val parent = Job().apply { cancel() }
        runBlocking(parent) { SolQrEngine.containsPassiveQrInPlace(IntArray(64 * 64), 64, 64) }
    }

    @Test(expected = IllegalArgumentException::class)
    fun partialPixelBufferCannotPassTheScreenCheck() {
        val parent = Job()
        try {
            runBlocking(parent) { SolQrEngine.containsPassiveQrInPlace(IntArray(64 * 64 - 1), 64, 64) }
        } finally {
            parent.cancel()
        }
    }
}
