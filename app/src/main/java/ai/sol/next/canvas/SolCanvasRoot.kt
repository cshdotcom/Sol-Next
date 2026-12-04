/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.canvas.v8.DawnTokens
import ai.sol.next.canvas.v8.SolConnectorPluginsSheet
import ai.sol.next.canvas.v8.SolDawnCallHistorySheet
import ai.sol.next.canvas.v8.SolFrontierHubSheet
import ai.sol.next.canvas.v8.SolHomeTaskPill
import ai.sol.next.canvas.v8.SolOrbitLogoMark
import ai.sol.next.canvas.v8.SolReportEditorDialog
import ai.sol.next.canvas.v8.SolReportExportDialog
import ai.sol.next.canvas.v8.SolTaskReportArchiveSheet
import ai.sol.next.canvas.v8.SolVirtualScreenStatus
import ai.sol.next.canvas.v8.localizeAppLabel
import ai.sol.next.canvas.orbit.SolOrbitLiveVoiceScreen
import ai.sol.next.canvas.orbit.SolOrbitMainScreen
import ai.sol.next.canvas.orbit.SolOrbitMode
import ai.sol.next.canvas.orbit.SolOrbitNavDrawer
import ai.sol.next.core.chat.SolConversationStore
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.core.proactive.SolMagicCueEngine
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.ui.theme.SolIcons
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolType
import ai.sol.next.voice.SolLiveVoiceEngine
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.provider.OpenableColumns
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Complete 9-Screen Sol Next v9.1.0 Navigation Graph + AI Phone Call & Permissions Hub.
 */
enum class SolTab(val label: String, val icon: ImageVector) {
    CHAT("首页", SolIcons.Chat),
    TASKS("对话与任务", SolIcons.Spark),
    VOICE_LIVE("实时语音", SolIcons.Chat),
    TASK_CENTER("任务中心", SolIcons.Spark),
    AGENTS("智能体", SolIcons.Spark),
    TOOLBOX("工具箱", SolIcons.Spark),
    MEMORY("记忆与知识", SolIcons.Spark),
    CALL("AI 通话", SolIcons.Phone),
    SETTINGS("设置", SolIcons.Shield),
    CONTROL("权限管理", SolIcons.Shield),
}

private fun SolTab.depth(): Int = when (this) {
    SolTab.CHAT -> 0
    SolTab.TASKS, SolTab.VOICE_LIVE, SolTab.TASK_CENTER, SolTab.AGENTS, SolTab.TOOLBOX, SolTab.MEMORY, SolTab.CALL, SolTab.SETTINGS -> 1
    SolTab.CONTROL -> 2
}

private enum class UriImportOutcome {
    RETAINED,
    SKIPPED_EXTRA_IMAGE_NO_OCR,
    FAILED,
}

@Composable
fun SolCanvasRoot(
    app: SolNextApp,
    incomingIntent: String?,
    onConsumeIncoming: () -> Unit,
    incomingTaskMode: Boolean = false,
    onConsumeIncomingTaskMode: () -> Unit = {},
    requestedTab: SolTab? = null,
    onConsumeRequestedTab: () -> Unit = {},
    openCallsInitially: Boolean = false,
    onConsumeOpenCalls: () -> Unit = {},
    openStarPetInitially: Boolean = false,
    onConsumeOpenStarPet: () -> Unit = {},
    openDesktopCliInitially: Boolean = false,
    onConsumeOpenDesktopCli: () -> Unit = {},
    openPluginPlazaInitially: Boolean = false,
    onConsumeOpenPluginPlaza: () -> Unit = {},
    permissionRefreshTick: Int = 0,
    onRequestAllRuntimePermissions: () -> Unit = {},
    onRequestCallPermissions: () -> Unit = {},
    onStartWirelessPairing: () -> Unit = {},
    onRequestVoice: () -> Unit,
    onToggleDuplex: () -> Unit = onRequestVoice,
    onRequestGoogleLogin: (onFallbackToManual: () -> Unit) -> Unit = { it() },
    isThemeDark: Boolean = false,
    onStatusBarLightIconsChanged: (Boolean) -> Unit = {},
    onVoiceSheetEligibleChanged: (Boolean) -> Unit = {},
    incomingSharedUris: List<android.net.Uri> = emptyList(),
    onConsumeSharedUris: () -> Unit = {},
    incomingSharedUrisEvent: SharedUrisEvent? = null,
    onConsumeSharedUrisEvent: (Long) -> Unit = {},
    pendingDeepLinkConfirm: SolPendingDeepLinkConfirm? = null,
    onConsumePendingDeepLink: () -> Unit = {},
    pendingScreenRadarConfirm: Boolean = false,
    onConsumePendingScreenRadar: () -> Unit = {},
) {
    val osConnected by SolOsAccessibilityService.connected.collectAsState()
    val userAccount by app.auth.account.collectAsState()
    val appLanguageCode by app.settings.appLanguage.collectAsState()
    val trialState by app.trialGateway.state.collectAsState()
    val customApiKey by app.settings.customApiKey.collectAsState()
    val customBaseUrl by app.settings.customApiBaseUrl.collectAsState()
    val customModelProfiles by app.settings.customModelProfiles.collectAsState()
    val activeModelProfileId by app.settings.activeModelProfileId.collectAsState()
    val ccSwitchState by app.ccSwitch.state.collectAsState()
    val bgConnected by app.bgHelper.connected.collectAsState()
    val onboardingSkipped by app.settings.onboardingWirelessSkipped.collectAsState()
    val mandatoryPermsVerified by app.settings.mandatoryPermsVerified.collectAsState()
    val onboardingCompletedOnce by app.settings.onboardingCompletedOnce.collectAsState()
    var gatePollTick by remember { mutableIntStateOf(0) }
    val permAudit = remember(permissionRefreshTick, gatePollTick, osConnected) {
        ai.sol.next.os.SolPermissionBootstrap.audit(app)
    }
    val micReady = permAudit.allRuntimeGranted
    val notifReady = remember(permissionRefreshTick, gatePollTick) {
        ai.sol.next.os.SolPermissionBootstrap.hasNotificationPermission(app)
    }
    val callPermsReady = remember(permissionRefreshTick, gatePollTick) {
        ai.sol.next.os.SolPermissionBootstrap.missingCallPermissions(app).isEmpty()
    }
    val a11yReady = permAudit.specialItems.firstOrNull { it.id == "a11y" }?.granted == true
    val overlayItem = permAudit.specialItems.firstOrNull { it.id == "overlay" }
    val batteryItem = permAudit.specialItems.firstOrNull { it.id == "battery" }
    val overlayGateReady = if (overlayItem?.critical == true) overlayItem.granted else true
    val batteryGateReady = if (batteryItem?.critical == true) batteryItem.granted else true
    val isHarmonySystem = remember { app.isHarmonyEdition }
    val isSignedIn = remember(
        userAccount,
        trialState,
        customApiKey,
        customBaseUrl,
        customModelProfiles,
        activeModelProfileId,
        ccSwitchState,
    ) {
        ai.sol.next.os.SolPermissionBootstrap.hasWorkspaceAccess(app)
    }
    // Strictly aligned with SolPermissionBootstrap.isStartupGatePassed / audit(context):
    // ONLY core permissions (Microphone + Accessibility) gate mandatory completion; optional
    // Notifications / Calls / Contacts / Overlay / Battery are non-blocking recommendations.
    val corePermsReady = micReady && a11yReady && overlayGateReady && batteryGateReady
    LaunchedEffect(isSignedIn, corePermsReady, isHarmonySystem, bgConnected, onboardingSkipped) {
        if (isSignedIn && corePermsReady) {
            if (!mandatoryPermsVerified) app.settings.setMandatoryPermsVerified(true)
            if ((isHarmonySystem || bgConnected || onboardingSkipped) && !onboardingCompletedOnce) {
                app.settings.setOnboardingCompletedOnce(true)
            }
        }
    }
    val startupGateStage = ai.sol.next.os.SolPermissionBootstrap.evaluateStartupGate(
        isSignedIn = isSignedIn,
        runtimeStepGranted = micReady,
        accessibilityGranted = a11yReady,
        overlayGranted = overlayGateReady,
        batteryGranted = batteryGateReady,
        wirelessConnected = bgConnected,
        isHarmonySystem = isHarmonySystem,
        mandatoryPermissionsVerifiedOnce = mandatoryPermsVerified,
        wirelessDeferredAfterMandatory = onboardingSkipped,
        onboardingCompletedOnce = onboardingCompletedOnce,
    )
    val startupGatePassed = startupGateStage == ai.sol.next.os.SolPermissionBootstrap.StartupGateStage.READY

    when (startupGateStage) {
        ai.sol.next.os.SolPermissionBootstrap.StartupGateStage.LOGIN_REQUIRED -> {
            LaunchedEffect(isThemeDark) {
                onStatusBarLightIconsChanged(isThemeDark)
                onVoiceSheetEligibleChanged(false)
            }
            ai.sol.next.canvas.orbit.SolOrbitLoginGateScreen(
                isDark = isThemeDark,
                authManager = app.auth,
                onRequestGooglePicker = onRequestGoogleLogin,
                onSignedInToast = { msg ->
                    android.widget.Toast.makeText(app, msg, android.widget.Toast.LENGTH_SHORT).show()
                },
                savedLanguageCode = appLanguageCode,
                onSelectAppLanguage = { code -> app.settings.setAppLanguage(code) },
            )
            if (pendingDeepLinkConfirm != null) {
                SolPendingDeepLinkConfirmDialog(
                    payload = pendingDeepLinkConfirm,
                    isDark = isThemeDark,
                    app = app,
                    onDismiss = onConsumePendingDeepLink,
                    onAppliedDesktopPair = {},
                    onToast = { msg -> runCatching { android.widget.Toast.makeText(app, msg, android.widget.Toast.LENGTH_LONG).show() } },
                )
            }
        }
        ai.sol.next.os.SolPermissionBootstrap.StartupGateStage.PERMISSIONS_REQUIRED -> {
            LaunchedEffect(isThemeDark) {
                onStatusBarLightIconsChanged(isThemeDark)
                onVoiceSheetEligibleChanged(false)
            }
            ai.sol.next.canvas.orbit.SolOrbitOnboardingScreen(
                isDark = isThemeDark,
                app = app,
                currentAccount = userAccount,
                bgConnected = bgConnected,
                permAudit = permAudit,
                notifGranted = notifReady,
                callPermsGranted = callPermsReady,
                isHarmonySystem = isHarmonySystem,
                onRequestAllRuntimePermissions = onRequestAllRuntimePermissions,
                onStartWirelessPairing = onStartWirelessPairing,
                onManualRefresh = { gatePollTick += 1 },
                onSwitchAccount = {
                    app.auth.signOut()
                    android.widget.Toast.makeText(app, "已切换账号，请重新登录", android.widget.Toast.LENGTH_SHORT).show()
                },
                onEnterWorkspace = {
                    if (corePermsReady) {
                        app.settings.setMandatoryPermsVerified(true)
                    }
                    app.settings.setOnboardingCompletedOnce(true)
                    app.settings.setOnboardingWirelessSkipped(true)
                    gatePollTick += 1
                },
                onSkipWirelessStep = {
                    if (corePermsReady) {
                        app.settings.setMandatoryPermsVerified(true)
                    }
                    app.settings.setOnboardingCompletedOnce(true)
                    app.settings.setOnboardingWirelessSkipped(true)
                    gatePollTick += 1
                },
            )
            if (pendingDeepLinkConfirm != null) {
                SolPendingDeepLinkConfirmDialog(
                    payload = pendingDeepLinkConfirm,
                    isDark = isThemeDark,
                    app = app,
                    onDismiss = onConsumePendingDeepLink,
                    onAppliedDesktopPair = {},
                    onToast = { msg -> runCatching { android.widget.Toast.makeText(app, msg, android.widget.Toast.LENGTH_LONG).show() } },
                )
            }
        }
        ai.sol.next.os.SolPermissionBootstrap.StartupGateStage.READY -> {
            SolCanvasWorkspaceRoot(
                app = app,
                incomingIntent = incomingIntent,
                onConsumeIncoming = onConsumeIncoming,
                incomingTaskMode = incomingTaskMode,
                onConsumeIncomingTaskMode = onConsumeIncomingTaskMode,
                requestedTab = requestedTab,
                onConsumeRequestedTab = onConsumeRequestedTab,
                openCallsInitially = openCallsInitially,
                onConsumeOpenCalls = onConsumeOpenCalls,
                openStarPetInitially = openStarPetInitially,
                onConsumeOpenStarPet = onConsumeOpenStarPet,
                openDesktopCliInitially = openDesktopCliInitially,
                onConsumeOpenDesktopCli = onConsumeOpenDesktopCli,
                openPluginPlazaInitially = openPluginPlazaInitially,
                onConsumeOpenPluginPlaza = onConsumeOpenPluginPlaza,
                permissionRefreshTick = permissionRefreshTick,
                onRequestAllRuntimePermissions = onRequestAllRuntimePermissions,
                onRequestCallPermissions = onRequestCallPermissions,
                onStartWirelessPairing = onStartWirelessPairing,
                onRequestVoice = onRequestVoice,
                onToggleDuplex = onToggleDuplex,
                onRequestGoogleLogin = onRequestGoogleLogin,
                isThemeDark = isThemeDark,
                onStatusBarLightIconsChanged = onStatusBarLightIconsChanged,
                onVoiceSheetEligibleChanged = onVoiceSheetEligibleChanged,
                incomingSharedUris = incomingSharedUris,
                onConsumeSharedUris = onConsumeSharedUris,
                incomingSharedUrisEvent = incomingSharedUrisEvent,
                onConsumeSharedUrisEvent = onConsumeSharedUrisEvent,
                pendingDeepLinkConfirm = pendingDeepLinkConfirm,
                onConsumePendingDeepLink = onConsumePendingDeepLink,
                pendingScreenRadarConfirm = pendingScreenRadarConfirm,
                onConsumePendingScreenRadar = onConsumePendingScreenRadar,
            )
        }
    }
}

