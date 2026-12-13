/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.v8

import ai.sol.next.canvas.orbit.OrbitPalette
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.canvas.rememberSolMarkdown
import ai.sol.next.core.chat.SolTaskReportStore
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Searchable, freely operable permanent Task Report Archive bottom sheet (`历史任务报告档案`).
 *
 * Full Light & Dark Mode support via [rememberOrbitPalette].
 * Every report supports:
 *  - Free text drag-selection (`SelectionContainer`)
 *  - Inline edit & AI quick rewrite (`修改 / AI 润色`)
 *  - Async background export as `.md` / `.txt` / `.html` to `Download/SolNext/` or native Android Share Sheet
 *  - Batch export all filtered/thread reports into one Markdown anthology
 *  - Safe permanent deletion
 *  - Copy, TTS read-aloud, merge all rounds, push to Feishu / WeChat, and follow-up prompts
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolTaskReportArchiveSheet(
    visible: Boolean,
    activeThreadId: String,
    reports: List<SolTaskReportStore.TaskReportRecord>,
    onDismiss: () -> Unit,
    onCopyReport: (String) -> Unit,
    onSpeakReport: (String) -> Unit,
    onMergeThreadReports: () -> Unit,
    onFollowUpReport: (SolTaskReportStore.TaskReportRecord) -> Unit,
    onPushToFeishu: (String, String) -> Unit,
    onPushToWechat: (String, String) -> Unit,
    onEditReport: (SolTaskReportStore.TaskReportRecord) -> Unit = {},
    onExportSingleReport: (SolTaskReportStore.TaskReportRecord) -> Unit = {},
    onBatchExportReports: (List<SolTaskReportStore.TaskReportRecord>, String) -> Unit = { _, _ -> },
    legacyCount:Int=0,
    onClaimLegacy:()->Unit={},
    onRequestDeleteReport: (SolTaskReportStore.TaskReportRecord) -> Unit = {},
    isDark: Boolean = isSystemInDarkTheme(),
) {
    val palette = rememberOrbitPalette(isDark)
    var searchQuery by remember { mutableStateOf("") }
    var scopeCurrentThread by remember { mutableStateOf(true) }
    var expandedId by remember { mutableStateOf<String?>(null) }

    val threadReports = remember(reports, activeThreadId) {
        reports.filter { it.threadId == activeThreadId }.sortedBy { it.roundIndex }
    }
    val effectiveScopeCurrent = scopeCurrentThread && threadReports.isNotEmpty()
    val filtered = remember(reports, threadReports, effectiveScopeCurrent, searchQuery) {
        val base = if (effectiveScopeCurrent) threadReports else reports.sortedByDescending { it.createdAtMs }
        val q = searchQuery.trim()
        if (q.isEmpty()) {
            base
        } else {
            val parsedRounds = SolTaskReportStore.parseRequestedRounds(
                q,
                maxRound = base.maxOfOrNull { it.roundIndex } ?: 0,
            )
            if (parsedRounds.isNotEmpty()) {
                base.filter { it.roundIndex in parsedRounds }
            } else {
                val lower = q.lowercase(Locale.ROOT)
                base.filter {
                    it.title.lowercase(Locale.ROOT).contains(lower) ||
                        it.reportText.lowercase(Locale.ROOT).contains(lower)
                }
            }
        }
    }

    if (!visible) return

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.sheetBg,
        contentColor = palette.ink,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .testTag("sol-report-archive-sheet"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.blueContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    DawnGlyph(DawnGlyphKind.HISTORY, palette.onBlueContainer, 18.dp)
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("历史报告文档"),
                        style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                    )
                    Text(
                        text = "共 ${reports.size} 份永久文档 · 支持自由选字、修改、导出与删除",
                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                        color = palette.ink3,
                    )
                }
                Box(
                    Modifier
                        .heightIn(min = 42.dp)
                        .clip(SolShapes.Pill)
                        .background(palette.surfaceHigh)
                        .dawnPressable(onClick = onDismiss, label = "收起", pressedScale = 0.92f)
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("收起"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium), color = palette.ink2)
                }
            }

            if(legacyCount>0)androidx.compose.material3.TextButton(onClick=onClaimLegacy) {
                Text(ai.sol.next.i18n.solTr("关联本会话的 $legacyCount 份旧报告","Link $legacyCount earlier reports in this chat"))
            }

            ReportArchiveTextField(
                palette = palette,
                value = searchQuery,
                onValueChange = { searchQuery = it },
                label = "按关键词或轮次检索（如：第1轮 / 订单 / 金额）",
                singleLine = true,
            )

            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ArchiveFilterPill(
                    palette = palette,
                    label = "当前会话 (${threadReports.size})",
                    selected = effectiveScopeCurrent,
                    onClick = { scopeCurrentThread = true },
                )
                ArchiveFilterPill(
                    palette = palette,
                    label = "全部历史 (${reports.size})",
                    selected = !effectiveScopeCurrent,
                    onClick = { scopeCurrentThread = false },
                )
                if (filtered.isNotEmpty()) {
                    Box(
                        Modifier
                            .clip(SolShapes.Pill)
                            .background(palette.greenSoft)
                            .dawnPressable(
                                onClick = {
                                    val title = if (effectiveScopeCurrent) "当前会话任务报告合集" else "Sol Next 历史报告全集"
                                    onBatchExportReports(filtered, title)
                                },
                                pressedScale = 0.94f,
                            )
                            .padding(horizontal = 11.dp, vertical = 7.dp),
                    ) {
                        Text(
                            ai.sol.next.i18n.SolLabels.show("导出全部 (.md)"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.green,
                        )
                    }
                }
                if (threadReports.size >= 2) {
                    Box(
                        Modifier
                            .clip(SolShapes.Pill)
                            .background(palette.blue)
                            .dawnPressable(
                                onClick = {
                                    onDismiss()
                                    onMergeThreadReports()
                                },
                                pressedScale = 0.94f,
                            )
                            .padding(horizontal = 11.dp, vertical = 7.dp),
                    ) {
                        Text(
                            ai.sol.next.i18n.SolLabels.show("AI汇总全轮"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.onBlue,
                        )
                    }
                }
            }

            if (filtered.isEmpty()) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = if (reports.isEmpty()) "暂无已归档的任务报告" else "未找到匹配「$searchQuery」的报告",
                        style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                        color = palette.ink,
                    )
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("每完成一轮任务，完整报告都会自动归档到这里，支持随时修改、导出为 Markdown/TXT/HTML、分享或删除。"),
                        style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 18.sp),
                        color = palette.ink3,
                    )
                }
            } else {
                LazyColumn(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(filtered, key = { it.id }) { rec ->
                        val expanded = expandedId == rec.id
                        val timeStr = remember(rec.createdAtMs, rec.updatedAtMs) {
                            val base = runCatching { SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(rec.createdAtMs)) }.getOrDefault("")
                            if (rec.updatedAtMs > rec.createdAtMs + 2_000L) "$base · 已编辑" else base
                        }
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .background(palette.surface)
                                .border(
                                    width = if (expanded) 1.1.dp else 0.85.dp,
                                    color = if (expanded) palette.blue.copy(alpha = 0.55f) else palette.border,
                                    shape = RoundedCornerShape(18.dp),
                                )
                                .clickable { expandedId = if (expanded) null else rec.id }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    Modifier
                                        .clip(SolShapes.Pill)
                                        .background(palette.blueContainer)
                                        .padding(horizontal = 9.dp, vertical = 3.dp),
                                ) {
                                    Text(
                                        text = "第 ${rec.roundIndex} 轮",
                                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"),
                                        color = palette.onBlueContainer,
                                    )
                                }
                                Text(
                                    text = timeStr,
                                    style = SolType.Micro.copy(fontSize = 11.sp, fontFeatureSettings = "tnum"),
                                    color = palette.ink3,
                                )
                                Text(
                                    text = "${rec.reportText.length} 字",
                                    style = SolType.Micro.copy(fontSize = 11.sp, fontFeatureSettings = "tnum"),
                                    color = palette.ink3,
                                )
                                Spacer(Modifier.weight(1f))
                                Box(
                                    Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(if (rec.partial) palette.amber else if (rec.verified) palette.green else palette.ink3),
                                )
                                Text(
                                    text = if (expanded) "收起 ▴" else "全文 ▾",
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.blue,
                                )
                            }

                            Text(
                                text = rec.title,
                                style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                color = palette.ink,
                                maxLines = if (expanded) 4 else 1,
                                overflow = TextOverflow.Ellipsis,
                            )

                            if (!expanded) {
                                Text(
                                    text = rec.summaryExcerpt.ifBlank { rec.reportText.take(140) },
                                    style = SolType.Caption.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                                    color = palette.ink2,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }

                            AnimatedVisibility(
                                visible = expanded,
                                enter = fadeIn() + expandVertically(),
                                exit = fadeOut() + shrinkVertically(),
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Box(Modifier.fillMaxWidth().height(0.6.dp).background(palette.hairline))
                                    // Freely selectable Markdown report text!
                                    SelectionContainer {
                                        Text(
                                            text = rememberSolMarkdown(
                                                raw = rec.reportText,
                                                accentColor = palette.blue,
                                                inkColor = palette.ink,
                                                codeBgColor = palette.surfaceHigh,
                                            ),
                                            style = SolType.Body.copy(fontSize = 13.5.sp, lineHeight = 20.5.sp),
                                            color = palette.ink,
                                        )
                                    }
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        ArchiveActionPill("修改 / AI改写", palette.blueContainer, palette.onBlueContainer) {
                                            onEditReport(rec)
                                        }
                                        ArchiveActionPill("导出 / 分享", palette.greenSoft, palette.green) {
                                            onExportSingleReport(rec)
                                        }
                                        ArchiveActionPill("复制全文", palette.surfaceHigh, palette.ink2) {
                                            onCopyReport(rec.reportText)
                                        }
                                        ArchiveActionPill("朗读", palette.blueContainer, palette.onBlueContainer) {
                                            onSpeakReport(rec.reportText)
                                        }
                                        ArchiveActionPill("推到飞书", palette.blueContainer, palette.onBlueContainer) {
                                            onPushToFeishu("第${rec.roundIndex}轮 · ${rec.title}", rec.reportText)
                                        }
                                        ArchiveActionPill("发到微信", palette.greenSoft, palette.green) {
                                            onPushToWechat("第${rec.roundIndex}轮 · ${rec.title}", rec.reportText)
                                        }
                                        ArchiveActionPill("基于此轮追问", palette.amberSoft, palette.amber) {
                                            onDismiss()
                                            onFollowUpReport(rec)
                                        }
                                        ArchiveActionPill("删除", palette.redSoft, palette.red) {
                                            onRequestDeleteReport(rec)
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
}

/**
 * Full-featured modal Report Editor (`自由修改报告 + AI 快捷改写`) shared by Screen 2 & Historical Archive.
 */
@Composable
fun SolReportEditorDialog(
    initialTitle: String,
    initialBody: String,
    onDismiss: () -> Unit,
    onSave: (newTitle: String, newBody: String) -> Unit,
    onAiRewrite: ((title: String, body: String, instruction: String, onDone: (Boolean, String) -> Unit) -> Unit)? = null,
    isDark: Boolean = isSystemInDarkTheme(),
) {
    val palette = rememberOrbitPalette(isDark)
    var title by remember(initialTitle) { mutableStateOf(initialTitle) }
    var body by remember(initialBody) { mutableStateOf(initialBody) }
    var rewriting by remember { mutableStateOf(false) }
    var rewriteHint by remember { mutableStateOf<String?>(null) }

    fun runRewrite(label: String, instruction: String) {
        val fn = onAiRewrite ?: return
        if (rewriting) return
        rewriting = true
        rewriteHint = "AI 正在按「$label」改写报告…"
        fn(title, body, instruction) { ok, res ->
            rewriting = false
            if (ok) {
                body = res
                rewriteHint = "✓ 已按「$label」完成改写，可继续自由微调后点击保存"
            } else {
                rewriteHint = "改写失败：$res"
            }
        }
    }

    ReportArchiveModalDialog(
        palette = palette,
        title = "自由编辑与 AI 改写报告",
        subtitle = "修改将同步保存至任务页与永久历史文档（当前 ${body.length} 字）",
        onDismiss = onDismiss,
        dismissText = "取消",
        confirmText = ai.sol.next.i18n.SolLabels.show("保存修改"),
        confirmEnabled = body.trim().isNotEmpty() && !rewriting,
        onConfirm = { onSave(title.trim(), body.trim()) },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (onAiRewrite != null) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    ArchiveActionPill("✨ 精简成核心要点", palette.blueContainer, palette.onBlueContainer) {
                        runRewrite("精简核心要点", "保留全部关键数字、结论与事实，精简成 5~8 条重点清晰的 Markdown 摘要")
                    }
                    ArchiveActionPill("📋 转为待办清单", palette.greenSoft, palette.green) {
                        runRewrite("转为待办清单", "将这份报告整理成可执行、带优先级的 `- [ ]` 行动待办清单")
                    }
                    ArchiveActionPill("📝 润色成汇报稿", palette.amberSoft, palette.amber) {
                        runRewrite("润色汇报稿", "将这份报告润色成专业、得体、可直接发飞书或微信群的正式工作汇报")
                    }
                }
            }
            rewriteHint?.let { hint ->
                Text(
                    text = hint,
                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                    color = if (hint.startsWith("改写失败")) palette.red else palette.blue,
                )
            }
            ReportArchiveTextField(
                palette = palette,
                value = title,
                onValueChange = { title = it },
                label = "报告标题",
                singleLine = true,
            )
            ReportArchiveTextField(
                palette = palette,
                value = body,
                onValueChange = { body = it },
                label = "报告正文（支持 Markdown，可自由增删修改）",
                singleLine = false,
                maxLines = 12,
            )
        }
    }
}

