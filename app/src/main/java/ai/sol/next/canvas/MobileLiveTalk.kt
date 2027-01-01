// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.assist.SpokenRecognizer
import ai.sol.next.canvas.MobileRealtimeWire.Event
import ai.sol.next.os.SolVoiceBars
import ai.sol.next.os.SolVoiceSpectrum
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import ai.sol.next.superapp.transcribeAudio
import ai.sol.next.voice.SolAsrResult
import ai.sol.next.voice.SolFreeCloudVoice
import ai.sol.next.voice.SolSenseVoiceModelManager
import ai.sol.next.voice.SolSenseVoiceOnDeviceEngine
import ai.sol.next.voice.SolVoiceEngineMode
import ai.sol.next.voice.encodePcm16ToWav
import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.PowerManager
import android.os.SystemClock
import android.speech.SpeechRecognizer
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first

/** Active voice recognition backend chosen for a virtual-screen voice session. */
internal enum class MobileVoiceBackend {
    REALTIME_WS,
    CLOUD_ASR,
    LOCAL_SENSEVOICE,
    SYSTEM_SPEECH,
}

/** User-started continuous chat and floating Skydive remain bound to their
 * controls, login, target and microphone grant. Other voice tools have a deadline. */
internal class MobileVoiceTimeout(private val started: Long) {
    private var lastHeard = started
    fun activity(now: Long) { lastHeard = now }
    fun expired(now: Long, awaitingReply: Boolean = false, foregroundChat: Boolean = false,
                dockSkydive: Boolean = false): Boolean {
        if (foregroundChat || dockSkydive) return false
        if (awaitingReply) activity(now)
        return now - lastHeard >= 60_000L || now - started >= 600_000L
    }
}

/** The initial utterance and its corrections share a generation until the reply
 * or stop arrives. A transcript from an older generation cannot start a new chat
 * turn, interrupt fresh playback or update the new turn's caption. */
internal class MobileChatUtterances {
    @Volatile var generation = 0L
        private set
    fun finishTurn() { generation++ }
    fun current(stamp: Long?) = stamp == generation

    // MobileRealtimeWire delivers finals in capture order, including empty ones.
    private class Entry(val stamp: Long, val capture: MobilePlaybackGuard.Capture?)
    private val wire = ArrayDeque<Entry>()
    private var open = false
    fun started(onset: Long = generation, capture: MobilePlaybackGuard.Capture? = null) {
        wire.addLast(Entry(onset, capture))
        open = true
    }
    fun ended() {
        if (!open) wire.addLast(Entry(-1L, null)) // No trustworthy onset for this utterance.
        open = false
    }
    fun latest() = wire.lastOrNull()?.stamp
    fun latestCapture() = wire.lastOrNull()?.capture
    fun firstCapture() = wire.firstOrNull()?.capture
    fun completed(): Long? {
        val stamp = wire.removeFirstOrNull()?.stamp
        if (wire.isEmpty()) open = false
        return stamp
    }
}

/** Only a recognition request can be retried. Never repeat a chat action.
 * A temporary outage consumes just this clip. Do not upload queued corrections
 * after their answer, or send an old clip when a rate limit expires. */
internal class ConversationAsr(private val clock: () -> Long) {
    private var throttledUntil = 0L

    suspend fun recognize(current: () -> Boolean, upload: suspend () -> String): String? {
        repeat(2) { attempt ->
            currentCoroutineContext().ensureActive()
            if (!current() || clock() < throttledUntil) return null
            try {
                return upload().takeIf { current() }
            } catch (error: java.io.IOException) {
                currentCoroutineContext().ensureActive()
                if (error is javax.net.ssl.SSLException) throw error
                if (error is SpeechServiceError) {
                    when (error.status) {
                        429 -> { throttledUntil = clock() + 5_000L; return null }
                        413, 422 -> return null
                        408, 500, 502, 503, 504 -> Unit
                        else -> throw error
                    }
                }
                if (attempt == 0 && current()) delay(160L)
            }
        }
        return null
    }
}

/** A chat accepts one utterance, then waits for a reply. Only an empty
 * transcription reopens the mic in that turn. Continuous screen control can
 * buffer corrections, but pauses capture before the bounded queue overflows. */