@Composable
private fun SolCanvasWorkspaceRoot(
    app: SolNextApp,
    incomingIntent: String?,
    onConsumeIncoming: () -> Unit,
    incomingTaskMode: Boolean = false,
    onConsumeIncomingTaskMode: () -> Unit = {},
    requestedTab: SolTab? = null,
    onConsumeRequestedTab: () -> Unit = {},
    openCallsInitially: Boolean = false,
    onConsumeOpenCalls: () -> Unit = {},
    openStarPetInitially: Boolean = false,
    onConsumeOpenStarPet: () -> Unit = {},
    openDesktopCliInitially: Boolean = false,
    onConsumeOpenDesktopCli: () -> Unit = {},
    openPluginPlazaInitially: Boolean = false,
    onConsumeOpenPluginPlaza: () -> Unit = {},
    permissionRefreshTick: Int = 0,
    onRequestAllRuntimePermissions: () -> Unit = {},
    onRequestCallPermissions: () -> Unit = {},
    onStartWirelessPairing: () -> Unit = {},
    onRequestVoice: () -> Unit,
    onToggleDuplex: () -> Unit = onRequestVoice,
    onRequestGoogleLogin: (onFallbackToManual: () -> Unit) -> Unit = { it() },
    isThemeDark: Boolean = false,
    onStatusBarLightIconsChanged: (Boolean) -> Unit = {},
    onVoiceSheetEligibleChanged: (Boolean) -> Unit = {},
    incomingSharedUris: List<android.net.Uri> = emptyList(),
    onConsumeSharedUris: () -> Unit = {},
    incomingSharedUrisEvent: SharedUrisEvent? = null,
    onConsumeSharedUrisEvent: (Long) -> Unit = {},
    pendingDeepLinkConfirm: SolPendingDeepLinkConfirm? = null,
    onConsumePendingDeepLink: () -> Unit = {},
    pendingScreenRadarConfirm: Boolean = false,
    onConsumePendingScreenRadar: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val rootKeyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val rootFocusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val rootHostView = androidx.compose.ui.platform.LocalView.current

    var activeTab by rememberSaveable { mutableStateOf(SolTab.CHAT) }
    var orbitMode by rememberSaveable { mutableStateOf(SolOrbitMode.CHAT) }
    var initialAgentId by remember { mutableStateOf<String?>(null) }
    var addCustomModelDialogOpen by remember { mutableStateOf(false) }
    var editingCustomProfile by remember { mutableStateOf<ai.sol.next.settings.SolSettingsStore.CustomModelProfile?>(null) }
    var loginSheetOpen by remember { mutableStateOf(false) }
    var callHistoryOpen by remember { mutableStateOf(false) }
    var capabilitySheetOpen by remember { mutableStateOf(false) }
    var routinesSheetOpen by remember { mutableStateOf(false) }
    var reportArchiveSheetOpen by remember { mutableStateOf(false) }
    var connectorPluginsSheetOpen by remember { mutableStateOf(false) }
    var frontierHubSheetOpen by remember { mutableStateOf(false) }
    var starPetSheetOpen by remember { mutableStateOf(false) }
    var superHubSheetOpen by remember { mutableStateOf(false) }
    var desktopCliSheetOpen by remember { mutableStateOf(false) }
    var githubSheetOpen by remember { mutableStateOf(false) }
    var knowledgeVaultSheetOpen by remember { mutableStateOf(false) }
    var parallelTasksSheetOpen by remember { mutableStateOf(false) }
    var themeStudioSheetOpen by remember { mutableStateOf(false) }
    var openMediaSheetOpen by remember { mutableStateOf(false) }
    var openMediaInitialTab by remember { mutableIntStateOf(0) }
    var openMapSheetOpen by remember { mutableStateOf(false) }
    var openOfficeSheetOpen by remember { mutableStateOf(false) }
    var openOfficeInitialTab by remember { mutableIntStateOf(0) }
    var carDrivingSheetOpen by remember { mutableStateOf(false) }
    var bluetoothHeadsetSheetOpen by remember { mutableStateOf(false) }
    var batteryHealthSheetOpen by remember { mutableStateOf(false) }
    var essentialAppsSheetOpen by remember { mutableStateOf(false) }
    var essentialInitialApp by remember { mutableStateOf<ai.sol.next.osapps.EssentialAppKind?>(null) }
    var multiVScreenWallOpen by remember { mutableStateOf(false) }
    var ccSwitchStudioOpen by remember { mutableStateOf(false) }
    var ccSwitchInitialTab by remember { mutableIntStateOf(0) }
    var trialCreditSheetOpen by remember { mutableStateOf(false) }
    var flashMiniAppSheetOpen by remember { mutableStateOf(false) }
    var settingsInitialSheet by remember { mutableStateOf<String?>(null) }
    var pendingCallNumber by rememberSaveable { mutableStateOf<String?>(null) }
    var dismissedCuePayload by remember { mutableStateOf<String?>(null) }
    var dismissedTaskPillId by rememberSaveable { mutableStateOf<String?>(null) }
    var dismissedChatTurnId by rememberSaveable { mutableStateOf<String?>(null) }
    var explicitFloatingPip by remember { mutableStateOf(false) }
    var preparingVirtualDisplay by remember { mutableStateOf(false) }
    var editingReportTarget by remember { mutableStateOf<Triple<String, String, String>?>(null) } // (id, title, body)
    var editingReportThreadId by remember { mutableStateOf("") }
    var exportingReportTarget by remember { mutableStateOf<ai.sol.next.core.chat.SolTaskReportStore.TaskReportRecord?>(null) }
    var pendingDeleteReport by remember { mutableStateOf<Pair<String, String>?>(null) } // (id, title)

    val threads by app.conversations.threads.collectAsState()
    val activeThreadId by app.conversations.activeThreadId.collectAsState()
    // Root collects ONLY coarse boolean/id lifecycle flags from liveTurn so 30Hz streamed tokens & logs
    // NEVER recompose the 3,700-line SolCanvasRoot shell (active tabs receive full liveTurn via SolLiveTurnScope!).
    val rootTurnSummary by remember(app, activeThreadId) {
        app.session.liveTurn
            .map { t ->
                val session = t?.takeUnless { it.conversational }
                val live = session?.takeIf { it.threadId == activeThreadId }
                SolRootTurnSummary(
                    anyActive = t?.active == true,
                    sessionTurnId = session?.id,
                    sessionTurnActive = session?.active == true,
                    liveTaskId = live?.id,
                    liveTaskActive = live?.active == true,
                )
            }
            .distinctUntilChanged()
    }.collectAsState(
        initial = app.session.liveTurn.value.let { t ->
            val session = t?.takeUnless { it.conversational }
            val live = session?.takeIf { it.threadId == activeThreadId }
            SolRootTurnSummary(
                anyActive = t?.active == true,
                sessionTurnId = session?.id,
                sessionTurnActive = session?.active == true,
                liveTaskId = live?.id,
                liveTaskActive = live?.active == true,
            )
        },
    )
    val pendingSnap by app.session.pendingSnapshot.collectAsState()
    val pendingConfirm by app.session.pendingConfirmation.collectAsState()
    val capsuleEnabled by app.session.capsuleEnabled.collectAsState()
    val keepScreenOn by app.settings.keepScreenOnDuringTask.collectAsState()
    val touchGuardEnabled by app.settings.touchGuardDuringTask.collectAsState()
    val richGenUi by app.session.richGenUiByTurn.collectAsState()
    val vDisplayActive by app.session.virtualDisplayActive.collectAsState()
    val activeAgentId by app.session.activeAgentId.collectAsState()
    val pipExpanded by app.session.virtualPhonePipExpanded.collectAsState()
    val pipHidden by app.session.virtualPhonePipHidden.collectAsState()
    val starPetState by app.starPet.state.collectAsState()
    val openMediaState by app.openMedia.state.collectAsState()
    val parallelTasksList by app.parallelTasks.tasks.collectAsState()
    val vscreenPoolSummary by remember(app) {
        app.vscreenPool.snapshot
            .map { snap ->
                SolRootVScreenPoolSummary(
                    visible = snap.visible,
                    slotCount = snap.slots.size,
                    activeCount = snap.activeCount,
                )
            }
            .distinctUntilChanged()
    }.collectAsState(
        initial = app.vscreenPool.snapshot.value.let { snap ->
            SolRootVScreenPoolSummary(
                visible = snap.visible,
                slotCount = snap.slots.size,
                activeCount = snap.activeCount,
            )
        },
    )
    val browserOverlayState by app.interactiveBrowser.state.collectAsState()
    val liveMediaState by app.liveMediaCompanion.state.collectAsState()
    val runningParallelCount = remember(parallelTasksList) {
        parallelTasksList.count { it.status == ai.sol.next.hub.ParallelTaskStatus.RUNNING }
    }

    LaunchedEffect(app) {
        app.session.turnOutcomes.collect { outcome ->
            app.starPet.onTaskCompleted(
                success = outcome.verified,
                summary = if (outcome.verified) "刚刚完成：${outcome.intent.take(18)}" else "刚刚遇到点小状况，随时再试",
            )
        }
    }

    LaunchedEffect(rootTurnSummary.anyActive, pendingConfirm != null) {
        when {
            pendingConfirm != null -> app.starPet.setMood(ai.sol.next.pet.StarPetMood.WAITING, "需要你确认一步关键操作哟")
            rootTurnSummary.anyActive -> app.starPet.setMood(ai.sol.next.pet.StarPetMood.WORKING, "正在全速处理中…")
            app.starPet.state.value.mood == ai.sol.next.pet.StarPetMood.WORKING ||
                app.starPet.state.value.mood == ai.sol.next.pet.StarPetMood.WAITING ->
                app.starPet.setMood(ai.sol.next.pet.StarPetMood.IDLE)
        }
    }

    // Attached photo (with ML Kit OCR + JPEG Base64) and text/code file state for the composer
    var attachedImageBmp by remember { mutableStateOf<Bitmap?>(null) }
    var attachedImageBase64 by remember { mutableStateOf<String?>(null) }
    var attachedImageOcr by remember { mutableStateOf("") }
    var attachedImageBusy by remember { mutableStateOf(false) }
    var attachedFileName by remember { mutableStateOf<String?>(null) }
    var attachedFileSizeLabel by remember { mutableStateOf<String?>(null) }
    var attachedFileContent by remember { mutableStateOf<String?>(null) }

    val photoPickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        attachedImageBusy = true
        scope.launch {
            val mimeType = withContext(Dispatchers.IO) {
                runCatching { app.contentResolver.getType(uri).orEmpty().lowercase() }.getOrDefault("")
            }
            if (mimeType.startsWith("video/")) {
                android.widget.Toast.makeText(app, "🎬 正在提取视频关键帧、音轨语音与画面字幕…", android.widget.Toast.LENGTH_SHORT).show()
                val analyzed = withContext(Dispatchers.IO) {
                    var name = "video.mp4"
                    runCatching {
                        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                            if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() }?.let { name = it }
                        }
                    }
                    runCatching { app.omniBridge.analyzeVideoUri(uri, displayName = name) }.getOrNull()
                }
                attachedImageBusy = false
                if (analyzed != null) {
                    attachedImageBmp = analyzed.thumbnail
                    attachedImageBase64 = analyzed.contactSheetBase64
                    attachedImageOcr = analyzed.audioTranscript
                    attachedFileName = "🎬 ${analyzed.displayName}"
                    attachedFileSizeLabel = "${analyzed.keyframeCount}帧 · ${analyzed.durationMs / 1000L}s"
                    attachedFileContent = analyzed.visualDossier
                    android.widget.Toast.makeText(
                        app,
                        "✓ 视频解析就绪（${analyzed.keyframeCount}帧${if (analyzed.audioTranscript.isNotBlank()) " + 音轨转写" else ""}），任意文本/视觉模型都可直接看懂",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                } else {
                    android.widget.Toast.makeText(app, "无法解析所选视频文件", android.widget.Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            val parsed = withContext(Dispatchers.IO) {
                runCatching {
                    val optsBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    app.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, optsBounds) }
                    val maxDim = maxOf(optsBounds.outWidth, optsBounds.outHeight).coerceAtLeast(1)
                    var sample = 1
                    while (maxDim / sample > 1280) sample *= 2
                    val optsDecode = BitmapFactory.Options().apply { inSampleSize = sample }
                    val bmp = app.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, optsDecode) }
                        ?: return@runCatching null
                    val baos = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                    val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                    val ocrText = runCatching {
                        val rec = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                        try {
                            suspendCancellableCoroutine<String> { cont ->
                                rec.process(InputImage.fromBitmap(bmp, 0))
                                    .addOnSuccessListener { res -> if (cont.isActive) cont.resume(res.text.orEmpty()) }
                                    .addOnFailureListener { if (cont.isActive) cont.resume("") }
                            }
                        } finally {
                            runCatching { rec.close() }
                        }
                    }.getOrDefault("")
                    Triple(bmp, b64, ocrText)
                }.getOrNull()
            }
            attachedImageBusy = false
            if (parsed != null) {
                attachedImageBmp = parsed.first
                attachedImageBase64 = parsed.second
                attachedImageOcr = parsed.third
                android.widget.Toast.makeText(
                    app,
                    if (parsed.third.isNotBlank()) "✓ 已附带图片并完成端侧文字识别（纯文本模型亦可识图）" else "✓ 已附带图片，任意模型发送即可识图分析",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            } else {
                android.widget.Toast.makeText(app, "无法读取所选图片", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    suspend fun importUriIntoComposer(uri: android.net.Uri, appendTextMode: Boolean = false): UriImportOutcome {
        val meta = withContext(Dispatchers.IO) {
            var name = "已导入文档"
            var sizeBytes = 0L
            runCatching {
                app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        c.getString(0)?.takeIf { it.isNotBlank() }?.let { name = it }
                        sizeBytes = c.getLong(1).coerceAtLeast(0L)
                    }
                }
            }
            val mime = runCatching { app.contentResolver.getType(uri).orEmpty().lowercase() }.getOrDefault("")
            val ext = name.substringAfterLast('.', "").lowercase()
            Triple(name, sizeBytes, mime to ext)
        }
        val (displayName, sizeBytes, mimeAndExt) = meta
        val (mime, ext) = mimeAndExt

        val isVideo = mime.startsWith("video/") || ext in setOf("mp4", "mov", "mkv", "webm", "m4v", "3gp")
        val isImage = mime.startsWith("image/") || ext in setOf("png", "jpg", "jpeg", "webp", "bmp", "gif", "heic", "heif")

        if (isVideo) {
            attachedImageBusy = true
            android.widget.Toast.makeText(app, "🎬 正在解析视频关键帧、音轨语音与画面字幕…", android.widget.Toast.LENGTH_SHORT).show()
            val analyzed = withContext(Dispatchers.IO) {
                runCatching { app.omniBridge.analyzeVideoUri(uri, displayName = displayName) }.getOrNull()
            }
            attachedImageBusy = false
            if (analyzed != null) {
                attachedImageBmp = analyzed.thumbnail
                attachedImageBase64 = analyzed.contactSheetBase64
                attachedImageOcr = analyzed.audioTranscript
                attachedFileName = "🎬 ${analyzed.displayName}"
                attachedFileSizeLabel = "${analyzed.keyframeCount}帧 · ${analyzed.durationMs / 1000L}s"
                attachedFileContent = analyzed.visualDossier
                android.widget.Toast.makeText(app, "✓ 视频解析就绪，纯文本/视觉模型都可直接理解", android.widget.Toast.LENGTH_LONG).show()
                return UriImportOutcome.RETAINED
            }
            android.widget.Toast.makeText(app, "无法解析该视频文件", android.widget.Toast.LENGTH_SHORT).show()
            return UriImportOutcome.FAILED
        }

        if (isImage) {
            attachedImageBusy = true
            val parsed = withContext(Dispatchers.IO) { decodeImageWithOcr(app, uri) }
            attachedImageBusy = false
            if (parsed != null) {
                if (!appendTextMode || attachedImageBase64 == null) {
                    attachedImageBmp = parsed.first
                    attachedImageBase64 = parsed.second
                    attachedImageOcr = parsed.third
                    return UriImportOutcome.RETAINED
                } else if (parsed.third.isNotBlank()) {
                    val prev = attachedFileContent.orEmpty()
                    attachedFileName = attachedFileName ?: "多图共享 ($displayName)"
                    attachedFileContent = (prev + "\n\n【附加图片：$displayName】\n" + parsed.third).trim().take(12_000)
                    return UriImportOutcome.RETAINED
                } else {
                    // Single-image preview limit: extra image yielded no extractable OCR text and was not retained.
                    return UriImportOutcome.SKIPPED_EXTRA_IMAGE_NO_OCR
                }
            }
            return UriImportOutcome.FAILED
        }

        val extracted = withContext(Dispatchers.IO) {
            extractDocumentPayloadFromUri(app, uri, displayName, sizeBytes, mime, ext)
        }
        if (extracted != null && extracted.third.isNotBlank()) {
            if (appendTextMode && !attachedFileContent.isNullOrBlank()) {
                attachedFileName = "${attachedFileName.orEmpty().take(20)} 等文件"
                attachedFileSizeLabel = extracted.second
                attachedFileContent = (attachedFileContent.orEmpty() + "\n\n【文件：${extracted.first}】\n" + extracted.third).take(12_000)
            } else {
                attachedFileName = extracted.first
                attachedFileSizeLabel = extracted.second
                attachedFileContent = extracted.third
            }
            return UriImportOutcome.RETAINED
        }
        return UriImportOutcome.FAILED
    }

    val filePickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val outcome = importUriIntoComposer(uri, appendTextMode = false)
            if (outcome == UriImportOutcome.RETAINED) {
                val label = attachedFileName ?: "所选内容"
                if (!label.startsWith("🎬")) {
                    android.widget.Toast.makeText(app, "✓ 已导入「$label」", android.widget.Toast.LENGTH_SHORT).show()
                }
            } else {
                android.widget.Toast.makeText(app, "未能从该文件提取可读内容（支持图片 / 视频 / PDF / Word / Excel / PPT / EPUB / 纯文本）", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    suspend fun importSharedBatch(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        activeTab = SolTab.CHAT
        var retainedCount = 0
        var skippedExtraImages = 0
        uris.forEachIndexed { idx, uri ->
            when (importUriIntoComposer(uri, appendTextMode = idx > 0)) {
                UriImportOutcome.RETAINED -> retainedCount += 1
                UriImportOutcome.SKIPPED_EXTRA_IMAGE_NO_OCR -> skippedExtraImages += 1
                UriImportOutcome.FAILED -> Unit
            }
        }
        when {
            retainedCount > 0 && skippedExtraImages > 0 -> {
                android.widget.Toast.makeText(
                    app,
                    "✓ 已附带 $retainedCount 项内容（仅支持预览 1 张图片，已跳过 $skippedExtraImages 张无文字附加图），请确认后发送",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
            retainedCount == 1 -> {
                android.widget.Toast.makeText(
                    app,
                    "✓ 已将分享内容附带到输入框，请确认后发送",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
            retainedCount > 1 -> {
                android.widget.Toast.makeText(
                    app,
                    "✓ 已附带 $retainedCount 项分享内容到输入框，请确认后发送",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
            else -> {
                android.widget.Toast.makeText(app, "暂无法读取该分享文件格式", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    // Versioned share event: acknowledge ONLY AFTER import finishes so Compose never self-cancels file I/O (Codex #2 P1 #5).
    LaunchedEffect(incomingSharedUrisEvent?.id) {
        val event = incomingSharedUrisEvent ?: return@LaunchedEffect
        try {
            importSharedBatch(event.uris)
        } finally {
            onConsumeSharedUrisEvent(event.id)
        }
    }

    // Backwards-compatible legacy list fallback when callers pass incomingSharedUris directly.
    LaunchedEffect(incomingSharedUris) {
        if (incomingSharedUrisEvent == null && incomingSharedUris.isNotEmpty()) {
            val uris = incomingSharedUris.toList()
            try {
                importSharedBatch(uris)
            } finally {
                onConsumeSharedUris()
            }
        }
    }
    val callState by app.calls.state.collectAsState()
    val otaState by app.otaManager.state.collectAsState()
    val voiceState by app.liveVoice.state.collectAsState()
    val osConnected by SolOsAccessibilityService.connected.collectAsState()
    val pinnedShortcuts by app.settings.pinnedShortcuts.collectAsState()
    val routines by app.routineStore.routines.collectAsState()
    val centerTasks by app.taskCenterStore.tasks.collectAsState()
    val agents by app.agentPersonaStore.agents.collectAsState()
    val micMuted by app.liveVoice.micMutedFlow.collectAsState()
    val speakerOn by app.liveVoice.speakerOnFlow.collectAsState()
    val voiceAutoSpeak by app.settings.voiceAutoSpeak.collectAsState()
    val notificationReadoutEnabled by app.settings.notificationVoiceReadout.collectAsState()
    val userAccount by app.auth.account.collectAsState()
    val appLanguageCode by app.settings.appLanguage.collectAsState()
    val trialState by app.trialGateway.state.collectAsState()
    val customModelId by app.settings.customModelId.collectAsState()
    val customApiKey by app.settings.customApiKey.collectAsState()
    val customBaseUrl by app.settings.customApiBaseUrl.collectAsState()
    val customModelProfiles by app.settings.customModelProfiles.collectAsState()
    val activeModelProfileId by app.settings.activeModelProfileId.collectAsState()
    val deepseekEffort by app.settings.deepseekEffort.collectAsState()
    val ccSwitchState by app.ccSwitch.state.collectAsState()
    val trialRemainingLabel = ""
    val activeCcProfile = remember(ccSwitchState) {
        ccSwitchState.profiles.firstOrNull {
            it.id == ccSwitchState.activeChatProfileId &&
                (it.apiKey.isNotBlank() || ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(it.baseUrl))
        }
    }
    val activeModelName = remember(
        activeModelProfileId,
        customModelProfiles,
        customModelId,
        customApiKey,
        customBaseUrl,
        activeCcProfile,
    ) {
        val isLegacyBuiltIn = activeModelProfileId == ai.sol.next.settings.SolSettingsStore.BUILTIN_CHARITY_QUOTA ||
            activeModelProfileId == ai.sol.next.settings.SolSettingsStore.BUILTIN_DEEPSEEK_FLASH ||
            activeModelProfileId == ai.sol.next.settings.SolSettingsStore.BUILTIN_DEEPSEEK_PRO
        val matched = customModelProfiles.firstOrNull { it.id == activeModelProfileId }
        val isLocalActive = ai.sol.next.superapp.SolCcSwitchStore.isLocalEndpoint(customBaseUrl)
        val hasDirectByokOrLocal = !isLegacyBuiltIn && (customApiKey.isNotBlank() || isLocalActive)
        val ccMatchesCurrent = !isLegacyBuiltIn && activeCcProfile != null && (
            activeCcProfile.chatModel.equals(customModelId, ignoreCase = true) ||
                activeCcProfile.baseUrl.trimEnd('/').equals(customBaseUrl.trimEnd('/'), ignoreCase = true)
            )
        when {
            activeModelProfileId == ai.sol.next.settings.SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID && activeCcProfile != null ->
                customModelId.ifBlank { activeCcProfile.chatModel.ifBlank { activeCcProfile.name } }.take(20)
            matched != null && (customModelId.isBlank() || matched.modelId.equals(customModelId, ignoreCase = true)) ->
                matched.displayName.take(20)
            ccMatchesCurrent && activeCcProfile != null && hasDirectByokOrLocal ->
                customModelId.ifBlank { activeCcProfile.chatModel.ifBlank { activeCcProfile.name } }.take(20)
            hasDirectByokOrLocal && customModelId.isNotBlank() ->
                customModelId.take(20)
            hasDirectByokOrLocal -> ai.sol.next.settings.SolSettingsStore.defaultModelForBaseUrl(customBaseUrl).take(20)
            else -> "未配置模型"
        }
    }
    val archivedReports by app.reportArchive.reports.collectAsState()
    val connectorCfg by app.connectorPlugins.config.collectAsState()
    val frontierMacros by app.teachRepeat.macros.collectAsState()
    val mcpA2aState by app.mcpA2aStore.state.collectAsState()
    val fullAutopilot by app.settings.fullAutopilotMode.collectAsState()
    val bgConnected by app.bgHelper.connected.collectAsState()
    val localVScreen by app.localVirtualScreen.state.collectAsState()

    val permAudit = remember(permissionRefreshTick, osConnected) {
        ai.sol.next.os.SolPermissionBootstrap.audit(app)
    }
    val startupReadiness = remember(bgConnected, localVScreen.active, permAudit) {
        ai.sol.next.os.SolPermissionBootstrap.evaluateStartupReadiness(
            bgHelperConnected = bgConnected,
            audit = permAudit,
            localVirtualScreenActive = localVScreen.active,
        )
    }

    // Strictly synchronize voice engine routing with explicit Chat Mode vs Task Mode!
    // Chat Mode = pure conversational voice chat; Task Mode = full phone automation + simultaneous voice steering!
    LaunchedEffect(activeTab, orbitMode, vDisplayActive, rootTurnSummary.liveTaskActive) {
        val inTaskContext = orbitMode == SolOrbitMode.TASK || vDisplayActive || rootTurnSummary.liveTaskActive
        app.liveVoice.setChatOnlyMode(orbitMode == SolOrbitMode.CHAT)
        app.liveVoice.setTaskScreenActive(inTaskContext)
    }

    // Cleanly dismiss soft keyboard whenever opening Drawer, `+` sheet, or switching away from the main canvas.
    // Keep soft keyboard undisturbed when the virtual screen PiP is visible/expanded so users can type follow-up
    // tasks directly without the virtual screen collapsing or fighting keyboard focus!
    val anyOverlaySheetOpen = capabilitySheetOpen ||
        routinesSheetOpen ||
        reportArchiveSheetOpen ||
        connectorPluginsSheetOpen ||
        frontierHubSheetOpen ||
        starPetSheetOpen ||
        superHubSheetOpen ||
        desktopCliSheetOpen ||
        githubSheetOpen ||
        knowledgeVaultSheetOpen ||
        parallelTasksSheetOpen ||
        themeStudioSheetOpen ||
        openMediaSheetOpen ||
        openMapSheetOpen ||
        openOfficeSheetOpen ||
        carDrivingSheetOpen ||
        bluetoothHeadsetSheetOpen ||
        batteryHealthSheetOpen ||
        essentialAppsSheetOpen ||
        trialCreditSheetOpen ||
        flashMiniAppSheetOpen ||
        multiVScreenWallOpen ||
        vscreenPoolSummary.visible ||
        ccSwitchStudioOpen ||
        browserOverlayState.visible

    LaunchedEffect(drawerState.targetValue, anyOverlaySheetOpen, activeTab) {
        if (drawerState.targetValue == DrawerValue.Open || anyOverlaySheetOpen || activeTab != SolTab.CHAT) {
            rootFocusManager.clearFocus(force = true)
            rootKeyboard?.hide()
            val imm = rootHostView.context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            val nativeFocused = rootHostView.rootView?.findFocus()
            if (nativeFocused != null) {
                imm?.hideSoftInputFromWindow(nativeFocused.windowToken, 0)
                nativeFocused.clearFocus()
            } else {
                imm?.hideSoftInputFromWindow(rootHostView.windowToken, 0)
            }
        }
    }

    // Status bar icons: crisp white on live voice dark stage OR when app dark theme is active.
    LaunchedEffect(activeTab, drawerState.targetValue, isThemeDark) {
        val liveStageVisible = activeTab == SolTab.VOICE_LIVE &&
            drawerState.targetValue == DrawerValue.Closed
        onStatusBarLightIconsChanged(isThemeDark || liveStageVisible)
    }

    // Eligibility gate for Tier-3c OEM system voice sheet so delayed failures NEVER pop over the drawer or sheets!
    val voiceSheetEligible = (activeTab == SolTab.CHAT || activeTab == SolTab.TASKS || activeTab == SolTab.VOICE_LIVE) &&
        drawerState.targetValue == DrawerValue.Closed &&
        !anyOverlaySheetOpen
    LaunchedEffect(voiceSheetEligible) {
        onVoiceSheetEligibleChanged(voiceSheetEligible)
    }

    val activeThread = threads.firstOrNull { it.id == activeThreadId } ?: threads.firstOrNull()
    val persistedTurns = activeThread?.turns.orEmpty()
    val isRunning = rootTurnSummary.liveTaskActive

    fun stopIdleVoice() {
        val st = voiceState
        if (st.active || st.phase == SolLiveVoiceEngine.VoicePhase.ERROR) {
            app.liveVoice.stop()
        }
    }

    val activeAgent = remember(agents, activeAgentId) {
        activeAgentId?.let { id -> agents.firstOrNull { it.id == id } }
    }

    fun sendOrSteer(text: String) {
        val clean = text.trim()
        val imgB64 = attachedImageBase64
        val imgBmp = attachedImageBmp
        val imgOcr = attachedImageOcr
        val fileName = attachedFileName
        val fileContent = attachedFileContent
        if (clean.isEmpty() && pendingSnap == null && imgB64 == null && fileContent == null) return
        attachedImageBmp = null
        attachedImageBase64 = null
        attachedImageOcr = ""
        attachedFileName = null
        attachedFileSizeLabel = null
        attachedFileContent = null

        val enrichedTask = buildString {
            append(clean.ifBlank { if (fileName != null) "请结合文件「$fileName」完成处理" else "分析附带图片并协助完成任务" })
            if (!fileContent.isNullOrBlank()) {
                append("\n\n【附带文件：${fileName.orEmpty()}】\n")
                append(fileContent.take(3_500))
            }
        }
        val explicitSnap = pendingSnap ?: if (!imgB64.isNullOrBlank()) {
            ai.sol.next.core.graph.ScreenSnapshot(
                width = imgBmp?.width ?: 1080,
                height = imgBmp?.height ?: 1920,
                imageBase64 = imgB64,
                imageMime = "image/jpeg",
                ocrText = imgOcr,
                qrCodes = emptyList(),
                rustLuma = 0.5f,
                rustEdge = 0.2f,
                captureMs = 1L,
            )
        } else null

        orbitMode = SolOrbitMode.TASK
        activeTab = SolTab.CHAT
        if (isRunning && clean.isNotEmpty() && explicitSnap == null) {
            app.session.steerCurrent(enrichedTask, laneAlias = SolMeshClient.DEFAULT_MODEL)
        } else {
            app.session.submitIntent(enrichedTask, laneAlias = SolMeshClient.DEFAULT_MODEL, explicitSnap = explicitSnap)
        }
    }

    fun submitChatOnlyText(text: String) {
        val clean = text.trim()
        val imgB64 = attachedImageBase64
        val imgOcr = attachedImageOcr
        val fileName = attachedFileName
        val fileContent = attachedFileContent
        if (clean.isEmpty() && imgB64.isNullOrBlank() && fileContent.isNullOrBlank()) return
        attachedImageBmp = null
        attachedImageBase64 = null
        attachedImageOcr = ""
        attachedFileName = null
        attachedFileSizeLabel = null
        attachedFileContent = null

        dismissedChatTurnId = null
        orbitMode = SolOrbitMode.CHAT
        activeTab = SolTab.CHAT
        // Zero-token in-chat Starling Pet companion commands ("摸摸阿比比" / "喝水打卡" / "开启25分钟专注")
        if (imgB64 == null && fileContent == null) {
            val petReply = runCatching { app.starPet.tryHandleCommand(clean) }.getOrNull()
            if (!petReply.isNullOrBlank()) {
                app.tokenSaver.recordExternalZeroTokenSave(700L)
                app.conversations.upsertTurn(
                    threadId = app.conversations.activeThreadId.value,
                    turn = SolConversationStore.PersistedTurn(
                        id = "pet_${System.currentTimeMillis()}",
                        intentText = clean,
                        replyText = petReply,
                        routeInfo = "对话 · 星光伴生",
                        system0Fast = true,
                        totalMs = 1L,
                    ),
                )
                return
            }
            // Zero-token 0ms direct launcher for Sol Next's built-in open-source OS modules
            // Strictly requires an explicit launch verb so normal words like "music"/"word"/"map"/"files" NEVER hijack chat!
            val lowerClean = clean.lowercase()
            val launchVerb = """(?:打开|开启|进入|启动|切到|切换到|open\s+|launch\s+|start\s+)"""
            val viewVerb = """(?:打开|开启|进入|启动|查看|检测|open\s+|launch\s+|show\s+|check\s+)"""
            val launchedBuiltIn: String? = when {
                lowerClean.matches(Regex("""^$launchVerb\s*(拨号盘|电话拨号|拨号器|dialer)$""")) -> {
                    essentialInitialApp = ai.sol.next.osapps.EssentialAppKind.DIALER
                    essentialAppsSheetOpen = true
                    "已为你打开内置拨号盘 📞"
                }
                lowerClean.matches(Regex("""^$launchVerb\s*(计算器|科学计算器|calculator)$""")) -> {
                    essentialInitialApp = ai.sol.next.osapps.EssentialAppKind.CALCULATOR
                    essentialAppsSheetOpen = true
                    "已为你打开内置科学计算器 🧮"
                }
                lowerClean.matches(Regex("""^$launchVerb\s*(时钟|世界时钟|秒表|倒计时|计时器|clock|timer)$""")) -> {
                    essentialInitialApp = ai.sol.next.osapps.EssentialAppKind.CLOCK
                    essentialAppsSheetOpen = true
                    "已为你打开内置时钟与秒表 ⏰"
                }
                lowerClean.matches(Regex("""^$launchVerb\s*(日历|月历|calendar)$""")) -> {
                    essentialInitialApp = ai.sol.next.osapps.EssentialAppKind.CALENDAR
                    essentialAppsSheetOpen = true
                    "已为你打开内置月历 📅"
                }
                lowerClean.matches(Regex("""^$launchVerb\s*(录音|录音机|语音备忘录|recorder)$""")) -> {
                    essentialInitialApp = ai.sol.next.osapps.EssentialAppKind.RECORDER
                    essentialAppsSheetOpen = true
                    "已为你打开内置录音机 🎙️"
                }
                lowerClean.matches(Regex("""^$launchVerb\s*(手电筒|指南针|水平仪|传感器工具|flashlight|compass)$""")) -> {
                    essentialInitialApp = ai.sol.next.osapps.EssentialAppKind.TOOLS_SENSORS
                    essentialAppsSheetOpen = true
                    "已为你打开手电筒与指南针工具箱 🔦"
                }
                lowerClean.matches(Regex("""^$launchVerb\s*(浏览器|内置浏览器|隐私浏览器|轻浏览器|browser)$""")) -> {
                    essentialInitialApp = ai.sol.next.osapps.EssentialAppKind.BROWSER
                    essentialAppsSheetOpen = true
                    "已为你打开内置隐私浏览器 🌐"
                }
                lowerClean.matches(Regex("""^$launchVerb\s*(文件管理|文件管理器|我的文件|files)$""")) -> {
                    essentialInitialApp = ai.sol.next.osapps.EssentialAppKind.FILES
                    essentialAppsSheetOpen = true
                    "已为你打开内置文件管理器 📁"
                }
                lowerClean.matches(Regex("""^$launchVerb\s*(开源音乐|音乐播放器|听歌|电台|music)$""")) -> {
                    openMediaInitialTab = 0
                    openMediaSheetOpen = true
                    "已为你打开内置开源音乐播放器 🎵"
                }
                lowerClean.matches(Regex("""^$launchVerb\s*(开源视频|视频播放器|看视频|媒体爬虫|video)$""")) -> {
                    openMediaInitialTab = 1
                    openMediaSheetOpen = true
                    "已为你打开内置开源视频播放器 🎬"
                }
                lowerClean.matches(Regex("""^$launchVerb\s*(开源地图|导航地图|地图导航|osm地图|map)$""")) -> {
                    openMapSheetOpen = true
                    "已为你打开内置开源导航地图 🗺️"
                }
                lowerClean.matches(Regex("""^$launchVerb\s*(开源wps|开源办公|办公套件|文档编辑|word|excel|ppt|表格|演示|wps)$""")) -> {
                    openOfficeInitialTab = when {
                        lowerClean.contains("excel") || lowerClean.contains("表格") -> 1
                        lowerClean.contains("ppt") || lowerClean.contains("演示") -> 2
                        else -> 0
                    }
                    openOfficeSheetOpen = true
                    "已为你打开内置办公文档工坊 📄"
                }
                lowerClean.matches(Regex("""^$launchVerb\s*(车载模式|驾驶模式|车机模式|车机投屏|android\s*auto|car\s*mode)$""")) -> {
                    carDrivingSheetOpen = true
                    "已为你切入防眩光车载驾驶模式（支持多协议车机投屏）🚗"
                }
                lowerClean.matches(Regex("""^$viewVerb\s*(蓝牙耳机|耳机中心|耳机设置|耳机唤醒|找耳机|bluetooth\s*headset)$""")) -> {
                    bluetoothHeadsetSheetOpen = true
                    "已为你打开蓝牙耳机中心 🎧"
                }
                lowerClean.matches(Regex("""^$viewVerb\s*(电池健康|电池健康度|电池检测|电池诊断|电池状态|电池寿命|battery\s*health)$""")) -> {
                    batteryHealthSheetOpen = true
                    "已为你打开电池健康度检测 🔋"
                }
                lowerClean.matches(Regex("""^$launchVerb\s*(主题|主题工坊|主题风格|换肤|换个主题|theme)$""")) -> {
                    themeStudioSheetOpen = true
                    "已为你打开开源主题与界面风格工坊 🎨"
                }
                else -> null
            }
            if (launchedBuiltIn != null) {
                app.tokenSaver.recordExternalZeroTokenSave(650L)
                runCatching { android.widget.Toast.makeText(app, launchedBuiltIn, android.widget.Toast.LENGTH_SHORT).show() }
                return
            }
        }
        app.session.converse(
            text = clean,
            speakReply = voiceState.active || app.settings.voiceAutoSpeak.value,
            attachedImageBase64 = imgB64,
            attachedImageOcr = imgOcr,
            attachedFileName = fileName,
            attachedFileContent = fileContent,
            onFinished = { _, error ->
                if (error == SolMeshClient.MISSING_API_KEY_MESSAGE) {
                    app.liveVoice.dismissError()
                    settingsInitialSheet = "model"
                    activeTab = SolTab.SETTINGS
                }
            },
        )
    }

    fun submitHomeText(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        dismissedChatTurnId = null
        activeTab = SolTab.CHAT
        if (orbitMode == SolOrbitMode.TASK || isRunning) {
            sendOrSteer(clean)
        } else {
            submitChatOnlyText(clean)
        }
    }

    fun openVoiceLiveScreen() {
        activeTab = SolTab.VOICE_LIVE
        if (!voiceState.active) {
            onRequestVoice()
        }
    }

    fun toggleInChatSimultaneousVoice() {
        if (voiceState.active) {
            app.liveVoice.stop()
        } else {
            onRequestVoice()
        }
    }

    // Auto-switch to Task Mode when a real phone task starts (keep VOICE_LIVE untouched if user is in Live voice!)
    LaunchedEffect(rootTurnSummary.liveTaskId) {
        if (rootTurnSummary.liveTaskActive) {
            orbitMode = SolOrbitMode.TASK
            if (activeTab != SolTab.CHAT && activeTab != SolTab.TASKS && activeTab != SolTab.VOICE_LIVE) {
                activeTab = SolTab.CHAT
            }
        }
    }
    val anySheetAbovePip = drawerState.targetValue == DrawerValue.Open ||
        anyOverlaySheetOpen ||
        loginSheetOpen ||
        addCustomModelDialogOpen
    // Cleanly sync floating PiP lifecycle across tab switches, drawer/sheets, async startup, and virtual display close!
    LaunchedEffect(activeTab, vDisplayActive, pipExpanded, pipHidden, isRunning, preparingVirtualDisplay, anySheetAbovePip) {
        val onMainCanvas = activeTab == SolTab.CHAT || activeTab == SolTab.TASKS || activeTab == SolTab.VOICE_LIVE
        if (!onMainCanvas || anySheetAbovePip) {
            if (pipExpanded) app.session.setVirtualPhoneExpanded(false)
        }
        if (!vDisplayActive && !pipExpanded && !preparingVirtualDisplay) {
            explicitFloatingPip = false
            if (!isRunning && pipHidden) app.session.setVirtualPhoneHidden(false)
        }
    }
    // Viewing a finished task on main screen clears report notification.
    LaunchedEffect(activeTab, rootTurnSummary.sessionTurnId, rootTurnSummary.sessionTurnActive) {
        val tid = rootTurnSummary.sessionTurnId
        if (activeTab == SolTab.CHAT || activeTab == SolTab.TASKS) {
            ai.sol.next.bg.SolBgTaskService.clearTaskReportNotice(app)
            if (tid != null && !rootTurnSummary.sessionTurnActive) dismissedTaskPillId = tid
        }
    }
    LaunchedEffect(requestedTab, incomingIntent, incomingTaskMode) {
        val wantsTaskMode = incomingTaskMode || requestedTab == SolTab.TASKS
        if (wantsTaskMode) {
            // Codex #2 P2 #25: Set Task mode BEFORE prefilling so tapping Send dispatches in Task mode!
            orbitMode = SolOrbitMode.TASK
        }
        if (requestedTab != null) {
            if (requestedTab != SolTab.CHAT && requestedTab != SolTab.TASKS && requestedTab != SolTab.VOICE_LIVE) {
                stopIdleVoice()
            }
            activeTab = requestedTab
            onConsumeRequestedTab()
        }
        if (!incomingIntent.isNullOrBlank()) {
            // Security fix (#8): NEVER auto-execute external ACTION_SEND / EXTRA_TEXT / EXTRA_INITIAL_INTENT without user tap!
            val switchingFromSubTab = activeTab != SolTab.CHAT && activeTab != SolTab.TASKS
            activeTab = if (wantsTaskMode) SolTab.TASKS else SolTab.CHAT
            if (switchingFromSubTab) {
                kotlinx.coroutines.yield()
            }
            ai.sol.next.canvas.orbit.SolComposerPrefillBus.requestPrefill(incomingIntent)
            onConsumeIncoming()
            runCatching {
                android.widget.Toast.makeText(
                    app,
                    if (wantsTaskMode) "已切换至任务模式并填入指令，请核对后点击发送" else "已将外部内容填入输入框，请核对后点击发送",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
        }
        if (incomingTaskMode) {
            onConsumeIncomingTaskMode()
        }
    }
    LaunchedEffect(openCallsInitially) {
        if (openCallsInitially) {
            stopIdleVoice()
            activeTab = SolTab.CALL
            onConsumeOpenCalls()
        }
    }
    LaunchedEffect(openStarPetInitially) {
        if (openStarPetInitially) {
            starPetSheetOpen = true
            onConsumeOpenStarPet()
        }
    }
    LaunchedEffect(openDesktopCliInitially) {
        if (openDesktopCliInitially) {
            desktopCliSheetOpen = true
            onConsumeOpenDesktopCli()
        }
    }
    LaunchedEffect(openPluginPlazaInitially) {
        if (openPluginPlazaInitially) {
            settingsInitialSheet = "plugin_plaza"
            activeTab = SolTab.SETTINGS
            onConsumeOpenPluginPlaza()
        }
    }

    // Notice + Battery cue ONLY — zero automatic ClipboardManager reads (eliminates Android 16 toast spam!).
    val magicCue = remember(permissionRefreshTick, activeTab, isRunning) {
        if (isRunning) null else runCatching {
            val latestNotice = ai.sol.next.personal.SolNoticeListenerService.peekLatestNoticeHint()
            val bm = app.getSystemService(android.os.BatteryManager::class.java)
            val pct = bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 1..100 } ?: 100
            SolMagicCueEngine.evaluate(latestNoticeText = latestNotice, clipboardText = "", batteryPct = pct)
        }.getOrNull()
    }
    val activeMagicCue = magicCue?.takeIf { it.payload != dismissedCuePayload }

    val callActive = callState.phase != ai.sol.next.calls.CallPhase.IDLE
    val vsStatus by app.session.virtualScreenStatus.collectAsState()
    val resolvedAppLabel = remember(vsStatus.topAppLabel, vsStatus.topPackage) {
        val raw = vsStatus.topAppLabel.ifBlank {
            if (vsStatus.topPackage.isNotBlank()) friendlyVirtualAppName(vsStatus.topPackage) else ""
        }
        localizeAppLabel(raw)
    }
    val virtualScreen = SolVirtualScreenStatus(
        active = vsStatus.active || vDisplayActive,
        ready = vsStatus.helperConnected && vsStatus.enabled,
        appName = resolvedAppLabel,
    )

    fun showToast(msg: String) {
        runCatching { android.widget.Toast.makeText(app, msg, android.widget.Toast.LENGTH_SHORT).show() }
    }

    fun toggleNotificationReadout() {
        val next = !notificationReadoutEnabled
        app.settings.setNotificationVoiceReadout(next)
        if (next) {
            if (!app.notificationReader.isNotificationAccessEnabled()) {
                showToast("已开启通知语音朗读 · 请勾选 Sol Next 的通知读取权限")
                app.notificationReader.openNotificationAccessSettings()
            } else {
                showToast("✓ 通知语音朗读已开启（开车 / 休息自动播报）")
                app.notificationReader.speakTestSample()
            }
        } else {
            app.notificationReader.stop()
            showToast("已关闭通知语音朗读")
        }
    }

    fun selectGeminiMode(target: SolOrbitMode) {
        orbitMode = target
        activeTab = SolTab.CHAT
        if (target == SolOrbitMode.TASK) {
            // Entering Task Mode prepares the Background Virtual Screen strictly inside Sol Next AND
            // speculatively pre-warms TLS 1.3 + KV Cache prefix + initial UI tree while the user types/speaks!
            app.session.onWakeupPrewarm(source = "task_mode_enter", warmKv = true)
            if (virtualScreen.active) {
                explicitFloatingPip = true
                app.session.setVirtualPhoneHidden(false)
                app.session.setVirtualPhoneExpanded(false)
            } else {
                preparingVirtualDisplay = true
                app.session.setVirtualPhoneHidden(false)
                app.session.prepareTaskVirtualDisplay(expandWhenReady = false) { msg ->
                    preparingVirtualDisplay = false
                    explicitFloatingPip = app.session.virtualDisplayActive.value
                    showToast(msg)
                }
            }
        } else {
            preparingVirtualDisplay = false
            if (pipExpanded) app.session.setVirtualPhoneExpanded(false)
            if (!virtualScreen.active) explicitFloatingPip = false
        }
    }

    fun openFullVirtualOverlay() {
        activeTab = SolTab.CHAT
        app.session.setVirtualPhoneHidden(false)
        if (virtualScreen.active) {
            explicitFloatingPip = true
            app.session.setVirtualPhoneExpanded(true)
        } else {
            preparingVirtualDisplay = true
            showToast("正在启动后台独立虚拟屏…")
            app.session.prepareTaskVirtualDisplay(expandWhenReady = true) { msg ->
                preparingVirtualDisplay = false
                explicitFloatingPip = app.session.virtualDisplayActive.value
                showToast(msg)
            }
        }
    }

    // System Back: unwind top-most overlay/drawer/dialog first, then sub-screens -> Screen 1 -> stop voice.
    val drawerOpen = drawerState.isOpen
    val backConsumable = pendingScreenRadarConfirm || pendingDeepLinkConfirm != null || pendingDeleteReport != null || editingReportTarget != null ||
        exportingReportTarget != null || loginSheetOpen || addCustomModelDialogOpen || drawerOpen ||
        anyOverlaySheetOpen || callHistoryOpen || activeTab != SolTab.CHAT || voiceState.active
    BackHandler(enabled = backConsumable) {
        when {
            pendingScreenRadarConfirm -> onConsumePendingScreenRadar()
            pendingDeepLinkConfirm != null -> onConsumePendingDeepLink()
            pendingDeleteReport != null -> pendingDeleteReport = null
            exportingReportTarget != null -> exportingReportTarget = null
            editingReportTarget != null -> editingReportTarget = null
            browserOverlayState.visible -> app.interactiveBrowser.close()
            ccSwitchStudioOpen -> ccSwitchStudioOpen = false
            multiVScreenWallOpen || vscreenPoolSummary.visible -> {
                multiVScreenWallOpen = false
                app.vscreenPool.setWallVisible(false)
            }
            trialCreditSheetOpen -> trialCreditSheetOpen = false
            flashMiniAppSheetOpen -> {
                flashMiniAppSheetOpen = false
                app.miniAppStore.consumePendingOpenMiniApp()
            }
            addCustomModelDialogOpen -> {
                addCustomModelDialogOpen = false
                editingCustomProfile = null
            }
            loginSheetOpen -> loginSheetOpen = false
            drawerOpen -> scope.launch { drawerState.close() }
            essentialAppsSheetOpen -> essentialAppsSheetOpen = false
            batteryHealthSheetOpen -> batteryHealthSheetOpen = false
            bluetoothHeadsetSheetOpen -> bluetoothHeadsetSheetOpen = false
            carDrivingSheetOpen -> carDrivingSheetOpen = false
            openOfficeSheetOpen -> openOfficeSheetOpen = false
            openMapSheetOpen -> openMapSheetOpen = false
            openMediaSheetOpen -> openMediaSheetOpen = false
            themeStudioSheetOpen -> themeStudioSheetOpen = false
            desktopCliSheetOpen -> desktopCliSheetOpen = false
            githubSheetOpen -> githubSheetOpen = false
            knowledgeVaultSheetOpen -> knowledgeVaultSheetOpen = false
            parallelTasksSheetOpen -> parallelTasksSheetOpen = false
            frontierHubSheetOpen -> frontierHubSheetOpen = false
            starPetSheetOpen -> starPetSheetOpen = false
            superHubSheetOpen -> superHubSheetOpen = false
            reportArchiveSheetOpen -> reportArchiveSheetOpen = false
            connectorPluginsSheetOpen -> connectorPluginsSheetOpen = false
            callHistoryOpen -> callHistoryOpen = false
            routinesSheetOpen -> routinesSheetOpen = false
            capabilitySheetOpen -> capabilitySheetOpen = false
            activeTab == SolTab.CONTROL -> activeTab = SolTab.SETTINGS
            activeTab != SolTab.CHAT -> activeTab = SolTab.CHAT
            voiceState.active -> app.liveVoice.stop()
        }
    }

    fun handlePushToFeishu(title: String, reportText: String) {
        if (!connectorCfg.feishuConnected) {
            connectorPluginsSheetOpen = true
            showToast("请先配置飞书群机器人 Webhook 或自建应用")
            return
        }
        showToast("正在推送至飞书…")
        app.session.pushReportToFeishu(title, reportText) { res ->
            showToast(res.message)
        }
    }

    fun handlePushToWechat(title: String, reportText: String) {
        app.session.pushReportToWechat(title, reportText) { _, msg ->
            showToast(msg)
        }
    }

    fun openTab(tab: SolTab) {
        if (tab == SolTab.CALL) {
            stopIdleVoice()
            app.calls.preWarmVoicePipelineAsync()
        }
        activeTab = tab
        scope.launch { drawerState.close() }
    }

    fun startFreshChat(closeDrawer: Boolean = false) {
        if (pipExpanded) app.session.setVirtualPhoneExpanded(false)
        attachedImageBmp = null
        attachedImageBase64 = null
        attachedImageOcr = ""
        attachedImageBusy = false
        attachedFileName = null
        attachedFileSizeLabel = null
        attachedFileContent = null
        app.session.setActiveAgent(null)
        orbitMode = SolOrbitMode.CHAT
        app.conversations.createNewThread()
        if (closeDrawer) {
            openTab(SolTab.CHAT)
        } else {
            activeTab = SolTab.CHAT
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = activeTab == SolTab.CHAT || activeTab == SolTab.TASKS || drawerOpen,
        scrimColor = DawnTokens.Scrim,
        drawerContent = {
            SolOrbitNavDrawer(
                isDark = isThemeDark,
                mode = orbitMode,
                activeTab = activeTab,
                activeModelName = activeModelName,
                currentAccount = userAccount,
                threads = threads,
                activeThreadId = activeThreadId,
                agents = agents,
                archivedReportCount = archivedReports.size,
                virtualScreenActive = virtualScreen.active,
                taskRunning = rootTurnSummary.sessionTurnActive,
                notificationReadoutEnabled = notificationReadoutEnabled,
                activeRoutineCount = routines.count { it.enabled },
                onCloseDrawer = { scope.launch { drawerState.close() } },
                onOpenLogin = {
                    scope.launch { drawerState.close() }
                    loginSheetOpen = true
                },
                onSelectMode = { m ->
                    scope.launch { drawerState.close() }
                    selectGeminiMode(m)
                },
                onNewChat = {
                    startFreshChat(closeDrawer = true)
                },
                onOpenLibrary = {
                    scope.launch { drawerState.close() }
                    reportArchiveSheetOpen = true
                },
                onSelectTab = ::openTab,
                onOpenVirtualScreen = {
                    scope.launch { drawerState.close() }
                    orbitMode = SolOrbitMode.TASK
                    openFullVirtualOverlay()
                },
                onOpenOrbitVoice = {
                    scope.launch { drawerState.close() }
                    openVoiceLiveScreen()
                },
                onToggleNotificationReadout = {
                    scope.launch { drawerState.close() }
                    toggleNotificationReadout()
                },
                onOpenAutomations = {
                    openTab(SolTab.TASK_CENTER)
                },
                onOpenOpenMedia = {
                    scope.launch { drawerState.close() }
                    openMediaInitialTab = 0
                    openMediaSheetOpen = true
                },
                onOpenOpenMap = {
                    scope.launch { drawerState.close() }
                    openMapSheetOpen = true
                },
                onOpenOfficeWps = {
                    scope.launch { drawerState.close() }
                    openOfficeInitialTab = 0
                    openOfficeSheetOpen = true
                },
                onOpenCarDriving = {
                    scope.launch { drawerState.close() }
                    carDrivingSheetOpen = true
                },
                onOpenBluetoothHeadset = {
                    scope.launch { drawerState.close() }
                    bluetoothHeadsetSheetOpen = true
                },
                onOpenBatteryHealth = {
                    scope.launch { drawerState.close() }
                    batteryHealthSheetOpen = true
                },
                onOpenEssentialApps = {
                    scope.launch { drawerState.close() }
                    essentialInitialApp = null
                    essentialAppsSheetOpen = true
                },
                onOpenThemeStudio = {
                    scope.launch { drawerState.close() }
                    themeStudioSheetOpen = true
                },
                onLaunchGem = { gem ->
                    initialAgentId = gem.id
                    openTab(SolTab.AGENTS)
                },
                onSelectThread = { id ->
                    if (pipExpanded) app.session.setVirtualPhoneExpanded(false)
                    app.conversations.selectThread(id)
                    openTab(SolTab.CHAT)
                },
                onRequestDeleteThread = { th ->
                    app.conversations.deleteThread(th.id)
                    showToast("已删除对话")
                },
            )
        },
    ) {
        // Hoist a single OrbitPalette instance for the entire root shell & modal sheets
        val orbitPalette = ai.sol.next.canvas.orbit.rememberOrbitPalette(isThemeDark)
        Box(Modifier.fillMaxSize().background(orbitPalette.bg)) {
            // Normalize SolTab.CHAT & SolTab.TASKS to the same AnimatedContent route key so switching between
            // Chat and Task modes NEVER tears down & remounts SolOrbitMainScreen / EditText (preserving draft
            // text, IME connection, and SolComposerPrefillBus across mode switches and external intents!).
            val animatedScreenTab = if (activeTab == SolTab.TASKS) SolTab.CHAT else activeTab
            AnimatedContent(
                targetState = animatedScreenTab,
                transitionSpec = {
                    val forward = targetState.depth() >= initialState.depth()
                    val dir = if (forward) 1 else -1
                    (
                        slideInHorizontally(tween(260, easing = FastOutSlowInEasing)) { w -> dir * w / 5 } +
                            fadeIn(tween(210, delayMillis = 20)) +
                            scaleIn(tween(260), initialScale = if (forward) 0.985f else 1.015f)
                        ).togetherWith(
                        slideOutHorizontally(tween(220, easing = FastOutSlowInEasing)) { w -> -dir * w / 8 } +
                            fadeOut(tween(160)) +
                            scaleOut(tween(220), targetScale = if (forward) 1.01f else 0.985f),
                    )
                },
                label = "orbit_screens",
            ) { tab ->
                when (tab) {
                    // --- Unified Sol Next Workspace (`对话 | 任务` + Top-Left Model Dropdown + Virtual Screen + On-Device Realtime Voice) ---
                    SolTab.CHAT, SolTab.TASKS -> SolLiveTurnScope(
                        liveTurnFlow = app.session.liveTurn,
                        activeThreadId = activeThreadId,
                        dismissedTaskPillId = dismissedTaskPillId,
                    ) { liveTurn, chatTurn, taskPill ->
                        SolOrbitMainScreen(
                            isDark = isThemeDark,
                        mode = orbitMode,
                        onSelectMode = ::selectGeminiMode,
                        activeModelName = activeModelName,
                        activeProfileId = activeModelProfileId,
                        customProfiles = customModelProfiles,
                        deepseekEffort = deepseekEffort,
                        currentAccount = userAccount,
                        activeThreadId = activeThreadId,
                        otaState = otaState,
                        taskPill = taskPill,
                        persistedTurns = persistedTurns,
                        liveTurn = liveTurn,
                        chatTurn = chatTurn,
                        richGenUi = richGenUi,
                        virtualScreen = virtualScreen,
                        virtualFrameFlow = app.session.virtualPhoneFrames,
                        showInlineVirtualCard = false,
                        activeAgent = activeAgent,
                        agents = agents,
                        onSelectAgent = { agId ->
                            app.session.setActiveAgent(agId)
                            if (agId == null) {
                                showToast("已退出专属智能体")
                            } else {
                                val nm = agents.firstOrNull { it.id == agId }?.name.orEmpty()
                                if (nm.isNotBlank()) showToast("✓ 已切换智能体「$nm」")
                            }
                        },
                        attachedImage = attachedImageBmp,
                        attachedImageBusy = attachedImageBusy,
                        attachedFileName = attachedFileName,
                        attachedFileSizeLabel = attachedFileSizeLabel,
                        onRemoveAttachedImage = {
                            attachedImageBmp = null
                            attachedImageBase64 = null
                            attachedImageOcr = ""
                        },
                        onRemoveAttachedFile = {
                            attachedFileName = null
                            attachedFileSizeLabel = null
                            attachedFileContent = null
                        },
                        voiceState = voiceState,
                        micAmplitudeFlow = app.liveVoice.micAmplitudeFlow,
                        aiAmplitudeFlow = app.liveVoice.aiAmplitudeFlow,
                        micMuted = micMuted,
                        onOpenDrawer = {
                            scope.launch { drawerState.open() }
                        },
                        onNewChat = {
                            startFreshChat(closeDrawer = false)
                        },
                        onOpenAccount = { loginSheetOpen = true },
                        onOpenReportArchive = { reportArchiveSheetOpen = true },
                        onSelectProfile = { id ->
                            if (id == ai.sol.next.settings.SolSettingsStore.BUILTIN_CHARITY_QUOTA ||
                                id == ai.sol.next.settings.SolSettingsStore.BUILTIN_DEEPSEEK_FLASH ||
                                id == ai.sol.next.settings.SolSettingsStore.BUILTIN_DEEPSEEK_PRO
                            ) {
                                editingCustomProfile = null
                                addCustomModelDialogOpen = true
                                showToast("请配置自有模型 API Key 或本地模型")
                            } else {
                                app.settings.selectModelProfile(id)
                                // Pre-warm DNS + TLS 1.3 + HTTP/2 immediately for ANY newly selected custom/BYOK model!
                                app.appScope.launch(Dispatchers.IO) { runCatching { app.mesh.warmConnections() } }
                                val label = customModelProfiles.firstOrNull { it.id == id }?.displayName ?: "自定义模型"
                                showToast("已切换模型：$label")
                            }
                        },
                        onDeleteCustomProfile = { id ->
                            app.settings.deleteCustomModelProfile(id)
                            runCatching { app.ccSwitch.deleteProfile("settings_$id") }
                            showToast("已删除自定义模型")
                        },
                        onRequestAddCustomModel = {
                            editingCustomProfile = null
                            addCustomModelDialogOpen = true
                        },
                        onOpenModelSettings = {
                            ccSwitchInitialTab = 0
                            ccSwitchStudioOpen = true
                        },
                        trialRemainingLabel = trialRemainingLabel,
                        onOpenTrialCredit = { trialCreditSheetOpen = true },
                        onSelectQuickEffort = { eff ->
                            app.settings.setDeepseekEffort(eff)
                            val modeLabel = when (eff.trim().lowercase()) {
                                "medium", "balanced" -> "标准模式"
                                "high", "deep", "max" -> "深度模式"
                                else -> "极速模式"
                            }
                            showToast("已切换为$modeLabel")
                        },
                        onQuickSwitchModelId = { profileId, newModelId ->
                            val updated = app.settings.quickSwitchModelId(profileId, newModelId)
                            if (updated != null) {
                                showToast("✓ 已切换模型为「${updated.modelId}」")
                            }
                        },
                        onEditCustomProfile = { profile ->
                            editingCustomProfile = profile
                            addCustomModelDialogOpen = true
                        },
                        onOpenPlusMenu = { capabilitySheetOpen = true },
                        onTriggerOtaUpgrade = { app.otaManager.reopenUpdatePopup() },
                        onDismissOtaBanner = { app.otaManager.dismissBannerForCurrentUpdate() },
                        onSubmitChat = ::submitChatOnlyText,
                        onSubmitTask = ::sendOrSteer,
                        onStopCurrent = { app.session.stopCurrent() },
                        onOpenVirtualPhoneOverlay = {
                            orbitMode = SolOrbitMode.TASK
                            openFullVirtualOverlay()
                        },
                        onBringVirtualToMain = {
                            app.session.bringVirtualPhoneToFront()
                            app.session.setVirtualPhoneExpanded(false)
                        },
                        onCloseVirtualDisplay = {
                            app.session.closeVirtualDisplay()
                            explicitFloatingPip = false
                        },
                        starPetState = starPetState,
                        onOpenStarPet = { starPetSheetOpen = true },
                        onPetHead = { app.starPet.petHead() },
                        onFeedPet = { app.starPet.feedStardust() },
                        onOpenSuperHub = { superHubSheetOpen = true },
                        savedLanguageCode = appLanguageCode,
                        onSelectAppLanguage = { code -> app.settings.setAppLanguage(code) },
                        onOpenFlashMiniApps = { flashMiniAppSheetOpen = true },
                        runningParallelCount = runningParallelCount,
                        onOpenParallelTasks = { parallelTasksSheetOpen = true },
                        onOpenDesktopCli = { desktopCliSheetOpen = true },
                        onOpenKnowledgeVault = { knowledgeVaultSheetOpen = true },
                        onOpenThemeStudio = { themeStudioSheetOpen = true },
                        nowPlayingTitle = openMediaState.currentAudio?.title,
                        nowPlayingActive = openMediaState.isAudioPlaying,
                        onToggleMusicPlayPause = { app.openMedia.togglePlayPause() },
                        onNextMusicTrack = { app.openMedia.nextAudio() },
                        onOpenMusicPlayer = {
                            openMediaInitialTab = 0
                            openMediaSheetOpen = true
                        },
                        onOpenVideoPlayer = {
                            openMediaInitialTab = 1
                            openMediaSheetOpen = true
                        },
                        onOpenMapNav = { openMapSheetOpen = true },
                        onOpenOfficeWps = {
                            openOfficeInitialTab = 0
                            openOfficeSheetOpen = true
                        },
                        onOpenCarDriving = { carDrivingSheetOpen = true },
                        onOpenBluetoothHeadset = { bluetoothHeadsetSheetOpen = true },
                        onOpenBatteryHealth = { batteryHealthSheetOpen = true },
                        onOpenEssentialApp = { key ->
                            essentialInitialApp = when (key) {
                                "dialer" -> ai.sol.next.osapps.EssentialAppKind.DIALER
                                "calculator" -> ai.sol.next.osapps.EssentialAppKind.CALCULATOR
                                "clock" -> ai.sol.next.osapps.EssentialAppKind.CLOCK
                                "calendar" -> ai.sol.next.osapps.EssentialAppKind.CALENDAR
                                "recorder" -> ai.sol.next.osapps.EssentialAppKind.RECORDER
                                "sensors" -> ai.sol.next.osapps.EssentialAppKind.TOOLS_SENSORS
                                "browser" -> ai.sol.next.osapps.EssentialAppKind.BROWSER
                                "files" -> ai.sol.next.osapps.EssentialAppKind.FILES
                                else -> null
                            }
                            essentialAppsSheetOpen = true
                        },
                        multiVScreenCount = vscreenPoolSummary.slotCount,
                        onOpenMultiVirtualScreen = { multiVScreenWallOpen = true },
                        onToggleInChatVoice = ::toggleInChatSimultaneousVoice,
                        onOpenOrbitVoice = ::openVoiceLiveScreen,
                        onToggleVoiceMute = {
                            val m = app.liveVoice.toggleMicMuted()
                            showToast(if (m) "已静音麦克风" else "已恢复麦克风收音")
                        },
                        onStopVoice = {
                            app.liveVoice.stop()
                            app.liveVoice.setMicMuted(false)
                        },
                        onSpeakReply = { txt -> app.voiceSpeaker.speak(txt, force = true) },
                        onCopyText = { txt ->
                            val cm = app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                            cm?.setPrimaryClip(android.content.ClipData.newPlainText("sol_reply", txt))
                            showToast("已复制到剪贴板")
                        },
                        onFeedback = { intent, positive ->
                            if (positive) {
                                runCatching {
                                    app.titansMemory.observeAndMemorize(
                                        topic = "偏好正向反馈",
                                        content = "用户认可针对「${intent.take(36)}」的回复风格与结果",
                                        category = "偏好",
                                    )
                                }
                            }
                            showToast(if (positive) "感谢认可，已记住你的偏好" else "已记录反馈，可点击刷新重试")
                        },
                        onRegenerate = { prompt, isTask ->
                            if (isTask) sendOrSteer(prompt) else submitChatOnlyText(prompt)
                        },
                        onEditAndResendUserMessage = { turnId, editedText ->
                            app.session.editAndResendUserMessage(turnId, editedText)
                        },
                        onPushToFeishu = ::handlePushToFeishu,
                        onPushToWechat = ::handlePushToWechat,
                        onExportReport = { title, body ->
                            exportingReportTarget = ai.sol.next.core.chat.SolTaskReportStore.TaskReportRecord(
                                id = "chat_exp",
                                threadId = activeThreadId,
                                roundIndex = persistedTurns.size.coerceAtLeast(1),
                                title = title,
                                reportText = body,
                            )
                        },
                        onSaveRoutine = { title, intent ->
                            val res = app.routineStore.upsert(
                                ai.sol.next.personal.SolRoutine(
                                    id = "",
                                    title = title.ifBlank { intent.take(18) },
                                    prompt = intent,
                                    hour = 9,
                                    minute = 0,
                                    repeatDaily = true,
                                    enabled = true,
                                ),
                            )
                            when (res) {
                                is ai.sol.next.personal.SolRoutineStore.UpsertResult.Saved -> {
                                    ai.sol.next.personal.SolRoutineScheduler.schedule(app, res.routine)
                                    showToast("✓ 已设为每天 09:00 定时任务")
                                }
                                is ai.sol.next.personal.SolRoutineStore.UpsertResult.Rejected -> showToast(res.reason)
                            }
                        },
                        onSaveSkill = { title, intent, logs ->
                            app.teachRepeat.captureFromCompletedTask(title = title, intent = intent, stepLogs = logs)
                            showToast("✓ 已沉淀为可复用自动化技能")
                        },
                        onPublishMediaToPlatform = { att, platform ->
                            val label = ai.sol.next.superapp.SolSocialMediaPublishEngine.platformLabel(platform)
                            showToast("正在把作品送入 $label 发布流程…")
                            app.session.publishMediaAttachmentToPlatform(att, platform)
                        },
                        onSaveMediaToGallery = { att ->
                            scope.launch {
                                val res = app.fileAssistant.saveEntryToPhoneGallery(att.fileId)
                                showToast(
                                    if (res.isSuccess) "✓ 已保存到手机相册最新位"
                                    else "保存失败：${res.exceptionOrNull()?.message ?: "文件不存在"}",
                                )
                            }
                        },
                        onShareMediaSystem = { att ->
                            val (_, msg) = app.fileAssistant.shareEntry(att.fileId, targetApp = "", caption = att.prompt)
                            showToast(msg)
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    }

                    // --- Sol Next Full-Screen Realtime Voice (with Chat/Task Mode Toggle + Simultaneous Task & Virtual Screen Preview) ---
                    SolTab.VOICE_LIVE -> SolLiveTurnScope(
                        liveTurnFlow = app.session.liveTurn,
                        activeThreadId = activeThreadId,
                        dismissedTaskPillId = dismissedTaskPillId,
                    ) { liveTurn, _, _ ->
                        SolOrbitLiveVoiceScreen(
                            mode = orbitMode,
                        onSelectMode = { orbitMode = it },
                        voiceState = voiceState,
                        micAmplitudeFlow = app.liveVoice.micAmplitudeFlow,
                        aiAmplitudeFlow = app.liveVoice.aiAmplitudeFlow,
                        micMuted = micMuted,
                        speakerOn = speakerOn,
                        liveTurn = liveTurn,
                        virtualScreen = virtualScreen,
                        virtualFrameFlow = app.session.virtualPhoneFrames,
                        onToggleMute = {
                            val m = app.liveVoice.toggleMicMuted()
                            showToast(if (m) "已静音麦克风" else "已恢复麦克风收音")
                        },
                        onToggleSpeaker = {
                            val sp = app.liveVoice.toggleSpeakerphone()
                            showToast(if (sp) "已切换扬声器外放" else "已切换听筒/耳机")
                        },
                        onTogglePauseResume = onToggleDuplex,
                        onOpenVirtualScreenInChat = {
                            // Keep simultaneous voice running while switching to Task Mode + Virtual Screen!
                            orbitMode = SolOrbitMode.TASK
                            openFullVirtualOverlay()
                        },
                        onOpenVirtualScreen = {
                            // Real-Time Voice + Interactive Virtual Screen Co-Driving right inside Live Voice!
                            orbitMode = SolOrbitMode.TASK
                            app.session.setVirtualPhoneHidden(false)
                            if (virtualScreen.active) {
                                if (pipExpanded) {
                                    app.session.setVirtualPhoneExpanded(false)
                                    explicitFloatingPip = false
                                } else {
                                    explicitFloatingPip = true
                                    app.session.setVirtualPhoneExpanded(true)
                                }
                            } else {
                                preparingVirtualDisplay = true
                                explicitFloatingPip = true
                                showToast("正在开启实时语音虚拟屏共驾…")
                                app.session.prepareTaskVirtualDisplay(expandWhenReady = true) { msg ->
                                    preparingVirtualDisplay = false
                                    explicitFloatingPip = app.session.virtualDisplayActive.value
                                    showToast(msg)
                                }
                            }
                        },
                        onReturnToChatKeepingVoice = {
                            activeTab = SolTab.CHAT
                        },
                        onStopCurrentTask = {
                            app.session.stopCurrent()
                            showToast("已停止当前任务")
                        },
                        onSteerVoiceTask = { steer ->
                            val clean = steer.trim()
                            if (clean.isNotEmpty()) {
                                orbitMode = SolOrbitMode.TASK
                                app.session.steerCurrent(clean, laneAlias = SolMeshClient.DEFAULT_MODEL)
                            }
                        },
                        onCommitRecordingNow = {
                            app.liveVoice.commitCurrentRecording()
                        },
                        onOpenModelSettings = {
                            app.liveVoice.stop()
                            settingsInitialSheet = "model"
                            activeTab = SolTab.SETTINGS
                        },
                        onHangUp = {
                            app.liveVoice.stop()
                            app.liveVoice.setMicMuted(false)
                            activeTab = SolTab.CHAT
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    }

                    // --- Native Material 3: 已安排 & 任务中心 ---
                    SolTab.TASK_CENTER -> SolLiveTurnScope(
                        liveTurnFlow = app.session.liveTurn,
                        activeThreadId = activeThreadId,
                        dismissedTaskPillId = dismissedTaskPillId,
                    ) { liveTurn, _, _ ->
                        ai.sol.next.canvas.orbit.SolOrbitScheduledScreen(
                            isDark = isThemeDark,
                        liveTurn = liveTurn,
                        centerTasks = centerTasks,
                        routines = routines,
                        threads = threads,
                        onBack = { activeTab = SolTab.CHAT },
                        onCreateTask = { title, prompt, runNow ->
                            val created = app.taskCenterStore.addTask(
                                title = title,
                                subtitle = prompt.take(32),
                                prompt = prompt,
                                status = if (runNow) ai.sol.next.personal.SolTaskCenterStore.TaskStatus.RUNNING
                                else ai.sol.next.personal.SolTaskCenterStore.TaskStatus.PENDING,
                            )
                            if (runNow) {
                                sendOrSteer(created.prompt)
                            } else {
                                showToast("✓ 已加入待执行任务队列")
                            }
                        },
                        onCreateRoutine = { title, prompt, hour, minute, repeatDaily ->
                            val res = app.routineStore.upsert(
                                ai.sol.next.personal.SolRoutine(
                                    id = "",
                                    title = title,
                                    prompt = prompt,
                                    hour = hour,
                                    minute = minute,
                                    repeatDaily = repeatDaily,
                                    enabled = true,
                                ),
                            )
                            when (res) {
                                is ai.sol.next.personal.SolRoutineStore.UpsertResult.Saved -> {
                                    ai.sol.next.personal.SolRoutineScheduler.schedule(app, res.routine)
                                    showToast("✓ 已创建每日 %02d:%02d 定时任务".format(hour, minute))
                                    null
                                }
                                is ai.sol.next.personal.SolRoutineStore.UpsertResult.Rejected -> res.reason
                            }
                        },
                        onCreateGoalRoutine = { title, prompt, hour, minute, intervalMinutes, targetDays, isGoal ->
                            val res = app.routineStore.upsert(
                                ai.sol.next.personal.SolRoutine(
                                    id = "",
                                    title = title,
                                    prompt = prompt,
                                    hour = hour,
                                    minute = minute,
                                    repeatDaily = intervalMinutes <= 0,
                                    enabled = true,
                                    mode = if (isGoal) ai.sol.next.personal.SolRoutine.MODE_GOAL else ai.sol.next.personal.SolRoutine.MODE_SCHEDULE,
                                    intervalMinutes = intervalMinutes,
                                    targetDays = targetDays,
                                ),
                            )
                            when (res) {
                                is ai.sol.next.personal.SolRoutineStore.UpsertResult.Saved -> {
                                    ai.sol.next.personal.SolRoutineScheduler.schedule(app, res.routine)
                                    showToast(if (isGoal) "✓ 已开启长期自主 Goal，跨年自愈守护就绪" else "✓ 已开启自动化例程")
                                    null
                                }
                                is ai.sol.next.personal.SolRoutineStore.UpsertResult.Rejected -> res.reason
                            }
                        },
                        onToggleRoutine = { id, enabled ->
                            val updated = app.routineStore.toggle(id, enabled)
                            if (updated != null && enabled) {
                                ai.sol.next.personal.SolRoutineScheduler.schedule(app, updated)
                            } else {
                                ai.sol.next.personal.SolRoutineScheduler.cancel(app, id)
                            }
                        },
                        onDeleteRoutine = { id ->
                            ai.sol.next.personal.SolRoutineScheduler.cancel(app, id)
                            app.routineStore.delete(id)
                            showToast("已删除定时任务")
                        },
                        onRunTaskNow = { centerId, prompt ->
                            if (centerId != null) {
                                app.taskCenterStore.updateStatus(
                                    centerId,
                                    ai.sol.next.personal.SolTaskCenterStore.TaskStatus.RUNNING,
                                    progressPct = 25,
                                )
                            }
                            sendOrSteer(prompt)
                        },
                        onOpenLiveTask = {
                            orbitMode = SolOrbitMode.TASK
                            activeTab = SolTab.CHAT
                        },
                        onOpenReportArchive = { reportArchiveSheetOpen = true },
                        modifier = Modifier.fillMaxSize(),
                    )
                    }

                    // --- 100% Native Material 3: 智能体管理器 ---
                    SolTab.AGENTS -> ai.sol.next.canvas.orbit.SolOrbitAgentsScreen(
                        isDark = isThemeDark,
                        agents = agents,
                        activeAgentId = activeAgentId,
                        initialSelectedAgentId = initialAgentId,
                        onConsumeInitialAgent = { initialAgentId = null },
                        onBack = { activeTab = SolTab.CHAT },
                        onCreateAgent = { name, sub, cat, inst ->
                            app.agentPersonaStore.createCustomAgent(name, sub, cat, inst)
                            showToast("✓ 已创建专属智能体「$name」")
                        },
                        onUpdateAgent = { id, name, sub, cat, inst ->
                            app.agentPersonaStore.updateCustomAgent(id, name, sub, cat, inst)
                            showToast("✓ 已更新智能体「$name」")
                        },
                        onDeleteAgent = { id ->
                            if (activeAgentId == id) app.session.setActiveAgent(null)
                            app.agentPersonaStore.deleteCustomAgent(id)
                            showToast("已删除自定义智能体")
                        },
                        onLaunchAgent = { ag, userInput ->
                            app.session.setActiveAgent(ag.id)
                            app.conversations.createNewThread()
                            val cleanPrompt = if (userInput.isBlank()) {
                                ag.starterPrompts.firstOrNull() ?: app.agentPersonaStore.buildLaunchPrompt(ag, "")
                            } else {
                                userInput
                            }
                            showToast("✓ 已绑定智能体「${ag.name}」")
                            submitChatOnlyText(cleanPrompt)
                        },
                        modifier = Modifier.fillMaxSize(),
                    )

                    // --- 100% Native Material 3: 扩展与工具 ---
                    SolTab.TOOLBOX -> ai.sol.next.canvas.orbit.SolOrbitExtensionsScreen(
                        isDark = isThemeDark,
                        notificationReadoutEnabled = notificationReadoutEnabled,
                        virtualScreenActive = virtualScreen.active,
                        autoAnswerActive = callState.config.enabled && callState.config.autoAnswer,
                        braveSearchReady = ai.sol.next.settings.SolModelCredentials.hasBraveSearchKey(),
                        archivedReportCount = archivedReports.size,
                        onBack = { activeTab = SolTab.CHAT },
                        onOpenVirtualScreen = { selectGeminiMode(SolOrbitMode.TASK) },
                        onOpenPhoneCall = { activeTab = SolTab.CALL },
                        onToggleNotificationReadout = ::toggleNotificationReadout,
                        onQuickWebSearch = {
                            orbitMode = SolOrbitMode.CHAT
                            activeTab = SolTab.CHAT
                            submitChatOnlyText("联网搜索今天最重要的科技与 AI 新闻，分点总结核心亮点")
                        },
                        onOpenScreenRecognize = {
                            orbitMode = SolOrbitMode.TASK
                            activeTab = SolTab.CHAT
                            app.session.runScreenTranslateOrSummary(translate = false)
                        },
                        onOpenFileArchive = { reportArchiveSheetOpen = true },
                        onOpenFrontierHub = { frontierHubSheetOpen = true },
                        onOpenConnectors = { connectorPluginsSheetOpen = true },
                        onOpenOpenMedia = {
                            openMediaInitialTab = 0
                            openMediaSheetOpen = true
                        },
                        onOpenOpenMap = { openMapSheetOpen = true },
                        onOpenOfficeWps = {
                            openOfficeInitialTab = 0
                            openOfficeSheetOpen = true
                        },
                        onOpenCarDriving = { carDrivingSheetOpen = true },
                        onOpenBluetoothHeadset = { bluetoothHeadsetSheetOpen = true },
                        onOpenBatteryHealth = { batteryHealthSheetOpen = true },
                        onOpenEssentialApps = {
                            essentialInitialApp = null
                            essentialAppsSheetOpen = true
                        },
                        onOpenThemeStudio = { themeStudioSheetOpen = true },
                        modifier = Modifier.fillMaxSize(),
                    )

                    // --- Native Material 3: 记忆与智能体 ---
                    SolTab.MEMORY -> ai.sol.next.canvas.orbit.SolOrbitMemoryScreen(
                        isDark = isThemeDark,
                        app = app,
                        onBack = { activeTab = SolTab.CHAT },
                        onSelectThread = { thId ->
                            if (pipExpanded) app.session.setVirtualPhoneExpanded(false)
                            app.conversations.selectThread(thId)
                            activeTab = SolTab.CHAT
                        },
                        onOpenReportArchive = { reportArchiveSheetOpen = true },
                        modifier = Modifier.fillMaxSize(),
                    )

                    // --- Native Material 3: AI 智能电话（内置端侧四级语音） ---
                    SolTab.CALL -> Box(Modifier.fillMaxSize()) {
                        ai.sol.next.canvas.orbit.SolOrbitAiCallScreen(
                            isDark = isThemeDark,
                            app = app,
                            callState = callState,
                            onBack = { activeTab = SolTab.CHAT },
                            onOpenCallHistory = { callHistoryOpen = true },
                            onRequestCallPermissions = onRequestCallPermissions,
                            onStartWirelessPairing = onStartWirelessPairing,
                            modifier = Modifier.fillMaxSize(),
                        )
                        val stagedNum = pendingCallNumber
                        if (!stagedNum.isNullOrBlank()) {
                            androidx.compose.material3.Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = orbitPalette.menuBg,
                                border = androidx.compose.foundation.BorderStroke(1.dp, orbitPalette.blue.copy(alpha = 0.4f)),
                                shadowElevation = 8.dp,
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .navigationBarsPadding()
                                    .padding(horizontal = 16.dp, vertical = 14.dp)
                                    .fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = ai.sol.next.i18n.solTr("待拨打号码", "Number to dial"),
                                            style = SolType.Micro.copy(fontSize = 11.sp),
                                            color = orbitPalette.ink3,
                                        )
                                        Text(
                                            text = stagedNum,
                                            style = SolType.BodyStrong.copy(fontSize = 15.sp),
                                            color = orbitPalette.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    androidx.compose.material3.Surface(
                                        onClick = {
                                            val numToDial = stagedNum
                                            pendingCallNumber = null
                                            scope.launch {
                                                val msg = app.calls.dial(numToDial)
                                                showToast(msg)
                                            }
                                        },
                                        shape = SolShapes.Pill,
                                        color = orbitPalette.blue,
                                    ) {
                                        Text(
                                            text = ai.sol.next.i18n.solTr("立即拨打", "Dial Now"),
                                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                            color = orbitPalette.onBlue,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        )
                                    }
                                    androidx.compose.material3.Surface(
                                        onClick = {
                                            val cm = app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                            cm?.setPrimaryClip(android.content.ClipData.newPlainText("sol_call_number", stagedNum))
                                            showToast("已复制号码：$stagedNum")
                                            pendingCallNumber = null
                                        },
                                        shape = SolShapes.Pill,
                                        color = orbitPalette.surfaceHigh,
                                    ) {
                                        Text(
                                            text = ai.sol.next.i18n.solTr("复制", "Copy"),
                                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                            color = orbitPalette.ink2,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .size(28.dp)
                                            .clip(CircleShape)
                                            .clickable { pendingCallNumber = null },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text("✕", fontSize = 13.sp, color = orbitPalette.ink3)
                                    }
                                }
                            }
                        }
                    }

                    // --- Native Material 3: 设置 ---
                    SolTab.SETTINGS -> ai.sol.next.canvas.orbit.SolOrbitSettingsScreen(
                        isDark = isThemeDark,
                        app = app,
                        onBack = { activeTab = SolTab.CHAT },
                        onOpenLogin = { loginSheetOpen = true },
                        onRequestAddCustomModel = {
                            editingCustomProfile = null
                            addCustomModelDialogOpen = true
                        },
                        onEditCustomProfile = { profile ->
                            editingCustomProfile = profile
                            addCustomModelDialogOpen = true
                        },
                        onOpenPermissionsHub = { activeTab = SolTab.CONTROL },
                        onOpenConnectorPlugins = { connectorPluginsSheetOpen = true },
                        onOpenReportArchive = { reportArchiveSheetOpen = true },
                        onOpenFrontierHub = { frontierHubSheetOpen = true },
                        onOpenRoutines = { activeTab = SolTab.TASK_CENTER },
                        onOpenMemory = { activeTab = SolTab.MEMORY },
                        onOpenCallCenter = { activeTab = SolTab.CALL },
                        onOpenStarPet = { starPetSheetOpen = true },
                        onOpenSuperHub = { superHubSheetOpen = true },
                        onOpenDesktopCli = { desktopCliSheetOpen = true },
                        onOpenGitHub = { githubSheetOpen = true },
                        onOpenKnowledgeVault = { knowledgeVaultSheetOpen = true },
                        onOpenThemeStudio = { themeStudioSheetOpen = true },
                        onOpenCarDriving = { carDrivingSheetOpen = true },
                        onOpenBluetoothHeadset = { bluetoothHeadsetSheetOpen = true },
                        onOpenBatteryHealth = { batteryHealthSheetOpen = true },
                        onOpenMediaGenConfig = {
                            ccSwitchInitialTab = 2
                            ccSwitchStudioOpen = true
                        },
                        permissionRefreshTick = permissionRefreshTick,
                        initialSheet = settingsInitialSheet,
                        onConsumeInitialSheet = { settingsInitialSheet = null },
                        modifier = Modifier.fillMaxSize(),
                    )

                    // --- Native Material 3: 权限与无线调试 ---
                    SolTab.CONTROL -> ai.sol.next.canvas.orbit.SolOrbitPermissionsScreen(
                        isDark = isThemeDark,
                        app = app,
                        osConnected = osConnected,
                        permissionRefreshTick = permissionRefreshTick,
                        onBack = { activeTab = SolTab.SETTINGS },
                        onRequestMicPermission = onRequestAllRuntimePermissions,
                        onRequestCallPermissions = onRequestCallPermissions,
                        onStartWirelessPairing = onStartWirelessPairing,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }

            // Floating Interactive Virtual Phone PiP — shown in Task Mode / active task / expanded,
            // AND in Live Voice mode when the user explicitly toggles Virtual Screen Co-Driving!
            val showVirtualPip = (
                activeTab == SolTab.CHAT ||
                    activeTab == SolTab.TASKS ||
                    (activeTab == SolTab.VOICE_LIVE && (pipExpanded || explicitFloatingPip))
                ) &&
                (orbitMode == SolOrbitMode.TASK || isRunning || pipExpanded || explicitFloatingPip) &&
                ((vDisplayActive && (explicitFloatingPip || isRunning || orbitMode == SolOrbitMode.TASK)) || pipExpanded)
            if (showVirtualPip) {
                val overlayDensity = androidx.compose.ui.platform.LocalDensity.current
                val otaBannerVisible = otaState.shouldShowBanner && otaState.info != null
                val composerHasExtraRow = attachedImageBmp != null ||
                    attachedImageBusy ||
                    attachedFileName != null ||
                    activeAgent != null
                val pipTopChromeDp = if (otaBannerVisible) 104.dp else 60.dp
                val pipBottomChromeDp = 128.dp +
                    (if (voiceState.active) 62.dp else 0.dp) +
                    (if (composerHasExtraRow) 40.dp else 0.dp)
                val anyModalAbovePip = anySheetAbovePip ||
                    pendingScreenRadarConfirm ||
                    pendingDeepLinkConfirm != null ||
                    pendingConfirm != null ||
                    pendingDeleteReport != null ||
                    editingReportTarget != null ||
                    exportingReportTarget != null
                SolVirtualPhoneOverlay(
                    app = app,
                    topInsetPx = with(overlayDensity) { pipTopChromeDp.toPx() },
                    bottomInsetPx = with(overlayDensity) { pipBottomChromeDp.toPx() },
                    backHandlingEnabled = !anyModalAbovePip,
                    onCloseVirtualDisplay = {
                        app.session.closeVirtualDisplay()
                        explicitFloatingPip = false
                    },
                    onToast = ::showToast,
                )
            }

            // Living 3D Pet Dynamic Island Bar (placed cleanly below OrbitTopBar so it NEVER blocks TopBar clicks!)
            if (!anyOverlaySheetOpen && !drawerOpen && !loginSheetOpen && activeTab != SolTab.VOICE_LIVE) {
                ai.sol.next.pet.Sol3DPetDynamicIslandBar(
                    app = app,
                    onOpenPetCenter = { starPetSheetOpen = true },
                    onStartVoice = { openVoiceLiveScreen() },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 56.dp),
                )
            }

            // Native Material 3 Free Login & Account Sheet (Phone SMS OTP · Email · Google · WeChat · QQ · Apple · GitHub · Huawei/Feishu)
            if (loginSheetOpen) {
                ai.sol.next.canvas.orbit.OrbitLoginBottomSheet(
                    palette = orbitPalette,
                    authManager = app.auth,
                    currentAccount = userAccount,
                    onDismiss = { loginSheetOpen = false },
                    onRequestGooglePicker = onRequestGoogleLogin,
                    onOpenSettings = { activeTab = SolTab.SETTINGS },
                    onOpenModelSettings = {
                        settingsInitialSheet = "model"
                        activeTab = SolTab.SETTINGS
                    },
                    onSignedInToast = { msg -> showToast(msg) },
                )
            }

            // Native Material 3 Model & Provider Studio Sheet (Sub2API / New API / 深度链接 Import / Subscription OAuth)
            if (addCustomModelDialogOpen) {
                val targetEdit = editingCustomProfile
                ai.sol.next.canvas.orbit.OrbitAddCustomModelDialog(
                    palette = orbitPalette,
                    subscriptionOAuth = app.subscriptionOAuth,
                    editingProfile = targetEdit,
                    onDismiss = {
                        addCustomModelDialogOpen = false
                        editingCustomProfile = null
                    },
                    onLaunchedExternalOAuth = { msg -> showToast(msg) },
                    onSave = { name, url, mdl, key, eff, authMode, subProvider, proto, cachedModels ->
                        val saved = if (targetEdit != null) {
                            val updated = app.settings.updateCustomModelProfile(
                                profileId = targetEdit.id,
                                displayName = name,
                                baseUrl = url,
                                modelId = mdl,
                                apiKey = key,
                                effort = eff,
                                authMode = authMode,
                                subscriptionProvider = subProvider,
                                protocol = proto,
                                cachedModels = cachedModels,
                                activateNow = true,
                            )
                            showToast("✓ 已更新并启用「$name · $mdl」")
                            updated
                        } else {
                            val added = app.settings.addCustomModelProfile(
                                displayName = name,
                                baseUrl = url,
                                modelId = mdl,
                                apiKey = key,
                                effort = eff,
                                activateNow = true,
                                authMode = authMode,
                                subscriptionProvider = subProvider,
                                protocol = proto,
                                cachedModels = cachedModels,
                            )
                            showToast("✓ 已添加并切换至「$name · $mdl」")
                            added
                        }
                        if (saved != null) {
                            runCatching {
                                app.ccSwitch.upsertProfile(
                                    id = "settings_${saved.id}",
                                    name = saved.displayName,
                                    kind = saved.protocol,
                                    category = "all",
                                    baseUrl = saved.baseUrl,
                                    protocol = saved.protocol,
                                    apiKey = saved.apiKey,
                                    chatModel = saved.modelId,
                                    imageModel = "",
                                    videoModel = "",
                                    activateFor = "",
                                )
                            }
                        }
                        addCustomModelDialogOpen = false
                        editingCustomProfile = null
                    },
                )
            }

            // Native Material 3 `+` ModalBottomSheet (Attachments + Quick Tools)
            if (capabilitySheetOpen) {
                ai.sol.next.canvas.orbit.OrbitPlusToolsBottomSheet(
                    palette = orbitPalette,
                    virtualScreenActive = virtualScreen.active,
                    notificationReadoutEnabled = notificationReadoutEnabled,
                    onDismiss = { capabilitySheetOpen = false },
                    onPickPhoto = {
                        runCatching {
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo),
                            )
                        }.onFailure { showToast("无法打开系统相册与视频库") }
                    },
                    onPickFile = {
                        runCatching { filePickerLauncher.launch("*/*") }
                            .onFailure { showToast("无法打开系统文件选择器") }
                    },
                    onOpenVirtualScreen = {
                        orbitMode = SolOrbitMode.TASK
                        openFullVirtualOverlay()
                    },
                    onToggleLiveVoice = ::toggleInChatSimultaneousVoice,
                    onToggleNotificationReadout = ::toggleNotificationReadout,
                    onOpenPhoneCall = {
                        stopIdleVoice()
                        activeTab = SolTab.CALL
                    },
                    onOpenRoutines = { activeTab = SolTab.TASK_CENTER },
                    onOpenFrontierHub = { frontierHubSheetOpen = true },
                    onOpenReportArchive = { reportArchiveSheetOpen = true },
                    onOpenConnectors = { connectorPluginsSheetOpen = true },
                    onOpenToolbox = { activeTab = SolTab.TOOLBOX },
                    onOpenOpenMedia = {
                        openMediaInitialTab = 0
                        openMediaSheetOpen = true
                    },
                    onOpenOpenMap = { openMapSheetOpen = true },
                    onOpenOfficeWps = {
                        openOfficeInitialTab = 0
                        openOfficeSheetOpen = true
                    },
                    onOpenMultiVirtualScreen = {
                        multiVScreenWallOpen = true
                    },
                    onOpenCcSwitchStudio = {
                        ccSwitchInitialTab = 0
                        ccSwitchStudioOpen = true
                    },
                    onOpenMediaGenConfig = {
                        ccSwitchInitialTab = 2
                        ccSwitchStudioOpen = true
                    },
                    onOpenCarDriving = { carDrivingSheetOpen = true },
                    onOpenBluetoothHeadset = { bluetoothHeadsetSheetOpen = true },
                    onOpenBatteryHealth = { batteryHealthSheetOpen = true },
                    onOpenEssentialApps = {
                        essentialInitialApp = null
                        essentialAppsSheetOpen = true
                    },
                    onOpenThemeStudio = { themeStudioSheetOpen = true },
                )
            }

            // Singularity Frontier OS Command Center (Swarm · Deep Research · Tree Search · System-0 技能 · GenUI Apps · MCP/A2A · Titans/GraphRAG · World Model)
            SolFrontierHubSheet(
                visible = frontierHubSheetOpen,
                app = app,
                onDismiss = { frontierHubSheetOpen = false },
                onRunPrompt = { sendOrSteer(it) },
                onOpenTaskScreen = { activeTab = SolTab.TASKS },
            )

            if (starPetSheetOpen) {
                ai.sol.next.pet.SolStarPetSheet(
                    app = app,
                    isDark = isThemeDark,
                    onDismiss = { starPetSheetOpen = false },
                    onLaunchVoice = { openVoiceLiveScreen() },
                    onTriggerScreenRadar = {
                        orbitMode = SolOrbitMode.TASK
                        activeTab = SolTab.CHAT
                        app.session.runScreenTranslateOrSummary(translate = false)
                    },
                )
            }

            if (superHubSheetOpen) {
                ai.sol.next.canvas.v8.SolSuperHubSheet(
                    app = app,
                    isDark = isThemeDark,
                    onDismiss = { superHubSheetOpen = false },
                    onSubmitWorkflow = { prompt ->
                        activeTab = SolTab.CHAT
                        sendOrSteer(prompt)
                    },
                    onExecuteWorkflow = { wf ->
                        when (wf.routeKind) {
                            "screen_summary" -> {
                                orbitMode = SolOrbitMode.TASK
                                activeTab = SolTab.CHAT
                                app.session.runScreenTranslateOrSummary(translate = false)
                            }
                            "screen_translate" -> {
                                orbitMode = SolOrbitMode.TASK
                                activeTab = SolTab.CHAT
                                app.session.runScreenTranslateOrSummary(translate = true)
                            }
                            "chat" -> {
                                orbitMode = SolOrbitMode.CHAT
                                activeTab = SolTab.CHAT
                                submitChatOnlyText(wf.prompt)
                            }
                            else -> {
                                activeTab = SolTab.CHAT
                                sendOrSteer(wf.prompt)
                            }
                        }
                    },
                )
            }

            if (desktopCliSheetOpen) {
                ai.sol.next.bridge.SolDesktopCodingSheet(
                    app = app,
                    isDark = isThemeDark,
                    onDismiss = { desktopCliSheetOpen = false },
                )
            }

            if (githubSheetOpen) {
                ai.sol.next.github.SolGitHubSheet(
                    app = app,
                    isDark = isThemeDark,
                    onDismiss = { githubSheetOpen = false },
                    onHandoffToDesktopCli = { prompt ->
                        githubSheetOpen = false
                        desktopCliSheetOpen = true
                        app.appScope.launch(Dispatchers.IO) {
                            runCatching {
                                app.desktopBridge.handleAgentToolCall(
                                    op = "run",
                                    cli = "",
                                    prompt = prompt,
                                    workspace = "",
                                    approvalId = "",
                                    allow = null,
                                )
                            }
                        }
                        showToast("✓ 已通过加密通道转交电脑端修复")
                    },
                )
            }

            if (knowledgeVaultSheetOpen) {
                ai.sol.next.hub.SolKnowledgeVaultSheet(
                    app = app,
                    isDark = isThemeDark,
                    onDismiss = { knowledgeVaultSheetOpen = false },
                    onRunPattern = { prompt ->
                        knowledgeVaultSheetOpen = false
                        orbitMode = SolOrbitMode.CHAT
                        activeTab = SolTab.CHAT
                        submitChatOnlyText(prompt)
                    },
                )
            }

            if (parallelTasksSheetOpen) {
                ai.sol.next.hub.SolParallelTasksSheet(
                    app = app,
                    isDark = isThemeDark,
                    onDismiss = { parallelTasksSheetOpen = false },
                    onAdoptResultToChat = { text ->
                        parallelTasksSheetOpen = false
                        activeTab = SolTab.CHAT
                        submitChatOnlyText("请基于我刚刚并发完成的这份成果，继续细化下一步可执行计划：\n\n${text.take(1_600)}")
                    },
                )
            }

            if (themeStudioSheetOpen) {
                val curThemeMode by app.settings.themeMode.collectAsState()
                val curPresetId by app.settings.uiThemePreset.collectAsState()
                val curStyleId by app.settings.uiVisualStyle.collectAsState()
                ai.sol.next.canvas.orbit.SolThemeStudioSheet(
                    isDark = isThemeDark,
                    themeMode = curThemeMode,
                    activePreset = ai.sol.next.ui.theme.SolThemePreset.fromId(curPresetId),
                    activeStyle = ai.sol.next.ui.theme.SolUiStyle.fromId(curStyleId),
                    onSelectThemeMode = { m -> app.settings.setThemeMode(m) },
                    onSelectPreset = { p ->
                        app.settings.setUiThemePreset(p.id)
                        showToast("✨ 已切换主题：${p.displayNameZh}")
                    },
                    onSelectStyle = { s ->
                        app.settings.setUiVisualStyle(s.id)
                        showToast("✨ 已切换风格：${s.displayNameZh}")
                    },
                    onDismiss = { themeStudioSheetOpen = false },
                )
            }

            if (openMediaSheetOpen) {
                ai.sol.next.media.SolOpenMediaSheet(
                    app = app,
                    isDark = isThemeDark,
                    initialTab = openMediaInitialTab,
                    onDismiss = { openMediaSheetOpen = false },
                )
            }

            if (openMapSheetOpen) {
                ai.sol.next.map.SolOpenMapSheet(
                    app = app,
                    isDark = isThemeDark,
                    onDismiss = { openMapSheetOpen = false },
                )
            }

            if (openOfficeSheetOpen) {
                ai.sol.next.office.SolOpenOfficeSheet(
                    app = app,
                    isDark = isThemeDark,
                    initialTab = openOfficeInitialTab,
                    onDismiss = { openOfficeSheetOpen = false },
                    onAskSolAi = { prompt ->
                        openOfficeSheetOpen = false
                        orbitMode = SolOrbitMode.CHAT
                        activeTab = SolTab.CHAT
                        submitChatOnlyText(prompt)
                    },
                )
            }

            if (carDrivingSheetOpen) {
                ai.sol.next.auto.SolCarDrivingModeSheet(
                    app = app,
                    isDark = isThemeDark,
                    onDismiss = { carDrivingSheetOpen = false },
                    onOpenVoiceLive = {
                        carDrivingSheetOpen = false
                        openVoiceLiveScreen()
                    },
                    onOpenOpenMap = {
                        carDrivingSheetOpen = false
                        openMapSheetOpen = true
                    },
                    onOpenOpenMedia = {
                        carDrivingSheetOpen = false
                        openMediaInitialTab = 0
                        openMediaSheetOpen = true
                    },
                    onOpenDialer = {
                        carDrivingSheetOpen = false
                        essentialInitialApp = ai.sol.next.osapps.EssentialAppKind.DIALER
                        essentialAppsSheetOpen = true
                    },
                )
            }

            if (batteryHealthSheetOpen) {
                ai.sol.next.battery.SolBatteryHealthSheet(
                    app = app,
                    isDark = isThemeDark,
                    onDismiss = { batteryHealthSheetOpen = false },
                    onAskSolAi = { prompt ->
                        batteryHealthSheetOpen = false
                        orbitMode = SolOrbitMode.CHAT
                        activeTab = SolTab.CHAT
                        submitChatOnlyText(prompt)
                    },
                )
            }

            if (bluetoothHeadsetSheetOpen) {
                ai.sol.next.bluetooth.SolBluetoothHeadsetSheet(
                    app = app,
                    isDark = isThemeDark,
                    onDismiss = { bluetoothHeadsetSheetOpen = false },
                    onStartVoiceChat = {
                        bluetoothHeadsetSheetOpen = false
                        openVoiceLiveScreen()
                    },
                )
            }

            if (essentialAppsSheetOpen) {
                ai.sol.next.osapps.SolEssentialAppsSheet(
                    app = app,
                    isDark = isThemeDark,
                    initialApp = essentialInitialApp,
                    onDismiss = { essentialAppsSheetOpen = false },
                    onAskSolSummarizeUrl = { url ->
                        essentialAppsSheetOpen = false
                        orbitMode = SolOrbitMode.CHAT
                        activeTab = SolTab.CHAT
                        submitChatOnlyText("请快速读取并总结这个网页的核心要点：$url")
                    },
                    onCrawlUrlMedia = { url ->
                        essentialAppsSheetOpen = false
                        openMediaInitialTab = 2
                        openMediaSheetOpen = true
                        app.appScope.launch(Dispatchers.IO) {
                            runCatching { app.openMedia.crawlPageForMedia(url) }
                        }
                        showToast("🕷 正在爬取该网页里的开放音视频…")
                    },
                    onPlaceAiCall = { num ->
                        essentialAppsSheetOpen = false
                        val cleanNum = num.trim()
                        pendingCallNumber = cleanNum.takeIf { it.isNotBlank() }
                        activeTab = SolTab.CALL
                        if (cleanNum.isNotBlank()) {
                            showToast("已切到 AI 智能电话，号码：$cleanNum")
                        }
                    },
                )
            }

            // Permanent Searchable Multi-Round Task Report Archive Sheet
            SolTaskReportArchiveSheet(
                visible = reportArchiveSheetOpen,
                activeThreadId = activeThreadId,
                reports = archivedReports,
                isDark = isThemeDark,
                onDismiss = { reportArchiveSheetOpen = false },
                onCopyReport = { txt ->
                    val cm = app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("sol_report", txt))
                    showToast("已复制完整报告到剪贴板")
                },
                onSpeakReport = { txt -> app.voiceSpeaker.speak(txt, force = true) },
                onMergeThreadReports = {
                    activeTab = SolTab.TASKS
                    app.session.mergeThreadReports(activeThreadId)
                },
                onFollowUpReport = { rec ->
                    sendOrSteer("请查阅我已保存的第 ${rec.roundIndex} 轮任务报告「${rec.title.take(28)}」（编号 ${rec.id}），在此基础上继续深入补充分析与下一步建议")
                },
                onPushToFeishu = ::handlePushToFeishu,
                onPushToWechat = ::handlePushToWechat,
                onEditReport = { rec ->
                    editingReportThreadId = rec.threadId
                    editingReportTarget = Triple(rec.id, rec.title, rec.reportText)
                },
                onExportSingleReport = { rec ->
                    exportingReportTarget = rec
                },
                onBatchExportReports = { list, heading ->
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            val md = ai.sol.next.core.chat.SolTaskReportStore.formatMarkdownBatch(list, heading)
                            val fileName = ai.sol.next.core.chat.SolTaskReportStore.suggestedExportFileName(heading, "md")
                            ai.sol.next.personal.SolReportExporter.exportToDownloads(app, fileName, "text/markdown", md)
                        }
                        showToast(res.message)
                    }
                },
                onRequestDeleteReport = { rec ->
                    pendingDeleteReport = rec.id to "第 ${rec.roundIndex} 轮 · ${rec.title}"
                },
            )

            // Free Report Editor & AI Rewrite Dialog
            editingReportTarget?.let { (repId, repTitle, repBody) ->
                SolReportEditorDialog(
                    initialTitle = repTitle,
                    initialBody = repBody,
                    isDark = isThemeDark,
                    onDismiss = { editingReportTarget = null },
                    onSave = { newTitle, newBody ->
                        val ok = app.session.updateReportContent(repId, editingReportThreadId, newTitle, newBody)
                        editingReportTarget = null
                        showToast(if (ok) "✓ 报告修改已保存" else "保存失败")
                    },
                    onAiRewrite = { t, b, inst, onDone ->
                        app.session.rewriteReportWithAi(t, b, inst, onDone)
                    },
                )
            }

            // Report Export & Share Format Dialog (.md / .txt / .html / Native Share)
            exportingReportTarget?.let { rec ->
                SolReportExportDialog(
                    reportTitle = rec.title,
                    isDark = isThemeDark,
                    onDismiss = { exportingReportTarget = null },
                    onExportMarkdown = {
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                val content = ai.sol.next.core.chat.SolTaskReportStore.formatMarkdownSingle(rec)
                                val name = ai.sol.next.core.chat.SolTaskReportStore.suggestedExportFileName(rec.title, "md")
                                ai.sol.next.personal.SolReportExporter.exportToDownloads(app, name, "text/markdown", content)
                            }
                            showToast(res.message)
                        }
                    },
                    onExportPlainText = {
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                val content = ai.sol.next.core.chat.SolTaskReportStore.formatPlainTextSingle(rec)
                                val name = ai.sol.next.core.chat.SolTaskReportStore.suggestedExportFileName(rec.title, "txt")
                                ai.sol.next.personal.SolReportExporter.exportToDownloads(app, name, "text/plain", content)
                            }
                            showToast(res.message)
                        }
                    },
                    onExportHtml = {
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                val content = ai.sol.next.core.chat.SolTaskReportStore.formatHtmlSingle(rec)
                                val name = ai.sol.next.core.chat.SolTaskReportStore.suggestedExportFileName(rec.title, "html")
                                ai.sol.next.personal.SolReportExporter.exportToDownloads(app, name, "text/html", content)
                            }
                            showToast(res.message)
                        }
                    },
                    onShareFile = {
                        scope.launch {
                            val (name, content) = withContext(Dispatchers.IO) {
                                val md = ai.sol.next.core.chat.SolTaskReportStore.formatMarkdownSingle(rec)
                                val fn = ai.sol.next.core.chat.SolTaskReportStore.suggestedExportFileName(rec.title, "md")
                                fn to md
                            }
                            val shared = withContext(Dispatchers.Main) {
                                ai.sol.next.personal.SolReportExporter.shareAsFile(app, name, "text/markdown", content, rec.title)
                            }
                            if (!shared) {
                                showToast("分享文件失败")
                            }
                        }
                    },
                )
            }

            // Confirm Report Deletion Dialog (Native Material 3 Light/Dark)
            val m3Pal = orbitPalette
            pendingDeleteReport?.let { (repId, repTitle) ->
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { pendingDeleteReport = null },
                    containerColor = if (m3Pal.isDark) m3Pal.surface else Color.White,
                    title = {
                        Text(
                            text = "删除历史报告文档",
                            style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Medium),
                            color = m3Pal.ink,
                        )
                    },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "删除后无法恢复，是否确认移除？",
                                style = SolType.Micro.copy(fontSize = 13.sp),
                                color = m3Pal.ink3,
                            )
                            Text(
                                text = "「${repTitle.take(60)}」",
                                style = SolType.Body.copy(fontSize = 14.sp),
                                color = m3Pal.ink2,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    dismissButton = {
                        androidx.compose.material3.TextButton(onClick = { pendingDeleteReport = null }) {
                            Text("保留")
                        }
                    },
                    confirmButton = {
                        androidx.compose.material3.TextButton(
                            onClick = {
                                val deleted = app.session.deleteArchivedReport(repId)
                                pendingDeleteReport = null
                                showToast(if (deleted) "已删除该历史报告文档" else "该报告未在档案中或已移除")
                            },
                        ) {
                            Text("确认删除", color = m3Pal.red, fontWeight = FontWeight.SemiBold)
                        }
                    },
                )
            }

            // Encrypted WeChat / WeCom & Feishu / Lark Connector Plugin Manager Sheet
            SolConnectorPluginsSheet(
                visible = connectorPluginsSheetOpen,
                app = app,
                onDismiss = { connectorPluginsSheetOpen = false },
                isDark = isThemeDark,
            )

            // Call History & Auto-Answer sheet
            SolDawnCallHistorySheet(
                visible = callHistoryOpen && activeTab == SolTab.CALL,
                app = app,
                callState = callState,
                onDismiss = { callHistoryOpen = false },
                onOpenPermissions = {
                    callHistoryOpen = false
                    activeTab = SolTab.CONTROL
                },
                onRequestCallPermissions = onRequestCallPermissions,
                onStartWirelessPairing = onStartWirelessPairing,
            )

            // Sensitive Operation Confirmation + Mid-Task Interactive `ask_user` Dialogs
            SolCanvasConfirmationAndAskDialogs(
                app = app,
                isDark = isThemeDark,
            )

            // Flagship Visual Scrollable Material 3 OTA Upgrade Bottom Sheet
            val otaUpd = otaState.info
            val otaHostContext = androidx.compose.ui.platform.LocalContext.current
            if (otaState.shouldShowPopup && otaUpd != null && pendingConfirm == null) {
                ai.sol.next.canvas.orbit.SolOtaUpdateSheet(
                    palette = m3Pal,
                    otaState = otaState,
                    onDismiss = { app.otaManager.dismissPopupForCurrentUpdate() },
                    onStartOrInstall = { scope.launch { app.otaManager.downloadAndInstallNow(otaHostContext) } },
                )
            }

            // Live Video / Douyin Host Audio Companion HUD Pill (shows real-time listening & 1-tap stop)
            if (liveMediaState.active && !multiVScreenWallOpen && !ccSwitchStudioOpen && !browserOverlayState.visible) {
                androidx.compose.material3.Surface(
                    shape = androidx.compose.foundation.shape.CircleShape,
                    color = Color(0xEE10131A),
                    shadowElevation = 10.dp,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 54.dp, start = 14.dp, end = 14.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(androidx.compose.foundation.shape.CircleShape)
                                .background(Color(0xFF34D399)),
                        )
                        val modeLabel = when (liveMediaState.mode) {
                            ai.sol.next.superapp.SolLiveMediaCompanion.Mode.LIVE_INTERACT ->
                                "抖音主播实时互动 · 已回复 ${liveMediaState.interactionsSent} 次"
                            ai.sol.next.superapp.SolLiveMediaCompanion.Mode.LIVE_TRANSLATE ->
                                "实时双语同声传译中"
                            else -> "视频实时伴看收音中"
                        }
                        val tail = liveMediaState.lastHostUtterance.takeIf { it.isNotBlank() }?.let { " · ${it.take(16)}" }.orEmpty()
                        Text(
                            text = "$modeLabel$tail",
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        androidx.compose.material3.Surface(
                            onClick = {
                                val msg = app.liveMediaCompanion.stopSession()
                                showToast(msg)
                            },
                            shape = androidx.compose.foundation.shape.CircleShape,
                            color = Color(0x33EF4444),
                        ) {
                            Text(
                                text = "停止",
                                style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                color = Color(0xFFFCA5A5),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                }
            }

            // Floating Multi-Virtual-Screen Mini Pill when slots run in background while Wall is collapsed
            if (vscreenPoolSummary.slotCount > 0 && !multiVScreenWallOpen && !vscreenPoolSummary.visible && !ccSwitchStudioOpen && !browserOverlayState.visible) {
                ai.sol.next.canvas.orbit.MultiVirtualScreenMiniPill(
                    slotCount = vscreenPoolSummary.slotCount,
                    activeCount = vscreenPoolSummary.activeCount,
                    palette = m3Pal,
                    onExpand = { multiVScreenWallOpen = true },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .statusBarsPadding()
                        .padding(top = 56.dp, end = 12.dp),
                )
            }

            // Native VisionOS ¥5.00 Charity Trial Credit Sheet
            if (trialCreditSheetOpen) {
                ai.sol.next.canvas.orbit.OrbitTrialCreditSheet(
                    palette = m3Pal,
                    app = app,
                    onDismiss = { trialCreditSheetOpen = false },
                    onOpenByokModels = {
                        ccSwitchInitialTab = 0
                        ccSwitchStudioOpen = true
                    },
                )
            }

            // Native On-Device Flash Mini-App Creator & Gallery Sheet (installable to Home Screen or APK!)
            val pendingMiniAppOpenId by app.miniAppStore.pendingOpenMiniAppId.collectAsState()
            LaunchedEffect(pendingMiniAppOpenId) {
                if (!pendingMiniAppOpenId.isNullOrBlank()) {
                    flashMiniAppSheetOpen = true
                }
            }
            if (flashMiniAppSheetOpen) {
                ai.sol.next.hub.SolFlashMiniAppSheet(
                    app = app,
                    palette = m3Pal,
                    onDismiss = {
                        flashMiniAppSheetOpen = false
                        app.miniAppStore.consumePendingOpenMiniApp()
                    },
                    onToast = ::showToast,
                )
            }

            // Editorial Multi-Virtual-Screen Parallel Workbench (up to 4 simultaneous Android Virtual Displays)
            if (multiVScreenWallOpen || vscreenPoolSummary.visible) {
                ai.sol.next.canvas.orbit.SolMultiVirtualScreenWallSheet(
                    app = app,
                    palette = m3Pal,
                    onDismiss = {
                        multiVScreenWallOpen = false
                        app.vscreenPool.setWallVisible(false)
                    },
                    onToast = ::showToast,
                )
            }

            // Pure Self-Developed Mobile CC-Switch Pro & JEV-Browser System-1 Model Studio
            if (ccSwitchStudioOpen) {
                ai.sol.next.canvas.orbit.SolCcSwitchStudioSheet(
                    app = app,
                    palette = m3Pal,
                    initialTab = ccSwitchInitialTab,
                    onDismiss = { ccSwitchStudioOpen = false },
                    onLaunchBrowserTest = {
                        app.interactiveBrowser.open("https://www.bing.com")
                    },
                    onToast = ::showToast,
                )
            }

            // 120Hz Mature Built-in Browser Overlay (Desktop/Mobile UA toggle + multi-tab + seamless AI <-> Human alternating takeover!)
            if (browserOverlayState.visible) {
                ai.sol.next.superapp.SolInteractiveBrowserOverlay(
                    controller = app.interactiveBrowser,
                    fileAssistant = app.fileAssistant,
                    onAskAgentOnPage = { url, title ->
                        // Keep live WebView open with preserved cookies, login & SPA state!
                        app.session.submitIntent("用内置浏览器分析当前页面「${title.ifBlank { url }}」($url) 并总结核心要点")
                    },
                    onRunCommandOnPage = { command, url, title ->
                        val trimmed = command.trim()
                        val fullPrompt = if (trimmed.contains("浏览器") || trimmed.contains("browser", ignoreCase = true)) {
                            trimmed
                        } else {
                            "在当前内置浏览器页面「${title.ifBlank { url }}」上执行：$trimmed"
                        }
                        app.session.submitIntent(fullPrompt)
                    },
                    onNotify = ::showToast,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // Explicit user confirmation dialog for incoming browsable deep links (`ccswitch://`, `solnext://v1`, `solbridge://`, `sol://skill`)
            if (pendingDeepLinkConfirm != null) {
                SolPendingDeepLinkConfirmDialog(
                    payload = pendingDeepLinkConfirm,
                    isDark = isThemeDark,
                    app = app,
                    onDismiss = onConsumePendingDeepLink,
                    onAppliedDesktopPair = { desktopCliSheetOpen = true },
                    onToast = ::showToast,
                )
            }

            // Explicit user confirmation dialog for external/unverified EXTRA_SCREEN_RADAR intents (Codex #2 P0 #1)
            if (pendingScreenRadarConfirm) {
                val radarPal = orbitPalette
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = onConsumePendingScreenRadar,
                    containerColor = if (radarPal.isDark) radarPal.surface else Color.White,
                    title = {
                        Text(
                            text = "确认启动读屏分析？",
                            style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
                            color = radarPal.ink,
                        )
                    },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "检测到外部应用或未签名来源请求触发「读屏总结」。",
                                style = SolType.Body.copy(fontSize = 14.sp),
                                color = radarPal.ink,
                            )
                            Text(
                                text = "确认后，Sol Next 将读取当前屏幕内容并提交给已配置的 AI 模型进行分析。如非本人主动发起，请点击取消拦截。",
                                style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                                color = radarPal.ink2,
                            )
                        }
                    },
                    dismissButton = {
                        androidx.compose.material3.TextButton(onClick = onConsumePendingScreenRadar) {
                            Text("取消拦截", color = radarPal.ink2)
                        }
                    },
                    confirmButton = {
                        androidx.compose.material3.TextButton(
                            onClick = {
                                onConsumePendingScreenRadar()
                                activeTab = SolTab.CHAT
                                app.session.runScreenTranslateOrSummary(translate = false)
                            },
                        ) {
                            Text("确认读屏分析", color = radarPal.blue, fontWeight = FontWeight.SemiBold)
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun SolCanvasConfirmationAndAskDialogs(
    app: SolNextApp,
    isDark: Boolean,
) {
    val m3Pal = ai.sol.next.canvas.orbit.rememberOrbitPalette(isDark)
    val pendingConfirm by app.session.pendingConfirmation.collectAsState()
    val confirm = pendingConfirm
    if (confirm != null) {
        val category = remember(confirm.id) {
            ai.sol.next.core.agent.SolSensitiveGuard.inferCategory(confirm.title, confirm.detail)
        }
        val accentColor = when (category) {
            ai.sol.next.core.agent.SolSensitiveGuard.SensitiveCategory.PAYMENT -> m3Pal.red
            ai.sol.next.core.agent.SolSensitiveGuard.SensitiveCategory.WECHAT -> m3Pal.green
            ai.sol.next.core.agent.SolSensitiveGuard.SensitiveCategory.SENSITIVE_APP_OR_SYSTEM -> Color(0xFFD97706)
        }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { app.session.respondConfirmation(approved = false, promptId = confirm.id) },
            containerColor = if (m3Pal.isDark) m3Pal.surface else Color.White,
            title = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = confirm.title.ifBlank { category.dialogTitle },
                        style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Medium),
                        color = m3Pal.ink,
                    )
                    Text(
                        text = category.subtitle,
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = m3Pal.ink3,
                    )
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = confirm.detail.ifBlank { "请确认是否允许 Sol Next 继续执行这一步操作。" },
                        style = SolType.Body.copy(fontSize = 14.5.sp, lineHeight = 21.sp),
                        color = m3Pal.ink,
                    )
                    if (category == ai.sol.next.core.agent.SolSensitiveGuard.SensitiveCategory.PAYMENT) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(m3Pal.surfaceHigh)
                                .border(0.85.dp, m3Pal.border, RoundedCornerShape(14.dp))
                                .clickable {
                                    app.session.respondConfirmation(
                                        approved = true,
                                        alwaysAllowCategory = category,
                                        promptId = confirm.id,
                                    )
                                }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(accentColor),
                            )
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = "始终允许「${category.label}」并同步设置开关",
                                    style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                                    color = m3Pal.blue,
                                )
                                Text(
                                    text = "将同步开启设置中的付款允许开关，随时可重新关闭",
                                    style = SolType.Micro.copy(fontSize = 11.sp),
                                    color = m3Pal.ink3,
                                )
                            }
                        }
                    }
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(
                    onClick = { app.session.respondConfirmation(approved = false, promptId = confirm.id) },
                ) {
                    Text("拒绝拦截", color = m3Pal.ink2)
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = { app.session.respondConfirmation(approved = true, promptId = confirm.id) },
                ) {
                    Text("本次允许", color = m3Pal.blue, fontWeight = FontWeight.SemiBold)
                }
            },
        )
    }

    val activeAsk by ai.sol.next.interaction.SolTaskInteractionHub.activePrompt.collectAsState()
    val askNow = activeAsk
    if (askNow != null && pendingConfirm == null) {
        var askReplyDraft by remember(askNow.id) { mutableStateOf("") }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { },
            containerColor = if (m3Pal.isDark) m3Pal.surface else Color.White,
            title = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = if (askNow.needManualAction) {
                            ai.sol.next.i18n.solTr("需要你配合操作 · 任务已安全暂停", "Action needed · Task safely paused")
                        } else {
                            ai.sol.next.i18n.solTr("Sol 需要你的回复", "Sol needs your reply")
                        },
                        style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
                        color = m3Pal.ink,
                    )
                    Text(
                        text = "${askNow.taskTitle} · ${ai.sol.next.i18n.solTr("未回复时会自动在通知栏提醒", "Notification reminder if unanswered")}",
                        style = SolType.Micro.copy(fontSize = 11.5.sp),
                        color = m3Pal.ink3,
                    )
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = askNow.question,
                        style = SolType.Body.copy(fontSize = 14.5.sp, lineHeight = 21.sp),
                        color = m3Pal.ink,
                    )
                    if (askNow.options.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            askNow.options.forEachIndexed { idx, opt ->
                                val cleanOpt = opt.trim()
                                val isStopOption = cleanOpt == "停止任务" ||
                                    cleanOpt == "停止" ||
                                    cleanOpt.equals("stop task", ignoreCase = true) ||
                                    cleanOpt.equals("stop", ignoreCase = true)
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(
                                            when {
                                                isStopOption -> m3Pal.redSoft
                                                idx == 0 -> m3Pal.blue
                                                else -> m3Pal.surfaceHigh
                                            },
                                        )
                                        .border(
                                            0.85.dp,
                                            when {
                                                isStopOption -> m3Pal.red.copy(alpha = 0.45f)
                                                idx == 0 -> m3Pal.blue
                                                else -> m3Pal.border
                                            },
                                            RoundedCornerShape(12.dp),
                                        )
                                        .clickable {
                                            if (isStopOption) {
                                                ai.sol.next.interaction.SolTaskInteractionHub.deliverReply(
                                                    text = "",
                                                    promptId = askNow.id,
                                                    cancelled = true,
                                                    source = "app_stop",
                                                )
                                                app.session.stopCurrent()
                                            } else {
                                                ai.sol.next.interaction.SolTaskInteractionHub.deliverReply(
                                                    text = opt,
                                                    promptId = askNow.id,
                                                    source = "app",
                                                )
                                            }
                                        }
                                        .padding(horizontal = 14.dp, vertical = 11.dp),
                                ) {
                                    Text(
                                        text = opt,
                                        style = SolType.BodyStrong.copy(fontSize = 14.sp),
                                        color = when {
                                            isStopOption -> m3Pal.red
                                            idx == 0 -> m3Pal.onBlue
                                            else -> m3Pal.ink
                                        },
                                    )
                                }
                            }
                        }
                    }
                    if (askNow.allowFreeText) {
                        androidx.compose.material3.OutlinedTextField(
                            value = askReplyDraft,
                            onValueChange = { askReplyDraft = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            placeholder = { Text(ai.sol.next.i18n.solTr("输入自定义补充回复…", "Type a custom reply…"), style = SolType.Caption) },
                            shape = RoundedCornerShape(12.dp),
                        )
                    }
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        ai.sol.next.interaction.SolTaskInteractionHub.deliverReply(
                            text = "",
                            promptId = askNow.id,
                            cancelled = true,
                            source = "app_cancel",
                        )
                    },
                ) {
                    Text(ai.sol.next.i18n.solTr("暂不继续", "Not Now"), color = m3Pal.ink2)
                }
            },
            confirmButton = {
                if (askNow.allowFreeText && askReplyDraft.isNotBlank()) {
                    androidx.compose.material3.TextButton(
                        onClick = {
                            ai.sol.next.interaction.SolTaskInteractionHub.deliverReply(
                                text = askReplyDraft.trim(),
                                promptId = askNow.id,
                                source = "app",
                            )
                        },
                    ) {
                        Text(ai.sol.next.i18n.solTr("发送并继续", "Send & Continue"), color = m3Pal.blue, fontWeight = FontWeight.SemiBold)
                    }
                }
            },
        )
    }
}

