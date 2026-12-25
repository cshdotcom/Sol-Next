/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.calls.CallDirection
import ai.sol.next.calls.CallPhase
import ai.sol.next.calls.CallTaskBrief
import ai.sol.next.calls.SolCallPolicy
import ai.sol.next.calls.SolCallRuntimeState
import ai.sol.next.calls.SummaryStatus
import ai.sol.next.canvas.v8.SolOrbitLogoMark
import ai.sol.next.core.chat.SolConversationStore
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.os.SolPermissionBootstrap
import ai.sol.next.os.SolRomAdapter
import ai.sol.next.personal.SolAgentPersonaStore
import ai.sol.next.personal.SolRoutine
import ai.sol.next.personal.SolTaskCenterStore
import ai.sol.next.session.SolSessionHub
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.provider.ContactsContract
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * Sol Next Material 3 Sub-Screens:
 *  - [SolOrbitAgentsScreen] (`智能体管理器`)
 *  - [SolOrbitMemoryScreen] (`已保存的信息 / 记忆与知识`)
 *  - [SolOrbitScheduledScreen] (`已安排与任务`)
 *  - [SolOrbitExtensionsScreen] (`扩展与工具`)
 *  - [SolOrbitPermissionsScreen] (`权限与无线调试`)
 *  - [SolOrbitAiCallScreen] (`AI 智能电话 · 超感实时语音`)
 *
 * Unified `#FFFFFF` light / `#0E0F11` dark adaptive Material 3 design across every screen.
 */

