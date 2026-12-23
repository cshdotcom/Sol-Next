/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.v8

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.core.frontier.SolCodeSandboxEngine
import ai.sol.next.core.frontier.SolGenMiniAppEngine
import ai.sol.next.core.frontier.SolPromptEvolutionEngine
import ai.sol.next.core.plugins.SolMcpA2aClient
import ai.sol.next.core.rsi.SolTeachRepeatEngine
import ai.sol.next.os.SolAppFunctionBridge
import ai.sol.next.personal.SolReportExporter
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * Sol Next v9.1.0 — **前沿智核 · Singularity OS Command Center**.
 *
 * Modularized into 6 small independent `@Composable` tab functions so every Dalvik method stays tiny,
 * fast to compose, and 100% immune to R8 register-pressure bytecode verification bugs.
 */
@Composable
fun SolFrontierHubSheet(
    visible: Boolean,
    app: SolNextApp,
    onDismiss: () -> Unit,
    onRunPrompt: (String) -> Unit,
    onOpenTaskScreen: () -> Unit = {},
) {
    if (!visible) return

    var activeTab by remember { mutableIntStateOf(0) }
    var busyMessage by remember { mutableStateOf("") }
    // Hoisted above tab switches so generated HTML5 mini-apps are never lost when changing tabs!
    var generatedMiniApps by remember { mutableStateOf<List<SolGenMiniAppEngine.MiniAppSpec>>(emptyList()) }
    val toast: (String) -> Unit = remember(app) {
        { msg -> runCatching { Toast.makeText(app, msg, Toast.LENGTH_SHORT).show() } }
    }
    val copyText: (String, String, String) -> Unit = remember(app) {
        { label, text, msg ->
            val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText(label, text))
            toast(msg)
        }
    }

    DawnBottomSheet(visible = true, onDismiss = onDismiss) {
        FrontierHubHeader(onDismiss = onDismiss)
        FrontierHubTabStrip(activeTab = activeTab, onSelectTab = { activeTab = it })

        if (busyMessage.isNotBlank()) {
            Text(
                text = busyMessage,
                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                color = DawnTokens.Blue,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(DawnTokens.BlueSoft)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }

        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 475.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (activeTab) {
                0 -> FrontierSuperComputeTab(
                    app = app,
                    onDismiss = onDismiss,
                    onRunPrompt = onRunPrompt,
                    onOpenTaskScreen = onOpenTaskScreen,
                    onBusy = { busyMessage = it },
                    onToast = toast,
                    onCopy = copyText,
                )
                1 -> FrontierSkillsTab(
                    app = app,
                    onDismiss = onDismiss,
                    onRunPrompt = onRunPrompt,
                    onToast = toast,
                )
                2 -> FrontierMiniAppsTab(
                    app = app,
                    generatedMiniApps = generatedMiniApps,
                    onMiniAppGenerated = { spec -> generatedMiniApps = listOf(spec) + generatedMiniApps },
                    onBusy = { busyMessage = it },
                    onToast = toast,
                )
                3 -> FrontierMcpA2aTab(
                    app = app,
                    onBusy = { busyMessage = it },
                    onToast = toast,
                    onCopy = copyText,
                )
                4 -> FrontierMemoryGraphTab(
                    app = app,
                    onToast = toast,
                )
                else -> FrontierWorldModelTab(
                    app = app,
                    onToast = toast,
                )
            }
        }
    }
}

@Composable
private fun FrontierHubHeader(onDismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(DawnTokens.BlueSoft),
            contentAlignment = Alignment.Center,
        ) {
            DawnGlyph(DawnGlyphKind.SPARK, DawnTokens.Blue, 19.dp)
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                ai.sol.next.i18n.SolLabels.show("前沿智核 · Singularity OS"),
                style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
                color = DawnTokens.Ink,
            )
            Text(
                ai.sol.next.i18n.SolLabels.show("蜂群 · 深度研究 · 树搜索 · 小应用 · MCP/A2A · 世界模型"),
                style = SolType.Micro.copy(fontSize = 11.5.sp),
                color = DawnTokens.Ink3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            Modifier
                .heightIn(min = 44.dp)
                .clip(SolShapes.Pill)
                .background(Color(0xFFEFF2F7))
                .dawnPressable(onClick = onDismiss, pressedScale = 0.93f)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(ai.sol.next.i18n.SolLabels.show("收起"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium), color = DawnTokens.Ink2)
        }
    }
}

@Composable
private fun FrontierHubTabStrip(activeTab: Int, onSelectTab: (Int) -> Unit) {
    val tabs = remember {
        listOf(
            0 to "⚡ 超算引擎",
            1 to "🛠️ 技能工坊",
            2 to "🎨 小应用·算力",
            3 to "🔌 MCP·A2A",
            4 to "🧠 记忆·图谱",
            5 to "🔮 世界模型",
        )
    }
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        tabs.forEach { (idx, label) ->
            val selected = activeTab == idx
            Box(
                Modifier
                    .clip(SolShapes.Pill)
                    .background(if (selected) DawnTokens.Blue else Color(0xFFEEF2F8))
                    .dawnPressable(onClick = { onSelectTab(idx) }, pressedScale = 0.94f)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    text = label,
                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                    color = if (selected) Color.White else DawnTokens.Ink2,
                )
            }
        }
    }
}

