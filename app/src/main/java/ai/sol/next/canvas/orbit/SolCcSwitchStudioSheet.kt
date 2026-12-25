/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.auth.SolTrialGatewayClient
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolZeroBlindspotLocalizer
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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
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
 *  - Routing modes (Failover / Direct / Aggregation), local-model discovery and parallel catalog checks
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
    setup: Boolean = false,
    voiceFirst: Boolean = false,
    activeChatModel: String = "",
    onFinishSetup: () -> Unit = {},
) {
    val ed = rememberOrbitEditorialPalette(palette.isDark)
    val scope = rememberCoroutineScope()
    val ccState by app.ccSwitch.state.collectAsState()
    val managedChoice by app.managedModelChoice.collectAsState()
    val selectedService = managedChoice?.takeIf { it.isCurrent(app) }
    val serviceName = ai.sol.next.auth.SolModelServiceProtocol.DISPLAY_MODEL
    val publicView = remember(ccState) { app.ccSwitch.toPublicView() }
    val language = LocalSolLanguage.current
    fun message(zh: String, en: String) = SolZeroBlindspotLocalizer.tr(language, zh, en)
    val trialName = solTr("DeepSeek 体验", "DeepSeek Trial")
    fun providerName(id: String, name: String) =
        if (id == SolTrialGatewayClient.TRIAL_PROFILE_ID) trialName else name
    fun safeReport(value: String) = ccState.profiles.fold(value) { text, profile ->
        if (profile.apiKey.isBlank()) text else text.replace(profile.apiKey, "••••")
    }

    // The mobile edition uses the current conversation's Codex browser. The
    // legacy JEV engine and its credentials belong only to other editions.
    val mobile = BuildConfig.SOL_CODEX_MOBILE
    var activeTab by remember(initialTab) {
        mutableIntStateOf(if (mobile && initialTab == 1) 0 else initialTab.coerceIn(0, 2))
    }
    var showVoice by remember(voiceFirst){mutableStateOf(voiceFirst)}
    var busyMessage by remember { mutableStateOf("") }
    var benchmarkReport by remember { mutableStateOf("") }
    var editingProfile by remember { mutableStateOf<SolCcSwitchStore.ProviderProfile?>(null) }
    var editingFor by remember { mutableStateOf("") }
    fun editRoute(profile: SolCcSwitchStore.ProviderProfile?, slot: String = "") {
        if (profile == null || profile.id == SolTrialGatewayClient.TRIAL_PROFILE_ID) return
        // Do not copy an automatic per-task projection into the editable profile.
        val saved = ccState.profiles.firstOrNull { it.id == profile.id } ?: return
        editingFor = slot
        editingProfile = saved
    }
    var addingNewProfile by remember { mutableStateOf(false) }
    var importDialogOpen by remember { mutableStateOf(false) }
    var importDraft by remember { mutableStateOf("") }
    var trialSheetOpen by remember { mutableStateOf(false) }
    var deleteProfile by remember { mutableStateOf<SolCcSwitchStore.PublicProfileView?>(null) }
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    val imeOpen by remember(ime, density) { derivedStateOf { ime.getBottom(density) > 0 } }
    val focus = LocalFocusManager.current
    val solBackLabel = solTr("返回", "Back")
    val overlayOpen = editingProfile != null || addingNewProfile || importDialogOpen || trialSheetOpen || deleteProfile != null
    fun closeImport() {
        focus.clearFocus(force = true)
        importDraft = ""
        importDialogOpen = false
    }

    BackHandler(enabled = true) {
        focus.clearFocus(force = true)
        when {
            editingProfile != null || addingNewProfile -> {
                editingProfile = null
                addingNewProfile = false
            }
            importDialogOpen -> closeImport()
            deleteProfile != null -> deleteProfile = null
            trialSheetOpen -> trialSheetOpen = false
            else -> onDismiss()
        }
    }

    val canvasBg = if (palette.isDark) Color(0xFF141414) else Color.White
    val cardBg = if (palette.isDark) Color(0xFF202020) else Color(0xFFF8F8F8)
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
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    onClick = onDismiss,
                    shape = CircleShape,
                    color = ed.segmentTrack,
                    modifier = Modifier.size(48.dp).semantics { contentDescription = solBackLabel },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        OrbitIcon(OrbitIconKind.CHAT_BACK, palette.ink, 18.dp)
                    }
                }
                Text(
                    text = solTr("模型设置", "Models"),
                    style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                    modifier = Modifier.weight(1f),
                )
                if (activeTab == 0) {
                    Surface(
                        onClick = { addingNewProfile = true },
                        shape = CircleShape,
                        color = ed.obsidianBg,
                    ) {
                        Text(
                            text = solTr("添加模型配置", "Add profile"),
                            style = SolType.Body.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                            color = ed.obsidianFg,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                        )
                    }
                }
            }

            if (setup && !imeOpen) {
                OrbitOnboardingStepHeader(palette, 3, Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                if (mobile && activeTab == 0) {
                    TextButton(onClick = { showVoice=true; activeTab=2 }) {
                        Text(solTr("配置实时语音模型（可选）","Set up realtime voice (optional)"),
                            color=palette.blue,style=SolType.Caption)
                    }
                }
            }
            Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                OrbitObsidianSegmentBar(
                    palette = palette,
                    labels = if (mobile) listOf(solTr("模型配置", "Profiles"), solTr("按用途", "By task")) else listOf(
                        solTr("模型配置", "Profiles"),
                        solTr("浏览器", "Browser"),
                        solTr("按用途", "By task"),
                    ),
                    selectedIndex = if (mobile && activeTab == 2) 1 else activeTab,
                    onSelect = { focus.clearFocus(force = true); activeTab = if (mobile && it == 1) 2 else it },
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

            if (activeTab == 0) {
                // Scope the account check to the tab. Recycling rows must not repeat a request.
                val serviceCard = if (mobile) rememberModelServiceCard(app, palette, app::selectManagedModel) else null
                val profilesById = remember(ccState.profiles) { ccState.profiles.associateBy { it.id } }
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item(key = "controls", contentType = "controls") {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (mobile) {
                                serviceCard?.invoke()
                                SolCommunityCard(app, palette)
                                // Always offer a way out, even when the status service is offline.
                                if (selectedService != null) {
                                    androidx.compose.material3.OutlinedButton(
                                        onClick = { app.clearManagedModel(selectedService) },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(solTr("切回自有模型", "Switch back to my own model"))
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
                                                text = solTr("自动切换备用模型", "Use a backup model"),
                                                style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                                                color = palette.ink,
                                            )
                                            Text(
                                                text = if (selectedService != null)
                                                    solTr("仅适用于自有配置。codex go 模型服务不会自动切换到自有模型。", "Only applies to your own profiles. The codex go model service never switches to them automatically.")
                                                else solTr("自有模型限流或超时时，尝试其他可用配置。", "Try another profile if your model times out or reaches its rate limit."),
                                                style = SolType.Micro.copy(fontSize = 11.5.sp),
                                                color = palette.ink3,
                                            )
                                        }
                                        Switch(
                                            checked = ccState.failoverEnabled,
                                            onCheckedChange = { app.ccSwitch.setFailoverEnabled(it) },
                                        )
                                    }
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        listOf(
                                            "failover" to solTr("自动备用", "Failover"),
                                            "direct" to solTr("仅当前配置", "Direct"),
                                            "aggregation" to solTr("聚合模型", "Aggregate"),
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
                                    label = solTr("查找本地模型", "Find local models"),
                                    bg = ed.segmentTrack,
                                    fg = palette.ink,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        scope.launch {
                                            busyMessage = message("正在查找本机和局域网模型…", "Looking for models on this device and local network…")
                                            val (cnt, msg) = app.ccSwitch.scanLocalModelEndpoints()
                                            busyMessage = ""
                                            benchmarkReport = safeReport(msg)
                                            onToast(if (cnt > 0) message("找到 $cnt 个本地服务", "Local services found · $cnt") else message("未找到本地模型", "No local models found"))
                                        }
                                    },
                                )
                                StudioMiniToolButton(
                                    label = solTr("测试速度", "Test speed"),
                                    bg = ed.segmentTrack,
                                    fg = palette.ink,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        scope.launch {
                                            busyMessage = message("正在测试各配置的模型列表响应时间…", "Checking model list response times…")
                                            benchmarkReport = safeReport(app.ccSwitch.benchmarkAllConfigured())
                                            busyMessage = ""
                                            onToast(message("测速完成", "Speed test complete"))
                                        }
                                    },
                                )
                                StudioMiniToolButton(
                                    label = solTr("导入配置", "Import"),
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
                                                text = solTr("检测结果", "Results"),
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

                        }
                    }
                    items(publicView.profiles, key = { "provider:" + it.id }, contentType = { "provider" }) { profile ->
                        val pv = if (profile.id == SolTrialGatewayClient.TRIAL_PROFILE_ID) profile.copy(name = trialName) else profile
                        val fullProfile = profilesById[pv.id]
                        CcSwitchProviderCard(
                            pv = if (selectedService == null) pv else pv.copy(isActiveChat = false),
                            palette = palette,
                            ed = ed,
                            cardBg = cardBg,
                            hairline = hairline,
                            onActivateChat = {
                                val configured = fullProfile != null && fullProfile.chatModel.isNotBlank() &&
                                    app.ccSwitch.isProfileConfigured(fullProfile) &&
                                    !isPlaceholderOrTemplateUrl(fullProfile.baseUrl)
                                if (!configured) {
                                    onToast(message("请先设置接口、所需密钥和对话模型。", "Set up the endpoint, any required key and a chat model first."))
                                    editRoute(fullProfile, "chat")
                                } else {
                                    if (app.ccSwitch.activateProfile(pv.id, "chat") != null)
                                        selectedService?.let(app::clearManagedModel)
                                    onToast(message("对话已使用「${pv.name}」", "Chat now uses ${pv.name}"))
                                }
                            },
                            onActivateAll = {
                                val configured = fullProfile != null && fullProfile.chatModel.isNotBlank() &&
                                    app.ccSwitch.isProfileConfigured(fullProfile) &&
                                    !isPlaceholderOrTemplateUrl(fullProfile.baseUrl)
                                if (!configured) {
                                    onToast(message("请先完成「${pv.name}」的模型配置。", "Finish setting up ${pv.name} first."))
                                    editRoute(fullProfile)
                                } else {
                                    if (app.ccSwitch.activateProfile(pv.id, "all") != null)
                                        selectedService?.let(app::clearManagedModel)
                                    onToast(message("已将「${pv.name}」设为所有用途的默认配置", "${pv.name} is the default for all tasks"))
                                }
                            },
                            onTestSync = {
                                scope.launch {
                                    busyMessage = message("正在测试并同步「${pv.name}」…", "Testing and syncing ${pv.name}…")
                                    val (ok, msg) = app.ccSwitch.testAndSyncProfile(pv.id)
                                    busyMessage = ""
                                    onToast(safeReport(if (ok && !msg.startsWith("✓")) "✓ $msg" else msg))
                                }
                            },
                            onEdit = { editRoute(fullProfile) },
                            onDelete = { if (pv.id != SolTrialGatewayClient.TRIAL_PROFILE_ID) deleteProfile = pv },
                        )
                    }
                }
            } else {
                val contentScroll = androidx.compose.runtime.key(activeTab) { rememberScrollState() }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(contentScroll)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    when (activeTab) {
                    1 -> if (!mobile) {
                        // JEV-Browser state
                        val initialJev = remember { app.jevBrowser.currentConfig() }
                        var jevEnabled by remember { mutableStateOf(initialJev.enabled) }
                        var jevUrl by remember { mutableStateOf(displayCcEndpoint(initialJev.endpointUrl)) }
                        var jevSavedOrigin by remember { mutableStateOf(ccOrigin(initialJev.endpointUrl)) }
                        var jevModel by remember { mutableStateOf(initialJev.model) }
                        var jevApiKey by remember { mutableStateOf("") }
                        var jevHasSavedKey by remember { mutableStateOf(initialJev.apiKey.isNotBlank()) }
                        var jevMaxSteps by remember { mutableIntStateOf(initialJev.maxSteps) }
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
                                    onValueChange = { next ->
                                        if (ccOrigin(next) != ccOrigin(jevUrl)) jevApiKey = ""
                                        jevUrl = next
                                    },
                                    placeholder = SolJevBrowserEngine.DEFAULT_ENDPOINT,
                                    palette = palette,
                                    hairline = hairline,
                                )

                                StudioLabeledField(
                                    label = when {
                                        jevHasSavedKey && jevSavedOrigin != ccOrigin(jevUrl) -> solTr("地址已更改，请重新输入 API Key", "Enter a new API key for this endpoint")
                                        jevHasSavedKey -> solTr("API Key（留空保持不变）", "API Key (leave blank to keep)")
                                        else -> "API Key"
                                    },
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
                                            if (!validCcEndpoint(jevUrl)) {
                                                onToast("请填写有效的浏览器模型接口地址")
                                                return@Surface
                                            }
                                            if (jevHasSavedKey && jevSavedOrigin != ccOrigin(jevUrl) && jevApiKey.isBlank()) {
                                                onToast("接口已变更，请重新输入 API Key")
                                                return@Surface
                                            }
                                            val (ok, msg) = app.jevBrowser.updateConfig(
                                                enabled = jevEnabled,
                                                endpointUrl = jevUrl,
                                                apiKey = jevApiKey.takeIf { it.isNotBlank() },
                                                model = jevModel,
                                                maxSteps = jevMaxSteps,
                                            )
                                            if (ok) {
                                                jevSavedOrigin = ccOrigin(jevUrl)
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
                                            if (!setup) onDismiss()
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
                        // ── Interactive 6-Module Multi-Modal Slot Assignment Matrix ──
                        val moduleDefs = listOf(
                            Triple("image", solTr("生图", "Image"), ccState.activeImageProfileId),
                            Triple("video", solTr("视频", "Video"), ccState.activeVideoProfileId),
                            Triple("chat", solTr("对话", "Chat"), ccState.activeChatProfileId),
                            Triple("agent", solTr("智能体", "Agent"), ccState.activeAgentProfileId),
                            Triple("vision", solTr("视觉", "Vision"), ccState.activeVisionProfileId),
                            Triple("voice", solTr("语音", "Voice"), ccState.activeVoiceProfileId),
                        ).sortedBy { if (showVoice && it.first == "voice") 0 else 1 }
                        var editingModule by remember(showVoice) { mutableStateOf<String?>(if (showVoice) "voice" else "image") }

                        var testingMediaKind by remember { mutableStateOf<String?>(null) }

                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = cardBg,
                            border = BorderStroke(0.7.dp, hairline),
                        ) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(
                                    text = solTr("按用途指定模型", "Models by task"),
                                    style = SolType.Title.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.ink,
                                )
                                val singleAuto = remember(ccState) { SolCcSwitchStore.singleAutoUniversalProfile(ccState) }
                                Text(
                                    text = if (singleAuto != null) {
                                        solTr(
                                            "当前只有一个模型，六项用途中未单独指定的用途会自动使用它。添加第二个模型后自动分配暂停，删回一个时恢复。",
                                            "One model covers all six tasks unless you choose an override. Adding another profile pauses sharing. Returning to one restores it.",
                                        )
                                    } else {
                                        solTr(
                                            "为每种用途选择配置。修改模型 ID 后，点「应用」。",
                                            "Choose a profile for each task. Tap Apply after changing a model ID.",
                                        )
                                    },
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                                    color = palette.ink3,
                                )
                                moduleDefs.forEachIndexed { idx, (modKey, modTitle, activePid) ->
                                    val explicitAssigned = ccState.profiles.firstOrNull { it.id == activePid }
                                    val effectiveAssigned = SolCcSwitchStore.resolveExplicitOrSingleAutoModule(ccState, modKey)
                                    val assigned = effectiveAssigned ?: explicitAssigned
                                    val serviceChat = modKey == "chat" && selectedService != null
                                    val managed = serviceChat || assigned?.id == SolTrialGatewayClient.TRIAL_PROFILE_ID
                                    val currentModel = when (modKey) {
                                        "agent" -> assigned?.agentModel?.ifBlank { assigned.chatModel }
                                        "vision" -> assigned?.visionModel?.ifBlank { assigned.chatModel }
                                        "image" -> assigned?.imageModel?.ifBlank { if (singleAuto != null) SolCcSwitchStore.primaryModelId(singleAuto) else "gpt-image-1" }
                                        "video" -> assigned?.videoModel?.ifBlank { if (singleAuto != null) SolCcSwitchStore.primaryModelId(singleAuto) else "sora-2" }
                                        "voice" -> assigned?.voiceModel
                                        else -> assigned?.chatModel
                                    }.orEmpty().ifBlank { "默认" }
                                    val isExpanded = editingModule == modKey
                                    var modelOverrideDraft by remember(modKey, assigned?.id, currentModel, isExpanded) {
                                        mutableStateOf(if (currentModel == "默认") "" else currentModel)
                                    }
                                    val keyReady = app.ccSwitch.isProfileConfigured(assigned)

                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        SlotSummaryRow(
                                            modifier = Modifier.clickable {
                                                focus.clearFocus(force = true)
                                                editingModule = if (isExpanded) null else modKey
                                            },
                                            title = modTitle,
                                            providerName = when {
                                                serviceChat -> "codex go"
                                                assigned == null -> solTr("未配置", "Not set")
                                                keyReady -> providerName(assigned.id, assigned.name)
                                                else -> providerName(assigned.id, assigned.name) + " · " + solTr("未配置", "Not set")
                                            },
                                            modelId = when {
                                                serviceChat -> serviceName
                                                currentModel == "默认" -> solTr("默认", "Default")
                                                else -> currentModel
                                            } + if (isExpanded) " ▴" else " ▾",
                                            palette = palette,
                                        )
                                        if (isExpanded) {
                                            if (mobile && modKey=="voice") Text(
                                                solTr("自动共用的模型不支持语音时，手机负责转写和朗读。单独设置语音模型不会改变对话模型。","If the shared model cannot handle audio, the device handles speech. A separate voice model only affects speech."),
                                                color=palette.ink2,style=SolType.Caption)
                                            Row(
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                            ) {
                                                ccState.profiles.forEach { p ->
                                                    val sel = !serviceChat && p.id == assigned?.id
                                                    val profileName = providerName(p.id, p.name)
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
                                                                "voice" -> p.voiceModel.trim().ifBlank { if (!mobile || p.id == singleAuto?.id) targetDefaultModel else "" }
                                                                else -> targetDefaultModel
                                                            }
                                                            modelOverrideDraft = nextModel
                                                            if (serviceChat && (!app.ccSwitch.isProfileConfigured(p) || nextModel.isBlank())) {
                                                                editRoute(p, "chat")
                                                                return@Surface
                                                            }
                                                            val assignedRoute = app.ccSwitch.assignModuleSlot(modKey, p.id,
                                                                nextModel.takeIf { it.isNotBlank() && p.id != SolTrialGatewayClient.TRIAL_PROFILE_ID })
                                                            if (serviceChat && assignedRoute != null) selectedService?.let(app::clearManagedModel)
                                                            onToast(message("「$modTitle」已使用 $profileName", "$modTitle now uses $profileName"))
                                                        },
                                                        shape = CircleShape,
                                                        color = if (sel) ed.obsidianBg else ed.segmentTrack,
                                                    ) {
                                                        Text(
                                                            text = "${if (hasK) "● " else ""}$profileName",
                                                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                                                            color = if (sel) ed.obsidianFg else palette.ink,
                                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                                        )
                                                    }
                                                }
                                            }
                                            // 1-tap Popular Model Presets for Image & Video slots
                                            val quickModelPresets = when (modKey) {
                                                "voice" -> if (mobile) listOf("gpt-realtime", "gpt-realtime-mini", "gpt-4o-mini-transcribe", "gpt-4o-mini-tts") else emptyList()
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
                                            if (quickModelPresets.isNotEmpty() && !managed) {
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
                                                                    onToast(message("已切换到 $presetModel", "Switched to $presetModel"))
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
                                            if (!managed) Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                Box(Modifier.weight(1f)) {
                                                    StudioLabeledField(
                                                        label = solTr("模型 ID", "Model ID"),
                                                        value = modelOverrideDraft,
                                                        onValueChange = { modelOverrideDraft = it },
                                                        placeholder = when (modKey) {
                                                            "image" -> "gpt-image-1 / flux-pro / wanx2.1-t2i-turbo"
                                                            "video" -> "sora-2 / veo-3.0-generate-preview / cogvideox-flash"
                                                            "vision" -> "gpt-4o / gemini-2.5-flash / qwen-vl-max"
                                                            else -> solTr("输入模型 ID", "Enter model ID")
                                                        },
                                                        palette = palette,
                                                        hairline = hairline,
                                                    )
                                                }
                                                Surface(
                                                    onClick = {
                                                        val pid = assigned?.id
                                                        if (pid == null) {
                                                            onToast(message("请先选择一个配置", "Select a profile first"))
                                                            return@Surface
                                                        }
                                                        app.ccSwitch.assignModuleSlot(modKey, pid, modelOverrideDraft)
                                                        onToast(message("已保存「$modTitle」模型", "Saved the model for $modTitle"))
                                                    },
                                                    shape = RoundedCornerShape(12.dp),
                                                    color = ed.obsidianBg,
                                                    modifier = Modifier.padding(top = 18.dp),
                                                ) {
                                                    Text(
                                                        text = solTr("应用", "Apply"),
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
                                                    if (assigned != null && assigned.id != SolTrialGatewayClient.TRIAL_PROFILE_ID) {
                                                        Surface(
                                                            onClick = { editRoute(assigned, modKey) },
                                                            shape = RoundedCornerShape(10.dp),
                                                            color = ed.segmentTrack,
                                                        ) {
                                                            Text(
                                                                text = if (keyReady) solTr("编辑配置", "Edit profile") else solTr("填写 API Key", "Add API key"),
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
                                                            if (!keyReady || (!managed && trimmedOverride.isNotEmpty() && trimmedOverride != currentModel)) {
                                                                onToast(message("请先选择配置并应用模型。", "Choose a profile and apply the model first."))
                                                                return@Surface
                                                            }
                                                            scope.launch {
                                                                testingMediaKind = modKey
                                                                val testModel = trimmedOverride.ifBlank { currentModel }
                                                                busyMessage = message("正在测试 $testModel…", "Testing $testModel…")
                                                                val res = if (modKey == "image") {
                                                                    app.mediaGen.generateImage("A minimalist cozy desk with warm morning sunlight and a cup of latte, photorealistic")
                                                                } else {
                                                                    app.mediaGen.generateVideo("Calm ocean waves glowing under golden sunset light, cinematic 4k", durationSec = 5) { p ->
                                                                        busyMessage = safeReport(p)
                                                                    }
                                                                }
                                                                testingMediaKind = null
                                                                busyMessage = ""
                                                                onToast(if (res.ok) message("测试成功，已保存到相册和文件助手。", "Test complete. Saved to your gallery and files.") else safeReport(res.message))
                                                            }
                                                        },
                                                        shape = RoundedCornerShape(10.dp),
                                                        color = palette.blueContainer,
                                                    ) {
                                                        Text(
                                                            text = when {
                                                                testingMediaKind == modKey -> solTr("生成中…", "Generating…")
                                                                modKey == "image" -> solTr("测试生图", "Test image")
                                                                else -> solTr("测试视频", "Test video")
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
                                if (!mobile) {
                                    val jevCfg = app.jevBrowser.currentConfig()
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
                        }

                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = cardBg,
                            border = BorderStroke(0.7.dp, hairline),
                        ) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = solTr("自有模型用量", "Your model usage"),
                                    style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.ink,
                                )
                                Text(
                                    text = buildString {
                                        val requests = publicView.totalRequests
                                        val failovers = publicView.profiles.sumOf { it.failoverCount }
                                        val models = publicView.aggregatedModelCount
                                        append(message("模型 $models · 请求 $requests · 备用切换 $failovers", "Models $models · Requests $requests · Failovers $failovers"))
                                        publicView.profiles.filter { it.hasKey }.forEach { profile ->
                                            append("\n").append(providerName(profile.id, profile.name))
                                            if (profile.chatModel.isNotBlank()) append(" · ").append(profile.chatModel)
                                            profile.lastTtftMs?.let { append(" · ").append(it).append(" ms") }
                                            append(" · ").append(message("${profile.requestCount} 次请求", "${profile.requestCount} requests"))
                                        }
                                    },
                                    style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 18.sp),
                                    color = palette.ink2,
                                )
                            }
                        }
                    }
                }
            }
            }
            if (setup && !imeOpen && !overlayOpen) {
                val ready = activeChatModel.isNotBlank()
                HorizontalDivider(thickness = 0.5.dp, color = hairline)
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = if (ready) solTr("当前对话模型", "Chat model") + "  " +
                            (if (selectedService != null) serviceName else activeChatModel.trim())
                            else solTr("请添加或选择对话模型", "Add or choose a chat model to continue"),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 58.dp).verticalScroll(rememberScrollState()),
                        style = SolType.Body.copy(fontSize = 13.sp, lineHeight = 18.sp),
                        color = if (ready) palette.ink else palette.ink2,
                    )
                    Surface(
                        enabled = ready,
                        onClick = { if (ready) onFinishSetup() },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = if (ready) ed.obsidianBg else ed.segmentTrack,
                    ) {
                        Text(
                            text = solTr("确认并进入 codex go", "Continue to codex go"),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 14.dp),
                            textAlign = TextAlign.Center,
                            color = if (ready) ed.obsidianFg else palette.ink3,
                            style = SolType.Body.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                        )
                    }
                }
            }
        }

        deleteProfile?.let { selected ->
            val deleted = solTr("模型配置已删除", "Profile deleted")
            val failed = solTr("无法删除此配置", "This profile cannot be deleted")
            AlertDialog(
                onDismissRequest = { deleteProfile = null },
                title = { Text(solTr("删除模型配置？", "Delete profile?")) },
                text = { Text(selected.name) },
                confirmButton = {
                    TextButton(onClick = {
                        deleteProfile = null
                        onToast(if (app.ccSwitch.deleteProfile(selected.id)) deleted else failed)
                    }) { Text(solTr("删除", "Delete"), color = palette.red) }
                },
                dismissButton = {
                    TextButton(onClick = { deleteProfile = null }) { Text(solTr("取消", "Cancel")) }
                },
            )
        }

        // ── Inline Add / Edit CC-Switch Provider Overlay ──
        if (addingNewProfile || editingProfile != null) {
            CcSwitchProfileEditorOverlay(
                app = app,
                palette = palette,
                ed = ed,
                existing = editingProfile,
                initialPurpose = if (editingProfile != null) editingFor else if (setup && activeChatModel.isBlank()) "chat" else "",
                onDismiss = {
                    focus.clearFocus(force = true)
                    addingNewProfile = false
                    editingProfile = null
                },
                onSaved = { msg ->
                    focus.clearFocus(force = true)
                    addingNewProfile = false
                    editingProfile = null
                    onToast(msg)
                },
            )
        }

        // ── Inline ccswitch://v1 or JSON Import Overlay ──
        if (importDialogOpen) {
            val badAddress = solTr("请检查导入的接口地址", "Check the imported endpoint")
            val imported = solTr("已导入，请在「按用途」中选择配置", "Imported. Select the profile under By task.")
            val badFormat = solTr("无法导入，请检查链接或 JSON 格式", "Check the link or JSON format")
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x88000000))
                    .clickable { closeImport() }
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding(),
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
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            text = solTr("导入模型配置", "Import profiles"),
                            style = SolType.Title.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink,
                        )
                        StudioLabeledField(
                            label = solTr("粘贴 CC Switch 链接或导出的 JSON", "Paste a CC Switch link or exported JSON"),
                            value = importDraft,
                            onValueChange = { importDraft = it },
                            placeholder = solTr("ccswitch://v1/import?... 或 {...}", "ccswitch://v1/import?... or {...}"),
                            secret = true,
                            palette = palette,
                            hairline = hairline,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Surface(
                                onClick = { closeImport() },
                                shape = RoundedCornerShape(12.dp),
                                color = ed.segmentTrack,
                                modifier = Modifier.weight(1f),
                            ) {
                                Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                                    Text(ai.sol.next.i18n.SolLabels.show("取消"), style = SolType.Micro, color = palette.ink)
                                }
                            }
                            Surface(
                                enabled = importDraft.isNotBlank(),
                                onClick = {
                                    val raw = importDraft.trim()
                                    val deep = runCatching { SolProviderGateway.parseCcSwitchImport(raw) }.getOrNull()
                                    if (deep != null) {
                                        if (!validCcEndpoint(deep.baseUrl)) {
                                            onToast(badAddress)
                                            return@Surface
                                        }
                                        app.ccSwitch.upsertProfile(
                                            id = null,
                                            name = deep.displayName,
                                            kind = deep.protocol,
                                            category = "all",
                                            baseUrl = deep.baseUrl,
                                            protocol = SolProviderGateway.PROTO_AUTO,
                                            apiKey = deep.apiKey,
                                            chatModel = SolProviderGateway.enforceDeepSeekV41Flash(deep.modelId, deep.baseUrl),
                                            imageModel = "",
                                            videoModel = "",
                                            activateFor = "",
                                        )
                                        closeImport()
                                        onToast(imported)
                                    } else {
                                        val (ok, msg) = app.ccSwitch.importProfilesJson(raw)
                                        onToast(if (ok) msg else badFormat)
                                        if (ok) closeImport()
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                color = if (importDraft.isNotBlank()) ed.obsidianBg else ed.segmentTrack,
                                modifier = Modifier.weight(1f),
                            ) {
                                Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                                    Text(solTr("导入", "Import"), style = SolType.Micro.copy(fontWeight = FontWeight.SemiBold), color = if (importDraft.isNotBlank()) ed.obsidianFg else palette.ink3)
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
                                pv.status == "degraded" -> palette.red
                                pv.status == "ok" && pv.lastTtftMs != null -> Color(0xFF10B981)
                                pv.hasKey || pv.isLocal -> Color(0xFF3B82F6)
                                else -> Color(0xFF94A3B8)
                            },
                        ),
                )
                Text(
                    text = pv.name,
                    style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                    modifier = Modifier.weight(1f),
                )
                if (pv.status == "degraded") {
                    Text(solTr("上次测试失败", "Last test failed"), style = SolType.Micro, color = palette.red)
                } else if (pv.lastTtftMs != null) {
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
                        text = protocolLabel(SolProviderGateway.PROTO_AUTO),
                        style = SolType.Micro.copy(fontSize = 10.sp),
                        color = palette.ink3,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
            }

            Text(
                text = if (isPlaceholderOrTemplateUrl(pv.baseUrl)) solTr("请先配置接口地址", "Set up the endpoint")
                    else displayCcEndpoint(pv.baseUrl) + "  ·  " + when {
                        pv.isLocal -> solTr("本地服务", "Local service")
                        pv.hasKey -> solTr("已保存密钥", "Key saved")
                        else -> solTr("未填密钥", "No API key")
                    },
                style = SolType.Micro.copy(fontSize = 11.5.sp),
                color = palette.ink3,
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                if (pv.chatModel.isNotBlank()) {
                    BadgeTag(solTr("对话", "Chat") + " · " + pv.chatModel, pv.isActiveChat, ed, palette)
                }
                if (pv.imageModel.isNotBlank()) {
                    BadgeTag(solTr("生图", "Image") + " · " + pv.imageModel, pv.isActiveImage, ed, palette)
                }
                if (pv.videoModel.isNotBlank()) {
                    BadgeTag(solTr("视频", "Video") + " · " + pv.videoModel, pv.isActiveVideo, ed, palette)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!pv.isActiveChat || !pv.hasKey || pv.chatModel.isBlank()) {
                    StudioMiniToolButton(solTr("用于对话", "Use for chat"), ed.obsidianBg, ed.obsidianFg, Modifier.weight(1f), onActivateChat)
                } else {
                    StudioMiniToolButton(solTr("用于全部", "Use for all"), ed.segmentTrack, palette.ink, Modifier.weight(1f), onActivateAll)
                }
                StudioMiniToolButton(solTr("测试并同步", "Test & sync"), ed.segmentTrack, palette.ink, Modifier.weight(1f), onTestSync)
                if (pv.id != SolTrialGatewayClient.TRIAL_PROFILE_ID) {
                    StudioMiniToolButton(solTr("编辑", "Edit"), ed.segmentTrack, palette.ink, Modifier.weight(0.7f), onEdit)
                    if (!pv.builtInRelay) {
                        StudioMiniToolButton(solTr("删除", "Delete"), palette.redSoft, palette.red, Modifier.weight(0.65f), onDelete)
                    }
                }
            }
        }
    }
}

