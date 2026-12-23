// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.assist.SpokenReader
import ai.sol.next.assist.SpokenRecognizer
import ai.sol.next.assist.SpokenText
import ai.sol.next.superapp.SolCcSwitchStore
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import ai.sol.next.voice.SolCloudAsrClient
import ai.sol.next.voice.SolVoiceTts
import ai.sol.next.voice.encodePcm16ToWav
import ai.sol.next.voice.singleVoiceUpload
import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.*
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.speech.SpeechRecognizer
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

private const val MAX_LISTEN_MS = 20_000L
private const val SAMPLE_RATE = 16_000

/** Never use a provider's chat model or the ASR client's automatic provider/model cascade. */
internal class DockVoiceRoute private constructor(
    private val profile: ProviderProfile,
    val base: String,
    val model: String,
    val voice: String?,
) {
    val recognizes get() = voice == null

    companion object {
        private val asr = Regex("gpt-4o(-mini)?-transcribe(-[0-9]{4}-[0-9]{2}-[0-9]{2})?")
        private val tts = Regex("gpt-4o-mini-tts(-[0-9]{4}-[0-9]{2}-[0-9]{2})?")
        private val http by lazy {
            SolCloudAsrClient.sharedVoiceHttp.newBuilder()
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .callTimeout(22, TimeUnit.SECONDS).build()
        }

        fun from(profile: ProviderProfile?): DockVoiceRoute? {
            val p = profile ?: return null
            if (p.protocol.lowercase() !in setOf("auto", "openai", "openai_responses", "newapi", "sub2api")) return null
            val model = p.voiceModel.trim()
            val name = model.lowercase()
            val voice = when {
                name in setOf("whisper-1", "whisper-large-v3", "whisper-large-v3-turbo",
                    "funaudiollm/sensevoicesmall", "teleai/telespeechasr", "paraformer-v2", "fun-asr") ||
                    asr.matches(name) -> null
                name == "tts-1" || name == "tts-1-hd" || tts.matches(name) -> "alloy"
                name == "funaudiollm/cosyvoice2-0.5b" -> "$model:anna"
                else -> return null
            }
            val raw = p.baseUrl.trim().trimEnd('/')
            if (raw.endsWith("/audio/transcriptions", true) && voice != null ||
                raw.endsWith("/audio/speech", true) && voice == null) return null
            val base = SolCloudAsrClient.normalizeBaseUrl(raw).removeSuffix("/responses")
            val url = base.toHttpUrlOrNull() ?: return null
            if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null ||
                url.fragment != null || SolCloudAsrClient.isKnownTextOnlyHost(url.host)) return null
            val local = SolCcSwitchStore.isLocalEndpoint(base)
            if (!SolCloudAsrClient.isAllowedAsrUrl(base) || !url.isHttps && !local) return null
            val key = p.apiKey.trim()
            if (key.isEmpty() && !local || SolCloudAsrClient.sanitizeHeaderToken(key) != key) return null
            return DockVoiceRoute(p, if (url.encodedPath == "/" && raw == base) "$base/v1" else base, model, voice)
        }
    }

    fun unchanged(current: ProviderProfile?) = current != null && current.id == profile.id &&
        current.baseUrl == profile.baseUrl && current.apiKey == profile.apiKey &&
        current.voiceModel == profile.voiceModel && current.protocol == profile.protocol

    private fun request(path: String, body: RequestBody): Request = Request.Builder()
        .url("$base/audio/$path")
        .apply { if (profile.apiKey.isNotBlank()) header("Authorization", "Bearer " + profile.apiKey.trim()) }
        .post(body).build()

    internal fun transcription(wav: ByteArray): Request {
        check(recognizes)
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .addFormDataPart("response_format", "json")
            .addFormDataPart("file", "voice.wav", wav.toRequestBody("audio/wav".toMediaType())).build()
        return request("transcriptions", body)
    }

    internal fun speech(text: String): Request {
        val json = SolVoiceTts.buildCloudTtsRequestJson(model, checkNotNull(voice), text, "mp3", 1f)
        return request("speech", json.toRequestBody("application/json; charset=utf-8".toMediaType()))
    }

    suspend fun transcribe(wav: ByteArray): String? {
        val raw = post(transcription(wav), 128 * 1024).toString(Charsets.UTF_8).trim()
        if (raw.isEmpty() || raw.startsWith('{') && !raw.endsWith('}')) throw java.io.EOFException()
        if (!raw.startsWith("{")) throw VoiceFailure(MobileDockVoice.ERROR_MODEL)
        val result = SolCloudAsrClient(http).parseTranscriptionText(raw) ?: throw VoiceFailure(MobileDockVoice.ERROR_MODEL)
        return SolCloudAsrClient.cleanTranscript(result).takeIf { it.isNotBlank() }
    }

    /** Continuous speech has one transient retry. The manual recording workflow stays single-send. */
    suspend fun transcribeLive(wav: ByteArray, current: () -> Boolean): String? {
        repeat(2) { attempt ->
            currentCoroutineContext().ensureActive()
            if (!current()) return null
            try {
                val text = withTimeout(15_000L) { transcribe(wav) }
                return text?.takeIf { current() }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
            } catch (_: VoiceFailure) {
                return null
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
            }
            if (attempt == 0) delay(160L)
        }
        return null
    }

    suspend fun synthesize(text: String) = post(speech(text), 8 * 1024 * 1024)

    private suspend fun post(request: Request, limit: Int) = suspendCancellableCoroutine<ByteArray> { cont ->
        val call = http.newCall(request.singleVoiceUpload())
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                val data = runCatching {
                    response.use {
                        if (it.code == 502 || it.code == 503 || it.code == 504 || it.code == 408) throw IOException()
                        if (!it.isSuccessful) throw VoiceFailure(MobileDockVoice.ERROR_MODEL)
                        val source = it.body?.source() ?: throw VoiceFailure(MobileDockVoice.ERROR_MODEL)
                        if (source.request(limit + 1L)) throw VoiceFailure(MobileDockVoice.ERROR_MODEL)
                        source.readByteArray()
                    }
                }
                cont.resumeWith(data)
            }
        })
    }
}

