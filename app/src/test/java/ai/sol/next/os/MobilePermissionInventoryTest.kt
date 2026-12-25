// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import android.Manifest.permission as P
import org.junit.Assert.*
import org.junit.Test

class MobilePermissionInventoryTest {
    private val hardware = MobilePermissionInventory.Device(37, true, true, true, true, true, true, true)
    private val components = setOf("a11y", "device_admin", "notice")
    private val mobile = setOf(
        P.RECORD_AUDIO, P.POST_NOTIFICATIONS, P.CALL_PHONE, P.READ_PHONE_STATE, P.ANSWER_PHONE_CALLS,
        P.READ_CONTACTS, P.BLUETOOTH_CONNECT, SolAndroid17Compat.PERMISSION_ACCESS_LOCAL_NETWORK,
        P.SYSTEM_ALERT_WINDOW, P.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, P.MANAGE_EXTERNAL_STORAGE,
        P.REQUEST_INSTALL_PACKAGES, P.SCHEDULE_EXACT_ALARM, P.WRITE_SETTINGS, P.PACKAGE_USAGE_STATS,
        P.ACCESS_NOTIFICATION_POLICY, SolAndroid17Compat.PERMISSION_POST_PROMOTED_NOTIFICATIONS,
        P.WRITE_SECURE_SETTINGS, P.INTERNET, P.BIND_ACCESSIBILITY_SERVICE, P.QUERY_ALL_PACKAGES,
        "ai.sol.next.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
    )
    private fun rows(
        sdk: Int = 37, manifest: Set<String> = mobile, allowed: Set<String> = emptySet(),
        services: Set<String> = components, unsupported: Set<String> = emptySet(),
        settings: Set<String> = emptySet(), hardwareState: MobilePermissionInventory.Device = hardware,
        notifications: Boolean = false,
    ) = MobilePermissionInventory.entries(hardwareState.copy(sdk = sdk), manifest, services, notifications,
        grant = { if (it in unsupported) null else it in allowed },
        special = { if (it in unsupported) null else if (it == "notifications") notifications else it in settings }
    ).also { list ->
        assertEquals(list.size, list.distinctBy { it.id }.size)
        assertTrue(list.all { row -> row.permissions.all { it in manifest } })
    }.associateBy { it.id }

    @Test fun mergedMobileEditionOnlyExposesRealFeatures() {
        val result = rows()
        val runtime = setOf("microphone", "notifications", "bluetooth", "call_phone", "phone_state",
            "answer_calls", "contacts", "local_network")
        val special = setOf("a11y", "overlay", "notice", "battery", "install", "all_files", "write_settings",
            "usage_stats", "dnd_policy", "device_admin", "exact_alarm", "promoted_notifications")
        assertEquals(runtime, result.filterValues { it.permissions.isNotEmpty() }.keys)
        assertEquals(special, result.filterValues { it.permissions.isEmpty() }.keys)
        assertEquals(listOf(P.BLUETOOTH_CONNECT), result.getValue("bluetooth").permissions)
        assertFalse(result.values.any { it.granted || it.partial })
        assertTrue(rows(allowed = mobile, notifications = true, settings = special).values.all { it.granted })
    }

    @Test fun notificationToggleAndPromotionsAreCheckedSeparately() {
        val disabled = rows(29, mobile - P.POST_NOTIFICATIONS)
        assertEquals(MobilePermissionEntry("notifications", false), disabled["notifications"])
        assertTrue(rows(32, notifications = true).getValue("notifications").granted)
        assertEquals(listOf(P.POST_NOTIFICATIONS), rows(33).getValue("notifications").permissions)
        assertFalse("promoted_notifications" in rows(35))
        val promoted = rows(36, allowed = setOf(P.POST_NOTIFICATIONS), settings = setOf("promoted_notifications"))
        assertEquals(MobilePermissionEntry("notifications", false), promoted["notifications"])
        assertTrue(promoted.getValue("promoted_notifications").granted)
        val normal = rows(36, allowed = setOf(P.POST_NOTIFICATIONS), notifications = true)
        assertTrue(normal.getValue("notifications").granted)
        assertFalse(normal.getValue("promoted_notifications").granted)
    }

    @Test fun legacyStorageAndNewerPlatformGatesFollowTheInstalledManifest() {
        val onTen = rows(29, mobile + P.READ_EXTERNAL_STORAGE)
        assertEquals(listOf(P.READ_EXTERNAL_STORAGE), onTen.getValue("storage").permissions)
        assertFalse("all_files" in onTen)
        assertTrue("all_files" in rows(30))
        assertFalse("storage" in rows(30))
        for (id in listOf("bluetooth", "exact_alarm")) {
            assertFalse(id in rows(30))
            assertTrue(id in rows(31))
        }
        assertFalse("local_network" in rows(36))
        assertTrue("local_network" in rows(37))
        assertFalse("local_network" in rows(37, manifest = mobile - SolAndroid17Compat.PERMISSION_ACCESS_LOCAL_NETWORK))
    }

