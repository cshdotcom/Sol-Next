/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 */

package ai.sol.next.skydive

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.MobileLiveTalk
import ai.sol.next.canvas.MobileVoiceBackend
import ai.sol.next.canvas.MobileVoiceControls
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.os.SolVoiceSpectrumIndicator
import ai.sol.next.voice.SenseVoiceModelStatus
import ai.sol.next.voice.SolSenseVoiceModelManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * Dual-mode Voice Screen Control panel inside `codex go`:
 *
 * 1. **Universal Voice Virtual-Screen Control (Recommended · Works for ALL users)**:
 *    Works with `codex go`'s built-in free trial credit OR any BYOK model (DeepSeek, Claude,
 *    Gemini, OpenRouter, Ollama) — **no ChatGPT official account required**. Supports on-device
 *    offline SenseVoice-Small Pro, Android system speech recognition, or custom ASR models.
 * 2. **Official Skydive Live Mode (Optional Experimental)**:
 *    Lets users with an eligible official ChatGPT account sign in via 1-tap PKCE OAuth and launch
 *    OpenAI's official Skydive real-time voice & screen mode directly inside `codex go`.
 */
@Composable
fun SolOfficialSkydivePanel(
    english: Boolean,
    surfaceColor: Color,
    inkColor: Color,
    mutedInkColor: Color,
    accentColor: Color,
    modifier: Modifier = Modifier,
    app: SolNextApp? = null,
) {
    val context = LocalContext.current
    val resolvedApp = app ?: (context.applicationContext as? SolNextApp)
    val scope = rememberCoroutineScope()
    val login = remember(context) { SolOpenAiPkceLogin(context) }
    val authRev by SolOpenAiPkceLogin.authRevision.collectAsState()
    val signedIn = remember(authRev) { login.signedIn }
    val workspaceId = remember(authRev) { login.currentWorkspaceId() }
    val skydiveState by SolOfficialSkydiveService.state.collectAsState()
    val universalState by SolUniversalSkydiveService.state.collectAsState()
    var taskDraft by remember { mutableStateOf("") }
    var universalTaskDraft by remember { mutableStateOf("") }
    val a11yReady = SolOsAccessibilityService.instance != null
    val canPinWidget = remember(context) { SolSkydiveWidget.isPinSupported(context) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ── CARD 1: Universal Skydive Live Mode (DeepSeek / Free Trial Credit / Multimodal — Full Joyride Parity!) ──
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = surfaceColor,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (english) {
                                "Universal Skydive Live Mode (All Models)"
                            } else {
                                "全模型 Skydive 实时模式（DeepSeek / 免费额度 / 多模态通用）"
                            },
                            color = inkColor,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (english) {
                                "Gliding cursor, Screen Ink circles & captions, Android 13+ direct IME, OCR spatial map + live voice — no ChatGPT Pro needed."
                            } else {
                                "丝滑悬浮光标 + 屏幕红圈涂鸦批注 + Android 13+ 无障碍直写 + 空间坐标与 OCR 融合 + 实时语音，纯文本（如 DeepSeek）与多模态模型均可用。"
                            },
                            color = mutedInkColor,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                        )
                    }
                    if (universalState.active && universalState.voiceMode) {
                        val uLevels by SolUniversalSkydiveService.voiceLevels.collectAsState()
                        SolVoiceSpectrumIndicator(
                            levels = uLevels,
                            color = accentColor,
                        )
                    }
                }

                if (universalState.active && universalState.voiceMode) {
                    val phase = universalState.voicePhase
                    val route = if (!universalState.headsetActive) "" else if (english) " · Headset" else " · 耳机"
                    Text((if (english) phase.en else phase.zh) + route, color = accentColor, fontSize = 13.sp)
                    val transcript = universalState.lastUserTranscript
                    val reply = universalState.lastAiReply
                    if (transcript.isNotBlank()) Text((if (english) "You · " else "你 · ") + transcript, color = mutedInkColor, fontSize = 12.sp, maxLines = 2)
                    if (reply.isNotBlank() && reply != universalState.statusText) {
                        Text("codex go · " + reply, color = mutedInkColor, fontSize = 12.sp, maxLines = 3)
                    }
                }
                if (universalState.statusText.isNotBlank()) {
                    Text(
                        text = universalState.statusText,
                        color = if (universalState.lastError != null) Color(0xFFD93025) else accentColor,
                        fontSize = 12.5.sp,
                    )
                }

                if (!universalState.active) {
                    OutlinedTextField(
                        value = universalTaskDraft,
                        onValueChange = { universalTaskDraft = it.take(1000) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = {
                            Text(
                                if (english) "Optional task prompt (leave blank for live voice)"
                                else "可选文字任务（留空直接进入实时语音 Skydive）",
                                fontSize = 12.sp,
                            )
                        },
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                SolSkydiveLaunchActivity.launchUniversalSkydive(
                                    context = context,
                                    task = universalTaskDraft.trim(),
                                    captureScreen = true,
                                )
                            },
                            enabled = a11yReady,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                if (universalTaskDraft.isBlank()) {
                                    if (english) "Start Live Skydive (Voice)" else "启动全模型实时语音 Skydive"
                                } else {
                                    if (english) "Run in Universal Skydive" else "用全模型 Skydive 执行"
                                },
                            )
                        }
                    }
                    if (!a11yReady) {
                        Text(
                            text = if (english) "Enable codex go Accessibility above first."
                            else "请先在上方开启 codex go 无障碍服务即可一键启动。",
                            color = mutedInkColor,
                            fontSize = 12.sp,
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (universalState.voiceMode) {
                            OutlinedButton(
                                onClick = { SolUniversalSkydiveService.setMuted(!universalState.muted) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    if (universalState.muted) {
                                        if (english) "Unmute Mic" else "取消静音"
                                    } else {
                                        if (english) "Mute Mic" else "静音麦克风"
                                    },
                                )
                            }
                        }
                        Button(
                            onClick = { SolUniversalSkydiveService.stop(context) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (english) "Stop Skydive" else "停止全模型 Skydive")
                        }
                    }
                }

                if (canPinWidget) {
                    TextButton(
                        onClick = { SolSkydiveWidget.requestPin(context) },
                    ) {
                        Text(
                            text = if (english) "+ Pin 1-Tap Skydive Widget to Home Screen" else "+ 固定桌面一键实时语音小组件（也支持下拉快捷磁贴）",
                            color = accentColor,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
        }

        if (resolvedApp != null) {
            val helperConnected by resolvedApp.bgHelper.connected.collectAsState()
            val poolState by resolvedApp.vscreenPool.snapshot.collectAsState()
            val ccState by resolvedApp.ccSwitch.state.collectAsState()
            val senseStatus by SolSenseVoiceModelManager.status.collectAsState()
            LaunchedEffect(resolvedApp) { SolSenseVoiceModelManager.refreshStatus(resolvedApp) }
            val voiceProfile = remember(resolvedApp, ccState) { resolvedApp.ccSwitch.explicitModuleProfile("voice") }
            val voiceBackend = remember(resolvedApp, voiceProfile, senseStatus) {
                MobileLiveTalk.resolveBackend(resolvedApp, voiceProfile)
            }
            val dark = (surfaceColor.red * 0.299f + surfaceColor.green * 0.587f + surfaceColor.blue * 0.114f) < 0.45f
            val orbitPalette = rememberOrbitPalette(dark)

            Surface(
                shape = RoundedCornerShape(18.dp),
                color = surfaceColor,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = if (english) {
                            "Voice-Command Virtual Screens (No ChatGPT Needed)"
                        } else {
                            "语音指挥后台虚拟屏（免官方账号 · 全模型通用）"
                        },
                        color = inkColor,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (english) {
                            "Speak to launch, steer, pause, check progress, or read background virtual screens using built-in free trial credit or any BYOK model (no ChatGPT Pro required)."
                        } else {
                            "无需 ChatGPT 官方账号，使用内置免费体验额度或任意 BYOK 模型，即可动口指挥后台虚拟屏自动执行任务、汇报进度、OCR 读屏与随时接管。"
                        },
                        color = mutedInkColor,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                    val engineSummary = when (voiceBackend) {
                        MobileVoiceBackend.LOCAL_SENSEVOICE ->
                            if (english) "ASR Ready: On-device offline SenseVoice" else "语音引擎就绪：本机离线 SenseVoice（免联网/免谷歌）"
                        MobileVoiceBackend.SYSTEM_SPEECH ->
                            if (english) "ASR Ready: Android System Speech Recognition" else "语音引擎就绪：手机系统语音识别（免配置）"
                        MobileVoiceBackend.CLOUD_ASR ->
                            if (english) "ASR Ready: Custom Voice Model" else "语音引擎就绪：自定义云端语音模型"
                        MobileVoiceBackend.REALTIME_WS ->
                            if (english) "ASR Ready: Realtime Voice Model" else "语音引擎就绪：实时语音模型"
                        null ->
                            if (english) "No system ASR detected — tap below to download offline SenseVoice (239 MB)"
                            else "未检测到系统语音服务 — 可点击下方一键下载离线 SenseVoice（239MB）"
                    }
                    Text(
                        text = engineSummary,
                        color = if (voiceBackend != null) accentColor else Color(0xFFD93025),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )

                    if (helperConnected) {
                        MobileVoiceControls(
                            app = resolvedApp,
                            palette = orbitPalette,
                            slots = poolState.slots,
                            allowAutoSpawn = true,
                            fullWidthButton = true,
                            english = english,
                        )
                    } else {
                        Text(
                            text = if (english) {
                                "Connect Wireless Debugging / Shizuku above once to enable background virtual screens for voice commands."
                            } else {
                                "请先在上方完成一次无线调试或 Shizuku 连接，即可直接语音新建并指挥后台虚拟屏。"
                            },
                            color = mutedInkColor,
                            fontSize = 12.sp,
                        )
                    }

                    if (senseStatus !is SenseVoiceModelStatus.READY) {
                        when (val st = senseStatus) {
                            is SenseVoiceModelStatus.DOWNLOADING -> {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = if (english) {
                                            "Downloading offline SenseVoice… ${(st.progress * 100).toInt()}%"
                                        } else {
                                            "正在下载离线 SenseVoice（${(st.progress * 100).toInt()}% · ${st.activeMirror}）"
                                        },
                                        color = accentColor,
                                        fontSize = 12.sp,
                                    )
                                    LinearProgressIndicator(progress = { st.progress }, modifier = Modifier.fillMaxWidth())
                                }
                            }
                            is SenseVoiceModelStatus.VERIFYING -> {
                                Text(
                                    text = if (english) "Verifying offline SenseVoice…" else "正在校验离线 SenseVoice 模型…",
                                    color = accentColor,
                                    fontSize = 12.sp,
                                )
                            }
                            else -> {
                                OutlinedButton(
                                    onClick = { scope.launch { SolSenseVoiceModelManager.downloadModel(resolvedApp) } },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = if (english) {
                                            "Install Offline SenseVoice ASR (239 MB · No GMS)"
                                        } else {
                                            "安装离线 SenseVoice 语音包（239MB · 无谷歌服务也可用）"
                                        },
                                        fontSize = 12.sp,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(18.dp),
            color = surfaceColor,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (english) "Official Skydive Live Mode (Experimental)" else "官方 Skydive 实时模式（实验）",
                            color = inkColor,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (signedIn) {
                                val ws = workspaceId?.take(12)?.let { " · $it" }.orEmpty()
                                if (english) "Official account connected$ws" else "已连接官方账号$ws"
                            } else {
                                if (english) "Sign in with your ChatGPT account to use official Skydive directly"
                                else "使用你的官方账号一键登录，即可直接体验官方 Skydive 实时语音与屏幕操控"
                            },
                            color = mutedInkColor,
                            fontSize = 12.sp,
                        )
                    }
                    if (skydiveState.active && skydiveState.voiceMode) {
                        val oLevels by SolOfficialSkydiveService.voiceLevels.collectAsState()
                        SolVoiceSpectrumIndicator(
                            levels = oLevels,
                            color = accentColor,
                        )
                    }
                }

                if (skydiveState.statusText.isNotBlank()) {
                    Text(
                        text = skydiveState.statusText,
                        color = if (skydiveState.lastError != null) Color(0xFFD93025) else accentColor,
                        fontSize = 12.5.sp,
                    )
                }

                if (!signedIn) {
                    OutlinedButton(
                        onClick = {
                            SolSkydiveLaunchActivity.launchSignIn(context, switchWorkspace = false)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (english) "One-Tap Official Sign-In (PKCE)" else "一键官方账号登录（浏览器 PKCE）")
                    }
                } else {
                    if (!skydiveState.active) {
                        OutlinedTextField(
                            value = taskDraft,
                            onValueChange = { taskDraft = it.take(1000) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = {
                                Text(
                                    if (english) "Optional task prompt (leave blank for live voice)"
                                    else "可选文字任务（留空直接进入实时语音模式）",
                                    fontSize = 12.sp,
                                )
                            },
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = { SolSkydiveLaunchActivity.launchSkydive(context, taskDraft.trim()) },
                                enabled = a11yReady,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    if (taskDraft.isBlank()) {
                                        if (english) "Start Live Voice Skydive" else "启动官方 Skydive 语音"
                                    } else {
                                        if (english) "Run Task in Skydive" else "用官方 Skydive 执行"
                                    },
                                )
                            }
                        }
                        if (!a11yReady) {
                            Text(
                                text = if (english) "Enable codex go Accessibility above before launching Official Skydive."
                                else "请先在上方开启 codex go 无障碍服务，再启动官方 Skydive。",
                                color = mutedInkColor,
                                fontSize = 12.sp,
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (skydiveState.voiceMode) {
                                OutlinedButton(
                                    onClick = { SolOfficialSkydiveService.setMuted(!skydiveState.muted) },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        if (skydiveState.muted) {
                                            if (english) "Unmute Mic" else "取消静音"
                                        } else {
                                            if (english) "Mute Mic" else "静音麦克风"
                                        },
                                    )
                                }
                            }
                            Button(
                                onClick = { SolOfficialSkydiveService.stop(context) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(if (english) "Stop Session" else "停止官方 Skydive")
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        TextButton(
                            onClick = {
                                SolSkydiveLaunchActivity.launchSignIn(context, switchWorkspace = true)
                            },
                        ) {
                            Text(if (english) "Switch Workspace" else "切换工作区", color = accentColor, fontSize = 12.sp)
                        }
                        TextButton(
                            onClick = {
                                SolOfficialSkydiveService.stop(context)
                                login.signOut()
                            },
                        ) {
                            Text(if (english) "Sign Out" else "退出官方账号", color = mutedInkColor, fontSize = 12.sp)
                        }
                    }
                }

                HorizontalDivider(color = mutedInkColor.copy(alpha = 0.14f))
                Text(
                    text = if (english) {
                        "Optional experimental adapter for eligible ChatGPT Skydive accounts. Non-ChatGPT users can use the Universal Voice Virtual-Screen mode above with built-in free credit or any BYOK model."
                    } else {
                        "说明：官方 Skydive 模式为可选实验能力，需使用已开通官方权限的账号；非官方账号用户可直接使用上方「语音指挥后台虚拟屏」，免费体验额度与任意模型均可用。"
                    },
                    color = mutedInkColor,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                )
            }
        }
    }
}