@Composable
private fun SolPendingDeepLinkConfirmDialog(
    payload: SolPendingDeepLinkConfirm,
    isDark: Boolean,
    app: SolNextApp,
    onDismiss: () -> Unit,
    onAppliedDesktopPair: () -> Unit,
    onToast: (String) -> Unit,
) {
    val pal = ai.sol.next.canvas.orbit.rememberOrbitPalette(isDark)
    val activeLang = ai.sol.next.i18n.LocalSolLanguage.current
    val titleText = when (payload) {
        is SolPendingDeepLinkConfirm.ModelProviderImport -> ai.sol.next.i18n.solTr("确认导入外部模型配置？", "Import External Model Provider?")
        is SolPendingDeepLinkConfirm.DesktopBridgePair -> ai.sol.next.i18n.solTr("确认配对远程电脑端？", "Pair Remote Desktop?")
        is SolPendingDeepLinkConfirm.SkillRecipeImport -> ai.sol.next.i18n.solTr("确认导入社区技能配方？", "Import Community Skill Recipe?")
        is SolPendingDeepLinkConfirm.PluginImport -> ai.sol.next.i18n.solTr("确认安装外部开源插件？", "Install External Plugin?")
        is SolPendingDeepLinkConfirm.FriendAdd -> ai.sol.next.i18n.solTr("确认添加碰一碰好友？", "Add Friend from Deep Link?")
    }
    val confirmLabel = when (payload) {
        is SolPendingDeepLinkConfirm.ModelProviderImport -> ai.sol.next.i18n.solTr("确认导入并切换", "Import & Activate")
        is SolPendingDeepLinkConfirm.DesktopBridgePair -> ai.sol.next.i18n.solTr("确认配对电脑", "Pair Desktop")
        is SolPendingDeepLinkConfirm.SkillRecipeImport -> ai.sol.next.i18n.solTr("确认导入技能", "Import Skill")
        is SolPendingDeepLinkConfirm.PluginImport -> ai.sol.next.i18n.solTr("确认安装插件", "Install Plugin")
        is SolPendingDeepLinkConfirm.FriendAdd -> ai.sol.next.i18n.solTr("确认添加好友", "Add Friend")
    }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = if (pal.isDark) pal.surface else Color.White,
        title = {
            Text(
                text = titleText,
                style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
                color = pal.ink,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = ai.sol.next.i18n.solTr(
                        "检测到外部深链请求，请务必核对目标地址与来源后再确认，避免被恶意网页劫持。",
                        "External deep link detected. Verify the target and source before confirming.",
                    ),
                    style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                    color = pal.amber,
                )
                when (payload) {
                    is SolPendingDeepLinkConfirm.ModelProviderImport -> {
                        val parsedHost = runCatching { java.net.URI(payload.baseUrl).host.orEmpty() }.getOrDefault("")
                        val maskedKey = when {
                            payload.apiKey.isBlank() -> ai.sol.next.i18n.solTr("（无密钥 / 本地免密）", "(No key / Local)")
                            payload.apiKey.length <= 8 -> "***"
                            else -> "${payload.apiKey.take(4)}****${payload.apiKey.takeLast(4)}"
                        }
                        Text("${ai.sol.next.i18n.solTr("提供方名称：", "Provider:")} ${payload.displayName}", style = SolType.Body.copy(fontSize = 13.5.sp), color = pal.ink)
                        Text("${ai.sol.next.i18n.solTr("目标域名：", "Host:")} ${parsedHost.ifBlank { payload.baseUrl }}", style = SolType.Body.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium), color = pal.blue)
                        Text("${ai.sol.next.i18n.solTr("完整接口：", "Endpoint:")} ${payload.baseUrl}", style = SolType.Micro.copy(fontSize = 12.sp), color = pal.ink2)
                        Text("${ai.sol.next.i18n.solTr("默认模型：", "Model:")} ${payload.modelId}  ·  ${payload.protocol}", style = SolType.Micro.copy(fontSize = 12.sp), color = pal.ink2)
                        Text("API Key: $maskedKey", style = SolType.Micro.copy(fontSize = 12.sp), color = pal.ink3)
                        Text(
                            ai.sol.next.i18n.solTr(
                                "确认后，后续对话、记忆上下文与截图将发送至上述接口地址。",
                                "After confirming, future chats, memory context, and screenshots will be sent to this endpoint.",
                            ),
                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                            color = pal.red,
                        )
                    }
                    is SolPendingDeepLinkConfirm.DesktopBridgePair -> {
                        Text("${ai.sol.next.i18n.solTr("目标电脑：", "Machine:")} ${payload.machineName}", style = SolType.Body.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium), color = pal.ink)
                        if (payload.lanUrl.isNotBlank()) {
                            Text("LAN: ${payload.lanUrl}", style = SolType.Micro.copy(fontSize = 12.sp), color = pal.blue)
                        }
                        if (payload.relayUrl.isNotBlank()) {
                            Text("Relay: ${payload.relayUrl}", style = SolType.Micro.copy(fontSize = 12.sp), color = pal.ink2)
                        }
                        Text("Room ID: ${payload.roomId}", style = SolType.Micro.copy(fontSize = 12.sp), color = pal.ink3)
                        Text(
                            ai.sol.next.i18n.solTr(
                                "仅在与本人可控电脑配对时允许此请求。",
                                "Only allow pairing with computers you personally own and control.",
                            ),
                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                            color = pal.red,
                        )
                    }
                    is SolPendingDeepLinkConfirm.SkillRecipeImport -> {
                        Text("${ai.sol.next.i18n.solTr("技能名称：", "Skill:")} ${payload.title}", style = SolType.Body.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium), color = pal.ink)
                        Text("${ai.sol.next.i18n.solTr("简介：", "Summary:")} ${payload.subtitle}", style = SolType.Micro.copy(fontSize = 12.sp), color = pal.ink2)
                        Text(
                            "${ai.sol.next.i18n.solTr("指令预览：", "Prompt:")} ${payload.promptPreview}",
                            style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                            color = pal.ink3,
                            maxLines = 5,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    is SolPendingDeepLinkConfirm.PluginImport -> {
                        Text("${ai.sol.next.i18n.solTr("插件名称：", "Plugin:")} ${payload.name}", style = SolType.Body.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium), color = pal.ink)
                        Text("ID: ${payload.pluginId}", style = SolType.Micro.copy(fontSize = 12.sp), color = pal.ink2)
                        Text("${ai.sol.next.i18n.solTr("说明：", "Description:")} ${payload.tagline}", style = SolType.Micro.copy(fontSize = 12.sp), color = pal.ink2)
                        if (payload.repoUrl.isNotBlank()) {
                            Text("Repo: ${payload.repoUrl}", style = SolType.Micro.copy(fontSize = 12.sp), color = pal.blue)
                        }
                        if (payload.mcpEndpointUrl.isNotBlank()) {
                            Text("MCP: ${payload.mcpEndpointUrl}", style = SolType.Micro.copy(fontSize = 12.sp), color = pal.amber)
                        }
                    }
                    is SolPendingDeepLinkConfirm.FriendAdd -> {
                        Text("${ai.sol.next.i18n.solTr("好友昵称：", "Display Name:")} ${payload.displayName}", style = SolType.Body.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium), color = pal.ink)
                        Text("Handle: ${payload.handle}", style = SolType.Body.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium), color = pal.blue)
                        Text("UID: ${payload.uid}  ·  ${payload.via.uppercase()}", style = SolType.Micro.copy(fontSize = 12.sp), color = pal.ink3)
                        Text(
                            ai.sol.next.i18n.solTr(
                                "确认后将添加对方为好友并同步碰一碰名片。",
                                "Confirming will add this user as a friend and sync your friend card.",
                            ),
                            style = SolType.Micro.copy(fontSize = 11.5.sp),
                            color = pal.ink2,
                        )
                    }
                }
            }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) {
                Text(ai.sol.next.i18n.solTr("拒绝拦截", "Decline"), color = pal.ink2)
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(
                onClick = {
                    when (payload) {
                        is SolPendingDeepLinkConfirm.ModelProviderImport -> {
                            val saved = app.settings.addCustomModelProfile(
                                displayName = payload.displayName,
                                baseUrl = payload.baseUrl,
                                modelId = payload.modelId.ifBlank { "deepseek-chat" },
                                apiKey = payload.apiKey,
                                effort = "low",
                                activateNow = true,
                                authMode = "api_key",
                                protocol = payload.protocol,
                            )
                            runCatching {
                                app.ccSwitch.upsertProfile(
                                    id = "settings_${saved.id}",
                                    name = saved.displayName,
                                    kind = saved.protocol,
                                    category = "all",
                                    baseUrl = saved.baseUrl,
                                    protocol = saved.protocol,
                                    apiKey = saved.apiKey,
                                    chatModel = saved.modelId,
                                    imageModel = "",
                                    videoModel = "",
                                    activateFor = "",
                                )
                            }
                            onToast("✓ ${ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(activeLang, "已导入并切换", "Imported & activated")}: ${payload.displayName}")
                        }
                        is SolPendingDeepLinkConfirm.DesktopBridgePair -> {
                            val res = app.desktopBridge.pairFromUri(payload.rawUri)
                            res.fold(
                                onSuccess = { m ->
                                    onAppliedDesktopPair()
                                    onToast("✓ ${ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(activeLang, "已安全配对电脑", "Paired desktop")}: ${m.machineName}")
                                },
                                onFailure = { e -> onToast(e.message ?: ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(activeLang, "电脑配对失败", "Desktop pairing failed")) },
                            )
                        }
                        is SolPendingDeepLinkConfirm.SkillRecipeImport -> {
                            val (_, msg) = app.skillRecipes.importFromMarkdownOrDeepLink(payload.rawUri)
                            onToast(msg)
                        }
                        is SolPendingDeepLinkConfirm.PluginImport -> {
                            val promptRule = if (payload.mcpEndpointUrl.isBlank()) {
                                payload.tagline.ifBlank { payload.name }
                            } else {
                                ""
                            }
                            val manifest = ai.sol.next.core.plugins.SolPluginPlazaSpec.SolPluginManifest(
                                id = payload.pluginId,
                                name = payload.name.take(36),
                                tagline = payload.tagline,
                                repoUrl = payload.repoUrl,
                                mcpEndpointUrl = payload.mcpEndpointUrl,
                                systemPromptRule = promptRule,
                                kind = if (payload.mcpEndpointUrl.isNotBlank()) "mcp" else "skill_pack",
                            )
                            app.appScope.launch(Dispatchers.IO) {
                                val (_, msg) = app.universalPlugins.installPlazaPlugin(manifest)
                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                    onToast(msg)
                                }
                            }
                        }
                        is SolPendingDeepLinkConfirm.FriendAdd -> {
                            val added = app.socialPlaza.handleIncomingFriendUri(payload.rawUri, via = payload.via)
                            val msg = if (added != null) {
                                "🎉 ${ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(activeLang, "碰一碰交友成功", "Friend added")}: ${added.displayName} (${added.handle})"
                            } else {
                                ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(activeLang, "好友名片链接格式无效", "Invalid friend card link")
                            }
                            onToast(msg)
                        }
                    }
                    onDismiss()
                },
            ) {
                Text(confirmLabel, color = pal.blue, fontWeight = FontWeight.SemiBold)
            }
        },
    )
}

