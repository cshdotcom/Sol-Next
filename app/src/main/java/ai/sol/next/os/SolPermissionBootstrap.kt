/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.BuildConfig
import ai.sol.next.personal.SolNoticeListenerService
import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat

/**
 * Ultra-minimal, privacy-first permission inspector for Sol Next 9.0.1.
 *
 * Core launch permissions are strictly limited to ONLY 2 items:
 *  1. Microphone (`RECORD_AUDIO`) — real-time voice dialogue & commands
 *  2. Accessibility (`SolOsAccessibilityService`) — understanding the screen & executing actions
 *
 * All other permissions (AI Calls, Floating Ball, Battery Keep-Alive) are strictly optional & on-demand.
 * Zero SolIME keyboard, zero Default Digital Assistant takeover, zero Device Admin, zero Location/Camera/SMS!
 */
object SolPermissionBootstrap {
    private const val PREFS = "sol_next_perm_bootstrap"
    private const val KEY_AUTO_REQUESTED_VERSION = "auto_requested_version_code"
    private const val KEY_SPECIAL_PROMPT_DISMISSED_VERSION = "special_prompt_dismissed_version_code"

    data class LowLevelPermissionItem(
        val id: String,
        val title: String,
        val desc: String,
        val granted: Boolean,
        val actionLabel: String,
        val critical: Boolean = true,
    )

    data class PermissionAudit(
        val missingRuntimePermissions: List<String>,
        val specialItems: List<LowLevelPermissionItem>,
    ) {
        val totalRuntimeCount: Int get() = allRuntimePermissions().size
        val grantedRuntimeCount: Int get() = (totalRuntimeCount - missingRuntimePermissions.size).coerceAtLeast(0)
        val grantedSpecialCount: Int get() = specialItems.count { it.granted }
        val totalSpecialCount: Int get() = specialItems.size
        val missingCriticalSpecials: List<LowLevelPermissionItem>
            get() = specialItems.filter { it.critical && !it.granted }
        val allRuntimeGranted: Boolean get() = missingRuntimePermissions.isEmpty()
        val allSpecialGranted: Boolean get() = specialItems.all { it.granted }
    }

    enum class StartupGateStage {
        /** Stage 1: Account login is strictly required before using the app. Zero bypass. */
        LOGIN_REQUIRED,
        /** Stage 2: Mandatory system permissions must be granted after login before entering workspace. */
        PERMISSIONS_REQUIRED,
        /** Stage 3: Signed in AND permissions satisfied -> workspace unlocked. */
        READY,
    }

    /**
     * Pure deterministic startup gate policy enforcing account sign-in before workspace access,
     * honoring explicit user completion/skip of optional onboarding permissions, and preserving
     * Chinese OEM ROM anti-nag protection when Accessibility is killed on swipe-away.
     */
    @JvmOverloads
    fun evaluateStartupGate(
        isSignedIn: Boolean,
        runtimeStepGranted: Boolean,
        accessibilityGranted: Boolean,
        overlayGranted: Boolean,
        batteryGranted: Boolean,
        wirelessConnected: Boolean,
        isHarmonySystem: Boolean,
        mandatoryPermissionsVerifiedOnce: Boolean,
        wirelessDeferredAfterMandatory: Boolean,
        onboardingCompletedOnce: Boolean = false,
    ): StartupGateStage {
        if (!isSignedIn) return StartupGateStage.LOGIN_REQUIRED
        if (onboardingCompletedOnce) return StartupGateStage.READY

        val mandatoryGrantedNow = runtimeStepGranted && accessibilityGranted && overlayGranted && batteryGranted
        // Once the user genuinely completed ALL mandatory permissions at least once (never skipped!),
        // tolerate Chinese OEM ROMs (MIUI/HyperOS/ColorOS/OriginOS) killing ONLY Accessibility on app exit
        // so reopening the app never traps them in an infinite accessibility nag loop while Guardian self-heals.
        val oemAccessibilityOnlyDropped = mandatoryPermissionsVerifiedOnce &&
            runtimeStepGranted && overlayGranted && batteryGranted
        val mandatorySatisfied = mandatoryGrantedNow || oemAccessibilityOnlyDropped
        val wirelessSatisfied = isHarmonySystem || wirelessConnected || wirelessDeferredAfterMandatory

        return if (mandatorySatisfied && wirelessSatisfied) {
            StartupGateStage.READY
        } else {
            StartupGateStage.PERMISSIONS_REQUIRED
        }
    }

