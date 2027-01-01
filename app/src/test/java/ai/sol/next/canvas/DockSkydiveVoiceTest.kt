// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.skydive.CodexVoiceHandoffs
import org.junit.Assert.*
import org.junit.Test

class DockSkydiveVoiceTest {
    private val slot = SlotView(
        id = "v1", index = 1, title = "A", task = "unchanged", appPkg = "app",
        displayId = 4, backendMode = "shell_vd", status = "running", humanTakeover = false,
        lastStep = "started", previewEpoch = 5, controlEpoch = 9, taskActive = true,
    )
    private val selected = DockScreen("v1", 4, 5, 1, "running", revision = 9, active = true)

    @Test fun onlyAnExactDisplayAndWorkerCanReceiveASpokenTurn() {
        assertTrue(selected.acceptsVoice(slot.copy(frameVersion = 79, lastStep = "progress")))
        for (changed in listOf(
            slot.copy(id = "v2"), slot.copy(displayId = 0), slot.copy(displayId = 5),
            slot.copy(previewEpoch = 6), slot.copy(controlEpoch = 10),
            slot.copy(backendMode = "worker_screen"), slot.copy(status = "done"),
            slot.copy(humanTakeover = true), slot.copy(waitingForConfirmation = true),
            slot.copy(isSecureProtected = true), slot.copy(taskActive = false),
        )) assertFalse(selected.acceptsVoice(changed))
        assertFalse(selected.copy(waiting = true).acceptsVoice(slot))
        assertFalse(selected.copy(shielded = true).acceptsVoice(slot))
        assertFalse(selected.copy(manual = true).acceptsVoice(slot))
    }

    @Test fun idleTargetNeverBecomesWorkerGuidanceOrMainDisplay() {
        val target = selected.copy(active = false)
        val idle = slot.copy(taskActive = false, status = "idle")
        assertTrue(target.acceptsVoice(idle))
        assertTrue(target.acceptsVoice(idle.copy(status = "done")))
        assertFalse(target.acceptsVoice(slot))
        assertFalse(selected.acceptsVoice(idle))
        assertFalse(target.acceptsVoice(idle.copy(status = "running")))
        assertFalse(target.copy(display = 0).acceptsVoice(idle.copy(displayId = 0)))
    }

    @Test fun handoffIsBoundToOneLoginAndConversationEvenAfterRoundTripNavigation() {
        val q = CodexVoiceHandoffs
        try {
            q.setPath(null, "")
            val detached = checkNotNull(q.destination("account@1"))
            assertFalse(q.enqueueAt(detached, "no renderer"))
            q.setPath("account@1", "/thread/first")
            val target = checkNotNull(q.destination("account@1"))
            q.setPath("account@1", "/thread/first")
            assertTrue(q.enqueueAt(target, "first turn"))
            assertEquals("/thread/first", q.pending.value.single().path)
            q.setPath("account@1", "/thread/other")
            assertFalse(q.enqueueAt(target, "late"))
            q.setPath("account@1", "/thread/first")
            assertFalse(q.enqueueAt(target, "late again"))
            val fresh = checkNotNull(q.destination("account@1"))
            q.setPath("account@2", "/thread/first")
            assertNull(q.destination("account@1"))
            assertFalse(q.enqueueAt(fresh, "old login"))
            assertTrue(q.pending.value.isEmpty())
        } finally { q.setPath(null, "") }
    }

    @Test fun staleAndroidIntentHasNoPermissionToUnmute() {
        assertFalse(DockSkydiveVoice.reserved())
        assertTrue(DockSkydiveVoice.initialMute("expired"))
        assertEquals(DockSkydiveState(), DockSkydiveState(active = false, muted = false))
    }

    @Test fun skydiveKeepsListeningAfterSilenceAndLongCalls() {
        val timer = MobileVoiceTimeout(0)
        for (ms in listOf(60_000L, 600_000L, 3_600_000L)) {
            assertFalse(timer.expired(ms, dockSkydive = true))
        }
        assertTrue(timer.expired(600_000L))
    }
}