private suspend fun decodeImageWithOcr(
    app: SolNextApp,
    uri: android.net.Uri,
): Triple<Bitmap, String, String>? = runCatching {
    val optsBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    app.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, optsBounds) }
    val maxDim = maxOf(optsBounds.outWidth, optsBounds.outHeight).coerceAtLeast(1)
    var sample = 1
    while (maxDim / sample > 1280) sample *= 2
    val optsDecode = BitmapFactory.Options().apply { inSampleSize = sample }
    val bmp = app.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, optsDecode) }
        ?: return@runCatching null
    val baos = ByteArrayOutputStream()
    bmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)
    val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
    val ocrText = runBitmapOcr(bmp)
    Triple(bmp, b64, ocrText)
}.getOrNull()

private suspend fun runBitmapOcr(bmp: Bitmap): String = runCatching {
    val rec = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    try {
        suspendCancellableCoroutine<String> { cont ->
            rec.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { res -> if (cont.isActive) cont.resume(res.text.orEmpty()) }
                .addOnFailureListener { if (cont.isActive) cont.resume("") }
        }
    } finally {
        runCatching { rec.close() }
    }
}.getOrDefault("")

private suspend fun extractDocumentPayloadFromUri(
    app: SolNextApp,
    uri: android.net.Uri,
    displayName: String,
    sizeBytes: Long,
    mime: String,
    ext: String,
): Triple<String, String, String>? = runCatching {
    val sizeLbl = when {
        sizeBytes >= 1_048_576L -> "%.1f MB".format(sizeBytes / 1_048_576f)
        sizeBytes >= 1_024L -> "%.1f KB".format(sizeBytes / 1_024f)
        sizeBytes > 0L -> "$sizeBytes B"
        else -> ""
    }
    val lowerMime = mime.lowercase()
    val extracted: String = when {
        ext == "docx" || lowerMime.contains("wordprocessingml") -> {
            app.contentResolver.openInputStream(uri)?.use { ins ->
                app.openOffice.readDocx(ins)
            }.orEmpty().trim()
        }
        ext == "xlsx" || lowerMime.contains("spreadsheetml") -> {
            app.contentResolver.openInputStream(uri)?.use { ins ->
                extractXlsxPlainText(ins)
            }.orEmpty().trim()
        }
        ext == "pptx" || lowerMime.contains("presentationml") -> {
            app.contentResolver.openInputStream(uri)?.use { ins ->
                extractPptxPlainText(ins)
            }.orEmpty().trim()
        }
        ext == "epub" || lowerMime.contains("epub") -> {
            app.contentResolver.openInputStream(uri)?.use { ins ->
                extractEpubPlainText(ins)
            }.orEmpty().trim()
        }
        ext == "pdf" || lowerMime == "application/pdf" -> {
            extractPdfReadableText(app, uri, displayName, sizeLbl)
        }
        else -> {
            val bytes = app.contentResolver.openInputStream(uri)?.use { ins ->
                val buf = ByteArray(16_384)
                val out = ByteArrayOutputStream()
                var total = 0
                while (total < 131_072) {
                    val n = ins.read(buf, 0, minOf(buf.size, 131_072 - total))
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    total += n
                }
                out.toByteArray()
            } ?: ByteArray(0)
            if (bytes.isEmpty()) return@runCatching null
            if (!isLikelyReadableTextBytes(bytes)) {
                "【已附带非纯文本文件】文件名：$displayName${if (sizeLbl.isNotBlank()) "（$sizeLbl）" else ""}，类型：${lowerMime.ifBlank { ext.ifBlank { "binary" } }}。请告知你希望如何处理该文件。"
            } else {
                bytes.toString(Charsets.UTF_8).trim()
            }
        }
    }
    if (extracted.isBlank()) return@runCatching null
    val finalSize = sizeLbl.ifBlank { "${extracted.length} 字" }
    Triple(displayName, finalSize, extracted.take(12_000))
}.getOrNull()

