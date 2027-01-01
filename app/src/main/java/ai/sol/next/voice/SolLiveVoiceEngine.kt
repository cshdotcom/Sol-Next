/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.voice

import ai.sol.next.SolNextApp
import ai.sol.next.auth.ManagedMediaSelection
import ai.sol.next.superapp.managedVoice
import ai.sol.next.superapp.transcribeAudio
import ai.sol.next.session.StreamRenderBuffer
import ai.sol.next.skydive.SkydiveVoiceRecoveryPolicy
import ai.sol.next.calls.CallVoiceProtocol
import ai.sol.next.calls.OpenAiCallProtocol
import ai.sol.next.calls.SolCallPolicy
import ai.sol.next.calls.VolcRealtimeClient
import ai.sol.next.calls.VolcRealtimeConfig
import ai.sol.next.calls.VolcRealtimeCredentials
import ai.sol.next.calls.VolcRealtimeEvent
import ai.sol.next.calls.VolcRealtimeException
import ai.sol.next.calls.VolcRealtimeProtocol
import ai.sol.next.calls.VolcRealtimeSession
import ai.sol.next.core.graph.SolInstantIntentLauncher
import ai.sol.next.core.graph.SolSystemReadIntent
import ai.sol.next.core.graph.SemanticIntent
import ai.sol.next.core.graph.UnifiedInput
import ai.sol.next.core.net.SolMeshClient
import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.sin

/**
 * Sol Next Universal Voice Engine — Supercharged On-Device SenseVoice-Small Pro + Cloud BYOK ASR + Android Built-In TTS + Acoustic VAD.
 *
 * Works on EVERY Android phone (China & global), with automatic priority cascade:
 *  1. **Supercharged On-Device SenseVoice-Small Pro (`SolSenseVoiceOnDeviceEngine` via `SolLocalNeuralAsr`)** —
 *     When installed on demand, runs 100% locally with Rust 2024 Kaldi 80-bin Log-Mel + LFR(m=7,n=6) + CMVN,
 *     live pseudo-streaming partials (~650 ms cadence), post-CTC hotword boosting ([SolAsrHotwordCorrector]),
 *     and real-time multimodal emotion → 3D StarPet empathy sync (zero cloud ASR cost, works offline!).
 *  2. **Full-duplex S2S realtime** — Custom Realtime WebSocket API (OpenAI Realtime, Qwen-Omni-Realtime,
 *     Volcengine Duplex, or any compatible relay) when explicitly configured.
 *  3. **SOTA Cloud BYOK ASR (`SolCloudAsrEngine`)** — Native 16 kHz `AudioRecord` + pure-Kotlin
 *     [SolAcousticVad] DSP VAD / spectral noise gate -> lossless WAV -> Groq Whisper v3 Turbo,
 *     OpenAI GPT-4o Transcribe, Aliyun FunASR, Deepgram Nova-3, Doubao Streaming, or Custom OpenAI-Compat
 *     (SiliconFlow SenseVoice / self-hosted Whisper / audio-capable BYOK LLM keys) + [SolAsrHotwordCorrector].
 *  4. **Zero-Config Android Built-In `SpeechRecognizer` (`SYSTEM_NATIVE`)** — Always works out of the box
 *     with zero API key and automatic fallback whenever neither on-device SenseVoice nor a cloud key is active.
 *  5. **Android Built-In `TextToSpeech` (Default) + Optional BYOK Cloud TTS** — Smart sentence-chunked
 *     `QUEUE_ADD` streaming (`< 200ms` first-sentence latency) with optional `/v1/audio/speech` upgrade.
 */
class SolLiveVoiceEngine(private val app: SolNextApp) {

    internal class AudioReadRecovery(
        private val maxRetries: Int = 8,
        private val baseBackoffMs: Long = 120L,
        private val maxBackoffMs: Long = 900L,
        private val maxZeroReads: Int = 32,
    ) {
        enum class ReadDecision { ACCEPT, WAIT, REOPEN }

        private var consecutiveZeroReads = 0
        private var retryIndex = 0
        private var resampleFrame = ShortArray(0)

        fun inputFrame(size: Int): ShortArray {
            if (resampleFrame.size != size) resampleFrame = ShortArray(size)
            return resampleFrame
        }

        fun onRead(readCount: Int): ReadDecision = when {
            readCount > 0 -> {
                consecutiveZeroReads = 0
                retryIndex = 0
                ReadDecision.ACCEPT
            }
            readCount == 0 -> {
                consecutiveZeroReads++
                if (consecutiveZeroReads >= maxZeroReads) ReadDecision.REOPEN else ReadDecision.WAIT
            }
            else -> ReadDecision.REOPEN
        }

        fun nextBackoffMs(): Long? {
            if (retryIndex >= maxRetries) return null
            val delay = (baseBackoffMs shl retryIndex.coerceAtMost(20)).coerceAtMost(maxBackoffMs)
            retryIndex++
            return delay
        }
    }

    enum class VoicePhase {
        IDLE,
        CONNECTING,
        LISTENING,
        SPEAKING,
        EXECUTING,
        ERROR,
    }

    data class VoiceState(
        val phase: VoicePhase = VoicePhase.IDLE,
        val active: Boolean = false,
        val continuousDuplex: Boolean = false,
        val micAmplitude: Float = 0f,
        val aiAmplitude: Float = 0f,
        val partialUserText: String = "",
        val lastUserText: String = "",
        val liveAiText: String = "",
        val statusPrompt: String = "说出你的指令",
        val engineTag: String = "系统内置语音 · 免配 API",
        val errorMessage: String? = null,
        /** True when voice cannot work until the user configures a cloud API key (Screen 4 Settings). */
        val needsApiKeyConfig: Boolean = false,
        /** True while capturing audio: tapping the orb sends it immediately. */
        val canCommitRecording: Boolean = false,
        /** True once speech or buffered audio has been captured in this turn (enables manual commit even without partial text). */
        val hasCapturedAudio: Boolean = false,
        /** Seconds of audio captured so far in the current recording (Tier 2 & Tier 3). */
        val recordingSeconds: Int = 0,
        /** Active pipeline tier: 0 = none, 1 = realtime S2S, 2 = cloud ASR, 3 = local neural ASR, 4 = system recognizer. */
        val tier: Int = 0,
        /** Changes to a new non-zero token when the UI should launch the OEM RecognizerIntent voice sheet. */
        val systemVoiceSheetRequest: Long = 0L,
    ) {
        /** True when UI should offer the manual "立即发送" commit control (streaming partial OR captured audio). */
        val canCommitManualVoice: Boolean
            get() = active && canCommitRecording && (partialUserText.isNotBlank() || hasCapturedAudio)
    }

    /** Resolved cloud speech-to-text target (BYOK SolAsrProvider, dedicated ASR key, or allowlisted audio BYOK key). */
    private data class CloudAsrTarget(
        val baseUrl: String,
        val apiKey: String,
        val chatModel: String,
        val preferredModel: String,
        val label: String,
        val provider: SolAsrProvider = SolAsrProvider.CUSTOM_OPENAI_COMPAT,
        val language: String = "zh",
        val managed: ManagedMediaSelection? = null,
    ) {
        val fingerprint: String get() = "${provider.id}#$baseUrl#${apiKey.hashCode()}"

        fun toVoiceAsrConfig(): VoiceAsrConfig = VoiceAsrConfig(
            baseUrl = baseUrl,
            apiKey = apiKey,
            model = preferredModel.ifBlank { provider.defaultModel },
            provider = provider,
            language = language,
        )
    }

    private enum class RecognizerKind { ON_DEVICE, SYSTEM }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val recognizerCallbackToken = Any()

    private val _state = MutableStateFlow(VoiceState())
    val state: StateFlow<VoiceState> = _state.asStateFlow()

    /** High-rate (50Hz) mic amplitude flow for Draw-phase Canvas animations without recomposing full VoiceState. */
    private val _micAmplitude = MutableStateFlow(0f)
    val micAmplitudeFlow: StateFlow<Float> = _micAmplitude.asStateFlow()
    val voiceAmplitudeFlow: StateFlow<Float> get() = micAmplitudeFlow

    /** High-rate (30Hz) AI playback amplitude flow for Draw-phase Canvas animations. */
    private val _aiAmplitude = MutableStateFlow(0f)
    val aiAmplitudeFlow: StateFlow<Float> = _aiAmplitude.asStateFlow()

    /** Live hardware microphone mute & loudspeaker routing state for Screen 3 Real-Time Voice Call. */
    private val _micMuted = MutableStateFlow(false)
    val micMutedFlow: StateFlow<Boolean> = _micMuted.asStateFlow()

    private val _speakerOn = MutableStateFlow(true)
    val speakerOnFlow: StateFlow<Boolean> = _speakerOn.asStateFlow()

    fun toggleMicMuted(): Boolean {
        val next = !_micMuted.value
        setMicMuted(next)
        return next
    }

    fun setMicMuted(muted: Boolean) {
        val prev = _micMuted.value
        _micMuted.value = muted
        if (muted) {
            _micAmplitude.value = 0f
            runCatching { app.starPet.updateVoiceAmplitude(0f) }
            val st = _state.value
            if (st.active && currentTier == SolVoiceTier.SYSTEM_RECOGNIZER) {
                runToken.incrementAndGet()
                mainHandler.removeCallbacksAndMessages(recognizerCallbackToken)
                destroyRecognizer()
                _state.update {
                    if (!it.active) it
                    else it.copy(
                        micAmplitude = 0f,
                        canCommitRecording = false,
                        hasCapturedAudio = false,
                        statusPrompt = "麦克风已静音 · 轻点恢复",
                    )
                }
            }
        } else if (prev) {
            val st = _state.value
            if (st.active && currentTier == SolVoiceTier.SYSTEM_RECOGNIZER && st.phase == VoicePhase.LISTENING) {
                startSystemRecognizer(st.continuousDuplex)
            }
        }
    }

    fun toggleSpeakerphone(): Boolean {
        val next = !_speakerOn.value
        _speakerOn.value = next
        audioRouter.setSpeakerphone(next)
        return next
    }

    /** Returns the active 24 kHz Kokoro v1.1 neural voice speaker ID from [ai.sol.next.settings.SolSettingsStore]. */
    fun activeNeuralVoiceSid(): Int = SolLocalNeuralTts.resolvePreferredSid(app)

    /**
     * Switches the active 24 kHz Kokoro v1.1 HD voice timbre (`3` 自然女声 / `5` 温柔女声 / `58` 沉稳男声 / `1` 英文 Sol)
     * in [ai.sol.next.settings.SolSettingsStore] so it takes effect immediately on the next clause/reply.
     * When [preview] is true, plays a short non-overlapping audition phrase in the new timbre.
     */
    fun setNeuralVoiceSid(sid: Int, preview: Boolean = false) {
        val targetSid = SolLocalNeuralTts.normalizeVoiceSid(sid)
        app.settings.setNeuralVoiceSid(targetSid)
        if (preview) previewVoice(targetSid)
    }

    /**
     * Plays a crisp short audition phrase in the requested 24 kHz Kokoro v1.1 HD voice ([sid]).
     * Safe both while idle and during an active continuous-duplex Live Voice session (pauses capture
     * during playback and re-arms cleanly afterward so the open mic never echoes the preview).
     */
    fun previewVoice(sid: Int, onDone: () -> Unit = {}) {
        val targetSid = SolLocalNeuralTts.normalizeVoiceSid(sid)
        val sample = SolLocalNeuralTts.previewSampleText(targetSid)
        val st = _state.value
        if (!st.active || currentTier == SolVoiceTier.REALTIME_S2S) {
            tts.previewVoice(targetSid, onDone)
            return
        }
        val token = runToken.incrementAndGet()
        rearmJob?.cancel()
        rearmJob = null
        cancelAndTrackVoiceJob()
        tier3TimerJob?.cancel()
        tier3TimerJob = null
        destroyRecognizer()
        lastSpokenAiText = sample
        publishMicAmplitude(0f, force = true)
        _state.update {
            it.copy(
                phase = VoicePhase.SPEAKING,
                statusPrompt = "试听音色中 · 轻点光球可打断",
                micAmplitude = 0f,
                canCommitRecording = false,
            )
        }
        ttsPulseJob?.cancel()
        ttsPulseJob = scope.launch {
            var t = 0f
            while (isActive && token == runToken.get() && _state.value.phase == VoicePhase.SPEAKING) {
                t += 0.35f
                val amp = 0.35f + 0.3f * ((sin(t) + 1f) * 0.5f) + 0.15f * ((sin(t * 2.3f) + 1f) * 0.5f)
                publishAiAmplitude(amp)
                delay(33L)
            }
            if (token == runToken.get()) publishAiAmplitude(0f, force = true)
        }
        tts.previewVoice(targetSid) {
            lastTtsEndedAtMs = SystemClock.elapsedRealtime()
            ttsPulseJob?.cancel()
            publishAiAmplitude(0f, force = true)
            if (token == runToken.get()) afterTurnFinished(token, postTts = true)
            onDone()
        }
    }

    /** Optional independent ASR key (BYOK) used alongside text-only LLMs. */
    val asrPrefs: SolVoiceAsrPrefs by lazy { SolVoiceAsrPrefs(app) }

    private val audioRouter by lazy {
        SolVoiceAudioRouter(app) { transient -> onAudioFocusLost(transient) }.apply {
            onRouteChanged = { route, _ ->
                _speakerOn.value = route == "speaker" || route == "speaker_legacy"
                // Do not pin a stale input after switching between handset and headset.
                val input = findPreferredHeadsetInput(isHeadsetActive())
                runCatching { activeAudioRecord.get()?.setPreferredDevice(input) }
            }
        }
    }
    private val asrClient by lazy { SolCloudAsrClient() }
    private val cloudAsrEngine by lazy { SolCloudAsrEngine() }
    private val localNeuralAsr: SolLocalNeuralAsr get() = app.sharedLocalNeuralAsr
    private val localNeuralTts by lazy { SolLocalNeuralTts(app) }
    private val localNeuralVad by lazy { SolLocalNeuralVad(app) }
    private val localNeuralDenoiser by lazy { SolLocalNeuralDenoiser(app) }
    private val tts by lazy { SolVoiceTts(app, localNeuralTts = localNeuralTts, cancellableCloudSynth = ::cloudSynthesize) }
    private val realtimeHttp by lazy {
        SolCloudAsrClient.sharedVoiceHttp.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }

    private val activeSession = AtomicReference<VolcRealtimeSession?>(null)
    private val activeBargeInFlush = AtomicReference<(() -> Unit)?>(null)
    private val activeAudioRecord = AtomicReference<AudioRecord?>(null)
    private val drainingVoiceJob = AtomicReference<Job?>(null)
    private var voiceJob: Job? = null
    @Volatile private var interruptionJob: Job? = null
    @Volatile private var lastHeadset = false
    @Volatile private var lastAec = false
    private var rearmJob: Job? = null
    private var taskReportJob: Job? = null
    private var chatJob: Job? = null
    private var ttsPulseJob: Job? = null
    private var tier3TimerJob: Job? = null
    private var tier3ReadyWatchdogJob: Job? = null
    private var fallbackRecognizer: SpeechRecognizer? = null

    private data class OpenedRecorder(
        val record: AudioRecord,
        val sampleRate: Int,
    )

    /** Incremented on every tier start / re-arm / stop; async callbacks only act while their token is current. */
    private val runToken = AtomicInteger(0)

    @Volatile private var pendingSpokenTurnId: String? = null
    @Volatile private var commitRequested = false
    @Volatile private var heardSpeechInTurn = false
    @Volatile private var dropAiAudio = false
    @Volatile private var lastSpokenAiText = ""
    @Volatile private var lastTtsEndedAtMs = 0L
    @Volatile private var cascade: List<SolVoiceTier> = emptyList()
    @Volatile private var currentTier: SolVoiceTier? = null
    @Volatile private var cloudTarget: CloudAsrTarget? = null
    @Volatile private var lastCascadeFailure: SolVoiceTiers.Failure? = null
    @Volatile private var lastCascadeDetail: String = ""
    @Volatile private var realtimeBlockedUntil = 0L
    @Volatile private var lastRealtimeConfigVersion = -1L
    @Volatile private var sessionStartedAtMs = 0L
    @Volatile private var silentTurns = 0
    @Volatile private var ambientFloor: Float? = null
    @Volatile private var lastMicStateEmitMs = 0L
    @Volatile private var lastAiStateEmitMs = 0L
    @Volatile private var lastActiveTurnId = ""
    private val unsupportedCloudTargets = java.util.Collections.synchronizedSet(HashSet<String>())
    private val chatHistory = ArrayDeque<SolMeshClient.ChatMessage>()

    // Compatibility hooks for previously compiled hosts. Voice routing follows the utterance.
    @Suppress("UNUSED_PARAMETER")
    fun setTaskScreenActive(active: Boolean) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun setChatOnlyMode(chatOnly: Boolean) = Unit

    private fun currentTask() = app.session.liveTurn.value?.takeIf {
        !it.conversational && it.threadId == app.conversations.activeThreadId.value
    }

    private fun hasActiveAppTaskContext(): Boolean {
        val latest = currentTask() ?: return false
        val vs = app.session.virtualScreenStatus.value
        return latest.active || (vs.active && vs.topAppLabel.isNotBlank() && vs.topPackage != app.packageName)
    }

    private fun reportProgress() {
        val turn = currentTask()
        val lang = ai.sol.next.i18n.SolI18n.resolveForContext(app, app.settings.appLanguage.value).code
        val prefix = when (lang) { "en" -> "Task update"; "ru" -> "Ход задачи"; else -> "当前进度" }
        val status = when {
            turn == null -> when (lang) { "en" -> "No task in this chat"; "ru" -> "В этом чате нет задачи"; else -> "当前对话没有任务" }
            turn.statusHint.isNotBlank() -> turn.statusHint
            turn.active -> when (lang) { "en" -> "In progress"; "ru" -> "В работе"; else -> "正在执行" }
            else -> when (lang) { "en" -> "Check the result in chat"; "ru" -> "Проверьте результат в чате"; else -> "请在对话里核对结果" }
        }
        val answer = "$prefix · " + ai.sol.next.core.privacy.SolPrivacyRedactor.redactStrict(status).take(120)
        _state.update { it.copy(liveAiText = answer, statusPrompt = prefix) }
        speakTaskOutcome(answer)
    }

    private fun addVoiceRequest(text: String) {
        // Leave the active job and its terminal voice report intact. The hub owns the
        // independent-screen offer, its timeout and the queue.
        app.session.submitIntent(text, laneAlias = SolMeshClient.DEFAULT_MODEL, speakReply = false, cancelRunning = false)
        _state.update { it.copy(phase = VoicePhase.EXECUTING, statusPrompt = "正在核对新增请求") }
    }

    init {
        prewarmLocalNeuralIfEligible()
    }

    /**
     * Lazily warms up Android built-in `TextToSpeech`, pure-Kotlin `SolAcousticVad` DSP,
     * and — when installed on demand — the Supercharged On-Device SenseVoice-Small Pro ONNX session
     * off the Main thread so Turn 1 responds instantaneously!
     */
    fun prewarmLocalNeuralIfEligible() {
        scope.launch(Dispatchers.Default) {
            delay(PREWARM_DELAY_MS)
            launch { runCatching { tts.warmUp() } }
            launch { runCatching { localNeuralDenoiser.warmUp() } }
            launch { runCatching { localNeuralVad.warmUp(minSilenceDuration = LIVE_VAD_MIN_SILENCE_SEC) } }
            if (SolSenseVoiceModelManager.isReady(app)) {
                launch { runCatching { localNeuralAsr.warmUp() } }
            }
        }
    }

    /**
     * End-to-end voice self-test for QA scripts:
     * - Verifies pure-Kotlin [SolAcousticVad] DSP + `pcm16ToWavBytes` WAV builder.
     * - Verifies On-Device SenseVoice-Small Pro (when installed), BYOK Cloud ASR, and Android built-in `TextToSpeech`.
     */
    fun runLocalNeuralSelfTest(wavPath: String): String = runBlocking(Dispatchers.Default) {
        val onDeviceAsrReady = SolSenseVoiceModelManager.isReady(app)
        val cloudAsrReady = SolCloudAsrEngine.hasCloudAsrConfigured(app)
        val asrAvail = onDeviceAsrReady || SolCloudAsrEngine.isAvailable(app)
        val ttsAvail = SolLocalNeuralTts.isAvailable(app)
        if (onDeviceAsrReady) {
            runCatching { localNeuralAsr.warmUp() }
        }
        val vad = SolAcousticVad()
        val testTone = ShortArray(SolAcousticVad.DEFAULT_FRAME_SAMPLES) { i ->
            (sin(2.0 * kotlin.math.PI * 600.0 * i / SolAcousticVad.DEFAULT_SAMPLE_RATE) * 10_000.0).toInt().toShort()
        }
        val wavOk = pcm16ToWavBytes(testTone).size == 44 + testTone.size * 2
        val vadRes = vad.processFrame(testTone)

        var asrRaw = ""
        var asrText = ""
        var asrMs = -1L
        var asrErr = ""
        val effectiveWavPath = wavPath.trim()
        val isExplicitWav = effectiveWavPath.isNotBlank() &&
            !effectiveWavPath.equals("auto", ignoreCase = true) &&
            !effectiveWavPath.equals("closed_loop", ignoreCase = true)
        if (isExplicitWav && (onDeviceAsrReady || cloudAsrReady)) {
            val t0 = SystemClock.elapsedRealtime()
            runCatching {
                localNeuralAsr.transcribeWavFileForTest(effectiveWavPath)
            }.onSuccess {
                asrRaw = it.trim()
                asrText = normalizeVoiceUtterance(it).ifBlank { asrRaw }
                asrMs = SystemClock.elapsedRealtime() - t0
            }.onFailure { err ->
                asrErr = err.message ?: err.javaClass.simpleName
                asrMs = SystemClock.elapsedRealtime() - t0
            }
        }

        val sv = if (onDeviceAsrReady) localNeuralAsr.lastSenseVoiceResult else null
        val mode = if (onDeviceAsrReady) SolLocalNeuralAsr.PROVIDER_SENSEVOICE_ONDEVICE_PRO else "zero_onnx_sota"
        val ok = wavOk && ttsAvail && asrErr.isEmpty()
        val status = if (ok) "OK" else "FAIL"
        buildString {
            append("$status|mode=$mode|ondevice_asr=$onDeviceAsrReady|asr_avail=$asrAvail|cloud_asr=$cloudAsrReady|tts_avail=$ttsAvail")
            append("|asr_provider=${localNeuralAsr.activeProvider}|tts_provider=${localNeuralTts.activeProvider}")
            append("|vad_dsp_ok=$wavOk|vad_rms=${String.format(Locale.US, "%.3f", vadRes.rawRms)}")
            if (asrMs >= 0L) append("|asr_ms=$asrMs|asr_text=$asrText|asr_raw=$asrRaw")
            if (sv != null) {
                append("|sv_lang=${sv.language}|sv_emotion=${sv.emotion}|sv_event=${sv.audioEvent}")
                append("|sv_rtf=${String.format(Locale.US, "%.3f", sv.rtf)}")
            }
            if (asrErr.isNotEmpty()) append("|asr_err=$asrErr")
        }
    }

    fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    // ---------------------------------------------------------------------------------------------
    // Public controls
    // ---------------------------------------------------------------------------------------------

    /** Toggles continuous hands-free voice conversation (`∞` icon). */
    fun toggleContinuousDuplex() {
        val cur = _state.value
        if (cur.active && cur.continuousDuplex) {
            stop()
        } else if (cur.active) {
            _state.update { it.copy(continuousDuplex = true, statusPrompt = "实时语音对话中 · 随时可打断") }
        } else {
            start(continuous = true)
        }
    }

