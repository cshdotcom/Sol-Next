/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.core.privacy.SolAiHistoryMigrator
import ai.sol.next.core.privacy.SolAiTokenAuditor
import ai.sol.next.i18n.solTr
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.ZipInputStream

private const val MAX_INLINE_TEXTFIELD_CHARS = 12_000
private const val MAX_PICKED_READ_BYTES = 12 * 1024 * 1024

private fun queryDocumentDisplayName(context: Context, uri: Uri): String {
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val name = cursor.getString(idx).orEmpty().trim()
                    if (name.isNotEmpty()) return name
                }
            }
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "export_file" } ?: "export_file"
}

/**
 * Safely reads a picked SAF document on [Dispatchers.IO]:
 * detects ZIP magic bytes (`PK\x03\x04`) and stream-extracts `conversations.json` (or first `.json`/`.md`/`.txt`)
 * using [ZipInputStream] with bounded memory so large ChatGPT/Claude ZIP exports never OOM or corrupt UTF-8!
 */
private suspend fun readPickedExportDocumentSafely(
    context: Context,
    app: SolNextApp,
    uri: Uri,
): Pair<String, String> = withContext(Dispatchers.IO) {
    val fileName = queryDocumentDisplayName(context, uri)
    // Prefer controller's ZIP-aware bounded reader first; fall back to local streaming ZIP/UTF-8 reader if empty.
    val fromController = runCatching { app.privacyTools.readHistoryTextFromUri(uri) }.getOrDefault("")
    if (fromController.isNotBlank()) return@withContext fileName to fromController

    val fallbackText = runCatching {
        context.contentResolver.openInputStream(uri)?.use { rawIn ->
            val buffered = BufferedInputStream(rawIn, 16 * 1024)
            buffered.mark(4)
            val magic = ByteArray(4)
            val n = buffered.read(magic)
            buffered.reset()
            val isZip = (n >= 4 && magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte() &&
                (magic[2] == 0x03.toByte() || magic[2] == 0x05.toByte())) ||
                fileName.endsWith(".zip", ignoreCase = true)
            if (isZip) {
                extractPrimaryTextFromZipStream(buffered)
            } else {
                readStreamBoundedUtf8(buffered, MAX_PICKED_READ_BYTES)
            }
        }.orEmpty()
    }.getOrDefault("")
    fileName to fallbackText
}

private fun extractPrimaryTextFromZipStream(input: InputStream): String {
    var firstTextEntry: String? = null
    ZipInputStream(input).use { zis ->
        var entriesSeen = 0
        while (entriesSeen < 128) {
            val entry = zis.nextEntry ?: break
            entriesSeen++
            try {
                val name = entry.name.orEmpty().replace('\\', '/').trim()
                if (entry.isDirectory || name.isBlank() || name.contains("..") || name.startsWith("__MACOSX/")) continue
                val lower = name.lowercase(Locale.US)
                val base = lower.substringAfterLast('/')
                if (base == "conversations.json") {
                    val content = readStreamBoundedUtf8(zis, MAX_PICKED_READ_BYTES)
                    if (content.isNotBlank()) return content
                } else if (firstTextEntry == null && (lower.endsWith(".json") || lower.endsWith(".md") || lower.endsWith(".txt"))) {
                    val content = readStreamBoundedUtf8(zis, MAX_PICKED_READ_BYTES)
                    if (content.isNotBlank()) firstTextEntry = content
                }
            } finally {
                runCatching { zis.closeEntry() }
            }
        }
    }
    return firstTextEntry.orEmpty()
}

private fun readStreamBoundedUtf8(input: InputStream, maxBytes: Int): String {
    val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
    val buf = ByteArray(8 * 1024)
    var total = 0
    while (total < maxBytes) {
        val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
        if (n <= 0) break
        out.write(buf, 0, n)
        total += n
    }
    return String(out.toByteArray(), StandardCharsets.UTF_8)
}

private fun isProxyErrorStatus(running: Boolean, note: String): Boolean {
    if (running || note.isBlank()) return false
    val lower = note.lowercase(Locale.US)
    return lower.contains("失败") ||
        lower.contains("必须") ||
        lower.contains("错误") ||
        lower.contains("无效") ||
        lower.contains("异常") ||
        lower.contains("failed") ||
        lower.contains("error")
}

