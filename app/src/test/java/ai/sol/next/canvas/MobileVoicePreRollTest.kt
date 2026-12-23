// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class MobileVoicePreRollTest {
    private fun tone(level: Int, hz: Int = 250) = ByteArray(640).also { data ->
        repeat(320) { i ->
            val sample = (level * sin(2.0 * PI * i * hz / 16000.0)).toInt()
            data[i * 2] = sample.toByte()
            data[i * 2 + 1] = (sample shr 8).toByte()
        }
    }

    @Test fun wraparoundKeepsAllTwelveFramesIncludingBothEarlyTriggersExactlyOnce() {
        val pre = MobileVoicePreRoll()
        val scratch = ByteArray(640)
        for (level in 1..27) {
            tone(3000 + level).copyInto(scratch)
            pre.push(scratch)
        }
        val gate = MobileVoiceGate(340)
        pre.seed(gate, 3)
        pre.clear()
        scratch.fill(0)
        repeat(14) { pre.push(scratch) }
        assertFalse(gate.active)
        gate.accept(tone(3028))
        gate.accept(tone(3029))
        assertTrue(gate.active)
        val pcm = gate.audio()
        assertEquals(14 * 640, pcm.size)
        repeat(14) { assertArrayEquals(tone(3016 + it), pcm.copyOfRange(it * 640, (it + 1) * 640)) }
        repeat(16) { assertFalse(gate.accept(scratch)) }
        assertTrue(gate.accept(scratch))
    }

    @Test fun listSeedingIsDefensiveAndDuplicateFramesAreNotInvented() {
        val gate = MobileVoiceGate(initialNoiseDb = -42.0)
        val samples = (1..3).map { tone(4200 + it) }
        gate.seedPreRoll(samples)
        samples.forEach { it.fill(0) }
        repeat(2) { gate.accept(tone(5000)) }
        val audio = gate.audio()
        assertEquals(5 * 640, audio.size)
        assertArrayEquals(tone(4201), audio.copyOf(640))
        assertEquals(-42.0, gate.currentNoiseDb, 0.0)
    }

    @Test fun steadyColdStartNoiseIsLearnedAndCarriedToNextGate() {
        val gate = MobileVoiceGate()
        val room = tone(825, 50) // -35 dBFS with no speech-like variation
        repeat(100) { gate.accept(room) }
        assertFalse(gate.speechDetected)
        assertEquals(-35.0, gate.currentNoiseDb, 0.3)
        val next = MobileVoiceGate(initialNoiseDb = gate.currentNoiseDb)
        assertEquals(gate.currentNoiseDb, next.currentNoiseDb, 0.0)
        repeat(10) { next.accept(tone(900)) }
        assertFalse(next.speechDetected)
        assertEquals(-60.0, MobileVoiceGate(initialNoiseDb = Double.NaN).currentNoiseDb, 0.0)
    }

    @Test fun softHeadsetInterruptionDoesNotHaveToPassALouderSecondOnsetThreshold() {
        val gate = MobileVoiceGate(340, initialNoiseDb = -35.0)
        val pre = MobileVoicePreRoll()
        val speech = tone(1650)
        repeat(10) { pre.push(ByteArray(640)) }
        repeat(2) { pre.push(speech) }
        pre.seed(gate, 2)
        repeat(3) { gate.accept(speech) }
        assertTrue(gate.active)
        assertEquals(15 * 640, gate.audio().size)
        assertEquals(-35.0, gate.currentNoiseDb, 0.0)
    }
}
