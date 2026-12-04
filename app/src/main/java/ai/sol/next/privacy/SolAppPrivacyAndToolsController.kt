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
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.TransactionTooLargeException
import android.provider.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream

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

    private data class PreliminaryAppCandidate(
        val packageName: String,
        val appLabel: String,
        val components: List<String>,
        val grantedPermissions: List<String>,
        val preliminary: SolTrackerSignatureScanner.AppPrivacyAuditReport,
    )

    private val proxyLock = Any()
    private val proxyGeneration = AtomicLong(0L)
    private val proxyDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sol-token-audit-proxy-io").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    @Volatile private var activeProxy: SolAiTokenAuditor.LocalLoopbackAuditProxy? = null

    private val _proxyState = MutableStateFlow(ProxyUiState())
    val proxyState: StateFlow<ProxyUiState> = _proxyState.asStateFlow()

    private val _privacyState = MutableStateFlow(PrivacyMonitorState())
    val privacyState: StateFlow<PrivacyMonitorState> = _privacyState.asStateFlow()

    // ── 1. Multi-AI History 1-Tap Migration ────────────────────────────────────

    fun previewHistoryImport(rawText: String, sourceHint: String = ""): SolAiHistoryMigrator.MigrationPreview =
        SolAiHistoryMigrator.parseExportContent(rawText, sourceHint)

    /**
     * Reads an exported history document (plain `.json`/`.md`/`.txt` OR `.zip` archive such as
     * ChatGPT / Claude / DeepSeek official data exports) using streaming [ZipInputStream] extraction.
     */
    suspend fun readHistoryTextFromUri(uri: Uri): String = withContext(Dispatchers.IO) {
        runCatching {
            val mime = app.contentResolver.getType(uri).orEmpty().lowercase(Locale.US)
            val uriPath = uri.lastPathSegment.orEmpty().lowercase(Locale.US)
            app.contentResolver.openInputStream(uri)?.use { rawIn ->
                val buffered = BufferedInputStream(rawIn, 16 * 1024)
                buffered.mark(4)
                val magic = ByteArray(4)
                val read = buffered.read(magic)
                buffered.reset()
                val looksZip = (read >= 4 && magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte() &&
                    (magic[2] == 0x03.toByte() || magic[2] == 0x05.toByte())) ||
                    mime.contains("zip") ||
                    uriPath.endsWith(".zip")
                if (looksZip) {
                    extractHistoryTextFromZip(buffered)
                } else {
                    readBoundedUtf8(buffered, MAX_IMPORT_TOTAL_BYTES)
                }
            }.orEmpty()
        }.getOrDefault("")
    }

    /**
     * Streaming `.zip` extractor (`ZipInputStream`) with strict entry-count, per-entry, and total
     * uncompressed-byte limits (zip-bomb & path-traversal safe). Prioritizes `conversations.json`.
     */
    fun extractHistoryTextFromZip(inputStream: InputStream): String {
        val entries = extractZipTextEntries(inputStream)
        if (entries.isEmpty()) return ""
        entries.firstOrNull { it.first.substringAfterLast('/').equals("conversations.json", ignoreCase = true) }
            ?.let { return it.second }
        entries.filter { it.first.endsWith(".json", ignoreCase = true) }
            .maxByOrNull { it.second.length }
            ?.let { return it.second }
        return entries.joinToString("\n\n") { it.second }
    }

    suspend fun importHistoryFromUri(uri: Uri, sourceHint: String = ""): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val mime = runCatching { app.contentResolver.getType(uri).orEmpty().lowercase(Locale.US) }.getOrDefault("")
        val uriPath = uri.lastPathSegment.orEmpty().lowercase(Locale.US)
        val rawIn = runCatching { app.contentResolver.openInputStream(uri) }.getOrNull()
            ?: return@withContext false to "无法打开所选文件，请重新选择导出记录"
        rawIn.use { stream ->
            val buffered = BufferedInputStream(stream, 16 * 1024)
            buffered.mark(4)
            val magic = ByteArray(4)
            val read = buffered.read(magic)
            buffered.reset()
            val looksZip = (read >= 4 && magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte() &&
                (magic[2] == 0x03.toByte() || magic[2] == 0x05.toByte())) ||
                mime.contains("zip") ||
                uriPath.endsWith(".zip")
            if (looksZip) {
                importHistoryFromZip(buffered, sourceHint)
            } else {
                val text = readBoundedUtf8(buffered, MAX_IMPORT_TOTAL_BYTES)
                importHistoryIntoSol(text, sourceHint)
            }
        }
    }

    suspend fun importHistoryFromZip(inputStream: InputStream, sourceHint: String = ""): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val entries = runCatching { extractZipTextEntries(inputStream) }.getOrElse { err ->
            return@withContext false to "ZIP 导出包解析失败：${err.message?.take(80) ?: err.javaClass.simpleName}"
        }
        if (entries.isEmpty()) {
            return@withContext false to "ZIP 包中未找到可迁移的 conversations.json / JSON / Markdown 对话文件"
        }
        val primaryConv = entries.firstOrNull {
            it.first.substringAfterLast('/').equals("conversations.json", ignoreCase = true)
        }
        if (primaryConv != null) {
            return@withContext importHistoryIntoSol(primaryConv.second, sourceHint)
        }
        val mergedThreads = mutableListOf<SolAiHistoryMigrator.MigratedThread>()
        var detectedSource = sourceHint
        for ((_, text) in entries) {
            val preview = SolAiHistoryMigrator.parseExportContent(text, sourceHint)
            if (preview.threads.isNotEmpty()) {
                if (detectedSource.isBlank() || detectedSource == "通用 AI") {
                    detectedSource = preview.detectedSource
                }
                mergedThreads += preview.threads
                if (mergedThreads.size >= MAX_IMPORTED_THREADS) break
            }
        }
        if (mergedThreads.isEmpty()) {
            return@withContext false to "ZIP 压缩包中未识别到有效 AI 对话记录"
        }
        importMigratedThreads(
            migratedThreads = mergedThreads.take(MAX_IMPORTED_THREADS),
            detectedSource = detectedSource.ifBlank { "ZIP 历史归档" },
        )
    }

    suspend fun importHistoryIntoSol(rawText: String, sourceHint: String = ""): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val preview = SolAiHistoryMigrator.parseExportContent(rawText, sourceHint)
        if (preview.threads.isEmpty() || preview.totalTurns == 0) {
            return@withContext false to "未识别到可迁移的对话内容，请检查导出文件或粘贴完整的 JSON / 对话记录"
        }
        importMigratedThreads(
            migratedThreads = preview.threads.take(MAX_IMPORTED_THREADS),
            detectedSource = preview.detectedSource,
        )
    }

    private fun importMigratedThreads(
        migratedThreads: List<SolAiHistoryMigrator.MigratedThread>,
        detectedSource: String,
    ): Pair<Boolean, String> {
        val builtThreads = mutableListOf<SolConversationStore.ConversationThread>()
        var importedTurns = 0
        val baseNow = System.currentTimeMillis()
        migratedThreads.forEachIndexed { idx, migrated ->
            if (migrated.turns.isEmpty()) return@forEachIndexed
            val sourceLabel = migrated.sourceApp.trim().ifBlank { detectedSource.ifBlank { "第三方 AI" } }
            val routeLabel = "对话 · 迁移自 $sourceLabel"
            val fullTitle = migrated.title
                .replace('\n', ' ')
                .trim()
                .ifBlank { migrated.turns.first().userText.replace('\n', ' ').trim().take(48) }
                .ifBlank { "迁移自 $sourceLabel" }
                .take(80)
            val persistedTurns = migrated.turns.map { turn ->
                SolConversationStore.PersistedTurn(
                    id = "mig_${UUID.randomUUID().toString().replace("-", "").take(12)}",
                    intentText = turn.userText.trim().ifBlank { fullTitle },
                    replyText = turn.assistantText,
                    routeInfo = routeLabel,
                    createdAtMs = turn.createdAtMs,
                )
            }
            val latestTs = migrated.turns.maxOfOrNull { it.createdAtMs }
                ?.takeIf { it > 0L }
                ?: migrated.createdAtMs.takeIf { it > 0L }
                ?: (baseNow - idx)
            builtThreads += SolConversationStore.ConversationThread(
                id = UUID.randomUUID().toString().replace("-", "").take(12),
                title = fullTitle,
                updatedAtMs = latestTs,
                turns = persistedTurns,
            )
            importedTurns += persistedTurns.size
        }
        if (builtThreads.isEmpty() || importedTurns == 0) {
            return false to "未识别到可迁移的有效对话轮次"
        }
        persistImportedThreadsBatch(builtThreads)
        return true to "✓ 已成功迁移 ${builtThreads.size} 个会话（共 $importedTurns 轮对话，来源：$detectedSource）至 Sol 对话历史！"
    }

    private fun persistImportedThreadsBatch(threads: List<SolConversationStore.ConversationThread>) {
        // Prefer single atomic fsync batch import when SolConversationStore.importThreads is available.
        val invokedBatch = runCatching {
            val storeClass = app.conversations.javaClass
            val method = storeClass.methods.firstOrNull { m ->
                m.name == "importThreads" &&
                    m.parameterTypes.isNotEmpty() &&
                    List::class.java.isAssignableFrom(m.parameterTypes[0])
            } ?: return@runCatching false
            when (method.parameterTypes.size) {
                1 -> {
                    method.invoke(app.conversations, threads)
                    true
                }
                2 -> {
                    val second = method.parameterTypes[1]
                    when (second) {
                        java.lang.Boolean.TYPE, java.lang.Boolean::class.java -> {
                            method.invoke(app.conversations, threads, true)
                            true
                        }
                        String::class.java -> {
                            method.invoke(app.conversations, threads, threads.first().id)
                            true
                        }
                        else -> false
                    }
                }
                else -> false
            }
        }.getOrDefault(false)
        if (invokedBatch) return

        // Fallback when store only exposes per-turn upsert API.
        var lastThreadId = ""
        threads.forEach { prepared ->
            val thread = app.conversations.createNewThread()
            lastThreadId = thread.id
            prepared.turns.forEach { turn ->
                app.conversations.upsertTurn(threadId = thread.id, turn = turn)
            }
        }
        if (lastThreadId.isNotBlank()) {
            app.conversations.selectThread(lastThreadId)
        }
    }

    private fun extractZipTextEntries(inputStream: InputStream): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        var entryCount = 0
        var totalBytes = 0
        ZipInputStream(inputStream).use { zis ->
            while (entryCount < MAX_ZIP_ENTRIES && totalBytes < MAX_IMPORT_TOTAL_BYTES) {
                val entry = zis.nextEntry ?: break
                entryCount++
                try {
                    val rawName = entry.name.orEmpty().replace('\\', '/').trim()
                    if (entry.isDirectory || rawName.isBlank()) continue
                    if (rawName.startsWith("/") || rawName.contains("..")) continue
                    if (rawName.startsWith("__MACOSX/") || rawName.substringAfterLast('/').startsWith(".")) continue
                    val lower = rawName.lowercase(Locale.US)
                    val supported = lower.endsWith(".json") || lower.endsWith(".md") || lower.endsWith(".txt") || lower.endsWith(".jsonl")
                    if (!supported) continue
                    val remainingBudget = (MAX_IMPORT_TOTAL_BYTES - totalBytes).coerceAtMost(MAX_ZIP_ENTRY_BYTES)
                    if (remainingBudget <= 0) break
                    val text = readBoundedUtf8(zis, remainingBudget)
                    if (text.isNotBlank()) {
                        totalBytes += text.toByteArray(StandardCharsets.UTF_8).size
                        out += rawName to text
                    }
                } finally {
                    runCatching { zis.closeEntry() }
                }
            }
        }
        return out
    }

    private fun readBoundedUtf8(input: InputStream, maxBytes: Int): String {
        val baos = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (total < maxBytes) {
            val want = minOf(buf.size, maxBytes - total)
            val n = input.read(buf, 0, want)
            if (n <= 0) break
            baos.write(buf, 0, n)
            total += n
        }
        return String(baos.toByteArray(), StandardCharsets.UTF_8)
    }

    // ── 2. Real Token Consumption Auditor (Local Loopback Proxy + Bloat Audit) ─

    fun startTokenAuditProxy(
        upstreamUrl: String,
        clientLabel: String = "第三方 AI 软件",
    ): Pair<Boolean, String> {
        val cleanUp = upstreamUrl.trim().ifBlank { "https://api.deepseek.com/v1" }.trimEnd('/')
        val cleanLabel = clientLabel.trim().ifBlank { "第三方 AI 软件" }
        val parsedUpstream = runCatching { cleanUp.toHttpUrlOrNull() }.getOrNull()
        val upstreamScheme = parsedUpstream?.scheme?.lowercase(Locale.US).orEmpty()
        val upstreamHost = parsedUpstream?.host?.trim()?.lowercase(Locale.US)?.removeSurrounding("[", "]").orEmpty()
        val validScheme = parsedUpstream != null &&
            parsedUpstream.username.isEmpty() &&
            parsedUpstream.password.isEmpty() &&
            when (upstreamScheme) {
                "https" -> upstreamHost.isNotEmpty()
                "http" -> upstreamHost == "127.0.0.1" ||
                    upstreamHost == "localhost" ||
                    upstreamHost == "::1" ||
                    upstreamHost == "0:0:0:0:0:0:0:1"
                else -> false
            }
        if (!validScheme) {
            val errMsg = "上游 API 地址必须使用 HTTPS 协议（或本机 127.0.0.1 / localhost）"
            _proxyState.update { it.copy(running = false, localBaseUrl = "", statusNote = errMsg) }
            return false to errMsg
        }
        val gen = proxyGeneration.incrementAndGet()
        _proxyState.update {
            it.copy(
                upstreamUrl = cleanUp,
                clientLabel = cleanLabel,
                statusNote = "正在后台启动本地透明审计代理…",
            )
        }
        app.appScope.launch(proxyDispatcher) {
            val prev = synchronized(proxyLock) {
                val old = activeProxy
                activeProxy = null
                old
            }
            runCatching { prev?.stop() }
            if (proxyGeneration.get() != gen) return@launch

            val proxy = SolAiTokenAuditor.LocalLoopbackAuditProxy(
                upstreamBaseUrl = cleanUp,
                clientLabel = cleanLabel,
                onEvent = { ev ->
                    _proxyState.update { cur ->
                        cur.copy(events = (listOf(ev) + cur.events).take(120))
                    }
                },
            )
            val (ok, msg) = runCatching { proxy.start() }.getOrElse { err ->
                false to "启动本地 Token 审计代理失败：${err.message ?: err.javaClass.simpleName}"
            }
            if (proxyGeneration.get() != gen) {
                runCatching { proxy.stop() }
                return@launch
            }
            if (ok) {
                synchronized(proxyLock) { activeProxy = proxy }
                _proxyState.update {
                    it.copy(
                        running = true,
                        localBaseUrl = msg,
                        upstreamUrl = cleanUp,
                        clientLabel = cleanLabel,
                        statusNote = "✓ 本地透明审计代理运行中：$msg（仅监听本机 127.0.0.1，零数据外泄）",
                    )
                }
            } else {
                _proxyState.update {
                    it.copy(
                        running = false,
                        localBaseUrl = "",
                        statusNote = msg,
                    )
                }
            }
        }
        return true to "正在后台启动本地透明审计代理…"
    }

    fun stopTokenAuditProxy() {
        proxyGeneration.incrementAndGet()
        _proxyState.update {
            it.copy(
                running = false,
                localBaseUrl = "",
                statusNote = "本地审计代理已停止（历史统计记录仍保留，可随时清空）",
            )
        }
        app.appScope.launch(proxyDispatcher) {
            val prev = synchronized(proxyLock) {
                val old = activeProxy
                activeProxy = null
                old
            }
            runCatching { prev?.stop() }
        }
    }

    fun clearTokenAuditEvents() {
        synchronized(proxyLock) { activeProxy?.events?.clear() }
        _proxyState.update { it.copy(events = emptyList()) }
    }

    fun auditExportedText(rawText: String, sourceHint: String = "第三方 AI"): SolAiTokenAuditor.HistoryAuditReport =
        SolAiTokenAuditor.auditExportedHistory(rawText, sourceHint)

    // ── 3. All-App Privacy & Tracker Monitor ───────────────────────────────────

    @Suppress("DEPRECATION")
    suspend fun scanInstalledAppsPrivacy(includeSystemApps: Boolean = false) = withContext(Dispatchers.IO) {
        _privacyState.update {
            it.copy(scanning = true, lastActionNote = "正在扫描已安装应用的追踪器 SDK 与敏感权限…")
        }
        try {
            val pm = app.packageManager
            val installed = runCatching { pm.getInstalledApplications(PackageManager.GET_META_DATA) }
                .getOrDefault(emptyList())
            val candidates = mutableListOf<PreliminaryAppCandidate>()

            // Pass 1: Scan manifest components + actually-GRANTED permissions for every app,
            // with split-flag fallback on TransactionTooLargeException so mega-apps are never skipped.
            for (aiInfo in installed) {
                val pkg = aiInfo.packageName ?: continue
                if (pkg == app.packageName) continue
                val isSystem = (aiInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                if (isSystem && !includeSystemApps) continue

                val label = runCatching { pm.getApplicationLabel(aiInfo).toString() }.getOrDefault(pkg)
                val extracted = loadPackageComponentsAndGrantedPermissions(pm, pkg) ?: continue
                val (components, grantedPerms) = extracted
                val preliminary = SolTrackerSignatureScanner.auditApp(pkg, label, components, grantedPerms)
                candidates += PreliminaryAppCandidate(
                    packageName = pkg,
                    appLabel = label,
                    components = components,
                    grantedPermissions = grantedPerms,
                    preliminary = preliminary,
                )
            }

            // Sort by preliminary risk descending BEFORE selecting the top-30 highest-risk apps for deep appops!
            val rankedCandidates = candidates.sortedWith(
                compareByDescending<PreliminaryAppCandidate> { it.preliminary.riskScore }
                    .thenByDescending { it.preliminary.detectedTrackers.size }
                    .thenBy { it.appLabel.lowercase(Locale.ROOT) },
            )

            val helperConnectedAtStart = app.bgHelper.connected.value
            var deepOpsSucceeded = 0
            val finalReports = ArrayList<SolTrackerSignatureScanner.AppPrivacyAuditReport>(rankedCandidates.size)

            rankedCandidates.forEachIndexed { idx, candidate ->
                val shouldInspectAppOps = idx < DEEP_APPOPS_TOP_N &&
                    helperConnectedAtStart &&
                    app.bgHelper.connected.value
                val ops = if (shouldInspectAppOps) {
                    val safePkg = sanitizePackageName(candidate.packageName)
                    if (safePkg != null) {
                        val shellCmd = buildAppOpsGetCommand(safePkg)
                        val res = runCatching { app.bgHelper.runShellCommand(shellCmd) }.getOrNull()
                        if (res != null && res.first == 0) {
                            deepOpsSucceeded++
                            SolTrackerSignatureScanner.parseAppOpsDump(res.second)
                        } else {
                            emptyList()
                        }
                    } else {
                        emptyList()
                    }
                } else {
                    emptyList()
                }
                finalReports += if (ops.isNotEmpty()) {
                    SolTrackerSignatureScanner.auditApp(
                        packageName = candidate.packageName,
                        appLabel = candidate.appLabel,
                        componentClassNames = candidate.components,
                        requestedPermissions = candidate.grantedPermissions,
                        recentOps = ops,
                    )
                } else {
                    candidate.preliminary
                }
            }

            val sorted = finalReports.sortedWith(
                compareByDescending<SolTrackerSignatureScanner.AppPrivacyAuditReport> { it.riskScore }
                    .thenByDescending { it.detectedTrackers.size }
                    .thenBy { it.appLabel.lowercase(Locale.ROOT) },
            )
            val deepOpsUsed = deepOpsSucceeded > 0
            val helperSuffix = when {
                deepOpsUsed -> "（已深度核验 Top $deepOpsSucceeded 高风险应用 AppOps 行为）"
                helperConnectedAtStart -> "（无线调试助手 AppOps 查询未返回数据，已展示权限与 SDK 审计结果）"
                else -> ""
            }
            _privacyState.value = PrivacyMonitorState(
                scanning = false,
                reports = sorted,
                scannedAtMs = System.currentTimeMillis(),
                helperDeepOpsUsed = deepOpsUsed,
                lastActionNote = "✓ 已完成 ${sorted.size} 款应用隐私体检：发现 ${sorted.count { it.riskScore >= 60 }} 款高风险、共检出 ${sorted.sumOf { it.detectedTrackers.size }} 个追踪器 SDK$helperSuffix",
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            _privacyState.update {
                it.copy(
                    scanning = false,
                    lastActionNote = "隐私扫描异常：${t.message?.take(100) ?: t.javaClass.simpleName}",
                )
            }
        } finally {
            _privacyState.update { if (it.scanning) it.copy(scanning = false) else it }
        }
    }

    @Suppress("DEPRECATION")
    private fun loadPackageComponentsAndGrantedPermissions(
        pm: PackageManager,
        pkg: String,
    ): Pair<List<String>, List<String>>? {
        val combinedFlags = PackageManager.GET_ACTIVITIES or
            PackageManager.GET_SERVICES or
            PackageManager.GET_RECEIVERS or
            PackageManager.GET_PROVIDERS or
            PackageManager.GET_PERMISSIONS
        try {
            val pkgInfo = getPackageInfoCompat(pm, pkg, combinedFlags)
            return collectComponents(pkgInfo) to extractGrantedPermissions(pkgInfo)
        } catch (_: PackageManager.NameNotFoundException) {
            return null
        } catch (err: Throwable) {
            if (!isBinderTooLargeError(err)) return null
        }

        // Split-flag fallback for mega-apps (WeChat / Taobao / Douyin / Alipay) that exceed the 1MB Binder IPC cap
        val components = ArrayList<String>(128)
        var grantedPermissions: List<String> = emptyList()
        var anySucceeded = false

        val splitFlags = intArrayOf(
            PackageManager.GET_ACTIVITIES,
            PackageManager.GET_SERVICES,
            PackageManager.GET_RECEIVERS,
            PackageManager.GET_PROVIDERS,
            PackageManager.GET_PERMISSIONS,
        )
        for (flag in splitFlags) {
            try {
                val info = getPackageInfoCompat(pm, pkg, flag)
                anySucceeded = true
                if (flag == PackageManager.GET_PERMISSIONS) {
                    grantedPermissions = extractGrantedPermissions(info)
                } else {
                    components += collectComponents(info)
                }
            } catch (_: PackageManager.NameNotFoundException) {
                return null
            } catch (_: Throwable) {
                // Keep collecting the remaining flags even if one massive component table overflows Binder.
            }
        }
        return if (anySucceeded) components to grantedPermissions else null
    }

    @Suppress("DEPRECATION")
    private fun getPackageInfoCompat(pm: PackageManager, pkg: String, flags: Int): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageInfo(pkg, flags)
        }

    private fun isBinderTooLargeError(err: Throwable): Boolean {
        var cur: Throwable? = err
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur is TransactionTooLargeException) return true
            val msg = cur.message.orEmpty()
            if (msg.contains("TransactionTooLarge", ignoreCase = true) ||
                msg.contains("Package manager has died", ignoreCase = true)
            ) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    private fun collectComponents(pkgInfo: PackageInfo): List<String> = buildList {
        pkgInfo.activities?.forEach { it.name?.let(::add) }
        pkgInfo.services?.forEach { it.name?.let(::add) }
        pkgInfo.receivers?.forEach { it.name?.let(::add) }
        pkgInfo.providers?.forEach { it.name?.let(::add) }
    }

    private fun extractGrantedPermissions(pkgInfo: PackageInfo): List<String> {
        val requested = pkgInfo.requestedPermissions ?: return emptyList()
        val permFlags = pkgInfo.requestedPermissionsFlags ?: return emptyList()
        return buildList(requested.size) {
            for (i in requested.indices) {
                val flag = permFlags.getOrNull(i) ?: 0
                if ((flag and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0) {
                    requested[i]?.let(::add)
                }
            }
        }
    }

    private fun sanitizePackageName(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 256) return null
        return if (trimmed.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }) trimmed else null
    }

    private fun sanitizeOpName(raw: String): String? {
        val trimmed = raw.trim().uppercase(Locale.US)
        if (trimmed.isEmpty() || trimmed.length > 64) return null
        return if (trimmed.all { it in 'A'..'Z' || it in '0'..'9' || it == '_' }) trimmed else null
    }

    private fun buildAppOpsGetCommand(safePkg: String): String =
        "out=\$(cmd appops get $safePkg 2>&1); rc=\$?; if [ \$rc -ne 0 ]; then exit \$rc; fi; " +
            "echo \"\$out\" | grep -E '$TRACKED_APPOPS_GREP_REGEX' || true"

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
            val msg = "未连接无线调试助手，已为你打开该应用的系统权限设置页"
            _privacyState.update { it.copy(lastActionNote = msg) }
            return@withContext false to msg
        }
        val safePkg = sanitizePackageName(packageName)
        val safeOp = sanitizeOpName(opName)
        if (safePkg == null || safeOp == null) {
            val msg = "参数无效，无法执行 AppOps 拦截"
            _privacyState.update { it.copy(lastActionNote = msg) }
            return@withContext false to msg
        }
        val res = runCatching {
            app.bgHelper.runShellCommand("cmd appops set $safePkg $safeOp ignore")
        }.getOrElse { err ->
            val msg = "拦截失败：${err.message?.take(100) ?: err.javaClass.simpleName}"
            _privacyState.update { it.copy(lastActionNote = msg) }
            return@withContext false to msg
        }
        if (res == null) {
            val msg = "拦截失败：无线调试助手已断开或无响应，请重新连接后重试"
            _privacyState.update { it.copy(lastActionNote = msg) }
            return@withContext false to msg
        }
        val (exitCode, out) = res
        val ok = exitCode == 0 &&
            !out.contains("error", ignoreCase = true) &&
            !out.contains("exception", ignoreCase = true)
        val msg = if (ok) {
            "✓ 已禁止 $safePkg 后台执行 $safeOp（可随时在系统设置恢复）"
        } else {
            val detail = out.trim().take(160).ifBlank { "exit=$exitCode" }
            "拦截失败（exit=$exitCode）：$detail"
        }
        _privacyState.update { it.copy(lastActionNote = msg) }
        ok to msg
    }

    companion object {
        private const val DEEP_APPOPS_TOP_N = 30
        private const val MAX_IMPORTED_THREADS = 25
        private const val MAX_ZIP_ENTRIES = 64
        private const val MAX_ZIP_ENTRY_BYTES = 16 * 1024 * 1024
        private const val MAX_IMPORT_TOTAL_BYTES = 24 * 1024 * 1024
        private const val TRACKED_APPOPS_GREP_REGEX =
            "^[[:space:]]*([Uu]id[[:space:]]+[Mm]ode:[[:space:]]*)?(READ_CLIPBOARD|RECORD_AUDIO|CAMERA|FINE_LOCATION|COARSE_LOCATION|READ_CONTACTS|READ_SMS|READ_MEDIA_IMAGES|SYSTEM_ALERT_WINDOW)[[:space:]]*:"
    }
}
