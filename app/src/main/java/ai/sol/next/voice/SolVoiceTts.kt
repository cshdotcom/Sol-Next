/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-JVM atomic state gate that coordinates concurrent `speak()` calls against async TTS engine
 * initialization so an utterance queued during `INITIALIZING` can NEVER be orphaned after `onInit()`.
 */
internal class TtsInitGate {
    enum class State { IDLE, INITIALIZING, READY, UNAVAILABLE }

    sealed interface SpeakDecision {
        data class StartWarmUp(val stalePendingDone: (() -> Unit)?) : SpeakDecision
        data class Queued(val stalePendingDone: (() -> Unit)?) : SpeakDecision
        data object SpeakSystem : SpeakDecision
        data object SpeakCloud : SpeakDecision
    }

    private val lock = Any()
    private var state = State.IDLE
    private var pending: Pair<String, () -> Unit>? = null

    val currentState: State get() = synchronized(lock) { state }

    /** Transitions IDLE -> INITIALIZING; returns true only for the caller that should construct TTS. */
    fun beginWarmUp(): Boolean = synchronized(lock) {
        if (state != State.IDLE) return false
        state = State.INITIALIZING
        true
    }

    /** Atomically checks state and enqueues [text]/[onDone] when not yet ready. */
    fun enqueueOrDispatch(text: String, onDone: () -> Unit): SpeakDecision = synchronized(lock) {
        when (state) {
            State.IDLE -> {
                val stale = pending?.second
                pending = text to onDone
                state = State.INITIALIZING
                SpeakDecision.StartWarmUp(stale)
            }
            State.INITIALIZING -> {
                val stale = pending?.second
                pending = text to onDone
                SpeakDecision.Queued(stale)
            }
            State.READY -> SpeakDecision.SpeakSystem
            State.UNAVAILABLE -> SpeakDecision.SpeakCloud
        }
    }

    /** Completes initialization atomically and returns any pending utterance to dispatch immediately. */
    fun completeInit(ready: Boolean): Pair<String, () -> Unit>? = synchronized(lock) {
        if (state != State.INITIALIZING) return null
        state = if (ready) State.READY else State.UNAVAILABLE
        pending.also { pending = null }
    }

    fun takePending(): Pair<String, () -> Unit>? = synchronized(lock) {
        pending.also { pending = null }
    }

    fun reset(): Pair<String, () -> Unit>? = synchronized(lock) {
        state = State.IDLE
        pending.also { pending = null }
    }
}

/**
 * Zero-model-weight, sub-200ms Voice TTS engine:
 * - **Default mode**: Android built-in `android.speech.tts.TextToSpeech` with smart sentence-chunked
 *   streaming (`。！？；\n`, `QUEUE_ADD`), automatic best local ZH/EN neural system voice selection,
 *   and user-configurable speech rate & pitch.
 * - **Optional BYOK Cloud TTS** (`cloudTtsEnabled == true` in [SolRealtimeVoicePrefs]):
 *   Fetches MP3/WAV/PCM audio from `/v1/audio/speech` (`OPENAI_COMPAT_TTS` / `DOUBAO_TTS`) and plays
 *   via `MediaPlayer` / `AudioTrack`, with automatic seamless fallback to Android built-in `TextToSpeech`
 *   on any network, auth, or decoding failure.
 * - **Guaranteed completion callbacks**: Always fires `onDone` exactly once on the main thread so
 *   continuous duplex mode re-arms the mic cleanly with zero deadlocks.
 */
