// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.*
import org.junit.Test

class MobilePlaybackGuardTest {
    private val guard = MobilePlaybackGuard()
    private val reply = "已经打开购物车，如果你需要，可以说结束语音。"

    @Test fun hearingTheSpeakerDoesNotStopOrEndTheSession() {
        val token = guard.start(reply, 0)
        val onset = guard.capture(1, 40)
        assertTrue(guard.playing)
        for (text in listOf("已经打开", "已经打开购物车如果需要", "结束语音", "")) {
            assertTrue(guard.ignore(text, true, onset, 60))
            assertTrue(guard.ignore(text, false, onset, 90))
        }
        assertTrue(guard.playing)
        assertTrue(guard.complete(token, 100))
        assertTrue(guard.ignore("打开购物车", false, onset, 18_000))
        assertFalse(guard.ignore("打开购物车", false, guard.capture(1, 18_000), 18_010))
    }

    @Test fun userCanStillInterruptWithDifferentSpeechAndShortFinals() {
        guard.start(reply, 0)
        val onset = guard.capture(4, 5)
        assertTrue(guard.ignore("等", true, onset, 6))
        assertFalse(guard.ignore("等一下", true, onset, 9))
        assertFalse(guard.ignore("停", false, onset, 11))
        assertFalse(guard.ignore("不要发消息", false, onset, 12))
        assertTrue(guard.interrupt(20))
        assertFalse(guard.playing)
        assertTrue(guard.ignore("结束语音", false, null, 4019))
        assertFalse(guard.ignore("结束语音", false, null, 4020))
        assertFalse(guard.ignore("问", true, null, 4020))
    }

    @Test fun replacingPlaybackRejectsTheReadersOldCallbacksAndTail() {
        val old = guard.start(reply, 100)
        assertTrue(guard.interrupt(300))
        assertFalse(guard.complete(old, 300))
        val next = guard.start("现在开始第二段朗读", 301)
        assertFalse(guard.complete(old, 302))
        assertTrue(guard.playing)
        val onset = guard.capture(17, 303)
        assertTrue(guard.ignore("结束语音", false, onset, 304))
        assertTrue(guard.ignore("现在开始", true, onset, 305))
        assertTrue(guard.complete(next, 340))
        assertTrue(guard.ignore("第二段", false, null, 3339))
        assertFalse(guard.ignore("第二段", false, null, 3340))
        assertFalse(guard.complete(next, 3500))
    }

    @Test fun delayedFinalStaysWithItsOwnMicrophoneTurn() {
        val turns = MobileChatUtterances()
        val old = guard.start(reply, 0)
        turns.started(turns.generation, guard.capture(turns.generation, 10))
        turns.ended()
        guard.complete(old, 100)
        turns.finishTurn()
        turns.started(turns.generation, guard.capture(turns.generation, 5000))
        turns.ended()
        assertTrue(guard.ignore("打开购物车", false, turns.firstCapture(), 5010))
        assertFalse(guard.ignore("打开购物车", false, turns.latestCapture(), 5010))
        assertFalse(turns.current(turns.completed()))
        assertFalse(guard.ignore("打开购物车", false, turns.firstCapture(), 5020))
        assertTrue(turns.current(turns.completed()))
        assertNull(turns.firstCapture())
    }

    @Test fun aNewNegationChangesAnOtherwiseMatchingRequest() {
        assertFalse(MobileVoiceRules.echo("不要打开购物车", "打开购物车"))
        assertFalse(MobileVoiceRules.echo("别打开购物车", "已经打开购物车"))
        assertFalse(MobileVoiceRules.echo("Don't send the draft", "Send the draft"))
        assertTrue(MobileVoiceRules.echo("不要打开购物车", "你的指令是，不要打开购物车。"))
        assertTrue(MobileVoiceRules.echo("停止朗读", "您可以说，停止朗读"))
    }

    @Test fun playbackStartingDuringAnOpenMicTurnIsAlsoChecked() {
        val onset = guard.capture(null, 0)
        guard.start(reply, 10)
        assertTrue(guard.ignore("购物车", false, onset, 21))
        assertFalse(guard.ignore("换一家店", false, onset, 22))
    }
}
