// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.superapp.managedVoice
import ai.sol.next.voice.SolSenseVoiceOnDeviceEngine
import ai.sol.next.voice.SolSenseVoiceModelManager
import ai.sol.next.voice.SolVoiceEngineMode
import ai.sol.next.i18n.LocalSolLanguage
import ai.sol.next.i18n.SolLanguage
import ai.sol.next.i18n.SolZeroBlindspotLocalizer
import ai.sol.next.i18n.solTr
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.UUID

internal fun mobileChatPath(value: String) =
    value.takeIf { it == "/" || it.matches(Regex("/thread/[A-Za-z0-9_-]{1,160}")) }.orEmpty()

/** One microphone session, one renderer, one chat. Wait for a matching user bubble
 * and final reply before enabling playback. Never retry a possibly submitted turn. */
internal class CodexConversationVoice(
    private val app: SolNextApp,
    private val scope: CoroutineScope,
    private val valid: () -> Boolean,
    private val post: (JSONObject) -> Unit,
    private val languageProvider: () -> SolLanguage,
    private val offerRetry: (String) -> Unit,
) {
    enum class Phase { IDLE, PREPARE, LISTEN, WAIT, READ, DESKTOP }
    var phase by mutableStateOf(Phase.IDLE)
        private set
    val active get() = phase != Phase.IDLE
    var line by mutableStateOf("")
        private set
    private var lineLocalizedPair by mutableStateOf<Pair<String, String>?>(null)
    private var mic: MobileLiveTalk? = null
    private var micId = ""
    var conversationId = ""
        private set
    private var timer: Job? = null
    private var id = ""
    private var path = ""
    private var current = ""
    private var profile = explicitConversationVoice(app)
    private var config = app.realtimeVoicePrefs.state.value
    private var engine: SolSenseVoiceOnDeviceEngine? = null
    private var route = SpeechPath.DEVICE
    private var relay: SponsoredSpeech? = null
    private var lastMeterAt = 0L
    private fun currentLanguage(): SolLanguage = languageProvider()
    private fun ok() = active && valid() && config == app.realtimeVoicePrefs.state.value && sameVoiceRoute(profile, explicitConversationVoice(app))
    private fun tr(zh: String, en: String) = SolZeroBlindspotLocalizer.tr(currentLanguage(), zh, en)
    private fun setLocalizedLine(zh: String, en: String) {
        lineLocalizedPair = zh to en
        line = tr(zh, en)
    }
    private fun setRawLine(text: String) {
        lineLocalizedPair = null
        line = text
    }
    fun displayLine(lang: SolLanguage = currentLanguage()): String =
        lineLocalizedPair?.let { (zh, en) -> SolZeroBlindspotLocalizer.tr(lang, zh, en) } ?: line

    private var micGrantPending = false
    fun startDesktop(target: String) {
        if (active || !valid() || target == "/" || mobileChatPath(target).isEmpty()) return
        config = app.realtimeVoicePrefs.state.value
        if (config.engineMode == SolVoiceEngineMode.LOCAL_ONLY) return
        profile = explicitConversationVoice(app)
        current = target
        path = target
        val token = UUID.randomUUID().toString()
        id = token
        phase = Phase.DESKTOP
        setLocalizedLine("正在请求桌面版语音…", "Requesting desktop voice…")
        micGrantPending = true
        timer = scope.launch {
            delay(15_000)
            if (token == id && micGrantPending) return@launch desktopUnavailable()
            delay(585_000)
            if (token == id) stop()
        }
        post(JSONObject().put("type","official-voice-open").put("path",target).put("id",token))
    }

    fun acceptDesktopMic(visiblePath: String): Boolean {
        if (!micGrantPending || phase != Phase.DESKTOP || current != visiblePath || !ok()) return false
        micGrantPending = false
        return true
    }

    fun desktopEvent(event: JSONObject) {
        if (phase != Phase.DESKTOP || event.optString("id") != id) return
        if (event.optString("type") == "official-voice-mic") {
            if (micGrantPending || !ok()) stop()
            else setLocalizedLine("麦克风已开启", "Microphone on")
        } else if (event.optBoolean("unavailable")) desktopUnavailable() else stop()
    }

    private fun desktopUnavailable() = stop(tr("此账号或设备暂时无法启动桌面语音，可使用当前对话语音",
        "Desktop voice unavailable for this account or device. Try voice in this chat."))

    fun start(target: String) {
        if (active || mobileChatPath(target).isEmpty() || !valid()) return
        path = target
        current = target
        profile = explicitConversationVoice(app)
        config = app.realtimeVoicePrefs.state.value
        conversationId = UUID.randomUUID().toString()
        phase = Phase.PREPARE
        val client = SponsoredSpeech(app)
        val input = configuredSpeechProfile(config, profile)
        timer = scope.launch {
            if (config.engineMode == SolVoiceEngineMode.CUSTOM_REALTIME_API &&
                (!config.customRealtimeConfigured || config.protocol != ai.sol.next.calls.CallVoiceProtocol.OPENAI_REALTIME)) {
                stop(tr("请配置 OpenAI 兼容实时语音，或选择本地语音", "Set up an OpenAI-compatible realtime model or use on-device voice."))
                return@launch
            }
            val realtime = MobileRealtimeWire.supports(input)
            val asr = app.managedVoice("transcription") != null || DockVoiceRoute.from(input)?.recognizes == true
            if (!realtime && !asr && !input?.voiceModel.isNullOrBlank() && DockVoiceRoute.from(input) == null &&
                !sharedTextVoice(app.ccSwitch.state.value, input)) {
                stop(tr("当前语音模型不支持实时转写，请更换模型", "Choose a supported realtime or transcription model."))
                return@launch
            }
            val offered = !asr && offerSponsoredSpeech(config, app.ccSwitch.state.value, input)
            val sponsored = offered && client.available()
            if (!ok()) { stop(); return@launch }
            route = speechPath(config.engineMode == SolVoiceEngineMode.LOCAL_ONLY, realtime, asr, sponsored)
            relay = client.takeIf { route == SpeechPath.SPONSORED }
            if (route == SpeechPath.DEVICE || route == SpeechPath.SPONSORED) {
                val ready = withContext(Dispatchers.IO) { SolSenseVoiceModelManager.isReady(app) }
                if (!ok()) { stop(); return@launch }
                if (ready) engine = SolSenseVoiceOnDeviceEngine(app)
                if (offered && !sponsored && !ready && !ai.sol.next.assist.SpokenRecognizer(app).localAvailable()) {
                    if (app.auth.sessionToken().isBlank()) {
                        stop(tr("请重新登录以使用实时语音", "Sign in again to use voice."))
                    } else {
                        stop()
                        offerRetry(target)
                    }
                    return@launch
                }
            }
            listen()
        }
    }

    fun navigated(target: String) {
        if (!active || current == target) return
        if (phase == Phase.WAIT && current == "/" && path == "/" && mobileChatPath(target).isNotEmpty()) {
            current = target // The first user turn can create a new thread. Require the renderer to bind it.
        } else stop()
    }

    private fun listen() {
        if (!ok()) return stop()
        phase = Phase.LISTEN
        when (route) {
            SpeechPath.SPONSORED -> setLocalizedLine("请直接开口说话", "Speak now")
            SpeechPath.DEVICE -> if (engine != null) setLocalizedLine("SenseVoice · 离线", "SenseVoice · Offline") else setLocalizedLine("系统离线语音", "On-device speech")
            else -> setRawLine(app.managedVoice("transcription")?.model?.displayName
                ?: configuredSpeechProfile(config, profile)?.voiceModel.orEmpty())
        }
        val token = UUID.randomUUID().toString()
        micId = token
        fun listening() = micId == token && ok()
        val talk = MobileLiveTalk(app, profile, phoneApproved = true,
            valid = ::listening, continuousChat = true,
            awaitingReply = { listening() && phase == Phase.WAIT },
            onInfo = {
                if (listening() && phase == Phase.LISTEN) setRawLine(it.take(100))
            },
            onMissedSpeech = {
                if (listening()) setLocalizedLine("没听清，请再说一遍", "I didn’t catch that. Please speak again.")
            },
            onPartial = { partial ->
                // MobileLiveTalk filters speaker feedback before this callback.
                if (listening()) {
                    if (phase == Phase.READ) resume()
                    setRawLine(partial.take(100))
                }
            },
            onText = { transcript ->
                if (listening()) {
                    if (MobileVoiceRules.isEndVoiceCommand(transcript, currentLanguage())) {
                        stop(tr("已结束语音", "Voice session ended"))
                        return@MobileLiveTalk
                    }
                    val halt = MobileVoiceRules.parse(transcript, currentLanguage()) == MobileUtterance.STOP
                    if (phase == Phase.READ) resume()
                    setRawLine(transcript)
                    if (phase == Phase.WAIT) {
                        // Same voice turn, including while its initial thread is still binding.
                        // Never launch a second turn on a timeout or uncertain delivery.
                        post(JSONObject().put("type","chat-voice-steer").put("id",id)
                            .put("request",UUID.randomUUID().toString())
                            .put("path",path).put("text",transcript).put("halt",halt))
                    } else if (phase == Phase.LISTEN && !halt) {
                        phase = Phase.WAIT
                        val turn = UUID.randomUUID().toString()
                        id = turn
                        timer = scope.launch {
                            delay(185_000)
                            if (turn == id && phase == Phase.WAIT) failed()
                        }
                        post(JSONObject().put("type","chat-voice-send").put("id",turn)
                            .put("path",path).put("text",transcript))
                    } else if (halt) setLocalizedLine("已停止朗读，正在听", "Listening")
                }
            },
            onEnd = { reason -> if (micId == token) {
                stop(if (reason.isBlank()) "" else tr(reason, "Voice session ended. Check your voice settings."))
            } },
            chatPath = route, chatProfile = configuredSpeechProfile(config, profile),
            sponsored = relay, localEngine = engine,
            onLevels = { bars ->
                val now = android.os.SystemClock.elapsedRealtime()
                if (listening() && bars.isNotEmpty() && now - lastMeterAt >= 80) {
                    lastMeterAt = now
                    val volume = bars.maxOrNull()?.coerceIn(0f,1f)?.toDouble() ?: 0.0
                    post(JSONObject().put("type","chat-level").put("levels",JSONObject()
                        .put("low",bars.first().toDouble()).put("mid",bars[bars.size / 2].toDouble())
                        .put("high",bars.last().toDouble()).put("overall",volume).put("codexScaleLevel",volume)))
                }
            },
        )
        mic = talk
        talk.start()
    }

    fun receive(event: JSONObject, visiblePath: String) {
        if (phase != Phase.WAIT || event.optString("id") != id) return
        val target = mobileChatPath(event.optString("path"))
        if (target.isEmpty() || target != visiblePath || !ok()) return stop()
        if (event.optString("type") == "chat-voice-bound") {
            if (path != "/" || target == "/" || target != current) return stop()
            path = target
            return
        }
        if (target != path || target != current) return stop()
        if (event.optString("type") == "chat-voice-steered") {
            if (!event.optBoolean("accepted")) return failed()
            if (event.optBoolean("halt")) {
                mic?.finishChatTurn()
                timer?.cancel()
                id = ""
                phase = Phase.LISTEN
                setLocalizedLine("已请求停止，请核对操作进度", "Stop requested. Check progress in chat.")
            } else setLocalizedLine("已补充 · 可以继续说", "Updated · Still listening")
            return
        }
        timer?.cancel()
        val text = event.optString("text").trim().take(3500)
        if (text.isEmpty()) return failed()
        mic?.finishChatTurn()
        phase = Phase.READ
        setRawLine(text)
        val token = id
        val talk = mic ?: return failed()
        talk.speak(text) { success ->
            if (token == id && phase == Phase.READ) {
                resume()
                if (!success) setLocalizedLine("朗读不可用，回复已保留在对话里", "Playback unavailable. See the reply in chat.")
            }
        }
    }

    fun resume() {
        if (phase != Phase.READ) return
        id = ""
        phase = Phase.LISTEN
        mic?.interrupt()
        setLocalizedLine("请继续说", "Listening")
    }

    private fun failed() {
        ai.sol.next.kernel.MobileDiagnostics.record(app, app.auth.account.value?.uid, "voice_error")
        // A missing result is a turn failure, not a revoked microphone grant.
        // Retire the generation so late ASR or a late renderer result cannot
        // submit anything into the next turn. Never replay an uncertain send.
        if (phase != Phase.WAIT || current != path || mic == null || !ok()) return stop()
        timer?.cancel()
        timer = null
        mic?.finishChatTurn()
        id = ""
        phase = Phase.LISTEN
        setLocalizedLine("请核对对话和草稿，未重发。正在听", "Check the chat and draft. Nothing resent. Listening.")
    }
    fun stop(reason: String = "") {
        if (phase == Phase.DESKTOP) post(JSONObject().put("type","official-voice-close").put("id",id))
        micGrantPending = false
        id = ""
        phase = Phase.IDLE
        timer?.cancel()
        mic?.close()
        micId = ""
        conversationId = ""
        relay = null
        engine?.let { old -> app.appScope.launch(Dispatchers.IO) { runCatching { old.close() } } }
        engine = null
        timer = null
        mic = null
        path = ""
        current = ""
        lineLocalizedPair = null
        line = ""
        if (reason.isNotBlank()) Toast.makeText(app, reason, Toast.LENGTH_SHORT).show()
    }
}

