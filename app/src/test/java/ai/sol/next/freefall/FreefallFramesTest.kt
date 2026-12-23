// Adapted from walidboulanouar/freefall tests/test_safety_tasks_capture.py.
// Copyright (c) 2026 Freefall contributors. MIT license reproduced in FreefallFrames.kt.
package ai.sol.next.freefall

import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class FreefallFramesTest {
    private fun FreefallFrames.flat(value: Int, nowMs: Long) =
        checkRows(200, 100, nowMs) { pixels, _, _ -> pixels.fill(0xff000000.toInt() or (value * 0x010101)) }

    @Test fun upstreamFitAndDownscale() {
        assertEquals(1280 to 831, FreefallFrames.fitSize(3024, 1964, 1280))
        assertEquals(800 to 600, FreefallFrames.fitSize(800, 600, 1280))
        assertEquals(1280 to 800, FreefallFrames.fitSize(2560, 1600, 1280))
        assertEquals(1 to 96, FreefallFrames.fitSize(1, 2400, 96))
        assertEquals(2 to 5, FreefallFrames.fitSize(5, 10, 5)) // Python round ties to even.
    }

    @Test fun upstreamChangeGate() {
        val frames = FreefallFrames(threshold = 2.0, heartbeatMs = 1000)
        assertEquals(FreefallFrameChange(true, true, 255.0), frames.flat(0, 0))
        assertEquals(FreefallFrameChange(false, false, 0.0), frames.flat(0, 200))
        assertEquals(FreefallFrameChange(true, true, 255.0), frames.flat(255, 400))
        assertEquals(FreefallFrameChange(true, false, 0.0), frames.flat(255, 1500))
    }

    @Test fun comparesOnlyAgainstKeptFrameAndHeartbeatIsNotChange() {
        val frames = FreefallFrames()
        frames.flat(100, 100)
        assertEquals(FreefallFrameChange(false, false, 1.0), frames.flat(101, 200))
        assertEquals(FreefallFrameChange(true, true, 2.0), frames.flat(102, 300))
        assertEquals(FreefallFrameChange(false, false, 1.0), frames.flat(103, 2299))
        assertEquals(FreefallFrameChange(true, false, 1.0), frames.flat(103, 2300))
        assertEquals(FreefallFrameChange(false, false, 0.0), frames.flat(103, 2301))
        frames.reset()
        assertEquals(FreefallFrameChange(true, true, 255.0), frames.flat(103, 2302))
    }

    @Test fun thresholdIsInclusiveAndLumaIsUnsigned() {
        val frames = FreefallFrames()
        frames.flat(0, 0)
        val exactly = frames.checkRows(96, 60, 1) { pixels, _, _ ->
            for (i in pixels.indices) pixels[i] = if (i % 2 == 0) 0x010101 else 0x020202
        }
        assertEquals(FreefallFrameChange(true, true, 1.5), exactly)
        assertEquals(128.0, FreefallFrames.diffScore(byteArrayOf(0, 127), byteArrayOf(-1, -128)), 0.0)
    }

    @Test fun rejectedOrUnreadableInputCannotMoveTheReference() {
        val frames = FreefallFrames()
        frames.flat(35, 0)
        assertThrows(IllegalStateException::class.java) {
            frames.checkRows(128, 240, 1) { _, _, _ -> error("synthetic frame failure") }
        }
        assertEquals(FreefallFrameChange(false, false, 0.0), frames.flat(35, 2))
    }

    @Test fun matchesPillowGateThumbnailByteForByte() {
        // SHA-256 of upstream gate.thumbnail(rgb).tobytes(), Pillow 12.1.1, synthetic formula below.
        val expected = mapOf(
            (200 to 100) to "14736da417ebc77f9b6f5c481757e9a5bb667d5a836810c9c786f30f7887d469",
            (96 to 60) to "025f25abf28cd8a7246d7a63960cf00db2d03f340b0a928fb19d643e83d3001c",
            (37 to 19) to "adbf4c86ae573d50f2342b41dac7d2c0aa60f4f65fee8b940f96977f99d0461f",
            (1 to 1) to "32ead73abab870ab0c7ba67a2337215e63ae49394d3c22dbf133e7ce1c7a2a0a",
            (17 to 93) to "f49295688cf5dac851e607ac08a0a2e166fcbb71162f0b7749eb1c38c4761c23",
            (217 to 419) to "192e7fc463c3992c65f0be6c4233e5452e61dc106036cae563cbcda3b0336e41",
            (1080 to 2400) to "76b62132d5ee9a306b6bb0d5fe9f47349e0dff7b35384c8d70e457a149d8bb5d",
        )
        for ((size, hash) in expected) {
            val (width, height) = size
            val gray = FreefallThumbnail(width, height).sample { pixels, top, rows ->
                assertTrue(pixels.size <= 32_768)
                for (offset in 0 until rows) for (x in 0 until width) {
                    val y = top + offset
                    val r = (x * 13 + y * 5) and 255
                    val g = (x * x + 3 * y) and 255
                    val b = (11 * y + 37 * x) and 255
                    pixels[offset * width + x] = 0xff000000.toInt() or (r shl 16) or (g shl 8) or b
                }
            }
            assertEquals(96 * 60, gray.size)
            val digest = MessageDigest.getInstance("SHA-256").digest(gray).joinToString("") { "%02x".format(it) }
            assertEquals(size.toString(), hash, digest)
        }
    }
}
