/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.core.privacy.SolAiHistoryMigrator
import ai.sol.next.core.privacy.SolAiTokenAuditor
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * **Sol Power Toolbox (`AI 历史迁移 · 真实 Token 消耗检测 · 全机隐私追踪卫士`)**
 *
 * 3 focused tabs, 100% on-device privacy-preserving:
 *  - Tab 0 (`tab_migrate`): 1-Tap AI Chat History Migration (Universal JSON / ChatGPT / Claude / DeepSeek / Kimi / Doubao / Cherry Studio / Markdown)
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

    // Tab 0 state (Migration)
    var sourceAppHint by remember { mutableStateOf("通用 AI") }
    var rawHistoryText by remember { mutableStateOf("") }
    var migrationStatus by remember { mutableStateOf<String?>(null) }
    var migrationOk by remember { mutableStateOf(true) }
    var migrating by remember { mutableStateOf(false) }

    val preview = remember(rawHistoryText, sourceAppHint) {
        if (rawHistoryText.isBlank()) null else app.privacyTools.previewHistoryImport(rawHistoryText, sourceAppHint)
    }

    // Tab 1 state (Token Auditor)
    var upstreamUrlDraft by remember { mutableStateOf(proxyState.upstreamUrl) }
    var clientLabelDraft by remember { mutableStateOf(proxyState.clientLabel) }
    var offlineAuditText by remember { mutableStateOf("") }
    var offlineAuditReport by remember { mutableStateOf<SolAiTokenAuditor.HistoryAuditReport?>(null) }

    // Tab 2 state (Privacy Monitor)
    var privacyFilter by remember { mutableStateOf("risky") } // risky | trackers | all
    var expandedPkg by remember { mutableStateOf<String?>(null) }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val content = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    }.getOrNull().orEmpty()
                }
                if (content.isNotBlank()) {
                    if (activeTab == 0) {
                        rawHistoryText = content.take(1_500_000)
                        migrationStatus = "✓ 已读取导出文件（${content.length} 字符），请核对预览后点击一键迁移"
                        migrationOk = true
                    } else if (activeTab == 1) {
                        offlineAuditText = content.take(1_500_000)
                        offlineAuditReport = app.privacyTools.auditExportedText(offlineAuditText, sourceAppHint)
                    }
                }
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
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .testTag("sol-power-toolbox-sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "AI 迁移 · Token 审计 · 隐私追踪卫士",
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
                    0 to "📦 AI 历史迁移",
                    1 to "📊 真实 Token 检测",
                    2 to "🛡️ 隐私追踪监测",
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
                        text = "选择来源软件，导入导出文件（JSON / TXT / Markdown）或直接粘贴聊天记录，100% 本机解析零上传：",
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
                            onClick = { filePicker.launch(arrayOf("application/json", "text/plain", "text/markdown", "*/*")) },
                            shape = SolShapes.Pill,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("📂 选择导出文件", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                                if (clip.isNotBlank()) rawHistoryText = clip
                            },
                            shape = SolShapes.Pill,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("📋 从剪贴板粘贴", fontSize = 12.sp)
                        }
                    }

                    OutlinedTextField(
                        value = rawHistoryText,
                        onValueChange = { rawHistoryText = it },
                        label = { Text("粘贴 $sourceAppHint 导出的 JSON 或聊天记录文本") },
                        minLines = 4,
                        maxLines = 7,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    if (preview != null && preview.totalTurns > 0) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = palette.blueContainer.copy(alpha = 0.45f),
                            border = BorderStroke(0.75.dp, palette.blue.copy(alpha = 0.35f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "✓ 自动识别：${preview.detectedSource} · ${preview.threads.size} 个会话 · ${preview.totalTurns} 轮对话",
                                    style = SolType.BodyStrong.copy(fontSize = 13.sp),
                                    color = palette.ink,
                                )
                                Text(
                                    text = "估算净内容量：${preview.estimatedTokens} tokens · 将完整保留所有上下文写入 Sol 对话列表",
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

                    Button(
                        enabled = rawHistoryText.isNotBlank() && !migrating,
                        onClick = {
                            migrating = true
                            scope.launch {
                                val (ok, msg) = app.privacyTools.importHistoryIntoSol(rawHistoryText, sourceAppHint)
                                migrationOk = ok
                                migrationStatus = msg
                                migrating = false
                                if (ok) rawHistoryText = ""
                            }
                        },
                        shape = SolShapes.Pill,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (migrating) "正在迁移至 Sol Next…" else "一键迁移至 Sol 对话历史", fontSize = 13.5.sp)
                    }
                }

                1 -> {
                    // ── Tab 1: Real Token Consumption Auditor (Local Loopback Proxy + Bloat Audit) ──
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (proxyState.running) palette.greenSoft else palette.surface,
                        border = BorderStroke(0.85.dp, if (proxyState.running) palette.green else palette.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text("模式 1：本机 127.0.0.1 透明审计代理（实测真实消耗）", style = SolType.BodyStrong.copy(fontSize = 13.5.sp), color = palette.ink, modifier = Modifier.weight(1f))
                                Text(
                                    text = if (proxyState.running) "监听中 ✓" else "未启动",
                                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                    color = if (proxyState.running) palette.green else palette.ink3,
                                )
                            }
                            Text(
                                text = proxyState.statusNote,
                                style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                                color = palette.ink2,
                            )
                            OutlinedTextField(
                                value = upstreamUrlDraft,
                                onValueChange = { upstreamUrlDraft = it },
                                label = { Text("真实上游 API Base URL") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = clientLabelDraft,
                                onValueChange = { clientLabelDraft = it },
                                label = { Text("被测软件标签（如 外部 AI / Cherry Studio）") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        if (proxyState.running) {
                                            app.privacyTools.stopTokenAuditProxy()
                                        } else {
                                            app.privacyTools.startTokenAuditProxy(upstreamUrlDraft, clientLabelDraft)
                                        }
                                    },
                                    shape = SolShapes.Pill,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(if (proxyState.running) "停止审计代理" else "启动本机审计代理", fontSize = 12.sp)
                                }
                                if (proxyState.localBaseUrl.isNotBlank()) {
                                    OutlinedButton(
                                        onClick = {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText("Sol Audit Proxy URL", proxyState.localBaseUrl))
                                        },
                                        shape = SolShapes.Pill,
                                    ) {
                                        Text("复制本地地址", fontSize = 12.sp)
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
                                    TextButton(onClick = { app.privacyTools.clearTokenAuditEvents() }) { Text("清空", fontSize = 11.5.sp) }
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
                            Text("模式 2：导出记录 Token 真实膨胀率精算", style = SolType.BodyStrong.copy(fontSize = 13.5.sp), color = palette.ink)
                            OutlinedTextField(
                                value = offlineAuditText,
                                onValueChange = { offlineAuditText = it },
                                placeholder = { Text("粘贴第三方 AI 软件的聊天导出记录或点下方选择文件…", fontSize = 12.sp) },
                                minLines = 3,
                                maxLines = 5,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { filePicker.launch(arrayOf("application/json", "text/plain", "*/*")) },
                                    shape = SolShapes.Pill,
                                    modifier = Modifier.weight(1f),
                                ) { Text("选文件检测", fontSize = 12.sp) }
                                Button(
                                    enabled = offlineAuditText.isNotBlank(),
                                    onClick = {
                                        offlineAuditReport = app.privacyTools.auditExportedText(offlineAuditText, sourceAppHint)
                                    },
                                    shape = SolShapes.Pill,
                                    modifier = Modifier.weight(1f),
                                ) { Text("立即精算消耗", fontSize = 12.sp) }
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
                                text = "全机 App 隐私行为与 30+ 追踪器 SDK 体检",
                                style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                color = palette.ink,
                            )
                            Text(
                                text = "检测穿山甲、友盟、广点通、数美指纹、OpenInstall 剪贴板归因、Meta/AdMob 等追踪 SDK，并联动系统 AppOps 监测后台偷读剪贴板/麦克风/定位行为。",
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
                                Text(if (privacyState.scanning) "正在深度扫描全机应用…" else "🛡️ 立即扫描全机隐私与追踪器", fontSize = 13.sp)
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

                    if (privacyState.reports.isNotEmpty()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(
                                "risky" to "中高风险 (${privacyState.reports.count { it.riskScore >= 30 }})",
                                "trackers" to "含追踪器 (${privacyState.reports.count { it.detectedTrackers.isNotEmpty() }})",
                                "all" to "全部 (${privacyState.reports.size})",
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
                                                text = "${rep.detectedTrackers.size} 个追踪器 · ${rep.sensitivePermissions.size} 项敏感权限",
                                                style = SolType.Micro.copy(fontSize = 11.5.sp),
                                                color = palette.ink3,
                                            )
                                        }
                                        Text(
                                            text = "${rep.riskLevel} ${rep.riskScore}",
                                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Bold),
                                            color = riskColor,
                                            modifier = Modifier
                                                .clip(SolShapes.Pill)
                                                .background(riskColor.copy(alpha = 0.14f))
                                                .padding(horizontal = 8.dp, vertical = 3.dp),
                                        )
                                    }

                                    AnimatedVisibility(visible = isExp) {
                                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text("包名：${rep.packageName}", style = SolType.Micro.copy(fontSize = 11.sp), color = palette.ink3)
                                            if (rep.detectedTrackers.isNotEmpty()) {
                                                Text(
                                                    text = "检出追踪器：${rep.detectedTrackers.joinToString("、") { "${it.name}[${it.category}]" }}",
                                                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                                                    color = palette.red,
                                                )
                                            }
                                            if (rep.sensitivePermissions.isNotEmpty()) {
                                                Text(
                                                    text = "敏感权限：${rep.sensitivePermissions.joinToString(" · ")}",
                                                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                                                    color = palette.ink2,
                                                )
                                            }
                                            if (rep.recentOps.isNotEmpty()) {
                                                Text(
                                                    text = "近期行为：${rep.recentOps.joinToString("；") { "${it.labelZh}(${it.mode} ${it.lastAccessAgo})" }}",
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
                                                    Text("系统权限管理", fontSize = 11.5.sp)
                                                }
                                                OutlinedButton(
                                                    onClick = {
                                                        scope.launch { app.privacyTools.restrictAppOp(rep.packageName, "READ_CLIPBOARD") }
                                                    },
                                                    shape = SolShapes.Pill,
                                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                    modifier = Modifier.weight(1f),
                                                ) {
                                                    Text("禁读剪贴板", fontSize = 11.5.sp)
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
