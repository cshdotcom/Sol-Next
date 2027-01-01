/*
 * Copyright (c) 2026 codex go — Sol Next / codex go Project
 * Portions adapted from fun.inc Joyride (MIT License).
 */

package ai.sol.next.skydive

import ai.sol.next.canvas.DockSkydiveVoice

import ai.sol.next.R
import ai.sol.next.os.SolA11yImeInjector
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.os.SolVoiceBars
import android.accessibilityservice.AccessibilityService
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
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

data class SolOfficialSkydiveState(
    val active: Boolean = false,
    val connecting: Boolean = false,
    val voiceMode: Boolean = true,
    val muted: Boolean = false,
    val statusText: String = "",
    val lastError: String? = null,
    val voiceLevels: List<Float> = List(5) { 0f },
    val activeSlotId: String? = null,
) {
    // The foreground service is active before the peer connects. Workspace reconnects
    // can also be pending while the previous service has already stopped.
    internal val connected: Boolean get() = active && !connecting
    internal val canStop: Boolean get() = active || connecting

    internal fun ended(reason: String?, timedOut: Boolean): SolOfficialSkydiveState =
        SolOfficialSkydiveState(
            voiceMode = voiceMode,
            statusText = reason ?: "官方 Skydive 会话已结束",
            lastError = reason?.takeUnless { timedOut },
        )
}

/** Window navigation policy preventing remote commands from clicking permission/installer dialogs or self. */
object SolSkydiveNavigationGuard {
    private val systemPanelIds = listOf(
        "notification_stack_scroller",
        "qs_panel",
        "quick_settings_panel",
        "volume_panel_expand_view_contents",
    )

    private fun AccessibilityNodeInfo.isNavigationPanel(): Boolean {
        if (systemPanelIds.any { findAccessibilityNodeInfosByViewId("com.android.systemui:id/$it").isNotEmpty() }) {
            return true
        }
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        pending.add(this)
        var remaining = 24
        while (pending.isNotEmpty()) {
            val node = pending.removeFirst()
            if (node.viewIdResourceName == "com.android.systemui:id/VolumePanel") return true
            for (i in 0 until minOf(node.childCount, remaining)) {
                remaining--
                node.getChild(i)?.let(pending::addLast)
            }
        }
        return false
    }

    fun isNavigationAllowed(
        windowType: Int,
        packageName: String,
        selfPackageName: String,
        root: AccessibilityNodeInfo?,
    ): Boolean {
        if (packageName == selfPackageName) return false
        if (windowType != AccessibilityWindowInfo.TYPE_APPLICATION &&
            windowType != AccessibilityWindowInfo.TYPE_SYSTEM
        ) return false
        return when (packageName) {
            "com.android.systemui" -> root?.isNavigationPanel() == true
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            -> false
            else -> windowType == AccessibilityWindowInfo.TYPE_APPLICATION
        }
    }
}

/**
 * Foreground service hosting the optional experimental **Official Skydive Real-Time Mode**.
 * Streams the screen via WebRTC H.264 (`MAINTAIN_RESOLUTION` + STIME v3 SEI) to OpenAI's
 * official Skydive backend using the user's own PKCE ChatGPT sign-in, executes gestures/IME
 * edits/ink annotations via [SolOsAccessibilityService], and yields instantly on user touch.
 */
class SolOfficialSkydiveService : Service() {

    data class TargetWindow(
        val id: Int,
        val packageName: String,
        val keyboardWindowId: Int?,
        val hasEditableNode: Boolean,
        val keyboardOnlyBinding: SolA11yImeInjector.Binding?,
    )