@Composable
private fun FrontierSuperComputeTab(
    app: SolNextApp,
    onDismiss: () -> Unit,
    onRunPrompt: (String) -> Unit,
    onOpenTaskScreen: () -> Unit,
    onBusy: (String) -> Unit,
    onToast: (String) -> Unit,
    onCopy: (String, String, String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val fullAutopilot by app.settings.fullAutopilotMode.collectAsState()
    var labTopicInput by remember { mutableStateOf("") }
    var evolvedPreview by remember { mutableStateOf("") }

    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(if (fullAutopilot) Color(0xFFECF9F1) else DawnTokens.PearlOpaque)
            .border(1.dp, if (fullAutopilot) DawnTokens.Green else DawnTokens.Silver, RoundedCornerShape(18.dp))
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                ai.sol.next.i18n.SolLabels.show("🚀 全自动极客狂飙模式"),
                style = SolType.BodyStrong.copy(fontSize = 14.sp),
                color = if (fullAutopilot) DawnTokens.Green else DawnTokens.Ink,
            )
            Text(
                if (fullAutopilot) "已开启 · 跳过确认弹窗，全速无打断自主闭环执行" else "关闭状态 · 开启后解锁零弹窗全速自动执行",
                style = SolType.Micro.copy(fontSize = 11.sp),
                color = DawnTokens.Ink2,
            )
        }
        Switch(
            checked = fullAutopilot,
            onCheckedChange = {
                app.settings.setFullAutopilotMode(it)
                onToast(if (it) "🚀 已开启全自动极客狂飙模式" else "已关闭极客狂飙模式")
            },
            colors = SwitchDefaults.colors(checkedTrackColor = DawnTokens.Green, checkedThumbColor = Color.White),
        )
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(DawnTokens.PearlOpaque)
            .border(0.85.dp, DawnTokens.Silver, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(ai.sol.next.i18n.SolLabels.show("前沿多核超算启动台"), style = SolType.BodyStrong.copy(fontSize = 14.5.sp), color = DawnTokens.Ink)
        Text(
            ai.sol.next.i18n.SolLabels.show("输入任意研究命题、商业决策或复杂难题，一键调度蜂群辩论、全网深研、树搜索或 AlphaEvolve 进化："),
            style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 17.sp),
            color = DawnTokens.Ink3,
        )
        DawnTextField(
            value = labTopicInput,
            onValueChange = { labTopicInput = it },
            label = "输入主题（如：2026旗舰手机深度对比 / 欧洲10天路线）",
            singleLine = false,
            maxLines = 3,
        )

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SuperEngineButton(
                title = "🐝 4-Agent 蜂群辩论",
                subtitle = "架构·研判·极客·仲裁",
                bg = DawnTokens.BlueSoft,
                fg = DawnTokens.Blue,
                modifier = Modifier.weight(1f),
            ) {
                val q = labTopicInput.trim()
                if (q.isEmpty()) onToast(ai.sol.next.i18n.SolLabels.show("请先输入主题"))
                else {
                    onDismiss()
                    onOpenTaskScreen()
                    app.session.runFrontierLabTask("swarm", q)
                }
            }
            SuperEngineButton(
                title = "🌐 全网深度研究",
                subtitle = "多跳检索 · 带引用研报",
                bg = DawnTokens.GreenSoft,
                fg = DawnTokens.Green,
                modifier = Modifier.weight(1f),
            ) {
                val q = labTopicInput.trim()
                if (q.isEmpty()) onToast(ai.sol.next.i18n.SolLabels.show("请先输入研究主题"))
                else {
                    onDismiss()
                    onOpenTaskScreen()
                    app.session.runFrontierLabTask("deep_research", q)
                }
            }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SuperEngineButton(
                title = "🌳 树搜索 PRM 求解",
                subtitle = "Best-of-3 + 过程验证",
                bg = DawnTokens.GoldSoft,
                fg = DawnTokens.Amber,
                modifier = Modifier.weight(1f),
            ) {
                val q = labTopicInput.trim()
                if (q.isEmpty()) onToast(ai.sol.next.i18n.SolLabels.show("请先输入难题"))
                else {
                    onDismiss()
                    onOpenTaskScreen()
                    app.session.runFrontierLabTask("tree_search", q)
                }
            }
            SuperEngineButton(
                title = "🧬 AlphaEvolve 进化",
                subtitle = "模糊想法 -> 精准指令",
                bg = Color(0xFFF3EEFF),
                fg = Color(0xFF6B4CE6),
                modifier = Modifier.weight(1f),
            ) {
                val q = labTopicInput.trim()
                if (q.isEmpty()) onToast(ai.sol.next.i18n.SolLabels.show("请先输入简短想法"))
                else {
                    scope.launch {
                        onBusy("🧬 AlphaEvolve 正在进化你的任务指令…")
                        val res = SolPromptEvolutionEngine.evolveGoal(app.mesh, q)
                        onBusy("")
                        evolvedPreview = res.evolved
                    }
                }
            }
        }

        if (evolvedPreview.isNotBlank()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFFF4F7FF))
                    .border(0.8.dp, Color(0xFFC4D8F8), RoundedCornerShape(14.dp))
                    .padding(11.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(ai.sol.next.i18n.SolLabels.show("🧬 进化后的高完成率指令"), style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Blue)
                Text(evolvedPreview, style = SolType.Body.copy(fontSize = 13.sp, lineHeight = 19.sp), color = DawnTokens.Ink)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(
                        Modifier
                            .clip(SolShapes.Pill)
                            .background(DawnTokens.Blue)
                            .dawnPressable(
                                onClick = {
                                    val cmd = evolvedPreview
                                    evolvedPreview = ""
                                    onDismiss()
                                    onRunPrompt(cmd)
                                },
                                pressedScale = 0.94f,
                            )
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("立即交给 Sol 执行"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = Color.White)
                    }
                    Box(
                        Modifier
                            .clip(SolShapes.Pill)
                            .background(Color(0xFFEAEFF7))
                            .dawnPressable(onClick = { onCopy("evolved", evolvedPreview, "已复制进化指令") }, pressedScale = 0.94f)
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("复制"), style = SolType.Micro.copy(fontSize = 12.sp), color = DawnTokens.Ink2)
                    }
                }
            }
        }
    }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(
            "👁 实时看屏分析" to "请用视觉深度解析当前屏幕的所有信息、重点数据与可行操作建议",
            "📊 跨平台行情深研" to "请调用 web_deep_research 深度调研 2026 年最值得入手的 AI 手机与前沿模型对比并生成报告",
        ).forEach { (lbl, prompt) ->
            Box(
                Modifier
                    .weight(1f)
                    .clip(SolShapes.Pill)
                    .background(Color(0xFFEEF3FB))
                    .border(0.75.dp, Color(0xFFD2E0F8), SolShapes.Pill)
                    .dawnPressable(
                        onClick = {
                            onDismiss()
                            onRunPrompt(prompt)
                        },
                        pressedScale = 0.94f,
                    )
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(lbl, style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Blue, maxLines = 1)
            }
        }
    }
}

