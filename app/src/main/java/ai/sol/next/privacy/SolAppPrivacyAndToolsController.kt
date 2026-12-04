/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.privacy

import ai.sol.next.SolNextApp
import ai.sol.next.core.chat.SolConversationStore
import ai.sol.next.core.privacy.SolAiHistoryMigrator
import ai.sol.next.core.privacy.SolAiTokenAuditor
import ai.sol.next.core.privacy.SolTrackerSignatureScanner
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Unified Android Controller powering:
 *  1. **Universal Multi-AI History 1-Tap Migrator** -> directly imports threads & turns into [SolConversationStore]
 *  2. **Real AI App Token Consumption Auditor** -> runs local `127.0.0.1` loopback transparent proxy + export bloat audit
 *  3. **All-App Privacy & Tracker Monitor** -> scans installed apps via `PackageManager` + `cmd appops` via `bgHelper`
 */
class SolAppPrivacyAndToolsController(private val app: SolNextApp) {

    data class ProxyUiState(
        val running: Boolean = false,
        val localBaseUrl: String = "",
        val upstreamUrl: String = "https://api.deepseek.com/v1",
        val clientLabel: String = "第三方 AI 软件",
        val events: List<SolAiTokenAuditor.TokenAuditEvent> = emptyList(),
        val statusNote: String = "在外部 AI 软件中把 API Base URL 改为本机审计地址，即可 100% 透明实测每轮真实 Token 消耗",
    ) {
        val totalPromptTokens: Int get() = events.sumOf { it.promptTokens }
        val totalCompletionTokens: Int get() = events.sumOf { it.completionTokens }
        val totalCostUsd: Double get() = events.sumOf { it.estimatedCostUsd }
    }

    data class PrivacyMonitorState(
        val scanning: Boolean = false,
        val reports: List<SolTrackerSignatureScanner.AppPrivacyAuditReport> = emptyList(),
        val scannedAtMs: Long = 0L,
        val helperDeepOpsUsed: Boolean = false,
        val lastActionNote: String = "",
    ) {
        val highRiskCount: Int get() = reports.count { it.riskScore >= 60 }
        val totalTrackersFound: Int get() = reports.sumOf { it.detectedTrackers.size }
    }

    private var activeProxy: SolAiTokenAuditor.LocalLoopbackAuditProxy? = null

    private val _proxyState = MutableStateFlow(ProxyUiState())
    val proxyState: StateFlow<ProxyUiState> = _proxyState.asStateFlow()

    private val _privacyState = MutableStateFlow(PrivacyMonitorState())
    val privacyState: StateFlow<PrivacyMonitorState> = _privacyState.asStateFlow()

    // ── 1. Multi-AI History 1-Tap Migration ────────────────────────────────────

    fun previewHistoryImport(rawText: String, sourceHint: String = ""): SolAiHistoryMigrator.MigrationPreview =
        SolAiHistoryMigrator.parseExportContent(rawText, sourceHint)

