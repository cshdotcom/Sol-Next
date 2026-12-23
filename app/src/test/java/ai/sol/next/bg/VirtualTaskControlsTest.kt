// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SolMultiVirtualScreenPool.HandbackFrame
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.core.graph.LiveSteerBus
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class VirtualTaskControlsTest {
    private val ready = SlotView(
        id = "v1", index = 1, title = "屏幕", task = "检查草稿", appPkg = "",
        displayId = 8, backendMode = "shell_vd", status = "idle", humanTakeover = false,
        lastStep = "", previewEpoch = 3, controlEpoch = 7,
    )
    private val running = ready.copy(status = "running", taskActive = true)

    @Test fun handbackRequestsAFreshFrameOnlyForAnActiveManualTransition() {
        val manual = running.copy(status = "human_takeover", humanTakeover = true)
        assertTrue(HandbackFrame.eligible(manual, stillRunning = true))
        // A cancelled job may not yet have completed or published a terminal receipt.
        assertFalse(HandbackFrame.eligible(manual, stillRunning = false))
        assertFalse(HandbackFrame.eligible(manual.copy(taskActive = false), true))
        assertFalse(HandbackFrame.eligible(running, true))
        assertFalse(HandbackFrame.eligible(manual.copy(humanTakeover = false), true))
        assertFalse(HandbackFrame.eligible(manual.copy(status = "done"), true))
    }

    @Test fun handbackSkipsUnavailableAndBlockedScreensAndRejectsReassignedTargets() {
        val manual = running.copy(status = "human_takeover", humanTakeover = true)
        assertFalse(HandbackFrame.eligible(manual.copy(isSecureProtected = true), true))
        assertFalse(HandbackFrame.eligible(manual.copy(waitingForConfirmation = true), true))
        assertFalse(HandbackFrame.eligible(manual.copy(displayId = 0), true))
        assertFalse(HandbackFrame.eligible(manual.copy(backendMode = "worker_screen"), true))
        assertFalse(manual.copy(displayId = 21).matchesTarget(manual))
        assertFalse(manual.copy(controlEpoch = 8).matchesTarget(manual))
        assertFalse(manual.copy(previewEpoch = 4).matchesTarget(manual))
    }

    @Test fun localFeedAndSearchRejectCorrectionsWithoutAbortingTheirOriginalJobs() {
        for (goal in listOf("打开抖音刷三个视频，每个视频刷三秒钟", "打开地图搜索车站")) {
            val bus = LiveSteerBus(goal)
            val input = MobileSlotGuidance(bus)
            val local = running.copy(task = goal, acceptsGuidance = input.accepting)
            assertNotNull(local.mobileGuidanceRejection("只看前两个"))
            assertFalse(input.offer("只看前两个"))
            assertFalse(bus.hasPending())
            assertEquals(0, bus.totalCount())
            assertTrue(local.canStopTask(local))
            val stopped = local.copy(taskActive = false, status = "cancelled")
            assertTrue(stopped.canReceiveTask(stopped))
        }
    }

    @Test fun onlyAnActiveConsumerCanReceiveAnUntruncatedCorrection() {
        val bus = LiveSteerBus("核对结果")
        val input = MobileSlotGuidance(bus)
        input.setConsumer(true)
        val unchanged = "新".repeat(MOBILE_GUIDANCE_LIMIT)
        assertNull(running.mobileGuidanceRejection(unchanged))
        assertTrue(input.offer(unchanged))
        assertEquals(unchanged, bus.consumePending()!!.newlyConsumed.single().text)
        for (invalid in listOf(" ", unchanged + "字")) {
            assertNotNull(running.mobileGuidanceRejection(invalid))
            assertFalse(input.offer(invalid))
        }
        input.setConsumer(false)
        assertFalse(input.offer("已经结束时的补充"))
        assertFalse(bus.hasPending())
        assertNotNull(running.copy(humanTakeover = true).mobileGuidanceRejection("等待人工"))
        assertNotNull(running.copy(waitingForConfirmation = true).mobileGuidanceRejection("继续"))
        assertNotNull(running.copy(isSecureProtected = true).mobileGuidanceRejection("继续"))
        assertNotNull(running.copy(displayId = 0).mobileGuidanceRejection("继续"))
        assertNotNull(running.copy(backendMode = "other").mobileGuidanceRejection("继续"))
        assertNotNull(running.copy(taskActive = false).mobileGuidanceRejection("已完成"))
    }

    @Test fun standbyPrefixDoesNotConsumeInstructionsAndIdleFailureCanBeQuoted() {
        assertTrue(isStandbyInstruction("独立虚拟屏 #4 待命"))
        assertTrue(isStandbyInstruction("独立虚拟屏待命"))
        assertTrue(isStandbyInstruction("虚拟屏 #2 待命"))
        assertFalse(isStandbyInstruction("独立虚拟屏打开计算器"))
        assertFalse(isStandbyInstruction("虚拟屏 #2 待命后查一下日期"))
        assertFalse(ready.hasTaskResult())
        assertTrue(ready.copy(resultSummary = "连接已断开").hasTaskResult())
        assertFalse(running.copy(resultSummary = "上一条结果").hasTaskResult())
    }

    @Test fun progressDoesNotChangeTargetButRedispatchAndDisplayReplacementDo() {
        assertTrue(running.copy(frameVersion = 99, lastStep = "读取中").canStopTask(running))
        assertFalse(running.copy(id = "v2").canStopTask(running))
        assertFalse(running.copy(displayId = 12).canStopTask(running))
        assertFalse(running.copy(previewEpoch = 4).canStopTask(running))
        assertFalse(running.copy(controlEpoch = 8).canStopTask(running))
        val complete = running.copy(status = "done", taskActive = false, resultSummary = "完成")
        assertFalse(complete.canStopTask(running))
        assertFalse(complete.canStopTask(complete))
        assertTrue(complete.canReceiveTask(complete))
    }

    @Test fun newTaskCannotReplaceBusyManualOrDisconnectedScreen() {
        assertTrue(ready.canReceiveTask(ready))
        assertFalse(ready.copy(isSecureProtected = true).canReceiveTask(ready))
        assertFalse(ready.copy(waitingForConfirmation = true).canReceiveTask(ready))
        assertFalse(ready.blocksAutomaticDispatch())
        assertTrue(ready.copy(waitingForConfirmation = true).blocksAutomaticDispatch())
        assertTrue(ready.copy(status = "running", taskActive = false).blocksAutomaticDispatch())
        assertTrue(ready.copy(status = "paused").blocksAutomaticDispatch())
        assertFalse(ready.copy(controlEpoch = 9).canReceiveTask(ready))
        assertFalse(running.canReceiveTask(ready))
        assertFalse(running.canReceiveTask(running))
        val disconnected = ready.copy(displayId = -1, backendMode = "worker_screen")
        assertFalse(disconnected.canReceiveTask(disconnected))
        val manual = ready.copy(status = "human_takeover", humanTakeover = true)
        assertFalse(manual.canReceiveTask(manual))
        assertFalse(manual.canStopTask(manual))
        val paused = manual.copy(taskActive = true)
        assertTrue(paused.canStopTask(paused))
        assertFalse(manual.canStopTask(paused))
        assertFalse(manual.copy(controlEpoch = 10).matchesTarget(manual))
    }

    @Test fun queuedTextRequiresTheActualInjectionReceipt() = runBlocking {
        var calls = 0
        for (success in listOf(false, true)) {
            lateinit var execute: suspend () -> Unit
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                awaitSlotInput({ run, _ -> execute = run; true }) { calls++; success }
            }
            assertFalse(pending.isCompleted)
            execute()
            execute()
            assertEquals(success, pending.await())
        }
        assertEquals(2, calls)
    }

    @Test fun closedQueueDroppedItemAndCancelledCallerNeverSendOrClearADraft() = runBlocking {
        var calls = 0
        assertFalse(awaitSlotInput({ _, _ -> false }) { calls++; true })
        assertFalse(awaitSlotInput({ _, drop -> drop(); true }) { calls++; true })
        lateinit var execute: suspend () -> Unit
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            awaitSlotInput({ run, _ -> execute = run; true }) { calls++; true }
        }
        pending.cancelAndJoin()
        execute()
        assertEquals(0, calls)
    }
}