@Composable
private fun FrontierSkillsTab(
    app: SolNextApp,
    onDismiss: () -> Unit,
    onRunPrompt: (String) -> Unit,
    onToast: (String) -> Unit,
) {
    val macros by app.teachRepeat.macros.collectAsState()
    var runningMacroTarget by remember { mutableStateOf<SolTeachRepeatEngine.WorkflowMacro?>(null) }
    var createMacroDialogOpen by remember { mutableStateOf(false) }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("System-0 示范技能工坊 (${macros.size})", style = SolType.BodyStrong.copy(fontSize = 14.sp), color = DawnTokens.Ink)
            Text(ai.sol.next.i18n.SolLabels.show("支持 {{变量槽}} 自由填参，也可在报告页一键「存为技能」"), style = SolType.Micro.copy(fontSize = 11.5.sp), color = DawnTokens.Ink3)
        }
        Box(
            Modifier
                .clip(SolShapes.Pill)
                .background(DawnTokens.Blue)
                .dawnPressable(onClick = { createMacroDialogOpen = true }, pressedScale = 0.93f)
                .padding(horizontal = 12.dp, vertical = 7.dp),
        ) {
            Text(ai.sol.next.i18n.SolLabels.show("+ 新建技能"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = Color.White)
        }
    }

    macros.forEach { macro ->
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(DawnTokens.PearlOpaque)
                .border(0.85.dp, if (!macro.builtIn) Color(0xFFC4D8F8) else DawnTokens.Silver, RoundedCornerShape(16.dp))
                .padding(horizontal = 13.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    Modifier
                        .clip(SolShapes.Pill)
                        .background(if (macro.builtIn) Color(0xFFEEF3FB) else DawnTokens.GreenSoft)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = macro.category,
                        style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                        color = if (macro.builtIn) DawnTokens.Blue else DawnTokens.Green,
                    )
                }
                Text(
                    text = macro.title,
                    style = SolType.BodyStrong.copy(fontSize = 14.sp),
                    color = DawnTokens.Ink,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (macro.runCount > 0) {
                    Text("已跑 ${macro.runCount} 次", style = SolType.Micro.copy(fontSize = 10.5.sp, fontFeatureSettings = "tnum"), color = DawnTokens.Ink3)
                }
            }
            Text(macro.subtitle, style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp), color = DawnTokens.Ink2, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier
                        .clip(SolShapes.Pill)
                        .background(DawnTokens.BlueSoft)
                        .dawnPressable(
                            onClick = {
                                if (macro.slots.isEmpty()) {
                                    app.teachRepeat.recordRun(macro.id)
                                    onDismiss()
                                    onRunPrompt(SolTeachRepeatEngine.renderPrompt(macro))
                                } else {
                                    runningMacroTarget = macro
                                }
                            },
                            pressedScale = 0.94f,
                        )
                        .padding(horizontal = 13.dp, vertical = 7.dp),
                ) {
                    Text(
                        text = if (macro.slots.isEmpty()) "一键执行" else "填参执行 (${macro.slots.size}项)",
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = DawnTokens.Blue,
                    )
                }
                if (macro.slots.isNotEmpty()) {
                    Text(
                        text = macro.slots.joinToString(" · ") { "{{$it}}" },
                        style = SolType.Micro.copy(fontSize = 11.sp),
                        color = DawnTokens.Ink3,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (!macro.builtIn) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("删除"),
                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                        color = DawnTokens.Red,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .background(DawnTokens.RedSoft)
                            .dawnPressable(
                                onClick = {
                                    app.teachRepeat.deleteMacro(macro.id)
                                    onToast("已删除技能「${macro.title}」")
                                },
                                pressedScale = 0.93f,
                            )
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }
        }
    }

    runningMacroTarget?.let { macro ->
        val slotValues = remember(macro.id) {
            mutableStateMapOf<String, String>().apply {
                macro.slots.forEach { s -> put(s, macro.defaultValues[s].orEmpty()) }
            }
        }
        DawnDialog(
            title = macro.title,
            subtitle = "填写参数后一键启动 · 无步数限制彻底执行",
            onDismiss = { runningMacroTarget = null },
            confirmText = ai.sol.next.i18n.SolLabels.show("立即执行"),
            onConfirm = {
                val prompt = SolTeachRepeatEngine.renderPrompt(macro, slotValues.toMap())
                app.teachRepeat.recordRun(macro.id)
                runningMacroTarget = null
                onDismiss()
                onRunPrompt(prompt)
            },
        ) {
            macro.slots.forEach { slot ->
                DawnTextField(
                    value = slotValues[slot].orEmpty(),
                    onValueChange = { slotValues[slot] = it },
                    label = slot,
                    imeAction = ImeAction.Next,
                )
            }
        }
    }

    if (createMacroDialogOpen) {
        var title by remember { mutableStateOf("") }
        var prompt by remember { mutableStateOf("") }
        var category by remember { mutableStateOf("自建技能") }
        DawnDialog(
            title = "新建 Teach & Repeat 技能",
            subtitle = "可用 {{变量名}} 创建填参槽位，例如：在淘宝和京东比价 {{商品名称}}",
            onDismiss = { createMacroDialogOpen = false },
            confirmText = ai.sol.next.i18n.SolLabels.show("保存技能"),
            confirmEnabled = prompt.isNotBlank(),
            onConfirm = {
                app.teachRepeat.saveMacro(title = title, promptTemplate = prompt, category = category)
                createMacroDialogOpen = false
                onToast(ai.sol.next.i18n.SolLabels.show("✓ 已保存到技能工坊"))
            },
        ) {
            DawnTextField(value = title, onValueChange = { title = it }, label = "技能名称")
            DawnTextField(value = category, onValueChange = { category = it }, label = "分类标签")
            DawnTextField(value = prompt, onValueChange = { prompt = it }, label = "指令模板（支持 {{槽位}}）", singleLine = false, maxLines = 4)
        }
    }
}

