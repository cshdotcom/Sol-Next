/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions of overlay, gesture, IME, and spectrum integration aligned with fun.inc Joyride (MIT License).
 */

package ai.sol.next.skydive

import ai.sol.next.canvas.DockSkydiveVoice

import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.superapp.managedVoice
import ai.sol.next.superapp.transcribeAudio
import ai.sol.next.canvas.MobileVoicePreRoll
import ai.sol.next.bg.SkydiveActionPolicy
import ai.sol.next.bg.SolShellUiTree
import ai.sol.next.bg.SolVirtualDisplay
import ai.sol.next.voice.SolVoiceTts
import ai.sol.next.voice.SolAsrHotwordCorrector
import android.media.AudioManager
import android.os.VibrationEffect
import android.os.Vibrator
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.pow
import ai.sol.next.assist.SpokenRecognizer
import ai.sol.next.canvas.DockVoiceRoute
import ai.sol.next.canvas.MobileVoiceGate
import ai.sol.next.canvas.MobileVoiceRules
import ai.sol.next.skydive.SkydiveVoiceRecoveryPolicy.Overlap
import ai.sol.next.skydive.SkydiveVoiceRecoveryPolicy.VisionRetry
import ai.sol.next.os.SolA11yImeInjector
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.os.SolVoiceBars
import ai.sol.next.os.SolVoiceSpectrum
import ai.sol.next.voice.SenseVoiceModelStatus
import ai.sol.next.voice.SolAsrProvider
import ai.sol.next.voice.SolAsrResult
import ai.sol.next.voice.SolCloudAsrEngine
import ai.sol.next.voice.SolCloudAsrClient
import ai.sol.next.voice.SolFreeCloudVoice
import ai.sol.next.voice.SolSenseVoiceModelManager
import ai.sol.next.voice.SolSenseVoiceOnDeviceEngine
import ai.sol.next.voice.SolVoiceAudioRouter
import ai.sol.next.voice.encodePcm16ToWav
import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.speech.SpeechRecognizer
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Locale
import kotlin.math.roundToInt

data class SolUniversalSkydiveState(
    val active: Boolean = false,
    val voiceMode: Boolean = true,
    val muted: Boolean = false,
    val busy: Boolean = false,
    val modelLabel: String = "",
    val statusText: String = "",
    val lastError: String? = null,
    val voiceLevels: List<Float> = List(SolVoiceSpectrum.BANDS) { 0f },
    val voicePhase: SkydiveVoicePhase = SkydiveVoicePhase.IDLE,
    val headsetActive: Boolean = false,
    val lastUserTranscript: String = "",
    val lastAiReply: String = "",
    val activeSlotId: String? = null,
    val liveFrameStreamActive: Boolean = false,
)

/**
 * Pure JVM policy synchronizing spoken voice feedback strictly with verified action outcomes:
 * - Never claims an action succeeded before execution finishes and passes verification.
 * - Never reads speculative LLM `say` text when the action failed or was rejected by safety/Display-0 guards.
 * - Reports actionable failure causes honestly while keeping retryable `stale_screen`/`no_ui_change` loops quiet.
 */
internal object SkydiveVoiceActionSync {
    fun shouldSpeakBeforeAction(actionType: String): Boolean =
        actionType == "done" || actionType == "need_user"

    fun verifiedOutcomeSpeech(
        action: SolUniversalSkydiveEngine.ActionInstruction,
        decisionSay: String,
        ok: Boolean,
        diagnostic: String,
        userMessage: String = "",
    ): String? {
        if (!ok) {
            val explicit = userMessage.trim()
            if (explicit.isNotEmpty()) return explicit
            return when {
                diagnostic.startsWith("protected") -> "这一步涉及敏感或受保护操作，需要你手动确认。"
                diagnostic.startsWith("already_on_main_display") ->
                    if (action.text.isNotBlank()) "「${action.text}」正在主屏前台使用，请先切回 Codex Go 再打开。"
                    else "该应用正在主屏前台使用，请先切回 Codex Go 再打开。"
                diagnostic.startsWith("app_not_installed") ->
                    if (action.text.isNotBlank()) "手机里没有找到「${action.text}」。"
                    else "手机里没有找到这个应用。"
                diagnostic.contains("launch_unconfirmed") ->
                    if (action.text.isNotBlank()) "「${action.text}」加载较慢，虚拟屏还在渲染中，请稍候或再试一次。"
                    else "应用加载较慢，请稍候或再试一次。"
                diagnostic.startsWith("stale_screen") || diagnostic.startsWith("no_ui_change") -> null
                else -> null
            }
        }
        val cleanSay = decisionSay.trim()
        if (cleanSay.isNotEmpty()) return cleanSay
        return when (action.type) {
            "open_app" -> if (action.text.isNotBlank()) "已打开${action.text}" else null
            else -> null
        }
    }
}

internal fun verifiedUniversalTextReadback(actual: String?, expected: String?, isPassword: Boolean): Boolean =
    if (isPassword || actual == null || expected == null) false else {
        fun normalize(value: String) = java.text.Normalizer.normalize(
            value.replace('\u00A0', ' '),
            java.text.Normalizer.Form.NFC,
        )
        val live = normalize(actual)
        val target = normalize(expected)
        live == target || (target == target.trim() && live.trim() == target)
    }

/**
 * Universal Skydive Real-Time Mode Foreground Service.
 *
 * Delivers 100% Joyride / Official Skydive parity — gliding edge-flipping cursor, beside-cursor
 * greeting bubble, click pulse ring, high-contrast rimmed Screen Ink circles/arrows/captions,
 * translucent status pill, Android 13+ direct Accessibility IME typing, instant touch-to-yield,
 * 5-band speech FFT spectrum, and conversational voice replies — powered by **ANY** model
 * (`codex go` built-in free credit, DeepSeek, Claude, Gemini, GPT-4o, Qwen, OpenRouter, Ollama)
 * with **zero ChatGPT Pro account required**.
 */
class SolUniversalSkydiveService : Service() {
    private var dockTicket: String? = null

