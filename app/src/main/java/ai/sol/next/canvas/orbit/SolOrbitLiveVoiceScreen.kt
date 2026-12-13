/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas.orbit

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.v8.SolVirtualScreenStatus
import ai.sol.next.canvas.v8.dawnPressable
import ai.sol.next.session.SolSessionHub
import ai.sol.next.settings.SolSettingsStore
import ai.sol.next.ui.theme.SolShapes
import ai.sol.next.ui.theme.SolTheme
import ai.sol.next.ui.theme.SolType
import ai.sol.next.voice.SolLiveVoiceEngine
import android.graphics.Bitmap
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private enum class LiveTranscriptKind {
    USER_LIVE,
    AI_LIVE,
    LAST_USER,
    ERROR,
    PROMPT,
}

/**
 * Sol Next Full-Screen Living Voice Experience:
 * - Full-bleed deep obsidian atmospheric stage with calm minimalist framing
 * - Sculptural 220dp multi-layered Luminous Harmonic Orb driven strictly inside leaf Canvas draw scopes
 *   (zero parent layout recompositions; honors [SolTheme.reduceMotion])
 * - Airy 18sp fade-masked live transcript directly beneath the orb with zero enclosing box borders
 * - Calm top bar (minimize back / quiet `实时语音` status pill / subtle settings & voice menu)
 * - Tactile bottom control dock (`64.dp` 静音 / `72.dp` primary 打断或说话 / `64.dp` 挂断)
 */
