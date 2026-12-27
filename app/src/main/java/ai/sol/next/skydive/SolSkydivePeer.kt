/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.skydive

import ai.sol.next.os.SolVoiceSpectrum
import ai.sol.next.voice.SolVoiceAudioRouter
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.CapturerObserver
import org.webrtc.DataChannel
import org.webrtc.EglBase
import org.webrtc.HardwareVideoDecoderFactory
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

/** Show only known local labels, protocol categories and status codes. No raw response or exception text. */
internal fun skydiveStartupError(stage: String, error: Exception): String = when (error) {
    is SolSkydiveSignaling.Status -> {
        val http = "HTTP ${error.code}"
        when {
            error.code == 401 -> "Skydive 身份验证失败，请重新登录 ChatGPT（$http）"
            error.code == 403 -> "Skydive 服务拒绝了连接请求（$http）"
            error.accessDenied() -> "当前工作区未获 Skydive 访问权限（$http）"
            error.usageLimited() -> "官方 Skydive 使用已达上限（$http）"
            error.code == 429 -> "Skydive 请求过于频繁，请稍后重试（$http）"
            error.code in 500..599 -> "Skydive 服务暂时异常，请稍后重试（$http）"
            else -> {
                val detail = error.category.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                "官方 Skydive 握手失败（$http$detail）"
            }
        }
    }
    is SolOpenAiPkceLogin.SignInRequired -> "请重新登录 ChatGPT 后再启动 Skydive"
    is SolOpenAiPkceLogin.ExchangeFailed -> "ChatGPT 登录状态刷新失败（HTTP ${error.status}）"
    is SolOpenAiPkceLogin.AccountChangedException -> "账号已切换，请重新启动 Skydive"
    is java.net.UnknownHostException -> "Skydive 域名解析失败，请检查网络"
    is java.net.ConnectException -> "无法连接 Skydive 服务，请检查网络"
    is javax.net.ssl.SSLException -> "Skydive 安全连接失败，请检查网络和系统时间"
    is java.net.SocketTimeoutException, is kotlinx.coroutines.TimeoutCancellationException ->
        "官方 Skydive 连接超时（$stage）"
    else -> when (stage) {
        "H.264" -> "Skydive 音视频初始化失败（H.264）"
        "Offer" -> "Skydive 无法创建本地连接请求（WebRTC）"
        "Signaling" -> "官方 Skydive 握手失败，请检查网络后重试"
        "Answer" -> "Skydive 无法应用服务端连接参数（WebRTC）"
        else -> "官方 Skydive 启动失败（WebRTC）"
    }
}

internal open class SolPeerEvents : PeerConnection.Observer {
    val gathered = CompletableDeferred<Unit>()
    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
        if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
    }
    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}
    override fun onIceConnectionReceivingChange(value: Boolean) {}
    override fun onIceCandidate(candidate: IceCandidate) {}
    override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
    override fun onSignalingChange(state: PeerConnection.SignalingState) {}
    override fun onAddStream(stream: MediaStream) {}
    override fun onRemoveStream(stream: MediaStream) {}
    override fun onDataChannel(channel: DataChannel) {}
    override fun onRenegotiationNeeded() {}
}

internal class SolSdpDescription : SdpObserver {
    private val result = CompletableDeferred<SessionDescription?>()
    override fun onCreateSuccess(value: SessionDescription) { result.complete(value) }
    override fun onSetSuccess() { result.complete(null) }
    override fun onCreateFailure(message: String) { result.completeExceptionally(IllegalStateException(message)) }
    override fun onSetFailure(message: String) = onCreateFailure(message)
    suspend fun await(): SessionDescription? = withTimeout(10_000L) { result.await() }
}

/**
 * WebRTC session bridge for Official Skydive real-time mode:
 * H.264 540px@30fps screen streaming (`MAINTAIN_RESOLUTION` + STIME v3 SEI),
 * bidirectional speech with live 5-band spectrum tap, and DataChannel protocol messages.
 */
