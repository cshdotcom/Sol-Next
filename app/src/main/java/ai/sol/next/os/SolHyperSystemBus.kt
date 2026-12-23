/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.SolNextApp
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager

/** Shared by the planner, CLI and MCP. Only collect device capabilities, never user activity. */
object SolHyperSystemBus {
    data class ThermalPacing(
        val thermalStatus: Int,
        val thermalLabel: String,
        val batteryPct: Int,
        val charging: Boolean,
        val mode: String, // "TURBO" | "BALANCED" | "THERMAL_COOL"
        val recommendedCaptureFps: Int,
    )

    data class HyperContextSnapshot(
        val virtualScreenActive: Boolean,
        val adminGrantedCount: Int,
        val adminTotalCount: Int,
        val hasAllFilesAccess: Boolean,
        val termuxToolsCount: Int,
        val jitSkillsCount: Int,
        val thermal: ThermalPacing,
    ) {
        fun formatCompactBrief(): String = buildString {
            appendLine("【⚡ Sol Hyper System Bus 实时全景态】")
            appendLine(
                "- 虚拟屏：${if (virtualScreenActive) "在线" else "未启用"} | " +
                    "热控档位：${thermal.mode} (${thermal.thermalLabel} · 电量 ${thermal.batteryPct}%${if (thermal.charging) "充电中" else ""} · 建议帧率 ${thermal.recommendedCaptureFps}fps)",
            )
            appendLine(
                "- 系统管理权限：$adminGrantedCount/$adminTotalCount | 全盘文件(/sdcard)：${if (hasAllFilesAccess) "已解锁 ✓" else "未授权"} | " +
                    "Termux 工具：$termuxToolsCount 项 | JIT 技能：$jitSkillsCount 项",
            )
        }.trim()
    }

    /** Pure deterministic thermal & battery governor. */
    fun computeThermalPacing(
        thermalStatus: Int,
        batteryPct: Int,
        charging: Boolean,
    ): ThermalPacing {
        val label = listOf("正常", "轻微温热", "中等温热", "较热", "过热", "紧急", "临界")
            .getOrElse(thermalStatus.coerceIn(0, 6)) { "正常" }
        return when {
            thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE -> ThermalPacing(
                thermalStatus = thermalStatus,
                thermalLabel = label,
                batteryPct = batteryPct,
                charging = charging,
                mode = "THERMAL_COOL",
                recommendedCaptureFps = 4,
            )
            thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE || (!charging && batteryPct in 1..15) -> ThermalPacing(
                thermalStatus = thermalStatus,
                thermalLabel = label,
                batteryPct = batteryPct,
                charging = charging,
                mode = "BALANCED",
                recommendedCaptureFps = 12,
            )
            else -> ThermalPacing(
                thermalStatus = thermalStatus,
                thermalLabel = label,
                batteryPct = batteryPct,
                charging = charging,
                mode = "TURBO",
                recommendedCaptureFps = 30,
            )
        }
    }

    fun capture(app: SolNextApp): HyperContextSnapshot {
        val ctx = app.applicationContext
        val sysAudit = runCatching { SolPermissionBootstrap.systemManagementAudit(ctx) }.getOrNull()
        val hasAllFiles = sysAudit?.items?.firstOrNull { it.id == "all_files" }?.granted == true
        val pm = ctx.getSystemService(PowerManager::class.java)
        val thermalStatus = runCatching { pm?.currentThermalStatus ?: 0 }.getOrDefault(0)
        val batteryIntent = runCatching { ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else 80
        val statusCode = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = statusCode == BatteryManager.BATTERY_STATUS_CHARGING || statusCode == BatteryManager.BATTERY_STATUS_FULL
        val thermal = computeThermalPacing(thermalStatus, batteryPct, charging)

        val termuxCount = runCatching { app.termuxEnv.inspectCapabilities().availableTools.size }.getOrDefault(0)
        val jitCount = runCatching { app.workbenchRuntime.skillJit.listSkills().size }.getOrDefault(0)

        return HyperContextSnapshot(
            virtualScreenActive = app.session.virtualDisplayActive.value || app.bgHelper.connected.value,
            adminGrantedCount = sysAudit?.grantedCount ?: 0,
            adminTotalCount = sysAudit?.totalCount ?: 10,
            hasAllFilesAccess = hasAllFiles,
            termuxToolsCount = termuxCount,
            jitSkillsCount = jitCount,
            thermal = thermal,
        )
    }
}
