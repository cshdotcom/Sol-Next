// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.canvas.orbit.OrbitIcon
import ai.sol.next.canvas.orbit.OrbitIconKind
import ai.sol.next.canvas.orbit.OrbitPalette
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolLanguage
import ai.sol.next.i18n.SolZeroBlindspotLocalizer
import ai.sol.next.os.SolPermissionBootstrap
import ai.sol.next.os.SolVoiceSpectrum
import ai.sol.next.os.SolVoiceSpectrumIndicator
import ai.sol.next.voice.SenseVoiceModelStatus
import ai.sol.next.voice.SolSenseVoiceModelManager
import android.Manifest
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import ai.sol.next.superapp.SolCcSwitchStore
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Compatibility overload for callers still passing a legacy `english` flag; always uses the active locale. */
@Composable
@Suppress("UNUSED_PARAMETER")
internal fun MobileVoiceControls(
    app: SolNextApp,
    palette: OrbitPalette,
    slots: List<SlotView>,
    onSettings: (() -> Unit)? = null,
    header: Boolean = false,
    allowAutoSpawn: Boolean = false,
    fullWidthButton: Boolean = false,
    english: Boolean,
) = MobileVoiceControls(
    app = app,
    palette = palette,
    slots = slots,
    onSettings = onSettings,
    header = header,
    allowAutoSpawn = allowAutoSpawn,
    fullWidthButton = fullWidthButton,
    language = LocalSolLanguage.current,
)

