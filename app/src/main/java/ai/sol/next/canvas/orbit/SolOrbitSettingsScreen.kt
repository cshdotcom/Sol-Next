/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.canvas.v8.SolAuthorContactDialog
import ai.sol.next.canvas.v8.SolOrbitLogoMark
import ai.sol.next.kernel.SolHardwareComputeRouter
import ai.sol.next.os.SolPermissionBootstrap
import ai.sol.next.pet.SolDynamicIslandPrefs
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.ui.graphics.Sol3DFloatingPill
import ai.sol.next.ui.graphics.Sol3DSculptedIconBadge
import ai.sol.next.ui.graphics.Sol3DSpatialCard
import ai.sol.next.ui.graphics.sol3DFresnelRimBrush
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import ai.sol.next.voice.SenseVoiceModelStatus
import ai.sol.next.voice.SolAsrHotwordCorrector
import ai.sol.next.voice.SolAsrProvider
import ai.sol.next.voice.SolLocalNeuralAsr
import ai.sol.next.voice.SolLocalNeuralTts
import ai.sol.next.voice.SolSenseVoiceModelManager
import ai.sol.next.voice.SolTtsProvider
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.Locale

private val settingsBenchJson = Json { ignoreUnknownKeys = true; isLenient = true }

private data class HardwareBenchmarkEntry(
    val label: String,
    val simdUs: Long,
    val speedup: Double,
)