    @Test fun hardwareComponentsAndSettingsWithoutHandlersAreOmitted() {
        val none = hardware.copy(microphone = false, bluetooth = false, telephony = false,
            voiceCalling = false, admin = false, camera = false, location = false)
        val result = rows(services = emptySet(), hardwareState = none, unsupported = setOf(
            "exact_alarm", "promoted_notifications", "all_files", "usage_stats", "install", P.READ_CONTACTS))
        assertEquals(setOf("notifications", "overlay", "battery", "local_network", "write_settings", "dnd_policy"),
            result.keys)
        val tablet = rows(hardwareState = hardware.copy(voiceCalling = false),
            allowed = setOf(P.READ_PHONE_STATE, P.READ_CONTACTS))
        assertFalse("call_phone" in tablet || "answer_calls" in tablet)
        assertTrue(tablet.getValue("phone_state").granted)
        assertTrue(tablet.getValue("contacts").granted)
        val call = rows(allowed = setOf(P.CALL_PHONE))
        assertTrue(call.getValue("call_phone").granted)
        assertFalse(call.getValue("phone_state").granted || call.getValue("answer_calls").granted)
    }

    @Test fun partialGrantDoesNotCountAsFullOrRequestAnythingRemoved() {
        val extras = setOf(P.READ_MEDIA_VISUAL_USER_SELECTED, P.READ_MEDIA_IMAGES, P.READ_MEDIA_VIDEO,
            P.ACCESS_COARSE_LOCATION, P.ACCESS_FINE_LOCATION, P.BLUETOOTH_SCAN, P.READ_CALENDAR)
        val selected = rows(34, mobile + extras, setOf(P.READ_MEDIA_VISUAL_USER_SELECTED,
            P.ACCESS_COARSE_LOCATION, P.BLUETOOTH_CONNECT))
        for (id in listOf("media_visual", "location", "bluetooth")) {
            val row = selected.getValue(id)
            assertFalse(row.granted)
            assertTrue(row.partial)
        }
        assertEquals(listOf(P.ACCESS_COARSE_LOCATION, P.ACCESS_FINE_LOCATION), selected.getValue("location").permissions)
        assertTrue(P.READ_MEDIA_VISUAL_USER_SELECTED in selected.getValue("media_visual").permissions)
        assertFalse(P.READ_MEDIA_VISUAL_USER_SELECTED in rows(33, mobile + extras).getValue("media_visual").permissions)
        assertTrue("calendar" in selected)
        assertFalse("calendar" in rows())
        assertFalse("media_visual" in rows(34, mobile + P.READ_MEDIA_VISUAL_USER_SELECTED))
        val full = rows(34, mobile + extras, setOf(P.READ_MEDIA_IMAGES, P.READ_MEDIA_VIDEO)).getValue("media_visual")
        assertTrue(full.granted)
        assertFalse(full.partial)
    }

    @Test fun codexMobileGuidedFilterExcludesAllUnneededAndOnDemandPermissions() {
        val all = rows(sdk = 37).values.toList()
        val guided = MobilePermissionInventory.filterGuidedForCodexMobile(all).map { it.id }.toSet()
        assertEquals(setOf("a11y", "notifications", "battery", "local_network"), guided)

        val api35 = rows(sdk = 35).values.toList()
        val guided35 = MobilePermissionInventory.filterGuidedForCodexMobile(api35).map { it.id }.toSet()
        assertEquals(setOf("a11y", "notifications", "battery"), guided35)

        // Optional on-demand or unneeded permissions are NEVER guided
        for (excluded in listOf(
            "microphone", "overlay", "install", "call_phone", "phone_state", "answer_calls",
            "contacts", "bluetooth", "all_files", "write_settings", "usage_stats",
            "dnd_policy", "device_admin", "exact_alarm", "promoted_notifications", "notice",
        )) {
            assertFalse("must not guide $excluded", excluded in guided)
        }
    }

    @Test fun codexMobileMinimalShellSetupOnlyConfiguresCoreNeededPermissions() {
        val commands = mutableListOf<String>()
        val summary = SolRomAdapter.applyCodexMobileMinimalShellSetupForPackage(
            pkg = "ai.sol.next",
            sdkInt = 35,
        ) { cmd ->
            commands += cmd
            when {
                cmd.startsWith("settings get secure enabled_accessibility_services") ->
                    0 to "com.example.other/.Service"
                else -> 0 to ""
            }
        }
        assertTrue(summary.contains("发送通知"))
        assertTrue(summary.contains("忽略电池优化"))
        assertTrue(summary.contains("无障碍服务"))
        assertTrue(commands.any { it == "pm grant ai.sol.next android.permission.POST_NOTIFICATIONS" })
        assertTrue(commands.any { it == "dumpsys deviceidle whitelist +ai.sol.next" })
        assertTrue(commands.any { it == "cmd appops set ai.sol.next RUN_ANY_IN_BACKGROUND allow" })
        assertTrue(commands.any { it == "cmd appops set ai.sol.next ACCESS_RESTRICTED_SETTINGS allow" })
        assertTrue(commands.any {
            it.contains("com.example.other/.Service:ai.sol.next/ai.sol.next.os.SolOsAccessibilityService")
        })
        // Never touches unnecessary permissions!
        val joined = commands.joinToString("\n")
        for (forbidden in listOf(
            "CALL_PHONE", "READ_CONTACTS", "BLUETOOTH", "MANAGE_EXTERNAL_STORAGE",
            "WRITE_SETTINGS", "GET_USAGE_STATS", "allow_dnd", "allow_listener",
            "SCHEDULE_EXACT_ALARM", "SYSTEM_ALERT_WINDOW", "REQUEST_INSTALL_PACKAGES", "RECORD_AUDIO",
        )) {
            assertFalse("minimal shell setup must never touch $forbidden", joined.contains(forbidden))
        }
    }