/** No saved recording state. Permission grants do not act as consent to a different task. */
@Composable
internal fun MobileVoiceControls(
    app: SolNextApp,
    palette: OrbitPalette,
    slots: List<SlotView>,
    onSettings: (() -> Unit)? = null,
    header: Boolean = false,
    allowAutoSpawn: Boolean = false,
    fullWidthButton: Boolean = false,
    language: SolLanguage = LocalSolLanguage.current,
) {
    fun t(zh: String, en: String) = SolZeroBlindspotLocalizer.tr(language, zh, en)
    val helperConnected by app.bgHelper.connected.collectAsState()
    val livePool by app.vscreenPool.snapshot.collectAsState()
    val directCandidates = slots.filter { it.backendMode == "shell_vd" && it.displayId > 0 }
    val candidates = if (directCandidates.isNotEmpty() || !allowAutoSpawn) {
        directCandidates
    } else {
        livePool.slots.filter { it.backendMode == "shell_vd" && it.displayId > 0 }
    }
    if (candidates.isEmpty() && !(allowAutoSpawn && helperConnected)) return
    val life = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val scopeKey = if (header || fullWidthButton) "chat" else (candidates.firstOrNull()?.id ?: "spawn")
    var choose by remember(scopeKey) { mutableStateOf(false) }
    var target by remember(scopeKey) { mutableStateOf<SlotView?>(null) }
    var session by remember(scopeKey) { mutableStateOf<MobileTaskVoice?>(null) }
    var notice by remember(scopeKey) { mutableStateOf("") }
    var levels by remember(scopeKey) { mutableStateOf(List(SolVoiceSpectrum.BANDS) { 0f }) }
    var spawning by remember(scopeKey) { mutableStateOf(false) }

    fun message(s: String) {
        if (s.isNotBlank()) Toast.makeText(app, s, Toast.LENGTH_SHORT).show()
    }
    fun stop() {
        session?.close()
        session = null
        notice = ""
        levels = List(SolVoiceSpectrum.BANDS) { 0f }
        target = null
        choose = false
    }
    DisposableEffect(session) {
        val bound = session
        onDispose { bound?.close() }
    }
    DisposableEffect(life, scopeKey) {
        val observer = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_STOP) stop() }
        life.addObserver(observer)
        onDispose { life.removeObserver(observer) }
    }
    val selected = target
    val surface = selected?.let { wanted ->
        candidates.firstOrNull {
            it.id == wanted.id && it.displayId == wanted.displayId && it.previewEpoch == wanted.previewEpoch
        }
    }
    LaunchedEffect(selected, surface == null, spawning) {
        if (selected != null && surface == null && !spawning) stop()
    }
    val active = session != null

    fun triggerVoice() {
        if (active) {
            stop()
            return
        }
        when {
            candidates.size == 1 -> target = candidates.first()
            candidates.size > 1 -> choose = true
            allowAutoSpawn && helperConnected && !spawning -> {
                spawning = true
                scope.launch {
                    val created = withContext(Dispatchers.IO) {
                        runCatching { app.vscreenPool.createStandbySlot(requireDisplay = true) }.getOrNull()
                    }
                    spawning = false
                    if (created != null && created.backendMode == "shell_vd" && created.displayId > 0) {
                        target = created
                    } else {
                        message(t("暂无法新建虚拟屏，请检查无线调试连接", "Could not start a virtual screen. Check Wireless debugging."))
                    }
                }
            }
        }
    }

    val screenIdx = selected?.index?.toString().orEmpty()
    val label = if (active) {
        t("结束 %s 号屏语音", "Stop voice on Screen %s").replace("%s", screenIdx)
    } else {
        t("实时语音控制虚拟屏", "Voice control virtual screen")
    }
    val ink = if (active) palette.red else palette.blue

    if (fullWidthButton) {
        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = ::triggerVoice,
                    enabled = !spawning,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (active) palette.red else palette.blue,
                    ),
                    modifier = Modifier.weight(1f).testTag("mobile-task-mic"),
                ) {
                    Text(
                        when {
                            spawning -> t("正在新建后台虚拟屏…", "Starting Virtual Screen…")
                            active -> t("结束第 %s 屏语音", "Stop Voice (Screen %s)").replace("%s", screenIdx)
                            else -> t("开启语音指挥虚拟屏", "Start Voice Command on Virtual Screen")
                        },
                    )
                }
                if (active) {
                    SolVoiceSpectrumIndicator(levels = levels, color = palette.red)
                }
            }
            if (active && notice.isNotBlank()) {
                val localizedNotice = SolZeroBlindspotLocalizer.tr(language, notice, notice)
                Text(
                    text = "${t("屏", "Screen")} $screenIdx · $localizedNotice",
                    color = palette.ink,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(42.dp).clip(CircleShape).testTag("mobile-task-mic")
                    .semantics { contentDescription = label }
                    .clickable(enabled = !spawning, role = Role.Button, onClick = ::triggerVoice),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(32.dp).clip(CircleShape).background(ink.copy(alpha = .11f)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (spawning) {
                        CircularProgressIndicator(Modifier.size(14.dp), color = ink, strokeWidth = 1.6.dp)
                    } else {
                        OrbitIcon(OrbitIconKind.MIC, ink, 17.dp)
                    }
                }
            }
            if (active) {
                val localizedNotice = SolZeroBlindspotLocalizer.tr(language, notice, notice)
                SolVoiceSpectrumIndicator(
                    levels = levels,
                    color = palette.red,
                    width = 26.dp,
                    height = 16.dp,
                    modifier = Modifier.padding(end = 6.dp),
                )
                Box(
                    Modifier.widthIn(max = if (header) 120.dp else 86.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button) { message(localizedNotice) }
                        .padding(end = 4.dp, top = 3.dp, bottom = 3.dp),
                ) {
                    Text(
                        "${t("屏", "Screen")} $screenIdx · $localizedNotice",
                        color = palette.ink,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }
    }

    if (choose) {
        AlertDialog(
            onDismissRequest = { choose = false },
            title = { Text(t("选择要语音指挥的虚拟屏", "Choose Virtual Screen")) },
            text = {
                Column {
                    candidates.forEach { slot ->
                        TextButton(
                            onClick = {
                                choose = false
                                target = slot
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                "${t("虚拟屏", "Virtual screen")} ${slot.index}   ${slot.task.take(32)}",
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { choose = false }) { Text(t("取消", "Cancel")) }
            },
        )
    }

    if (active || selected == null || surface == null) return
    val routes by app.ccSwitch.state.collectAsState()
    val profile = remember(selected, routes) { SolCcSwitchStore.conversationVoiceProfile(routes) }
    val senseStatus by SolSenseVoiceModelManager.status.collectAsState()
    LaunchedEffect(Unit) { SolSenseVoiceModelManager.refreshStatus(app) }
    val backend = remember(selected, senseStatus) { MobileLiveTalk.resolveBackend(app, profile) }
    val phone = MobileLiveTalk.usesPhone(profile)
    val incoming = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) message(t("未开启麦克风。可在系统设置中授权，或继续打字。", "Microphone permission denied. Grant it in Settings or continue typing."))
        else message(t("已授权，请核对屏幕后点「开始语音」", "Permission granted. Check the screen and tap Start Voice."))
    }
    val explanation = when (backend) {
        MobileVoiceBackend.REALTIME_WS -> t(
            "语音和这块虚拟屏的变化画面将持续发给所选实时模型。说「看看屏幕」可听取解说。",
            "Audio and changed frames stream to your configured realtime voice model.",
        )
        MobileVoiceBackend.CLOUD_ASR -> t(
            "使用你配置的语音转写模型（免 ChatGPT 官方账号），可搭配任意对话模型驱动虚拟屏。",
            "Each utterance is transcribed by your configured ASR model (no ChatGPT account required).",
        )
        MobileVoiceBackend.LOCAL_SENSEVOICE -> t(
            "已启用本机离线 SenseVoice 神经语音（免联网、免谷歌服务、免 ChatGPT 官方账号），可搭配任意已配置模型指挥虚拟屏。",
            "On-device offline SenseVoice neural ASR ready — no ChatGPT account or cloud ASR required.",
        )
        MobileVoiceBackend.SYSTEM_SPEECH -> t(
            "使用手机语音识别（免 ChatGPT 官方账号，可搭配任意已配置模型指挥虚拟屏）；说「看看屏幕」可通过本机 OCR 语音播报画面内容。",
            "Uses Android system speech recognition — no ChatGPT account or paid voice model required.",
        )
        null -> t(
            "当前手机未检测到系统语音服务。可点击下方一键下载离线 SenseVoice（239MB，免谷歌服务/免官方账号），或在设置中配置任意语音模型。",
            "No system speech service found on this phone. Download offline SenseVoice (239 MB) below or configure a voice model.",
        )
    }
    val latestLanguage by rememberUpdatedState(language)
    val stopPhrase = remember(language) { MobileVoiceRules.endVoicePhrase(language) }
    AlertDialog(
        onDismissRequest = { target = null },
        title = {
            Text(
                t("语音指挥第 %s 号虚拟屏", "Voice Command · Screen %s").replace("%s", selected.index.toString()),
            )
        },
        containerColor = palette.menuBg,
        titleContentColor = palette.ink,
        textContentColor = palette.ink2,
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    if (selected.taskActive) "${t("进行中", "In progress")} · ${selected.task.take(84)}"
                    else t(
                        "直接说出要在这块后台虚拟屏上执行的任务（如「打开设置看看电量」）。",
                        "Speak any task to launch on this background virtual screen.",
                    ),
                    fontSize = 15.sp,
                    color = palette.ink,
                )
                Text(
                    t(
                        "支持口令：「暂停」「继续执行」「汇报进度」「看看屏幕」「停止任务」，也可随时口头补充要求。",
                        "Say \"Pause\", \"Resume\", \"Progress\", \"What do you see\", or \"Stop task\" anytime.",
                    ),
                    fontSize = 13.5.sp,
                )
                Text(explanation, fontSize = 12.5.sp)
                Text(
                    t(
                        "说「%s」或点红色语音键可关麦，后台虚拟屏任务会继续运行。涉及支付/确认的步骤仍需手动核对。",
                        "Say \"%s\" or tap the red mic to mute while keeping the virtual screen running. Payment and confirmation steps still require manual review.",
                    ).replace("%s", stopPhrase),
                    fontSize = 12.5.sp,
                )
                if (phone && senseStatus !is SenseVoiceModelStatus.READY) {
                    when (val st = senseStatus) {
                        is SenseVoiceModelStatus.DOWNLOADING -> {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    t(
                                        "正在下载离线 SenseVoice（%1\$d%% · %2\$s）…",
                                        "Downloading offline SenseVoice… %1\$d%% (%2\$s)",
                                    )
                                        .replace("%1\$d%%", "${(st.progress * 100).toInt()}%")
                                        .replace("%2\$s", st.activeMirror),
                                    fontSize = 12.sp,
                                    color = palette.blue,
                                )
                                LinearProgressIndicator(progress = { st.progress }, modifier = Modifier.fillMaxWidth())
                            }
                        }
                        is SenseVoiceModelStatus.VERIFYING -> {
                            Text(
                                t("正在校验离线语音模型完整性…", "Verifying SenseVoice SHA-256…"),
                                fontSize = 12.sp,
                                color = palette.blue,
                            )
                        }
                        else -> {
                            OutlinedButton(
                                onClick = {
                                    scope.launch { SolSenseVoiceModelManager.downloadModel(app) }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    t(
                                        "下载离线 SenseVoice 语音包（239MB · 免谷歌/免联网）",
                                        "Download Offline SenseVoice (239 MB)",
                                    ),
                                    fontSize = 12.sp,
                                )
                            }
                        }
                    }
                }
                if (onSettings != null) {
                    TextButton(onClick = {
                        target = null
                        onSettings()
                    }) {
                        Text(
                            if (phone) t("配置自定义语音模型", "Configure Custom Voice Model")
                            else t("更改语音模型", "Change Voice Model"),
                            color = palette.blue,
                        )
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { target = null }) {
                Text(t("取消", "Cancel"), color = palette.ink2)
            }
        },
        confirmButton = {
            TextButton(
                enabled = backend != null,
                onClick = {
                    when {
                        !MobileVoiceRules.sameTurn(surface, selected) || life.currentState != Lifecycle.State.RESUMED -> {
                            target = null
                            message(t("屏幕或任务已变化，请重新选择。等待确认时请使用手动操作。", "Screen or task changed. Please select again. Use manual control while waiting for confirmation."))
                        }
                        !SolPermissionBootstrap.hasMicrophonePermission(app) -> incoming.launch(Manifest.permission.RECORD_AUDIO)
                        MobileLiveTalk.busy() -> message(t("请先结束另一段语音", "Finish the active voice session first"))
                        else -> {
                            val talk = MobileTaskVoice(
                                app = app,
                                target = selected,
                                profile = profile,
                                feedback = { notice = it },
                                ended = { reason ->
                                    session = null
                                    target = null
                                    notice = ""
                                    levels = List(SolVoiceSpectrum.BANDS) { 0f }
                                    message(if (reason.isBlank()) "" else SolZeroBlindspotLocalizer.tr(latestLanguage, reason, reason))
                                },
                                onLevels = { levels = it },
                            )
                            session = talk
                            talk.start()
                        }
                    }
                },
            ) {
                Text(
                    t("开始语音", "Start Voice"),
                    color = if (backend != null) palette.blue else palette.ink3,
                )
            }
        },
    )
}