    companion object {
        const val ACTION_STOP = "ai.sol.next.skydive.STOP"
        const val EXTRA_PROJECTION = "projection"
        const val EXTRA_TASK = "task"
        const val EXTRA_USE_VIRTUAL_SCREEN = "use_virtual_screen"
        const val EXTRA_SLOT_ID = "slot_id"
        const val EXTRA_MUTED = "muted"
        private const val CHANNEL_ID = "sol_official_skydive"
        private const val NOTIFICATION_ID = 4103

        @Volatile var active: SolOfficialSkydiveService? = null
            private set

        private val sessionSequence = java.util.concurrent.atomic.AtomicLong()
        private val _state = MutableStateFlow(SolOfficialSkydiveState())
        val state: StateFlow<SolOfficialSkydiveState> = _state.asStateFlow()

        internal fun clearIdleStatus() {
            _state.update { if (it.canStop) it else SolOfficialSkydiveState() }
        }

        private val ZERO_LEVELS = List(5) { 0f }
        private val _voiceLevels = MutableStateFlow(ZERO_LEVELS)
        /** Isolated high-frequency spectrum stream collected ONLY by the tiny waveform indicator leaf (0 root recompositions). */
        val voiceLevels: StateFlow<List<Float>> = _voiceLevels.asStateFlow()

        /** Starts Official Skydive directly on a background Virtual Screen (zero MediaProjection popup, Display 0 stays free). */
        fun startOnVirtualScreen(
            context: Context,
            task: String = "",
            slotId: String? = null,
            muted: Boolean = false,
            dockId: String? = null,
        ) {
            val intent = Intent(context, SolOfficialSkydiveService::class.java)
                .putExtra(EXTRA_TASK, task)
                .putExtra(DockSkydiveVoice.EXTRA, dockId)
                .putExtra(EXTRA_USE_VIRTUAL_SCREEN, true)
                .putExtra(EXTRA_MUTED, muted)
            if (!slotId.isNullOrBlank()) {
                intent.putExtra(EXTRA_SLOT_ID, slotId)
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            sessionSequence.incrementAndGet()
            val cur = active
            if (cur != null) {
                cur.end()
            } else if (_state.value.active || _state.value.connecting) {
                _state.value = SolOfficialSkydiveState(
                    active = false,
                    connecting = false,
                    voiceMode = _state.value.voiceMode,
                    muted = false,
                    statusText = "官方 Skydive 会话已结束",
                    lastError = null,
                )
                _voiceLevels.value = ZERO_LEVELS
                SolSkydiveWidget.refresh(context.applicationContext)
            }
            runCatching { context.stopService(Intent(context, SolOfficialSkydiveService::class.java)) }
        }

        /**
         * Safely stops the running Official Skydive session after a successful workspace switch so an
         * old peer never continues running under a new workspace badge. Automatically schedules a
         * clean reconnect on the EXACT bound Virtual Screen slot while preserving mute state when
         * voice mode, helper connection, mic permission, and display ownership are all ready;
         * otherwise stops the session cleanly so the user can restart manually.
         */
        fun handleWorkspaceSwitched(context: Context): Boolean {
            val current = active
            if (current == null) {
                if (_state.value.active || _state.value.connecting) stop(context)
                return false
            }
            val solApp = context.applicationContext as? ai.sol.next.SolNextApp
            val micGranted = androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.RECORD_AUDIO,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val canAutoReconnect = current.virtualScreenMode &&
                current.virtualTaskArg.isEmpty() &&
                solApp?.bgHelper?.connected?.value == true &&
                micGranted &&
                current.boundSlotId != null &&
                current.boundVd != null &&
                current.ownsDisplay()
            if (!canAutoReconnect) {
                stop(context)
                return false
            }
            return current.stopAndReconnectAfterWorkspaceSwitch()
        }

        fun setMuted(muted: Boolean) {
            active?.setMicrophoneMuted(muted)
        }

        /** Decides whether Official Skydive failure on a Virtual Screen should auto-fallback to Universal Skydive. */
        internal fun shouldFallbackToUniversal(
            virtualScreenMode: Boolean,
            everConnected: Boolean,
            timedOut: Boolean,
            accessDenied: Boolean,
            reason: String?,
            startupFailed: Boolean = false,
        ): Boolean {
            if (!virtualScreenMode || timedOut || reason == null) return false
            if (startupFailed || accessDenied || !everConnected) return true
            return reason.contains("握手失败") ||
                reason.contains("启动失败") ||
                reason.contains("连接超时") ||
                reason.contains("连接已断开") ||
                reason.contains("连接已关闭") ||
                reason.contains("暂无") ||
                reason.contains("已达上限") ||
                reason.contains("被拒绝")
        }

        /** Maps Official Skydive desktop key chords (`SolSkydiveCalls`) to canonical Virtual Display actions. */
        internal fun resolveVirtualKeyAction(rawKey: String): String {
            if (rawKey == " ") return "space"
            val trimmed = rawKey.trim()
            val low = trimmed.lowercase()
            return when {
                low == "clear" -> "clear"
                low == "ctrl+a" || low == "cmd+a" || low == "select_all" -> "select_all"
                low == "ctrl+c" || low == "cmd+c" || low == "copy" -> "copy"
                low == "ctrl+x" || low == "cmd+x" || low == "cut" -> "cut"
                low == "ctrl+v" || low == "cmd+v" || low == "paste" -> "paste"
                low == "back" || low == "esc" || low == "escape" || low == "browser_back" || low == "browserback" || low == "alt+left" -> "back"
                low == "home" || low == "spotlight" -> "home"
                low == "recents" || low == "app_switch" -> "recents"
                low == "enter" || low == "return" || low == "search" || low == "send" || low == "go" || low == "done" -> "enter"
                low == "backspace" -> "backspace"
                low == "delete" || low == "forward_delete" || low == "forwarddelete" ->
                    if (trimmed == "Delete" || low.startsWith("forward")) "forward_delete" else "backspace"
                low == "tab" -> "tab"
                low == "space" -> "space"
                low == "up" || low == "arrowup" -> "up"
                low == "down" || low == "arrowdown" -> "down"
                low == "left" || low == "arrowleft" -> "left"
                low == "right" || low == "arrowright" -> "right"
                else -> ""
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val timing by lazy {
        JSONObject(assets.open("skydive/timing.json").bufferedReader().use { it.readText() })
    }
    private val transport get() = timing.getJSONObject("transport")
    val handshakeMs: Int get() = transport.getInt("skydiveHandshakeMs")

    private val deadlineTask = Runnable { end("官方 Skydive 连接超时，请检查网络", startupFailed = true) }
    private var sessionId = 0L
    private var lastSessionActivityAtMs = 0L
    @Volatile private var lastMicActivityRefreshAtMs = 0L
    private val idleTimeoutTask = object : Runnable {
        override fun run() {
            if (active !== this@SolOfficialSkydiveService) return
            val remaining = SolOfficialSessionIdlePolicy.remainingMs(
                lastSessionActivityAtMs,
                SystemClock.elapsedRealtime(),
            )
            if (remaining > 0L) {
                main.postDelayed(this, remaining)
            } else {
                end("官方 Skydive 因 10 分钟无活动已自动结束", timedOut = true)
            }
        }
    }
    private val startedAtMs = SystemClock.elapsedRealtime()
    private val voiceBars = SolVoiceBars()

    private var ax: SolOsAccessibilityService? = null
    private lateinit var screen: Rect
    private var overlays: SolSkydiveOverlays? = null
    private var gesture: SolSkydiveGesture? = null
    private var peer: SolSkydivePeer? = null
    private var microphone: SolSessionMicrophone? = null
    private var target: TargetWindow? = null
    private var virtualScreenMode: Boolean = false
    private var virtualTaskArg: String = ""
    private var boundSlotId: String? = null
    private var peerReconnectAttempts = 0
    @Volatile private var observedWindow = ""
    @Volatile private var observedPackage = ""
    private var recoveryStatus: String? = null
    private var taskActionStarted = false
    @Volatile private var boundVd: ai.sol.next.bg.SolVirtualDisplay? = null
    private data class VirtualAim(val window: Long, val display: Int, val patch: ai.sol.next.bg.SkydivePointerPatch)
    @Volatile private var virtualAim: VirtualAim? = null
    private val vdDragLock = Any()
    private var vdDragId: Long = -1L
    private val vdDragPoints = ArrayList<Pair<Int, Int>>(16)
    private var vdDragStartedMs: Long = 0L
    private val serviceScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate,
    )
    private var takeoverWatchJob: kotlinx.coroutines.Job? = null
    @Volatile private var slotHumanTakenOver = false
    @Volatile private var everConnected = false
    private var serial = 0L
    private var w = 0
    private var h = 0
    private var frameCount = 0
    private var secondStart = 0L
    private var inSecond = 0
    private var peak = 0
    private var receiverRegistered = false

    internal val muted: Boolean? get() = microphone?.muted
    @Volatile var generation = -1L
        private set

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end("屏幕已锁定，官方 Skydive 会话结束")
    }
    private var dockTicket: String? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            end()
            stopSelf()
            return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Official Skydive Mode", NotificationManager.IMPORTANCE_LOW),
        )
        val stopPending = PendingIntent.getService(
            this,
            0,
            Intent(this, SolOfficialSkydiveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val note = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sol_next)
            .setContentTitle("codex go · 官方 Skydive 实时模式")
            .setContentText("点击此通知可立即停止屏幕共享与操控")
            .setContentIntent(stopPending)
            .setOngoing(true)
            .build()
        val task = intent?.getStringExtra(EXTRA_TASK)
        val useVirtualScreen = intent?.getBooleanExtra(EXTRA_USE_VIRTUAL_SCREEN, false) == true
        val requestedSlotId = intent?.getStringExtra(EXTRA_SLOT_ID)?.trim()?.takeIf { it.isNotEmpty() }
        val projection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_PROJECTION, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_PROJECTION)
        }
        val voice = task.isNullOrEmpty()
        val ticket = intent?.getStringExtra(DockSkydiveVoice.EXTRA)
        val initialMuted = ticket?.let(DockSkydiveVoice::initialMute)
            ?: (voice && intent?.getBooleanExtra(EXTRA_MUTED, false) == true)
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            when {
                useVirtualScreen && voice -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                useVirtualScreen && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
                useVirtualScreen -> 0
                else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    (if (voice) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
            }
        } else {
            if (useVirtualScreen) 0 else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }
        val foreground = runCatching {
            if (serviceType != 0) startForeground(NOTIFICATION_ID, note, serviceType)
            else startForeground(NOTIFICATION_ID, note)
        }.onFailure { runCatching { startForeground(NOTIFICATION_ID, note) } }