private fun isLikelyReadableTextBytes(bytes: ByteArray): Boolean {
    if (bytes.isEmpty()) return false
    val checkLen = minOf(bytes.size, 4096)
    // Reject known binary magic headers (PDF, ZIP/Office, PNG, JPEG, ELF, etc.)
    if (checkLen >= 4) {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        if ((b0 == 0x25 && b1 == 0x50 && b2 == 0x44 && b3 == 0x46) || // %PDF
            (b0 == 0x50 && b1 == 0x4B && b2 == 0x03 && b3 == 0x04) || // PK\x03\x04 (ZIP/Office)
            (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) || // PNG
            (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) // JPEG
        ) {
            return false
        }
    }
    var suspicious = 0
    for (i in 0 until checkLen) {
        val v = bytes[i].toInt() and 0xFF
        if (v == 0) return false
        if (v < 0x09 || (v in 0x0E..0x1F && v != 0x1B)) {
            suspicious++
        }
    }
    return suspicious * 20 <= checkLen
}

private fun readBoundedZipEntry(zis: java.util.zip.ZipInputStream, maxBytes: Int = 2 * 1024 * 1024): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8_192)
    var total = 0
    while (total < maxBytes) {
        val n = zis.read(buf, 0, minOf(buf.size, maxBytes - total))
        if (n <= 0) break
        out.write(buf, 0, n)
        total += n
    }
    return out.toByteArray()
}