// ---------------------------------------------------------------------------
// 1. Specialist Agents Manager (`智能体管理器`)
// ---------------------------------------------------------------------------
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun SolOrbitAgentsScreen(
    isDark: Boolean,
    agents: List<SolAgentPersonaStore.SolAgentPersona>,
    activeAgentId: String? = null,
    initialSelectedAgentId: String? = null,
    onConsumeInitialAgent: () -> Unit = {},
    onBack: () -> Unit,
    onCreateAgent: (name: String, subtitle: String, category: String, instruction: String) -> Unit,
    onUpdateAgent: (id: String, name: String, subtitle: String, category: String, instruction: String) -> Unit = { _, _, _, _, _ -> },
    onDeleteAgent: (String) -> Unit,
    onLaunchAgent: (SolAgentPersonaStore.SolAgentPersona, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = rememberOrbitPalette(isDark)
    var category by remember { mutableStateOf("全部") }
    var createOpen by remember { mutableStateOf(false) }
    var editingAgent by remember { mutableStateOf<SolAgentPersonaStore.SolAgentPersona?>(null) }
    var selectedAgent by remember { mutableStateOf<SolAgentPersonaStore.SolAgentPersona?>(null) }

    androidx.compose.runtime.LaunchedEffect(initialSelectedAgentId, agents) {
        if (!initialSelectedAgentId.isNullOrBlank()) {
            selectedAgent = agents.firstOrNull { it.id == initialSelectedAgentId }
            onConsumeInitialAgent()
        }
    }

    val categories = remember { listOf("全部", "工作", "生活", "专业", "我的") }
    val filtered = remember(agents, category) {
        when (category) {
            "全部" -> agents
            "我的" -> agents.filter { it.isCustom }
            else -> agents.filter { it.category == category }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .testTag("sol-orbit-gems"),
    ) {
        OrbitSubPageTopBar(
            palette = palette,
            title = "智能体管理器",
            onBack = onBack,
            trailing = {
                TextButton(onClick = { createOpen = true }) {
                    Text(ai.sol.next.i18n.SolLabels.show("+ 新建智能体"), fontWeight = FontWeight.Medium)
                }
            },
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            categories.forEach { cat ->
                FilterChip(
                    selected = category == cat,
                    onClick = { category = cat },
                    label = { Text(cat) },
                )
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (filtered.isEmpty()) {
                item(key = "gems_empty") {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = palette.surface,
                        border = BorderStroke(0.5.dp, palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OrbitIcon(OrbitIconKind.GEM, palette.blue, 26.dp)
                            Text(
                                text = if (category == "我的") "还没有自定义智能体" else "该分类下暂无智能体",
                                style = SolType.BodyStrong.copy(fontSize = 15.5.sp),
                                color = palette.ink,
                            )
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("你可以创建专属工作流、代码审查、行业研究或生活管家智能体，并在对话中通过 @ 随时唤起。"),
                                style = SolType.Micro.copy(fontSize = 13.sp, lineHeight = 18.5.sp),
                                color = palette.ink3,
                                textAlign = TextAlign.Center,
                            )
                            Button(
                                onClick = { createOpen = true },
                                shape = SolShapes.Pill,
                                colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                            ) {
                                Text(ai.sol.next.i18n.SolLabels.show("+ 立即新建智能体"), fontSize = 13.5.sp)
                            }
                        }
                    }
                }
            } else {
                items(filtered, key = { it.id }) { gem ->
                    Surface(
                        onClick = { selectedAgent = gem },
                        shape = RoundedCornerShape(20.dp),
                        color = palette.surface,
                        border = BorderStroke(0.5.dp, palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(palette.blueContainer.copy(alpha = 0.80f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                OrbitIcon(OrbitIconKind.GEM, palette.onBlueContainer, 19.dp)
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        gem.name,
                                        style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                                        color = palette.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (gem.id == activeAgentId) {
                                        Text(
                                            text = ai.sol.next.i18n.SolLabels.show("生效中"),
                                            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                                            color = palette.green,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier
                                                .clip(SolShapes.Pill)
                                                .background(palette.greenSoft)
                                                .padding(horizontal = 7.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                                Text(
                                    gem.subtitle,
                                    style = SolType.Micro.copy(fontSize = 13.sp, lineHeight = 18.5.sp),
                                    color = palette.ink3,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (gem.isCustom) {
                                IconButton(
                                    onClick = { editingAgent = gem },
                                    modifier = Modifier
                                        .size(34.dp)
                                        .semantics { contentDescription = "编辑智能体 ${gem.name}" },
                                ) {
                                    OrbitIcon(OrbitIconKind.EDIT, palette.ink2, 16.dp)
                                }
                                IconButton(
                                    onClick = { onDeleteAgent(gem.id) },
                                    modifier = Modifier
                                        .size(34.dp)
                                        .semantics { contentDescription = "删除智能体 ${gem.name}" },
                                ) {
                                    OrbitIcon(OrbitIconKind.TRASH, palette.ink3, 16.dp)
                                }
                            } else {
                                OrbitIcon(OrbitIconKind.CHEVRON_RIGHT, palette.ink3, 16.dp)
                            }
                        }
                    }
                }
            }
        }
    }

    selectedAgent?.let { ag ->
        var customPrompt by remember(ag.id) { mutableStateOf("") }
        androidx.compose.material3.ModalBottomSheet(
            onDismissRequest = { selectedAgent = null },
            sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = palette.sheetBg,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(44.dp).clip(CircleShape).background(palette.blueContainer), contentAlignment = Alignment.Center) {
                        OrbitIcon(OrbitIconKind.GEM, palette.onBlueContainer, 22.dp)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(ag.name, style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Medium), color = palette.ink)
                        Text(ag.subtitle, style = SolType.Micro.copy(fontSize = 12.5.sp), color = palette.ink3)
                    }
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = palette.surface,
                    border = BorderStroke(0.75.dp, palette.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(ai.sol.next.i18n.SolLabels.show("生效系统指令（绑定至当前对话与任务）"), style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = palette.blue)
                            if (ag.isCustom) {
                                Text(
                                    text = ai.sol.next.i18n.SolLabels.show("编辑"),
                                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.blue,
                                    modifier = Modifier.clickable {
                                        selectedAgent = null
                                        editingAgent = ag
                                    },
                                )
                            }
                        }
                        Text(
                            text = ag.systemInstruction,
                            style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                            color = palette.ink2,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (ag.starterPrompts.isNotEmpty()) {
                    Text(ai.sol.next.i18n.SolLabels.show("快捷发起"), style = SolType.Micro.copy(fontSize = 12.sp), color = palette.ink3)
                    ag.starterPrompts.forEach { starter ->
                        Surface(
                            onClick = {
                                selectedAgent = null
                                onLaunchAgent(ag, starter)
                            },
                            shape = RoundedCornerShape(16.dp),
                            color = palette.surface,
                            border = BorderStroke(0.75.dp, palette.border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = starter,
                                style = SolType.Body.copy(fontSize = 14.sp),
                                color = palette.ink,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = customPrompt,
                    onValueChange = { customPrompt = it },
                    label = { Text("向「${ag.name}」提问或布置任务") },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = {
                        val q = customPrompt.trim().ifBlank { ag.starterPrompts.firstOrNull().orEmpty() }
                        selectedAgent = null
                        onLaunchAgent(ag, q)
                    },
                    shape = SolShapes.Pill,
                    colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("立即开始对话"), style = SolType.BodyStrong.copy(fontSize = 15.sp))
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }

    if (createOpen) {
        var name by remember { mutableStateOf("") }
        var sub by remember { mutableStateOf("") }
        var cat by remember { mutableStateOf("我的") }
        var inst by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { createOpen = false },
            containerColor = palette.sheetBg,
            title = { Text(ai.sol.next.i18n.SolLabels.show("新建自定义智能体"), fontSize = 18.sp, fontWeight = FontWeight.Medium, color = palette.ink) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("我的", "工作", "生活", "专业").forEach { c ->
                            FilterChip(
                                selected = cat == c,
                                onClick = { cat = c },
                                label = { Text(c, fontSize = 12.sp, maxLines = 1, softWrap = false) },
                            )
                        }
                    }
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text(ai.sol.next.i18n.SolLabels.show("名称")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = sub, onValueChange = { sub = it }, label = { Text(ai.sol.next.i18n.SolLabels.show("简介")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = inst, onValueChange = { inst = it }, label = { Text(ai.sol.next.i18n.SolLabels.show("系统指令（告诉智能体如何协助你）")) }, minLines = 3, modifier = Modifier.fillMaxWidth())
                }
            },
            dismissButton = { TextButton(onClick = { createOpen = false }) { Text(ai.sol.next.i18n.SolLabels.show("取消")) } },
            confirmButton = {
                TextButton(
                    enabled = name.isNotBlank(),
                    onClick = {
                        if (name.isNotBlank()) {
                            onCreateAgent(name.trim(), sub.trim().ifBlank { "自定义专属智能体" }, cat, inst.trim().ifBlank { "请作为我的专属助手协助处理任务。" })
                            createOpen = false
                        }
                    },
                ) { Text(ai.sol.next.i18n.SolLabels.show("保存"), fontWeight = FontWeight.SemiBold) }
            },
        )
    }

    editingAgent?.let { target ->
        var name by remember(target.id) { mutableStateOf(target.name) }
        var sub by remember(target.id) { mutableStateOf(target.subtitle) }
        var inst by remember(target.id) { mutableStateOf(target.systemInstruction) }
        AlertDialog(
            onDismissRequest = { editingAgent = null },
            containerColor = palette.sheetBg,
            title = { Text(ai.sol.next.i18n.SolLabels.show("编辑自定义智能体"), fontSize = 18.sp, fontWeight = FontWeight.Medium, color = palette.ink) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text(ai.sol.next.i18n.SolLabels.show("名称")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = sub, onValueChange = { sub = it }, label = { Text(ai.sol.next.i18n.SolLabels.show("简介")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = inst, onValueChange = { inst = it }, label = { Text(ai.sol.next.i18n.SolLabels.show("系统指令")) }, minLines = 3, modifier = Modifier.fillMaxWidth())
                }
            },
            dismissButton = { TextButton(onClick = { editingAgent = null }) { Text(ai.sol.next.i18n.SolLabels.show("取消")) } },
            confirmButton = {
                TextButton(
                    enabled = name.isNotBlank(),
                    onClick = {
                        if (name.isNotBlank()) {
                            onUpdateAgent(target.id, name.trim(), sub.trim(), target.category, inst.trim())
                            editingAgent = null
                        }
                    },
                ) { Text(ai.sol.next.i18n.SolLabels.show("更新保存"), fontWeight = FontWeight.SemiBold) }
            },
        )
    }
}

// ---------------------------------------------------------------------------
// 2. Saved Info & Memory (`已保存的信息 / 记忆与知识`)
// ---------------------------------------------------------------------------
@Composable
fun SolOrbitMemoryScreen(
    isDark: Boolean,
    app: SolNextApp,
    onBack: () -> Unit,
    onSelectThread: (String) -> Unit,
    onOpenReportArchive: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = rememberOrbitPalette(isDark)
    val context = LocalContext.current
    val facts by app.personalTwin.encryptedFactsStore.facts.collectAsState()
    val titans by app.titansMemory.memories.collectAsState()
    val reports by app.reportArchive.reports.collectAsState()
    var addOpen by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var editingFact by remember { mutableStateOf<ai.sol.next.personal.SolPersonalFact?>(null) }
    var memoryMdViewerOpen by remember { mutableStateOf(false) }
    var memoryMdContent by remember { mutableStateOf("") }
    var memoryMdLoading by remember { mutableStateOf(false) }

    LaunchedEffect(memoryMdViewerOpen, facts) {
        if (memoryMdViewerOpen) {
            memoryMdLoading = true
            memoryMdContent = withContext(Dispatchers.IO) {
                runCatching { app.markdownMemory.readMemory() }.getOrDefault("")
            }
            memoryMdLoading = false
        }
    }

    val filteredFacts = remember(facts, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) facts else facts.filter { it.fact.lowercase().contains(q) || it.category.lowercase().contains(q) }
    }
    val filteredTitans = remember(titans, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) titans.take(20) else titans.filter { it.content.lowercase().contains(q) || it.topic.lowercase().contains(q) }.take(20)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .testTag("sol-orbit-memory"),
    ) {
        OrbitSubPageTopBar(
            palette = palette,
            title = "已保存的信息",
            onBack = onBack,
            trailing = {
                TextButton(onClick = { addOpen = true }) { Text(ai.sol.next.i18n.SolLabels.show("+ 添加"), fontWeight = FontWeight.Medium) }
            },
        )

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text(ai.sol.next.i18n.SolLabels.show("搜索已保存的偏好、习惯或记忆…")) },
            singleLine = true,
            trailingIcon = if (searchQuery.isNotEmpty()) {
                {
                    IconButton(
                        onClick = { searchQuery = "" },
                        modifier = Modifier.semantics { contentDescription = "清空搜索词" },
                    ) {
                        OrbitIcon(OrbitIconKind.CLOSE, palette.ink3, 15.dp)
                    }
                }
            } else null,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 4.dp),
        )

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item(key = "mem_intro") {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = palette.greenSoft,
                    border = BorderStroke(0.5.dp, palette.green.copy(alpha = 0.25f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "✓ 已实时接入「对话」与「虚拟屏任务」提示词 · 共 ${facts.size} 条本地 AES-256 加密偏好 + ${titans.size} 条自动沉淀记忆（点击任意条目可编辑）",
                        style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.5.sp),
                        color = palette.green,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            }

            item(key = "mem_markdown_viewer") {
                Surface(
                    onClick = { memoryMdViewerOpen = true },
                    shape = RoundedCornerShape(20.dp),
                    color = palette.surface,
                    border = BorderStroke(0.5.dp, palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("orbit-memory-md-viewer-btn"),
                ) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        OrbitIcon(OrbitIconKind.FILE, palette.blue, 20.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(ai.sol.next.i18n.SolLabels.show("查看 MEMORY.md"), style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold), color = palette.ink)
                            Text(ai.sol.next.i18n.SolLabels.show("只读浏览透明 Markdown 长期记忆档案（已自动隐私脱敏）"), style = SolType.Micro.copy(fontSize = 13.sp), color = palette.ink3)
                        }
                        OrbitIcon(OrbitIconKind.CHEVRON_RIGHT, palette.ink3, 16.dp)
                    }
                }
            }

            item(key = "mem_reports_link") {
                Surface(
                    onClick = onOpenReportArchive,
                    shape = RoundedCornerShape(20.dp),
                    color = palette.surface,
                    border = BorderStroke(0.5.dp, palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        OrbitIcon(OrbitIconKind.GRID_LIBRARY, palette.blue, 20.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(ai.sol.next.i18n.SolLabels.show("永久报告与文档库"), style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold), color = palette.ink)
                            Text("已归档 ${reports.size} 份任务报告 · 点击查看与导出", style = SolType.Micro.copy(fontSize = 13.sp), color = palette.ink3)
                        }
                        OrbitIcon(OrbitIconKind.CHEVRON_RIGHT, palette.ink3, 16.dp)
                    }
                }
            }

            if (filteredFacts.isEmpty() && filteredTitans.isEmpty()) {
                item(key = "mem_empty") {
                    Text(
                        text = if (searchQuery.isNotBlank()) "未找到包含「$searchQuery」的记忆条目。"
                        else "还没有手动保存的信息。点右上角「+ 添加」，例如「我喜欢简洁分点回复」或「默认用高德地图导航」。",
                        style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 21.sp),
                        color = palette.ink3,
                        modifier = Modifier.padding(vertical = 24.dp),
                    )
                }
            } else {
                items(filteredFacts, key = { "fact_${it.id}" }) { item ->
                    Surface(
                        onClick = { editingFact = item },
                        shape = RoundedCornerShape(20.dp),
                        color = palette.surface,
                        border = BorderStroke(0.5.dp, palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(item.category, style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = palette.blue)
                                Text(item.fact, style = SolType.Body.copy(fontSize = 14.5.sp, lineHeight = 20.sp), color = palette.ink)
                            }
                            IconButton(
                                onClick = { editingFact = item },
                                modifier = Modifier
                                    .size(34.dp)
                                    .semantics { contentDescription = "编辑记忆" },
                            ) {
                                OrbitIcon(OrbitIconKind.EDIT, palette.ink2, 15.dp)
                            }
                            IconButton(
                                onClick = {
                                    app.personalTwin.deleteFact(item.id)
                                    runCatching {
                                        android.widget.Toast.makeText(context, ai.sol.next.i18n.SolLabels.show("已删除该条记忆"), android.widget.Toast.LENGTH_SHORT).show()
                                    }
                                },
                                modifier = Modifier
                                    .size(34.dp)
                                    .semantics { contentDescription = "删除记忆" },
                            ) {
                                OrbitIcon(OrbitIconKind.TRASH, palette.ink3, 16.dp)
                            }
                        }
                    }
                }
                items(filteredTitans, key = { "titans_${it.id}" }) { m ->
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = palette.surface,
                        border = BorderStroke(0.5.dp, palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("自动记忆 · ${m.topic.ifBlank { m.category }}", style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = palette.ink3)
                            Text(m.content, style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 20.sp), color = palette.ink)
                        }
                    }
                }
            }
        }
    }

    editingFact?.let { target ->
        var text by remember(target.id) { mutableStateOf(target.fact) }
        var cat by remember(target.id) { mutableStateOf(target.category) }
        AlertDialog(
            onDismissRequest = { editingFact = null },
            containerColor = palette.sheetBg,
            title = { Text(ai.sol.next.i18n.SolLabels.show("编辑已保存的信息"), fontSize = 18.sp, fontWeight = FontWeight.Medium, color = palette.ink) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("偏好", "习惯", "重要信息").forEach { c ->
                            FilterChip(selected = cat == c, onClick = { cat = c }, label = { Text(c, maxLines = 1, softWrap = false) })
                        }
                    }
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        label = { Text(ai.sol.next.i18n.SolLabels.show("记忆内容")) },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            dismissButton = { TextButton(onClick = { editingFact = null }) { Text(ai.sol.next.i18n.SolLabels.show("取消")) } },
            confirmButton = {
                TextButton(
                    enabled = text.isNotBlank(),
                    onClick = {
                        if (text.isNotBlank()) {
                            app.personalTwin.encryptedFactsStore.addFact(text.trim(), cat, explicitId = target.id)
                            editingFact = null
                        }
                    },
                ) { Text(ai.sol.next.i18n.SolLabels.show("保存修改"), fontWeight = FontWeight.SemiBold) }
            },
        )
    }

    if (memoryMdViewerOpen) {
        AlertDialog(
            onDismissRequest = { memoryMdViewerOpen = false },
            containerColor = palette.sheetBg,
            title = {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("MEMORY.md（只读）"),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.ink,
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (memoryMdLoading) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("正在读取 MEMORY.md…"),
                            style = SolType.Micro.copy(fontSize = 13.sp),
                            color = palette.ink3,
                        )
                    } else {
                        SelectionContainer {
                            Text(
                                text = memoryMdContent.ifBlank { "暂无 MEMORY.md 内容" },
                                style = SolType.Micro.copy(
                                    fontSize = 12.5.sp,
                                    lineHeight = 19.sp,
                                    fontFamily = FontFamily.Monospace,
                                ),
                                color = palette.ink2,
                            )
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !memoryMdLoading && memoryMdContent.isNotBlank(),
                    onClick = {
                        runCatching {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("sol_memory_md", memoryMdContent))
                            android.widget.Toast.makeText(context, ai.sol.next.i18n.SolLabels.show("已复制 MEMORY.md 内容"), android.widget.Toast.LENGTH_SHORT).show()
                        }
                    },
                ) { Text(ai.sol.next.i18n.SolLabels.show("复制全文"), color = palette.blue) }
            },
            confirmButton = {
                TextButton(onClick = { memoryMdViewerOpen = false }) {
                    Text(ai.sol.next.i18n.SolLabels.show("关闭"), fontWeight = FontWeight.SemiBold)
                }
            },
        )
    }

    if (addOpen) {
        var text by remember { mutableStateOf("") }
        var cat by remember { mutableStateOf("偏好") }
        AlertDialog(
            onDismissRequest = { addOpen = false },
            containerColor = palette.sheetBg,
            title = { Text(ai.sol.next.i18n.SolLabels.show("添加已保存的信息"), fontSize = 18.sp, fontWeight = FontWeight.Medium, color = palette.ink) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("偏好", "习惯", "重要信息").forEach { c ->
                            FilterChip(selected = cat == c, onClick = { cat = c }, label = { Text(c, maxLines = 1, softWrap = false) })
                        }
                    }
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        label = { Text(ai.sol.next.i18n.SolLabels.show("想让 Sol Next 记住的内容")) },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            dismissButton = { TextButton(onClick = { addOpen = false }) { Text(ai.sol.next.i18n.SolLabels.show("取消")) } },
            confirmButton = {
                TextButton(
                    enabled = text.isNotBlank(),
                    onClick = {
                        if (text.isNotBlank()) {
                            app.personalTwin.encryptedFactsStore.addFact(text.trim(), cat)
                            addOpen = false
                        }
                    },
                ) { Text(ai.sol.next.i18n.SolLabels.show("保存"), fontWeight = FontWeight.SemiBold) }
            },
        )
    }
}

