// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import ai.sol.next.BuildConfig
import ai.sol.next.personal.SolNoticeListenerService
import android.Manifest.permission as P
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import androidx.annotation.WorkerThread
import androidx.core.content.ContextCompat

internal data class MobilePermissionEntry(
    val id: String,
    val granted: Boolean,
    val permissions: List<String> = emptyList(),
    val partial: Boolean = false,
)

/** Read the installed edition, including manifest merger removals and platform maxSdk filtering.
 * Inventory is read-only. A row is never itself an instruction to request a grant. */
internal object MobilePermissionInventory {
    /**
     * Minimal set of permissions genuinely needed by Codex Go (`SOL_CODEX_MOBILE`) for
     * Accessibility-assisted auto-pairing, Skydive virtual-screen acceleration, background keepalive,
     * and Android 17+ local-network mDNS discovery. Optional capabilities (`microphone`, `overlay`,
     * `install`) remain strictly on-demand when the user explicitly triggers them.
     */
    internal val codexMobileGuidedIds: Set<String> = setOf("a11y", "notifications", "battery", "local_network")

    internal fun filterGuidedForCodexMobile(entries: List<MobilePermissionEntry>): List<MobilePermissionEntry> =
        entries.filter { it.id in codexMobileGuidedIds }

    internal data class Device(
        val sdk: Int,
        val microphone: Boolean,
        val bluetooth: Boolean,
        val telephony: Boolean,
        val voiceCalling: Boolean,
        val admin: Boolean,
        val location: Boolean,
        val camera: Boolean,
    )

