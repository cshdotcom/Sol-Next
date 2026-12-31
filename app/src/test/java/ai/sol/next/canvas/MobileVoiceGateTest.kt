// Copyright 2026 codex go. SPDX-License-Identifier: MIT
package ai.sol.next.canvas

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test

class MobileVoiceGateTest {
    private val zero = ByteArray(640)
    private fun frame(sample: (Int) -> Int): ByteArray = ByteArray(640).also { bytes ->
        repeat(320) { i ->
            val value = sample(i).coerceIn(-32768, 32767)
            bytes[2 * i] = value.toByte()
            bytes[2 * i + 1] = (value shr 8).toByte()
        }
    }
    private fun tone(peak: Int = 8000, hz: Int = 250) =
        frame { (peak * sin(2 * PI * hz * it / 16000)).toInt() }

    private fun feed(gate: MobileVoiceGate, count: Int, pcm: ByteArray) {
        repeat(count) { assertFalse(gate.accept(pcm)) }
    }

    @Test fun immediateSpeechStartsAtFirstCompleteFramePast90msAndClosesJustAfter500ms() {
        val g = MobileVoiceGate()
        feed(g, 4, tone())
        assertFalse(g.active)
        assertFalse(g.speechDetected)
        assertEquals(0, g.audio().size)
        assertFalse(g.accept(ByteArray(0)))
        assertFalse(g.accept(tone()))
        assertTrue(g.speechDetected && g.active)
        feed(g, 25, zero)
        assertTrue(g.active)
        assertTrue(g.accept(zero))
        assertFalse(g.active)
        assertTrue(g.speechDetected)
        assertEquals((5 + 5) * 640, g.audio().size)
        val result = g.audio()
        assertTrue(g.accept(tone()))
        assertArrayEquals(result, g.audio())
    }

    @Test fun circularPreRollIsOrderedLeadingSilenceIsTrimmedAndReusedInputIsSafe() {
        val g = MobileVoiceGate()
        val reused = ByteArray(640)
        for (level in 1..37) {
            frame { level }.copyInto(reused)
            assertFalse(g.accept(reused))
        }
        for (level in 1..5) {
            tone(5000 + level).copyInto(reused)
            assertFalse(g.accept(reused))
        }
        reused.fill(0)
        val pcm = g.audio()
        assertEquals(6400, pcm.size)
        repeat(5) { i ->
            assertArrayEquals(frame { i + 33 }, pcm.copyOfRange(i * 640, (i + 1) * 640))
            assertArrayEquals(tone(5001 + i), pcm.copyOfRange((i + 5) * 640, (i + 6) * 640))
        }
        pcm.fill(0)
        assertFalse(g.audio().contentEquals(pcm))
    }

    @Test fun midSentencePauseIsRetainedAndLaterQuietWordsAreNotCut() {
        val g = MobileVoiceGate()
        feed(g, 22, tone())
        feed(g, 25, zero)
        repeat(80) { assertFalse(g.accept(tone(if (it % 10 < 5) 1600 else 420))) }
        feed(g, 25, zero)
        assertTrue(g.accept(zero))
        assertEquals((22 + 25 + 80 + 5) * 640, g.audio().size)
        assertArrayEquals(tone(420), g.audio().copyOfRange(126 * 640, 127 * 640))
    }

    @Test fun oneSampleSpikeDoesNotRestartThePauseAndCapturedAudioIsUnchanged() {
        val spike = frame { if (it == 30) -32768 else 10 }
        for (before in listOf(5, 11, 16, 21, 24)) {
            val g = MobileVoiceGate()
            feed(g, 20, tone())
            feed(g, before, zero)
            assertFalse(g.accept(spike))
            // Preserve 520 ms after speech and at least 200 ms after an isolated spike.
            val after = maxOf(26 - before - 1, 10)
            feed(g, after - 1, zero)
            assertTrue(g.accept(zero))
            val audio = g.audio()
            assertEquals((20 + before + 1 + 5) * 640, audio.size)
            assertArrayEquals(spike, audio.copyOfRange((20 + before) * 640, (21 + before) * 640))
        }
    }