@Composable
fun SolOrbitLiveVoiceScreen(
    mode: SolOrbitMode = SolOrbitMode.CHAT,
    onSelectMode: (SolOrbitMode) -> Unit = {},
    voiceState: SolLiveVoiceEngine.VoiceState,
    micAmplitudeFlow: StateFlow<Float>,
    aiAmplitudeFlow: StateFlow<Float>,
    micMuted: Boolean,
    speakerOn: Boolean,
    liveTurn: SolSessionHub.LiveTurn?,
    virtualScreen: SolVirtualScreenStatus,
    virtualFrameFlow: StateFlow<Bitmap?>,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onTogglePauseResume: () -> Unit,
    onOpenVirtualScreenInChat: () -> Unit,
    onOpenVirtualScreen: () -> Unit = onOpenVirtualScreenInChat,
    onReturnToChatKeepingVoice: () -> Unit,
    onOpenModelSettings: () -> Unit,
    onHangUp: () -> Unit,
    neuralVoiceSid: Int? = null,
    onSelectNeuralVoiceSid: ((Int) -> Unit)? = null,
    onStopCurrentTask: () -> Unit = {},
    onSteerVoiceTask: (String) -> Unit = {},
    onCommitRecordingNow: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val app = LocalContext.current.applicationContext as? SolNextApp
    val reduceMotion = SolTheme.reduceMotion
    val language = ai.sol.next.i18n.LocalSolLanguage.current
    val copy = remember(language) { ai.sol.next.i18n.SolGlobalEqualityCopy.forLanguage(language) }
    val modeLabel = if (mode == SolOrbitMode.TASK) copy.modeTask else copy.modeChat

    val appVoiceSidFlow = app?.settings?.neuralVoiceSid
    val collectedSid = if (appVoiceSidFlow != null) {
        appVoiceSidFlow.collectAsState().value
    } else {
        SolSettingsStore.VOICE_SID_ZH_FEMALE_NATURAL
    }
    val activeVoiceSid = neuralVoiceSid ?: collectedSid
    val activeVoiceLabel = remember(activeVoiceSid) {
        SolSettingsStore.NEURAL_VOICE_OPTIONS.firstOrNull { it.first == activeVoiceSid }?.second ?: "自然女声"
    }

    var optionsMenuOpen by remember { mutableStateOf(false) }

    val isTaskRunning = liveTurn?.active == true && liveTurn.conversational != true
    val hasTaskOverlay = isTaskRunning || virtualScreen.active
    val isSpeaking = voiceState.phase == SolLiveVoiceEngine.VoicePhase.SPEAKING
    val isListening = voiceState.phase == SolLiveVoiceEngine.VoicePhase.LISTENING
    val isThinking = voiceState.phase == SolLiveVoiceEngine.VoicePhase.EXECUTING ||
        voiceState.phase == SolLiveVoiceEngine.VoicePhase.CONNECTING
    val isError = voiceState.phase == SolLiveVoiceEngine.VoicePhase.ERROR
    val canCommitNow = voiceState.canCommitManualVoice

    // Primary circular control action: interrupt AI when speaking, send when speech is buffered,
    // or start/pause duplex session cleanly via the host callback.
    val primaryAction: () -> Unit = {
        when {
            isSpeaking && app != null -> app.liveVoice.toggleOrbVoice()
            canCommitNow -> onCommitRecordingNow()
            else -> onTogglePauseResume()
        }
    }

    val statusDotColor = when {
        micMuted -> Color(0xFFF59E0B)
        isError -> Color(0xFFF87171)
        isSpeaking -> Color(0xFF7DD3FC)
        isThinking -> Color(0xFFA78BFA)
        isListening -> Color(0xFF5EEAD4)
        else -> Color(0xFF94A3B8)
    }

    val phaseCueText = when {
        micMuted -> "麦克风已静音 · 轻点恢复"
        isError -> "语音暂未连接"
        isSpeaking -> "正在回复 · 随时开口可打断"
        isTaskRunning -> "后台任务执行中 · 随时说话调整"
        voiceState.phase == SolLiveVoiceEngine.VoicePhase.CONNECTING -> "正在建立语音连接…"
        voiceState.phase == SolLiveVoiceEngine.VoicePhase.EXECUTING -> "正在思考…"
        isListening && voiceState.partialUserText.isNotBlank() -> "正在倾听"
        isListening -> "正在聆听 · 随时开口可打断"
        else -> "云端高精识别 · 系统自然音色"
    }

    val transcriptKind = when {
        isError -> LiveTranscriptKind.ERROR
        voiceState.partialUserText.isNotBlank() -> LiveTranscriptKind.USER_LIVE
        voiceState.liveAiText.isNotBlank() -> LiveTranscriptKind.AI_LIVE
        voiceState.lastUserText.isNotBlank() -> LiveTranscriptKind.LAST_USER
        else -> LiveTranscriptKind.PROMPT
    }

    val transcriptText = when (transcriptKind) {
        LiveTranscriptKind.ERROR -> voiceState.errorMessage?.takeIf { it.isNotBlank() }
            ?: "轻点下方按钮重新连接语音"
        LiveTranscriptKind.USER_LIVE -> voiceState.partialUserText
        LiveTranscriptKind.AI_LIVE -> voiceState.liveAiText
        LiveTranscriptKind.LAST_USER -> voiceState.lastUserText
        LiveTranscriptKind.PROMPT -> when {
            micMuted -> "已静音，轻点左下角麦克风继续对话"
            isListening -> "直接开口即可自然对话"
            voiceState.active -> "云端高精识别 · 随时开口可打断"
            else -> "轻点下方说话，随时开启自然对话"
        }
    }

    val showModelConfigAction = isError &&
        (voiceState.needsApiKeyConfig || (voiceState.errorMessage?.contains("API", ignoreCase = true) == true))

    val orbSize = if (hasTaskOverlay) 184.dp else 220.dp

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color(0xFF05070D),
                        Color(0xFF090E1B),
                        Color(0xFF060912),
                    ),
                ),
            )
            .testTag("sol-orbit-live-voice"),
    ) {
        // Full-bleed atmospheric ambient backdrop (leaf-collects amplitudes -> 0 parent recompositions)
        OrbitLiveAmbientBackdrop(
            phase = voiceState.phase,
            micMuted = micMuted,
            micAmplitudeFlow = micAmplitudeFlow,
            aiAmplitudeFlow = aiAmplitudeFlow,
            reduceMotion = reduceMotion,
            modifier = Modifier.fillMaxSize(),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Calm Minimalist Top Bar:
            // Left: subtle minimize/back | Center: quiet `实时语音` + pulsing dot | Right: subtle settings/switch
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                // Left: Subtle minimize / return to chat (keeps live voice active)
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Color(0x14FFFFFF))
                        .border(0.75.dp, Color(0x20FFFFFF), CircleShape)
                        .dawnPressable(
                            onClick = onReturnToChatKeepingVoice,
                            label = "收起并返回对话",
                            pressedScale = 0.92f,
                        )
                        .semantics { contentDescription = "返回对话（保持语音）" }
                        .testTag("orbit-live-return-chat"),
                    contentAlignment = Alignment.Center,
                ) {
                    OrbitIcon(OrbitIconKind.CHEVRON_DOWN, Color(0xFFE2E8F0), 20.dp)
                }

                // Center: Single quiet status pill (`实时语音` + pulsing dot)
                Row(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .clip(SolShapes.Pill)
                        .background(Color(0x14FFFFFF))
                        .border(0.75.dp, Color(0x1EFFFFFF), SolShapes.Pill)
                        .padding(horizontal = 15.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    OrbitVoiceStatusDot(
                        color = statusDotColor,
                        pulsing = voiceState.active && !micMuted && !isError,
                        reduceMotion = reduceMotion,
                    )
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("实时语音"),
                        style = SolType.Micro.copy(
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            letterSpacing = 0.4.sp,
                        ),
                        color = Color(0xFFEAF0FA),
                        maxLines = 1,
                        softWrap = false,
                    )
                }

                // Voice mode shares the same selection as the composer.
                Box(modifier = Modifier.align(Alignment.CenterEnd)) {
                    val settingsLabel = ai.sol.next.i18n.SolLabels.show("模型与语音设置")
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(Color(0x14FFFFFF))
                            .border(0.75.dp, Color(0x20FFFFFF), CircleShape)
                            .dawnPressable(
                                onClick = { optionsMenuOpen = true },
                                label = settingsLabel,
                                pressedScale = 0.92f,
                            )
                            .semantics { contentDescription = "$settingsLabel · $modeLabel · $activeVoiceLabel" }
                            .testTag("orbit-live-voice-sid"),
                        contentAlignment = Alignment.Center,
                    ) {
                        OrbitIcon(OrbitIconKind.SETTINGS, Color(0xFFE2E8F0), 19.dp)
                    }

                    DropdownMenu(
                        expanded = optionsMenuOpen,
                        onDismissRequest = { optionsMenuOpen = false },
                        containerColor = Color(0xF5131722),
                        shape = RoundedCornerShape(22.dp),
                    ) {
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("云端高精识别 · 系统自然音色"),
                            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                            color = Color(0xFF93C5FD),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )

                        SolOrbitMode.entries.forEach { target ->
                            val isTask = target == SolOrbitMode.TASK
                            val isSelected = mode == target
                            DropdownMenuItem(
                                modifier = Modifier
                                    .testTag(if (isTask) "orbit-live-mode-task" else "orbit-live-mode-chat")
                                    .semantics { selected = isSelected },
                                text = {
                                    OrbitVoiceMenuRow(
                                        label = if (isTask) copy.modeTask else copy.modeChat,
                                        selected = isSelected,
                                    )
                                },
                                onClick = {
                                    optionsMenuOpen = false
                                    if (!isSelected) onSelectMode(target)
                                },
                            )
                        }
                        HorizontalDivider(
                            color = Color(0x18FFFFFF),
                            modifier = Modifier.padding(vertical = 4.dp),
                        )

                        // Speakerphone & Virtual Screen quick switches
                        DropdownMenuItem(
                            modifier = Modifier.testTag("orbit-live-speaker"),
                            text = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    OrbitIcon(
                                        kind = if (speakerOn) OrbitIconKind.SPEAKER else OrbitIconKind.VOLUME_OFF,
                                        tint = Color(0xFFCBD5E1),
                                        size = 16.dp,
                                    )
                                    Text(
                                        text = if (speakerOn) "扬声器外放（切换听筒）" else "听筒模式（切换扬声器）",
                                        style = SolType.Body.copy(fontSize = 13.5.sp),
                                        color = Color(0xFFE2E8F0),
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            },
                            onClick = {
                                optionsMenuOpen = false
                                onToggleSpeaker()
                            },
                        )
                        DropdownMenuItem(
                            modifier = Modifier.testTag("orbit-live-vscreen"),
                            text = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    OrbitIcon(
                                        kind = OrbitIconKind.VIRTUAL_PHONE,
                                        tint = if (virtualScreen.active) Color(0xFF7DD3FC) else Color(0xFFCBD5E1),
                                        size = 16.dp,
                                    )
                                    Text(
                                        text = if (virtualScreen.active) "查看运行中的虚拟屏" else "打开后台虚拟屏",
                                        style = SolType.Body.copy(fontSize = 13.5.sp),
                                        color = Color(0xFFE2E8F0),
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            },
                            onClick = {
                                optionsMenuOpen = false
                                onOpenVirtualScreenInChat()
                            },
                        )

                        HorizontalDivider(
                            color = Color(0x18FFFFFF),
                            modifier = Modifier.padding(vertical = 4.dp),
                        )

                        // Natural voice timbre selection
                        Text(
                            text = ai.sol.next.i18n.SolLabels.show("播发音色"),
                            style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                            color = Color(0xFF94A3B8),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                        SolSettingsStore.NEURAL_VOICE_OPTIONS.forEach { (sid, label) ->
                            val selected = activeVoiceSid == sid
                            DropdownMenuItem(
                                text = {
                                    OrbitVoiceMenuRow(label = label, selected = selected)
                                },
                                onClick = {
                                    optionsMenuOpen = false
                                    if (onSelectNeuralVoiceSid != null) {
                                        onSelectNeuralVoiceSid(sid)
                                    } else {
                                        app?.settings?.setNeuralVoiceSid(sid)
                                    }
                                    if (!voiceState.active) {
                                        app?.voiceSpeaker?.previewVoice(sid)
                                    }
                                },
                            )
                        }

                        HorizontalDivider(
                            color = Color(0x18FFFFFF),
                            modifier = Modifier.padding(vertical = 4.dp),
                        )

                        DropdownMenuItem(
                            text = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    OrbitIcon(OrbitIconKind.TOOLS, Color(0xFF93C5FD), 16.dp)
                                    Text(
                                        text = ai.sol.next.i18n.SolLabels.show("模型与语音设置"),
                                        style = SolType.Body.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                                        color = Color(0xFFBFDBFE),
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            },
                            onClick = {
                                optionsMenuOpen = false
                                onOpenModelSettings()
                            },
                        )
                    }
                }
            }

            // Optional sleek floating task preview ONLY when simultaneous background task / virtual screen is active
            if (hasTaskOverlay) {
                Spacer(Modifier.height(4.dp))
                OrbitLiveCompactTaskCapsule(
                    taskTitle = liveTurn?.intentText?.take(28)?.ifBlank { "后台任务执行中" }
                        ?: "后台虚拟屏 · ${virtualScreen.appName.ifBlank { "运行中" }}",
                    stepHint = liveTurn?.statusHint?.ifBlank {
                        liveTurn.logs.lastOrNull()?.replace(Regex("""^\[\d{2}:\d{2}:\d{2}]\s*"""), "")
                            ?: "正在独立虚拟屏执行…"
                    } ?: "轻点查看实时画面",
                    stepCount = liveTurn?.logs?.size ?: 0,
                    isTaskRunning = isTaskRunning,
                    virtualFrameFlow = virtualFrameFlow,
                    onOpenInChat = onOpenVirtualScreenInChat,
                    onStopCurrentTask = onStopCurrentTask,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
                if (isTaskRunning) {
                    Spacer(Modifier.height(8.dp))
                    val steeringChips = remember {
                        listOf("换一个结果", "慢一点给我看", "进度如何")
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        steeringChips.forEach { prompt ->
                            Text(
                                text = prompt,
                                style = SolType.Micro.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                color = Color(0xFFD6E4FF),
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier
                                    .clip(SolShapes.Pill)
                                    .background(Color(0x16FFFFFF))
                                    .border(0.75.dp, Color(0x28A8C7FA), SolShapes.Pill)
                                    .clickable { onSteerVoiceTask(prompt) }
                                    .padding(horizontal = 13.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }

            // Center Stage: Sculptural 220dp Luminous Harmonic Orb + Airy Borderless Fade-Masked Transcript
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                OrbitLuminousHarmonicOrb(
                    orbSize = orbSize,
                    phase = voiceState.phase,
                    micMuted = micMuted,
                    micAmplitudeFlow = micAmplitudeFlow,
                    aiAmplitudeFlow = aiAmplitudeFlow,
                    reduceMotion = reduceMotion,
                    onClick = primaryAction,
                )

                Spacer(Modifier.height(20.dp))

                // Calm understated state cue
                Text(
                    text = phaseCueText,
                    style = SolType.Micro.copy(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 0.3.sp,
                    ),
                    color = when {
                        micMuted -> Color(0xFFFBBF24)
                        isError -> Color(0xFFFCA5A5)
                        isSpeaking -> Color(0xFF93C5FD)
                        else -> Color(0x99CBD5E1)
                    },
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 28.dp),
                )

                Spacer(Modifier.height(10.dp))

                // Airy Live Transcript directly below orb: 18sp crisp typography, 28dp horizontal padding,
                // soft vertical fade mask, ZERO enclosing box or border.
                OrbitLiveAiryTranscript(
                    kind = transcriptKind,
                    text = transcriptText,
                    reduceMotion = reduceMotion,
                    modifier = Modifier.fillMaxWidth(),
                )

                // Subtle action pills only when contextually needed (error API config OR immediate commit)
                AnimatedVisibility(
                    visible = showModelConfigAction,
                    enter = fadeIn(tween(if (reduceMotion) 0 else 180)),
                    exit = fadeOut(tween(if (reduceMotion) 0 else 120)),
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("前往配置模型与 API ›"),
                        style = SolType.Micro.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                        color = Color(0xFFBFDBFE),
                        modifier = Modifier
                            .padding(top = 12.dp)
                            .clip(SolShapes.Pill)
                            .background(Color(0x283B82F6))
                            .border(0.75.dp, Color(0x4D93C5FD), SolShapes.Pill)
                            .dawnPressable(onClick = onOpenModelSettings, label = "配置模型与 API")
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }

                AnimatedVisibility(
                    visible = canCommitNow,
                    enter = fadeIn(tween(if (reduceMotion) 0 else 180)),
                    exit = fadeOut(tween(if (reduceMotion) 0 else 120)),
                ) {
                    Text(
                        text = ai.sol.next.i18n.SolLabels.show("说完了 · 立即发送 ▸"),
                        style = SolType.Micro.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                        color = Color(0xFFBFDBFE),
                        modifier = Modifier
                            .padding(top = 10.dp)
                            .clip(SolShapes.Pill)
                            .background(Color(0x1CFFFFFF))
                            .border(0.75.dp, Color(0x3893C5FD), SolShapes.Pill)
                            .dawnPressable(onClick = onCommitRecordingNow, label = "立即发送")
                            .padding(horizontal = 15.dp, vertical = 7.dp)
                            .testTag("orbit-live-commit-now"),
                    )
                }
            }

            // Compact Virtual Screen Co-Driving Pill directly above the bottom dock
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .clip(SolShapes.Pill)
                        .background(if (virtualScreen.active) Color(0x2A38BDF8) else Color(0x16FFFFFF))
                        .border(
                            0.75.dp,
                            if (virtualScreen.active) Color(0x667DD3FC) else Color(0x28FFFFFF),
                            SolShapes.Pill,
                        )
                        .dawnPressable(
                            onClick = onOpenVirtualScreen,
                            label = if (virtualScreen.active) "虚拟屏共驾" else "开启虚拟屏",
                            pressedScale = 0.94f,
                        )
                        .padding(horizontal = 15.dp, vertical = 7.dp)
                        .semantics { contentDescription = "虚拟屏" }
                        .testTag("orbit-live-vscreen-pill"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OrbitIcon(
                        kind = OrbitIconKind.VIRTUAL_PHONE,
                        tint = if (virtualScreen.active) Color(0xFF7DD3FC) else Color(0xFFE2E8F0),
                        size = 15.dp,
                    )
                    Text(
                        text = if (virtualScreen.active) "虚拟屏 · 共驾" else "虚拟屏",
                        style = SolType.Micro.copy(
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = if (virtualScreen.active) Color(0xFFE0F2FE) else Color(0xFFE2E8F0),
                        maxLines = 1,
                        softWrap = false,
                    )
                    if (virtualScreen.active) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF34D399)),
                        )
                    }
                }
            }

            // Bottom Control Dock: `navigationBarsPadding()`, generous 28dp bottom margin,
            // large tactile 64dp side buttons (`静音` / `挂断`) flanking Primary 72dp (`打断`/`说话`/`暂停`/`发送`).
            val primaryIcon = when {
                isSpeaking -> OrbitIconKind.STOP
                canCommitNow -> OrbitIconKind.SEND
                voiceState.active -> OrbitIconKind.PAUSE
                else -> OrbitIconKind.MIC
            }
            val primaryLabel = when {
                isSpeaking -> "打断"
                canCommitNow -> "发送"
                voiceState.active -> "暂停"
                else -> "说话"
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 32.dp)
                    .padding(top = 10.dp, bottom = 28.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Left 64dp: Mute
                OrbitLiveDockButton(
                    icon = if (micMuted) OrbitIconKind.MIC_OFF else OrbitIconKind.MIC,
                    label = if (micMuted) "已静音" else "静音",
                    buttonSize = 64.dp,
                    iconSize = 24.dp,
                    containerColor = animateColorAsState(
                        targetValue = if (micMuted) Color(0xFFF1F5F9) else Color(0x1CFFFFFF),
                        animationSpec = if (reduceMotion) snap() else tween(200),
                        label = "mute_bg",
                    ).value,
                    borderColor = if (micMuted) Color(0x66FFFFFF) else Color(0x28FFFFFF),
                    iconTint = animateColorAsState(
                        targetValue = if (micMuted) Color(0xFF0B1120) else Color(0xFFF8FAFC),
                        animationSpec = if (reduceMotion) snap() else tween(200),
                        label = "mute_fg",
                    ).value,
                    labelColor = if (micMuted) Color(0xFFF8FAFC) else Color(0xB8CBD5E1),
                    onClick = onToggleMute,
                    tag = "orbit-live-mute",
                )

                // Center Primary 72dp: Interrupt / Speak / Send / Pause
                val primaryBg = animateColorAsState(
                    targetValue = when {
                        isSpeaking || !voiceState.active -> Color(0xFFF8FAFC)
                        canCommitNow -> Color(0xFF2563EB)
                        else -> Color(0x2E60A5FA)
                    },
                    animationSpec = if (reduceMotion) snap() else tween(220),
                    label = "primary_bg",
                ).value
                val primaryFg = animateColorAsState(
                    targetValue = when {
                        isSpeaking || !voiceState.active -> Color(0xFF0B1120)
                        else -> Color(0xFFF8FAFC)
                    },
                    animationSpec = if (reduceMotion) snap() else tween(220),
                    label = "primary_fg",
                ).value
                val primaryBorder = when {
                    isSpeaking || !voiceState.active -> Color(0x88FFFFFF)
                    canCommitNow -> Color(0x8093C5FD)
                    else -> Color(0x6693C5FD)
                }

                OrbitLiveDockButton(
                    icon = primaryIcon,
                    label = primaryLabel,
                    buttonSize = 72.dp,
                    iconSize = 27.dp,
                    containerColor = primaryBg,
                    borderColor = primaryBorder,
                    iconTint = primaryFg,
                    labelColor = Color(0xFFEFF6FF),
                    onClick = primaryAction,
                    tag = "orbit-live-pause",
                )

                // Right 64dp: Hang up
                OrbitLiveDockButton(
                    icon = OrbitIconKind.CLOSE,
                    label = "挂断",
                    buttonSize = 64.dp,
                    iconSize = 24.dp,
                    containerColor = Color(0xEBDC2626),
                    borderColor = Color(0x4DFCA5A5),
                    iconTint = Color(0xFFFFFFFF),
                    labelColor = Color(0xB8CBD5E1),
                    strongHaptic = true,
                    onClick = onHangUp,
                    tag = "orbit-live-hangup",
                )
            }
        }
    }
}

