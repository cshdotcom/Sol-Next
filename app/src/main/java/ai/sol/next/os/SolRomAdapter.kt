/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.BuildConfig
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Authoritative ROM & Edition Adapter for:
 *  - **Xiaomi HyperOS 3 (Android 15/16 · MIUI/HyperOS)**: VirtualDisplay safe-flag profile,
 *    Digital Assistant hidden AOSP picker + Shell Role activator, PowerKeeper/Autostart/Background-Popup
 *    anti-kill Intents, Restricted Settings & USB Security Debugging guidance.
 *  - **Huawei HarmonyOS 3/4 & HarmonyOS NEXT (卓易通 / 兼容层)**: Zero-pairing ADB TCP `5555`
 *    classic RSA auth, Zero-ADB `MediaProjection` + Multi-Window Local Virtual Screen, Huawei
 *    SystemManager App-Launch/Battery/Overlay Intents, Shizuku auto-detection, non-blocking Gate.
 */
object SolRomAdapter {

    enum class RomFamily {
        HYPEROS_3,
        HARMONY_OS,
        AOSP_STANDARD,
    }

    data class RomProfile(
        val family: RomFamily,
        val displayName: String,
        val edition: String,
        val isHyperOs: Boolean,
        val isHarmonyOs: Boolean,
        val isHarmonyNextContainer: Boolean,
        val supportsWirelessPairingCode: Boolean,
        val preferCpuImageReader: Boolean,
        val preferHyperOsSafeVdFlags: Boolean,
        val digitalAssistantOftenLocked: Boolean,
    )

