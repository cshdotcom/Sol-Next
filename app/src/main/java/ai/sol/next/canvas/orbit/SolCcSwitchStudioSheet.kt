/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.superapp.SolCcSwitchStore
import ai.sol.next.superapp.SolJevBrowserEngine
import ai.sol.next.ui.theme.SolType
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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

    var activeTab by remember { mutableIntStateOf(initialTab.coerceIn(0, 2)) }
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
            .clickable(enabled = false) {},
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
                        text = "CC-Switch 手机版 · 模型中枢",
                        style = SolType.Title.copy(fontSize = 17.5.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                        maxLines = 1,
                    )
                    Text(
                        text = "纯自研多线路故障转移 · 本地模型自动发现 · JEV 浏览器引擎",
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
                            text = "+ 添加线路",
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
                    labels = listOf("线路矩阵", "JEV 浏览器", "多模态槽位"),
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
                        // ── ¥5.00 Official Charity Trial Quota Hero Banner ──
                        Surface(
                            onClick = { trialSheetOpen = true },
                            shape = RoundedCornerShape(18.dp),
                            color = if (trialState.signedIn) palette.greenSoft else palette.blueContainer,
                            border = BorderStroke(0.8.dp, if (trialState.signedIn) palette.green.copy(alpha = 0.35f) else palette.blue.copy(alpha = 0.35f)),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = if (trialState.signedIn) {
                                            "¥5.00 公益体验额度已激活 · 剩 ¥${trialState.remainingYuan}"
                                        } else {
                                            "新用户免费领 ¥5.00 公益体验额度"
                                        },
                                        style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                        color = if (trialState.signedIn) palette.green else palette.onBlueContainer,
                                    )
                                    Text(
                                        text = "官方 DeepSeek 试用通道 · 硬件防刷认证 · 点击查看余额或领取",
                                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                                        color = palette.ink2,
                                    )
                                }
                                Surface(
                                    shape = CircleShape,
                                    color = if (trialState.signedIn) palette.green else palette.blue,
                                ) {
                                    Text(
                                        text = if (trialState.signedIn) "查看余额" else "立即领取",
                                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                        color = Color.White,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    )
                                }
                            }
                        }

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
                                            text = "智能路由与高可用故障转移",
                                            style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                                            color = palette.ink,
                                        )
                                        Text(
                                            text = "主线路限流或超时时自动无缝切换备用线路",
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
                                        "failover" to "故障转移",
                                        "direct" to "单线直连",
                                        "aggregation" to "多线聚合",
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
                                label = "🔍 扫本地模型",
                                bg = ed.segmentTrack,
                                fg = palette.ink,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    scope.launch {
                                        busyMessage = "正在并发探测本机与局域网私有模型服务…"
                                        val (cnt, msg) = app.ccSwitch.scanLocalModelEndpoints()
                                        busyMessage = ""
                                        benchmarkReport = msg
                                        onToast(if (cnt > 0) "✓ 发现 $cnt 个本地模型接口" else "未发现运行中的本地模型")
                                    }
                                },
                            )
                            StudioMiniToolButton(
                                label = "⚡ 全线路测速",
                                bg = ed.segmentTrack,
                                fg = palette.ink,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    scope.launch {
                                        busyMessage = "正在并发测量已配置线路的首包延迟 (TTFT)…"
                                        benchmarkReport = app.ccSwitch.benchmarkAllConfigured()
                                        busyMessage = ""
                                        onToast("✓ 全线路测速完成")
                                    }
                                },
                            )
                            StudioMiniToolButton(
                                label = "⬇ 链接导入",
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
                                            text = "探测 / 测速结果",
                                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                            color = palette.ink,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            text = "收起",
                                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                                            color = palette.ink3,
                                            modifier = Modifier.clickable { benchmarkReport = "" },
                                        )
                                    }
                                    Text(
                                        text = benchmarkReport,
                                        style = SolType.Micro.copy(fontSize = 11.5.sp),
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
                                    app.ccSwitch.activateProfile(pv.id, "chat")
                                    onToast("✓ 已切换主对话线路至「${pv.name}」")
                                },
                                onActivateAll = {
                                    app.ccSwitch.activateProfile(pv.id, "all")
                                    onToast("✓ 已将「${pv.name}」设为全模态默认线路")
                                },
                                onTestSync = {
                                    scope.launch {
                                        busyMessage = "正在测速并拉取「${pv.name}」模型列表…"
                                        val (ok, msg) = app.ccSwitch.testAndSyncProfile(pv.id)
                                        busyMessage = ""
                                        onToast(if (ok) "✓ $msg" else msg)
                                    }
                                },
                                onEdit = { if (fullProfile != null) editingProfile = fullProfile },
                                onDelete = {
                                    if (app.ccSwitch.deleteProfile(pv.id)) {
                                        onToast("已删除「${pv.name}」")
                                    } else {
                                        onToast("内置商业中转预设不可删除")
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
                                            text = "JEV System-1 浏览器极速模型",
                                            style = SolType.Title.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                                            color = palette.ink,
                                        )
                                        Text(
                                            text = "基于 jev-browser 范式转写：结构化索引表 [1..40] → 单轮离散决策（CLICK / TYPE_TEXT / SCROLL / DONE）+ Sentinel 支付锁",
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
                                    text = "模型版本",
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
                                    label = "自定义 JEV 模型 ID",
                                    value = jevModel,
                                    onValueChange = { jevModel = it },
                                    placeholder = SolJevBrowserEngine.DEFAULT_MODEL,
                                    palette = palette,
                                    hairline = hairline,
                                )

                                StudioLabeledField(
                                    label = "System One 接口地址（支持自建代理/中转）",
                                    value = jevUrl,
                                    onValueChange = { jevUrl = it },
                                    placeholder = SolJevBrowserEngine.DEFAULT_ENDPOINT,
                                    palette = palette,
                                    hairline = hairline,
                                )

                                StudioLabeledField(
                                    label = if (jevHasSavedKey) "JEV API Key（已加密保存，留空保持不变）" else "JEV API Key（AES-256-GCM 硬件加密存储）",
                                    value = jevApiKey,
                                    onValueChange = { jevApiKey = it },
                                    placeholder = if (jevHasSavedKey) "••••••••（已配置）" else "ts_xxxx 或自定义网关 Key",
                                    secret = true,
                                    palette = palette,
                                    hairline = hairline,
                                )

                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = "单任务最大决策步数：$jevMaxSteps 步",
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
                                                onToast("✓ JEV 浏览器模型配置已保存")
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
                                                text = "保存 JEV 配置",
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
                                                text = "⚡ 打开内置浏览器",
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
                            Triple("image", "🎨 图像生成模型（AI 生图 / 小红书抖音配图）", ccState.activeImageProfileId),
                            Triple("video", "🎬 视频生成模型（AI 生视频 / 抖音小红书短视频）", ccState.activeVideoProfileId),
                            Triple("chat", "对话与深度推理", ccState.activeChatProfileId),
                            Triple("agent", "任务执行内核 (0.3 Agent)", ccState.activeAgentProfileId),
                            Triple("vision", "视觉识别与抖音/视频截图裁切", ccState.activeVisionProfileId),
                            Triple("voice", "实时语音同传与主播互动", ccState.activeVoiceProfileId),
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
                                    text = "生图 / 生视频与全模块独立模型槽位",
                                    style = SolType.Title.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.ink,
                                )
                                Text(
                                    text = "支持 OpenAI (GPT-Image-1 / Sora 2)、Google (Gemini Flash Image / Imagen / Veo 3)、通义万相 (Wanx/Wan2.1)、火山方舟 (即梦 Seedream / Seedance)、智谱 (CogView / CogVideoX)、硅基流动 (Kolors) 及标准兼容中转线路；生成的图与视频可直接对话内查看播放并一键分享。",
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
                                                        text = "应用",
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
                                                            scope.launch {
                                                                testingMediaKind = modKey
                                                                busyMessage = if (modKey == "image") "正在测试生图模型（$modelOverrideDraft）…" else "正在测试生视频模型（$modelOverrideDraft）…"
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
                                    text = "聚合统计与路由观测",
                                    style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.ink,
                                )
                                Text(
                                    text = app.ccSwitch.usageSummaryText(),
                                    style = SolType.Micro.copy(fontSize = 12.sp),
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
                        .clickable(enabled = false) {},
                ) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            text = "导入 ccswitch:// 链接或 JSON 备份",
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
                                    Text("取消", style = SolType.Micro, color = palette.ink)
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
                                    Text("立即导入", style = SolType.Micro.copy(fontWeight = FontWeight.SemiBold), color = ed.obsidianFg)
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
                    Surface(shape = CircleShape, color = Color(0x1A10B981)) {
                        Text(
                            text = "${pv.lastTtftMs} ms",
                            style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                            color = Color(0xFF059669),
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
                    StudioMiniToolButton("删", Color(0x16EF4444), Color(0xFFDC2626), Modifier.weight(0.5f), onDelete)
                }
            }
        }
    }
}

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
    var fetchedModels by remember(existing?.id) { mutableStateOf(existing?.cachedModels.orEmpty()) }

    val presets = listOf(
        Triple("标准中转", "newapi", "https://api.openai.com/v1"),
        Triple("聚合中转", "sub2api", "https://api.openai.com/v1"),
        Triple("OpenAI", "openai", "https://api.openai.com/v1"),
        Triple("Gemini", "gemini", "https://generativelanguage.googleapis.com/v1beta/openai"),
        Triple("通义万相", "qwen", "https://dashscope.aliyuncs.com/compatible-mode/v1"),
        Triple("火山即梦", "doubao", "https://ark.cn-beijing.volces.com/api/v3"),
        Triple("硅基流动", "siliconflow", "https://api.siliconflow.cn/v1"),
        Triple("智谱清言", "zhipu", "https://open.bigmodel.cn/api/paas/v4"),
        Triple("DeepSeek", "deepseek", "https://api.deepseek.com/v1"),
        Triple("Anthropic", "anthropic", "https://api.anthropic.com/v1"),
        Triple("本机模型服务", "ollama", "http://127.0.0.1:11434/v1"),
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
                .clickable(enabled = false) {},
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
                        text = if (existing == null) "添加 CC-Switch 线路" else "编辑「${existing.name}」",
                        style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "取消",
                        style = SolType.Micro.copy(fontSize = 13.sp),
                        color = palette.ink3,
                        modifier = Modifier.clickable(onClick = onDismiss),
                    )
                }

                // Quick Preset Chips
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                ) {
                    presets.forEach { (pLabel, pKind, pUrl) ->
                        val sel = kind == pKind
                        Surface(
                            onClick = {
                                kind = pKind
                                if (name.isBlank() || presets.any { it.first == name }) name = pLabel
                                baseUrl = pUrl
                                protocol = when (pKind) {
                                    "anthropic" -> "anthropic"
                                    "gemini" -> "openai"
                                    else -> pKind.takeIf { it in setOf("newapi", "sub2api") } ?: "openai"
                                }
                            },
                            shape = CircleShape,
                            color = if (sel) ed.obsidianBg else ed.segmentTrack,
                        ) {
                            Text(
                                text = pLabel,
                                style = SolType.Micro.copy(fontSize = 11.5.sp),
                                color = if (sel) ed.obsidianFg else palette.ink,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }

                StudioLabeledField("线路名称", name, { name = it }, "例如：我的标准中转线路", palette = palette, hairline = hairline)
                StudioLabeledField("接口 Base URL", baseUrl, { baseUrl = it }, "https://.../v1", palette = palette, hairline = hairline)
                StudioLabeledField(
                    label = if (existing?.apiKey?.isNotBlank() == true) "API Key（留空保留原密钥）" else "API Key（本机私有服务可留空）",
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    placeholder = "sk-...",
                    secret = true,
                    palette = palette,
                    hairline = hairline,
                )

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        StudioLabeledField("主对话/任务模型", chatModel, { chatModel = it }, "deepseek-chat / gpt-5 / claude-sonnet-4", palette = palette, hairline = hairline)
                    }
                    Surface(
                        onClick = {
                            if (fetchingModels) return@Surface
                            scope.launch {
                                fetchingModels = true
                                val res = withContext(Dispatchers.IO) {
                                    SolProviderGateway.fetchGatewayModels(
                                        baseUrl = baseUrl,
                                        apiKey = apiKey.ifBlank { existing?.apiKey.orEmpty() },
                                        protocol = protocol,
                                    )
                                }
                                fetchingModels = false
                                if (res.ok && res.models.isNotEmpty()) {
                                    fetchedModels = res.models
                                    if (chatModel.isBlank()) chatModel = res.models.first()
                                }
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        color = ed.segmentTrack,
                        modifier = Modifier.padding(top = 18.dp),
                    ) {
                        Text(
                            text = if (fetchingModels) "拉取中…" else "拉取模型",
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                            color = palette.ink,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                        )
                    }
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
                        StudioLabeledField("生图模型（可选）", imageModel, { imageModel = it }, "gpt-image-1 / flux", palette = palette, hairline = hairline)
                    }
                    Box(Modifier.weight(1f)) {
                        StudioLabeledField("生视频模型（可选）", videoModel, { videoModel = it }, "sora-2 / veo-3", palette = palette, hairline = hairline)
                    }
                }

                Surface(
                    onClick = {
                        val preservedKey = apiKey.trim().ifBlank { existing?.apiKey.orEmpty() }
                        val saved = app.ccSwitch.upsertProfile(
                            id = existing?.id,
                            name = name.ifBlank { kind.uppercase() },
                            kind = kind,
                            category = "all",
                            baseUrl = baseUrl,
                            protocol = protocol,
                            apiKey = preservedKey,
                            chatModel = chatModel,
                            imageModel = imageModel,
                            videoModel = videoModel,
                            activateFor = "chat",
                        )
                        onSaved("✓ 已保存并启用线路「${saved.name}」")
                    },
                    shape = RoundedCornerShape(16.dp),
                    color = ed.obsidianBg,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Box(Modifier.padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                        Text(
                            text = "保存并设为当前主线路",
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
            )
            Text(
                text = providerName,
                style = SolType.Micro.copy(fontSize = 11.5.sp),
                color = palette.ink3,
            )
        }
        Text(
            text = modelId,
            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
            color = palette.ink2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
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
