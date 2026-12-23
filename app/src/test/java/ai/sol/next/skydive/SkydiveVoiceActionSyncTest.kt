/*
 * Copyright (c) 2026 Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.skydive

import ai.sol.next.canvas.MobileScreen
import ai.sol.next.canvas.resolveRevealScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveVoiceActionSyncTest {

    @Test
    fun onlyTerminalDecisionsSpeakBeforeExecution() {
        assertTrue(SkydiveVoiceActionSync.shouldSpeakBeforeAction("done"))
        assertTrue(SkydiveVoiceActionSync.shouldSpeakBeforeAction("need_user"))
        assertFalse(SkydiveVoiceActionSync.shouldSpeakBeforeAction("open_app"))
        assertFalse(SkydiveVoiceActionSync.shouldSpeakBeforeAction("click"))
        assertFalse(SkydiveVoiceActionSync.shouldSpeakBeforeAction("type_text"))
        assertFalse(SkydiveVoiceActionSync.shouldSpeakBeforeAction("scroll"))
    }

    @Test
    fun failedActionsNeverSpeakOptimisticDecisionSay() {
        val openTaobao = SolUniversalSkydiveEngine.ActionInstruction(type = "open_app", text = "淘宝")
        val display0 = SkydiveVoiceActionSync.verifiedOutcomeSpeech(
            action = openTaobao,
            decisionSay = "好的，已打开淘宝",
            ok = false,
            diagnostic = "already_on_main_display",
        )
        assertNotNull(display0)
        assertTrue(display0!!.contains("主屏前台"))
        assertFalse(display0.contains("已打开"))

        val notInstalled = SkydiveVoiceActionSync.verifiedOutcomeSpeech(
            action = openTaobao,
            decisionSay = "好的，打开淘宝",
            ok = false,
            diagnostic = "app_not_installed",
        )
        assertEquals("手机里没有找到「淘宝」。", notInstalled)

        val unconfirmed = SkydiveVoiceActionSync.verifiedOutcomeSpeech(
            action = openTaobao,
            decisionSay = "已经为你打开淘宝了",
            ok = false,
            diagnostic = "no_ui_change (launch_unconfirmed)",
        )
        assertNotNull(unconfirmed)
        assertTrue(unconfirmed!!.contains("加载较慢"))
        assertFalse(unconfirmed.contains("已经为你打开"))

        val protectedTarget = SkydiveVoiceActionSync.verifiedOutcomeSpeech(
            action = SolUniversalSkydiveEngine.ActionInstruction(type = "click", x = 500, y = 800, hasCoords = true),
            decisionSay = "我帮你点了支付",
            ok = false,
            diagnostic = "protected_target",
        )
        assertNotNull(protectedTarget)
        assertTrue(protectedTarget!!.contains("手动确认"))
        assertFalse(protectedTarget.contains("点了支付"))
    }

    @Test
    fun retryableFailuresStaySilentWhileVerifiedSuccessSpeaksTruthfully() {
        val click = SolUniversalSkydiveEngine.ActionInstruction(type = "click", x = 300, y = 400, hasCoords = true)
        assertNull(
            SkydiveVoiceActionSync.verifiedOutcomeSpeech(
                action = click,
                decisionSay = "点开了",
                ok = false,
                diagnostic = "stale_screen (window changed)",
            ),
        )
        assertNull(
            SkydiveVoiceActionSync.verifiedOutcomeSpeech(
                action = click,
                decisionSay = "点开了",
                ok = false,
                diagnostic = "no_ui_change (tap)",
            ),
        )

        val openTaobao = SolUniversalSkydiveEngine.ActionInstruction(type = "open_app", text = "淘宝")
        assertEquals(
            "已打开淘宝",
            SkydiveVoiceActionSync.verifiedOutcomeSpeech(
                action = openTaobao,
                decisionSay = "",
                ok = true,
                diagnostic = "",
            ),
        )
        assertEquals(
            "淘宝首页已经打开了",
            SkydiveVoiceActionSync.verifiedOutcomeSpeech(
                action = openTaobao,
                decisionSay = "淘宝首页已经打开了",
                ok = true,
                diagnostic = "",
            ),
        )
    }

    @Test
    fun instantOpenAppReflexUsesInProgressPhrasingNotPrematureSuccess() {
        val reflex = SolUniversalSkydiveEngine.matchInstantReflex("打开淘宝") { "com.taobao.taobao" }
        assertNotNull(reflex)
        assertEquals("open_app", reflex!!.action.type)
        assertEquals("淘宝", reflex.action.text)
        assertEquals("正在打开淘宝", reflex.say)
    }

    @Test
    fun revealScreenWaitsForMatchingSlotAndNeverRepeatsHandledSeq() {
        val other = MobileScreen(displayId = 10, slotId = "slot-1", busy = false)
        val taobaoSlot = MobileScreen(displayId = 12, slotId = "slot-2", busy = true)

        // Event arrives before rememberMobileScreens emits slot-2 -> returns null without consuming seq
        assertNull(resolveRevealScreen(listOf(other), 3L to "slot-2", lastHandledSeq = 2L))

        // Next frame includes slot-2 -> immediately resolves & returns seq=3 + matched MobileScreen
        val resolved = resolveRevealScreen(listOf(other, taobaoSlot), 3L to "slot-2", lastHandledSeq = 2L)
        assertEquals(3L to taobaoSlot, resolved)

        // Once seq=3 is handled, user hiding the PiP will not be overridden until seq > 3
        assertNull(resolveRevealScreen(listOf(other, taobaoSlot), 3L to "slot-2", lastHandledSeq = 3L))
        assertEquals(4L to taobaoSlot, resolveRevealScreen(listOf(other, taobaoSlot), 4L to "slot-2", lastHandledSeq = 3L))
    }
}
