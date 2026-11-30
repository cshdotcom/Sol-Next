/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.canvas.v8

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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Searchable, freely operable permanent Task Report Archive bottom sheet (`历史任务报告档案`).
 *
 * Every report supports:
 *  - Free text drag-selection (`SelectionContainer`)
 *  - Inline edit & AI quick rewrite (`修改 / AI 润色`)
 *  - Export as `.md` / `.txt` / `.html` to `Download/SolNext/` or native Android Share Sheet
 *  - Batch export all filtered/thread reports into one Markdown anthology
 *  - Safe permanent deletion with confirmation
 *  - Copy, TTS read-aloud, merge all rounds, push to Feishu / WeChat, and follow-up prompts
 */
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
    onRequestDeleteReport: (SolTaskReportStore.TaskReportRecord) -> Unit = {},
) {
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

    DawnBottomSheet(visible = visible, onDismiss = onDismiss) {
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
                    .background(DawnTokens.BlueSoft),
                contentAlignment = Alignment.Center,
            ) {
                DawnGlyph(DawnGlyphKind.HISTORY, DawnTokens.Blue, 18.dp)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = "历史报告文档",
                    style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
                    color = DawnTokens.Ink,
                )
                Text(
                    text = "共 ${reports.size} 份永久文档 · 支持自由选字、修改、导出与删除",
                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                    color = DawnTokens.Ink3,
                )
            }
            Box(
                Modifier
                    .heightIn(min = 42.dp)
                    .clip(SolShapes.Pill)
                    .background(Color(0xFFEFF2F7))
                    .dawnPressable(onClick = onDismiss, label = "收起", pressedScale = 0.92f)
                    .padding(horizontal = 14.dp, vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("收起", style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium), color = DawnTokens.Ink2)
            }
        }

        DawnTextField(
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
                label = "当前会话 (${threadReports.size})",
                selected = effectiveScopeCurrent,
                onClick = { scopeCurrentThread = true },
            )
            ArchiveFilterPill(
                label = "全部历史 (${reports.size})",
                selected = !effectiveScopeCurrent,
                onClick = { scopeCurrentThread = false },
            )
            if (filtered.isNotEmpty()) {
                Box(
                    Modifier
                        .clip(SolShapes.Pill)
                        .background(DawnTokens.GreenSoft)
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
                        "导出全部 (.md)",
                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                        color = DawnTokens.Green,
                    )
                }
            }
            if (threadReports.size >= 2) {
                Box(
                    Modifier
                        .clip(SolShapes.Pill)
                        .background(DawnTokens.Blue)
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
                        "AI汇总全轮",
                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                        color = Color.White,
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
                    color = DawnTokens.Ink,
                )
                Text(
                    text = "每完成一轮任务，完整报告都会自动归档到这里，支持随时修改、导出为 Markdown/TXT/HTML、分享或删除。",
                    style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 18.sp),
                    color = DawnTokens.Ink3,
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
                            .background(Color.White)
                            .border(
                                width = if (expanded) 1.1.dp else 0.85.dp,
                                color = if (expanded) Color(0xFFB6CFF7) else DawnTokens.Silver,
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
                                    .background(DawnTokens.BlueSoft)
                                    .padding(horizontal = 9.dp, vertical = 3.dp),
                            ) {
                                Text(
                                    text = "第 ${rec.roundIndex} 轮",
                                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"),
                                    color = DawnTokens.Blue,
                                )
                            }
                            Text(
                                text = timeStr,
                                style = SolType.Micro.copy(fontSize = 11.sp, fontFeatureSettings = "tnum"),
                                color = DawnTokens.Ink3,
                            )
                            Text(
                                text = "${rec.reportText.length} 字",
                                style = SolType.Micro.copy(fontSize = 11.sp, fontFeatureSettings = "tnum"),
                                color = DawnTokens.Ink3,
                            )
                            Spacer(Modifier.weight(1f))
                            Box(
                                Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(if (rec.partial) DawnTokens.Amber else if (rec.verified) DawnTokens.Green else DawnTokens.Ink3),
                            )
                            Text(
                                text = if (expanded) "收起 ▴" else "全文 ▾",
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                color = DawnTokens.Blue,
                            )
                        }

                        Text(
                            text = rec.title,
                            style = SolType.BodyStrong.copy(fontSize = 14.sp),
                            color = DawnTokens.Ink,
                            maxLines = if (expanded) 4 else 1,
                            overflow = TextOverflow.Ellipsis,
                        )

                        if (!expanded) {
                            Text(
                                text = rec.summaryExcerpt.ifBlank { rec.reportText.take(140) },
                                style = SolType.Caption.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                                color = DawnTokens.Ink2,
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
                                Box(Modifier.fillMaxWidth().height(0.6.dp).background(DawnTokens.Divider))
                                // Freely selectable Markdown report text!
                                SelectionContainer {
                                    Text(
                                        text = rememberSolMarkdown(
                                            raw = rec.reportText,
                                            accentColor = DawnTokens.Blue,
                                            inkColor = DawnTokens.Ink,
                                            codeBgColor = Color(0xFFEFF2F7),
                                        ),
                                        style = SolType.Body.copy(fontSize = 13.5.sp, lineHeight = 20.5.sp),
                                        color = DawnTokens.Ink,
                                    )
                                }
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    ArchiveActionPill("修改 / AI改写", DawnTokens.BlueSoft, DawnTokens.Blue) {
                                        onEditReport(rec)
                                    }
                                    ArchiveActionPill("导出 / 分享", DawnTokens.GreenSoft, DawnTokens.Green) {
                                        onExportSingleReport(rec)
                                    }
                                    ArchiveActionPill("复制全文", Color(0xFFEFF2F7), DawnTokens.Ink2) {
                                        onCopyReport(rec.reportText)
                                    }
                                    ArchiveActionPill("朗读", DawnTokens.BlueSoft, DawnTokens.Blue) {
                                        onSpeakReport(rec.reportText)
                                    }
                                    ArchiveActionPill("推到飞书", Color(0xFFE8F1FE), Color(0xFF1F5BD8)) {
                                        onPushToFeishu("第${rec.roundIndex}轮 · ${rec.title}", rec.reportText)
                                    }
                                    ArchiveActionPill("发到微信", DawnTokens.GreenSoft, DawnTokens.Green) {
                                        onPushToWechat("第${rec.roundIndex}轮 · ${rec.title}", rec.reportText)
                                    }
                                    ArchiveActionPill("基于此轮追问", DawnTokens.GoldSoft, DawnTokens.Amber) {
                                        onDismiss()
                                        onFollowUpReport(rec)
                                    }
                                    ArchiveActionPill("删除", DawnTokens.RedSoft, DawnTokens.Red) {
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
) {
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

    DawnDialog(
        title = "自由编辑与 AI 改写报告",
        subtitle = "修改将同步保存至任务页与永久历史文档（当前 ${body.length} 字）",
        onDismiss = onDismiss,
        dismissText = "取消",
        confirmText = "保存修改",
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
                    ArchiveActionPill("✨ 精简成核心要点", DawnTokens.BlueSoft, DawnTokens.Blue) {
                        runRewrite("精简核心要点", "保留全部关键数字、结论与事实，精简成 5~8 条重点清晰的 Markdown 摘要")
                    }
                    ArchiveActionPill("📋 转为待办清单", DawnTokens.GreenSoft, DawnTokens.Green) {
                        runRewrite("转为待办清单", "将这份报告整理成可执行、带优先级的 `- [ ]` 行动待办清单")
                    }
                    ArchiveActionPill("📝 润色成汇报稿", DawnTokens.GoldSoft, DawnTokens.Amber) {
                        runRewrite("润色汇报稿", "将这份报告润色成专业、得体、可直接发飞书或微信群的正式工作汇报")
                    }
                }
            }
            rewriteHint?.let { hint ->
                Text(
                    text = hint,
                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                    color = if (hint.startsWith("改写失败")) DawnTokens.Red else DawnTokens.Blue,
                )
            }
            DawnTextField(
                value = title,
                onValueChange = { title = it },
                label = "报告标题",
                singleLine = true,
            )
            DawnTextField(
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
) {
    DawnDialog(
        title = "导出或分享报告文档",
        subtitle = "导出文件将直接保存至手机「下载/SolNext/」目录，免授权开箱即用",
        onDismiss = onDismiss,
        dismissText = "关闭",
        confirmText = "系统分享给其他 App",
        onConfirm = {
            onDismiss()
            onShareFile()
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "文档：「${reportTitle.take(40)}」",
                style = SolType.Micro.copy(fontSize = 12.sp),
                color = DawnTokens.Ink2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            ExportFormatRow(
                title = "导出为 Markdown 文档 (.md)",
                subtitle = "保留完整标题、加粗与列表，适合 Obsidian / Notion / 飞书文档",
                accent = DawnTokens.Blue,
                bg = DawnTokens.BlueSoft,
                onClick = {
                    onDismiss()
                    onExportMarkdown()
                },
            )
            ExportFormatRow(
                title = "导出为纯文本 (.txt)",
                subtitle = "自动去除排版符号，适合直接复制发微信、短信或系统备忘录",
                accent = DawnTokens.Green,
                bg = DawnTokens.GreenSoft,
                onClick = {
                    onDismiss()
                    onExportPlainText()
                },
            )
            ExportFormatRow(
                title = "导出为精美网页 (.html)",
                subtitle = "手机浏览器打开即可美观阅读或一键打印存为 PDF",
                accent = DawnTokens.Amber,
                bg = DawnTokens.GoldSoft,
                onClick = {
                    onDismiss()
                    onExportHtml()
                },
            )
        }
    }
}

@Composable
private fun ExportFormatRow(
    title: String,
    subtitle: String,
    accent: Color,
    bg: Color,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFFF6F8FC))
            .border(0.85.dp, DawnTokens.Silver, RoundedCornerShape(14.dp))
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
            Text(title, style = SolType.BodyStrong.copy(fontSize = 13.5.sp), color = DawnTokens.Ink)
            Text(subtitle, style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.sp), color = DawnTokens.Ink3)
        }
        Box(
            Modifier
                .clip(SolShapes.Pill)
                .background(bg)
                .padding(horizontal = 9.dp, vertical = 4.dp),
        ) {
            Text("导出", style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = accent)
        }
    }
}

@Composable
private fun ArchiveFilterPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .clip(SolShapes.Pill)
            .background(if (selected) DawnTokens.BlueSoft else Color(0xFFEFF2F7))
            .border(
                width = 0.8.dp,
                color = if (selected) Color(0xFFB6CFF7) else Color.Transparent,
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
            color = if (selected) DawnTokens.Blue else DawnTokens.Ink2,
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