@Composable
internal fun ConversationVoiceBar(voice: CodexConversationVoice, dark: Boolean) {
    val activeLang = LocalSolLanguage.current
    val reading = voice.phase == CodexConversationVoice.Phase.READ
    val shownLine = voice.displayLine(activeLang)
    Surface(modifier = Modifier.statusBarsPadding().padding(12.dp).fillMaxWidth(),
        shape = RoundedCornerShape(22.dp), shadowElevation = 6.dp,
        color = if (dark) Color(0xff202b35) else Color(0xffedf6ff),
        contentColor = if (dark) Color.White else Color(0xff122d45)) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(when (voice.phase) {
                    CodexConversationVoice.Phase.DESKTOP -> solTr("Codex 桌面语音", "Codex desktop voice")
                    CodexConversationVoice.Phase.PREPARE -> solTr("正在连接语音", "Connecting voice")
                    CodexConversationVoice.Phase.READ -> solTr("朗读中 · 可打断", "Reading · Speak to interrupt")
                    CodexConversationVoice.Phase.WAIT -> solTr("执行中 · 可以继续说", "Working · Still listening")
                    else -> solTr("Codex 正在听", "Listening")
                }, fontSize = 15.sp)
                if (shownLine.isNotBlank()) Text(shownLine, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (reading) TextButton(onClick = voice::resume) { Text(solTr("跳过", "Skip")) }
            TextButton(onClick = { voice.stop() }) { Text(solTr("结束", "End"), color = if (dark) Color(0xffff9898) else Color(0xffaf3030)) }
        }
    }
}
