/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import org.junit.Assert.assertEquals
import org.junit.Test

class MobileWirelessUiTest {
    @Test fun android10RequiresUsbEvenWithStalePairingState() {
        assertEquals(MobileWirelessMode.USB_ONLY, mobileWirelessMode(29, paired = false))
        assertEquals(MobileWirelessMode.USB_ONLY, mobileWirelessMode(29, paired = true))
    }

    @Test fun android11ProvidesOnlyExistingConnectionsAndUsb() {
        assertEquals(MobileWirelessMode.USB_ONLY, mobileWirelessMode(30, paired = false))
        assertEquals(MobileWirelessMode.RECONNECT_ONLY, mobileWirelessMode(30, paired = true))
    }

    @Test fun newerAndroidSupportsBothNewPairingAndPairAgain() {
        for (sdk in 31..37) {
            assertEquals(MobileWirelessMode.PAIRING, mobileWirelessMode(sdk, paired = false))
            assertEquals(MobileWirelessMode.PAIRING, mobileWirelessMode(sdk, paired = true))
        }
    }

    @Test fun wirelessAutoSetupWizardGuidesStepByStepThenAutoGrantsAll() {
        // 1. Fresh Android 16 phone without Wi-Fi -> STEP_WIFI
        assertEquals(
            WirelessAutoSetupStep.STEP_WIFI,
            resolveWirelessAutoSetupStep(
                helperConnected = false, allCoreReady = false, shizukuRunning = false,
                sdkInt = 36, paired = false, autoWatching = false,
                wifiConnected = false, devOptionsOn = false, adbWifiOn = false,
            ),
        )
        // 2. Wi-Fi connected, Dev Options off -> STEP_DEV_OPTIONS
        assertEquals(
            WirelessAutoSetupStep.STEP_DEV_OPTIONS,
            resolveWirelessAutoSetupStep(
                helperConnected = false, allCoreReady = false, shizukuRunning = false,
                sdkInt = 36, paired = false, autoWatching = false,
                wifiConnected = true, devOptionsOn = false, adbWifiOn = false,
            ),
        )
        // 3. Dev Options on, Wireless Debugging off -> STEP_ENABLE_WIRELESS
        assertEquals(
            WirelessAutoSetupStep.STEP_ENABLE_WIRELESS,
            resolveWirelessAutoSetupStep(
                helperConnected = false, allCoreReady = false, shizukuRunning = false,
                sdkInt = 36, paired = false, autoWatching = false,
                wifiConnected = true, devOptionsOn = true, adbWifiOn = false,
            ),
        )
        // 4. Wireless Debugging on -> STEP_PAIR_CODE
        assertEquals(
            WirelessAutoSetupStep.STEP_PAIR_CODE,
            resolveWirelessAutoSetupStep(
                helperConnected = false, allCoreReady = false, shizukuRunning = false,
                sdkInt = 36, paired = false, autoWatching = false,
                wifiConnected = true, devOptionsOn = true, adbWifiOn = true,
            ),
        )
        // 5. Connected but permissions still being auto-granted -> AUTO_CONFIGURING
        assertEquals(
            WirelessAutoSetupStep.AUTO_CONFIGURING,
            resolveWirelessAutoSetupStep(
                helperConnected = true, allCoreReady = false, shizukuRunning = false,
                sdkInt = 36, paired = true, autoWatching = false,
                wifiConnected = true, devOptionsOn = true, adbWifiOn = true,
            ),
        )
        // 6. Connected and all core permissions granted -> ALL_READY
        assertEquals(
            WirelessAutoSetupStep.ALL_READY,
            resolveWirelessAutoSetupStep(
                helperConnected = true, allCoreReady = true, shizukuRunning = false,
                sdkInt = 36, paired = true, autoWatching = false,
                wifiConnected = true, devOptionsOn = true, adbWifiOn = true,
            ),
        )
        // 7. Shizuku running takes instant 1-tap fast track even without Wi-Fi
        assertEquals(
            WirelessAutoSetupStep.SHIZUKU_FAST_TRACK,
            resolveWirelessAutoSetupStep(
                helperConnected = false, allCoreReady = false, shizukuRunning = true,
                sdkInt = 36, paired = false, autoWatching = false,
                wifiConnected = false, devOptionsOn = false, adbWifiOn = false,
            ),
        )
        // 8. Previously paired device after reboot (Wireless Debugging toggled off) -> STEP_ENABLE_WIRELESS, not broken reconnect!
        assertEquals(
            WirelessAutoSetupStep.STEP_ENABLE_WIRELESS,
            resolveWirelessAutoSetupStep(
                helperConnected = false, allCoreReady = false, shizukuRunning = false,
                sdkInt = 36, paired = true, autoWatching = false,
                wifiConnected = true, devOptionsOn = true, adbWifiOn = false,
            ),
        )
        // 9. Previously paired device with Wi-Fi + Wireless Debugging on -> RECONNECT_PAIRED
        assertEquals(
            WirelessAutoSetupStep.RECONNECT_PAIRED,
            resolveWirelessAutoSetupStep(
                helperConnected = false, allCoreReady = false, shizukuRunning = false,
                sdkInt = 36, paired = true, autoWatching = false,
                wifiConnected = true, devOptionsOn = true, adbWifiOn = true,
            ),
        )
        // 10. Android 10–11 unpaired -> LEGACY_ANDROID (no broken 6-digit pairing button)
        assertEquals(
            WirelessAutoSetupStep.LEGACY_ANDROID,
            resolveWirelessAutoSetupStep(
                helperConnected = false, allCoreReady = false, shizukuRunning = false,
                sdkInt = 30, paired = false, autoWatching = false,
                wifiConnected = true, devOptionsOn = true, adbWifiOn = true,
            ),
        )
    }

