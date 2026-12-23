/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.auth.SolAccountAuthManager
import ai.sol.next.i18n.solTr
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.os.SolPermissionBootstrap
import ai.sol.next.os.SolRomAdapter
import ai.sol.next.os.UpgradePermissionReview
import ai.sol.next.ui.theme.SolType
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.clickable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.runtime.rememberCoroutineScope

/** Permission setup. The existing permission audit determines which actions are offered. */
@Composable
fun SolOrbitOnboardingScreen(
    isDark: Boolean,
    app: SolNextApp,
    currentAccount: SolAccountAuthManager.SolUserAccount?,
    bgConnected: Boolean,
    permAudit: SolPermissionBootstrap.PermissionAudit,
    notifGranted: Boolean,
    callPermsGranted: Boolean,
    isHarmonySystem: Boolean,
    onRequestAllRuntimePermissions: () -> Unit,
    onStartWirelessPairing: () -> Unit,
    onManualRefresh: () -> Unit,
    onSwitchAccount: () -> Unit,
    onEnterWorkspace: () -> Unit,
    onSkipWirelessStep: () -> Unit,
    updateReview: Boolean = false,
    serviceConnected: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val palette = rememberOrbitPalette(isDark)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val activeLang = ai.sol.next.i18n.LocalSolLanguage.current
    val isZh = activeLang == ai.sol.next.i18n.SolLanguage.ZH_CN || activeLang == ai.sol.next.i18n.SolLanguage.ZH_TW
    val wirelessState by app.wirelessAdb.state.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    var sysRefreshTick by remember { mutableStateOf(0) }
    var oneTapBusy by remember { mutableStateOf(false) }
    var oneTapCascadeActive by remember { mutableStateOf(false) }
    var visitedCascadeIds by remember { mutableStateOf(emptySet<String>()) }
    var oneTapFeedback by remember { mutableStateOf("") }
    val sysAdminAudit = remember(permAudit, bgConnected, serviceConnected, sysRefreshTick) {
        SolPermissionBootstrap.systemManagementAudit(context)
    }

    LaunchedEffect(Unit) {
        if (!isHarmonySystem) {
            app.wirelessAdb.refreshEnvironmentStatus()
        }
    }

    val micGranted = permAudit.allRuntimeGranted
    val step1Granted = micGranted && notifGranted && callPermsGranted

    fun advanceOneTapCascade() {
        val latest = SolPermissionBootstrap.systemManagementAudit(context)
        val missingIds = latest.missingItems.map { it.id }
        val nextId = SolPermissionBootstrap.nextOneTapCascadeStep(missingIds, visitedCascadeIds)
        if (nextId != null) {
            visitedCascadeIds = visitedCascadeIds + nextId
            val label = latest.items.firstOrNull { it.id == nextId }?.title ?: nextId
            oneTapFeedback = if (isZh) "正在一键引导：$label（开启后返回自动跳转下一项）" else "Guiding: $label (return to auto-continue)"
            SolPermissionBootstrap.launchSpecialPermission(context, nextId)
        } else {
            oneTapCascadeActive = false
            oneTapFeedback = if (latest.allGranted) {
                if (isZh) "✓ 全部系统管理权限已就绪" else "✓ All system management permissions ready"
            } else {
                if (isZh) "已完成本轮一键引导（已授权 ${latest.grantedCount}/${latest.totalCount} 项）"
                else "Guided setup finished (${latest.grantedCount}/${latest.totalCount} granted)"
            }
        }
    }

    DisposableEffect(lifecycleOwner, oneTapCascadeActive, visitedCascadeIds) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                sysRefreshTick++
                onManualRefresh()
                if (oneTapCascadeActive) {
                    advanceOneTapCascade()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun runOneTapFullSystemSetup() {
        if (oneTapBusy) return
        oneTapBusy = true
        visitedCascadeIds = emptySet()
        scope.launch {
            try {
                // Fast Path A: If Wireless ADB helper is online (or paired), configure all runtime + AppOps + A11y in <1s!
                var helperOnline = app.bgHelper.connected.value
                if (!helperOnline && wirelessState.paired) {
                    oneTapFeedback = if (isZh) "正在连接无线调试助手以一键批量授权…" else "Connecting helper for instant 1-tap grant…"
                    withTimeoutOrNull(2_000L) {
                        app.wirelessAdb.connectAndLaunchHelper(silent = true)
                    }
                    helperOnline = app.bgHelper.connected.value
                }
                if (helperOnline) {
                    val shellMsg = withContext(Dispatchers.IO) {
                        SolRomAdapter.applyShellPermissionFixes(context) { cmd ->
                            app.bgHelper.runShellCommand(cmd)
                        }
                    }
                    oneTapFeedback = shellMsg
                    sysRefreshTick++
                    onManualRefresh()
                    // Device Admin is the only Android privilege that requires an explicit user tap in the OS dialog
                    if (!SolPermissionBootstrap.hasDeviceAdminEnabled(context)) {
                        visitedCascadeIds = setOf("device_admin")
                        SolPermissionBootstrap.launchSpecialPermission(context, "device_admin")
                    }
                    return@launch
                }

                // Fast Path B: No ADB helper yet — trigger single batched runtime prompt, then auto-cascade on resume!
                oneTapCascadeActive = true
                if (!step1Granted) {
                    oneTapFeedback = if (isZh) "第 1 步：请允许语音/通知/通话批量弹窗，之后自动串联系统管理权限" else "Step 1: Grant batched permissions, then auto-guiding system settings"
                    onRequestAllRuntimePermissions()
                } else {
                    advanceOneTapCascade()
                }
            } finally {
                oneTapBusy = false
            }
        }
    }
    val a11yEnabled = permAudit.specialItems.firstOrNull { it.id == "a11y" }?.granted == true
    val a11yGranted = if (updateReview) serviceConnected else a11yEnabled
    val a11yNeedsReconnect = updateReview && a11yEnabled && !serviceConnected
    val overlayGranted = permAudit.specialItems.firstOrNull { it.id == "overlay" }?.granted == true
    val batteryGranted = permAudit.specialItems.firstOrNull { it.id == "battery" }?.granted == true
    val step3Granted = overlayGranted && batteryGranted
    val wirelessNeeded = !isHarmonySystem
    val wirelessGranted = !wirelessNeeded || bgConnected
    // Core required permissions match SolPermissionBootstrap.audit(context): Microphone + Accessibility.
    // Notifications / Calls / Overlay / Battery / Wireless ADB remain non-blocking recommendations.
    val coreDone = micGranted && a11yGranted
    val mandatoryDone = step1Granted && a11yGranted && step3Granted
    val mandatoryRemainingCount = (if (step1Granted) 0 else 1) +
        (if (a11yGranted) 0 else 1) +
        (if (step3Granted) 0 else 1)
    val allDone = mandatoryDone && wirelessGranted

    // Once core permissions AND wireless helper are both satisfied during onboarding,
    // record onboarding completion so subsequent cold starts (before ADB socket reconnects)
    // or outdoor 5G sessions NEVER re-trap the user in onboarding!
    LaunchedEffect(coreDone, bgConnected, updateReview) {
        if (!updateReview && coreDone && bgConnected) {
            if (!app.settings.mandatoryPermsVerified.value) app.settings.setMandatoryPermsVerified(true)
            if (!app.settings.onboardingWirelessSkipped.value) app.settings.setOnboardingWirelessSkipped(true)
            if (!app.settings.onboardingCompletedOnce.value) app.settings.setOnboardingCompletedOnce(true)
        }
    }

    val step3Subtitle = when {
        step3Granted -> solTr("已就绪 · 悬浮操控与后台运行稳定", "Ready · Overlay controls & background keep-alive active")
        !overlayGranted && !batteryGranted -> solTr(
            "让任务切到后台时依然稳定不中断，并支持跨应用悬浮球随时操控",
            "Keeps background tasks running reliably and enables cross-app floating controls",
        )
        !overlayGranted -> solTr(
            "还差「悬浮窗显示」，开启后可在任意应用上方随时查看或暂停任务",
            "Overlay permission needed so you can monitor or pause tasks above any app",
        )
        else -> solTr(
            "还差「后台省电白名单」，开启后切屏聊天时后台代办不会被系统挂起",
            "Battery optimization exemption needed so Android won't freeze background tasks",
        )
    }

    fun openRuntimeOrAppPermissions() {
        if (!step1Granted) {
            onRequestAllRuntimePermissions()
        } else {
            val details = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(details) }
                .onFailure { onRequestAllRuntimePermissions() }
            onManualRefresh()
        }
    }

    fun openAccessibilitySettings() {
        val component = ComponentName(context.packageName, SolOsAccessibilityService::class.java.name).flattenToString()
        val highlight = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(":settings:fragment_args_key", component)
            putExtra(":settings:show_fragment_args", Bundle().apply { putString(":settings:fragment_args_key", component) })
        }
        runCatching { context.startActivity(highlight) }
            .onFailure { SolPermissionBootstrap.launchSpecialPermission(context, "a11y") }
        onManualRefresh()
    }

    fun openOverlayOrBattery() {
        if (!overlayGranted) {
            SolPermissionBootstrap.launchSpecialPermission(context, "overlay")
        } else if (!batteryGranted) {
            SolPermissionBootstrap.launchSpecialPermission(context, "battery")
        } else {
            SolPermissionBootstrap.launchSpecialPermission(context, "overlay")
        }
        onManualRefresh()
    }

    fun triggerWireless() {
        app.wirelessAdb.refreshEnvironmentStatus()
        if (wirelessState.paired && !wirelessState.busy) {
            scope.launch { app.wirelessAdb.connectAndLaunchHelper(silent = false) }
        } else {
            onStartWirelessPairing()
        }
    }

    val copy = remember(activeLang) { ai.sol.next.i18n.SolGlobalEqualityCopy.forLanguage(activeLang) }
    var showDetails by remember { mutableStateOf(false) }
    Box(
        modifier = modifier.fillMaxSize().background(palette.bg)
            .statusBarsPadding().navigationBarsPadding().imePadding()
            .testTag("sol-orbit-onboarding"),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier.widthIn(max = 556.dp).fillMaxSize().padding(horizontal = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            OrbitOnboardingStepHeader(palette, activeStep = 2, modifier = Modifier.padding(top = 20.dp, bottom = 8.dp))
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).padding(top = 14.dp, bottom = 22.dp),
            ) {
                OrbitArrivalTitle(
                    if (updateReview) solTr("版本已更新 · 请重新设置权限", "App updated · Re-configure permissions") else copy.stepPermissions,
                    palette,
                )
                if (updateReview) {
                    Text(
                        text = if (a11yGranted) {
                            solTr(
                                "版本已更新，请顺手复查下方各项权限，确认无障碍、悬浮窗与后台副屏均正常连接，也可点击任意项重新设置。",
                                "${ai.sol.next.clientDisplayName} was updated. Review the permissions below to confirm accessibility, overlay, and background display are active, or tap any item to reconfigure.",
                            )
                        } else {
                            solTr(
                                "每次更新后，系统可能断开无障碍服务或重置后台与副屏权限。请依次检查下方权限；若无障碍开关显示已开但未连接，请先关闭再重新开启。",
                                "After an update, Android may disconnect accessibility or reset background permissions. Review each item below; if accessibility is toggled on but disconnected, turn it off and back on.",
                            )
                        },
                        color = palette.ink2,
                        style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 20.sp),
                        modifier = Modifier.padding(top = 4.dp, bottom = 12.dp).testTag("update-permission-review"),
                    )
                }
                if (currentAccount != null) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OrbitIcon(OrbitIconKind.CHECK, palette.green, 17.dp)
                        Text(
                            text = "${solTr("已登录", "Signed in")} · ${currentAccount.displayName}",
                            style = SolType.Body.copy(fontSize = 14.sp), color = palette.ink2,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onSwitchAccount) {
                            Text(solTr("切换账号", "Switch"), color = palette.blue,
                                style = SolType.BodyStrong.copy(fontSize = 14.sp))
                        }
                    }
                }
                Text(
                    text = solTr("推荐权限配置（可随时在设置中调整）", "Recommended Permissions (adjustable anytime in Settings)"),
                    style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 20.sp),
                    color = palette.ink2, modifier = Modifier.padding(top = 5.dp, bottom = 12.dp)
                )

                // Prominent 1-Tap Complete System Management Permission Card (eliminates repetitive manual toggling)
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = palette.blue.copy(alpha = if (isDark) 0.16f else 0.08f),
                    border = BorderStroke(1.dp, palette.blue.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp).testTag("orbit-onetap-sysadmin-card"),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = solTr(
                                    "⚡ 一键完成系统管理与底层全权限（${sysAdminAudit.grantedCount}/${sysAdminAudit.totalCount}）",
                                    "⚡ 1-Tap System Management Setup (${sysAdminAudit.grantedCount}/${sysAdminAudit.totalCount})",
                                ),
                                style = SolType.BodyStrong.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                                color = palette.ink,
                                modifier = Modifier.weight(1f),
                            )
                            if (oneTapCascadeActive) {
                                TextButton(onClick = { oneTapCascadeActive = false; oneTapFeedback = "" }) {
                                    Text(solTr("结束引导", "Stop"), color = palette.blue, fontSize = 12.5.sp)
                                }
                            }
                        }
                        Text(
                            text = if (bgConnected || wirelessState.paired) {
                                solTr(
                                    "检测到无线调试助手：点击下方按钮 1 秒批量授权全部运行时权限、无障碍、全盘文件(/sdcard)、修改系统设置、使用感知、勿扰管理与后台保活，免去逐个翻找设置。",
                                    "Wireless helper ready: tap once to batch-grant runtime, accessibility, all-files (/sdcard), system settings, usage access, DND, and keep-alive in 1 second.",
                                )
                            } else {
                                solTr(
                                    "涵盖全盘文件(/sdcard)、设备管理器、修改系统设置、应用使用感知、勿扰管理、无障碍与悬浮窗；点一次后每返回自动跳转下一项，大幅减少手动翻找。",
                                    "Covers all-files (/sdcard), device admin, system settings, usage access, DND, accessibility & overlay with automatic step-by-step continuation on return.",
                                )
                            },
                            style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                            color = palette.ink2,
                        )
                        if (oneTapFeedback.isNotBlank()) {
                            Text(
                                text = oneTapFeedback,
                                style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                                color = palette.blue,
                            )
                        }
                        Button(
                            onClick = ::runOneTapFullSystemSetup,
                            enabled = !oneTapBusy && !(sysAdminAudit.allGranted && step1Granted),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.blue,
                                contentColor = palette.onBlue,
                            ),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag("orbit-onetap-sysadmin-btn"),
                        ) {
                            Text(
                                text = when {
                                    oneTapBusy -> solTr("正在一键配置全部权限…", "Configuring all permissions…")
                                    sysAdminAudit.allGranted && step1Granted -> solTr("✓ 全部系统管理权限已满血就绪", "✓ All System Management Permissions Ready")
                                    bgConnected || wirelessState.paired -> solTr("⚡ 一键自动批量配置全部底层权限", "⚡ 1-Tap Batch-Configure All Permissions")
                                    else -> solTr("⚡ 一键串联引导全部系统管理权限", "⚡ 1-Tap Guided Full Permission Setup")
                                },
                                style = SolType.BodyStrong.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                            )
                        }
                    }
                }

                OrbitOnboardingStepCard(
                    palette = palette,
                    index = 1,
                    title = solTr("语音对话、通知播报与电话代接", "Voice, Notifications & AI Calls"),
                    subtitle = solTr(
                        "开启麦克风、通知与通话权限，享受实时语音交流、重要消息朗读与来电代接",
                        "Enable microphone, notifications, and call permissions for live voice, message readout, and AI calls",
                    ),
                    grantedLabel = solTr("已就绪 · 实时语音与通知服务可用", "Ready · Voice & notifications active"),
                    granted = step1Granted,
                    requiredBadge = solTr("推荐", "Recommended"),
                    actionLabel = solTr("一键授权", "Grant"),
                    allowReconfigure = updateReview,
                    reconfigureLabel = solTr("重新检查", "Recheck"),
                    onAction = ::openRuntimeOrAppPermissions,
                )

                OrbitOnboardingStepCard(
                    palette = palette,
                    index = 2,
                    title = solTr("跨应用智能代办（无障碍服务）", "Cross-App Automation (Accessibility)"),
                    subtitle = if (a11yNeedsReconnect) {
                        solTr("开关已开，服务尚未连接 · 请关闭后重新开启", "Enabled, but service is disconnected · Toggle off and back on")
                    } else if (updateReview) {
                        solTr("更新后请重新开启无障碍服务，确保跨应用操作正常连接", "Re-enable accessibility after updating so cross-app tasks stay connected")
                    } else {
                        solTr(
                            "让助手读懂屏幕内容，代你自动完成比价、查路线、点餐与日常繁琐操作",
                            "Lets ${ai.sol.next.clientDisplayName} understand screen context and automate multi-app workflows for you",
                        )
                    },
                    grantedLabel = solTr("已就绪 · 跨应用自动操作已启用", "Ready · Cross-app automation enabled"),
                    granted = a11yGranted,
                    requiredBadge = solTr("推荐", "Recommended"),
                    actionLabel = if (a11yNeedsReconnect) solTr("重新连接", "Reconnect") else solTr("去开启", "Enable"),
                    allowReconfigure = updateReview,
                    reconfigureLabel = solTr("重新设置", "Reconfigure"),
                    onAction = ::openAccessibilitySettings,
                )

                OrbitOnboardingStepCard(
                    palette = palette,
                    index = 3,
                    title = solTr("悬浮操控与后台稳定运行", "Floating Overlay & Background Keep-Alive"),
                    subtitle = step3Subtitle,
                    grantedLabel = solTr("已就绪 · 悬浮球与后台运行稳定", "Ready · Floating controls & keep-alive active"),
                    granted = step3Granted,
                    requiredBadge = solTr("可选", "Optional"),
                    actionLabel = if (!overlayGranted) solTr("开悬浮窗", "Overlay") else solTr("允许后台", "Keep-Alive"),
                    allowReconfigure = updateReview,
                    reconfigureLabel = solTr("重新检查", "Recheck"),
                    onAction = ::openOverlayOrBattery,
                )

                if (wirelessNeeded) {
                    OrbitOnboardingStepCard(
                        palette = palette,
                        index = 4,
                        title = solTr("独立后台副屏（无线调试）", "Background Virtual Display (Wireless ADB)"),
                        subtitle = if (bgConnected) {
                            solTr(
                                "独立后台副屏已连接 · 执行任务不占用主屏幕",
                                "Connected · Tasks run on an independent virtual display without occupying your screen",
                            )
                        } else {
                            solTr(
                                "开启后助手可在独立副屏后台运行应用，完全不打扰你当前聊天与追剧",
                                "Runs apps on a hidden background virtual display without interrupting your current screen",
                            )
                        },
                        grantedLabel = solTr("已连接 · 独立后台副屏已就绪", "Connected · Background virtual display ready"),
                        granted = wirelessGranted,
                        requiredBadge = solTr("推荐", "Recommended"),
                        actionLabel = if (wirelessState.paired) solTr("一键连接", "Connect") else solTr("去配对", "Pair"),
                        allowReconfigure = updateReview,
                        reconfigureLabel = solTr("重新配对", "Re-pair"),
                        onAction = ::triggerWireless,
                    )
                }

                OrbitOnboardingStepCard(
                    palette = palette,
                    index = if (wirelessNeeded) 5 else 4,
                    title = solTr(
                        "安卓系统管理全权限（${sysAdminAudit.grantedCount}/${sysAdminAudit.totalCount}）",
                        "Android System Management (${sysAdminAudit.grantedCount}/${sysAdminAudit.totalCount})",
                    ),
                    subtitle = solTr(
                        "全盘文件(/sdcard) · 设备管理器 · 修改系统设置 · 应用使用感知 · 勿扰控制 · 允许安装应用，强化 ${ai.sol.next.agentDisplayName} CLI 与虚拟屏底层能力",
                        "All-files (/sdcard), Device Admin, Write Settings, Usage Access, DND & App Install to supercharge ${ai.sol.next.agentDisplayName} CLI and Virtual Screen",
                    ),
                    grantedLabel = solTr("已满血 · 全部底层系统管理能力已解锁", "Ready · Full low-level Android system management unlocked"),
                    granted = sysAdminAudit.allGranted,
                    requiredBadge = solTr("强力", "Power"),
                    actionLabel = solTr("一键补齐", "1-Tap"),
                    allowReconfigure = updateReview,
                    reconfigureLabel = solTr("一键复查", "Recheck"),
                    onAction = ::runOneTapFullSystemSetup,
                )
                HorizontalDivider(color = palette.hairline, thickness = .8.dp)
                Row(
                    Modifier.fillMaxWidth().clickable { showDetails = !showDetails }.padding(vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = solTr("开启 ${ai.sol.next.clientDisplayName} 旗舰体验", "Unlock ${ai.sol.next.clientDisplayName}"), color = palette.blue,
                        style = SolType.BodyStrong.copy(fontSize = 14.sp), modifier = Modifier.weight(1f)
                    )
                    OrbitIcon(if (showDetails) OrbitIconKind.CHEVRON_UP else OrbitIconKind.CHEVRON_DOWN, palette.blue, 16.dp)
                }
                if (showDetails) {
                    OrbitOnboardingCapabilityCard(
                        palette = palette,
                        icon = OrbitIconKind.MIC,
                        title = solTr("自研实时语音 · 64 位高解析音频", "Real-Time Voice · 64-bit Studio Audio"),
                        subtitle = solTr(
                            "100% 纯自研 64-bit 高解析调音与超低延迟全双工实时语音交互",
                            "Low-latency full-duplex voice interaction with native 64-bit audio tuning",
                        ),
                    )
                    OrbitOnboardingCapabilityCard(
                        palette = palette,
                        icon = OrbitIconKind.FILE,
                        title = solTr("端侧沙盒工作台 · 闪应用与办公套件", "On-Device Workbench · Flash Apps & Office"),
                        subtitle = solTr(
                            "一句话生成可安装闪应用，支持原生离线地图、公式表格与正式报价合同",
                            "Generate installable mini-apps, offline maps, spreadsheets, and documents in one prompt",
                        ),
                    )
                    OrbitOnboardingCapabilityCard(
                        palette = palette,
                        icon = OrbitIconKind.GEM,
                        title = solTr("1080p 多虚拟屏并行 · 悬浮窗真屏接管", "1080p Multi-Virtual-Screen · Seamless Takeover"),
                        subtitle = solTr(
                            "最多 4 个独立后台虚拟屏并发执行，主屏随时对话与丝滑一键接管",
                            "Run up to 4 background virtual screens while chatting freely on your main screen",
                        ),
                    )
                }
            }
            HorizontalDivider(color = palette.hairline, thickness = .8.dp)
            Spacer(Modifier.height(12.dp))

            val guideStep = UpgradePermissionReview.nextGuideStep(
                runtimeGranted = step1Granted,
                accessibilityConnected = a11yGranted,
                overlayGranted = overlayGranted,
                batteryGranted = batteryGranted,
                wirelessNeeded = wirelessNeeded,
                wirelessConnected = wirelessGranted,
            )
            val primaryLabel = if (updateReview) {
                when (guideStep) {
                    UpgradePermissionReview.GuideStep.RUNTIME ->
                        solTr("第 1 步：重新授权语音、通知与通话权限", "Step 1: Grant Voice, Notifications & Calls")
                    UpgradePermissionReview.GuideStep.ACCESSIBILITY ->
                        if (a11yNeedsReconnect) {
                            solTr("第 2 步：重新连接无障碍服务（关后再开）", "Step 2: Reconnect Accessibility (Toggle Off/On)")
                        } else {
                            solTr("第 2 步：重新开启跨应用无障碍服务", "Step 2: Enable Cross-App Accessibility")
                        }
                    UpgradePermissionReview.GuideStep.OVERLAY ->
                        solTr("第 3 步：重新开启跨应用悬浮窗显示", "Step 3: Allow Floating Overlay")
                    UpgradePermissionReview.GuideStep.BATTERY ->
                        solTr("第 3 步：重新允许后台省电白名单", "Step 3: Allow Background Keep-Alive")
                    UpgradePermissionReview.GuideStep.WIRELESS ->
                        if (wirelessState.paired) {
                            solTr("第 4 步：重新连接独立后台副屏", "Step 4: Reconnect Virtual Display")
                        } else {
                            solTr("第 4 步：配对独立后台副屏", "Step 4: Pair Virtual Display")
                        }
                    UpgradePermissionReview.GuideStep.COMPLETE ->
                        solTr("权限已确认 · 进入 ${ai.sol.next.clientDisplayName}", "Permissions Ready · Enter ${ai.sol.next.clientDisplayName}")
                }
            } else {
                when {
                    allDone -> solTr("全部就绪 · 进入 ${ai.sol.next.clientDisplayName}", "All Ready · Enter ${ai.sol.next.clientDisplayName}")
                    !step1Granted -> solTr("第 1 步：一键开启语音、通知与通话权限", "Step 1: Grant Voice, Notifications & Calls")
                    !a11yGranted -> solTr("第 2 步：开启跨应用智能代办（无障碍）", "Step 2: Enable Cross-App Accessibility")
                    !overlayGranted -> solTr("第 3 步：开启跨应用悬浮窗显示", "Step 3: Allow Floating Overlay")
                    !batteryGranted -> solTr("第 3 步：允许后台稳定运行（省电白名单）", "Step 3: Allow Background Keep-Alive")
                    else -> if (wirelessState.paired) {
                        solTr("一键连接独立后台副屏", "Connect Virtual Display")
                    } else {
                        solTr("配对独立后台副屏（推荐）", "Pair Virtual Display (Recommended)")
                    }
                }
            }
            val primaryAction: () -> Unit = if (updateReview) {
                when (guideStep) {
                    UpgradePermissionReview.GuideStep.RUNTIME -> ::openRuntimeOrAppPermissions
                    UpgradePermissionReview.GuideStep.ACCESSIBILITY -> ::openAccessibilitySettings
                    UpgradePermissionReview.GuideStep.OVERLAY,
                    UpgradePermissionReview.GuideStep.BATTERY -> ::openOverlayOrBattery
                    UpgradePermissionReview.GuideStep.WIRELESS -> ::triggerWireless
                    UpgradePermissionReview.GuideStep.COMPLETE -> onEnterWorkspace
                }
            } else {
                when {
                    allDone -> ({
                        app.settings.setOnboardingWirelessSkipped(true)
                        onEnterWorkspace()
                    })
                    !step1Granted -> onRequestAllRuntimePermissions
                    !a11yGranted -> ::openAccessibilitySettings
                    !step3Granted -> ::openOverlayOrBattery
                    else -> ::triggerWireless
                }
            }

            Button(
                onClick = primaryAction,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.blue,
                    contentColor = palette.onBlue,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 54.dp)
                    .testTag("orbit-onboarding-primary"),
            ) {
                Text(
                    text = primaryLabel,
                    style = SolType.BodyStrong.copy(fontSize = 15.5.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold),
                    textAlign = TextAlign.Center,
                )
            }

            // Allow users who decline optional permissions to enter cleanly without permanent soft-lock
            when {
                updateReview -> {
                    if (!allDone) {
                        TextButton(
                            onClick = onSkipWirelessStep,
                            modifier = Modifier
                                .padding(top = 4.dp, bottom = 10.dp)
                                .testTag("update-review-later"),
                        ) {
                            Text(
                                text = solTr("稍后设置，先进入工作台 ›", "Set up later and continue ›"),
                                style = SolType.Micro.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                                color = palette.blue,
                            )
                        }
                    } else {
                        Spacer(Modifier.height(14.dp))
                    }
                }
                !mandatoryDone -> {
                    Text(
                        text = solTr(
                            "开启以上推荐权限可解锁完整语音与跨应用自动化（还差 $mandatoryRemainingCount 项）",
                            "Enable the recommended permissions above ($mandatoryRemainingCount remaining) for full voice & automation.",
                        ),
                        style = SolType.Micro.copy(fontSize = 13.sp, lineHeight = 18.sp),
                        color = palette.ink2,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 7.dp),
                    )
                    TextButton(
                        onClick = {
                            if (coreDone) {
                                app.settings.setMandatoryPermsVerified(true)
                            }
                            app.settings.setOnboardingCompletedOnce(true)
                            app.settings.setOnboardingWirelessSkipped(true)
                            onSkipWirelessStep()
                            onEnterWorkspace()
                            onManualRefresh()
                        },
                        modifier = Modifier
                            .padding(bottom = 10.dp)
                            .testTag("orbit-onboarding-skip-optional"),
                    ) {
                        Text(
                            text = solTr(
                                "暂不开启全部权限 · 稍后在设置中配置，先进入工作台 ›",
                                "Skip optional permissions for now · Enter Workspace ›",
                            ),
                            style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                            color = palette.blue,
                        )
                    }
                }
                !allDone -> {
                    TextButton(
                        onClick = {
                            app.settings.setMandatoryPermsVerified(true)
                            app.settings.setOnboardingCompletedOnce(true)
                            app.settings.setOnboardingWirelessSkipped(true)
                            onSkipWirelessStep()
                            onEnterWorkspace()
                        },
                        modifier = Modifier
                            .padding(top = 4.dp, bottom = 10.dp)
                            .testTag("orbit-onboarding-enter-after-mandatory"),
                    ) {
                        Text(
                            text = solTr(
                                "基础权限已全部就绪，稍后再配对后台副屏 · 立即进入 ›",
                                "Required permissions ready · Pair virtual display later & Enter ›",
                            ),
                            style = SolType.Micro.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                            color = palette.blue,
                        )
                    }
                }
                else -> {
                    Spacer(Modifier.height(14.dp))
                }
            }
        }
    }
}