private fun ccOrigin(value: String): String? {
    val url = SolProviderGateway.normalizeGatewayBaseUrl(value).toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
    return "${url.scheme}://${url.host}:${url.port}"
}

private fun validCcEndpoint(value: String): Boolean =
    ccOrigin(value) != null && !isPlaceholderOrTemplateUrl(value)

private fun displayCcEndpoint(value: String): String {
    if (isPlaceholderOrTemplateUrl(value)) return ""
    val parsed = value.toHttpUrlOrNull() ?: return value.substringBefore('?').substringBefore('#').substringAfterLast('@')
    return parsed.newBuilder().username("").password("").query(null).fragment(null).build().toString()
}

@Composable
private fun protocolLabel(value: String): String = when (SolProviderGateway.normalizeProtocol(value)) {
    SolProviderGateway.PROTO_OPENAI_RESPONSES -> "Responses"
    SolProviderGateway.PROTO_OPENAI -> "Chat Completions"
    SolProviderGateway.PROTO_ANTHROPIC -> "Anthropic"
    SolProviderGateway.PROTO_GEMINI -> "Gemini"
    SolProviderGateway.PROTO_SUB2API -> "Sub2API"
    SolProviderGateway.PROTO_NEWAPI -> "New API"
    else -> solTr("自动识别", "Auto")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CcProtocolPicker(
    value: String, baseUrl: String, chatModel: String,
    palette: OrbitPalette, ed: OrbitEditorialPalette, onChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                solTr("上游协议", "Provider protocol"),
                style = SolType.Body.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                color = palette.ink,
            )
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = ed.obsidianBg,
            ) {
                Text(
                    solTr("自动识别", "Auto"),
                    color = ed.obsidianFg,
                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                )
            }
        }
        Text(
            solTr(
                "已统一设为自动识别，自动兼容 Responses、Chat Completions、Claude、Gemini 及各类中转网关，无需手动选择。",
                "Always set to Auto. Automatically adapts to Responses, Chat Completions, Claude, Gemini, and relays.",
            ),
            style = SolType.Micro.copy(fontSize = 12.sp),
            color = palette.ink2,
        )
    }
}

