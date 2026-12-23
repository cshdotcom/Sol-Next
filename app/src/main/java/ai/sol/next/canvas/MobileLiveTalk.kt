// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.SolNextApp
import ai.sol.next.assist.SpokenRecognizer
import ai.sol.next.canvas.MobileRealtimeWire.Event
import ai.sol.next.os.SolVoiceBars
import ai.sol.next.os.SolVoiceSpectrum
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import ai.sol.next.voice.SolAsrResult
import ai.sol.next.voice.SolFreeCloudVoice
import ai.sol.next.voice.SolSenseVoiceModelManager
import ai.sol.next.voice.SolSenseVoiceOnDeviceEngine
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
        ): MobileVoiceBackend? = when {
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
            val hasRealtime = profile != null && MobileRealtimeWire.supports(profile)
            val hasCloudAsr = DockVoiceRoute.from(profile)?.recognizes == true
            val hasSenseVoice = SolSenseVoiceModelManager.isReady(app)
            val hasSystemSpeech = SpokenRecognizer(app).localAvailable() ||
                runCatching { SpeechRecognizer.isRecognitionAvailable(app) }.getOrDefault(false)
            return selectBackend(hasRealtime, hasCloudAsr, hasSenseVoice, hasSystemSpeech, phoneApproved)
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
    private val recognizer = SpokenRecognizer(app)
    private val speaker = MobileDockVoice(app)
    private val voiceBars = SolVoiceBars()
    private var spectrum: SolVoiceSpectrum? = null
    private var senseVoice: SolSenseVoiceOnDeviceEngine? = null
    private var wire:MobileRealtimeWire?=null
    private var mic:DockMic?=null
    private val account=app.auth.account.value?.let { it.uid to it.loggedInAtMs }
    private val power=app.getSystemService(PowerManager::class.java)
    private val keys=app.getSystemService(KeyguardManager::class.java)
    private var playback=""
    private var playing=false
    private var echoUntil=0L
    private var started=0L
    private var lastHeard=0L
    private var lastText=""
    private var deliveredAt=0L
    private var silentTurns=0
    private var watchdog:Job?=null
    private val ready = CompletableDeferred<Unit>()
    @Volatile private var closed=false
    val streaming get() = wire != null && ready.isCompleted && !closed
    private fun now()=SystemClock.elapsedRealtime()
    private fun usable() = !closed && active===this && account!=null && valid() &&
        app.auth.account.value?.let { it.uid to it.loggedInAtMs }==account &&
        app.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED &&
        power?.isInteractive==true && keys?.isKeyguardLocked==false &&
        app.ccSwitch.explicitModuleProfile("voice")==profile

    fun start() {
        if (closed) return
        if (active!=null || activeMic!=null) return finish("麦克风正在使用，请先结束另一段语音")
        active=this
        if (!usable()) return finish("当前屏幕、语音配置或权限已变化")
        started=now()
        lastHeard=started
        scope.launch {
            app.auth.account.first { it?.uid != account?.first || it?.loggedInAtMs != account?.second }
            finish("")
        }
        scope.launch {
            while (isActive) {
                delay(250)
                if (!usable()) return@launch finish("已结束语音")
                if (now()-lastHeard >= 60_000 || now()-started >= 600_000)
                    return@launch finish("本次语音已结束，任务保留")
            }
        }
        val rtVoice = app.realtimeVoicePrefs.state.value
        val localOnly = rtVoice.engineMode == ai.sol.next.voice.SolVoiceEngineMode.LOCAL_ONLY
        val route = if (localOnly) null else DockVoiceRoute.from(profile)?.takeIf { it.recognizes }
        val localSenseVoice = SolSenseVoiceModelManager.isReady(app)
        val freeCloud = !localOnly && rtVoice.useBuiltInFreeCloudVoice && !SolFreeCloudVoice.isAsrCoolingDown()
        when {
            !localOnly && profile!=null && MobileRealtimeWire.supports(profile) -> {
                onInfo("正在连接实时语音…")
                val socket=MobileRealtimeWire { e -> scope.launch { handle(e) } }
                wire=socket
                if (!socket.connect(profile)) return finish("实时语音连接失败，请检查语音模型")
                scope.launch {
                    if (withTimeoutOrNull(10_000L) { ready.await() }==null)
                        return@launch finish("实时语音连接超时")
                    record(null, socket, useSenseVoice = false)
                }
            }
            route!=null -> scope.launch { record(route, null, useSenseVoice = false) }
            phoneApproved && freeCloud -> {
                scope.launch(Dispatchers.IO) { runCatching { SolFreeCloudVoice.warmConnection() } }
                scope.launch { record(null, null, useSenseVoice = false, useFreeCloud = true) }
            }
            phoneApproved && localSenseVoice -> scope.launch { record(null, null, useSenseVoice = true) }
            phoneApproved -> phoneTurn()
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

    private fun handle(e:Event) {
        if (!usable()) return finish("")
        when(e) {
            Event.Ready -> ready.complete(Unit)
            Event.Started -> beginning()
            Event.Ended -> onInfo("正在识别…")
            is Event.Partial -> partial(e.text)
            is Event.Final -> deliver(e.text)
            is Event.Answer -> if (e.text.isNotBlank()) onAnswer(e.text.take(600))
            Event.Failure -> finish("实时语音已断开，任务保留")
        }
    }

    fun frame(jpeg:ByteArray) = usable() && streaming && wire?.frame(jpeg)==true
    fun describe() = usable() && streaming && wire?.describe()==true

    private fun beginning() {
        if (!usable()) return
        if (playing) interrupt()
        onBeginning()
    }
    private fun partial(text:String) {
        if (!usable() || text.isBlank()) return
        if ((playing || now()<echoUntil) && MobileVoiceRules.echo(text,playback)) return
        if (playing) interrupt()
        onInfo(text.take(100))
    }
    private fun deliver(raw:String) {
        if (!usable()) return finish("")
        val text=raw.trim()
        val time=now()
        if (text.isEmpty() || time-deliveredAt<1200 && lastText==text) return
        if ((playing || time<echoUntil) && MobileVoiceRules.echo(text,playback)) return
        interrupt()
        silentTurns=0
        lastHeard=time
        lastText=text
        deliveredAt=time
        if (MobileVoiceRules.parse(text)==MobileUtterance.END) return finish("已结束语音")
        onText(text)
    }

    private fun phoneTurn() {
        if (!usable()) return finish("")
        val offline=recognizer.localAvailable()
        if (!offline && !runCatching { SpeechRecognizer.isRecognitionAvailable(app) }.getOrDefault(false))
            return finish("本机未装系统语音服务，可在面板一键下载离线 SenseVoice（免官方账号/免谷歌服务）或配置语音模型")
        if (silentTurns==0 && lastText.isEmpty()) onInfo("正在听 · 说「结束语音」关闭")
        watchdog=scope.launch {
            delay(22_000)
            recognizer.stop()
            delay(2_000)
            finish("系统语音未响应，已释放麦克风")
        }
        recognizer.start(Locale.getDefault().toLanguageTag(),offline,::partial,{ text, code ->
            watchdog?.cancel()
            emitBands(DoubleArray(SolVoiceSpectrum.BANDS))
            if (usable()) {
                when {
                    code==0 && !text.isNullOrBlank() -> deliver(text)
                    code in setOf(0, SpeechRecognizer.ERROR_NO_MATCH,SpeechRecognizer.ERROR_SPEECH_TIMEOUT) &&
                        ++silentTurns<4 -> onInfo("正在听 · 点麦克风结束")
                    else -> return@start finish(when(code) {
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "手机语音连接失败，请检查网络"
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "系统语音忙，请稍后再试"
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没有听到指令，语音已结束"
                        else -> "系统语音不可用，可下载离线 SenseVoice 语音包或检查语音服务"
                    })
                }
                scope.launch { delay(if (silentTurns>0) 500L else 150L); phoneTurn() }
            } else finish("")
        },::beginning) { rmsDb ->
            emitBands(SolVoiceSpectrum.bandsFromRmsDb(rmsDb))
        }
    }

    private suspend fun record(route:DockVoiceRoute?, socket:MobileRealtimeWire?, useSenseVoice:Boolean = false, useFreeCloud:Boolean = false) {
        if (!usable() || activeMic!=null) return finish("麦克风不可用")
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
                    useFreeCloud -> "正在听 · 免费云端语音（免 Key）"
                    useSenseVoice -> "正在听 · 离线 SenseVoice（免官方账号）"
                    else -> "正在听 · 说完即识别"
                },
            )
            coroutineScope {
                // Do not lose the beginning of a correction during an HTTP transcription.
                // Never build an unbounded queue of old commands on a slow link.
                val clips=Channel<ByteArray>(if (useSenseVoice || useFreeCloud) 2 else 1)
                val captureJob = launch(Dispatchers.IO) {
                    try {
                        capture(socket, clips, rawPcm = useSenseVoice || useFreeCloud)
                    } finally {
                        clips.close()
                    }
                }
                if (route!=null) launch {
                    for (clip in clips) {
                        if (!usable()) return@launch finish("")
                        val text=withTimeoutOrNull(9_000L) { route.transcribe(clip) }
                            ?: return@launch finish("语音模型未返回文字，任务保留")
                        deliver(text)
                    }
                } else if (useFreeCloud) launch {
                    for (clip in clips) {
                        if (!usable()) return@launch finish("")
                        val lang = app.realtimeVoicePrefs.state.value.asrLanguage.ifBlank { "auto" }
                        val cloudOut = withContext(Dispatchers.IO) {
                            runCatching { SolFreeCloudVoice.transcribePcm16(clip, language = lang) }.getOrNull()
                        }
                        if (!usable()) return@launch finish("")
                        var text = (cloudOut as? SolAsrResult.Text)?.text?.trim().orEmpty()
                        val isEmptySpeech = cloudOut is SolAsrResult.Failure && cloudOut.kind == SolAsrResult.Kind.EMPTY
                        if (text.isEmpty() && !isEmptySpeech && SolSenseVoiceModelManager.isReady(app)) {
                            val engine = senseVoice ?: SolSenseVoiceOnDeviceEngine(app).also { senseVoice = it }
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
                            deliver(text)
                        } else if (!isEmptySpeech && SolFreeCloudVoice.isAsrCoolingDown() && !SolSenseVoiceModelManager.isReady(app)) {
                            fallbackToPhone = true
                            captureJob.cancel()
                            break
                        } else {
                            onInfo("正在听 · 免费云端语音（说「结束语音」关闭）")
                        }
                    }
                } else if (useSenseVoice) launch {
                    val engine = senseVoice ?: SolSenseVoiceOnDeviceEngine(app).also { senseVoice = it }
                    withContext(Dispatchers.Default) { runCatching { engine.warmUp() } }
                    for (clip in clips) {
                        if (!usable()) return@launch finish("")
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
                        val text = result?.text?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            deliver(text)
                        } else {
                            onInfo("正在听 · 离线 SenseVoice（说「结束语音」关闭）")
                        }
                    }
                }
                captureJob.join()
            }
        } catch(e:CancellationException) { throw e }
          catch(_:Exception) { finish("语音输入已中断，请检查网络、模型或麦克风") }
        finally { token.close() }
        if (fallbackToPhone && usable() && phoneApproved) {
            onInfo("网络暂不可用，已自动切换系统语音识别…")
            phoneTurn()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun capture(socket:MobileRealtimeWire?, clips:Channel<ByteArray>, rawPcm:Boolean = false) {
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
                    check(socket.audio(bytes))
                    continue
                }
                val hadVoice=gate.active
                val done=gate.accept(bytes)
                if (!hadVoice && gate.active) scope.launch { beginning() }
                if (done) {
                    if (gate.speechDetected) {
                        scope.launch { if (usable()) onInfo("正在识别…") }
                        val payload = if (rawPcm) gate.audio() else encodePcm16ToWav(gate.audio())
                        if (rawPcm) {
                            clips.trySend(payload)
                        } else {
                            check(clips.trySend(payload).isSuccess)
                        }
                    }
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

    fun speak(text:String) {
        if (!usable() || text.isBlank()) return
        interrupt()
        playback=text.take(300)
        playing=true
        speaker.speak(playback) {
            playing=false
            echoUntil=now()+3_000
        }
    }

    fun interrupt() {
        if (playing) {
            speaker.close()
            playing=false
            echoUntil=now()+4_000
        }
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