internal class SolSkydivePeer(
    private val owner: SolOfficialSkydiveService,
    private val task: String,
    private val permission: Intent?,
    private var size: Pair<Int, Int>,
    private val virtualFrameSupplier: (() -> android.graphics.Bitmap?)? = null,
    private val virtualFrameSeqSupplier: (() -> Long)? = null,
    private val virtualKeepAliveBoost: (() -> Unit)? = null,
) : AutoCloseable {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "SolSkydive-WebRTC") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(worker + SupervisorJob())
    private val login = SolOpenAiPkceLogin(owner)
    private val signInScope = login.captureCommitScope()
    private val voice = task.isEmpty()
    private val ink = true
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var video: VideoSource? = null
    private var track: VideoTrack? = null
    private var audio: AudioSource? = null
    private var mic: AudioTrack? = null
    private var texture: SurfaceTextureHelper? = null
    private var capture: org.webrtc.VideoCapturer? = null
    private var spectrum: SolVoiceSpectrum? = null
    private val audioRouter = if (voice) SolVoiceAudioRouter(owner) else null

    @Volatile private var channel: DataChannel? = null
    @Volatile private var exchange: SolSkydiveSignaling? = null
    @Volatile private var closed = false
    @Volatile private var live = false
    @Volatile private var peerConnectionState = PeerConnection.PeerConnectionState.NEW
    @Volatile private var disconnectedGraceTask: Runnable? = null
    private var channelFailed = false

    private val calls = SolSkydiveCalls(
        context = owner,
        send = ::send,
        activate = ::activate,
        end = { outcome ->
            when (outcome) {
                SolSkydiveCalls.Outcome.FINISHED -> finish(null)
                SolSkydiveCalls.Outcome.FAILED -> finish("官方 Skydive 会话中断或被拒绝")
                SolSkydiveCalls.Outcome.ACCESS_DENIED -> finish("当前账号暂无官方 Skydive 访问权限", denied = true)
                SolSkydiveCalls.Outcome.LIMITED -> finish(USAGE_LIMIT_MESSAGE)
            }
        },
        dispatch = owner::dispatch,
        activity = owner::onPeerDataActivity,
    )

    private fun finish(reason: String?, denied: Boolean = false, startupFailed: Boolean = false) {
        main.post { if (!closed) owner.end(reason, accessDenied = denied, startupFailed = startupFailed) }
    }

    private fun send(text: String) {
        if (closed) return
        scope.launch {
            if (closed) return@launch
            val sent = runCatching {
                channel?.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray(StandardCharsets.UTF_8)), false)) == true
            }.getOrDefault(false)
            if (!sent) main.post { handleConnectionChange(channelLost = true) }
        }
    }

    fun interrupt() = calls.post("interrupt")

    /**
     * Silently primes Official Skydive for Android Virtual Display semantics (Mika Apache-2.0 pattern):
     * informs the macOS-expecting server that tapping a text field won't pop a soft keyboard or cursor
     * on the secondary display so it types immediately instead of re-clicking.
     */
    fun sendVirtualPhonePrimer() {
        val primer = JSONObject()
            .put("type", "input.text.append")
            .put(
                "text",
                "Setup note for this session (no action needed now, wait for the user's request): " +
                    "the screen you see is an Android phone virtual display, not a Mac. Tap items with a single click. " +
                    "After clicking a text field, type directly with computer.text: no on-screen keyboard or cursor will appear on this display, which is normal and means the field is focused. " +
                    "To send a message or search, click the app's Send/Search button if Enter only inserts a newline. " +
                    "Press Escape to go back, or Cmd+Space/Home to open the app launcher.",
            )
            .toString()
        send(primer)
    }

    fun setRecording(enabled: Boolean, applied: () -> Unit) {
        scope.launch {
            if (closed || !voice || !live || (enabled && owner.muted != false)) return@launch
            try {
                if (enabled) pc!!.setAudioRecording(true)
                check(mic!!.setEnabled(enabled))
                if (!enabled) pc!!.setAudioRecording(false)
                main.post { if (!closed) applied() }
            } catch (_: Exception) {
                finish("无法切换麦克风状态")
            }
        }
    }

    private val events = object : SolPeerEvents() {
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            if (closed) return
            peerConnectionState = state
            main.post { handleConnectionChange() }
        }
    }

    /** All recovery transitions, including SCTP failures, are serialized on main. */
    private fun handleConnectionChange(channelLost: Boolean = false) {
        if (closed) return
        if (channelLost) channelFailed = true
        val state = SolPeerConnectionRecovery.effectiveState(peerConnectionState.name, channelFailed)
        val pending = disconnectedGraceTask != null
        val decision = if (channelLost && !pending && live) SolPeerConnectionRecovery.Decision.START_GRACE
            else SolPeerConnectionRecovery.onState(state, pending)
        when (decision) {
            SolPeerConnectionRecovery.Decision.START_GRACE -> {
                owner.onPeerRecovering(this, true)
                val expiry = Runnable {
                    if (closed) return@Runnable
                    disconnectedGraceTask = null
                    val current = SolPeerConnectionRecovery.effectiveState(peerConnectionState.name, channelFailed)
                    when (SolPeerConnectionRecovery.onGraceExpired(current)) {
                        SolPeerConnectionRecovery.Decision.CLEAR_GRACE -> owner.onPeerRecovering(this, false)
                        SolPeerConnectionRecovery.Decision.RECONNECT -> recoverOrEnd(current)
                        else -> finish("官方 Skydive 连接已断开")
                    }
                }
                disconnectedGraceTask = expiry
                main.postDelayed(expiry, SolPeerConnectionRecovery.DISCONNECTED_GRACE_MS)
            }
            SolPeerConnectionRecovery.Decision.CLEAR_GRACE -> {
                disconnectedGraceTask?.let(main::removeCallbacks)
                disconnectedGraceTask = null
                owner.onPeerRecovering(this, false)
            }
            SolPeerConnectionRecovery.Decision.RECONNECT,
            SolPeerConnectionRecovery.Decision.FAIL -> recoverOrEnd(state)
            SolPeerConnectionRecovery.Decision.KEEP -> Unit
        }
    }

    private fun recoverOrEnd(state: String) {
        if (closed) return
        if (!owner.reconnectVirtualPeer(this, state)) finish("官方 Skydive 连接已断开")
    }

    private val listener = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previous: Long) {}
        override fun onStateChange() {
            if (closed) return
            val state = runCatching { channel?.state() }.getOrNull() ?: return
            if (state == DataChannel.State.OPEN) {
                scope.launch {
                    if (closed) return@launch
                    if (voice) {
                        runCatching { audioRouter?.engageCommunication() }
                        pc?.setAudioPlayout(true)
                    }
                    calls.post("open")
                }
            } else if (state == DataChannel.State.CLOSED) {
                main.post { handleConnectionChange(channelLost = true) }
            }
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary || closed) return
            val bytes = ByteArray(buffer.data.remaining())
            buffer.data.get(bytes)
            calls.post("message", String(bytes, StandardCharsets.UTF_8))
        }
    }

    fun start() {
        scope.launch {
            var stage = "WebRTC"
            try {
                initialize(owner)
                val context = EglBase.create().also { egl = it }.eglBaseContext
                val encoder = SolSkydiveVideo(
                    context = context,
                    generation = { owner.generation },
                    frame = { epoch, stamp, w, h ->
                        if (live && !closed) {
                            main.post {
                                if (!closed && owner.frame(epoch, stamp, w, h)) {
                                    calls.post(
                                        "frame",
                                        JSONObject()
                                            .put("input_window", epoch)
                                            .put("frame_id", stamp)
                                            .put("input_video_capture_ntp_ms", stamp)
                                            .put("width", w)
                                            .put("height", h),
                                    )
                                }
                            }
                        }
                    },
                    failed = { finish("视频编码失败") },
                )
                stage = "H.264"
                check(encoder.supportedCodecs.isNotEmpty())
                val builder = PeerConnectionFactory.builder()
                    .setVideoEncoderFactory(encoder)
                    .setVideoDecoderFactory(HardwareVideoDecoderFactory(context))
                val device = if (voice) {
                    JavaAudioDeviceModule.builder(owner.applicationContext)
                        .setSamplesReadyCallback { samples ->
                            if (closed || samples.channelCount != 1) return@setSamplesReadyCallback
                            val analyzer = spectrum?.takeIf { it.sampleRate == samples.sampleRate }
                                ?: SolVoiceSpectrum(samples.sampleRate).also { spectrum = it }
                            val bands = analyzer.add(samples.data) ?: return@setSamplesReadyCallback
                            owner.onVoiceSpectrumBands(bands)
                        }
                        .createAudioDeviceModule()
                } else {
                    null
                }
                val f = try {
                    if (device != null) builder.setAudioDeviceModule(device)
                    builder.createPeerConnectionFactory()
                } finally {
                    device?.release()
                }
                factory = f
                val peer = checkNotNull(
                    f.createPeerConnection(
                        PeerConnection.RTCConfiguration(emptyList()).apply {
                            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
                        },
                        events,
                    ),
                )
                pc = peer
                peer.setAudioPlayout(false)
                peer.setAudioRecording(false)
                if (voice) {
                    val source = f.createAudioSource(MediaConstraints()).also { audio = it }
                    mic = f.createAudioTrack("mic", source).apply { check(setEnabled(false)) }
                    peer.addTransceiver(mic, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV))
                } else {
                    peer.addTransceiver(
                        MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                        RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY),
                    )
                }
                val source = f.createVideoSource(true).also { video = it }
                source.adaptOutputFormat(size.first, size.second, SolSkydiveVideo.MAX_FPS)
                track = f.createVideoTrack("screen", source)
                val sender = peer.addTransceiver(
                    track,
                    RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY),
                ).sender
                SolSkydiveVideo.configure(sender)
                channel = peer.createDataChannel("", DataChannel.Init().apply { negotiated = true; id = 0 })
                channel!!.registerObserver(listener)
                stage = "Offer"
                val offer = SolSdpDescription().also { peer.createOffer(it, MediaConstraints()) }.await()!!
                SolSdpDescription().also { peer.setLocalDescription(it, offer) }.await()
                stage = "ICE"
                val gathered = kotlinx.coroutines.withTimeoutOrNull(5_000L) { events.gathered.await(); true } == true
                if (!gathered && "a=candidate:" !in peer.localDescription.description) {
                    throw java.net.SocketTimeoutException()
                }
                val sdp = peer.localDescription.description
                check("H264/" in sdp)
                if (closed) return@launch
                stage = "Signaling"
                val answer = withContext(Dispatchers.IO) {
                    var refresh = false
                    val signal = SolSkydiveSignaling(
                        login = {
                            login.access(refresh, expectedScope = signInScope).also {
                                if (closed || login.captureCommitScope() != signInScope) throw SolOpenAiPkceLogin.AccountChangedException()
                            }
                        },
                        clock = SystemClock::elapsedRealtime,
                        budgetMs = owner.handshakeMs,
                        cleanup = Dispatchers.IO.asExecutor(),
                    ).also { exchange = it }
                    SolSkydiveSignaling.negotiate(
                        current = { !closed && login.captureCommitScope() == signInScope },
                    ) { renew ->
                        refresh = renew
                        signal.answer(sdp, ink)
                    }
                }
                if (closed) return@launch
                stage = "Answer"
                calls.post("start", JSONObject().put("id", answer.id).put("task", task).put("ink", ink))
                SolSdpDescription().also {
                    peer.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer.sdp))
                }.await()
            } catch (e: Exception) {
                Log.w("SolSkydive", "$stage failed: ${e.javaClass.simpleName}")
                if (e is SolOpenAiPkceLogin.AccountChangedException) {
                    main.post { if (!closed) owner.end(skydiveStartupError(stage, e), allowUniversalFallback = false) }
                } else finish(skydiveStartupError(stage, e), startupFailed = true)
            }
        }
    }

    fun resize(next: Pair<Int, Int>) {
        scope.launch {
            if (closed || next == size) return@launch
            size = next
            try {
                video?.adaptOutputFormat(next.first, next.second, SolSkydiveVideo.MAX_FPS)
                capture?.changeCaptureFormat(next.first, next.second, SolSkydiveVideo.MAX_FPS)
            } catch (_: Exception) {
                finish("屏幕尺寸变化后推流恢复失败")
            }
        }
    }

    private fun activate() {
        if (closed) return
        scope.launch {
            try {
                if (closed) return@launch
                val capturer: org.webrtc.VideoCapturer = if (virtualFrameSupplier != null) {
                    SolVirtualDisplayVideoCapturer(
                        frameSupplier = virtualFrameSupplier,
                        frameSeqSupplier = virtualFrameSeqSupplier,
                        keepAliveBoost = virtualKeepAliveBoost,
                    )
                } else {
                    val perm = permission ?: error("Missing screen projection permission")
                    ScreenCapturerAndroid(
                        perm,
                        object : MediaProjection.Callback() {
                            override fun onStop() = finish(null)
                            override fun onCapturedContentResize(width: Int, height: Int) {
                                main.post { if (!closed) owner.observe() }
                            }
                        },
                    )
                }
                val helper = SurfaceTextureHelper.create("SolSkydive-screen", egl!!.eglBaseContext)
                texture = helper
                val sink = video!!.capturerObserver
                capturer.initialize(
                    helper,
                    owner,
                    object : CapturerObserver by sink {
                        override fun onFrameCaptured(frame: VideoFrame) {
                            if (live && !closed && owner.generation >= 0L) sink.onFrameCaptured(frame)
                        }
                    },
                )
                capture = capturer
                live = true
                val fps = if (virtualFrameSupplier != null) 24 else SolSkydiveVideo.MAX_FPS
                capturer.startCapture(size.first, size.second, fps)
                main.post { if (!closed) owner.connected(voice) }
            } catch (_: Exception) {
                finish("屏幕捕获启动失败，请检查录屏与无障碍权限")
            }
        }
    }

    override fun close() = release(null)

    fun release(onAudioReleased: (() -> Unit)?) {
        if (closed) return
        closed = true
        live = false
        disconnectedGraceTask?.let(main::removeCallbacks)
        disconnectedGraceTask = null
        exchange?.close()
        calls.close()
        scope.launch {
            runCatching { mic?.setEnabled(false) }
            runCatching { pc?.setAudioRecording(false) }
            runCatching { pc?.setAudioPlayout(false) }
            runCatching { audioRouter?.release() }
            if (onAudioReleased != null) main.post { onAudioReleased() }
            runCatching { capture?.stopCapture() }
            runCatching { capture?.dispose() }
            runCatching { channel?.unregisterObserver() }
            runCatching { channel?.dispose() }
            channel = null
            runCatching { pc?.dispose() }
            runCatching { track?.dispose() }
            runCatching { mic?.dispose() }
            runCatching { audio?.dispose() }
            runCatching { video?.dispose() }
            runCatching { texture?.dispose() }
            runCatching { factory?.dispose() }
            runCatching { egl?.release() }
            worker.close()
        }
    }

    companion object {
        private const val USAGE_LIMIT_MESSAGE = "官方 Skydive 使用额度已达上限"
        private var initialized = false

        @Synchronized
        private fun initialize(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions(),
            )
            initialized = true
        }
    }
}