    /**
     * Pure deterministic check for permanently-denied Android runtime permissions ("Don't ask again" / OS auto-block).
     * Returns `true` when [missingPermissions] is non-empty and EVERY missing permission has already been requested
     * before while `shouldShowRequestPermissionRationale` is `false` — indicating the Activity MUST redirect directly
     * to system App Info -> Permissions rather than firing a silent no-op dialog request.
     */
    fun shouldRedirectToAppSettings(
        missingPermissions: List<String>,
        requestedBefore: Set<String>,
        shouldShowRationale: (String) -> Boolean,
    ): Boolean {
        if (missingPermissions.isEmpty()) return false
        return missingPermissions.all { perm ->
            perm in requestedBefore && !shouldShowRationale(perm)
        }
    }

    /**
     * Unified workspace-access predicate shared across Compose root (`SolCanvasRoot`) and Activity/Widget/Tile/Voice
     * entry points: admits signed-in account users, active Trial/Charity quota users, BYOK API key users, AND
     * user-configured/selected local/LAN model users identically (never counting untouched bundled localhost templates).
     */
    fun hasWorkspaceAccess(app: ai.sol.next.SolNextApp): Boolean {
        if (app.auth.isSignedIn) return true
        val trialState = runCatching { app.trialGateway.state.value }.getOrNull()
        if (trialState != null && trialState.signedIn) {
            val gatewayRem = trialState.remainingYuan.toDoubleOrNull()
                ?: trialState.totalRemainingYuan.toDoubleOrNull()
                ?: 0.0
            val hasGatewayToken = trialState.channelMode == "gateway" &&
                trialState.sessionToken.isNotBlank() &&
                !trialState.shadowReviewPending &&
                gatewayRem > 0.005
            val hasCharityQuota = trialState.channelMode == "account_charity" && app.hasBuiltInCharityQuotaAvailable()
            val hasLegacyToken = trialState.channelMode != "gateway" &&
                trialState.channelMode != "account_charity" &&
                trialState.sessionToken.isNotBlank()
            if (hasGatewayToken || hasCharityQuota || hasLegacyToken) return true
        }
        if (app.hasConfiguredModelApi()) return true
        if (app.settings.customModelProfiles.value.any {
                it.baseUrl.isNotBlank() &&
                    !ai.sol.next.superapp.SolCcSwitchStore.isPlaceholderEndpoint(it.baseUrl) &&
                    (it.apiKey.isNotBlank() || ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(it.baseUrl))
            }
        ) {
            return true
        }
        if (runCatching { app.ccSwitch.hasActiveConfiguredRoute() }.getOrDefault(false)) return true
        return false
    }

    /**
     * Single source of truth for external entrypoints (Widget / Tile / Intent voice trigger).
     * Aligned directly with [audit]: only core startup runtime permissions (Microphone) and critical
     * special permissions (Accessibility) gate launch — optional Call/Contacts/Notification/Overlay/Battery
     * permissions NEVER permanently block startup.
     */
    fun isStartupGatePassed(context: Context, app: ai.sol.next.SolNextApp): Boolean {
        val audit = audit(context)
        val runtimeStep = audit.allRuntimeGranted
        val a11y = audit.specialItems.firstOrNull { it.id == "a11y" }?.granted == true
        val overlayItem = audit.specialItems.firstOrNull { it.id == "overlay" }
        val batteryItem = audit.specialItems.firstOrNull { it.id == "battery" }
        val overlay = if (overlayItem?.critical == true) overlayItem.granted else true
        val battery = if (batteryItem?.critical == true) batteryItem.granted else true
        return evaluateStartupGate(
            isSignedIn = hasWorkspaceAccess(app),
            runtimeStepGranted = runtimeStep,
            accessibilityGranted = a11y,
            overlayGranted = overlay,
            batteryGranted = battery,
            wirelessConnected = app.bgHelper.connected.value,
            isHarmonySystem = app.isHarmonyEdition,
            mandatoryPermissionsVerifiedOnce = app.settings.mandatoryPermsVerified.value,
            wirelessDeferredAfterMandatory = app.settings.onboardingWirelessSkipped.value,
            onboardingCompletedOnce = app.settings.onboardingCompletedOnce.value,
        ) == StartupGateStage.READY
    }

