/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Flagship CarPlay Ultra / Tesla HUD Cockpit & Multi-Protocol Projection)
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.auto

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.orbit.OrbitPalette
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.map.SolOpenMapEngine
import ai.sol.next.os.SolAudioDeviceDetector
import ai.sol.next.ui.graphics.SolLiquidAuraBackdrop
import ai.sol.next.ui.graphics.SolSpecularGlassCard
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolTheme
import ai.sol.next.ui.theme.SolType
import ai.sol.next.voice.SolLiveVoiceEngine
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Flagship Automotive-Grade Car Driving Cockpit & Multi-Protocol Projection Hub (`SolCarDrivingModeSheet`).
 *
 * Engineered with Apple CarPlay Ultra / Tesla HUD spatial discipline:
 *  - High-contrast glare-free surfaces, large peripheral-glance typography, and >= 56dp driving touch targets.
 *  - Clean segmented mode header (`驾驶仪表` / `多协议投屏`).
 *  - Tab 0 (`驾驶仪表`): GPU `SolLiquidAuraBackdrop` voice cockpit hero with 84dp circular push-to-talk
 *    trigger, spacious 2×2 high-contrast driving tiles (`语音导航` / `Hi-Res 音乐` / `安全播报` / `快捷通话`),
 *    active turn-by-turn navigation bar, tactile media transport bar, and calm telemetry status strip.
 *  - Tab 1 (`多协议投屏`): Spacious flagship cards for Wireless All-Vehicle Projection (Port 18990 +
 *    `SolQrEngine` vector QR + PIN), Wired Dual Type-C DP/HDMI External Display Projection, Android Auto,
 *    plus a calm expandable drawer for Miracast / HiCar / CarWith / CarLife+ / ICCOA Carlink.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun SolCarDrivingModeSheet(
    app: SolNextApp,
    isDark: Boolean,
    onDismiss: () -> Unit,
    onOpenVoiceLive: () -> Unit = {},
    onOpenOpenMap: () -> Unit = {},
    onOpenOpenMedia: () -> Unit = {},
    onOpenDialer: () -> Unit = {},
) {
    val context = LocalContext.current
    val palette = rememberOrbitPalette(isDark)

    val voiceState by app.liveVoice.state.collectAsState()
    val mediaState by app.openMedia.state.collectAsState()
    val mapState by app.openMap.state.collectAsState()
    val callState by app.calls.state.collectAsState()
    val notifReadoutEnabled by app.settings.notificationVoiceReadout.collectAsState()
    val speakerSpeaking by app.voiceSpeaker.speaking.collectAsState()
    val liveTurn by app.session.liveTurn.collectAsState()
    val perception by app.personalPerception.livePerception.collectAsState()
    val externalDisplayState by SolCarExternalDisplayProjector.state.collectAsState()
    val webCockpitState by SolCarWebCockpitServer.state.collectAsState()
    val carReplyCache by SolCarReplyCache.latest.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }
    var probeVersion by remember { mutableIntStateOf(0) }
    var statusTip by remember { mutableStateOf<String?>(null) }

    // Register DisplayListener + ON_RESUME refresh so returning from Notification Listener / Cast settings updates UI live.
    DisposableEffect(context) {
        val unregister = SolCarExternalDisplayProjector.registerObserver(context)
        SolCarWebCockpitServer.refreshEndpoints()
        var cur: Context? = context
        var lifecycleOwner: LifecycleOwner? = null
        while (cur != null) {
            if (cur is LifecycleOwner) {
                lifecycleOwner = cur
                break
            }
            cur = (cur as? ContextWrapper)?.baseContext
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                probeVersion++
                SolCarExternalDisplayProjector.refreshDisplays(context)
                SolCarWebCockpitServer.refreshEndpoints()
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        onDispose {
            lifecycleOwner?.lifecycle?.removeObserver(observer)
            unregister()
        }
    }

    val hasNotifListenerPermission = remember(probeVersion, notifReadoutEnabled, context) {
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    }

    val inCarUiMode = remember(probeVersion, context) { SolCarProtocolMatrix.isInCarUiMode(context) }
    val audioRoute = remember(probeVersion, context) { SolAudioDeviceDetector.detectOutputRoute(context) }
    val audioRouteLabel = remember(probeVersion, context) { SolAudioDeviceDetector.outputRouteLabel(context) }
    val hasMicPermission = remember(probeVersion, voiceState.active) { app.liveVoice.hasRecordAudioPermission() }
    val protocols = remember(probeVersion, externalDisplayState, webCockpitState, context) {
        SolCarProtocolMatrix.probeAll(context, externalDisplayState, webCockpitState)
    }

    // Automotive anti-glare surfaces: deep OLED cockpit obsidian in dark, crisp high-contrast pearl in light
    val cockpitBg = if (isDark) Color(0xFF090C11) else palette.sheetBg
    val cardBg = if (isDark) Color(0xFF131923) else palette.surface
    val cardBorder = if (isDark) Color(0xFF263143) else palette.border

    val liveConnectionTag = when {
        inCarUiMode -> "Android Auto"
        externalDisplayState.projecting -> "副屏直投中"
        webCockpitState.running -> "投屏 :${webCockpitState.port}"
        else -> null
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = cockpitBg,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Top Minimal Automotive Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("驾驶模式"),
                        style = SolType.LargeTitle.copy(
                            fontSize = 23.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = (-0.3).sp,
                        ),
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (liveConnectionTag != null) {
                        CarLiveStatusBadge(
                            label = liveConnectionTag,
                            active = true,
                            palette = palette,
                        )
                    }
                }
                Surface(
                    onClick = onDismiss,
                    shape = CircleShape,
                    color = if (isDark) Color(0xFF1B2330) else palette.surfaceHigh,
                    border = BorderStroke(0.75.dp, cardBorder),
                    modifier = Modifier.size(44.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        CarVectorIcon(CarIconKind.CLOSE, tint = palette.ink2, size = 18.dp)
                    }
                }
            }

            // Segmented Mode Header (56dp automotive touch target)
            CarSegmentedHeader(
                selectedIndex = selectedTab,
                labels = listOf("驾驶仪表", "多协议投屏"),
                isDark = isDark,
                palette = palette,
                cardBg = cardBg,
                cardBorder = cardBorder,
                onSelect = { idx ->
                    selectedTab = idx
                    if (idx == 1) {
                        SolCarExternalDisplayProjector.refreshDisplays(context)
                        SolCarWebCockpitServer.refreshEndpoints()
                        probeVersion++
                    }
                },
            )

            if (selectedTab == 0) {
                DrivingDashboardTab(
                    context = context,
                    app = app,
                    isDark = isDark,
                    palette = palette,
                    cardBg = cardBg,
                    cardBorder = cardBorder,
                    voiceState = voiceState,
                    mediaState = mediaState,
                    mapState = mapState,
                    callState = callState,
                    notifReadoutEnabled = notifReadoutEnabled,
                    hasNotifListenerPermission = hasNotifListenerPermission,
                    speakerSpeaking = speakerSpeaking,
                    liveTurn = liveTurn,
                    carReplyCache = carReplyCache,
                    perception = perception,
                    inCarUiMode = inCarUiMode,
                    externalDisplayState = externalDisplayState,
                    webCockpitState = webCockpitState,
                    audioRouteLabel = audioRouteLabel,
                    onStatusTip = { statusTip = it },
                    onRefreshPermissionState = { probeVersion++ },
                    onSwitchToProjectionTab = {
                        selectedTab = 1
                        SolCarExternalDisplayProjector.refreshDisplays(context)
                        SolCarWebCockpitServer.refreshEndpoints()
                        probeVersion++
                    },
                    onDismiss = onDismiss,
                    onOpenVoiceLive = onOpenVoiceLive,
                    onOpenOpenMap = onOpenOpenMap,
                    onOpenOpenMedia = onOpenOpenMedia,
                    onOpenDialer = onOpenDialer,
                )
            } else {
                MultiProtocolProjectionTab(
                    context = context,
                    app = app,
                    isDark = isDark,
                    palette = palette,
                    cardBg = cardBg,
                    cardBorder = cardBorder,
                    inCarUiMode = inCarUiMode,
                    audioRoute = audioRoute,
                    audioRouteLabel = audioRouteLabel,
                    hasMicPermission = hasMicPermission,
                    externalDisplayState = externalDisplayState,
                    webCockpitState = webCockpitState,
                    protocols = protocols,
                    onRefreshAll = {
                        SolCarExternalDisplayProjector.refreshDisplays(context)
                        SolCarWebCockpitServer.refreshEndpoints()
                        probeVersion++
                        statusTip = "已刷新双 Type-C 副屏、网络通道与车联状态"
                    },
                    onStatusTip = { statusTip = it },
                )
            }

            if (!statusTip.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = palette.greenSoft,
                    border = BorderStroke(0.8.dp, palette.green.copy(alpha = 0.42f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(palette.green),
                        )
                        Text(
                            text = statusTip!!,
                            style = SolType.Body.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                            color = palette.ink,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
        }
    }
}

