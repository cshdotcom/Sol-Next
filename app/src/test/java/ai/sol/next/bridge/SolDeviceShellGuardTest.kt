/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SolDeviceShellGuardTest {

    @Test
    fun blocksPersistentDisplayRefreshRateAndAnimationMutations() {
        assertFalse(SolDeviceShellGuard.evaluate("settings put system peak_refresh_rate 120").allowed)
        assertFalse(SolDeviceShellGuard.evaluate("settings put system min_refresh_rate 60").allowed)
        assertFalse(SolDeviceShellGuard.evaluate("settings put system oplus_customize_screen_refresh_rate 2").allowed)
        assertFalse(SolDeviceShellGuard.evaluate("settings put global window_animation_scale 0").allowed)
        assertFalse(SolDeviceShellGuard.evaluate("settings delete global animator_duration_scale").allowed)
        assertFalse(SolDeviceShellGuard.evaluate("settings put secure enabled_accessibility_services ''").allowed)
        assertFalse(SolDeviceShellGuard.evaluate("wm size 720x1600").allowed)
        assertFalse(SolDeviceShellGuard.evaluate("wm density 320").allowed)
        assertFalse(SolDeviceShellGuard.evaluate("wm set-display-windowing-mode -d 0 5").allowed)
        assertFalse(SolDeviceShellGuard.evaluate("service call SurfaceFlinger 1035 i32 1").allowed)
        assertFalse(SolDeviceShellGuard.evaluate("cmd display set-user-disabled-hdr-types").allowed)
        assertFalse(SolDeviceShellGuard.evaluate("setprop persist.sys.display.refresh 120").allowed)
        assertFalse(SolDeviceShellGuard.evaluate("reboot").allowed)
        assertFalse(SolDeviceShellGuard.evaluate("su -c id").allowed)
        assertFalse(SolDeviceShellGuard.evaluate("pm disable-user com.oplus.launcher").allowed)
        assertFalse(SolDeviceShellGuard.evaluate("pm uninstall com.tencent.mm").allowed)
        assertFalse(SolDeviceShellGuard.evaluate("am force-stop com.android.systemui").allowed)
        assertFalse(SolDeviceShellGuard.evaluate("sh -c \"settings put system peak_refresh_rate 120\"").allowed)
        assertFalse(SolDeviceShellGuard.evaluate("sh -c 'wm size 720x1600'").allowed)
    }

    @Test
    fun allowsReadOnlyDiagnosticsSelfBuildInstallAndVirtualDisplayWm() {
        assertTrue(SolDeviceShellGuard.evaluate("dumpsys window windows").allowed)
        assertTrue(SolDeviceShellGuard.evaluate("dumpsys display").allowed)
        assertTrue(SolDeviceShellGuard.evaluate("logcat -d -t 100").allowed)
        assertTrue(SolDeviceShellGuard.evaluate("settings get system peak_refresh_rate").allowed)
        assertTrue(SolDeviceShellGuard.evaluate("settings get global window_animation_scale").allowed)
        assertTrue(SolDeviceShellGuard.evaluate("wm size").allowed)
        assertTrue(SolDeviceShellGuard.evaluate("wm density").allowed)
        assertTrue(SolDeviceShellGuard.evaluate("wm set-display-windowing-mode -d 4 1").allowed)
        assertTrue(SolDeviceShellGuard.evaluate("pm list packages -3").allowed)
        assertTrue(SolDeviceShellGuard.evaluate("pm install -r /sdcard/CodexGo/self-built.apk").allowed)
        assertTrue(SolDeviceShellGuard.evaluate("ls -la /sdcard/Download").allowed)
        assertTrue(SolDeviceShellGuard.evaluate("am force-stop com.ss.android.ugc.aweme").allowed)
    }
}
