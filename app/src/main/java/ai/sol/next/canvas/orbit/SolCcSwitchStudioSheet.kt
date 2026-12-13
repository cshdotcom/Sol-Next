/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.i18n.solTr
import ai.sol.next.superapp.SolCcSwitchStore
import ai.sol.next.superapp.SolJevBrowserEngine
import ai.sol.next.ui.theme.SolType
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Pure Self-Developed Mobile CC-Switch Pro Model Configuration System & JEV-Browser System-1 Studio.
 *
 * Unifies:
 *  - Multi-provider AES-256-GCM encrypted route management (New API / Sub2API / DeepSeek / OpenAI /
 *    Anthropic / Gemini / Qwen / OpenRouter / Ollama / LM Studio / LAN vLLM / Custom)
 *  - Routing modes (Failover / Direct / Aggregation), 1-tap LAN local-model discovery & parallel TTFT benchmark
 *  - Per-modality slot routing (Chat / Image / Video) + `ccswitch://v1` deep-link & JSON import/export
 *  - Dedicated `jev-browser` System-1 typed-decision browser model configuration & live test trigger
 */
@Composable
internal fun SolCcSwitchStudioSheet(
    app: SolNextApp,
    palette: OrbitPalette,
    initialTab: Int = 0, // 0 = CC-Switch Routes, 1 = JEV Browser Engine, 2 = Multi-Modal Slots
    onDismiss: () -> Unit,
    onLaunchBrowserTest: () -> Unit,
    onToast: (String) -> Unit,
) {
    val ed = rememberOrbitEditorialPalette(palette.isDark)
    val scope = rememberCoroutineScope()
    val ccState by app.ccSwitch.state.collectAsState()
    val publicView = remember(ccState) { app.ccSwitch.toPublicView() }

    var activeTab by remember(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 2)) }
    var busyMessage by remember { mutableStateOf("") }
    var benchmarkReport by remember { mutableStateOf("") }
    var editingProfile by remember { mutableStateOf<SolCcSwitchStore.ProviderProfile?>(null) }
    var addingNewProfile by remember { mutableStateOf(false) }
    var importDialogOpen by remember { mutableStateOf(false) }
    var importDraft by remember { mutableStateOf("") }
    var trialSheetOpen by remember { mutableStateOf(false) }
    val trialState by app.trialGateway.state.collectAsState()

    // JEV-Browser state
    val initialJev = remember { app.jevBrowser.currentConfig() }
    var jevEnabled by remember { mutableStateOf(initialJev.enabled) }
    var jevUrl by remember { mutableStateOf(initialJev.endpointUrl) }
    var jevModel by remember { mutableStateOf(initialJev.model) }
    var jevApiKey by remember { mutableStateOf("") }
    var jevHasSavedKey by remember { mutableStateOf(initialJev.apiKey.isNotBlank()) }
    var jevMaxSteps by remember { mutableIntStateOf(initialJev.maxSteps) }

    BackHandler(enabled = true) {
        when {
            editingProfile != null || addingNewProfile -> {
                editingProfile = null
                addingNewProfile = false
            }
            importDialogOpen -> importDialogOpen = false
            trialSheetOpen -> trialSheetOpen = false
            else -> onDismiss()
        }
    }

    val canvasBg = if (palette.isDark) Color(0xFF090A0D) else Color(0xFFFFFFFF)
    val cardBg = if (palette.isDark) Color(0xFF12151C) else Color(0xFFF9FAFC)
    val hairline = if (palette.isDark) Color(0x18FFFFFF) else Color(0x14181A1F)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(canvasBg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {},
    ) {
        if (!palette.isDark) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(210.dp)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(ed.topSkyWashStart, ed.topSkyWashMid, Color.Transparent),
                        ),
                    ),
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            // ── Top Bar ──
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    onClick = onDismiss,
                    shape = CircleShape,
                    color = ed.segmentTrack,
                    modifier = Modifier.size(36.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        OrbitIcon(OrbitIconKind.CHAT_BACK, palette.ink, 18.dp)
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = solTr("CC-Switch 手机版 · 模型中枢", "CC-Switch Mobile · Model Hub"),
                        style = SolType.Title.copy(fontSize = 17.5.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                        maxLines = 1,
                    )
                    Text(
                        text = solTr("纯自研多线路故障转移 · 本地模型自动发现 · JEV 浏览器引擎", "Multi-route failover · Local model discovery · JEV Browser"),
                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                        color = palette.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (activeTab == 0) {
                    Surface(
                        onClick = { addingNewProfile = true },
                        shape = CircleShape,
                        color = ed.obsidianBg,
                    ) {
                        Text(
                            text = solTr("+ 添加线路", "+ Add Route"),
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                            color = ed.obsidianFg,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        )
                    }
                }
            }

            // ── Editorial 3-Segment Switcher ──
            Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                OrbitObsidianSegmentBar(
                    palette = palette,
                    labels = listOf(
                        solTr("线路矩阵", "Routes"),
                        solTr("JEV 浏览器", "JEV Browser"),
                        solTr("多模态槽位", "Slots"),
                    ),
                    selectedIndex = activeTab,
                    onSelect = { activeTab = it },
                )
            }

            if (busyMessage.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = ed.pastelSky,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = busyMessage,
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        color = ed.pastelSkyInk,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }

            HorizontalDivider(thickness = 0.5.dp, color = hairline, modifier = Modifier.padding(top = 6.dp))

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (activeTab) {
                    0 -> {
                        // ── Routing Mode & Failover Controls ──
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = cardBg,
                            border = BorderStroke(0.7.dp, hairline),
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = solTr("智能路由与高可用故障转移", "Smart Routing & Automatic Failover"),
                                            style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                                            color = palette.ink,
                                        )
                                        Text(
                                            text = solTr("主线路限流或超时时自动无缝切换备用线路", "Seamlessly switch to backup routes on rate limit or timeout"),
                                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                                            color = palette.ink3,
                                        )
                                    }
                                    Switch(
                                        checked = ccState.failoverEnabled,
                                        onCheckedChange = { app.ccSwitch.setFailoverEnabled(it) },
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf(
                                        "failover" to solTr("故障转移", "Failover"),
                                        "direct" to solTr("单线直连", "Direct"),
                                        "aggregation" to solTr("多线聚合", "Aggregate"),
                                    ).forEach { (mode, label) ->
                                        val sel = ccState.routingMode == mode
                                        Surface(
                                            onClick = { app.ccSwitch.setRoutingMode(mode) },
                                            shape = CircleShape,
                                            color = if (sel) ed.obsidianBg else ed.segmentTrack,
                                        ) {
                                            Text(
                                                text = label,
                                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                                color = if (sel) ed.obsidianFg else palette.ink,
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // ── Power Actions: Local Scan / Parallel Benchmark / Import ──
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            StudioMiniToolButton(
                                label = solTr("🔍 扫本地模型", "🔍 Scan Local"),
                                bg = ed.segmentTrack,
                                fg = palette.ink,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    scope.launch {
                                        busyMessage = "Scanning local & LAN model endpoints…"
                                        val (cnt, msg) = app.ccSwitch.scanLocalModelEndpoints()
                                        busyMessage = ""
                                        benchmarkReport = msg
                                        onToast(if (cnt > 0) "✓ Found $cnt local endpoints" else "No active local models found")
                                    }
                                },
                            )
                            StudioMiniToolButton(
                                label = solTr("⚡ 全线路测速", "⚡ Benchmark"),
                                bg = ed.segmentTrack,
                                fg = palette.ink,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    scope.launch {
                                        busyMessage = "Benchmarking configured routes (TTFT)…"
                                        benchmarkReport = app.ccSwitch.benchmarkAllConfigured()
                                        busyMessage = ""
                                        onToast("✓ Route benchmark complete")
                                    }
                                },
                            )
                            StudioMiniToolButton(
                                label = solTr("⬇ 链接导入", "⬇ Import"),
                                bg = ed.segmentTrack,
                                fg = palette.ink,
                                modifier = Modifier.weight(1f),
                                onClick = { importDialogOpen = true },
                            )
                        }

                        if (benchmarkReport.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = cardBg,
                                border = BorderStroke(0.7.dp, hairline),
                            ) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = solTr("探测 / 测速结果", "Scan / Benchmark Result"),
                                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                            color = palette.ink,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            text = solTr("收起", "Hide"),
                                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                                            color = palette.ink3,
                                            modifier = Modifier.clickable { benchmarkReport = "" },
                                        )
                                    }
                                    Text(
                                        text = stripMarkdownMarkersForPlainDisplay(benchmarkReport),
                                        style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 17.sp),
                                        color = palette.ink2,
                                    )
                                }
                            }
                        }

                        // ── Provider Cards ──
                        publicView.profiles.forEach { pv ->
                            val fullProfile = ccState.profiles.firstOrNull { it.id == pv.id }
                            CcSwitchProviderCard(
                                pv = pv,
                                palette = palette,
                                ed = ed,
                                cardBg = cardBg,
                                hairline = hairline,
                                onActivateChat = {
                                    val configured = fullProfile != null &&
                                        app.ccSwitch.isProfileConfigured(fullProfile) &&
                                        !isPlaceholderOrTemplateUrl(fullProfile.baseUrl)
                                    if (!configured) {
                                        onToast("请先为「${pv.name}」填入有效接口地址与 API Key 后再设为主线路")
                                        if (fullProfile != null) editingProfile = fullProfile
                                    } else {
                                        app.ccSwitch.activateProfile(pv.id, "chat")
                                        onToast("✓ 已切换主对话线路至「${pv.name}」")
                                    }
                                },
                                onActivateAll = {
                                    val configured = fullProfile != null &&
                                        app.ccSwitch.isProfileConfigured(fullProfile) &&
                                        !isPlaceholderOrTemplateUrl(fullProfile.baseUrl)
                                    if (!configured) {
                                        onToast("请先为「${pv.name}」填入有效接口地址与 API Key 后再启用")
                                        if (fullProfile != null) editingProfile = fullProfile
                                    } else {
                                        app.ccSwitch.activateProfile(pv.id, "all")
                                        onToast("✓ 已将「${pv.name}」设为全模态默认线路")
                                    }
                                },
                                onTestSync = {
                                    scope.launch {
                                        busyMessage = "正在测速、拉取模型并查询「${pv.name}」余额…"
                                        val (ok, msg) = app.ccSwitch.testAndSyncProfile(pv.id)
                                        busyMessage = ""
                                        onToast(if (ok && !msg.startsWith("✓")) "✓ $msg" else msg)
                                    }
                                },
                                onEdit = { if (fullProfile != null) editingProfile = fullProfile },
                                onDelete = {
                                    if (app.ccSwitch.deleteProfile(pv.id)) {
                                        onToast("已删除「${pv.name}」")
                                    } else {
                                        onToast(ai.sol.next.i18n.SolLabels.show("内置商业中转预设不可删除"))
                                    }
                                },
                            )
                        }
                    }

                    1 -> {
                        // ── JEV-Browser System-1 Typed-Decision Model Configuration ──
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = cardBg,
                            border = BorderStroke(0.7.dp, hairline),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = solTr("JEV System-1 浏览器极速模型", "JEV System-1 Browser Engine"),
                                            style = SolType.Title.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                                            color = palette.ink,
                                        )
                                        Text(
                                            text = solTr(
                                                "基于 jev-browser 范式转写：结构化索引表 [1..40] → 单轮离散决策（CLICK / TYPE_TEXT / SCROLL / DONE）+ Sentinel 支付锁",
                                                "Indexed DOM [1..40] → single-step typed actions (CLICK / TYPE_TEXT / SCROLL / DONE) + Sentinel payment lock",
                                            ),
                                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                                            color = palette.ink3,
                                        )
                                    }
                                    Switch(
                                        checked = jevEnabled,
                                        onCheckedChange = { jevEnabled = it },
                                    )
                                }

                                HorizontalDivider(thickness = 0.5.dp, color = hairline)

                                // Model Presets
                                Text(
                                    text = solTr("模型版本", "Model Version"),
                                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.ink2,
                                )
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                                ) {
                                    listOf(SolJevBrowserEngine.DEFAULT_MODEL, "jev-preview", "jev-1.0").forEach { preset ->
                                        val sel = jevModel == preset
                                        Surface(
                                            onClick = { jevModel = preset },
                                            shape = CircleShape,
                                            color = if (sel) ed.obsidianBg else ed.segmentTrack,
                                        ) {
                                            Text(
                                                text = preset,
                                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                                color = if (sel) ed.obsidianFg else palette.ink,
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                            )
                                        }
                                    }
                                }

                                StudioLabeledField(
                                    label = solTr("自定义 JEV 模型 ID", "Custom JEV Model ID"),
                                    value = jevModel,
                                    onValueChange = { jevModel = it },
                                    placeholder = SolJevBrowserEngine.DEFAULT_MODEL,
                                    palette = palette,
                                    hairline = hairline,
                                )

                                StudioLabeledField(
                                    label = solTr("System One 接口地址（支持自建代理/中转）", "System One Endpoint URL"),
                                    value = jevUrl,
                                    onValueChange = { jevUrl = it },
                                    placeholder = SolJevBrowserEngine.DEFAULT_ENDPOINT,
                                    palette = palette,
                                    hairline = hairline,
                                )

                                StudioLabeledField(
                                    label = if (jevHasSavedKey) solTr("JEV API Key（已加密保存，留空保持不变）", "JEV API Key (Encrypted · Leave blank to keep)") else solTr("JEV API Key（AES-256-GCM 硬件加密存储）", "JEV API Key (Hardware Encrypted)"),
                                    value = jevApiKey,
                                    onValueChange = { jevApiKey = it },
                                    placeholder = if (jevHasSavedKey) "••••••••" else "ts_xxxx",
                                    secret = true,
                                    palette = palette,
                                    hairline = hairline,
                                )

                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = "${solTr("单任务最大决策步数", "Max steps per task")}: $jevMaxSteps",
                                        style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                        color = palette.ink,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Surface(
                                        onClick = { jevMaxSteps = (jevMaxSteps - 2).coerceAtLeast(4) },
                                        shape = CircleShape,
                                        color = ed.segmentTrack,
                                        modifier = Modifier.size(30.dp),
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text("−", fontSize = 15.sp, color = palette.ink)
                                        }
                                    }
                                    Surface(
                                        onClick = { jevMaxSteps = (jevMaxSteps + 2).coerceAtMost(24) },
                                        shape = CircleShape,
                                        color = ed.segmentTrack,
                                        modifier = Modifier.size(30.dp),
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text("+", fontSize = 15.sp, color = palette.ink)
                                        }
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Surface(
                                        onClick = {
                                            val (ok, msg) = app.jevBrowser.updateConfig(
                                                enabled = jevEnabled,
                                                endpointUrl = jevUrl,
                                                apiKey = jevApiKey.takeIf { it.isNotBlank() },
                                                model = jevModel,
                                                maxSteps = jevMaxSteps,
                                            )
                                            if (ok) {
                                                if (jevApiKey.isNotBlank()) jevHasSavedKey = true
                                                jevApiKey = ""
                                                onToast(ai.sol.next.i18n.SolLabels.show("✓ JEV 浏览器模型配置已保存"))
                                            } else {
                                                onToast(msg)
                                            }
                                        },
                                        shape = RoundedCornerShape(14.dp),
                                        color = ed.obsidianBg,
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Box(
                                            modifier = Modifier.padding(vertical = 11.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = solTr("保存 JEV 配置", "Save JEV Config"),
                                                style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                                                color = ed.obsidianFg,
                                            )
                                        }
                                    }
                                    Surface(
                                        onClick = {
                                            onDismiss()
                                            onLaunchBrowserTest()
                                        },
                                        shape = RoundedCornerShape(14.dp),
                                        color = ed.segmentTrack,
                                        border = BorderStroke(0.6.dp, hairline),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Box(
                                            modifier = Modifier.padding(vertical = 11.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = solTr("⚡ 打开内置浏览器", "⚡ Launch Built-in Browser"),
                                                style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                                                color = palette.ink,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    else -> {
                        // ── Interactive 7-Module Multi-Modal Slot Assignment Matrix ──
                        val jevCfg = app.jevBrowser.currentConfig()
                        val moduleDefs = listOf(
                            Triple("image", solTr("🎨 图像生成模型（AI 生图 / 小红书抖音配图）", "🎨 Image Generation Model"), ccState.activeImageProfileId),
                            Triple("video", solTr("🎬 视频生成模型（AI 生视频 / 抖音小红书短视频）", "🎬 Video Generation Model"), ccState.activeVideoProfileId),
                            Triple("chat", solTr("对话与深度推理", "Chat & Deep Reasoning"), ccState.activeChatProfileId),
                            Triple("agent", solTr("任务执行内核 (0.3 Agent)", "Agent Execution Kernel"), ccState.activeAgentProfileId),
                            Triple("vision", solTr("视觉识别与抖音/视频截图裁切", "Vision & Screen Understanding"), ccState.activeVisionProfileId),
                            Triple("voice", solTr("实时语音同传与主播互动", "Live Voice & Interpretation"), ccState.activeVoiceProfileId),
                        )
                        var editingModule by remember { mutableStateOf<String?>("image") }
                        var modelOverrideDraft by remember {
                            mutableStateOf(app.ccSwitch.activeImageProfile()?.imageModel.orEmpty().ifBlank { "gpt-image-1" })
                        }
                        var testingMediaKind by remember { mutableStateOf<String?>(null) }

                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = cardBg,
                            border = BorderStroke(0.7.dp, hairline),
                        ) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(
                                    text = solTr("生图 / 生视频与全模块独立模型槽位", "Image / Video & Per-Module Model Slots"),
                                    style = SolType.Title.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.ink,
                                )
                                Text(
                                    text = solTr(
                                        "支持 OpenAI (GPT-Image-1 / Sora 2)、Google (Gemini Flash Image / Imagen / Veo 3)、通义万相 (Wanx/Wan2.1)、火山方舟 (即梦 Seedream / Seedance)、智谱 (CogView / CogVideoX)、硅基流动 (Kolors) 及标准兼容中转线路；生成的图与视频可直接对话内查看播放并一键分享。",
                                        "Supports OpenAI (GPT-Image-1 / Sora 2), Google (Gemini Image / Imagen / Veo 3), Wanx, Seedream, CogView, and compatible gateways.",
                                    ),
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                                    color = palette.ink3,
                                )
                                moduleDefs.forEachIndexed { idx, (modKey, modTitle, activePid) ->
                                    val assigned = ccState.profiles.firstOrNull { it.id == activePid }
                                        ?: ccState.profiles.firstOrNull()
                                    val currentModel = when (modKey) {
                                        "agent" -> assigned?.agentModel?.ifBlank { assigned.chatModel }
                                        "vision" -> assigned?.visionModel?.ifBlank { assigned.chatModel }
                                        "image" -> assigned?.imageModel?.ifBlank { "gpt-image-1" }
                                        "video" -> assigned?.videoModel?.ifBlank { "sora-2" }
                                        "voice" -> assigned?.voiceModel?.ifBlank { assigned.chatModel }
                                        else -> assigned?.chatModel
                                    }.orEmpty().ifBlank { "默认" }
                                    val isExpanded = editingModule == modKey
                                    val keyReady = assigned != null && (assigned.apiKey.isNotBlank() || SolCcSwitchStore.isLocalEndpoint(assigned.baseUrl))

                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                if (isExpanded) {
                                                    editingModule = null
                                                } else {
                                                    editingModule = modKey
                                                    modelOverrideDraft = if (currentModel == "默认") "" else currentModel
                                                }
                                            },
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        SlotSummaryRow(
                                            title = modTitle,
                                            providerName = "${if (keyReady) "🟢 " else "⚪ "}${assigned?.name ?: "未配置"}",
                                            modelId = "$currentModel ▾",
                                            palette = palette,
                                        )
                                        if (isExpanded) {
                                            Row(
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                            ) {
                                                ccState.profiles.forEach { p ->
                                                    val sel = p.id == activePid
                                                    val hasK = p.apiKey.isNotBlank() || SolCcSwitchStore.isLocalEndpoint(p.baseUrl)
                                                    Surface(
                                                        onClick = {
                                                            val targetDefaultModel = p.chatModel.trim().ifBlank {
                                                                p.cachedModels.firstOrNull { it.isNotBlank() }.orEmpty().ifBlank {
                                                                    ai.sol.next.settings.SolSettingsStore.defaultModelForBaseUrl(p.baseUrl)
                                                                }
                                                            }
                                                            val nextModel = when (modKey) {
                                                                "agent" -> p.agentModel.trim().ifBlank { targetDefaultModel }
                                                                "vision" -> p.visionModel.trim().ifBlank { targetDefaultModel }
                                                                "image" -> p.imageModel.trim().ifBlank {
                                                                    p.cachedModels.firstOrNull { m ->
                                                                        val low = m.lowercase()
                                                                        low.contains("image") || low.contains("dall") || low.contains("flux") ||
                                                                            low.contains("imagen") || low.contains("wanx") || low.contains("seedream") ||
                                                                            low.contains("cogview") || low.contains("kolors")
                                                                    }.orEmpty()
                                                                }
                                                                "video" -> p.videoModel.trim().ifBlank {
                                                                    p.cachedModels.firstOrNull { m ->
                                                                        val low = m.lowercase()
                                                                        low.contains("sora") || low.contains("veo") || low.contains("video") ||
                                                                            low.contains("t2v") || low.contains("seedance") || low.contains("kling")
                                                                    }.orEmpty()
                                                                }
                                                                "voice" -> p.voiceModel.trim().ifBlank { targetDefaultModel }
                                                                else -> targetDefaultModel
                                                            }
                                                            modelOverrideDraft = nextModel
                                                            app.ccSwitch.assignModuleSlot(modKey, p.id, nextModel.takeIf { it.isNotBlank() })
                                                            onToast("✓ 已将「$modTitle」绑定至 ${p.name}")
                                                        },
                                                        shape = CircleShape,
                                                        color = if (sel) ed.obsidianBg else ed.segmentTrack,
                                                    ) {
                                                        Text(
                                                            text = "${if (hasK) "● " else ""}${p.name}",
                                                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                                                            color = if (sel) ed.obsidianFg else palette.ink,
                                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                                        )
                                                    }
                                                }
                                            }
                                            // 1-tap Popular Model Presets for Image & Video slots
                                            val quickModelPresets = when (modKey) {
                                                "image" -> listOf(
                                                    "gpt-image-1",
                                                    "dall-e-3",
                                                    "flux-pro",
                                                    "gemini-2.5-flash-image",
                                                    "imagen-3.0-generate-002",
                                                    "wanx2.1-t2i-turbo",
                                                    "doubao-seedream-3-0-t2i",
                                                    "Kwai-Kolors/Kolors",
                                                    "cogview-4-250304",
                                                )
                                                "video" -> listOf(
                                                    "sora-2",
                                                    "veo-3.0-generate-preview",
                                                    "wanx2.1-t2v-turbo",
                                                    "doubao-seedance-1-0-pro",
                                                    "cogvideox-flash",
                                                    "kling-v2",
                                                    "Wan-AI/Wan2.1-T2V-14B",
                                                )
                                                else -> emptyList()
                                            }
                                            if (quickModelPresets.isNotEmpty()) {
                                                Row(
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                                                ) {
                                                    quickModelPresets.forEach { presetModel ->
                                                        val selM = modelOverrideDraft.equals(presetModel, ignoreCase = true)
                                                        Surface(
                                                            onClick = {
                                                                modelOverrideDraft = presetModel
                                                                val pid = assigned?.id
                                                                if (pid != null) {
                                                                    app.ccSwitch.assignModuleSlot(modKey, pid, presetModel)
                                                                    onToast("✓ 已切换模型为 $presetModel")
                                                                }
                                                            },
                                                            shape = CircleShape,
                                                            color = if (selM) palette.blueContainer else ed.segmentTrack,
                                                        ) {
                                                            Text(
                                                                text = presetModel,
                                                                style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = if (selM) FontWeight.SemiBold else FontWeight.Normal),
                                                                color = if (selM) palette.onBlueContainer else palette.ink2,
                                                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Box(Modifier.weight(1f)) {
                                                    StudioLabeledField(
                                                        label = "该模块专属模型 ID",
                                                        value = modelOverrideDraft,
                                                        onValueChange = { modelOverrideDraft = it },
                                                        placeholder = when (modKey) {
                                                            "image" -> "gpt-image-1 / flux-pro / wanx2.1-t2i-turbo"
                                                            "video" -> "sora-2 / veo-3.0-generate-preview / cogvideox-flash"
                                                            "vision" -> "gpt-4o / gemini-2.5-flash / qwen-vl-max"
                                                            else -> "输入专属模型名称"
                                                        },
                                                        palette = palette,
                                                        hairline = hairline,
                                                    )
                                                }
                                                Surface(
                                                    onClick = {
                                                        val pid = assigned?.id ?: return@Surface
                                                        app.ccSwitch.assignModuleSlot(modKey, pid, modelOverrideDraft)
                                                        onToast("✓ 已保存「$modTitle」模型配置")
                                                    },
                                                    shape = RoundedCornerShape(12.dp),
                                                    color = ed.obsidianBg,
                                                    modifier = Modifier.padding(top = 18.dp),
                                                ) {
                                                    Text(
                                                        text = ai.sol.next.i18n.SolLabels.show("应用"),
                                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                                        color = ed.obsidianFg,
                                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                                    )
                                                }
                                            }
                                            if (modKey == "image" || modKey == "video") {
                                                Row(
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    if (assigned != null) {
                                                        Surface(
                                                            onClick = { editingProfile = assigned },
                                                            shape = RoundedCornerShape(10.dp),
                                                            color = ed.segmentTrack,
                                                        ) {
                                                            Text(
                                                                text = if (keyReady) "修改线路 Key / URL" else "🔑 填入 API Key",
                                                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                                                color = if (keyReady) palette.ink else palette.blue,
                                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                                            )
                                                        }
                                                    }
                                                    Surface(
                                                        onClick = {
                                                            if (testingMediaKind != null) return@Surface
                                                            val trimmedOverride = modelOverrideDraft.trim()
                                                            if (assigned != null && trimmedOverride.isNotEmpty()) {
                                                                app.ccSwitch.assignModuleSlot(modKey, assigned.id, trimmedOverride)
                                                            }
                                                            scope.launch {
                                                                testingMediaKind = modKey
                                                                busyMessage = if (modKey == "image") "正在测试生图模型（${trimmedOverride.ifBlank { currentModel }}）…" else "正在测试生视频模型（${trimmedOverride.ifBlank { currentModel }}）…"
                                                                val res = if (modKey == "image") {
                                                                    app.mediaGen.generateImage("A minimalist cozy desk with warm morning sunlight and a cup of latte, photorealistic")
                                                                } else {
                                                                    app.mediaGen.generateVideo("Calm ocean waves glowing under golden sunset light, cinematic 4k", durationSec = 5) { p ->
                                                                        busyMessage = p
                                                                    }
                                                                }
                                                                testingMediaKind = null
                                                                busyMessage = if (res.ok) "✓ 测试成功！已存入相册与 Sol 文件助手" else "✗ ${res.message}"
                                                                onToast(busyMessage)
                                                            }
                                                        },
                                                        shape = RoundedCornerShape(10.dp),
                                                        color = palette.blueContainer,
                                                    ) {
                                                        Text(
                                                            text = when {
                                                                testingMediaKind == modKey -> "测试生成中…"
                                                                modKey == "image" -> "✨ 一键测试生图"
                                                                else -> "🎬 一键测试生视频"
                                                            },
                                                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                                            color = palette.onBlueContainer,
                                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    if (idx < moduleDefs.lastIndex) {
                                        HorizontalDivider(thickness = 0.5.dp, color = hairline)
                                    }
                                }
                                HorizontalDivider(thickness = 0.5.dp, color = hairline)
                                Box(Modifier.fillMaxWidth().clickable { activeTab = 1 }) {
                                    SlotSummaryRow(
                                        title = "JEV 浏览器 System-1 引擎",
                                        providerName = if (jevCfg.enabled && jevCfg.apiKey.isNotBlank()) "🟢 已启用（点此编辑）" else "⚪ 未启用（点此配置）",
                                        modelId = jevCfg.model,
                                        palette = palette,
                                    )
                                }
                            }
                        }

                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = cardBg,
                            border = BorderStroke(0.7.dp, hairline),
                        ) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = ai.sol.next.i18n.SolLabels.show("聚合统计与路由观测"),
                                    style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.ink,
                                )
                                Text(
                                    text = stripMarkdownMarkersForPlainDisplay(app.ccSwitch.usageSummaryText()),
                                    style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 18.sp),
                                    color = palette.ink2,
                                )
                            }
                        }
                    }
                }
            }
        }

        // ── Inline Add / Edit CC-Switch Provider Overlay ──
        if (addingNewProfile || editingProfile != null) {
            CcSwitchProfileEditorOverlay(
                app = app,
                palette = palette,
                ed = ed,
                existing = editingProfile,
                onDismiss = {
                    addingNewProfile = false
                    editingProfile = null
                },
                onSaved = { msg ->
                    addingNewProfile = false
                    editingProfile = null
                    onToast(msg)
                },
            )
        }

        // ── Inline ccswitch://v1 or JSON Import Overlay ──
        if (importDialogOpen) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x88000000))
                    .clickable { importDialogOpen = false },
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = canvasBg,
                    border = BorderStroke(0.8.dp, hairline),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {},
                ) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("导入 ccswitch:// 链接或 JSON 备份"),
                            style = SolType.Title.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink,
                        )
                        StudioLabeledField(
                            label = "粘贴 ccswitch://v1/... 链接或导出的 JSON",
                            value = importDraft,
                            onValueChange = { importDraft = it },
                            placeholder = "ccswitch://v1/import?... 或 {...}",
                            palette = palette,
                            hairline = hairline,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Surface(
                                onClick = { importDialogOpen = false },
                                shape = RoundedCornerShape(12.dp),
                                color = ed.segmentTrack,
                                modifier = Modifier.weight(1f),
                            ) {
                                Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                                    Text(ai.sol.next.i18n.SolLabels.show("取消"), style = SolType.Micro, color = palette.ink)
                                }
                            }
                            Surface(
                                onClick = {
                                    val raw = importDraft.trim()
                                    val deep = SolProviderGateway.parseCcSwitchImport(raw)
                                    if (deep != null) {
                                        app.ccSwitch.upsertProfile(
                                            id = null,
                                            name = deep.displayName,
                                            kind = deep.protocol,
                                            category = "all",
                                            baseUrl = deep.baseUrl,
                                            protocol = deep.protocol,
                                            apiKey = deep.apiKey,
                                            chatModel = deep.modelId.ifBlank { "deepseek-chat" },
                                            imageModel = "",
                                            videoModel = "",
                                            activateFor = "chat",
                                        )
                                        importDraft = ""
                                        importDialogOpen = false
                                        onToast("✓ 已通过 ccswitch 链接导入并启用「${deep.displayName}」")
                                    } else {
                                        val (ok, msg) = app.ccSwitch.importProfilesJson(raw)
                                        onToast(msg)
                                        if (ok) {
                                            importDraft = ""
                                            importDialogOpen = false
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                color = ed.obsidianBg,
                                modifier = Modifier.weight(1f),
                            ) {
                                Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                                    Text(ai.sol.next.i18n.SolLabels.show("立即导入"), style = SolType.Micro.copy(fontWeight = FontWeight.SemiBold), color = ed.obsidianFg)
                                }
                            }
                        }
                    }
                }
            }
        }
        if (trialSheetOpen) {
            OrbitTrialCreditSheet(
                palette = palette,
                app = app,
                onDismiss = { trialSheetOpen = false },
                onOpenByokModels = { trialSheetOpen = false },
            )
        }
    }
}