    companion object {
        const val ACTION_STOP = "ai.sol.next.skydive.UNIVERSAL_STOP"
        const val EXTRA_PROJECTION = "projection"
        const val EXTRA_TASK = "task"
        const val EXTRA_USE_VIRTUAL_SCREEN = "use_virtual_screen"
        private const val EXTRA_RESUME_SLOT = "resume_slot"
        private const val EXTRA_MUTED = "muted"
        private const val CHANNEL_ID = "sol_universal_skydive"
        private const val NOTIFICATION_ID = 4104
        private const val MAX_STEPS_PER_GOAL = 22
        private const val IDLE_SESSION_MS = SkydiveVoiceRecoveryPolicy.IDLE_TIMEOUT_MS

        @Volatile var active: SolUniversalSkydiveService? = null
            private set

        private val _state = MutableStateFlow(SolUniversalSkydiveState())
        val state: StateFlow<SolUniversalSkydiveState> = _state.asStateFlow()

        private val ZERO_LEVELS = List(SolVoiceSpectrum.BANDS) { 0f }
        private val _voiceLevels = MutableStateFlow(ZERO_LEVELS)
        /** Isolated high-frequency spectrum stream collected ONLY by the tiny waveform leaf (0 root recompositions). */
        val voiceLevels: StateFlow<List<Float>> = _voiceLevels.asStateFlow()

        /** Starts Universal Skydive directly on a background Virtual Screen (zero MediaProjection popup, Display 0 stays free). */
        fun startOnVirtualScreen(context: Context, task: String = "", slotId: String? = null, muted: Boolean = false,
                                 dockId: String? = null) {
            val intent = Intent(context, SolUniversalSkydiveService::class.java)
                .putExtra(EXTRA_TASK, task)
                .putExtra(EXTRA_USE_VIRTUAL_SCREEN, true)
                .putExtra(EXTRA_RESUME_SLOT, slotId)
                .putExtra(DockSkydiveVoice.EXTRA, dockId)
                .putExtra(EXTRA_MUTED, muted)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            active?.end()
            runCatching { context.stopService(Intent(context, SolUniversalSkydiveService::class.java)) }
        }

        fun setMuted(muted: Boolean) {
            active?.setMicrophoneMuted(muted)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val bgAudioDispatcher = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread({
            // AudioRecord is read in exact 20 ms blocks. Keep the reader schedulable beside
            // Android's audio path so background load cannot delay voice endpointing.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            r.run()
        }, "SolSkydive-Mic")
    }.asCoroutineDispatcher()
    private val bgAsrDispatcher = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "SolSkydive-ASR")
    }.asCoroutineDispatcher()
    private val voiceBars = SolVoiceBars()
    @Volatile private var lastSpectrumZero = true
    @Volatile private var lastVoiceLevelEmitMs = 0L
    @Volatile private var lastActionDiagnostic = ""
    @Volatile private var lastActionUserMessage = ""
    @Volatile private var lastSessionActivityMs = 0L
    private val timeoutTask = object : Runnable {
        override fun run() {
            val idleMs = SystemClock.elapsedRealtime() - lastSessionActivityMs
            if (idleMs < IDLE_SESSION_MS || activeGoalJob?.isActive == true || _state.value.busy || playingTts ||
                speechInFlight || pendingAsr.get() > 0 || continuationJob?.isActive == true) {
                main.postDelayed(this, if (idleMs < IDLE_SESSION_MS) IDLE_SESSION_MS - idleMs else 60_000L)
            } else {
                end("实时会话已空闲 10 分钟，自动结束", timedOut = true)
            }
        }
    }

    private lateinit var app: SolNextApp
    private var handoffOwner: String? = null
    private fun currentOwner() = app.auth.account.value?.let { "${it.uid}@${it.loggedInAtMs}" }
    private var ax: SolOsAccessibilityService? = null
    private lateinit var screen: Rect
    private var overlays: SolSkydiveOverlays? = null
    private var gesture: SolSkydiveGesture? = null
    private var virtualScreenMode: Boolean = false
    private var boundSlotId: String? = null
    @Volatile private var boundVd: ai.sol.next.bg.SolVirtualDisplay? = null
    @Volatile private var vision: UniversalSkydiveModelSession? = null
    private val modelSupportsImage get() = vision?.supportsImage == true
    private var activeGoalJob: Job? = null
    private var voiceJob: Job? = null
    private var takeoverWatchJob: Job? = null
    private var frameMonitorJob: Job? = null
    @Volatile private var liveFrameQueue: LiveFrameQueue<SkydiveLiveVideoChannel>? = null
    private val liveFrameRing = SkydiveLiveFrameRing()
    @Volatile private var liveVideoChannel: SkydiveLiveVideoChannel? = null
    @Volatile private var lastSettledPrewarmMs = 0L
    @Volatile private var slotHumanTakenOver = false
    private var recognizer: SpokenRecognizer? = null
    private var systemTurn: CompletableDeferred<Pair<String?, Int>>? = null
    private var reader: SolVoiceTts? = null
    private val stitcher = SkydiveUtteranceStitcher()
    private var continuationJob: Job? = null
    private val pendingAsr = AtomicInteger()
    private val speakerChecks = SkydiveVoiceRecoveryPolicy.SpeakerChecks()
    @Volatile private var speechInFlight = false
    @Volatile private var headsetActive = false
    @Volatile private var aecAvailable = false
    @Volatile private var routeGeneration = 0L
    @Volatile private var captureGeneration = 0L
    private var routeName = ""
    private var activePackage = ""
    private var lastOutcome = ""
    private var observationJob: Job? = null
    @Volatile private var rollingObservation: Observation? = null
    private data class Observation(
        val screen: SolSpatialScreenMap.Snapshot, val jpeg: String?, val frame: Long, val window: String,
        val displayId: Int, val capturedMs: Long, val imageRequested: Boolean,
    )
    private var senseVoice: SolSenseVoiceOnDeviceEngine? = null
    private var voiceAudioRouter: SolVoiceAudioRouter? = null
    private var spectrum: SolVoiceSpectrum? = null
    private data class CapturedVoiceClip(
        val pcm: ByteArray,
        val overlap: Overlap,
    )

    // Optional MediaProjection frame grabber (for OCR fusion on WebView/games & multimodal JPEG)
    private var mediaProjection: MediaProjection? = null
    private var captureDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureW = 540
    private var captureH = 1200

    private var receiverRegistered = false
    @Volatile private var muted = false
    @Volatile private var playingTts = false
    @Volatile private var lastPlaybackText = ""
    @Volatile private var liveRecorder: AudioRecord? = null
    @Volatile private var micGateEchoUntilMs = 0L
    @Volatile private var echoUntilMs = 0L
    @Volatile private var generation = 0L
    @Volatile private var ttsGeneration = 0L
    private var ttsWatchdog: Runnable? = null
    @Volatile private var ownGestureInFlight = false
    private val sessionMemory = ArrayDeque<String>(10)
    @Volatile private var lastObservedSigs: Set<String> = emptySet()
    @Volatile private var closed = false

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end("屏幕已锁定，Skydive 会话已结束")
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            end()
            stopSelf()
            return START_NOT_STICKY
        }
        val task = intent?.getStringExtra(EXTRA_TASK).orEmpty().trim()
        val voiceMode = task.isEmpty()
        val resumeSlot = intent?.getStringExtra(EXTRA_RESUME_SLOT)?.takeIf { it.isNotBlank() }
        val useVirtualScreen = intent?.getBooleanExtra(EXTRA_USE_VIRTUAL_SCREEN, false) == true
        val projectionIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_PROJECTION, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_PROJECTION)
        }

        // Android 12–16 (targetSdk 36) requires calling startForeground() immediately for ANY
        // service started via startForegroundService(), even if validation fails and we stopSelf().
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Universal Skydive Live Mode", NotificationManager.IMPORTANCE_LOW),
        )
        val stopPending = PendingIntent.getService(
            this,
            1,
            Intent(this, SolUniversalSkydiveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        fun buildNote(title: String): Notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sol_next)
            .setContentTitle(title)
            .setContentText("点击此通知可立即停止实时操控")
            .setContentIntent(stopPending)
            .setOngoing(true)
            .build()

        val baseType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
        } else 0
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            var t = 0
            if (projectionIntent != null) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (voiceMode && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (t == 0) baseType else t
        } else {
            if (projectionIntent != null) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        }
        val foreground = runCatching {
            if (serviceType != 0) startForeground(NOTIFICATION_ID, buildNote("codex go · 正在启动 Skydive…"), serviceType)
            else startForeground(NOTIFICATION_ID, buildNote("codex go · 正在启动 Skydive…"))
        }.onFailure {
            runCatching {
                if (baseType != 0) startForeground(NOTIFICATION_ID, buildNote("codex go · 正在启动 Skydive…"), baseType)
                else startForeground(NOTIFICATION_ID, buildNote("codex go · 正在启动 Skydive…"))
            }
        }

        fun abortStart(error: String): Int {
            DockSkydiveVoice.released(this, error)
            _state.value = SolUniversalSkydiveState(active = false, statusText = error, lastError = error)
            main.post { Toast.makeText(applicationContext, error, Toast.LENGTH_LONG).show() }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (active != null) {
            return START_NOT_STICKY
        }
        dockTicket = intent?.getStringExtra(DockSkydiveVoice.EXTRA)
        if (!DockSkydiveVoice.attach(this, dockTicket, resumeSlot))
            return abortStart("语音会话已变化，请重新开启")
        if (dockTicket != null && (!voiceMode || !useVirtualScreen || foreground.isFailure))
            return abortStart("系统限制了后台录音，请返回应用后重试")
        val nextApp = application as? SolNextApp
        val access = SolOsAccessibilityService.instance
        if (nextApp == null) {
            return abortStart("应用尚未就绪，请重试")
        }
        if (useVirtualScreen) {
            if (!nextApp.bgHelper.connected.value) {
                return abortStart("请先连接无线调试，即可在虚拟屏开启实时语音")
            }
            virtualScreenMode = true
        } else {
            if (access == null) {
                return abortStart("请先开启 codex go 无障碍服务")
            }
            virtualScreenMode = false
        }
        // Stop Official Skydive if running so overlays never collide.
        SolOfficialSkydiveService.stop(this)

        app = nextApp
        handoffOwner = currentOwner()
        ax = access
        access?.dismissTransientEndPill()

        val boundVision = UniversalSkydiveModelSession(app)
        val modelLabel = boundVision.open()
            ?: return abortStart("请先选择可用的免费额度、托管模型、自备密钥或本地模型")
        vision = boundVision
        manager?.notify(NOTIFICATION_ID, buildNote("codex go · 全模型 Skydive 实时模式 ($modelLabel)"))

        active = this
        closed = false
        muted = dockTicket?.let(DockSkydiveVoice::initialMute)
            ?: (voiceMode && intent?.getBooleanExtra(EXTRA_MUTED, false) == true)
        reader = SolVoiceTts(app, communicationMode = voiceMode).also { it.warmUp() }
        recognizer = SpokenRecognizer(app)
        scope.launch {
            boundVision.observeInvalidation {
                if (closed || active !== this@SolUniversalSkydiveService) return@observeInvalidation
                if (!voiceMode) {
                    end("模型配置已变更，当前任务已停止")
                    return@observeInvalidation
                }
                captureGeneration++
                speakerChecks.invalidate()
                interruptInput(fromScreenTouch = false)
                interruptTts()
                continuationJob?.cancel()
                stitcher.reset()
                closeLiveVideoChannel()
                val ready = ensureVision() != null
                if (ready && virtualScreenMode) maybeConnectLiveVideoChannel()
                val label = if (ready) _state.value.modelLabel else "请配置模型"
                val status = if (ready) "已切换至 $label，请重新说出指令" else "请在设置中选择可用模型"
                _state.update { it.copy(modelLabel = label, busy = false, statusText = status,
                    lastUserTranscript = "", lastAiReply = "") }
                manager?.notify(NOTIFICATION_ID, buildNote("codex go · 全模型 Skydive 实时模式 ($label)"))
                resumePhase()
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        }
        receiverRegistered = true

        try {
            if (virtualScreenMode) {
                _state.value = SolUniversalSkydiveState(
                    active = true,
                    voiceMode = voiceMode,
                    muted = muted,
                    busy = !voiceMode,
                    modelLabel = modelLabel,
                    statusText = if (voiceMode) "正在准备虚拟屏实时语音…" else "正在虚拟屏执行：$task",
                    lastError = null,
                )
                touchSessionActivity()
                scope.launch {
                    val bound = withContext(Dispatchers.IO) {
                        runCatching {
                            if (resumeSlot == null) app.vscreenPool.ensureSkydiveSlot()
                            else app.vscreenPool.existingSkydiveSlot(resumeSlot)
                        }.getOrNull()
                    }
                    if (closed) return@launch
                    if (dockTicket?.let { DockSkydiveVoice.bound(this@SolUniversalSkydiveService, it) } == false) {
                        end("任务或对话已变化，已结束语音")
                        return@launch
                    }
                    if (bound == null || !app.vscreenPool.ownsSkydiveDisplay(bound.first, bound.second)) {
                        end(if (resumeSlot != null) "原虚拟屏已不可用，已停止接管" else "无法创建虚拟屏，请检查无线调试连接")
                        return@launch
                    }
                    val (slotId, vd) = bound
                    boundSlotId = slotId
                    boundVd = vd
                    slotHumanTakenOver = app.vscreenPool.isSlotHumanTakeover(slotId)
                    _state.update { it.copy(activeSlotId = slotId) }
                    startVirtualTakeoverWatcher(slotId, vd)
                    startLiveFrameMonitor(vd)
                    maybeConnectLiveVideoChannel()
                    app.vscreenPool.ensureSlotVisibleForSkydive(slotId)
                    vd.boostPreview(2_500L)
                    // Launch Virtual Phone Home Launcher when virtual display is blank/standby so the user
                    // and any non-ChatGPT model immediately see a live, clickable desktop of all installed apps!
                    if (resumeSlot == null) withContext(Dispatchers.IO) {
                        val topPkg = vd.topPackage().trim()
                        if (topPkg.isEmpty() || topPkg == "com.android.systemui" ||
                            vd.displayState.value != ai.sol.next.bg.SolVirtualDisplay.DisplayContentState.ACTIVE
                        ) {
                            vd.startComponent(SolSkydiveHomeActivity.COMPONENT_NAME)
                        }
                    }
                    vd.requestImmediateFrame()
                    screen = Rect(0, 0, vd.width.coerceAtLeast(360), vd.height.coerceAtLeast(640))
                    val (cw, ch) = SolSkydiveVideo.captureSize(screen.width(), screen.height())
                    captureW = cw
                    captureH = ch
                    SolSkydiveWidget.refresh(this@SolUniversalSkydiveService)
                    _state.update {
                        it.copy(
                            statusText = if (voiceMode) "虚拟屏实时语音已就绪（$modelLabel）· 请直接开口" else "正在虚拟屏执行：$task",
                        )
                    }
                    if (voiceMode) {
                        startContinuousVoice()
                    } else {
                        launchGoal(task, endAfterDone = true)
                    }
                }
                return START_NOT_STICKY
            }
            val accessNonNull = checkNotNull(ax)
            screen = readScreenBounds()
            val (cw, ch) = SolSkydiveVideo.captureSize(screen.width(), screen.height())
            captureW = cw
            captureH = ch
            if (projectionIntent != null) {
                startScreenCapture(projectionIntent, cw, ch)
            }
            overlays = SolSkydiveOverlays(accessNonNull, 3_600L, connectingLabel = "正在启动 $modelLabel 实时操控…")
            gesture = SolSkydiveGesture(accessNonNull, screen, overlays!!, 10_000L)
            SolSkydiveWidget.refresh(this)
            accessNonNull.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)

            _state.value = SolUniversalSkydiveState(
                active = true,
                voiceMode = voiceMode,
                muted = muted,
                busy = !voiceMode,
                modelLabel = modelLabel,
                statusText = if (voiceMode) "已就绪（$modelLabel）· 请直接开口说话" else "正在用 $modelLabel 执行：$task",
                lastError = null,
            )
            touchSessionActivity()

            scope.launch {
                delay(420L)
                if (closed) return@launch
                observe()
                overlays?.connected(
                    voice = voiceMode,
                    greeting = if (voiceMode) "你好，直接说想让我做什么" else "正在执行：$task",
                )
                if (voiceMode) {
                    startContinuousVoice()
                } else {
                    launchGoal(task, endAfterDone = true)
                }
            }
        } catch (e: Exception) {
            Log.w("SolUniversalSkydive", "Failed to start universal Skydive", e)
            end("无法启动全模型 Skydive，请检查无障碍与麦克风权限")
        }
        return START_NOT_STICKY
    }

    private fun touchSessionActivity() {
        if (dockTicket != null) return
        lastSessionActivityMs = SystemClock.elapsedRealtime()
        val arm = {
            if (!closed) {
                main.removeCallbacks(timeoutTask)
                main.postDelayed(timeoutTask, IDLE_SESSION_MS)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) arm() else main.post { arm() }
    }

    private fun readScreenBounds(): Rect {
        if (virtualScreenMode) {
            val vd = boundVd
            if (vd != null) return Rect(0, 0, vd.width.coerceAtLeast(360), vd.height.coerceAtLeast(640))
        }
        val wm = (ax ?: this).getSystemService(WindowManager::class.java)!!
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Rect(wm.maximumWindowMetrics.bounds)
        } else {
            val dm = (ax ?: this).resources.displayMetrics
            Rect(0, 0, dm.widthPixels, dm.heightPixels)
        }
    }

    private fun startScreenCapture(projectionData: Intent, width: Int, height: Int) {
        val mgr = getSystemService(MediaProjectionManager::class.java) ?: return
        val proj = runCatching { mgr.getMediaProjection(android.app.Activity.RESULT_OK, projectionData) }.getOrNull() ?: return
        mediaProjection = proj
        val thread = HandlerThread("SolUnivSkydive-Cap").apply { start() }
        captureThread = thread
        val handler = Handler(thread.looper)
        proj.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    main.post { stopScreenCapture() }
                }
            },
            handler,
        )
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        val dpi = resources.displayMetrics.densityDpi.coerceAtLeast(160)
        captureDisplay = runCatching {
            proj.createVirtualDisplay(
                "SolUniversalSkydive",
                width,
                height,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler,
            )
        }.getOrNull()
    }

    private fun stopScreenCapture() {
        runCatching { captureDisplay?.release() }
        captureDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        runCatching { captureThread?.quitSafely() }
        captureThread = null
    }

    private fun grabLatestBitmap(): Bitmap? {
        val reader = imageReader ?: return null
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return null
        return try {
            val plane = image.planes.firstOrNull() ?: return null
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val rowPadding = rowStride - pixelStride * image.width
            val full = Bitmap.createBitmap(
                image.width + rowPadding / pixelStride,
                image.height,
                Bitmap.Config.ARGB_8888,
            )
            full.copyPixelsFromBuffer(plane.buffer)
            if (rowPadding == 0) {
                full
            } else {
                val cropped = Bitmap.createBitmap(full, 0, 0, image.width, image.height)
                full.recycle()
                cropped
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { image.close() }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    fun observe() {
        if (active !== this || closed || virtualScreenMode) return
        val bounds = readScreenBounds()
        if (bounds != screen) {
            screen.set(bounds)
            val (cw, ch) = SolSkydiveVideo.captureSize(screen.width(), screen.height())
            captureW = cw
            captureH = ch
        }
        val target = resolveSafeWindow()
        val allowed = target != null
        overlays?.targetChanged(allowed)
    }

    /** Observes Virtual Screen manual touch takeover so Universal Skydive yields immediately like Joyride. */
    private fun startVirtualTakeoverWatcher(slotId: String, vd: ai.sol.next.bg.SolVirtualDisplay) {
        takeoverWatchJob?.cancel()
        takeoverWatchJob = scope.launch {
            var prev = app.vscreenPool.isSlotHumanTakeover(slotId)
            slotHumanTakenOver = prev
            app.vscreenPool.snapshot.collect { snap ->
                if (closed) return@collect
                val taken = snap.slots.firstOrNull { it.id == slotId }?.humanTakeover == true
                if (taken != prev) {
                    prev = taken
                    slotHumanTakenOver = taken
                    liveFrameQueue?.clear()
                    rollingObservation = null
                    liveFrameRing.reset()
                    if (taken) {
                        generation++
                        interruptTts()
                        if (activeGoalJob?.isActive == true) {
                            activeGoalJob?.cancel()
                            activeGoalJob = null
                        }
                        resumePhase()
                        ai.sol.next.bg.SkydiveVirtualHud.emitStatus(vd.displayId, "用户接管中")
                        _state.update {
                            it.copy(busy = false, statusText = "你已接管虚拟屏 · 操作完点「交回」或开口继续")
                        }
                    } else {
                        // A human may have changed the page and left it motionless.
                        liveVideoChannel?.let { queueCurrentFrame(it) }
                        ai.sol.next.bg.SkydiveVirtualHud.emitStatus(vd.displayId, "AI 已恢复控制")
                        _state.update {
                            it.copy(statusText = "已交回控制权 · 请直接开口继续")
                        }
                    }
                }
            }
        }
    }

    // Keep observation, transport and optional spatial prewarming independent.
    // A slow encoder cannot block screen deltas or cause a queue of old images.
    private fun startLiveFrameMonitor(vd: ai.sol.next.bg.SolVirtualDisplay) {
        frameMonitorJob?.cancel()
        liveFrameQueue?.clear()
        val queue = LiveFrameQueue<SkydiveLiveVideoChannel>()
        liveFrameQueue = queue
        liveFrameRing.reset()
        fun available() = !closed && liveFrameQueue === queue && boundVd === vd &&
            vd.aliveCached && !vd.isSecureProtected && !slotHumanTakenOver
        frameMonitorJob = scope.launch(Dispatchers.IO) {
            var warming: Job? = null
            launch {
                while (isActive) {
                    queue.await()
                    var drainWaitMs = 24L
                    while (isActive) {
                        val next = queue.peek() ?: break
                        val channel = next.owner
                        if (!available() || liveVideoChannel !== channel || !channel.isReady) {
                            queue.take(next)
                            continue
                        }
                        val active = _state.value.busy || speechInFlight
                        val now = SystemClock.uptimeMillis()
                        val wait = channel.remainingFrameDelay(now, next.epoch, next.cells, next.major, active)
                        if (wait > 0L) {
                            // A new page can advance the deadline while a smaller change waits.
                            queue.awaitPriorityChange(if (active || next.major) wait else minOf(wait, 60L))
                            continue
                        }
                        if (!queue.take(next)) continue
                        val job = currentCoroutineContext()[Job]
                        var deferred = false
                        channel.maybePushFrame(
                            nowMs = now, frameEpoch = next.epoch, diffCells = next.cells,
                            majorChange = next.major, turnActive = active,
                            eligible = { job?.isActive == true && queue.valid(next) && available() &&
                                liveVideoChannel === channel && vision?.current() == true &&
                                dockTicket?.let { DockSkydiveVoice.bound(this@SolUniversalSkydiveService, it) } != false &&
                                boundSlotId?.let { app.vscreenPool.ownsSkydiveDisplay(it, vd) } == true },
                            onBackpressure = { deferred = queue.defer(next) },
                        ) {
                            val bmp = vd.latestPreviewBitmapCopy() ?: return@maybePushFrame null
                            try { encodeBudgetedJpegBase64(bmp) }
                            finally { if (!bmp.isRecycled) bmp.recycle() }
                        }
                        if (deferred) {
                            // OkHttp has no drain callback. Back off without blocking input or reading more pixels.
                            delay(drainWaitMs)
                            drainWaitMs = minOf(250L, drainWaitMs * 2)
                        } else drainWaitMs = 24L
                    }
                }
            }
            vd.frameSequence.collect {
                if (!available()) {
                    queue.clear()
                    return@collect
                }
                val nowMs = SystemClock.uptimeMillis()
                val epoch = vd.frameEpoch
                val (_, grid) = vd.captureLumaBaseline()
                val transition = liveFrameRing.onFrame(
                    frameEpoch = epoch, uptimeMs = nowMs, grid = grid,
                    packageName = vd.cachedTopPackage(), windowSig = quickVirtualWindowSig(vd.displayId),
                )
                val channel = liveVideoChannel
                if (channel != null && channel.isReady && available()) {
                    val active = _state.value.busy || speechInFlight
                    if (SkydiveLiveVideoProtocol.observesChange(transition.diffCells, transition.majorChange, active) ||
                        queue.pending() || channel.needsHeartbeat(nowMs, active)) {
                        queue.offer(channel, epoch, transition.diffCells, transition.majorChange)
                    }
                }
                val prewarmCooldownMs = if (modelSupportsImage) 650L else 320L
                if ((transition.justSettled || transition.majorChange) && warming?.isActive != true &&
                    available() && !_state.value.busy && !muted && nowMs - lastSettledPrewarmMs >= prewarmCooldownMs
                ) {
                    lastSettledPrewarmMs = nowMs
                    val version = generation
                    warming = launch prewarm@{
                        if (!available() || generation != version || _state.value.busy || muted) return@prewarm
                        val snap = runCatching { observeScreen(lastObservedSigs, treeOnly = !modelSupportsImage) }.getOrNull()
                        if (snap != null && isActive && available() && generation == version && !muted &&
                            !_state.value.busy && snap.frame == vd.frameEpoch) rollingObservation = snap
                    }
                }
            }
        }
    }

    private fun closeLiveVideoChannel() {
        liveFrameQueue?.clear()
        runCatching { liveVideoChannel?.close() }
        liveVideoChannel = null
        _state.update { it.copy(liveFrameStreamActive = false) }
    }

    private fun maybeConnectLiveVideoChannel() {
        closeLiveVideoChannel()
        val session = vision ?: return
        val spec = session.liveVideoSpec() ?: return
        val channel = SkydiveLiveVideoChannel(
            backend = spec.backend,
            baseUrl = spec.baseUrl,
            apiKey = spec.apiKey,
            model = spec.model,
            systemPrompt = SolUniversalSkydiveEngine.SYSTEM_PROMPT,
        )
        // Bind before connecting. A model switch or shutdown now closes any in-flight handshake.
        liveVideoChannel = channel
        scope.launch {
            val connected = try {
                withContext(Dispatchers.IO) { channel.connect() }
            } catch (e: CancellationException) {
                channel.close()
                throw e
            } catch (_: Exception) { false }
            if (closed || !connected || liveVideoChannel !== channel || vision !== session || !session.current()) {
                channel.close()
                if (liveVideoChannel === channel) closeLiveVideoChannel()
                return@launch
            }
            _state.update { it.copy(liveFrameStreamActive = true) }
            queueCurrentFrame(channel)
        }
    }

    // Bootstrap, resume and live changes share the same single sender.
    private fun queueCurrentFrame(channel: SkydiveLiveVideoChannel) {
        val queue = liveFrameQueue ?: return
        val vd = boundVd ?: return
        if (closed || slotHumanTakenOver || !vd.aliveCached || vd.isSecureProtected ||
            liveVideoChannel !== channel || !channel.isReady || vision?.current() != true) return
        queue.offer(channel, vd.frameEpoch, 64, true)
    }

    private fun enqueueHandoff(goal: String, text: String, snap: SolSpatialScreenMap.Snapshot?): Boolean {
        val owner = handoffOwner?.takeIf { it == currentOwner() }
        val queued = owner != null && buildCodexHandoffPayload(goal, text, snap).let { payload ->
            dockTicket?.let { DockSkydiveVoice.enqueue(this, it, payload) }
                ?: CodexVoiceHandoffs.enqueue(owner, payload)
        }
        val summary = when {
            queued -> "内容已排队，等待同步到 Codex 对话框。"
            owner != null && CodexVoiceHandoffs.pending.value.size >= CodexVoiceHandoffs.CAPACITY ->
                "待同步队列已满，这条内容没有加入。请先打开 Codex 对话框。"
            else -> "当前账号无法接收内容，请检查 Codex 登录状态后重试。"
        }
        rememberTurn(goal, summary)
        overlays?.announce(summary)
        _state.update { it.copy(busy = false, statusText = summary) }
        speakSynced(summary)
        return queued
    }

    private fun buildCodexHandoffPayload(goal: String, explicitText: String, snap: SolSpatialScreenMap.Snapshot?): String {
        val body = explicitText.trim().ifBlank { goal.trim() }
        val screenBits = snap?.elements
            ?.map { it.text.trim() }
            ?.filter { it.length >= 2 && !it.startsWith("[密码") }
            ?.distinct()
            ?.take(10)
            ?.joinToString(" | ")
            .orEmpty()
        return buildString {
            append(body)
            if (snap != null && (snap.packageName.isNotBlank() || screenBits.isNotBlank())) {
                append("\n\n[来自虚拟屏实时画面")
                if (snap.packageName.isNotBlank()) append(" · ${snap.packageName}")
                append("]")
                if (screenBits.isNotBlank()) append("\n可见关键信息：$screenBits")
            }
        }
    }

    /** Instant touch-to-yield whenever the user touches Display 0, or explicit voice stop on Virtual Screen. */
    fun interruptInput(fromScreenTouch: Boolean = true) {
        if (active !== this || closed) return
        if (fromScreenTouch && (ownGestureInFlight || virtualScreenMode)) return
        generation++
        if (fromScreenTouch) interruptTts()
        gesture?.cancel()
        if (activeGoalJob?.isActive == true) {
            activeGoalJob?.cancel()
            activeGoalJob = null
            _state.update { it.copy(busy = false, statusText = "已暂停操作 · 随时开口继续指挥") }
            overlays?.announce("已暂停操作，随时说话继续")
        }
        if (fromScreenTouch) resumePhase()
    }

    // Never continue an old command, speech or screen history under a different model/account.
    // Only a fresh utterance may start work on the new route.
    private fun ensureVision(): UniversalSkydiveModelSession? {
        val current = vision ?: return null
        if (current.current()) return current
        stopObserving()
        synchronized(sessionMemory) { sessionMemory.clear() }
        lastObservedSigs = emptySet()
        lastPlaybackText = ""
        activePackage = ""
        val label = current.open() ?: return null
        _state.update { it.copy(modelLabel = label, lastAiReply = "") }
        return current
    }

    fun setMicrophoneMuted(value: Boolean) {
        if (muted == value) return
        muted = value
        captureGeneration++
        speakerChecks.invalidate()
        if (value) {
            if (dockTicket != null) {
                routeGeneration++
                stopActiveRecorder()
            }
            stopObserving()
            continuationJob?.cancel()
            stitcher.reset()
            speechInFlight = false
            systemTurn?.complete(null to SpeechRecognizer.ERROR_CLIENT)
            recognizer?.stop()
            lastSpectrumZero = true
            _voiceLevels.value = ZERO_LEVELS
        }
        _state.update {
            it.copy(
                muted = value,
                voicePhase = if (value) SkydiveVoicePhase.IDLE else SkydiveVoicePhase.LISTENING,
                statusText = if (value) "已静音（点击取消静音继续指挥）" else "正在聆听 · 直接说出指令",
            )
        }
    }

    private fun resolveSafeWindow(): Triple<Int, String, SolA11yImeInjector.Binding?>? {
        if (virtualScreenMode) return null
        val access = ax ?: return null
        if (SolOsAccessibilityService.instance !== access) return null
        val kg = access.getSystemService(KeyguardManager::class.java)
        val pm = access.getSystemService(PowerManager::class.java)
        if (kg?.isKeyguardLocked == true || pm?.isInteractive == false) return null
        val all = runCatching { access.windows }.getOrNull().orEmpty()
        val focused = all.firstOrNull { it.isFocused } ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && focused.displayId != 0) return null
        val root = runCatching { focused.root }.getOrNull()
        try {
            val verifiedBinding = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val bound = access.currentImeBinding()
                val ime = access.inputMethod
                val info = ime?.currentInputEditorInfo
                if (bound != null && focused.isActive && ime != null && ime.currentInputStarted &&
                    ime.currentInputConnection != null && info != null &&
                    bound.matches(focused.id, info.packageName, info.inputType)
                ) bound else null
            } else null
            val pkg = root?.packageName?.toString() ?: verifiedBinding?.packageName ?: return null
            if (!SolSkydiveNavigationGuard.isNavigationAllowed(focused.type, pkg, packageName, root)) return null
            return Triple(focused.id, pkg, verifiedBinding?.takeIf { it.packageName == pkg })
        } finally {
            runCatching { root?.recycle() }
        }
    }

    private suspend fun captureSpatialSnapshot(
        previousSigs: Set<String>,
        treeOnly: Boolean = false,
        includeJpeg: Boolean = true,
        zoom: SolUniversalSkydiveEngine.ActionInstruction? = null,
        verifyOcr: Boolean = false,
    ): Pair<SolSpatialScreenMap.Snapshot, String?> {
        val wantJpeg = includeJpeg && modelSupportsImage
        suspend fun fromFrame(
            base: SolSpatialScreenMap.Snapshot, sparse: Boolean, bitmap: Bitmap?,
        ): Pair<SolSpatialScreenMap.Snapshot, String?> {
            val frame = bitmap ?: return base to null
            try {
                val boxes = if (sparse || verifyOcr) SolSpatialScreenMap.extractOcrBoxes(frame) else emptyList()
                val live = if (boxes.isEmpty()) base else SolSpatialScreenMap.buildSnapshot(
                    base.packageName, base.screenWidth, base.screenHeight,
                    SolSpatialScreenMap.fuseOcrBoxes(base.elements, boxes), base.hasWebView,
                    base.keyboardVisible, previousSigs,
                )
                if (zoom == null) return live to if (wantJpeg) encodeBudgetedJpegBase64(frame) else null
                // Use the very same display frame for the full map, crop, OCR and optional image.
                val region = SkydiveActionGuard.zoomRegion(zoom, live) ?: return live to null
                if (frame.width <= 0 || frame.height <= 0) return live to null
                val x = (region.left * frame.width / 1000).coerceIn(0, frame.width - 1)
                val y = (region.top * frame.height / 1000).coerceIn(0, frame.height - 1)
                val w = (((region.right * frame.width + 999) / 1000) - x).coerceIn(1, frame.width - x)
                val h = (((region.bottom * frame.height + 999) / 1000) - y).coerceIn(1, frame.height - y)
                val crop = Bitmap.createBitmap(frame, x, y, w, h)
                try {
                    val detail = region.describe(SolSpatialScreenMap.extractOcrBoxes(crop, roiHighResolution = true))
                    val image = if (wantJpeg) encodeBudgetedJpegBase64(crop) else null
                    return live.copy(promptText = live.promptText + detail, zoomed = true) to image
                } finally {
                    if (crop !== frame) crop.recycle()
                }
            } finally {
                frame.recycle()
            }
        }
        if (virtualScreenMode) {
            val vd = boundVd
            if (vd == null || !vd.aliveCached) {
                return SolSpatialScreenMap.buildSnapshot("", screen.width(), screen.height(), emptyList(), hasWebView = false, keyboardVisible = false) to null
            }
            val vdBounds = Rect(0, 0, vd.inputWidth.coerceAtLeast(1), vd.inputHeight.coerceAtLeast(1))
            val (baseSnap, isSparse) = withContext(Dispatchers.IO) {
                val access = SolOsAccessibilityService.instance
                val root = runCatching { access?.rootOnDisplay(vd.displayId) }.getOrNull()
                try {
                    val pkg = vd.topPackage().ifBlank { root?.packageName?.toString().orEmpty() }
                    val a11ySnap = SolSpatialScreenMap.fromAccessibilityRoot(
                        root = root,
                        packageName = pkg,
                        screenBounds = vdBounds,
                        keyboardVisible = false,
                        ocrBoxes = emptyList(),
                        previousIdsByHash = previousSigs,
                    )
                    // Shell UiAutomation TSV fallback when AccessibilityService isn't enabled on the Virtual Display.
                    val snap = if (a11ySnap.elements.isEmpty()) {
                        val tsv = runCatching {
                            app.bgHelper.currentShell()?.dumpUiTreeTsv(vd.displayId, vdBounds.width(), vdBounds.height()).orEmpty()
                        }.getOrDefault("")
                        if (tsv.isNotBlank()) {
                            SolSpatialScreenMap.fromShellUiTreeTsv(
                                tsv = tsv,
                                packageName = pkg,
                                screenWidth = vdBounds.width(),
                                screenHeight = vdBounds.height(),
                                previousSignatures = previousSigs,
                            )
                        } else a11ySnap
                    } else a11ySnap
                    snap to (snap.sparse || snap.elements.size < 4)
                } finally {
                    runCatching { root?.recycle() }
                }
            }
            if (treeOnly || (!isSparse && !verifyOcr && !wantJpeg && zoom == null)) return baseSnap to null
            return withContext(Dispatchers.Default) {
                if (!vd.aliveCached || vd.isSecureProtected || boundVd !== vd || slotHumanTakenOver ||
                    boundSlotId?.let { app.vscreenPool.ownsSkydiveDisplay(it, vd) } != true) return@withContext baseSnap to null
                fromFrame(baseSnap, isSparse, vd.latestFullBitmapCopy() ?: vd.latestPreviewBitmapCopy())
            }
        }
        val access = ax ?: return SolSpatialScreenMap.buildSnapshot("", screen.width(), screen.height(), emptyList(), hasWebView = false, keyboardVisible = false) to null
        // 1. Collect Accessibility Tree on main thread (safe window ownership).
        val (baseSnap, isSparse) = withContext(Dispatchers.Main.immediate) {
            val all = runCatching { access.windows }.getOrNull().orEmpty()
            val focused = all.firstOrNull { it.isFocused }
            val kbVisible = all.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            val root = runCatching { focused?.root }.getOrNull()
            try {
                val pkg = root?.packageName?.toString().orEmpty()
                val snap = SolSpatialScreenMap.fromAccessibilityRoot(
                    root = root,
                    packageName = pkg,
                    screenBounds = screen,
                    keyboardVisible = kbVisible,
                    ocrBoxes = emptyList(),
                    previousIdsByHash = previousSigs,
                )
                snap to snap.sparse
            } finally {
                runCatching { root?.recycle() }
            }
        }

        // 2. Grab optional live screen bitmap when needed (OCR spatial fusion for sparse/WebView/games OR multimodal JPEG).
        if (treeOnly || mediaProjection == null ||
            (!isSparse && !verifyOcr && !wantJpeg && zoom == null)) return baseSnap to null
        return withContext(Dispatchers.Default) {
            fromFrame(baseSnap, isSparse, grabLatestBitmap())
        }
    }

    private fun sameSurface(source: Observation): Boolean {
        if (closed || slotHumanTakenOver) return false
        if (!virtualScreenMode) {
            val window = resolveSafeWindow() ?: return false
            return source.displayId == 0 && source.window == window.first.toString() &&
                source.screen.packageName == window.second && mediaProjection != null
        }
        val vd = boundVd ?: return false
        val slot = boundSlotId ?: return false
        return vd.aliveCached && !vd.isSecureProtected && source.displayId == vd.displayId &&
            app.vscreenPool.ownsSkydiveDisplay(slot, vd) && source.window == quickVirtualWindowSig(vd.displayId)
    }

    private suspend fun observeZoom(
        action: SolUniversalSkydiveEngine.ActionInstruction,
        source: Observation,
        goal: String,
        previous: Set<String>,
    ): Observation? {
        fun allowed(screen: SolSpatialScreenMap.Snapshot) =
            SkydiveActionGuard.allows(action, screen, goal, false, app.settings.currentSensitivePolicy())
        if (!allowed(source.screen) || !sameSurface(source)) return null
        val (live, image) = captureSpatialSnapshot(previous, zoom = action,
            verifyOcr = SkydiveActionGuard.requiresOcr(action, source.screen))
        if (!live.zoomed || !sameSurface(source) || !allowed(live) ||
            !SkydiveActionGuard.targetStillMatches(action, source.screen, live)) return null
        return source.copy(screen = live, jpeg = image, capturedMs = SystemClock.uptimeMillis())
    }

    private data class PendingToolOutputs(
        val channel: SkydiveLiveVideoChannel,
        val calls: List<LiveServerEvent.ToolCall>,
        val epoch: Long,
        val ok: Boolean = false,
        val detail: String = "interrupted: verify before retrying",
    )

    private fun reconnectIfRetired(channel: SkydiveLiveVideoChannel) {
        if (!closed && virtualScreenMode && liveVideoChannel === channel && !channel.isReady &&
            _state.value.liveFrameStreamActive && vision?.current() == true
        ) maybeConnectLiveVideoChannel()
    }

    private fun launchGoal(
        goal: String,
        endAfterDone: Boolean,
        initialSnapshot: Observation? = null,
    ) {
        activeGoalJob?.cancel()
        val startGen = ++generation
        activeGoalJob = scope.launch {
            _state.update { it.copy(busy = true, statusText = "正在理解：$goal") }
            overlays?.announce("正在思考：${goal.take(24)}")
            val history = mutableListOf<String>()
            var prevSigs = lastObservedSigs
            var lastHash = 0L
            var stuckCount = 0
            var pendingZoom: Observation? = null
            var lastFailedActionKey = ""
            var sameFailureCount = 0
            var pendingTools: PendingToolOutputs? = null
            val progress = SkydiveGoalProgress()
            lastOutcome = ""
            try {
                val v = vision ?: return@launch
                for (step in 1..MAX_STEPS_PER_GOAL) {
                    ensureActive()
                    if (closed || generation != startGen) return@launch
                    if (!v.current()) return@launch
                    if (!playingTts) phase(SkydiveVoicePhase.THINKING)
                    // System-1 Scene Yield: ONLY wait up to 140ms on a full-page/app jump (SCENE_CHANGE);
                    // NEVER delay normal animations, videos, or live carousels — real-time speed stays #1!
                    val liveVdForSettle = boundVd
                    if (step > 1 && liveVdForSettle != null && liveVdForSettle.aliveCached &&
                        liveFrameRing.isSettlingMajorScene(SystemClock.uptimeMillis(), windowMs = 140L)
                    ) {
                        val settleDeadline = SystemClock.uptimeMillis() + 140L
                        while (SystemClock.uptimeMillis() < settleDeadline && !closed && generation == startGen &&
                            liveFrameRing.isSettlingMajorScene(SystemClock.uptimeMillis(), windowMs = 140L)
                        ) {
                            val seq = liveVdForSettle.frameSequence.value
                            withTimeoutOrNull(45L) {
                                liveVdForSettle.frameSequence.first { it != seq }
                            }
                        }
                    }
                    val zoomed = pendingZoom?.takeIf(::sameSurface)
                    pendingZoom = null
                    val source = zoomed ?: if (step == 1 && initialSnapshot != null &&
                        initialSnapshot.window == quickVirtualWindowSig(initialSnapshot.displayId) &&
                        initialSnapshot.frame == boundVd?.frameEpoch && initialSnapshot.imageRequested == modelSupportsImage
                    ) initialSnapshot else observeScreen(prevSigs)
                    val snap = source.screen
                    val jpegBase64 = if (modelSupportsImage) source.jpeg else null
                    if (closed || generation != startGen) return@launch
                    activePackage = snap.packageName
                    // A missing cache must not disqualify a local command. Retry matching on this fresh tree.
                    if (step == 1 && !endAfterDone) {
                        val reflex = SolUniversalSkydiveEngine.matchScreenAwareReflex(goal, snap)
                        if (reflex != null && SkydiveActionGuard.allows(reflex.action, snap, goal, true, app.settings.currentSensitivePolicy())) {
                            val ok = executeGuarded(reflex.action, source, goal, startGen)
                            progress.record(reflex.action.type, ok)
                            lastOutcome = reflex.action.type + if (ok) " ok" else " " + lastActionDiagnostic
                            if (ok) {
                                rememberTurn(goal, reflex.label)
                                _state.update { it.copy(statusText = reflex.label) }
                                speakSynced(reflex.say.ifBlank { "已${reflex.label}" })
                                return@launch
                            }
                            if (lastActionDiagnostic.startsWith("protected")) {
                                val failMsg = SkydiveVoiceActionSync.verifiedOutcomeSpeech(
                                    reflex.action, reflex.say, ok = false,
                                    diagnostic = lastActionDiagnostic, userMessage = lastActionUserMessage,
                                ) ?: "这一步需要你手动确认。"
                                _state.update { it.copy(statusText = failMsg) }
                                speakSynced(failMsg)
                                rememberTurn(goal, failMsg)
                                return@launch
                            }
                            history += lastOutcome
                            if (lastActionDiagnostic.startsWith("stale_screen")) continue
                        }
                    }
                    if (snap.layoutHash == lastHash && step > 1) stuckCount++ else stuckCount = 0
                    lastHash = snap.layoutHash
                    prevSigs = SolSpatialScreenMap.signaturesOf(snap)
                    lastObservedSigs = prevSigs
                    if (stuckCount >= 4) {
                        val msg = "页面连续未变化，已暂停等待你的进一步指示"
                        overlays?.announce(msg)
                        _state.update { it.copy(statusText = msg) }
                        speakSynced(msg)
                        rememberTurn(goal, msg)
                        return@launch
                    }

                    val temporalBlock = buildString {
                        val streamText = liveFrameRing.formatTemporalPromptBlock(
                            nowMs = SystemClock.uptimeMillis(),
                            currentFrameEpoch = source.frame,
                            currentPackage = snap.packageName,
                        )
                        if (streamText.isNotEmpty()) appendLine(streamText)
                        SkydiveLiveFrameAnalyzer.detectSplashSkipCandidate(snap)?.let { chip ->
                            appendLine("SYSTEM1_HINT: splash skip chip visible: [${chip.id}] \"${chip.text}\" @(${chip.cx},${chip.cy})")
                        }
                    }.trimEnd()
                    fun prompt(image: Boolean) = SolUniversalSkydiveEngine.buildUserPrompt(
                        goal = goal,
                        screen = snap,
                        history = history,
                        stepIndex = step,
                        maxSteps = MAX_STEPS_PER_GOAL,
                        hasImageAttached = image,
                        sessionMemory = synchronized(sessionMemory) { sessionMemory.toList() },
                        liveFrameStream = temporalBlock,
                    )
                    val userPrompt = prompt(jpegBase64 != null)
                    var streamedLabelShown = false
                    var streamedInk: SolUniversalSkydiveEngine.InkInstruction? = null
                    val clauses = SolUniversalSkydiveEngine.StreamingSay()
                    var streamedTurn: SpokenTurn? = null
                    var streamingSpeechUnlocked = false
                    var actionFound = false
                    var streamingHandoff = false
                    var earlyAction: SolUniversalSkydiveEngine.StreamingAction? = null
                    var earlyActionResult: Deferred<Boolean>? = null
                    var lastOffset = 0
                    val onStreamDelta: (CharSequence) -> Unit = delta@{ partial ->
                        if (closed || generation != startGen) return@delta
                        val from = lastOffset
                        lastOffset = partial.length
                        if (streamingSpeechUnlocked) {
                            val turn = streamedTurn ?: SpokenTurn(startGen).also { streamedTurn = it }
                            clauses.push(partial, turn::offer)
                        }
                        if (partial.indexOf('}', from) < 0 && !actionFound) return@delta
                        if (streamedInk == null && partial.indexOf("\"ink\"") >= 0) {
                            SolUniversalSkydiveEngine.extractCompletedStreamingInk(partial)?.let {
                                val ink = SolUniversalSkydiveEngine.groundInk(it, snap)
                                streamedInk = ink
                                main.post {
                                    if (!closed && generation == startGen && v.current()) renderInk(ink)
                                }
                            }
                        }
                        if (!actionFound) {
                            val candidate = SolUniversalSkydiveEngine.extractCompletedStreamingAction(partial) ?: return@delta
                            actionFound = true
                            streamingHandoff = candidate.action.type == "codex_handoff"
                            if (streamingHandoff) return@delta
                            // Stream only terminal replies (`done`/`need_user`),
                            // while mutating screen actions execute in parallel and speak only after verification!
                            if (SkydiveVoiceActionSync.shouldSpeakBeforeAction(candidate.action.type)) {
                                streamingSpeechUnlocked = true
                                val turn = streamedTurn ?: SpokenTurn(startGen).also { streamedTurn = it }
                                clauses.push(partial, turn::offer)
                            } else {
                                val action = SolUniversalSkydiveEngine.groundAction(candidate.action, snap)
                                if (SkydiveActionGuard.allows(action, snap, goal, true, app.settings.currentSensitivePolicy())) {
                                    earlyAction = candidate.copy(action = action)
                                    // Structured child of this goal, canceled by touch, takeover and barge-in.
                                    earlyActionResult = async {
                                        val ok = v.current() && executeGuarded(action, source, goal, startGen)
                                        progress.record(action.type, ok)
                                        ok
                                    }
                                }
                            }
                        }
                        if (actionFound && !streamingHandoff && !streamedLabelShown) {
                            val lbl = SolUniversalSkydiveEngine.extractStreamingLabel(partial)
                            if (!lbl.isNullOrBlank()) {
                                streamedLabelShown = true
                                main.post {
                                    if (!closed && generation == startGen && v.current()) {
                                        overlays?.announce(lbl)
                                        if (virtualScreenMode) {
                                            boundVd?.let { vd -> ai.sol.next.bg.SkydiveVirtualHud.emitStatus(vd.displayId, lbl) }
                                        }
                                        _state.update { it.copy(statusText = lbl) }
                                    }
                                }
                            }
                        }
                    }
                    // Track 1 Fast-Path: when a native live-video-frame WebSocket (Gemini Live / Realtime) is ready,
                    // execute directly on the persistent video-frame stream, falling back transparently to Track 2+3 on error.
                    val feedback = pendingTools
                    val liveWs = liveVideoChannel?.takeIf { it.isReady && (feedback == null || it === feedback.channel) }
                    if (liveWs != null) {
                        pendingTools = null
                        val liveTurn = try {
                            if (feedback == null) {
                                liveWs.executeTurn(promptText = prompt(false), timeoutMs = 5_500L)
                            } else {
                                // This result is the next turn. Do not repeat the user message or request a second reply.
                                liveWs.awaitAfterToolResponse(
                                    feedback.calls, feedback.ok,
                                    "${feedback.detail}\nSTEP: $step/$MAX_STEPS_PER_GOAL\nCURRENT_SCREEN:\n${snap.promptText}",
                                    source.frame, timeoutMs = 5_500L,
                                )
                            }
                        } finally {
                            reconnectIfRetired(liveWs)
                        }
                        ensureActive()
                        if (closed || generation != startGen || !v.current()) return@launch
                        if (liveTurn != null) {
                            val toolCall = liveTurn.toolCalls.firstOrNull()
                            if (toolCall != null) {
                                pendingTools = PendingToolOutputs(liveWs, liveTurn.toolCalls, source.frame)
                            }
                            val liveDecision = when {
                                toolCall == null -> SolUniversalSkydiveEngine.parseDecision(liveTurn.text)
                                toolCall.name == SkydiveLiveVideoProtocol.TOOL_NAME ->
                                    SkydiveLiveVideoProtocol.toolCallToDecision(toolCall.argsJson)
                                else -> null
                            }
                            if (liveDecision != null) {
                                val grounded = SolUniversalSkydiveEngine.groundAction(liveDecision.action, snap)
                                when (grounded.type) {
                                    "done" -> {
                                        pendingTools = pendingTools?.copy(ok = true, detail = "done")
                                        val summary = liveDecision.say.ifBlank { liveTurn.text.ifBlank { "已完成" } }
                                        rememberTurn(goal, summary)
                                        _state.update { it.copy(busy = false, statusText = summary) }
                                        speakSynced(summary)
                                        return@launch
                                    }
                                    "need_user" -> {
                                        pendingTools = pendingTools?.copy(ok = true, detail = "paused for user")
                                        val promptMsg = liveDecision.say.ifBlank { "此步骤需要你手动确认" }
                                        rememberTurn(goal, "需用户确认: $promptMsg")
                                        overlays?.announce(promptMsg)
                                        _state.update { it.copy(busy = false, statusText = promptMsg) }
                                        speakSynced(promptMsg)
                                        return@launch
                                    }
                                    "codex_handoff" -> {
                                        val queued = enqueueHandoff(goal, grounded.text, snap)
                                        pendingTools = pendingTools?.copy(
                                            ok = queued, detail = if (queued) "queued, awaiting delivery" else "not queued",
                                        )
                                        return@launch
                                    }
                                    else -> {
                                        val ok = executeGuarded(grounded, source, goal, startGen)
                                        val outcome = grounded.type + if (ok) " ok" else " " + lastActionDiagnostic.ifBlank { "failed" }
                                        lastOutcome = outcome
                                        pendingTools = pendingTools?.copy(ok = ok, detail = outcome)
                                        progress.record(grounded.type, ok)
                                        ensureActive()
                                        if (closed || generation != startGen || !v.current()) return@launch
                                        val spoken = SkydiveVoiceActionSync.verifiedOutcomeSpeech(
                                            action = grounded,
                                            decisionSay = liveDecision.say,
                                            ok = ok,
                                            diagnostic = lastActionDiagnostic,
                                            userMessage = lastActionUserMessage,
                                        )
                                        if (spoken != null) {
                                            _state.update { it.copy(statusText = spoken) }
                                            speakSynced(spoken)
                                        }
                                        if (!ok && (lastActionDiagnostic.startsWith("protected") ||
                                                lastActionDiagnostic == "already_on_main_display" ||
                                                lastActionDiagnostic == "app_not_installed")
                                        ) {
                                            rememberTurn(goal, spoken ?: lastActionDiagnostic)
                                            return@launch
                                        }
                                        history += "step $step (live_stream): $outcome"
                                        continue
                                    }
                                }
                            } else if (toolCall != null) {
                                pendingTools = pendingTools?.copy(detail = "not_executed: invalid tool name or arguments")
                                history += "step $step: invalid tool call, no action executed"
                                continue
                            } else if (liveTurn.text.isNotBlank()) {
                                val cleanReply = liveTurn.text.trim()
                                rememberTurn(goal, cleanReply)
                                _state.update { it.copy(busy = false, statusText = cleanReply) }
                                speakSynced(cleanReply)
                                return@launch
                            }
                        }
                    }

                    val rawReply: String? = try {
                        v.decide(SolUniversalSkydiveEngine.SYSTEM_PROMPT, userPrompt, jpegBase64,
                            onDelta = onStreamDelta, textOnlyUser = { prompt(false) })
                    } catch (e: CancellationException) {
                        throw e
                    } catch (err: Exception) {
                        Log.w("SolUniversalSkydive", "Model decide failed on step=$step (img=${jpegBase64 != null}): ${err.javaClass.simpleName}")
                        val retry = SkydiveVoiceRecoveryPolicy.visionRetry(
                            err, jpegBase64 != null, earlyActionResult != null, v.current(),
                        )
                        if (retry != VisionRetry.SAME_REQUEST) null else {
                            phase(SkydiveVoicePhase.RECONNECTING, "连接中断，正在重试…")
                            delay(180L)
                            ensureActive()
                            if (closed || generation != startGen || !v.current()) null else try {
                                // The pinned session alone handles image rejection. Never replay streamed actions.
                                v.decide(SolUniversalSkydiveEngine.SYSTEM_PROMPT, userPrompt, jpegBase64,
                                    textOnlyUser = { prompt(false) })
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) { null }
                        }
                    }
                    if (!v.current() || generation != startGen) return@launch
                    if (rawReply == null) {
                        streamedTurn?.finish()
                        if (earlyActionResult != null) {
                            val ok = earlyActionResult?.await() == true
                            lastOutcome = earlyAction?.action?.type + if (ok) " ok" else " " + lastActionDiagnostic
                            history += "$lastOutcome (stream interrupted, re-observe, do not replay)"
                            continue
                        }
                        val msg = "模型响应中断，请再说一次"
                        _state.update { it.copy(statusText = msg) }
                        overlays?.announce(msg)
                        speakSynced(msg)
                        rememberTurn(goal, msg)
                        return@launch
                    }

                    if (closed || generation != startGen) return@launch
                    val decision = SolUniversalSkydiveEngine.parseDecision(rawReply)
                    if (decision == null) {
                        streamedTurn?.finish()
                        val dispatched = earlyActionResult?.await()
                        history += "step $step: parse_error, early action=" + earlyAction?.action?.type + " result=" + dispatched
                        continue
                    }

                    // Render Skydive label pill & Screen Ink annotations immediately!
                    if (decision.action.type != "codex_handoff" && decision.label.isNotBlank() && !streamedLabelShown) {
                        overlays?.announce(decision.label)
                        if (virtualScreenMode) {
                            boundVd?.let { vd -> ai.sol.next.bg.SkydiveVirtualHud.emitStatus(vd.displayId, decision.label) }
                        }
                        _state.update { it.copy(statusText = decision.label) }
                    }
                    decision.ink?.let {
                        val ink = SolUniversalSkydiveEngine.groundInk(it, snap)
                        if (ink != streamedInk) renderInk(ink)
                    }
                    // IDs belong to the numbered observation sent to the model, never a later tree.
                    val batch = decision.steps.ifEmpty { listOf(decision.action) }.map {
                        SolUniversalSkydiveEngine.groundAction(it, snap)
                    }
                    val ran = earlyActionResult?.await()
                    if (ran != null && earlyAction?.action != batch.first()) {
                        history += "early action " + earlyAction?.action?.type + " result=" + ran + ", plan changed; re-observe"
                        continue
                    }
                    var stepSpoken = false
                    var lastSucceededAct: SolUniversalSkydiveEngine.ActionInstruction? = null
                    for ((bIdx, act) in batch.withIndex()) {
                        ensureActive()
                        if (closed || generation != startGen) return@launch
                        if (!v.current()) return@launch
                        if (bIdx == 0 && ran != null) {
                            lastOutcome = act.type + if (ran) " ok" else " " + lastActionDiagnostic.ifBlank { "failed" }
                            history += "step $step: $lastOutcome (streamed)"
                            if (!ran) {
                                val failMsg = SkydiveVoiceActionSync.verifiedOutcomeSpeech(
                                    act, decision.say, ok = false,
                                    diagnostic = lastActionDiagnostic, userMessage = lastActionUserMessage,
                                )
                                if (failMsg != null) {
                                    _state.update { it.copy(statusText = failMsg) }
                                    overlays?.announce(failMsg)
                                    speakSynced(failMsg)
                                    stepSpoken = true
                                }
                                if (lastActionDiagnostic.startsWith("protected") ||
                                    lastActionDiagnostic == "already_on_main_display" ||
                                    lastActionDiagnostic == "app_not_installed"
                                ) {
                                    rememberTurn(goal, failMsg ?: lastActionDiagnostic)
                                    return@launch
                                }
                                break
                            }
                            lastSucceededAct = act
                            continue
                        }
                        when (act.type) {
                            "done" -> {
                                val summary = decision.say.ifBlank { decision.label.ifBlank { "已完成" } }
                                rememberTurn(goal, summary)
                                _state.update { it.copy(busy = false, statusText = summary) }
                                val activeStream = streamedTurn
                                if (streamingSpeechUnlocked && activeStream != null && decision.say.isNotBlank()) {
                                    clauses.finish(decision.say, activeStream::offer)
                                    activeStream.finish()
                                } else {
                                    speakSynced(summary)
                                }
                                if (endAfterDone) {
                                    while (playingTts && !closed && generation == startGen) delay(50L)
                                    end(summary, timedOut = true)
                                }
                                return@launch
                            }
                            "need_user" -> {
                                val prompt = decision.say.ifBlank { "此步骤需要你手动确认" }
                                rememberTurn(goal, "需用户确认: $prompt")
                                overlays?.announce(prompt)
                                _state.update { it.copy(busy = false, statusText = prompt) }
                                val activeStream = streamedTurn
                                if (streamingSpeechUnlocked && activeStream != null && decision.say.isNotBlank()) {
                                    clauses.finish(decision.say, activeStream::offer)
                                    activeStream.finish()
                                } else {
                                    speakSynced(prompt)
                                }
                                return@launch
                            }
                            "codex_handoff" -> {
                                streamedTurn?.finish()
                                enqueueHandoff(goal, act.text, snap)
                                return@launch
                            }
                            "zoom" -> {
                                pendingZoom = observeZoom(act, source, goal, prevSigs)
                                history += "step $step: zoom -> " + if (pendingZoom != null) "ok" else "unavailable"
                                break
                            }
                            else -> {
                                val fresh = if (bIdx == 0 || act.elementId != null || act.targetLabel.isNotBlank()) source
                                    else observeScreen(prevSigs, treeOnly = !SkydiveActionGuard.requiresOcr(act, snap))
                                if (fresh !== source && act.type != "wait" && (fresh.screen.packageName != source.screen.packageName ||
                                        fresh.window != source.window || act.hasCoords &&
                                        !SkydiveActionGuard.targetStillMatches(act, source.screen, fresh.screen))) {
                                    history += "step $step: stale_screen, replan remaining actions"
                                    break
                                }
                                val ok = executeGuarded(act, fresh, goal, startGen)
                                progress.record(act.type, ok)
                                lastOutcome = act.type + if (ok) " ok" else " " + lastActionDiagnostic.ifBlank { "failed" }
                                if (ok) {
                                    lastFailedActionKey = ""
                                    sameFailureCount = 0
                                    liveFrameRing.recordNote(
                                        frameEpoch = boundVd?.frameEpoch ?: source.frame,
                                        uptimeMs = SystemClock.uptimeMillis(),
                                        packageName = snap.packageName,
                                        note = "${act.type} ok",
                                    )
                                    history += "step $step: " + act.type + "(" + act.text.ifBlank { "${act.x},${act.y}" } + ") -> ok"
                                } else {
                                    val failKey = "${act.type}:${act.elementId ?: act.targetLabel.ifBlank { "${act.x},${act.y}" }}"
                                    sameFailureCount = if (failKey == lastFailedActionKey) sameFailureCount + 1 else 1
                                    lastFailedActionKey = failKey
                                    history += "step $step: " + SkydiveLiveFrameAnalyzer.formatAntiLoopHint(
                                        action = act,
                                        diagnostic = lastActionDiagnostic.ifBlank { "failed" },
                                        diffCells = liveFrameRing.lastObservedDiffCells(),
                                        repeatCount = sameFailureCount,
                                    )
                                    val failMsg = SkydiveVoiceActionSync.verifiedOutcomeSpeech(
                                        act, decision.say, ok = false,
                                        diagnostic = lastActionDiagnostic, userMessage = lastActionUserMessage,
                                    )
                                    if (failMsg != null) {
                                        _state.update { it.copy(statusText = failMsg) }
                                        overlays?.announce(failMsg)
                                        speakSynced(failMsg)
                                        stepSpoken = true
                                    }
                                    if (lastActionDiagnostic.startsWith("protected") ||
                                        lastActionDiagnostic == "already_on_main_display" ||
                                        lastActionDiagnostic == "app_not_installed"
                                    ) {
                                        rememberTurn(goal, failMsg ?: lastActionDiagnostic)
                                        return@launch
                                    }
                                    break
                                }
                                lastSucceededAct = act
                            }
                        }
                    }
                    if (!stepSpoken && lastSucceededAct != null) {
                        SkydiveVoiceActionSync.verifiedOutcomeSpeech(
                            action = lastSucceededAct!!,
                            decisionSay = decision.say,
                            ok = true,
                            diagnostic = "",
                            userMessage = "",
                        )?.let { speakSynced(it) }
                    }
                    streamedTurn?.finish()
                }
                // All other exits return from launch. Only natural exhaustion gets this message.
                ensureActive()
                if (closed || generation != startGen || !v.current()) return@launch
                val pause = progress.limitMessage(MAX_STEPS_PER_GOAL)
                rememberTurn(goal, pause)
                overlays?.announce(pause)
                _state.update { it.copy(busy = false, statusText = pause) }
                speakSynced(pause)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("SolUniversalSkydive", "Goal interrupted: " + e.javaClass.simpleName)
                _state.update { it.copy(statusText = "这次操作没完成，请再试一次") }
            } finally {
                pendingTools?.let { feedback ->
                    feedback.channel.finishTools(feedback.calls, feedback.ok, feedback.detail, feedback.epoch)
                    reconnectIfRetired(feedback.channel)
                }
                if (generation == startGen) {
                    activeGoalJob = null
                    _state.update { it.copy(busy = false) }
                    touchSessionActivity()
                    resumePhase()
                }
            }
        }
    }

    private fun renderInk(ink: SolUniversalSkydiveEngine.InkInstruction) {
        if (slotHumanTakenOver || (ink.kind != "clear" && !ink.hasCoords)) return
        if (virtualScreenMode) {
            boundVd?.let { vd ->
                val tint = ai.sol.next.os.SolScreenInkOverlay.parseInkColor(ink.color).toLong() and 0xFFFFFFFFL
                when (ink.kind) {
                    "clear" -> ai.sol.next.bg.SkydiveVirtualHud.clear(vd.displayId)
                    "arrow" -> ai.sol.next.bg.SkydiveVirtualHud.emitSwipe(
                        displayId = vd.displayId,
                        nx1 = ink.x.toFloat(),
                        ny1 = ink.y.toFloat(),
                        nx2 = ink.x2.toFloat(),
                        ny2 = ink.y2.toFloat(),
                        gestureMs = 1_200L,
                        label = ink.text,
                    )
                    else -> ai.sol.next.bg.SkydiveVirtualHud.emitHighlight(
                        displayId = vd.displayId,
                        nx1 = (ink.x - ink.radius).coerceIn(0, 999).toFloat(),
                        ny1 = (ink.y - ink.radius).coerceIn(0, 999).toFloat(),
                        nx2 = (ink.x + ink.radius).coerceIn(0, 999).toFloat(),
                        ny2 = (ink.y + ink.radius).coerceIn(0, 999).toFloat(),
                        label = ink.text,
                        style = if (ink.kind == "caption") "box" else "circle",
                        colorArgb = tint,
                    )
                }
                vd.boostPreview(1_200L)
            }
        } else {
            val payloads = SolUniversalSkydiveEngine.toOverlayInkPayloads(ink, captureW, captureH)
            for (p in payloads) {
                overlays?.draw(p, captureW, captureH)
            }
        }
    }

    private suspend fun executeGuarded(
        action: SolUniversalSkydiveEngine.ActionInstruction,
        source: Observation,
        goal: String,
        expectedGeneration: Long,
    ): Boolean {
        fun current() = !closed && expectedGeneration == generation && !slotHumanTakenOver && vision?.current() == true &&
            dockTicket?.let { DockSkydiveVoice.bound(this@SolUniversalSkydiveService, it) } != false
        fun reject(message: String): Boolean {
            lastActionDiagnostic = message
            return false
        }
        // Wait before (never after) revalidating the page and target.
        val captureId = captureGeneration
        if (speakerChecks.waiting(captureId) &&
            !speakerChecks.awaitQuiet(captureId) { captureGeneration == captureId && current() }
        ) return reject("voice_input_pending")
        if (!current()) return false
        val verifyOcr = SkydiveActionGuard.requiresOcr(action, source.screen)
        suspend fun checkTarget() = captureSpatialSnapshot(emptySet(), treeOnly = !verifyOcr,
            includeJpeg = false, verifyOcr = verifyOcr).first
        val vd = boundVd
        val live = if (vd != null) {
            if (!vd.aliveCached || vd.isSecureProtected || vd.displayId != source.displayId) return reject("protected_display")
            val pkg = withContext(Dispatchers.IO) { vd.topPackage().trim() }
            if (!SkydiveActionPolicy.sameScreen(source.screen.packageName, source.window, pkg, quickVirtualWindowSig(vd.displayId))) {
                return reject("stale_screen (window or package changed)")
            }
            if (action.hasCoords || action.type == "type_text" || action.type == "press_key") checkTarget()
            else source.screen
        } else {
            if (virtualScreenMode) return reject("stale_screen (display lost)")
            if (action.type in listOf("back", "home", "recents", "open_app", "spotlight", "wait")) source.screen else {
                val window = resolveSafeWindow() ?: return reject("protected_window")
                if (source.window != window.first.toString()) return reject("stale_screen (window changed)")
                checkTarget()
            }
        }
        if (verifyOcr && !sameSurface(source)) return reject("stale_screen (OCR window changed)")
        var effectiveAction = action
        if (!SkydiveActionGuard.targetStillMatches(action, source.screen, live)) {
            // System-1 Target-Drift Rescue: if a banner/header shifted the exact same non-sensitive element,
            // re-lock its fresh coordinates in <2ms instead of failing stale_screen and burning a cloud turn!
            val rescued = SkydiveLiveFrameAnalyzer.rescueDriftedTarget(action, source.screen, live)
                ?.takeIf { SkydiveActionGuard.allows(it, live, goal, false, app.settings.currentSensitivePolicy()) }
                ?: return reject("stale_screen (target changed)")
            effectiveAction = rescued
        }
        if (!SkydiveActionGuard.allows(effectiveAction, live, goal, false, app.settings.currentSensitivePolicy())) return reject("protected_target")
        if (!current()) return false
        if (!playingTts) phase(SkydiveVoicePhase.ACTING)
        val settled = effectiveAction.type in listOf("click", "double_click", "long_press", "scroll", "drag", "open_app", "type_text", "wait")
        val baseline = if (settled) null else vd?.captureLumaBaseline()
        if (vd == null && effectiveAction.type == "type_text" && effectiveAction.hasCoords) {
            val editor = SkydiveActionGuard.editorForInput(effectiveAction, live) ?: return reject("stale_screen (ambiguous editor)")
            if (!editor.focused) {
                if (!executeAction(effectiveAction.copy(type = "click"))) return reject("no_ui_change (focus rejected)")
                val deadline = SystemClock.uptimeMillis() + 280L
                while (true) {
                    if (!current() || resolveSafeWindow()?.first?.toString() != source.window) return reject("stale_screen (focus changed)")
                    val page = captureSpatialSnapshot(emptySet(), treeOnly = true).first
                    if (!SkydiveActionGuard.allows(effectiveAction, page, goal, false, app.settings.currentSensitivePolicy())) {
                        return reject("protected_target")
                    }
                    if (SkydiveActionGuard.editorForInput(effectiveAction, page)?.focused == true) break
                    if (SystemClock.uptimeMillis() >= deadline) return reject("stale_screen (editor not focused)")
                    delay(35L)
                }
            }
        }
        if (!current()) return false
        val ok = executeAction(effectiveAction)
        if (!ok || !current()) return false
        when {
            effectiveAction.type == "wait" -> delay(effectiveAction.waitMs)
            vd != null && baseline != null -> vd.skydiveSettle(baseline.first, baseline.second,
                minWaitMs = 35L, quietWindowMs = 55L, maxWaitMs = 260L)
            vd == null -> {
                delay(60L)
                val deadline = SystemClock.uptimeMillis() + if (effectiveAction.type == "open_app") 680L else 80L
                while (SystemClock.uptimeMillis() < deadline && current() &&
                    captureSpatialSnapshot(emptySet(), treeOnly = true).first.layoutHash == source.screen.layoutHash
                ) delay(25L)
            }
        }
        return true
    }

    /** Bound the binary upload before Base64. Resize once before the expensive encoder on high-DPI displays. */
    private fun encodeBudgetedJpegBase64(bmp: Bitmap): String? {
        val out = ByteArrayOutputStream(64 * 1024)
        var scaled: Bitmap? = null
        try {
            for (edge in intArrayOf(1280, 960, 720)) {
                val scale = minOf(1f, edge.toFloat() / maxOf(bmp.width, bmp.height))
                if (scale == 1f && edge < 1280) continue
                val working = if (scale == 1f) bmp else {
                    scaled?.takeIf { it !== bmp }?.recycle()
                    Bitmap.createScaledBitmap(bmp, (bmp.width * scale).roundToInt().coerceAtLeast(1),
                        (bmp.height * scale).roundToInt().coerceAtLeast(1), true).also { scaled = it }
                }
                for (quality in intArrayOf(78, 64)) {
                    out.reset()
                    if (!working.compress(Bitmap.CompressFormat.JPEG, quality, out)) return null
                    if (out.size() <= 260_000) return Base64.getEncoder().encodeToString(out.toByteArray())
                }
            }
            return null
        } finally {
            scaled?.takeIf { it !== bmp && !it.isRecycled }?.recycle()
        }
    }

    private fun quickVirtualWindowSig(displayId: Int): String = app.skydiveCore.quickWindowSig(displayId)

    private suspend fun executeAction(act: SolUniversalSkydiveEngine.ActionInstruction): Boolean {
        lastActionUserMessage = ""
        if (speakerChecks.waiting(captureGeneration)) {
            lastActionDiagnostic = "voice_input_pending"
            return false
        }
        lastActionDiagnostic = ""
        touchSessionActivity()
        if (virtualScreenMode) {
            return executeActionOnVirtualDisplay(act)
        }
        val access = ax ?: return false
        val g = gesture ?: return false
        fun normToPicX(nx: Int) = (nx * (captureW - 1) / 1000.0).roundToInt().coerceIn(0, captureW - 1)
        fun normToPicY(ny: Int) = (ny * (captureH - 1) / 1000.0).roundToInt().coerceIn(0, captureH - 1)

        return when (act.type) {
            "back" -> access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            "home" -> access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            "recents" -> access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
            "spotlight" -> openAppDrawer()
            "wait" -> true
            "open_app" -> launchAppByName(act.text)
            "open_url" -> {
                val url = SkydiveInput.safeUrl(act.text) ?: return false
                if (resolveSafeWindow() == null) return false
                val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
                    .addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching {
                    access.startActivity(intent, android.app.ActivityOptions.makeBasic().setLaunchDisplayId(0).toBundle())
                    true
                }.getOrDefault(false)
            }
            "pinch" -> {
                if (resolveSafeWindow() == null) return false
                val done = CompletableDeferred<Boolean>()
                val params = JSONObject().put("x", normToPicX(act.x)).put("y", normToPicY(act.y))
                    .put("scale", act.scale.toDouble())
                ownGestureInFlight = true
                try {
                    g.apply("pinch", params, captureW, captureH) { done.complete(it) }
                    withTimeoutOrNull(2_000L) { done.await() } == true
                } finally {
                    ownGestureInFlight = false
                }
            }
            "click", "double_click", "long_press" -> {
                if (resolveSafeWindow() == null) return false
                val done = CompletableDeferred<Boolean>()
                val params = JSONObject()
                    .put("x", normToPicX(act.x))
                    .put("y", normToPicY(act.y))
                    .put("mouse_button", if (act.type == "long_press") "right" else "left")
                    .put("clicks", if (act.type == "double_click") 2 else 1)
                ownGestureInFlight = true
                try {
                    g.apply("click", params, captureW, captureH) { done.complete(it) }
                    withTimeoutOrNull(2_000L) { done.await() } == true
                } finally {
                    ownGestureInFlight = false
                }
            }
            "drag" -> {
                if (resolveSafeWindow() == null) return false
                val done = CompletableDeferred<Boolean>()
                val params = JSONObject()
                    .put("from_x", normToPicX(act.x))
                    .put("from_y", normToPicY(act.y))
                    .put("to_x", normToPicX(act.toX))
                    .put("to_y", normToPicY(act.toY))
                ownGestureInFlight = true
                try {
                    g.apply("drag", params, captureW, captureH) { done.complete(it) }
                    withTimeoutOrNull(2_000L) { done.await() } == true
                } finally {
                    ownGestureInFlight = false
                }
            }
            "scroll" -> {
                if (resolveSafeWindow() == null) return false
                val (fx, fy, tx, ty) = SolUniversalSkydiveEngine.scrollPath(act)
                val done = CompletableDeferred<Boolean>()
                val params = JSONObject()
                    .put("from_x", normToPicX(fx))
                    .put("from_y", normToPicY(fy))
                    .put("to_x", normToPicX(tx))
                    .put("to_y", normToPicY(ty))
                ownGestureInFlight = true
                try {
                    g.apply("drag", params, captureW, captureH) { done.complete(it) }
                    withTimeoutOrNull(2_000L) { done.await() } == true
                } finally {
                    ownGestureInFlight = false
                }
            }
            "type_text" -> {
                val safe = resolveSafeWindow() ?: return false
                overlays?.dismissGreeting()
                val job = currentCoroutineContext()[Job]
                // Keep the actual node pinned across all attempts. A different editor in the same window
                // must not receive the request, even when its original text happens to be identical.
                val editor = access.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
                try {
                    fun stillSafe() = job?.isActive == true && !closed && vision?.current() == true && editor.refresh() &&
                        editor.windowId == safe.first && editor.packageName?.toString() == safe.second &&
                        SolShellUiTree.focusedEditorKey(0, editor) != null && resolveSafeWindow()?.let {
                            it.first == safe.first && it.second == safe.second
                        } == true
                    val outcome = SkydiveActionPolicy.verifyText(act.text, act.clear, read = {
                        if (!stillSafe()) null else if (editor.isShowingHintText) "" else editor.text?.toString().orEmpty()
                    }, signals = ai.sol.next.bg.SkydiveReadback.mainWindow(safe.second)) { method, original, expected ->
                        if (!stillSafe() || SolShellUiTree.focusedEditorKey(0, editor, original) == null) false else when (method) {
                            SkydiveActionPolicy.Write.SET_TEXT -> editor.performAction(
                                AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
                                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, expected)
                                },
                            )
                            SkydiveActionPolicy.Write.PASTE -> access.performClipboardPasteOnDisplay(0, expected, clearFirst = true)
                            SkydiveActionPolicy.Write.IME -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                safe.third?.windowId == safe.first && SolShellUiTree.selectVerifiedDraft(0, editor, original) &&
                                stillSafe() && safe.third == access.currentImeBinding() && SolA11yImeInjector.commitTextDirect(
                                    access, safe.third, expected, clearFirst = false, expectedPackage = safe.second,
                                )
                            SkydiveActionPolicy.Write.INJECT -> false
                        }
                    }
                    if (!outcome.changed) lastActionDiagnostic = "no_ui_change (${outcome.mode})"
                    outcome.changed && (!act.submit || (stillSafe() && access.performImeAction("enter")))
                } finally {
                    runCatching { editor.recycle() }
                }
            }
            "press_key" -> {
                val safe = resolveSafeWindow() ?: return false
                overlays?.dismissGreeting()
                SkydiveInput.pressDefault(access, act.key, safe.first, safe.second, safe.third, ::openAppDrawer)
            }
            else -> false
        }
    }

    private suspend fun executeActionOnVirtualDisplay(act: SolUniversalSkydiveEngine.ActionInstruction): Boolean =
        withContext(Dispatchers.IO) {
            val vd = boundVd ?: return@withContext false
            val slotId = boundSlotId ?: return@withContext false
            val job = currentCoroutineContext()[Job]
            fun canAct() = job?.isActive == true && !closed && !slotHumanTakenOver && boundVd === vd &&
                dockTicket?.let { DockSkydiveVoice.bound(this@SolUniversalSkydiveService, it) } != false &&
                app.vscreenPool.ownsSkydiveDisplay(slotId, vd) && vision?.current() == true
            fun verified(out: ai.sol.next.bg.SkydiveActionOutcome): Boolean {
                if (!out.changed) lastActionDiagnostic = when {
                    out.mode.startsWith("protected_") || out.mode.startsWith("stale_") -> out.mode
                    else -> "no_ui_change (${out.mode})"
                }
                return out.changed
            }
            if (!canAct()) return@withContext false
            vd.boostPreview(if (act.type == "open_app") 5_000L else 1_500L)
            val ok = when (act.type) {
                "wait" -> true
                "back" -> vd.injectKey(android.view.KeyEvent.KEYCODE_BACK)
                "home", "spotlight" -> {
                    vd.startComponent(SolSkydiveHomeActivity.COMPONENT_NAME) ||
                        vd.injectKey(android.view.KeyEvent.KEYCODE_HOME)
                }
                "recents" -> vd.injectKey(android.view.KeyEvent.KEYCODE_APP_SWITCH)
                "open_app" -> {
                    val pkg = ai.sol.next.bg.SkydiveVirtualCore.lookupFastAppAlias(act.text)
                        ?.takeIf { packageManager.getLaunchIntentForPackage(it) != null }
                        ?: resolveLaunchablePackage(act.text)
                    if (pkg == null) {
                        lastActionDiagnostic = "app_not_installed"
                        lastActionUserMessage = "手机里没有找到「${act.text}」"
                        return@withContext false
                    }
                    val d0Fg = SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay()
                    if (d0Fg.equals(pkg, ignoreCase = true)) {
                        val message = "「${act.text}」正在主屏前台使用，请先切回 Codex Go，再让我在虚拟屏打开。"
                        lastActionDiagnostic = "already_on_main_display"
                        lastActionUserMessage = message
                        _state.update { it.copy(statusText = message) }
                        overlays?.announce(message)
                        return@withContext false
                    }
                    SolSkydiveRecentApps.record(this@SolUniversalSkydiveService, pkg)
                    if (!canAct()) return@withContext false
                    app.vscreenPool.ensureSlotVisibleForSkydive(slotId)
                    app.vscreenPool.updateSkydiveSlotProgress(slotId, "正在打开 ${act.text}", pkg, "running")
                    vd.setPreviewVisible(true)
                    vd.boostPreview(5_000L)
                    val alreadyTop = vd.topPackage().equals(pkg, ignoreCase = true)
                    val started = alreadyTop || vd.startApp(pkg)
                    var foreground = false
                    if (started) {
                        // Heavy e-commerce apps (e.g., Taobao) take 4–6.5s on cold start; warm apps still finish <300ms.
                        val deadline = SystemClock.uptimeMillis() + 6_500L
                        while (SystemClock.uptimeMillis() < deadline && canAct()) {
                            val fg = vd.topPackage().ifBlank { SolOsAccessibilityService.foregroundPackageForDisplay(vd.displayId) }
                            if (fg.equals(pkg, ignoreCase = true) &&
                                vd.displayState.value == ai.sol.next.bg.SolVirtualDisplay.DisplayContentState.ACTIVE
                            ) {
                                foreground = true
                                break
                            }
                            vd.requestImmediateFrameAndAwait(90L)
                        }
                        // Cold-start splash guard: let bare splash logo transition to interactive UI (up to 400ms).
                        if (foreground && !alreadyTop && canAct() && app.skydiveCore.readScreenTree(vd).items.size <= 1) {
                            val splashDeadline = SystemClock.uptimeMillis() + 400L
                            while (SystemClock.uptimeMillis() < splashDeadline && canAct()) {
                                delay(80L)
                                if (app.skydiveCore.readScreenTree(vd).items.size >= 2) break
                            }
                        }
                    }
                    if (foreground && canAct()) {
                        vd.requestImmediateFrameAndAwait(160L)
                        app.vscreenPool.updateSkydiveSlotProgress(slotId, "已打开 ${act.text}", pkg, "idle")
                        app.vscreenPool.ensureSlotVisibleForSkydive(slotId)
                    } else {
                        app.vscreenPool.updateSkydiveSlotProgress(slotId, "打开 ${act.text} 未就绪", null, "idle")
                        lastActionDiagnostic = "no_ui_change (launch_unconfirmed)"
                        lastActionUserMessage = "「${act.text}」加载较慢，虚拟屏还在渲染中，请稍候或再试一次。"
                    }
                    foreground && canAct()
                }
                "click", "double_click", "long_press" -> {
                    val (nx, ny) = if (act.elementId != null || act.targetLabel.isNotBlank()) {
                        act.x to act.y
                    } else ai.sol.next.bg.SolTapSnap.snapNormalizedOnDisplay(
                        displayId = vd.displayId,
                        nx = act.x.coerceIn(0, 999),
                        ny = act.y.coerceIn(0, 999),
                        inputWidth = vd.inputWidth,
                        inputHeight = vd.inputHeight,
                    )
                    val isLong = act.type == "long_press"
                    val isDouble = act.type == "double_click"
                    verified(app.skydiveCore.performVerifiedTap(
                        vd, nx, ny, longPress = isLong, clicks = if (isDouble) 2 else 1,
                        label = if (isDouble) "双击" else if (isLong) "长按" else "点击", canAct = ::canAct,
                    ))
                }
                "drag" -> {
                    val x1 = act.x.coerceIn(0, 999)
                    val y1 = act.y.coerceIn(0, 999)
                    val x2 = act.toX.coerceIn(0, 999)
                    val y2 = act.toY.coerceIn(0, 999)
                    val dur = ai.sol.next.bg.SolAntiFlingSwipe.computeDurationMs(x1, y1, x2, y2, 280L)
                    ai.sol.next.bg.SkydiveVirtualHud.emitSwipe(vd.displayId, x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), dur, "滑动")
                    verified(app.skydiveCore.performVerifiedSwipe(vd, x1, y1, x2, y2, 280L, canAct = ::canAct))
                }
                "open_url" -> {
                    val url = SkydiveInput.safeUrl(act.text) ?: return@withContext false
                    ai.sol.next.bg.SkydiveVirtualHud.emitStatus(vd.displayId, "打开链接…")
                    canAct() && vd.startUri(Intent.ACTION_VIEW, url)
                }
                "pinch" -> {
                    val cx = act.x.coerceIn(0, 999)
                    val cy = act.y.coerceIn(0, 999)
                    val scale = act.scale.coerceIn(0.25f, 4.0f)
                    ai.sol.next.bg.SkydiveVirtualHud.emitPinch(vd.displayId, cx.toFloat(), cy.toFloat(), scale, 320L)
                    canAct() && vd.injectPinchNorm(cx, cy, scale, 320L)
                }
                "scroll" -> {
                    val (fx, fy, tx, ty) = SolUniversalSkydiveEngine.scrollPath(act)
                    val standard = !act.hasCoords
                    val span = maxOf(kotlin.math.abs(tx - fx), kotlin.math.abs(ty - fy))
                    val dur = if (standard) ai.sol.next.bg.SolAntiFlingSwipe.scrollDurationMs(span)
                        else ai.sol.next.bg.SolAntiFlingSwipe.computeDurationMs(fx, fy, tx, ty, 280L)
                    val total = if (standard) dur + ai.sol.next.bg.SolAntiFlingSwipe.SCROLL_TAIL_MS else dur
                    ai.sol.next.bg.SkydiveVirtualHud.emitSwipe(vd.displayId, fx.toFloat(), fy.toFloat(), tx.toFloat(), ty.toFloat(), total, "滚动")
                    verified(app.skydiveCore.performVerifiedSwipe(vd, fx, fy, tx, ty, dur,
                        standardScroll = standard, canAct = ::canAct))
                }
                "type_text" -> {
                    val pkg = vd.topPackage().trim()
                    val win = quickVirtualWindowSig(vd.displayId)
                    fun sameEditorScreen() = canAct() && SkydiveActionPolicy.sameScreen(
                        pkg, win, vd.topPackage().trim(), quickVirtualWindowSig(vd.displayId),
                    )
                    if (act.hasCoords) {
                        fun editorAtPoint() = app.skydiveCore.readScreenTree(vd, recordState = false).items
                            .singleOrNull { it.editable && !it.isPassword && act.x in it.nl..it.nr && act.y in it.nt..it.nb }
                        val target = editorAtPoint()
                        if (target == null) {
                            lastActionDiagnostic = "stale_screen (ambiguous editor)"
                            return@withContext false
                        }
                        if (!target.focused) {
                            val focus = app.skydiveCore.performVerifiedTap(vd, act.x, act.y,
                                label = "聚焦输入框", boundTarget = target, focusOnly = true, canAct = ::sameEditorScreen)
                            val focused = app.skydiveCore.readScreenTree(vd, recordState = false).items.singleOrNull {
                                it.focused && SkydiveActionPolicy.matchesTargetEditor(it, target, act.x, act.y)
                            }
                            if (focus.mode.startsWith("protected_") || !sameEditorScreen() || focused == null) {
                                lastActionDiagnostic = if (focus.mode.startsWith("protected_")) focus.mode else "stale_screen (editor not focused)"
                                return@withContext false
                            }
                        }
                    }
                    if (!sameEditorScreen()) return@withContext false
                    ai.sol.next.bg.SkydiveVirtualHud.emitType(vd.displayId,
                        if (act.hasCoords) act.x.toFloat() else -1f, if (act.hasCoords) act.y.toFloat() else -1f, act.text)
                    val typed = verified(app.skydiveCore.performVerifiedText(vd, act.text, act.clear, ::sameEditorScreen))
                    if (!typed || !act.submit) typed else {
                        if (!sameEditorScreen()) return@withContext false
                        val (hash, grid) = vd.captureLumaBaseline()
                        val accepted = vd.injectKey(android.view.KeyEvent.KEYCODE_ENTER)
                        val settle = vd.skydiveSettle(hash, grid, beforeWindowSig = win, minWaitMs = 45L,
                            quietWindowMs = 60L, maxWaitMs = 300L, windowSigProvider = { quickVirtualWindowSig(vd.displayId) })
                        if (settle.changed || settle.windowChanged) true else {
                            // Never replay a send, purchase or destructive confirmation on an ambiguous outcome.
                            val search = if (!sameEditorScreen()) null else app.skydiveCore.readScreenTree(vd).items
                                .singleOrNull { it.clickable && !it.isPassword &&
                                    (it.label == "搜索" || it.label.equals("search", true)) }
                            if (search == null) {
                                lastActionDiagnostic = "text_verified (submit_unconfirmed, accepted=$accepted)"
                                false
                            } else verified(app.skydiveCore.performVerifiedTap(vd, search.nx, search.ny,
                                label = search.label, canAct = ::sameEditorScreen))
                        }
                    }
                }
                "press_key" -> SkydiveInput.pressVirtual(vd, act.key, ::canAct)
                else -> false
            }
            runCatching {
                app.bgHelper.runShellCommand("${ai.sol.next.bg.SolBgShellService.INTERNAL_FOCUS_DISPLAY0_IF_SAFE_CMD_PREFIX}${vd.displayId}")
            }
            ok
        }

    private fun resolveLaunchablePackage(query: String): String? {
        SolSkydiveHomeActivity.resolveCachedPackage(query)?.takeIf { it != packageName }?.let { return it }
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return null
        val pm = packageManager
        val apps = runCatching { pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0) }.getOrDefault(emptyList())
        val names = apps.mapNotNull { ri ->
            val pkg = ri.activityInfo.packageName.takeIf { it != packageName } ?: return@mapNotNull null
            val label = runCatching { ri.loadLabel(pm).toString().lowercase(Locale.ROOT) }.getOrDefault("")
            pkg to label
        }
        val exact = names.filter { (pkg, label) -> label == q || pkg.equals(q, true) }
        return (if (exact.isNotEmpty() || q.length < 2) exact else names.filter { (_, label) -> label.contains(q) })
            .map { it.first }.distinct().singleOrNull()
    }

    private fun openAppDrawer(): Boolean {
        val access = ax ?: return false
        val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
        val launcherPkg = home?.activityInfo?.packageName
        if (launcherPkg != null) {
            val ok = runCatching {
                access.startActivity(Intent(Intent.ACTION_ALL_APPS).setPackage(launcherPkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        return access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
    }

    private fun launchAppByName(query: String): Boolean {
        val access = ax ?: return false
        val pkg = resolveLaunchablePackage(query) ?: return false
        val launch = packageManager.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return false
        return runCatching {
            access.startActivity(launch)
            true
        }.getOrDefault(false)
    }

    // ── Continuous Voice Listening (4-Tier Cascade: Cloud ASR -> Offline SenseVoice -> Verified System ASR -> Auto-Provision SenseVoice) ──

    private fun startContinuousVoice() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            _state.update { it.copy(statusText = "未授麦克风权限，无法进入实时语音") }
            return
        }
        phase(SkydiveVoicePhase.LISTENING)
        if (voiceAudioRouter == null) {
            voiceAudioRouter = SolVoiceAudioRouter(this) { transient ->
                if (!transient && !closed) {
                    _state.update { it.copy(statusText = "音频焦点被其他通话占用，麦克风正在保持连接") }
                }
            }.also { router ->
                router.onRouteChanged = { route, headset ->
                    if (!closed && routeName != route) {
                        val changed = routeName.isNotBlank()
                        routeName = route
                        headsetActive = headset
                        _state.update { it.copy(headsetActive = headset) }
                        if (headset) { micGateEchoUntilMs = 0; echoUntilMs = 0 }
                        if (changed) {
                            routeGeneration++
                            stopActiveRecorder()
                        }
                    }
                }
                router.acquireFocus(exclusive = false, mayDuck = true)
                router.engageCommunication()
                headsetActive = router.isHeadsetActive()
                _state.update { it.copy(headsetActive = headsetActive) }
            }
        }
        // Prepare only the selected route's transport while the microphone starts.
        // SolMeshClient throttles this probe and sends no provider credential.
        app.appScope.launch(Dispatchers.IO) {
            runCatching { app.mesh.warmConnections() }
            if (app.realtimeVoicePrefs.state.value.useBuiltInFreeCloudVoice && app.managedVoice("transcription") == null) {
                runCatching { SolFreeCloudVoice.warmConnection() }
            }
        }
        stopActiveRecorder()
        voiceJob?.cancel()
        voiceJob = scope.launch {
            // Tier 1: User-configured BYOK Cloud ASR (Voice profile or SolVoiceAsrPrefs; strictly skipped in LOCAL_ONLY mode)
            val rtVoiceCfg = runCatching { app.realtimeVoicePrefs.state.value }.getOrNull()
            val localOnly = rtVoiceCfg?.engineMode == ai.sol.next.voice.SolVoiceEngineMode.LOCAL_ONLY
            val dockRoute = if (localOnly) null else runCatching {
                DockVoiceRoute.from(app.ccSwitch.explicitModuleProfile("voice"))?.takeIf { it.recognizes }
            }.getOrNull()
            val cloudConfig = if (localOnly) null else runCatching {
                app.realtimeVoicePrefs.getCloudAsrConfig()
                    .takeIf { it.configured && it.provider != SolAsrProvider.SYSTEM_NATIVE && it.provider != SolAsrProvider.SOL_FREE_CLOUD }
                    ?: app.liveVoice.asrPrefs.state.value
            }.getOrNull()
                ?.takeIf { it.configured && it.provider != SolAsrProvider.SYSTEM_NATIVE && it.provider != SolAsrProvider.SOL_FREE_CLOUD }
            if (dockRoute != null) {
                val idle = "虚拟屏实时语音监听中（云端语音）· 请直接开口"
                _state.update { it.copy(statusText = idle) }
                runPcmCaptureLoop(
                    idleStatus = idle,
                    transcribe = { pcm ->
                        val wav = encodePcm16ToWav(pcm)
                        val capture = captureGeneration
                        val cloud = withContext(Dispatchers.IO) {
                            dockRoute.transcribeLive(wav) {
                                !closed && !muted && captureGeneration == capture &&
                                    dockRoute.unchanged(app.ccSwitch.explicitModuleProfile("voice"))
                            }.orEmpty().trim()
                        }
                        cloud.ifBlank { transcribeWithInstalledSenseVoice(pcm) }
                    },
                )
                return@launch
            }
            if (cloudConfig != null) {
                // Leave time inside the 40s turn budget for both attempts and the installed offline fallback.
                val cloudAsr = SolCloudAsrEngine(SolCloudAsrClient.sharedVoiceHttp.newBuilder()
                    .callTimeout(15, java.util.concurrent.TimeUnit.SECONDS).build())
                val idle = "虚拟屏实时语音监听中（${cloudConfig.provider.labelZh}）· 请直接开口"
                _state.update { it.copy(statusText = idle) }
                runPcmCaptureLoop(
                    idleStatus = idle,
                    transcribe = { pcm ->
                        val cloudText = withContext(Dispatchers.IO) {
                            val pcmShorts = ai.sol.next.canvas.MobileLiveTalk.pcm16LeToShortArray(pcm)
                            // transcribeAuto owns the single transient retry. Never multiply attempts here.
                            val out = runCatching { cloudAsr.transcribeAuto(pcmShorts, 16_000, cloudConfig) }.getOrNull()
                            (out?.result as? SolAsrResult.Text)?.text?.trim().orEmpty()
                        }
                        cloudText.ifBlank { transcribeWithInstalledSenseVoice(pcm) }
                    },
                )
                return@launch
            }

            val managed = app.managedVoice("transcription")
            if (managed != null) {
                val idle = "实时语音监听中（${managed.model.displayName}）· 请直接开口"
                val grant = app.ccSwitch.state.value.managedMedia
                val account = app.auth.account.value
                _state.update { it.copy(statusText = idle, lastError = null) }
                runPcmCaptureLoop(
                    idleStatus = idle,
                    shouldExit = { app.ccSwitch.state.value.managedMedia != grant || app.auth.account.value != account },
                    transcribe = { pcm ->
                        val capture = captureGeneration
                        check(!closed && !muted && managed.isCurrent(app))
                        val text = managed.transcribeAudio(app, encodePcm16ToWav(pcm))
                        text.takeIf { !closed && !muted && capture == captureGeneration && managed.isCurrent(app) }.orEmpty()
                    },
                )
                return@launch
            }

            // Tier 2: Built-in Zero-Config Free Cloud Voice ASR (instant start, 0 API key, 0 MB download;
            // automatically falls back to installed offline SenseVoice on network drop, and exits cleanly
            // to Tier 3/4/5 System SpeechRecognizer when offline without SenseVoice!)
            val preferFreeCloud = rtVoiceCfg?.useBuiltInFreeCloudVoice != false &&
                !SolFreeCloudVoice.isAsrCoolingDown()
            if (preferFreeCloud) {
                val idle = if (virtualScreenMode) {
                    "虚拟屏实时语音监听中 · 请直接开口"
                } else {
                    "实时语音监听中 · 请直接开口"
                }
                _state.update { it.copy(statusText = idle, lastError = null) }
                val fellBackToOffline = java.util.concurrent.atomic.AtomicBoolean(false)
                runPcmCaptureLoop(
                    idleStatus = idle,
                    shouldExit = { fellBackToOffline.get() },
                    transcribe = { pcm ->
                        val lang = rtVoiceCfg?.asrLanguage?.takeIf { it.isNotBlank() } ?: "auto"
                        val cloudOut = withContext(Dispatchers.IO) {
                            runCatching { SolFreeCloudVoice.transcribePcm16(pcm, language = lang) }.getOrNull()
                        }
                        val cloudText = (cloudOut as? SolAsrResult.Text)?.text?.trim().orEmpty()
                        if (cloudText.isNotEmpty()) {
                            cloudText
                        } else if (cloudOut is SolAsrResult.Failure && cloudOut.kind == SolAsrResult.Kind.EMPTY) {
                            ""
                        } else {
                            val local = transcribeWithInstalledSenseVoice(pcm)
                            if (local.isEmpty() && SolFreeCloudVoice.isAsrCoolingDown() && !SolSenseVoiceModelManager.isReady(app)) {
                                // Cloud ASR is unreachable and no offline SenseVoice installed: release PCM loop
                                // cleanly so Tier 4 (verified System SpeechRecognizer) or Tier 5 can take over!
                                fellBackToOffline.set(true)
                                stopActiveRecorder()
                            }
                            local
                        }
                    },
                )
                if (closed || !fellBackToOffline.get()) return@launch
                Log.w("SolUniversalSkydive", "Free Cloud ASR cooling down without SenseVoice; cascading to local/system ASR")
            }

            // Tier 3: On-Device Offline SenseVoice (100% offline, works on every China-ROM & global phone)
            if (SolSenseVoiceModelManager.isReady(app)) {
                runSenseVoiceLoop()
                return@launch
            }

            // Tier 4: Verified Android System SpeechRecognizer (ONLY if an enabled RecognitionService exists)
            val sr = recognizer
            if (sr != null && sr.hasUsableSystemService()) {
                val keptRunning = runSystemSpeechLoop()
                if (keptRunning || closed) return@launch
            }

            // Tier 5: Zero-Config Self-Healing SenseVoice Auto-Provisioning (offline fallback)
            if (ensureSenseVoiceProvisioned()) {
                runSenseVoiceLoop()
            }
        }
    }

    private fun stopActiveRecorder() {
        // READ_BLOCKING is not reliably canceled by coroutine cancellation alone.
        // Stop it so the old capture loop can reach its finally block and release it.
        runCatching { liveRecorder?.stop() }
    }

    private suspend fun transcribeWithInstalledSenseVoice(pcm: ByteArray): String {
        if (!SolSenseVoiceModelManager.isReady(app)) return ""
        val engine = senseVoice ?: SolSenseVoiceOnDeviceEngine(app).also { senseVoice = it }
        return withContext(bgAsrDispatcher) {
            runCatching {
                engine.transcribe(
                    pcm16 = ai.sol.next.canvas.MobileLiveTalk.pcm16LeToShortArray(pcm),
                    languageId = SolSenseVoiceOnDeviceEngine.LANG_AUTO,
                    withItn = true,
                ).text.trim()
            }.getOrDefault("")
        }
    }

    private suspend fun ensureSenseVoiceProvisioned(): Boolean {
        if (SolSenseVoiceModelManager.isReady(app)) return true
        val readyMsg = "正在自动配置离线语音引擎（首次下载约 239MB，完成后永久离线可用）…"
        _state.update { it.copy(statusText = readyMsg, lastError = null) }
        overlays?.announce("正在自动配置离线语音引擎…")
        val progressJob = scope.launch {
            SolSenseVoiceModelManager.status.collect { st ->
                if (closed) return@collect
                when (st) {
                    is SenseVoiceModelStatus.DOWNLOADING -> {
                        val pct = (st.progress * 100f).roundToInt().coerceIn(0, 100)
                        val spd = if (st.speedMbps > 0.05f) " · %.1f MB/s".format(Locale.US, st.speedMbps) else ""
                        _state.update {
                            it.copy(statusText = "正在配置离线语音引擎 $pct%（${st.downloadedMb.roundToInt()}/${st.totalMb.roundToInt()} MB$spd）")
                        }
                    }
                    SenseVoiceModelStatus.VERIFYING -> {
                        _state.update { it.copy(statusText = "正在校验离线语音引擎…") }
                    }
                    SenseVoiceModelStatus.READY -> {
                        _state.update { it.copy(statusText = "离线语音引擎已就绪，正在唤醒麦克风…") }
                    }
                    is SenseVoiceModelStatus.ERROR -> {
                        _state.update { it.copy(statusText = "离线语音下载失败：${st.message}", lastError = st.message) }
                    }
                    SenseVoiceModelStatus.NOT_INSTALLED -> Unit
                }
            }
        }
        return try {
            val ok = SolSenseVoiceModelManager.downloadModel(app)
            if (!ok && !closed) {
                val msg = "离线语音引擎下载未完成，请检查网络后重试"
                _state.update { it.copy(statusText = msg, lastError = msg) }
                overlays?.announce(msg)
            }
            ok && !closed && SolSenseVoiceModelManager.isReady(app)
        } finally {
            progressJob.cancel()
        }
    }

    private fun emitBands(bands: DoubleArray) {
        if (closed) return
        val nowMs = SystemClock.uptimeMillis()
        voiceBars.level(bands, nowMs)
        voiceBars.advance(nowMs)
        val isZero = voiceBars.heights.all { it <= 0.005f }
        if (isZero && lastSpectrumZero) return
        if (!isZero && !lastSpectrumZero && (nowMs - lastVoiceLevelEmitMs) < 33L) return
        lastSpectrumZero = isZero
        lastVoiceLevelEmitMs = nowMs
        _voiceLevels.value = if (isZero) ZERO_LEVELS else voiceBars.heights.toList()
    }

    private suspend fun runSenseVoiceLoop() {
        _state.update { it.copy(statusText = "正在启动离线语音引擎…") }
        val engine = senseVoice ?: SolSenseVoiceOnDeviceEngine(app).also { senseVoice = it }
        withContext(bgAsrDispatcher) { runCatching { engine.warmUp() } }
        if (closed) return
        val idle = "离线实时语音监听中（${_state.value.modelLabel}）· 请直接开口"
        _state.update {
            it.copy(
                statusText = idle,
                lastError = null,
            )
        }
        runPcmCaptureLoop(
            idleStatus = idle,
            transcribe = { clip ->
                withContext(bgAsrDispatcher) {
                    runCatching {
                        engine.transcribe(
                            pcm16 = ai.sol.next.canvas.MobileLiveTalk.pcm16LeToShortArray(clip),
                            languageId = SolSenseVoiceOnDeviceEngine.LANG_AUTO,
                            withItn = true,
                        ).text.trim()
                    }.getOrDefault("")
                }
            },
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun runPcmCaptureLoop(
        idleStatus: String,
        shouldExit: () -> Boolean = { false },
        transcribe: suspend (ByteArray) -> String,
    ) {
        // Keep adjacent segments in order even if the previous ASR response is slow.
        // A small bounded queue prevents a stalled provider accumulating unbounded PCM.
        val clips = Channel<CapturedVoiceClip>(capacity = 4, onUndeliveredElement = {
            speakerChecks.release(it.overlap)
            pendingAsr.decrementAndGet()
        })
        val decoder = scope.launch {
            for (clip in clips) {
                try {
                    if (closed || muted || clip.overlap.captureId != captureGeneration) continue
                    if (!playingTts) phase(SkydiveVoicePhase.THINKING, "正在识别你的指令…")
                    val text = withTimeoutOrNull(40_000L) { transcribe(clip.pcm) }.orEmpty().trim()
                    if (closed || muted || clip.overlap.captureId != captureGeneration) continue
                    if (text.isNotEmpty()) handleVoiceTranscript(text, clip.overlap, clip.overlap.heardPlayback)
                    else if (!playingTts && !_state.value.busy) _state.update { it.copy(statusText = idleStatus) }
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                } catch (e: Exception) {
                    Log.w("SolUniversalSkydive", "ASR turn recovered: "+ e.javaClass.simpleName)
                    _state.update { it.copy(statusText = "没听清，请再说一遍") }
                } finally {
                    speakerChecks.release(clip.overlap)
                    if (pendingAsr.decrementAndGet() == 0 && !speechInFlight && stitcher.pending.isEmpty()) stopObserving()
                    if (!_state.value.busy) resumePhase()
                }
            }
        }
        try {
            withContext(bgAudioDispatcher) {
                val rate = 16_000
                val sources = intArrayOf(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    MediaRecorder.AudioSource.MIC,
                )
                val buf = ByteArray(rate / 25) // 20 ms exact PCM16 chunk (640 bytes)
                val preRoll = MobileVoicePreRoll()
                var gate = MobileVoiceGate(silenceMs = SkydiveUtteranceStitcher.SILENCE_MS)
                fun nextGate() = MobileVoiceGate(SkydiveUtteranceStitcher.SILENCE_MS, gate.currentNoiseDb)
                var captureId = captureGeneration
                var overlap = Overlap(captureId)
                var suppressed = false
                var interruptPending = false
                var previousRoute = routeGeneration
                var bargeInFrames = 0
                var failures = 0
                val lastReadMs = java.util.concurrent.atomic.AtomicLong(SystemClock.elapsedRealtime())
                val zeroBands = DoubleArray(SolVoiceSpectrum.BANDS)
                while (!closed && !shouldExit() && currentCoroutineContext().isActive) {
                    if (muted && dockTicket != null) {
                        delay(100)
                        continue
                    }
                    val recorderRoute = routeGeneration
                    val minBuf = runCatching { AudioRecord.getMinBufferSize(
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                    ) }.getOrDefault(-1)
                    if (minBuf <= 0) {
                        failures++
                        if (failures >= 3) {
                            phase(SkydiveVoicePhase.RECONNECTING, "麦克风暂不可用，正在重连…")
                        }
                        delay(SkydiveVoiceRecoveryPolicy.recorderRetryDelayMs(failures))
                        continue
                    }
                    val bufBytes = maxOf(minBuf * 2, rate / 2)
                    var rec: AudioRecord? = null
                    for (offset in sources.indices) {
                        val source = sources[(failures + offset) % sources.size]
                        val candidate = runCatching {
                            AudioRecord(
                                source,
                                rate,
                                AudioFormat.CHANNEL_IN_MONO,
                                AudioFormat.ENCODING_PCM_16BIT,
                                bufBytes,
                            )
                        }.getOrNull()
                        val started = candidate != null && runCatching {
                            candidate.state == AudioRecord.STATE_INITIALIZED &&
                                run {
                                    candidate.startRecording()
                                    candidate.recordingState == AudioRecord.RECORDSTATE_RECORDING
                                }
                        }.getOrDefault(false)
                        if (started) {
                            rec = candidate
                            Log.i("SolUniversalSkydive", "AudioRecord started (source=$source, rate=$rate, failures=$failures)")
                            break
                        }
                        runCatching { candidate?.release() }
                    }
                    val activeRec = rec
                    if (activeRec == null) {
                        failures++
                        if (failures >= 3) {
                            val msg = "麦克风暂不可用，正在自动重连…"
                            Log.w("SolUniversalSkydive", "Recorder acquisition failed after $failures cycles")
                            phase(SkydiveVoicePhase.RECONNECTING, msg)
                        }
                        delay(SkydiveVoiceRecoveryPolicy.recorderRetryDelayMs(failures))
                        continue
                    }
                    liveRecorder = activeRec
                    lastReadMs.set(SystemClock.elapsedRealtime())
                    val readWatchdog = scope.launch {
                        while (liveRecorder === activeRec && isActive) {
                            delay(1_000L)
                            if (liveRecorder === activeRec && SystemClock.elapsedRealtime() - lastReadMs.get() >= 2_500L) {
                                phase(SkydiveVoicePhase.RECONNECTING, "麦克风正在恢复…")
                                runCatching { activeRec.stop() }
                                break
                            }
                        }
                    }
                    val aec = runCatching { AcousticEchoCanceler.create(activeRec.audioSessionId)?.apply { enabled = true } }.getOrNull()
                    val ns = runCatching { NoiseSuppressor.create(activeRec.audioSessionId)?.apply { enabled = true } }.getOrNull()
                    aecAvailable = runCatching { aec?.enabled == true }.getOrDefault(false)
                    var recorderFailed = false
                    var zeroReads = 0
                    try {
                        while (!closed && !shouldExit() && recorderRoute == routeGeneration && currentCoroutineContext().isActive) {
                            var offset = 0
                            while (offset < buf.size && !closed && !shouldExit() && recorderRoute == routeGeneration) {
                                val n = runCatching {
                                    activeRec.read(buf, offset, buf.size - offset, AudioRecord.READ_BLOCKING)
                                }.getOrDefault(AudioRecord.ERROR_INVALID_OPERATION)
                                when {
                                    n > 0 -> {
                                        zeroReads = 0
                                        offset += n
                                    }
                                    n == 0 -> {
                                        val action = SkydiveVoiceRecoveryPolicy.recorderReadAction(n, ++zeroReads)
                                        if (action == SkydiveVoiceRecoveryPolicy.RecorderReadAction.REOPEN) {
                                            recorderFailed = true
                                            break
                                        }
                                        delay(20L)
                                    }
                                    else -> {
                                        Log.w("SolUniversalSkydive", "AudioRecord read failed ($n); reopening recorder")
                                        recorderFailed = true
                                        break
                                    }
                                }
                            }
                            if (recorderFailed || closed || recorderRoute != routeGeneration) break
                            lastReadMs.set(SystemClock.elapsedRealtime())
                            if (failures > 0 || previousRoute != recorderRoute) {
                                previousRoute = recorderRoute
                                failures = 0
                                _state.update { it.copy(statusText = if (it.busy || muted) it.statusText else idleStatus, lastError = null) }
                                main.post { resumePhase() }
                            }
                            if (captureId != captureGeneration) {
                                captureId = captureGeneration
                                speakerChecks.release(overlap)
                                overlap = Overlap(captureId)
                                speechInFlight = false
                                gate = nextGate()
                                preRoll.clear()
                                bargeInFrames = 0
                                interruptPending = false
                                suppressed = false
                                continue
                            }
                            if (muted) continue
                            var peakAbs = 0
                            var sumSquares = 0.0
                            var idx = 0
                            while (idx + 1 < buf.size) {
                                val s = ((buf[idx].toInt() and 0xFF) or (buf[idx + 1].toInt() shl 8)).toShort().toInt()
                                val a = if (s < 0) -s else s
                                if (a > peakAbs) peakAbs = a
                                sumSquares += s.toDouble() * s.toDouble()
                                idx += 2
                            }
                            val rms = kotlin.math.sqrt(sumSquares / (buf.size / 2))
                            val nowElapsed = SystemClock.elapsedRealtime()
                            val guarding = playingTts || nowElapsed < micGateEchoUntilMs
                            if (!guarding) interruptPending = false
                            // A command already in progress owns the mic. Process its
                            // current frame normally, including a possible endpoint.
                            if (guarding && !interruptPending && gate.active) {
                                interruptPending = true
                                if (playingTts && !overlap.heardPlayback) requestBargeIn(captureId, ttsGeneration)
                            }
                            if (guarding && !interruptPending) {
                                preRoll.push(buf)
                                suppressed = true
                                val ambient = 32768.0 * 10.0.pow(gate.currentNoiseDb / 20.0)
                                val headset = headsetActive
                                val aecOn = aecAvailable
                                bargeInFrames = if (SkydiveVoiceRecoveryPolicy.shouldBargeIn(peakAbs, rms, ambient, headset, aecOn)) {
                                    bargeInFrames + 1
                                } else 0
                                if (bargeInFrames >= SkydiveVoiceRecoveryPolicy.bargeInRequiredFrames(headset, aecOn)) {
                                    gate = nextGate()
                                    preRoll.seed(gate, bargeInFrames)
                                    preRoll.clear()
                                    bargeInFrames = 0
                                    suppressed = false
                                    interruptPending = true
                                    // The loudspeaker can trip even an enabled AEC. Keep the
                                    // full pre-roll and decode before cancelling work or TTS.
                                    if (headset) requestBargeIn(captureId, ttsGeneration)
                                }
                                continue
                            }
                            if (suppressed) {
                                if (!gate.active) {
                                    gate = nextGate()
                                    preRoll.seed(gate, bargeInFrames)
                                }
                                suppressed = false
                                preRoll.clear()
                            }
                            bargeInFrames = 0
                            if (peakAbs >= 160 || !lastSpectrumZero) {
                                val analyzer = spectrum?.takeIf { it.sampleRate == rate }
                                    ?: SolVoiceSpectrum(rate).also { spectrum = it }
                                val bands = if (peakAbs < 160) zeroBands else analyzer.add(buf)
                                if (bands != null) emitBands(bands)
                            }
                            val finished = gate.accept(buf)
                            if (gate.active || finished) overlap.observe(audiblePlayback(nowElapsed))
                            if (gate.active && !speechInFlight) {
                                speechInFlight = true
                                if (!headsetActive && (playingTts || nowElapsed < echoUntilMs)) {
                                    speakerChecks.hold(overlap)
                                } else {
                                    touchSessionActivity()
                                    main.post { if (speechInFlight) onSpeechOnset() }
                                }
                            }
                            if (finished) {
                                if (gate.speechDetected) {
                                    val clip = CapturedVoiceClip(gate.audio(), overlap)
                                    pendingAsr.incrementAndGet()
                                    if (clips.trySend(clip).isFailure) {
                                        speakerChecks.release(overlap)
                                        pendingAsr.decrementAndGet()
                                        if (!closed) _state.update { it.copy(statusText = "语音识别较慢，请稍后重复刚才那句") }
                                    } else if (!overlap.heardPlayback) {
                                        touchSessionActivity()
                                        main.post { if (clip.overlap.captureId == captureGeneration) haptic() }
                                    }
                                } else speakerChecks.release(overlap)
                                overlap = Overlap(captureId)
                                interruptPending = false
                                speechInFlight = false
                                preRoll.clear()
                                gate = nextGate()
                            }
                        }
                    } finally {
                        speakerChecks.release(overlap)
                        overlap = Overlap(captureId)
                        speechInFlight = false
                        gate = nextGate()
                        preRoll.clear()
                        bargeInFrames = 0
                        suppressed = false
                        interruptPending = false
                        readWatchdog.cancel()
                        if (liveRecorder === activeRec) liveRecorder = null
                        aecAvailable = false
                        runCatching { activeRec.stop() }
                        runCatching { aec?.release() }
                        runCatching { ns?.release() }
                        runCatching { activeRec.release() }
                    }
                    if (recorderFailed && recorderRoute == routeGeneration && !closed && currentCoroutineContext().isActive) {
                        failures++
                        if (failures >= 3) {
                            phase(SkydiveVoicePhase.RECONNECTING, "麦克风连接不稳定，正在自动重连…")
                        }
                        delay(SkydiveVoiceRecoveryPolicy.recorderRetryDelayMs(failures))
                    }
                }
            }
        } finally {
            clips.close()
            clips.cancel()
            decoder.cancel()
        }
    }

    /** Returns true if system recognition ran normally, or false if the OEM service failed immediately and caller should fall back to SenseVoice. */
    private suspend fun runSystemSpeechLoop(): Boolean {
        val sr = recognizer ?: return false
        val offline = sr.localAvailable()
        if (!sr.hasUsableSystemService()) return false
        var rapidFatalErrors = 0
        while (!closed && currentCoroutineContext().isActive) {
            if (muted) {
                delay(250L)
                continue
            }
            val turnStartMs = SystemClock.uptimeMillis()
            val turn = CompletableDeferred<Pair<String?, Int>>()
            systemTurn = turn
            val captureId = captureGeneration
            val overlap = Overlap(captureId)
            fun observeSpeech(): String {
                val playback = audiblePlayback(SystemClock.elapsedRealtime())
                overlap.observe(playback)
                if (!headsetActive && playback.isNotEmpty()) speakerChecks.hold(overlap)
                return playback
            }
            sr.start(
                tag = Locale.getDefault().toLanguageTag(),
                offline = offline,
                onPartial = { partial ->
                    if (!turn.isCompleted && !closed && !muted && captureId == captureGeneration && partial.isNotBlank()) {
                        val output = observeSpeech()
                        if (overlap.heardPlayback && MobileVoiceRules.tentativePartial(partial)) return@start
                        if (overlap.echo(partial, partial, output)) return@start
                        if (playingTts) bargeIn()
                        onSpeechOnset()
                        _state.update { it.copy(statusText = "听见：" + partial.take(40)) }
                    }
                },
                onResult = { text, code -> turn.complete(text to code) },
                onSpeech = {
                    if (!turn.isCompleted && !closed && !muted && captureId == captureGeneration &&
                        observeSpeech().isEmpty()) onSpeechOnset()
                },
                onRms = { rms -> if (!turn.isCompleted && !muted && captureId == captureGeneration) emitBands(SolVoiceSpectrum.bandsFromRmsDb(rms)) },
            )
            val (text, code) = try {
                withTimeoutOrNull(22_000L) { turn.await() } ?: run {
                    turn.complete(null to SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                    sr.stop()
                    null to SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                }
            } finally {
                speakerChecks.release(overlap)
            }
            systemTurn = null
            emitBands(DoubleArray(SolVoiceSpectrum.BANDS))
            if (closed) return true
            speechInFlight = false
            if (muted || captureId != captureGeneration) continue
            if (code == 0 && !text.isNullOrBlank()) {
                rapidFatalErrors = 0
                handleVoiceTranscript(text, overlap)
                if (stitcher.pending.isEmpty()) stopObserving()
                delay(60L)
            } else {
                stopObserving()
                resumePhase()
                val elapsed = SystemClock.uptimeMillis() - turnStartMs
                val fatalCode = code == SpeechRecognizer.ERROR_CLIENT ||
                    code == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
                    code == SpeechRecognizer.ERROR_SERVER
                if (fatalCode && elapsed < 1_500L) {
                    if (++rapidFatalErrors >= 2) {
                        Log.w("SolUniversalSkydive", "System SpeechRecognizer unavailable (code=$code), switching to on-device SenseVoice")
                        return false
                    }
                } else {
                    rapidFatalErrors = 0
                }
                delay(420L)
            }
        }
        return true
    }

    private fun onSpeechOnset() {
        if (closed || muted) return
        touchSessionActivity()
        speechInFlight = true
        phase(SkydiveVoicePhase.SPEAKING_USER)
        val vd = boundVd ?: return
        if (observationJob?.isActive == true || slotHumanTakenOver) return
        // Single-shot pre-warm (1 capture per utterance instead of a 140ms infinite loop!):
        // preserves 0ms launch latency for BOTH text and vision models while cutting wasted CPU/GPU heat by ~95%!
        observationJob = scope.launch(Dispatchers.IO) {
            if (closed || muted || slotHumanTakenOver || vd !== boundVd) return@launch
            if (!vd.isSecureProtected && vd.aliveCached) {
                val cached = rollingObservation
                val window = quickVirtualWindowSig(vd.displayId)
                val wantImg = modelSupportsImage
                if (cached == null || cached.frame != vd.frameEpoch || cached.window != window ||
                    cached.imageRequested != wantImg ||
                    SystemClock.uptimeMillis() - cached.capturedMs > 1_200L
                ) {
                    val snapshot = runCatching { observeScreen(lastObservedSigs, treeOnly = !wantImg) }.getOrNull()
                    ensureActive()
                    rollingObservation = snapshot?.takeIf { it.frame == vd.frameEpoch && window == it.window }
                }
            } else {
                rollingObservation = null
            }
        }
    }

    private fun stopObserving() {
        observationJob?.cancel()
        observationJob = null
        rollingObservation = null
    }

    private suspend fun observeScreen(previous: Set<String>, treeOnly: Boolean = false): Observation {
        val vd = boundVd
        val id = vd?.displayId ?: 0
        val window = if (vd != null) quickVirtualWindowSig(id) else (resolveSafeWindow()?.first ?: -1).toString()
        val frame = vd?.frameEpoch ?: 0L
        val started = SystemClock.uptimeMillis()
        val (snapshot, jpeg) = captureSpatialSnapshot(previous, treeOnly)
        return Observation(snapshot, jpeg, frame, window, id, started, imageRequested = !treeOnly && modelSupportsImage)
    }

    private fun cachedObservation(requireImage: Boolean = false): Observation? {
        val cached = rollingObservation ?: return null
        val vd = boundVd ?: return null
        if (!vd.aliveCached || vd.isSecureProtected || slotHumanTakenOver) return null
        return cached.takeIf {
            it.displayId == vd.displayId && it.frame == vd.frameEpoch &&
                (!requireImage || it.imageRequested == modelSupportsImage) &&
                SystemClock.uptimeMillis() - it.capturedMs in 0..1_500L && it.window == quickVirtualWindowSig(vd.displayId)
        }
    }

    private fun audiblePlayback(now: Long): String =
        if (playingTts || now < echoUntilMs) lastPlaybackText else ""

    private fun requestBargeIn(captureId: Long, playbackId: Long) {
        main.post {
            if (captureId == captureGeneration && playingTts && playbackId == ttsGeneration) bargeIn()
        }
    }

    private fun handleVoiceTranscript(raw: String, overlap: Overlap, acknowledge: Boolean = true) {
        if (dockTicket?.let { DockSkydiveVoice.bound(this, it) } == false) return
        if (raw.isBlank() || closed || muted) return
        val text = runCatching { SolAsrHotwordCorrector.correct(raw, context = app) }.getOrDefault(raw).trim()
        if (text.isBlank()) return
        val now = SystemClock.elapsedRealtime()
        if (overlap.echo(raw, text, audiblePlayback(now))) return
        speakerChecks.release(overlap)
        if (acknowledge) haptic()
        touchSessionActivity()
        val lower = text.lowercase(Locale.ROOT).trim('。', '！', '？', '.', '!', '?', '，', ',')
        continuationJob?.cancel()
        continuationJob = null
        _state.update { it.copy(lastUserTranscript = text) }
        when (lower) {
            "结束", "退出", "结束语音", "关闭语音", "停止操控", "退出操控", "stop listening", "end voice", "hang up" -> {
                end("全模型 Skydive 已结束", timedOut = true)
                return
            }
            "停", "停止", "停下", "暂停", "别动", "取消", "stop", "pause" -> {
                stitcher.reset()
                interruptTts(true)
                interruptInput(fromScreenTouch = false)
                resumePhase()
                return
            }
        }
        if (activeGoalJob?.isActive == true && lower.length < 2 && stitcher.pending.isEmpty()) return
        if (playingTts) interruptInput(fromScreenTouch = false)
        interruptTts(true)
        val control = SkydiveVoiceReflex.match(lower)
        if (control != null) {
            stitcher.reset()
            applyVoiceControl(control)
            return
        }
        val committed = stitcher.accept(text, now)
        if (committed != null) {
            dispatchTranscript(committed)
            return
        }
        if (stitcher.pending.isEmpty()) return
        phase(SkydiveVoicePhase.CONTINUING, "我在听，继续说…")
        continuationJob = scope.launch {
            delay(SkydiveUtteranceStitcher.CONTINUATION_MS)
            while (isActive && !closed && !muted && stitcher.pending.isNotBlank()) {
                val expired = stitcher.expire(SystemClock.elapsedRealtime(), speechInFlight || pendingAsr.get() > 0)
                if (expired != null) {
                    dispatchTranscript(expired)
                    stopObserving()
                    break
                }
                delay(40L)
            }
        }
    }

    private fun applyVoiceControl(control: SkydiveVoiceReflex) {
        val reply = when (control) {
            SkydiveVoiceReflex.GREET -> "我在呢，你说。"
            SkydiveVoiceReflex.REPEAT -> lastPlaybackText.ifBlank { "还没有说过的内容呢。" }
            SkydiveVoiceReflex.FASTER, SkydiveVoiceReflex.SLOWER -> {
                reader?.let { it.speechRateOverride = control.nextRate(it.speechRate) }
                if (control == SkydiveVoiceReflex.FASTER) "好，我说快一点。" else "好，我说慢一点。"
            }
            SkydiveVoiceReflex.LOUDER, SkydiveVoiceReflex.QUIETER -> {
                val up = control == SkydiveVoiceReflex.LOUDER
                val adjusted = runCatching {
                    val mgr = getSystemService(AudioManager::class.java) ?: return@runCatching false
                    if (mgr.mode == AudioManager.MODE_IN_CALL || mgr.isVolumeFixed) return@runCatching false
                    val stream = AudioManager.STREAM_VOICE_CALL
                    val level = mgr.getStreamVolume(stream)
                    val next = (level + if (up) 1 else -1).coerceIn(mgr.getStreamMinVolume(stream), mgr.getStreamMaxVolume(stream))
                    if (next == level) return@runCatching false
                    mgr.setStreamVolume(stream, next, 0)
                    true
                }.getOrDefault(false)
                if (!adjusted) "音量没变。" else if (up) "好，大声一点。" else "好，小声一点。"
            }
            SkydiveVoiceReflex.SPEAKER, SkydiveVoiceReflex.EARPIECE -> {
                val speaker = control == SkydiveVoiceReflex.SPEAKER
                val ok = runCatching { voiceAudioRouter?.setSpeakerphone(speaker) == true }.getOrDefault(false)
                if (!ok) "现在无法切换。" else if (speaker) "已开外放。" else "已切到听筒。"
            }
        }
        _state.update { it.copy(statusText = reply) }
        speakReply(reply)
    }

    private fun dispatchTranscript(text: String) {
        if (closed || muted) return
        _state.update { it.copy(lastUserTranscript = text, statusText = "听见：" + text.take(40)) }
        if (ensureVision() == null) {
            _state.update { it.copy(statusText = "请在设置中选择可用模型") }
            return
        }
        val instant = SolUniversalSkydiveEngine.matchInstantReflex(text) { SolSkydiveHomeActivity.resolveCachedPackage(it) }
        if (instant != null && text.trimEnd('。', '！') !in listOf("下一个", "下一条")) {
            launchInstantReflex(text, instant)
            return
        }
        val observation = cachedObservation(requireImage = false)
        val screenReflex = observation?.let { SolUniversalSkydiveEngine.matchScreenAwareReflex(text, it.screen) }
        if (screenReflex != null) launchInstantReflex(text, screenReflex, observation)
        else if (instant != null) launchInstantReflex(text, instant)
        else launchGoal(text, endAfterDone = false, initialSnapshot = observation?.takeIf { it.imageRequested == modelSupportsImage })
    }

    private fun launchInstantReflex(
        goal: String, decision: SolUniversalSkydiveEngine.StepDecision, source: Observation? = null,
    ) {
        activeGoalJob?.cancel()
        val startGen = ++generation
        activeGoalJob = scope.launch {
            phase(SkydiveVoicePhase.ACTING)
            _state.update { it.copy(busy = true, statusText = decision.label.ifBlank { goal }) }
            if (decision.label.isNotBlank()) {
                overlays?.announce(decision.label)
                if (virtualScreenMode) {
                    boundVd?.let { vd -> ai.sol.next.bg.SkydiveVirtualHud.emitStatus(vd.displayId, decision.label) }
                }
            }
            try {
                if (closed || generation != startGen || vision?.current() != true) return@launch
                if (virtualScreenMode && slotHumanTakenOver) {
                    val takeoverMsg = "你已接管虚拟屏，操作完点交回再继续。"
                    _state.update { it.copy(busy = false, statusText = "你已接管虚拟屏 · 操作完点「交回」或开口继续") }
                    speakSynced(takeoverMsg)
                    return@launch
                }
                if (decision.action.type == "codex_handoff") {
                    val snap = source?.screen ?: runCatching { observeScreen(lastObservedSigs, treeOnly = true).screen }.getOrNull()
                    ensureActive()
                    if (closed || generation != startGen || vision?.current() != true) return@launch
                    enqueueHandoff(goal, decision.action.text, snap)
                    return@launch
                }
                if (decision.action.type == "open_app") {
                    val appName = decision.action.text
                    val precheckError: String? = withContext(Dispatchers.IO) {
                        val pkg = ai.sol.next.bg.SkydiveVirtualCore.lookupFastAppAlias(appName)
                            ?.takeIf { packageManager.getLaunchIntentForPackage(it) != null }
                            ?: resolveLaunchablePackage(appName)
                        if (pkg == null) {
                            "手机里没有找到「$appName」"
                        } else if (virtualScreenMode) {
                            val d0Fg = SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay()
                            if (d0Fg.equals(pkg, ignoreCase = true)) {
                                "「$appName」正在主屏前台使用，请先切回 Codex Go，再让我在虚拟屏打开。"
                            } else null
                        } else null
                    }
                    if (closed || generation != startGen) return@launch
                    if (precheckError != null) {
                        lastOutcome = "open_app blocked"
                        rememberTurn(goal, precheckError)
                        _state.update { it.copy(busy = false, statusText = precheckError) }
                        overlays?.announce(precheckError)
                        speakSynced(precheckError)
                        return@launch
                    }
                    if (appName.isNotBlank()) {
                        speakSynced("正在打开$appName")
                    }
                }
                val ok = if (source == null) executeAction(decision.action)
                    else executeGuarded(decision.action, source, goal, startGen)
                if (closed || generation != startGen) return@launch
                if (lastActionDiagnostic.startsWith("stale_screen")) {
                    launchGoal(goal, endAfterDone = false)
                    return@launch
                }
                lastOutcome = decision.action.type + if (ok) " ok" else " " + lastActionDiagnostic
                if (source != null) activePackage = source.screen.packageName
                if (ok) {
                    val verifiedSay = if (decision.action.type == "open_app" && decision.action.text.isNotBlank()) {
                        "已打开${decision.action.text}"
                    } else if (source != null) {
                        decision.say.ifBlank { "已${decision.label}" }
                    } else {
                        decision.say
                    }
                    val summary = if (decision.action.type == "open_app" && decision.action.text.isNotBlank()) {
                        "已打开 ${decision.action.text}"
                    } else {
                        decision.label.ifBlank { "已完成" }
                    }
                    rememberTurn(goal, summary)
                    _state.update { it.copy(busy = false, statusText = summary) }
                    if (verifiedSay.isNotBlank()) speakSynced(verifiedSay)
                } else {
                    val failMsg = SkydiveVoiceActionSync.verifiedOutcomeSpeech(
                        action = decision.action,
                        decisionSay = decision.say,
                        ok = false,
                        diagnostic = lastActionDiagnostic,
                        userMessage = lastActionUserMessage,
                    ) ?: "未能执行${decision.label.ifBlank { "该操作" }}"
                    rememberTurn(goal, failMsg)
                    _state.update { it.copy(busy = false, statusText = failMsg) }
                    overlays?.announce(failMsg)
                    speakSynced(failMsg)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("SolUniversalSkydive", "Local action interrupted: " + e.javaClass.simpleName)
                if (!closed && generation == startGen) _state.update { it.copy(statusText = "这次操作没完成，请再试一次") }
            } finally {
                if (generation == startGen) {
                    activeGoalJob = null
                    _state.update { it.copy(busy = false) }
                    touchSessionActivity()
                    resumePhase()
                }
            }
        }
    }

    private fun rememberTurn(userGoal: String, aiSummary: String) {
        val pkg = activePackage.ifBlank { "?" }
        val entry = "用户 "+ userGoal.trim().take(96) + " · " + pkg + " · " + lastOutcome.take(80) + " · " + aiSummary.trim().take(120)
        synchronized(sessionMemory) {
            while (sessionMemory.size >= 10) sessionMemory.removeFirst()
            sessionMemory.addLast(entry)
        }
    }

    private fun phase(value: SkydiveVoicePhase, hint: String? = null) {
        if (closed) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { phase(value, hint) }
            return
        }
        val next = if (muted && value != SkydiveVoicePhase.SPEAKING_AI) SkydiveVoicePhase.IDLE else value
        val old = _state.value.voicePhase
        _state.update { it.copy(voicePhase = next, statusText = if (muted) it.statusText else hint ?: it.statusText) }
        if (old != next && _state.value.voiceMode) {
            overlays?.voicePhase(next, headsetActive)
            if (next == SkydiveVoicePhase.CONTINUING || next == SkydiveVoicePhase.RECONNECTING) {
                boundVd?.let { ai.sol.next.bg.SkydiveVirtualHud.emitStatus(it.displayId, next.zh) }
            }
        }
    }

    private fun resumePhase() {
        phase(when {
            speechInFlight -> SkydiveVoicePhase.SPEAKING_USER
            playingTts -> SkydiveVoicePhase.SPEAKING_AI
            stitcher.pending.isNotEmpty() -> SkydiveVoicePhase.CONTINUING
            _state.value.busy || pendingAsr.get() > 0 -> SkydiveVoicePhase.THINKING
            _state.value.voiceMode && !muted -> SkydiveVoicePhase.LISTENING
            else -> SkydiveVoicePhase.IDLE
        })
    }

    private fun haptic() {
        if (closed || muted) return
        runCatching {
            getSystemService(Vibrator::class.java)?.takeIf { it.hasVibrator() }
                ?.vibrate(VibrationEffect.createOneShot(14L, 45))
        }
    }

    /** Main-thread playback only. A canceled turn cannot enqueue late network callbacks. */
    private inner class SpokenTurn(private val goalGeneration: Long) {
        private var stream: SolVoiceTts.StreamHandle? = null
        private var utteranceId = -1L
        private val spoken = StringBuilder()
        private var finished = false
        private val queued = java.util.concurrent.ConcurrentLinkedQueue<String>()

        fun offer(clause: String) {
            queued.add(clause)
            main.post { drain() }
        }

        fun drain() {
            if (closed || finished || goalGeneration != generation || vision?.current() != true) return
            val tts = reader ?: return
            while (true) {
                val clause = queued.poll() ?: break
                if (clause.isBlank()) continue
                if (stream != null && utteranceId != ttsGeneration) return
                if (stream == null) {
                    interruptTts()
                    val id = ++ttsGeneration
                    utteranceId = id
                    stream = runCatching { tts.startStreamingSession(onDrained = { playbackDone(id) }) { playbackDone(id) } }.getOrNull() ?: return
                }
                if (runCatching { stream?.enqueue(clause) }.getOrNull() != true) continue
                spoken.append(clause)
                lastPlaybackText = SolVoiceTts.sanitize(spoken.toString())
                playingTts = true
                _state.update { it.copy(lastAiReply = lastPlaybackText) }
                phase(SkydiveVoicePhase.SPEAKING_AI)
                val id = utteranceId
                ttsWatchdog?.let(main::removeCallbacks)
                val watchdog = Runnable {
                    if (!closed && id == ttsGeneration && playingTts) {
                        Log.w("SolUniversalSkydive", "Releasing stalled speech playback")
                        // A slow model may still be thinking between clauses. Let the next clause reopen.
                        stream = null
                        interruptTts()
                        resumePhase()
                    }
                }
                ttsWatchdog = watchdog
                main.postDelayed(watchdog, SkydiveVoiceRecoveryPolicy.ttsWatchdogDelayMs(spoken.length).coerceAtLeast(12_000L))
            }
        }

        fun finish() {
            if (finished) return
            drain()
            finished = true
            if (utteranceId == ttsGeneration) runCatching { stream?.finish() }.onFailure { playbackDone(utteranceId) }
        }
    }

    private fun speakReply(text: String) {
        if (closed || text.isBlank()) return
        SpokenTurn(generation).apply { offer(text); finish() }
    }

    /** Cancels stale prior-step narration cleanly and speaks the verified current action outcome. */
    private fun speakSynced(text: String) {
        if (closed || text.isBlank()) return
        interruptTts()
        speakReply(text)
    }

    private fun playbackDone(id: Long) {
        if (id != ttsGeneration || closed || !playingTts) return
        ttsWatchdog?.let(main::removeCallbacks)
        ttsWatchdog = null
        resetEchoTail(false)
        playingTts = false
        touchSessionActivity()
        resumePhase()
    }

    private fun resetEchoTail(bargeIn: Boolean) {
        val now = SystemClock.elapsedRealtime()
        micGateEchoUntilMs = if (bargeIn) 0L else now + SkydiveVoiceRecoveryPolicy.postTtsMicGateMs(headsetActive, aecAvailable)
        echoUntilMs = now + SkydiveVoiceRecoveryPolicy.postTtsEchoFilterMs(headsetActive)
    }

    private fun interruptTts(immediateBargeIn: Boolean = false) {
        ++ttsGeneration
        ttsWatchdog?.let(main::removeCallbacks)
        ttsWatchdog = null
        if (playingTts) {
            resetEchoTail(immediateBargeIn)
            playingTts = false
            runCatching { reader?.stop() }
        }
    }

    private fun bargeIn() {
        if (closed || muted) return
        interruptTts(immediateBargeIn = true)
        interruptInput(fromScreenTouch = false)
        haptic()
        phase(SkydiveVoicePhase.SPEAKING_USER, "听你说…")
    }

    fun end(reason: String? = null, timedOut: Boolean = false) {
        if (active !== this || closed) return
        closed = true
        stopObserving()
        continuationJob?.cancel()
        stitcher.reset()
        active = null
        playingTts = false
        ttsGeneration++
        ttsWatchdog?.let(main::removeCallbacks)
        ttsWatchdog = null
        stopActiveRecorder()
        runCatching { voiceAudioRouter?.release() }
        voiceAudioRouter = null
        lastSpectrumZero = true
        _voiceLevels.value = ZERO_LEVELS
        main.removeCallbacksAndMessages(null)
        activeGoalJob?.cancel()
        voiceJob?.cancel()
        takeoverWatchJob?.cancel()
        frameMonitorJob?.cancel()
        frameMonitorJob = null
        liveFrameQueue?.clear()
        liveFrameQueue = null
        liveFrameRing.reset()
        closeLiveVideoChannel()
        runCatching { SolSenseVoiceModelManager.cancelDownload() }
        scope.cancel()
        runCatching { bgAudioDispatcher.close() }
        runCatching { bgAsrDispatcher.close() }
        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            receiverRegistered = false
        }
        generation++
        gesture?.cancel()
        stopScreenCapture()
        runCatching { recognizer?.close() }
        runCatching { reader?.shutdown() }
        runCatching { senseVoice?.close() }
        val pillShown = if (timedOut && reason != null) overlays?.showEndPill(reason) == true else false
        if (!pillShown) overlays?.close()
        overlays = null
        SolSkydiveWidget.refresh(this)
        val message = reason ?: "全模型 Skydive 会话已结束"
        DockSkydiveVoice.released(this, reason?.takeUnless { timedOut })
        _state.value = SolUniversalSkydiveState(
            active = false,
            voiceMode = _state.value.voiceMode,
            muted = false,
            busy = false,
            modelLabel = _state.value.modelLabel,
            statusText = message,
            lastError = if (reason != null && !timedOut) reason else null,
            activeSlotId = null,
        )
        if (reason != null && !pillShown) {
            main.post { Toast.makeText(applicationContext, reason, Toast.LENGTH_SHORT).show() }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        end()
        super.onDestroy()
    }
}
