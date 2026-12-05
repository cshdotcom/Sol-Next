/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.canvas.v8.SolHomeTaskPill
import ai.sol.next.canvas.v8.SolOrbitLogoMark
import ai.sol.next.canvas.v8.SolVirtualScreenStatus
import ai.sol.next.canvas.v8.dawnPressable
import ai.sol.next.core.chat.SolConversationStore
import ai.sol.next.core.ui.SolGenerativeUiSpec
import ai.sol.next.i18n.solTr
import ai.sol.next.os.SolOtaManager
import ai.sol.next.personal.SolAgentPersonaStore
import ai.sol.next.session.SolSessionHub
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import ai.sol.next.voice.SolLiveVoiceEngine
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Sol Next Flagship Main Conversation & Task Execution Screen:
 * - Top bar: `[=]  Sol Next 公益体验 / 自定义模型 ⌄    [✎] [3D Spirit Fox Logo]` with anchored Model Dropdown
 * - Serene centered welcome hero (`SolOrbitLogoMark` + bold greeting + 2x2 hairline starter cards)
 * - Bottom luminous sky-blue (`对话`) / periwinkle-indigo (`任务`) studio atmospheric glow
 * - Centered `对话 | 任务` floating capsule toggle + 1-tap Virtual Screen status pill directly above the composer
 * - Built-in supercharged realtime voice (`边语音边执行任务` + full-screen voice stage)
 */