// =================================================================================================
// Tab 1: 驾驶仪表 — CarPlay Ultra / Tesla Voice Cockpit Hero + 2x2 Quick Tiles + Calm Telemetry
// =================================================================================================

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DrivingDashboardTab(
    context: Context,
    app: SolNextApp,
    isDark: Boolean,
    palette: OrbitPalette,
    cardBg: Color,
    cardBorder: Color,
    voiceState: SolLiveVoiceEngine.VoiceState,
    mediaState: ai.sol.next.media.OpenMediaState,
    mapState: ai.sol.next.map.OpenMapState,
    callState: ai.sol.next.calls.SolCallRuntimeState,
    notifReadoutEnabled: Boolean,
    hasNotifListenerPermission: Boolean,
    speakerSpeaking: Boolean,
    liveTurn: ai.sol.next.session.SolSessionHub.LiveTurn?,
    carReplyCache: CarReplySnapshot,
    perception: ai.sol.next.personal.SolPerceptionSnapshot,
    inCarUiMode: Boolean,
    externalDisplayState: ExternalDisplayState,
    webCockpitState: WebCockpitState,
    audioRouteLabel: String,
    onStatusTip: (String) -> Unit,
    onRefreshPermissionState: () -> Unit,
    onSwitchToProjectionTab: () -> Unit,
    onDismiss: () -> Unit,
    onOpenVoiceLive: () -> Unit,
    onOpenOpenMap: () -> Unit,
    onOpenOpenMedia: () -> Unit,
    onOpenDialer: () -> Unit,
) {
    val reduceMotion = SolTheme.reduceMotion
    val voicePrimaryColor = when {
        voiceState.active && voiceState.phase == SolLiveVoiceEngine.VoicePhase.LISTENING -> palette.green
        voiceState.active && voiceState.phase == SolLiveVoiceEngine.VoicePhase.SPEAKING -> palette.blue
        voiceState.active -> palette.amber
        else -> palette.blue
    }
    val voiceSecondaryColor = when {
        voiceState.active && voiceState.phase == SolLiveVoiceEngine.VoicePhase.LISTENING -> Color(0xFF0EA5E9)
        voiceState.active && voiceState.phase == SolLiveVoiceEngine.VoicePhase.SPEAKING -> Color(0xFF7C6CF6)
        voiceState.active -> palette.blue
        else -> Color(0xFF5B6CF9)
    }
    val auraEnergy = when {
        voiceState.active && voiceState.phase == SolLiveVoiceEngine.VoicePhase.LISTENING -> 0.90f
        voiceState.active && voiceState.phase == SolLiveVoiceEngine.VoicePhase.SPEAKING -> 0.82f
        voiceState.active -> 0.72f
        else -> 0.34f
    }

    val pulseAlpha = if (voiceState.active && !reduceMotion) {
        val inf = rememberInfiniteTransition(label = "car_voice_pulse")
        inf.animateFloat(
            initialValue = 0.22f,
            targetValue = 0.62f,
            animationSpec = infiniteRepeatable(tween(1150, easing = LinearEasing), RepeatMode.Reverse),
            label = "car_voice_halo",
        ).value
    } else if (voiceState.active) {
        0.42f
    } else {
        0.16f
    }

    val latestUserSpeech = remember(voiceState, carReplyCache) {
        SolCarReplyCache.resolveUserText(voiceState)
    }
    val latestAiReply = remember(voiceState, liveTurn, carReplyCache) {
        SolCarReplyCache.resolveReply(voiceState, liveTurn?.streamedReply)
    }

    val heroTitle = when {
        voiceState.active && voiceState.phase == SolLiveVoiceEngine.VoicePhase.LISTENING -> "正在聆听"
        voiceState.active && voiceState.phase == SolLiveVoiceEngine.VoicePhase.SPEAKING -> "Sol 正在播报"
        voiceState.active && voiceState.phase == SolLiveVoiceEngine.VoicePhase.EXECUTING -> "正在执行指令"
        voiceState.active -> "实时语音已连接"
        else -> "轻点唤醒语音"
    }
    val heroSubtitle = when {
        voiceState.active && voiceState.phase == SolLiveVoiceEngine.VoicePhase.LISTENING -> "直接说出导航、切歌或播报指令"
        voiceState.active && voiceState.phase == SolLiveVoiceEngine.VoicePhase.SPEAKING -> "轻点圆钮随时打断"
        voiceState.active -> "${voiceState.engineTag} · 长按进全屏通话"
        else -> "免提连续对话 · 长按进全屏通话"
    }

    // 1. Live Voice Cockpit Hero (GPU SolLiquidAuraBackdrop + Giant 84dp Push-to-Talk Orb)
    val heroShape = RoundedCornerShape(28.dp)
    val heroBorderBrush = remember(voicePrimaryColor, cardBorder, voiceState.active, isDark) {
        Brush.verticalGradient(
            listOf(
                if (voiceState.active) voicePrimaryColor.copy(alpha = 0.75f) else Color.White.copy(alpha = if (isDark) 0.24f else 0.85f),
                cardBorder.copy(alpha = 0.55f),
            ),
        )
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(heroShape)
            .border(BorderStroke(if (voiceState.active) 1.5.dp else 1.dp, heroBorderBrush), heroShape),
    ) {
        SolLiquidAuraBackdrop(
            primary = voicePrimaryColor,
            secondary = voiceSecondaryColor,
            surface = cardBg,
            energy = auraEnergy,
            modifier = Modifier.matchParentSize(),
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // Giant 84dp Circular Push-to-Talk / Live-Listening Trigger
                Box(
                    modifier = Modifier
                        .size(84.dp)
                        .clip(CircleShape)
                        .background(voicePrimaryColor.copy(alpha = pulseAlpha))
                        .padding(7.dp)
                        .clip(CircleShape)
                        .background(voicePrimaryColor)
                        .border(1.5.dp, Color.White.copy(alpha = 0.35f), CircleShape)
                        .combinedClickable(
                            onClick = {
                                if (!app.liveVoice.hasRecordAudioPermission()) {
                                    onStatusTip("请先授予麦克风权限后再启动车载语音")
                                    onDismiss()
                                    onOpenVoiceLive()
                                } else if (voiceState.active) {
                                    app.liveVoice.toggleOrbVoice()
                                } else {
                                    app.voiceSpeaker.stop()
                                    app.openMedia.pauseAudioIfPlaying()
                                    app.liveVoice.start(continuous = true)
                                    onStatusTip("已开启免提连续语音 · 直接说出指令")
                                }
                            },
                            onLongClick = {
                                onDismiss()
                                onOpenVoiceLive()
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    CarVectorIcon(
                        kind = if (voiceState.active) CarIconKind.WAVEFORM else CarIconKind.MIC,
                        tint = Color.White,
                        size = 34.dp,
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = heroTitle,
                        style = SolType.LargeTitle.copy(
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                            lineHeight = 28.sp,
                        ),
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = heroSubtitle,
                        style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 20.sp),
                        color = palette.ink2,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                // Giant 56dp Secondary Full-Screen / Stop Pill
                Surface(
                    onClick = {
                        if (voiceState.active) {
                            app.liveVoice.stop()
                            app.voiceSpeaker.stop()
                            onStatusTip("已结束免提语音")
                        } else {
                            onDismiss()
                            onOpenVoiceLive()
                        }
                    },
                    shape = RoundedCornerShape(18.dp),
                    color = if (voiceState.active) {
                        palette.red.copy(alpha = if (isDark) 0.26f else 0.14f)
                    } else {
                        if (isDark) Color.White.copy(alpha = 0.10f) else palette.surfaceHigh
                    },
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (voiceState.active) palette.red.copy(alpha = 0.55f) else cardBorder,
                    ),
                    modifier = Modifier.heightIn(min = 56.dp),
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (voiceState.active) "停止" else "全屏",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (voiceState.active) palette.red else palette.ink,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }

            // Large-Font Live Transcript / AI Readout inside Hero Stage
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = if (isDark) Color(0x880B0F17) else palette.surface.copy(alpha = 0.84f),
                border = BorderStroke(0.75.dp, cardBorder.copy(alpha = 0.65f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (latestUserSpeech.isNotBlank()) {
                        Text(
                            text = "“$latestUserSpeech”",
                            style = SolType.Caption.copy(fontSize = 14.sp),
                            color = palette.ink3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = latestAiReply.ifBlank {
                            "可直接说“导航去公司”、“放点轻音乐”或“播报今日安排”"
                        },
                        style = SolType.BodyStrong.copy(
                            fontSize = 17.sp,
                            lineHeight = 25.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = palette.ink,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // 56dp Driving Voice Quick Prompts + Readout Toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CarActionPillButton(
                    label = "今日简报",
                    accent = palette.blue,
                    isDark = isDark,
                    cardBorder = cardBorder,
                    ink = palette.ink,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        app.openMedia.pauseAudioIfPlaying()
                        if (voiceState.active) app.liveVoice.stop()
                        onStatusTip("正在播报今日简报…")
                        SolCarReplyCache.update(query = "今日简报", reply = "正在生成并播报今日简报…")
                        app.session.converse(
                            text = "简短播报当前时间、今日安排与一条实用建议（60字内，适合开车听）",
                            speakReply = true,
                            voiceMode = true,
                            onToken = { partial ->
                                if (partial.isNotBlank()) SolCarReplyCache.update(query = "今日简报", reply = partial)
                            },
                            onFinished = { reply, err ->
                                val finalMsg = reply.ifBlank { err?.let { "简报生成失败：$it" } ?: "今日简报已完成" }
                                SolCarReplyCache.update(query = "今日简报", reply = finalMsg)
                            },
                        )
                    },
                )
                CarActionPillButton(
                    label = "播报通知",
                    accent = palette.green,
                    isDark = isDark,
                    cardBorder = cardBorder,
                    ink = palette.ink,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val granted = NotificationManagerCompat.getEnabledListenerPackages(context)
                            .contains(context.packageName)
                        val notices = perception.recentNotifications
                        if (!granted && notices.isEmpty()) {
                            onStatusTip("请先在系统「通知使用权」中授权 Sol Next 才能读取未读通知")
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        } else if (notices.isEmpty()) {
                            val msg = "当前暂无新的未读通知，请安心驾驶。"
                            SolCarReplyCache.update(query = "播报通知", reply = msg)
                            app.voiceSpeaker.speak(msg, force = true)
                            onStatusTip("当前暂无新的未读通知")
                        } else {
                            app.openMedia.pauseAudioIfPlaying()
                            if (voiceState.active) app.liveVoice.stop()
                            onStatusTip("正在语音总结最新通知…")
                            SolCarReplyCache.update(query = "播报通知", reply = "正在语音总结最新通知…")
                            app.session.converse(
                                text = "请用60字内自然口语总结以下通知并隐藏验证码：${notices.take(5).joinToString("；")}",
                                speakReply = true,
                                voiceMode = true,
                                onToken = { partial ->
                                    if (partial.isNotBlank()) SolCarReplyCache.update(query = "播报通知", reply = partial)
                                },
                                onFinished = { reply, err ->
                                    val finalMsg = reply.ifBlank { err?.let { "通知总结失败：$it" } ?: "通知已播报完成" }
                                    SolCarReplyCache.update(query = "播报通知", reply = finalMsg)
                                },
                            )
                        }
                    },
                )
                Surface(
                    onClick = {
                        if (speakerSpeaking) {
                            app.voiceSpeaker.stop()
                        } else {
                            val toSpeak = latestAiReply.ifBlank {
                                "车载语音助手已就绪，你可以让我播报今日简报、放音乐或规划路线。"
                            }
                            app.voiceSpeaker.speak(toSpeak, force = true)
                        }
                    },
                    shape = RoundedCornerShape(16.dp),
                    color = if (speakerSpeaking) palette.redSoft else if (isDark) Color(0x99161E2B) else palette.surface,
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (speakerSpeaking) palette.red.copy(alpha = 0.55f) else cardBorder,
                    ),
                    modifier = Modifier.size(56.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        CarVectorIcon(
                            kind = if (speakerSpeaking) CarIconKind.STOP else CarIconKind.SPEAKER,
                            tint = if (speakerSpeaking) palette.red else palette.blue,
                            size = 22.dp,
                        )
                    }
                }
            }
        }
    }

    // 2. Clean 2x2 High-Contrast Quick-Action Driving Tiles (>= 120dp tall)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CarQuickActionTile(
            icon = CarIconKind.NAV,
            title = "语音导航",
            subtitle = mapState.activeRoute?.let { route ->
                "${route.destination.name} · ${SolOpenMapEngine.formatDistanceZh(route.distanceMeters)}"
            } ?: "开源路线指引",
            accent = palette.green,
            highlighted = mapState.activeRoute != null,
            cardBg = cardBg,
            cardBorder = cardBorder,
            palette = palette,
            modifier = Modifier.weight(1f),
            onClick = {
                onDismiss()
                onOpenOpenMap()
            },
        )
        CarQuickActionTile(
            icon = CarIconKind.MUSIC,
            title = "Hi-Res 音乐",
            subtitle = mediaState.currentAudio?.title
                ?: "曲库 ${mediaState.audioLibrary.size} 首",
            accent = palette.blue,
            highlighted = mediaState.isAudioPlaying,
            cardBg = cardBg,
            cardBorder = cardBorder,
            palette = palette,
            modifier = Modifier.weight(1f),
            onClick = {
                onDismiss()
                onOpenOpenMedia()
            },
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val effectiveNotifActive = notifReadoutEnabled && hasNotifListenerPermission
        CarQuickActionTile(
            icon = CarIconKind.SHIELD_VOICE,
            title = "安全播报",
            subtitle = when {
                effectiveNotifActive -> "已开启 · 自动遮码"
                notifReadoutEnabled && !hasNotifListenerPermission -> "需通知使用权 · 轻点去开启"
                else -> "已关闭 · 轻点开启"
            },
            accent = if (effectiveNotifActive) palette.green else palette.amber,
            highlighted = effectiveNotifActive,
            cardBg = cardBg,
            cardBorder = cardBorder,
            palette = palette,
            modifier = Modifier.weight(1f),
            onClick = {
                val grantedNow = NotificationManagerCompat.getEnabledListenerPackages(context)
                    .contains(context.packageName)
                onRefreshPermissionState()
                if (!effectiveNotifActive) {
                    if (!grantedNow) {
                        onStatusTip("请先在系统「通知使用权」中授予 Sol Next 权限，授权后即可自动安全播报")
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    } else {
                        app.settings.setNotificationVoiceReadout(true)
                        onStatusTip("已开启安全语音播报（验证码自动遮蔽）")
                        app.voiceSpeaker.speak("已开启安全通知语音播报，验证码将自动隐藏。", force = true)
                    }
                } else {
                    app.settings.setNotificationVoiceReadout(false)
                    app.notificationReader.stop()
                    onStatusTip("已关闭安全语音播报")
                }
            },
        )
        CarQuickActionTile(
            icon = CarIconKind.PHONE,
            title = "快捷通话",
            subtitle = callState.activeContactName
                ?: callState.activeNumber
                ?: "免提拨号 · AI 通话",
            accent = palette.amber,
            highlighted = callState.activeNumber != null,
            cardBg = cardBg,
            cardBorder = cardBorder,
            palette = palette,
            modifier = Modifier.weight(1f),
            onClick = {
                onDismiss()
                onOpenDialer()
            },
        )
    }

    // 3. Active Turn-by-Turn Navigation Strip (only visible during active route)
    mapState.activeRoute?.let { route ->
        val curStep = route.steps.getOrNull(mapState.activeStepIndex)?.instructionZh.orEmpty()
            .ifBlank { "沿规划路线前往 ${route.destination.name}" }
        SolSpecularGlassCard(
            containerColor = palette.blueContainer,
            surfaceAlpha = if (isDark) 0.90f else 0.95f,
            accentTint = palette.blue,
            borderColor = palette.blue.copy(alpha = 0.55f),
            contentPadding = PaddingValues(18.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CarVectorIcon(CarIconKind.NAV, tint = palette.onBlueContainer, size = 22.dp)
                    Text(
                        text = "${route.destination.name} · ${SolOpenMapEngine.formatDistanceZh(route.distanceMeters)} · ${SolOpenMapEngine.formatDurationZh(route.durationSeconds)}",
                        style = SolType.BodyStrong.copy(fontSize = 15.5.sp, fontWeight = FontWeight.Bold),
                        color = palette.onBlueContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                Text(
                    text = curStep,
                    style = SolType.Title.copy(fontSize = 17.5.sp, lineHeight = 24.sp),
                    color = palette.onBlueContainer,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = {
                            if (!mapState.navigating) {
                                app.openMap.startNavigation { app.voiceSpeaker.speak(it, force = true) }
                            } else {
                                app.voiceSpeaker.speak(curStep, force = true)
                            }
                        },
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.blue,
                            contentColor = palette.onBlue,
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 56.dp),
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("播报指引"), fontSize = 15.5.sp, fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(
                        onClick = {
                            app.openMap.nextStep { app.voiceSpeaker.speak(it, force = true) }
                        },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 56.dp),
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("下一步"), fontSize = 15.5.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }

    // 4. Spacious Media Transport Strip (56dp+ tactile controls)
    SolSpecularGlassCard(
        containerColor = cardBg,
        borderColor = cardBorder,
        contentPadding = PaddingValues(18.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        onDismiss()
                        onOpenOpenMedia()
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = mediaState.currentAudio?.title ?: "车载媒体待命",
                        style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.Bold),
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = mediaState.currentAudio?.let {
                            "${it.artistOrSource} · ${if (mediaState.isAudioPlaying) "播放中" else "已暂停"}"
                        } ?: "点击播放内置无损电台与开源曲库",
                        style = SolType.Caption.copy(fontSize = 13.5.sp),
                        color = palette.ink2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(10.dp))
                CarVectorIcon(CarIconKind.CHEVRON_RIGHT, tint = palette.ink3, size = 18.dp)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    onClick = { app.openMedia.prevAudio() },
                    shape = RoundedCornerShape(18.dp),
                    color = if (isDark) Color(0xFF1A2230) else palette.surfaceHigh,
                    border = BorderStroke(0.8.dp, cardBorder),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 60.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        CarVectorIcon(CarIconKind.PREV, tint = palette.ink, size = 24.dp)
                    }
                }
                Button(
                    onClick = { app.openMedia.togglePlayPause() },
                    shape = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (mediaState.isAudioPlaying) palette.green else palette.blue,
                        contentColor = Color.White,
                    ),
                    modifier = Modifier
                        .weight(1.45f)
                        .heightIn(min = 60.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CarVectorIcon(
                            kind = if (mediaState.isAudioPlaying) CarIconKind.PAUSE else CarIconKind.PLAY,
                            tint = Color.White,
                            size = 20.dp,
                        )
                        Text(
                            text = if (mediaState.isAudioPlaying) "暂停" else "播放",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                    }
                }
                Surface(
                    onClick = { app.openMedia.nextAudio() },
                    shape = RoundedCornerShape(18.dp),
                    color = if (isDark) Color(0xFF1A2230) else palette.surfaceHigh,
                    border = BorderStroke(0.8.dp, cardBorder),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 60.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        CarVectorIcon(CarIconKind.NEXT, tint = palette.ink, size = 24.dp)
                    }
                }
            }
        }
    }

    // 5. Calm Minimal Telemetry Status Strip (1-tap jump to Multi-Protocol Projection)
    val projectionSummary = when {
        inCarUiMode -> "Android Auto 已连接"
        externalDisplayState.projecting -> "副屏直投 · ${externalDisplayState.activeDisplayName}"
        webCockpitState.running -> "无线投屏运行中 · 端口 ${webCockpitState.port}"
        else -> "无线 / 双 Type-C / Android Auto"
    }
    val hasActiveProjection = inCarUiMode || externalDisplayState.projecting || webCockpitState.running

    SolSpecularGlassCard(
        containerColor = cardBg,
        borderColor = cardBorder,
        onClick = onSwitchToProjectionTab,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(if (hasActiveProjection) palette.green else palette.blue),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = projectionSummary,
                        style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "音频路由 · $audioRouteLabel",
                        style = SolType.Caption.copy(fontSize = 12.5.sp),
                        color = palette.ink3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(10.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("投屏"),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.blue,
                )
                CarVectorIcon(CarIconKind.CHEVRON_RIGHT, tint = palette.blue, size = 16.dp)
            }
        }
    }
}