    @Suppress("DEPRECATION")
    @WorkerThread
    fun inspect(context: Context, full: Boolean = false): List<MobilePermissionEntry> {
        val app = context.applicationContext ?: context
        val pm = app.packageManager
        val pkg = runCatching {
            pm.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS or
                PackageManager.GET_RECEIVERS or PackageManager.GET_SERVICES)
        }.getOrNull() ?: return emptyList()
        val declared = pkg.requestedPermissions.orEmpty().toSet()
        val sdk = Build.VERSION.SDK_INT
        fun has(feature: String) = runCatching { pm.hasSystemFeature(feature) }.getOrDefault(false)
        val phone = has(PackageManager.FEATURE_TELEPHONY)
        val device = Device(
            sdk, has(PackageManager.FEATURE_MICROPHONE),
            has(PackageManager.FEATURE_BLUETOOTH) || has(PackageManager.FEATURE_BLUETOOTH_LE),
            phone, if (sdk >= 33) has(PackageManager.FEATURE_TELEPHONY_CALLING) else phone,
            has(PackageManager.FEATURE_DEVICE_ADMIN), has(PackageManager.FEATURE_LOCATION),
            has(PackageManager.FEATURE_CAMERA_ANY),
        )
        val services = pkg.services.orEmpty().filter { it.enabled }.map { it.name }.toSet()
        val components = buildSet {
            if (SolOsAccessibilityService::class.java.name in services) add("a11y")
            if (SolNoticeListenerService::class.java.name in services) add("notice")
            if (pkg.receivers.orEmpty().any { it.enabled && it.name == SolDeviceAdminReceiver::class.java.name })
                add("device_admin")
        }
        val nm = app.getSystemService(NotificationManager::class.java)
        val status = SolPermissionBootstrap
        val raw = entries(device, declared, components,
            notificationsEnabled = runCatching { nm?.areNotificationsEnabled() == true }.getOrDefault(false),
            grant = { name ->
                runCatching {
                    if (pm.getPermissionInfo(name, 0).protection != PermissionInfo.PROTECTION_DANGEROUS) null
                    else ContextCompat.checkSelfPermission(app, name) == PackageManager.PERMISSION_GRANTED
                }.getOrNull()
            },
            special = { id ->
                if (!status.hasSpecialDestination(app, id)) null else runCatching {
                    when (id) {
                        "notifications" -> nm?.areNotificationsEnabled()
                        "promoted_notifications" -> if (sdk >= 36) nm?.canPostPromotedNotifications() else null
                        "exact_alarm" -> if (sdk >= 31) app.getSystemService(AlarmManager::class.java)
                            ?.canScheduleExactAlarms() else null
                        "overlay" -> status.hasOverlayPermission(app)
                        "battery" -> status.hasBatteryOptimizationIgnored(app)
                        "install" -> status.hasInstallPackagesPermission(app)
                        "usage_stats" -> status.hasUsageStatsPermission(app)
                        "write_settings" -> status.hasWriteSettingsPermission(app)
                        "dnd_policy" -> status.hasDndPolicyAccess(app)
                        "all_files" -> status.hasManageAllFilesPermission(app)
                        "device_admin" -> status.hasDeviceAdminEnabled(app)
                        "a11y" -> status.hasAccessibilityEnabled(app)
                        "notice" -> nm?.isNotificationListenerAccessGranted(
                            ComponentName(app, SolNoticeListenerService::class.java))
                        else -> null
                    }
                }.getOrNull()
            })
        return if (BuildConfig.SOL_CODEX_MOBILE && !full) filterGuidedForCodexMobile(raw) else raw
    }

    /** null from a probe means there is no grantable permission or settings entry on this device. */
    internal fun entries(
        device: Device, declared: Set<String>, components: Set<String>, notificationsEnabled: Boolean,
        grant: (String) -> Boolean?, special: (String) -> Boolean?,
    ): List<MobilePermissionEntry> = buildList {
        val sdk = device.sdk
        fun runtime(id: String, vararg names: String, limited: String? = null) {
            val states = names.filter { it in declared }.mapNotNull { name ->
                grant(name)?.let { name to it }
            }
            if (states.isEmpty()) return
            val full = states.all { it.second }
            val request = states.map { it.first }.toMutableList()
            val selected = limited?.takeIf { it in declared }?.let { name ->
                grant(name)?.also { request.add(name) }
            }
            add(MobilePermissionEntry(id, full, request, !full && (selected == true || states.any { it.second })))
        }
        fun setting(id: String, name: String? = null) {
            if (name != null && name !in declared) return
            special(id)?.let { add(MobilePermissionEntry(id, it)) }
        }

        if ("a11y" in components) setting("a11y")
        setting("overlay", P.SYSTEM_ALERT_WINDOW)
        setting("battery", P.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
        if (sdk < 33) setting("notifications")
        else if (P.POST_NOTIFICATIONS in declared) {
            val post = grant(P.POST_NOTIFICATIONS)
            if (post == false) add(MobilePermissionEntry("notifications", false, listOf(P.POST_NOTIFICATIONS)))
            else if (post == true && notificationsEnabled)
                add(MobilePermissionEntry("notifications", true, listOf(P.POST_NOTIFICATIONS)))
            else setting("notifications")
        }
        if (sdk >= 36) setting("promoted_notifications", SolAndroid17Compat.PERMISSION_POST_PROMOTED_NOTIFICATIONS)
        if ("notice" in components) setting("notice")
        if (device.microphone) runtime("microphone", P.RECORD_AUDIO)
        if (sdk >= 37) runtime("local_network", SolAndroid17Compat.PERMISSION_ACCESS_LOCAL_NETWORK)
        if (sdk >= 31 && device.bluetooth)
            runtime("bluetooth", P.BLUETOOTH_CONNECT, P.BLUETOOTH_SCAN, P.BLUETOOTH_ADVERTISE)
        if (device.voiceCalling) runtime("call_phone", P.CALL_PHONE)
        if (device.telephony) runtime("phone_state", P.READ_PHONE_STATE)
        if (device.voiceCalling) runtime("answer_calls", P.ANSWER_PHONE_CALLS)
        runtime("contacts", P.READ_CONTACTS)
        runtime("calendar", P.READ_CALENDAR)
        if (device.camera) runtime("camera", P.CAMERA)
        if (device.location) runtime("location", P.ACCESS_COARSE_LOCATION, P.ACCESS_FINE_LOCATION)
        if (sdk >= 33) {
            runtime("media_visual", P.READ_MEDIA_IMAGES, P.READ_MEDIA_VIDEO,
                limited = if (sdk >= 34) P.READ_MEDIA_VISUAL_USER_SELECTED else null)
            runtime("media_audio", P.READ_MEDIA_AUDIO)
        } else runtime("storage", P.READ_EXTERNAL_STORAGE)
        if (sdk >= 30) setting("all_files", P.MANAGE_EXTERNAL_STORAGE)
        setting("install", P.REQUEST_INSTALL_PACKAGES)
        if (sdk >= 31) setting("exact_alarm", P.SCHEDULE_EXACT_ALARM)
        setting("write_settings", P.WRITE_SETTINGS)
        setting("usage_stats", P.PACKAGE_USAGE_STATS)
        setting("dnd_policy", P.ACCESS_NOTIFICATION_POLICY)
        if (device.admin && "device_admin" in components) setting("device_admin")
    }
}