@Composable
private fun FrontierMiniAppsTab(
    app: SolNextApp,
    generatedMiniApps: List<SolGenMiniAppEngine.MiniAppSpec>,
    onMiniAppGenerated: (SolGenMiniAppEngine.MiniAppSpec) -> Unit,
    onBusy: (String) -> Unit,
    onToast: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var miniAppIdea by remember { mutableStateOf("") }
    var sandboxExpr by remember { mutableStateOf("(199.5 * 3 + 89.2 - 50) * 0.88") }
    var sandboxOutput by remember { mutableStateOf("") }

    fun exportAndOpen(spec: SolGenMiniAppEngine.MiniAppSpec) {
        val fname = "SolApp_${spec.id}.html"
        val saveRes = SolReportExporter.exportToDownloads(app, fname, "text/html", spec.html)
        onToast(saveRes.message)
        SolReportExporter.shareAsFile(app, fname, "text/html", spec.html, spec.title)
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(DawnTokens.PearlOpaque)
            .border(0.85.dp, DawnTokens.Silver, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(ai.sol.next.i18n.SolLabels.show("🎨 AI 一句话生成专属交互小应用 (Artifacts)"), style = SolType.BodyStrong.copy(fontSize = 14.sp), color = DawnTokens.Ink)
        DawnTextField(value = miniAppIdea, onValueChange = { miniAppIdea = it }, label = "描述想要的小工具（如：减脂卡路里记录器 / 单词闪卡）")
        Box(
            Modifier
                .fillMaxWidth()
                .clip(SolShapes.Pill)
                .background(DawnTokens.Blue)
                .dawnPressable(
                    onClick = {
                        val idea = miniAppIdea.trim()
                        if (idea.isEmpty()) onToast(ai.sol.next.i18n.SolLabels.show("请先描述想要生成的小应用"))
                        else scope.launch {
                            onBusy("🎨 正在生成单文件交互 HTML5 小应用…")
                            val appSpec = SolGenMiniAppEngine.generateMiniApp(app.mesh, idea)
                            onMiniAppGenerated(appSpec)
                            miniAppIdea = ""
                            onBusy("")
                            exportAndOpen(appSpec)
                        }
                    },
                    pressedScale = 0.96f,
                )
                .padding(vertical = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(ai.sol.next.i18n.SolLabels.show("立即生成并打开交互小应用"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = Color.White)
        }

        val allApps = generatedMiniApps + SolGenMiniAppEngine.BUILT_IN_APPS
        allApps.forEach { spec ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(13.dp))
                    .background(Color(0xFFF6F8FC))
                    .padding(horizontal = 11.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("${spec.title} · ${spec.category}", style = SolType.BodyStrong.copy(fontSize = 13.sp), color = DawnTokens.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(spec.subtitle, style = SolType.Micro.copy(fontSize = 11.sp), color = DawnTokens.Ink3, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Box(
                    Modifier
                        .clip(SolShapes.Pill)
                        .background(DawnTokens.GreenSoft)
                        .dawnPressable(onClick = { exportAndOpen(spec) }, pressedScale = 0.94f)
                        .padding(horizontal = 11.dp, vertical = 6.dp),
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("打开/导出"), style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Green)
                }
            }
        }
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(DawnTokens.PearlOpaque)
            .border(0.85.dp, DawnTokens.Silver, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Text(ai.sol.next.i18n.SolLabels.show("💻 端侧 0ms 零幻觉精确算力沙盒"), style = SolType.BodyStrong.copy(fontSize = 14.sp), color = DawnTokens.Ink)
        Text(ai.sol.next.i18n.SolLabels.show("支持公式求值、多笔账单精确统计（总和/均值/中位数）与单位换算："), style = SolType.Micro.copy(fontSize = 11.sp), color = DawnTokens.Ink3)
        DawnTextField(value = sandboxExpr, onValueChange = { sandboxExpr = it }, label = "数学式或一组金额（如 199.5, 89.2, 420）")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                Modifier
                    .weight(1f)
                    .clip(SolShapes.Pill)
                    .background(DawnTokens.BlueSoft)
                    .dawnPressable(onClick = { sandboxOutput = SolCodeSandboxEngine.evalMath(sandboxExpr).summary }, pressedScale = 0.94f)
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(ai.sol.next.i18n.SolLabels.show("精确求值"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Blue)
            }
            Box(
                Modifier
                    .weight(1f)
                    .clip(SolShapes.Pill)
                    .background(DawnTokens.GreenSoft)
                    .dawnPressable(onClick = { sandboxOutput = SolCodeSandboxEngine.computeStats(sandboxExpr).summary }, pressedScale = 0.94f)
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(ai.sol.next.i18n.SolLabels.show("账单统计汇总"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Green)
            }
        }
        if (sandboxOutput.isNotBlank()) {
            Text(
                text = sandboxOutput,
                style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 18.sp, fontFeatureSettings = "tnum"),
                color = DawnTokens.Ink,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFFF3F7FE))
                    .padding(10.dp),
            )
        }
    }
}

@Composable
private fun FrontierMcpA2aTab(
    app: SolNextApp,
    onBusy: (String) -> Unit,
    onToast: (String) -> Unit,
    onCopy: (String, String, String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val mcpA2aState by app.mcpA2aStore.state.collectAsState()
    val connectorCfg by app.connectorPlugins.config.collectAsState()
    var addMcpDialogOpen by remember { mutableStateOf(false) }
    var addA2aDialogOpen by remember { mutableStateOf(false) }
    var guidedServicesOpen by remember { mutableStateOf(false) }

    // 1-tap Guided Official Remote OAuth Services banner (Notion / Sentry / GitHub / Cloudflare / Linear / Figma)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(DawnTokens.BlueSoft)
            .border(0.85.dp, DawnTokens.Blue.copy(alpha = 0.25f), RoundedCornerShape(18.dp))
            .dawnPressable(onClick = { guidedServicesOpen = true }, pressedScale = 0.98f)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(ai.sol.next.i18n.SolLabels.show("内置官方远程授权服务"), style = SolType.BodyStrong.copy(fontSize = 14.5.sp), color = DawnTokens.Ink)
            Text(ai.sol.next.i18n.SolLabels.show("Notion · Sentry · GitHub · Cloudflare · Linear · Figma 官方 OAuth 2.1 一键接入"), style = SolType.Micro.copy(fontSize = 11.5.sp), color = DawnTokens.Ink3)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("notion", "sentry", "github", "cloudflare", "linear", "figma").forEach { brand ->
                    ai.sol.next.canvas.orbit.SolServiceBrandBadge(brandId = brand, size = 24.dp, isDark = false)
                }
            }
        }
        Text(ai.sol.next.i18n.SolLabels.show("引导接入 ›"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Blue)
    }

    if (guidedServicesOpen) {
        val guidedPal = ai.sol.next.canvas.orbit.rememberOrbitPalette(isDark = false)
        ai.sol.next.canvas.orbit.SolGuidedServicesSheet(
            palette = guidedPal,
            app = app,
            onDismiss = { guidedServicesOpen = false },
        )
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(DawnTokens.PearlOpaque)
            .border(0.85.dp, DawnTokens.Silver, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(ai.sol.next.i18n.SolLabels.show("MCP 外部工具服务器"), style = SolType.BodyStrong.copy(fontSize = 14.5.sp), color = DawnTokens.Ink)
                Text(ai.sol.next.i18n.SolLabels.show("Streamable HTTP JSON-RPC 2.0 · 自动发现并调用外部工具"), style = SolType.Micro.copy(fontSize = 11.sp), color = DawnTokens.Ink3)
            }
            Box(
                Modifier
                    .clip(SolShapes.Pill)
                    .background(DawnTokens.Blue)
                    .dawnPressable(onClick = { addMcpDialogOpen = true }, pressedScale = 0.94f)
                    .padding(horizontal = 11.dp, vertical = 6.dp),
            ) {
                Text(ai.sol.next.i18n.SolLabels.show("+ 接入 MCP"), style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = Color.White)
            }
        }
        if (mcpA2aState.mcpServers.isEmpty()) {
            Text(ai.sol.next.i18n.SolLabels.show("暂未挂载外部 MCP 服务器。添加后 Agent 自动拉取 tools/list 并直接调用。"), style = SolType.Micro.copy(fontSize = 12.sp), color = DawnTokens.Ink3)
        } else {
            mcpA2aState.mcpServers.forEach { srv ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFFF6F8FC))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(srv.name, style = SolType.BodyStrong.copy(fontSize = 13.5.sp), color = DawnTokens.Ink)
                            Text("${srv.discoveredTools.size} 个工具 · ${srv.endpointUrl}", style = SolType.Micro.copy(fontSize = 11.sp), color = DawnTokens.Ink3, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Switch(
                            checked = srv.enabled,
                            onCheckedChange = { app.mcpA2aStore.toggleMcpServer(srv.id, it) },
                            colors = SwitchDefaults.colors(checkedTrackColor = DawnTokens.Blue, checkedThumbColor = Color.White),
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            ai.sol.next.i18n.SolLabels.show("刷新工具"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                            color = DawnTokens.Blue,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .background(DawnTokens.BlueSoft)
                                .dawnPressable(
                                    onClick = {
                                        scope.launch {
                                            onBusy("正在刷新 MCP「${srv.name}」工具列表…")
                                            val (_, msg) = app.mcpA2aStore.refreshMcpServer(srv.id)
                                            onBusy("")
                                            onToast(msg)
                                        }
                                    },
                                    pressedScale = 0.94f,
                                )
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                        Text(
                            ai.sol.next.i18n.SolLabels.show("删除"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                            color = DawnTokens.Red,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .background(DawnTokens.RedSoft)
                                .dawnPressable(onClick = { app.mcpA2aStore.deleteMcpServer(srv.id) }, pressedScale = 0.94f)
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
                }
            }
        }
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(DawnTokens.PearlOpaque)
            .border(0.85.dp, DawnTokens.Silver, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(ai.sol.next.i18n.SolLabels.show("Google A2A v1.0 协作智能体"), style = SolType.BodyStrong.copy(fontSize = 14.5.sp), color = DawnTokens.Ink)
                Text(ai.sol.next.i18n.SolLabels.show("自动探测 /.well-known/agent-card.json 并跨智能体委派"), style = SolType.Micro.copy(fontSize = 11.sp), color = DawnTokens.Ink3)
            }
            Box(
                Modifier
                    .clip(SolShapes.Pill)
                    .background(DawnTokens.Green)
                    .dawnPressable(onClick = { addA2aDialogOpen = true }, pressedScale = 0.94f)
                    .padding(horizontal = 11.dp, vertical = 6.dp),
            ) {
                Text(ai.sol.next.i18n.SolLabels.show("+ 发现 A2A"), style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = Color.White)
            }
        }
        if (mcpA2aState.a2aPeers.isEmpty()) {
            Text(ai.sol.next.i18n.SolLabels.show("暂未发现外部 A2A 智能体。输入对方根地址即可自动读取 AgentCard。"), style = SolType.Micro.copy(fontSize = 12.sp), color = DawnTokens.Ink3)
        } else {
            mcpA2aState.a2aPeers.forEach { peer ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFFF6F8FC))
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(peer.name, style = SolType.BodyStrong.copy(fontSize = 13.5.sp), color = DawnTokens.Ink)
                        Text(peer.skills.take(4).joinToString(" · ").ifBlank { peer.baseUrl }, style = SolType.Micro.copy(fontSize = 11.sp), color = DawnTokens.Ink3, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    Switch(
                        checked = peer.enabled,
                        onCheckedChange = { app.mcpA2aStore.toggleA2aPeer(peer.id, it) },
                        colors = SwitchDefaults.colors(checkedTrackColor = DawnTokens.Green, checkedThumbColor = Color.White),
                    )
                    Text(
                        ai.sol.next.i18n.SolLabels.show("删"),
                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                        color = DawnTokens.Red,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(DawnTokens.RedSoft)
                            .dawnPressable(onClick = { app.mcpA2aStore.deleteA2aPeer(peer.id) }, pressedScale = 0.9f)
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                    )
                }
            }
        }

        Box(
            Modifier
                .fillMaxWidth()
                .clip(SolShapes.Pill)
                .background(DawnTokens.BlueSoft)
                .dawnPressable(
                    onClick = {
                        val cardJson = SolMcpA2aClient.buildSolNextAgentCardJson(
                            versionName = BuildConfig.VERSION_NAME,
                            deviceLabel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                            connectedMcpCount = mcpA2aState.mcpServers.count { it.enabled },
                            wechatReady = connectorCfg.wechatConnected,
                            feishuReady = connectorCfg.feishuConnected,
                        )
                        onCopy("sol_a2a_card", cardJson, "✓ 已复制本机 Google A2A v1.0 AgentCard JSON")
                    },
                    pressedScale = 0.96f,
                )
                .padding(vertical = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(ai.sol.next.i18n.SolLabels.show("复制本机 Sol Next A2A v1.0 AgentCard JSON"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Blue)
        }
    }

    if (addMcpDialogOpen) {
        var name by remember { mutableStateOf("") }
        var url by remember { mutableStateOf("") }
        var token by remember { mutableStateOf("") }
        DawnDialog(
            title = "接入外部 MCP 服务器",
            subtitle = "支持 Streamable HTTP JSON-RPC 2.0，自动同步工具列表",
            onDismiss = { addMcpDialogOpen = false },
            confirmText = ai.sol.next.i18n.SolLabels.show("连接并发现工具"),
            confirmEnabled = url.isNotBlank(),
            onConfirm = {
                addMcpDialogOpen = false
                scope.launch {
                    onBusy("正在连接 MCP 并拉取 tools/list…")
                    val (_, msg) = app.mcpA2aStore.addAndSyncMcpServer(name, url, token)
                    onBusy("")
                    onToast(msg)
                }
            },
        ) {
            DawnTextField(value = name, onValueChange = { name = it }, label = "服务器名称")
            DawnTextField(value = url, onValueChange = { url = it }, label = "MCP Endpoint URL（https://.../mcp）")
            DawnTextField(value = token, onValueChange = { token = it }, label = "Bearer Token（可选）", password = true)
        }
    }

    if (addA2aDialogOpen) {
        var baseUrl by remember { mutableStateOf("") }
        var token by remember { mutableStateOf("") }
        DawnDialog(
            title = "发现 Google A2A v1.0 智能体",
            subtitle = "自动读取对方 /.well-known/agent-card.json 并纳入协作网络",
            onDismiss = { addA2aDialogOpen = false },
            confirmText = ai.sol.next.i18n.SolLabels.show("探测并接入"),
            confirmEnabled = baseUrl.isNotBlank(),
            onConfirm = {
                addA2aDialogOpen = false
                scope.launch {
                    onBusy("正在探测 A2A AgentCard…")
                    val (_, msg) = app.mcpA2aStore.discoverAndAddA2aPeer(baseUrl, token)
                    onBusy("")
                    onToast(msg)
                }
            },
        ) {
            DawnTextField(value = baseUrl, onValueChange = { baseUrl = it }, label = "A2A Agent 根地址")
            DawnTextField(value = token, onValueChange = { token = it }, label = "Bearer Token（可选）", password = true)
        }
    }
}