// =================================================================================================
// Tab 2: 多协议投屏 — Clean Spacious Cards (Wireless 18990 QR+PIN / Dual Type-C DP / Android Auto)
// =================================================================================================

@Composable
private fun MultiProtocolProjectionTab(
    context: Context,
    app: SolNextApp,
    isDark: Boolean,
    palette: OrbitPalette,
    cardBg: Color,
    cardBorder: Color,
    inCarUiMode: Boolean,
    audioRoute: SolAudioDeviceDetector.OutputRoute,
    audioRouteLabel: String,
    hasMicPermission: Boolean,
    externalDisplayState: ExternalDisplayState,
    webCockpitState: WebCockpitState,
    protocols: List<CarProtocolItem>,
    onRefreshAll: () -> Unit,
    onStatusTip: (String) -> Unit,
) {
    val qrBitmap = remember(webCockpitState.running, webCockpitState.primaryUrl) {
        if (webCockpitState.running && webCockpitState.primaryUrl.isNotBlank()) {
            SolCarWebCockpitServer.generatePairingQr(webCockpitState.primaryUrl, sizePx = 440)
        } else {
            null
        }
    }
    var showOtherProtocols by remember { mutableStateOf(false) }

    val androidAutoItem = remember(protocols) {
        protocols.firstOrNull { it.id == CarProtocolId.ANDROID_AUTO }
    }
    val secondaryProtocols = remember(protocols) {
        protocols.filter {
            it.id != CarProtocolId.WEB_COCKPIT &&
                it.id != CarProtocolId.DUAL_TYPEC_DP &&
                it.id != CarProtocolId.ANDROID_AUTO
        }
    }
    val secondaryReadyCount = remember(secondaryProtocols) {
        secondaryProtocols.count { it.available || it.activeNow }
    }
    val autoCarState by SolCarAutoConnectEngine.state.collectAsState()

    // Card 0: Baidu CarLife+ & Domestic Car-Link Full Auto-Detect + Car Voice Assistant Hub
    SolSpecularGlassCard(
        containerColor = cardBg,
        accentTint = if (autoCarState.connected) palette.green else palette.blue,
        borderColor = if (autoCarState.connected) palette.green.copy(alpha = 0.65f) else palette.blue.copy(alpha = 0.45f),
        borderWidth = 1.3.dp,
        contentPadding = PaddingValues(18.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("百度 CarLife+ / 国产车联全自动投屏"),
                        style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.Bold),
                        color = palette.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("支持 CarLife+ · 华为 HiCar · 小米 CarWith · OPPO Car+ · Jovi InCar · Flyme Link · 亿连"),
                        style = SolType.Caption.copy(fontSize = 12.sp),
                        color = palette.ink2,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                CarLiveStatusBadge(
                    label = if (autoCarState.connected) "已识别车机" else "自动待命",
                    active = autoCarState.connected,
                    palette = palette,
                )
            }

            Text(
                text = autoCarState.statusMessage,
                style = SolType.Caption.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                color = palette.ink2,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(ai.sol.next.i18n.SolLabels.show("上车自动识别并连接投屏"), fontSize = 14.sp, fontWeight = FontWeight.Medium, color = palette.ink)
                    Text(ai.sol.next.i18n.SolLabels.show("连接车机蓝牙 / 插 USB 线自动启动 CarLife 或本机车联并辅助确认投屏"), fontSize = 11.5.sp, color = palette.ink3)
                }
                Switch(
                    checked = autoCarState.autoConnectEnabled,
                    onCheckedChange = { SolCarAutoConnectEngine.setAutoConnectEnabled(context, it) },
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = {
                        val msg = SolCarAutoConnectEngine.autoConnectBestCarLink(context, app, reason = "驾驶舱一键全自动连接")
                        onStatusTip(msg)
                        onRefreshAll()
                    },
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = palette.blue, contentColor = Color.White),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 52.dp),
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("⚡ 全自动识别并连接投屏"), fontSize = 14.5.sp, fontWeight = FontWeight.Bold)
                }
            }

            Text(
                text = ai.sol.next.i18n.SolLabels.show("🎙️ 车机语音助手联动已就绪：对车机喊「小度/小爱/小艺/小布/Jovi，让 Sol 帮我…」或按方向盘语音键，即可直接执行任务并经车载音响播报结果。"),
                style = SolType.Caption.copy(fontSize = 12.sp, lineHeight = 17.sp),
                color = palette.blue,
            )
            if (autoCarState.lastVoiceCommand.isNotBlank()) {
                Text(
                    text = "最近车机语音调用：${autoCarState.lastVoiceCommand}",
                    style = SolType.Caption.copy(fontSize = 11.5.sp),
                    color = palette.green,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }

    // Card 1: Wireless All-Vehicle Projection (Port 18990 + Vector SolQrEngine QR + PIN)
    SolSpecularGlassCard(
        containerColor = cardBg,
        accentTint = if (webCockpitState.running) palette.green else palette.blue,
        borderColor = if (webCockpitState.running) palette.green.copy(alpha = 0.65f) else cardBorder,
        borderWidth = if (webCockpitState.running) 1.4.dp else 1.dp,
        contentPadding = PaddingValues(20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CarIconBadge(
                        kind = CarIconKind.WIRELESS_CAST,
                        tint = if (webCockpitState.running) palette.green else palette.blue,
                        isDark = isDark,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("无线全车系投屏"),
                            style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold),
                            color = palette.ink,
                            maxLines = 1,
                        )
                        Text(
                            text = "端口 ${webCockpitState.port} · 免装车机端",
                            style = SolType.Caption.copy(fontSize = 13.sp),
                            color = palette.ink2,
                            maxLines = 1,
                        )
                    }
                }
                CarLiveStatusBadge(
                    label = if (webCockpitState.running) "运行中" else "未开启",
                    active = webCockpitState.running,
                    palette = palette,
                )
            }

            if (webCockpitState.running) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    qrBitmap?.let { bmp ->
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = Color.White,
                            border = BorderStroke(1.dp, cardBorder.copy(alpha = 0.45f)),
                            modifier = Modifier.size(144.dp),
                        ) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = ai.sol.next.i18n.SolLabels.show("无线车机投屏配对二维码"),
                                modifier = Modifier
                                    .size(144.dp)
                                    .padding(8.dp),
                            )
                        }
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("6 位安全配对码"),
                            style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                            color = palette.ink3,
                        )
                        Text(
                            text = webCockpitState.pin.toCharArray().joinToString(" "),
                            style = SolType.Display.copy(
                                fontSize = 22.sp,
                                fontWeight = FontWeight.ExtraBold,
                                fontFeatureSettings = "tnum",
                                letterSpacing = 1.5.sp,
                            ),
                            color = palette.green,
                            maxLines = 1,
                        )
                        Text(
                            text = webCockpitState.primaryUrl.ifBlank { "未检测到局域网/热点 IP · 请开启手机热点或连同一 Wi-Fi 后点下方「重新探测」" },
                            style = SolType.Caption.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                            color = if (webCockpitState.primaryUrl.isNotBlank()) palette.ink else palette.amber,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (webCockpitState.lastClientAction.isNotBlank()) {
                            Text(
                                text = "最近操作 · ${webCockpitState.lastClientAction}",
                                style = SolType.Micro.copy(fontSize = 11.5.sp),
                                color = palette.blue,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                if (webCockpitState.allUrls.size > 1) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        webCockpitState.allUrls.take(3).forEach { (kind, url) ->
                            Text(
                                text = "$kind · $url",
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = palette.ink3,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            } else {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("适用于特斯拉、比亚迪、理想、蔚来、小鹏、鸿蒙及任意带浏览器车机，开启后扫码或输入 PIN 即连。"),
                    style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 20.sp),
                    color = palette.ink2,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = {
                        val msg = if (webCockpitState.running) {
                            SolCarWebCockpitServer.stop()
                        } else {
                            SolCarWebCockpitServer.start(app)
                        }
                        onStatusTip(msg)
                    },
                    shape = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (webCockpitState.running) palette.red else palette.blue,
                        contentColor = Color.White,
                    ),
                    modifier = Modifier
                        .weight(1.25f)
                        .heightIn(min = 56.dp),
                ) {
                    Text(
                        text = if (webCockpitState.running) "停止投屏服务" else "开启无线投屏",
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                }

                if (webCockpitState.running && webCockpitState.primaryUrl.isNotBlank()) {
                    OutlinedButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("Sol Car Cockpit URL", webCockpitState.primaryUrl))
                            onStatusTip("已复制投屏地址：${webCockpitState.primaryUrl}")
                        },
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier
                            .weight(0.85f)
                            .heightIn(min = 56.dp),
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("复制网址"), fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                }
            }
        }
    }

    // Card 2: Wired Dual Type-C DP / HDMI External Display Projection
    val hasExternal = externalDisplayState.externalDisplays.isNotEmpty()
    SolSpecularGlassCard(
        containerColor = cardBg,
        accentTint = if (externalDisplayState.projecting) palette.green else Color.Unspecified,
        borderColor = if (externalDisplayState.projecting) palette.green.copy(alpha = 0.65f) else cardBorder,
        borderWidth = if (externalDisplayState.projecting) 1.4.dp else 1.dp,
        contentPadding = PaddingValues(20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CarIconBadge(
                        kind = CarIconKind.DISPLAY_USB,
                        tint = if (externalDisplayState.projecting || hasExternal) palette.green else palette.blue,
                        isDark = isDark,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("有线双 Type-C 副屏直投"),
                            style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold),
                            color = palette.ink,
                            maxLines = 1,
                        )
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("DP Alt Mode / HDMI 独立宽屏仪表"),
                            style = SolType.Caption.copy(fontSize = 13.sp),
                            color = palette.ink2,
                            maxLines = 1,
                        )
                    }
                }
                CarLiveStatusBadge(
                    label = when {
                        externalDisplayState.projecting -> "投射中"
                        hasExternal -> "已识别"
                        else -> "待接入"
                    },
                    active = externalDisplayState.projecting || hasExternal,
                    palette = palette,
                )
            }

            Text(
                text = if (hasExternal || externalDisplayState.projecting) {
                    externalDisplayState.statusMessage
                } else {
                    externalDisplayState.usbState.summary
                },
                style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 20.sp),
                color = palette.ink2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            if (externalDisplayState.externalDisplays.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    externalDisplayState.externalDisplays.forEach { disp ->
                        val activeThis = externalDisplayState.activeDisplayId == disp.displayId && externalDisplayState.projecting
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (isDark) Color(0xFF1B2331) else palette.surfaceHigh,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = disp.name,
                                        style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                        color = palette.ink,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "${disp.transportHint} · ${disp.widthPx}×${disp.heightPx} @ ${disp.refreshHz}Hz",
                                        style = SolType.Micro.copy(fontSize = 12.sp, fontFeatureSettings = "tnum"),
                                        color = palette.ink3,
                                        maxLines = 1,
                                    )
                                }
                                if (activeThis) {
                                    Text(ai.sol.next.i18n.SolLabels.show("投射中"), fontSize = 13.sp, fontWeight = FontWeight.Bold, color = palette.green)
                                }
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = {
                        val msg = if (externalDisplayState.projecting) {
                            SolCarExternalDisplayProjector.stopProjection()
                        } else {
                            SolCarExternalDisplayProjector.startProjection(context, app)
                        }
                        onStatusTip(msg)
                    },
                    shape = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (externalDisplayState.projecting) palette.red else palette.blue,
                        contentColor = Color.White,
                    ),
                    modifier = Modifier
                        .weight(1.3f)
                        .heightIn(min = 56.dp),
                ) {
                    Text(
                        text = when {
                            externalDisplayState.projecting -> "停止副屏投射"
                            hasExternal -> "一键直投副屏"
                            else -> "检测并启动直投"
                        },
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                }
                OutlinedButton(
                    onClick = { onStatusTip(SolCarProtocolMatrix.openUsbSettings(context)) },
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier
                        .weight(0.85f)
                        .heightIn(min = 56.dp),
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("USB 共享"), fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }
        }
    }

    // Card 3: Android Auto Official Car Projection
    SolSpecularGlassCard(
        containerColor = cardBg,
        accentTint = if (inCarUiMode) palette.green else Color.Unspecified,
        borderColor = if (inCarUiMode) palette.green.copy(alpha = 0.65f) else cardBorder,
        borderWidth = if (inCarUiMode) 1.4.dp else 1.dp,
        contentPadding = PaddingValues(20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CarIconBadge(
                        kind = CarIconKind.ANDROID_AUTO,
                        tint = if (inCarUiMode) palette.green else palette.blue,
                        isDark = isDark,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("Android Auto 官方车机"),
                            style = SolType.Title.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold),
                            color = palette.ink,
                            maxLines = 1,
                        )
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("有线 Type-C / 无线互联盒子"),
                            style = SolType.Caption.copy(fontSize = 13.sp),
                            color = palette.ink2,
                            maxLines = 1,
                        )
                    }
                }
                CarLiveStatusBadge(
                    label = when {
                        inCarUiMode -> "已连接"
                        androidAutoItem?.available == true -> "已就绪"
                        else -> "未安装"
                    },
                    active = inCarUiMode || androidAutoItem?.available == true,
                    palette = palette,
                )
            }

            Text(
                text = androidAutoItem?.statusText
                    ?: if (inCarUiMode) "已连接车机屏幕 · 导航与媒体服务运行中" else "支持原生 Android Auto 仪表盘与方向盘语音键",
                style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 20.sp),
                color = palette.ink2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            Button(
                onClick = {
                    val msg = if (androidAutoItem != null) {
                        SolCarProtocolMatrix.triggerProtocolAction(context, app, androidAutoItem)
                    } else {
                        SolCarProtocolMatrix.openAndroidAutoSettings(context)
                    }
                    onStatusTip(msg)
                },
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (inCarUiMode) palette.green else palette.blue,
                    contentColor = Color.White,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp),
            ) {
                Text(
                    text = androidAutoItem?.primaryActionLabel ?: "打开 Android Auto 设置",
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
            }
        }
    }

    // Calm Hardware & Audio Telemetry Bar
    SolSpecularGlassCard(
        containerColor = cardBg,
        borderColor = cardBorder,
        contentPadding = PaddingValues(18.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TelemetryDotItem(
                    label = "音频",
                    value = audioRouteLabel,
                    ok = audioRoute != SolAudioDeviceDetector.OutputRoute.SPEAKER,
                    palette = palette,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(12.dp))
                TelemetryDotItem(
                    label = "麦克风",
                    value = if (hasMicPermission) "已就绪" else "需授权",
                    ok = hasMicPermission,
                    palette = palette,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onRefreshAll,
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 52.dp),
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("重新探测"), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
                OutlinedButton(
                    onClick = { onStatusTip(SolCarProtocolMatrix.openCastSettings(context)) },
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 52.dp),
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("系统投屏"), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
                OutlinedButton(
                    onClick = { onStatusTip(SolCarProtocolMatrix.openBluetoothSettings(context)) },
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 52.dp),
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("蓝牙音响"), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }
        }
    }

    // Calm Expandable Secondary Ecosystem Protocols (Miracast / HiCar / CarWith / CarLife+ / Carlink)
    SolSpecularGlassCard(
        containerColor = cardBg,
        borderColor = cardBorder,
        contentPadding = PaddingValues(0.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { showOtherProtocols = !showOtherProtocols }
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("更多车联协议"),
                    style = SolType.BodyStrong.copy(fontSize = 15.5.sp),
                    color = palette.ink,
                )
                Text(
                    text = "Miracast · HiCar · CarWith · CarLife+ · Carlink（$secondaryReadyCount 项就绪）",
                    style = SolType.Caption.copy(fontSize = 12.5.sp),
                    color = palette.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = if (showOtherProtocols) "收起" else "展开",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.blue,
            )
        }

        AnimatedVisibility(visible = showOtherProtocols) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, end = 18.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HorizontalDivider(color = cardBorder.copy(alpha = 0.6f))
                secondaryProtocols.forEach { item ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(
                                            when {
                                                item.activeNow -> palette.green
                                                item.available -> palette.blue
                                                else -> palette.ink3.copy(alpha = 0.45f)
                                            },
                                        ),
                                )
                                Text(
                                    text = item.name,
                                    style = SolType.BodyStrong.copy(fontSize = 14.5.sp),
                                    color = palette.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = item.badge,
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = palette.ink3,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Button(
                            onClick = {
                                val msg = SolCarProtocolMatrix.triggerProtocolAction(context, app, item)
                                onStatusTip(msg)
                            },
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = when {
                                    item.activeNow -> palette.red
                                    item.available -> palette.blue
                                    else -> palette.surfaceHigh
                                },
                                contentColor = if (item.activeNow || item.available) Color.White else palette.ink,
                            ),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(
                                text = item.primaryActionLabel,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }
    }
}