/**
 * Clean Format Chooser Dialog (`导出与分享报告文档`) supporting Markdown / TXT / HTML / System Share.
 */
@Composable
fun SolReportExportDialog(
    reportTitle: String,
    onDismiss: () -> Unit,
    onExportMarkdown: () -> Unit,
    onExportPlainText: () -> Unit,
    onExportHtml: () -> Unit,
    onShareFile: () -> Unit,
    isDark: Boolean = isSystemInDarkTheme(),
) {
    val palette = rememberOrbitPalette(isDark)
    ReportArchiveModalDialog(
        palette = palette,
        title = "导出或分享报告文档",
        subtitle = "导出文件将后台异步保存至手机「下载/SolNext/」目录，免授权开箱即用",
        onDismiss = onDismiss,
        dismissText = "关闭",
        confirmText = ai.sol.next.i18n.SolLabels.show("系统分享给其他 App"),
        onConfirm = {
            onDismiss()
            onShareFile()
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "文档：「${reportTitle.take(40)}」",
                style = SolType.Micro.copy(fontSize = 12.sp),
                color = palette.ink2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            ExportFormatRow(
                palette = palette,
                title = "导出为 Markdown 文档 (.md)",
                subtitle = "保留完整标题、加粗与列表，适合 Obsidian / Notion / 飞书文档",
                accent = palette.blue,
                bg = palette.blueContainer,
                badgeFg = palette.onBlueContainer,
                onClick = {
                    onDismiss()
                    onExportMarkdown()
                },
            )
            ExportFormatRow(
                palette = palette,
                title = "导出为纯文本 (.txt)",
                subtitle = "自动去除排版符号，适合直接复制发微信、短信或系统备忘录",
                accent = palette.green,
                bg = palette.greenSoft,
                badgeFg = palette.green,
                onClick = {
                    onDismiss()
                    onExportPlainText()
                },
            )
            ExportFormatRow(
                palette = palette,
                title = "导出为精美网页 (.html)",
                subtitle = "手机浏览器打开即可美观阅读或一键打印存为 PDF",
                accent = palette.amber,
                bg = palette.amberSoft,
                badgeFg = palette.amber,
                onClick = {
                    onDismiss()
                    onExportHtml()
                },
            )
        }
    }
}

