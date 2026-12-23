// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import org.junit.Assert.*
import org.junit.Test

class AutomaticDispatchGateTest {
    private val busy = SlotView(
        "v1", 1, "虚拟屏 1", "运行中", "正在处理用户任务", 2,
        "shell_vd", "running", false, "", taskActive = true,
    )
    private val idle = SlotView(
        "v2", 2, "虚拟屏 2", "待命", "", 3,
        "shell_vd", "idle", false, "",
    )

    @Test fun cliParallelDispatchMayUseAnotherSlotWhileScheduledReadYieldsToBusyPeer() {
        val cli = SlotRequestContext(
            owner = "user@12", selected = "low", fallback = "low",
            automatic = true, allowParallel = true,
        )
        val scheduled = SlotRequestContext(
            owner = "user@12", selected = "none", fallback = "none",
            scheduledPackage = "com.example.reader",
        )

        assertFalse(shouldBlockAutomaticDispatch(cli, sequenceOf(busy)))
        assertTrue(shouldBlockAutomaticDispatch(scheduled, sequenceOf(busy)))
        assertFalse(shouldBlockAutomaticDispatch(scheduled, emptySequence()))
    }

    @Test fun targetScreenMustRemainIdleAndMatchTheClaimSnapshot() {
        assertTrue(idle.canReceiveTask(idle))
        assertFalse(busy.canReceiveTask(busy))

        val changedWhileWaiting = idle.copy(status = "running", taskActive = true, controlEpoch = idle.controlEpoch + 1)
        assertFalse(changedWhileWaiting.canReceiveTask(idle))
    }

    @Test fun missingParallelPermissionKeepsAutomaticDispatchSerial() {
        val request = SlotRequestContext(
            owner = "user@12", selected = "low", fallback = "low", automatic = true,
        )
        assertFalse(request.allowParallel)
        assertTrue(shouldBlockAutomaticDispatch(request, sequenceOf(busy)))
    }
}
