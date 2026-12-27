/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 */

package ai.sol.next.skydive

import ai.sol.next.SolNextApp
import ai.sol.next.canvas.MobileLiveTalk
import ai.sol.next.canvas.MobileVoiceBackend
import ai.sol.next.canvas.MobileVoiceControls
import ai.sol.next.canvas.orbit.rememberOrbitPalette
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolZeroBlindspotLocalizer
import ai.sol.next.i18n.solTr
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.os.SolVoiceSpectrumIndicator
import ai.sol.next.voice.SenseVoiceModelStatus
import ai.sol.next.voice.SolSenseVoiceModelManager
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.runtime.produceState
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SolOfficialSkydiveState.accountBadge(): String = when {
    connecting -> solTr("连接中", "Connecting")
    connected -> solTr("已连接 · Skydive", "Connected · Skydive")
    else -> solTr("已登录", "Signed in")
}

@Composable
internal fun OfficialSkydiveStatus(state: SolOfficialSkydiveState, accent: Color, error: Color) {
    if (state.canStop) {
        Text(
            text = state.statusText,
            color = accent,
            fontSize = 12.sp,
        )
    } else if (state.lastError != null) {
        Text(text = state.lastError, color = error, fontSize = 12.sp)
        // Starting the fallback service can still fail before it acquires a virtual screen.
        val universalOnScreen by remember {
            SolUniversalSkydiveService.state.map { it.active && it.activeSlotId != null }.distinctUntilChanged()
        }.collectAsState(initial = false)
        if (universalOnScreen) {
            Text(
                text = solTr("当前使用全模型虚拟屏模式", "Universal mode is running on the virtual screen"),
                color = accent,
                fontSize = 12.sp,
            )
        }
    } else {
        Text(
            text = solTr("启动时检查官方 Skydive 访问权限", "Skydive access is checked when you start a session"),
            color = accent,
            fontSize = 12.sp,
        )
    }
}