@Composable
private fun CcSwitchProviderCard(
    pv: SolCcSwitchStore.PublicProfileView,
    palette: OrbitPalette,
    ed: OrbitEditorialPalette,
    cardBg: Color,
    hairline: Color,
    onActivateChat: () -> Unit,
    onActivateAll: () -> Unit,
    onTestSync: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = cardBg,
        border = BorderStroke(
            width = if (pv.isActiveChat) 1.3.dp else 0.7.dp,
            color = if (pv.isActiveChat) ed.obsidianBg else hairline,
        ),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SolServiceBrandBadge(
                    brandId = inferProviderBrandId(pv.name, pv.baseUrl, pv.chatModel),
                    size = 30.dp,
                    isDark = palette.isDark,
                )
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                pv.isActiveChat -> Color(0xFF10B981)
                                pv.hasKey || pv.isLocal -> Color(0xFF3B82F6)
                                else -> Color(0xFF94A3B8)
                            },
                        ),
                )
                Text(
                    text = pv.name,
                    style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (pv.lastTtftMs != null) {
                    Surface(shape = CircleShape, color = palette.greenSoft) {
                        Text(
                            text = "${pv.lastTtftMs} ms",
                            style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.green,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                }
                Surface(shape = CircleShape, color = ed.segmentTrack) {
                    Text(
                        text = pv.protocol.uppercase(),
                        style = SolType.Micro.copy(fontSize = 10.sp),
                        color = palette.ink3,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
            }

            Text(
                text = "${pv.baseUrl}  ·  ${if (pv.isLocal) "本机免密钥" else if (pv.hasKey) pv.maskedKey else "未填 Key"}",
                style = SolType.Micro.copy(fontSize = 11.5.sp),
                color = palette.ink3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                if (pv.chatModel.isNotBlank()) {
                    BadgeTag("对话: ${pv.chatModel}", pv.isActiveChat, ed, palette)
                }
                if (pv.imageModel.isNotBlank()) {
                    BadgeTag("生图: ${pv.imageModel}", pv.isActiveImage, ed, palette)
                }
                if (pv.videoModel.isNotBlank()) {
                    BadgeTag("生视频: ${pv.videoModel}", pv.isActiveVideo, ed, palette)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!pv.isActiveChat) {
                    StudioMiniToolButton("设为主线路", ed.obsidianBg, ed.obsidianFg, Modifier.weight(1f), onActivateChat)
                } else {
                    StudioMiniToolButton("全模态启用", ed.segmentTrack, palette.ink, Modifier.weight(1f), onActivateAll)
                }
                StudioMiniToolButton("测速/同步", ed.segmentTrack, palette.ink, Modifier.weight(1f), onTestSync)
                StudioMiniToolButton("编辑", ed.segmentTrack, palette.ink, Modifier.weight(0.7f), onEdit)
                if (!pv.builtInRelay) {
                    StudioMiniToolButton("删", palette.redSoft, palette.red, Modifier.weight(0.5f), onDelete)
                }
            }
        }
    }
}

private data class CcSwitchEditorPreset(
    val label: String,
    val kind: String,
    val url: String,
    val protocol: String,
    val defaultChatModel: String,
)

@Composable
private fun CcSwitchProfileEditorOverlay(
    app: SolNextApp,
    palette: OrbitPalette,
    ed: OrbitEditorialPalette,
    existing: SolCcSwitchStore.ProviderProfile?,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by remember(existing?.id) { mutableStateOf(existing?.name ?: "") }
    var kind by remember(existing?.id) { mutableStateOf(existing?.kind ?: "newapi") }
    var baseUrl by remember(existing?.id) { mutableStateOf(existing?.baseUrl ?: "https://api.openai.com/v1") }
    var protocol by remember(existing?.id) { mutableStateOf(existing?.protocol ?: "openai") }
    var apiKey by remember(existing?.id) { mutableStateOf("") }
    var chatModel by remember(existing?.id) { mutableStateOf(existing?.chatModel ?: "") }
    var imageModel by remember(existing?.id) { mutableStateOf(existing?.imageModel ?: "") }
    var videoModel by remember(existing?.id) { mutableStateOf(existing?.videoModel ?: "") }
    var fetchingModels by remember(existing?.id) { mutableStateOf(false) }
    var fetchStatusMsg by remember(existing?.id) { mutableStateOf<Pair<Boolean, String>?>(null) }
    var saveErrorMsg by remember(existing?.id) { mutableStateOf<String?>(null) }
    var fetchedModels by remember(existing?.id) { mutableStateOf(existing?.cachedModels.orEmpty()) }

    val presets = listOf(
        CcSwitchEditorPreset("标准中转", "newapi", "https://api.openai.com/v1", SolProviderGateway.PROTO_NEWAPI, "deepseek-chat"),
        CcSwitchEditorPreset("聚合中转", "sub2api", "https://api.openai.com/v1", SolProviderGateway.PROTO_SUB2API, "claude-sonnet-4-6"),
        CcSwitchEditorPreset("OpenAI", "openai", "https://api.openai.com/v1", SolProviderGateway.PROTO_OPENAI, "gpt-4o-mini"),
        CcSwitchEditorPreset("Gemini", "gemini", "https://generativelanguage.googleapis.com/v1beta/openai", SolProviderGateway.PROTO_OPENAI, "gemini-2.5-flash"),
        CcSwitchEditorPreset("通义万相", "qwen", "https://dashscope.aliyuncs.com/compatible-mode/v1", SolProviderGateway.PROTO_OPENAI, "qwen-plus"),
        CcSwitchEditorPreset("火山 Coding Plan", "volc_coding", "https://ark.cn-beijing.volces.com/api/coding/v3", SolProviderGateway.PROTO_OPENAI, "ark-code-latest"),
        CcSwitchEditorPreset("火山 Agent Plan", "volc_agent", "https://ark.cn-beijing.volces.com/api/plan/v3", SolProviderGateway.PROTO_OPENAI, "doubao-seed-2.1-pro"),
        CcSwitchEditorPreset("火山即梦", "doubao", "https://ark.cn-beijing.volces.com/api/v3", SolProviderGateway.PROTO_OPENAI, "doubao-1-5-pro-32k-250115"),
        CcSwitchEditorPreset("硅基流动", "siliconflow", "https://api.siliconflow.cn/v1", SolProviderGateway.PROTO_OPENAI, "deepseek-ai/DeepSeek-V3"),
        CcSwitchEditorPreset("智谱清言", "zhipu", "https://open.bigmodel.cn/api/paas/v4", SolProviderGateway.PROTO_OPENAI, "glm-4.5-flash"),
        CcSwitchEditorPreset("DeepSeek", "deepseek", "https://api.deepseek.com/v1", SolProviderGateway.PROTO_OPENAI, "deepseek-chat"),
        CcSwitchEditorPreset("Anthropic", "anthropic", "https://api.anthropic.com/v1", SolProviderGateway.PROTO_ANTHROPIC, "claude-sonnet-4-6"),
        CcSwitchEditorPreset("本机模型服务", "ollama", "http://127.0.0.1:11434/v1", SolProviderGateway.PROTO_OPENAI, "qwen3:8b"),
    )

    val bg = if (palette.isDark) Color(0xFF0E1015) else Color(0xFFFFFFFF)
    val hairline = if (palette.isDark) Color(0x18FFFFFF) else Color(0x14181A1F)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x99000000))
            .clickable(onClick = onDismiss),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp),
            color = bg,
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {},
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (existing == null) solTr("添加 CC-Switch 线路", "Add CC-Switch Route") else "编辑「${existing.name}」",
                        style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = solTr("取消", "Cancel"),
                        style = SolType.Micro.copy(fontSize = 13.sp),
                        color = palette.ink3,
                        modifier = Modifier.clickable(onClick = onDismiss),
                    )
                }

                // Quick Preset Chips (all 13 populate sensible default chatModel!)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                ) {
                    presets.forEach { preset ->
                        val sel = kind == preset.kind
                        Surface(
                            onClick = {
                                kind = preset.kind
                                if (name.isBlank() || presets.any { it.label == name }) name = preset.label
                                baseUrl = preset.url
                                protocol = preset.protocol
                                if (chatModel.isBlank() || presets.any { it.defaultChatModel == chatModel }) {
                                    chatModel = preset.defaultChatModel
                                }
                                saveErrorMsg = null
                                fetchStatusMsg = null
                            },
                            shape = CircleShape,
                            color = if (sel) ed.obsidianBg else ed.segmentTrack,
                        ) {
                            Text(
                                text = preset.label,
                                style = SolType.Micro.copy(fontSize = 11.5.sp),
                                color = if (sel) ed.obsidianFg else palette.ink,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }

                StudioLabeledField(solTr("线路名称", "Route Name"), name, { name = it; saveErrorMsg = null }, "例如：我的标准中转线路", palette = palette, hairline = hairline)
                StudioLabeledField("接口 Base URL", baseUrl, { baseUrl = it; saveErrorMsg = null }, "https://.../v1", palette = palette, hairline = hairline)
                StudioLabeledField(
                    label = if (existing?.apiKey?.isNotBlank() == true) solTr("API Key（留空保留原密钥）", "API Key (leave blank to keep existing)") else solTr("API Key（本机私有服务可留空）", "API Key (optional for local)"),
                    value = apiKey,
                    onValueChange = { apiKey = it; saveErrorMsg = null },
                    placeholder = "sk-...",
                    secret = true,
                    palette = palette,
                    hairline = hairline,
                )

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        StudioLabeledField(solTr("主对话/任务模型", "Primary Chat Model"), chatModel, { chatModel = it; saveErrorMsg = null }, "deepseek-chat / gpt-5 / claude-sonnet-4", palette = palette, hairline = hairline)
                    }
                    Surface(
                        onClick = {
                            if (fetchingModels) return@Surface
                            val cleanBase = SolProviderGateway.normalizeGatewayBaseUrl(baseUrl)
                            if (cleanBase.isBlank() || cleanBase.toHttpUrlOrNull() == null || isPlaceholderOrTemplateUrl(cleanBase)) {
                                fetchStatusMsg = false to "请先填写有效的真实 Base URL 再拉取模型"
                                return@Surface
                            }
                            scope.launch {
                                fetchingModels = true
                                fetchStatusMsg = null
                                val res = withContext(Dispatchers.IO) {
                                    runCatching {
                                        SolProviderGateway.fetchGatewayModels(
                                            baseUrl = cleanBase,
                                            apiKey = apiKey.trim().ifBlank { existing?.apiKey.orEmpty() },
                                            protocol = protocol,
                                        )
                                    }.getOrElse { err ->
                                        SolProviderGateway.ModelsFetchResult(false, message = "拉取模型失败：${err.message?.take(80) ?: err.javaClass.simpleName}")
                                    }
                                }
                                fetchingModels = false
                                if (res.ok && res.models.isNotEmpty()) {
                                    fetchedModels = res.models
                                    if (chatModel.isBlank()) chatModel = res.models.first()
                                    fetchStatusMsg = true to (res.message.ifBlank { "✓ 已拉取 ${res.models.size} 个模型" })
                                } else {
                                    fetchStatusMsg = false to (res.message.ifBlank { "拉取模型列表失败，请检查接口地址与 API Key" })
                                }
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        color = ed.segmentTrack,
                        modifier = Modifier.padding(top = 18.dp),
                    ) {
                        Text(
                            text = if (fetchingModels) solTr("拉取中…", "Fetching…") else solTr("拉取模型", "Fetch Models"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                            color = palette.ink,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                        )
                    }
                }

                fetchStatusMsg?.let { (ok, msg) ->
                    Text(
                        text = msg,
                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                        color = if (ok) palette.green else palette.red,
                    )
                }

                if (fetchedModels.isNotEmpty()) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        fetchedModels.take(16).forEach { m ->
                            val sel = chatModel == m
                            Surface(
                                onClick = { chatModel = m },
                                shape = CircleShape,
                                color = if (sel) ed.obsidianBg else ed.segmentTrack,
                            ) {
                                Text(
                                    text = m,
                                    style = SolType.Micro.copy(fontSize = 11.sp),
                                    color = if (sel) ed.obsidianFg else palette.ink,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                )
                            }
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        StudioLabeledField(solTr("生图模型（可选）", "Image Model (Optional)"), imageModel, { imageModel = it }, "gpt-image-1 / flux", palette = palette, hairline = hairline)
                    }
                    Box(Modifier.weight(1f)) {
                        StudioLabeledField(solTr("生视频模型（可选）", "Video Model (Optional)"), videoModel, { videoModel = it }, "sora-2 / veo-3", palette = palette, hairline = hairline)
                    }
                }

                if (!saveErrorMsg.isNullOrBlank()) {
                    Text(
                        text = saveErrorMsg!!,
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        color = palette.red,
                    )
                }

                Surface(
                    onClick = {
                        val cleanUrl = SolProviderGateway.normalizeGatewayBaseUrl(baseUrl)
                        if (cleanUrl.isBlank() || cleanUrl.toHttpUrlOrNull() == null || isPlaceholderOrTemplateUrl(cleanUrl)) {
                            saveErrorMsg = "请填写有效的真实 API Base URL（不可使用示例占位域名）"
                            return@Surface
                        }
                        val preservedKey = apiKey.trim().ifBlank { existing?.apiKey.orEmpty() }
                        val isLocal = SolCcSwitchStore.isLocalEndpoint(cleanUrl)
                        if (preservedKey.isBlank() && !isLocal) {
                            saveErrorMsg = "请填写 API Key（仅本机或局域网私有推理服务可留空）"
                            return@Surface
                        }
                        saveErrorMsg = null
                        val finalChatModel = chatModel.trim().ifBlank {
                            ai.sol.next.settings.SolSettingsStore.defaultModelForBaseUrl(cleanUrl)
                        }
                        val saved = app.ccSwitch.upsertProfile(
                            id = existing?.id,
                            name = name.ifBlank { kind.uppercase() },
                            kind = kind,
                            category = "all",
                            baseUrl = cleanUrl,
                            protocol = protocol,
                            apiKey = preservedKey,
                            chatModel = finalChatModel,
                            imageModel = imageModel,
                            videoModel = videoModel,
                            activateFor = "chat",
                        )
                        // Keep Settings custom profile mirror in sync when editing a `settings_*` route!
                        if (existing?.id?.startsWith("settings_") == true) {
                            val settingsProfileId = existing.id.removePrefix("settings_")
                            app.settings.updateCustomModelProfile(
                                profileId = settingsProfileId,
                                displayName = saved.name,
                                baseUrl = saved.baseUrl,
                                modelId = saved.chatModel,
                                apiKey = saved.apiKey,
                                protocol = saved.protocol,
                                activateNow = true,
                            )
                        }
                        onSaved("✓ 已保存并启用线路「${saved.name}」")
                    },
                    shape = RoundedCornerShape(16.dp),
                    color = ed.obsidianBg,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Box(Modifier.padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                        Text(
                            text = solTr("保存并设为当前主线路", "Save & Set Primary Route"),
                            style = SolType.Body.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                            color = ed.obsidianFg,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StudioMiniToolButton(
    label: String,
    bg: Color,
    fg: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = bg,
        modifier = modifier,
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun BadgeTag(
    text: String,
    active: Boolean,
    ed: OrbitEditorialPalette,
    palette: OrbitPalette,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (active) ed.obsidianBg else ed.segmentTrack,
    ) {
        Text(
            text = text,
            style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal),
            color = if (active) ed.obsidianFg else palette.ink2,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun SlotSummaryRow(
    title: String,
    providerName: String,
    modelId: String,
    palette: OrbitPalette,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = SolType.Body.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                color = palette.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = providerName,
                style = SolType.Micro.copy(fontSize = 11.5.sp),
                color = palette.ink3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = modelId,
            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
            color = palette.ink2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 150.dp),
        )
    }
}

private fun stripMarkdownMarkersForPlainDisplay(raw: String): String {
    if (raw.isBlank()) return raw
    return raw.lineSequence()
        .mapNotNull { line ->
            val trimmed = line.trim()
            // Drop pure markdown table divider lines like |---|---| or | :---: | --- |
            if (trimmed.startsWith("|") && trimmed.endsWith("|") &&
                trimmed.replace("|", "").replace("-", "").replace(":", "").isBlank()
            ) {
                return@mapNotNull null
            }
            var cleaned = line
                .replace(Regex("^\\s{0,3}#{1,6}\\s+"), "")
                .replace("**", "")
                .replace("__", "")
                .replace("`", "")
            val t = cleaned.trim()
            if (t.startsWith("|") && t.endsWith("|")) {
                cleaned = t.trim('|')
                    .split('|')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .joinToString(" · ")
            }
            cleaned
        }
        .joinToString("\n")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()
}

@Composable
private fun StudioLabeledField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    secret: Boolean = false,
    palette: OrbitPalette,
    hairline: Color,
) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(
            text = label,
            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
            color = palette.ink2,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(13.dp))
                .background(if (palette.isDark) Color(0xFF171B24) else Color(0xFFF3F5F8))
                .border(0.7.dp, hairline, RoundedCornerShape(13.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                textStyle = SolType.Body.copy(fontSize = 13.5.sp, color = palette.ink),
                cursorBrush = SolidColor(palette.ink),
                modifier = Modifier.fillMaxWidth(),
                decorationBox = { inner ->
                    if (value.isEmpty()) {
                        Text(
                            text = placeholder,
                            style = SolType.Body.copy(fontSize = 13.sp),
                            color = palette.ink3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    inner()
                },
            )
        }
    }
}