class SolVoiceTts(
    context: Context,
    private val cloudSynth: (String) -> ByteArray? = { null },
    @Suppress("UNUSED_PARAMETER") localNeuralTts: SolLocalNeuralTts? = null,
) {
    private val appContext = context.applicationContext
    private val audioManager: AudioManager? = appContext.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val gate = TtsInitGate()
    private val focusLock = Any()
    private val mediaLock = Any()
    private val streamLock = Any()

    private val cloudExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sol-voice-cloud-tts").apply { isDaemon = true }
    }
    private val cloudScope = CoroutineScope(SupervisorJob() + cloudExecutor.asCoroutineDispatcher())

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var chineseLocaleAvailable = false
    @Volatile private var cloudJob: Job? = null
    @Volatile private var cloudTrack: AudioTrack? = null
    @Volatile private var cloudPlayer: MediaPlayer? = null
    @Volatile private var streamChannel: Channel<String>? = null
    @Volatile private var isShutdown = false

    private val playbackGen = AtomicInteger(0)
    private var duckFocusRequest: AudioFocusRequest? = null
    private val callbacks = ConcurrentHashMap<String, () -> Unit>()
    private val watchdogRunnables = ConcurrentHashMap<String, Runnable>()

    // System-TTS sentence streaming session state (guarded by streamLock)
    private var activeSystemStream: SystemStreamSession? = null

    internal class SystemStreamSession(
        val gen: Int,
        val onAllDone: () -> Unit,
    ) {
        val pendingClauses = ArrayDeque<String>()
        val inFlightIds = LinkedHashSet<String>()
        var startedAny = false
        var finished = false
        var completed = false
    }

    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    val isSystemEngineAvailable: Boolean get() = gate.currentState == TtsInitGate.State.READY

    private fun realtimeVoiceConfig(): SolRealtimeVoiceConfig? =
        runCatching { (appContext as? ai.sol.next.SolNextApp)?.realtimeVoicePrefs?.state?.value }.getOrNull()

    private fun activeVoiceSid(): Int = SolLocalNeuralTts.resolvePreferredSid(appContext)

    private fun isOptionalCloudTtsActive(): Boolean {
        val cfg = realtimeVoiceConfig() ?: return false
        return cfg.hasCloudTtsConfigured
    }

    /** Starts async Android built-in `TextToSpeech` binding early so first sentence speaks in < 200ms. */
    fun warmUp() {
        if (gate.beginWarmUp()) beginEngineBind()
    }

    private fun beginEngineBind() {
        main.post {
            runCatching {
                tts = TextToSpeech(appContext) { status -> main.post { onInit(status) } }
            }.onFailure {
                Log.w(TAG, "TextToSpeech construction failed: ${it.message}")
                onInit(TextToSpeech.ERROR)
            }
        }
        // Some OEM ROMs never invoke OnInitListener when no TTS engine is installed: fail cleanly after 5 s.
        main.postDelayed({
            if (gate.currentState == TtsInitGate.State.INITIALIZING) onInit(TextToSpeech.ERROR)
        }, INIT_TIMEOUT_MS)
    }

    private fun onInit(status: Int) {
        if (gate.currentState != TtsInitGate.State.INITIALIZING) return
        val engine = tts
        var usable = false
        var hasChinese = false
        if (status == TextToSpeech.SUCCESS && engine != null) {
            runCatching {
                engine.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                val zhCn = engine.setLanguage(Locale.SIMPLIFIED_CHINESE)
                val zh = if (isLanguageUsable(zhCn)) zhCn else engine.setLanguage(Locale.CHINESE)
                val def = if (isLanguageUsable(zh)) zh else engine.setLanguage(Locale.getDefault())
                val support = evaluateLocaleSupport(zhCn, zh, def)
                usable = support.usable
                hasChinese = support.hasChinese
                if (usable) {
                    applyVoicePreferences(engine, preferEnglish = !hasChinese, sidOverride = SolLocalNeuralTts.USE_PREFERRED_SID)
                    engine.setOnUtteranceProgressListener(progressListener)
                }
            }.onFailure {
                Log.w(TAG, "TTS locale configuration failed: ${it.message}")
                usable = false
            }
        }
        if (!usable) {
            runCatching { engine?.shutdown() }
            tts = null
        }
        chineseLocaleAvailable = hasChinese
        val queued = gate.completeInit(ready = usable)
        if (usable) {
            flushBufferedSystemStream()
        } else {
            failBufferedSystemStream()
        }
        queued?.let { (text, done) ->
            if (usable) dispatchSystemOrCloud(text, done) else speakWithCloud(text, done, fallbackToSystem = false)
        }
    }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            _speaking.value = true
        }

        override fun onDone(utteranceId: String?) = finish(utteranceId)

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = finish(utteranceId)

        override fun onError(utteranceId: String?, errorCode: Int) = finish(utteranceId)

        override fun onStop(utteranceId: String?, interrupted: Boolean) = finish(utteranceId)
    }

    private fun finish(utteranceId: String?) {
        utteranceId?.let { id ->
            watchdogRunnables.remove(id)?.let { main.removeCallbacks(it) }
        }
        val cb = utteranceId?.let { callbacks.remove(it) }
        val streamDone = if (utteranceId != null) onSystemStreamUtteranceFinished(utteranceId) else null
        if (callbacks.isEmpty() && cloudJob?.isActive != true && !hasActiveSystemStreamInFlight()) {
            _speaking.value = false
            abandonDuckFocus()
        }
        cb?.let { main.post(it) }
        streamDone?.let { main.post(it) }
    }

    private fun hasActiveSystemStreamInFlight(): Boolean = synchronized(streamLock) {
        val s = activeSystemStream ?: return@synchronized false
        !s.completed && (s.inFlightIds.isNotEmpty() || s.pendingClauses.isNotEmpty())
    }

    private fun onSystemStreamUtteranceFinished(utteranceId: String): (() -> Unit)? = synchronized(streamLock) {
        val s = activeSystemStream ?: return@synchronized null
        if (!s.inFlightIds.remove(utteranceId)) return@synchronized null
        if (s.finished && s.inFlightIds.isEmpty() && s.pendingClauses.isEmpty() && !s.completed) {
            s.completed = true
            activeSystemStream = null
            s.onAllDone
        } else {
            null
        }
    }

    private fun cancelSystemSpeechCallbacks() {
        runCatching { tts?.stop() }
        val streamCb = synchronized(streamLock) {
            val s = activeSystemStream
            activeSystemStream = null
            if (s != null && !s.completed) {
                s.completed = true
                s.pendingClauses.clear()
                s.inFlightIds.clear()
                s.onAllDone
            } else null
        }
        val ids = callbacks.keys.toList()
        ids.forEach { id ->
            watchdogRunnables.remove(id)?.let { main.removeCallbacks(it) }
            callbacks.remove(id)?.let { main.post(it) }
        }
        streamCb?.let { main.post(it) }
    }

    /**
     * Speaks [rawText] on the loudspeaker or connected headset; [onDone] fires exactly once on the main thread.
     *
     * Priority:
     * 1. **Optional BYOK Cloud TTS** (ONLY when user explicitly enabled `cloudTtsEnabled = true` with valid key) ->
     *    fetches `/v1/audio/speech` and plays via `MediaPlayer`/`AudioTrack`, with automatic seamless fallback to system TTS.
     * 2. **Android Built-In `TextToSpeech` (Default)** -> smart local ZH/EN neural voice selection +
     *    sentence-chunked `QUEUE_ADD` streaming (`。！？；\n`) for `< 200ms` first-sentence latency & zero model bloat!
     */
    fun speak(rawText: String, onDone: () -> Unit = {}) {
        val text = sanitize(rawText)
        val once = onceOnMain(onDone)
        if (isShutdown || text.isEmpty()) {
            once()
            return
        }
        SolLocalNeuralTts.stopActivePreview()
        if (isOptionalCloudTtsActive()) {
            speakWithCloud(text, once, fallbackToSystem = true)
            return
        }
        enqueueSystemSpeech(text, once, allowCloudFallback = true)
    }

    /**
     * Plays a crisp short audition phrase for voice preset [sid] (`3` 自然女声 / `5` 温柔女声 / `58` 沉稳男声 / `1` 英文 Sol)
     * via Android Built-In `TextToSpeech` (or optional BYOK Cloud TTS if enabled), mutually exclusive across
     * [SolVoiceTts] and [ai.sol.next.os.SolVoiceSpeaker].
     */
    fun previewVoice(sid: Int, onDone: () -> Unit = {}) {
        val once = onceOnMain(onDone)
        if (isShutdown) {
            once()
            return
        }
        val targetSid = SolLocalNeuralTts.normalizeVoiceSid(sid)
        val sample = SolLocalNeuralTts.previewSampleText(targetSid)
        val preferEnglish = SolLocalNeuralTts.isEnglishVoiceSid(targetSid)
        cancelSystemSpeechCallbacks()
        stopCloud()
        val gen = playbackGen.incrementAndGet()
        val slotStopper: () -> Unit = {
            if (playbackGen.get() == gen) stop()
        }
        SolLocalNeuralTts.claimPreviewSlot(slotStopper)
        val wrappedDone: () -> Unit = {
            SolLocalNeuralTts.releasePreviewSlot(slotStopper)
            once()
        }
        if (isOptionalCloudTtsActive()) {
            speakWithCloud(sample, wrappedDone, fallbackToSystem = true, sidOverride = targetSid)
            return
        }
        if (gate.currentState == TtsInitGate.State.READY && tts != null) {
            speakWithSystemEngine(sample, wrappedDone, preferEnglishOverride = preferEnglish, sidOverride = targetSid)
        } else {
            enqueueSystemSpeech(sample, wrappedDone, allowCloudFallback = false)
        }
    }

    private fun enqueueSystemSpeech(text: String, once: () -> Unit, allowCloudFallback: Boolean) {
        when (val decision = gate.enqueueOrDispatch(text, once)) {
            is TtsInitGate.SpeakDecision.StartWarmUp -> {
                decision.stalePendingDone?.invoke()
                beginEngineBind()
            }
            is TtsInitGate.SpeakDecision.Queued -> {
                decision.stalePendingDone?.invoke()
            }
            TtsInitGate.SpeakDecision.SpeakSystem -> dispatchSystemOrCloud(text, once)
            TtsInitGate.SpeakDecision.SpeakCloud -> {
                if (allowCloudFallback) speakWithCloud(text, once, fallbackToSystem = false) else once()
            }
        }
    }

    private fun dispatchSystemOrCloud(text: String, onDone: () -> Unit) {
        val needsChinese = text.any { it in '\u4E00'..'\u9FFF' }
        if (needsChinese && !chineseLocaleAvailable) {
            speakWithCloud(text, onDone, fallbackToSystem = true)
        } else {
            speakWithSystemEngine(text, onDone)
        }
    }

    private fun applyVoicePreferences(
        engine: TextToSpeech,
        preferEnglish: Boolean,
        sidOverride: Int = SolLocalNeuralTts.USE_PREFERRED_SID,
    ) {
        val cfg = realtimeVoiceConfig()
        val baseRate = (cfg?.ttsSpeechRate ?: SolRealtimeVoiceConfig.DEFAULT_TTS_SPEECH_RATE).coerceIn(0.6f, 1.8f)
        val basePitch = (cfg?.ttsPitch ?: SolRealtimeVoiceConfig.DEFAULT_TTS_PITCH).coerceIn(0.6f, 1.6f)
        val effectiveSid = if (sidOverride >= 0) SolLocalNeuralTts.normalizeVoiceSid(sidOverride) else activeVoiceSid()

        // Apply subtle cadence differentiation for the 4 timbre presets so system voices feel responsive & tailored
        val (rateAdj, pitchAdj) = when (effectiveSid) {
            SolLocalNeuralTts.SID_ZH_FEMALE_WARM -> 0.96f to 1.04f
            SolLocalNeuralTts.SID_ZH_MALE_CALM -> 1.04f to 0.88f
            SolLocalNeuralTts.SID_EN_SOL -> 1.02f to 1.00f
            else -> 1.00f to 1.00f
        }
        runCatching { engine.setSpeechRate((baseRate * rateAdj).coerceIn(0.6f, 1.8f)) }
        runCatching { engine.setPitch((basePitch * pitchAdj).coerceIn(0.6f, 1.6f)) }

        val targetLocale = if (preferEnglish) {
            Locale.US
        } else {
            Locale.SIMPLIFIED_CHINESE
        }
        val bestVoice = selectBestLocalVoice(engine, preferEnglish = preferEnglish, preferMale = effectiveSid == SolLocalNeuralTts.SID_ZH_MALE_CALM)
        if (bestVoice != null) {
            val rc = runCatching { engine.setVoice(bestVoice) }.getOrDefault(TextToSpeech.ERROR)
            if (rc == TextToSpeech.SUCCESS) return
        }
        runCatching {
            val rc = engine.setLanguage(targetLocale)
            if (!isLanguageUsable(rc)) {
                engine.setLanguage(if (preferEnglish) Locale.ENGLISH else Locale.CHINESE)
            }
        }
    }

    private fun speakWithSystemEngine(
        text: String,
        onDone: () -> Unit,
        preferEnglishOverride: Boolean? = null,
        sidOverride: Int = SolLocalNeuralTts.USE_PREFERRED_SID,
    ) {
        if (isShutdown) {
            onDone()
            return
        }
        val engine = tts ?: return speakWithCloud(text, onDone, fallbackToSystem = false)
        stopCloud()
        cancelSystemSpeechCallbacks()
        acquireDuckFocus()

        val hasCjk = text.any { it in '\u4E00'..'\u9FFF' }
        val preferEnglish = preferEnglishOverride ?: (!hasCjk && SolLocalNeuralTts.isEnglishVoiceSid(activeVoiceSid()))
        applyVoicePreferences(engine, preferEnglish = preferEnglish, sidOverride = sidOverride)

        val sentences = splitIntoSentences(text).ifEmpty { listOf(text) }
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1f) }

        var queuedAny = false
        for (i in sentences.indices) {
            val sentence = sentences[i]
            val isFirst = i == 0
            val isLast = i == sentences.lastIndex
            val id = "sol_voice_${System.nanoTime()}_$i"
            if (isLast) {
                callbacks[id] = onDone
            }
            val mode = if (isFirst) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val rc = runCatching { engine.speak(sentence, mode, params, id) }.getOrDefault(TextToSpeech.ERROR)
            if (rc != TextToSpeech.SUCCESS) {
                callbacks.remove(id)
                if (!queuedAny) {
                    speakWithCloud(text, onDone, fallbackToSystem = false)
                    return
                }
                if (isLast) {
                    onDone()
                    return
                }
            } else {
                queuedAny = true
                if (isLast) {
                    val watchdog = Runnable { if (callbacks.containsKey(id)) finish(id) }
                    watchdogRunnables[id] = watchdog
                    main.postDelayed(watchdog, estimateMaxSpeechMs(text))
                }
            }
        }
        if (queuedAny) {
            _speaking.value = true
        } else {
            onDone()
        }
    }

    private fun speakWithCloud(
        text: String,
        onDone: () -> Unit,
        fallbackToSystem: Boolean = false,
        sidOverride: Int = SolLocalNeuralTts.USE_PREFERRED_SID,
    ) {
        if (isShutdown) {
            onDone()
            return
        }
        cancelSystemSpeechCallbacks()
        stopCloud()
        val gen = playbackGen.incrementAndGet()
        _speaking.value = true
        cloudJob = cloudScope.launch {
            var handedOffToSystem = false
            try {
                val playedCloud = playByokOrLegacyCloudTts(text, gen)
                if (!playedCloud && playbackGen.get() == gen && !isShutdown && fallbackToSystem) {
                    handedOffToSystem = true
                    val preferEn = if (sidOverride >= 0) SolLocalNeuralTts.isEnglishVoiceSid(sidOverride) else null
                    main.post {
                        if (playbackGen.get() == gen && !isShutdown) {
                            if (tts != null) {
                                speakWithSystemEngine(text, onDone, preferEnglishOverride = preferEn, sidOverride = sidOverride)
                            } else {
                                enqueueSystemSpeech(text, onDone, allowCloudFallback = false)
                            }
                        } else {
                            onDone()
                        }
                    }
                }
            } catch (_: CancellationException) {
            } finally {
                if (!handedOffToSystem) {
                    if (callbacks.isEmpty() && playbackGen.get() == gen) {
                        _speaking.value = false
                        abandonDuckFocus()
                    }
                    onDone()
                }
            }
        }
    }

    /**
     * Tries optional BYOK Cloud TTS (`/v1/audio/speech` MP3/WAV -> `MediaPlayer`) if enabled,
     * otherwise tries legacy `cloudSynth` PCM24k callback (for ROMs without system TTS).
     */
    private suspend fun playByokOrLegacyCloudTts(text: String, gen: Int): Boolean {
        val cfg = realtimeVoiceConfig()
        if (cfg != null && cfg.hasCloudTtsConfigured) {
            val encoded = runCatching { fetchByokCloudTtsAudio(text, cfg) }.getOrNull()
            if (!currentCoroutineContext().isActive || playbackGen.get() != gen) return false
            if (encoded != null && encoded.isNotEmpty()) {
                acquireDuckFocus()
                val ok = playEncodedAudio(encoded, gen)
                if (ok) return true
            }
        }
        val legacyPcm = runCatching { cloudSynth(text) }.getOrNull()
        if (!currentCoroutineContext().isActive || playbackGen.get() != gen) return false
        if (legacyPcm != null && legacyPcm.size >= 2) {
            acquireDuckFocus()
            playPcm24k(legacyPcm, gen)
            return true
        }
        return false
    }

    /** Fetches MP3/WAV audio from user-configured BYOK `/v1/audio/speech` endpoint. */
    private fun fetchByokCloudTtsAudio(text: String, cfg: SolRealtimeVoiceConfig): ByteArray? {
        val url = buildCloudTtsSpeechUrl(cfg.cloudTtsBaseUrl)
        if (!SolCloudAsrClient.isAllowedAsrUrl(url)) return null
        val key = cfg.cloudTtsApiKey.trim()
        if (key.isEmpty()) return null
        val payload = buildCloudTtsRequestJson(
            model = cfg.cloudTtsModel,
            voice = cfg.cloudTtsVoice,
            input = text.take(400),
            responseFormat = "mp3",
        )
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $key")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return runCatching {
            SolCloudAsrClient.sharedVoiceHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "BYOK Cloud TTS HTTP ${resp.code} -> falling back to system TTS")
                    return null
                }
                resp.body?.bytes()?.takeIf { it.size >= 64 }
            }
        }.onFailure { err ->
            Log.w(TAG, "BYOK Cloud TTS network error (${err.message}) -> falling back to system TTS")
        }.getOrNull()
    }

    /** Plays MP3/WAV bytes in-memory via Android `MediaPlayer` + `MediaDataSource` with instant `stop()` support. */
    private suspend fun playEncodedAudio(audioBytes: ByteArray, gen: Int): Boolean {
        val done = CompletableDeferred<Boolean>()
        var mp: MediaPlayer? = null
        try {
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                setDataSource(ByteArrayMediaDataSource(audioBytes))
                setOnCompletionListener { done.complete(true) }
                setOnErrorListener { _, _, _ ->
                    done.complete(false)
                    true
                }
                prepare()
            }
            synchronized(mediaLock) {
                if (playbackGen.get() != gen) {
                    runCatching { player.release() }
                    return false
                }
                mp = player
                cloudPlayer = player
            }
            player.start()
            return done.await()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "MediaPlayer cloud TTS playback failed: ${t.message}")
            return false
        } finally {
            val toRelease = mp
            if (toRelease != null) {
                synchronized(mediaLock) {
                    if (cloudPlayer === toRelease) cloudPlayer = null
                    runCatching { if (toRelease.isPlaying) toRelease.stop() }
                    runCatching { toRelease.release() }
                }
            }
        }
    }

    private suspend fun playPcm24k(pcm: ByteArray, gen: Int) {
        val minBuf = AudioTrack.getMinBufferSize(24_000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(9_600)
        val track = createSpeechAudioTrack(24_000, minBuf * 2) ?: return
        synchronized(mediaLock) {
            if (playbackGen.get() != gen) {
                runCatching { track.release() }
                return
            }
            cloudTrack = track
        }
        try {
            track.play()
            var off = 0
            while (off < pcm.size && playbackGen.get() == gen && currentCoroutineContext().isActive) {
                val n = track.write(pcm, off, minOf(4_800, pcm.size - off))
                if (n <= 0) break
                off += n
            }
            if (playbackGen.get() == gen) {
                val tailMs = (minBuf * 1000L) / (24_000 * 2)
                delay(tailMs.coerceIn(80L, 600L))
            }
        } finally {
            synchronized(mediaLock) {
                if (cloudTrack === track) cloudTrack = null
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        }
    }

    /** Creates a speech AudioTrack routed to loudspeaker whenever no wired/BT/USB headset is attached. */
    private fun createSpeechAudioTrack(sampleRate: Int, bufferBytes: Int): AudioTrack? {
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return null
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track.release() }
            return null
        }
        runCatching {
            val hasHeadset = ai.sol.next.os.SolAudioDeviceDetector.isHeadsetOrCarBluetoothConnected(appContext)
            if (!hasHeadset) {
                val outputs = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.toList().orEmpty()
                outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let { speaker ->
                    track.setPreferredDevice(speaker)
                }
            }
        }
        return track
    }

    /**
     * Starts a zero-gap real-time sentence/clause-streaming TTS session so playback begins on Clause 1
     * while the LLM is still streaming tokens (`< 200ms` first-sentence latency)!
     *
     * - Default mode: streams clauses directly into Android built-in `TextToSpeech` via `QUEUE_FLUSH` (clause 1)
     *   and `QUEUE_ADD` (clauses 2..N).
     * - Optional BYOK Cloud TTS mode: streams via `/v1/audio/speech` with seamless automatic fallback to system TTS.
     */
    fun startStreamingSession(onAllDone: () -> Unit): StreamHandle {
        SolLocalNeuralTts.stopActivePreview()
        cancelSystemSpeechCallbacks()
        stopCloud()
        val gen = playbackGen.incrementAndGet()
        val onceDone = onceOnMain(onAllDone)
        if (isShutdown) {
            onceDone()
            return StreamHandle(channel = null, systemSession = null, gen = gen)
        }

        // Optional BYOK Cloud TTS streaming path (with automatic fallback to system TTS per clause)
        if (isOptionalCloudTtsActive()) {
            val ch = Channel<String>(capacity = Channel.UNLIMITED)
            streamChannel = ch
            _speaking.value = true
            cloudJob = cloudScope.launch {
                try {
                    for (rawClause in ch) {
                        if (!isActive || playbackGen.get() != gen) break
                        val clause = sanitize(rawClause)
                        if (clause.isEmpty()) continue
                        val cloudOk = playByokOrLegacyCloudTts(clause, gen)
                        if (!cloudOk && isActive && playbackGen.get() == gen) {
                            // Automatic seamless fallback to Android built-in TextToSpeech for this clause!
                            speakClauseBlockingViaSystemTts(clause, gen)
                        }
                    }
                } catch (_: CancellationException) {
                } finally {
                    if (streamChannel === ch) streamChannel = null
                    ch.close()
                    if (callbacks.isEmpty() && playbackGen.get() == gen) {
                        _speaking.value = false
                        abandonDuckFocus()
                    }
                    onceDone()
                }
            }
            return StreamHandle(channel = ch, systemSession = null, gen = gen)
        }

        // Default Mode: Direct Android built-in TextToSpeech sentence-chunked streaming (QUEUE_ADD)
        val sysSession = SystemStreamSession(gen = gen, onAllDone = onceDone)
        synchronized(streamLock) {
            activeSystemStream = sysSession
        }
        if (gate.currentState == TtsInitGate.State.IDLE && gate.beginWarmUp()) {
            beginEngineBind()
        }
        return StreamHandle(channel = null, systemSession = sysSession, gen = gen)
    }

    private suspend fun speakClauseBlockingViaSystemTts(clause: String, gen: Int) {
        val done = CompletableDeferred<Unit>()
        main.post {
            if (playbackGen.get() != gen || isShutdown) {
                done.complete(Unit)
                return@post
            }
            if (gate.currentState == TtsInitGate.State.READY && tts != null) {
                speakWithSystemEngine(clause, onDone = { done.complete(Unit) })
            } else {
                enqueueSystemSpeech(clause, once = { done.complete(Unit) }, allowCloudFallback = false)
            }
        }
        done.await()
    }

    private fun enqueueSystemStreamClause(session: SystemStreamSession, clause: String): Boolean {
        val shouldDispatchNow: Boolean
        synchronized(streamLock) {
            if (activeSystemStream !== session || session.completed || playbackGen.get() != session.gen) return false
            if (gate.currentState == TtsInitGate.State.UNAVAILABLE) return false
            if (gate.currentState != TtsInitGate.State.READY || tts == null) {
                session.pendingClauses.addLast(clause)
                if (gate.currentState == TtsInitGate.State.IDLE && gate.beginWarmUp()) {
                    beginEngineBind()
                }
                return true
            }
            shouldDispatchNow = true
        }
        if (shouldDispatchNow) {
            dispatchSingleSystemStreamClause(session, clause)
        }
        return true
    }

    private fun dispatchSingleSystemStreamClause(session: SystemStreamSession, clause: String) {
        val engine = tts ?: return
        val sentences = splitIntoSentences(clause).ifEmpty { listOf(clause) }
        for (sentence in sentences) {
            val isFirstInSession: Boolean
            val id = "sol_stream_${System.nanoTime()}_${session.gen}"
            synchronized(streamLock) {
                if (activeSystemStream !== session || session.completed || playbackGen.get() != session.gen) return
                isFirstInSession = !session.startedAny
                session.startedAny = true
                session.inFlightIds.add(id)
            }
            if (isFirstInSession) {
                acquireDuckFocus()
                val hasCjk = sentence.any { it in '\u4E00'..'\u9FFF' }
                val preferEnglish = !hasCjk && SolLocalNeuralTts.isEnglishVoiceSid(activeVoiceSid())
                applyVoicePreferences(engine, preferEnglish = preferEnglish)
            }
            val mode = if (isFirstInSession) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1f) }
            val rc = runCatching { engine.speak(sentence, mode, params, id) }.getOrDefault(TextToSpeech.ERROR)
            if (rc == TextToSpeech.SUCCESS) {
                _speaking.value = true
                val watchdog = Runnable { finish(id) }
                watchdogRunnables[id] = watchdog
                main.postDelayed(watchdog, estimateMaxSpeechMs(sentence))
            } else {
                finish(id)
            }
        }
    }

    private fun flushBufferedSystemStream() {
        val toFlush = mutableListOf<String>()
        val session = synchronized(streamLock) {
            val s = activeSystemStream ?: return
            while (s.pendingClauses.isNotEmpty()) {
                toFlush.add(s.pendingClauses.removeFirst())
            }
            s
        }
        for (clause in toFlush) {
            dispatchSingleSystemStreamClause(session, clause)
        }
        checkCompleteSystemStream(session)
    }

    private fun failBufferedSystemStream() {
        val cb = synchronized(streamLock) {
            val s = activeSystemStream ?: return
            activeSystemStream = null
            s.pendingClauses.clear()
            s.inFlightIds.clear()
            if (!s.completed) {
                s.completed = true
                s.onAllDone
            } else null
        }
        cb?.let { main.post(it) }
    }

    private fun checkCompleteSystemStream(session: SystemStreamSession) {
        val cb = synchronized(streamLock) {
            if (activeSystemStream !== session || session.completed) return
            if (session.finished && session.inFlightIds.isEmpty() && session.pendingClauses.isEmpty()) {
                session.completed = true
                activeSystemStream = null
                session.onAllDone
            } else null
        }
        if (cb != null) {
            if (callbacks.isEmpty() && cloudJob?.isActive != true) {
                _speaking.value = false
                abandonDuckFocus()
            }
            main.post(cb)
        }
    }

    inner class StreamHandle internal constructor(
        private val channel: Channel<String>?,
        private val systemSession: SystemStreamSession?,
        private val gen: Int,
    ) {
        fun enqueue(clause: String): Boolean {
            if (playbackGen.get() != gen) return false
            val clean = sanitize(clause)
            if (clean.isEmpty()) return false
            if (channel != null) {
                return channel.trySend(clean).isSuccess
            }
            if (systemSession != null) {
                return enqueueSystemStreamClause(systemSession, clean)
            }
            return false
        }

        fun finish() {
            channel?.close()
            if (systemSession != null) {
                synchronized(streamLock) {
                    if (activeSystemStream === systemSession) {
                        systemSession.finished = true
                    }
                }
                checkCompleteSystemStream(systemSession)
            }
        }
    }

    private fun stopCloud() {
        playbackGen.incrementAndGet()
        streamChannel?.close()
        streamChannel = null
        cloudJob?.cancel()
        cloudJob = null
        synchronized(mediaLock) {
            cloudPlayer?.let { p ->
                runCatching { if (p.isPlaying) p.stop() }
                runCatching { p.release() }
            }
            cloudPlayer = null
            cloudTrack?.let { track ->
                runCatching {
                    track.pause()
                    track.flush()
                    track.stop()
                }
            }
        }
    }

    private fun acquireDuckFocus() {
        synchronized(focusLock) {
            val mgr = audioManager ?: return
            if (duckFocusRequest != null) return
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAcceptsDelayedFocusGain(false)
                .build()
            val rc = runCatching { mgr.requestAudioFocus(req) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            if (rc == AudioManager.AUDIOFOCUS_REQUEST_GRANTED || rc == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
                duckFocusRequest = req
            }
        }
    }

    private fun abandonDuckFocus() {
        synchronized(focusLock) {
            val req = duckFocusRequest ?: return
            duckFocusRequest = null
            runCatching { audioManager?.abandonAudioFocusRequest(req) }
        }
    }

    /** Instant barge-in: stops speech; pending `onDone` callbacks fire (callers guard with run tokens). */
    fun stop() {
        val queued = gate.takePending()
        queued?.second?.invoke()
        cancelSystemSpeechCallbacks()
        stopCloud()
        _speaking.value = false
        abandonDuckFocus()
    }

    fun shutdown() {
        isShutdown = true
        stop()
        gate.reset()?.second?.invoke()
        runCatching { tts?.shutdown() }
        tts = null
        chineseLocaleAvailable = false
        runCatching { cloudScope.cancel() }
        runCatching { cloudExecutor.shutdownNow() }
    }

    private fun onceOnMain(block: () -> Unit): () -> Unit {
        val fired = AtomicBoolean(false)
        return {
            if (fired.compareAndSet(false, true)) {
                if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
            }
        }
    }

    /** Zero-temp-file in-memory `MediaDataSource` for playing cloud TTS MP3/WAV responses directly. */
    private class ByteArrayMediaDataSource(private val data: ByteArray) : MediaDataSource() {
        override fun getSize(): Long = data.size.toLong()
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position < 0 || position >= data.size) return -1
            val start = position.toInt()
            val available = (data.size - start).coerceAtMost(size)
            if (available <= 0) return -1
            System.arraycopy(data, start, buffer, offset, available)
            return available
        }
        override fun close() = Unit
    }

    internal data class LocaleSupport(val usable: Boolean, val hasChinese: Boolean)

    companion object {
        private const val TAG = "SolVoiceTts"
        private const val INIT_TIMEOUT_MS = 5_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        internal fun isLanguageUsable(code: Int): Boolean =
            code != TextToSpeech.LANG_MISSING_DATA && code != TextToSpeech.LANG_NOT_SUPPORTED && code >= 0

        /** Evaluates whether TTS has usable voice data for Chinese or at least the system default locale. */
        internal fun evaluateLocaleSupport(zhCnResult: Int, zhResult: Int, defaultResult: Int): LocaleSupport {
            val hasZh = isLanguageUsable(zhCnResult) || isLanguageUsable(zhResult)
            val usable = hasZh || isLanguageUsable(defaultResult)
            return LocaleSupport(usable = usable, hasChinese = hasZh)
        }

        /**
         * Selects the highest-quality local offline Android system TTS voice for ZH or EN,
         * preferring `!isNetworkConnectionRequired` (for `< 200ms` latency), high quality, and gender hint.
         */
        internal fun selectBestLocalVoice(
            engine: TextToSpeech,
            preferEnglish: Boolean,
            preferMale: Boolean = false,
        ): Voice? {
            val voices = runCatching { engine.voices?.toList().orEmpty() }.getOrDefault(emptyList())
            if (voices.isEmpty()) return null
            val targetLang = if (preferEnglish) "en" else "zh"
            val candidates = voices.filter { v ->
                v.locale?.language.equals(targetLang, ignoreCase = true)
            }
            if (candidates.isEmpty()) return null
            return candidates.maxByOrNull { v ->
                var score = 0
                if (!v.isNetworkConnectionRequired) score += 1_000
                score += v.quality
                score -= v.latency / 10
                val loc = v.locale
                if (!preferEnglish && loc?.country.equals("CN", ignoreCase = true)) score += 120
                if (preferEnglish && loc?.country.equals("US", ignoreCase = true)) score += 120
                val name = v.name.lowercase(Locale.ROOT)
                if (name.contains("neural") || name.contains("wavenet") || name.contains("hd") || name.contains("local")) {
                    score += 80
                }
                val looksMale = name.contains("male") || name.contains("-m-") || name.endsWith("_m") ||
                    name.contains("yun") || name.contains("xda")
                if (preferMale && looksMale) score += 90
                if (!preferMale && !looksMale) score += 20
                score
            }
        }

        /**
         * Smart sentence-chunked streaming splitter (`。！？；!?\n`) for Android built-in `TextToSpeech` `QUEUE_ADD`:
         * keeps the first chunk concise so audio begins in `< 200ms`, while preserving full natural intonation.
         */
        internal fun splitIntoSentences(text: String): List<String> {
            val raw = text.trim()
            if (raw.isEmpty()) return emptyList()
            val out = mutableListOf<String>()
            val buf = StringBuilder()
            for (idx in raw.indices) {
                val ch = raw[idx]
                buf.append(ch)
                val isHardStop = ch == '。' || ch == '！' || ch == '？' || ch == '；' ||
                    ch == '!' || ch == '?' || ch == ';' || ch == '\n'
                val isFirstSoftStop = out.isEmpty() && (ch == '，' || ch == ',') && buf.length >= 12
                if (isHardStop || isFirstSoftStop || buf.length >= 80) {
                    val piece = buf.toString().trim()
                    if (piece.isNotEmpty()) out += piece
                    buf.clear()
                }
            }
            val tail = buf.toString().trim()
            if (tail.isNotEmpty()) out += tail
            return out
        }

        /** Builds canonical OpenAI-compatible `/v1/audio/speech` URL from a base URL or full speech endpoint. */
        internal fun buildCloudTtsSpeechUrl(baseUrl: String): String {
            val clean = baseUrl.trim().trimEnd('/')
            if (clean.endsWith("/audio/speech", ignoreCase = true)) return clean
            val norm = SolCloudAsrClient.normalizeBaseUrl(clean)
            return "$norm/audio/speech"
        }

        internal fun buildCloudTtsRequestJson(
            model: String,
            voice: String,
            input: String,
            responseFormat: String = "mp3",
        ): String = buildJsonObject {
            put("model", model.trim().ifBlank { SolRealtimeVoiceConfig.DEFAULT_CLOUD_TTS_MODEL })
            put("voice", voice.trim().ifBlank { SolRealtimeVoiceConfig.DEFAULT_CLOUD_TTS_VOICE })
            put("input", input)
            put("response_format", responseFormat)
        }.toString()

        /** Upper bound for an utterance (~4 Chinese chars/s + 4 s slack) used as a watchdog. */
        internal fun estimateMaxSpeechMs(text: String): Long = 4_000L + text.length * 260L

        internal fun sanitize(raw: String): String = raw
            .replace(Regex("""```[\s\S]*?```"""), "，详细内容已显示在屏幕上。")
            .replace(Regex("""!?\[([^\]]*)]\([^)]*\)"""), "$1")
            .replace(Regex("""https?://\S+"""), "")
            .replace(Regex("""[*#`_>\[\]()⚡⚔🧬👁🔊🔇✓✕⚠✦•·|~]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(400)
    }
}
