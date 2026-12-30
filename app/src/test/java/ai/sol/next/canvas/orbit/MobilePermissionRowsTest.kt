// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas.orbit

import ai.sol.next.os.MobilePermissionEntry
import ai.sol.next.os.SolPermissionGuardian.AccessibilityHealth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobilePermissionRowsTest {
    @Test fun pairingBatchesOnlyFreshNecessaryNetworkAndNotificationGrants() {
        val notify = "android.permission.POST_NOTIFICATIONS"
        val network = "android.permission.ACCESS_LOCAL_NETWORK"
        val mic = "android.permission.RECORD_AUDIO"
        fun row(id: String, vararg names: String) =
            MobilePermissionRow(MobilePermissionEntry(id, false, names.toList()), true, false, false, false)
        val notifications = row("notifications", notify)
        val local = row("local_network", network)
        val options = listOf(row("device_admin"), row("battery"), row("a11y"), row("overlay"),
            row("microphone", mic), row("contacts", network), row("notifications", mic),
            notifications, local, notifications)
        val needed = listOf(notify, network, mic)
        assertEquals(listOf(notify, network), wirelessGrantBatch(options, needed, emptySet()))
        assertEquals(listOf(network), wirelessGrantBatch(options, listOf(network), emptySet()))
        assertEquals(listOf(notify), wirelessGrantBatch(options, needed, setOf(network)))
        assertTrue(wirelessGrantBatch(options, needed, setOf(notify, network)).isEmpty())
        assertTrue(wirelessGrantBatch(options, emptyList(), emptySet()).isEmpty())
        val skipped = listOf(notifications.copy(missing = false), local.copy(denied = true),
            local.copy(blocked = true), notifications.copy(unavailable = true),
            local.copy(entry = local.entry.copy(partial = true)), local.copy(entry = local.entry.copy(granted = true)))
        assertTrue(wirelessGrantBatch(skipped, needed, emptySet()).isEmpty())
    }

    @Test fun fullInventoryIsNotPresentedAsRequiredForVirtualScreen() {
        assertEquals("虚拟屏已就绪", mobilePermissionSummary(ids, "zh-CN", virtualReady = true))
        assertEquals("按需管理权限", mobilePermissionSummary(ids, "zh-CN", full = true))
    }

    private val ids = listOf(
        "microphone", "notifications", "bluetooth", "call_phone", "phone_state", "answer_calls",
        "contacts", "local_network", "storage", "a11y", "notice", "overlay", "battery", "install",
        "all_files", "write_settings", "usage_stats", "dnd_policy", "device_admin", "exact_alarm",
        "promoted_notifications", "location", "media_visual", "media_audio", "calendar", "camera",
    )
    private val languages = listOf("zh-CN", "zh-TW", "en")

    @Test fun oneRemainingItemAlwaysLeadsAndNamesItself() {
        for (id in ids) {
            val entries = ids.map { MobilePermissionEntry(it, it != id) }
            val accessibility = if (id == "a11y") AccessibilityHealth.OFF else AccessibilityHealth.READY
            val rows = mobilePermissionRows(entries, accessibility, emptySet(), emptySet(), emptySet())
            assertEquals(id, rows.first().entry.id)
            assertEquals(1, rows.count { it.missing })
            assertEquals(ids.size, rows.size)
            for (language in languages) {
                val summary = mobilePermissionSummary(listOf(id), language)
                assertTrue(summary.contains("1"))
                assertTrue(summary.contains(mobilePermissionLabelFor(id, language)))
            }
        }
    }

    @Test fun allRowsHaveSpecificLabelsAndExplanationsInThreeLanguages() {
        for (language in languages) {
            assertEquals(ids.size, ids.map { mobilePermissionLabelFor(it, language) }.distinct().size)
            assertEquals(ids.size, ids.map { mobilePermissionPurpose(it, language) }.distinct().size)
            for (id in ids) {
                assertFalse(mobilePermissionLabelFor("unknown", language) == mobilePermissionLabelFor(id, language))
                assertFalse(mobilePermissionPurpose("unknown", language) == mobilePermissionPurpose(id, language))
            }
        }
        assertEquals("麥克風", mobilePermissionLabelFor("microphone", "zh-TW"))
        assertEquals("Microphone", mobilePermissionLabelFor("microphone", "en-US"))
        assertEquals("权限已全部开启", mobilePermissionSummary(emptyList(), "zh-CN"))
        assertEquals("2 permissions left", mobilePermissionSummary(listOf("overlay", "battery"), "en"))
    }

    @Test fun retryDependsOnPriorRequestsAndAndroidRationale() {
        val mic = MobilePermissionEntry("microphone", false, listOf("record"))
        fun row(asked: Boolean, rationale: Boolean) = mobilePermissionRows(
            listOf(mic), AccessibilityHealth.READY, setOf("record"),
            if (asked) setOf("record") else emptySet(), if (rationale) setOf("record") else emptySet(),
        ).single()
        assertFalse(row(false, false).denied)
        assertEquals(MobilePermissionTarget.REQUEST, row(false, false).target)
        assertTrue(row(true, true).denied)
        assertEquals(MobilePermissionTarget.REQUEST, row(true, true).target)
        assertTrue(row(true, false).blocked)
        assertEquals(MobilePermissionTarget.APP_SETTINGS, row(true, false).target)
    }

    @Test fun partialAccessRetainsTheExactAndroidGroupAndDoesNotMixPhoneGrants() {
        val limited = MobilePermissionEntry("location", true, listOf("coarse", "fine"), partial = true)
        val dial = MobilePermissionEntry("call_phone", false, listOf("dial"))
        val answer = MobilePermissionEntry("answer_calls", true, listOf("answer"))
        val rows = mobilePermissionRows(
            listOf(answer, limited, dial), AccessibilityHealth.READY,
            setOf("fine", "dial"), setOf("fine"), setOf("fine"),
        )
        assertEquals(listOf("location", "call_phone", "answer_calls"), rows.map { it.entry.id })
        assertTrue(rows[0].missing)
        assertTrue(rows[0].entry.partial)
        assertEquals(listOf("coarse", "fine"), rows[0].entry.permissions)
        assertEquals(MobilePermissionTarget.REQUEST, rows[0].target)
        assertEquals(listOf("dial"), rows[1].entry.permissions)
        assertEquals(MobilePermissionTarget.APP_SETTINGS, rows[2].target)
        val blocked = mobilePermissionRows(
            listOf(limited), AccessibilityHealth.READY, setOf("fine"), setOf("fine"), emptySet(),
        ).single()
        assertEquals(MobilePermissionTarget.APP_SETTINGS, blocked.target)
    }

    @Test fun specialDestinationsAndUnavailableAccessibilityAreDistinguished() {
        val entries = listOf(MobilePermissionEntry("notifications", false), MobilePermissionEntry("overlay", true))
        val rows = mobilePermissionRows(entries, AccessibilityHealth.OFF, emptySet(), emptySet(), emptySet())
        assertEquals("a11y", rows.first().entry.id)
        assertTrue(rows.first().unavailable)
        assertEquals(MobilePermissionTarget.SYSTEM_SETTINGS, rows.first().target)
        assertEquals(MobilePermissionTarget.SPECIAL, rows[1].target)
        assertEquals(MobilePermissionTarget.SPECIAL, rows[2].target)
        assertEquals(MobilePermissionTarget.SYSTEM_SETTINGS, rows[1].copy(unavailable = true).target)
    }

    @Test fun refreshReordersGrantedItemsAndDoesNotCountConnectingServiceAsDisconnected() {
        val old = listOf(MobilePermissionEntry("a11y", true), MobilePermissionEntry("overlay", false))
        fun rows(health: AccessibilityHealth) = mobilePermissionRows(old, health, emptySet(), emptySet(), emptySet())
        assertEquals(listOf("a11y", "overlay"), rows(AccessibilityHealth.DISCONNECTED).filter { it.missing }.map { it.entry.id })
        assertEquals(listOf("overlay"), rows(AccessibilityHealth.CONNECTING).filter { it.missing }.map { it.entry.id })
        val updated = mobilePermissionRows(old.map { it.copy(granted = true) }, AccessibilityHealth.READY,
            emptySet(), emptySet(), emptySet())
        assertTrue(updated.none { it.missing })
    }
}
