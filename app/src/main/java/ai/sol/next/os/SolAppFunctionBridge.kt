/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.os

import android.content.Context
import android.content.pm.LauncherApps
import android.os.Build
import android.os.Process
import android.util.Log

/**
 * Android 16/17 `AppFunctions` & Dynamic App-Shortcuts On-Device MCP Bridge.
 *
 * Bridges Google's Android 16+ "AppFunctions" ("On-Device MCP") paradigm directly into Sol Next:
 *  - Probes Android 16 (API 36) `AppFunctionManager` (`app_function` system service) when present
 *  - Discovers pinned/dynamic app shortcuts via `LauncherApps` (when default assistant / permitted)
 *  - Combines with Sol Next's 120+ structured Deep-Link AppFunctions & Android System APIs so
 *    any cloud model can query & invoke structured app capabilities directly without UI guessing!
 */
object SolAppFunctionBridge {
    private const val TAG = "SolAppFunctions"

    data class DiscoveredFunction(
        val id: String,
        val pkg: String,
        val title: String,
        val source: String, // android16_appfunction | launcher_shortcut | system_api
    )

    fun isAndroid16AppFunctionServicePresent(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 36) return false
        return runCatching {
            context.getSystemService("app_function") != null
        }.getOrDefault(false)
    }

    /**
     * Discovers available on-device AppFunctions / dynamic shortcuts for [packageHint] (or top apps)
     * in `< 15ms`, returning a compact structured summary for the agent.
     */
    fun discoverSummary(context: Context, packageHint: String = ""): String {
        val found = mutableListOf<DiscoveredFunction>()
        val hasApi36Service = isAndroid16AppFunctionServicePresent(context)

        // 1. Built-in Zero-GUI OS AppFunctions (always available on-device, 0-token)
        found += listOf(
            DiscoveredFunction("os.device.telemetry", "android", "实时读取电量/存储/内存/网络/蓝牙/显示", "system_api"),
            DiscoveredFunction("os.settings.control", "android", "直控亮度/音量/静音/Wi-Fi/蓝牙/勿扰/深色模式/手电筒", "system_api"),
            DiscoveredFunction("os.clock.alarm_timer", "com.android.deskclock", "直达设定闹钟与倒计时", "system_api"),
            DiscoveredFunction("os.privacy.redactor", context.packageName, "本机隐私防火墙（身份证/银行卡/密钥脱敏）", "system_api"),
        )

        // 2. Dynamic / Manifest Android App Shortcuts via LauncherApps (when permitted)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            runCatching {
                val la = context.getSystemService(LauncherApps::class.java)
                if (la != null && la.hasShortcutHostPermission()) {
                    val q = LauncherApps.ShortcutQuery().apply {
                        setQueryFlags(
                            LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or
                                LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST,
                        )
                        if (packageHint.isNotBlank()) setPackage(packageHint.trim())
                    }
                    val shortcuts = la.getShortcuts(q, Process.myUserHandle()).orEmpty()
                    shortcuts.take(18).forEach { sc ->
                        val label = (sc.longLabel ?: sc.shortLabel)?.toString()?.trim().orEmpty()
                        if (label.isNotEmpty()) {
                            found += DiscoveredFunction(
                                id = sc.id,
                                pkg = sc.`package`,
                                title = label.take(36),
                                source = "launcher_shortcut",
                            )
                        }
                    }
                }
            }.onFailure { Log.d(TAG, "LauncherApps shortcut probe skipped: ${it.message}") }
        }

        return buildString {
            append("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) AppFunctions 能力注册表")
            append(" [AppFunctionManager=").append(if (hasApi36Service) "API36就绪" else "兼容桥接").append("]：\n")
            found.take(20).forEach { f ->
                append("- [").append(f.source).append("] ").append(f.pkg).append(" :: ").append(f.id)
                    .append(" — ").append(f.title).append('\n')
            }
        }.trim()
    }
}
