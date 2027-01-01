/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.voice

import ai.sol.next.SolNextApp
import ai.sol.next.auth.ManagedMediaSelection
import ai.sol.next.superapp.managedVoice
import ai.sol.next.superapp.synthesizeAudio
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
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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

/** Stateful because clause boundaries can land inside links, fenced code and nested tool JSON. */
internal class SpokenTextFilter {
    private var codeTicks = 0
    private var jsonDepth = 0
    private var inString = false
    private var escaping = false
    private var inUrl = false

    fun clean(raw: String): String {
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (jsonDepth > 0) {
                if (escaping) escaping = false
                else if (inString && c == '\\') escaping = true
                else if (c == '"') inString = !inString
                else if (!inString && (c == '{' || c == '[')) jsonDepth++
                else if (!inString && (c == '}' || c == ']')) jsonDepth--
                i++
                continue
            }
            if (codeTicks != 0 || c == '`') {
                if (c != '`') {
                    i++
                    continue
                }
                val ticks = if (raw.startsWith("```", i)) 3 else 1
                if (codeTicks == 0) codeTicks = ticks else if (codeTicks == ticks) codeTicks = 0
                i += ticks
                continue
            }
            if (inUrl) {
                if (c.isWhitespace() || c in ")）。，、！；？：" || c in '\u4e00'..'\u9fff') inUrl = false
                else {
                    i++
                    continue
                }
            }
            when {
                c == '{' || (c == '[' && (raw.getOrNull(i + 1) == '{' || raw.getOrNull(i + 1) == '"')) -> jsonDepth = 1
                raw.startsWith("https://", i, true) || raw.startsWith("http://", i, true) || raw.startsWith("www.", i, true) -> inUrl = true
                c == '!' && raw.getOrNull(i + 1) == '[' -> Unit
                c in "*#_>[]()⚡⚔🧬👁🔊🔇✓✕⚠✦•·|~" || c.isWhitespace() -> if (out.isNotEmpty() && out.last() != ' ') out.append(' ')
                else -> out.append(c)
            }
            i++
        }
        return out.toString().trim()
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
    cloudSynth: (String) -> ByteArray? = { null },
    private val localNeuralTts: SolLocalNeuralTts? = null,
    communicationMode: Boolean = false,
    private val cancellableCloudSynth: (String, (Call) -> Unit) -> ByteArray? = { text, _ -> cloudSynth(text) },
) {
    @Volatile private var communicationMode = communicationMode
    private val playbackUsage get() = if (communicationMode) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_ASSISTANT
    @Volatile var speechRateOverride: Float? = null
    val speechRate: Float get() = (speechRateOverride ?: realtimeVoiceConfig()?.ttsSpeechRate
        ?: SolRealtimeVoiceConfig.DEFAULT_TTS_SPEECH_RATE).coerceIn(0.6f, 1.8f)
    private val appContext = context.applicationContext
    private val audioManager: AudioManager? = appContext.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val gate = TtsInitGate()
    private val focusLock = Any()
    private val mediaLock = Any()
    private val streamLock = Any()
    private val batchCallbackLock = Any()

    private val cloudExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sol-voice-cloud-tts").apply { isDaemon = true }
    }
    private val cloudScope = CoroutineScope(SupervisorJob() + cloudExecutor.asCoroutineDispatcher())

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var altMaleTts: TextToSpeech? = null
    @Volatile private var altMaleTtsReady = false
    private val altMaleTtsInitStarted = AtomicBoolean(false)
    @Volatile private var pendingSidOverride: Int = SolLocalNeuralTts.USE_PREFERRED_SID
    @Volatile private var chineseLocaleAvailable = false
    @Volatile private var cloudJob: Job? = null
    @Volatile private var cloudPrefetchJob: CompletableJob? = null
    private val prefetchSemaphore = Semaphore(2)
    private val activeCloudCalls = ConcurrentHashMap.newKeySet<Call>()
    private val activeCloudCall = AtomicReference<Call?>(null)
    @Volatile private var cloudTrack: AudioTrack? = null
    @Volatile private var cloudPlayer: MediaPlayer? = null
    @Volatile private var streamChannel: Channel<String>? = null
    @Volatile private var cloudCompletion: (() -> Unit)? = null
    @Volatile private var isShutdown = false

    internal data class PrefetchedCloudClause(
        val text: String,
        val audio: Deferred<ByteArray?>,
    )

    private val playbackGen = AtomicInteger(0)
    private val utteranceSeq = AtomicInteger(0)
    private var duckFocusRequest: AudioFocusRequest? = null
    private val callbacks = ConcurrentHashMap<String, () -> Unit>()
    private val watchdogRunnables = ConcurrentHashMap<String, Runnable>()
    private val pendingWatchdogDurationsMs = ConcurrentHashMap<String, Long>()
    private val batchFinalIdMap = ConcurrentHashMap<String, String>()
    private val nextUtteranceMap = ConcurrentHashMap<String, String>()
    @Volatile private var queueStartWatchdog: Runnable? = null

    // System-TTS sentence streaming session state (guarded by streamLock)
    private var activeSystemStream: SystemStreamSession? = null

    /** Invalidate a queued main-thread idle notification when a later clause arrives or the stream closes. */
    internal class StreamDrainSignal(private val onDrained: () -> Unit) {
        private var queued = 0
        private var generation = 0
        private var closed = false

        @Synchronized fun admit() {
            generation++
            queued++
        }

        @Synchronized fun close() { closed = true }

        @Synchronized fun consumed(all: Boolean): (() -> Unit)? {
            if (closed || queued == 0) return null
            queued = if (all) 0 else queued - 1
            if (queued != 0) return null
            val drained = generation
            return {
                if (synchronized(this) { !closed && generation == drained }) onDrained()
            }
        }
    }

    internal class SystemStreamSession(
        val gen: Int,
        val drain: StreamDrainSignal? = null,
        val onAllDone: () -> Unit,
    ) {
        val pendingClauses = ArrayDeque<String>()
        val inFlightIds = LinkedHashSet<String>()
        var startedAny = false
        var engine: TextToSpeech? = null
        var dispatching = false
        var finished = false
        var completed = false

        fun idle(): Boolean = !dispatching && inFlightIds.isEmpty() && pendingClauses.isEmpty()
        fun drained(): Boolean = finished && idle()
        fun admit(clause: String): Boolean {
            if (finished || completed) return false
            drain?.admit()
            pendingClauses.addLast(clause)
            return true
        }
    }

    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    val isSystemEngineAvailable: Boolean get() = gate.currentState == TtsInitGate.State.READY

    private fun realtimeVoiceConfig(): SolRealtimeVoiceConfig? =
        runCatching { (appContext as? ai.sol.next.SolNextApp)?.realtimeVoicePrefs?.state?.value }.getOrNull()

    private fun activeVoiceSid(): Int = localNeuralTts?.currentPreferredSid() ?: SolLocalNeuralTts.resolvePreferredSid(appContext)

    private fun isStrictLocalOnly(): Boolean =
        realtimeVoiceConfig()?.engineMode == SolVoiceEngineMode.LOCAL_ONLY

    private fun isOptionalCloudTtsActive(): Boolean {
        val cfg = realtimeVoiceConfig() ?: return false
        return cfg.engineMode != SolVoiceEngineMode.LOCAL_ONLY && cfg.hasCloudTtsConfigured
    }

    private fun isBuiltInFreeCloudTtsActive(): Boolean {
        val cfg = realtimeVoiceConfig() ?: return false
        return cfg.engineMode != SolVoiceEngineMode.LOCAL_ONLY &&
            !cfg.hasCloudTtsConfigured &&
            cfg.useBuiltInFreeCloudVoice &&
            !SolFreeCloudVoice.isTtsCoolingDown()
    }

    private fun isAnyCloudTtsActive(): Boolean = isOptionalCloudTtsActive() || isBuiltInFreeCloudTtsActive()

    internal fun useCommunicationRoute(enabled: Boolean) {
        communicationMode = enabled
    }

    /** Start binding the Android TTS engine before the first clause arrives. */
    fun warmUp() {
        if (gate.beginWarmUp()) beginEngineBind()
    }

    private fun beginEngineBind() {
        main.post {
            if (isShutdown || gate.currentState != TtsInitGate.State.INITIALIZING) return@post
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
                        .setUsage(playbackUsage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                val preferredLocale = resolveTargetLocale(appContext, "", preferEnglishOverride = null)
                val prefRes = engine.setLanguage(preferredLocale)
                val zhCn = if (isLanguageUsable(prefRes)) prefRes else engine.setLanguage(Locale.SIMPLIFIED_CHINESE)
                val zh = if (isLanguageUsable(zhCn)) zhCn else engine.setLanguage(Locale.CHINESE)
                val def = if (isLanguageUsable(zh)) zh else engine.setLanguage(Locale.getDefault())
                val support = evaluateLocaleSupport(zhCn, zh, def)
                usable = isLanguageUsable(prefRes) || support.usable
                hasChinese = support.hasChinese
                if (usable) {
                    applyVoicePreferences(
                        engine = engine,
                        targetLocale = preferredLocale,
                        sidOverride = SolLocalNeuralTts.USE_PREFERRED_SID,
                    )
                    engine.setOnUtteranceProgressListener(progressListener)
                    // Pre-warm alternate male engine (e.g. Google TTS on Samsung) during primary onInit
                    // so the very first "沉稳男声" utterance uses a real male voice instead of pitch-shifted female.
                    val zhMaleCheck = selectBestLocalVoiceWithGender(engine, Locale.SIMPLIFIED_CHINESE, preferMale = true)
                    if (zhMaleCheck.gender != VoiceGender.MALE) {
                        maybeWarmAlternateMaleEngine(engine, Locale.SIMPLIFIED_CHINESE)
                    }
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
            val queuedSid = pendingSidOverride.also { pendingSidOverride = SolLocalNeuralTts.USE_PREFERRED_SID }
            if (usable) dispatchSystemOrCloud(text, done, sidOverride = queuedSid) else speakWithCloud(text, done, fallbackToSystem = false, sidOverride = queuedSid)
        }
    }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            val id = utteranceId ?: return
            var oldWatchdog: Runnable? = null
            var durationMs: Long? = null
            val watchdog = Runnable {
                val finalId = synchronized(batchCallbackLock) { batchFinalIdMap[id] ?: id }
                val hasBatchCb = synchronized(batchCallbackLock) { callbacks.containsKey(finalId) }
                when {
                    hasBatchCb -> abortStalledSystemBatch(finalId)
                    isSystemStreamUtteranceInFlight(id) -> abortStalledSystemStream()
                }
            }
            synchronized(batchCallbackLock) {
                durationMs = pendingWatchdogDurationsMs.remove(id)
                if (durationMs != null) {
                    oldWatchdog = watchdogRunnables.put(id, watchdog)
                }
            }
            oldWatchdog?.let { main.removeCallbacks(it) }
            val d = durationMs ?: return
            // Late callbacks from a flushed turn must never disable the new turn's queue guard.
            if (watchdogRunnables[id] !== watchdog) return
            _speaking.value = true
            clearQueueStartWatchdog()
            main.postDelayed(watchdog, d)
        }

        override fun onDone(utteranceId: String?) = finish(utteranceId)

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = finish(utteranceId)

        override fun onError(utteranceId: String?, errorCode: Int) = finish(utteranceId)

        override fun onStop(utteranceId: String?, interrupted: Boolean) = finish(utteranceId)
    }

    private fun armQueueStartWatchdog(
        utteranceId: String,
        waitMs: Long = QUEUE_START_TIMEOUT_MS,
        fallbackFinalId: String? = null,
    ) {
        clearQueueStartWatchdog()
        val guard = Runnable {
            queueStartWatchdog = null
            val (stillPending, targetFinalId, hasBatchCb) = synchronized(batchCallbackLock) {
                val pending = pendingWatchdogDurationsMs.containsKey(utteranceId)
                val target = fallbackFinalId ?: batchFinalIdMap[utteranceId] ?: utteranceId
                Triple(pending, target, callbacks.containsKey(target))
            }
            if (!stillPending) return@Runnable
            when {
                hasBatchCb -> {
                    Log.w(TAG, "System TTS queue start timed out on $utteranceId -> aborting stalled batch $targetFinalId")
                    abortStalledSystemBatch(targetFinalId)
                }
                isSystemStreamUtteranceInFlight(utteranceId) -> {
                    Log.w(TAG, "System TTS stream start timed out on $utteranceId -> failing stalled stream")
                    abortStalledSystemStream()
                }
            }
        }
        queueStartWatchdog = guard
        main.postDelayed(guard, waitMs)
    }

    private fun abortStalledSystemBatch(finalId: String) {
        runCatching { tts?.stop() }
        runCatching { altMaleTts?.stop() }
        clearQueueStartWatchdog()
        val removedWatchdogs = ArrayList<Runnable>()
        synchronized(batchCallbackLock) {
            val staleIds = batchFinalIdMap.entries.filter { it.value == finalId }.map { it.key }
            for (sid in staleIds) {
                batchFinalIdMap.remove(sid)
                nextUtteranceMap.remove(sid)
                pendingWatchdogDurationsMs.remove(sid)
                watchdogRunnables.remove(sid)?.let(removedWatchdogs::add)
            }
        }
        for (r in removedWatchdogs) main.removeCallbacks(r)
        finish(finalId)
    }

    private fun abortStalledSystemStream() {
        runCatching { tts?.stop() }
        runCatching { altMaleTts?.stop() }
        clearQueueStartWatchdog()
        val staleIds = synchronized(streamLock) {
            activeSystemStream?.inFlightIds?.toList().orEmpty()
        }
        val removedWatchdogs = ArrayList<Runnable>()
        synchronized(batchCallbackLock) {
            for (sid in staleIds) {
                pendingWatchdogDurationsMs.remove(sid)
                watchdogRunnables.remove(sid)?.let(removedWatchdogs::add)
            }
        }
        for (r in removedWatchdogs) main.removeCallbacks(r)
        failBufferedSystemStream()
        val noCallbacks = synchronized(batchCallbackLock) { callbacks.isEmpty() }
        if (noCallbacks && cloudJob?.isActive != true && !hasActiveSystemStreamInFlight()) {
            _speaking.value = false
            abandonDuckFocus()
        }
    }

    private fun clearQueueStartWatchdog() {
        queueStartWatchdog?.let { main.removeCallbacks(it) }
        queueStartWatchdog = null
    }

    private fun isSystemStreamUtteranceInFlight(utteranceId: String): Boolean = synchronized(streamLock) {
        val s = activeSystemStream ?: return@synchronized false
        !s.completed && utteranceId in s.inFlightIds
    }

    private fun finish(utteranceId: String?) {
        var nextQueuedId: String? = null
        var nextQueuedFallbackFinalId: String? = null
        var nextQueuedPending = false
        var staleWatchdog: Runnable? = null
        val cb: (() -> Unit)?
        synchronized(batchCallbackLock) {
            utteranceId?.let { id ->
                pendingWatchdogDurationsMs.remove(id)
                staleWatchdog = watchdogRunnables.remove(id)
                batchFinalIdMap.remove(id)
                nextQueuedId = nextUtteranceMap.remove(id)
            }
            cb = utteranceId?.let { callbacks.remove(it) }
            val nq = nextQueuedId
            if (nq != null && pendingWatchdogDurationsMs.containsKey(nq)) {
                nextQueuedPending = true
                nextQueuedFallbackFinalId = batchFinalIdMap[nq]
            }
        }
        staleWatchdog?.let { main.removeCallbacks(it) }
        val (streamDone, nextStreamId) = if (utteranceId != null) {
            onSystemStreamUtteranceFinished(utteranceId)
        } else {
            null to null
        }
        if (nextQueuedPending && nextQueuedId != null) {
            armQueueStartWatchdog(nextQueuedId!!, fallbackFinalId = nextQueuedFallbackFinalId)
        } else if (nextStreamId != null && synchronized(batchCallbackLock) { pendingWatchdogDurationsMs.containsKey(nextStreamId) }) {
            armQueueStartWatchdog(nextStreamId)
        }
        val noCallbacks = synchronized(batchCallbackLock) { callbacks.isEmpty() }
        if (noCallbacks && cloudJob?.isActive != true && !hasActiveSystemStreamInFlight()) {
            clearQueueStartWatchdog()
            _speaking.value = false
            abandonDuckFocus()
        }
        cb?.let { main.post(it) }
        streamDone?.let { main.post(it) }
    }

    private fun hasActiveSystemStreamInFlight(): Boolean = synchronized(streamLock) {
        val s = activeSystemStream ?: return@synchronized false
        !s.completed && (s.dispatching || s.inFlightIds.isNotEmpty() || s.pendingClauses.isNotEmpty())
    }

    private fun onSystemStreamUtteranceFinished(utteranceId: String): Pair<(() -> Unit)?, String?> = synchronized(streamLock) {
        val s = activeSystemStream ?: return@synchronized (null to null)
        if (!s.inFlightIds.remove(utteranceId)) return@synchronized (null to null)
        if (s.drained() && !s.completed) {
            s.completed = true
            activeSystemStream = null
            s.onAllDone to null
        } else {
            if (s.idle() && !s.completed) postDrain(s.gen, s.drain?.consumed(all = true))
            null to s.inFlightIds.firstOrNull()
        }
    }

    private fun cancelSystemSpeechCallbacks() {
        runCatching { tts?.stop() }
        runCatching { altMaleTts?.stop() }
        clearQueueStartWatchdog()
        val removedWatchdogs = ArrayList<Runnable>()
        val drainedCallbacks = ArrayList<() -> Unit>()
        synchronized(batchCallbackLock) {
            pendingWatchdogDurationsMs.clear()
            batchFinalIdMap.clear()
            nextUtteranceMap.clear()
            // Cancel ALL pending watchdog runnables (including streaming sol_stream_* utterances not in `callbacks`)
            watchdogRunnables.keys.toList().forEach { id ->
                watchdogRunnables.remove(id)?.let(removedWatchdogs::add)
            }
            callbacks.keys.toList().forEach { id ->
                callbacks.remove(id)?.let(drainedCallbacks::add)
            }
        }
        removedWatchdogs.forEach { main.removeCallbacks(it) }
        val streamCb = synchronized(streamLock) {
            val s = activeSystemStream
            activeSystemStream = null
            if (s != null && !s.completed) {
                s.completed = true
                s.drain?.close()
                s.pendingClauses.clear()
                s.inFlightIds.clear()
                s.onAllDone
            } else null
        }
        drainedCallbacks.forEach { main.post(it) }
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
        val managed = (appContext as? SolNextApp)?.managedVoice("speech")
        if (managed != null || isAnyCloudTtsActive()) {
            speakWithCloud(text, once, fallbackToSystem = managed == null, managed = managed)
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
        if (isAnyCloudTtsActive()) {
            speakWithCloud(sample, wrappedDone, fallbackToSystem = true, sidOverride = targetSid)
            return
        }
        if (gate.currentState == TtsInitGate.State.READY && tts != null) {
            speakWithSystemEngine(sample, wrappedDone, preferEnglishOverride = preferEnglish, sidOverride = targetSid)
        } else {
            pendingSidOverride = targetSid
            enqueueSystemSpeech(sample, wrappedDone, allowCloudFallback = false, sidOverride = targetSid)
        }
    }

    private fun enqueueSystemSpeech(
        text: String,
        once: () -> Unit,
        allowCloudFallback: Boolean,
        sidOverride: Int = SolLocalNeuralTts.USE_PREFERRED_SID,
    ) {
        when (val decision = gate.enqueueOrDispatch(text, once)) {
            is TtsInitGate.SpeakDecision.StartWarmUp -> {
                decision.stalePendingDone?.invoke()
                pendingSidOverride = sidOverride
                beginEngineBind()
            }
            is TtsInitGate.SpeakDecision.Queued -> {
                decision.stalePendingDone?.invoke()
                pendingSidOverride = sidOverride
            }
            TtsInitGate.SpeakDecision.SpeakSystem -> dispatchSystemOrCloud(text, once, sidOverride = sidOverride)
            TtsInitGate.SpeakDecision.SpeakCloud -> {
                if (allowCloudFallback) speakWithCloud(text, once, fallbackToSystem = false, sidOverride = sidOverride) else once()
            }
        }
    }

    private fun dispatchSystemOrCloud(
        text: String,
        onDone: () -> Unit,
        sidOverride: Int = SolLocalNeuralTts.USE_PREFERRED_SID,
    ) {
        val needsChinese = text.any { it in '\u4E00'..'\u9FFF' }
        val preferEn = if (sidOverride >= 0) SolLocalNeuralTts.isEnglishVoiceSid(sidOverride) else null
        if (needsChinese && !chineseLocaleAvailable) {
            speakWithCloud(text, onDone, fallbackToSystem = true, sidOverride = sidOverride)
        } else {
            speakWithSystemEngine(text, onDone, preferEnglishOverride = preferEn, sidOverride = sidOverride)
        }
    }

    /**
     * When the device's default OEM TTS engine (e.g. Samsung SMT) ships ONLY a female Chinese voice,
     * lazily binds a secondary installed engine (Google TTS / Speech Services) that carries genuine
     * Chinese male voices (`cmn-cn-x-ccd-local` / `cmn-cn-x-ssa-local`).
     */
    private fun maybeWarmAlternateMaleEngine(primary: TextToSpeech, targetLocale: Locale) {
        if (altMaleTtsReady || !altMaleTtsInitStarted.compareAndSet(false, true)) return
        val altPkg = runCatching {
            val defaultPkg = primary.defaultEngine.orEmpty()
            val engines = primary.engines.orEmpty().mapNotNull { it.name }
            listOf("com.google.android.tts", "com.iflytek.speechcloud", "com.xiaomi.mibrain.speech")
                .firstOrNull { cand -> cand != defaultPkg && cand in engines }
        }.getOrNull() ?: return
        main.post {
            if (isShutdown) return@post
            runCatching {
                var created: TextToSpeech? = null
                created = TextToSpeech(appContext, { status ->
                    main.post {
                        val eng = created
                        if (status == TextToSpeech.SUCCESS && eng != null && !isShutdown) {
                            runCatching {
                                eng.setAudioAttributes(
                                    AudioAttributes.Builder()
                                        .setUsage(playbackUsage)
                                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                        .build(),
                                )
                                eng.setLanguage(targetLocale)
                                eng.setOnUtteranceProgressListener(progressListener)
                            }
                            altMaleTts = eng
                            altMaleTtsReady = true
                        } else {
                            runCatching { eng?.shutdown() }
                        }
                    }
                }, altPkg)
            }
        }
    }

    private fun resolveEngineForSid(primary: TextToSpeech, targetLocale: Locale, effectiveSid: Int): TextToSpeech {
        if (effectiveSid != SolLocalNeuralTts.SID_ZH_MALE_CALM) return primary
        val primaryPick = selectBestLocalVoiceWithGender(primary, targetLocale, preferMale = true)
        if (primaryPick.gender == VoiceGender.MALE) return primary
        val alt = altMaleTts
        if (altMaleTtsReady && alt != null) {
            val altPick = selectBestLocalVoiceWithGender(alt, targetLocale, preferMale = true)
            if (altPick.gender == VoiceGender.MALE) return alt
        } else {
            maybeWarmAlternateMaleEngine(primary, targetLocale)
        }
        return primary
    }

    private fun applyVoicePreferences(
        engine: TextToSpeech,
        targetLocale: Locale,
        sidOverride: Int = SolLocalNeuralTts.USE_PREFERRED_SID,
    ) {
        val cfg = realtimeVoiceConfig()
        runCatching {
            engine.setAudioAttributes(AudioAttributes.Builder().setUsage(playbackUsage)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        }
        val baseRate = speechRate
        val basePitch = (cfg?.ttsPitch ?: SolRealtimeVoiceConfig.DEFAULT_TTS_PITCH).coerceIn(0.6f, 1.6f)
        val effectiveSid = if (sidOverride >= 0) SolLocalNeuralTts.normalizeVoiceSid(sidOverride) else activeVoiceSid()

        val offlineOnly = cfg?.engineMode == SolVoiceEngineMode.LOCAL_ONLY
        val selected = selectBestLocalVoiceWithGender(
            engine = engine,
            targetLocale = targetLocale,
            preferMale = effectiveSid == SolLocalNeuralTts.SID_ZH_MALE_CALM,
            offlineOnly = offlineOnly,
        )
        val appliedVoiceOk = if (selected.voice != null) {
            runCatching { engine.setVoice(selected.voice) }.getOrDefault(TextToSpeech.ERROR) == TextToSpeech.SUCCESS
        } else {
            false
        }
        if (!appliedVoiceOk) {
            runCatching {
                val rc = engine.setLanguage(targetLocale)
                if (!isLanguageUsable(rc)) {
                    val fallbackLang = Locale(targetLocale.language)
                    val rc2 = engine.setLanguage(fallbackLang)
                    if (!isLanguageUsable(rc2)) {
                        engine.setLanguage(if (targetLocale.language.equals("zh", ignoreCase = true)) Locale.CHINESE else Locale.ENGLISH)
                    }
                }
            }
        }
        val effectiveGender = if (appliedVoiceOk) selected.gender else VoiceGender.UNKNOWN
        val (rateAdj, pitchAdj) = resolvePresetProsody(effectiveSid, effectiveGender)
        runCatching { engine.setSpeechRate((baseRate * rateAdj).coerceIn(0.55f, 1.8f)) }
        runCatching { engine.setPitch((basePitch * pitchAdj).coerceIn(0.50f, 1.6f)) }
    }

    private fun speakWithSystemEngine(
        text: String,
        onDone: () -> Unit,
        preferEnglishOverride: Boolean? = null,
        sidOverride: Int = SolLocalNeuralTts.USE_PREFERRED_SID,
        streamGen: Int? = null,
    ) {
        if (isShutdown || (streamGen != null && (playbackGen.get() != streamGen || tts == null))) {
            onDone()
            return
        }
        val primaryEngine = tts ?: return speakWithCloud(text, onDone, fallbackToSystem = false, sidOverride = sidOverride)
        // A system fallback for one cloud clause must not cancel the enclosing channel or its tail.
        if (streamGen == null) stopCloud()
        cancelSystemSpeechCallbacks()
        acquireDuckFocus()

        val targetLocale = resolveTargetLocale(appContext, text, preferEnglishOverride)
        val effectiveSid = if (sidOverride >= 0) SolLocalNeuralTts.normalizeVoiceSid(sidOverride) else activeVoiceSid()
        val engine = resolveEngineForSid(primaryEngine, targetLocale, effectiveSid)
        applyVoicePreferences(engine, targetLocale = targetLocale, sidOverride = effectiveSid)

        val sentences = splitIntoSentences(text).ifEmpty { listOf(text) }
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1f) }
        val seq = utteranceSeq.incrementAndGet()
        val ids = Array(sentences.size) { i -> "sol_voice_${seq}_${System.nanoTime()}_$i" }
        val finalId = ids.last()

        // Pre-register every sentence's watchdog budget and batch chain BEFORE engine.speak()
        // under batchCallbackLock so multi-sentence queues never deadlock or race with progressListener.
        synchronized(batchCallbackLock) {
            callbacks[finalId] = onDone
            for (i in sentences.indices) {
                val id = ids[i]
                pendingWatchdogDurationsMs[id] = estimateMaxSpeechMs(sentences[i])
                batchFinalIdMap[id] = finalId
                if (i < sentences.lastIndex) {
                    nextUtteranceMap[id] = ids[i + 1]
                }
            }
        }

        var queuedAny = false
        var lastQueuedId: String? = null
        var firstQueuedId: String? = null
        for (i in sentences.indices) {
            val sentence = sentences[i]
            val id = ids[i]
            val mode = if (!queuedAny) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val rc = runCatching { engine.speak(sentence, mode, params, id) }.getOrDefault(TextToSpeech.ERROR)
            if (rc != TextToSpeech.SUCCESS) {
                if (!queuedAny && (i == sentences.lastIndex || i == 0)) {
                    synchronized(batchCallbackLock) {
                        for (rem in ids) {
                            pendingWatchdogDurationsMs.remove(rem)
                            batchFinalIdMap.remove(rem)
                            nextUtteranceMap.remove(rem)
                        }
                        callbacks.remove(finalId)
                    }
                    if (streamGen != null) onDone() else speakWithCloud(text, onDone, fallbackToSystem = false, sidOverride = sidOverride)
                    return
                }
                var immediateDone: (() -> Unit)? = null
                var shouldMarkIdle = false
                synchronized(batchCallbackLock) {
                    pendingWatchdogDurationsMs.remove(id)
                    batchFinalIdMap.remove(id)
                    val skippedNext = nextUtteranceMap.remove(id)
                    val prev = lastQueuedId
                    if (prev != null) {
                        if (skippedNext != null) {
                            nextUtteranceMap[prev] = skippedNext
                        } else {
                            nextUtteranceMap.remove(prev)
                        }
                    }
                    if (i == sentences.lastIndex) {
                        val cb = callbacks.remove(finalId)
                        if (prev != null && cb != null &&
                            (pendingWatchdogDurationsMs.containsKey(prev) || watchdogRunnables.containsKey(prev))
                        ) {
                            callbacks[prev] = cb
                            for (j in 0 until i) {
                                if (batchFinalIdMap[ids[j]] == finalId) {
                                    batchFinalIdMap[ids[j]] = prev
                                }
                            }
                        } else if (cb != null) {
                            queuedAny = false
                            immediateDone = cb
                            shouldMarkIdle = callbacks.isEmpty()
                        }
                    }
                }
                if (immediateDone != null) {
                    if (shouldMarkIdle && cloudJob?.isActive != true && !hasActiveSystemStreamInFlight()) {
                        clearQueueStartWatchdog()
                        _speaking.value = false
                        abandonDuckFocus()
                    }
                    main.post(immediateDone!!)
                    return
                }
            } else {
                if (!queuedAny) {
                    queuedAny = true
                    firstQueuedId = id
                    armQueueStartWatchdog(id, fallbackFinalId = finalId)
                }
                lastQueuedId = id
            }
        }
        if (queuedAny) {
            val activeFinalId = lastQueuedId ?: finalId
            val (stillPending, firstStillPending) = synchronized(batchCallbackLock) {
                callbacks.containsKey(activeFinalId) to
                    (firstQueuedId != null && pendingWatchdogDurationsMs.containsKey(firstQueuedId))
            }
            if (stillPending) {
                _speaking.value = true
                if (firstQueuedId != null && activeFinalId != finalId && firstStillPending) {
                    // Re-arm if finalId was remapped above and firstQueuedId hasn't started yet.
                    armQueueStartWatchdog(firstQueuedId, fallbackFinalId = activeFinalId)
                }
            }
        } else {
            val (leftover, isEmptyNow) = synchronized(batchCallbackLock) {
                callbacks.remove(finalId) to callbacks.isEmpty()
            }
            if (isEmptyNow && cloudJob?.isActive != true && !hasActiveSystemStreamInFlight()) {
                clearQueueStartWatchdog()
                _speaking.value = false
                abandonDuckFocus()
            }
            (leftover ?: onDone).invoke()
        }
    }

    private fun speakWithCloud(
        text: String,
        onDone: () -> Unit,
        fallbackToSystem: Boolean = false,
        sidOverride: Int = SolLocalNeuralTts.USE_PREFERRED_SID,
        managed: ManagedMediaSelection? = null,
    ) {
        if (isShutdown) {
            onDone()
            return
        }
        cancelSystemSpeechCallbacks()
        stopCloud()
        val gen = playbackGen.incrementAndGet()
        cloudCompletion = onDone
        _speaking.value = true
        cloudJob = cloudScope.launch {
            var handedOffToSystem = false
            try {
                if (managed != null) {
                    val app = appContext as SolNextApp
                    for (chunk in SolFreeCloudVoiceClient.splitForSynthesis(text)) {
                        if (!isActive || isShutdown || playbackGen.get() != gen) break
                        val audio = managed.synthesizeAudio(app, chunk)
                        if (!isActive || isShutdown || playbackGen.get() != gen || !managed.isCurrent(app)) break
                        acquireDuckFocus()
                        if (!playEncodedAudio(audio, gen)) break
                    }
                    return@launch
                }
                val playedCloud = playByokOrLegacyCloudTts(text, gen, sidOverride = sidOverride)
                if (!playedCloud && playbackGen.get() == gen && !isShutdown && fallbackToSystem) {
                    if (playbackGen.get() == gen) cloudCompletion = null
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
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Exception) {
                if (managed == null) throw error
                Log.w("SolVoiceTts", "Managed speech stopped: " + error.javaClass.simpleName)
            } finally {
                if (!handedOffToSystem) {
                    if (playbackGen.get() == gen) cloudCompletion = null
                    val noCallbacks = synchronized(batchCallbackLock) { callbacks.isEmpty() }
                    if (noCallbacks && playbackGen.get() == gen) {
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
     * then built-in zero-config Free Cloud Natural TTS (`SolFreeCloudVoice`),
     * otherwise tries legacy `cloudSynth` PCM24k callback (for ROMs without system TTS).
     */
    private suspend fun playByokOrLegacyCloudTts(
        text: String,
        gen: Int,
        sidOverride: Int = SolLocalNeuralTts.USE_PREFERRED_SID,
    ): Boolean {
        val cfg = realtimeVoiceConfig()
        if (cfg?.engineMode == SolVoiceEngineMode.LOCAL_ONLY) return false
        val chunks = SolFreeCloudVoiceClient.splitForSynthesis(text)
        if (chunks.size > 1 && (cfg?.hasCloudTtsConfigured == true || cfg?.useBuiltInFreeCloudVoice == true)) {
            var playedAny = false
            for ((idx, chunk) in chunks.withIndex()) {
                if (!currentCoroutineContext().isActive || playbackGen.get() != gen) return playedAny
                val encodedChunk = fetchPreferredCloudAudio(chunk, gen, sidOverride = sidOverride)
                if (!currentCoroutineContext().isActive || playbackGen.get() != gen) return playedAny
                val played = if (encodedChunk != null && encodedChunk.isNotEmpty()) {
                    acquireDuckFocus()
                    playEncodedAudio(encodedChunk, gen)
                } else {
                    false
                }
                if (!played) {
                    if (!playedAny) return false
                    val remaining = chunks.subList(idx, chunks.size).joinToString("")
                    if (remaining.isNotBlank() && currentCoroutineContext().isActive && playbackGen.get() == gen) {
                        speakClauseBlockingViaSystemTts(remaining, gen)
                    }
                    return true
                }
                playedAny = true
            }
            return playedAny
        }
        val encoded = fetchPreferredCloudAudio(text, gen, sidOverride = sidOverride)
        if (!currentCoroutineContext().isActive || playbackGen.get() != gen) return false
        if (encoded != null && encoded.isNotEmpty()) {
            acquireDuckFocus()
            return playEncodedAudio(encoded, gen)
        }
        if (cfg != null && (cfg.hasCloudTtsConfigured || cfg.useBuiltInFreeCloudVoice)) {
            // A configured or built-in cloud provider failure falls back directly to system speech.
            return false
        }
        val trackCall: (Call) -> Unit = { call ->
            activeCloudCall.set(call)
            activeCloudCalls.add(call)
            if (playbackGen.get() != gen || isShutdown) call.cancel()
        }
        val legacyPcm = try {
            runCatching { cancellableCloudSynth(text, trackCall) }.getOrNull()
        } finally {
            activeCloudCall.getAndSet(null)?.let { activeCloudCalls.remove(it) }
        }
        if (!currentCoroutineContext().isActive || playbackGen.get() != gen) return false
        if (legacyPcm != null && legacyPcm.size >= 2) {
            acquireDuckFocus()
            return playPcm24k(legacyPcm, gen)
        }
        return false
    }

    /** Fetches encoded MP3/WAV audio from BYOK Cloud TTS or Built-In Free Cloud Natural TTS with cancellation tracking. */
    private fun fetchPreferredCloudAudio(
        text: String,
        gen: Int,
        sidOverride: Int = SolLocalNeuralTts.USE_PREFERRED_SID,
    ): ByteArray? {
        if (playbackGen.get() != gen || isShutdown) return null
        val cfg = realtimeVoiceConfig() ?: return null
        var trackedCall: Call? = null
        val trackCall: (Call) -> Unit = { call ->
            trackedCall = call
            activeCloudCall.set(call)
            activeCloudCalls.add(call)
            if (playbackGen.get() != gen || isShutdown) call.cancel()
        }
        return try {
            when {
                cfg.hasCloudTtsConfigured ->
                    runCatching { fetchByokCloudTtsAudio(text, cfg, sidOverride, trackCall) }.getOrNull()
                cfg.useBuiltInFreeCloudVoice && !SolFreeCloudVoice.isTtsCoolingDown() -> {
                    val effectiveSid = if (sidOverride >= 0) SolLocalNeuralTts.normalizeVoiceSid(sidOverride) else activeVoiceSid()
                    runCatching {
                        SolFreeCloudVoice.synthesizeSpeech(
                            text = text,
                            sid = effectiveSid,
                            speed = speechRate,
                            onCall = trackCall,
                        )
                    }.getOrNull()
                }
                else -> null
            }
        } finally {
            trackedCall?.let { call ->
                activeCloudCalls.remove(call)
                activeCloudCall.compareAndSet(call, null)
            }
        }
    }

    /** Fetches MP3/WAV audio from user-configured BYOK Cloud TTS (OpenAI-compatible or Doubao/Volcengine native). */
    private fun fetchByokCloudTtsAudio(
        text: String,
        cfg: SolRealtimeVoiceConfig,
        sidOverride: Int,
        onCall: (Call) -> Unit,
    ): ByteArray? {
        val effectiveSid = if (sidOverride >= 0) SolLocalNeuralTts.normalizeVoiceSid(sidOverride) else activeVoiceSid()
        return fetchCloudTtsAudioBytes(
            text = text,
            cfg = cfg,
            sid = effectiveSid,
            speed = speechRate,
            responseFormat = "mp3",
            onCall = onCall,
        )
    }

    /** Plays MP3/WAV bytes in-memory via Android `MediaPlayer` + `MediaDataSource` with instant `stop()` support. */
    private suspend fun playEncodedAudio(audioBytes: ByteArray, gen: Int): Boolean {
        val done = CompletableDeferred<Boolean>()
        var mp: MediaPlayer? = null
        try {
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(playbackUsage)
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
            val durationMs = runCatching { player.duration.toLong() }.getOrDefault(0L)
            // Missing completion events are common on route changes. A started clip must not be replayed.
            return withTimeoutOrNull(if (durationMs > 0) durationMs + 3_000L else 90_000L) { done.await() } ?: true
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

    private suspend fun playPcm24k(pcm: ByteArray, gen: Int): Boolean {
        val minBuf = AudioTrack.getMinBufferSize(24_000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            .coerceAtLeast(9_600)
        val track = createSpeechAudioTrack(24_000, minBuf * 2) ?: return false
        synchronized(mediaLock) {
            if (playbackGen.get() != gen) {
                runCatching { track.release() }
                return false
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
            if (playbackGen.get() == gen && off > 0) {
                // AudioTrack's write() only promises that data has been queued. Allow the actual
                // 2 * minBuf buffer to drain, with a bounded escape for a disconnected headset.
                withTimeoutOrNull((minBuf * 1_000L / 24_000L + 500L).coerceIn(600L, 3_000L)) {
                    while (playbackGen.get() == gen && track.playbackHeadPosition < off / 2) delay(10L)
                }
            }
            return off > 0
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
                        .setUsage(playbackUsage)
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
        if (!communicationMode) runCatching {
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
    fun startStreamingSession(
        onDrained: (() -> Unit)? = null,
        onAllDone: () -> Unit,
    ): StreamHandle {
        SolLocalNeuralTts.stopActivePreview()
        gate.takePending()?.second?.let { main.post(it) }
        cancelSystemSpeechCallbacks()
        stopCloud()
        val gen = playbackGen.incrementAndGet()
        val onceDone = onceOnMain(onAllDone)
        val drain = StreamDrainSignal {
            _speaking.value = false
            abandonDuckFocus()
            onDrained?.invoke()
        }
        if (isShutdown) {
            onceDone()
            return StreamHandle(channel = null, systemSession = null, gen = gen)
        }

        // Cloud TTS streaming path (BYOK Cloud TTS or Built-In Free Cloud Natural TTS) with
        // strictly bounded parallel clause prefetch (at most 2 audio buffers in flight; zero inter-clause gap)
        // + automatic fallback to Android TextToSpeech.
        val managed = (appContext as? SolNextApp)?.managedVoice("speech")
        if (managed != null || isAnyCloudTtsActive()) {
            if (managed == null) warmUp()
            val prefetchJob = SupervisorJob()
            cloudPrefetchJob = prefetchJob
            val prefetchScope = CoroutineScope(prefetchJob + Dispatchers.IO)
            val textQueue = Channel<String>(capacity = MAX_PENDING_STREAM_CLAUSES)
            val prefetchedQueue = Channel<PrefetchedCloudClause>(capacity = MAX_PREFETCHED_AUDIO_BUFFERS)
            streamChannel = textQueue
            cloudCompletion = onceDone
            prefetchScope.launch {
                try {
                    for (clause in textQueue) {
                        if (!isActive || playbackGen.get() != gen) break
                        val subChunks = SolFreeCloudVoiceClient.splitForSynthesis(clause)
                        if (subChunks.isEmpty()) {
                            postDrain(gen, drain.consumed(all = false))
                            continue
                        }
                        for ((idx, chunk) in subChunks.withIndex()) {
                            if (!isActive || playbackGen.get() != gen) break
                            if (idx > 0) drain.admit()
                            // Paid speech starts only when playback reaches this clause.
                            val start = if (managed != null) CoroutineStart.LAZY else CoroutineStart.DEFAULT
                            val deferred = prefetchScope.async(Dispatchers.IO, start = start) {
                                prefetchSemaphore.withPermit {
                                    if (playbackGen.get() != gen || isShutdown) null
                                    else if (managed != null) managed.synthesizeAudio(appContext as SolNextApp, chunk)
                                    else fetchPreferredCloudAudio(chunk, gen)
                                }
                            }
                            prefetchedQueue.send(PrefetchedCloudClause(chunk, deferred))
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } finally {
                    prefetchedQueue.close()
                }
            }
            cloudJob = cloudScope.launch {
                try {
                    for (item in prefetchedQueue) {
                        if (!isActive || playbackGen.get() != gen) break
                        _speaking.value = true
                        val encoded = try {
                            item.audio.await()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            null
                        }
                        if (managed != null && !managed.isCurrent(appContext as SolNextApp)) break
                        val cloudOk = if (encoded != null && encoded.isNotEmpty() && isActive && playbackGen.get() == gen) {
                            acquireDuckFocus()
                            try {
                                playEncodedAudio(encoded, gen)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                false
                            }
                        } else {
                            false
                        }
                        if (!cloudOk && managed != null) break
                        if (!cloudOk && isActive && playbackGen.get() == gen) {
                            // Automatic seamless fallback to Android built-in TextToSpeech for this clause!
                            speakClauseBlockingViaSystemTts(item.text, gen)
                        }
                        if (isActive && playbackGen.get() == gen) postDrain(gen, drain.consumed(all = false))
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } finally {
                    prefetchJob.cancel()
                    if (cloudPrefetchJob === prefetchJob) cloudPrefetchJob = null
                    if (streamChannel === textQueue) {
                        streamChannel = null
                        cloudCompletion = null
                    }
                    textQueue.close()
                    prefetchedQueue.close()
                    val noCallbacks = synchronized(batchCallbackLock) { callbacks.isEmpty() }
                    if (noCallbacks && playbackGen.get() == gen) {
                        _speaking.value = false
                        abandonDuckFocus()
                    }
                    onceDone()
                }
            }
            return StreamHandle(
                channel = textQueue,
                systemSession = null,
                gen = gen,
                cloudDrain = drain,
            )
        }

        // Default Mode: Direct Android built-in TextToSpeech sentence-chunked streaming (QUEUE_ADD)
        val sysSession = SystemStreamSession(gen = gen, drain = drain, onAllDone = onceDone)
        synchronized(streamLock) {
            activeSystemStream = sysSession
        }
        if (gate.currentState == TtsInitGate.State.IDLE && gate.beginWarmUp()) {
            beginEngineBind()
        }
        return StreamHandle(channel = null, systemSession = sysSession, gen = gen)
    }

    private fun postDrain(gen: Int, drained: (() -> Unit)?) {
        if (drained == null) return
        main.post { if (playbackGen.get() == gen && !isShutdown) drained() }
    }

    private suspend fun speakClauseBlockingViaSystemTts(clause: String, gen: Int) {
        while (gate.currentState == TtsInitGate.State.INITIALIZING && playbackGen.get() == gen) delay(15)
        val done = CompletableDeferred<Unit>()
        main.post {
            if (playbackGen.get() != gen || isShutdown) {
                done.complete(Unit)
                return@post
            }
            if (gate.currentState == TtsInitGate.State.READY && tts != null) {
                speakWithSystemEngine(clause, onDone = { done.complete(Unit) }, streamGen = gen)
            } else {
                done.complete(Unit)
            }
        }
        done.await()
    }

    private fun enqueueSystemStreamClause(session: SystemStreamSession, clause: String): Boolean {
        synchronized(streamLock) {
            if (activeSystemStream !== session || session.completed || playbackGen.get() != session.gen) return false
            if (gate.currentState == TtsInitGate.State.UNAVAILABLE) return false
            if (!session.admit(clause)) return false
        }
        flushBufferedSystemStream()
        return true
    }

    private fun dispatchSingleSystemStreamClause(session: SystemStreamSession, clause: String) {
        val primaryEngine = tts ?: return
        val sentences = splitIntoSentences(clause).ifEmpty { listOf(clause) }
        val effectiveSid = activeVoiceSid()
        val firstLocale = resolveTargetLocale(appContext, sentences.first(), preferEnglishOverride = null)
        // Pin one engine for all clauses, including while a second voice engine is warming up.
        val engine = session.engine ?: resolveEngineForSid(primaryEngine, firstLocale, effectiveSid).also { session.engine = it }
        for (sentence in sentences) {
            val isFirstInSession: Boolean
            val id = "sol_stream_${session.gen}_${utteranceSeq.incrementAndGet()}"
            synchronized(streamLock) {
                if (activeSystemStream !== session || session.completed || playbackGen.get() != session.gen) return
                isFirstInSession = !session.startedAny
                session.startedAny = true
                session.inFlightIds.add(id)
            }
            acquireDuckFocus()
            if (isFirstInSession) {
                val targetLocale = resolveTargetLocale(appContext, sentence, preferEnglishOverride = null)
                applyVoicePreferences(engine, targetLocale = targetLocale, sidOverride = effectiveSid)
            }
            if (playbackGen.get() != session.gen || !isSystemStreamUtteranceInFlight(id)) return
            val mode = if (isFirstInSession) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1f) }
            // Pre-register watchdog budget BEFORE engine.speak() so instant binder onStart() never misses it.
            pendingWatchdogDurationsMs[id] = estimateMaxSpeechMs(sentence)
            val rc = runCatching { engine.speak(sentence, mode, params, id) }.getOrDefault(TextToSpeech.ERROR)
            if (rc == TextToSpeech.SUCCESS) {
                if (isSystemStreamUtteranceInFlight(id)) _speaking.value = true
                // The previous clause may already be done before the next model token arrives.
                if (synchronized(streamLock) { session.inFlightIds.firstOrNull() == id } && pendingWatchdogDurationsMs.containsKey(id)) {
                    armQueueStartWatchdog(id)
                }
            } else {
                pendingWatchdogDurationsMs.remove(id)
                finish(id)
            }
        }
    }

    private fun flushBufferedSystemStream() {
        val session = synchronized(streamLock) {
            val s = activeSystemStream ?: return
            if (s.dispatching || s.completed || gate.currentState != TtsInitGate.State.READY || tts == null) return
            s.dispatching = true
            s
        }
        // A single drainer serializes clauses crossing onInit. Marking it active prevents a synchronous
        // binder completion for clause 1 from consuming the completion callback before clause 2 is sent.
        while (true) {
            val clause = synchronized(streamLock) {
                if (activeSystemStream !== session || session.completed) return
                session.pendingClauses.removeFirstOrNull().also { if (it == null) session.dispatching = false }
            } ?: break
            dispatchSingleSystemStreamClause(session, clause)
        }
        checkCompleteSystemStream(session)
    }

    private fun failBufferedSystemStream() {
        val cb = synchronized(streamLock) {
            val s = activeSystemStream ?: return
            activeSystemStream = null
            s.drain?.close()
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
            if (session.drained()) {
                session.completed = true
                activeSystemStream = null
                session.onAllDone
            } else {
                if (session.idle()) postDrain(session.gen, session.drain?.consumed(all = true))
                null
            }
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
        private val cloudDrain: StreamDrainSignal? = null,
    ) {
        private val spokenText = SpokenTextFilter()

        @Synchronized fun enqueue(clause: String): Boolean {
            if (playbackGen.get() != gen) return false
            val clean = spokenText.clean(clause)
            if (clean.isEmpty()) return false
            if (channel != null) {
                cloudDrain?.admit()
                val sent = channel.trySend(clean).isSuccess
                if (!sent) cloudDrain?.consumed(all = false)
                return sent
            }
            if (systemSession != null) {
                return enqueueSystemStreamClause(systemSession, clean)
            }
            return false
        }

        @Synchronized fun finish() {
            cloudDrain?.close()
            channel?.close()
            if (systemSession != null) {
                synchronized(streamLock) {
                    if (activeSystemStream === systemSession) {
                        systemSession.drain?.close()
                        systemSession.finished = true
                    }
                }
                checkCompleteSystemStream(systemSession)
            }
        }
    }

    private fun stopCloud() {
        playbackGen.incrementAndGet()
        val completion = cloudCompletion
        cloudCompletion = null
        streamChannel?.close()
        streamChannel = null
        cloudPrefetchJob?.cancel()
        cloudPrefetchJob = null
        cloudJob?.cancel()
        activeCloudCall.getAndSet(null)?.cancel()
        activeCloudCalls.toList().forEach { runCatching { it.cancel() } }
        activeCloudCalls.clear()
        cloudJob = null
        completion?.let { main.post(it) }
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
        if (communicationMode) return // The call router owns audio focus for the entire duplex session.
        synchronized(focusLock) {
            val mgr = audioManager ?: return
            if (duckFocusRequest != null) return
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(playbackUsage)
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
        runCatching { altMaleTts?.shutdown() }
        altMaleTts = null
        altMaleTtsReady = false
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

    internal enum class VoiceGender { MALE, FEMALE, UNKNOWN }

    internal data class SelectedVoice(
        val voice: Voice?,
        val gender: VoiceGender,
    )

    companion object {
        private const val TAG = "SolVoiceTts"
        private const val INIT_TIMEOUT_MS = 5_000L
        private const val QUEUE_START_TIMEOUT_MS = 15_000L
        private const val MAX_PENDING_STREAM_CLAUSES = 32
        private const val MAX_PREFETCHED_AUDIO_BUFFERS = 2
        private const val DOUBAO_NATIVE_TTS_ENDPOINT = "https://openspeech.bytedance.com/api/v1/tts"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val cloudTtsJson = Json { ignoreUnknownKeys = true; isLenient = true }

        internal fun isLanguageUsable(code: Int): Boolean =
            code != TextToSpeech.LANG_MISSING_DATA && code != TextToSpeech.LANG_NOT_SUPPORTED && code >= 0

        /** Evaluates whether TTS has usable voice data for Chinese or at least the system default locale. */
        internal fun evaluateLocaleSupport(zhCnResult: Int, zhResult: Int, defaultResult: Int): LocaleSupport {
            val hasZh = isLanguageUsable(zhCnResult) || isLanguageUsable(zhResult)
            val usable = hasZh || isLanguageUsable(defaultResult)
            return LocaleSupport(usable = usable, hasChinese = hasZh)
        }

        /**
         * Resolves the best Android TTS [Locale] for speaking [text] under the user's currently selected app language.
         * Ensures switching Sol Next to English / Japanese / Korean / European / Arabic etc. IMMEDIATELY switches
         * TTS speech synthesis voice & locale too, while respecting explicit script signals in [text].
         */
        fun resolveTargetLocale(
            context: Context,
            text: String,
            preferEnglishOverride: Boolean? = null,
        ): Locale {
            if (preferEnglishOverride == true) return Locale.US
            val appLocale = runCatching {
                val solApp = context.applicationContext as? ai.sol.next.SolNextApp
                if (solApp != null) {
                    ai.sol.next.i18n.SolI18n.resolveForContext(solApp, solApp.settings.appLanguage.value).toSpeechLocale()
                } else {
                    Locale.getDefault()
                }
            }.getOrDefault(Locale.getDefault())

            val clean = text.trim()
            if (clean.isEmpty()) return appLocale

            val hasKana = clean.any { it in '\u3040'..'\u30FF' }
            val hasHangul = clean.any { it in '\uAC00'..'\uD7AF' }
            val hasCyrillic = clean.any { it in '\u0400'..'\u04FF' }
            val hasArabic = clean.any { it in '\u0600'..'\u06FF' }
            val hasHebrew = clean.any { it in '\u0590'..'\u05FF' }
            val hasDevanagari = clean.any { it in '\u0900'..'\u097F' }
            val hasBengali = clean.any { it in '\u0980'..'\u09FF' }
            val hasTamil = clean.any { it in '\u0B80'..'\u0BFF' }
            val hasThai = clean.any { it in '\u0E00'..'\u0E7F' }
            val hasGreek = clean.any { it in '\u0370'..'\u03FF' }
            val hasHan = clean.any { it in '\u4E00'..'\u9FFF' }
            val hasLatin = clean.any { it in 'A'..'Z' || it in 'a'..'z' }

            return when {
                hasKana -> Locale.JAPAN
                hasHangul -> Locale.KOREA
                hasHebrew -> Locale.forLanguageTag("he-IL")
                hasArabic -> when (appLocale.language.lowercase(Locale.ROOT)) {
                    "fa" -> Locale.forLanguageTag("fa-IR")
                    "ur" -> Locale.forLanguageTag("ur-PK")
                    else -> Locale.forLanguageTag("ar-SA")
                }
                hasDevanagari -> Locale.forLanguageTag("hi-IN")
                hasBengali -> Locale.forLanguageTag("bn-BD")
                hasTamil -> Locale.forLanguageTag("ta-IN")
                hasThai -> Locale.forLanguageTag("th-TH")
                hasGreek -> Locale.forLanguageTag("el-GR")
                hasCyrillic -> if (appLocale.language.equals("uk", ignoreCase = true)) Locale.forLanguageTag("uk-UA") else Locale.forLanguageTag("ru-RU")
                hasHan -> if (appLocale.toLanguageTag().contains("TW", ignoreCase = true) || appLocale.toLanguageTag().contains("Hant", ignoreCase = true)) {
                    Locale.TRADITIONAL_CHINESE
                } else {
                    Locale.SIMPLIFIED_CHINESE
                }
                !appLocale.language.equals("zh", ignoreCase = true) -> appLocale
                hasLatin -> Locale.US
                else -> appLocale
            }
        }

        private val FEMALE_WORD_REGEX = Regex(
            """(?<![a-z])(female|woman|girl|nv|nvsheng|smtf|f0\d|f\d{2}|chn[-_]f\d*)(?![a-z])""",
            RegexOption.IGNORE_CASE,
        )
        private val MALE_WORD_REGEX = Regex(
            """(?<![a-z])(male|man|boy|nan|nansheng|smtm|m0\d|m\d{2}|chn[-_]m\d*)(?![a-z])""",
            RegexOption.IGNORE_CASE,
        )
        private val KNOWN_FEMALE_TOKENS = listOf(
            "female", "-ccc-", "-cce-", "-ctc-", "-cte-", "-x-ccc", "-x-cce", "-x-ctc", "-x-cte",
            "-x-zhc", "-x-zhf", "smtf", "-f-", "_f", "xiaoxiao", "xiaoyi", "xiaohan", "xiaomo",
            "xiaoxuan", "xiaoyan", "xiaomeng", "xiaorui", "xiaoshuang", "xiaoyou", "xiaozhen",
            "tingting", "lili", "meijia", "sinji", "huihui", "yaoyao", "yating", "hanmei",
            "shimmer", "nova", "coral", "sage", "cherry",
        )
        private val KNOWN_MALE_TOKENS = listOf(
            "-ccd-", "-ssa-", "-ctd-", "-x-ccd", "-x-ssa", "-x-ctd", "-x-zhd", "-x-zhm", "-sfd-",
            "smtm", "-m-", "_m", "yunxi", "yunjian", "yunyang", "yunze", "yunhao", "yunfeng",
            "yunjie", "yunzhou", "kangkang", "xiaofeng", "xiaoyu", "xiaotian", "yifeng", "jiuxu",
            "duxy", "duyy", "boman", "xda", "onyx", "echo", "ash", "fenrir", "charon", "orus",
            "ethan",
        )

        /**
         * Accurately classifies an Android TTS voice's gender from both `Voice.name` and `Voice.features`,
         * strictly preventing the classic `"female".contains("male") == true` false positive on Samsung SMT / OEM ROMs
         * and recognizing Google TTS (`cmn-cn-x-ccd` / `cmn-cn-x-ssa`), Samsung (`smtm` / `m00`), Microsoft (`yunxi`/`yunjian`),
         * and Chinese OEM male voices.
         */
        internal fun classifyVoiceGender(name: String, features: Set<String>? = null): VoiceGender {
            if (!features.isNullOrEmpty()) {
                for (rawFeat in features) {
                    val f = rawFeat.trim().lowercase(Locale.ROOT)
                    if (f == "female" || f.contains("gender=female") || f.contains("gender:female") || f.endsWith("_female")) {
                        return VoiceGender.FEMALE
                    }
                    if (f == "male" || f.contains("gender=male") || f.contains("gender:male") || f.endsWith("_male")) {
                        return VoiceGender.MALE
                    }
                }
            }
            val low = name.trim().lowercase(Locale.ROOT)
            if (low.isEmpty()) return VoiceGender.UNKNOWN
            // Always check FEMALE signatures FIRST so `"female"` can NEVER match `"male"`!
            if (FEMALE_WORD_REGEX.containsMatchIn(low) ||
                KNOWN_FEMALE_TOKENS.any { tok ->
                    if (tok == "_f") low.endsWith("_f") else low.contains(tok)
                }
            ) {
                return VoiceGender.FEMALE
            }
            if (MALE_WORD_REGEX.containsMatchIn(low) ||
                KNOWN_MALE_TOKENS.any { tok ->
                    if (tok == "_m") low.endsWith("_m") else low.contains(tok)
                }
            ) {
                return VoiceGender.MALE
            }
            return VoiceGender.UNKNOWN
        }

        /**
         * Adaptive rate & pitch prosody per voice preset:
         * - When a genuine `VoiceGender.MALE` voice is selected for `沉稳男声`, keep natural baritone prosody (`0.96 / 0.95`).
         * - When the ROM only installs female/neutral voices, apply deep baritone calibration (`0.92 / 0.65`)
         *   so `沉稳男声` is unmistakably a calm male voice instead of sounding female!
         */
        internal fun resolvePresetProsody(sid: Int, selectedGender: VoiceGender): Pair<Float, Float> =
            when (SolLocalNeuralTts.normalizeVoiceSid(sid)) {
                SolLocalNeuralTts.SID_ZH_FEMALE_WARM -> 0.96f to 1.05f
                SolLocalNeuralTts.SID_ZH_MALE_CALM -> if (selectedGender == VoiceGender.MALE) {
                    0.96f to 0.95f
                } else {
                    0.92f to 0.65f
                }
                SolLocalNeuralTts.SID_EN_SOL -> 1.02f to 1.00f
                else -> 1.00f to 1.00f
            }

        /** Maps cloud TTS voice names cleanly when the user selects `沉稳男声` so BYOK Cloud TTS also speaks in a male timbre. */
        internal fun resolveCloudVoiceForSid(configuredVoice: String, sid: Int, baseUrl: String): String {
            val clean = configuredVoice.trim()
            val normSid = SolLocalNeuralTts.normalizeVoiceSid(sid)
            if (normSid != SolLocalNeuralTts.SID_ZH_MALE_CALM) {
                return clean.ifBlank { SolRealtimeVoiceConfig.DEFAULT_CLOUD_TTS_VOICE }
            }
            // If the user explicitly typed a male voice name, preserve it verbatim!
            if (clean.isNotEmpty() && classifyVoiceGender(clean) == VoiceGender.MALE) {
                return clean
            }
            val lowUrl = baseUrl.lowercase(Locale.ROOT)
            return when {
                lowUrl.contains("volces") || lowUrl.contains("bytedance") || clean.startsWith("zh_female_", ignoreCase = true) ->
                    "zh_male_yunzhou_jupiter_bigtts"
                lowUrl.contains("dashscope") || lowUrl.contains("aliyun") ->
                    "Ethan"
                lowUrl.contains("googleapis") || lowUrl.contains("gemini") ->
                    "Charon"
                else -> "onyx"
            }
        }

        /**
         * Selects the highest-quality local offline Android system TTS voice for [targetLocale] (any of the 26 app languages),
         * prioritizing verified gender match (`preferMale`), `!isNetworkConnectionRequired`, quality, and country match.
         */
        internal fun selectBestLocalVoiceWithGender(
            engine: TextToSpeech,
            targetLocale: Locale,
            preferMale: Boolean = false,
            offlineOnly: Boolean = false,
        ): SelectedVoice {
            val voices = runCatching { engine.voices?.toList().orEmpty() }.getOrDefault(emptyList())
            if (voices.isEmpty()) return SelectedVoice(null, VoiceGender.UNKNOWN)
            val targetLang = targetLocale.language.lowercase(Locale.ROOT)
            val targetCountry = targetLocale.country.uppercase(Locale.ROOT)
            val candidates = voices.filter { v ->
                if (offlineOnly && v.isNetworkConnectionRequired) return@filter false
                val vLang = v.locale?.language?.lowercase(Locale.ROOT)
                vLang == targetLang || (targetLang == "id" && vLang == "in") || (targetLang == "he" && vLang == "iw")
            }
            if (candidates.isEmpty()) return SelectedVoice(null, VoiceGender.UNKNOWN)
            var bestVoice: Voice? = null
            var bestGender = VoiceGender.UNKNOWN
            var bestScore = Int.MIN_VALUE
            for (v in candidates) {
                var score = 0
                if (!v.isNetworkConnectionRequired) score += 1_000
                score += v.quality
                score -= v.latency / 10
                val loc = v.locale
                if (targetCountry.isNotBlank() && loc?.country.equals(targetCountry, ignoreCase = true)) score += 140
                if (targetLang == "zh" && targetCountry.isBlank() && loc?.country.equals("CN", ignoreCase = true)) score += 120
                if (targetLang == "en" && targetCountry.isBlank() && loc?.country.equals("US", ignoreCase = true)) score += 120
                val name = v.name.lowercase(Locale.ROOT)
                if (name.contains("neural") || name.contains("wavenet") || name.contains("hd") || name.contains("local")) {
                    score += 80
                }
                val feats = runCatching { v.features }.getOrNull()
                val gender = classifyVoiceGender(v.name, feats)
                if (preferMale) {
                    when (gender) {
                        VoiceGender.MALE -> score += 1_500
                        VoiceGender.FEMALE -> score -= 1_200
                        VoiceGender.UNKNOWN -> Unit
                    }
                } else {
                    when (gender) {
                        VoiceGender.FEMALE -> score += 260
                        VoiceGender.MALE -> score -= 350
                        VoiceGender.UNKNOWN -> Unit
                    }
                }
                if (score > bestScore) {
                    bestScore = score
                    bestVoice = v
                    bestGender = gender
                }
            }
            return SelectedVoice(bestVoice, bestGender)
        }

        internal fun selectBestLocalVoice(
            engine: TextToSpeech,
            targetLocale: Locale,
            preferMale: Boolean = false,
        ): Voice? = selectBestLocalVoiceWithGender(engine, targetLocale, preferMale).voice

        /** Legacy 2-way overload preserved for unit test compatibility. */
        internal fun selectBestLocalVoice(
            engine: TextToSpeech,
            preferEnglish: Boolean,
            preferMale: Boolean = false,
        ): Voice? = selectBestLocalVoice(
            engine = engine,
            targetLocale = if (preferEnglish) Locale.US else Locale.SIMPLIFIED_CHINESE,
            preferMale = preferMale,
        )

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
            speed: Float = SolRealtimeVoiceConfig.DEFAULT_TTS_SPEECH_RATE,
        ): String = buildJsonObject {
            put("model", model.trim().ifBlank { SolRealtimeVoiceConfig.DEFAULT_CLOUD_TTS_MODEL })
            put("voice", voice.trim().ifBlank { SolRealtimeVoiceConfig.DEFAULT_CLOUD_TTS_VOICE })
            put("input", input)
            put("response_format", responseFormat)
            put("speed", speed.coerceIn(0.25f, 4.0f).toDouble())
        }.toString()

        internal fun isDoubaoNativeTtsEndpoint(cfg: SolRealtimeVoiceConfig): Boolean {
            val base = cfg.cloudTtsBaseUrl.trim().lowercase(Locale.ROOT)
            if (base.contains("/audio/speech") || base.contains("/compatible-mode")) return false
            return cfg.cloudTtsProvider == SolTtsProvider.DOUBAO_TTS ||
                base.contains("openspeech.bytedance.com") ||
                base.contains("/api/v1/tts") ||
                base.contains("/api/v3/tts")
        }

        internal fun resolveDoubaoTtsUrl(baseUrl: String): String {
            val clean = baseUrl.trim().trimEnd('/')
            if (clean.contains("/api/v1/tts", ignoreCase = true) || clean.contains("/api/v3/tts", ignoreCase = true)) {
                return clean
            }
            if (clean.contains("openspeech.bytedance.com", ignoreCase = true) || clean.isEmpty()) {
                return DOUBAO_NATIVE_TTS_ENDPOINT
            }
            return "$clean/api/v1/tts"
        }

        internal fun parseDoubaoAppAndToken(apiKey: String, configuredAppId: String): Pair<String, String> {
            val rawKey = apiKey.trim()
            val sepIdx = rawKey.indexOfFirst { it == ':' || it == '|' }
            return if (sepIdx > 0 && sepIdx < rawKey.lastIndex) {
                rawKey.substring(0, sepIdx).trim() to rawKey.substring(sepIdx + 1).trim()
            } else {
                configuredAppId.trim() to rawKey
            }
        }

        /**
         * Unified BYOK Cloud TTS fetcher supporting both OpenAI-compatible `/v1/audio/speech`
         * and Volcengine/Doubao OpenSpeech HTTP TTS (`/api/v1/tts`) with user speech rate applied.
         */
        internal fun fetchCloudTtsAudioBytes(
            text: String,
            cfg: SolRealtimeVoiceConfig,
            sid: Int,
            speed: Float = cfg.ttsSpeechRate,
            responseFormat: String = "mp3",
            onCall: ((Call) -> Unit)? = null,
        ): ByteArray? {
            val cleanText = text.trim()
            if (cleanText.isEmpty()) return null
            val clampedSpeed = speed.coerceIn(0.5f, 2.0f)
            val resolvedVoice = resolveCloudVoiceForSid(cfg.cloudTtsVoice, sid, cfg.cloudTtsBaseUrl)

            if (isDoubaoNativeTtsEndpoint(cfg)) {
                val url = resolveDoubaoTtsUrl(cfg.cloudTtsBaseUrl)
                if (!SolCloudAsrClient.isAllowedAsrUrl(url)) return null
                val (appId, token) = parseDoubaoAppAndToken(cfg.cloudTtsApiKey, cfg.volcAppId)
                if (appId.isEmpty() || token.isEmpty()) {
                    Log.w(TAG, "Doubao native TTS requires volcAppId or 'appid:token' API key -> falling back to system TTS")
                    return null
                }
                val cluster = cfg.cloudTtsModel.trim().takeIf { it.startsWith("volcano_", ignoreCase = true) }
                    ?: "volcano_tts"
                val encoding = if (responseFormat.equals("pcm", ignoreCase = true)) "pcm" else "mp3"
                val payload = buildJsonObject {
                    putJsonObject("app") {
                        put("appid", appId)
                        put("token", token)
                        put("cluster", cluster)
                    }
                    putJsonObject("user") {
                        put("uid", "sol_next_user")
                    }
                    putJsonObject("audio") {
                        put("voice_type", resolvedVoice)
                        put("encoding", encoding)
                        put("speed_ratio", clampedSpeed.toDouble())
                        put("rate", 24000)
                    }
                    putJsonObject("request") {
                        put("reqid", UUID.randomUUID().toString())
                        put("text", cleanText)
                        put("operation", "query")
                    }
                }.toString()
                val parsedUrl = url.toHttpUrlOrNull()
                if (parsedUrl == null || !isValidHttpHeaderToken(token)) {
                    Log.w(TAG, "Doubao native TTS rejected invalid URL or header token -> falling back to system TTS")
                    return null
                }
                var activeCall: Call? = null
                return runCatching {
                    val req = Request.Builder()
                        .url(parsedUrl)
                        .header("Authorization", "Bearer;$token")
                        .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                        .build()
                    SolCloudAsrClient.sharedVoiceHttp.newCall(req).also { activeCall = it; onCall?.invoke(it) }.execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            Log.w(TAG, "Doubao native TTS HTTP ${resp.code}: ${raw.take(120)} -> falling back to system TTS")
                            return null
                        }
                        val obj = runCatching { cloudTtsJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                            ?: return null
                        val code = (obj["code"] as? JsonPrimitive)?.content?.toIntOrNull()
                        if (code != null && code != 3000) {
                            val errMsg = (obj["message"] as? JsonPrimitive)?.content.orEmpty()
                            Log.w(TAG, "Doubao native TTS error code=$code ($errMsg) -> falling back to system TTS")
                            return null
                        }
                        val b64 = (obj["data"] as? JsonPrimitive)?.content.orEmpty()
                        if (b64.isBlank()) return null
                        Base64.getDecoder().decode(b64).takeIf { it.size >= 4 }
                    }
                }.onFailure { err ->
                    if (activeCall?.isCanceled() != true) Log.w(TAG, "Doubao native TTS error (${err.message}) -> falling back to system TTS")
                }.getOrNull()
            }

            val url = buildCloudTtsSpeechUrl(cfg.cloudTtsBaseUrl)
            if (!SolCloudAsrClient.isAllowedAsrUrl(url)) return null
            val parsedUrl = url.toHttpUrlOrNull() ?: return null
            val key = cfg.cloudTtsApiKey.trim()
            if (key.isEmpty() || !isValidHttpHeaderToken(key)) {
                Log.w(TAG, "BYOK Cloud TTS rejected empty or non-ASCII API key -> falling back to system TTS")
                return null
            }
            val payload = buildCloudTtsRequestJson(
                model = cfg.cloudTtsModel,
                voice = resolvedVoice,
                input = cleanText,
                responseFormat = responseFormat,
                speed = clampedSpeed,
            )
            var activeCall: Call? = null
            return runCatching {
                val req = Request.Builder()
                    .url(parsedUrl)
                    .header("Authorization", "Bearer $key")
                    .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                SolCloudAsrClient.sharedVoiceHttp.newCall(req).also { activeCall = it; onCall?.invoke(it) }.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "BYOK Cloud TTS HTTP ${resp.code} -> falling back to system TTS")
                        return null
                    }
                    val minSize = if (responseFormat.equals("pcm", ignoreCase = true)) 4 else 64
                    resp.body?.bytes()?.takeIf { it.size >= minSize }
                }
            }.onFailure { err ->
                if (activeCall?.isCanceled() != true) Log.w(TAG, "BYOK Cloud TTS network error (${err.message}) -> falling back to system TTS")
            }.getOrNull()
        }

        private fun isValidHttpHeaderToken(value: String): Boolean =
            value.isNotEmpty() && value.all { ch -> ch == '\t' || ch in '\u0020'..'\u007E' }

        /** Upper bound for an utterance (~4 Chinese chars/s + 4 s slack) used as a watchdog. */
        internal fun estimateMaxSpeechMs(text: String): Long = 4_000L + text.length * 260L

        internal fun sanitize(raw: String): String = SpokenTextFilter().clean(raw)
    }
}
