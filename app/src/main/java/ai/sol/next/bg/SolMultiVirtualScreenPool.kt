/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import ai.sol.next.bridge.MobileQqLevel
import ai.sol.next.bridge.MobileScreenSteps
import ai.sol.next.bridge.MobilePinnedCall
import ai.sol.next.bridge.MobilePinnedCli
import ai.sol.next.bridge.MobilePinnedSessionWarmup
import ai.sol.next.bridge.runMobilePinnedCli
import ai.sol.next.bridge.CliScreenPlan
import ai.sol.next.core.agent.LocalScreenAgent
import ai.sol.next.core.agent.SolSensitiveGuard
import ai.sol.next.core.graph.LiveSteerBus
import ai.sol.next.core.graph.ResumePlan
import ai.sol.next.core.hyper.SolBlockerStateMachine
import ai.sol.next.core.net.LiveUsage
import ai.sol.next.core.net.SolMeshClient
import ai.sol.next.os.SolOsAccessibilityService
import ai.sol.next.os.SeriesPackages
import ai.sol.next.plugins.SolQrEngine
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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import ai.sol.next.os.SolAdpfEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** One live shared-screen observation. Node bounds and actions use [width] x [height] pixels. */
internal data class SharedScreen(
    val nodes: String,
    val jpeg: ByteArray?,
    val width: Int,
    val height: Int,
    val frameEpoch: Long,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val inputWidth: Int,
    val inputHeight: Int,
    val nodeHandles: Map<Int, SolOsAccessibilityService.LiveElementHandle>,
    val capturedAtUptimeMs: Long,
    val visualSignature: Long,
    val clickHints: String,
    // Local only, never an attachment or action handle. Cleared with the grant.
    val passiveArgb: IntArray? = null,
    val rotation: Int = -1,
)

/** A passive change report. Deliberately cannot be used as an input observation. */
internal data class SharedUpdate(
    val nodes: String,
    val argb: IntArray?,
    val width: Int,
    val height: Int,
    val frameEpoch: Long,
    val capturedAtUptimeMs: Long,
    val visualSignature: Long,
)

/** Reject a mismatched capture mode even if a future caller accidentally used an action read. */
internal fun SharedScreen.passiveUpdate(includeImage: Boolean): SharedUpdate? {
    if (nodeHandles.isNotEmpty() || clickHints.isNotEmpty() || jpeg != null ||
        includeImage != (passiveArgb != null)) return null
    if (includeImage && (width !in 1..960 || height !in 1..960 || passiveArgb?.size != width * height)) return null
    return SharedUpdate(nodes, passiveArgb, width, height, frameEpoch, capturedAtUptimeMs, visualSignature)
}