private data class CcSwitchEditorPreset(
    val label: String,
    val kind: String,
    val url: String,
    val protocol: String,
    val defaultChatModel: String,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CcSwitchProfileEditorOverlay(
    app: SolNextApp,
    palette: OrbitPalette,
    ed: OrbitEditorialPalette,
    existing: SolCcSwitchStore.ProviderProfile?,
    initialPurpose: String,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by remember(existing?.id) { mutableStateOf(existing?.name ?: "") }
    var kind by remember(existing?.id) { mutableStateOf(existing?.kind ?: "newapi") }
    var baseUrl by remember(existing?.id) { mutableStateOf(existing?.baseUrl?.let(::displayCcEndpoint) ?: "https://api.openai.com/v1") }
    var protocol by remember(existing?.id) { mutableStateOf(SolProviderGateway.PROTO_AUTO) }
    var apiKey by remember(existing?.id) { mutableStateOf("") }
    var chatModel by remember(existing?.id) { mutableStateOf(existing?.chatModel ?: "") }
    var imageModel by remember(existing?.id) { mutableStateOf(existing?.imageModel ?: "") }
    var videoModel by remember(existing?.id) { mutableStateOf(existing?.videoModel ?: "") }
    var agentModel by remember(existing?.id) { mutableStateOf(existing?.agentModel.orEmpty()) }
    var visionModel by remember(existing?.id) { mutableStateOf(existing?.visionModel.orEmpty()) }
    var voiceModel by remember(existing?.id) { mutableStateOf(existing?.voiceModel.orEmpty()) }
    val purposes = listOf(
        "all" to solTr("全部用途", "All tasks"),
        "" to solTr("仅保存", "Save only"),
        "chat" to solTr("对话", "Chat"),
        "agent" to solTr("智能体", "Agent"),
        "vision" to solTr("视觉", "Vision"),
        "image" to solTr("生图", "Image"),
        "video" to solTr("视频", "Video"),
        "voice" to solTr("语音", "Voice"),
    )
    var purpose by remember(existing?.id) { mutableStateOf(initialPurpose) }
    val selectedLabel = purposes.firstOrNull { it.first == purpose }?.second ?: solTr("对话", "Chat")
    val savedMessage = if (purpose.isBlank()) solTr("配置已保存", "Profile saved")
        else solTr("已用于${selectedLabel}", "Profile set for ${selectedLabel}")
    fun modelFor(slot: String): String = when (slot) {
        "agent" -> agentModel
        "vision" -> visionModel
        "image" -> imageModel
        "video" -> videoModel
        "voice" -> voiceModel
        else -> chatModel
    }
    fun setModel(slot: String, value: String) {
        when (slot) {
            "agent" -> agentModel = value
            "vision" -> visionModel = value
            "image" -> imageModel = value
            "video" -> videoModel = value
            "voice" -> voiceModel = value
            else -> chatModel = value
        }
    }
    var fetchingModels by remember(existing?.id) { mutableStateOf(false) }
    var fetchStatusMsg by remember(existing?.id) { mutableStateOf<Pair<Boolean, String>?>(null) }
    var saveErrorMsg by remember(existing?.id) { mutableStateOf<String?>(null) }
    var fetchedModels by remember(existing?.id) { mutableStateOf(existing?.cachedModels.orEmpty()) }
    val oldOrigin = remember(existing?.id) { existing?.baseUrl?.let(::ccOrigin) }
    var selectedPreset by remember { mutableStateOf<CcSwitchEditorPreset?>(null) }
    val keyNeedsReplacement = !existing?.apiKey.isNullOrBlank() &&
        (selectedPreset != null || oldOrigin == null || ccOrigin(baseUrl) != oldOrigin)
    val language = LocalSolLanguage.current
    fun message(zh: String, en: String) = SolZeroBlindspotLocalizer.tr(language, zh, en)
    val keyWarning = solTr("服务已更改，请重新输入 API Key", "Provider changed. Enter a new API key.")
    fun resolvedKey() = apiKey.trim().ifBlank {
        if (selectedPreset == null && oldOrigin != null && ccOrigin(baseUrl) == oldOrigin) existing?.apiKey.orEmpty() else ""
    }
    fun changeEndpoint(next: String) {
        if (ccOrigin(baseUrl) != ccOrigin(next)) apiKey = ""
        baseUrl = next
        fetchedModels = emptyList()
        fetchStatusMsg = null
        saveErrorMsg = null
    }

    var presetQuery by remember { mutableStateOf("") }
    var official by remember { mutableStateOf(emptyList<CcSwitchEditorPreset>()) }
    LaunchedEffect(app) {
        if (BuildConfig.SOL_CODEX_MOBILE) {
            official = withContext(Dispatchers.IO) {
                ai.sol.next.superapp.SolCcSwitchPresets.load(app).map {
                    CcSwitchEditorPreset(it.name, it.kind, it.baseUrl, SolProviderGateway.PROTO_AUTO, it.model)
                }
            }
        }
    }
    val presets = remember(official) { (listOf(
        CcSwitchEditorPreset("标准中转", "newapi", "https://api.openai.com/v1", SolProviderGateway.PROTO_AUTO, "deepseek-flash"),
        CcSwitchEditorPreset("聚合中转", "sub2api", "https://api.openai.com/v1", SolProviderGateway.PROTO_AUTO, "claude-sonnet-4-6"),
        CcSwitchEditorPreset("OpenAI", "openai", "https://api.openai.com/v1", SolProviderGateway.PROTO_AUTO, "gpt-4o-mini"),
        CcSwitchEditorPreset("Gemini", "gemini", "https://generativelanguage.googleapis.com/v1beta/openai", SolProviderGateway.PROTO_AUTO, "gemini-2.5-flash"),
        CcSwitchEditorPreset("通义万相", "qwen", "https://dashscope.aliyuncs.com/compatible-mode/v1", SolProviderGateway.PROTO_AUTO, "qwen-plus"),
        CcSwitchEditorPreset("火山 Coding Plan", "volc_coding", "https://ark.cn-beijing.volces.com/api/coding/v3", SolProviderGateway.PROTO_AUTO, "ark-code-latest"),
        CcSwitchEditorPreset("火山 Agent Plan", "volc_agent", "https://ark.cn-beijing.volces.com/api/plan/v3", SolProviderGateway.PROTO_AUTO, "doubao-seed-2.1-pro"),
        CcSwitchEditorPreset("火山即梦", "doubao", "https://ark.cn-beijing.volces.com/api/v3", SolProviderGateway.PROTO_AUTO, "doubao-1-5-pro-32k-250115"),
        CcSwitchEditorPreset("硅基流动", "siliconflow", "https://api.siliconflow.cn/v1", SolProviderGateway.PROTO_AUTO, "deepseek-ai/DeepSeek-V3"),
        CcSwitchEditorPreset("智谱清言", "zhipu", "https://open.bigmodel.cn/api/paas/v4", SolProviderGateway.PROTO_AUTO, "glm-4.5-flash"),
        CcSwitchEditorPreset("DeepSeek V4.1 Flash", "deepseek", "https://api.deepseek.com/v1", SolProviderGateway.PROTO_AUTO, "deepseek-flash"),
        CcSwitchEditorPreset("Anthropic", "anthropic", "https://api.anthropic.com/v1", SolProviderGateway.PROTO_AUTO, "claude-sonnet-4-6"),
        CcSwitchEditorPreset("本机模型服务", "ollama", "http://127.0.0.1:11434/v1", SolProviderGateway.PROTO_AUTO, "qwen3:8b"),
    ) + official).distinctBy { preset ->
        listOf(preset.url.trimEnd('/'), preset.defaultChatModel, if (preset.url.isBlank()) preset.label else "")
    } }
    val filteredPresets = remember(presets, presetQuery) {
        val query = presetQuery.trim()
        presets.filter { p ->
            query.isBlank() || listOf(p.label, p.kind, p.url, p.protocol, p.defaultChatModel).any { it.contains(query, ignoreCase = true) }
        }
    }
    val bg = if (palette.isDark) Color(0xFF141414) else Color.White
    val hairline = if (palette.isDark) Color(0x18FFFFFF) else Color(0x14181A1F)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x99000000))
            .clickable(onClick = onDismiss)
            .statusBarsPadding(),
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
                        text = if (existing == null) solTr("添加模型配置", "Add profile") else solTr("编辑模型配置", "Edit profile"),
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

                Text(
                    solTr("保存后用于", "Use this profile for"),
                    style = SolType.Body.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    purposes.forEach { (slot, label) ->
                        Surface(
                            onClick = { purpose = slot; saveErrorMsg = null },
                            shape = RoundedCornerShape(12.dp),
                            color = if (slot == purpose) ed.obsidianBg else ed.segmentTrack,
                        ) {
                            Text(label, color = if (slot == purpose) ed.obsidianFg else palette.ink,
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp))
                        }
                    }
                }
                StudioLabeledField(
                    label = solTr("服务预设", "Provider presets") + "  ${filteredPresets.size}",
                    value = presetQuery,
                    onValueChange = { presetQuery = it },
                    placeholder = solTr("搜索名称、模型或接口地址", "Search name, model or URL"),
                    palette = palette, hairline = hairline,
                )
                if (filteredPresets.isEmpty()) {
                    Text(solTr("没有匹配的预设，可在下方手动填写", "No matches. Enter a custom profile below."),
                        style = SolType.Micro, color = palette.ink3)
                }
                val presetScroll = androidx.compose.runtime.key(presetQuery) { androidx.compose.foundation.lazy.rememberLazyListState() }
                LazyRow(state = presetScroll, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(filteredPresets.size) { index ->
                        val preset = filteredPresets[index]
                        val sel = selectedPreset == preset && baseUrl == preset.url && protocol == preset.protocol
                        Surface(
                            onClick = {
                                if (sel) return@Surface
                                apiKey = ""
                                selectedPreset = preset
                                kind = preset.kind
                                if (name.isBlank() || presets.any { it.label == name }) name = preset.label
                                changeEndpoint(preset.url)
                                protocol = SolProviderGateway.PROTO_AUTO
                                if ((purpose == "chat" || purpose == "all" || purpose.isBlank()) && (chatModel.isBlank() ||
                                        (existing == null && presets.any { it.defaultChatModel == chatModel }))) {
                                    chatModel = preset.defaultChatModel
                                }
                                saveErrorMsg = null
                                fetchStatusMsg = null
                            },
                            shape = RoundedCornerShape(12.dp),
                            color = if (sel) ed.obsidianBg else ed.segmentTrack,
                        ) {
                            Column(Modifier.widthIn(max = 230.dp).padding(horizontal = 12.dp, vertical = 8.dp)) {
                                Text((if (sel) "✓ " else "") + preset.label,
                                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                    color = if (sel) ed.obsidianFg else palette.ink)
                                val detail = preset.defaultChatModel.ifBlank { preset.url.toHttpUrlOrNull()?.host.orEmpty() }
                                if (detail.isNotBlank()) Text(detail, style = SolType.Micro,
                                    color = if (sel) ed.obsidianFg else palette.ink2)
                            }
                        }
                    }
                }
                selectedPreset?.takeIf { it.url == baseUrl && it.protocol == protocol }?.let { preset ->
                    Text(solTr("已选择", "Selected") + " · " + preset.label,
                        style = SolType.Micro, color = palette.ink2)
                }

                StudioLabeledField(solTr("配置名称", "Profile name"), name, { name = it; saveErrorMsg = null }, solTr("例如，我的工作模型", "My work model"), palette = palette, hairline = hairline)
                StudioLabeledField(solTr("接口地址", "Base URL"), baseUrl, ::changeEndpoint, "https://.../v1", palette = palette, hairline = hairline)
                CcProtocolPicker(protocol, baseUrl, chatModel, palette, ed) { next ->
                    protocol = next
                    fetchedModels = emptyList()
                    fetchStatusMsg = null
                    saveErrorMsg = null
                }
                StudioLabeledField(
                    label = when {
                        keyNeedsReplacement -> keyWarning
                        !existing?.apiKey.isNullOrBlank() -> solTr("API Key（留空保留原密钥）", "API Key (leave blank to keep existing)")
                        else -> solTr("API Key（本机私有服务可留空）", "API Key (optional for local)")
                    },
                    value = apiKey,
                    onValueChange = { apiKey = it; fetchedModels = emptyList(); saveErrorMsg = null; fetchStatusMsg = null },
                    placeholder = "sk-...",
                    secret = true,
                    palette = palette,
                    hairline = hairline,
                )

                val primarySlot = if (purpose.isEmpty() || purpose == "all") "chat" else purpose
                val primaryLabel = purposes.firstOrNull { it.first == primarySlot }?.second ?: solTr("对话", "Chat")
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        StudioLabeledField(primaryLabel + solTr("模型", " model"), modelFor(primarySlot),
                            { setModel(primarySlot, it); saveErrorMsg = null }, solTr("输入模型 ID", "Model ID"),
                            palette = palette, hairline = hairline)
                    }
                    Surface(
                        onClick = {
                            if (fetchingModels) return@Surface
                            val cleanBase = SolProviderGateway.normalizeGatewayBaseUrl(baseUrl)
                            if (!validCcEndpoint(cleanBase)) {
                                fetchStatusMsg = false to message("请先填写有效的接口地址。", "Enter a valid endpoint first.")
                                return@Surface
                            }
                            val fetchKey = resolvedKey()
                            if (keyNeedsReplacement && fetchKey.isBlank()) {
                                fetchStatusMsg = false to keyWarning
                                return@Surface
                            }
                            val fetchProtocol = protocol
                            scope.launch {
                                fetchingModels = true
                                fetchStatusMsg = null
                                val res = withContext(Dispatchers.IO) {
                                    runCatching {
                                        SolProviderGateway.fetchGatewayModels(
                                            baseUrl = cleanBase,
                                            apiKey = fetchKey,
                                            protocol = fetchProtocol,
                                        )
                                    }.getOrElse {
                                        SolProviderGateway.ModelsFetchResult(false, message = message("无法获取模型", "Unable to load models"))
                                    }
                                }
                                fetchingModels = false
                                if (cleanBase != SolProviderGateway.normalizeGatewayBaseUrl(baseUrl) ||
                                    fetchProtocol != protocol || fetchKey != resolvedKey()) return@launch
                                if (res.ok && res.models.isNotEmpty()) {
                                    fetchedModels = res.models
                                    fetchStatusMsg = true to message("请选择模型，共 ${res.models.size} 个", "Choose a model from ${res.models.size} available")
                                } else {
                                    fetchStatusMsg = false to message("无法获取模型，请检查接口地址和 API Key。", "Could not load models. Check the endpoint and API key.")
                                }
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        color = ed.segmentTrack,
                        modifier = Modifier.padding(top = 18.dp),
                    ) {
                        Text(
                            text = if (fetchingModels) solTr("获取中…", "Loading…") else solTr("获取模型", "Load models"),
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
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(fetchedModels.size) { index ->
                            val m = fetchedModels[index]
                            val sel = modelFor(primarySlot) == m
                            Surface(
                                onClick = { setModel(primarySlot, m); saveErrorMsg = null },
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

                Text(
                    text = if (BuildConfig.SOL_CODEX_MOBILE) solTr("其他用途的模型可选；若仅配置这一个模型且留空，将自动用于全部用途", "Other models are optional. If this is your only configured model, it automatically applies to all tasks.")
                        else solTr("其他用途的模型可选（仅配置单个模型时自动用于全部），浏览器模型在「浏览器」中配置", "Other models are optional (a single model applies to all tasks automatically). Set the browser model in Browser."),
                    style = SolType.Micro.copy(fontSize = 12.sp), color = palette.ink3,
                )
                purposes.filter { it.first.isNotEmpty() && it.first != "all" && it.first != primarySlot }.chunked(2).forEach { pair ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { (slot, label) ->
                            Box(Modifier.weight(1f)) {
                                StudioLabeledField(label + solTr("模型", " model"), modelFor(slot),
                                    { setModel(slot, it); saveErrorMsg = null }, solTr("可选", "Optional"),
                                    palette = palette, hairline = hairline)
                            }
                        }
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
                        if (!validCcEndpoint(cleanUrl)) {
                            saveErrorMsg = message("请填写有效的接口地址，不能使用示例地址。", "Enter a valid endpoint. Example URLs are not supported.")
                            return@Surface
                        }
                        val preservedKey = resolvedKey()
                        if (keyNeedsReplacement && preservedKey.isBlank()) {
                            saveErrorMsg = keyWarning
                            return@Surface
                        }
                        val isLocal = SolCcSwitchStore.isLocalEndpoint(cleanUrl)
                        if (preservedKey.isBlank() && !isLocal) {
                            saveErrorMsg = message("请填写 API Key。本机或局域网服务可留空。", "Enter an API key. This is optional for local services.")
                            return@Surface
                        }
                        if (purpose.isNotBlank() && modelFor(purpose).isBlank()) {
                            saveErrorMsg = message("请填写${selectedLabel}模型 ID", "Enter a model ID for $selectedLabel")
                            return@Surface
                        }
                        saveErrorMsg = null
                        val previousService = app.activeManagedModel()
                        val saved = app.ccSwitch.upsertProfile(
                            id = existing?.id,
                            name = name.ifBlank { kind.uppercase() },
                            kind = kind,
                            category = existing?.category ?: purpose.ifBlank { "all" },
                            baseUrl = cleanUrl,
                            protocol = protocol,
                            apiKey = preservedKey,
                            chatModel = chatModel.trim(),
                            agentModel = agentModel.trim(),
                            visionModel = visionModel.trim(),
                            voiceModel = voiceModel.trim(),
                            imageModel = imageModel,
                            videoModel = videoModel,
                            activateFor = purpose,
                        )
                        // Keep Settings custom profile mirror in sync when editing a `settings_*` route!
                        if (existing?.id?.startsWith("settings_") == true) {
                            val settingsProfileId = existing.id.removePrefix("settings_")
                            val mirror = app.settings.customModelProfiles.value.firstOrNull { it.id == settingsProfileId }
                            app.settings.updateCustomModelProfile(
                                profileId = settingsProfileId,
                                displayName = saved.name,
                                baseUrl = saved.baseUrl,
                                modelId = saved.chatModel,
                                apiKey = saved.apiKey,
                                protocol = saved.protocol,
                                effort = mirror?.effort ?: ai.sol.next.settings.defaultChatEffort,
                                authMode = mirror?.authMode ?: "api_key",
                                subscriptionProvider = mirror?.subscriptionProvider.orEmpty(),
                                activateNow = purpose == "chat" || purpose == "all",
                            )
                        }
                        if ((purpose == "chat" || purpose == "all" || app.ccSwitch.singleAutoProfile()?.id == saved.id) &&
                            SolCcSwitchStore.primaryModelId(saved).isNotBlank() &&
                            app.ccSwitch.isProfileConfigured(saved)) previousService?.let(app::clearManagedModel)
                        val effectiveMsg = if (app.ccSwitch.singleAutoProfile()?.id == saved.id && purpose != "all") {
                            message("已保存，未指定的用途自动共用此模型", "Saved. Unassigned tasks now share this model.")
                        } else savedMessage
                        onSaved(effectiveMsg)
                    },
                    shape = RoundedCornerShape(16.dp),
                    color = ed.obsidianBg,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Box(Modifier.padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                        Text(
                            text = if (purpose.isBlank()) solTr("保存配置", "Save profile")
                                else solTr("保存并用于${selectedLabel}", "Save for ${selectedLabel}"),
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
            modifier = Modifier.heightIn(min = 42.dp).padding(horizontal = 5.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                color = fg,
                textAlign = TextAlign.Center,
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
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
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
        Spacer(Modifier.width(8.dp))
        Text(
            text = modelId,
            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
            color = palette.ink2,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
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
                keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text),
                visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                textStyle = SolType.Body.copy(fontSize = 13.5.sp, color = palette.ink),
                cursorBrush = SolidColor(palette.ink),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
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