private fun decodeXmlEntities(raw: String): String = raw
    .replace("&amp;", "&")
    .replace("&lt;", "<")
    .replace("&gt;", ">")
    .replace("&quot;", "\"")
    .replace("&apos;", "'")

private fun parseXlsxSharedStrings(xmlBytes: ByteArray): List<String> {
    val result = ArrayList<String>()
    runCatching {
        val parser = android.util.Xml.newPullParser().apply {
            setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            setInput(java.io.ByteArrayInputStream(xmlBytes), "UTF-8")
        }
        var inSi = false
        var inText = false
        var phoneticDepth = 0
        val current = StringBuilder()
        var event = parser.eventType
        while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            when (event) {
                org.xmlpull.v1.XmlPullParser.START_TAG -> {
                    val tag = parser.name?.substringAfter(':').orEmpty()
                    when (tag) {
                        "si" -> {
                            inSi = true
                            current.setLength(0)
                        }
                        "rPh" -> if (inSi) phoneticDepth += 1
                        "t" -> if (inSi && phoneticDepth == 0) inText = true
                    }
                }
                org.xmlpull.v1.XmlPullParser.TEXT -> {
                    if (inSi && inText && phoneticDepth == 0) {
                        current.append(parser.text.orEmpty())
                    }
                }
                org.xmlpull.v1.XmlPullParser.END_TAG -> {
                    val tag = parser.name?.substringAfter(':').orEmpty()
                    when (tag) {
                        "t" -> inText = false
                        "rPh" -> if (phoneticDepth > 0) phoneticDepth -= 1
                        "si" -> {
                            if (inSi) {
                                result.add(current.toString())
                                inSi = false
                            }
                        }
                    }
                }
            }
            event = parser.next()
        }
    }
    return result
}

