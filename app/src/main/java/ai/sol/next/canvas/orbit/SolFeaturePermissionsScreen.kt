/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolWirelessAdb
import ai.sol.next.bg.VirtualWirelessInput
import ai.sol.next.bg.WirelessPairingGuide
import ai.sol.next.bg.WirelessPairingGuide.Entry
import ai.sol.next.bg.WirelessPairingGuide.Message
import ai.sol.next.bg.WirelessPairingGuide.ReplyAccess
import ai.sol.next.canvas.rememberFloatingWindowRequest
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.solTr
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.os.SolPermissionBootstrap
import ai.sol.next.os.SolPermissionGuardian.AccessibilityHealth
import ai.sol.next.os.SolRomAdapter
import ai.sol.next.ui.theme.SolType
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class MobilePermissionPage { SETTINGS, MAIN_SCREEN, VIRTUAL_SCREEN }

internal enum class MobileWirelessMode { USB_ONLY, RECONNECT_ONLY, PAIRING }

internal enum class WirelessAutoSetupStep {
    ALL_READY,
    AUTO_CONFIGURING,
    SHIZUKU_FAST_TRACK,
    RECONNECT_PAIRED,
    STEP_WIFI,
    STEP_DEV_OPTIONS,
    STEP_ENABLE_WIRELESS,
    STEP_PAIR_CODE,
    LEGACY_ANDROID,
}

internal fun mobileWirelessMode(sdk: Int, paired: Boolean): MobileWirelessMode = when {
    WirelessPairingGuide.canPair(sdk) -> MobileWirelessMode.PAIRING
    sdk >= Build.VERSION_CODES.R && paired -> MobileWirelessMode.RECONNECT_ONLY
    else -> MobileWirelessMode.USB_ONLY
}

/**
 * Pure deterministic state machine for Codex Go's single-focus automated setup wizard:
 * guide the user through Wireless Debugging (or 1-tap Shizuku if running) first, then
 * auto-configure all declared permissions in 1 second once connected.
 */
internal fun resolveWirelessAutoSetupStep(
    helperConnected: Boolean,
    allCoreReady: Boolean,
    shizukuRunning: Boolean,
    sdkInt: Int,
    paired: Boolean,
    autoWatching: Boolean,
    wifiConnected: Boolean,
    devOptionsOn: Boolean,
    adbWifiOn: Boolean,
    canAutoEnableAdbWifi: Boolean = false,
): WirelessAutoSetupStep = when {
    helperConnected && allCoreReady -> WirelessAutoSetupStep.ALL_READY
    helperConnected -> WirelessAutoSetupStep.AUTO_CONFIGURING
    shizukuRunning -> WirelessAutoSetupStep.SHIZUKU_FAST_TRACK
    autoWatching && WirelessPairingGuide.canPair(sdkInt) -> {
        if (!wifiConnected) WirelessAutoSetupStep.STEP_WIFI else WirelessAutoSetupStep.STEP_PAIR_CODE
    }
    paired && !autoWatching && sdkInt >= Build.VERSION_CODES.R -> {
        when {
            !wifiConnected -> WirelessAutoSetupStep.STEP_WIFI
            !adbWifiOn && !canAutoEnableAdbWifi -> WirelessAutoSetupStep.STEP_ENABLE_WIRELESS
            else -> WirelessAutoSetupStep.RECONNECT_PAIRED
        }
    }
    !WirelessPairingGuide.canPair(sdkInt) -> WirelessAutoSetupStep.LEGACY_ANDROID
    !wifiConnected -> WirelessAutoSetupStep.STEP_WIFI
    !devOptionsOn -> WirelessAutoSetupStep.STEP_DEV_OPTIONS
    !adbWifiOn -> WirelessAutoSetupStep.STEP_ENABLE_WIRELESS
    else -> WirelessAutoSetupStep.STEP_PAIR_CODE
}

private data class WizardEnvSnapshot(
    val loaded: Boolean = false,
    val notifOk: Boolean = false,
    val batteryOk: Boolean = false,
    val overlayOk: Boolean = false,
    val devOptionsOn: Boolean = false,
    val adbWifiOn: Boolean = false,
    val canAutoEnableAdbWifi: Boolean = false,
    val replyAccess: ReplyAccess? = null,
)

private fun pairingPrivacy(language: String) = when (language) {
    "zh-CN" -> "仅在你发起配对后的 5 分钟内，已启用的无障碍服务可读取系统设置弹窗中的配对码，在本机自动配对。等待时可返回此页点「取消」。"
    "zh-TW" -> "僅在你發起配對後的 5 分鐘內，已啟用的無障礙服務可讀取系統設定視窗中的配對碼，在本機自動配對。等待時可返回此頁點選「取消」。"
    else -> "For up to 5 minutes after you start pairing, Accessibility, if enabled, can read the code from the system Settings dialog to pair on this device. Return here and tap Cancel to stop waiting."
}

/** Android 10 grants read access at runtime. Android 11+ uses a separate settings page. */
internal fun legacyStorageRequest(sdk: Int, granted: Boolean): String? =
    Manifest.permission.READ_EXTERNAL_STORAGE.takeIf { sdk == Build.VERSION_CODES.Q && !granted }

