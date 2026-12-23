/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpgradePermissionReviewTest {
    @Test
    fun auroraRequiresWorkspaceAccessButNeverDeviceSetupOnLaunchOrUpdate() {
        val onDemand = SolPermissionBootstrap.permissionsOnDemand("ai.sol.next.aurora")
        assertTrue(onDemand)
        // A public mobile upgrade uses the same permission wizard and on-demand grants as Aurora.
        val publicMobile = ai.sol.next.BuildConfig.SOL_CODEX_MOBILE &&
            ai.sol.next.BuildConfig.APPLICATION_ID == "ai.sol.next"
        assertEquals(publicMobile, SolPermissionBootstrap.permissionsOnDemand("ai.sol.next"))
        assertFalse(SolPermissionBootstrap.permissionsOnDemand("ai.sol.next.coretest"))
        assertFalse(UpgradePermissionReview.required(1050, 1051, existingInstall = true, onDemand = onDemand))
        assertFalse(UpgradePermissionReview.required(0, 1051, existingInstall = true, onDemand = onDemand))
        fun launch(hasAccess: Boolean) = SolPermissionBootstrap.evaluateStartupGate(
            isSignedIn = hasAccess,
            runtimeStepGranted = false,
            accessibilityGranted = false,
            overlayGranted = false,
            batteryGranted = false,
            wirelessConnected = false,
            isHarmonySystem = false,
            mandatoryPermissionsVerifiedOnce = false,
            wirelessDeferredAfterMandatory = false,
            onDemand = onDemand,
        )
        assertEquals(SolPermissionBootstrap.StartupGateStage.LOGIN_REQUIRED, launch(false))
        assertEquals(SolPermissionBootstrap.StartupGateStage.READY, launch(true))
    }

    @Test
    fun setupOnlyAppliesToNewPhoneTasks() {
        for (task in listOf("打开微信", "帮我打开地图", "Open the calculator", "打开淘宝搜索5090")) {
            assertTrue(task, SolPermissionBootstrap.requestsScreenControl(task, emptySet()))
        }
        for (text in listOf("你好", "如何打开微信？", "检查手机电量", "帮我修复代码", "/codex 打开微信", "不要打开相机")) {
            assertFalse(text, SolPermissionBootstrap.requestsScreenControl(text, emptySet()))
        }
    }

    @Test
    fun auroraVoiceAndCallsRequestOnlyTheSelectedCapability() {
        for (sdk in 29..37) {
            assertEquals(
                listOf("android.permission.RECORD_AUDIO"),
                SolPermissionBootstrap.onboardingRuntimePermissions(sdk, onDemand = true),
            )
            assertEquals(
                listOf("android.permission.CALL_PHONE", "android.permission.READ_PHONE_STATE", "android.permission.ANSWER_PHONE_CALLS"),
                SolPermissionBootstrap.callRuntimePermissions(sdk, onDemand = true),
            )
            val adb = SolPermissionBootstrap.wirelessAdbRuntimePermissions(sdk, notificationInput = false)
            assertFalse("android.permission.POST_NOTIFICATIONS" in adb)
            assertEquals(sdk >= 37, "android.permission.ACCESS_LOCAL_NETWORK" in adb)
            assertEquals(
                sdk >= 33,
                "android.permission.POST_NOTIFICATIONS" in SolPermissionBootstrap.wirelessAdbRuntimePermissions(sdk),
            )
        }
    }

    @Test
    fun legacyShellGrantCannotRunOnAuroraEvenIfCalledDirectly() {
        val context = object : android.content.ContextWrapper(null) {
            override fun getPackageName() = "ai.sol.next.aurora"
        }
        val issued = mutableListOf<String>()
        SolRomAdapter.applyShellPermissionFixes(context) { issued += it; 0 to "ok" }
        assertFalse(SolRomAdapter.ensureAccessibilityEnabledViaShell(context) { issued += it; 0 to "ok" })
        assertTrue(issued.isEmpty())
    }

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