/** A mirror never owns a handoff. A handoff never doubles as a mirror. */
internal fun SolMultiVirtualScreenPool.SlotView.matchesSharedRead(
    expected: SolMultiVirtualScreenPool.SlotView, mirror: Boolean, workerIdle: Boolean,
): Boolean {
    if (isSecureProtected || expected.isSecureProtected || !contentReady || taskActive ||
        appPkg != expected.appPkg || inputWidth != expected.inputWidth || inputHeight != expected.inputHeight ||
        expected.backendMode != "shell_vd" || expected.displayId <= 0 ||
        appPkg.startsWith("ai.sol.next") || !ComputerUseObservation.shareablePackage(appPkg)) return false
    if (!mirror) return expected.humanTakeover && humanTakeover && matchesTarget(expected)
    return workerIdle && !humanTakeover && !expected.humanTakeover &&
        frameWidth == expected.frameWidth && frameHeight == expected.frameHeight &&
        ComputerUseObservation.eligible(expected) && ComputerUseObservation.sameTarget(expected, this)
}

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
        @kotlinx.serialization.Transient val audioNotice: String = "",
        @kotlinx.serialization.Transient val previewEpoch: Long = 0L,
        @kotlinx.serialization.Transient val contentReady: Boolean = false,
        @kotlinx.serialization.Transient val inputWidth: Int = frameWidth,
        @kotlinx.serialization.Transient val inputHeight: Int = frameHeight,
        @kotlinx.serialization.Transient val controlEpoch: Long = 0,
        @kotlinx.serialization.Transient val taskActive: Boolean = false,
        @kotlinx.serialization.Transient val acceptsGuidance: Boolean = true,
        @kotlinx.serialization.Transient val waitingForConfirmation: Boolean = false,
    )

    @Serializable
    data class PoolSnapshot(
        val visible: Boolean,
        val activeCount: Int,
        val slots: List<SlotView>,
        val focusedSlotId: String? = null,
    )

    enum class SlotAddress { INDEX, DISPLAY, LEGACY_NUMBER }

    data class DirectedSlotCommand(
        val screenNumber: Int,
        val actionKind: String, // "run" | "open_app" | "takeover" | "resume" | "back" | "home" | "to_main" | "close" | "focus"
        val commandBody: String,
        val address: SlotAddress = SlotAddress.INDEX,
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

    private inner class LiveSlot(
        val id: String,
        val index: Int,
        @Volatile var title: String,
        @Volatile var task: String,
        @Volatile var appPkg: String = "",
        @Volatile var vd: SolVirtualDisplay? = null,
        @Volatile var status: String = "idle",
        humanTakeover: Boolean = false,
        @Volatile var lastExecutionStatus: String = "idle",
        @Volatile var lastStep: String = "就绪",
        @Volatile var resultSummary: String = "",
        @Volatile var audioState: VirtualAudioGuard.State = VirtualAudioGuard.State.IDLE,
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
        var frameJob: Job? = null,
        val inputChannel: Channel<SlotIoItem> = Channel(Channel.UNLIMITED),
        var inputJob: Job? = null,
        val logs: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList(),
    ) {
        val chatFrames = VirtualScreenFeed()
        var dockVoice: DockVoiceLease<SolVirtualDisplay>? = null
        val touchHold = SlotTouchHold()
        val conversation = MobileScreenLease {
            chatFrames.clear()
            _conversationRevision.value++
        }
        val pause = VirtualTaskPause(humanTakeover)
        var humanTakeover: Boolean
            get() = pause.manual
            set(value) {
                if (value) {
                    chatFrames.clear()
                    conversation.clear()
                }
                pause.manual = value
            }
        var controlEpoch = 0L
        var computerEpoch = -1L
        var launchingPackage = ""
        var pendingQuestions = 0
        var displayBinding: SlotDisplayBinding<SolVirtualDisplay>? = null
        var wallCollectors = 0 // Actual GPU and bitmap views of this display, guarded by lock.
        @Volatile var job: Job? = null
            set(value) {
                if (field !== value) {
                    chatFrames.clear()
                    controlEpoch++
                    touchHold.reset()
                    pendingQuestions = 0
                    launchingPackage = ""
                    displayBinding = if (value != null) vd?.let { SlotDisplayBinding(it) } else null
                }
                field = value
            }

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
                muted = audioState == VirtualAudioGuard.State.QUIET,
                audioNotice = audioState.notice,
                previewEpoch = previewEpoch,
                contentReady = SlotPreviewPolicy.ready(displayState),
                inputWidth = if (activeVd == null) geomW else cachedInputWidth.takeIf { it > 0 } ?: geomW,
                inputHeight = if (activeVd == null) geomH else cachedInputHeight.takeIf { it > 0 } ?: geomH,
                controlEpoch = controlEpoch,
                taskActive = lastExecutionStatus == "running" && job?.isCompleted == false,
                acceptsGuidance = worker?.mobileGuidance?.accepting ?: true,
                waitingForConfirmation = pendingQuestions > 0 && job?.isActive == true,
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

    /** A delayed input never follows the slot ID into another app, viewport or control epoch. */
    private inner class ManualInput(
        val slot: LiveSlot,
        val vd: SolVirtualDisplay,
        val lease: SlotInputLease,
    ) {
        private val viewport = vd.viewportFlow.value

        fun currentLocked(): Boolean =
            slots[slot.id] === slot && slot.vd === vd && vd.aliveCached && vd.viewportFlow.value == viewport &&
                slot.computerEpoch != slot.controlEpoch && (slot.dockVoice == null || slot.humanTakeover) &&
                vd.belongsTo(app.bgHelper.currentShell()) && lease.accepts(
                    slot.toView(), currentScreenAccount(), slot.screenOwner(), android.os.SystemClock.uptimeMillis())

        fun current(): Boolean = synchronized(lock) { currentLocked() }
    }

    private fun manualInput(
        slotId: String, takeover: Boolean, expected: SlotView? = null, moveToMain: Boolean = false,
    ): ManualInput? {
        val (slot, vd, before) = synchronized(lock) {
            val slot = slots[slotId] ?: return null
            val vd = slot.vd ?: return null
            val now = slot.toView()
            if (!vd.aliveCached || (!moveToMain && now.isSecureProtected) ||
                (expected != null && (!now.matchesTarget(expected) || now.appPkg != expected.appPkg))) return null
            Triple(slot, vd, now)
        }
        val target = if (takeover && !before.humanTakeover) {
            if (!setHumanTakeover(slotId, true, before).first) return null
            before.copy(humanTakeover = true, status = "human_takeover", controlEpoch = before.controlEpoch + 1)
        } else before
        return synchronized(lock) {
            val lease = SlotInputLease(target, currentScreenAccount(), slot.screenOwner(),
                android.os.SystemClock.uptimeMillis(), moveToMain)
            ManualInput(slot, vd, lease).takeIf { it.currentLocked() }
        }
    }

    private fun dispatchSlotIo(input: ManualInput, block: suspend () -> Boolean): Boolean {
        val slot = input.slot
        if (isOnMainLooper()) {
            return slot.inputChannel.trySend(SlotIoItem(run = { if (input.current()) block() })).isSuccess
        }
        val latch = CountDownLatch(1)
        val result = AtomicBoolean(false)
        val sent = slot.inputChannel.trySend(
            SlotIoItem(
                run = {
                    try {
                        if (input.current()) result.set(block())
                    } finally {
                        latch.countDown()
                    }
                },
                onCancel = { latch.countDown() },
            ),
        ).isSuccess
        if (!sent) return false
        try {
            return latch.await(SlotInputLease.TIMEOUT_MS, TimeUnit.MILLISECONDS) && result.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } finally {
            input.lease.cancel()
        }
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
    private val skydiveRevealSeq = AtomicLong(0L)
    private val _skydiveRevealEvent = MutableStateFlow<Pair<Long, String>?>(null)
    /** Monotonic reveal pulse (`seq to slotId`) so bottom-right chat PiP immediately surfaces & focuses active Skydive slots. */
    val skydiveRevealEvent: StateFlow<Pair<Long, String>?> = _skydiveRevealEvent.asStateFlow()
    private val slotLiveTouchExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
                ai.sol.next.os.SolAdpfEngine.registerHotThread(android.os.Process.myTid())
            }
            r.run()
        }, "sol-wall-live-touch").apply { isDaemon = true }
    }
    // The helper serializes display allocation. Limit concurrent reader/EGL initialization too.
    private val vdProvisionExecutor = run {
        val count = MobileDisplayLoad.provisioningThreads(Runtime.getRuntime().availableProcessors())
        java.util.concurrent.ThreadPoolExecutor(
            count, count, 30L, TimeUnit.SECONDS, java.util.concurrent.ArrayBlockingQueue(MAX_SLOTS),
            java.util.concurrent.ThreadFactory { work -> Thread(work, "sol-vd-provision").apply { isDaemon = true } },
        ).apply { allowCoreThreadTimeOut(true) }
    }
    private val slotLiveFrames = LiveFrameQueue(slotLiveTouchExecutor)

    /** Preserve gesture boundaries. A busy helper only needs the latest pending position. */
    fun commitSlotMultiTouch(
        slotId: String,
        pointerIds: IntArray,
        normXs: FloatArray,
        normYs: FloatArray,
        states: IntArray,
        count: Int,
        expected: SlotView? = null,
    ): Boolean = queueSlotTouch(slotId, pointerIds, normXs, normYs, states, count, expected) != null

    /** Return the accepted generation synchronously. Never sample a later handoff as our own. */
    internal fun queueSlotTouch(
        slotId: String, pointerIds: IntArray, normXs: FloatArray, normYs: FloatArray,
        states: IntArray, count: Int, expected: SlotView?,
    ): SlotView? {
        if (!SlotTouchPacket.valid(pointerIds, normXs, normYs, states, count)) return null
        val slot: LiveSlot
        val vd: SolVirtualDisplay
        val before: SlotView
        val handoff: Boolean
        synchronized(lock) {
            slot = slots[slotId] ?: return null
            vd = slot.vd ?: return null
            if (!vd.aliveCached || vd.isSecureProtected ||
                (expected != null && !slot.acceptsPipTouch(expected, vd))) return null
            handoff = !slot.humanTakeover || slot.computerEpoch == slot.controlEpoch
            if (handoff && !SlotTouchPacket.mayClaim(states, count)) return null
            before = expected ?: slot.toView()
        }
        val observed = vd.viewportFlow.value
        val target = if (handoff) {
            if (!setHumanTakeover(slotId, true, before).first) return null
            before.copy(humanTakeover = true, status = "human_takeover", controlEpoch = before.controlEpoch + 1)
        } else before
        fun ownsLocked(): Boolean = slots[slotId] === slot && slot.vd === vd && vd.aliveCached &&
            slot.controlEpoch == target.controlEpoch && slot.humanTakeover && slot.computerEpoch != target.controlEpoch
        fun currentLocked(): Boolean = slot.previewEpoch == target.previewEpoch &&
            observed == vd.viewportFlow.value && !vd.isSecureProtected &&
            (expected == null || slot.acceptsPipTouch(target, vd))
        if (handoff && !synchronized(lock) { ownsLocked() && currentLocked() }) return null
        val idsCopy = pointerIds.copyOf(count)
        val xs = normXs.copyOf(count)
        val ys = normYs.copyOf(count)
        val stCopy = states.copyOf(count)
        val movesOnly = stCopy.all { it == 1 }
        val accepted = slotLiveFrames.offer(vd, idsCopy, observed?.rotation ?: -1, movesOnly, target.controlEpoch) {
            val dispatch = synchronized(lock) {
                if (!ownsLocked()) return@offer
                if (currentLocked() && slot.touchHold.record(target, idsCopy, stCopy)) true else {
                    if (!slot.touchHold.consume(target)) return@offer
                    false
                }
            }
            if (!dispatch) {
                vd.releaseTouchFrame()
                return@offer
            }
            val t0 = System.nanoTime()
            val sent = runCatching { vd.commitMultiTouchFrameNorm(idsCopy, xs, ys, stCopy, count) }.getOrDefault(false)
            if (!sent && synchronized(lock) { ownsLocked() && slot.touchHold.consume(target) }) vd.releaseTouchFrame()
            ai.sol.next.os.SolAdpfEngine.reportHotWork(System.nanoTime() - t0)
        }
        return if (accepted) target else null
    }

    /** Only cancel the original manual controller. A delayed teardown must not release a newer finger. */
    fun releaseSlotLiveTouch(slotId: String, expected: SlotView? = null) {
        fun currentLocked(): SolVirtualDisplay? {
            val slot = slots[slotId] ?: return null
            if (expected == null) return slot.vd
            if (slot.controlEpoch != expected.controlEpoch || !slot.humanTakeover ||
                slot.computerEpoch == slot.controlEpoch) return null
            return slot.previewDisplay(expected)
        }
        val vd = synchronized(lock) { currentLocked() } ?: return
        slotLiveFrames.offer(vd, IntArray(0), -1, false) {
            val release = synchronized(lock) {
                val slot = slots[slotId] ?: return@synchronized false
                currentLocked() === vd && slot.touchHold.consume(expected)
            }
            if (release) runCatching { vd.releaseTouchFrame() }
        }
    }

    // A stale UP is deliberately suppressed. Cancel any held pointers on the original
    // display in FIFO order, before another gesture sees the new viewport.
    private fun LiveSlot.previewChangedLocked(display: SolVirtualDisplay) {
        previewEpoch++
        val held = touchHold.current ?: return
        slotLiveFrames.offer(display, IntArray(0), -1, false) {
            val release = synchronized(lock) {
                slots[id] === this && vd === display && display.aliveCached && humanTakeover &&
                    computerEpoch != controlEpoch && controlEpoch == held.controlEpoch && touchHold.consume(held)
            }
            if (release) display.releaseTouchFrame()
        }
    }

    /** Audio is scoped to this actual display, never a package cached by an earlier task. */
    fun toggleSlotAudioMute(slotId: String): Pair<Boolean, String> = toggleSlotAudioMute(slotId, null)

    internal fun toggleSlotAudioMute(slotId: String, expected: SlotView?): Pair<Boolean, String> {
        val (vd, mute) = synchronized(lock) {
            val slot = slots[slotId] ?: return false to "未找到虚拟屏"
            if (expected != null && (!slot.toView().matchesTarget(expected) ||
                    (slot.audioState == VirtualAudioGuard.State.QUIET) != expected.muted)) {
                return false to "虚拟屏或声音状态已变化，请重新操作"
            }
            val display = slot.vd ?: return false to "请先连接独立虚拟屏"
            display to (slot.audioState != VirtualAudioGuard.State.QUIET)
        }
        return vd.audio.toggle(app, scope, mute)
    }

    private val _snapshot = MutableStateFlow(PoolSnapshot(visible = false, activeCount = 0, slots = emptyList()))
    val snapshot: StateFlow<PoolSnapshot> = _snapshot.asStateFlow()
    private val _conversationRevision = MutableStateFlow(0L)
    internal val conversationRevision: StateFlow<Long> = _conversationRevision.asStateFlow()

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

    // A slot's previewEpoch changes on every content/geometry transition, including
    // STANDBY -> AWAITING -> ACTIVE. Capture must stay mounted through that first frame.
    // The frame flow is unique to the actual display even when Android reuses an id.
    internal class PipPreview(val id: String, private val displayId: Int, private val frames: StateFlow<Bitmap?>) {
        fun matches(slotId: String, actualId: Int, actualFrames: StateFlow<Bitmap?>): Boolean =
            id == slotId && displayId > Display.DEFAULT_DISPLAY && displayId == actualId && frames === actualFrames
    }
    private var pipPreview: PipPreview? = null // guarded by lock
    private var pipExpanded = false

    private fun LiveSlot.previewDisplay(expected: SlotView): SolVirtualDisplay? =
        vd?.takeIf {
            id == expected.id && expected.backendMode == "shell_vd" && expected.displayId > Display.DEFAULT_DISPLAY &&
                it.displayId == expected.displayId && previewEpoch == expected.previewEpoch && it.aliveCached
        }

    // Same generation checks as SlotView.matchesTarget without allocating a SlotView on every pointer sample.
    private fun LiveSlot.acceptsPipTouch(expected: SlotView, display: SolVirtualDisplay): Boolean =
        previewDisplay(expected) === display && controlEpoch == expected.controlEpoch &&
            humanTakeover == expected.humanTakeover && status == expected.status && task == expected.task &&
            appPkg == expected.appPkg && expected.contentReady && !expected.isSecureProtected && SlotPreviewPolicy.ready(display.displayState.value)

    internal fun pipSource(expected: SlotView): SolDualDisplayDriver.PreviewSource? = synchronized(lock) {
        slots[expected.id]?.previewDisplay(expected)?.let { SolDualDisplayDriver.PreviewSource(it) }
    }

    private fun PipPreview.currentDisplayLocked(): SolVirtualDisplay? =
        slots[id]?.vd?.takeIf { it.aliveCached && matches(id, it.displayId, it.liveFrames) }

    internal fun setPipPreview(owner: PipPreview, expanded: Boolean, visible: Boolean) {
        val wake = synchronized(lock) {
            if (visible) {
                val vd = owner.currentDisplayLocked() ?: return
                pipPreview = owner
                pipExpanded = expanded
                vd
            } else {
                // A late disposal must not hide a newer mount, even for the same slot.
                if (pipPreview !== owner) return
                pipPreview = null
                null
            }
        }
        scheduleCaptureThrottlingAndWake(wake)
    }

    internal fun refreshPipPreview(owner: PipPreview) {
        val wake = synchronized(lock) {
            if (pipPreview !== owner) return
            owner.currentDisplayLocked() ?: return
        }
        scheduleCaptureThrottlingAndWake(wake)
    }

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

    private val captureApplyLock = Any()
    private val captureRevision = AtomicLong()

    // A lazy job needs frames before start(). Conversely, writeTerminal updates the capture plan
    // from inside its still-active job, and that can be the last update for an idle display.
    private fun LiveSlot.needsAgentFrames(): Boolean {
        if (humanTakeover) return false
        if (status == "running") return true
        val owner = job ?: return false
        return if (BuildConfig.SOL_CODEX_MOBILE) {
            lastExecutionStatus == "running" && !owner.isCompleted && !owner.isCancelled
        } else owner.isActive
    }

    /**
     * Synchronizes per-slot ImageReader capture rate with actual wall visibility & focus state:
     * - Wall hidden: disables interactive capture on all slots and throttles preview on slots not actively running an agent loop.
     * - Phone PiP: keep only the selected preview live in addition to running agents. Explicit wall focus takes priority.
     * - Wall visible + focused slot: focused slot runs interactive 60–120 FPS capture; visible stage strips keep GPU Tee live.
     * - Wall visible + grid view: ALL visible slots keep crisp 60–120 FPS GPU Tee / preview parity with Main Virtual Screen!
     */
    private fun syncCaptureThrottling() {
        data class ThrottleTarget(val vd: SolVirtualDisplay, val interactive: Boolean, val visible: Boolean, val manual: Boolean)
        val (revision, targets) = synchronized(lock) {
            val pip = pipPreview
            val focus = requestedFocusSlotId
            // Dispatch and takeover can publish visible=true before a wall is actually mounted.
            val wallRequested = _snapshot.value.visible && (pip == null || focus != null)
            val list = order.mapNotNull { id ->
                val s = slots[id] ?: return@mapNotNull null
                val v = s.vd ?: return@mapNotNull null
                val runningAgent = s.needsAgentFrames()
                // The mobile chat can receive a wall request without ever mounting the wall.
                val wall = if (BuildConfig.SOL_CODEX_MOBILE) s.wallCollectors > 0 else wallRequested
                val selected = pip?.matches(id, v.displayId, v.liveFrames) == true
                val interactive = if (wall) focus == null || id == focus else selected && pipExpanded
                ThrottleTarget(v, interactive, wall || selected || runningAgent, s.humanTakeover)
            }
            captureRevision.incrementAndGet() to list
        }
        // IO updates can race a collapse or display replacement. Never apply an older plan last.
        synchronized(captureApplyLock) {
            if (revision != captureRevision.get()) return
            for (t in targets) {
                if (BuildConfig.SOL_CODEX_MOBILE) {
                    // Each display owns its own initial wake and transition state. Explicit
                    // wake requests above still run even when the rate did not change.
                    t.vd.applyMobilePreviewDemand(t.visible, t.interactive, t.manual)
                } else {
                    t.vd.setInteractive(t.interactive)
                    t.vd.setPreviewVisible(t.visible)
                }
            }
        }
    }

    /** Track mounted views without relaying frames or keeping another bitmap in memory. */
    @OptIn(kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi::class)
    private fun <T> wallFlow(slotId: String, source: (SolVirtualDisplay) -> StateFlow<T>): StateFlow<T>? {
        val slot = slots[slotId] ?: return null
        val display = slot.vd ?: return null
        val upstream = source(display)
        if (!BuildConfig.SOL_CODEX_MOBILE) return upstream
        fun changeCollectors(delta: Int) {
            val changed = synchronized(lock) {
                // A cancelled collector can outlive a helper reconnect or a replaced display.
                if (slots[slotId] !== slot || slot.vd !== display) return
                val mounted = slot.wallCollectors > 0
                slot.wallCollectors += delta
                mounted != (slot.wallCollectors > 0)
            }
            if (changed) scheduleCaptureThrottlingAndWake(if (delta > 0) display else null)
        }
        return object : StateFlow<T> by upstream {
            override suspend fun collect(collector: FlowCollector<T>): Nothing {
                changeCollectors(1)
                try {
                    upstream.collect(collector)
                } finally {
                    changeCollectors(-1)
                }
            }
        }
    }

    /** Direct 60 FPS live [StateFlow] of immutable upright preview bitmaps (zero-copy!). */
    fun slotLiveFramesFlow(slotId: String): StateFlow<Bitmap?>? =
        wallFlow(slotId) { it.liveFrames }

    /** R8-safe direct GPU preview active [StateFlow] for a slot's VirtualDisplay (zero reflection!). */
    fun slotDirectGpuActiveFlow(slotId: String): StateFlow<Boolean>? =
        wallFlow(slotId) { it.directGpuActive }

    fun slotSupportsDirectGpu(slotId: String): Boolean =
        slots[slotId]?.vd?.supportsDirectGpuSurface() == true

    private fun currentScreenAccount() = app.auth.account.value?.let { "${it.uid}@${it.loggedInAtMs}" }

    private fun LiveSlot.busyForLease() = dockVoice != null || job?.isCompleted == false || (humanTakeover && computerEpoch == controlEpoch) ||
        chatFrames.active(android.os.SystemClock.uptimeMillis())

    private fun LiveSlot.screenOwner() = conversation.current(android.os.SystemClock.elapsedRealtime(),
        busyForLease(), currentScreenAccount())

    private fun LiveSlot.available(owner: MobileScreenOwner?) = dockVoice == null && conversation.available(owner,
        android.os.SystemClock.elapsedRealtime(), busyForLease(), currentScreenAccount())

    private fun LiveSlot.bindOwner(owner: MobileScreenOwner?) = dockVoice == null && conversation.bind(owner,
        android.os.SystemClock.elapsedRealtime(), busyForLease(), currentScreenAccount())

    internal fun availableToConversation(slotId: String, owner: MobileScreenOwner?): Boolean =
        synchronized(lock) { slots[slotId]?.available(owner) == true }

    internal fun preferredConversationSlot(owner: MobileScreenOwner): String? = synchronized(lock) {
        slots.values.filter { it.screenOwner() == owner }.maxByOrNull { it.conversation.lastUse }?.id
    }

    private fun LiveSlot.claimDirect(owner: MobileScreenOwner?): Pair<String, SolVirtualDisplay>? {
        val display = vd ?: return null
        if (dockVoice != null) return null
        if (!ownsSkydiveDisplay(id, display) || job?.isCompleted == false || !bindOwner(owner)) return null
        return id to display
    }

    /** Pin the exact idle display for the microphone session. A worker is always
     * steered through its own capability, never through a second executor. */
    internal fun reserveDockVoice(selected: SlotView?, owner: MobileScreenOwner, ticket: Any): SlotView? {
        val id = selected?.id ?: ensureSkydiveSlot(screenOwner = owner)?.first ?: return null
        return synchronized(lock) {
            val slot = slots[id] ?: return null
            val now = slot.toView()
            if (!now.canReceiveTask(selected ?: now) || slot.busyForLease() ||
                slot.claimDirect(owner) == null) return null
            slot.dockVoice = DockVoiceLease(ticket, slot.vd ?: return null, owner, now)
            now
        }
    }

    internal fun ownsDockVoice(expected: SlotView, owner: MobileScreenOwner, ticket: Any): Boolean = synchronized(lock) {
        val slot = slots[expected.id] ?: return false
        // A rotation or first ACTIVE frame changes the preview epoch without replacing the
        // microphone's display. Never reuse this call lease as permission for a pointer event.
        val display = slot.vd ?: return false
        val heldBy = slot.screenOwner()
        slot.dockVoice?.owns(ticket, display, heldBy, slot.controlEpoch) == true &&
            slot.controlEpoch == expected.controlEpoch && heldBy == owner &&
            display.displayId == expected.displayId && display.aliveCached && !display.isSecureProtected &&
            !slot.humanTakeover && slot.job?.isCompleted != false && slot.pendingQuestions == 0
    }

    internal fun releaseDockVoice(owner: MobileScreenOwner, ticket: Any, temporary: Boolean) = synchronized(lock) {
        slots.values.firstOrNull { it.dockVoice?.ticket === ticket }?.let {
            it.dockVoice = null
            if (temporary && it.screenOwner() == owner) it.conversation.clear()
            else it.conversation.finish(owner, android.os.SystemClock.elapsedRealtime(), currentScreenAccount())
        }
    }

    /** Acquires an existing live virtual display slot (or creates one) for Skydive direct execution. */
    internal fun ensureSkydiveSlot(requestedScreen: String = "", screenOwner: MobileScreenOwner? = null): Pair<String, SolVirtualDisplay>? {
        val existing: Pair<String, SolVirtualDisplay>? = synchronized(lock) {
            val req = requestedScreen.trim()
            if (screenOwner != null && screenOwner.account != currentScreenAccount()) return null
            if (req.isEmpty() && screenOwner != null) preferredConversationSlot(screenOwner)?.let {
                return slots[it]?.claimDirect(screenOwner)
            }
            val byReq = if (req.isNotEmpty()) {
                val idx = req.toIntOrNull()
                slots.values.firstOrNull { s ->
                    (s.id.equals(req, ignoreCase = true) || (idx != null && s.index == idx)) &&
                        s.vd?.aliveCached == true && !s.humanTakeover && !s.vd!!.isSecureProtected
                }
            } else null
            if (req.isNotEmpty()) return byReq?.claimDirect(screenOwner)
            val chosen = slots.values.firstOrNull { s ->
                s.vd?.aliveCached == true && !s.humanTakeover && !s.vd!!.isSecureProtected &&
                    s.job?.isCompleted != false && s.available(screenOwner)
            }
            chosen?.claimDirect(screenOwner)
        }
        if (existing != null) return existing
        val created = createStandbySlot(requireDisplay = true) ?: return null
        return synchronized(lock) {
            slots[created.id]?.claimDirect(screenOwner)
        }
    }

    internal fun observationSlot(screen: String, screenOwner: MobileScreenOwner? = null): Pair<String, SolVirtualDisplay>? = synchronized(lock) {
        val snapshot = _snapshot.value
        val preferred = if (screen.isBlank()) screenOwner?.let { preferredConversationSlot(it) } else null
        val id = preferred ?: VirtualScreenFeed.select(screen, snapshot.focusedSlotId.takeIf { snapshot.visible },
            slots.values.filter { it.vd != null }.map { it.id to it.index }) ?: return@synchronized null
        slots[id]?.claimDirect(screenOwner)
    }

    internal fun openChatFeed(id: String, vd: SolVirtualDisplay, owner: MobileScreenOwner?,
                              feedOwner: Any, operation: Boolean = false): Pair<VirtualScreenFeed, Long>? = synchronized(lock) {
        val slot = slots[id] ?: return null
        if (slot.dockVoice != null || slot.job?.isCompleted == false || slot.screenOwner() != owner) return null
        val feed = chatFeed(id, vd) ?: return null
        feed to feed.open(feedOwner, android.os.SystemClock.uptimeMillis(), vd.frameEpoch, operation)
    }

    internal fun chatFeed(id: String, vd: SolVirtualDisplay): VirtualScreenFeed? = synchronized(lock) {
        if (vd.displayId <= 0 || !ownsSkydiveDisplay(id, vd)) return@synchronized null
        slots[id]?.chatFrames
    }

    /** Surfaces the virtual screen PiP/wall immediately when Skydive begins acting on a pre-warmed slot. */
    internal fun ensureSlotVisibleForSkydive(slotId: String) {
        val (vd, needsPublish) = synchronized(lock) {
            val slot = slots[slotId] ?: return
            slot.vd to !_snapshot.value.visible
        }
        _skydiveRevealEvent.value = skydiveRevealSeq.incrementAndGet() to slotId
        if (needsPublish) {
            publishSnapshot(forceVisible = true)
        }
        scheduleCaptureThrottlingAndWake(vd)
    }

    /** Updates live slot status/app/log in the Virtual Screen Wall & PiP during Skydive execution. */
    internal fun claimSkydiveLaunch(id: String, display: SolVirtualDisplay, pkg: String): Boolean = synchronized(lock) {
        val slot = slots[id] ?: return false
        if (pkg.isBlank() || !ownsSkydiveDisplay(id, display) || slot.job?.isCompleted == false) return false
        if (slots.values.any { peer ->
                peer !== slot && peer.appPkg == pkg && peer.vd?.aliveCached == true &&
                    (peer.humanTakeover || peer.busyForLease() || peer.screenOwner() != null)
            }) return false
        slot.appPkg = pkg
        true
    }

    internal fun updateSkydiveSlotProgress(
        slotId: String,
        step: String,
        appPkg: String? = null,
        status: String? = null,
        logLine: String? = null,
    ) {
        val wakeVd = synchronized(lock) {
            val slot = slots[slotId] ?: return@synchronized null to false
            if (slot.humanTakeover) return@synchronized null to false
            if (!appPkg.isNullOrBlank()) {
                slot.appPkg = appPkg
                recordHostedPackage(appPkg)
            }
            if (!status.isNullOrBlank()) slot.status = status
            if (step.isNotBlank()) slot.lastStep = step
            if (!logLine.isNullOrBlank()) slot.appendLog(logLine)
            slot.nextFrameVersion()
            slot.updatedAtMs = System.currentTimeMillis()
            val shouldWake = status == "running" || !appPkg.isNullOrBlank()
            (if (shouldWake) slot.vd else null) to true
        }
        if (wakeVd.second) {
            publishSnapshot()
            if (wakeVd.first != null) scheduleCaptureThrottlingAndWake(wakeVd.first)
        }
    }

    /** A reconnect must never silently switch to another user's active display. */
    internal fun existingSkydiveSlot(slotId: String): Pair<String, SolVirtualDisplay>? = synchronized(lock) {
        val display = slots[slotId]?.vd ?: return@synchronized null
        if (ownsSkydiveDisplay(slotId, display)) slotId to display else null
    }

    internal fun ownsSkydiveDisplay(slotId: String, display: SolVirtualDisplay): Boolean = synchronized(lock) {
        val slot = slots[slotId] ?: return@synchronized false
        slot.vd === display && !slot.humanTakeover && display.aliveCached && !display.isSecureProtected
    }

    internal fun isSlotHumanTakeover(slotId: String): Boolean = synchronized(lock) {
        slots[slotId]?.humanTakeover == true
    }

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

    /** A preview click must still target its original screen before dispatch. The launch itself
     * advances previewEpoch as frames arrive. Ownership and task checks remain in force. */
    internal class AppLaunchTarget(private val before: SlotView, private val fromPreview: Boolean) {
        fun accepts(now: SlotView, dispatched: Boolean): Boolean {
            if (before.backendMode != "shell_vd" || now.backendMode != before.backendMode || now.displayId <= 0 ||
                before.isSecureProtected || now.isSecureProtected || before.taskActive != now.taskActive ||
                before.waitingForConfirmation != now.waitingForConfirmation) return false
            if (fromPreview && (before.taskActive || before.waitingForConfirmation)) return false
            val expected = if ((fromPreview && !dispatched) || before.previewEpoch == now.previewEpoch) before
                else before.copy(previewEpoch = now.previewEpoch)
            return now.matchesTarget(expected)
        }
    }

    fun launchAppOnSlot(slotId: String, appQuery: String): Pair<Boolean, String> =
        launchAppOnSlot(slotId, appQuery, null)

    fun launchAppOnSlot(slotId: String, appQuery: String, expected: SlotView?): Pair<Boolean, String> {
        val clean = appQuery.trim()
        if (clean.isEmpty()) return false to "请提供要打开的 App 名称"
        val changed = false to "虚拟屏、任务或连接已变化，或画面受保护。请核对当前屏幕。"
        val (slot, vd, target) = synchronized(lock) {
            val s = slots[slotId] ?: return false to "未找到虚拟屏 $slotId"
            val before = s.toView()
            val request = AppLaunchTarget(expected ?: before, fromPreview = expected != null)
            if (expected != null && !request.accepts(before, dispatched = false)) return changed
            Triple(s, s.vd, request)
        }
        if (VirtualWechat.ambiguous(clean)) return false to "请单独指定主微信或微信分身"
        val cloned = VirtualWechat.wantsClone(clean)
        if (cloned && !VirtualWechat.cloneLabel(clean)) return false to VirtualWechat.UNAVAILABLE
        val resolved = if (cloned) VirtualWechat.PKG to "微信分身"
            else SolOsAccessibilityService.resolveInstalledPackage(app, VirtualWechat.normalized(clean))
        val pkg = resolved?.first
        val label = resolved?.second ?: clean
        if (vd != null && vd.isAlive()) {
            // Local identity checks only. Never probe Binder while holding the pool lock.
            fun ownsLocked(dispatched: Boolean = false) = slots[slotId] === slot && slot.vd === vd &&
                vd.aliveCached && app.bgHelper.connected.value && vd.belongsTo(app.bgHelper.currentShell()) &&
                target.accepts(slot.toView(), dispatched)
            if (pkg.isNullOrBlank()) {
                synchronized(lock) {
                    if (!ownsLocked()) return changed
                    slot.lastStep = "本机未安装「$clean」"
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                }
                publishSnapshot(forceVisible = true)
                return false to "未检测到已安装的「$clean」"
            }
            val d0Fg = SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay()
                ?.takeIf { it.isNotBlank() } ?: SolOsAccessibilityService.foregroundPkg.value
            if (d0Fg.equals(pkg, ignoreCase = true)) {
                synchronized(lock) {
                    if (!ownsLocked()) return changed
                    slot.lastStep = "「$label」正在主屏前台使用，已避免抢占"
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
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
            if (!synchronized(lock) { ownsLocked() }) return changed
            val ok = runCatching { if (cloned) vd.startWechatClone() else vd.startApp(pkg) }.getOrDefault(false)
            if (pkg == VirtualWechat.PKG && !ok) return false to
                if (cloned) VirtualWechat.UNAVAILABLE else VirtualWechat.UNVERIFIED
            // Bounded poll (10 × 150ms) so cold-starting apps have time to commit their window onto this VirtualDisplay!
            var verifiedFg = ""
            if (ok) {
                for (attempt in 0 until 10) {
                    if (!synchronized(lock) { ownsLocked(dispatched = true) }) return changed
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
            if (pkg == VirtualWechat.PKG && !matchesWechat(vd, cloned)) return false to VirtualWechat.UNVERIFIED
            if (ok && verifiedFg.equals(pkg, ignoreCase = true)) {
                val isGame = SolGameRuntimeClassifier.isStaticGamePackage(app, verifiedFg)
                val displayLabel = synchronized(lock) {
                    if (!ownsLocked(dispatched = true)) return changed
                    slot.appPkg = verifiedFg
                    slot.task = "已打开 $label"
                    slot.lastStep = "已启动「$label」· 屏ID #${vd.displayId}"
                    slot.appendLog("打开 App：$label ($verifiedFg)")
                    slot.lastExecutionStatus = if (slot.job?.isActive == true) "running" else "idle"
                    slot.status = if (slot.humanTakeover) "human_takeover" else slot.lastExecutionStatus
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                    slotDisplayLabel(slot)
                }
                app.dualDriver.syncDisplayGameVetoAsync(vd.displayId, isGame)
                SolOsAccessibilityService.registerVirtualDisplayGeometry(vd.displayId, vd.width, vd.height)
                if (SolDualDisplayDriver.SAFE_PACKAGE_REGEX.matches(verifiedFg)) {
                    scope.launch { runCatching { app.bgHelper.runShellCommand("__sol_antifreeze_keepalive__:$verifiedFg") } }
                }
                if (!BuildConfig.SOL_CODEX_MOBILE) vd.setPreviewVisible(true)
                vd.requestImmediateFrame()
                publishSnapshot(forceVisible = true)
                syncCaptureThrottling()
                return true to "✓ 已在 $displayLabel 打开「$label」"
            }
            val displayLabel = synchronized(lock) {
                if (!ownsLocked(dispatched = true)) return changed
                slot.lastStep = "无法在虚拟屏启动「$label」"
                slot.nextFrameVersion()
                slot.updatedAtMs = System.currentTimeMillis()
                slotDisplayLabel(slot)
            }
            publishSnapshot(forceVisible = true)
            return false to "无法在 $displayLabel 启动「$label」（目标应用未能在虚拟屏前台就绪，可能正在主屏使用或被系统限制）"
        }
        return false to "${slotDisplayLabel(slot)} 尚未连接独立屏，无法打开「$label」。"
    }

    /** Executes a natural-language numbered screen command (`在1打开抖音` / `在11号屏搜美食` / `在虚拟屏1点返回`). */
    internal suspend fun executeDirectedSlotRequest(
        cmd: DirectedSlotCommand,
        parentBus: LiveSteerBus? = null,
        waitForResult: Boolean = true,
        onProgress: (String) -> Unit = {},
    ): DirectedSlotResult {
        kotlin.coroutines.coroutineContext.ensureActive()
        val (target, selected) = findOrCreateSlotByNumber(cmd)
            ?: run {
                val activeList = synchronized(lock) {
                    order.mapNotNull { slots[it] }.joinToString("、") { slotDisplayLabel(it) }
                }
                return DirectedSlotResult("failed", if (activeList.isNotBlank()) {
                    "未找到 ${cmd.screenNumber} 号虚拟屏（当前已开启：$activeList）。你可直接说「在1打开抖音」或新建虚拟屏。"
                } else {
                    "未找到 ${cmd.screenNumber} 号虚拟屏（编号 1–$MAX_SLOTS 可自动创建，或先开启对应编号虚拟屏）。"
                })
            }
        kotlin.coroutines.coroutineContext.ensureActive()
        val tag = slotDisplayLabel(target)
        val (ok, message) = when (cmd.actionKind) {
            "open_app" -> {
                requestedFocusSlotId = target.id
                launchAppOnSlot(target.id, cmd.commandBody, selected)
            }
            "run" -> {
                requestedFocusSlotId = target.id
                val clean = cmd.commandBody.trim()
                guidance(clean)?.let {
                    // A correction belongs to an existing worker. This turn does not own it.
                    return if (guideWorker(target.id, it, selected)) DirectedSlotResult("incomplete", "$tag 已收到补充，原任务仍待核验。")
                        else DirectedSlotResult("failed", "$tag 没有正在执行的任务。")
                }
                if (!waitForResult) return if (startSlotJob(target.id, clean, null, directed = selected, onChanged = null) != null)
                    DirectedSlotResult("running", "$tag 已接收任务，正在执行。")
                else DirectedSlotResult("failed", "$tag 未接受任务。")
                val run = DirectedSlotRun(tag)
                val usage = LiveUsage.capture().takeUnless { it === kotlin.coroutines.EmptyCoroutineContext }
                val dwell = ai.sol.next.core.agent.FeedBrowse.parse(clean)?.secondsPerItem ?: 0
                val job = startSlotJob(target.id, clean, parentBus, usage, directed = selected) { run.update(target.lastStep) }
                    ?: return DirectedSlotResult("failed", "$tag 未接受任务。")
                return run.await(
                    job = job,
                    onProgress = onProgress,
                    idleTimeoutMs = 120_000L + dwell * 1_000L,
                    waitingForUser = {
                        target.humanTakeover || app.session.pendingConfirmation.value != null ||
                            ai.sol.next.interaction.SolTaskInteractionHub.pendingPrompts.value.any { it.turnId == "slot_${target.id}" } ||
                            (parentBus != null && app.session.paused.value)
                    },
                    terminal = {
                        synchronized(lock) {
                            if (slots[target.id] !== target || target.job !== job) null
                            else if (target.worker?.bus?.hasPending() == true)
                                DirectedSlotResult("incomplete", "补充要求尚未执行。")
                            else DirectedSlotResult(target.status, target.resultSummary)
                        }
                    },
                )
            }
            "takeover" -> {
                requestedFocusSlotId = target.id
                setHumanTakeover(target.id, true, selected)
            }
            "resume" -> {
                setHumanTakeover(target.id, false, selected)
            }
            "back" -> {
                val ok = controlSlot(target.id, "back", selected)
                ok to if (ok) "✓ 已让 $tag 返回上一页" else "$tag 暂不支持硬件返回键（需连接虚拟屏助手）"
            }
            "home" -> {
                val ok = controlSlot(target.id, "home", selected)
                ok to if (ok) "✓ 已让 $tag 回到桌面" else "$tag 暂不支持桌面键（需连接虚拟屏助手）"
            }
            "to_main" -> {
                val ok = controlSlot(target.id, "to_main", selected)
                ok to if (ok) "✓ 已把 $tag 当前应用拉回主屏" else "$tag 暂未运行可拉回的应用"
            }
            "close" -> {
                if (closeSlot(target.id, selected)) true to "✓ 已关闭 $tag"
                else false to "任务已变化，未关闭虚拟屏"
            }
            else -> {
                focusSlot(target.id)
                true to "✓ 已切至并聚焦 $tag"
            }
        }
        return DirectedSlotResult(if (ok) "done" else "failed", message)
    }

    private fun slotDisplayLabel(slot: LiveSlot): String {
        val realId = slot.vd?.displayId
        return if (realId != null && realId > 0) "虚拟屏 #${slot.index}（Android Display #${realId}）" else "虚拟屏 #${slot.index}"
    }

    private fun foregroundOnPhone(pkg: String): Boolean {
        val foreground = runCatching { SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay() }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: SolOsAccessibilityService.foregroundPkg.value
        return pkg.isNotBlank() && pkg.equals(foreground, ignoreCase = true)
    }

    /** Reserve before probing to prevent two parallel launches from both seeing an empty app.
     * Never wait on another display's Binder calls under the pool lock or in serial. */
    private suspend fun claimLaunch(slot: LiveSlot, vd: SolVirtualDisplay, pkg: String, alreadyOpen: Boolean = false): String? {
        val changed = "虚拟屏或任务已变化，未启动应用。"
        val unknown = "暂时无法核实其他屏的前台应用，未启动应用。"
        val phoneBusy = "该应用正在手机前台使用，已避免跨屏启动。"
        if (!alreadyOpen && foregroundOnPhone(pkg)) return phoneBusy
        val job = slot.job ?: return changed
        fun owned() = slots[slot.id] === slot && slot.vd === vd && slot.job === job && job.isActive &&
            slot.displayBinding?.current === vd && !slot.humanTakeover && app.bgHelper.connected.value
        fun busy(other: LiveSlot) = "「$pkg」正在 ${slotDisplayLabel(other)} 使用或启动，已避免跨屏冲突。"
        val others = synchronized(lock) {
            if (!owned()) return changed
            val siblings = slots.values.filter { it !== slot }
            siblings.firstOrNull { it.job?.isActive == true && it.launchingPackage.equals(pkg, true) }
                ?.let { return busy(it) }
            slot.launchingPackage = pkg
            // No task move or start for an app already verified on this display.
            if (alreadyOpen) return null
            siblings.mapNotNull { s -> s.vd?.let { s to it } }
        }
        if (others.isEmpty()) return null
        var keep = false
        val probes = others.map { (_, screen) -> scope.async { screen.topPackage().trim() } }
        try {
            val tops = withTimeoutOrNull(850L) { probes.awaitAll() } ?: return unknown
            if (foregroundOnPhone(pkg)) return phoneBusy
            synchronized(lock) {
                if (!owned() || slot.launchingPackage != pkg) return changed
                if (slots.values.any { s -> s !== slot && s.vd != null &&
                    others.none { (owner, screen) -> owner === s && screen === s.vd } }) return unknown
                others.forEachIndexed { i, (other, screen) ->
                    if (slots[other.id] === other && other.vd === screen &&
                        SlotLaunchPolicy.occupied(pkg, other.launchingPackage.takeIf { other.job?.isActive == true }.orEmpty(),
                            tops[i], other.appPkg)) return busy(other)
                }
                keep = true
            }
            return null
        } finally {
            probes.forEach { it.cancel() }
            if (!keep) synchronized(lock) {
                if (slot.job === job && slot.launchingPackage == pkg) slot.launchingPackage = ""
            }
        }
    }

    private suspend fun findOrCreateSlotByNumber(cmd: DirectedSlotCommand): Pair<LiveSlot, SlotView>? {
        val indices = synchronized(lock) {
            val number = cmd.screenNumber
            val issued = seq.get()
            val chosen = DirectedSlotAddress.resolve(slots.values.map { it.toView() }, number, cmd.address, issued)
            if (chosen != null) return slots[chosen.id]?.let { it to chosen }
            if (cmd.address == SlotAddress.DISPLAY || cmd.actionKind !in setOf("run", "open_app", "focus")) return null
            DirectedSlotAddress.creation(issued, order.size, number)
        }
        // Do not adopt a concurrently provisioned screen, even if its number matches.
        for (index in indices) {
            kotlin.coroutines.coroutineContext.ensureActive()
            val fresh = createStandbySlot("虚拟屏 #$index 待命", expectedIndex = index) ?: return null
            if (index == cmd.screenNumber) return synchronized(lock) { slots[fresh.id]?.let { it to fresh } }
        }
        return null
    }

    private fun attachFrameCollectorLocked(slot: LiveSlot, vd: SolVirtualDisplay) {
        slot.frameJob?.cancel()
        slot.chatFrames.clear()
        slot.conversation.clear()
        slot.wallCollectors = 0
        slot.previewEpoch++
        slot.touchHold.reset()
        slot.cachedRotation = -1
        slot.cachedInputWidth = 0
        slot.cachedInputHeight = 0
        slot.cachedGeomWidth = vd.bufferWidth.coerceAtLeast(1)
        slot.cachedGeomHeight = vd.bufferHeight.coerceAtLeast(1)
        val slotId = slot.id
        slot.audioState = VirtualAudioGuard.State.IDLE
        slot.frameJob = scope.launch {
            vd.audio.observe(this, app) { state ->
                val changed = synchronized(lock) {
                    if (slots[slotId] !== slot || slot.vd !== vd || slot.audioState == state) false
                    else { slot.audioState = state; true }
                }
                if (changed) publishSnapshot()
            }
            launch {
                // Observe the existing producer. Never request a capture or publish UI state on a tick.
                vd.frameSequence.collect {
                    val now = android.os.SystemClock.uptimeMillis()
                    val feed = slot.chatFrames
                    if (!feed.active(now) || slot.vd !== vd) return@collect
                    if (slot.humanTakeover || vd.isSecureProtected || !vd.aliveCached) {
                        feed.clear()
                    } else if (vd.displayState.value == SolVirtualDisplay.DisplayContentState.ACTIVE) {
                        val frame = vd.chatFrame()
                        if (slot.vd === vd) feed.sample(now, frame.epoch, frame.grid)
                    }
                }
            }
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
                        slot.previewChangedLocked(vd)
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
                        // Secure content ends a call even if the surface becomes visible again
                        // before the microphone service polls its reservation.
                        if (st == SolVirtualDisplay.DisplayContentState.SECURE_CONTENT) slot.dockVoice?.revoke()
                        // Publish both edges, including ACTIVE with no geometry or task change.
                        // Keep transient display text separate from the worker's latest instruction.
                        if (st == SolVirtualDisplay.DisplayContentState.TASK_MOVED_OR_EMPTY &&
                            vd.displayState.value == st) {
                            slot.appPkg = ""
                        }
                        slot.previewChangedLocked(vd)
                        slot.nextFrameVersion()
                        slot.updatedAtMs = System.currentTimeMillis()
                        true
                    }
                    if (changed) publishSnapshot()
                }
            }
        }
    }

    // Publish demand in snapshot order. Only the IO collector touches the service.
    private val activeScreenCount = MutableStateFlow(0)
    private val reconnectLock = Mutex()

    private fun LiveSlot.requiresReconnect(): Boolean = vd == null &&
        (!BuildConfig.SOL_CODEX_MOBILE || MobileDisplayLoad.restoreOnConnect(
            previewEpoch > 0, needsAgentFrames(), humanTakeover, requestedFocusSlotId == id,
        ))

    /** Provision only the disconnected slot selected by the current card. No app launch or replay. */
    internal suspend fun restoreSelected(expected: SlotView): Boolean {
        if (expected.displayId > 0 || expected.previewEpoch <= 0) return false
        val slot = synchronized(lock) { slots[expected.id] } ?: return false
        return restoreSlot(slot, expected)
    }

    private suspend fun restoreSlot(slot: LiveSlot, expected: SlotView?): Boolean = reconnectLock.withLock {
        val helper = app.bgHelper.currentShell() ?: return@withLock false
        val owner = kotlin.coroutines.coroutineContext[Job]
        fun wanted() = slots[slot.id] === slot && slot.vd == null && owner?.isActive != false &&
            app.bgHelper.connected.value && app.bgHelper.currentShell() === helper &&
            (if (expected == null) slot.requiresReconnect() else slot.toView().matchesTarget(expected))
        if (!synchronized(lock) { wanted() }) return@withLock false
        val fresh = tryCreateShellVirtualDisplay() ?: return@withLock false
        val attached = synchronized(lock) {
            if (!wanted()) false else {
                slot.vd = fresh
                slot.title = "虚拟屏 #${slot.index}"
                slot.appPkg = ""
                slot.lastStep = "独立虚拟屏 #${fresh.displayId} 已重新连接，请核对原任务"
                attachFrameCollectorLocked(slot, fresh)
                slot.nextFrameVersion()
                slot.updatedAtMs = System.currentTimeMillis()
                true
            }
        }
        if (!attached) runCatching { fresh.destroy() }
        else {
            publishSnapshot()
            syncCaptureThrottling()
            fresh.requestImmediateFrame()
        }
        attached
    }

    init {
        activePoolInstance = this
        // Revoke outstanding frame tickets on sign-out, even without another screen request.
        scope.launch {
            app.auth.account.collect {
                synchronized(lock) { slots.values.forEach { slot -> slot.screenOwner() } }
            }
        }
        scope.launch {
            maintainVirtualPoolLease(
                activeScreenCount,
                start = { count ->
                    runCatching {
                        SolBgTaskService.start(app, POOL_KEEPALIVE_TOKEN, "Sol 多虚拟屏矩阵运行中", "$count 块虚拟屏并行保活中")
                    }
                },
                renew = { runCatching { SolBgTaskService.renewLocks(app, POOL_KEEPALIVE_TOKEN) } },
                stop = { runCatching { SolBgTaskService.stop(app, POOL_KEEPALIVE_TOKEN) } },
            )
        }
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
                                if (s.job?.isActive == true) s.displayBinding?.interrupt(SlotDisplayBinding.DISCONNECTED)
                                s.conversation.clear()
                                s.chatFrames.clear()
                                s.vd = null
                                s.wallCollectors = 0
                                if (pipPreview?.id == s.id) pipPreview = null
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
                    // The chat may have four historical slots and no current frame demand.
                    val wanted = synchronized(lock) {
                        order.mapNotNull { slots[it] }.filter { it.requiresReconnect() }
                    }
                    for (slot in wanted) restoreSlot(slot, null)
                    if (BuildConfig.SOL_CODEX_MOBILE) {
                        // Pre-warm launchable app index & 1 silent standby Skydive VirtualDisplay so
                        //    the first Codex CLI phone command acts in <200ms with zero cold-provision delay!
                        scope.launch(Dispatchers.IO) {
                            runCatching { app.skydiveCore.prewarmAppIndex() }
                            val empty = synchronized(lock) { order.isEmpty() }
                            if (empty && app.bgHelper.connected.value) {
                                runCatching {
                                    createStandbySlot(
                                        initialTask = "Skydive 虚拟屏已预热待命",
                                        requireDisplay = true,
                                        onlyIfEmpty = true,
                                        forceVisible = false,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        if (BuildConfig.SOL_CODEX_MOBILE) {
            // When Accessibility connects on an already-paired device, silently reconnect Wireless ADB
            // so the full shell permission auto-setup + virtual screen pre-warm fire automatically!
            scope.launch {
                SolOsAccessibilityService.connected.collect { a11yReady ->
                    if (a11yReady && !app.bgHelper.connected.value) {
                        runCatching {
                            app.wirelessAdb.refreshEnvironmentStatus()
                            if (app.wirelessAdb.state.value.paired && !app.bgHelper.connected.value) {
                                app.wirelessAdb.connectAndLaunchHelper(silent = true)
                            }
                        }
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
                !s.humanTakeover && s.job?.isCompleted != false && s.screenOwner() == null && s.status in RECLAIMABLE_STATUSES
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
                if (BuildConfig.SOL_CODEX_MOBILE) scheduleCaptureThrottlingAndWake(slot.vd)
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
                    !s.humanTakeover && s.job?.isCompleted != false && s.screenOwner() == null && s.status in RECLAIMABLE_STATUSES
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
        val wantMute = views.none { it.muted } || views.any { !it.muted && it.audioNotice.isBlank() }
        var changed = 0
        for (v in views) {
            if (v.muted != wantMute && toggleSlotAudioMute(v.id, v).first) changed++
        }
        if (changed == 0) return false to "无法单独控制当前应用的声音，请检查虚拟屏助手或主屏播放状态"
        return true to if (wantMute) "已静音 $changed 块虚拟屏的应用" else "已解除 $changed 块虚拟屏的应用静音"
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
                val request = VirtualDisplayProvision<SolVirtualDisplay> { runCatching { it.destroy() } }
                try {
                    vdProvisionExecutor.execute { request.produce { tryCreateShellVirtualDisplay() } }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    request.produce { null }
                }
                request
            }
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(6500)
            return Array(count) { i ->
                futures[i].take(deadlineNs - System.nanoTime())
            }
        }
        return Array(count) { tryCreateShellVirtualDisplay() }
    }

    private fun destroyVirtualDisplaysAsync(vds: List<SolVirtualDisplay>) {
        if (vds.isEmpty()) return
        // Detach any GPU preview surfaces immediately (non-blocking on Main) before asynchronous teardown.
        vds.forEach { vd -> runCatching { vd.detachDirectSurface(null) } }
        if (isOnMainLooper()) {
            // shutdown cancels the worker scope immediately after closeAll. Teardown must survive.
            CoroutineScope(Dispatchers.IO + scopeExceptionHandler).launch {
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
            slots[slotId]?.worker?.takeIf { it.group.thread==scopeId && ownsSession(it.request) }?.controlId
        }
    }

    fun controlSteer(slotId:String,key:String,text:String, expected: SlotView? = null):Boolean = synchronized(lock) {
        val slot = slots[slotId] ?: return false
        if (slot.pendingQuestions > 0 || slot.vd?.isSecureProtected == true) return false
        if (expected != null) {
            val live = slot.toView()
            if (!live.matchesTarget(expected) || live.mobileGuidanceRejection(text) != null ||
                expected.mobileGuidanceRejection(text) != null || !app.bgHelper.connected.value) return false
        }
        key==controlKey(slotId) && text.isNotBlank() && guideWorker(slotId,text)
    }

    fun controlStop(slotId:String,key:String,expected:SlotView?=null):Boolean = synchronized(lock) {
        key==controlKey(slotId) && slots[slotId]?.job?.isActive==true && stopSlotTask(slotId,expected).first
    }

    fun controlTakeover(slotId:String,key:String,manual:Boolean,expected:SlotView?=null):Boolean = synchronized(lock) {
        if (expected != null && (!expected.taskActive || manual == expected.humanTakeover ||
                slots[slotId]?.job?.isActive != true)) return false
        key==controlKey(slotId) && setHumanTakeover(slotId,manual,expected).first
    }

    fun guideWorker(slotId: String, text: String): Boolean = guideWorker(slotId, text, null)

    private fun guideWorker(slotId: String, text: String, expected: SlotView?): Boolean {
        val worker = synchronized(lock) {
            val slot = slots[slotId] ?: return false
            if (expected != null && !slot.toView().matchesTarget(expected)) return false
            if (slot.job?.isActive != true || slot.humanTakeover || slot.worker?.request?.scheduledPackage != null) return false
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
                    slot.screenOwner() == null && slot.status in RECLAIMABLE_STATUSES &&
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
        var limit=screenLimit.coerceIn(1,MAX_SLOTS)
        var serialSlot:String?=null
        val scopeKey=teamMemory.scopeId(sourceThread)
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
        var cursor=0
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
        val executionPlan=assignments ?: if(travel==null) ai.sol.next.core.graph.AssignmentPlan(
            subtasks.mapIndexed { index,goal -> ai.sol.next.core.graph.Assignment(goal,targets[index],
                if(relay && index>0) listOf(index-1) else emptyList()) }
        ) else null
        fun allocationCapacity():Int=synchronized(lock) {
            minOf((MAX_SLOTS-order.size).coerceAtLeast(0),
                (limit-batchScreens.count { slots.containsKey(it) }).coerceAtLeast(0))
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
        fun publishProgress() {
            try {
                publishSnapshot(forceVisible=true)
                scheduleCaptureThrottlingAndWake()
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
                    recovery=indices.mapNotNull { checkpoints.getOrNull(it) },travel=travel,usage=usage)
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
            val remaining=indices.toMutableList()
            return created.mapNotNull { slot ->
                val index=remaining.firstOrNull { subtasks[it].trim()==slot.task } ?: return@mapNotNull null
                remaining.remove(index)
                batchScreens+=slot.id
                Running(index,slot,slot.worker,slot.job).also {
                    owned+=it
                    it.job?.let { job -> if(!job.isActive && !job.isCompleted) job.start() }
                }
            }
        }
        fun reuse(index:Int):Running? = synchronized(lock) {
            val wanted=targets.getOrNull(index).orEmpty()
            fun eligible(slot:LiveSlot)=(serialSlot==null || serialSlot==slot.id) && slot.vd?.aliveCached==true && !slot.humanTakeover &&
                slot.job?.isCompleted!=false && slot.screenOwner() == null && slot.status in RECLAIMABLE_STATUSES && active.none { it.slot===slot }
            val same=if(wanted.isBlank()) null else slots.values.firstOrNull {
                eligible(it) && it.appPkg==wanted && it.worker?.group?.thread==scopeKey &&
                    (it.id in batchScreens || batchScreens.count { id -> slots.containsKey(id) } < limit)
            }
            val done=owned.firstOrNull { record ->
                val slot=record.slot
                slots[slot.id]===slot && slot.worker===record.worker &&
                    (slot.job===record.job || slot.job==null && record.job?.isCancelled==true && slot.status=="idle") && eligible(slot)
            }
            val availableOld=if(batchScreens.count { slots.containsKey(it) }<limit) slots.values.firstOrNull {
                eligible(it) && it.worker?.group?.thread==scopeKey
            } else null
            val slot=same ?: done?.slot ?: availableOld ?: slots.values.firstOrNull {
                eligible(it) && it.worker==null && it.status in setOf("idle","standby") && it.appPkg.isBlank() &&
                    (it.id in batchScreens || batchScreens.count { id -> slots.containsKey(id) } < limit)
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
                travel?.close(task,if(error!=null) "任务已中断" else slot.resultSummary.ifBlank { "应用未完成" })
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
                val waiting=subtasks.indices.toMutableSet()
                fun bind(index:Int) {
                    val upstream=jobs[index].dependsOn.joinToString("\n") { parent ->
                        "已核验任务 ${parent+1}（${subtasks[parent].take(120)}）："+
                            results[parent]?.resultSummary.orEmpty().take(1200)
                    }
                    if(assignments!=null && jobs[index].pkg.isNotBlank())
                        group.bindings[subtasks[index].trim()]=AppBinding(jobs[index].pkg,upstream)
                }
                fun ready():List<Int> {
                    val packages=active.map { jobs[it.ordinal].pkg }.filter { it.isNotBlank() }.toMutableSet()
                    val texts=active.map { subtasks[it.ordinal].trim() }.toMutableSet()
                    return waiting.filter { index ->
                        val job=jobs[index]
                        job.dependsOn.all { results[it]?.status=="done" } &&
                            (job.pkg.isBlank() || job.pkg !in packages) && subtasks[index].trim() !in texts &&
                            (job.pkg.isBlank() || packages.add(job.pkg)) && texts.add(subtasks[index].trim())
                    }
                }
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
                    var changed=completed.isNotEmpty()
                    // Failed prerequisites affect only their descendants, including transitive ones.
                    do {
                        val blocked=waiting.filter { i ->
                            jobs[i].dependsOn.any { results[it]!=null && results[it]?.status!="done" }
                        }
                        blocked.forEach { i ->
                            results[i]=pending(i,"前置任务未核验完成，此依赖链暂停")
                            waiting.remove(i)
                        }
                        changed=changed || blocked.isNotEmpty()
                    } while(blocked.isNotEmpty())
                    if(control?.single==true && limit>1) limit=1
                    for(index in ready()) {
                        if(active.size>=limit) break
                        bind(index)
                        val reused=try { reuse(index) } catch(error:Exception) {
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            results[index]=pending(index,"该任务启动失败，其他任务继续","error")
                            waiting.remove(index)
                            android.util.Log.w("SolMultiScreen","Worker reuse failed",error)
                            changed=true
                            null
                        } ?: continue
                        waiting.remove(index)
                        active+=reused
                        if(limit==1) serialSlot=reused.slot.id
                        reused.job?.start()
                        changed=true
                    }
                    val toCreate=ready().take(minOf(allocationCapacity(),(limit-active.size).coerceAtLeast(0)))
                    if(toCreate.isNotEmpty()) {
                        toCreate.forEach(::bind)
                        val created=launchNew(toCreate)
                        created.forEach { record -> waiting.remove(record.ordinal);active+=record }
                        val missing=toCreate.filter { i -> created.none { it.ordinal==i } }
                        missing.forEach { i ->
                            results[i]=pending(i,"该任务没有取得可用执行屏，其他任务继续")
                            waiting.remove(i)
                        }
                        changed=true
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
            if (travel!=null) {
                // Travel lanes share prerequisites. Close every unavailable lane before joining any worker.
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if(parentBus!=null) app.session.awaitIfPaused()
                if(group.thread!=teamMemory.scopeId(sourceThread)) return subtasks.indices.map { pending(it,"账号已切换") }
                val initial=subtasks.indices.take(limit)
                val needNew=mutableListOf<Int>()
                for(index in initial) {
                    val reused=reuse(index)
                    if(reused==null) needNew+=index
                    else { active+=reused;reused.job?.start() }
                }
                active+=launchNew(needNew.take(allocationCapacity()))
                cursor=subtasks.size
                for(i in subtasks.indices) if(active.none { it.ordinal==i }) {
                    travel.close(subtasks[i],"没有可用虚拟屏")
                    results[i]=pending(i,"没有可用虚拟屏")
                }
                publishProgress()
            }
            while(cursor<subtasks.size || active.isNotEmpty()) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if(parentBus!=null) app.session.awaitIfPaused()
                if(group.thread!=teamMemory.scopeId(sourceThread)) {
                    active.forEach { it.job?.cancel() }
                    for(i in results.indices) if(results[i]==null) results[i]=pending(i,"账号已切换","cancelled")
                    break
                }
                val completed=active.filter { it.job==null || it.job.isCompleted }
                completed.forEach { record ->
                    val view=collect(record)
                    results[record.ordinal]=view
                    active.remove(record)
                }
                if(relay && cursor>0 && active.isEmpty() && results[cursor-1]?.status!="done") {
                    for(i in cursor until subtasks.size) results[i]=pending(i,"前置步骤未核验，后续步骤待执行")
                    break
                }
                var changed=completed.isNotEmpty()
                if(travel==null) {
                    val target=if(relay) 1 else limit
                    while(cursor<subtasks.size && active.size<target) {
                        val reused=reuse(cursor) ?: break
                        active+=reused
                        cursor++
                        reused.job?.start()
                        changed=true
                    }
                    val available=allocationCapacity()
                    val count=minOf(available,target-active.size,subtasks.size-cursor)
                    if(count>0) {
                        val batch=startSlots(subtasks.subList(cursor,cursor+count),null,parentBus,
                            shared=group,recovery=checkpoints,travel=travel,usage=usage)
                        batch.forEachIndexed { i,slot ->
                            Running(cursor+i,slot,slot.worker,slot.job).let { active+=it;owned+=it }
                        }
                        cursor+=batch.size
                        changed=changed || batch.isNotEmpty()
                    }
                }
                if(changed) {
                    publishSnapshot(forceVisible=true)
                    scheduleCaptureThrottlingAndWake()
                    publishProgress()
                }
                if(active.isEmpty() && cursor<subtasks.size) {
                    for(i in cursor until subtasks.size) results[i]=pending(i,"当前屏幕正由其他任务或用户使用")
                    break
                }
                if(active.isNotEmpty()) {
                    // Any completed worker frees its resource, including while peers wait for user input.
                    kotlinx.coroutines.withTimeoutOrNull(250L) {
                        kotlinx.coroutines.selects.select<Unit> {
                            active.forEach { record -> record.job?.onJoin { } }
                        }
                    }
                }
            }
            return results.mapIndexed { i,result -> result ?: pending(i,"任务尚未执行") }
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
        }
    }

    private fun startSlots(subtasks: List<String>, onChanged: (() -> Unit)?,
        parentBus: ai.sol.next.core.graph.LiveSteerBus? = null, resume: ai.sol.next.core.graph.TeamEntry? = null,
        shared: TeamGroup? = null,
        recovery: List<ai.sol.next.core.graph.TeamEntry> = emptyList(),
        travel: TravelRun? = null,
        usage: kotlin.coroutines.CoroutineContext? = null,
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
                (shared==null || slot.worker?.group===shared) && !slot.humanTakeover && slot.job?.isCompleted != false && slot.screenOwner() == null && slot.status in RECLAIMABLE_STATUSES
            }
            val needed = (order.size + clean.size - MAX_SLOTS).coerceAtLeast(0)
            needed <= reclaimable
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
                (shared==null || slot.worker?.group===shared) && !slot.humanTakeover && slot.job?.isCompleted != false && slot.screenOwner() == null && slot.status in RECLAIMABLE_STATUSES
            }
            val needed = (order.size + clean.size - MAX_SLOTS).coerceAtLeast(0)
            if (needed > reclaimable.size) {
                preCreatedVds.filterNotNull().forEach { vdsToDestroy += it }
            } else {
                reclaimable.take(needed).forEach { id ->
                    detachSlotLocked(id)?.let { vdsToDestroy += it }
                }
                for ((i, taskText) in clean.withIndex()) {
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
                        travel?.close(taskText, if(failure!=null) "任务已中断" else slot.resultSummary.ifBlank { "应用未完成" })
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
        jobsToStart.forEach { it.start() }
        onChanged?.invoke()
        return created
    }

    /** Alias for [setHumanTakeover]. */
    fun setSlotHumanTakeover(slotId: String, takeover: Boolean): Pair<Boolean, String> =
        setHumanTakeover(slotId, takeover)

    internal object HandbackFrame {
        fun eligible(before: SlotView, stillRunning: Boolean): Boolean =
            stillRunning && before.humanTakeover && before.status == "human_takeover" && before.taskActive &&
                before.displayId > 0 && before.backendMode == "shell_vd" &&
                !before.isSecureProtected && !before.waitingForConfirmation
    }

    /** Human Takeover toggle on a specific Virtual Screen slot (other slots keep running!). */
    fun setHumanTakeover(slotId: String, takeover: Boolean, expected: SlotView? = null): Pair<Boolean, String> =
        changeTakeover(slotId, takeover, expected, computer = false)

    private fun changeTakeover(slotId: String, takeover: Boolean, expected: SlotView?, computer: Boolean,
                               screenOwner: MobileScreenOwner? = null): Pair<Boolean, String> {
        val (vdToWake, title) = synchronized(lock) {
            val slot = slots[slotId] ?: return false to "未找到虚拟屏 $slotId"
            if (computer && (!slot.available(screenOwner) || slot.job?.isCompleted == false))
                return false to "虚拟屏已由其他任务占用。"
            val before = if (expected != null || (!takeover && slot.humanTakeover)) slot.toView() else null
            if (expected != null && before?.matchesTarget(expected) != true) return false to "任务已变化，请重新确认"
            // A protected surface or a pending confirmation can appear after the chat
            // selects a task. Never hand it back to automation on a stale receipt.
            if (expected != null && !takeover && before != null && before.taskActive &&
                (before.isSecureProtected || before.waitingForConfirmation || !app.bgHelper.connected.value))
                return false to "当前不能交回，请核对连接、受保护画面或待确认操作。"
            if (takeover && slot.vd == null) return false to "请先连接虚拟屏助手 · Connect virtual screen helper"
            if (takeover && !slot.humanTakeover) {
                val display = checkNotNull(slot.vd)
                val queued = display.servoInput.handoff { release ->
                    slotLiveFrames.offer(display, IntArray(0), -1, false, send = release)
                }
                if (!queued) return false to "触控队列不可用，未切换控制权"
            }
            var wake = takeover
            if (takeover) {
                slot.takeoverGeneration.incrementAndGet()
                if (!slot.humanTakeover && slot.job?.isActive == true) {
                    slot.worker?.bus?.invalidateObservation()
                }
                if (!slot.humanTakeover && slot.status != "human_takeover") {
                    slot.lastExecutionStatus = slot.status
                }
            }
            // Manual and Computer Use both pause the normal worker, but cannot share an input lease.
            if (slot.humanTakeover != takeover || (takeover && !computer && slot.computerEpoch == slot.controlEpoch)) {
                slot.controlEpoch++
                slot.touchHold.reset()
            }
            slot.computerEpoch = if (computer) slot.controlEpoch else -1L
            slot.humanTakeover = takeover
            if (computer && takeover) slot.bindOwner(screenOwner)
            if (takeover) {
                slot.status = "human_takeover"
                slot.lastStep = "人工接管中 · 可直接点滑、输入或返回"
            } else {
                // Separate lastExecutionStatus from humanTakeover: if the task reached a terminal state
                // (done/incomplete/error/idle/cancelled) while paused in takeover, restore that actual status
                // instead of resurrecting a zombie "running"!
                val stillActivelyRunning = slot.job?.isActive == true && slot.lastExecutionStatus == "running"
                // A visible PiP may keep the same capture rate across handback. Request
                // one fresh read for the returning worker even if demand did not change.
                wake = before != null && HandbackFrame.eligible(before, stillActivelyRunning) &&
                    ownsSession(slot.worker?.request) && slot.displayBinding?.current === slot.vd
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
            (if (wake) slot.vd else null) to slot.title
        }
        publishSnapshot(forceVisible = true)
        scheduleCaptureThrottlingAndWake(vdToWake)
        return true to if (takeover) "已接管 $title，可直接点滑操作" else "已将 $title 交回 Sol"
    }

    private fun manualGesture(slotId: String, step: String, send: (ManualInput) -> Boolean): Boolean {
        val input = manualInput(slotId, takeover = true) ?: return false
        return dispatchSlotIo(input) {
            if (!input.vd.alignFirstGesture() || !input.current()) return@dispatchSlotIo false
            val ok = send(input)
            if (ok) input.record(step)
            ok
        }
    }

    private fun ManualInput.record(step: String) {
        val updated = synchronized(lock) {
            if (!currentLocked()) return@synchronized false
            slot.lastStep = step
            slot.nextFrameVersion()
            slot.updatedAtMs = System.currentTimeMillis()
            true
        }
        if (updated) {
            publishSnapshot(forceVisible = true)
            vd.requestImmediateFrame()
        }
    }

    /** Human gestures are queued per display and rechecked after first-frame alignment. */
    fun tapSlot(slotId: String, xFrac: Float, yFrac: Float): Boolean =
        xFrac in 0f..1f && yFrac in 0f..1f &&
            manualGesture(slotId, "人工点击 (${(xFrac * 100).toInt()}%, ${(yFrac * 100).toInt()}%)") {
                it.vd.injectTapFraction(xFrac, yFrac)
            }

    fun swipeSlot(slotId: String, x1: Float, y1: Float, x2: Float, y2: Float): Boolean =
        x1 in 0f..1f && y1 in 0f..1f && x2 in 0f..1f && y2 in 0f..1f &&
            manualGesture(slotId, "人工滑动") {
                it.vd.injectSwipeFraction(x1, y1, x2, y2, 280L, canStart = it::current, stillOwned = it::current)
            }

    fun longPressSlot(slotId: String, xFrac: Float, yFrac: Float, durationMs: Long = 680L): Boolean =
        xFrac in 0f..1f && yFrac in 0f..1f && durationMs in 1L..12_000L &&
            manualGesture(slotId, "人工长按 (${(xFrac * 100).toInt()}%, ${(yFrac * 100).toInt()}%)") {
                it.vd.injectLongPressFraction(xFrac, yFrac, durationMs)
            }

    /** Stops the currently running AI task on a specific Virtual Screen slot while keeping the screen open. */
    fun stopSlotTask(slotId: String, expected: SlotView? = null): Pair<Boolean, String> {
        val (jobToCancel, title) = synchronized(lock) {
            val slot = slots[slotId] ?: return false to "未找到虚拟屏"
            if (expected != null && !slot.toView().canStopTask(expected)) return false to "任务已结束或已变化"
            val hadActive = slot.job?.isActive == true
            val oldJob = slot.job
            slot.job = null
            slot.humanTakeover = false
            slot.lastExecutionStatus = if (expected != null) "cancelled" else "idle"
            slot.status = slot.lastExecutionStatus
            slot.lastStep = if (hadActive || expected != null) "已停止当前任务 · 虚拟屏待命" else "虚拟屏待命"
            if (expected != null) slot.resultSummary = "任务已停止。请先核对已执行的步骤，避免重复操作。"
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

    /** Web composer controls wait for the actual display response without blocking the UI. */
    internal suspend fun sendManualInput(expected: SlotView, action: String, text: String = ""): Boolean {
        if (!expected.humanTakeover || expected.displayId <= 0 || action !in setOf("text", "back", "home")) return false
        if (action == "text" && text.isBlank()) return false
        val input = manualInput(expected.id, takeover = false, expected = expected) ?: return false
        val slot = input.slot
        val vd = input.vd
        val ok = awaitSlotInput(
            enqueue = { run, dropped -> slot.inputChannel.trySend(SlotIoItem(run, dropped)).isSuccess },
            deliver = {
                if (!input.current()) false
                else when (action) {
                    "text" -> vd.injectText(text)
                    "back" -> vd.injectBack()
                    else -> vd.injectHome()
                }
            },
        )
        if (!ok) return false
        val updated = synchronized(lock) {
            if (!input.currentLocked()) return@synchronized false
            // Never store typed text (it may be private) in the public task log.
            slot.lastStep = when (action) {
                "text" -> "已输入文字"
                "back" -> "已返回上一页"
                else -> "已回到虚拟屏桌面"
            }
            slot.nextFrameVersion()
            slot.updatedAtMs = System.currentTimeMillis()
            true
        }
        if (updated) {
            publishSnapshot(forceVisible = true)
            scope.launch { vd.requestImmediateFrame() }
        }
        return true
    }

    private val observingScreens = ConcurrentHashMap.newKeySet<String>()

    /** A one-shot CLI observation never acquires control, wakes a screen or changes capture demand. */
    internal suspend fun observeComputerUseFrame(
        expected: SlotView, clipValid: (() -> Boolean)? = null, stage: (String) -> Unit = {},
    ): ByteArray? {
        if (!ComputerUseObservation.eligible(expected) || !observingScreens.add(expected.id)) return null
        return try {
            withTimeoutOrNull(4_000L) {
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    runCatchingNonFatal { readComputerUseFrame(expected, clipValid, stage) }.getOrNull()
                }
            }
        } finally {
            observingScreens.remove(expected.id)
        }
    }

    private suspend fun readComputerUseFrame(
        expected: SlotView, clipValid: (() -> Boolean)?, stage: (String) -> Unit,
    ): ByteArray? {
        val forClip = clipValid != null
        val observer = currentCoroutineContext()[Job] ?: return null
        stage("screen no longer active")
        val owner = app.auth.account.value?.takeIf { it.uid.isNotBlank() } ?: return null
        val helper = app.bgHelper.currentShell() ?: return null
        val accessibility = SolOsAccessibilityService.instance ?: return null
        val (slot, vd) = synchronized(lock) {
            val slot = slots[expected.id] ?: return null
            slot to (slot.previewDisplay(expected) ?: return null)
        }
        fun current(): Boolean {
            if (!observer.isActive || clipValid?.invoke() == false || app.auth.account.value !== owner || !app.bgHelper.connected.value ||
                app.bgHelper.currentShell() !== helper || SolOsAccessibilityService.instance !== accessibility ||
                app.session.paused.value || app.session.pendingConfirmation.value != null ||
                ai.sol.next.interaction.SolTaskInteractionHub.pendingPrompts.value.any { it.turnId == "slot_${expected.id}" })
                return false
            return synchronized(lock) {
                slots[expected.id] === slot && slot.previewDisplay(expected) === vd &&
                    slot.job?.isCompleted != false && slot.pendingQuestions == 0 && slot.launchingPackage.isBlank() &&
                    ownsSession(slot.worker?.request) && ComputerUseObservation.sameTarget(expected, slot.toView())
            }
        }
        // No Binder, accessibility, model or image work under the pool lock. Compact health
        // replies synthesize a group number, so require the helper's detailed ownership proof.
        fun safeDisplay(): Boolean {
            stage("foreground application changed")
            if (!current() || vd.topPackage().trim() != expected.appPkg) return false
            stage("display health unavailable")
            val raw = helper.runShellCommand(SolBgShellService.INTERNAL_DISPLAY_HEALTH_DETAIL_CMD_PREFIX + vd.displayId)
                ?.takeIf { it.startsWith("OK:alive=1;") && ";group=" in it } ?: return false
            val health = vd.parseShellDisplayHealth(raw) ?: return false
            stage("display isolation unverified")
            if (!ComputerUseObservation.independent(health, expected.appPkg)) return false
            stage("screen protection unverified")
            if (helper.runShellCommand(SolBgShellService.INTERNAL_DISPLAY_SECURE_CMD_PREFIX + vd.displayId) != "OK:0" ||
                !current()) return false
            stage("screen controls unavailable")
            val page = accessibility.captureGroundedUiSnapshot(
                vd.displayId, "background_virtual_display", vd.width, vd.height,
                pinnedPackage = expected.appPkg.takeIf { forClip }, publishHandles = !forClip,
            ) ?: return false
            stage("screen privacy check failed")
            return SolOsAccessibilityService.recentPasswordRectsNorm(vd.displayId).isEmpty() &&
                ComputerUseObservation.safePage(expected, page) && current()
        }

        if (!safeDisplay()) return null
        val baseEpoch = vd.frameEpoch
        val baseMs = vd.lastNonBlackFrameMs
        val requested = android.os.SystemClock.uptimeMillis()
        fun fresh() = ComputerUseObservation.fresh(baseEpoch, baseMs, requested, vd.frameEpoch, vd.lastNonBlackFrameMs)
        stage("no fresh frame")
        val wait = VirtualFrameWait(if (forClip) 1_100L else 700L, android.os.SystemClock::uptimeMillis)
        fun done() = !vd.aliveCached || vd.isSecureProtected || !observer.isActive || fresh()
        vd.requestImmediateFrame()
        // On a still screen the producer may never enqueue a second buffer. Request
        // a real re-composition only for a consented export, on the same deadline.
        if (forClip && !wait.await(vd.frameSequence, wait.untilElapsed(50L), ::done) && current()) {
            vd.requestStaticSharedFrame(baseEpoch, wait, ::current)
        }
        if (!wait.await(vd.frameSequence, ready = ::done) || !fresh() || !current()) return null
        // One local analysis produces the JPEG and privacy signals from the same pixels.
        // Never encode a second, unexamined frame after checking the OCR and QR results.
        val capturedMs = vd.lastNonBlackFrameMs
        stage("frame analysis unavailable")
        val shot = vd.captureScreenSnapshot(overlayCoordGrid = false, skipOcrAndQr = false, overlaySomBoxes = false)
            ?: return null
        stage("image privacy or size check failed")
        if (shot.imageMime != "image/jpeg" || shot.imageBase64.length !in 1..699_052 ||
            shot.qrCodes.isNotEmpty() || !ComputerUseObservation.safeText(shot.ocrText) ||
            !fresh() || !safeDisplay()) return null
        stage("frame expired")
        val bytes = android.util.Base64.decode(shot.imageBase64, android.util.Base64.NO_WRAP)
        kotlin.coroutines.coroutineContext.ensureActive()
        return bytes.takeIf {
            it.size in 4..512 * 1024 && it[0] == 0xff.toByte() && it[1] == 0xd8.toByte() &&
                android.os.SystemClock.uptimeMillis() - capturedMs in 0L..SolVirtualDisplay.MAX_AI_FRAME_AGE_MS &&
                fresh() && current()
        }
    }

    /** Acquire an idle real display for a short Codex Computer Use session. The normal
     * virtual-screen worker path remains untouched. */
    internal fun acquireComputerUse(expected: SlotView, screenOwner: MobileScreenOwner? = null): SlotView? {
        if (expected.backendMode != "shell_vd" || expected.displayId <= 0 ||
            expected.isSecureProtected || !expected.contentReady || !expected.idleForNewTask()) return null
        val (ok, _) = changeTakeover(expected.id, true, expected, computer = true, screenOwner = screenOwner)
        if (!ok) return null
        val leased = snapshotStates().singleOrNull { it.id == expected.id } ?: return null
        // Never release a later handoff if the human took back control during acquisition.
        if (leased.displayId != expected.displayId || leased.previewEpoch != expected.previewEpoch ||
            leased.controlEpoch != expected.controlEpoch + 1 || !leased.humanTakeover || leased.taskActive) return null
        if (leased.appPkg == expected.appPkg && !leased.isSecureProtected && leased.contentReady) return leased
        setHumanTakeover(expected.id, false, leased)
        return null
    }

    /** Called only under the slot lock. A completed or absent worker is required
     * for Skydive's read-only mirror, even if status already looks idle. */
    private fun LiveSlot.sharedReadGranted(expected: SlotView, mirror: Boolean): Boolean =
        pendingQuestions == 0 && launchingPackage.isBlank() && ownsSession(worker?.request) &&
            toView().matchesSharedRead(expected, mirror, workerIdle = job?.isCompleted != false)

    internal fun openSharedFeed(expected: SlotView, mirror: Boolean = false): SharedFrameStream? {
        if (!sharedScreenSafe(expected, mirror)) return null
        return synchronized(lock) {
            val slot = slots[expected.id] ?: return null
            val vd = slot.vd ?: return null
            if (!slot.sharedReadGranted(expected, mirror) || !vd.aliveCached || vd.isSecureProtected ||
                vd.displayId != expected.displayId || vd.displayId <= 0) return null
            SharedFrameStream(vd, expected.appPkg)
        }
    }

    /** Release only the exact display generation and handoff acquired by Codex. */
    internal fun releaseComputerUse(expected: SlotView): Boolean {
        if (!expected.humanTakeover || expected.taskActive || expected.isSecureProtected) return false
        if (synchronized(lock) { slots[expected.id]?.computerEpoch != expected.controlEpoch }) return false
        return setHumanTakeover(expected.id, false, expected).first
    }

    /** Fast lease and local secure-surface check used before starting a shared-screen stream. */
    internal fun sharedScreenSafe(expected: SlotView, mirror: Boolean = false): Boolean {
        if (expected.humanTakeover == mirror) return false
        val (slot, vd) = synchronized(lock) {
            val slot = slots[expected.id] ?: return false
            if (!slot.sharedReadGranted(expected, mirror)) return false
            slot to (slot.vd?.takeIf { it.aliveCached } ?: return false)
        }
        val leaseCurrent = synchronized(lock) {
            slots[expected.id] === slot && slot.vd === vd && vd.aliveCached && !vd.isSecureProtected &&
                slot.sharedReadGranted(expected, mirror)
        }
        return leaseCurrent && sharedScreenGeometryMatches(vd, expected)
    }

    /** Capture an accessibility tree and optional JPEG from the leased real virtual display. */
    internal suspend fun readSharedScreen(
        expected: SlotView,
        includeImage: Boolean,
        current: () -> Boolean,
    ): SharedScreen? = readSharedFrame(expected, includeImage, current, retryTransition = true)

    /**
     * Read only on a coalesced change signal, never on each display tick. The caller
     * owns the session mutex and checks the same lease again before delivering.
     * The frame for QR detection stays local even on the text-only path.
     */
    internal suspend fun readSharedText(expected: SlotView, current: () -> Boolean): String? =
        readSharedUpdate(expected, false, current)?.nodes

    internal suspend fun readSharedUpdate(
        expected: SlotView,
        includeImage: Boolean,
        current: () -> Boolean,
    ): SharedUpdate? = readSharedUpdate(expected, includeImage, current, mirror = false)

    internal suspend fun readSharedUpdate(
        expected: SlotView,
        includeImage: Boolean,
        current: () -> Boolean,
        mirror: Boolean,
    ): SharedUpdate? {
        val screen = readSharedFrame(expected, includeImage, current, retryTransition = true, passive = true, mirror = mirror)
            ?: return null
        if (!current() || !sharedScreenSafe(expected, mirror) || !current()) return null
        return screen.passiveUpdate(includeImage)
    }

    private suspend fun readSharedFrame(
        expected: SlotView,
        includeImage: Boolean,
        current: () -> Boolean,
        retryTransition: Boolean,
        passive: Boolean = false,
        mirror: Boolean = false,
    ): SharedScreen? {
        if (mirror && !passive) return null
        if (!current() || !sharedScreenSafe(expected, mirror)) return null
        val owner = app.auth.account.value?.takeIf { it.uid.isNotBlank() } ?: return null
        val helper = app.bgHelper.currentShell() ?: return null
        val accessibility = SolOsAccessibilityService.instance ?: return null
        val (slot, vd) = synchronized(lock) {
            val slot = slots[expected.id] ?: return null
            if (!slot.sharedReadGranted(expected, mirror)) return null
            slot to (slot.vd?.takeIf { it.aliveCached && !it.isSecureProtected } ?: return null)
        }
        fun live(): Boolean {
            if (!current() || app.auth.account.value !== owner || !app.bgHelper.connected.value ||
                app.bgHelper.currentShell() !== helper || SolOsAccessibilityService.instance !== accessibility ||
                app.session.paused.value || app.session.pendingConfirmation.value != null ||
                ai.sol.next.interaction.SolTaskInteractionHub.pendingPrompts.value.any { it.turnId == "slot_${expected.id}" }) return false
            return synchronized(lock) {
                slots[expected.id] === slot && slot.vd === vd && vd.aliveCached && !vd.isSecureProtected &&
                    slot.sharedReadGranted(expected, mirror)
            }
        }
        fun windowSafe(): Boolean {
            val start = android.os.SystemClock.uptimeMillis()
            val safe = helper.runShellCommand(
                SolBgShellService.INTERNAL_DISPLAY_SECURE_CMD_PREFIX + vd.displayId,
            ) == "OK:0"
            if (passive && BuildConfig.DEBUG) android.util.Log.d("SolLiveReactions",
                "secure_ms=${android.os.SystemClock.uptimeMillis() - start}")
            return safe
        }
        fun healthy(): Boolean {
            if (vd.topPackage().trim() != expected.appPkg || !live()) return false
            val raw = helper.runShellCommand(SolBgShellService.INTERNAL_DISPLAY_HEALTH_DETAIL_CMD_PREFIX + vd.displayId)
                ?.takeIf { it.startsWith("OK:alive=1;") && ";group=" in it } ?: return false
            val health = vd.parseShellDisplayHealth(raw) ?: return false
            return ComputerUseObservation.independent(health, expected.appPkg)
        }
        if (!live()) return null
        val checkStarted = android.os.SystemClock.uptimeMillis()
        val ready = if (passive) coroutineScope {
            val secure = async(Dispatchers.IO) { windowSafe() }
            healthy() && secure.await()
        } else healthy() && windowSafe()
        if (!ready || !live()) return null
        val checkedAt = android.os.SystemClock.uptimeMillis()

        // Bracket animated frame capture with two independent, same-display accessibility
        // reads. A moving surface may be observed but never authorizes stale coordinates.
        val before = accessibility.captureGroundedUiSnapshot(
            vd.displayId, "background_virtual_display", vd.width, vd.height, pinnedPackage = expected.appPkg,
            publishHandles = !passive,
        ) ?: return null
        // A passive frame published during tree validation is already after the first
        // snapshot. Keep the exact same two-sided checks and the active observation fence.
        val treeEpoch = if (passive) vd.frameEpoch else 0L
        val treeFrameMs = if (passive) vd.lastNonBlackFrameMs else 0L
        val treeAt = if (passive) android.os.SystemClock.uptimeMillis() else 0L
        if (!ComputerUseObservation.safePage(expected, before) || !live() ||
            SolOsAccessibilityService.recentPasswordRectsNorm(vd.displayId).isNotEmpty()) return null
        val baseEpoch = if (passive) treeEpoch else vd.frameEpoch
        val baseMs = if (passive) treeFrameMs else vd.lastNonBlackFrameMs
        val requestedMs = if (passive) treeAt else android.os.SystemClock.uptimeMillis()
        fun fresh() = ComputerUseObservation.fresh(baseEpoch, baseMs, requestedMs, vd.frameEpoch, vd.lastNonBlackFrameMs)
        val wait = VirtualFrameWait(1_100L, android.os.SystemClock::uptimeMillis)
        fun done() = !vd.aliveCached || vd.isSecureProtected || !current() || fresh()
        val graceMs = if (passive) vd.passiveGraceMs(baseMs, requestedMs) else 50L
        if (!passive || !fresh()) vd.requestImmediateFrame()
        if (!wait.await(vd.frameSequence, wait.untilElapsed(graceMs), ::done) && live()) {
            vd.requestStaticSharedFrame(baseEpoch, wait, current)
            wait.await(vd.frameSequence, ready = ::done)
        }
        if (!fresh() || !live()) return null
        if (passive && BuildConfig.DEBUG) android.util.Log.d("SolLiveReactions",
            "check_ms=${checkedAt - checkStarted} tree_ms=${requestedMs - checkedAt} wait_ms=${android.os.SystemClock.uptimeMillis() - requestedMs} grace_ms=$graceMs")

        data class FramePayload(val jpeg: ByteArray?, val width: Int, val height: Int,
            val signature: Long, val epoch: Long, val uptimeMs: Long, val argb: IntArray? = null)
        val logicalWidth = vd.width
        val logicalHeight = vd.height
        val sampledRotation = vd.viewportFlow.value?.rotation ?: return null
        val inputWidth = vd.inputWidth
        val inputHeight = vd.inputHeight
        if (logicalWidth <= 1 || logicalHeight <= 1 || inputWidth != expected.inputWidth ||
            inputHeight != expected.inputHeight) return null
        fun readAfter(checkWindow: Boolean = true): ai.sol.next.core.agent.UiSnapshot? {
            if (!live()) return null
            val ui = accessibility.captureGroundedUiSnapshot(
                vd.displayId, "background_virtual_display", logicalWidth, logicalHeight,
                pinnedPackage = expected.appPkg, publishHandles = !passive,
            ) ?: return null
            if (!ComputerUseObservation.safePage(expected, ui) || !live() ||
                SolOsAccessibilityService.recentPasswordRectsNorm(vd.displayId).isNotEmpty() ||
                vd.width != logicalWidth || vd.height != logicalHeight ||
                vd.inputWidth != inputWidth || vd.inputHeight != inputHeight ||
                vd.topPackage().trim() != expected.appPkg) return null
            return ui.takeIf { live() && sharedScreenSafe(expected, mirror) && (!checkWindow || windowSafe()) && live() }
        }

        fun jpeg(bitmap: Bitmap, quality: Int): ByteArray? {
            val output = ByteArrayOutputStream(64 * 1024)
            return if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)) output.toByteArray() else null
        }

        data class OwnedFrame(val pixels: IntArray, val width: Int, val height: Int,
            val preview: Bitmap?, val outWidth: Int, val outHeight: Int, val epoch: Long, val time: Long)

        suspend fun passiveFrame(onCopied: () -> Unit): FramePayload? {
            val start = android.os.SystemClock.uptimeMillis()
            val captureJob = currentCoroutineContext()
            val frame = vd.withTimedFrameSnapshot { bitmap, epoch, frameMs ->
                onCopied()
                captureJob.ensureActive()
                val w = bitmap.width
                val h = bitmap.height
                val pixels = IntArray(Math.multiplyExact(w, h))
                bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                // Text-only reads preserve the regular observation coordinate space.
                val scale = minOf(1f, (if (includeImage) 960f else 1_280f) / maxOf(w, h))
                val outW = (w * scale).roundToInt().coerceAtLeast(1)
                val outH = (h * scale).roundToInt().coerceAtLeast(1)
                val preview = when {
                    !includeImage -> null
                    outW == w && outH == h -> checkNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false))
                    else -> Bitmap.createScaledBitmap(bitmap, outW, outH, true)
                }
                OwnedFrame(pixels, w, h, preview, outW, outH, epoch, frameMs)
            } ?: return null
            // Only owned pixels leave the lock. Hash the original ARGB before QR
            // converts it to luma in place. Only retain a comparison buffer after the scan.
            try {
                val copied = android.os.SystemClock.uptimeMillis()
                val signature = sharedArgbSignature(frame.pixels, frame.width, frame.height)
                val hashed = android.os.SystemClock.uptimeMillis()
                if (SolQrEngine.containsPassiveQrInPlace(frame.pixels, frame.width, frame.height)) return null
                val scanned = android.os.SystemClock.uptimeMillis()
                val argb = frame.preview?.let { scaled ->
                    IntArray(frame.outWidth * frame.outHeight).also {
                        scaled.getPixels(it, 0, frame.outWidth, 0, 0, frame.outWidth, frame.outHeight)
                    }
                }
                if (BuildConfig.DEBUG) android.util.Log.d("SolLiveReactions",
                    "copy_ms=${copied-start} hash_ms=${hashed-copied} qr_ms=${scanned-hashed} argb_ms=${android.os.SystemClock.uptimeMillis()-scanned}")
                return FramePayload(null, frame.outWidth, frame.outHeight, signature, frame.epoch, frame.time, argb)
            } finally {
                frame.preview?.recycle()
            }
        }

        suspend fun copyChecked(onCopied: () -> Unit): FramePayload? = try {
            if (passive) passiveFrame(onCopied) else vd.withTimedFrameSnapshot { bitmap, epoch, frameMs ->
                if (SolQrEngine.decodeQrBitmap(bitmap) != null) return@withTimedFrameSnapshot null
                val scale = minOf(1f, 1_280f / maxOf(bitmap.width, bitmap.height).coerceAtLeast(1))
                val outWidth = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
                val outHeight = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
                val scaled = if (includeImage && (outWidth != bitmap.width || outHeight != bitmap.height)) {
                    Bitmap.createScaledBitmap(bitmap, outWidth, outHeight, true)
                } else bitmap
                try {
                    val bytes = if (includeImage) jpeg(scaled, 76) else null
                    FramePayload(bytes, outWidth, outHeight, sharedPixelSignature(bitmap), epoch, frameMs)
                } finally {
                    if (scaled !== bitmap && !scaled.isRecycled) scaled.recycle()
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
        val (payload, passiveUi) = coroutineScope {
            var post: Deferred<ai.sol.next.core.agent.UiSnapshot?>? = null
            val frame = copyChecked {
                if (passive) post = async(Dispatchers.IO) {
                    // Both checks start after the immutable copy. Neither can authorize a send alone.
                    val secure = async(Dispatchers.IO) { windowSafe() }
                    readAfter(checkWindow = false)?.takeIf { secure.await() && live() }
                }
            } ?: return@coroutineScope null
            if (!live()) return@coroutineScope null
            frame to post?.await()
        } ?: return null
        val capturedEpoch = payload.epoch
        val frameMs = payload.uptimeMs
        if (!ComputerUseObservation.fresh(baseEpoch, baseMs, requestedMs, capturedEpoch, frameMs) ||
            (passive && includeImage != (payload.argb != null)) ||
            (!passive && includeImage && (payload.jpeg == null || payload.jpeg.size !in 4..512 * 1024 ||
                payload.jpeg[0] != 0xff.toByte() || payload.jpeg[1] != 0xd8.toByte())) ||
            android.os.SystemClock.uptimeMillis() - frameMs !in 0L..SolVirtualDisplay.MAX_AI_FRAME_AGE_MS ||
            !fresh() || !live()) return null

        val ui = (if (passive) passiveUi else readAfter()) ?: return null
        if (SolOsAccessibilityService.recentPasswordRectsNorm(vd.displayId).isNotEmpty() ||
            !sharedScreenSafe(expected, mirror) || !live()) return null

        // A transition between two safe trees may tear the observation. Discard it
        // and re-run all checks once. Never replay input, or retry a privacy failure.
        if (!ComputerUseObservation.sameUi(before, ui) && !sameSharedPixels(vd, capturedEpoch, payload.signature)) {
            return if (retryTransition && live()) readSharedFrame(expected, includeImage, current, false, passive, mirror) else null
        }

        val out = StringBuilder(4_096)
        out.append("display=").append(expected.displayId).append(" size=").append(payload.width).append('x')
            .append(payload.height).append(" app=").append(expected.appPkg).append('\n')
        for (node in ui.elements) {
            val left = (node.bounds.left * (payload.width - 1) / 999f).roundToInt().coerceIn(0, payload.width - 1)
            val top = (node.bounds.top * (payload.height - 1) / 999f).roundToInt().coerceIn(0, payload.height - 1)
            val right = (node.bounds.right * (payload.width - 1) / 999f).roundToInt().coerceIn(left, payload.width - 1)
            val bottom = (node.bounds.bottom * (payload.height - 1) / 999f).roundToInt().coerceIn(top, payload.height - 1)
            val label = node.label.ifBlank { node.hint }.ifBlank { node.value }
                .replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').take(160)
            val resource = node.resourceId.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').take(120)
            out.append('#').append(node.id).append(' ').append(node.role.ifBlank { "element" })
                .append(" [").append(left).append(',').append(top).append(',').append(right).append(',').append(bottom).append(']')
                .append(" enabled=").append(if (node.enabled) 1 else 0)
            if (label.isNotBlank()) out.append(" text=\"").append(label.replace('"', '\'' )).append('"')
            if (resource.isNotBlank()) out.append(" id=\"").append(resource.replace('"', '\'' )).append('"')
            if (node.clickable) out.append(" click")
            if (node.longClickable) out.append(" long_click")
            if (node.editable) out.append(" editable")
            if (node.scrollable) out.append(" scroll")
            if (node.checkable) out.append(if (node.checked) " checked" else " unchecked")
            if (node.selected) out.append(" selected")
            if (node.focused) out.append(" focused")
            out.append('\n')
            if (out.length > 32_768) return null
        }
        if (out.isBlank() || !ComputerUseObservation.safeText(out.toString()) || !live()) return null
        val nodeHandles = if (passive) emptyMap() else ui.elements.mapNotNull { element ->
            val handle = accessibility.peekGroundedHandle(vd.displayId, element.id) ?: return@mapNotNull null
            (element.id to handle).takeIf { handle.element === element }
        }.toMap()
        if (vd.viewportFlow.value?.rotation != sampledRotation) return null
        return SharedScreen(
            out.toString(), payload.jpeg, payload.width, payload.height, capturedEpoch,
            logicalWidth, logicalHeight, inputWidth, inputHeight, nodeHandles, frameMs, payload.signature,
            if (includeImage && !passive) ComputerUseObservation.clickHints(ui.elements, payload.width, payload.height) else "",
            payload.argb, sampledRotation,
        )
    }

    private fun sharedScreenPackageAllowed(pkg: String): Boolean = pkg.isNotBlank() &&
        !pkg.startsWith("ai.sol.next") && ComputerUseObservation.shareablePackage(pkg)

    private fun sharedScreenGeometryMatches(vd: SolVirtualDisplay, expected: SlotView): Boolean {
        val viewport = vd.viewportFlow.value ?: return false
        return vd.aliveCached && viewport.logicalWidth == expected.frameWidth &&
            viewport.logicalHeight == expected.frameHeight && expected.frameWidth > 1 && expected.frameHeight > 1 &&
            viewport.inputWidth == expected.inputWidth && viewport.inputHeight == expected.inputHeight
    }

    // Compare every upright pixel in bounded strips. A sparse preview grid can miss
    // a small dialog or a button changing under the model's selected coordinates.
    private fun sharedPixelSignature(bitmap: Bitmap): Long =
        sharedStripSignature(bitmap.width, bitmap.height) { strip, y, rows ->
            bitmap.getPixels(strip, 0, bitmap.width, 0, y, bitmap.width, rows)
        }

    private fun sameSharedPixels(vd: SolVirtualDisplay, epoch: Long, signature: Long): Boolean =
        vd.frameEpoch == epoch || (vd.frameEpoch > epoch &&
            vd.withFullFrameSnapshot { sharedPixelSignature(it) } == signature)

    /** Computer Use actions use the last model-visible frame while the live producer continues
     * publishing frames. Keep the display lease, target package and geometry pinned, and bound
     * how long that visual coordinate basis may be reused. */
    internal fun sharedScreenObservationUsable(
        expected: SlotView,
        observed: SharedScreen,
        maxAgeMs: Long = 30_000L,
    ): Boolean {
        if (maxAgeMs < 0L ||
            android.os.SystemClock.uptimeMillis() - observed.capturedAtUptimeMs !in 0L..maxAgeMs) return false
        val (slot, vd) = synchronized(lock) {
            val slot = slots[expected.id] ?: return false
            if (!slot.toView().let {
                    it.matchesTarget(expected) && it.humanTakeover && !it.taskActive && !it.isSecureProtected &&
                        it.contentReady && it.appPkg == expected.appPkg && it.inputWidth == expected.inputWidth &&
                        it.inputHeight == expected.inputHeight && ownsSession(slot.worker?.request)
                }) return false
            slot to (slot.vd?.takeIf { it.aliveCached && !it.isSecureProtected } ?: return false)
        }
        if (observed.rotation !in 0..3 || vd.viewportFlow.value?.rotation != observed.rotation ||
            vd.topPackage().trim() != expected.appPkg ||
            SolOsAccessibilityService.recentPasswordRectsNorm(vd.displayId).isNotEmpty() ||
            !sameSharedPixels(vd, observed.frameEpoch, observed.visualSignature)) return false
        return synchronized(lock) {
            slots[expected.id] === slot && slot.vd === vd && vd.aliveCached && !vd.isSecureProtected &&
                expected.frameWidth == observed.sourceWidth && expected.frameHeight == observed.sourceHeight &&
                expected.inputWidth == observed.inputWidth && expected.inputHeight == observed.inputHeight &&
                sharedScreenGeometryMatches(vd, expected) && slot.toView().let {
                    it.matchesTarget(expected) && it.humanTakeover && !it.taskActive && !it.isSecureProtected &&
                        it.contentReady && it.appPkg == expected.appPkg && ownsSession(slot.worker?.request)
                } && sharedScreenPackageAllowed(expected.appPkg)
        }
    }

    /** Execute a node ID from that exact observation through the live, revalidating A11y handle. */
    internal fun sharedScreenNodeClick(
        expected: SlotView,
        observed: SharedScreen,
        nodeId: Int,
        longPress: Boolean,
        currentSession: () -> Boolean,
    ): Boolean {
        val handle = observed.nodeHandles[nodeId] ?: return false
        if (!currentSession() || !sharedScreenSafe(expected)) return false
        val accessibility = SolOsAccessibilityService.instance ?: return false
        val (slot, vd) = synchronized(lock) {
            val slot = slots[expected.id] ?: return false
            if (!slot.toView().let {
                    it.matchesTarget(expected) && it.humanTakeover && !it.taskActive && !it.isSecureProtected &&
                        it.contentReady && it.appPkg == handle.pkg && ownsSession(slot.worker?.request)
                }) return false
            slot to (slot.vd?.takeIf { it.aliveCached && !it.isSecureProtected } ?: return false)
        }
        if (vd.topPackage().trim() != handle.pkg ||
            accessibility.peekGroundedHandle(vd.displayId, nodeId) !== handle) return false
        val attempt = accessibility.attemptGroundedHandleClick(
            displayId = vd.displayId,
            id = nodeId,
            longPress = longPress,
            expected = handle,
            claimOnce = currentSession,
        ) ?: return false
        return attempt.dispatched && currentSession() && synchronized(lock) {
            slots[expected.id] === slot && slot.vd === vd && vd.aliveCached && !vd.isSecureProtected &&
                slot.toView().let {
                    it.matchesTarget(expected) && it.humanTakeover && !it.taskActive && !it.isSecureProtected &&
                        it.contentReady && it.appPkg == handle.pkg && ownsSession(slot.worker?.request)
                }
        }
    }

    /** Capture a fresh real display frame, refusing synthetic placeholders and secure content. */
    internal suspend fun captureComputerUseFrame(expected: SlotView): ByteArray? {
        val (slot, vd) = synchronized(lock) {
            val slot = slots[expected.id] ?: return null
            val view = slot.toView()
            if (!view.matchesTarget(expected) || !view.humanTakeover || view.taskActive ||
                view.isSecureProtected || !view.contentReady) return null
            slot to (slot.vd?.takeIf { it.aliveCached } ?: return null)
        }
        val encoded = vd.captureJpegBase64(quality = 76, maxLongSide = 1_280) ?: return null
        val bytes = runCatching { android.util.Base64.decode(encoded, android.util.Base64.NO_WRAP) }.getOrNull()
            ?: return null
        if (bytes.isEmpty() || bytes.size > 512 * 1024) return null
        val valid = synchronized(lock) {
            slots[expected.id] === slot && slot.vd === vd &&
                slot.toView().let { it.matchesTarget(expected) && it.humanTakeover && !it.taskActive &&
                    !it.isSecureProtected && it.contentReady }
        }
        return bytes.takeIf { valid }
    }

    /** Execute one bounded UI input on the leased generation and await its actual result. */
    internal suspend fun computerUseInput(
        expected: SlotView,
        action: String,
        x: Float = 0f,
        y: Float = 0f,
        x2: Float = 0f,
        y2: Float = 0f,
        text: String = "",
        keyCode: Int = -1,
        durationMs: Long = 320L,
        packageName: String = "",
        currentSession: () -> Boolean = { true },
        expectedFrame: SharedScreen? = null,
        dragPath: List<Pair<Int, Int>> = emptyList(),
        tracks: List<ai.sol.next.core.graph.MultiTouchTrack> = emptyList(),
    ): Boolean {
        if (action !in setOf("tap", "swipe", "drag", "gesture", "type", "key", "launch")) return false
        if (action == "gesture" && (expectedFrame == null || tracks.size !in 1..5 ||
                tracks.any { it.startMs < 0L || it.endMs <= it.startMs || it.endMs > 1_200L } ||
                tracks.minOf { it.startMs } != 0L || tracks.maxOf { it.endMs } != durationMs)) return false
        if (action == "drag" && (expectedFrame == null || dragPath.size !in 2..64 ||
                dragPath.all { it == dragPath.first() })) return false
        if (action in setOf("tap", "swipe") && listOf(x, y, x2, y2).any { !it.isFinite() || it !in 0f..1f }) return false
        if (action == "type" && text.length !in 1..2_000) return false
        if (action == "key" && keyCode !in setOf(
                android.view.KeyEvent.KEYCODE_BACK, android.view.KeyEvent.KEYCODE_HOME,
                android.view.KeyEvent.KEYCODE_ENTER, android.view.KeyEvent.KEYCODE_TAB,
                android.view.KeyEvent.KEYCODE_DEL, android.view.KeyEvent.KEYCODE_FORWARD_DEL,
                android.view.KeyEvent.KEYCODE_ESCAPE, android.view.KeyEvent.KEYCODE_SPACE,
                android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN,
                android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
                android.view.KeyEvent.KEYCODE_PAGE_UP, android.view.KeyEvent.KEYCODE_PAGE_DOWN,
                android.view.KeyEvent.KEYCODE_MOVE_END,
            )) return false
        if (action == "launch" && packageName.isBlank()) return false
        val (slot, vd) = synchronized(lock) {
            val slot = slots[expected.id] ?: return false
            val view = slot.toView()
            if (!view.matchesTarget(expected) || !view.humanTakeover || view.taskActive ||
                view.isSecureProtected || !view.contentReady) return false
            slot to (slot.vd?.takeIf { it.aliveCached } ?: return false)
        }
        fun current() = currentSession() && synchronized(lock) {
            slots[expected.id] === slot && slot.vd === vd && slot.toView().let {
                it.matchesTarget(expected) && it.humanTakeover && !it.taskActive &&
                    !it.isSecureProtected && it.contentReady &&
                    it.inputWidth == expected.inputWidth && it.inputHeight == expected.inputHeight
            }
        }
        if (!current() || vd.inputWidth != expected.inputWidth || vd.inputHeight != expected.inputHeight ||
            (action != "launch" && vd.topPackage().trim() != expected.appPkg)) return false
        if (expectedFrame != null && !vd.requestImmediateFrameAndAwait()) return false
        fun safeForInput(observed: SharedScreen): Boolean {
            val helper = app.bgHelper.currentShell() ?: return false
            val ui = SolOsAccessibilityService.instance?.captureGroundedUiSnapshot(
                vd.displayId, "background_virtual_display", vd.width, vd.height, pinnedPackage = expected.appPkg,
            ) ?: return false
            return ComputerUseObservation.safePage(expected, ui) &&
                helper.runShellCommand(SolBgShellService.INTERNAL_DISPLAY_SECURE_CMD_PREFIX + vd.displayId) == "OK:0" &&
                sharedScreenObservationUsable(expected, observed) && current()
        }
        // Recheck after calibration. A failed Binder reply may follow a successful
        // press, so never retry through a second input path.
        fun canPress() = current() && vd.belongsTo(app.bgHelper.currentShell()) &&
            expectedFrame != null && sharedScreenObservationUsable(expected, expectedFrame)
        fun stillOwned() = current() && vd.belongsTo(app.bgHelper.currentShell()) &&
            expectedFrame != null && vd.viewportFlow.value?.rotation == expectedFrame.rotation &&
            vd.cachedTopPackage().trim() == expected.appPkg &&
            SolOsAccessibilityService.recentPasswordRectsNorm(vd.displayId).isEmpty()
        fun tapOnce(): Boolean {
            if (!vd.supportsCliInput(app.bgHelper.currentShell(), CliSingleInput.TAP_ONCE)) return false
            val px = CliSingleInput.pixel(x, expected.inputWidth) ?: return false
            val py = CliSingleInput.pixel(y, expected.inputHeight) ?: return false
            return vd.cliTapOnce(px, py, false, expected.inputWidth, expected.inputHeight, ::canPress) ==
                CliSingleInput.ACCEPTED
        }
        val ok = awaitSlotInput(
            enqueue = { run, dropped -> slot.inputChannel.trySend(SlotIoItem(run, dropped)).isSuccess },
            deliver = {
                if (!current() || !vd.aliveCached || vd.inputWidth != expected.inputWidth ||
                    vd.inputHeight != expected.inputHeight ||
                    (action != "launch" && vd.topPackage().trim() != expected.appPkg) ||
                    (expectedFrame != null && !safeForInput(expectedFrame))) false else when (action) {
                    "drag" -> vd.injectPathDragNorm(dragPath, durationMs.coerceIn(100L, 1_200L),
                        canStart = ::canPress, stillOwned = ::stillOwned)
                    "gesture" -> vd.injectTimedMultiTouchNorm(tracks, ::canPress, ::stillOwned)
                    "tap" -> tapOnce()
                    "swipe" -> vd.injectSwipeFraction(x, y, x2, y2, durationMs.coerceIn(100L, 1_200L),
                        canStart = ::canPress, stillOwned = ::stillOwned)
                    "type" -> vd.injectText(text)
                    "key" -> vd.injectKey(keyCode)
                    "launch" -> vd.startApp(packageName)
                    else -> false
                }
            },
        )
        if (!ok || !current()) return false
        SolOsAccessibilityService.instance?.invalidateHierarchyHashCache(vd.displayId)
        vd.requestImmediateFrame()
        if (action == "launch") {
            synchronized(lock) {
                if (current()) {
                    slot.appPkg = packageName
                    slot.lastStep = "已在虚拟屏打开应用"
                    slot.updatedAtMs = System.currentTimeMillis()
                }
            }
            publishSnapshot(forceVisible = true)
        }
        return true
    }

    /** Human text input directly inside a Virtual Screen slot. Non-blocking on Main! */
    fun typeInSlot(slotId: String, text: String): Boolean {
        if (text.isBlank()) return false
        val input = manualInput(slotId, takeover = true) ?: return false
        return dispatchSlotIo(input) {
            val ok = input.vd.injectText(text)
            // Text belongs to the editor, never to a public slot log.
            if (ok) input.record("已输入文字")
            ok
        }
    }

    /** Human Back / Home / Pull-to-Main-Screen inside a Virtual Screen slot. Non-blocking on Main! */
    fun controlSlot(slotId: String, action: String): Boolean = controlSlot(slotId, action, null)

    internal fun controlSlot(slotId: String, action: String, expected: SlotView?): Boolean {
        val act = action.lowercase()
        if (act !in setOf("back", "home", "to_main", "open_app")) return false
        val input = manualInput(slotId, takeover = false, expected = expected, moveToMain = act == "to_main") ?: return false
        val slot = input.slot
        val vd = input.vd
        val pkgSnapshot = input.lease.target.appPkg
        if (act == "open_app" && pkgSnapshot.isBlank()) return false
        return dispatchSlotIo(input) {
            val ok = when (act) {
                "back" -> vd.injectBack()
                "home" -> vd.injectHome()
                "to_main" -> pkgSnapshot != VirtualWechat.PKG && vd.moveToMainScreen()
                "open_app" -> when {
                    pkgSnapshot.isBlank() -> false
                    pkgSnapshot != VirtualWechat.PKG -> vd.startApp(pkgSnapshot)
                    else -> when (wechatBinding(vd)) {
                        VirtualWechat.Binding.CLONE -> vd.startWechatClone()
                        VirtualWechat.Binding.PRIMARY -> vd.primaryWechatOnTop()
                        else -> false
                    }
                }
                else -> false
            }
            synchronized(lock) {
                if (ok && input.currentLocked()) {
                    if (act == "to_main" && ok) {
                        slot.appPkg = ""
                        slot.audioState = VirtualAudioGuard.State.IDLE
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
        guidance(clean)?.let { return guideWorker(slotId, it) }
        return startSlotJob(slotId, clean, null, onChanged = onChanged) != null
    }

    /** The wall may replace the task the user sees, never a successor that acquired this slot. */
    internal fun dispatchToSlot(selected: SlotView, newInstruction: String): Boolean {
        if (selected.isSecureProtected || selected.waitingForConfirmation || selected.humanTakeover) return false
        val clean = newInstruction.trim()
        guidance(clean)?.let { return guideWorker(selected.id, it, selected) }
        return startSlotJob(selected.id, clean, null, replaceSelection = selected, onChanged = null) != null
    }

    /** The composer decides whether this is a new task or a correction from the selected screen. */
    internal fun dispatchNewTask(expected: SlotView, instruction: String): Boolean =
        startSlotJob(expected.id, instruction.trim(), null, expected = expected, onChanged = null) != null

    private fun ownsSession(request: SlotRequestContext?): Boolean {
        if (request == null) return true
        val user = app.auth.account.value
        return request.matches(user?.uid, user?.loggedInAtMs)
    }

    /** Bind the CLI to this worker before its first frame. A new owner cannot complete an old job. */
    internal fun dispatchCliTask(
        expected: SlotView, instruction: String, account: String, effort: String?,
        automatic: Boolean, allowParallel: Boolean, plan: ai.sol.next.bridge.CliScreenPlan?, steps: MobileScreenSteps, onBound: (String, Job) -> Unit,
        onFinished: (String, String) -> Unit,
    ): Boolean = startSlotJob(expected.id, instruction.trim(), null, expected = expected,
        request = SlotRequestContext(account, effort, app.settings.deepseekEffort.value,
            automatic = automatic, allowParallel = allowParallel, plan = plan, cli = steps),
        bind = { worker, job ->
            onBound(worker.controlId, job)
            job.invokeOnCompletion { error ->
                val receipt = worker.record
                val state = when {
                    error is CancellationException -> "cancelled"
                    error != null -> "error"
                    else -> receipt.state
                }
                val summary = synchronized(lock) {
                    slots[expected.id]?.takeIf {
                        it.worker === worker && it.lastExecutionStatus == state
                    }?.resultSummary?.takeIf(String::isNotBlank)
                } ?: receipt.result
                onFinished(state, summary)
            }
        }, onChanged = null) != null

    /** A scheduled read cannot fall through to the model, search or any interactive tool. */
    internal fun dispatchScheduledRead(
        expected: SlotView, instruction: String, account: String, target: String,
        finished: (Boolean, String) -> Unit,
    ): Job? {
        if (target.isBlank() || ai.sol.next.core.graph.LongScreenPlan.readOnlyPlan(instruction) == null) return null
        return startSlotJob(expected.id, instruction, null, expected = expected,
            request = SlotRequestContext(account, "none", "none", scheduledPackage = target),
            bind = { worker, job ->
                job.invokeOnCompletion { problem ->
                    val record = worker.record
                    finished(problem == null && record.state == "done", record.result)
                }
            }, onChanged = null)
    }

    private fun guidance(clean: String): String? =
        if (clean.startsWith("补充：") || clean.startsWith("纠正：") || clean.startsWith("guide:",true))
            clean.substringAfter('：',clean.substringAfter(':')).trim()
        else null

    private fun startSlotJob(
        slotId: String,
        clean: String,
        parentBus: LiveSteerBus?,
        usage: kotlin.coroutines.CoroutineContext? = null,
        expected: SlotView? = null,
        directed: SlotView? = null,
        replaceSelection: SlotView? = null,
        request: SlotRequestContext? = null,
        bind: ((TeamWorker, Job) -> Unit)? = null,
        onChanged: (() -> Unit)?,
    ): Job? {
        if (clean.isEmpty()) return null
        val (prevJob, nextJob) = synchronized(lock) {
            val slot = slots[slotId] ?: return null
            if (replaceSelection != null && !slot.toView().canReplaceSelection(replaceSelection)) return null
            if (directed != null && (slot.job?.isCompleted == false ||
                    !DirectedSlotAddress.canStart(slot.toView(), directed))) return null
            if (!ownsSession(request) || slot.id in respawnInFlight ||
                expected != null && (!slot.toView().canReceiveTask(expected) || slot.vd?.aliveCached != true)) return null
            // The plan scheduler and an interactive dispatch can both observe an idle pool.
            // Revalidate under the same lock that publishes the new job, including a lazy job.
            if (shouldBlockAutomaticDispatch(request,
                    slots.values.asSequence().filter { it !== slot }.map { it.toView() }))
                return null
            val owner = request?.cli?.let { cli ->
                cli.thread?.takeIf { it.isNotBlank() }?.let { MobileScreenOwner(cli.account, it) }
            }
            if (!slot.bindOwner(owner)) return null
            val old = slot.job
            val nextWorker = TeamWorker(teamMemory.group(parentBus), slotId, clean, mobileDispatch = bind != null, request = request)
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
            val created = scope.launch(usage ?: LiveUsage.scope("worker_${nextWorker.controlId}"), start = CoroutineStart.LAZY) {
                if (old != null && !old.isCompleted &&
                    withTimeoutOrNull(4_000L) { old.cancelAndJoin() } == null) {
                    nextWorker.finish("incomplete", "上一个任务还未退出，本次未下发操作。请核对该屏。")
                    return@launch
                }
                runSlotTask(slot, onChanged)
            }
            created.invokeOnCompletion { error ->
                nextWorker.finish(if (error is CancellationException) "cancelled" else "incomplete", "")
                // Cancellation while joining the previous owner bypasses runSlotTask's cleanup.
                val abandoned = synchronized(lock) {
                    if (owner != null && slots[slotId] === slot && slot.job === created)
                        slot.conversation.finish(owner, android.os.SystemClock.elapsedRealtime(), currentScreenAccount())
                    if (slots[slotId] !== slot || slot.job !== created || slot.lastExecutionStatus != "running") false
                    else {
                        slot.lastExecutionStatus = if (error is CancellationException) "cancelled" else "incomplete"
                        if (!slot.humanTakeover) slot.status = slot.lastExecutionStatus
                        slot.lastStep = if (error is CancellationException) "任务已停止" else "任务未完成"
                        slot.nextFrameVersion()
                        slot.updatedAtMs = System.currentTimeMillis()
                        true
                    }
                }
                if (abandoned) {
                    publishSnapshot()
                    scheduleCaptureThrottlingAndWake()
                }
            }
            slot.job = created
            bind?.invoke(nextWorker, created)
            old to created
        }
        prevJob?.cancel()
        publishSnapshot(forceVisible = true)
        scheduleCaptureThrottlingAndWake()
        nextJob.start()
        return nextJob
    }

    fun closeSlot(slotId: String) { closeSlot(slotId, null) }

    internal fun closeSlot(slotId: String, expected: SlotView?): Boolean {
        val vd = synchronized(lock) {
            if (expected != null && slots[slotId]?.toView()?.matchesTarget(expected) != true) return false
            detachSlotLocked(slotId)
        }
        if (vd != null) {
            runCatching { vd.detachDirectSurface(null) }
        }
        publishSnapshot()
        if (vd != null) destroyVirtualDisplaysAsync(listOf(vd))
        scheduleCaptureThrottlingAndWake()
        return true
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
                id != focusedId && id != pipPreview?.id && s.wallCollectors == 0 &&
                    s.status != "running" && !s.humanTakeover && s.job?.isCompleted != false &&
                    s.launchingPackage.isBlank() && s.vd?.hostsExternalApp(s.appPkg) != true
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
        vdProvisionExecutor.shutdown()
        if (activePoolInstance === this) activePoolInstance = null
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
        val throttled = if (BuildConfig.SOL_CODEX_MOBILE) {
            synchronized(lock) { slot.wallCollectors == 0 && pipPreview?.id != slot.id && !slot.needsAgentFrames() }
        } else !_snapshot.value.visible && !slot.needsAgentFrames()
        val bitmap = when {
            vd == null -> {
                val status = renderWorkerScreenBitmap(slot)
                try { thumbnail(status) } finally { status.recycle() }
            }
            !vd.isAlive() -> null
            // Bypassing the CPU preview ring is normal when GPU rendering or capture throttling
            // is active. Read the current upright scratch image instead of the last old thumbnail.
            vd.directGpuActive.value || throttled ->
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

    // Identifiers are monotonic. Closing a surface must never make its id available again.
    internal fun nextStandbyIndex(): Int? = synchronized(lock) { nextIndex(order.size, seq.get()) }

    /** Opens an interactive standby Virtual Screen slot immediately (up to [MAX_SLOTS]), creating VirtualDisplay outside lock! */
    fun createStandbySlot(
        initialTask: String = "独立虚拟屏待命", requireDisplay: Boolean = false, onlyIfEmpty: Boolean = false,
        expectedIndex: Int? = null, forceVisible: Boolean = true,
    ): SlotView? {
        // A UI action or alarm can take the requested number while Binder creates
        // a display. Recheck under the pool lock before publishing it.
        fun unavailable(): Boolean {
            return (onlyIfEmpty && order.isNotEmpty()) || nextIndex(order.size, seq.get(), expectedIndex) == null
        }
        if (synchronized(lock) { unavailable() }) return null
        val provisioning = android.os.SystemClock.elapsedRealtime()
        val vd = tryCreateShellVirtualDisplay()
        if (BuildConfig.SOL_CODEX_MOBILE && vd != null) android.util.Log.i("SolScreenTiming",
            "display=${vd.displayId} provision_ms=${android.os.SystemClock.elapsedRealtime() - provisioning}")
        if (requireDisplay && vd == null) return null
        val created = synchronized(lock) {
            if (unavailable()) {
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
        publishSnapshot(forceVisible = if (forceVisible) true else null)
        syncCaptureThrottling()
        if (forceVisible) vd?.requestImmediateFrame()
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

    // A question belongs to exactly one job. A late answer from a replaced job cannot
    // wake a different worker or hide its question from the conversation bridge.
    private suspend fun <T> waitingForUser(slot: LiveSlot, expected: Job?, block: suspend () -> T): T {
        fun owned() = expected != null && slot.job === expected && slots[slot.id] === slot
        synchronized(lock) {
            if (!owned() || expected?.isActive != true) throw CancellationException("Screen task replaced")
            slot.pendingQuestions++
        }
        try {
            publishSnapshot()
            return block()
        } finally {
            val last = synchronized(lock) {
                if (!owned()) false else {
                    slot.pendingQuestions--
                    slot.pendingQuestions == 0
                }
            }
            if (last) publishSnapshot()
        }
    }

    private suspend fun runSlotTask(slot: LiveSlot, onChanged: (() -> Unit)?) {
        val myJob = kotlin.coroutines.coroutineContext[Job]
        val zeroAnimToken = "vscreen_slot_${slot.id}_${System.nanoTime()}"
        val owner = synchronized(lock) {
            if (slot.job !== myJob || slots[slot.id] !== slot) return
            slot.worker
        }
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
                myJob?.isActive == true && slot.job === myJob && slots[slot.id] === slot && ownsSession(owner?.request)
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
                var receiptStatus = status
                var receiptText = summary
                val updated = synchronized(lock) {
                    if (slot.job !== myJob || slots[slot.id] !== slot) return@synchronized false
                    val issue = slot.displayBinding?.pendingReason
                    if (issue != null) {
                        receiptStatus = "incomplete"
                        receiptText = issue
                        slot.appendLog(issue)
                    } else if (appPkgOverride != null) slot.appPkg = appPkgOverride
                    slot.resultSummary = receiptText
                    slot.lastExecutionStatus = receiptStatus
                    slot.status = if (slot.humanTakeover) "human_takeover" else receiptStatus
                    slot.lastStep = issue ?: step
                    if (issue == null && !logLine.isNullOrBlank()) {
                        slot.appendLog(logLine)
                    }
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                    true
                }
                if (updated) {
                    owner?.finish(receiptStatus, receiptText)
                    publishSnapshot(forceVisible = if (forceVisible) true else null)
                    syncCaptureThrottling()
                    onChanged?.invoke()
                }
            }

            // Pause cleanly whenever the human takes over this Virtual Screen, immediately restoring animations while human-operated!
            suspend fun awaitNotHumanTakeover() {
                kotlin.coroutines.coroutineContext.ensureActive()
                if (!isCurrentOwner()) throw CancellationException("Screen task replaced")
                val binding = synchronized(lock) { slot.displayBinding }
                if (binding != null) {
                    val move = synchronized(lock) { binding.pendingMove }
                    if (move != null && withTimeoutOrNull(SlotDisplayBinding.MOVE_TIMEOUT_MS) { move.await() } == null) {
                        synchronized(lock) {
                            if (slot.job === myJob && binding.pendingMove === move)
                                binding.interrupt(SlotDisplayBinding.MOVE_TIMEOUT)
                        }
                    }
                    if (!isCurrentOwner()) throw CancellationException("Screen task replaced")
                    synchronized(lock) { binding.failure }?.let { throw IllegalStateException(it) }
                }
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
                do {
                    slot.pause.awaitHandback()
                    if (owner?.group?.parent != null) app.session.awaitIfPaused()
                    kotlin.coroutines.coroutineContext.ensureActive()
                    if (!isCurrentOwner() || slot.worker !== owner) throw CancellationException("Screen task replaced")
                    synchronized(lock) { binding?.failure }?.let { throw IllegalStateException(it) }
                } while (slot.humanTakeover)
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
                    waitingForUser(slot, myJob, block)
                } finally {
                    if (hadLease && isCurrentOwner() && !slot.humanTakeover && !zeroAnimLease && !holdsGameVeto) {
                        zeroAnimLease = app.dualDriver.acquireTaskZeroAnimationLease(zeroAnimToken)
                    }
                }
            }

            val (goal, rawVd) = synchronized(lock) { slot.task to slot.vd }
            val vd = rawVd?.takeIf { it.isAlive() }
            bump("正在分析并启动任务…", "开始：${goal.take(40)}")

            if (isStandbyInstruction(goal)) {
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
            val cloned = VirtualWechat.wantsClone(goal)
            if (VirtualWechat.ambiguous(goal) || cloned && (binding != null || trip != null || lookup != null ||
                    vd == null || owner?.request?.scheduledPackage != null || VirtualAppRequest.onCurrentPage(goal))) {
                writeTerminal("incomplete", "请在独立虚拟屏中单独指定微信分身。未改用主微信。")
                return
            }
            val requestedApp = if (trip == null && lookup == null)
                VirtualAppRequest.parse(VirtualWechat.normalized(goal), KNOWN_APP_ALIAS_PREFIXES) else null
            if (cloned && !VirtualWechat.cloneTarget(goal, requestedApp?.name)) {
                writeTerminal("incomplete", "请明确指定要打开的微信分身，未在其他应用执行操作。")
                return
            }
            val scheduled = owner?.request?.scheduledPackage
            if (scheduled != null && (requestedApp == null || requestedApp.openOnly ||
                    resolveExplicitApp(requestedApp.name) != scheduled || vd == null || trip != null || lookup != null ||
                    binding != null || owner.bus.hasPending())) {
                writeTerminal("incomplete", "定期任务的目标或虚拟屏已变化，未继续操作。")
                return
            }
            val targetPkg = when {
                cloned -> VirtualWechat.PKG
                scheduled != null -> scheduled
                binding!=null -> binding.pkg
                trip!=null -> trip.packageFor(goal)
                lookup!=null && lane>=0 -> SolOsAccessibilityService.resolveInstalledPackage(app,lookup.apps[lane],allowPartial=false)?.first.orEmpty()
                else -> inferTargetAppPackage(goal, requestedApp)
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
            if (requestedApp != null && targetPkg.isBlank()) {
                writeTerminal("incomplete", "未能确认指定应用。请核对应用名称和安装状态，未在原页面执行后续操作。")
                return
            }
            val qqLevel = targetPkg == VirtualQqEvidence.PKG && MobileQqLevel.intent(goal) != null
            if (qqLevel && vd == null) {
                writeTerminal("incomplete", "需要独立虚拟屏才能核对 QQ 个人等级。")
                return
            }
            val openOnly = !qqLevel && binding?.upstream.isNullOrBlank() && requestedApp?.openOnly == true &&
                (binding == null || resolveExplicitApp(requestedApp.name).equals(targetPkg, true))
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

            if (vd != null && targetPkg.isNotBlank()) {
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
                val inTarget = when {
                    targetPkg != VirtualWechat.PKG -> vd.topPackage().equals(targetPkg, true)
                    cloned -> matchesWechat(vd, true)
                    else -> vd.primaryWechatOnTop()
                }
                val conflict = claimLaunch(slot, vd, targetPkg, alreadyOpen = inTarget)
                if (conflict != null) {
                    writeTerminal(
                        status = "incomplete",
                        summary = conflict,
                        logLine = conflict,
                    )
                    return
                }
                fun ownsLaunch(markSearch: Boolean = false): Boolean = synchronized(lock) {
                    val valid = isCurrentOwner() && slot.vd === vd && slot.displayBinding?.current === vd &&
                        slot.worker === owner && !slot.humanTakeover && launchGen == slot.takeoverGeneration.get() &&
                        app.bgHelper.connected.value && vd.aliveCached
                    if (valid && markSearch) slot.displayBinding?.markAction()
                    valid
                }
                fun changedBeforeLaunch() = writeTerminal("incomplete", "启动期间屏幕或控制权已变化，未继续操作。")
                if (!ownsLaunch()) return changedBeforeLaunch()
                if (owner?.resumed != true) owner?.step("open_app")
                val launchStartMs = android.os.SystemClock.uptimeMillis()
                val launchFrames = SlotLaunchFrames(launchStartMs, inTarget, vd.frameEpoch)
                if(!qqLevel && targetPkg != VirtualWechat.PKG && !inTarget && binding==null && trip==null && lookup==null && owner?.resumed!=true) {
                    val plan=SlotLocalSteps.parse(goal)
                    val query=plan?.directQuery
                    if(plan!=null && query!=null) {
                        val intent=SolSearchLaunch.intent(app,plan.steps.first().target,targetPkg,query)
                        if (intent != null && owner?.bus?.hasPending() != true) {
                            if (!ownsLaunch(markSearch = true)) return changedBeforeLaunch()
                            if (!SolSearchLaunch.launch(vd, intent)) {
                                writeTerminal("incomplete", "未能确认搜索是否送达，已停止自动重试，请核对当前画面。")
                                return
                            }
                            launchedSearch = query
                        }
                    }
                }
                if (!ownsLaunch()) return changedBeforeLaunch()
                if (vd.isSecureProtected) return changedBeforeLaunch()
                var launched = inTarget || launchedSearch!=null || if (cloned) vd.startWechatClone() else vd.startApp(targetPkg)
                if (!launched && targetPkg == VirtualWechat.PKG) {
                    writeTerminal("incomplete", if (cloned) VirtualWechat.UNAVAILABLE else "未能核验主微信身份，已停止。")
                    return
                }
                if(!launched) {
                    // An error acknowledgement can race a successful Android launch.
                    val observed=vd.topPackage()
                    launched=observed.equals(targetPkg,true)
                    if(!BuildConfig.SOL_CODEX_MOBILE && !launched && observed.isNotBlank() && isCurrentOwner() && !slot.humanTakeover &&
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
                            if (!ownsLaunch()) return changedBeforeLaunch()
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
                // The shell has already checked the exact top window. Recheck it here before
                // blocking on a producer: static apps may not render a second frame.
                var verifiedFg = vd.topPackage().trim().takeIf { it.equals(targetPkg, true) }.orEmpty()
                val verifyDeadlineMs = android.os.SystemClock.uptimeMillis() + 4_500L
                var tick = 0
                while (verifiedFg.isBlank() && android.os.SystemClock.uptimeMillis() < verifyDeadlineMs) {
                    tick++
                    // Event-driven first-frame wait (exits immediately when the launched app renders;
                    // gives heavy cold-launching apps like Douyin Lite / Meituan / Taobao up to 4.5s on secondary VDs!)
                    val remaining = (verifyDeadlineMs - android.os.SystemClock.uptimeMillis()).coerceAtLeast(80L)
                    val waitBudget = minOf(if (tick <= 2) 180L else 240L, remaining)
                    runCatchingNonFatal {
                        vd.waitForFreshFrameResultSince(
                            actionTimestampMs = launchStartMs,
                            previousPixelHash = 0L,
                            requireVisualDelta = false,
                            timeoutMs = waitBudget,
                        )
                    }
                    if (!ownsLaunch()) return changedBeforeLaunch()
                    val observedSeq = vd.frameSequence.value
                    val curFg = vd.topPackage().trim().ifBlank {
                        SolOsAccessibilityService.foregroundPackageForDisplay(vd.displayId).trim()
                    }
                    if (curFg.equals(targetPkg, ignoreCase = true)) {
                        verifiedFg = curFg
                        vd.requestImmediateFrame()
                        break
                    }
                    val left = verifyDeadlineMs - android.os.SystemClock.uptimeMillis()
                    if (left > 0L) {
                        VirtualFrameWait(minOf(100L, left)) { android.os.SystemClock.uptimeMillis() }
                            .awaitForegroundRetry(vd.frameSequence, observedSeq)
                    }
                    if (!ownsLaunch()) return changedBeforeLaunch()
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
                if (targetPkg == VirtualWechat.PKG && !matchesWechat(vd, cloned)) {
                    writeTerminal("incomplete", VirtualWechat.UNVERIFIED)
                    return
                }
                val recorded = synchronized(lock) {
                    if (!ownsLaunch()) return@synchronized false
                    slot.appPkg = verifiedFg
                    slot.launchingPackage = ""
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                    true
                }
                if (!recorded) return changedBeforeLaunch()
                if (BuildConfig.SOL_CODEX_MOBILE) android.util.Log.i("SolScreenTiming",
                    "display=${vd.displayId} foreground_ms=${android.os.SystemClock.uptimeMillis() - launchStartMs} reused=$inTarget")
                publishSnapshot()
                onChanged?.invoke()
                if (openOnly && owner?.bus?.hasPending() != true) {
                    // Splash windows can immediately hand off to another app (e.g. an account picker).
                    // Confirm both a nonblank preview and the target foreground after launch.
                    val paintWait = VirtualFrameWait(2400L, android.os.SystemClock::uptimeMillis)
                    var ready = false
                    val line = IntArray(512)
                    do {
                        awaitNotHumanTakeover()
                        if (!isCurrentOwner()) return
                        if (!ownsLaunch()) break
                        val observedSeq = vd.frameSequence.value
                        val painted = launchFrames.ready(
                            now = android.os.SystemClock.uptimeMillis(), epoch = vd.frameEpoch,
                            frameTime = vd.lastNonBlackFrameMs,
                            active = vd.displayState.value == SolVirtualDisplay.DisplayContentState.ACTIVE,
                            protected = vd.isSecureProtected, directGpu = vd.directGpuActive.value,
                            preview = { since -> vd.withPinnedLivePreview(since) { previewHasContent(it, line) } },
                            full = { vd.withFullFrameSnapshot { previewHasContent(it, line) } },
                        )
                        if (painted && !vd.isSecureProtected) {
                            val top=vd.topPackage()
                            if(top.isNotBlank() && !top.equals(targetPkg,true)) break
                            if(top.equals(targetPkg,true)) { ready=true;break }
                        }
                        vd.requestImmediateFrame()
                        paintWait.awaitPaintRetry(
                            vd.frameSequence, observedSeq, launchFrames.splashRemaining(android.os.SystemClock.uptimeMillis()),
                        )
                    } while (paintWait.remaining() > 0L)
                    if (!ready || vd.isSecureProtected || !ownsLaunch() || owner?.bus?.hasPending() == true ||
                        (targetPkg == VirtualWechat.PKG && !matchesWechat(vd, cloned))) {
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
            }

            awaitNotHumanTakeover()
            if (!isCurrentOwner()) return

            // Never send a page action to a cached app after a window switch or disconnection.
            val effectivePkg = targetPkg.ifBlank {
                runCatchingNonFatal { vd?.topPackage().orEmpty().trim() }.getOrDefault("")
            }
            if (effectivePkg == VirtualWechat.PKG && (vd == null || !matchesWechat(vd, cloned))) {
                writeTerminal("incomplete", VirtualWechat.UNVERIFIED)
                return
            }
            if (effectivePkg.isBlank() && VirtualAppRequest.onCurrentPage(goal)) {
                writeTerminal("incomplete", "未能确认当前页面所在的应用，未执行后续操作。")
                return
            }
            if (owner?.request?.cli != null && (vd == null || effectivePkg.isBlank())) {
                writeTerminal("incomplete", "无法核对独立屏中的应用，请指定已安装应用。")
                return
            }
            if (vd != null && (effectivePkg.isNotBlank() || app.hasVirtualTaskModelApi())) {
                if (effectivePkg.isNotBlank()) {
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
            if (!ai.sol.next.BuildConfig.SOL_CODEX_MOBILE && (owner == null || (targetPkg.isBlank() && ai.sol.next.core.graph.SolMultiTaskSplitter.extractTargetAppKey(goal) == null && !goal.startsWith("打开"))) && isSearchLike && app.universalPlugins.isPluginEnabled("builtin_search")) {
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
                // Only the launch branch can verify a completed open. A foreground package
                // alone cannot establish that a pending follow-up was performed.
                val finalStatus = if (verified) "incomplete" else "idle"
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
            val issue = synchronized(lock) { slot.displayBinding?.pendingReason.takeIf { slot.job === myJob } }
            val terminal = if (issue == null) "error" else "incomplete"
            owner?.finish(terminal, issue.orEmpty())
            val errMsg = issue ?: "执行中断：${t.message.orEmpty().take(48)}"
            val updated = synchronized(lock) {
                if (slot.job === myJob && slots[slot.id] === slot) {
                    slot.lastExecutionStatus = terminal
                    slot.status = if (slot.humanTakeover) "human_takeover" else terminal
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
    private fun wechatBinding(vd: SolVirtualDisplay) =
        VirtualWechat.binding(app.bgHelper.runShellCommand(VirtualWechat.STATE + vd.displayId))

    private fun matchesWechat(vd: SolVirtualDisplay, clone: Boolean): Boolean =
        !vd.isSecureProtected && VirtualWechat.matches(wechatBinding(vd), clone)

    private fun isolatedDriver(
        slot:LiveSlot, currentSlotVd:()->SolVirtualDisplay?, awaitNotHumanTakeover:suspend ()->Unit,
        awaitConfirmationWithLeaseReleased:suspend (String,String)->Boolean,
        allowFreshObservation: Boolean = false,
    ): SolDualDisplayDriver {
        val binding = synchronized(lock) { slot.displayBinding }
        fun pending(): SolVirtualDisplay? = synchronized(lock) {
            if (!allowFreshObservation || !ownsSession(slot.worker?.request) || binding == null || slot.displayBinding !== binding ||
                slots[slot.id] !== slot || slot.job?.isActive != true || slot.humanTakeover ||
                !app.bgHelper.connected.value) null
            else binding.candidate?.takeIf { it === slot.vd && it.aliveCached && !it.isSecureProtected }
        }
        return SolDualDisplayDriver(
            context = app,
            helperHub = app.bgHelper,
            settings = app.settings,
            localVirtualScreen = null,
            onVirtualFramesSource = {},
            onVirtualStateChanged = { _, pkg ->
                if (pkg.isNotBlank()) {
                    synchronized(lock) {
                        if (slots[slot.id] === slot && slot.displayBinding === binding &&
                            binding?.current === slot.vd && slot.job?.isActive == true) {
                            slot.appPkg = pkg
                            if (pkg.equals(slot.launchingPackage, true)) slot.launchingPackage = ""
                        }
                    }
                }
            },
            onRequestConfirmation = { title, detail ->
                awaitConfirmationWithLeaseReleased(title, "虚拟屏 #${currentSlotVd()?.displayId ?: slot.index} · $detail")
            },
            onReconnectHelper = { false },
            callRuntimeProvider = { null },
            meshProvider = { app.virtualTaskMesh },
            anchorCache = app.dualDriver.sharedAnchorCache,
            credentialVault = app.dualDriver.sharedCredentialVault,
            foldableTracker = app.dualDriver.sharedFoldableTracker,
            negativeStore = app.dualDriver.sharedNegativeStore,
            pinnedVirtualDisplayProvider = { currentSlotVd() },
            isIsolatedPoolSlot = true,
            slotBeforeActionGate = {
                awaitNotHumanTakeover()
                if (slot.appPkg == VirtualWechat.PKG) {
                    val active = currentSlotVd()
                    if (active == null || !matchesWechat(active, VirtualWechat.wantsClone(slot.task)))
                        throw IllegalStateException(VirtualWechat.UNVERIFIED)
                }
                // Handback can occur while a tool is waiting for confirmation or a
                // display. Only a fresh round may act on the newly visible controls.
                if (allowFreshObservation && slot.worker?.bus?.needsReplan() == true)
                    throw IllegalStateException("任务指令或画面已变化，请重新观察。")
            },
            slotRespawnProvider = { stalledVd, reason ->
                if (binding != null && synchronized(lock) { slot.displayBinding === binding }) {
                    // Binder cleanup can outlive a failed display. It must not pin the requesting worker.
                    val replacement = scope.async(Dispatchers.IO) { respawnSlotVirtualDisplay(stalledVd, reason, binding) }
                    try {
                        val returned = withTimeoutOrNull(SlotDisplayBinding.MOVE_TIMEOUT_MS) { replacement.await(); true }
                        if (returned == null) synchronized(lock) {
                            if (slot.displayBinding === binding && binding.moving)
                                binding.interrupt(SlotDisplayBinding.MOVE_TIMEOUT)
                        }
                        pending()
                    } finally { replacement.cancel() }
                } else null
            },
            slotObservationProvider = ::pending,
            slotLaunchGuard = { display, pkg ->
                if (binding == null || synchronized(lock) { slot.displayBinding !== binding }) "原任务已变化，未启动应用。"
                else claimLaunch(slot, display, pkg)
            },
            slotAllowsWechat = { clone ->
                val request = slot.task
                !VirtualWechat.ambiguous(request) && clone == VirtualWechat.wantsClone(request)
            },
            onSlotObserved = { display, pkg ->
                synchronized(lock) { pending() === display && binding?.observe(display, pkg) == true }
            },
        )
    }

    private suspend fun driveWithCli(
        slot: LiveSlot, vd: SolVirtualDisplay, goal: String, pkg: String, cli: MobileScreenSteps,
        current: () -> SolVirtualDisplay?, bump: (String, String?) -> Unit, pause: suspend () -> Unit,
        confirm: suspend (String, String) -> Boolean, context: String = "",
    ): StepLoopOutcome = kotlinx.coroutines.coroutineScope {
        val worker = requireNotNull(slot.worker)
        val binding = requireNotNull(slot.displayBinding)
        var generation = slot.takeoverGeneration.get()
        fun ownsBinding() = slot.worker === worker && slot.displayBinding === binding && slot.vd === vd &&
            !slot.humanTakeover && slot.takeoverGeneration.get() == generation && app.bgHelper.connected.value &&
            !vd.isSecureProtected && !worker.bus.hasPending()
        fun owns() = current() === vd && ownsBinding() && vd.topPackage() == pkg && ownsBinding()
        val driver = isolatedDriver(slot, current, {
            pause()
            check(owns()) { "控制权或前台窗口发生变化，请重新观察。" }
        }, confirm)
        val qq = if (pkg == VirtualQqEvidence.PKG) MobileQqLevel.intent(goal)?.let {
            VirtualQqDriver(driver, VirtualQqEvidence(vd.displayId, it, goal), ::owns)
        } else null
        fun boundForeground() = ownsBinding() && driver.isCliForeground(vd, pkg) && ownsBinding()
        val actions = CliScreenActions(qq ?: driver, vd.displayId, pkg, ::owns, beforeAction = {
            synchronized(lock) {
                check(slot.displayBinding === binding && slot.worker === worker && slot.vd === vd &&
                    !slot.humanTakeover && slot.takeoverGeneration.get() == generation)
                binding.markAction()
            }
        }, boundForeground = if (qq == null) ::boundForeground else null)
        var pinnedJob: Job? = null
        val pinnedCli = if (cli.thread == null) {
            val ownerJob = currentCoroutineContext()[Job]
            MobilePinnedCli(cli.requestId, MobilePinnedCall.forScreen(cli)) {
                ownerJob?.isActive == true && app.bgHelper.connected.value &&
                    app.auth.account.value?.let { "${it.uid}@${it.loggedInAtMs}" } == cli.account
            }
        } else null
        // Build the local proxy while the first frame is being read. This does not submit a
        // task or touch the display. The actual process still starts only after onReady receives
        // the fresh frame and all ownership checks pass.
        val sessionWarmup = pinnedCli?.let { bound ->
            MobilePinnedSessionWarmup(this) {
                app.workbenchRuntime.embeddedRuntime.openWebSession(pinned = bound.call)
            }.also { it.start() }
        }
        var evidenceGoal = goal
        suspend fun observe() = actions.run("observe", null, "", "")
        try {
            worker.mobileGuidance?.setConsumer(cli.thread != null)
            bump("CLI 正在读取虚拟屏…", null)
            val start = android.os.SystemClock.elapsedRealtime()
            var reads = 0
            val initialGuidance = listOf(context, worker.request?.plan?.briefing.orEmpty())
                .filter { it.isNotBlank() }.joinToString("\n")
            var count = 0
            val ending = cli.serveFresh(observe = {
                reads++
                observe().also { page ->
                    android.util.Log.i("SolScreenTiming", "display=${vd.displayId} observe_ms=${android.os.SystemClock.elapsedRealtime() - start} reads=$reads " +
                        actions.timing.fields("observe", page))
                }
            }, initialGuidance = initialGuidance, onReady = { first ->
                bump(if (cli.thread == null) "正在启动任务 CLI…" else "等待 CLI 选择下一步", null)
                if (cli.thread == null) {
                    // The task card has no Web CLI turn. Bind a CLI to this one job only.
                    pinnedJob = launch {
                        try {
                            val boundCli = checkNotNull(pinnedCli)
                            checkNotNull(sessionWarmup).useSession { session ->
                                // The warmup can span a viewport refresh. The original frame
                                // may therefore be observe-only by the time the local CLI is
                                // ready. Pin the latest frame once, then require that exact
                                // token to remain valid until ProcessBuilder starts.
                                val launchFrame = checkNotNull(cli.pinnedFrame()) {
                                    "虚拟屏首帧已失效，未启动 CLI"
                                }
                                runMobilePinnedCli(app, boundCli, goal, cli.requestId, launchFrame, session,
                                    onPromptDelivered = {
                                        cli.markPromptDelivered(launchFrame)
                                        worker.mobileGuidance?.setConsumer(true)
                                        bump("等待 CLI 选择下一步", null)
                                    }) {
                                    owns() && cli.pinnedFrame() == launchFrame
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // A transport failure never authorizes a retry.
                        } finally { cli.endInput() }
                    }
                }
            }) { cmd ->
                pause()
                val gen = slot.takeoverGeneration.get()
                val update = worker.bus.consumePending()?.newlyConsumed?.joinToString("\n") { it.text }
                if (cmd.op == "abort") {
                    "" to MobileScreenSteps.End(false, "CLI 已停止，任务尚未核验。")
                } else if (gen != generation || update != null) {
                    generation = gen
                    actions.resetEvidence()
                    if (!update.isNullOrBlank()) {
                        evidenceGoal += "\n$update"
                        qq?.restrict(evidenceGoal)
                    }
                    val last = observe()
                    cmd.guidance = "指令或控制权已变化，本次动作未执行。\n${update.orEmpty()}"
                    last to null
                } else if (!owns()) {
                    "" to MobileScreenSteps.End(false, "控制权或画面已变化，未继续操作。")
                } else if (cmd.op == "finish") {
                    val proof = if (qq != null) {
                        val result = withTimeoutOrNull(4_000) { qq.finish() }
                        MobileScreenSteps.End(result?.verified == true && owns(),
                            result?.summary ?: "尚未取得 QQ 等级页核验结果。")
                    } else {
                        val result = actions.finish(evidenceGoal, cmd.text.trim())
                        if (owns()) MobileScreenSteps.End(result.verified, result.summary)
                        else MobileScreenSteps.End(false, "结束时画面或控制权已变化，结果仍需核对。")
                    }
                    "" to proof
                } else {
                    count++
                    worker.step(cmd.op)
                    bump("第 $count 步 · CLI ${cmd.op}", null)
                    val at = android.os.SystemClock.elapsedRealtime()
                    val last = actions.run(cmd.op, cmd.id, cmd.text, cmd.direction, cmd.condition, cmd.diff,
                        scanCurrent = if (cmd.op == MobileScreenSteps.SCAN_QQ) ({ cli.currentScan(cmd) }) else null)
                    android.util.Log.i("SolScreenTiming", "display=${vd.displayId} step=$count elapsed_ms=${android.os.SystemClock.elapsedRealtime() - at} " +
                        actions.timing.fields(cmd.op, last))
                    last to null
                }
            }
            val verified = ending.verified && owns()
            StepLoopOutcome(if (verified) "done" else "incomplete",
                if (ending.verified && !verified) "结束时画面或任务已变化，结果仍需核对。" else ending.summary)
        } finally {
            worker.mobileGuidance?.setConsumer(false)
            pinnedJob?.cancel()
            sessionWarmup?.cancel()
            driver.shutdownIsolatedSlot()
        }
    }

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

        val cloned = targetPkg == VirtualWechat.PKG && VirtualWechat.wantsClone(goal)
        val jobAtStart = slot.job
        val ownerAtStart = slot.worker
        val binding = synchronized(lock) { slot.displayBinding }
        fun currentSlotVd(): SolVirtualDisplay? {
            val active = synchronized(lock) {
                if (slots[slot.id] !== slot || slot.job !== jobAtStart || jobAtStart?.isActive != true ||
                    slot.worker !== ownerAtStart || !ownsSession(ownerAtStart?.request) || binding == null || slot.displayBinding !== binding ||
                    binding.current !== slot.vd || slot.humanTakeover) null else slot.vd
            }
            return active?.takeIf { it.displayId > 0 && it.isAlive() &&
                (targetPkg != VirtualWechat.PKG || matchesWechat(it, cloned)) }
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

        val scheduled = ownerAtStart?.request?.scheduledPackage
        if (scheduled != null) {
            val read = ai.sol.next.core.graph.LongScreenPlan.readOnlyPlan(goal)
                ?: return StepLoopOutcome("incomplete", "只允许定期读取已指定的应用。")
            val generation = slot.takeoverGeneration.get()
            val driver = isolatedDriver(slot, ::currentSlotVd, awaitNotHumanTakeover, awaitConfirmationWithLeaseReleased)
            return try {
                val out = app.deviceExecution.execute(read, driver, opened = scheduled, pinned = vd.displayId,
                    expectedPackage = scheduled, gate = {
                        currentSlotVd() === vd && targetPkg == scheduled && !takeoverChangedSince(generation) &&
                            !vd.isSecureProtected && app.bgHelper.connected.value && !ownerAtStart.bus.hasPending()
                    }, progress = { bump(it, null) })
                val ok = out?.verified == true && out.displayId == vd.displayId && currentSlotVd() === vd &&
                    !ownerAtStart.bus.hasPending() && !takeoverChangedSince(generation)
                StepLoopOutcome(if (ok) "done" else "incomplete", out?.reply ?: "未读取到可核验的页面。")
            } finally { driver.shutdownIsolatedSlot() }
        }
        val cli = ownerAtStart?.request?.cli
        if (cli != null && targetPkg == VirtualQqEvidence.PKG && MobileQqLevel.intent(goal) != null) {
            return driveWithCli(slot, vd, goal, targetPkg, cli, ::currentSlotVd, bump,
                awaitNotHumanTakeover, awaitConfirmationWithLeaseReleased)
        }
        if (targetPkg == VirtualQqEvidence.PKG && MobileQqLevel.intent(goal) != null) {
            if (!app.hasVirtualTaskModelApi()) return StepLoopOutcome("incomplete","核对 QQ 等级需要配置任务模型。")
            // We already launched and verified the foreground. Suppress open-only shortcuts and macro replay.
            return runFullGroundedAgentOnSlot(slot, vd, goal, targetPkg, false, null, ::currentSlotVd, bump,
                awaitNotHumanTakeover, awaitConfirmationWithLeaseReleased,
                LocalScreenAgent.Continuation(goal, 0, 1, vd.displayId, targetPkg, ""))
        }
        val bound=slot.worker?.group?.bindings?.get(goal)
        if (cli != null && bound != null && bound.upstream.isNotBlank()) {
            return driveWithCli(slot, vd, goal, targetPkg, cli, ::currentSlotVd, bump,
                awaitNotHumanTakeover, awaitConfirmationWithLeaseReleased)
        }
        if(bound!=null && bound.upstream.isNotBlank()) {
            if(!app.hasVirtualTaskModelApi()) return StepLoopOutcome("incomplete","已收到前置结果，处理关联内容需要配置模型")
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
                    slot.worker===worker && currentSlotVd()===vd && !slot.humanTakeover && worker?.bus?.hasPending()!=true
                },progress={ label -> worker?.step(label); bump(label,null) },activate={ pkg ->
                    awaitNotHumanTakeover()
                    val generation=slot.takeoverGeneration.get()
                    fun ownsDisplay()=slots[slot.id]===slot && slot.worker===worker && slot.vd===vd && vd.aliveCached &&
                        !slot.humanTakeover && slot.takeoverGeneration.get()==generation &&
                        worker?.bus?.hasPending()!=true
                    if(!ownsDisplay() || pkg == VirtualWechat.PKG || !SolDualDisplayDriver.SAFE_PACKAGE_REGEX.matches(pkg)) false
                    else {
                        val foreground=SolOsAccessibilityService.instance?.foregroundPackageOnDefaultDisplay()
                            ?.takeIf { it.isNotBlank() } ?: SolOsAccessibilityService.foregroundPkg.value
                        val siblings=synchronized(lock) { slots.values.filter { it!==slot }.mapNotNull { it.vd } }
                        val occupied=foreground.equals(pkg,true) || siblings.any { other ->
                            other.isAlive() && other.topPackage().equals(pkg,true)
                        }
                        if(occupied || !ownsDisplay()) false
                        else {
                            val already=vd.topPackage().equals(pkg,true)
                            val requestedAt=android.os.SystemClock.uptimeMillis()
                            val switched=already || vd.startApp(pkg) || vd.topPackage().equals(pkg,true)
                            var verified=if(!switched) false else kotlinx.coroutines.withTimeoutOrNull(4500L) {
                                while(ownsDisplay() && !vd.topPackage().equals(pkg,true)) delay(40L)
                                ownsDisplay() && vd.topPackage().equals(pkg,true)
                            }==true
                            if(verified && !already) verified=vd.waitForFreshFrameSince(requestedAt,0L,650L) && ownsDisplay()
                            if(verified) synchronized(lock) {
                                if(ownsDisplay()) { slot.appPkg=pkg;slot.updatedAtMs=System.currentTimeMillis() }
                                else verified=false
                            }
                            verified
                        }
                    }
                })
                StepLoopOutcome(if(result) "done" else "incomplete",travel.summary(goal))
            } finally { driver.shutdownIsolatedSlot() }
        }
        val feed=ai.sol.next.core.agent.FeedBrowse.parse(goal)
        val plan=SlotLocalSteps.parse(goal)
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
            return StepLoopOutcome(if(result.verified)"done" else "incomplete",result.reply)
        }
        var continuation:ai.sol.next.core.agent.LocalScreenAgent.Continuation?=null
        val serial = if (plan == null && bound == null && ownerAtStart?.resumed != true)
            SlotLocalSteps.sequence(goal) else null
        if (ownerAtStart?.resumed != true && (serial != null || SlotLocalSteps.eligible(plan))) {
            val generation = slot.takeoverGeneration.get()
            val user = app.auth.account.value?.uid
            val thread = app.conversations.activeThread().id
            suspend fun owns(): Boolean {
                awaitNotHumanTakeover()
                return !takeoverChangedSince(generation) && slot.worker === ownerAtStart &&
                    ownerAtStart?.bus?.hasPending() != true && app.bgHelper.connected.value &&
                    user == app.auth.account.value?.uid && thread == app.conversations.activeThread().id &&
                    !vd.isSecureProtected && currentSlotVd() === vd
            }
            val progress: (String) -> Unit = { label -> ownerAtStart?.step(label); bump(label, null) }
            val driver = isolatedDriver(slot, ::currentSlotVd, awaitNotHumanTakeover, awaitConfirmationWithLeaseReleased)
            val outcome = try {
                if (serial != null) {
                    val packages = SeriesPackages { SolOsAccessibilityService.resolveInstalledPackage(app, it, allowPartial = false)?.first }
                    SlotLocalSteps.runSeries(
                        serial, targetPkg, vd.displayId,
                        resolve = packages::preflight,
                        policy = app.settings.currentSensitivePolicy(), gate = ::owns, progress = progress,
                        activate = { name, expected ->
                            if (driver.currentForegroundPackage() != expected && owns()) driver.openApp(name)
                            owns() && driver.currentForegroundPackage() == expected
                        },
                        execute = { part, pkg, step ->
                            app.deviceExecution.execute(part, driver, opened = pkg, pinned = vd.displayId,
                                gate = ::owns, expectedPackage = pkg, seriesPackages = packages, progress = step)
                        },
                    )
                } else {
                    app.deviceExecution.execute(checkNotNull(plan), driver, targetPkg.takeIf { it.isNotBlank() },
                        vd.displayId, ::owns, progress = progress)
                }
            } finally { driver.shutdownIsolatedSlot() }
            if (outcome != null) {
                if (outcome.verified || (cli == null && !app.hasVirtualTaskModelApi()))
                    return StepLoopOutcome(if (outcome.verified) "done" else "incomplete", outcome.reply)
                val steps = serial?.flatMap { it.steps } ?: checkNotNull(plan).steps
                continuation = LocalScreenAgent.continuation(steps, outcome)
                if (continuation == null || !owns()) return StepLoopOutcome("incomplete", outcome.reply)
                bump(continuation.instruction(), null)
            } else if (!owns()) {
                return StepLoopOutcome("incomplete", "任务或画面已变化，未继续操作。")
            }
        }
        // Never turn a fragment of an unparsed goal into a text entry or a completion.
        val searchKeyword=SlotLocalSteps.searchOnly(plan)
        if(ownerAtStart?.resumed != true && continuation==null && !searchKeyword.isNullOrBlank() && targetPkg.isNotBlank()) {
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
                if(launchedSearch!=null && (initial==null || initial.displayId!=vd.displayId || initial.pkg!=targetPkg))
                    return StepLoopOutcome("incomplete","搜索已发出，尚未核对原屏幕上的结果。")
                if(initial!=null && initial.displayId==vd.displayId && initial.pkg==targetPkg) {
                    val result=ai.sol.next.core.agent.VerifiedSearch.run(initial,searchKeyword,driver,gate={owns()},
                        directRequested=launchedSearch==searchKeyword,
                        learning=app.deviceExecution.learnedContext(targetPkg),
                        enter={owns() && vd.topPackage()==targetPkg && owns() && vd.injectKey(KeyEvent.KEYCODE_ENTER)})
                    if(!owns())return StepLoopOutcome("incomplete","任务已变更，搜索结果待核对。")
                    if(result.started && result.evidence==null) {
                        if((cli == null && !app.hasVirtualTaskModelApi()) || result.dispatchUncertain)
                            return StepLoopOutcome("incomplete",result.reason)
                        continuation=ai.sol.next.core.agent.LocalScreenAgent.Continuation(
                            "在当前应用内搜索$searchKeyword",0,1,initial.displayId,initial.pkg,"")
                        bump("继续核对当前搜索框和结果…", null)
                    }
                    if(result.evidence!=null) {
                        return StepLoopOutcome("done","搜索结果 · "+
                            ai.sol.next.core.privacy.SolPrivacyRedactor.redactStrict(result.evidence.orEmpty()).take(600))
                    }
                }
            } finally { driver.shutdownIsolatedSlot() }
        }
        // Deterministic operations above require no inference. Only the calling CLI
        // may make further decisions. A failure never starts a second model loop.
        if (cli != null) return driveWithCli(slot,vd,goal,continuation?.packageName ?: targetPkg,cli,
            ::currentSlotVd,bump,awaitNotHumanTakeover,awaitConfirmationWithLeaseReleased,
            continuation?.instruction() ?: if (launchedSearch != null)
                "搜索已经提交，请核对当前页面，勿重发。" else "")
        if(!app.hasVirtualTaskModelApi())return if(searchKeyword!=null)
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
            targetPkg = continuation?.packageName ?: targetPkg,
            continuation = continuation,
            didDeterministicSearch = launchedSearch != null,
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
        continuation: ai.sol.next.core.agent.LocalScreenAgent.Continuation?=null,
    ): StepLoopOutcome {
        fun liveDisplayId(): Int = (currentSlotVd() ?: initialVd).displayId
        val job = kotlin.coroutines.coroutineContext[Job]
        val (worker, binding) = synchronized(lock) {
            if (slot.job !== job || slots[slot.id] !== slot) throw CancellationException("Screen task replaced")
            slot.worker to slot.displayBinding?.also {
                if (continuation != null || didDeterministicSearch) it.markAction()
            }
        }
        val slotDriver=isolatedDriver(slot,currentSlotVd,awaitNotHumanTakeover,awaitConfirmationWithLeaseReleased,
            allowFreshObservation = true)
        val qqGeneration = slot.takeoverGeneration.get()
        fun ownsQq() = currentSlotVd() === initialVd && app.bgHelper.connected.value &&
            slot.takeoverGeneration.get() == qqGeneration && !initialVd.isSecureProtected &&
            worker?.bus?.hasPending() != true && initialVd.topPackage() == VirtualQqEvidence.PKG
        val qqDriver = if (targetPkg == VirtualQqEvidence.PKG) MobileQqLevel.intent(goal)?.let {
            VirtualQqDriver(slotDriver, VirtualQqEvidence(initialVd.displayId, it, goal), ::ownsQq)
        } else null
        val slotAgent = app.createGroundedAgentForOs(
            rawOs = qqDriver ?: slotDriver,
            isolatedDisplay = true,
            taskMesh = app.virtualTaskMesh,
            taskEffort = worker?.request?.effort ?: app.settings.deepseekEffort.value,
            onAskUserOverride = { question, options, allowFreeText, needManualAction ->
                // Slot-scoped interactive prompt: cancelling or stopping this slot NEVER calls app.session.stopCurrent() on Main!
                bump("💬 等待你的回复：${question.take(40)}", "💬 [${slot.title}] ${question.take(64)}")
                val reply = waitingForUser(slot, job) {
                    ai.sol.next.interaction.SolTaskInteractionHub.awaitUserReply(
                        context = app,
                        turnId = "slot_${slot.id}",
                        taskTitle = "${slot.title} · ${goal.take(24)}",
                        question = "[${slot.title}] $question",
                        options = options,
                        allowFreeText = allowFreeText,
                        needManualAction = needManualAction,
                        isAppInForeground = { app.session.appInForeground.value },
                    )
                }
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
            if (qqDriver != null) {
                appendLine(CliScreenPlan.forDispatch(goal,worker?.request?.plan)?.briefing.orEmpty())
                appendLine("仅按当前控件编号逐次点击，使用 ui_scroll 翻页。最后停在等级页，保留任务总数、进度及结果供复核。")
            }
            if (worker != null) {
                appendLine("只完成当前子任务。查询需提供来源、适用条件和可复查的结果，标明缺失项。仅提交搜索不等于已查到。询价默认只读，向他人发消息或下单需用户单独确认。用 task_note 记录已核验进展。")
                appendLine("多步任务先确定每项完成条件，沿用已核验结果。若同一操作未生效，先读最新页面，再选不同入口或定位方式。遇到提交结果不明先查记录，禁止重发。结束前逐项对照页面证据，明确尚缺的内容。")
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
            worker?.mobileGuidance?.setConsumer(true)
            bump("正在核对当前页面和任务目标…", "正在读取虚拟屏 #${slot.index}")
            slotAgent.execute(
                continuation = continuation,
                userIntent = continuation?.remaining ?: goal,
                history = emptyList(),
                imageBase64Png = null,
                imageMime = "image/jpeg",
                modelAlias = SolMeshClient.DEFAULT_MODEL,
                steerBus = steerBus,
                taskGoal = goal,
                asyncBlueprintProvider = if (qqDriver != null) null else worker?.request?.plan?.let { plan -> { plan.briefing } },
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
                        // Never authorize a new display to replay a previous non-read-only tool.
                        if (ev.name !in setOf("ui_read", "ui_inspect", "ui_find", "ui_dump", "read_screen")) {
                            synchronized(lock) { binding?.markAction() }
                        }
                        stepCounter++
                        worker?.step(ev.name)
                        val argSnippet = if (qqDriver != null) "" else ev.args.take(32).trim()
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
                        val firstLine = if (qqDriver != null) "" else ev.output.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim().take(48)
                        if (firstLine.isNotBlank()) {
                            lastUsefulProgress = firstLine
                            bump(firstLine, "· $firstLine")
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
                        worker?.mobileGuidance?.setConsumer(false)
                        completedText = continuation?.report(ev.finalText.trim()) ?: ev.finalText.trim()
                        completedVerified = ev.verified
                    }
                    is ai.sol.next.core.graph.CognitiveEvent.Failed -> {
                        worker?.mobileGuidance?.setConsumer(false)
                        terminalFailure = SolMeshClient.friendlyErrorMessage(ev.message)
                    }
                    else -> Unit
                }
            }
            if (qqDriver != null && completedText.isNotBlank()) {
                val proof = if (completedVerified && terminalFailure.isBlank() && !steerBus.hasPending()) {
                    withTimeoutOrNull(4_000L) { qqDriver.finish() }
                } else null
                completedVerified = proof?.verified == true && ownsQq()
                completedText = when {
                    !completedVerified -> proof?.summary?.takeUnless { proof.verified }
                        ?: "未能核对 QQ 等级任务。请检查当前画面、登录和控制权。"
                    else -> requireNotNull(proof).summary
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (qqDriver != null) {
                completedVerified = false
                completedText = "未能取得当前 QQ 等级页的核验结果，请检查画面。"
            }
            terminalFailure = t.message?.take(80).orEmpty().ifBlank { "执行过程发生异常" }
        } finally {
            worker?.mobileGuidance?.setConsumer(false)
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
            if (targetPkg == VirtualWechat.PKG) {
                return active?.takeIf { it === vd && it.isAlive() && matchesWechat(it, VirtualWechat.wantsClone(goal)) }
            }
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
            app.virtualTaskMesh.isNativeVisionSupported(SolMeshClient.DEFAULT_MODEL)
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
            val configuredEffort = app.settings.deepseekEffort.value.trim().lowercase()
            val safeSlotEffort = if (configuredEffort in setOf("none", "off", "0", "disabled", "minimal")) "none" else "low"
            val rawResp = runCatchingNonFatal {
                withTimeout(45_000L) {
                    app.virtualTaskMesh.chatDirect(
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
                        maxTokens = 2_048,
                        reasoningEffort = safeSlotEffort,
                    )
                }
            }.onFailure { err ->
                if (err is TimeoutCancellationException || err is java.io.IOException) {
                    runCatching { app.virtualTaskMesh.evictIdleConnections() }
                }
            }.getOrNull()?.text.orEmpty()
            val resp = ai.sol.next.core.net.SolUniversalModelAdapter.stripThinkingTags(rawResp).trim()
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
                    val cloned = targetPkg == VirtualWechat.PKG && VirtualWechat.wantsClone(goal)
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
                    if ((cloned && wantPkg != VirtualWechat.PKG) ||
                        (wantPkg == VirtualWechat.PKG && targetPkg != VirtualWechat.PKG)) {
                        return StepLoopOutcome("incomplete", VirtualWechat.UNVERIFIED)
                    }
                    val ok = when {
                        wantPkg != VirtualWechat.PKG -> curVd.startApp(wantPkg)
                        !matchesWechat(curVd, cloned) -> return StepLoopOutcome("incomplete", VirtualWechat.UNVERIFIED)
                        cloned -> curVd.startWechatClone()
                        else -> curVd.primaryWechatOnTop()
                    }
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
                // Frame differences only detect a stall. They cannot teach a successful navigation;
                // the structured Grounded and VerifiedSearch paths supply observed transitions.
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
        if (scope.coroutineContext[Job]?.isActive != true || !app.bgHelper.connected.value) return null
        val lowMemory = runCatching {
            val info = android.app.ActivityManager.MemoryInfo()
            app.getSystemService(android.app.ActivityManager::class.java)?.getMemoryInfo(info)
            info.lowMemory
        }.getOrDefault(false)
        if (lowMemory) return null
        var unowned: SolVirtualDisplay? = null
        return runCatching {
            val shell = app.bgHelper.currentShell() ?: return null
            val dm = app.getSystemService(DisplayManager::class.java)
            val (optW, optH, optDpi) = resolveDevicePortraitDisplaySpec()
            SolVirtualDisplay(
                shell = shell,
                bufferWidth = optW,
                bufferHeight = optH,
                dpi = optDpi,
                displayManager = dm,
                maxImages = POOL_IMAGE_READER_MAX_IMAGES,
                calibration=app.touchCalibration,
            ).also { created ->
                unowned = created
                check(scope.coroutineContext[Job]?.isActive == true && app.bgHelper.connected.value)
                SolOsAccessibilityService.registerVirtualDisplayGeometry(created.displayId, created.width, created.height)
                created.onDisplayRecoveryNeeded = {
                    scope.launch {
                        respawnSlotVirtualDisplay(created, "slot_surface_watchdog")
                    }
                }
            }
        }.onFailure { unowned?.let { vd -> runCatching { vd.destroy() } } }.getOrNull()
    }

    /** Move only the actual source display's tasks. The shell's optional package hint can
     * otherwise locate a sibling's task by name, or relaunch an app whose outcome is unknown. */
    private suspend fun respawnSlotVirtualDisplay(
        stalledVd: SolVirtualDisplay, reason: String,
        expected: SlotDisplayBinding<SolVirtualDisplay>? = null,
    ): SolVirtualDisplay? {
        val slot: LiveSlot
        val binding: SlotDisplayBinding<SolVirtualDisplay>?
        val epoch: Long
        synchronized(lock) {
            slot = slots.values.firstOrNull { it.vd === stalledVd } ?: return null
            if (slot.humanTakeover || slot.pendingQuestions > 0 ||
                stalledVd.displayId <= 0 || stalledVd.isSecureProtected) return null
            binding = slot.displayBinding.takeIf { slot.job?.isActive == true }
            if (binding == null) return null
            if (expected != null && expected !== binding) return null
            if (!respawnInFlight.add(slot.id)) return null
            if (binding != null && !binding.begin(stalledVd)) {
                respawnInFlight.remove(slot.id)
                return null
            }
            epoch = slot.controlEpoch
        }
        fun ownsSource() = synchronized(lock) {
            slots[slot.id] === slot && slot.vd === stalledVd && slot.controlEpoch == epoch &&
                !slot.humanTakeover && slot.pendingQuestions == 0 && !stalledVd.isSecureProtected &&
                app.bgHelper.connected.value && ownsSession(slot.worker?.request) &&
                (binding == null || (slot.displayBinding === binding && binding.moving && slot.job?.isActive == true))
        }
        var detached: SolVirtualDisplay? = null
        var installed = false
        var failure = SlotDisplayBinding.FAILED
        try {
            val now = android.os.SystemClock.uptimeMillis()
            val allowed = synchronized(respawnRateLock) {
                val q = respawnTimestampsBySlot.getOrPut(slot.id) { ArrayDeque(4) }
                while (q.isNotEmpty() && now - q.first() > 60_000L) q.removeFirst()
                (q.size < MAX_SLOT_RESPAWNS_PER_MIN).also { if (it) q.addLast(now) }
            }
            if (!allowed) {
                failure = "虚拟屏连续重建失败，请先检查该屏和助手连接。"
                return null
            }
            if (!ownsSource()) return null
            val originalPkg = stalledVd.topPackage().trim()
            if (originalPkg.isEmpty() || foregroundOnPhone(originalPkg)) return null
            val freshVd = tryCreateShellVirtualDisplay() ?: return null
            detached = freshVd
            if (freshVd.displayId <= 0 || freshVd.displayId == stalledVd.displayId ||
                !freshVd.isAlive() || !ownsSource()) return null
            // Finish publishing or releasing a moved display even if the requesting agent stops.
            return kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                if (!ownsSource() || stalledVd.topPackage().trim() != originalPkg ||
                    foregroundOnPhone(originalPkg)) return@withContext null
                val started = android.os.SystemClock.uptimeMillis()
                val evacuated = stalledVd.isAlive() && ownsSource() && app.bgHelper.runShellCommand(
                    "__sol_display_evacuate__:${stalledVd.displayId}:${freshVd.displayId}"
                )?.first == 0
                var top = freshVd.topPackage().trim()
                if (evacuated) {
                    for (attempt in 0 until 4) {
                        if (top.isNotEmpty() && top == originalPkg) break
                        delay(100L)
                        top = freshVd.topPackage().trim()
                    }
                }
                if (top.isEmpty() && stalledVd.isAlive() &&
                    (!evacuated || stalledVd.topPackage().isNotBlank())) return@withContext null
                val frame = evacuated && top == originalPkg && top.isNotBlank() &&
                    freshVd.waitForFreshFrameSince(started, 0L, 900L)
                val foreground = freshVd.topPackage().trim()
                val verified = freshVd.isAlive() && SlotDisplayBinding.verified(
                    stalledVd.displayId, freshVd.displayId, evacuated, originalPkg,
                    foreground, frame, freshVd.isSecureProtected,
                )
                val preview = stalledVd.attachedDirectSurfaceSnapshot()
                val confirmed = synchronized(lock) {
                    if (slots[slot.id] !== slot || slot.vd !== stalledVd) return@withContext null
                    val intact = ownsSource() && verified
                    registerClosingVd(slot.id, stalledVd)
                    slot.vd = freshVd
                    installed = true
                    slot.controlEpoch++
                    slot.appPkg = foreground
                    if (intact) binding?.moved(freshVd, foreground) else binding?.interrupt(failure)
                    val hint = when {
                        !intact -> failure
                        binding?.failure != null -> SlotDisplayBinding.RECHECK
                        binding != null -> "虚拟屏已重建，等待重新读取当前画面"
                        else -> "已恢复独立虚拟屏 #${freshVd.displayId}"
                    }
                    slot.lastStep = hint
                    slot.appendLog(hint)
                    attachFrameCollectorLocked(slot, freshVd)
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                    intact && binding?.failure == null
                }
                try {
                    if (preview != null) runCatching {
                        stalledVd.detachDirectSurface(surface = preview.first, releaseSurfaceAfterDetach = false)
                    }
                    SolOsAccessibilityService.clearDisplayState(stalledVd.displayId)
                    SolGameRuntimeClassifier.clearDisplay(stalledVd.displayId)
                    app.dualDriver.syncDisplayGameVetoAsync(stalledVd.displayId, false)
                } finally {
                    runCatching { stalledVd.destroy() }
                    unregisterClosingVd(slot.id, stalledVd)
                }
                freshVd.requestImmediateFrame()
                publishSnapshot()
                syncCaptureThrottling()
                freshVd.takeIf { confirmed }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            android.util.Log.e(TAG, "Slot respawn failed (reason=$reason)", t)
            return null
        } finally {
            val report = synchronized(lock) {
                respawnInFlight.remove(slot.id)
                if (binding?.moving == true) binding.interrupt(failure)
                if (installed || slots[slot.id] !== slot || slot.vd !== stalledVd || slot.controlEpoch != epoch) false
                else {
                    slot.lastStep = failure
                    slot.appendLog(failure)
                    slot.nextFrameVersion()
                    slot.updatedAtMs = System.currentTimeMillis()
                    true
                }
            }
            if (report) publishSnapshot()
            if (!installed) detached?.let { runCatching { it.destroy() } }
        }
    }

    private fun resolveExplicitApp(name: String): String {
        if (name.isBlank()) return ""
        if (name.equals("qq",true) || name == "扣扣" || name.equals("ＱＱ",true))
            return VirtualQqEvidence.PKG.takeIf { app.packageManager.getLaunchIntentForPackage(it) != null }.orEmpty()
        SolOsAccessibilityService.resolveInstalledPackage(app, name, allowPartial = false)?.let { return it.first }
        for ((aliases, pkg) in DIRECT_APP_PKG_MAP) {
            if (aliases.any { it.equals(name, true) } && app.packageManager.getLaunchIntentForPackage(pkg) != null)
                return pkg
        }
        val label = CANDIDATE_APP_NAMES.firstOrNull { it.first.equals(name, true) }?.second ?: return ""
        return SolOsAccessibilityService.resolveInstalledPackage(app, label, allowPartial = false)?.first.orEmpty()
    }

    private fun inferTargetAppPackage(
        goal: String,
        requested: VirtualAppRequest? = VirtualAppRequest.parse(goal, KNOWN_APP_ALIAS_PREFIXES),
    ): String {
        if (VirtualWechat.wantsClone(goal)) return ""
        if (requested != null) return resolveExplicitApp(requested.name)
        if (VirtualAppRequest.onCurrentPage(goal)) return ""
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
        if (pipPreview?.id == slotId) pipPreview = null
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
            s.vd?.let { oldVd ->
                // Keep vd reachable via closingVdsBySlot until destroy() completes so TextureView.onSurfaceTextureDestroyed
                // routes surface/SurfaceTexture release onto glThread instead of releasing synchronously mid-blit!
                registerClosingVd(slotId, oldVd)
                SolOsAccessibilityService.clearDisplayState(oldVd.displayId)
                SolGameRuntimeClassifier.clearDisplay(oldVd.displayId)
                app.dualDriver.syncDisplayGameVetoAsync(oldVd.displayId, false)
            }
        }
        s?.conversation?.clear()
        s?.chatFrames?.clear()
        return s?.vd.also { s?.vd = null }
    }

    private fun publishSnapshot(forceVisible: Boolean? = null) {
        synchronized(lock) {
            val list = order.mapNotNull { slots[it]?.toView() }
            val vis = forceVisible ?: _snapshot.value.visible
            val nextSnap = PoolSnapshot(
                visible = vis && list.isNotEmpty(),
                activeCount = list.count { it.status == "running" || it.humanTakeover },
                slots = list,
                focusedSlotId = requestedFocusSlotId?.takeIf { fid -> list.any { it.id == fid } },
            )
            activeScreenCount.value = nextSnap.activeCount
            _snapshot.value = nextSnap
        }
    }

    companion object {
        private const val TAG = "SolMultiVScreen"
        const val MAX_SLOTS = 4

        internal fun nextIndex(occupied: Int, lastIssued: Int, expected: Int? = null): Int? {
            if (occupied >= MAX_SLOTS || lastIssued == Int.MAX_VALUE) return null
            return (lastIssued + 1).takeIf { expected == null || expected == it }
        }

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
        private val everHostedPackages = ConcurrentHashMap.newKeySet<String>()

        /** Records that [pkg] was hosted on a VirtualDisplay so Display-0 return bounds healing stays O(1). */
        internal fun recordHostedPackage(pkg: String) {
            val clean = pkg.trim()
            if (clean.isNotEmpty() && clean != "com.android.systemui") {
                if (everHostedPackages.size > 64) everHostedPackages.clear()
                everHostedPackages.add(clean)
            }
        }

        /** Lock-free O(1) check used on Display-0 foreground transitions to auto-heal ColorOS clipped bounds. */
        internal fun hasRecentlyHostedPackage(pkg: String): Boolean {
            if (pkg.isBlank()) return false
            return everHostedPackages.contains(pkg.trim())
        }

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
            listOf("qq浏览器", "qq瀏覽器") to "com.tencent.mtt",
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
            if (clean.length < 8 || ai.sol.next.core.graph.ScreenChoice.standbyCount(clean) != null ||
                ai.sol.next.core.graph.ScreenChoice.singleOnly(clean) ||
                ai.sol.next.core.graph.UnifiedInput.explanation(clean)) return null
            val low = clean.lowercase()

            val explicitMulti = EXPLICIT_MULTI_VSCREEN_RE.containsMatchIn(low)
            if (!explicitMulti && SEQUENTIAL_DEPENDENCY_RE.containsMatchIn(clean)) return null
            if (!explicitMulti && !NATURAL_PARALLEL_CUE_RE.containsMatchIn(clean)) return null
            if (!explicitMulti && !shellConnected) return null
            val launches = ai.sol.next.core.graph.SolMultiTaskSplitter.concurrentLaunches(clean)
            if (launches.isNotEmpty()) return launches

            val stripped = clean
                .replace(Regex("""^(?:帮我|请)?(?:同时|顺便|分别)?(?:(?:打开|开|启动|显示)?(?:[两二2三3四4多]个)?(?:并行)?虚拟屏)?[，,：:\s]*"""), "")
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
                // Never pad a missing task with an invented app, search, or phantom worker.
                return null
            }

            // Coalesce subtasks targeting the SAME package so Android singleTask never thrashes across sibling VDs!
            val groupedByPkg = LinkedHashMap<String, MutableList<String>>()
            var anonIdx = 0
            for (part in rawParts) {
                val key = inferStaticAppKeyForCoalescing(part) ?: "anon_${anonIdx++}"
                groupedByPkg.getOrPut(key) { mutableListOf() }.add(part)
            }
            // Only runParallelBatch limits *active* displays. Every queued goal belongs in the report.
            val independentSubtasks = groupedByPkg.values.map { it.joinToString("，并且") }

            if (!explicitMulti && independentSubtasks.size < 2) return null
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

            fun addressKind(prefix: String): SlotAddress = when {
                Regex("""^(?:on\s+|in\s+|use\s+)?(?:(?:android\s+)?display|屏\s*ID)""",
                    RegexOption.IGNORE_CASE).containsMatchIn(prefix) -> SlotAddress.DISPLAY
                prefix.contains("号屏") -> SlotAddress.LEGACY_NUMBER
                else -> SlotAddress.INDEX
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
                    // Only the address may designate a screen. "打开两个虚拟屏，…" names a count.
                    val address = clean.dropLast(tail.length)
                    val hasExplicitScreenWord = address.contains("屏") || verb in setOf("接管", "人工接管", "交回", "拉回", "移回主屏", "聚焦")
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
                        return DirectedSlotCommand(num, kind, body, addressKind(address))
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
                    """^(?:on\s+|in\s+|use\s+)?(?:virtual\s*screen|screen|(?:android\s+)?display|屏\s*ID)\s*#?(\d{1,3})\s*[:,]?\s+(.+)$""",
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
                return DirectedSlotCommand(num, kind, normalizedBody, addressKind(clean.dropLast(body.length)))
            }
            return null
        }
    }
}