/** Each control opens only its own permission. Returning from Android never launches the next one. */
@OptIn(ExperimentalLayoutApi::class)
@Suppress("UNUSED_PARAMETER") // Keep existing callers compatible. Never launch the old batch permission callbacks.
@Composable
internal fun SolFeaturePermissionsScreen(
    palette: OrbitPalette,
    app: SolNextApp,
    osConnected: Boolean,
    permissionRefreshTick: Int,
    onBack: () -> Unit,
    onRequestMic: () -> Unit,
    onRequestCall: () -> Unit,
    onPair: () -> Unit,
    modifier: Modifier,
    firstRun: Boolean = false,
    page: MobilePermissionPage = MobilePermissionPage.SETTINGS,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateAsState()
    val helperConnected by app.bgHelper.connected.collectAsState()
    val autoSetupRev by SolRomAdapter.minimalSetupRevision.collectAsState()
    val lastAutoSetupSummary by SolRomAdapter.lastAutoSetupSummary.collectAsState()
    val securityBlocked by SolRomAdapter.lastAutoSetupSecurityBlocked.collectAsState()
    val wirelessState by app.wirelessAdb.state.collectAsState()
    val shizuku by app.shizukuBridge.state.collectAsState()
    val guard by app.permissionGuardian.state.collectAsState()
    val accessibility = guard.healthWithLiveConnection(osConnected)
    val mainReady = accessibility == AccessibilityHealth.READY
    val isCodexMobile = ai.sol.next.BuildConfig.SOL_CODEX_MOBILE
    val language = LocalSolLanguage.current.code
    val romProfile = remember { SolRomAdapter.detect() }

    // Manual / advanced rows are collapsed by default in Codex Go so new users see ONE clear wizard.
    var showAdvancedManual by rememberSaveable { mutableStateOf(!isCodexMobile) }
    var openManualFormTrigger by remember { mutableIntStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    var autoSetupHint by remember { mutableStateOf("") }
    var autoSetupBusy by remember { mutableStateOf(false) }

    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var denied by rememberSaveable { mutableStateOf<String?>(null) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        refresh++
        denied = if (it) null else pending
        pending = null
    }
    val enable = solTr("开启", "Allow")
    val connected = solTr("已连接", "Connected")
    fun manage() = SolPermissionBootstrap.openAppPermissionsSettings(context)
    fun ask(permission: String) {
        if (pending != null) return
        pending = permission
        runCatching { request.launch(permission) }.onFailure {
            pending = null
            denied = permission
        }
    }

    // Immediate refresh whenever returning from Android Settings (About Phone / Developer Options / Wi-Fi / Shizuku)
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch(Dispatchers.IO) {
                    runCatching { app.wirelessAdb.refreshEnvironmentStatus() }
                    runCatching { app.shizukuBridge.refreshStatus() }
                }
                refresh++
                scope.launch {
                    delay(500L)
                    withContext(Dispatchers.IO) {
                        runCatching { app.wirelessAdb.refreshEnvironmentStatus() }
                        runCatching { app.shizukuBridge.refreshStatus() }
                    }
                    refresh++
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(helperConnected, autoSetupRev, permissionRefreshTick) {
        withContext(Dispatchers.IO) {
            runCatching { app.wirelessAdb.refreshEnvironmentStatus() }
            runCatching { app.shizukuBridge.refreshStatus() }
        }
        refresh++
    }

    val env by produceState(WizardEnvSnapshot(), app, permissionRefreshTick, refresh, autoSetupRev, wirelessState.autoWatching) {
        value = withContext(Dispatchers.IO) {
            WizardEnvSnapshot(
                loaded = true,
                notifOk = SolPermissionBootstrap.hasNotificationPermission(app),
                batteryOk = SolPermissionBootstrap.hasBatteryOptimizationIgnored(app),
                overlayOk = SolPermissionBootstrap.hasOverlayPermission(app),
                devOptionsOn = SolRomAdapter.isDeveloperOptionsEnabled(app),
                adbWifiOn = SolRomAdapter.isWirelessDebuggingEnabled(app),
                canAutoEnableAdbWifi = ContextCompat.checkSelfPermission(
                    app, Manifest.permission.WRITE_SECURE_SETTINGS,
                ) == PackageManager.PERMISSION_GRANTED,
                replyAccess = runCatching { app.wirelessAdb.pairingReplyAccess() }.getOrNull(),
            )
        }
    }
    val liveNotifOk = env.notifOk
    val liveBatteryOk = env.batteryOk
    val liveOverlayOk = env.overlayOk
    val devOptionsOn = env.devOptionsOn
    val adbWifiOn = env.adbWifiOn
    val allCoreReady = helperConnected && mainReady && liveNotifOk && liveBatteryOk

    // Lightweight foreground polling while setup is in progress so step checkmarks advance automatically
    LaunchedEffect(lifecycleState, helperConnected, allCoreReady, env.loaded) {
        if (!isCodexMobile || lifecycleState != Lifecycle.State.RESUMED || (env.loaded && allCoreReady)) return@LaunchedEffect
        while (true) {
            delay(1_400L)
            withContext(Dispatchers.IO) {
                runCatching { app.wirelessAdb.refreshEnvironmentStatus() }
                runCatching { app.shizukuBridge.refreshStatus() }
            }
            refresh++
        }
    }

    fun triggerFullAutoGrant(force: Boolean) {
        if (autoSetupBusy || !app.bgHelper.connected.value) return
        autoSetupBusy = true
        scope.launch {
            try {
                val msg = withContext(Dispatchers.IO) {
                    val summary = SolRomAdapter.applyCodexMobileAutoAllShellSetup(app, force = force) { cmd ->
                        app.bgHelper.runShellCommand(cmd)
                    }
                    runCatching { app.permissionGuardian.checkAndHealOnce(force = true) }
                    runCatching { app.skydiveCore.prewarmAppIndex() }
                    summary
                }
                autoSetupHint = msg
                refresh++
                // Give Android up to 3.2s to bind SolOsAccessibilityService after shell settings write
                repeat(8) {
                    if (SolOsAccessibilityService.connected.value) return@repeat
                    delay(400L)
                    refresh++
                }
            } finally {
                autoSetupBusy = false
                refresh++
            }
        }
    }

    // As soon as Wireless Debugging (or Shizuku) connects, automatically grant ALL permissions without extra taps!
    // Wait until env.loaded == true so returning to Settings when already ready never flickers or re-runs shell setup.
    LaunchedEffect(helperConnected, env.loaded) {
        if (isCodexMobile && env.loaded && helperConnected && !allCoreReady) {
            triggerFullAutoGrant(force = false)
        }
    }

    // Auto-expand manual fallback if pairing hits an error on an unpaired device
    LaunchedEffect(wirelessState.isError, wirelessState.paired) {
        if (wirelessState.isError && !wirelessState.paired) {
            showAdvancedManual = true
        }
    }

    val wizardStep = resolveWirelessAutoSetupStep(
        helperConnected = helperConnected,
        allCoreReady = allCoreReady,
        shizukuRunning = shizuku.running,
        sdkInt = Build.VERSION.SDK_INT,
        paired = wirelessState.paired,
        autoWatching = wirelessState.autoWatching,
        wifiConnected = wirelessState.wifiConnected,
        devOptionsOn = devOptionsOn,
        adbWifiOn = adbWifiOn,
        canAutoEnableAdbWifi = env.canAutoEnableAdbWifi,
    )

    Column(
        modifier.fillMaxSize().background(palette.bg).statusBarsPadding()
            .navigationBarsPadding().testTag("sol-orbit-permissions"),
    ) {
        if (firstRun) {
            Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (isCodexMobile) solTr("无线调试与自动配权", "Wireless auto-setup") else solTr("手机权限", "Device permissions"),
                    color = palette.ink,
                    style = SolType.Title,
                    modifier = Modifier.weight(1f).padding(vertical = 12.dp),
                )
                TextButton(onClick = { app.auth.signOut() }, modifier = Modifier.testTag("solnext-switch-account")) {
                    Text(solTr("切换账号", "Switch account"), color = palette.blue)
                }
            }
            OrbitOnboardingStepHeader(palette, 2, Modifier.padding(horizontal = 18.dp, vertical = 4.dp))
        } else if (page == MobilePermissionPage.VIRTUAL_SCREEN) {
            OrbitSubPageTopBar(palette, solTr("连接虚拟屏与自动配权", "Connect virtual screen"), onBack)
            LaunchedEffect(allCoreReady, lifecycleState) {
                if (allCoreReady && lifecycleState == Lifecycle.State.RESUMED && app.bgHelper.connected.value) {
                    delay(600L)
                    onBack()
                }
            }
        } else if (page == MobilePermissionPage.MAIN_SCREEN) {
            OrbitSubPageTopBar(palette, solTr("主屏操控", "Main screen control"), onBack)
        } else {
            OrbitSubPageTopBar(palette, solTr("权限与无线调试", "Permissions & wireless"), onBack) {
                TextButton(onClick = ::manage) { Text(solTr("系统设置", "Settings"), color = palette.blue) }
            }
        }

        Column(
            Modifier.weight(1f).imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) content@{
            if (isCodexMobile && page != MobilePermissionPage.MAIN_SCREEN) {
                val romTip = remember(language) { SolRomAdapter.developerOptionsTip(language = language) }
                val primaryBusy = autoSetupBusy || wirelessState.busy || shizuku.busy
                val accentColor = if (wizardStep == WirelessAutoSetupStep.ALL_READY) palette.green else palette.blue
                val cardBorder = BorderStroke(
                    1.dp,
                    if (wizardStep == WirelessAutoSetupStep.ALL_READY) palette.green.copy(alpha = 0.45f) else palette.border,
                )

                // =========================================================================
                // SINGLE-FOCUS HERO WIZARD: Wireless Debugging -> Auto-Configure All Perms
                // =========================================================================
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = palette.surface,
                    border = cardBorder,
                    modifier = Modifier.fillMaxWidth().testTag("solnext-auto-setup-card"),
                ) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        // Value proposition subtitle at top so users understand WHY we do Wireless Debugging first
                        if (wizardStep != WirelessAutoSetupStep.ALL_READY) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = palette.blueContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = solTr(
                                        "只需配置 1 次无线调试，连上后自动替你配齐无障碍、通知、后台保活、悬浮窗等全部权限，不用手动一个个翻设置。",
                                        "Configure Wireless Debugging once — once connected, Accessibility, notifications, battery whitelist, overlay & all permissions auto-configure in 1 second.",
                                    ),
                                    color = palette.onBlueContainer,
                                    style = SolType.Caption.copy(lineHeight = 18.sp),
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                )
                            }
                        }

                        // Visual 4-Step Pipeline Stepper (hidden only for Shizuku fast-track / Legacy Android)
                        if (wizardStep != WirelessAutoSetupStep.SHIZUKU_FAST_TRACK &&
                            wizardStep != WirelessAutoSetupStep.LEGACY_ANDROID
                        ) {
                            val step1Done = devOptionsOn || helperConnected || wirelessState.paired
                            val step2Done = (step1Done && adbWifiOn) || helperConnected
                            val step3Done = helperConnected
                            val step4Done = allCoreReady
                            val activeIndex = when (wizardStep) {
                                WirelessAutoSetupStep.STEP_WIFI, WirelessAutoSetupStep.STEP_DEV_OPTIONS -> 0
                                WirelessAutoSetupStep.STEP_ENABLE_WIRELESS -> 1
                                WirelessAutoSetupStep.STEP_PAIR_CODE, WirelessAutoSetupStep.RECONNECT_PAIRED -> 2
                                WirelessAutoSetupStep.AUTO_CONFIGURING -> 3
                                else -> 4
                            }
                            WizardStepperBar(
                                palette = palette,
                                steps = listOf(
                                    WizardStepBadge(solTr("1.开发者", "1.Dev"), step1Done, activeIndex == 0),
                                    WizardStepBadge(solTr("2.无线调试", "2.Wireless"), step2Done, activeIndex == 1),
                                    WizardStepBadge(solTr("3.配对连接", "3.Pair"), step3Done, activeIndex == 2),
                                    WizardStepBadge(solTr("4.自动配权", "4.Auto-All"), step4Done, activeIndex == 3),
                                ),
                            )
                        }

                        // Step Title
                        Text(
                            text = when (wizardStep) {
                                WirelessAutoSetupStep.ALL_READY ->
                                    solTr("✓ 无线调试与全部权限已自动配齐", "✓ Wireless Debugging & all permissions ready")
                                WirelessAutoSetupStep.AUTO_CONFIGURING ->
                                    solTr("⚡ 无线调试已连上 · 正在自动配齐全部权限…", "⚡ Connected · Auto-configuring all permissions…")
                                WirelessAutoSetupStep.SHIZUKU_FAST_TRACK ->
                                    if (shizuku.permissionGranted) {
                                        solTr("⚡ 检测到 Shizuku 已授权 · 点 1 下免配对全配齐", "⚡ Shizuku authorized · 1-tap full setup")
                                    } else {
                                        solTr("⚡ 检测到 Shizuku 运行中 · 1 步免配对配齐全部权限", "⚡ Shizuku running · 1 tap to auto-configure all")
                                    }
                                WirelessAutoSetupStep.RECONNECT_PAIRED ->
                                    solTr("本机已配对过 · 点一下重连并自动配齐全部权限", "Device already paired · 1-tap reconnect & auto-setup")
                                WirelessAutoSetupStep.STEP_WIFI ->
                                    solTr("先连接任意 Wi-Fi（配对无线调试需要）", "Connect to any Wi-Fi first")
                                WirelessAutoSetupStep.STEP_DEV_OPTIONS ->
                                    solTr("第 1 步：开启「开发者选项」", "Step 1: Enable Developer options")
                                WirelessAutoSetupStep.STEP_ENABLE_WIRELESS ->
                                    if (wirelessState.paired) {
                                        solTr("已配对过 · 重新打开「无线调试」开关即可", "Already paired · Turn Wireless debugging back on")
                                    } else {
                                        solTr("第 2 步：打开「无线调试」开关", "Step 2: Turn on Wireless debugging")
                                    }
                                WirelessAutoSetupStep.STEP_PAIR_CODE ->
                                    if (wirelessState.autoWatching) {
                                        solTr("最后一步：请在顶部通知栏填入 6 位配对码", "Final step: Enter 6-digit code in notification")
                                    } else {
                                        solTr("第 3 步（最后一步）：配对后自动配齐全部权限", "Step 3 (Final): Pair to auto-configure all")
                                    }
                                WirelessAutoSetupStep.LEGACY_ANDROID ->
                                    solTr("当前系统为 Android ${Build.VERSION.RELEASE}（需 Shizuku 或无障碍）", "Android ${Build.VERSION.RELEASE} setup")
                            },
                            color = palette.ink,
                            style = SolType.Title.copy(fontSize = 18.sp, lineHeight = 24.sp),
                        )

                        // Step-specific crystal-clear instructions (ONLY for the active step!)
                        when (wizardStep) {
                            WirelessAutoSetupStep.STEP_WIFI -> {
                                WizardBulletList(
                                    palette = palette,
                                    items = listOf(
                                        solTr("点下方按钮连接任意 Wi-Fi（无需电脑；手机热点的另一台 Wi-Fi 也可以）。", "Tap below to connect to any Wi-Fi network (no PC needed)."),
                                        solTr("连上后直接返回 codex go，页面会自动跳到下一步。", "Return to codex go after connecting — this page advances automatically."),
                                    ),
                                )
                            }
                            WirelessAutoSetupStep.STEP_DEV_OPTIONS -> {
                                WizardBulletList(
                                    palette = palette,
                                    items = listOf(
                                        solTr("点下方按钮打开「关于手机」页面。", "Tap the button below to open About phone."),
                                        romTip,
                                        solTr("看到系统提示「已处于开发者模式」后，直接返回 codex go，会自动进入第 2 步。", "Once Android says you are a developer, return here — Step 2 opens automatically."),
                                    ),
                                )
                            }
                            WirelessAutoSetupStep.STEP_ENABLE_WIRELESS -> {
                                val steps = buildList {
                                    add(solTr("点下方按钮进入「开发者选项」，往下滑找到「无线调试」。", "Tap below to open Developer options and scroll to Wireless debugging."))
                                    add(solTr("打开「无线调试」开关，在弹窗里勾选「始终允许在此网络上调试」并点允许。", "Turn on Wireless debugging, tick 'Always allow on this network', and tap Allow."))
                                    if (romProfile.isHyperOs) {
                                        add(solTr("小米/红米手机：建议顺手打开同一页里的「USB 调试（安全设置）」，配对后即可 1 秒自动授予全部权限。", "Xiaomi/HyperOS: Also enable 'USB debugging (Security settings)' on the same page for 1-second full auto-grant."))
                                    }
                                    add(solTr("开好后返回 codex go，页面会自动跳到最后一步。", "Return to codex go — the final step appears automatically."))
                                }
                                WizardBulletList(palette = palette, items = steps)
                            }
                            WirelessAutoSetupStep.STEP_PAIR_CODE -> {
                                // Live mDNS discovery banner while actively watching
                                if (wirelessState.autoWatching) {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = if (wirelessState.discoveredPairingPort != null) palette.greenSoft else palette.blueContainer,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            Modifier.padding(12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(18.dp),
                                                strokeWidth = 2.dp,
                                                color = if (wirelessState.discoveredPairingPort != null) palette.green else palette.blue,
                                            )
                                            Text(
                                                text = if (wirelessState.discoveredPairingPort != null) {
                                                    solTr(
                                                        "✓ 已扫描到本机配对端口（${wirelessState.discoveredPairingPort}）！直接下拉顶部通知栏点「输入配对码」填 6 位数字发送即可。",
                                                        "✓ Pairing port ${wirelessState.discoveredPairingPort} found! Pull down the notification shade, tap Enter code, and send the 6 digits.",
                                                    )
                                                } else {
                                                    solTr(
                                                        "正在等待配对… 点下方「再次打开无线调试」→ 点「使用配对码配对设备」→ 下拉顶部通知栏填 6 位码。",
                                                        "Waiting for pairing… Open Wireless debugging -> Pair device with pairing code -> enter the 6 digits in the notification.",
                                                    )
                                                },
                                                color = palette.ink,
                                                style = SolType.Caption.copy(fontWeight = FontWeight.Medium, lineHeight = 18.sp),
                                            )
                                        }
                                    }
                                }

                                // Anti-trap visual callout (addresses the #1 reason users fail pairing!)
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = palette.amberSoft,
                                    border = BorderStroke(1.dp, palette.amber.copy(alpha = 0.35f)),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            text = solTr("⚠️ 30 秒搞定秘诀（不要按返回！）", "⚠️ 30-second tip (do NOT press Back!)"),
                                            color = palette.ink,
                                            style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                                        )
                                        WizardBulletList(
                                            palette = palette,
                                            items = listOf(
                                                solTr("点下方按钮进入「无线调试」（若弹出通知权限请点「允许」，用于顶部直接填码）。", "Tap below to open Wireless debugging (tap Allow if asked for Notifications)."),
                                                solTr("点页面里的「使用配对码配对设备」，屏幕中间会弹出 6 位数字。", "Tap 'Pair device with pairing code' to show the 6-digit dialog."),
                                                if (mainReady) {
                                                    solTr("保持弹窗打开 2 秒，无障碍会自动读取配对；若未触发，直接从屏幕顶部下拉通知栏点「输入配对码」填 6 位数字发送！", "Stay on the dialog for 2s for auto-read, or pull down the top notification and tap Enter code!")
                                                } else {
                                                    solTr("保持 6 位数字弹窗不要关！直接从屏幕最顶部下拉通知栏 → 在 codex go 通知里点「输入配对码」填入 6 位数字发送。", "Keep the 6-digit dialog open! Pull down the notification shade -> tap 'Enter code' on the codex go notification and send the 6 digits.")
                                                },
                                            ),
                                        )
                                    }
                                }

                                // If OS notifications or the pairing channel are blocked, surface a direct 1-tap fix right here!
                                val replyAccess = env.replyAccess
                                if (!mainReady && replyAccess != null &&
                                    (replyAccess == ReplyAccess.APP_SETTINGS || replyAccess == ReplyAccess.CHANNEL_SETTINGS)
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = palette.redSoft,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Text(
                                                text = Message.NO_REPLY.text(language),
                                                color = palette.ink,
                                                style = SolType.Caption.copy(lineHeight = 17.sp),
                                                modifier = Modifier.weight(1f),
                                            )
                                            TextButton(
                                                enabled = !wirelessState.busy,
                                                onClick = {
                                                    app.wirelessAdb.openPairingNotificationSettings(
                                                        context,
                                                        replyAccess == ReplyAccess.CHANNEL_SETTINGS,
                                                    )
                                                },
                                            ) {
                                                val label = if (replyAccess == ReplyAccess.CHANNEL_SETTINGS) Message.CHANNEL else Message.NOTIFICATIONS
                                                Text(label.text(language), color = palette.blue)
                                            }
                                        }
                                    }
                                }
                            }
                            WirelessAutoSetupStep.RECONNECT_PAIRED -> {
                                Text(
                                    text = solTr(
                                        "无需再输配对码！点击下方按钮 2 秒重连无线调试，连上后自动配齐无障碍、通知、电池白名单与全部权限。",
                                        "No pairing code needed. Tap below to reconnect in 2 seconds and automatically configure all permissions.",
                                    ),
                                    color = palette.ink2,
                                    style = SolType.Body,
                                )
                            }
                            WirelessAutoSetupStep.SHIZUKU_FAST_TRACK -> {
                                Text(
                                    text = shizuku.statusMessage.ifBlank {
                                        solTr(
                                            "无需无线调试配对码，也支持移动 5G 网络。点一下授权 Shizuku，立即自动配齐无障碍、通知、后台保活与虚拟屏引擎。",
                                            "No pairing code required and works on mobile data. Tap once to authorize Shizuku and auto-configure all permissions.",
                                        )
                                    },
                                    color = palette.ink2,
                                    style = SolType.Body,
                                )
                            }
                            WirelessAutoSetupStep.AUTO_CONFIGURING -> {
                                Text(
                                    text = autoSetupHint.ifBlank { lastAutoSetupSummary }.ifBlank {
                                        solTr(
                                            "正在通过无线调试自动开启无障碍、通知、电池白名单、悬浮窗并预热 Skydive 虚拟屏，请稍候…",
                                            "Automatically granting Accessibility, notifications, battery whitelist, overlay & pre-warming Skydive virtual screen…",
                                        )
                                    },
                                    color = palette.ink2,
                                    style = SolType.Body,
                                )
                            }
                            WirelessAutoSetupStep.ALL_READY -> {
                                Text(
                                    text = autoSetupHint.ifBlank { lastAutoSetupSummary }.ifBlank {
                                        solTr(
                                            "无障碍、通知、电池白名单、悬浮窗与 Skydive 虚拟屏引擎已全部自动配齐，直接开始使用即可！",
                                            "Accessibility, notifications, battery whitelist, overlay & Skydive virtual screen are all automatically configured!",
                                        )
                                    },
                                    color = palette.ink2,
                                    style = SolType.Body,
                                )
                            }
                            WirelessAutoSetupStep.LEGACY_ANDROID -> {
                                Text(
                                    text = solTr(
                                        "Android 10–11 系统不支持本机 6 位配对码。推荐安装并启动 Shizuku 一键配齐，或先开启无障碍权限使用主屏自动化。",
                                        "Android 10–11 does not support on-device 6-digit wireless pairing. Use Shizuku for 1-tap setup, or enable Accessibility below.",
                                    ),
                                    color = palette.ink2,
                                    style = SolType.Body,
                                )
                            }
                        }

                        // Xiaomi / OEM "USB 调试（安全设置）" block detector banner
                        if (helperConnected && securityBlocked && !allCoreReady) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = palette.amberSoft,
                                border = BorderStroke(1.dp, palette.amber.copy(alpha = 0.45f)),
                                modifier = Modifier.fillMaxWidth().testTag("solnext-oem-security-hint"),
                            ) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = solTr(
                                            "⚠ 系统拦截了自动授权（小米/红米常见）",
                                            "⚠ OEM security toggle blocked auto-grant (Xiaomi/HyperOS)",
                                        ),
                                        color = palette.ink,
                                        style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                                    )
                                    Text(
                                        text = solTr(
                                            "请去「开发者选项」打开「USB 调试（安全设置）」，返回后点一下下方按钮即可 1 秒自动配齐全部权限。",
                                            "Open Developer options -> enable 'USB debugging (Security settings)', then return and tap below to finish in 1 second.",
                                        ),
                                        color = palette.ink2,
                                        style = SolType.Caption.copy(lineHeight = 18.sp),
                                    )
                                    TextButton(onClick = { SolRomAdapter.openDeveloperOptionsRoot(context) }) {
                                        Text(
                                            solTr("去开发者选项开启「USB 调试（安全设置）」→", "Open Developer options →"),
                                            color = palette.blue,
                                        )
                                    }
                                }

                                // If OS notifications or the pairing channel are blocked, surface a direct 1-tap fix right here!
                                val replyAccess = env.replyAccess
                                if (!mainReady && replyAccess != null &&
                                    (replyAccess == ReplyAccess.APP_SETTINGS || replyAccess == ReplyAccess.CHANNEL_SETTINGS)
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = palette.redSoft,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Text(
                                                text = Message.NO_REPLY.text(language),
                                                color = palette.ink,
                                                style = SolType.Caption.copy(lineHeight = 17.sp),
                                                modifier = Modifier.weight(1f),
                                            )
                                            TextButton(
                                                enabled = !wirelessState.busy,
                                                onClick = {
                                                    app.wirelessAdb.openPairingNotificationSettings(
                                                        context,
                                                        replyAccess == ReplyAccess.CHANNEL_SETTINGS,
                                                    )
                                                },
                                            ) {
                                                val label = if (replyAccess == ReplyAccess.CHANNEL_SETTINGS) Message.CHANNEL else Message.NOTIFICATIONS
                                                Text(label.text(language), color = palette.blue)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Show live error message clearly if pairing/connection reported an error
                        if (!helperConnected && wirelessState.isError && wirelessState.statusMessage.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = palette.redSoft,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = wirelessState.statusMessage,
                                    color = palette.red,
                                    style = SolType.Caption.copy(lineHeight = 18.sp),
                                    modifier = Modifier.padding(10.dp),
                                )
                            }
                        }

                        // Live real-time 5-pillar readiness chips (ticks green automatically as shell grants complete!)
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf(
                                solTr("无线调试引擎", "Wireless") to helperConnected,
                                solTr("无障碍", "Accessibility") to mainReady,
                                solTr("通知", "Notifications") to liveNotifOk,
                                solTr("电池白名单", "Battery") to liveBatteryOk,
                                (if (!liveOverlayOk && allCoreReady) solTr("悬浮窗(可选)", "Overlay (opt)") else solTr("悬浮窗", "Overlay")) to liveOverlayOk,
                            ).forEach { (label, ok) ->
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = if (ok) palette.greenSoft else palette.surfaceHigh,
                                ) {
                                    Text(
                                        text = "${if (ok) "✓" else "○"} $label",
                                        color = if (ok) palette.green else palette.ink2,
                                        style = SolType.Caption.copy(fontWeight = if (ok) FontWeight.SemiBold else FontWeight.Normal),
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    )
                                }
                            }
                        }

                        // SINGLE UNMISTAKABLE PRIMARY ACTION BUTTON
                        Button(
                            enabled = !primaryBusy,
                            onClick = {
                                when (wizardStep) {
                                    WirelessAutoSetupStep.ALL_READY -> triggerFullAutoGrant(force = true)
                                    WirelessAutoSetupStep.AUTO_CONFIGURING -> triggerFullAutoGrant(force = true)
                                    WirelessAutoSetupStep.SHIZUKU_FAST_TRACK -> app.shizukuBridge.requestOrStart(context)
                                    WirelessAutoSetupStep.RECONNECT_PAIRED -> {
                                        scope.launch { app.wirelessAdb.connectAndLaunchHelper() }
                                    }
                                    WirelessAutoSetupStep.STEP_WIFI -> SolRomAdapter.openWifiSettings(context)
                                    WirelessAutoSetupStep.STEP_DEV_OPTIONS -> SolRomAdapter.openAboutPhoneSettings(context)
                                    WirelessAutoSetupStep.STEP_ENABLE_WIRELESS -> SolRomAdapter.openDeveloperOptions(context)
                                    WirelessAutoSetupStep.STEP_PAIR_CODE -> {
                                        if (wirelessState.autoWatching) {
                                            app.wirelessAdb.openWirelessDebuggingSettings(context)
                                        } else {
                                            onPair()
                                        }
                                    }
                                    WirelessAutoSetupStep.LEGACY_ANDROID -> {
                                        if (shizuku.installed) app.shizukuBridge.requestOrStart(context)
                                        else SolPermissionBootstrap.launchSpecialPermission(context, "a11y")
                                    }
                                }
                            },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().height(50.dp).testTag("solnext-one-tap-auto-setup"),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = accentColor,
                                contentColor = palette.onBlue,
                            ),
                        ) {
                            Text(
                                text = when {
                                    autoSetupBusy -> solTr("正在自动配齐全部权限…", "Auto-configuring all permissions…")
                                    shizuku.busy -> solTr("正在通过 Shizuku 启动并配齐权限…", "Starting via Shizuku…")
                                    wirelessState.busy -> solTr("正在连接无线调试…", "Connecting Wireless Debugging…")
                                    wizardStep == WirelessAutoSetupStep.ALL_READY ->
                                        solTr("✓ 已全部配齐 · 复检并同步", "✓ All ready · Re-verify & sync")
                                    wizardStep == WirelessAutoSetupStep.AUTO_CONFIGURING ->
                                        solTr("⚡ 立即自动配齐剩余权限", "⚡ Auto-configure remaining permissions")
                                    wizardStep == WirelessAutoSetupStep.SHIZUKU_FAST_TRACK && shizuku.permissionGranted ->
                                        solTr("⚡ 通过 Shizuku 一键启动并配齐全部权限", "⚡ Start via Shizuku & auto-configure all")
                                    wizardStep == WirelessAutoSetupStep.SHIZUKU_FAST_TRACK ->
                                        solTr("⚡ 授权 Shizuku 并自动配齐全部权限", "⚡ Authorize Shizuku & auto-configure all")
                                    wizardStep == WirelessAutoSetupStep.RECONNECT_PAIRED ->
                                        solTr("⚡ 一键重连并自动配齐全部权限", "⚡ 1-tap reconnect & auto-configure all")
                                    wizardStep == WirelessAutoSetupStep.STEP_WIFI ->
                                        solTr("去连接 Wi-Fi →", "Open Wi-Fi settings →")
                                    wizardStep == WirelessAutoSetupStep.STEP_DEV_OPTIONS ->
                                        solTr("① 去「关于手机」连点版本号 7 次 →", "1. Open About phone (tap Build 7x) →")
                                    wizardStep == WirelessAutoSetupStep.STEP_ENABLE_WIRELESS ->
                                        solTr("② 去打开「无线调试」开关 →", "2. Open Wireless debugging →")
                                    wizardStep == WirelessAutoSetupStep.STEP_PAIR_CODE && wirelessState.autoWatching ->
                                        solTr("再次打开「无线调试」弹窗 →", "Re-open Wireless debugging →")
                                    wizardStep == WirelessAutoSetupStep.STEP_PAIR_CODE ->
                                        solTr("③ 去配对无线调试（配好自动配齐全部权限）→", "3. Pair Wireless Debugging (auto-setup all) →")
                                    shizuku.installed ->
                                        solTr("打开 Shizuku 一键启动", "Open Shizuku")
                                    else ->
                                        solTr("去开启无障碍服务", "Enable Accessibility")
                                },
                                style = SolType.BodyStrong,
                            )
                        }

                        // Contextual secondary quick action row (rendered ONLY when non-empty; never shadows escape hatches!)
                        val showCancelAndSplit = wirelessState.autoWatching
                        val showRepair = !showCancelAndSplit && wizardStep == WirelessAutoSetupStep.RECONNECT_PAIRED
                        val showPairedReconnectEscape = !showCancelAndSplit && !helperConnected &&
                            wirelessState.paired && wizardStep == WirelessAutoSetupStep.STEP_ENABLE_WIRELESS
                        val showDirectPairEscape = !showCancelAndSplit && !helperConnected && !wirelessState.paired &&
                            (wizardStep == WirelessAutoSetupStep.STEP_DEV_OPTIONS || wizardStep == WirelessAutoSetupStep.STEP_ENABLE_WIRELESS)
                        val showShizukuShortcut = !showCancelAndSplit && !helperConnected && shizuku.installed && !shizuku.running
                        if (showCancelAndSplit || showRepair || showPairedReconnectEscape || showDirectPairEscape || showShizukuShortcut) {
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                if (showCancelAndSplit) {
                                    TextButton(onClick = { app.wirelessAdb.stopAutoPairingWatch() }) {
                                        Text(solTr("取消本次配对", "Cancel pairing"), color = palette.ink2)
                                    }
                                    TextButton(onClick = {
                                        showAdvancedManual = true
                                        openManualFormTrigger++
                                    }) {
                                        Text(solTr("改用分屏手动输码", "Manual split-screen"), color = palette.blue)
                                    }
                                }
                                if (showRepair) {
                                    TextButton(
                                        enabled = !wirelessState.busy,
                                        onClick = onPair,
                                        modifier = Modifier.testTag("wireless-repair"),
                                    ) {
                                        Text(solTr("授权失效？重新配对", "Pair again"), color = palette.blue)
                                    }
                                }
                                if (showPairedReconnectEscape) {
                                    TextButton(
                                        enabled = !wirelessState.busy,
                                        onClick = { scope.launch { app.wirelessAdb.connectAndLaunchHelper() } },
                                    ) {
                                        Text(solTr("已开好无线调试？一键重连", "Already on? Reconnect"), color = palette.blue)
                                    }
                                }
                                if (showDirectPairEscape) {
                                    TextButton(enabled = !wirelessState.busy, onClick = onPair) {
                                        Text(solTr("已开好无线调试？直接配对", "Already on? Pair now"), color = palette.blue)
                                    }
                                }
                                if (showShizukuShortcut) {
                                    TextButton(onClick = { app.shizukuBridge.requestOrStart(context) }) {
                                        Text(solTr("已装 Shizuku？点此免配对", "Use Shizuku"), color = palette.blue)
                                    }
                                }
                            }
                        }
                    }
                }

                // =========================================================================
                // COLLAPSIBLE MANUAL / ADVANCED SECTION (Collapsed by default for clarity!)
                // =========================================================================
                Surface(
                    onClick = { showAdvancedManual = !showAdvancedManual },
                    shape = RoundedCornerShape(16.dp),
                    color = palette.surface,
                    modifier = Modifier.fillMaxWidth().testTag("solnext-optional-controls"),
                ) {
                    Row(
                        Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                solTr("手动设置 / 分屏输码 / 查看全部权限明细", "Manual setup / split-screen code / permission details"),
                                color = palette.ink,
                                style = SolType.BodyStrong.copy(fontSize = 14.sp),
                            )
                            Text(
                                solTr("自动配对走不通时可展开这里分屏手动输码或逐项调整", "Expand only if you need manual pairing or per-permission controls"),
                                color = palette.ink2,
                                style = SolType.Caption,
                            )
                        }
                        OrbitIcon(if (showAdvancedManual) OrbitIconKind.CHEVRON_UP else OrbitIconKind.CHEVRON_DOWN, palette.ink2)
                    }
                }

                if (showAdvancedManual) {
                    if (shizuku.installed || shizuku.running) {
                        OrbitPermRow(
                            palette = palette,
                            title = solTr("Shizuku 一键通道", "Shizuku fast start"),
                            subtitle = when {
                                helperConnected && shizuku.permissionGranted -> solTr("运行中 · 已授权（移动网络也可用）", "Running · Authorized (works on mobile data)")
                                shizuku.running && shizuku.permissionGranted -> solTr("Shizuku 已授权，点此启动引擎并配齐权限。", "Authorized. Tap to launch helper & auto-configure.")
                                shizuku.running -> solTr("Shizuku 运行中，点此授权即可免配对配齐权限。", "Running. Tap to authorize — no pairing needed.")
                                else -> solTr("检测到已安装 Shizuku，先打开 Shizuku 启动服务。", "Installed. Open Shizuku to start its service.")
                            },
                            granted = helperConnected && shizuku.permissionGranted,
                            action = when {
                                shizuku.busy -> solTr("启动中", "Starting")
                                helperConnected && shizuku.permissionGranted -> connected
                                shizuku.running && shizuku.permissionGranted -> solTr("一键启动", "Start")
                                shizuku.running -> solTr("去授权", "Authorize")
                                else -> solTr("打开", "Open")
                            },
                        ) {
                            if (!shizuku.busy) app.shizukuBridge.requestOrStart(context)
                        }
                    }

                    val mode = mobileWirelessMode(Build.VERSION.SDK_INT, wirelessState.paired)
                    val canPair = mode == MobileWirelessMode.PAIRING
                    if (!helperConnected && mode != MobileWirelessMode.USB_ONLY) {
                        if (canPair) {
                            Text(
                                pairingPrivacy(language),
                                color = palette.ink2,
                                style = SolType.Caption,
                                modifier = Modifier.testTag("wireless-pairing-privacy"),
                            )
                            val access = env.replyAccess
                            if (access != null && access != ReplyAccess.AVAILABLE) {
                                Text(Message.NO_REPLY.text(language), color = palette.ink, style = SolType.Caption)
                                TextButton(
                                    enabled = pending == null && !wirelessState.busy,
                                    modifier = Modifier.testTag("wireless-enable-reply"),
                                    onClick = {
                                        if (access == ReplyAccess.REQUEST && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                            denied != Manifest.permission.POST_NOTIFICATIONS
                                        ) ask(Manifest.permission.POST_NOTIFICATIONS)
                                        else app.wirelessAdb.openPairingNotificationSettings(context, access == ReplyAccess.CHANNEL_SETTINGS)
                                    },
                                ) {
                                    val label = if (access == ReplyAccess.CHANNEL_SETTINGS) Message.CHANNEL else Message.NOTIFICATIONS
                                    Text(label.text(language), color = palette.blue)
                                }
                            }
                        }
                        WirelessSetupHelp(app, palette, wirelessState, canPair, onPair, openManualFormTrigger)
                    } else if (!helperConnected && !canPair && wirelessState.wirelessSupported) {
                        Text(
                            Message.NEEDS_ANDROID_12.text(language),
                            color = palette.ink2,
                            style = SolType.Caption,
                            modifier = Modifier.testTag("wireless-version-help"),
                        )
                    }

                    if (!mainReady && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        ai.sol.next.os.SolRestrictedSettingsGuideCard(
                            english = language.startsWith("en", ignoreCase = true),
                            surfaceColor = palette.surface,
                            inkColor = palette.ink,
                            mutedInkColor = palette.ink2,
                            accentColor = palette.blue,
                            onOpenAccessibility = {
                                SolPermissionBootstrap.launchSpecialPermission(context, "a11y")
                            },
                        )
                    }

                    MobilePermissionRows(
                        palette, app, permissionRefreshTick + refresh, accessibility,
                        onChange = { refresh++ }, onDevices = { showAdvancedManual = true },
                    )
                    if (helperConnected) {
                        var rescueBusy by remember { mutableStateOf(false) }
                        var rescueHint by remember { mutableStateOf<String?>(null) }
                        val rescueOkText = solTr("已恢复主屏窗口全屏状态与系统默认显示参数。", "Display-0 windows & system display defaults restored.")
                        val rescueFailText = solTr("恢复指令未完全执行，请确认无线调试或 Shizuku 在线。", "Helper unavailable; reconnect Wireless debugging or Shizuku.")
                        OrbitPermRow(
                            palette = palette,
                            title = solTr("一键修复主屏窗口与系统显示", "Reset Display-0 windows & defaults"),
                            subtitle = rescueHint ?: solTr(
                                "若其他 App 从后台切回时出现半屏裁切、窗口错位或系统刷新率/动画异常，点此一键恢复主屏全屏状态与默认显示参数（无需重启）。",
                                "Heals Display-0 app window bounds, restores animation scales & default refresh rate without rebooting.",
                            ),
                            granted = false,
                            action = if (rescueBusy) solTr("修复中", "Fixing") else solTr("一键恢复", "Reset"),
                        ) {
                            if (rescueBusy) return@OrbitPermRow
                            rescueBusy = true
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    runCatching {
                                        app.bgHelper.runShellCommand(ai.sol.next.bg.SolBgShellService.INTERNAL_RESCUE_SYSTEM_DISPLAY_CMD)
                                    }.getOrNull()
                                }
                                rescueBusy = false
                                rescueHint = if (res?.first == 0) rescueOkText else rescueFailText
                            }
                        }
                    }
                }

                // In Settings page (not firstRun / not virtual screen prompt), keep floating controls & OTA updater accessible
                if (!firstRun && page == MobilePermissionPage.SETTINGS) {
                    val on by app.settings.floatingCapsule.collectAsState()
                    val enableFloating = rememberFloatingWindowRequest(app) { app.settings.setFloatingCapsule(true) }
                    OrbitPermRow(
                        palette,
                        solTr("悬浮窗与共享", "Floating controls"),
                        if (liveOverlayOk) solTr("切换应用后轻点浮标，可语音、打字或共享画面。共享和接管分别确认。", "Tap the floating pointer to talk or type. Screen sharing and control are separate.")
                        else solTr("允许在其他应用上方显示，按需共享屏幕或单个应用。", "Allow display over apps to use screen sharing."),
                        liveOverlayOk && on,
                        if (liveOverlayOk && on) solTr("关闭", "Turn off") else enable,
                    ) {
                        if (liveOverlayOk && on) app.settings.setFloatingCapsule(false) else enableFloating()
                    }
                    MobileUpdateEntry(app, palette)
                }
                return@content
            }

            // =========================================================================
            // LEGACY / MAIN_SCREEN PATH (non-CodexMobile editions or MAIN_SCREEN subpage)
            // =========================================================================
            if (firstRun || page == MobilePermissionPage.SETTINGS) {
                MobilePermissionRows(
                    palette, app, permissionRefreshTick + refresh, accessibility,
                    onChange = { refresh++ }, onDevices = { showAdvancedManual = true },
                )
            }
            if (page == MobilePermissionPage.MAIN_SCREEN) {
                Text(
                    solTr("开启后请回到目标应用，在悬浮窗中重新确认接管。", "Return to the target app and confirm control in the overlay after enabling access."),
                    color = palette.ink2,
                    style = SolType.Body,
                )
            }
            val showLegacyMainRow = page == MobilePermissionPage.MAIN_SCREEN ||
                (!isCodexMobile && page != MobilePermissionPage.VIRTUAL_SCREEN)
            if (showLegacyMainRow) {
                OrbitPermRow(
                    palette,
                    solTr("主屏操控", "Main screen"),
                    when (accessibility) {
                        AccessibilityHealth.CHECKING -> solTr("正在检查无障碍服务。", "Checking Accessibility.")
                        AccessibilityHealth.CONNECTING -> solTr("开关已开启，正在等待系统连接无障碍服务。", "Accessibility is enabled. Waiting for Android to connect.")
                        AccessibilityHealth.READY -> solTr("无障碍服务已连接，可读取界面、点击和输入。", "Accessibility can read the screen, tap and type.")
                        AccessibilityHealth.DISCONNECTED -> solTr("服务已断开。请在系统无障碍设置中关闭再开启 codex go。", "Accessibility disconnected. In Accessibility settings, turn codex go off and on again.")
                        AccessibilityHealth.OFF -> solTr("在无障碍设置中开启 codex go，允许读取界面、点击和输入。", "In Accessibility settings, enable codex go to read the screen, tap and type.")
                    },
                    mainReady,
                    when (accessibility) {
                        AccessibilityHealth.READY -> connected
                        AccessibilityHealth.CONNECTING, AccessibilityHealth.CHECKING -> solTr("设置", "Settings")
                        AccessibilityHealth.DISCONNECTED -> solTr("去重连", "Reconnect")
                        AccessibilityHealth.OFF -> enable
                    },
                ) { SolPermissionBootstrap.launchSpecialPermission(context, "a11y") }
            }
            if (page == MobilePermissionPage.MAIN_SCREEN) return@content

            val mode = mobileWirelessMode(Build.VERSION.SDK_INT, wirelessState.paired)
            val canPair = mode == MobileWirelessMode.PAIRING
            if (wirelessState.wirelessSupported && !helperConnected && !canPair) {
                Text(
                    Message.NEEDS_ANDROID_12.text(language),
                    color = palette.ink2,
                    style = SolType.Body,
                    modifier = Modifier.testTag("wireless-version-help"),
                )
            }
            if (mode != MobileWirelessMode.USB_ONLY || helperConnected) {
                val entry = WirelessPairingGuide.entry(helperConnected, wirelessState.busy, canPair && wirelessState.autoWatching, wirelessState.paired)
                val reconnecting = remember(app) { java.util.concurrent.atomic.AtomicBoolean(false) }
                if (canPair && !helperConnected) {
                    Text(pairingPrivacy(language), color = palette.ink2, style = SolType.Body, modifier = Modifier.testTag("wireless-pairing-privacy"))
                }
                OrbitPermRow(
                    palette,
                    solTr("独立虚拟屏", "Virtual screen"),
                    when {
                        helperConnected -> solTr("后台助手已连接，可在独立屏幕操作应用。", "The helper can operate apps on a separate display.")
                        entry == Entry.RECONNECT -> Message.PAIRED_OFFLINE.text(language)
                        entry == Entry.BUSY && wirelessState.paired && !wirelessState.autoWatching -> Message.CONNECTING.text(language)
                        wirelessState.busy || wirelessState.autoWatching || wirelessState.isError -> wirelessState.statusMessage
                        language == "zh-TW" -> "連接可信任的 Wi-Fi，在「開發人員選項」開啟「無線偵錯」，選擇使用配對碼配對裝置。"
                        else -> solTr("连接可信 Wi-Fi，开启「无线调试」，选择「使用配对码配对设备」。", "Connect to trusted Wi-Fi. In Wireless debugging, select Pair device with pairing code.")
                    },
                    helperConnected,
                    when (entry) {
                        Entry.CONNECTED -> connected
                        Entry.BUSY -> solTr("连接中", "Connecting")
                        Entry.WAITING -> solTr("取消", "Cancel")
                        Entry.RECONNECT -> Message.RECONNECT.text(language)
                        Entry.PAIR -> solTr("配对", "Pair")
                    },
                ) {
                    when (entry) {
                        Entry.CONNECTED -> app.wirelessAdb.openWirelessDebuggingSettings(context)
                        Entry.BUSY -> Unit
                        Entry.WAITING -> app.wirelessAdb.stopAutoPairingWatch()
                        Entry.RECONNECT -> if (reconnecting.compareAndSet(false, true)) {
                            scope.launch {
                                try {
                                    app.wirelessAdb.connectAndLaunchHelper()
                                } finally {
                                    reconnecting.set(false)
                                }
                            }
                        }
                        Entry.PAIR -> if (canPair) onPair()
                    }
                }
                if (!helperConnected) WirelessSetupHelp(app, palette, wirelessState, canPair, onPair)
            }
        }

        if (firstRun) {
            if (isCodexMobile && !allCoreReady) {
                OutlinedButton(
                    onClick = onBack,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, palette.border),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)
                        .testTag("solnext-complete-setup"),
                ) {
                    Text(
                        solTr("暂不配置无线调试，先去配置模型（仅聊天/写代码）", "Skip for now · Configure models (chat & coding only)"),
                        color = palette.ink2,
                        style = SolType.Body.copy(fontSize = 13.5.sp),
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            } else {
                Button(
                    onClick = onBack,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)
                        .testTag("solnext-complete-setup"),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (allCoreReady) palette.green else palette.ink,
                        contentColor = if (allCoreReady) palette.onBlue else palette.bg,
                    ),
                ) {
                    Text(
                        if (allCoreReady) solTr("✓ 全部权限已就绪 · 下一步配置模型 →", "✓ All permissions ready · Configure models →")
                        else solTr("下一步，配置模型", "Next, configure models"),
                        modifier = Modifier.padding(vertical = 5.dp),
                    )
                }
            }
        }
    }
}