// ---------------------------------------------------------------------------
// 3. Scheduled Actions & Task Center (`已安排 / 任务中心`)
// ---------------------------------------------------------------------------
@Composable
fun SolOrbitScheduledScreen(
    isDark: Boolean,
    liveTurn: SolSessionHub.LiveTurn?,
    centerTasks: List<SolTaskCenterStore.CenterTask>,
    routines: List<SolRoutine>,
    threads: List<SolConversationStore.ConversationThread>,
    onBack: () -> Unit,
    onCreateTask: (title: String, prompt: String, runNow: Boolean) -> Unit,
    onCreateRoutine: (title: String, prompt: String, hour: Int, minute: Int, repeatDaily: Boolean) -> String? = { _, _, _, _, _ -> null },
    onCreateGoalRoutine: (title: String, prompt: String, hour: Int, minute: Int, intervalMinutes: Int, targetDays: Int, isGoal: Boolean) -> String? = { t, p, h, m, _, _, _ -> onCreateRoutine(t, p, h, m, true) },
    onToggleRoutine: (id: String, enabled: Boolean) -> Unit = { _, _ -> },
    onDeleteRoutine: (id: String) -> Unit = {},
    onRunTaskNow: (centerId: String?, prompt: String) -> Unit,
    onOpenLiveTask: () -> Unit,
    onOpenReportArchive: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = rememberOrbitPalette(isDark)
    var createOpen by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .testTag("sol-orbit-scheduled"),
    ) {
        OrbitSubPageTopBar(
            palette = palette,
            title = "已安排与任务",
            onBack = onBack,
            trailing = {
                TextButton(onClick = { createOpen = true }) { Text(ai.sol.next.i18n.SolLabels.show("+ 新建"), fontWeight = FontWeight.Medium) }
            },
        )

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (liveTurn?.active == true) {
                item(key = "live_running") {
                    Surface(
                        onClick = onOpenLiveTask,
                        shape = RoundedCornerShape(20.dp),
                        color = palette.blueContainer,
                        border = BorderStroke(0.5.dp, palette.blue.copy(alpha = 0.25f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(ai.sol.next.i18n.SolLabels.show("正在虚拟屏执行中"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = palette.onBlueContainer)
                            Text(liveTurn.intentText.ifBlank { "执行任务中…" }, style = SolType.BodyStrong.copy(fontSize = 15.5.sp), color = palette.onBlueContainer)
                            LinearProgressIndicator(
                                color = palette.blue,
                                trackColor = palette.surface,
                                modifier = Modifier.fillMaxWidth().height(4.dp).clip(SolShapes.Pill),
                            )
                        }
                    }
                }
            }

            item(key = "sec_routines") {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("长期自主目标与定时自动化 (${routines.size})", style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium), color = palette.ink2)
                    Text(ai.sol.next.i18n.SolLabels.show("支持数年不间断自愈守护 + 滚动压缩记忆，绝不因重启或上下文膨胀而中断"), style = SolType.Micro.copy(fontSize = 11.5.sp), color = palette.ink3)
                }
            }
            if (routines.isEmpty()) {
                item(key = "no_routines") {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = palette.surface,
                        border = BorderStroke(0.5.dp, palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(ai.sol.next.i18n.SolLabels.show("开启你的长期自主目标或定时任务"), style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold), color = palette.ink)
                            Text(ai.sol.next.i18n.SolLabels.show("无论是自媒体长期运营养号、每日热点选题与复盘，还是每天准点简报，Sol 都会跨天跨年持续为你稳定推进。"), style = SolType.Micro.copy(fontSize = 13.sp, lineHeight = 18.5.sp), color = palette.ink3)
                            TextButton(onClick = { createOpen = true }) {
                                Text(ai.sol.next.i18n.SolLabels.show("+ 新建长期 Goal / 自动化"), color = palette.blue, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            } else {
                items(routines, key = { "rt_${it.id}" }) { r ->
                    Surface(
                        onClick = { onRunTaskNow(null, r.prompt) },
                        shape = RoundedCornerShape(20.dp),
                        color = palette.surface,
                        border = BorderStroke(
                            0.5.dp,
                            if (r.enabled && r.isGoalMode) palette.blue.copy(alpha = 0.28f)
                            else palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f),
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            OrbitIcon(OrbitIconKind.CLOCK, if (r.enabled) palette.blue else palette.ink3, 20.dp)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(r.title, style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold), color = palette.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                    Text(
                                        text = r.badgeLabel(),
                                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                                        color = if (r.isGoalMode) palette.onBlueContainer else palette.ink3,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier
                                            .clip(SolShapes.Pill)
                                            .background(
                                                if (r.isGoalMode) palette.blueContainer.copy(alpha = 0.85f)
                                                else palette.ink.copy(alpha = if (palette.isDark) 0.08f else 0.05f),
                                            )
                                            .padding(horizontal = 7.dp, vertical = 2.dp),
                                    )
                                }
                                Text(
                                    "${r.formattedTime()} · ${r.lastSummary.ifBlank { r.prompt.take(38) }}",
                                    style = SolType.Micro.copy(fontSize = 12.5.sp, fontFeatureSettings = "tnum"),
                                    color = palette.ink3,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            androidx.compose.material3.Switch(
                                checked = r.enabled,
                                onCheckedChange = { onToggleRoutine(r.id, it) },
                            )
                            IconButton(
                                onClick = { onDeleteRoutine(r.id) },
                                modifier = Modifier
                                    .size(32.dp)
                                    .semantics { contentDescription = "删除定时任务 ${r.title}" },
                            ) {
                                OrbitIcon(OrbitIconKind.TRASH, palette.ink3, 15.dp)
                            }
                        }
                    }
                }
            }

            if (centerTasks.isNotEmpty()) {
                item(key = "sec_queue") {
                    Text("任务队列 (${centerTasks.size})", style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium), color = palette.ink3)
                }
                items(centerTasks, key = { "ct_${it.id}" }) { ct ->
                    Surface(
                        onClick = { onRunTaskNow(ct.id, ct.prompt) },
                        shape = RoundedCornerShape(20.dp),
                        color = palette.surface,
                        border = BorderStroke(0.5.dp, palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(ct.title, style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold), color = palette.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(ct.prompt, style = SolType.Micro.copy(fontSize = 13.sp), color = palette.ink3, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("运行"),
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                color = palette.onBlueContainer,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier
                                    .clip(SolShapes.Pill)
                                    .background(palette.blueContainer.copy(alpha = 0.85f))
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }

            item(key = "open_archive") {
                OutlinedButton(onClick = onOpenReportArchive, shape = SolShapes.Pill, modifier = Modifier.fillMaxWidth()) {
                    Text(ai.sol.next.i18n.SolLabels.show("查看全部历史任务报告库"))
                }
            }
        }
    }

    if (createOpen) {
        var createMode by remember { mutableStateOf("goal") } // "goal" | "routine" | "task"
        var runNow by remember { mutableStateOf(true) }
        var title by remember { mutableStateOf("") }
        var prompt by remember { mutableStateOf("") }
        var hourStr by remember { mutableStateOf("09") }
        var minStr by remember { mutableStateOf("00") }
        var intervalMinutes by remember { mutableStateOf(0) } // 0 = daily at hour:min, 120 = every 2h, 360 = every 6h
        var targetDays by remember { mutableStateOf(0) } // 0 = multi-year continuous, 30, 365, 1095
        var err by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { createOpen = false },
            containerColor = palette.sheetBg,
            title = { Text(ai.sol.next.i18n.SolLabels.show("新建长期目标 / 自动化"), fontSize = 18.sp, fontWeight = FontWeight.Medium, color = palette.ink) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = createMode == "goal", onClick = { createMode = "goal" }, label = { Text(ai.sol.next.i18n.SolLabels.show("长期 Goal"), fontSize = 12.sp, maxLines = 1, softWrap = false) })
                        FilterChip(selected = createMode == "routine", onClick = { createMode = "routine" }, label = { Text(ai.sol.next.i18n.SolLabels.show("定时自动"), fontSize = 12.sp, maxLines = 1, softWrap = false) })
                        FilterChip(selected = createMode == "task", onClick = { createMode = "task" }, label = { Text(ai.sol.next.i18n.SolLabels.show("虚拟屏任务"), fontSize = 12.sp, maxLines = 1, softWrap = false) })
                    }
                    OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text(ai.sol.next.i18n.SolLabels.show("名称（如：小红书AI赛道长期养号）")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = prompt, onValueChange = { prompt = it; err = null }, label = { Text(ai.sol.next.i18n.SolLabels.show("目标或执行指令")) }, minLines = 2, modifier = Modifier.fillMaxWidth())
                    if (createMode == "goal" || createMode == "routine") {
                        Text(ai.sol.next.i18n.SolLabels.show("执行频率"), style = SolType.Micro.copy(fontSize = 11.5.sp), color = palette.ink3)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(0 to "每日定点", 120 to "每2小时", 360 to "每6小时").forEach { (iv, lb) ->
                                FilterChip(selected = intervalMinutes == iv, onClick = { intervalMinutes = iv }, label = { Text(lb, fontSize = 11.5.sp, maxLines = 1, softWrap = false) })
                            }
                        }
                        if (intervalMinutes == 0) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = hourStr,
                                    onValueChange = { hourStr = it.filter { c -> c.isDigit() }.take(2) },
                                    label = { Text(ai.sol.next.i18n.SolLabels.show("时 (0-23)")) },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedTextField(
                                    value = minStr,
                                    onValueChange = { minStr = it.filter { c -> c.isDigit() }.take(2) },
                                    label = { Text(ai.sol.next.i18n.SolLabels.show("分 (0-59)")) },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                        if (createMode == "goal") {
                            Text(ai.sol.next.i18n.SolLabels.show("持续周期（滚动压缩记忆 · 跨年稳跑）"), style = SolType.Micro.copy(fontSize = 11.5.sp), color = palette.ink3)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(0 to "永久不间断", 30 to "30天", 365 to "1年", 1095 to "3年").forEach { (d, lb) ->
                                    FilterChip(selected = targetDays == d, onClick = { targetDays = d }, label = { Text(lb, fontSize = 11.5.sp, maxLines = 1, softWrap = false) })
                                }
                            }
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected = runNow, onClick = { runNow = true }, label = { Text(ai.sol.next.i18n.SolLabels.show("立即执行"), maxLines = 1, softWrap = false) })
                            FilterChip(selected = !runNow, onClick = { runNow = false }, label = { Text(ai.sol.next.i18n.SolLabels.show("加入待执行队列"), maxLines = 1, softWrap = false) })
                        }
                    }
                    if (!err.isNullOrBlank()) {
                        Text(err.orEmpty(), style = SolType.Micro.copy(fontSize = 12.sp), color = palette.red)
                    }
                }
            },
            dismissButton = { TextButton(onClick = { createOpen = false }) { Text(ai.sol.next.i18n.SolLabels.show("取消")) } },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (prompt.isBlank()) {
                            err = "请输入要执行的目标或指令"
                            return@TextButton
                        }
                        if (createMode == "goal" || createMode == "routine") {
                            val h = hourStr.toIntOrNull()?.coerceIn(0, 23) ?: 9
                            val m = minStr.toIntOrNull()?.coerceIn(0, 59) ?: 0
                            val rej = onCreateGoalRoutine(
                                title.ifBlank { prompt.take(18) },
                                prompt.trim(),
                                h,
                                m,
                                intervalMinutes,
                                if (createMode == "goal") targetDays else 0,
                                createMode == "goal",
                            )
                            if (rej != null) {
                                err = rej
                            } else {
                                createOpen = false
                            }
                        } else {
                            onCreateTask(title.ifBlank { prompt.take(18) }, prompt.trim(), runNow)
                            createOpen = false
                        }
                    },
                ) {
                    Text(
                        when {
                            createMode == "goal" -> "开启长期 Goal"
                            createMode == "routine" -> "保存定时"
                            runNow -> "立即执行"
                            else -> "加入队列"
                        },
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            },
        )
    }
}

