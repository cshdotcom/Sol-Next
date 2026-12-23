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
        // 11. Active pairing (autoWatching=true) MUST stay on STEP_PAIR_CODE even if OEM hides adb_wifi_enabled!
        assertEquals(
            WirelessAutoSetupStep.STEP_PAIR_CODE,
            resolveWirelessAutoSetupStep(
                helperConnected = false, allCoreReady = false, shizukuRunning = false,
                sdkInt = 36, paired = false, autoWatching = true,
                wifiConnected = true, devOptionsOn = true, adbWifiOn = false,
            ),
        )
        // 12. Paired device with WRITE_SECURE_SETTINGS can auto-enable Wireless Debugging -> 1-tap RECONNECT_PAIRED!
        assertEquals(
            WirelessAutoSetupStep.RECONNECT_PAIRED,
            resolveWirelessAutoSetupStep(
                helperConnected = false, allCoreReady = false, shizukuRunning = false,
                sdkInt = 36, paired = true, autoWatching = false,
                wifiConnected = true, devOptionsOn = true, adbWifiOn = false,
                canAutoEnableAdbWifi = true,
            ),
        )
    }
}
