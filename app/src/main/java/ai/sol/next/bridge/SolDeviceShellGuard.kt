/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bridge

import java.util.Locale

/**
 * Persistent System-State Safety Guard for `sol_device_shell` (uid=2000 ADB / Shizuku shell).
 *
 * Prevents an AI agent (especially during self-debugging or self-optimization) from mutating
 * persistent Android system databases, display refresh rates, window geometry, SurfaceFlinger
 * services, or disabling/wiping packages — changes that survive app uninstallation and can leave
 * the user's phone flickering, unusable, or forced to reboot (losing temporary root).
 *
 * Read-only inspection (`dumpsys`, `logcat`, `getprop`, `settings get`, `wm size` with no args,
 * `pm list`, `ps`, `ls`, `cat`, etc.), workspace/storage file operations, and self-built APK
 * upgrades (`pm install -r ...`) remain 100% permitted.
 */
object SolDeviceShellGuard {

    data class Decision(
        val allowed: Boolean,
        val reason: String? = null,
    )

    private val DANGEROUS_SETTINGS_KEYS = listOf(
        "refresh_rate",
        "peak_refresh",
        "min_refresh",
        "user_refresh",
        "oplus_customize_screen_refresh_rate",
        "miui_refresh_rate",
        "window_animation_scale",
        "transition_animation_scale",
        "animator_duration_scale",
        "display_size_forced",
        "display_density_forced",
        "overlay_display_devices",
        "force_desktop_mode",
        "enable_freeform_support",
        "default_input_method",
        "enabled_accessibility_services",
        "accessibility_enabled",
        "adb_enabled",
        "adb_wifi_enabled",
        "development_settings_enabled",
        "airplane_mode_on",
    )

    private val SETTINGS_MUTATION_REGEX = Regex(
        """(?i)(?:^|[;&|(\n"'`]\s*)(?:cmd\s+)?settings\s+(put|delete|reset)\s+(global|system|secure)\b([^\n;&|"'`]*)""",
    )
    private val WM_MUTATION_REGEX = Regex(
        """(?i)(?:^|[;&|(\n"'`]\s*)wm\s+(size|density|overscan|scaling|fold|display-area|set-display-windowing-mode|set-display-ime-policy|set-fix-to-user-rotation|fixed-to-user-rotation)\s+([^\n;&|"'`]+)""",
    )
    private val SERVICE_CALL_REGEX = Regex(
        """(?i)(?:^|[;&|(\n"'`]\s*)service\s+call\s+(surfaceflinger|display|window|activity|power|input|input_method)\b""",
    )
    private val CMD_SYSTEM_MUTATION_REGEX = Regex(
        """(?i)(?:^|[;&|(\n"'`]\s*)cmd\s+(display|window|device_config|overlay|statusbar|power)\s+(set-|put\b|reset\b|disable\b|enable\b|size\b|density\b|fixed-to-user-rotation\b|override)""",
    )
    private val SETPROP_DANGEROUS_REGEX = Regex(
        """(?i)(?:^|[;&|(\n"'`]\s*)setprop\s+(persist\.|sys\.powerctl|ctl\.|ro\.|debug\.sf\.)""",
    )
    private val POWER_OR_ROOT_REGEX = Regex(
        """(?i)(?:^|[;&|(\n"'`]\s*)(?:reboot\b|svc\s+power\s+(?:reboot|shutdown)\b|su(?:\s|$)|magisk\b|ksud\b)""",
    )
    private val PM_DESTRUCTIVE_REGEX = Regex(
        """(?i)(?:^|[;&|(\n"'`]\s*)(?:cmd\s+package|pm)\s+(disable|disable-user|disable-until-used|hide|suspend|uninstall|clear)\b""",
    )
    private val SYSTEM_FORCE_STOP_REGEX = Regex(
        """(?i)(?:^|[;&|(\n"'`]\s*)am\s+(?:force-stop|kill)\s+(?:com\.android\.systemui|com\.oplus\.launcher|com\.oppo\.launcher|com\.miui\.home|com\.sec\.android\.app\.launcher|com\.huawei\.android\.launcher|android)\b""",
    )