    data class StartupReadiness(
        val bgHelperReady: Boolean,
        val runtimeReady: Boolean,
        val specialsReady: Boolean,
        val completedCount: Int,
        val totalCount: Int,
        val nextMissingSpecial: LowLevelPermissionItem?,
    ) {
        /** Core onboarding completes ONLY once Microphone + Accessibility are BOTH granted! */
        val allReady: Boolean get() = runtimeReady && specialsReady
        val missingCount: Int get() = (totalCount - completedCount).coerceAtLeast(0)
    }

    fun evaluateStartupReadiness(
        bgHelperConnected: Boolean,
        audit: PermissionAudit,
        localVirtualScreenActive: Boolean = false,
    ): StartupReadiness {
        val runtimeReady = audit.allRuntimeGranted // Microphone granted
        val a11yItem = audit.specialItems.firstOrNull { it.id == "a11y" }
        val a11yReady = a11yItem?.granted == true
        val done = (if (runtimeReady) 1 else 0) + (if (a11yReady) 1 else 0)
        return StartupReadiness(
            bgHelperReady = bgHelperConnected || localVirtualScreenActive,
            runtimeReady = runtimeReady,
            specialsReady = a11yReady,
            completedCount = done,
            totalCount = 2,
            nextMissingSpecial = a11yItem?.takeIf { !it.granted },
        )
    }

    /** Core runtime permissions required on startup: strictly Microphone ONLY! */
    fun allRuntimePermissions(): List<String> = listOf(Manifest.permission.RECORD_AUDIO)