/**
 * **Sol Power Toolbox (`AI 历史迁移 · 真实 Token 消耗检测 · 全机隐私追踪卫士`)**
 *
 * 3 focused tabs, 100% on-device privacy-preserving:
 *  - Tab 0 (`tab_migrate`): 1-Tap AI Chat History Migration (Universal JSON / ZIP / ChatGPT / Claude / DeepSeek / Kimi / Doubao / Cherry Studio / Markdown)
 *  - Tab 1 (`tab_token_audit`): Real Token Consumption Auditor (Local `127.0.0.1` Loopback Transparent Proxy + Offline Export Bloat Analysis)
 *  - Tab 2 (`tab_privacy_monitor`): All-App Privacy & Tracker Monitor (30+ Tracker SDK signatures + live `cmd appops` inspection & 1-tap restriction)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SolPowerToolboxSheet(
    palette: OrbitPalette,
    app: SolNextApp,
    initialSubTabId: String? = null,
    onDismiss: () -> Unit,
    onOpenImportedConversations: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val proxyState by app.privacyTools.proxyState.collectAsState()
    val privacyState by app.privacyTools.privacyState.collectAsState()

    var activeTab by remember(initialSubTabId) {
        mutableIntStateOf(
            when (initialSubTabId) {
                "tab_token_audit" -> 1
                "tab_privacy_monitor" -> 2
                else -> 0
            },
        )
    }

    // Tab 0 state (Migration — large file payloads stay OUT of OutlinedTextField to avoid OOM/ANR!)
    var sourceAppHint by remember { mutableStateOf("通用 AI") }
    var rawHistoryText by remember { mutableStateOf("") }
    var loadedHistoryFileText by remember { mutableStateOf<String?>(null) }
    var loadedHistoryFileName by remember { mutableStateOf<String?>(null) }
    var readingHistoryFile by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<SolAiHistoryMigrator.MigrationPreview?>(null) }
    var previewLoading by remember { mutableStateOf(false) }
    var migrationStatus by remember { mutableStateOf<String?>(null) }
    var migrationOk by remember { mutableStateOf(true) }
    var importedReadyToView by remember { mutableStateOf(false) }
    var migrating by remember { mutableStateOf(false) }

    val effectiveHistoryText = loadedHistoryFileText ?: rawHistoryText

    LaunchedEffect(effectiveHistoryText, sourceAppHint) {
        if (effectiveHistoryText.isBlank()) {
            preview = null
            previewLoading = false
            return@LaunchedEffect
        }
        previewLoading = true
        val parsed = withContext(Dispatchers.Default) {
            runCatching { app.privacyTools.previewHistoryImport(effectiveHistoryText, sourceAppHint) }.getOrNull()
        }
        preview = parsed
        previewLoading = false
    }

    // Tab 1 state (Token Auditor — large file payloads also kept OUT of OutlinedTextField!)
    var upstreamUrlDraft by remember { mutableStateOf(proxyState.upstreamUrl) }
    var clientLabelDraft by remember { mutableStateOf(proxyState.clientLabel) }
    var proxyCopiedNotice by remember { mutableStateOf<String?>(null) }
    var offlineAuditText by remember { mutableStateOf("") }
    var loadedAuditFileText by remember { mutableStateOf<String?>(null) }
    var loadedAuditFileName by remember { mutableStateOf<String?>(null) }
    var auditingOffline by remember { mutableStateOf(false) }
    var offlineAuditError by remember { mutableStateOf<String?>(null) }
    var offlineAuditReport by remember { mutableStateOf<SolAiTokenAuditor.HistoryAuditReport?>(null) }

    val effectiveAuditText = loadedAuditFileText ?: offlineAuditText

    // Tab 2 state (Privacy Monitor)
    var privacyFilter by remember { mutableStateOf("risky") } // risky | trackers | all
    var expandedPkg by remember { mutableStateOf<String?>(null) }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val targetTab = activeTab
            scope.launch {
                if (targetTab == 0) {
                    readingHistoryFile = true
                    importedReadyToView = false
                } else {
                    auditingOffline = true
                    offlineAuditError = null
                }
                try {
                    val (fileName, content) = readPickedExportDocumentSafely(context, app, uri)
                    if (content.isBlank()) {
                        if (targetTab == 0) {
                            migrationOk = false
                            migrationStatus = "未能从「$fileName」读取到文本或 conversations.json，请确认是有效的 JSON / ZIP / Markdown 导出文件"
                        } else {
                            offlineAuditError = "未能从「$fileName」读取到有效导出内容，请更换文件重试"
                        }
                    } else if (targetTab == 0) {
                        rawHistoryText = ""
                        loadedHistoryFileText = content
                        loadedHistoryFileName = fileName
                        migrationOk = true
                        migrationStatus = "✓ 已安全读取「$fileName」（${content.length} 字符），请核对下方解析预览后一键迁移"
                    } else if (targetTab == 1) {
                        offlineAuditText = ""
                        loadedAuditFileText = content
                        loadedAuditFileName = fileName
                        val report = withContext(Dispatchers.Default) {
                            runCatching { app.privacyTools.auditExportedText(content, "") }.getOrNull()
                        }
                        if (report != null) {
                            offlineAuditReport = report
                            offlineAuditError = null
                        } else {
                            offlineAuditError = "解析「$fileName」失败，请确认文件格式有效"
                        }
                    }
                } finally {
                    readingHistoryFile = false
                    auditingOffline = false
                }
            }
        }
    }

    fun launchSafeFilePicker(mimeTypes: Array<String>) {
        runCatching { filePicker.launch(mimeTypes) }.onFailure { err ->
            val msg = "无法打开系统文件选择器：${err.message ?: "请检查系统文件管理组件"}"
            if (activeTab == 0) {
                migrationOk = false
                migrationStatus = msg
            } else {
                offlineAuditError = msg
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.sheetBg,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 520.dp)
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .testTag("sol-power-toolbox-sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = solTr("AI 迁移 · Token 审计 · 隐私追踪卫士", "AI Migration · Token Auditor · Privacy Guard"),
                style = SolType.Title.copy(fontSize = 18.5.sp, fontWeight = FontWeight.SemiBold),
                color = palette.ink,
            )

            // 3-Tab Switcher
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(
                    0 to "📦 ${solTr("AI 历史迁移", "AI Migration")}",
                    1 to "📊 ${solTr("真实 Token 检测", "Token Auditor")}",
                    2 to "🛡️ ${solTr("隐私追踪监测", "Privacy Guard")}",
                ).forEach { (idx, label) ->
                    FilterChip(
                        selected = activeTab == idx,
                        onClick = { activeTab = idx },
                        label = { Text(label, fontSize = 12.sp, maxLines = 1, softWrap = false) },
                    )
                }
            }

            when (activeTab) {
                0 -> {
                    // ── Tab 0: Universal Multi-AI History 1-Tap Migration ──
                    Text(
                        text = solTr(
                            "选择来源软件，导入导出文件（ZIP / JSON / TXT / Markdown）或直接粘贴聊天记录，100% 本机解析零上传：",
                            "Pick source app, load exported ZIP/JSON/TXT/Markdown or paste chat history — 100% on-device:",
                        ),
                        style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                        color = palette.ink3,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf("通用 AI", "ChatGPT", "Claude", "DeepSeek", "Kimi", "豆包", "Cherry Studio", "Markdown").forEach { src ->
                            FilterChip(
                                selected = sourceAppHint == src,
                                onClick = { sourceAppHint = src },
                                label = { Text(src, fontSize = 11.5.sp, maxLines = 1, softWrap = false) },
                            )
                        }
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !readingHistoryFile && !migrating,
                            onClick = {
                                launchSafeFilePicker(
                                    arrayOf("application/zip", "application/json", "text/plain", "text/markdown", "*/*"),
                                )
                            },
                            shape = SolShapes.Pill,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                if (readingHistoryFile) solTr("读取文件中…", "Reading…") else "📂 ${solTr("选择导出文件", "Pick File")}",
                                fontSize = 12.sp,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                        OutlinedButton(
                            enabled = !readingHistoryFile && !migrating,
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val clip = cm?.primaryClip
                                    ?.takeIf { it.itemCount > 0 }
                                    ?.getItemAt(0)
                                    ?.coerceToText(context)
                                    ?.toString()
                                    .orEmpty()
                                if (clip.isBlank()) {
                                    migrationOk = false
                                    migrationStatus = "剪贴板为空，请先复制导出的 AI 对话记录"
                                } else if (clip.length > MAX_INLINE_TEXTFIELD_CHARS) {
                                    rawHistoryText = ""
                                    loadedHistoryFileText = clip
                                    loadedHistoryFileName = "剪贴板文本"
                                    migrationOk = true
                                    migrationStatus = "✓ 已从剪贴板载入大文本（${clip.length} 字符），已绕过输入框防止卡顿"
                                } else {
                                    loadedHistoryFileText = null
                                    loadedHistoryFileName = null
                                    rawHistoryText = clip
                                }
                            },
                            shape = SolShapes.Pill,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("📋 ${solTr("从剪贴板粘贴", "Paste")}", fontSize = 12.sp, maxLines = 1, softWrap = false)
                        }
                    }

                    if (loadedHistoryFileText != null) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = palette.surfaceHigh,
                            border = BorderStroke(0.85.dp, palette.blue.copy(alpha = 0.45f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = "📄 ${loadedHistoryFileName ?: "export_file"}",
                                        style = SolType.BodyStrong.copy(fontSize = 13.sp),
                                        color = palette.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = solTr(
                                            "已载入 ${loadedHistoryFileText!!.length} 字符（独立缓冲区防卡顿）",
                                            "Loaded ${loadedHistoryFileText!!.length} chars (buffered safely)",
                                        ),
                                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                                        color = palette.ink3,
                                    )
                                }
                                TextButton(
                                    onClick = {
                                        loadedHistoryFileText = null
                                        loadedHistoryFileName = null
                                        preview = null
                                        migrationStatus = null
                                    },
                                ) {
                                    Text(solTr("清除", "Clear"), color = palette.red, fontSize = 12.sp)
                                }
                            }
                        }
                    } else {
                        OutlinedTextField(
                            value = rawHistoryText,
                            onValueChange = { rawHistoryText = it },
                            label = { Text(solTr("粘贴 $sourceAppHint 导出的 JSON 或聊天记录文本", "Paste $sourceAppHint JSON or chat text")) },
                            minLines = 4,
                            maxLines = 7,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    if (readingHistoryFile || previewLoading) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(3.dp)
                                    .clip(SolShapes.Pill),
                                color = palette.blue,
                                trackColor = palette.blueContainer.copy(alpha = 0.4f),
                            )
                            Text(
                                text = if (readingHistoryFile) solTr("正在后台解压/读取文件…", "Reading file on IO thread…") else solTr("正在后台解析会话结构…", "Parsing conversations…"),
                                style = SolType.Micro.copy(fontSize = 11.5.sp),
                                color = palette.ink3,
                            )
                        }
                    }

                    val curPreview = preview
                    if (curPreview != null && curPreview.totalTurns > 0) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = palette.blueContainer.copy(alpha = 0.45f),
                            border = BorderStroke(0.75.dp, palette.blue.copy(alpha = 0.35f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "✓ 自动识别：${curPreview.detectedSource} · ${curPreview.threads.size} 个会话 · ${curPreview.totalTurns} 轮对话",
                                    style = SolType.BodyStrong.copy(fontSize = 13.sp),
                                    color = palette.ink,
                                )
                                Text(
                                    text = "估算净内容量：${curPreview.estimatedTokens} tokens · 将完整保留所有上下文写入 Sol 对话列表",
                                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                                    color = palette.ink3,
                                )
                            }
                        }
                    }

                    if (!migrationStatus.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (migrationOk) palette.greenSoft else palette.redSoft,
                            border = BorderStroke(0.75.dp, (if (migrationOk) palette.green else palette.red).copy(alpha = 0.35f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = migrationStatus!!,
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                color = if (migrationOk) palette.green else palette.red,
                                modifier = Modifier.padding(10.dp),
                            )
                        }
                    }

                    if (importedReadyToView) {
                        OutlinedButton(
                            onClick = {
                                if (onOpenImportedConversations != null) {
                                    onOpenImportedConversations()
                                } else {
                                    onDismiss()
                                }
                            },
                            shape = SolShapes.Pill,
                            border = BorderStroke(1.dp, palette.green),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                solTr("立即查看导入的对话 ›", "View Imported Conversations ›"),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.green,
                            )
                        }
                    }

                    Button(
                        enabled = effectiveHistoryText.isNotBlank() && !migrating && !readingHistoryFile,
                        onClick = {
                            val payloadToImport = effectiveHistoryText
                            migrating = true
                            importedReadyToView = false
                            scope.launch {
                                try {
                                    val (ok, msg) = app.privacyTools.importHistoryIntoSol(payloadToImport, sourceAppHint)
                                    migrationOk = ok
                                    migrationStatus = msg
                                    if (ok) {
                                        rawHistoryText = ""
                                        loadedHistoryFileText = null
                                        loadedHistoryFileName = null
                                        preview = null
                                        importedReadyToView = true
                                    }
                                } finally {
                                    migrating = false
                                }
                            }
                        },
                        shape = SolShapes.Pill,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            if (migrating) solTr("正在迁移至 Sol Next…", "Migrating to Sol Next…")
                            else solTr("一键迁移至 Sol 对话历史", "Import Into Sol History"),
                            fontSize = 13.5.sp,
                        )
                    }
                }

                1 -> {
                    // ── Tab 1: Real Token Consumption Auditor (Local Loopback Proxy + Bloat Audit) ──
                    val proxyHasError = isProxyErrorStatus(proxyState.running, proxyState.statusNote)
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = when {
                            proxyState.running -> palette.greenSoft
                            proxyHasError -> palette.redSoft
                            else -> palette.surface
                        },
                        border = BorderStroke(
                            0.85.dp,
                            when {
                                proxyState.running -> palette.green
                                proxyHasError -> palette.red.copy(alpha = 0.55f)
                                else -> palette.border
                            },
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    solTr("模式 1：本机 127.0.0.1 透明审计代理（实测真实消耗）", "Mode 1: Local 127.0.0.1 Transparent Audit Proxy"),
                                    style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                                    color = palette.ink,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = when {
                                        proxyState.running -> solTr("监听中 ✓", "Listening ✓")
                                        proxyHasError -> solTr("启动失败", "Failed")
                                        else -> solTr("未启动", "Stopped")
                                    },
                                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                    color = when {
                                        proxyState.running -> palette.green
                                        proxyHasError -> palette.red
                                        else -> palette.ink3
                                    },
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                            Text(
                                text = proxyState.statusNote,
                                style = SolType.Micro.copy(
                                    fontSize = 11.5.sp,
                                    lineHeight = 16.sp,
                                    fontWeight = if (proxyHasError) FontWeight.Medium else FontWeight.Normal,
                                ),
                                color = if (proxyHasError) palette.red else palette.ink2,
                            )
                            OutlinedTextField(
                                value = upstreamUrlDraft,
                                onValueChange = { upstreamUrlDraft = it },
                                label = { Text(solTr("真实上游 API Base URL", "Upstream API Base URL")) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = clientLabelDraft,
                                onValueChange = { clientLabelDraft = it },
                                label = { Text(solTr("被测软件标签（如 外部 AI / Cherry Studio）", "Client Label (e.g. Cherry Studio)")) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        proxyCopiedNotice = null
                                        if (proxyState.running) {
                                            app.privacyTools.stopTokenAuditProxy()
                                        } else {
                                            app.privacyTools.startTokenAuditProxy(upstreamUrlDraft, clientLabelDraft)
                                        }
                                    },
                                    shape = SolShapes.Pill,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        if (proxyState.running) solTr("停止审计代理", "Stop Proxy") else solTr("启动本机审计代理", "Start Local Proxy"),
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                                if (proxyState.localBaseUrl.isNotBlank()) {
                                    OutlinedButton(
                                        onClick = {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText("Sol Audit Proxy URL", proxyState.localBaseUrl))
                                            proxyCopiedNotice = "✓ 已复制本地审计地址：${proxyState.localBaseUrl}"
                                        },
                                        shape = SolShapes.Pill,
                                    ) {
                                        Text(solTr("复制本地地址", "Copy URL"), fontSize = 12.sp, maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                            if (!proxyCopiedNotice.isNullOrBlank()) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = palette.greenSoft,
                                    border = BorderStroke(0.75.dp, palette.green.copy(alpha = 0.35f)),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = proxyCopiedNotice!!,
                                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                            color = palette.green,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            text = "✕",
                                            color = palette.green,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.clickable { proxyCopiedNotice = null }.padding(start = 6.dp),
                                        )
                                    }
                                }
                            }
                            if (proxyState.events.isNotEmpty()) {
                                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = String.format(
                                            Locale.US,
                                            "实测累计：输入 %d · 输出 %d · 约 \$%.4f",
                                            proxyState.totalPromptTokens,
                                            proxyState.totalCompletionTokens,
                                            proxyState.totalCostUsd,
                                        ),
                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                                        color = palette.ink,
                                    )
                                    TextButton(onClick = { app.privacyTools.clearTokenAuditEvents() }) { Text(solTr("清空", "Clear"), fontSize = 11.5.sp) }
                                }
                                proxyState.events.take(10).forEach { ev ->
                                    Surface(shape = RoundedCornerShape(10.dp), color = palette.bg.copy(alpha = 0.7f), modifier = Modifier.fillMaxWidth()) {
                                        Column(Modifier.padding(9.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                text = "${ev.clientLabel} · ${ev.model} · ${ev.latencyMs}ms ${if (ev.exactFromUsageHeader) "✓精确Usage" else "~估算"}",
                                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                                color = palette.ink,
                                            )
                                            Text(
                                                text = "Prompt ${ev.promptTokens} (隐藏System≈${ev.systemPromptTokens}, 缓存${ev.cachedTokens}) + Output ${ev.completionTokens} = ${ev.totalTokens} tok",
                                                style = SolType.Micro.copy(fontSize = 11.sp, fontFeatureSettings = "tnum"),
                                                color = palette.ink3,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Mode 2: Offline Export History Bloat Auditor
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = palette.surface,
                        border = BorderStroke(0.75.dp, palette.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                solTr("模式 2：导出记录 Token 真实膨胀率精算", "Mode 2: Exported History Token Bloat Audit"),
                                style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                                color = palette.ink,
                            )
                            if (loadedAuditFileText != null) {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = palette.surfaceHigh,
                                    border = BorderStroke(0.75.dp, palette.blue.copy(alpha = 0.4f)),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                "📄 ${loadedAuditFileName ?: "export_file"}",
                                                style = SolType.BodyStrong.copy(fontSize = 12.5.sp),
                                                color = palette.ink,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                "${loadedAuditFileText!!.length} 字符（已独立缓冲）",
                                                style = SolType.Micro.copy(fontSize = 11.sp),
                                                color = palette.ink3,
                                            )
                                        }
                                        TextButton(
                                            onClick = {
                                                loadedAuditFileText = null
                                                loadedAuditFileName = null
                                                offlineAuditReport = null
                                            },
                                        ) {
                                            Text(solTr("清除", "Clear"), color = palette.red, fontSize = 11.5.sp)
                                        }
                                    }
                                }
                            } else {
                                OutlinedTextField(
                                    value = offlineAuditText,
                                    onValueChange = { offlineAuditText = it },
                                    placeholder = { Text(solTr("粘贴第三方 AI 软件的聊天导出记录或点下方选择文件…", "Paste exported chat log or pick a file below…"), fontSize = 12.sp) },
                                    minLines = 3,
                                    maxLines = 5,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    enabled = !auditingOffline,
                                    onClick = {
                                        launchSafeFilePicker(arrayOf("application/zip", "application/json", "text/plain", "*/*"))
                                    },
                                    shape = SolShapes.Pill,
                                    modifier = Modifier.weight(1f),
                                ) { Text(solTr("选文件检测", "Pick File"), fontSize = 12.sp, maxLines = 1, softWrap = false) }
                                Button(
                                    enabled = effectiveAuditText.isNotBlank() && !auditingOffline,
                                    onClick = {
                                        val payload = effectiveAuditText
                                        auditingOffline = true
                                        offlineAuditError = null
                                        scope.launch {
                                            try {
                                                // Pass "" to auto-detect source app instead of inheriting Tab 0's hint!
                                                val rep = withContext(Dispatchers.Default) {
                                                    runCatching { app.privacyTools.auditExportedText(payload, "") }.getOrNull()
                                                }
                                                if (rep != null) {
                                                    offlineAuditReport = rep
                                                } else {
                                                    offlineAuditError = "未能解析导出内容，请检查文本或文件格式"
                                                }
                                            } finally {
                                                auditingOffline = false
                                            }
                                        }
                                    },
                                    shape = SolShapes.Pill,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        if (auditingOffline) solTr("精算中…", "Auditing…") else solTr("立即精算消耗", "Audit Now"),
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                            if (auditingOffline) {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(3.dp)
                                        .clip(SolShapes.Pill),
                                    color = palette.blue,
                                    trackColor = palette.blueContainer.copy(alpha = 0.4f),
                                )
                            }
                            if (!offlineAuditError.isNullOrBlank()) {
                                Surface(shape = RoundedCornerShape(10.dp), color = palette.redSoft, modifier = Modifier.fillMaxWidth()) {
                                    Text(offlineAuditError!!, style = SolType.Micro.copy(fontSize = 11.5.sp), color = palette.red, modifier = Modifier.padding(8.dp))
                                }
                            }
                            offlineAuditReport?.let { rep ->
                                Surface(shape = RoundedCornerShape(12.dp), color = palette.blueContainer.copy(alpha = 0.4f), modifier = Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(
                                            text = String.format(
                                                Locale.US,
                                                "净文本 %d tok → 多轮重发实耗 %d tok（膨胀 %.1f× · 约 ¥%.2f）",
                                                rep.singlePassTotalTokens,
                                                rep.estimatedMultiTurnReplayTokens,
                                                rep.inflationMultiplier,
                                                rep.estimatedCostCny,
                                            ),
                                            style = SolType.BodyStrong.copy(fontSize = 12.5.sp),
                                            color = palette.ink,
                                        )
                                        rep.findings.forEach { f ->
                                            Text(f, style = SolType.Micro.copy(fontSize = 11.5.sp), color = palette.ink2)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                else -> {
                    // ── Tab 2: All-App Privacy & Tracker Monitor ──
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = palette.surface,
                        border = BorderStroke(0.75.dp, palette.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = solTr("全机 App 隐私行为与 30+ 追踪器 SDK 体检", "All-App Privacy & 30+ Tracker SDK Audit"),
                                style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                color = palette.ink,
                            )
                            Text(
                                text = solTr(
                                    "检测穿山甲、友盟、广点通、数美指纹、OpenInstall 剪贴板归因、Meta/AdMob 等追踪 SDK，并联动系统 AppOps 监测后台偷读剪贴板/麦克风/定位行为。",
                                    "Detects 30+ tracker SDKs and inspects AppOps background clipboard, mic & location access.",
                                ),
                                style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.5.sp),
                                color = palette.ink3,
                            )
                            Button(
                                enabled = !privacyState.scanning,
                                onClick = {
                                    scope.launch { app.privacyTools.scanInstalledAppsPrivacy(includeSystemApps = false) }
                                },
                                shape = SolShapes.Pill,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    if (privacyState.scanning) solTr("正在深度扫描全机应用…", "Scanning installed apps…")
                                    else "🛡️ ${solTr("立即扫描全机隐私与追踪器", "Scan All Apps & Trackers")}",
                                    fontSize = 13.sp,
                                )
                            }
                            if (privacyState.scanning) {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(3.dp)
                                        .clip(SolShapes.Pill),
                                    color = palette.blue,
                                    trackColor = palette.blueContainer.copy(alpha = 0.4f),
                                )
                            }
                            if (privacyState.lastActionNote.isNotBlank()) {
                                Text(
                                    text = privacyState.lastActionNote,
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                    color = palette.blue,
                                )
                            }
                        }
                    }

                    if (!privacyState.scanning && privacyState.scannedAtMs > 0L && privacyState.reports.isEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = palette.surface,
                            border = BorderStroke(0.75.dp, palette.amber.copy(alpha = 0.45f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = solTr("未读取到第三方应用列表（可能被系统拦截）", "No third-party apps returned (OEM permission required)"),
                                    style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                                    color = palette.ink,
                                )
                                Text(
                                    text = solTr(
                                        "小米 / 华为 / OPPO / vivo 等系统默认会拦截「读取应用列表」权限，导致扫描结果为 0。请在系统应用权限中开启「读取应用列表 / 获取应用列表」后重新扫描。",
                                        "Many OEM ROMs restrict the 'Get Installed Apps' permission by default. Enable it in App Info and scan again.",
                                    ),
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.5.sp),
                                    color = palette.ink3,
                                )
                                OutlinedButton(
                                    onClick = { app.privacyTools.openAppPermissionSettings(context.packageName) },
                                    shape = SolShapes.Pill,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(solTr("前往开启「读取应用列表」权限 ›", "Open App Permission Settings ›"), fontSize = 12.sp)
                                }
                            }
                        }
                    }

                    if (privacyState.reports.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf(
                                "risky" to "${solTr("中高风险", "Risky")} (${privacyState.reports.count { it.riskScore >= 30 }})",
                                "trackers" to "${solTr("含追踪器", "Trackers")} (${privacyState.reports.count { it.detectedTrackers.isNotEmpty() }})",
                                "all" to "${solTr("全部", "All")} (${privacyState.reports.size})",
                            ).forEach { (id, lbl) ->
                                FilterChip(
                                    selected = privacyFilter == id,
                                    onClick = { privacyFilter = id },
                                    label = { Text(lbl, fontSize = 11.5.sp, maxLines = 1, softWrap = false) },
                                )
                            }
                        }

                        val filteredReports = remember(privacyState.reports, privacyFilter) {
                            when (privacyFilter) {
                                "risky" -> privacyState.reports.filter { it.riskScore >= 30 }
                                "trackers" -> privacyState.reports.filter { it.detectedTrackers.isNotEmpty() }
                                else -> privacyState.reports
                            }.take(60)
                        }

                        if (filteredReports.isEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = palette.surface,
                                border = BorderStroke(0.75.dp, palette.border),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(18.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = solTr("当前筛选条件下未命中应用 ✓", "No apps matched this filter ✓"),
                                        style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                        color = palette.green,
                                    )
                                    Text(
                                        text = solTr("你可以切换到「全部」查看本机所有已扫描应用的隐私摘要。", "Switch to All to inspect every scanned app."),
                                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                                        color = palette.ink3,
                                        textAlign = TextAlign.Center,
                                    )
                                    OutlinedButton(
                                        onClick = { privacyFilter = "all" },
                                        shape = SolShapes.Pill,
                                    ) {
                                        Text("${solTr("查看全部应用", "View All")} (${privacyState.reports.size})", fontSize = 12.sp)
                                    }
                                }
                            }
                        }

                        filteredReports.forEach { rep ->
                            val isExp = expandedPkg == rep.packageName
                            val riskColor = when {
                                rep.riskScore >= 60 -> palette.red
                                rep.riskScore >= 30 -> palette.amber
                                else -> palette.green
                            }
                            Surface(
                                onClick = { expandedPkg = if (isExp) null else rep.packageName },
                                shape = RoundedCornerShape(16.dp),
                                color = palette.surface,
                                border = BorderStroke(0.75.dp, if (rep.riskScore >= 60) palette.red.copy(alpha = 0.45f) else palette.border),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Column(Modifier.weight(1f)) {
                                            Text(rep.appLabel, style = SolType.BodyStrong.copy(fontSize = 14.sp), color = palette.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(
                                                text = "${rep.detectedTrackers.size} ${solTr("个追踪器", "Trackers")} · ${rep.sensitivePermissions.size} ${solTr("项敏感权限", "Sensitive Perms")}",
                                                style = SolType.Micro.copy(fontSize = 11.5.sp),
                                                color = palette.ink3,
                                            )
                                        }
                                        Text(
                                            text = "${rep.riskLevel} ${rep.riskScore}",
                                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Bold),
                                            color = riskColor,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier
                                                .clip(SolShapes.Pill)
                                                .background(riskColor.copy(alpha = 0.14f))
                                                .padding(horizontal = 8.dp, vertical = 3.dp),
                                        )
                                    }

                                    AnimatedVisibility(visible = isExp) {
                                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text("${solTr("包名", "Package")}: ${rep.packageName}", style = SolType.Micro.copy(fontSize = 11.sp), color = palette.ink3)
                                            if (rep.detectedTrackers.isNotEmpty()) {
                                                Text(
                                                    text = "${solTr("检出追踪器", "Trackers")}: ${rep.detectedTrackers.joinToString(", ") { "${it.name}[${it.category}]" }}",
                                                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                                                    color = palette.red,
                                                )
                                            }
                                            if (rep.sensitivePermissions.isNotEmpty()) {
                                                Text(
                                                    text = "${solTr("敏感权限", "Permissions")}: ${rep.sensitivePermissions.joinToString(" · ")}",
                                                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                                                    color = palette.ink2,
                                                )
                                            }
                                            if (rep.recentOps.isNotEmpty()) {
                                                val activeLangOps = ai.sol.next.i18n.LocalSolLanguage.current
                                                Text(
                                                    text = "${solTr("近期行为", "Recent Ops")}: ${rep.recentOps.joinToString("; ") { "${ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(activeLangOps, it.labelZh, it.opName)}(${it.mode} ${it.lastAccessAgo})" }}",
                                                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                                                    color = palette.amber,
                                                )
                                            }
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                OutlinedButton(
                                                    onClick = { app.privacyTools.openAppPermissionSettings(rep.packageName) },
                                                    shape = SolShapes.Pill,
                                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                    modifier = Modifier.weight(1f),
                                                ) {
                                                    Text(solTr("系统权限管理", "Permissions"), fontSize = 11.5.sp, maxLines = 1, softWrap = false)
                                                }
                                                OutlinedButton(
                                                    onClick = {
                                                        scope.launch { app.privacyTools.restrictAppOp(rep.packageName, "READ_CLIPBOARD") }
                                                    },
                                                    shape = SolShapes.Pill,
                                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                    modifier = Modifier.weight(1f),
                                                ) {
                                                    Text(solTr("禁读剪贴板", "Block Clipboard"), fontSize = 11.5.sp, maxLines = 1, softWrap = false)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