@Composable
private fun OrbitOnboardingCapabilityCard(
    palette: OrbitPalette,
    icon: OrbitIconKind,
    title: String,
    subtitle: String,
) {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OrbitIcon(icon, palette.blue, 20.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = SolType.BodyStrong.copy(fontSize = 15.sp, lineHeight = 21.sp), color = palette.ink)
            Text(subtitle, style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 20.sp), color = palette.ink2)
        }
    }
}

@Composable
private fun OrbitOnboardingStepCard(
    palette: OrbitPalette,
    index: Int,
    title: String,
    subtitle: String,
    grantedLabel: String = "已开启",
    granted: Boolean,
    requiredBadge: String,
    actionLabel: String,
    allowReconfigure: Boolean = false,
    reconfigureLabel: String = solTr("重新设置", "Reconfigure"),
    onAction: () -> Unit,
) {
    val icon = when (index) {
        1 -> OrbitIconKind.MIC
        2 -> OrbitIconKind.LAYERS
        3 -> OrbitIconKind.POP_OUT
        else -> OrbitIconKind.VIRTUAL_PHONE
    }
    HorizontalDivider(color = palette.hairline, thickness = .8.dp)
    Row(
        Modifier.fillMaxWidth().clickable(enabled = !granted || allowReconfigure, onClick = onAction).padding(vertical = 15.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) {
            OrbitIcon(if (granted) OrbitIconKind.CHECK else icon, if (granted) palette.green else palette.blue, 21.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(title, color = palette.ink, style = SolType.BodyStrong.copy(fontSize = 16.sp, lineHeight = 23.sp))
            Text(
                if (granted) grantedLabel else subtitle,
                style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 20.sp),
                color = if (granted) palette.green else palette.ink2
            )
            if (!granted || allowReconfigure) {
                Row(
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        if (granted) solTr("已就绪 · 可点击重设", "Ready · Tap to reconfigure") else requiredBadge,
                        style = SolType.Micro.copy(fontSize = 13.sp),
                        color = palette.ink2,
                        modifier = Modifier.weight(1f),
                    )
                    Surface(
                        onClick = onAction,
                        color = if (granted) palette.surfaceHigh else palette.blueContainer,
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Row(
                            Modifier.padding(horizontal = 13.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            Text(
                                if (granted) reconfigureLabel else actionLabel,
                                color = if (granted) palette.blue else palette.onBlueContainer,
                                style = SolType.BodyStrong.copy(fontSize = 14.sp),
                            )
                            OrbitIcon(
                                OrbitIconKind.CHEVRON_RIGHT,
                                if (granted) palette.blue else palette.onBlueContainer,
                                13.dp,
                            )
                        }
                    }
                }
            }
        }
    }
}