/** A synthesis-only profile never authorizes system speech recognition. */
internal fun DockVoiceRoute?.canListen(phoneApproved: Boolean): Boolean =
    this?.recognizes == true || phoneApproved

private class VoiceFailure(val code: Int) : Exception()

/** Only an explicit model recording needs this app's own microphone service. */
internal class DockMic(val continuous: Boolean = false, private val cancelRecording: (Int) -> Unit) {
    val id = SystemClock.elapsedRealtimeNanos()
    val ready = CompletableDeferred<Boolean>()
    var service: MobileDockVoiceService? = null
    fun cancel(code: Int) = cancelRecording(code)

    fun close() {
        if (activeMic !== this) return
        activeMic = null
        ready.complete(false)
        service?.release()
        service = null
    }
}

internal var activeMic: DockMic? = null // Main looper only, never restored after process death.
internal const val MIC_ID = "micSession"
private const val MIC_CANCEL = "ai.sol.next.canvas.CANCEL_VOICE_INPUT"

internal class MobileDockVoiceService : Service() {
    private var ticket = 0L
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getLongExtra(MIC_ID, 0L) ?: 0L
        val mic = activeMic?.takeIf { it.id == id }
        when {
            mic == null -> if (ticket == 0L) stopSelfResult(startId)
            intent?.action == MIC_CANCEL -> mic.cancel(SpeechRecognizer.ERROR_CLIENT)
            mic.service == null -> {
                ticket = id
                mic.service = this
                try {
                    val channel = "solnext-dock-mic"
                    getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                        NotificationChannel(channel, "语音输入", NotificationManager.IMPORTANCE_LOW),
                    )
                    val stop = PendingIntent.getService(
                        this, id.hashCode(), Intent(this, MobileDockVoiceService::class.java)
                            .setAction(MIC_CANCEL).putExtra(MIC_ID, id),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT,
                    )
                    val builder = Notification.Builder(this, channel).setSmallIcon(R.drawable.ic_sol_next)
                        .setContentTitle(if (mic.continuous) "codex go · 实时语音" else "codex go 正在听写")
                        .setContentText(if (mic.continuous) "点按结束语音，任务保留" else "点按取消本次录音")
                        .setContentIntent(stop).setDeleteIntent(stop).setOngoing(true)
                        .addAction(Notification.Action.Builder(null, "取消录音", stop).build())
                    if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                    val notification = builder.build()
                    if (Build.VERSION.SDK_INT >= 30) {
                        startForeground(57439, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                    } else startForeground(57439, notification)
                    mic.ready.complete(true)
                } catch (_: Exception) {
                    mic.cancel(MobileDockVoice.ERROR_BACKGROUND)
                }
            }
        }
        return START_NOT_STICKY
    }

    internal fun release() {
        ticket = 0L
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        activeMic?.takeIf { it.id == ticket }?.cancel(SpeechRecognizer.ERROR_AUDIO)
        super.onDestroy()
    }
}

/** Main-thread controller for a single user-initiated turn. close() also invalidates late callbacks. */
internal class MobileDockVoice(private val app: SolNextApp) {
    companion object {
        const val ERROR_BACKGROUND = -21
        const val ERROR_MODEL = -22
    }