private fun extractXlsxPlainText(ins: java.io.InputStream): String {
    var sharedStrings: List<String> = emptyList()
    val sheets = LinkedHashMap<String, ByteArray>()
    java.util.zip.ZipInputStream(ins).use { zis ->
        var totalRead = 0
        while (totalRead < 8 * 1024 * 1024) {
            val entry = zis.nextEntry ?: break
            val name = entry.name
            if (!entry.isDirectory && (name == "xl/sharedStrings.xml" || (name.startsWith("xl/worksheets/sheet") && name.endsWith(".xml")))) {
                val bytes = readBoundedZipEntry(zis)
                totalRead += bytes.size
                if (name == "xl/sharedStrings.xml") {
                    sharedStrings = parseXlsxSharedStrings(bytes)
                } else {
                    sheets[name] = bytes
                }
            }
            zis.closeEntry()
        }
    }
    val sb = StringBuilder()
    val sheetNumRegex = Regex("""sheet(\d+)\.xml$""")
    val sortedSheets = sheets.entries.sortedWith(
        compareBy(
            { sheetNumRegex.find(it.key)?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE },
            { it.key },
        ),
    )
    sortedSheets.forEachIndexed { idx, (_, xmlBytes) ->
        if (sortedSheets.size > 1) sb.append("### 工作表 ${idx + 1}\n")
        runCatching {
            val parser = android.util.Xml.newPullParser().apply {
                setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                setInput(java.io.ByteArrayInputStream(xmlBytes), "UTF-8")
            }
            var rowCount = 0
            var inRow = false
            var inCell = false
            var cellType = ""
            var inValue = false
            var inInlineStr = false
            var inInlineText = false
            val cellBuf = StringBuilder()
            val rowCells = ArrayList<String>()
            var event = parser.eventType
            while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT && rowCount < 200 && sb.length < 12_000) {
                when (event) {
                    org.xmlpull.v1.XmlPullParser.START_TAG -> {
                        val tag = parser.name?.substringAfter(':').orEmpty()
                        when (tag) {
                            "row" -> {
                                inRow = true
                                rowCells.clear()
                            }
                            "c" -> if (inRow) {
                                inCell = true
                                cellType = parser.getAttributeValue(null, "t").orEmpty()
                                inValue = false
                                inInlineStr = false
                                inInlineText = false
                                cellBuf.setLength(0)
                            }
                            "v" -> if (inCell) inValue = true
                            "is" -> if (inCell) inInlineStr = true
                            "t" -> if (inCell && inInlineStr) inInlineText = true
                        }
                    }
                    org.xmlpull.v1.XmlPullParser.TEXT -> {
                        if (inCell && (inValue || inInlineText)) {
                            cellBuf.append(parser.text.orEmpty())
                        }
                    }
                    org.xmlpull.v1.XmlPullParser.END_TAG -> {
                        val tag = parser.name?.substringAfter(':').orEmpty()
                        when (tag) {
                            "v" -> inValue = false
                            "t" -> inInlineText = false
                            "is" -> inInlineStr = false
                            "c" -> if (inCell) {
                                val rawVal = cellBuf.toString()
                                val resolved = when (cellType) {
                                    "s" -> rawVal.trim().toIntOrNull()?.let { sharedStrings.getOrNull(it) }.orEmpty()
                                    "b" -> if (rawVal.trim() == "1") "TRUE" else "FALSE"
                                    else -> rawVal
                                }.trim()
                                if (resolved.isNotEmpty()) {
                                    rowCells.add(resolved)
                                }
                                inCell = false
                                cellType = ""
                                inValue = false
                                inInlineStr = false
                                inInlineText = false
                                cellBuf.setLength(0)
                            }
                            "row" -> if (inRow) {
                                if (rowCells.isNotEmpty()) {
                                    sb.append(rowCells.joinToString(" | ")).append('\n')
                                }
                                rowCount += 1
                                inRow = false
                            }
                        }
                    }
                }
                event = parser.next()
            }
        }
        if (sb.length >= 12_000) return sb.toString().take(12_000)
    }
    return sb.toString().trim()
}