        if (active != null) return START_NOT_STICKY
        dockTicket = ticket
        if (!DockSkydiveVoice.attach(this, ticket, requestedSlotId) ||
            ticket != null && (!voice || !useVirtualScreen || foreground.isFailure)) {
            DockSkydiveVoice.released(this, "语音服务不可用，请返回应用后重试")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        // Stop Universal Skydive first so mic and virtual-screen HUD never collide.
        SolUniversalSkydiveService.stop(this)
        sessionId = sessionSequence.incrementAndGet()
        everConnected = false
        taskActionStarted = false
        recoveryStatus = null
        peerReconnectAttempts = 0
        lastSessionActivityAtMs = 0L
        lastMicActivityRefreshAtMs = 0L
        val solApp = application as? ai.sol.next.SolNextApp
        val access = SolOsAccessibilityService.instance
        if (useVirtualScreen) {
            if (solApp == null || task == null || !solApp.bgHelper.connected.value) {
                val failMsg = "请先连接无线调试以启用虚拟屏实时语音"
                DockSkydiveVoice.released(this, failMsg)
                _state.update {
                    it.copy(
                        active = false,
                        connecting = false,
                        muted = false,
                        statusText = failMsg,
                        lastError = failMsg,
                        activeSlotId = null,
                    )
                }
                main.post { Toast.makeText(applicationContext, "请先完成无线调试连接，即可在虚拟屏开启官方 Skydive", Toast.LENGTH_SHORT).show() }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            virtualScreenMode = true
            virtualTaskArg = task
            ax = access
        } else {
            if (access == null || task == null || projection == null) {
                val failMsg = "请先开启无障碍与录屏授权"
                _state.update {
                    it.copy(
                        active = false,
                        connecting = false,
                        muted = false,
                        statusText = failMsg,
                        lastError = failMsg,
                        activeSlotId = null,
                    )
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            virtualScreenMode = false
            ax = access
            access.dismissTransientEndPill()
        }

        microphone = if (voice) {
            SolSessionMicrophone(
                record = { enabled, applied -> peer?.setRecording(enabled, applied) },
                status = { msg ->
                    if (active === this) {
                        _state.update { it.copy(statusText = msg, muted = microphone?.muted == true) }
                    }
                },
            ).also { mic ->
                // Restore prior mute state BEFORE connecting or opening the replacement microphone.
                if (initialMuted) mic.mute(true)
            }
        } else {
            null
        }
        active = this
        _state.value = SolOfficialSkydiveState(
            active = true,
            connecting = true,
            voiceMode = voice,
            muted = initialMuted,
            statusText = when {
                virtualScreenMode && initialMuted -> "正在虚拟屏静音连接官方 Skydive…"
                virtualScreenMode -> "正在虚拟屏连接官方 Skydive…"
                initialMuted -> "正在静音连接官方 Skydive…"
                else -> "正在连接官方 Skydive…"
            },
            lastError = null,
            activeSlotId = requestedSlotId,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        }
        receiverRegistered = true

        if (virtualScreenMode && solApp != null) {
            serviceScope.launch {
                val bound = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        if (requestedSlotId != null) {
                            solApp.vscreenPool.existingSkydiveSlot(requestedSlotId)
                        } else {
                            solApp.vscreenPool.ensureSkydiveSlot("")
                        }
                    }.getOrNull()
                }
                if (active !== this@SolOfficialSkydiveService) return@launch
                if (ticket != null && !DockSkydiveVoice.bound(this@SolOfficialSkydiveService, ticket)) {
                    end("任务或对话已变化，已结束语音", allowUniversalFallback = false)
                    return@launch
                }
                if (bound == null || !solApp.vscreenPool.ownsSkydiveDisplay(bound.first, bound.second)) {
                    end(
                        reason = if (requestedSlotId != null) {
                            "原虚拟屏已不可用或已被接管，已停止自动重连"
                        } else {
                            "无法创建虚拟屏，请检查无线调试连接"
                        },
                        allowUniversalFallback = requestedSlotId == null,
                    )
                    return@launch
                }
                val (slotId, vd) = bound
                boundSlotId = slotId
                boundVd = vd
                _state.value = _state.value.copy(activeSlotId = slotId)
                slotHumanTakenOver = solApp.vscreenPool.isSlotHumanTakeover(slotId)
                startVirtualTakeoverWatcher(solApp, slotId, vd)
                solApp.vscreenPool.ensureSlotVisibleForSkydive(slotId)
                vd.boostPreview(3_000L)
                if (requestedSlotId == null) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        val topPkg = vd.topPackage().trim()
                        if (topPkg.isEmpty() || topPkg == "com.android.systemui" ||
                            vd.displayState.value != ai.sol.next.bg.SolVirtualDisplay.DisplayContentState.ACTIVE
                        ) {
                            vd.startComponent(SolSkydiveHomeActivity.COMPONENT_NAME)
                        }
                    }
                }
                if (active !== this@SolOfficialSkydiveService) return@launch
                if (!ownsDisplay()) {
                    end("虚拟屏已断开或由你接管", allowUniversalFallback = false)
                    return@launch
                }
                vd.requestImmediateFrame()
                screen = Rect(0, 0, vd.inputWidth.coerceAtLeast(360), vd.inputHeight.coerceAtLeast(640))
                generation = if (slotHumanTakenOver) -1L else ++serial
                observe()
                SolSkydiveWidget.refresh(this@SolOfficialSkydiveService)
                try {
                    peer = createVirtualPeer().also { it.start() }
                    main.postDelayed(deadlineTask, handshakeMs.toLong())
                } catch (_: Exception) {
                    end(
                        reason = "官方 Skydive 启动失败，请重试",
                        allowUniversalFallback = requestedSlotId == null,
                    )
                }
            }
            return START_NOT_STICKY
        }