@Composable
private fun ReportArchiveModalDialog(
    palette: OrbitPalette,
    title: String,
    subtitle: String?,
    onDismiss: () -> Unit,
    dismissText: String?,
    confirmText: String?,
    confirmEnabled: Boolean = true,
    onConfirm: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0x8A000000))
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                )
                .padding(horizontal = 20.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 620.dp)
                    .shadow(if (palette.isDark) 12.dp else 22.dp, RoundedCornerShape(26.dp), clip = false)
                    .clip(RoundedCornerShape(26.dp))
                    .background(palette.sheetBg)
                    .border(1.dp, palette.border, RoundedCornerShape(26.dp))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .padding(horizontal = 20.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = title,
                        style = SolType.Title.copy(fontSize = 17.5.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            style = SolType.Micro.copy(fontSize = 12.sp),
                            color = palette.ink3,
                        )
                    }
                }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    content = content,
                )
                if (confirmText != null || dismissText != null) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (dismissText != null) {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .heightIn(min = 46.dp)
                                    .clip(SolShapes.Pill)
                                    .background(palette.surfaceHigh)
                                    .border(0.75.dp, palette.border, SolShapes.Pill)
                                    .dawnPressable(onClick = onDismiss, pressedScale = 0.95f)
                                    .padding(vertical = 11.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(dismissText, style = SolType.BodyStrong.copy(fontSize = 14.sp), color = palette.ink2)
                            }
                        }
                        if (confirmText != null && onConfirm != null) {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .heightIn(min = 46.dp)
                                    .clip(SolShapes.Pill)
                                    .background(if (confirmEnabled) palette.blue else palette.surfaceHigh)
                                    .dawnPressable(
                                        onClick = onConfirm,
                                        enabled = confirmEnabled,
                                        pressedScale = 0.95f,
                                        strongHaptic = true,
                                    )
                                    .padding(vertical = 11.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = confirmText,
                                    style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                    color = if (confirmEnabled) palette.onBlue else palette.ink3,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReportArchiveTextField(
    palette: OrbitPalette,
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    singleLine: Boolean = true,
    maxLines: Int = if (singleLine) 1 else 6,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, style = SolType.Micro.copy(fontSize = 12.sp)) },
        singleLine = singleLine,
        maxLines = maxLines,
        shape = RoundedCornerShape(14.dp),
        textStyle = SolType.Body.copy(fontSize = 14.sp, color = palette.ink),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = palette.blue,
            unfocusedBorderColor = palette.border,
            focusedLabelColor = palette.blue,
            unfocusedLabelColor = palette.ink3,
            cursorColor = palette.blue,
            focusedContainerColor = if (palette.isDark) palette.surfaceHigh else Color.White,
            unfocusedContainerColor = if (palette.isDark) palette.surfaceHigh.copy(alpha = 0.72f) else palette.surfaceHigh,
            focusedTextColor = palette.ink,
            unfocusedTextColor = palette.ink,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ExportFormatRow(
    palette: OrbitPalette,
    title: String,
    subtitle: String,
    accent: Color,
    bg: Color,
    badgeFg: Color,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(palette.surface)
            .border(0.85.dp, palette.border, RoundedCornerShape(14.dp))
            .dawnPressable(onClick = onClick, pressedScale = 0.97f)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(accent),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = SolType.BodyStrong.copy(fontSize = 13.5.sp), color = palette.ink)
            Text(subtitle, style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.sp), color = palette.ink3)
        }
        Box(
            Modifier
                .clip(SolShapes.Pill)
                .background(bg)
                .padding(horizontal = 9.dp, vertical = 4.dp),
        ) {
            Text(ai.sol.next.i18n.SolLabels.show("导出"), style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = badgeFg)
        }
    }
}

@Composable
private fun ArchiveFilterPill(
    palette: OrbitPalette,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .clip(SolShapes.Pill)
            .background(if (selected) palette.blueContainer else palette.surfaceHigh)
            .border(
                width = 0.8.dp,
                color = if (selected) palette.blue.copy(alpha = 0.55f) else Color.Transparent,
                shape = SolShapes.Pill,
            )
            .dawnPressable(onClick = onClick, pressedScale = 0.94f)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(
            text = label,
            style = SolType.Micro.copy(
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                fontFeatureSettings = "tnum",
            ),
            color = if (selected) palette.onBlueContainer else palette.ink2,
        )
    }
}

@Composable
private fun ArchiveActionPill(
    label: String,
    bg: Color,
    fg: Color,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .clip(SolShapes.Pill)
            .background(bg)
            .dawnPressable(onClick = onClick, pressedScale = 0.93f)
            .padding(horizontal = 11.dp, vertical = 6.dp),
    ) {
        Text(
            text = label,
            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
            color = fg,
        )
    }
}
