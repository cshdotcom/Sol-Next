/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.auth.SolSubscriptionOAuthManager
import ai.sol.next.auth.SolTrialGatewayClient
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.plugins.SolGuidedServiceCatalog
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolZeroBlindspotLocalizer
import ai.sol.next.i18n.solTr
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.skydive.SolOfficialSkydiveService
import ai.sol.next.skydive.SolOpenAiPkceLogin
import ai.sol.next.skydive.SolSkydiveLaunchActivity
import ai.sol.next.skydive.OfficialSkydiveStatus
import ai.sol.next.skydive.accountBadge
import ai.sol.next.superapp.SolCcSwitchExtrasStore
import ai.sol.next.superapp.SolCcSwitchStore
import ai.sol.next.superapp.SolJevBrowserEngine
import ai.sol.next.ui.theme.SolType
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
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
import org.json.JSONObject
import java.io.File
import java.nio.file.FileAlreadyExistsException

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
    val canvasBg = palette.studioCanvas
    val solBackLabel = solTr("返回", "Back")
    val storesReady by produceState<Pair<SolCcSwitchStore, SolCcSwitchExtrasStore>?>(
        initialValue = null,
        key1 = app,
    ) {
        value = withContext(Dispatchers.IO) {
            val cc = app.ccSwitch
            val extras = app.ccSwitchExtras
            cc to extras
        }
    }
    val loadedStores = storesReady
    if (loadedStores == null) {
        BackHandler(enabled = true) { onDismiss() }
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
                    .navigationBarsPadding(),
            ) {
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
                }
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = solTr("正在加载模型配置…", "Loading model settings…"),
                        style = SolType.Micro.copy(fontSize = 13.sp),
                        color = palette.ink3,
                    )
                }
            }
        }
        return
    }
    SolCcSwitchStudioSheetLoaded(
        app = app,
        ccStore = loadedStores.first,
        extrasStore = loadedStores.second,
        palette = palette,
        initialTab = initialTab,
        onDismiss = onDismiss,
        onLaunchBrowserTest = onLaunchBrowserTest,
        onToast = onToast,
        setup = setup,
        voiceFirst = voiceFirst,
        activeChatModel = activeChatModel,
        onFinishSetup = onFinishSetup,
    )
}

private val OrbitPalette.studioCanvas: Color
    get() = lerp(bg, blueContainer, if (isDark) 0.08f else 0.22f).copy(alpha = 1f)

@Composable
private fun StudioSectionTitle(title: String, icon: OrbitIconKind, palette: OrbitPalette) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Box(
            Modifier.size(30.dp).clip(RoundedCornerShape(10.dp)).background(palette.blueContainer),
            contentAlignment = Alignment.Center,
        ) {
            OrbitIcon(icon, palette.onBlueContainer, 17.dp)
        }
        Text(title, color = palette.ink,
            style = SolType.Body.copy(fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold))
    }
}

@Composable
private fun StudioPanel(palette: OrbitPalette, content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = palette.surface,
        border = BorderStroke(0.8.dp, palette.hairline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            content()
        }
    }
}

