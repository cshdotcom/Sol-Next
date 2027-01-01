// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.assist.SpokenReader
import ai.sol.next.assist.SpokenRecognizer
import ai.sol.next.assist.SpokenText
import ai.sol.next.superapp.SolCcSwitchStore
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import ai.sol.next.superapp.managedVoice
import ai.sol.next.superapp.synthesizeAudio
import ai.sol.next.superapp.transcribeAudio
import ai.sol.next.voice.SolAsrResult
import ai.sol.next.voice.SolCloudAsrClient
import ai.sol.next.voice.SolFreeCloudVoice
import ai.sol.next.voice.SolRealtimeVoiceConfig
import ai.sol.next.voice.SolSenseVoiceModelManager
import ai.sol.next.voice.SolSenseVoiceOnDeviceEngine
import ai.sol.next.voice.SolVoiceEngineMode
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
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.speech.SpeechRecognizer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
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
            if (p.protocol.lowercase() !in ai.sol.next.core.net.SolProviderGateway.automaticModes &&
                p.protocol.lowercase() !in setOf("openai", "openai_responses")) return null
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

    fun unchanged(current: ProviderProfile?) = sameVoiceRoute(profile, current)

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

    suspend fun transcribe(wav: ByteArray): String? = transcribeClip(wav).takeIf { it.isNotBlank() }

    /** Preserve a valid empty transcript so continuous capture can listen for another utterance. */
    suspend fun transcribeClip(wav: ByteArray, conversation: Boolean = false): String {
        val raw = post(transcription(wav), 128 * 1024, conversation).toString(Charsets.UTF_8).trim()
        if (raw.isEmpty() || raw.startsWith('{') && !raw.endsWith('}')) throw java.io.EOFException()
        if (!raw.startsWith("{")) throw VoiceFailure(MobileDockVoice.ERROR_MODEL)
        val result = SolCloudAsrClient(http).parseTranscriptionText(raw) ?: throw VoiceFailure(MobileDockVoice.ERROR_MODEL)
        return SolCloudAsrClient.cleanTranscript(result)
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

    private suspend fun post(request: Request, limit: Int, conversation: Boolean = false) = suspendCancellableCoroutine<ByteArray> { cont ->
        val call = http.newCall(request.singleVoiceUpload())
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                val data = runCatching {
                    response.use {
                        if (conversation && !it.isSuccessful) throw SpeechServiceError(it.code)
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

/** A ready relay and an offline recognizer never grant access to networked system speech. */
internal fun DockVoiceRoute?.canListen(
    phoneApproved: Boolean,
    onDeviceReady: Boolean = false,
    relayReady: Boolean = false,
): Boolean = this?.recognizes == true || relayReady || onDeviceReady || phoneApproved

/** Pin each turn to its original settings. Even a quick local -> cloud -> local
 * switch invalidates queued audio and pending playback. */
internal class MobileVoicePolicy(
    private val settings: StateFlow<SolRealtimeVoiceConfig>,
    private val version: StateFlow<Long>,
    onlyDevice: Boolean = false,
    private val app: SolNextApp? = null,
) {
    constructor(app: SolNextApp, onlyDevice: Boolean = false) :
        this(app.realtimeVoicePrefs.state, app.realtimeVoicePrefs.configVersion, onlyDevice, app)

    private val revision = version.value
    private val mode = settings.value.engineMode
    val localOnly = onlyDevice || mode == SolVoiceEngineMode.LOCAL_ONLY
    private val mediaGrant = app?.ccSwitch?.state?.value?.managedMedia
    val transcription = if (localOnly) null else app?.managedVoice("transcription")
    val speech = if (localOnly) null else app?.managedVoice("speech")
    private val hasManagedVoice = transcription != null || speech != null
    private val account = if (hasManagedVoice) app?.auth?.account?.value else null
    fun current() = mode == settings.value.engineMode && revision == version.value &&
        (!hasManagedVoice || app?.auth?.account?.value === account) &&
        (localOnly || app?.ccSwitch?.state?.value?.managedMedia == mediaGrant)
    fun permitsCloud() = !localOnly && current()
    suspend fun awaitChange() {
        if (app == null || localOnly) version.first { it != revision }
        else if (hasManagedVoice) merge(version.map { Unit }, app.ccSwitch.state.map { Unit },
            app.auth.account.map { Unit }).first { !current() }
        else merge(version.map { Unit }, app.ccSwitch.state.map { Unit }).first { !current() }
    }
}

private class VoiceFailure(val code: Int) : Exception()

/** Audio captured by the app is tied to one cancellable microphone service. */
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
                    val activeLang = (applicationContext as? SolNextApp)?.let {
                        ai.sol.next.i18n.SolI18n.resolveForContext(it, it.settings.appLanguage.value)
                    } ?: ai.sol.next.i18n.SolI18n.resolveForContext(this, null)
                    fun tr(zh: String, en: String) = ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(activeLang, zh, en)
                    val channel = "solnext-dock-mic"
                    getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                        NotificationChannel(channel, tr("语音输入", "Voice input"), NotificationManager.IMPORTANCE_LOW),
                    )
                    val stop = PendingIntent.getService(
                        this, id.hashCode(), Intent(this, MobileDockVoiceService::class.java)
                            .setAction(MIC_CANCEL).putExtra(MIC_ID, id),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT,
                    )
                    val builder = Notification.Builder(this, channel).setSmallIcon(R.drawable.ic_sol_next)
                        .setContentTitle(
                            if (mic.continuous) tr("codex go · 实时语音", "codex go · Live Voice")
                            else tr("codex go 正在听写", "codex go is dictating"),
                        )
                        .setContentText(
                            if (mic.continuous) tr("点按结束语音，任务保留", "Tap to end voice; task kept")
                            else tr("点按取消本次录音", "Tap to cancel recording"),
                        )
                        .setContentIntent(stop).setDeleteIntent(stop).setOngoing(true)
                        .addAction(Notification.Action.Builder(null, tr("取消录音", "Cancel recording"), stop).build())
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
internal class MobileDockVoice(
    private val app: SolNextApp,
    private val sponsored: SponsoredSpeech? = null,
    private val onlyDevice: Boolean = false,
    private val offlineReader: Boolean = false,
) {
    companion object {
        const val ERROR_BACKGROUND = -21
        const val ERROR_MODEL = -22
        const val ERROR_LOCAL = -23
        const val ERROR_SETTINGS = -24
        const val DOWNLOAD_ASR = "语音暂不可用，请稍后重试或打字"
        const val DOWNLOAD_TTS = "朗读暂不可用，回复已保留"
        const val SETTINGS_CHANGED = "语音设置已更改，请重新开始语音"
    }

    private class Turn(val owner: Pair<String, Long>, val policy: MobileVoicePolicy) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val stop = AtomicBoolean()
        var mic: DockMic? = null
        var onStop: (() -> Unit)? = null
        var player: MediaPlayer? = null
        var reader: SpokenReader? = null
    }

    private val recognizer = SpokenRecognizer(app)
    private var current: Turn? = null
    private fun owner() = app.auth.account.value?.let { it.uid to it.loggedInAtMs }
    private fun voiceProfile() = if (offlineReader) explicitConversationVoice(app) else app.ccSwitch.explicitModuleProfile("voice")
    private fun route() = DockVoiceRoute.from(voiceProfile())
    val localOnly get() = onlyDevice || app.realtimeVoicePrefs.state.value.engineMode == SolVoiceEngineMode.LOCAL_ONLY
    fun recognitionRoute() = if (localOnly) null else route()?.takeIf { it.recognizes }

    private fun begin(): Turn? {
        close()
        val account = owner()?.takeIf { it.first.isNotBlank() } ?: return null
        val turn = Turn(account, MobileVoicePolicy(app, onlyDevice))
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
        turn.reader?.close()
        runCatching { turn.player?.release() }
        turn.player = null
    }

    fun stop() {
        val turn = current ?: return
        if (turn.stop.compareAndSet(false, true)) turn.onStop?.invoke()
    }

    fun start(route: DockVoiceRoute?, phoneApproved: Boolean, relay: SponsoredSpeech? = null,
              onPartial: (String) -> Unit, onResult: (String?, Int) -> Unit) {
        val turn = begin() ?: return onResult(null, SpeechRecognizer.ERROR_CLIENT)
        fun finish(value: String?, error: Int) {
            if (!live(turn)) return
            close()
            if (!turn.policy.current()) return onResult(null, ERROR_SETTINGS)
            val text = value?.trim()?.takeIf { it.isNotEmpty() && error == 0 }
            onResult(text, if (text == null && error == 0) SpeechRecognizer.ERROR_NO_MATCH else error)
        }
        turn.scope.launch { turn.policy.awaitChange(); finish(null, ERROR_SETTINGS) }
        if (!turn.policy.current()) return finish(null, ERROR_SETTINGS)
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return finish(null, SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
        }
        if (!unlocked()) return finish(null, ERROR_BACKGROUND)
        val local = turn.policy.localOnly
        val profile = voiceProfile()
        val managed = turn.policy.transcription
        val cloud = route?.takeIf { !local && relay == null && managed == null }
        val device = cloud == null && relay == null && managed == null
        val useSenseVoice = device && SolSenseVoiceModelManager.isReady(app)
        // Strictly honor the user's "Built-in Free Cloud Voice" privacy toggle before selecting or falling back.
        fun freeCloudAllowed(): Boolean = !turn.policy.localOnly &&
            turn.policy.permitsCloud() &&
            app.realtimeVoicePrefs.state.value.useBuiltInFreeCloudVoice
        val useFreeCloudFallback = device && !useSenseVoice && freeCloudAllowed() && !SolFreeCloudVoice.isAsrCoolingDown()
        fun routeCurrent() = when {
            managed != null -> turn.policy.permitsCloud() && managed.isCurrent(app)
            relay != null -> turn.policy.permitsCloud() && sameVoiceRoute(profile, voiceProfile()) &&
                offerSponsoredSpeech(app.realtimeVoicePrefs.state.value, app.ccSwitch.state.value, profile)
            cloud != null -> cloud.recognizes && cloud.unchanged(voiceProfile())
            useFreeCloudFallback -> freeCloudAllowed()
            else -> true
        }
        if (!routeCurrent()) return finish(null, ERROR_SETTINGS)
        val offline = device && !useSenseVoice && !useFreeCloudFallback && recognizer.localAvailable()
        if (!cloud.canListen(!local && phoneApproved, useSenseVoice || offline, managed != null || relay != null || useFreeCloudFallback)) {
            return finish(null, if (local) ERROR_LOCAL else ERROR_MODEL)
        }
        if (device && !useSenseVoice && !useFreeCloudFallback) {
            if (!offline && !recognizer.hasUsableSystemService()) return finish(null, ERROR_MODEL)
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
            if (!turn.policy.current()) return finish(null, ERROR_SETTINGS)
            val speechLang = ai.sol.next.i18n.SolI18n.resolveForContext(app, app.settings.appLanguage.value).speechLocaleTag
            recognizer.start(speechLang, offline, { text ->
                if (live(turn) && turn.policy.current() && !turn.stop.get()) onPartial(text)
            }, { text, code ->
                when {
                    !unlocked() -> finish(null, ERROR_BACKGROUND)
                    local && code in setOf(SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
                        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED) -> finish(null, ERROR_LOCAL)
                    else -> finish(text, code)
                }
            })
            return
        }
        if (activeMic != null) return finish(null, SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
        val mic = DockMic { finish(null, it) }
        activeMic = mic
        turn.mic = mic
        turn.onStop = { if (!mic.ready.isCompleted) finish(null, SpeechRecognizer.ERROR_NO_MATCH) }
        turn.scope.launch {
            val text = try {
                val pcm = try {
                    val intent = Intent(app, MobileDockVoiceService::class.java).putExtra(MIC_ID, mic.id)
                    if (runCatching { app.startForegroundService(intent) }.getOrNull() == null ||
                        withTimeoutOrNull(4_000L) { mic.ready.await() } != true) throw VoiceFailure(ERROR_BACKGROUND)
                    if (!live(turn) || !unlocked()) throw VoiceFailure(ERROR_BACKGROUND)
                    if (!turn.policy.current() || !routeCurrent()) throw VoiceFailure(ERROR_SETTINGS)
                    withContext(Dispatchers.IO) { record(turn.stop) }
                } finally {
                    mic.close()
                }
                if (!live(turn) || !unlocked()) throw VoiceFailure(ERROR_BACKGROUND)
                if (!turn.policy.current()) throw VoiceFailure(ERROR_SETTINGS)
                if (useSenseVoice) {
                    withContext(Dispatchers.Default) {
                        SolSenseVoiceOnDeviceEngine(app).use { engine ->
                            if (!engine.ensureLoaded()) throw VoiceFailure(ERROR_LOCAL)
                            engine.transcribe(MobileLiveTalk.pcm16LeToShortArray(pcm)).text.trim()
                        }
                    }
                } else {
                    withTimeoutOrNull(18_000L) { withContext(Dispatchers.IO) {
                        val wav = encodePcm16ToWav(pcm)
                        ensureActive()
                        if (!turn.policy.permitsCloud() || !routeCurrent()) throw VoiceFailure(ERROR_SETTINGS)
                        suspend fun transcribeFreeCloudCancellable(): SolAsrResult =
                            kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                                val aborted = AtomicBoolean(false)
                                val activeCall = java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>(null)
                                fun isAborted(): Boolean = aborted.get() || !cont.isActive ||
                                    !turn.policy.permitsCloud() || !routeCurrent() || !freeCloudAllowed()
                                cont.invokeOnCancellation {
                                    aborted.set(true)
                                    activeCall.getAndSet(null)?.cancel()
                                }
                                Dispatchers.IO.dispatch(cont.context) {
                                    val result = try {
                                        if (isAborted()) {
                                            SolAsrResult.Failure(SolAsrResult.Kind.NETWORK, "cancelled")
                                        } else {
                                            SolFreeCloudVoice.transcribeWav(
                                                wav,
                                                onCall = { call ->
                                                    activeCall.set(call)
                                                    if (isAborted()) call.cancel()
                                                },
                                                isCancelled = ::isAborted,
                                            )
                                        }
                                    } finally {
                                        activeCall.set(null)
                                    }
                                    if (cont.isActive) {
                                        cont.resumeWith(Result.success(result))
                                    }
                                }
                            }
                        when {
                            managed != null -> managed.transcribeAudio(app, wav)
                            relay != null -> {
                                val relayResult = try {
                                    relay.transcribe(wav).orEmpty().trim()
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    ""
                                }
                                if (relayResult.isNotEmpty()) {
                                    relayResult
                                } else {
                                    ensureActive()
                                    if (!turn.policy.permitsCloud() || !routeCurrent()) throw VoiceFailure(ERROR_SETTINGS)
                                    if (freeCloudAllowed() && !SolFreeCloudVoice.isAsrCoolingDown()) {
                                        when (val fb = transcribeFreeCloudCancellable()) {
                                            is SolAsrResult.Text -> fb.text.trim()
                                            is SolAsrResult.Failure -> ""
                                        }
                                    } else ""
                                }
                            }
                            useFreeCloudFallback -> {
                                ensureActive()
                                if (!freeCloudAllowed()) throw VoiceFailure(ERROR_SETTINGS)
                                when (val fb = transcribeFreeCloudCancellable()) {
                                    is SolAsrResult.Text -> fb.text.trim()
                                    is SolAsrResult.Failure -> when (fb.kind) {
                                        SolAsrResult.Kind.EMPTY -> ""
                                        SolAsrResult.Kind.NETWORK, SolAsrResult.Kind.RATE_LIMITED ->
                                            throw java.io.IOException("free_cloud_asr_${fb.kind}")
                                        else -> throw VoiceFailure(ERROR_MODEL)
                                    }
                                }
                            }
                            else -> checkNotNull(cloud).transcribe(wav) ?: ""
                        }
                    } } ?: throw VoiceFailure(SpeechRecognizer.ERROR_NETWORK_TIMEOUT)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = when (e) {
                    is VoiceFailure -> e.code
                    is SecurityException -> ERROR_BACKGROUND
                    is IOException -> SpeechRecognizer.ERROR_NETWORK
                    else -> if (relay != null) ERROR_MODEL else SpeechRecognizer.ERROR_AUDIO
                }
                finish(null, error)
                return@launch
            }
            when {
                !unlocked() -> finish(null, ERROR_BACKGROUND)
                !routeCurrent() -> finish(null, ERROR_SETTINGS)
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
        val bufferBytes = maxOf(6400, minBuffer * 2)
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        var recorder: AudioRecord? = null
        for (src in sources) {
            val candidate = runCatching { AudioRecord(src, SAMPLE_RATE, channel, format, bufferBytes) }.getOrNull()
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                recorder = candidate
                break
            }
            runCatching { candidate?.release() }
        }
        val activeRecorder = recorder ?: throw VoiceFailure(SpeechRecognizer.ERROR_AUDIO)
        val aec = runCatching {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(activeRecorder.audioSessionId)?.apply { enabled = true } else null
        }.getOrNull()
        val ns = runCatching {
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(activeRecorder.audioSessionId)?.apply { enabled = true } else null
        }.getOrNull()
        val chunk = ByteArray(640)
        // Mobile microphones (especially Samsung/Xiaomi high-pass DSP) have higher spectral
        // variation ratios and lower gain than desktop headsets; keep noise rejection while
        // reliably capturing bright Mandarin/English speech.
        val vad = MobileVoiceGate(
            silenceMs = 720,
            minDb = -54.0,
            marginDb = 8.0,
            maxVariationRatio = 0.65,
        )
        val rawFallback = ByteArrayOutputStream(32_000)
        var consecutiveSpeechFrames = 0
        var maxConsecutiveSpeechFrames = 0
        var silencedStrikes = 0
        try {
            currentCoroutineContext().ensureActive()
            if (stopping.get()) throw VoiceFailure(SpeechRecognizer.ERROR_NO_MATCH)
            activeRecorder.startRecording()
            if (activeRecorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw VoiceFailure(ERROR_BACKGROUND)
            val start = SystemClock.elapsedRealtime()
            var offset = 0
            // Grace period for Android audio-focus transition so transient t=0ms silenced flags do not abort capture.
            var nextCheck = start + 650L
            while (!stopping.get()) {
                currentCoroutineContext().ensureActive()
                val now = SystemClock.elapsedRealtime()
                if (now >= nextCheck) {
                    if (!unlocked()) throw VoiceFailure(ERROR_BACKGROUND)
                    val silenced = activeRecorder.activeRecordingConfiguration?.isClientSilenced == true
                    if (silenced) {
                        silencedStrikes++
                        if (silencedStrikes >= 2) throw VoiceFailure(ERROR_BACKGROUND)
                    } else {
                        silencedStrikes = 0
                    }
                    nextCheck = now + 350L
                }
                if (now - start >= MAX_LISTEN_MS || !vad.speechDetected && now - start >= 8_000L) break
                val count = activeRecorder.read(chunk, offset, chunk.size - offset, AudioRecord.READ_NON_BLOCKING)
                if (count < 0) throw VoiceFailure(SpeechRecognizer.ERROR_AUDIO)
                offset += count
                if (offset < chunk.size) {
                    delay(16)
                    continue
                }
                offset = 0
                if (!vad.speechDetected && rawFallback.size() < MAX_LISTEN_MS * 32) {
                    rawFallback.write(chunk)
                    // Reject DC offset / single impulse clicks: compute AC RMS around frame mean + zero crossings.
                    var sum = 0.0
                    var idx = 0
                    while (idx < chunk.size) {
                        val s = ((chunk[idx].toInt() and 255) or (chunk[idx + 1].toInt() shl 8)).toShort().toDouble()
                        sum += s
                        idx += 2
                    }
                    val mean = sum / 320.0
                    var acEnergy = 0.0
                    var zeroCrossings = 0
                    var prevCentered = 0.0
                    idx = 0
                    while (idx < chunk.size) {
                        val s = ((chunk[idx].toInt() and 255) or (chunk[idx + 1].toInt() shl 8)).toShort().toDouble() - mean
                        acEnergy += s * s
                        if (idx > 0 && ((prevCentered >= 0.0 && s < 0.0) || (prevCentered < 0.0 && s >= 0.0))) {
                            zeroCrossings++
                        }
                        prevCentered = s
                        idx += 2
                    }
                    val acDb = if (acEnergy > 0.0) 10.0 * kotlin.math.log10(acEnergy / (32768.0 * 32768.0 * 320.0)) else -120.0
                    if (acDb > -52.0 && zeroCrossings in 4..180) {
                        consecutiveSpeechFrames++
                        if (consecutiveSpeechFrames > maxConsecutiveSpeechFrames) {
                            maxConsecutiveSpeechFrames = consecutiveSpeechFrames
                        }
                    } else {
                        consecutiveSpeechFrames = 0
                    }
                }
                if (vad.accept(chunk)) break
            }
        } finally {
            runCatching { ns?.release() }
            runCatching { aec?.release() }
            runCatching { activeRecorder.stop() }
            activeRecorder.release()
        }
        if (vad.speechDetected) return vad.audio()
        // Only on deliberate manual stop, allow relaxed recovery when sustained non-DC speech-like frames
        // (>= 3 consecutive 20 ms frames = 60 ms) were captured so silent timeouts / single pops never upload.
        val captured = rawFallback.toByteArray()
        if (stopping.get() && maxConsecutiveSpeechFrames >= 3 && captured.size >= 12_800) {
            return captured
        }
        throw VoiceFailure(SpeechRecognizer.ERROR_NO_MATCH)
    }

    fun speak(text: String, completed: (Boolean) -> Unit) {
        val turn = begin() ?: return completed(false)
        fun finish(ok: Boolean) {
            if (!live(turn)) return
            close()
            completed(ok && turn.policy.current())
        }
        turn.scope.launch { turn.policy.awaitChange(); finish(false) }
        if (text.isBlank() || !unlocked() || !turn.policy.current()) return finish(false)
        turn.onStop = { finish(false) }
        val profile = if (turn.policy.localOnly) null else voiceProfile()
        val managed = turn.policy.speech
        val route = if (sponsored != null || managed != null) null else DockVoiceRoute.from(profile)?.takeUnless { it.recognizes }
        fun speakLocally() {
            if (!turn.policy.current()) return finish(false)
            val language = ai.sol.next.i18n.SolI18n.resolveForContext(app, app.settings.appLanguage.value).toSpeechLocale()
            turn.scope.launch {
                delay(12_000L + text.length * 750L)
                finish(false)
            }
            val reader = SpokenReader(app, offlineReader || turn.policy.localOnly || sponsored != null)
            turn.reader = reader
            reader.speak(text, language, ::finish)
        }
        if (turn.policy.localOnly || managed == null && route == null && sponsored == null) return speakLocally()
        // Called by player callbacks as well as the request coroutine. If the
        // lock state or the active route cannot be read, do not start either.
        fun allowed(): Boolean = try {
            !turn.stop.get() && live(turn) && turn.policy.permitsCloud() &&
                unlocked() && sameVoiceRoute(profile, voiceProfile()) &&
                (if (managed != null) managed.isCurrent(app)
                    else sponsored == null || offerSponsoredSpeech(app.realtimeVoicePrefs.state.value, app.ccSwitch.state.value, profile))
        } catch (_: RuntimeException) {
            false
        }
        turn.scope.launch {
            var startedPlayback = false
            val ok = try {
                MobileSpeechQueue.read(
                    SpokenText.chunks(text.trim(), 800).filterNot { it.isBlank() },
                    allowed = ::allowed,
                    synthesize = { part ->
                        withContext(Dispatchers.IO) {
                            if (!allowed()) throw VoiceFailure(ERROR_SETTINGS)
                            managed?.synthesizeAudio(app, part) ?: route?.synthesize(part) ?: checkNotNull(sponsored).read(part)
                        }
                    },
                    play = { bytes, nearEnd ->
                        startedPlayback = true
                        play(turn, bytes, ::allowed, if (managed == null) nearEnd else null)
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            // Never repeat an already audible chunk after a network or playback failure.
            if (!ok && !startedPlayback && managed == null && sponsored != null && allowed()) speakLocally()
            else finish(ok)
        }
    }

    private suspend fun play(
        turn: Turn, bytes: ByteArray, allowed: () -> Boolean, nearEnd: (() -> Unit)?,
    ): Boolean {
        if (bytes.isEmpty()) return false
        val done = CompletableDeferred<Boolean>()
        val player = MediaPlayer()
        var tail: Job? = null
        turn.player = player
        try {
            player.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            player.setOnCompletionListener { done.complete(true) }
            player.setOnErrorListener { _, _, _ -> done.complete(false); true }
            player.setOnPreparedListener {
                if (turn.player !== it || done.isCompleted || !allowed()) {
                    done.complete(false)
                    return@setOnPreparedListener
                }
                if (runCatching { it.start() }.isFailure) {
                    done.complete(false)
                    return@setOnPreparedListener
                }
                if (nearEnd == null) return@setOnPreparedListener
                val duration = runCatching { it.duration }.getOrNull() ?: return@setOnPreparedListener
                tail = turn.scope.launch {
                    // Unknown, paused or stalled playback falls back to serial synthesis.
                    val ready = MobileSpeechQueue.awaitTail(duration) {
                        if (turn.player !== player || done.isCompleted) null
                        else runCatching { if (player.isPlaying) player.currentPosition else null }.getOrNull()
                    }
                    if (ready) nearEnd()
                }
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
            tail?.cancel()
            if (turn.player === player) {
                turn.player = null
                player.release()
            }
        }
    }
}