@Composable
fun SolOrbitMainScreen(
    isDark: Boolean,
    mode: SolOrbitMode,
    onSelectMode: (SolOrbitMode) -> Unit,
    activeModelName: String,
    activeProfileId: String,
    customProfiles: List<SolSettingsStore.CustomModelProfile>,
    deepseekEffort: String,
    currentAccount: ai.sol.next.auth.SolAccountAuthManager.SolUserAccount? = null,
    activeThreadId: String = "",
    otaState: SolOtaManager.OtaState,
    taskPill: SolHomeTaskPill?,
    persistedTurns: List<SolConversationStore.PersistedTurn>,
    liveTurn: SolSessionHub.LiveTurn?,
    chatTurn: SolSessionHub.LiveTurn?,
    richGenUi: Map<String, SolGenerativeUiSpec>,
    virtualScreen: SolVirtualScreenStatus,
    virtualFrameFlow: StateFlow<Bitmap?>,
    showInlineVirtualCard: Boolean = false,
    activeAgent: SolAgentPersonaStore.SolAgentPersona? = null,
    agents: List<SolAgentPersonaStore.SolAgentPersona> = emptyList(),
    onSelectAgent: (String?) -> Unit = {},
    attachedImage: Bitmap? = null,
    attachedImageBusy: Boolean = false,
    attachedFileName: String? = null,
    attachedFileSizeLabel: String? = null,
    onRemoveAttachedImage: () -> Unit = {},
    onRemoveAttachedFile: () -> Unit = {},
    voiceState: SolLiveVoiceEngine.VoiceState,
    micAmplitudeFlow: StateFlow<Float>,
    aiAmplitudeFlow: StateFlow<Float>,
    micMuted: Boolean,
    onOpenDrawer: () -> Unit,
    onNewChat: () -> Unit,
    onOpenAccount: () -> Unit,
    onOpenReportArchive: () -> Unit,
    onSelectProfile: (String) -> Unit,
    onDeleteCustomProfile: (String) -> Unit,
    onRequestAddCustomModel: () -> Unit,
    onOpenModelSettings: () -> Unit,
    onSelectQuickEffort: (String) -> Unit,
    onQuickSwitchModelId: (profileId: String, newModelId: String) -> Unit = { _, _ -> },
    onEditCustomProfile: (SolSettingsStore.CustomModelProfile) -> Unit = {},
    trialRemainingLabel: String = "",
    onOpenTrialCredit: () -> Unit = {},
    onOpenPlusMenu: () -> Unit,
    onTriggerOtaUpgrade: () -> Unit,
    onDismissOtaBanner: () -> Unit,
    onSubmitChat: (String) -> Unit,
    onSubmitTask: (String) -> Unit,
    onStopCurrent: () -> Unit,
    onOpenVirtualPhoneOverlay: () -> Unit,
    onBringVirtualToMain: () -> Unit,
    onCloseVirtualDisplay: () -> Unit,
    starPetState: ai.sol.next.pet.StarPetState? = null,
    onOpenStarPet: () -> Unit = {},
    onPetHead: () -> String = { "喵~ 心情变更好啦 ✦" },
    onFeedPet: () -> String = { "星尘小零食真好吃 ✦" },
    onOpenSuperHub: () -> Unit = {},
    runningParallelCount: Int = 0,
    onOpenParallelTasks: () -> Unit = {},
    onOpenDesktopCli: () -> Unit = {},
    onOpenKnowledgeVault: () -> Unit = {},
    onOpenThemeStudio: () -> Unit = {},
    nowPlayingTitle: String? = null,
    nowPlayingActive: Boolean = false,
    onToggleMusicPlayPause: () -> Unit = {},
    onNextMusicTrack: () -> Unit = {},
    onOpenMusicPlayer: () -> Unit = {},
    onOpenVideoPlayer: () -> Unit = {},
    onOpenMapNav: () -> Unit = {},
    onOpenOfficeWps: () -> Unit = {},
    onOpenCarDriving: () -> Unit = {},
    onOpenBluetoothHeadset: () -> Unit = {},
    onOpenBatteryHealth: () -> Unit = {},
    onOpenEssentialApp: (String) -> Unit = {},
    multiVScreenCount: Int = 0,
    onOpenMultiVirtualScreen: (() -> Unit)? = null,
    onToggleInChatVoice: () -> Unit,
    onOpenOrbitVoice: () -> Unit,
    onToggleVoiceMute: () -> Unit,
    onStopVoice: () -> Unit,
    onSpeakReply: (String) -> Unit,
    onCopyText: (String) -> Unit,
    onFeedback: (String, Boolean) -> Unit,
    onRegenerate: (String, Boolean) -> Unit,
    onEditAndResendUserMessage: (turnId: String, editedText: String) -> Unit = { _, _ -> },
    onPushToFeishu: (String, String) -> Unit,
    onPushToWechat: (String, String) -> Unit,
    onExportReport: (String, String) -> Unit,
    onSaveRoutine: (String, String) -> Unit,
    onSaveSkill: (String, String, List<String>) -> Unit,
    onPublishMediaToPlatform: (SolConversationStore.PersistedMediaAttachment, String) -> Unit = { _, _ -> },
    onSaveMediaToGallery: (SolConversationStore.PersistedMediaAttachment) -> Unit = {},
    onShareMediaSystem: (SolConversationStore.PersistedMediaAttachment) -> Unit = {},
    savedLanguageCode: String = "auto",
    onSelectAppLanguage: (String) -> Unit = {},
    onOpenFlashMiniApps: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val palette = rememberOrbitPalette(isDark)
    val context = androidx.compose.ui.platform.LocalContext.current
    val activeLang = ai.sol.next.i18n.LocalSolLanguage.current
    val globalCopy = remember(activeLang) { ai.sol.next.i18n.SolGlobalEqualityCopy.forLanguage(activeLang) }
    var languagePickerOpen by remember { mutableStateOf(false) }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val uiScope = rememberCoroutineScope()
    var topModelMenuOpen by remember { mutableStateOf(false) }
    var editingUserTurn by remember(activeThreadId) { mutableStateOf<Pair<String, String>?>(null) }
    val feedbackState = remember { mutableStateMapOf<String, Int>() }
    val listState = rememberLazyListState()
    var userScrolledUp by remember(activeThreadId) { mutableStateOf(false) }

    val scrollGestureTracker = remember(focusManager, listState) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput) {
                    if (available.y > 44f) {
                        focusManager.clearFocus()
                        if (listState.canScrollForward) {
                            userScrolledUp = true
                        }
                    } else if (available.y < -8f && !listState.canScrollForward) {
                        userScrolledUp = false
                    }
                }
                return Offset.Zero
            }
        }
    }

    // Automatically re-anchor auto-scroll whenever user scrolls back to the bottom manually
    LaunchedEffect(listState) {
        snapshotFlow { listState.canScrollForward }
            .collect { canForward ->
                if (!canForward) {
                    userScrolledUp = false
                }
            }
    }

    val isTaskMode = mode == SolOrbitMode.TASK
    val isPhoneTaskRunning = liveTurn?.active == true && liveTurn.conversational != true
    val isChatRunning = chatTurn?.active == true
    val activeRunning = isPhoneTaskRunning || isChatRunning

    // Show the active streaming/executing turn for this thread (never duplicated in persistedTurns!)
    val activeTurnForMode = liveTurn?.takeIf { it.active && !it.conversational && (activeThreadId.isBlank() || it.threadId == activeThreadId) }
        ?: chatTurn?.takeIf { it.active && (activeThreadId.isBlank() || it.threadId == activeThreadId) }

    // Unified turn model with stable `id` key across streaming (`inProgress = true`) -> persisted (`inProgress = false`)
    // so completion NEVER tears down or flashes the LazyColumn item!
    val displayedTurns = remember(persistedTurns, activeTurnForMode, richGenUi) {
        val activeId = activeTurnForMode?.id
        val base = if (activeId.isNullOrBlank()) persistedTurns else persistedTurns.filter { it.id != activeId }
        val seenIds = HashSet<String>(base.size + 1)
        val result = ArrayList<DisplayedConversationTurn>(base.size + 1)
        base.forEachIndexed { idx, t ->
            val uniqueKey = if (seenIds.add(t.id)) "turn_${t.id}" else "turn_${t.id}_$idx"
            val turnIsTask = t.logs.isNotEmpty() || (!t.routeInfo.startsWith("对话") && t.routeInfo.isNotBlank())
            result += DisplayedConversationTurn(
                listKey = uniqueKey,
                turnId = t.id,
                userText = t.intentText,
                replyText = t.replyText,
                errorMsg = t.errorMsg,
                logs = t.logs,
                statusHint = "",
                totalMs = t.totalMs,
                steerCount = 0,
                isRunning = false,
                isStopped = t.replyText == "已停止本次执行。",
                isTaskTurn = turnIsTask,
                genUi = richGenUi[t.id],
                mediaAttachments = t.mediaAttachments,
            )
        }
        if (activeTurnForMode != null) {
            val uniqueKey = if (seenIds.add(activeTurnForMode.id)) "turn_${activeTurnForMode.id}" else "turn_live_${activeTurnForMode.id}"
            result += DisplayedConversationTurn(
                listKey = uniqueKey,
                turnId = activeTurnForMode.id,
                userText = activeTurnForMode.intentText,
                replyText = activeTurnForMode.streamedReply,
                errorMsg = activeTurnForMode.errorMsg,
                logs = activeTurnForMode.logs,
                statusHint = activeTurnForMode.statusHint,
                totalMs = activeTurnForMode.totalMs,
                steerCount = activeTurnForMode.steerCount,
                isRunning = true,
                isStopped = false,
                isTaskTurn = !activeTurnForMode.conversational,
                genUi = activeTurnForMode.genUi ?: richGenUi[activeTurnForMode.id],
                mediaAttachments = activeTurnForMode.mediaAttachments,
            )
        }
        result
    }
    // Persist live-turn start timestamps outside LazyColumn so LiveTaskElapsedBadge NEVER resets to 00:00 on scroll!
    val turnStartedAtMs = remember { mutableMapOf<String, Long>() }
    val activeTurnIdNow = activeTurnForMode?.id
    if (!activeTurnIdNow.isNullOrBlank() && !turnStartedAtMs.containsKey(activeTurnIdNow)) {
        turnStartedAtMs[activeTurnIdNow] = SystemClock.elapsedRealtime()
    }
    LaunchedEffect(activeTurnIdNow, displayedTurns.size) {
        if (turnStartedAtMs.size > 32) {
            val activeIds = displayedTurns.mapTo(HashSet()) { it.turnId }
            turnStartedAtMs.keys.retainAll { it == activeTurnIdNow || it in activeIds }
        }
    }

    val hasMessagesInMode = displayedTurns.isNotEmpty()

    // Avoid duplicate pet clash: show inline SolPetOperatingPhoneBanner ONLY when floating roaming pet stage is disabled!
    val showPetOperatingBanner = isPhoneTaskRunning && starPetState != null && !starPetState.floatingPetEnabled
    val inlineVScreenVisible = isTaskMode && virtualScreen.active && showInlineVirtualCard && hasMessagesInMode
    val totalItems = displayedTurns.size +
        (if (showPetOperatingBanner) 1 else 0) +
        (if (inlineVScreenVisible) 1 else 0)

    suspend fun scrollToBottomSmoothly(animate: Boolean) {
        if (totalItems <= 0) return
        val targetIndex = (totalItems - 1).coerceAtLeast(0)
        val layout = listState.layoutInfo
        val visibleTarget = layout.visibleItemsInfo.firstOrNull { it.index == targetIndex }
        if (visibleTarget == null) {
            runCatching {
                if (animate) listState.animateScrollToItem(targetIndex) else listState.scrollToItem(targetIndex)
            }
        }
        val afterLayout = listState.layoutInfo
        val lastInfo = afterLayout.visibleItemsInfo.firstOrNull { it.index == targetIndex }
        if (lastInfo != null) {
            val viewportEnd = afterLayout.viewportEndOffset - afterLayout.afterContentPadding
            val overflow = (lastInfo.offset + lastInfo.size) - viewportEnd
            if (overflow > 4) {
                runCatching { listState.scrollBy(overflow.toFloat()) }
            }
        }
    }

    // Reset manual scroll-up when switching thread or starting a brand-new active turn
    LaunchedEffect(activeThreadId, activeTurnForMode?.id) {
        if (activeTurnForMode != null) {
            userScrolledUp = false
        }
        if (hasMessagesInMode) {
            scrollToBottomSmoothly(animate = activeTurnForMode != null)
        }
    }

    // Follow streaming steps & tokens ONLY when user hasn't manually scrolled up to read history!
    val streamProgressBucket = activeTurnForMode?.streamedReply?.length?.div(40) ?: 0
    LaunchedEffect(totalItems, activeTurnForMode?.logs?.size, streamProgressBucket) {
        if (hasMessagesInMode && !userScrolledUp && !listState.isScrollInProgress) {
            scrollToBottomSmoothly(animate = false)
        }
    }

    val showJumpToBottomPill by remember(listState, hasMessagesInMode) {
        derivedStateOf { userScrolledUp && listState.canScrollForward && hasMessagesInMode }
    }

    val submitCurrentMode: (String) -> Unit = { input ->
        userScrolledUp = false
        if (isTaskMode) onSubmitTask(input) else onSubmitChat(input)
    }

    // Animated atmospheric bottom glow:
    // Sky-Blue wash in `对话` mode -> Periwinkle-Indigo wash in `任务` mode
    val animatedGlowColor by animateColorAsState(
        targetValue = if (isTaskMode) palette.taskBottomGlow else palette.chatBottomGlow,
        animationSpec = tween(360),
        label = "orbit_ambient_glow",
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(palette.bg)
            .testTag("sol-orbit-main"),
    ) {
        // Bottom atmospheric luminous studio wash
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(320.dp)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        0.0f to Color.Transparent,
                        0.46f to animatedGlowColor.copy(alpha = if (palette.isDark) 0.22f else 0.26f),
                        0.80f to animatedGlowColor.copy(alpha = if (palette.isDark) 0.44f else 0.56f),
                        1.0f to animatedGlowColor.copy(alpha = if (palette.isDark) 0.58f else 0.72f),
                    ),
                ),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            // 1. Top App Bar (`[=] Sol Next <Active Model / ¥5.00 公益体验> ⌄  [✎] [Original Logo]`)
            OrbitTopBar(
                palette = palette,
                activeModelName = activeModelName,
                activeProfileId = activeProfileId,
                customProfiles = customProfiles,
                deepseekEffort = deepseekEffort,
                currentAccount = currentAccount,
                modelMenuExpanded = topModelMenuOpen,
                hasMessages = hasMessagesInMode,
                onToggleModelMenu = { topModelMenuOpen = it },
                onSelectProfile = onSelectProfile,
                onDeleteCustomProfile = onDeleteCustomProfile,
                onRequestAddCustomModel = onRequestAddCustomModel,
                onSelectQuickEffort = onSelectQuickEffort,
                onOpenModelSettings = onOpenModelSettings,
                onQuickSwitchModelId = onQuickSwitchModelId,
                onEditCustomProfile = onEditCustomProfile,
                trialRemainingLabel = trialRemainingLabel,
                onOpenTrialCredit = onOpenTrialCredit,
                onOpenDrawer = onOpenDrawer,
                onNewChat = onNewChat,
                onOpenVirtualScreen = onOpenVirtualPhoneOverlay,
                onOpenReportArchive = onOpenReportArchive,
                onOpenAccount = onOpenAccount,
            )

            // 2. Subtle OTA Update Pill (only when a newer version is available)
            val otaInfo = otaState.info
            if (otaState.shouldShowBanner && otaInfo != null) {
                OrbitOtaPill(
                    palette = palette,
                    version = otaInfo.latestVersion,
                    onClick = onTriggerOtaUpgrade,
                    onDismiss = onDismissOtaBanner,
                )
            }

            // 2B. Live Multi-Task Concurrent Banner (when 1+ background/parallel tasks are active)
            AnimatedVisibility(visible = runningParallelCount > 0) {
                OrbitParallelTasksPill(
                    palette = palette,
                    runningCount = runningParallelCount,
                    onClick = onOpenParallelTasks,
                )
            }

            // 2C. Live Mini Now-Playing Music Bar (appears naturally whenever music is loaded)
            AnimatedVisibility(visible = !nowPlayingTitle.isNullOrBlank()) {
                Surface(
                    onClick = onOpenMusicPlayer,
                    shape = SolShapes.Pill,
                    color = palette.surface.copy(alpha = 0.96f),
                    border = BorderStroke(0.5.dp, palette.ink.copy(alpha = 0.08f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OrbitIcon(
                            kind = if (nowPlayingActive) OrbitIconKind.PLAY else OrbitIconKind.PAUSE,
                            tint = palette.blue,
                            size = 14.dp,
                        )
                        Text(
                            text = if (nowPlayingActive) {
                                solTr("正在播放 · ${nowPlayingTitle.orEmpty()}", "Playing · ${nowPlayingTitle.orEmpty()}")
                            } else {
                                solTr("已暂停 · ${nowPlayingTitle.orEmpty()}", "Paused · ${nowPlayingTitle.orEmpty()}")
                            },
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                            color = palette.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Surface(
                            onClick = onToggleMusicPlayPause,
                            shape = SolShapes.Pill,
                            color = palette.blueContainer.copy(alpha = 0.85f),
                        ) {
                            Text(
                                text = if (nowPlayingActive) solTr("暂停", "Pause") else solTr("播放", "Play"),
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.onBlueContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                        Surface(
                            onClick = onNextMusicTrack,
                            shape = SolShapes.Pill,
                            color = palette.ink.copy(alpha = 0.05f),
                        ) {
                            Text(
                                text = solTr("下一首", "Next"),
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                color = palette.ink2,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }

            // 3. Clean Native Material 3 Stage
            if (!hasMessagesInMode) {
                OrbitCenteredIdleStage(
                    palette = palette,
                    isTaskMode = isTaskMode,
                    virtualScreen = virtualScreen,
                    activeAgent = activeAgent,
                    starPetState = starPetState,
                    runningParallelCount = runningParallelCount,
                    onOpenStarPet = onOpenStarPet,
                    onOpenSuperHub = onOpenSuperHub,
                    onOpenParallelTasks = onOpenParallelTasks,
                    onOpenDesktopCli = onOpenDesktopCli,
                    onOpenKnowledgeVault = onOpenKnowledgeVault,
                    onOpenThemeStudio = onOpenThemeStudio,
                    onOpenMusicPlayer = onOpenMusicPlayer,
                    onOpenVideoPlayer = onOpenVideoPlayer,
                    onOpenMapNav = onOpenMapNav,
                    onOpenOfficeWps = onOpenOfficeWps,
                    onOpenCarDriving = onOpenCarDriving,
                    onOpenBluetoothHeadset = onOpenBluetoothHeadset,
                    onOpenBatteryHealth = onOpenBatteryHealth,
                    onOpenEssentialApp = onOpenEssentialApp,
                    onOpenVirtualScreen = onOpenVirtualPhoneOverlay,
                    onOpenLanguagePicker = { languagePickerOpen = true },
                    onOpenUnicef = { ai.sol.next.i18n.SolGlobalEqualityCopy.openUnicefPortal(context, activeLang) },
                    onOpenWelfareQuota = onOpenTrialCredit,
                    onOpenFlashMiniApps = onOpenFlashMiniApps,
                    onQuickPrompt = { prompt ->
                        focusManager.clearFocus()
                        keyboard?.hide()
                        submitCurrentMode(prompt)
                    },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            } else {
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .nestedScroll(scrollGestureTracker),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        items(displayedTurns, key = { it.listKey }) { turn ->
                            OrbitConversationTurn(
                                palette = palette,
                                turnId = turn.turnId,
                                startedAtMs = turnStartedAtMs[turn.turnId],
                                userText = turn.userText,
                                replyText = turn.replyText,
                                errorMsg = turn.errorMsg,
                                logs = turn.logs,
                                statusHint = turn.statusHint,
                                totalMs = turn.totalMs,
                                steerCount = turn.steerCount,
                                isRunning = turn.isRunning,
                                isStopped = turn.isStopped,
                                isTaskTurn = turn.isTaskTurn,
                                virtualScreen = virtualScreen,
                                genUi = turn.genUi,
                                mediaAttachments = turn.mediaAttachments,
                                feedbackVote = feedbackState[turn.turnId] ?: 0,
                                onStop = onStopCurrent,
                                onOpenVirtualScreen = onOpenVirtualPhoneOverlay,
                                onSpeak = { onSpeakReply(turn.replyText) },
                                onSpeakRaw = onSpeakReply,
                                onCopy = { onCopyText(turn.replyText) },
                                onCopyRaw = onCopyText,
                                onThumbUp = {
                                    feedbackState[turn.turnId] = 1
                                    onFeedback(turn.userText, true)
                                },
                                onThumbDown = {
                                    feedbackState[turn.turnId] = -1
                                    onFeedback(turn.userText, false)
                                },
                                onRegenerate = { onRegenerate(turn.userText, turn.isTaskTurn) },
                                onEditUserMessage = {
                                    editingUserTurn = turn.turnId to turn.userText
                                },
                                onPushToFeishu = { onPushToFeishu(turn.userText.take(24), turn.replyText) },
                                onPushToWechat = { onPushToWechat(turn.userText.take(24), turn.replyText) },
                                onExportReport = { onExportReport(turn.userText.take(24), turn.replyText) },
                                onSaveRoutine = { onSaveRoutine(turn.userText.take(18), turn.userText) },
                                onSaveSkill = { onSaveSkill(turn.userText.take(22), turn.userText, turn.logs) },
                                onPublishMediaToPlatform = onPublishMediaToPlatform,
                                onSaveMediaToGallery = onSaveMediaToGallery,
                                onShareMediaSystem = onShareMediaSystem,
                                onRunPrompt = submitCurrentMode,
                            )
                        }

                        // Animated 3D Pet Operating Phone live companion card (ONLY when floating roaming pet is disabled!)
                        if (showPetOperatingBanner && starPetState != null) {
                            item(key = "orbit_pet_operating_phone") {
                                ai.sol.next.pet.SolPetOperatingPhoneBanner(
                                    petState = starPetState,
                                    stepHint = liveTurn?.statusHint?.ifBlank {
                                        liveTurn.logs.lastOrNull()?.replace(Regex("""^\[\d{2}:\d{2}:\d{2}]\s*"""), "")
                                    }.orEmpty(),
                                    isDark = palette.isDark,
                                )
                            }
                        }

                        // Inline Live Virtual Screen Card ONLY when floating PiP is hidden
                        if (inlineVScreenVisible) {
                            item(key = "orbit_inline_vscreen") {
                                OrbitInlineVirtualScreenCard(
                                    palette = palette,
                                    appName = virtualScreen.appName,
                                    isTaskRunning = isPhoneTaskRunning,
                                    virtualFrameFlow = virtualFrameFlow,
                                    virtualScreenActive = virtualScreen.active,
                                    onExpandInteractive = onOpenVirtualPhoneOverlay,
                                    onBringToMain = onBringVirtualToMain,
                                    onStopOrClose = if (isPhoneTaskRunning) onStopCurrent else onCloseVirtualDisplay,
                                )
                            }
                        }
                    }

                    // Non-intrusive Jump-to-Bottom Pill when user manually scrolled up
                    androidx.compose.animation.AnimatedVisibility(
                        visible = showJumpToBottomPill,
                        enter = fadeIn(tween(150)) + slideInVertically { it / 2 },
                        exit = fadeOut(tween(120)) + slideOutVertically { it / 2 },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 8.dp),
                    ) {
                        Surface(
                            onClick = {
                                userScrolledUp = false
                                uiScope.launch { scrollToBottomSmoothly(animate = true) }
                            },
                            shape = SolShapes.Pill,
                            color = palette.menuBg,
                            shadowElevation = if (palette.isDark) 3.dp else 5.dp,
                            border = BorderStroke(0.5.dp, palette.ink.copy(alpha = 0.10f)),
                            modifier = Modifier.semantics { contentDescription = "回到底部查看最新消息" },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                OrbitIcon(OrbitIconKind.CHEVRON_DOWN, palette.blue, 14.dp)
                                Text(
                                    text = if (activeRunning) {
                                        solTr("查看实时进度", "Live Progress")
                                    } else {
                                        solTr("回到底部", "Jump to Bottom")
                                    },
                                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                    color = palette.ink,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }

            // 4. Simultaneous Live On-Device Voice Bar (`边语音边执行任务`)
            AnimatedVisibility(visible = voiceState.active) {
                OrbitSimultaneousVoiceBar(
                    palette = palette,
                    voiceState = voiceState,
                    micAmplitudeFlow = micAmplitudeFlow,
                    aiAmplitudeFlow = aiAmplitudeFlow,
                    micMuted = micMuted,
                    isTaskRunning = isPhoneTaskRunning,
                    onToggleMute = onToggleVoiceMute,
                    onExpandFullScreenLive = onOpenOrbitVoice,
                    onStopVoice = onStopVoice,
                )
            }

            // 5. Floating `对话 | 任务` Pill Switcher + Task Mode Live Virtual Screen Status Pill
            OrbitModeSwitcherPills(
                palette = palette,
                mode = mode,
                onSelectMode = onSelectMode,
                virtualScreen = virtualScreen,
                isTaskRunning = isPhoneTaskRunning,
                onOpenVirtualScreen = onOpenVirtualPhoneOverlay,
                multiVScreenCount = multiVScreenCount,
                onOpenMultiVirtualScreen = onOpenMultiVirtualScreen,
            )

            // 6. State-backed Floating Single-Pill Composer (`TextFieldState` -> zero CJK IME lag, inline attachments & `@` mentions)
            OrbitBottomComposer(
                palette = palette,
                onSendText = { clean ->
                    focusManager.clearFocus()
                    keyboard?.hide()
                    submitCurrentMode(clean)
                },
                onStopTask = onStopCurrent,
                isTaskRunning = activeRunning,
                voiceActive = voiceState.active,
                onPlusClick = onOpenPlusMenu,
                onMicToggleInChat = onToggleInChatVoice,
                onOpenOrbitVoice = onOpenOrbitVoice,
                activeAgentName = activeAgent?.name,
                onClearActiveAgent = { onSelectAgent(null) },
                agents = agents,
                onSelectAgentByMention = { id -> onSelectAgent(id) },
                attachedImage = attachedImage,
                attachedImageBusy = attachedImageBusy,
                attachedFileName = attachedFileName,
                attachedFileSizeLabel = attachedFileSizeLabel,
                onRemoveAttachedImage = onRemoveAttachedImage,
                onRemoveAttachedFile = onRemoveAttachedFile,
                placeholder = when {
                    isTaskMode && isPhoneTaskRunning -> globalCopy.composerHintSteer
                    activeAgent != null -> "${activeAgent.name}"
                    isTaskMode -> globalCopy.composerHintTask
                    else -> globalCopy.composerHintChat
                },
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 16.dp),
            )
        }

        // Full-Stage Interactive 3D Roaming Pet Playground — isolated leaf scope for WindowInsets.ime!
        if (starPetState != null && starPetState.floatingPetEnabled) {
            OrbitRoamingPetStageHost(
                petState = starPetState,
                isDark = palette.isDark,
                isTaskRunning = isPhoneTaskRunning,
                liveStepHint = liveTurn?.statusHint.orEmpty(),
                liveStepCount = liveTurn?.logs?.size ?: 0,
                onPetHead = onPetHead,
                onFeedPet = onFeedPet,
                onOpenPetPanel = onOpenStarPet,
            )
        }
    }

    if (languagePickerOpen) {
        OrbitGlobalLanguagePickerDialog(
            palette = palette,
            savedLanguageCode = savedLanguageCode,
            onSelectLanguage = onSelectAppLanguage,
            onDismiss = { languagePickerOpen = false },
        )
    }

    editingUserTurn?.let { (targetTurnId, originalText) ->
        var editedDraft by remember(targetTurnId, originalText) { mutableStateOf(originalText) }
        val trimmedEdit = editedDraft.trim()
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { editingUserTurn = null },
            containerColor = palette.sheetBg,
            title = {
                Text(
                    text = solTr("编辑并重发消息", "Edit & Resend"),
                    style = SolType.Title.copy(fontSize = 17.5.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = solTr("修改后将从该条消息起重新生成回复。", "The reply will be regenerated from this message."),
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = palette.ink3,
                    )
                    androidx.compose.material3.OutlinedTextField(
                        value = editedDraft,
                        onValueChange = { editedDraft = it },
                        minLines = 2,
                        maxLines = 6,
                        placeholder = { Text(solTr("输入修改后的内容…", "Edit your message…"), style = SolType.Caption) },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("orbit-edit-user-msg-input"),
                    )
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { editingUserTurn = null }) {
                    Text(solTr("取消", "Cancel"), color = palette.ink2)
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    enabled = trimmedEdit.isNotEmpty(),
                    onClick = {
                        editingUserTurn = null
                        userScrolledUp = false
                        focusManager.clearFocus()
                        keyboard?.hide()
                        onEditAndResendUserMessage(targetTurnId, trimmedEdit)
                    },
                ) {
                    Text(
                        text = solTr("保存并重发", "Save & Resend"),
                        color = if (trimmedEdit.isNotEmpty()) palette.blue else palette.ink3,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            },
        )
    }
}

/** Leaf recomposition scope isolating `WindowInsets.ime` from the 3,200-line [SolOrbitMainScreen] root! */
@Composable
private fun OrbitRoamingPetStageHost(
    petState: ai.sol.next.pet.StarPetState,
    isDark: Boolean,
    isTaskRunning: Boolean,
    liveStepHint: String,
    liveStepCount: Int,
    onPetHead: () -> String,
    onFeedPet: () -> String,
    onOpenPetPanel: () -> Unit,
) {
    val density = androidx.compose.ui.platform.LocalDensity.current
    val imeInsets = WindowInsets.ime
    val imeVisibleNow by remember(density) {
        derivedStateOf { imeInsets.getBottom(density) > 0 }
    }
    ai.sol.next.pet.Sol3DRoamingPetStage(
        petState = petState,
        isDark = isDark,
        isTaskRunning = isTaskRunning,
        liveStepHint = liveStepHint,
        liveStepCount = liveStepCount,
        imeOpen = imeVisibleNow,
        onPetHead = onPetHead,
        onFeedPet = onFeedPet,
        onOpenPetPanel = onOpenPetPanel,
        modifier = Modifier.fillMaxSize(),
    )
}

private data class DisplayedConversationTurn(
    val listKey: String,
    val turnId: String,
    val userText: String,
    val replyText: String,
    val errorMsg: String?,
    val logs: List<String>,
    val statusHint: String,
    val totalMs: Long?,
    val steerCount: Int,
    val isRunning: Boolean,
    val isStopped: Boolean,
    val isTaskTurn: Boolean,
    val genUi: SolGenerativeUiSpec?,
    val mediaAttachments: List<SolConversationStore.PersistedMediaAttachment> = emptyList(),
)

private data class OrbitStarterPromptCard(
    val title: String,
    val prompt: String,
    val icon: OrbitIconKind,
)

/**
 * Sol Next Flagship Home Welcome Hero:
 * - Centered 3D Research Spirit Fox Logo (`SolOrbitLogoMark`) floating over a soft airy studio halo
 * - Optional compact interactive 3D Living Pet companion pill
 * - Bold `24.sp` welcome greeting + spacious 2x2 hairline starter prompt cards
 * - Calm single-row workspace rail with expandable system apps drawer (zero pill soup)
 */
@Composable
private fun OrbitCenteredIdleStage(
    palette: OrbitPalette,
    isTaskMode: Boolean,
    virtualScreen: SolVirtualScreenStatus,
    activeAgent: SolAgentPersonaStore.SolAgentPersona? = null,
    starPetState: ai.sol.next.pet.StarPetState? = null,
    runningParallelCount: Int = 0,
    onOpenStarPet: () -> Unit = {},
    onOpenSuperHub: () -> Unit = {},
    onOpenParallelTasks: () -> Unit = {},
    onOpenDesktopCli: () -> Unit = {},
    onOpenKnowledgeVault: () -> Unit = {},
    onOpenThemeStudio: () -> Unit = {},
    onOpenMusicPlayer: () -> Unit = {},
    onOpenVideoPlayer: () -> Unit = {},
    onOpenMapNav: () -> Unit = {},
    onOpenOfficeWps: () -> Unit = {},
    onOpenCarDriving: () -> Unit = {},
    onOpenBluetoothHeadset: () -> Unit = {},
    onOpenBatteryHealth: () -> Unit = {},
    onOpenEssentialApp: (String) -> Unit = {},
    onOpenVirtualScreen: () -> Unit = {},
    onOpenLanguagePicker: () -> Unit = {},
    onOpenUnicef: () -> Unit = {},
    onOpenWelfareQuota: () -> Unit = {},
    onOpenFlashMiniApps: () -> Unit = {},
    onQuickPrompt: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val activeLang = ai.sol.next.i18n.LocalSolLanguage.current
    val globalCopy = remember(activeLang) { ai.sol.next.i18n.SolGlobalEqualityCopy.forLanguage(activeLang) }
    val starterCards = remember(isTaskMode, activeAgent?.id, globalCopy) {
        when {
            activeAgent != null && activeAgent.starterPrompts.isNotEmpty() -> {
                val icons = listOf(OrbitIconKind.GEM, OrbitIconKind.EDIT, OrbitIconKind.SEARCH, OrbitIconKind.BRAIN)
                activeAgent.starterPrompts.take(4).mapIndexed { index, prompt ->
                    OrbitStarterPromptCard(
                        title = "${activeAgent.name} ${index + 1}",
                        prompt = prompt,
                        icon = icons[index % icons.size],
                    )
                }
            }
            isTaskMode -> {
                val icons = listOf(OrbitIconKind.SEARCH, OrbitIconKind.VIRTUAL_PHONE, OrbitIconKind.CLOCK, OrbitIconKind.LAYERS)
                globalCopy.starterTask.mapIndexed { idx, (t, p) ->
                    OrbitStarterPromptCard(t, p, icons[idx % icons.size])
                }
            }
            else -> {
                val icons = listOf(OrbitIconKind.SEARCH, OrbitIconKind.EDIT, OrbitIconKind.BRAIN, OrbitIconKind.CLOCK)
                globalCopy.starterChat.mapIndexed { idx, (t, p) ->
                    OrbitStarterPromptCard(t, p, icons[idx % icons.size])
                }
            }
        }
    }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val imeInsets = WindowInsets.ime
    val imeOpen by remember(density) {
        derivedStateOf { imeInsets.getBottom(density) > 0 }
    }
    var showSystemApps by remember { mutableStateOf(false) }
    val hairlineColor = palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f)

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // Reserve clean top breathing clearance below the TopBar / optional Dynamic Island
        if (!imeOpen) {
            Spacer(Modifier.height(8.dp))
        }
        // Flagship 3D Research Spirit Fox Logo over soft airy studio radial halo
        val haloSize = if (imeOpen) 62.dp else 82.dp
        val logoSize = if (imeOpen) 42.dp else 56.dp
        Box(
            modifier = Modifier
                .size(haloSize)
                .background(
                    brush = Brush.radialGradient(
                        0.0f to palette.blue.copy(alpha = if (palette.isDark) 0.26f else 0.17f),
                        0.55f to palette.blue.copy(alpha = if (palette.isDark) 0.10f else 0.06f),
                        1.0f to Color.Transparent,
                    ),
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            SolOrbitLogoMark(size = logoSize)
        }

        // Compact living companion pill right beneath the brand mark when Star Pet is active (single clickable target!)
        if (starPetState != null && !imeOpen) {
            Spacer(Modifier.height(6.dp))
            Surface(
                onClick = onOpenStarPet,
                shape = SolShapes.Pill,
                color = palette.surface.copy(alpha = if (palette.isDark) 0.88f else 0.94f),
                border = BorderStroke(0.5.dp, hairlineColor),
            ) {
                Row(
                    modifier = Modifier.padding(start = 6.dp, end = 11.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    ai.sol.next.pet.SolStarPetAvatar(
                        state = starPetState,
                        size = 22.dp,
                        onClick = null,
                    )
                    val isZhPet = activeLang == ai.sol.next.i18n.SolLanguage.ZH_CN || activeLang == ai.sol.next.i18n.SolLanguage.ZH_TW
                    val petPillText = if (isZhPet) {
                        val streakSuffix = if (starPetState.streakDays > 0) " · 第${starPetState.streakDays}天" else ""
                        val waterSuffix = if (starPetState.waterCupsToday > 0) " · 喝水${starPetState.waterCupsToday}/8" else ""
                        "${starPetState.name} · ${starPetState.mood.labelZh}$streakSuffix$waterSuffix"
                    } else {
                        val streakEn = if (starPetState.streakDays > 0) " · Day ${starPetState.streakDays}" else ""
                        "Sol Pet · Companion$streakEn"
                    }
                    Text(
                        text = petPillText,
                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                        color = palette.ink2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    OrbitIcon(OrbitIconKind.CHEVRON_RIGHT, palette.ink3, 12.dp)
                }
            }
        }

        Spacer(Modifier.height(if (imeOpen) 8.dp else 12.dp))

        if (isTaskMode && !imeOpen) {
            val isVdReadyOrActive = virtualScreen.active || virtualScreen.ready
            val cleanApp = virtualScreen.appName.takeIf { it.isNotBlank() && !it.contains("虚拟") }
            val pillLabel = when {
                virtualScreen.active && cleanApp != null ->
                    solTr("独立虚拟屏运行中 · $cleanApp · 点击预览", "Virtual Display · $cleanApp · Tap to Preview")
                virtualScreen.active -> solTr("独立虚拟屏运行中 · 点击预览", "Virtual Display Active · Tap to Preview")
                virtualScreen.ready -> solTr("独立虚拟屏就绪 · 输入法隔离 · 点击打开", "Virtual Display Ready · IME Isolated · Tap to Open")
                else -> solTr("主屏无障碍模式 · 点击开启独立虚拟屏", "Accessibility Mode · Tap for Virtual Display")
            }
            Surface(
                onClick = onOpenVirtualScreen,
                shape = SolShapes.Pill,
                color = if (isVdReadyOrActive) palette.greenSoft else palette.surface.copy(alpha = 0.94f),
                border = BorderStroke(
                    0.5.dp,
                    if (isVdReadyOrActive) palette.green.copy(alpha = 0.28f) else hairlineColor,
                ),
                modifier = Modifier.padding(bottom = 12.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(if (isVdReadyOrActive) palette.green else palette.amber),
                    )
                    Text(
                        text = pillLabel,
                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                        color = if (isVdReadyOrActive) palette.green else palette.ink2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        val warmGreeting = remember(globalCopy) {
            val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
            globalCopy.greetingForHour(h)
        }
        Text(
            text = when {
                activeAgent != null -> activeAgent.name
                isTaskMode -> globalCopy.homeTitleTask
                else -> warmGreeting
            },
            style = SolType.Title.copy(
                fontSize = if (imeOpen) 20.sp else 23.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-0.4).sp,
                lineHeight = if (imeOpen) 28.sp else 31.sp,
            ),
            color = palette.ink,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = when {
                activeAgent != null -> activeAgent.subtitle
                isTaskMode -> globalCopy.homeSubtitleTask
                else -> globalCopy.homeSubtitleChat
            },
            style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
            color = palette.ink2,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        AnimatedVisibility(visible = !imeOpen) {
            Column(
                modifier = Modifier
                    .padding(top = 12.dp, bottom = 10.dp)
                    .fillMaxWidth()
                    .widthIn(max = 404.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Love & Peace · World Unity, Equality & Inclusion Card + 1-Tap 36-Language Switcher
                OrbitEqualityHarmonyCard(
                    palette = palette,
                    globalCopy = globalCopy,
                    compact = true,
                    onOpenLanguagePicker = onOpenLanguagePicker,
                )

                // Spacious 2x2 starter prompt cards with crisp 0.5dp hairline borders
                starterCards.chunked(2).forEach { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        pair.forEach { card ->
                            Surface(
                                onClick = { onQuickPrompt(card.prompt) },
                                shape = RoundedCornerShape(18.dp),
                                color = palette.surface.copy(alpha = if (palette.isDark) 0.90f else 0.94f),
                                border = BorderStroke(0.5.dp, hairlineColor),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 84.dp),
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        OrbitIcon(
                                            kind = card.icon,
                                            tint = palette.blue.copy(alpha = 0.88f),
                                            size = 14.dp,
                                        )
                                        Text(
                                            text = card.title,
                                            style = SolType.BodyStrong.copy(
                                                fontSize = 13.5.sp,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                            color = palette.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Text(
                                        text = card.prompt,
                                        style = SolType.Micro.copy(
                                            fontSize = 12.sp,
                                            lineHeight = 17.sp,
                                        ),
                                        color = palette.ink3,
                                        maxLines = 2,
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

                // Serene single-row studio shortcut rail (calm 0.5dp hairlines, zero emoji clutter)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OrbitHomeStudioChip(
                        palette = palette,
                        icon = OrbitIconKind.GEM,
                        label = solTr("闪应用", "Flash Apps"),
                        accent = true,
                        onClick = onOpenFlashMiniApps,
                    )
                    OrbitHomeStudioChip(
                        palette = palette,
                        icon = OrbitIconKind.LAYERS,
                        label = globalCopy.chipSuperHub,
                        onClick = onOpenSuperHub,
                    )
                    OrbitHomeStudioChip(
                        palette = palette,
                        icon = OrbitIconKind.LAYERS,
                        label = if (runningParallelCount > 0) "${globalCopy.chipParallel} ($runningParallelCount)" else globalCopy.chipParallel,
                        accent = runningParallelCount > 0,
                        onClick = onOpenParallelTasks,
                    )
                    OrbitHomeStudioChip(
                        palette = palette,
                        icon = OrbitIconKind.VIRTUAL_PHONE,
                        label = globalCopy.chipRemoteCode,
                        onClick = onOpenDesktopCli,
                    )
                    OrbitHomeStudioChip(
                        palette = palette,
                        icon = OrbitIconKind.GRID_LIBRARY,
                        label = globalCopy.chipKnowledge,
                        onClick = onOpenKnowledgeVault,
                    )
                    OrbitHomeStudioChip(
                        palette = palette,
                        icon = OrbitIconKind.TOOLS,
                        label = globalCopy.chipTheme,
                        onClick = onOpenThemeStudio,
                    )
                    OrbitHomeStudioChip(
                        palette = palette,
                        icon = if (showSystemApps) OrbitIconKind.CHEVRON_UP else OrbitIconKind.CHEVRON_DOWN,
                        label = if (showSystemApps) globalCopy.chipCollapseApps else globalCopy.chipBuiltInApps,
                        onClick = { showSystemApps = !showSystemApps },
                    )
                }

                // Built-In UNICEF (联合国儿童基金会) Child-Care Advocacy & Public-Welfare Quota Entry
                OrbitUnicefChildCareCard(
                    palette = palette,
                    globalCopy = globalCopy,
                    onOpenUnicef = onOpenUnicef,
                    onOpenWelfareQuota = onOpenWelfareQuota,
                )

                // Expandable Built-In System & Studio Apps rail (keeps initial hero spacious & serene)
                AnimatedVisibility(visible = showSystemApps) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val builtInApps = listOf(
                            Triple(OrbitIconKind.PHONE_CALL, solTr("拨号", "Dialer"), { onOpenEssentialApp("dialer") }),
                            Triple(OrbitIconKind.FILE, solTr("文档办公", "Office"), onOpenOfficeWps),
                            Triple(OrbitIconKind.MIC, solTr("车载投屏", "Car Mode"), onOpenCarDriving),
                            Triple(OrbitIconKind.SPEAKER, solTr("蓝牙耳机", "Headset"), onOpenBluetoothHeadset),
                            Triple(OrbitIconKind.BRAIN, solTr("电池健康", "Battery"), onOpenBatteryHealth),
                            Triple(OrbitIconKind.PLAY, solTr("Hi-Res 音乐", "Hi-Res Music"), onOpenMusicPlayer),
                            Triple(OrbitIconKind.PLAY, solTr("影音播放", "Video"), onOpenVideoPlayer),
                            Triple(OrbitIconKind.SEARCH, solTr("离线地图", "Offline Maps"), onOpenMapNav),
                            Triple(OrbitIconKind.SEARCH, solTr("轻浏览器", "Browser"), { onOpenEssentialApp("browser") }),
                            Triple(OrbitIconKind.TOOLS, solTr("计算器", "Calculator"), { onOpenEssentialApp("calculator") }),
                            Triple(OrbitIconKind.CLOCK, solTr("时钟日历", "Clock"), { onOpenEssentialApp("clock") }),
                            Triple(OrbitIconKind.MIC, solTr("录音手电", "Recorder"), { onOpenEssentialApp("recorder") }),
                        )
                        builtInApps.forEach { (icon, label, action) ->
                            OrbitHomeStudioChip(
                                palette = palette,
                                icon = icon,
                                label = label,
                                onClick = action,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OrbitHomeStudioChip(
    palette: OrbitPalette,
    icon: OrbitIconKind,
    label: String,
    accent: Boolean = false,
    onClick: () -> Unit,
) {
    val borderColor = if (accent) {
        palette.blue.copy(alpha = 0.24f)
    } else {
        palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f)
    }
    Surface(
        onClick = onClick,
        shape = SolShapes.Pill,
        color = if (accent) palette.blueContainer.copy(alpha = 0.80f) else palette.surface.copy(alpha = 0.88f),
        border = BorderStroke(0.5.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            OrbitIcon(
                kind = icon,
                tint = if (accent) palette.onBlueContainer else palette.ink2,
                size = 13.dp,
            )
            Text(
                text = label,
                style = SolType.Micro.copy(
                    fontSize = 12.sp,
                    fontWeight = if (accent) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = if (accent) palette.onBlueContainer else palette.ink2,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun OrbitParallelTasksPill(
    palette: OrbitPalette,
    runningCount: Int,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = SolShapes.Pill,
        color = palette.blueContainer.copy(alpha = 0.85f),
        border = BorderStroke(0.5.dp, palette.blue.copy(alpha = 0.22f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .testTag("orbit-parallel-tasks-banner"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OrbitIcon(OrbitIconKind.LAYERS, palette.onBlueContainer, 14.dp)
            Text(
                text = solTr("$runningCount 个任务正在并发运行 · 点击集中管理", "$runningCount parallel tasks running · Tap to manage"),
                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                color = palette.onBlueContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            OrbitIcon(OrbitIconKind.CHEVRON_RIGHT, palette.onBlueContainer, 14.dp)
        }
    }
}

@Composable
private fun OrbitOtaPill(
    palette: OrbitPalette,
    version: String,
    onClick: () -> Unit,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(SolShapes.Pill)
            .background(palette.blueContainer.copy(alpha = 0.85f))
            .border(0.5.dp, palette.blue.copy(alpha = 0.22f), SolShapes.Pill)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OrbitSparkleMark(size = 14.dp)
        Text(
            text = solTr("新版本 v$version 已就绪 · 点击极速更新", "Version v$version ready · Tap to update"),
            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
            color = palette.onBlueContainer,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .clickable(onClick = onDismiss)
                .semantics { contentDescription = "关闭更新提示" },
            contentAlignment = Alignment.Center,
        ) {
            OrbitIcon(OrbitIconKind.CLOSE, palette.onBlueContainer, 13.dp)
        }
    }
}

@Composable
private fun OrbitConversationTurn(
    palette: OrbitPalette,
    turnId: String,
    startedAtMs: Long? = null,
    userText: String,
    replyText: String,
    errorMsg: String? = null,
    logs: List<String>,
    statusHint: String,
    totalMs: Long?,
    steerCount: Int,
    isRunning: Boolean,
    isStopped: Boolean,
    isTaskTurn: Boolean,
    virtualScreen: SolVirtualScreenStatus,
    genUi: SolGenerativeUiSpec?,
    mediaAttachments: List<SolConversationStore.PersistedMediaAttachment> = emptyList(),
    feedbackVote: Int,
    onStop: () -> Unit,
    onOpenVirtualScreen: () -> Unit,
    onSpeak: () -> Unit,
    onSpeakRaw: (String) -> Unit,
    onCopy: () -> Unit,
    onCopyRaw: (String) -> Unit,
    onThumbUp: () -> Unit,
    onThumbDown: () -> Unit,
    onRegenerate: () -> Unit,
    onEditUserMessage: (() -> Unit)? = null,
    onPushToFeishu: () -> Unit,
    onPushToWechat: () -> Unit,
    onExportReport: () -> Unit,
    onSaveRoutine: () -> Unit,
    onSaveSkill: () -> Unit,
    onPublishMediaToPlatform: (SolConversationStore.PersistedMediaAttachment, String) -> Unit = { _, _ -> },
    onSaveMediaToGallery: (SolConversationStore.PersistedMediaAttachment) -> Unit = {},
    onShareMediaSystem: (SolConversationStore.PersistedMediaAttachment) -> Unit = {},
    onRunPrompt: (String) -> Unit,
) {
    var thoughtExpanded by remember(turnId) { mutableStateOf(isRunning) }
    var userToggledThought by remember(turnId) { mutableStateOf(false) }
    LaunchedEffect(isRunning) {
        if (!userToggledThought) {
            thoughtExpanded = isRunning
        }
    }
    var moreMenuOpen by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (userText.isNotBlank()) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    modifier = Modifier
                        .widthIn(max = 296.dp)
                        .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 6.dp, bottomStart = 24.dp, bottomEnd = 24.dp))
                        .background(palette.userBubble)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Text(
                        text = userText,
                        style = SolType.Body.copy(fontSize = 15.5.sp, lineHeight = 22.sp),
                        color = palette.ink,
                    )
                }
                if (!isRunning) {
                    Row(
                        modifier = Modifier.padding(end = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .clickable { onCopyRaw(userText) }
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                                .semantics { contentDescription = "复制我的消息" },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            OrbitIcon(OrbitIconKind.COPY, palette.ink3, 12.dp)
                            Text(
                                text = solTr("复制", "Copy"),
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                color = palette.ink3,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                        if (onEditUserMessage != null) {
                            Row(
                                modifier = Modifier
                                    .clip(SolShapes.Pill)
                                    .clickable(onClick = onEditUserMessage)
                                    .padding(horizontal = 8.dp, vertical = 3.dp)
                                    .semantics { contentDescription = "Edit" }
                                    .testTag("orbit-edit-user-msg-$turnId"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                OrbitIcon(OrbitIconKind.EDIT, palette.ink3, 12.dp)
                                Text(
                                    text = solTr("编辑", "Edit"),
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                                    color = palette.ink3,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier.padding(top = 2.dp).size(28.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (isRunning) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(28.dp),
                        strokeWidth = 2.dp,
                        color = palette.blue,
                        trackColor = palette.blueContainer,
                    )
                }
                SolOrbitLogoMark(size = 24.dp)
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (isTaskTurn || logs.isNotEmpty()) {
                    OrbitExecutionAccordion(
                        palette = palette,
                        turnId = turnId,
                        startedAtMs = startedAtMs,
                        logs = logs,
                        statusHint = statusHint,
                        totalMs = totalMs,
                        steerCount = steerCount,
                        isRunning = isRunning,
                        isStopped = isStopped,
                        isTaskTurn = isTaskTurn,
                        virtualScreen = virtualScreen,
                        expanded = thoughtExpanded,
                        onToggle = {
                            userToggledThought = true
                            thoughtExpanded = !thoughtExpanded
                        },
                        onStop = onStop,
                        onOpenVirtualScreen = onOpenVirtualScreen,
                        onRegenerate = onRegenerate,
                    )
                }

                when {
                    replyText.isNotBlank() -> {
                        OrbitBufferedMarkdownText(
                            raw = replyText,
                            inProgress = isRunning,
                            palette = palette,
                            onCopyCode = onCopyRaw,
                        )
                    }
                    isRunning -> {
                        Text(
                            text = if (isTaskTurn) {
                                solTr("正在规划步骤并同步虚拟屏状态…", "Planning steps & syncing virtual display…")
                            } else {
                                solTr("正在思考…", "Thinking…")
                            },
                            style = SolType.Body.copy(fontSize = 15.sp, lineHeight = 22.sp),
                            color = palette.ink3,
                        )
                    }
                    !errorMsg.isNullOrBlank() -> {
                        val isMissingModelError = errorMsg == ai.sol.next.core.net.SolMeshClient.MISSING_API_KEY_MESSAGE ||
                            errorMsg.contains("未配置模型") ||
                            errorMsg.contains("API Key")
                        val displayError = if (isMissingModelError) {
                            solTr(
                                errorMsg,
                                "No AI model configured yet. Please open Settings -> Models to add an API key or local model.",
                            )
                        } else {
                            solTr(errorMsg, errorMsg)
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(palette.redSoft)
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = displayError,
                                style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 20.sp),
                                color = palette.red,
                            )
                            Text(
                                text = solTr("重新发送", "Resend"),
                                style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.onBlueContainer,
                                modifier = Modifier
                                    .clip(SolShapes.Pill)
                                    .background(palette.blueContainer)
                                    .clickable(onClick = onRegenerate)
                                    .padding(horizontal = 12.dp, vertical = 5.dp),
                            )
                        }
                    }
                }

                if (mediaAttachments.isNotEmpty()) {
                    OrbitInlineMediaGallery(
                        palette = palette,
                        mediaList = mediaAttachments,
                        onPublishXiaohongshu = { onPublishMediaToPlatform(it, "xiaohongshu") },
                        onPublishDouyin = { onPublishMediaToPlatform(it, "douyin") },
                        onSaveToGallery = onSaveMediaToGallery,
                        onShareSystem = onShareMediaSystem,
                    )
                }

                if (genUi != null) {
                    OrbitGenUiCard(
                        palette = palette,
                        spec = genUi,
                        fallbackContent = replyText,
                        onCopy = onCopyRaw,
                        onSpeak = onSpeakRaw,
                        onRunPrompt = onRunPrompt,
                    )
                }

                if (!isRunning && replyText.isNotBlank()) {
                    Row(
                        modifier = Modifier.padding(top = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (isStopped) {
                            Text(
                                text = solTr("重新执行", "Re-run"),
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.onBlueContainer,
                                modifier = Modifier
                                    .clip(SolShapes.Pill)
                                    .background(palette.blueContainer)
                                    .clickable(onClick = onRegenerate)
                                    .padding(horizontal = 11.dp, vertical = 5.dp),
                            )
                        }
                        OrbitToolbarIcon(
                            kind = OrbitIconKind.THUMB_UP,
                            tint = if (feedbackVote == 1) palette.blue else palette.ink2,
                            label = solTr("赞", "Good"),
                            onClick = onThumbUp,
                        )
                        OrbitToolbarIcon(
                            kind = OrbitIconKind.THUMB_DOWN,
                            tint = if (feedbackVote == -1) palette.red else palette.ink2,
                            label = solTr("踩", "Bad"),
                            onClick = onThumbDown,
                        )
                        OrbitToolbarIcon(
                            kind = OrbitIconKind.SPEAKER,
                            tint = palette.ink2,
                            label = solTr("朗读", "Read Aloud"),
                            onClick = onSpeak,
                        )
                        OrbitToolbarIcon(
                            kind = OrbitIconKind.COPY,
                            tint = palette.ink2,
                            label = solTr("复制", "Copy"),
                            onClick = onCopy,
                        )
                        OrbitToolbarIcon(
                            kind = OrbitIconKind.REFRESH,
                            tint = palette.ink2,
                            label = solTr("重新生成", "Regenerate"),
                            onClick = onRegenerate,
                        )
                        Box {
                            OrbitToolbarIcon(
                                kind = OrbitIconKind.MORE_VERT,
                                tint = palette.ink2,
                                label = solTr("更多操作", "More"),
                                onClick = { moreMenuOpen = true },
                            )
                            DropdownMenu(
                                expanded = moreMenuOpen,
                                onDismissRequest = { moreMenuOpen = false },
                                containerColor = palette.menuBg,
                            ) {
                                DropdownMenuItem(
                                    text = { Text(solTr("推送到飞书", "Send to Feishu / Lark"), fontSize = 13.5.sp, color = palette.ink) },
                                    onClick = { moreMenuOpen = false; onPushToFeishu() },
                                )
                                DropdownMenuItem(
                                    text = { Text(solTr("推送到微信 / 企微", "Send to WeChat / WeCom"), fontSize = 13.5.sp, color = palette.ink) },
                                    onClick = { moreMenuOpen = false; onPushToWechat() },
                                )
                                DropdownMenuItem(
                                    text = { Text(solTr("导出 / 分享文档", "Export / Share Document"), fontSize = 13.5.sp, color = palette.ink) },
                                    onClick = { moreMenuOpen = false; onExportReport() },
                                )
                                DropdownMenuItem(
                                    text = { Text(solTr("设为每日定时任务", "Schedule Daily Routine"), fontSize = 13.5.sp, color = palette.ink) },
                                    onClick = { moreMenuOpen = false; onSaveRoutine() },
                                )
                                if (logs.isNotEmpty()) {
                                    DropdownMenuItem(
                                        text = { Text(solTr("保存为可复用技能", "Save as Reusable Skill"), fontSize = 13.5.sp, color = palette.blue) },
                                        onClick = { moreMenuOpen = false; onSaveSkill() },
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

private enum class StepAuditState { DONE, WARN, FAST }

private data class ParsedStepAuditLine(
    val timestamp: String,
    val state: StepAuditState,
    val text: String,
)

private val STEP_TIME_REGEX = Regex("""^\[(\d{2}:\d{2}:\d{2})]\s*(.*)$""")
private val STEP_PREFIX_SYMBOL_REGEX = Regex("""^([✓✗✕⚡👁🗺\uFE0F▶⚠⟳🧭]+)\s*(.*)$""")

private fun parseStepAuditLogs(rawLogs: List<String>): List<ParsedStepAuditLine> {
    val result = ArrayList<ParsedStepAuditLine>(rawLogs.size)
    var lastText = ""
    for (raw in rawLogs) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) continue
        val timeMatch = STEP_TIME_REGEX.find(trimmed)
        val ts = timeMatch?.groupValues?.get(1).orEmpty()
        val afterTime = (timeMatch?.groupValues?.get(2) ?: trimmed).trim()
        val symMatch = STEP_PREFIX_SYMBOL_REGEX.find(afterTime)
        val sym = symMatch?.groupValues?.get(1).orEmpty()
        val body = (symMatch?.groupValues?.get(2) ?: afterTime).trim()
        if (body.isEmpty() || body == lastText) continue
        lastText = body
        val state = when {
            sym.contains('✗') || sym.contains('✕') || sym.contains('⚠') || body.contains("失败") || body.contains("重试") -> StepAuditState.WARN
            sym.contains('⚡') -> StepAuditState.FAST
            else -> StepAuditState.DONE
        }
        result += ParsedStepAuditLine(timestamp = ts, state = state, text = body)
    }
    return result
}

private fun formatDurationLabel(totalMs: Long): String {
    val sec = (totalMs / 1000.0).coerceAtLeast(0.1)
    return when {
        sec < 60.0 -> String.format(Locale.US, "%.1fs", sec)
        else -> {
            val whole = (totalMs / 1000L).toInt()
            String.format(Locale.US, "%d:%02d", whole / 60, whole % 60)
        }
    }
}

@Composable
private fun LiveTaskElapsedBadge(
    turnId: String,
    startedAtMs: Long?,
    isRunning: Boolean,
    totalMs: Long?,
    palette: OrbitPalette,
) {
    if (!isRunning) {
        if (totalMs != null && totalMs > 0L) {
            Text(
                text = formatDurationLabel(totalMs),
                style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"),
                color = palette.ink3,
                maxLines = 1,
                softWrap = false,
            )
        }
        return
    }

    val fallbackStartMs = remember(turnId) { SystemClock.elapsedRealtime() }
    val baseStartMs = startedAtMs ?: fallbackStartMs
    var elapsedSec by remember(turnId, baseStartMs) {
        mutableLongStateOf(((SystemClock.elapsedRealtime() - baseStartMs) / 1000L).coerceAtLeast(0L))
    }
    LaunchedEffect(turnId, baseStartMs) {
        while (true) {
            elapsedSec = ((SystemClock.elapsedRealtime() - baseStartMs) / 1000L).coerceAtLeast(0L)
            delay(1000L)
        }
    }
    val formatted = remember(elapsedSec) {
        String.format(Locale.US, "%02d:%02d", elapsedSec / 60, elapsedSec % 60)
    }
    Text(
        text = formatted,
        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
        color = palette.onBlueContainer,
        maxLines = 1,
        softWrap = false,
        modifier = Modifier
            .clip(SolShapes.Pill)
            .background(palette.blueContainer.copy(alpha = 0.78f))
            .padding(horizontal = 7.dp, vertical = 2.dp),
    )
}

@Composable
private fun OrbitExecutionAccordion(
    palette: OrbitPalette,
    turnId: String,
    startedAtMs: Long? = null,
    logs: List<String>,
    statusHint: String,
    totalMs: Long?,
    steerCount: Int,
    isRunning: Boolean,
    isStopped: Boolean,
    isTaskTurn: Boolean,
    virtualScreen: SolVirtualScreenStatus,
    expanded: Boolean,
    onToggle: () -> Unit,
    onStop: () -> Unit,
    onOpenVirtualScreen: () -> Unit,
    onRegenerate: () -> Unit,
) {
    val parsedLogs = remember(logs) { parseStepAuditLogs(logs) }
    val humanLogs = remember(parsedLogs) {
        parsedLogs.map { step -> step to ai.sol.next.core.hyper.SolHumanStepNarrator.humanize(step.text) }
    }
    val liveStatusHeadline = remember(statusHint, parsedLogs) {
        val raw = statusHint.ifBlank { parsedLogs.lastOrNull()?.text.orEmpty() }
        if (raw.isBlank()) "正在为你规划最优执行方案…"
        else ai.sol.next.core.hyper.SolHumanStepNarrator.humanize(raw).headline
    }
    val hasParallelSteps = remember(humanLogs) { humanLogs.any { it.second.isParallel } }
    var showAllSteps by remember(turnId) { mutableStateOf(false) }
    var replaying by remember(turnId) { mutableStateOf(false) }
    var replayIndex by remember(turnId) { mutableStateOf(-1) }
    var replayFast by remember(turnId) { mutableStateOf(false) }
    var replayRunToken by remember(turnId) { mutableStateOf(0) }
    val latestFast by rememberUpdatedState(replayFast)
    val stepCount = humanLogs.size.coerceAtLeast(if (isRunning) 1 else 0)
    val replaySessionActive = replaying || replayIndex in humanLogs.indices

    LaunchedEffect(replaying, replayRunToken, humanLogs.size) {
        if (!replaying) return@LaunchedEffect
        if (humanLogs.size < 2) {
            replaying = false
            replayIndex = -1
            return@LaunchedEffect
        }
        showAllSteps = true
        val startAt = if (replayIndex in 0 until humanLogs.lastIndex) replayIndex else 0
        for (i in startAt..humanLogs.lastIndex) {
            replayIndex = i
            delay(if (latestFast) 380L else 720L)
        }
        replaying = false
        delay(2_200L)
        if (!replaying && replayIndex == humanLogs.lastIndex) {
            replayIndex = -1
        }
    }

    val statusTitle = when {
        replaying && replayIndex in humanLogs.indices -> solTr(
            "回放第 ${replayIndex + 1}/${humanLogs.size} 步",
            "Replaying ${replayIndex + 1}/${humanLogs.size}",
        )
        !replaying && replayIndex in 0 until humanLogs.lastIndex -> solTr(
            "已暂停 · 第 ${replayIndex + 1}/${humanLogs.size} 步",
            "Paused · Step ${replayIndex + 1}/${humanLogs.size}",
        )
        isRunning -> solTr("执行中 · 第 $stepCount 步", "Running · Step $stepCount")
        isStopped -> solTr("已暂停 · 完成 ${humanLogs.size} 步", "Stopped · ${humanLogs.size} steps done")
        else -> solTr("已完成 ${stepCount.coerceAtLeast(1)} 步", "Completed ${stepCount.coerceAtLeast(1)} steps")
    }

    val headerLabel = when {
        replaySessionActive && replayIndex in humanLogs.indices -> humanLogs[replayIndex].second.headline
        isRunning -> solTr(liveStatusHeadline, liveStatusHeadline)
        isStopped -> humanLogs.lastOrNull()?.second?.headline ?: solTr("已暂停本次执行，可展开查看过程", "Execution paused · Tap to expand steps")
        else -> humanLogs.lastOrNull()?.second?.headline ?: solTr("点此展开查看全部执行过程", "Tap to expand full execution trace")
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(palette.surface)
            .border(0.5.dp, palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f), RoundedCornerShape(18.dp)),
    ) {
        // 2-tier calm header: Row 1 holds compact status + controls; Row 2 gives the headline full width on 360dp phones!
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    if (expanded) {
                        replaying = false
                        replayIndex = -1
                        onToggle()
                    } else if (replaying) {
                        replaying = false
                        replayIndex = -1
                    } else {
                        onToggle()
                    }
                }
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                isRunning || replaying -> palette.blue
                                isStopped -> palette.ink3
                                else -> palette.green
                            },
                        ),
                )
                Text(
                    text = statusTitle,
                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                    color = if (isRunning || replaySessionActive) palette.onBlueContainer else palette.ink,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = if (isRunning || replaySessionActive) {
                        Modifier
                            .clip(SolShapes.Pill)
                            .background(palette.blueContainer)
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                    } else {
                        Modifier
                    },
                )
                Spacer(Modifier.weight(1f))
                LiveTaskElapsedBadge(
                    turnId = turnId,
                    startedAtMs = startedAtMs,
                    isRunning = isRunning,
                    totalMs = totalMs,
                    palette = palette,
                )
                if (isRunning) {
                    Text(
                        text = solTr("停止", "Stop"),
                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.red,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .background(palette.redSoft)
                            .clickable(onClick = onStop)
                            .padding(horizontal = 9.dp, vertical = 3.dp),
                    )
                } else if (humanLogs.size >= 2) {
                    Text(
                        text = if (replaying) solTr("暂停", "Pause") else solTr("▶ 回放", "▶ Replay"),
                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.onBlueContainer,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .background(palette.blueContainer)
                            .clickable {
                                if (replaying) {
                                    replaying = false
                                } else {
                                    if (!expanded) onToggle()
                                    if (replayIndex !in 0 until humanLogs.lastIndex) {
                                        replayIndex = 0
                                    }
                                    replaying = true
                                }
                            }
                            .padding(horizontal = 9.dp, vertical = 3.dp),
                    )
                }
                OrbitIcon(
                    kind = if (expanded) OrbitIconKind.CHEVRON_UP else OrbitIconKind.CHEVRON_DOWN,
                    tint = palette.ink3,
                    size = 16.dp,
                )
            }
            AnimatedContent(
                targetState = headerLabel,
                transitionSpec = {
                    (slideInVertically { it / 2 } + fadeIn(tween(140))) togetherWith
                        (slideOutVertically { -it / 2 } + fadeOut(tween(110)))
                },
                label = "exec_step_headline",
            ) { curLabel ->
                Text(
                    text = curLabel,
                    style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
                    color = palette.ink2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // Live Virtual Screen / Accessibility Mode Strip while running or expanded on a task turn
        if (isTaskTurn && (isRunning || expanded)) {
            val isVd = virtualScreen.active || virtualScreen.ready
            val cleanApp = virtualScreen.appName.takeIf { it.isNotBlank() && !it.contains("虚拟") }
            val surfaceLabel = when {
                virtualScreen.active && cleanApp != null -> solTr("独立虚拟屏 · $cleanApp", "Virtual Display · $cleanApp")
                virtualScreen.active -> solTr("独立虚拟屏运行中", "Virtual Display Active")
                virtualScreen.ready -> solTr("独立虚拟屏就绪", "Virtual Display Ready")
                else -> solTr("主屏无障碍模式", "Main Screen Accessibility")
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    onClick = onOpenVirtualScreen,
                    shape = SolShapes.Pill,
                    color = if (isVd) palette.greenSoft else palette.surfaceHigh,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        OrbitIcon(
                            kind = OrbitIconKind.VIRTUAL_PHONE,
                            tint = if (isVd) palette.green else palette.ink2,
                            size = 12.dp,
                        )
                        Text(
                            text = surfaceLabel,
                            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                            color = if (isVd) palette.green else palette.ink2,
                            maxLines = 1,
                            softWrap = false,
                        )
                        Text(
                            text = if (virtualScreen.active) solTr("预览 ›", "Preview ›") else solTr("打开 ›", "Open ›"),
                            style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                            color = if (isVd) palette.green else palette.blue,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }

                if (hasParallelSteps) {
                    Text(
                        text = if (isRunning) solTr("⚡ 多分身并发中", "⚡ Parallel Agents Running") else solTr("⚡ 多分身并行完成", "⚡ Parallel Agents Done"),
                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.onBlueContainer,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .background(palette.blueContainer)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }

                if (steerCount > 0) {
                    Text(
                        text = solTr("已实时调整 $steerCount 次", "Steered ${steerCount}×"),
                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                        color = palette.onBlueContainer,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .background(palette.blueContainer.copy(alpha = 0.78f))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
        }

        AnimatedVisibility(visible = (expanded || replaying) && (humanLogs.isNotEmpty() || isRunning)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!isRunning && humanLogs.size >= 2 && replaySessionActive) {
                    val progressFraction = ((replayIndex + 1).coerceAtLeast(0).toFloat() / humanLogs.size.coerceAtLeast(1)).coerceIn(0f, 1f)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(palette.blueContainer.copy(alpha = 0.82f))
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = when {
                                    replaying -> solTr("过程回放中 · ${(replayIndex + 1).coerceAtLeast(1)}/${humanLogs.size}", "Replaying · ${(replayIndex + 1).coerceAtLeast(1)}/${humanLogs.size}")
                                    replayIndex in 0 until humanLogs.lastIndex -> solTr("回放已暂停 · ${(replayIndex + 1)}/${humanLogs.size}", "Replay Paused · ${(replayIndex + 1)}/${humanLogs.size}")
                                    else -> solTr("回放完成 · ${humanLogs.size} 步全览", "Replay Done · ${humanLogs.size} steps")
                                },
                                style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.onBlueContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = if (replayFast) "2x" else "1x",
                                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                                    color = palette.ink2,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier
                                        .clip(SolShapes.Pill)
                                        .background(palette.surface)
                                        .clickable { replayFast = !replayFast }
                                        .padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                                Text(
                                    text = solTr("重播", "Replay"),
                                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.blue,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier
                                        .clip(SolShapes.Pill)
                                        .background(palette.surface)
                                        .clickable {
                                            replayIndex = 0
                                            replayRunToken += 1
                                            replaying = true
                                        }
                                        .padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                                Text(
                                    text = solTr("关闭", "Close"),
                                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                                    color = palette.ink2,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier
                                        .clip(SolShapes.Pill)
                                        .background(palette.surface)
                                        .clickable {
                                            replaying = false
                                            replayIndex = -1
                                        }
                                        .padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                        }
                        LinearProgressIndicator(
                            progress = { progressFraction },
                            color = palette.blue,
                            trackColor = palette.surface.copy(alpha = 0.72f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(SolShapes.Pill),
                        )
                    }
                }
                val windowSize = if (isRunning) 6 else 10
                val hiddenCount = if (showAllSteps || replaySessionActive) 0 else (parsedLogs.size - windowSize).coerceAtLeast(0)
                if (hiddenCount > 0) {
                    Text(
                        text = solTr("展开更早的 $hiddenCount 步记录 ▴", "Show $hiddenCount earlier steps ▴"),
                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                        color = palette.blue,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { showAllSteps = true }
                            .padding(vertical = 2.dp),
                    )
                } else if (showAllSteps && !replaySessionActive && parsedLogs.size > windowSize) {
                    Text(
                        text = solTr("收起较早步骤 ▾", "Hide earlier steps ▾"),
                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                        color = palette.ink3,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { showAllSteps = false }
                            .padding(vertical = 2.dp),
                    )
                }

                if (parsedLogs.isEmpty()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(14.dp)
                                .clip(CircleShape)
                                .background(palette.blueContainer),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(Modifier.size(5.dp).clip(CircleShape).background(palette.blue))
                        }
                        Text(
                            text = solTr("正在分析当前界面与任务目标…", "Analyzing screen & task goal…"),
                            style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                            color = palette.ink,
                        )
                    }
                } else {
                    val visibleSlice = if (showAllSteps || replaySessionActive) humanLogs else humanLogs.takeLast(windowSize)
                    val baseNumber = humanLogs.size - visibleSlice.size + 1
                    visibleSlice.forEachIndexed { idx, (step, human) ->
                        val stepNum = baseNumber + idx
                        val globalIdx = baseNumber - 1 + idx
                        val isReplayCursor = replaySessionActive && globalIdx == replayIndex
                        val isReplayFuture = replaySessionActive && globalIdx > replayIndex
                        val isActiveTail = (isRunning && idx == visibleSlice.lastIndex) || isReplayCursor
                        val badgeBg = when {
                            isReplayFuture -> Color.Transparent
                            isActiveTail -> palette.blueContainer
                            step.state == StepAuditState.WARN -> palette.amberSoft
                            else -> palette.greenSoft
                        }
                        Row(
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .alpha(if (isReplayFuture) 0.45f else 1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (isReplayCursor) palette.blueContainer.copy(alpha = 0.65f) else Color.Transparent)
                                .padding(horizontal = if (isReplayCursor) 6.dp else 0.dp, vertical = if (isReplayCursor) 4.dp else 0.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .padding(top = 2.dp)
                                    .size(16.dp)
                                    .clip(CircleShape)
                                    .background(badgeBg)
                                    .then(
                                        if (isReplayFuture) {
                                            Modifier.border(1.2.dp, palette.ink3.copy(alpha = 0.65f), CircleShape)
                                        } else {
                                            Modifier
                                        },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                when {
                                    isReplayFuture -> Box(Modifier.size(4.dp).clip(CircleShape).background(palette.ink3.copy(alpha = 0.55f)))
                                    isActiveTail -> Box(Modifier.size(5.5.dp).clip(CircleShape).background(palette.blue))
                                    step.state == StepAuditState.WARN -> Text(
                                        text = "!",
                                        style = SolType.Micro.copy(fontSize = 9.5.sp, fontWeight = FontWeight.Bold),
                                        color = palette.amber,
                                    )
                                    else -> OrbitIcon(OrbitIconKind.CHECK, palette.green, 10.dp)
                                }
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = solTr(human.stageTag, human.stageTag),
                                        style = SolType.Micro.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                                        color = if (!isReplayFuture && (human.isParallel || isActiveTail)) palette.onBlueContainer else palette.ink3,
                                        modifier = Modifier
                                            .clip(SolShapes.Pill)
                                            .background(if (!isReplayFuture && (human.isParallel || isActiveTail)) palette.blueContainer else palette.surfaceHigh)
                                            .padding(horizontal = 6.dp, vertical = 1.dp),
                                    )
                                    Text(
                                        text = solTr("第 $stepNum 步", "Step $stepNum"),
                                        style = SolType.Micro.copy(fontSize = 10.5.sp),
                                        color = palette.ink3,
                                    )
                                }
                                Text(
                                    text = human.headline,
                                    style = SolType.Body.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                                    color = if (isActiveTail) palette.ink else palette.ink2,
                                )
                            }
                            if (step.timestamp.isNotEmpty()) {
                                Text(
                                    text = step.timestamp,
                                    style = SolType.Micro.copy(fontSize = 10.5.sp, fontFeatureSettings = "tnum"),
                                    color = palette.ink3,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(top = 1.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private sealed class OrbitMdBlock {
    data class RichText(val text: String) : OrbitMdBlock()
    data class CodeFence(val language: String, val code: String) : OrbitMdBlock()
    data class Table(val headers: List<String>, val rows: List<List<String>>) : OrbitMdBlock()
    data object Divider : OrbitMdBlock()
}

private val MD_TABLE_SEP_CELL_REGEX = Regex("""^:?-{2,}:?$""")
private val MD_ORDERED_LIST_REGEX = Regex("""^(\d+[.)、])\s+(.+)$""")
private val MD_TASK_LIST_REGEX = Regex("""^[-*]\s+\[([ xX])]\s+(.+)$""")

private fun isMarkdownTableSeparator(line: String): Boolean {
    val trimmed = line.trim()
    if (!trimmed.contains('|') || !trimmed.contains('-')) return false
    val cells = splitMarkdownTableRow(trimmed)
    return cells.isNotEmpty() && cells.all { MD_TABLE_SEP_CELL_REGEX.matches(it) }
}

private fun splitMarkdownTableRow(line: String): List<String> {
    val clean = line.trim().removePrefix("|").removeSuffix("|")
    return clean.split('|').map { it.trim() }
}

private fun parseOrbitMarkdownBlocks(raw: String): List<OrbitMdBlock> {
    val lines = raw.replace("\r\n", "\n").split('\n')
    val blocks = ArrayList<OrbitMdBlock>()
    val textBuf = ArrayList<String>()

    fun flushText() {
        if (textBuf.isNotEmpty()) {
            val joined = textBuf.joinToString("\n").trim('\n')
            if (joined.isNotBlank()) {
                blocks += OrbitMdBlock.RichText(joined)
            }
            textBuf.clear()
        }
    }

    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trimStart()

        // 1. Fenced Code Block (```lang ... ```, including open block during live streaming)
        if (trimmed.startsWith("```")) {
            flushText()
            val lang = trimmed.removePrefix("```").trim().take(24)
            val codeLines = ArrayList<String>()
            i++
            while (i < lines.size && !lines[i].trimStart().startsWith("```")) {
                codeLines += lines[i]
                i++
            }
            if (i < lines.size && lines[i].trimStart().startsWith("```")) {
                i++ // consume closing fence
            }
            blocks += OrbitMdBlock.CodeFence(language = lang, code = codeLines.joinToString("\n"))
            continue
        }

        // 2. Markdown Pipe Table (header row + `|---|---|` separator + data rows)
        if (trimmed.startsWith("|") && i + 1 < lines.size && isMarkdownTableSeparator(lines[i + 1])) {
            flushText()
            val headers = splitMarkdownTableRow(line)
            val colCount = headers.size.coerceAtLeast(1)
            val rows = ArrayList<List<String>>()
            i += 2
            while (i < lines.size) {
                val rTrim = lines[i].trim()
                if (!rTrim.startsWith("|") && !rTrim.contains('|')) break
                if (rTrim.isBlank()) break
                if (!isMarkdownTableSeparator(rTrim)) {
                    val cells = splitMarkdownTableRow(rTrim)
                    val normalized = List(colCount) { idx -> cells.getOrElse(idx) { "" } }
                    rows += normalized
                }
                i++
            }
            blocks += OrbitMdBlock.Table(headers = headers, rows = rows)
            continue
        }

        // 3. Horizontal Rule
        val exactTrim = line.trim()
        if (exactTrim == "---" || exactTrim == "***" || exactTrim == "___") {
            flushText()
            blocks += OrbitMdBlock.Divider
            i++
            continue
        }

        textBuf += line
        i++
    }
    flushText()
    return blocks
}

private fun buildOrbitRichAnnotatedText(
    raw: String,
    palette: OrbitPalette,
): AnnotatedString = buildAnnotatedString {
    val lines = raw.split('\n')
    lines.forEachIndexed { idx, original ->
        val trimmed = original.trimStart()
        val indentSpaces = original.length - trimmed.length
        when {
            trimmed.startsWith("#### ") -> {
                withStyle(SpanStyle(color = palette.ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)) {
                    appendOrbitInlineSpans(trimmed.removePrefix("#### ").trim(), palette, boldDefault = true)
                }
            }
            trimmed.startsWith("### ") -> {
                withStyle(SpanStyle(color = palette.ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)) {
                    appendOrbitInlineSpans(trimmed.removePrefix("### ").trim(), palette, boldDefault = true)
                }
            }
            trimmed.startsWith("## ") -> {
                withStyle(SpanStyle(color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 17.sp)) {
                    appendOrbitInlineSpans(trimmed.removePrefix("## ").trim(), palette, boldDefault = true)
                }
            }
            trimmed.startsWith("# ") -> {
                withStyle(SpanStyle(color = palette.ink, fontWeight = FontWeight.Bold, fontSize = 18.sp)) {
                    appendOrbitInlineSpans(trimmed.removePrefix("# ").trim(), palette, boldDefault = true)
                }
            }
            MD_TASK_LIST_REGEX.matches(trimmed) -> {
                val m = MD_TASK_LIST_REGEX.find(trimmed)!!
                val done = m.groupValues[1].equals("x", ignoreCase = true)
                if (indentSpaces >= 2) append("  ")
                withStyle(SpanStyle(color = if (done) palette.green else palette.ink3, fontWeight = FontWeight.Bold)) {
                    append(if (done) "✓ " else "○ ")
                }
                appendOrbitInlineSpans(m.groupValues[2], palette)
            }
            trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                if (indentSpaces >= 2) append("  ")
                withStyle(SpanStyle(color = palette.blue, fontWeight = FontWeight.Bold)) {
                    append("• ")
                }
                appendOrbitInlineSpans(trimmed.substring(2), palette)
            }
            MD_ORDERED_LIST_REGEX.matches(trimmed) -> {
                val numMatch = MD_ORDERED_LIST_REGEX.find(trimmed)!!
                if (indentSpaces >= 2) append("  ")
                withStyle(SpanStyle(color = palette.blue, fontWeight = FontWeight.SemiBold)) {
                    append("${numMatch.groupValues[1]} ")
                }
                appendOrbitInlineSpans(numMatch.groupValues[2], palette)
            }
            trimmed.startsWith("> ") || trimmed == ">" -> {
                withStyle(SpanStyle(color = palette.blue, fontWeight = FontWeight.Bold)) {
                    append("▍ ")
                }
                withStyle(SpanStyle(color = palette.ink2)) {
                    appendOrbitInlineSpans(trimmed.removePrefix(">").trimStart(), palette)
                }
            }
            else -> {
                appendOrbitInlineSpans(original, palette)
            }
        }
        if (idx < lines.lastIndex) append('\n')
    }
}

private fun AnnotatedString.Builder.appendOrbitInlineSpans(
    text: String,
    palette: OrbitPalette,
    boldDefault: Boolean = false,
) {
    var i = 0
    val n = text.length
    while (i < n) {
        // Inline code: `code`
        if (text[i] == '`') {
            val end = text.indexOf('`', startIndex = i + 1)
            if (end > i + 1) {
                withStyle(
                    SpanStyle(
                        color = palette.blue,
                        background = palette.surfaceHigh,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = if (boldDefault) FontWeight.SemiBold else FontWeight.Medium,
                        fontSize = 13.5.sp,
                    ),
                ) {
                    append(" ${text.substring(i + 1, end)} ")
                }
                i = end + 1
                continue
            }
        }
        // Bold: **text**
        if (i + 1 < n && text[i] == '*' && text[i + 1] == '*') {
            val end = text.indexOf("**", startIndex = i + 2)
            if (end > i + 2) {
                withStyle(SpanStyle(color = palette.ink, fontWeight = FontWeight.SemiBold)) {
                    appendOrbitInlineSpans(text.substring(i + 2, end), palette, boldDefault = true)
                }
                i = end + 2
                continue
            }
        }
        // Strikethrough: ~~text~~
        if (i + 1 < n && text[i] == '~' && text[i + 1] == '~') {
            val end = text.indexOf("~~", startIndex = i + 2)
            if (end > i + 2) {
                withStyle(SpanStyle(color = palette.ink3, textDecoration = TextDecoration.LineThrough)) {
                    append(text.substring(i + 2, end))
                }
                i = end + 2
                continue
            }
        }
        // Markdown Link: [label](https://...)
        if (text[i] == '[') {
            val closeBracket = text.indexOf(']', startIndex = i + 1)
            if (closeBracket > i + 1 && closeBracket + 1 < n && text[closeBracket + 1] == '(') {
                val closeParen = text.indexOf(')', startIndex = closeBracket + 2)
                if (closeParen > closeBracket + 2) {
                    val label = text.substring(i + 1, closeBracket)
                    val url = text.substring(closeBracket + 2, closeParen).trim()
                    if (url.startsWith("http://") || url.startsWith("https://")) {
                        withLink(
                            LinkAnnotation.Url(
                                url = url,
                                styles = TextLinkStyles(
                                    style = SpanStyle(
                                        color = palette.blue,
                                        fontWeight = FontWeight.Medium,
                                        textDecoration = TextDecoration.Underline,
                                    ),
                                ),
                            ),
                        ) {
                            append(label)
                        }
                        i = closeParen + 1
                        continue
                    }
                }
            }
        }
        // Single-asterisk italic: *text* (only when not surrounded by spaces)
        if (text[i] == '*' && i + 1 < n && text[i + 1] != ' ' && text[i + 1] != '*') {
            val end = text.indexOf('*', startIndex = i + 1)
            if (end > i + 1 && text[end - 1] != ' ') {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = palette.ink)) {
                    append(text.substring(i + 1, end))
                }
                i = end + 1
                continue
            }
        }
        append(text[i])
        i++
    }
}

/**
 * Zero-flash, zero-jump Rich Markdown Renderer:
 * - Conflates rapid SSE token bursts smoothly onto ~32ms frames during streaming (`inProgress = true`) with full 1.0 opacity (eliminates 0.75-alpha `SrcOver` dimming flicker).
 * - Uses the EXACT same block layout, typography, line height, and paddings when transitioning from `inProgress = true` to `inProgress = false`, guaranteeing zero blank flash and zero pixel shift.
 * - Natively renders fenced code blocks (with 1-tap copy), pipe tables, clickable links, task lists, blockquotes, and headings.
 */
@Composable
private fun OrbitBufferedMarkdownText(
    raw: String,
    inProgress: Boolean,
    palette: OrbitPalette,
    onCopyCode: (String) -> Unit = {},
) {
    var throttledRaw by remember { mutableStateOf(raw) }
    val latestRaw by rememberUpdatedState(raw)

    LaunchedEffect(inProgress) {
        if (!inProgress) {
            throttledRaw = latestRaw
            return@LaunchedEffect
        }
        snapshotFlow { latestRaw }
            .conflate()
            .collect { nextText ->
                if (nextText != throttledRaw) {
                    throttledRaw = nextText
                    delay(28L)
                }
            }
    }

    val effectiveRaw = if (inProgress) throttledRaw else raw
    val blocks = remember(effectiveRaw) { parseOrbitMarkdownBlocks(effectiveRaw) }

    val content: @Composable () -> Unit = {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            blocks.forEachIndexed { idx, block ->
                val blockKey: Any = when (block) {
                    is OrbitMdBlock.RichText -> block.text
                    is OrbitMdBlock.CodeFence -> "${block.language}:${block.code}"
                    is OrbitMdBlock.Table -> "${block.headers}:${block.rows}"
                    OrbitMdBlock.Divider -> "divider"
                }
                key(idx, blockKey) {
                    when (block) {
                        is OrbitMdBlock.RichText -> {
                            val annotated = remember(block.text, palette) {
                                buildOrbitRichAnnotatedText(block.text, palette)
                            }
                            Text(
                                text = annotated,
                                style = SolType.Body.copy(fontSize = 15.5.sp, lineHeight = 24.sp),
                                color = palette.ink,
                            )
                        }
                        is OrbitMdBlock.CodeFence -> {
                            OrbitCodeBlockCard(
                                language = block.language,
                                code = block.code,
                                palette = palette,
                                onCopyCode = onCopyCode,
                            )
                        }
                        is OrbitMdBlock.Table -> {
                            OrbitMarkdownTableCard(
                                headers = block.headers,
                                rows = block.rows,
                                palette = palette,
                            )
                        }
                        OrbitMdBlock.Divider -> {
                            HorizontalDivider(color = palette.hairline)
                        }
                    }
                }
            }
        }
    }

    // Keep SelectionContainer permanently mounted so completing streaming NEVER tears down & flashes the subtree!
    SelectionContainer {
        content()
    }
}

@Composable
private fun OrbitCodeBlockCard(
    language: String,
    code: String,
    palette: OrbitPalette,
    onCopyCode: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.surface)
            .border(0.5.dp, palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f), RoundedCornerShape(16.dp)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(palette.surfaceHigh.copy(alpha = if (palette.isDark) 0.7f else 0.6f))
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = language.ifBlank { "code" },
                style = SolType.Micro.copy(fontSize = 11.5.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium),
                color = palette.ink3,
                maxLines = 1,
            )
            Row(
                modifier = Modifier
                    .clip(SolShapes.Pill)
                    .clickable { onCopyCode(code) }
                    .padding(horizontal = 8.dp, vertical = 2.dp)
                    .semantics { contentDescription = "复制代码" },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                OrbitIcon(OrbitIconKind.COPY, palette.ink2, 12.dp)
                Text(
                    text = solTr("复制", "Copy"),
                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                    color = palette.ink2,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Text(
                text = code,
                style = SolType.Body.copy(
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    fontFamily = FontFamily.Monospace,
                ),
                color = palette.ink,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun OrbitMarkdownTableCard(
    headers: List<String>,
    rows: List<List<String>>,
    palette: OrbitPalette,
) {
    // Compute uniform per-column widths across header + all rows so vertical dividers align pixel-perfectly!
    val colWidths = remember(headers, rows) {
        fun approxUnits(s: String): Float {
            var u = 0f
            for (ch in s) {
                u += if (ch.code > 0x2E80) 1.85f else 0.95f
            }
            return u
        }
        val colCount = headers.size.coerceAtLeast(rows.maxOfOrNull { it.size } ?: 0)
        List(colCount) { colIdx ->
            var maxU = headers.getOrNull(colIdx)?.let(::approxUnits) ?: 0f
            for (r in rows) {
                val cellU = r.getOrNull(colIdx)?.let(::approxUnits) ?: 0f
                if (cellU > maxU) maxU = cellU
            }
            (maxU * 8.2f + 28f).coerceIn(88f, 224f).dp
        }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.surface)
            .border(0.5.dp, palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f), RoundedCornerShape(16.dp))
            .horizontalScroll(rememberScrollState()),
    ) {
        Column(modifier = Modifier.width(IntrinsicSize.Max)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.surfaceHigh.copy(alpha = if (palette.isDark) 0.75f else 0.7f))
                    .height(IntrinsicSize.Min),
            ) {
                headers.forEachIndexed { idx, h ->
                    val annotated = remember(h, palette) { buildOrbitRichAnnotatedText(h, palette) }
                    val colW = colWidths.getOrElse(idx) { 120.dp }
                    Box(
                        modifier = Modifier
                            .width(colW)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = annotated,
                            style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, lineHeight = 18.sp),
                            color = palette.ink,
                        )
                    }
                    if (idx < headers.lastIndex) {
                        Box(Modifier.fillMaxHeight().width(0.75.dp).background(palette.border))
                    }
                }
            }
            rows.forEach { row ->
                HorizontalDivider(color = palette.border, thickness = 0.75.dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                ) {
                    row.forEachIndexed { idx, cell ->
                        val annotated = remember(cell, palette) { buildOrbitRichAnnotatedText(cell, palette) }
                        val colW = colWidths.getOrElse(idx) { 120.dp }
                        Box(
                            modifier = Modifier
                                .width(colW)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = annotated,
                                style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                                color = palette.ink2,
                            )
                        }
                        if (idx < row.lastIndex) {
                            Box(Modifier.fillMaxHeight().width(0.75.dp).background(palette.border))
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun OrbitInlineVirtualScreenCard(
    palette: OrbitPalette,
    appName: String,
    isTaskRunning: Boolean,
    virtualFrameFlow: StateFlow<Bitmap?>,
    virtualScreenActive: Boolean,
    onExpandInteractive: () -> Unit,
    onBringToMain: () -> Unit,
    onStopOrClose: () -> Unit,
) {
    val virtualFrame by virtualFrameFlow.collectAsState()
    var cachedValidFrame by remember { mutableStateOf<Bitmap?>(null) }
    var lastCachedAtMs by remember { mutableLongStateOf(0L) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    fun recycleFallbackLater(bmp: Bitmap?) {
        if (bmp == null || bmp.isRecycled) return
        val posted = runCatching {
            mainHandler.postDelayed(
                { runCatching { if (!bmp.isRecycled) bmp.recycle() } },
                64L,
            )
        }.getOrDefault(false)
        if (!posted) {
            runCatching { if (!bmp.isRecycled) bmp.recycle() }
        }
    }
    val freshBmp = if (virtualScreenActive) {
        virtualFrame?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
    } else {
        null
    }
    LaunchedEffect(virtualScreenActive) {
        if (!virtualScreenActive) {
            val prev = cachedValidFrame
            cachedValidFrame = null
            lastCachedAtMs = 0L
            recycleFallbackLater(prev)
        }
    }
    LaunchedEffect(freshBmp) {
        val src = freshBmp ?: return@LaunchedEffect
        val now = SystemClock.uptimeMillis()
        if (cachedValidFrame == null || (now - lastCachedAtMs) >= 250L) {
            val copied = try {
                if (!src.isRecycled && src.width > 0 && src.height > 0) {
                    src.copy(src.config ?: Bitmap.Config.ARGB_8888, false)
                } else {
                    null
                }
            } catch (_: OutOfMemoryError) {
                null
            } catch (_: Throwable) {
                null
            }
            if (copied != null) {
                val prev = cachedValidFrame
                cachedValidFrame = copied
                lastCachedAtMs = now
                if (prev !== copied) {
                    recycleFallbackLater(prev)
                }
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            val prev = cachedValidFrame
            cachedValidFrame = null
            recycleFallbackLater(prev)
        }
    }
    val safeBmp = if (virtualScreenActive) {
        freshBmp ?: cachedValidFrame?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
    } else {
        null
    }
    val safeImage: ImageBitmap? = remember(safeBmp) {
        safeBmp?.takeIf { !it.isRecycled }?.let { runCatching { it.asImageBitmap() }.getOrNull() }
    }

    val frameAspect = remember(safeBmp?.width, safeBmp?.height) {
        if (safeBmp != null && safeBmp.width > 0 && safeBmp.height > 0) {
            (safeBmp.width.toFloat() / safeBmp.height.toFloat()).coerceIn(0.42f, 2.2f)
        } else {
            0.48f
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(palette.surface)
            .border(0.5.dp, palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f), RoundedCornerShape(22.dp))
            .padding(14.dp)
            .testTag("orbit-inline-virtual-screen"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(if (isTaskRunning) palette.blue else palette.green))
            Column(Modifier.weight(1f)) {
                Text(
                    text = if (appName.isBlank() || appName.contains("虚拟")) {
                        solTr("后台独立虚拟屏 · 实时就绪", "Background Virtual Display · Ready")
                    } else {
                        solTr("后台独立虚拟屏 · $appName", "Background Virtual Display · $appName")
                    },
                    style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                    color = palette.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = solTr("已开启输入法隔离 · 不影响主屏打字与语音", "IME Isolation On · Main screen typing & voice unaffected"),
                    style = SolType.Micro.copy(fontSize = 11.sp),
                    color = palette.ink3,
                    maxLines = 1,
                )
            }
            Text(
                text = if (isTaskRunning) solTr("执行中", "Running") else solTr("实时", "LIVE"),
                style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                color = if (isTaskRunning) palette.onBlueContainer else palette.green,
                modifier = Modifier
                    .clip(SolShapes.Pill)
                    .background(if (isTaskRunning) palette.blueContainer else palette.greenSoft)
                    .padding(horizontal = 9.dp, vertical = 3.dp),
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 160.dp, max = 264.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(if (palette.isDark) Color(0xFF0E0F12) else Color(0xFFE6ECF4))
                .clickable(onClick = onExpandInteractive),
            contentAlignment = Alignment.Center,
        ) {
            if (safeImage != null && safeBmp != null) {
                Image(
                    bitmap = safeImage,
                    contentDescription = solTr("后台虚拟屏实时画面", "Background virtual display live feed"),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .heightIn(max = 256.dp)
                        .aspectRatio(frameAspect, matchHeightConstraintsFirst = true)
                        .clip(RoundedCornerShape(12.dp)),
                )
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(20.dp),
                ) {
                    SolOrbitLogoMark(size = 26.dp)
                    Text(
                        text = solTr("正在连接后台虚拟屏画面…", "Connecting to virtual display feed…"),
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = palette.ink2,
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OrbitInlineActionPill(
                palette = palette,
                icon = OrbitIconKind.EXPAND,
                label = solTr("放大操控", "Expand"),
                highlighted = true,
                onClick = onExpandInteractive,
                modifier = Modifier.weight(1.2f),
            )
            OrbitInlineActionPill(
                palette = palette,
                icon = OrbitIconKind.POP_OUT,
                label = solTr("切到主屏", "To Main"),
                highlighted = false,
                onClick = onBringToMain,
                modifier = Modifier.weight(1f),
            )
            OrbitInlineActionPill(
                palette = palette,
                icon = OrbitIconKind.CLOSE,
                label = if (isTaskRunning) solTr("停止", "Stop") else solTr("关闭", "Close"),
                highlighted = false,
                danger = true,
                onClick = onStopOrClose,
                modifier = Modifier.weight(0.85f),
            )
        }
    }
}

@Composable
private fun OrbitInlineActionPill(
    palette: OrbitPalette,
    icon: OrbitIconKind,
    label: String,
    highlighted: Boolean,
    danger: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = when {
        highlighted -> palette.blueContainer
        danger -> palette.redSoft
        else -> palette.bg
    }
    val fg = when {
        highlighted -> palette.onBlueContainer
        danger -> palette.red
        else -> palette.ink2
    }
    Row(
        modifier = modifier
            .clip(SolShapes.Pill)
            .background(bg)
            .border(0.75.dp, if (highlighted || danger) Color.Transparent else palette.border, SolShapes.Pill)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        OrbitIcon(icon, fg, 14.dp)
        Spacer(Modifier.width(5.dp))
        Text(
            text = label,
            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
private fun OrbitGenUiCard(
    palette: OrbitPalette,
    spec: SolGenerativeUiSpec,
    fallbackContent: String = "",
    onCopy: (String) -> Unit = {},
    onSpeak: (String) -> Unit = {},
    onRunPrompt: (String) -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val cleanBadge = remember(spec.badge) {
        val b = spec.badge.trim()
        if (b.isBlank() || b.equals("Generative UI", ignoreCase = true)) "智能卡片" else b
    }
    val compiledPayload = remember(spec.title, spec.items, fallbackContent) {
        fallbackContent.trim().ifBlank {
            buildString {
                if (spec.title.isNotBlank()) appendLine(spec.title.trim())
                spec.items.forEachIndexed { idx, it ->
                    val t = it.text.trim()
                    val d = it.detail.trim()
                    if (t.isNotBlank()) {
                        append("${idx + 1}. $t")
                        if (d.isNotBlank()) append("（$d）")
                        if (idx < spec.items.lastIndex) appendLine()
                    }
                }
            }.trim()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(palette.surface)
            .border(0.5.dp, palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f), RoundedCornerShape(20.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = spec.title.ifBlank { "智能交互卡片" },
                style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                color = palette.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = cleanBadge,
                style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                color = palette.onBlueContainer,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    .clip(SolShapes.Pill)
                    .background(palette.blueContainer)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
        if (spec.subtitle.isNotBlank()) {
            Text(text = spec.subtitle, style = SolType.Micro.copy(fontSize = 12.sp), color = palette.ink2)
        }
        if (spec.metrics.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                spec.metrics.take(6).chunked(2).forEach { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        pair.forEach { m ->
                            val valueColor = when (m.tone.lowercase()) {
                                "ok", "good" -> palette.green
                                "bad", "danger", "error" -> palette.red
                                "warn", "warning" -> palette.amber
                                else -> palette.blue
                            }
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(palette.bg)
                                    .border(0.75.dp, palette.border, RoundedCornerShape(14.dp))
                                    .padding(horizontal = 11.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = m.label,
                                    style = SolType.Micro.copy(fontSize = 11.sp),
                                    color = palette.ink3,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = m.value,
                                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp, fontFeatureSettings = "tnum"),
                                    color = valueColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (pair.size == 1) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
        if (spec.items.isNotEmpty()) {
            val sanitizeRe = remember { Regex("""#\d+\b|\b[a-z]+(?:\.[a-z0-9_]+){2,}\b""") }
            spec.items.take(6).forEach { item ->
                val cleanText = remember(item.text) { item.text.replace(sanitizeRe, "").trim() }
                val cleanDetail = remember(item.detail) { item.detail.replace(sanitizeRe, "").trim() }
                if (cleanText.isNotEmpty()) {
                    Row(
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            Modifier
                                .padding(top = 3.dp)
                                .size(14.dp)
                                .clip(CircleShape)
                                .background(if (item.checked) palette.greenSoft else palette.surfaceHigh),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (item.checked) OrbitIcon(OrbitIconKind.CHECK, palette.green, 9.dp)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(cleanText, style = SolType.Body.copy(fontSize = 13.5.sp), color = palette.ink)
                            if (cleanDetail.isNotEmpty()) {
                                Text(cleanDetail, style = SolType.Micro.copy(fontSize = 11.5.sp), color = palette.ink3)
                            }
                        }
                    }
                }
            }
        }
        if (spec.actions.isNotEmpty()) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                spec.actions.take(4).forEach { act ->
                    Text(
                        text = act.label,
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        color = palette.onBlueContainer,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .clip(SolShapes.Pill)
                            .background(palette.blueContainer)
                            .clickable {
                                val p = act.prompt.trim()
                                when {
                                    p.startsWith("sol://copy:", ignoreCase = true) -> {
                                        val txt = p.substring("sol://copy:".length).trim().ifBlank { compiledPayload }
                                        if (txt.isNotBlank()) onCopy(txt)
                                    }
                                    p.startsWith("sol://speak:", ignoreCase = true) -> {
                                        val txt = p.substring("sol://speak:".length).trim().ifBlank { compiledPayload }
                                        if (txt.isNotBlank()) onSpeak(txt)
                                    }
                                    else -> {
                                        val local = SolSessionHub.parseLocalGenUiAction(
                                            actionPrompt = p,
                                            fallbackContent = compiledPayload,
                                            defaultKey = spec.title.ifBlank { "屏幕要点" }.take(18),
                                        )
                                        when (local) {
                                            is SolSessionHub.LocalGenUiAction.Copy -> {
                                                val txt = local.payload.trim().ifBlank { compiledPayload }
                                                if (txt.isNotBlank()) onCopy(txt)
                                            }
                                            is SolSessionHub.LocalGenUiAction.Speak -> {
                                                val txt = local.payload.trim().ifBlank { compiledPayload }
                                                if (txt.isNotBlank()) onSpeak(txt)
                                            }
                                            is SolSessionHub.LocalGenUiAction.SaveFact -> {
                                                val factValue = local.value.trim().ifBlank { compiledPayload }
                                                val solApp = context.applicationContext as? ai.sol.next.SolNextApp
                                                if (factValue.isNotBlank() && solApp != null) {
                                                    val factLine = if (local.key.isNotBlank() && !factValue.startsWith(local.key)) {
                                                        "${local.key}：$factValue"
                                                    } else {
                                                        factValue
                                                    }
                                                    solApp.personalTwin.encryptedFactsStore.addFact(
                                                        fact = factLine.take(240),
                                                        category = local.category.ifBlank { "偏好" },
                                                    )
                                                    runCatching {
                                                        android.widget.Toast.makeText(
                                                            context,
                                                            "✓ 已加密存入个人记忆",
                                                            android.widget.Toast.LENGTH_SHORT,
                                                        ).show()
                                                    }
                                                } else if (factValue.isNotBlank()) {
                                                    onRunPrompt("记住：${local.key}：$factValue")
                                                }
                                            }
                                            null -> if (p.isNotBlank()) onRunPrompt(p)
                                        }
                                    }
                                }
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun OrbitToolbarIcon(
    kind: OrbitIconKind,
    tint: Color,
    label: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .dawnPressable(onClick = onClick, label = label, pressedScale = 0.86f),
        contentAlignment = Alignment.Center,
    ) {
        OrbitIcon(kind, tint, 17.dp)
    }
}
