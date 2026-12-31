/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.BuildConfig
import ai.sol.next.core.graph.CodexCapability
import ai.sol.next.core.graph.SolSystemReadIntent
import ai.sol.next.core.graph.UnifiedInput
import ai.sol.next.personal.SolNoticeListenerService
import ai.sol.next.os.SolPermissionGuardian.AccessibilityHealth
import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AppOpsManager
import android.app.NotificationManager
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat

/** Separate workspace access from the permissions each device feature needs. */
object SolPermissionBootstrap {
    private const val PREFS = "sol_next_perm_bootstrap"
    private const val KEY_AUTO_REQUESTED_VERSION = "auto_requested_version_code"
    private const val KEY_SPECIAL_PROMPT_DISMISSED_VERSION = "special_prompt_dismissed_version_code"

    /** Keep the existing Sol Next onboarding contract for other application IDs. */
    internal fun permissionsOnDemand(applicationId: String = BuildConfig.APPLICATION_ID): Boolean =
        applicationId == "ai.sol.next.aurora" || (applicationId == BuildConfig.APPLICATION_ID && BuildConfig.SOL_CODEX_MOBILE)

    /** Called only for a new task, after chat, CLI, attachments and in-flight replies have routed. */
    internal fun requestsScreenControl(text: String, installed: Set<String>): Boolean {
        if (text.startsWith('/') || SolSystemReadIntent.parse(text) != null) return false
        val lane = CodexCapability.route(text)
        if (lane == CodexCapability.Lane.CODE || lane == CodexCapability.Lane.PLAN ||
            lane == CodexCapability.Lane.EXTENSION) return false
        return UnifiedInput.route(text, installed = installed) == UnifiedInput.Route.TASK
    }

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
        /** Legacy editions can present their guided device setup before the workspace. */
        PERMISSIONS_REQUIRED,
        MODEL_REQUIRED,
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
        onDemand: Boolean = permissionsOnDemand(),
    ): StartupGateStage {
        if (!isSignedIn) return StartupGateStage.LOGIN_REQUIRED
        if (onDemand || onboardingCompletedOnce) return StartupGateStage.READY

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
     * Background entries and the floating capsule must respect the mobile sign-in
     * and initial device review even when a model or trial is already configured.
     * Other editions retain their model-based access policy.
     */
    fun hasWorkspaceAccess(app: ai.sol.next.SolNextApp): Boolean {
        if (BuildConfig.SOL_CODEX_MOBILE) {
            val uid = app.auth.account.value?.uid.orEmpty()
            return uid.isNotBlank() && app.settings.onboardingCompletedOnce.value &&
                app.settings.modelReviewOwner.value == ai.sol.next.settings.SolSettingsStore.modelReviewId(uid) &&
                mobileChatModel(app).isNotEmpty()
        }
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

    /** The mobile client always has a real account and a first-run permission review.
     * Individual system grants remain optional and are checked by the feature that uses them. */
    /** Resolve the same route as the mobile app-server, without contacting a provider. */
    internal fun mobileChatModel(app: ai.sol.next.SolNextApp): String {
        if (app.settings.usesCodexSubscription(app.auth.account.value?.uid.orEmpty())) {
            return ai.sol.next.bridge.OfficialCodex.CHATGPT
        }
        app.activeManagedModel()?.let { return ai.sol.next.auth.SolModelServiceProtocol.CLI_MODEL }
        val route = runCatching { app.resolvePrimaryRouteSnapshot() }.getOrNull() ?: return ""
        return route.model.trim().takeIf { model ->
            model.isNotBlank() && model.none { it.isISOControl() } &&
                !ai.sol.next.superapp.SolCcSwitchStore.isPlaceholderEndpoint(route.baseUrl) &&
                (route.apiKey.isNotBlank() || route.allowKeylessLocal) &&
                ai.sol.next.core.net.SolProviderGateway.isAllowedDeepSeekModel(model, route.baseUrl, route.isBuiltInCharity)
        }.orEmpty()
    }

    internal fun mobileStage(signedIn: Boolean, reviewed: Boolean, modelReady: Boolean): StartupGateStage = when {
        !signedIn -> StartupGateStage.LOGIN_REQUIRED
        !reviewed -> StartupGateStage.PERMISSIONS_REQUIRED
        !modelReady -> StartupGateStage.MODEL_REQUIRED
        else -> StartupGateStage.READY
    }

    fun isStartupGatePassed(context: Context, app: ai.sol.next.SolNextApp): Boolean {
        if (BuildConfig.SOL_CODEX_MOBILE || permissionsOnDemand()) return hasWorkspaceAccess(app)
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
        /** The voice and accessibility features are both available. */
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

    /** Runtime permission measured by the microphone row in the feature audit. */
    fun allRuntimePermissions(): List<String> = listOf(Manifest.permission.RECORD_AUDIO)

    /** Also used by the microphone row. Never bundle other features into that button in Aurora. */
    fun onboardingRuntimePermissions(
        sdkInt: Int = Build.VERSION.SDK_INT,
        onDemand: Boolean = permissionsOnDemand(),
    ): List<String> = buildList {
        addAll(allRuntimePermissions())
        if (onDemand) return@buildList
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
        addAll(callRuntimePermissions(sdkInt, onDemand))
    }

    /** Complete list of declared runtime permissions eligible for 1-tap uid=2000 `pm grant`. */
    fun fullShellGrantableRuntimePermissions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.CALL_PHONE)
        add(Manifest.permission.READ_PHONE_STATE)
        add(Manifest.permission.READ_CONTACTS)
        add(Manifest.permission.READ_CALENDAR)
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (sdkInt >= Build.VERSION_CODES.O) {
            add(Manifest.permission.ANSWER_PHONE_CALLS)
        }
        if (sdkInt >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
            add(Manifest.permission.READ_MEDIA_IMAGES)
            add(Manifest.permission.READ_MEDIA_VIDEO)
            add(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (SolAndroid17Compat.requiresLocalNetworkPermission(sdkInt)) {
            add(SolAndroid17Compat.PERMISSION_ACCESS_LOCAL_NETWORK)
        }
        add(Manifest.permission.WRITE_SECURE_SETTINGS)
    }.distinct()

    /** On-demand runtime permissions requested ONLY when the user explicitly uses AI Phone Calls. */
    fun callRuntimePermissions(
        sdkInt: Int = Build.VERSION.SDK_INT,
        onDemand: Boolean = permissionsOnDemand(),
    ): List<String> = buildList {
        add(Manifest.permission.CALL_PHONE)
        add(Manifest.permission.READ_PHONE_STATE)
        if (sdkInt >= Build.VERSION_CODES.O) {
            add(Manifest.permission.ANSWER_PHONE_CALLS)
        }
        if (!onDemand) add(Manifest.permission.READ_CONTACTS)
    }

    /**
     * On-demand runtime permissions for Wireless ADB & LAN/mDNS discovery across Android 10–17:
     * - Android 13+ (`API 33+`): `POST_NOTIFICATIONS` for zero-switch pairing code input.
     * - Android 17+ (`API 37+`): `ACCESS_LOCAL_NETWORK` for mDNS/NSD port discovery.
     */
    fun wirelessAdbRuntimePermissions(
        sdkInt: Int = Build.VERSION.SDK_INT,
        notificationInput: Boolean = true,
    ): List<String> = buildList {
        if (notificationInput && sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (SolAndroid17Compat.requiresLocalNetworkPermission(sdkInt)) {
            add(SolAndroid17Compat.PERMISSION_ACCESS_LOCAL_NETWORK)
        }
    }

    fun missingWirelessAdbPermissions(context: Context): List<String> =
        wirelessAdbRuntimePermissions(
            notificationInput = !permissionsOnDemand() || !SolOsAccessibilityService.connected.value,
        ).filter { perm ->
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

    fun hasManageAllFilesPermission(context: Context): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
    }.getOrDefault(false)

    fun hasWriteSettingsPermission(context: Context): Boolean = runCatching {
        Settings.System.canWrite(context)
    }.getOrDefault(false)

    fun hasUsageStatsPermission(context: Context): Boolean = runCatching {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        }
        if (mode == AppOpsManager.MODE_ALLOWED) return true
        if (mode == AppOpsManager.MODE_DEFAULT) {
            return ContextCompat.checkSelfPermission(context, Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED
        }
        false
    }.getOrDefault(false)

    fun hasDndPolicyAccess(context: Context): Boolean = runCatching {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm?.isNotificationPolicyAccessGranted == true
    }.getOrDefault(false)

    fun hasDeviceAdminEnabled(context: Context): Boolean = SolDeviceAdminReceiver.isActive(context)

    fun hasWriteSecureSettingsPermission(context: Context): Boolean = runCatching {
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    data class SystemManagementAudit(
        val items: List<LowLevelPermissionItem>,
        val hasWriteSecureSettings: Boolean,
    ) {
        val grantedCount: Int get() = items.count { it.granted }
        val totalCount: Int get() = items.size
        val missingItems: List<LowLevelPermissionItem> get() = items.filter { !it.granted }
        val allGranted: Boolean get() = items.all { it.granted }
    }

    /** Full Android low-level system management permission inventory powering Sol Next's OS capabilities. */
    fun systemManagementAudit(context: Context): SystemManagementAudit {
        val a11y = accessibilityHealth(context)
        val allFiles = hasManageAllFilesPermission(context)
        val deviceAdmin = hasDeviceAdminEnabled(context)
        val writeSettings = hasWriteSettingsPermission(context)
        val usageStats = hasUsageStatsPermission(context)
        val dndPolicy = hasDndPolicyAccess(context)
        val overlay = hasOverlayPermission(context)
        val battery = hasBatteryOptimizationIgnored(context)
        val installPkgs = hasInstallPackagesPermission(context)
        val noticeListener = hasNotificationListenerEnabled(context)
        val writeSecure = hasWriteSecureSettingsPermission(context)

        val items = listOf(
            accessibilityItem(a11y, "跨应用无障碍驱动"),
            LowLevelPermissionItem(
                id = "all_files",
                title = "所有文件管理权限（全盘读写）",
                desc = if (allFiles) "已开启 · ${ai.sol.next.agentDisplayName} CLI 与内置 Termux 可直读写 /sdcard 全盘文件" else "允许 ${ai.sol.next.agentDisplayName} CLI 与 Termux 直接读写下载、文档与相册文件",
                granted = allFiles,
                actionLabel = if (allFiles) "已开启" else "去授权",
                critical = false,
            ),
            LowLevelPermissionItem(
                id = "device_admin",
                title = "系统设备管理器权限",
                desc = if (deviceAdmin) "已激活 · 原生一键锁屏与高级防杀保活已启用" else "解锁免 ADB 原生硬件锁屏与系统级防杀保活（不含清除数据策略）",
                granted = deviceAdmin,
                actionLabel = if (deviceAdmin) "已激活" else "去激活",
                critical = false,
            ),
            LowLevelPermissionItem(
                id = "write_settings",
                title = "修改系统设置权限",
                desc = if (writeSettings) "已开启 · 免 ADB 直接调节亮度、息屏与自动旋转" else "允许免 ADB 原生修改屏幕亮度、自动旋转与息屏时长",
                granted = writeSettings,
                actionLabel = if (writeSettings) "已开启" else "去开启",
                critical = false,
            ),
            LowLevelPermissionItem(
                id = "usage_stats",
                title = "应用使用情况访问权限",
                desc = if (usageStats) "已开启 · ${ai.sol.next.agentDisplayName} 规划师与执行内核可实时感知活跃应用" else "用于毫秒级识别前台与近期活跃应用，显著提高规划与纠偏准确率",
                granted = usageStats,
                actionLabel = if (usageStats) "已开启" else "去授权",
                critical = false,
            ),
            LowLevelPermissionItem(
                id = "dnd_policy",
                title = "勿扰模式系统管理权限",
                desc = if (dndPolicy) "已开启 · 免 ADB 原生切换静音与免打扰模式" else "允许免 ADB 原生开关勿扰模式并避免静音调音被系统拦截",
                granted = dndPolicy,
                actionLabel = if (dndPolicy) "已开启" else "去开启",
                critical = false,
            ),
            LowLevelPermissionItem(
                id = "overlay",
                title = "跨应用悬浮窗权限",
                desc = if (overlay) "已开启 · 虚拟屏浮窗与悬浮操控随时可用" else "支持后台虚拟屏画中画与跨应用一键接管/暂停",
                granted = overlay,
                actionLabel = if (overlay) "已开启" else "去开启",
                critical = false,
            ),
            LowLevelPermissionItem(
                id = "battery",
                title = "忽略电池优化（后台保活）",
                desc = if (battery) "已开启 · 长任务与虚拟屏后台持续稳定运行" else "防止系统休眠挂起后台虚拟屏与 ${ai.sol.next.agentDisplayName} CLI 工作流",
                granted = battery,
                actionLabel = if (battery) "已开启" else "去开启",
                critical = false,
            ),
            LowLevelPermissionItem(
                id = "install",
                title = "允许安装应用（自动补齐缺失 App）",
                desc = if (installPkgs) "已开启 · OTA 升级与缺失应用安装流程畅通" else "用于应用内自动更新与任务缺 App 时的顺畅安装闭环",
                granted = installPkgs,
                actionLabel = if (installPkgs) "已开启" else "去开启",
                critical = false,
            ),
            LowLevelPermissionItem(
                id = "notice",
                title = "系统通知读取与快捷回复",
                desc = if (noticeListener) "已开启 · 通知栏直读、验证码直取与零界面回复" else "允许 15ms 零界面直读验证码与通知栏消息回复",
                granted = noticeListener,
                actionLabel = if (noticeListener) "已开启" else "去授权",
                critical = false,
            ),
        )
        return SystemManagementAudit(items = items, hasWriteSecureSettings = writeSecure)
    }

    /**
     * Pure deterministic next-step selector for the non-ADB 1-tap auto-advancing permission wizard:
     * picks the first missing system-management permission that has NOT already been visited in this
     * cascade session so declining a permission advances cleanly without ever looping.
     */
    fun nextOneTapCascadeStep(
        missingSpecialIds: List<String>,
        visitedSpecialIds: Set<String>,
    ): String? = missingSpecialIds.firstOrNull { it !in visitedSpecialIds }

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

    /**
     * Returns the persisted system switch state without treating a live service
     * connection as a substitute. This distinction lets the UI explain the
     * common OEM state where Android shows the switch as enabled while the
     * service process has already been disconnected.
     */
    fun isAccessibilityConfigured(context: Context): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return cachedGuard(context).accessibilityConfigured
        val pkg = context.packageName
        val cls = SolOsAccessibilityService::class.java.name
        // Android may still list a bound service for a short time after the switch was disabled.
        val settings = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        }.getOrNull()
        if (settings != null) return containsAccessibilityService(settings, pkg, cls)
        return runCatching {
            val am = context.getSystemService(AccessibilityManager::class.java)
            am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?.any {
                    val info = it.resolveInfo?.serviceInfo
                    info?.packageName == pkg && info.name == cls
                } == true
        }.getOrDefault(false)
    }

    internal fun containsAccessibilityService(settings: String, pkg: String, cls: String): Boolean {
        val full = "$pkg/$cls"
        val short = if (cls.startsWith("$pkg.")) "$pkg/${cls.removePrefix(pkg)}" else null
        return settings.splitToSequence(':').any { it == full || it == short }
    }

    private fun cachedGuard(context: Context) =
        (context.applicationContext as? ai.sol.next.SolNextApp)?.permissionGuardian?.state?.value
            ?: SolPermissionGuardian.GuardState()

    private fun accessibilityHealth(context: Context): AccessibilityHealth {
        val guard = cachedGuard(context)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return guard.healthWithLiveConnection(SolOsAccessibilityService.connected.value)
        }
        return guard.observeAccessibility(
            isAccessibilityConfigured(context), SolOsAccessibilityService.connected.value,
        ).accessibilityHealth
    }

    fun hasAccessibilityEnabled(context: Context): Boolean =
        accessibilityHealth(context) == AccessibilityHealth.READY

    internal fun accessibilityItem(health: AccessibilityHealth, title: String) = LowLevelPermissionItem(
        id = "a11y",
        title = title,
        desc = when (health) {
            AccessibilityHealth.CHECKING -> "正在检查无障碍服务"
            AccessibilityHealth.OFF -> "请在系统无障碍设置中开启本应用的服务，允许读取界面、点击和输入"
            AccessibilityHealth.CONNECTING -> "开关已开启，正在等待系统连接无障碍服务"
            AccessibilityHealth.DISCONNECTED -> "开关已开启，但服务未连接。请在无障碍设置中关闭再开启本应用的服务"
            AccessibilityHealth.READY -> "服务已连接，可读取界面、点击和输入"
        },
        granted = health == AccessibilityHealth.READY,
        actionLabel = when (health) {
            AccessibilityHealth.CHECKING -> "检查中"
            AccessibilityHealth.OFF -> "去开启"
            AccessibilityHealth.CONNECTING -> "连接中"
            AccessibilityHealth.DISCONNECTED -> "去重连"
            AccessibilityHealth.READY -> "已连接"
        },
    )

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
        val a11y = accessibilityHealth(context)
        val overlay = hasOverlayPermission(context)
        val battery = hasBatteryOptimizationIgnored(context)

        val specials = listOf(
            accessibilityItem(a11y, "辅助操控（无障碍服务）"),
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
            "a11y" -> {
                val cn = ComponentName(context.packageName, SolOsAccessibilityService::class.java.name).flattenToString()
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    putExtra(":settings:fragment_args_key", cn)
                    putExtra(
                        ":settings:show_fragment_args",
                        android.os.Bundle().apply { putString(":settings:fragment_args_key", cn) },
                    )
                }
            }
            "notifications" -> notificationSettings(context)
            "promoted_notifications" -> if (Build.VERSION.SDK_INT >= 36) {
                Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            } else null
            "exact_alarm" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkgUri)
            } else null
            "notice" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                        ComponentName(context, SolNoticeListenerService::class.java).flattenToString())
            } else Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri)
            "install" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkgUri)
            } else null
            "all_files" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val direct = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkgUri)
                if (direct.resolveActivity(context.packageManager) != null) direct
                else Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
            }
            "write_settings" -> Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, pkgUri)
            "usage_stats" -> {
                val direct = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, pkgUri)
                if (direct.resolveActivity(context.packageManager) != null) direct
                else Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            }
            "dnd_policy" -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            "device_admin" -> SolDeviceAdminReceiver.buildActivationIntent(context)
            else -> null
        }
    }

    private fun notificationSettings(context: Context) = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)

    private fun specialDestinations(context: Context, id: String): List<Intent> = buildList {
        runCatching { intentForSpecial(context, id) }.getOrNull()?.let { add(it) }
        when (id) {
            "battery" -> add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            "all_files" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                add(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            "usage_stats" -> add(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            "notice" -> add(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            "a11y" -> add(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            "overlay" -> add(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            "write_settings" -> add(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS))
            "install" -> add(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES))
            "promoted_notifications" -> if (Build.VERSION.SDK_INT >= 36) add(notificationSettings(context))
            "exact_alarm" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                add(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM))
        }
    }.distinctBy { Triple(it.action, it.dataString, it.extras != null) }

    internal fun hasSpecialDestination(context: Context, id: String): Boolean =
        specialDestinations(context, id).any { intent ->
            intent.action != Settings.ACTION_APPLICATION_DETAILS_SETTINGS &&
                runCatching { intent.resolveActivity(context.packageManager) != null }.getOrDefault(false)
        }

    /** True means a relevant settings page opened. The caller must reread the actual grant. */
    fun launchSpecialPermission(
        context: Context, id: String, launchForResult: ((Intent) -> Unit)? = null,
    ): Boolean {
        val destinations = specialDestinations(context, id)
        if (destinations.isEmpty()) return false
        for (intent in destinations) {
            val opened = runCatching {
                if (launchForResult != null) launchForResult(intent)
                else context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
            if (opened) return intent.action != Settings.ACTION_APPLICATION_DETAILS_SETTINGS
        }
        openAppPermissionsSettings(context)
        return false
    }
}
