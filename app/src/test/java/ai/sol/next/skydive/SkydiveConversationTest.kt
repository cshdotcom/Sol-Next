// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.voice.SolAsrHotwordCorrector
import ai.sol.next.voice.SolVoiceTts
import org.junit.Assert.*
import org.junit.Test

class SkydiveConversationTest {
    @Test fun everyCumulativeSplitIncludingUnicodeEscapesIsLosslessAndIdempotent() {
        val raw = """<think>{"say":"不要播放。"}</think>{"ink":{"say":"跳过。"},"say":" 好的\uff0c这就打开！\uD83D\uDE80 看到\"结果\"了吗？剩下的内容 ","action":{"type":"done"}}"""
        val full = SolUniversalSkydiveEngine.parseDecision(raw)!!.say
        assertEquals("好的，这就打开！🚀 看到\"结果\"了吗？剩下的内容", full)
        for (step in 1..raw.length) {
            val cursor = SolUniversalSkydiveEngine.StreamingSay()
            val out = mutableListOf<String>()
            for (end in 0..raw.length step step) {
                repeat(2) { cursor.push(raw.take(end), out::add) }
            }
            cursor.push(raw, out::add)
            assertEquals(listOf("好的，", "这就打开！", "🚀 看到\"结果\"了吗？"), out)
            repeat(2) { cursor.finish(full, out::add) }
            assertEquals(full, out.joinToString(""))
            assertEquals(full.length, cursor.emittedChars)
        }
    }

    @Test fun naturalBreakAndFinalOnlyTailWithoutClosingJson() {
        val stream = SolUniversalSkydiveEngine.StreamingSay()
        val prefix = "一二三四五六七八九十一二三四"
        val out = mutableListOf<String>()
        stream.push("{\"say\":\"$prefix", out::add)
        assertEquals(listOf(prefix), out)
        stream.push("{\"say\":\"$prefix，后半句；末尾", out::add)
        stream.finish("$prefix，后半句；末尾内容", out::add)
        assertEquals("$prefix，后半句；末尾内容", out.joinToString(""))
        assertEquals("末尾内容", out.last())
    }

    @Test fun shortFinalAndEmbeddedMarkupAreNotSpokenTwice() {
        val out = mutableListOf<String>()
        val cursor = SolUniversalSkydiveEngine.StreamingSay()
        cursor.push("""{"say":"好""", out::add)
        assertTrue(out.isEmpty())
        cursor.finish("好", out::add)
        cursor.finish("好", out::add)
        assertEquals(listOf("好"), out)
        val clean = SolVoiceTts.sanitize("**找到了** https://example.org/a " + "\u0060secret\u0060" + " {\"action\":\"bad\"}。")
        assertTrue(clean.contains("找到了"))
        assertFalse(clean.contains("https") || clean.contains("secret") || clean.contains("action") || clean.contains('*'))
    }

    @Test fun routeAndNoiseControlInterruptionAndEchoTails() {
        with(SkydiveVoiceRecoveryPolicy) {
            assertEquals(2, bargeInRequiredFrames(true, false))
            assertEquals(3, bargeInRequiredFrames(false, true))
            assertEquals(4, bargeInRequiredFrames(false, false))
            assertTrue(shouldBargeIn(620, 280.0, 80.0, true, false))
            assertFalse(shouldBargeIn(620, 280.0, 80.0, false, true))
            assertTrue(shouldBargeIn(1550, 620.0, 100.0, false, true))
            assertFalse(shouldBargeIn(1550, 620.0, 450.0, false, true))
            assertTrue(shouldBargeIn(3700, 1550.0, 90.0, false, false))
            assertFalse(shouldBargeIn(31500, 150.0, 90.0, false, false))
            assertEquals(0L, postTtsMicGateMs(true, false))
            assertEquals(220L, postTtsMicGateMs(false, true))
            assertEquals(420L, postTtsMicGateMs(false, false))
            assertEquals(0L, postTtsEchoFilterMs(true))
            assertEquals(1800L, postTtsEchoFilterMs(false))
        }
    }

