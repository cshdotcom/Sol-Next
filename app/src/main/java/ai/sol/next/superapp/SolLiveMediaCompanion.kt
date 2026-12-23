/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.os.SolTouchGuardOverlay
import ai.sol.next.voice.SolLocalNeuralAsr
import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.projection.MediaProjection
import android.os.Build
import android.os.SystemClock
import android.view.Display
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.math.sqrt

/**
 * **Sol Real-Time Video & Livestream Audio Companion (`SolLiveMediaCompanion`)**
 *
 * Lets Sol listen in real time while the user watches a video or Douyin/Bilibili/Xiaohongshu
 * livestream — capturing internal app playback audio via Android 10+ `AudioPlaybackCaptureConfiguration`
 * (when `MediaProjection` is granted) or ambient speaker pickup via `AudioRecord`, transcribing
 * speech on-device with SenseVoice (`SolLocalNeuralAsr`), and interacting naturally:
 *  - **Video Watch Companion (`watch_video`)**: builds a live rolling transcript of the video so the
 *    user can ask *"他刚才说了什么？"* or *"把中间那个胖胖的男的截图下来"* anytime by voice or text.
 *  - **Douyin / Livestream Host Interaction (`live_interact`)**: listens to what the host JUST said,
 *    generates a concise, human-sounding reply tailored to the user's goal (at lowest thinking effort
 *    `low`), and either posts a respectful 1-on-1 live comment on Display 0 (with strict >= 10s
 *    natural cadence & zero gift/payment clicks!) or reads the reply aloud via `SolVoiceSpeaker`.
 */
class SolLiveMediaCompanion(private val app: SolNextApp) {

    enum class Mode { IDLE, WATCH_VIDEO, LIVE_INTERACT, LIVE_TRANSLATE }

