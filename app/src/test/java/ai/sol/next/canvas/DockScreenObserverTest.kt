// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SolMultiVirtualScreenPool.PoolSnapshot
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DockScreenObserverTest {
    private val slot = SlotView("v1", 1, "app", "private", "pkg", 12, "shell_vd", "running", false,
        "第 4/80 步 · body", previewEpoch = 5)
    private fun snapshot(s: SlotView) = PoolSnapshot(true, 1, listOf(s))

    @Test fun openingDisplaysCurrentSlotsAndFoldingReleasesSubscription() = runTest {
        val pool = MutableStateFlow(snapshot(slot))
        val changes = mutableListOf<List<DockScreen>>()
        val observer = DockScreenObserver()
        assertEquals(0, pool.subscriptionCount.value)
        val visible = observer.show(this, pool) { changes.add(it) }
        assertEquals(dockScreens(pool.value.slots), visible)
        repeat(5) { observer.show(this, pool) { fail("duplicate subscription") } }
        runCurrent()
        assertEquals(1, pool.subscriptionCount.value)
        pool.value = snapshot(slot.copy(logVersion = 10, frameVersion = 2))
        runCurrent()
        assertTrue(changes.isEmpty())
        pool.value = snapshot(slot.copy(isSecureProtected = true))
        runCurrent()
        assertEquals("系统保护", changes.single().single().status)
        observer.hide()
        observer.hide()
        runCurrent()
        assertEquals(0, pool.subscriptionCount.value)
        pool.value = snapshot(slot.copy(previewEpoch = 20))
        runCurrent()
        assertEquals(1, changes.size)
        val replacement = observer.show(this, pool) { changes.add(it) }
        assertFalse(visible.single().matches(pool.value.slots.single()))
        assertTrue(replacement.single().matches(pool.value.slots.single()))
        observer.hide()
        runCurrent()
        assertEquals(0, pool.subscriptionCount.value)
    }

    @Test fun onlyVisibleScreenControlsNeedScreenUpdates() {
        val panel = DockState(open = true)
        assertTrue(panel.showScreenPicker)
        assertTrue(panel.copy(grid = true).showScreenPicker)
        assertFalse(panel.copy(open = false).showScreenPicker)
        assertTrue(panel.copy(preparingVoice = true).showScreenPicker)
        assertFalse(panel.copy(confirm = true).showScreenPicker)
        assertFalse(panel.copy(control = true).showScreenPicker)
    }
}