/**
 * Dual-mode Voice Screen Control panel inside `codex go`:
 *
 * 1. **Universal Voice Virtual-Screen Control (Works for ALL configured models)**:
 *    Works with any configured provider or BYOK model (DeepSeek, Claude, Gemini, OpenRouter,
 *    Ollama) — no ChatGPT official account required. Supports on-device offline SenseVoice-Small
 *    Pro, Android system speech recognition, or custom ASR models.
 * 2. **Official Native Skydive Live Mode**:
 *    Lets users sign in via 1-tap official ChatGPT PKCE OAuth (or Codex `auth.json`) and directly
 *    launch OpenAI's official native Skydive real-time voice & screen mode inside `codex go`.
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
    val language = LocalSolLanguage.current
    fun message(zh: String, en: String) = SolZeroBlindspotLocalizer.tr(language, zh, en)
    val accountState = resolvedApp?.auth?.account?.collectAsState()
    val currentOwnerId = remember(accountState?.value?.uid) {
        accountState?.value?.uid?.trim()?.takeIf { it.isNotEmpty() } ?: SolOpenAiPkceLogin.LOCAL_GUEST_OWNER_ID
    }
    val authRev by SolOpenAiPkceLogin.authRevision.collectAsState()
    val authSyncResultRaw by SolOpenAiPkceLogin.lastAuthSyncResult.collectAsState()
    val authSyncResult = authSyncResultRaw?.takeIf { it.ownerId == currentOwnerId }
    val authSnapshot by produceState(
        initialValue = Pair(false, null as String?),
        key1 = context,
        key2 = authRev,
        key3 = currentOwnerId,
    ) {
        value = withContext(Dispatchers.IO) {
            val hasAuth = SolOpenAiPkceLogin.hasOfficialChatGptAuth(context)
            val wsId = if (hasAuth) SolOpenAiPkceLogin(context).currentWorkspaceId() else null
            hasAuth to wsId
        }
    }
    val signedIn = authSnapshot.first
    val workspaceId = authSnapshot.second
    var retryingAuthSync by remember { mutableStateOf(false) }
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
        // ── CARD 1: Universal Skydive Live Mode (All Models — Full Joyride Parity) ──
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
                            text = solTr(
                                "全模型 Skydive 实时模式（DeepSeek / 自备密钥 / 多模态通用）",
                                "Universal Skydive Live Mode (All Models)",
                            ),
                            color = inkColor,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = solTr(
                                "丝滑悬浮光标 + 屏幕红圈涂鸦批注 + Android 13+ 无障碍直写 + 空间坐标与 OCR 融合 + 实时语音，纯文本（如 DeepSeek）与多模态模型均可用。",
                                "Gliding cursor, Screen Ink circles & captions, Android 13+ direct IME, OCR spatial map + live voice — works with text and multimodal models.",
                            ),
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
                    val headsetLabel = solTr(" · 耳机", " · Headset")
                    val route = if (!universalState.headsetActive) "" else headsetLabel
                    Text(solTr(phase.zh, phase.en) + route, color = accentColor, fontSize = 13.sp)
                    val transcript = universalState.lastUserTranscript
                    val reply = universalState.lastAiReply
                    if (transcript.isNotBlank()) Text(solTr("你 · ", "You · ") + transcript, color = mutedInkColor, fontSize = 12.sp, maxLines = 2)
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
                                solTr(
                                    "可选文字任务（留空直接进入实时语音 Skydive）",
                                    "Optional task prompt (leave blank for live voice)",
                                ),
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
                                    solTr("启动全模型实时语音 Skydive", "Start Live Skydive (Voice)")
                                } else {
                                    solTr("用全模型 Skydive 执行", "Run in Universal Skydive")
                                },
                            )
                        }
                    }
                    if (!a11yReady) {
                        Text(
                            text = solTr(
                                "请先在上方开启 codex go 无障碍服务即可一键启动。",
                                "Enable codex go Accessibility above first.",
                            ),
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
                                        solTr("取消静音", "Unmute Mic")
                                    } else {
                                        solTr("静音麦克风", "Mute Mic")
                                    },
                                )
                            }
                        }
                        Button(
                            onClick = { SolUniversalSkydiveService.stop(context) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(solTr("停止全模型 Skydive", "Stop Skydive"))
                        }
                    }
                }

                if (canPinWidget) {
                    TextButton(
                        onClick = { SolSkydiveWidget.requestPin(context) },
                    ) {
                        Text(
                            text = solTr(
                                "+ 固定桌面一键实时语音小组件（也支持下拉快捷磁贴）",
                                "+ Pin 1-Tap Skydive Widget to Home Screen",
                            ),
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
                        text = solTr(
                            "语音指挥后台虚拟屏（免官方账号 · 全模型通用）",
                            "Voice-Command Virtual Screens (All Models)",
                        ),
                        color = inkColor,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = solTr(
                            "无需 ChatGPT 官方账号，使用已配置的任意模型即可动口指挥后台虚拟屏自动执行任务、汇报进度、OCR 读屏与随时接管。",
                            "Speak to launch, steer, pause, check progress, or read background virtual screens with any configured model — no ChatGPT account required.",
                        ),
                        color = mutedInkColor,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                    val engineSummary = when (voiceBackend) {
                        MobileVoiceBackend.LOCAL_SENSEVOICE ->
                            solTr("语音引擎就绪：本机离线 SenseVoice（免联网/免谷歌）", "ASR Ready: On-device offline SenseVoice")
                        MobileVoiceBackend.SYSTEM_SPEECH ->
                            solTr("语音引擎就绪：手机系统语音识别（免配置）", "ASR Ready: Android System Speech Recognition")
                        MobileVoiceBackend.CLOUD_ASR ->
                            solTr("语音引擎就绪：自定义云端语音模型", "ASR Ready: Custom Voice Model")
                        MobileVoiceBackend.REALTIME_WS ->
                            solTr("语音引擎就绪：实时语音模型", "ASR Ready: Realtime Voice Model")
                        null ->
                            solTr(
                                "未检测到系统语音服务 — 可点击下方一键下载离线 SenseVoice（239MB）",
                                "No system ASR detected — tap below to download offline SenseVoice (239 MB)",
                            )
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
                            text = solTr(
                                "请先在上方完成一次无线调试或 Shizuku 连接，即可直接语音新建并指挥后台虚拟屏。",
                                "Connect Wireless Debugging / Shizuku above once to enable background virtual screens for voice commands.",
                            ),
                            color = mutedInkColor,
                            fontSize = 12.sp,
                        )
                    }

                    if (senseStatus !is SenseVoiceModelStatus.READY) {
                        when (val st = senseStatus) {
                            is SenseVoiceModelStatus.DOWNLOADING -> {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = solTr("正在下载离线 SenseVoice…", "Downloading offline SenseVoice…") +
                                            " ${(st.progress * 100).toInt()}% · ${st.activeMirror}",
                                        color = accentColor,
                                        fontSize = 12.sp,
                                    )
                                    LinearProgressIndicator(progress = { st.progress }, modifier = Modifier.fillMaxWidth())
                                }
                            }
                            is SenseVoiceModelStatus.VERIFYING -> {
                                Text(
                                    text = solTr("正在校验离线 SenseVoice 模型…", "Verifying offline SenseVoice…"),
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
                                        text = solTr(
                                            "安装离线 SenseVoice 语音包（239MB · 无谷歌服务也可用）",
                                            "Install Offline SenseVoice ASR (239 MB · No GMS)",
                                        ),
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
                            text = solTr("官方原生 Skydive 实时模式", "Official Native Skydive Live Mode"),
                            color = inkColor,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (signedIn) {
                                val ws = workspaceId?.take(12)?.let { " · $it" }.orEmpty()
                                solTr("ChatGPT 已登录", "Signed in to ChatGPT") + ws
                            } else {
                                solTr(
                                    "登录 ChatGPT 后可尝试启动官方 Skydive 实时语音与屏幕操控",
                                    "Sign in to ChatGPT to try Skydive voice and screen control",
                                )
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

                if (signedIn) {
                    OfficialSkydiveStatus(skydiveState, accentColor, Color(0xFFD93025))
                }

                val failedHomes = authSyncResult?.failedHomes.orEmpty()
                if (signedIn && failedHomes.isNotEmpty()) {
                    val isDarkSurface = (surfaceColor.red * 0.299f + surfaceColor.green * 0.587f + surfaceColor.blue * 0.114f) < 0.45f
                    val warnBg = if (isDarkSurface) Color(0xFF2D2212) else Color(0xFFFFF4E5)
                    val warnInk = if (isDarkSurface) Color(0xFFFBBF24) else Color(0xFFB45309)
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = warnBg,
                        border = BorderStroke(0.8.dp, warnInk.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = solTr("部分 Codex 目录登录态同步失败", "Some Codex directories failed to sync auth") + " (${failedHomes.size})",
                                color = warnInk,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = solTr(
                                    "点击重试同步以修复 Codex CLI/Web 登录态。",
                                    "Tap Retry sync to restore Codex CLI/Web sign-in.",
                                ),
                                color = mutedInkColor,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                            )
                            OutlinedButton(
                                enabled = !retryingAuthSync,
                                onClick = {
                                    if (retryingAuthSync) return@OutlinedButton
                                    retryingAuthSync = true
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            SolOpenAiPkceLogin.retrySyncCodexAuthHomes(context)
                                        }
                                        retryingAuthSync = false
                                        val toastMsg = if (res.allSucceeded) {
                                            message("Codex 目录同步已恢复", "Codex directory sync recovered")
                                        } else {
                                            message("部分 Codex 目录仍同步失败，请稍后重试", "Some Codex directories still failed to sync. Try again later.")
                                        }
                                        Toast.makeText(context, toastMsg, Toast.LENGTH_SHORT).show()
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = if (retryingAuthSync) solTr("同步中…", "Syncing…") else solTr("重试同步", "Retry sync"),
                                    color = warnInk,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }

                if (!signedIn) {
                    OutlinedButton(
                        onClick = {
                            SolSkydiveLaunchActivity.launchSignIn(context, switchWorkspace = false)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(solTr("官方 ChatGPT 一键登录（浏览器 PKCE）", "Sign In with ChatGPT (Browser PKCE)"))
                    }
                } else {
                    if (!skydiveState.canStop) {
                        OutlinedTextField(
                            value = taskDraft,
                            onValueChange = { taskDraft = it.take(1000) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = {
                                Text(
                                    solTr(
                                        "可选文字任务（留空直接进入实时语音模式）",
                                        "Optional task prompt (leave blank for live voice)",
                                    ),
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
                                        solTr("启动官方原生 Skydive", "Start Official Native Skydive")
                                    } else {
                                        solTr("用官方原生 Skydive 执行", "Run Task in Official Skydive")
                                    },
                                )
                            }
                        }
                        if (!a11yReady) {
                            Text(
                                text = solTr(
                                    "请先在上方开启 codex go 无障碍服务，再启动官方原生 Skydive。",
                                    "Enable codex go Accessibility above before launching Official Native Skydive.",
                                ),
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
                                            solTr("取消静音", "Unmute Mic")
                                        } else {
                                            solTr("静音麦克风", "Mute Mic")
                                        },
                                    )
                                }
                            }
                            Button(
                                onClick = { SolOfficialSkydiveService.stop(context) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(solTr("停止官方原生 Skydive", "Stop Official Native Skydive"))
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
                            Text(solTr("切换工作区", "Switch Workspace"), color = accentColor, fontSize = 12.sp)
                        }
                        TextButton(
                            onClick = {
                                SolOfficialSkydiveService.stop(context)
                                scope.launch(Dispatchers.IO) {
                                    SolOpenAiPkceLogin(context).signOut()
                                }
                            },
                        ) {
                            Text(solTr("退出官方账号", "Sign Out"), color = mutedInkColor, fontSize = 12.sp)
                        }
                    }
                }

                HorizontalDivider(color = mutedInkColor.copy(alpha = 0.14f))
                Text(
                    text = solTr(
                        "官方 Skydive 需要当前工作区具备访问权限。也可使用上方的全模型 Skydive。",
                        "Your workspace needs Skydive access. You can also use Universal Skydive above.",
                    ),
                    color = mutedInkColor,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                )
            }
        }
    }
}
