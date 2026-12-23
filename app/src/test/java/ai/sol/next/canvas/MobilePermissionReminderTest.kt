// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.os.MobilePermissionEntry
import ai.sol.next.os.SolPermissionGuardian.AccessibilityHealth
import org.junit.Assert.assertEquals
import org.junit.Test

class MobilePermissionReminderTest {
    @Test fun evenOneDeclinedGrantKeepsTheReminder() {
        val ids = listOf("microphone", "battery", "call_phone", "answer_calls", "phone_state",
            "bluetooth", "install", "notice", "overlay", "storage", "device_admin", "usage_stats",
            "contacts", "exact_alarm", "promoted_notifications", "local_network", "notifications")
        for (one in ids) {
            val rows = ids.map { MobilePermissionEntry(it, it != one) }
            assertEquals(listOf(one), missingMobilePermissions(rows, AccessibilityHealth.READY))
        }
        assertEquals(emptyList<String>(), missingMobilePermissions(ids.map { MobilePermissionEntry(it, true) }, AccessibilityHealth.READY))
    }

    @Test fun partialAccessAndDisconnectionHaveSeparateRecoveryPaths() {
        val stale = listOf(MobilePermissionEntry("notice", false), MobilePermissionEntry("a11y", true),
            MobilePermissionEntry("media_visual", true, partial = true))
        assertEquals(listOf("a11y","notice","media_visual"), missingMobilePermissions(stale, AccessibilityHealth.DISCONNECTED))
        assertEquals(listOf("notice","media_visual"), missingMobilePermissions(stale, AccessibilityHealth.CONNECTING))
        val previous = listOf(MobilePermissionEntry("a11y", false))
        assertEquals(emptyList<String>(), missingMobilePermissions(previous, AccessibilityHealth.READY))
        assertEquals(listOf("a11y"), missingMobilePermissions(previous, AccessibilityHealth.OFF))
    }
}