/**
 * Sculptural 220dp Multi-Layered Luminous Harmonic Orb:
 * - Soft atmospheric radial bloom
 * - Three phase-shifted sinusoidal harmonic aura rings (72-point seamless closed polar curves)
 * - Liquid iridescent sphere with 3 drifting internal light clouds + optical caustic arc
 * - Specular glass rim & catchlight
 * - Isolates high-rate amplitude reads & frame phases strictly inside this leaf composable
 * - Fully honors [SolTheme.reduceMotion] (zero infinite transitions when reduced motion is enabled)
 */
@Composable
private fun OrbitLuminousHarmonicOrb(
    orbSize: Dp,
    phase: SolLiveVoiceEngine.VoicePhase,
    micMuted: Boolean,
    micAmplitudeFlow: StateFlow<Float>,
    aiAmplitudeFlow: StateFlow<Float>,
    reduceMotion: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val micAmp by micAmplitudeFlow.collectAsState()
    val aiAmp by aiAmplitudeFlow.collectAsState()

    val isSpeaking = phase == SolLiveVoiceEngine.VoicePhase.SPEAKING
    val isListening = phase == SolLiveVoiceEngine.VoicePhase.LISTENING
    val isThinking = phase == SolLiveVoiceEngine.VoicePhase.EXECUTING ||
        phase == SolLiveVoiceEngine.VoicePhase.CONNECTING
    val isError = phase == SolLiveVoiceEngine.VoicePhase.ERROR

    val rawEnergy = when {
        micMuted -> if (isSpeaking) aiAmp * 0.7f else 0f
        isSpeaking -> maxOf(aiAmp, micAmp * 0.25f)
        isListening -> micAmp
        isThinking -> 0.22f
        else -> 0f
    }.coerceIn(0f, 1f)

    val smoothEnergy by animateFloatAsState(
        targetValue = rawEnergy,
        animationSpec = if (reduceMotion) snap() else tween(durationMillis = 110, easing = FastOutSlowInEasing),
        label = "orb_energy",
    )

    val colorSpec = if (reduceMotion) snap<Color>() else tween(durationMillis = 520, easing = FastOutSlowInEasing)

    val primaryColor by animateColorAsState(
        targetValue = when {
            micMuted -> Color(0xFF475569)
            isError -> Color(0xFFEF4444)
            isSpeaking -> Color(0xFF38BDF8)
            isThinking -> Color(0xFF6366F1)
            isListening -> Color(0xFF2563EB)
            else -> Color(0xFF1E40AF)
        },
        animationSpec = colorSpec,
        label = "orb_primary",
    )
    val secondaryColor by animateColorAsState(
        targetValue = when {
            micMuted -> Color(0xFF334155)
            isError -> Color(0xFF9F1239)
            isSpeaking -> Color(0xFF6366F1)
            isThinking -> Color(0xFF8B5CF6)
            isListening -> Color(0xFF0EA5E9)
            else -> Color(0xFF312E81)
        },
        animationSpec = colorSpec,
        label = "orb_secondary",
    )
    val accentColor by animateColorAsState(
        targetValue = when {
            micMuted -> Color(0xFF94A3B8)
            isError -> Color(0xFFFCA5A5)
            isSpeaking -> Color(0xFFC084FC)
            isThinking -> Color(0xFF38BDF8)
            isListening -> Color(0xFF2DD4BF)
            else -> Color(0xFF60A5FA)
        },
        animationSpec = colorSpec,
        label = "orb_accent",
    )
    val coreTint by animateColorAsState(
        targetValue = when {
            micMuted -> Color(0xFFCBD5E1)
            isError -> Color(0xFFFFE4E6)
            isSpeaking -> Color(0xFFF0F9FF)
            isThinking -> Color(0xFFEDE9FE)
            isListening -> Color(0xFFE0F2FE)
            else -> Color(0xFFDBEAFE)
        },
        animationSpec = colorSpec,
        label = "orb_core",
    )

    val breathState: State<Float>
    val orbitState: State<Float>
    val harmonicState: State<Float>
    if (reduceMotion) {
        breathState = remember { mutableFloatStateOf(0.5f) }
        orbitState = remember { mutableFloatStateOf(0.75f) }
        harmonicState = remember { mutableFloatStateOf(0f) }
    } else {
        val inf = rememberInfiniteTransition(label = "sol_harmonic_orb")
        breathState = inf.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 3600, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "orb_breath",
        )
        orbitState = inf.animateFloat(
            initialValue = 0f,
            targetValue = (2.0 * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 9200, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "orb_orbit",
        )
        harmonicState = inf.animateFloat(
            initialValue = 0f,
            targetValue = (2.0 * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2800, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "orb_harmonic",
        )
    }

    val spherePath = remember { Path() }
    val ringPath = remember { Path() }
    val causticPath = remember { Path() }
    val ringSpecs = remember {
        arrayOf(
            RingSpec(0.345f, 1.7f, 0.54f, 0.0f, 2f, 3f),
            RingSpec(0.392f, 1.25f, 0.36f, 2.05f, 3f, 5f),
            RingSpec(0.436f, 0.95f, 0.22f, 4.10f, 2f, 4f),
        )
    }

    val semanticState = when {
        micMuted -> "语音已静音，轻点继续"
        isSpeaking -> "Sol 正在说话，轻点打断"
        isListening -> "正在聆听，轻点暂停或发送"
        isThinking -> "正在思考"
        isError -> "语音连接异常，轻点重试"
        else -> "轻点开始实时语音"
    }

    Box(
        modifier = modifier
            .size(orbSize)
            .dawnPressable(onClick = onClick, label = semanticState, pressedScale = 0.94f)
            .semantics { contentDescription = semanticState },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val minDim = size.minDimension
            val cx = size.width / 2f
            val cy = size.height / 2f
            val center = Offset(cx, cy)

            val breath = breathState.value
            val orbit = orbitState.value
            val harmonic = harmonicState.value
            val energy = smoothEnergy

            val stateActivity = when {
                micMuted -> 0.06f
                isError -> 0.14f
                isSpeaking -> (0.45f + energy * 0.85f).coerceIn(0.42f, 1.30f)
                isListening -> (0.24f + energy * 0.98f).coerceIn(0.22f, 1.28f)
                isThinking -> 0.42f
                else -> 0.12f
            }

            // 1. Soft atmospheric outer bloom
            val haloRadius = minDim * (0.44f + breath * 0.025f + energy * 0.045f)
            val haloAlpha = when {
                micMuted -> 0.16f
                isSpeaking -> 0.34f + energy * 0.16f
                isListening -> 0.26f + energy * 0.18f
                isThinking -> 0.30f
                else -> 0.20f
            }.coerceIn(0.12f, 0.52f)

            drawCircle(
                brush = Brush.radialGradient(
                    0.00f to primaryColor.copy(alpha = haloAlpha),
                    0.46f to secondaryColor.copy(alpha = haloAlpha * 0.55f),
                    0.78f to accentColor.copy(alpha = haloAlpha * 0.18f),
                    1.00f to Color.Transparent,
                    center = center,
                    radius = haloRadius,
                ),
                radius = haloRadius,
                center = center,
            )

            // 2. Three phase-shifted sinusoidal harmonic aura rings (zero per-frame allocations)
            val sampleCount = 72
            val twoPi = (2.0 * PI).toFloat()

            for (idx in ringSpecs.indices) {
                val cfg = ringSpecs[idx]
                val ringColor = when (idx) {
                    0 -> accentColor
                    1 -> primaryColor
                    else -> secondaryColor
                }
                val baseR = minDim * (cfg.baseRadiusFrac + breath * 0.012f + energy * (0.018f + idx * 0.009f))
                val maxWobble = if (reduceMotion) {
                    minDim * 0.004f * stateActivity
                } else {
                    minDim * (0.012f + idx * 0.005f) * stateActivity
                }
                val dir = if (idx % 2 == 0) 1f else -1f
                val ringPhase = harmonic * dir + cfg.phaseShift

                ringPath.reset()
                for (i in 0 until sampleCount) {
                    val theta = (i.toFloat() / sampleCount) * twoPi
                    val waveA = sin(theta * cfg.freqA + ringPhase)
                    val waveB = cos(theta * cfg.freqB - ringPhase * 0.85f + orbit * 0.5f) * 0.55f
                    val r = baseR + (waveA + waveB) * maxWobble
                    val px = cx + cos(theta) * r
                    val py = cy + sin(theta) * r
                    if (i == 0) ringPath.moveTo(px, py) else ringPath.lineTo(px, py)
                }
                ringPath.close()

                val ringAlpha = (cfg.alpha * (0.62f + stateActivity * 0.42f)).coerceIn(0.10f, 0.78f)
                drawPath(
                    path = ringPath,
                    color = ringColor.copy(alpha = ringAlpha),
                    style = Stroke(width = cfg.strokeDp.dp.toPx(), cap = StrokeCap.Round),
                )
            }

            // 3. Sculptural core sphere body with smooth organic breathing & audio expansion
            val sphereRadius = minDim * (0.285f + breath * 0.012f + energy * 0.026f)
            drawCircle(
                brush = Brush.radialGradient(
                    0.00f to coreTint.copy(alpha = if (micMuted) 0.50f else 0.92f),
                    0.35f to primaryColor.copy(alpha = if (micMuted) 0.72f else 0.95f),
                    0.78f to secondaryColor.copy(alpha = 0.96f),
                    1.00f to Color(0xFF0B1020),
                    center = Offset(cx - sphereRadius * 0.14f, cy - sphereRadius * 0.16f),
                    radius = sphereRadius * 1.24f,
                ),
                radius = sphereRadius,
                center = center,
            )

            // 4. Internal drifting liquid aurora lobes & harmonic caustic ribbon clipped to sphere
            spherePath.reset()
            spherePath.addOval(
                Rect(
                    left = cx - sphereRadius,
                    top = cy - sphereRadius,
                    right = cx + sphereRadius,
                    bottom = cy + sphereRadius,
                ),
            )
            clipPath(spherePath) {
                val driftRadius = sphereRadius * (0.34f + energy * 0.10f)

                val lobe1Center = Offset(
                    cx + cos(orbit) * driftRadius,
                    cy + sin(orbit * 1.3f) * driftRadius * 0.85f,
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        0.0f to accentColor.copy(alpha = if (micMuted) 0.25f else 0.78f),
                        0.65f to primaryColor.copy(alpha = if (micMuted) 0.12f else 0.35f),
                        1.0f to Color.Transparent,
                        center = lobe1Center,
                        radius = sphereRadius * 0.92f,
                    ),
                    radius = sphereRadius * 0.92f,
                    center = lobe1Center,
                )

                val lobe2Center = Offset(
                    cx + cos(orbit + 2.25f) * driftRadius * 0.92f,
                    cy + sin(orbit * 0.85f + 1.4f) * driftRadius,
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        0.0f to secondaryColor.copy(alpha = if (micMuted) 0.28f else 0.82f),
                        0.70f to primaryColor.copy(alpha = 0.22f),
                        1.0f to Color.Transparent,
                        center = lobe2Center,
                        radius = sphereRadius * 0.88f,
                    ),
                    radius = sphereRadius * 0.88f,
                    center = lobe2Center,
                )

                val lobe3Center = Offset(
                    cx - cos(orbit * 0.7f + 0.9f) * driftRadius * 0.55f,
                    cy - sin(orbit * 1.1f + 0.4f) * driftRadius * 0.55f,
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        0.0f to coreTint.copy(alpha = if (micMuted) 0.24f else (0.68f + energy * 0.24f).coerceAtMost(0.95f)),
                        0.55f to accentColor.copy(alpha = if (micMuted) 0.08f else 0.26f),
                        1.0f to Color.Transparent,
                        center = lobe3Center,
                        radius = sphereRadius * 0.72f,
                    ),
                    radius = sphereRadius * 0.72f,
                    center = lobe3Center,
                )

                // Delicate luminous equatorial harmonic silk wave inside the sphere when active
                if (!micMuted && (isListening || isSpeaking || isThinking)) {
                    causticPath.reset()
                    val waveSteps = 28
                    val waveAmp = sphereRadius * (0.08f + energy * 0.22f)
                    for (s in 0..waveSteps) {
                        val frac = s / waveSteps.toFloat()
                        val x = (cx - sphereRadius * 1.05f) + frac * (sphereRadius * 2.10f)
                        val envelope = sin(frac * PI.toFloat())
                        val y = cy + sin(frac * twoPi * 1.5f + harmonic) * waveAmp * envelope
                        if (s == 0) causticPath.moveTo(x, y) else causticPath.lineTo(x, y)
                    }
                    drawPath(
                        path = causticPath,
                        brush = Brush.horizontalGradient(
                            0.0f to Color.Transparent,
                            0.25f to coreTint.copy(alpha = (0.42f + energy * 0.28f).coerceIn(0f, 1f)),
                            0.50f to Color.White.copy(alpha = (0.65f + energy * 0.25f).coerceIn(0f, 1f)),
                            0.75f to accentColor.copy(alpha = (0.45f + energy * 0.25f).coerceIn(0f, 1f)),
                            1.0f to Color.Transparent,
                            startX = cx - sphereRadius,
                            endX = cx + sphereRadius,
                        ),
                        style = Stroke(width = (1.6f + energy * 1.4f).dp.toPx(), cap = StrokeCap.Round),
                    )
                }
            }

            // 5. Optical glass rim highlight & upper-left pearl specular sheen
            drawCircle(
                brush = Brush.linearGradient(
                    colors = listOf(
                        Color.White.copy(alpha = if (micMuted) 0.22f else 0.56f),
                        accentColor.copy(alpha = if (micMuted) 0.10f else 0.28f),
                        Color.White.copy(alpha = 0.06f),
                        secondaryColor.copy(alpha = 0.26f),
                    ),
                    start = Offset(cx - sphereRadius, cy - sphereRadius),
                    end = Offset(cx + sphereRadius, cy + sphereRadius),
                ),
                radius = sphereRadius,
                center = center,
                style = Stroke(width = 1.15.dp.toPx()),
            )

            val catchlightCenter = Offset(cx - sphereRadius * 0.30f, cy - sphereRadius * 0.32f)
            drawCircle(
                brush = Brush.radialGradient(
                    0.0f to Color.White.copy(alpha = if (micMuted) 0.14f else 0.36f),
                    0.55f to Color.White.copy(alpha = if (micMuted) 0.04f else 0.10f),
                    1.0f to Color.Transparent,
                    center = catchlightCenter,
                    radius = sphereRadius * 0.42f,
                ),
                radius = sphereRadius * 0.42f,
                center = catchlightCenter,
            )
        }
    }
}

