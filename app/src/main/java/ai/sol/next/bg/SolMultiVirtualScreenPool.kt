/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import ai.sol.next.SolNextApp
import ai.sol.next.core.agent.SolSensitiveGuard
import ai.sol.next.core.graph.ResumePlan
import ai.sol.next.core.hyper.SolBlockerStateMachine
import ai.sol.next.core.net.LiveUsage
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.os.SolOsAccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.KeyEvent
import android.view.Surface
import android.view.WindowManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import ai.sol.next.os.SolAdpfEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.hypot

/**
 * **Sol Next Multi-Virtual-Screen Parallel Pool & Human Takeover Controller**
 *
 * Supports:
 *  1. **Parallel Multi-Task Execution (up to 4 simultaneous Virtual Screens)**:
 *     Each slot runs an independent coroutine and (when wireless/USB helper is connected) its own
 *     real Android [SolVirtualDisplay] (`displayId`), or seamlessly falls back to a parallel
 *     isolated research/worker virtual screen so multi-screen workflows run everywhere.
 *  2. **Simultaneous Multi-Screen Live Display**:
 *     Serves live JPEG frames per slot (`encodeSlotFrameJpeg(slotId)`) so the UI renders 2–4
 *     Virtual Screens side-by-side simultaneously in real time.
 *  3. **Direct Human Takeover (`人工接管虚拟屏`)**:
 *     Users can pause AI on any single Virtual Screen slot while other slots keep running in
 *     parallel, tap/swipe/long-press/type/back/home directly inside that Virtual Screen, pull
 *     its app to the main screen, or hand control back to Sol to resume!
 */
class SolMultiVirtualScreenPool(private val app: SolNextApp) {

    @Serializable
    data class SlotView(
        val id: String,
        val index: Int,
        val title: String,
        val task: String,
        val appPkg: String,
        val displayId: Int,
        val backendMode: String, // "shell_vd" | "worker_screen"
        val status: String, // "running" | "human_takeover" | "done" | "error" | "idle"
        val humanTakeover: Boolean,
        val lastStep: String,
        val resultSummary: String = "",
        val frameVersion: Long = 0L,
        val logVersion: Long = 0L,
        val updatedAtMs: Long = System.currentTimeMillis(),
        val frameWidth: Int = 360,
        val frameHeight: Int = 640,
        val isSecureProtected: Boolean = false,
        val statusBanner: String = "",
        val muted: Boolean = false,
        // UI-only generation. A task progress update must not invalidate an in-flight preview.
        @kotlinx.serialization.Transient val previewEpoch: Long = 0L,
        @kotlinx.serialization.Transient val contentReady: Boolean = false,
        @kotlinx.serialization.Transient val inputWidth: Int = frameWidth,
        @kotlinx.serialization.Transient val inputHeight: Int = frameHeight,
    )

    @Serializable
    data class PoolSnapshot(
        val visible: Boolean,
        val activeCount: Int,
        val slots: List<SlotView>,
        val focusedSlotId: String? = null,
    )

    data class DirectedSlotCommand(
        val screenNumber: Int,
        val actionKind: String, // "run" | "open_app" | "takeover" | "resume" | "back" | "home" | "to_main" | "close" | "focus"
        val commandBody: String,
    )

    private class SlotIoItem(
        val run: suspend () -> Unit,
        val onCancel: () -> Unit = {},
    )

    private data class StepLoopOutcome(
        val status: String, // "done" | "incomplete" | "error"
        val summary: String,
    )

    /** Multi-Virtual-Screen scheduling strategies ("玩转四个屏"!). */
    enum class ScheduleMode(val labelZh: String, val badgeZh: String) {
        PARALLEL("自动并行", "⚡ 并行"),
        BROADCAST("四屏同播", "📢 同播"),
        PIPELINE("接力流水线", "🔗 接力"),
        COMPARE_RACE("赛马比价", "🏆 赛马"),
    }

    private class LiveSlot(
        val id: String,
        val index: Int,
        @Volatile var title: String,
        @Volatile var task: String,
        @Volatile var appPkg: String = "",
        @Volatile var vd: SolVirtualDisplay? = null,
        @Volatile var status: String = "idle",
        @Volatile var humanTakeover: Boolean = false,
        @Volatile var lastExecutionStatus: String = "idle",
        @Volatile var lastStep: String = "就绪",
        @Volatile var resultSummary: String = "",
        @Volatile var muted: Boolean = false,
        @Volatile var worker: TeamWorker? = null,
        @Volatile var travel: TravelRun? = null,
        @Volatile var upstreamContext: String = "",
        @Volatile var draftInput: String = "",
        @Volatile var cachedGeomWidth: Int = 360,
        @Volatile var cachedGeomHeight: Int = 640,
        @Volatile var cachedRotation: Int = -1,
        @Volatile var cachedInputWidth: Int = 0,
        @Volatile var cachedInputHeight: Int = 0,
        @Volatile var previewEpoch: Long = 0L,
        val frameVersionGen: AtomicLong = AtomicLong(1L),
        val logVersionGen: AtomicLong = AtomicLong(0L),
        val takeoverGeneration: AtomicLong = AtomicLong(0L),
        @Volatile var updatedAtMs: Long = System.currentTimeMillis(),
        @Volatile var job: Job? = null,
        var frameJob: Job? = null,
        val inputChannel: Channel<SlotIoItem> = Channel(Channel.UNLIMITED),
        var inputJob: Job? = null,
        val logs: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList(),
    ) {
        fun nextFrameVersion(): Long = frameVersionGen.incrementAndGet()

        fun appendLog(line: String, maxSize: Int = 20) {
            if (line.isBlank()) return
            logs += line
            while (logs.size > maxSize) logs.removeAt(0)
            logVersionGen.incrementAndGet()
        }

        fun toView(): SlotView {
            val activeVd = vd
            val displayState = activeVd?.displayState?.value
            // ZERO Binder IPC inside synchronized(lock) on ANY thread!
            // `cachedGeomWidth`/`cachedGeomHeight` are reactively kept live via `vd.viewportFlow`.
            val geomW = if (activeVd == null) {
                360
            } else {
                cachedGeomWidth.takeIf { it > 0 } ?: activeVd.bufferWidth.coerceAtLeast(1)
            }
            val geomH = if (activeVd == null) {
                640
            } else {
                cachedGeomHeight.takeIf { it > 0 } ?: activeVd.bufferHeight.coerceAtLeast(1)
            }
            return SlotView(
                id = id,
                index = index,
                title = title,
                task = task,
                appPkg = appPkg,
                displayId = activeVd?.displayId ?: -index,
                backendMode = if (activeVd != null) "shell_vd" else "worker_screen",
                status = status,
                humanTakeover = humanTakeover,
                lastStep = SlotPreviewPolicy.step(displayState, activeVd?.displayId ?: -index, lastStep),
                resultSummary = resultSummary,
                frameVersion = frameVersionGen.get(),
                logVersion = logVersionGen.get(),
                updatedAtMs = updatedAtMs,
                frameWidth = geomW,
                frameHeight = geomH,
                isSecureProtected = displayState == SolVirtualDisplay.DisplayContentState.SECURE_CONTENT,
                statusBanner = activeVd?.statusBanner.orEmpty(),
                muted = muted,
                previewEpoch = previewEpoch,
                contentReady = SlotPreviewPolicy.ready(displayState),
                inputWidth = if (activeVd == null) geomW else cachedInputWidth.takeIf { it > 0 } ?: geomW,
                inputHeight = if (activeVd == null) geomH else cachedInputHeight.takeIf { it > 0 } ?: geomH,
            )
        }
    }

    private inline fun <T> runCatchingNonFatal(block: () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }

    private fun isOnMainLooper(): Boolean =
        runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)

    private fun startSlotInputWorkerLocked(slot: LiveSlot) {
        slot.inputJob?.cancel()
        slot.inputJob = scope.launch(Dispatchers.IO) {
            for (item in slot.inputChannel) {
                runCatching { item.run() }
            }
        }
    }

    private fun dispatchSlotIo(slot: LiveSlot, block: suspend () -> Boolean): Boolean {
        if (isOnMainLooper()) {
            return slot.inputChannel.trySend(SlotIoItem(run = { block() })).isSuccess
        }
        val latch = CountDownLatch(1)
        val result = AtomicBoolean(false)
        val sent = slot.inputChannel.trySend(
            SlotIoItem(
                run = {
                    try {
                        result.set(block())
                    } finally {
                        latch.countDown()
                    }
                },
                onCancel = { latch.countDown() },
            ),
        ).isSuccess
        if (!sent) return false
        runCatching { latch.await(8L, TimeUnit.SECONDS) }
        return result.get()
    }

    private val scopeExceptionHandler = CoroutineExceptionHandler { _, t ->
        android.util.Log.e(TAG, "Uncaught pool coroutine failure", t)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + scopeExceptionHandler)
    val teamMemory by lazy { TeamMemory(app, scope) }
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val slots = ConcurrentHashMap<String, LiveSlot>()
    private val closingVdsBySlot = ConcurrentHashMap<String, MutableSet<SolVirtualDisplay>>()

    private fun registerClosingVd(slotId: String, vd: SolVirtualDisplay) {
        closingVdsBySlot.compute(slotId) { _, existing ->
            (existing ?: ConcurrentHashMap.newKeySet<SolVirtualDisplay>()).apply { add(vd) }
        }
    }

    private fun unregisterClosingVd(slotId: String, vd: SolVirtualDisplay) {
        closingVdsBySlot.computeIfPresent(slotId) { _, existing ->
            existing.remove(vd)
            if (existing.isEmpty()) null else existing
        }
    }

    private fun unregisterClosingVdEverywhere(vd: SolVirtualDisplay) {
        closingVdsBySlot.keys.forEach { slotId ->
            unregisterClosingVd(slotId, vd)
        }
    }
    private val respawnInFlight = ConcurrentHashMap.newKeySet<String>()
    private val respawnTimestampsBySlot = HashMap<String, ArrayDeque<Long>>()
    private val respawnRateLock = Any()
    private val order = mutableListOf<String>()
    private val lock = Any()
    private val seq = AtomicInteger(0)
    private val slotLiveTouchExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
                ai.sol.next.os.SolAdpfEngine.registerHotThread(android.os.Process.myTid())
            }
            r.run()
        }, "sol-wall-live-touch").apply { isDaemon = true }
    }
    private val vdProvisionExecutor = java.util.concurrent.Executors.newFixedThreadPool(MAX_SLOTS) { r ->
        Thread(r, "sol-vd-provision").apply { isDaemon = true }
    }
    @Volatile
    private var lastPoolLockRenewMs: Long = 0L

    /** 0ms 144Hz (6.94ms) 5-pointer sub-pixel live touch streaming for Multi-Screen Focus Mode (strict FIFO, zero lock-held Binder IPC!). */
    fun commitSlotMultiTouch(
        slotId: String,
        pointerIds: IntArray,
        normXs: FloatArray,
        normYs: FloatArray,
        states: IntArray,
        count: Int,
    ): Boolean {
        val (slot, vd) = synchronized(lock) {
            val s = slots[slotId] ?: return false
            val v = s.vd ?: return false
            s to v
        }
        if (!vd.aliveCached) return false
        val safeCount = minOf(count.coerceIn(0, 5), pointerIds.size, normXs.size, normYs.size, states.size)
        if (!slot.humanTakeover && safeCount > 0) {
            setHumanTakeover(slotId, true)
        }
        val idsCopy = pointerIds.copyOf(safeCount)
        val normXsCopy = FloatArray(safeCount) { i -> normXs[i].takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0.5f }
        val normYsCopy = FloatArray(safeCount) { i -> normYs[i].takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0.5f }
        val stCopy = states.copyOf(safeCount)
        slotLiveTouchExecutor.execute {
            val t0 = System.nanoTime()
            runCatching { vd.commitMultiTouchFrameNorm(idsCopy, normXsCopy, normYsCopy, stCopy, safeCount) }
            ai.sol.next.os.SolAdpfEngine.reportHotWork(System.nanoTime() - t0)
        }
        return true
    }

    /** Strict FIFO release of all held pointers on a Focus Mode slot (guaranteed zero ghost fingers). */
    fun releaseSlotLiveTouch(slotId: String) {
        val vd = synchronized(lock) { slots[slotId]?.vd } ?: return
        slotLiveTouchExecutor.execute {
            runCatching { vd.releaseTouchFrame() }
        }
    }

    /** Explicit 1-tap Mute / Unmute toggle for a Virtual Screen slot (with 2.5s game frame-stall auto-rollback!). */
    fun toggleSlotAudioMute(slotId: String): Pair<Boolean, String> {
        val (slot, vd, cachedPkg, currentlyMuted) = synchronized(lock) {
            val s = slots[slotId] ?: return false to "未找到虚拟屏"
            val v = s.vd ?: return false to "请先连接独立虚拟屏"
            Quad4(s, v, s.appPkg, s.muted)
        }
        // Perform isAlive() & topPackage() Binder IPC strictly OUTSIDE `synchronized(lock)` so Main UI never stalls!
        if (!vd.isAlive()) return false to "请先连接独立虚拟屏"
        val pkg = cachedPkg.ifBlank { runCatching { vd.topPackage().trim() }.getOrDefault("") }
        if (pkg.isBlank() || pkg == app.packageName || !SolDualDisplayDriver.SAFE_PACKAGE_REGEX.matches(pkg)) {
            return false to "当前虚拟屏暂无可静音的独立应用"
        }
        if (!app.bgHelper.connected.value) return false to "虚拟屏助手未连接"
        val nextMuted = !currentlyMuted
        val modeArg = if (nextMuted) "ignore" else "allow"
        val ok = app.bgHelper.runShellCommand("appops set $pkg PLAY_AUDIO $modeArg")?.first == 0
        if (!ok) return false to if (nextMuted) "静音失败" else "恢复声音失败"
        synchronized(lock) {
            if (slots[slotId] === slot) {
                slot.muted = nextMuted
                slot.nextFrameVersion()
                slot.updatedAtMs = System.currentTimeMillis()
            }
        }
        publishSnapshot()
        if (nextMuted) {
            val isGame = SolGameRuntimeClassifier.isDisplayRunningGame(
                context = app,
                displayId = vd.displayId,
                topPkg = pkg,
                isContinuousRenderSurface = runCatching { vd.isContinuousRenderSurface() }.getOrDefault(false),
            )
            if (isGame) {
                val seqBefore = vd.frameSequence.value
                scope.launch {
                    delay(2_500L)
                    val stillSame = synchronized(lock) { slots[slotId] === slot && slot.vd === vd && slot.muted }
                    if (stillSame && vd.frameSequence.value == seqBefore) {
                        app.bgHelper.runShellCommand("appops set $pkg PLAY_AUDIO allow")
                        synchronized(lock) {
                            if (slots[slotId] === slot) {
                                slot.muted = false
                                slot.lastStep = "游戏引擎不支持强静音，已自动恢复声音"
                                slot.nextFrameVersion()
                                slot.updatedAtMs = System.currentTimeMillis()
                            }
                        }
                        publishSnapshot()
                    }
                }
            }
        }
        return true to if (nextMuted) "🔇 已静音 ${slotDisplayLabel(slot)}" else "🔊 已恢复 ${slotDisplayLabel(slot)} 声音"
    }

    private data class Quad4<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private fun unmuteSlotPkgIfNeededAsync(pkg: String, excludeSlotId: String? = null) {
        val clean = pkg.trim()
        if (clean.isBlank() || !SolDualDisplayDriver.SAFE_PACKAGE_REGEX.matches(clean)) return
        val stillUsed = synchronized(lock) {
            slots.values.any { it.id != excludeSlotId && it.appPkg.equals(clean, ignoreCase = true) && it.muted }
        }
        if (stillUsed) return
        scope.launch {
            runCatching { app.bgHelper.runShellCommand("appops set $clean PLAY_AUDIO allow") }
        }
    }

    private val _snapshot = MutableStateFlow(PoolSnapshot(visible = false, activeCount = 0, slots = emptyList()))
    val snapshot: StateFlow<PoolSnapshot> = _snapshot.asStateFlow()

    private val _crossScreenSummary = MutableStateFlow("")
    /** Synthesized cross-screen summary / comparison report (from COMPARE_RACE, PIPELINE, or 1-tap summary). */
    val crossScreenSummary: StateFlow<String> = _crossScreenSummary.asStateFlow()

    fun clearCrossScreenSummary() {
        _crossScreenSummary.value = ""
    }

    /** Per-virtual-screen independent draft input text (each screen's input state is 100% isolated!). */
    fun slotDraftText(slotId: String): String = slots[slotId]?.draftInput.orEmpty()

    fun setSlotDraftText(slotId: String, text: String) {
        slots[slotId]?.draftInput = text
    }

    /** Off-main check whether an editable text field currently holds focus inside [slotId]'s VirtualDisplay. */
    fun hasFocusedEditableInputInSlot(slotId: String): Boolean {
        val vd = slots[slotId]?.vd?.takeIf { it.isAlive() } ?: return false
        return vd.hasFocusedEditableInput()
    }

    @Volatile
    private var requestedFocusSlotId: String? = null

    fun focusSlot(slotId: String?) {
        val focusedVd = synchronized(lock) {
            requestedFocusSlotId = slotId
            slotId?.let { slots[it]?.vd }
        }
        publishSnapshot(forceVisible = if (slotId != null) true else null)
        scheduleCaptureThrottlingAndWake(focusedVd)
    }

    private fun scheduleCaptureThrottlingAndWake(wakeVd: SolVirtualDisplay? = null) {
        if (isOnMainLooper()) {
            scope.launch(Dispatchers.IO) {
                syncCaptureThrottling()
                wakeVd?.requestImmediateFrame()
            }
        } else {
            syncCaptureThrottling()
            wakeVd?.requestImmediateFrame()
        }
    }

    /**
     * Synchronizes per-slot ImageReader capture rate with actual wall visibility & focus state:
     * - Wall hidden: disables interactive capture on all slots and throttles preview on slots not actively running an agent loop.
     * - Wall visible + focused slot: focused slot runs interactive 60–120 FPS capture; visible stage strips keep GPU Tee live.
     * - Wall visible + grid view: ALL visible slots keep crisp 60–120 FPS GPU Tee / preview parity with Main Virtual Screen!
     */
    private fun syncCaptureThrottling() {
        data class ThrottleTarget(val id: String, val vd: SolVirtualDisplay, val activelyRunning: Boolean)
        val (wallVisible, focusedId, targets) = synchronized(lock) {
            val curVisible = _snapshot.value.visible
            val curFocus = requestedFocusSlotId
            val list = order.mapNotNull { id ->
                val s = slots[id] ?: return@mapNotNull null
                val v = s.vd ?: return@mapNotNull null
                val runningAgent = s.job?.isActive == true && !s.humanTakeover
                ThrottleTarget(id, v, runningAgent)
            }
            Triple(curVisible, curFocus, list)
        }
        for (t in targets) {
            if (!wallVisible) {
                t.vd.setInteractive(false)
                t.vd.setPreviewVisible(t.activelyRunning)
            } else if (focusedId != null) {
                val isFocused = t.id == focusedId
                t.vd.setInteractive(isFocused)
                // Keep all sibling slots visible in Stage Mode switcher strip too!
                t.vd.setPreviewVisible(true)
            } else {
                // Full 60–120Hz parity across all visible 2×2 / Dual-Split slots!
                t.vd.setInteractive(true)
                t.vd.setPreviewVisible(true)
            }
        }
    }

    /** Direct 60 FPS live [StateFlow] of immutable upright preview bitmaps (zero-copy!). */
    fun slotLiveFramesFlow(slotId: String): StateFlow<Bitmap?>? =
        slots[slotId]?.vd?.liveFrames

    /** R8-safe direct GPU preview active [StateFlow] for a slot's VirtualDisplay (zero reflection!). */
    fun slotDirectGpuActiveFlow(slotId: String): StateFlow<Boolean>? =
        synchronized(lock) { slots[slotId]?.vd?.directGpuActive }

    /** Thread-safe snapshot of active slot views guarded by the pool lock (prevents ConcurrentModificationException). */
    fun snapshotStates(): List<SlotView> = synchronized(lock) {
        order.mapNotNull { slots[it]?.toView() }
    }

    /** Attaches a GPU TextureView Surface directly to a slot's VirtualDisplay for crisp native 60–120 FPS rendering (Grid + Stage + Focus!). */
    fun attachSlotDirectSurface(slotId: String, surface: Surface, width: Int = 0, height: Int = 0,
                                expectedDisplayId: Int? = null): Boolean {
        if (width <= 0 || height <= 0 || !surface.isValid) return false
        val vd = slots[slotId]?.vd ?: return false
        if (expectedDisplayId != null && vd.displayId != expectedDisplayId) return false
        return vd.attachDirectSurface(surface, width, height)
    }

    /** Resizes an attached GPU TextureView Surface cleanly without recreating EGLSurface. */
    fun resizeSlotDirectSurface(slotId: String, width: Int, height: Int, expected: Surface? = null) {
        if (width <= 0 || height <= 0) return
        val vd = slots[slotId]?.vd ?: return
        if (expected != null && vd.attachedDirectSurfaceSnapshot()?.first !== expected) return
        vd.resizeDirectSurface(width, height, expected)
    }

    /** Detaches a GPU TextureView Surface from a slot's VirtualDisplay without ever blocking Main thread! */
    fun detachSlotDirectSurface(
        slotId: String,
        surface: Surface? = null,
        releaseSurfaceAfterDetach: Boolean = false,
        onReleased: (() -> Unit)? = null,
    ) {
        val activeVd = synchronized(lock) { slots[slotId]?.vd }
        val closingSet = closingVdsBySlot[slotId]
        val closingMatch = if (surface != null && closingSet != null) {
            closingSet.firstOrNull { it.attachedDirectSurfaceSnapshot()?.first === surface }
        } else {
            null
        }
        val anyClosing = closingSet?.firstOrNull()
        val vd = when {
            closingMatch != null -> closingMatch
            surface != null && activeVd != null && activeVd.attachedDirectSurfaceSnapshot()?.first === surface -> activeVd
            surface != null && activeVd != null && anyClosing != null -> anyClosing
            activeVd != null -> activeVd
            else -> anyClosing
        }
        if (vd != null) {
            vd.detachDirectSurface(
                surface = surface,
                releaseSurfaceAfterDetach = releaseSurfaceAfterDetach,
                onReleased = onReleased,
            )
        } else {
            if (releaseSurfaceAfterDetach && surface != null) {
                runCatching { surface.release() }
            }
            runCatching { onReleased?.invoke() }
        }
    }

    /** Returns the slot's live display `(width, height)` for accurate aspect-ratio fitting and touch normalization. */
    fun slotDisplayGeometry(slotId: String): Pair<Int, Int> {
        val vd = slots[slotId]?.vd
        return if (vd != null) {
            vd.width.coerceAtLeast(1) to vd.height.coerceAtLeast(1)
        } else {
            360 to 640
        }
    }

    /** Dynamically picks 2 ACTUALLY INSTALLED apps for 1-tap dual-screen parallel launch (never hardcodes missing apps!). */
    fun recommendedDualParallelTasks(): List<String> {
        val preferred = listOf(
            "com.taobao.taobao" to "淘宝",
            "com.jingdong.app.mall" to "京东",
            "com.xunmeng.pinduoduo" to "拼多多",
            "com.sankuai.meituan" to "美团",
            "com.xingin.xhs" to "小红书",
            "com.ss.android.ugc.aweme" to "抖音",
            "tv.danmaku.bili" to "B站",
            "com.android.chrome" to "Chrome",
            "com.android.settings" to "设置",
            "com.android.calendar" to "日历",
            "com.android.deskclock" to "时钟",
        )
        val installed = preferred.filter { (pkg, _) ->
            runCatching { app.packageManager.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)
        }
        return when {
            installed.size >= 2 -> listOf("打开${installed[0].second}待命", "打开${installed[1].second}待命")
            installed.size == 1 -> listOf("打开${installed[0].second}待命", "搜索今日科技热点")
            else -> listOf("搜索今日科技热点", "打开系统设置")
        }
    }

    fun parseDirectedSlotRequest(text: String): DirectedSlotCommand? =
        parseDirectedSlotRequestStatic(text)

    /** Directly launches an Android App onto a specific Virtual Screen slot (telling the slot which App to run!). */
    fun launchAppOnSlot(slotId: String, appQuery: String): Pair<Boolean, String> {
        val clean = appQuery.trim()
        if (clean.isEmpty()) return false to "请提供要打开的 App 名称"
        val (slot, vd) = synchronized(lock) {
            val s = slots[slotId] ?: return false to "未找到虚拟屏 $slotId"
            s to s.vd
        }
        val resolved = SolOsAccessibilityService.resolveInstalledPackage(app, clean)
        val pkg = resolved?.first
        val label = resolved?.second ?: clean
        if (vd != null && vd.isAlive()) {
            if (pkg.isNullOrBlank()) {
                synchronized(lock) {
                    if (slots[slotId] === slot) {
                        slot.lastStep = "本机未安装「$clean」"
                        slot.nextFrameVersion()
                        slot.updatedAtMs = System.currentTimeMillis()
                    }
                }
                publishSnapshot(forceVisible = true)
                return false to "未检测到已安装的「$clean」"
            }
            val d0Fg = SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay()
                ?.takeIf { it.isNotBlank() } ?: SolOsAccessibilityService.foregroundPkg.value
            if (d0Fg.equals(pkg, ignoreCase = true)) {
                synchronized(lock) {
                    if (slots[slotId] === slot) {
                        slot.lastStep = "「$label」正在主屏前台使用，已避免抢占"
                        slot.nextFrameVersion()
                        slot.updatedAtMs = System.currentTimeMillis()
                    }
                }
                publishSnapshot(forceVisible = true)
                return false to "「$label」正在主屏前台运行，切回 Sol 后即可在虚拟屏打开"
            }
            // Cross-slot duplicate-package guard: copy candidates under lock and check isAlive() strictly OUTSIDE lock!
            val siblingCandidates = synchronized(lock) {
                slots.values.mapNotNull { candidate ->
                    val candidateVd = candidate.vd
                    if (candidate.id != slotId && candidateVd != null && candidate.appPkg.equals(pkg, ignoreCase = true)) {
                        candidate to candidateVd
                    } else null
                }
            }
            val sibling = siblingCandidates.firstOrNull { (_, candidateVd) -> candidateVd.isAlive() }?.first
            if (sibling != null) {
                return false to "「$label」已在 ${slotDisplayLabel(sibling)} 运行，请先切至该屏或关闭后再在当前屏打开"
            }
            val prevPkg = synchronized(lock) { slot.appPkg }
            val ok = runCatching { vd.startApp(pkg) }.getOrDefault(false)
            // Bounded poll (10 × 150ms) so cold-starting apps have time to commit their window onto this VirtualDisplay!
            var verifiedFg = ""
            if (ok) {
                for (attempt in 0 until 10) {
                    val shellTop = runCatching { vd.topPackage().trim() }.getOrDefault("")
                    val a11yTop = runCatching {
                        SolOsAccessibilityService.foregroundPackageForDisplay(vd.displayId).trim()
                    }.getOrDefault("")
                    verifiedFg = when {
                        shellTop.equals(pkg, ignoreCase = true) -> shellTop
                        a11yTop.equals(pkg, ignoreCase = true) -> a11yTop
                        shellTop.isNotBlank() -> shellTop
                        else -> a11yTop
                    }
                    if (verifiedFg.equals(pkg, ignoreCase = true)) break
                    if (attempt < 9) {
                        runCatching { Thread.sleep(150L) }
                    }
                }
            }
            if (ok && verifiedFg.equals(pkg, ignoreCase = true)) {
                if (prevPkg.isNotBlank() && !prevPkg.equals(verifiedFg, ignoreCase = true)) {
                    unmuteSlotPkgIfNeededAsync(prevPkg, excludeSlotId = slotId)
                }
                val isGame = SolGameRuntimeClassifier.isStaticGamePackage(app, verifiedFg)
                app.dualDriver.syncDisplayGameVetoAsync(vd.displayId, isGame)
                SolOsAccessibilityService.registerVirtualDisplayGeometry(vd.displayId, vd.width, vd.height)
                if (SolDualDisplayDriver.SAFE_PACKAGE_REGEX.matches(verifiedFg)) {
                    scope.launch { runCatching { app.bgHelper.runShellCommand("__sol_antifreeze_keepalive__:$verifiedFg") } }
                }
                synchronized(lock) {
                    if (slots[slotId] === slot) {
                        slot.appPkg = verifiedFg
                        slot.muted = false
                        slot.task = "已打开 $label"
                        slot.lastStep = "已启动「$label」· 屏ID #${vd.displayId}"
                        slot.appendLog("打开 App：$label ($verifiedFg)")
                        slot.lastExecutionStatus = if (slot.job?.isActive == true) "running" else "idle"
                        slot.status = if (slot.humanTakeover) "human_takeover" else slot.lastExecutionStatus
                        slot.nextFrameVersion()
                        slot.updatedAtMs = System.currentTimeMillis()
                    }
                }
                vd.setPreviewVisible(true)
                vd.requestImmediateFrame()
                publishSnapshot(forceVisible = true)
                syncCaptureThrottling()
                return true to "✓ 已在 ${slotDisplayLabel(slot)} 打开「$label」"
            }
            synchronized(lock) {
                if (slots[slotId] === slot) {
                    slot.lastStep = "无法在虚拟屏启动「$label」"
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                }
            }
            publishSnapshot(forceVisible = true)
            return false to "无法在 ${slotDisplayLabel(slot)} 启动「$label」（目标应用未能在虚拟屏前台就绪，可能正在主屏使用或被系统限制）"
        }
        // Fallback when not connected to shell helper: dispatch full instruction into worker slot.
        dispatchToSlot(slotId, "打开$clean")
        return true to "✓ 已通知 ${slotDisplayLabel(slot)} 打开「$label」"
    }

    /** Executes a natural-language numbered screen command (`在1打开抖音` / `在11号屏搜美食` / `在虚拟屏1点返回`). */
    fun executeDirectedSlotRequest(cmd: DirectedSlotCommand): Pair<Boolean, String> {
        val target = findOrCreateSlotByNumber(cmd.screenNumber, allowCreate = cmd.actionKind != "close")
            ?: run {
                val activeList = synchronized(lock) {
                    order.mapNotNull { slots[it] }.joinToString("、") { slotDisplayLabel(it) }
                }
                return false to if (activeList.isNotBlank()) {
                    "未找到 ${cmd.screenNumber} 号虚拟屏（当前已开启：$activeList）。你可直接说「在1打开抖音」或新建虚拟屏。"
                } else {
                    "未找到 ${cmd.screenNumber} 号虚拟屏（编号 1–$MAX_SLOTS 可自动创建，或先开启对应编号虚拟屏）。"
                }
            }
        val tag = slotDisplayLabel(target)
        return when (cmd.actionKind) {
            "open_app" -> {
                requestedFocusSlotId = target.id
                launchAppOnSlot(target.id, cmd.commandBody)
            }
            "run" -> {
                requestedFocusSlotId = target.id
                dispatchToSlot(target.id, cmd.commandBody)
                true to "✓ 已向 $tag 下发指令：${cmd.commandBody}"
            }
            "takeover" -> {
                requestedFocusSlotId = target.id
                setHumanTakeover(target.id, true)
            }
            "resume" -> {
                setHumanTakeover(target.id, false)
            }
            "back" -> {
                val ok = controlSlot(target.id, "back")
                ok to if (ok) "✓ 已让 $tag 返回上一页" else "$tag 暂不支持硬件返回键（需连接虚拟屏助手）"
            }
            "home" -> {
                val ok = controlSlot(target.id, "home")
                ok to if (ok) "✓ 已让 $tag 回到桌面" else "$tag 暂不支持桌面键（需连接虚拟屏助手）"
            }
            "to_main" -> {
                val ok = controlSlot(target.id, "to_main")
                ok to if (ok) "✓ 已把 $tag 当前应用拉回主屏" else "$tag 暂未运行可拉回的应用"
            }
            "close" -> {
                closeSlot(target.id)
                true to "✓ 已关闭 $tag"
            }
            else -> {
                focusSlot(target.id)
                true to "✓ 已切至并聚焦 $tag"
            }
        }
    }

    private fun slotDisplayLabel(slot: LiveSlot): String {
        val realId = slot.vd?.displayId
        return if (realId != null && realId > 0) "虚拟屏 #${slot.index}（${realId}号屏）" else "虚拟屏 #${slot.index}"
    }

    private fun findOrCreateSlotByNumber(screenNumber: Int, allowCreate: Boolean): LiveSlot? {
        synchronized(lock) {
            // 1. Exact match on real Android DisplayId (e.g. "在11号屏..." -> vd.displayId == 11)
            order.mapNotNull { slots[it] }.firstOrNull { it.vd?.displayId == screenNumber }?.let { return it }
            // 2. Exact match on slot index (e.g. "在1..." / "在虚拟屏1..." -> slot.index == 1)
            order.mapNotNull { slots[it] }.firstOrNull { it.index == screenNumber }?.let { return it }
            // 3. 1-based position in active order
            order.getOrNull(screenNumber - 1)?.let { slots[it] }?.let { return it }
        }
        // 4. Auto-spawn slots up to screenNumber (1..MAX_SLOTS) so "在1打开抖音" works even from cold start!
        if (allowCreate && screenNumber in 1..MAX_SLOTS) {
            while (true) {
                val curSize = synchronized(lock) { order.size }
                if (curSize >= screenNumber || curSize >= MAX_SLOTS) break
                createStandbySlot("虚拟屏 #${curSize + 1} 待命") ?: break
            }
            synchronized(lock) {
                order.mapNotNull { slots[it] }.firstOrNull { it.index == screenNumber }?.let { return it }
                return order.getOrNull(screenNumber - 1)?.let { slots[it] }
            }
        }
        return null
    }

    private fun attachFrameCollectorLocked(slot: LiveSlot, vd: SolVirtualDisplay) {
        slot.frameJob?.cancel()
        slot.previewEpoch++
        slot.cachedRotation = -1
        slot.cachedInputWidth = 0
        slot.cachedInputHeight = 0
        slot.cachedGeomWidth = vd.bufferWidth.coerceAtLeast(1)
        slot.cachedGeomHeight = vd.bufferHeight.coerceAtLeast(1)
        val slotId = slot.id
        slot.frameJob = scope.launch {
            // NEVER publishSnapshot() on vd.frameSequence: grid cards and focus canvases collect
            // vd.liveFrames directly! Only publish on genuine viewport geometry (rotation) changes.
            launch {
                vd.viewportFlow.collect { vp ->
                    if (vp == null) return@collect
                    val geomChanged = synchronized(lock) {
                        if (slots[slotId] !== slot || slot.vd !== vd) return@synchronized false
                        val newW = vp.logicalWidth.coerceAtLeast(1)
                        val newH = vp.logicalHeight.coerceAtLeast(1)
                        if (slot.cachedGeomWidth == newW && slot.cachedGeomHeight == newH &&
                            slot.cachedInputWidth == vp.inputWidth && slot.cachedInputHeight == vp.inputHeight &&
                            slot.cachedRotation == vp.rotation) {
                            return@synchronized false
                        }
                        slot.cachedGeomWidth = newW
                        slot.cachedGeomHeight = newH
                        slot.cachedRotation = vp.rotation
                        slot.cachedInputWidth = vp.inputWidth
                        slot.cachedInputHeight = vp.inputHeight
                        slot.previewEpoch++
                        slot.nextFrameVersion()
                        slot.updatedAtMs = System.currentTimeMillis()
                        true
                    }
                    if (geomChanged) publishSnapshot()
                }
            }
            launch {
                vd.displayState.collect { st ->
                    val changed = synchronized(lock) {
                        if (slots[slotId] !== slot || slot.vd !== vd) return@synchronized false
                        // Publish both edges, including ACTIVE with no geometry or task change.
                        // Keep transient display text separate from the worker's latest instruction.
                        if (st == SolVirtualDisplay.DisplayContentState.TASK_MOVED_OR_EMPTY &&
                            vd.displayState.value == st) {
                            slot.appPkg = ""
                        }
                        slot.previewEpoch++
                        slot.nextFrameVersion()
                        slot.updatedAtMs = System.currentTimeMillis()
                        true
                    }
                    if (changed) publishSnapshot()
                }
            }
        }
    }

    private var holdingPoolKeepAlive = false

    init {
        activePoolInstance = this
        scope.launch {
            app.bgHelper.connected.collect { connected ->
                if (!connected) {
                    val deadVds = ArrayList<SolVirtualDisplay>()
                    synchronized(lock) {
                        slots.values.forEach { s ->
                            val deadVd = s.vd
                            if (deadVd != null) {
                                s.frameJob?.cancel()
                                s.frameJob = null
                                // Record in closingVdsBySlot BEFORE clearing s.vd so detachSlotDirectSurface()
                                // routes TextureView surface release onto deadVd's glThread instead of UAF!
                                registerClosingVd(s.id, deadVd)
                                deadVds += deadVd
                                s.vd = null
                                s.lastStep = "虚拟屏助手已断开（等待重连）"
                                s.nextFrameVersion()
                                s.updatedAtMs = System.currentTimeMillis()
                            }
                        }
                    }
                    if (deadVds.isNotEmpty()) {
                        destroyVirtualDisplaysAsync(deadVds)
                        publishSnapshot()
                    }
                } else {
                    // Reconnected! Automatically attach fresh real Android VirtualDisplays to all active slots lacking vd.
                    val needAttach = synchronized(lock) {
                        order.mapNotNull { slots[it] }.filter { it.vd == null }
                    }
                    var changed = false
                    for (s in needAttach) {
                        val freshVd = tryCreateShellVirtualDisplay() ?: break
                        val relaunchPkg = synchronized(lock) {
                            if (slots[s.id] !== s || s.vd != null) {
                                null
                            } else {
                                s.vd = freshVd
                                s.title = "虚拟屏 #${s.index}"
                                s.lastStep = "独立虚拟屏 #${freshVd.displayId} 已重新连接"
                                attachFrameCollectorLocked(s, freshVd)
                                s.nextFrameVersion()
                                s.updatedAtMs = System.currentTimeMillis()
                                s.appPkg
                            }
                        }
                        if (relaunchPkg != null) {
                            changed = true
                            freshVd.requestImmediateFrame()
                            if (relaunchPkg.isNotBlank()) {
                                runCatching { freshVd.startApp(relaunchPkg) }
                            }
                        } else {
                            runCatching { freshVd.destroy() }
                        }
                    }
                    if (changed) {
                        publishSnapshot()
                        syncCaptureThrottling()
                    }
                }
            }
        }
    }

    fun snapshotJson(): String = json.encodeToString(_snapshot.value)

    fun setWallVisible(visible: Boolean) {
        publishSnapshot(forceVisible = visible)
        scheduleCaptureThrottlingAndWake()
    }

    /** Launches 1..4 parallel virtual screens simultaneously for the given subtasks! */
    fun launchParallelTasks(subtasks: List<String>, onChanged: (() -> Unit)? = null): List<SlotView> {
        return startSlots(subtasks, onChanged).map { it.toView() }
    }

    /** Broadcasts ONE instruction simultaneously to ALL currently open virtual screens (`📢 四屏同播`). */
    fun broadcastToAllSlots(instruction: String): Pair<Int, String> {
        val clean = instruction.trim()
        if (clean.isEmpty()) return 0 to "请输入要同步广播给各虚拟屏的指令"
        val targetIds = synchronized(lock) { order.toList() }
        if (targetIds.isEmpty()) return 0 to "当前没有已开启的虚拟屏，请先新建屏或启动场景预设"
        var dispatched = 0
        for (id in targetIds) {
            if (dispatchToSlot(id, clean)) dispatched++
        }
        return dispatched to "📢 已同步广播给 $dispatched 块虚拟屏：${clean.take(26)}"
    }

    /**
     * Executes a sequential cross-screen relay pipeline (`🔗 接力流水线`):
     * Screen #1 completes Step 1 → its result summary is automatically passed as upstream context
     * to Screen #2 → Screen #3 → Screen #4, letting each screen specialize in one App!
     */
    fun launchPipelineTasks(steps: List<String>, onUpdated: (() -> Unit)? = null): List<SlotView> {
        val clean = steps.map { it.trim() }.filter { it.isNotEmpty() }
        if (clean.size > MAX_SLOTS || ai.sol.next.core.graph.TravelWorkflow.matches(clean.joinToString("，"))) {
            val whole=clean.joinToString("，")
            app.session.submitIntent(if(ai.sol.next.core.graph.TravelWorkflow.matches(whole)) whole
                else "接力："+clean.joinToString("；"),cancelRunning=false)
            return emptyList()
        }
        if (clean.isEmpty()) return emptyList()
        if (clean.size == 1) return launchParallelTasks(clean, onUpdated)

        // Pre-allocate all N VirtualDisplays in parallel so the user immediately sees the full pipeline stage!
        val standbys = mutableListOf<LiveSlot>()
        val preVds = provisionVirtualDisplaysParallel(clean.size)
        val vdsToDestroy = mutableListOf<SolVirtualDisplay>()
        synchronized(lock) {
            val reclaimable = order.filter { id ->
                val s = slots[id] ?: return@filter true
                !s.humanTakeover && s.job?.isActive != true && s.status in RECLAIMABLE_STATUSES
            }
            val needed = (order.size + clean.size - MAX_SLOTS).coerceAtLeast(0)
            if (needed > reclaimable.size) {
                preVds.filterNotNull().forEach { vdsToDestroy += it }
            } else {
                reclaimable.take(needed).forEach { id -> detachSlotLocked(id)?.let { vdsToDestroy += it } }
                for ((i, stepText) in clean.withIndex()) {
                    if (order.size >= MAX_SLOTS) {
                        preVds[i]?.let { vdsToDestroy += it }
                        continue
                    }
                    val idx = seq.incrementAndGet()
                    val id = "v$idx"
                    val vd = preVds[i]
                    preVds[i] = null
                    val slot = LiveSlot(
                        id = id,
                        index = idx,
                        title = if (vd != null) "接力屏 #$idx" else "接力任务 #$idx",
                        task = stepText,
                        vd = vd,
                        status = if (i == 0) "running" else "idle",
                        lastExecutionStatus = if (i == 0) "running" else "idle",
                        lastStep = if (i == 0) "🔗 接力第 1/${clean.size} 棒已启动" else "🔗 等待第 $i 棒交接结果…",
                    )
                    slots[id] = slot
                    order += id
                    standbys += slot
                    startSlotInputWorkerLocked(slot)
                    if (vd != null) attachFrameCollectorLocked(slot, vd)
                }
                preVds.filterNotNull().forEach { vdsToDestroy += it }
            }
        }
        destroyVirtualDisplaysAsync(vdsToDestroy)
        if (standbys.isEmpty()) return emptyList()
        publishSnapshot(forceVisible = true)
        scheduleCaptureThrottlingAndWake()

        val pipelineUsage = LiveUsage.scope("pipeline_${java.util.UUID.randomUUID()}")
        scope.launch {
            var carryContext = ""
            val results = mutableListOf<String>()
            for ((stageIdx, slot) in standbys.withIndex()) {
                val alive = synchronized(lock) { slots[slot.id] === slot }
                if (!alive) break
                val stageJob = synchronized(lock) {
                    slot.upstreamContext = carryContext
                    slot.status = "running"
                    slot.lastExecutionStatus = "running"
                    slot.lastStep = "🔗 接力第 ${stageIdx + 1}/${standbys.size} 棒执行中…"
                    slot.appendLog("开始接力第 ${stageIdx + 1} 棒${if (carryContext.isNotBlank()) "（已承接上一屏结果）" else ""}")
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                    scope.launch(pipelineUsage, start = CoroutineStart.LAZY) { runSlotTask(slot, onUpdated) }.also { slot.job = it }
                }
                publishSnapshot(forceVisible = true)
                stageJob.start()
                stageJob.join()
                if (stageJob.isCancelled || stageJob !== slot.job || slot.lastExecutionStatus != "done") {
                    _crossScreenSummary.value = "第 ${stageIdx + 1} 步未核验，后续步骤已暂停。"
                    return@launch
                }
                val res = slot.resultSummary.trim().ifBlank { slot.lastStep.trim() }
                if (res.isNotBlank()) {
                    results += "【第${stageIdx + 1}棒 · ${slot.title}】$res"
                    carryContext = "上一虚拟屏（${slot.title}，任务「${slot.task.take(40)}」）的执行结果：\n${res.take(900)}"
                }
            }
            if (results.isNotEmpty()) {
                _crossScreenSummary.value = "🔗 四屏接力流水线已完成：\n" + results.joinToString("\n\n")
            }
        }
        return standbys.map { it.toView() }
    }

    /**
     * Runs the same target query/product across up to 4 installed apps simultaneously (`🏆 赛马比价`)
     * and auto-synthesizes a structured side-by-side comparison report when all slots finish!
     */
    fun launchCompareRace(query: String): Pair<List<SlotView>, String> {
        val clean = query.trim()
        if (clean.isEmpty()) return emptyList<SlotView>() to "请输入要比价或赛马对比的关键词"
        val existingIds = synchronized(lock) { order.toList() }
        val activeSlots = mutableListOf<LiveSlot>()
        val launchedViews: List<SlotView>
        if (existingIds.size >= 2) {
            for (id in existingIds) {
                val s = synchronized(lock) { slots[id] } ?: continue
                val appHint = s.appPkg.takeIf { it.isNotBlank() }?.let { pkg ->
                    ai.sol.next.core.hyper.SolAppPlaybookAtlas.resolveAppName(pkg) ?: pkg
                }
                val taskPrompt = if (!appHint.isNullOrBlank()) {
                    "在当前应用（$appHint）里搜索「$clean」，查看前3个结果的价格/评分/核心参数并汇总"
                } else {
                    "搜索「$clean」，查看前3个结果的价格/评分/核心信息并汇总"
                }
                if (dispatchToSlot(id, taskPrompt)) activeSlots += s
            }
            launchedViews = activeSlots.map { it.toView() }
        } else {
            val compareApps = listOf(
                "com.taobao.taobao" to "淘宝",
                "com.jingdong.app.mall" to "京东",
                "com.xunmeng.pinduoduo" to "拼多多",
                "com.ss.android.ugc.aweme" to "抖音",
                "com.xingin.xhs" to "小红书",
                "com.sankuai.meituan" to "美团",
                "com.android.chrome" to "Chrome",
            ).filter { (pkg, _) ->
                runCatching { app.packageManager.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)
            }.take(MAX_SLOTS)
            val tasks = if (compareApps.size >= 2) {
                compareApps.map { (_, name) -> "打开${name}搜索「$clean」，整理前3条结果的价格/核心亮点并汇总" }
            } else {
                listOf("搜索「$clean」最新价格与评测", "打开浏览器搜索「$clean」参数对比")
            }
            // Reuse any already-open idle/reclaimable slot instead of failing or unnecessarily respawning!
            val reusableIds = synchronized(lock) {
                order.filter { id ->
                    val s = slots[id] ?: return@filter false
                    !s.humanTakeover && s.job?.isActive != true && s.status in RECLAIMABLE_STATUSES
                }
            }
            var taskCursor = 0
            for (reuseId in reusableIds) {
                if (taskCursor >= tasks.size) break
                val s = synchronized(lock) { slots[reuseId] } ?: continue
                if (dispatchToSlot(reuseId, tasks[taskCursor])) {
                    activeSlots += s
                    taskCursor++
                }
            }
            val remainingTasks = tasks.drop(taskCursor)
            if (remainingTasks.isNotEmpty()) {
                val started = startSlots(remainingTasks, null)
                activeSlots += started
            }
            launchedViews = activeSlots.map { it.toView() }
        }
        if (activeSlots.isEmpty()) return emptyList<SlotView>() to "当前 4 屏已满，请先关闭闲置屏后再启动赛马比价"
        scope.launch {
            activeSlots.forEach { runCatching { it.job?.join() } }
            val report = synthesizeAllSlotsSummary(header = "🏆 「$clean」多屏赛马比价汇总")
            if (report.isNotBlank()) _crossScreenSummary.value = report
        }
        return launchedViews to "🏆 已启动 ${activeSlots.size} 屏赛马比价：「${clean.take(18)}」"
    }

    /** Synthesizes a clean cross-screen report from all currently open slots. */
    fun synthesizeAllSlotsSummary(header: String = "📋 多虚拟屏实时结果汇总"): String {
        val views = snapshotStates()
        if (views.isEmpty()) return ""
        val lines = views.mapIndexed { idx, v ->
            val st = when {
                v.humanTakeover -> "人工接管中"
                v.status == "done" -> "✓ 已完成"
                v.status == "running" -> "⚡ 执行中"
                v.status == "error" -> "⚠ 异常"
                else -> "待命"
            }
            val body = v.resultSummary.trim().ifBlank { v.lastStep.trim() }.take(280)
            "${idx + 1}. 【${v.title} · $st】${v.task.take(32)}\n   $body"
        }
        val text = "$header\n" + lines.joinToString("\n\n")
        _crossScreenSummary.value = text
        return text
    }

    /** Global batch takeover / handback toggle across all shell virtual displays. */
    fun setAllHumanTakeover(takeover: Boolean): Pair<Int, String> {
        val ids = synchronized(lock) { order.toList() }
        var count = 0
        for (id in ids) {
            if (setHumanTakeover(id, takeover).first) count++
        }
        return count to if (takeover) "✋ 已一键人工接管 $count 块虚拟屏" else "🤖 已将 $count 块虚拟屏交回 Sol 执行"
    }

    /** Global batch mute / unmute toggle across all shell virtual displays (run on IO!). */
    fun toggleMuteAllSlots(): Pair<Boolean, String> {
        val views = snapshotStates().filter { it.backendMode == "shell_vd" }
        if (views.isEmpty()) return false to "当前暂无可静音的独立虚拟屏"
        val wantMute = views.any { !it.muted }
        var changed = 0
        for (v in views) {
            if (v.muted != wantMute && toggleSlotAudioMute(v.id).first) changed++
        }
        return (changed > 0) to if (wantMute) "🔇 已静音 $changed 块虚拟屏" else "🔊 已恢复 $changed 块虚拟屏声音"
    }

    /** Promotes any slot to position #1 (for instant top-left / primary-stage pinning!). */
    fun promoteSlotToFirst(slotId: String) {
        val moved = synchronized(lock) {
            val idx = order.indexOf(slotId)
            if (idx > 0) {
                order.removeAt(idx)
                order.add(0, slotId)
                true
            } else {
                false
            }
        }
        if (moved) publishSnapshot()
    }

    /** Returns 1-tap curated 4-screen presets using ACTUALLY installed apps on this device! */
    fun recommendedQuadPresetTasks(presetId: String): Pair<String, List<String>> {
        fun installedFrom(candidates: List<Pair<String, String>>, max: Int = MAX_SLOTS): List<Pair<String, String>> =
            candidates.filter { (pkg, _) ->
                runCatching { app.packageManager.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)
            }.take(max)

        return when (presetId) {
            "compare_4" -> {
                val apps = installedFrom(
                    listOf(
                        "com.taobao.taobao" to "淘宝",
                        "com.jingdong.app.mall" to "京东",
                        "com.xunmeng.pinduoduo" to "拼多多",
                        "com.ss.android.ugc.aweme" to "抖音",
                        "com.xingin.xhs" to "小红书",
                        "com.sankuai.meituan" to "美团",
                        "com.android.chrome" to "Chrome",
                    ),
                )
                val tasks = if (apps.size >= 2) apps.map { "打开${it.second}待命" } else recommendedDualParallelTasks()
                "🛒 全网多屏比价" to tasks
            }
            "game_daily_4" -> {
                val apps = installedFrom(
                    listOf(
                        "com.gbits.atm.samsung" to "问道",
                        "com.gbits.atm" to "问道",
                        "com.eg.android.AlipayGphone" to "支付宝",
                        "com.ss.android.ugc.aweme" to "抖音",
                        "com.xingin.xhs" to "小红书",
                        "tv.danmaku.bili" to "B站",
                        "com.android.settings" to "设置",
                    ),
                )
                val tasks = if (apps.size >= 2) {
                    apps.map { (pkg, name) ->
                        if (pkg == "com.eg.android.AlipayGphone") "打开支付宝去领今日积分" else "打开${name}待命"
                    }
                } else recommendedDualParallelTasks()
                "🎮 游戏 + 日常多开" to tasks
            }
            "travel_4" -> {
                val apps = installedFrom(
                    listOf(
                        "com.autonavi.minimap" to "高德地图",
                        "com.baidu.BaiduMap" to "百度地图",
                        "com.sankuai.meituan" to "美团",
                        "ctrip.android.view" to "携程",
                        "com.tencent.mm" to "微信",
                        "com.android.chrome" to "Chrome",
                    ),
                )
                val tasks = if (apps.size >= 2) apps.map { "打开${it.second}待命" } else recommendedDualParallelTasks()
                "✈️ 出行全套同开" to tasks
            }
            else -> "📱 4屏纯净工作台" to (1..MAX_SLOTS).map { "独立虚拟屏 #$it 待命" }
        }
    }

    private fun provisionVirtualDisplaysParallel(count: Int): Array<SolVirtualDisplay?> {
        if (count <= 0) return emptyArray()
        if (count > 1 && app.bgHelper.connected.value) {
            val futures = Array(count) {
                vdProvisionExecutor.submit<SolVirtualDisplay?> { tryCreateShellVirtualDisplay() }
            }
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(6500)
            return Array(count) { i ->
                val fut = futures[i]
                try {
                    fut.get((deadlineNs - System.nanoTime()).coerceAtLeast(0L), TimeUnit.NANOSECONDS)
                } catch (_: Throwable) {
                    // Prevent leaked orphan VirtualDisplay if slow creation finishes after timeout!
                    scope.launch(Dispatchers.IO) {
                        runCatching { fut.get(4_000L, TimeUnit.MILLISECONDS)?.destroy() }
                    }
                    null
                }
            }
        }
        return Array(count) { tryCreateShellVirtualDisplay() }
    }

    private fun destroyVirtualDisplaysAsync(vds: List<SolVirtualDisplay>) {
        if (vds.isEmpty()) return
        // Detach any GPU preview surfaces immediately (non-blocking on Main) before asynchronous teardown.
        vds.forEach { vd -> runCatching { vd.detachDirectSurface(null) } }
        if (isOnMainLooper()) {
            scope.launch(Dispatchers.IO) {
                vds.forEach { vd ->
                    try {
                        runCatching { vd.destroy() }
                    } finally {
                        unregisterClosingVdEverywhere(vd)
                    }
                }
            }
        } else {
            vds.forEach { vd ->
                try {
                    runCatching { vd.destroy() }
                } finally {
                    unregisterClosingVdEverywhere(vd)
                }
            }
        }
    }

    private val restoring = ConcurrentHashMap.newKeySet<String>()

    fun restoreWorker(entry: ai.sol.next.core.graph.TeamEntry): Boolean {
        if (entry.thread != teamMemory.scopeId(app.conversations.activeThread().id) || !ResumePlan.canResume(entry) ||
            entry !in teamMemory.entries.value || entry.goal.isBlank() ||
            System.currentTimeMillis() - entry.at !in 0..ai.sol.next.core.graph.SolTeamJournal.TTL) return false
        val key = entry.batch + entry.worker
        if (!restoring.add(key)) return false
        return try {
            if (entry !in teamMemory.entries.value) return false
            val launched = startSlots(listOf(entry.goal), null, resume = entry).isNotEmpty()
            if (launched) teamMemory.retire(entry)
            launched
        } finally { restoring.remove(key) }
    }

    fun syncGuidance(parent: ai.sol.next.core.graph.LiveSteerBus) {
        slots.values.forEach { slot ->
            slot.worker?.takeIf { it.group.parent === parent }?.sync()
        }
    }

    // Opaque per-worker capability. An idle surface can be reassigned between a draw and a click.
    fun controlKey(slotId:String):String? {
        val scopeId=teamMemory.scopeId(app.conversations.activeThread().id)
        return synchronized(lock) {
            slots[slotId]?.worker?.takeIf { it.group.thread==scopeId }?.controlId
        }
    }

    fun controlSteer(slotId:String,key:String,text:String):Boolean = synchronized(lock) {
        key==controlKey(slotId) && text.isNotBlank() && guideWorker(slotId,text)
    }

    fun controlStop(slotId:String,key:String):Boolean = synchronized(lock) {
        key==controlKey(slotId) && slots[slotId]?.job?.isActive==true && stopSlotTask(slotId).first
    }

    fun controlTakeover(slotId:String,key:String,manual:Boolean):Boolean = synchronized(lock) {
        key==controlKey(slotId) && setHumanTakeover(slotId,manual).first
    }

    fun guideWorker(slotId: String, text: String): Boolean {
        val worker = synchronized(lock) {
            val slot = slots[slotId] ?: return false
            if (slot.job?.isActive != true || slot.humanTakeover) return false
            slot.worker
        } ?: return false
        return worker.steer(text)
    }

    /** Snapshot for screen-choice UI. Dispatch checks availability again before using a surface. */
    fun availableBatchScreenCount(sourceThread:String=app.conversations.activeThread().id):Int {
        val owner=teamMemory.scopeId(sourceThread)
        return synchronized(lock) {
            val reusable=slots.values.count { slot ->
                slot.vd?.aliveCached==true && !slot.humanTakeover && slot.job?.isCompleted!=false &&
                    slot.status in RECLAIMABLE_STATUSES &&
                    (slot.worker?.group?.thread==owner || slot.worker==null && slot.appPkg.isBlank())
            }
            ((MAX_SLOTS-order.size).coerceAtLeast(0)+reusable).coerceIn(0,MAX_SLOTS)
        }
    }

    suspend fun runParallelBatch(
        subtasks: List<String>,
        parentBus: ai.sol.next.core.graph.LiveSteerBus? = null,
        relay: Boolean = false,
        sourceThread: String = app.conversations.activeThread().id,
        checkpoints: List<ai.sol.next.core.graph.TeamEntry> = emptyList(),
        travel: TravelRun? = null,
        lookup: ai.sol.next.core.graph.SharedLookup? = null,
        sharedAnswer: kotlinx.coroutines.Deferred<String?>? = null,
        assignments: ai.sol.next.core.graph.AssignmentPlan? = null,
        screenLimit: Int = MAX_SLOTS,
        control: ai.sol.next.core.graph.BatchScreenControl? = null,
        onStarted: (List<SlotView>) -> Unit,
    ): List<SlotView> {
        if (subtasks.isEmpty() || subtasks.any { it.isBlank() }) return emptyList()
        // These jobs belong to the display pool. Transfer attribution only, never a caller's Job
        // or dispatcher. Reuse the same immutable binding when a batch recycles a display.
        val usage = LiveUsage.capture().let {
            if (it === kotlin.coroutines.EmptyCoroutineContext) LiveUsage.scope("batch_${java.util.UUID.randomUUID()}") else it
        }
        var limit=if(control?.single==true) 1 else screenLimit.coerceIn(1,MAX_SLOTS)
        var serialSlot:String?=null
        var capacityExhausted=false
        val scopeKey=teamMemory.scopeId(sourceThread)
        val coordinator=kotlin.coroutines.coroutineContext[Job]
        val previous=checkpoints.firstOrNull()?.batch
        val group=if(previous==null) teamMemory.group(parentBus,sourceThread) else {
            if(checkpoints.map { it.goal } != subtasks ||
                checkpoints.any { it.thread != scopeKey || it.batch != previous || it !in teamMemory.entries.value || !ResumePlan.canResume(it) }) return emptyList()
            TeamGroup(teamMemory,scopeKey,parentBus,previous).apply {
                teamMemory.entries.value.filter { it.batch==id && it.thread==scopeKey && it.state=="done" }.forEach {
                    facts[it.worker]=it.goal.take(60)+" → "+it.result.take(190)
                }
            }
        }
        group.independent = !relay && travel==null && assignments?.tasks?.none { it.dependsOn.isNotEmpty() } != false &&
            lookup?.subject?.isBlank() != true
        group.lookup=lookup
        group.sharedAnswer=sharedAnswer
        data class Running(val ordinal:Int,val slot:LiveSlot,val worker:TeamWorker?,val job:Job?)
        val results=arrayOfNulls<SlotView>(subtasks.size)
        val active=mutableListOf<Running>()
        val owned=mutableListOf<Running>()
        val batchScreens=mutableSetOf<String>()
        var lastTravelRevision=-1L
        fun pending(index:Int,reason:String,status:String="incomplete") = SlotView(
            id="pending_${group.id}_$index",index=index+1,title="任务 ${index+1}",
            task=subtasks[index],appPkg="",displayId=-1,backendMode="queued",status=status,
            humanTakeover=false,lastStep=reason,resultSummary=reason,
        )
        fun snapshot():List<SlotView> = subtasks.indices.map { i ->
            results[i] ?: active.firstOrNull { it.ordinal==i }?.let { record ->
                synchronized(lock) {
                    if(slots[record.slot.id]===record.slot && record.slot.worker===record.worker && record.slot.job===record.job)
                        record.slot.toView()
                    else pending(i,"原指令已停止或被替换","cancelled")
                }
            } ?: pending(i,"等待可用执行屏","queued")
        }
        // Resolve app identities outside the pool lock. Reuse only idle surfaces; a new
        // worker always receives its own memory key and never inherits the last instruction.
        val targets=subtasks.indices.map { index ->
            assignments?.tasks?.getOrNull(index)?.pkg
                ?: lookup?.apps?.getOrNull(index)?.let { name ->
                    SolOsAccessibilityService.resolveInstalledPackage(app,name,allowPartial=false)?.first.orEmpty()
                } ?: if(travel!=null) travel.packageFor(subtasks[index]) else inferTargetAppPackage(subtasks[index])
        }
        val executionPlan=if(travel==null) assignments ?: ai.sol.next.core.graph.AssignmentPlan(
            subtasks.mapIndexed { index,goal -> ai.sol.next.core.graph.Assignment(goal,targets[index],
                if(relay && index>0) listOf(index-1) else emptyList()) }
        ) else null
        // A lost display does not reserve the user's concurrency budget. Never reclaim a
        // human-controlled surface or destroy an earlier task's view to create capacity.
        fun assignedScreens()=batchScreens.count { id ->
            slots[id]?.let { it.vd?.aliveCached==true || it.job?.isCompleted==false || it.humanTakeover }==true
        }
        fun allocationCapacity():Int=synchronized(lock) {
            if(capacityExhausted && active.isNotEmpty()) return@synchronized 0
            minOf((MAX_SLOTS-order.size).coerceAtLeast(0),
                (limit-assignedScreens()).coerceAtLeast(0))
        }
        fun collect(record:Running):SlotView=synchronized(lock) {
            val slot=record.slot
            if(slots[slot.id]!==slot || slot.worker!==record.worker || slot.job!==record.job)
                pending(record.ordinal,"该任务已停止或被替换","cancelled")
            else {
                val view=slot.toView()
                val terminal=when {
                    record.job?.isCancelled==true && view.status !in setOf("done","error","incomplete") ->
                        view.copy(status="cancelled",resultSummary=view.resultSummary.ifBlank { "该任务已停止" })
                    view.status in setOf("running","queued","standby","idle","human_takeover") ->
                        view.copy(status="incomplete",resultSummary=view.resultSummary.ifBlank { "该任务尚未核验完成" })
                    else -> view
                }
                // A failed coroutine may finish before its UI terminal update.
                // Keep the physical slot reusable once this exact owner has ended.
                slot.lastExecutionStatus=terminal.status
                if(!slot.humanTakeover) slot.status=terminal.status
                slot.resultSummary=terminal.resultSummary
                terminal
            }
        }
        fun publishProgress(updateWall:Boolean=true) {
            try {
                if(updateWall) {
                    publishSnapshot(forceVisible=true)
                    scheduleCaptureThrottlingAndWake()
                }
                lastTravelRevision=travel?.progressRevision ?: -1L
                onStarted(snapshot())
            } catch(error:Exception) {
                // Rendering or observer failure cannot cancel otherwise independent device jobs.
                android.util.Log.w("SolMultiScreen","Batch progress observer failed",error)
            }
        }
        suspend fun launchNew(indices:List<Int>):List<Running> {
            if(indices.isEmpty()) return emptyList()
            val before=synchronized(lock) { slots.keys.toSet() }
            val created=try {
                startSlots(indices.map { subtasks[it] },null,parentBus,shared=group,
                    recovery=indices.mapNotNull { checkpoints.getOrNull(it) },travel=travel,usage=usage,
                    requiredDisplays=indices.filter { i -> travel!=null || lookup!=null || assignments!=null ||
                        targets[i].isNotBlank() || isUnresolvedSimpleOpenGoal(subtasks[i]) }
                        .mapTo(mutableSetOf()) { subtasks[it].trim() },
                    admissionLimit={ when {
                        coordinator?.isActive==false || group.thread!=teamMemory.scopeId(sourceThread) -> 0
                        control?.single==true -> (1-active.size).coerceAtLeast(0)
                        else -> indices.size
                    } })
            } catch(error:Exception) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                android.util.Log.w("SolMultiScreen","Batch allocation failed",error)
                // Preserve any workers already admitted before a later allocation failed.
                synchronized(lock) {
                    order.mapNotNull { slots[it] }.filter {
                        it.id !in before && it.worker?.group===group && it.task in indices.map { i->subtasks[i].trim() }
                    }
                }
            }
            if(created.size<indices.size && (control?.single!=true || active.isEmpty())) capacityExhausted=true
            // A device may refuse concurrent display creation but allow a single one.
            // No worker was admitted, so this bounded retry cannot replay an app action.
            if(created.isEmpty() && active.isEmpty() && indices.size>1 && app.bgHelper.connected.value &&
                group.thread==teamMemory.scopeId(sourceThread) && parentBus?.hasPending()!=true &&
                allocationCapacity()>0) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                return launchNew(indices.take(1))
            }
            val remaining=indices.toMutableList()
            return created.mapNotNull { slot ->
                val index=remaining.firstOrNull { subtasks[it].trim()==slot.task } ?: return@mapNotNull null
                remaining.remove(index)
                batchScreens+=slot.id
                if(limit==1) serialSlot=slot.id
                Running(index,slot,slot.worker,slot.job).also {
                    owned+=it
                    if(travel==null) it.job?.start()
                }
            }
        }
        fun reuse(index:Int):Running? = synchronized(lock) {
            val wanted=targets.getOrNull(index).orEmpty()
            if(serialSlot?.let { slots[it]?.vd?.aliveCached }!=true) serialSlot=null
            fun eligible(slot:LiveSlot)=(serialSlot==null || serialSlot==slot.id) && slot.vd?.aliveCached==true && !slot.humanTakeover &&
                slot.job?.isCompleted!=false && slot.status in RECLAIMABLE_STATUSES && active.none { it.slot===slot }
            val same=if(wanted.isBlank()) null else slots.values.firstOrNull {
                eligible(it) && it.appPkg==wanted && it.worker?.group?.thread==scopeKey &&
                    (it.id in batchScreens || assignedScreens()<limit)
            }
            val done=owned.firstOrNull { record ->
                val slot=record.slot
                slots[slot.id]===slot && slot.worker===record.worker &&
                    (slot.job===record.job || slot.job==null && record.job?.isCancelled==true && slot.status=="idle") && eligible(slot)
            }
            val availableOld=if(assignedScreens()<limit) slots.values.firstOrNull {
                eligible(it) && it.worker?.group?.thread==scopeKey
            } else null
            val slot=same ?: done?.slot ?: availableOld ?: slots.values.firstOrNull {
                eligible(it) && it.worker==null && it.status in setOf("idle","standby") && it.appPkg.isBlank() &&
                    (it.id in batchScreens || assignedScreens()<limit)
            } ?: return@synchronized null
            val task=subtasks[index].trim()
            val worker=TeamWorker(group,"${slot.id}/$index",task,checkpoints.getOrNull(index))
            slot.worker=worker
            slot.travel=travel
            slot.task=task
            slot.appPkg=""
            slot.resultSummary=""
            slot.upstreamContext=if(assignments!=null) group.bindings[task]?.upstream.orEmpty()
                else if(relay && index>0) results[index-1]?.resultSummary.orEmpty() else ""
            slot.lastExecutionStatus="running"
            slot.status="running"
            slot.lastStep="正在执行任务 ${index+1}/${subtasks.size}"
            slot.updatedAtMs=System.currentTimeMillis()
            slot.nextFrameVersion()
            val job=scope.launch(usage,start=CoroutineStart.LAZY) { runSlotTask(slot,null) }
            job.invokeOnCompletion { error ->
                worker.finish(if(error is CancellationException) "cancelled" else "incomplete","")
            }
            slot.job=job
            batchScreens+=slot.id
            owned.removeAll { it.slot===slot }
            Running(index,slot,worker,job).also { owned.add(it) }
        }
        try {
            if(executionPlan!=null) {
                val jobs=executionPlan.tasks
                if(jobs.map { it.goal }!=subtasks || assignments!=null && jobs.any { it.pkg.isBlank() } ||
                    jobs.indices.any { i -> jobs[i].dependsOn.any { it !in jobs.indices || it==i } })
                    return subtasks.indices.map { pending(it,"任务分配或前置引用无效，未执行") }
                val queue=BatchDispatch(jobs) { results[it]?.status }
                val waiting=queue.pending
                fun bind(index:Int) {
                    val upstream=jobs[index].dependsOn.joinToString("\n") { parent ->
                        "已核验任务 ${parent+1}（${subtasks[parent].take(120)}）："+
                            results[parent]?.resultSummary.orEmpty().take(1200)
                    }
                    if(assignments!=null && jobs[index].pkg.isNotBlank())
                        group.bindings[subtasks[index].trim()]=AppBinding(jobs[index].pkg,upstream)
                }
                fun ready()=queue.ready(active.map { it.ordinal })
                while(waiting.isNotEmpty() || active.isNotEmpty()) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if(parentBus!=null) app.session.awaitIfPaused()
                    if(group.thread!=teamMemory.scopeId(sourceThread)) {
                        active.forEach { it.job?.cancel() }
                        for(i in results.indices) if(results[i]==null) results[i]=pending(i,"账号已切换","cancelled")
                        break
                    }
                    val completed=active.filter { it.job==null || it.job.isCompleted }
                    for(record in completed) {
                        results[record.ordinal]=collect(record)
                        active.remove(record)
                    }
                    val blocked=queue.blockDependants { i ->
                        results[i]=pending(i,"前置任务未核验完成，此依赖链暂停")
                    }
                    var changed=completed.isNotEmpty() || blocked
                    if(control?.single==true && limit>1) limit=1
                    for(index in ready()) {
                        if(control?.single==true) limit=1
                        if(active.size>=limit) break
                        bind(index)
                        val reused=try { reuse(index) } catch(error:Exception) {
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            results[index]=pending(index,"该任务启动失败，其他任务继续","error")
                            queue.admit(index)
                            android.util.Log.w("SolMultiScreen","Worker reuse failed",error)
                            changed=true
                            null
                        } ?: continue
                        queue.admit(index)
                        active+=reused
                        if(limit==1) serialSlot=reused.slot.id
                        reused.job?.start()
                        changed=true
                    }
                    val toCreate=ready().take(minOf(allocationCapacity(),(limit-active.size).coerceAtLeast(0)))
                    if(toCreate.isNotEmpty()) {
                        toCreate.forEach(::bind)
                        val created=launchNew(toCreate)
                        created.forEach { record -> queue.admit(record.ordinal);active+=record }
                        // Only admitted workers leave the queue. Surface creation failure is
                        // independent of the intended app and has not dispatched an action.
                        changed=changed || created.isNotEmpty()
                    }
                    if(changed) publishProgress()
                    if(active.isEmpty() && waiting.isNotEmpty() && changed) continue
                    if(active.isEmpty() && waiting.isNotEmpty()) {
                        waiting.forEach { i ->
                            results[i]=pending(i,if(jobs[i].dependsOn.all { results[it]?.status=="done" })
                                "没有可用的本组执行屏，任务保留待执行" else "前置任务尚未就绪或存在循环依赖")
                        }
                        break
                    }
                    if(active.isNotEmpty()) kotlinx.coroutines.withTimeoutOrNull(250L) {
                        kotlinx.coroutines.selects.select<Unit> {
                            active.forEach { record -> record.job?.onJoin { } }
                        }
                    }
                }
                return results.mapIndexed { i,result -> result ?: pending(i,"任务尚未执行") }
            }
            checkNotNull(travel)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if(parentBus!=null) app.session.awaitIfPaused()
            if(group.thread!=teamMemory.scopeId(sourceThread)) return subtasks.indices.map { pending(it,"账号已切换") }
            travel.beginBatch(subtasks,control,CoroutineScope(kotlin.coroutines.coroutineContext))
            val needNew=mutableListOf<Int>()
            for(index in subtasks.indices.take(limit)) {
                if(control?.single==true && active.isNotEmpty()) break
                val reused=try { reuse(index) } catch(error:Exception) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    android.util.Log.w("SolMultiScreen","Travel worker reuse failed",error)
                    null
                }
                if(reused==null) needNew+=index
                else active+=reused
            }
            val allowance=if(control?.single==true) (1-active.size).coerceAtLeast(0) else allocationCapacity()
            active+=launchNew(needNew.take(minOf(allowance,allocationCapacity())))
            // Reassign apps without a display before waiting for dependencies. A surviving
            // worker can visit both apps, including when their nodes depend on one another.
            for(i in subtasks.indices) if(active.none { it.ordinal==i }) {
                travel.release(subtasks[i],"没有可用虚拟屏，尚未执行",allowTransfer=true)
                results[i]=if(active.isEmpty()) pending(i,"没有可用虚拟屏，尚未执行")
                    else pending(i,"已转入可用虚拟屏，等待核对","queued")
            }
            // Register every missing lane before a worker can decide to hand off or finish.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            active.forEach { it.job?.start() }
            publishProgress()
            while(active.isNotEmpty()) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if(parentBus!=null) app.session.awaitIfPaused()
                if(group.thread!=teamMemory.scopeId(sourceThread)) {
                    active.forEach { it.job?.cancel() }
                    for(i in results.indices) if(results[i]==null) results[i]=pending(i,"账号已切换","cancelled")
                    break
                }
                val completed=active.filter { it.job==null || it.job.isCompleted }
                for(record in completed) {
                    val view=collect(record)
                    results[record.ordinal]=view
                    active.remove(record)
                    val stopped=view.status=="cancelled" || record.job?.isCancelled==true ||
                        record.worker?.bus?.hasPending()==true || parentBus?.hasPending()==true
                    travel.release(subtasks[record.ordinal],when {
                        stopped -> "任务已停止或要求已变化，未继续操作"
                        view.status=="error" -> "执行屏中断，未核实的操作需复查"
                        else -> "执行屏已不可用，剩余项目待核对"
                    },allowTransfer=!stopped)
                }
                if(completed.isNotEmpty() || travel.progressRevision!=lastTravelRevision)
                    publishProgress(updateWall=completed.isNotEmpty())
                if(active.isNotEmpty()) kotlinx.coroutines.withTimeoutOrNull(250L) {
                    kotlinx.coroutines.selects.select<Unit> {
                        active.forEach { record -> record.job?.onJoin { } }
                    }
                }
            }
            val finalViews=subtasks.indices.map { i ->
                val view=results[i] ?: pending(i,"任务尚未执行")
                if(view.status=="cancelled") return@map view
                val task=subtasks[i]
                val actual=travel.workerFor(task)?.let { results.getOrNull(subtasks.indexOf(it)) }
                val summary=travel.summary(task)
                (actual ?: view).copy(task=task,
                    appPkg=if(actual!=null && actual!==view) travel.packageFor(task) else view.appPkg,
                    status=if(travel.appComplete(task)) "done" else "incomplete",
                    lastStep=if(actual==null) view.lastStep else summary,
                    resultSummary=if(actual==null && view.resultSummary.isNotBlank() && view.status!="queued")
                        view.resultSummary else summary)
            }
            finalViews.forEachIndexed { i,view -> results[i]=view }
            publishProgress(updateWall=false)
            return finalViews
        } catch(cancel:CancellationException) {
            active.forEach { it.job?.cancel() }
            throw cancel
        } catch(failure:Exception) {
            android.util.Log.e("SolMultiScreen","Batch coordinator failed",failure)
            active.forEach { record ->
                record.job?.cancel()
                if(results[record.ordinal]==null) results[record.ordinal]=pending(record.ordinal,"该任务执行被中断","error")
            }
            return results.mapIndexed { i,result -> result ?: pending(i,"调度中断，任务保留待执行") }
        } finally {
            travel?.endBatch(if(coordinator?.isCancelled==true) "已停止行程核对" else "当前执行屏不可用，尚未核对")
        }
    }

    private fun startSlots(subtasks: List<String>, onChanged: (() -> Unit)?,
        parentBus: ai.sol.next.core.graph.LiveSteerBus? = null, resume: ai.sol.next.core.graph.TeamEntry? = null,
        shared: TeamGroup? = null,
        recovery: List<ai.sol.next.core.graph.TeamEntry> = emptyList(),
        travel: TravelRun? = null,
        usage: kotlin.coroutines.CoroutineContext? = null,
        requiredDisplays:Set<String> = emptySet(),
        admissionLimit:()->Int = { MAX_SLOTS },
    ): List<LiveSlot> {
        if (subtasks.count { it.isNotBlank() } > MAX_SLOTS) return emptyList()
        val group = shared ?: teamMemory.group(parentBus)
        if (resume != null && group.thread != resume.thread) return emptyList()
        val clean = subtasks.map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_SLOTS)
        if (clean.isEmpty()) return emptyList()

        // Preliminary capacity check under lock before allocating VirtualDisplays outside lock.
        val canFit = synchronized(lock) {
            val reclaimable = order.count { id ->
                val slot = slots[id] ?: return@count true
                (shared==null || slot.worker?.group===shared) && !slot.humanTakeover && slot.job?.isActive != true && slot.status in RECLAIMABLE_STATUSES
            }
            val needed = (order.size + clean.size - MAX_SLOTS).coerceAtLeast(0)
            needed <= reclaimable || shared!=null && order.size<MAX_SLOTS
        }
        if (!canFit) return emptyList()

        // Provision N SolVirtualDisplay surfaces IN PARALLEL OUTSIDE synchronized(lock) (6.5s timeout + orphan cleanup!)
        val preCreatedVds: Array<SolVirtualDisplay?> = provisionVirtualDisplaysParallel(clean.size)
        val created = mutableListOf<LiveSlot>()
        val jobsToStart = mutableListOf<Job>()
        val vdsToDestroy = mutableListOf<SolVirtualDisplay>()

        synchronized(lock) {
            val reclaimable = order.filter { id ->
                val slot = slots[id] ?: return@filter true
                (shared==null || slot.worker?.group===shared) && !slot.humanTakeover && slot.job?.isActive != true && slot.status in RECLAIMABLE_STATUSES
            }
            val capacity=if(shared==null) MAX_SLOTS else (MAX_SLOTS-order.size).coerceAtLeast(0)
            val admitted=BatchDispatch.admittedIndices(clean,requiredDisplays,minOf(admissionLimit(),capacity)) {
                preCreatedVds[it]?.aliveCached==true
            }
            val needed = (order.size + admitted.size - MAX_SLOTS).coerceAtLeast(0)
            if (needed > reclaimable.size) {
                preCreatedVds.filterNotNull().forEach { vdsToDestroy += it }
            } else {
                reclaimable.take(needed).forEach { id ->
                    detachSlotLocked(id)?.let { vdsToDestroy += it }
                }
                for (i in admitted) {
                    val taskText=clean[i]
                    if (order.size >= MAX_SLOTS) {
                        preCreatedVds[i]?.let { vdsToDestroy += it }
                        continue
                    }
                    val idx = seq.incrementAndGet()
                    val id = "v$idx"
                    val vd = preCreatedVds[i]
                    preCreatedVds[i] = null
                    val slot = LiveSlot(
                        id = id,
                        index = idx,
                        title = if (vd != null) "虚拟屏 #$idx" else "后台任务 #$idx",
                        task = taskText,
                        travel = travel,
                        worker = TeamWorker(group, id, taskText, recovery.firstOrNull { it.goal == taskText } ?: resume),
                        vd = vd,
                        status = "running",
                        lastExecutionStatus = "running",
                        lastStep = if (vd != null) "独立虚拟屏 #${vd.displayId} 已启动" else "并行虚拟工作屏已启动",
                    )
                    slots[id] = slot
                    order += id
                    created += slot
                    startSlotInputWorkerLocked(slot)
                    if (vd != null) attachFrameCollectorLocked(slot, vd)
                    val owner = slot.worker
                    val binding = usage ?: LiveUsage.scope("worker_${checkNotNull(owner).controlId}")
                    val job = scope.launch(binding, start = CoroutineStart.LAZY) { runSlotTask(slot, onChanged) }
                    job.invokeOnCompletion { failure ->
                        owner?.finish(if (failure is CancellationException) "cancelled" else "incomplete", "")
                    }
                    slot.job = job
                    jobsToStart += job
                }
                preCreatedVds.filterNotNull().forEach { vdsToDestroy += it }
            }
        }

        destroyVirtualDisplaysAsync(vdsToDestroy)
        if (created.isEmpty()) return emptyList()
        publishSnapshot(forceVisible = true)
        scheduleCaptureThrottlingAndWake()
        // Batch ownership and ordinal must be recorded before a fast worker can change its goal.
        if(shared==null) jobsToStart.forEach { it.start() }
        onChanged?.invoke()
        return created
    }

    /** Alias for [setHumanTakeover]. */
    fun setSlotHumanTakeover(slotId: String, takeover: Boolean): Pair<Boolean, String> =
        setHumanTakeover(slotId, takeover)

    /** Human Takeover toggle on a specific Virtual Screen slot (other slots keep running!). */
    fun setHumanTakeover(slotId: String, takeover: Boolean): Pair<Boolean, String> {
        val (vdToWake, title) = synchronized(lock) {
            val slot = slots[slotId] ?: return false to "未找到虚拟屏 $slotId"
            if (takeover && slot.vd == null) return false to "请先连接虚拟屏助手 · Connect virtual screen helper"
            if (takeover) {
                slot.takeoverGeneration.incrementAndGet()
                if (!slot.humanTakeover && slot.status != "human_takeover") {
                    slot.lastExecutionStatus = slot.status
                }
            }
            slot.humanTakeover = takeover
            if (takeover) {
                slot.status = "human_takeover"
                slot.lastStep = "人工接管中 · 可直接点滑、输入或返回"
            } else {
                // Separate lastExecutionStatus from humanTakeover: if the task reached a terminal state
                // (done/incomplete/error/idle/cancelled) while paused in takeover, restore that actual status
                // instead of resurrecting a zombie "running"!
                val stillActivelyRunning = slot.job?.isActive == true && slot.lastExecutionStatus == "running"
                val restored = if (stillActivelyRunning) {
                    "running"
                } else {
                    slot.lastExecutionStatus.takeIf { it != "human_takeover" && it != "running" } ?: "idle"
                }
                slot.status = restored
                slot.lastStep = if (stillActivelyRunning) "已交回 Sol 继续执行" else "已交回 Sol"
            }
            slot.nextFrameVersion()
            slot.updatedAtMs = System.currentTimeMillis()
            (if (takeover) slot.vd else null) to slot.title
        }
        publishSnapshot(forceVisible = true)
        scheduleCaptureThrottlingAndWake(vdToWake)
        return true to if (takeover) "已接管 $title，可直接点滑操作" else "已将 $title 交回 Sol"
    }

    /** Human tap directly inside a Virtual Screen slot (normalized 0..1 coordinates). Non-blocking on Main! */
    fun tapSlot(slotId: String, xFrac: Float, yFrac: Float): Boolean {
        val (slot, vd) = synchronized(lock) {
            val s = slots[slotId] ?: return false
            val v = s.vd ?: return false
            s to v
        }
        val alive = if (isOnMainLooper()) vd.aliveCached else vd.isAlive()
        if (!alive) return false
        if (!slot.humanTakeover) setHumanTakeover(slotId, true)
        synchronized(lock) {
            if (slots[slotId] === slot) {
                slot.lastStep = "人工点击 (${(xFrac * 100).toInt()}%, ${(yFrac * 100).toInt()}%)"
                slot.nextFrameVersion()
                slot.updatedAtMs = System.currentTimeMillis()
            }
        }
        publishSnapshot(forceVisible = true)
        return dispatchSlotIo(slot) {
            if (!vd.alignFirstGesture() || slot.vd!==vd || !slot.humanTakeover) return@dispatchSlotIo false
            val ok = vd.injectTapFraction(xFrac, yFrac)
            vd.requestImmediateFrame()
            ok
        }
    }

    /** Human swipe directly inside a Virtual Screen slot (normalized 0..1 coordinates). Non-blocking on Main! */
    fun swipeSlot(slotId: String, x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
        val (slot, vd) = synchronized(lock) {
            val s = slots[slotId] ?: return false
            val v = s.vd ?: return false
            s to v
        }
        val alive = if (isOnMainLooper()) vd.aliveCached else vd.isAlive()
        if (!alive) return false
        if (!slot.humanTakeover) setHumanTakeover(slotId, true)
        synchronized(lock) {
            if (slots[slotId] === slot) {
                slot.lastStep = "人工滑动"
                slot.nextFrameVersion()
                slot.updatedAtMs = System.currentTimeMillis()
            }
        }
        publishSnapshot(forceVisible = true)
        return dispatchSlotIo(slot) {
            if (!vd.alignFirstGesture() || slot.vd!==vd || !slot.humanTakeover) return@dispatchSlotIo false
            val ok = vd.injectSwipeFraction(x1, y1, x2, y2, 280L)
            vd.requestImmediateFrame()
            ok
        }
    }

    /** Human long-press directly inside a Virtual Screen slot (normalized 0..1 coordinates). Non-blocking on Main! */
    fun longPressSlot(slotId: String, xFrac: Float, yFrac: Float, durationMs: Long = 680L): Boolean {
        val (slot, vd) = synchronized(lock) {
            val s = slots[slotId] ?: return false
            val v = s.vd ?: return false
            s to v
        }
        val alive = if (isOnMainLooper()) vd.aliveCached else vd.isAlive()
        if (!alive) return false
        if (!slot.humanTakeover) setHumanTakeover(slotId, true)
        synchronized(lock) {
            if (slots[slotId] === slot) {
                slot.lastStep = "人工长按 (${(xFrac * 100).toInt()}%, ${(yFrac * 100).toInt()}%)"
                slot.nextFrameVersion()
                slot.updatedAtMs = System.currentTimeMillis()
            }
        }
        publishSnapshot(forceVisible = true)
        return dispatchSlotIo(slot) {
            if (!vd.alignFirstGesture() || slot.vd!==vd || !slot.humanTakeover) return@dispatchSlotIo false
            val ok = vd.injectLongPressFraction(xFrac, yFrac, durationMs)
            vd.requestImmediateFrame()
            ok
        }
    }

    /** Stops the currently running AI task on a specific Virtual Screen slot while keeping the screen open. */
    fun stopSlotTask(slotId: String): Pair<Boolean, String> {
        val (jobToCancel, title) = synchronized(lock) {
            val slot = slots[slotId] ?: return false to "未找到虚拟屏"
            val hadActive = slot.job?.isActive == true
            val oldJob = slot.job
            slot.job = null
            slot.humanTakeover = false
            slot.lastExecutionStatus = "idle"
            slot.status = "idle"
            slot.lastStep = if (hadActive) "已停止当前任务 · 虚拟屏待命" else "虚拟屏待命"
            slot.appendLog("手动停止任务")
            slot.nextFrameVersion()
            slot.updatedAtMs = System.currentTimeMillis()
            oldJob to slot.title
        }
        jobToCancel?.cancel()
        publishSnapshot(forceVisible = true)
        scheduleCaptureThrottlingAndWake()
        return true to "已停止 $title 当前任务"
    }

    /** Cancels all active slot jobs across every Virtual Screen and updates foreground keepalive cleanly. */
    fun stopAllActiveTasks() {
        val jobsToCancel = ArrayList<Job>()
        synchronized(lock) {
            slots.values.forEach { slot ->
                slot.job?.let { jobsToCancel += it }
                slot.job = null
                if (slot.status == "running" || slot.humanTakeover) {
                    slot.humanTakeover = false
                    slot.lastExecutionStatus = "idle"
                    slot.status = "idle"
                    slot.lastStep = "已停止当前任务 · 虚拟屏待命"
                    slot.appendLog("全局停止任务")
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                }
            }
        }
        jobsToCancel.forEach { runCatching { it.cancel() } }
        publishSnapshot()
        scheduleCaptureThrottlingAndWake()
    }

    /** Human text input directly inside a Virtual Screen slot. Non-blocking on Main! */
    fun typeInSlot(slotId: String, text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        val (slot, vd) = synchronized(lock) {
            val s = slots[slotId] ?: return false
            val v = s.vd ?: return false
            s to v
        }
        val alive = if (isOnMainLooper()) vd.aliveCached else vd.isAlive()
        if (!alive) return false
        if (!slot.humanTakeover) setHumanTakeover(slotId, true)
        synchronized(lock) {
            if (slots[slotId] === slot) {
                slot.lastStep = "人工输入「${clean.take(18)}」"
                slot.appendLog("人工输入：$clean")
                slot.nextFrameVersion()
                slot.updatedAtMs = System.currentTimeMillis()
            }
        }
        publishSnapshot(forceVisible = true)
        return dispatchSlotIo(slot) {
            val ok = vd.injectText(clean)
            vd.requestImmediateFrame()
            ok
        }
    }

    /** Human Back / Home / Pull-to-Main-Screen inside a Virtual Screen slot. Non-blocking on Main! */
    fun controlSlot(slotId: String, action: String): Boolean {
        val act = action.lowercase()
        val (slot, vd, pkgSnapshot) = synchronized(lock) {
            val s = slots[slotId] ?: return false
            val v = s.vd ?: return false
            Triple(s, v, s.appPkg)
        }
        val alive = if (isOnMainLooper()) vd.aliveCached else vd.isAlive()
        if (!alive) return false
        if (act !in setOf("back", "home", "to_main", "open_app")) return false
        if (act == "open_app" && pkgSnapshot.isBlank()) return false
        return dispatchSlotIo(slot) {
            if (act == "to_main" && pkgSnapshot.isNotBlank()) {
                unmuteSlotPkgIfNeededAsync(pkgSnapshot, excludeSlotId = slotId)
            }
            val ok = when (act) {
                "back" -> vd.injectBack()
                "home" -> vd.injectHome()
                "to_main" -> vd.moveToMainScreen()
                "open_app" -> pkgSnapshot.isNotBlank() && vd.startApp(pkgSnapshot)
                else -> false
            }
            synchronized(lock) {
                if (slots[slotId] === slot) {
                    if (act == "to_main" && ok) {
                        slot.appPkg = ""
                        slot.muted = false
                        app.dualDriver.syncDisplayGameVetoAsync(vd.displayId, false)
                    }
                    slot.lastStep = when (act) {
                        "back" -> "人工返回上一页"
                        "home" -> "人工回到虚拟屏桌面"
                        "to_main" -> if (ok) "已移至主屏继续 · 当前屏待命" else "当前虚拟屏暂无可移出的应用"
                        else -> slot.lastStep
                    }
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                }
            }
            publishSnapshot(forceVisible = true)
            ok
        }
    }

    /** Sends a new follow-up instruction to an existing Virtual Screen slot and resumes AI cleanly after cancelling any prior job. */
    fun dispatchToSlot(slotId: String, newInstruction: String, onChanged: (() -> Unit)? = null): Boolean {
        val clean = newInstruction.trim()
        if (clean.isEmpty()) return false
        if (clean.startsWith("补充：") || clean.startsWith("纠正：") || clean.startsWith("guide:",true)) {
            return guideWorker(slotId,clean.substringAfter('：',clean.substringAfter(':')).trim())
        }
        val (prevJob, nextJob) = synchronized(lock) {
            val slot = slots[slotId] ?: return false
            val old = slot.job
            val nextWorker = TeamWorker(teamMemory.group(), slotId, clean)
            slot.travel = null
            slot.worker = nextWorker
            slot.resultSummary = ""
            slot.upstreamContext = ""
            slot.task = clean
            slot.humanTakeover = false
            slot.lastExecutionStatus = "running"
            slot.status = "running"
            slot.lastStep = "收到新指令：${clean.take(28)}"
            slot.appendLog("指令：$clean")
            slot.nextFrameVersion()
            slot.updatedAtMs = System.currentTimeMillis()
            val created = scope.launch(LiveUsage.scope("worker_${nextWorker.controlId}"), start = CoroutineStart.LAZY) {
                old?.cancelAndJoin()
                runSlotTask(slot, onChanged)
            }
            created.invokeOnCompletion { error ->
                nextWorker.finish(if (error is CancellationException) "cancelled" else "incomplete", "")
            }
            slot.job = created
            old to created
        }
        prevJob?.cancel()
        publishSnapshot(forceVisible = true)
        scheduleCaptureThrottlingAndWake()
        nextJob.start()
        return true
    }

    fun closeSlot(slotId: String) {
        val vd = synchronized(lock) { detachSlotLocked(slotId) }
        if (vd != null) {
            runCatching { vd.detachDirectSurface(null) }
        }
        publishSnapshot()
        if (vd != null) destroyVirtualDisplaysAsync(listOf(vd))
        scheduleCaptureThrottlingAndWake()
    }

    fun closeAll() {
        val vds = synchronized(lock) {
            order.toList().mapNotNull { detachSlotLocked(it) }
        }
        vds.forEach { runCatching { it.detachDirectSurface(null) } }
        publishSnapshot(forceVisible = false)
        destroyVirtualDisplaysAsync(vds)
    }

    /**
     * Releases idle/completed/error standby virtual screen slots under OS memory pressure
     * (Android 17 `MemoryLimiter:AnonSwap`). NEVER destroys slots while the wall is visible,
     * nor any focused, running, or human-takeover slot!
     */
    fun trimIdleStandbySlots(): Int {
        val (trimmedCount, vds) = synchronized(lock) {
            val curSnap = _snapshot.value
            if (curSnap.visible) return@synchronized 0 to emptyList<SolVirtualDisplay>()
            val focusedId = requestedFocusSlotId ?: curSnap.focusedSlotId
            val idleIds = order.filter { id ->
                val s = slots[id] ?: return@filter false
                id != focusedId && s.status != "running" && !s.humanTakeover && s.job?.isActive != true
            }
            if (idleIds.isEmpty()) return@synchronized 0 to emptyList<SolVirtualDisplay>()
            idleIds.size to idleIds.mapNotNull { detachSlotLocked(it) }
        }
        vds.forEach { vd ->
            try {
                runCatching { vd.detachDirectSurface(null) }
                runCatching { vd.destroy() }
            } finally {
                unregisterClosingVdEverywhere(vd)
            }
        }
        if (trimmedCount > 0) {
            publishSnapshot()
            syncCaptureThrottling()
        }
        return trimmedCount
    }

    fun shutdown() {
        closeAll()
        scope.coroutineContext[Job]?.cancel()
    }

    /** Returns live JPEG frame bytes for `https://sol.local/sol-vscreen/{slotId}/frame.jpg`. */
    fun encodeSlotFrameJpeg(slotId: String): ByteArray {
        val bmp = latestSlotBitmapCopy(slotId) ?: return ByteArray(0)
        val out = ByteArrayOutputStream(48 * 1024)
        return try {
            bmp.compress(Bitmap.CompressFormat.JPEG, 78, out)
            out.toByteArray()
        } finally { bmp.recycle() }
    }

    /** Direct Bitmap snapshot for native Jetpack Compose Multi-Virtual-Screen rendering (pins preview ring safely before copy!). */
    fun latestSlotBitmapCopy(slotId: String): Bitmap? {
        val slot = synchronized(lock) { slots[slotId] } ?: return null
        val vd = slot.vd?.takeIf { it.isAlive() }
        val epoch = slot.previewEpoch
        if (vd != null && SlotPreviewPolicy.ready(vd.displayState.value) && vd.liveFrames.value != null) {
            val bitmap = vd.latestPreviewBitmapCopy()
            if (bitmap != null) {
                if (slots[slotId] === slot && slot.vd === vd && slot.previewEpoch == epoch &&
                    SlotPreviewPolicy.ready(vd.displayState.value) && vd.liveFrames.value != null &&
                    SlotPreviewPolicy.matches(bitmap.width, bitmap.height, slot.cachedGeomWidth, slot.cachedGeomHeight)) {
                    return bitmap
                }
                bitmap.recycle()
            }
        }
        return if (slots[slotId] === slot) renderWorkerScreenBitmap(slot) else null
    }

    /** Returns only a frame owned by this display generation. The caller owns the returned copy. */
    internal fun copyCapsulePreview(view: SlotView, key: String, maxEdge: Int): Bitmap? {
        val slot = slots[view.id] ?: return null
        val vd = slot.vd
        fun current(): Boolean = slots[view.id] === slot && slot.vd === vd &&
            slot.previewEpoch == view.previewEpoch && controlKey(view.id) == key &&
            if (vd == null) view.backendMode == "worker_screen"
            else view.displayId == vd.displayId && view.contentReady &&
                SlotPreviewPolicy.ready(vd.displayState.value)
        if (!current()) return null
        // Never retain or recycle a borrowed ring/scratch bitmap, including when it already fits.
        fun thumbnail(frame: Bitmap): Bitmap? {
            if (frame.isRecycled || !SlotPreviewPolicy.matches(frame.width, frame.height, view.frameWidth, view.frameHeight)) return null
            if (maxOf(frame.width, frame.height) <= maxEdge) return frame.copy(Bitmap.Config.ARGB_8888, false)
            val (w, h) = SlotPreviewPolicy.fit(frame.width, frame.height, maxEdge)
            return Bitmap.createScaledBitmap(frame, w, h, true)
        }
        val bitmap = when {
            vd == null -> {
                val status = renderWorkerScreenBitmap(slot)
                try { thumbnail(status) } finally { status.recycle() }
            }
            !vd.isAlive() -> null
            // Bypassing the CPU preview ring is normal when GPU rendering or capture throttling
            // is active. Read the current upright scratch image instead of the last old thumbnail.
            vd.directGpuActive.value || (!_snapshot.value.visible && (slot.job?.isActive != true || slot.humanTakeover)) ->
                vd.withFullFrameSnapshot(::thumbnail)
            else -> vd.withPinnedLivePreview { frame ->
                if (frame === vd.liveFrames.value) thumbnail(frame) else null
            }
        } ?: return null
        if (current()) return bitmap
        bitmap.recycle()
        return null
    }

    /** Returns recent step log lines for a slot so native Compose UI can show live per-screen progress. */
    fun slotLogs(slotId: String): List<String> = synchronized(lock) { slots[slotId]?.logs?.takeLast(12).orEmpty() }

    /** Opens an interactive standby Virtual Screen slot immediately (up to [MAX_SLOTS]), creating VirtualDisplay outside lock! */
    fun createStandbySlot(initialTask: String = "独立虚拟屏待命"): SlotView? {
        if (synchronized(lock) { order.size >= MAX_SLOTS }) return null
        val vd = tryCreateShellVirtualDisplay()
        val created = synchronized(lock) {
            if (order.size >= MAX_SLOTS) {
                null
            } else {
                val idx = seq.incrementAndGet()
                val id = "v$idx"
                val slot = LiveSlot(
                    id = id,
                    index = idx,
                    title = if (vd != null) "虚拟屏 #$idx" else "并行屏 #$idx",
                    task = initialTask.trim().ifBlank { "独立虚拟屏待命" },
                    vd = vd,
                    status = "idle",
                    humanTakeover = false,
                    lastExecutionStatus = "idle",
                    lastStep = if (vd != null) "独立虚拟屏 #${vd.displayId} 已就绪 · 可直接点滑或下发任务" else "并行工作屏已就绪 · 可下发并行任务",
                )
                slots[id] = slot
                order += id
                startSlotInputWorkerLocked(slot)
                if (vd != null) attachFrameCollectorLocked(slot, vd)
                slot
            }
        }
        if (created == null) {
            runCatching { vd?.destroy() }
            return null
        }
        publishSnapshot(forceVisible = true)
        syncCaptureThrottling()
        vd?.requestImmediateFrame()
        return synchronized(lock) { created.toView() }
    }

    /**
     * Parses BOTH explicit multi-virtual-screen commands AND natural independent parallel requests
     * (e.g., "同时查高德路线、美团评分、帮我回复微信") while safely rejecting sequential data-dependent
     * pipelines and coalescing subtasks targeting the same Android package!
     */
    fun detectAndParseParallelRequest(task: String): List<String>? =
        parseParallelRequestStatic(task, shellConnected = app.bgHelper.connected.value)

    /** Sparse screens such as an empty file manager may only have a title and a tool bar. */
    private fun previewHasContent(image:android.graphics.Bitmap,line:IntArray):Boolean {
        if (image.isRecycled) return false
        return runCatchingNonFatal {
            val width=minOf(line.size,image.width)
            val x=(image.width-width)/2
            val base=image.getPixel(x,0)
            var ink=0
            for (row in 1..44) {
                val y=image.height*row/46
                image.getPixels(line,0,width,x,y,width,1)
                for(col in 0 until width step 3) {
                    val px=line[col]
                    if (kotlin.math.abs((px and 255)-(base and 255))>22 ||
                        kotlin.math.abs(((px shr 8) and 255)-((base shr 8) and 255))>22 ||
                        kotlin.math.abs(((px shr 16) and 255)-((base shr 16) and 255))>22) {
                        if (++ink>=8) return@runCatchingNonFatal true
                    }
                }
            }
            false
        }.getOrDefault(false)
    }

    private suspend fun runSlotTask(slot: LiveSlot, onChanged: (() -> Unit)?) {
        val myJob = kotlin.coroutines.coroutineContext[Job]
        val zeroAnimToken = "vscreen_slot_${slot.id}_${System.nanoTime()}"
        val owner = slot.worker
        val gameVetoToken = "vscreen_game_${slot.id}_${System.nanoTime()}"
        var zeroAnimLease = false
        var holdsGameVeto = false
        // A parallel batch has one coordinator, but each display has its own workload.
        // Replaced workers and late cancellations may only release their own request.
        val perfId = "vd/$zeroAnimToken"
        var perfProfile: SolAdpfEngine.BoostProfile? = null
        var perfActive = false
        fun releasePerformance() {
            if (!perfActive) return
            perfActive = false
            SolAdpfEngine.endTaskBoost(perfId)
        }
        try {
            fun isCurrentOwner(): Boolean = synchronized(lock) {
                slot.job === myJob && slots[slot.id] === slot
            }

            fun bump(step: String, logLine: String? = null) {
                val updated = synchronized(lock) {
                    if (slot.job !== myJob || slots[slot.id] !== slot) return@synchronized false
                    slot.lastStep = step
                    if (!logLine.isNullOrBlank()) {
                        slot.appendLog(logLine)
                    }
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                    true
                }
                if (updated) {
                    publishSnapshot()
                    onChanged?.invoke()
                }
            }

            fun writeTerminal(
                status: String,
                summary: String,
                step: String = summary,
                logLine: String? = null,
                appPkgOverride: String? = null,
                forceVisible: Boolean = false,
            ) {
                val updated = synchronized(lock) {
                    if (slot.job !== myJob || slots[slot.id] !== slot) return@synchronized false
                    if (appPkgOverride != null) slot.appPkg = appPkgOverride
                    slot.resultSummary = summary
                    slot.lastExecutionStatus = status
                    slot.status = if (slot.humanTakeover) "human_takeover" else status
                    slot.lastStep = step
                    if (!logLine.isNullOrBlank()) {
                        slot.appendLog(logLine)
                    }
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                    true
                }
                if (updated) {
                    owner?.finish(status, summary)
                    publishSnapshot(forceVisible = if (forceVisible) true else null)
                    syncCaptureThrottling()
                    onChanged?.invoke()
                }
            }

            // Pause cleanly whenever the human takes over this Virtual Screen, immediately restoring animations while human-operated!
            suspend fun awaitNotHumanTakeover() {
                if (owner?.group?.parent != null) {
                    if (app.session.paused.value) releasePerformance()
                    app.session.awaitIfPaused()
                }
                owner?.sync()
                fun resumePerformance() {
                    val profile = perfProfile ?: return
                    if (!perfActive && isCurrentOwner() && !slot.humanTakeover) {
                        perfActive = true
                        SolAdpfEngine.beginTaskBoost(app, perfId, profile)
                    }
                }
                if (!slot.humanTakeover) {
                    resumePerformance()
                    return
                }
                releasePerformance()
                if (zeroAnimLease) {
                    zeroAnimLease = false
                    app.dualDriver.releaseTaskZeroAnimationLease(zeroAnimToken, immediate = true)
                }
                while (slot.humanTakeover) {
                    delay(180L)
                }
                if (owner?.group?.parent != null) app.session.awaitIfPaused()
                resumePerformance()
                if (isCurrentOwner() && !zeroAnimLease && !holdsGameVeto) {
                    zeroAnimLease = app.dualDriver.acquireTaskZeroAnimationLease(zeroAnimToken)
                }
            }

            // Release zero-animation lease immediately while waiting on interactive user confirmation (e.g. payment guard)!
            suspend fun <T> withZeroAnimPausedForConfirmation(block: suspend () -> T): T {
                releasePerformance()
                val hadLease = zeroAnimLease
                if (hadLease) {
                    zeroAnimLease = false
                    app.dualDriver.releaseTaskZeroAnimationLease(zeroAnimToken, immediate = true)
                }
                return try {
                    block()
                } finally {
                    if (hadLease && isCurrentOwner() && !slot.humanTakeover && !zeroAnimLease && !holdsGameVeto) {
                        zeroAnimLease = app.dualDriver.acquireTaskZeroAnimationLease(zeroAnimToken)
                    }
                }
            }

            val (goal, rawVd) = synchronized(lock) { slot.task to slot.vd }
            val vd = rawVd?.takeIf { it.isAlive() }
            bump("正在分析并启动任务…", "开始：${goal.take(40)}")

            val isStandbyOnly = Regex("""^(?:待命|独立虚拟屏|虚拟屏\s*#?\d+\s*待命).*""").matches(goal)
            if (isStandbyOnly) {
                writeTerminal(
                    status = "idle",
                    summary = "",
                    step = if (vd != null) "独立屏 #${vd.displayId} 待命中 · 可直接点滑或派发任务"
                    else "待命中 · 连接无线调试或派发检索任务",
                )
                return
            }

            // Infer target package BEFORE zero-anim acquisition so native/mini-game slots acquire a Game Veto
            // instead of ever crushing `animator_duration_scale` to 0!
            val binding=owner?.group?.bindings?.get(goal)
            if(binding!=null) {
                slot.upstreamContext=binding.upstream
                if(vd==null || app.packageManager.getLaunchIntentForPackage(binding.pkg)==null) {
                    writeTerminal("incomplete","指定应用或虚拟屏暂不可用")
                    return
                }
            }
            val trip = slot.travel
            val lookup=owner?.group?.lookup
            val lane=lookup?.tasks()?.indexOf(goal) ?: -1
            val targetPkg = when {
                binding!=null -> binding.pkg
                trip!=null -> trip.packageFor(goal)
                lookup!=null && lane>=0 -> SolOsAccessibilityService.resolveInstalledPackage(app,lookup.apps[lane],allowPartial=false)?.first.orEmpty()
                else -> inferTargetAppPackage(goal)
            }
            if(lookup!=null && (vd==null || targetPkg.isBlank() || lane<0)) {
                writeTerminal("incomplete", if (vd==null) "独立虚拟屏不可用" else "未安装或无法打开指定应用")
                return
            }
            if(trip!=null && (vd==null || targetPkg.isBlank())) {
                writeTerminal("incomplete", "指定应用或独立虚拟屏不可用")
                return
            }
            var launchedSearch:String?=null
            val openOnly = trip == null && lookup==null && binding?.upstream.isNullOrBlank() && isOpenAppOnlyGoal(goal, targetPkg)
            val missingAppSimpleOpen = targetPkg.isBlank() && isUnresolvedSimpleOpenGoal(goal)
            val isGameSlot = SolGameRuntimeClassifier.isLikelyGameGoal(goal) ||
                (targetPkg.isNotBlank() && SolGameRuntimeClassifier.isStaticGamePackage(app, targetPkg)) ||
                (vd != null && runCatching { vd.isContinuousRenderSurface() }.getOrDefault(false))

            if (vd != null) perfProfile = if (isGameSlot) SolAdpfEngine.BoostProfile.GAME_60HZ_REFLEX
                else SolAdpfEngine.BoostProfile.STANDARD
            awaitNotHumanTakeover()
            if (!isCurrentOwner()) return
            if (isGameSlot) {
                holdsGameVeto = true
                app.dualDriver.acquireGameZeroAnimVeto(gameVetoToken)
            } else if (!zeroAnimLease) {
                zeroAnimLease = app.dualDriver.acquireTaskZeroAnimationLease(zeroAnimToken)
            }

            // TravelRun switches apps per ready node. A failed first app on a shared
            // screen must not terminate the worker before it examines the other app.
            if (vd != null && targetPkg.isNotBlank() && trip==null) {
                awaitNotHumanTakeover()
                if (!isCurrentOwner()) return
                val launchGen = slot.takeoverGeneration.get()
                val d0Fg = SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay()
                    ?.takeIf { it.isNotBlank() } ?: SolOsAccessibilityService.foregroundPkg.value
                if (d0Fg.equals(targetPkg, ignoreCase = true)) {
                    writeTerminal(
                        status = "error",
                        summary = "「$targetPkg」正在主屏前台使用，已避免强行抢占主屏",
                        logLine = "已保护主屏前台应用",
                    )
                    return
                }
                val siblingCandidates = synchronized(lock) {
                    slots.values.mapNotNull { candidate ->
                        val candidateVd = candidate.vd
                        if (candidate.id != slot.id && candidateVd != null && candidate.appPkg.equals(targetPkg, ignoreCase = true)) {
                            candidate to candidateVd
                        } else null
                    }
                }
                val sibling = siblingCandidates.firstOrNull { (_, candidateVd) -> candidateVd.isAlive() }?.first
                if (sibling != null) {
                    writeTerminal(
                        status = "error",
                        summary = "「$targetPkg」已在 ${slotDisplayLabel(sibling)} 运行，已避免跨屏冲突",
                        logLine = "跨屏同包名保护",
                    )
                    return
                }
                if (slot.humanTakeover || launchGen != slot.takeoverGeneration.get()) {
                    awaitNotHumanTakeover()
                    if (!isCurrentOwner()) return
                }
                if (owner?.resumed != true) owner?.step("open_app")
                val launchStartMs = android.os.SystemClock.uptimeMillis()
                val preLaunchHash = vd.computeCurrentPixelHash()
                val inTarget=vd.topPackage().equals(targetPkg,true)
                if(!inTarget && binding==null && lookup==null && owner?.resumed!=true) {
                    val plan=ai.sol.next.core.agent.LocalScreenAgent.parse(goal)
                    val query=plan?.directQuery
                    if(plan!=null && query!=null) {
                        val intent=SolSearchLaunch.intent(app,plan.steps.first().target,targetPkg,query)
                        if(intent!=null && isCurrentOwner() && !slot.humanTakeover &&
                            launchGen==slot.takeoverGeneration.get() && owner?.bus?.hasPending()!=true &&
                            SolSearchLaunch.launch(vd,intent)) launchedSearch=query
                    }
                }
                var launched = inTarget || launchedSearch!=null || vd.startApp(targetPkg)
                if(!launched) {
                    // An error acknowledgement can race a successful Android launch.
                    val observed=vd.topPackage()
                    launched=observed.equals(targetPkg,true)
                    if(!launched && observed.isNotBlank() && isCurrentOwner() && !slot.humanTakeover &&
                        launchGen==slot.takeoverGeneration.get() && owner?.bus?.hasPending()!=true && vd.isAlive()) {
                        kotlinx.coroutines.yield()
                        val current=vd.topPackage()
                        val frontNow=SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay()
                            ?.takeIf { it.isNotBlank() } ?: SolOsAccessibilityService.foregroundPkg.value
                        val others=synchronized(lock) { slots.values.filter { it!==slot }.mapNotNull { it.vd } }
                        val inUse=frontNow.equals(targetPkg,true) || others.any {
                            it.isAlive() && it.topPackage().equals(targetPkg,true)
                        }
                        launched=current.equals(targetPkg,true)
                        if(!launched && current==observed && !inUse && isCurrentOwner() && !slot.humanTakeover &&
                            launchGen==slot.takeoverGeneration.get() && owner?.bus?.hasPending()!=true) {
                            bump("目标应用尚未启动，正在重新请求一次…","核对前台后重试启动")
                            launched=vd.startApp(targetPkg) || vd.topPackage().equals(targetPkg,true)
                        }
                    }
                }
                if (!launched) {
                    writeTerminal(
                        status = "error",
                        summary = "无法在虚拟屏 #${vd.displayId} 启动 $targetPkg（目标应用未落入该虚拟屏）",
                        appPkgOverride = "",
                    )
                    return
                }
                SolOsAccessibilityService.registerVirtualDisplayGeometry(vd.displayId, vd.width, vd.height)
                if (SolDualDisplayDriver.SAFE_PACKAGE_REGEX.matches(targetPkg)) {
                    scope.launch { runCatching { app.bgHelper.runShellCommand("__sol_antifreeze_keepalive__:$targetPkg") } }
                }
                bump("已在虚拟屏 #${vd.displayId} 启动应用，正在核验前台窗口…", "启动应用：$targetPkg")
                var verifiedFg = ""
                val verifyDeadlineMs = android.os.SystemClock.uptimeMillis() + 4_500L
                var tick = 0
                while (android.os.SystemClock.uptimeMillis() < verifyDeadlineMs) {
                    tick++
                    // Event-driven first-frame wait (exits immediately when the launched app renders;
                    // gives heavy cold-launching apps like Douyin Lite / Meituan / Taobao up to 4.5s on secondary VDs!)
                    val remaining = (verifyDeadlineMs - android.os.SystemClock.uptimeMillis()).coerceAtLeast(80L)
                    val waitBudget = minOf(if (tick <= 2) 180L else 240L, remaining)
                    runCatchingNonFatal {
                        vd.waitForFreshFrameResultSince(
                            actionTimestampMs = launchStartMs,
                            previousPixelHash = if (tick == 1) preLaunchHash else 0L,
                            requireVisualDelta = false,
                            timeoutMs = waitBudget,
                        )
                    }
                    if (!isCurrentOwner()) return
                    val curFg = vd.topPackage().trim().ifBlank {
                        SolOsAccessibilityService.foregroundPackageForDisplay(vd.displayId).trim()
                    }
                    if (curFg.equals(targetPkg, ignoreCase = true)) {
                        verifiedFg = curFg
                        vd.requestImmediateFrame()
                        break
                    }
                    delay(100L)
                }
                if (verifiedFg.isBlank()) {
                    val lastCheck = vd.topPackage().trim().ifBlank {
                        SolOsAccessibilityService.foregroundPackageForDisplay(vd.displayId).trim()
                    }
                    verifiedFg = lastCheck.takeIf { it.equals(targetPkg, ignoreCase = true) }.orEmpty()
                }
                if (verifiedFg.isBlank()) {
                    val observed = vd.topPackage().trim()
                    val msg = if (observed.isNotBlank()) {
                        "目标应用 $targetPkg 未能在虚拟屏 #${vd.displayId} 前台就绪（当前前台为 $observed）"
                    } else {
                        "目标应用 $targetPkg 未能在虚拟屏 #${vd.displayId} 前台就绪（可能仍在主屏或被系统拦截）"
                    }
                    writeTerminal(
                        status = "error",
                        summary = msg,
                        logLine = "启动核验未通过：$targetPkg",
                        appPkgOverride = observed,
                    )
                    return
                }
                synchronized(lock) {
                    if (slot.job === myJob && slots[slot.id] === slot) {
                        slot.appPkg = verifiedFg
                        slot.nextFrameVersion()
                        slot.updatedAtMs = System.currentTimeMillis()
                    }
                }
                publishSnapshot()
                onChanged?.invoke()
                if (openOnly && owner?.bus?.hasPending() != true) {
                    // Splash windows can immediately hand off to another app (e.g. an account picker).
                    // Confirm both a nonblank preview and the target foreground after launch.
                    val deadline = android.os.SystemClock.uptimeMillis() + 2400L
                    var ready=false
                    val line=IntArray(512)
                    do {
                        awaitNotHumanTakeover()
                        if (!isCurrentOwner()) return
                        val image=vd.liveFrames.value
                        val painted=image!=null && !vd.isSecureProtected && previewHasContent(image,line)
                        val age=android.os.SystemClock.uptimeMillis()-launchStartMs
                        if (painted && age>=200L) {
                            val top=vd.topPackage()
                            if(top.isNotBlank() && !top.equals(targetPkg,true)) break
                            if(top.equals(targetPkg,true)) { ready=true;break }
                        }
                        vd.requestImmediateFrame()
                        delay(32L)
                    } while (android.os.SystemClock.uptimeMillis()<deadline)
                    if (!ready || owner?.bus?.hasPending() == true) {
                        writeTerminal("incomplete", "应用已启动，画面或前台状态仍需确认，请检查此屏。")
                        return
                    }
                    writeTerminal(
                        status = "done",
                        summary = "✓ 已在虚拟屏 #${vd.displayId} 打开 $verifiedFg",
                        logLine = "已就绪：$verifiedFg",
                    )
                    return
                }
            } else if (vd != null && missingAppSimpleOpen && trip==null) {
                writeTerminal(
                    status = "error",
                    summary = "本机未找到对应应用，请检查是否已安装",
                    logLine = "未找到目标应用",
                )
                return
            }

            awaitNotHumanTakeover()
            if (!isCurrentOwner()) return

            // 2) Execute REAL scoped automation steps inside this slot's VirtualDisplay (including follow-up
            //    commands on an existing slot where targetPkg is blank -> inherit live topPackage or slot.appPkg!).
            val effectivePkg = targetPkg.ifBlank {
                if (vd != null) {
                    runCatchingNonFatal { vd.topPackage().trim() }.getOrDefault("").ifBlank { slot.appPkg.trim() }
                } else {
                    ""
                }
            }
            if (vd != null && (effectivePkg.isNotBlank() || app.hasConfiguredModelApi())) {
                if (effectivePkg.isNotBlank() && trip==null) {
                    synchronized(lock) {
                        if (slot.job === myJob && slots[slot.id] === slot && slot.appPkg.isBlank()) {
                            slot.appPkg = effectivePkg
                        }
                    }
                }
                val scopedGoal=if(lookup!=null && lookup.subject.isBlank()) {
                    bump("应用已就绪，等待共同查询条件",null)
                    val subject=withZeroAnimPausedForConfirmation { owner?.group?.sharedAnswer?.await() }
                    if(subject.isNullOrBlank()) {
                        writeTerminal("incomplete","尚未收到查询对象，未执行搜索")
                        return
                    }
                    awaitNotHumanTakeover()
                    if(!isCurrentOwner()) return
                    if(vd.topPackage()!=targetPkg || owner?.bus?.hasPending()==true) {
                        writeTerminal("incomplete","等待期间目标已变化，请核对当前应用")
                        return
                    }
                    val resolved=lookup.tasks(subject)[lane]
                    slot.task=resolved
                    owner?.bindSubject(resolved)
                    resolved
                } else goal
                val stepOutcome = executeVirtualDisplayTaskSteps(
                    slot = slot,
                    vd = vd,
                    goal = scopedGoal,
                    launchedSearch = launchedSearch,
                    targetPkg = effectivePkg,
                    bump = ::bump,
                    awaitNotHumanTakeover = ::awaitNotHumanTakeover,
                    awaitConfirmationWithLeaseReleased = { title, detail ->
                        withZeroAnimPausedForConfirmation {
                            app.session.requestConfirmation(title = title, detail = detail)
                        }
                    },
                )
                if (stepOutcome != null) {
                    val stepHeader = when (stepOutcome.status) {
                        "done" -> "✓ 任务完成"
                        "incomplete" -> "⚠ 步骤未全部完成"
                        else -> "✕ 执行未完成"
                    }
                    writeTerminal(
                        status = stepOutcome.status,
                        summary = stepOutcome.summary,
                        step = stepHeader,
                        logLine = stepOutcome.summary.lineSequence().firstOrNull()?.take(48),
                    )
                    return
                }
            }

            // 3) Parallel live web/search/tool execution — strictly gated on opt-in builtin_search plugin!
            val isSearchLike = Regex("""(?:^|\s|里|上|中)(?:search|research|查|搜|搜索|检索|比价|找)""", RegexOption.IGNORE_CASE)
                .containsMatchIn(goal)
            if ((owner == null || (targetPkg.isBlank() && ai.sol.next.core.graph.SolMultiTaskSplitter.extractTargetAppKey(goal) == null && !goal.startsWith("打开"))) && isSearchLike && app.universalPlugins.isPluginEnabled("builtin_search")) {
                bump("正在检索资料…")
                val res = app.searchEngine.search(goal)
                awaitNotHumanTakeover()
                if (!isCurrentOwner()) return
                if (res.ok && res.hits.isNotEmpty()) {
                    val top = res.hits.take(4)
                    val summary = top.joinToString("\n") { "• ${it.title}：${it.snippet.take(70)}" }
                    synchronized(lock) {
                        if (slot.job === myJob && slots[slot.id] === slot) {
                            top.forEach { slot.appendLog("• ${it.title.take(34)}") }
                        }
                    }
                    writeTerminal(
                        status = "done",
                        summary = summary,
                        step = "✓ 已整理 ${res.hits.size} 条结果（${res.elapsedMs}ms）",
                    )
                } else {
                    val err = res.error.ifBlank { "未找到搜索结果" }
                    writeTerminal(status = "error", summary = err)
                }
            } else if (vd == null) {
                writeTerminal(
                    status = "idle",
                    summary = "当前为并行工作屏：连接无线调试助手后可在真机独立屏操作 App",
                    step = "连接无线调试后可启动真机 App",
                )
            } else {
                val fg = vd.topPackage().orEmpty()
                val verified = effectivePkg.isNotBlank() && fg.equals(effectivePkg, ignoreCase = true)
                val summary = if (verified) {
                    "已在虚拟屏 #${vd.displayId} 运行 $fg（配置模型 API 后可自动多步操控，或轻触画面人工接管）"
                } else {
                    "独立屏 #${vd.displayId} 已就绪，可轻触画面人工接管或派发新指令"
                }
                // Honest status: launching an app for a multi-step goal without an LLM API is incomplete, not done!
                val finalStatus = if (verified && openOnly && owner?.bus?.hasPending() != true) "done" else if (verified) "incomplete" else "idle"
                writeTerminal(status = finalStatus, summary = summary)
            }
        } catch (cancel: CancellationException) {
            val updated = synchronized(lock) {
                if (slot.job === myJob && slots[slot.id] === slot) {
                    slot.lastExecutionStatus = "cancelled"
                    slot.status = if (slot.humanTakeover) "human_takeover" else "cancelled"
                    slot.lastStep = "已停止"
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                    true
                } else {
                    false
                }
            }
            if (updated) {
                publishSnapshot()
                syncCaptureThrottling()
            }
            throw cancel
        } catch (t: Throwable) {
            owner?.finish("error", "")
            val errMsg = "执行中断：${t.message.orEmpty().take(48)}"
            val updated = synchronized(lock) {
                if (slot.job === myJob && slots[slot.id] === slot) {
                    slot.lastExecutionStatus = "error"
                    slot.status = if (slot.humanTakeover) "human_takeover" else "error"
                    slot.lastStep = errMsg
                    slot.resultSummary = errMsg
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                    true
                } else {
                    false
                }
            }
            if (updated) {
                publishSnapshot()
                syncCaptureThrottling()
            }
        } finally {
            releasePerformance()
            zeroAnimLease = false
            runCatching { app.dualDriver.releaseTaskZeroAnimationLease(zeroAnimToken) }
            if (holdsGameVeto) {
                holdsGameVeto = false
                runCatching { app.dualDriver.releaseGameZeroAnimVeto(gameVetoToken) }
            }
        }
    }

    /**
     * Scoped per-VirtualDisplay automation loop (runs strictly on [vd.displayId] without touching Display 0
     * or other concurrent virtual screens):
     *  1. Fast deterministic in-app search execution when a search keyword is present (UI tree + OCR search box),
     *     verifying every tap/type/enter Boolean result and guarding against human takeover races.
     *  2. Bounded multi-step LLM vision/UI-tree loop with payment-only confirmation guard, takeover generation
     *     fencing before every gesture, and honest `done`/`incomplete`/`error` completion reporting.
     */
    private fun isolatedDriver(
        slot:LiveSlot, currentSlotVd:()->SolVirtualDisplay?, awaitNotHumanTakeover:suspend ()->Unit,
        awaitConfirmationWithLeaseReleased:suspend (String,String)->Boolean,
    ) = SolDualDisplayDriver(
            context = app,
            helperHub = app.bgHelper,
            settings = app.settings,
            localVirtualScreen = null,
            onVirtualFramesSource = {},
            onVirtualStateChanged = { _, pkg ->
                if (pkg.isNotBlank()) {
                    synchronized(lock) {
                        if (slots[slot.id] === slot) slot.appPkg = pkg
                    }
                }
            },
            onRequestConfirmation = { title, detail ->
                awaitConfirmationWithLeaseReleased(title, "虚拟屏 #${currentSlotVd()?.displayId ?: slot.index} · $detail")
            },
            onReconnectHelper = { false },
            callRuntimeProvider = { null },
            meshProvider = { app.mesh },
            anchorCache = app.dualDriver.sharedAnchorCache,
            credentialVault = app.dualDriver.sharedCredentialVault,
            foldableTracker = app.dualDriver.sharedFoldableTracker,
            negativeStore = app.dualDriver.sharedNegativeStore,
            pinnedVirtualDisplayProvider = { currentSlotVd() },
            isIsolatedPoolSlot = true,
            slotBeforeActionGate = { awaitNotHumanTakeover() },
            slotRespawnProvider = { stalledVd, reason -> respawnSlotVirtualDisplay(stalledVd, reason) },
        )

    private suspend fun executeVirtualDisplayTaskSteps(
        launchedSearch: String?,
        slot: LiveSlot,
        vd: SolVirtualDisplay,
        goal: String,
        targetPkg: String,
        bump: (String, String?) -> Unit,
        awaitNotHumanTakeover: suspend () -> Unit,
        awaitConfirmationWithLeaseReleased: suspend (title: String, detail: String) -> Boolean,
    ): StepLoopOutcome? {
        fun takeoverChangedSince(gen: Long): Boolean =
            slot.humanTakeover || gen != slot.takeoverGeneration.get()

        fun currentSlotVd(): SolVirtualDisplay? {
            val active = synchronized(lock) { slot.vd }
            if (active != null && active.isAlive()) return active
            return vd.takeIf { it.isAlive() }
        }

        suspend fun enforcePaymentGuardIfNeeded(
            activeVd: SolVirtualDisplay,
            toolName: String,
            actionLabel: String,
            screenText: String,
        ): Boolean {
            if (app.settings.allowSensitivePayment.value) return true
            val curPkg = runCatchingNonFatal { activeVd.topPackage().trim() }.getOrDefault("").ifBlank { targetPkg }
            val decision = SolSensitiveGuard.evaluateAction(
                toolName = toolName,
                actionText = actionLabel,
                currentPackage = curPkg,
                screenText = screenText,
                policy = app.settings.currentSensitivePolicy(),
            )
            if (decision != null &&
                decision.category == SolSensitiveGuard.SensitiveCategory.PAYMENT &&
                decision.requiresConfirmation
            ) {
                bump("等待确认付款操作…", "安全拦截：${decision.detail.take(40)}")
                val approved = awaitConfirmationWithLeaseReleased(
                    decision.title,
                    "虚拟屏 #${activeVd.displayId} · ${decision.detail}",
                )
                return approved
            }
            return true
        }

        val bound=slot.worker?.group?.bindings?.get(goal)
        if(bound!=null && bound.upstream.isNotBlank()) {
            if(!app.hasConfiguredModelApi()) return StepLoopOutcome("incomplete","已收到前置结果，处理关联内容需要配置模型")
            return runFullGroundedAgentOnSlot(slot,vd,goal,targetPkg,false,null,::currentSlotVd,bump,
                awaitNotHumanTakeover,awaitConfirmationWithLeaseReleased)
        }
        val travel=slot.travel
        if(travel!=null) {
            val worker=slot.worker
            val driver=isolatedDriver(slot,::currentSlotVd,awaitNotHumanTakeover,awaitConfirmationWithLeaseReleased)
            return try {
                val result=travel.process(goal,driver,vd.displayId,slot.id,gate={
                    awaitNotHumanTakeover()
                    slots[slot.id]===slot && slot.worker===worker && slot.vd===vd && vd.isAlive() &&
                        !slot.humanTakeover && worker?.bus?.hasPending()!=true
                },progress={ label -> worker?.step(label); bump(label,null) },
                generation={ slot.takeoverGeneration.get() },activate=activate@{ pkg ->
                    awaitNotHumanTakeover()
                    val generation=slot.takeoverGeneration.get()
                    fun ownsDisplay()=slots[slot.id]===slot && slot.worker===worker && slot.vd===vd && vd.aliveCached &&
                        !slot.humanTakeover && slot.takeoverGeneration.get()==generation &&
                        worker?.bus?.hasPending()!=true
                    if(!ownsDisplay() || !SolDualDisplayDriver.SAFE_PACKAGE_REGEX.matches(pkg))
                        return@activate "当前屏幕或目标应用已变化"
                    val foreground=SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay()
                        ?.takeIf { it.isNotBlank() } ?: SolOsAccessibilityService.foregroundPkg.value
                    if(foreground.equals(pkg,true)) return@activate "应用正在主屏使用，未抢占主屏"
                    val siblings=synchronized(lock) { slots.values.filter { it!==slot }.mapNotNull { other ->
                        other.vd?.let { other to it }
                    } }
                    for((other,display) in siblings) {
                        if(!display.isAlive() || !display.topPackage().equals(pkg,true)) continue
                        // A released peer from this exact trip may hand its app to the surviving
                        // worker. Never take it from another run or a user-controlled screen.
                        val released=synchronized(lock) {
                            slots[other.id]===other && other.vd===display && other.travel===travel &&
                                other.worker?.group===worker?.group && !other.humanTakeover &&
                                other.job?.isCompleted==true && other.status in RECLAIMABLE_STATUSES
                        }
                        if(!released) return@activate "应用正在其他虚拟屏使用，未跨屏抢占"
                    }
                    if(!ownsDisplay()) return@activate "当前屏幕已变化"
                    val already=vd.topPackage().equals(pkg,true)
                    val requestedAt=android.os.SystemClock.uptimeMillis()
                    if(!already) vd.startApp(pkg)
                    // Even an unsuccessful launch acknowledgement can precede a real window.
                    // Verify the actual foreground instead of issuing another launch.
                    val verified=kotlinx.coroutines.withTimeoutOrNull(4500L) {
                        while(ownsDisplay() && !vd.topPackage().equals(pkg,true)) delay(55L)
                        ownsDisplay() && vd.topPackage().equals(pkg,true)
                    }==true
                    if(!verified) return@activate "指定应用未在该虚拟屏前台就绪"
                    if(!already) vd.waitForFreshFrameSince(requestedAt,0L,650L)
                    if(!ownsDisplay() || !vd.topPackage().equals(pkg,true))
                        return@activate "切换后未能核实应用窗口"
                    synchronized(lock) {
                        if(!ownsDisplay()) "当前屏幕已变化" else {
                            slot.appPkg=pkg
                            slot.updatedAtMs=System.currentTimeMillis()
                            null
                        }
                    }
                })
                StepLoopOutcome(if(result) "done" else "incomplete",travel.summary(goal))
            } finally { driver.shutdownIsolatedSlot() }
        }
        val feed=ai.sol.next.core.agent.FeedBrowse.parse(goal)
        val plan=ai.sol.next.core.agent.LocalScreenAgent.parse(goal)
        if (feed!=null) {
            val worker=slot.worker
            val generation=slot.takeoverGeneration.get()
            val driver=isolatedDriver(slot,::currentSlotVd,awaitNotHumanTakeover,awaitConfirmationWithLeaseReleased)
            val result=try {
                app.deviceExecution.browse(feed,driver,targetPkg,vd.displayId,gate={
                    awaitNotHumanTakeover()
                    slot.worker===worker && currentSlotVd()===vd && generation==slot.takeoverGeneration.get() &&
                        !slot.humanTakeover && worker?.bus?.hasPending()!=true
                },progress={ text -> worker?.step(text);bump(text,null) })
            } finally { driver.shutdownIsolatedSlot() }
            if(result!=null) return StepLoopOutcome(if(result.verified)"done" else "incomplete",result.reply)
        }
        val searchOnly=plan?.steps?.filterNot { it.verb==ai.sol.next.core.agent.LocalScreenAgent.Verb.OPEN }
            ?.singleOrNull()?.takeIf {it.verb==ai.sol.next.core.agent.LocalScreenAgent.Verb.SEARCH}
        if (plan!=null && searchOnly==null && (plan.steps.size>1 || !app.hasConfiguredModelApi()) &&
            plan.steps.any { it.verb!=ai.sol.next.core.agent.LocalScreenAgent.Verb.OPEN }) {
            val initialOwner=slot.worker
            val initialGeneration=slot.takeoverGeneration.get()
            val localDriver=isolatedDriver(slot,::currentSlotVd,awaitNotHumanTakeover,awaitConfirmationWithLeaseReleased)
            val outcome=try {
                app.deviceExecution.execute(plan,localDriver,targetPkg.takeIf { it.isNotBlank() },vd.displayId,{
                    awaitNotHumanTakeover()
                    initialGeneration==slot.takeoverGeneration.get() && initialOwner===slot.worker &&
                        initialOwner?.bus?.hasPending()!=true && currentSlotVd()===vd
                }) { label ->
                    initialOwner?.step(label)
                    bump(label,null)
                }
            } finally { localDriver.shutdownIsolatedSlot() }
            if (outcome!=null) return StepLoopOutcome(if(outcome.verified)"done" else "incomplete",outcome.reply)
        }
        // Never infer a text-entry action from "find", "check", price inquiries or a follow-up clause.
        val searchKeyword=searchOnly?.target ?: goal.takeIf { isPureSearchGoal(it) &&
            EXPLICIT_SEARCH_VERB_RE.containsMatchIn(it) }?.let(::extractInAppSearchKeyword)
        val pureSearch=searchOnly!=null || isPureSearchGoal(goal)
        var didDeterministicSearch=false
        if(!searchKeyword.isNullOrBlank() && targetPkg.isNotBlank() &&
            ai.sol.next.core.agent.LocalScreenAgent.parse("搜索 "+searchKeyword)?.steps?.size==1) {
            awaitNotHumanTakeover()
            val worker=slot.worker
            val generation=slot.takeoverGeneration.get()
            val owner=app.auth.account.value?.uid
            val thread=app.conversations.activeThread().id
            fun owns():Boolean = slots[slot.id]===slot && slot.vd===vd && slot.worker===worker &&
                !takeoverChangedSince(generation) && worker?.bus?.hasPending()!=true && vd.aliveCached &&
                app.auth.account.value?.uid==owner && app.conversations.activeThread().id==thread
            if(!owns())return StepLoopOutcome("incomplete","任务或画面已变化，未提交搜索。")
            val driver=isolatedDriver(slot,::currentSlotVd,awaitNotHumanTakeover,awaitConfirmationWithLeaseReleased)
            try {
                bump("正在核对应用内搜索框…",null)
                val initial=driver.captureControlPage()
                if(initial!=null && initial.displayId==vd.displayId && initial.pkg==targetPkg) {
                    val result=ai.sol.next.core.agent.VerifiedSearch.run(initial,searchKeyword,driver,gate={owns()},
                        directRequested=launchedSearch==searchKeyword,
                        learning=app.deviceExecution.learnedContext(targetPkg),
                        enter={owns() && vd.topPackage()==targetPkg && owns() && vd.injectKey(KeyEvent.KEYCODE_ENTER)})
                    if(!owns())return StepLoopOutcome("incomplete","任务已变更，搜索结果待核对。")
                    if(result.started && result.evidence==null)
                        return StepLoopOutcome("incomplete",result.reason)
                    if(result.evidence!=null) {
                        didDeterministicSearch=true
                        if(pureSearch)return StepLoopOutcome("done","搜索结果 · "+
                            ai.sol.next.core.privacy.SolPrivacyRedactor.redactStrict(result.evidence.orEmpty()).take(600))
                    }
                }
            } finally { driver.shutdownIsolatedSlot() }
        }
        if(!app.hasConfiguredModelApi())return if(searchKeyword!=null)
            StepLoopOutcome("incomplete","未定位可核验的搜索结果。") else null

        // 100% MAIN-VIRTUAL-SCREEN TASK-COMPLETION PARITY:
        // Run the EXACT SAME full-capability `SolGroundedAgent` + isolated `SolDualDisplayDriver` on EVERY
        // single one of the 4 Virtual Screens (full 10+ typed tools, ui_action_chain, ui_tap_sequence,
        // ui_inspect 2x ROI zoom, multi-touch/drag/pinch, SolUniversalVisualBridge multimodal vision,
        // SolGameBrainEngine, SolAppPlaybookAtlas, TitansMemory, WorldModel, RSI, payment guard & unbounded steps!).
        return runFullGroundedAgentOnSlot(
            slot = slot,
            initialVd = vd,
            goal = goal,
            targetPkg = targetPkg,
            didDeterministicSearch = didDeterministicSearch,
            searchKeyword = searchKeyword,
            currentSlotVd = ::currentSlotVd,
            bump = bump,
            awaitNotHumanTakeover = awaitNotHumanTakeover,
            awaitConfirmationWithLeaseReleased = awaitConfirmationWithLeaseReleased,
        )
    }

    /**
     * Runs a dedicated full-capability [ai.sol.next.core.agent.SolGroundedAgent] pinned strictly to
     * [slot]'s [SolVirtualDisplay], delivering 100% identical task-completion power to the Main Virtual Screen
     * while remaining completely isolated from Display 0 and sibling virtual screens!
     */
    private suspend fun runFullGroundedAgentOnSlot(
        slot: LiveSlot,
        initialVd: SolVirtualDisplay,
        goal: String,
        targetPkg: String,
        didDeterministicSearch: Boolean,
        searchKeyword: String?,
        currentSlotVd: () -> SolVirtualDisplay?,
        bump: (String, String?) -> Unit,
        awaitNotHumanTakeover: suspend () -> Unit,
        awaitConfirmationWithLeaseReleased: suspend (title: String, detail: String) -> Boolean,
    ): StepLoopOutcome {
        fun liveDisplayId(): Int = (currentSlotVd() ?: initialVd).displayId
        val slotDriver=isolatedDriver(slot,currentSlotVd,awaitNotHumanTakeover,awaitConfirmationWithLeaseReleased)
        val slotAgent = app.createGroundedAgentForOs(
            rawOs = slotDriver,
            onAskUserOverride = { question, options, allowFreeText, needManualAction ->
                // Slot-scoped interactive prompt: cancelling or stopping this slot NEVER calls app.session.stopCurrent() on Main!
                bump("💬 等待你的回复：${question.take(40)}", "💬 [${slot.title}] ${question.take(64)}")
                val reply = ai.sol.next.interaction.SolTaskInteractionHub.awaitUserReply(
                    context = app,
                    turnId = "slot_${slot.id}",
                    taskTitle = "${slot.title} · ${goal.take(24)}",
                    question = "[${slot.title}] $question",
                    options = options,
                    allowFreeText = allowFreeText,
                    needManualAction = needManualAction,
                    isAppInForeground = { app.session.appInForeground.value },
                )
                val isStopChoice = ai.sol.next.interaction.SolTaskInteractionHub.isStopOption(reply.text)
                if (reply.cancelled || isStopChoice) {
                    bump("已停止本虚拟屏等待", "⏹ [${slot.title}] 取消/停止交互（主会话不受影响）")
                    null
                } else {
                    val answer = reply.text.ifBlank { "继续执行" }
                    bump("✓ 收到回复「${answer.take(24)}」，继续执行…", "✓ 回复：${answer.take(48)}")
                    answer
                }
            },
        )
        val worker = slot.worker
        val steerBus = worker?.bus ?: ai.sol.next.core.graph.LiveSteerBus(rootGoal = goal)
        val prior = worker?.history().orEmpty()
        val checkpoint = worker?.record
        val upstream = synchronized(lock) { slot.upstreamContext.trim() }
        val contextAppendix = buildString {
            appendLine("【多虚拟屏独立执行环境】当前运行在独立虚拟屏 #${slot.index}（Android Display #${liveDisplayId()}）。所有操作仅作用于本虚拟屏，严禁假定切换主屏。")
            if (targetPkg.isNotBlank()) {
                appendLine("当前虚拟屏已打开/目标应用：$targetPkg。")
            }
            if (didDeterministicSearch && !searchKeyword.isNullOrBlank()) {
                appendLine("已在本屏提交应用内搜索「$searchKeyword」，请直接基于当前搜索结果页面继续完成后续目标。")
            }
            if (worker != null) {
                appendLine("只完成当前子任务。查询需提供来源、适用条件和可复查的结果，标明缺失项。仅提交搜索不等于已查到。询价默认只读，向他人发消息或下单需用户单独确认。用 task_note 记录已核验进展。")
                if (worker.resumed) appendLine("中断后继续。先检查当前页面和已完成项，禁止重放已提交的操作，状态不明确先询问。")
            }
            if (upstream.isNotBlank()) {
                appendLine("【跨屏接力上游结果】\n$upstream")
            }
        }.trim()

        val checkQuote = ai.sol.next.core.graph.TaskEvidence.requiresQuote(goal)
        val observed = StringBuilder()
        var completedText = ""
        var completedVerified = false
        var terminalFailure = ""
        var stepCounter = 0
        var lastUsefulProgress = ""

        try {
            bump("正在启动满血智能体…", "虚拟屏 #${slot.index} 接入主屏同级内核")
            slotAgent.execute(
                userIntent = goal,
                history = emptyList(),
                imageBase64Png = null,
                imageMime = "image/jpeg",
                modelAlias = SolMeshClient.DEFAULT_MODEL,
                steerBus = steerBus,
                taskGoal = goal,
                systemContextAppendix = contextAppendix,
                initialNotes = checkpoint?.notes.orEmpty(),
                onNoteUpdated = { k, v -> worker?.note(k, v) },
                peerObservations = if (worker == null) null else ({
                    (worker.peers() + "\n" + prior).trim()
                }),
                pauseGate = { awaitNotHumanTakeover() },
            ).collect { ev ->
                when (ev) {
                    is ai.sol.next.core.graph.CognitiveEvent.System0Hit -> {
                        bump("本机直达：${ev.skillTitle}", "⚡ 直达：${ev.skillTitle}")
                    }
                    is ai.sol.next.core.graph.CognitiveEvent.ToolStarted -> {
                        stepCounter++
                        worker?.step(ev.name)
                        val argSnippet = ev.args.take(32).trim()
                        val msg = if (argSnippet.isNotBlank()) {
                            "第 $stepCounter 步 · ${ev.name}($argSnippet)"
                        } else {
                            "第 $stepCounter 步 · ${ev.name}"
                        }
                        lastUsefulProgress = msg
                        bump(msg, "▶ $msg")
                    }
                    is ai.sol.next.core.graph.CognitiveEvent.ToolFinished -> {
                        if (checkQuote && ev.name in setOf("ui_read","ui_inspect","ui_scroll","ui_find","ui_dump","read_screen")) {
                            observed.appendLine(ev.output.take(1600))
                            if (observed.length > 7600) observed.delete(0, observed.length - 7600)
                        }
                        val firstLine = ev.output.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim().take(48)
                        if (firstLine.isNotBlank()) {
                            lastUsefulProgress = firstLine
                            bump(firstLine, "✓ $firstLine")
                        }
                        if (ev.name == "app_open") {
                            val liveTop = runCatchingNonFatal { currentSlotVd()?.topPackage().orEmpty().trim() }.getOrDefault("")
                            if (liveTop.isNotBlank()) {
                                synchronized(lock) {
                                    if (slots[slot.id] === slot) slot.appPkg = liveTop
                                }
                            }
                        }
                    }
                    is ai.sol.next.core.graph.CognitiveEvent.PhaseProgress -> {
                        val txt = ev.summary.take(36).ifBlank { ev.phaseLabel }
                        if (txt.isNotBlank()) bump("${ev.phaseLabel} · $txt", null)
                    }
                    is ai.sol.next.core.graph.CognitiveEvent.ProgressHint -> {
                        if (ev.message.isNotBlank()) bump(ev.message.take(40), ev.message.take(48))
                    }
                    is ai.sol.next.core.graph.CognitiveEvent.ConfirmationNeeded -> {
                        val note = when (ev.approved) {
                            true -> "✓ 已确认：${ev.title}"
                            false -> "✕ 已取消：${ev.title}"
                            null -> "⚠ 等待确认：${ev.title}"
                        }
                        bump(note, note)
                    }
                    is ai.sol.next.core.graph.CognitiveEvent.Completed -> {
                        completedText = ev.finalText.trim()
                        completedVerified = ev.verified
                    }
                    is ai.sol.next.core.graph.CognitiveEvent.Failed -> {
                        terminalFailure = SolMeshClient.friendlyErrorMessage(ev.message)
                    }
                    else -> Unit
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            terminalFailure = t.message?.take(80).orEmpty().ifBlank { "执行过程发生异常" }
        } finally {
            slotDriver.shutdownIsolatedSlot()
        }

        if (completedVerified && checkQuote) {
            val proof = currentSlotVd()?.captureScreenSnapshot(overlaySomBoxes = false)
            observed.appendLine(proof?.ocrText.orEmpty().take(3600))
            if (!ai.sol.next.core.graph.TaskEvidence.quoteSupported(completedText, observed.toString())) {
                completedVerified = false
                completedText = "金额缺少可核验的页面依据，请复查。\n" + completedText
            }
        }
        return when {
            completedText.isNotBlank() -> StepLoopOutcome(
                status = ai.sol.next.core.graph.SolTeamJournal.agentState(
                    completedVerified, steerBus.hasPending(), terminalFailure),
                summary = completedText,
            )
            terminalFailure.isNotBlank() -> StepLoopOutcome("error", terminalFailure)
            stepCounter > 0 -> StepLoopOutcome(
                "incomplete",
                "已在虚拟屏 #${liveDisplayId()} 执行 $stepCounter 步（${lastUsefulProgress.ifBlank { "可继续派发或接管" }}）",
            )
            else -> StepLoopOutcome("incomplete", "已在虚拟屏 #${liveDisplayId()} 就绪：$goal")
        }
    }

    @Suppress("UNUSED_PARAMETER", "unused")
    private suspend fun legacySlotStepLoopReference(
        slot: LiveSlot,
        vd: SolVirtualDisplay,
        goal: String,
        targetPkg: String,
        bump: (String, String?) -> Unit,
        awaitNotHumanTakeover: suspend () -> Unit,
        awaitConfirmationWithLeaseReleased: suspend (title: String, detail: String) -> Boolean,
    ): StepLoopOutcome? {
        fun takeoverChangedSince(gen: Long): Boolean =
            slot.humanTakeover || gen != slot.takeoverGeneration.get()

        fun currentSlotVd(): SolVirtualDisplay? {
            val active = synchronized(lock) { slot.vd }
            if (active != null && active.isAlive()) return active
            return vd.takeIf { it.isAlive() }
        }

        suspend fun enforcePaymentGuardIfNeeded(
            activeVd: SolVirtualDisplay,
            toolName: String,
            actionLabel: String,
            screenText: String,
        ): Boolean = true

        val isRewardOrContinuous = isContinuousRewardTaskGoal(goal)
        val deterministicAttemptFailed = false
        val maxSteps = computeSlotStepBudget(goal)
        val nativeVisionSupported = runCatchingNonFatal {
            app.mesh.isNativeVisionSupported(SolMeshClient.DEFAULT_MODEL)
        }.getOrDefault(false)
        val slotPlaybookBlock = runCatchingNonFatal {
            app.skillBook.formatMatchedPlaybookBlock(
                intent = goal,
                currentPkg = targetPkg,
                maxChars = 720,
                rsiCompiler = app.rsi,
            )
        }.getOrDefault("")
        val history = ArrayList<String>(maxSteps.coerceAtMost(64))
        fun recordSlotLearnedTrajectory(outcomeTag: String) {
            if (targetPkg.isBlank() || history.isEmpty()) return
            val winningPath = history.filterNot { it.contains("failed") }.takeLast(5).joinToString(" -> ")
            if (winningPath.isBlank()) return
            runCatchingNonFatal {
                val appLabel = ai.sol.next.core.hyper.SolAppPlaybookAtlas.resolveAppName(targetPkg).orEmpty()
                app.skillBook.learnedAppPlaybooks.recordSuccessTip(
                    packageName = targetPkg,
                    tip = "${goal.take(20)}：$winningPath",
                    appName = appLabel,
                )
                app.rsi.recordSimLesson(
                    problemCluster = "$targetPkg:${app.rsi.normalizeIntent(goal).take(32)}",
                    rootCause = "多虚拟屏独立执行沉淀最短路径",
                    strategy = winningPath.take(120),
                    prePrediction = "复用副屏验证路径提升后续多屏并发效率",
                    observedOutcome = "$outcomeTag(${history.size}步)",
                    modelFamily = "slot_vd",
                    success = true,
                    stepSavings = 1,
                )
            }
        }
        var succeededActions = 0
        var failedActions = 0
        var lastFailureNote = ""
        var step = 1
        var recoveryReplans = 0
        var consecutiveParseOrNetErrors = 0
        var noChangeStreak = 0
        var lastPostActionSig = ""
        while (step <= maxSteps) {
            awaitNotHumanTakeover()
            val stepGen = slot.takeoverGeneration.get()
            val curVd = currentSlotVd() ?: break
            fun curVdStillActive(): Boolean = synchronized(lock) { slot.vd } === curVd && curVd.isAlive()
            if (curVd.isSecureProtected) {
                return StepLoopOutcome("error", "🔒 当前页受安全保护（验证码/支付页），请移至主屏操作")
            }
            if (curVd.displayState.value == SolVirtualDisplay.DisplayContentState.FRAME_UNAVAILABLE) {
                runCatchingNonFatal { curVd.waitForFreshFrameSince(android.os.SystemClock.uptimeMillis() - 100L, 0L, 450L) }
            }
            bump("第 $step/$maxSteps 步 · 正在识别虚拟屏画面…", null)
            runCatchingNonFatal { curVd.waitForFreshFrameSince(android.os.SystemClock.uptimeMillis() - 300L, 0L, 420L) }

            val curLivePkg = runCatchingNonFatal {
                curVd.topPackage().trim().ifBlank {
                    SolOsAccessibilityService.foregroundPackageForDisplay(curVd.displayId).trim()
                }
            }.getOrDefault("").ifBlank { targetPkg }

            val a11ySnap = runCatchingNonFatal {
                SolOsAccessibilityService.instance?.captureGroundedUiSnapshot(
                    displayId = curVd.displayId,
                    mode = "background_virtual_display",
                    explicitWidth = curVd.width,
                    explicitHeight = curVd.height,
                )
            }.getOrNull()

            var snap = runCatchingNonFatal {
                curVd.captureScreenSnapshot(
                    overlayCoordGrid = false,
                    skipOcrAndQr = false,
                    overlaySomBoxes = nativeVisionSupported,
                )
            }.getOrNull()
            if (snap == null && !curVd.isSecureProtected) {
                runCatchingNonFatal { curVd.waitForFreshFrameSince(android.os.SystemClock.uptimeMillis() - 50L, 0L, 450L) }
                snap = runCatchingNonFatal {
                    curVd.captureScreenSnapshot(
                        overlayCoordGrid = false,
                        skipOcrAndQr = false,
                        overlaySomBoxes = nativeVisionSupported,
                    )
                }.getOrNull()
            }

            // Build clean, high-signal UI element map (A11y first; pruned Shell TSV fallback; coordinate-tagged OCR overlay!)
            val elementCoordById = LinkedHashMap<Int, Pair<Int, Int>>()
            val elementLabelById = LinkedHashMap<Int, String>()
            val a11yLines = buildString {
                val elems = a11ySnap?.elements.orEmpty()
                if (elems.isNotEmpty()) {
                    elems.take(48).forEach { el ->
                        elementCoordById[el.id] = el.bounds.centerX.coerceIn(0, 999) to el.bounds.centerY.coerceIn(0, 999)
                        elementLabelById[el.id] = el.displayName.take(36)
                        appendLine(el.formatCompactLine())
                    }
                }
            }.trim()

            val prunedTsv = if (a11yLines.isBlank()) {
                val rawTsv = runCatchingNonFatal { curVd.dumpShellUiTreeTsv() }.getOrDefault("")
                formatPrunedShellTsvForPrompt(rawTsv, maxLines = 44)
            } else ""

            // Coordinate-tagged OCR marks — critical for pure-text models & animated/WebView/video coin-farming UIs!
            val a11yLower = a11yLines.lowercase()
            val ocrCoordLines = buildString {
                val marks = snap?.somMarks.orEmpty()
                var added = 0
                for (m in marks) {
                    val lbl = m.label.trim()
                    if (lbl.isEmpty()) continue
                    if (a11yLines.isNotBlank() && lbl.length >= 2 && a11yLower.contains(lbl.lowercase())) continue
                    val vId = 1000 + m.id
                    elementCoordById[vId] = m.xNorm.coerceIn(0, 999) to m.yNorm.coerceIn(0, 999)
                    elementLabelById[vId] = lbl.take(36)
                    appendLine("#$vId \"${lbl.take(40).replace('"', '\'')}\" @(${m.xNorm.coerceIn(0, 999)},${m.yNorm.coerceIn(0, 999)})")
                    added++
                    if (added >= 42) break
                }
            }.trim()

            val ocrSummary = snap?.ocrText?.take(1_200).orEmpty()
            val combinedScreenProbe = "$a11yLines\n$prunedTsv\n$ocrCoordLines\n$ocrSummary"

            // Safety gate: pause cleanly if CAPTCHA / slider / payment password appears — NEVER solve or bypass!
            val rawBlocker = SolBlockerStateMachine.detectRawBlockerKind(
                screenOrDomText = combinedScreenProbe,
                isGameOrCanvas = false,
            )
            if (rawBlocker == SolBlockerStateMachine.BlockerKind.CAPTCHA_OR_SLIDER ||
                rawBlocker == SolBlockerStateMachine.BlockerKind.PAYMENT_OR_PASSWORD
            ) {
                val msg = if (rawBlocker == SolBlockerStateMachine.BlockerKind.CAPTCHA_OR_SLIDER) {
                    "🔒 虚拟屏 #${curVd.displayId} 出现滑块/人机验证，已暂停并交由您亲自接管完成"
                } else {
                    "🔒 虚拟屏 #${curVd.displayId} 进入支付/密码确认页，已暂停并交由您亲自接管"
                }
                return StepLoopOutcome("incomplete", msg)
            }

            val escapedTargetApp = curLivePkg.isNotBlank() &&
                targetPkg.isNotBlank() &&
                !curLivePkg.equals(targetPkg, ignoreCase = true) &&
                !curLivePkg.startsWith("com.android.systemui")

            val prompt = buildSlotAgentPrompt(
                displayId = curVd.displayId,
                targetPkg = targetPkg,
                curLivePkg = curLivePkg,
                goal = goal,
                step = step,
                maxSteps = maxSteps,
                slotPlaybookBlock = slotPlaybookBlock,
                isRewardOrContinuous = isRewardOrContinuous,
                escapedTargetApp = escapedTargetApp,
                noChangeStreak = noChangeStreak,
                history = history,
                a11yLines = a11yLines,
                prunedTsv = prunedTsv,
                ocrCoordLines = ocrCoordLines,
                ocrSummary = ocrSummary,
            )
            val resp = runCatchingNonFatal {
                withTimeout(28_000L) {
                    app.mesh.chatDirect(
                        modelAlias = SolMeshClient.DEFAULT_MODEL,
                        messages = listOf(
                            SolMeshClient.ChatMessage(
                                role = "user",
                                content = prompt,
                                // Only attach image bytes when the active model natively supports vision!
                                // Pure-text models (e.g. DeepSeek) already receive rich A11y + coordinate-tagged OCR above,
                                // avoiding redundant 15-45s vision distillation stalls on every single step!
                                imageBase64Png = if (nativeVisionSupported) snap?.imageBase64?.takeIf { it.isNotBlank() } else null,
                                imageMime = snap?.imageMime ?: "image/jpeg",
                            ),
                        ),
                        maxTokens = 900,
                        reasoningEffort = "low",
                    )
                }
            }.onFailure { err ->
                if (err is TimeoutCancellationException || err is java.io.IOException) {
                    runCatching { app.mesh.evictIdleConnections() }
                }
            }.getOrNull()?.text.orEmpty()
            // Re-check human takeover & generation AFTER LLM network latency! Never inject a pre-takeover plan!
            if (takeoverChangedSince(stepGen)) {
                awaitNotHumanTakeover()
                noChangeStreak = 0
                history += "S$step:✋人类接管并操作完毕(已切至最新画面)"
                step++
                continue
            }
            // Re-check whether recovery replaced slot.vd while awaiting the model response; if so, re-read & replan!
            if (!curVdStillActive()) {
                val nextVd = currentSlotVd() ?: break
                bump("第 $step/$maxSteps 步 · 虚拟屏已自愈切换至 #${nextVd.displayId}，重新识别画面…", null)
                if (recoveryReplans < 3) {
                    recoveryReplans++
                } else {
                    step++
                }
                continue
            }
            val jsonStart = resp.indexOf('{')
            val jsonEnd = resp.lastIndexOf('}')
            val obj = if (jsonStart >= 0 && jsonEnd > jsonStart) {
                runCatchingNonFatal { json.parseToJsonElement(resp.substring(jsonStart, jsonEnd + 1)).jsonObject }.getOrNull()
            } else null
            if (obj == null) {
                consecutiveParseOrNetErrors++
                lastFailureNote = if (resp.isBlank()) "模型响应超时或网络波动" else "操作指令解析失败"
                if (consecutiveParseOrNetErrors <= 2) {
                    bump("第 $step/$maxSteps 步 · $lastFailureNote，自动重试中…", "重试($consecutiveParseOrNetErrors)：$lastFailureNote")
                    delay(800L)
                    continue
                }
                break
            }
            consecutiveParseOrNetErrors = 0
            val action = obj["action"]?.jsonPrimitive?.contentOrNull?.lowercase()?.trim().orEmpty()
            val summary = obj["summary"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val prevSig = curVd.currentFrameSignature()

            fun resolveTargetPoint(): Pair<Int, Int> {
                val reqId = obj["id"]?.jsonPrimitive?.intOrNull
                if (reqId != null && reqId > 0) {
                    elementCoordById[reqId]?.let { return it }
                }
                val x = obj["x"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 999) ?: 500
                val y = obj["y"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 999) ?: 500
                return x to y
            }

            fun resolveTargetLabel(x: Int, y: Int): String {
                val reqId = obj["id"]?.jsonPrimitive?.intOrNull
                if (reqId != null && reqId > 0) {
                    elementLabelById[reqId]?.takeIf { it.isNotBlank() }?.let { return it }
                }
                return snap?.somMarks
                    ?.minByOrNull { m -> hypot((m.xNorm - x).toDouble(), (m.yNorm - y).toDouble()) }
                    ?.takeIf { m -> hypot((m.xNorm - x).toDouble(), (m.yNorm - y).toDouble()) <= 90.0 }
                    ?.label
                    .orEmpty()
            }

            when (action) {
                "done" -> {
                    recordSlotLearnedTrajectory("成功")
                    val finalText = summary.ifBlank {
                        ocrSummary.lineSequence().filter { it.isNotBlank() }.take(5).joinToString("\n")
                            .ifBlank { "已完成虚拟屏 #${curVd.displayId} 任务：$goal" }
                    }
                    return StepLoopOutcome("done", finalText)
                }
                "wait", "sleep" -> {
                    val waitSec = (obj["seconds"]?.jsonPrimitive?.intOrNull
                        ?: (obj["duration_ms"]?.jsonPrimitive?.intOrNull?.div(1000))
                        ?: 5).coerceIn(1, 30)
                    bump("第 $step/$maxSteps 步 · 等待 ${waitSec}s ${summary.take(18)}", "等待 ${waitSec}s $summary")
                    var interrupted = false
                    for (secLeft in waitSec downTo 1) {
                        if (takeoverChangedSince(stepGen) || !curVdStillActive()) {
                            interrupted = true
                            break
                        }
                        if (secLeft < waitSec && (secLeft <= 3 || secLeft % 3 == 0)) {
                            bump("第 $step/$maxSteps 步 · 倒计时剩余 ${secLeft}s…", null)
                        }
                        delay(1_000L)
                    }
                    if (!interrupted) {
                        succeededActions++
                        noChangeStreak = 0
                        val waitNote = summary.take(28).let { if (it.isNotBlank()) "·$it" else "" }
                        history += "S$step:wait(${waitSec}s)$waitNote"
                        runCatchingNonFatal { curVd.requestImmediateFrame() }
                    } else if (takeoverChangedSince(stepGen)) {
                        awaitNotHumanTakeover()
                        noChangeStreak = 0
                        history += "S$step:✋人类接管并操作完毕"
                    }
                    step++
                    continue
                }
                "relaunch", "open_app" -> {
                    val wantPkg = obj["text"]?.jsonPrimitive?.contentOrNull?.trim()
                        ?.takeIf { it.contains('.') && SolDualDisplayDriver.SAFE_PACKAGE_REGEX.matches(it) }
                        ?: targetPkg
                    if (takeoverChangedSince(stepGen)) {
                        awaitNotHumanTakeover()
                        step++
                        continue
                    }
                    if (!curVdStillActive()) {
                        if (currentSlotVd() == null) break
                        if (recoveryReplans < 3) recoveryReplans++ else step++
                        continue
                    }
                    val ok = curVd.startApp(wantPkg)
                    if (ok) {
                        succeededActions++
                        noChangeStreak = 0
                        history += "relaunch($wantPkg)"
                        bump("第 $step/$maxSteps 步 · 返回目标应用 ${summary.take(16)}", "切回应用：$wantPkg")
                        delay(700L)
                    } else {
                        failedActions++
                        lastFailureNote = "切回应用 $wantPkg 失败"
                        history += "relaunch_failed"
                    }
                }
                "tap", "click" -> {
                    val (x, y) = resolveTargetPoint()
                    val nearLabel = resolveTargetLabel(x, y)
                    val actionLabel = listOf(nearLabel, summary).filter { it.isNotBlank() }.joinToString(" ")
                    if (!enforcePaymentGuardIfNeeded(curVd, "ui_click", actionLabel, combinedScreenProbe)) {
                        return StepLoopOutcome("error", "已取消付款/交易操作（${actionLabel.ifBlank { "确认支付" }}），请按需人工接管虚拟屏 #${curVd.displayId}")
                    }
                    if (takeoverChangedSince(stepGen)) {
                        awaitNotHumanTakeover()
                        step++
                        continue
                    }
                    if (!curVdStillActive()) {
                        if (currentSlotVd() == null) break
                        if (recoveryReplans < 3) recoveryReplans++ else step++
                        continue
                    }
                    val ok = curVd.injectTapNorm(x, y)
                    if (ok) {
                        succeededActions++
                        val tapNote = summary.ifBlank { nearLabel }.take(24)
                        history += "S$step:tap($x,$y${if (tapNote.isNotBlank()) "·$tapNote" else ""})"
                        bump("第 $step/$maxSteps 步 · 点击 ($x,$y) ${summary.ifBlank { nearLabel }.take(18)}", "点击 ($x,$y) ${summary.ifBlank { nearLabel }}")
                    } else {
                        failedActions++
                        lastFailureNote = "点击 ($x,$y) 注入失败"
                        history += "tap_failed($x,$y)"
                        bump("第 $step/$maxSteps 步 · 点击未生效，重新核验…", lastFailureNote)
                    }
                }
                "double_tap" -> {
                    val (x, y) = resolveTargetPoint()
                    val nearLabel = resolveTargetLabel(x, y)
                    if (!enforcePaymentGuardIfNeeded(curVd, "ui_click", "$nearLabel $summary", combinedScreenProbe)) {
                        return StepLoopOutcome("error", "已取消付款/交易操作，请按需人工接管虚拟屏 #${curVd.displayId}")
                    }
                    if (takeoverChangedSince(stepGen) || !curVdStillActive()) {
                        if (takeoverChangedSince(stepGen)) awaitNotHumanTakeover()
                        step++
                        continue
                    }
                    val ok1 = curVd.injectTapNorm(x, y)
                    delay(85L)
                    val ok2 = if (curVdStillActive() && !takeoverChangedSince(stepGen)) curVd.injectTapNorm(x, y) else false
                    if (ok1 || ok2) {
                        succeededActions++
                        history += "double_tap($x,$y)"
                        bump("第 $step/$maxSteps 步 · 双击 ($x,$y) ${summary.take(18)}", "双击 ($x,$y) $summary")
                    } else {
                        failedActions++
                        lastFailureNote = "双击 ($x,$y) 注入失败"
                        history += "double_tap_failed"
                    }
                }
                "long_press" -> {
                    val (x, y) = resolveTargetPoint()
                    val nearLabel = resolveTargetLabel(x, y)
                    val durMs = (obj["duration_ms"]?.jsonPrimitive?.intOrNull?.toLong() ?: 750L).coerceIn(450L, 3_000L)
                    if (!enforcePaymentGuardIfNeeded(curVd, "ui_click", "$nearLabel $summary", combinedScreenProbe)) {
                        return StepLoopOutcome("error", "已取消付款/交易操作，请按需人工接管虚拟屏 #${curVd.displayId}")
                    }
                    if (takeoverChangedSince(stepGen) || !curVdStillActive()) {
                        if (takeoverChangedSince(stepGen)) awaitNotHumanTakeover()
                        step++
                        continue
                    }
                    val ok = curVd.injectLongPressNorm(x, y, durMs)
                    if (ok) {
                        succeededActions++
                        history += "long_press($x,$y)"
                        bump("第 $step/$maxSteps 步 · 长按 ($x,$y) ${summary.take(18)}", "长按 ($x,$y) $summary")
                    } else {
                        failedActions++
                        lastFailureNote = "长按 ($x,$y) 注入失败"
                        history += "long_press_failed"
                    }
                }
                "type" -> {
                    val txt = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val wantSubmit = obj["submit"]?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true) == true
                    if (txt.isNotBlank()) {
                        if (takeoverChangedSince(stepGen)) {
                            awaitNotHumanTakeover()
                            step++
                            continue
                        }
                        if (!curVdStillActive()) {
                            if (currentSlotVd() == null) break
                            if (recoveryReplans < 3) recoveryReplans++ else step++
                            continue
                        }
                        val typed = curVd.injectText(txt)
                        if (typed) {
                            // Never implicitly press Enter after type unless submit==true AND payment guard approves!
                            if (wantSubmit) {
                                val submitLabel = summary.ifBlank { "输入并提交「${txt.take(12)}」" }
                                if (!enforcePaymentGuardIfNeeded(curVd, "ui_key", submitLabel, combinedScreenProbe)) {
                                    return StepLoopOutcome("error", "已取消付款/交易确认，请按需人工接管虚拟屏 #${curVd.displayId}")
                                }
                                delay(180L)
                                if (takeoverChangedSince(stepGen)) {
                                    awaitNotHumanTakeover()
                                    step++
                                    continue
                                }
                                if (!curVdStillActive()) {
                                    if (currentSlotVd() == null) break
                                    if (recoveryReplans < 3) recoveryReplans++ else step++
                                    continue
                                }
                                val entered = curVd.injectKey(KeyEvent.KEYCODE_ENTER)
                                if (entered) {
                                    succeededActions++
                                    history += "type($txt)+enter"
                                    bump("第 $step/$maxSteps 步 · 输入并提交「${txt.take(16)}」", "输入并提交：$txt")
                                } else {
                                    failedActions++
                                    lastFailureNote = "输入后提交回车失败"
                                    history += "type_enter_failed($txt)"
                                    bump("第 $step/$maxSteps 步 · 回车提交未生效…", lastFailureNote)
                                }
                            } else {
                                succeededActions++
                                history += "type($txt)"
                                bump("第 $step/$maxSteps 步 · 输入「${txt.take(16)}」", "输入：$txt")
                            }
                        } else {
                            failedActions++
                            lastFailureNote = "文本输入「${txt.take(14)}」注入失败"
                            history += "type_failed($txt)"
                            bump("第 $step/$maxSteps 步 · 输入未生效…", lastFailureNote)
                        }
                    }
                }
                "swipe", "scroll" -> {
                    val x1 = obj["x"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 999) ?: 500
                    val y1 = obj["y"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 999) ?: 780
                    val x2 = obj["x2"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 999) ?: 500
                    val y2 = obj["y2"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 999) ?: 220
                    val durMs = (obj["duration_ms"]?.jsonPrimitive?.intOrNull?.toLong() ?: 320L).coerceIn(140L, 1_200L)
                    if (takeoverChangedSince(stepGen)) {
                        awaitNotHumanTakeover()
                        step++
                        continue
                    }
                    if (!curVdStillActive()) {
                        if (currentSlotVd() == null) break
                        if (recoveryReplans < 3) recoveryReplans++ else step++
                        continue
                    }
                    val ok = curVd.injectSwipeNorm(x1, y1, x2, y2, durMs)
                    if (ok) {
                        succeededActions++
                        val swipeNote = summary.take(26).let { if (it.isNotBlank()) "·$it" else "" }
                        history += "S$step:swipe($x1,$y1->$x2,$y2)$swipeNote"
                        bump("第 $step/$maxSteps 步 · 滑动页面 ${summary.take(14)}", "滑动 ($x1,$y1)->($x2,$y2)")
                    } else {
                        failedActions++
                        lastFailureNote = "滑动手势注入失败"
                        history += "swipe_failed"
                        bump("第 $step/$maxSteps 步 · 滑动未生效…", lastFailureNote)
                    }
                }
                "back" -> {
                    if (takeoverChangedSince(stepGen)) {
                        awaitNotHumanTakeover()
                        step++
                        continue
                    }
                    if (!curVdStillActive()) {
                        if (currentSlotVd() == null) break
                        if (recoveryReplans < 3) recoveryReplans++ else step++
                        continue
                    }
                    val ok = curVd.injectBack()
                    if (ok) {
                        succeededActions++
                        history += "back"
                        bump("第 $step/$maxSteps 步 · 返回上一页", "返回")
                    } else {
                        failedActions++
                        lastFailureNote = "返回键注入失败"
                        history += "back_failed"
                    }
                }
                "home" -> {
                    if (takeoverChangedSince(stepGen) || !curVdStillActive()) {
                        if (takeoverChangedSince(stepGen)) awaitNotHumanTakeover()
                        step++
                        continue
                    }
                    val ok = curVd.injectHome()
                    if (ok) {
                        succeededActions++
                        history += "home"
                        bump("第 $step/$maxSteps 步 · 返回虚拟屏桌面", "桌面")
                    } else {
                        failedActions++
                        lastFailureNote = "Home键注入失败"
                        history += "home_failed"
                    }
                }
                "enter" -> {
                    val enterLabel = summary.ifBlank { "确认" }
                    if (!enforcePaymentGuardIfNeeded(curVd, "ui_key", enterLabel, combinedScreenProbe)) {
                        return StepLoopOutcome("error", "已取消付款/交易确认，请按需人工接管虚拟屏 #${curVd.displayId}")
                    }
                    if (takeoverChangedSince(stepGen)) {
                        awaitNotHumanTakeover()
                        step++
                        continue
                    }
                    if (!curVdStillActive()) {
                        if (currentSlotVd() == null) break
                        if (recoveryReplans < 3) recoveryReplans++ else step++
                        continue
                    }
                    val ok = curVd.injectKey(KeyEvent.KEYCODE_ENTER)
                    if (ok) {
                        succeededActions++
                        history += "enter"
                        bump("第 $step/$maxSteps 步 · 确认回车", "回车")
                    } else {
                        failedActions++
                        lastFailureNote = "回车键注入失败"
                        history += "enter_failed"
                    }
                }
                else -> {
                    consecutiveParseOrNetErrors++
                    lastFailureNote = "未识别的操作类型：$action"
                    if (consecutiveParseOrNetErrors <= 2) {
                        delay(400L)
                        continue
                    }
                    break
                }
            }
            if (curVdStillActive()) {
                val postActionMs = android.os.SystemClock.uptimeMillis()
                val settled = curVd.awaitFrameSettled(prevSig, 500L)
                if (!settled) {
                    runCatchingNonFatal { curVd.waitForFreshFrameSince(postActionMs - 100L, 0L, 260L) }
                }
                val afterSig = curVd.currentFrameSignature()
                val frameChanged = afterSig.isNotEmpty() && afterSig != prevSig
                val nextLivePkg = runCatchingNonFatal {
                    curVd.topPackage().trim().ifBlank { curLivePkg }
                }.getOrDefault(curLivePkg)
                val lastActSig = history.lastOrNull().orEmpty()
                if (lastActSig.isNotBlank()) {
                    runCatchingNonFatal {
                        app.worldModel.recordTransition(
                            fromState = "$curLivePkg|",
                            actionSig = lastActSig.take(48),
                            toState = "$nextLivePkg|",
                            succeeded = !lastActSig.contains("failed") && frameChanged,
                        )
                    }
                }
                if (afterSig.isNotEmpty() && afterSig == prevSig && (lastPostActionSig.isEmpty() || afterSig == lastPostActionSig)) {
                    noChangeStreak++
                } else {
                    noChangeStreak = 0
                }
                lastPostActionSig = afterSig
                if (noChangeStreak >= 6) {
                    lastFailureNote = "画面连续 $noChangeStreak 步无响应"
                    break
                }
            }
            step++
        }
        if (succeededActions >= 3 && failedActions < succeededActions) {
            recordSlotLearnedTrajectory("推进")
        }
        val liveFinalVd = currentSlotVd() ?: vd
        val finalSnap = runCatchingNonFatal { liveFinalVd.captureScreenSnapshot() }.getOrNull()
        val finalOcr = finalSnap?.ocrText?.lineSequence()?.map { it.trim() }?.filter { it.length >= 2 }?.take(6)?.joinToString("\n").orEmpty()
        return when {
            succeededActions == 0 && (failedActions > 0 || lastFailureNote.isNotBlank() || deterministicAttemptFailed) -> {
                StepLoopOutcome(
                    "error",
                    "虚拟屏 #${liveFinalVd.displayId} 未能完成操作（${lastFailureNote.ifBlank { "触控/输入注入失败" }}），请重试或人工接管",
                )
            }
            succeededActions > 0 && failedActions >= succeededActions -> {
                StepLoopOutcome(
                    "error",
                    "虚拟屏 #${liveFinalVd.displayId} 多步操作失败（成功 $succeededActions / 失败 $failedActions：${lastFailureNote.ifBlank { "注入未生效" }}），请人工接管",
                )
            }
            succeededActions > 0 -> {
                val detail = buildString {
                    append("已在虚拟屏 #${liveFinalVd.displayId} 执行 $succeededActions 步，但尚未确认到达终点（可继续派发指令或人工接管）")
                    if (finalOcr.isNotBlank()) {
                        append("：\n")
                        append(finalOcr)
                    }
                }
                StepLoopOutcome("incomplete", detail)
            }
            else -> null
        }
    }

    /** Extracted prompt builder keeps `executeVirtualDisplayTaskSteps` compact so ART JIT compiles cleanly without hitting instruction limits. */
    private fun buildSlotAgentPrompt(
        displayId: Int,
        targetPkg: String,
        curLivePkg: String,
        goal: String,
        step: Int,
        maxSteps: Int,
        slotPlaybookBlock: String,
        isRewardOrContinuous: Boolean,
        escapedTargetApp: Boolean,
        noChangeStreak: Int,
        history: List<String>,
        a11yLines: String,
        prunedTsv: String,
        ocrCoordLines: String,
        ocrSummary: String,
    ): String = buildString {
        val isFiniteCountGoal = FINITE_COUNT_TASK_RE.containsMatchIn(goal) &&
            !OPEN_ENDED_REWARD_TASK_RE.containsMatchIn(goal)
        appendLine("[屏幕观测数据 · 独立虚拟屏 #$displayId]")
        appendLine("你是运行在独立虚拟屏 #$displayId（目标应用=$targetPkg，当前前台=$curLivePkg）内的全功能手机操控智能体。")
        appendLine("目标任务：$goal")
        appendLine("进度：第 $step/$maxSteps 步")
        if (slotPlaybookBlock.isNotBlank()) {
            appendLine(slotPlaybookBlock)
        }
        val worldPrior = runCatchingNonFatal {
            app.worldModel.formatScreenPriors("$curLivePkg|", limit = 3)
        }.getOrDefault("")
        if (worldPrior.isNotBlank()) {
            appendLine(worldPrior)
        }
        if (isRewardOrContinuous && !isFiniteCountGoal) {
            appendLine("【任务策略 · 持续/领金币/刷视频/签到类】")
            appendLine("- 优先点击「赚钱/领金币/去签到/领现金/开宝箱/看视频领/去完成/领红包/立即领取/逛街领」等奖励入口。")
            appendLine("- 遇到广告/浏览倒计时（如 15s、30s、还差X秒）时，必须用 {\"action\":\"wait\",\"seconds\":5~20} 耐心等待倒计时结束，再去点「× / 关闭 / 跳过 / 领取成功」，绝不中途乱点退出广告！")
            appendLine("- 浏览信息流时先核对作者与标题，按需求判断内容，切换后核对新条目。遵守用户指定时长和条数，不自行领取奖励、点赞或评论。")
            appendLine("- 严禁在只做完 1 步后提前返回 done；持续推进直到今日可做奖励完成或接近步数上限。")
        } else {
            appendLine("【任务策略 · 精准观察与及时汇报】")
            appendLine("- 在每一步的 summary 中简明记下关键观测内容（如视频作者/标题/店名/价格/结果），方便多步汇总记忆。")
            appendLine("- 一旦目标要求的数量或信息已全部完成（如已看完指定条数视频并记下内容），立刻返回 {\"action\":\"done\",\"summary\":\"完整汇总结果\"}，绝不多余循环！")
        }
        if (escapedTargetApp) {
            appendLine("⚠️ 注意：当前前台已跳转至外部应用 $curLivePkg（可能是广告/落地页跳转），请使用 back 或 relaunch 返回 $targetPkg！")
        }
        if (noChangeStreak >= 2) {
            appendLine("⚠️ 警告：连续 $noChangeStreak 步操作后画面无明显变化！严禁重复点击同一坐标，请尝试：关闭弹窗×、返回 back、上滑 swipe、等待 wait、或换其他按钮。")
        }
        if (history.isNotEmpty()) {
            appendLine("最近已执行步骤与已观测记录：${history.takeLast(14).joinToString(" -> ")}")
        }
        if (a11yLines.isNotBlank()) {
            appendLine("实时可交互控件（0..999 坐标，可用 id 或 x/y 精准点击）：\n$a11yLines")
        } else if (prunedTsv.isNotBlank()) {
            appendLine("UI 控件树（0..999 坐标）：\n$prunedTsv")
        }
        if (ocrCoordLines.isNotBlank()) {
            appendLine("端侧 OCR 画面文字与坐标（0..999，可直接用 id 或 x/y 点击）：\n$ocrCoordLines")
        } else if (ocrSummary.isNotBlank()) {
            appendLine("当前屏幕 OCR 文本：\n$ocrSummary")
        }
        appendLine("请仅返回一个 JSON 对象，不要包含 Markdown 代码块或其他说明：")
        appendLine("""{"action":"tap|double_tap|long_press|type|swipe|wait|back|home|enter|relaunch|done","id":0,"x":500,"y":500,"x2":500,"y2":200,"seconds":5,"duration_ms":320,"text":"","submit":false,"summary":"简短中文说明（含本步看到的关键信息）"}""")
    }

    /**
     * Strictly determines whether [goal] is a pure "open app only" instruction (e.g. "打开淘宝" / "打开淘宝待命")
     * versus a multi-step command (e.g. "打开淘宝搜索手机"). Returns true ONLY when stripping the open verb,
     * resolved app name/alias, and optional `app/应用/软件/待命` suffixes leaves blank text!
     */
    private fun isOpenAppOnlyGoal(goal: String, targetPkg: String): Boolean {
        val clean = goal.trim()
        if (clean.isEmpty() || targetPkg.isBlank()) return false
        val openVerbRe = Regex("""^(?:帮我|请)?(?:打开|启动|进|进入|open|launch)\s*""", RegexOption.IGNORE_CASE)
        if (!openVerbRe.containsMatchIn(clean)) return false
        val suffixRe = Regex("""(?:[\s，,。；;]*(?:app|应用|软件|待命|即可|就行|一下))+$""", RegexOption.IGNORE_CASE)
        val remainder = suffixRe.replace(openVerbRe.replaceFirst(clean, "").trim(), "").trim()
        if (remainder.isEmpty()) return true
        if (remainder.equals(targetPkg, true)) return true
        val aliases = mutableListOf(targetPkg)
        runCatching {
            val ai = app.packageManager.getApplicationInfo(targetPkg, 0)
            app.packageManager.getApplicationLabel(ai)?.toString()?.trim()
        }.getOrNull()?.takeIf { it.isNotBlank() }?.let { aliases += it }
        for ((kws, pkg) in DIRECT_APP_PKG_MAP) {
            if (pkg.equals(targetPkg, ignoreCase = true)) aliases.addAll(kws)
        }
        if (aliases.any { remainder.equals(it, true) }) return true
        for ((kw, label) in CANDIDATE_APP_NAMES) {
            if (!remainder.startsWith(kw, true) && !remainder.startsWith(label, true)) continue
            val resolvedPkg = runCatching { SolOsAccessibilityService.resolveInstalledPackage(app, label)?.first }.getOrNull()
            if (resolvedPkg != null && resolvedPkg.equals(targetPkg, ignoreCase = true)) {
                aliases += kw
                aliases += label
            }
        }
        val sortedAliases = aliases
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .sortedByDescending { it.length }
        for (alias in sortedAliases) {
            if (remainder.equals(alias, ignoreCase = true)) return true
            if (remainder.startsWith(alias, ignoreCase = true)) {
                val afterAlias = suffixRe.replace(remainder.substring(alias.length).trim(), "").trim()
                if (afterAlias.isEmpty()) return true
            }
        }
        return false
    }

    private fun isUnresolvedSimpleOpenGoal(goal: String): Boolean {
        val clean = goal.trim()
        val m = Regex("""^(?:帮我|请)?(?:打开|启动|进|进入|open|launch)\s*([^\s，,。；;\n]{1,20})(?:\s*(?:app|应用|软件|待命))?$""", RegexOption.IGNORE_CASE)
            .matchEntire(clean) ?: return false
        val body = m.groupValues[1]
        return !Regex("然后|并且|并|再|搜|搜索|查|查询|比价|找|买|点|发|看|\\band\\b|\\bsearch\\b", RegexOption.IGNORE_CASE)
            .containsMatchIn(body)
    }

    private fun extractInAppSearchKeyword(goal: String): String? {
        val m = Regex("""(?:搜索|搜一下|搜|查一下|查询|查|找一下|找|询价|比价|search\s+for|search)\s*["“「]?([^"”」，,。；;\n]{1,36})["”」]?""", RegexOption.IGNORE_CASE)
            .find(goal) ?: return null
        val kw = m.groupValues[1].trim()
            .removePrefix("一下")
            .removeSuffix("的价格")
            .removeSuffix("价格")
            .trim()
        return kw.takeIf { it.isNotEmpty() && !it.equals("待命", true) }
    }

    private fun isPureSearchGoal(goal: String): Boolean {
        val followUpRe = Regex(
            """(然后|并且|并|接着|再|之后|询价|比价|调研|查询|核对|汇总|打开首|打开第|点开|进入第|点进|比较|对比|查看参数|看参数|看详情|查看详情|详情页|加入购物车|加购|下单|购买|买|收藏|点赞|关注|评论|发给|发送|截图|筛选|排序|按销量|按价格|\bthen\b|\band\s+(?:open|click|tap|buy|compare|check|view)\b)""",
            RegexOption.IGNORE_CASE,
        )
        return !followUpRe.containsMatchIn(goal)
    }

    private fun resolveDevicePortraitDisplaySpec(): Triple<Int, Int, Int> {
        val dm = app.getSystemService(DisplayManager::class.java)
        val disp = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        var rawW = 0
        var rawH = 0
        var rawDpi = 0
        if (disp != null) {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            disp.getRealMetrics(m)
            rawW = m.widthPixels
            rawH = m.heightPixels
            rawDpi = m.densityDpi
        }
        if ((rawW <= 0 || rawH <= 0) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = app.getSystemService(WindowManager::class.java)
            val b = wm?.currentWindowMetrics?.bounds
            if (b != null && b.width() > 0 && b.height() > 0) {
                rawW = b.width()
                rawH = b.height()
                rawDpi = app.resources.displayMetrics.densityDpi
            }
        }
        if (rawW <= 0 || rawH <= 0) {
            val m = app.resources.displayMetrics
            rawW = m.widthPixels.coerceAtLeast(720)
            rawH = m.heightPixels.coerceAtLeast(1600)
            rawDpi = m.densityDpi.coerceAtLeast(280)
        }
        return computePoolPortraitDisplaySpec(rawW, rawH, rawDpi)
    }

    private fun tryCreateShellVirtualDisplay(): SolVirtualDisplay? {
        val shell = app.bgHelper.currentShell() ?: return null
        val dm = app.getSystemService(DisplayManager::class.java)
        val (optW, optH, optDpi) = resolveDevicePortraitDisplaySpec()
        return runCatching {
            SolVirtualDisplay(
                shell = shell,
                bufferWidth = optW,
                bufferHeight = optH,
                dpi = optDpi,
                displayManager = dm,
                maxImages = POOL_IMAGE_READER_MAX_IMAGES,
                calibration=app.touchCalibration,
            ).also { created ->
                SolOsAccessibilityService.registerVirtualDisplayGeometry(created.displayId, created.width, created.height)
                created.onDisplayRecoveryNeeded = {
                    scope.launch {
                        respawnSlotVirtualDisplay(created, "slot_surface_watchdog")
                    }
                }
            }
        }.getOrNull()
    }

    /** Stage-3 transparent respawn + verified task evacuation (`__sol_display_evacuate__`) for an individual slot! */
    private suspend fun respawnSlotVirtualDisplay(stalledVd: SolVirtualDisplay, reason: String): SolVirtualDisplay? {
        return try {
            val (slotId, storedPkg) = synchronized(lock) {
                val hit = slots.values.firstOrNull { it.vd === stalledVd } ?: return null
                hit.id to hit.appPkg
            }
            if (!respawnInFlight.add(slotId)) {
                return null
            }
            try {
                val nowUptime = android.os.SystemClock.uptimeMillis()
                val rateAllowed = synchronized(respawnRateLock) {
                    val q = respawnTimestampsBySlot.getOrPut(slotId) { ArrayDeque(4) }
                    while (q.isNotEmpty() && nowUptime - q.first() > 60_000L) {
                        q.removeFirst()
                    }
                    if (q.size >= MAX_SLOT_RESPAWNS_PER_MIN) {
                        false
                    } else {
                        q.addLast(nowUptime)
                        true
                    }
                }
                if (!rateAllowed) {
                    android.util.Log.w(
                        TAG,
                        "Slot $slotId respawn rate limit exceeded ($MAX_SLOT_RESPAWNS_PER_MIN/min; reason=$reason)",
                    )
                    return null
                }
                val pkgHint = storedPkg.ifBlank { runCatching { stalledVd.topPackage().trim() }.getOrDefault("") }
                if (!app.bgHelper.connected.value) return null
                val freshVd = tryCreateShellVirtualDisplay() ?: return null
                val safePkgHint = pkgHint.trim().takeIf { it.matches(Regex("^[a-zA-Z0-9._]+$")) }.orEmpty()
                val evacuateCmd = if (safePkgHint.isNotEmpty()) {
                    "__sol_display_evacuate__:${stalledVd.displayId}:${freshVd.displayId}:$safePkgHint"
                } else {
                    "__sol_display_evacuate__:${stalledVd.displayId}:${freshVd.displayId}"
                }
                val evacuated = app.bgHelper.runShellCommand(evacuateCmd)?.first == 0
                val relaunched = if (!evacuated && safePkgHint.isNotEmpty()) {
                    runCatching { freshVd.startApp(safePkgHint) }.getOrDefault(false)
                } else {
                    false
                }
                var freshTopPkg = if (evacuated || relaunched) {
                    runCatching { freshVd.topPackage().trim() }.getOrDefault("")
                } else {
                    ""
                }
                if ((evacuated || relaunched) && freshTopPkg.isBlank()) {
                    for (attempt in 0 until 3) {
                        delay(100L)
                        freshTopPkg = runCatching { freshVd.topPackage().trim() }.getOrDefault("")
                        if (freshTopPkg.isNotBlank()) break
                    }
                }
                val taskReachedFresh = freshVd.isAlive() && (evacuated || relaunched) && freshTopPkg.isNotBlank()
                if (!taskReachedFresh) {
                    val oldTopPkg = if (stalledVd.isAlive()) {
                        runCatching { stalledVd.topPackage().trim() }.getOrDefault("")
                    } else {
                        ""
                    }
                    val hadHostedTask = pkgHint.isNotBlank() || oldTopPkg.isNotBlank()
                    val oldStillOwnsTask = stalledVd.isAlive() &&
                        (oldTopPkg.isNotBlank() || (!evacuated && !relaunched && hadHostedTask))
                    if (oldStillOwnsTask) {
                        android.util.Log.w(
                            TAG,
                            "Slot $slotId respawn aborted ($reason): hosted task did not reach d#${freshVd.displayId} " +
                                "(evacuated=$evacuated relaunched=$relaunched freshTop='$freshTopPkg' oldTop='$oldTopPkg'); " +
                                "destroying empty replacement and retaining live d#${stalledVd.displayId}",
                        )
                        runCatching { freshVd.destroy() }
                        return stalledVd
                    }
                }
                val previewSnapshot = stalledVd.attachedDirectSurfaceSnapshot()
                val swapped = synchronized(lock) {
                    val s = slots[slotId]
                    if (s == null || s.vd !== stalledVd) {
                        false
                    } else {
                        // Record stalledVd in closingVdsBySlot BEFORE swapping s.vd so any concurrent
                        // TextureView teardown routes Surface release cleanly through stalledVd's glThread!
                        registerClosingVd(slotId, stalledVd)
                        s.vd = freshVd
                        if (freshTopPkg.isNotBlank() && s.appPkg.isBlank()) {
                            s.appPkg = freshTopPkg
                        }
                        s.lastStep = "已自愈恢复独立虚拟屏 #${freshVd.displayId}"
                        s.appendLog("虚拟屏防冻结自愈 ($reason): #${stalledVd.displayId} -> #${freshVd.displayId}")
                        attachFrameCollectorLocked(s, freshVd)
                        s.nextFrameVersion()
                        s.updatedAtMs = System.currentTimeMillis()
                        true
                    }
                }
                if (swapped) {
                    try {
                        if (previewSnapshot != null) {
                            runCatching {
                                stalledVd.detachDirectSurface(
                                    surface = previewSnapshot.first,
                                    releaseSurfaceAfterDetach = false,
                                )
                            }
                        }
                        SolOsAccessibilityService.clearDisplayState(stalledVd.displayId)
                        SolGameRuntimeClassifier.clearDisplay(stalledVd.displayId)
                        app.dualDriver.syncDisplayGameVetoAsync(stalledVd.displayId, false)
                        SolOsAccessibilityService.registerVirtualDisplayGeometry(freshVd.displayId, freshVd.width, freshVd.height)
                        // Do NOT manually re-attach old stalled TextureView Surface onto freshVd (prevents
                        // double-producer ANativeWindow UAF): publishSnapshot() changes slot.displayId so
                        // key(slot.id, slot.displayId) in the Wall sheet recreates & attaches a clean TextureView!
                        runCatching { stalledVd.destroy() }
                    } finally {
                        unregisterClosingVd(slotId, stalledVd)
                    }
                    freshVd.requestImmediateFrame()
                    publishSnapshot()
                    syncCaptureThrottling()
                    freshVd
                } else {
                    runCatching { freshVd.destroy() }
                    null
                }
            } finally {
                respawnInFlight.remove(slotId)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            android.util.Log.e(TAG, "Slot respawn failed unexpectedly (reason=$reason)", t)
            null
        }
    }

    private fun inferTargetAppPackage(goal: String): String {
        // The explicit host takes precedence over an app mentioned in the query or game title.
        val explicit=ai.sol.next.core.agent.HostedGameEntry.parse(goal)?.host
            ?: ai.sol.next.core.agent.FeedBrowse.parse(goal)?.app?.takeIf { it.isNotBlank() }
            ?: ai.sol.next.core.agent.LocalScreenAgent.parse(goal)?.let { plan->
                plan.steps.first().target.takeIf { plan.directQuery!=null }
            }
        if(explicit!=null)
            return SolOsAccessibilityService.resolveInstalledPackage(app,explicit,allowPartial=false)?.first.orEmpty()
        Regex("""\b[a-zA-Z][\w]*(?:\.[\w]+){1,}\b""").findAll(goal).forEach {
            if (app.packageManager.getLaunchIntentForPackage(it.value) != null) return it.value
        }
        for ((kws, pkg) in DIRECT_APP_PKG_MAP) {
            if (kws.any { goal.contains(it, ignoreCase = true) }) {
                if (app.packageManager.getLaunchIntentForPackage(pkg) != null) return pkg
            }
        }
        val matched = CANDIDATE_APP_NAMES.firstOrNull { (kw, _) -> goal.contains(kw, ignoreCase = true) }?.second
        if (matched != null) {
            val resolved = runCatching { SolOsAccessibilityService.resolveInstalledPackage(app, matched)?.first.orEmpty() }.getOrDefault("")
            if (resolved.isNotBlank()) return resolved
        }
        // Dynamic fallback: extract app name right after 打开/去/在/启动/open/launch and resolve against all installed apps!
        val dynName = Regex(
            """(?:打开|启动|进入|进|去|在|用|open|launch)\s*([^\s，,。；;、]{2,14}?)(?:里|中|上|app|应用|软件|帮我|询价|比价|调研|检索|对比|比较|找|撸|领|赚|刷|看|签|搜|查|点|逛|做|$)""",
            RegexOption.IGNORE_CASE,
        ).find(goal)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (dynName.length >= 2) {
            val resolved = runCatching { SolOsAccessibilityService.resolveInstalledPackage(app, dynName)?.first.orEmpty() }.getOrDefault("")
            if (resolved.isNotBlank()) return resolved
        }
        return ""
    }

    /** Draws multi-line wrapped text cleanly inside [maxWidth] so Chinese/English lines NEVER clip off-canvas. */
    private fun drawWrappedText(
        canvas: Canvas,
        text: String,
        x: Float,
        startY: Float,
        maxWidth: Float,
        paint: Paint,
        maxLines: Int,
        lineHeight: Float,
    ): Float {
        if (text.isBlank() || maxLines <= 0 || maxWidth <= 8f) return startY
        var y = startY
        var drawn = 0
        for (paragraph in text.lineSequence()) {
            var remaining = paragraph.trim()
            if (remaining.isEmpty()) continue
            while (remaining.isNotEmpty() && drawn < maxLines) {
                val count = paint.breakText(remaining, true, maxWidth, null).coerceAtLeast(1)
                val isLastAllowed = (drawn == maxLines - 1) && (count < remaining.length)
                val line = if (isLastAllowed && count > 1) {
                    remaining.substring(0, count - 1) + "…"
                } else {
                    remaining.substring(0, count)
                }
                canvas.drawText(line, x, y, paint)
                y += lineHeight
                drawn++
                if (isLastAllowed) return y
                remaining = remaining.substring(count).trimStart()
            }
            if (drawn >= maxLines) break
        }
        return y
    }

    private fun renderWorkerScreenBitmap(slot: LiveSlot?): Bitmap {
        val w = 360
        val h = 640
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val vd = slot?.vd
        val isHelperConnected = vd != null || app.bgHelper.connected.value
        val isSecure = vd?.isSecureProtected == true
        val isMovedEmpty = vd?.displayState?.value == SolVirtualDisplay.DisplayContentState.TASK_MOVED_OR_EMPTY

        val bg = Paint().apply {
            shader = LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(),
                when {
                    isSecure -> intArrayOf(Color.parseColor("#18151F"), Color.parseColor("#2A1B2E"), Color.parseColor("#161925"))
                    isHelperConnected -> intArrayOf(Color.parseColor("#101725"), Color.parseColor("#162338"), Color.parseColor("#132030"))
                    else -> intArrayOf(Color.parseColor("#181D2B"), Color.parseColor("#222A3D"), Color.parseColor("#241F33"))
                },
                null,
                Shader.TileMode.CLAMP,
            )
        }
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bg)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 21f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isHelperConnected) Color.parseColor("#6EE7B7") else Color.parseColor("#A8C7FA")
            textSize = 14f
        }
        val sectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#93C5FD")
            textSize = 13.5f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E8EEF7")
            textSize = 14.5f
        }
        val mutedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CBD5E1")
            textSize = 13f
        }
        val warnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FDE68A")
            textSize = 15f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(34, 255, 255, 255)
        }
        val accentCardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isHelperConnected) Color.argb(46, 16, 185, 129) else Color.argb(48, 59, 130, 246)
        }

        val english = app.settings.appLanguage.value.startsWith("en", true)
        val slotTitle = slot?.title ?: "虚拟屏"
        val title = if (vd != null) "$slotTitle · #${vd.displayId}号屏" else slotTitle
        val badge = when {
            isSecure -> if (english) "Protected (FLAG_SECURE)" else "🔒 安全保护页面"
            isMovedEmpty -> if (english) "App moved out · Standby" else "应用已移出 · 独立屏待命"
            slot?.humanTakeover == true -> if (english) "Human Takeover" else "人工接管中"
            slot?.status == "running" -> if (english) "Running in parallel…" else "并行执行中…"
            slot?.status == "done" -> if (english) "Completed" else "✓ 已完成"
            slot?.status == "error" -> if (english) "Error" else "执行异常"
            isHelperConnected -> if (english) "Android Virtual Display Ready" else "● 真实独立屏已连接"
            else -> if (english) "Worker Screen Standby" else "并行工作屏待命"
        }
        c.drawText(title.take(18), 20f, 40f, titlePaint)
        c.drawText(badge, 20f, 64f, subPaint)

        // Top Task & Step Card (wrapped cleanly inside 360px canvas)
        val innerMaxW = (w - 56).toFloat()
        c.drawRoundRect(RectF(16f, 80f, w - 16f, 182f), 16f, 16f, cardPaint)
        val nextY = drawWrappedText(
            canvas = c,
            text = slot?.task?.ifBlank { "待命" } ?: "待命",
            x = 28f,
            startY = 104f,
            maxWidth = innerMaxW,
            paint = bodyPaint,
            maxLines = 2,
            lineHeight = 20f,
        )
        drawWrappedText(
            canvas = c,
            text = slot?.lastStep.orEmpty(),
            x = 28f,
            startY = maxOf(nextY + 4f, 146f),
            maxWidth = innerMaxW,
            paint = mutedPaint,
            maxLines = 2,
            lineHeight = 18f,
        )

        // Middle Content Card (y=194..502): Honest FLAG_SECURE / Result Summary / Live Logs / Standby Launcher
        c.drawRoundRect(RectF(16f, 194f, w - 16f, 502f), 16f, 16f, cardPaint)
        val summary = slot?.resultSummary.orEmpty().trim()
        val recentLogs = slot?.logs?.takeLast(7).orEmpty()
        when {
            isSecure -> {
                c.drawText("🔒 受安全保护", 28f, 228f, warnPaint)
                drawWrappedText(
                    canvas = c,
                    text = "受安全保护（如验证码/支付页），系统禁止虚拟屏采集画面，请点击下方「移至主屏」继续安全操作。",
                    x = 28f,
                    startY = 258f,
                    maxWidth = innerMaxW,
                    paint = bodyPaint,
                    maxLines = 6,
                    lineHeight = 22f,
                )
            }
            isMovedEmpty -> {
                c.drawText("独立屏已清空待命", 28f, 228f, sectionPaint)
                drawWrappedText(
                    canvas = c,
                    text = "当前应用已移至主屏或其他虚拟屏。可点击下方快捷 App 按钮启动新应用，或输入指令继续并行执行。",
                    x = 28f,
                    startY = 256f,
                    maxWidth = innerMaxW,
                    paint = bodyPaint,
                    maxLines = 6,
                    lineHeight = 22f,
                )
            }
            summary.isNotBlank() -> {
                c.drawText(if (english) "Result Summary" else "执行结果", 28f, 222f, sectionPaint)
                drawWrappedText(
                    canvas = c,
                    text = summary,
                    x = 28f,
                    startY = 248f,
                    maxWidth = innerMaxW,
                    paint = bodyPaint,
                    maxLines = 11,
                    lineHeight = 21f,
                )
            }
            recentLogs.isNotEmpty() -> {
                c.drawText(if (english) "Live Progress" else "实时步骤日志", 28f, 222f, sectionPaint)
                var ly = 248f
                for (line in recentLogs) {
                    if (ly > 480f) break
                    ly = drawWrappedText(
                        canvas = c,
                        text = "• $line",
                        x = 28f,
                        startY = ly,
                        maxWidth = innerMaxW,
                        paint = mutedPaint,
                        maxLines = 2,
                        lineHeight = 19f,
                    ) + 4f
                }
            }
            isHelperConnected -> {
                c.drawText(if (english) "Virtual Display Standby" else "独立屏待命启动器", 28f, 228f, sectionPaint)
                drawWrappedText(
                    canvas = c,
                    text = "真实 Android 虚拟屏已就绪（无前景窗口时显示待命画布）。点击下方任意 App 图标或发送指令即可在独立屏运行，互不干扰主屏。",
                    x = 28f,
                    startY = 256f,
                    maxWidth = innerMaxW,
                    paint = bodyPaint,
                    maxLines = 7,
                    lineHeight = 22f,
                )
            }
            else -> {
                c.drawText(if (english) "Parallel Worker Mode" else "并行工作屏模式", 28f, 228f, sectionPaint)
                drawWrappedText(
                    canvas = c,
                    text = "当前可直接运行并发搜索/资料整理任务；连接无线调试助手后，每块卡片自动升级为真实 Android 独立手机屏幕。",
                    x = 28f,
                    startY = 256f,
                    maxWidth = innerMaxW,
                    paint = bodyPaint,
                    maxLines = 7,
                    lineHeight = 22f,
                )
            }
        }

        // Bottom Context-Accurate Footer Card (NEVER show "Connect helper" when already connected!)
        c.drawRoundRect(RectF(16f, 514f, w - 16f, 608f), 20f, 20f, accentCardPaint)
        if (isHelperConnected) {
            val footerTitle = when {
                isSecure -> if (english) "Tap 'Move to Main' below" else "受安全保护 · 请移至主屏操作"
                vd != null -> if (english) "Display #${vd.displayId} connected" else "✓ 真实独立屏 #${vd.displayId} 已连接"
                else -> if (english) "Virtual screen helper connected" else "✓ 虚拟屏助手已连接"
            }
            val footerSub = when {
                isSecure -> if (english) "System hides secure windows on virtual screens" else "验证码/密码框由系统安全层隐藏"
                else -> if (english) "Pick an app or send a task below" else "点击下方 App 或输入指令立即启动"
            }
            c.drawText(footerTitle, 28f, 548f, bodyPaint)
            drawWrappedText(c, footerSub, 28f, 574f, innerMaxW, subPaint, maxLines = 2, lineHeight = 18f)
        } else {
            c.drawText(if (english) "Connect virtual screen helper" else "连接无线调试虚拟屏助手", 28f, 548f, bodyPaint)
            drawWrappedText(
                canvas = c,
                text = if (english) "Tap here to open wireless debugging setup" else "轻触此处打开无线调试连接设置",
                x = 28f,
                startY = 574f,
                maxWidth = innerMaxW,
                paint = subPaint,
                maxLines = 2,
                lineHeight = 18f,
            )
        }
        return bmp
    }

    private fun detachSlotLocked(slotId: String): SolVirtualDisplay? {
        val s = slots.remove(slotId)
        order.remove(slotId)
        synchronized(respawnRateLock) {
            respawnTimestampsBySlot.remove(slotId)
        }
        if (s != null) {
            s.frameJob?.cancel()
            s.frameJob = null
            s.job?.cancel()
            s.job = null
            s.inputChannel.close()
            while (true) {
                val dropped = s.inputChannel.tryReceive().getOrNull() ?: break
                runCatching { dropped.onCancel() }
            }
            s.inputJob?.cancel()
            s.inputJob = null
            if (s.muted && s.appPkg.isNotBlank()) {
                unmuteSlotPkgIfNeededAsync(s.appPkg, excludeSlotId = slotId)
            }
            s.vd?.let { oldVd ->
                // Keep vd reachable via closingVdsBySlot until destroy() completes so TextureView.onSurfaceTextureDestroyed
                // routes surface/SurfaceTexture release onto glThread instead of releasing synchronously mid-blit!
                registerClosingVd(slotId, oldVd)
                SolOsAccessibilityService.clearDisplayState(oldVd.displayId)
                SolGameRuntimeClassifier.clearDisplay(oldVd.displayId)
                app.dualDriver.syncDisplayGameVetoAsync(oldVd.displayId, false)
            }
        }
        return s?.vd.also { s?.vd = null }
    }

    private fun publishSnapshot(forceVisible: Boolean? = null) {
        var startKeepAliveCount: Int? = null
        var stopKeepAlive = false
        var renewKeepAlive = false
        synchronized(lock) {
            val list = order.mapNotNull { slots[it]?.toView() }
            val vis = forceVisible ?: _snapshot.value.visible
            val nextSnap = PoolSnapshot(
                visible = vis && list.isNotEmpty(),
                activeCount = list.count { it.status == "running" || it.humanTakeover },
                slots = list,
                focusedSlotId = requestedFocusSlotId?.takeIf { fid -> list.any { it.id == fid } },
            )
            _snapshot.value = nextSnap
            val shouldHold = nextSnap.activeCount > 0
            if (shouldHold && !holdingPoolKeepAlive) {
                holdingPoolKeepAlive = true
                startKeepAliveCount = nextSnap.activeCount
                lastPoolLockRenewMs = android.os.SystemClock.uptimeMillis()
            } else if (!shouldHold && holdingPoolKeepAlive) {
                holdingPoolKeepAlive = false
                stopKeepAlive = true
            } else if (shouldHold && holdingPoolKeepAlive) {
                val nowMs = android.os.SystemClock.uptimeMillis()
                if (nowMs - lastPoolLockRenewMs >= 10 * 60_000L) {
                    lastPoolLockRenewMs = nowMs
                    renewKeepAlive = true
                }
            }
        }
        startKeepAliveCount?.let { count ->
            runCatching {
                SolBgTaskService.start(app, POOL_KEEPALIVE_TOKEN, "Sol 多虚拟屏矩阵运行中", "$count 块虚拟屏并行保活中")
            }
        }
        if (renewKeepAlive) {
            runCatching { SolBgTaskService.renewLocks(app, POOL_KEEPALIVE_TOKEN) }
        }
        if (stopKeepAlive) {
            runCatching { SolBgTaskService.stop(app, POOL_KEEPALIVE_TOKEN) }
        }
    }

    companion object {
        private const val TAG = "SolMultiVScreen"
        const val MAX_SLOTS = 4
        internal const val POOL_MAX_SHORT_SIDE = 720
        internal const val POOL_IMAGE_READER_MAX_IMAGES = 4
        private const val MAX_SLOT_RESPAWNS_PER_MIN = 3
        private const val POOL_KEEPALIVE_TOKEN = "multi_vscreen_pool"
        private val RECLAIMABLE_STATUSES = setOf("idle", "standby", "done", "error", "cancelled", "incomplete")

        /** Computes 720p-capped portrait virtual display spec for multi-screen pool slots (cuts gralloc + bitmap RAM by 56%). */
        internal fun computePoolPortraitDisplaySpec(
            rawWidth: Int,
            rawHeight: Int,
            rawDpi: Int,
        ): Triple<Int, Int, Int> {
            val portraitW = minOf(rawWidth, rawHeight)
            val portraitH = maxOf(rawWidth, rawHeight)
            return SolDisplayGeometry.computeOptimalVirtualDisplaySpec(
                rawWidth = portraitW,
                rawHeight = portraitH,
                rawDpi = rawDpi.coerceIn(160, 840),
                maxShortSide = POOL_MAX_SHORT_SIDE,
            )
        }

        @Volatile
        private var activePoolInstance: SolMultiVirtualScreenPool? = null

        /** Non-eager snapshot of packages currently hosted on active shell VirtualDisplays in the pool. */
        internal fun activeShellDisplayPackages(): Set<String> {
            val pool = activePoolInstance ?: return emptySet()
            return pool.snapshotStates()
                .asSequence()
                .filter { it.backendMode == "shell_vd" && it.appPkg.isNotBlank() }
                .map { it.appPkg.trim() }
                .toSet()
        }

        private val DIRECT_APP_PKG_MAP = listOf(
            // Specific Lite / sub-brand variants MUST come BEFORE base app names!
            listOf("抖音极速版", "douyin lite") to "com.ss.android.ugc.aweme.lite",
            listOf("快手极速版", "kuaishou lite", "快手极速") to "com.kuaishou.nebula",
            listOf("百度极速版", "baidu lite") to "com.baidu.searchbox.lite",
            listOf("今日头条极速版", "头条极速版") to "com.ss.android.article.lite",
            listOf("京东极速版", "京喜特价") to "com.jd.jdlite",
            listOf("美团外卖") to "com.sankuai.meituan.takeoutnew",
            listOf("企业微信", "企微", "wecom", "wework") to "com.tencent.wework",
            listOf("番茄畅听") to "com.xs.fm",
            listOf("番茄小说", "番茄免费小说") to "com.dragon.read",
            listOf("红果短剧", "红果免费短剧") to "com.phoenix.read",
            listOf("点淘") to "com.taobao.live",
            listOf("chrome", "浏览器", "网页", "browser") to "com.android.chrome",
            listOf("夸克", "quark") to "com.quark.browser",
            listOf("uc浏览器", "uc") to "com.UCMobile",
            listOf("settings", "设置", "系统设置") to "com.android.settings",
            listOf("三星日历", "calendar", "日历", "日程") to "com.samsung.android.calendar",
            listOf("calendar", "日历", "日程") to "com.android.calendar",
            listOf("三星时钟", "clock", "时钟", "闹钟", "计时") to "com.sec.android.app.clockpackage",
            listOf("clock", "时钟", "闹钟", "计时") to "com.android.deskclock",
            listOf("三星计算器", "计算器", "calculator") to "com.sec.android.app.popupcalculator",
            listOf("三星笔记", "备忘录", "notes") to "com.samsung.android.app.notes",
            listOf("三星健康", "samsung health") to "com.sec.android.app.shealth",
            listOf("contacts", "通讯录", "联系人") to "com.android.contacts",
            listOf("淘特", "淘宝特价版") to "com.taobao.litetao",
            listOf("返利", "返利网") to "com.fanli.android.fans",
            listOf("taobao", "淘宝") to "com.taobao.taobao",
            listOf("闲鱼", "idlefish") to "com.taobao.idlefish",
            listOf("唯品会", "vipshop") to "com.achievo.vipshop",
            listOf("58同城") to "com.wuba",
            listOf("wechat", "微信") to "com.tencent.mm",
            listOf("meituan", "美团") to "com.sankuai.meituan",
            listOf("饿了么", "eleme") to "me.ele",
            listOf("大众点评", "点评") to "com.dianping.v1",
            listOf("jd", "京东") to "com.jingdong.app.mall",
            listOf("pdd", "pinduoduo", "拼多多", "拼夕夕") to "com.xunmeng.pinduoduo",
            listOf("得物") to "com.shizhuang.duapp",
            listOf("bili", "bilibili", "b站", "哔哩哔哩") to "tv.danmaku.bili",
            listOf("爱奇艺", "iqiyi") to "com.qiyi.video",
            listOf("腾讯视频") to "com.tencent.qqlive",
            listOf("芒果tv", "芒果视频") to "com.hunantv.imgo.samsung",
            listOf("芒果tv", "芒果视频") to "com.hunantv.imgo.activity",
            listOf("斗鱼", "斗鱼直播") to "air.tv.douyu.android",
            listOf("虎牙", "虎牙直播") to "com.duowan.kiwi",
            listOf("douyin", "抖音") to "com.ss.android.ugc.aweme",
            listOf("快手", "kuaishou") to "com.smile.gifmaker",
            listOf("今日头条", "头条") to "com.ss.android.article.news",
            listOf("百度网盘", "百度云") to "com.baidu.netdisk.samsung",
            listOf("百度网盘", "百度云") to "com.baidu.netdisk",
            listOf("百度地图") to "com.baidu.BaiduMap",
            listOf("google maps", "谷歌地图") to "com.google.android.apps.maps",
            listOf("百度", "baidu") to "com.baidu.searchbox",
            listOf("xiaohongshu", "小红书") to "com.xingin.xhs",
            listOf("alipay", "支付宝") to "com.eg.android.AlipayGphone",
            listOf("建设银行", "建行") to "com.chinamworld.main",
            listOf("掌上生活") to "com.cmbchina.ccd.pluto.cmbActivity",
            listOf("同花顺") to "com.hexin.plat.android",
            listOf("翼支付") to "com.chinatelecom.bestpayclient",
            listOf("中国电信", "电信营业厅") to "com.ct.client",
            listOf("交管12123", "12123") to "com.tmri.app.main",
            listOf("米家", "小米米家") to "com.xiaomi.smarthome",
            listOf("小米汽车") to "com.mi.car.mobile",
            listOf("极氪", "zeekr") to "com.zeekrlife.mobile",
            listOf("mercedes me", "奔驰app") to "com.daimler.ris.mercedesme.cn.android",
            listOf("deepseek") to "com.deepseek.chat",
            listOf("kimi") to "com.moonshot.kimichat",
            listOf("豆包") to "com.larus.nova",
            listOf("chatgpt") to "com.openai.chatgpt",
            listOf("grok") to "ai.x.grok",
            listOf("gemini") to "com.google.android.apps.bard",
            listOf("问道手游", "问道") to "com.gbits.atm.samsung",
            listOf("问道手游", "问道") to "com.gbits.atm",
            listOf("最美天气", "天气") to "com.icoolme.android.weather",
            listOf("墨迹天气", "墨迹") to "com.moji.mjweather",
            listOf("todesk") to "youqu.android.todesk",
            listOf("钉钉", "dingtalk") to "com.alibaba.android.rimet",
            listOf("飞书", "lark", "feishu") to "com.ss.android.lark",
            listOf("知乎", "zhihu") to "com.zhihu.android",
            listOf("微博", "weibo") to "com.sina.weibo",
            listOf("携程", "ctrip") to "ctrip.android.view",
            listOf("同程旅行", "同程") to "com.tongcheng.android",
            listOf("booking") to "com.booking",
            listOf("滴滴", "didi") to "com.sdu.didi.psnger",
            listOf("12306", "铁路12306") to "com.MobileTicket",
            listOf("喜马拉雅") to "com.ximalaya.ting.android",
            listOf("网易云音乐", "网易云") to "com.netease.cloudmusic",
            listOf("qq音乐") to "com.tencent.qqmusic",
            listOf("qq邮箱") to "com.tencent.androidqqmail",
            listOf("outlook") to "com.microsoft.office.outlook",
            listOf("github") to "com.github.android",
            listOf("qq") to "com.tencent.mobileqq",
            listOf("youtube") to "com.google.android.youtube",
            listOf("gmail") to "com.google.android.gm",
            listOf("maps", "高德", "高德地图") to "com.autonavi.minimap",
        )

        private val CANDIDATE_APP_NAMES = listOf(
            "抖音极速版" to "抖音极速版", "快手极速版" to "快手极速版", "百度极速版" to "百度极速版",
            "头条极速版" to "今日头条极速版", "番茄小说" to "番茄小说", "番茄畅听" to "番茄畅听",
            "红果短剧" to "红果免费短剧", "点淘" to "点淘", "京东极速版" to "京东极速版",
            "美团外卖" to "美团外卖", "企业微信" to "企业微信", "微信" to "微信", "淘宝" to "淘宝",
            "闲鱼" to "闲鱼", "美团" to "美团", "饿了么" to "饿了么", "大众点评" to "大众点评",
            "京东" to "京东", "拼多多" to "拼多多", "得物" to "得物",
            "B站" to "哔哩哔哩", "bilibili" to "哔哩哔哩", "哔哩哔哩" to "哔哩哔哩",
            "抖音" to "抖音", "快手" to "快手", "小红书" to "小红书", "支付宝" to "支付宝",
            "高德" to "高德地图", "百度地图" to "百度地图", "百度" to "百度", "夸克" to "夸克",
            "携程" to "携程", "滴滴" to "滴滴出行", "飞书" to "飞书", "钉钉" to "钉钉",
            "知乎" to "知乎", "微博" to "微博", "喜马拉雅" to "喜马拉雅", "设置" to "设置",
            "Settings" to "Settings", "日历" to "Calendar", "Calendar" to "Calendar",
            "时钟" to "Clock", "Clock" to "Clock", "通讯录" to "Contacts", "Contacts" to "Contacts",
            "浏览器" to "Chrome", "Chrome" to "Chrome", "Gmail" to "Gmail", "YouTube" to "YouTube",
        )

        private val CONTINUOUS_REWARD_TASK_RE = Regex(
            """(撸金币|领金币|赚金币|刷金币|攒金币|淘金币|领京豆|领现金|赚现金|刷.{0,4}视频|看.{0,4}视频|看.{0,4}广告|领红包|签到|打卡|领券|神券|做任务|逛街领|浏览\d*秒|开宝箱|农场|浇水|芭芭拉|领积分|挂机|连刷|一直刷|自动刷|earn\s*coins?|watch\s*ads?|daily\s*check[\s-]*in)""",
            RegexOption.IGNORE_CASE,
        )

        private val OPEN_ENDED_REWARD_TASK_RE = Regex(
            """(撸金币|领金币|赚金币|刷金币|攒金币|淘金币|领京豆|领现金|赚现金|领红包|签到|打卡|开宝箱|领积分|挂机|连刷|一直刷|自动刷|earn\s*coins?|watch\s*ads?|daily\s*check[\s-]*in)""",
            RegexOption.IGNORE_CASE,
        )

        private val FINITE_COUNT_TASK_RE = Regex(
            """([一二两三四五六七八九十1-9]\s*(?:个|条|篇|家|部|首)\s*(?:视频|广告|帖子|笔记|店铺|商品)|告诉我看到了什么|汇总给我)""",
        )

        private val EXPLICIT_SEARCH_VERB_RE = Regex(
            """(搜索|搜一下|\bsearch\s+for\b|\bsearch\b)""",
            RegexOption.IGNORE_CASE,
        )

        internal fun isContinuousRewardTaskGoal(goal: String): Boolean =
            CONTINUOUS_REWARD_TASK_RE.containsMatchIn(goal.trim())

        internal fun computeSlotStepBudget(goal: String): Int =
            if (isContinuousRewardTaskGoal(goal)) 60 else 24

        /**
         * Prunes raw 16-column `SolShellUiTree.dumpUiTreeTsv()` into compact visible interactive/labeled
         * lines so real buttons at the bottom of complex feeds/reward pages are NEVER truncated by empty layout wrappers!
         */
        internal fun formatPrunedShellTsvForPrompt(rawTsv: String, maxLines: Int = 44): String {
            if (rawTsv.isBlank()) return ""
            val out = ArrayList<String>(maxLines)
            var idx = 0
            for (line in rawTsv.lineSequence()) {
                if (line.isBlank() || line.startsWith("#")) continue
                val p = line.split('\t')
                if (p.size < 15 || p[11] != "1") continue // skip invisible
                val txt = p[1].trim()
                val desc = p[2].trim()
                val hint = p[3].trim()
                val clickable = p[5] == "1"
                val editable = p[6] == "1"
                val scrollable = p[9] == "1"
                val label = txt.ifBlank { desc }.ifBlank { hint }
                if (label.isBlank() && !editable) continue
                val cx = p[13].toIntOrNull()?.coerceIn(0, 999) ?: continue
                val cy = p[14].toIntOrNull()?.coerceIn(0, 999) ?: continue
                idx++
                val flags = buildString {
                    if (clickable) append("[CLICK]")
                    if (editable) append("[EDIT]")
                    if (scrollable) append("[SCROLL]")
                }
                out += "#$idx \"${label.take(40).replace('"', '\'')}\" $flags @($cx,$cy)"
                if (out.size >= maxLines) break
            }
            return out.joinToString("\n")
        }

        private val KNOWN_APP_ALIAS_PREFIXES: List<String> = (
            DIRECT_APP_PKG_MAP.flatMap { it.first } + CANDIDATE_APP_NAMES.map { it.first }
        ).distinctBy { it.lowercase() }.sortedByDescending { it.length }

        private val COMPOUND_ACTION_IN_OPEN_RE = Regex(
            """(并|然后|再|搜|查|买|点|发|看|刷|领|抢|找|聊|订|比价|播放|登录|关注|点赞|评论|加购|下单|支付|回复|输入|写|去|给|帮)""",
            RegexOption.IGNORE_CASE,
        )

        private val EXPLICIT_MULTI_VSCREEN_RE = Regex(
            """(多个虚拟屏|同时开.*虚拟屏|开[两二2三3四4]个虚拟屏|并行.*虚拟屏|同时显示.*虚拟屏|虚拟屏.*并行|双虚拟屏|多屏并行|virtual\s*screens?.*parallel|parallel\s*virtual\s*screens?|(?:open|run|launch|start|show)\s*(?:two|2|three|3|four|4|multiple|multi)\s*virtual\s*screens?)""",
            RegexOption.IGNORE_CASE,
        )

        private val NATURAL_PARALLEL_CUE_RE = Regex(
            """(同时|一起|顺便|顺手|分别|一边.{2,24}一边|并行|多屏|多个虚拟屏|双虚拟屏|parallel|at the same time|simultaneously)""",
            RegexOption.IGNORE_CASE,
        )

        private val SEQUENTIAL_DEPENDENCY_RE = Regex(
            """(把.{0,14}(?:结果|价格|链接|内容|截图|信息).{0,6}(?:发给|转发|复制|告诉|整理|汇总)|查完再|比价后发|对比后发|然后把|接着把|再去对比|综合对比)""",
        )

        private fun inferStaticAppKeyForCoalescing(clause: String): String? {
            val low = clause.lowercase()
            for ((kws, pkg) in DIRECT_APP_PKG_MAP) {
                if (kws.any { low.contains(it.lowercase()) }) return pkg
            }
            for ((kw, label) in CANDIDATE_APP_NAMES) {
                if (low.contains(kw.lowercase())) return label
            }
            return null
        }

        /**
         * Pure JVM-testable parser for BOTH explicit multi-screen commands AND natural independent
         * parallel multi-app fan-out requests (e.g. "同时查高德路线、美团评分、帮我回复微信"),
         * rejecting data-dependent sequential chains and coalescing same-package subtasks!
         */
        fun parseParallelRequestStatic(task: String, shellConnected: Boolean = true): List<String>? {
            val clean = task.trim()
            if (clean.length < 8) return null
            val low = clean.lowercase()

            val explicitMulti = EXPLICIT_MULTI_VSCREEN_RE.containsMatchIn(low)
            if (!explicitMulti && SEQUENTIAL_DEPENDENCY_RE.containsMatchIn(clean)) return null
            if (!explicitMulti && !NATURAL_PARALLEL_CUE_RE.containsMatchIn(clean)) return null

            val stripped = clean
                .replace(Regex("""^(?:帮我|请)?(?:同时|顺便|分别)?(?:打开|开|启动|显示)?(?:[两二2三3四4多]个)?(?:并行)?(?:虚拟屏)?[，,：:\s]*"""), "")
                .replace(Regex("""^(?:please\s+)?(?:open|run|launch|start|show)\s+(?:two|2|three|3|four|4|multiple)\s+(?:parallel\s+)?virtual\s+screens?(?:\s+in\s+parallel)?(?:[:,\s-]+)?""", RegexOption.IGNORE_CASE), "")
                .trim()

            val rawParts = Regex(
                """(?:第?[一二三四1234]个(?:虚拟屏)?|一个|另一个|还有一个|一边|另一边|同时|另外|并且|顺便|以及|first|second|third|one\s+(?:to\s+)?|another\s+(?:to\s+)?)[：:\s]*|[、；;\n]|，(?=\s*(?:用|在|去|打开|查|帮我|回复|搜|看|发|给))|,\s*(?=and\s+|then\s+|one\s+|second\s+)""",
                RegexOption.IGNORE_CASE,
            )
                .split(stripped)
                .map { it.trim().trim('，', ',', '。', '；', ';', '、', '和', '与') }
                .filter { it.length >= 3 }

            if (rawParts.size < 2) {
                if (!explicitMulti) return null
                if (stripped.equals("for work", ignoreCase = true) || stripped.isBlank()) {
                    return listOf("打开 Chrome 查今日行业热点", "打开设置查看系统状态")
                }
                return listOf(stripped, "待命虚拟屏（可随时接管或派发任务）")
            }

            // Coalesce subtasks targeting the SAME package so Android singleTask never thrashes across sibling VDs!
            val groupedByPkg = LinkedHashMap<String, MutableList<String>>()
            var anonIdx = 0
            for (part in rawParts) {
                val key = inferStaticAppKeyForCoalescing(part) ?: "anon_${anonIdx++}"
                groupedByPkg.getOrPut(key) { mutableListOf() }.add(part)
            }
            val independentSubtasks = groupedByPkg.values.map { it.joinToString("，并且") }.take(MAX_SLOTS)

            if (!explicitMulti && (independentSubtasks.size < 2 || !shellConnected)) return null
            return independentSubtasks
        }

        /**
         * Pure parser for natural-language numbered virtual screen instructions (Voice or Text):
         * e.g. "在1打开抖音", "在11号屏搜美食", "在虚拟屏1点返回", "1号屏打开微信", "接管11号屏", "关闭虚拟屏2".
         */
        fun parseDirectedSlotRequestStatic(text: String): DirectedSlotCommand? {
            val clean = text.trim()
            if (clean.length < 2) return null

            fun parseNum(raw: String): Int? = when (raw.trim()) {
                "一" -> 1
                "二", "两" -> 2
                "三" -> 3
                "四" -> 4
                else -> raw.trim().toIntOrNull()
            }

            fun classifyBody(rawBody: String): Pair<String, String> {
                val body = rawBody.trim().trimStart('，', ',', '：', ':', ' ')
                return when {
                    Regex("""^(?:返回|后退|退回|上一页|点返回|back)$""", RegexOption.IGNORE_CASE).matches(body) -> "back" to body
                    Regex("""^(?:回桌面|回主页|桌面|主页|home)$""", RegexOption.IGNORE_CASE).matches(body) -> "home" to body
                    Regex("""^(?:拉回主屏|移回主屏|移到主屏|切回主屏|拉回|上主屏|to\s*main)$""", RegexOption.IGNORE_CASE).matches(body) -> "to_main" to body
                    Regex("""^(?:接管|人工接管|暂停|我来操作|takeover)$""", RegexOption.IGNORE_CASE).matches(body) -> "takeover" to body
                    Regex("""^(?:交回|恢复|继续执行|交给你|resume)$""", RegexOption.IGNORE_CASE).matches(body) -> "resume" to body
                    Regex("""^(?:关闭|关掉|退出|close)$""", RegexOption.IGNORE_CASE).matches(body) -> "close" to body
                    Regex("""^(?:查看|显示|放大|聚焦|focus)$""", RegexOption.IGNORE_CASE).matches(body) -> "focus" to body
                    Regex("""^(?:打开|启动|进|进入|open|launch)\s*([^\s，,。；;]{1,18})$""", RegexOption.IGNORE_CASE).matches(body) -> {
                        val appName = Regex("""^(?:打开|启动|进|进入|open|launch)\s*([^\s，,。；;]{1,18})$""", RegexOption.IGNORE_CASE)
                            .find(body)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                        val hasAliasActionTail = KNOWN_APP_ALIAS_PREFIXES.any { alias ->
                            if (appName.length > alias.length && appName.startsWith(alias, ignoreCase = true)) {
                                val tail = appName.substring(alias.length)
                                    .replace(Regex("""^(?:app|应用|软件|待命|一下)$""", RegexOption.IGNORE_CASE), "")
                                tail.isNotEmpty()
                            } else {
                                false
                            }
                        }
                        if (appName.isNotBlank() && !hasAliasActionTail && !COMPOUND_ACTION_IN_OPEN_RE.containsMatchIn(appName)) {
                            "open_app" to appName
                        } else {
                            "run" to body
                        }
                    }
                    else -> "run" to body
                }
            }

            val prefixActionRe = Regex(
                """^(?:帮我|请)?(接管|人工接管|控制|暂停|恢复|交回|继续|关闭|关掉|关|查看|显示|打开|切到|聚焦|拉回|移回主屏|返回)\s*(?:第)?\s*(?:虚拟屏|独立屏|副屏|屏幕|屏)?\s*#?(\d{1,3}|[一二两三四])\s*(?:号虚拟屏|号独立屏|号屏|号)?\s*(.*)$""",
                RegexOption.IGNORE_CASE,
            )
            prefixActionRe.matchEntire(clean)?.let { m ->
                val verb = m.groupValues[1]
                val num = parseNum(m.groupValues[2])
                val tail = m.groupValues[3].trim()
                if (num != null && num > 0) {
                    val hasExplicitScreenWord = clean.contains("屏") || verb in setOf("接管", "人工接管", "交回", "拉回", "移回主屏", "聚焦")
                    if (hasExplicitScreenWord) {
                        val kind = when {
                            verb in setOf("接管", "人工接管", "暂停") && tail.isEmpty() -> "takeover"
                            verb in setOf("恢复", "交回", "继续") && tail.isEmpty() -> "resume"
                            verb in setOf("关闭", "关掉", "关") && tail.isEmpty() -> "close"
                            verb in setOf("拉回", "移回主屏") && tail.isEmpty() -> "to_main"
                            verb == "返回" && tail.isEmpty() -> "back"
                            verb in setOf("查看", "显示", "切到", "聚焦", "控制", "打开") && tail.isEmpty() -> "focus"
                            tail.isNotEmpty() -> classifyBody(tail).first
                            else -> "focus"
                        }
                        val body = if (tail.isNotEmpty()) classifyBody(tail).second else clean
                        return DirectedSlotCommand(screenNumber = num, actionKind = kind, commandBody = body)
                    }
                }
            }

            val targetedPatterns = listOf(
                Regex(
                    """^(?:帮我|请)?(?:在|用|让|把|给)?\s*(?:第)?\s*(?:(?:虚拟屏|独立屏|副屏|屏幕|屏)\s*#?(\d{1,3}|[一二两三四])\s*(?:号|上|里|中)?|#?(\d{1,3}|[一二两三四])\s*(?:号虚拟屏|号独立屏|号屏幕|号屏))\s*[，,：:\s]*(.+)$""",
                    RegexOption.IGNORE_CASE,
                ),
                Regex(
                    """^(?:帮我|请)?(?:在|用|让|给)\s*#?(\d{1,3}|[一二两三四])\s*[，,：:\s]*((?:打开|启动|进|进入|搜|搜索|查|查找|点|点击|滑|滑动|刷|看|发|发送|输入|写|买|帮我|返回|点返回|回主页|桌面|接管|暂停|恢复|交回|关闭|关掉|拉回|移回主屏|移到主屏|切回|去|找|登录|领|抢|刷视频|放|播|播放|打开一下).+)$""",
                    RegexOption.IGNORE_CASE,
                ),
                Regex(
                    """^(?:on\s+|in\s+|use\s+)?(?:virtual\s*screen|screen|display)\s*#?(\d{1,3})\s*[:,]?\s+(.+)$""",
                    RegexOption.IGNORE_CASE,
                ),
            )
            for (re in targetedPatterns) {
                val m = re.matchEntire(clean) ?: continue
                val rawNum = if (m.groupValues.size >= 4) {
                    m.groupValues[1].ifEmpty { m.groupValues[2] }
                } else {
                    m.groupValues[1]
                }
                val body = m.groupValues.last().trim()
                val num = parseNum(rawNum) ?: continue
                if (num <= 0 || body.isEmpty()) continue
                val (kind, normalizedBody) = classifyBody(body)
                return DirectedSlotCommand(screenNumber = num, actionKind = kind, commandBody = normalizedBody)
            }
            return null
        }
    }
}