    suspend fun importHistoryIntoSol(rawText: String, sourceHint: String = ""): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val preview = SolAiHistoryMigrator.parseExportContent(rawText, sourceHint)
        if (preview.threads.isEmpty() || preview.totalTurns == 0) {
            return@withContext false to "未识别到可迁移的对话内容，请检查导出文件或粘贴完整的 JSON / 对话记录"
        }
        var importedThreads = 0
        var importedTurns = 0
        var lastThreadId = ""
        preview.threads.take(25).forEach { migrated ->
            if (migrated.turns.isEmpty()) return@forEach
            val thread = app.conversations.createNewThread()
            lastThreadId = thread.id
            migrated.turns.forEachIndexed { idx, turn ->
                val prefixTitle = if (idx == 0 && migrated.title.isNotBlank()) "【迁移自 ${migrated.sourceApp}】${migrated.title}\n" else ""
                app.conversations.upsertTurn(
                    threadId = thread.id,
                    turn = SolConversationStore.PersistedTurn(
                        id = "mig_${UUID.randomUUID().toString().take(8)}",
                        intentText = (prefixTitle + turn.userText).trim().ifBlank { migrated.title },
                        replyText = turn.assistantText,
                        routeInfo = "迁移自 ${migrated.sourceApp}",
                        createdAtMs = turn.createdAtMs,
                    ),
                )
                importedTurns++
            }
            importedThreads++
        }
        if (lastThreadId.isNotBlank()) {
            app.conversations.selectThread(lastThreadId)
        }
        true to "✓ 已成功迁移 $importedThreads 个会话（共 $importedTurns 轮对话，来源：${preview.detectedSource}）至 Sol 对话历史！"
    }

    // ── 2. Real Token Consumption Auditor (Local Loopback Proxy + Bloat Audit) ─

    fun startTokenAuditProxy(
        upstreamUrl: String,
        clientLabel: String = "第三方 AI 软件",
    ): Pair<Boolean, String> {
        stopTokenAuditProxy()
        val cleanUp = upstreamUrl.trim().ifBlank { "https://api.deepseek.com/v1" }
        val cleanLabel = clientLabel.trim().ifBlank { "第三方 AI 软件" }
        val proxy = SolAiTokenAuditor.LocalLoopbackAuditProxy(
            upstreamBaseUrl = cleanUp,
            clientLabel = cleanLabel,
            onEvent = { ev ->
                val cur = _proxyState.value
                _proxyState.value = cur.copy(
                    events = (listOf(ev) + cur.events).take(120),
                )
            },
        )
        val (ok, msg) = proxy.start()
        if (ok) {
            activeProxy = proxy
            _proxyState.value = _proxyState.value.copy(
                running = true,
                localBaseUrl = msg,
                upstreamUrl = cleanUp,
                clientLabel = cleanLabel,
                statusNote = "✓ 本地透明审计代理运行中：$msg（仅监听本机 127.0.0.1，零数据外泄）",
            )
            return true to msg
        } else {
            _proxyState.value = _proxyState.value.copy(
                running = false,
                statusNote = msg,
            )
            return false to msg
        }
    }

    fun stopTokenAuditProxy() {
        activeProxy?.stop()
        activeProxy = null
        _proxyState.value = _proxyState.value.copy(
            running = false,
            localBaseUrl = "",
            statusNote = "本地审计代理已停止（历史统计记录仍保留，可随时清空）",
        )
    }

    fun clearTokenAuditEvents() {
        activeProxy?.events?.clear()
        _proxyState.value = _proxyState.value.copy(events = emptyList())
    }

    fun auditExportedText(rawText: String, sourceHint: String = "第三方 AI"): SolAiTokenAuditor.HistoryAuditReport =
        SolAiTokenAuditor.auditExportedHistory(rawText, sourceHint)

    // ── 3. All-App Privacy & Tracker Monitor ───────────────────────────────────

    @Suppress("DEPRECATION")
    suspend fun scanInstalledAppsPrivacy(includeSystemApps: Boolean = false) = withContext(Dispatchers.IO) {
        _privacyState.value = _privacyState.value.copy(scanning = true, lastActionNote = "正在扫描已安装应用的追踪器 SDK 与敏感权限…")
        val pm = app.packageManager
        val flags = PackageManager.GET_ACTIVITIES or
            PackageManager.GET_SERVICES or
            PackageManager.GET_RECEIVERS or
            PackageManager.GET_PROVIDERS or
            PackageManager.GET_PERMISSIONS
        val installed = runCatching { pm.getInstalledApplications(PackageManager.GET_META_DATA) }.getOrDefault(emptyList())
        val helperReady = app.bgHelper.connected.value
        val results = mutableListOf<SolTrackerSignatureScanner.AppPrivacyAuditReport>()

        for (aiInfo in installed) {
            val pkg = aiInfo.packageName ?: continue
            if (pkg == app.packageName) continue
            val isSystem = (aiInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (isSystem && !includeSystemApps) continue

            val label = runCatching { pm.getApplicationLabel(aiInfo).toString() }.getOrDefault(pkg)
            val pkgInfo = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(flags.toLong()))
                } else {
                    pm.getPackageInfo(pkg, flags)
                }
            }.getOrNull() ?: continue

            val components = buildList {
                pkgInfo.activities?.forEach { it.name?.let(::add) }
                pkgInfo.services?.forEach { it.name?.let(::add) }
                pkgInfo.receivers?.forEach { it.name?.let(::add) }
                pkgInfo.providers?.forEach { it.name?.let(::add) }
            }
            val perms = pkgInfo.requestedPermissions?.toList().orEmpty()
            val preliminary = SolTrackerSignatureScanner.auditApp(pkg, label, components, perms)
            // Deep `cmd appops get <pkg>` inspection for apps with risk >= 20 when wireless debug helper is connected!
            val ops = if (helperReady && preliminary.riskScore >= 20 && results.size < 30) {
                val dump = runCatching {
                    app.dualDriver.runInternalSelfOtaShellCommand("cmd appops get $pkg")
                }.getOrNull().orEmpty()
                SolTrackerSignatureScanner.parseAppOpsDump(dump)
            } else {
                emptyList()
            }
            val finalReport = if (ops.isNotEmpty()) {
                SolTrackerSignatureScanner.auditApp(pkg, label, components, perms, ops)
            } else {
                preliminary
            }
            results += finalReport
        }

        val sorted = results.sortedWith(
            compareByDescending<SolTrackerSignatureScanner.AppPrivacyAuditReport> { it.riskScore }
                .thenByDescending { it.detectedTrackers.size }
                .thenBy { it.appLabel.lowercase() },
        )
        _privacyState.value = PrivacyMonitorState(
            scanning = false,
            reports = sorted,
            scannedAtMs = System.currentTimeMillis(),
            helperDeepOpsUsed = helperReady,
            lastActionNote = "✓ 已完成 ${sorted.size} 款应用隐私体检：发现 ${sorted.count { it.riskScore >= 60 }} 款高风险、共检出 ${sorted.sumOf { it.detectedTrackers.size }} 个追踪器 SDK",
        )
    }

    /** Opens Android's official App Info / Permissions screen so the user can revoke permissions cleanly. */
    fun openAppPermissionSettings(packageName: String) {
        runCatching {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            app.startActivity(intent)
        }
    }

    /** Restricts a specific AppOp (e.g. `READ_CLIPBOARD` or `RUN_IN_BACKGROUND`) cleanly via wireless debug shell helper. */
    suspend fun restrictAppOp(packageName: String, opName: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (!app.bgHelper.connected.value) {
            openAppPermissionSettings(packageName)
            return@withContext false to "未连接无线调试助手，已为你打开该应用的系统权限设置页"
        }
        val safePkg = packageName.filter { it.isLetterOrDigit() || it == '.' || it == '_' }
        val safeOp = opName.filter { it.isLetterOrDigit() || it == '_' }
        if (safePkg.isBlank() || safeOp.isBlank()) return@withContext false to "参数无效"
        val out = runCatching {
            app.dualDriver.runInternalSelfOtaShellCommand("cmd appops set $safePkg $safeOp ignore")
        }.getOrElse { return@withContext false to "拦截失败：${it.message}" }.orEmpty()
        val ok = !out.contains("error", ignoreCase = true) && !out.contains("exception", ignoreCase = true)
        val msg = if (ok) "✓ 已禁止 $safePkg 后台执行 $safeOp（可随时在系统设置恢复）" else "系统返回：$out"
        _privacyState.value = _privacyState.value.copy(lastActionNote = msg)
        ok to msg
    }
}