private fun extractPptxPlainText(ins: java.io.InputStream): String {
    val slides = LinkedHashMap<Int, String>()
    val slideNumRegex = Regex("""ppt/slides/slide(\d+)\.xml""")
    val textRegex = Regex("<a:t>(.*?)</a:t>", RegexOption.DOT_MATCHES_ALL)
    java.util.zip.ZipInputStream(ins).use { zis ->
        var totalRead = 0
        while (totalRead < 8 * 1024 * 1024) {
            val entry = zis.nextEntry ?: break
            val m = if (!entry.isDirectory) slideNumRegex.matchEntire(entry.name) else null
            if (m != null) {
                val bytes = readBoundedZipEntry(zis)
                totalRead += bytes.size
                val xml = bytes.toString(Charsets.UTF_8)
                val slideNo = m.groupValues[1].toIntOrNull() ?: 0
                val runs = textRegex.findAll(xml).map { decodeXmlEntities(it.groupValues[1]).trim() }.filter { it.isNotEmpty() }.toList()
                if (runs.isNotEmpty()) {
                    slides[slideNo] = runs.joinToString("\n")
                }
            }
            zis.closeEntry()
        }
    }
    return slides.entries.sortedBy { it.key }
        .joinToString("\n\n") { (no, txt) -> "【第 $no 页】\n$txt" }
        .take(12_000)
}

private fun extractEpubPlainText(ins: java.io.InputStream): String {
    val sb = StringBuilder()
    val tagRegex = Regex("<[^>]+>")
    val wsRegex = Regex("\\s+")
    java.util.zip.ZipInputStream(ins).use { zis ->
        var totalRead = 0
        while (totalRead < 8 * 1024 * 1024 && sb.length < 12_000) {
            val entry = zis.nextEntry ?: break
            val low = entry.name.lowercase()
            if (!entry.isDirectory && (low.endsWith(".xhtml") || low.endsWith(".html") || low.endsWith(".htm"))) {
                val bytes = readBoundedZipEntry(zis)
                totalRead += bytes.size
                val plain = decodeXmlEntities(tagRegex.replace(bytes.toString(Charsets.UTF_8), " "))
                    .replace(wsRegex, " ")
                    .trim()
                if (plain.isNotEmpty()) {
                    sb.append(plain).append("\n\n")
                }
            }
            zis.closeEntry()
        }
    }
    return sb.toString().trim().take(12_000)
}

private suspend fun extractPdfReadableText(
    app: SolNextApp,
    uri: android.net.Uri,
    displayName: String,
    sizeLbl: String,
): String {
    val sb = StringBuilder()
    var pageCount = 0
    runCatching {
        app.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            android.graphics.pdf.PdfRenderer(pfd).use { renderer ->
                pageCount = renderer.pageCount
                val maxPages = minOf(pageCount, 4)
                for (i in 0 until maxPages) {
                    val page = renderer.openPage(i)
                    try {
                        val scale = minOf(2.0f, 1440f / maxOf(page.width, page.height).coerceAtLeast(1).toFloat())
                        val w = (page.width * scale).toInt().coerceIn(320, 1600)
                        val h = (page.height * scale).toInt().coerceIn(320, 2200)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        try {
                            bmp.eraseColor(android.graphics.Color.WHITE)
                            page.render(bmp, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val pageText = runBitmapOcr(bmp).trim()
                            if (pageText.isNotBlank()) {
                                sb.append("【第 ${i + 1} 页】\n").append(pageText).append("\n\n")
                            }
                        } finally {
                            bmp.recycle()
                        }
                    } finally {
                        page.close()
                    }
                    if (sb.length >= 11_000) break
                }
            }
        }
    }
    val text = sb.toString().trim()
    if (text.isNotBlank()) {
        val header = if (pageCount > 4) "（已自动识别 PDF 前 4 / 共 $pageCount 页正文）\n\n" else ""
        return (header + text).take(12_000)
    }
    return "【已附带 PDF 文档】文件名：$displayName${if (sizeLbl.isNotBlank()) " · $sizeLbl" else ""}${if (pageCount > 0) " · 共 $pageCount 页" else ""}（暂未提取到纯文本，可能为加密或纯图版式）"
}

private data class SolRootTurnSummary(
    val anyActive: Boolean = false,
    val sessionTurnId: String? = null,
    val sessionTurnActive: Boolean = false,
    val liveTaskId: String? = null,
    val liveTaskActive: Boolean = false,
)

private data class SolRootVScreenPoolSummary(
    val visible: Boolean = false,
    val slotCount: Int = 0,
    val activeCount: Int = 0,
)

/**
 * Non-inline leaf recomposition boundary for streaming [ai.sol.next.session.SolSessionHub.LiveTurn]
 * tokens and execution logs so token bursts ONLY recompose the active tab and NEVER the 3,700-line
 * [SolCanvasRoot] shell, drawer, or floating PiP overlay.
 */
@Composable
private fun SolLiveTurnScope(
    liveTurnFlow: kotlinx.coroutines.flow.StateFlow<ai.sol.next.session.SolSessionHub.LiveTurn?>,
    activeThreadId: String,
    dismissedTaskPillId: String?,
    content: @Composable (
        liveTurn: ai.sol.next.session.SolSessionHub.LiveTurn?,
        chatTurn: ai.sol.next.session.SolSessionHub.LiveTurn?,
        taskPill: SolHomeTaskPill?,
    ) -> Unit,
) {
    val anyTurn by liveTurnFlow.collectAsState()
    val sessionTurn = anyTurn?.takeUnless { it.conversational }
    val chatTurn = anyTurn?.takeIf { it.conversational }
    val liveTurn = sessionTurn?.takeIf { it.threadId == activeThreadId }
    val taskPill = remember(sessionTurn, dismissedTaskPillId) {
        sessionTurn?.let { t ->
            when {
                t.active -> SolHomeTaskPill(running = true, title = t.intentText.take(28))
                t.id != dismissedTaskPillId && t.intentText.isNotBlank() -> {
                    val preview = t.streamedReply
                        .replace(Regex("""[*#`_>]+"""), "")
                        .replace(Regex("""\s+"""), " ")
                        .trim()
                        .take(64)
                    SolHomeTaskPill(running = false, title = t.intentText.take(28), reportPreview = preview)
                }
                else -> null
            }
        }
    }
    content(liveTurn, chatTurn, taskPill)
}