    @Test fun quietContinuationOrAmbiguousClicksKeepTheEntireWindow() {
        val spike = frame { if (it == 157) 22_000 else 0 }
        for (candidate in listOf(
            frame { if (it in 157..158) 22_000 else 0 },
            frame { if (it == 157) 22_000 else 82 }, // audible residual under the click
            tone(365, 180),
        )) {
            val g = MobileVoiceGate()
            feed(g, 24, tone())
            feed(g, 11, zero)
            assertFalse(g.accept(candidate))
            feed(g, 25, zero)
            assertTrue(g.accept(zero))
        }
        for (next in listOf(tone(390, 180), spike)) {
            val g = MobileVoiceGate()
            feed(g, 18, tone())
            feed(g, 11, zero)
            assertFalse(g.accept(spike))
            feed(g, 13, zero)
            assertFalse(g.accept(next)) // new syllable after a 500 ms mid-sentence pause
            feed(g, 25, zero)
            assertTrue(g.accept(zero))
            assertArrayEquals(next, g.audio().copyOfRange(43 * 640, 44 * 640))
        }
    }

    @Test fun onlyNearPurePowerLineHumCanReplaceSilence() {
        fun signal(hz: Int, mixed: Boolean, j: Int) = frame {
            val phase = 2.0 * PI * (j * 320 + it) / 16000
            (760 * sin(hz * phase) + if (mixed) 150 * sin(180 * phase) else 0.0).toInt()
        }
        for (hz in listOf(49, 50, 51, 59, 60, 61, 70, 85, 125)) {
            for (mixed in listOf(false, true)) {
                val g = MobileVoiceGate()
                feed(g, 15, tone())
                val end = (1..38).firstOrNull { g.accept(signal(hz, mixed, it)) }
                assertEquals("hz=$hz mixed=$mixed", if (!mixed && hz in listOf(50, 60)) 26 else 38, end)
            }
        }
        val g = MobileVoiceGate()
        feed(g, 15, tone())
        repeat(25) { assertFalse(g.accept(signal(50, false, it))) }
        feed(g, 10, tone(2500, 180))
        feed(g, 25, zero)
        assertTrue(g.accept(zero))
        assertEquals((15 + 25 + 10 + 5) * 640, g.audio().size)
    }

    @Test fun seededInterruptAndCustomEndpointsKeepTheirExplicitTiming() {
        for (ms in listOf(340, 520, 720)) {
            val g = MobileVoiceGate(silenceMs = ms)
            if (ms == 520) g.seedPreRoll(List(3) { tone() })
            feed(g, 10, tone())
            feed(g, 6, zero)
            assertFalse(g.accept(frame { if (it == 157) 28_000 else 0 }))
            feed(g, ms / 20 - 1, zero)
            assertTrue(g.accept(zero))
        }
    }

    @Test fun fanAfterVoiceEndsOnTheFirstFullFramePast750ms() {
        val g = MobileVoiceGate()
        feed(g, 15, zero)
        feed(g, 50, tone())
        feed(g, 37, tone(700))
        assertTrue(g.accept(tone(700)))
        assertEquals((5 + 50 + 5) * 640, g.audio().size)
        assertFalse(g.active)
    }

    @Test fun fanLikeLowPassNoiseAfterVoiceEscapesAndSpeechLoudToneDoesNot() {
        val random = Random(3)
        var sample = 0.0
        val g = MobileVoiceGate()
        feed(g, 110, tone())
        val end = (1..100).firstOrNull {
            g.accept(frame {
                sample = sample * 0.9 + random.nextGaussian() * 0.1
                (sample * 600 * 4.4).toInt()
            })
        }
        assertTrue("end frame=$end", end != null && end in 38..45)
    }

    @Test fun steadyRunIgnoresSilenceAndResetsOnAResumedWord() {
        val g = MobileVoiceGate()
        feed(g, 10, tone())
        feed(g, 35, tone(650))
        feed(g, 1, tone())
        feed(g, 21, tone(650))
        feed(g, 12, zero)
        feed(g, 16, tone(650))
        assertTrue(g.accept(tone(650)))
        assertEquals((10 + 35 + 1 + 5) * 640, g.audio().size)
    }

    @Test fun noSpeechForSilenceDcMainsImpulsesWhiteNoiseOrFanOnly() {
        val r = Random(7)
        var sample = 0.0
        for (noise in 0..6) {
            val g = MobileVoiceGate()
            repeat(320) { number ->
                val data = when (noise) {
                    0 -> zero
                    1 -> frame { 5000 }
                    2 -> tone(900, 50)
                    3 -> if (number % 12 < 4) tone() else zero
                    4 -> frame { (r.nextGaussian() * 2200).toInt() }
                    5 -> frame {
                        sample = sample * 0.9 + r.nextGaussian() * 0.1
                        (sample * 600 * 4.4).toInt()
                    }
                    else -> frame { if (it % 2 == 0) 32767 else -32768 }
                }
                assertFalse("noise=$noise frame=$number", g.accept(data))
                assertFalse("noise=$noise frame=$number", g.speechDetected || g.active)
            }
            assertEquals(0, g.audio().size)
            feed(g, 15, zero)
            feed(g, 10, tone())
            assertTrue(g.speechDetected)
        }
    }