/**
 * Sol Next Apple VisionOS Spatial 3D Liquid-Glass Settings Screen (`设置`), structured into 5 spacious zones:
 * 1. `账号与模型服务`
 * 2. `开发者与效率扩展`
 * 3. `语音识别与实时语音`
 * 4. `3D 活体伴生伙伴与默认助手`
 * 5. `自动化、记忆隐私与通用设置`
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SolOrbitSettingsScreen(
    isDark: Boolean,
    app: SolNextApp,
    onBack: () -> Unit,
    onOpenLogin: () -> Unit,
    onRequestAddCustomModel: () -> Unit,
    onEditCustomProfile: (SolSettingsStore.CustomModelProfile) -> Unit = {},
    onOpenPermissionsHub: () -> Unit,
    onOpenConnectorPlugins: () -> Unit,
    onOpenReportArchive: () -> Unit,
    onOpenFrontierHub: () -> Unit,
    onOpenRoutines: () -> Unit,
    onOpenMemory: () -> Unit,
    onOpenCallCenter: () -> Unit,
    onOpenStarPet: () -> Unit = {},
    onOpenSuperHub: () -> Unit = {},
    onOpenDesktopCli: () -> Unit = {},
    onOpenGitHub: () -> Unit = {},
    onOpenKnowledgeVault: () -> Unit = {},
    onOpenThemeStudio: () -> Unit = {},
    onOpenCarDriving: () -> Unit = {},
    onOpenBluetoothHeadset: () -> Unit = {},
    onOpenBatteryHealth: () -> Unit = {},
    onOpenMediaGenConfig: () -> Unit = {},
    permissionRefreshTick: Int = 0,
    initialSheet: String? = null,
    onConsumeInitialSheet: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val palette = rememberOrbitPalette(isDark)
    val scope = rememberCoroutineScope()

    val userAccount by app.auth.account.collectAsState()
    val trialState by app.trialGateway.state.collectAsState()
    val activeProfileId by app.settings.activeModelProfileId.collectAsState()
    val customProfiles by app.settings.customModelProfiles.collectAsState()
    val customApiKey by app.settings.customApiKey.collectAsState()
    val customBaseUrl by app.settings.customApiBaseUrl.collectAsState()
    val customModelId by app.settings.customModelId.collectAsState()
    val deepseekEffort by app.settings.deepseekEffort.collectAsState()
    val ccSwitchState by app.ccSwitch.state.collectAsState()
    val neuralVoiceSid by app.settings.neuralVoiceSid.collectAsState()
    val previewingSid by app.voiceSpeaker.previewingSid.collectAsState()
    val voiceSpeaking by app.voiceSpeaker.speaking.collectAsState()
    val notifyReadout by app.settings.notificationVoiceReadout.collectAsState()
    val taskVoiceMode by app.settings.taskVoiceBroadcastMode.collectAsState()
    val bgVDisplay by app.settings.backgroundVirtualDisplay.collectAsState()
    val zeroAnimTurbo by app.settings.zeroAnimationTurbo.collectAsState()
    val zeroAnimActive by app.dualDriver.zeroAnimationActive.collectAsState()
    val bgConnected by app.bgHelper.connected.collectAsState()
    val themeMode by app.settings.themeMode.collectAsState()
    val appLanguage by app.settings.appLanguage.collectAsState()
    val otaState by app.otaManager.state.collectAsState()
    val routines by app.routineStore.routines.collectAsState()
    val archivedReports by app.reportArchive.reports.collectAsState()
    val callState by app.calls.state.collectAsState()
    val rtVoiceCfg by app.realtimeVoicePrefs.state.collectAsState()
    val starPetState by app.starPet.state.collectAsState()
    remember(app) {
        SolDynamicIslandPrefs.hydrate(app)
        true
    }
    LaunchedEffect(app) {
        withContext(Dispatchers.IO) {
            SolSenseVoiceModelManager.refreshStatus(app)
        }
    }
    val dynamicIslandEnabled by SolDynamicIslandPrefs.enabledFlow.collectAsState()
    val senseVoiceStatus by SolSenseVoiceModelManager.status.collectAsState()
    val tokenStats by app.tokenSaver.stats.collectAsState()
    val sub2State by app.sub2Gateway.state.collectAsState()
    val desktopState by app.desktopBridge.state.collectAsState()
    val externalApiState by app.externalApi.state.collectAsState()
    val softwareBuilderProfileId by app.settings.softwareBuilderProfileId.collectAsState()
    val softwareBuilderRoute = remember(softwareBuilderProfileId, customProfiles, ccSwitchState) {
        app.workbenchRuntime.resolveActiveBuilderRoute()
    }
    val githubState by app.githubHub.state.collectAsState()
    val compiledSkills by app.knowledgeCompiler.skills.collectAsState()
    val assistAction by app.defaultAssistant.preferredAction.collectAsState()
    val isDefaultAssistant = remember(permissionRefreshTick) { app.defaultAssistant.isSystemDefaultAssistant() }
    val activeCustomProfile = remember(activeProfileId, customProfiles) {
        customProfiles.firstOrNull { it.id == activeProfileId }
    }
    val enabledRoutineCount = remember(routines) { routines.count { it.enabled } }
    val enabledSkillCount = remember(compiledSkills) { compiledSkills.count { it.enabled } }

    val permSummary = remember(permissionRefreshTick, bgConnected) {
        val audit = SolPermissionBootstrap.audit(app)
        val a11yOk = audit.specialItems.firstOrNull { it.id == "a11y" }?.granted == true
        when {
            bgConnected && a11yOk -> "无线调试与无障碍已就绪 · 支持后台独立虚拟屏与输入法隔离"
            a11yOk -> "无障碍操控已开启 · 配对无线调试即可解锁后台独立虚拟屏"
            else -> "统一管理麦克风、无障碍操控、通知读取与无线调试配对"
        }
    }
    val permReadyBadge = remember(permissionRefreshTick, bgConnected) {
        val audit = SolPermissionBootstrap.audit(app)
        val a11yOk = audit.specialItems.firstOrNull { it.id == "a11y" }?.granted == true
        when {
            bgConnected && a11yOk -> "满血就绪" to true
            a11yOk -> "基础就绪" to true
            else -> "待授权" to false
        }
    }

    val taskVoiceLabel = when (taskVoiceMode) {
        SolSettingsStore.TASK_VOICE_OFF -> "已关闭"
        SolSettingsStore.TASK_VOICE_ALWAYS -> "始终播报"
        else -> "仅耳机/车载蓝牙"
    }
    val zeroAnimRowSummary = when {
        zeroAnimTurbo && zeroAnimActive -> "任务执行中静默生效 (0x)"
        zeroAnimTurbo && bgConnected -> "仅任务期间静默启用"
        zeroAnimTurbo -> "已开启偏好（待连接无线调试）"
        else -> "已关闭"
    }

    var activeSheet by remember { mutableStateOf<String?>(null) }
    var activeSubHighlightId by remember { mutableStateOf<String?>(null) }
    var pendingSharePlugin by remember { mutableStateOf<ai.sol.next.core.plugins.SolPluginPlazaSpec.SolPluginManifest?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var highlightedRowId by remember { mutableStateOf<String?>(null) }
    val settingsScrollState = rememberScrollState()
    val rowScrollOffsets = remember { androidx.compose.runtime.mutableStateMapOf<String, Int>() }
    var scrollContainerTopY by remember { mutableIntStateOf(0) }
    val searchResults = remember(searchQuery) {
        ai.sol.next.core.settings.SolSettingsSearchIndex.search(searchQuery)
    }
    LaunchedEffect(highlightedRowId) {
        if (highlightedRowId != null) {
            kotlinx.coroutines.delay(2_400L)
            highlightedRowId = null
        }
    }
    LaunchedEffect(initialSheet) {
        if (initialSheet != null) {
            activeSheet = initialSheet
            onConsumeInitialSheet()
        }
    }
    var authorQrOpen by remember { mutableStateOf(false) }

    fun navigateToSearchEntry(entry: ai.sol.next.core.settings.SolSettingsSearchIndex.Entry) {
        searchQuery = ""
        highlightedRowId = entry.targetRowId
        val targetY = rowScrollOffsets[entry.targetRowId]
        if (targetY != null) {
            scope.launch {
                runCatching { settingsScrollState.animateScrollTo((targetY - 96).coerceAtLeast(0)) }
            }
        }
        when {
            entry.targetSheet != null -> {
                activeSubHighlightId = entry.targetSubHighlightId
                activeSheet = entry.targetSheet
            }
            entry.externalAction != null -> {
                when (entry.externalAction) {
                    "login" -> onOpenLogin()
                    "media_gen" -> onOpenMediaGenConfig()
                    "connectors" -> onOpenConnectorPlugins()
                    "desktop_cli" -> onOpenDesktopCli()
                    "github" -> onOpenGitHub()
                    "knowledge" -> onOpenKnowledgeVault()
                    "superhub" -> onOpenSuperHub()
                    "star_pet" -> onOpenStarPet()
                    "routines" -> onOpenRoutines()
                    "permissions" -> onOpenPermissionsHub()
                    "memory" -> onOpenMemory()
                    "reports" -> onOpenReportArchive()
                    "theme_studio" -> onOpenThemeStudio()
                    "car" -> onOpenCarDriving()
                    "bluetooth" -> onOpenBluetoothHeadset()
                    "battery" -> onOpenBatteryHealth()
                    "frontier" -> onOpenFrontierHub()
                }
            }
        }
    }

    val activeCcProfile = remember(ccSwitchState) {
        ccSwitchState.profiles.firstOrNull {
            it.id == ccSwitchState.activeChatProfileId &&
                (it.apiKey.isNotBlank() || ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(it.baseUrl))
        }
    }
    val isLegacyBuiltInSelected = activeProfileId == SolSettingsStore.BUILTIN_CHARITY_QUOTA ||
        activeProfileId == SolSettingsStore.BUILTIN_DEEPSEEK_FLASH ||
        activeProfileId == SolSettingsStore.BUILTIN_DEEPSEEK_PRO
    val hasByokOrLocal = !isLegacyBuiltInSelected && (
        activeCustomProfile != null ||
            customApiKey.isNotBlank() ||
            ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(customBaseUrl) ||
            activeProfileId == SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID
        )

    val activeModelName = remember(
        activeProfileId,
        isLegacyBuiltInSelected,
        customProfiles,
        customModelId,
        customApiKey,
        customBaseUrl,
        activeCcProfile,
    ) {
        val matched = customProfiles.firstOrNull { it.id == activeProfileId }
        val isLocal = ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(customBaseUrl)
        val hasDirect = !isLegacyBuiltInSelected && (customApiKey.isNotBlank() || isLocal)
        when {
            activeProfileId == SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID && activeCcProfile != null ->
                customModelId.ifBlank { activeCcProfile.chatModel.ifBlank { activeCcProfile.name } }
            matched != null && (customModelId.isBlank() || matched.modelId.equals(customModelId, ignoreCase = true)) ->
                matched.displayName
            hasDirect && customModelId.isNotBlank() -> customModelId
            hasDirect -> SolSettingsStore.defaultModelForBaseUrl(customBaseUrl)
            else -> "未配置"
        }
    }

    val themeLabel = when (themeMode) {
        "dark" -> "深色"
        "light" -> "浅色"
        else -> "跟随系统"
    }
    val langLabel = if (appLanguage.isBlank() || appLanguage == "auto") {
        "跟随系统"
    } else {
        ai.sol.next.i18n.SolLanguage.entries.firstOrNull { it.code.equals(appLanguage, ignoreCase = true) }?.nativeName
            ?: "跟随系统"
    }
    val directSavingsCount = tokenStats.zeroTokenHits + tokenStats.cacheHits
    val superHubBadge = when {
        directSavingsCount > 0L -> "省流直达 $directSavingsCount 次"
        tokenStats.estimatedTokensSaved > 0L -> "智能省流中"
        else -> "效率加速"
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .testTag("sol-orbit-settings"),
    ) {
        OrbitSubPageTopBar(palette = palette, title = "设置", onBack = onBack)

        // Global Cross-Page Settings Search Bar (Doubao / iFlytek / Gboard native IME friendly!)
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = palette.surface,
            border = BorderStroke(
                width = if (searchQuery.isNotBlank()) 1.25.dp else 0.75.dp,
                color = if (searchQuery.isNotBlank()) palette.blue.copy(alpha = 0.65f) else palette.border,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 6.dp)
                .testTag("orbit-settings-search-bar"),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("⌕", fontSize = 16.sp, color = palette.ink3, fontWeight = FontWeight.Bold)
                SolNativeImeEditText(
                    app = app,
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    onSubmit = { searchResults.firstOrNull()?.let(::navigateToSearchEntry) },
                    placeholder = ai.sol.next.i18n.solTr("搜索设置项（如：自动更新、Notion、Cloudflare、虚拟屏、GKD…）"),
                    textColor = palette.ink,
                    hintColor = palette.ink3,
                    singleLine = true,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                if (searchQuery.isNotBlank()) {
                    Text(
                        text = "✕",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.ink2,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(palette.surfaceHigh)
                            .clickable { searchQuery = "" }
                            .padding(horizontal = 7.dp, vertical = 3.dp),
                    )
                }
            }
        }

        // Instant Search Results Overlay (jumps directly to target row/sheet & highlights!)
        if (searchQuery.isNotBlank()) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 6.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (searchResults.isEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = palette.surface,
                        border = BorderStroke(0.75.dp, palette.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text("未找到与「$searchQuery」相关的设置项", style = SolType.BodyStrong.copy(fontSize = 14.5.sp), color = palette.ink)
                            Text("可尝试搜索：模型、Cloudflare、Notion、Sentry、GitHub、虚拟屏、语音、更新、语言、主题、GKD", style = SolType.Micro.copy(fontSize = 12.sp), color = palette.ink3)
                        }
                    }
                } else {
                    Text(
                        text = "找到 ${searchResults.size} 项匹配 · 点击直达并高亮",
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        color = palette.ink3,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                    searchResults.forEach { entry ->
                        Surface(
                            onClick = { navigateToSearchEntry(entry) },
                            shape = RoundedCornerShape(16.dp),
                            color = palette.surface,
                            border = BorderStroke(0.75.dp, palette.border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(
                                        text = entry.title,
                                        style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                        color = palette.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = entry.pageBreadcrumb,
                                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                        color = palette.blue,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = entry.subtitle,
                                        style = SolType.Micro.copy(fontSize = 12.sp),
                                        color = palette.ink3,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = "直达 ›",
                                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.blue,
                                )
                            }
                        }
                    }
                }
            }
        } else {
        Column(
            modifier = Modifier
                .weight(1f)
                .onGloballyPositioned { coords ->
                    scrollContainerTopY = coords.positionInRoot().y.toInt()
                }
                .verticalScroll(settingsScrollState)
                .padding(horizontal = 20.dp, vertical = 10.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // ── Zone 1: 账号与模型服务 ──────────────────────────────────────
            OrbitSettingsSectionHeader(palette = palette, title = "账号与模型服务")
            OrbitSettingsSectionCard(palette = palette) {
                SettingsRowAnchorHighlight(
                    rowId = "row_account",
                    highlightedRowId = highlightedRowId,
                    palette = palette,
                    onPositionedY = { y -> rowScrollOffsets["row_account"] = y + settingsScrollState.value - scrollContainerTopY },
                ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenLogin)
                        .padding(horizontal = 18.dp, vertical = 16.dp)
                        .testTag("orbit-settings-account"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    if (userAccount != null) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(palette.blueContainer),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = userAccount!!.avatarInitial.take(2),
                                style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.onBlueContainer,
                            )
                        }
                    } else {
                        SolOrbitLogoMark(size = 46.dp)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = userAccount?.displayName ?: "登录 / 注册 Sol Next",
                            style = SolType.Title.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = userAccount?.let { "${it.provider.label} · ${it.email.ifBlank { it.phoneMasked }}" }
                                ?: "支持手机验证码 · 邮箱密码 · 微信 / QQ / 飞书 / Google",
                            style = SolType.Micro.copy(fontSize = 12.5.sp),
                            color = palette.ink3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val accountModelBadge = when {
                            hasByokOrLocal -> "✓ 当前已启用模型：$activeModelName"
                            userAccount != null -> "✓ 已登录 · 可配置自有模型或本地模型"
                            else -> "登录后可同步账号，自由接入自有模型或本地模型"
                        }
                        val badgeActive = hasByokOrLocal || userAccount != null
                        Text(
                            text = accountModelBadge,
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                            color = if (badgeActive) palette.green else palette.onBlueContainer,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .background(if (badgeActive) palette.greenSoft else palette.blueContainer)
                                .padding(horizontal = 9.dp, vertical = 3.dp),
                        )
                    }
                    Sol3DFloatingPill(
                        onClick = onOpenLogin,
                        containerColor = if (userAccount != null) palette.surfaceHigh else palette.blue,
                        contentColor = if (userAccount != null) palette.ink else palette.onBlue,
                        isDark = palette.isDark,
                        extruded = userAccount == null,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = if (userAccount != null) "账号中心" else "登录",
                            style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight(
                    rowId = "row_model",
                    highlightedRowId = highlightedRowId,
                    palette = palette,
                    onPositionedY = { y -> rowScrollOffsets["row_model"] = y + settingsScrollState.value - scrollContainerTopY },
                ) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.LAYERS,
                    title = "模型与多路路由中心",
                    subtitle = when {
                        activeCustomProfile != null ->
                            "${activeCustomProfile.displayName} (${activeCustomProfile.modelId}) · 支持只换模型名与一键导入"
                        sub2State.provisioned ->
                            "$activeModelName · 多路聚合路由已就绪（${sub2State.quotaLabel.ifBlank { sub2State.activeModel }}）"
                        else ->
                            "$activeModelName · 多模型直连、Cloudflare Workers AI、自定义服务商与本地模型"
                    },
                    badgeText = when {
                        activeCustomProfile != null -> profileBadgeLabel(activeCustomProfile)
                        hasByokOrLocal -> "自定义模型"
                        sub2State.provisioned -> "路由就绪"
                        else -> "未配置"
                    },
                    badgePositive = activeCustomProfile != null ||
                        hasByokOrLocal ||
                        sub2State.provisioned,
                    onClick = { activeSheet = "model" },
                    tag = "orbit-settings-model-row",
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                val mcpServersState by app.mcpA2aStore.state.collectAsState()
                val connectedGuidedCount = remember(mcpServersState, customProfiles) {
                    mcpServersState.mcpServers.count { it.enabled } +
                        customProfiles.count { it.baseUrl.contains("api.cloudflare.com", true) || it.baseUrl.contains("api.groq.com", true) }
                }
                SettingsRowAnchorHighlight(
                    rowId = "row_guided_services",
                    highlightedRowId = highlightedRowId,
                    palette = palette,
                    onPositionedY = { y -> rowScrollOffsets["row_guided_services"] = y + settingsScrollState.value - scrollContainerTopY },
                ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            activeSubHighlightId = null
                            activeSheet = "guided_services"
                        }
                        .padding(horizontal = 18.dp, vertical = 14.dp)
                        .testTag("orbit-settings-guided-services-row"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            Text(
                                text = "内置服务接入与官方授权",
                                style = SolType.BodyStrong.copy(fontSize = 15.5.sp),
                                color = palette.ink,
                            )
                            Text(
                                text = if (connectedGuidedCount > 0) "已接入 $connectedGuidedCount 项" else "官方 OAuth",
                                style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                color = if (connectedGuidedCount > 0) palette.green else palette.onBlueContainer,
                                modifier = Modifier
                                    .clip(SolShapes.Pill)
                                    .background(if (connectedGuidedCount > 0) palette.greenSoft else palette.blueContainer)
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                        Text(
                            text = "Notion · Sentry · GitHub · Cloudflare Workers AI · Linear · Figma · Supabase 等一键引导接入",
                            style = SolType.Micro.copy(fontSize = 12.sp),
                            color = palette.ink3,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            listOf("notion", "sentry", "github", "cloudflare", "linear", "figma").forEach { brand ->
                                SolServiceBrandBadge(brandId = brand, size = 24.dp, isDark = palette.isDark)
                            }
                        }
                    }
                    Text("›", fontSize = 18.sp, color = palette.ink3)
                }
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                val ccState by app.ccSwitch.state.collectAsState()
                val imgProf = remember(ccState) { app.ccSwitch.activeImageProfile() }
                val vidProf = remember(ccState) { app.ccSwitch.activeVideoProfile() }
                val mediaConfigured = (imgProf?.apiKey?.isNotBlank() == true) || (vidProf?.apiKey?.isNotBlank() == true)
                SettingsRowAnchorHighlight(
                    rowId = "row_media_gen",
                    highlightedRowId = highlightedRowId,
                    palette = palette,
                    onPositionedY = { y -> rowScrollOffsets["row_media_gen"] = y + settingsScrollState.value - scrollContainerTopY },
                ) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.PHOTO,
                    title = "生图与生视频模型配置",
                    subtitle = if (mediaConfigured) {
                        "生图：${imgProf?.imageModel?.ifBlank { "gpt-image-1" } ?: "未配"} · 生视频：${vidProf?.videoModel?.ifBlank { "sora-2" } ?: "未配"}（对话直显 + 一键发小红书/抖音）"
                    } else {
                        "配置 GPT-Image / Flux / Gemini / 万相 / Sora 2 / Veo / 可灵，支持对话直显与发小红书/抖音"
                    },
                    badgeText = if (mediaConfigured) "已就绪" else "去配置",
                    badgePositive = mediaConfigured,
                    onClick = onOpenMediaGenConfig,
                    tag = "orbit-settings-media-gen-row",
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight(
                    rowId = "row_connectors",
                    highlightedRowId = highlightedRowId,
                    palette = palette,
                    onPositionedY = { y -> rowScrollOffsets["row_connectors"] = y + settingsScrollState.value - scrollContainerTopY },
                ) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.TOOLS,
                    title = "扩展连接与工具",
                    subtitle = "管理微信 / 飞书 / Telegram / WhatsApp 推送与自研工作台扩展",
                    onClick = onOpenConnectorPlugins,
                )
                }
            }

            // ── Zone 2: 开发者与效率扩展 ────────────────────────────────────
            OrbitSettingsSectionHeader(palette = palette, title = "开发者与效率扩展")
            OrbitSettingsSectionCard(palette = palette) {
                SettingsRowAnchorHighlight("row_external_api", highlightedRowId, palette, { y -> rowScrollOffsets["row_external_api"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.TOOLS,
                    title = "外部软件调用接口",
                    subtitle = if (externalApiState.running) {
                        "运行中 · 本机 ${externalApiState.localUrl}${externalApiState.lanUrls.firstOrNull()?.let { " · 电脑 $it" }.orEmpty()}"
                    } else {
                        "一键开启 HTTP / OpenAI / 广播接口，让手机脚本、gsh / Go、微信语音与电脑软件直接指挥 Sol"
                    },
                    badgeText = if (externalApiState.running) "运行中 :${externalApiState.port}" else "1 键开启",
                    badgePositive = externalApiState.running,
                    onClick = { activeSheet = "external_api" },
                    tag = "orbit-settings-external-api-row",
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_software_builder", highlightedRowId, palette, { y -> rowScrollOffsets["row_software_builder"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.BRAIN,
                    title = "做软件专用模型与工作台",
                    subtitle = when {
                        softwareBuilderRoute == null ->
                            "未配置可用模型 · 在普通对话开发软件与调用多模态生图/生视频前请先添加模型"
                        softwareBuilderRoute.autoStrongestFallback ->
                            "未指定，已自动锁定最强模型「${softwareBuilderRoute.label}」（最高推理深度）· 直连生图/生视频"
                        else ->
                            "已指定「${softwareBuilderRoute.label}」· 推理深度 ${softwareBuilderRoute.effort.uppercase()} · 直连生图/生视频"
                    },
                    badgeText = when {
                        softwareBuilderRoute == null -> "去配置"
                        softwareBuilderRoute.autoStrongestFallback -> "自动最强 ✓"
                        else -> "已指定 ✓"
                    },
                    badgePositive = softwareBuilderRoute != null,
                    onClick = { activeSheet = "software_builder" },
                    tag = "orbit-settings-software-builder-row",
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_desktop_cli", highlightedRowId, palette, { y -> rowScrollOffsets["row_desktop_cli"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.VIRTUAL_PHONE,
                    title = "电脑远程编程中枢",
                    subtitle = when {
                        desktopState.activeMachine != null && desktopState.online ->
                            "已连接「${desktopState.activeMachine!!.machineName}」· ${desktopState.transportLabel} · 手机随时指挥电脑写代码"
                        desktopState.activeMachine != null ->
                            "已配对「${desktopState.activeMachine!!.machineName}」（共 ${desktopState.pairedMachines.size} 台）· 点击进入远程终端"
                        else ->
                            "端到端加密连接你的电脑，手机随时远程指挥代码与开发终端"
                    },
                    badgeText = when {
                        desktopState.activeMachine != null && desktopState.online -> "在线 ✓"
                        desktopState.activeMachine != null -> "已配对"
                        else -> "去配对"
                    },
                    badgePositive = desktopState.activeMachine != null && desktopState.online,
                    onClick = onOpenDesktopCli,
                    tag = "orbit-settings-desktop-cli-row",
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_github", highlightedRowId, palette, { y -> rowScrollOffsets["row_github"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.GRID_LIBRARY,
                    title = "GitHub 仓库协作",
                    subtitle = if (githubState.connected && githubState.username.isNotBlank()) {
                        "已关联 @${githubState.username} · 随时浏览仓库、Issues / PR 并转交电脑修复"
                    } else {
                        "关联 GitHub 账号，查仓库进度、提 Issue 并联动远程编程"
                    },
                    badgeText = if (githubState.connected && githubState.username.isNotBlank()) "@${githubState.username}" else "未关联",
                    badgePositive = githubState.connected && githubState.username.isNotBlank(),
                    onClick = onOpenGitHub,
                    tag = "orbit-settings-github-row",
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_knowledge", highlightedRowId, palette, { y -> rowScrollOffsets["row_knowledge"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.BRAIN,
                    title = "个人知识库与技能",
                    subtitle = if (compiledSkills.isNotEmpty()) {
                        "已提炼 ${compiledSkills.size} 项个人技能（${enabledSkillCount} 项生效）· 命中才触发，不拖慢对话"
                    } else {
                        "录入工作规范、常用模板与经验，自动提炼为轻量技能按需激活"
                    },
                    badgeText = if (compiledSkills.isNotEmpty()) "${compiledSkills.size} 项技能" else "按需激活",
                    badgePositive = compiledSkills.isNotEmpty(),
                    onClick = onOpenKnowledgeVault,
                    tag = "orbit-settings-knowledge-row",
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_superhub", highlightedRowId, palette, { y -> rowScrollOffsets["row_superhub"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.GEM,
                    title = "Sol 效率工坊",
                    subtitle = "12 项一键行动场景 · 离线灵感闪念盒 · 长期目标追踪 · 智能剪贴板",
                    badgeText = superHubBadge,
                    badgePositive = true,
                    onClick = onOpenSuperHub,
                    tag = "orbit-settings-superhub-row",
                )
                }
            }

            // ── Zone 2B: 开源插件生态与全球广场 ─────────────────────────────
            val socialState by app.socialPlaza.state.collectAsState()
            val installedPlazaCount = app.universalPlugins.persisted.collectAsState().value.plazaManifests.size
            val proxyLiveState by app.privacyTools.proxyState.collectAsState()
            OrbitSettingsSectionHeader(palette = palette, title = "开源插件生态与全球广场")
            OrbitSettingsSectionCard(palette = palette) {
                SettingsRowAnchorHighlight("row_plugin_plaza", highlightedRowId, palette, { y -> rowScrollOffsets["row_plugin_plaza"] = y + settingsScrollState.value - scrollContainerTopY }) {
                    OrbitSettingsRow(
                        palette = palette,
                        icon = OrbitIconKind.GRID_LIBRARY,
                        title = "开源插件广场",
                        subtitle = "浏览并一键安装社区开源插件、MCP 工具与工作流，支持开发者直接提交 sol-plugin.json 上线",
                        badgeText = if (installedPlazaCount > 0) "已装 $installedPlazaCount 个" else "开放生态",
                        badgePositive = installedPlazaCount > 0,
                        onClick = { activeSheet = "plugin_plaza" },
                        tag = "orbit-settings-plugin-plaza-row",
                    )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_social_square", highlightedRowId, palette, { y -> rowScrollOffsets["row_social_square"] = y + settingsScrollState.value - scrollContainerTopY }) {
                    OrbitSettingsRow(
                        palette = palette,
                        icon = OrbitIconKind.GEM,
                        title = "Sol 全球广场 & 碰一碰交友",
                        subtitle = "全球用户动态、插件安利、回复点赞关注 + 两台手机 NFC/蓝牙/二维码碰一碰交友",
                        badgeText = if (socialState.friends.isNotEmpty()) "${socialState.friends.size} 位好友" else "碰一碰",
                        badgePositive = true,
                        onClick = {
                            pendingSharePlugin = null
                            activeSheet = "social_square"
                        },
                        tag = "orbit-settings-social-square-row",
                    )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_power_toolbox", highlightedRowId, palette, { y -> rowScrollOffsets["row_power_toolbox"] = y + settingsScrollState.value - scrollContainerTopY }) {
                    OrbitSettingsRow(
                        palette = palette,
                        icon = OrbitIconKind.CHECK,
                        title = "AI 迁移 · Token 检测 · 隐私卫士",
                        subtitle = "主流 AI 历史记录一键迁移 · 本机代理实测真实 Token 消耗 · 全机 App 隐私与 30+ 追踪器监测拦截",
                        badgeText = if (proxyLiveState.running) "代理审计中" else "3 合 1 工具箱",
                        badgePositive = proxyLiveState.running,
                        onClick = {
                            activeSubHighlightId = null
                            activeSheet = "power_toolbox"
                        },
                        tag = "orbit-settings-power-toolbox-row",
                    )
                }
            }

            // ── Zone 3: 语音识别与实时语音 ──────────────────────────────────
            OrbitSettingsSectionHeader(palette = palette, title = "语音识别与实时语音")
            SettingsRowAnchorHighlight("row_voice_timbre", highlightedRowId, palette, { y -> rowScrollOffsets["row_voice_timbre"] = y + settingsScrollState.value - scrollContainerTopY }) {
            OrbitNeuralVoiceTimbreCard(
                palette = palette,
                selectedSid = neuralVoiceSid,
                previewingSid = previewingSid,
                voiceSpeaking = voiceSpeaking,
                onSelectSid = { sid ->
                    app.settings.setNeuralVoiceSid(sid)
                    app.voiceSpeaker.previewVoice(sid)
                },
                onTogglePreview = {
                    if (previewingSid != null && voiceSpeaking) {
                        app.voiceSpeaker.stop()
                    } else {
                        app.voiceSpeaker.previewVoice(neuralVoiceSid)
                    }
                },
            )
            }
            OrbitSettingsSectionCard(palette = palette) {
                val svSummary = when (senseVoiceStatus) {
                    is SenseVoiceModelStatus.READY -> "端侧离线语音识别已就绪"
                    is SenseVoiceModelStatus.DOWNLOADING -> "端侧模型下载中"
                    is SenseVoiceModelStatus.VERIFYING -> "端侧模型校验中"
                    else -> "端侧离线语音模型待下载"
                }
                val cloudAsrSummary = if (rtVoiceCfg.hasCloudAsrConfigured) {
                    "云端 ${rtVoiceCfg.asrProvider.labelZh}"
                } else {
                    "系统识别自动兜底"
                }
                val ttsSummary = if (rtVoiceCfg.cloudTtsEnabled) "云端 BYOK TTS" else "手机内置自然 TTS"
                SettingsRowAnchorHighlight("row_realtime_voice", highlightedRowId, palette, { y -> rowScrollOffsets["row_realtime_voice"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.MIC,
                    title = "语音识别与实时语音工坊",
                    subtitle = "$svSummary · $cloudAsrSummary · $ttsSummary",
                    badgeText = when {
                        senseVoiceStatus is SenseVoiceModelStatus.READY -> "端侧就绪"
                        senseVoiceStatus is SenseVoiceModelStatus.DOWNLOADING -> "下载中"
                        rtVoiceCfg.hasCloudAsrConfigured -> "云端已配"
                        else -> "端侧语音 Pro"
                    },
                    badgePositive = senseVoiceStatus is SenseVoiceModelStatus.READY || rtVoiceCfg.hasCloudAsrConfigured,
                    onClick = { activeSheet = "realtime_voice" },
                    tag = "orbit-settings-voice-studio-row",
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_voice_call", highlightedRowId, palette, { y -> rowScrollOffsets["row_voice_call"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.PHONE_CALL,
                    title = "任务播报与 AI 智能电话",
                    subtitle = "任务播报：$taskVoiceLabel · 边思考边自然发声，随时打断与 AI 代接电话",
                    badgeText = if (callState.config.enabled && callState.config.autoAnswer) "代接开启" else "流畅播报",
                    badgePositive = true,
                    onClick = { activeSheet = "voice" },
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_notify_readout", highlightedRowId, palette, { y -> rowScrollOffsets["row_notify_readout"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.SPEAKER,
                    title = "通知语音朗读",
                    subtitle = if (notifyReadout) "已开启 · 摇晃手机 / 挥手 / 音量键秒停，自动隐藏验证码" else "开车、运动或忙碌时自动语音朗读重要消息通知",
                    trailing = {
                        Switch(
                            checked = notifyReadout,
                            onCheckedChange = { enabled ->
                                app.settings.setNotificationVoiceReadout(enabled)
                                if (enabled) {
                                    if (!app.notificationReader.isNotificationAccessEnabled()) {
                                        app.notificationReader.openNotificationAccessSettings()
                                    } else {
                                        app.notificationReader.speakTestSample()
                                    }
                                } else {
                                    app.notificationReader.stop()
                                }
                            },
                        )
                    },
                    onClick = { activeSheet = "notifications" },
                    tag = "orbit-settings-notify-readout",
                )
                }
            }

            // ── Zone 4: 3D 活体伴生伙伴与默认助手 ──────────────────────────────
            OrbitSettingsSectionHeader(palette = palette, title = "3D 活体伴生伙伴与默认助手")
            OrbitSettingsSectionCard(palette = palette) {
                val liveMoodLabel = starPetState.todayMoodLabel.ifBlank { starPetState.mood.labelZh }
                SettingsRowAnchorHighlight("row_star_pet", highlightedRowId, palette, { y -> rowScrollOffsets["row_star_pet"] = y + settingsScrollState.value - scrollContainerTopY }) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenStarPet() }
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    ai.sol.next.pet.SolStarPetAvatar(
                        state = starPetState,
                        size = 46.dp,
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = "3D 活体伙伴「${starPetState.name}」",
                            style = SolType.BodyStrong.copy(fontSize = 15.5.sp),
                            color = palette.ink,
                        )
                        Text(
                            text = "${starPetState.skin.labelZh} · $liveMoodLabel · 今日专注 ${starPetState.focusMinutesToday} 分钟",
                            style = SolType.Micro.copy(fontSize = 12.5.sp),
                            color = palette.ink3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = "互动与装扮 ›",
                        style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.blue,
                    )
                }
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                val gkdState by app.gkdAdSkip.state.collectAsState()
                SettingsRowAnchorHighlight("row_gkd_adskip", highlightedRowId, palette, { y -> rowScrollOffsets["row_gkd_adskip"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.FILTER,
                    title = "GKD 智能跳过广告",
                    subtitle = if (gkdState.enabled) {
                        "已开启 · 今日跳过 ${gkdState.todaySkipCount} 次 / 累计 ${gkdState.totalSkipCount} 次 · 支持导入 GKD 订阅"
                    } else {
                        "毫秒级自动跳过主流 App 开屏广告与青少年弹窗，零输入法干扰"
                    },
                    trailing = {
                        Switch(
                            checked = gkdState.enabled,
                            onCheckedChange = { app.gkdAdSkip.setEnabled(it) },
                        )
                    },
                    onClick = { activeSheet = "gkd_adskip" },
                    tag = "orbit-settings-gkd-adskip-row",
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_floating_pet", highlightedRowId, palette, { y -> rowScrollOffsets["row_floating_pet"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.POP_OUT,
                    title = "全局 3D 宠物悬浮窗（可随时关闭）",
                    subtitle = "跨应用悬浮伴生宠物，关闭后立即收起且零后台占用",
                    trailing = {
                        Switch(
                            checked = starPetState.floatingPetEnabled,
                            onCheckedChange = { app.starPet.setFloatingPetEnabled(it) },
                        )
                    },
                    onClick = { app.starPet.setFloatingPetEnabled(!starPetState.floatingPetEnabled) },
                    tag = "orbit-settings-floating-pet-toggle",
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_default_assistant", highlightedRowId, palette, { y -> rowScrollOffsets["row_default_assistant"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.GEM,
                    title = "系统默认数字助手设置",
                    subtitle = "唤起动作：${assistAction.labelZh} · 支持长按电源键 / 屏幕底角上滑全局秒唤",
                    badgeText = if (isDefaultAssistant) "已设为默认 ✓" else "自选设置",
                    badgePositive = isDefaultAssistant,
                    onClick = { activeSheet = "default_assistant" },
                )
                }
            }

            // ── Zone 5: 自动化、记忆隐私与通用设置 ──────────────────────────
            OrbitSettingsSectionHeader(palette = palette, title = "自动化、记忆隐私与通用设置")
            OrbitSettingsSectionCard(palette = palette) {
                SettingsRowAnchorHighlight("row_execution", highlightedRowId, palette, { y -> rowScrollOffsets["row_execution"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.VIRTUAL_PHONE,
                    title = "虚拟屏与执行加速",
                    subtitle = "后台虚拟屏：${if (bgVDisplay) "已开启（主屏输入法零抢占）" else "已关闭"} · 任务静默零动画：$zeroAnimRowSummary",
                    badgeText = if (bgVDisplay) "输入法隔离" else "关闭",
                    badgePositive = bgVDisplay,
                    onClick = { activeSheet = "execution" },
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_routines", highlightedRowId, palette, { y -> rowScrollOffsets["row_routines"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.CLOCK,
                    title = "定时自动化与长期 Goal 模式",
                    subtitle = if (enabledRoutineCount > 0) {
                        "已启用 $enabledRoutineCount 条自动化例程 · 到点静默执行并汇总推送"
                    } else {
                        "设置每日早报、定时打卡、价格监控与跨天长期目标执行"
                    },
                    badgeText = if (enabledRoutineCount > 0) "${enabledRoutineCount} 条启用" else null,
                    badgePositive = enabledRoutineCount > 0,
                    onClick = onOpenRoutines,
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_permissions", highlightedRowId, palette, { y -> rowScrollOffsets["row_permissions"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.HISTORY,
                    title = "系统权限与无线调试",
                    subtitle = permSummary,
                    badgeText = permReadyBadge.first,
                    badgePositive = permReadyBadge.second,
                    onClick = onOpenPermissionsHub,
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_memory", highlightedRowId, palette, { y -> rowScrollOffsets["row_memory"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.BRAIN,
                    title = "个人记忆与知识图谱",
                    subtitle = "查看、编辑或清空 Sol Next 记住的个人习惯与长期偏好",
                    onClick = onOpenMemory,
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_privacy", highlightedRowId, palette, { y -> rowScrollOffsets["row_privacy"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.CHECK,
                    title = "隐私防火墙与支付护盾",
                    subtitle = "本机加密保护 · 敏感信息外发自动脱敏，支付操作由你二次确认",
                    badgeText = "端侧加密",
                    badgePositive = true,
                    onClick = { activeSheet = "privacy" },
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_reports", highlightedRowId, palette, { y -> rowScrollOffsets["row_reports"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.GRID_LIBRARY,
                    title = "对话与任务报告归档",
                    subtitle = if (archivedReports.isNotEmpty()) {
                        "已永久归档 ${archivedReports.size} 份任务报告 · 支持 Markdown / HTML 导出"
                    } else {
                        "集中管理历史研究报告、长文汇总与多格式导出分享"
                    },
                    badgeText = if (archivedReports.isNotEmpty()) "${archivedReports.size} 份" else null,
                    onClick = onOpenReportArchive,
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_theme_studio", highlightedRowId, palette, { y -> rowScrollOffsets["row_theme_studio"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.GEM,
                    title = "美学与光学主题工坊",
                    subtitle = "12 套 Sol 原创 OKLCH 光学主题 × 4 种质感 · APCA 对比度校准与护眼色温",
                    badgeText = ai.sol.next.ui.theme.SolThemePreset.fromId(app.settings.uiThemePreset.collectAsState().value).displayNameZh,
                    badgePositive = true,
                    onClick = onOpenThemeStudio,
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_car", highlightedRowId, palette, { y -> rowScrollOffsets["row_car"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.MIC,
                    title = "多协议车机投屏与驾驶舱",
                    subtitle = "支持 Android Auto · 无线局域网车机 · 有线双 Type-C 副屏 · 多协议互联",
                    badgeText = "车机",
                    badgePositive = true,
                    onClick = onOpenCarDriving,
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_bluetooth", highlightedRowId, palette, { y -> rowScrollOffsets["row_bluetooth"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.SPEAKER,
                    title = "蓝牙耳机中心（Hi-Res 编码与调音）",
                    subtitle = "LDAC / LHDC / aptX 真编码监测 · 续航预测 · 硬件均衡器 · 寻物",
                    badgeText = "Hi-Res",
                    badgePositive = true,
                    onClick = onOpenBluetoothHeadset,
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight("row_battery", highlightedRowId, palette, { y -> rowScrollOffsets["row_battery"] = y + settingsScrollState.value - scrollContainerTopY }) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.BRAIN,
                    title = "电池健康与充放电诊断",
                    subtitle = "卡尔曼滤波等效内阻 · 实时功率温度曲线 · 焦耳热损耗 · 延寿充电提醒",
                    badgeText = "电池",
                    badgePositive = true,
                    onClick = onOpenBatteryHealth,
                )
                }
                HorizontalDivider(thickness = 0.5.dp, color = palette.hairline, modifier = Modifier.padding(horizontal = 18.dp))
                SettingsRowAnchorHighlight(
                    rowId = "row_appearance",
                    highlightedRowId = highlightedRowId,
                    palette = palette,
                    onPositionedY = { y -> rowScrollOffsets["row_appearance"] = y + settingsScrollState.value - scrollContainerTopY },
                ) {
                OrbitSettingsRow(
                    palette = palette,
                    icon = OrbitIconKind.SETTINGS,
                    title = "外观、多语言与关于",
                    subtitle = "主题：$themeLabel · 语言：$langLabel · 当前版本 v${BuildConfig.VERSION_NAME}",
                    badgeText = when {
                        otaState.hasAvailableUpdate && otaState.info != null -> "新版本 v${otaState.info!!.latestVersion}"
                        otaState.checking -> "检查更新中"
                        else -> null
                    },
                    badgePositive = otaState.hasAvailableUpdate,
                    onClick = {
                        activeSubHighlightId = null
                        activeSheet = "appearance"
                    },
                    tag = "orbit-settings-ota-row",
                )
                }
            }
        }
        }
    }

    // Native Material 3 ModalBottomSheets for every settings category
    when (activeSheet) {
        "plugin_plaza" -> SolPluginPlazaSheet(
            palette = palette,
            app = app,
            onDismiss = { activeSheet = null },
            onRunPluginPrompt = { prompt ->
                activeSheet = null
                onBack()
                app.session.submitIntent(prompt)
            },
            onSharePluginToSquare = { plugin ->
                pendingSharePlugin = plugin
                activeSheet = "social_square"
            },
        )
        "social_square" -> SolGlobalSocialSquareSheet(
            palette = palette,
            app = app,
            onDismiss = {
                activeSheet = null
                pendingSharePlugin = null
            },
            initialPreAttachedPlugin = pendingSharePlugin,
            onOpenPluginPlaza = {
                pendingSharePlugin = null
                activeSheet = "plugin_plaza"
            },
        )
        "power_toolbox" -> SolPowerToolboxSheet(
            palette = palette,
            app = app,
            initialSubTabId = activeSubHighlightId,
            onDismiss = {
                activeSheet = null
                activeSubHighlightId = null
            },
        )
        "guided_services" -> SolGuidedServicesSheet(
            palette = palette,
            app = app,
            onDismiss = {
                activeSheet = null
                activeSubHighlightId = null
            },
            onOpenGitHubHub = {
                activeSheet = null
                activeSubHighlightId = null
                onOpenGitHub()
            },
            initialHighlightServiceId = activeSubHighlightId,
        )
        "external_api" -> ai.sol.next.bridge.SolExternalApiSheet(
            app = app,
            isDark = palette.isDark,
            onDismiss = { activeSheet = null },
        )
        "software_builder" -> ai.sol.next.bridge.SolSoftwareBuilderSheet(
            app = app,
            isDark = palette.isDark,
            onDismiss = { activeSheet = null },
            onOpenMediaGenConfig = onOpenMediaGenConfig,
            onRequestAddCustomModel = onRequestAddCustomModel,
        )
        "gkd_adskip" -> OrbitGkdAdSkipSheet(
            palette = palette,
            app = app,
            onDismiss = { activeSheet = null },
        )
        "trial_credit" -> OrbitTrialCreditSheet(
            palette = palette,
            app = app,
            onDismiss = { activeSheet = null },
            onOpenByokModels = { activeSheet = "model" },
        )
        "model" -> OrbitSettingsModelSheet(
            palette = palette,
            app = app,
            onDismiss = {
                activeSheet = null
                activeSubHighlightId = null
            },
            onRequestAddCustomModel = {
                activeSheet = null
                onRequestAddCustomModel()
            },
            onEditCustomProfile = { profile ->
                activeSheet = null
                onEditCustomProfile(profile)
            },
            onOpenTrialCredit = { activeSheet = "trial_credit" },
            onOpenConnectors = { activeSheet = null; onOpenConnectorPlugins() },
            onOpenFrontier = { activeSheet = null; onOpenFrontierHub() },
            highlightItemId = activeSubHighlightId,
        )
        "realtime_voice" -> OrbitSettingsRealtimeVoiceSheet(
            palette = palette,
            app = app,
            onDismiss = { activeSheet = null },
        )
        "default_assistant" -> OrbitSettingsDefaultAssistantSheet(
            palette = palette,
            app = app,
            isDefaultAssistant = isDefaultAssistant,
            onDismiss = { activeSheet = null },
        )
        "voice" -> OrbitSettingsVoiceSheet(
            palette = palette,
            app = app,
            onDismiss = { activeSheet = null },
            onOpenCallCenter = { activeSheet = null; onOpenCallCenter() },
        )
        "notifications" -> OrbitSettingsNotifyReadoutSheet(
            palette = palette,
            app = app,
            permissionRefreshTick = permissionRefreshTick,
            onDismiss = { activeSheet = null },
            onOpenPermissionsHub = { activeSheet = null; onOpenPermissionsHub() },
        )
        "execution" -> OrbitSettingsExecutionSheet(
            palette = palette,
            app = app,
            onDismiss = { activeSheet = null },
            onOpenRoutines = { activeSheet = null; onOpenRoutines() },
            onOpenPermissionsHub = { activeSheet = null; onOpenPermissionsHub() },
        )
        "privacy" -> OrbitSettingsPrivacySheet(
            palette = palette,
            app = app,
            onDismiss = { activeSheet = null },
            onOpenMemory = { activeSheet = null; onOpenMemory() },
        )
        "appearance" -> OrbitSettingsAppearanceSheet(
            palette = palette,
            app = app,
            onDismiss = {
                activeSheet = null
                activeSubHighlightId = null
            },
            onOpenThemeStudio = { activeSheet = null; onOpenThemeStudio() },
            onOpenAbout = { activeSheet = "about" },
            highlightItemId = activeSubHighlightId,
        )
        "about" -> AlertDialog(
            onDismissRequest = { activeSheet = null },
            containerColor = palette.sheetBg,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SolOrbitLogoMark(size = 28.dp)
                    Text("关于 Sol Next v${BuildConfig.VERSION_NAME}", fontSize = 18.sp, fontWeight = FontWeight.Medium, color = palette.ink)
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "• 全自研 Sol Next 光学美学与 36 国语言（12 套 OKLCH 原创主题 × APCA 护眼校准）\n" +
                            "• Rust 64-bit Hi-Res 音频引擎 · 纯原生矢量离线地图 · DAG 拓扑办公套件 · 零依赖二维码\n" +
                            "• Muse 级自主灵宠「灵狐 · 朔」· 无上限多智能体并发 · 端到端加密远程电脑终端\n" +
                            "• 顶配云端 BYOK 语音识别（系统识别兜底）+ 手机内置自然播报 + 自研声学 VAD 随时打断\n" +
                            "• 创作者：重阳 (Chongyang) · 邮箱 chongyangzhang92@gmail.com\n" +
                            "• GitHub：github.com/chongyangzhang92-hub · 微信 / 小红书 871348474",
                        style = SolType.Body.copy(fontSize = 13.sp, lineHeight = 19.5.sp),
                        color = palette.ink2,
                    )
                    TextButton(onClick = { activeSheet = null; authorQrOpen = true }) {
                        Text("全球联系作者（Email · GitHub · 微信/小红书）›", color = palette.blue)
                    }
                }
            },
            dismissButton = { TextButton(onClick = { activeSheet = null }) { Text("关闭") } },
            confirmButton = {
                TextButton(
                    enabled = !otaState.checking || otaState.hasAvailableUpdate,
                    onClick = {
                        activeSheet = null
                        if (otaState.hasAvailableUpdate) {
                            app.otaManager.reopenUpdatePopup()
                        } else {
                            scope.launch(Dispatchers.IO) { app.otaManager.checkForUpdates(manual = true) }
                        }
                    },
                ) {
                    Text(if (otaState.hasAvailableUpdate && otaState.info != null) "立即更新 v${otaState.info!!.latestVersion}" else "检查更新")
                }
            },
        )
    }

    if (authorQrOpen) {
        SolAuthorContactDialog(
            isDark = palette.isDark,
            onDismiss = { authorQrOpen = false },
        )
    }
}

@Composable
private fun SettingsRowAnchorHighlight(
    rowId: String,
    highlightedRowId: String?,
    palette: OrbitPalette,
    onPositionedY: (Int) -> Unit,
    content: @Composable () -> Unit,
) {
    val active = highlightedRowId == rowId
    val bg by animateColorAsState(
        targetValue = if (active) palette.blueContainer.copy(alpha = 0.55f) else Color.Transparent,
        animationSpec = tween(320),
        label = "settingsRowHighlightBg",
    )
    val stroke by animateColorAsState(
        targetValue = if (active) palette.blue else Color.Transparent,
        animationSpec = tween(320),
        label = "settingsRowHighlightBorder",
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned { coords -> onPositionedY(coords.positionInRoot().y.toInt()) }
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .border(if (active) 1.5.dp else 0.dp, stroke, RoundedCornerShape(14.dp)),
    ) {
        content()
    }
}

@Composable
private fun OrbitSettingsSectionHeader(
    palette: OrbitPalette,
    title: String,
) {
    Text(
        text = ai.sol.next.i18n.solTr(title),
        style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.2.sp),
        color = palette.ink3,
        modifier = Modifier.padding(start = 8.dp, top = 4.dp),
    )
}

@Composable
private fun OrbitSettingsSectionCard(
    palette: OrbitPalette,
    content: @Composable () -> Unit,
) {
    OrbitSettingsCard(palette = palette) {
        content()
    }
}

/**
 * Natural Voice Timbre Selector with 1-tap instant audition (`app.voiceSpeaker.previewVoice(sid)`).
 */