    // Phone actions must stay on the selected virtual display. System capture
    // and input do not have its ownership, freshness or takeover checks.
    private val directScreenCommand = Regex(
        """(?i)(?:^|[;&|(\n"'\x60]\s*|(?:adb(?:\s+-s\s+\S+)?\s+(?:shell|exec-out)|exec|env|toybox|cmd)\s+)(?:/system/(?:x?bin)/)?(?:screencap|screenrecord|input|motionevent)(?=[\s;&|)"'\x60>]|$)"""
    )

    internal fun screenCommandError(command: String): String? =
        if (directScreenCommand.containsMatchIn(command.trim()))
            "已拦截系统截屏或直接输入。请通过原虚拟屏 read_screen 获取当前可见内容。若画面受保护或看不清，请等待用户接管。"
        else null

    fun evaluate(command: String): Decision {
        val raw = command.trim()
        if (raw.isEmpty()) return Decision(false, "空命令")
        screenCommandError(raw)?.let { return Decision(false, it) }

        if (POWER_OR_ROOT_REGEX.containsMatchIn(raw)) {
            return block("禁止通过设备 Shell 执行重启、关机或提权（reboot / su / magisk），避免设备异常或掉 Root。")
        }
        if (SERVICE_CALL_REGEX.containsMatchIn(raw)) {
            return block("禁止通过 `service call` 直接修改 SurfaceFlinger / Window / Display / Activity 系统服务，此类改动可能跨卸载污染整机。")
        }
        if (SETPROP_DANGEROUS_REGEX.containsMatchIn(raw)) {
            return block("禁止修改持久化系统属性（`setprop persist.* / debug.sf.* / ctl.*`），避免污染系统显示或触发重启异常。")
        }
        if (CMD_SYSTEM_MUTATION_REGEX.containsMatchIn(raw)) {
            return block("禁止修改全局显示/窗口/Overlay 系统服务配置（`cmd display/window/overlay/device_config`）；排错请仅修改 Codex Go 自身源码。")
        }
        if (PM_DESTRUCTIVE_REGEX.containsMatchIn(raw)) {
            return block("禁止通过设备 Shell 禁用、卸载或清空应用数据（`pm disable/hide/uninstall/clear`）；自编译升级请仅使用 `pm install -r`。")
        }
        if (SYSTEM_FORCE_STOP_REGEX.containsMatchIn(raw)) {
            return block("禁止强杀系统桌面或 SystemUI，避免整机黑屏或卡死。")
        }

        for (m in SETTINGS_MUTATION_REGEX.findAll(raw)) {
            val rest = m.groupValues[3].lowercase(Locale.ROOT)
            val hit = DANGEROUS_SETTINGS_KEYS.firstOrNull { key -> rest.contains(key) }
            if (hit != null) {
                return block("禁止修改全局系统设置 `$hit`（刷新率/动画/显示/输入法/调试开关等改动卸载 App 后不会自动还原，易导致整机闪屏或失灵）。")
            }
        }

        for (m in WM_MUTATION_REGEX.findAll(raw)) {
            val args = m.groupValues[2].trim()
            // Allow read-only `wm size` / `wm density` (handled by requiring non-empty args above)
            // and allow targeting a non-zero secondary virtual display `-d <id>` (id > 0).
            val targetDisplay = Regex("""-d\s+(\d+)""").find(args)?.groupValues?.get(1)?.toIntOrNull()
            if (targetDisplay == null || targetDisplay <= 0) {
                return block("禁止修改主屏（Display 0）全局窗口尺寸、DPI 或窗口模式（`wm ${m.groupValues[1]}`），避免污染整机显示。")
            }
        }

        return Decision(allowed = true)
    }

    private fun block(detail: String): Decision = Decision(
        allowed = false,
        reason = "系统安全护栏已拦截：$detail 如需修复 App 问题，请在 \$SOL_SOURCE_DIR 修改 Codex Go 自身代码并重新编译，切勿篡改系统全局显示或刷新率参数。",
    )
}