internal class MobileVoiceClips(singleTurn: Boolean, capacity: Int) {
    val audio = Channel<ByteArray>(if (singleTurn) Channel.RENDEZVOUS else capacity)
    private val retry = if (singleTurn) Channel<Unit>(Channel.RENDEZVOUS) else null

    suspend fun submit(bytes: ByteArray, pause: () -> Unit, resume: () -> Unit) {
        if (retry == null && audio.trySend(bytes).isSuccess) return
        pause()
        audio.send(bytes)
        retry?.receive()
        currentCoroutineContext().ensureActive()
        resume()
    }

    suspend fun missed() { retry?.send(Unit) }
}

/** A user-initiated, foreground conversation. Main thread owns all state and delivery.
 * Never reuse a connection, an audio buffer or a callback across sessions. */
internal class MobileLiveTalk(
    private val app:SolNextApp,
    private val profile:ProviderProfile?,
    private val phoneApproved:Boolean,
    private val valid:()->Boolean,
    private val onInfo:(String)->Unit,
    private val onText:(String)->Unit,
    private val onEnd:(String)->Unit,
    private val onAnswer:(String)->Unit = {},
    private val onBeginning:()->Unit = {},
    private val onLevels:(List<Float>)->Unit = {},
    private val chatPath: SpeechPath? = null,
    private val chatProfile: ProviderProfile? = null,
    private val sponsored: SponsoredSpeech? = null,
    private val localEngine: SolSenseVoiceOnDeviceEngine? = null,
    private val onMissedSpeech: () -> Unit = {},
    private val continuousChat: Boolean = false,
    private val onPartial: ((String) -> Unit)? = null,
    private val awaitingReply: () -> Boolean = { false },
    private val dockTask: Boolean = false,
) {
    companion object {
        private var active:MobileLiveTalk? = null
        fun busy() = active != null
        fun usesPhone(p:ProviderProfile?) = !MobileRealtimeWire.supports(p) && DockVoiceRoute.from(p)?.recognizes != true

        /** Pure backend selection prioritizing explicit user config, then offline SenseVoice, then system ASR. */
        internal fun selectBackend(
            hasRealtime: Boolean,
            hasCloudAsr: Boolean,
            hasSenseVoice: Boolean,
            hasSystemSpeech: Boolean,
            phoneApproved: Boolean,
            localOnly: Boolean = false,
            hasOnDeviceSpeech: Boolean = false,
        ): MobileVoiceBackend? = when {
            localOnly && hasSenseVoice -> MobileVoiceBackend.LOCAL_SENSEVOICE
            localOnly && hasOnDeviceSpeech -> MobileVoiceBackend.SYSTEM_SPEECH
            localOnly -> null
            hasRealtime -> MobileVoiceBackend.REALTIME_WS
            hasCloudAsr -> MobileVoiceBackend.CLOUD_ASR
            phoneApproved && hasSenseVoice -> MobileVoiceBackend.LOCAL_SENSEVOICE
            phoneApproved && hasSystemSpeech -> MobileVoiceBackend.SYSTEM_SPEECH
            else -> null
        }

        internal fun resolveBackend(
            app: SolNextApp,
            profile: ProviderProfile?,
            phoneApproved: Boolean = usesPhone(profile),
        ): MobileVoiceBackend? {
            val localOnly = app.realtimeVoicePrefs.state.value.engineMode == SolVoiceEngineMode.LOCAL_ONLY
            val recognizer = SpokenRecognizer(app)
            val hasRealtime = !localOnly && profile != null && MobileRealtimeWire.supports(profile)
            val hasCloudAsr = !localOnly && DockVoiceRoute.from(profile)?.recognizes == true
            val hasSenseVoice = SolSenseVoiceModelManager.isReady(app)
            val hasSystemSpeech = !localOnly && recognizer.hasUsableSystemService()
            return selectBackend(hasRealtime, hasCloudAsr, hasSenseVoice, hasSystemSpeech, phoneApproved,
                localOnly, localOnly && recognizer.localAvailable())
        }

        internal fun pcm16LeToShortArray(pcm: ByteArray): ShortArray {
            val count = pcm.size / 2
            val out = ShortArray(count)
            for (i in 0 until count) {
                val lo = pcm[i * 2].toInt() and 0xFF
                val hi = pcm[i * 2 + 1].toInt() shl 8
                out[i] = (lo or hi).toShort()
            }
            return out
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val policy = MobileVoicePolicy(app)
    private val recognizer = SpokenRecognizer(app)
    private val speaker = MobileDockVoice(app, sponsored = if (policy.localOnly) null else sponsored, onlyDevice = policy.localOnly, offlineReader = chatPath != null)
    private val voiceBars = SolVoiceBars()
    private var spectrum: SolVoiceSpectrum? = null
    private var senseVoice: SolSenseVoiceOnDeviceEngine? = null
    private var wire:MobileRealtimeWire?=null
    private var mic:DockMic?=null
    private val account=app.auth.account.value?.let { it.uid to it.loggedInAtMs }
    private val power=app.getSystemService(PowerManager::class.java)
    private val keys=app.getSystemService(KeyguardManager::class.java)
    private val playback = MobilePlaybackGuard()
    private val playing get() = playback.playing
    private lateinit var timeout: MobileVoiceTimeout
    private val chat = if (continuousChat && chatPath != null) MobileChatUtterances() else null
    private val wireTurns = chat ?: MobileChatUtterances()
    private fun captureOnset() = playback.capture(chat?.generation, now())
    fun finishChatTurn() { chat?.finishTurn() }
    private var lastText=""
    private var deliveredAt=0L
    private var silentTurns=0
    private var watchdog:Job?=null
    private val ready = CompletableDeferred<Unit>()
    @Volatile private var closed=false
    val streaming get() = wire != null && ready.isCompleted && !closed
    private fun now()=SystemClock.elapsedRealtime()
    private fun activeLanguage() = ai.sol.next.i18n.SolI18n.resolveForContext(app, app.settings.appLanguage.value)
    private fun usable() = !closed && active===this && account!=null && policy.current() && valid() &&
        app.auth.account.value?.let { it.uid to it.loggedInAtMs }==account &&
        app.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED &&
        power?.isInteractive==true && keys?.isKeyguardLocked==false &&
        sameVoiceRoute(profile, if (chatPath != null) explicitConversationVoice(app) else app.ccSwitch.explicitModuleProfile("voice"))

    fun start() {
        if (closed) return
        if (active!=null || activeMic!=null || (!dockTask && DockSkydiveVoice.reserved()) ||
            ai.sol.next.skydive.SolOfficialSkydiveService.state.value.canStop ||
            ai.sol.next.skydive.SolUniversalSkydiveService.state.value.active)
            return finish("麦克风正在使用，请先结束另一段语音")
        active=this
        if (!usable()) return finish("当前屏幕、语音配置或权限已变化")
        timeout = MobileVoiceTimeout(now())
        scope.launch {
            policy.awaitChange()
            finish(MobileDockVoice.SETTINGS_CHANGED)
        }
        scope.launch {
            app.auth.account.first { it?.uid != account?.first || it?.loggedInAtMs != account?.second }
            finish("")
        }
        scope.launch {
            while (isActive) {
                delay(250)
                if (!usable()) return@launch finish("已结束语音")
                if (timeout.expired(now(), playing || awaitingReply(), foregroundChat = chat != null, dockSkydive = dockTask))
                    return@launch finish("本次语音已结束，任务保留")
            }
        }
        val rtVoice = app.realtimeVoicePrefs.state.value
        val localOnly = policy.localOnly
        val inputProfile = if (chatPath == null) profile else chatProfile
        val route = if (localOnly) null else DockVoiceRoute.from(inputProfile)?.takeIf { it.recognizes }
        val localSenseVoice = SolSenseVoiceModelManager.isReady(app)
        val freeCloud = chatPath == null && !localOnly && rtVoice.useBuiltInFreeCloudVoice && !SolFreeCloudVoice.isAsrCoolingDown()
        when {
            localOnly && localSenseVoice -> scope.launch { record(null, null, useSenseVoice = true) }
            localOnly -> phoneTurn()
            policy.transcription != null -> scope.launch { record(null, null) }
            inputProfile!=null && MobileRealtimeWire.supports(inputProfile) -> {
                onInfo("正在连接实时语音…")
                val socket=MobileRealtimeWire(transcriptionOnly = chatPath != null) { e ->
                    val captured = if (e === Event.Started) captureOnset() else null
                    scope.launch { handle(e, captured) }
                }
                wire=socket
                if (!policy.permitsCloud()) return finish(MobileDockVoice.SETTINGS_CHANGED)
                if (!socket.connect(inputProfile)) return finish("实时语音连接失败，请检查语音模型")
                scope.launch {
                    if (withTimeoutOrNull(10_000L) { ready.await() }==null)
                        return@launch finish("实时语音连接超时")
                    record(null, socket, useSenseVoice = false)
                }
            }
            route!=null -> scope.launch { record(route, null, useSenseVoice = false) }
            sponsored != null && (chatPath == null || chatPath == SpeechPath.SPONSORED) -> scope.launch { record(null, null) }
            phoneApproved && freeCloud -> {
                scope.launch(Dispatchers.IO) { if (policy.permitsCloud()) runCatching { SolFreeCloudVoice.warmConnection() } }
                scope.launch { record(null, null, useSenseVoice = false, useFreeCloud = true) }
            }
            localSenseVoice -> scope.launch { record(null, null, useSenseVoice = true) }
            phoneApproved -> phoneTurn()
            recognizer.localAvailable() -> phoneTurn()
            else -> finish("请先选择手机语音或配置语音模型")
        }
    }

    private fun emitBands(bands: DoubleArray) {
        if (closed) return
        val nowMs = SystemClock.uptimeMillis()
        voiceBars.level(bands, nowMs)
        voiceBars.advance(nowMs)
        onLevels(voiceBars.heights.toList())
    }

    private fun handle(e:Event, captured: MobilePlaybackGuard.Capture?) {
        if (!usable()) return finish("")
        when(e) {
            Event.Ready -> ready.complete(Unit)
            Event.Started -> {
                wireTurns.started(captured?.generation ?: -1L, captured)
                if (chat == null || chat.current(captured?.generation)) beginning()
            }
            Event.Ended -> { wireTurns.ended(); recognizing() }
            is Event.Partial -> if (chat == null || chat.current(wireTurns.latest()))
                partial(e.text, wireTurns.latestCapture())
            is Event.Final -> {
                val onset = wireTurns.firstCapture()
                val stamp = wireTurns.completed()
                if (chat == null || chat.current(stamp)) deliver(e.text, onset)
            }
            is Event.Answer -> if (chatPath == null && e.text.isNotBlank()) onAnswer(e.text.take(600))
            Event.Failure -> finish("实时语音已断开，任务保留")
        }
    }

    fun frame(jpeg:ByteArray) = usable() && streaming && wire?.frame(jpeg)==true
    fun describe() = usable() && streaming && wire?.describe()==true

    private fun beginning() {
        if (!usable()) return
        // Pin a task's screen at acoustic onset. Only recognized speech
        // may interrupt narration or switch a conversation out of READ.
        if (!playing) timeout.activity(now())
        onBeginning()
    }
    private fun recognizing() {
        if (!usable() || playing) return
        timeout.activity(now())
        onInfo(if (chatPath != null && !continuousChat && wire == null) "正在识别，已暂停收音…" else "正在识别…")
    }
    private fun partial(text:String, onset: MobilePlaybackGuard.Capture?) {
        if (!usable() || text.isBlank()) return
        if (playback.ignore(text, true, onset, now())) return
        timeout.activity(now())
        if (playing) interrupt()
        val snippet = text.take(100)
        if (onPartial != null) onPartial.invoke(snippet) else onInfo(snippet)
    }
    private fun deliver(raw:String, onset: MobilePlaybackGuard.Capture?) {
        if (!usable()) return finish("")
        val text=raw.trim()
        val time=now()
        if (playback.ignore(text, false, onset, time)) return
        if (text.isEmpty()) {
            timeout.activity(time)
            if (chatPath == null) onInfo("没听清，请再说一遍")
            onMissedSpeech()
            return
        }
        if (time-deliveredAt<1200 && lastText==text) return
        interrupt()
        silentTurns=0
        timeout.activity(time)
        lastText=text
        deliveredAt=time
        if (MobileVoiceRules.isEndVoiceCommand(text, activeLanguage())) return finish("已结束语音")
        onText(text)
    }

    private fun phoneTurn() {
        if (!usable()) return finish("")
        val offline=recognizer.localAvailable()
        if (!offline && policy.localOnly) return finish(MobileDockVoice.DOWNLOAD_ASR)
        if (!offline && chatPath != null) return finish("请在语音面板下载离线 SenseVoice，或配置实时语音模型")
        if (!offline && recognizer.resolveEnabledSystemService() == null)
            return finish("本机未装系统语音服务，可在面板一键下载离线 SenseVoice（免官方账号/免谷歌服务）或配置语音模型")
        val lang = activeLanguage()
        if (silentTurns==0 && lastText.isEmpty()) onInfo(MobileVoiceRules.endVoicePromptHint(lang, offlineSenseVoice = false))
        watchdog=scope.launch {
            delay(22_000)
            recognizer.stop()
            delay(2_000)
            finish("系统语音未响应，已释放麦克风")
        }
        if (!policy.current()) return finish(MobileDockVoice.SETTINGS_CHANGED)
        val speechLang = lang.speechLocaleTag
        var onset = captureOnset()
        recognizer.start(speechLang,offline,{ text ->
            if (chat == null || chat.current(onset.generation)) partial(text, onset)
        },{ text, code ->
            watchdog?.cancel()
            emitBands(DoubleArray(SolVoiceSpectrum.BANDS))
            if (usable()) {
                when {
                    code==0 && !text.isNullOrBlank() -> if (chat == null || chat.current(onset.generation)) deliver(text, onset)
                    (chat != null || playing || awaitingReply()) &&
                        code in setOf(0, SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT) -> silentTurns=1
                    code in setOf(0, SpeechRecognizer.ERROR_NO_MATCH,SpeechRecognizer.ERROR_SPEECH_TIMEOUT) &&
                        ++silentTurns<4 -> onInfo("正在听 · 点麦克风结束")
                    else -> return@start finish(when(code) {
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                            if (policy.localOnly) MobileDockVoice.DOWNLOAD_ASR else "手机语音连接失败，请检查网络"
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "系统语音忙，请稍后再试"
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没有听到指令，语音已结束"
                        else -> "系统语音不可用，可下载离线 SenseVoice 语音包或检查语音服务"
                    })
                }
                scope.launch { delay(if (silentTurns>0) 500L else 150L); phoneTurn() }
            } else finish("")
        },{ onset = captureOnset(); beginning() }) { rmsDb ->
            emitBands(SolVoiceSpectrum.bandsFromRmsDb(rmsDb))
        }
    }

    private suspend fun record(route:DockVoiceRoute?, socket:MobileRealtimeWire?, useSenseVoice:Boolean = false, useFreeCloud:Boolean = false) {
        if (!usable() || activeMic!=null) return finish("麦克风不可用")
        val useSponsor = !useSenseVoice && policy.permitsCloud() && sponsored != null &&
            (chatPath == null || chatPath == SpeechPath.SPONSORED)
        val token=DockMic(true) { finish("已结束语音") }
        activeMic=token
        mic=token
        var fallbackToPhone = false
        try {
            val intent=Intent(app,MobileDockVoiceService::class.java).putExtra(MIC_ID,token.id)
            if (app.startForegroundService(intent)==null ||
                withTimeoutOrNull(4_000L){ token.ready.await() }!=true || !usable())
                return finish("录音服务不可用，请返回应用并检查麦克风权限")
            onInfo(
                when {
                    socket != null -> "实时语音已连接"
                    useSponsor -> "正在听 · 请直接开口"
                    useFreeCloud -> "正在听 · 请直接开口"
                    useSenseVoice -> "正在听 · 离线 SenseVoice（免官方账号）"
                    else -> "正在听 · 说完即识别"
                },
            )
            coroutineScope {
                // Do not lose the beginning of a correction during an HTTP transcription.
                // Never build an unbounded queue of old commands on a slow link.
                val clips = MobileVoiceClips(chatPath != null && !continuousChat, if (useSenseVoice || useFreeCloud) 2 else 1)
                // One producer, one ordered consumer. The bounded clip channel also
                // bounds the number of generation stamps, even during slow ASR.
                val stamps = java.util.concurrent.ConcurrentLinkedQueue<MobilePlaybackGuard.Capture>()
                fun deliverClip(text: String) {
                    val onset = stamps.poll() ?: return
                    if (chat == null || chat.current(onset.generation)) deliver(text, onset)
                }
                val conversationAsr = if (chat != null) ConversationAsr(::now) else null
                fun clipCurrent() = usable() && policy.permitsCloud() && chat?.current(stamps.peek()?.generation) == true
                val captureJob = launch(Dispatchers.IO) {
                    try {
                        capture(socket, clips, stamps, rawPcm = useSenseVoice || useFreeCloud)
                    } finally {
                        clips.audio.close()
                    }
                }
                val managed = policy.transcription
                if (managed != null) launch {
                    // A paid clip is never replayed by the free relay or the transient-retry policy.
                    for (clip in clips.audio) {
                        if (!usable() || !policy.permitsCloud() || !managed.isCurrent(app)) return@launch finish("")
                        timeout.activity(now())
                        val text = withTimeoutOrNull(18_000L) { managed.transcribeAudio(app, clip) }
                            ?: return@launch finish("语音识别超时，未自动重发")
                        if (!usable() || !managed.isCurrent(app)) return@launch finish("")
                        deliverClip(text)
                        if (text.isBlank()) clips.missed()
                    }
                } else if (route!=null) launch {
                    for (clip in clips.audio) {
                        if (!usable() || !policy.permitsCloud()) return@launch finish("")
                        timeout.activity(now())
                        val text = withTimeoutOrNull(9_000L) {
                            if (conversationAsr == null) route.transcribeClip(clip)
                            else conversationAsr.recognize(::clipCurrent) { route.transcribeClip(clip, conversation = true) }
                        }
                        if (text == null && chat == null) return@launch finish("语音模型未返回文字，任务保留")
                        if (!usable() || !policy.permitsCloud()) return@launch finish("")
                        deliverClip(text.orEmpty())
                        if (text.isNullOrBlank()) clips.missed()
                    }
                } else if (useSponsor && sponsored != null) launch {
                    for (clip in clips.audio) {
                        if (!usable() || !policy.permitsCloud()) return@launch finish("")
                        timeout.activity(now())
                        val text = try {
                            if (conversationAsr == null) sponsored.transcribe(clip)
                            else withTimeoutOrNull(12_000L) {
                                conversationAsr.recognize(::clipCurrent) { sponsored.transcribe(clip) }
                            }
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (error: Exception) {
                            if (!usable() || !policy.permitsCloud()) return@launch finish("")
                            if (error is SpeechServiceError && error.status in setOf(401, 403))
                                return@launch finish("登录已过期，请重新登录后使用语音")
                            if (SolSenseVoiceModelManager.isReady(app)) {
                                null // Transcribe the recorded clip locally below.
                            } else if (recognizer.localAvailable()) {
                                // The recognizer owns its microphone. It cannot consume this recorded clip.
                                onInfo("已切换到离线语音，请重新说一遍")
                                fallbackToPhone = true
                                captureJob.cancel()
                                break
                            } else return@launch finish(when ((error as? SpeechServiceError)?.status) {
                                429 -> "语音服务繁忙，请稍后重试或切换本地语音"
                                413, 422 -> "录音过长或无法识别，请缩短后重试"
                                else -> "语音连接中断，请检查网络后重试或切换本地语音"
                            })
                        }
                        if (!usable() || !policy.permitsCloud()) return@launch finish("")
                        val transcript = if (text != null) text
                        else if ((chat == null || clipCurrent()) && SolSenseVoiceModelManager.isReady(app)) {
                            val engine = localEngine ?: senseVoice ?: SolSenseVoiceOnDeviceEngine(app).also { senseVoice = it }
                            withContext(Dispatchers.Default) {
                                engine.transcribe(pcm16LeToShortArray(clip.copyOfRange(44,clip.size))).text.trim()
                            }
                        } else ""
                        deliverClip(transcript)
                        if (transcript.isBlank()) clips.missed()
                    }
                } else if (useFreeCloud) launch {
                    for (clip in clips.audio) {
                        if (!usable()) return@launch finish("")
                        timeout.activity(now())
                        val lang = app.realtimeVoicePrefs.state.value.asrLanguage.ifBlank { "auto" }
                        val cloudOut = withContext(Dispatchers.IO) {
                            if (!policy.permitsCloud()) return@withContext null
                            runCatching { SolFreeCloudVoice.transcribePcm16(clip, language = lang) }.getOrNull()
                        }
                        if (!usable()) return@launch finish("")
                        var text = (cloudOut as? SolAsrResult.Text)?.text?.trim().orEmpty()
                        val isEmptySpeech = cloudOut is SolAsrResult.Failure && cloudOut.kind == SolAsrResult.Kind.EMPTY
                        if (text.isEmpty() && !isEmptySpeech && SolSenseVoiceModelManager.isReady(app)) {
                            val engine = localEngine ?: senseVoice ?: SolSenseVoiceOnDeviceEngine(app).also { senseVoice = it }
                            text = withContext(Dispatchers.Default) {
                                runCatching {
                                    engine.transcribe(
                                        pcm16 = pcm16LeToShortArray(clip),
                                        languageId = SolSenseVoiceOnDeviceEngine.LANG_AUTO,
                                        withItn = true,
                                    ).text.trim()
                                }.getOrDefault("")
                            }
                        }
                        if (!usable()) return@launch finish("")
                        if (text.isNotEmpty()) {
                            deliverClip(text)
                        } else if (!isEmptySpeech && SolFreeCloudVoice.isAsrCoolingDown() && !SolSenseVoiceModelManager.isReady(app)) {
                            fallbackToPhone = true
                            captureJob.cancel()
                            break
                        } else {
                            stamps.poll()
                            if (!playing) onInfo(MobileVoiceRules.endVoicePromptHint(activeLanguage(), offlineSenseVoice = false))
                        }
                    }
                } else if (useSenseVoice) launch {
                    val engine = localEngine ?: senseVoice ?: SolSenseVoiceOnDeviceEngine(app).also { senseVoice = it }
                    if (!runCatching { engine.warmUp() }.getOrDefault(false)) {
                        currentCoroutineContext().ensureActive()
                        return@launch finish(MobileDockVoice.DOWNLOAD_ASR)
                    }
                    for (clip in clips.audio) {
                        if (!usable()) return@launch finish("")
                        timeout.activity(now())
                        val result = withContext(Dispatchers.Default) {
                            runCatching {
                                engine.transcribe(
                                    pcm16 = pcm16LeToShortArray(clip),
                                    languageId = SolSenseVoiceOnDeviceEngine.LANG_AUTO,
                                    withItn = true,
                                )
                            }.getOrNull()
                        }
                        if (!usable()) return@launch finish("")
                        if (result == null) return@launch finish(MobileDockVoice.DOWNLOAD_ASR)
                        val text = result.text.trim()
                        if (text.isNotEmpty() || chatPath != null) {
                            deliverClip(text)
                            if (text.isEmpty()) clips.missed()
                        } else {
                            stamps.poll()
                            if (!playing) onInfo(MobileVoiceRules.endVoicePromptHint(activeLanguage(), offlineSenseVoice = true))
                        }
                    }
                }
                captureJob.join()
            }
        } catch(e:CancellationException) { throw e }
          catch(_:Exception) { finish("语音输入已中断，请检查网络、模型或麦克风") }
        finally { token.close() }
        if (fallbackToPhone && usable() && (phoneApproved || recognizer.localAvailable())) {
            onInfo(if (chatPath != null || !phoneApproved) "已切换到离线语音，请重新说一遍" else "网络暂不可用，已自动切换系统语音识别…")
            phoneTurn()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun capture(socket:MobileRealtimeWire?, clips:MobileVoiceClips,
                                stamps: java.util.concurrent.ConcurrentLinkedQueue<MobilePlaybackGuard.Capture>, rawPcm:Boolean = false) {
        val rate=if(socket==null) 16000 else 24000
        val size=AudioRecord.getMinBufferSize(rate,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
        check(size>0)
        val recorder=AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,rate,AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,maxOf(size,rate/2))
        val echo=runCatching { AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled=true } }.getOrNull()
        val noise=runCatching { NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled=true } }.getOrNull()
        try {
            currentCoroutineContext().ensureActive()
            recorder.startRecording()
            check(recorder.recordingState==AudioRecord.RECORDSTATE_RECORDING)
            val bytes=ByteArray(rate/25) // 20 ms, PCM16
            var gate=MobileVoiceGate()
            var onset: MobilePlaybackGuard.Capture? = null
            var offset=0
            var checked=0L
            var lastRead=now()
            while (!closed) {
                currentCoroutineContext().ensureActive()
                if (now()-checked>=200) {
                    checked=now()
                    check(power?.isInteractive==true && keys?.isKeyguardLocked==false &&
                        recorder.activeRecordingConfiguration?.isClientSilenced!=true)
                }
                val n=recorder.read(bytes,offset,bytes.size-offset,AudioRecord.READ_NON_BLOCKING)
                check(n>=0 && now()-lastRead<2_000)
                offset+=n
                if (offset<bytes.size) { delay(9); continue }
                lastRead=now()
                offset=0
                if (closed) break
                val analyzer = spectrum?.takeIf { it.sampleRate == rate }
                    ?: SolVoiceSpectrum(rate).also { spectrum = it }
                analyzer.add(bytes)?.let { bands ->
                    scope.launch { emitBands(bands) }
                }
                if (socket!=null) {
                    if (!policy.permitsCloud()) break
                    check(socket.audio(bytes))
                    continue
                }
                val hadVoice=gate.active
                val done=gate.accept(bytes)
                if (!hadVoice && gate.active) {
                    val captured = captureOnset()
                    onset = captured
                    scope.launch { if (chat == null || chat.current(captured.generation)) beginning() }
                }
                if (done) {
                    if (gate.speechDetected) {
                        scope.launch { recognizing() }
                        val payload = if (rawPcm) gate.audio() else encodePcm16ToWav(gate.audio())
                        stamps.add(onset ?: playback.capture(-1L, now()))
                        clips.submit(payload, pause = {
                            recorder.stop()
                            if (chatPath == null || continuousChat) scope.launch { if (usable()) onInfo("正在识别前面的指令，已暂停收音…") }
                        }, resume = {
                            if (!closed) {
                                recorder.startRecording()
                                check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                                lastRead = now()
                                checked = 0L
                                if (chatPath == null || continuousChat) scope.launch { if (usable()) onInfo("正在听") }
                            }
                        })
                    }
                    onset = null
                    gate=MobileVoiceGate()
                }
            }
        } finally {
            runCatching { recorder.stop() }
            runCatching { echo?.release() }
            runCatching { noise?.release() }
            recorder.release()
        }
    }

    fun speak(text:String, complete: ((Boolean) -> Unit)? = null) {
        if (!usable() || text.isBlank()) { complete?.invoke(false); return }
        interrupt()
        val message = text.take(if (continuousChat) 3500 else 300)
        val token = playback.start(message, now())
        speaker.speak(message) done@{ ok ->
            if (!playback.complete(token, now())) return@done
            if (!ok && policy.localOnly && usable()) onInfo(MobileDockVoice.DOWNLOAD_TTS)
            if (usable()) complete?.invoke(ok)
        }
    }

    fun interrupt() {
        if (playback.interrupt(now())) speaker.close()
    }

    fun close() {
        if (closed) return
        closed=true
        if (active===this) active=null
        scope.cancel()
        recognizer.close()
        speaker.close()
        wire?.close()
        mic?.close()
        runCatching { senseVoice?.close() }
        senseVoice = null
        runCatching { onLevels(List(SolVoiceSpectrum.BANDS) { 0f }) }
    }
    private fun finish(reason:String) {
        if (closed) return
        close()
        onEnd(reason)
    }
}
