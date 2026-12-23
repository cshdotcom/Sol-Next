package ai.sol.next.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class SolWakeWordKwsTest {

    private fun sineFrame16k(freqHz: Double, amplitude: Double, samples: Int = 320, phaseOffset: Int = 0): ShortArray =
        ShortArray(samples) { i ->
            val t = (phaseOffset + i).toDouble() / 16_000.0
            (sin(2.0 * PI * freqHz * t) * amplitude * 32767.0)
                .toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }

    @Test
    fun splitWakeAliasesPreservesGreetingCommaWhileSplittingMultiAliasLists() {
        assertEquals(listOf("Hi, 阿比比"), SolKwsPhonemeCompiler.splitWakeAliases("Hi, 阿比比"))
        assertEquals(listOf("Hi, 阿比比", "小星"), SolKwsPhonemeCompiler.splitWakeAliases("Hi, 阿比比, 小星"))
        assertEquals(
            listOf("小星", "你好索尔", "Hey Sol"),
            SolKwsPhonemeCompiler.splitWakeAliases("小星, 你好索尔, Hey Sol"),
        )
        assertEquals(
            listOf("小codex go", "索尔同学"),
            SolKwsPhonemeCompiler.splitWakeAliases("小codex go, 索尔同学"),
        )
        assertEquals(
            listOf("你好，小星", "Hey, Sol"),
            SolKwsPhonemeCompiler.splitWakeAliases("你好，小星 / Hey, Sol"),
        )
        assertTrue(SolKwsPhonemeCompiler.isDefaultAbibiAlias("Hi, 阿比比"))
        assertTrue(SolKwsPhonemeCompiler.isDefaultAbibiAlias("阿比比"))
        assertFalse(SolKwsPhonemeCompiler.isDefaultAbibiAlias("小星"))
        assertEquals("Hey_Sol", SolKwsPhonemeCompiler.sanitizeLabel("Hey Sol"))
        assertEquals("Hey Sol", SolKwsPhonemeCompiler.restoreDisplayLabel("Hey_Sol"))
    }

    @Test
    fun wakeWordMatcherMatchesAllAbibiStylesAndCustomMultiAliasesWhileRejectingUnrelatedSpeech() {
        val directCases = listOf(
            "Hi, 阿比比",
            "Hey, 阿比比",
            "Hello, 阿比比",
            "嗨，阿比比",
            "嘿阿比比",
            "你好阿比比",
            "阿比比",
            "小阿比比",
            "小比比",
            "阿比比在吗",
            "比比你好",
            "Hi 比比",
            "嗨，比比",
        )
        for (phrase in directCases) {
            val res = SolWakeWordMatcher.match(phrase)
            assertTrue("Expected '$phrase' to match default 阿比比 wake-word", res.matched)
            assertEquals("Expected empty follow-up for bare call '$phrase'", "", res.followUpCommand)
        }

        // One-Shot command extraction
        val feedCmd = SolWakeWordMatcher.match("喂阿比比，播放音乐")
        assertTrue(feedCmd.matched)
        assertEquals("播放音乐", feedCmd.followUpCommand)

        val inThereCmd = SolWakeWordMatcher.match("阿比比在吗，帮我导航去火车站")
        assertTrue(inThereCmd.matched)
        assertEquals("帮我导航去火车站", inThereCmd.followUpCommand)

        // Multi-alias custom phrases ("小星, 索尔同学")
        val alias1 = SolWakeWordMatcher.match("小星，帮我查一下明天天气", customPhrase = "小星, 索尔同学")
        assertTrue(alias1.matched)
        assertEquals("小星", alias1.matchedAlias)
        assertEquals("帮我查一下明天天气", alias1.followUpCommand)

        val alias2 = SolWakeWordMatcher.match("索尔同学打开高德地图", customPhrase = "小星, 索尔同学")
        assertTrue(alias2.matched)
        assertEquals("索尔同学", alias2.matchedAlias)
        assertEquals("打开高德地图", alias2.followUpCommand)

        // Switching to custom-only phrase cleanly disables 阿比比!
        assertFalse(SolWakeWordMatcher.match("Hi, 阿比比", customPhrase = "小星, 索尔同学").matched)

        // Normal unrelated Chinese speech MUST NOT falsely wake
        assertFalse(SolWakeWordMatcher.match("今天天气真不错").matched)
        assertFalse(SolWakeWordMatcher.match("今天下午去超市买苹果").matched)
        assertFalse(SolWakeWordMatcher.match("打开淘宝对比一下价格").matched)
        assertFalse(SolWakeWordMatcher.match("我们明天去公园散步吧").matched)

        // Trailing One-Shot residue stripping
        assertEquals(
            "帮我导航去火车站",
            SolWakeWordMatcher.stripLeadingWakeResidue("，帮我导航去火车站"),
        )
        assertEquals(
            "播放音乐",
            SolWakeWordMatcher.stripLeadingWakeResidue("阿比比，播放音乐"),
        )
    }

    @Test
    fun zeroOnnxAcousticVadDetectsSpeechBurstHangoverAndBargeInWhileRejectingRumbleAndHiss() {
        val vad = SolAcousticVad(silenceHangoverMs = 440, minSpeechMs = 100)
        val quiet = sineFrame16k(500.0, 0.002)

        // Calibrate quiet room (10 frames = 200ms)
        repeat(10) {
            val r = vad.processFrame(quiet)
            assertFalse(r.isSpeech)
            assertEquals(SolAcousticVad.VadEvent.SILENCE, r.event)
        }

        // Low-frequency 50 Hz fan/AC rumble must be rejected by voice-band filter
        repeat(12) { idx ->
            val rumble = sineFrame16k(50.0, 0.06, phaseOffset = idx * 320)
            val r = vad.processFrame(rumble)
            assertFalse("50 Hz rumble must not trigger speech (ratio=${r.voiceBandRatio})", r.isSpeech)
        }

        // High-frequency 6800 Hz static hiss must be rejected by ZCR + voice-band gate
        repeat(12) { idx ->
            val hiss = sineFrame16k(6_800.0, 0.06, phaseOffset = idx * 320)
            val r = vad.processFrame(hiss)
            assertFalse("6.8 kHz static hiss must not trigger speech (zcr=${r.zcr})", r.isSpeech)
        }

        // Real 650 Hz human-band voice triggers SPEECH_START -> SPEECH_ACTIVE with lively UI RMS
        var sawStart = false
        var maxUiRms = 0f
        repeat(15) { idx ->
            val voice = sineFrame16k(650.0, 0.22, phaseOffset = idx * 320)
            val r = vad.processFrame(voice)
            if (r.event == SolAcousticVad.VadEvent.SPEECH_START) sawStart = true
            if (r.normalizedRms > maxUiRms) maxUiRms = r.normalizedRms
        }
        assertTrue("Expected SPEECH_START on human-band voice", sawStart)
        assertTrue("Expected lively normalizedRms > 0.5, got $maxUiRms", maxUiRms > 0.5f)
        assertTrue(vad.inSpeech)

        // 440 ms trailing silence commits SPEECH_END cleanly
        var committed = false
        repeat(24) {
            val r = vad.processFrame(quiet)
            if (r.event == SolAcousticVad.VadEvent.SPEECH_END && r.endpointCommitted) committed = true
        }
        assertTrue("Expected SPEECH_END after 440ms hangover", committed)
        assertFalse(vad.inSpeech)

        // Full-duplex BARGE_IN trigger while assistantSpeaking = true
        var bargeTriggered = false
        repeat(5) { idx ->
            val loudVoice = sineFrame16k(700.0, 0.28, phaseOffset = idx * 320)
            val r = vad.processFrame(loudVoice, assistantSpeaking = true)
            if (r.event == SolAcousticVad.VadEvent.BARGE_IN && r.bargeInTriggered) bargeTriggered = true
        }
        assertTrue("Expected BARGE_IN trigger on strong voice while assistant speaking", bargeTriggered)
    }
}
