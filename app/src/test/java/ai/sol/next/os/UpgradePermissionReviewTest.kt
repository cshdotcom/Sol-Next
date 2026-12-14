/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpgradePermissionReviewTest {
    @Test
    fun freshInstallUsesNormalOnboarding() {
        assertFalse(UpgradePermissionReview.required(previous = 0, current = 1040, existingInstall = false))
    }

    @Test
    fun upgradeFromOlderBuildWithoutMarkerTriggersReview() {
        assertTrue(UpgradePermissionReview.required(previous = 0, current = 1040, existingInstall = true))
    }

    @Test
    fun acknowledgedBuildDoesNotRepeatOnSameVersion() {
        assertFalse(UpgradePermissionReview.required(previous = 1040, current = 1040, existingInstall = true))
    }

    @Test
    fun everySubsequentUpdateTriggersPermissionReviewAgain() {
        assertTrue(UpgradePermissionReview.required(previous = 1040, current = 1041, existingInstall = true))
        assertTrue(UpgradePermissionReview.required(previous = 1039, current = 1040, existingInstall = false))
    }

    @Test
    fun guideWalksThroughAllPermissionsInOrderAndPrioritizesDisconnectedAccessibility() {
        assertEquals(
            UpgradePermissionReview.GuideStep.RUNTIME,
            UpgradePermissionReview.nextGuideStep(
                runtimeGranted = false,
                accessibilityConnected = false,
                overlayGranted = false,
                batteryGranted = false,
                wirelessNeeded = true,
                wirelessConnected = false,
            ),
        )
        assertEquals(
            UpgradePermissionReview.GuideStep.ACCESSIBILITY,
            UpgradePermissionReview.nextGuideStep(
                runtimeGranted = true,
                accessibilityConnected = false,
                overlayGranted = true,
                batteryGranted = true,
                wirelessNeeded = true,
                wirelessConnected = true,
            ),
        )
        assertEquals(
            UpgradePermissionReview.GuideStep.OVERLAY,
            UpgradePermissionReview.nextGuideStep(
                runtimeGranted = true,
                accessibilityConnected = true,
                overlayGranted = false,
                batteryGranted = false,
                wirelessNeeded = true,
                wirelessConnected = false,
            ),
        )
        assertEquals(
            UpgradePermissionReview.GuideStep.BATTERY,
            UpgradePermissionReview.nextGuideStep(
                runtimeGranted = true,
                accessibilityConnected = true,
                overlayGranted = true,
                batteryGranted = false,
                wirelessNeeded = true,
                wirelessConnected = false,
            ),
        )
        assertEquals(
            UpgradePermissionReview.GuideStep.WIRELESS,
            UpgradePermissionReview.nextGuideStep(
                runtimeGranted = true,
                accessibilityConnected = true,
                overlayGranted = true,
                batteryGranted = true,
                wirelessNeeded = true,
                wirelessConnected = false,
            ),
        )
        assertEquals(
            UpgradePermissionReview.GuideStep.COMPLETE,
            UpgradePermissionReview.nextGuideStep(
                runtimeGranted = true,
                accessibilityConnected = true,
                overlayGranted = true,
                batteryGranted = true,
                wirelessNeeded = true,
                wirelessConnected = true,
            ),
        )
        assertEquals(
            UpgradePermissionReview.GuideStep.COMPLETE,
            UpgradePermissionReview.nextGuideStep(
                runtimeGranted = true,
                accessibilityConnected = true,
                overlayGranted = true,
                batteryGranted = true,
                wirelessNeeded = false,
                wirelessConnected = false,
            ),
        )
    }
}