private data class WizardStepBadge(val label: String, val done: Boolean, val active: Boolean)

@Composable
private fun WizardStepperBar(
    palette: OrbitPalette,
    steps: List<WizardStepBadge>,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        steps.forEach { step ->
            val bg = when {
                step.done -> palette.greenSoft
                step.active -> palette.blueContainer
                else -> palette.surfaceHigh
            }
            val fg = when {
                step.done -> palette.green
                step.active -> palette.onBlueContainer
                else -> palette.ink3
            }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = bg,
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = if (step.done) "✓ ${step.label.substringAfter('.')}" else step.label,
                    color = fg,
                    style = SolType.Caption.copy(
                        fontSize = 11.sp,
                        fontWeight = if (step.active || step.done) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun WizardBulletList(
    palette: OrbitPalette,
    items: List<String>,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items.forEachIndexed { idx, line ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Box(
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(palette.blue.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "${idx + 1}",
                        color = palette.blue,
                        style = SolType.Caption.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold),
                    )
                }
                Text(
                    text = line,
                    color = palette.ink,
                    style = SolType.Body.copy(fontSize = 13.5.sp, lineHeight = 19.sp),
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun WirelessSetupHelp(
    app: SolNextApp,
    palette: OrbitPalette,
    state: SolWirelessAdb.WirelessUiState,
    canPair: Boolean,
    onPair: () -> Unit,
    openManualTrigger: Int = 0,
) {
    val context = LocalContext.current
    val language = LocalSolLanguage.current.code
    var expanded by rememberSaveable { mutableStateOf(false) }
    var manual by rememberSaveable { mutableStateOf((state.isError && !state.paired) || openManualTrigger > 0) }
    LaunchedEffect(state.isError, state.paired) { if (state.isError && !state.paired) manual = true }
    LaunchedEffect(openManualTrigger) { if (openManualTrigger > 0) manual = true }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(enabled = !state.busy, onClick = { manual = !manual }, modifier = Modifier.testTag("wireless-manual-entry")) {
            Text(
                when {
                    manual -> solTr("收起手动输入", "Hide manual entry")
                    state.paired && !state.autoWatching -> if (language == "zh-TW") "手動輸入連線連接埠" else solTr("手动输入连接端口", "Enter connection port")
                    else -> Message.MANUAL.text(language)
                },
                color = palette.blue,
            )
        }
        TextButton(onClick = { expanded = !expanded }) {
            Text(
                if (!canPair && expanded) solTr("收起连接步骤", "Hide connection help")
                else if (!canPair) solTr("查看连接步骤", "View connection steps")
                else if (expanded) solTr("收起配对步骤", "Hide pairing help")
                else solTr("查看配对步骤", "View pairing steps"),
                color = palette.blue,
            )
        }
    }
    if (manual) WirelessManualEntry(app, palette, state, canPair)
    if (expanded) Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            if (language == "zh-TW") "1. 連接可信任的 Wi-Fi，開啟「開發人員選項」中的「無線偵錯」。三星手機若沒有開發人員選項，可在「關於手機」的「軟體資訊」中連點版本號碼 7 次。"
            else solTr(
                "1. 连接可信 Wi-Fi。进入「开发者选项」并开启「无线调试」。找不到开发者选项时，在「关于手机」里连续点 7 次版本号。",
                "1. Connect to trusted Wi-Fi. In Developer options, enable Wireless debugging. To reveal Developer options, tap Build number seven times in About phone.",
            ),
            style = SolType.Body,
            color = palette.ink2,
        )
        Text(
            if (language == "zh-TW") "2. 無線偵錯首頁的「IP 位址和連接埠」中，冒號後是連線連接埠，已配對時可用於重新連線。"
            else solTr(
                "2. 在「无线调试」主页记下「IP 地址和端口」中冒号后的连接端口。已配对的手机可以直接用它重连。",
                "2. Note the connection port after the colon in IP address & port on the main Wireless debugging page. If paired, reconnect using that port.",
            ),
            style = SolType.Body,
            color = palette.ink2,
        )
        if (canPair) Text("3. " + Message.GUIDE.text(language), style = SolType.Body, color = palette.ink2)
        if (canPair) Text(
            if (language == "zh-TW") "若未找到配對連接埠，可在通知中依序輸入配對碼、空格及配對視窗中的連接埠。"
            else solTr(
                "如未发现配对端口，可在通知中依次输入配对码、空格和配对弹窗中的端口。",
                "If discovery fails, reply with the code, a space and the pairing port from the dialog.",
            ),
            style = SolType.Body,
            color = palette.ink2,
        )
    }
    if (canPair && (state.autoWatching || expanded && !state.paired)) {
        TextButton(
            enabled = !state.busy,
            onClick = {
                if (state.autoWatching) app.wirelessAdb.stopAutoPairingWatch()
                onPair()
            },
            modifier = Modifier.testTag("wireless-restart-notification"),
        ) {
            Text(solTr("重新开始通知配对", "Restart notification pairing"), color = palette.blue)
        }
    }
    if (expanded || manual || state.autoWatching || state.paired) {
        TextButton(enabled = !state.busy, onClick = { app.wirelessAdb.openWirelessDebuggingSettings(context) }) {
            Text(solTr("打开系统无线调试设置", "Open Wireless debugging settings"), color = palette.blue)
        }
    }
}

@Composable
private fun WirelessManualEntry(app: SolNextApp, palette: OrbitPalette, state: SolWirelessAdb.WirelessUiState, canPair: Boolean) {
    val scope = rememberCoroutineScope()
    val language = LocalSolLanguage.current.code
    // Never save a code to the activity bundle, logs or preferences.
    var code by remember(state.paired, state.autoWatching) { mutableStateOf("") }
    var pairingPort by remember(state.paired, state.autoWatching) { mutableStateOf("") }
    var connectPort by remember { mutableStateOf("") }
    var showPairing by remember(state.paired) { mutableStateOf(!state.paired) }
    val pair = VirtualWirelessInput.port(pairingPort)
    val connect = VirtualWirelessInput.port(connectPort)
    val canConnect = state.paired && !state.autoWatching
    val takingCode = canPair && (showPairing || state.autoWatching)
    val duplicate = takingCode && pair != null && pair == connect
    val badConnect = connectPort.isNotBlank() && connect == null
    val badPair = pairingPort.isNotBlank() && pair == null
    Column(Modifier.fillMaxWidth().testTag("wireless-manual-form"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val guidance = when {
            takingCode -> Message.SPLIT.text(language)
            canPair -> Message.MANUAL_CONNECT.text(language)
            language == "zh-TW" -> "請輸入無線偵錯首頁的連線連接埠，或留空自動尋找。"
            else -> solTr("填写无线调试主页的连接端口，或留空自动查找。", "Enter the connection port from Wireless debugging or leave it blank for automatic discovery.")
        }
        Text(guidance, style = SolType.Body, color = palette.ink2)
        OutlinedTextField(
            value = connectPort, onValueChange = { connectPort = it },
            label = { Text(if (language == "zh-TW") "連線連接埠 · 無線偵錯首頁" else solTr("连接端口 · 无线调试主页", "Connection port · main page")) },
            singleLine = true, enabled = !state.busy, isError = badConnect || duplicate,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth().testTag("wireless-connect-port"),
        )
        if (canConnect) {
            TextButton(
                enabled = !state.busy && !badConnect && !duplicate,
                onClick = { scope.launch { app.wirelessAdb.connectAndLaunchHelper(manualConnectPort = connect) } },
            ) { Text(solTr("使用现有配对重试连接", "Retry saved connection")) }
            if (canPair && !showPairing) {
                TextButton(enabled = !state.busy, onClick = { showPairing = true }) {
                    Text(solTr("输入新的配对码", "Enter a new pairing code"), color = palette.blue)
                }
            }
        }
        if (takingCode) {
            OutlinedTextField(
                value = pairingPort, onValueChange = { pairingPort = it },
                label = { Text(if (language == "zh-TW") "配對連接埠 · 配對碼視窗" else solTr("配对端口 · 配对码弹窗", "Pairing port · code dialog")) },
                singleLine = true, enabled = !state.busy, isError = badPair || duplicate,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth().testTag("wireless-pairing-port"),
            )
            OutlinedTextField(
                value = code, onValueChange = { code = it },
                label = { Text(solTr("6 位配对码", "Six-digit pairing code")) },
                singleLine = true, enabled = !state.busy,
                isError = code.isNotEmpty() && VirtualWirelessInput.code(code) == null && code.length >= 6,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                modifier = Modifier.fillMaxWidth().testTag("wireless-code"),
            )
        }
        if (duplicate || badConnect || (takingCode && badPair)) {
            Text(
                if (duplicate) solTr("两个端口不同。请检查主页和配对弹窗。", "The two ports must differ. Check the main page and code dialog.")
                else solTr("只填冒号后的数字，范围为 1 至 65535。", "Enter only the port after the colon, from 1 to 65535."),
                color = palette.ink, style = SolType.Body,
            )
        }
        if (takingCode) {
            TextButton(
                enabled = !state.busy && VirtualWirelessInput.code(code) != null && !badConnect && !badPair && !duplicate,
                onClick = {
                    val entered = code
                    code = ""
                    scope.launch { app.wirelessAdb.pairAndStart(entered, pair, connect) }
                },
                modifier = Modifier.testTag("wireless-manual-submit"),
            ) { Text(if (language == "zh-TW") "配對並連線" else solTr("配对并连接", "Pair and connect")) }
        }
    }
}