@Composable
private fun FrontierMemoryGraphTab(
    app: SolNextApp,
    onToast: (String) -> Unit,
) {
    val deepseekEffort by app.settings.deepseekEffort.collectAsState()
    val titansEntries by app.titansMemory.memories.collectAsState()
    val kgEdges by app.knowledgeGraph.edges.collectAsState()
    var addMemoryDialogOpen by remember { mutableStateOf(false) }
    var addTripleDialogOpen by remember { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(DawnTokens.PearlOpaque)
            .border(0.85.dp, DawnTokens.Silver, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(ai.sol.next.i18n.SolLabels.show("自适应推理思考模式 (System-1 / System-2)"), style = SolType.BodyStrong.copy(fontSize = 14.sp), color = DawnTokens.Ink)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                Triple("none", "⚡ 零延迟直出", "最快响应"),
                Triple("low", "🎯 智能均衡", "推荐默认"),
                Triple("high", "🧠 深度推演", "复杂调研"),
            ).forEach { (effort, label, sub) ->
                val active = deepseekEffort.equals(effort, ignoreCase = true)
                Column(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (active) DawnTokens.BlueSoft else Color(0xFFF5F7FB))
                        .border(if (active) 1.2.dp else 0.75.dp, if (active) DawnTokens.Blue else DawnTokens.Silver, RoundedCornerShape(14.dp))
                        .dawnPressable(
                            onClick = {
                                app.settings.setDeepseekEffort(effort)
                                onToast("已切换为「$label」思考模式")
                            },
                            pressedScale = 0.95f,
                        )
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(label, style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = if (active) DawnTokens.Blue else DawnTokens.Ink, maxLines = 1)
                    Text(sub, style = SolType.Micro.copy(fontSize = 10.5.sp), color = DawnTokens.Ink3, maxLines = 1)
                }
            }
        }
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(DawnTokens.PearlOpaque)
            .border(0.85.dp, DawnTokens.Silver, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Titans / MIRAS 长期惊喜记忆 (${titansEntries.size})", style = SolType.BodyStrong.copy(fontSize = 14.sp), color = DawnTokens.Ink)
                Text(ai.sol.next.i18n.SolLabels.show("按信息惊奇度自动沉淀高价值偏好与结论"), style = SolType.Micro.copy(fontSize = 11.sp), color = DawnTokens.Ink3)
            }
            Box(
                Modifier
                    .clip(SolShapes.Pill)
                    .background(DawnTokens.Blue)
                    .dawnPressable(onClick = { addMemoryDialogOpen = true }, pressedScale = 0.94f)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(ai.sol.next.i18n.SolLabels.show("+ 置顶记忆"), style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = Color.White)
            }
        }
        if (titansEntries.isEmpty()) {
            Text(ai.sol.next.i18n.SolLabels.show("完成高价值任务后自动沉淀长期记忆，也可点右上角手动置顶偏好。"), style = SolType.Micro.copy(fontSize = 12.sp), color = DawnTokens.Ink3)
        } else {
            var showAllMemories by remember { mutableStateOf(false) }
            val visibleMemories = if (showAllMemories) titansEntries else titansEntries.take(10)
            visibleMemories.forEach { m ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (m.pinned) Color(0xFFF3F8FF) else Color(0xFFF7F9FC))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(if (m.pinned) "📌 ${m.topic}" else m.topic, style = SolType.BodyStrong.copy(fontSize = 13.sp), color = DawnTokens.Ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("惊奇 ${(m.surpriseScore * 100).toInt()}%", style = SolType.Micro.copy(fontSize = 10.5.sp, fontFeatureSettings = "tnum"), color = DawnTokens.Blue)
                    }
                    Text(m.content, style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp), color = DawnTokens.Ink2, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            if (m.pinned) "取消置顶" else "置顶",
                            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                            color = DawnTokens.Blue,
                            modifier = Modifier.clip(SolShapes.Pill).background(DawnTokens.BlueSoft).dawnPressable(onClick = { app.titansMemory.togglePin(m.id) }, pressedScale = 0.94f).padding(horizontal = 9.dp, vertical = 4.dp),
                        )
                        Text(
                            ai.sol.next.i18n.SolLabels.show("删除"),
                            style = SolType.Micro.copy(fontSize = 11.sp),
                            color = DawnTokens.Red,
                            modifier = Modifier.clip(SolShapes.Pill).background(DawnTokens.RedSoft).dawnPressable(onClick = { app.titansMemory.deleteById(m.id) }, pressedScale = 0.94f).padding(horizontal = 9.dp, vertical = 4.dp),
                        )
                    }
                }
            }
            if (titansEntries.size > 10) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(SolShapes.Pill)
                        .background(DawnTokens.BlueSoft)
                        .dawnPressable(onClick = { showAllMemories = !showAllMemories }, pressedScale = 0.96f)
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (showAllMemories) "收起记忆列表" else "展开全部 ${titansEntries.size} 条记忆",
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = DawnTokens.Blue,
                    )
                }
            }
        }
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(DawnTokens.PearlOpaque)
            .border(0.85.dp, DawnTokens.Silver, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("GraphRAG 个人知识图谱 (${kgEdges.size} 条关系)", style = SolType.BodyStrong.copy(fontSize = 14.sp), color = DawnTokens.Ink)
                Text(ai.sol.next.i18n.SolLabels.show("自动抽取三元组，支持 2 跳关联语义召回"), style = SolType.Micro.copy(fontSize = 11.sp), color = DawnTokens.Ink3)
            }
            Box(
                Modifier
                    .clip(SolShapes.Pill)
                    .background(DawnTokens.Green)
                    .dawnPressable(onClick = { addTripleDialogOpen = true }, pressedScale = 0.94f)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Text(ai.sol.next.i18n.SolLabels.show("+ 加关系"), style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = Color.White)
            }
        }
        if (kgEdges.isEmpty()) {
            Text(ai.sol.next.i18n.SolLabels.show("暂未积累知识图谱三元组。完成比价/调研/账单任务后将自动抽取实体关系。"), style = SolType.Micro.copy(fontSize = 12.sp), color = DawnTokens.Ink3)
        } else {
            var showAllEdges by remember { mutableStateOf(false) }
            val visibleEdges = if (showAllEdges) kgEdges else kgEdges.take(10)
            visibleEdges.forEach { e ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFFF6F8FC))
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("${e.subject} —[${e.relation}]→ ${e.obj}", style = SolType.Micro.copy(fontSize = 12.sp), color = DawnTokens.Ink, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        "×",
                        style = SolType.BodyStrong.copy(fontSize = 13.sp),
                        color = DawnTokens.Red,
                        modifier = Modifier.clip(CircleShape).dawnPressable(onClick = { app.knowledgeGraph.deleteById(e.id) }, pressedScale = 0.88f).padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
            if (kgEdges.size > 10) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(SolShapes.Pill)
                        .background(DawnTokens.GreenSoft)
                        .dawnPressable(onClick = { showAllEdges = !showAllEdges }, pressedScale = 0.96f)
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (showAllEdges) "收起图谱关系" else "展开全部 ${kgEdges.size} 条关系",
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = DawnTokens.Green,
                    )
                }
            }
        }
    }

    if (addMemoryDialogOpen) {
        var topic by remember { mutableStateOf("") }
        var content by remember { mutableStateOf("") }
        DawnDialog(
            title = "写入 Titans 置顶长期记忆",
            subtitle = "置顶记忆永不衰减，相关任务自动召回",
            onDismiss = { addMemoryDialogOpen = false },
            confirmText = ai.sol.next.i18n.SolLabels.show("置顶保存"),
            confirmEnabled = content.trim().length >= 6,
            onConfirm = {
                app.titansMemory.observeAndMemorize(topic.ifBlank { content.take(18) }, content, category = "个人偏好", forcePin = true)
                addMemoryDialogOpen = false
                onToast(ai.sol.next.i18n.SolLabels.show("✓ 已置顶存入 Titans 长期记忆"))
            },
        ) {
            DawnTextField(value = topic, onValueChange = { topic = it }, label = "记忆主题")
            DawnTextField(value = content, onValueChange = { content = it }, label = "具体内容（至少 6 个字）", singleLine = false, maxLines = 4)
        }
    }

    if (addTripleDialogOpen) {
        var subj by remember { mutableStateOf("用户") }
        var rel by remember { mutableStateOf("") }
        var obj by remember { mutableStateOf("") }
        DawnDialog(
            title = "新增 GraphRAG 知识图谱关系",
            subtitle = "格式：(主体) --[关系]--> (客体)",
            onDismiss = { addTripleDialogOpen = false },
            confirmText = ai.sol.next.i18n.SolLabels.show("写入图谱"),
            confirmEnabled = subj.isNotBlank() && rel.isNotBlank() && obj.isNotBlank(),
            onConfirm = {
                app.knowledgeGraph.upsertTriple(subj, rel, obj, source = "手动添加")
                addTripleDialogOpen = false
                onToast(ai.sol.next.i18n.SolLabels.show("✓ 已写入个人知识图谱"))
            },
        ) {
            DawnTextField(value = subj, onValueChange = { subj = it }, label = "主体（如：用户 / 常用酒店）")
            DawnTextField(value = rel, onValueChange = { rel = it }, label = "关系（如：偏好 / 收货地址）")
            DawnTextField(value = obj, onValueChange = { obj = it }, label = "客体值（如：靠窗座位 / 上海张江）")
        }
    }
}

