/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.v8

import ai.sol.next.SolNextApp
import ai.sol.next.calls.CallAudioMode
import ai.sol.next.calls.CallDirection
import ai.sol.next.calls.CallPhase
import ai.sol.next.calls.CallRecord
import ai.sol.next.calls.CallTaskBrief
import ai.sol.next.calls.CallVoiceProtocol
import ai.sol.next.calls.SolCallPolicy
import ai.sol.next.calls.SolCallRuntimeState
import ai.sol.next.calls.SummaryStatus
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolTheme
import ai.sol.next.ui.theme.SolType
import android.content.Context
import android.media.AudioManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

private val CallInk = DawnTokens.Ink
private val CallInk2 = DawnTokens.Ink2
private val CallRoyalBlue = DawnTokens.Blue
private val CallCoralRed = DawnTokens.Red

/**
 * Screen 3 — `AI 通话` (AI Real-Time Voice Call Experience).
 *
 * - Draw-phase waveform animation (paused when idle or `reduceMotion` -> 0 idle recompositions).
 * - Tabular numerals (`tnum`) on live `HH:MM:SS` duration timer.
 * - Safe mic-mute lifecycle: disabled when idle, guaranteed `isMicrophoneMute = false` on end/dispose.
 * - Explicit `"让 AI 接管"` CTA when call is live without AI, Scam Shield `"立即挂断"` + haptic,
 *   Whisper tap confirmation toast, post-call summary card, and permission-aware dial dialog.
 */