@Composable
private fun OrbitNeuralVoiceTimbreCard(
    palette: OrbitPalette,
    selectedSid: Int,
    previewingSid: Int?,
    voiceSpeaking: Boolean,
    onSelectSid: (Int) -> Unit,
    onTogglePreview: () -> Unit,
) {
    val isPreviewPlaying = previewingSid != null && voiceSpeaking
    Sol3DSpatialCard(
        shape = RoundedCornerShape(22.dp),
        containerColor = palette.surface,
        borderColor = palette.border,
        isDark = palette.isDark,
        accentTint = if (isPreviewPlaying) palette.green else palette.blue,
        elevation = if (palette.isDark) 5.dp else 8.dp,
        contentPadding = PaddingValues(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("orbit-settings-voice-timbre-card"),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Sol3DSculptedIconBadge(
                        size = 36.dp,
                        tint = if (isPreviewPlaying) palette.green else palette.blue,
                        isDark = palette.isDark,
                        cornerRadius = 11.dp,
                    ) {
                        OrbitIcon(OrbitIconKind.SPEAKER, if (isPreviewPlaying) palette.green else palette.blue, 18.dp)
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = "自然语音音色",
                            style = SolType.BodyStrong.copy(fontSize = 15.5.sp),
                            color = palette.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "系统内置 · 0 体积",
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.onBlueContainer,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .background(palette.blueContainer)
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }
                Sol3DFloatingPill(
                    onClick = onTogglePreview,
                    containerColor = if (isPreviewPlaying) palette.greenSoft else palette.blueContainer,
                    contentColor = if (isPreviewPlaying) palette.green else palette.onBlueContainer,
                    isDark = palette.isDark,
                    extruded = isPreviewPlaying,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 7.dp),
                    modifier = Modifier.testTag("orbit-voice-preview-btn"),
                ) {
                    OrbitIcon(
                        kind = if (isPreviewPlaying) OrbitIconKind.STOP else OrbitIconKind.SPEAKER,
                        tint = if (isPreviewPlaying) palette.green else palette.onBlueContainer,
                        size = 14.dp,
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = if (isPreviewPlaying) "播报中" else "试听",
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            Text(
                text = "默认启用手机内置自然 TTS（零延迟）· 实时对话、任务播报、通知朗读与 AI 电话全局同步生效",
                style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                color = palette.ink3,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SolSettingsStore.NEURAL_VOICE_OPTIONS.forEach { (sid, label) ->
                    val selected = selectedSid == sid
                    Surface(
                        onClick = { onSelectSid(sid) },
                        shape = SolShapes.Pill,
                        color = if (selected) palette.blue else palette.surfaceHigh.copy(alpha = 0.72f),
                        border = if (selected) {
                            BorderStroke(
                                0.85.dp,
                                sol3DFresnelRimBrush(isDark = palette.isDark, borderColor = palette.blue, accentTint = palette.blue, emphasized = true),
                            )
                        } else {
                            BorderStroke(0.85.dp, palette.border)
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("orbit-voice-sid-$sid"),
                    ) {
                        Text(
                            text = label,
                            style = SolType.Micro.copy(
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = if (selected) palette.onBlue else palette.ink,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 9.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Live On-Device Hardware Compute Engine Status & 1-Tap Native Benchmark Card.
 * Probes `SolHardwareComputeRouter` off the UI thread and displays human-friendly hardware telemetry.
 */
@Composable
private fun OrbitHardwareComputeEngineCard(
    palette: OrbitPalette,
    app: SolNextApp,
) {
    val scope = rememberCoroutineScope()
    var profile by remember { mutableStateOf<SolHardwareComputeRouter.HardwareComputeProfile?>(null) }
    var voicePipelineReady by remember { mutableStateOf(true) }
    var benchRunning by remember { mutableStateOf(false) }
    var benchResults by remember { mutableStateOf<List<HardwareBenchmarkEntry>>(emptyList()) }
    var benchSummaryNote by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(app) {
        val (probed, voiceOk) = withContext(Dispatchers.Default) {
            val p = runCatching { SolHardwareComputeRouter.probeProfile() }.getOrNull()
            val vOk = runCatching {
                SolLocalNeuralAsr.isAvailable(app) && SolLocalNeuralTts.isAvailable(app)
            }.getOrDefault(true)
            p to vOk
        }
        profile = probed
        voicePipelineReady = voiceOk
    }

    val cpuTitle = remember(profile) {
        val isa = profile?.cpuIsa
        when {
            isa == null -> "正在探测指令集…"
            isa.sve2 -> "ARMv9 SVE2 + I8MM 汇编"
            isa.i8mm -> "ARM64 I8MM + DotProd 汇编"
            isa.dotprod -> "ARM64 DotProd + NEON 汇编"
            isa.neon -> "ARM64 NEON 向量汇编"
            profile?.nativeLoaded == true -> "原生 SIMD 向量加速"
            else -> "JVM 兼容模式（原生库未加载）"
        }
    }

    val gpuTitle = remember(profile) {
        val vk = profile?.vulkan
        val cl = profile?.opencl
        when {
            vk == null -> "正在探测图形管线…"
            vk.available && vk.isHardwareGpu -> {
                val cleanName = vk.deviceName
                    .replace("(TM)", "")
                    .replace("(R)", "")
                    .trim()
                    .ifBlank { "硬件 GPU" }
                "Vulkan · $cleanName"
            }
            cl?.available == true -> {
                val cleanCl = cl.deviceName.trim().ifBlank { "OpenCL GPU" }
                "OpenCL · $cleanCl"
            }
            profile?.nativeLoaded == true -> "CPU 向量回退（无硬件 GPU 加速）"
            else -> "未启用硬件 GPU 加速"
        }
    }

    val npuTitle = remember(profile) {
        val qnn = profile?.qnn
        val nn = profile?.nnapi
        when {
            profile == null -> "正在探测神经单元…"
            qnn?.htpAvailable == true -> "高通 Hexagon HTP NPU"
            nn?.npuReady == true -> {
                if (nn.npuSelfTestUs > 0L) "NNAPI 硬件 NPU (${nn.npuSelfTestUs}µs)"
                else "NNAPI 硬件 NPU 已就绪"
            }
            else -> "CPU 通用计算（未检出硬件 NPU）"
        }
    }

    val voiceTitle = if (voicePipelineReady) {
        "端侧离线语音模型已就绪 ✓"
    } else {
        "离线模型未下载（回退系统/云端语音）"
    }

    val nativeBadgeText = when {
        profile == null -> "探测中…"
        profile?.nativeLoaded == true -> "端侧原生 ✓"
        else -> "兼容回退"
    }
    val nativeBadgeFg = if (profile?.nativeLoaded == true) palette.green else palette.amber
    val nativeBadgeBg = if (profile?.nativeLoaded == true) palette.greenSoft else palette.amberSoft

    Sol3DSpatialCard(
        shape = RoundedCornerShape(22.dp),
        containerColor = palette.surface,
        borderColor = palette.border,
        isDark = palette.isDark,
        accentTint = if (profile?.nativeLoaded == true) palette.green else palette.blue,
        elevation = if (palette.isDark) 5.dp else 8.dp,
        contentPadding = PaddingValues(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("orbit-settings-hardware-card"),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = "端侧硬件算力引擎",
                        style = SolType.BodyStrong.copy(fontSize = 15.sp),
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = nativeBadgeText,
                        style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                        color = nativeBadgeFg,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .background(nativeBadgeBg)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }

                OutlinedButton(
                    onClick = {
                        if (benchRunning) return@OutlinedButton
                        benchRunning = true
                        scope.launch {
                            val (refreshed, entries, note) = withContext(Dispatchers.Default) {
                                runCatching {
                                    val p = SolHardwareComputeRouter.probeProfile(forceRefresh = true)
                                    val raw = SolHardwareComputeRouter.runOnDeviceBenchmarkJson()
                                    val (parsedEntries, headerNote) = parseBenchmarkEntries(raw)
                                    Triple(p, parsedEntries, headerNote)
                                }.getOrElse { Triple(profile, emptyList(), "端侧算子自检完成") }
                            }
                            if (refreshed != null) profile = refreshed
                            benchResults = entries
                            benchSummaryNote = note
                            benchRunning = false
                        }
                    },
                    enabled = !benchRunning,
                    shape = SolShapes.Pill,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                    modifier = Modifier.testTag("orbit-hardware-benchmark-btn"),
                ) {
                    Text(
                        text = if (benchRunning) "测速中…" else "端侧测速",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            // 2x2 Hardware Capability Tiles
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HardwareCapabilityTile(
                    palette = palette,
                    category = "CPU 向量指令",
                    value = cpuTitle,
                    highlightGreen = profile?.cpuIsa?.neon == true || profile?.nativeLoaded == true,
                    modifier = Modifier.weight(1f),
                )
                HardwareCapabilityTile(
                    palette = palette,
                    category = "GPU 异构管线",
                    value = gpuTitle,
                    highlightGreen = profile?.vulkan?.isHardwareGpu == true || profile?.opencl?.available == true,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HardwareCapabilityTile(
                    palette = palette,
                    category = "神经网络加速",
                    value = npuTitle,
                    highlightGreen = profile?.qnn?.htpAvailable == true || profile?.nnapi?.npuReady == true,
                    modifier = Modifier.weight(1f),
                )
                HardwareCapabilityTile(
                    palette = palette,
                    category = "端侧语音管线",
                    value = voiceTitle,
                    highlightGreen = voicePipelineReady,
                    modifier = Modifier.weight(1f),
                )
            }

            AnimatedVisibility(visible = benchResults.isNotEmpty() || !benchSummaryNote.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = palette.bg.copy(alpha = 0.65f),
                    border = BorderStroke(0.75.dp, palette.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (!benchSummaryNote.isNullOrBlank()) {
                            Text(
                                text = benchSummaryNote.orEmpty(),
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.blue,
                            )
                        }
                        benchResults.forEach { item ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = item.label,
                                    style = SolType.Micro.copy(fontSize = 12.sp),
                                    color = palette.ink2,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = "${item.simdUs} µs",
                                        style = SolType.Micro.copy(
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                            fontFeatureSettings = "tnum",
                                        ),
                                        color = palette.ink,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                    if (item.speedup > 1.01) {
                                        Text(
                                            text = String.format(Locale.US, "%.2f×", item.speedup),
                                            style = SolType.Micro.copy(
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                fontFeatureSettings = "tnum",
                                            ),
                                            color = palette.green,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier
                                                .clip(SolShapes.Pill)
                                                .background(palette.greenSoft)
                                                .padding(horizontal = 6.dp, vertical = 1.dp),
                                        )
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

@Composable
private fun HardwareCapabilityTile(
    palette: OrbitPalette,
    category: String,
    value: String,
    highlightGreen: Boolean,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = palette.bg.copy(alpha = 0.6f),
        border = BorderStroke(0.6.dp, palette.border),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(if (highlightGreen) palette.green else palette.blue),
                )
                Text(
                    text = category,
                    style = SolType.Micro.copy(fontSize = 11.sp),
                    color = palette.ink3,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            Text(
                text = value,
                style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                color = palette.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun parseBenchmarkEntries(rawJson: String): Pair<List<HardwareBenchmarkEntry>, String> {
    val root = runCatching { settingsBenchJson.parseToJsonElement(rawJson).jsonObject }.getOrNull()
        ?: return emptyList<HardwareBenchmarkEntry>() to "端侧原生算子已就绪"
    val benchObj = runCatching { root["benchmarks"]?.jsonObject }.getOrNull()
        ?: return emptyList<HardwareBenchmarkEntry>() to "端侧原生算子已就绪"

    val specs = listOf(
        "frameStats720p" to "720p 屏幕视觉感知统计",
        "frameDiff720p" to "720p 帧间零拷贝差分",
        "q8Gemv512" to "INT8 量化矩阵向量推理",
        "cosineF32Dim1536" to "1536 维记忆向量相似度",
    )
    val parsed = buildList {
        for ((key, title) in specs) {
            val item = runCatching { benchObj[key]?.jsonObject }.getOrNull() ?: continue
            val simdUs = item["simdUs"]?.jsonPrimitive?.let {
                it.longOrNull ?: it.doubleOrNull?.toLong()
            } ?: continue
            val speedup = item["speedup"]?.jsonPrimitive?.doubleOrNull ?: 1.0
            add(HardwareBenchmarkEntry(label = title, simdUs = simdUs.coerceAtLeast(1L), speedup = speedup))
        }
    }
    val avgSpeedup = if (parsed.isNotEmpty()) parsed.map { it.speedup }.average() else 1.0
    val header = if (parsed.isNotEmpty() && avgSpeedup > 1.05) {
        String.format(Locale.US, "实测微秒级硬件加速生效 · 平均提速 %.2f×", avgSpeedup)
    } else {
        "实测端侧原生算子延迟报告"
    }
    return parsed to header
}

@Composable
internal fun OrbitSubPageTopBar(
    palette: OrbitPalette,
    title: String,
    onBack: () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = onBack,
            modifier = Modifier
                .size(44.dp)
                .semantics { contentDescription = "返回" },
        ) {
            OrbitBackArrow(palette.ink, 22.dp)
        }
        Text(
            text = ai.sol.next.i18n.solTr(title),
            style = SolType.Title.copy(fontSize = 20.sp, fontWeight = FontWeight.Normal),
            color = palette.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = 4.dp),
        )
        if (trailing != null) trailing()
    }
}

/**
 * Observes live headset / USB / Bluetooth / Car audio route changes via `AudioDeviceCallback`
 * so opening a settings sheet OR plugging/unplugging earphones updates the status banner in 0ms.
 */
@Composable
private fun rememberLiveAudioRouteState(
    app: SolNextApp,
    taskVoiceMode: String,
): Pair<String, Boolean> {
    var routeVersion by remember { mutableIntStateOf(0) }
    DisposableEffect(app) {
        val mgr = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                routeVersion += 1
            }
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                routeVersion += 1
            }
        }
        runCatching { mgr?.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper())) }
        routeVersion += 1
        onDispose {
            runCatching { mgr?.unregisterAudioDeviceCallback(cb) }
        }
    }
    return remember(taskVoiceMode, routeVersion) {
        val label = ai.sol.next.os.SolAudioDeviceDetector.outputRouteLabel(app)
        val speakNow = ai.sol.next.os.SolAudioDeviceDetector.shouldAutoSpeakTask(app, taskVoiceMode)
        label to speakNow
    }
}

@Composable
internal fun OrbitBackArrow(tint: Color, size: androidx.compose.ui.unit.Dp = 22.dp) {
    val isRtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    androidx.compose.foundation.Canvas(Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = (w * 0.088f).coerceAtLeast(1.7.dp.toPx())
        val p = androidx.compose.ui.graphics.Path().apply {
            if (isRtl) {
                moveTo(w * 0.22f, h * 0.50f)
                lineTo(w * 0.78f, h * 0.50f)
                moveTo(w * 0.54f, h * 0.24f)
                lineTo(w * 0.78f, h * 0.50f)
                lineTo(w * 0.54f, h * 0.76f)
            } else {
                moveTo(w * 0.78f, h * 0.50f)
                lineTo(w * 0.22f, h * 0.50f)
                moveTo(w * 0.46f, h * 0.24f)
                lineTo(w * 0.22f, h * 0.50f)
                lineTo(w * 0.46f, h * 0.76f)
            }
        }
        drawPath(
            p,
            tint,
            style = androidx.compose.ui.graphics.drawscope.Stroke(
                width = sw,
                cap = androidx.compose.ui.graphics.StrokeCap.Round,
                join = androidx.compose.ui.graphics.StrokeJoin.Round,
            ),
        )
    }
}

@Composable
private fun OrbitSettingsRow(
    palette: OrbitPalette,
    icon: OrbitIconKind,
    title: String,
    subtitle: String,
    badgeText: String? = null,
    badgePositive: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
    tag: String = "",
) {
    val badgeTint = when (icon) {
        OrbitIconKind.MIC, OrbitIconKind.SPEAKER -> palette.blue
        OrbitIconKind.PHONE_CALL, OrbitIconKind.CHECK -> palette.green
        OrbitIconKind.GEM, OrbitIconKind.BRAIN -> OrbitBrandColors.Violet
        OrbitIconKind.EXPAND, OrbitIconKind.POP_OUT -> OrbitBrandColors.Cyan
        else -> palette.blue
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 14.dp)
            .then(if (tag.isNotBlank()) Modifier.testTag(tag) else Modifier),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Sol3DSculptedIconBadge(
            size = 38.dp,
            tint = badgeTint,
            isDark = palette.isDark,
            cornerRadius = 12.dp,
        ) {
            OrbitIcon(icon, palette.ink, 19.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Text(
                    text = ai.sol.next.i18n.solTr(title),
                    style = SolType.Body.copy(fontSize = 15.5.sp, fontWeight = FontWeight.Medium),
                    color = palette.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (!badgeText.isNullOrBlank()) {
                    Text(
                        text = ai.sol.next.i18n.solTr(badgeText),
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = if (badgePositive) palette.green else palette.onBlueContainer,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .background(if (badgePositive) palette.greenSoft else palette.blueContainer.copy(alpha = 0.72f))
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
            }
            Text(
                text = ai.sol.next.i18n.solTr(subtitle),
                style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 17.5.sp),
                color = palette.ink3,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (trailing != null) {
            trailing()
        } else {
            OrbitIcon(OrbitIconKind.CHEVRON_RIGHT, palette.ink3, 15.dp)
        }
    }
}

@Composable
internal fun OrbitSwitchRow(
    palette: OrbitPalette,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = SolType.Body.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium), color = palette.ink)
            Text(subtitle, style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp), color = palette.ink3)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OrbitSettingsModelSheet(
    palette: OrbitPalette,
    app: SolNextApp,
    onDismiss: () -> Unit,
    onRequestAddCustomModel: () -> Unit,
    onEditCustomProfile: (SolSettingsStore.CustomModelProfile) -> Unit = {},
    onOpenTrialCredit: () -> Unit = {},
    onOpenConnectors: () -> Unit,
    onOpenFrontier: () -> Unit,
    highlightItemId: String? = null,
) {
    val activeId by app.settings.activeModelProfileId.collectAsState()
    val customProfiles by app.settings.customModelProfiles.collectAsState()
    val effort by app.settings.deepseekEffort.collectAsState()
    val hybridMode by app.settings.hybridSubApiMode.collectAsState()
    val hybridSubId by app.settings.hybridSubProfileId.collectAsState()
    val hybridApiId by app.settings.hybridApiProfileId.collectAsState()
    val trialState by app.trialGateway.state.collectAsState()
    val charitySpentYuan by app.settings.charitySpentYuan.collectAsState()
    val sub2State by app.sub2Gateway.state.collectAsState()
    val account by app.auth.account.collectAsState()
    val scope = rememberCoroutineScope()
    var quickSwitchTarget by remember { mutableStateOf<SolSettingsStore.CustomModelProfile?>(null) }
    val probingIds = remember { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    val probeMessages = remember { androidx.compose.runtime.mutableStateMapOf<String, Pair<Boolean, String>>() }
    var sub2Expanded by remember { mutableStateOf(false) }
    var sub2UrlDraft by remember(sub2State.baseUrl) { mutableStateOf(sub2State.baseUrl) }
    var sub2KeyDraft by remember { mutableStateOf("") }
    var sub2ModelDraft by remember(sub2State.activeModel) { mutableStateOf(sub2State.activeModel) }
    var sub2ShowKey by remember { mutableStateOf(false) }
    var sub2Feedback by remember { mutableStateOf<String?>(null) }
    var sub2FeedbackErr by remember { mutableStateOf(false) }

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
                .testTag("orbit-settings-model-sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("模型与聚合网关", style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold), color = palette.ink)
            Text(
                "深度适配主流大模型 API Key、火山引擎 Coding/Agent Plan、聚合中转网关、本地模型、深度链接导入与账号订阅，支持保留接口「只换模型名」。",
                style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 17.5.sp),
                color = palette.ink3,
            )

            // Managed Gateway Quick-Bind Card
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = if (sub2State.provisioned) palette.blueContainer.copy(alpha = 0.60f) else palette.surface,
                border = BorderStroke(
                    if (sub2State.provisioned) 1.dp else 0.75.dp,
                    if (sub2State.provisioned) palette.blue.copy(alpha = 0.45f) else palette.border,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("orbit-settings-sub2-card"),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = "自研聚合网关",
                                style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                color = if (sub2State.provisioned) palette.onBlueContainer else palette.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = when {
                                    sub2State.syncing -> "同步中…"
                                    sub2State.provisioned -> "已就绪 ✓"
                                    else -> "已预置"
                                },
                                style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                                color = if (sub2State.provisioned) palette.green else palette.onBlueContainer,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier
                                    .clip(SolShapes.Pill)
                                    .background(if (sub2State.provisioned) palette.greenSoft else palette.blueContainer)
                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                            )
                        }
                        TextButton(
                            onClick = { sub2Expanded = !sub2Expanded },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = if (sub2Expanded) "收起" else if (sub2State.provisioned) "更换绑定" else "一键绑定",
                                fontSize = 12.sp,
                                color = palette.blue,
                            )
                        }
                    }
                    Text(
                        text = buildString {
                            append(sub2State.statusNote)
                            if (sub2State.quotaLabel.isNotBlank()) {
                                append(" · ")
                                append(sub2State.quotaLabel)
                            }
                        },
                        style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 16.5.sp),
                        color = if (sub2State.provisioned) palette.onBlueContainer.copy(alpha = 0.85f) else palette.ink3,
                    )
                    AnimatedVisibility(visible = sub2Expanded) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = sub2UrlDraft,
                                onValueChange = { sub2UrlDraft = it },
                                label = { Text("聚合网关地址 (https://...)") },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = sub2KeyDraft,
                                onValueChange = { sub2KeyDraft = it },
                                label = { Text("聚合网关密钥") },
                                singleLine = true,
                                visualTransformation = if (sub2ShowKey) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    TextButton(onClick = { sub2ShowKey = !sub2ShowKey }) {
                                        Text(if (sub2ShowKey) "隐藏" else "显示", fontSize = 11.5.sp)
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = sub2ModelDraft,
                                onValueChange = { sub2ModelDraft = it },
                                label = { Text("默认模型名（留空自动发现）") },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Button(
                                    onClick = {
                                        scope.launch {
                                            val res = app.sub2Gateway.bindSub2Gateway(
                                                baseUrl = sub2UrlDraft,
                                                apiKey = sub2KeyDraft,
                                                modelId = sub2ModelDraft,
                                                activateImmediately = true,
                                            )
                                            res.onSuccess { st ->
                                                sub2FeedbackErr = false
                                                sub2Feedback = "✓ 已绑定 Sub2 网关并启用 ${st.activeModel}"
                                                sub2KeyDraft = ""
                                                sub2Expanded = false
                                            }.onFailure { err ->
                                                sub2FeedbackErr = true
                                                sub2Feedback = err.message ?: "请检查地址与密钥格式"
                                            }
                                        }
                                    },
                                    enabled = !sub2State.syncing,
                                    shape = SolShapes.Pill,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(if (sub2State.syncing) "同步中…" else "绑定并启用", fontSize = 12.5.sp)
                                }
                                if (account != null && account!!.sessionToken.isNotBlank()) {
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                val ok = app.sub2Gateway.syncAccountEntitlement(account!!.sessionToken)
                                                sub2FeedbackErr = !ok
                                                sub2Feedback = if (ok) "✓ 已从账号同步官方 Sub2 权益" else "当前账号暂无自动下发的 Sub2 权益，可直接手动绑定"
                                            }
                                        },
                                        enabled = !sub2State.syncing,
                                        shape = SolShapes.Pill,
                                    ) {
                                        Text("同步账号", fontSize = 12.sp, maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                        }
                    }
                    if (sub2Feedback != null) {
                        Text(
                            text = sub2Feedback!!,
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                            color = if (sub2FeedbackErr) palette.red else palette.green,
                        )
                    }
                }
            }

            if (customProfiles.isNotEmpty()) {
                Text("已配置服务商（${customProfiles.size}）· 支持一键测速与查余额", style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium), color = palette.ink3)
                customProfiles.forEach { p ->
                    val isActive = activeId == p.id
                    val isProbing = probingIds[p.id] == true
                    val probeRes = probeMessages[p.id]
                    val brandId = inferProviderBrandId(p.displayName, p.baseUrl, p.modelId)
                    Surface(
                        onClick = { app.settings.selectModelProfile(p.id) },
                        shape = RoundedCornerShape(16.dp),
                        color = if (isActive) palette.blueContainer.copy(alpha = 0.55f) else palette.surface,
                        border = BorderStroke(if (isActive) 1.dp else 0.75.dp, if (isActive) palette.blue else palette.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 13.dp, vertical = 11.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                SolServiceBrandBadge(
                                    brandId = brandId,
                                    size = 38.dp,
                                    isDark = palette.isDark,
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            text = p.displayName,
                                            style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                            color = palette.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        Text(
                                            text = profileBadgeLabel(p),
                                            style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                                            color = palette.onBlueContainer,
                                            modifier = Modifier
                                                .clip(SolShapes.Pill)
                                                .background(palette.blueContainer)
                                                .padding(horizontal = 7.dp, vertical = 2.dp),
                                        )
                                    }
                                    Text(
                                        text = "${p.modelId} · ${p.baseUrl.removePrefix("https://").removePrefix("http://")}",
                                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                                        color = palette.ink3,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (isActive) {
                                    OrbitIcon(OrbitIconKind.CHECK, palette.blue, 17.dp)
                                }
                            }
                            if (probeRes != null) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (probeRes.first) palette.greenSoft else palette.redSoft,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = probeRes.second,
                                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontFeatureSettings = "tnum"),
                                        color = if (probeRes.first) palette.green else palette.red,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        if (isProbing) return@OutlinedButton
                                        probingIds[p.id] = true
                                        scope.launch {
                                            val res = probeProfileConnectivityAndBalance(
                                                baseUrl = p.baseUrl,
                                                modelId = p.modelId,
                                                apiKey = p.apiKey,
                                                protocol = p.protocol,
                                            )
                                            probeMessages[p.id] = res
                                            probingIds[p.id] = false
                                        }
                                    },
                                    enabled = !isProbing,
                                    shape = SolShapes.Pill,
                                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                                    modifier = Modifier.weight(1.1f),
                                ) {
                                    Text(if (isProbing) "测速中…" else "测速查余额", fontSize = 11.5.sp, maxLines = 1, softWrap = false)
                                }
                                OutlinedButton(
                                    onClick = { quickSwitchTarget = p },
                                    shape = SolShapes.Pill,
                                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("只换模型名", fontSize = 11.5.sp, maxLines = 1, softWrap = false)
                                }
                                OutlinedButton(
                                    onClick = { onEditCustomProfile(p) },
                                    shape = SolShapes.Pill,
                                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                                ) {
                                    Text("编辑", fontSize = 11.5.sp, maxLines = 1, softWrap = false)
                                }
                                IconButton(
                                    onClick = {
                                        app.settings.deleteCustomModelProfile(p.id)
                                        runCatching { app.ccSwitch.deleteProfile("settings_${p.id}") }
                                    },
                                    modifier = Modifier
                                        .size(32.dp)
                                        .semantics { contentDescription = "删除模型 ${p.displayName}" },
                                ) {
                                    OrbitIcon(OrbitIconKind.TRASH, palette.ink3, 15.dp)
                                }
                            }
                        }
                    }
                }
            } else {
                // Visual brand showcase strip when user hasn't added a provider yet
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = palette.surface,
                    border = BorderStroke(0.75.dp, palette.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("支持全部主流大模型品牌（直连 / 订阅 / 本地）", style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = palette.ink2)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            listOf("deepseek", "openai", "claude", "gemini", "openrouter", "cloudflare", "volc", "qwen", "kimi", "zhipu", "siliconflow", "groq", "xai", "ollama").forEach { brand ->
                                SolServiceBrandBadge(brandId = brand, size = 32.dp, isDark = palette.isDark)
                            }
                        }
                    }
                }
            }

            // Hybrid Subscription + API Co-Routing Card (`订阅 + API 混合掺用`)
            val highlightHybrid = highlightItemId == "sub_hybrid_routing"
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = if (highlightHybrid || hybridMode != SolSettingsStore.HYBRID_OFF) palette.blueContainer.copy(alpha = 0.45f) else palette.surface,
                border = BorderStroke(
                    if (highlightHybrid || hybridMode != SolSettingsStore.HYBRID_OFF) 1.2.dp else 0.75.dp,
                    if (highlightHybrid || hybridMode != SolSettingsStore.HYBRID_OFF) palette.blue else palette.border,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("orbit-settings-hybrid-sub-api-card"),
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
                            text = "订阅 + API 混合掺用模式",
                            style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                            color = palette.ink,
                        )
                        Text(
                            text = if (hybridMode == SolSettingsStore.HYBRID_OFF) "未开启" else "混合生效中 ✓",
                            style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                            color = if (hybridMode == SolSettingsStore.HYBRID_OFF) palette.ink3 else palette.green,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .background(if (hybridMode == SolSettingsStore.HYBRID_OFF) palette.surfaceHigh else palette.greenSoft)
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                    Text(
                        text = "把订阅套餐（OpenRouter OAuth / Sub2API / 火山 Coding·Agent Plan）与直连 API（DeepSeek / Cloudflare / 硅基流动等）掺在一起用：限流耗尽自动无缝切换，或按场景智能分流省钱提速。",
                        style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.5.sp),
                        color = palette.ink3,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            SolSettingsStore.HYBRID_OFF to "关闭（单路）",
                            SolSettingsStore.HYBRID_SUB_PRIMARY_API_FALLBACK to "订阅优先 · API 兜底",
                            SolSettingsStore.HYBRID_SMART_SPLIT to "智能分流（深度订阅/极速API）",
                            SolSettingsStore.HYBRID_API_PRIMARY_SUB_FALLBACK to "API 优先 · 订阅兜底",
                        ).forEach { (code, label) ->
                            val sel = hybridMode == code
                            FilterChip(
                                selected = sel,
                                onClick = {
                                    val defaultSub = hybridSubId.ifBlank {
                                        customProfiles.firstOrNull { SolSettingsStore.isSubscriptionLikeProfile(it) }?.id
                                            ?: customProfiles.firstOrNull()?.id.orEmpty()
                                    }
                                    val defaultApi = hybridApiId.ifBlank {
                                        customProfiles.firstOrNull { it.id != defaultSub }?.id
                                            ?: customProfiles.lastOrNull()?.id.orEmpty()
                                    }
                                    app.settings.setHybridSubApiConfig(code, defaultSub, defaultApi)
                                },
                                label = { Text(label, fontSize = 11.5.sp, maxLines = 1, softWrap = false) },
                            )
                        }
                    }
                    AnimatedVisibility(visible = hybridMode != SolSettingsStore.HYBRID_OFF) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (customProfiles.size < 2) {
                                Text(
                                    text = "提示：请先至少添加 2 条配置（如 1 条订阅/套餐 + 1 条直连 API Key），即可选择掺用路线。",
                                    style = SolType.Micro.copy(fontSize = 11.5.sp),
                                    color = palette.amber,
                                )
                            } else {
                                Text("① 订阅 / 套餐主路线：", style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = palette.ink2)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    customProfiles.forEach { p ->
                                        val sel = hybridSubId == p.id
                                        Surface(
                                            onClick = { app.settings.setHybridSubApiConfig(hybridMode, p.id, hybridApiId) },
                                            shape = SolShapes.Pill,
                                            color = if (sel) palette.blue else palette.surfaceHigh,
                                            border = BorderStroke(0.75.dp, if (sel) palette.blue else palette.border),
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                                modifier = Modifier.padding(start = 5.dp, end = 10.dp, top = 4.dp, bottom = 4.dp),
                                            ) {
                                                SolServiceBrandBadge(inferProviderBrandId(p.displayName, p.baseUrl, p.modelId), 18.dp, palette.isDark)
                                                Text(p.displayName, fontSize = 11.5.sp, color = if (sel) palette.onBlue else palette.ink, maxLines = 1)
                                            }
                                        }
                                    }
                                }
                                Text("② 直连 API 配合 / 兜底路线：", style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = palette.ink2)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    customProfiles.forEach { p ->
                                        val sel = hybridApiId == p.id
                                        Surface(
                                            onClick = { app.settings.setHybridSubApiConfig(hybridMode, hybridSubId, p.id) },
                                            shape = SolShapes.Pill,
                                            color = if (sel) palette.green else palette.surfaceHigh,
                                            border = BorderStroke(0.75.dp, if (sel) palette.green else palette.border),
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                                modifier = Modifier.padding(start = 5.dp, end = 10.dp, top = 4.dp, bottom = 4.dp),
                                            ) {
                                                SolServiceBrandBadge(inferProviderBrandId(p.displayName, p.baseUrl, p.modelId), 18.dp, palette.isDark)
                                                Text(p.displayName, fontSize = 11.5.sp, color = if (sel) Color.White else palette.ink, maxLines = 1)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            val normalizedSheetMode = when (effort.trim().lowercase()) {
                "medium", "balanced" -> "medium"
                "high", "deep", "max" -> "high"
                else -> "low"
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("默认响应模式：", style = SolType.Micro.copy(fontSize = 13.sp), color = palette.ink2, maxLines = 1, softWrap = false)
                FilterChip(selected = normalizedSheetMode == "low", onClick = { app.settings.setDeepseekEffort("low") }, label = { Text("极速模式", maxLines = 1, softWrap = false) })
                FilterChip(selected = normalizedSheetMode == "medium", onClick = { app.settings.setDeepseekEffort("medium") }, label = { Text("标准模式", maxLines = 1, softWrap = false) })
                FilterChip(selected = normalizedSheetMode == "high", onClick = { app.settings.setDeepseekEffort("high") }, label = { Text("深度模式", maxLines = 1, softWrap = false) })
            }

            Surface(
                onClick = onRequestAddCustomModel,
                shape = SolShapes.Pill,
                color = palette.blue,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("orbit-settings-add-model-btn"),
            ) {
                Text(
                    text = "+ 添加服务商（聚合中转 / 标准接口 / 深度链接导入）",
                    style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                    color = palette.onBlue,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 13.dp),
                )
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = onOpenConnectors,
                    shape = SolShapes.Pill,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("飞书 / 微信连接", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = onOpenFrontier,
                    shape = SolShapes.Pill,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("MCP / 前沿中心", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.height(10.dp))
        }
    }

    quickSwitchTarget?.let { target ->
        OrbitQuickModelIdDialog(
            palette = palette,
            profile = target,
            onDismiss = { quickSwitchTarget = null },
            onConfirmModelId = { newModel ->
                quickSwitchTarget = null
                app.settings.quickSwitchModelId(target.id, newModel)
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OrbitSettingsVoiceSheet(
    palette: OrbitPalette,
    app: SolNextApp,
    onDismiss: () -> Unit,
    onOpenCallCenter: () -> Unit,
) {
    val autoSpeak by app.settings.voiceAutoSpeak.collectAsState()
    val taskVoiceMode by app.settings.taskVoiceBroadcastMode.collectAsState()
    val neuralVoiceSid by app.settings.neuralVoiceSid.collectAsState()
    val previewingSid by app.voiceSpeaker.previewingSid.collectAsState()
    val voiceSpeaking by app.voiceSpeaker.speaking.collectAsState()
    val (audioRouteLabel, willSpeakNow) = rememberLiveAudioRouteState(app, taskVoiceMode)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.sheetBg,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .onPreviewKeyEvent { app.playbackStopGuard.handleHardwareKeyEvent(it.nativeKeyEvent) }
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .testTag("orbit-voice-settings-sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("语音播报与 AI 智能电话", style = SolType.Title.copy(fontSize = 19.sp, fontWeight = FontWeight.SemiBold), color = palette.ink)
            Sol3DSpatialCard(
                shape = RoundedCornerShape(18.dp),
                containerColor = palette.blueContainer.copy(alpha = 0.65f),
                borderColor = palette.blue.copy(alpha = 0.35f),
                isDark = palette.isDark,
                accentTint = palette.blue,
                elevation = 4.dp,
                contentPadding = PaddingValues(15.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "默认启用手机内置自然语音播报（0 体积 · 零延迟）与自研声学 VAD 随时打断；在「语音识别与实时语音工坊」中还可一键下载端侧离线语音模型或接入云端 BYOK 语音引擎。",
                    style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.5.sp),
                    color = palette.onBlueContainer,
                )
            }

            OrbitNeuralVoiceTimbreCard(
                palette = palette,
                selectedSid = neuralVoiceSid,
                previewingSid = previewingSid,
                voiceSpeaking = voiceSpeaking,
                onSelectSid = { sid ->
                    app.settings.setNeuralVoiceSid(sid)
                    app.voiceSpeaker.previewVoice(sid)
                },
                onTogglePreview = {
                    if (previewingSid != null && voiceSpeaking) {
                        app.voiceSpeaker.stop()
                    } else {
                        app.voiceSpeaker.previewVoice(neuralVoiceSid)
                    }
                },
            )

            TaskVoiceBroadcastSelectorCard(
                palette = palette,
                mode = taskVoiceMode,
                audioRouteLabel = audioRouteLabel,
                willSpeakNow = willSpeakNow,
                onSelectMode = { selected ->
                    app.settings.setTaskVoiceBroadcastMode(selected)
                    if (selected == SolSettingsStore.TASK_VOICE_OFF) {
                        app.voiceSpeaker.stop()
                    }
                },
            )

            OrbitSwitchRow(
                palette = palette,
                title = "纯对话回复自动朗读",
                subtitle = "仅影响「对话」模式文字回复；关闭后仍可点击消息下方喇叭手动朗读",
                checked = autoSpeak,
                onCheckedChange = { app.settings.setVoiceAutoSpeak(it) },
            )
            Surface(
                onClick = onOpenCallCenter,
                shape = SolShapes.Pill,
                color = palette.blue,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "进入 AI 智能接打电话控制台 ›",
                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                    color = palette.onBlue,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(vertical = 13.dp),
                )
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
private fun TaskVoiceBroadcastSelectorCard(
    palette: OrbitPalette,
    mode: String,
    audioRouteLabel: String,
    willSpeakNow: Boolean,
    onSelectMode: (String) -> Unit,
) {
    Sol3DSpatialCard(
        shape = RoundedCornerShape(20.dp),
        containerColor = palette.surface,
        borderColor = palette.border,
        isDark = palette.isDark,
        elevation = if (palette.isDark) 4.dp else 6.dp,
        contentPadding = PaddingValues(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "任务执行自动语音播报",
                style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                color = palette.ink,
            )
            Text(
                text = "控制执行手机任务时的自动播报：可完全关闭，或设为仅连接耳机 / 车载蓝牙时自动开启。",
                style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 16.sp),
                color = palette.ink3,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(
                    SolSettingsStore.TASK_VOICE_OFF to "关闭",
                    SolSettingsStore.TASK_VOICE_HEADSET_BT to "仅耳机/车载",
                    SolSettingsStore.TASK_VOICE_ALWAYS to "始终开启",
                ).forEach { (code, label) ->
                    FilterChip(
                        selected = mode == code,
                        onClick = { onSelectMode(code) },
                        label = {
                            Text(
                                text = label,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("task-voice-mode-$code"),
                    )
                }
            }
            Text(
                text = "$audioRouteLabel · ${if (willSpeakNow) "当前将自动播报任务结果" else "当前任务执行保持静音"}",
                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                color = if (willSpeakNow) palette.green else palette.ink3,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OrbitSettingsNotifyReadoutSheet(
    palette: OrbitPalette,
    app: SolNextApp,
    permissionRefreshTick: Int,
    onDismiss: () -> Unit,
    onOpenPermissionsHub: () -> Unit,
) {
    val noticeReadout by app.settings.notificationVoiceReadout.collectAsState()
    val noticeSpeaking by app.notificationReader.speaking.collectAsState()
    val headsetOnly by app.settings.notificationReadoutHeadsetOnly.collectAsState()
    val hideOtp by app.settings.notificationReadoutHideOtp.collectAsState()
    val scope by app.settings.notificationReadoutScope.collectAsState()
    val shakeStop by app.settings.notificationReadoutShakeStop.collectAsState()
    val shakeSensitivity by app.settings.notificationReadoutShakeSensitivity.collectAsState()
    val waveStop by app.settings.notificationReadoutWaveStop.collectAsState()
    val volumeStop by app.settings.notificationReadoutVolumeStop.collectAsState()
    val respectDnd by app.settings.notificationReadoutRespectDnd.collectAsState()
    val screenOffOnly by app.settings.notificationReadoutScreenOffOnly.collectAsState()
    val privateMode by app.settings.notificationReadoutPrivateMode.collectAsState()
    val mediaMode by app.settings.notificationReadoutMediaMode.collectAsState()
    val readoutSpeed by app.settings.notificationReadoutSpeed.collectAsState()
    val maxChars by app.settings.notificationReadoutMaxChars.collectAsState()
    val blockedKeywords by app.settings.notificationReadoutBlockedKeywords.collectAsState()
    var blockedKeywordsInput by remember { mutableStateOf(blockedKeywords) }
    LaunchedEffect(blockedKeywords) {
        if (blockedKeywords != blockedKeywordsInput) {
            blockedKeywordsInput = blockedKeywords
        }
    }
    val proactive by app.settings.personalProactiveNotifications.collectAsState()
    val autoOta by app.settings.autoOtaUpdate.collectAsState()
    val listenerGranted = remember(noticeReadout, permissionRefreshTick) { app.notificationReader.isNotificationAccessEnabled() }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.sheetBg,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .onPreviewKeyEvent { app.playbackStopGuard.handleHardwareKeyEvent(it.nativeKeyEvent) }
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .testTag("orbit-notify-readout-sheet"),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("通知语音朗读（开车 · 休息免看屏）", style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Medium), color = palette.ink)
            OrbitSwitchRow(
                palette = palette,
                title = "开启通知语音朗读",
                subtitle = if (listenerGranted) "端侧离线语音播报 · 通知读取权限已就绪 ✓" else "开启后自动播报微信/短信/重要通知（自动压低音乐）",
                checked = noticeReadout,
                onCheckedChange = { enabled ->
                    app.settings.setNotificationVoiceReadout(enabled)
                    if (enabled) {
                        if (!app.notificationReader.isNotificationAccessEnabled()) {
                            app.notificationReader.openNotificationAccessSettings()
                        } else {
                            app.notificationReader.speakTestSample()
                        }
                    } else {
                        app.notificationReader.stop()
                    }
                },
            )

            Text("朗读范围", style = SolType.Micro.copy(fontSize = 12.5.sp), color = palette.ink3)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("important" to "重要消息", "messaging" to "仅通讯", "all" to "全部通知").forEach { (code, lbl) ->
                    FilterChip(
                        selected = scope == code,
                        onClick = { app.settings.setNotificationReadoutScope(code) },
                        label = {
                            Text(
                                text = lbl,
                                fontSize = 12.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            Text("快捷停止手势（播报中随时静音）", style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = palette.ink3)
            OrbitSwitchRow(
                palette = palette,
                title = "摇晃手机立即停止",
                subtitle = "仅在播报时启用加速计，平时零耗电；防颠簸误触",
                checked = shakeStop,
                onCheckedChange = { app.settings.setNotificationReadoutShakeStop(it) },
            )
            if (shakeStop) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1 to "轻柔灵敏", 2 to "标准推荐", 3 to "车载防误触").forEach { (lvl, lbl) ->
                        FilterChip(
                            selected = shakeSensitivity == lvl,
                            onClick = { app.settings.setNotificationReadoutShakeSensitivity(lvl) },
                            label = {
                                Text(
                                    text = lbl,
                                    fontSize = 11.5.sp,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            OrbitSwitchRow(
                palette = palette,
                title = "挥手遮挡听筒停止",
                subtitle = "桌面或支架上挥手即停；放口袋时自动防误触",
                checked = waveStop,
                onCheckedChange = { app.settings.setNotificationReadoutWaveStop(it) },
            )
            OrbitSwitchRow(
                palette = palette,
                title = "按音量键全局停止",
                subtitle = "锁屏、前台或后台按音量上/下键或耳机键立即静音",
                checked = volumeStop,
                onCheckedChange = { app.settings.setNotificationReadoutVolumeStop(it) },
            )

            HorizontalDivider(color = palette.border)
            Text("播报场景与音乐策略", style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = palette.ink3)
            OrbitSwitchRow(
                palette = palette,
                title = "仅息屏或锁屏时朗读",
                subtitle = "亮屏操作手机时不打扰，锁屏或放支架上自动播报",
                checked = screenOffOnly,
                onCheckedChange = { app.settings.setNotificationReadoutScreenOffOnly(it) },
            )
            OrbitSwitchRow(
                palette = palette,
                title = "仅耳机 / 车载蓝牙连接时朗读",
                subtitle = "关闭时直接外放，开启后仅蓝牙车载或耳机已连时播报",
                checked = headsetOnly,
                onCheckedChange = { app.settings.setNotificationReadoutHeadsetOnly(it) },
            )
            OrbitSwitchRow(
                palette = palette,
                title = "遵循系统勿扰与静音模式",
                subtitle = "手机开启勿扰或静音时自动保持安静",
                checked = respectDnd,
                onCheckedChange = { app.settings.setNotificationReadoutRespectDnd(it) },
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    ai.sol.next.settings.SolSettingsStore.MEDIA_MODE_DUCK to "压低音乐",
                    ai.sol.next.settings.SolSettingsStore.MEDIA_MODE_PAUSE to "暂停音乐",
                    ai.sol.next.settings.SolSettingsStore.MEDIA_MODE_SKIP to "听歌跳过",
                ).forEach { (code, lbl) ->
                    FilterChip(
                        selected = mediaMode == code,
                        onClick = { app.settings.setNotificationReadoutMediaMode(code) },
                        label = {
                            Text(
                                text = lbl,
                                fontSize = 12.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            HorizontalDivider(color = palette.border)
            Text("隐私保护、语速与内容上限", style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = palette.ink3)
            OrbitSwitchRow(
                palette = palette,
                title = "隐私模式（仅报应用与发件人）",
                subtitle = "身旁有人时只念「微信收到张三的新消息」，不念具体内容",
                checked = privateMode,
                onCheckedChange = { app.settings.setNotificationReadoutPrivateMode(it) },
            )
            OrbitSwitchRow(
                palette = palette,
                title = "朗读时隐藏验证码与隐私数字",
                subtitle = "自动隐藏短信验证码、银行卡与身份证数字",
                checked = hideOtp,
                onCheckedChange = { app.settings.setNotificationReadoutHideOtp(it) },
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("播报语速", style = SolType.Micro.copy(fontSize = 12.5.sp), color = palette.ink2)
                    Text("${"%.2f".format(readoutSpeed)}×", style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = palette.blue)
                }
                Slider(
                    value = readoutSpeed,
                    onValueChange = { app.settings.setNotificationReadoutSpeed(it) },
                    valueRange = 0.8f..1.6f,
                    steps = 15,
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(45 to "简短 45字", 90 to "标准 90字", 180 to "完整 180字").forEach { (cap, lbl) ->
                    FilterChip(
                        selected = maxChars == cap,
                        onClick = { app.settings.setNotificationReadoutMaxChars(cap) },
                        label = {
                            Text(
                                text = lbl,
                                fontSize = 11.5.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            OutlinedTextField(
                value = blockedKeywordsInput,
                onValueChange = {
                    blockedKeywordsInput = it
                    app.settings.setNotificationReadoutBlockedKeywords(it)
                },
                label = { Text("屏蔽关键词（命中自动跳过）") },
                placeholder = { Text("如：广告, 推广, 抽奖, 群公告") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            )

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(
                    onClick = {
                        if (noticeSpeaking) app.notificationReader.stop()
                        else app.notificationReader.speakTestSample()
                    },
                    shape = SolShapes.Pill,
                    color = if (noticeSpeaking) palette.redSoft else palette.blue,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        if (noticeSpeaking) "停止播报" else "试听语音播报",
                        style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                        color = if (noticeSpeaking) palette.red else palette.onBlue,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(vertical = 11.dp),
                    )
                }
                OutlinedButton(
                    onClick = { app.notificationReader.openNotificationAccessSettings() },
                    shape = SolShapes.Pill,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (listenerGranted) "权限已开 ✓" else "授权通知读取", fontSize = 13.5.sp, maxLines = 1, softWrap = false)
                }
            }

            HorizontalDivider(color = palette.hairline)
            OrbitSwitchRow(palette, "主动智能提醒推送", "任务完成与定时结果及时通知", proactive) { app.settings.setPersonalProactiveNotifications(it) }
            OrbitSwitchRow(palette, "自动检测新版本更新", "发现新版本时自动弹窗提醒并流畅升级", autoOta) { app.settings.setAutoOtaUpdate(it) }
            TextButton(onClick = onOpenPermissionsHub, modifier = Modifier.align(Alignment.End)) {
                Text("系统权限中心 ›")
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OrbitSettingsExecutionSheet(
    palette: OrbitPalette,
    app: SolNextApp,
    onDismiss: () -> Unit,
    onOpenRoutines: () -> Unit,
    onOpenPermissionsHub: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val bgVDisplay by app.settings.backgroundVirtualDisplay.collectAsState()
    val zeroAnimTurbo by app.settings.zeroAnimationTurbo.collectAsState()
    val zeroAnimActive by app.dualDriver.zeroAnimationActive.collectAsState()
    val bgConnected by app.bgHelper.connected.collectAsState()
    val taskVoiceMode by app.settings.taskVoiceBroadcastMode.collectAsState()
    val capsule by app.settings.floatingCapsule.collectAsState()
    val keepOn by app.settings.keepScreenOnDuringTask.collectAsState()
    val touchGuard by app.settings.touchGuardDuringTask.collectAsState()
    val autopilot by app.settings.fullAutopilotMode.collectAsState()

    val (audioRouteLabel, willSpeakNow) = rememberLiveAudioRouteState(app, taskVoiceMode)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.sheetBg,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .testTag("orbit-execution-settings-sheet"),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("虚拟屏与任务自动化", style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Medium), color = palette.ink)
            OrbitSwitchRow(palette, "后台独立虚拟屏执行", "独立副屏执行 + 输入法隔离，绝不打断主屏打字", bgVDisplay) { app.settings.setBackgroundVirtualDisplay(it) }
            OrbitSwitchRow(
                palette = palette,
                title = "任务期间静默零动画加速",
                subtitle = when {
                    zeroAnimTurbo && zeroAnimActive -> "自动化任务执行期间静默生效中 (0x)，任务结束立即恢复手机原始动画"
                    zeroAnimTurbo && !bgConnected -> "仅在执行自动化任务期间静默启用，任务结束立即恢复手机原始动画（待连接无线调试）"
                    else -> "仅在执行自动化任务期间静默启用，任务结束立即恢复手机原始动画"
                },
                checked = zeroAnimTurbo,
                onCheckedChange = { enabled ->
                    app.settings.setZeroAnimationTurbo(enabled)
                    if (!enabled) {
                        val taskActiveNow = app.session.liveTurn.value?.let { it.active && !it.conversational } == true
                        if (!taskActiveNow) {
                            scope.launch {
                                app.dualDriver.restoreIdleAnimationScalesIfNeeded()
                            }
                        }
                    }
                },
            )
            TaskVoiceBroadcastSelectorCard(
                palette = palette,
                mode = taskVoiceMode,
                audioRouteLabel = audioRouteLabel,
                willSpeakNow = willSpeakNow,
                onSelectMode = { selected ->
                    app.settings.setTaskVoiceBroadcastMode(selected)
                    if (selected == SolSettingsStore.TASK_VOICE_OFF) {
                        app.voiceSpeaker.stop()
                    }
                },
            )
            OrbitSwitchRow(palette, "全局悬浮胶囊", "其他应用内随时一键唤起 Sol Next", capsule) { app.session.setCapsuleEnabled(it) }
            OrbitSwitchRow(palette, "任务期间屏幕常亮", "长链路任务不息屏不中断", keepOn) { app.settings.setKeepScreenOnDuringTask(it) }
            OrbitSwitchRow(palette, "主屏防误触护盾", "防止执行期间误触打断步骤", touchGuard) { app.settings.setTouchGuardDuringTask(it) }
            OrbitSwitchRow(
                palette = palette,
                title = "全自动极客模式",
                subtitle = "连续自主推进多步任务；仅付款、转账与扣款下单遵循「隐私安全」确认开关，其余操作默认直接执行",
                checked = autopilot,
            ) { app.settings.setFullAutopilotMode(it) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = onOpenRoutines,
                    shape = SolShapes.Pill,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("管理已安排任务", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = onOpenPermissionsHub,
                    shape = SolShapes.Pill,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("权限与无线调试", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OrbitSettingsPrivacySheet(
    palette: OrbitPalette,
    app: SolNextApp,
    onDismiss: () -> Unit,
    onOpenMemory: () -> Unit,
) {
    val fw by app.settings.privacyFirewall.collectAsState()
    val pay by app.settings.allowSensitivePayment.collectAsState()
    val perceptionAllApps by app.settings.personalPerceptionAllApps.collectAsState()
    val habitLearning by app.settings.personalHabits.collectAsState()
    val personalNotifCtx by app.settings.personalNotifications.collectAsState()
    val proactiveMsgs by app.settings.personalProactiveMessages.collectAsState()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.sheetBg,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("已保存的信息与隐私安全", style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Medium), color = palette.ink)
            OrbitSwitchRow(palette, "端侧隐私脱敏防火墙", "发往云端前自动本地脱敏身份证、银行卡与密钥", fw) { app.settings.setPrivacyFirewall(it) }
            OrbitSwitchRow(palette, "付款前需人工确认", "仅涉及付款、转账与扣款下单前向你确认，其余操作一律直接执行", !pay) { app.settings.setAllowSensitivePayment(!it) }
            HorizontalDivider(color = palette.hairline)
            Text("个人感知与习惯学习", style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = palette.ink3)
            OrbitSwitchRow(palette, "跨应用上下文感知", "允许感知当前前台应用与页面上下文以主动协助，关闭后停止后台跨应用读取", perceptionAllApps) { app.settings.setPersonalPerceptionAllApps(it) }
            OrbitSwitchRow(palette, "本地习惯与作息学习", "在端侧学习常用场景与节奏以提供更懂你的建议，关闭后立即停止学习", habitLearning) { app.settings.setPersonalHabits(it) }
            OrbitSwitchRow(palette, "分身通知上下文理解", "允许个人分身总结重要通知线索（纯端侧处理）", personalNotifCtx) { app.settings.setPersonalNotifications(it) }
            OrbitSwitchRow(palette, "主动智能关怀与建议", "在合适时机主动生成待办与贴心提示", proactiveMsgs) { app.settings.setPersonalProactiveMessages(it) }
            Surface(
                onClick = onOpenMemory,
                shape = SolShapes.Pill,
                color = palette.blue,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("管理已保存的信息与记忆库 ›", style = SolType.BodyStrong.copy(fontSize = 14.5.sp), color = palette.onBlue, textAlign = TextAlign.Center, modifier = Modifier.padding(vertical = 12.dp))
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OrbitSettingsAppearanceSheet(
    palette: OrbitPalette,
    app: SolNextApp,
    onDismiss: () -> Unit,
    onOpenThemeStudio: () -> Unit = {},
    onOpenAbout: () -> Unit = {},
    highlightItemId: String? = null,
) {
    val themeMode by app.settings.themeMode.collectAsState()
    val uiThemePresetId by app.settings.uiThemePreset.collectAsState()
    val uiVisualStyleId by app.settings.uiVisualStyle.collectAsState()
    val lang by app.settings.appLanguage.collectAsState()
    val otaState by app.otaManager.state.collectAsState()
    val scope = rememberCoroutineScope()
    var showHardwareCard by remember { mutableStateOf(false) }
    var activeHighlight by remember(highlightItemId) { mutableStateOf(highlightItemId) }
    LaunchedEffect(highlightItemId) {
        if (highlightItemId != null) {
            kotlinx.coroutines.delay(2_400L)
            activeHighlight = null
        }
    }
    val activePreset = remember(uiThemePresetId) { ai.sol.next.ui.theme.SolThemePreset.fromId(uiThemePresetId) }
    val activeStyle = remember(uiVisualStyleId) { ai.sol.next.ui.theme.SolUiStyle.fromId(uiVisualStyleId) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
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
            Text("外观、多语言与关于", style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Medium), color = palette.ink)
            Surface(
                onClick = onOpenThemeStudio,
                shape = RoundedCornerShape(16.dp),
                color = palette.blueContainer,
                border = BorderStroke(0.75.dp, palette.blue.copy(alpha = 0.30f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "光学主题与界面风格工坊",
                            style = SolType.BodyStrong.copy(fontSize = 14.sp),
                            color = palette.onBlueContainer,
                        )
                        Text(
                            text = "当前：${activePreset.displayNameZh} · ${activeStyle.displayNameZh}（12 套 OKLCH 原创光学主题）",
                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                            color = palette.onBlueContainer.copy(alpha = 0.85f),
                        )
                    }
                    Text("去挑选 ›", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = palette.onBlueContainer)
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (activeHighlight == "sub_theme_mode") palette.blueContainer.copy(alpha = 0.45f) else Color.Transparent)
                    .border(if (activeHighlight == "sub_theme_mode") 1.5.dp else 0.dp, if (activeHighlight == "sub_theme_mode") palette.blue else Color.Transparent, RoundedCornerShape(14.dp))
                    .padding(if (activeHighlight == "sub_theme_mode") 8.dp else 0.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("外观主题", style = SolType.Micro.copy(fontSize = 12.5.sp), color = palette.ink3)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("light" to "浅色", "dark" to "深色", "system" to "跟随系统").forEach { (code, lbl) ->
                        FilterChip(
                            selected = themeMode == code,
                            onClick = { app.settings.setThemeMode(code) },
                            label = { Text(lbl, maxLines = 1, softWrap = false, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (activeHighlight == "sub_language") palette.blueContainer.copy(alpha = 0.45f) else Color.Transparent)
                    .border(if (activeHighlight == "sub_language") 1.5.dp else 0.dp, if (activeHighlight == "sub_language") palette.blue else Color.Transparent, RoundedCornerShape(14.dp))
                    .padding(if (activeHighlight == "sub_language") 8.dp else 0.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("应用、对话与语音统一语言（全球 36 国）", style = SolType.Micro.copy(fontSize = 12.5.sp), color = palette.ink3)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    (listOf("auto" to "跟随系统") + ai.sol.next.i18n.SolLanguage.entries.map { it.code to it.nativeName }).forEach { (code, lbl) ->
                        FilterChip(
                            selected = lang.equals(code, ignoreCase = true) || (code == "auto" && lang.isBlank()),
                            onClick = { app.settings.setAppLanguage(code) },
                            label = { Text(lbl, maxLines = 1, softWrap = false) },
                        )
                    }
                }
            }

            HorizontalDivider(color = palette.hairline)

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = if (activeHighlight == "sub_ota_update") palette.blueContainer.copy(alpha = 0.45f) else palette.surface,
                border = BorderStroke(
                    width = if (activeHighlight == "sub_ota_update") 1.8.dp else 0.75.dp,
                    color = if (activeHighlight == "sub_ota_update") palette.blue else palette.border,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("版本与软件更新", style = SolType.BodyStrong.copy(fontSize = 14.sp), color = palette.ink)
                            Text(
                                text = when {
                                    otaState.hasAvailableUpdate && otaState.info != null ->
                                        "发现新版本 v${otaState.info!!.latestVersion} · 点击查看更新内容"
                                    otaState.checking -> "正在检查最新版本…"
                                    else -> "当前版本 v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})"
                                },
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = palette.ink3,
                            )
                        }
                        OutlinedButton(
                            enabled = !otaState.checking || otaState.hasAvailableUpdate,
                            onClick = {
                                if (otaState.hasAvailableUpdate) {
                                    onDismiss()
                                    app.otaManager.reopenUpdatePopup()
                                } else {
                                    scope.launch(Dispatchers.IO) { app.otaManager.checkForUpdates(manual = true) }
                                }
                            },
                            shape = SolShapes.Pill,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = if (otaState.hasAvailableUpdate) "立即更新" else if (otaState.checking) "检查中…" else "检查更新",
                                fontSize = 12.sp,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = onOpenAbout,
                            shape = SolShapes.Pill,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("关于与联系作者", fontSize = 12.5.sp, maxLines = 1, softWrap = false)
                        }
                        OutlinedButton(
                            onClick = { showHardwareCard = !showHardwareCard },
                            shape = SolShapes.Pill,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (showHardwareCard) "收起本机自检" else "本机加速自检", fontSize = 12.5.sp, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }

            AnimatedVisibility(visible = showHardwareCard) {
                OrbitHardwareComputeEngineCard(
                    palette = palette,
                    app = app,
                )
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

private fun asrProviderShortLabel(provider: SolAsrProvider): String = when (provider) {
    SolAsrProvider.GROQ_WHISPER_TURBO -> "Groq Whisper v3 Turbo"
    SolAsrProvider.OPENAI_GPT4O_TRANSCRIBE -> "OpenAI gpt-4o-transcribe"
    SolAsrProvider.ALIYUN_FUNASR -> "阿里云 Fun-ASR"
    SolAsrProvider.DEEPGRAM_NOVA3 -> "Deepgram Nova-3"
    SolAsrProvider.DOUBAO_STREAMING -> "豆包流式"
    SolAsrProvider.CUSTOM_OPENAI_COMPAT -> "自定义兼容"
    SolAsrProvider.SYSTEM_NATIVE -> "手机系统识别"
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun OrbitSettingsRealtimeVoiceSheet(
    palette: OrbitPalette,
    app: SolNextApp,
    onDismiss: () -> Unit,
) {
    LaunchedEffect(app) {
        SolDynamicIslandPrefs.hydrate(app)
        withContext(Dispatchers.IO) {
            SolSenseVoiceModelManager.refreshStatus(app)
        }
    }

    val svStatus by SolSenseVoiceModelManager.status.collectAsState()
    val cfg by app.realtimeVoicePrefs.state.collectAsState()
    val petState by app.starPet.state.collectAsState()
    val dynamicIslandEnabled by SolDynamicIslandPrefs.enabledFlow.collectAsState()

    var customHotwords by remember { mutableStateOf(SolAsrHotwordCorrector.getHotwords(app)) }
    var hotwordDraft by remember { mutableStateOf("") }

    var selectedAsrProvider by remember(cfg.asrProvider) { mutableStateOf(cfg.asrProvider) }
    var asrKeyDraft by remember(cfg.asrApiKey) { mutableStateOf(cfg.asrApiKey) }
    var asrUrlDraft by remember(cfg.asrBaseUrl, cfg.asrProvider) {
        mutableStateOf(cfg.asrBaseUrl.ifBlank { cfg.asrProvider.defaultEndpoint })
    }
    var asrModelDraft by remember(cfg.asrModel, cfg.asrProvider) {
        mutableStateOf(cfg.asrModel.ifBlank { cfg.asrProvider.defaultModel })
    }
    var showAsrKey by remember { mutableStateOf(false) }

    var selectedTtsProvider by remember(cfg.cloudTtsProvider) {
        mutableStateOf(
            if (cfg.cloudTtsProvider == SolTtsProvider.SYSTEM_BUILTIN) {
                SolTtsProvider.OPENAI_COMPAT_TTS
            } else {
                cfg.cloudTtsProvider
            },
        )
    }
    var ttsUrlDraft by remember(cfg.cloudTtsBaseUrl) { mutableStateOf(cfg.cloudTtsBaseUrl) }
    var ttsKeyDraft by remember(cfg.cloudTtsApiKey) { mutableStateOf(cfg.cloudTtsApiKey) }
    var ttsModelDraft by remember(cfg.cloudTtsModel) { mutableStateOf(cfg.cloudTtsModel) }
    var ttsVoiceDraft by remember(cfg.cloudTtsVoice) { mutableStateOf(cfg.cloudTtsVoice) }
    var showTtsKey by remember { mutableStateOf(false) }

    var advancedRtExpanded by remember { mutableStateOf(false) }
    var selectedProto by remember(cfg.protocol) { mutableStateOf(cfg.protocol) }
    var endpointDraft by remember(cfg.wsEndpoint) { mutableStateOf(cfg.wsEndpoint) }
    var apiKeyDraft by remember(cfg.apiKey) { mutableStateOf(cfg.apiKey) }
    var showApiKey by remember { mutableStateOf(false) }
    var appIdDraft by remember(cfg.volcAppId) { mutableStateOf(cfg.volcAppId) }
    var modelDraft by remember(cfg.model) { mutableStateOf(cfg.model) }
    var voiceDraft by remember(cfg.voice) { mutableStateOf(cfg.voice) }

    var statusTip by remember { mutableStateOf<String?>(null) }
    var statusTipIsError by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = palette.sheetBg,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 10.dp)
                .testTag("orbit-realtime-voice-studio-sheet"),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "语音识别与实时语音工坊",
                    style = SolType.Title.copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                )
                Text(
                    text = "端侧离线语音识别 · 云端顶配 BYOK ASR · 手机内置自然 TTS · 3D 伴生联动",
                    style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                    color = palette.ink3,
                )
            }

            if (statusTip != null) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (statusTipIsError) palette.redSoft else palette.greenSoft,
                    border = BorderStroke(
                        0.75.dp,
                        if (statusTipIsError) palette.red.copy(alpha = 0.35f) else palette.green.copy(alpha = 0.35f),
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = statusTip!!,
                        style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                        color = if (statusTipIsError) palette.red else palette.green,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }

            // ── Card 1: 端侧最强 ASR · SenseVoice-Small Pro ─────────────────────────
            val svReady = svStatus is SenseVoiceModelStatus.READY
            val svError = svStatus as? SenseVoiceModelStatus.ERROR
            Sol3DSpatialCard(
                shape = RoundedCornerShape(22.dp),
                containerColor = palette.surface,
                borderColor = if (svReady) palette.green.copy(alpha = 0.40f) else palette.border,
                isDark = palette.isDark,
                accentTint = if (svReady) palette.green else palette.blue,
                elevation = if (palette.isDark) 6.dp else 9.dp,
                contentPadding = PaddingValues(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("orbit-sensevoice-pro-card"),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Sol3DSculptedIconBadge(
                            size = 40.dp,
                            tint = if (svReady) palette.green else palette.blue,
                            isDark = palette.isDark,
                            cornerRadius = 12.dp,
                        ) {
                            OrbitIcon(
                                kind = OrbitIconKind.MIC,
                                tint = if (svReady) palette.green else palette.blue,
                                size = 20.dp,
                            )
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "端侧神经语音识别",
                                style = SolType.BodyStrong.copy(fontSize = 15.5.sp),
                                color = palette.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "Rust 自研声学前端 · 零三方壳",
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = palette.ink3,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        val (svBadgeText, svBadgeFg, svBadgeBg) = when (val st = svStatus) {
                            is SenseVoiceModelStatus.READY -> Triple("已就绪 · Rust 前端", palette.green, palette.greenSoft)
                            is SenseVoiceModelStatus.DOWNLOADING -> Triple(
                                "下载中 ${(st.progress * 100f).toInt().coerceIn(0, 100)}%",
                                palette.onBlueContainer,
                                palette.blueContainer,
                            )
                            is SenseVoiceModelStatus.VERIFYING -> Triple("SHA-256 校验中", palette.amber, palette.amberSoft)
                            is SenseVoiceModelStatus.ERROR -> Triple("下载中断", palette.red, palette.redSoft)
                            else -> Triple("未下载 · 228MB", palette.ink2, palette.surfaceHigh)
                        }
                        Text(
                            text = svBadgeText,
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                            color = svBadgeFg,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .background(svBadgeBg)
                                .padding(horizontal = 9.dp, vertical = 4.dp),
                        )
                    }

                    Text(
                        text = "Rust 1.49ms Fbank + 降噪 AGC + 伪流式 + 热词纠偏 + 情绪联动 3D 宠",
                        style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                        color = palette.ink2,
                    )

                    when (val st = svStatus) {
                        is SenseVoiceModelStatus.DOWNLOADING -> {
                            val animProgress by animateFloatAsState(
                                targetValue = st.progress.coerceIn(0f, 1f),
                                animationSpec = tween(180),
                                label = "sv_dl_progress",
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(8.dp)
                                        .clip(SolShapes.Pill)
                                        .background(palette.surfaceHigh),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth(animProgress.coerceAtLeast(0.02f))
                                            .height(8.dp)
                                            .clip(SolShapes.Pill)
                                            .background(
                                                Brush.horizontalGradient(
                                                    listOf(palette.blue, OrbitBrandColors.Cyan),
                                                ),
                                            ),
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    val speedMBs = (st.speedMbps / 8f).coerceAtLeast(0f)
                                    Text(
                                        text = String.format(
                                            Locale.US,
                                            "%.1f MB / %.1f MB · %.1f MB/s",
                                            st.downloadedMb,
                                            st.totalMb,
                                            speedMBs,
                                        ),
                                        style = SolType.Micro.copy(
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            fontFeatureSettings = "tnum",
                                        ),
                                        color = palette.blue,
                                    )
                                    Text(
                                        text = st.activeMirror,
                                        style = SolType.Micro.copy(fontSize = 12.sp),
                                        color = palette.ink3,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Sol3DFloatingPill(
                                    onClick = {
                                        SolSenseVoiceModelManager.cancelDownload()
                                        statusTipIsError = false
                                        statusTip = "已暂停下载（保留断点缓存，下次点击可续传）"
                                    },
                                    containerColor = palette.surfaceHigh,
                                    contentColor = palette.ink,
                                    isDark = palette.isDark,
                                    extruded = false,
                                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("orbit-sensevoice-cancel-btn"),
                                ) {
                                    Text(
                                        text = "取消下载（保留断点）",
                                        style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                                    )
                                }
                            }
                        }

                        is SenseVoiceModelStatus.VERIFYING -> {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                LinearProgressIndicator(
                                    color = palette.blue,
                                    trackColor = palette.surfaceHigh,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(SolShapes.Pill),
                                )
                                Text(
                                    text = "正在执行 SHA-256 模型完整性校验，请稍候…",
                                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                    color = palette.ink2,
                                )
                            }
                        }

                        is SenseVoiceModelStatus.READY -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "✓ 已本地部署（228.5 MB）· 断网可秒级识别",
                                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                    color = palette.green,
                                    modifier = Modifier.weight(1f),
                                )
                                Sol3DFloatingPill(
                                    onClick = {
                                        SolSenseVoiceModelManager.deleteModel(app)
                                        statusTipIsError = false
                                        statusTip = "已删除端侧离线语音模型并释放约 228.5 MB 存储空间"
                                    },
                                    containerColor = palette.redSoft,
                                    contentColor = palette.red,
                                    isDark = palette.isDark,
                                    extruded = false,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 7.dp),
                                    modifier = Modifier.testTag("orbit-sensevoice-delete-btn"),
                                ) {
                                    Text(
                                        text = "删除释放空间",
                                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                        }

                        else -> {
                            if (svError != null) {
                                Text(
                                    text = "上次下载异常：${svError.message}（点击下方可从断点续传）",
                                    style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                                    color = palette.red,
                                )
                            }
                            Sol3DFloatingPill(
                                onClick = {
                                    statusTip = null
                                    app.appScope.launch {
                                        SolSenseVoiceModelManager.downloadModel(app)
                                    }
                                },
                                containerColor = palette.blue,
                                contentColor = palette.onBlue,
                                isDark = palette.isDark,
                                extruded = true,
                                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 13.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("orbit-sensevoice-download-btn"),
                            ) {
                                Text(
                                    text = if (svError != null) "断点续传端侧强识别模型（国内高速）" else "下载端侧强识别模型（国内高速）",
                                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    HorizontalDivider(thickness = 0.5.dp, color = palette.hairline)

                    // 自定义识别热词
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "自定义识别热词",
                            style = SolType.BodyStrong.copy(fontSize = 14.sp),
                            color = palette.ink,
                        )
                        Text(
                            text = "支持专有名词、同事人名或「标准词=常见误识」格式，端侧识别后自动实时纠偏。",
                            style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                            color = palette.ink3,
                        )
                        if (customHotwords.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                customHotwords.forEach { hw ->
                                    Surface(
                                        onClick = {
                                            SolAsrHotwordCorrector.removeHotword(app, hw)
                                            customHotwords = SolAsrHotwordCorrector.getHotwords(app)
                                            statusTipIsError = false
                                            statusTip = "已移除识别热词「$hw」"
                                        },
                                        shape = SolShapes.Pill,
                                        color = palette.blueContainer.copy(alpha = 0.65f),
                                        border = BorderStroke(0.75.dp, palette.blue.copy(alpha = 0.30f)),
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(start = 11.dp, end = 8.dp, top = 5.dp, bottom = 5.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        ) {
                                            Text(
                                                text = hw,
                                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                                color = palette.onBlueContainer,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            OrbitIcon(OrbitIconKind.CLOSE, palette.onBlueContainer.copy(alpha = 0.78f), 11.dp)
                                        }
                                    }
                                }
                            }
                        } else {
                            Text(
                                text = "已内置 Sol Next、灵狐朔、云豚悠、DeepSeek 等领域热词，可随时追加你的专属词汇。",
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = palette.ink3,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = hotwordDraft,
                                onValueChange = { hotwordDraft = it.take(64) },
                                placeholder = { Text("输入人名或专有名词", fontSize = 13.sp) },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("orbit-asr-hotword-input"),
                            )
                            Sol3DFloatingPill(
                                onClick = {
                                    val clean = hotwordDraft.trim()
                                    if (clean.isNotEmpty() && SolAsrHotwordCorrector.addHotword(app, clean)) {
                                        customHotwords = SolAsrHotwordCorrector.getHotwords(app)
                                        hotwordDraft = ""
                                        statusTipIsError = false
                                        statusTip = "✓ 已添加识别热词「$clean」"
                                    }
                                },
                                enabled = hotwordDraft.isNotBlank(),
                                containerColor = palette.blueContainer,
                                contentColor = palette.onBlueContainer,
                                isDark = palette.isDark,
                                extruded = false,
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
                                modifier = Modifier.testTag("orbit-asr-hotword-add-btn"),
                            ) {
                                Text(
                                    text = "+ 添加热词",
                                    style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }

            // ── Card 2: 云端顶配 BYOK ASR（可选 · 系统识别自动兜底）────────────────────
            Sol3DSpatialCard(
                shape = RoundedCornerShape(22.dp),
                containerColor = palette.surface,
                borderColor = palette.border,
                isDark = palette.isDark,
                accentTint = if (cfg.hasCloudAsrConfigured) palette.blue else Color.Unspecified,
                elevation = if (palette.isDark) 5.dp else 8.dp,
                contentPadding = PaddingValues(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("orbit-cloud-asr-card"),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Sol3DSculptedIconBadge(
                            size = 38.dp,
                            tint = palette.blue,
                            isDark = palette.isDark,
                            cornerRadius = 12.dp,
                        ) {
                            OrbitIcon(OrbitIconKind.LAYERS, palette.blue, 19.dp)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "云端顶配 BYOK ASR",
                                style = SolType.BodyStrong.copy(fontSize = 15.5.sp),
                                color = palette.ink,
                            )
                            Text(
                                text = "可选接入 · 无密钥或弱网时系统识别自动兜底",
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = palette.ink3,
                            )
                        }
                        Text(
                            text = if (cfg.hasCloudAsrConfigured) "已配置 ✓" else "系统兜底",
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                            color = if (cfg.hasCloudAsrConfigured) palette.green else palette.ink2,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .background(if (cfg.hasCloudAsrConfigured) palette.greenSoft else palette.surfaceHigh)
                                .padding(horizontal = 9.dp, vertical = 4.dp),
                        )
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SolAsrProvider.entries.forEach { provider ->
                            val selected = selectedAsrProvider == provider
                            Surface(
                                onClick = {
                                    selectedAsrProvider = provider
                                    if (provider != SolAsrProvider.SYSTEM_NATIVE) {
                                        asrUrlDraft = if (cfg.asrProvider == provider && cfg.asrBaseUrl.isNotBlank()) {
                                            cfg.asrBaseUrl
                                        } else {
                                            provider.defaultEndpoint
                                        }
                                        asrModelDraft = if (cfg.asrProvider == provider && cfg.asrModel.isNotBlank()) {
                                            cfg.asrModel
                                        } else {
                                            provider.defaultModel
                                        }
                                    }
                                },
                                shape = SolShapes.Pill,
                                color = if (selected) palette.blue else palette.surfaceHigh.copy(alpha = 0.72f),
                                border = if (selected) {
                                    BorderStroke(
                                        0.85.dp,
                                        sol3DFresnelRimBrush(isDark = palette.isDark, borderColor = palette.blue, accentTint = palette.blue, emphasized = true),
                                    )
                                } else {
                                    BorderStroke(0.85.dp, palette.border)
                                },
                            ) {
                                Text(
                                    text = asrProviderShortLabel(provider),
                                    style = SolType.Micro.copy(
                                        fontSize = 12.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    ),
                                    color = if (selected) palette.onBlue else palette.ink,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 13.dp, vertical = 8.dp),
                                )
                            }
                        }
                    }

                    Text(
                        text = selectedAsrProvider.subtitleZh,
                        style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                        color = palette.ink3,
                    )

                    if (selectedAsrProvider == SolAsrProvider.SYSTEM_NATIVE) {
                        if (cfg.hasCloudAsrConfigured) {
                            Sol3DFloatingPill(
                                onClick = {
                                    app.realtimeVoicePrefs.saveCloudAsr(
                                        provider = SolAsrProvider.SYSTEM_NATIVE,
                                        apiKey = "",
                                    )
                                    asrKeyDraft = ""
                                    statusTipIsError = false
                                    statusTip = "✓ 已切回手机系统内置语音识别（免 API Key）"
                                },
                                containerColor = palette.blueContainer,
                                contentColor = palette.onBlueContainer,
                                isDark = palette.isDark,
                                extruded = false,
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 11.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("切换为手机系统识别（免 Key）", style = SolType.BodyStrong.copy(fontSize = 13.5.sp))
                            }
                        } else {
                            Text(
                                text = "✓ 当前默认使用手机系统内置识别，无需任何云端密钥",
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                color = palette.green,
                            )
                        }
                    } else {
                        OutlinedTextField(
                            value = asrKeyDraft,
                            onValueChange = { asrKeyDraft = it },
                            label = { Text("API Key（Android Keystore 硬件加密）") },
                            singleLine = true,
                            visualTransformation = if (showAsrKey) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                TextButton(onClick = { showAsrKey = !showAsrKey }) {
                                    Text(if (showAsrKey) "隐藏" else "显示", fontSize = 12.sp, color = palette.blue)
                                }
                            },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = asrUrlDraft,
                            onValueChange = { asrUrlDraft = it },
                            label = { Text("Base URL / 转写接口地址") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = asrModelDraft,
                            onValueChange = { asrModelDraft = it },
                            label = { Text("ASR 模型 ID") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Sol3DFloatingPill(
                                onClick = {
                                    val ok = app.realtimeVoicePrefs.saveCloudAsr(
                                        provider = selectedAsrProvider,
                                        apiKey = asrKeyDraft,
                                        baseUrl = asrUrlDraft,
                                        model = asrModelDraft,
                                    )
                                    statusTipIsError = !ok
                                    statusTip = if (ok) {
                                        "✓ 已硬件加密保存云端 ASR：${asrProviderShortLabel(selectedAsrProvider)}"
                                    } else {
                                        "请填写有效的接口地址与 API Key"
                                    }
                                },
                                containerColor = palette.blue,
                                contentColor = palette.onBlue,
                                isDark = palette.isDark,
                                extruded = true,
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("orbit-cloud-asr-save-btn"),
                            ) {
                                Text("保存云端 ASR", style = SolType.BodyStrong.copy(fontSize = 14.sp))
                            }
                            if (cfg.hasCloudAsrConfigured) {
                                Sol3DFloatingPill(
                                    onClick = {
                                        app.realtimeVoicePrefs.clearCloudAsr()
                                        selectedAsrProvider = SolAsrProvider.SYSTEM_NATIVE
                                        asrKeyDraft = ""
                                        statusTipIsError = false
                                        statusTip = "已清除云端 ASR 密钥，自动使用端侧与系统识别"
                                    },
                                    containerColor = palette.surfaceHigh,
                                    contentColor = palette.ink2,
                                    isDark = palette.isDark,
                                    extruded = false,
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                                ) {
                                    Text("清除", style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold))
                                }
                            }
                        }
                    }
                }
            }

            // ── Card 3: 语音播报 TTS（默认手机内置自然音色）──────────────────────────
            Sol3DSpatialCard(
                shape = RoundedCornerShape(22.dp),
                containerColor = palette.surface,
                borderColor = palette.border,
                isDark = palette.isDark,
                accentTint = palette.green,
                elevation = if (palette.isDark) 5.dp else 8.dp,
                contentPadding = PaddingValues(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("orbit-tts-studio-card"),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Sol3DSculptedIconBadge(
                            size = 38.dp,
                            tint = palette.green,
                            isDark = palette.isDark,
                            cornerRadius = 12.dp,
                        ) {
                            OrbitIcon(OrbitIconKind.SPEAKER, palette.green, 19.dp)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "语音播报 TTS",
                                style = SolType.BodyStrong.copy(fontSize = 15.5.sp),
                                color = palette.ink,
                            )
                            Text(
                                text = "默认：手机内置系统自然 TTS（0 体积 · 零延迟）",
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = palette.green,
                            )
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("播报语速", style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium), color = palette.ink2)
                            Text(
                                text = String.format(Locale.US, "%.2f×", cfg.ttsSpeechRate),
                                style = SolType.Micro.copy(
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFeatureSettings = "tnum",
                                ),
                                color = palette.blue,
                            )
                        }
                        Slider(
                            value = cfg.ttsSpeechRate,
                            onValueChange = { app.realtimeVoicePrefs.setTtsSpeechRate(it) },
                            valueRange = 0.6f..1.8f,
                            steps = 11,
                        )
                    }

                    HorizontalDivider(thickness = 0.5.dp, color = palette.hairline)

                    OrbitSwitchRow(
                        palette = palette,
                        title = "启用云端拟真 BYOK TTS",
                        subtitle = "可选开启 OpenAI / CosyVoice / 豆包云端高拟真合成；断网自动回退手机内置 TTS",
                        checked = cfg.cloudTtsEnabled,
                        onCheckedChange = { enabled ->
                            app.realtimeVoicePrefs.setCloudTtsEnabled(enabled)
                            statusTipIsError = false
                            statusTip = if (enabled) {
                                "已展开云端拟真 BYOK TTS 配置（填写并保存后立即生效）"
                            } else {
                                "已切回手机内置系统自然 TTS（0 体积 · 零延迟）"
                            }
                        },
                    )

                    AnimatedVisibility(visible = cfg.cloudTtsEnabled) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                listOf(
                                    SolTtsProvider.OPENAI_COMPAT_TTS to "OpenAI / CosyVoice 兼容",
                                    SolTtsProvider.DOUBAO_TTS to "豆包 / 火山 TTS",
                                ).forEach { (prov, label) ->
                                    val selected = selectedTtsProvider == prov
                                    Surface(
                                        onClick = { selectedTtsProvider = prov },
                                        shape = SolShapes.Pill,
                                        color = if (selected) palette.blueContainer else palette.surfaceHigh,
                                        border = BorderStroke(
                                            0.85.dp,
                                            if (selected) palette.blue else palette.border,
                                        ),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text(
                                            text = label,
                                            style = SolType.Micro.copy(
                                                fontSize = 12.sp,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            ),
                                            color = if (selected) palette.onBlueContainer else palette.ink2,
                                            textAlign = TextAlign.Center,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                                        )
                                    }
                                }
                            }
                            OutlinedTextField(
                                value = ttsUrlDraft,
                                onValueChange = { ttsUrlDraft = it },
                                label = { Text("Base URL (https://.../v1)") },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = ttsKeyDraft,
                                onValueChange = { ttsKeyDraft = it },
                                label = { Text("API Key（本地硬件加密）") },
                                singleLine = true,
                                visualTransformation = if (showTtsKey) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    TextButton(onClick = { showTtsKey = !showTtsKey }) {
                                        Text(if (showTtsKey) "隐藏" else "显示", fontSize = 12.sp, color = palette.blue)
                                    }
                                },
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = ttsModelDraft,
                                    onValueChange = { ttsModelDraft = it },
                                    label = { Text("Model") },
                                    singleLine = true,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedTextField(
                                    value = ttsVoiceDraft,
                                    onValueChange = { ttsVoiceDraft = it },
                                    label = { Text("Voice 音色") },
                                    singleLine = true,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Sol3DFloatingPill(
                                    onClick = {
                                        val ok = app.realtimeVoicePrefs.saveCloudTts(
                                            provider = selectedTtsProvider,
                                            baseUrl = ttsUrlDraft,
                                            apiKey = ttsKeyDraft,
                                            model = ttsModelDraft,
                                            voice = ttsVoiceDraft,
                                            enabled = true,
                                        )
                                        statusTipIsError = !ok
                                        statusTip = if (ok) "✓ 已加密保存并启用云端拟真 BYOK TTS" else "请填写有效的 Base URL 与 API Key"
                                    },
                                    containerColor = palette.blue,
                                    contentColor = palette.onBlue,
                                    isDark = palette.isDark,
                                    extruded = true,
                                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("orbit-cloud-tts-save-btn"),
                                ) {
                                    Text("保存云端 TTS", style = SolType.BodyStrong.copy(fontSize = 14.sp))
                                }
                                Sol3DFloatingPill(
                                    onClick = {
                                        app.realtimeVoicePrefs.clearCloudTts()
                                        ttsKeyDraft = ""
                                        statusTipIsError = false
                                        statusTip = "已恢复手机内置自然 TTS"
                                    },
                                    containerColor = palette.surfaceHigh,
                                    contentColor = palette.ink2,
                                    isDark = palette.isDark,
                                    extruded = false,
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                                ) {
                                    Text("恢复默认", style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold))
                                }
                            }
                        }
                    }
                }
            }

            // ── Card 4: 3D 活体宠物 · 灵动岛与悬浮窗控制 ─────────────────────────────
            Sol3DSpatialCard(
                shape = RoundedCornerShape(22.dp),
                containerColor = palette.surface,
                borderColor = palette.border,
                isDark = palette.isDark,
                accentTint = Color(petState.skin.accentHex),
                elevation = if (palette.isDark) 5.dp else 8.dp,
                contentPadding = PaddingValues(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("orbit-3d-pet-controls-card"),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Sol3DSculptedIconBadge(
                            size = 38.dp,
                            tint = Color(petState.skin.accentHex),
                            isDark = palette.isDark,
                            cornerRadius = 12.dp,
                        ) {
                            OrbitIcon(OrbitIconKind.GEM, Color(petState.skin.accentHex), 19.dp)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "3D 活体宠物 · 灵动岛与悬浮窗控制",
                                style = SolType.BodyStrong.copy(fontSize = 15.5.sp),
                                color = palette.ink,
                            )
                            Text(
                                text = "当前陪伴：${petState.skin.labelZh} · 语音情绪实时同步动作",
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = palette.ink3,
                            )
                        }
                    }

                    OrbitSwitchRow(
                        palette = palette,
                        title = "顶部 3D 灵动岛（宠物来回踱步）",
                        subtitle = "顶部胶囊展示 3D 宠物来回踱步、语音情绪互动与任务实时动态",
                        checked = dynamicIslandEnabled,
                        onCheckedChange = { enabled ->
                            SolDynamicIslandPrefs.setEnabled(app, enabled)
                            statusTipIsError = false
                            statusTip = if (enabled) "✓ 已开启顶部 3D 灵动岛" else "已关闭顶部 3D 灵动岛"
                        },
                    )

                    HorizontalDivider(thickness = 0.5.dp, color = palette.hairline)

                    OrbitSwitchRow(
                        palette = palette,
                        title = "全局 3D 宠物悬浮窗（可随时关闭）",
                        subtitle = "跨应用悬浮伴生宠物，关闭后立即隐藏且不占后台资源",
                        checked = petState.floatingPetEnabled,
                        onCheckedChange = { enabled ->
                            app.starPet.setFloatingPetEnabled(enabled)
                            statusTipIsError = false
                            statusTip = if (enabled) "✓ 已开启全局 3D 宠物悬浮窗" else "已关闭全局 3D 宠物悬浮窗"
                        },
                    )
                }
            }

            // ── Optional Advanced: 全双工实时语音 WebSocket ─────────────────────────
            Sol3DSpatialCard(
                shape = RoundedCornerShape(22.dp),
                containerColor = palette.surface,
                borderColor = palette.border,
                isDark = palette.isDark,
                elevation = if (palette.isDark) 4.dp else 6.dp,
                contentPadding = PaddingValues(18.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { advancedRtExpanded = !advancedRtExpanded },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "全双工实时语音 WebSocket（高级可选）",
                                style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                color = palette.ink,
                            )
                            Text(
                                text = if (cfg.customRealtimeConfigured) {
                                    "已配置直连通道（${cfg.model}）· 点击展开管理"
                                } else {
                                    "可选直连 OpenAI Realtime / 通义千问 Omni / 豆包全双工"
                                },
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = palette.ink3,
                            )
                        }
                        OrbitIcon(
                            kind = if (advancedRtExpanded) OrbitIconKind.CHEVRON_UP else OrbitIconKind.CHEVRON_DOWN,
                            tint = palette.ink2,
                            size = 16.dp,
                        )
                    }

                    AnimatedVisibility(visible = advancedRtExpanded) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                ai.sol.next.voice.SolRealtimeVoiceConfig.PRESETS.forEach { preset ->
                                    val selected = endpointDraft.equals(preset.endpoint, ignoreCase = true)
                                    Surface(
                                        onClick = {
                                            selectedProto = preset.protocol
                                            endpointDraft = preset.endpoint
                                            modelDraft = preset.model
                                            voiceDraft = preset.voice
                                        },
                                        shape = SolShapes.Pill,
                                        color = if (selected) palette.blueContainer else palette.surfaceHigh,
                                        border = BorderStroke(0.75.dp, if (selected) palette.blue else palette.border),
                                    ) {
                                        Text(
                                            text = preset.label,
                                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                            color = if (selected) palette.onBlueContainer else palette.ink2,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                        )
                                    }
                                }
                            }
                            OutlinedTextField(
                                value = endpointDraft,
                                onValueChange = { endpointDraft = it },
                                label = { Text("WebSocket 端点 (wss://...)") },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            if (selectedProto == ai.sol.next.calls.CallVoiceProtocol.VOLC_DUPLEX) {
                                OutlinedTextField(
                                    value = appIdDraft,
                                    onValueChange = { appIdDraft = it },
                                    label = { Text("火山引擎 AppID") },
                                    singleLine = true,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            OutlinedTextField(
                                value = apiKeyDraft,
                                onValueChange = { apiKeyDraft = it },
                                label = {
                                    Text(
                                        if (selectedProto == ai.sol.next.calls.CallVoiceProtocol.VOLC_DUPLEX) {
                                            "Access Key"
                                        } else {
                                            "API Key (sk-...)"
                                        },
                                    )
                                },
                                singleLine = true,
                                visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    TextButton(onClick = { showApiKey = !showApiKey }) {
                                        Text(if (showApiKey) "隐藏" else "显示", fontSize = 12.sp, color = palette.blue)
                                    }
                                },
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = modelDraft,
                                    onValueChange = { modelDraft = it },
                                    label = { Text("实时模型名") },
                                    singleLine = true,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedTextField(
                                    value = voiceDraft,
                                    onValueChange = { voiceDraft = it },
                                    label = { Text("音色 / Speaker") },
                                    singleLine = true,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Sol3DFloatingPill(
                                    onClick = {
                                        val ok = app.realtimeVoicePrefs.saveCustomRealtimeApi(
                                            protocol = selectedProto,
                                            wsEndpoint = endpointDraft,
                                            apiKey = apiKeyDraft,
                                            model = modelDraft,
                                            voice = voiceDraft,
                                            volcAppId = appIdDraft,
                                            activateCustomMode = true,
                                        )
                                        statusTipIsError = !ok
                                        statusTip = if (ok) "✓ 已加密保存并启用全双工实时语音服务" else "请检查 wss:// 地址与密钥格式后再保存"
                                    },
                                    containerColor = palette.blue,
                                    contentColor = palette.onBlue,
                                    isDark = palette.isDark,
                                    extruded = true,
                                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("保存并启用", style = SolType.BodyStrong.copy(fontSize = 14.sp))
                                }
                                if (cfg.customRealtimeConfigured) {
                                    Sol3DFloatingPill(
                                        onClick = {
                                            app.realtimeVoicePrefs.clearCustomRealtimeApi()
                                            apiKeyDraft = ""
                                            statusTipIsError = false
                                            statusTip = "已清除全双工实时语音配置，切回智能优选"
                                        },
                                        containerColor = palette.surfaceHigh,
                                        contentColor = palette.ink2,
                                        isDark = palette.isDark,
                                        extruded = false,
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                                    ) {
                                        Text("清除", style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold))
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OrbitSettingsDefaultAssistantSheet(
    palette: OrbitPalette,
    app: SolNextApp,
    isDefaultAssistant: Boolean,
    onDismiss: () -> Unit,
) {
    val selectedAction by app.defaultAssistant.preferredAction.collectAsState()
    val ctx = LocalContext.current
    var localDefaultHeld by remember(isDefaultAssistant) { mutableStateOf(isDefaultAssistant) }

    val roleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        val nowDefault = app.defaultAssistant.isSystemDefaultAssistant()
        localDefaultHeld = nowDefault
        if (!nowDefault) {
            runCatching {
                ctx.startActivity(app.defaultAssistant.buildFallbackAssistantSettingsIntent())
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
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "系统默认数字助手设置",
                style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Medium),
                color = palette.ink,
            )
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = if (localDefaultHeld) palette.greenSoft else palette.surface,
                border = BorderStroke(0.8.dp, if (localDefaultHeld) palette.green.copy(alpha = 0.4f) else palette.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (localDefaultHeld) "✓ Sol Next 已是系统默认数字助手" else "将 Sol Next 设为系统默认数字助手",
                        style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                        color = if (localDefaultHeld) palette.green else palette.ink,
                    )
                    Text(
                        text = "设置后，在任意界面长按电源键、从屏幕底角上滑或按耳机语音键，都能全局秒唤 Sol Next 与 3D 活体伴生伙伴。",
                        style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                        color = palette.ink2,
                    )
                    Button(
                        onClick = {
                            val roleIntent = app.defaultAssistant.buildRoleRequestIntent()
                            if (roleIntent != null) {
                                runCatching { roleLauncher.launch(roleIntent) }.onFailure {
                                    runCatching {
                                        ctx.startActivity(app.defaultAssistant.buildFallbackAssistantSettingsIntent())
                                    }
                                }
                            } else {
                                runCatching {
                                    ctx.startActivity(app.defaultAssistant.buildFallbackAssistantSettingsIntent())
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (localDefaultHeld) "前往系统更改默认助手" else "一键设为系统默认助手")
                    }
                }
            }

            Text("自选默认助手唤起动作", style = SolType.BodyStrong.copy(fontSize = 13.5.sp), color = palette.ink)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ai.sol.next.os.SolDefaultAssistAction.entries.forEach { act ->
                    val active = selectedAction == act
                    Surface(
                        onClick = { app.defaultAssistant.setPreferredAction(act) },
                        shape = RoundedCornerShape(16.dp),
                        color = if (active) palette.blueContainer else palette.surface,
                        border = BorderStroke(if (active) 1.5.dp else 0.75.dp, if (active) palette.blue else palette.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                text = act.labelZh + if (active) "  ✓" else "",
                                style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                color = if (active) palette.onBlueContainer else palette.ink,
                            )
                            Text(
                                text = act.descZh,
                                style = SolType.Micro.copy(fontSize = 11.5.sp),
                                color = if (active) palette.onBlueContainer.copy(alpha = 0.85f) else palette.ink2,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
        }
    }
}
