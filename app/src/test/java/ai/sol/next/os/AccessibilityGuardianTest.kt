// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import ai.sol.next.os.SolPermissionGuardian.AccessibilityHealth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityGuardianTest {
    @Test fun aSwitchAloneIsNeverReadinessAndOnlyPersistentLossNeedsRepair() {
        val initial = SolPermissionGuardian.GuardState()
        assertEquals(AccessibilityHealth.CHECKING, initial.accessibilityHealth)
        val binding = initial.observeAccessibility(true, false)
        assertEquals(AccessibilityHealth.CONNECTING, binding.accessibilityHealth)
        assertFalse(binding.requiresAccessibilitySetup)
        val ready = binding.observeAccessibility(true, true)
        assertEquals(AccessibilityHealth.READY, ready.accessibilityHealth)
        assertEquals(AccessibilityHealth.CONNECTING, ready.healthWithLiveConnection(false))
        val dropped = ready.observeAccessibility(true, false)
        assertFalse(dropped.requiresAccessibilitySetup)
        val offline = dropped.observeAccessibility(true, false, expired = true)
        assertEquals(AccessibilityHealth.DISCONNECTED, offline.accessibilityHealth)
        assertTrue(offline.requiresAccessibilitySetup)
        assertEquals(offline, offline.observeAccessibility(true, false))
        assertEquals(ready, offline.observeAccessibility(true, true))
        val off = offline.observeAccessibility(false, true)
        assertEquals(AccessibilityHealth.OFF, off.accessibilityHealth)
        assertTrue(off.requiresAccessibilitySetup)
        assertEquals(binding, off.observeAccessibility(true, false))
    }

    @Test fun auditsGrantControlOnlyWithServiceAndSwitch() {
        for (health in AccessibilityHealth.entries) {
            val item = SolPermissionBootstrap.accessibilityItem(health, "测试")
            assertEquals(health == AccessibilityHealth.READY, item.granted)
            val audit = SolPermissionBootstrap.PermissionAudit(emptyList(), listOf(item))
            assertEquals(health != AccessibilityHealth.READY, audit.missingCriticalSpecials.isNotEmpty())
            if (health == AccessibilityHealth.DISCONNECTED) assertTrue(item.desc.contains("关闭再开启"))
        }
    }

    @Test fun settingsRequireExactPackageAndClassInBothReleaseAndDevEditions() {
        val pkg = "ai.sol.next"
        val cls = "$pkg.os.SolOsAccessibilityService"
        val dev = "$pkg.dev"
        fun configured(value: String, owner: String = pkg) =
            SolPermissionBootstrap.containsAccessibilityService(value, owner, cls)
        assertTrue(configured("some.app/.Other:$pkg/.os.SolOsAccessibilityService"))
        assertTrue(configured("$pkg/$cls"))
        assertTrue(configured("$dev/$cls", dev))
        assertFalse(configured("$pkg/$cls", dev))
        assertFalse(configured("$dev/.os.SolOsAccessibilityService", dev))
        assertFalse(configured("$pkg/$cls.Other"))
        assertFalse(configured(""))
    }

    @Test fun waitsForInspectionAndRequiresBothSwitchAndService() {
        val pending = SolPermissionGuardian.GuardState(active = true)
        assertFalse(pending.requiresAccessibilitySetup)
        val off = pending.copy(inspected = true)
        assertTrue(off.requiresAccessibilitySetup)
        val disconnected = off.copy(accessibilityConfigured = true)
        assertTrue(disconnected.requiresAccessibilitySetup)
        val ready = disconnected.copy(accessibilityConnected = true)
        assertFalse(ready.requiresAccessibilitySetup)
        assertTrue(ready.copy(accessibilityConfigured = false).requiresAccessibilitySetup)
        assertTrue(ready.copy(accessibilityConnected = false).requiresAccessibilitySetup)
    }
}