    data class CompanionState(
        val active: Boolean = false,
        val mode: Mode = Mode.IDLE,
        val audioSource: String = "none", // "internal_playback" | "mic_speaker"
        val userGoal: String = "",
        val lastHostUtterance: String = "",
        val lastSolReply: String = "",
        val interactionsSent: Int = 0,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val asr: SolLocalNeuralAsr get() = app.sharedLocalNeuralAsr
    private val http by lazy {
        SolSharedHttp.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(18, TimeUnit.SECONDS)
            .build()
    }

    private val _state = MutableStateFlow(CompanionState())
    val state: StateFlow<CompanionState> = _state.asStateFlow()

    private val transcriptLock = Any()
    private val rollingTranscript = ArrayDeque<Pair<Long, String>>(24)

    private val sessionLock = Any()
    private val sessionGen = AtomicLong(0L)
    private val audioRecordMutex = Mutex()

    @Volatile private var activeProjection: MediaProjection? = null
    @Volatile private var listenJob: Job? = null
    @Volatile private var lastListenJob: Job? = null
    @Volatile private var lastInteractionAtMs: Long = 0L
    @Volatile private var localTtsMuteUntilMs: Long = 0L

    fun attachMediaProjection(projection: MediaProjection?) {
        activeProjection = projection
    }

    fun recentTranscriptSummary(maxLines: Int = 8): String = synchronized(transcriptLock) {
        if (rollingTranscript.isEmpty()) return ""
        rollingTranscript.takeLast(maxLines).joinToString("\n") { (_, line) -> "• $line" }
    }

    /** Returns recent live audio transcript lines captured within [maxAgeMs] for Douyin / video multimodal grounding. */
    fun recentFreshTranscript(maxLines: Int = 6, maxAgeMs: Long = 90_000L): String = synchronized(transcriptLock) {
        if (rollingTranscript.isEmpty()) return ""
        val cutoff = System.currentTimeMillis() - maxAgeMs
        rollingTranscript.filter { (ts, _) -> ts >= cutoff }
            .takeLast(maxLines)
            .joinToString("\n") { (_, line) -> "• $line" }
    }

    fun isStartRequest(task: String): Boolean {
        val low = task.trim().lowercase()
        return Regex(
            """(跟.*主播互动|和.*主播互动|听.*主播说话|听抖音主播|帮我听主播|帮我回复主播|和主播聊|跟主播聊|陪我看视频|边看视频边听|看视频帮我听|实时听.*直播|实时听.*视频|帮我听.*直播|帮我跟主播聊|开启同声传译|同声传译|中英同传|实时翻译视频|实时翻译语音|边听边翻译)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(low)
    }

    fun isTranslateRequest(task: String): Boolean {
        val low = task.trim().lowercase()
        return Regex(
            """(同声传译|中英同传|实时翻译视频|实时翻译语音|边听边翻译|live\s+translate|simultaneous\s+interpret)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(low)
    }

    fun isStopRequest(task: String): Boolean {
        val low = task.trim().lowercase()
        return Regex(
            """(停止.*互动|别跟主播聊|停掉.*直播|停止听主播|停止伴看|不用听了|关闭直播互动|停止同声传译|关闭同传|停止实时翻译)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(low)
    }

    fun isRecapRequest(task: String): Boolean {
        val low = task.trim().lowercase()
        return _state.value.active && Regex(
            """(刚才.*说什么|主播刚说|视频里刚才|总结刚才|他刚才说|刚才翻译了什么|看看字幕记录)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(low)
    }

    fun startSession(
        userGoal: String,
        interactWithHost: Boolean,
        speakFeedback: Boolean = false,
        simultaneousTranslate: Boolean = false,
    ): Pair<Boolean, String> {
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return false to "需要麦克风权限才能实时收听视频或主播语音，请先在权限设置中开启麦克风。"
        }
        val mode = when {
            simultaneousTranslate -> Mode.LIVE_TRANSLATE
            interactWithHost -> Mode.LIVE_INTERACT
            else -> Mode.WATCH_VIDEO
        }
        val sourceLabel = if (activeProjection != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "internal_playback"
        } else {
            "mic_speaker"
        }
        val trimmedGoal = userGoal.trim()
        val shouldSpeak = speakFeedback || simultaneousTranslate
        synchronized(sessionLock) {
            val gen = sessionGen.incrementAndGet()
            val prevJob = lastListenJob
            prevJob?.cancel()
            _state.value = CompanionState(
                active = true,
                mode = mode,
                audioSource = sourceLabel,
                userGoal = trimmedGoal,
            )
            val newJob = scope.launch {
                if (prevJob != null) {
                    try {
                        prevJob.cancelAndJoin()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        // Previous session already terminated
                    }
                }
                if (sessionGen.get() != gen || !currentCoroutineContext().isActive) return@launch
                runAudioListenLoop(gen, mode, trimmedGoal, shouldSpeak)
            }
            listenJob = newJob
            lastListenJob = newJob
        }
        val srcTag = if (sourceLabel == "internal_playback") "系统内录音频" else "麦克风/外放收音"
        val modeDesc = when (mode) {
            Mode.LIVE_TRANSLATE ->
                "已开启实时双语同声传译（$srcTag）。视频或对话里的外语/中文会自动逐句互译并保留字幕记录；随时说「刚才翻译了什么」查看记录，说「关闭同传」停止。"
            Mode.LIVE_INTERACT ->
                "已开启抖音/直播间实时听讲与自然互动（$srcTag）。我会实时听主播说话并按你的意图自然接话，绝不自动送礼或下单；随时说「停止互动」即可关闭。"
            else ->
                "已开启视频实时伴看收音（$srcTag）。看视频时可以随时问我「他刚才说了什么」或「把中间那个人截图下来」。"
        }
        return true to modeDesc
    }

    fun stopSession(): String {
        val wasActive: Boolean
        val jobToCancel: Job?
        synchronized(sessionLock) {
            wasActive = _state.value.active
            sessionGen.incrementAndGet()
            jobToCancel = listenJob ?: lastListenJob
            listenJob = null
            _state.value = CompanionState(active = false, mode = Mode.IDLE)
        }
        jobToCancel?.cancel()
        return if (wasActive) "已停止视频/直播间实时收音与互动，麦克风已释放。" else "当前没有进行中的直播或视频收音。"
    }

    @SuppressLint("MissingPermission")
    private suspend fun runAudioListenLoop(gen: Long, mode: Mode, userGoal: String, speakFeedback: Boolean) {
        if (sessionGen.get() != gen || !currentCoroutineContext().isActive) return
        audioRecordMutex.withLock {
            if (sessionGen.get() != gen || !currentCoroutineContext().isActive) return

            val sampleRate = 16_000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(sampleRate / 2)

            val built = buildRecorder(sampleRate, minBuf * 2) ?: run {
                synchronized(sessionLock) {
                    if (sessionGen.get() == gen) {
                        listenJob = null
                        _state.update { it.copy(active = false, mode = Mode.IDLE, audioSource = "none") }
                    }
                }
                return
            }
            var recorder = built.first
            var usingInternalPlayback = built.second
            var aec = attachAecIfMic(recorder, usingInternalPlayback)
            if (sessionGen.get() == gen) {
                _state.update {
                    it.copy(audioSource = if (usingInternalPlayback) "internal_playback" else "mic_speaker")
                }
            }

            // Decouple continuous AudioRecord frame capture from ASR + translation via a bounded channel
            // so ongoing speech is never dropped while a previous utterance is transcribing or translating.
            val utteranceChannel = Channel<ShortArray>(
                capacity = 8,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )

            try {
                coroutineScope {
                    val consumerJob = launch(Dispatchers.IO) {
                        for (pcm in utteranceChannel) {
                            if (!currentCoroutineContext().isActive || sessionGen.get() != gen) break
                            val text = try {
                                asr.transcribePcm16(pcm).trim()
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                ""
                            }
                            if (!currentCoroutineContext().isActive || sessionGen.get() != gen) break
                            if (text.length >= 2) {
                                try {
                                    if (mode == Mode.LIVE_TRANSLATE) {
                                        handleLiveTranslate(gen, text, userGoal, speakFeedback)
                                    } else {
                                        recordUtterance(text)
                                        if (sessionGen.get() == gen) {
                                            _state.update { it.copy(lastHostUtterance = text) }
                                        }
                                        if (mode == Mode.LIVE_INTERACT) {
                                            maybeRespondToHost(gen, text, userGoal, speakFeedback)
                                        }
                                    }
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    // Keep consuming subsequent utterances cleanly
                                }
                            }
                        }
                    }

                    val frameBuf = ShortArray(1600) // 100ms @ 16kHz
                    val utterance = ArrayList<Short>(sampleRate * 6)
                    var speechFrames = 0
                    var silenceFrames = 0
                    var lastSpeakerActiveAtMs = 0L
                    var consecutiveReadErrors = 0
                    var rebuildAttempts = 0

                    try {
                        recorder.startRecording()
                        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                            throw IllegalStateException("AudioRecord failed to enter RECORDSTATE_RECORDING")
                        }
                        while (currentCoroutineContext().isActive && sessionGen.get() == gen) {
                            val read = recorder.read(frameBuf, 0, frameBuf.size)
                            if (read < 0) {
                                consecutiveReadErrors++
                                val fatalDead = read == AudioRecord.ERROR_DEAD_OBJECT ||
                                    consecutiveReadErrors >= MAX_CONSECUTIVE_READ_ERRORS
                                if (fatalDead) {
                                    if (rebuildAttempts < MAX_RECORDER_REBUILDS &&
                                        currentCoroutineContext().isActive &&
                                        sessionGen.get() == gen
                                    ) {
                                        rebuildAttempts++
                                        consecutiveReadErrors = 0
                                        utterance.clear()
                                        speechFrames = 0
                                        silenceFrames = 0
                                        runCatching { aec?.release() }
                                        aec = null
                                        runCatching { recorder.stop() }
                                        runCatching { recorder.release() }
                                        delay(180L)
                                        val rebuilt = buildRecorder(sampleRate, minBuf * 2) ?: break
                                        recorder = rebuilt.first
                                        usingInternalPlayback = rebuilt.second
                                        aec = attachAecIfMic(recorder, usingInternalPlayback)
                                        if (sessionGen.get() == gen) {
                                            _state.update {
                                                it.copy(
                                                    audioSource = if (usingInternalPlayback) "internal_playback" else "mic_speaker",
                                                )
                                            }
                                        }
                                        val restarted = runCatching {
                                            recorder.startRecording()
                                            recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING
                                        }.getOrDefault(false)
                                        if (!restarted) break
                                        continue
                                    }
                                    break
                                }
                                delay(40L)
                                continue
                            }
                            consecutiveReadErrors = 0
                            if (read == 0) {
                                delay(20L)
                                continue
                            }

                            // Acoustic self-echo suppression for MIC capture: discard frames during Sol TTS + 500ms tail.
                            if (!usingInternalPlayback) {
                                val nowMs = SystemClock.elapsedRealtime()
                                val speakerBusy = app.voiceSpeaker.speaking.value || nowMs < localTtsMuteUntilMs
                                if (speakerBusy) {
                                    lastSpeakerActiveAtMs = nowMs
                                    if (speechFrames > 0 || utterance.isNotEmpty()) {
                                        utterance.clear()
                                        speechFrames = 0
                                        silenceFrames = 0
                                    }
                                    continue
                                }
                                if (lastSpeakerActiveAtMs > 0L && (nowMs - lastSpeakerActiveAtMs) < POST_TTS_ECHO_TAIL_MS) {
                                    if (speechFrames > 0 || utterance.isNotEmpty()) {
                                        utterance.clear()
                                        speechFrames = 0
                                        silenceFrames = 0
                                    }
                                    continue
                                }
                            }

                            val rms = computeRms(frameBuf, read)
                            // Sensitive speech gate so both Douyin livestream hosts and short-video playback speakers are captured reliably.
                            val isSpeech = rms > 180.0
                            if (isSpeech) {
                                speechFrames++
                                silenceFrames = 0
                                for (i in 0 until read) utterance.add(frameBuf[i])
                            } else if (speechFrames > 0) {
                                silenceFrames++
                                for (i in 0 until read) utterance.add(frameBuf[i])
                            }

                            val durationSamples = utterance.size
                            val phraseDone = speechFrames >= 3 && (silenceFrames >= 6 || durationSamples >= sampleRate * 5)
                            if (phraseDone) {
                                val pcm = ShortArray(utterance.size) { utterance[it] }
                                utterance.clear()
                                speechFrames = 0
                                silenceFrames = 0
                                utteranceChannel.trySend(pcm)
                            } else if (silenceFrames >= 12) {
                                utterance.clear()
                                speechFrames = 0
                                silenceFrames = 0
                            }
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        // Graceful hardware release
                    } finally {
                        utteranceChannel.close()
                        consumerJob.cancel()
                    }
                }
            } finally {
                utteranceChannel.close()
                runCatching { aec?.release() }
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                synchronized(sessionLock) {
                    if (sessionGen.get() == gen) {
                        listenJob = null
                        _state.update { it.copy(active = false, mode = Mode.IDLE, audioSource = "none") }
                    }
                }
            }
        }
    }

    private fun attachAecIfMic(recorder: AudioRecord, usingInternalPlayback: Boolean): AcousticEchoCanceler? {
        if (usingInternalPlayback) return null
        if (!AcousticEchoCanceler.isAvailable()) return null
        return runCatching {
            AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
        }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun buildRecorder(sampleRate: Int, bufBytes: Int): Pair<AudioRecord, Boolean>? {
        val proj = activeProjection
        if (proj != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val internal = runCatching {
                val captureCfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                val fmt = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
                AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(bufBytes)
                    .setAudioPlaybackCaptureConfig(captureCfg)
                    .build()
                    .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            }.getOrNull()
            if (internal != null) return internal to true
        }
        // Prefer VOICE_COMMUNICATION for hardware AEC when capturing from the microphone.
        for (source in listOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC)) {
            val rec = runCatching {
                AudioRecord(
                    source,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes,
                )
            }.getOrNull() ?: continue
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                return rec to false
            }
            runCatching { rec.release() }
        }
        return null
    }

    private suspend fun handleLiveTranslate(gen: Long, sourceText: String, userGoal: String, speakFeedback: Boolean) {
        val translated = translateUtteranceQuick(sourceText, userGoal)
        if (!currentCoroutineContext().isActive || sessionGen.get() != gen) return
        if (translated.isNullOrBlank()) {
            recordUtterance("$sourceText  ⇒  （翻译失败：请检查模型线路）")
            _state.update {
                it.copy(
                    lastHostUtterance = sourceText,
                    lastSolReply = "翻译暂不可用（请检查模型线路或网络）",
                )
            }
            return
        }
        recordUtterance("$sourceText  ⇒  $translated")
        _state.update {
            it.copy(
                lastHostUtterance = sourceText,
                lastSolReply = translated,
            )
        }
        if (speakFeedback && translated != sourceText && sessionGen.get() == gen) {
            localTtsMuteUntilMs = SystemClock.elapsedRealtime() + PRE_TTS_MUTE_LEAD_MS
            app.voiceSpeaker.speak(translated, force = true)
        }
    }

    private fun shouldAvoidCcSwitchByokFallback(): Boolean {
        val primary = runCatching { app.resolvePrimaryRouteSnapshot() }.getOrNull()
        val cfg = app.settings.primaryRouteConfig.value
        val activeId = cfg.activeProfileId.trim()
        val isCharityOrLocalOrNamed = cfg.isBuiltInCharity ||
            activeId == ai.sol.next.settings.SolSettingsStore.BUILTIN_CHARITY_QUOTA ||
            primary?.isBuiltInCharity == true ||
            primary?.allowKeylessLocal == true ||
            (activeId.isNotBlank() &&
                activeId != ai.sol.next.settings.SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID &&
                activeId != "legacy_custom")
        return isCharityOrLocalOrNamed || primary?.suppressCloudFallback == true
    }

    private suspend fun translateUtteranceQuick(sourceText: String, userGoal: String): String? {
        val hasChinese = Regex("""[\u4e00-\u9fff]""").containsMatchIn(sourceText)
        val direction = when {
            userGoal.contains("翻成英文") || userGoal.contains("译成英文") -> "自然地道的英文"
            userGoal.contains("翻成日文") || userGoal.contains("译成日文") -> "自然地道的日文"
            hasChinese -> "natural, concise English"
            else -> "自然流畅的简体中文"
        }
        val prompt = "你是同声传译员，直接把下面这句话翻译成${direction}，不要加任何解释或引号：\n$sourceText"

        // Route through primary route snapshot / app.mesh FIRST so ¥5.00 charity quota & local endpoints
        // NEVER silently cross-spend saved BYOK keys!
        if (app.hasConfiguredModelApi()) {
            val viaMesh = try {
                app.mesh.streamChat(
                    modelAlias = ai.sol.next.core.net.SolMeshClient.DEFAULT_MODEL,
                    messages = listOf(ai.sol.next.core.net.SolMeshClient.ChatMessage("user", prompt)),
                    reasoningEffort = "low",
                ).text.trim().takeIf { it.isNotBlank() }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (!viaMesh.isNullOrBlank()) return viaMesh
        }

        if (shouldAvoidCcSwitchByokFallback()) return null

        val cc = app.ccSwitch.resolveConfiguredVoiceEndpoint()
        if (cc == null || !app.ccSwitch.isProfileConfigured(cc)) return null

        val apiKey = ai.sol.next.voice.SolCloudAsrClient.sanitizeHeaderToken(cc.apiKey)
        val baseUrl = cc.baseUrl.trim()
        val model = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(cc.voiceModel.ifBlank { cc.chatModel }.ifBlank { "deepseek-flash" }, cc.baseUrl)
        val url = "${SolProviderGateway.normalizeGatewayBaseUrl(baseUrl).trimEnd('/')}/chat/completions"
        val parsedUrl = url.toHttpUrlOrNull() ?: return null
        val body = buildJsonObject {
            put("model", model)
            put("temperature", 0.2)
            put("max_tokens", 120)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", prompt)
                })
            })
        }
        val req = runCatching {
            val reqBuilder = Request.Builder()
                .url(parsedUrl)
                .post(body.toString().toRequestBody(JSON_MEDIA))
            if (apiKey.isNotBlank()) reqBuilder.header("Authorization", "Bearer $apiKey")
            reqBuilder.build()
        }.getOrNull() ?: return null
        app.ccSwitch.recordUsage(cc.id)
        val raw = executeCancellable(req) ?: return null
        return try {
            val root = json.parseToJsonElement(raw).jsonObject
            root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull?.trim()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private fun currentForegroundPackageOnDisplay(displayId: Int): String {
        val svc = SolOsAccessibilityService.instance ?: return ""
        return if (displayId == Display.DEFAULT_DISPLAY) {
            svc.foregroundPackageOnDefaultDisplay().orEmpty().trim()
        } else {
            svc.rootOnDisplay(displayId)?.packageName?.toString().orEmpty().trim()
        }
    }

    private suspend fun maybeRespondToHost(gen: Long, hostText: String, userGoal: String, speakFeedback: Boolean) {
        if (!currentCoroutineContext().isActive || sessionGen.get() != gen) return
        val now = System.currentTimeMillis()
        // Respect natural conversational pace (>= 10s between live comments, max 12 turns per session)
        if (now - lastInteractionAtMs < 10_000L) return
        if (_state.value.interactionsSent >= 12) {
            if (sessionGen.get() == gen) stopSession()
            return
        }

        // Bind reply strictly to the originating display ID & foreground package captured before LLM generation.
        val originDisplayId = Display.DEFAULT_DISPLAY
        val originPkg = currentForegroundPackageOnDisplay(originDisplayId)

        val reply = generateHostReply(hostText, userGoal) ?: return
        if (!currentCoroutineContext().isActive || sessionGen.get() != gen) return
        if (reply.isBlank() || reply.equals("SKIP", ignoreCase = true)) return

        lastInteractionAtMs = now
        val posted = if (originPkg.isNotBlank() && originPkg != app.packageName) {
            postLiveRoomCommentOnDisplay(gen, reply, originDisplayId, originPkg)
        } else {
            false
        }
        if (!currentCoroutineContext().isActive || sessionGen.get() != gen) return
        _state.update {
            it.copy(
                lastSolReply = reply,
                interactionsSent = it.interactionsSent + if (posted) 1 else 0,
            )
        }
        if (speakFeedback && sessionGen.get() == gen) {
            localTtsMuteUntilMs = SystemClock.elapsedRealtime() + PRE_TTS_MUTE_LEAD_MS
            app.voiceSpeaker.speak(if (posted) "主播刚说：$hostText。我已帮你回复：$reply" else "主播刚说：$hostText。建议回复：$reply", force = true)
        }
    }

    private suspend fun postLiveRoomCommentOnDisplay(
        gen: Long,
        comment: String,
        originDisplayId: Int,
        originPkg: String,
    ): Boolean {
        val svc = SolOsAccessibilityService.instance ?: return false
        if (originPkg.isBlank() || originPkg == app.packageName) return false

        fun isStillBoundTarget(): Boolean =
            sessionGen.get() == gen && currentForegroundPackageOnDisplay(originDisplayId) == originPkg

        if (!isStillBoundTarget()) return false

        // Strictly ignore if user navigated to any payment/checkout screen
        val (_, screenDump) = app.screenTakeover.inspectCurrentScreenText()
        if (Regex("""(确认付款|立即支付|充值|抖币|打赏|去结算)""").containsMatchIn(screenDump)) {
            return false
        }
        if (!isStillBoundTarget()) return false

        // 1) Try direct typing into visible live comment input ("说点什么..." / "聊点什么...")
        val direct = svc.tryDirectSetTextOnDisplay(originDisplayId, comment, clearFirst = false)
        if (!direct.targetFoundEditable) {
            // Tap Douyin / Livestream bottom comment trigger pill first
            val openers = listOf("说点什么", "聊点什么", "发弹幕", "说点什么...", "跟主播聊聊")
            var opened = false
            for (hint in openers) {
                if (!isStillBoundTarget()) return false
                val hit = SolTouchGuardOverlay.withActivePassThrough {
                    svc.performClickTextOnDisplay(originDisplayId, hint)
                }
                if (!hit.isNullOrBlank()) {
                    opened = true
                    break
                }
            }
            if (!opened) return false
            delay(300L)
            // Re-verify foreground package immediately before typing!
            if (!isStillBoundTarget()) return false
            val typed = svc.tryDirectSetTextOnDisplay(originDisplayId, comment, clearFirst = false)
            if (!typed.targetFoundEditable) return false
        }
        delay(220L)
        // Re-verify foreground package immediately before clicking "发送"!
        if (!isStillBoundTarget()) return false
        val sent = SolTouchGuardOverlay.withActivePassThrough {
            svc.performClickTextOnDisplay(originDisplayId, "发送")
        }
        return !sent.isNullOrBlank()
    }

    private suspend fun generateHostReply(hostText: String, userGoal: String): String? {
        val prompt = """你是替用户在直播间自然聊天的助手。
用户交代的目标：$userGoal
主播刚刚说的话：「$hostText」
规则：
1. 若主播的话值得自然接一句，直接输出 1 句简短口语弹幕（<= 22 字，礼貌自然，像真人观众）。
2. 若主播只是在念口播/无须接话，只输出 SKIP。
3. 严禁输出任何广告、刷屏或解释。"""

        // Route through primary route snapshot / app.mesh FIRST so ¥5.00 charity quota NEVER cross-spends BYOK!
        if (app.hasConfiguredModelApi()) {
            val viaMesh = try {
                app.mesh.streamChat(
                    modelAlias = ai.sol.next.core.net.SolMeshClient.DEFAULT_MODEL,
                    messages = listOf(ai.sol.next.core.net.SolMeshClient.ChatMessage("user", prompt)),
                    reasoningEffort = "low",
                ).text.trim().replace("\"", "").take(32)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (!viaMesh.isNullOrBlank()) return viaMesh
        }

        if (!shouldAvoidCcSwitchByokFallback()) {
            val cc = app.ccSwitch.resolveConfiguredVoiceEndpoint()
            if (cc != null && app.ccSwitch.isProfileConfigured(cc)) {
                val apiKey = ai.sol.next.voice.SolCloudAsrClient.sanitizeHeaderToken(cc.apiKey)
                val baseUrl = cc.baseUrl.trim()
                val model = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(cc.voiceModel.ifBlank { cc.chatModel }.ifBlank { "deepseek-flash" }, cc.baseUrl)
                val url = "${SolProviderGateway.normalizeGatewayBaseUrl(baseUrl).trimEnd('/')}/chat/completions"
                val parsedUrl = url.toHttpUrlOrNull()
                if (parsedUrl != null) {
                    val body = buildJsonObject {
                        put("model", model)
                        put("temperature", 0.4)
                        put("max_tokens", 64)
                        put("messages", buildJsonArray {
                            add(buildJsonObject { put("role", "user"); put("content", prompt) })
                        })
                    }
                    val req = runCatching {
                        val reqBuilder = Request.Builder()
                            .url(parsedUrl)
                            .header("Content-Type", "application/json")
                            .post(body.toString().toRequestBody(JSON_MEDIA))
                        if (apiKey.isNotBlank()) reqBuilder.header("Authorization", "Bearer $apiKey")
                        reqBuilder.build()
                    }.getOrNull()
                    if (req != null) {
                        app.ccSwitch.recordUsage(cc.id)
                        val raw = executeCancellable(req)
                        if (raw != null) {
                            val parsed = try {
                                json.parseToJsonElement(raw).jsonObject["choices"]?.jsonArray
                                    ?.firstOrNull()?.jsonObject?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
                                    ?.trim()?.replace("\"", "")?.take(32)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                null
                            }
                            if (!parsed.isNullOrBlank()) return parsed
                        }
                    }
                }
            }
        }

        // Clean zero-key fallback if user gave an explicit question to ask the host
        return if (userGoal.length in 4..40 && _state.value.interactionsSent == 0) {
            userGoal.replace(Regex("""^(帮我)?(听抖音主播说话|跟主播互动|问问他|问他)[，,：:\s]*"""), "").take(28)
        } else null
    }

    private suspend fun executeCancellable(req: Request): String? =
        suspendCancellableCoroutine { cont ->
            val call = http.newCall(req)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val bodyText = try {
                        response.use { resp ->
                            if (!resp.isSuccessful) null else resp.body?.string()
                        }
                    } catch (_: Throwable) {
                        null
                    }
                    if (cont.isActive) cont.resume(bodyText)
                }
            })
        }

    private fun recordUtterance(text: String) {
        synchronized(transcriptLock) {
            rollingTranscript.addLast(System.currentTimeMillis() to text)
            while (rollingTranscript.size > 24) rollingTranscript.removeFirst()
        }
    }

    private fun computeRms(buf: ShortArray, len: Int): Double {
        var sum = 0.0
        for (i in 0 until len) {
            val v = buf[i].toDouble()
            sum += v * v
        }
        return sqrt(sum / len.coerceAtLeast(1))
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val POST_TTS_ECHO_TAIL_MS = 500L
        private const val PRE_TTS_MUTE_LEAD_MS = 600L
        private const val MAX_CONSECUTIVE_READ_ERRORS = 4
        private const val MAX_RECORDER_REBUILDS = 2
    }
}