    private class Turn(val owner: Pair<String, Long>) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val stop = AtomicBoolean()
        var mic: DockMic? = null
        var onStop: (() -> Unit)? = null
        var player: MediaPlayer? = null
    }

    private val recognizer = SpokenRecognizer(app)
    private val reader = SpokenReader(app)
    private var current: Turn? = null
    private fun owner() = app.auth.account.value?.let { it.uid to it.loggedInAtMs }
    private fun voiceProfile() = app.ccSwitch.explicitModuleProfile("voice")
    private fun route() = DockVoiceRoute.from(voiceProfile())
    fun recognitionRoute() = route()?.takeIf { it.recognizes }

    private fun begin(): Turn? {
        close()
        val account = owner()?.takeIf { it.first.isNotBlank() } ?: return null
        val turn = Turn(account)
        current = turn
        turn.scope.launch {
            app.auth.account.first { it?.uid != account.first || it.loggedInAtMs != account.second }
            if (current === turn) close()
        }
        return turn.takeIf { current === it }
    }

    private fun live(turn: Turn) = current === turn && owner() == turn.owner

    fun close() {
        val turn = current ?: return
        current = null
        turn.stop.set(true)
        turn.scope.cancel()
        turn.mic?.close()
        recognizer.close()
        reader.close()
        runCatching { turn.player?.release() }
        turn.player = null
    }

    fun stop() {
        val turn = current ?: return
        if (turn.stop.compareAndSet(false, true)) turn.onStop?.invoke()
    }

    fun start(route: DockVoiceRoute?, phoneApproved: Boolean, onPartial: (String) -> Unit, onResult: (String?, Int) -> Unit) {
        val turn = begin() ?: return onResult(null, SpeechRecognizer.ERROR_CLIENT)
        fun finish(value: String?, error: Int) {
            if (!live(turn)) return
            close()
            val text = value?.trim()?.takeIf { it.isNotEmpty() && error == 0 }
            onResult(text, if (text == null && error == 0) SpeechRecognizer.ERROR_NO_MATCH else error)
        }
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return finish(null, SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
        }
        if (!unlocked()) return finish(null, ERROR_BACKGROUND)
        if (!route.canListen(phoneApproved)) return finish(null, ERROR_MODEL)
        if (route == null) {
            val offline = recognizer.localAvailable()
            if (!offline && !runCatching { SpeechRecognizer.isRecognitionAvailable(app) }.getOrDefault(false)) {
                return finish(null, SpeechRecognizer.ERROR_CLIENT)
            }
            turn.onStop = {
                turn.scope.launch {
                    delay(3_000)
                    finish(null, SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                }
                recognizer.stop()
            }
            turn.scope.launch {
                delay(MAX_LISTEN_MS)
                if (live(turn)) stop()
            }
            recognizer.start(Locale.getDefault().toLanguageTag(), offline, { text ->
                if (live(turn) && !turn.stop.get()) onPartial(text)
            }, { text, code ->
                if (unlocked()) finish(text, code) else finish(null, ERROR_BACKGROUND)
            })
            return
        }
        if (!route.recognizes || !route.unchanged(voiceProfile())) return finish(null, ERROR_MODEL)
        if (activeMic != null) return finish(null, SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
        val mic = DockMic { finish(null, it) }
        activeMic = mic
        turn.mic = mic
        turn.onStop = { if (!mic.ready.isCompleted) finish(null, SpeechRecognizer.ERROR_NO_MATCH) }
        turn.scope.launch {
            val text = try {
                val wav = try {
                    val intent = Intent(app, MobileDockVoiceService::class.java).putExtra(MIC_ID, mic.id)
                    if (runCatching { app.startForegroundService(intent) }.getOrNull() == null ||
                        withTimeoutOrNull(4_000L) { mic.ready.await() } != true) throw VoiceFailure(ERROR_BACKGROUND)
                    if (!live(turn) || !unlocked()) throw VoiceFailure(ERROR_BACKGROUND)
                    if (!route.unchanged(voiceProfile())) throw VoiceFailure(ERROR_MODEL)
                    withContext(Dispatchers.IO) { record(turn.stop) }
                } finally {
                    mic.close()
                }
                if (!live(turn) || !unlocked()) throw VoiceFailure(ERROR_BACKGROUND)
                if (!route.unchanged(voiceProfile())) throw VoiceFailure(ERROR_MODEL)
                withTimeoutOrNull(18_000L) { withContext(Dispatchers.IO) { route.transcribe(wav) ?: "" } }
                    ?: throw VoiceFailure(SpeechRecognizer.ERROR_NETWORK_TIMEOUT)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = when (e) {
                    is VoiceFailure -> e.code
                    is SecurityException -> ERROR_BACKGROUND
                    is IOException -> SpeechRecognizer.ERROR_NETWORK
                    else -> SpeechRecognizer.ERROR_AUDIO
                }
                finish(null, error)
                return@launch
            }
            when {
                !unlocked() -> finish(null, ERROR_BACKGROUND)
                !route.unchanged(voiceProfile()) -> finish(null, ERROR_MODEL)
                else -> finish(text, 0)
            }
        }
    }

    private fun unlocked() =
        app.getSystemService(PowerManager::class.java)?.isInteractive == true &&
            app.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false

    @SuppressLint("MissingPermission") // Checked at start and OS-enforced in the microphone foreground service.
    private suspend fun record(stopping: AtomicBoolean): ByteArray {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val format = AudioFormat.ENCODING_PCM_16BIT
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, channel, format)
        if (minBuffer <= 0) throw VoiceFailure(SpeechRecognizer.ERROR_AUDIO)
        val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
            channel, format, maxOf(6400, minBuffer))
        val chunk = ByteArray(640)
        val vad = MobileVoiceGate()
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw VoiceFailure(SpeechRecognizer.ERROR_AUDIO)
            currentCoroutineContext().ensureActive()
            if (stopping.get()) throw VoiceFailure(SpeechRecognizer.ERROR_NO_MATCH)
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw VoiceFailure(ERROR_BACKGROUND)
            val start = SystemClock.elapsedRealtime()
            var offset = 0
            var nextCheck = start
            while (!stopping.get()) {
                currentCoroutineContext().ensureActive()
                val now = SystemClock.elapsedRealtime()
                if (now >= nextCheck) {
                    if (!unlocked() || recorder.activeRecordingConfiguration?.isClientSilenced == true) {
                        throw VoiceFailure(ERROR_BACKGROUND)
                    }
                    nextCheck = now + 350
                }
                if (now - start >= MAX_LISTEN_MS || !vad.speechDetected && now - start >= 6_000L) break
                val count = recorder.read(chunk, offset, chunk.size - offset, AudioRecord.READ_NON_BLOCKING)
                if (count < 0) throw VoiceFailure(SpeechRecognizer.ERROR_AUDIO)
                offset += count
                if (offset < chunk.size) {
                    delay(16)
                    continue
                }
                offset = 0
                if (vad.accept(chunk)) break
            }
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
        }
        if (!vad.speechDetected) throw VoiceFailure(SpeechRecognizer.ERROR_NO_MATCH)
        return encodePcm16ToWav(vad.audio())
    }

    fun speak(text: String, completed: (Boolean) -> Unit) {
        val turn = begin() ?: return completed(false)
        fun finish(ok: Boolean) {
            if (!live(turn)) return
            close()
            completed(ok)
        }
        if (text.isBlank() || !unlocked()) return finish(false)
        turn.onStop = { finish(false) }
        val route = route()?.takeUnless { it.recognizes }
        if (route == null) {
            val locale = Locale.getDefault()
            val language = if (locale.language != "ja" && text.any { it in '\u4e00'..'\u9fff' }) Locale.CHINA else locale
            turn.scope.launch {
                delay(12_000L + text.length * 750L)
                finish(false)
            }
            reader.speak(text, language, ::finish)
            return
        }
        turn.scope.launch {
            val ok = try {
                for (part in SpokenText.chunks(text.trim(), 800)) {
                    if (part.isBlank()) continue
                    if (!live(turn) || !unlocked() || !route.unchanged(voiceProfile())) return@launch finish(false)
                    val bytes = withContext(Dispatchers.IO) { route.synthesize(part) }
                    if (!live(turn) || !unlocked() || !route.unchanged(voiceProfile())) return@launch finish(false)
                    if (!play(turn, bytes)) return@launch finish(false)
                }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            finish(ok)
        }
    }

    private suspend fun play(turn: Turn, bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        val done = CompletableDeferred<Boolean>()
        val player = MediaPlayer()
        turn.player = player
        try {
            player.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            player.setOnCompletionListener { done.complete(true) }
            player.setOnErrorListener { _, _, _ -> done.complete(false); true }
            player.setOnPreparedListener {
                if (live(turn) && turn.player === it) runCatching { it.start() }.onFailure { done.complete(false) }
            }
            player.setDataSource(object : MediaDataSource() {
                override fun getSize() = bytes.size.toLong()
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                    if (position < 0 || position >= bytes.size) return -1
                    val count = minOf(size, bytes.size - position.toInt())
                    bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
                    return count
                }
                override fun close() {}
            })
            player.prepareAsync()
            return withTimeoutOrNull(360_000L) { done.await() } == true
        } finally {
            if (turn.player === player) {
                turn.player = null
                player.release()
            }
        }
    }
}