@Composable
fun SolDawnAiCallScreen(
    app: SolNextApp,
    callState: SolCallRuntimeState,
    onBackToHome: () -> Unit,
    onOpenAdvancedCallSheet: () -> Unit,
    modifier: Modifier = Modifier,
    onRequestCallPermissions: () -> Unit = {},
    onStartWirelessPairing: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val startPairing = onStartWirelessPairing ?: { app.wirelessAdb.startAutoPairingAndOpenSettings(context) }
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val reduceMotion = SolTheme.reduceMotion
    val audioMgr = remember { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    val history by app.calls.history.state.collectAsState()
    val wirelessState by app.wirelessAdb.state.collectAsState()

    var muted by remember { mutableStateOf(false) }
    var dialDialogOpen by remember { mutableStateOf(false) }
    var dialTarget by remember { mutableStateOf("") }
    var dialPurpose by remember { mutableStateOf("") }
    var dialQuestions by remember { mutableStateOf("") }
    var dialConstraints by remember { mutableStateOf("") }
    var dialExtraOpen by remember { mutableStateOf(false) }
    var selectedSimId by remember(callState.sims, callState.config.defaultOutgoingSimId) {
        mutableStateOf(
            callState.config.defaultOutgoingSimId
                ?: callState.sims.firstOrNull { it.isDefault }?.id
                ?: callState.sims.firstOrNull()?.id,
        )
    }
    var dialTargetError by remember { mutableStateOf<String?>(null) }
    var dialFeedback by remember { mutableStateOf<String?>(null) }
    var whisperAck by remember { mutableStateOf<String?>(null) }
    var customWhisper by remember { mutableStateOf("") }
    var dtmfOpen by remember { mutableStateOf(false) }
    var transcriptExpanded by remember { mutableStateOf(false) }

    val isCallLive = callState.phase != CallPhase.IDLE
    val hasVoiceBrain = callState.config.credentialsConfigured || callState.neuralFallbackReady
    val shellPipelineReady = callState.phonePermissionsGranted &&
        callState.helperConnected &&
        callState.telecomReady &&
        callState.audioProbe.ready &&
        hasVoiceBrain

    LaunchedEffect(Unit) {
        app.calls.refreshReadiness(probeShellAudio = false)
    }

    // Guarantee global mic mute is NEVER left stuck ON when call ends or screen exits
    LaunchedEffect(isCallLive) {
        if (!isCallLive) {
            dtmfOpen = false
            transcriptExpanded = false
            if (muted) {
                muted = false
                runCatching { audioMgr?.isMicrophoneMute = false }
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            if (muted) runCatching { audioMgr?.isMicrophoneMute = false }
        }
    }

    // Haptic alert immediately when Scam Shield triggers
    LaunchedEffect(callState.scamAlert) {
        if (!callState.scamAlert.isNullOrBlank()) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }

    // Auto-dismiss Whisper confirmation pill after 2.2s
    LaunchedEffect(whisperAck) {
        if (whisperAck != null) {
            delay(2200L)
            whisperAck = null
        }
    }

    var elapsedSec by remember(callState.activeCallId, callState.activeStartedAtMs, isCallLive) {
        mutableLongStateOf(0L)
    }
    LaunchedEffect(callState.activeCallId, callState.activeStartedAtMs, isCallLive) {
        if (!isCallLive) {
            elapsedSec = 0L
            return@LaunchedEffect
        }
        val base = if (callState.activeStartedAtMs > 0L) callState.activeStartedAtMs else System.currentTimeMillis()
        while (true) {
            elapsedSec = ((System.currentTimeMillis() - base) / 1000L).coerceAtLeast(0L)
            delay(1000L)
        }
    }

    // Draw-phase animation ONLY when call is live & reduceMotion is off (0 idle recompositions!)
    val wavePhaseState: State<Float> = if (!isCallLive || reduceMotion) {
        remember { mutableFloatStateOf(0f) }
    } else {
        rememberInfiniteTransition(label = "dawn_call_wave").animateFloat(
            initialValue = 0f,
            targetValue = (2.0 * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2400, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "wave_phase_v",
        )
    }

    val displayTimer = remember(elapsedSec) {
        val h = elapsedSec / 3600
        val m = (elapsedSec % 3600) / 60
        val s = elapsedSec % 60
        String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    val targetName = callState.activeContactName?.takeIf { it.isNotBlank() }
        ?: callState.activeNumber?.takeIf { it.isNotBlank() }
        ?: "联系人或商家"

    val i18n = ai.sol.next.i18n.LocalSolStrings.current
    val headline = when {
        callState.aiActive -> i18n.callHeadlineAiActive
        callState.phase == CallPhase.RINGING -> i18n.callHeadlineRinging
        callState.phase == CallPhase.DIALING -> i18n.callHeadlineDialing
        callState.phase == CallPhase.ACTIVE -> i18n.callHeadlineActive
        else -> i18n.callHeadlineIdle
    }
    val subtitle = when {
        callState.activeTask != null -> "$targetName · ${callState.activeTask.goal.take(24)}"
        isCallLive -> targetName
        else -> i18n.callSubtitleIdle
    }

    val latestTranscript = callState.liveTranscript.lastOrNull()
    val bubbleText = when {
        latestTranscript != null -> {
            val prefix = if (latestTranscript.role.equals("assistant", true) || latestTranscript.role.equals("ai", true)) "AI: " else ""
            "$prefix${latestTranscript.text}"
        }
        !dialFeedback.isNullOrBlank() -> "AI: $dialFeedback"
        !callState.lastMessage.isNullOrBlank() -> callState.lastMessage
        isCallLive -> i18n.callHeadlineAiActive
        else -> i18n.callBubbleIdle
    }

    val recentEndedCall = remember(history, isCallLive) {
        if (isCallLive) null else history.firstOrNull()?.takeIf {
            val age = System.currentTimeMillis() - it.endedAtMs
            age in 0L..300_000L
        }
    }

    Box(
        modifier
            .fillMaxSize()
            .testTag("sol-dawn-ai-call")
            .background(
                Brush.verticalGradient(
                    0.0f to Color(0xFFD5DFEE),
                    0.34f to Color(0xFFE7E8EF),
                    0.62f to Color(0xFFF0EAE4),
                    1.0f to Color(0xFFDBE2EE),
                ),
            ),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Top Bar: < AI 通话 [记录]
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .dawnPressable(onClick = onBackToHome, label = "返回语音主屏", pressedScale = 0.86f),
                    contentAlignment = Alignment.Center,
                ) {
                    DawnBackChevron(color = CallInk)
                }

                Text(
                    text = i18n.callTitle,
                    style = SolType.Title.copy(fontSize = 17.5.sp, fontWeight = FontWeight.SemiBold),
                    color = CallInk,
                    modifier = Modifier.weight(1f),
                    textAlign = TextAlign.Center,
                )

                Row(
                    Modifier
                        .heightIn(min = 38.dp)
                        .clip(SolShapes.Pill)
                        .background(Color(0xD9FFFFFF))
                        .border(0.75.dp, Color.White, SolShapes.Pill)
                        .dawnPressable(onClick = onOpenAdvancedCallSheet, label = i18n.callHistorySettings, pressedScale = 0.9f)
                        .padding(start = 10.dp, end = 12.dp, top = 7.dp, bottom = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    DawnGlyph(DawnGlyphKind.HISTORY, CallInk2, 14.dp)
                    Text(i18n.callHistorySettings, style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium), color = CallInk2)
                }
            }

            // Shell Carrier-Audio Pipeline Readiness Strip (1-tap fix for Wireless Debugging Shell Helper / Permissions!)
            if (!isCallLive) {
                if (shellPipelineReady) {
                    val modeTag = when {
                        callState.audioProbe.direct && callState.audioProbe.redirect -> "Direct+Redirect"
                        callState.audioProbe.direct -> "Direct 直通"
                        else -> "Redirect 拦截"
                    }
                    Row(
                        Modifier
                            .padding(horizontal = 20.dp, vertical = 2.dp)
                            .clip(SolShapes.Pill)
                            .background(DawnTokens.GreenSoft)
                            .border(0.75.dp, Color(0xFFBFE5CC), SolShapes.Pill)
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(DawnTokens.Green))
                        Text(
                            text = "Shell 高清内录就绪 · $modeTag · ${callState.voiceEngineLabel}",
                            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                            color = DawnTokens.Green,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    val (actionLabel, actionClick) = when {
                        !callState.phonePermissionsGranted -> "授予电话权限" to { onRequestCallPermissions() }
                        !callState.helperConnected && wirelessState.paired ->
                            (if (callState.setupBusy || wirelessState.busy) "连接中…" else "一键连接 Shell") to {
                                scope.launch { dialFeedback = app.calls.quickConnectShellAndPrepare() }
                                Unit
                            }
                        !callState.helperConnected -> "开启无线调试" to startPairing
                        else ->
                            (if (callState.setupBusy) "就绪中…" else "一键全链路就绪") to {
                                scope.launch { dialFeedback = app.calls.runFullSetupCheck() }
                                Unit
                            }
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 4.dp)
                            .dawnGlass(shape = RoundedCornerShape(16.dp), fill = DawnTokens.PearlOpaque, borderColor = DawnTokens.Silver, elevation = 6.dp)
                            .padding(horizontal = 13.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = when {
                                        !callState.helperConnected -> "需连接无线调试 Shell 助手（最佳高清路线）"
                                        !hasVoiceBrain -> "请先配置大模型 API Key 或实时语音"
                                        else -> "AI 电话高清通道待就绪"
                                    },
                                    style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                    color = CallInk,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = when {
                                        !callState.helperConnected -> "通过 Shell 直通运营商双向音频，通话清晰无外放回声"
                                        !hasVoiceBrain -> "前往「设置 › 模型配置」填入任意模型 Key 即可开启端侧神经语音通话"
                                        else -> callState.audioProbe.reason
                                    },
                                    style = SolType.Micro.copy(fontSize = 11.sp),
                                    color = CallInk2,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Box(
                                Modifier
                                    .heightIn(min = 34.dp)
                                    .testTag("sol-call-shell-action")
                                    .clip(SolShapes.Pill)
                                    .background(CallRoyalBlue)
                                    .dawnPressable(onClick = actionClick, enabled = !callState.setupBusy, pressedScale = 0.94f)
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(actionLabel, style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = Color.White)
                            }
                        }
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CallStatusChip("电话权限", callState.phonePermissionsGranted)
                            CallStatusChip("Shell助手", callState.helperConnected)
                            CallStatusChip("电话伴侣", callState.telecomReady)
                            CallStatusChip("高清音频", callState.audioProbe.ready)
                            if (!hasVoiceBrain) CallStatusChip("语音模型", false)
                        }
                    }
                }
            }

            Spacer(Modifier.weight(0.45f))

            // Center Hero Glowing White-Gold Call Orb (Draw-phase pulse)
            DawnCallHeroOrb(
                isCallLive = isCallLive,
                wavePhaseState = wavePhaseState,
                onClick = {
                    if (!isCallLive) {
                        dialTargetError = null
                        dialDialogOpen = true
                    } else if (!callState.aiActive) {
                        app.calls.attachAiToActiveCall()
                    }
                },
            )

            Spacer(Modifier.height(10.dp))

            Text(
                text = headline,
                style = SolType.Title.copy(fontSize = 19.sp, fontWeight = FontWeight.SemiBold),
                color = CallInk,
            )
            Spacer(Modifier.height(5.dp))
            Text(
                text = subtitle,
                style = SolType.Caption.copy(fontSize = 13.5.sp),
                color = CallInk2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 28.dp),
            )

            // Incoming Ringing Controls: explicit AI Answer / Decline / Cancel Auto-Answer Countdown
            AnimatedVisibility(visible = callState.phase == CallPhase.RINGING, enter = fadeIn(), exit = fadeOut()) {
                Row(
                    Modifier.padding(top = 12.dp, start = 24.dp, end = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .heightIn(min = 42.dp)
                            .clip(SolShapes.Pill)
                            .background(DawnTokens.Green)
                            .dawnPressable(
                                onClick = { dialFeedback = app.calls.answerWithAi(callState.activeCallId) },
                                label = "立即由 AI 接听",
                                pressedScale = 0.94f,
                                strongHaptic = true,
                            )
                            .padding(horizontal = 18.dp, vertical = 9.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = callState.countdownSeconds?.let { "立即 AI 接听 (${it}s)" } ?: "AI 接听",
                            style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                            color = Color.White,
                        )
                    }
                    if (callState.countdownSeconds != null) {
                        Box(
                            Modifier
                                .heightIn(min = 42.dp)
                                .clip(SolShapes.Pill)
                                .background(DawnTokens.PearlOpaque)
                                .border(0.75.dp, DawnTokens.Silver, SolShapes.Pill)
                                .dawnPressable(onClick = { dialFeedback = app.calls.takeover() }, pressedScale = 0.94f)
                                .padding(horizontal = 14.dp, vertical = 9.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(ai.sol.next.i18n.SolLabels.show("取消代接"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium), color = CallInk)
                        }
                    }
                    Box(
                        Modifier
                            .heightIn(min = 42.dp)
                            .clip(SolShapes.Pill)
                            .background(CallCoralRed)
                            .dawnPressable(
                                onClick = { dialFeedback = app.calls.hangup(callState.activeCallId) },
                                label = "拒接来电",
                                pressedScale = 0.94f,
                                strongHaptic = true,
                            )
                            .padding(horizontal = 16.dp, vertical = 9.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("拒接"), style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold), color = Color.White)
                    }
                }
            }

            // Explicit 1-tap "让 AI 接管" pill when call is active without AI
            AnimatedVisibility(visible = callState.phase == CallPhase.ACTIVE && !callState.aiActive, enter = fadeIn(), exit = fadeOut()) {
                Box(
                    Modifier
                        .padding(top = 12.dp)
                        .heightIn(min = 40.dp)
                        .clip(SolShapes.Pill)
                        .background(CallRoyalBlue)
                        .dawnPressable(
                            onClick = { dialFeedback = app.calls.attachAiToActiveCall() },
                            label = "让 AI 接管当前通话",
                            pressedScale = 0.94f,
                            strongHaptic = true,
                        )
                        .padding(horizontal = 18.dp, vertical = 9.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("让 AI 接管通话"), style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold), color = Color.White)
                }
            }

            Spacer(Modifier.height(20.dp))

            // 35-Bar Symmetric Live Speech Waveform Visualizer (Draw phase)
            DawnCallSpectrum(
                isCallLive = isCallLive,
                wavePhaseState = wavePhaseState,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 44.dp)
                    .height(44.dp),
            )

            Spacer(Modifier.height(10.dp))

            // Ticking Call Duration Timer (`00:02:37`) with tabular numerals
            Text(
                text = displayTimer,
                style = SolType.Body.copy(
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.8.sp,
                    fontFeatureSettings = "tnum",
                ),
                color = CallInk,
            )

            Spacer(Modifier.height(18.dp))

            // On-Device Real-Time Scam Shield Warning Banner + 1-tap "立即挂断"
            if (!callState.scamAlert.isNullOrBlank()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 22.dp, vertical = 4.dp)
                        .shadow(10.dp, RoundedCornerShape(16.dp), clip = false, ambientColor = DawnTokens.Shadow, spotColor = DawnTokens.Shadow)
                        .clip(RoundedCornerShape(16.dp))
                        .background(CallCoralRed)
                        .padding(start = 13.dp, end = 8.dp, top = 9.dp, bottom = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("⚠", style = SolType.BodyStrong, color = Color.White)
                    Text(
                        callState.scamAlert,
                        style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 16.5.sp, fontWeight = FontWeight.SemiBold),
                        color = Color.White,
                        modifier = Modifier.weight(1f),
                    )
                    if (isCallLive) {
                        Box(
                            Modifier
                                .heightIn(min = 36.dp)
                                .clip(SolShapes.Pill)
                                .background(Color.White)
                                .dawnPressable(
                                    onClick = { app.calls.hangup() },
                                    label = "立即挂断防诈骗",
                                    pressedScale = 0.92f,
                                    strongHaptic = true,
                                )
                                .padding(horizontal = 11.dp, vertical = 7.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(ai.sol.next.i18n.SolLabels.show("立即挂断"), style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Bold), color = CallCoralRed)
                        }
                    }
                }
            }

            // Frosted Porcelain Live Speech Transcript Card (tap to expand multi-turn transcript while live!)
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .dawnGlass(shape = RoundedCornerShape(20.dp), fill = DawnTokens.PearlStrong, elevation = 10.dp)
                    .clickable {
                        if (!isCallLive) {
                            dialTargetError = null
                            dialDialogOpen = true
                        } else if (callState.liveTranscript.size > 1) {
                            transcriptExpanded = !transcriptExpanded
                        }
                    }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (transcriptExpanded && callState.liveTranscript.isNotEmpty()) {
                    callState.liveTranscript.takeLast(5).forEach { line ->
                        val isAi = line.role.equals("assistant", true) || line.role.equals("ai", true)
                        Text(
                            text = "${if (isAi) "AI" else "对方"}：${line.text}",
                            style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 18.5.sp),
                            color = if (isAi) CallRoyalBlue else CallInk,
                        )
                    }
                } else {
                    Row(
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        DawnSpeechWaveBadge(color = CallRoyalBlue, modifier = Modifier.padding(top = 2.dp))
                        Text(
                            text = bubbleText,
                            style = SolType.Body.copy(fontSize = 14.sp, lineHeight = 20.5.sp),
                            color = CallInk,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (isCallLive && callState.liveTranscript.size > 1) {
                    Text(
                        text = if (transcriptExpanded) "收起实时转写 ▲" else "展开全部 ${callState.liveTranscript.size} 条实时转写 ▼",
                        style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                        color = CallRoyalBlue,
                    )
                }
            }

            // Rich 1-Tap AI Outgoing Call Scenario Templates + Active Receptionist Persona Bar (when idle!)
            if (!isCallLive) {
                Spacer(Modifier.height(12.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SolCallPolicy.SCENARIO_TEMPLATES.forEach { tpl ->
                        Box(
                            Modifier
                                .heightIn(min = 36.dp)
                                .clip(SolShapes.Pill)
                                .background(DawnTokens.PearlOpaque)
                                .border(0.75.dp, DawnTokens.Silver, SolShapes.Pill)
                                .dawnPressable(
                                    onClick = {
                                        dialPurpose = tpl.goal
                                        dialQuestions = tpl.questions.joinToString("\n")
                                        dialConstraints = tpl.constraints
                                        dialExtraOpen = tpl.questions.isNotEmpty() || tpl.constraints.isNotBlank()
                                        dialTargetError = null
                                        dialDialogOpen = true
                                    },
                                    pressedScale = 0.94f,
                                )
                                .padding(horizontal = 13.dp, vertical = 7.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(tpl.label, style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium), color = CallInk)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                val activePersona = SolCallPolicy.PERSONA_PRESETS.firstOrNull {
                    callState.config.systemPrompt.isNotBlank() && callState.config.systemPrompt == it.prompt
                }
                Row(
                    Modifier
                        .padding(horizontal = 24.dp)
                        .clip(SolShapes.Pill)
                        .background(DawnTokens.Pearl)
                        .border(0.75.dp, DawnTokens.Silver, SolShapes.Pill)
                        .dawnPressable(onClick = onOpenAdvancedCallSheet, pressedScale = 0.96f)
                        .padding(horizontal = 13.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (callState.config.autoAnswer) DawnTokens.Green else DawnTokens.Ink3),
                    )
                    Text(
                        text = if (callState.config.autoAnswer) {
                            "来电自动代接中 · ${activePersona?.badge ?: "标准助手"}（${callState.config.autoAnswerDelaySeconds}秒）"
                        } else {
                            "来电代接未开启 · 含商务秘书 / 反推销盾 / 会议代接 ›"
                        },
                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                        color = CallInk2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Post-call summary card right after call ends
            if (recentEndedCall != null) {
                Spacer(Modifier.height(10.dp))
                val durSec = ((recentEndedCall.endedAtMs - recentEndedCall.startedAtMs) / 1000L).coerceAtLeast(0L)
                val durLabel = if (durSec >= 60) "${durSec / 60} 分 ${durSec % 60} 秒" else "$durSec 秒"
                val sumLine = recentEndedCall.summary?.conclusion?.takeIf { it.isNotBlank() }
                    ?: recentEndedCall.task?.goal?.takeIf { it.isNotBlank() }
                    ?: recentEndedCall.result.ifBlank { "通话已结束，已生成本地记录" }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp)
                        .dawnGlass(shape = RoundedCornerShape(16.dp), fill = DawnTokens.PearlOpaque, borderColor = DawnTokens.Silver, elevation = 6.dp)
                        .clickable(onClick = onOpenAdvancedCallSheet)
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(DawnTokens.GreenSoft),
                        contentAlignment = Alignment.Center,
                    ) {
                        DawnGlyph(DawnGlyphKind.HISTORY, DawnTokens.Green, 16.dp)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "刚刚通话 · ${recentEndedCall.number ?: "通话记录"} ($durLabel)",
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                            color = CallInk,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(sumLine, style = SolType.Micro.copy(fontSize = 11.5.sp), color = CallInk2, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text(ai.sol.next.i18n.SolLabels.show("详情 ›"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = CallRoyalBlue)
                }
            }

            // 1-Tap Live Whisper Chips + Custom Whisper Input (ONLY during active AI call!)
            if (isCallLive && callState.aiActive) {
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf("放门口", "改约时间", "问价格", "礼貌婉拒", "我自己接").forEach { chip ->
                        Box(
                            Modifier
                                .weight(1f)
                                .heightIn(min = 36.dp)
                                .clip(SolShapes.Pill)
                                .background(DawnTokens.PearlStrong)
                                .border(0.75.dp, DawnTokens.Silver, SolShapes.Pill)
                                .dawnPressable(
                                    onClick = {
                                        if (chip == "我自己接") {
                                            app.calls.takeover()
                                            whisperAck = "已切换为本人接听"
                                        } else {
                                            app.calls.injectLiveWhisper(chip)
                                            whisperAck = "已传话给 AI：「$chip」"
                                        }
                                    },
                                    pressedScale = 0.93f,
                                )
                                .padding(vertical = 7.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(chip, style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium), color = CallInk, maxLines = 1)
                        }
                    }
                }
                Spacer(Modifier.height(7.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DawnTextField(
                        value = customWhisper,
                        onValueChange = { customWhisper = it },
                        label = "输入暗语让 AI 立刻转达给对方…",
                        imeAction = ImeAction.Send,
                        onImeAction = {
                            val txt = customWhisper.trim()
                            if (txt.isNotEmpty()) {
                                customWhisper = ""
                                app.calls.injectLiveWhisper(txt)
                                whisperAck = "已传话：$txt"
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    if (customWhisper.isNotBlank()) {
                        Box(
                            Modifier
                                .heightIn(min = 42.dp)
                                .clip(SolShapes.Pill)
                                .background(CallRoyalBlue)
                                .dawnPressable(
                                    onClick = {
                                        val txt = customWhisper.trim()
                                        if (txt.isNotEmpty()) {
                                            customWhisper = ""
                                            app.calls.injectLiveWhisper(txt)
                                            whisperAck = "已传话：$txt"
                                        }
                                    },
                                    pressedScale = 0.93f,
                                )
                                .padding(horizontal = 13.dp, vertical = 9.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(ai.sol.next.i18n.SolLabels.show("传话"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = Color.White)
                        }
                    }
                }
                AnimatedVisibility(visible = whisperAck != null, enter = fadeIn(), exit = fadeOut()) {
                    Text(
                        text = "✓ ${whisperAck.orEmpty()}",
                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                        color = DawnTokens.Green,
                        modifier = Modifier
                            .padding(top = 6.dp)
                            .clip(SolShapes.Pill)
                            .background(DawnTokens.GreenSoft)
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                    )
                }
            }

            // Toggleable Manual DTMF Keypad during active carrier call
            if (isCallLive) {
                Spacer(Modifier.height(8.dp))
                Box(
                    Modifier
                        .heightIn(min = 34.dp)
                        .clip(SolShapes.Pill)
                        .background(if (dtmfOpen) CallRoyalBlue else DawnTokens.PearlOpaque)
                        .border(0.75.dp, DawnTokens.Silver, SolShapes.Pill)
                        .dawnPressable(onClick = { dtmfOpen = !dtmfOpen }, pressedScale = 0.94f)
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (dtmfOpen) "收起拨号盘" else "拨号盘 (按键 0-9*#)",
                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                        color = if (dtmfOpen) Color.White else CallInk2,
                    )
                }
                AnimatedVisibility(visible = dtmfOpen, enter = fadeIn(), exit = fadeOut()) {
                    DawnDtmfKeypad(
                        onDigit = { digit ->
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            app.calls.sendManualDtmf(digit)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 36.dp, vertical = 8.dp),
                    )
                }
            }

            Spacer(Modifier.weight(1f))

            // Bottom 3-Button Symmetrical Call Bar: [ 静音 ] [ 结束/拨打 ] [ 扬声器 ]
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 42.dp, vertical = 22.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Left: Mute (`静音`) — strictly disabled when idle so global mic is never muted!
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.alpha(if (isCallLive) 1f else 0.38f),
                ) {
                    Box(
                        Modifier
                            .size(60.dp)
                            .clip(CircleShape)
                            .background(if (muted && isCallLive) CallRoyalBlue else Color(0xFFE2E6EE))
                            .dawnPressable(
                                onClick = {
                                    muted = !muted
                                    runCatching { audioMgr?.isMicrophoneMute = muted }
                                },
                                enabled = isCallLive,
                                label = "静音",
                                pressedScale = 0.88f,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        DawnMuteMicIcon(color = if (muted && isCallLive) Color.White else CallInk)
                    }
                    Text(ai.sol.next.i18n.SolLabels.show("静音"), style = SolType.Micro.copy(fontSize = 12.5.sp), color = CallInk2)
                }

                // Center: Hangup (`结束`, red) when live, or Launch AI Call (`拨打`, green) when idle
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        Modifier
                            .size(64.dp)
                            .shadow(10.dp, CircleShape, clip = false, ambientColor = DawnTokens.Shadow, spotColor = DawnTokens.Shadow)
                            .clip(CircleShape)
                            .background(if (isCallLive) CallCoralRed else DawnTokens.Green)
                            .dawnPressable(
                                onClick = {
                                    if (isCallLive) {
                                        app.calls.hangup()
                                    } else {
                                        dialTargetError = null
                                        dialDialogOpen = true
                                    }
                                },
                                label = if (isCallLive) "结束通话" else "拨打 AI 电话",
                                pressedScale = 0.88f,
                                strongHaptic = true,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (isCallLive) {
                            DawnHangupIcon(color = Color.White)
                        } else {
                            DawnGlyph(DawnGlyphKind.CALL, Color.White, 26.dp)
                        }
                    }
                    Text(
                        text = if (isCallLive) "结束" else "拨打",
                        style = SolType.Micro.copy(fontSize = 12.5.sp),
                        color = CallInk2,
                    )
                }

                // Right: Speaker (`扬声器`) — disabled when idle
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.alpha(if (isCallLive) 1f else 0.38f),
                ) {
                    val speakerOn = callState.speakerOn && isCallLive
                    Box(
                        Modifier
                            .size(60.dp)
                            .clip(CircleShape)
                            .background(if (speakerOn) CallRoyalBlue else Color(0xFFE2E6EE))
                            .dawnPressable(
                                onClick = { app.calls.toggleSpeakerphone() },
                                enabled = isCallLive,
                                label = "扬声器",
                                pressedScale = 0.88f,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        DawnSpeakerIcon(color = if (speakerOn) Color.White else CallInk)
                    }
                    Text(ai.sol.next.i18n.SolLabels.show("扬声器"), style = SolType.Micro.copy(fontSize = 12.5.sp), color = CallInk2)
                }
            }
        }
    }

    if (dialDialogOpen) {
        fun tryDial() {
            val target = dialTarget.trim()
            if (target.isEmpty()) {
                dialTargetError = "请先填写联系人姓名或电话号码"
                return
            }
            val purpose = dialPurpose.trim()
            val qs = dialQuestions.lineSequence().map(String::trim).filter(String::isNotEmpty).take(8).toList()
            val cs = dialConstraints.trim()
            dialTargetError = null
            dialDialogOpen = false
            scope.launch {
                val brief = purpose.takeIf { it.isNotEmpty() }?.let {
                    CallTaskBrief(goal = it, questions = qs, constraints = cs)
                }
                dialFeedback = app.calls.dial(number = target, simId = selectedSimId, taskBrief = brief)
            }
        }

        DawnDialog(
            title = "让 AI 代你打电话",
            subtitle = "通过无线调试 Shell 高清直通运营商音频，全程代聊",
            leading = {
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(DawnTokens.GreenSoft),
                    contentAlignment = Alignment.Center,
                ) { DawnGlyph(DawnGlyphKind.CALL, DawnTokens.Green, 20.dp) }
            },
            onDismiss = { dialDialogOpen = false },
            confirmText = ai.sol.next.i18n.SolLabels.show("开始拨打"),
            onConfirm = ::tryDial,
        ) {
            if (!callState.phonePermissionsGranted) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(DawnTokens.GoldSoft)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        ai.sol.next.i18n.SolLabels.show("需要先开启系统电话权限才能发起拨打"),
                        style = SolType.Micro.copy(fontSize = 12.sp),
                        color = DawnTokens.Ink,
                        modifier = Modifier.weight(1f),
                    )
                    Box(
                        Modifier
                            .clip(SolShapes.Pill)
                            .background(CallRoyalBlue)
                            .dawnPressable(onClick = onRequestCallPermissions, pressedScale = 0.94f)
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("去开启"), style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = Color.White)
                    }
                }
            } else if (!callState.helperConnected) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(DawnTokens.BlueSoft)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        if (wirelessState.paired) "Shell 助手离线，点右侧一键连接后再拨打" else "请先开启无线调试配对 Shell 助手（直通高清通话音频）",
                        style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.sp),
                        color = DawnTokens.Ink,
                        modifier = Modifier.weight(1f),
                    )
                    Box(
                        Modifier
                            .clip(SolShapes.Pill)
                            .background(CallRoyalBlue)
                            .dawnPressable(
                                onClick = {
                                    if (wirelessState.paired) {
                                        scope.launch { dialFeedback = app.calls.quickConnectShellAndPrepare() }
                                    } else {
                                        dialDialogOpen = false
                                        startPairing()
                                    }
                                },
                                pressedScale = 0.94f,
                            )
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Text(
                            if (wirelessState.paired) "一键连接" else "去配对",
                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                            color = Color.White,
                        )
                    }
                }
            }
            if (callState.sims.size > 1) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    callState.sims.forEach { sim ->
                        val active = selectedSimId == sim.id
                        Box(
                            Modifier
                                .clip(SolShapes.Pill)
                                .background(if (active) CallRoyalBlue else Color(0xFFF1F4F8))
                                .dawnPressable(onClick = { selectedSimId = sim.id }, pressedScale = 0.94f)
                                .padding(horizontal = 11.dp, vertical = 6.dp),
                        ) {
                            Text(
                                sim.label,
                                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                color = if (active) Color.White else CallInk2,
                            )
                        }
                    }
                }
            }
            val contactsPermGranted = remember(callState.phonePermissionsGranted, dialDialogOpen) {
                context.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            }
            var matchedContacts by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
            LaunchedEffect(dialTarget, contactsPermGranted) {
                if (!contactsPermGranted) {
                    matchedContacts = emptyList()
                    return@LaunchedEffect
                }
                val query = dialTarget
                if (query.isNotBlank()) {
                    delay(180L)
                }
                matchedContacts = withContext(Dispatchers.IO) {
                    runCatching { app.calls.searchContacts(query, limit = 6) }.getOrDefault(emptyList())
                }
            }
            DawnTextField(
                value = dialTarget,
                onValueChange = {
                    dialTarget = it
                    if (dialTargetError != null && it.isNotBlank()) dialTargetError = null
                },
                label = "联系人姓名或电话号码（支持 10086 等客服号）",
                keyboardType = KeyboardType.Phone,
                imeAction = ImeAction.Next,
                errorText = dialTargetError,
            )
            if (matchedContacts.isNotEmpty()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    matchedContacts.forEach { (name, num) ->
                        Box(
                            Modifier
                                .clip(SolShapes.Pill)
                                .background(DawnTokens.BlueSoft)
                                .dawnPressable(
                                    onClick = {
                                        dialTarget = num
                                        dialTargetError = null
                                    },
                                    pressedScale = 0.94f,
                                )
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        ) {
                            Text(
                                "$name · ${num.takeLast(4)}",
                                style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"),
                                color = CallRoyalBlue,
                            )
                        }
                    }
                }
            }
            // 1-tap quick call scenario presets
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("预订餐位", "快递放门口", "客服转人工", "确认时间").forEach { preset ->
                    Box(
                        Modifier
                            .clip(SolShapes.Pill)
                            .background(Color(0xFFF1F4F9))
                            .dawnPressable(
                                onClick = {
                                    dialPurpose = when (preset) {
                                        "预订餐位" -> "预订今晚 7 点 2 人位，确认是否需要排队"
                                        "快递放门口" -> "告知快递员把包裹放家门口或丰巢柜即可"
                                        "客服转人工" -> "帮我按语音菜单转人工客服并说明问题"
                                        else -> "核实并确认预约的具体时间与地点"
                                    }
                                },
                                pressedScale = 0.94f,
                            )
                            .padding(horizontal = 9.dp, vertical = 5.dp),
                    ) {
                        Text(preset, style = SolType.Micro.copy(fontSize = 11.sp), color = CallInk2)
                    }
                }
            }
            DawnTextField(
                value = dialPurpose,
                onValueChange = { dialPurpose = it },
                label = "要沟通的目标（如：预订周五晚 7 点两人位）",
                singleLine = false,
                maxLines = 3,
                imeAction = ImeAction.Done,
                onImeAction = ::tryDial,
            )
            Text(
                text = if (dialExtraOpen) "收起必问事项与边界 ▲" else "+ 添加必问事项与授权边界（可选）",
                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                color = CallRoyalBlue,
                modifier = Modifier.clickable { dialExtraOpen = !dialExtraOpen },
            )
            if (dialExtraOpen) {
                DawnTextField(
                    value = dialQuestions,
                    onValueChange = { dialQuestions = it },
                    label = "必问事项（每行 1 项，如：是否有包间）",
                    singleLine = false,
                    maxLines = 3,
                )
                DawnTextField(
                    value = dialConstraints,
                    onValueChange = { dialConstraints = it },
                    label = "授权边界（如：不提前付定金，超过 300 元先问我）",
                    singleLine = false,
                    maxLines = 2,
                )
            }
        }
    }
}

