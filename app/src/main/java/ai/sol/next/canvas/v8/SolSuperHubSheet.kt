/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Productivity SuperHub Studio UI)
 */

package ai.sol.next.canvas.v8

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.core.hyper.SolSuperHubEngine
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/**
 * Clean 3-Tab Sol Efficiency Studio Sheet (`Sol 效率工坊`):
 * - Tab 0 `一键行动`: 12 curated 1-tap workflows with clean Surface ripples & zero jargon
 * - Tab 1 `闪念与目标`: Offline Spark Notes & Long-Horizon Goals with add, delete & expand-all
 * - Tab 2 `剪贴板与省流`: Explicit on-demand Smart Clipboard analysis (zero auto-paste spam!) + consumer efficiency telemetry
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolSuperHubSheet(
    app: SolNextApp,
    isDark: Boolean,
    onDismiss: () -> Unit,
    onSubmitWorkflow: (String) -> Unit,
    onExecuteWorkflow: ((SolSuperHubEngine.SuperWorkflow) -> Unit)? = null,
) {
    val palette = rememberOrbitPalette(isDark)
    val activeLanguageForTools=ai.sol.next.i18n.LocalSolLanguage.current
    val tokenStats by app.tokenSaver.stats.collectAsState()
    val goals by app.superHub.goals.collectAsState()
    val notes by app.superHub.notes.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) } // 0=一键行动, 1=闪念与目标, 2=剪贴板与省流
    var quickSparkDraft by remember { mutableStateOf("") }
    var noteSearchQuery by remember { mutableStateOf("") }
    var quickGoalDraft by remember { mutableStateOf("") }
    var showAllNotes by remember { mutableStateOf(false) }
    var showAllGoals by remember { mutableStateOf(false) }

    // Never auto-read ClipboardManager on sheet open (respects Android 16 privacy toast expectations)
    var clipChecked by remember { mutableStateOf(false) }
    var clipSuggestion by remember { mutableStateOf<SolSuperHubEngine.ClipboardSuggestion?>(null) }

    val directHits = tokenStats.zeroTokenHits + tokenStats.cacheHits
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
                .padding(horizontal = 18.dp, vertical = 8.dp)
                .testTag("sol-super-hub-sheet"),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = "Sol 效率工坊",
                    style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold),
                    color = palette.ink,
                )
                Text(
                    text = "常用场景一键直达 · 灵感速记、长期目标与智能省流",
                    style = SolType.Micro.copy(fontSize = 12.sp),
                    color = palette.ink3,
                )
            }

            // 3-Tab Segmented Switcher
            Surface(
                shape = SolShapes.Pill,
                color = palette.surface,
                border = BorderStroke(0.75.dp, palette.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    listOf("一键行动", "闪念与目标", "剪贴板与省流").forEachIndexed { idx, label ->
                        val active = selectedTab == idx
                        Surface(
                            onClick = { selectedTab = idx },
                            shape = SolShapes.Pill,
                            color = if (active) palette.blueContainer else Color.Transparent,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("super-hub-tab-$idx"),
                        ) {
                            Text(
                                text = label,
                                style = SolType.Micro.copy(
                                    fontSize = 12.5.sp,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                color = if (active) palette.onBlueContainer else palette.ink2,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }

            when (selectedTab) {
                // ── Tab 0: 一键行动 (12 Super Workflows) ────────────────────────
                0 -> {
                    val rows = remember(activeLanguageForTools) {
                        (SolSuperHubEngine.SUPER_WORKFLOWS + listOf(
                            SolSuperHubEngine.SuperWorkflow("workspace", when(activeLanguageForTools.code){"ru"->"Рабочая область";"en"->"Workspace";else->ai.sol.next.i18n.SolLabels.show("工作区")}, ai.sol.next.i18n.SolLabels.show("工具"), "工作区",true,"workspace"),
                            SolSuperHubEngine.SuperWorkflow("sol_steps", ai.sol.next.i18n.SolLabels.show("执行与教学"),ai.sol.next.i18n.SolLabels.show("步骤"),"执行与教学",true,"sol_steps")
                        )).chunked(2)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        rows.forEach { pair ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(9.dp),
                            ) {
                                pair.forEach { wf ->
                                    Surface(
                                        onClick = {
                                            onDismiss()
                                            if (onExecuteWorkflow != null) {
                                                onExecuteWorkflow(wf)
                                            } else {
                                                onSubmitWorkflow(wf.prompt)
                                            }
                                        },
                                        shape = RoundedCornerShape(16.dp),
                                        color = palette.surface,
                                        border = BorderStroke(0.75.dp, palette.border),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(horizontal = 13.dp, vertical = 12.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Text(
                                                text = wf.title,
                                                style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                                                color = palette.ink,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = wf.badge,
                                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                                color = if (wf.zeroTokenHint) palette.green else palette.blue,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                                if (pair.size == 1) {
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }

                // ── Tab 1: 闪念与目标 (Offline Spark Notes + Long-Horizon Goals) ──
                1 -> {
                    // Offline Spark Notes
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = palette.surface,
                        border = BorderStroke(0.75.dp, palette.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "灵感闪念盒（${notes.size} 条）",
                                        style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                        color = palette.ink,
                                    )
                                    Text(
                                        text = "本地离线极速记录，支持 #标签 检索",
                                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                                        color = palette.ink3,
                                    )
                                }
                                if (notes.size > 4) {
                                    TextButton(
                                        onClick = { showAllNotes = !showAllNotes },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            text = if (showAllNotes) "收起" else "查看全部",
                                            fontSize = 12.sp,
                                            color = palette.blue,
                                        )
                                    }
                                }
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = quickSparkDraft,
                                    onValueChange = { quickSparkDraft = it },
                                    placeholder = { Text("随手记一条灵感，支持 #标签…", fontSize = 12.5.sp) },
                                    singleLine = true,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.weight(1f),
                                )
                                Button(
                                    onClick = {
                                        if (quickSparkDraft.isNotBlank()) {
                                            app.superHub.addNote(quickSparkDraft)
                                            app.tokenSaver.recordExternalZeroTokenSave(700L)
                                            quickSparkDraft = ""
                                        }
                                    },
                                    shape = SolShapes.Pill,
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                ) { Text("速记", fontSize = 13.sp, maxLines = 1, softWrap = false) }
                            }
                            if (notes.isNotEmpty()) {
                                OutlinedTextField(
                                    value = noteSearchQuery,
                                    onValueChange = { noteSearchQuery = it },
                                    placeholder = { Text("搜索闪念或输入 #标签 过滤…", fontSize = 12.sp) },
                                    singleLine = true,
                                    trailingIcon = if (noteSearchQuery.isNotEmpty()) {
                                        {
                                            TextButton(
                                                onClick = { noteSearchQuery = "" },
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                            ) {
                                                Text("清除", fontSize = 11.5.sp, color = palette.blue)
                                            }
                                        }
                                    } else {
                                        null
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("sol-super-hub-note-search"),
                                )
                                val extractedTags = remember(notes) {
                                    val tagRx = Regex("""#[\p{L}\p{N}_-]+""")
                                    notes.flatMap { n -> tagRx.findAll(n.content).map { it.value }.toList() }
                                        .distinct()
                                        .take(12)
                                }
                                if (extractedTags.isNotEmpty()) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        extractedTags.forEach { tag ->
                                            val activeTag = noteSearchQuery.trim().equals(tag, ignoreCase = true)
                                            Surface(
                                                onClick = { noteSearchQuery = if (activeTag) "" else tag },
                                                shape = SolShapes.Pill,
                                                color = if (activeTag) palette.blue else palette.blueContainer.copy(alpha = 0.72f),
                                            ) {
                                                Text(
                                                    text = tag,
                                                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                                    color = if (activeTag) palette.onBlue else palette.onBlueContainer,
                                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            val queryTrimmed = noteSearchQuery.trim()
                            val filteredNotes = remember(notes, queryTrimmed) {
                                if (queryTrimmed.isEmpty()) notes
                                else notes.filter { it.content.contains(queryTrimmed, ignoreCase = true) }
                            }
                            if (notes.isEmpty()) {
                                Text(
                                    text = "还没有记录闪念，写下第一条想法吧。",
                                    style = SolType.Micro.copy(fontSize = 12.sp),
                                    color = palette.ink3,
                                )
                            } else if (filteredNotes.isEmpty()) {
                                Text(
                                    text = "未找到匹配「$queryTrimmed」的闪念或 #标签。",
                                    style = SolType.Micro.copy(fontSize = 12.sp),
                                    color = palette.ink3,
                                )
                            } else {
                                val displayedNotes = if (showAllNotes || queryTrimmed.isNotEmpty()) filteredNotes else filteredNotes.take(4)
                                displayedNotes.forEach { n ->
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = palette.bg.copy(alpha = 0.72f),
                                        border = BorderStroke(0.6.dp, palette.hairline),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(start = 11.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Text(
                                                text = "• ${n.content}",
                                                style = SolType.Body.copy(fontSize = 13.sp, lineHeight = 18.sp),
                                                color = palette.ink,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            TextButton(
                                                onClick = { app.superHub.deleteNote(n.id) },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                            ) {
                                                Text("删除", fontSize = 11.5.sp, color = palette.ink3)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Persistent Long-Horizon Goals
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = palette.surface,
                        border = BorderStroke(0.75.dp, palette.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "长期目标追踪（${goals.size} 项）",
                                        style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                        color = palette.ink,
                                    )
                                    Text(
                                        text = "轻点目标推进进度，跨天持续跟进",
                                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                                        color = palette.ink3,
                                    )
                                }
                                if (goals.size > 4) {
                                    TextButton(
                                        onClick = { showAllGoals = !showAllGoals },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            text = if (showAllGoals) "收起" else "查看全部",
                                            fontSize = 12.sp,
                                            color = palette.blue,
                                        )
                                    }
                                }
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = quickGoalDraft,
                                    onValueChange = { quickGoalDraft = it },
                                    placeholder = { Text("添加需要持续跟进的目标…", fontSize = 12.5.sp) },
                                    singleLine = true,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedButton(
                                    onClick = {
                                        if (quickGoalDraft.isNotBlank()) {
                                            app.superHub.addGoal(quickGoalDraft)
                                            quickGoalDraft = ""
                                        }
                                    },
                                    shape = SolShapes.Pill,
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                ) { Text("添加", fontSize = 13.sp, maxLines = 1, softWrap = false) }
                            }
                            if (goals.isEmpty()) {
                                Text(
                                    text = "暂无追踪中的长期目标，添加一项让 Sol 持续提醒与协助。",
                                    style = SolType.Micro.copy(fontSize = 12.sp),
                                    color = palette.ink3,
                                )
                            } else {
                                val displayedGoals = if (showAllGoals) goals else goals.take(4)
                                displayedGoals.forEach { g ->
                                    Surface(
                                        onClick = { app.superHub.advanceGoal(g.id) },
                                        shape = RoundedCornerShape(12.dp),
                                        color = palette.bg.copy(alpha = 0.72f),
                                        border = BorderStroke(0.6.dp, palette.hairline),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(start = 11.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = "${if (g.completed) "✓" else "○"} ${g.title}",
                                                style = SolType.Body.copy(fontSize = 13.sp),
                                                color = if (g.completed) palette.green else palette.ink,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            Text(
                                                text = if (g.completed) "已完成" else "推进",
                                                style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                                color = if (g.completed) palette.green else palette.onBlueContainer,
                                                maxLines = 1,
                                                softWrap = false,
                                                modifier = Modifier
                                                    .clip(SolShapes.Pill)
                                                    .background(if (g.completed) palette.greenSoft else palette.blueContainer)
                                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                                            )
                                            TextButton(
                                                onClick = { app.superHub.deleteGoal(g.id) },
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                            ) {
                                                Text("删除", fontSize = 11.5.sp, color = palette.ink3)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // ── Tab 2: 剪贴板与省流 (On-Demand Clipboard + Consumer Efficiency Telemetry) ──
                else -> {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = palette.surface,
                        border = BorderStroke(0.75.dp, palette.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = "智能剪贴板助手",
                                style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                color = palette.ink,
                            )
                            Text(
                                text = "尊重系统隐私，仅在你主动点击下方按钮时读取剪贴板，自动识别网页链接、快递单号、验证码或外语段落。",
                                style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                                color = palette.ink3,
                            )
                            Button(
                                onClick = {
                                    clipChecked = true
                                    clipSuggestion = runCatching {
                                        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        val text = cm?.primaryClip?.getItemAt(0)?.coerceToText(app)?.toString().orEmpty()
                                        SolSuperHubEngine.analyzeClipboard(text)
                                    }.getOrNull()
                                },
                                shape = SolShapes.Pill,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("super-hub-read-clipboard-btn"),
                            ) {
                                Text("读取并智能分析剪贴板", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                            }

                            val suggestion = clipSuggestion
                            if (suggestion != null) {
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = palette.blueContainer,
                                    border = BorderStroke(0.75.dp, palette.blue.copy(alpha = 0.30f)),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(13.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(3.dp),
                                        ) {
                                            Text(
                                                text = "识别结果 · ${suggestion.badge}",
                                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Bold),
                                                color = palette.onBlueContainer,
                                            )
                                            Text(
                                                text = suggestion.summary,
                                                style = SolType.Body.copy(fontSize = 13.sp),
                                                color = palette.onBlueContainer,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        Button(
                                            onClick = {
                                                onDismiss()
                                                onSubmitWorkflow(suggestion.actionPrompt)
                                            },
                                            shape = SolShapes.Pill,
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                        ) {
                                            Text(suggestion.actionLabel, fontSize = 12.sp, maxLines = 1, softWrap = false)
                                        }
                                    }
                                }
                            } else if (clipChecked) {
                                Text(
                                    text = "当前剪贴板为空或暂无可自动识别内容，复制链接、单号或外语段落后再点一次即可。",
                                    style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                                    color = palette.ink3,
                                )
                            }
                        }
                    }

                    // Consumer-Friendly Efficiency Telemetry (zero raw "Token" jargon)
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = palette.surface,
                        border = BorderStroke(0.75.dp, palette.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "智能省流与加速统计",
                                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                    color = palette.ink,
                                )
                                Text(
                                    text = "常用计算、问答复用与长任务上下文均由本机自动优化提速",
                                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                                    color = palette.ink3,
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                HubStat("智能直达次数", "$directHits", palette.blue, palette.ink2)
                                HubStat("本地秒算", "${tokenStats.zeroTokenHits}", palette.green, palette.ink2)
                                HubStat("智能缓存", "${tokenStats.cacheHits}", palette.ink, palette.ink2)
                                HubStat("精简次数", tokenStats.compactionsRun.toString(), palette.green, palette.ink2)
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun HubStat(
    label: String,
    value: String,
    valueColor: Color,
    labelColor: Color,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = value,
            style = SolType.BodyStrong.copy(fontSize = 15.sp, fontFeatureSettings = "tnum"),
            color = valueColor,
            maxLines = 1,
            softWrap = false,
        )
        Text(
            text = label,
            style = SolType.Micro.copy(fontSize = 11.sp),
            color = labelColor,
            maxLines = 1,
            softWrap = false,
        )
    }
}