    @Test fun adaptiveRoomFloorRejectsWeakBackgroundButAllowsAQuietSpeaker() {
        val g = MobileVoiceGate()
        feed(g, 90, tone(220))
        feed(g, 6, tone(390))
        assertFalse(g.active)
        feed(g, 120, zero)
        feed(g, 6, tone(390))
        assertTrue(g.active)
        feed(g, 12, zero)
        assertEquals((5 + 6 + 5) * 640, g.audio().size)
    }

    @Test fun malformedFramesCannotCorruptStateAndAnUtteranceIsCappedAt20s() {
        val g = MobileVoiceGate()
        for (n in listOf(1, 639, 641, 1280)) {
            assertThrows(IllegalArgumentException::class.java) { g.accept(ByteArray(n)) }
        }
        val loud = tone(32000)
        feed(g, 999, loud)
        assertTrue(g.active)
        assertTrue(g.accept(loud))
        assertEquals(640000, g.audio().size)
        assertFalse(g.active)
    }

    @Test fun dictationGateAcceptsBrightHighPassPhoneSpeechWhileRejectingSilenceAndDc() {
        val g = MobileVoiceGate(
            silenceMs = 700,
            minDb = -54.0,
            marginDb = 8.0,
            maxVariationRatio = 0.65,
        )
        // Silence and DC never trigger speech even under relaxed dictation parameters
        feed(g, 30, zero)
        feed(g, 30, frame { 4000 })
        assertFalse(g.speechDetected)
        // Bright 1200 Hz high-pass speech at moderate phone gain (~-42 dB) must trigger cleanly
        feed(g, 15, zero)
        feed(g, 10, tone(peak = 360, hz = 1200))
        assertTrue(g.speechDetected)
        assertTrue(g.audio().isNotEmpty())
    }

    /** Optional local upstream fixtures, never downloaded by the test or bundled into an APK. */
    @Test fun replayPinnedFreefallVoiceFixturesWhenAvailable() {
        val source = System.getProperty("freefall.voiceFixtures")
        assumeNotNull(source)
        val fixtures = listOf("voice", "voice-bench").flatMap { dir ->
            File(checkNotNull(source), dir).listFiles().orEmpty().filter { it.extension == "wav" }
        }
        assertEquals(16, fixtures.size)
        for (file in fixtures) {
            val buf = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            buf.position(12)
            var bytes: ByteArray? = null
            while (buf.remaining() >= 8 && bytes == null) {
                val tag = ByteArray(4).also { buf.get(it) }.toString(Charsets.US_ASCII)
                val size = buf.int
                val offset = buf.position()
                if (tag == "fmt ") {
                    assertEquals(1, buf.short.toInt())
                    assertEquals(1, buf.short.toInt())
                    assertEquals(16_000, buf.int)
                    assertEquals(16, buf.getShort(offset + 14).toInt())
                }
                if (tag == "data") bytes = ByteArray(size).also { buf.get(it) }
                buf.position(offset + size + (size and 1))
            }
            val pcm = checkNotNull(bytes)
            val g = MobileVoiceGate()
            val frames = (pcm.size + 639) / 640
            var lastVoice = -1
            var end = -1
            val chunk = ByteArray(640)
            repeat(frames + 55) { i ->
                chunk.fill(0)
                if (i < frames) pcm.copyInto(chunk, 0, i * 640, minOf(pcm.size, (i + 1) * 640))
                var power = 0L
                for (j in chunk.indices step 2) {
                    val sample = (chunk[j].toInt() and 255) or (chunk[j + 1].toInt() shl 8)
                    power += sample.toLong() * sample
                }
                if (power > 320 * 32768.0 * 32768 * 0.0001) lastVoice = i
                if (end < 0 && g.accept(chunk)) end = i
            }
            if (file.name in setOf("silence.wav", "cough.wav")) {
                assertTrue(file.name, !g.speechDetected && g.audio().isEmpty())
            } else {
                assertTrue(file.name + " end=$end last=$lastVoice", g.speechDetected && end > lastVoice)
                assertTrue(file.name, g.audio().isNotEmpty())
            }
        }
    }
}