@Composable
private fun CallStatusChip(label: String, ok: Boolean) {
    Box(
        Modifier
            .clip(SolShapes.Pill)
            .background(if (ok) DawnTokens.GreenSoft else Color(0xFFF1F4F8))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(
            text = if (ok) "$label ✓" else label,
            style = SolType.Micro.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
            color = if (ok) DawnTokens.Green else DawnTokens.Ink3,
        )
    }
}

@Composable
private fun DawnDtmfKeypad(
    onDigit: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val rows = listOf(
        listOf("1", "2", "3"),
        listOf("4", "5", "6"),
        listOf("7", "8", "9"),
        listOf("*", "0", "#"),
    )
    Column(
        modifier
            .dawnGlass(shape = RoundedCornerShape(18.dp), fill = DawnTokens.PearlOpaque, borderColor = DawnTokens.Silver, elevation = 8.dp)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        rows.forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { digit ->
                    Box(
                        Modifier
                            .weight(1f)
                            .height(42.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFFF3F6FB))
                            .dawnPressable(onClick = { onDigit(digit) }, pressedScale = 0.9f)
                            .padding(vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = digit,
                            style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                            color = CallInk,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DawnCallHeroOrb(
    isCallLive: Boolean,
    wavePhaseState: State<Float>,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(164.dp)
            .clip(CircleShape)
            .dawnPressable(
                onClick = onClick,
                label = if (isCallLive) "让 AI 接管通话" else "发起 AI 通话",
                pressedScale = 0.93f,
                strongHaptic = true,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val wavePhase = wavePhaseState.value
            val c = Offset(size.width / 2f, size.height / 2f)
            val orbR = size.minDimension * 0.35f
            val pulse = if (isCallLive) 1f + 0.06f * sin(wavePhase) else 1f

            drawCircle(
                brush = Brush.radialGradient(
                    0.0f to Color(0xFFFFF5DB).copy(alpha = 0.85f),
                    0.55f to Color(0xFFFCE7BE).copy(alpha = 0.42f),
                    1.0f to Color.Transparent,
                    center = c,
                    radius = orbR * 1.62f * pulse,
                ),
                radius = orbR * 1.62f * pulse,
                center = c,
            )
            drawCircle(
                brush = Brush.radialGradient(
                    0.0f to Color(0xFFACB6CA),
                    0.72f to Color(0xFFC1C9D8),
                    0.94f to Color(0xFFEAE8EC),
                    1.0f to Color(0xFFFFF8E8),
                    center = Offset(c.x, c.y - orbR * 0.14f),
                    radius = orbR * 1.08f,
                ),
                radius = orbR,
                center = c,
            )
            drawCircle(
                brush = Brush.sweepGradient(
                    0.0f to Color(0xCCFFFFFF),
                    0.25f to Color(0xFFFFF5D9),
                    0.50f to Color(0xEEFFFFFF),
                    0.75f to Color(0xFFFFEBC2),
                    1.0f to Color(0xCCFFFFFF),
                    center = c,
                ),
                radius = orbR,
                center = c,
                style = Stroke(width = 2.6.dp.toPx()),
            )

            val hs = orbR * 0.42f
            val phonePath = Path().apply {
                moveTo(c.x - hs * 0.78f, c.y - hs * 0.62f)
                quadraticTo(c.x - hs * 0.96f, c.y - hs * 0.12f, c.x - hs * 0.38f, c.y + hs * 0.44f)
                quadraticTo(c.x + hs * 0.16f, c.y + hs * 0.96f, c.x + hs * 0.66f, c.y + hs * 0.78f)
                lineTo(c.x + hs * 0.82f, c.y + hs * 0.48f)
                quadraticTo(c.x + hs * 0.88f, c.y + hs * 0.34f, c.x + hs * 0.72f, c.y + hs * 0.24f)
                lineTo(c.x + hs * 0.44f, c.y + hs * 0.10f)
                quadraticTo(c.x + hs * 0.30f, c.y + hs * 0.04f, c.x + hs * 0.20f, c.y + hs * 0.16f)
                lineTo(c.x + hs * 0.08f, c.y + hs * 0.26f)
                quadraticTo(c.x - hs * 0.14f, c.y + hs * 0.12f, c.x - hs * 0.26f, c.y - hs * 0.08f)
                lineTo(c.x - hs * 0.16f, c.y - hs * 0.20f)
                quadraticTo(c.x - hs * 0.05f, c.y - hs * 0.32f, c.x - hs * 0.12f, c.y - hs * 0.46f)
                lineTo(c.x - hs * 0.26f, c.y - hs * 0.74f)
                quadraticTo(c.x - hs * 0.36f, c.y - hs * 0.88f, c.x - hs * 0.50f, c.y - hs * 0.80f)
                close()
            }
            drawPath(phonePath, color = Color.White.copy(alpha = 0.96f))
        }
    }
}

@Composable
private fun DawnCallSpectrum(
    isCallLive: Boolean,
    wavePhaseState: State<Float>,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) {
        val wavePhase = wavePhaseState.value
        val barCount = 35
        val barW = 2.dp.toPx()
        val step = size.width / barCount
        val midY = size.height * 0.5f
        val midIdx = (barCount - 1) / 2f
        for (i in 0 until barCount) {
            val dist = abs(i - midIdx) / midIdx
            val envelope = ((1f - dist * dist) * (1f - dist * 0.35f)).coerceAtLeast(0.06f)
            val harmonic = if (isCallLive) {
                0.45f + 0.55f * ((sin(wavePhase * 2.2f + i * 0.55f) + 1f) * 0.5f)
            } else {
                0.48f + 0.38f * ((sin(i * 1.15f + 0.4f) + 1f) * 0.5f)
            }
            val h = (size.height * envelope * harmonic).coerceIn(3.dp.toPx(), size.height * 0.94f)
            val x = i * step + (step - barW) / 2f
            drawRoundRect(
                color = Color(0xFF4B5566).copy(alpha = (0.35f + envelope * 0.55f).coerceIn(0.28f, 0.88f)),
                topLeft = Offset(x, midY - h / 2f),
                size = Size(barW, h),
                cornerRadius = CornerRadius(barW / 2f, barW / 2f),
            )
        }
    }
}

@Composable
private fun DawnSpeechWaveBadge(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(18.dp)) {
        val c = Offset(size.width / 2f, size.height / 2f)
        drawCircle(color, radius = 2.dp.toPx(), center = c)
        val stroke = 1.5.dp.toPx()
        drawArc(color.copy(alpha = 0.85f), -42f, 84f, false, Offset(c.x - 5.dp.toPx(), c.y - 5.dp.toPx()), Size(10.dp.toPx(), 10.dp.toPx()), style = Stroke(stroke, cap = StrokeCap.Round))
        drawArc(color.copy(alpha = 0.85f), 138f, 84f, false, Offset(c.x - 5.dp.toPx(), c.y - 5.dp.toPx()), Size(10.dp.toPx(), 10.dp.toPx()), style = Stroke(stroke, cap = StrokeCap.Round))
        drawArc(color.copy(alpha = 0.45f), -45f, 90f, false, Offset(c.x - 8.dp.toPx(), c.y - 8.dp.toPx()), Size(16.dp.toPx(), 16.dp.toPx()), style = Stroke(stroke, cap = StrokeCap.Round))
        drawArc(color.copy(alpha = 0.45f), 135f, 90f, false, Offset(c.x - 8.dp.toPx(), c.y - 8.dp.toPx()), Size(16.dp.toPx(), 16.dp.toPx()), style = Stroke(stroke, cap = StrokeCap.Round))
    }
}

@Composable
private fun DawnMuteMicIcon(color: Color) {
    Canvas(Modifier.size(22.dp)) {
        val stroke = 1.7.dp.toPx()
        val cx = size.width * 0.5f
        drawRoundRect(color, Offset(cx - 3.6.dp.toPx(), 3.dp.toPx()), Size(7.2.dp.toPx(), 10.dp.toPx()), CornerRadius(3.6.dp.toPx(), 3.6.dp.toPx()), style = Stroke(stroke))
        drawArc(color, 0f, 180f, false, Offset(cx - 6.8.dp.toPx(), 6.5.dp.toPx()), Size(13.6.dp.toPx(), 10.dp.toPx()), style = Stroke(stroke, cap = StrokeCap.Round))
        drawLine(color, Offset(cx, 16.5.dp.toPx()), Offset(cx, 20.dp.toPx()), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(3.5.dp.toPx(), 3.5.dp.toPx()), Offset(18.5.dp.toPx(), 18.5.dp.toPx()), strokeWidth = stroke, cap = StrokeCap.Round)
    }
}

@Composable
private fun DawnHangupIcon(color: Color) {
    Canvas(Modifier.size(26.dp)) {
        val cy = size.height * 0.56f
        val path = Path().apply {
            moveTo(size.width * 0.12f, cy + 2.dp.toPx())
            quadraticTo(size.width * 0.5f, cy - 8.dp.toPx(), size.width * 0.88f, cy + 2.dp.toPx())
        }
        drawPath(path, color = color, style = Stroke(width = 4.4.dp.toPx(), cap = StrokeCap.Round))
    }
}

@Composable
private fun DawnSpeakerIcon(color: Color) {
    Canvas(Modifier.size(22.dp)) {
        val stroke = 1.7.dp.toPx()
        val body = Path().apply {
            moveTo(3.dp.toPx(), 8.5.dp.toPx())
            lineTo(7.dp.toPx(), 8.5.dp.toPx())
            lineTo(12.dp.toPx(), 4.5.dp.toPx())
            lineTo(12.dp.toPx(), 17.5.dp.toPx())
            lineTo(7.dp.toPx(), 13.5.dp.toPx())
            lineTo(3.dp.toPx(), 13.5.dp.toPx())
            close()
        }
        drawPath(body, color = color, style = Stroke(stroke, cap = StrokeCap.Round))
        drawArc(color, -40f, 80f, false, Offset(11.dp.toPx(), 7.dp.toPx()), Size(6.dp.toPx(), 8.dp.toPx()), style = Stroke(stroke, cap = StrokeCap.Round))
        drawArc(color, -45f, 90f, false, Offset(12.dp.toPx(), 4.5.dp.toPx()), Size(8.5.dp.toPx(), 13.dp.toPx()), style = Stroke(stroke, cap = StrokeCap.Round))
    }
}

/**
 * Screen 3 `记录/设置` → 100% opaque porcelain Call History, Auto-Answer Rules, Voice & Shell Pipeline Diagnostics sheet.
 */
@Composable
fun SolDawnCallHistorySheet(
    visible: Boolean,
    app: SolNextApp,
    callState: SolCallRuntimeState,
    onDismiss: () -> Unit,
    onOpenPermissions: () -> Unit,
    onRequestCallPermissions: () -> Unit = onOpenPermissions,
    onStartWirelessPairing: (() -> Unit)? = null,
) {
    val history by app.calls.history.state.collectAsState()
    val wirelessState by app.wirelessAdb.state.collectAsState()
    val liveCallState by app.calls.state.collectAsState()
    val effectiveCallState = liveCallState
    val scope = rememberCoroutineScope()
    var activeSection by remember { mutableStateOf(0) } // 0 = 通话记录, 1 = 代接与音色设置
    var expandedId by remember { mutableStateOf<String?>(null) }
    var diagMessage by remember { mutableStateOf<String?>(null) }
    var showAllWhitelist by remember { mutableStateOf(false) }
    var showAllBypass by remember { mutableStateOf(false) }
    var greetingDraft by remember(effectiveCallState.config.greeting) { mutableStateOf(effectiveCallState.config.greeting) }
    var whitelistInput by remember { mutableStateOf("") }
    var bypassInput by remember { mutableStateOf("") }
    var customKeyOpen by remember { mutableStateOf(false) }
    var customProtocol by remember(effectiveCallState.config.voiceProtocol) { mutableStateOf(effectiveCallState.config.voiceProtocol) }
    var customApiKey by remember { mutableStateOf("") }
    val context = LocalContext.current
    val startPairing = onStartWirelessPairing ?: { app.wirelessAdb.startAutoPairingAndOpenSettings(context) }
    val cfg = effectiveCallState.config
    val pauseRemainingMin = remember(cfg.autoAnswerPausedUntilMs, visible) {
        (SolCallPolicy.autoAnswerPauseRemainingMs(cfg, System.currentTimeMillis()) / 60_000L).toInt()
    }

    DawnBottomSheet(visible = visible, onDismiss = onDismiss) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(DawnTokens.GreenSoft),
                contentAlignment = Alignment.Center,
            ) {
                DawnGlyph(DawnGlyphKind.HISTORY, DawnTokens.Green, 18.dp)
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(ai.sol.next.i18n.SolLabels.show("AI 通话记录与设置"), style = SolType.Title.copy(fontSize = 17.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Ink)
                Text(ai.sol.next.i18n.SolLabels.show("Shell 高清内录 · 所有记录仅加密存本机"), style = SolType.Micro.copy(fontSize = 11.5.sp), color = DawnTokens.Ink3)
            }
            Box(
                Modifier
                    .heightIn(min = 38.dp)
                    .clip(SolShapes.Pill)
                    .background(DawnTokens.BlueSoft)
                    .dawnPressable(onClick = onDismiss, label = "完成", pressedScale = 0.92f)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(ai.sol.next.i18n.SolLabels.show("完成"), style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Blue)
            }
        }

        // Segmented pill switcher: 通话记录 | 代接与音色设置
        Row(
            Modifier
                .fillMaxWidth()
                .clip(SolShapes.Pill)
                .background(Color(0xFFEDF1F7))
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            listOf("通话记录 (${history.size})", "代接与高清设置").forEachIndexed { idx, label ->
                val selected = activeSection == idx
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = 36.dp)
                        .clip(SolShapes.Pill)
                        .background(if (selected) Color.White else Color.Transparent)
                        .dawnPressable(onClick = { activeSection = idx }, pressedScale = 0.96f)
                        .padding(vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = SolType.Micro.copy(
                            fontSize = 12.5.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            fontFeatureSettings = "tnum",
                        ),
                        color = if (selected) DawnTokens.Ink else DawnTokens.Ink2,
                    )
                }
            }
        }

        // Sheet-level feedback banner so actions on BOTH Tab 0 (copy/save/retry) and Tab 1 show immediate feedback.
        if (!diagMessage.isNullOrBlank()) {
            val msg = diagMessage!!
            val isErr = msg.startsWith("✗") || msg.contains("失败") || msg.contains("缺少")
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (isErr) DawnTokens.RedSoft else DawnTokens.GreenSoft)
                    .border(
                        0.75.dp,
                        if (isErr) DawnTokens.Red.copy(alpha = 0.35f) else DawnTokens.Green.copy(alpha = 0.35f),
                        RoundedCornerShape(14.dp),
                    )
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = msg,
                    style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 16.5.sp, fontWeight = FontWeight.Medium),
                    color = if (isErr) DawnTokens.Red else DawnTokens.Ink,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = ai.sol.next.i18n.SolLabels.show("关闭"),
                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                    color = DawnTokens.Ink2,
                    modifier = Modifier.clickable { diagMessage = null },
                )
            }
        }

        if (activeSection == 0) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color.White)
                    .border(0.85.dp, DawnTokens.Silver, RoundedCornerShape(18.dp)),
            ) {
                CallSheetSwitchRow(
                    title = "来电 AI 自动代接",
                    sub = when {
                        !cfg.autoAnswer -> "开启后，AI 会礼貌接听并为你记录要点"
                        !effectiveCallState.autoAnswerBlockedReason.isNullOrBlank() -> effectiveCallState.autoAnswerBlockedReason!!
                        pauseRemainingMin > 0 -> "已暂停自动代接（剩余约 $pauseRemainingMin 分钟）"
                        else -> "已开启 · 来电 ${cfg.autoAnswerDelaySeconds} 秒后由 AI 接听"
                    },
                    subWarn = cfg.autoAnswer && !effectiveCallState.autoAnswerBlockedReason.isNullOrBlank(),
                    checked = cfg.autoAnswer,
                    onChange = { on ->
                        if (on) app.calls.settings.setEnabled(true)
                        app.calls.settings.setAutoAnswer(on)
                        app.calls.refreshReadiness(probeShellAudio = false)
                    },
                )
                Box(Modifier.fillMaxWidth().padding(start = 16.dp).height(0.6.dp).background(DawnTokens.Divider))
                CallSheetSwitchRow(
                    title = "通话结束自动总结",
                    sub = "挂断后自动提炼结论、要点与待办事项",
                    checked = cfg.summaryEnabled,
                    onChange = { app.calls.settings.setSummaryEnabled(it) },
                )
            }

            if (history.isEmpty()) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color.White)
                        .border(0.85.dp, DawnTokens.Silver, RoundedCornerShape(18.dp))
                        .padding(vertical = 26.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DawnGlyph(DawnGlyphKind.CALL, DawnTokens.Ink3, 24.dp)
                    Text(ai.sol.next.i18n.SolLabels.show("还没有通话记录"), style = SolType.BodyStrong.copy(fontSize = 14.sp), color = DawnTokens.Ink2)
                    Text(ai.sol.next.i18n.SolLabels.show("在 AI 通话页轻点电话按钮，让 AI 代你拨打"), style = SolType.Micro.copy(fontSize = 11.5.sp), color = DawnTokens.Ink3)
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 340.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(history, key = { it.id }) { rec ->
                        CallHistoryRow(
                            rec = rec,
                            expanded = expandedId == rec.id,
                            onToggle = { expandedId = if (expandedId == rec.id) null else rec.id },
                            onRedial = {
                                val num = rec.number?.takeIf { it.isNotBlank() } ?: return@CallHistoryRow
                                onDismiss()
                                scope.launch { app.calls.dial(number = num, taskBrief = rec.task) }
                            },
                            onCopyBrief = {
                                val text = SolCallPolicy.formatRecordForShare(rec)
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                cm?.setPrimaryClip(android.content.ClipData.newPlainText("sol_call_brief", text))
                                diagMessage = "✓ 已复制通话纪要到剪贴板"
                            },
                            onSaveMemory = {
                                val key = "通话·${rec.number ?: "记录"}"
                                val valText = rec.summary?.conclusion?.takeIf { it.isNotBlank() } ?: rec.result
                                runCatching { app.personalTwin.addUserFact("通话纪要", key, valText) }
                                diagMessage = "✓ 已将通话要点存入个人 AI 记忆"
                            },
                            onRetrySummary = {
                                scope.launch { diagMessage = app.calls.retrySummary(rec.id) }
                            },
                            onDelete = { scope.launch { app.calls.history.delete(rec.id) } },
                        )
                    }
                }
            }
        } else {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 430.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 1. Shell Carrier Pipeline Diagnostics & 1-Tap Setup
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.White)
                        .border(0.85.dp, DawnTokens.Silver, RoundedCornerShape(16.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("Shell 高清通话全链路"), style = SolType.BodyStrong.copy(fontSize = 14.sp), color = DawnTokens.Ink)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CallStatusChip("电话权限", effectiveCallState.phonePermissionsGranted)
                        CallStatusChip("Shell助手", effectiveCallState.helperConnected)
                        CallStatusChip("电话伴侣", effectiveCallState.telecomReady)
                        CallStatusChip("高清音频", effectiveCallState.audioProbe.ready)
                    }
                    Text(
                        text = diagMessage ?: effectiveCallState.voiceTestStatus ?: effectiveCallState.audioProbe.reason,
                        style = SolType.Micro.copy(fontSize = 11.5.sp, lineHeight = 16.5.sp),
                        color = DawnTokens.Ink2,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(
                            Modifier
                                .weight(1f)
                                .heightIn(min = 38.dp)
                                .clip(SolShapes.Pill)
                                .background(DawnTokens.Blue)
                                .dawnPressable(
                                    onClick = {
                                        if (!effectiveCallState.phonePermissionsGranted) {
                                            onRequestCallPermissions()
                                        } else if (!effectiveCallState.helperConnected && !wirelessState.paired) {
                                            onDismiss()
                                            startPairing()
                                        } else {
                                            scope.launch { diagMessage = app.calls.runFullSetupCheck() }
                                        }
                                    },
                                    enabled = !effectiveCallState.setupBusy,
                                    pressedScale = 0.95f,
                                )
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = when {
                                    effectiveCallState.setupBusy -> "体检中…"
                                    !effectiveCallState.phonePermissionsGranted -> "授予电话权限"
                                    !effectiveCallState.helperConnected && !wirelessState.paired -> "开启无线调试配对"
                                    else -> "一键全链路就绪"
                                },
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                color = Color.White,
                            )
                        }
                        Box(
                            Modifier
                                .heightIn(min = 38.dp)
                                .clip(SolShapes.Pill)
                                .background(DawnTokens.BlueSoft)
                                .dawnPressable(
                                    onClick = { scope.launch { diagMessage = app.calls.testVoiceConnection().second } },
                                    enabled = !effectiveCallState.voiceTestBusy,
                                    pressedScale = 0.95f,
                                )
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                if (effectiveCallState.voiceTestBusy) "测试中…" else "测试语音",
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                color = DawnTokens.Blue,
                            )
                        }
                    }
                }

                // 2. Incoming Auto-Answer Rules
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.White)
                        .border(0.85.dp, DawnTokens.Silver, RoundedCornerShape(16.dp)),
                ) {
                    CallSheetSwitchRow(
                        title = "允许代接所有陌生/普通来电",
                        sub = if (cfg.allowAllIncoming) "所有非跳过名单来电均可自动代接" else "关闭后仅代接下方白名单号码",
                        checked = cfg.allowAllIncoming,
                        onChange = { app.calls.settings.setAllowAllIncoming(it) },
                    )
                    Box(Modifier.fillMaxWidth().padding(start = 16.dp).height(0.6.dp).background(DawnTokens.Divider))
                    CallSheetSwitchRow(
                        title = "锁屏常驻守护服务",
                        sub = "减少锁屏/后台杀进程导致的漏接",
                        checked = cfg.backgroundStandbyEnabled,
                        onChange = { app.calls.settings.setBackgroundStandbyEnabled(it) },
                    )
                    if (cfg.autoAnswer) {
                        Box(Modifier.fillMaxWidth().padding(start = 16.dp).height(0.6.dp).background(DawnTokens.Divider))
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = if (pauseRemainingMin > 0) "已暂停（剩 $pauseRemainingMin 分）" else "临时暂停代接",
                                style = SolType.Micro.copy(fontSize = 12.sp),
                                color = DawnTokens.Ink2,
                                modifier = Modifier.weight(1f),
                            )
                            if (pauseRemainingMin > 0) {
                                Box(
                                    Modifier
                                        .clip(SolShapes.Pill)
                                        .background(DawnTokens.GreenSoft)
                                        .dawnPressable(onClick = { diagMessage = app.calls.resumeAutoAnswer() }, pressedScale = 0.94f)
                                        .padding(horizontal = 11.dp, vertical = 6.dp),
                                ) {
                                    Text(ai.sol.next.i18n.SolLabels.show("立即恢复"), style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Green)
                                }
                            } else {
                                listOf(30 to "30分钟", 120 to "2小时").forEach { (mins, lbl) ->
                                    Box(
                                        Modifier
                                            .clip(SolShapes.Pill)
                                            .background(Color(0xFFF1F4F8))
                                            .dawnPressable(onClick = { diagMessage = app.calls.pauseAutoAnswer(mins) }, pressedScale = 0.94f)
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                    ) {
                                        Text("暂停$lbl", style = SolType.Micro.copy(fontSize = 11.5.sp), color = DawnTokens.Ink2)
                                    }
                                }
                            }
                        }
                    }
                }

                // 3. Delay / Duration / Audio Path / Voice Speaker selectors
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.White)
                        .border(0.85.dp, DawnTokens.Silver, RoundedCornerShape(16.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // 1-Tap Incoming AI Receptionist Persona Presets
                    Text(ai.sol.next.i18n.SolLabels.show("AI 接听人设与风格"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Ink2)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SolCallPolicy.PERSONA_PRESETS.chunked(2).forEach { pair ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                pair.forEach { preset ->
                                    val sel = cfg.systemPrompt == preset.prompt
                                    Box(
                                        Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(if (sel) DawnTokens.GreenSoft else Color(0xFFF3F6FA))
                                            .border(0.75.dp, if (sel) DawnTokens.Green else Color.Transparent, RoundedCornerShape(12.dp))
                                            .dawnPressable(
                                                onClick = {
                                                    app.calls.settings.setSystemPrompt(preset.prompt)
                                                    app.calls.settings.setGreeting(preset.greeting)
                                                    greetingDraft = preset.greeting
                                                    diagMessage = "✓ 已切换为「${preset.name}」人设与开场白"
                                                },
                                                pressedScale = 0.95f,
                                            )
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                    ) {
                                        Text(
                                            preset.name,
                                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal),
                                            color = if (sel) DawnTokens.Green else DawnTokens.Ink2,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Text(ai.sol.next.i18n.SolLabels.show("自动代接等待秒数"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Ink2)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(3, 5, 8, 12).forEach { sec ->
                            val sel = cfg.autoAnswerDelaySeconds == sec
                            Box(
                                Modifier
                                    .weight(1f)
                                    .clip(SolShapes.Pill)
                                    .background(if (sel) DawnTokens.Blue else Color(0xFFF1F4F8))
                                    .dawnPressable(onClick = { app.calls.settings.setAutoAnswerDelaySeconds(sec) }, pressedScale = 0.94f)
                                    .padding(vertical = 7.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("${sec}秒", style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"), color = if (sel) Color.White else DawnTokens.Ink2)
                            }
                        }
                    }

                    Text(ai.sol.next.i18n.SolLabels.show("单通最长时长"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Ink2)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(120 to "2 分钟", 300 to "5 分钟", 600 to "10 分钟").forEach { (sec, lbl) ->
                            val sel = cfg.maxCallSeconds == sec
                            Box(
                                Modifier
                                    .weight(1f)
                                    .clip(SolShapes.Pill)
                                    .background(if (sel) DawnTokens.Blue else Color(0xFFF1F4F8))
                                    .dawnPressable(onClick = { app.calls.settings.setMaxCallSeconds(sec) }, pressedScale = 0.94f)
                                    .padding(vertical = 7.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(lbl, style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = if (sel) Color.White else DawnTokens.Ink2)
                            }
                        }
                    }

                    Text(ai.sol.next.i18n.SolLabels.show("Shell 运营商音频通路"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Ink2)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            CallAudioMode.AUTO to "智能自动",
                            CallAudioMode.DIRECT to "Direct直通",
                            CallAudioMode.REDIRECT to "Redirect",
                        ).forEach { (mode, lbl) ->
                            val sel = cfg.audioMode == mode
                            Box(
                                Modifier
                                    .weight(1f)
                                    .clip(SolShapes.Pill)
                                    .background(if (sel) DawnTokens.Blue else Color(0xFFF1F4F8))
                                    .dawnPressable(
                                        onClick = {
                                            app.calls.settings.setAudioMode(mode)
                                            scope.launch { app.calls.probeAudio() }
                                        },
                                        pressedScale = 0.94f,
                                    )
                                    .padding(vertical = 7.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(lbl, style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = if (sel) Color.White else DawnTokens.Ink2)
                            }
                        }
                    }

                    val speakers = if (cfg.voiceProtocol == CallVoiceProtocol.OPENAI_REALTIME) {
                        SolCallPolicy.OPENAI_SPEAKERS
                    } else {
                        SolCallPolicy.VOLC_SPEAKERS
                    }
                    Text(ai.sol.next.i18n.SolLabels.show("AI 电话音色"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Ink2)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        speakers.chunked(2).forEach { pair ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                pair.forEach { (id, name) ->
                                    val sel = cfg.speaker == id
                                    Box(
                                        Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(if (sel) DawnTokens.BlueSoft else Color(0xFFF3F6FA))
                                            .border(0.75.dp, if (sel) DawnTokens.Blue else Color.Transparent, RoundedCornerShape(12.dp))
                                            .dawnPressable(onClick = { app.calls.settings.setSpeaker(id) }, pressedScale = 0.95f)
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                    ) {
                                        Text(
                                            name,
                                            style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal),
                                            color = if (sel) DawnTokens.Blue else DawnTokens.Ink2,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Text(ai.sol.next.i18n.SolLabels.show("接通开场白"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Ink2)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DawnTextField(
                            value = greetingDraft,
                            onValueChange = { greetingDraft = it },
                            label = "接通后第一句问候语",
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            Modifier
                                .heightIn(min = 40.dp)
                                .clip(SolShapes.Pill)
                                .background(DawnTokens.BlueSoft)
                                .dawnPressable(
                                    onClick = {
                                        app.calls.settings.setGreeting(greetingDraft)
                                        diagMessage = "✓ 已保存接通开场白"
                                    },
                                    pressedScale = 0.94f,
                                )
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(ai.sol.next.i18n.SolLabels.show("保存"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Blue)
                        }
                    }

                    // Whitelist / Bypass quick add
                    Text(
                        "白名单号码（已添 ${cfg.allowedIncomingNumbers.size} 个）",
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = DawnTokens.Ink2,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DawnTextField(
                            value = whitelistInput,
                            onValueChange = { whitelistInput = it },
                            label = "输入号码加入允许代接白名单",
                            keyboardType = KeyboardType.Phone,
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            Modifier
                                .heightIn(min = 40.dp)
                                .clip(SolShapes.Pill)
                                .background(DawnTokens.BlueSoft)
                                .dawnPressable(
                                    onClick = {
                                        val clean = SolCallPolicy.incomingNumber(whitelistInput)
                                        if (clean != null) {
                                            app.calls.settings.setAllowedNumbers(cfg.allowedIncomingNumbers + clean)
                                            whitelistInput = ""
                                            diagMessage = "✓ 已加入代接白名单：$clean"
                                        }
                                    },
                                    pressedScale = 0.94f,
                                )
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(ai.sol.next.i18n.SolLabels.show("添加"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Blue)
                        }
                    }
                    if (cfg.allowedIncomingNumbers.isNotEmpty()) {
                        val visibleAllowed = if (showAllWhitelist) cfg.allowedIncomingNumbers else cfg.allowedIncomingNumbers.take(6)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            visibleAllowed.chunked(3).forEach { rowNums ->
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    rowNums.forEach { num ->
                                        Box(
                                            Modifier
                                                .clip(SolShapes.Pill)
                                                .background(Color(0xFFF1F4F8))
                                                .dawnPressable(
                                                    onClick = { app.calls.settings.setAllowedNumbers(cfg.allowedIncomingNumbers - num) },
                                                    pressedScale = 0.94f,
                                                )
                                                .padding(horizontal = 10.dp, vertical = 5.dp),
                                        ) {
                                            Text("$num ×", style = SolType.Micro.copy(fontSize = 11.sp), color = DawnTokens.Ink2)
                                        }
                                    }
                                }
                            }
                            if (cfg.allowedIncomingNumbers.size > 6) {
                                Text(
                                    text = if (showAllWhitelist) "收起白名单 ▲" else "展开全部 ${cfg.allowedIncomingNumbers.size} 个号码 ▼",
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                    color = DawnTokens.Blue,
                                    modifier = Modifier.clickable { showAllWhitelist = !showAllWhitelist },
                                )
                            }
                        }
                    }

                    // VIP / Family Bypass list (NEVER auto-answered by AI -> always rings straight to user!)
                    Text(
                        "亲友直通免代接名单（已添 ${cfg.bypassIncomingNumbers.size} 个）",
                        style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                        color = DawnTokens.Ink2,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DawnTextField(
                            value = bypassInput,
                            onValueChange = { bypassInput = it },
                            label = "输入亲友/重要号码（AI 永不代接）",
                            keyboardType = KeyboardType.Phone,
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            Modifier
                                .heightIn(min = 40.dp)
                                .clip(SolShapes.Pill)
                                .background(DawnTokens.GoldSoft)
                                .dawnPressable(
                                    onClick = {
                                        val clean = SolCallPolicy.incomingNumber(bypassInput)
                                        if (clean != null) {
                                            app.calls.settings.setBypassNumbers(cfg.bypassIncomingNumbers + clean)
                                            bypassInput = ""
                                            diagMessage = "✓ 已加入亲友直通免代接：$clean"
                                        }
                                    },
                                    pressedScale = 0.94f,
                                )
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(ai.sol.next.i18n.SolLabels.show("添加"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Amber)
                        }
                    }
                    if (cfg.bypassIncomingNumbers.isNotEmpty()) {
                        val visibleBypass = if (showAllBypass) cfg.bypassIncomingNumbers else cfg.bypassIncomingNumbers.take(6)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            visibleBypass.chunked(3).forEach { rowNums ->
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    rowNums.forEach { num ->
                                        Box(
                                            Modifier
                                                .clip(SolShapes.Pill)
                                                .background(DawnTokens.GoldSoft)
                                                .dawnPressable(
                                                    onClick = { app.calls.settings.setBypassNumbers(cfg.bypassIncomingNumbers - num) },
                                                    pressedScale = 0.94f,
                                                )
                                                .padding(horizontal = 10.dp, vertical = 5.dp),
                                        ) {
                                            Text("$num ×", style = SolType.Micro.copy(fontSize = 11.sp), color = DawnTokens.Amber)
                                        }
                                    }
                                }
                            }
                            if (cfg.bypassIncomingNumbers.size > 6) {
                                Text(
                                    text = if (showAllBypass) "收起亲友名单 ▲" else "展开全部 ${cfg.bypassIncomingNumbers.size} 个号码 ▼",
                                    style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                    color = DawnTokens.Amber,
                                    modifier = Modifier.clickable { showAllBypass = !showAllBypass },
                                )
                            }
                        }
                    }

                    // Optional Custom Realtime Voice Engine BYOK (OpenAI Realtime / Volcengine Seeduplex)
                    Text(
                        text = if (customKeyOpen) "收起自定义实时语音引擎 ▲" else "自定义实时语音引擎（当前：${effectiveCallState.voiceEngineLabel}）›",
                        style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                        color = DawnTokens.Blue,
                        modifier = Modifier.clickable { customKeyOpen = !customKeyOpen },
                    )
                    if (customKeyOpen) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(
                                CallVoiceProtocol.VOLC_DUPLEX to "豆包 Seeduplex",
                                CallVoiceProtocol.OPENAI_REALTIME to "OpenAI Realtime",
                            ).forEach { (proto, lbl) ->
                                val sel = customProtocol == proto
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .clip(SolShapes.Pill)
                                        .background(if (sel) DawnTokens.Blue else Color(0xFFF1F4F8))
                                        .dawnPressable(onClick = { customProtocol = proto }, pressedScale = 0.94f)
                                        .padding(vertical = 7.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(lbl, style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), color = if (sel) Color.White else DawnTokens.Ink2)
                                }
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DawnTextField(
                                value = customApiKey,
                                onValueChange = { customApiKey = it },
                                label = if (customProtocol == CallVoiceProtocol.OPENAI_REALTIME) "OpenAI API Key (sk-...)" else "豆包实时语音 API Key",
                                modifier = Modifier.weight(1f),
                            )
                            Box(
                                Modifier
                                    .heightIn(min = 40.dp)
                                    .clip(SolShapes.Pill)
                                    .background(DawnTokens.Blue)
                                    .dawnPressable(
                                        onClick = {
                                            val ok = app.calls.settings.saveCustomCredentials(customProtocol, apiKey = customApiKey.trim())
                                            if (ok) {
                                                customApiKey = ""
                                                app.calls.refreshReadiness(probeShellAudio = false)
                                                diagMessage = "✓ 已加密保存自定义实时语音凭据"
                                            } else {
                                                diagMessage = "请输入有效的 API Key"
                                            }
                                        },
                                        pressedScale = 0.94f,
                                    )
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(ai.sol.next.i18n.SolLabels.show("保存"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = Color.White)
                            }
                        }
                        if (!cfg.usingBundledCredentials && cfg.credentialsConfigured) {
                            Text(
                                text = ai.sol.next.i18n.SolLabels.show("恢复默认 / 使用内置或端侧神经语音"),
                                style = SolType.Micro.copy(fontSize = 11.5.sp),
                                color = DawnTokens.Red,
                                modifier = Modifier.clickable {
                                    app.calls.settings.clearCustomCredentialsUseBundled()
                                    app.calls.refreshReadiness(probeShellAudio = false)
                                    diagMessage = "已恢复默认通话语音引擎"
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CallSheetSwitchRow(
    title: String,
    sub: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    subWarn: Boolean = false,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onChange,
            )
            .padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = SolType.Body.copy(fontSize = 14.5.sp), color = DawnTokens.Ink)
            Text(
                sub,
                style = SolType.Micro.copy(fontSize = 11.5.sp),
                color = if (subWarn) DawnTokens.Amber else DawnTokens.Ink3,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = DawnTokens.Blue,
                uncheckedThumbColor = Color.White,
                uncheckedTrackColor = Color(0xFFD5DCE7),
                uncheckedBorderColor = Color.Transparent,
            ),
        )
    }
}

@Composable
private fun CallHistoryRow(
    rec: CallRecord,
    expanded: Boolean,
    onToggle: () -> Unit,
    onRedial: () -> Unit,
    onCopyBrief: () -> Unit,
    onSaveMemory: () -> Unit,
    onRetrySummary: () -> Unit,
    onDelete: () -> Unit,
) {
    val outgoing = rec.direction == CallDirection.OUTGOING
    val durSec = ((rec.endedAtMs - rec.startedAtMs) / 1000L).coerceAtLeast(0L)
    val durText = if (durSec >= 60) "${durSec / 60} 分 ${durSec % 60} 秒" else "$durSec 秒"
    val whenText = remember(rec.startedAtMs) {
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(rec.startedAtMs))
    }
    val headline = rec.summary?.conclusion?.takeIf { it.isNotBlank() }
        ?: rec.task?.goal?.takeIf { it.isNotBlank() }
        ?: rec.result.ifBlank { if (outgoing) "AI 代拨通话" else "AI 代接来电" }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color.White)
            .border(0.85.dp, if (expanded) Color(0xFFC4D8F8) else DawnTokens.Silver, RoundedCornerShape(16.dp))
            .clickable(onClick = onToggle)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(if (outgoing) DawnTokens.BlueSoft else DawnTokens.GreenSoft),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (outgoing) "↗" else "↙",
                    style = SolType.BodyStrong.copy(fontSize = 14.sp),
                    color = if (outgoing) DawnTokens.Blue else DawnTokens.Green,
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    rec.number?.takeIf { it.isNotBlank() } ?: "未知号码",
                    style = SolType.BodyStrong.copy(fontSize = 14.sp),
                    color = DawnTokens.Ink,
                    maxLines = 1,
                )
                Text(
                    "${if (outgoing) "AI 代拨" else "AI 代接"} · $whenText · $durText",
                    style = SolType.Micro.copy(fontSize = 11.sp, fontFeatureSettings = "tnum"),
                    color = DawnTokens.Ink3,
                    maxLines = 1,
                )
            }
        }
        Text(
            headline,
            style = SolType.Caption.copy(fontSize = 13.sp, lineHeight = 18.sp),
            color = DawnTokens.Ink2,
            maxLines = if (expanded) 4 else 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (expanded) {
            rec.summary?.actions?.takeIf { it.isNotEmpty() }?.let { acts ->
                acts.take(3).forEach { a ->
                    Text("· $a", style = SolType.Micro.copy(fontSize = 12.sp), color = DawnTokens.Ink2)
                }
            }
            if (rec.transcript.isNotEmpty()) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFFF4F7FB))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    rec.transcript.takeLast(6).forEach { line ->
                        val ai = line.role.equals("assistant", true) || line.role.equals("ai", true)
                        Text(
                            "${if (ai) "AI" else "对方"}：${line.text}",
                            style = SolType.Micro.copy(fontSize = 12.sp, lineHeight = 17.sp),
                            color = if (ai) DawnTokens.Blue else DawnTokens.Ink,
                        )
                    }
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!rec.number.isNullOrBlank()) {
                    Box(
                        Modifier
                            .heightIn(min = 36.dp)
                            .clip(SolShapes.Pill)
                            .background(DawnTokens.GreenSoft)
                            .dawnPressable(onClick = onRedial, pressedScale = 0.92f)
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("一键回拨"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Green)
                    }
                }
                Box(
                    Modifier
                        .heightIn(min = 36.dp)
                        .clip(SolShapes.Pill)
                        .background(DawnTokens.BlueSoft)
                        .dawnPressable(onClick = onCopyBrief, pressedScale = 0.92f)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("复制纪要"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium), color = DawnTokens.Blue)
                }
                Box(
                    Modifier
                        .heightIn(min = 36.dp)
                        .clip(SolShapes.Pill)
                        .background(Color(0xFFF1F4F9))
                        .dawnPressable(onClick = onSaveMemory, pressedScale = 0.92f)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("存入记忆"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium), color = DawnTokens.Ink2)
                }
                if (rec.transcript.isNotEmpty() && (rec.summary == null || rec.summaryStatus == SummaryStatus.FAILED)) {
                    Box(
                        Modifier
                            .heightIn(min = 36.dp)
                            .clip(SolShapes.Pill)
                            .background(DawnTokens.BlueSoft)
                            .dawnPressable(onClick = onRetrySummary, pressedScale = 0.92f)
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(ai.sol.next.i18n.SolLabels.show("生成摘要"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold), color = DawnTokens.Blue)
                    }
                }
                Box(
                    Modifier
                        .heightIn(min = 36.dp)
                        .clip(SolShapes.Pill)
                        .background(DawnTokens.RedSoft)
                        .dawnPressable(onClick = onDelete, pressedScale = 0.92f)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(ai.sol.next.i18n.SolLabels.show("删除"), style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium), color = DawnTokens.Red)
                }
            }
        }
    }
}