@Composable
private fun FrontierWorldModelTab(
    app: SolNextApp,
    onToast: (String) -> Unit,
) {
    val account by app.auth.account.collectAsState()
    val profile = remember(account?.uid) { app.deviceExecution.currentProfile() }
    val worldSnap by profile.model.snapshot.collectAsState()
    val rsiSnap by app.rsi.snapshot.collectAsState()
    val ledgerSnap by app.tokenCostLedger.snapshotFlow.collectAsState()
    val appFunctionsText = remember { SolAppFunctionBridge.discoverSummary(app) }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(DawnTokens.PearlOpaque)
            .border(0.85.dp, DawnTokens.Silver, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(ai.sol.next.i18n.SolLabels.show("🔮 World Model 概率转移世界模型"), style = SolType.BodyStrong.copy(fontSize = 14.5.sp), color = DawnTokens.Ink)
                Text(ai.sol.next.i18n.SolLabels.show(if (worldSnap.enabled) "根据本机操作回读预演页面变化" else "本机操作学习已暂停"), style = SolType.Micro.copy(fontSize = 11.sp), color = DawnTokens.Ink3)
            }
            if (worldSnap.uniqueEdges > 0) {
                Text(
                    ai.sol.next.i18n.SolLabels.show("重置"),
                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                    color = DawnTokens.Red,
                    modifier = Modifier
                        .clip(SolShapes.Pill)
                        .background(DawnTokens.RedSoft)
                        .dawnPressable(
                            onClick = {
                                profile.model.clear()
                                onToast(ai.sol.next.i18n.SolLabels.show("已重置 World Model 转移图"))
                            },
                            pressedScale = 0.93f,
                        )
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            FrontierStatTile("学习转移", "${worldSnap.totalTransitions} 步", DawnTokens.Blue)
            FrontierStatTile("覆盖界面", "${worldSnap.uniqueStates} 页", DawnTokens.Green)
            FrontierStatTile("动作边数", "${worldSnap.uniqueEdges} 条", DawnTokens.Amber)
        }
    }

    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(DawnTokens.PearlOpaque)
            .border(0.85.dp, DawnTokens.Silver, RoundedCornerShape(16.dp))
            .padding(12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        FrontierStatTile("System-0 技能", "${rsiSnap.compiledSkillCount} 项", DawnTokens.Blue)
        FrontierStatTile("累计省 Token", "${rsiSnap.tokensSavedEstimate}", DawnTokens.Green)
        FrontierStatTile("RSI 适应度", "${rsiSnap.avgFitnessPct}%", DawnTokens.Amber)
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(DawnTokens.PearlOpaque)
            .border(0.85.dp, DawnTokens.Silver, RoundedCornerShape(18.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(ai.sol.next.i18n.SolLabels.show("OS 端侧能力雷达 · AppFunctions & Rust 超核"), style = SolType.BodyStrong.copy(fontSize = 14.sp), color = DawnTokens.Ink)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            FrontierStatTile("本地请求", "${ledgerSnap.totalRequests} 次", DawnTokens.Blue)
            FrontierStatTile("竞速提速", "${ledgerSnap.hedgedWins} 次", DawnTokens.Green)
            FrontierStatTile("Rust 内核", "v5.00 FSD", DawnTokens.Amber)
        }
        Text(
            text = appFunctionsText,
            style = SolType.Micro.copy(fontSize = 11.sp, lineHeight = 16.5.sp),
            color = DawnTokens.Ink2,
        )
    }
}

@Composable
private fun SuperEngineButton(
    title: String,
    subtitle: String,
    bg: Color,
    fg: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .dawnPressable(onClick = onClick, pressedScale = 0.95f, strongHaptic = true)
            .padding(horizontal = 11.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(title, style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(subtitle, style = SolType.Micro.copy(fontSize = 10.5.sp), color = DawnTokens.Ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun FrontierStatTile(label: String, value: String, accent: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = value,
            style = SolType.BodyStrong.copy(fontSize = 14.5.sp, fontFeatureSettings = "tnum"),
            color = accent,
        )
        Text(
            text = label,
            style = SolType.Micro.copy(fontSize = 11.sp),
            color = DawnTokens.Ink3,
        )
    }
}