    @Test fun atomicCommandsAndAppLaunchNeverWaitForTheContinuationTimer() {
        val stitch = SkydiveUtteranceStitcher()
        assertEquals(340, SkydiveUtteranceStitcher.SILENCE_MS)
        for (command in listOf("打开抖音", "打开抖音。", "返回", "你好", "下一条", "搜索耳机")) {
            assertEquals(command, stitch.accept(command, 0L))
            assertTrue(stitch.pending.isEmpty())
        }
    }

    @Test fun danglingTailsPreserveSpeechInFlightAndDeduplicateAsrOverlap() {
        val stitch = SkydiveUtteranceStitcher()
        for (partial in listOf("帮我", "搜一下", "给张三发", "打开抖音然后")) {
            assertNull(stitch.accept(partial + "。", 100L))
            assertNull(stitch.expire(1049L, false))
            assertNull(stitch.expire(1100L, true))
            assertEquals(partial, stitch.expire(1150L, false))
            assertNull(stitch.expire(1151L, false))
        }
        assertNull(stitch.accept("打开抖音然后", 2000L))
        assertEquals("打开抖音然后搜索猫咪", stitch.accept("然后搜索猫咪", 2390L))
        assertNull(stitch.accept("给张三发", 3000L))
        assertEquals("给张三发明天下午见", stitch.accept("明天下午见", 3510L))
    }

    @Test fun homophonesAndEnglishNamesAreCanonicalInAppCommands() {
        val aliases = mapOf("斗音" to "抖音", "逃宝" to "淘宝", "小红树" to "小红书", "威信" to "微信",
            "支付保" to "支付宝", "每团" to "美团", "拼多朵" to "拼多多", "京冬" to "京东", "高得地图" to "高德地图",
            "比利比利" to "哔哩哔哩", "协程" to "携程", "嘀嘀" to "滴滴", "code x go" to "Codex Go", "sky dive" to "Skydive",
            "WeChat" to "微信", "TAOBAO" to "淘宝")
        for ((alias, app) in aliases) assertEquals(app, SolAsrHotwordCorrector.correct("打开$alias").removePrefix("打开").trim())
        assertEquals("树立威信", SolAsrHotwordCorrector.correct("树立威信"))
        assertEquals("Kotlin 协程", SolAsrHotwordCorrector.correct("Kotlin 协程"))
    }

    @Test fun exactVoiceControlsAreLocalAndClamped() {
        val commands = mapOf("在吗" to "GREET", "你在吗？" to "GREET", "你好" to "GREET", "再说一遍" to "REPEAT",
            "刚才说什么" to "REPEAT", "Repeat that!" to "REPEAT", "大声点" to "LOUDER", "小声点" to "QUIETER",
            "说快点" to "FASTER", "说慢点" to "SLOWER", "开外放" to "SPEAKER", "切扬声器" to "SPEAKER", "切听筒" to "EARPIECE")
        for ((voice, intent) in commands) assertEquals(intent, SkydiveVoiceReflex.match(voice)?.name)
        assertNull(SkydiveVoiceReflex.match("你好，帮我付款"))
        assertNull(SkydiveVoiceReflex.match("说快点然后删除"))
        assertEquals(1.45f, SkydiveVoiceReflex.FASTER.nextRate(1.44f), 0f)
        assertEquals(0.85f, SkydiveVoiceReflex.SLOWER.nextRate(0.88f), 0f)
        val inputs = commands.keys.toList()
        val iterations = 20_000
        var count = 0
        val start = System.nanoTime()
        repeat(iterations) { if (SkydiveVoiceReflex.match(inputs[it % inputs.size]) != null) count++ }
        val ns = (System.nanoTime() - start) / iterations
        assertEquals(iterations, count)
        println("jvm-voice-reflex meanNs=$ns matches=$count")
        assertTrue(ns < 25_000_000)
    }
}