private class RingSpec(
    val baseRadiusFrac: Float,
    val strokeDp: Float,
    val alpha: Float,
    val phaseShift: Float,
    val freqA: Float,
    val freqB: Float,
)

/**
 * Airy, borderless live transcript display directly beneath the orb:
 * - 18sp crisp typography, generous 28dp horizontal padding
 * - Soft vertical edge fade mask (top/bottom alpha gradient) with smooth auto-scroll for streaming replies
 * - Crossfades only on speaker/mode transition (never flickers during incremental live token streaming)
 */
@Composable
private fun OrbitLiveAiryTranscript(
    kind: LiveTranscriptKind,
    text: String,
    reduceMotion: Boolean,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    LaunchedEffect(text, kind) {
        if (scrollState.maxValue > 0) {
            if (reduceMotion) {
                scrollState.scrollTo(scrollState.maxValue)
            } else {
                scrollState.animateScrollTo(scrollState.maxValue)
            }
        }
    }

    Box(
        modifier = modifier
            .padding(horizontal = 28.dp)
            .heightIn(min = 76.dp, max = 148.dp)
            .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
            .drawWithContent {
                drawContent()
                drawRect(
                    brush = Brush.verticalGradient(
                        0.00f to Color.Transparent,
                        0.12f to Color.Black,
                        0.86f to Color.Black,
                        1.00f to Color.Transparent,
                    ),
                    blendMode = BlendMode.DstIn,
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = kind,
            transitionSpec = {
                fadeIn(tween(if (reduceMotion) 0 else 180)) togetherWith
                    fadeOut(tween(if (reduceMotion) 0 else 120))
            },
            label = "airy_transcript_kind",
        ) { activeKind ->
            val resolvedColor = when (activeKind) {
                LiveTranscriptKind.USER_LIVE -> Color(0xFFF8FAFC)
                LiveTranscriptKind.AI_LIVE -> Color(0xFFEFF6FF)
                LiveTranscriptKind.LAST_USER -> Color(0xD6E2E8F0)
                LiveTranscriptKind.ERROR -> Color(0xFFFCA5A5)
                LiveTranscriptKind.PROMPT -> Color(0x8CCBD5E1)
            }
            val resolvedFontSize = if (activeKind == LiveTranscriptKind.ERROR) 16.sp else 18.sp
            val resolvedLineHeight = if (activeKind == LiveTranscriptKind.ERROR) 24.sp else 28.sp
            val resolvedWeight = if (activeKind == LiveTranscriptKind.USER_LIVE) FontWeight.Medium else FontWeight.Normal
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(vertical = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = text,
                    style = SolType.Body.copy(
                        fontSize = resolvedFontSize,
                        lineHeight = resolvedLineHeight,
                        fontWeight = resolvedWeight,
                        letterSpacing = 0.2.sp,
                    ),
                    color = resolvedColor,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/**
 * Tactile circular dock button (64dp side controls / 72dp primary control) with crisp 1-word 12sp label.
 * All dock buttons sit inside a shared 72dp alignment slot so labels share a uniform horizontal baseline.
 */
@Composable
private fun OrbitLiveDockButton(
    icon: OrbitIconKind,
    label: String,
    buttonSize: Dp,
    iconSize: Dp,
    containerColor: Color,
    borderColor: Color,
    iconTint: Color,
    labelColor: Color,
    onClick: () -> Unit,
    tag: String,
    strongHaptic: Boolean = false,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier.size(72.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(buttonSize)
                    .clip(CircleShape)
                    .background(containerColor)
                    .border(0.9.dp, borderColor, CircleShape)
                    .dawnPressable(
                        onClick = onClick,
                        label = label,
                        pressedScale = 0.90f,
                        strongHaptic = strongHaptic,
                    )
                    .testTag(tag),
                contentAlignment = Alignment.Center,
            ) {
                OrbitIcon(kind = icon, tint = iconTint, size = iconSize)
            }
        }
        Text(
            text = label,
            style = SolType.Micro.copy(
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.2.sp,
            ),
            color = labelColor,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun OrbitVoiceStatusDot(
    color: Color,
    pulsing: Boolean,
    reduceMotion: Boolean,
) {
    val pulseState: State<Float> = if (reduceMotion || !pulsing) {
        remember { mutableFloatStateOf(0.45f) }
    } else {
        rememberInfiniteTransition(label = "voice_status_dot").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1300, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "voice_status_dot_p",
        )
    }

    Canvas(modifier = Modifier.size(12.dp)) {
        val p = pulseState.value
        val c = Offset(size.width / 2f, size.height / 2f)
        if (pulsing) {
            drawCircle(
                color = color.copy(alpha = 0.28f * (1f - p * 0.45f)),
                radius = (3.2f + 2.8f * p).dp.toPx(),
                center = c,
            )
        }
        drawCircle(
            color = color,
            radius = 3.2.dp.toPx(),
            center = c,
        )
    }
}

@Composable
private fun OrbitVoiceMenuRow(
    label: String,
    selected: Boolean,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(modifier = Modifier.size(16.dp), contentAlignment = Alignment.Center) {
            if (selected) {
                OrbitIcon(OrbitIconKind.CHECK, Color(0xFF5EEAD4), 14.dp)
            }
        }
        Text(
            text = label,
            style = SolType.Body.copy(
                fontSize = 13.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = if (selected) Color(0xFFFFFFFF) else Color(0xFFCBD5E1),
            maxLines = 1,
            softWrap = false,
        )
    }
}

/**
 * Full-bleed deep atmospheric stage glow behind the orb.
 * Collects high-rate amplitude flows strictly in this leaf Canvas so parent layout never recomposes.
 */
@Composable
private fun OrbitLiveAmbientBackdrop(
    phase: SolLiveVoiceEngine.VoicePhase,
    micMuted: Boolean,
    micAmplitudeFlow: StateFlow<Float>,
    aiAmplitudeFlow: StateFlow<Float>,
    reduceMotion: Boolean,
    modifier: Modifier = Modifier,
) {
    val micAmp by micAmplitudeFlow.collectAsState()
    val aiAmp by aiAmplitudeFlow.collectAsState()

    val isSpeaking = phase == SolLiveVoiceEngine.VoicePhase.SPEAKING
    val isListening = phase == SolLiveVoiceEngine.VoicePhase.LISTENING
    val isThinking = phase == SolLiveVoiceEngine.VoicePhase.EXECUTING ||
        phase == SolLiveVoiceEngine.VoicePhase.CONNECTING
    val isError = phase == SolLiveVoiceEngine.VoicePhase.ERROR

    val colorSpec = if (reduceMotion) snap<Color>() else tween(durationMillis = 650, easing = FastOutSlowInEasing)

    val topGlow by animateColorAsState(
        targetValue = when {
            micMuted -> Color(0xFF334155)
            isError -> Color(0xFF9F1239)
            isSpeaking -> Color(0xFF38BDF8)
            isThinking -> Color(0xFF6366F1)
            isListening -> Color(0xFF2563EB)
            else -> Color(0xFF1E3A8A)
        },
        animationSpec = colorSpec,
        label = "bg_top_glow",
    )
    val lowerGlow by animateColorAsState(
        targetValue = when {
            micMuted -> Color(0xFF1E293B)
            isError -> Color(0xFF7F1D1D)
            isSpeaking -> Color(0xFF7C3AED)
            isThinking -> Color(0xFF7E22CE)
            isListening -> Color(0xFF0D9488)
            else -> Color(0xFF1E1B4B)
        },
        animationSpec = colorSpec,
        label = "bg_lower_glow",
    )

    val driftState: State<Float> = if (reduceMotion) {
        remember { mutableFloatStateOf(0.5f) }
    } else {
        rememberInfiniteTransition(label = "bg_ambient_drift").animateFloat(
            initialValue = 0f,
            targetValue = (2.0 * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 14000, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "bg_ambient_phase",
        )
    }

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val drift = driftState.value
        val energy = (if (micMuted) aiAmp * 0.4f else maxOf(micAmp, aiAmp)).coerceIn(0f, 1f)
        val alphaBoost = (0.14f + energy * 0.14f + if (isSpeaking) 0.06f else 0f).coerceIn(0.10f, 0.34f)

        val upperCenter = Offset(
            x = w * (0.50f + sin(drift) * 0.06f),
            y = h * (0.38f + cos(drift * 0.7f) * 0.03f),
        )
        drawCircle(
            brush = Brush.radialGradient(
                0.0f to topGlow.copy(alpha = alphaBoost),
                0.55f to lowerGlow.copy(alpha = alphaBoost * 0.42f),
                1.0f to Color.Transparent,
                center = upperCenter,
                radius = w * (0.82f + energy * 0.12f),
            ),
            radius = w * 0.96f,
            center = upperCenter,
        )

        val bottomCenter = Offset(
            x = w * (0.50f - cos(drift * 0.8f) * 0.08f),
            y = h * 0.94f,
        )
        drawCircle(
            brush = Brush.radialGradient(
                0.0f to lowerGlow.copy(alpha = alphaBoost * 0.58f),
                0.60f to topGlow.copy(alpha = alphaBoost * 0.18f),
                1.0f to Color.Transparent,
                center = bottomCenter,
                radius = w * 0.78f,
            ),
            radius = w * 0.85f,
            center = bottomCenter,
        )
    }
}

/**
 * Sleek translucent capsule shown only when a simultaneous background task or virtual screen is active.
 */
@Composable
private fun OrbitLiveCompactTaskCapsule(
    taskTitle: String,
    stepHint: String,
    stepCount: Int,
    isTaskRunning: Boolean,
    virtualFrameFlow: StateFlow<Bitmap?>,
    onOpenInChat: () -> Unit,
    onStopCurrentTask: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val virtualFrame by virtualFrameFlow.collectAsState()
    val safeBmp = virtualFrame?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
    val safeImage: ImageBitmap? = remember(safeBmp) {
        safeBmp?.let { runCatching { it.asImageBitmap() }.getOrNull() }
    }
    val ratio = remember(safeBmp?.width, safeBmp?.height) {
        if (safeBmp != null && safeBmp.width > 0 && safeBmp.height > 0) {
            (safeBmp.width.toFloat() / safeBmp.height.toFloat()).coerceIn(0.45f, 1.8f)
        } else 0.52f
    }
    val humanizedStep = remember(stepHint) {
        ai.sol.next.core.hyper.SolHumanStepNarrator.humanize(stepHint)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Color(0x18FFFFFF))
            .border(0.75.dp, Color(0x28A8C7FA), RoundedCornerShape(20.dp))
            .clickable(onClick = onOpenInChat)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .height(48.dp)
                .aspectRatio(ratio, matchHeightConstraintsFirst = true)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF111726)),
            contentAlignment = Alignment.Center,
        ) {
            if (safeImage != null) {
                Image(
                    bitmap = safeImage,
                    contentDescription = ai.sol.next.i18n.SolLabels.show("虚拟屏实时预览"),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                OrbitIcon(OrbitIconKind.VIRTUAL_PHONE, Color(0xFF93C5FD), 18.dp)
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
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(if (isTaskRunning) Color(0xFF5EEAD4) else Color(0xFF93C5FD)),
                )
                Text(
                    text = when {
                        isTaskRunning && stepCount > 0 -> "后台执行中 · 第 $stepCount 步"
                        isTaskRunning -> "后台执行中"
                        else -> "独立虚拟屏就绪"
                    },
                    style = SolType.Micro.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                    color = Color(0xFF93C5FD),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = taskTitle,
                style = SolType.BodyStrong.copy(fontSize = 13.5.sp),
                color = Color(0xFFF8FAFC),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = humanizedStep.headline,
                style = SolType.Micro.copy(fontSize = 11.5.sp),
                color = Color(0xB8CBD5E1),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (isTaskRunning) {
            Text(
                text = ai.sol.next.i18n.SolLabels.show("停止"),
                style = SolType.Micro.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                color = Color(0xFFFECACA),
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    .clip(SolShapes.Pill)
                    .background(Color(0x3DDC2626))
                    .border(0.75.dp, Color(0x66FCA5A5), SolShapes.Pill)
                    .clickable(onClick = onStopCurrentTask)
                    .padding(horizontal = 11.dp, vertical = 5.dp)
                    .testTag("orbit-live-stop-task"),
            )
        }
    }
}
