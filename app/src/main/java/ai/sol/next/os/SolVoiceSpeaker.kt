/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.os

import ai.sol.next.voice.SolCloudAsrClient
import ai.sol.next.voice.SolLocalNeuralTts
import ai.sol.next.voice.SolRealtimeVoiceConfig
import ai.sol.next.voice.SolVoiceTts
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Full-Duplex Voice Speaker (`TextToSpeech` default + optional BYOK Cloud TTS, with instant barge-in `stop()`).
 *
 * - **Default mode**: Android built-in `TextToSpeech` with smart local ZH/EN neural system voice selection,
 *   sentence-chunked `QUEUE_ADD` streaming (`< 200 ms` first-sentence latency), and configurable rate/pitch.
 * - **Optional BYOK Cloud TTS**: When `cloudTtsEnabled == true` in `SolRealtimeVoicePrefs`, fetches
 *   MP3/WAV from `/v1/audio/speech` and plays via `MediaPlayer`, automatically falling back to Android
 *   built-in `TextToSpeech` on any network/auth failure!
 * - Zero bundled ONNX models.
 */
class SolVoiceSpeaker(
    context: Context,
    initialEnabled: Boolean = false,
    private val onEnabledChanged: (Boolean) -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val audioManager: AudioManager? = appContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ttsLock = Any()
    private val focusLock = Any()
    private val cloudPlayerLock = Any()
    private val cloudExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sol-speaker-cloud-tts").apply { isDaemon = true }
    }
    private val cloudScope = CoroutineScope(SupervisorJob() + cloudExecutor.asCoroutineDispatcher())

    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    private val _enabled = MutableStateFlow(initialEnabled)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    private val _previewingSid = MutableStateFlow<Int?>(null)
    val previewingSid: StateFlow<Int?> = _previewingSid.asStateFlow()

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var cloudJob: Job? = null
    @Volatile private var cloudPlayer: MediaPlayer? = null
    @Volatile private var isShutdown = false
    private val cloudGen = AtomicInteger(0)
    private val previewTokenGen = AtomicInteger(0)
    private var initStarted = false
    private val bindGeneration = AtomicInteger(0)
    private var duckFocusRequest: AudioFocusRequest? = null

    private data class PendingUtterance(
        val text: String,
        val onDone: (() -> Unit)?,
        val preferEnglish: Boolean = false,
        val sidOverride: Int = SolLocalNeuralTts.USE_PREFERRED_SID,
        val speedOverride: Float? = null,
    )

    /** Utterance queued while Android `TextToSpeech` is still initialising (guarded by [ttsLock]). */
    private var pending: PendingUtterance? = null

    private val doneCallbacks = ConcurrentHashMap<String, () -> Unit>()
    private val watchdogRunnables = ConcurrentHashMap<String, Runnable>()

    init {
        if (initialEnabled) {
            ensureInitialized()
        }
    }

    private fun realtimeVoiceConfig(): SolRealtimeVoiceConfig? =
        runCatching { (appContext as? ai.sol.next.SolNextApp)?.realtimeVoicePrefs?.state?.value }.getOrNull()

    private fun ensureInitialized() {
        val genToStart = synchronized(ttsLock) {
            if (initStarted) -1
            else {
                initStarted = true
                bindGeneration.incrementAndGet()
            }
        }
        if (genToStart >= 0) startTtsBind(genToStart)
    }

    private fun startTtsBind(gen: Int) {
        mainHandler.post {
            if (bindGeneration.get() != gen) return@post
            val created = runCatching {
                TextToSpeech(appContext) { status -> mainHandler.post { onTtsInit(gen, status) } }
            }.getOrNull()
            if (created == null) {
                val stale = synchronized(ttsLock) {
                    if (bindGeneration.get() != gen) return@synchronized null
                    initStarted = false
                    tts = null
                    _ready.value = false
                    pending.also { pending = null }
                }
                stale?.onDone?.let { runCatching { it() } }
                return@post
            }
            val orphaned = synchronized(ttsLock) {
                if (bindGeneration.get() != gen) {
                    true
                } else {
                    tts = created
                    false
                }
            }
            if (orphaned) {
                runCatching { created.shutdown() }
                return@post
            }
            mainHandler.postDelayed({
                if (bindGeneration.get() == gen && !_ready.value) {
                    onTtsInit(gen, TextToSpeech.ERROR)
                }
            }, INIT_TIMEOUT_MS)
        }
    }

    private fun onTtsInit(gen: Int, status: Int) {
        if (bindGeneration.get() != gen) return
        val engine = synchronized(ttsLock) {
            if (bindGeneration.get() != gen || _ready.value) return
            tts
        }
        val usable = status == TextToSpeech.SUCCESS && engine != null && runCatching { configureEngine(engine) }.getOrDefault(false)
        val queued: PendingUtterance?
        synchronized(ttsLock) {
            if (bindGeneration.get() != gen) {
                runCatching { engine?.shutdown() }
                return
            }
            if (usable) {
                _ready.value = true
                queued = pending
                pending = null
            } else {
                initStarted = false
                runCatching { engine?.shutdown() }
                tts = null
                _ready.value = false
                queued = pending
                pending = null
            }
        }
        if (usable) {
            queued?.let { item ->
                speakNow(
                    text = item.text,
                    onDone = item.onDone,
                    preferEnglish = item.preferEnglish,
                    sidOverride = item.sidOverride,
                    speedOverride = item.speedOverride,
                )
            }
        } else {
            queued?.onDone?.let { cb -> runCatching { cb() } }
        }
    }

    private fun configureEngine(engine: TextToSpeech): Boolean {
        val zhCn = engine.setLanguage(Locale.SIMPLIFIED_CHINESE)
        val zh = if (isLanguageUsable(zhCn)) zhCn else engine.setLanguage(Locale.CHINESE)
        val def = if (isLanguageUsable(zh)) zh else engine.setLanguage(Locale.getDefault())
        if (!isLanguageUsable(zhCn) && !isLanguageUsable(zh) && !isLanguageUsable(def)) {
            return false
        }
        engine.setSpeechRate(SolRealtimeVoiceConfig.DEFAULT_TTS_SPEECH_RATE)
        engine.setPitch(SolRealtimeVoiceConfig.DEFAULT_TTS_PITCH)
        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                _speaking.value = true
            }

            override fun onDone(utteranceId: String?) = finish(utteranceId)

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finish(utteranceId)

            override fun onError(utteranceId: String?, errorCode: Int) = finish(utteranceId)

            override fun onStop(utteranceId: String?, interrupted: Boolean) = finish(utteranceId)
        })
        return true
    }

    private fun finish(utteranceId: String?) {
        utteranceId?.let { id ->
            watchdogRunnables.remove(id)?.let { mainHandler.removeCallbacks(it) }
        }
        val cb = utteranceId?.let { doneCallbacks.remove(it) }
        if (doneCallbacks.isEmpty() && cloudJob?.isActive != true) {
            _speaking.value = false
            abandonDuckFocus()
            notifyStopGuard(speaking = false)
        }
        cb?.let { runCatching { it() } }
    }

    private fun notifyStopGuard(speaking: Boolean) {
        val solApp = appContext as? ai.sol.next.SolNextApp ?: return
        runCatching {
            if (speaking) {
                solApp.playbackStopGuard.onBroadcastStarted("voice_speaker", showStopNotification = false)
            } else {
                solApp.playbackStopGuard.onBroadcastStopped("voice_speaker", clearStopNotification = false)
            }
        }
    }

    private fun onceCallback(cb: (() -> Unit)?): (() -> Unit)? {
        if (cb == null) return null
        val fired = AtomicBoolean(false)
        return {
            if (fired.compareAndSet(false, true)) {
                runCatching { cb() }
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        _enabled.value = enabled
        onEnabledChanged(enabled)
        if (enabled) ensureInitialized() else stop()
    }

    fun toggleEnabled(): Boolean {
        val next = !_enabled.value
        setEnabled(next)
        return next
    }

    /** Speaks only when the global auto-speak toggle is ON (legacy behaviour). */
    fun speakConcise(rawMarkdown: String) {
        speak(rawMarkdown, force = false)
    }

    /**
     * Speaks [rawMarkdown] via Android built-in `TextToSpeech` (default) or optional BYOK Cloud TTS.
     * @param force bypass the global auto-speak toggle (explicit voice-initiated turns).
     * @param onDone invoked once playback finishes, errors, is interrupted, or is skipped.
     */
    fun speak(rawMarkdown: String, force: Boolean = false, onDone: (() -> Unit)? = null) {
        speakWithRate(rawMarkdown, force = force, speedOverride = null, onDone = onDone)
    }

    /** Speaks [rawMarkdown] with an optional explicit speech rate override (used by notification readout). */
    fun speakWithRate(
        rawMarkdown: String,
        force: Boolean = false,
        speedOverride: Float? = null,
        onDone: (() -> Unit)? = null,
    ) {
        val safeDone = onceCallback(onDone)
        if (isShutdown || (!force && !_enabled.value)) {
            safeDone?.invoke()
            return
        }
        val clean = sanitizeForSpeech(rawMarkdown)
        if (clean.isEmpty()) {
            safeDone?.invoke()
            return
        }
        SolLocalNeuralTts.stopActivePreview()
        _previewingSid.value = null
        val rtCfg = realtimeVoiceConfig()
        if (rtCfg != null && rtCfg.hasCloudTtsConfigured) {
            speakWithOptionalCloudTts(
                text = clean,
                cfg = rtCfg,
                onDone = safeDone,
                preferEnglish = false,
                sidOverride = SolLocalNeuralTts.USE_PREFERRED_SID,
                speedOverride = speedOverride,
            )
            return
        }
        speakViaSystemTts(
            clean = clean,
            safeDone = safeDone,
            preferEnglish = false,
            sidOverride = SolLocalNeuralTts.USE_PREFERRED_SID,
            speedOverride = speedOverride,
        )
    }

    /**
     * Plays a crisp short audition phrase in the requested voice preset ([sid]:
     * `3` 自然女声 / `5` 温柔女声 / `58` 沉稳男声 / `1` 英文 Sol) using Android built-in `TextToSpeech`
     * (or optional BYOK Cloud TTS when enabled), mutually exclusive with [SolVoiceTts].
     */
    fun previewVoice(sid: Int, onDone: (() -> Unit)? = null) {
        val safeDone = onceCallback(onDone)
        if (isShutdown) {
            safeDone?.invoke()
            return
        }
        val targetSid = SolLocalNeuralTts.normalizeVoiceSid(sid)
        val sample = SolLocalNeuralTts.previewSampleText(targetSid)
        val preferEnglish = SolLocalNeuralTts.isEnglishVoiceSid(targetSid)
        val previewToken = previewTokenGen.incrementAndGet()
        val slotStopper: () -> Unit = {
            if (previewTokenGen.get() == previewToken) {
                stop()
            }
        }
        SolLocalNeuralTts.claimPreviewSlot(slotStopper)
        _previewingSid.value = targetSid
        val wrappedDone: () -> Unit = {
            if (previewTokenGen.get() == previewToken) _previewingSid.value = null
            SolLocalNeuralTts.releasePreviewSlot(slotStopper)
            safeDone?.invoke()
        }
        val rtCfg = realtimeVoiceConfig()
        if (rtCfg != null && rtCfg.hasCloudTtsConfigured) {
            speakWithOptionalCloudTts(
                text = sample,
                cfg = rtCfg,
                onDone = wrappedDone,
                preferEnglish = preferEnglish,
                sidOverride = targetSid,
                speedOverride = null,
            )
            return
        }
        speakViaSystemTts(
            clean = sample,
            safeDone = wrappedDone,
            preferEnglish = preferEnglish,
            sidOverride = targetSid,
            speedOverride = null,
        )
    }

    private fun speakViaSystemTts(
        clean: String,
        safeDone: (() -> Unit)?,
        preferEnglish: Boolean = false,
        sidOverride: Int = SolLocalNeuralTts.USE_PREFERRED_SID,
        speedOverride: Float? = null,
    ) {
        var staleCallback: (() -> Unit)? = null
        var readyNow = false
        var startBindGen = -1
        synchronized(ttsLock) {
            if (_ready.value && tts != null) {
                readyNow = true
            } else {
                staleCallback = pending?.onDone
                pending = PendingUtterance(clean, safeDone, preferEnglish, sidOverride, speedOverride)
                if (!initStarted) {
                    initStarted = true
                    startBindGen = bindGeneration.incrementAndGet()
                }
            }
        }
        staleCallback?.let { runCatching { it() } }
        when {
            readyNow -> speakNow(clean, safeDone, preferEnglish = preferEnglish, sidOverride = sidOverride, speedOverride = speedOverride)
            startBindGen >= 0 -> startTtsBind(startBindGen)
        }
    }

    private fun speakWithOptionalCloudTts(
        text: String,
        cfg: SolRealtimeVoiceConfig,
        onDone: (() -> Unit)?,
        preferEnglish: Boolean,
        sidOverride: Int,
        speedOverride: Float?,
    ) {
        stopSystemOnly()
        stopCloudOnly()
        val gen = cloudGen.incrementAndGet()
        _speaking.value = true
        notifyStopGuard(speaking = true)
        cloudJob = cloudScope.launch {
            var handedOffToSystem = false
            try {
                val url = SolVoiceTts.buildCloudTtsSpeechUrl(cfg.cloudTtsBaseUrl)
                val key = cfg.cloudTtsApiKey.trim()
                val audioBytes = if (SolCloudAsrClient.isAllowedAsrUrl(url) && key.isNotEmpty()) {
                    val payload = SolVoiceTts.buildCloudTtsRequestJson(
                        model = cfg.cloudTtsModel,
                        voice = cfg.cloudTtsVoice,
                        input = text.take(MAX_SPOKEN_CHARS),
                        responseFormat = "mp3",
                    )
                    val req = Request.Builder()
                        .url(url)
                        .header("Authorization", "Bearer $key")
                        .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                        .build()
                    runCatching {
                        SolCloudAsrClient.sharedVoiceHttp.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful) resp.body?.bytes()?.takeIf { it.size >= 64 } else null
                        }
                    }.getOrNull()
                } else null

                val played = if (audioBytes != null && cloudGen.get() == gen) {
                    acquireDuckFocus()
                    playMediaBytes(audioBytes, gen)
                } else false

                if (!played && cloudGen.get() == gen && !isShutdown) {
                    // Seamless automatic fallback to Android built-in TextToSpeech!
                    handedOffToSystem = true
                    mainHandler.post {
                        if (cloudGen.get() == gen && !isShutdown) {
                            speakViaSystemTts(
                                clean = text,
                                safeDone = onDone,
                                preferEnglish = preferEnglish,
                                sidOverride = sidOverride,
                                speedOverride = speedOverride,
                            )
                        } else {
                            onDone?.invoke()
                        }
                    }
                }
            } catch (_: CancellationException) {
            } finally {
                if (!handedOffToSystem) {
                    if (doneCallbacks.isEmpty() && cloudGen.get() == gen) {
                        _speaking.value = false
                        abandonDuckFocus()
                        notifyStopGuard(speaking = false)
                    }
                    onDone?.invoke()
                }
            }
        }
    }

    private suspend fun playMediaBytes(audioBytes: ByteArray, gen: Int): Boolean {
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
                setDataSource(object : MediaDataSource() {
                    override fun getSize(): Long = audioBytes.size.toLong()
                    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                        if (position < 0 || position >= audioBytes.size) return -1
                        val start = position.toInt()
                        val available = (audioBytes.size - start).coerceAtMost(size)
                        if (available <= 0) return -1
                        System.arraycopy(audioBytes, start, buffer, offset, available)
                        return available
                    }
                    override fun close() = Unit
                })
                setOnCompletionListener { done.complete(true) }
                setOnErrorListener { _, _, _ ->
                    done.complete(false)
                    true
                }
                prepare()
            }
            synchronized(cloudPlayerLock) {
                if (cloudGen.get() != gen) {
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
        } catch (_: Throwable) {
            return false
        } finally {
            val toRelease = mp
            if (toRelease != null) {
                synchronized(cloudPlayerLock) {
                    if (cloudPlayer === toRelease) cloudPlayer = null
                    runCatching { if (toRelease.isPlaying) toRelease.stop() }
                    runCatching { toRelease.release() }
                }
            }
        }
    }

    private fun stopCloudOnly() {
        cloudGen.incrementAndGet()
        cloudJob?.cancel()
        cloudJob = null
        synchronized(cloudPlayerLock) {
            cloudPlayer?.let { p ->
                runCatching { if (p.isPlaying) p.stop() }
                runCatching { p.release() }
            }
            cloudPlayer = null
        }
    }

    private fun stopSystemOnly() {
        val queued = synchronized(ttsLock) { pending.also { pending = null } }
        queued?.onDone?.let { cb -> runCatching { cb() } }
        runCatching { tts?.stop() }
        watchdogRunnables.keys.toList().forEach { id ->
            watchdogRunnables.remove(id)?.let { mainHandler.removeCallbacks(it) }
        }
        val waiters = doneCallbacks.keys.toList().mapNotNull { doneCallbacks.remove(it) }
        waiters.forEach { runCatching { it() } }
    }

    private fun speakNow(
        text: String,
        onDone: (() -> Unit)?,
        preferEnglish: Boolean = false,
        sidOverride: Int = SolLocalNeuralTts.USE_PREFERRED_SID,
        speedOverride: Float? = null,
    ) {
        stopCloudOnly()
        val engine = synchronized(ttsLock) { tts }
        if (engine == null) {
            onDone?.invoke()
            return
        }
        val cfg = realtimeVoiceConfig()
        val effectiveSid = if (sidOverride >= 0) {
            SolLocalNeuralTts.normalizeVoiceSid(sidOverride)
        } else {
            SolLocalNeuralTts.resolvePreferredSid(appContext)
        }
        val useEnglish = preferEnglish || (!text.any { it in '\u4E00'..'\u9FFF' } && SolLocalNeuralTts.isEnglishVoiceSid(effectiveSid))
        val baseRate = speedOverride ?: (cfg?.ttsSpeechRate ?: SolRealtimeVoiceConfig.DEFAULT_TTS_SPEECH_RATE)
        val basePitch = cfg?.ttsPitch ?: SolRealtimeVoiceConfig.DEFAULT_TTS_PITCH
        val (rateAdj, pitchAdj) = when (effectiveSid) {
            SolLocalNeuralTts.SID_ZH_FEMALE_WARM -> 0.96f to 1.04f
            SolLocalNeuralTts.SID_ZH_MALE_CALM -> 1.04f to 0.88f
            SolLocalNeuralTts.SID_EN_SOL -> 1.02f to 1.00f
            else -> 1.00f to 1.00f
        }
        runCatching {
            engine.setSpeechRate((baseRate * rateAdj).coerceIn(0.6f, 1.8f))
            engine.setPitch((basePitch * pitchAdj).coerceIn(0.6f, 1.6f))
            val bestVoice = SolVoiceTts.selectBestLocalVoice(
                engine = engine,
                preferEnglish = useEnglish,
                preferMale = effectiveSid == SolLocalNeuralTts.SID_ZH_MALE_CALM,
            )
            if (bestVoice == null || engine.setVoice(bestVoice) != TextToSpeech.SUCCESS) {
                if (useEnglish) {
                    val us = engine.setLanguage(Locale.US)
                    if (!isLanguageUsable(us)) engine.setLanguage(Locale.ENGLISH)
                } else {
                    val zhCn = engine.setLanguage(Locale.SIMPLIFIED_CHINESE)
                    if (!isLanguageUsable(zhCn)) engine.setLanguage(Locale.CHINESE)
                }
            }
        }

        val priorIds = doneCallbacks.keys.toList()
        priorIds.forEach { oldId ->
            watchdogRunnables.remove(oldId)?.let { mainHandler.removeCallbacks(it) }
            doneCallbacks.remove(oldId)?.let { runCatching { it() } }
        }
        acquireDuckFocus()

        val sentences = SolVoiceTts.splitIntoSentences(text).ifEmpty { listOf(text) }
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f) }
        var queuedAny = false
        for (i in sentences.indices) {
            val sentence = sentences[i]
            val isFirst = i == 0
            val isLast = i == sentences.lastIndex
            val id = "sol_reply_${System.nanoTime()}_$i"
            if (isLast) {
                doneCallbacks[id] = onDone ?: {}
            }
            val mode = if (isFirst) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val result = runCatching { engine.speak(sentence, mode, params, id) }
                .getOrDefault(TextToSpeech.ERROR)
            if (result != TextToSpeech.SUCCESS) {
                if (isLast) finish(id)
                if (!queuedAny) {
                    onDone?.invoke()
                    return
                }
            } else {
                queuedAny = true
                if (isLast) {
                    val watchdog = Runnable { if (doneCallbacks.containsKey(id)) finish(id) }
                    watchdogRunnables[id] = watchdog
                    mainHandler.postDelayed(watchdog, estimateMaxSpeechMs(text))
                }
            }
        }
        if (queuedAny) {
            _speaking.value = true
            notifyStopGuard(speaking = true)
        } else {
            onDone?.invoke()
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

    /** Instant barge-in cancellation when user starts speaking or sends a new command. */
    fun stop() {
        previewTokenGen.incrementAndGet()
        _previewingSid.value = null
        stopCloudOnly()
        stopSystemOnly()
        _speaking.value = false
        abandonDuckFocus()
        notifyStopGuard(speaking = false)
    }

    fun shutdown() {
        isShutdown = true
        bindGeneration.incrementAndGet()
        stop()
        val engine = synchronized(ttsLock) {
            initStarted = false
            _ready.value = false
            tts.also { tts = null }
        }
        runCatching { engine?.shutdown() }
        runCatching { cloudScope.cancel() }
        runCatching { cloudExecutor.shutdownNow() }
    }

    companion object {
        private const val MAX_SPOKEN_CHARS = 360
        private const val INIT_TIMEOUT_MS = 5_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        internal fun estimateMaxSpeechMs(text: String): Long = 4_000L + text.length * 260L

        private fun isLanguageUsable(code: Int): Boolean =
            code != TextToSpeech.LANG_MISSING_DATA && code != TextToSpeech.LANG_NOT_SUPPORTED && code >= 0

        internal fun sanitizeForSpeech(rawMarkdown: String): String {
            val clean = rawMarkdown
                .replace(Regex("""```[\s\S]*?```"""), "，代码片段已显示在屏幕上。")
                .replace(Regex("""\[([^\]]*)]\([^)]*\)"""), "$1")
                .replace(Regex("""[*#`_>\[\]()⚡⚔🧬👁🔊🔇✓✕▶⟳🧭•]"""), " ")
                .replace(Regex("""\s+"""), " ")
                .trim()
            if (clean.length <= MAX_SPOKEN_CHARS) return clean
            val head = clean.take(MAX_SPOKEN_CHARS)
            val cut = head.indexOfLast { it == '。' || it == '！' || it == '？' || it == '；' || it == '.' || it == '!' || it == '?' }
            return if (cut >= MAX_SPOKEN_CHARS / 3) head.substring(0, cut + 1) else head
        }
    }
}