// =================================================================================================
// Automotive UI Building Blocks & Clean Vector Iconography
// =================================================================================================

@Composable
private fun CarSegmentedHeader(
    selectedIndex: Int,
    labels: List<String>,
    isDark: Boolean,
    palette: OrbitPalette,
    cardBg: Color,
    cardBorder: Color,
    onSelect: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(cardBg)
            .border(BorderStroke(1.dp, cardBorder), RoundedCornerShape(20.dp))
            .padding(5.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        labels.forEachIndexed { idx, label ->
            val selected = idx == selectedIndex
            Surface(
                onClick = { onSelect(idx) },
                shape = RoundedCornerShape(16.dp),
                color = when {
                    selected && isDark -> palette.blue
                    selected -> palette.blue
                    else -> Color.Transparent
                },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 52.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = label,
                        fontSize = 15.5.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        color = if (selected) palette.onBlue else palette.ink2,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun CarQuickActionTile(
    icon: CarIconKind,
    title: String,
    subtitle: String,
    accent: Color,
    highlighted: Boolean,
    cardBg: Color,
    cardBorder: Color,
    palette: OrbitPalette,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    SolSpecularGlassCard(
        containerColor = if (highlighted) accent.copy(alpha = if (palette.isDark) 0.16f else 0.10f) else cardBg,
        accentTint = if (highlighted) accent else Color.Unspecified,
        borderColor = if (highlighted) accent.copy(alpha = 0.62f) else cardBorder,
        borderWidth = if (highlighted) 1.3.dp else 1.dp,
        onClick = onClick,
        contentPadding = PaddingValues(18.dp),
        modifier = modifier.heightIn(min = 122.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                CarIconBadge(kind = icon, tint = accent, isDark = palette.isDark)
                if (highlighted) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(accent),
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = title,
                    style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.Bold),
                    color = palette.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = SolType.Caption.copy(fontSize = 13.sp),
                    color = palette.ink2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun CarActionPillButton(
    label: String,
    accent: Color,
    isDark: Boolean,
    cardBorder: Color,
    ink: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = if (isDark) Color(0x99161E2B) else Color.White.copy(alpha = 0.88f),
        border = BorderStroke(1.dp, cardBorder),
        modifier = modifier.heightIn(min = 56.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(accent),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = label,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = ink,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun CarIconBadge(
    kind: CarIconKind,
    tint: Color,
    isDark: Boolean,
) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(tint.copy(alpha = if (isDark) 0.18f else 0.13f)),
        contentAlignment = Alignment.Center,
    ) {
        CarVectorIcon(kind = kind, tint = tint, size = 24.dp)
    }
}

@Composable
private fun CarLiveStatusBadge(
    label: String,
    active: Boolean,
    palette: OrbitPalette,
) {
    Surface(
        shape = SolShapes.Pill,
        color = if (active) palette.greenSoft else palette.surfaceHigh,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (active) palette.green else palette.ink3),
            )
            Text(
                text = label,
                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                color = if (active) palette.green else palette.ink2,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun TelemetryDotItem(
    label: String,
    value: String,
    ok: Boolean,
    palette: OrbitPalette,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (ok) palette.green else palette.amber),
        )
        Text(
            text = "$label · $value",
            style = SolType.Caption.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
            color = palette.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private enum class CarIconKind {
    MIC,
    WAVEFORM,
    NAV,
    MUSIC,
    SHIELD_VOICE,
    PHONE,
    SPEAKER,
    STOP,
    PLAY,
    PAUSE,
    PREV,
    NEXT,
    WIRELESS_CAST,
    DISPLAY_USB,
    ANDROID_AUTO,
    CHEVRON_RIGHT,
    CLOSE,
}

@Composable
private fun CarVectorIcon(
    kind: CarIconKind,
    tint: Color,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sw = (w * 0.088f).coerceIn(1.7.dp.toPx(), 2.8.dp.toPx())
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)

        when (kind) {
            CarIconKind.MIC -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.35f, h * 0.14f),
                    size = Size(w * 0.30f, h * 0.44f),
                    cornerRadius = CornerRadius(w * 0.15f, w * 0.15f),
                    style = stroke,
                )
                drawArc(
                    color = tint,
                    startAngle = 0f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(w * 0.22f, h * 0.28f),
                    size = Size(w * 0.56f, h * 0.44f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.50f, h * 0.72f), Offset(w * 0.50f, h * 0.87f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.34f, h * 0.87f), Offset(w * 0.66f, h * 0.87f), sw, StrokeCap.Round)
            }
            CarIconKind.WAVEFORM -> {
                val barW = sw * 1.15f
                drawLine(tint, Offset(w * 0.18f, h * 0.40f), Offset(w * 0.18f, h * 0.60f), barW, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.39f, h * 0.22f), Offset(w * 0.39f, h * 0.78f), barW, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.61f, h * 0.30f), Offset(w * 0.61f, h * 0.70f), barW, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.82f, h * 0.40f), Offset(w * 0.82f, h * 0.60f), barW, StrokeCap.Round)
            }
            CarIconKind.NAV -> {
                val p = Path().apply {
                    moveTo(w * 0.50f, h * 0.14f)
                    lineTo(w * 0.82f, h * 0.82f)
                    lineTo(w * 0.50f, h * 0.66f)
                    lineTo(w * 0.18f, h * 0.82f)
                    close()
                }
                drawPath(p, tint, style = stroke)
            }
            CarIconKind.MUSIC -> {
                drawLine(tint, Offset(w * 0.36f, h * 0.72f), Offset(w * 0.36f, h * 0.24f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.76f, h * 0.62f), Offset(w * 0.76f, h * 0.16f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.36f, h * 0.24f), Offset(w * 0.76f, h * 0.16f), sw, StrokeCap.Round)
                drawCircle(tint, w * 0.11f, Offset(w * 0.26f, h * 0.74f), style = stroke)
                drawCircle(tint, w * 0.11f, Offset(w * 0.66f, h * 0.64f), style = stroke)
            }
            CarIconKind.SHIELD_VOICE -> {
                val shield = Path().apply {
                    moveTo(w * 0.50f, h * 0.14f)
                    lineTo(w * 0.82f, h * 0.26f)
                    lineTo(w * 0.82f, h * 0.52f)
                    quadraticTo(w * 0.82f, h * 0.76f, w * 0.50f, h * 0.88f)
                    quadraticTo(w * 0.18f, h * 0.76f, w * 0.18f, h * 0.52f)
                    lineTo(w * 0.18f, h * 0.26f)
                    close()
                }
                drawPath(shield, tint, style = stroke)
                drawLine(tint, Offset(w * 0.40f, h * 0.45f), Offset(w * 0.40f, h * 0.57f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.50f, h * 0.38f), Offset(w * 0.50f, h * 0.64f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.60f, h * 0.45f), Offset(w * 0.60f, h * 0.57f), sw, StrokeCap.Round)
            }
            CarIconKind.PHONE -> {
                val p = Path().apply {
                    moveTo(w * 0.26f, h * 0.20f)
                    lineTo(w * 0.39f, h * 0.20f)
                    lineTo(w * 0.44f, h * 0.38f)
                    lineTo(w * 0.35f, h * 0.46f)
                    quadraticTo(w * 0.43f, h * 0.59f, w * 0.54f, h * 0.65f)
                    lineTo(w * 0.62f, h * 0.56f)
                    lineTo(w * 0.80f, h * 0.61f)
                    lineTo(w * 0.80f, h * 0.75f)
                    quadraticTo(w * 0.50f, h * 0.84f, w * 0.24f, h * 0.56f)
                    quadraticTo(w * 0.18f, h * 0.36f, w * 0.26f, h * 0.20f)
                    close()
                }
                drawPath(p, tint, style = stroke)
            }
            CarIconKind.SPEAKER -> {
                val p = Path().apply {
                    moveTo(w * 0.18f, h * 0.40f)
                    lineTo(w * 0.36f, h * 0.40f)
                    lineTo(w * 0.56f, h * 0.22f)
                    lineTo(w * 0.56f, h * 0.78f)
                    lineTo(w * 0.36f, h * 0.60f)
                    lineTo(w * 0.18f, h * 0.60f)
                    close()
                }
                drawPath(p, tint, style = stroke)
                drawArc(tint, -42f, 84f, false, Offset(w * 0.54f, h * 0.34f), Size(w * 0.24f, h * 0.32f), style = stroke)
                drawArc(tint, -46f, 92f, false, Offset(w * 0.58f, h * 0.22f), Size(w * 0.32f, h * 0.56f), style = stroke)
            }
            CarIconKind.STOP -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.26f, h * 0.26f),
                    size = Size(w * 0.48f, h * 0.48f),
                    cornerRadius = CornerRadius(w * 0.10f, w * 0.10f),
                )
            }
            CarIconKind.PLAY -> {
                val p = Path().apply {
                    moveTo(w * 0.30f, h * 0.20f)
                    lineTo(w * 0.80f, h * 0.50f)
                    lineTo(w * 0.30f, h * 0.80f)
                    close()
                }
                drawPath(p, tint)
            }
            CarIconKind.PAUSE -> {
                val barW = sw * 1.45f
                drawLine(tint, Offset(w * 0.35f, h * 0.22f), Offset(w * 0.35f, h * 0.78f), barW, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.65f, h * 0.22f), Offset(w * 0.65f, h * 0.78f), barW, StrokeCap.Round)
            }
            CarIconKind.PREV -> {
                drawLine(tint, Offset(w * 0.24f, h * 0.24f), Offset(w * 0.24f, h * 0.76f), sw * 1.2f, StrokeCap.Round)
                val p = Path().apply {
                    moveTo(w * 0.76f, h * 0.24f)
                    lineTo(w * 0.38f, h * 0.50f)
                    lineTo(w * 0.76f, h * 0.76f)
                    close()
                }
                drawPath(p, tint)
            }
            CarIconKind.NEXT -> {
                val p = Path().apply {
                    moveTo(w * 0.24f, h * 0.24f)
                    lineTo(w * 0.62f, h * 0.50f)
                    lineTo(w * 0.24f, h * 0.76f)
                    close()
                }
                drawPath(p, tint)
                drawLine(tint, Offset(w * 0.76f, h * 0.24f), Offset(w * 0.76f, h * 0.76f), sw * 1.2f, StrokeCap.Round)
            }
            CarIconKind.WIRELESS_CAST -> {
                drawArc(tint, -135f, 90f, false, Offset(w * 0.14f, h * 0.22f), Size(w * 0.72f, h * 0.72f), style = stroke)
                drawArc(tint, -135f, 90f, false, Offset(w * 0.28f, h * 0.38f), Size(w * 0.44f, h * 0.44f), style = stroke)
                drawCircle(tint, w * 0.08f, Offset(w * 0.50f, h * 0.74f))
            }
            CarIconKind.DISPLAY_USB -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.14f, h * 0.20f),
                    size = Size(w * 0.72f, h * 0.48f),
                    cornerRadius = CornerRadius(w * 0.10f, w * 0.10f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.36f, h * 0.82f), Offset(w * 0.64f, h * 0.82f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.50f, h * 0.68f), Offset(w * 0.50f, h * 0.82f), sw, StrokeCap.Round)
            }
            CarIconKind.ANDROID_AUTO -> {
                val arrow = Path().apply {
                    moveTo(w * 0.50f, h * 0.16f)
                    lineTo(w * 0.82f, h * 0.80f)
                    lineTo(w * 0.50f, h * 0.66f)
                    lineTo(w * 0.18f, h * 0.80f)
                    close()
                }
                drawPath(arrow, tint, style = stroke)
                drawLine(tint, Offset(w * 0.50f, h * 0.18f), Offset(w * 0.50f, h * 0.64f), sw * 0.9f, StrokeCap.Round)
            }
            CarIconKind.CHEVRON_RIGHT -> {
                val p = Path().apply {
                    moveTo(w * 0.36f, h * 0.22f)
                    lineTo(w * 0.66f, h * 0.50f)
                    lineTo(w * 0.36f, h * 0.78f)
                }
                drawPath(p, tint, style = stroke)
            }
            CarIconKind.CLOSE -> {
                drawLine(tint, Offset(w * 0.24f, h * 0.24f), Offset(w * 0.76f, h * 0.76f), sw, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.76f, h * 0.24f), Offset(w * 0.24f, h * 0.76f), sw, StrokeCap.Round)
            }
        }
    }
}