        try {
            val accessNonNull = checkNotNull(ax)
            screen = readScreenBounds()
            overlays = SolSkydiveOverlays(accessNonNull, timing.getJSONObject("overlay").getLong("announcementMs"), connectingLabel = "正在连接官方 Skydive…")
            gesture = SolSkydiveGesture(accessNonNull, screen, overlays!!, timing.getJSONObject("input").getLong("skydiveHoldMs"))
            SolSkydiveWidget.refresh(this)
            accessNonNull.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            peer = SolSkydivePeer(this, task, projection, captureSize()).also { it.start() }
            main.postDelayed(deadlineTask, handshakeMs.toLong())
        } catch (_: Exception) {
            end("无法启动屏幕共享，请检查无障碍与录屏权限")
        }
        return START_NOT_STICKY
    }

    private fun readScreenBounds(): Rect {
        if (virtualScreenMode) {
            val vd = boundVd
            if (vd != null) return Rect(0, 0, vd.inputWidth.coerceAtLeast(360), vd.inputHeight.coerceAtLeast(640))
        }
        val wm = (ax ?: this).getSystemService(WindowManager::class.java)!!
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Rect(wm.maximumWindowMetrics.bounds)
        } else {
            val dm = (ax ?: this).resources.displayMetrics
            Rect(0, 0, dm.widthPixels, dm.heightPixels)
        }
    }

    /** Observes Virtual Screen manual touch takeover so Official Skydive yields instantaneously like Joyride. */
    private fun startVirtualTakeoverWatcher(
        solApp: ai.sol.next.SolNextApp,
        slotId: String,
        vd: ai.sol.next.bg.SolVirtualDisplay,
    ) {
        takeoverWatchJob?.cancel()
        takeoverWatchJob = serviceScope.launch {
            var prev = solApp.vscreenPool.isSlotHumanTakeover(slotId)
            slotHumanTakenOver = prev
            solApp.vscreenPool.snapshot.collect { snap ->
                if (active !== this@SolOfficialSkydiveService) return@collect
                val taken = snap.slots.firstOrNull { it.id == slotId }?.humanTakeover == true
                if (taken != prev) {
                    prev = taken
                    slotHumanTakenOver = taken
                    if (taken) {
                        generation = -1L
                        synchronized(vdDragLock) {
                            vdDragId = -1L
                            vdDragPoints.clear()
                        }
                        peer?.interrupt()
                        ai.sol.next.bg.SkydiveVirtualHud.emitStatus(vd.displayId, "用户接管中")
                        _state.update { it.copy(statusText = "你已接管虚拟屏 · 操作完点「交回」恢复官方 Skydive") }
                    } else {
                        generation = ++serial
                        ai.sol.next.bg.SkydiveVirtualHud.emitStatus(vd.displayId, "AI 已恢复控制")
                        _state.update { it.copy(statusText = "官方 Skydive 已恢复控制") }
                    }
                }
            }
        }
    }

    private fun captureSize(): Pair<Int, Int> = SolSkydiveVideo.captureSize(screen.width(), screen.height())

    private fun createVirtualPeer(): SolSkydivePeer = SolSkydivePeer(
        owner = this,
        task = virtualTaskArg,
        permission = null,
        size = captureSize(),
        virtualFrameSupplier = {
            val liveVd = boundVd
            if (liveVd != null && liveVd.aliveCached) {
                val liveW = liveVd.inputWidth.coerceAtLeast(360)
                val liveH = liveVd.inputHeight.coerceAtLeast(640)
                if (liveW != screen.width() || liveH != screen.height()) main.post { observe() }
                liveVd.latestFullBitmapCopy() ?: liveVd.latestPreviewBitmapCopy()
            } else null
        },
        virtualFrameSeqSupplier = {
            val liveVd = boundVd
            if (liveVd != null && liveVd.aliveCached) liveVd.frameSequence.value else 0L
        },
        virtualKeepAliveBoost = {
            val liveVd = boundVd
            if (liveVd != null && liveVd.aliveCached) liveVd.boostPreview(2_000L)
        },
    )

    internal fun onPeerRecovering(source: SolSkydivePeer, recovering: Boolean) {
        if (active !== this || peer !== source) return
        if (recovering) {
            if (recoveryStatus == null) recoveryStatus = _state.value.statusText
            if (!slotHumanTakenOver) _state.update { it.copy(connecting = true, statusText = "网络波动，正在恢复连接…") }
        } else {
            val previous = recoveryStatus ?: return
            recoveryStatus = null
            _state.update {
                it.copy(connecting = !everConnected, statusText = when {
                    slotHumanTakenOver -> it.statusText
                    microphone?.muted == true -> "已静音（画面共享仍在进行）"
                    it.voiceMode && everConnected -> "官方 Skydive 语音实时监听中"
                    else -> previous
                })
            }
        }
    }

    private fun ownsDisplay(): Boolean {
        val vd = boundVd ?: return false
        val id = boundSlotId ?: return false
        if (dockTicket?.let { DockSkydiveVoice.bound(this, it) } == false) return false
        return !slotHumanTakenOver && (application as? ai.sol.next.SolNextApp)?.vscreenPool?.ownsSkydiveDisplay(id, vd) == true
    }

    internal fun reconnectVirtualPeer(failedPeer: SolSkydivePeer, state: String): Boolean {
        if (active !== this || peer !== failedPeer || taskActionStarted) return false
        val vd = boundVd ?: return false
        if (!SolPeerConnectionRecovery.canAttemptReconnect(
                state = state,
                reconnectAttempted = peerReconnectAttempts >= 1,
                virtualScreen = virtualScreenMode,
                slotAlive = ownsDisplay(),
                humanTakenOver = slotHumanTakenOver,
            )
        ) return false
        peerReconnectAttempts++
        generation = ++serial
        synchronized(vdDragLock) {
            vdDragId = -1L
            vdDragPoints.clear()
        }
        recoveryStatus = null
        _state.update { it.copy(connecting = true, statusText = "网络波动，正在重连官方 Skydive…") }
        val replacement = createVirtualPeer()
        peer = replacement
        main.removeCallbacks(deadlineTask)
        main.postDelayed(deadlineTask, handshakeMs.toLong())
        failedPeer.release {
            if (active !== this || peer !== replacement) return@release
            if (!ownsDisplay()) return@release end("虚拟屏已断开或由你接管")
            vd.requestImmediateFrame()
            replacement.start()
        }
        return true
    }

    fun connected(voice: Boolean) {
        if (active !== this) return
        everConnected = true
        recoveryStatus = null
        main.removeCallbacks(deadlineTask)
        noteSessionActivity()
        if (virtualScreenMode) {
            peer?.sendVirtualPhonePrimer()
        }
        overlays?.connected(voice)
        if (voice) {
            microphone?.connect()
        } else {
            _state.update { it.copy(connecting = false, statusText = "官方 Skydive 正在执行任务") }
        }
        _state.update { it.copy(connecting = false) }
        observe()
        Log.i("SolSkydive", "Official Skydive connected in ${SystemClock.elapsedRealtime() - startedAtMs} ms")
    }

    private var lastSpectrumZero = true
    private var lastVoiceLevelEmitMs = 0L

    fun onVoiceSpectrumBands(bands: DoubleArray) {
        if (active !== this) return
        if (SolOfficialSessionIdlePolicy.hasMicActivity(bands)) {
            val elapsed = SystemClock.elapsedRealtime()
            if (elapsed - lastMicActivityRefreshAtMs >= 1_000L) {
                lastMicActivityRefreshAtMs = elapsed
                noteSessionActivity()
            }
        }
        val now = SystemClock.uptimeMillis()
        voiceBars.level(bands, now)
        voiceBars.advance(now)
        val isZero = voiceBars.heights.all { it <= 0.005f }
        if (isZero && lastSpectrumZero) return
        if (!isZero && !lastSpectrumZero && (now - lastVoiceLevelEmitMs) < 33L) return
        lastSpectrumZero = isZero
        lastVoiceLevelEmitMs = now
        _voiceLevels.value = if (isZero) ZERO_LEVELS else voiceBars.heights.toList()
    }

    fun setMicrophoneMuted(value: Boolean) {
        if (active === this) {
            noteSessionActivity()
            microphone?.mute(value)
            _state.update { it.copy(muted = value) }
            if (value) {
                lastSpectrumZero = true
                _voiceLevels.value = ZERO_LEVELS
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    private fun resolveTarget(): TargetWindow? {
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
            if (focused.type != AccessibilityWindowInfo.TYPE_APPLICATION && root == null) return null
            val keyboardOnlyBinding = if (root == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val bound = access.currentImeBinding()
                val ime = access.inputMethod
                val info = ime?.currentInputEditorInfo
                if (bound != null && focused.isActive && ime != null && ime.currentInputStarted &&
                    ime.currentInputConnection != null && info != null &&
                    bound.matches(focused.id, info.packageName, info.inputType)
                ) bound else null
            } else {
                null
            }
            val pkg = root?.packageName?.toString() ?: keyboardOnlyBinding?.packageName ?: return null
            if (!SolSkydiveNavigationGuard.isNavigationAllowed(focused.type, pkg, packageName, root)) return null
            val field = runCatching { root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            val hasEditable = try {
                if (field != null && (field.isPassword || SolA11yImeInjector.isSensitiveInputType(field.inputType))) {
                    return null
                }
                field?.isEditable == true
            } finally {
                runCatching { field?.recycle() }
            }
            val kbWin = all.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }?.id
            return TargetWindow(focused.id, pkg, kbWin, hasEditable, keyboardOnlyBinding)
        } finally {
            runCatching { root?.recycle() }
        }
    }

    fun observe() {
        if (active !== this) return
        if (virtualScreenMode) {
            val vd = boundVd
            if (vd == null || !vd.aliveCached || slotHumanTakenOver) {
                generation = -1L
                return
            }
            if (!::screen.isInitialized) return
            val bounds = readScreenBounds()
            val currentWindow = (application as? ai.sol.next.SolNextApp)?.skydiveCore?.quickWindowSig(vd.displayId).orEmpty()
            val currentPackage = SolOsAccessibilityService.foregroundPackageForDisplay(vd.displayId)
            val stale = (observedWindow.isNotEmpty() && currentWindow.isNotEmpty() && observedWindow != currentWindow) ||
                (observedPackage.isNotEmpty() && currentPackage.isNotEmpty() && observedPackage != currentPackage)
            if (currentWindow.isNotEmpty()) observedWindow = currentWindow
            if (currentPackage.isNotEmpty()) observedPackage = currentPackage
            if (stale || bounds != screen) {
                generation = ++serial
                peer?.interrupt()
                vd.requestImmediateFrame()
            }
            if (bounds != screen) {
                screen.set(bounds)
                w = 0
                h = 0
                peer?.resize(captureSize())
            }
            if (generation < 0L) generation = ++serial
            return
        }
        val bounds = readScreenBounds()
        val resized = bounds != screen
        val next = resolveTarget()
        if (!resized && target == next) return
        if (resized) {
            screen.set(bounds)
            w = 0
            h = 0
            peer?.resize(captureSize())
        }
        overlays?.targetChanged(next != null)
        target = next
        interruptInput()
    }

    fun interruptInput() {
        if (virtualScreenMode) return
        generation = if (target == null) -1L else ++serial
        gesture?.cancel()
        peer?.interrupt()
    }

    fun frame(epoch: Long, stamp: Long, width: Int, height: Int): Boolean {
        if (active !== this || epoch != generation || epoch < 0L) return false
        val expected = captureSize()
        if (width != expected.first || height != expected.second) return false
        w = width
        h = height
        frameCount++
        if (secondStart == 0L || stamp - secondStart >= 1000L) {
            secondStart = stamp
            inSecond = 0
        }
        inSecond++
        if (inSecond > peak) peak = inSecond
        return true
    }

    fun dispatch(method: String, params: JSONObject, done: (Boolean) -> Unit) {
        if (active !== this) return done(false)
        if (method != "cancel_drag" && params.has("input_window") && params.optLong("input_window", -1L) != generation) {
            boundVd?.requestImmediateFrame()
            return done(false)
        }
        noteSessionActivity()
        if (virtualScreenMode) {
            dispatchOnVirtualDisplay(method, params, done)
            return
        }
        val access = ax ?: return done(false)
        if (method == "announce" || method == "skydive_label") {
            return done(overlays?.announce(params.optString("text")) == true)
        }
        if (method == "ink" || method == "skydive_ink") {
            return done(overlays?.draw(params, w, h) == true)
        }
        if (method == "cancel_drag") {
            gesture?.cancel(params.optLong("gesture_id").takeIf { it > 0L })
            return done(true)
        }
        if (method == "home") return done(access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
        if (method == "back") return done(access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
        if (method == "recents") return done(access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS))
        if (method == "spotlight") {
            overlays?.dismissGreeting()
            val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
            val launcherPkg = home?.activityInfo?.packageName
            val opened = if (launcherPkg != null) {
                runCatching {
                    access.startActivity(Intent(Intent.ACTION_ALL_APPS).setPackage(launcherPkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                }.getOrDefault(false)
            } else false
            return done(opened || access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
        }

        val cur = resolveTarget()
        if (cur == null || cur.id != target?.id) {
            observe()
            return done(false)
        }
        if (method == "type_text" || method == "press_key") overlays?.dismissGreeting()
        when (method) {
            "click", "drag", "skydive_cursor" -> {
                val g = gesture ?: return done(false)
                g.apply(method, params, w, h, done)
            }
            "type_text", "press_key" -> {
                if (method == "press_key") {
                    when (params.optString("key").lowercase()) {
                        "back", "esc", "escape", "browser_back", "browserback", "alt+left" ->
                            return done(access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
                        "spotlight" -> {
                            val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
                            val launcherPkg = home?.activityInfo?.packageName
                            val opened = if (launcherPkg != null) {
                                runCatching {
                                    access.startActivity(Intent(Intent.ACTION_ALL_APPS).setPackage(launcherPkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    true
                                }.getOrDefault(false)
                            } else false
                            return done(opened || access.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
                        }
                    }
                }
                if (method == "type_text") {
                    val text = params.optString("text")
                    val inputEpoch = generation
                    serviceScope.launch {
                        val result = runCatching {
                            fun read(): String? {
                                if (active !== this@SolOfficialSkydiveService || inputEpoch != generation || resolveTarget()?.id != cur.id) return null
                                return access.readFocusedInputReadback(0, expectedPackage = cur.packageName)
                                    .takeIf { it.available && it.isEditable && !it.isPassword }?.text
                            }
                            val original = read() ?: return@runCatching false
                            val focused = access.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                            val expected = try {
                                if (focused == null || focused.windowId != cur.id || focused.isPassword) return@runCatching false
                                val start = minOf(focused.textSelectionStart, focused.textSelectionEnd)
                                val end = maxOf(focused.textSelectionStart, focused.textSelectionEnd)
                                if (start >= 0 && end <= original.length) original.replaceRange(start, end, text) else original + text
                            } finally {
                                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                                    @Suppress("DEPRECATION")
                                    focused?.recycle()
                                }
                            }
                            ai.sol.next.bg.SkydiveActionPolicy.verifyText(expected, clear = true, read = ::read,
                                signals = ai.sol.next.bg.SkydiveReadback.mainWindow(cur.packageName)) { method, prior, value ->
                                if (prior != original) false else when (method) {
                                    ai.sol.next.bg.SkydiveActionPolicy.Write.SET_TEXT -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                        SolA11yImeInjector.applySkydiveEdit(access, cur.id, cur.keyboardOnlyBinding, params, text)
                                    ai.sol.next.bg.SkydiveActionPolicy.Write.PASTE -> access.performClipboardPasteOnDisplay(0, value, clearFirst = true)
                                    ai.sol.next.bg.SkydiveActionPolicy.Write.IME -> false
                                    ai.sol.next.bg.SkydiveActionPolicy.Write.INJECT -> Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU &&
                                        access.performTypeTextOnDisplay(0, value, clearFirst = true)
                                }
                            }.changed
                        }.getOrDefault(false)
                        if (!result) params.put("action_diagnostic", "type_text_readback_failed")
                        done(result)
                    }
                } else {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return done(false)
                    done(SolA11yImeInjector.applySkydiveEdit(access, cur.id, cur.keyboardOnlyBinding, params, null))
                }
            }
            else -> done(false)
        }
    }

    internal fun onPeerDataActivity() {
        noteSessionActivity()
    }

    private fun noteSessionActivity() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { noteSessionActivity() }
            return
        }
        if (active !== this) return
        val startTimer = lastSessionActivityAtMs == 0L
        lastSessionActivityAtMs = SystemClock.elapsedRealtime()
        if (startTimer && dockTicket == null) main.postDelayed(idleTimeoutTask, SolOfficialSessionIdlePolicy.IDLE_TIMEOUT_MS)
    }

    private fun dispatchOnVirtualDisplay(method: String, params: JSONObject, done: (Boolean) -> Unit) {
        val vd = boundVd
        val solAppCheck = application as? ai.sol.next.SolNextApp
        val slotIdCheck = boundSlotId
        val takenOver = slotHumanTakenOver || (slotIdCheck != null && solAppCheck?.vscreenPool?.isSlotHumanTakeover(slotIdCheck) == true)
        if (vd == null || !vd.aliveCached || vd.isSecureProtected || takenOver) {
            done(false)
            return
        }
        val epoch = params.optLong("input_window", generation)
        val expectedWindow = observedWindow
        val expectedPackage = observedPackage
        if (method != "cancel_drag" && (epoch < 0L || epoch != generation)) {
            vd.requestImmediateFrame()
            return done(false)
        }
        val (capW, capH) = captureSize()
        val pw = if (w > 1) w else capW.coerceAtLeast(2)
        val ph = if (h > 1) h else capH.coerceAtLeast(2)
        val maxX = (pw - 1).coerceAtLeast(1).toDouble()
        val maxY = (ph - 1).coerceAtLeast(1).toDouble()
        fun toNx(raw: Double): Int = ((raw / maxX) * 999.0).toInt().coerceIn(0, 999)
        fun toNy(raw: Double): Int = ((raw / maxY) * 999.0).toInt().coerceIn(0, 999)

        if (method == "announce" || method == "skydive_label") {
            val txt = params.optString("text").trim()
            if (txt.isNotEmpty()) {
                _state.update { it.copy(statusText = txt) }
                ai.sol.next.bg.SkydiveVirtualHud.emitStatus(vd.displayId, txt)
                boundSlotId?.let { id ->
                    (application as? ai.sol.next.SolNextApp)?.vscreenPool?.updateSkydiveSlotProgress(id, txt)
                }
            }
            return done(true)
        }
        if (method == "ink" || method == "skydive_ink") {
            if (params.optBoolean("clear", false)) {
                ai.sol.next.bg.SkydiveVirtualHud.clear(vd.displayId)
                return done(true)
            }
            val tint = ai.sol.next.os.SolScreenInkOverlay.parseInkColor(
                params.optString("color", "red"),
            ).toLong() and 0xFFFFFFFFL
            val label = params.optString("text").trim()
            val xyArr = params.optJSONArray("xy")
            if (xyArr != null && xyArr.length() >= 2 && xyArr.length() % 2 == 0) {
                val normPts = FloatArray(xyArr.length()) { idx ->
                    val raw = xyArr.optDouble(idx, 0.0)
                    if (idx % 2 == 0) toNx(raw).toFloat() else toNy(raw).toFloat()
                }
                ai.sol.next.bg.SkydiveVirtualHud.emitPolyline(
                    displayId = vd.displayId,
                    normalizedPoints = normPts,
                    colorArgb = tint,
                    label = label,
                )
            } else {
                val x = toNx(params.optDouble("x", pw * 0.5)).toFloat()
                val y = toNy(params.optDouble("y", ph * 0.5)).toFloat()
                ai.sol.next.bg.SkydiveVirtualHud.emitHighlight(
                    displayId = vd.displayId,
                    nx1 = (x - 45f).coerceAtLeast(0f),
                    ny1 = (y - 30f).coerceAtLeast(0f),
                    nx2 = (x + 45f).coerceAtMost(999f),
                    ny2 = (y + 30f).coerceAtMost(999f),
                    label = label,
                    style = "circle",
                    colorArgb = tint,
                )
            }
            vd.boostPreview(2_400L)
            return done(true)
        }
        if (method == "cancel_drag") {
            synchronized(vdDragLock) {
                vdDragId = -1L
                vdDragPoints.clear()
            }
            return done(true)
        }

        // A replacement connection must never submit a partially executed text task again.
        if (virtualTaskArg.isNotEmpty() && method != "skydive_cursor") taskActionStarted = true
        serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val solApp = application as? ai.sol.next.SolNextApp
            val dispatch = coroutineContext[kotlinx.coroutines.Job]
            fun canAct() = dispatch?.isActive == true && active === this@SolOfficialSkydiveService &&
                boundVd === vd && boundSlotId == slotIdCheck && generation == epoch && ownsDisplay()
            var diagnostic = ""
            fun verified(outcome: ai.sol.next.bg.SkydiveActionOutcome): Boolean {
                if (!outcome.changed) diagnostic = outcome.mode
                return outcome.changed
            }
            val ok = runCatching {
                val core = solApp?.skydiveCore ?: return@runCatching false
                if (!canAct() || (expectedWindow.isNotEmpty() && core.quickWindowSig(vd.displayId) != expectedWindow) ||
                    (expectedPackage.isNotEmpty() && vd.topPackage().trim() != expectedPackage)
                ) {
                    diagnostic = "stale_screen"
                    return@runCatching false
                }
                vd.boostPreview(3_000L)
                when (method) {
                    "home" -> vd.startComponent(SolSkydiveHomeActivity.COMPONENT_NAME) ||
                        vd.injectKey(android.view.KeyEvent.KEYCODE_HOME)
                    "back" -> vd.injectKey(android.view.KeyEvent.KEYCODE_BACK)
                    "recents" -> vd.injectKey(android.view.KeyEvent.KEYCODE_APP_SWITCH)
                    "spotlight" -> vd.startComponent(SolSkydiveHomeActivity.COMPONENT_NAME) ||
                        vd.injectKey(android.view.KeyEvent.KEYCODE_HOME)
                    "skydive_cursor" -> {
                        val nx = toNx(params.optDouble("x", pw * 0.5))
                        val ny = toNy(params.optDouble("y", ph * 0.5))
                        // Inspect the unannotated staging surface before drawing the pointer.
                        val patch = vd.pointerPatch(nx, ny)
                        if (!canAct()) return@runCatching false
                        virtualAim = patch?.let { VirtualAim(epoch, vd.displayId, it) }
                        ai.sol.next.bg.SkydiveVirtualHud.emitPointer(vd.displayId, nx.toFloat(), ny.toFloat(), holdMs = 1_800L)
                        true
                    }
                    "click" -> {
                        val rawNx = toNx(params.optDouble("x", pw * 0.5))
                        val rawNy = toNy(params.optDouble("y", ph * 0.5))
                        val (nx, ny) = ai.sol.next.bg.SolTapSnap.snapNormalizedOnDisplay(
                            displayId = vd.displayId,
                            nx = rawNx,
                            ny = rawNy,
                            inputWidth = vd.inputWidth,
                            inputHeight = vd.inputHeight,
                        )
                        // Recheck the original visual point even if the accessibility tree
                        // now suggests a different snap destination. Never retarget on drift.
                        val aim = virtualAim
                        if (aim != null && aim.window == epoch && aim.display == vd.displayId &&
                            aim.patch.changed(vd.pointerPatch(rawNx, rawNy))) {
                            diagnostic = "pointer_target_changed"
                            return@runCatching false
                        }
                        val isLong = params.optString("mouse_button").equals("right", ignoreCase = true) ||
                            params.optString("button").equals("right", ignoreCase = true)
                        val clicks = params.optInt("clicks", 1).coerceIn(1, 3)
                        verified(core.performVerifiedTap(vd, nx, ny, longPress = isLong, clicks = clicks,
                            label = if (isLong) "长按" else if (clicks >= 2) "双击" else "点击", canAct = ::canAct))
                    }
                    "drag" -> {
                        virtualAim = null
                        val phase = params.optString("phase").trim().lowercase()
                        val gid = params.optLong("gesture_id", -1L)
                        when (phase) {
                            "down" -> {
                                val nx = toNx(params.optDouble("x", params.optDouble("from_x", pw * 0.5)))
                                val ny = toNy(params.optDouble("y", params.optDouble("from_y", ph * 0.5)))
                                synchronized(vdDragLock) {
                                    vdDragId = gid
                                    vdDragPoints.clear()
                                    vdDragPoints += (nx to ny)
                                    vdDragStartedMs = SystemClock.uptimeMillis()
                                }
                                ai.sol.next.bg.SkydiveVirtualHud.emitPointer(vd.displayId, nx.toFloat(), ny.toFloat(), holdMs = 1_800L)
                                true
                            }
                            "move" -> {
                                val nx = toNx(params.optDouble("x", pw * 0.5))
                                val ny = toNy(params.optDouble("y", ph * 0.5))
                                val accepted = synchronized(vdDragLock) {
                                    if (gid > 0L && vdDragId == gid && vdDragPoints.size < 32) {
                                        val last = vdDragPoints.lastOrNull()
                                        if (last == null || last.first != nx || last.second != ny) {
                                            vdDragPoints += (nx to ny)
                                        }
                                        true
                                    } else false
                                }
                                if (accepted) {
                                    ai.sol.next.bg.SkydiveVirtualHud.emitPointer(vd.displayId, nx.toFloat(), ny.toFloat(), holdMs = 1_400L)
                                }
                                accepted
                            }
                            "up" -> {
                                val nx = toNx(params.optDouble("x", pw * 0.5))
                                val ny = toNy(params.optDouble("y", ph * 0.5))
                                val (pts, dur) = synchronized(vdDragLock) {
                                    if (gid > 0L && vdDragId == gid) {
                                        val last = vdDragPoints.lastOrNull()
                                        if (last == null || last.first != nx || last.second != ny) {
                                            vdDragPoints += (nx to ny)
                                        }
                                        val copy = ArrayList(vdDragPoints)
                                        val elapsed = (SystemClock.uptimeMillis() - vdDragStartedMs).coerceIn(180L, 1_600L)
                                        vdDragId = -1L
                                        vdDragPoints.clear()
                                        copy to elapsed
                                    } else {
                                        emptyList<Pair<Int, Int>>() to 280L
                                    }
                                }
                                when {
                                    pts.size >= 3 -> {
                                        val flat = FloatArray(pts.size * 2) { i ->
                                            val p = pts[i / 2]
                                            if (i % 2 == 0) p.first.toFloat() else p.second.toFloat()
                                        }
                                        ai.sol.next.bg.SkydiveVirtualHud.emitPolyline(vd.displayId, flat, colorArgb = 0xFF5A8CFFL, label = "拖动", durationMs = maxOf(1_400L, dur + 800L))
                                        verified(core.performVerifiedSwipe(vd, pts.first().first, pts.first().second,
                                            pts.last().first, pts.last().second, dur, path = pts, canAct = ::canAct))
                                    }
                                    pts.size == 2 -> {
                                        val precDur = ai.sol.next.bg.SolAntiFlingSwipe.computeDurationMs(pts[0].first, pts[0].second, pts[1].first, pts[1].second, dur)
                                        ai.sol.next.bg.SkydiveVirtualHud.emitSwipe(vd.displayId, pts[0].first.toFloat(), pts[0].second.toFloat(), pts[1].first.toFloat(), pts[1].second.toFloat(), precDur, "滑动")
                                        verified(core.performVerifiedSwipe(vd, pts[0].first, pts[0].second, pts[1].first, pts[1].second, dur, canAct = ::canAct))
                                    }
                                    else -> false
                                }
                            }
                            else -> {
                                val x1 = toNx(params.optDouble("from_x", params.optDouble("x", pw * 0.5)))
                                val y1 = toNy(params.optDouble("from_y", params.optDouble("y", ph * 0.5)))
                                val x2 = toNx(params.optDouble("to_x", x1.toDouble()))
                                val y2 = toNy(params.optDouble("to_y", y1.toDouble()))
                                val precDur = ai.sol.next.bg.SolAntiFlingSwipe.computeDurationMs(x1, y1, x2, y2, 280L)
                                ai.sol.next.bg.SkydiveVirtualHud.emitSwipe(vd.displayId, x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), precDur, "滑动")
                                verified(core.performVerifiedSwipe(vd, x1, y1, x2, y2, canAct = ::canAct))
                            }
                        }
                    }
                    "type_text" -> {
                        val txt = params.optString("text")
                        val clearFirst = params.optBoolean("replace", params.optBoolean("clear", false))
                        if (txt.isNotEmpty()) {
                            ai.sol.next.bg.SkydiveVirtualHud.emitType(vd.displayId, -1f, -1f, txt)
                            val typed = verified(core.performVerifiedText(vd, txt, clearFirst, ::canAct))
                            if (typed && params.optBoolean("submit", false)) {
                                canAct() && performVirtualImeEnterOrKey(vd)
                            } else typed
                        } else false
                    }
                    "press_key" -> {
                        val action = resolveVirtualKeyAction(params.optString("key"))
                        when (action) {
                            "clear" -> vd.clearFocusedText()
                            "select_all", "copy", "cut", "paste" -> performVirtualEditorAction(vd.displayId, action)
                            "enter" -> performVirtualImeEnterOrKey(vd)
                            "back" -> vd.injectKey(android.view.KeyEvent.KEYCODE_BACK)
                            "home" -> vd.startComponent(SolSkydiveHomeActivity.COMPONENT_NAME) ||
                                vd.injectKey(android.view.KeyEvent.KEYCODE_HOME)
                            "recents" -> vd.injectKey(android.view.KeyEvent.KEYCODE_APP_SWITCH)
                            "backspace" -> vd.injectKey(android.view.KeyEvent.KEYCODE_DEL)
                            "forward_delete" -> vd.injectKey(android.view.KeyEvent.KEYCODE_FORWARD_DEL)
                            "tab" -> vd.injectKey(android.view.KeyEvent.KEYCODE_TAB)
                            "space" -> vd.injectKey(android.view.KeyEvent.KEYCODE_SPACE)
                            "up" -> vd.injectKey(android.view.KeyEvent.KEYCODE_DPAD_UP)
                            "down" -> vd.injectKey(android.view.KeyEvent.KEYCODE_DPAD_DOWN)
                            "left" -> vd.injectKey(android.view.KeyEvent.KEYCODE_DPAD_LEFT)
                            "right" -> vd.injectKey(android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
                            else -> false
                        }
                    }
                    else -> false
                }
            }.getOrDefault(false)
            runCatching {
                solApp?.bgHelper?.runShellCommand("${ai.sol.next.bg.SolBgShellService.INTERNAL_FOCUS_DISPLAY0_IF_SAFE_CMD_PREFIX}${vd.displayId}")
            }
            if (!ok && vd.aliveCached) {
                vd.requestImmediateFrame()
                if (diagnostic.isNotEmpty()) params.put("action_diagnostic", diagnostic)
            }
            main.post {
                if (!ok && active === this@SolOfficialSkydiveService && !slotHumanTakenOver) {
                    observe()
                    _state.update { it.copy(statusText = if (diagnostic == "no_ui_change") "页面没有变化，正在重新确认…" else "页面已更新，正在重新确认…") }
                }
                done(ok)
            }
        }
    }

    private fun performVirtualEditorAction(displayId: Int, action: String): Boolean {
        val access = SolOsAccessibilityService.instance ?: return false
        val root = access.rootOnDisplay(displayId) ?: return false
        val focused = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        return try {
            when (action) {
                "select_all" -> {
                    val len = focused?.text?.length ?: 0
                    if (focused != null && len > 0) {
                        val b = android.os.Bundle().apply {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
                        }
                        focused.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, b)
                    } else false
                }
                "copy" -> focused?.performAction(AccessibilityNodeInfo.ACTION_COPY) == true
                "cut" -> focused?.performAction(AccessibilityNodeInfo.ACTION_CUT) == true
                "paste" -> focused?.performAction(AccessibilityNodeInfo.ACTION_PASTE) == true
                else -> false
            }
        } catch (_: Throwable) {
            false
        } finally {
            if (focused != null && focused !== root && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                runCatching { focused.recycle() }
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
            }
        }
    }

    private fun performVirtualImeEnterOrKey(vd: ai.sol.next.bg.SolVirtualDisplay): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val access = SolOsAccessibilityService.instance
            val root = access?.rootOnDisplay(vd.displayId)
            if (root != null) {
                val focused = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
                val imeOk = try {
                    focused?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) == true
                } catch (_: Throwable) {
                    false
                } finally {
                    if (focused != null && focused !== root && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        @Suppress("DEPRECATION")
                        runCatching { focused.recycle() }
                    }
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        @Suppress("DEPRECATION")
                        runCatching { root.recycle() }
                    }
                }
                if (imeOk) return true
            }
        }
        return vd.injectKey(android.view.KeyEvent.KEYCODE_ENTER)
    }

    private fun stopAndReconnectAfterWorkspaceSwitch(): Boolean {
        if (active !== this) return false
        if (dockTicket != null) {
            end("工作区已变更，请重新开启语音", allowUniversalFallback = false)
            return false
        }
        val wasMuted = microphone?.muted ?: _state.value.muted
        val boundDisplaySlotId = boundSlotId
        val boundDisplay = boundVd
        if (boundDisplaySlotId == null || boundDisplay == null || !ownsDisplay()) {
            end("工作区已切换，原虚拟屏已不可用，请重新启动 Skydive", allowUniversalFallback = false)
            return false
        }
        val restartSeq = sessionSequence.incrementAndGet()
        active = null
        main.removeCallbacksAndMessages(null)
        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            receiverRegistered = false
        }
        generation = -1L
        boundVd = null
        boundSlotId = null
        takeoverWatchJob?.cancel()
        runCatching { serviceScope.cancel() }
        gesture?.cancel()
        val retiringPeer = peer
        peer = null
        overlays?.close()
        overlays = null
        SolSkydiveWidget.refresh(this)
        _state.value = SolOfficialSkydiveState(
            active = false,
            connecting = true,
            voiceMode = true,
            muted = wasMuted,
            statusText = if (wasMuted) {
                "工作区已切换，正在静音重连官方 Skydive…"
            } else {
                "工作区已切换，正在重连官方 Skydive…"
            },
            lastError = null,
            activeSlotId = boundDisplaySlotId,
        )
        lastSpectrumZero = true
        _voiceLevels.value = ZERO_LEVELS
        val appCtx = applicationContext
        val solApp = appCtx as? ai.sol.next.SolNextApp
        val uiMain = Handler(Looper.getMainLooper())
        val reconnectDispatched = java.util.concurrent.atomic.AtomicBoolean(false)
        fun failReconnect(failMsg: String) {
            if (sessionSequence.get() == restartSeq && active == null) {
                _state.value = SolOfficialSkydiveState(
                    active = false,
                    connecting = false,
                    voiceMode = true,
                    muted = false,
                    statusText = failMsg,
                    lastError = failMsg,
                    activeSlotId = null,
                )
                _voiceLevels.value = ZERO_LEVELS
                SolSkydiveWidget.refresh(appCtx)
                Toast.makeText(appCtx, failMsg, Toast.LENGTH_LONG).show()
            }
        }
        val reconnect = {
            if (reconnectDispatched.compareAndSet(false, true) &&
                sessionSequence.get() == restartSeq &&
                active == null
            ) {
                val exactDisplayStillEligible = solApp?.bgHelper?.connected?.value == true &&
                    solApp.vscreenPool.ownsSkydiveDisplay(boundDisplaySlotId, boundDisplay)
                if (!exactDisplayStillEligible) {
                    failReconnect("原虚拟屏已断开或已被接管，已停止自动重连")
                } else {
                    val launched = runCatching {
                        startOnVirtualScreen(
                            context = appCtx,
                            task = "",
                            slotId = boundDisplaySlotId,
                            muted = wasMuted,
                        )
                    }
                    if (launched.isFailure) {
                        failReconnect("工作区切换后重连官方 Skydive 失败，请手动重新启动")
                    }
                }
            }
        }
        if (retiringPeer == null) {
            uiMain.post { reconnect() }
        } else {
            // Watchdog ensures an already-closed peer can never leave UI stuck in connecting = true.
            uiMain.postDelayed({ reconnect() }, 3_500L)
            retiringPeer.release { reconnect() }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        return true
    }

    fun end(
        reason: String? = null,
        accessDenied: Boolean = false,
        timedOut: Boolean = false,
        allowUniversalFallback: Boolean = true,
        startupFailed: Boolean = false,
    ) {
        if (active !== this) return
        active = null
        main.removeCallbacksAndMessages(null)
        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            receiverRegistered = false
        }
        val previousMuted = microphone?.muted == true
        val retiringSlot = boundSlotId
        val retiringDisplay = boundVd
        val app = application as? ai.sol.next.SolNextApp
        val subscription = app?.settings?.usesCodexSubscription(app.auth.account.value?.uid.orEmpty()) == true
        val eligibleFallback = dockTicket == null && allowUniversalFallback && !subscription && !taskActionStarted && !slotHumanTakenOver &&
            (retiringDisplay == null || ownsDisplay())
        generation = -1L
        boundVd = null
        boundSlotId = null
        takeoverWatchJob?.cancel()
        runCatching { serviceScope.cancel() }
        gesture?.cancel()
        val retiringPeer = peer
        peer = null
        val pillShown = if (timedOut && reason != null) overlays?.showEndPill(reason) == true else false
        if (!pillShown) overlays?.close()
        overlays = null
        SolSkydiveWidget.refresh(this)
        val fallbackToUniversal = eligibleFallback && shouldFallbackToUniversal(
            virtualScreenMode = virtualScreenMode,
            everConnected = everConnected,
            timedOut = timedOut,
            accessDenied = accessDenied,
            reason = reason,
            startupFailed = startupFailed,
        )
        val pendingTask = virtualTaskArg
        // Keep the official result independent of whether the other service can start.
        val ended = _state.value.ended(reason, timedOut)
        DockSkydiveVoice.released(this, ended.lastError)
        _state.value = ended
        val message = ended.statusText
        lastSpectrumZero = true
        _voiceLevels.value = ZERO_LEVELS
        if (fallbackToUniversal) {
            val fallbackId = sessionId
            val fallback = {
                val slotAvailable = retiringDisplay == null || (retiringSlot != null &&
                    (application as? ai.sol.next.SolNextApp)?.vscreenPool?.ownsSkydiveDisplay(retiringSlot, retiringDisplay) == true)
                if (sessionSequence.get() == fallbackId && active == null && SolUniversalSkydiveService.active == null && slotAvailable) {
                    val requested = runCatching {
                        SolUniversalSkydiveService.startOnVirtualScreen(applicationContext, pendingTask,
                            slotId = retiringSlot, muted = previousMuted)
                    }.isSuccess
                    val notice = if (requested) "正在尝试全模型模式" else "全模型模式启动失败"
                    Toast.makeText(applicationContext, "$message\n$notice", Toast.LENGTH_LONG).show()
                }
            }
            if (retiringPeer == null) main.post { fallback() } else retiringPeer.release(fallback)
        } else {
            retiringPeer?.close()
            if (reason != null && !pillShown) {
                main.post { Toast.makeText(applicationContext, reason, Toast.LENGTH_SHORT).show() }
            }
        }
        Log.i("SolSkydive", "$message · $frameCount frames · peak $peak fps")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        end()
        super.onDestroy()
    }
}