// ---------------------------------------------------------------------------
// 4. Apps & Extensions (`扩展与工具箱`)
// ---------------------------------------------------------------------------
@Composable
fun SolOrbitExtensionsScreen(
    isDark: Boolean,
    notificationReadoutEnabled: Boolean,
    virtualScreenActive: Boolean = false,
    autoAnswerActive: Boolean = false,
    braveSearchReady: Boolean = true,
    archivedReportCount: Int = 0,
    onBack: () -> Unit,
    onOpenVirtualScreen: () -> Unit,
    onOpenPhoneCall: () -> Unit,
    onToggleNotificationReadout: () -> Unit,
    onQuickWebSearch: () -> Unit = {},
    onOpenScreenRecognize: () -> Unit,
    onOpenFileArchive: () -> Unit,
    onOpenFrontierHub: () -> Unit,
    onOpenConnectors: () -> Unit,
    onOpenOpenMedia: () -> Unit = {},
    onOpenOpenMap: () -> Unit = {},
    onOpenOfficeWps: () -> Unit = {},
    onOpenCarDriving: () -> Unit = {},
    onOpenBluetoothHeadset: () -> Unit = {},
    onOpenBatteryHealth: () -> Unit = {},
    onOpenEssentialApps: () -> Unit = {},
    onOpenThemeStudio: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val palette = rememberOrbitPalette(isDark)
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .testTag("sol-orbit-extensions"),
    ) {
        OrbitSubPageTopBar(palette = palette, title = "扩展与工具", onBack = onBack)
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            OrbitExtensionCard(palette, OrbitIconKind.PLAY, "Hi-Res 音乐与影音中心", "Rust 64-bit DSP 调音、32-bit Float 高解析、本机扫描与公开音视频播放", "打开", onOpenOpenMedia)
            OrbitExtensionCard(palette, OrbitIconKind.SEARCH, "Sol 离线优先地图导航", "纯原生 Compose Canvas 瓦片引擎、156 内置地标、100 MB 离线缓存与语音导航", "导航", onOpenOpenMap)
            OrbitExtensionCard(palette, OrbitIconKind.FILE, "文档办公", "原生 DAG 公式表格、矢量图表、演示文稿与 PDF/DOCX，本地编辑并一键导出", "办公", onOpenOfficeWps)
            OrbitExtensionCard(palette, OrbitIconKind.MIC, "多协议车机投屏与车载驾驶舱", "支持 Android Auto、有线双 Type-C 副屏直投、全车系浏览器无线投屏与多协议联动", "车载", onOpenCarDriving)
            OrbitExtensionCard(palette, OrbitIconKind.SPEAKER, "蓝牙耳机中心", "实时 LDAC/LHDC/aptX 编码监测、电量续航预测、均衡器与左右耳响铃查找", "耳机", onOpenBluetoothHeadset)
            OrbitExtensionCard(palette, OrbitIconKind.BRAIN, "电池健康与充放电诊断", "卡尔曼滤波等效内阻、实时充放电功率/温度曲线、80% 延寿提醒与高温保护", "电池", onOpenBatteryHealth)
            OrbitExtensionCard(palette, OrbitIconKind.PHONE_CALL, "拨号盘与系统工具", "实体拨号盘、科学计算器、世界时钟秒表、月历、录音机、手电指南针与轻浏览器", "进入", onOpenEssentialApps)
            OrbitExtensionCard(palette, OrbitIconKind.GEM, "美学与光学主题工坊", "12 套 Sol 原创 OKLCH 光学主题 × 4 种质感，支持 APCA 对比度校准与护眼色温", "换肤", onOpenThemeStudio)
            OrbitExtensionCard(palette, OrbitIconKind.SEARCH, "实时联网搜索", if (braveSearchReady) "已内置加密检索通道 · 对话与任务遇到实时资讯自动联网核验" else "配置后即可实时检索全网最新资讯与行情", if (braveSearchReady) "立即搜" else "查看", onQuickWebSearch)
            OrbitExtensionCard(palette, OrbitIconKind.VIRTUAL_PHONE, "后台独立虚拟屏", if (virtualScreenActive) "虚拟屏实时运行中 · 已开启主屏输入法隔离" else "在独立副屏运行手机任务，主屏正常对话且绝不弹收输入法", if (virtualScreenActive) "运行中" else "打开", onOpenVirtualScreen)
            OrbitExtensionCard(palette, OrbitIconKind.PHONE_CALL, "AI 智能接打电话", if (autoAnswerActive) "来电自动代接已开启 · 云端高精识别 + 系统自然播报" else "支持来电自动代接、场景人设、实时暗语传话、DTMF 按键与通话纪要", if (autoAnswerActive) "代接中" else "进入", onOpenPhoneCall)
            OrbitExtensionCard(palette, OrbitIconKind.SPEAKER, "通知语音朗读", "自然音色朗读微信/短信/重要通知，支持仅耳机车载蓝牙并自动隐藏验证码", if (notificationReadoutEnabled) "已开启" else "开启", onToggleNotificationReadout)
            OrbitExtensionCard(palette, OrbitIconKind.LAYERS, "前沿中心（蜂群 · 深研 · MCP）", "多智能体协同、深度网页研究、MCP 与技能录制复用", "打开", onOpenFrontierHub)
            OrbitExtensionCard(palette, OrbitIconKind.TOOLS, "飞书 / 微信连接器", "一键将研究报告推送至飞书群或微信，支持可信指令触发", "配置", onOpenConnectors)
            OrbitExtensionCard(palette, OrbitIconKind.GRID_LIBRARY, "报告与文档库", "已永久归档 $archivedReportCount 份报告 · 支持全文搜索、AI 改写与多格式导出", "打开", onOpenFileArchive)
            OrbitExtensionCard(palette, OrbitIconKind.PHOTO, "当前屏幕智能识别与摘要", "一键捕获屏幕内容、本地 OCR 脱敏解析并生成结构化要点", "识屏", onOpenScreenRecognize)
        }
    }
}