    private val sysPropGetMethod by lazy {
        runCatching {
            Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java, String::class.java)
        }.getOrNull()
    }

    private fun sysProp(key: String): String = runCatching {
        sysPropGetMethod?.invoke(null, key, "") as? String
    }.getOrNull().orEmpty().trim()

    private val cachedProfile: RomProfile by lazy { computeRomProfile() }

    fun detect(): RomProfile = cachedProfile

    private fun computeRomProfile(): RomProfile {
        val mfg = Build.MANUFACTURER.orEmpty().lowercase()
        val brand = Build.BRAND.orEmpty().lowercase()
        val display = Build.DISPLAY.orEmpty().lowercase()
        val fingerprint = Build.FINGERPRINT.orEmpty().lowercase()
        val miuiVer = sysProp("ro.miui.ui.version.name")
        val miuiCode = sysProp("ro.miui.ui.version.code")
        val hwPlatform = sysProp("hw_sc.build.platform.version")
        val ohosVer = sysProp("ro.build.ohos.version")
        val emuiApi = sysProp("ro.build.hw_emui_api_level")
        val oppoVer = sysProp("ro.build.version.opporom")
        val vivoVer = sysProp("ro.vivo.os.build.display.id")
        val edition = BuildConfig.SOL_EDITION.lowercase()

        val isHarmonyContainer = display.contains("droi") ||
            display.contains("easyabroad") ||
            fingerprint.contains("droi") ||
            sysProp("ro.droi.version").isNotEmpty() ||
            sysProp("persist.sys.ohos.container").isNotEmpty()

        val hwIsHarmony = hwPlatform.isNotEmpty() ||
            ohosVer.isNotEmpty() ||
            emuiApi.isNotEmpty() ||
            mfg.contains("huawei") ||
            brand.contains("huawei") ||
            isHarmonyContainer

        val hwIsHyperOs = miuiVer.isNotEmpty() ||
            miuiCode.isNotEmpty() ||
            mfg.contains("xiaomi") ||
            mfg.contains("redmi") ||
            mfg.contains("poco") ||
            brand.contains("xiaomi") ||
            brand.contains("redmi") ||
            brand.contains("poco")

        val isColorOs = oppoVer.isNotEmpty() ||
            mfg.contains("oppo") || mfg.contains("oneplus") || mfg.contains("realme") ||
            brand.contains("oppo") || brand.contains("oneplus") || brand.contains("realme")

        val isOriginOs = vivoVer.isNotEmpty() ||
            mfg.contains("vivo") || mfg.contains("iqoo") ||
            brand.contains("vivo") || brand.contains("iqoo")

        val family = when {
            hwIsHarmony -> RomFamily.HARMONY_OS
            hwIsHyperOs -> RomFamily.HYPEROS_3
            edition == "harmony" -> RomFamily.HARMONY_OS
            edition == "xiaomi" -> RomFamily.HYPEROS_3
            else -> RomFamily.AOSP_STANDARD
        }

        val label = when {
            isHarmonyContainer -> "鸿蒙 NEXT 兼容层 (卓易通/零无线调试)"
            hwIsHarmony && hwPlatform.isNotEmpty() -> "鸿蒙 HarmonyOS $hwPlatform"
            hwIsHarmony -> "鸿蒙 HarmonyOS / EMUI"
            hwIsHyperOs && miuiVer.isNotEmpty() -> "小米 HyperOS ($miuiVer)"
            hwIsHyperOs -> "小米 HyperOS 3"
            isColorOs -> "ColorOS / RealmeUI"
            isOriginOs -> "OriginOS (${vivoVer.ifEmpty { "vivo" }})"
            edition == "harmony" -> "鸿蒙 HarmonyOS 专版"
            edition == "xiaomi" -> "小米 HyperOS 3 专版"
            else -> "Android ${Build.VERSION.RELEASE}"
        }

        val isHyper = family == RomFamily.HYPEROS_3
        val isHarmony = family == RomFamily.HARMONY_OS
        // HarmonyOS 3/4 (Android 10-12 base) and HarmonyOS NEXT container have NO Android 11+ 6-digit pairing dialog
        val supportsPairing = !isHarmony || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !isHarmonyContainer && emuiApi.isEmpty())

        return RomProfile(
            family = family,
            displayName = label,
            edition = edition,
            isHyperOs = isHyper,
            isHarmonyOs = isHarmony,
            isHarmonyNextContainer = isHarmonyContainer,
            supportsWirelessPairingCode = supportsPairing,
            preferCpuImageReader = isHyper || isHarmony,
            preferHyperOsSafeVdFlags = isHyper,
            digitalAssistantOftenLocked = isHyper || isHarmony || isColorOs || isOriginOs,
        )
    }

    fun isShizukuInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
        true
    }.getOrDefault(false)

    private fun isMultiWindow(context: Context): Boolean {
        var cur = context
        while (cur is android.content.ContextWrapper) {
            if (cur is android.app.Activity) return cur.isInMultiWindowMode
            cur = cur.baseContext ?: break
        }
        return false
    }

    private fun tryStartAny(context: Context, intents: List<Intent>, clearTask: Boolean = true): Boolean {
        val flags = if (clearTask && !isMultiWindow(context)) {
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        } else {
            Intent.FLAG_ACTIVITY_NEW_TASK
        }
        for (intent in intents) {
            intent.addFlags(flags)
            val ok = runCatching {
                if (intent.resolveActivity(context.packageManager) != null) {
                    context.startActivity(intent)
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    // -------------------------------------------------------------------------
    // Xiaomi HyperOS 3 Dedicated Anti-Kill, Assistant & VirtualDisplay Helpers
    // -------------------------------------------------------------------------

    fun openHyperOsAutostart(context: Context): Boolean {
        val pkg = context.packageName
        return tryStartAny(
            context,
            listOf(
                Intent().setComponent(
                    ComponentName(
                        "com.miui.securitycenter",
                        "com.miui.permcenter.autostart.AutoStartManagementActivity",
                    ),
                ),
                Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")),
            ),
        )
    }

    fun openHyperOsBatteryNoLimit(context: Context): Boolean {
        val pkg = context.packageName
        val appLabel = runCatching {
            context.applicationInfo.loadLabel(context.packageManager).toString()
        }.getOrDefault("Sol Next")
        return tryStartAny(
            context,
            listOf(
                Intent().apply {
                    component = ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")
                    putExtra("package_name", pkg)
                    putExtra("package_label", appLabel)
                },
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$pkg")),
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")),
            ),
        )
    }

    fun openHyperOsBackgroundPopup(context: Context): Boolean {
        val pkg = context.packageName
        return tryStartAny(
            context,
            listOf(
                Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                    setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
                    putExtra("extra_pkgname", pkg)
                },
                Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                    putExtra("extra_pkgname", pkg)
                },
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")),
            ),
        )
    }

    fun openHyperOsAssistantPicker(context: Context): Boolean {
        return tryStartAny(
            context,
            listOf(
                // HyperOS 3 hides the top-level menu but keeps AOSP ManageAssistActivity & VOICE_INPUT_SETTINGS!
                Intent().setComponent(
                    ComponentName("com.android.settings", "com.android.settings.Settings\$ManageAssistActivity"),
                ),
                Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
                Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
                Intent(Settings.ACTION_SETTINGS),
            ),
        )
    }

    // -------------------------------------------------------------------------
    // Huawei HarmonyOS 3 / 4 / NEXT Anti-Kill & Permission Direct Openers
    // -------------------------------------------------------------------------

    fun openHarmonyAppLaunchManager(context: Context): Boolean {
        val pkg = context.packageName
        return tryStartAny(
            context,
            listOf(
                Intent().setComponent(
                    ComponentName(
                        "com.huawei.systemmanager",
                        "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity",
                    ),
                ),
                Intent().setComponent(
                    ComponentName(
                        "com.huawei.systemmanager",
                        "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
                    ),
                ),
                Intent().setComponent(
                    ComponentName(
                        "com.huawei.systemmanager",
                        "com.huawei.systemmanager.optimize.bootstart.BootStartActivity",
                    ),
                ),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")),
            ),
        )
    }

    fun openHarmonyBatteryProtect(context: Context): Boolean {
        val pkg = context.packageName
        return tryStartAny(
            context,
            listOf(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$pkg")),
                Intent().setComponent(
                    ComponentName(
                        "com.huawei.systemmanager",
                        "com.huawei.systemmanager.optimize.process.ProtectActivity",
                    ),
                ),
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")),
            ),
        )
    }

    fun openHarmonyOverlayManager(context: Context): Boolean {
        val pkg = context.packageName
        return tryStartAny(
            context,
            listOf(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$pkg")),
                Intent().setComponent(
                    ComponentName(
                        "com.huawei.systemmanager",
                        "com.huawei.systemmanager.addviewmonitor.AddViewMonitorActivity",
                    ),
                ),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")),
            ),
        )
    }

    fun openAppDetailsForRestrictedUnlock(context: Context): Boolean {
        return tryStartAny(
            context,
            listOf(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
                Intent(Settings.ACTION_SETTINGS),
            ),
        )
    }

    fun openDeveloperOptions(context: Context): Boolean {
        val highlightedWireless = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
            putExtra(
                ":settings:show_fragment_args",
                android.os.Bundle().apply { putString(":settings:fragment_args_key", "toggle_adb_wireless") },
            )
        }
        return tryStartAny(
            context,
            listOf(
                Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS"),
                highlightedWireless,
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
                Intent(Settings.ACTION_SETTINGS),
            ),
        )
    }

    /** Opens Developer Options directly (for Xiaomi "USB 调试（安全设置）" toggle). */
    fun openDeveloperOptionsRoot(context: Context): Boolean {
        return tryStartAny(
            context,
            listOf(
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
                Intent(Settings.ACTION_SETTINGS),
            ),
        )
    }

    fun openAboutPhoneSettings(context: Context): Boolean {
        return tryStartAny(
            context,
            listOf(
                Intent(Settings.ACTION_DEVICE_INFO_SETTINGS),
                Intent(Settings.ACTION_SETTINGS),
            ),
        )
    }

    fun openWifiSettings(context: Context): Boolean {
        return tryStartAny(
            context,
            listOf(
                Intent(Settings.ACTION_WIFI_SETTINGS),
                Intent(Settings.ACTION_SETTINGS),
            ),
        )
    }

    fun isDeveloperOptionsEnabled(context: Context): Boolean = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
    }.getOrDefault(false)

    fun isWirelessDebuggingEnabled(context: Context): Boolean = runCatching {
        Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1
    }.getOrDefault(false)

    /** Returns a concise, brand-accurate 1-line guide to enable Developer Options & Wireless Debugging. */
    fun developerOptionsTip(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
        language: String = "zh-CN",
    ): String {
        val m = "$manufacturer $brand".lowercase()
        val resolved = ai.sol.next.i18n.SolLanguage.fromCodeOrNull(language) ?: ai.sol.next.i18n.SolLanguage.EN
        fun l(zh: String, en: String) = ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(resolved, zh, en)
        return when {
            "xiaomi" in m || "redmi" in m || "poco" in m -> l(
                "小米/红米/澎湃：我的设备 → 全部参数与信息 → 连点 7 次「OS 版本」；返回「更多设置 → 开发者选项」打开「无线调试」（建议同时打开 USB 调试及安全设置）。",
                "Xiaomi/HyperOS: About phone -> Detailed info & specs -> tap OS version 7 times, then Additional settings -> Developer options -> Wireless debugging.",
            )
            "oppo" in m || "oneplus" in m || "realme" in m -> l(
                "OPPO/一加/真我：关于本机 → 版本信息 → 连点 7 次「版本号」；返回「系统设置 → 开发者选项」打开「无线调试」。",
                "OPPO/OnePlus: About device -> Version -> tap Version number 7 times, then System settings -> Developer options -> Wireless debugging.",
            )
            "vivo" in m || "iqoo" in m -> l(
                "vivo/iQOO：关于手机 → 版本信息 → 连点 7 次「软件版本号」；返回「系统管理 → 开发者选项」打开「无线调试」。",
                "vivo/iQOO: About phone -> Software information -> tap Software version 7 times, then System management -> Developer options -> Wireless debugging.",
            )
            "huawei" in m || "honor" in m -> l(
                "华为/荣耀：关于手机 → 连点 7 次「版本号」；返回「系统和更新 → 开发人员选项」打开「无线调试」或「USB 调试」。",
                "Huawei/Honor: About phone -> tap Build number 7 times, then System & updates -> Developer options -> Wireless or USB debugging.",
            )
            "samsung" in m -> l(
                "三星：关于手机 → 软件信息 → 连点 7 次「版本号」；返回「开发者选项」打开「无线调试」。",
                "Samsung: About phone -> Software information -> tap Build number 7 times, then Developer options -> Wireless debugging.",
            )
            else -> l(
                "设置 → 关于手机 → 连点 7 次「版本号」开启开发者选项，再进入「开发者选项」打开「无线调试」并勾选「始终允许」。",
                "Settings -> About phone -> tap Build number 7 times, then Developer options -> Wireless debugging (tick Always allow on this network).",
            )
        }
    }

    /**
     * 1-Tap Documented `uid=2000` Shell System-Management Permission Configurator (invoked ONLY
     * on explicit user tap when background helper is online).
     * Grants declared runtime permissions + `WRITE_SECURE_SETTINGS`, all special AppOps
     * (`MANAGE_EXTERNAL_STORAGE`, `WRITE_SETTINGS`, `GET_USAGE_STATS`, `SYSTEM_ALERT_WINDOW`,
     * `REQUEST_INSTALL_PACKAGES`, `ACCESS_RESTRICTED_SETTINGS`, `RUN_ANY_IN_BACKGROUND`,
     * `SCHEDULE_EXACT_ALARM`), battery whitelist, DND policy, notification listener, and
     * accessibility (preserving all user-enabled services!).
     */
    fun applyShellPermissionFixes(
        context: Context,
        shellRunner: (String) -> Pair<Int, String>?,
    ): String {
        val pkg = context.packageName
        if (SolPermissionBootstrap.permissionsOnDemand(pkg)) return "请在权限设置中选择要使用的功能"
        if (!SAFE_PKG_REGEX.matches(pkg)) return "无效的应用包名"
        val noticeComp = "$pkg/ai.sol.next.personal.SolNoticeListenerService"

        val fixed = mutableListOf<String>()
        fun runOk(label: String, cmd: String): Boolean {
            val res = runCatching { shellRunner(cmd) }.getOrNull()
            val ok = res != null && res.first == 0
            if (ok) fixed += label
            return ok
        }

        // 1. Batch-grant all declared runtime permissions + WRITE_SECURE_SETTINGS in 1 shell pass
        var runtimeGrantedCount = 0
        for (perm in SolPermissionBootstrap.fullShellGrantableRuntimePermissions()) {
            val res = runCatching { shellRunner("pm grant $pkg $perm") }.getOrNull()
            if (res != null && res.first == 0) runtimeGrantedCount++
        }
        if (runtimeGrantedCount > 0) {
            fixed += "运行与安全设置权限($runtimeGrantedCount 项)"
        }

        // 2. Android 10-17 System Management AppOps (Restricted Settings, All Files, Write Settings, Usage Stats, Overlay, Install, Background, Alarm)
        runOk("受限设置放行", "cmd appops set $pkg ACCESS_RESTRICTED_SETTINGS allow")
        runOk("所有文件管理", "cmd appops set $pkg MANAGE_EXTERNAL_STORAGE allow")
        runOk("修改系统设置", "cmd appops set $pkg WRITE_SETTINGS allow")
        runOk("使用情况访问", "cmd appops set $pkg GET_USAGE_STATS allow")
        runOk("悬浮窗授权", "cmd appops set $pkg SYSTEM_ALERT_WINDOW allow")
        runOk("允许安装应用", "cmd appops set $pkg REQUEST_INSTALL_PACKAGES allow")
        runOk("后台常驻放行", "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow")
        runOk("精确闹钟调度", "cmd appops set $pkg SCHEDULE_EXACT_ALARM allow")
        runOk("电池白名单", "dumpsys deviceidle whitelist +$pkg")

        // 3. Notification Listener & DND Policy Access
        runOk("通知实时感知", "cmd notification allow_listener $noticeComp")
        runOk("勿扰系统管理", "cmd notification allow_dnd $pkg")

        // 4. Accessibility Service (non-destructive append preserving user's existing services!)
        val a11yRestored = ensureAccessibilityEnabledViaShell(context, shellRunner)
        if (a11yRestored) fixed += "无障碍底层驱动"

        return if (fixed.isEmpty()) {
            "Shell 权限一键配置未生效（请确认后台无线调试助手已在线）"
        } else {
            "⚡ 已一键配置 ${fixed.size} 项系统管理权限：${fixed.joinToString(" · ")}"
        }
    }

    private val SAFE_COMPONENT_REGEX = Regex("^[a-zA-Z0-9_.]+/[a-zA-Z0-9_.$]+$")
    private val SAFE_PKG_REGEX = Regex("^[a-zA-Z0-9_.]+$")

    /**
     * Pure deterministic merger for `enabled_accessibility_services`:
     * - Fails closed (`null`) if `settings get` failed (`getResult == null || getResult.first != 0`)
     *   so transient socket drops can NEVER overwrite and wipe the user's other accessibility services!
     * - Preserves only valid `pkg/cls` tokens while deduplicating Sol Next's service.
     */
    internal fun buildMergedAccessibilityServices(
        pkg: String,
        getResult: Pair<Int, String>?,
    ): String? {
        if (!SAFE_PKG_REGEX.matches(pkg)) return null
        if (getResult == null || getResult.first != 0) return null
        val target = "$pkg/ai.sol.next.os.SolOsAccessibilityService"
        val currentRaw = getResult.second.trim()
        val existing = currentRaw
            .takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
            ?.lineSequence()
            ?.flatMap { line -> line.split(':').asSequence() }
            ?.map(String::trim)
            ?.filter { token ->
                token.isNotEmpty() &&
                    SAFE_COMPONENT_REGEX.matches(token) &&
                    !token.startsWith("$pkg/")
            }
            ?.toList()
            .orEmpty()
        return (existing + target).distinct().joinToString(":")
    }

    private val _minimalSetupRevision = MutableStateFlow(0L)
    /** Increments whenever Codex Go's automatic shell permission setup finishes, letting UI banners refresh reactively. */
    val minimalSetupRevision: StateFlow<Long> = _minimalSetupRevision.asStateFlow()

    private val _lastAutoSetupSummary = MutableStateFlow("")
    /** Human-readable summary of the latest automatic shell permission configuration run. */
    val lastAutoSetupSummary: StateFlow<String> = _lastAutoSetupSummary.asStateFlow()

    private val _lastAutoSetupSecurityBlocked = MutableStateFlow(false)
    /** True when OEM security policy (e.g. Xiaomi/HyperOS "USB 调试（安全设置）" off) blocked uid=2000 pm grant / settings put. */
    val lastAutoSetupSecurityBlocked: StateFlow<Boolean> = _lastAutoSetupSecurityBlocked.asStateFlow()

    data class AutoShellSetupReport(
        val summary: String,
        val configuredItems: List<String>,
        val securityBlocked: Boolean,
    )

    private val autoSetupLock = Any()
    @Volatile
    private var lastAutoSetupCompletedAtMs: Long = 0L
    @Volatile
    private var lastAutoSetupHadSuccess: Boolean = false

    internal fun looksLikeOemShellSecurityBlock(output: String?): Boolean {
        if (output.isNullOrBlank()) return false
        val low = output.lowercase()
        // Benign manifest / SDK capability mismatches must never be misclassified as an OEM security lock.
        if ("has not requested" in low || "not a changeable" in low || "unknown permission" in low) {
            return false
        }
        return "securityexception" in low ||
            "grant_runtime_permissions" in low ||
            "write_secure_settings" in low ||
            "not allowed to" in low ||
            "permission denial" in low
    }

    /**
     * Full automatic `uid=2000` shell permission configurator for Codex Go (`SOL_CODEX_MOBILE`).
     * Invoked automatically once the user-authorized Wireless Debugging helper connects (and via
     * the 1-tap button in Settings/Onboarding). Configures ALL permissions declared in the merged
     * Codex Go manifest (runtime grants, battery whitelist, AppOps, DND, notification listener,
     * and non-destructive Accessibility merge preserving all user services) while NEVER touching
     * stripped permissions (location, calendar, NFC, media library).
     *
     * Automatic triggers pass `force = false` so concurrent hooks (`SolBgHelperHub`, pool, UI)
     * coalesce into one clean pass without churning Accessibility service bindings. Explicit
     * user re-verify taps pass `force = true`.
     */
    fun applyCodexMobileAutoAllShellSetup(
        context: Context,
        force: Boolean = false,
        shellRunner: (String) -> Pair<Int, String>?,
    ): String = synchronized(autoSetupLock) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && lastAutoSetupHadSuccess && (now - lastAutoSetupCompletedAtMs) in 0L..10_000L) {
            return@synchronized _lastAutoSetupSummary.value
        }
        val savedLang = (context.applicationContext as? ai.sol.next.SolNextApp)?.settings?.appLanguage?.value
        val activeLang = ai.sol.next.i18n.SolI18n.resolveForContext(context, savedLang)
        val report = applyCodexMobileAutoAllShellSetupReportForPackage(
            pkg = context.packageName,
            sdkInt = Build.VERSION.SDK_INT,
            shellRunner = shellRunner,
            language = activeLang,
        )
        _lastAutoSetupSecurityBlocked.value = report.securityBlocked
        _lastAutoSetupSummary.value = report.summary
        lastAutoSetupCompletedAtMs = android.os.SystemClock.elapsedRealtime()
        lastAutoSetupHadSuccess = report.configuredItems.isNotEmpty() && !report.securityBlocked
        _minimalSetupRevision.value = _minimalSetupRevision.value + 1L
        report.summary
    }

    internal fun applyCodexMobileAutoAllShellSetupForPackage(
        pkg: String,
        sdkInt: Int,
        language: ai.sol.next.i18n.SolLanguage = ai.sol.next.i18n.SolLanguage.ZH_CN,
        shellRunner: (String) -> Pair<Int, String>?,
    ): String = applyCodexMobileAutoAllShellSetupReportForPackage(
        pkg = pkg,
        sdkInt = sdkInt,
        language = language,
        shellRunner = shellRunner,
    ).summary

    internal fun applyCodexMobileAutoAllShellSetupReportForPackage(
        pkg: String,
        sdkInt: Int,
        language: ai.sol.next.i18n.SolLanguage = ai.sol.next.i18n.SolLanguage.ZH_CN,
        shellRunner: (String) -> Pair<Int, String>?,
    ): AutoShellSetupReport {
        fun l(zh: String, en: String) = ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(language, zh, en)
        if (!SAFE_PKG_REGEX.matches(pkg)) {
            return AutoShellSetupReport(l("无效的应用包名", "Invalid package name"), emptyList(), false)
        }
        val configured = mutableListOf<String>()
        var securityBlocked = false
        fun runChecked(cmd: String): Pair<Int, String>? {
            val res = runCatching { shellRunner(cmd) }.getOrNull()
            if (res != null && res.first != 0 && looksLikeOemShellSecurityBlock(res.second)) {
                securityBlocked = true
            }
            return res
        }
        fun runOk(label: String, cmd: String): Boolean {
            val res = runChecked(cmd)
            val ok = res != null && res.first == 0
            if (ok) configured += label
            return ok
        }

        // 1. Runtime permissions declared in codexMobile merged manifest (zero stripped permissions!)
        val runtimePerms = buildList {
            if (sdkInt >= Build.VERSION_CODES.TIRAMISU) add("android.permission.POST_NOTIFICATIONS")
            if (SolAndroid17Compat.requiresLocalNetworkPermission(sdkInt)) {
                add(SolAndroid17Compat.PERMISSION_ACCESS_LOCAL_NETWORK)
            }
            add("android.permission.RECORD_AUDIO")
            if (sdkInt >= Build.VERSION_CODES.S) add("android.permission.BLUETOOTH_CONNECT")
            add("android.permission.CALL_PHONE")
            add("android.permission.READ_PHONE_STATE")
            if (sdkInt >= Build.VERSION_CODES.O) add("android.permission.ANSWER_PHONE_CALLS")
            add("android.permission.READ_CONTACTS")
            if (sdkInt <= Build.VERSION_CODES.Q) add("android.permission.READ_EXTERNAL_STORAGE")
            add("android.permission.WRITE_SECURE_SETTINGS")
        }
        var grantedRuntime = 0
        for (perm in runtimePerms) {
            val res = runChecked("pm grant $pkg $perm")
            if (res != null && res.first == 0) grantedRuntime++
        }
        if (grantedRuntime > 0) configured += "运行权限(${grantedRuntime}项)"

        // 2. App-scoped battery whitelist, active standby bucket, background keepalive & anti-auto-revoke.
        // Strictly scoped to this package (never mutates unrelated device-wide global/DeviceConfig flags automatically).
        val wlOk = runOk("忽略电池优化", "dumpsys deviceidle whitelist +$pkg")
        val bgOp = runChecked("cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow")
        runChecked("cmd appops set $pkg RUN_IN_BACKGROUND allow")
        runChecked("cmd appops set $pkg START_FOREGROUND allow")
        if (sdkInt >= Build.VERSION_CODES.P) {
            val bucketRes = runChecked("am set-standby-bucket $pkg active")
            if (bucketRes != null && bucketRes.first == 0) configured += "后台保活"
        }
        if (sdkInt >= Build.VERSION_CODES.R) {
            runChecked("cmd appops set $pkg AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore")
        }
        if (!wlOk && bgOp != null && bgOp.first == 0) configured += "后台运行白名单"

        runOk("受限设置放行", "cmd appops set $pkg ACCESS_RESTRICTED_SETTINGS allow")
        runOk("悬浮窗授权", "cmd appops set $pkg SYSTEM_ALERT_WINDOW allow")
        runOk("允许安装更新", "cmd appops set $pkg REQUEST_INSTALL_PACKAGES allow")
        if (sdkInt >= Build.VERSION_CODES.R) {
            runOk("共享文件访问", "cmd appops set $pkg MANAGE_EXTERNAL_STORAGE allow")
        }
        runOk("系统设置调节", "cmd appops set $pkg WRITE_SETTINGS allow")
        runOk("应用状态感知", "cmd appops set $pkg GET_USAGE_STATS allow")
        if (sdkInt >= Build.VERSION_CODES.S) {
            runOk("精确闹钟调度", "cmd appops set $pkg SCHEDULE_EXACT_ALARM allow")
        }

        // 3. Notification Listener & DND Policy
        val noticeComp = "$pkg/ai.sol.next.personal.SolNoticeListenerService"
        runOk("通知感知", "cmd notification allow_listener $noticeComp")
        runOk("勿扰控制", "cmd notification allow_dnd $pkg")

        // 4. Non-destructive Accessibility merge (preserves every existing user Accessibility service!)
        val getRes = runChecked("settings get secure enabled_accessibility_services")
        val combined = buildMergedAccessibilityServices(pkg, getRes)
        if (combined != null) {
            val putRes = runChecked(
                "settings put secure enabled_accessibility_services '$combined' && settings put secure accessibility_enabled 1",
            )
            if (putRes != null && putRes.first == 0) configured += "无障碍服务"
        }

        val summary = when {
            configured.isEmpty() && securityBlocked ->
                l(
                    "系统拦截了自动授权：请到「开发者选项」开启「USB 调试（安全设置）」后点重试",
                    "Auto-grant was blocked by system security policy. Enable USB debugging (Security settings) in Developer options and retry.",
                )
            configured.isEmpty() ->
                l(
                    "自动配置暂未生效，请确认无线调试助手在线",
                    "Auto-setup did not apply yet. Make sure the Wireless debugging helper is online.",
                )
            securityBlocked ->
                l(
                    "已配齐 %d 类权限（部分被系统安全设置拦截，建议在开发者选项打开「USB 调试（安全设置）」后复检）",
                    "Configured %d permission groups (some blocked by OEM security policy; enable USB debugging (Security settings) in Developer options and recheck).",
                ).replace("%d", configured.size.toString())
            else ->
                l(
                    "⚡ 已全自动配齐 %1\$d 类权限：%2\$s",
                    "⚡ Automatically configured %1\$d permission groups: %2\$s",
                )
                    .replace("%1\$d", configured.size.toString())
                    .replace("%2\$s", configured.joinToString(" · ") { l(it, it) })
        }
        return AutoShellSetupReport(
            summary = summary,
            configuredItems = configured,
            securityBlocked = securityBlocked,
        )
    }

    /**
     * Strictly scoped minimal setup helper (core permissions only: notifications, battery, local network, a11y).
     */
    fun applyCodexMobileMinimalShellSetup(
        context: Context,
        shellRunner: (String) -> Pair<Int, String>?,
    ): String {
        val result = applyCodexMobileMinimalShellSetupForPackage(
            pkg = context.packageName,
            sdkInt = Build.VERSION.SDK_INT,
            shellRunner = shellRunner,
        )
        _lastAutoSetupSummary.value = result
        _minimalSetupRevision.value = _minimalSetupRevision.value + 1L
        return result
    }

    internal fun applyCodexMobileMinimalShellSetupForPackage(
        pkg: String,
        sdkInt: Int,
        shellRunner: (String) -> Pair<Int, String>?,
    ): String {
        if (!SAFE_PKG_REGEX.matches(pkg)) return "无效的应用包名"
        val configured = mutableListOf<String>()
        fun runOk(label: String, cmd: String): Boolean {
            val res = runCatching { shellRunner(cmd) }.getOrNull()
            val ok = res != null && res.first == 0
            if (ok) configured += label
            return ok
        }

        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            runOk("发送通知", "pm grant $pkg android.permission.POST_NOTIFICATIONS")
        }
        if (SolAndroid17Compat.requiresLocalNetworkPermission(sdkInt)) {
            runOk("本地网络", "pm grant $pkg ${SolAndroid17Compat.PERMISSION_ACCESS_LOCAL_NETWORK}")
        }
        val wlOk = runOk("忽略电池优化", "dumpsys deviceidle whitelist +$pkg")
        val bgOpRes = runCatching { shellRunner("cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow") }.getOrNull()
        if (!wlOk && bgOpRes != null && bgOpRes.first == 0) {
            configured += "后台运行白名单"
        }
        runCatching { shellRunner("cmd appops set $pkg ACCESS_RESTRICTED_SETTINGS allow") }
        val getRes = runCatching { shellRunner("settings get secure enabled_accessibility_services") }.getOrNull()
        val combined = buildMergedAccessibilityServices(pkg, getRes)
        if (combined != null) {
            val putRes = runCatching {
                shellRunner("settings put secure enabled_accessibility_services '$combined' && settings put secure accessibility_enabled 1")
            }.getOrNull()
            if (putRes != null && putRes.first == 0) configured += "无障碍服务"
        }
        return if (configured.isEmpty()) {
            "自动配置暂未生效，请确认无线调试助手在线"
        } else {
            "已自动配置：${configured.joinToString(" · ")}"
        }
    }

    /** Safely appends Sol Next's AccessibilityService to `enabled_accessibility_services` without wiping others. */
    fun ensureAccessibilityEnabledViaShell(
        context: Context,
        shellRunner: (String) -> Pair<Int, String>?,
    ): Boolean {
        val pkg = context.packageName
        if (SolPermissionBootstrap.permissionsOnDemand(pkg)) return false
        val getRes = runCatching {
            shellRunner("settings get secure enabled_accessibility_services")
        }.getOrNull()
        val combined = buildMergedAccessibilityServices(pkg, getRes) ?: return false
        runCatching {
            shellRunner("cmd appops set $pkg ACCESS_RESTRICTED_SETTINGS allow")
        }
        val res = runCatching {
            shellRunner("settings put secure enabled_accessibility_services '$combined' && settings put secure accessibility_enabled 1")
        }.getOrNull()
        return res != null && res.first == 0
    }
}
