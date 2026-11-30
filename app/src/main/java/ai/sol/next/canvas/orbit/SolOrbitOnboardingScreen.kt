/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.auth.SolAccountAuthManager
import ai.sol.next.canvas.v8.SolOrbitLogoMark
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.os.SolPermissionBootstrap
import ai.sol.next.ui.theme.SolShapes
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope

/**
 * Native Material 3 Mandatory Permission Setup Screen (Stage 2 of 2: Login -> Permissions -> Workspace).
 * Users MUST grant all 3 mandatory permission groups (Voice/Notif/Calls, Accessibility, Overlay & Battery Keep-Alive)
 * before entering the workspace. Zero skip bypass while any mandatory permission is missing.
 */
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
    modifier: Modifier = Modifier,
) {
    val palette = rememberOrbitPalette(isDark)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val wirelessState by app.wirelessAdb.state.collectAsState()

    LaunchedEffect(Unit) {
        if (!isHarmonySystem) {
            app.wirelessAdb.refreshEnvironmentStatus()
        }
    }

    val micGranted = permAudit.allRuntimeGranted
    val step1Granted = micGranted && notifGranted && callPermsGranted
    val a11yGranted = permAudit.specialItems.firstOrNull { it.id == "a11y" }?.granted == true
    val overlayGranted = permAudit.specialItems.firstOrNull { it.id == "overlay" }?.granted == true
    val batteryGranted = permAudit.specialItems.firstOrNull { it.id == "battery" }?.granted == true
    val step3Granted = overlayGranted && batteryGranted
    val wirelessNeeded = !isHarmonySystem
    val wirelessGranted = !wirelessNeeded || bgConnected
    val mandatoryDone = step1Granted && a11yGranted && step3Granted
    val mandatoryRemainingCount = (if (step1Granted) 0 else 1) +
        (if (a11yGranted) 0 else 1) +
        (if (step3Granted) 0 else 1)
    val allDone = mandatoryDone && wirelessGranted

    // Once mandatory permissions AND wireless helper are both satisfied during onboarding,
    // record onboarding Step 4 completion so subsequent cold starts (before ADB socket reconnects)
    // or outdoor 5G sessions NEVER re-trap the user in onboarding!
    LaunchedEffect(mandatoryDone, bgConnected) {
        if (mandatoryDone && bgConnected && !app.settings.onboardingWirelessSkipped.value) {
            app.settings.setOnboardingWirelessSkipped(true)
        }
    }

    val step3Subtitle = when {
        step3Granted -> "已就绪 · 悬浮操控与后台运行稳定"
        !overlayGranted && !batteryGranted -> "让任务切到后台时依然稳定不中断，并支持跨应用悬浮球随时操控"
        !overlayGranted -> "还差「悬浮窗显示」，开启后可在任意应用上方随时查看或暂停任务"
        else -> "还差「后台省电白名单」，开启后切屏聊天时后台代办不会被系统挂起"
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
        } else {
            SolPermissionBootstrap.launchSpecialPermission(context, "battery")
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

    val hairlineColor = palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(palette.bg)
            .testTag("sol-orbit-onboarding"),
    ) {
        // Subtle studio bottom atmospheric wash
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(280.dp)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        0.0f to Color.Transparent,
                        0.55f to palette.chatBottomGlow.copy(alpha = if (palette.isDark) 0.24f else 0.30f),
                        1.0f to palette.chatBottomGlow.copy(alpha = if (palette.isDark) 0.48f else 0.62f),
                    ),
                ),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(top = 18.dp, bottom = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OrbitOnboardingStepHeader(palette = palette, activeStep = 2)

                if (currentAccount != null) {
                    Surface(
                        shape = SolShapes.Pill,
                        color = if (palette.isDark) palette.surfaceHigh else Color.White,
                        border = BorderStroke(0.5.dp, hairlineColor),
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OrbitIcon(OrbitIconKind.CHECK, palette.green, 13.dp)
                            Text(
                                text = "已登录：${currentAccount.displayName}",
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                color = palette.ink,
                            )
                            Surface(
                                onClick = onSwitchAccount,
                                shape = SolShapes.Pill,
                                color = palette.blueContainer.copy(alpha = 0.85f),
                            ) {
                                Text(
                                    text = "切换账号",
                                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                    color = palette.onBlueContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }
                    }
                }

                // Centered iconic 96dp 3D Research Spirit Fox Logo over soft ambient radial glow
                Box(
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .size(144.dp)
                        .background(
                            brush = Brush.radialGradient(
                                0.0f to palette.blue.copy(alpha = if (palette.isDark) 0.28f else 0.18f),
                                0.56f to palette.blue.copy(alpha = if (palette.isDark) 0.10f else 0.06f),
                                1.0f to Color.Transparent,
                            ),
                            shape = CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    SolOrbitLogoMark(size = 96.dp)
                }

                Text(
                    text = "开启 Sol Next 旗舰体验",
                    style = SolType.Title.copy(
                        fontSize = 26.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.5).sp,
                        lineHeight = 34.sp,
                    ),
                    color = palette.ink,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = "全栈自研旗舰引擎与原生 AI 智能代办，开启核心权限即可步入你的专属工作台",
                    style = SolType.Body.copy(fontSize = 13.5.sp, lineHeight = 20.sp),
                    color = palette.ink2,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )

                Spacer(Modifier.height(4.dp))

                // Calm 3-point flagship capability highlights (16dp padding & 0.5dp hairline borders)
                OrbitOnboardingCapabilityCard(
                    palette = palette,
                    icon = OrbitIconKind.MIC,
                    title = "超感 SenseVoice 实时语音 · Hi-Res 音频引擎",
                    subtitle = "100% 自研 64-bit DSP 高解析调音与超低延迟全双工实时语音交互",
                )
                OrbitOnboardingCapabilityCard(
                    palette = palette,
                    icon = OrbitIconKind.FILE,
                    title = "原生 Canvas 离线地图 · DAG 智能办公套件",
                    subtitle = "纯原生矢量离线地图导航与互通 WPS 的公式表格、演示文档一体流",
                )
                OrbitOnboardingCapabilityCard(
                    palette = palette,
                    icon = OrbitIconKind.GEM,
                    title = "3D 灵动伴生伙伴 · 后台独立虚拟屏代办",
                    subtitle = "有生命力的 3D 陪伴互动与零打扰跨应用自动执行，主屏随时对话",
                )

                Spacer(Modifier.height(4.dp))

                Text(
                    text = "必选权限配置",
                    style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink3,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                )

                OrbitOnboardingStepCard(
                    palette = palette,
                    index = 1,
                    title = "语音对话、通知播报与电话代接",
                    subtitle = "开启麦克风、通知与通话权限，享受实时语音交流、重要消息朗读与来电代接",
                    grantedLabel = "已就绪 · 实时语音与通知服务可用",
                    granted = step1Granted,
                    requiredBadge = "必选",
                    actionLabel = "一键授权",
                    onAction = onRequestAllRuntimePermissions,
                )

                OrbitOnboardingStepCard(
                    palette = palette,
                    index = 2,
                    title = "跨应用智能代办（无障碍服务）",
                    subtitle = "让助手读懂屏幕内容，代你自动完成比价、查路线、点餐与日常繁琐操作",
                    grantedLabel = "已就绪 · 跨应用自动操作已启用",
                    granted = a11yGranted,
                    requiredBadge = "必选",
                    actionLabel = "去开启",
                    onAction = ::openAccessibilitySettings,
                )

                OrbitOnboardingStepCard(
                    palette = palette,
                    index = 3,
                    title = "悬浮操控与后台稳定运行",
                    subtitle = step3Subtitle,
                    grantedLabel = "已就绪 · 悬浮球与后台运行稳定",
                    granted = step3Granted,
                    requiredBadge = "必选",
                    actionLabel = if (!overlayGranted) "开悬浮窗" else "允许后台",
                    onAction = ::openOverlayOrBattery,
                )

                if (wirelessNeeded) {
                    OrbitOnboardingStepCard(
                        palette = palette,
                        index = 4,
                        title = "独立后台副屏（无线调试）",
                        subtitle = if (bgConnected) "独立后台副屏已连接 · 执行任务不占用主屏幕" else "开启后助手可在独立副屏后台运行应用，完全不打扰你当前聊天与追剧",
                        grantedLabel = "已连接 · 独立后台副屏已就绪",
                        granted = wirelessGranted,
                        requiredBadge = "推荐",
                        actionLabel = if (wirelessState.paired) "一键连接" else "去配对",
                        onAction = ::triggerWireless,
                    )
                }
            }

            // Generous 54dp Primary CTA Pill — strictly guides through every missing mandatory permission
            val primaryLabel = when {
                allDone -> "全部就绪 · 进入 Sol Next"
                !step1Granted -> "第 1 步：一键开启语音、通知与通话权限"
                !a11yGranted -> "第 2 步：开启跨应用智能代办（无障碍）"
                !overlayGranted -> "第 3 步：开启跨应用悬浮窗显示"
                !batteryGranted -> "第 3 步：允许后台稳定运行（省电白名单）"
                else -> if (wirelessState.paired) "一键连接独立后台副屏" else "配对独立后台副屏（推荐）"
            }
            val primaryAction: () -> Unit = when {
                allDone -> ({
                    app.settings.setOnboardingWirelessSkipped(true)
                    onEnterWorkspace()
                })
                !step1Granted -> onRequestAllRuntimePermissions
                !a11yGranted -> ::openAccessibilitySettings
                !step3Granted -> ::openOverlayOrBattery
                else -> ::triggerWireless
            }

            Button(
                onClick = primaryAction,
                shape = SolShapes.Pill,
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.blue,
                    contentColor = palette.onBlue,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .testTag("orbit-onboarding-primary"),
            ) {
                Text(
                    text = primaryLabel,
                    style = SolType.BodyStrong.copy(fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold),
                )
            }

            // ZERO bypass while any mandatory permission (Step 1, 2, or 3) is still missing!
            when {
                !mandatoryDone -> {
                    Text(
                        text = "请先开启以上 3 项必选权限（还差 $mandatoryRemainingCount 项），完成后即可开始使用",
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = palette.ink3,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 10.dp, bottom = 14.dp),
                    )
                }
                !allDone -> {
                    TextButton(
                        onClick = onSkipWirelessStep,
                        modifier = Modifier
                            .padding(top = 4.dp, bottom = 10.dp)
                            .testTag("orbit-onboarding-enter-after-mandatory"),
                    ) {
                        Text(
                            text = "基础权限已全部就绪，稍后再配对后台副屏 · 立即进入 ›",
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
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = if (palette.isDark) palette.surface else Color.White,
        border = BorderStroke(0.5.dp, palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(palette.blueContainer.copy(alpha = 0.80f)),
                contentAlignment = Alignment.Center,
            ) {
                OrbitIcon(icon, palette.onBlueContainer, 18.dp)
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = title,
                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold),
                    color = palette.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                    color = palette.ink3,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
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
    onAction: () -> Unit,
) {
    val hairlineColor = palette.ink.copy(alpha = if (palette.isDark) 0.11f else 0.08f)
    Surface(
        onClick = { if (!granted) onAction() },
        shape = RoundedCornerShape(20.dp),
        color = if (palette.isDark) palette.surface else Color.White,
        border = BorderStroke(
            width = 0.5.dp,
            color = if (granted) palette.green.copy(alpha = 0.34f) else hairlineColor,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(if (granted) palette.greenSoft else palette.blueContainer.copy(alpha = 0.85f)),
                contentAlignment = Alignment.Center,
            ) {
                if (granted) {
                    OrbitIcon(OrbitIconKind.CHECK, palette.green, 17.dp)
                } else {
                    Text(
                        text = "$index",
                        style = SolType.BodyStrong.copy(fontSize = 14.sp),
                        color = palette.onBlueContainer,
                    )
                }
            }

            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = title,
                        style = SolType.BodyStrong.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (!granted) {
                        val isMandatory = requiredBadge == "必选"
                        Text(
                            text = requiredBadge,
                            style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
                            color = if (isMandatory) palette.red else palette.ink3,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .clip(SolShapes.Pill)
                                .background(
                                    if (isMandatory) palette.redSoft
                                    else palette.ink.copy(alpha = if (palette.isDark) 0.08f else 0.05f),
                                )
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                }
                Text(
                    text = if (granted) grantedLabel else subtitle,
                    style = SolType.Micro.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                    color = if (granted) palette.green else palette.ink2,
                )
            }

            if (!granted) {
                Surface(
                    onClick = onAction,
                    shape = SolShapes.Pill,
                    color = palette.blueContainer.copy(alpha = 0.85f),
                ) {
                    Text(
                        text = actionLabel,
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = palette.onBlueContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}