@Composable
private fun OrbitExtensionCard(
    palette: OrbitPalette,
    icon: OrbitIconKind,
    title: String,
    subtitle: String,
    action: String,
    onClick: () -> Unit,
) {
    val isLiveState = action in setOf("运行中", "代接中", "已开启")
    val hairlineColor = palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f)
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        color = palette.surface,
        border = BorderStroke(0.5.dp, if (isLiveState) palette.green.copy(alpha = 0.28f) else hairlineColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(if (isLiveState) palette.greenSoft else palette.blueContainer.copy(alpha = 0.78f)),
                contentAlignment = Alignment.Center,
            ) {
                OrbitIcon(icon, if (isLiveState) palette.green else palette.onBlueContainer, 19.dp)
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = title,
                    style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = SolType.Micro.copy(fontSize = 13.sp, lineHeight = 18.5.sp),
                    color = palette.ink3,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = action,
                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                color = if (isLiveState) palette.green else palette.ink2,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    .clip(SolShapes.Pill)
                    .background(
                        if (isLiveState) palette.greenSoft
                        else palette.ink.copy(alpha = if (palette.isDark) 0.08f else 0.05f),
                    )
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 5. System Permissions & Wireless Debugging (`权限与无线调试`)
// ---------------------------------------------------------------------------
@Composable
fun SolOrbitPermissionsScreen(
    isDark: Boolean,
    app: SolNextApp,
    osConnected: Boolean,
    permissionRefreshTick: Int,
    onBack: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onRequestCallPermissions: () -> Unit,
    onStartWirelessPairing: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = rememberOrbitPalette(isDark)
    if (SolPermissionBootstrap.permissionsOnDemand()) {
        SolFeaturePermissionsScreen(
            palette, app, osConnected, permissionRefreshTick, onBack,
            onRequestMicPermission, onRequestCallPermissions, onStartWirelessPairing, modifier,
        )
        return
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val bgConnected by app.bgHelper.connected.collectAsState()
    val wirelessState by app.wirelessAdb.state.collectAsState()
    var localTick by remember { mutableStateOf(0) }
    var oneTapBusy by remember { mutableStateOf(false) }
    var oneTapCascade by remember { mutableStateOf(false) }
    var visitedIds by remember { mutableStateOf(emptySet<String>()) }
    var feedback by remember { mutableStateOf("") }

    val audit = remember(permissionRefreshTick, osConnected, localTick) { SolPermissionBootstrap.audit(app) }
    val sysAudit = remember(permissionRefreshTick, osConnected, bgConnected, localTick) {
        SolPermissionBootstrap.systemManagementAudit(app)
    }
    val micOk = audit.allRuntimeGranted
    val callOk = remember(permissionRefreshTick, localTick) { SolPermissionBootstrap.missingCallPermissions(app).isEmpty() }

    fun advanceCascade() {
        val latest = SolPermissionBootstrap.systemManagementAudit(context)
        val nextId = SolPermissionBootstrap.nextOneTapCascadeStep(latest.missingItems.map { it.id }, visitedIds)
        if (nextId != null) {
            visitedIds = visitedIds + nextId
            val title = latest.items.firstOrNull { it.id == nextId }?.title ?: nextId
            feedback = "正在一键引导：$title（开启后返回自动跳转下一项）"
            SolPermissionBootstrap.launchSpecialPermission(context, nextId)
        } else {
            oneTapCascade = false
            feedback = if (latest.allGranted) {
                "✓ 全部系统管理权限已满血就绪"
            } else {
                "本轮一键引导结束（已就绪 ${latest.grantedCount}/${latest.totalCount} 项）"
            }
        }
    }

    androidx.compose.runtime.DisposableEffect(lifecycleOwner, oneTapCascade, visitedIds) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, ev ->
            if (ev == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                localTick++
                if (oneTapCascade) advanceCascade()
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    fun triggerOneTapSystemSetup() {
        if (oneTapBusy) return
        oneTapBusy = true
        visitedIds = emptySet()
        scope.launch {
            try {
                var online = app.bgHelper.connected.value
                if (!online && wirelessState.paired) {
                    feedback = "正在连接无线调试助手以 1 秒批量授权…"
                    kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                        app.wirelessAdb.connectAndLaunchHelper(silent = true)
                    }
                    online = app.bgHelper.connected.value
                }
                if (online) {
                    feedback = withContext(Dispatchers.IO) {
                        SolRomAdapter.applyShellPermissionFixes(context) { cmd ->
                            app.bgHelper.runShellCommand(cmd)
                        }
                    }
                    localTick++
                    if (!SolPermissionBootstrap.hasDeviceAdminEnabled(context)) {
                        visitedIds = setOf("device_admin")
                        SolPermissionBootstrap.launchSpecialPermission(context, "device_admin")
                    }
                    return@launch
                }
                oneTapCascade = true
                if (!micOk) {
                    feedback = "第 1 步：请允许语音权限，返回后自动串联其余系统管理权限"
                    onRequestMicPermission()
                } else {
                    advanceCascade()
                }
            } finally {
                oneTapBusy = false
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .testTag("sol-orbit-permissions"),
    ) {
        OrbitSubPageTopBar(palette = palette, title = "系统管理权限与无线调试", onBack = onBack)
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = palette.blue.copy(alpha = if (palette.isDark) 0.16f else 0.08f),
                border = BorderStroke(1.dp, palette.blue.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth().testTag("orbit-permissions-onetap-card"),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "⚡ 一键配置全部系统管理权限（${sysAudit.grantedCount}/${sysAudit.totalCount}）",
                            style = SolType.BodyStrong,
                            color = palette.ink,
                            modifier = Modifier.weight(1f),
                        )
                        if (oneTapCascade) {
                            TextButton(onClick = { oneTapCascade = false; feedback = "" }) {
                                Text("停止引导", color = palette.blue, fontSize = 12.sp)
                            }
                        }
                    }
                    Text(
                        text = if (bgConnected || wirelessState.paired) {
                            "无线调试助手就绪：一键自动授予全部运行时权限、WRITE_SECURE_SETTINGS、全盘文件(/sdcard)、修改系统设置、使用感知、勿扰管理、悬浮窗与无障碍。"
                        } else {
                            "点击一次自动串联跳转每项缺失权限（允许后返回自动进入下一项），彻底告别反复翻找系统菜单。"
                        },
                        style = SolType.Micro,
                        color = palette.ink2,
                    )
                    if (sysAudit.hasWriteSecureSettings) {
                        Text(
                            text = "✓ 已获得 WRITE_SECURE_SETTINGS（免 ADB 极速零动画与系统自愈已解锁）",
                            style = SolType.Micro,
                            color = palette.green,
                        )
                    }
                    if (feedback.isNotBlank()) {
                        Text(text = feedback, style = SolType.Micro, color = palette.blue)
                    }
                    Button(
                        onClick = ::triggerOneTapSystemSetup,
                        enabled = !oneTapBusy,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.blue,
                            contentColor = palette.onBlue,
                        ),
                        modifier = Modifier.fillMaxWidth().testTag("orbit-permissions-onetap-btn"),
                    ) {
                        Text(
                            text = when {
                                oneTapBusy -> "正在一键配置全部权限…"
                                sysAudit.allGranted && micOk && callOk -> "✓ 全部权限已就绪（点此复查）"
                                bgConnected || wirelessState.paired -> "⚡ 一键 1 秒批量授权全部底层权限"
                                else -> "⚡ 一键串联配置全部系统管理权限"
                            },
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }

            OrbitPermRow(palette, "无线调试（独立后台副屏 & 1秒批量授权）", if (bgConnected) "已连接 · 满血后台独立虚拟屏与 uid=2000 底层通道已就绪" else "配对后解锁独立后台虚拟屏 + 一键 1 秒自动配置全部权限", bgConnected, "去配对", onStartWirelessPairing)
            Text(
                text = ai.sol.next.bg.WirelessPairingGuide.Message.OFF_WIFI_NOTE.text(ai.sol.next.i18n.LocalSolLanguage.current.code),
                style = SolType.Caption.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                color = palette.ink2,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp).testTag("wireless-off-wifi-note"),
            )
            OrbitPermRow(palette, "麦克风与核心通知", "用于超感实时语音对话、语音指令与播报", micOk, "去开启", onRequestMicPermission)
            OrbitPermRow(palette, "通话与通讯录权限", "用于 AI 语音智能拨号、来电代接与联系人检索", callOk, "去开启", onRequestCallPermissions)
            for (item in sysAudit.items) {
                OrbitPermRow(
                    palette = palette,
                    title = item.title,
                    subtitle = item.desc,
                    granted = item.granted,
                    action = item.actionLabel,
                ) {
                    if (item.id == "notice") {
                        app.notificationReader.openNotificationAccessSettings()
                    } else {
                        SolPermissionBootstrap.launchSpecialPermission(context, item.id)
                    }
                }
            }
        }
    }
}

@Composable
internal fun OrbitPermRow(
    palette: OrbitPalette,
    title: String,
    subtitle: String,
    granted: Boolean,
    action: String,
    onClick: () -> Unit,
) {
    val hairlineColor = palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f)
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        color = palette.surface,
        border = BorderStroke(0.5.dp, if (granted) palette.green.copy(alpha = 0.30f) else hairlineColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(
                        if (granted) palette.greenSoft
                        else palette.ink.copy(alpha = if (palette.isDark) 0.08f else 0.05f),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (granted) {
                    OrbitIcon(OrbitIconKind.CHECK, palette.green, 17.dp)
                } else {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(palette.ink3.copy(alpha = 0.65f)),
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = title,
                    style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = SolType.Micro.copy(fontSize = 13.sp, lineHeight = 18.5.sp),
                    color = palette.ink3,
                    maxLines = if (SolPermissionBootstrap.permissionsOnDemand()) 5 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = if (granted && !SolPermissionBootstrap.permissionsOnDemand()) "已开启" else action,
                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                color = if (granted) palette.green else palette.onBlueContainer,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    .clip(SolShapes.Pill)
                    .background(if (granted) palette.greenSoft else palette.blueContainer.copy(alpha = 0.85f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 6. Complete Material 3 AI Phone Call Suite (`AI 智能电话 · 拨打 / 代接 / 纪要`)
// ---------------------------------------------------------------------------
@Composable
fun SolOrbitAiCallScreen(
    isDark: Boolean,
    app: SolNextApp,
    callState: SolCallRuntimeState,
    onBack: () -> Unit,
    onOpenCallHistory: () -> Unit,
    onRequestCallPermissions: () -> Unit,
    onStartWirelessPairing: () -> Unit,
    modifier: Modifier = Modifier,
    startOnAnswer: Boolean = false,
) {
    val palette = rememberOrbitPalette(isDark)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val audioMgr = remember { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    val callHistory by app.calls.history.state.collectAsState()

    var activeSection by remember(startOnAnswer) { mutableStateOf(if (startOnAnswer) "answer" else "dial") } // "dial" | "answer" | "history"
    var numberInput by remember { mutableStateOf("") }
    var briefInput by remember { mutableStateOf("") }
    var questionsInput by remember { mutableStateOf("") }
    var constraintsInput by remember { mutableStateOf("") }
    var advancedBriefOpen by remember { mutableStateOf(false) }
    var selectedSimId by remember(callState.sims, callState.config.defaultOutgoingSimId) {
        mutableStateOf(
            callState.config.defaultOutgoingSimId
                ?: callState.sims.firstOrNull { it.isDefault }?.id
                ?: callState.sims.firstOrNull()?.id,
        )
    }
    var customWhisper by remember { mutableStateOf("") }
    var dtmfOpen by remember { mutableStateOf(false) }
    var showDialpad by remember { mutableStateOf(false) }
    var micMuted by remember { mutableStateOf(false) }
    var feedbackMsg by remember { mutableStateOf<String?>(null) }

    // Incoming auto-answer editable settings state synced with persisted SolCallSettings
    var greetingDraft by remember(callState.config.greeting) { mutableStateOf(callState.config.greeting) }
    var systemPromptDraft by remember(callState.config.systemPrompt) { mutableStateOf(callState.config.systemPrompt) }
    var allowedNumbersInput by remember(callState.config.allowedIncomingNumbers) {
        mutableStateOf(callState.config.allowedIncomingNumbers.joinToString(", "))
    }
    var vipBypassInput by remember(callState.config.bypassIncomingNumbers) {
        mutableStateOf(callState.config.bypassIncomingNumbers.joinToString(", "))
    }
    var historySearch by remember { mutableStateOf("") }
    var expandedRecordId by remember { mutableStateOf<String?>(null) }

    val inCall = callState.phase != CallPhase.IDLE
    val cfg = callState.config
    val pipelineReady = callState.phonePermissionsGranted &&
        callState.helperConnected &&
        callState.telecomReady &&
        callState.audioProbe.ready

    LaunchedEffect(Unit) {
        app.calls.refreshReadiness(probeShellAudio = false)
        app.calls.history.load()
    }
    LaunchedEffect(inCall, callState.aiActive) {
        if (inCall) {
            activeSection = "dial"
            if (!callState.aiActive) {
                micMuted = runCatching { audioMgr?.isMicrophoneMute == true }.getOrDefault(false)
            }
        } else {
            dtmfOpen = false
            if (micMuted) {
                micMuted = false
                runCatching { audioMgr?.isMicrophoneMute = false }
            }
        }
    }

    var elapsedSec by remember(callState.activeCallId, callState.activeStartedAtMs, inCall) {
        mutableLongStateOf(0L)
    }
    LaunchedEffect(callState.activeCallId, callState.activeStartedAtMs, inCall) {
        if (!inCall) {
            elapsedSec = 0L
            return@LaunchedEffect
        }
        val base = if (callState.activeStartedAtMs > 0L) callState.activeStartedAtMs else System.currentTimeMillis()
        while (true) {
            elapsedSec = ((System.currentTimeMillis() - base) / 1000L).coerceAtLeast(0L)
            delay(1000L)
        }
    }
    val formattedTimer = remember(elapsedSec) {
        String.format(Locale.US, "%02d:%02d:%02d", elapsedSec / 3600, (elapsedSec % 3600) / 60, elapsedSec % 60)
    }

    // Query only the phone row selected by the user, using the temporary URI access from Android.
    val pickContactLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != android.app.Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val phoneUri = result.data?.data ?: return@rememberLauncherForActivityResult
        runCatching {
            val phone = context.contentResolver.query(
                phoneUri,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.trim() else null
            }
            if (!phone.isNullOrBlank()) {
                numberInput = phone
                feedbackMsg = "已填入所选号码"
            } else {
                feedbackMsg = "该联系人暂无电话号码"
            }
        }.onFailure {
            feedbackMsg = "无法读取所选号码，请直接输入号码"
        }
    }

    val outboundPresets = remember {
        listOf(
            Triple("餐厅/挂号预约", "帮我预约今晚 19:00 四人靠窗座位，若满座可接受 19:30。", "是否需要预付定金？包厢或大厅是否有低消？"),
            Triple("快递改址/催件", "询问当前快递派送进度，请对方把包裹直接放在家门口或驿站并告知取件方式。", "预计几点送达？放哪里最安全？"),
            Triple("客服咨询/退换", "向客服说明订单问题，查询最新处理进度并确认退款或补发时间。", "工单号是多少？最晚几个工作日到账？"),
            Triple("通知亲友/改期", "代我向对方礼貌说明临时有事需要顺延约会时间，询问对方更方便的时间段。", "改到明天下午还是周末更方便？"),
        )
    }

    val incomingPresets = remember {
        listOf(
            Triple(
                "外卖/快递放门口",
                "您好，机主现在不方便接听，如果是外卖或快递，麻烦直接放在家门口或楼下驿站，谢谢！",
                "你是礼貌高效的快递外卖代收助理。确认是外卖或快递后，请对方放门口/前台/驿站，记录取件码或摆放位置后礼貌道谢结束通话；绝不透露个人隐私和验证码。",
            ),
            Triple(
                "推销/骚扰礼貌拒接",
                "您好，请问有什么事？机主目前在忙，我来帮您转达。",
                "你是来电防骚扰筛选秘书。先询问来电事由；若识别为推销、贷款、办卡、房产中介、培训促销等营销来电，礼貌坚定地表示不需要并迅速礼貌挂断；若为熟人或正事则记录要点转告机主。",
            ),
            Triple(
                "开会/忙碌留言转告",
                "您好，机主正在开会暂时不便接听，我是他的智能助手，请问有什么事需要我记录转告？",
                "你是专业私人秘书。礼貌记录对方姓名、事由、紧急程度及期望回电时间，承诺会第一时间转达机主，不擅自做财务或日程承诺。",
            ),
            Triple(
                "全能智能秘书",
                SolCallPolicy.DEFAULT_GREETING,
                "你是机主的专属智能电话助理，自然友好、条理清晰。根据来电意图分类处理：重要事务详细记录要点，外卖快递告知放门口，骚扰推销礼貌婉拒，绝不泄露验证码或密码。",
            ),
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .testTag("sol-orbit-ai-call"),
    ) {
        OrbitSubPageTopBar(
            palette = palette,
            title = if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) "AI 接打电话" else "AI 智能电话",
            onBack = onBack,
            trailing = {
                TextButton(onClick = onOpenCallHistory) { Text(ai.sol.next.i18n.SolLabels.show("导出记录")) }
            },
        )

        // 3-tab segmented switcher: Dial & Live Cockpit | Auto-Answer Policy | Call History & Summaries
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(
                "dial" to if (inCall) "通话中" else "拨打与操控",
                "answer" to if (cfg.autoAnswer && cfg.enabled) "代接已开" else "来电代接",
                "history" to "记录 (${callHistory.size})",
            ).forEach { (id, label) ->
                FilterChip(
                    selected = activeSection == id,
                    onClick = { activeSection = id },
                    label = {
                        Text(
                            text = label,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            fontSize = 12.5.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("ai-call-tab-$id"),
                )
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Real-time Anti-Fraud Alert Banner (always visible at top when triggered)
            if (!callState.scamAlert.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = palette.redSoft,
                    border = BorderStroke(1.dp, palette.red),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = callState.scamAlert.orEmpty(),
                            style = SolType.BodyStrong.copy(fontSize = 13.5.sp, lineHeight = 19.sp),
                            color = palette.red,
                        )
                        if (inCall) {
                            Button(
                                onClick = { feedbackMsg = app.calls.hangup() },
                                shape = SolShapes.Pill,
                                colors = ButtonDefaults.buttonColors(containerColor = OrbitBrandColors.EndRed),
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(ai.sol.next.i18n.SolLabels.show("立即挂断拦截诈骗"), color = Color(0xFFFFFFFF)) }
                        }
                    }
                }
            }

            when (activeSection) {
                "dial" -> {
                    // Engine + Carrier Audio Readiness Banner
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = if (pipelineReady) palette.greenSoft else palette.blueContainer.copy(alpha = 0.55f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                SolOrbitLogoMark(size = 30.dp)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = callState.voiceEngineLabel.ifBlank { "内置超感语音引擎 · 端侧神经语音识别 + Hi-Res 播报" },
                                        style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                        color = palette.ink,
                                    )
                                    Text(
                                        text = if (pipelineReady) {
                                            "高清运营商音频通路已就绪 · 反诈护盾守护中 ✓"
                                        } else {
                                            callState.audioProbe.reason
                                        },
                                        style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                                        color = if (pipelineReady) palette.green else palette.ink2,
                                    )
                                }
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            feedbackMsg = app.calls.quickConnectShellAndPrepare()
                                        }
                                    },
                                    enabled = !callState.setupBusy,
                                    shape = SolShapes.Pill,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = if (callState.setupBusy) "检测中…" else "通路自检",
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                OutlinedButton(
                                    onClick = onRequestCallPermissions,
                                    shape = SolShapes.Pill,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = if (callState.phonePermissionsGranted) "权限 ✓" else "授权通话",
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                OutlinedButton(
                                    onClick = onStartWirelessPairing,
                                    shape = SolShapes.Pill,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = if (callState.helperConnected) "高清通道 ✓" else "配对音频",
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }

                    if (inCall) {
                        val localizedPhaseLabel = when (callState.phase) {
                            CallPhase.DIALING -> "拨号呼叫中…"
                            CallPhase.RINGING -> "来电振铃中…"
                            CallPhase.CONNECTING -> "正在接通音频通路…"
                            CallPhase.ACTIVE -> "通话进行中"
                            CallPhase.HOLDING -> "通话保持中"
                            CallPhase.DISCONNECTING -> "正在结束通话…"
                            else -> "通话准备中"
                        }
                        // Full In-Call Cockpit: Live Timer + Transcript + Live Whisper + DTMF + Mute/Speaker/Takeover/Hangup
                        Surface(
                            shape = RoundedCornerShape(22.dp),
                            color = palette.surface,
                            border = BorderStroke(1.2.dp, palette.blue),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = callState.activeContactName?.ifBlank { null } ?: callState.activeNumber ?: "通话进行中",
                                            style = SolType.Title.copy(fontSize = 19.sp, fontWeight = FontWeight.Medium),
                                            color = palette.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = if (callState.aiActive) "AI 实时全双工代答中" else localizedPhaseLabel,
                                            style = SolType.Micro.copy(fontSize = 12.5.sp),
                                            color = palette.blue,
                                        )
                                    }
                                    Text(
                                        text = formattedTimer,
                                        style = SolType.BodyStrong.copy(fontSize = 15.5.sp, fontFeatureSettings = "tnum"),
                                        color = palette.onBlueContainer,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier
                                            .clip(SolShapes.Pill)
                                            .background(palette.blueContainer)
                                            .padding(horizontal = 12.dp, vertical = 5.dp),
                                    )
                                }

                                // Live Transcript Bubbles
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = palette.bg,
                                    border = BorderStroke(0.75.dp, palette.border),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(ai.sol.next.i18n.SolLabels.show("实时双向转写"), style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = palette.ink3)
                                        if (callState.liveTranscript.isEmpty()) {
                                            Text(ai.sol.next.i18n.SolLabels.show("正在监听通话语音，接通后实时展示双方对话…"), style = SolType.Micro.copy(fontSize = 12.5.sp), color = palette.ink3)
                                        } else {
                                            callState.liveTranscript.takeLast(8).forEach { line ->
                                                val isAi = line.role.equals("ai", true) || line.role.equals("assistant", true)
                                                Text(
                                                    text = "${if (isAi) "Sol AI" else "对方"}：${line.text}",
                                                    style = SolType.Body.copy(fontSize = 13.5.sp, lineHeight = 19.sp),
                                                    color = if (isAi) palette.blue else palette.ink,
                                                )
                                            }
                                        }
                                    }
                                }

                                // Mid-Call Silent Live Whisper Steering (1-tap quick phrases + custom input)
                                if (callState.aiActive) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(ai.sol.next.i18n.SolLabels.show("实时暗语传话（不开口让 AI 立刻转达）"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = palette.ink2)
                                        Row(
                                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            listOf("请放门口即可", "我在开会稍后回电", "不需要谢谢请挂断", "请问具体时间地点").forEach { phrase ->
                                                FilterChip(
                                                    selected = false,
                                                    onClick = { feedbackMsg = app.calls.injectLiveWhisper(phrase) },
                                                    label = { Text(phrase, fontSize = 12.sp) },
                                                )
                                            }
                                        }
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                            OutlinedTextField(
                                                value = customWhisper,
                                                onValueChange = { customWhisper = it },
                                                placeholder = { Text(ai.sol.next.i18n.SolLabels.show("输入暗语让 AI 立刻说出…")) },
                                                singleLine = true,
                                                shape = RoundedCornerShape(14.dp),
                                                modifier = Modifier.weight(1f),
                                            )
                                            Button(
                                                onClick = {
                                                    if (customWhisper.isNotBlank()) {
                                                        feedbackMsg = app.calls.injectLiveWhisper(customWhisper)
                                                        customWhisper = ""
                                                    }
                                                },
                                                shape = SolShapes.Pill,
                                            ) { Text(ai.sol.next.i18n.SolLabels.show("传话")) }
                                        }
                                    }
                                }

                                // Secondary Controls: Mute (human call only) / Speaker / DTMF Keypad
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (callState.aiActive) {
                                        Surface(
                                            shape = SolShapes.Pill,
                                            color = palette.blueContainer.copy(alpha = 0.72f),
                                            border = BorderStroke(0.75.dp, palette.blue.copy(alpha = 0.35f)),
                                            modifier = Modifier
                                                .weight(1.15f)
                                                .testTag("ai-call-audio-takeover-pill"),
                                        ) {
                                            Text(
                                                text = ai.sol.next.i18n.SolLabels.show("AI 音频接管中"),
                                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                                color = palette.onBlueContainer,
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Ellipsis,
                                                textAlign = TextAlign.Center,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 9.dp),
                                            )
                                        }
                                    } else {
                                        OutlinedButton(
                                            onClick = {
                                                micMuted = !micMuted
                                                runCatching { audioMgr?.isMicrophoneMute = micMuted }
                                                feedbackMsg = if (micMuted) "已静音本机麦克风" else "已恢复麦克风"
                                            },
                                            shape = SolShapes.Pill,
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                            modifier = Modifier.weight(1f),
                                        ) { Text(if (micMuted) "已静音" else "静音", fontSize = 12.5.sp, maxLines = 1, softWrap = false) }
                                    }
                                    OutlinedButton(
                                        onClick = { app.calls.toggleSpeakerphone() },
                                        shape = SolShapes.Pill,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                        modifier = Modifier.weight(1f),
                                    ) { Text(if (callState.speakerOn) "免提中" else "免提", fontSize = 12.5.sp, maxLines = 1, softWrap = false) }
                                    OutlinedButton(
                                        onClick = { dtmfOpen = !dtmfOpen },
                                        shape = SolShapes.Pill,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                        modifier = Modifier.weight(1f),
                                    ) { Text(if (dtmfOpen) "收起按键" else "拨号盘", fontSize = 12.5.sp, maxLines = 1, softWrap = false) }
                                }

                                // Collapsible DTMF IVR Keypad
                                AnimatedVisibility(visible = dtmfOpen) {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("*", "0", "#")).forEach { row ->
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                row.forEach { d ->
                                                    OutlinedButton(
                                                        onClick = {
                                                            app.calls.sendManualDtmf(d)
                                                            feedbackMsg = "已发送按键音 $d"
                                                        },
                                                        shape = RoundedCornerShape(14.dp),
                                                        modifier = Modifier.weight(1f),
                                                    ) { Text(d, fontSize = 16.sp, fontWeight = FontWeight.Medium) }
                                                }
                                            }
                                        }
                                    }
                                }

                                // Primary Controls: Incoming Ringing (Human Answer / AI Answer / Reject) or Active (AI / Human Takeover + Hangup)
                                if (callState.phase == CallPhase.RINGING) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(
                                            onClick = { feedbackMsg = app.calls.answerIncomingCall() },
                                            shape = SolShapes.Pill,
                                            colors = ButtonDefaults.buttonColors(containerColor = palette.green, contentColor = Color.White),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                                            modifier = Modifier.weight(1f),
                                        ) { Text(ai.sol.next.i18n.SolLabels.show("接听"), maxLines = 1, softWrap = false) }
                                        Button(
                                            onClick = { feedbackMsg = app.calls.answerWithAi() },
                                            shape = SolShapes.Pill,
                                            colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                                            modifier = Modifier.weight(1f),
                                        ) { Text(ai.sol.next.i18n.SolLabels.show("AI 接听"), maxLines = 1, softWrap = false) }
                                        Button(
                                            onClick = { feedbackMsg = app.calls.hangup() },
                                            shape = SolShapes.Pill,
                                            colors = ButtonDefaults.buttonColors(containerColor = OrbitBrandColors.EndRed),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                                            modifier = Modifier.weight(1f),
                                        ) { Text(ai.sol.next.i18n.SolLabels.show("拒接"), color = Color(0xFFFFFFFF), maxLines = 1, softWrap = false) }
                                    }
                                } else {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (!callState.aiActive) {
                                            Button(
                                                onClick = { feedbackMsg = app.calls.attachAiToActiveCall() },
                                                shape = SolShapes.Pill,
                                                colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                                                modifier = Modifier.weight(1f),
                                            ) { Text(ai.sol.next.i18n.SolLabels.show("让 AI 接管"), maxLines = 1, softWrap = false) }
                                        } else {
                                            OutlinedButton(
                                                onClick = { feedbackMsg = app.calls.takeover() },
                                                shape = SolShapes.Pill,
                                                modifier = Modifier.weight(1f),
                                            ) { Text(ai.sol.next.i18n.SolLabels.show("本人接管"), maxLines = 1, softWrap = false) }
                                        }
                                        Button(
                                            onClick = { feedbackMsg = app.calls.hangup() },
                                            shape = SolShapes.Pill,
                                            colors = ButtonDefaults.buttonColors(containerColor = OrbitBrandColors.EndRed),
                                            modifier = Modifier.weight(1f),
                                        ) { Text(ai.sol.next.i18n.SolLabels.show("挂断"), color = Color(0xFFFFFFFF), maxLines = 1, softWrap = false) }
                                    }
                                }
                            }
                        }
                    } else {
                        // Outbound AI Call Scenario Presets
                        Text(ai.sol.next.i18n.SolLabels.show("常用 AI 代打场景（点击一键填入）"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium), color = palette.ink3)
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            outboundPresets.forEach { (title, goal, questions) ->
                                FilterChip(
                                    selected = briefInput == goal,
                                    onClick = {
                                        briefInput = goal
                                        questionsInput = questions
                                        advancedBriefOpen = true
                                    },
                                    label = { Text(title, fontSize = 12.5.sp) },
                                )
                            }
                        }

                        // Phone Number + Native Contact Picker
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = numberInput,
                                onValueChange = { numberInput = it; feedbackMsg = null },
                                label = { Text(ai.sol.next.i18n.SolLabels.show("电话号码或通讯录姓名")) },
                                placeholder = { Text(ai.sol.next.i18n.SolLabels.show("输入号码或姓名（如 10086 / 张三）")) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedButton(
                                onClick = {
                                    runCatching {
                                        pickContactLauncher.launch(Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI))
                                    }.onFailure { feedbackMsg = "无法打开系统通讯录，请直接输入号码" }
                                },
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.height(54.dp),
                            ) { Text(ai.sol.next.i18n.SolLabels.show("选联系人"), fontSize = 12.5.sp) }
                        }

                        // Built-In Tactile Dialpad Toggle Chip & Quick Direct Call Entry
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FilterChip(
                                selected = showDialpad,
                                onClick = { showDialpad = !showDialpad },
                                label = { Text(ai.sol.next.i18n.SolLabels.show("⌨️ 拨号键盘"), fontSize = 12.5.sp, maxLines = 1, softWrap = false) },
                            )
                            if (numberInput.isNotBlank() && !showDialpad) {
                                FilterChip(
                                    selected = false,
                                    onClick = {
                                        val clean = numberInput.trim()
                                        val telUri = android.net.Uri.parse("tel:${android.net.Uri.encode(clean, "+*")}")
                                        val hasCallPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                                            context,
                                            android.Manifest.permission.CALL_PHONE,
                                        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                                        val launchedDirect = if (hasCallPerm) {
                                            runCatching {
                                                context.startActivity(
                                                    Intent(Intent.ACTION_CALL, telUri).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) },
                                                )
                                                true
                                            }.getOrDefault(false)
                                        } else {
                                            false
                                        }
                                        feedbackMsg = if (launchedDirect) {
                                            "✓ 正在系统直拨 $clean"
                                        } else {
                                            runCatching {
                                                context.startActivity(
                                                    Intent(Intent.ACTION_DIAL, telUri).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) },
                                                )
                                                "✓ 已拉起系统拨号盘：$clean"
                                            }.getOrElse { "无法拉起系统拨号器" }
                                        }
                                    },
                                    label = { Text(ai.sol.next.i18n.SolLabels.show("📞 系统直拨"), fontSize = 12.5.sp, maxLines = 1, softWrap = false) },
                                )
                            }
                        }

                        AnimatedVisibility(visible = showDialpad) {
                            val dialHaptic = androidx.compose.ui.platform.LocalHapticFeedback.current
                            val dialRows = remember {
                                listOf(
                                    listOf("1" to " ", "2" to "ABC", "3" to "DEF"),
                                    listOf("4" to "GHI", "5" to "JKL", "6" to "MNO"),
                                    listOf("7" to "PQRS", "8" to "TUV", "9" to "WXYZ"),
                                    listOf("*" to "", "0" to "+", "#" to ""),
                                )
                            }
                            Surface(
                                shape = RoundedCornerShape(20.dp),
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
                                        Text(
                                            text = numberInput.ifBlank { "点击下方按键输入号码" },
                                            style = SolType.Title.copy(
                                                fontSize = if (numberInput.isBlank()) 14.sp else 21.sp,
                                                fontWeight = FontWeight.Bold,
                                                fontFeatureSettings = "tnum",
                                            ),
                                            color = if (numberInput.isBlank()) palette.ink3 else palette.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                            TextButton(
                                                onClick = {
                                                    if (numberInput.length < 24) {
                                                        numberInput += "+"
                                                        feedbackMsg = null
                                                    }
                                                },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                            ) { Text("+", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.blue) }
                                            if (numberInput.isNotEmpty()) {
                                                TextButton(
                                                    onClick = { numberInput = numberInput.dropLast(1); feedbackMsg = null },
                                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                                ) { Text("⌫", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.ink) }
                                                TextButton(
                                                    onClick = { numberInput = ""; feedbackMsg = null },
                                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                                ) { Text(ai.sol.next.i18n.SolLabels.show("清空"), fontSize = 12.sp, color = palette.ink3) }
                                            }
                                        }
                                    }

                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        dialRows.forEach { row ->
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                row.forEach { (digit, letters) ->
                                                    Surface(
                                                        onClick = {
                                                            if (numberInput.length < 24) {
                                                                dialHaptic.performHapticFeedback(
                                                                    androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove,
                                                                )
                                                                numberInput += digit
                                                                feedbackMsg = null
                                                            }
                                                        },
                                                        shape = RoundedCornerShape(14.dp),
                                                        color = palette.bg,
                                                        border = BorderStroke(0.75.dp, palette.border),
                                                        modifier = Modifier
                                                            .weight(1f)
                                                            .height(52.dp),
                                                    ) {
                                                        Column(
                                                            horizontalAlignment = Alignment.CenterHorizontally,
                                                            verticalArrangement = Arrangement.Center,
                                                        ) {
                                                            Text(
                                                                text = digit,
                                                                style = SolType.Title.copy(fontSize = 19.sp, fontWeight = FontWeight.SemiBold),
                                                                color = palette.ink,
                                                            )
                                                            if (letters.isNotEmpty()) {
                                                                Text(
                                                                    text = letters,
                                                                    style = SolType.Micro.copy(fontSize = 9.5.sp, letterSpacing = 0.8.sp),
                                                                    color = palette.ink3,
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Button(
                                            onClick = {
                                                val clean = numberInput.trim()
                                                if (clean.isEmpty()) {
                                                    feedbackMsg = "请先输入电话号码"
                                                    return@Button
                                                }
                                                val telUri = android.net.Uri.parse("tel:${android.net.Uri.encode(clean, "+*")}")
                                                val hasCallPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                                                    context,
                                                    android.Manifest.permission.CALL_PHONE,
                                                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                                                val launchedDirect = if (hasCallPerm) {
                                                    runCatching {
                                                        context.startActivity(
                                                            Intent(Intent.ACTION_CALL, telUri).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) },
                                                        )
                                                        true
                                                    }.getOrDefault(false)
                                                } else {
                                                    false
                                                }
                                                feedbackMsg = if (launchedDirect) {
                                                    "✓ 正在系统直拨 $clean"
                                                } else {
                                                    runCatching {
                                                        context.startActivity(
                                                            Intent(Intent.ACTION_DIAL, telUri).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) },
                                                        )
                                                        "✓ 已拉起系统拨号盘：$clean"
                                                    }.getOrElse { "无法拉起系统拨号器" }
                                                }
                                            },
                                            shape = SolShapes.Pill,
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = palette.green,
                                                contentColor = Color(0xFFFFFFFF),
                                            ),
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(46.dp),
                                        ) {
                                            Text(ai.sol.next.i18n.SolLabels.show("📞 系统直拨"), style = SolType.BodyStrong.copy(fontSize = 14.sp), maxLines = 1, softWrap = false)
                                        }
                                        Button(
                                            onClick = {
                                                val clean = numberInput.trim()
                                                if (clean.isEmpty()) {
                                                    feedbackMsg = "请先输入号码后再让 AI 代打"
                                                    return@Button
                                                }
                                                showDialpad = false
                                                scope.launch {
                                                    val qs = questionsInput.split('\n', '；', ';').map(String::trim).filter(String::isNotBlank)
                                                    val brief = briefInput.trim().takeIf { it.isNotEmpty() || qs.isNotEmpty() }?.let {
                                                        CallTaskBrief(
                                                            goal = it.ifBlank { "按要求完成本次通话沟通" },
                                                            questions = qs,
                                                            constraints = constraintsInput.trim(),
                                                        )
                                                    }
                                                    feedbackMsg = app.calls.dial(clean, taskBrief = brief, simId = selectedSimId)
                                                }
                                            },
                                            shape = SolShapes.Pill,
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = palette.blue,
                                                contentColor = palette.onBlue,
                                            ),
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(46.dp),
                                        ) {
                                            Text(ai.sol.next.i18n.SolLabels.show("🤖 AI 代打"), style = SolType.BodyStrong.copy(fontSize = 14.sp), maxLines = 1, softWrap = false)
                                        }
                                    }
                                }
                            }
                        }

                        // Dual-SIM Selector (when device has 2+ SIM cards)
                        if (callState.sims.size > 1) {
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(ai.sol.next.i18n.SolLabels.show("拨出卡槽："), style = SolType.Micro.copy(fontSize = 12.sp), color = palette.ink3)
                                callState.sims.forEach { sim ->
                                    FilterChip(
                                        selected = selectedSimId == sim.id,
                                        onClick = {
                                            selectedSimId = sim.id
                                            app.calls.settings.setDefaultOutgoingSimId(sim.id)
                                        },
                                        label = { Text(sim.label, fontSize = 12.sp) },
                                    )
                                }
                            }
                        }

                        OutlinedTextField(
                            value = briefInput,
                            onValueChange = { briefInput = it },
                            label = { Text(ai.sol.next.i18n.SolLabels.show("交代 AI 要沟通的核心目标")) },
                            placeholder = { Text(ai.sol.next.i18n.SolLabels.show("例如：帮我预约今晚 7 点四人靠窗座位")) },
                            minLines = 2,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        TextButton(
                            onClick = { advancedBriefOpen = !advancedBriefOpen },
                            modifier = Modifier.align(Alignment.Start),
                        ) {
                            Text(if (advancedBriefOpen) "收起必问事项与约束 ▴" else "+ 补充必问事项 / 底线约束 ▾", fontSize = 13.sp)
                        }
                        AnimatedVisibility(visible = advancedBriefOpen) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                OutlinedTextField(
                                    value = questionsInput,
                                    onValueChange = { questionsInput = it },
                                    label = { Text(ai.sol.next.i18n.SolLabels.show("必问事项（选填，换行或分号分隔）")) },
                                    placeholder = { Text(ai.sol.next.i18n.SolLabels.show("例如：有没有停车位；是否需要定金")) },
                                    minLines = 2,
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                OutlinedTextField(
                                    value = constraintsInput,
                                    onValueChange = { constraintsInput = it },
                                    label = { Text(ai.sol.next.i18n.SolLabels.show("底线与隐私约束（选填）")) },
                                    placeholder = { Text(ai.sol.next.i18n.SolLabels.show("例如：预算不超过 500 元；绝不透露身份证号")) },
                                    singleLine = true,
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        Button(
                            onClick = {
                                if (numberInput.isBlank()) {
                                    feedbackMsg = "请先输入号码或选择联系人"
                                    return@Button
                                }
                                scope.launch {
                                    val qs = questionsInput.split('\n', '；', ';').map(String::trim).filter(String::isNotBlank)
                                    val brief = briefInput.trim().takeIf { it.isNotEmpty() || qs.isNotEmpty() }?.let {
                                        CallTaskBrief(
                                            goal = it.ifBlank { "按要求完成本次通话沟通" },
                                            questions = qs,
                                            constraints = constraintsInput.trim(),
                                        )
                                    }
                                    feedbackMsg = app.calls.dial(numberInput.trim(), taskBrief = brief, simId = selectedSimId)
                                }
                            },
                            shape = SolShapes.Pill,
                            colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                            modifier = Modifier.fillMaxWidth().height(50.dp),
                        ) {
                            Text(ai.sol.next.i18n.SolLabels.show("AI 智能语音拨打电话"), style = SolType.BodyStrong.copy(fontSize = 15.sp))
                        }
                    }
                }

                "answer" -> {
                    // Complete Incoming Auto-Answer Studio
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = palette.surface,
                        border = BorderStroke(0.75.dp, palette.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(ai.sol.next.i18n.SolLabels.show("来电智能代接总控"), style = SolType.BodyStrong.copy(fontSize = 15.sp), color = palette.ink)
                            OrbitSwitchRow(palette, "启用 AI 电话服务", "允许 Sol Next 接管来电与拨号", cfg.enabled) {
                                app.calls.settings.setEnabled(it)
                                app.calls.refreshReadiness(probeShellAudio = false)
                            }
                            OrbitSwitchRow(palette, "来电自动代接", "响铃达到设定秒数后自动由 AI 接听并沟通记录", cfg.autoAnswer) {
                                if (it && !cfg.enabled) app.calls.settings.setEnabled(true)
                                app.calls.settings.setAutoAnswer(it)
                                app.calls.refreshReadiness(probeShellAudio = false)
                            }
                            OrbitSwitchRow(palette, "锁屏后台待机守护", "保持常驻服务确保息屏来电也能毫秒级接起", cfg.backgroundStandbyEnabled) {
                                app.calls.settings.setBackgroundStandbyEnabled(it)
                                app.calls.refreshReadiness(probeShellAudio = false)
                            }
                            OrbitSwitchRow(palette, "通话后自动生成 AI 纪要", "挂断后自动提炼来电目的、关键结论与待办", cfg.summaryEnabled) {
                                app.calls.settings.setSummaryEnabled(it)
                            }
                            if (cfg.autoAnswer && cfg.enabled) {
                                val paused = cfg.autoAnswerPausedUntilMs != null && cfg.autoAnswerPausedUntilMs > System.currentTimeMillis()
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (paused) {
                                        Button(
                                            onClick = { feedbackMsg = app.calls.resumeAutoAnswer() },
                                            shape = SolShapes.Pill,
                                            modifier = Modifier.weight(1f),
                                        ) { Text(ai.sol.next.i18n.SolLabels.show("当前已暂停 · 立即恢复代接"), fontSize = 12.5.sp) }
                                    } else {
                                        OutlinedButton(
                                            onClick = { feedbackMsg = app.calls.pauseAutoAnswer(30) },
                                            shape = SolShapes.Pill,
                                            modifier = Modifier.weight(1f),
                                        ) { Text(ai.sol.next.i18n.SolLabels.show("暂停 30 分钟"), fontSize = 12.5.sp) }
                                        OutlinedButton(
                                            onClick = { feedbackMsg = app.calls.pauseAutoAnswer(120) },
                                            shape = SolShapes.Pill,
                                            modifier = Modifier.weight(1f),
                                        ) { Text(ai.sol.next.i18n.SolLabels.show("暂停 2 小时"), fontSize = 12.5.sp) }
                                    }
                                }
                            }
                        }
                    }

                    // Incoming Screening Persona Presets
                    Text(ai.sol.next.i18n.SolLabels.show("一键套用来电代接场景人设"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium), color = palette.ink3)
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        incomingPresets.forEach { (title, greet, sysPrompt) ->
                            FilterChip(
                                selected = greetingDraft == greet,
                                onClick = {
                                    greetingDraft = greet
                                    systemPromptDraft = sysPrompt
                                    app.calls.settings.setGreeting(greet)
                                    app.calls.settings.setSystemPrompt(sysPrompt)
                                    feedbackMsg = "✓ 已套用「$title」代接话术与策略"
                                },
                                label = { Text(title, fontSize = 12.5.sp) },
                            )
                        }
                    }

                    // Incoming Scope, Ring Delay, Max Call Duration
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = palette.surface,
                        border = BorderStroke(0.75.dp, palette.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(ai.sol.next.i18n.SolLabels.show("接听策略与时长控制"), style = SolType.BodyStrong.copy(fontSize = 14.5.sp), color = palette.ink)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(
                                    selected = cfg.allowAllIncoming,
                                    onClick = { app.calls.settings.setAllowAllIncoming(true) },
                                    label = { Text(ai.sol.next.i18n.SolLabels.show("代接全部来电"), maxLines = 1, softWrap = false, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()) },
                                    modifier = Modifier.weight(1f),
                                )
                                FilterChip(
                                    selected = !cfg.allowAllIncoming,
                                    onClick = { app.calls.settings.setAllowAllIncoming(false) },
                                    label = { Text(ai.sol.next.i18n.SolLabels.show("仅限白名单号码"), maxLines = 1, softWrap = false, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            AnimatedVisibility(visible = !cfg.allowAllIncoming) {
                                OutlinedTextField(
                                    value = allowedNumbersInput,
                                    onValueChange = { allowedNumbersInput = it },
                                    label = { Text(ai.sol.next.i18n.SolLabels.show("白名单来电号码（逗号分隔，仅代接这些号码）")) },
                                    placeholder = { Text(ai.sol.next.i18n.SolLabels.show("例如：10086, 95533, 13800138000")) },
                                    singleLine = true,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            Text("响铃几秒后自动接起（当前 ${cfg.autoAnswerDelaySeconds} 秒）", style = SolType.Micro.copy(fontSize = 12.sp), color = palette.ink3)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(3, 5, 8, 12).forEach { sec ->
                                    FilterChip(
                                        selected = cfg.autoAnswerDelaySeconds == sec,
                                        onClick = { app.calls.settings.setAutoAnswerDelaySeconds(sec) },
                                        label = { Text("${sec}秒", fontSize = 12.sp, maxLines = 1, softWrap = false, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                            Text("单通最大时长（当前 ${cfg.maxCallSeconds / 60} 分钟）", style = SolType.Micro.copy(fontSize = 12.sp), color = palette.ink3)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(120 to "2分钟", 300 to "5分钟", 600 to "10分钟").forEach { (secs, lbl) ->
                                    FilterChip(
                                        selected = cfg.maxCallSeconds == secs,
                                        onClick = { app.calls.settings.setMaxCallSeconds(secs) },
                                        label = { Text(lbl, fontSize = 12.sp, maxLines = 1, softWrap = false, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }

                    // Editable Greeting, Persona Rules & VIP Bypass Numbers
                    OutlinedTextField(
                        value = greetingDraft,
                        onValueChange = { greetingDraft = it },
                        label = { Text(ai.sol.next.i18n.SolLabels.show("接通开场白")) },
                        minLines = 2,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = systemPromptDraft,
                        onValueChange = { systemPromptDraft = it },
                        label = { Text(ai.sol.next.i18n.SolLabels.show("AI 代接性格与应对规则")) },
                        placeholder = { Text(ai.sol.next.i18n.SolLabels.show("例如：推销直接礼貌拒接；快递请放门口并记住取件码")) },
                        minLines = 3,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = vipBypassInput,
                        onValueChange = { vipBypassInput = it },
                        label = { Text(ai.sol.next.i18n.SolLabels.show("重要联系人直通号码（逗号分隔，不触发自动代接）")) },
                        placeholder = { Text(ai.sol.next.i18n.SolLabels.show("例如：13800138000, 13900139000")) },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = {
                            app.calls.settings.setGreeting(greetingDraft)
                            app.calls.settings.setSystemPrompt(systemPromptDraft)
                            val allowedSet = allowedNumbersInput.split(',', '，', ';', '；', '\n')
                                .map(String::trim)
                                .filter(String::isNotBlank)
                                .toSet()
                            app.calls.settings.setAllowedNumbers(allowedSet)
                            val vipSet = vipBypassInput.split(',', '，', ';', '；', '\n')
                                .map(String::trim)
                                .filter(String::isNotBlank)
                                .toSet()
                            app.calls.settings.setBypassNumbers(vipSet)
                            feedbackMsg = "✓ 已保存来电代接话术、策略与名单规则"
                        },
                        shape = SolShapes.Pill,
                        colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = palette.onBlue),
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) { Text(ai.sol.next.i18n.SolLabels.show("保存代接策略"), style = SolType.BodyStrong.copy(fontSize = 14.5.sp)) }
                }

                "history" -> {
                    // Persisted Encrypted Call History & AI Summary Viewer
                    OutlinedTextField(
                        value = historySearch,
                        onValueChange = { historySearch = it },
                        placeholder = { Text(ai.sol.next.i18n.SolLabels.show("搜索号码、通话纪要或对话内容…")) },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    val filteredRecords = remember(callHistory, historySearch) {
                        val q = historySearch.trim().lowercase()
                        if (q.isEmpty()) callHistory
                        else callHistory.filter { rec ->
                            (rec.number.orEmpty().lowercase().contains(q)) ||
                                rec.result.lowercase().contains(q) ||
                                (rec.summary?.conclusion.orEmpty().lowercase().contains(q)) ||
                                rec.transcript.any { it.text.lowercase().contains(q) }
                        }
                    }
                    if (filteredRecords.isEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = palette.surface,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = if (historySearch.isNotBlank()) "未找到匹配的通话记录。"
                                else "暂无 AI 通话记录。开启「来电代接」或使用 AI 拨打电话后，这里会自动沉淀加密转写与结构化摘要。",
                                style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 21.sp),
                                color = palette.ink3,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    } else {
                        val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
                        filteredRecords.forEach { rec ->
                            val isExpanded = expandedRecordId == rec.id
                            val durSec = ((rec.endedAtMs - rec.startedAtMs) / 1000L).coerceAtLeast(0L)
                            Surface(
                                onClick = { expandedRecordId = if (isExpanded) null else rec.id },
                                shape = RoundedCornerShape(20.dp),
                                color = palette.surface,
                                border = BorderStroke(0.75.dp, palette.border),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Text(
                                                text = if (rec.direction == CallDirection.INCOMING) "来电代接" else "AI 拨出",
                                                style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                                color = if (rec.direction == CallDirection.INCOMING) palette.green else palette.blue,
                                                modifier = Modifier
                                                    .clip(SolShapes.Pill)
                                                    .background(if (rec.direction == CallDirection.INCOMING) palette.greenSoft else palette.blueContainer)
                                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                                            )
                                            Text(
                                                text = rec.number?.ifBlank { null } ?: "未知号码",
                                                style = SolType.BodyStrong.copy(fontSize = 15.sp),
                                                color = palette.ink,
                                            )
                                        }
                                        Text(
                                            text = "${fmt.format(Date(rec.startedAtMs))} · ${durSec}s",
                                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontFeatureSettings = "tnum"),
                                            color = palette.ink3,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    }

                                    val summary = rec.summary
                                    if (summary != null) {
                                        if (!summary.purpose.isNullOrBlank()) {
                                            Text("目的：${summary.purpose}", style = SolType.Body.copy(fontSize = 13.5.sp), color = palette.ink)
                                        }
                                        if (!summary.conclusion.isNullOrBlank()) {
                                            Text("结论：${summary.conclusion}", style = SolType.BodyStrong.copy(fontSize = 13.5.sp), color = palette.blue)
                                        }
                                        summary.highlights.take(3).forEach { h ->
                                            Text("• $h", style = SolType.Micro.copy(fontSize = 12.5.sp), color = palette.ink2)
                                        }
                                        if (summary.actions.isNotEmpty()) {
                                            Text("建议跟进：${summary.actions.joinToString("；")}", style = SolType.Micro.copy(fontSize = 12.sp), color = palette.green)
                                        }
                                    } else {
                                        Text(
                                            text = rec.result.ifBlank { "通话已结束（${rec.transcript.size} 条转写）" },
                                            style = SolType.Micro.copy(fontSize = 12.5.sp),
                                            color = palette.ink2,
                                        )
                                    }

                                    AnimatedVisibility(visible = isExpanded) {
                                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            HorizontalDivider(color = palette.hairline)
                                            if (rec.transcript.isEmpty()) {
                                                Text(ai.sol.next.i18n.SolLabels.show("该通话无语音转写记录"), style = SolType.Micro.copy(fontSize = 12.sp), color = palette.ink3)
                                            } else {
                                                rec.transcript.take(24).forEach { line ->
                                                    val isAi = line.role.equals("ai", true) || line.role.equals("assistant", true)
                                                    Text(
                                                        text = "${if (isAi) "Sol AI" else "对方"}：${line.text}",
                                                        style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                                                        color = if (isAi) palette.blue else palette.ink,
                                                    )
                                                }
                                            }
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                OutlinedButton(
                                                    onClick = {
                                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                                        val clipText = buildString {
                                                            appendLine("号码：${rec.number ?: "未知"}")
                                                            summary?.purpose?.let { appendLine("目的：$it") }
                                                            summary?.conclusion?.let { appendLine("结论：$it") }
                                                            if (rec.transcript.isNotEmpty()) {
                                                                appendLine("转写：")
                                                                rec.transcript.forEach { appendLine("${if (it.role == "assistant") "AI" else "对方"}：${it.text}") }
                                                            }
                                                        }
                                                        cm?.setPrimaryClip(ClipData.newPlainText("sol_call_summary", clipText))
                                                        feedbackMsg = "✓ 已复制通话纪要与转写"
                                                    },
                                                    shape = SolShapes.Pill,
                                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                                                    modifier = Modifier.weight(1f),
                                                ) { Text(ai.sol.next.i18n.SolLabels.show("复制"), fontSize = 12.sp, maxLines = 1, softWrap = false) }
                                                if (!rec.number.isNullOrBlank()) {
                                                    OutlinedButton(
                                                        onClick = {
                                                            numberInput = rec.number
                                                            activeSection = "dial"
                                                            feedbackMsg = "已填入号码 ${rec.number}"
                                                        },
                                                        shape = SolShapes.Pill,
                                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                                                        modifier = Modifier.weight(1f),
                                                    ) { Text(ai.sol.next.i18n.SolLabels.show("回拨"), fontSize = 12.sp, maxLines = 1, softWrap = false) }
                                                }
                                                if (rec.transcript.isNotEmpty() && rec.summaryStatus != SummaryStatus.PENDING) {
                                                    OutlinedButton(
                                                        onClick = {
                                                            scope.launch { feedbackMsg = app.calls.retrySummary(rec.id) }
                                                        },
                                                        shape = SolShapes.Pill,
                                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                                                        modifier = Modifier.weight(1f),
                                                    ) { Text(ai.sol.next.i18n.SolLabels.show("摘要"), fontSize = 12.sp, maxLines = 1, softWrap = false) }
                                                }
                                                OutlinedButton(
                                                    onClick = {
                                                        scope.launch {
                                                            app.calls.history.delete(rec.id)
                                                            feedbackMsg = "已删除该条通话记录"
                                                            runCatching {
                                                                android.widget.Toast.makeText(context, ai.sol.next.i18n.SolLabels.show("已删除该条通话记录"), android.widget.Toast.LENGTH_SHORT).show()
                                                            }
                                                        }
                                                    },
                                                    shape = SolShapes.Pill,
                                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                                                    modifier = Modifier.weight(0.95f),
                                                ) { Text(ai.sol.next.i18n.SolLabels.show("删除"), fontSize = 12.sp, color = palette.red, maxLines = 1, softWrap = false) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (!feedbackMsg.isNullOrBlank()) {
                Surface(shape = RoundedCornerShape(14.dp), color = palette.blueContainer.copy(alpha = 0.55f), modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = feedbackMsg.orEmpty(),
                        style = SolType.Micro.copy(fontSize = 12.5.sp),
                        color = palette.onBlueContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}