    /** Full-power runtime permissions guided in Step 1 of first-launch onboarding (Mic + Notifications + AI Phone/Contacts). */
    fun onboardingRuntimePermissions(): List<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
        addAll(callRuntimePermissions())
    }

    /** On-demand runtime permissions requested ONLY when the user explicitly uses AI Phone Calls. */
    fun callRuntimePermissions(): List<String> = buildList {
        add(Manifest.permission.CALL_PHONE)
        add(Manifest.permission.READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            add(Manifest.permission.ANSWER_PHONE_CALLS)
        }
        add(Manifest.permission.READ_CONTACTS)
    }

    /**
     * On-demand runtime permissions for Wireless ADB & LAN/mDNS discovery across Android 10–17:
     * - Android 13+ (`API 33+`): `POST_NOTIFICATIONS` for zero-switch pairing code input.
     * - Android 17+ (`API 37+`): `ACCESS_LOCAL_NETWORK` for mDNS/NSD port discovery.
     */
    fun wirelessAdbRuntimePermissions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> = buildList {
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (SolAndroid17Compat.requiresLocalNetworkPermission(sdkInt)) {
            add(SolAndroid17Compat.PERMISSION_ACCESS_LOCAL_NETWORK)
        }
    }

    fun missingWirelessAdbPermissions(context: Context): List<String> =
        wirelessAdbRuntimePermissions().filter { perm ->
            ContextCompat.checkSelfPermission(context, perm) != PackageManager.PERMISSION_GRANTED
        }

    fun hasLocalNetworkPermission(context: Context): Boolean =
        SolAndroid17Compat.hasLocalNetworkPermission(context)

    fun missingRuntimePermissions(context: Context): List<String> =
        allRuntimePermissions().filter { perm ->
            ContextCompat.checkSelfPermission(context, perm) != PackageManager.PERMISSION_GRANTED
        }

    fun missingOnboardingRuntimePermissions(context: Context): List<String> =
        onboardingRuntimePermissions().filter { perm ->
            ContextCompat.checkSelfPermission(context, perm) != PackageManager.PERMISSION_GRANTED
        }

    fun hasNotificationPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun missingCallPermissions(context: Context): List<String> =
        callRuntimePermissions().filter { perm ->
            ContextCompat.checkSelfPermission(context, perm) != PackageManager.PERMISSION_GRANTED
        }

    fun hasMicrophonePermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun hasUsageStatsPermission(context: Context): Boolean = false

    fun hasDndPolicyAccess(context: Context): Boolean = false

    fun hasOverlayPermission(context: Context): Boolean = runCatching {
        Settings.canDrawOverlays(context)
    }.getOrDefault(false)

    fun hasBatteryOptimizationIgnored(context: Context): Boolean = runCatching {
        context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
    }.getOrDefault(false)

    fun hasInstallPackagesPermission(context: Context): Boolean = runCatching {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()
    }.getOrDefault(false)

    fun hasAccessibilityEnabled(context: Context): Boolean {
        if (SolOsAccessibilityService.connected.value) return true
        val pkg = context.packageName
        val cls = SolOsAccessibilityService::class.java.name
        val shortName = "$pkg/.os.SolOsAccessibilityService"
        val fullName = "$pkg/$cls"
        val viaManager = runCatching {
            val am = context.getSystemService(AccessibilityManager::class.java)
            am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?.any { it.resolveInfo?.serviceInfo?.packageName == pkg } == true
        }.getOrDefault(false)
        if (viaManager) return true
        return runCatching {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
            enabled.split(':').any { token ->
                token.equals(fullName, ignoreCase = true) ||
                    token.equals(shortName, ignoreCase = true) ||
                    token.startsWith("$pkg/")
            }
        }.getOrDefault(false)
    }

    fun hasNotificationListenerEnabled(context: Context): Boolean {
        if (SolNoticeListenerService.connected.value) return true
        val pkg = context.packageName
        val enabledInSettings = runCatching {
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners",
            ).orEmpty()
            flat.split(':').any { token ->
                val cn = ComponentName.unflattenFromString(token)
                cn?.packageName == pkg || token.startsWith("$pkg/")
            }
        }.getOrDefault(false)
        if (enabledInSettings) {
            runCatching {
                NotificationListenerService.requestRebind(
                    ComponentName(context.applicationContext, SolNoticeListenerService::class.java),
                )
            }
        }
        return enabledInSettings
    }

    fun openAppPermissionsSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    fun audit(context: Context): PermissionAudit {
        val missingRuntime = missingRuntimePermissions(context)
        val a11y = hasAccessibilityEnabled(context)
        val overlay = hasOverlayPermission(context)
        val battery = hasBatteryOptimizationIgnored(context)

        val specials = listOf(
            LowLevelPermissionItem(
                id = "a11y",
                title = "辅助操控（无障碍服务）",
                desc = if (a11y) "已开启 · 可理解界面并自动完成操作" else "用于理解当前界面并代你点击、滑动与输入",
                granted = a11y,
                actionLabel = if (a11y) "已开启" else "去开启",
                critical = true,
            ),
            LowLevelPermissionItem(
                id = "overlay",
                title = "悬浮球（可选）",
                desc = if (overlay) "已开启 · 可在其他应用上方随时呼出或停止" else "需要跨应用悬浮控制时再按需开启",
                granted = overlay,
                actionLabel = if (overlay) "已开启" else "去开启",
                critical = false,
            ),
            LowLevelPermissionItem(
                id = "battery",
                title = "后台保活（可选）",
                desc = if (battery) "已开启 · 切换应用时任务更稳定" else "减少切后台时任务被系统暂停",
                granted = battery,
                actionLabel = if (battery) "已开启" else "去开启",
                critical = false,
            ),
        )
        return PermissionAudit(missingRuntime, specials)
    }

    /** Never carpet-bomb runtime popups before the calm onboarding screen explains why! */
    fun shouldAutoRequestRuntimeOnLaunch(context: Context): Boolean = false

    fun markAutoRuntimeRequested(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_AUTO_REQUESTED_VERSION, BuildConfig.VERSION_CODE)
            .apply()
    }

    fun shouldShowSpecialWizardBanner(context: Context): Boolean = false

    fun dismissSpecialWizardBanner(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_SPECIAL_PROMPT_DISMISSED_VERSION, BuildConfig.VERSION_CODE)
            .apply()
    }

    fun intentForSpecial(context: Context, id: String): Intent? {
        val pkgUri = Uri.parse("package:${context.packageName}")
        return when (id) {
            "battery" -> {
                val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri)
                if (direct.resolveActivity(context.packageManager) != null) direct
                else Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            }
            "a11y" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "notice" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri)
            "install" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkgUri)
            } else null
            else -> null
        }
    }

    fun launchSpecialPermission(context: Context, id: String, launchForResult: ((Intent) -> Unit)? = null) {
        val intent = intentForSpecial(context, id) ?: return
        runCatching {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure {
            if (id == "battery") {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            }
        }
    }
}
