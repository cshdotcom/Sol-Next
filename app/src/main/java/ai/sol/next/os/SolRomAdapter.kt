/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.os

import ai.sol.next.BuildConfig
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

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

    private fun tryStartAny(context: Context, intents: List<Intent>): Boolean {
        for (intent in intents) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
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
        return tryStartAny(
            context,
            listOf(
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
                Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS"),
                Intent(Settings.ACTION_SETTINGS),
            ),
        )
    }

    /**
     * 1-Tap Documented `uid=2000` Shell Permission Fixer (when helper is online).
     * Grants battery whitelist, restricted settings, overlay, notification listener and
     * accessibility (preserving existing services!).
     */
    fun applyShellPermissionFixes(
        context: Context,
        shellRunner: (String) -> Pair<Int, String>?,
    ): String {
        val pkg = context.packageName
        val a11yComp = "$pkg/ai.sol.next.os.SolOsAccessibilityService"
        val noticeComp = "$pkg/ai.sol.next.personal.SolNoticeListenerService"

        val fixed = mutableListOf<String>()
        fun runOk(label: String, cmd: String) {
            val res = runCatching { shellRunner(cmd) }.getOrNull()
            if (res != null && res.first == 0) fixed += label
        }

        // 1. Android 13-16 Restricted Settings + Overlay + Background
        runOk("受限设置放行", "cmd appops set $pkg ACCESS_RESTRICTED_SETTINGS allow")
        runOk("悬浮窗授权", "cmd appops set $pkg SYSTEM_ALERT_WINDOW allow")
        runOk("后台常驻放行", "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow")
        runOk("电池白名单", "dumpsys deviceidle whitelist +$pkg")

        // 2. Notification Listener
        runOk("通知实时感知", "cmd notification allow_listener $noticeComp")

        // 3. Accessibility Service (non-destructive append preserving user's existing services!)
        val a11yRestored = ensureAccessibilityEnabledViaShell(context, shellRunner)
        if (a11yRestored) fixed += "无障碍底层驱动"

        return if (fixed.isEmpty()) {
            "Shell 权限修复未生效（请确认后台助手已在线）"
        } else {
            "⚡ 已通过 uid=2000 一键修复 ${fixed.size} 项：${fixed.joinToString(" · ")}"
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

    /** Safely appends Sol Next's AccessibilityService to `enabled_accessibility_services` without wiping others. */
    fun ensureAccessibilityEnabledViaShell(
        context: Context,
        shellRunner: (String) -> Pair<Int, String>?,
    ): Boolean {
        val pkg = context.packageName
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