    @Test fun codexMobileAutoAllShellSetupGrantsAllDeclaredCapabilitiesAndPreservesExistingAccessibility() {
        val commands = mutableListOf<String>()
        val summary = SolRomAdapter.applyCodexMobileAutoAllShellSetupForPackage(
            pkg = "ai.sol.next",
            sdkInt = 35,
        ) { cmd ->
            commands += cmd
            when {
                cmd.startsWith("settings get secure enabled_accessibility_services") ->
                    0 to "com.example.existing/.A11y"
                else -> 0 to ""
            }
        }
        assertTrue(summary.contains("运行权限"))
        assertTrue(summary.contains("忽略电池优化"))
        assertTrue(summary.contains("无障碍服务"))
        val joined = commands.joinToString("\n")
        assertTrue(joined.contains("pm grant ai.sol.next android.permission.POST_NOTIFICATIONS"))
        assertTrue(joined.contains("pm grant ai.sol.next android.permission.RECORD_AUDIO"))
        assertTrue(joined.contains("dumpsys deviceidle whitelist +ai.sol.next"))
        assertTrue(joined.contains("cmd appops set ai.sol.next SYSTEM_ALERT_WINDOW allow"))
        assertTrue(joined.contains("cmd appops set ai.sol.next MANAGE_EXTERNAL_STORAGE allow"))
        assertTrue(joined.contains("cmd appops set ai.sol.next ACCESS_RESTRICTED_SETTINGS allow"))
        assertTrue(joined.contains("pm grant ai.sol.next android.permission.WRITE_SECURE_SETTINGS"))
        assertTrue(joined.contains("am set-standby-bucket ai.sol.next active"))
        assertTrue(joined.contains("dumpsys deviceidle whitelist +ai.sol.next"))
        assertFalse("must not mutate unrelated global DeviceConfig sync", joined.contains("device_config set_sync_disabled_for_tests"))
        assertFalse("must not mutate global ADB expiry automatically", joined.contains("adb_allowed_connection_time"))
        assertTrue(joined.contains("com.example.existing/.A11y:ai.sol.next/ai.sol.next.os.SolOsAccessibilityService"))
        // Must NEVER touch permissions stripped from codexMobile manifest
        for (stripped in listOf("ACCESS_FINE_LOCATION", "READ_CALENDAR", "READ_MEDIA_IMAGES")) {
            assertFalse("must not touch stripped permission $stripped", joined.contains(stripped))
        }
    }

    @Test fun codexMobileAutoAllShellSetupDetectsXiaomiOemSecurityBlock() {
        val report = SolRomAdapter.applyCodexMobileAutoAllShellSetupReportForPackage(
            pkg = "ai.sol.next",
            sdkInt = 35,
        ) { cmd ->
            when {
                cmd.startsWith("pm grant") ->
                    255 to "SecurityException: Neither user 2000 nor current process has android.permission.GRANT_RUNTIME_PERMISSIONS"
                cmd.startsWith("settings put") ->
                    255 to "java.lang.SecurityException: Permission denial: writing to settings requires:android.permission.WRITE_SECURE_SETTINGS"
                cmd.startsWith("settings get") -> 0 to ""
                else -> 0 to ""
            }
        }
        assertTrue(report.securityBlocked)
        assertTrue(report.summary.contains("USB 调试（安全设置）"))
    }

    @Test fun codexMobileAutoAllShellSetupIgnoresBenignUnrequestedPermissionErrors() {
        val report = SolRomAdapter.applyCodexMobileAutoAllShellSetupReportForPackage(
            pkg = "ai.sol.next",
            sdkInt = 35,
        ) { cmd ->
            when {
                cmd.contains("CALL_PHONE") ->
                    255 to "Operation not allowed: java.lang.SecurityException: Package ai.sol.next has not requested permission android.permission.CALL_PHONE"
                cmd.contains("WRITE_SECURE_SETTINGS") ->
                    255 to "java.lang.SecurityException: Permission android.permission.WRITE_SECURE_SETTINGS is not a changeable permission type"
                cmd.startsWith("settings get") -> 0 to ""
                else -> 0 to ""
            }
        }
        assertFalse(report.securityBlocked)
        assertFalse(report.summary.contains("安全设置拦截"))
    }
}