    /** Primary orb tap: start / send recording / graceful cancel / barge-in / steer / stop. */
    fun toggleOrbVoice() {
        val cur = _state.value
        when {
            cur.phase == VoicePhase.ERROR -> retry()
            cur.active && cur.canCommitRecording -> {
                if (heardSpeechInTurn || cur.hasCapturedAudio || cur.partialUserText.isNotBlank()) {
                    commitRecording()
                } else {
                    // Accidental tap before speaking -> stop cleanly without a nagging "没听清" error.
                    stop()
                }
            }
            cur.active && cur.phase == VoicePhase.SPEAKING -> bargeIn()
            cur.active && cur.tier >= 2 && cur.phase == VoicePhase.EXECUTING -> {
                // Hands-free steering or immediate follow-up right from Screen 2!
                tts.stop()
                rearmListening(immediate = true)
            }
            cur.active && currentTask()?.active == true && cur.phase == VoicePhase.LISTENING -> {
                // Already listening on Screen 2 -> keep listening rather than silently killing the session!
                _state.update { it.copy(statusPrompt = "正在聆听 · 直接说出下一步指令") }
            }
            cur.active -> stop()
            else -> start(continuous = true)
        }
    }

    /** Clears visible voice transcript bubbles on Screen 1 without interrupting idle state. */
    fun clearTranscript() {
        _state.update { it.copy(partialUserText = "", lastUserText = "", liveAiText = "") }
    }

    /** Clears an error and starts a fresh voice session. */
    fun retry() {
        _state.update { it.copy(errorMessage = null, needsApiKeyConfig = false) }
        start(continuous = true)
    }

    /** Dismisses the error card without starting voice. */
    fun dismissError() {
        _state.update {
            if (it.phase != VoicePhase.ERROR) it
            else it.copy(
                phase = VoicePhase.IDLE,
                errorMessage = null,
                needsApiKeyConfig = false,
                systemVoiceSheetRequest = 0L,
                statusPrompt = "说出你的指令",
            )
        }
    }