@Composable
private fun StudioChoice(label: String, chosen: Boolean, palette: OrbitPalette, onClick: () -> Unit) {
    Surface(
        modifier = Modifier.semantics { selected = chosen },
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = if (chosen) palette.blue else palette.surfaceHigh,
    ) {
        Text(
            label, color = if (chosen) palette.onBlue else palette.ink2,
            style = SolType.Caption.copy(fontSize = 12.5.sp, lineHeight = 18.sp,
                fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Medium),
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun specialistRoutingHint() = solTr(
    "优先使用手动指定的模型。未指定的用途会共用唯一可用的配置。有多个配置时，按用途自动匹配，没有合适的模型则留空。实际能力取决于模型和服务商。",
    "Manual choices take priority. Other tasks share the only available profile. With multiple profiles, tasks use a suitable match or stay unassigned. Capabilities vary by model and provider.",
)

private fun usableProfileCount(state: SolCcSwitchStore.CcSwitchState) = state.profiles.count {
    it.id != SolTrialGatewayClient.TRIAL_PROFILE_ID &&
        SolCcSwitchStore.isProfileConfiguredInState(it, state) &&
        SolCcSwitchStore.primaryModelId(it).isNotBlank()
}

@Composable
private fun SolCcSwitchStudioSheetLoaded(
    app: SolNextApp,
    ccStore: SolCcSwitchStore,
    extrasStore: SolCcSwitchExtrasStore,
    palette: OrbitPalette,
    initialTab: Int = 0,
    onDismiss: () -> Unit,
    onLaunchBrowserTest: () -> Unit,
    onToast: (String) -> Unit,
    setup: Boolean = false,
    voiceFirst: Boolean = false,
    activeChatModel: String = "",
    onFinishSetup: () -> Unit = {},
) {
    val ed = rememberOrbitEditorialPalette(palette.isDark)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ccState by ccStore.state.collectAsState()
    val ccLoadGen by ccStore.storageLoadGeneration.collectAsState()
    val extrasState by extrasStore.state.collectAsState()
    val ccStorageFailed = remember(ccState, ccLoadGen) { ccStore.isStorageLoadFailed() }
    var confirmResetCcGen by remember { mutableStateOf<Long?>(null) }
    val managedChoice by app.managedModelChoice.collectAsState()
    val subscription = codexSubscriptionSelected(app)
    val selectedService = managedChoice?.takeIf { !subscription && it.isCurrent(app) }
    val externalChat = subscription || selectedService != null
    val serviceName = selectedService?.displayName.orEmpty()
    val publicView = remember(ccState) { ccStore.toPublicView() }
    val singleAuto = remember(ccState) { SolCcSwitchStore.singleAutoUniversalProfile(ccState) }
    val configuredCount = remember(ccState) { usableProfileCount(ccState) }
    val routingLabel = when {
        singleAuto != null -> solTr("单模型共用", "Shared model")
        configuredCount >= 2 -> solTr("自动匹配", "Auto-match")
        else -> solTr("待配置", "Set up a model")
    }
    val language = LocalSolLanguage.current
    fun message(zh: String, en: String) = SolZeroBlindspotLocalizer.tr(language, zh, en)
    val trialName = solTr("DeepSeek 体验", "DeepSeek Trial")
    fun providerName(id: String, name: String) =
        if (id == SolTrialGatewayClient.TRIAL_PROFILE_ID) trialName else name
    fun safeReport(value: String) = ccState.profiles.fold(value) { text, profile ->
        if (profile.apiKey.isBlank()) text else text.replace(profile.apiKey, "••••")
    }
    fun ccSwitchPersistFailureMessage(fallbackZh: String, fallbackEn: String): String {
        val detail = ccStore.lastPersistError.value?.trim().orEmpty()
        val base = message(fallbackZh, fallbackEn)
        return if (detail.isNotEmpty()) "$base ($detail)" else base
    }
    fun extrasPersistFailureMessage(fallbackZh: String, fallbackEn: String): String {
        val detail = extrasStore.lastPersistError.value?.trim().orEmpty()
        val base = message(fallbackZh, fallbackEn)
        return if (detail.isNotEmpty()) "$base ($detail)" else base
    }

    // The mobile edition uses the current conversation's Codex browser. The
    // legacy JEV engine and its credentials belong only to other editions.
    val mobile = BuildConfig.SOL_CODEX_MOBILE
    var activeTab by remember(initialTab) {
        mutableIntStateOf(
            when (initialTab.coerceIn(0, 3)) {
                0 -> 0
                1 -> if (mobile) 0 else 1
                2 -> 2
                else -> 3
            },
        )
    }
    var showVoice by remember(voiceFirst) { mutableStateOf(voiceFirst) }
    var busyMessage by remember { mutableStateOf("") }
    var benchmarkReport by remember { mutableStateOf("") }
    var profileQuery by remember { mutableStateOf("") }
    var profileFilter by remember { mutableStateOf("all") }
    var toolsSubTab by remember { mutableIntStateOf(0) }
    var catalogQuery by remember { mutableStateOf("") }
    var skillsScanToken by remember { mutableIntStateOf(0) }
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
    var showModelAssistant by remember { mutableStateOf(mobile && setup && !ccStorageFailed) }
    var finishAfterSetup by remember { mutableStateOf(false) }
    // Wait for the root's account-bound route to recompose before completing onboarding.
    LaunchedEffect(setup, finishAfterSetup, activeChatModel, selectedService, subscription) {
        if (mobile && setup && activeChatModel.isNotBlank() &&
            (finishAfterSetup || selectedService != null || subscription) &&
            ai.sol.next.os.SolPermissionBootstrap.mobileChatModel(app) == activeChatModel) {
            finishAfterSetup = false
            showModelAssistant = false
            onFinishSetup()
        }
    }
    var quickSwapProfile by remember { mutableStateOf<SolCcSwitchStore.ProviderProfile?>(null) }
    var officialLoginSpec by remember { mutableStateOf<SolSubscriptionOAuthManager.SubscriptionProviderSpec?>(null) }
    var importDialogOpen by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var importDraft by remember { mutableStateOf("") }
    var importFileUri by remember { mutableStateOf<Uri?>(null) }
    var importFileName by remember { mutableStateOf("") }
    var importErrorDetail by remember { mutableStateOf<String?>(null) }
    val importFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        importFileUri = uri
        importFileName = if (uri == null) "" else runCatching {
            context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else "" }.orEmpty()
        }.getOrDefault("")
        if (uri != null) {
            importDraft = ""
            importErrorDetail = null
        }
    }
    var trialSheetOpen by remember { mutableStateOf(false) }
    var deleteProfile by remember { mutableStateOf<SolCcSwitchStore.PublicProfileView?>(null) }
    var addingMcp by remember { mutableStateOf(false) }
    var editingMcp by remember { mutableStateOf<SolCcSwitchExtrasStore.McpServerEntry?>(null) }
    var addingPrompt by remember { mutableStateOf(false) }
    var editingPrompt by remember { mutableStateOf<SolCcSwitchExtrasStore.PromptPresetEntry?>(null) }
    var addingSkill by remember { mutableStateOf(false) }
    var deletingSkill by remember { mutableStateOf<SolCcSwitchExtrasStore.LocalSkillEntry?>(null) }
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    val imeOpen by remember(ime, density) { derivedStateOf { ime.getBottom(density) > 0 } }
    val focus = LocalFocusManager.current
    val solBackLabel = solTr("返回", "Back")
    val overlayOpen = showModelAssistant || editingProfile != null ||
        addingNewProfile ||
        quickSwapProfile != null ||
        officialLoginSpec != null ||
        importDialogOpen ||
        trialSheetOpen ||
        deleteProfile != null ||
        confirmResetCcGen != null ||
        addingMcp ||
        editingMcp != null ||
        addingPrompt ||
        editingPrompt != null ||
        addingSkill ||
        deletingSkill != null
    fun closeImport() {
        focus.clearFocus(force = true)
        importDraft = ""
        importFileUri = null
        importFileName = ""
        importErrorDetail = null
        importDialogOpen = false
    }

    BackHandler(enabled = true) {
        focus.clearFocus(force = true)
        when {
            officialLoginSpec != null -> officialLoginSpec = null
            quickSwapProfile != null -> quickSwapProfile = null
            addingMcp || editingMcp != null -> {
                addingMcp = false
                editingMcp = null
            }
            addingPrompt || editingPrompt != null -> {
                addingPrompt = false
                editingPrompt = null
            }
            addingSkill -> addingSkill = false
            deletingSkill != null -> deletingSkill = null
            editingProfile != null || addingNewProfile -> {
                editingProfile = null
                addingNewProfile = false
            }
            importDialogOpen -> if (!importing) closeImport()
            confirmResetCcGen != null -> confirmResetCcGen = null
            deleteProfile != null -> deleteProfile = null
            trialSheetOpen -> trialSheetOpen = false
            else -> onDismiss()
        }
    }

    val canvasBg = palette.studioCanvas
    val cardBg = palette.surface
    val hairline = palette.hairline

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(
                lerp(canvasBg, palette.blueContainer, 0.32f), canvasBg, canvasBg,
            )))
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
                    color = palette.surface,
                    border = BorderStroke(0.75.dp, hairline),
                    modifier = Modifier.size(48.dp).semantics { contentDescription = solBackLabel },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        OrbitIcon(OrbitIconKind.CHAT_BACK, palette.ink, 18.dp)
                    }
                }
                Text(
                    text = solTr("模型设置", "Models"),
                    style = SolType.Title.copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                    modifier = Modifier.weight(1f),
                )
                if (activeTab == 0) {
                    Surface(
                        onClick = { addingNewProfile = true },
                        shape = RoundedCornerShape(15.dp),
                        color = palette.blue,
                    ) {
                        Row(
                            modifier = Modifier.heightIn(min = 42.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OrbitIcon(OrbitIconKind.PLUS, palette.onBlue, 16.dp)
                            Text(
                                text = solTr("添加模型配置", "Add profile"),
                                style = SolType.Body.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.onBlue,
                            )
                        }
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
                    labels = if (mobile) {
                        listOf(
                            solTr("模型配置", "Profiles"),
                            solTr("按用途", "By task"),
                            solTr("工具箱", "Tools"),
                        )
                    } else {
                        listOf(
                            solTr("模型配置", "Profiles"),
                            solTr("浏览器", "Browser"),
                            solTr("按用途", "By task"),
                            solTr("工具箱", "Tools"),
                        )
                    },
                    selectedIndex = if (mobile) {
                        when (activeTab) {
                            0 -> 0
                            2 -> 1
                            else -> 2
                        }
                    } else {
                        activeTab.coerceIn(0, 3)
                    },
                    onSelect = { idx ->
                        focus.clearFocus(force = true)
                        activeTab = if (mobile) {
                            when (idx) {
                                0 -> 0
                                1 -> 2
                                else -> 3
                            }
                        } else {
                            idx
                        }
                    },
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

            Spacer(Modifier.height(2.dp))

            if (activeTab == 0) {
                // Scope the account check to the tab. Recycling rows must not repeat a request.
                val serviceCard = if (mobile && !showModelAssistant) rememberModelServiceCard(app, palette, app::selectManagedModel) else null
                val profilesById = remember(ccState.profiles) { ccState.profiles.associateBy { it.id } }
                val orderedConfigured = remember(publicView.profiles) {
                    publicView.profiles.filter { it.hasKey }.sortedBy { it.failoverPriority }
                }
                val configuredOrderIds = remember(orderedConfigured) { orderedConfigured.map { it.id } }
                val allOrderIds = remember(publicView.profiles) {
                    publicView.profiles.sortedBy { it.failoverPriority }.map { it.id }
                }
                val filteredProfiles = remember(publicView.profiles, profileQuery, profileFilter) {
                    val q = profileQuery.trim()
                    publicView.profiles
                        .filter { p ->
                            val matchesFilter = when (profileFilter) {
                                "configured" -> p.hasKey
                                "local" -> p.isLocal
                                else -> true
                            }
                            val matchesQuery = q.isBlank() ||
                                p.name.contains(q, ignoreCase = true) ||
                                p.chatModel.contains(q, ignoreCase = true) ||
                                p.agentModel.contains(q, ignoreCase = true) ||
                                p.visionModel.contains(q, ignoreCase = true) ||
                                p.voiceModel.contains(q, ignoreCase = true) ||
                                p.imageModel.contains(q, ignoreCase = true) ||
                                p.videoModel.contains(q, ignoreCase = true) ||
                                p.baseUrl.contains(q, ignoreCase = true) ||
                                p.endpoints.any { it.contains(q, ignoreCase = true) } ||
                                p.sourceApp.contains(q, ignoreCase = true) ||
                                p.kind.contains(q, ignoreCase = true)
                            matchesFilter && matchesQuery
                        }
                        .sortedWith(compareBy<SolCcSwitchStore.PublicProfileView>({ !it.hasKey }, { it.failoverPriority }))
                }
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (mobile && !ccStorageFailed) {
                        item(key = "model-setup", contentType = "model-setup") {
                            ModelSetupEntry(palette) {
                                focus.clearFocus(force = true)
                                showModelAssistant = true
                            }
                        }
                    }
                    item(key = "controls", contentType = "controls") {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (mobile) {
                                serviceCard?.invoke()
                                // Always offer a way out, even when the status service is offline.
                                if (selectedService != null) {
                                    androidx.compose.material3.OutlinedButton(
                                        onClick = { app.clearManagedModel(selectedService) },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(solTr("切回自有模型", "Switch back to my own model"))
                                    }
                                }
                                SolCommunityCard(app, palette)
                            }
                            if (ccStorageFailed) {
                                Surface(
                                    shape = RoundedCornerShape(18.dp),
                                    color = palette.redSoft,
                                    border = BorderStroke(0.8.dp, palette.red.copy(alpha = 0.45f)),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(
                                            text = solTr("模型配置存储读取失败", "Failed to load model profiles storage"),
                                            style = SolType.Body.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                                            color = palette.red,
                                        )
                                        Text(
                                            text = solTr(
                                                "已保护现有加密文件不被覆盖。请先尝试重新加载，或确认重置模型配置存储。",
                                                "Existing encrypted storage is protected from overwrite. Retry loading first, or confirm resetting storage.",
                                            ),
                                            style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                                            color = palette.ink2,
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            StudioMiniToolButton(
                                                label = solTr("重试加载", "Retry load"),
                                                bg = ed.obsidianBg,
                                                fg = ed.obsidianFg,
                                                modifier = Modifier.weight(1f),
                                                onClick = {
                                                    scope.launch {
                                                        val ok = withContext(Dispatchers.IO) {
                                                            ccStore.retryLoadFromDisk()
                                                        }
                                                        onToast(
                                                            if (ok) message("已重新加载模型配置", "Model profiles storage reloaded")
                                                            else message("重试加载失败", "Retry load failed"),
                                                        )
                                                    }
                                                },
                                            )
                                            StudioMiniToolButton(
                                                label = solTr("重置配置", "Reset storage"),
                                                bg = ed.segmentTrack,
                                                fg = palette.red,
                                                modifier = Modifier.weight(1f),
                                                onClick = {
                                                    confirmResetCcGen = ccStore.storageLoadGeneration.value
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                            OfficialAccountLoginHubCard(
                                app = app,
                                ccProfiles = ccState.profiles,
                                palette = palette,
                                ed = ed,
                                cardBg = cardBg,
                                hairline = hairline,
                                onSelectProvider = { spec -> officialLoginSpec = spec },
                                onToast = onToast,
                            )
                            // Specialist routing is independent of the current chat provider.
                            val routingReady = configuredCount > 0
                            Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = cardBg,
                                border = BorderStroke(0.75.dp, hairline),
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Box(Modifier.weight(1f)) {
                                            StudioSectionTitle(solTr("专项模型选择", "Specialist models"), OrbitIconKind.LAYERS, palette)
                                        }
                                        Surface(
                                            shape = CircleShape,
                                            color = if (routingReady) palette.greenSoft else ed.segmentTrack,
                                        ) {
                                            Text(
                                                text = routingLabel,
                                                style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                                                color = if (routingReady) palette.green else palette.ink2,
                                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                            )
                                        }
                                    }
                                    Text(
                                        text = specialistRoutingHint(),
                                        style = SolType.Caption.copy(fontSize = 12.5.sp, lineHeight = 19.sp),
                                        color = palette.ink2,
                                    )
                                }
                            }
                            // ── Routing Mode, Failover Priority & Circuit Breaker Card ──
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
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            StudioSectionTitle(solTr("自动切换备用模型", "Use a backup model"), OrbitIconKind.REFRESH, palette)
                                            Text(
                                                text = if (externalChat)
                                                    solTr("仅适用于自有配置。当前对话不会自动切换到自有模型。", "This only applies to your profiles. The current chat will not switch to them automatically.")
                                                else if (ccState.routingMode == "aggregation")
                                                    solTr("在下方配置卡片中选择要聚合的模型。对话中选哪家就用哪家，不会自动切换。", "Choose profiles below. Chats stay on the selected provider without automatic failover.")
                                                else solTr("自有云模型新对话限流时，按顺序切到已授权的备用服务。已开始回复或超时不会重发。",
                                                    "Only new cloud chats can switch to opted-in backups on rate limits. No replay after output or a timeout."),
                                                style = SolType.Caption.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                                                color = palette.ink2,
                                            )
                                        }
                                        Switch(
                                            checked = ccState.failoverEnabled,
                                            onCheckedChange = { enabled ->
                                                scope.launch {
                                                    val persistErr = withContext(Dispatchers.IO) {
                                                        ccStore.setFailoverEnabled(enabled)
                                                        ccStore.lastPersistError.value
                                                    }
                                                    if (!persistErr.isNullOrBlank()) {
                                                        onToast(ccSwitchPersistFailureMessage("保存失败，请重试", "Save failed. Try again."))
                                                    }
                                                }
                                            },
                                        )
                                    }
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalAlignment = Alignment.End,
                                    ) {
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            listOf(
                                                "failover" to solTr("自动备用", "Failover"),
                                                "direct" to solTr("仅当前配置", "Direct"),
                                                "aggregation" to solTr("聚合模型", "Aggregate"),
                                            ).forEach { (mode, label) ->
                                                val sel = ccState.routingMode == mode
                                                Surface(
                                                    onClick = {
                                                        scope.launch {
                                                            val persistErr = withContext(Dispatchers.IO) {
                                                                ccStore.setRoutingMode(mode)
                                                                ccStore.lastPersistError.value
                                                            }
                                                            if (!persistErr.isNullOrBlank()) {
                                                                onToast(ccSwitchPersistFailureMessage("保存失败，请重试", "Save failed. Try again."))
                                                            }
                                                        }
                                                    },
                                                    shape = RoundedCornerShape(12.dp),
                                                    modifier = Modifier.weight(1f).semantics { selected = sel },
                                                    color = if (sel) palette.blueContainer else ed.segmentTrack,
                                                ) {
                                                    Text(
                                                        text = label,
                                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                                        color = if (sel) palette.onBlueContainer else palette.ink2,
                                                        textAlign = TextAlign.Center,
                                                        modifier = Modifier.padding(horizontal = 3.dp, vertical = 10.dp),
                                                    )
                                                }
                                            }
                                        }
                                        Surface(
                                            onClick = {
                                                scope.launch {
                                                    val (count, persistErr) = withContext(Dispatchers.IO) {
                                                        ccStore.resetHealthAndCircuitBreaker(null) to ccStore.lastPersistError.value
                                                    }
                                                    if (!persistErr.isNullOrBlank()) {
                                                        onToast(ccSwitchPersistFailureMessage("重置状态失败，请重试", "Could not reset health. Try again."))
                                                    } else {
                                                        onToast(
                                                            message("已重置熔断与状态", "Health and circuit breaker reset") +
                                                                if (count > 0) " · $count" else "",
                                                        )
                                                    }
                                                }
                                            },
                                            shape = CircleShape,
                                            color = Color.Transparent,
                                        ) {
                                            Text(
                                                text = solTr("重置熔断与状态", "Reset health"),
                                                style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                                                color = palette.ink2,
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                            )
                                        }
                                    }
                                    val backups = remember(ccState) {
                                        val primary = ccState.profiles.firstOrNull { it.id == ccState.activeChatProfileId }
                                        if (primary == null) emptyList() else ai.sol.next.bridge.CcSwitchChatFailover.backups(
                                            ccState, ai.sol.next.bridge.CcSwitchChatFailover.snapshot(primary),
                                        )
                                    }
                                    if (backups.isNotEmpty() && !externalChat) {
                                        val orderPreview = backups.mapIndexed { idx, p ->
                                            "#${idx + 1} ${providerName(p.id, p.name)}"
                                        }.joinToString(" · ")
                                        Text(
                                            text = solTr("备用顺序", "Failover order") + ": " + orderPreview,
                                            style = SolType.Micro.copy(fontSize = 11.sp, lineHeight = 16.sp),
                                            color = palette.ink3,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }

                            // ── Power Actions: Local Scan / Speed Test / Import / Export ──
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                                                onToast(
                                                    if (cnt > 0) message("找到本地服务", "Local services found") + " · $cnt"
                                                    else message("未找到本地模型", "No local models found"),
                                                )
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
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    StudioMiniToolButton(
                                        label = solTr("导入配置", "Import"),
                                        bg = ed.segmentTrack,
                                        fg = palette.ink,
                                        modifier = Modifier.weight(1f),
                                        onClick = { importDialogOpen = true },
                                    )
                                    StudioMiniToolButton(
                                        label = solTr("导出备份", "Export"),
                                        bg = ed.segmentTrack,
                                        fg = if (ccStorageFailed) palette.ink3 else palette.ink,
                                        enabled = !ccStorageFailed,
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            scope.launch {
                                                val exported = withContext(Dispatchers.IO) {
                                                    if (ccStore.isStorageLoadFailed()) null else ccStore.exportRedactedJson()
                                                }
                                                if (exported == null) {
                                                    onToast(message("模型配置存储读取失败，无法导出备份", "Model profiles storage failed to load; export blocked"))
                                                    return@launch
                                                }
                                                val ok = copyToClipboard(context, "CC-Switch Backup", exported, sensitive = true)
                                                onToast(
                                                    if (ok) message("已复制脱敏备份到剪贴板", "Redacted backup copied to clipboard")
                                                    else message("复制失败", "Copy failed"),
                                                )
                                            }
                                        },
                                    )
                                }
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

                            // ── Provider Search & Filter Strip ──
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                StudioLabeledField(
                                    leadingIcon = OrbitIconKind.SEARCH,
                                    label = solTr("筛选模型配置", "Filter profiles") + " · ${filteredProfiles.size}",
                                    value = profileQuery,
                                    onValueChange = { profileQuery = it },
                                    placeholder = solTr("搜索配置名、模型或地址", "Search profiles, models, or endpoints"),
                                    palette = palette,
                                    hairline = hairline,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    listOf(
                                        "all" to solTr("全部", "All"),
                                        "configured" to solTr("已配置", "Configured"),
                                        "local" to solTr("本地模型", "Local"),
                                    ).forEach { (key, label) ->
                                        val sel = profileFilter == key
                                        Surface(
                                            onClick = { profileFilter = key },
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier.weight(1f).semantics { selected = sel },
                                            color = if (sel) ed.obsidianBg else palette.surface,
                                        ) {
                                            Text(
                                                text = label,
                                                style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                                                color = if (sel) ed.obsidianFg else palette.ink,
                                                textAlign = TextAlign.Center,
                                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 10.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (filteredProfiles.isEmpty()) {
                        item(key = "empty_profiles", contentType = "empty") {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = cardBg,
                                border = BorderStroke(0.7.dp, hairline),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = solTr("没有匹配的模型配置", "No matching profiles"),
                                    style = SolType.Micro.copy(fontSize = 12.5.sp),
                                    color = palette.ink3,
                                    modifier = Modifier.padding(16.dp),
                                )
                            }
                        }
                    }
                    items(filteredProfiles, key = { "provider:" + it.id }, contentType = { "provider" }) { profile ->
                        val pv = if (profile.id == SolTrialGatewayClient.TRIAL_PROFILE_ID) profile.copy(name = trialName) else profile
                        val fullProfile = profilesById[pv.id]
                        val orderList = if (pv.hasKey) configuredOrderIds else allOrderIds
                        val pos = orderList.indexOf(pv.id)
                        CcSwitchProviderCard(
                            pv = if (!externalChat) pv else pv.copy(isActiveChat = false),
                            isSingleAutoShared = singleAuto?.id == pv.id,
                            canMoveUp = pos > 0,
                            canMoveDown = pos in 0 until orderList.lastIndex,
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
                                    scope.launch {
                                        val (activated, persistErr) = withContext(Dispatchers.IO) {
                                            ccStore.activateProfile(pv.id, "chat") to ccStore.lastPersistError.value
                                        }
                                        if (activated != null && persistErr.isNullOrBlank()) {
                                            selectedService?.let(app::clearManagedModel)
                                            onToast(message("对话已切换", "Chat updated") + " · " + pv.name)
                                        } else {
                                            onToast(ccSwitchPersistFailureMessage("切换失败，请重试", "Could not switch profile. Try again."))
                                        }
                                    }
                                }
                            },
                            onActivateAll = {
                                val configured = fullProfile != null && fullProfile.chatModel.isNotBlank() &&
                                    ccStore.isProfileConfigured(fullProfile) &&
                                    !isPlaceholderOrTemplateUrl(fullProfile.baseUrl)
                                if (!configured) {
                                    onToast(message("请先完成模型配置", "Finish setting up this profile first") + " · " + pv.name)
                                    editRoute(fullProfile)
                                } else {
                                    scope.launch {
                                        val (activated, persistErr) = withContext(Dispatchers.IO) {
                                            ccStore.activateProfile(pv.id, "all") to ccStore.lastPersistError.value
                                        }
                                        if (activated != null && persistErr.isNullOrBlank()) {
                                            selectedService?.let(app::clearManagedModel)
                                            onToast(message("已设为全部用途默认配置", "Set as default for all tasks") + " · " + pv.name)
                                        } else {
                                            onToast(ccSwitchPersistFailureMessage("设置失败，请重试", "Could not update default profile. Try again."))
                                        }
                                    }
                                }
                            },
                            onSwapModel = {
                                if (fullProfile != null && fullProfile.id != SolTrialGatewayClient.TRIAL_PROFILE_ID) {
                                    quickSwapProfile = fullProfile
                                }
                            },
                            onTestSync = {
                                scope.launch {
                                    busyMessage = message("正在测试并同步", "Testing and syncing") + " · " + pv.name
                                    val (ok, msg) = ccStore.testAndSyncProfile(pv.id)
                                    busyMessage = ""
                                    onToast(safeReport(if (ok && !msg.startsWith("✓")) "✓ $msg" else msg))
                                }
                            },
                            onAggregationChange = if (ccState.routingMode != "aggregation" || pv.isActiveChat ||
                                !pv.hasKey || pv.chatModel.isBlank() || ai.sol.next.bridge.OfficialCodex.apiEndpoint(pv.baseUrl)
                            ) null else {
                                {
                                    scope.launch {
                                        val ok = withContext(Dispatchers.IO) { ccStore.setAggregationMember(pv.id, !pv.inAggregation) }
                                        if (!ok) onToast(ccSwitchPersistFailureMessage("保存失败，请重试", "Save failed. Try again."))
                                    }
                                }
                            },
                            onMoveUp = {
                                scope.launch {
                                    val (moved, persistErr) = withContext(Dispatchers.IO) {
                                        ccStore.moveFailoverPriority(pv.id, -1) to ccStore.lastPersistError.value
                                    }
                                    if (!persistErr.isNullOrBlank()) {
                                        onToast(ccSwitchPersistFailureMessage("更新备用顺序失败，请重试", "Could not update failover order. Try again."))
                                    } else if (moved) {
                                        onToast(message("已上移备用优先级", "Moved up in failover order"))
                                    }
                                }
                            },
                            onMoveDown = {
                                scope.launch {
                                    val (moved, persistErr) = withContext(Dispatchers.IO) {
                                        ccStore.moveFailoverPriority(pv.id, +1) to ccStore.lastPersistError.value
                                    }
                                    if (!persistErr.isNullOrBlank()) {
                                        onToast(ccSwitchPersistFailureMessage("更新备用顺序失败，请重试", "Could not update failover order. Try again."))
                                    } else if (moved) {
                                        onToast(message("已下移备用优先级", "Moved down in failover order"))
                                    }
                                }
                            },
                            onClone = {
                                scope.launch {
                                    val (cloned, persistErr) = withContext(Dispatchers.IO) {
                                        ccStore.cloneProfile(pv.id) to ccStore.lastPersistError.value
                                    }
                                    if (cloned != null && persistErr.isNullOrBlank()) {
                                        onToast(message("已复制配置", "Profile cloned") + " · " + cloned.name)
                                    } else {
                                        onToast(ccSwitchPersistFailureMessage("复制配置失败", "Could not clone profile"))
                                    }
                                }
                            },
                            onCopyLink = {
                                scope.launch {
                                    val link = withContext(Dispatchers.IO) {
                                        app.ccSwitch.exportDeepLink(pv.id, includeKey = false)
                                    }
                                    if (link.isNullOrBlank()) {
                                        onToast(message("请先配置接口地址", "Set up the endpoint"))
                                    } else if (copyToClipboard(context, "CC-Switch Link", link, sensitive = true)) {
                                        onToast(message("已复制分享链接（不含 API Key）", "Share link copied (no API key)"))
                                    } else {
                                        onToast(message("复制失败", "Copy failed"))
                                    }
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
                        // JEV-Browser state loaded off the main thread
                        val loadedJev by produceState<SolJevBrowserEngine.JevConfig?>(initialValue = null, key1 = app) {
                            value = withContext(Dispatchers.IO) { app.jevBrowser.currentConfig() }
                        }
                        var jevEnabled by remember { mutableStateOf(false) }
                        var jevUrl by remember { mutableStateOf(displayCcEndpoint(SolJevBrowserEngine.DEFAULT_ENDPOINT)) }
                        var jevSavedOrigin by remember { mutableStateOf(ccOrigin(SolJevBrowserEngine.DEFAULT_ENDPOINT)) }
                        var jevModel by remember { mutableStateOf(SolJevBrowserEngine.DEFAULT_MODEL) }
                        var jevApiKey by remember { mutableStateOf("") }
                        var jevHasSavedKey by remember { mutableStateOf(false) }
                        var jevMaxSteps by remember { mutableIntStateOf(12) }
                        var jevHydrated by remember { mutableStateOf(false) }
                        LaunchedEffect(loadedJev) {
                            val cfg = loadedJev ?: return@LaunchedEffect
                            if (!jevHydrated) {
                                jevEnabled = cfg.enabled
                                jevUrl = displayCcEndpoint(cfg.endpointUrl)
                                jevSavedOrigin = ccOrigin(cfg.endpointUrl)
                                jevModel = cfg.model
                                jevHasSavedKey = cfg.apiKey.isNotBlank()
                                jevMaxSteps = cfg.maxSteps
                                jevHydrated = true
                            }
                        }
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
                                                "基于 jev-browser 范式转写：结构化索引表 [1..40] · 单轮离散决策（CLICK / TYPE_TEXT / SCROLL / DONE）+ Sentinel 支付锁",
                                                "Indexed DOM [1..40] · single-step typed actions (CLICK / TYPE_TEXT / SCROLL / DONE) + Sentinel payment lock",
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
                                                onToast(message("请填写有效的浏览器模型接口地址", "Enter a valid browser model endpoint"))
                                                return@Surface
                                            }
                                            if (jevHasSavedKey && jevSavedOrigin != ccOrigin(jevUrl) && jevApiKey.isBlank()) {
                                                onToast(message("接口已变更，请重新输入 API Key", "Endpoint changed. Enter a new API key."))
                                                return@Surface
                                            }
                                            val submitEnabled = jevEnabled
                                            val submitUrl = jevUrl
                                            val submitKey = jevApiKey.takeIf { it.isNotBlank() }
                                            val submitModel = jevModel
                                            val submitMaxSteps = jevMaxSteps
                                            scope.launch {
                                                val (ok, msg) = withContext(Dispatchers.IO) {
                                                    app.jevBrowser.updateConfig(
                                                        enabled = submitEnabled,
                                                        endpointUrl = submitUrl,
                                                        apiKey = submitKey,
                                                        model = submitModel,
                                                        maxSteps = submitMaxSteps,
                                                    )
                                                }
                                                if (ok) {
                                                    jevSavedOrigin = ccOrigin(submitUrl)
                                                    if (!submitKey.isNullOrBlank()) jevHasSavedKey = true
                                                    jevApiKey = ""
                                                    onToast(message("JEV 浏览器模型配置已保存", "JEV browser model config saved"))
                                                } else {
                                                    onToast(msg)
                                                }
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

                    2 -> {
                        // ── Interactive 6-Module Multi-Modal Slot Assignment Matrix ──
                        val moduleDefs = listOf(
                            Triple("chat", solTr("对话", "Chat"), ccState.activeChatProfileId),
                            Triple("agent", solTr("智能体", "Agent"), ccState.activeAgentProfileId),
                            Triple("vision", solTr("视觉", "Vision"), ccState.activeVisionProfileId),
                            Triple("voice", solTr("语音", "Voice"), ccState.activeVoiceProfileId),
                            Triple("image", solTr("生图", "Image"), ccState.activeImageProfileId),
                            Triple("video", solTr("视频", "Video"), ccState.activeVideoProfileId),
                        ).sortedBy { if (showVoice && it.first == "voice") 0 else 1 }
                        var editingModule by remember(showVoice) { mutableStateOf<String?>(if (showVoice) "voice" else "chat") }

                        var testingMediaKind by remember { mutableStateOf<String?>(null) }

                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = cardBg,
                            border = BorderStroke(0.7.dp, hairline),
                        ) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = solTr("按用途指定模型", "Models by task"),
                                        style = SolType.Title.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                                        color = palette.ink,
                                    )
                                    Surface(
                                        shape = CircleShape,
                                        color = if (configuredCount > 0) palette.greenSoft else ed.segmentTrack,
                                    ) {
                                        Text(
                                            text = routingLabel,
                                            style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                                            color = if (configuredCount > 0) palette.green else palette.ink2,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                        )
                                    }
                                }
                                Text(
                                    text = specialistRoutingHint(),
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.5.sp),
                                    color = palette.ink3,
                                )
                                moduleDefs.forEachIndexed { idx, (modKey, modTitle, activePid) ->
                                    val explicitAssigned = ccState.profiles.firstOrNull { it.id == activePid }
                                    // A projected match belongs to this preview only. Only user actions below pin an override.
                                    val effectiveAssigned = remember(ccState, modKey) {
                                        SolCcSwitchStore.resolveExplicitOrSingleAutoModule(ccState, modKey)
                                    }
                                    val assigned = effectiveAssigned ?: explicitAssigned
                                    val serviceChat = modKey == "chat" && externalChat
                                    val managed = serviceChat || assigned?.id == SolTrialGatewayClient.TRIAL_PROFILE_ID
                                    val isExplicit = !serviceChat && activePid.isNotBlank() && assigned?.id == activePid
                                    val isAutomatic = !serviceChat && !isExplicit && effectiveAssigned != null
                                    val isAutoShared = isAutomatic && singleAuto != null
                                    val isBlank = !serviceChat && assigned == null
                                    val currentModel = when {
                                        assigned == null -> ""
                                        modKey == "agent" -> assigned.agentModel.ifBlank { if (isAutoShared) SolCcSwitchStore.primaryModelId(assigned) else assigned.chatModel }
                                        modKey == "vision" -> assigned.visionModel.ifBlank { if (isAutoShared) SolCcSwitchStore.primaryModelId(assigned) else assigned.chatModel }
                                        modKey == "image" -> assigned.imageModel.ifBlank { if (isAutoShared) SolCcSwitchStore.primaryModelId(assigned) else "" }
                                        modKey == "video" -> assigned.videoModel.ifBlank { if (isAutoShared) SolCcSwitchStore.primaryModelId(assigned) else "" }
                                        modKey == "voice" -> assigned.voiceModel.ifBlank { if (isAutoShared) SolCcSwitchStore.primaryModelId(assigned) else "" }
                                        else -> assigned.chatModel
                                    }
                                    val isExpanded = editingModule == modKey
                                    var modelOverrideDraft by remember(modKey, activePid, assigned?.id, currentModel, isExpanded) {
                                        mutableStateOf(currentModel)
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
                                                serviceChat && subscription -> solTr("ChatGPT 订阅", "ChatGPT subscription")
                                                serviceChat -> solTr("官方托管服务", "Managed service")
                                                assigned != null && isAutoShared -> solTr("单模型共用", "Shared model") + " · " + providerName(assigned.id, assigned.name)
                                                assigned != null && isAutomatic -> solTr("自动匹配", "Auto-matched") + " · " + providerName(assigned.id, assigned.name)
                                                assigned != null && isExplicit -> solTr("手动指定", "Manual") + " · " + providerName(assigned.id, assigned.name) +
                                                    if (!keyReady) " · " + solTr("未配置", "Not set") else ""
                                                else -> solTr("未指定", "Unassigned")
                                            },
                                            modelId = when {
                                                serviceChat && subscription -> solTr("由 Codex 选择", "Codex model picker")
                                                serviceChat -> serviceName
                                                isBlank && modKey != "chat" && configuredCount > 0 -> solTr("无匹配模型", "No matching model")
                                                isBlank -> solTr("请选择配置", "Choose a profile")
                                                currentModel.isBlank() && (modKey == "image" || modKey == "video") -> solTr("未指定模型", "No model selected")
                                                currentModel.isBlank() -> solTr("默认", "Default")
                                                else -> currentModel
                                            } + if (isExpanded) " ▴" else " ▾",
                                            palette = palette,
                                        )
                                        if (isExpanded) {
                                            if (modKey != "chat" && !isExplicit) Text(
                                                if (isBlank) {
                                                    solTr("请选择支持此用途的配置，或在配置中添加对应模型。", "Choose a profile that supports this task or add a suitable model to a profile.")
                                                } else {
                                                    solTr("选择配置或应用模型后，此用途将改为手动指定。", "Choosing a profile or applying a model sets a manual override for this task.")
                                                },
                                                color = palette.ink2,
                                                style = SolType.Caption,
                                            )
                                            if (mobile && modKey == "voice") Text(
                                                solTr("没有可用的语音模型时，手机负责转写和朗读。设置语音模型不会改变对话模型。", "Without a compatible voice model, the phone handles transcription and read-aloud. Voice settings do not change your chat model."),
                                                color = palette.ink2,
                                                style = SolType.Caption,
                                            )
                                            if (modKey != "chat" && activePid.isNotBlank()) {
                                                val expectedPrevId = activePid
                                                Surface(
                                                    onClick = {
                                                        scope.launch {
                                                            val (cleared, persistErr) = withContext(Dispatchers.IO) {
                                                                ccStore.clearModuleSlot(modKey, expectedPrevId) to ccStore.lastPersistError.value
                                                            }
                                                            if (!persistErr.isNullOrBlank()) {
                                                                onToast(ccSwitchPersistFailureMessage("清除指定失败，请重试", "Could not clear override. Try again."))
                                                            } else if (cleared) {
                                                                val updated = ccStore.state.value
                                                                onToast(
                                                                    when {
                                                                        SolCcSwitchStore.singleAutoUniversalProfile(updated) != null ->
                                                                            message("已恢复单模型共用", "Shared model restored")
                                                                        SolCcSwitchStore.resolveExplicitOrSingleAutoModule(updated, modKey) != null ->
                                                                            message("已恢复自动匹配", "Auto-matching restored")
                                                                        else -> message("已恢复自动，暂无匹配模型", "Automatic selection restored. No matching model yet.")
                                                                    },
                                                                )
                                                            } else {
                                                                onToast(message("该用途配置已变更，请刷新后重试", "Slot assignment changed; please retry"))
                                                            }
                                                        }
                                                    },
                                                    shape = RoundedCornerShape(10.dp),
                                                    color = palette.blueContainer,
                                                ) {
                                                    Text(
                                                        text = solTr("清除指定，恢复自动", "Reset to automatic"),
                                                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                                        color = palette.onBlueContainer,
                                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                                    )
                                                }
                                            }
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
                                                            val targetDefaultModel = p.chatModel.trim()
                                                            val nextModel = if (sel && isAutomatic) currentModel else when (modKey) {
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
                                                            if (!app.ccSwitch.isProfileConfigured(p) || (modKey != "voice" && nextModel.isBlank())) {
                                                                editRoute(p, modKey)
                                                                return@Surface
                                                            }
                                                            val modelArg = nextModel.takeIf { it.isNotBlank() && p.id != SolTrialGatewayClient.TRIAL_PROFILE_ID }
                                                            scope.launch {
                                                                val (assignedRoute, persistErr) = withContext(Dispatchers.IO) {
                                                                    ccStore.assignModuleSlot(modKey, p.id, modelArg) to ccStore.lastPersistError.value
                                                                }
                                                                if (assignedRoute != null && persistErr.isNullOrBlank()) {
                                                                    if (serviceChat) selectedService?.let(app::clearManagedModel)
                                                                    onToast(modTitle + " · " + message("手动指定", "Manual") + " · " + profileName)
                                                                } else {
                                                                    onToast(ccSwitchPersistFailureMessage("保存失败，请重试", "Save failed. Try again."))
                                                                }
                                                            }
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
                                                                    scope.launch {
                                                                        val (updatedSlot, persistErr) = withContext(Dispatchers.IO) {
                                                                            ccStore.assignModuleSlot(modKey, pid, presetModel) to ccStore.lastPersistError.value
                                                                        }
                                                                        if (updatedSlot != null && persistErr.isNullOrBlank()) {
                                                                            onToast(message("已切换模型", "Model updated") + " · " + presetModel)
                                                                        } else {
                                                                            onToast(ccSwitchPersistFailureMessage("切换模型失败", "Could not update model"))
                                                                        }
                                                                    }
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
                                                        val draftToApply = modelOverrideDraft
                                                        scope.launch {
                                                            val (updatedSlot, persistErr) = withContext(Dispatchers.IO) {
                                                                ccStore.assignModuleSlot(modKey, pid, draftToApply) to ccStore.lastPersistError.value
                                                            }
                                                            if (updatedSlot != null && persistErr.isNullOrBlank()) {
                                                                onToast(message("已保存模型", "Model saved") + " · " + modTitle)
                                                            } else {
                                                                onToast(ccSwitchPersistFailureMessage("保存模型失败", "Could not save model"))
                                                            }
                                                        }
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
                                                            if (!keyReady || (!managed && (currentModel.isBlank() || (trimmedOverride.isNotEmpty() && trimmedOverride != currentModel)))) {
                                                                onToast(message("请先选择配置并应用模型。", "Choose a profile and apply the model first."))
                                                                return@Surface
                                                            }
                                                            scope.launch {
                                                                testingMediaKind = modKey
                                                                val testModel = trimmedOverride.ifBlank { currentModel }
                                                                busyMessage = message("正在测试模型", "Testing model") + " · " + testModel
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
                                    val jevCfg by produceState<SolJevBrowserEngine.JevConfig?>(initialValue = null, key1 = app, key2 = activeTab) {
                                        value = withContext(Dispatchers.IO) { app.jevBrowser.currentConfig() }
                                    }
                                    HorizontalDivider(thickness = 0.5.dp, color = hairline)
                                    Box(Modifier.fillMaxWidth().clickable { activeTab = 1 }) {
                                        SlotSummaryRow(
                                            title = solTr("JEV 浏览器 System-1 引擎", "JEV Browser System-1 Engine"),
                                            providerName = if (jevCfg?.enabled == true && jevCfg?.apiKey?.isNotBlank() == true) {
                                                solTr("已启用（点此编辑）", "Enabled (tap to edit)")
                                            } else {
                                                solTr("未启用（点此配置）", "Disabled (tap to configure)")
                                            },
                                            modelId = jevCfg?.model ?: SolJevBrowserEngine.DEFAULT_MODEL,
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
                                        append(
                                            message("模型数", "Models") + " $models · " +
                                                message("请求", "Requests") + " $requests · " +
                                                message("备用切换", "Failovers") + " $failovers",
                                        )
                                        publicView.profiles.filter { it.hasKey }.forEach { profile ->
                                            append("\n").append(providerName(profile.id, profile.name))
                                            if (profile.chatModel.isNotBlank()) append(" · ").append(profile.chatModel)
                                            profile.lastTtftMs?.let { append(" · ").append(it).append(" ms") }
                                            append(" · ").append("${profile.requestCount} ").append(message("次请求", "requests"))
                                        }
                                    },
                                    style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 18.sp),
                                    color = palette.ink2,
                                )
                            }
                        }
                    }

                    else -> {
                        CcSwitchToolsTabContent(
                            app = app,
                            ccState = ccState,
                            extrasState = extrasState,
                            selectedService = selectedService,
                            subscription = subscription,
                            toolsSubTab = toolsSubTab,
                            onSelectSubTab = { focus.clearFocus(force = true); toolsSubTab = it },
                            catalogQuery = catalogQuery,
                            onCatalogQueryChange = { catalogQuery = it },
                            skillsScanToken = skillsScanToken,
                            onRescanSkills = { skillsScanToken++ },
                            palette = palette,
                            ed = ed,
                            cardBg = cardBg,
                            hairline = hairline,
                            providerName = { id, name -> providerName(id, name) },
                            onBusyMessage = { busyMessage = it },
                            onAddMcp = { addingMcp = true; editingMcp = null },
                            onEditMcp = { editingMcp = it; addingMcp = false },
                            onAddPrompt = { addingPrompt = true; editingPrompt = null },
                            onEditPrompt = { editingPrompt = it; addingPrompt = false },
                            onAddSkill = { addingSkill = true },
                            onRequestDeleteSkill = { deletingSkill = it },
                            onOpenImport = { importDialogOpen = true },
                            onToast = onToast,
                        )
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

        if (showModelAssistant) {
            ModelSetupDialog(
                app = app, palette = palette, setup = setup, currentModel = if (setup) activeChatModel else
                    ai.sol.next.os.SolPermissionBootstrap.mobileChatModel(app),
                onDismiss = { showModelAssistant = false },
                onManual = { showModelAssistant = false; addingNewProfile = true },
                onSuccess = {
                    showModelAssistant = false
                    if (setup) finishAfterSetup = true
                    onToast(it)
                },
            )
        }
        confirmResetCcGen?.let { expectedGen ->
            AlertDialog(
                onDismissRequest = { confirmResetCcGen = null },
                title = { Text(solTr("确认重置模型配置存储？", "Reset model profiles storage?")) },
                text = {
                    Text(
                        solTr(
                            "这将永久清空无法读取的加密模型配置文件，且无法撤销。建议先尝试「重试加载」。",
                            "This will permanently wipe the unreadable encrypted model profiles file and cannot be undone. Try Retry load first.",
                        ),
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirmResetCcGen = null
                            scope.launch {
                                val (didReset, stillFailed) = withContext(Dispatchers.IO) {
                                    val resetOk = ccStore.resetCorruptedStorageChecked(expectedGeneration = expectedGen)
                                    resetOk to ccStore.isStorageLoadFailed()
                                }
                                onToast(
                                    when {
                                        didReset -> message("已重置模型配置存储", "Model profiles storage reset")
                                        !stillFailed -> message("模型配置已自动恢复，已保留原有数据", "Model profiles storage already recovered; existing data preserved")
                                        else -> message("存储状态已变化，请刷新后重试", "Storage state changed; please retry")
                                    },
                                )
                            }
                        },
                    ) { Text(solTr("确认重置", "Reset"), color = palette.red) }
                },
                dismissButton = {
                    TextButton(onClick = { confirmResetCcGen = null }) { Text(solTr("取消", "Cancel")) }
                },
            )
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
                        val targetId = selected.id
                        deleteProfile = null
                        scope.launch {
                            val (ok, persistErr) = withContext(Dispatchers.IO) {
                                ccStore.deleteProfile(targetId) to ccStore.lastPersistError.value
                            }
                            onToast(
                                if (ok && persistErr.isNullOrBlank()) deleted
                                else ccSwitchPersistFailureMessage("无法删除此配置", "This profile cannot be deleted").ifBlank { failed },
                            )
                        }
                    }) { Text(solTr("删除", "Delete"), color = palette.red) }
                },
                dismissButton = {
                    TextButton(onClick = { deleteProfile = null }) { Text(solTr("取消", "Cancel")) }
                },
            )
        }

        // ── Inline Official Provider Sign-In Overlay ──
        officialLoginSpec?.let { spec ->
            OfficialProviderLoginOverlay(
                app = app,
                spec = spec,
                palette = palette,
                ed = ed,
                hairline = hairline,
                onDismiss = {
                    focus.clearFocus(force = true)
                    officialLoginSpec = null
                },
                onSaved = { msg ->
                    focus.clearFocus(force = true)
                    officialLoginSpec = null
                    onToast(msg)
                },
                onToast = onToast,
            )
        }

        // ── Inline Add / Edit CC-Switch Provider Overlay ──
        if (addingNewProfile || editingProfile != null) {
            CcSwitchProfileEditorOverlay(
                app = app,
                palette = palette,
                ed = ed,
                existing = editingProfile,
                ccState = ccState,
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
                onToast = onToast,
            )
        }

        // ── Inline Quick Swap Model Overlay ──
        quickSwapProfile?.let { target ->
            QuickSwapModelOverlay(
                profile = target,
                palette = palette,
                ed = ed,
                canvasBg = canvasBg,
                hairline = hairline,
                onDismiss = {
                    focus.clearFocus(force = true)
                    quickSwapProfile = null
                },
                onApply = { newModel, onError ->
                    val targetId = target.id
                    val isActiveChat = !externalChat && ccState.activeChatProfileId == targetId
                    scope.launch {
                        val (updated, persistErr) = withContext(Dispatchers.IO) {
                            val swapped = ccStore.quickSwapModelId(targetId, newModel)
                            val err = ccStore.lastPersistError.value
                            if (swapped != null && err.isNullOrBlank() && targetId.startsWith("settings_")) {
                                val sid = targetId.removePrefix("settings_")
                                val mirror = app.settings.customModelProfiles.value.firstOrNull { it.id == sid }
                                if (mirror != null) {
                                    app.settings.updateCustomModelProfile(
                                        profileId = sid,
                                        displayName = swapped.name,
                                        baseUrl = swapped.baseUrl,
                                        modelId = swapped.chatModel,
                                        apiKey = swapped.apiKey,
                                        protocol = swapped.protocol,
                                        effort = mirror.effort,
                                        authMode = mirror.authMode,
                                        subscriptionProvider = mirror.subscriptionProvider,
                                        activateNow = isActiveChat,
                                    )
                                }
                            }
                            swapped to err
                        }
                        if (updated != null && persistErr.isNullOrBlank()) {
                            focus.clearFocus(force = true)
                            quickSwapProfile = null
                            onToast(message("已切换模型", "Model updated") + " · " + updated.chatModel)
                        } else {
                            val errMsg = ccSwitchPersistFailureMessage("无法切换模型", "Could not update model")
                            onError(errMsg)
                            onToast(errMsg)
                        }
                    }
                },
            )
        }

        // ── Inline Add / Edit MCP Server Overlay ──
        if (addingMcp || editingMcp != null) {
            val currentEditingMcp = editingMcp
            val matchingTemplate = currentEditingMcp?.takeIf { existing ->
                SolCcSwitchExtrasStore.MCP_TEMPLATES.any { it.id == existing.id }
            }
            McpServerEditorOverlay(
                existing = currentEditingMcp,
                palette = palette,
                ed = ed,
                canvasBg = canvasBg,
                hairline = hairline,
                onDismiss = {
                    focus.clearFocus(force = true)
                    addingMcp = false
                    editingMcp = null
                },
                onSave = { entry, onError ->
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            if (currentEditingMcp == null) {
                                extrasStore.createMcpServer(entry)
                            } else {
                                extrasStore.updateMcpServer(currentEditingMcp.id, entry)
                            }
                        }
                        val saved = res.getOrNull()
                        if (saved != null) {
                            focus.clearFocus(force = true)
                            addingMcp = false
                            editingMcp = null
                            onToast(message("MCP 服务已保存", "MCP server saved") + " · " + saved.name)
                        } else {
                            val rawErr = res.exceptionOrNull()?.message?.trim().orEmpty()
                            val err = if (rawErr.isNotEmpty()) {
                                SolZeroBlindspotLocalizer.tr(language, rawErr)
                            } else {
                                extrasPersistFailureMessage(
                                    "MCP 服务保存失败，存储已锁定或写入异常",
                                    "Could not save MCP server. Storage is locked or write failed.",
                                )
                            }
                            onError(err)
                            onToast(err)
                        }
                    }
                },
                onResetToDefaults = matchingTemplate?.let { existing ->
                    { onError ->
                        scope.launch {
                            val restored = withContext(Dispatchers.IO) {
                                extrasStore.resetMcpTemplateToDefaults(existing.id, existing.enabled)
                            }
                            if (restored != null) {
                                focus.clearFocus(force = true)
                                addingMcp = false
                                editingMcp = null
                                onToast(message("已恢复默认模板", "Template reset to defaults") + " · " + restored.name)
                            } else {
                                val err = extrasPersistFailureMessage(
                                    "恢复默认模板失败，存储已锁定或写入异常",
                                    "Could not reset template. Storage is locked or write failed.",
                                )
                                onError(err)
                                onToast(err)
                            }
                        }
                    }
                },
            )
        }

        // ── Inline Add / Edit Prompt Preset Overlay ──
        if (addingPrompt || editingPrompt != null) {
            PromptPresetEditorOverlay(
                existing = editingPrompt,
                palette = palette,
                ed = ed,
                canvasBg = canvasBg,
                hairline = hairline,
                onDismiss = {
                    focus.clearFocus(force = true)
                    addingPrompt = false
                    editingPrompt = null
                },
                onSave = { entry, onError ->
                    scope.launch {
                        val saved = withContext(Dispatchers.IO) {
                            app.ccSwitchExtras.upsertPrompt(entry)
                        }
                        if (saved != null) {
                            focus.clearFocus(force = true)
                            addingPrompt = false
                            editingPrompt = null
                            onToast(message("提示词已保存", "Prompt saved") + " · " + saved.name)
                        } else {
                            val err = extrasPersistFailureMessage(
                                "提示词保存失败，存储已锁定或写入异常",
                                "Could not save prompt. Storage is locked or write failed.",
                            )
                            onError(err)
                            onToast(err)
                        }
                    }
                },
            )
        }

        // ── Inline New Local Skill Overlay ──
        if (addingSkill) {
            NewLocalSkillOverlay(
                palette = palette,
                ed = ed,
                canvasBg = canvasBg,
                hairline = hairline,
                onDismiss = {
                    focus.clearFocus(force = true)
                    addingSkill = false
                },
                onCreate = { slug, title, desc, body, onError ->
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            val primaryHome = resolveCodexHomesWithFallback(context, app).first()
                            app.ccSwitchExtras.createLocalSkill(File(primaryHome, "skills"), slug, title, desc, body)
                        }
                        if (res.isSuccess) {
                            focus.clearFocus(force = true)
                            addingSkill = false
                            skillsScanToken++
                            onToast(message("本地技能已创建", "Local skill created") + " · " + slug.trim())
                        } else {
                            val err = res.exceptionOrNull()
                            if (err is FileAlreadyExistsException) {
                                onError(message("该技能标识已存在，请更换标识", "A skill with this slug already exists. Choose another slug."))
                            } else {
                                onError(message("创建失败，请检查 slug 格式（2-48 位小写字母、数字或连字符）", "Creation failed. Check slug format (2-48 lowercase letters, digits, or hyphens)."))
                            }
                        }
                    }
                },
            )
        }

        // ── Delete Local Skill Confirmation Dialog ──
        deletingSkill?.let { target ->
            AlertDialog(
                onDismissRequest = { deletingSkill = null },
                title = { Text(solTr("删除本地技能？", "Delete local skill?")) },
                text = { Text("${target.name} (${target.slug})") },
                confirmButton = {
                    TextButton(onClick = {
                        deletingSkill = null
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                val roots = resolveCodexHomesWithFallback(context, app)
                                app.ccSwitchExtras.deleteLocalSkill(File(target.skillDirPath), roots)
                            }
                            skillsScanToken++
                            onToast(
                                if (ok) message("本地技能已删除", "Local skill deleted")
                                else message("无法删除该本地技能", "Could not delete local skill"),
                            )
                        }
                    }) { Text(solTr("删除", "Delete"), color = palette.red) }
                },
                dismissButton = {
                    TextButton(onClick = { deletingSkill = null }) { Text(solTr("取消", "Cancel")) }
                },
            )
        }

        // ── Inline Unified Import Overlay (ccswitch:// / solnext:// / Profiles JSON / Extras JSON) ──
        if (importDialogOpen) {
            val importedLinkMsg = solTr("已导入模型配置链接", "Imported profile link")
            val importedProfilesMsg = solTr("已导入模型配置备份", "Imported profiles backup")
            val importedExtrasMsg = solTr("已导入 MCP 与提示词备份", "Imported MCP & prompts backup")
            val badFormat = solTr("无法导入，请检查链接、JSON 或 CC Switch 备份是否完整", "Check the link, JSON, or CC Switch backup.")
            val canImport = !importing && (importDraft.isNotBlank() || importFileUri != null)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x88000000))
                    .clickable { if (!importing) closeImport() }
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
                            text = solTr("导入配置 / 链接 / 备份", "Import profile, link, or backup"),
                            style = SolType.Title.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink,
                        )
                        Surface(
                            onClick = { importFilePicker.launch(arrayOf("*/*")) },
                            enabled = !importing,
                            shape = RoundedCornerShape(12.dp),
                            color = ed.segmentTrack,
                            border = BorderStroke(0.7.dp, hairline),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = if (importFileUri == null) {
                                    solTr("选择 CC Switch SQL / SQLite 备份或配置 JSON", "Choose a CC Switch SQL / SQLite backup or profile JSON")
                                } else {
                                    solTr("已选择：${importFileName.ifBlank { "CC Switch 备份" }}", "Selected: ${importFileName.ifBlank { "CC Switch backup" }}")
                                },
                                style = SolType.Micro,
                                color = palette.ink,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        StudioLabeledField(
                            label = solTr("也可粘贴 ccswitch:// / solnext:// 链接、模型 JSON 或 SQL 备份", "Or paste a ccswitch:// or solnext:// link, profile JSON, or SQL backup"),
                            value = importDraft,
                            readOnly = importing,
                            singleLine = false,
                            onValueChange = { importDraft = it; importFileUri = null; importFileName = ""; importErrorDetail = null },
                            placeholder = solTr("ccswitch://v1/import?... 或 {...}", "ccswitch://v1/import?... or {...}"),
                            secret = true,
                            palette = palette,
                            hairline = hairline,
                        )
                        if (!importErrorDetail.isNullOrBlank()) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = palette.redSoft,
                                border = BorderStroke(0.7.dp, palette.red.copy(alpha = 0.45f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = importErrorDetail.orEmpty(),
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.5.sp),
                                    color = palette.red,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Surface(
                                enabled = !importing,
                                onClick = { closeImport() },
                                shape = RoundedCornerShape(12.dp),
                                color = ed.segmentTrack,
                                modifier = Modifier.weight(1f),
                            ) {
                                Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                                    Text(solTr("取消", "Cancel"), style = SolType.Micro, color = palette.ink)
                                }
                            }
                            Surface(
                                enabled = canImport,
                                onClick = {
                                    if (importing) return@Surface
                                    var raw = importDraft.trim().removePrefix("\uFEFF").trimStart()
                                    val selectedUri = importFileUri
                                    if (raw.isEmpty() && selectedUri == null) return@Surface
                                    importing = true
                                    importErrorDetail = null
                                    scope.launch {
                                        fun formatProfileCounts(r: SolCcSwitchStore.ImportResult): String =
                                            "${message("导入", "Imported")} ${r.importedCount} · " +
                                                "${message("跳过", "Skipped")} ${r.skippedCount} · " +
                                                "${message("失败", "Failed")} ${r.failedCount} · " +
                                                "${message("中止", "Aborted")} ${r.abortedCount}"
                                        if (selectedUri != null) {
                                            val fileOutcome = runCatching {
                                                withContext(Dispatchers.IO) {
                                                    val file = File.createTempFile("ccswitch-import-", ".bin", context.cacheDir)
                                                    try {
                                                        val input = context.contentResolver.openInputStream(selectedUri)
                                                            ?: throw IllegalArgumentException("无法读取所选备份文件")
                                                        input.use { source ->
                                                            java.io.FileOutputStream(file).use { output ->
                                                                val buffer = ByteArray(65_536)
                                                                var total = 0L
                                                                while (true) {
                                                                    val count = source.read(buffer)
                                                                    if (count < 0) break
                                                                    total += count
                                                                    require(total <= 64L * 1024 * 1024) { "备份文件超过 64 MiB" }
                                                                    output.write(buffer, 0, count)
                                                                }
                                                            }
                                                        }
                                                        val magic = ByteArray(16)
                                                        val read = java.io.FileInputStream(file).use { it.read(magic) }
                                                        val isSqlite = read >= 16 && String(magic, Charsets.US_ASCII) == "SQLite format 3\u0000"
                                                        if (isSqlite) {
                                                            null to ccStore.importCcSwitchDatabaseDetailed(file)
                                                        } else {
                                                            file.readText(Charsets.UTF_8).trim().removePrefix("\uFEFF").trimStart() to null
                                                        }
                                                    } finally {
                                                        file.delete()
                                                    }
                                                }
                                            }.getOrElse { error ->
                                                importing = false
                                                val detail = safeReport(error.message.orEmpty().ifBlank { badFormat })
                                                importErrorDetail = detail
                                                onToast(detail)
                                                return@launch
                                            }
                                            raw = fileOutcome.first.orEmpty()
                                            val fileImport = fileOutcome.second
                                            if (fileImport != null) {
                                                importing = false
                                                if (fileImport.ok) {
                                                    closeImport()
                                                    onToast(safeReport(importedProfilesMsg + " · " + formatProfileCounts(fileImport)))
                                                } else {
                                                    val detail = safeReport(fileImport.message.ifBlank { badFormat } + " · " + formatProfileCounts(fileImport))
                                                    importErrorDetail = detail
                                                    onToast(detail)
                                                }
                                                return@launch
                                            }
                                        }
                                        if (raw.isBlank()) {
                                            importing = false
                                            val detail = safeReport(badFormat)
                                            importErrorDetail = detail
                                            onToast(detail)
                                            return@launch
                                        }
                                        fun formatExtrasCounts(r: SolCcSwitchExtrasStore.ExtrasImportResult): String {
                                            val totalImported = r.importedMcpCount + r.importedPromptCount
                                            return "${message("导入", "Imported")} $totalImported " +
                                                "(MCP ${r.importedMcpCount} / ${message("提示词", "Prompts")} ${r.importedPromptCount}) · " +
                                                "${message("跳过", "Skipped")} ${r.skippedCount} · " +
                                                "${message("失败", "Failed")} ${r.failedCount} · " +
                                                "${message("中止", "Aborted")} ${r.abortedCount}"
                                        }
                                        val isDeepLink = raw.startsWith("ccswitch://", ignoreCase = true) ||
                                            raw.startsWith("solnext://", ignoreCase = true)
                                        if (isDeepLink) {
                                            val dlRes = withContext(Dispatchers.IO) {
                                                ccStore.importDeepLinkDetailed(raw)
                                            }
                                            importing = false
                                            if (dlRes.ok) {
                                                closeImport()
                                                onToast(safeReport(dlRes.message).ifBlank { importedLinkMsg })
                                            } else {
                                                val err = safeReport(dlRes.message).ifBlank { badFormat }
                                                importErrorDetail = err
                                                onToast(err)
                                            }
                                            return@launch
                                        }
                                        val jsonObj = withContext(Dispatchers.IO) {
                                            if (raw.startsWith("{")) runCatching { JSONObject(raw) }.getOrNull() else null
                                        }
                                        val hasExtras = jsonObj != null && (jsonObj.has("mcpServers") || jsonObj.has("prompts"))
                                        val hasProfiles = jsonObj != null && jsonObj.has("profiles")
                                        val hasCcProvider = !hasProfiles && jsonObj != null &&
                                            listOf("settingsConfig", "settings_config", "env", "auth", "baseUrl", "baseURL", "base_url", "endpoint", "options").any(jsonObj::has)
                                        when {
                                            hasExtras && hasProfiles -> {
                                                val (profRes, extrasRes) = withContext(Dispatchers.IO) {
                                                    val p = ccStore.importProfilesJsonDetailed(raw)
                                                    val e = extrasStore.importExtrasJsonDetailed(raw)
                                                    p to e
                                                }
                                                importing = false
                                                val profCounts = formatProfileCounts(profRes)
                                                val extrasCounts = formatExtrasCounts(extrasRes)
                                                val allClean = profRes.ok &&
                                                    profRes.failedCount == 0 &&
                                                    profRes.abortedCount == 0 &&
                                                    extrasRes.ok &&
                                                    extrasRes.failedCount == 0 &&
                                                    extrasRes.abortedCount == 0
                                                if (allClean) {
                                                    closeImport()
                                                    onToast(
                                                        safeReport(
                                                            message("已全部导入", "Import complete") + " · " +
                                                                message("模型配置", "Profiles") + ": " + profCounts + " | " +
                                                                message("工具配置", "Tools") + ": " + extrasCounts,
                                                        ),
                                                    )
                                                } else {
                                                    val detail = buildString {
                                                        append(message("模型配置", "Profiles")).append(": ").append(profCounts)
                                                        if (profRes.message.isNotBlank()) {
                                                            append(" (").append(profRes.message).append(")")
                                                        }
                                                        append("\n")
                                                        append(message("工具配置", "Tools")).append(": ").append(extrasCounts)
                                                        if (extrasRes.message.isNotBlank()) {
                                                            append(" (").append(extrasRes.message).append(")")
                                                        }
                                                    }
                                                    importErrorDetail = safeReport(detail)
                                                    onToast(message("部分或全部导入失败，请查看详情", "Some or all sections failed to import. See details."))
                                                }
                                            }
                                            hasExtras -> {
                                                val extrasRes = withContext(Dispatchers.IO) {
                                                    extrasStore.importExtrasJsonDetailed(raw)
                                                }
                                                importing = false
                                                val extrasCounts = formatExtrasCounts(extrasRes)
                                                if (extrasRes.ok && extrasRes.failedCount == 0 && extrasRes.abortedCount == 0) {
                                                    closeImport()
                                                    onToast(safeReport(importedExtrasMsg + " · " + extrasCounts))
                                                } else {
                                                    val detail = buildString {
                                                        append(extrasCounts)
                                                        if (extrasRes.message.isNotBlank()) {
                                                            append("\n").append(extrasRes.message)
                                                        }
                                                    }
                                                    importErrorDetail = safeReport(detail)
                                                    onToast(message("工具配置导入未全部成功，请查看详情", "Tools import had errors. See details."))
                                                }
                                            }
                                            hasCcProvider -> {
                                                val result = withContext(Dispatchers.IO) {
                                                    ccStore.importProviderJsonDetailed(raw)
                                                }
                                                importing = false
                                                if (result.ok) {
                                                    closeImport()
                                                    onToast(safeReport(result.message.ifBlank { importedProfilesMsg }))
                                                } else {
                                                    val detail = safeReport(result.message.ifBlank { badFormat })
                                                    importErrorDetail = detail
                                                    onToast(detail)
                                                }
                                            }
                                            else -> {
                                                val profRes = withContext(Dispatchers.IO) {
                                                    ccStore.importProfilesJsonDetailed(raw)
                                                }
                                                importing = false
                                                val profCounts = formatProfileCounts(profRes)
                                                if (profRes.ok && profRes.failedCount == 0 && profRes.abortedCount == 0) {
                                                    closeImport()
                                                    onToast(safeReport(importedProfilesMsg + " · " + profCounts))
                                                } else {
                                                    val detail = buildString {
                                                        append(profCounts)
                                                        if (profRes.message.isNotBlank()) {
                                                            append("\n").append(profRes.message)
                                                        }
                                                    }
                                                    importErrorDetail = safeReport(detail)
                                                    onToast(message("模型配置导入未全部成功，请查看详情", "Profile import had errors. See details."))
                                                }
                                            }
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                color = if (canImport) ed.obsidianBg else ed.segmentTrack,
                                modifier = Modifier.weight(1f),
                            ) {
                                Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                                    Text(
                                        text = if (importing) solTr("导入中…", "Importing…") else solTr("导入", "Import"),
                                        style = SolType.Micro.copy(fontWeight = FontWeight.SemiBold),
                                        color = if (canImport) ed.obsidianFg else palette.ink3,
                                    )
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

/**
 * Prominent official account and API access hub at the top of Model Configuration:
 * 1. ChatGPT sign-in for Codex CLI / Web with separate Skydive connection status.
 * 2. Rich **15 Official Provider Logins** strip / expandable grid (OpenRouter 1-tap OAuth,
 *    GitHub Copilot, Google Gemini, Claude, DeepSeek, xAI Grok, Qwen, Kimi, Zhipu GLM,
 *    Volcengine Ark/Doubao, MiniMax, Mistral AI, Groq, Cloudflare Workers AI, SiliconFlow).
 */
@Composable
private fun OfficialAccountLoginHubCard(
    app: SolNextApp,
    ccProfiles: List<SolCcSwitchStore.ProviderProfile>,
    palette: OrbitPalette,
    ed: OrbitEditorialPalette,
    cardBg: Color,
    hairline: Color,
    onSelectProvider: (SolSubscriptionOAuthManager.SubscriptionProviderSpec) -> Unit,
    onToast: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val language = LocalSolLanguage.current
    fun message(zh: String, en: String) = SolZeroBlindspotLocalizer.tr(language, zh, en)

    val accountState by app.auth.account.collectAsState()
    val currentOwnerId = remember(accountState?.uid) {
        accountState?.uid?.trim()?.takeIf { it.isNotEmpty() } ?: SolOpenAiPkceLogin.LOCAL_GUEST_OWNER_ID
    }
    val authRev by SolOpenAiPkceLogin.authRevision.collectAsState()
    val authSyncResultRaw by SolOpenAiPkceLogin.lastAuthSyncResult.collectAsState()
    val authSyncResult = authSyncResultRaw?.takeIf { it.ownerId == currentOwnerId }
    val chatGptAuthSnapshot by produceState(
        initialValue = Pair(false, null as String?),
        key1 = context,
        key2 = authRev,
        key3 = currentOwnerId,
    ) {
        value = withContext(Dispatchers.IO) {
            val signed = SolOpenAiPkceLogin.hasOfficialChatGptAuth(context)
            val ws = if (signed) SolOpenAiPkceLogin(context).currentWorkspaceId() else null
            signed to ws
        }
    }
    val chatGptSignedIn = chatGptAuthSnapshot.first
    val workspaceId = chatGptAuthSnapshot.second
    var retryingAuthSync by remember { mutableStateOf(false) }
    val skydiveState by SolOfficialSkydiveService.state.collectAsState()
    val helperConnected by app.bgHelper.connected.collectAsState()

    val otherProviders = remember {
        SolSubscriptionOAuthManager.PROVIDERS.filter { it.id != "chatgpt_plus" }
    }
    var expandedAll by remember { mutableStateOf(false) }
    var categoryFilter by remember { mutableStateOf("all") }

    val configuredOrigins = remember(ccProfiles) {
        ccProfiles.filter { it.apiKey.isNotBlank() }.mapNotNull { ccOrigin(it.baseUrl) }.toSet()
    }
    val configuredKinds = remember(ccProfiles) {
        ccProfiles.filter { it.apiKey.isNotBlank() }.map { it.kind.lowercase() }.toSet()
    }
    val hasCloudflare = remember(ccProfiles) {
        ccProfiles.any { it.apiKey.isNotBlank() && it.baseUrl.contains("api.cloudflare.com", ignoreCase = true) }
    }
    fun isProviderConnected(spec: SolSubscriptionOAuthManager.SubscriptionProviderSpec): Boolean {
        if (spec.id.lowercase() in configuredKinds) return true
        if (spec.id == "cloudflare_workers_ai") return hasCloudflare
        return ccOrigin(spec.baseUrl)?.let { it in configuredOrigins } == true
    }

    val filteredProviders = remember(otherProviders, categoryFilter) {
        if (categoryFilter == "all") otherProviders else otherProviders.filter { it.category == categoryFilter }
    }

    val bannerBg = lerp(palette.surface, palette.greenSoft, 0.5f)
    val bannerBorder = if (chatGptSignedIn) palette.green.copy(alpha = 0.3f) else hairline

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = cardBg,
        border = BorderStroke(0.7.dp, hairline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StudioSectionTitle(solTr("官方账号与 API 接入", "Accounts and API access"), OrbitIconKind.GRID_LIBRARY, palette)

            // ── Featured ChatGPT / OpenAI Official Login Banner ──
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = if (chatGptSignedIn) bannerBg else lerp(palette.surface, palette.surfaceHigh, 0.56f),
                border = BorderStroke(if (chatGptSignedIn) 1.1.dp else 0.7.dp, bannerBorder),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(13.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        SolServiceBrandBadge(
                            brandId = "openai",
                            size = 36.dp,
                            isDark = palette.isDark,
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "ChatGPT / OpenAI",
                                style = SolType.Body.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (chatGptSignedIn) {
                                    if (workspaceId.isNullOrBlank()) solTr("ChatGPT 官方账号", "ChatGPT account")
                                    else solTr("工作区", "Workspace") + " · " + workspaceId.take(12)
                                } else {
                                    solTr(
                                        "通过浏览器登录，启动时检查 Skydive 权限。",
                                        "Sign in through your browser. Skydive checks access at launch.",
                                    )
                                },
                                style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                                color = if (chatGptSignedIn) palette.green else palette.ink2,
                            )
                        }
                        if (chatGptSignedIn) Surface(
                            shape = CircleShape,
                            color = palette.greenSoft,
                        ) {
                            Text(
                                text = skydiveState.accountBadge(),
                                style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                                color = if (chatGptSignedIn) palette.green else palette.ink2,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }

                    if (chatGptSignedIn) {
                        CodexSubscriptionChoice(app, palette, onToast)
                        OfficialSkydiveStatus(skydiveState, palette.blue, palette.red)
                    }

                    val failedSyncHomes = authSyncResult?.failedHomes.orEmpty()
                    if (chatGptSignedIn && failedSyncHomes.isNotEmpty()) {
                        val warnBg = if (palette.isDark) Color(0xFF2D2212) else Color(0xFFFFF4E5)
                        val warnInk = if (palette.isDark) Color(0xFFFBBF24) else Color(0xFFB45309)
                        Surface(
                            shape = RoundedCornerShape(13.dp),
                            color = warnBg,
                            border = BorderStroke(0.8.dp, warnInk.copy(alpha = 0.45f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(11.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = solTr("部分 Codex 目录登录态同步失败", "Some Codex directories failed to sync auth") + " (${failedSyncHomes.size})",
                                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                    color = warnInk,
                                )
                                Text(
                                    text = solTr(
                                        "点击重试同步以修复 Codex CLI/Web 登录态。",
                                        "Tap Retry sync to restore Codex CLI/Web sign-in.",
                                    ),
                                    style = SolType.Micro.copy(fontSize = 11.sp, lineHeight = 15.5.sp),
                                    color = palette.ink2,
                                )
                                Surface(
                                    enabled = !retryingAuthSync,
                                    onClick = {
                                        if (retryingAuthSync) return@Surface
                                        retryingAuthSync = true
                                        scope.launch {
                                            val res = withContext(Dispatchers.IO) {
                                                SolOpenAiPkceLogin.retrySyncCodexAuthHomes(context)
                                            }
                                            retryingAuthSync = false
                                            onToast(
                                                if (res.allSucceeded) {
                                                    message("Codex 目录同步已恢复", "Codex directory sync recovered")
                                                } else {
                                                    message("部分 Codex 目录仍同步失败，请稍后重试", "Some Codex directories still failed to sync. Try again later.")
                                                },
                                            )
                                        }
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    color = warnInk.copy(alpha = if (palette.isDark) 0.22f else 0.14f),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Box(
                                        modifier = Modifier.padding(vertical = 8.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = if (retryingAuthSync) solTr("同步中…", "Syncing…") else solTr("重试同步", "Retry sync"),
                                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                            color = warnInk,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (!chatGptSignedIn) {
                        Surface(
                            onClick = {
                                SolSkydiveLaunchActivity.launchSignIn(context, switchWorkspace = false)
                            },
                            shape = RoundedCornerShape(12.dp),
                            color = ed.obsidianBg,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Box(
                                modifier = Modifier.padding(vertical = 11.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = solTr("官方 ChatGPT 一键登录", "Sign In with ChatGPT"),
                                    style = SolType.Body.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                                    color = ed.obsidianFg,
                                )
                            }
                        }
                    } else {
                        Surface(
                            onClick = {
                                if (skydiveState.canStop) {
                                    SolOfficialSkydiveService.stop(context)
                                    onToast(message("已停止官方原生 Skydive", "Official Native Skydive stopped"))
                                } else {
                                    val micGranted = ContextCompat.checkSelfPermission(
                                        context,
                                        Manifest.permission.RECORD_AUDIO,
                                    ) == PackageManager.PERMISSION_GRANTED
                                    when {
                                        helperConnected && micGranted -> {
                                            SolOfficialSkydiveService.startOnVirtualScreen(app)
                                        }
                                        helperConnected -> {
                                            context.startActivity(
                                                Intent(context, SolSkydiveLaunchActivity::class.java).apply {
                                                    action = SolSkydiveLaunchActivity.ACTION_START_SMART
                                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                },
                                            )
                                        }
                                        else -> {
                                            SolSkydiveLaunchActivity.launchSkydive(context)
                                        }
                                    }
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            color = ed.obsidianBg,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Box(
                                modifier = Modifier.padding(vertical = 11.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = if (skydiveState.canStop) {
                                        solTr("停止官方原生 Skydive", "Stop Official Native Skydive")
                                    } else {
                                        solTr("启动官方原生 Skydive", "Start Official Native Skydive")
                                    },
                                    style = SolType.Body.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                                    color = ed.obsidianFg,
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            StudioMiniToolButton(
                                label = solTr("切换工作区", "Switch Workspace"),
                                bg = ed.segmentTrack,
                                fg = palette.ink,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    SolSkydiveLaunchActivity.launchSignIn(context, switchWorkspace = true)
                                },
                            )
                            StudioMiniToolButton(
                                label = solTr("退出登录", "Sign Out"),
                                bg = palette.redSoft,
                                fg = palette.red,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    SolOfficialSkydiveService.stop(context)
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            SolOpenAiPkceLogin(context).signOut()
                                        }
                                        onToast(message("已退出 ChatGPT 官方登录", "Signed out of ChatGPT official account"))
                                    }
                                },
                            )
                        }
                    }
                }
            }

            // ── Rich Official Provider Login Strip (All 15 Other Official Providers) ──
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    modifier = Modifier.weight(1f),
                    text = solTr("更多官方 API 接入", "More API providers"),
                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink2,
                )
                Surface(
                    onClick = { expandedAll = !expandedAll },
                    shape = CircleShape,
                    color = ed.segmentTrack,
                ) {
                    Text(
                        text = if (expandedAll) {
                            solTr("收起列表", "Collapse")
                        } else {
                            solTr("展开全部 ${otherProviders.size} 家", "Show all ${otherProviders.size}")
                        },
                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                        color = palette.ink,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }

            fun handleProviderTap(spec: SolSubscriptionOAuthManager.SubscriptionProviderSpec) {
                if (spec.id == "openrouter") {
                    scope.launch {
                        val opened = withContext(Dispatchers.IO) {
                            app.subscriptionOAuth.launchOpenRouterPkceLogin(context)
                        }
                        onToast(
                            if (opened) {
                                message(
                                    "已打开 OpenRouter 官方一键 OAuth，授权后将自动保存并启用",
                                    "Opened OpenRouter 1-tap OAuth — profile will activate automatically after approval",
                                )
                            } else {
                                message("无法打开系统浏览器", "Unable to open browser")
                            },
                        )
                    }
                } else {
                    onSelectProvider(spec)
                }
            }

            if (!expandedAll) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    items(otherProviders, key = { "official_chip_${it.id}" }) { spec ->
                        val connected = isProviderConnected(spec)
                        Surface(
                            onClick = { handleProviderTap(spec) },
                            shape = RoundedCornerShape(14.dp),
                            color = lerp(palette.surface, palette.surfaceHigh, 0.56f),
                            border = BorderStroke(
                                width = if (connected) 1.dp else 0.7.dp,
                                color = if (connected) palette.green.copy(alpha = 0.55f) else hairline,
                            ),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                SolServiceBrandBadge(
                                    brandId = inferProviderBrandId(spec.id, spec.baseUrl, spec.defaultModel),
                                    size = 26.dp,
                                    isDark = palette.isDark,
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = solTr(spec.name, spec.nameEn),
                                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                            color = palette.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (connected) {
                                            Box(
                                                modifier = Modifier
                                                    .size(6.dp)
                                                    .clip(CircleShape)
                                                    .background(Color(0xFF10B981)),
                                            )
                                        }
                                    }
                                    Text(
                                        text = solTr(spec.badge, spec.badgeEn),
                                        style = SolType.Micro.copy(fontSize = 10.5.sp),
                                        color = if (spec.supportsDirectPkce) palette.blue else palette.ink3,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(
                        "all" to solTr("全部", "All"),
                        "direct_oauth" to solTr("一键 OAuth", "1-Tap OAuth"),
                        "global" to solTr("国际官方", "Global"),
                        "china" to solTr("国内官方", "China"),
                    ).forEach { (cat, label) ->
                        val sel = categoryFilter == cat
                        Surface(
                            onClick = { categoryFilter = cat },
                            shape = CircleShape,
                            color = if (sel) ed.obsidianBg else ed.segmentTrack,
                        ) {
                            Text(
                                text = label,
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                color = if (sel) ed.obsidianFg else palette.ink,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    filteredProviders.chunked(2).forEach { pair ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            pair.forEach { spec ->
                                val connected = isProviderConnected(spec)
                                Surface(
                                    onClick = { handleProviderTap(spec) },
                                    shape = RoundedCornerShape(14.dp),
                                    color = lerp(palette.surface, palette.surfaceHigh, 0.56f),
                                    border = BorderStroke(
                                        width = if (connected) 1.dp else 0.7.dp,
                                        color = if (connected) palette.green.copy(alpha = 0.55f) else hairline,
                                    ),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        SolServiceBrandBadge(
                                            brandId = inferProviderBrandId(spec.id, spec.baseUrl, spec.defaultModel),
                                            size = 26.dp,
                                            isDark = palette.isDark,
                                        )
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                Text(
                                                    text = solTr(spec.name, spec.nameEn),
                                                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                                    color = palette.ink,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f, fill = false),
                                                )
                                                if (connected) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(6.dp)
                                                            .clip(CircleShape)
                                                            .background(Color(0xFF10B981)),
                                                    )
                                                }
                                            }
                                            Text(
                                                text = solTr(spec.badge, spec.badgeEn),
                                                style = SolType.Micro.copy(fontSize = 10.sp),
                                                color = if (spec.supportsDirectPkce) palette.blue else palette.ink3,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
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
        }
    }
}

/**
 * Clean modal overlay for signing into any official AI provider portal, storing the token
 * encrypted on-device, and activating it immediately across `SolCcSwitch` and `SolSettingsStore`.
 */
@Composable
private fun OfficialProviderLoginOverlay(
    app: SolNextApp,
    spec: SolSubscriptionOAuthManager.SubscriptionProviderSpec,
    palette: OrbitPalette,
    ed: OrbitEditorialPalette,
    hairline: Color,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
    onToast: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val language = LocalSolLanguage.current
    fun message(zh: String, en: String) = SolZeroBlindspotLocalizer.tr(language, zh, en)
    var saving by remember(spec.id) { mutableStateOf(false) }

    val existingSettings = remember(spec.id) {
        app.settings.customModelProfiles.value.firstOrNull {
            it.subscriptionProvider.equals(spec.id, ignoreCase = true) && ccOrigin(it.baseUrl) == ccOrigin(spec.baseUrl)
        }
    }
    val existingCc = remember(spec.id, existingSettings?.id) {
        val bySettings = existingSettings?.id?.let { sid ->
            app.ccSwitch.state.value.profiles.firstOrNull { it.id == "settings_$sid" }
        }
        bySettings ?: app.ccSwitch.state.value.profiles.firstOrNull {
            (it.id == "official_${spec.id}" || it.kind.equals(spec.id, ignoreCase = true)) &&
                ccOrigin(it.baseUrl) == ccOrigin(spec.baseUrl)
        }
    }
    val needsAccountId = spec.id == "cloudflare_workers_ai" || spec.baseUrl.contains("{account_id}", ignoreCase = true)
    var accountIdDraft by remember(spec.id) {
        mutableStateOf(
            extractCloudflareAccountId(existingSettings?.baseUrl ?: existingCc?.baseUrl.orEmpty()),
        )
    }
    var tokenDraft by remember(spec.id) { mutableStateOf("") }
    var showToken by remember(spec.id) { mutableStateOf(false) }
    var modelDraft by remember(spec.id) {
        mutableStateOf(
            SolProviderGateway.enforceDeepSeekV41Flash(
                existingCc?.chatModel?.ifBlank { existingSettings?.modelId.orEmpty() }
                    ?.ifBlank { spec.defaultModel }
                    ?: existingSettings?.modelId?.ifBlank { spec.defaultModel }
                    ?: spec.defaultModel,
                spec.baseUrl,
            ),
        )
    }
    var errorMsg by remember(spec.id) { mutableStateOf<String?>(null) }
    val hasSavedToken = !existingCc?.apiKey.isNullOrBlank() || !existingSettings?.apiKey.isNullOrBlank()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x88000000))
            .clickable { onDismiss() }
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = palette.surface,
            border = BorderStroke(0.8.dp, hairline),
            modifier = Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .padding(14.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {},
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SolServiceBrandBadge(
                        brandId = inferProviderBrandId(spec.id, spec.baseUrl, spec.defaultModel),
                        size = 42.dp,
                        isDark = palette.isDark,
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = solTr(spec.name, spec.nameEn),
                            style = SolType.Title.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink,
                        )
                        Text(
                            text = solTr(spec.badge, spec.badgeEn),
                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                            color = palette.blue,
                        )
                    }
                    TextButton(onClick = onDismiss) {
                        Text(solTr("关闭", "Close"), color = palette.blue, fontSize = 13.sp)
                    }
                }

                Text(
                    text = solTr(spec.subtitle, spec.subtitleEn),
                    style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 19.sp),
                    color = palette.ink2,
                )

                Surface(
                    onClick = {
                        val ok = app.subscriptionOAuth.openProviderPortal(context, spec)
                        if (ok) {
                            onToast(
                                message(
                                    "已打开服务商官方 API 页面，获取 API Key 或访问令牌后粘贴到下方保存",
                                    "Opened the provider's official API page. Paste its API key or access token below to save.",
                                ),
                            )
                        } else {
                            errorMsg = message("无法打开系统浏览器，请手动复制官方令牌", "Unable to open browser. Please paste your token manually.")
                        }
                    },
                    shape = RoundedCornerShape(13.dp),
                    color = palette.blueContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    ) {
                        OrbitIcon(OrbitIconKind.POP_OUT, palette.onBlueContainer, 17.dp)
                        Text(
                            text = solTr("打开官方 API 页面获取 Key / 令牌", "Get a key or token from the provider"),
                            textAlign = TextAlign.Center,
                            style = SolType.Body.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.onBlueContainer,
                        )
                    }
                }

                if (needsAccountId) {
                    StudioLabeledField(
                        label = solTr("Cloudflare 32 位 Account ID", "Cloudflare Account ID"),
                        value = accountIdDraft,
                        onValueChange = { accountIdDraft = it.trim(); errorMsg = null },
                        placeholder = solTr("在 Cloudflare Workers AI 控制台右侧复制", "Copy from Cloudflare Workers AI dashboard"),
                        palette = palette,
                        hairline = hairline,
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = if (hasSavedToken) {
                                solTr("官方访问令牌 / API Key（留空保留已保存密钥）", "Official Token / API Key (leave blank to keep saved)")
                            } else {
                                solTr("官方访问令牌 / API Key（本地硬件加密）", "Official Access Token / API Key (Hardware Encrypted)")
                            },
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                            color = palette.ink2,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = if (showToken) solTr("隐藏", "Hide") else solTr("显示", "Show"),
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                            color = palette.blue,
                            modifier = Modifier.clickable { showToken = !showToken }.padding(horizontal = 8.dp, vertical = 12.dp),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(13.dp))
                            .background(lerp(palette.surface, palette.surfaceHigh, 0.62f))
                            .border(0.7.dp, hairline, RoundedCornerShape(13.dp))
                            .padding(horizontal = 12.dp, vertical = 14.dp),
                    ) {
                        BasicTextField(
                            value = tokenDraft,
                            onValueChange = { tokenDraft = it; errorMsg = null },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                            textStyle = SolType.Body.copy(fontSize = 13.5.sp, color = palette.ink),
                            cursorBrush = SolidColor(palette.blue),
                            modifier = Modifier.fillMaxWidth(),
                            decorationBox = { inner ->
                                if (tokenDraft.isEmpty()) {
                                    Text(
                                        text = if (hasSavedToken) "••••••••" else solTr("粘贴官方访问令牌或 API Key", "Paste official token or API key"),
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

                StudioLabeledField(
                    label = solTr("默认模型 ID", "Default Model ID"),
                    value = modelDraft,
                    onValueChange = { modelDraft = it; errorMsg = null },
                    placeholder = spec.defaultModel,
                    palette = palette,
                    hairline = hairline,
                )

                if (!errorMsg.isNullOrBlank()) {
                    Text(
                        text = errorMsg.orEmpty(),
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        color = palette.red,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Surface(
                        onClick = onDismiss,
                        shape = RoundedCornerShape(12.dp),
                        color = ed.segmentTrack,
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(Modifier.padding(vertical = 11.dp), contentAlignment = Alignment.Center) {
                            Text(solTr("取消", "Cancel"), style = SolType.Micro, color = palette.ink)
                        }
                    }
                    Surface(
                        enabled = !saving,
                        onClick = {
                            if (saving) return@Surface
                            val resolvedUrl = if (needsAccountId) {
                                val cleanAcc = accountIdDraft.trim()
                                if (cleanAcc.isEmpty()) {
                                    errorMsg = message("请先填写 Cloudflare 32 位 Account ID", "Enter your Cloudflare Account ID first")
                                    return@Surface
                                }
                                SolGuidedServiceCatalog.buildCloudflareWorkersAiBaseUrl(cleanAcc)
                                    .ifBlank { spec.baseUrl.replace("{account_id}", cleanAcc, ignoreCase = true) }
                            } else {
                                spec.baseUrl
                            }
                            val cleanUrl = SolProviderGateway.normalizeGatewayBaseUrl(resolvedUrl)
                            if (!validCcEndpoint(cleanUrl)) {
                                errorMsg = message("请检查接口地址与账号配置", "Check endpoint URL and account ID")
                                return@Surface
                            }
                            val cleanKey = SolSettingsStore.normalizeApiKey(tokenDraft).ifBlank {
                                existingCc?.takeIf { ccOrigin(it.baseUrl) == ccOrigin(cleanUrl) }?.apiKey.orEmpty()
                                    .ifBlank { existingSettings?.takeIf { ccOrigin(it.baseUrl) == ccOrigin(cleanUrl) }?.apiKey.orEmpty() }
                            }
                            if (cleanKey.isBlank()) {
                                errorMsg = message("请先粘贴官方访问令牌或 API Key", "Paste your official access token or API key first")
                                return@Surface
                            }
                            val cleanModel = SolProviderGateway.enforceDeepSeekV41Flash(
                                modelDraft.trim().ifBlank { spec.defaultModel },
                                cleanUrl,
                            )
                            if (cleanModel.isBlank() || cleanModel.any { it.isISOControl() }) {
                                errorMsg = message("请填写有效的模型 ID", "Enter a valid model ID")
                                return@Surface
                            }
                            val providerDisplayName = message(spec.name, spec.nameEn)
                            saving = true
                            errorMsg = null
                            scope.launch {
                                val persistError = withContext(Dispatchers.IO) {
                                    if (app.ccSwitch.isStorageLoadFailed()) {
                                        return@withContext app.ccSwitch.lastPersistError.value
                                            ?: message("存储读取失败，请先重试加载或重置配置", "Storage failed to load; retry load or reset storage first")
                                    }
                                    val ccId = existingSettings?.id?.let { "settings_$it" } ?: existingCc?.id ?: "official_${spec.id}"
                                    app.ccSwitch.upsertProfile(
                                        id = ccId,
                                        name = providerDisplayName,
                                        kind = spec.id,
                                        category = "all",
                                        baseUrl = cleanUrl,
                                        protocol = spec.protocol,
                                        apiKey = cleanKey,
                                        chatModel = cleanModel,
                                        imageModel = null,
                                        videoModel = null,
                                        portalUrl = spec.authPortalUrl,
                                        activateFor = "chat",
                                    )
                                    val ccErr = app.ccSwitch.lastPersistError.value
                                    // A new mobile profile has a single source of truth. Keep pre-existing Settings mirrors in sync.
                                    if (ccErr.isNullOrBlank() && (existingSettings != null || !BuildConfig.SOL_CODEX_MOBILE)) {
                                        val savedSettings = if (existingSettings != null) {
                                            app.settings.updateCustomModelProfile(
                                                profileId = existingSettings.id,
                                                displayName = providerDisplayName,
                                                baseUrl = cleanUrl,
                                                modelId = cleanModel,
                                                apiKey = cleanKey,
                                                effort = existingSettings.effort.ifBlank { ai.sol.next.settings.defaultChatEffort },
                                                authMode = "subscription_oauth",
                                                subscriptionProvider = spec.id,
                                                protocol = spec.protocol,
                                                activateNow = true,
                                            )
                                        } else {
                                            app.settings.addCustomModelProfile(
                                                displayName = providerDisplayName,
                                                baseUrl = cleanUrl,
                                                modelId = cleanModel,
                                                apiKey = cleanKey,
                                                effort = ai.sol.next.settings.defaultChatEffort,
                                                activateNow = true,
                                                authMode = "subscription_oauth",
                                                subscriptionProvider = spec.id,
                                                protocol = spec.protocol,
                                            )
                                        }
                                        if (savedSettings != null && ccId != "settings_${savedSettings.id}" && existingCc == null) {
                                            app.ccSwitch.upsertProfile(
                                                id = "settings_${savedSettings.id}",
                                                name = providerDisplayName,
                                                kind = spec.id,
                                                category = "all",
                                                baseUrl = cleanUrl,
                                                protocol = spec.protocol,
                                                apiKey = cleanKey,
                                                chatModel = cleanModel,
                                                imageModel = null,
                                                videoModel = null,
                                                portalUrl = spec.authPortalUrl,
                                                activateFor = "chat",
                                            )
                                            if (app.ccSwitch.lastPersistError.value.isNullOrBlank()) {
                                                app.ccSwitch.deleteProfile(ccId)
                                            }
                                        }
                                    }
                                    app.ccSwitch.lastPersistError.value
                                }
                                saving = false
                                if (!persistError.isNullOrBlank()) {
                                    val err = message("保存失败，请重试", "Save failed. Try again.") + " ($persistError)"
                                    errorMsg = err
                                    onToast(err)
                                } else {
                                    app.activeManagedModel()?.let(app::clearManagedModel)
                                    onSaved(message("已保存并用于对话", "Saved for chat") + " · $providerDisplayName")
                                }
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        color = if (!saving) ed.obsidianBg else ed.segmentTrack,
                        modifier = Modifier.weight(1.4f),
                    ) {
                        Box(Modifier.padding(vertical = 11.dp), contentAlignment = Alignment.Center) {
                            Text(
                                text = if (saving) solTr("保存中…", "Saving…") else solTr("保存并立即启用", "Save & Activate"),
                                style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                                color = if (!saving) ed.obsidianFg else palette.ink3,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CcSwitchProviderCard(
    pv: SolCcSwitchStore.PublicProfileView,
    isSingleAutoShared: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    palette: OrbitPalette,
    ed: OrbitEditorialPalette,
    cardBg: Color,
    hairline: Color,
    onActivateChat: () -> Unit,
    onActivateAll: () -> Unit,
    onSwapModel: () -> Unit,
    onTestSync: () -> Unit,
    onAggregationChange: (() -> Unit)?,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onClone: () -> Unit,
    onCopyLink: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val isTrial = pv.id == SolTrialGatewayClient.TRIAL_PROFILE_ID
    val degraded = pv.status == "degraded"
    val statusColor = when {
        degraded -> palette.red
        pv.status == "ok" && pv.lastTtftMs != null -> palette.green
        pv.hasKey || pv.isLocal -> palette.blue
        else -> palette.ink3
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = cardBg,
        border = BorderStroke(
            width = if (pv.isActiveChat) 1.3.dp else 0.75.dp,
            color = if (pv.isActiveChat) palette.blue.copy(alpha = 0.55f) else hairline,
        ),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SolServiceBrandBadge(
                    brandId = inferProviderBrandId(pv.name, pv.baseUrl, pv.chatModel),
                    size = 38.dp,
                    isDark = palette.isDark,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = pv.name,
                        style = SolType.Body.copy(fontSize = 15.5.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(statusColor))
                        Text(
                            text = when {
                                degraded -> solTr("上次测试失败", "Last test failed")
                                pv.lastTtftMs != null -> "${pv.lastTtftMs} ms"
                                pv.isLocal -> solTr("本地服务", "Local service")
                                pv.hasKey -> solTr("已保存密钥", "Key saved")
                                else -> solTr("未填密钥", "No API key")
                            },
                            style = SolType.Caption.copy(fontSize = 12.sp, lineHeight = 17.sp),
                            color = if (degraded || pv.lastTtftMs != null) statusColor else palette.ink2,
                        )
                        if (pv.hasKey) {
                            Text("#${pv.failoverPriority}", style = SolType.Caption, color = palette.ink3)
                        }
                    }
                }
                if (!isTrial) {
                    Surface(onClick = onEdit, color = palette.surfaceHigh, shape = RoundedCornerShape(12.dp)) {
                        Row(
                            Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            OrbitIcon(OrbitIconKind.EDIT, palette.ink2, 15.dp)
                            Text(solTr("编辑", "Edit"), color = palette.ink2, style = SolType.Caption)
                        }
                    }
                }
            }
            Text(
                text = if (isPlaceholderOrTemplateUrl(pv.baseUrl)) solTr("请先配置接口地址", "Set up the endpoint")
                    else displayCcEndpoint(pv.baseUrl),
                style = SolType.Caption.copy(fontSize = 12.sp, lineHeight = 17.sp),
                color = palette.ink2, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                if (pv.isActiveChat) BadgeTag(solTr("当前对话", "Current chat"), true, ed, palette)
                BadgeTag(providerBadge(pv.kind, pv.protocol), false, ed, palette)
                if (degraded || pv.lastTtftMs != null) {
                    BadgeTag(when {
                        pv.isLocal -> solTr("本地服务", "Local service")
                        pv.hasKey -> solTr("已保存密钥", "Key saved")
                        else -> solTr("未填密钥", "No API key")
                    }, false, ed, palette)
                }
                if (pv.isSourceCurrent) BadgeTag(solTr("桌面当前", "Desktop selection") + " · " + pv.sourceApp, false, ed, palette)
                if (pv.endpoints.isNotEmpty()) BadgeTag(solTr("备用地址", "Alternates") + " · " + pv.endpoints.size, false, ed, palette)
                if (pv.inFailoverQueue) BadgeTag(solTr("已加入备用队列", "In failover queue"), false, ed, palette)
                if (isSingleAutoShared) {
                    Surface(shape = RoundedCornerShape(8.dp), color = palette.greenSoft) {
                        Text(
                            text = solTr("单模型共用", "Shared model"),
                            style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.green,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
                if (pv.chatModel.isNotBlank() || pv.isActiveChat) {
                    val suffix = if (pv.chatModel.isNotBlank()) " · " + pv.chatModel else ""
                    BadgeTag(solTr("对话", "Chat") + suffix, pv.isActiveChat, ed, palette)
                }
                if (pv.agentModel.isNotBlank() || pv.isActiveAgent) {
                    val suffix = if (pv.agentModel.isNotBlank()) " · " + pv.agentModel else ""
                    BadgeTag(solTr("智能体", "Agent") + suffix, pv.isActiveAgent, ed, palette)
                }
                if (pv.visionModel.isNotBlank() || pv.isActiveVision) {
                    val suffix = if (pv.visionModel.isNotBlank()) " · " + pv.visionModel else ""
                    BadgeTag(solTr("视觉", "Vision") + suffix, pv.isActiveVision, ed, palette)
                }
                if (pv.voiceModel.isNotBlank() || pv.isActiveVoice) {
                    val suffix = if (pv.voiceModel.isNotBlank()) " · " + pv.voiceModel else ""
                    BadgeTag(solTr("语音", "Voice") + suffix, pv.isActiveVoice, ed, palette)
                }
                if (pv.imageModel.isNotBlank() || pv.isActiveImage) {
                    val suffix = if (pv.imageModel.isNotBlank()) " · " + pv.imageModel else ""
                    BadgeTag(solTr("生图", "Image") + suffix, pv.isActiveImage, ed, palette)
                }
                if (pv.videoModel.isNotBlank() || pv.isActiveVideo) {
                    val suffix = if (pv.videoModel.isNotBlank()) " · " + pv.videoModel else ""
                    BadgeTag(solTr("视频", "Video") + suffix, pv.isActiveVideo, ed, palette)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!pv.isActiveChat || !pv.hasKey || pv.chatModel.isBlank()) {
                    StudioMiniToolButton(solTr("用于对话", "Use for chat"), ed.obsidianBg, ed.obsidianFg, Modifier.weight(1f), onClick = onActivateChat)
                } else {
                    StudioMiniToolButton(solTr("用于全部", "Use for all"), ed.segmentTrack, palette.ink, Modifier.weight(1f), onClick = onActivateAll)
                }
                if (!isTrial) {
                    StudioMiniToolButton(solTr("换模型", "Swap model"), ed.segmentTrack, palette.ink, Modifier.weight(0.95f), onClick = onSwapModel)
                }
                StudioMiniToolButton(solTr("测试并同步", "Test & sync"), ed.segmentTrack, palette.ink, Modifier.weight(1f), onClick = onTestSync)
            }

            if (!isTrial) {
                HorizontalDivider(color = hairline, thickness = 0.75.dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (onAggregationChange != null) {
                        CompactUtilityPill(
                            label = if (pv.inAggregation) solTr("移出聚合", "Remove from list") else solTr("加入聚合", "Add to list"),
                            bg = ed.segmentTrack, fg = palette.ink, onClick = onAggregationChange,
                        )
                    }
                    CompactUtilityPill(
                        label = solTr("上移", "Up"),
                        bg = ed.segmentTrack,
                        fg = if (canMoveUp) palette.ink else palette.ink3,
                        enabled = canMoveUp,
                        onClick = onMoveUp,
                    )
                    CompactUtilityPill(
                        label = solTr("下移", "Down"),
                        bg = ed.segmentTrack,
                        fg = if (canMoveDown) palette.ink else palette.ink3,
                        enabled = canMoveDown,
                        onClick = onMoveDown,
                    )
                    CompactUtilityPill(
                        label = solTr("复制", "Clone"),
                        bg = ed.segmentTrack,
                        fg = palette.ink,
                        onClick = onClone,
                    )
                    CompactUtilityPill(
                        label = solTr("链接", "Link"),
                        bg = ed.segmentTrack,
                        fg = palette.ink,
                        onClick = onCopyLink,
                    )
                    if (!pv.builtInRelay) {
                        CompactUtilityPill(
                            label = solTr("删除", "Delete"),
                            bg = palette.redSoft,
                            fg = palette.red,
                            onClick = onDelete,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactUtilityPill(
    label: String,
    bg: Color,
    fg: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Surface(
        enabled = enabled,
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = bg,
    ) {
        Text(
            text = label,
            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
            color = fg,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}

internal fun ccOrigin(value: String): String? {
    val url = SolProviderGateway.normalizeGatewayBaseUrl(value).toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) return null
    return "${url.scheme}://${url.host}:${url.port}"
}

private fun validCcEndpoint(value: String): Boolean =
    ccOrigin(value) != null && !isPlaceholderOrTemplateUrl(value) &&
        (value.startsWith("https://", true) || SolCcSwitchStore.isLocalEndpoint(value))

private fun displayCcEndpoint(value: String): String {
    if (isPlaceholderOrTemplateUrl(value)) return ""
    val parsed = value.toHttpUrlOrNull() ?: return value.substringBefore('?').substringBefore('#').substringAfterLast('@')
    return parsed.newBuilder().username("").password("").query(null).fragment(null).build().toString()
}

@Composable
private fun providerBadge(kind: String, hint: String): String = when (providerHint(kind, hint)) {
    SolProviderGateway.PROTO_SUB2API -> "Sub2API"
    SolProviderGateway.PROTO_NEWAPI -> "New API"
    else -> solTr("自动识别", "Auto")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CcEndpointOptions(
    primary: String, draft: String, queued: Boolean, palette: OrbitPalette, ed: OrbitEditorialPalette,
    hairline: Color, onEdit: (String) -> Unit, onQueue: (Boolean) -> Unit, onSelect: (String, String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val options = remember(primary, draft) { SolCcSwitchStore.safeImportedEndpoints(primary, draft.lines()) }
    val title = solTr("备用地址与故障切换", "Alternate URLs and failover")
    val count = options?.size ?: 0
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { expanded = !expanded }
        .heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(if (count == 0) title else "$title · $count", style = SolType.Caption,
            color = palette.ink2, modifier = Modifier.weight(1f))
        Text(if (expanded) solTr("收起", "Hide") else solTr("展开", "Show"), style = SolType.Caption, color = palette.blue)
        OrbitIcon(if (expanded) OrbitIconKind.CHEVRON_UP else OrbitIconKind.CHEVRON_DOWN, palette.blue, 15.dp)
    }
    if (!expanded) return
    StudioMultilineField(
        solTr("备用接口，每行一个", "Alternate URLs, one per line"), draft, onEdit,
        "https://…/v1", minHeightDp = 58, palette = palette, hairline = hairline,
    )
    if (options == null) {
        Text(solTr("请检查备用地址，远程接口需要 HTTPS，不能带账号、密码或参数。",
            "Use HTTPS for remote URLs and remove credentials and query parameters."), style = SolType.Micro, color = palette.red)
    } else if (options.isNotEmpty()) {
        Text(solTr("点选地址设为主接口。切换到其他来源需重新填写密钥。", "Tap to make primary. A different origin requires its own key."),
            style = SolType.Micro, color = palette.ink3)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            options.forEach { next ->
                CompactUtilityPill(next, ed.segmentTrack, palette.ink) {
                    val previous = SolCcSwitchStore.safeImportedEndpoints(next, listOf(primary)).orEmpty()
                    onSelect(next, (previous + (options - next)).distinct().joinToString("\n"))
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(solTr("允许其他模型限流时将新对话发到此配置", "Allow this provider to receive new chats on rate limits"),
            style = SolType.Micro, color = palette.ink2, modifier = Modifier.weight(1f))
        Switch(checked = queued, onCheckedChange = onQueue)
    }
}

private data class CcSwitchEditorPreset(
    val label: String,
    val kind: String,
    val url: String,
    val protocol: String,
    val defaultChatModel: String,
    val sourceClients: List<String> = emptyList(),
    val searchAliases: List<String> = emptyList(),
    val modelAliases: List<String> = emptyList(),
    val modelMetadata: SolProviderGateway.ModelMetadata? = null,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CcSwitchProfileEditorOverlay(
    app: SolNextApp,
    palette: OrbitPalette,
    ed: OrbitEditorialPalette,
    existing: SolCcSwitchStore.ProviderProfile?,
    ccState: SolCcSwitchStore.CcSwitchState,
    initialPurpose: String,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
    onToast: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by remember(existing?.id) { mutableStateOf(existing?.name ?: "") }
    var kind by remember(existing?.id) { mutableStateOf(existing?.kind ?: "custom") }
    var baseUrl by remember(existing?.id) { mutableStateOf(existing?.baseUrl?.let(::displayCcEndpoint).orEmpty()) }
    var endpointDraft by remember(existing?.id) { mutableStateOf(existing?.endpoints.orEmpty().joinToString("\n")) }
    var inQueue by remember(existing?.id) { mutableStateOf(existing?.inFailoverQueue ?: false) }
    var protocolHint by remember(existing?.id) { mutableStateOf(existing?.protocol) }
    var apiKey by remember(existing?.id) { mutableStateOf("") }
    var chatModel by remember(existing?.id) { mutableStateOf(existing?.chatModel ?: "") }
    val commonThinkingEfforts = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max")
    val initialThinkingEffort = remember(existing?.id) {
        val mirrorId = existing?.id?.takeIf { it.startsWith("settings_") }?.removePrefix("settings_")
        app.settings.customModelProfiles.value.firstOrNull { it.id == mirrorId }?.effort
            ?: existing?.thinkingEffort
            ?: ai.sol.next.settings.defaultChatEffort
    }
    var effortChosen by remember(existing?.id) { mutableStateOf(existing != null) }
    var thinkingEffort by remember(existing?.id) {
        mutableStateOf(initialThinkingEffort)
    }
    var customThinkingEffort by remember(existing?.id) {
        mutableStateOf(initialThinkingEffort.takeUnless { it in commonThinkingEfforts || it in setOf("persistent", "ultra") }.orEmpty())
    }
    var imageModel by remember(existing?.id) { mutableStateOf(existing?.imageModel ?: "") }
    var videoModel by remember(existing?.id) { mutableStateOf(existing?.videoModel ?: "") }
    var agentModel by remember(existing?.id) { mutableStateOf(existing?.agentModel.orEmpty()) }
    var visionModel by remember(existing?.id) { mutableStateOf(existing?.visionModel.orEmpty()) }
    var voiceModel by remember(existing?.id) { mutableStateOf(existing?.voiceModel.orEmpty()) }
    val purposes = listOf(
        "chat" to solTr("对话", "Chat"),
        "" to solTr("仅保存", "Save only"),
        "all" to solTr("全部用途", "All tasks"),
        "agent" to solTr("智能体", "Agent"),
        "vision" to solTr("视觉", "Vision"),
        "voice" to solTr("语音", "Voice"),
        "image" to solTr("生图", "Image"),
        "video" to solTr("视频", "Video"),
    )
    val subscription = codexSubscriptionSelected(app)
    val managed by app.managedModelChoice.collectAsState()
    val externalChat = subscription || managed?.isCurrent(app) == true
    val configuredUserCount = remember(ccState) { usableProfileCount(ccState) }
    var purpose by remember(existing?.id, initialPurpose) {
        mutableStateOf(
            when {
                initialPurpose.isNotBlank() -> initialPurpose
                !externalChat && configuredUserCount == 0 -> "chat"
                else -> ""
            },
        )
    }
    val selectedLabel = purposes.firstOrNull { it.first == purpose }?.second ?: solTr("对话", "Chat")
    val savedMessage = if (purpose.isBlank()) {
        solTr("配置已保存", "Profile saved")
    } else {
        solTr("已用于", "Set for") + " · " + selectedLabel
    }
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
    var savingProfile by remember(existing?.id) { mutableStateOf(false) }
    var fetchStatusMsg by remember(existing?.id) { mutableStateOf<Pair<Boolean, String>?>(null) }
    var saveErrorMsg by remember(existing?.id) { mutableStateOf<String?>(null) }
    var fetchedModels by remember(existing?.id) { mutableStateOf(existing?.cachedModels.orEmpty()) }
    var fetchedModelMetadata by remember(existing?.id) { mutableStateOf(existing?.modelMetadata.orEmpty()) }
    var catalogLoaded by remember(existing?.id) { mutableStateOf(false) }
    val primarySlot = if (purpose.isEmpty() || purpose == "all") "chat" else purpose
    val modelId = SolProviderGateway.catalogId(modelFor(primarySlot), baseUrl)
    val needsModel = modelId.isBlank() && (purpose.isNotBlank() || !existing?.chatModel.isNullOrBlank() ||
        listOf(agentModel, visionModel, voiceModel, imageModel, videoModel).all { it.isBlank() })
    val selectedModelMetadata = fetchedModelMetadata.firstOrNull { it.id == modelId }
    val editorWire = SolProviderGateway.resolveCodexWireProtocol(
        baseUrl, SolProviderGateway.automaticProtocol(baseUrl, providerHint(kind, protocolHint), modelId),
        modelId, selectedModelMetadata,
    )
    val reportedEfforts = SolProviderGateway.routeEfforts(
        modelId, selectedModelMetadata, editorWire == SolProviderGateway.PROTO_OPENAI_RESPONSES,
    )
    val effectiveEffort = selectedModelMetadata?.preferredEffort(thinkingEffort) ?: thinkingEffort
    val availableThinkingEfforts = when {
        reportedEfforts.isNotEmpty() -> reportedEfforts
        selectedModelMetadata?.supportsReasoning == false -> listOf("none")
        else -> commonThinkingEfforts
    }
    val oldOrigin = remember(existing?.id) { existing?.baseUrl?.let(::ccOrigin) }
    var selectedPreset by remember { mutableStateOf<CcSwitchEditorPreset?>(null) }
    val keyNeedsReplacement = !existing?.apiKey.isNullOrBlank() &&
        (selectedPreset != null || oldOrigin == null || ccOrigin(baseUrl) != oldOrigin)
    val language = LocalSolLanguage.current
    fun message(zh: String, en: String) = SolZeroBlindspotLocalizer.tr(language, zh, en)
    val keyWarning = solTr("服务已更改，请重新输入 API Key", "Provider changed. Enter a new API key.")
    fun resolvedKey() = SolSettingsStore.normalizeApiKey(apiKey).ifBlank {
        if (selectedPreset == null && oldOrigin != null && ccOrigin(baseUrl) == oldOrigin) existing?.apiKey.orEmpty() else ""
    }
    fun currentProtocol() = SolProviderGateway.automaticProtocol(
        baseUrl, providerHint(kind, protocolHint), modelFor(primarySlot),
    )
    fun changeEndpoint(next: String, preset: CcSwitchEditorPreset? = null) {
        if (ccOrigin(baseUrl) != ccOrigin(next)) apiKey = ""
        // A new service inherits neither the previous provider’s endpoint nor its credential format.
        if (baseUrl != next || preset != null) protocolHint = preset?.protocol
        baseUrl = next
        selectedPreset = preset
        fetchedModels = emptyList()
        fetchedModelMetadata = emptyList()
        if (preset != null) {
            endpointDraft = ""
            fetchedModels = listOf(preset.defaultChatModel)
            fetchedModelMetadata = listOfNotNull(preset.modelMetadata)
        }
        catalogLoaded = false
        fetchStatusMsg = null
        saveErrorMsg = null
    }

    // A request from an old editor state must not overwrite a model, purpose or credential typed later.
    val revision by androidx.compose.runtime.rememberUpdatedState(
        remember(existing, name, kind, baseUrl, apiKey, protocolHint, purpose, selectedPreset, endpointDraft,
            inQueue, chatModel, agentModel, visionModel, voiceModel, imageModel, videoModel,
            thinkingEffort, customThinkingEffort, effortChosen) { Any() },
    )
    fun catalogError(detail: String): String {
        val code = Regex("HTTP ([0-9]{3})").find(detail)?.groupValues?.get(1)?.toIntOrNull()
        return when (code) {
            401, 403 -> message("无权读取模型目录，请核对密钥和项目权限。", "Check your key and project permissions.")
            404, 405 -> message("接口未提供模型目录，请核对地址或手填模型 ID。", "Check the endpoint or enter the model ID manually.")
            429 -> message("请求受限，请检查配额或稍后重试。", "Check quota or try again later.")
            in 500..599 -> message("模型服务暂不可用，请稍后重试。", "Provider unavailable. Try again later.")
            else -> message("未能获取模型，请检查网络、接口地址或手填模型 ID。", "Check the connection and endpoint or enter a model ID manually.")
        } + (code?.let { " (HTTP $it)" } ?: "")
    }
    suspend fun loadCatalog(url: String, key: String, mode: String): SolProviderGateway.ModelsFetchResult =
        withContext(Dispatchers.IO) {
            runCatching { SolProviderGateway.fetchGatewayModels(url, key, mode) }.getOrElse {
                SolProviderGateway.ModelsFetchResult(false, message = "Unable to load models")
            }
        }
    fun applyCatalog(result: SolProviderGateway.ModelsFetchResult) {
        if (!result.catalogReceived) return
        fetchedModels = result.models
        fetchedModelMetadata = result.modelMetadata
        catalogLoaded = true
    }
    var presetQuery by remember { mutableStateOf("") }
    var official by remember { mutableStateOf(emptyList<CcSwitchEditorPreset>()) }
    LaunchedEffect(app) {
        if (BuildConfig.SOL_CODEX_MOBILE) {
            official = withContext(Dispatchers.IO) {
                ai.sol.next.superapp.SolCcSwitchPresets.load(app).map {
                    CcSwitchEditorPreset(
                        label = it.name,
                        kind = it.kind,
                        url = it.baseUrl,
                        protocol = SolProviderGateway.normalizeProtocol(it.protocol),
                        defaultChatModel = it.model,
                        sourceClients = it.sourceClients,
                        searchAliases = it.searchAliases,
                        modelAliases = it.modelAliases,
                        modelMetadata = it.modelMetadata.takeIf { metadata ->
                            metadata.contextWindow != null || metadata.maxOutputTokens != null ||
                                metadata.reasoning != null || metadata.inputModalities.isNotEmpty() ||
                                metadata.outputModalities.isNotEmpty() || metadata.reasoningEfforts.isNotEmpty()
                        }?.let { metadata ->
                            SolProviderGateway.ModelMetadata(
                                id = it.model,
                                contextWindow = metadata.contextWindow?.toLong(),
                                maxOutputTokens = metadata.maxOutputTokens?.toLong(),
                                inputModalities = metadata.inputModalities,
                                supportsReasoning = metadata.reasoning,
                                reasoningEfforts = metadata.reasoningEfforts,
                                outputModalities = metadata.outputModalities,
                            )
                        },
                    )
                }
            }
        }
    }
    val presets = remember(official) { (listOf(
        CcSwitchEditorPreset("标准中转", "newapi", "", SolProviderGateway.PROTO_AUTO, "deepseek-flash"),
        CcSwitchEditorPreset("聚合中转", "sub2api", "", SolProviderGateway.PROTO_AUTO, "claude-sonnet-4-6"),
        CcSwitchEditorPreset("OpenAI", "openai", "https://api.openai.com/v1", SolProviderGateway.PROTO_AUTO, "gpt-4o-mini"),
        CcSwitchEditorPreset("Gemini", "gemini", "https://generativelanguage.googleapis.com/v1beta", SolProviderGateway.PROTO_AUTO, "gemini-2.5-flash"),
        CcSwitchEditorPreset("通义万相", "qwen", "https://dashscope.aliyuncs.com/compatible-mode/v1", SolProviderGateway.PROTO_AUTO, "qwen-plus"),
        CcSwitchEditorPreset("火山 Coding Plan", "volc_coding", "https://ark.cn-beijing.volces.com/api/coding/v3", SolProviderGateway.PROTO_AUTO, "ark-code-latest"),
        CcSwitchEditorPreset("火山 Agent Plan", "volc_agent", "https://ark.cn-beijing.volces.com/api/plan/v3", SolProviderGateway.PROTO_AUTO, "doubao-seed-2.1-pro"),
        CcSwitchEditorPreset("火山即梦", "doubao", "https://ark.cn-beijing.volces.com/api/v3", SolProviderGateway.PROTO_AUTO, "doubao-1-5-pro-32k-250115"),
        CcSwitchEditorPreset("硅基流动", "siliconflow", "https://api.siliconflow.cn/v1", SolProviderGateway.PROTO_AUTO, "deepseek-ai/DeepSeek-V3"),
        CcSwitchEditorPreset("智谱清言", "zhipu", "https://open.bigmodel.cn/api/paas/v4", SolProviderGateway.PROTO_AUTO, "glm-4.5-flash"),
        CcSwitchEditorPreset("DeepSeek", "deepseek", "https://api.deepseek.com/v1", SolProviderGateway.PROTO_AUTO, "deepseek-flash"),
        CcSwitchEditorPreset("Anthropic", "anthropic", "https://api.anthropic.com/v1", SolProviderGateway.PROTO_AUTO, "claude-sonnet-4-6"),
        CcSwitchEditorPreset("本机模型服务", "ollama", "http://127.0.0.1:11434/v1", SolProviderGateway.PROTO_AUTO, "qwen3:8b"),
    ) + official).distinctBy { preset ->
        listOf(preset.url.trimEnd('/'), preset.defaultChatModel, if (preset.url.isBlank()) preset.label else "")
    } }
    val filteredPresets = remember(presets, presetQuery) {
        val query = presetQuery.trim()
        presets.filter { p ->
            query.isBlank() || (listOf(p.label, p.kind, p.url, p.defaultChatModel) +
                p.searchAliases + p.modelAliases + p.sourceClients).any { it.contains(query, ignoreCase = true) }
        }
    }
    val studio = remember(baseUrl) { ai.sol.next.bridge.AiStudioInference.isStudio(baseUrl) }
    val bg = palette.studioCanvas
    val hairline = palette.hairline

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x8A07122A))
            .clickable(onClick = onDismiss)
            .statusBarsPadding(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp),
            color = bg,
            modifier = Modifier
                .widthIn(max = 640.dp)
                .fillMaxWidth()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {},
        ) {
            BoxWithConstraints(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
                // Keep Save within reach on phones. When the IME leaves very little height,
                // let the whole sheet scroll so the controls cannot cover a focused field.
                val pinSave = maxHeight >= 340.dp && LocalDensity.current.fontScale < 1.6f
                val scroll = rememberScrollState()
                Column(
                    modifier = Modifier.fillMaxSize().then(if (pinSave) Modifier else Modifier.verticalScroll(scroll)),
                ) {
                    Row(
                        Modifier.fillMaxWidth().background(palette.surface).padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            Modifier.size(38.dp).clip(RoundedCornerShape(13.dp)).background(
                                Brush.linearGradient(listOf(palette.blueContainer, palette.greenSoft)),
                            ), contentAlignment = Alignment.Center,
                        ) {
                            OrbitIcon(OrbitIconKind.LAYERS, palette.onBlueContainer, 21.dp)
                        }
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = if (existing == null) solTr("添加模型配置", "Add profile") else solTr("编辑模型配置", "Edit profile"),
                                style = SolType.Title.copy(fontSize = 17.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.ink,
                            )
                            Text(solTr("外接 API", "External API"), color = palette.ink2, style = SolType.Caption)
                        }
                        TextButton(onClick = onDismiss) {
                            Text(solTr("取消", "Cancel"), color = palette.blue, style = SolType.Body.copy(fontSize = 14.sp))
                        }
                    }
                    HorizontalDivider(thickness = 0.75.dp, color = hairline)
                    Column(
                        modifier = Modifier.fillMaxWidth()
                            .then(if (pinSave) Modifier.weight(1f).verticalScroll(scroll) else Modifier)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        StudioPanel(palette) {
                            StudioSectionTitle(solTr("保存后用于", "Use this profile for"), OrbitIconKind.GRID_LIBRARY, palette)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                purposes.forEach { (slot, label) ->
                                    StudioChoice(label, slot == purpose, palette) { purpose = slot; saveErrorMsg = null }
                                }
                            }
                            if (purpose.isBlank()) {
                                val editingActive = !externalChat && existing?.id == ccState.activeChatProfileId
                                Text(
                                    when {
                                        editingActive -> solTr("此配置正在用于对话。保存后，对话将使用更新后的设置。", "This chat uses this profile. Saving updates its settings.")
                                        externalChat || configuredUserCount > 0 -> solTr("保留当前对话选择。未指定的专项会考虑此配置。", "Keeps your current chat model. Unassigned tasks can use this profile.")
                                        else -> solTr("首个可用模型会自动用于对话和未指定的用途。", "Your first model covers chat and unassigned tasks.")
                                    },
                                    style = SolType.Caption.copy(fontSize = 12.sp, lineHeight = 18.sp), color = palette.ink2,
                                )
                            }
                        }
                        StudioPanel(palette) {
                            StudioSectionTitle(solTr("服务连接", "Provider connection"), OrbitIconKind.LAYERS, palette)
                            StudioLabeledField(
                                leadingIcon = OrbitIconKind.SEARCH,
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
                                    val sel = selectedPreset == preset && baseUrl == preset.url
                                    Surface(
                                        onClick = {
                                            if (sel) return@Surface
                                            val changedProvider = ccOrigin(baseUrl) != ccOrigin(preset.url)
                                            apiKey = ""
                                            kind = preset.kind
                                            if (name.isBlank() || presets.any { it.label == name }) name = preset.label
                                            changeEndpoint(preset.url, preset)
                                            if ((purpose == "chat" || purpose == "all" || purpose.isBlank()) && (chatModel.isBlank() ||
                                                    (changedProvider && presets.any { it.defaultChatModel == chatModel }))) {
                                                chatModel = preset.defaultChatModel
                                            }
                                            saveErrorMsg = null
                                            fetchStatusMsg = null
                                        },
                                        modifier = Modifier.semantics { selected = sel },
                                        shape = RoundedCornerShape(14.dp),
                                        color = if (sel) palette.blueContainer else palette.surface,
                                        border = BorderStroke(if (sel) 1.3.dp else 0.8.dp, if (sel) palette.blue else palette.border),
                                    ) {
                                        Column(
                                            Modifier.widthIn(min = 125.dp, max = 222.dp).padding(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                                SolServiceBrandBadge(
                                                    inferProviderBrandId(preset.kind, preset.url, preset.defaultChatModel),
                                                    size = 24.dp, isDark = palette.isDark,
                                                )
                                                Text(preset.label,
                                                    style = SolType.Caption.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                                                    color = if (sel) palette.onBlueContainer else palette.ink)
                                                if (sel) OrbitIcon(OrbitIconKind.CHECK, palette.blue, 14.dp)
                                            }
                                            val detail = preset.defaultChatModel.ifBlank { preset.url.toHttpUrlOrNull()?.host.orEmpty() }
                                            if (detail.isNotBlank()) Text(detail, style = SolType.Micro,
                                                color = if (sel) palette.onBlueContainer else palette.ink2)
                                            if (preset.sourceClients.isNotEmpty()) {
                                                val shownClients = preset.sourceClients.take(3).joinToString(" · ")
                                                val remainingClients = preset.sourceClients.size - 3
                                                Text(
                                                    solTr("来源客户端 ", "Clients ") + shownClients +
                                                        if (remainingClients > 0) " · +$remainingClients" else "",
                                                    style = SolType.Micro.copy(fontSize = 10.sp),
                                                    color = if (sel) palette.onBlueContainer else palette.ink2,
                                                )
                                            }
                                            val modelFacts = buildList {
                                                preset.modelMetadata?.contextWindow?.let { add(solTr("${it / 1000}K 上下文", "${it / 1000}K context")) }
                                                preset.modelMetadata?.maxOutputTokens?.let { add(solTr("${it / 1000}K 输出", "${it / 1000}K output")) }
                                                if ("image" in preset.modelMetadata?.inputModalities.orEmpty()) add(solTr("视觉", "Vision"))
                                                if ("image" in preset.modelMetadata?.outputModalities.orEmpty()) add(solTr("生图", "Image output"))
                                                if ("video" in preset.modelMetadata?.outputModalities.orEmpty()) add(solTr("视频输出", "Video output"))
                                                if (preset.modelMetadata?.supportsReasoning == true) add(solTr("推理", "Reasoning"))
                                            }.joinToString(" · ")
                                            if (modelFacts.isNotBlank()) Text(
                                                modelFacts,
                                                style = SolType.Micro.copy(fontSize = 10.sp),
                                                color = if (sel) palette.onBlueContainer else palette.ink2,
                                            )
                                        }
                                    }
                                }
                            }
                            selectedPreset?.takeIf { it.url == baseUrl }?.let { preset ->
                                Text(solTr("已选择", "Selected") + " · " + preset.label,
                                    style = SolType.Micro, color = palette.ink2)
                            }

                            StudioLabeledField(solTr("配置名称", "Profile name"), name, { name = it; saveErrorMsg = null }, solTr("例如，我的工作模型", "My work model"), palette = palette, hairline = hairline)
                            StudioLabeledField(solTr("接口地址", "Base URL"), baseUrl, ::changeEndpoint, "https://.../v1", palette = palette, hairline = hairline)
                            StudioLabeledField(
                                label = when {
                                    keyNeedsReplacement -> keyWarning
                                    !existing?.apiKey.isNullOrBlank() -> solTr("API Key（留空保留原密钥）", "API Key (leave blank to keep existing)")
                                    else -> solTr("API Key（本机私有服务可留空）", "API Key (optional for local)")
                                },
                                value = apiKey,
                                onValueChange = { apiKey = it; fetchedModels = emptyList(); fetchedModelMetadata = emptyList(); catalogLoaded = false; saveErrorMsg = null; fetchStatusMsg = null },
                                placeholder = "sk-...",
                                secret = true,
                                palette = palette,
                                hairline = hairline,
                            )
                            CcEndpointOptions(
                                baseUrl, endpointDraft, inQueue, palette, ed, hairline,
                                onEdit = { endpointDraft = it; saveErrorMsg = null },
                                onQueue = { inQueue = it },
                                onSelect = { next, rest ->
                                    changeEndpoint(next)
                                    endpointDraft = rest
                                },
                            )
                        }
                        StudioPanel(palette) {
                            StudioSectionTitle(solTr("模型与推理", "Model and reasoning"), OrbitIconKind.BRAIN, palette)
                            val primaryLabel = purposes.firstOrNull { it.first == primarySlot }?.second ?: solTr("对话", "Chat")
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(Modifier.weight(1f)) {
                                    StudioLabeledField(primaryLabel + solTr("模型", " model"), modelFor(primarySlot),
                                        { setModel(primarySlot, it); saveErrorMsg = null }, solTr("留空自动选择", "Auto-select if blank"),
                                        palette = palette, hairline = hairline)
                                }
                                Surface(
                                    onClick = {
                                        if (fetchingModels || savingProfile) return@Surface
                                        val cleanBase = SolProviderGateway.normalizeGatewayBaseUrl(baseUrl)
                                        if (!validCcEndpoint(cleanBase)) {
                                            fetchStatusMsg = false to message("请先填写有效的接口地址。", "Enter a valid endpoint first.")
                                            return@Surface
                                        }
                                        val fetchKey = resolvedKey()
                                        if (fetchKey.isBlank() && !SolCcSwitchStore.isLocalEndpoint(cleanBase)) {
                                            fetchStatusMsg = false to message("请先填写 API Key。", "Enter an API key first.")
                                            return@Surface
                                        }
                                        if (keyNeedsReplacement && fetchKey.isBlank()) {
                                            fetchStatusMsg = false to keyWarning
                                            return@Surface
                                        }
                                        val fetchProtocol = currentProtocol()
                                        val start = revision
                                        fetchingModels = true
                                        fetchStatusMsg = null
                                        scope.launch {
                                            val res = loadCatalog(cleanBase, fetchKey, fetchProtocol)
                                            fetchingModels = false
                                            if (start !== revision || cleanBase != SolProviderGateway.normalizeGatewayBaseUrl(baseUrl) ||
                                                fetchProtocol != currentProtocol() || fetchKey != resolvedKey()) return@launch
                                            applyCatalog(res)
                                            fetchStatusMsg = if (res.ok && res.models.isNotEmpty()) {
                                                true to (message("已获取模型", "Models loaded") + " · ${res.models.size}")
                                            } else false to catalogError(res.message)
                                        }
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    color = palette.blueContainer,
                                    modifier = Modifier.padding(top = 22.dp),
                                ) {
                                    Text(
                                        text = if (fetchingModels) solTr("获取中…", "Loading…") else solTr("获取模型", "Load models"),
                                        style = SolType.Caption.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                                        color = palette.onBlueContainer,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 13.dp),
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

                            if (studio && modelId.isNotEmpty()) {
                                val active by app.settings.primaryRouteConfig.collectAsState()
                                val otherId = SolProviderGateway.catalogId(active.model, active.baseUrl).takeIf {
                                    !externalChat && primarySlot == "chat" && it.isNotEmpty() && it != modelId &&
                                        ccOrigin(active.baseUrl) == ccOrigin(baseUrl)
                                }
                                if (otherId != null) {
                                    Text(solTr(
                                        "当前对话配置使用 $otherId。要切换到 $modelId，请选择「对话」后保存。",
                                        "Chat currently uses $otherId. Choose Chat and save to use $modelId."),
                                        style = SolType.Micro, color = palette.ink2)
                                }
                                if (modelId !in fetchedModels && fetchedModels.isNotEmpty()) {
                                    Text(solTr("当前 ID 不在返回的目录中，请核对完整名称。手填的 ID 会原样保留。", "ID missing from the returned list. Check the exact name. Your entry will be kept."),
                                        style = SolType.Micro, color = palette.ink2)
                                } else if (otherId == null && fetchedModels.isEmpty()) {
                                    Text(solTr("请使用 AI Studio 返回的完整模型 ID。可先获取模型再选择。", "Use the exact ID from AI Studio. Load models to select one."),
                                        style = SolType.Micro, color = palette.ink2)
                                }
                            }
                            if (fetchedModels.isNotEmpty()) {
                                var modelQuery by remember(fetchedModels, primarySlot) { mutableStateOf("") }
                                if (fetchedModels.size > 6) {
                                    StudioLabeledField(solTr("筛选模型", "Filter models"), modelQuery, { modelQuery = it },
                                        solTr("输入模型关键词", "Search models"), palette = palette, hairline = hairline)
                                }
                                val matches = remember(fetchedModels, modelQuery) {
                                    fetchedModels.filter { it.contains(modelQuery.trim(), ignoreCase = true) }
                                }
                                if (matches.isEmpty()) Text(solTr("没有匹配的模型", "No matching models"), style = SolType.Micro, color = palette.ink2)
                                val modelScroll = androidx.compose.runtime.key(modelQuery, primarySlot) { androidx.compose.foundation.lazy.rememberLazyListState() }
                                LazyRow(state = modelScroll, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    items(matches.size) { index ->
                                        val m = matches[index]
                                        val sel = modelId == m
                                        StudioChoice(m, sel, palette) { setModel(primarySlot, m); saveErrorMsg = null }
                                    }
                                }
                            }
                            selectedModelMetadata?.let { metadata ->
                                val facts = buildList {
                                    metadata.contextWindow?.let { size ->
                                        val window = if (size >= 1_000_000) "${size / 100_000 / 10.0}M" else "${size / 1_000}K"
                                        add(solTr("$window 上下文", "$window context"))
                                    }
                                    if ("image" in metadata.inputModalities) add(solTr("支持图片输入", "Image input"))
                                    if (metadata.supportsReasoning == true) add(solTr("支持推理", "Reasoning"))
                                    if (metadata.reasoningEfforts.isNotEmpty()) add(metadata.reasoningEfforts.joinToString(" / "))
                                }
                                if (facts.isNotEmpty()) {
                                    Text(facts.joinToString(" · "), style = SolType.Micro, color = palette.ink2)
                                }
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    solTr("思考强度", "Thinking level"),
                                    style = SolType.Body.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.ink,
                                )
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    availableThinkingEfforts.forEach { level ->
                                        val label = modelEffortLabel(level)
                                        StudioChoice(label, customThinkingEffort.isBlank() && effectiveEffort == level, palette) {
                                            thinkingEffort = level
                                            customThinkingEffort = ""
                                            effortChosen = true
                                            saveErrorMsg = null
                                        }
                                    }
                                }
                                if (selectedModelMetadata?.supportsPriority == true &&
                                    editorWire in setOf(SolProviderGateway.PROTO_OPENAI_RESPONSES, SolProviderGateway.PROTO_OPENAI)) {
                                    Text(solTr("此模型支持 Fast 优先处理。可在对话中选择，可能额外计费。",
                                        "Fast is available in chat. Priority processing may cost extra."),
                                        style = SolType.Caption, color = palette.ink2)
                                }
                                if (reportedEfforts.isNotEmpty() && customThinkingEffort.isBlank() && effectiveEffort != thinkingEffort) {
                                    Text(
                                        solTr("该模型将使用 $effectiveEffort 等级。", "This model will use $effectiveEffort."),
                                        style = SolType.Micro,
                                        color = palette.ink2,
                                    )
                                }
                                if (selectedModelMetadata?.supportsReasoning == false) {
                                    Text(
                                        solTr("服务商报告此模型不支持思考等级。", "The provider reports that this model does not support adjustable reasoning."),
                                        style = SolType.Micro,
                                        color = palette.ink3,
                                    )
                                } else {
                                    StudioLabeledField(
                                        label = solTr("上游自定义等级（可选）", "Provider-specific value (optional)"),
                                        value = customThinkingEffort,
                                        onValueChange = { customThinkingEffort = it.take(64); effortChosen = true; saveErrorMsg = null },
                                        placeholder = "reasoning level",
                                        palette = palette,
                                        hairline = hairline,
                                    )
                                }
                                Text(
                                    solTr("仅在当前模型支持该等级时生效。", "Used when the selected model supports the value."),
                                    style = SolType.Micro,
                                    color = palette.ink3,
                                )
                            }
                        }
                        StudioPanel(palette) {
                            StudioSectionTitle(solTr("其他用途", "Other tasks"), OrbitIconKind.GRID_LIBRARY, palette)
                            Text(
                                text = specialistRoutingHint(),
                                style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                                color = palette.ink3,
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
                        }
                    }
                    HorizontalDivider(thickness = 0.75.dp, color = hairline)
                    Column(
                        Modifier.fillMaxWidth().background(palette.surface).padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!saveErrorMsg.isNullOrBlank()) {
                            Text(
                                text = saveErrorMsg!!,
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                color = palette.red,
                            )
                        }

                        Surface(
                            enabled = !savingProfile && !fetchingModels,
                            onClick = {
                                if (savingProfile || fetchingModels) return@Surface
                                val cleanUrl = SolProviderGateway.normalizeGatewayBaseUrl(baseUrl)
                                if (!validCcEndpoint(cleanUrl)) {
                                    saveErrorMsg = message("请使用真实的 HTTPS 地址，本机或局域网可用 HTTP。", "Use a real HTTPS endpoint. HTTP is allowed on local networks.")
                                    return@Surface
                                }
                                val submitEndpoints = SolCcSwitchStore.safeImportedEndpoints(cleanUrl, endpointDraft.lines())
                                if (submitEndpoints == null) {
                                    saveErrorMsg = message("备用地址请每行填写一个，远程接口需使用 HTTPS，不能附带凭据或查询参数。", "Use one alternate per line. Use HTTPS for remote hosts and omit credentials and query parameters.")
                                    return@Surface
                                }
                                val submitQueue = inQueue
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
                                if (listOf(chatModel, agentModel, visionModel, voiceModel, imageModel, videoModel).any { id ->
                                        id.trim().any { it.isISOControl() } || (studio && id.trim() == "models/")
                                    }) {
                                    saveErrorMsg = message("请检查模型 ID，不能包含换行或只有前缀。", "Check model IDs for line breaks or a missing name.")
                                    return@Surface
                                }
                                if (catalogLoaded && modelId.isNotEmpty() && !selectableCustomChatModel(modelId, cleanUrl, fetchedModels)) {
                                    saveErrorMsg = message("请从最新目录中选择可用模型，或重新获取模型。", "Choose a model from the current list or reload it.")
                                    return@Surface
                                }
                                val submittedThinkingEffort = if (selectedModelMetadata?.supportsReasoning == false) "none"
                                    else customThinkingEffort.trim().ifBlank { thinkingEffort }
                                if (!submittedThinkingEffort.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"))) {
                                    saveErrorMsg = message(
                                        "思考等级只能包含字母、数字、点、下划线或连字符。",
                                        "Use only letters, digits, dots, underscores, or hyphens for the thinking level.",
                                    )
                                    return@Surface
                                }
                                if (customThinkingEffort.isNotBlank() && reportedEfforts.isNotEmpty() &&
                                    selectedModelMetadata?.matchEffort(submittedThinkingEffort) == null) {
                                    saveErrorMsg = message("自定义等级不在服务商目录中，请选择支持的等级。", "Choose a reasoning level supported by the provider.")
                                    return@Surface
                                }
                                saveErrorMsg = null
                                savingProfile = true
                                val submitPurpose = purpose
                                val existingId = existing?.id
                                val submitKind = kind
                                val submitCategory = when {
                                    purpose == "all" || (purpose == "chat" && existing != null && existing.category != "chat") -> "all"
                                    else -> existing?.category ?: purpose.ifBlank { "all" }
                                }
                                val start = revision
                                val guard = if (needsModel) ModelSetupGuard(app) else null
                                val initialMode = currentProtocol()
                                scope.launch {
                                    // Only an explicit save can fetch the catalog. Do not probe on keystrokes
                                    // or send chat messages to discover a model.
                                    if (needsModel) {
                                        val result = if (catalogLoaded) null else loadCatalog(cleanUrl, preservedKey, initialMode)
                                        val options = result?.models ?: fetchedModels
                                        val metadata = result?.modelMetadata ?: fetchedModelMetadata
                                        val recommendation = withContext(Dispatchers.Default) {
                                            ModelCatalogChoice.choose(cleanUrl, primarySlot, options, metadata)
                                        }
                                        if (start !== revision || !checkNotNull(guard).current() ||
                                            cleanUrl != SolProviderGateway.normalizeGatewayBaseUrl(baseUrl) ||
                                            initialMode != currentProtocol() || purpose != submitPurpose ||
                                            modelFor(primarySlot).isNotBlank() || preservedKey != resolvedKey()) {
                                            savingProfile = false
                                            saveErrorMsg = message("配置已更改，请重新保存。", "Settings changed. Save again.")
                                            return@launch
                                        }
                                        if (result != null) applyCatalog(result)
                                        if (result?.ok == false || recommendation == null || preservedKey.isNotEmpty() && preservedKey in recommendation) {
                                            savingProfile = false
                                            saveErrorMsg = if (result?.ok == false) catalogError(result.message) else
                                                message("没有匹配此用途的模型，请核对目录或填写模型 ID。", "No matching model. Check the list or enter a model ID.")
                                            return@launch
                                        }
                                        setModel(primarySlot, recommendation)
                                    }
                                    val selectedId = SolProviderGateway.catalogId(modelFor(primarySlot), cleanUrl)
                                    val facts = fetchedModelMetadata.firstOrNull { it.id == selectedId }
                                    if (customThinkingEffort.isNotBlank() && !facts?.supportedLevels.isNullOrEmpty() &&
                                        facts?.matchEffort(submittedThinkingEffort) == null) {
                                        savingProfile = false
                                        saveErrorMsg = message("请选择该模型支持的思考等级。", "Choose a thinking level supported by this model.")
                                        return@launch
                                    }
                                    val submitName = name.ifBlank { cleanUrl.toHttpUrlOrNull()?.host ?: kind.uppercase() }
                                    val submitProtocol = currentProtocol()
                                    val submitChat = chatModel.trim()
                                    val requestedEffort = ai.sol.next.settings.normalizeModelThinkingLevel(submittedThinkingEffort)
                                    val submitThinkingEffort = if (needsModel && !effortChosen) {
                                        ai.sol.next.superapp.ModelSetupAdvisor.recommendedEffort(cleanUrl, selectedId, fetchedModelMetadata)
                                    } else {
                                        facts?.matchEffort(submittedThinkingEffort) ?: facts?.preferredEffort(requestedEffort) ?: requestedEffort
                                    }
                                    val submitAgent = agentModel.trim()
                                    val submitVision = visionModel.trim()
                                    val submitVoice = voiceModel.trim()
                                    val submitCatalog = fetchedModels.takeIf { catalogLoaded || selectedPreset != null }
                                    val submitMetadata = fetchedModelMetadata.takeIf { catalogLoaded || selectedPreset != null }
                                    val submitImage = imageModel.trim()
                                    val submitVideo = videoModel.trim()
                                    val previousService = app.activeManagedModel()
                                    val (saved, persistErr) = withContext(Dispatchers.IO) {
                                        val upserted = app.ccSwitch.upsertProfile(
                                            id = existingId,
                                            name = submitName,
                                            kind = submitKind,
                                            category = submitCategory,
                                            baseUrl = cleanUrl,
                                            protocol = submitProtocol,
                                            apiKey = preservedKey,
                                            chatModel = submitChat,
                                            agentModel = submitAgent,
                                            visionModel = submitVision,
                                            voiceModel = submitVoice,
                                            imageModel = submitImage,
                                            videoModel = submitVideo,
                                            activateFor = submitPurpose,
                                            fetchedModels = submitCatalog,
                                            modelMetadata = submitMetadata,
                                            thinkingEffort = submitThinkingEffort,
                                            endpoints = submitEndpoints,
                                            inFailoverQueue = submitQueue,
                                        )
                                        val err = app.ccSwitch.lastPersistError.value
                                        // Keep Settings custom profile mirror in sync when editing a `settings_*` route!
                                        if (err.isNullOrBlank() && existingId?.startsWith("settings_") == true) {
                                            val settingsProfileId = existingId.removePrefix("settings_")
                                            val mirror = app.settings.customModelProfiles.value.firstOrNull { it.id == settingsProfileId }
                                            app.settings.updateCustomModelProfile(
                                                profileId = settingsProfileId,
                                                displayName = upserted.name,
                                                baseUrl = upserted.baseUrl,
                                                modelId = upserted.chatModel,
                                                apiKey = upserted.apiKey,
                                                protocol = upserted.protocol,
                                                effort = submitThinkingEffort,
                                                authMode = mirror?.authMode ?: "api_key",
                                                subscriptionProvider = mirror?.subscriptionProvider.orEmpty(),
                                                cachedModels = submitCatalog,
                                                modelMetadata = submitMetadata,
                                                activateNow = submitPurpose == "chat" || submitPurpose == "all",
                                            )
                                        }
                                        upserted to err
                                    }
                                    savingProfile = false
                                    if (!persistErr.isNullOrBlank()) {
                                        val err = message("保存失败，请重试", "Save failed. Try again.") + " ($persistErr)"
                                        saveErrorMsg = err
                                        onToast(err)
                                        return@launch
                                    }
                                    if ((submitPurpose == "chat" || submitPurpose == "all") &&
                                        SolCcSwitchStore.primaryModelId(saved).isNotBlank() &&
                                        app.ccSwitch.isProfileConfigured(saved)) previousService?.let(app::clearManagedModel)
                                    val effectiveMsg = if (submitPurpose.isBlank() && externalChat) {
                                        message("已保存，当前对话选择不变", "Saved. Chat selection unchanged.")
                                    } else if (app.ccSwitch.singleAutoProfile()?.id == saved.id && submitPurpose != "all") {
                                        message("已保存，未指定的用途自动共用此模型", "Saved. Unassigned tasks now share this model.")
                                    } else if (submitPurpose.isBlank() && usableProfileCount(app.ccSwitch.state.value) >= 2) {
                                        message("已保存，未指定的专项按用途自动匹配", "Saved. Unassigned tasks use automatic matching.")
                                    } else savedMessage
                                    onSaved(if (needsModel) "$effectiveMsg · $selectedId" else effectiveMsg)
                                }
                            },
                            shape = RoundedCornerShape(16.dp),
                            color = if (!savingProfile && !fetchingModels) palette.blue else palette.surfaceHigh,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                        ) {
                            Box(Modifier.padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                                Text(
                                    text = when {
                                        savingProfile && needsModel -> solTr("正在匹配模型…", "Finding a model…")
                                        savingProfile -> solTr("保存中…", "Saving…")
                                        needsModel -> solTr("自动配置并保存", "Auto-select and save")
                                        purpose.isBlank() -> solTr("保存配置", "Save profile")
                                        else -> solTr("保存并用于", "Save for") + " · " + selectedLabel
                                    },
                                    style = SolType.Body.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                                    color = if (!savingProfile && !fetchingModels) palette.onBlue else palette.ink3,
                                    textAlign = TextAlign.Center,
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
private fun codexSubscriptionSelected(app: SolNextApp): Boolean {
    val account by app.auth.account.collectAsState()
    val owner by app.settings.codexSubscriptionOwner.collectAsState()
    return owner.isNotBlank() && owner == SolSettingsStore.modelReviewId(account?.uid.orEmpty())
}

@Composable
internal fun CodexSubscriptionChoice(app: SolNextApp, palette: OrbitPalette, onToast: (String) -> Unit) {
    val account by app.auth.account.collectAsState()
    val uid = account?.uid?.takeIf { it.isNotBlank() } ?: return
    val selected = codexSubscriptionSelected(app)
    val message = solTr("已切换到 ChatGPT 订阅", "Switched to ChatGPT subscription")
    StudioMiniToolButton(
        label = if (selected) solTr("当前对话使用 ChatGPT 订阅", "Using ChatGPT subscription")
            else solTr("对话使用 ChatGPT 订阅", "Use ChatGPT subscription for chat"),
        bg = if (selected) palette.greenSoft else palette.blue,
        fg = if (selected) palette.green else palette.onBlue,
        modifier = Modifier.fillMaxWidth(),
        enabled = !selected,
    ) {
        if (app.auth.account.value?.uid == uid) {
            app.selectCodexSubscription(uid)
            onToast(message)
        }
    }
}

@Composable
private fun StudioMiniToolButton(
    label: String,
    bg: Color,
    fg: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Surface(
        enabled = enabled,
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
        color = if (active) palette.blueContainer else ed.segmentTrack,
    ) {
        Text(
            text = text,
            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal),
            color = if (active) palette.onBlueContainer else palette.ink2,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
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
    readOnly: Boolean = false,
    singleLine: Boolean = true,
    palette: OrbitPalette,
    hairline: Color,
    leadingIcon: OrbitIconKind? = null,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(13.dp)
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(
            text = label,
            style = SolType.Caption.copy(fontSize = 12.5.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium),
            color = palette.ink2,
        )
        BasicTextField(
            value = value,
            onValueChange = { if (!readOnly) onValueChange(it) },
            readOnly = readOnly,
            singleLine = singleLine,
            maxLines = if (singleLine) 1 else 4,
            keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text),
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
            textStyle = SolType.Body.copy(fontSize = 14.sp, lineHeight = 20.sp, color = if (readOnly) palette.ink3 else palette.ink),
            cursorBrush = SolidColor(palette.blue),
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused }
                .semantics { contentDescription = label },
            decorationBox = { inner ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .clip(shape)
                        .background(if (focused) palette.surface else lerp(palette.surface, palette.surfaceHigh, 0.62f))
                        .border(if (focused) 1.4.dp else 0.8.dp, if (focused) palette.blue else hairline, shape)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    leadingIcon?.let { OrbitIcon(it, if (focused) palette.blue else palette.ink3, 17.dp) }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty()) {
                            Text(
                                text = placeholder,
                                style = SolType.Body.copy(fontSize = 13.sp, lineHeight = 20.sp),
                                color = palette.ink3,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        inner()
                    }
                }
            },
        )
    }
}

@Composable
private fun StudioMultilineField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    minHeightDp: Int = 88,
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
                .heightIn(min = minHeightDp.dp, max = 180.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(lerp(palette.surface, palette.surfaceHigh, 0.62f))
                .border(0.7.dp, hairline, RoundedCornerShape(13.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = false,
                textStyle = SolType.Body.copy(fontSize = 13.sp, lineHeight = 18.sp, color = palette.ink),
                cursorBrush = SolidColor(palette.ink),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
                decorationBox = { inner ->
                    if (value.isEmpty()) {
                        Text(
                            text = placeholder,
                            style = SolType.Body.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                            color = palette.ink3,
                        )
                    }
                    inner()
                },
            )
        }
    }
}

private fun copyToClipboard(
    context: Context,
    label: String,
    text: String,
    sensitive: Boolean = false,
): Boolean = runCatching {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return false
    val clip = ClipData.newPlainText(label, text)
    if (sensitive && Build.VERSION.SDK_INT >= 24) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
    }
    cm.setPrimaryClip(clip)
    true
}.getOrDefault(false)

private fun resolveMcpSyncCodexHomes(context: Context, app: SolNextApp): List<File> {
    val resolved = runCatching { SolOpenAiPkceLogin.resolveAllCodexHomes(context) }.getOrDefault(emptyList())
    return resolved.ifEmpty { listOf(File(app.filesDir, "codex_home")) }
}

private fun resolveCodexHomesWithFallback(context: Context, app: SolNextApp): List<File> {
    val raw = buildList {
        addAll(runCatching { SolOpenAiPkceLogin.resolveAllCodexHomes(context) }.getOrDefault(emptyList()))
        add(File(app.filesDir, "codex_home"))
    }
    val seen = LinkedHashMap<String, File>()
    for (dir in raw) {
        val key = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
        seen.putIfAbsent(key, dir)
    }
    return seen.values.toList()
}

private fun readBoundedPreviewText(path: String, maxBytes: Int = 16_384): String = runCatching {
    val file = File(path)
    if (!file.isFile) return ""
    file.inputStream().use { input ->
        val buf = ByteArray(maxBytes)
        var total = 0
        while (total < maxBytes) {
            val n = input.read(buf, total, maxBytes - total)
            if (n <= 0) break
            total += n
        }
        String(buf, 0, total, Charsets.UTF_8).trim()
    }
}.getOrDefault("")

@Composable
private fun CcSwitchToolsTabContent(
    app: SolNextApp,
    ccState: SolCcSwitchStore.CcSwitchState,
    extrasState: SolCcSwitchExtrasStore.ExtrasState,
    selectedService: ai.sol.next.auth.ModelServiceSelection?,
    subscription: Boolean,
    toolsSubTab: Int,
    onSelectSubTab: (Int) -> Unit,
    catalogQuery: String,
    onCatalogQueryChange: (String) -> Unit,
    skillsScanToken: Int,
    onRescanSkills: () -> Unit,
    palette: OrbitPalette,
    ed: OrbitEditorialPalette,
    cardBg: Color,
    hairline: Color,
    providerName: (String, String) -> String,
    onBusyMessage: (String) -> Unit,
    onAddMcp: () -> Unit,
    onEditMcp: (SolCcSwitchExtrasStore.McpServerEntry) -> Unit,
    onAddPrompt: () -> Unit,
    onEditPrompt: (SolCcSwitchExtrasStore.PromptPresetEntry) -> Unit,
    onAddSkill: () -> Unit,
    onRequestDeleteSkill: (SolCcSwitchExtrasStore.LocalSkillEntry) -> Unit,
    onOpenImport: () -> Unit,
    onToast: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val language = LocalSolLanguage.current
    fun message(zh: String, en: String) = SolZeroBlindspotLocalizer.tr(language, zh, en)
    fun extrasPersistFailureMessage(fallbackZh: String, fallbackEn: String): String {
        val detail = app.ccSwitchExtras.lastPersistError.value?.trim().orEmpty()
        val base = message(fallbackZh, fallbackEn)
        return if (detail.isNotEmpty()) "$base ($detail)" else base
    }
    fun ccSwitchPersistFailureMessage(fallbackZh: String, fallbackEn: String): String {
        val detail = app.ccSwitch.lastPersistError.value?.trim().orEmpty()
        val base = message(fallbackZh, fallbackEn)
        return if (detail.isNotEmpty()) "$base ($detail)" else base
    }
    val extrasLoadGen by app.ccSwitchExtras.storageLoadGeneration.collectAsState()
    val ccLoadGen by app.ccSwitch.storageLoadGeneration.collectAsState()
    val storageFailed = remember(extrasState, extrasLoadGen) { app.ccSwitchExtras.isStorageLoadFailed() }
    val ccStorageFailed = remember(ccState, ccLoadGen) { app.ccSwitch.isStorageLoadFailed() }
    var confirmResetExtrasGen by remember { mutableStateOf<Long?>(null) }

    if (storageFailed) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = palette.redSoft,
            border = BorderStroke(0.8.dp, palette.red.copy(alpha = 0.45f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = solTr("扩展配置读取失败", "Failed to load tools storage"),
                    style = SolType.Body.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.red,
                )
                Text(
                    text = solTr(
                        "已保护现有加密文件不被覆盖。请先尝试重新加载，或确认重置扩展配置。",
                        "Existing encrypted storage is protected from overwrite. Retry loading first, or reset tools storage.",
                    ),
                    style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                    color = palette.ink2,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StudioMiniToolButton(
                        label = solTr("重试加载", "Retry load"),
                        bg = ed.obsidianBg,
                        fg = ed.obsidianFg,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    app.ccSwitchExtras.retryLoadFromDisk()
                                }
                                onToast(
                                    if (ok) message("已重新加载扩展配置", "Tools storage reloaded")
                                    else message("重试加载失败", "Retry load failed"),
                                )
                            }
                        },
                    )
                    StudioMiniToolButton(
                        label = solTr("重置配置", "Reset storage"),
                        bg = ed.segmentTrack,
                        fg = palette.red,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            confirmResetExtrasGen = app.ccSwitchExtras.storageLoadGeneration.value
                        },
                    )
                }
            }
        }
    }

    confirmResetExtrasGen?.let { expectedGen ->
        AlertDialog(
            onDismissRequest = { confirmResetExtrasGen = null },
            title = { Text(solTr("确认重置扩展配置？", "Reset tools storage?")) },
            text = {
                Text(
                    solTr(
                        "这将永久清空无法读取的 MCP 服务与自定义提示词文件，且无法撤销。建议先尝试「重试加载」。",
                        "This will permanently wipe the unreadable MCP servers and custom prompts storage file and cannot be undone. Try Retry load first.",
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmResetExtrasGen = null
                        scope.launch {
                            val (didReset, stillFailed) = withContext(Dispatchers.IO) {
                                val resetOk = app.ccSwitchExtras.resetCorruptedStorageChecked(expectedGeneration = expectedGen)
                                resetOk to app.ccSwitchExtras.isStorageLoadFailed()
                            }
                            onToast(
                                when {
                                    didReset -> message("已重置扩展配置", "Tools storage reset")
                                    !stillFailed -> message("扩展配置已自动恢复，已保留原有数据", "Tools storage already recovered; existing data preserved")
                                    else -> message("存储状态已变化，请刷新后重试", "Storage state changed; please retry")
                                },
                            )
                        }
                    },
                ) { Text(solTr("确认重置", "Reset"), color = palette.red) }
            },
            dismissButton = {
                TextButton(onClick = { confirmResetExtrasGen = null }) { Text(solTr("取消", "Cancel")) }
            },
        )
    }

    // ── Sub-tab Segmented Pills ──
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        listOf(
            0 to solTr("MCP 服务", "MCP"),
            1 to solTr("提示词", "Prompts"),
            2 to solTr("本地技能", "Skills"),
            3 to solTr("目录与备份", "Catalog & Backup"),
        ).forEach { (idx, label) ->
            val sel = toolsSubTab == idx
            Surface(
                onClick = { onSelectSubTab(idx) },
                shape = CircleShape,
                color = if (sel) ed.obsidianBg else ed.segmentTrack,
            ) {
                Text(
                    text = label,
                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Medium),
                    color = if (sel) ed.obsidianFg else palette.ink,
                    modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
                )
            }
        }
    }

    when (toolsSubTab) {
        0 -> {
            // ── Sub-tab 0: MCP Server Manager ──
            val enabledCount = extrasState.mcpServers.count { it.enabled }
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = cardBg,
                border = BorderStroke(0.7.dp, hairline),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = solTr("MCP 服务管理", "MCP Servers"),
                                style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.ink,
                            )
                            Text(
                                text = solTr("已启用", "Enabled") + " · $enabledCount / ${extrasState.mcpServers.size}",
                                style = SolType.Micro.copy(fontSize = 11.5.sp),
                                color = palette.ink3,
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StudioMiniToolButton(
                            label = solTr("添加 MCP", "Add MCP"),
                            bg = ed.obsidianBg,
                            fg = ed.obsidianFg,
                            modifier = Modifier.weight(1f),
                            onClick = onAddMcp,
                        )
                        StudioMiniToolButton(
                            label = solTr("同步到 Codex", "Sync to Codex"),
                            bg = ed.segmentTrack,
                            fg = if (storageFailed) palette.ink3 else palette.ink,
                            enabled = !storageFailed,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (storageFailed) return@StudioMiniToolButton
                                scope.launch {
                                    onBusyMessage(message("正在同步 MCP 到 Codex…", "Syncing MCP servers to Codex…"))
                                    val (okCnt, totalCnt, blockedByStorageFail) = withContext(Dispatchers.IO) {
                                        if (app.ccSwitchExtras.isStorageLoadFailed()) {
                                            Triple(0, 0, true)
                                        } else {
                                            val homes = resolveMcpSyncCodexHomes(context, app)
                                            var ok = 0
                                            homes.forEach { home ->
                                                if (app.ccSwitchExtras.syncEnabledMcpToCodexToml(home)) ok++
                                            }
                                            Triple(ok, homes.size, false)
                                        }
                                    }
                                    onBusyMessage("")
                                    onToast(
                                        when {
                                            blockedByStorageFail -> message(
                                                "扩展配置读取失败，已阻止同步以保护现有 Codex 配置",
                                                "Tools storage failed to load; sync blocked to protect Codex config",
                                            )
                                            totalCnt > 0 && okCnt == totalCnt ->
                                                message("已同步到 Codex config.toml", "Synced to Codex config.toml") + " · $okCnt"
                                            else ->
                                                message("Codex 同步失败", "Codex sync failed") + " ($okCnt/$totalCnt)"
                                        },
                                    )
                                }
                            },
                        )
                    }
                }
            }

            // Popular MCP Templates Strip
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = solTr("热门 MCP 模板", "Popular MCP templates"),
                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink2,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SolCcSwitchExtrasStore.MCP_TEMPLATES.forEach { tpl ->
                        val existing = extrasState.mcpServers.firstOrNull { it.id == tpl.id }
                        val installed = existing != null
                        Surface(
                            onClick = {
                                if (existing != null) {
                                    onEditMcp(existing)
                                } else {
                                    scope.launch {
                                        val entry = withContext(Dispatchers.IO) {
                                            app.ccSwitchExtras.installMcpTemplate(tpl.id, enabled = true)
                                        }
                                        if (entry != null) {
                                            onToast(message("已安装并启用 MCP 模板", "Installed MCP template") + " · " + entry.name)
                                        } else {
                                            onToast(
                                                extrasPersistFailureMessage(
                                                    "无法安装 MCP 模板，存储已锁定或写入异常",
                                                    "Could not install MCP template. Storage is locked or write failed.",
                                                ),
                                            )
                                        }
                                    }
                                }
                            },
                            shape = RoundedCornerShape(14.dp),
                            color = if (installed) palette.greenSoft else cardBg,
                            border = BorderStroke(
                                width = if (installed) 1.dp else 0.7.dp,
                                color = if (installed) palette.green.copy(alpha = 0.5f) else hairline,
                            ),
                        ) {
                            Column(
                                modifier = Modifier
                                    .widthIn(min = 120.dp, max = 210.dp)
                                    .padding(horizontal = 11.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Text(
                                        text = tpl.name,
                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                        color = if (installed) palette.green else palette.ink,
                                        maxLines = 1,
                                    )
                                    if (installed) {
                                        Text(
                                            text = solTr("已添加", "Added"),
                                            style = SolType.Micro.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
                                            color = palette.green,
                                        )
                                    }
                                }
                                Text(
                                    text = solTr(tpl.description, tpl.descriptionEn),
                                    style = SolType.Micro.copy(fontSize = 10.5.sp, lineHeight = 14.sp),
                                    color = palette.ink3,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            if (extrasState.mcpServers.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = cardBg,
                    border = BorderStroke(0.7.dp, hairline),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = solTr("暂无 MCP 服务，点击上方模板一键安装或手动添加。", "No MCP servers yet. Tap a template above or add one manually."),
                        style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                        color = palette.ink3,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            } else {
                extrasState.mcpServers.forEach { server ->
                    val endpointSummary = if (server.transport == SolCcSwitchExtrasStore.TRANSPORT_STDIO) {
                        (listOf(server.command) + server.args).filter { it.isNotBlank() }.joinToString(" ")
                    } else {
                        server.url
                    }
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = cardBg,
                        border = BorderStroke(
                            width = if (server.enabled) 1.dp else 0.7.dp,
                            color = if (server.enabled) ed.obsidianBg.copy(alpha = 0.6f) else hairline,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = server.name,
                                            style = SolType.Body.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                                            color = palette.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        Surface(shape = CircleShape, color = ed.segmentTrack) {
                                            Text(
                                                text = server.transport.uppercase(),
                                                style = SolType.Micro.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                                                color = palette.ink2,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                    if (endpointSummary.isNotBlank()) {
                                        Text(
                                            text = endpointSummary,
                                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                                            color = palette.ink3,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Switch(
                                    checked = server.enabled,
                                    onCheckedChange = { checked ->
                                        scope.launch {
                                            val updated = withContext(Dispatchers.IO) {
                                                app.ccSwitchExtras.toggleMcpServer(server.id, checked)
                                            }
                                            if (updated == null) {
                                                onToast(
                                                    extrasPersistFailureMessage(
                                                        "MCP 状态更新失败，存储已锁定或写入异常",
                                                        "Could not update MCP server state. Storage is locked or write failed.",
                                                    ),
                                                )
                                            }
                                        }
                                    },
                                )
                            }
                            if (server.description.isNotBlank() || server.descriptionEn.isNotBlank()) {
                                val descText = if (server.description.isNotBlank() && server.descriptionEn.isNotBlank()) {
                                    solTr(server.description, server.descriptionEn)
                                } else {
                                    server.description.ifBlank { server.descriptionEn }
                                }
                                Text(
                                    text = descText,
                                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                                    color = palette.ink2,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (server.env.isNotEmpty()) {
                                    Surface(shape = RoundedCornerShape(8.dp), color = ed.segmentTrack) {
                                        Text(
                                            text = solTr("环境变量", "Env") + " · ${server.env.size}",
                                            style = SolType.Micro.copy(fontSize = 10.5.sp),
                                            color = palette.ink2,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        )
                                    }
                                }
                                if (server.headers.isNotEmpty()) {
                                    Surface(shape = RoundedCornerShape(8.dp), color = ed.segmentTrack) {
                                        Text(
                                            text = solTr("请求头", "Headers") + " · ${server.headers.size}",
                                            style = SolType.Micro.copy(fontSize = 10.5.sp),
                                            color = palette.ink2,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        )
                                    }
                                }
                                Spacer(Modifier.weight(1f))
                                CompactUtilityPill(
                                    label = solTr("编辑", "Edit"),
                                    bg = ed.segmentTrack,
                                    fg = palette.ink,
                                    onClick = { onEditMcp(server) },
                                )
                                CompactUtilityPill(
                                    label = solTr("删除", "Delete"),
                                    bg = palette.redSoft,
                                    fg = palette.red,
                                    onClick = {
                                        scope.launch {
                                            val deleted = withContext(Dispatchers.IO) {
                                                app.ccSwitchExtras.deleteMcpServer(server.id)
                                            }
                                            if (deleted) {
                                                onToast(message("MCP 服务已删除", "MCP server deleted"))
                                            } else {
                                                onToast(
                                                    extrasPersistFailureMessage(
                                                        "删除 MCP 服务失败，存储已锁定或写入异常",
                                                        "Could not delete MCP server. Storage is locked or write failed.",
                                                    ),
                                                )
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        1 -> {
            // ── Sub-tab 1: System Prompts Presets ──
            val activePrompt = extrasState.prompts.firstOrNull { it.id == extrasState.activePromptId }
                ?: extrasState.prompts.firstOrNull { it.enabled }
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = cardBg,
                border = BorderStroke(0.7.dp, hairline),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = solTr("系统提示词预设", "System Prompt Presets"),
                            style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink,
                        )
                        Text(
                            text = if (activePrompt != null) {
                                val title = if (activePrompt.builtIn && activePrompt.nameEn.isNotBlank()) {
                                    solTr(activePrompt.name, activePrompt.nameEn)
                                } else {
                                    activePrompt.name
                                }
                                solTr("当前生效", "Active") + " · " + title
                            } else {
                                solTr("当前未启用系统提示词", "No active prompt preset")
                            },
                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                            color = if (activePrompt != null) palette.green else palette.ink3,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StudioMiniToolButton(
                            label = solTr("新建提示词", "New prompt"),
                            bg = ed.obsidianBg,
                            fg = ed.obsidianFg,
                            modifier = Modifier.weight(1f),
                            onClick = onAddPrompt,
                        )
                        if (extrasState.activePromptId.isNotBlank()) {
                            StudioMiniToolButton(
                                label = solTr("停用当前", "Deactivate"),
                                bg = ed.segmentTrack,
                                fg = palette.ink,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    scope.launch {
                                        val (ok, _) = withContext(Dispatchers.IO) {
                                            app.ccSwitchExtras.setActivePromptChecked(null)
                                        }
                                        if (ok) {
                                            onToast(message("已停用系统提示词", "Prompt preset deactivated"))
                                        } else {
                                            onToast(
                                                extrasPersistFailureMessage(
                                                    "停用提示词失败，存储已锁定或写入异常",
                                                    "Could not deactivate prompt. Storage is locked or write failed.",
                                                ),
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }

            extrasState.prompts.forEach { entry ->
                val isActive = entry.enabled || entry.id == extrasState.activePromptId
                val displayName = if (entry.builtIn && entry.nameEn.isNotBlank()) {
                    solTr(entry.name, entry.nameEn)
                } else {
                    entry.name
                }
                val displayDesc = if (entry.builtIn && entry.description.isNotBlank() && entry.descriptionEn.isNotBlank()) {
                    solTr(entry.description, entry.descriptionEn)
                } else {
                    entry.description.ifBlank { entry.descriptionEn }
                }
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = cardBg,
                    border = BorderStroke(
                        width = if (isActive) 1.2.dp else 0.7.dp,
                        color = if (isActive) palette.green.copy(alpha = 0.65f) else hairline,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = displayName,
                                style = SolType.Body.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.ink,
                                modifier = Modifier.weight(1f),
                            )
                            if (entry.builtIn) {
                                Surface(shape = CircleShape, color = ed.segmentTrack) {
                                    Text(
                                        text = solTr("内置", "Built-in"),
                                        style = SolType.Micro.copy(fontSize = 10.sp),
                                        color = palette.ink3,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            if (isActive) {
                                Surface(shape = CircleShape, color = palette.greenSoft) {
                                    Text(
                                        text = solTr("当前生效", "Active"),
                                        style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                                        color = palette.green,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                        if (displayDesc.isNotBlank()) {
                            Text(
                                text = displayDesc,
                                style = SolType.Micro.copy(fontSize = 11.5.sp),
                                color = palette.ink3,
                            )
                        }
                        Text(
                            text = entry.content,
                            style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                            color = palette.ink2,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CompactUtilityPill(
                                label = if (isActive) solTr("停用", "Disable") else solTr("启用", "Enable"),
                                bg = if (isActive) ed.segmentTrack else ed.obsidianBg,
                                fg = if (isActive) palette.ink else ed.obsidianFg,
                                onClick = {
                                    scope.launch {
                                        val targetId = if (isActive) null else entry.id
                                        val (ok, _) = withContext(Dispatchers.IO) {
                                            app.ccSwitchExtras.setActivePromptChecked(targetId)
                                        }
                                        if (ok) {
                                            if (isActive) {
                                                onToast(message("已停用系统提示词", "Prompt preset deactivated"))
                                            } else {
                                                onToast(message("已启用提示词", "Prompt activated") + " · " + displayName)
                                            }
                                        } else {
                                            onToast(
                                                extrasPersistFailureMessage(
                                                    "更新提示词状态失败，存储已锁定或写入异常",
                                                    "Could not update prompt state. Storage is locked or write failed.",
                                                ),
                                            )
                                        }
                                    }
                                },
                            )
                            CompactUtilityPill(
                                label = solTr("复制", "Copy"),
                                bg = ed.segmentTrack,
                                fg = palette.ink,
                                onClick = {
                                    val ok = copyToClipboard(context, "Prompt Preset", entry.content, sensitive = false)
                                    onToast(
                                        if (ok) message("已复制提示词内容", "Prompt copied to clipboard")
                                        else message("复制失败", "Copy failed"),
                                    )
                                },
                            )
                            CompactUtilityPill(
                                label = solTr("编辑", "Edit"),
                                bg = ed.segmentTrack,
                                fg = palette.ink,
                                onClick = { onEditPrompt(entry) },
                            )
                            if (!entry.builtIn) {
                                CompactUtilityPill(
                                    label = solTr("删除", "Delete"),
                                    bg = palette.redSoft,
                                    fg = palette.red,
                                    onClick = {
                                        scope.launch {
                                            val deleted = withContext(Dispatchers.IO) {
                                                app.ccSwitchExtras.deletePrompt(entry.id)
                                            }
                                            if (deleted) {
                                                onToast(message("提示词已删除", "Prompt deleted"))
                                            } else {
                                                onToast(
                                                    extrasPersistFailureMessage(
                                                        "删除提示词失败，存储已锁定或写入异常",
                                                        "Could not delete prompt. Storage is locked or write failed.",
                                                    ),
                                                )
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        2 -> {
            // ── Sub-tab 2: Local Skills (SKILL.md) Manager ──
            var localSkills by remember { mutableStateOf<List<SolCcSwitchExtrasStore.LocalSkillEntry>>(emptyList()) }
            var scanningSkills by remember { mutableStateOf(false) }
            var expandedSkillFile by remember { mutableStateOf<String?>(null) }
            var previewCache by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

            LaunchedEffect(skillsScanToken) {
                scanningSkills = true
                val scanned = withContext(Dispatchers.IO) {
                    val roots = resolveCodexHomesWithFallback(context, app)
                    app.ccSwitchExtras.scanLocalSkills(roots)
                }
                localSkills = scanned
                scanningSkills = false
            }

            LaunchedEffect(expandedSkillFile) {
                val targetPath = expandedSkillFile ?: return@LaunchedEffect
                if (targetPath !in previewCache) {
                    val text = withContext(Dispatchers.IO) { readBoundedPreviewText(targetPath) }
                    previewCache = previewCache + (targetPath to text)
                }
            }

            Surface(
                shape = RoundedCornerShape(18.dp),
                color = cardBg,
                border = BorderStroke(0.7.dp, hairline),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = solTr("本地技能 (SKILL.md)", "Local Skills (SKILL.md)"),
                            style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink,
                        )
                        Text(
                            text = solTr("已发现本地技能", "Local skills found") + " · ${localSkills.size}",
                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                            color = palette.ink3,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StudioMiniToolButton(
                            label = solTr("新建技能", "New skill"),
                            bg = ed.obsidianBg,
                            fg = ed.obsidianFg,
                            modifier = Modifier.weight(1f),
                            onClick = onAddSkill,
                        )
                        StudioMiniToolButton(
                            label = solTr("刷新", "Refresh"),
                            bg = ed.segmentTrack,
                            fg = palette.ink,
                            modifier = Modifier.weight(1f),
                            onClick = onRescanSkills,
                        )
                    }
                }
            }

            if (scanningSkills && localSkills.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = cardBg,
                    border = BorderStroke(0.7.dp, hairline),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = solTr("正在扫描本地技能…", "Scanning local skills…"),
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = palette.ink3,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            } else if (localSkills.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = cardBg,
                    border = BorderStroke(0.7.dp, hairline),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = solTr("未发现本地 SKILL.md 技能，可点击「新建技能」快速创建。", "No local SKILL.md skills found. Tap New skill to create one."),
                        style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                        color = palette.ink3,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            } else {
                localSkills.forEach { skill ->
                    val expanded = expandedSkillFile == skill.skillFilePath
                    val rootBase = File(skill.rootPath).name.ifBlank { "codex" }
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = cardBg,
                        border = BorderStroke(0.7.dp, hairline),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        expandedSkillFile = if (expanded) null else skill.skillFilePath
                                    },
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = skill.name,
                                            style = SolType.Body.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                                            color = palette.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        Surface(shape = CircleShape, color = ed.segmentTrack) {
                                            Text(
                                                text = skill.slug,
                                                style = SolType.Micro.copy(fontSize = 10.sp),
                                                color = palette.ink2,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                    if (skill.description.isNotBlank()) {
                                        Text(
                                            text = skill.description,
                                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                                            color = palette.ink2,
                                            maxLines = if (expanded) 4 else 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Text(
                                        text = "$rootBase/skills/${skill.slug}",
                                        style = SolType.Micro.copy(fontSize = 10.5.sp),
                                        color = palette.ink3,
                                    )
                                }
                                Text(
                                    text = if (expanded) "▴" else "▾",
                                    style = SolType.Micro.copy(fontSize = 12.sp),
                                    color = palette.ink3,
                                )
                            }
                            if (expanded) {
                                val preview = previewCache[skill.skillFilePath].orEmpty()
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (palette.isDark) Color(0xFF171B24) else Color(0xFFF3F5F8),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = preview.ifBlank { solTr("加载预览中…", "Loading preview…") },
                                        style = SolType.Micro.copy(fontSize = 11.sp, lineHeight = 16.sp),
                                        color = palette.ink2,
                                        maxLines = 14,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(10.dp),
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                CompactUtilityPill(
                                    label = solTr("删除", "Delete"),
                                    bg = palette.redSoft,
                                    fg = palette.red,
                                    onClick = { onRequestDeleteSkill(skill) },
                                )
                            }
                        }
                    }
                }
            }
        }

        else -> {
            // ── Sub-tab 3: Aggregated Model Catalog & Backup/Restore ──
            val catalogEntries = remember(ccState.profiles) {
                val out = mutableListOf<Pair<SolCcSwitchStore.ProviderProfile, String>>()
                val seen = HashSet<String>()
                ccState.profiles
                    .filter { it.id != SolTrialGatewayClient.TRIAL_PROFILE_ID && app.ccSwitch.isProfileConfigured(it) }
                    .forEach { profile ->
                        val candidates = buildList {
                            if (profile.chatModel.isNotBlank()) add(profile.chatModel.trim())
                            profile.cachedModels.forEach { m ->
                                val t = m.trim()
                                if (t.isNotEmpty()) add(t)
                            }
                        }
                        candidates.forEach { modelId ->
                            val key = "${profile.id}|${modelId.lowercase()}"
                            if (seen.add(key)) {
                                out += profile to modelId
                            }
                        }
                    }
                out
            }
            val filteredCatalog = remember(catalogEntries, catalogQuery) {
                val q = catalogQuery.trim()
                if (q.isEmpty()) {
                    catalogEntries
                } else {
                    catalogEntries.filter { (p, m) ->
                        m.contains(q, ignoreCase = true) || p.name.contains(q, ignoreCase = true)
                    }
                }
            }

            // Aggregated Model Catalog Card
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = cardBg,
                border = BorderStroke(0.7.dp, hairline),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = solTr("聚合模型目录", "Aggregated Model Catalog"),
                            style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink,
                        )
                        Surface(shape = CircleShape, color = ed.segmentTrack) {
                            Text(
                                text = "${filteredCatalog.size}",
                                style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.ink2,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                    StudioLabeledField(
                        label = solTr("搜索已同步模型", "Search synced models"),
                        value = catalogQuery,
                        onValueChange = onCatalogQueryChange,
                        placeholder = solTr("输入模型名或服务商名称", "Model ID or provider name"),
                        palette = palette,
                        hairline = hairline,
                    )
                    if (filteredCatalog.isEmpty()) {
                        Text(
                            text = solTr(
                                "暂无可用模型目录，请先在「模型配置」中测试并同步已配置的线路。",
                                "No synced models yet. Test & sync a configured profile first.",
                            ),
                            style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                            color = palette.ink3,
                        )
                    } else {
                        val visibleCatalog = filteredCatalog.take(60)
                        visibleCatalog.forEachIndexed { idx, (profile, modelId) ->
                            val isCurrent = !subscription && selectedService == null &&
                                ccState.activeChatProfileId == profile.id &&
                                profile.chatModel == modelId
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                    Text(
                                        text = modelId,
                                        style = SolType.Body.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                                        color = palette.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = providerName(profile.id, profile.name),
                                        style = SolType.Micro.copy(fontSize = 11.sp),
                                        color = palette.ink3,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                CompactUtilityPill(
                                    label = if (isCurrent) solTr("当前对话", "Active") else solTr("设为对话", "Use"),
                                    bg = if (isCurrent) palette.greenSoft else ed.obsidianBg,
                                    fg = if (isCurrent) palette.green else ed.obsidianFg,
                                    onClick = {
                                        scope.launch {
                                            val (swapped, persistErr) = withContext(Dispatchers.IO) {
                                                app.ccSwitch.assignModuleSlot("chat", profile.id, modelId) to
                                                    app.ccSwitch.lastPersistError.value
                                            }
                                            if (swapped != null && persistErr.isNullOrBlank()) {
                                                selectedService?.let(app::clearManagedModel)
                                                onToast(message("对话已切换", "Chat updated") + " · " + swapped.chatModel)
                                            } else {
                                                onToast(ccSwitchPersistFailureMessage("切换模型失败", "Could not switch model"))
                                            }
                                        }
                                    },
                                )
                            }
                            if (idx < visibleCatalog.lastIndex) {
                                HorizontalDivider(thickness = 0.5.dp, color = hairline)
                            }
                        }
                        if (filteredCatalog.size > visibleCatalog.size) {
                            Text(
                                text = solTr("仅显示前 60 项，请输入关键词进一步筛选", "Showing first 60 matches. Refine your search to see more."),
                                style = SolType.Micro.copy(fontSize = 11.sp),
                                color = palette.ink3,
                            )
                        }
                    }
                }
            }

            // Backup & Restore Card
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = cardBg,
                border = BorderStroke(0.7.dp, hairline),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = solTr("备份与恢复", "Backup & Restore"),
                        style = SolType.Body.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                    )
                    Text(
                        text = solTr(
                            "导出备份会自动隐藏 API Key 与敏感环境变量，剪贴板自动标记为敏感内容。",
                            "Exports redact API keys and sensitive env secrets, and mark clipboard copies as sensitive.",
                        ),
                        style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                        color = palette.ink3,
                    )
                    StudioMiniToolButton(
                        label = solTr("复制模型配置备份（已脱敏）", "Copy profiles backup (redacted)"),
                        bg = ed.segmentTrack,
                        fg = if (ccStorageFailed) palette.ink3 else palette.ink,
                        enabled = !ccStorageFailed,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            scope.launch {
                                val json = withContext(Dispatchers.IO) {
                                    if (app.ccSwitch.isStorageLoadFailed()) null else app.ccSwitch.exportRedactedJson()
                                }
                                if (json == null) {
                                    onToast(message("模型配置存储读取失败，无法导出备份", "Model profiles storage failed to load; export blocked"))
                                    return@launch
                                }
                                val ok = copyToClipboard(context, "CC-Switch Profiles Backup", json, sensitive = true)
                                onToast(
                                    if (ok) message("已复制模型配置备份（已脱敏）", "Copied redacted profiles backup")
                                    else message("复制失败", "Copy failed"),
                                )
                            }
                        },
                    )
                    StudioMiniToolButton(
                        label = solTr("复制 MCP 与提示词备份（已脱敏）", "Copy MCP & prompts backup (redacted)"),
                        bg = ed.segmentTrack,
                        fg = if (storageFailed) palette.ink3 else palette.ink,
                        enabled = !storageFailed,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            scope.launch {
                                val json = withContext(Dispatchers.IO) {
                                    if (app.ccSwitchExtras.isStorageLoadFailed()) null else app.ccSwitchExtras.exportExtrasJson()
                                }
                                if (json == null) {
                                    onToast(message("扩展配置读取失败，无法导出备份", "Tools storage failed to load; export blocked"))
                                    return@launch
                                }
                                val ok = copyToClipboard(context, "CC-Switch Tools Backup", json, sensitive = true)
                                onToast(
                                    if (ok) message("已复制 MCP 与提示词备份（已脱敏）", "Copied redacted MCP & prompts backup")
                                    else message("复制失败", "Copy failed"),
                                )
                            }
                        },
                    )
                    StudioMiniToolButton(
                        label = solTr("导入配置 / 链接 / 备份", "Import profile, link, or backup"),
                        bg = ed.obsidianBg,
                        fg = ed.obsidianFg,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenImport,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickSwapModelOverlay(
    profile: SolCcSwitchStore.ProviderProfile,
    palette: OrbitPalette,
    ed: OrbitEditorialPalette,
    canvasBg: Color,
    hairline: Color,
    onDismiss: () -> Unit,
    onApply: (String, onError: (String) -> Unit) -> Unit,
) {
    var modelDraft by remember(profile.id) { mutableStateOf(profile.chatModel) }
    var filterQuery by remember(profile.id) { mutableStateOf("") }
    var saving by remember(profile.id) { mutableStateOf(false) }
    var errorMsg by remember(profile.id) { mutableStateOf<String?>(null) }
    val filteredModels = remember(profile.cachedModels, filterQuery) {
        val q = filterQuery.trim()
        if (q.isEmpty()) profile.cachedModels
        else profile.cachedModels.filter { it.contains(q, ignoreCase = true) }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x88000000))
            .clickable { if (!saving) onDismiss() }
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
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = solTr("快速切换对话模型", "Quick swap chat model"),
                        style = SolType.Title.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                    )
                    Text(
                        text = profile.name,
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = palette.ink3,
                    )
                }
                StudioLabeledField(
                    label = solTr("模型 ID", "Model ID"),
                    value = modelDraft,
                    onValueChange = { modelDraft = it; errorMsg = null },
                    placeholder = solTr("输入模型 ID", "Enter model ID"),
                    palette = palette,
                    hairline = hairline,
                )
                if (profile.cachedModels.size > 8) {
                    StudioLabeledField(
                        label = solTr("筛选已缓存模型", "Filter cached models"),
                        value = filterQuery,
                        onValueChange = { filterQuery = it },
                        placeholder = solTr("输入关键词筛选", "Filter by name"),
                        palette = palette,
                        hairline = hairline,
                    )
                }
                if (filteredModels.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        filteredModels.take(32).forEach { m ->
                            val sel = modelDraft.equals(m, ignoreCase = true)
                            Surface(
                                onClick = { modelDraft = m; errorMsg = null },
                                shape = CircleShape,
                                color = if (sel) ed.obsidianBg else ed.segmentTrack,
                            ) {
                                Text(
                                    text = m,
                                    style = SolType.Micro.copy(fontSize = 11.sp),
                                    color = if (sel) ed.obsidianFg else palette.ink,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                }
                if (!errorMsg.isNullOrBlank()) {
                    Text(
                        text = errorMsg.orEmpty(),
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        color = palette.red,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Surface(
                        enabled = !saving,
                        onClick = onDismiss,
                        shape = RoundedCornerShape(12.dp),
                        color = ed.segmentTrack,
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                            Text(solTr("取消", "Cancel"), style = SolType.Micro, color = palette.ink)
                        }
                    }
                    Surface(
                        enabled = !saving && modelDraft.trim().isNotBlank(),
                        onClick = {
                            if (saving) return@Surface
                            val clean = modelDraft.trim()
                            if (clean.isNotEmpty()) {
                                saving = true
                                errorMsg = null
                                onApply(clean) { err ->
                                    saving = false
                                    errorMsg = err
                                }
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        color = if (!saving && modelDraft.trim().isNotBlank()) ed.obsidianBg else ed.segmentTrack,
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                            Text(
                                text = if (saving) solTr("保存中…", "Saving…") else solTr("应用", "Apply"),
                                style = SolType.Micro.copy(fontWeight = FontWeight.SemiBold),
                                color = if (!saving && modelDraft.trim().isNotBlank()) ed.obsidianFg else palette.ink3,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun McpServerEditorOverlay(
    existing: SolCcSwitchExtrasStore.McpServerEntry?,
    palette: OrbitPalette,
    ed: OrbitEditorialPalette,
    canvasBg: Color,
    hairline: Color,
    onDismiss: () -> Unit,
    onSave: (SolCcSwitchExtrasStore.McpServerEntry, onError: (String) -> Unit) -> Unit,
    onResetToDefaults: ((onError: (String) -> Unit) -> Unit)? = null,
) {
    val language = LocalSolLanguage.current
    fun message(zh: String, en: String) = SolZeroBlindspotLocalizer.tr(language, zh, en)

    val isEditing = existing != null
    var idDraft by remember(existing?.id) { mutableStateOf(existing?.id.orEmpty()) }
    var nameDraft by remember(existing?.id) { mutableStateOf(existing?.name.orEmpty()) }
    var transport by remember(existing?.id) { mutableStateOf(existing?.transport ?: SolCcSwitchExtrasStore.TRANSPORT_STDIO) }
    var commandDraft by remember(existing?.id) { mutableStateOf(existing?.command.orEmpty()) }
    var argsList by remember(existing?.id) { mutableStateOf(existing?.args?.toList() ?: emptyList()) }
    var urlDraft by remember(existing?.id) { mutableStateOf(existing?.url.orEmpty()) }
    var envLinesDraft by remember(existing?.id) {
        mutableStateOf(
            existing?.env?.entries?.joinToString("\n") { (k, v) -> "$k=$v" }.orEmpty(),
        )
    }
    var headerLinesDraft by remember(existing?.id) {
        mutableStateOf(
            existing?.headers?.entries?.joinToString("\n") { (k, v) -> "$k=$v" }.orEmpty(),
        )
    }
    var descDraft by remember(existing?.id) { mutableStateOf(existing?.description.orEmpty()) }
    var errorMsg by remember(existing?.id) { mutableStateOf<String?>(null) }
    var saving by remember(existing?.id) { mutableStateOf(false) }
    var confirmResetDefaults by remember(existing?.id) { mutableStateOf(false) }
    val isBuiltInTemplate = existing != null && SolCcSwitchExtrasStore.MCP_TEMPLATES.any { it.id == existing.id }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x88000000))
            .clickable { if (!saving) onDismiss() }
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
                .padding(18.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {},
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = if (existing == null) solTr("添加 MCP 服务", "Add MCP server") else solTr("编辑 MCP 服务", "Edit MCP server"),
                        style = SolType.Title.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                        modifier = Modifier.weight(1f),
                    )
                    if (isBuiltInTemplate && onResetToDefaults != null) {
                        Surface(
                            enabled = !saving,
                            onClick = { confirmResetDefaults = true },
                            shape = CircleShape,
                            color = ed.segmentTrack,
                        ) {
                            Text(
                                text = solTr("恢复默认模板", "Reset to defaults"),
                                style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                                color = palette.blue,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                    }
                }
                StudioLabeledField(
                    label = if (isEditing) {
                        solTr("服务 ID（编辑时不可修改）", "Server ID (read-only)")
                    } else {
                        solTr("服务 ID（英文标识，留空自动生成）", "Server ID (slug, optional)")
                    },
                    value = if (isEditing) existing!!.id else idDraft,
                    onValueChange = { if (!isEditing) { idDraft = it; errorMsg = null } },
                    placeholder = "filesystem",
                    readOnly = isEditing,
                    palette = palette,
                    hairline = hairline,
                )
                StudioLabeledField(
                    label = solTr("显示名称", "Display name"),
                    value = nameDraft,
                    onValueChange = { nameDraft = it; errorMsg = null },
                    placeholder = "Filesystem",
                    palette = palette,
                    hairline = hairline,
                )
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        text = solTr("传输协议", "Transport"),
                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                        color = palette.ink2,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            SolCcSwitchExtrasStore.TRANSPORT_STDIO to "STDIO",
                            SolCcSwitchExtrasStore.TRANSPORT_HTTP to "HTTP",
                            SolCcSwitchExtrasStore.TRANSPORT_SSE to "SSE",
                        ).forEach { (key, label) ->
                            val sel = transport == key
                            Surface(
                                onClick = { transport = key; errorMsg = null },
                                shape = CircleShape,
                                color = if (sel) ed.obsidianBg else ed.segmentTrack,
                            ) {
                                Text(
                                    text = label,
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                    color = if (sel) ed.obsidianFg else palette.ink,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                }
                if (transport == SolCcSwitchExtrasStore.TRANSPORT_STDIO) {
                    StudioLabeledField(
                        label = solTr("启动命令", "Command"),
                        value = commandDraft,
                        onValueChange = { commandDraft = it; errorMsg = null },
                        placeholder = "npx",
                        palette = palette,
                        hairline = hairline,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = solTr("命令参数列表（无损保留空格与引号）", "Arguments (preserves spaces, quotes, and empty values)"),
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                color = palette.ink2,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            Surface(
                                onClick = {
                                    argsList = argsList + ""
                                    errorMsg = null
                                },
                                shape = CircleShape,
                                color = ed.segmentTrack,
                            ) {
                                Text(
                                    text = solTr("+ 添加参数", "+ Add argument"),
                                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.ink,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        }
                        if (argsList.isEmpty()) {
                            Text(
                                text = solTr("暂无参数，可点击「+ 添加参数」逐项添加。", "No arguments yet. Tap + Add argument to add one."),
                                style = SolType.Micro.copy(fontSize = 11.5.sp),
                                color = palette.ink3,
                            )
                        } else {
                            argsList.forEachIndexed { idx, argValue ->
                                val argLabel = solTr("参数", "Argument") + " #${idx + 1}"
                                val removeDesc = solTr("移除参数", "Remove argument") + " #${idx + 1}"
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Surface(shape = RoundedCornerShape(8.dp), color = ed.segmentTrack) {
                                        Text(
                                            text = "#${idx + 1}",
                                            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                            color = palette.ink2,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 6.dp),
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(if (palette.isDark) Color(0xFF171B24) else Color(0xFFF3F5F8))
                                            .border(0.7.dp, hairline, RoundedCornerShape(12.dp))
                                            .padding(horizontal = 10.dp, vertical = 9.dp),
                                    ) {
                                        BasicTextField(
                                            value = argValue,
                                            onValueChange = { updated ->
                                                argsList = argsList.toMutableList().also { list ->
                                                    if (idx in list.indices) list[idx] = updated
                                                }
                                                errorMsg = null
                                            },
                                            singleLine = true,
                                            textStyle = SolType.Body.copy(fontSize = 13.sp, color = palette.ink),
                                            cursorBrush = SolidColor(palette.ink),
                                            modifier = Modifier.fillMaxWidth().semantics { contentDescription = argLabel },
                                            decorationBox = { inner ->
                                                if (argValue.isEmpty()) {
                                                    Text(
                                                        text = solTr("参数值（允许空格与空字符串）", "Argument value (spaces & empty allowed)"),
                                                        style = SolType.Body.copy(fontSize = 12.sp),
                                                        color = palette.ink3,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                                inner()
                                            },
                                        )
                                    }
                                    Surface(
                                        onClick = {
                                            argsList = argsList.toMutableList().also { list ->
                                                if (idx in list.indices) list.removeAt(idx)
                                            }
                                            errorMsg = null
                                        },
                                        shape = CircleShape,
                                        color = palette.redSoft,
                                        modifier = Modifier.size(30.dp).semantics { contentDescription = removeDesc },
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text(
                                                text = "×",
                                                style = SolType.Body.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                                                color = palette.red,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    StudioMultilineField(
                        label = solTr("环境变量（每行 KEY=VALUE，可选）", "Environment variables (KEY=VALUE per line, optional)"),
                        value = envLinesDraft,
                        onValueChange = { envLinesDraft = it },
                        placeholder = "GITHUB_PERSONAL_ACCESS_TOKEN=...",
                        minHeightDp = 72,
                        palette = palette,
                        hairline = hairline,
                    )
                } else {
                    StudioLabeledField(
                        label = solTr("服务地址 URL", "Endpoint URL"),
                        value = urlDraft,
                        onValueChange = { urlDraft = it; errorMsg = null },
                        placeholder = "https://mcp.example.com/sse",
                        palette = palette,
                        hairline = hairline,
                    )
                    StudioMultilineField(
                        label = solTr("HTTP 请求头（每行 Header=Value 或 Header: Value，可选）", "HTTP headers (Header=Value or Header: Value per line, optional)"),
                        value = headerLinesDraft,
                        onValueChange = { headerLinesDraft = it },
                        placeholder = "Authorization=Bearer ...",
                        minHeightDp = 72,
                        palette = palette,
                        hairline = hairline,
                    )
                }
                StudioLabeledField(
                    label = solTr("备注说明（可选）", "Description (optional)"),
                    value = descDraft,
                    onValueChange = { descDraft = it },
                    placeholder = solTr("简短描述该服务的用途", "Short description"),
                    palette = palette,
                    hairline = hairline,
                )
                if (!errorMsg.isNullOrBlank()) {
                    Text(
                        text = errorMsg.orEmpty(),
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        color = palette.red,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Surface(
                        enabled = !saving,
                        onClick = onDismiss,
                        shape = RoundedCornerShape(12.dp),
                        color = ed.segmentTrack,
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                            Text(solTr("取消", "Cancel"), style = SolType.Micro, color = palette.ink)
                        }
                    }
                    Surface(
                        enabled = !saving,
                        onClick = {
                            if (saving) return@Surface
                            val cleanCmd = commandDraft.trim()
                            val cleanUrl = urlDraft.trim()
                            if (transport == SolCcSwitchExtrasStore.TRANSPORT_STDIO) {
                                if (cleanCmd.isEmpty()) {
                                    errorMsg = message("请填写启动命令", "Enter a command")
                                    return@Surface
                                }
                            } else {
                                if (cleanUrl.isEmpty() || cleanUrl.toHttpUrlOrNull() == null) {
                                    errorMsg = message("请填写有效的 HTTP/HTTPS 地址", "Enter a valid HTTP/HTTPS URL")
                                    return@Surface
                                }
                            }
                            val parsedEnv = LinkedHashMap<String, String>()
                            envLinesDraft.lineSequence().forEach { rawLine ->
                                val line = rawLine.trim()
                                val eq = line.indexOf('=')
                                if (eq > 0) {
                                    val k = line.substring(0, eq).trim()
                                    val v = line.substring(eq + 1).trim()
                                    if (k.isNotEmpty()) parsedEnv[k] = v
                                }
                            }
                            val parsedHeaders = LinkedHashMap<String, String>()
                            headerLinesDraft.lineSequence().forEach { rawLine ->
                                val line = rawLine.trim()
                                if (line.isEmpty()) return@forEach
                                val eq = line.indexOf('=')
                                val colon = line.indexOf(':')
                                val sepIdx = when {
                                    eq > 0 && colon > 0 -> minOf(eq, colon)
                                    eq > 0 -> eq
                                    colon > 0 -> colon
                                    else -> -1
                                }
                                if (sepIdx > 0) {
                                    val k = line.substring(0, sepIdx).trim()
                                    val v = line.substring(sepIdx + 1).trim()
                                    if (k.isNotEmpty()) parsedHeaders[k] = v
                                }
                            }
                            val isStdio = transport == SolCcSwitchExtrasStore.TRANSPORT_STDIO
                            val finalId = if (isEditing) existing!!.id else idDraft.trim()
                            val finalEntry = SolCcSwitchExtrasStore.McpServerEntry(
                                id = finalId,
                                name = nameDraft.trim().ifBlank { finalId.ifBlank { cleanCmd.ifBlank { cleanUrl } } },
                                transport = transport,
                                command = if (isStdio) cleanCmd else "",
                                args = if (isStdio) argsList.toList() else emptyList(),
                                url = if (isStdio) "" else cleanUrl,
                                env = if (isStdio) parsedEnv else emptyMap(),
                                headers = if (isStdio) emptyMap() else parsedHeaders,
                                enabled = existing?.enabled ?: true,
                                description = descDraft.trim(),
                                descriptionEn = if (existing != null && descDraft.trim() == existing.description) existing.descriptionEn else "",
                            )
                            saving = true
                            errorMsg = null
                            onSave(finalEntry) { err ->
                                saving = false
                                errorMsg = err
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        color = if (!saving) ed.obsidianBg else ed.segmentTrack,
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                            Text(
                                text = if (saving) solTr("保存中…", "Saving…") else solTr("保存", "Save"),
                                style = SolType.Micro.copy(fontWeight = FontWeight.SemiBold),
                                color = if (!saving) ed.obsidianFg else palette.ink3,
                            )
                        }
                    }
                }
            }
        }
    }

    if (confirmResetDefaults && onResetToDefaults != null) {
        AlertDialog(
            onDismissRequest = { confirmResetDefaults = false },
            title = { Text(solTr("恢复默认模板？", "Reset template to defaults?")) },
            text = {
                Text(
                    solTr(
                        "将使用内置默认参数重置该 MCP 模板，自定义命令、参数与环境变量将被覆盖。",
                        "This will reset this MCP template to its built-in defaults, replacing custom command, arguments, and environment variables.",
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmResetDefaults = false
                        saving = true
                        errorMsg = null
                        onResetToDefaults { err ->
                            saving = false
                            errorMsg = err
                        }
                    },
                ) {
                    Text(solTr("恢复默认", "Reset"), color = palette.red)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmResetDefaults = false }) {
                    Text(solTr("取消", "Cancel"))
                }
            },
        )
    }
}

@Composable
private fun PromptPresetEditorOverlay(
    existing: SolCcSwitchExtrasStore.PromptPresetEntry?,
    palette: OrbitPalette,
    ed: OrbitEditorialPalette,
    canvasBg: Color,
    hairline: Color,
    onDismiss: () -> Unit,
    onSave: (SolCcSwitchExtrasStore.PromptPresetEntry, onError: (String) -> Unit) -> Unit,
) {
    val language = LocalSolLanguage.current
    fun message(zh: String, en: String) = SolZeroBlindspotLocalizer.tr(language, zh, en)

    var nameDraft by remember(existing?.id) { mutableStateOf(existing?.name.orEmpty()) }
    var descDraft by remember(existing?.id) { mutableStateOf(existing?.description.orEmpty()) }
    var contentDraft by remember(existing?.id) { mutableStateOf(existing?.content.orEmpty()) }
    var activateNow by remember(existing?.id) { mutableStateOf(existing?.enabled ?: false) }
    var errorMsg by remember(existing?.id) { mutableStateOf<String?>(null) }
    var saving by remember(existing?.id) { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x88000000))
            .clickable { if (!saving) onDismiss() }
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
                .padding(18.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {},
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = if (existing == null) solTr("新建提示词", "New prompt") else solTr("编辑提示词", "Edit prompt"),
                    style = SolType.Title.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                )
                StudioLabeledField(
                    label = solTr("提示词名称", "Prompt name"),
                    value = nameDraft,
                    onValueChange = { nameDraft = it; errorMsg = null },
                    placeholder = solTr("例如：代码审查专家", "e.g. Strict Code Reviewer"),
                    palette = palette,
                    hairline = hairline,
                )
                StudioLabeledField(
                    label = solTr("简短说明（可选）", "Short description (optional)"),
                    value = descDraft,
                    onValueChange = { descDraft = it },
                    placeholder = solTr("说明适用场景", "When to use this prompt"),
                    palette = palette,
                    hairline = hairline,
                )
                StudioMultilineField(
                    label = solTr("提示词正文", "Prompt content"),
                    value = contentDraft,
                    onValueChange = { contentDraft = it; errorMsg = null },
                    placeholder = solTr("输入系统提示词内容…", "Enter system prompt instructions…"),
                    minHeightDp = 110,
                    palette = palette,
                    hairline = hairline,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = solTr("保存后立即启用", "Activate after saving"),
                        style = SolType.Body.copy(fontSize = 13.sp),
                        color = palette.ink,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = activateNow,
                        onCheckedChange = { activateNow = it },
                    )
                }
                if (!errorMsg.isNullOrBlank()) {
                    Text(
                        text = errorMsg.orEmpty(),
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        color = palette.red,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Surface(
                        enabled = !saving,
                        onClick = onDismiss,
                        shape = RoundedCornerShape(12.dp),
                        color = ed.segmentTrack,
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                            Text(solTr("取消", "Cancel"), style = SolType.Micro, color = palette.ink)
                        }
                    }
                    Surface(
                        enabled = !saving,
                        onClick = {
                            if (saving) return@Surface
                            if (nameDraft.trim().isEmpty()) {
                                errorMsg = message("请填写提示词名称", "Enter a prompt name")
                                return@Surface
                            }
                            if (contentDraft.trim().isEmpty()) {
                                errorMsg = message("请填写提示词正文", "Enter prompt content")
                                return@Surface
                            }
                            val entry = SolCcSwitchExtrasStore.PromptPresetEntry(
                                id = existing?.id.orEmpty(),
                                name = nameDraft.trim(),
                                nameEn = if (existing != null && nameDraft.trim() == existing.name) existing.nameEn else "",
                                content = contentDraft.trim(),
                                description = descDraft.trim(),
                                descriptionEn = if (existing != null && descDraft.trim() == existing.description) existing.descriptionEn else "",
                                enabled = activateNow,
                                builtIn = existing?.builtIn ?: false,
                            )
                            saving = true
                            errorMsg = null
                            onSave(entry) { err ->
                                saving = false
                                errorMsg = err
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        color = if (!saving) ed.obsidianBg else ed.segmentTrack,
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                            Text(
                                text = if (saving) solTr("保存中…", "Saving…") else solTr("保存", "Save"),
                                style = SolType.Micro.copy(fontWeight = FontWeight.SemiBold),
                                color = if (!saving) ed.obsidianFg else palette.ink3,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NewLocalSkillOverlay(
    palette: OrbitPalette,
    ed: OrbitEditorialPalette,
    canvasBg: Color,
    hairline: Color,
    onDismiss: () -> Unit,
    onCreate: (slug: String, name: String, description: String, body: String, onError: (String) -> Unit) -> Unit,
) {
    val language = LocalSolLanguage.current
    fun message(zh: String, en: String) = SolZeroBlindspotLocalizer.tr(language, zh, en)

    var slugDraft by remember { mutableStateOf("") }
    var nameDraft by remember { mutableStateOf("") }
    var descDraft by remember { mutableStateOf("") }
    var bodyDraft by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x88000000))
            .clickable { if (!creating) onDismiss() }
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
                .padding(18.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {},
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = solTr("新建本地技能 (SKILL.md)", "New Local Skill (SKILL.md)"),
                    style = SolType.Title.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                )
                StudioLabeledField(
                    label = solTr("技能标识 slug（小写字母、数字、连字符）", "Skill slug (lowercase letters, digits, hyphens)"),
                    value = slugDraft,
                    onValueChange = { slugDraft = it.lowercase(); errorMsg = null },
                    placeholder = "my-custom-skill",
                    palette = palette,
                    hairline = hairline,
                )
                StudioLabeledField(
                    label = solTr("技能名称", "Skill name"),
                    value = nameDraft,
                    onValueChange = { nameDraft = it; errorMsg = null },
                    placeholder = solTr("例如：SQL 性能优化助手", "e.g. SQL Query Optimizer"),
                    palette = palette,
                    hairline = hairline,
                )
                StudioLabeledField(
                    label = solTr("技能简介", "Description"),
                    value = descDraft,
                    onValueChange = { descDraft = it },
                    placeholder = solTr("简述技能触发条件与用途", "Brief summary of when to use this skill"),
                    palette = palette,
                    hairline = hairline,
                )
                StudioMultilineField(
                    label = solTr("技能指令内容 (Markdown)", "Skill instructions (Markdown)"),
                    value = bodyDraft,
                    onValueChange = { bodyDraft = it; errorMsg = null },
                    placeholder = solTr("输入详细步骤、规范或示例…", "Enter instructions, guidelines, or examples…"),
                    minHeightDp = 100,
                    palette = palette,
                    hairline = hairline,
                )
                if (!errorMsg.isNullOrBlank()) {
                    Text(
                        text = errorMsg.orEmpty(),
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        color = palette.red,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Surface(
                        enabled = !creating,
                        onClick = onDismiss,
                        shape = RoundedCornerShape(12.dp),
                        color = ed.segmentTrack,
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                            Text(solTr("取消", "Cancel"), style = SolType.Micro, color = palette.ink)
                        }
                    }
                    Surface(
                        enabled = !creating,
                        onClick = {
                            if (creating) return@Surface
                            val cleanSlug = slugDraft.trim()
                            if (cleanSlug.isEmpty()) {
                                errorMsg = message("请填写技能标识 slug", "Enter a skill slug")
                                return@Surface
                            }
                            creating = true
                            errorMsg = null
                            onCreate(
                                cleanSlug,
                                nameDraft.trim().ifBlank { cleanSlug },
                                descDraft.trim(),
                                bodyDraft.trim(),
                            ) { err ->
                                creating = false
                                errorMsg = err
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        color = if (!creating) ed.obsidianBg else ed.segmentTrack,
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                            Text(
                                text = if (creating) solTr("创建中…", "Creating…") else solTr("创建技能", "Create skill"),
                                style = SolType.Micro.copy(fontWeight = FontWeight.SemiBold),
                                color = if (!creating) ed.obsidianFg else palette.ink3,
                            )
                        }
                    }
                }
            }
        }
    }
}
