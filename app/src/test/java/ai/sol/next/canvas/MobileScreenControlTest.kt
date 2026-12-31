// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SolMultiVirtualScreenPool.PoolSnapshot
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.superapp.exclusiveInputReceipt
import org.junit.Assert.*
import org.junit.Test

class MobileScreenControlTest {
    private val slot = SlotView("v1", 1, "虚拟屏 1", "待命", "", 12, "shell_vd", "idle", false, "")

    @Test fun hiddenRunningPausedOrReconnectingScreensCannotBePreempted() {
        val idle = PoolSnapshot(false, 0, listOf(slot))
        assertFalse(idle.blocksPhoneControl())
        assertTrue(idle.copy(activeCount = 1).blocksPhoneControl())
        for (busy in listOf(
            slot.copy(status = "running"), slot.copy(humanTakeover = true),
            slot.copy(taskActive = true, displayId = -1, backendMode = "worker_screen"),
        )) assertTrue(idle.copy(slots = listOf(slot, busy)).blocksPhoneControl())
    }

    @Test fun steeringPreservesTheSnapshotThatWasUsedByAPendingPlan() {
        val first = MobileScreenDirections()
        val plan = first.snapshot()
        assertFalse(first.append("  "))
        assertSame(plan, first.snapshot())
        assertTrue(first.append("  先看详情  "))
        val corrected = first.snapshot()
        assertTrue(first.append("不要提交"))
        assertTrue(plan.isEmpty())
        assertEquals(listOf("先看详情"), corrected)
        assertEquals(listOf("先看详情", "不要提交"), first.snapshot())
        assertTrue(MobileScreenDirections().snapshot().isEmpty())
    }

    @Test fun oversizedSteersAreRejectedWithoutEvictingPriorConstraints() {
        val directions = MobileScreenDirections()
        assertTrue(directions.append("不要支付"))
        val snapshot = directions.snapshot()
        assertFalse(directions.append("a".repeat(12_000)))
        assertSame(snapshot, directions.snapshot())
        repeat(63) { assertTrue(directions.append("继续查找")) }
        assertFalse(directions.append("新指令"))
        assertEquals("不要支付", directions.snapshot().first())
    }

    @Test fun anEmptyReportOrCancellationNeverCountsAsSuccessfulExecution() {
        assertEquals("实际结果", mobileControlResult("done", " 实际结果 "))
        assertTrue(mobileControlResult("done", null).contains("未收到"))
        assertTrue(mobileControlResult("incomplete", "等待").contains("尚未完成"))
        assertTrue(mobileControlResult("cancelled", "已完成").contains("已停止"))
        assertFalse(mobileControlResult("cancelled", "已完成").contains("已完成"))
    }

    @Test fun findingAnEditorIsNotSuccessfulInput() {
        assertFalse(exclusiveInputReceipt(false, false).first)
        assertFalse(exclusiveInputReceipt(false, true).first)
        assertFalse(exclusiveInputReceipt(true, false).first)
        assertTrue(exclusiveInputReceipt(true, true).first)
    }
}

class MobilePhysicalLeaseTest {
    @Test fun idleDisplayAllocationIsNotAnInputLease() {
        assertFalse(phoneControlBusy(false, false, false, false))
        for (busy in 1..15) {
            assertTrue(phoneControlBusy(busy and 1 != 0, busy and 2 != 0, busy and 4 != 0, busy and 8 != 0))
        }
    }

    @Test fun neverShareAnExpandedPrivatePanelButAllowTheCommittedFoldedIcon() {
        val panel = DockState(open = true)
        assertFalse(panel.protectPanel(false))
        assertTrue(panel.protectPanel(true))
        for (s in listOf(panel.copy(answer = "private"), panel.copy(sharing = true),
            panel.copy(confirm = true), panel.copy(control = true), panel.copy(listening = true),
            panel.copy(rawStatus = true), panel.copy(preparingVoice = true))) {
            assertTrue(s.protectPanel(false))
            assertFalse(s.copy(open = false).protectPanel(true))
        }
    }
}