    @Test fun activePairingRequestsTheMissingSettingAndKeepsWatchingWhenSwitchVisibilityIsUnknown() {
        for (paired in listOf(false, true)) {
            fun step(wifi: Boolean, switch: Boolean?) = resolveWirelessAutoSetupStep(
                helperConnected = false, allCoreReady = false, shizukuRunning = false,
                sdkInt = 36, paired = paired, autoWatching = true,
                wifiConnected = wifi, devOptionsOn = true, adbWifiOn = switch,
            )
            assertEquals(WirelessAutoSetupStep.STEP_WIFI, step(false, false))
            assertEquals(WirelessAutoSetupStep.STEP_ENABLE_WIRELESS, step(true, false))
            assertEquals(WirelessAutoSetupStep.STEP_PAIR_CODE, step(true, null))
            assertEquals(WirelessAutoSetupStep.STEP_PAIR_CODE, step(true, true))
        }
    }

    @Test fun aRunningHelperIsUsableOffWifiAndLosingItOnlyRequestsTheMissingPrerequisite() {
        fun step(helper: Boolean, wifi: Boolean, switch: Boolean?) = resolveWirelessAutoSetupStep(
            helperConnected = helper, allCoreReady = helper, shizukuRunning = false,
            sdkInt = 36, paired = true, autoWatching = false,
            wifiConnected = wifi, devOptionsOn = true, adbWifiOn = switch,
        )
        assertEquals(WirelessAutoSetupStep.ALL_READY, step(true, false, false))
        assertEquals(WirelessAutoSetupStep.STEP_WIFI, step(false, false, false))
        assertEquals(WirelessAutoSetupStep.STEP_ENABLE_WIRELESS, step(false, true, false))
        assertEquals(WirelessAutoSetupStep.RECONNECT_PAIRED, step(false, true, true))
        assertEquals(WirelessAutoSetupStep.RECONNECT_PAIRED, step(false, true, null))
    }
}

class WirelessContinuationTest {
    private fun after(step: WirelessAutoSetupStep, wifi: Boolean = true, developer: Boolean = true,
                      enabled: Boolean? = true, paired: Boolean = false, age: Long = 1L,
                      connected: Boolean = false, busy: Boolean = false) =
        nextSetupAfterSettings(step, age, connected, busy, wifi, developer, enabled, paired)

    @Test fun shortSetupOpensOnlyTheNextMissingPage() {
        val wifi = WirelessAutoSetupStep.STEP_WIFI
        assertEquals(WirelessAutoSetupStep.STEP_DEV_OPTIONS, after(wifi, developer = false))
        assertEquals(WirelessAutoSetupStep.STEP_ENABLE_WIRELESS, after(wifi, enabled = false))
        assertEquals(WirelessAutoSetupStep.STEP_PAIR_CODE, after(wifi))
        assertEquals(WirelessAutoSetupStep.RECONNECT_PAIRED, after(wifi, paired = true))
    }

    @Test fun cancellationOrUnknownStateDoesNotLaunchAnotherPairing() {
        assertEquals(null, after(WirelessAutoSetupStep.STEP_WIFI, wifi = false))
        assertEquals(null, after(WirelessAutoSetupStep.STEP_DEV_OPTIONS, developer = false))
        assertEquals(null, after(WirelessAutoSetupStep.STEP_ENABLE_WIRELESS, enabled = false))
        assertEquals(null, after(WirelessAutoSetupStep.STEP_ENABLE_WIRELESS, enabled = null))
        assertEquals(null, after(WirelessAutoSetupStep.STEP_PAIR_CODE))
    }

    @Test fun neverReopensSettingsAfterExpiryConcurrentSetupOrConnection() {
        val wireless = WirelessAutoSetupStep.STEP_ENABLE_WIRELESS
        assertEquals(null, after(wireless, age = 300_001L))
        assertEquals(null, after(wireless, age = -1L))
        assertEquals(null, after(wireless, connected = true))
        assertEquals(null, after(wireless, busy = true))
        assertEquals(WirelessAutoSetupStep.RECONNECT_PAIRED, after(wireless, paired = true))
    }
}
