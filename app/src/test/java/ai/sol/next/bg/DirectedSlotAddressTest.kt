// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotAddress
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import org.junit.Assert.*
import org.junit.Test

class DirectedSlotAddressTest {
    private val one = SlotView("v1", 1, "screen", "task", "", 2, "shell_vd", "idle", false, "")
    private val two = one.copy(id = "v2", index = 2, displayId = 11)
    private val reordered = listOf(two, one)

    @Test fun displayNumberDoesNotHijackTheVisibleSlotLabel() {
        for (text in listOf("虚拟屏2返回", "在2号屏点返回", "关闭虚拟屏2", "screen #2 back")) {
            val command = requireNotNull(SolMultiVirtualScreenPool.parseDirectedSlotRequestStatic(text))
            assertEquals(two, DirectedSlotAddress.resolve(reordered, command.screenNumber, command.address, 2))
        }
        for (text in listOf("display #2 back", "Android Display #2 back", "屏ID #2 返回")) {
            val command = requireNotNull(SolMultiVirtualScreenPool.parseDirectedSlotRequestStatic(text))
            assertEquals(one, DirectedSlotAddress.resolve(reordered, command.screenNumber, command.address, 2))
        }
    }

    @Test fun closedSlotDoesNotFallBackToGridPositionOrRecycledNumber() {
        assertNull(DirectedSlotAddress.resolve(listOf(two), 1, SlotAddress.LEGACY_NUMBER, 2))
        assertNull(DirectedSlotAddress.resolve(listOf(one), 2, SlotAddress.LEGACY_NUMBER, 2))
        assertNull(DirectedSlotAddress.resolve(reordered, 11, SlotAddress.LEGACY_NUMBER, 11))
        assertEquals(two, DirectedSlotAddress.resolve(reordered, 11, SlotAddress.LEGACY_NUMBER, 2))
        assertNull(DirectedSlotAddress.resolve(reordered, 0, SlotAddress.DISPLAY, 2))
    }

    @Test fun legacyDisplayAliasDoesNotApplyToAnExplicitSlotNumber() {
        val ui = requireNotNull(SolMultiVirtualScreenPool.parseDirectedSlotRequestStatic("关闭虚拟屏11"))
        val old = requireNotNull(SolMultiVirtualScreenPool.parseDirectedSlotRequestStatic("接管11号屏"))
        assertNull(DirectedSlotAddress.resolve(reordered, ui.screenNumber, ui.address, 2))
        assertEquals(two, DirectedSlotAddress.resolve(reordered, old.screenNumber, old.address, 2))
        assertNull(DirectedSlotAddress.resolve(reordered + one.copy(displayId = 11), 11, SlotAddress.DISPLAY, 2))
    }

    @Test fun dispatchMustNotReplaceAWorkerEvenWhenTheDisplayLooksIdentical() {
        assertTrue(DirectedSlotAddress.canStart(one.copy(frameVersion = 93), one))
        assertFalse(DirectedSlotAddress.canStart(one.copy(controlEpoch = 2), one))
        assertFalse(DirectedSlotAddress.canStart(one.copy(previewEpoch = 1), one))
        assertFalse(DirectedSlotAddress.canStart(one.copy(taskActive = true), one))
        assertFalse(DirectedSlotAddress.canStart(one.copy(waitingForConfirmation = true), one))
        assertFalse(DirectedSlotAddress.canStart(one.copy(appPkg = "other"), one))
    }

    @Test fun creationHonorsMonotonicNumbersAndRemainingCapacity() {
        assertEquals(listOf(1, 2, 3), DirectedSlotAddress.creation(0, 0, 3).toList())
        assertTrue(DirectedSlotAddress.creation(3, 1, 2).isEmpty())
        assertTrue(DirectedSlotAddress.creation(4, 3, 6).isEmpty())
        assertEquals(listOf(5), DirectedSlotAddress.creation(4, 3, 5).toList())
    }
}
