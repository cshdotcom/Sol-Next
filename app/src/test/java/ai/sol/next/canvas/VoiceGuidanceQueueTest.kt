// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import org.junit.Assert.*
import org.junit.Test

class VoiceGuidanceQueueTest {
    private val slot = SlotView("a", 1, "A", "read", "field", 15, "shell_vd", "running", false, "",
        previewEpoch = 3, controlEpoch = 5, taskActive = true, contentReady = true)

    @Test fun aBareReferenceIsReadOnlyAndControlWordsMustBeStandalone() {
        for (raw in listOf("这个", "看看这个。", "这是啥？", "这个是什么", "What’s this?", "look at this")) {
            assertEquals(raw, MobileUtterance.LOOK, MobileVoiceRules.parse(raw))
        }
        assertEquals(MobileUtterance.PAUSE, MobileVoiceRules.parse("先停一下。"))
        assertEquals(MobileUtterance.STOP, MobileVoiceRules.parse("快停下！"))
        assertEquals(MobileUtterance.STEER, MobileVoiceRules.parse("这个只看最近三天"))
        assertEquals(MobileUtterance.REJECT, MobileVoiceRules.parse("这个发给老板"))
        assertEquals(MobileUtterance.REJECT, MobileVoiceRules.parse("看看第二屏这个"))
        assertNotEquals(MobileUtterance.STOP, MobileVoiceRules.parse("不要立刻停止"))
        assertEquals(MobileUtterance.REJECT, MobileVoiceRules.parse("上一句改成，确认"))
        assertEquals(MobileUtterance.STOP, MobileVoiceRules.parse("上一句改为停止任务"))
        assertEquals(MobileUtterance.STEER, MobileVoiceRules.parse("上一句改为只找上周"))
    }

    @Test fun guidancePreservesOrderWhileProgressAndFramesContinue() {
        val q = VoiceGuidanceQueue()
        assertTrue(q.offer(slot, "k", "只找上周", 10))
        assertTrue(q.offer(slot, "k", "只找上周", 15))
        val progress = slot.copy(frameVersion = 100, lastStep = "filtering")
        assertTrue(q.offer(progress, "k", "按时间排序", 20))
        assertEquals("只找上周", q.poll(progress, "k", 30)?.text)
        assertEquals("按时间排序", q.poll(progress, "k", 32)?.text)
        assertFalse(q.hasNotes())
    }

    @Test fun anExplicitCorrectionReplacesOnlyTheMostRecentUnsentNote() {
        val q = VoiceGuidanceQueue()
        assertTrue(q.offer(slot, "k", "按时间排序", 0))
        assertTrue(q.offer(slot, "k", "只找上周", 1))
        assertTrue(q.offer(slot, "k", "上一句改成只找本周", 2))
        assertEquals("按时间排序", q.poll(slot, "k", 3)?.text)
        assertEquals("上一句改成只找本周", q.poll(slot, "k", 4)?.text)
        assertFalse(q.hasNotes())
    }

    @Test fun pauseCancelsBacklogAndStopDominatesFurtherPauseAndGuidance() {
        val q = VoiceGuidanceQueue()
        repeat(8) { assertTrue(q.offer(slot, "k", "补充$it", 0)) }
        assertFalse(q.offer(slot, "k", "不能静默覆盖旧指令", 0))
        q.interrupt(MobileUtterance.PAUSE)
        assertFalse(q.hasNotes())
        assertEquals(MobileUtterance.PAUSE, q.priority)
        q.interrupt(MobileUtterance.STOP)
        q.interrupt(MobileUtterance.PAUSE)
        assertEquals(MobileUtterance.STOP, q.priority)
        assertFalse(q.offer(slot, "k", "继续找", 1))
        q.clear()
        assertNull(q.priority)
        assertNull(q.poll(slot, "k", 2))
    }

    @Test fun retiredWorkerExpiredOrUnsupportedNotesCannotReplayAfterRecovery() {
        for (changed in listOf(slot.copy(controlEpoch = 6), slot.copy(previewEpoch = 4),
            slot.copy(id = "b"), slot.copy(task = "other"), slot.copy(displayId = 16),
            slot.copy(humanTakeover = true), slot.copy(isSecureProtected = true),
            slot.copy(waitingForConfirmation = true), slot.copy(acceptsGuidance = false),
            slot.copy(taskActive = false))) {
            val q = VoiceGuidanceQueue()
            assertTrue(q.offer(slot, "k", "第一条", 1))
            assertTrue(q.offer(slot, "k", "第二条", 2))
            assertNull(q.poll(changed, "k", 3))
            assertNull(q.poll(slot, "k", 4))
        }
        val q = VoiceGuidanceQueue()
        assertFalse(q.offer(slot.copy(acceptsGuidance = false), "k", "第一条", 0))
        assertTrue(q.offer(slot, "k", "第一条", 0))
        assertFalse(q.offer(slot, "k2", "第二条", 0))
        assertNull(q.poll(slot, "k2", 1))
        assertTrue(q.offer(slot, "k", "第三条", 10))
        assertNull(q.poll(slot, "k", 5011))
    }

    @Test fun theSameWorkerDoesNotProveTheSameView() {
        assertTrue(MobileVoiceRules.sameView(slot.copy(frameVersion = 20), slot))
        for (changed in listOf(slot.copy(appPkg = "different"), slot.copy(controlEpoch = 6),
            slot.copy(contentReady = false), slot.copy(waitingForConfirmation = true),
            slot.copy(isSecureProtected = true), slot.copy(humanTakeover = true))) {
            assertFalse(MobileVoiceRules.sameView(changed, slot))
        }
        val uploaded = MobileFrameDelta().apply { sent(IntArray(48 * 76)) }
        val next = IntArray(48 * 76).apply { fill(255, 25, 30) }
        assertTrue(uploaded.changed(next))
        val later = MobileFrameDelta().apply { sent(next) }
        assertFalse(later.changed(next))
        assertTrue(uploaded.changed(next))
    }
}
