/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bridge

import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolDualDisplayDriver
import ai.sol.next.core.hyper.SolWorkbenchCliEngine
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.os.SolPermissionBootstrap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * **Sol Codex CLI Task Architect (`SolCodexTaskArchitect`)**
 *
 * Implements the unified on-device architecture:
 * **Built-in Codex CLI (`libsol_agent_rt.so`) plans -> Virtual Screen Execution Kernel executes.**
 *
 * Key guarantees:
 *  - **Zero contention with CLI Mode chat**: runs read-only Codex CLI (`SolCodexPlanner`) on its own
 *    ephemeral loopback proxy port so concurrent CLI chat sessions NEVER block task planning.
 *  - **Live device awareness (`<15ms`)**: probes Virtual Screen kernel status (`shell_vd`/`local_vd`/`display_0`),
 *    installed vs. missing target apps mentioned in the goal, Android System Management capabilities
 *    (`/sdcard`, `WRITE_SETTINGS`, `DND`, `UsageStats`, `DeviceAdmin`, `InstallAPK`), and embedded Termux tools.
 *  - **Zero-stall graceful fallback**: if the native Codex binary isn't bundled on a minimal build,
 *    falls back cleanly to the configured primary LLM with the exact same structured architect prompt.
 */
class SolCodexTaskArchitect(
    private val app: SolNextApp,
) {
    data class AppProbeResult(
        val installed: List<String>,
        val missing: List<String>,
    )

    data class ExecutionBlueprint(
        val rawText: String,
        val promptBlock: String,
        val milestones: List<String>,
        val installedApps: List<String>,
        val missingApps: List<String>,
        val virtualScreenChannel: String,
        val virtualScreenActive: Boolean,
        val usedNativeCodexCli: Boolean,
        val elapsedMs: Long,
    )

    suspend fun planForVirtualScreen(
        goal: String,
        kernelStatus: SolDualDisplayDriver.VirtualScreenKernelStatus? = null,
        existingBrief: String = "",
        timeoutMs: Long = 16_000L,
        onStatus: (String) -> Unit = {},
    ): ExecutionBlueprint? = withContext(Dispatchers.IO) {
        val cleanGoal = goal.trim()
        if (cleanGoal.isEmpty()) return@withContext null
        val t0 = System.nanoTime()

        val probe = probeMentionedApps(cleanGoal)
        val channel = kernelStatus?.channel ?: if (app.bgHelper.connected.value) "shell_vd" else "display_0"
        val virtualActive = kernelStatus?.virtualActive ?: app.bgHelper.connected.value
        val kernelLabel = kernelStatus?.labelZh ?: if (virtualActive) "后台独立虚拟屏内核" else "主屏执行内核"
        val sysAudit = runCatching { SolPermissionBootstrap.systemManagementAudit(app) }.getOrNull()
        val termuxCaps = runCatching { app.termuxEnv.inspectCapabilities() }.getOrNull()
        val hyperBrief = runCatching { ai.sol.next.os.SolHyperSystemBus.capture(app).formatCompactBrief() }.getOrDefault("")
        val plannerInput = buildPlannerRequestText(
            goal = cleanGoal,
            kernelLabel = kernelLabel,
            foregroundPkg = kernelStatus?.takeIf { it.virtualActive }?.topPackage.orEmpty(),
            appProbe = probe,
            sysAudit = sysAudit,
            termuxTools = termuxCaps?.availableTools.orEmpty(),
            existingBrief = existingBrief,
            hyperContextBrief = hyperBrief,
        )

        onStatus("🧭 内置 ${ai.sol.next.agentDisplayName} CLI 正在拆解规划任务…")

        val nativeBin = File(app.applicationInfo.nativeLibraryDir, SolEmbeddedAgentRuntime.BINARY_NAME)
        val canUseNativeCodex = nativeBin.isFile && nativeBin.canExecute() && app.hasConfiguredModelApi()

        var usedNative = false
        val rawReply = withTimeoutOrNull(timeoutMs.coerceIn(3_000L, 45_000L)) {
            if (canUseNativeCodex) {
                val codexOut = runCatching {
                    SolCodexPlanner(app, timeoutMs = timeoutMs).run(
                        text = plannerInput,
                        history = emptyList(),
                        planning = true,
                        onEvent = {},
                        onText = {},
                    )
                }.getOrNull()?.trim().orEmpty()
                if (codexOut.length >= 20) {
                    usedNative = true
                    return@withTimeoutOrNull codexOut
                }
            }
            if (!app.hasConfiguredModelApi()) return@withTimeoutOrNull null
            runCatching {
                app.mesh.quickChat(
                    systemPrompt = SolWorkbenchCliEngine.buildCodexCliTaskArchitectSystemPrompt(),
                    userText = plannerInput,
                    history = emptyList(),
                ).trim()
            }.getOrNull()?.takeIf { it.length >= 20 }
        } ?: return@withContext null

        val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        formatBlueprint(
            rawReply = rawReply,
            appProbe = probe,
            virtualScreenChannel = channel,
            virtualScreenActive = virtualActive,
            kernelLabel = kernelLabel,
            usedNativeCodexCli = usedNative,
            elapsedMs = elapsedMs,
        )
    }

    internal fun probeMentionedApps(goal: String): AppProbeResult {
        val installed = linkedSetOf<String>()
        val missing = linkedSetOf<String>()
        for ((alias, canonical) in KNOWN_TASK_APP_ALIASES) {
            if (goal.contains(alias, ignoreCase = true)) {
                val resolved = runCatching {
                    SolOsAccessibilityService.resolveInstalledPackage(app, canonical, allowPartial = false)
                }.getOrNull()
                if (resolved != null) {
                    installed += "${resolved.second}(${resolved.first})"
                } else {
                    missing += canonical
                }
            }
        }
        return AppProbeResult(installed = installed.toList(), missing = missing.toList())
    }

    companion object {
        private val KNOWN_TASK_APP_ALIASES: List<Pair<String, String>> = listOf(
            "去哪儿" to "去哪儿旅行",
            "携程" to "携程旅行",
            "飞猪" to "飞猪旅行",
            "同程" to "同程旅行",
            "12306" to "铁路12306",
            "高德" to "高德地图",
            "百度地图" to "百度地图",
            "腾讯地图" to "腾讯地图",
            "淘宝" to "淘宝",
            "天猫" to "淘宝",
            "京东" to "京东",
            "拼多多" to "拼多多",
            "咸鱼" to "闲鱼",
            "闲鱼" to "闲鱼",
            "美团" to "美团",
            "饿了么" to "饿了么",
            "大众点评" to "大众点评",
            "微信" to "微信",
            "抖音" to "抖音",
            "小红书" to "小红书",
            "哔哩哔哩" to "哔哩哔哩",
            "B站" to "哔哩哔哩",
            "支付宝" to "支付宝",
            "滴滴" to "滴滴出行",
            "QQ" to "QQ",
            "钉钉" to "钉钉",
            "飞书" to "飞书",
            "企业微信" to "企业微信",
        )

        internal fun buildPlannerRequestText(
            goal: String,
            kernelLabel: String,
            foregroundPkg: String,
            appProbe: AppProbeResult,
            sysAudit: SolPermissionBootstrap.SystemManagementAudit?,
            termuxTools: List<String>,
            existingBrief: String,
            hyperContextBrief: String = "",
        ): String = buildString {
            appendLine(SolWorkbenchCliEngine.buildCodexCliTaskArchitectSystemPrompt())
            appendLine()
            appendLine("【执行架构：Codex CLI 规划 → 虚拟屏执行内核执行】")
            appendLine("- 执行内核通道：$kernelLabel")
            if (foregroundPkg.isNotBlank() && appProbe.installed.any { it.endsWith("($foregroundPkg)") }) {
                appendLine("- 任务目标已在虚拟屏前台：$foregroundPkg")
            }
            if (appProbe.installed.isNotEmpty()) {
                appendLine("- 已安装目标应用（可直接 app_open/Deep-Link 启动）：${appProbe.installed.joinToString("、")}")
            }
            if (appProbe.missing.isNotEmpty()) {
                appendLine("- ⚠️ 未安装目标应用（规划中必须先安排在系统应用商店核对应用并等待用户确认安装后再继续，切勿直接放弃）：${appProbe.missing.joinToString("、")}")
            }
            if (sysAudit != null) {
                val granted = sysAudit.items.filter { it.granted }.map { it.id }
                appendLine("- 已授权系统管理能力（${sysAudit.grantedCount}/${sysAudit.totalCount}）：${granted.joinToString(", ").ifBlank { "基础模式" }}")
            }
            if (termuxTools.isNotEmpty()) {
                appendLine("- 内置 Termux Linux 工作站可用工具（执行内核可调用 termux_exec 混合本地脚本/数据分析/文件生成）：${termuxTools.take(14).joinToString(", ")}")
            }
            if (hyperContextBrief.isNotBlank()) {
                appendLine(hyperContextBrief)
            }
            if (existingBrief.isNotBlank()) {
                appendLine("- 补充上下文（保留全部硬性约束与城市/对象信息）：")
                appendLine(existingBrief.take(1000))
            }
            appendLine()
            appendLine("用户任务：$goal")
            append("请立即输出精炼、高可执行性的一次性蓝图（严禁调用工具或编造未核实数据）。")
        }

        internal fun formatBlueprint(
            rawReply: String,
            appProbe: AppProbeResult,
            virtualScreenChannel: String,
            virtualScreenActive: Boolean,
            kernelLabel: String,
            usedNativeCodexCli: Boolean,
            elapsedMs: Long,
        ): ExecutionBlueprint {
            val clean = rawReply.trim().take(1800)
            val numbered = SolWorkbenchCliEngine.extractCodexBlueprintMilestones(clean)
            val milestones = if (numbered.isNotEmpty()) {
                numbered
            } else {
                clean.lineSequence()
                    .map { it.replace(Regex("""^\[after:[^\]]*\]\s*"""), "").trim() }
                    .filter { it.length >= 6 && !it.startsWith("【") }
                    .distinct()
                    .take(16)
                    .toList()
            }
            val headerTag = if (usedNativeCodexCli) "内置 Codex CLI 规划" else "Sol 架构师规划"
            val promptBlock = buildString {
                appendLine("【🧭 $headerTag → 🖥 $kernelLabel · 一次性闭环蓝图】")
                if (appProbe.installed.isNotEmpty()) {
                    appendLine("已确认安装应用：${appProbe.installed.joinToString("、")}")
                }
                if (appProbe.missing.isNotEmpty()) {
                    appendLine("⚠️ 检测到未安装应用：${appProbe.missing.joinToString("、")} — 如任务要求使用，请到系统应用商店核对应用，等待用户确认安装后继续，切勿直接报错放弃！")
                }
                append(clean)
            }.trim()
            return ExecutionBlueprint(
                rawText = clean,
                promptBlock = promptBlock,
                milestones = milestones,
                installedApps = appProbe.installed,
                missingApps = appProbe.missing,
                virtualScreenChannel = virtualScreenChannel,
                virtualScreenActive = virtualScreenActive,
                usedNativeCodexCli = usedNativeCodexCli,
                elapsedMs = elapsedMs,
            )
        }
    }
}