    /** Builds the OEM voice sheet intent (Tier 3c) — `null` if no activity on this phone handles it. */
    fun buildSystemVoiceSheetIntent(): Intent? {
        val activeLang = ai.sol.next.i18n.SolI18n.resolveForContext(app, app.settings.appLanguage.value)
        val i18n = ai.sol.next.i18n.SolI18n.stringsFor(activeLang)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, activeLang.toSpeechLocale().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PROMPT, i18n.voicePromptIdle)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        return intent.takeIf { canResolveVoiceSheet(it) }
    }

    /** Result of the OEM voice sheet launched by the UI; `null`/blank = cancelled. */
    fun onSystemVoiceSheetResult(text: String?) {
        val raw = text.orEmpty()
        val boosted = runCatching {
            SolAsrHotwordCorrector.correct(text = raw, context = app)
        }.getOrDefault(raw)
        val spoken = normalizeVoiceUtterance(boosted)
        _state.update { it.copy(systemVoiceSheetRequest = 0L) }
        if (spoken.isEmpty()) {
            enterIdle("已取消 · 轻点光球再说一次")
            return
        }
        val token = runToken.incrementAndGet()
        currentTier = SolVoiceTier.SYSTEM_RECOGNIZER
        _state.update { it.copy(active = true, tier = SolVoiceTier.SYSTEM_RECOGNIZER.level, engineTag = "系统语音输入") }
        observeCompletedTasksForVoiceReport()
        handleRecognizedUtterance(spoken, token)
    }

    fun start(continuous: Boolean = true) {
        if (!hasRecordAudioPermission()) {
            _state.update {
                it.copy(
                    phase = VoicePhase.ERROR,
                    active = false,
                    statusPrompt = "请先授予麦克风权限",
                    errorMessage = "缺少麦克风录音权限，请在系统设置中允许 Sol Next 使用麦克风。",
                    needsApiKeyConfig = false,
                    systemVoiceSheetRequest = 0L,
                )
            }
            return
        }

        val voiceCfg = app.realtimeVoicePrefs.state.value
        val forceLocalOnly = voiceCfg.engineMode == SolVoiceEngineMode.LOCAL_ONLY
        val onDeviceProReady = SolSenseVoiceModelManager.isReady(app)
        val callCfg = runCatching { app.calls.settings.state.value }.getOrNull()
        val hasExplicitCustomRealtime = !forceLocalOnly && (
            voiceCfg.customRealtimeConfigured ||
                (callCfg != null && callCfg.credentialsConfigured && !callCfg.usingBundledCredentials)
            )
        val realtime = if (hasExplicitCustomRealtime) resolveRealtimeTarget() else null
        val hasModelApi = runCatching { app.hasVoiceTextModelApi() }.getOrDefault(false)
        val cloud = if (!forceLocalOnly) resolveCloudAsrTarget() else null
        val hasBuiltInFreeCloud = !forceLocalOnly && voiceCfg.useBuiltInFreeCloudVoice && cloud?.managed == null
        val hasBuiltInVoice = onDeviceProReady || cloud?.managed != null || hasBuiltInFreeCloud ||
            SolCloudAsrEngine.isAvailable(app) || SolLocalNeuralTts.isAvailable(app)
        if (!hasBuiltInVoice && SolVoiceTiers.shouldBlockZeroKeyPreflight(realtime != null, hasModelApi)) {
            stop()
            showVoiceError(
                prompt = SolVoiceTiers.ZERO_KEY_PROMPT,
                message = SolVoiceTiers.ZERO_KEY_MESSAGE,
                needsApiKeyConfig = true,
            )
            return
        }

        stop()
        runCatching { app.wakeWord.releaseMicImmediatelyForLiveVoice() }
        SolLocalNeuralTts.stopActivePreview()
        _micMuted.value = false
        app.voiceSpeaker.stop()
        tts.warmUp()
        if (hasBuiltInFreeCloud) {
            scope.launch(Dispatchers.IO) { runCatching { SolFreeCloudVoice.warmConnection() } }
        }
        if (onDeviceProReady) {
            scope.launch(Dispatchers.Default) { runCatching { localNeuralAsr.warmUp() } }
        }
        if (hasModelApi) {
            runCatching { app.session.onWakeupPrewarm("dawn_orbit_voice", warmKv = false) }
        }

        sessionStartedAtMs = SystemClock.elapsedRealtime()
        ambientFloor = null
        lastCascadeFailure = null
        lastCascadeDetail = ""
        silentTurns = 0
        cloudTarget = cloud
        // When Supercharged On-Device SenseVoice-Small Pro is installed, live voice immediately prefers
        // SolLocalNeuralAsr (Rust 2024 Fbank + live pseudo-streaming partials + Hotwords + Emotion sync)
        // before falling back to Cloud BYOK ASR or Android System SpeechRecognizer!
        cascade = when {
            forceLocalOnly && onDeviceProReady -> listOf(
                SolVoiceTier.LOCAL_NEURAL_ASR,
                SolVoiceTier.SYSTEM_RECOGNIZER,
            )
            forceLocalOnly -> listOf(SolVoiceTier.SYSTEM_RECOGNIZER)
            cloud?.managed != null && realtime == null -> listOf(SolVoiceTier.CLOUD_ASR)
            onDeviceProReady -> buildList {
                if (realtime != null && voiceCfg.engineMode == SolVoiceEngineMode.CUSTOM_REALTIME_API) {
                    add(SolVoiceTier.REALTIME_S2S)
                }
                add(SolVoiceTier.LOCAL_NEURAL_ASR)
                if (cloud != null) add(SolVoiceTier.CLOUD_ASR)
                add(SolVoiceTier.SYSTEM_RECOGNIZER)
            }
            else -> SolVoiceTiers.plan(
                hasRealtimeCredentials = realtime != null,
                openAiRealtimeEligible = false,
                hasCloudApiKey = cloud != null,
                hasLocalNeuralAsr = false,
            )
        }
        val firstTier = cascade.first()
        val tagLabel = when (firstTier) {
            SolVoiceTier.REALTIME_S2S -> "自定义实时语音 API · ${realtime?.model?.take(18).orEmpty()}"
            SolVoiceTier.LOCAL_NEURAL_ASR -> "端侧离线语音识别"
            SolVoiceTier.CLOUD_ASR -> "云端 SOTA 语音 · ${cloud?.label.orEmpty()}"
            SolVoiceTier.SYSTEM_RECOGNIZER -> "系统内置语音 · 免配 API"
        }
        _state.value = VoiceState(
            continuousDuplex = continuous,
            active = true,
            phase = VoicePhase.CONNECTING,
            engineTag = tagLabel,
            statusPrompt = when (firstTier) {
                SolVoiceTier.REALTIME_S2S -> "正在连接实时语音 API…"
                SolVoiceTier.LOCAL_NEURAL_ASR -> "正在启动端侧离线语音识别…"
                SolVoiceTier.CLOUD_ASR -> "正在启动云端语音识别…"
                SolVoiceTier.SYSTEM_RECOGNIZER -> "正在启动系统语音识别…"
            },
            systemVoiceSheetRequest = 0L,
        )
        observeCompletedTasksForVoiceReport()
        runTier(firstTier, continuous, realtime)
    }

    private fun cancelAndTrackVoiceJob(): Job? {
        val interruption = interruptionJob
        interruptionJob = null
        interruption?.cancel()
        if (interruption != null) voiceJob?.cancel()
        val prev = interruption ?: voiceJob ?: drainingVoiceJob.get()
        voiceJob = null
        if (prev != null) {
            drainingVoiceJob.set(prev)
            // Wake any blocked AudioRecord.read() immediately so the previous job releases hardware fast.
            runCatching { activeAudioRecord.get()?.stop() }
            prev.cancel()
        }
        return prev
    }

    private suspend fun awaitPreviousVoiceJobRelease(prevJob: Job?) {
        val myJob = kotlinx.coroutines.currentCoroutineContext()[Job]
        val toWait = prevJob ?: drainingVoiceJob.get()
        if (toWait != null && toWait !== myJob && !toWait.isCompleted) {
            runCatching { activeAudioRecord.get()?.stop() }
            toWait.cancel()
            withTimeoutOrNull(700L) { runCatching { toWait.join() } }
        }
        if (toWait != null && toWait !== myJob && toWait.isCompleted) {
            drainingVoiceJob.compareAndSet(toWait, null)
        }
    }

    fun stop() {
        runToken.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(recognizerCallbackToken)
        rearmJob?.cancel()
        rearmJob = null
        cancelAndTrackVoiceJob()
        taskReportJob?.cancel()
        taskReportJob = null
        chatJob?.cancel()
        chatJob = null
        ttsPulseJob?.cancel()
        ttsPulseJob = null
        tier3TimerJob?.cancel()
        tier3TimerJob = null
        commitRequested = false
        heardSpeechInTurn = false
        currentTier = null
        activeBargeInFlush.set(null)
        activeSession.getAndSet(null)?.let { runCatching { it.close() } }
        destroyRecognizer()
        runCatching { tts.stop() }
        tts.useCommunicationRoute(false)
        lastHeadset = false
        runCatching { audioRouter.release() }
        _micMuted.value = false
        _micAmplitude.value = 0f
        _aiAmplitude.value = 0f
        runCatching { app.starPet.updateVoiceAmplitude(0f) }
        _state.update {
            VoiceState(
                phase = VoicePhase.IDLE,
                active = false,
                continuousDuplex = false,
                statusPrompt = "说出你的指令",
                engineTag = it.engineTag,
                lastUserText = "",
                liveAiText = "",
                hasCapturedAudio = false,
                systemVoiceSheetRequest = 0L,
            )
        }
    }

    /** Releases all TTS engines, audio sessions, and coroutines when the host tears down. */
    fun shutdown() {
        stop()
        runCatching { tts.shutdown() }
        runCatching { localNeuralAsr.releaseIdleOnDeviceEngine() }
        runCatching { localNeuralTts.shutdown() }
        runCatching { localNeuralVad.shutdown() }
        runCatching { localNeuralDenoiser.shutdown() }
        scope.cancel()
    }

    /** Speaks a concise verbal update/completion inside the active voice session (or TTS), respecting task voice broadcast policy. */
    fun speakTaskOutcome(rawText: String, verified: Boolean = true) {
        val allowTaskVoice = ai.sol.next.os.SolAudioDeviceDetector.shouldAutoSpeakTask(
            context = app,
            mode = app.settings.taskVoiceBroadcastMode.value,
        )
        if (!allowTaskVoice) {
            if (_state.value.active && currentTier != SolVoiceTier.REALTIME_S2S) afterTurnFinished(runToken.get())
            return
        }
        val clean = formatConciseTaskReport(rawText, verified = verified)
        if (clean.isEmpty()) {
            if (_state.value.active && currentTier != SolVoiceTier.REALTIME_S2S) afterTurnFinished(runToken.get())
            return
        }
        val live = activeSession.get()
        val st = _state.value
        when {
            live != null && st.active && currentTier == SolVoiceTier.REALTIME_S2S -> {
                runCatching { live.sendGreeting(clean) }
                _state.update {
                    it.copy(phase = VoicePhase.SPEAKING, liveAiText = clean, statusPrompt = "Sol 正在播报结果 · 说话可打断")
                }
            }
            st.active -> speakThenContinue(clean, runToken.get())
            else -> tts.speak(clean)
        }
    }

    private fun onAudioFocusLost(transient: Boolean) {
        mainHandler.post {
            if (!_state.value.active) return@post
            val carrier = runCatching { app.getSystemService(AudioManager::class.java)?.mode == AudioManager.MODE_IN_CALL }.getOrDefault(false)
            // Duckable media, notifications and TTS itself can revoke focus without revoking capture.
            if (!carrier && (transient || _state.value.continuousDuplex)) return@post
            Log.i(TAG, "Audio focus lost (transient=$transient) -> stopping voice cleanly")
            stop()
            _state.update {
                it.copy(
                    statusPrompt = if (transient) "语音已暂停 · 其他音频占用中" else "说出你的指令",
                )
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Amplitude emission (high-rate dedicated flows + throttled VoiceState sync)
    // ---------------------------------------------------------------------------------------------

    private fun publishMicAmplitude(value: Float, force: Boolean = false) {
        val clamped = value.coerceIn(0f, 1f)
        _micAmplitude.value = clamped
        val now = SystemClock.elapsedRealtime()
        val cur = _state.value.micAmplitude
        val shouldEmitState = force ||
            (clamped == 0f && cur != 0f) ||
            (now - lastMicStateEmitMs >= AMPLITUDE_STATE_INTERVAL_MS && abs(clamped - cur) >= 0.02f)
        if (shouldEmitState) {
            lastMicStateEmitMs = now
            _state.update { it.copy(micAmplitude = clamped) }
            runCatching { app.starPet.updateVoiceAmplitude(clamped) }
        }
    }

    private fun publishAiAmplitude(value: Float, force: Boolean = false) {
        val clamped = value.coerceIn(0f, 1f)
        _aiAmplitude.value = clamped
        val now = SystemClock.elapsedRealtime()
        val cur = _state.value.aiAmplitude
        val shouldEmitState = force ||
            (clamped == 0f && cur != 0f) ||
            (now - lastAiStateEmitMs >= AMPLITUDE_STATE_INTERVAL_MS && abs(clamped - cur) >= 0.02f)
        if (shouldEmitState) {
            lastAiStateEmitMs = now
            _state.update { it.copy(aiAmplitude = clamped) }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Cascade
    // ---------------------------------------------------------------------------------------------

    private class RealtimeTarget(
        val creds: VolcRealtimeCredentials,
        val protocol: CallVoiceProtocol,
        val speaker: String,
        val model: String,
        val endpoint: String = if (protocol == CallVoiceProtocol.OPENAI_REALTIME) OpenAiCallProtocol.ENDPOINT else VolcRealtimeProtocol.ENDPOINT,
    )

    private fun resolveRealtimeTarget(): RealtimeTarget? {
        val cfgVer = runCatching { app.realtimeVoicePrefs.configVersion.value }.getOrDefault(0L)
        if (cfgVer != lastRealtimeConfigVersion) {
            lastRealtimeConfigVersion = cfgVer
            realtimeBlockedUntil = 0L
        }
        if (SystemClock.elapsedRealtime() < realtimeBlockedUntil) return null
        val rtCfg = app.realtimeVoicePrefs.state.value
        if (rtCfg.engineMode == SolVoiceEngineMode.LOCAL_ONLY) return null

        // 1. User's dedicated Custom Realtime Voice API (OpenAI Realtime, Qwen-Omni-Realtime, Volcengine Duplex, or custom relay)
        if (rtCfg.customRealtimeConfigured) {
            val customCreds = when (rtCfg.protocol) {
                CallVoiceProtocol.OPENAI_REALTIME -> VolcRealtimeCredentials(apiKey = rtCfg.apiKey)
                CallVoiceProtocol.VOLC_DUPLEX -> VolcRealtimeCredentials(appId = rtCfg.volcAppId, accessKey = rtCfg.apiKey)
            }
            if (customCreds.valid) {
                return RealtimeTarget(
                    creds = customCreds,
                    protocol = rtCfg.protocol,
                    speaker = rtCfg.voice,
                    model = rtCfg.model,
                    endpoint = rtCfg.wsEndpoint,
                )
            }
        }

        // 2. Fallback to AI Call realtime credentials if explicitly configured by user
        val cfg = runCatching { app.calls.settings.state.value }.getOrNull()
        val creds = runCatching { app.calls.settings.resolveCredentials() }.getOrNull()
        if (cfg != null && creds != null && creds.valid) {
            val protocol = cfg.voiceProtocol
            val speaker = when (protocol) {
                CallVoiceProtocol.OPENAI_REALTIME ->
                    cfg.speaker.takeIf { s -> SolCallPolicy.OPENAI_SPEAKERS.any { it.first == s } } ?: OpenAiCallProtocol.VOICE
                else -> cfg.speaker.takeIf { it.isNotBlank() && !SolCallPolicy.OPENAI_SPEAKERS.any { p -> p.first == it } }
                    ?: VolcRealtimeConfig.DEFAULT_SPEAKER
            }
            return RealtimeTarget(creds, protocol, speaker, cfg.model)
        }
        val key = app.settings.customApiKey.value.trim()
        val base = app.settings.customApiBaseUrl.value
        if (SolVoiceTiers.isOpenAiRealtimeEligible(base, key)) {
            val openAiCreds = VolcRealtimeCredentials(apiKey = key)
            if (openAiCreds.valid) {
                return RealtimeTarget(openAiCreds, CallVoiceProtocol.OPENAI_REALTIME, OpenAiCallProtocol.VOICE, OpenAiCallProtocol.MODEL)
            }
        }
        return null
    }

    private fun resolveCloudAsrTarget(): CloudAsrTarget? {
        if (app.realtimeVoicePrefs.state.value.engineMode == SolVoiceEngineMode.LOCAL_ONLY) return null
        // 1. User's SOTA BYOK Cloud ASR provider from SolRealtimeVoicePrefs
        val rtAsr = app.realtimeVoicePrefs.getCloudAsrConfig()
        if (rtAsr.configured && rtAsr.provider != SolAsrProvider.SYSTEM_NATIVE && rtAsr.provider != SolAsrProvider.SOL_FREE_CLOUD) {
            val t = CloudAsrTarget(
                baseUrl = rtAsr.effectiveEndpoint,
                apiKey = rtAsr.apiKey,
                chatModel = rtAsr.effectiveModel,
                preferredModel = rtAsr.effectiveModel,
                label = rtAsr.provider.labelZh,
                provider = rtAsr.provider,
                language = rtAsr.language,
            )
            if (t.fingerprint !in unsupportedCloudTargets) return t
        }
        // 2. Dedicated SolVoiceAsrPrefs (backwards-compatible)
        val dedicated = asrPrefs.state.value
        if (dedicated.configured && dedicated.provider != SolAsrProvider.SYSTEM_NATIVE && dedicated.provider != SolAsrProvider.SOL_FREE_CLOUD) {
            val t = CloudAsrTarget(
                baseUrl = dedicated.effectiveEndpoint,
                apiKey = dedicated.apiKey,
                chatModel = dedicated.effectiveModel,
                preferredModel = dedicated.effectiveModel,
                label = if (dedicated.provider == SolAsrProvider.CUSTOM_OPENAI_COMPAT) {
                    SolCloudAsrClient.hostOf(dedicated.effectiveEndpoint).ifBlank { "云端语音识别" }
                } else {
                    dedicated.provider.labelZh
                },
                provider = dedicated.provider,
                language = dedicated.language,
            )
            if (t.fingerprint !in unsupportedCloudTargets) return t
        }
        app.managedVoice("transcription")?.let { selection ->
            return CloudAsrTarget(
                baseUrl = "", apiKey = "", chatModel = "", preferredModel = selection.model.id,
                label = selection.model.displayName, managed = selection,
            )
        }
        // 3. Auto-reuse allowlisted audio-capable BYOK LLM key (OpenAI / Groq / SiliconFlow / Gemini / DashScope)
        val key = app.settings.customApiKey.value.trim()
        val base = app.settings.customApiBaseUrl.value
        val model = app.settings.customModelId.value
        if (key.isNotEmpty() && SolCloudAsrClient.supportsCloudAsr(base, model, isDedicatedAsr = false)) {
            val inferred = SolAsrProvider.inferFromUrl(base)
            val t = CloudAsrTarget(
                baseUrl = base,
                apiKey = key,
                chatModel = model,
                preferredModel = "",
                label = SolCloudAsrClient.hostOf(base).ifBlank { "云端" },
                provider = inferred,
                language = app.realtimeVoicePrefs.state.value.asrLanguage,
            )
            if (t.fingerprint !in unsupportedCloudTargets) return t
        }
        // 4. Built-in Zero-Config Free Cloud Voice ASR (default when no BYOK ASR is configured)
        val rtVoice = app.realtimeVoicePrefs.state.value
        if (rtVoice.useBuiltInFreeCloudVoice && !SolFreeCloudVoice.isAsrCoolingDown()) {
            val freeTarget = CloudAsrTarget(
                baseUrl = SolFreeCloudVoice.ASR_URL,
                apiKey = "",
                chatModel = SolFreeCloudVoiceClient.DEFAULT_ASR_MODEL,
                preferredModel = SolFreeCloudVoiceClient.DEFAULT_ASR_MODEL,
                label = "云端语音",
                provider = SolAsrProvider.SOL_FREE_CLOUD,
                language = rtVoice.asrLanguage,
            )
            if (freeTarget.fingerprint !in unsupportedCloudTargets) return freeTarget
        }
        return null
    }

    private fun hasAnyCloudKey(): Boolean =
        app.settings.customApiKey.value.isNotBlank() ||
            asrPrefs.state.value.configured ||
            app.realtimeVoicePrefs.state.value.hasCloudAsrConfigured

    private fun runTier(tier: SolVoiceTier, continuous: Boolean, realtime: RealtimeTarget? = null) {
        currentTier = tier
        when (tier) {
            SolVoiceTier.REALTIME_S2S -> {
                val target = realtime ?: resolveRealtimeTarget()
                if (target == null) fallbackFrom(tier, continuous, null, "") else startFullDuplexRealtime(target, continuous)
            }
            SolVoiceTier.CLOUD_ASR -> {
                val target = cloudTarget ?: resolveCloudAsrTarget()
                if (target == null) fallbackFrom(tier, continuous, null, "") else startCloudAsrTurn(target, continuous)
            }
            SolVoiceTier.LOCAL_NEURAL_ASR -> startLocalNeuralAsr(continuous)
            SolVoiceTier.SYSTEM_RECOGNIZER -> startSystemRecognizer(continuous)
        }
    }

    /** Moves to the next tier of the cascade after [failed] could not run. */
    private fun fallbackFrom(failed: SolVoiceTier, continuous: Boolean, failure: SolVoiceTiers.Failure?, detail: String) {
        if (failure != null) {
            lastCascadeFailure = failure
            lastCascadeDetail = detail
        }
        val idx = cascade.indexOf(failed)
        val next = cascade.getOrNull(idx + 1)
        Log.i(TAG, "Voice tier $failed unavailable (${failure ?: "skip"} $detail) -> ${next ?: "error"}")
        if (next == null) {
            showCascadeError(failure ?: SolVoiceTiers.Failure.NO_RECOGNIZER, detail)
            return
        }
        val hint = when (next) {
            SolVoiceTier.CLOUD_ASR -> "实时语音暂不可用，已切换云端识别"
            SolVoiceTier.LOCAL_NEURAL_ASR -> if (SolSenseVoiceModelManager.isReady(app)) "已切换端侧离线语音识别" else "已切换端侧流式语音"
            SolVoiceTier.SYSTEM_RECOGNIZER -> "已切换系统语音识别"
            SolVoiceTier.REALTIME_S2S -> "正在接通实时语音…"
        }
        val expectedToken = runToken.get()
        if (!_state.value.active) return
        _state.update { it.copy(statusPrompt = hint) }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (expectedToken == runToken.get() && _state.value.active) runTier(next, continuous)
        } else {
            mainHandler.postAtTime(
                {
                    if (expectedToken == runToken.get() && _state.value.active) {
                        runTier(next, continuous)
                    }
                },
                recognizerCallbackToken,
                SystemClock.uptimeMillis(),
            )
        }
    }

    private fun showCascadeError(failure: SolVoiceTiers.Failure, detail: String) {
        val providerHost = SolCloudAsrClient.hostOf(app.settings.customApiBaseUrl.value)
        val effective = if (failure == SolVoiceTiers.Failure.NO_RECOGNIZER) {
            // Prefer the more specific earlier failure (bad key / network) over the generic one.
            lastCascadeFailure?.takeIf { it != SolVoiceTiers.Failure.NO_RECOGNIZER } ?: failure
        } else failure
        val copy = SolVoiceTiers.errorCopy(
            failure = effective,
            hasCloudApiKey = hasAnyCloudKey(),
            providerHost = providerHost,
            detail = if (effective == failure) detail else lastCascadeDetail,
        )
        showVoiceError(copy.statusPrompt, copy.errorMessage, copy.needsApiKeyConfig)
    }

    private fun showVoiceError(prompt: String, message: String, needsApiKeyConfig: Boolean) {
        runToken.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(recognizerCallbackToken)
        rearmJob?.cancel()
        rearmJob = null
        cancelAndTrackVoiceJob()
        taskReportJob?.cancel()
        taskReportJob = null
        chatJob?.cancel()
        chatJob = null
        ttsPulseJob?.cancel()
        ttsPulseJob = null
        tier3TimerJob?.cancel()
        tier3TimerJob = null
        currentTier = null
        commitRequested = false
        heardSpeechInTurn = false
        activeBargeInFlush.set(null)
        activeSession.getAndSet(null)?.let { runCatching { it.close() } }
        destroyRecognizer()
        runCatching { tts.stop() }
        tts.useCommunicationRoute(false)
        lastHeadset = false
        runCatching { audioRouter.release() }
        _micAmplitude.value = 0f
        _aiAmplitude.value = 0f
        runCatching { app.starPet.updateVoiceAmplitude(0f) }
        _state.update {
            it.copy(
                phase = VoicePhase.ERROR,
                active = false,
                continuousDuplex = false,
                micAmplitude = 0f,
                aiAmplitude = 0f,
                partialUserText = "",
                canCommitRecording = false,
                hasCapturedAudio = false,
                recordingSeconds = 0,
                statusPrompt = prompt,
                errorMessage = message,
                needsApiKeyConfig = needsApiKeyConfig,
                tier = 0,
                systemVoiceSheetRequest = 0L,
            )
        }
    }

    private fun enterIdle(prompt: String) {
        runToken.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(recognizerCallbackToken)
        rearmJob?.cancel()
        rearmJob = null
        cancelAndTrackVoiceJob()
        taskReportJob?.cancel()
        taskReportJob = null
        chatJob?.cancel()
        chatJob = null
        ttsPulseJob?.cancel()
        ttsPulseJob = null
        tier3TimerJob?.cancel()
        tier3TimerJob = null
        currentTier = null
        commitRequested = false
        heardSpeechInTurn = false
        activeBargeInFlush.set(null)
        activeSession.getAndSet(null)?.let { runCatching { it.close() } }
        destroyRecognizer()
        runCatching { tts.stop() }
        tts.useCommunicationRoute(false)
        lastHeadset = false
        runCatching { audioRouter.release() }
        _micAmplitude.value = 0f
        _aiAmplitude.value = 0f
        runCatching { app.starPet.updateVoiceAmplitude(0f) }
        _state.update {
            it.copy(
                phase = VoicePhase.IDLE,
                active = false,
                continuousDuplex = false,
                micAmplitude = 0f,
                aiAmplitude = 0f,
                partialUserText = "",
                canCommitRecording = false,
                hasCapturedAudio = false,
                recordingSeconds = 0,
                statusPrompt = prompt,
                errorMessage = null,
                needsApiKeyConfig = false,
                tier = 0,
                systemVoiceSheetRequest = 0L,
            )
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Tier 1 — Full-duplex S2S realtime
    // ---------------------------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun startFullDuplexRealtime(target: RealtimeTarget, continuous: Boolean, reconnect: Boolean = false) {
        val token = runToken.incrementAndGet()
        val protocol = target.protocol
        val engineName = if (protocol == CallVoiceProtocol.OPENAI_REALTIME) "OpenAI Realtime 全双工" else "Seeduplex 3.0 全双工"
        _state.update {
            it.copy(
                phase = VoicePhase.CONNECTING,
                active = true,
                continuousDuplex = continuous,
                statusPrompt = "正在接通实时语音…",
                engineTag = engineName,
                tier = 1,
                canCommitRecording = false,
                errorMessage = null,
                needsApiKeyConfig = false,
                systemVoiceSheetRequest = 0L,
            )
        }
        dropAiAudio = false
        val prevVoiceJob = cancelAndTrackVoiceJob()

        voiceJob = scope.launch(Dispatchers.IO) {
            var recorder: AudioRecord? = null
            var player: AudioTrack? = null
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null
            var agc: AutomaticGainControl? = null
            var session: VolcRealtimeSession? = null
            var failure: Throwable? = null
            val micFailure = AtomicReference<Throwable?>(null)

            try {
                awaitPreviousVoiceJobRelease(prevVoiceJob)
                if (token != runToken.get()) return@launch
                val endpoint = target.endpoint.ifBlank {
                    if (protocol == CallVoiceProtocol.OPENAI_REALTIME) OpenAiCallProtocol.ENDPOINT else VolcRealtimeProtocol.ENDPOINT
                }
                val activeLang = ai.sol.next.i18n.SolI18n.resolveForContext(app, app.settings.appLanguage.value)
                val realtimeClient = VolcRealtimeClient(realtimeHttp, endpoint, connectTimeoutMs = 8_000L)
                val realtimeConfig = VolcRealtimeConfig(
                    systemPrompt = "$REALTIME_VOICE_SYSTEM_PROMPT\n${ai.sol.next.i18n.SolI18n.llmLanguageDirective(activeLang)}",
                    speaker = target.speaker,
                    model = target.model,
                    enablePhoneDtmf = false,
                    protocol = protocol,
                )
                var established: VolcRealtimeSession? = null
                for (attempt in (if (reconnect) 1 else 0)..1) {
                    try {
                        established = realtimeClient.connect(target.creds, realtimeConfig)
                        break
                    } catch (error: VolcRealtimeException) {
                        if (!shouldRetryRealtimeConnect(error.kind, attempt)) throw error
                        Log.i(TAG, "Realtime voice handshake timed out or lost transport; retrying once")
                        delay(250L)
                    }
                }
                session = established ?: throw VolcRealtimeException(VolcRealtimeException.Kind.NETWORK)
                if (token != runToken.get()) return@launch
                activeSession.set(session)
                session.setMuted(false)

                // Call-style routing: MODE_IN_COMMUNICATION + loudspeaker (or BT/wired headset) + focus.
                val route = audioRouter.engageCommunication()
                _speakerOn.value = route == "speaker" || route == "speaker_legacy"
                Log.i(TAG, "Realtime voice audio route: $route")

                // 1. Hardware-DSP 16 kHz (with automatic 48k/44.1k HAL fallback + resampling) mono capture.
                // Only pin Bluetooth SCO input when communication mode actually routed to a BT/headset path!
                val allowBtScoInput = route.startsWith("headset") || route.startsWith("bt_sco")
                val opened = openRecorder(
                    VolcRealtimeProtocol.INPUT_RATE,
                    VolcRealtimeProtocol.CHUNK_BYTES * 6,
                    listOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC),
                    allowBluetoothScoInput = allowBtScoInput,
                )
                recorder = opened.record
                val captureSampleRate = opened.sampleRate
                activeAudioRecord.set(recorder)
                val recSessionId = recorder.audioSessionId
                if (AcousticEchoCanceler.isAvailable()) aec = runCatching { AcousticEchoCanceler.create(recSessionId)?.apply { enabled = true } }.getOrNull()
                if (NoiseSuppressor.isAvailable()) ns = runCatching { NoiseSuppressor.create(recSessionId)?.apply { enabled = true } }.getOrNull()
                if (AutomaticGainControl.isAvailable()) agc = runCatching { AutomaticGainControl.create(recSessionId)?.apply { enabled = true } }.getOrNull()

                // 2. 24 kHz PCM16 playback paired to recSessionId for OEM hardware AEC reference.
                player = openRealtimePlayer(recSessionId)

                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw MicUnavailableException("麦克风被占用")
                player.play()

                _state.update {
                    it.copy(
                        phase = VoicePhase.LISTENING,
                        statusPrompt = if (it.continuousDuplex) "正在聆听 · 随时说话或打断" else "正在聆听…",
                    )
                }

                var liveRec: AudioRecord = checkNotNull(recorder)
                var liveCaptureRate = captureSampleRate
                val livePlay = player
                val liveSession = session
                // Serialize flush/teardown only — NEVER held across blocking AudioTrack.write()!
                val flushLock = Any()
                val playClosed = AtomicBoolean(false)
                val playedFrames = AtomicLong(0L)
                // Bounded queue (64 chunks ~1.5-2.5s) prevents unbounded heap growth under slow audio output.
                val playQueue = Channel<ByteArray>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
                val executeFlushIo = { heardFrames: Long ->
                    synchronized(flushLock) {
                        if (!playClosed.get()) {
                            runCatching {
                                livePlay.pause()
                                livePlay.flush()
                                livePlay.play()
                            }
                        }
                    }
                    runCatching {
                        val trunc = liveSession.playbackTruncation
                        if (trunc != null && trunc.hasAudio) trunc.interrupt(heardFrames)
                    }
                    Unit
                }
                val flushNow = {
                    while (playQueue.tryReceive().isSuccess) Unit
                    val heardFrames = playedFrames.getAndSet(0L)
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        scope.launch(Dispatchers.IO) { executeFlushIo(heardFrames) }
                    } else {
                        executeFlushIo(heardFrames)
                    }
                    Unit
                }
                activeBargeInFlush.set(flushNow)

                // Playback pump: AudioTrack.write blocks, so it must NEVER hold a lock shared with bargeIn()
                // and must never run on the event collector (a blocked collector overflows the session's 32-event buffer).
                val playJob = launch(Dispatchers.IO) {
                    val maxWriteBytes = 1920 // 40 ms @ 24 kHz mono PCM16 for responsive barge-in
                    for (pcm in playQueue) {
                        if (dropAiAudio || playClosed.get()) continue
                        var pos = 0
                        while (pos < pcm.size && isActive && !dropAiAudio && !playClosed.get()) {
                            val sliceLen = minOf(maxWriteBytes, pcm.size - pos)
                            val written = runCatching { livePlay.write(pcm, pos, sliceLen) }.getOrDefault(0)
                            if (written <= 0) break
                            pos += written
                            playedFrames.addAndGet((written / 2).toLong())
                        }
                    }
                }

                // Uplink mic pump (20 ms frames -> WebSocket + 50 Hz waveform). Catch MicUnavailableException
                // cleanly inside this child coroutine so it NEVER escapes as an uncaught crash!
                val micJob = launch(Dispatchers.IO) {
                    try {
                        val frame = ByteArray(VolcRealtimeProtocol.CHUNK_BYTES)
                        val frameShorts = ShortArray(VolcRealtimeProtocol.CHUNK_BYTES / 2)
                        val readRecovery = AudioReadRecovery()
                        var smoothedMic = 0f
                        var zeroFrames = 0
                        var warnedSilent = false
                        while (isActive) {
                            val failedRecorder = liveRec
                            val samplesRead = if (zeroFrames >= 100 && !warnedSilent) {
                                warnedSilent = true
                                zeroFrames = 0
                                AudioRecord.ERROR_DEAD_OBJECT
                            } else readNormalized16kShorts(failedRecorder, liveCaptureRate, frameShorts, { isActive }, readRecovery)
                            if (samplesRead < 0) {
                                val reopened = recoverAudioRecord(
                                    previous = failedRecorder,
                                    requestedRate = VolcRealtimeProtocol.INPUT_RATE,
                                    minBytes = VolcRealtimeProtocol.CHUNK_BYTES * 6,
                                    sources = listOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC),
                                    allowBluetoothScoInput = audioRouter.isHeadsetActive(),
                                    pinPreferredDevice = !warnedSilent,
                                    recovery = readRecovery,
                                )
                                if (!isActive) break
                                if (reopened == null) throw MicUnavailableException("麦克风音频流持续中断 ($samplesRead)")
                                liveRec = reopened.record
                                liveCaptureRate = reopened.sampleRate
                                recorder = reopened.record
                                runCatching { aec?.release() }; aec = null
                                runCatching { ns?.release() }; ns = null
                                runCatching { agc?.release() }; agc = null
                                val sid = reopened.record.audioSessionId
                                aec = runCatching { AcousticEchoCanceler.create(sid)?.apply { enabled = true } }.getOrNull()
                                ns = runCatching { NoiseSuppressor.create(sid)?.apply { enabled = true } }.getOrNull()
                                agc = runCatching { AutomaticGainControl.create(sid)?.apply { enabled = true } }.getOrNull()
                                continue
                            }
                            if (!isActive) break
                            val off = samplesRead * 2
                            shortsToLittleEndianBytes(frameShorts, samplesRead, frame)
                            if (_micMuted.value) {
                                frame.fill(0, 0, off)
                                smoothedMic = 0f
                                publishMicAmplitude(0f)
                                liveSession.sendPcm16(frame, off)
                                continue
                            }
                            val rms = pcm16Rms(frame, off)
                            if (rms == 0f) zeroFrames++ else {
                                zeroFrames = 0
                                warnedSilent = false
                            }
                            if (zeroFrames == 150) throw MicUnavailableException("麦克风没有声音")
                            smoothedMic = smoothedMic * 0.62f + rmsToAmplitude(rms) * 0.38f
                            publishMicAmplitude(smoothedMic)
                            liveSession.sendPcm16(frame, off)
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        micFailure.compareAndSet(null, t)
                        runCatching { liveSession.close() }
                    }
                }

                val aiBuf = StringBuilder()
                val preview = StreamRenderBuffer.VoicePreview(StreamRenderBuffer.displayHz(app))
                val dispatchLock = Any()
                val stitchedSegments = mutableListOf<String>()
                var lastPartial = ""
                var lastDispatchedText = ""
                var lastDispatchedAt = 0L
                var partialFallbackJob: Job? = null
                var holdCommitJob: Job? = null

                fun dispatchFinal(text: String, expectedIfConditional: String? = null) {
                    if (token != runToken.get()) return
                    val now = SystemClock.elapsedRealtime()
                    var matched = true
                    var stillHolding = false
                    val go = synchronized(dispatchLock) {
                        if (expectedIfConditional != null) {
                            val current = SolSemanticTurnDetector.stitchSegments(stitchedSegments, lastPartial)
                            if (current != expectedIfConditional || current.isEmpty()) {
                                matched = false
                                stillHolding = stitchedSegments.isNotEmpty() || lastPartial.isNotEmpty()
                                return@synchronized false
                            }
                        }
                        stitchedSegments.clear()
                        lastPartial = ""
                        val dup = text == lastDispatchedText && (now - lastDispatchedAt) < 6_000L
                        if (!dup) {
                            lastDispatchedText = text
                            lastDispatchedAt = now
                        }
                        !dup
                    }
                    if (!matched) {
                        if (!stillHolding) dropAiAudio = false
                        return
                    }
                    dropAiAudio = false
                    _state.update { it.copy(partialUserText = "", lastUserText = text) }
                    if (go) routeRealtimeUtterance(text)
                }

                fun scheduleSemanticCommitOrDispatch(segment: String, fromFinalEvent: Boolean) {
                    val (merged, tier) = synchronized(dispatchLock) {
                        if (fromFinalEvent) {
                            stitchedSegments.add(segment)
                            lastPartial = ""
                            val combined = SolSemanticTurnDetector.stitchSegments(stitchedSegments)
                            combined to SolSemanticTurnDetector.classify(combined)
                        } else {
                            lastPartial = segment
                            val combined = SolSemanticTurnDetector.stitchSegments(stitchedSegments, segment)
                            combined to SolSemanticTurnDetector.classify(combined)
                        }
                    }
                    if (merged.isEmpty()) return

                    if (fromFinalEvent) {
                        partialFallbackJob?.cancel()
                        holdCommitJob?.cancel()
                        val shouldHoldIncomplete = tier == SolSemanticTurnDetector.TurnTier.INCOMPLETE_LEAD_IN ||
                            tier == SolSemanticTurnDetector.TurnTier.INCOMPLETE_DANGLING
                        if (!shouldHoldIncomplete) {
                            dispatchFinal(merged)
                        } else {
                            // Hold incomplete lead-in ("打开抖音" / "打开抖音帮我") briefly & mute premature
                            // server reply audio so the user can seamlessly finish stating the action!
                            dropAiAudio = true
                            flushNow()
                            val holdHint = if (tier == SolSemanticTurnDetector.TurnTier.INCOMPLETE_LEAD_IN) {
                                "继续说要做什么…（${merged.take(14)}）"
                            } else {
                                "继续说，我在听…（${merged.take(14)}）"
                            }
                            _state.update {
                                it.copy(
                                    phase = VoicePhase.LISTENING,
                                    partialUserText = merged,
                                    statusPrompt = holdHint,
                                )
                            }
                            holdCommitJob = launch {
                                delay(tier.requiredSilenceMs.toLong())
                                if (token != runToken.get()) return@launch
                                dispatchFinal(merged, expectedIfConditional = merged)
                            }
                        }
                    } else {
                        holdCommitJob?.cancel()
                        _state.update {
                            it.copy(
                                phase = VoicePhase.LISTENING,
                                partialUserText = merged,
                                statusPrompt = "正在识别：${merged.take(24)}",
                            )
                        }
                        // If the provider delays / drops the final transcript, promote a stable partial
                        // using semantic turn patience so incomplete lead-ins are never clipped!
                        partialFallbackJob?.cancel()
                        val promoteDelayMs = maxOf(PARTIAL_PROMOTE_MS, tier.requiredSilenceMs.toLong() + 650L)
                        partialFallbackJob = launch {
                            delay(promoteDelayMs)
                            if (token != runToken.get()) return@launch
                            dispatchFinal(merged, expectedIfConditional = merged)
                        }
                    }
                }

                try {
                    liveSession.events.collect { ev ->
                        if (token != runToken.get()) throw CancellationException("voice_superseded")
                        when (ev) {
                            is VolcRealtimeEvent.Audio -> {
                                if (dropAiAudio) return@collect
                                val aiRms = rmsToAmplitude(pcm16Rms(ev.pcm, ev.pcm.size))
                                val nextAiAmp = (_aiAmplitude.value * 0.5f + aiRms * 0.5f).coerceIn(0f, 1f)
                                if (_state.value.phase != VoicePhase.SPEAKING) {
                                    _state.update {
                                        it.copy(
                                            phase = VoicePhase.SPEAKING,
                                            aiAmplitude = nextAiAmp,
                                            statusPrompt = "Sol 正在回复 · 说话可随时打断",
                                        )
                                    }
                                    _aiAmplitude.value = nextAiAmp
                                } else {
                                    publishAiAmplitude(nextAiAmp)
                                }
                                playQueue.trySend(ev.pcm)
                            }
                            VolcRealtimeEvent.AssistantAudioStarted -> {
                                val holding = synchronized(dispatchLock) { stitchedSegments.isNotEmpty() || lastPartial.isNotEmpty() }
                                if (!holding) {
                                    dropAiAudio = false
                                    playedFrames.set(0L)
                                }
                            }
                            VolcRealtimeEvent.UserSpeaking -> {
                                // User started speaking: flush playback, pause commit timer, and guard against lost speech-end!
                                holdCommitJob?.cancel()
                                flushNow()
                                val heldPrefix = synchronized(dispatchLock) {
                                    SolSemanticTurnDetector.stitchSegments(stitchedSegments, lastPartial)
                                }
                                if (heldPrefix.isEmpty()) {
                                    dropAiAudio = false
                                } else {
                                    // Safety net so dropAiAudio & heldPrefix can never stick forever if UserSpeechEnded is dropped
                                    holdCommitJob = launch {
                                        delay(4_500L)
                                        if (token != runToken.get()) return@launch
                                        dispatchFinal(heldPrefix, expectedIfConditional = heldPrefix)
                                    }
                                }
                                aiBuf.clear()
                                preview.reset()
                                publishAiAmplitude(0f, force = true)
                                _state.update {
                                    it.copy(
                                        phase = VoicePhase.LISTENING,
                                        aiAmplitude = 0f,
                                        partialUserText = heldPrefix.ifEmpty { it.partialUserText },
                                        statusPrompt = if (heldPrefix.isNotEmpty()) "继续说…（${heldPrefix.take(14)}）" else "正在聆听…",
                                    )
                                }
                            }
                            VolcRealtimeEvent.AssistantInterrupted -> {
                                // Server acknowledged our truncation/interrupt: do NOT cancel an active holdCommitJob,
                                // and ensure dropAiAudio can never stay stuck if nothing is being held!
                                flushNow()
                                val heldPrefix = synchronized(dispatchLock) {
                                    SolSemanticTurnDetector.stitchSegments(stitchedSegments, lastPartial)
                                }
                                if (heldPrefix.isEmpty()) {
                                    dropAiAudio = false
                                } else if (holdCommitJob?.isActive != true) {
                                    val fallbackMs = SolSemanticTurnDetector.classify(heldPrefix).requiredSilenceMs.toLong()
                                    holdCommitJob = launch {
                                        delay(fallbackMs)
                                        if (token != runToken.get()) return@launch
                                        dispatchFinal(heldPrefix, expectedIfConditional = heldPrefix)
                                    }
                                }
                                aiBuf.clear()
                                preview.reset()
                                publishAiAmplitude(0f, force = true)
                                _state.update {
                                    it.copy(
                                        phase = VoicePhase.LISTENING,
                                        aiAmplitude = 0f,
                                        partialUserText = heldPrefix.ifEmpty { it.partialUserText },
                                        statusPrompt = if (heldPrefix.isNotEmpty()) "继续说…（${heldPrefix.take(14)}）" else "正在聆听…",
                                    )
                                }
                            }
                            is VolcRealtimeEvent.UserTranscript -> {
                                val cleaned = normalizeVoiceUtterance(ev.text)
                                if (cleaned.isEmpty()) return@collect
                                scheduleSemanticCommitOrDispatch(cleaned, fromFinalEvent = ev.isFinal)
                            }
                            VolcRealtimeEvent.UserSpeechEnded, VolcRealtimeEvent.UserTranscriptionFailed -> {
                                val pending = synchronized(dispatchLock) {
                                    SolSemanticTurnDetector.stitchSegments(stitchedSegments, lastPartial)
                                }
                                if (pending.isNotEmpty()) {
                                    val tier = SolSemanticTurnDetector.classify(pending)
                                    val graceMs = when (tier) {
                                        SolSemanticTurnDetector.TurnTier.COMPLETE_ATOMIC -> SPEECH_END_GRACE_MS
                                        SolSemanticTurnDetector.TurnTier.COMPLETE_STANDARD -> maxOf(SPEECH_END_GRACE_MS, 820L)
                                        SolSemanticTurnDetector.TurnTier.INCOMPLETE_LEAD_IN -> tier.requiredSilenceMs.toLong()
                                        SolSemanticTurnDetector.TurnTier.INCOMPLETE_DANGLING -> tier.requiredSilenceMs.toLong()
                                    }
                                    partialFallbackJob?.cancel()
                                    holdCommitJob?.cancel()
                                    holdCommitJob = launch {
                                        delay(graceMs)
                                        if (token != runToken.get()) return@launch
                                        dispatchFinal(pending, expectedIfConditional = pending)
                                    }
                                } else {
                                    dropAiAudio = false
                                }
                            }
                            is VolcRealtimeEvent.AssistantTranscript -> {
                                if (dropAiAudio) return@collect
                                aiBuf.append(ev.delta)
                                publishVoicePreview(preview, aiBuf)
                            }
                            VolcRealtimeEvent.AssistantTextEnded -> {
                                val finalSpoken = aiBuf.toString().trim()
                                aiBuf.clear()
                                preview.reset()
                                if (!dropAiAudio && finalSpoken.isNotEmpty()) {
                                    publishVoicePreview(preview, finalSpoken, final = true)
                                    preview.reset()
                                }
                            }
                            VolcRealtimeEvent.AssistantAudioEnded -> {
                                val holdingLeadIn = dropAiAudio || synchronized(dispatchLock) {
                                    stitchedSegments.isNotEmpty() || lastPartial.isNotEmpty()
                                }
                                val taskActive = app.session.liveTurn.value?.active == true
                                publishAiAmplitude(0f, force = true)
                                if (holdingLeadIn) {
                                    // Suppressed premature assistant reply while holding an incomplete lead-in: keep listening!
                                    return@collect
                                }
                                _state.update {
                                    it.copy(
                                        phase = if (taskActive) VoicePhase.EXECUTING else VoicePhase.LISTENING,
                                        aiAmplitude = 0f,
                                        statusPrompt = when {
                                            taskActive -> "正在为你执行 · 说话可随时引导"
                                            it.continuousDuplex -> "实时语音对话中 · 随时说话"
                                            else -> "正在聆听…"
                                        },
                                    )
                                }
                                if (!_state.value.continuousDuplex && !taskActive) {
                                    mainHandler.post { if (token == runToken.get()) stop() }
                                }
                            }
                            is VolcRealtimeEvent.Failed -> throw ev.error
                            VolcRealtimeEvent.Closed -> {
                                micFailure.get()?.let { throw it }
                                throw VolcRealtimeException(VolcRealtimeException.Kind.NETWORK)
                            }
                            else -> Unit
                        }
                    }
                    micFailure.get()?.let { throw it }
                    if (isActive && token == runToken.get()) throw VolcRealtimeException(VolcRealtimeException.Kind.NETWORK)
                } finally {
                    activeBargeInFlush.compareAndSet(flushNow, null)
                    partialFallbackJob?.cancel()
                    holdCommitJob?.cancel()
                    playClosed.set(true)
                    playQueue.close()
                    synchronized(flushLock) {
                        runCatching { livePlay.pause() }
                        runCatching { livePlay.flush() }
                    }
                    runCatching { liveRec.stop() }
                    micJob.cancel()
                    playJob.cancel()
                    withContext(NonCancellable) {
                        withTimeoutOrNull(400L) { runCatching { micJob.join() } }
                        withTimeoutOrNull(400L) { runCatching { playJob.join() } }
                    }
                }
            } catch (ce: CancellationException) {
                val mf = micFailure.get()
                if (mf != null && token == runToken.get()) {
                    failure = mf
                } else {
                    throw ce
                }
            } catch (t: Throwable) {
                failure = micFailure.get() ?: t
            } finally {
                activeSession.compareAndSet(session, null)
                activeAudioRecord.compareAndSet(recorder, null)
                runCatching { session?.close() }
                runCatching { aec?.release() }
                runCatching { ns?.release() }
                runCatching { agc?.release() }
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
                runCatching { player?.stop() }
                runCatching { player?.release() }
                runCatching { audioRouter.release() }
            }

            val err = failure ?: return@launch
            if (token != runToken.get()) return@launch
            if (continuous && !reconnect && session != null &&
                (err is java.io.IOException || (err is VolcRealtimeException && shouldRetryRealtimeConnect(err.kind, 0)))) {
                _state.update { it.copy(phase = VoicePhase.CONNECTING, statusPrompt = "连接中断，正在重新接通…") }
                delay(250L)
                mainHandler.post { if (token == runToken.get()) startFullDuplexRealtime(target, true, reconnect = true) }
                return@launch
            }
            val (kind, blockMs) = when {
                err is MicUnavailableException -> SolVoiceTiers.Failure.MIC_UNAVAILABLE to 0L
                err is VolcRealtimeException && err.kind == VolcRealtimeException.Kind.AUTH -> SolVoiceTiers.Failure.ASR_AUTH to 30 * 60_000L
                err is VolcRealtimeException && err.kind == VolcRealtimeException.Kind.RATE_LIMITED -> SolVoiceTiers.Failure.ASR_RATE_LIMITED to 2 * 60_000L
                else -> SolVoiceTiers.Failure.NETWORK to 90_000L
            }
            if (blockMs > 0) realtimeBlockedUntil = SystemClock.elapsedRealtime() + blockMs
            Log.w(TAG, "Realtime voice failed (${err.javaClass.simpleName}: ${err.message}) -> cascading")
            publishMicAmplitude(0f, force = true)
            publishAiAmplitude(0f, force = true)
            // Realtime auth failures are about the voice provider, not the user's LLM key: keep cascading.
            fallbackFrom(
                SolVoiceTier.REALTIME_S2S,
                continuous,
                if (kind == SolVoiceTiers.Failure.ASR_AUTH) SolVoiceTiers.Failure.NETWORK else kind,
                err.message.orEmpty().take(60),
            )
        }
    }

    private fun openRealtimePlayer(recSessionId: Int): AudioTrack {
        val minPlay = AudioTrack.getMinBufferSize(
            VolcRealtimeProtocol.OUTPUT_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4800 * 2)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val fmt = AudioFormat.Builder()
            .setSampleRate(VolcRealtimeProtocol.OUTPUT_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()

        // Pair AudioTrack to the AudioRecord session ID for OEM hardware AEC; fall back if rejected.
        if (recSessionId > 0 && recSessionId != AudioManager.AUDIO_SESSION_ID_GENERATE) {
            val paired = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(fmt)
                    .setSessionId(recSessionId)
                    .setBufferSizeInBytes(minPlay * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            }.getOrNull()
            if (paired != null && paired.state == AudioTrack.STATE_INITIALIZED) return paired
            runCatching { paired?.release() }
        }
        val fallback = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(minPlay * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull()
        if (fallback != null && fallback.state == AudioTrack.STATE_INITIALIZED) return fallback
        runCatching { fallback?.release() }

        // OEM fallback #3: some HarmonyOS / OriginOS HALs reject 24kHz USAGE_VOICE_COMMUNICATION -> use USAGE_MEDIA!
        val mediaAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val mediaTrack = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(mediaAttrs)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(minPlay * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull()
        if (mediaTrack != null && mediaTrack.state == AudioTrack.STATE_INITIALIZED) return mediaTrack
        runCatching { mediaTrack?.release() }
        throw IllegalStateException("扬声器初始化失败")
    }

    /** Only user-enabled continuous sessions listen during playback. No PCM leaves this ring
     * until an interruption is confirmed. Muting discards all buffered onset audio. */
    @SuppressLint("MissingPermission")
    private fun listenForInterruption(token: Int) {
        if (token != runToken.get() || !_state.value.continuousDuplex ||
            (currentTier != SolVoiceTier.CLOUD_ASR && currentTier != SolVoiceTier.LOCAL_NEURAL_ASR)) return
        if (interruptionJob?.isActive == true) return
        val route = audioRouter.engageCommunication()
        if (route == "carrier_in_call" || route == "no_audio_manager") return
        tts.useCommunicationRoute(true)
        lastHeadset = audioRouter.isHeadsetActive()
        lastAec = false
        interruptionJob = scope.launch(Dispatchers.IO) {
            val roll = LiveVoicePreRoll()
            val frame = ShortArray(FRAME_SAMPLES)
            val recovery = AudioReadRecovery()
            val sources = listOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.VOICE_RECOGNITION)
            var record: AudioRecord? = null
            var aec: AcousticEchoCanceler? = null
            var loudFrames = 0
            try {
                while (isActive && token == runToken.get() && _state.value.phase == VoicePhase.SPEAKING) {
                    val opened = openRecorder(VolcRealtimeProtocol.INPUT_RATE, FRAME_BYTES * 8, sources, audioRouter.isHeadsetActive())
                    val rec = opened.record
                    record = rec
                    if (!isActive || token != runToken.get() || !activeAudioRecord.compareAndSet(null, rec)) break
                    aec = runCatching { AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } }.getOrNull()
                    lastAec = runCatching { aec?.enabled == true }.getOrDefault(false)
                    rec.startRecording()
                    while (isActive && token == runToken.get() && _state.value.phase == VoicePhase.SPEAKING) {
                        val n = readNormalized16kShorts(rec, opened.sampleRate, frame, { isActive }, recovery)
                        if (!isActive || n != FRAME_SAMPLES) break
                        if (_micMuted.value) {
                            roll.clear()
                            loudFrames = 0
                            continue
                        }
                        roll.push(frame)
                        lastHeadset = audioRouter.isHeadsetActive()
                        var peak = 0
                        for (sample in frame) peak = maxOf(peak, abs(sample.toInt()))
                        val level = pcm16Rms(frame) * 32768.0
                        val ambient = (ambientFloor ?: 0.004f) * 32768.0
                        loudFrames = if (SkydiveVoiceRecoveryPolicy.shouldBargeIn(peak, level, ambient, lastHeadset, lastAec)) loudFrames + 1 else 0
                        if (loudFrames >= SkydiveVoiceRecoveryPolicy.bargeInRequiredFrames(lastHeadset, lastAec)) {
                            mainHandler.post {
                                if (token == runToken.get() && _state.value.phase == VoicePhase.SPEAKING && !_micMuted.value) {
                                    bargeIn(roll)
                                }
                            }
                            return@launch
                        }
                    }
                    activeAudioRecord.compareAndSet(rec, null)
                    runCatching { aec?.release() }; aec = null
                    runCatching { rec.stop() }; runCatching { rec.release() }; record = null
                    roll.clear()
                    loudFrames = 0
                    delay(recovery.nextBackoffMs() ?: break)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Exception) {
                Log.w(TAG, "Hands-free interruption unavailable: " + error.javaClass.simpleName)
            } finally {
                activeAudioRecord.compareAndSet(record, null)
                runCatching { aec?.release() }
                runCatching { record?.stop() }
                runCatching { record?.release() }
            }
        }
    }

    private fun bargeIn(preRoll: LiveVoicePreRoll? = null) {
        when (currentTier) {
            SolVoiceTier.REALTIME_S2S -> {
                dropAiAudio = true
                // Instant hardware flush: drain bounded queue + pause/flush/play AudioTrack + server truncate.
                activeBargeInFlush.get()?.invoke()
                publishAiAmplitude(0f, force = true)
                _state.update { it.copy(phase = VoicePhase.LISTENING, aiAmplitude = 0f, statusPrompt = "正在聆听…") }
            }
            else -> {
                runToken.incrementAndGet()
                tts.stop()
                ttsPulseJob?.cancel()
                publishAiAmplitude(0f, force = true)
                rearmListening(immediate = true, preRoll = preRoll)
            }
        }
    }

    private val semanticGeneration=java.util.concurrent.atomic.AtomicLong()
    private fun resolveUtterance(text:String,token:Int,route:UtteranceRoute,deliver:(UtteranceRoute)->Unit) {
        val generation=semanticGeneration.incrementAndGet()
        val live=currentTask()
        val local=when(route) {
            UtteranceRoute.CHAT -> UnifiedInput.Route.CHAT
            UtteranceRoute.STEER_TASK -> UnifiedInput.Route.STEER
            else -> return deliver(route)
        }
        val input=app.session.semanticContext(text,live?.active==true)
        if(!SemanticIntent.needsModel(input,local) || !app.hasVoiceTextModelApi())return deliver(route)
        val account=app.auth.account.value?.uid
        val thread=app.conversations.activeThread().id
        scope.launch {
            val result=app.session.resolveIntent(input,local, voiceMode = true)
            mainHandler.post {
                if(generation!=semanticGeneration.get() || token!=runToken.get() ||
                    account!=app.auth.account.value?.uid || thread!=app.conversations.activeThread().id ||
                    live?.id!=currentTask()?.id || input.running!=(currentTask()?.active==true))return@post
                deliver(when(result) {
                    UnifiedInput.Route.TASK -> UtteranceRoute.DEVICE_TASK
                    UnifiedInput.Route.STEER -> UtteranceRoute.STEER_TASK
                    UnifiedInput.Route.ADD -> UtteranceRoute.ADD_TASK
                    UnifiedInput.Route.CHAT -> UtteranceRoute.CHAT
                })
            }
        }
    }

    private fun routeRealtimeUtterance(utterance: String) {
        val clean = utterance.trim()
        val taskRunning = currentTask()?.active == true
        val route = classifyUtterance(clean, taskRunning, onTaskScreen = hasActiveAppTaskContext(), installed=app.session.deviceLabels())
        resolveUtterance(clean,runToken.get(),route) { resolved -> deliverRealtimeUtterance(clean,resolved) }
    }
    private fun deliverRealtimeUtterance(clean:String,route:UtteranceRoute) {
        val taskRunning=currentTask()?.active==true
        when (route) {
            UtteranceRoute.PROGRESS -> reportProgress()
            UtteranceRoute.ADD_TASK -> addVoiceRequest(clean)
            UtteranceRoute.STOP_TASK -> {
                app.session.stopCurrent()
                pendingSpokenTurnId = null
                _state.update { it.copy(phase = VoicePhase.LISTENING, statusPrompt = "已停止执行 · 随时说出新指令") }
            }
            UtteranceRoute.STEER_TASK -> {
                app.session.steerCurrent(clean, laneAlias = SolMeshClient.DEFAULT_MODEL)
                pendingSpokenTurnId = app.session.liveTurn.value?.id ?: pendingSpokenTurnId
                _state.update { it.copy(phase = VoicePhase.EXECUTING, statusPrompt = "已实时引导：${clean.take(18)}") }
            }
            UtteranceRoute.DEVICE_TASK -> {
                _state.update { it.copy(phase = VoicePhase.EXECUTING, statusPrompt = "正在执行：${clean.take(20)}") }
                app.session.submitIntent(
                    text = clean,
                    laneAlias = SolMeshClient.DEFAULT_MODEL,
                    cancelRunning = false,
                    speakReply = false, // Concise verified result is spoken once through the live duplex channel.
                    onTurnAssigned = { turnId -> pendingSpokenTurnId = turnId },
                )
            }
            UtteranceRoute.CHAT, UtteranceRoute.IGNORE -> Unit
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Tier 2 — SOTA Cloud BYOK ASR (16 kHz AudioRecord -> Acoustic DSP VAD/NoiseGate -> WAV -> Cloud ASR)
    // ---------------------------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun startCloudAsrTurn(target: CloudAsrTarget, continuous: Boolean, preRoll: LiveVoicePreRoll? = null) {
        val token = runToken.incrementAndGet()
        currentTier = SolVoiceTier.CLOUD_ASR
        commitRequested = false
        heardSpeechInTurn = false
        _state.update {
            it.copy(
                phase = VoicePhase.LISTENING,
                active = true,
                continuousDuplex = continuous,
                micAmplitude = 0f,
                aiAmplitude = 0f,
                partialUserText = "",
                statusPrompt = if (continuous) "连续对话中 · 说完自动回复，轻点取消" else "正在聆听 · 说完自动发送",
                engineTag = "云端 SOTA 语音 · ${target.label}",
                errorMessage = null,
                needsApiKeyConfig = false,
                canCommitRecording = true,
                hasCapturedAudio = false,
                recordingSeconds = 0,
                tier = 2,
                systemVoiceSheetRequest = 0L,
            )
        }

        val prevVoiceJob = cancelAndTrackVoiceJob()
        voiceJob = scope.launch(Dispatchers.IO) {
            var recorder: AudioRecord? = null
            var ns: NoiseSuppressor? = null
            var agc: AutomaticGainControl? = null
            var focusAcquired = false
            var micError: Throwable? = null
            var captured: ByteArray? = null
            var manual = false
            try {
                awaitPreviousVoiceJobRelease(prevVoiceJob)
                if (!isActive || token != runToken.get()) return@launch
                audioRouter.acquireFocus(mayDuck = true)
                focusAcquired = true
                // Never force Bluetooth SCO input on Tier 2 (non-SCO mode) — avoids 100% silent zeros on earbuds!
                val opened = openRecorder(
                    VolcRealtimeProtocol.INPUT_RATE,
                    FRAME_BYTES * 8,
                    listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_COMMUNICATION),
                    allowBluetoothScoInput = false,
                )
                recorder = opened.record
                var captureSampleRate = opened.sampleRate
                activeAudioRecord.set(recorder)
                val recSessionId = recorder.audioSessionId
                if (NoiseSuppressor.isAvailable()) ns = runCatching { NoiseSuppressor.create(recSessionId)?.apply { enabled = true } }.getOrNull()
                if (AutomaticGainControl.isAvailable()) agc = runCatching { AutomaticGainControl.create(recSessionId)?.apply { enabled = true } }.getOrNull()

                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw MicUnavailableException("麦克风被占用")

                // Pure zero-dependency Acoustic DSP VAD + spectral noise gate (20 ms frames @ 16 kHz)
                val acousticVad = SolAcousticVad(
                    sampleRate = VolcRealtimeProtocol.INPUT_RATE,
                    frameMs = FRAME_MS,
                    silenceHangoverMs = SILENCE_COMMIT_MS,
                    initialNoiseFloor = ambientFloor,
                )
                val pcm = ByteArrayOutputStream(VolcRealtimeProtocol.INPUT_RATE * 2 * 8)
                val frame = ByteArray(FRAME_BYTES)
                val frameShorts = ShortArray(FRAME_BYTES / 2)
                val readRecovery = AudioReadRecovery()
                var smoothed = 0f
                var zeroFrames = 0
                var recoveredZeroMic = false
                var lastSecs = -1
                var announcedSpeech = false
                var announcedAudioReady = false
                var sawSpeech = false
                var speechStartFrame = 0
                var committedByVad = false
                var hwNsEnabled = ns != null

                while (isActive && token == runToken.get()) {
                    val activeRec = recorder ?: break
                    if (_micMuted.value) preRoll?.clear()
                    val samplesRead = if (preRoll?.read(frameShorts) == true) FRAME_SAMPLES else
                        readNormalized16kShorts(activeRec, captureSampleRate, frameShorts, { isActive }, readRecovery)
                    if (samplesRead < 0) {
                        val reopened = recoverAudioRecord(
                            previous = activeRec,
                            requestedRate = VolcRealtimeProtocol.INPUT_RATE,
                            minBytes = FRAME_BYTES * 8,
                            sources = listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_COMMUNICATION),
                            allowBluetoothScoInput = false,
                            recovery = readRecovery,
                        )
                        if (!isActive) break
                        if (reopened == null) throw MicUnavailableException("麦克风音频流持续中断 ($samplesRead)")
                        recorder = reopened.record
                        captureSampleRate = reopened.sampleRate
                        runCatching { ns?.release() }; ns = null
                        runCatching { agc?.release() }; agc = null
                        val sid = reopened.record.audioSessionId
                        ns = runCatching { NoiseSuppressor.create(sid)?.apply { enabled = true } }.getOrNull()
                        agc = runCatching { AutomaticGainControl.create(sid)?.apply { enabled = true } }.getOrNull()
                        hwNsEnabled = ns != null
                        continue
                    }
                    if (!isActive) break
                    if (_micMuted.value) {
                        publishMicAmplitude(0f)
                        continue
                    }

                    shortsToLittleEndianBytes(frameShorts, samplesRead, frame)
                    val activeShorts = if (hwNsEnabled) frameShorts else acousticVad.denoisePcm16(frameShorts, samplesRead)
                    val sampleCount = minOf(samplesRead, activeShorts.size)
                    if (activeShorts === frameShorts) {
                        pcm.write(frame, 0, sampleCount * 2)
                    } else {
                        for (i in 0 until sampleCount) {
                            val v = activeShorts[i].toInt()
                            pcm.write(v and 0xFF)
                            pcm.write((v ushr 8) and 0xFF)
                        }
                    }

                    val vadRes = acousticVad.processFrame(activeShorts, samplesRead)
                    if (!vadRes.isSpeech && vadRes.rawRms > 0f && token == runToken.get()) ambientFloor = vadRes.noiseFloor
                    if (vadRes.rawRms == 0f) zeroFrames++ else zeroFrames = 0
                    // OEM silent-zero auto-recovery: if VOICE_RECOGNITION or HW NS/AGC yields 2s of zeros,
                    // switch ONCE to raw AudioSource.MIC with no preferred device and no HW DSP!
                    if (!sawSpeech && zeroFrames >= 100 && !recoveredZeroMic) {
                        recoveredZeroMic = true
                        zeroFrames = 0
                        runCatching { ns?.release() }; ns = null
                        runCatching { agc?.release() }; agc = null
                        hwNsEnabled = false
                        activeAudioRecord.compareAndSet(recorder, null)
                        runCatching { recorder?.stop() }
                        runCatching { recorder?.release() }
                        val rawOpened = openRecorder(
                            VolcRealtimeProtocol.INPUT_RATE,
                            FRAME_BYTES * 8,
                            listOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.DEFAULT),
                            allowBluetoothScoInput = false,
                            pinPreferredDevice = false,
                        )
                        recorder = rawOpened.record
                        captureSampleRate = rawOpened.sampleRate
                        activeAudioRecord.set(recorder)
                        recorder.startRecording()
                        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw MicUnavailableException("麦克风被占用")
                        continue
                    }
                    smoothed = smoothed * 0.55f + vadRes.normalizedRms * 0.45f
                    publishMicAmplitude(smoothed)

                    val secs = acousticVad.elapsedMs / 1000
                    if (vadRes.event == SolAcousticVad.VadEvent.SPEECH_START && !sawSpeech) {
                        sawSpeech = true
                        speechStartFrame = acousticVad.speechStartFrame.coerceAtLeast(0)
                    } else if (vadRes.isSpeech && !sawSpeech) {
                        sawSpeech = true
                        speechStartFrame = acousticVad.speechStartFrame.coerceAtLeast(0)
                    }
                    if (sawSpeech) heardSpeechInTurn = true
                    val audioReady = sawSpeech || (secs >= 1 && pcm.size() >= FRAME_BYTES * MIN_SPEECH_FRAMES)
                    if (secs != lastSecs || (sawSpeech && !announcedSpeech) || (audioReady && !announcedAudioReady)) {
                        val prompt = if (sawSpeech) "正在聆听 · 停顿后自动发送，轻点立即发送" else null
                        announcedSpeech = announcedSpeech || sawSpeech
                        announcedAudioReady = announcedAudioReady || audioReady
                        lastSecs = secs
                        _state.update {
                            it.copy(
                                recordingSeconds = secs,
                                hasCapturedAudio = it.hasCapturedAudio || audioReady,
                                statusPrompt = prompt ?: it.statusPrompt,
                            )
                        }
                    }
                    if (commitRequested) {
                        manual = true
                        break
                    }
                    if (vadRes.endpointCommitted && sawSpeech) {
                        committedByVad = true
                        break
                    }
                    if (acousticVad.elapsedMs >= MAX_RECORD_MS) break
                    if (!sawSpeech && acousticVad.elapsedMs >= NO_SPEECH_TIMEOUT_MS) break
                    if (!sawSpeech && zeroFrames >= 150) throw MicUnavailableException("麦克风没有声音")
                }
                runCatching { ns?.release() }
                ns = null
                runCatching { agc?.release() }
                agc = null
                activeAudioRecord.compareAndSet(recorder, null)
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                recorder = null
                if (focusAcquired) {
                    focusAcquired = false
                    runCatching { audioRouter.release() }
                }
                if (!isActive || token != runToken.get()) return@launch

                val all = pcm.toByteArray()
                if (sawSpeech || manual) {
                    val start = if (sawSpeech) (speechStartFrame - PRE_ROLL_FRAMES).coerceAtLeast(0) * FRAME_BYTES else 0
                    val trailingDrop = if (committedByVad) ((acousticVad.trailingSilenceMs - 260) / FRAME_MS).coerceAtLeast(0) * FRAME_BYTES else 0
                    val end = (all.size - trailingDrop).coerceAtLeast(start)
                    captured = all.copyOfRange(start.coerceAtMost(all.size), end)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                micError = t
            } finally {
                activeAudioRecord.compareAndSet(recorder, null)
                runCatching { ns?.release() }
                runCatching { agc?.release() }
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
                if (focusAcquired) {
                    focusAcquired = false
                    runCatching { audioRouter.release() }
                }
                if (token == runToken.get()) {
                    publishMicAmplitude(0f, force = true)
                    _state.update { it.copy(micAmplitude = 0f, canCommitRecording = false, hasCapturedAudio = false) }
                }
            }
            if (token != runToken.get()) return@launch

            if (micError != null) {
                runCatching { audioRouter.release() }
                Log.w(TAG, "Cloud ASR mic failed: ${micError.message}")
                fallbackFrom(SolVoiceTier.CLOUD_ASR, continuous, SolVoiceTiers.Failure.MIC_UNAVAILABLE, micError.message.orEmpty())
                return@launch
            }
            val audio = captured
            if (audio == null || audio.size < FRAME_BYTES * MIN_SPEECH_FRAMES) {
                onNoSpeech(continuous, token)
                return@launch
            }

            _state.update {
                it.copy(phase = VoicePhase.CONNECTING, statusPrompt = "正在精准转写…", recordingSeconds = 0, canCommitRecording = false, hasCapturedAudio = false)
            }
            val wav = encodePcm16ToWav(audio, VolcRealtimeProtocol.INPUT_RATE)
            val cloudResult = try {
                transcribeVoiceTurn(wav, target)
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Exception) {
                SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED, error.javaClass.simpleName)
            }
            if (token != runToken.get()) return@launch
            if (target.managed != null && (!target.managed.isCurrent(app) ||
                    cloudResult is SolAsrResult.Failure && cloudResult.kind != SolAsrResult.Kind.EMPTY)) {
                showVoiceError("语音识别已暂停", "请核对当前账号和语音模型。本次没有自动重发。", false)
                return@launch
            }
            val result = if (target.managed == null && cloudResult is SolAsrResult.Failure && SolSenseVoiceModelManager.isReady(app)) {
                val decoded = runCatching { localNeuralAsr.transcribePcm16(voicePcm16(audio), allowCloudFallback = false) }.getOrNull()
                if (decoded.isNullOrBlank()) cloudResult else SolAsrResult.Text(decoded, "offline")
            } else cloudResult
            if (token != runToken.get()) return@launch
            when (result) {
                is SolAsrResult.Text -> {
                    val boosted = runCatching {
                        SolAsrHotwordCorrector.correct(text = result.text, context = app)
                    }.getOrDefault(result.text)
                    val spoken = normalizeVoiceUtterance(boosted)
                    val msSinceTts = (SystemClock.elapsedRealtime() - lastTtsEndedAtMs).coerceAtLeast(0L)
                    if (spoken.isEmpty() || (!lastHeadset && isLikelyTtsEcho(spoken, lastSpokenAiText, msSinceTts))) {
                        onNoSpeech(continuous, token)
                    } else {
                        handleRecognizedUtterance(spoken, token)
                    }
                }
                is SolAsrResult.Failure -> when (result.kind) {
                    SolAsrResult.Kind.EMPTY -> onNoSpeech(continuous, token)
                    SolAsrResult.Kind.UNSUPPORTED -> {
                        unsupportedCloudTargets += target.fingerprint
                        cloudTarget = null
                        fallbackFrom(SolVoiceTier.CLOUD_ASR, continuous, SolVoiceTiers.Failure.NO_RECOGNIZER, result.detail)
                    }
                    SolAsrResult.Kind.AUTH ->
                        fallbackFrom(SolVoiceTier.CLOUD_ASR, continuous, SolVoiceTiers.Failure.ASR_AUTH, result.detail)
                    SolAsrResult.Kind.RATE_LIMITED ->
                        fallbackFrom(SolVoiceTier.CLOUD_ASR, continuous, SolVoiceTiers.Failure.ASR_RATE_LIMITED, result.detail)
                    SolAsrResult.Kind.NETWORK ->
                        fallbackFrom(SolVoiceTier.CLOUD_ASR, continuous, SolVoiceTiers.Failure.NETWORK, result.detail)
                }
            }
        }
    }

    private suspend fun transcribeVoiceTurn(wav: ByteArray, target: CloudAsrTarget): SolAsrResult {
        target.managed?.let { selection ->
            val text = selection.transcribeAudio(app, wav)
            return if (text.isBlank()) SolAsrResult.Failure(SolAsrResult.Kind.EMPTY)
            else SolAsrResult.Text(text, target.label)
        }
        return if (target.provider != SolAsrProvider.SYSTEM_NATIVE && target.preferredModel.isNotBlank()) {
            cloudAsrEngine.transcribeWithProvider(wav, target.toVoiceAsrConfig())
        } else {
            // Allowlisted BYOK LLM audio host or custom relay -> try provider engine, falling back to legacy multi-path client
            val primary = if (target.provider != SolAsrProvider.SYSTEM_NATIVE) {
                cloudAsrEngine.transcribeWithProvider(wav, target.toVoiceAsrConfig())
            } else {
                SolAsrResult.Failure(SolAsrResult.Kind.UNSUPPORTED)
            }
            if (primary is SolAsrResult.Text ||
                (primary is SolAsrResult.Failure && primary.kind != SolAsrResult.Kind.UNSUPPORTED)
            ) {
                primary
            } else {
                asrClient.transcribe(
                    wav = wav,
                    baseUrl = target.baseUrl,
                    apiKey = target.apiKey,
                    chatModel = target.chatModel,
                    preferredModel = target.preferredModel,
                )
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Tier 3 — Supercharged On-Device SenseVoice-Small Pro (Rust 2024 Fbank + Live Partials + Hotwords + Emotion)
    // ---------------------------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun startLocalNeuralAsr(continuous: Boolean, preRoll: LiveVoicePreRoll? = null) {
        if (!SolSenseVoiceModelManager.isReady(app)) {
            val target = cloudTarget ?: resolveCloudAsrTarget()
            if (target != null) {
                startCloudAsrTurn(target, continuous)
            } else {
                startSystemRecognizer(continuous)
            }
            return
        }

        val token = runToken.incrementAndGet()
        currentTier = SolVoiceTier.LOCAL_NEURAL_ASR
        commitRequested = false
        heardSpeechInTurn = false
        _state.update {
            it.copy(
                phase = VoicePhase.LISTENING,
                active = true,
                continuousDuplex = continuous,
                micAmplitude = 0f,
                aiAmplitude = 0f,
                partialUserText = "",
                statusPrompt = if (continuous) "端侧实时聆听中 · 说完自动回复，轻点取消" else "正在聆听 · 说完自动发送",
                engineTag = "端侧离线语音识别",
                errorMessage = null,
                needsApiKeyConfig = false,
                canCommitRecording = true,
                hasCapturedAudio = false,
                recordingSeconds = 0,
                tier = SolVoiceTier.LOCAL_NEURAL_ASR.level,
                systemVoiceSheetRequest = 0L,
            )
        }

        val prevVoiceJob = cancelAndTrackVoiceJob()
        voiceJob = scope.launch(Dispatchers.IO) {
            var recorder: AudioRecord? = null
            var ns: NoiseSuppressor? = null
            var agc: AutomaticGainControl? = null
            var focusAcquired = false
            var micError: Throwable? = null
            var capturedShorts: ShortArray? = null
            var manual = false
            val latestPartialText = AtomicReference("")

            val warmJob = launch(Dispatchers.Default) {
                runCatching { localNeuralAsr.warmUp() }
            }
            val streamSession = runCatching { localNeuralAsr.openSession(autoTranscribeOnEndpoint = false) }.getOrNull()
            val partialChannel = Channel<ShortArray>(capacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
            val partialJob = if (streamSession != null) {
                launch(Dispatchers.Default) {
                    for (chunk in partialChannel) {
                        if (!isActive || token != runToken.get()) break
                        val step = runCatching { streamSession.feedPcm16(chunk) }.getOrNull() ?: continue
                        val candidate = step.text.trim()
                        if (candidate.isNotEmpty() && candidate != latestPartialText.get() && token == runToken.get()) {
                            latestPartialText.set(candidate)
                            _state.update { cur ->
                                if (cur.active && cur.phase == VoicePhase.LISTENING && cur.tier == SolVoiceTier.LOCAL_NEURAL_ASR.level) {
                                    cur.copy(
                                        partialUserText = candidate,
                                        hasCapturedAudio = true,
                                        statusPrompt = "正在识别：${candidate.take(24)}",
                                    )
                                } else {
                                    cur
                                }
                            }
                        }
                    }
                }
            } else {
                null
            }

            try {
                awaitPreviousVoiceJobRelease(prevVoiceJob)
                if (!isActive || token != runToken.get()) return@launch
                audioRouter.acquireFocus(mayDuck = true)
                focusAcquired = true
                // Never force Bluetooth SCO input on Tier 3 (non-SCO mode) — avoids 100% silent zeros on earbuds!
                val opened = openRecorder(
                    VolcRealtimeProtocol.INPUT_RATE,
                    FRAME_BYTES * 16,
                    listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_COMMUNICATION),
                    allowBluetoothScoInput = false,
                )
                recorder = opened.record
                var captureSampleRate = opened.sampleRate
                activeAudioRecord.set(recorder)
                val recSessionId = recorder.audioSessionId
                if (NoiseSuppressor.isAvailable()) ns = runCatching { NoiseSuppressor.create(recSessionId)?.apply { enabled = true } }.getOrNull()
                if (AutomaticGainControl.isAvailable()) agc = runCatching { AutomaticGainControl.create(recSessionId)?.apply { enabled = true } }.getOrNull()

                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw MicUnavailableException("麦克风被占用")

                // Pure zero-dependency Acoustic DSP VAD + spectral noise gate (20 ms frames @ 16 kHz)
                val acousticVad = SolAcousticVad(
                    sampleRate = VolcRealtimeProtocol.INPUT_RATE,
                    frameMs = FRAME_MS,
                    silenceHangoverMs = SILENCE_COMMIT_MS,
                    initialNoiseFloor = ambientFloor,
                )
                var pcmBuf = ShortArray(VolcRealtimeProtocol.INPUT_RATE * 6)
                var pcmCount = 0
                val frameShorts = ShortArray(FRAME_SAMPLES)
                val readRecovery = AudioReadRecovery()
                var smoothed = 0f
                var zeroFrames = 0
                var recoveredZeroMic = false
                var lastSecs = -1
                var announcedSpeech = false
                var announcedAudioReady = false
                var sawSpeech = false
                var speechStartFrame = 0
                var committedByVad = false
                var hwNsEnabled = ns != null

                while (isActive && token == runToken.get()) {
                    val activeRec = recorder ?: break
                    if (_micMuted.value) preRoll?.clear()
                    val samplesRead = if (preRoll?.read(frameShorts) == true) FRAME_SAMPLES else
                        readNormalized16kShorts(activeRec, captureSampleRate, frameShorts, { isActive }, readRecovery)
                    if (samplesRead < 0) {
                        val reopened = recoverAudioRecord(
                            previous = activeRec,
                            requestedRate = VolcRealtimeProtocol.INPUT_RATE,
                            minBytes = FRAME_BYTES * 16,
                            sources = listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_COMMUNICATION),
                            allowBluetoothScoInput = false,
                            recovery = readRecovery,
                        )
                        if (!isActive) break
                        if (reopened == null) throw MicUnavailableException("麦克风音频流持续中断 ($samplesRead)")
                        recorder = reopened.record
                        captureSampleRate = reopened.sampleRate
                        runCatching { ns?.release() }; ns = null
                        runCatching { agc?.release() }; agc = null
                        val sid = reopened.record.audioSessionId
                        ns = runCatching { NoiseSuppressor.create(sid)?.apply { enabled = true } }.getOrNull()
                        agc = runCatching { AutomaticGainControl.create(sid)?.apply { enabled = true } }.getOrNull()
                        hwNsEnabled = ns != null
                        continue
                    }
                    if (!isActive) break
                    if (_micMuted.value) {
                        publishMicAmplitude(0f)
                        continue
                    }

                    val activeShorts = if (hwNsEnabled) frameShorts else acousticVad.denoisePcm16(frameShorts, samplesRead)
                    val remainingCap = MAX_RECORD_SAMPLES - pcmCount
                    if (remainingCap > 0) {
                        val take = minOf(samplesRead, remainingCap)
                        val needed = pcmCount + take
                        if (needed > pcmBuf.size) {
                            val nextCap = maxOf(pcmBuf.size * 2, needed).coerceAtMost(MAX_RECORD_SAMPLES)
                            pcmBuf = pcmBuf.copyOf(nextCap)
                        }
                        System.arraycopy(activeShorts, 0, pcmBuf, pcmCount, take)
                        pcmCount += take
                    }
                    if (streamSession != null && samplesRead > 0) {
                        partialChannel.trySend(activeShorts.copyOf(samplesRead))
                    }

                    val vadRes = acousticVad.processFrame(activeShorts, samplesRead)
                    if (!vadRes.isSpeech && vadRes.rawRms > 0f && token == runToken.get()) ambientFloor = vadRes.noiseFloor
                    if (vadRes.rawRms == 0f) zeroFrames++ else zeroFrames = 0
                    // OEM silent-zero auto-recovery: if VOICE_RECOGNITION or HW NS/AGC yields 2s of zeros,
                    // switch ONCE to raw AudioSource.MIC with no preferred device and no HW DSP!
                    if (!sawSpeech && zeroFrames >= 100 && !recoveredZeroMic) {
                        recoveredZeroMic = true
                        zeroFrames = 0
                        runCatching { ns?.release() }; ns = null
                        runCatching { agc?.release() }; agc = null
                        hwNsEnabled = false
                        activeAudioRecord.compareAndSet(recorder, null)
                        runCatching { recorder?.stop() }
                        runCatching { recorder?.release() }
                        val rawOpened = openRecorder(
                            VolcRealtimeProtocol.INPUT_RATE,
                            FRAME_BYTES * 16,
                            listOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.DEFAULT),
                            allowBluetoothScoInput = false,
                            pinPreferredDevice = false,
                        )
                        recorder = rawOpened.record
                        captureSampleRate = rawOpened.sampleRate
                        activeAudioRecord.set(recorder)
                        recorder.startRecording()
                        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw MicUnavailableException("麦克风被占用")
                        continue
                    }
                    smoothed = smoothed * 0.55f + vadRes.normalizedRms * 0.45f
                    publishMicAmplitude(smoothed)

                    val secs = acousticVad.elapsedMs / 1000
                    if ((vadRes.event == SolAcousticVad.VadEvent.SPEECH_START || vadRes.isSpeech) && !sawSpeech) {
                        sawSpeech = true
                        speechStartFrame = acousticVad.speechStartFrame.coerceAtLeast(0)
                    }
                    if (sawSpeech) heardSpeechInTurn = true
                    val audioReady = sawSpeech || (secs >= 1 && pcmCount >= FRAME_SAMPLES * MIN_SPEECH_FRAMES)
                    if (secs != lastSecs || (sawSpeech && !announcedSpeech) || (audioReady && !announcedAudioReady)) {
                        val hasPartial = latestPartialText.get().isNotEmpty()
                        val prompt = if (sawSpeech && !hasPartial) "端侧实时聆听 · 停顿自动发送，轻点立即发送" else null
                        announcedSpeech = announcedSpeech || sawSpeech
                        announcedAudioReady = announcedAudioReady || audioReady
                        lastSecs = secs
                        _state.update {
                            it.copy(
                                recordingSeconds = secs,
                                hasCapturedAudio = it.hasCapturedAudio || audioReady,
                                statusPrompt = prompt ?: it.statusPrompt,
                            )
                        }
                    }
                    if (commitRequested) {
                        manual = true
                        break
                    }
                    if (vadRes.endpointCommitted && sawSpeech) {
                        committedByVad = true
                        break
                    }
                    if (acousticVad.elapsedMs >= MAX_RECORD_MS) break
                    if (!sawSpeech && acousticVad.elapsedMs >= NO_SPEECH_TIMEOUT_MS) break
                    if (!sawSpeech && zeroFrames >= 150) throw MicUnavailableException("麦克风没有声音")
                }

                runCatching { ns?.release() }
                ns = null
                runCatching { agc?.release() }
                agc = null
                activeAudioRecord.compareAndSet(recorder, null)
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                recorder = null
                if (focusAcquired) {
                    focusAcquired = false
                    runCatching { audioRouter.release() }
                }
                if (!isActive || token != runToken.get()) return@launch

                if ((sawSpeech || manual) && pcmCount > 0) {
                    val startSample = if (sawSpeech) (speechStartFrame - PRE_ROLL_FRAMES).coerceAtLeast(0) * FRAME_SAMPLES else 0
                    val trailingDrop = if (committedByVad) ((acousticVad.trailingSilenceMs - 260) / FRAME_MS).coerceAtLeast(0) * FRAME_SAMPLES else 0
                    val endSample = (pcmCount - trailingDrop).coerceAtLeast(startSample)
                    capturedShorts = pcmBuf.copyOfRange(startSample.coerceAtMost(pcmCount), endSample.coerceAtMost(pcmCount))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                micError = t
            } finally {
                partialChannel.close()
                partialJob?.cancel()
                runCatching { streamSession?.close() }
                activeAudioRecord.compareAndSet(recorder, null)
                runCatching { ns?.release() }
                runCatching { agc?.release() }
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
                if (focusAcquired) {
                    focusAcquired = false
                    runCatching { audioRouter.release() }
                }
                if (token == runToken.get()) {
                    publishMicAmplitude(0f, force = true)
                    _state.update { it.copy(micAmplitude = 0f, canCommitRecording = false, hasCapturedAudio = false) }
                }
            }
            if (token != runToken.get()) return@launch

            if (micError != null) {
                runCatching { audioRouter.release() }
                Log.w(TAG, "On-device offline ASR mic failed: ${micError.message}")
                fallbackFrom(SolVoiceTier.LOCAL_NEURAL_ASR, continuous, SolVoiceTiers.Failure.MIC_UNAVAILABLE, micError.message.orEmpty())
                return@launch
            }
            val audioShorts = capturedShorts
            if (audioShorts == null || audioShorts.size < FRAME_SAMPLES * MIN_SPEECH_FRAMES) {
                onNoSpeech(continuous, token)
                return@launch
            }

            _state.update {
                it.copy(phase = VoicePhase.CONNECTING, statusPrompt = "端侧离线语音识别精准转写…", recordingSeconds = 0, canCommitRecording = false, hasCapturedAudio = false)
            }
            warmJob.join()
            if (token != runToken.get()) return@launch

            // Full-context ITN pass via Supercharged SenseVoice-Small Pro (never leak to cloud in LOCAL_ONLY mode!)
            val allowCloud = app.realtimeVoicePrefs.state.value.engineMode != SolVoiceEngineMode.LOCAL_ONLY
            val decoded = runCatching { localNeuralAsr.transcribePcm16(audioShorts, allowCloudFallback = allowCloud) }.getOrDefault("")
            if (token != runToken.get()) return@launch

            val partialFallback = latestPartialText.get()
            if (decoded.isBlank() && partialFallback.isBlank() && !localNeuralAsr.isOnDeviceProLoaded) {
                Log.w(TAG, "On-device SenseVoice Pro session unavailable -> cascading to fallback tier")
                fallbackFrom(SolVoiceTier.LOCAL_NEURAL_ASR, continuous, SolVoiceTiers.Failure.RECOGNIZER_ERROR, "端侧模型加载失败")
                return@launch
            }

            val spoken = normalizeVoiceUtterance(decoded.ifBlank { partialFallback })
            val msSinceTts = (SystemClock.elapsedRealtime() - lastTtsEndedAtMs).coerceAtLeast(0L)
            if (spoken.isEmpty() || (!lastHeadset && isLikelyTtsEcho(spoken, lastSpokenAiText, msSinceTts))) {
                onNoSpeech(continuous, token)
            } else {
                handleRecognizedUtterance(spoken, token)
            }
        }
    }

    /** Commits the current in-progress voice recording immediately (for Live Voice UI's "立即执行" button). */
    fun commitCurrentRecording() {
        val cur = _state.value
        if (!cur.active || !cur.canCommitRecording) return
        commitRecording()
    }

    private fun commitRecording() {
        when (currentTier) {
            SolVoiceTier.CLOUD_ASR, SolVoiceTier.LOCAL_NEURAL_ASR -> {
                commitRequested = true
                _state.update { it.copy(canCommitRecording = false, hasCapturedAudio = false, statusPrompt = "正在发送…") }
            }
            SolVoiceTier.SYSTEM_RECOGNIZER -> {
                tier3TimerJob?.cancel()
                tier3TimerJob = null
                _state.update { it.copy(canCommitRecording = false, hasCapturedAudio = false, statusPrompt = "正在精准转写…") }
                mainHandler.post { runCatching { fallbackRecognizer?.stopListening() } }
            }
            else -> stop()
        }
    }

    private fun onNoSpeech(continuous: Boolean, token: Int) {
        if (token != runToken.get()) return
        silentTurns++
        if (continuous && silentTurns <= MAX_SILENT_REARMS) {
            _state.update { it.copy(statusPrompt = "没听清，请再说一次") }
            rearmListening(immediate = false)
        } else {
            mainHandler.post { if (token == runToken.get()) enterIdle("没有听到声音 · 轻点光球再说一次") }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Shared post-transcription routing (Tiers 2 & 3)
    // ---------------------------------------------------------------------------------------------

    private fun handleRecognizedUtterance(spoken: String, token: Int) {
        if (token != runToken.get()) return
        silentTurns = 0
        tier3TimerJob?.cancel()
        tier3TimerJob = null
        publishMicAmplitude(0f, force = true)
        _state.update {
            it.copy(
                phase = VoicePhase.EXECUTING,
                lastUserText = spoken,
                partialUserText = "",
                micAmplitude = 0f,
                canCommitRecording = false,
                hasCapturedAudio = false,
                recordingSeconds = 0,
                liveAiText = "",
                statusPrompt = "已识别：${spoken.take(20)}",
            )
        }
        mainHandler.post { dispatchUtterance(spoken, token) }
    }

    private fun dispatchUtterance(spoken: String, token: Int) {
        if (token != runToken.get()) return
        val liveTurn = currentTask()
        val taskRunning = liveTurn?.active == true
        val route = classifyUtterance(spoken, taskRunning, onTaskScreen = hasActiveAppTaskContext(), installed=app.session.deviceLabels())
        resolveUtterance(spoken,token,route) { resolved -> deliverUtterance(spoken,token,resolved) }
    }
    private fun deliverUtterance(spoken:String,token:Int,route:UtteranceRoute) {
        val liveTurn=currentTask()
        val taskRunning=liveTurn?.active==true

        // 0. Ultra-fast <30ms Built-In On-Device Instant Voice Brain + Starling Pet + Zero-Token Utils (0 cloud API calls!)
        if (!taskRunning && route != UtteranceRoute.PROGRESS && route != UtteranceRoute.IGNORE && !EXPLAIN_ONLY.containsMatchIn(spoken)) {
            val petReply = runCatching { app.starPet.tryHandleCommand(spoken) }.getOrNull()
            if (!petReply.isNullOrBlank()) {
                app.tokenSaver.recordExternalZeroTokenSave(720L)
                _state.update { it.copy(liveAiText = petReply, engineTag = "星光小星人 · 0 Token 瞬时响应") }
                speakThenContinue(petReply, token)
                return
            }
            val zeroTokUtility = runCatching {
                app.superHub.tryQuickCaptureNote(spoken) ?: app.tokenSaver.tryZeroTokenAnswer(spoken)
            }.getOrNull()
            if (!zeroTokUtility.isNullOrBlank()) {
                _state.update { it.copy(liveAiText = zeroTokUtility, engineTag = "零 Token 本地瞬算") }
                speakThenContinue(zeroTokUtility, token)
                return
            }
            val local = SolOnDeviceVoiceBrain.tryHandleInstantLocal(
                app = app,
                rawUtterance = spoken,
                allowDeviceControl = route == UtteranceRoute.DEVICE_TASK,
            )
            if (local.handled && local.replyText.isNotBlank()) {
                app.tokenSaver.recordExternalZeroTokenSave(840L)
                _state.update { it.copy(liveAiText = local.replyText, engineTag = "内置端侧实时语音 · 免配 API") }
                speakThenContinue(local.replyText, token)
                return
            }
        }

        when (route) {
            UtteranceRoute.PROGRESS -> reportProgress()
            UtteranceRoute.ADD_TASK -> addVoiceRequest(spoken)
            UtteranceRoute.STOP_TASK -> {
                app.session.stopCurrent()
                pendingSpokenTurnId = null
                speakThenContinue("好的，已停止。", token)
            }
            UtteranceRoute.STEER_TASK -> {
                app.session.steerCurrent(spoken, laneAlias = SolMeshClient.DEFAULT_MODEL)
                pendingSpokenTurnId = liveTurn?.id ?: pendingSpokenTurnId
                _state.update { it.copy(phase = VoicePhase.EXECUTING, statusPrompt = "已实时引导：${spoken.take(18)}") }
            }
            UtteranceRoute.DEVICE_TASK -> {
                val hasCloud = runCatching { app.hasConfiguredModelApi() }.getOrDefault(false)
                if (hasCloud || ai.sol.next.core.agent.FeedBrowse.parse(spoken)!=null || ai.sol.next.core.graph.SharedLookup.parse(spoken)!=null || ai.sol.next.core.graph.TravelWorkflow.matches(spoken) || ai.sol.next.personal.AssistantBriefing.kind(spoken)!=null || ai.sol.next.personal.AssistantPreferences.matches(spoken)) {
                    submitVoiceTask(spoken)
                } else {
                    val localReply = SolOnDeviceVoiceBrain.converseLocally(app, spoken, inTaskMode = true)
                    _state.update { it.copy(liveAiText = localReply, engineTag = "内置端侧实时语音 · 免配 API") }
                    speakThenContinue(localReply, token)
                }
            }
            UtteranceRoute.CHAT -> answerConversationally(spoken, token)
            UtteranceRoute.IGNORE -> onNoSpeech(_state.value.continuousDuplex, token)
        }
    }

    private fun submitVoiceTask(spoken: String) {
        _state.update {
            it.copy(
                phase = VoicePhase.EXECUTING,
                statusPrompt = "收到，正在安排执行步骤…",
            )
        }
        app.session.submitIntent(
            text = spoken,
            laneAlias = SolMeshClient.DEFAULT_MODEL,
            cancelRunning = app.session.replacesCurrentWithFeed(spoken),
            // Verified outcome is spoken by this engine (SolVoiceTts) so it is always audible and the mic
            // re-opens only afterwards; avoids SolVoiceSpeaker's auto-speak gate and double speech.
            speakReply = false,
            onTurnAssigned = { turnId -> pendingSpokenTurnId = turnId },
        )
    }

    private fun localConversationReply(spoken: String): String {
        if (EXPLAIN_ONLY.containsMatchIn(spoken)) {
            return when (ai.sol.next.i18n.SolI18n.resolveForContext(app, app.settings.appLanguage.value).code) {
                "en" -> "I couldn't answer that offline. No device action was taken."
                "ru" -> "Не удалось ответить без подключения. Действий на устройстве не выполнялось."
                else -> "离线时暂时无法回答这个问题，未操作手机。"
            }
        }
        return SolOnDeviceVoiceBrain.converseLocally(app, spoken, inTaskMode = false)
    }

    private fun answerConversationally(spoken: String, token: Int) {
        // Built-in Compact On-Device Voice Mode: if NO cloud API key is configured,
        // respond IMMEDIATELY locally via SolOnDeviceVoiceBrain + Android built-in TextToSpeech!
        val hasCloudModel = runCatching { app.hasVoiceTextModelApi() }.getOrDefault(false)
        if (!hasCloudModel) {
            val localReply = localConversationReply(spoken)
            _state.update { it.copy(liveAiText = localReply, engineTag = "系统内置语音 · 免配 API") }
            speakThenContinue(localReply, token)
            return
        }

        _state.update { it.copy(phase = VoicePhase.EXECUTING, statusPrompt = "Sol 正在思考…") }
        // Stream sentence-by-sentence directly into Android built-in TextToSpeech (QUEUE_ADD) or optional Cloud TTS
        // as tokens arrive from the LLM -> < 200ms first-sentence latency!
        val useStreamingTts = true
        val clauseLock = Any()
        val clauseBuf = StringBuilder()
        val fullLive = StringBuilder()
        val preview = StreamRenderBuffer.VoicePreview(StreamRenderBuffer.displayHz(app))
        val streamGen = AtomicInteger(0)
        var streamHandle: SolVoiceTts.StreamHandle? = null
        var streamedAnyClause = false

        fun abortActiveStream() {
            streamGen.incrementAndGet()
            ttsPulseJob?.cancel()
            publishAiAmplitude(0f, force = true)
            val activeHandle = synchronized(clauseLock) { streamHandle.also { streamHandle = null } }
            if (activeHandle != null) {
                activeHandle.finish()
                tts.stop()
            }
        }

        fun ensureStreamStarted() {
            if (streamHandle != null) return
            publishMicAmplitude(0f, force = true)
            _state.update {
                it.copy(
                    phase = VoicePhase.SPEAKING,
                    statusPrompt = "Sol 正在回答 · 轻点光球可打断",
                    micAmplitude = 0f,
                )
            }
            ttsPulseJob?.cancel()
            ttsPulseJob = scope.launch {
                var t = 0f
                while (isActive && token == runToken.get() && _state.value.phase == VoicePhase.SPEAKING) {
                    t += 0.35f
                    val amp = 0.35f + 0.3f * ((sin(t) + 1f) * 0.5f) + 0.15f * ((sin(t * 2.3f) + 1f) * 0.5f)
                    publishAiAmplitude(amp)
                    delay(33L)
                }
                if (token == runToken.get()) publishAiAmplitude(0f, force = true)
            }
            listenForInterruption(token)
            val myStreamGen = streamGen.incrementAndGet()
            streamHandle = tts.startStreamingSession {
                if (streamGen.get() != myStreamGen) return@startStreamingSession
                lastTtsEndedAtMs = SystemClock.elapsedRealtime()
                ttsPulseJob?.cancel()
                publishAiAmplitude(0f, force = true)
                if (token == runToken.get()) afterTurnFinished(token, postTts = true)
            }
        }

        val started = runCatching {
            app.session.converse(
                text = spoken,
                speakReply = false,
                voiceMode = true,
                onToken = if (!useStreamingTts) null else onToken@{ chunk ->
                    if (token != runToken.get()) return@onToken
                    synchronized(clauseLock) {
                        fullLive.append(chunk)
                        clauseBuf.append(chunk)
                        publishVoicePreview(preview, fullLive)
                        while (true) {
                            val cutIdx = findStreamingClauseBoundary(clauseBuf, isFirstClause = !streamedAnyClause)
                            if (cutIdx < 0) break
                            val piece = clauseBuf.substring(0, cutIdx + 1).trim()
                            clauseBuf.delete(0, cutIdx + 1)
                            if (piece.isNotEmpty()) {
                                ensureStreamStarted()
                                if (streamHandle?.enqueue(piece) == true) streamedAnyClause = true
                            }
                        }
                    }
                },
                onFinished = onFinished@{ reply, error ->
                    if (token != runToken.get()) {
                        streamGen.incrementAndGet()
                        synchronized(clauseLock) { streamHandle }?.finish()
                        return@onFinished
                    }
                    when {
                        error == null -> {
                            lastSpokenAiText = sanitizeForSpeech(reply, 400)
                            synchronized(chatHistory) {
                                chatHistory.addLast(SolMeshClient.ChatMessage(role = "user", content = spoken))
                                chatHistory.addLast(SolMeshClient.ChatMessage(role = "assistant", content = reply.take(600)))
                                while (chatHistory.size > MAX_CHAT_HISTORY) chatHistory.removeFirst()
                            }
                            val (activeHandle, tail, hadStreamed) = synchronized(clauseLock) {
                                val t = remainingSpeech(fullLive, clauseBuf, reply)
                                publishVoicePreview(preview, reply.ifEmpty { fullLive.toString() }, final = true)
                                clauseBuf.clear()
                                Triple(streamHandle, t, streamedAnyClause)
                            }
                            if (useStreamingTts && activeHandle != null) {
                                val enqueuedTail = tail.isNotEmpty() && activeHandle.enqueue(tail)
                                if (!hadStreamed && !enqueuedTail) {
                                    abortActiveStream()
                                    speakThenContinue(reply, token)
                                } else {
                                    activeHandle.finish()
                                }
                            } else {
                                speakThenContinue(reply, token)
                            }
                        }
                        error == SolMeshClient.MISSING_API_KEY_MESSAGE -> {
                            abortActiveStream()
                            val localReply = localConversationReply(spoken)
                            _state.update { it.copy(liveAiText = localReply, engineTag = "内置端侧实时语音 · 免配 API") }
                            speakThenContinue(localReply, token)
                        }
                        else -> {
                            abortActiveStream()
                            val localReply = localConversationReply(spoken)
                            _state.update { it.copy(liveAiText = localReply, engineTag = "内置端侧实时语音 · 离线接管") }
                            speakThenContinue(localReply, token)
                        }
                    }
                },
            )
        }.isSuccess
        if (!started) {
            abortActiveStream()
            answerViaMeshDirect(spoken, token)
        }
    }

    private fun publishVoicePreview(preview: StreamRenderBuffer.VoicePreview, text: CharSequence, final: Boolean = false) {
        val visible = preview.snapshot(text, SystemClock.elapsedRealtimeNanos(), final) ?: return
        _state.update { it.copy(liveAiText = visible) }
    }

    private fun findStreamingClauseBoundary(buf: StringBuilder, isFirstClause: Boolean = false): Int =
        Companion.findStreamingClauseBoundary(buf, isFirstClause)

    /** Fallback when the session hub can't start a chat turn: direct streamed mesh completion straight into TTS. */
    private fun answerViaMeshDirect(spoken: String, token: Int) {
        chatJob?.cancel()
        chatJob = scope.launch(Dispatchers.IO) {
            val history = synchronized(chatHistory) { chatHistory.toList().takeLast(MAX_CHAT_HISTORY) }
            val activeLang = ai.sol.next.i18n.SolI18n.resolveForContext(app, app.settings.appLanguage.value)
            val systemPrompt = buildVoiceChatSystemPrompt(activeLang)
            val streamed = StringBuilder()
            val preview = StreamRenderBuffer.VoicePreview(StreamRenderBuffer.displayHz(app))
            val clauseLock = Any()
            val clauseBuf = StringBuilder()
            val useStreamingTts = true
            val streamGen = AtomicInteger(0)
            var streamHandle: SolVoiceTts.StreamHandle? = null
            var streamedAnyClause = false

            fun abortDirectStream() {
                streamGen.incrementAndGet()
                ttsPulseJob?.cancel()
                publishAiAmplitude(0f, force = true)
                val activeHandle = synchronized(clauseLock) { streamHandle.also { streamHandle = null } }
                if (activeHandle != null) {
                    activeHandle.finish()
                    tts.stop()
                }
            }

            fun ensureDirectStreamStarted() {
                if (streamHandle != null) return
                publishMicAmplitude(0f, force = true)
                _state.update {
                    it.copy(
                        phase = VoicePhase.SPEAKING,
                        statusPrompt = "Sol 正在回答 · 轻点光球可打断",
                        micAmplitude = 0f,
                    )
                }
                ttsPulseJob?.cancel()
                ttsPulseJob = scope.launch {
                    var t = 0f
                    while (isActive && token == runToken.get() && _state.value.phase == VoicePhase.SPEAKING) {
                        t += 0.35f
                        val amp = 0.35f + 0.3f * ((sin(t) + 1f) * 0.5f) + 0.15f * ((sin(t * 2.3f) + 1f) * 0.5f)
                        publishAiAmplitude(amp)
                        delay(33L)
                    }
                    if (token == runToken.get()) publishAiAmplitude(0f, force = true)
                }
                listenForInterruption(token)
                val myStreamGen = streamGen.incrementAndGet()
                streamHandle = tts.startStreamingSession {
                    if (streamGen.get() != myStreamGen) return@startStreamingSession
                    lastTtsEndedAtMs = SystemClock.elapsedRealtime()
                    ttsPulseJob?.cancel()
                    publishAiAmplitude(0f, force = true)
                    if (token == runToken.get()) afterTurnFinished(token, postTts = true)
                }
            }

            val reply = runCatching {
                // The mesh enforces a per-read idle deadline. A wall-clock cap cuts off healthy streams.
                withContext(SolMeshClient.VoiceRetryBudget) {
                    app.voiceTextMesh.quickChat(
                        systemPrompt = systemPrompt,
                        userText = spoken,
                        history = history,
                        onToken = { tok ->
                            if (token != runToken.get()) return@quickChat
                            synchronized(clauseLock) {
                                streamed.append(tok)
                                publishVoicePreview(preview, streamed)
                                if (useStreamingTts) {
                                    clauseBuf.append(tok)
                                    while (true) {
                                        val cut = findStreamingClauseBoundary(clauseBuf, isFirstClause = !streamedAnyClause)
                                        if (cut < 0) break
                                        val piece = clauseBuf.substring(0, cut + 1).trim()
                                        clauseBuf.delete(0, cut + 1)
                                        if (piece.isNotEmpty()) {
                                            ensureDirectStreamStarted()
                                            if (streamHandle?.enqueue(piece) == true) streamedAnyClause = true
                                        }
                                    }
                                }
                            }
                        },
                    )
                }
            }.getOrNull()?.trim().orEmpty().ifEmpty { streamed.toString().trim() }
            if (token != runToken.get()) {
                streamGen.incrementAndGet()
                ttsPulseJob?.cancel()
                synchronized(clauseLock) { streamHandle }?.finish()
                return@launch
            }
            if (reply.isEmpty()) {
                abortDirectStream()
                mainHandler.post { if (token == runToken.get()) speakThenContinue(localConversationReply(spoken), token) }
                return@launch
            }
            val (activeHandle, tail, hadStreamed) = synchronized(clauseLock) {
                val t = remainingSpeech(streamed, clauseBuf, reply)
                publishVoicePreview(preview, reply, final = true)
                clauseBuf.clear()
                Triple(streamHandle, t, streamedAnyClause)
            }
            if (useStreamingTts && activeHandle != null) {
                val enq = tail.isNotEmpty() && activeHandle.enqueue(tail)
                if (!hadStreamed && !enq) {
                    abortDirectStream()
                    speakThenContinue(reply, token)
                } else {
                    activeHandle.finish()
                }
            } else {
                speakThenContinue(reply, token)
            }
        }
    }

    /** Speaks [text] on the loudspeaker, then re-opens the mic (continuous) or goes idle. */
    private fun speakThenContinue(text: String, token: Int) {
        if (token != runToken.get()) return
        val clean = sanitizeForSpeech(text, 400)
        lastSpokenAiText = clean
        publishMicAmplitude(0f, force = true)
        _state.update {
            it.copy(
                phase = VoicePhase.SPEAKING,
                liveAiText = clean.take(260),
                statusPrompt = "Sol 正在回答 · 轻点光球可打断",
                micAmplitude = 0f,
            )
        }
        ttsPulseJob?.cancel()
        ttsPulseJob = scope.launch {
            var t = 0f
            while (isActive && token == runToken.get() && _state.value.phase == VoicePhase.SPEAKING) {
                t += 0.35f
                val amp = 0.35f + 0.3f * ((sin(t) + 1f) * 0.5f) + 0.15f * ((sin(t * 2.3f) + 1f) * 0.5f)
                publishAiAmplitude(amp)
                delay(33L)
            }
            if (token == runToken.get()) publishAiAmplitude(0f, force = true)
        }
        listenForInterruption(token)
        tts.speak(clean) {
            lastTtsEndedAtMs = SystemClock.elapsedRealtime()
            ttsPulseJob?.cancel()
            publishAiAmplitude(0f, force = true)
            if (token == runToken.get()) afterTurnFinished(token, postTts = true)
        }
    }

    /** End of a Tier-2/3/4 turn: re-open the mic in continuous mode (after echo gate), or idle. */
    private fun afterTurnFinished(token: Int, postTts: Boolean = false) {
        if (token != runToken.get()) return
        val st = _state.value
        if (!st.active) return
        if (app.session.liveTurn.value?.let { it.active && !it.conversational } == true) {
            if (interruptionJob != null) {
                cancelAndTrackVoiceJob()
                audioRouter.release()
                tts.useCommunicationRoute(false)
            }
            _state.update { it.copy(phase = VoicePhase.EXECUTING, aiAmplitude = 0f, statusPrompt = "正在为你执行 · 轻点光球可语音引导") }
            return
        }
        if (st.continuousDuplex) rearmListening(immediate = false, postTts = postTts)
        else enterIdle("说出你的指令")
    }

    private fun rearmListening(immediate: Boolean, postTts: Boolean = false, preRoll: LiveVoicePreRoll? = null) {
        val tier = currentTier ?: return
        val continuous = _state.value.continuousDuplex || immediate
        val token = runToken.incrementAndGet()
        rearmJob?.cancel()
        val monitored = interruptionJob != null
        cancelAndTrackVoiceJob()
        if (monitored) {
            audioRouter.release()
            tts.useCommunicationRoute(false)
        }
        publishAiAmplitude(0f, force = true)
        val delayMs = when {
            immediate -> BARGE_IN_REARM_MS
            postTts && monitored -> SkydiveVoiceRecoveryPolicy.postTtsMicGateMs(lastHeadset, lastAec)
            postTts -> POST_TTS_MIC_GATE_MS
            else -> REARM_DELAY_MS
        }
        rearmJob = scope.launch {
            delay(delayMs)
            if (!isActive || token != runToken.get()) return@launch
            mainHandler.post {
                if (token != runToken.get()) return@post
                sessionStartedAtMs = SystemClock.elapsedRealtime()
                when (tier) {
                    SolVoiceTier.CLOUD_ASR -> {
                        val target = cloudTarget ?: resolveCloudAsrTarget()
                        if (target != null) startCloudAsrTurn(target, continuous, preRoll) else startSystemRecognizer(continuous)
                    }
                    SolVoiceTier.LOCAL_NEURAL_ASR -> startLocalNeuralAsr(continuous, preRoll)
                    SolVoiceTier.SYSTEM_RECOGNIZER -> startSystemRecognizer(continuous)
                    SolVoiceTier.REALTIME_S2S -> _state.update { it.copy(phase = VoicePhase.LISTENING, statusPrompt = "正在聆听…") }
                }
            }
        }
    }

    private fun observeCompletedTasksForVoiceReport() {
        taskReportJob?.cancel()
        taskReportJob = scope.launch {
            // Live status while a phone task executes.
            launch {
                app.session.liveTurn.collect { turn ->
                    if (turn == null || !turn.active || turn.conversational) return@collect
                    lastActiveTurnId = turn.id
                    val st = _state.value
                    val overridable = if (currentTier == SolVoiceTier.REALTIME_S2S) st.phase != VoicePhase.SPEAKING
                    else st.phase == VoicePhase.EXECUTING
                    if (st.active && overridable) {
                        _state.update { it.copy(phase = VoicePhase.EXECUTING, statusPrompt = turn.statusHint.ifBlank { "正在为你执行…" }.take(28)) }
                    }
                }
            }
            // Exactly-once terminal outcome of every task turn -> spoken read-back / actionable error.
            app.session.turnOutcomes.collect { outcome ->
                if (outcome.conversational) return@collect // chat replies are spoken via converse(onFinished)
                val st = _state.value
                // Our own voice task, or any task that ran while the voice session was waiting on it
                // (e.g. a steering correction that spawned a fresh turn id).
                val ours = outcome.turnId == pendingSpokenTurnId ||
                    (outcome.turnId == lastActiveTurnId && st.active && st.phase == VoicePhase.EXECUTING && currentTier != SolVoiceTier.REALTIME_S2S)
                if (!ours) return@collect
                pendingSpokenTurnId = null
                if (outcome.needsApiKeyConfig) {
                    mainHandler.post {
                        showVoiceError("请先配置 API Key · 才能执行任务", outcome.error ?: SolMeshClient.MISSING_API_KEY_MESSAGE, needsApiKeyConfig = true)
                    }
                    return@collect
                }
                val text = outcome.reply.ifBlank { outcome.error.orEmpty() }
                mainHandler.post { speakTaskOutcome(text, verified = outcome.verified) }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Tier 3 — System recognizers (on-device -> system/OEM -> locale cascade -> foreground-guarded sheet)
    // ---------------------------------------------------------------------------------------------

    private fun availableRecognizers(): List<RecognizerKind> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(app) }.getOrDefault(false)
        ) add(RecognizerKind.ON_DEVICE)
        if (runCatching { SpeechRecognizer.isRecognitionAvailable(app) }.getOrDefault(false)) add(RecognizerKind.SYSTEM)
    }

    private fun startSystemRecognizer(continuous: Boolean) {
        val expectedToken = runToken.get()
        if (!_state.value.active) return
        currentTier = SolVoiceTier.SYSTEM_RECOGNIZER
        // Release any leftover MODE_IN_COMMUNICATION / SCO lock before binding OEM SpeechRecognizer
        // (prevents ERROR_AUDIO=3 on Samsung/Xiaomi/Huawei/OPPO/vivo!)
        runCatching { audioRouter.release() }
        if (_micMuted.value) {
            mainHandler.removeCallbacksAndMessages(recognizerCallbackToken)
            destroyRecognizer()
            _state.update {
                if (!it.active) it
                else it.copy(
                    phase = VoicePhase.LISTENING,
                    continuousDuplex = continuous,
                    micAmplitude = 0f,
                    canCommitRecording = false,
                    hasCapturedAudio = false,
                    tier = SolVoiceTier.SYSTEM_RECOGNIZER.level,
                    statusPrompt = "麦克风已静音 · 轻点恢复",
                )
            }
            return
        }
        val kinds = availableRecognizers()
        val activeLang = ai.sol.next.i18n.SolI18n.resolveForContext(app, app.settings.appLanguage.value)
        val locales = SolVoiceTiers.recognizerLocaleCascade(
            preferredTag = activeLang.toSpeechLocale().toLanguageTag(),
        )
        val postAttempt = {
            mainHandler.removeCallbacksAndMessages(recognizerCallbackToken)
            mainHandler.postAtTime(
                {
                    if (expectedToken != runToken.get() || !_state.value.active || _micMuted.value) return@postAtTime
                    startRecognizerAttempt(
                        kinds = kinds,
                        kindIndex = 0,
                        locales = locales,
                        localeIndex = 0,
                        continuous = continuous,
                        retriedBusy = false,
                        expectedToken = expectedToken,
                    )
                },
                recognizerCallbackToken,
                SystemClock.uptimeMillis(),
            )
        }
        val prev = drainingVoiceJob.get() ?: voiceJob
        if (prev != null && prev.isActive) {
            scope.launch(Dispatchers.IO) {
                awaitPreviousVoiceJobRelease(prev)
                if (expectedToken == runToken.get() && _state.value.active && !_micMuted.value) {
                    postAttempt()
                }
            }
        } else {
            postAttempt()
        }
    }

    private fun startTier3Timer(token: Int) {
        tier3TimerJob?.cancel()
        _state.update { it.copy(recordingSeconds = 0) }
        tier3TimerJob = scope.launch {
            var secs = 0
            while (isActive && token == runToken.get() && _state.value.phase == VoicePhase.LISTENING && currentTier == SolVoiceTier.SYSTEM_RECOGNIZER) {
                delay(1_000L)
                if (token != runToken.get() || _state.value.phase != VoicePhase.LISTENING) break
                secs += 1
                _state.update { it.copy(recordingSeconds = secs) }
            }
        }
    }

    private fun startRecognizerAttempt(
        kinds: List<RecognizerKind>,
        kindIndex: Int,
        locales: List<String?>,
        localeIndex: Int,
        continuous: Boolean,
        retriedBusy: Boolean,
        expectedToken: Int,
    ) {
        if (!_state.value.active || _micMuted.value) return
        val token = expectedToken + 1
        if (!runToken.compareAndSet(expectedToken, token)) return
        if (!_state.value.active || _micMuted.value) return
        currentTier = SolVoiceTier.SYSTEM_RECOGNIZER
        destroyRecognizer()
        val kind = kinds.getOrNull(kindIndex)
        if (kind == null) {
            requestVoiceSheetOrFail(continuous, token)
            return
        }
        val sr = runCatching {
            if (kind == RecognizerKind.ON_DEVICE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(app)
            } else {
                SpeechRecognizer.createSpeechRecognizer(app)
            }
        }.getOrNull()
        if (token != runToken.get() || !_state.value.active || _micMuted.value) {
            if (sr != null) runCatching { sr.destroy() }
            return
        }
        if (sr == null) {
            startRecognizerAttempt(kinds, kindIndex + 1, locales, 0, continuous, retriedBusy = false, expectedToken = token)
            return
        }
        fallbackRecognizer = sr
        val localeTag = locales.getOrNull(localeIndex)
        _state.update {
            if (token != runToken.get() || !it.active) return@update it
            it.copy(
                phase = VoicePhase.LISTENING,
                active = true,
                continuousDuplex = continuous,
                micAmplitude = 0f,
                aiAmplitude = 0f,
                partialUserText = "",
                statusPrompt = if (it.statusPrompt.startsWith("已切换")) "${it.statusPrompt} · 请说话" else "正在聆听…",
                engineTag = if (kind == RecognizerKind.ON_DEVICE) "端侧语音识别" else "系统语音识别",
                errorMessage = null,
                needsApiKeyConfig = false,
                canCommitRecording = true,
                hasCapturedAudio = false,
                recordingSeconds = 0,
                tier = SolVoiceTier.SYSTEM_RECOGNIZER.level,
                systemVoiceSheetRequest = 0L,
            )
        }
        if (token != runToken.get() || !_state.value.active || _micMuted.value) {
            destroyRecognizer()
            return
        }
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                tier3ReadyWatchdogJob?.cancel()
                tier3ReadyWatchdogJob = null
                if (token == runToken.get() && _state.value.active && !_micMuted.value) {
                    _state.update { if (it.active) it.copy(phase = VoicePhase.LISTENING, active = true) else it }
                    startTier3Timer(token)
                }
            }
            override fun onBeginningOfSpeech() {
                tier3ReadyWatchdogJob?.cancel()
                tier3ReadyWatchdogJob = null
                if (token == runToken.get() && !_micMuted.value) {
                    heardSpeechInTurn = true
                    _state.update { it.copy(hasCapturedAudio = true, statusPrompt = "正在聆听 · 说完稍停即可") }
                }
            }
            override fun onRmsChanged(rmsdB: Float) {
                if (token != runToken.get() || _micMuted.value) return
                val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                publishMicAmplitude(_micAmplitude.value * 0.5f + norm * 0.5f)
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                tier3ReadyWatchdogJob?.cancel()
                tier3ReadyWatchdogJob = null
                if (token == runToken.get()) {
                    tier3TimerJob?.cancel()
                    tier3TimerJob = null
                    publishMicAmplitude(0f, force = true)
                    _state.update { it.copy(micAmplitude = 0f, canCommitRecording = false, hasCapturedAudio = false, statusPrompt = "正在精准转写…") }
                }
            }
            override fun onError(error: Int) {
                tier3ReadyWatchdogJob?.cancel()
                tier3ReadyWatchdogJob = null
                if (token != runToken.get() || !_state.value.active || _micMuted.value) return
                tier3TimerJob?.cancel()
                tier3TimerJob = null
                destroyRecognizer()
                Log.w(TAG, "SpeechRecognizer($kind, locale=${localeTag ?: "default"}) error $error")
                val isOnDeviceLocaleOrStubFail = kind == RecognizerKind.ON_DEVICE &&
                    kindIndex + 1 < kinds.size &&
                    (error == 14 || error == 11 || error == 9 || error == 4 || (SolVoiceTiers.isLocaleRecognizerError(error) && localeIndex >= 1))
                when {
                    SolVoiceTiers.isBenignRecognizerError(error) -> {
                        // Ultra-fast resilience: never discard already-streamed partial words on timeout/no-match!
                        val salvage = _state.value.partialUserText.trim()
                        if (salvage.length >= 2) {
                            val boosted = runCatching {
                                SolAsrHotwordCorrector.correct(text = salvage, context = app)
                            }.getOrDefault(salvage)
                            val spoken = normalizeVoiceUtterance(boosted)
                            if (spoken.isNotEmpty()) {
                                handleRecognizedUtterance(spoken, token)
                                return
                            }
                        }
                        onNoSpeech(continuous, token)
                    }
                    // On Chinese OEMs, if ON_DEVICE stub rejects Chinese or disconnects, switch straight to SYSTEM
                    // instead of burning retries or degrading Chinese speech onto an en-US offline stub!
                    isOnDeviceLocaleOrStubFail ->
                        startRecognizerAttempt(kinds, kindIndex + 1, locales, 0, continuous, retriedBusy = false, expectedToken = token)
                    SolVoiceTiers.isLocaleRecognizerError(error) && localeIndex + 1 < locales.size ->
                        startRecognizerAttempt(kinds, kindIndex, locales, localeIndex + 1, continuous, retriedBusy = false, expectedToken = token)
                    (error == 8 || error == 5 || error == 3 || error == 2 || error == 1 || error == 4 || error == 10 || error == 11) && !retriedBusy -> mainHandler.postAtTime(
                        {
                            if (token == runToken.get() && _state.value.active && !_micMuted.value) {
                                startRecognizerAttempt(kinds, kindIndex, locales, localeIndex, continuous, retriedBusy = true, expectedToken = token)
                            }
                        },
                        recognizerCallbackToken,
                        SystemClock.uptimeMillis() + if (error == 10) 450L else 240L,
                    )
                    kindIndex + 1 < kinds.size ->
                        startRecognizerAttempt(kinds, kindIndex + 1, locales, 0, continuous, retriedBusy = false, expectedToken = token)
                    else -> {
                        lastCascadeFailure = SolVoiceTiers.Failure.RECOGNIZER_ERROR
                        lastCascadeDetail = SolVoiceTiers.describeRecognizerError(error)
                        requestVoiceSheetOrFail(continuous, token)
                    }
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                tier3ReadyWatchdogJob?.cancel()
                tier3ReadyWatchdogJob = null
                if (token != runToken.get() || _micMuted.value) return
                val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (partial.isNotEmpty()) {
                    heardSpeechInTurn = true
                    _state.update { it.copy(partialUserText = partial, hasCapturedAudio = true, statusPrompt = "正在识别：${partial.take(24)}") }
                }
            }
            override fun onResults(results: Bundle?) {
                tier3ReadyWatchdogJob?.cancel()
                tier3ReadyWatchdogJob = null
                if (token != runToken.get() || _micMuted.value) return
                tier3TimerJob?.cancel()
                tier3TimerJob = null
                val raw = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?: _state.value.partialUserText
                destroyRecognizer()
                val rawText = raw.orEmpty()
                val boosted = runCatching {
                    SolAsrHotwordCorrector.correct(text = rawText, context = app)
                }.getOrDefault(rawText)
                val spoken = normalizeVoiceUtterance(boosted)
                if (spoken.isEmpty()) onNoSpeech(continuous, token) else handleRecognizedUtterance(spoken, token)
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val req = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            if (localeTag != null) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, localeTag)
            }
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, app.packageName)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            // Balanced silence thresholds compatible with Xiaomi/OPPO/vivo/Honor/Samsung OEM recognizers
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
        }
        runCatching {
            if (token != runToken.get() || !_state.value.active) {
                destroyRecognizer()
                return
            }
            sr.startListening(req)
            startTier3Timer(token)
            // Silent-hang watchdog: if an OEM stub SpeechRecognizer (e.g. blocked GMS on CN phones) never fires
            // onReadyForSpeech or onError within 3.2s, advance cleanly to the next recognizer instead of hanging!
            tier3ReadyWatchdogJob?.cancel()
            tier3ReadyWatchdogJob = scope.launch {
                delay(3_200L)
                if (token != runToken.get() || !_state.value.active || _micMuted.value) return@launch
                Log.w(TAG, "SpeechRecognizer($kind) ready watchdog timed out after 3.2s -> advancing")
                mainHandler.postAtTime(
                    {
                        if (token != runToken.get() || !_state.value.active || _micMuted.value) return@postAtTime
                        destroyRecognizer()
                        if (kindIndex + 1 < kinds.size) {
                            startRecognizerAttempt(kinds, kindIndex + 1, locales, 0, continuous, retriedBusy = false, expectedToken = token)
                        } else {
                            lastCascadeFailure = SolVoiceTiers.Failure.RECOGNIZER_ERROR
                            lastCascadeDetail = "系统语音服务无响应（建议在设置中下载端侧离线语音模型或配置云端语音 Key）"
                            requestVoiceSheetOrFail(continuous, token)
                        }
                    },
                    recognizerCallbackToken,
                    SystemClock.uptimeMillis(),
                )
            }
        }.onFailure {
            Log.w(TAG, "startListening($kind) failed: ${it.message}")
            if (token == runToken.get() && _state.value.active) {
                startRecognizerAttempt(kinds, kindIndex + 1, locales, 0, continuous, retriedBusy = false, expectedToken = token)
            }
        }
    }

    private fun requestVoiceSheetOrFail(continuous: Boolean, expectedToken: Int) {
        if (expectedToken != runToken.get()) return
        val inForeground = runCatching { app.session.appInForeground.value }.getOrDefault(false)
        val active = _state.value.active
        val elapsedMs = SystemClock.elapsedRealtime() - sessionStartedAtMs
        if (!active || !inForeground) {
            Log.i(TAG, "Suppressed delayed voice sheet (active=$active, inForeground=$inForeground)")
            enterIdle("说出你的指令")
            return
        }
        if (SolVoiceTiers.canAutoLaunchVoiceSheet(active, inForeground, elapsedMs) && canResolveVoiceSheet(null)) {
            runToken.incrementAndGet()
            tier3TimerJob?.cancel()
            tier3TimerJob = null
            currentTier = SolVoiceTier.SYSTEM_RECOGNIZER
            _state.update {
                it.copy(
                    phase = VoicePhase.LISTENING,
                    active = true,
                    continuousDuplex = continuous,
                    tier = SolVoiceTier.SYSTEM_RECOGNIZER.level,
                    canCommitRecording = false,
                    recordingSeconds = 0,
                    engineTag = "系统语音输入",
                    statusPrompt = "正在打开系统语音输入…",
                    systemVoiceSheetRequest = SystemClock.elapsedRealtimeNanos(),
                )
            }
        } else {
            showCascadeError(lastCascadeFailure ?: SolVoiceTiers.Failure.NO_RECOGNIZER, lastCascadeDetail)
        }
    }

    private fun canResolveVoiceSheet(intent: Intent?): Boolean {
        val i = intent ?: Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        return runCatching { app.packageManager.queryIntentActivities(i, 0).isNotEmpty() }.getOrDefault(false)
    }

    private fun destroyRecognizer() {
        tier3ReadyWatchdogJob?.cancel()
        tier3ReadyWatchdogJob = null
        tier3TimerJob?.cancel()
        tier3TimerJob = null
        val sr = fallbackRecognizer ?: return
        fallbackRecognizer = null
        val kill = {
            runCatching { sr.cancel() }
            runCatching { sr.destroy() }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) kill() else mainHandler.post { kill() }
    }

    // ---------------------------------------------------------------------------------------------
    // Audio helpers
    // ---------------------------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun openRecorder(
        sampleRate: Int,
        minBytes: Int,
        sources: List<Int>,
        allowBluetoothScoInput: Boolean = false,
        pinPreferredDevice: Boolean = true,
    ): OpenedRecorder {
        val candidateRates = listOf(sampleRate, 48_000, 44_100).distinct()
        var lastError: Throwable? = null
        val preferredInput = if (pinPreferredDevice) findPreferredHeadsetInput(allowBluetoothSco = allowBluetoothScoInput) else null
        for (rate in candidateRates) {
            val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) continue
            val scaledMin = ((minBytes.toLong() * rate) / sampleRate.coerceAtLeast(1)).toInt().coerceAtLeast(minBytes)
            val size = minBuf.coerceAtLeast(scaledMin)
            for (source in sources) {
                val rec = runCatching {
                    AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size)
                }.onFailure { lastError = it }.getOrNull() ?: continue
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    if (preferredInput != null) {
                        runCatching { rec.setPreferredDevice(preferredInput) }
                    }
                    if (rate != sampleRate) {
                        Log.i(TAG, "AudioRecord fallback sampleRate=${rate}Hz (requested ${sampleRate}Hz, source=$source)")
                    }
                    return OpenedRecorder(rec, rate)
                }
                Log.w(TAG, "AudioRecord rate=$rate source=$source uninitialized, trying next")
                runCatching { rec.release() }
            }
        }
        throw MicUnavailableException("麦克风初始化失败${lastError?.message?.let { "：$it" }.orEmpty()}")
    }

    /**
     * Reads exactly one 16 kHz mono PCM16 frame into [out16k] (downsampling cleanly on the fly if
     * the OEM HAL fell back to 48 kHz or 44.1 kHz). Returns sample count read, or negative on error.
     */
    private suspend fun readNormalized16kShorts(
        recorder: AudioRecord,
        actualRate: Int,
        out16k: ShortArray,
        stillActive: () -> Boolean,
        recovery: AudioReadRecovery = AudioReadRecovery(),
    ): Int {
        val targetSamples = out16k.size
        if (actualRate == VolcRealtimeProtocol.INPUT_RATE) {
            var readTotal = 0
            while (readTotal < targetSamples && stillActive()) {
                val n = runCatching { recorder.read(out16k, readTotal, targetSamples - readTotal) }.getOrDefault(AudioRecord.ERROR_DEAD_OBJECT)
                when (recovery.onRead(n)) {
                    AudioReadRecovery.ReadDecision.REOPEN -> return if (n < 0) n else AudioRecord.ERROR_INVALID_OPERATION
                    AudioReadRecovery.ReadDecision.WAIT -> {
                        delay(4L)
                        continue
                    }
                    AudioReadRecovery.ReadDecision.ACCEPT -> Unit
                }
                readTotal += n
            }
            return readTotal
        }
        val ratio = actualRate.toDouble() / VolcRealtimeProtocol.INPUT_RATE.toDouble()
        val srcNeed = (targetSamples * ratio).toInt().coerceAtLeast(targetSamples)
        val srcBuf = recovery.inputFrame(srcNeed)
        var readTotal = 0
        while (readTotal < srcNeed && stillActive()) {
            val n = runCatching { recorder.read(srcBuf, readTotal, srcNeed - readTotal) }.getOrDefault(AudioRecord.ERROR_DEAD_OBJECT)
            when (recovery.onRead(n)) {
                AudioReadRecovery.ReadDecision.REOPEN -> return if (n < 0) n else AudioRecord.ERROR_INVALID_OPERATION
                AudioReadRecovery.ReadDecision.WAIT -> {
                    delay(4L)
                    continue
                }
                AudioReadRecovery.ReadDecision.ACCEPT -> Unit
            }
            readTotal += n
        }
        if (readTotal <= 0) return 0
        if (actualRate == 48_000 && readTotal >= targetSamples * 3) {
            for (i in 0 until targetSamples) {
                val base = i * 3
                out16k[i] = ((srcBuf[base].toInt() + srcBuf[base + 1].toInt() + srcBuf[base + 2].toInt()) / 3).toShort()
            }
        } else {
            val step = (readTotal - 1).toDouble() / (targetSamples - 1).coerceAtLeast(1).toDouble()
            for (i in 0 until targetSamples) {
                val pos = i * step
                val idx = pos.toInt().coerceIn(0, readTotal - 1)
                val next = (idx + 1).coerceAtMost(readTotal - 1)
                val frac = pos - idx
                out16k[i] = (srcBuf[idx] * (1.0 - frac) + srcBuf[next] * frac).toInt().toShort()
            }
        }
        return targetSamples
    }

    private suspend fun recoverAudioRecord(
        previous: AudioRecord,
        requestedRate: Int,
        minBytes: Int,
        sources: List<Int>,
        allowBluetoothScoInput: Boolean,
        pinPreferredDevice: Boolean = true,
        recovery: AudioReadRecovery,
    ): OpenedRecorder? {
        activeAudioRecord.compareAndSet(previous, null)
        runCatching { previous.stop() }
        runCatching { previous.release() }
        while (currentCoroutineContext().isActive) {
            val pauseMs = recovery.nextBackoffMs() ?: return null
            delay(pauseMs)
            if (!currentCoroutineContext().isActive) return null
            val reopened = runCatching {
                openRecorder(
                    sampleRate = requestedRate,
                    minBytes = minBytes,
                    sources = sources,
                    allowBluetoothScoInput = allowBluetoothScoInput,
                    pinPreferredDevice = pinPreferredDevice,
                )
            }.getOrNull() ?: continue
            val started = runCatching {
                reopened.record.startRecording()
                reopened.record.recordingState == AudioRecord.RECORDSTATE_RECORDING
            }.getOrDefault(false)
            if (started && currentCoroutineContext().isActive && activeAudioRecord.compareAndSet(null, reopened.record)) {
                return reopened
            }
            runCatching { reopened.record.stop() }
            runCatching { reopened.record.release() }
        }
        return null
    }

    private fun shortsToLittleEndianBytes(shorts: ShortArray, count: Int, outBytes: ByteArray) {
        val safe = minOf(count, shorts.size, outBytes.size / 2)
        for (i in 0 until safe) {
            val v = shorts[i].toInt()
            outBytes[i * 2] = (v and 0xFF).toByte()
            outBytes[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
    }

    private fun findPreferredHeadsetInput(allowBluetoothSco: Boolean): AudioDeviceInfo? {
        val am = runCatching { app.getSystemService(AudioManager::class.java) }.getOrNull() ?: return null
        val inputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_INPUTS) }.getOrNull() ?: return null
        // CRITICAL: Never pin TYPE_BLUETOOTH_SCO / TYPE_BLE_HEADSET unless communication SCO mode is active;
        // pinning idle Bluetooth HFP inputs causes AudioRecord.read() to return 100% zeros on AirPods/earbuds!
        val priority = if (allowBluetoothSco) {
            intArrayOf(
                26, // AudioDeviceInfo.TYPE_BLE_HEADSET (API 31+)
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET,
            )
        } else {
            intArrayOf(
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET,
            )
        }
        for (type in priority) {
            inputs.firstOrNull { it.type == type }?.let { return it }
        }
        return null
    }

    private fun cloudSynthesize(text: String, onCall: (okhttp3.Call) -> Unit): ByteArray? {
        val dedicated = asrPrefs.state.value
        val candidates = buildList {
            if (dedicated.configured) add(dedicated.baseUrl to dedicated.apiKey)
            val key = app.settings.customApiKey.value
            if (key.isNotBlank()) add(app.settings.customApiBaseUrl.value to key)
        }
        for ((base, key) in candidates) {
            asrClient.synthesizePcm24k(text, base, key, onCall)?.let { return it }
        }
        return null
    }

    private class MicUnavailableException(message: String) : IllegalStateException(message)

    enum class UtteranceRoute { STOP_TASK, STEER_TASK, DEVICE_TASK, CHAT, IGNORE, PROGRESS, ADD_TASK }

    companion object {
        private const val TAG = "SolLiveVoice"

        private const val FRAME_MS = 20
        private const val FRAME_BYTES = VolcRealtimeProtocol.INPUT_RATE * 2 * FRAME_MS / 1000 // 640
        private const val FRAME_SAMPLES = FRAME_BYTES / 2 // 320
        private const val SILENCE_COMMIT_MS = 340
        private const val LIVE_VAD_MIN_SILENCE_SEC = 0.32f
        private const val PRE_ROLL_FRAMES = 15 // 300 ms before detected speech onset
        private const val MIN_SPEECH_FRAMES = 8 // 160 ms ultra-fast voice onset
        private const val MAX_RECORD_MS = 45_000
        private const val MAX_RECORD_SAMPLES = VolcRealtimeProtocol.INPUT_RATE * (MAX_RECORD_MS / 1000)
        private const val NO_SPEECH_TIMEOUT_MS = 12_000
        private const val MAX_SILENT_REARMS = 12
        private const val REARM_DELAY_MS = 40L
        private const val BARGE_IN_REARM_MS = 0L
        private const val POST_TTS_MIC_GATE_MS = 95L
        private const val TTS_ECHO_WINDOW_MS = 1_500L
        private const val PREWARM_DELAY_MS = 220L
        private const val PARTIAL_PROMOTE_MS = 1_250L
        private const val SPEECH_END_GRACE_MS = 380L
        private const val MAX_CHAT_HISTORY = 16
        private const val AMPLITUDE_STATE_INTERVAL_MS = 66L // ~15 Hz state updates; Canvas uses dedicated 50Hz/30Hz flows

        private const val REALTIME_VOICE_SYSTEM_PROMPT =
            "你是 Sol Next，用户的全双工实时语音 AI 行动伙伴。风格干练、极简、自然。" +
                "如果用户只说了半句引子（例如「打开抖音」「帮我打开淘宝」「那个……」），请先耐心倾听，等用户说出后续动作再行动。" +
                "当用户要求你操作手机、打开 App、在应用内找商品/商家、搜索、点按滑动、查电量/存储、发微信、设闹钟、拨打电话、读屏翻译或玩游戏，或补充正在执行的要求时，" +
                "只回复 4~8 个字极简确认（例如「好的，马上找」「收到，正在打开」「明白，马上处理」），绝不啰嗦、不展开科普、不重复指令，实际操控会由 Sol Next 行动引擎同步执行并汇报简洁结果；" +
                "只有纯闲聊或知识问答时，才用 1~2 句简洁自然地回答。"

        internal const val VOICE_CHAT_SYSTEM_PROMPT =
            "你是 Sol Next，用户的语音 AI 伙伴，你的回答会被直接朗读出来。用自然口语化的语言回答，" +
                "简洁有温度（通常 1~2 句，不超过 60 字），不要使用 Markdown、列表、表情符号、代码或链接。" +
                "如果用户的问题需要操作手机，就简短告诉他你可以帮他去做。"

        internal fun buildVoiceChatSystemPrompt(language: ai.sol.next.i18n.SolLanguage): String =
            "$VOICE_CHAT_SYSTEM_PROMPT\n${ai.sol.next.i18n.SolI18n.llmLanguageDirective(language)}"

        internal fun remainingSpeech(received: CharSequence, pending: CharSequence, finalReply: String): String {
            // Some relays include the final content only in their terminal event.
            val tail = if (finalReply.length > received.length && finalReply.startsWith(received)) {
                finalReply.substring(received.length)
            } else ""
            return (pending.toString() + tail).trim()
        }

        internal fun voicePcm16(audio: ByteArray): ShortArray = ShortArray(audio.size / 2) { i ->
            ((audio[i * 2].toInt() and 255) or (audio[i * 2 + 1].toInt() shl 8)).toShort()
        }

        internal fun shouldRetryRealtimeConnect(kind: VolcRealtimeException.Kind, attempt: Int): Boolean =
            attempt == 0 && (kind == VolcRealtimeException.Kind.NETWORK || kind == VolcRealtimeException.Kind.TIMEOUT)

        private fun isCjkChar(ch: Char): Boolean {
            val code = ch.code
            return code in 0x4E00..0x9FFF ||
                code in 0x3400..0x4DBF ||
                code in 0x3040..0x30FF ||
                code in 0xAC00..0xD7AF
        }

        private fun isAsciiWordChar(ch: Char): Boolean =
            ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '\'' || ch == '-' || ch == '_'

        /**
         * Script-aware streaming TTS clause splitter:
         * - Splits immediately on hard sentence terminators (`。！？!?\\n`, plus `.` followed by whitespace).
         * - Splits on soft clauses (`，；：` and non-numeric `,;:`) once minimum clause length is reached.
         * - For Latin / English / spaced scripts, NEVER chops words in half: splits only on whitespace boundaries
         *   (up to a generous hard cap for unbroken tokens like long URLs).
         */
        internal fun findStreamingClauseBoundary(buf: CharSequence, isFirstClause: Boolean = false): Int {
            if (buf.isEmpty()) return -1
            var hasCjk = false
            for (i in 0 until buf.length) {
                if (isCjkChar(buf[i])) {
                    hasCjk = true
                    break
                }
            }
            val softMin = if (hasCjk) {
                if (isFirstClause) 3 else 7
            } else {
                if (isFirstClause) 10 else 22
            }
            val softMax = if (hasCjk) {
                if (isFirstClause) 10 else 22
            } else {
                if (isFirstClause) 32 else 64
            }
            val hardCap = if (hasCjk) softMax + 14 else (if (isFirstClause) 56 else 96)

            for (i in 0 until buf.length) {
                val ch = buf[i]
                val prev = if (i > 0) buf[i - 1] else '\u0000'
                val next = if (i + 1 < buf.length) buf[i + 1] else '\u0000'
                val isPeriodBoundary = ch == '.' &&
                    !(prev.isDigit() && next.isDigit()) &&
                    i + 1 < buf.length && next.isWhitespace()
                val hard = ch == '。' || ch == '！' || ch == '？' || ch == '!' || ch == '?' || ch == '\n' || isPeriodBoundary
                val isNumericSeparator = (ch == ',' || ch == ':') && prev.isDigit() && next.isDigit()
                val soft = !isNumericSeparator &&
                    (ch == '，' || ch == ',' || ch == '；' || ch == ';' || ch == '：' || ch == ':') &&
                    i >= softMin &&
                    (hasCjk || i + 1 >= buf.length || next.isWhitespace())
                if (hard || soft) return i

                if (hasCjk && i >= softMax) {
                    // In mixed CJK + English/numbers, avoid cutting in the middle of an ASCII word or number.
                    if (isAsciiWordChar(ch)) {
                        if (i + 1 < buf.length && !isAsciiWordChar(next)) return i
                        var wordStart = i
                        while (wordStart > 0 && isAsciiWordChar(buf[wordStart - 1])) wordStart--
                        if (wordStart > softMin) return wordStart - 1
                        if (i >= hardCap) return i
                        continue
                    }
                    return i
                }
            }

            if (!hasCjk && buf.length >= softMax) {
                val scanFrom = minOf(buf.lastIndex, hardCap)
                for (j in scanFrom downTo softMin) {
                    if (buf[j].isWhitespace()) return j
                }
                if (buf.length > hardCap) return hardCap
            }
            return -1
        }

        private val MSI_TO_WECHAT_PREFIX_REGEX = Regex(
            """(打开|启动|进入|切到|切换|回到|退出|关闭|发|发个|发条|发一条|回复|回个|看看|查看|登|登录|用)\s*微星(?!\s*(?:主板|显卡|笔记本|电脑|显示器|电源|机箱|散热|水冷|官网|旗舰店|硬件|整机|RTX|GTX|MSI|\d{4}))""",
            RegexOption.IGNORE_CASE,
        )
        private val MSI_TO_WECHAT_SUFFIX_REGEX = Regex(
            """微星(?=\s*(?:发消息|发给|聊天|好友|群|朋友圈|语音|视频通话|公众号|小程序|支付|红包|转账|扫一扫|收款码|付款码|消息|联系))""",
        )

        private val STOP_VOICE_REGEX = Regex("""(?i)^(?:停|停下|停止|别点了|先别动|取消任务|中止|暂停|别弄了|不用了|stop|stop the task|cancel the task|стоп|останови задачу|отмени задачу)[。.!！,，]?$""")

        /** Explicit user commands asking Sol to act on the phone (overrides casual-question detection). */
        private val EXPLICIT_ACTION_REQUEST_REGEX = Regex(
            """(?:(?:帮我|请帮我|给我|替我|现在|立刻|马上|顺便|再去|接着|然后|继续)(?:打开|启动|进入|切到|切换|关闭|关掉|开启|查|看|搜|找|买|下单|加购|收藏|比价|筛选|排序|发|回复|打|拨|点|选|翻|滑|返回|设|定|调|截|翻译|玩|代打|推图|刷本|清|导航|自动战斗|通关|下棋|搜牌|选秀|听|互动|接管|生图|画|生视频|生成))|^(?:打开|启动|进入|切到|切换|关闭|关掉|开启|拨打|拨号|截屏|截图|翻译屏幕|玩一局|打一局|打一把|搜牌|选秀|找(?:个|一下|一个|一家|几家|找|出)|搜(?:个|一下|索)?|买(?:个|一下|一个)|点(?:击|一下|开|第一个|第二个|进去)|选(?:择|一下|一个)|(?:往|向)?[上下左右]滑|返回|按.{1,4}排序|看看(?:评价|评论|详情|价格|商家|店铺)|生图|生成图片|画一张|画个|生视频|生成视频|做个视频|接管当前)|(?:(?:在|用|让|给|接管|关闭)\s*(?:虚拟屏|独立屏|屏)?\s*#?\d{1,3}(?:号屏|号)?|多虚拟屏|把.{1,18}截(?:图)?下来|跟.{0,6}主播互动|听.{0,6}主播说话|实时同传|这个视频(?:讲|说|里)|发小红书|发抖音|在小红书.{0,8}(?:生成|画|发)|在抖音.{0,8}(?:生成|画|发))""",
            RegexOption.IGNORE_CASE,
        )

        /** Conceptual / troubleshooting / guide questions that belong in CHAT rather than launching apps. */
        private val CASUAL_QUESTION_REGEX = Regex(
            """^(?:什么是|什么叫|啥是|为什么|为啥|为何|解释一下|介绍一下|科普一下|讲一下|讲讲|聊聊|告诉我为什么|怎么理解|请问什么)|(?:为什么.{1,12}|为啥.{1,12}|为何.{1,12}|是什么|有什么用|有什么区别|怎么回事|怎么办|怎么出装|怎么玩|怎么选|攻略|原理|好不好玩|怎么样)[？?]?$""",
            RegexOption.IGNORE_CASE,
        )

        private val ACTION_COMMAND_REGEX = Regex(
            """(打开|启动|进入|切到|切换|关闭|开启|打开一下|帮我查|查一下|查看|找(?:个|一下|一个|一家|几家|出|找)|帮我找|搜(?:个|一下|索)?|买(?:个|一下|一个)?|卖.{1,12}的?(?:商家|店|店铺|链接)|商家|店铺|旗舰店|加购物车|加入购物车|加购|下单|收藏|比价|筛选|排序|领券|优惠券|评价|评论|商品详情|订单|物流|客服|点(?:击|一下|开|第一个|第二个|第三个|进去)|选(?:择|一下|一个)|翻(?:页|一下)|(?:往|向)?[上下左右]滑|下滑|上滑|返回(?:上一页)?|电量|存储|内存|亮度|音量|静音|手电筒|勿扰|闹钟|计时器|倒计时|发.{0,2}微信|发.{0,2}消息|发给|回复|打.{0,2}电话|拨打|拨号|接听|挂断|导航|高德|百度地图|淘宝|京东|拼多多|拼夕夕|美团|饿了么|小红书|哔哩哔哩|b站|点.{0,2}外卖|打.{0,2}车|订(?:票|酒店|高铁|机票|外卖|餐)|买票|挂号|预约|听歌|播放|下一首|点赞|关注|转发|拍照|录屏|抖音|微信|设置|深色|蓝牙|wifi|截屏|截图|看屏|屏幕|翻译.*屏|斗地主|打.{0,2}牌|玩.*游戏|代打|连点|拖动|长按|缩放|日程|日历|联系人|通讯录|验证码|体检|巡检|清弹窗|金铲铲|铲铲|云顶|下棋|搜牌|选秀|海克斯|强化符文|王者|荣耀|和平精英|吃鸡|原神|崩铁|英雄联盟|手游|推图|刷本|打怪|开黑|自动战斗|通关|跑酷|赛车|纸牌|肉鸽|地牢|玩.{0,4}局|打.{0,4}把)""",
            RegexOption.IGNORE_CASE,
        )

        internal fun isActionableDeviceCommand(utterance: String): Boolean {
            val clean = utterance.trim()
            if (clean.length < 2) return false
            // Casual questions ("微信为什么打不开", "什么是蓝牙", "金铲铲怎么出装") route to CHAT unless
            // the user explicitly asked Sol to act ("帮我玩金铲铲", "打开金铲铲", "帮我查电量").
            if (ai.sol.next.core.graph.SharedLookup.parse(clean)!=null || ai.sol.next.core.graph.TravelWorkflow.matches(clean) || ai.sol.next.personal.AssistantBriefing.kind(clean)!=null || ai.sol.next.personal.AssistantPreferences.matches(clean)) return true
            if (CASUAL_QUESTION_REGEX.containsMatchIn(clean) && !EXPLICIT_ACTION_REQUEST_REGEX.containsMatchIn(clean)) {
                return false
            }
            if (runCatching { SolSystemReadIntent.parse(clean) != null }.getOrDefault(false)) return true
            if (runCatching { SolInstantIntentLauncher.plan(clean) != null }.getOrDefault(false)) return true
            return ACTION_COMMAND_REGEX.containsMatchIn(clean)
        }

        /** Pure routing decision for a final transcript (unit-testable). */
        internal fun classifyUtterance(
            utterance: String,
            taskRunning: Boolean,
            onTaskScreen: Boolean = false,
            installed:Set<String> = emptySet(),
        ): UtteranceRoute {
            val clean = utterance.trim()
            if (clean.isEmpty()) return UtteranceRoute.IGNORE
            if (taskRunning && STOP_VOICE_REGEX.containsMatchIn(clean)) return UtteranceRoute.STOP_TASK
            if (clean.length < 2) return UtteranceRoute.IGNORE
            if (UnifiedInput.progress(clean)) return UtteranceRoute.PROGRESS
            if (EXPLAIN_ONLY.containsMatchIn(clean) || UnifiedInput.explanation(clean)) return UtteranceRoute.CHAT
            return when (UnifiedInput.route(clean, taskRunning, installed)) {
                UnifiedInput.Route.ADD -> if (taskRunning) UtteranceRoute.ADD_TASK else UtteranceRoute.DEVICE_TASK
                UnifiedInput.Route.STEER -> if (taskRunning) UtteranceRoute.STEER_TASK else UtteranceRoute.DEVICE_TASK
                UnifiedInput.Route.TASK -> if (taskRunning) UtteranceRoute.STEER_TASK else UtteranceRoute.DEVICE_TASK
                UnifiedInput.Route.CHAT -> when {
                    taskRunning || CASUAL_QUESTION_REGEX.containsMatchIn(clean) -> UtteranceRoute.CHAT
                    isActionableDeviceCommand(clean) -> UtteranceRoute.DEVICE_TASK
                    onTaskScreen && APP_FOLLOW_UP.containsMatchIn(clean) -> UtteranceRoute.DEVICE_TASK
                    else -> UtteranceRoute.CHAT
                }
            }
        }

        private val EXPLAIN_ONLY = Regex("""(?i)不要操作|只解释|不要执行|别操作|仅说明|do not (?:operate|execute)|не выполняй|не открывай|^(?:请问|请)?(?:如何|怎样|怎么|解释|教我|假设|如果|讨论|翻译(?!屏幕)|帮我翻译(?!屏幕)|写一段|帮我写一段|what |how |why |explain |как |что |почему |объясни )""")
        private val APP_FOLLOW_UP = Regex("""(?i)^(?:帮我|请|再)?(?:换一|换个|下一[个页家]|上一[个页家]|便宜点|再找|继续找|try another|next one|другой вариант)""")

        internal fun normalizeVoiceUtterance(raw: String): String {
            var s = raw.trim()
            if (s.isEmpty()) return ""
            // SenseVoice / Whisper artefacts: event tags and bracketed noise markers.
            s = s.replace(Regex("""<\|[^|>]*\|>"""), "")
                .replace(Regex("""^[\[(（【](?:音乐|噪音|笑声|掌声|music|noise|laughter|applause)[\])）】]\s*""", RegexOption.IGNORE_CASE), "")
                .trim()
            // Clean leading ASR hesitation fillers without altering meaningful intent
            s = s.replaceFirst(Regex("""^(?:嗯+|呃+|啊+|额+|那个|就是说)[，,。\s]*"""), "")
            // Fix high-frequency Mandarin CTC/ASR homophones for core apps, shopping, GPUs, games & actions
            s = s.replace("卫信", "微信")
                .replace("微兴", "微信")
                .replace("威信", "微信")
                .let { text ->
                    val afterPrefix = MSI_TO_WECHAT_PREFIX_REGEX.replace(text) { m -> "${m.groupValues[1]}微信" }
                    MSI_TO_WECHAT_SUFFIX_REGEX.replace(afterPrefix, "微信")
                }
                .replace("豆音", "抖音")
                .replace("斗音", "抖音")
                .replace("抖阴", "抖音")
                .replace("兜音", "抖音")
                .replace("快守", "快手")
                .replace("知呼", "知乎")
                .replace("微薄", "微博")
                .replace("支负宝", "支付宝")
                .replace("之付宝", "支付宝")
                .replace("鹅了么", "饿了么")
                .replace("饿了吗", "饿了么")
                .replace("咸鱼", "闲鱼")
                .replace("得屋", "得物")
                .replace("携成", "携程")
                .replace("低滴", "滴滴")
                .replace("嘀嘀", "滴滴")
                .replace("哔站", "B站")
                .replace("逼站", "B站")
                .replace("飞数", "飞书")
                .replace("定钉", "钉钉")
                .replace("陶宝", "淘宝")
                .replace("逃宝", "淘宝")
                .replace("淘包", "淘宝")
                .replace("金东", "京东")
                .replace("惊东", "京东")
                .replace("美段", "美团")
                .replace("拼多朵", "拼多多")
                .replace("高得", "高德")
                .replace("小洪书", "小红书")
                .replace("小宏书", "小红书")
                .replace("壁哩壁哩", "哔哩哔哩")
                .replace("设制", "设置")
                .replace("设值", "设置")
                .replace("深色魔式", "深色模式")
                .replace("斗地主实站", "斗地主实战")
                .replace("蓝芽", "蓝牙")
                .replace("支付包", "支付宝")
                .replace("抖因", "抖音")
                .replace("手电桶", "手电筒")
                .replace("闹中", "闹钟")
                .replace("打电画", "打电话")
                .replace("拨好", "拨号")
                .replace("无仙调试", "无线调试")
                .replace("无线条试", "无线调试")
                .replace("找哥", "找个")
                .replace("照个", "找个")
                .replace("商加", "商家")
                .replace("查一夏", "查一下")
                .replace("开起", "开启")
                .replace("帮俄", "帮我")
                .replace("看一夏", "看一下")
                .replace("发威信", "发微信")
                .replace("拍昭", "拍照")
                .replace("录平", "录屏")
                .replace("高德地土", "高德地图")
                .replace("美团外买", "美团外卖")
                .replace("饿了嘛", "饿了么")
                .replace("原申", "原神")
                .replace("和瓶精英", "和平精英")
                .replace("金产产", "金铲铲")
                .replace("金蝉蝉", "金铲铲")
                .replace("金铲产", "金铲铲")
                .replace("王着荣耀", "王者荣耀")
            // Protect Chinese numeric idioms (一五一十, 七七八八, 九九八十一, 三心二意, 十全十美, 一举两得...)
            // before converting structured Mandarin numbers & spoken digit sequences!
            val savedIdioms = ArrayList<String>()
            s = PRESERVED_NUMBER_IDIOMS.replace(s) { m ->
                val idx = savedIdioms.size
                savedIdioms.add(m.value)
                "\uE000$idx\uE001"
            }
            // 1) Structured Mandarin compound numbers ("五千零九十" -> "5090", "四千零九十" -> "4090", "三百二十五" -> "325")
            s = MANDARIN_COMPOUND_NUM_REGEX.replace(s) { m ->
                parseMandarinNumber(m.value)?.toString() ?: m.value
            }
            // 2) Unit-attached natural Mandarin numbers ("五分钟" -> "5分钟", "十五分钟" -> "15分钟", "两小时" -> "2小时", "八点半" -> "8点半")
            s = MANDARIN_UNIT_NUM_REGEX.replace(s) { m ->
                val numPart = m.groupValues[1]
                val unitPart = m.groupValues[2]
                val parsed = parseMandarinNumber(numPart)
                if (parsed != null) "$parsed$unitPart" else m.value
            }
            // 3) Spoken digit sequences (e.g. "五零九零" -> "5090", "五○九○" -> "5090", "一洞洞八六" -> "10086")
            s = SPOKEN_DIGIT_SEQ.replace(s) { m ->
                m.value.map { ch -> SPOKEN_DIGITS[ch] ?: ch }.joinToString("")
            }
            if (savedIdioms.isNotEmpty()) {
                for (idx in savedIdioms.indices) {
                    s = s.replace("\uE000$idx\uE001", savedIdioms[idx])
                }
            }
            // Whisper often hallucinates sign-offs on near-silent clips.
            if (WHISPER_HALLUCINATION.matches(s)) return ""
            return s.trim().trimEnd('。', '.').trim()
        }

        private val SPOKEN_DIGITS = mapOf(
            '零' to '0', '〇' to '0', '○' to '0', '洞' to '0',
            '一' to '1', '幺' to '1',
            '二' to '2', '两' to '2',
            '三' to '3', '四' to '4', '五' to '5',
            '六' to '6', '七' to '7', '八' to '8', '九' to '9',
        )
        private val SPOKEN_DIGIT_SEQ = Regex("""[零〇○洞一幺二两三四五六七八九]{3,15}""")

        private val PRESERVED_NUMBER_IDIOMS = Regex(
            """(?:一五一十|七七八八|九九八十一|三心二意|十全十美|一举两得|三三两两|七上八下|五花八门|七零八落|一清二楚|一心一意|三言两语|三番两次|独一无二|说一不二|乱七八糟|接二连三|不三不四|朝三暮四|丢三落四|横七竖八|四面八方|五湖四海|五颜六色|五光十色|十拿九稳|九死一生|九牛一毛|一干二净|一石二鸟|半斤八两|一模一样|万无一失|百发百中|千篇一律|一言九鼎|一分为二|一箭双雕|一千零一夜)""",
        )

        private val MANDARIN_COMPOUND_NUM_REGEX = Regex(
            """[一二两三四五六七八九][千百][零〇○一二两三四五六七八九十百]*""",
        )

        private val MANDARIN_UNIT_NUM_REGEX = Regex(
            """([一二两三四五六七八九]?十[一二三四五六七八九]?|[一二两三四五六七八九])(分钟|分(?=后|之后|的?(?:闹钟|倒计时|提醒))|小时|个小时|秒钟|秒|毫秒|点(?=钟|半|整|一刻|[零一二三四五六七八九十0-9]+分)|千瓦|公里|千米|厘米|毫米|公斤|摄氏度|GB|MB|KB|TB|Hz|%|折)""",
            RegexOption.IGNORE_CASE,
        )

        internal fun parseMandarinNumber(raw: String): Int? {
            if (raw.isEmpty()) return null
            var total = 0
            var currentDigit = -1
            var lastUnit = 0
            var sawZero = false
            for (ch in raw) {
                when (ch) {
                    '零', '〇', '○', '洞' -> {
                        sawZero = true
                        currentDigit = -1
                    }
                    '一', '幺' -> currentDigit = 1
                    '二', '两' -> currentDigit = 2
                    '三' -> currentDigit = 3
                    '四' -> currentDigit = 4
                    '五' -> currentDigit = 5
                    '六' -> currentDigit = 6
                    '七' -> currentDigit = 7
                    '八' -> currentDigit = 8
                    '九' -> currentDigit = 9
                    '十' -> {
                        val d = if (currentDigit >= 0) currentDigit else 1
                        total += d * 10
                        currentDigit = -1
                        lastUnit = 10
                        sawZero = false
                    }
                    '百' -> {
                        val d = if (currentDigit >= 0) currentDigit else return null
                        total += d * 100
                        currentDigit = -1
                        lastUnit = 100
                        sawZero = false
                    }
                    '千' -> {
                        val d = if (currentDigit >= 0) currentDigit else return null
                        total += d * 1000
                        currentDigit = -1
                        lastUnit = 1000
                        sawZero = false
                    }
                    else -> return null
                }
            }
            if (currentDigit >= 0) {
                total += if (!sawZero && lastUnit >= 100) currentDigit * (lastUnit / 10) else currentDigit
            }
            return total
        }

        private val WHISPER_HALLUCINATION = Regex(
            """^(?:谢谢(?:大家)?(?:观看|收看|收听)?[。！!]?|请不吝点赞.*|字幕(?:由|提供).*|Thank you(?: for watching)?[.!]?|you)$""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Detects loudspeaker tail-echo self-trigger right after TTS playback stops:
         * rejects long (>= 8 normalized chars) verbatim tails of Sol's own last spoken reply
         * captured within [TTS_ECHO_WINDOW_MS] of TTS ending, while never blocking short user commands.
         */
        internal fun isLikelyTtsEcho(utterance: String, lastAiText: String, msSinceTtsEnd: Long): Boolean {
            if (msSinceTtsEnd !in 0L..TTS_ECHO_WINDOW_MS) return false
            val u = utterance.replace(Regex("""[\s，,。！!？?；;：:、“”"'「」]"""), "")
            val ai = lastAiText.replace(Regex("""[\s，,。！!？?；;：:、“”"'「」]"""), "")
            if (u.length < 8 || ai.length < 8) return false
            val tailWindow = ai.takeLast(minOf(ai.length, maxOf(24, u.length + 8)))
            return tailWindow.contains(u, ignoreCase = true)
        }

        internal fun sanitizeForSpeech(raw: String, maxChars: Int = 180): String = raw
            .replace(Regex("""```[\s\S]*?```"""), "，详细内容已显示在屏幕上。")
            .replace(Regex("""https?://\S+"""), "")
            .replace(Regex("""[*#`_>\[\]()⚡⚔🧬👁🔊🔇✓✕⚠✦▶⟳🧭•]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(maxChars)

        /**
         * Compresses verbose agent task summaries into a natural spoken Chinese conclusion
         * (<= 68 chars) — zero markdown, zero step logs, zero latencies or package IDs.
         */
        internal fun formatConciseTaskReport(raw: String, verified: Boolean = true, maxChars: Int = 68): String {
            var cleaned = raw
                .replace(Regex("""```[\s\S]*?```"""), "")
                .replace(Regex("""https?://\S+"""), "")
                .replace(Regex("""\b[a-z][a-z0-9_]*(?:\.[a-z0-9_]+){2,}\b""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""[（(][^）)]{0,28}(?:ms|毫秒|秒|元素|步骤|System-0|直达|缓存)[^）)]{0,12}[）)]""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\[[^\]]{1,24}]"""), "")
                .replace(Regex("""^[\s✓✕✗⚡▶⟳🧭•\-*\d.、]+"""), "")
            val lines = cleaned.lineSequence()
                .map { it.trim().replaceFirst(Regex("""^[\s✓✕✗⚡▶⟳🧭•\-*#>\d.、]+"""), "").trim() }
                .filter { it.length >= 2 }
                .toList()
            val candidate = lines.firstOrNull { line ->
                line !in setOf("已完成", "任务已完成", "执行完成", "执行结果", "总结")
            } ?: lines.firstOrNull().orEmpty()
            var spoken = candidate
                .replace(Regex("""[*#`_>⚡⚔🧬👁🔊🔇✓✕⚠✦▶⟳🧭•]"""), " ")
                .replace(Regex("""\s+"""), " ")
                .trim()
            if (spoken.isEmpty()) {
                return if (verified) "已处理完成。" else "操作未完成，请看屏幕。"
            }
            // Take only the first complete sentence so voice reports stay brisk and never ramble.
            val firstStop = spoken.indexOfFirst { it == '。' || it == '！' || it == '？' || it == '!' || it == '?' }
            if (firstStop in 4 until maxChars) {
                spoken = spoken.substring(0, firstStop + 1)
            } else if (spoken.length > maxChars) {
                val head = spoken.take(maxChars)
                val softCut = head.indexOfLast { it == '，' || it == ',' || it == '；' || it == ';' || it == ' ' }
                spoken = (if (softCut >= 10) head.substring(0, softCut) else head).trimEnd('，', ',', '；', ';', '：', ':') + "。"
            }
            return spoken
        }
    }
}
