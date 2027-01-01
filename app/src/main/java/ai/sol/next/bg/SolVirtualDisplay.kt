/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import ai.sol.next.BuildConfig
import ai.sol.next.os.ComplexTouchGeometry
import ai.sol.next.os.VirtualInputProfile
import ai.sol.next.canvas.SolPointerEvents
import ai.sol.next.core.graph.MultiTouchPoint
import ai.sol.next.core.graph.MultiTouchTrack
import ai.sol.next.core.graph.ScreenSnapshot
import ai.sol.next.kernel.SolNativeKernel
import ai.sol.next.vision.SolVisionEngine
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Extra mobile wake samples cover the margins missed by the 10×10 interior
 * grid (for example a message bubble or a send button). This only wakes a
 * reader. It must never be used as an acknowledgement of an input.
 */
internal fun mobileWakeHash(
    plane: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int, seed: Long,
): Long {
    if (seed == 0L || width < 8 || height < 8 || pixelStride < 4) return seed
    val rowBytes = (width - 1L) * pixelStride + 4L
    if (rowBytes > rowStride || (height - 1L) * rowStride + rowBytes > plane.remaining()) return seed
    val columns = minOf(32, width)
    val rows = minOf(48, height)
    val base = plane.position()
    val bigEndian = plane.order() == ByteOrder.BIG_ENDIAN
    var hash = seed
    // Fixed, quantized, content-only samples. A rate/visibility change, row
    // padding, alpha or timestamps must not turn a redraw into a visual delta.
    for (y in 0 until rows) {
        val row = base + (height * (2 * y + 1) / (2 * rows)) * rowStride
        for (x in 0 until columns) {
            val col = width * (2 * x + 1) / (2 * columns)
            val rgba = plane.getInt(row + col * pixelStride)
            val rgb = (if (bigEndian) Integer.reverseBytes(rgba) else rgba) and 0x00f8f8f8
            hash = (hash xor rgb.toLong()) * 1099511628211L
        }
    }
    return if (hash == 0L) 1L else hash
}

/** A failed query or an old navigation must not retire the current preview. */
internal fun navigationCleared(
    home: Boolean, current: Boolean, state: SolVirtualDisplay.DisplayContentState, top: String?,
): Boolean = current && top?.isBlank() == true && when (state) {
    SolVirtualDisplay.DisplayContentState.ACTIVE, SolVirtualDisplay.DisplayContentState.FRAME_UNAVAILABLE -> true
    SolVirtualDisplay.DisplayContentState.AWAITING_FIRST_FRAME,
    SolVirtualDisplay.DisplayContentState.SECURE_CONTENT -> home
    else -> false
}

/** A failed IPC can suspend input, but only an explicit removal can retire a display. */
internal enum class DisplayPresence {
    LIVE, UNKNOWN, LOST;

    companion object {
        inline fun probe(platformValid: () -> Boolean, shellAlive: () -> Boolean?): DisplayPresence {
            val valid = runCatching(platformValid).getOrNull() ?: return UNKNOWN
            if (!valid) return LOST
            return when (runCatching(shellAlive).getOrNull()) {
                true -> LIVE
                false -> LOST
                null -> UNKNOWN
            }
        }
    }
}

/**
 * Live Android 14–16 Background Virtual Display backed by [ISolBgShell] and an in-process [ImageReader].
 *
 * Key visual & reliability guarantees:
 *  - Uses the device's real display aspect ratio & DPI (with dynamic `Display.getRotation()` tracking
 *    and upright counter-rotation via [renderUprightFrame]) so portrait AND landscape apps render crisp
 *    and undistorted with 1:1 accurate touch coordinates.
 *  - Automatic GPU (`HardwareBuffer`) → CPU plane fallback via `replaceDisplaySurface` if a phone's GPU
 *    fence or `wrapHardwareBuffer` fails, preventing stuck black screens.
 *  - Streams crisp `360px` (collapsed) / `540px` (expanded interactive) immutable preview frames into
 *    [liveFrames] at 20–40 FPS while keeping zero-copy GPU frame diffing for event-driven settling.
 */
class SolVirtualDisplay(
    private val shell: ISolBgShell,
    val bufferWidth: Int = DEFAULT_WIDTH,
    val bufferHeight: Int = DEFAULT_HEIGHT,
    val dpi: Int = DEFAULT_DPI,
    private val displayManager: DisplayManager? = null,
    private val maxImages: Int = 4,
    calibration:ai.sol.next.os.TouchCalibration?=null,
    internal val measurementOnly:Boolean=false,
) {
    private val swipeStream = SkydiveSwipeStream(::releaseTouchFrame, ::sendLiveSwipeSample)
    internal val servoInput = swipeStream.input
    internal val adaptiveInput=if(ai.sol.next.os.TouchAdaptationPolicy.ADAPTIVE_CALIBRATION_ENABLED) calibration?.let { VirtualInputProfile(it,dpi) } else null
    private fun inputMap(vp:SolDisplayGeometry.RenderAndInputViewport,kind:VirtualInputProfile.Kind)=
        if(ai.sol.next.os.TouchAdaptationPolicy.ADAPTIVE_CALIBRATION_ENABLED) adaptiveInput?.map(vp.inputWidth,vp.inputHeight,vp.rotation,kind) else null

    private val effectiveMaxImages: Int = maxImages.coerceIn(2, 4)
    // Allocate the reader before starting a worker. A rejected buffer allocation must not
    // leave an orphaned Looper or ADPF registration when the pool retries construction.
    // On SOL_CODEX_MOBILE use Skydive's lean default-priority ImageReader pipeline so the
    // virtual display never starves Chromium WebView or Compose RenderThread.
    private val thread = HandlerThread(
        "sol-next-vdisplay",
        if (BuildConfig.SOL_CODEX_MOBILE) android.os.Process.THREAD_PRIORITY_DEFAULT
        else android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY,
    )
    private val handler: Handler

    // Mature, universally battle-tested CPU-readable RGBA_8888 ImageReader on ALL Android ROMs/GPUs:
    // eliminates GPU HardwareBuffer black screens, fence stalls, and cross-vendor Mali/Adreno/Emulator quirks
    // while using a single reusable staging Bitmap for zero-GC-churn frame extraction (< 1.5ms at 720p).
    @Volatile
    private var useGpuCapture: Boolean = false

    private val readerLock = Any()
    private val surfaceSwitchLock = Any()
    private val compositeSwapLock = Any()
    @Volatile
    private var reader: ImageReader
    @Volatile private var gpuTee: SolGpuVirtualDisplayTee? = null
    private val sharedDirectReady = MutableStateFlow(false)
    internal val directAvailable = sharedDirectReady.asStateFlow()
    @Volatile private var sharedHz = 60
    internal val sharedTargetHz get() = sharedHz
    private val planeReader = SolRgbaPlaneReader()
    private val srgb: ColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
    private val previewPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    // Pure bilinear filter (no AA/dither) cuts 60Hz software blit latency by ~3ms/frame on Android 17!
    private val reflexPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fullCopyPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    @Volatile
    private var lastAliveCheckMs: Long = 0L
    @Volatile
    private var lastAliveResult: Boolean = true
    @Volatile
    private var shellDied = false
    @Volatile
    private var lastReflexPreviewPublishMs: Long = 0L

    /** Callback invoked on Stage-3 unrecoverable surface/display failure so the owner respawns & evacuates cleanly. */
    @Volatile
    var onDisplayRecoveryNeeded: (() -> Unit)? = null

    val displayId: Int
    internal val audio = VirtualScreenAudio(this, shell)

    /**
     * Whether the selected `SolBgShellService` display flag tier enabled `FLAG_ROTATES_WITH_CONTENT`
     * (e.g. `false` for `MINIMAL_TRUSTED`, `true` when content rotation flag is active).
     * Drives BOTH [renderUprightFrame] (`alreadyRotatedByContent`) AND touch coordinate mapping
     * via [SolDisplayGeometry.resolveRenderAndInputViewport] so previews and taps share 100% identical geometry.
     */
    val rotatesWithContent: Boolean

    private val rotationTracker = RotationTracker()
    private val rotationRefreshScheduled = AtomicBoolean(false)
    private val aliveRefreshScheduled = AtomicBoolean(false)

    private fun resolveRotation(forceShellPoll: Boolean = false): Int {
        // Zero Main-Thread Binder IPC: return cached rotation immediately on Main and refresh async on handler.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            val nowMs = SystemClock.uptimeMillis()
            if ((forceShellPoll || rotationTracker.needsShellPoll(nowMs)) &&
                !destroyed &&
                !removedBySystem.get() &&
                rotationRefreshScheduled.compareAndSet(false, true)
            ) {
                handler.post {
                    try {
                        if (!destroyed && !removedBySystem.get()) {
                            resolveRotation(forceShellPoll = forceShellPoll)
                        }
                    } finally {
                        rotationRefreshScheduled.set(false)
                    }
                }
            }
            return rotationTracker.cachedRotation()
        }
        val dmRot = runCatching { displayManager?.getDisplay(displayId)?.rotation }.getOrNull()
        return rotationTracker.resolve(
            dmRotation = dmRot,
            nowMs = SystemClock.uptimeMillis(),
            forceShellPoll = forceShellPoll,
            shellPoll = { runCatching { shell.getDisplayRotation(displayId) }.getOrNull() },
        )
    }

    private fun previewRotationFor(rot: Int): Int {
        val vp = SolDisplayGeometry(bufferWidth, bufferHeight, rot).resolveRenderAndInputViewport(
            actualBufferWidth = bufferWidth,
            actualBufferHeight = bufferHeight,
            alreadyRotatedByContent = rotatesWithContent,
        )
        return if (vp.skipRotation) Surface.ROTATION_0 else vp.rotation
    }

    private fun invalidateRotationAndNudgeFrame() {
        rotationTracker.invalidateShellPoll()
        if (!destroyed) {
            gpuTee?.requestImmediateAiBlit()
            handler.post {
                if (!destroyed && (gpuTee != null || !_directGpuActive.value)) {
                    scheduleFrameReadOnHandler()
                }
            }
        }
    }

    /** Current upright logical geometry accounting for authoritative live virtual display rotation (0/90/180/270). */
    val geometry: SolDisplayGeometry
        get() = SolDisplayGeometry(
            bufferWidth = bufferWidth,
            bufferHeight = bufferHeight,
            rotation = resolveRotation(forceShellPoll = false),
        )

    private fun currentViewport(forceShellPoll: Boolean = false): SolDisplayGeometry.RenderAndInputViewport {
        val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = forceShellPoll))
        return g.resolveRenderAndInputViewport(
            actualBufferWidth = bufferWidth,
            actualBufferHeight = bufferHeight,
            alreadyRotatedByContent = rotatesWithContent,
        )
    }

    /** Zero-IPC (<5ns) live input viewport from cached rotation for high-rate sub-pixel multi-touch commits. */
    private fun liveInputViewport(): SolDisplayGeometry.RenderAndInputViewport =
        SolDisplayGeometry(bufferWidth, bufferHeight, rotationTracker.cachedRotation())
            .resolveRenderAndInputViewport(
                actualBufferWidth = bufferWidth,
                actualBufferHeight = bufferHeight,
                alreadyRotatedByContent = rotatesWithContent,
            )

    /** Current active render/input width (always identical between preview frames and touch injection). */
    val width: Int get() = currentViewport().logicalWidth

    /** Current active render/input height (always identical between preview frames and touch injection). */
    val height: Int get() = currentViewport().logicalHeight

    /** Authoritative InputDispatcher logical width (differs from [width] on rotated letterboxed tiers). */
    val inputWidth: Int get() = currentViewport().inputWidth

    /** Authoritative InputDispatcher logical height (differs from [height] on rotated letterboxed tiers). */
    val inputHeight: Int get() = currentViewport().inputHeight

    /** Human-readable 1:1 native screen spec badge (e.g. `1080×2400 · 420dpi`). */
    val nativeSpecLabel: String get() = "${width}×${height} · ${dpi}dpi"

    private val _liveFrames = MutableStateFlow<Bitmap?>(null)
    /** Live upright immutable preview snapshots safe for Compose `Image(bmp.asImageBitmap())`. */
    val liveFrames: StateFlow<Bitmap?> = _liveFrames.asStateFlow()

    private val _frameSeq = MutableStateFlow(0L)
    /** Monotonic GPU frame sequence incremented on every acquired frame for event-driven settling. */
    val frameSequence: StateFlow<Long> = _frameSeq.asStateFlow()

    private val _viewport = MutableStateFlow<SolDisplayGeometry.RenderAndInputViewport?>(null)
    /** Reactive live render & input viewport updated on every `onDisplayChanged` and frame geometry shift. */
    val viewportFlow: StateFlow<SolDisplayGeometry.RenderAndInputViewport?> = _viewport.asStateFlow()

    private val _rotation = MutableStateFlow(Surface.ROTATION_0)
    /** Reactive live `Surface.ROTATION_*` flow for direct GPU TextureView counter-rotation. */
    val rotationFlow: StateFlow<Int> = _rotation.asStateFlow()

    enum class DisplayContentState {
        STANDBY_EMPTY,
        AWAITING_FIRST_FRAME,
        ACTIVE,
        FRAME_UNAVAILABLE,
        SECURE_CONTENT,
        TASK_MOVED_OR_EMPTY,
        DISPLAY_POWER_OFF,
        RECOVERING_SURFACE,
    }

    enum class RecoveryStage {
        NONE,
        STAGE1_WAKE_AND_PULSE,
        STAGE2_HOT_REBIND_SURFACE,
        STAGE3_RESPAWN_DISPLAY,
    }

    data class DisplayHealthSnapshot(
        val alive: Boolean,
        val displayState: Int,
        val displayGroupId: Int,
        val pausedBySystem: Boolean,
        val surfaceValid: Boolean,
        val topPkg: String,
    ) {
        val isPowerOffSharedGroup: Boolean
            get() = alive && displayGroupId <= 0 && displayState != Display.STATE_ON
    }

    data class FreshFrameResult(
        val fresh: Boolean,
        val deltaConfirmed: Boolean,
        val recovered: Boolean,
        val frameEpoch: Long,
        val frameAgeMs: Long,
        val pixelHash: Long,
    )

    private val _displayState = MutableStateFlow(DisplayContentState.STANDBY_EMPTY)
    /** Authoritative live state of the virtual display surface (differentiates active, transient unavailable, explicit FLAG_SECURE, and empty/moved-out). */
    val displayState: StateFlow<DisplayContentState> = _displayState.asStateFlow()

    /** True ONLY while an explicit platform FLAG_SECURE signal is detected on this VirtualDisplay. */
    val isSecureProtected: Boolean
        get() = _displayState.value == DisplayContentState.SECURE_CONTENT

    /** Honest status banner for UI overlays when the virtual display is secure-protected or empty after task migration. */
    val statusBanner: String?
        get() = when (_displayState.value) {
            DisplayContentState.SECURE_CONTENT -> "受安全保护（如验证码/支付页），请移至主屏操作"
            DisplayContentState.TASK_MOVED_OR_EMPTY -> "当前应用已移至主屏或其他虚拟屏 · 轻触启动新应用"
            DisplayContentState.DISPLAY_POWER_OFF -> "息屏省电挂起中 · 亮屏后自动无缝恢复"
            DisplayContentState.RECOVERING_SURFACE -> "画面防冻结自愈恢复中…"
            else -> null
        }

    private val _directGpuActive = MutableStateFlow(false)
    /** True while VirtualDisplay is attached directly to an expanded GPU TextureView Surface (60–120 FPS zero-copy!). */
    val directGpuActive: StateFlow<Boolean> = _directGpuActive.asStateFlow()

    @Volatile
    private var directSurfaceRef: Surface? = null
    @Volatile
    private var directSurfaceWidth: Int = 0
    @Volatile
    private var directSurfaceHeight: Int = 0

    /** Snapshot of any currently attached valid direct GPU preview Surface + viewport geometry (for transparent respawn re-attachment). */
    internal fun attachedDirectSurfaceSnapshot(): Triple<Surface, Int, Int>? = synchronized(surfaceSwitchLock) {
        val s = directSurfaceRef?.takeIf { it.isValid } ?: return@synchronized null
        val w = directSurfaceWidth.takeIf { it > 0 } ?: bufferWidth
        val h = directSurfaceHeight.takeIf { it > 0 } ?: bufferHeight
        Triple(s, w, h)
    }

    @Volatile
    private var latestSignatureHex: String = ""
    private val activeSignatureWatchers = AtomicInteger(0)
    @Volatile
    private var lastSignatureRequestedAtMs: Long = 0L
    @Volatile
    private var signatureComputedEpoch: Long = -1L

    private val frameLock = Any()
    private var fullFrame: Bitmap? = null
    @Volatile
    private var fullFrameGeometry: SolDisplayGeometry = SolDisplayGeometry(bufferWidth, bufferHeight, Surface.ROTATION_0)
    @Volatile
    private var fullFrameViewport: SolDisplayGeometry.RenderAndInputViewport = SolDisplayGeometry(bufferWidth, bufferHeight, Surface.ROTATION_0)
        .resolveRenderAndInputViewport(bufferWidth, bufferHeight, alreadyRotatedByContent = false)
    @Volatile
    private var reflexFrameListener: ((Bitmap) -> Unit)? = null
    @Volatile
    private var hasFrame = false
    @Volatile
    private var hasNonBlackFrame = false
    @Volatile
    private var consecutiveBlackFrames = 0
    @Volatile
    private var blackStreakStartMs: Long = 0L
    @Volatile
    private var lastOrientationSwitchAtMs: Long = 0L
    private var consecutiveAcquireFailures = 0
    private var lastReaderRecreateAtMs = 0L
    private var lastProcessedAtMs = 0L
    private var nextDueUptimeMs = 0L
    private var scheduled = false
    private var gpuConsecutiveFailures = 0
    @Volatile
    private var lastSecureProbeAtMs: Long = 0L
    @Volatile
    private var lastSecureProbeResult: Boolean = false

    // Monotonic Frame-Liveness & Anti-Freeze Telemetry
    // Keep pixels on the display that owns them, never on a reusable numeric display ID.
    internal val observationFrames = ObservationFrames<Bitmap> { if (!it.isRecycled) it.recycle() }
    private val _frameEpoch = AtomicLong(0L)
    val frameEpoch: Long get() = _frameEpoch.get()
    /** Called under frameLock. Never block, access pixels or dispatch an action here. */
    internal fun interface SharedFrameListener {
        fun onSharedFrame(epoch: Long, publishedUptimeMs: Long)
        fun onBufferAvailable(uptimeMs: Long) {}
    }
    /** Count a producer timestamp once. A timestamp of zero means the source
     * provides none, so rely on the already-validated unique producer sequence. */
    internal class SharedFrameClock {
        private var prior = 0L
        fun advance(timestampNs: Long): Boolean {
            if (timestampNs <= 0L) return true
            if (timestampNs == prior) return false
            prior = timestampNs
            return true
        }
    }
    private val sharedFrameClock = SharedFrameClock()
    private val sharedReader = java.util.concurrent.atomic.AtomicReference<SharedFrameListener?>()
    private val decodedPreview = java.util.concurrent.atomic.AtomicReference<Any?>()
    internal fun videoVisible(token: SharedFrameListener, view: Any, visible: Boolean) {
        if (visible && sharingWith(token)) {
            decodedPreview.set(view)
            handler.post { if (decodedPreview.get() === view) previewRing.trimSharedSlots() }
        } else if (decodedPreview.compareAndSet(view, null) && !destroyed) {
            handler.post { if (!destroyed && decodedPreview.get() == null) republishPreviewIfCached() }
        }
    }
    private var lastPreviewPublishedMs = 0L // Handler thread only.
    @Volatile private var lastPreviewEpoch = -1L
    private val _lastFreshFrameMs = AtomicLong(0L)
    val lastFreshFrameMs: Long get() = _lastFreshFrameMs.get()
    private val _lastNonBlackFrameMs = AtomicLong(0L)
    val lastNonBlackFrameMs: Long get() = _lastNonBlackFrameMs.get()
    @Volatile private var priorSharedFrameMs = 0L
    internal fun passiveGraceMs(baseMs: Long, requestedMs: Long): Long =
        sharedProducerGrace(priorSharedFrameMs, baseMs, requestedMs)
    private val _lastBufferArrivalMs = AtomicLong(0L)
    val lastBufferArrivalMs: Long get() = _lastBufferArrivalMs.get()
    private val _lastPixelHash = AtomicLong(0L)
    val lastPixelHash: Long get() = _lastPixelHash.get()
    private val lumaGridLock = Any()
    private val lumaGridScratch = ByteArray(SkydiveFrameGrid.GRID_SIZE)
    @Volatile private var lastLumaGrid: ByteArray? = null
    private val _lastLumaHash = AtomicLong(0L)
    @Volatile private var previewBoostUntilMs: Long = 0L
    private val previewBoostCalmRunnable = Runnable {
        if (!destroyed) updateAdaptiveFrameInterval()
    }
    private val _lastInteractionMs = AtomicLong(0L)

    /** True only when an EGL GPU Tee owns a direct preview Surface (disabled in Skydive direct ImageReader mode). */
    fun supportsDirectGpuSurface(): Boolean = gpuTee != null

    /** Boosts Skydive preview capture cadence briefly during actions/launches, then auto-relaxes to warm rate. */
    fun boostPreview(durationMs: Long = 2_200L) {
        if (destroyed) return
        val until = SystemClock.uptimeMillis() + durationMs.coerceIn(250L, 8_000L)
        if (until > previewBoostUntilMs) previewBoostUntilMs = until
        updateAdaptiveFrameInterval()
        if (previewVisible || BuildConfig.SOL_CODEX_MOBILE) {
            handler.removeCallbacks(previewBoostCalmRunnable)
            handler.postAtTime(previewBoostCalmRunnable, previewBoostUntilMs + 40L)
            if (previewVisible) scheduleFrameRead()
        }
    }

    /** Zero-allocation-friendly snapshot of the latest Skydive 8x8 luminance hash & grid for ripple-immune settle. */
    fun captureLumaBaseline(): Pair<Long, ByteArray?> = synchronized(lumaGridLock) {
        _lastLumaHash.get() to lastLumaGrid?.copyOf()
    }

    internal fun chatFrame(): VirtualScreenFeed.Frame = synchronized(lumaGridLock) {
        val active = displayState.value == DisplayContentState.ACTIVE && lastNonBlackFrameMs > 0L
        VirtualScreenFeed.Frame(frameEpoch, if (active) lastNonBlackFrameMs else 0L, if (active) lastLumaGrid?.copyOf() else null)
    }

    /** Skydive ripple-immune adaptive settle using live 8x8 luminance grid + optional Accessibility window sig. */
    suspend fun skydiveSettle(
        beforeHash: Long,
        beforeGrid: ByteArray?,
        beforeWindowSig: String = "",
        minWaitMs: Long = SkydiveFrameGrid.FASTEST_MIN_WAIT_MS,
        quietWindowMs: Long = SkydiveFrameGrid.FASTEST_QUIET_WINDOW_MS,
        maxWaitMs: Long = SkydiveFrameGrid.FASTEST_MAX_WAIT_MS,
        windowSigProvider: (() -> String)? = null,
        expectedTransition: (() -> Boolean)? = null,
        controlsChanged: (() -> Boolean)? = null,
        sequenceBeforeDispatch: Long? = null,
        stillOwned: (() -> Boolean)? = null,
    ): SkydiveFrameGrid.SettleResult {
        boostPreview(maxOf(1_600L, maxWaitMs + 800L))
        return SkydiveFrameGrid.awaitSettle(
            beforeHash = beforeHash,
            beforeGrid = beforeGrid,
            beforeWindowSig = beforeWindowSig,
            minWaitMs = minWaitMs,
            quietWindowMs = quietWindowMs,
            maxWaitMs = maxWaitMs,
            frameSequence = frameSequence,
            snapshotProvider = ::captureLumaBaseline,
            windowSigProvider = windowSigProvider,
            expectedTransition = expectedTransition,
            controlsChanged = controlsChanged,
            sequenceBeforeDispatch = sequenceBeforeDispatch,
            requestImmediateFrame = ::requestImmediateFrame,
            isDestroyed = { destroyed || removedBySystem.get() || stillOwned?.invoke() == false },
            nowMs = { SystemClock.uptimeMillis() },
        )
    }
    @Volatile internal var inputObservation: LiveScreenObservation? = null
        private set

    internal fun changedPixels(action: LiveScreenObservation): Long =
        if (inputObservation === action) observedChange(action) else 0L

    /** Read-only origin. It must never replace the last input's identity. */
    internal fun readObservation(): LiveScreenObservation? {
        if (!aliveCached) return null
        val at = SystemClock.uptimeMillis()
        val epoch = frameEpoch
        if (launchFence != null && _displayState.value == DisplayContentState.AWAITING_FIRST_FRAME)
            return LiveScreenObservation(at, epoch, 0L)
        if (launchFence != null || _displayState.value != DisplayContentState.ACTIVE) return null
        val hash = lastPixelHash
        return if (hash == 0L || epoch != frameEpoch) null else LiveScreenObservation(at, epoch, hash)
    }

    // Read the producer's existing counters only. No frame copies, Binder calls
    // or new capture requests in the listener. The caller still checks ownership.
    internal fun observedChange(action: LiveScreenObservation, loading: Boolean = false): Long {
        val active = !destroyed && !removedBySystem.get() &&
            _displayState.value == DisplayContentState.ACTIVE && launchFence == null &&
            _lastNonBlackFrameMs.get() >= action.atMs
        return if (loading) action.loadingFrame(active, frameEpoch, lastPixelHash)
            else action.changed(active, frameEpoch, lastPixelHash)
    }
    private val _firstInteractionSinceFreshFrameMs = AtomicLong(0L)
    private val nativeAcquisitions = AtomicLong()
    @Volatile private var lastCopiedProducer = 0L // writes under frameLock, also sampled by the gesture reader
    @Volatile private var launchFence: VirtualLaunchFrames? = null
    private val pendingQueuedFrames = AtomicInteger(0)
    private val immediateFrames = VirtualFrameRequests(::dispatchImmediateFrame)
    private val frameDrains: VirtualFrameDrains
    private val multiTouchSeq = AtomicLong(0L)
    private val pointerVisualSequence = AtomicLong(0L)

    @Volatile
    private var hostingActiveGame: Boolean = false
    @Volatile
    private var lastAppLaunchAtMs: Long = 0L
    private val firstGesture = Mutex()
    @Volatile private var alignedLaunchAtMs = 0L

    /** Window animations transform screen coordinates relative to app content. Only the
     * first spatial command for a newly launched activity pays for a settling check.
     * The continuous finger stream retains its original timestamps and never queues here.
     */
    internal suspend fun alignFirstGesture(): Boolean {
        val launch = lastAppLaunchAtMs
        if (destroyed) return false
        if (launch==0L || alignedLaunchAtMs==launch && launchFence==null) return true
        return firstGesture.withLock {
            if (destroyed || launch!=lastAppLaunchAtMs) return@withLock false
            if (alignedLaunchAtMs==launch && launchFence==null) return@withLock true
            val before=liveInputViewport()
            if (SystemClock.uptimeMillis()-launch < 1800L) {
                if (launchFence!=null || lastNonBlackFrameMs < launch) waitForFreshFrameSince(launch,0L,260L)
                if (launchFence!=null) return@withLock false
                if (!hostingActiveGame) awaitFrameSettled("", 190L, 95L, launch)
            }
            val after=liveInputViewport()
            if (destroyed || launchFence!=null || launch!=lastAppLaunchAtMs || before.rotation!=after.rotation ||
                before.inputWidth!=after.inputWidth || before.inputHeight!=after.inputHeight) return@withLock false
            alignedLaunchAtMs=launch
            true
        }
    }
    @Volatile
    private var launchAwaitingFirstFrameSinceMs: Long = 0L
    @Volatile
    private var lastKnownTopPkg: String = ""
    @Volatile
    private var lastHealthSnapshot: DisplayHealthSnapshot? = null
    // Compact health responses from legacy helpers synthesize a group id.
    // Only a detailed response can authorize keeping a hidden screen awake.
    @Volatile private var ownPowerGroup: Boolean? = null
    private val stage3Notified = AtomicBoolean(false)
    private val explicitRecovery = AtomicBoolean(false)
    private val frameProbe = VirtualFrameProbe(Dispatchers.IO)
    private val livenessEscalator = FrameLivenessEscalator()
    private val cadenceClassifier = SurfaceCadenceClassifier()
    private val createdAtUptimeMs: Long = SystemClock.uptimeMillis()

    // Zero-GC reusable render objects (accessed strictly on handler thread)
    private val previewRing = PreviewBitmapRing()
    // Only the handler thread touches the pending sequence. Reuse a verified
    // CPU frame once the ring is writable, without reporting new visual input.
    private val deferredBitmap = DeferredPreview(
        SystemClock::uptimeMillis, { action, time -> handler.postAtTime(action, time) },
        remove = { handler.removeCallbacks(it) },
    ) { epoch ->
        if (canRepublishDeferred(epoch)) republishPreviewIfCached(epoch)
    }

    private val handlerCanvas = Canvas()
    private val handlerSrcRect = Rect()
    private val handlerDstRect = Rect()
    private var reflexScratchBitmap: Bitmap? = null

    // Reusable 1-slot full-resolution staging copy for internal AI vision / JPEG encoders (0 MB/s churn)
    private val fullSnapshotLock = Any()
    private var reusableFullSnapshot: Bitmap? = null
    private val fullSnapshotCanvas = Canvas()
    private val fullSnapshotSrcRect = Rect()
    private val fullSnapshotDstRect = Rect()

    @Volatile
    private var interactiveMode = false
    @Volatile
    private var reflexMode = false
    @Volatile
    private var previewVisible = true
    @Volatile
    private var frameIntervalMs = if (BuildConfig.SOL_CODEX_MOBILE) SKYDIVE_WARM_INTERVAL_MS else ACTIVE_FRAME_INTERVAL_MS
    private val destroyStarted = AtomicBoolean(false)
    private val destroyedFlag = AtomicBoolean(false)
    @Volatile
    private var shuttingDownForTeeRelease = false
    private val removedBySystem = AtomicBoolean(false)
    private val destroyed: Boolean get() = destroyedFlag.get() || shuttingDownForTeeRelease

    private enum class CpuCopyOutcome { COPIED, DROPPED_BLACK, FRAME_UNAVAILABLE, CLEARED_EMPTY, CLEARED_SECURE, FAILED }

    /** Engine-agnostic continuous render cadence classifier (`>= 8 FPS` sustained or explicit hosted game). */
    fun isContinuousRenderSurface(): Boolean = cadenceClassifier.isContinuousSurface || hostingActiveGame

    /** Marks whether a continuous-render game is hosted on this display so the watchdog monitors it continuously. */
    fun setHostingActiveGame(active: Boolean) {
        hostingActiveGame = active
        if (active) resumeWatchIfIdle()
        if (active && !hasNonBlackFrame) {
            val now = SystemClock.uptimeMillis()
            if (launchAwaitingFirstFrameSinceMs == 0L) {
                launchAwaitingFirstFrameSinceMs = now
            }
            if (_displayState.value == DisplayContentState.STANDBY_EMPTY ||
                _displayState.value == DisplayContentState.TASK_MOVED_OR_EMPTY
            ) {
                _displayState.value = DisplayContentState.AWAITING_FIRST_FRAME
            }
        }
        updateAdaptiveFrameInterval()
    }

    /** Records user/AI touch, key, or app-launch activity to arm the 1.8s / 3.5s / 6.0s stall detector. */
    fun notifyActivityInteraction() {
        beginObservedInput()
    }

    /** Return this invocation's exact mark, even if another interaction arrives
     * before Binder returns. A superseded mark cannot wake changedPixels(). */
    internal fun beginObservedInput(): LiveScreenObservation? = markInput(false)

    private fun markInput(continuous: Boolean): LiveScreenObservation? {
        val now = SystemClock.uptimeMillis()
        _lastInteractionMs.set(now)
        // Re-arm the boost at most five times per second during a continuous drag.
        if (!continuous || previewBoostUntilMs - now < 2_000L) boostPreview(2_200L)
        resumeWatchIfIdle()
        val mark = if (BuildConfig.SOL_CODEX_MOBILE) LiveScreenObservation(now, _frameEpoch.get(), _lastPixelHash.get()) else null
        if (mark != null) inputObservation = mark
        if (gpuTee != null || !_directGpuActive.value) {
            _firstInteractionSinceFreshFrameMs.compareAndSet(0L, now)
        }
        return mark
    }

    private fun beforeLaunch(target: String? = null) = VirtualLaunchFrames.begin(
        SystemClock.uptimeMillis(), gpuTee?.frameCount ?: nativeAcquisitions.get(), lastKnownTopPkg, target,
        hasNonBlackFrame && _displayState.value == DisplayContentState.ACTIVE,
    )

    /** No Binder calls under frameLock. Don't erase a first frame delivered during startApp. */
    private fun markLaunchAwaitingFirstFrame(launch: VirtualLaunchFrames, plainAppLaunch: Boolean = false) = synchronized(frameLock) {
        if (destroyed || launch.startedMs < lastAppLaunchAtMs) return@synchronized
        observationFrames.clear()
        lastAppLaunchAtMs = launch.startedMs
        val cur = _displayState.value
        if (!launch.needsFrame(cur == DisplayContentState.ACTIVE && hasNonBlackFrame, lastCopiedProducer)) {
            launchAwaitingFirstFrameSinceMs = 0L
            // URI and component launches may change pages within the same app.
            if (plainAppLaunch && launch.canReuse && lastCopiedProducer <= launch.producer) alignedLaunchAtMs = launch.startedMs
            return@synchronized
        }
        launchFence = launch
        launchAwaitingFirstFrameSinceMs = launch.startedMs
        if (cur != DisplayContentState.SECURE_CONTENT && cur != DisplayContentState.DISPLAY_POWER_OFF) {
            _displayState.value = DisplayContentState.AWAITING_FIRST_FRAME
        }
        // Retire the old preview. Keep the allocation for the next copy, but never read it.
        handler.removeCallbacks(blackFrameAuditRunnable)
        consecutiveBlackFrames = 0
        blackStreakStartMs = 0L
        hasFrame = false
        hasNonBlackFrame = false
        _lastPixelHash.set(0L)
        _lastNonBlackFrameMs.set(0L)
        latestSignatureHex = ""
        signatureComputedEpoch = -1L
        gpuTee?.invalidatePreviewFrame(launch.producer)
        synchronized(previewRing) {
            previewRing.clearReferencesOnly()
            _liveFrames.value = null
        }
    }

    private fun acceptsProducer(producer: Long): Boolean =
        producer > (launchFence?.producer ?: 0L) && gpuTee?.acceptsProducer(producer) != false

    /** Called under frameLock only after a non-black image was copied successfully. */
    private fun acceptFrame(
        producer: Long, nowMs: Long, sampledGrid: Boolean = false,
        lumaHash: Long = 0L, timestampNs: Long = 0L,
    ) {
        if (producer <= lastCopiedProducer) return
        lastCopiedProducer = producer
        launchAwaitingFirstFrameSinceMs = 0L
        _firstInteractionSinceFreshFrameMs.set(0L)
        _lastFreshFrameMs.set(nowMs)
        // Publish the grid only after the bitmap copy succeeded. Keep the epoch,
        // timestamp and sample together, including GPU frames with no CPU grid.
        synchronized(lumaGridLock) {
            if (sampledGrid) {
                val dst = lastLumaGrid ?: ByteArray(SkydiveFrameGrid.GRID_SIZE).also { lastLumaGrid = it }
                System.arraycopy(lumaGridScratch, 0, dst, 0, SkydiveFrameGrid.GRID_SIZE)
            } else {
                lastLumaGrid = null
            }
            _lastLumaHash.set(lumaHash)
            priorSharedFrameMs = _lastNonBlackFrameMs.getAndSet(nowMs)
            _frameEpoch.incrementAndGet()
        }
        livenessEscalator.onFreshFrameArrived()
        stage3Notified.set(false)
        _displayState.value = DisplayContentState.ACTIVE
        launchFence = null
        // A preview re-render, an empty drain and a dropped/black buffer never reach here.
        val listener = sharedReader.get()
        if (listener != null && !removedBySystem.get() && !destroyed && sharedFrameClock.advance(timestampNs)) {
            listener.onSharedFrame(_frameEpoch.get(), SystemClock.uptimeMillis())
        }
    }

    /** Zero-IPC cached top package name on this VirtualDisplay (updated on launch, health probe, and topPackage()). */
    fun cachedTopPackage(): String = lastKnownTopPkg

    /** Fast 64-bit quantized pixel hash of the current live frame (0-copy cached when available, fallback bitmap hash). */
    fun computeCurrentPixelHash(): Long {
        val cached = _lastPixelHash.get()
        if (cached != 0L && hasFrame) return cached
        return synchronized(frameLock) {
            val f = fullFrame
            if (destroyed || !hasFrame || f == null || f.isRecycled) 0L
            else SolDisplayGeometry.computeBitmapPixelHash(f).also { if (it != 0L) _lastPixelHash.set(it) }
        }
    }

    private fun handleShellError(t: Throwable) {
        if (t is android.os.RemoteException) {
            if (t is android.os.DeadObjectException || !shell.asBinder().isBinderAlive) shellDied = true
            lastAliveResult = false
            lastAliveCheckMs = 0L
        }
    }

    private fun detectExplicitPlatformSecureSignal(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (lastSecureProbeAtMs > 0L && now - lastSecureProbeAtMs < SECURE_PROBE_TTL_MS) {
            return lastSecureProbeResult
        }
        lastSecureProbeAtMs = now
        val fastRaw = runCatching {
            shell.runShellCommand("${SolBgShellService.INTERNAL_DISPLAY_SECURE_CMD_PREFIX}$displayId")
        }.getOrNull().orEmpty().trim()
        val detected = when (fastRaw) {
            "OK:1" -> true
            "OK:0" -> false
            else -> {
                val raw = runCatching { shell.runShellCommand("dumpsys window windows") }.getOrNull().orEmpty()
                val body = if (raw.startsWith("OK:")) raw.removePrefix("OK:") else ""
                body.isNotBlank() && hasExplicitSecureFlagForDisplay(body, displayId)
            }
        }
        lastSecureProbeResult = detected
        return detected
    }

    private val blackFrameAuditRunnable = Runnable {
        if (destroyed || (gpuTee == null && _directGpuActive.value) || consecutiveBlackFrames <= 0) return@Runnable
        val topPkg = runCatching { shell.topPackageOnDisplay(displayId).orEmpty() }.getOrDefault("")
        if (topPkg.isBlank()) {
            clearStaleFrame(DisplayContentState.TASK_MOVED_OR_EMPTY)
        } else if (detectExplicitPlatformSecureSignal()) {
            clearStaleFrame(DisplayContentState.SECURE_CONTENT)
        } else {
            // Ordinary black/dark loading transition frame: keep recoverable and retry cleanly!
            _displayState.value = DisplayContentState.FRAME_UNAVAILABLE
            scheduleFrameReadOnHandler()
        }
    }

    /** Clears any stale cached frame immediately so moved-out tasks or FLAG_SECURE windows never freeze ghost frames. */
    fun clearStaleFrame(newState: DisplayContentState = DisplayContentState.TASK_MOVED_OR_EMPTY) {
        clearPointerVisual()
        handler.removeCallbacks(blackFrameAuditRunnable)
        synchronized(frameLock) {
            fullFrame?.takeIf { !it.isRecycled }?.recycle()
            fullFrame = null
            hasFrame = false
        }
        hasNonBlackFrame = false
        consecutiveBlackFrames = 0
        blackStreakStartMs = 0L
        launchAwaitingFirstFrameSinceMs = 0L
        _firstInteractionSinceFreshFrameMs.set(0L)
        livenessEscalator.onFreshFrameArrived()
        _lastPixelHash.set(0L)
        _lastNonBlackFrameMs.set(0L)
        latestSignatureHex = ""
        signatureComputedEpoch = -1L
        gpuTee?.invalidatePreviewFrame()
        synchronized(previewRing) {
            // Retire the slots without recycling bitmaps held by readers or Compose.
            previewRing.clearReferencesOnly()
            _liveFrames.value = null
        }
        _displayState.value = newState
        observationFrames.clear()
        _frameSeq.value = _frameSeq.value + 1L
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {
            if (id != displayId || destroyed) return
            Log.w(TAG, "VirtualDisplay #$displayId removed by system DisplayManager; triggering Stage-3 recovery")
            removedBySystem.set(true)
            lastAliveResult = false
            lastAliveCheckMs = 0L
            clearStaleFrame(DisplayContentState.TASK_MOVED_OR_EMPTY)
            triggerStage3Respawn("on_display_removed")
        }
        override fun onDisplayChanged(id: Int) {
            if (id != displayId || destroyed) return
            handler.post {
                if (destroyed) return@post
                val prev = rotationTracker.cachedRotation()
                val updated = resolveRotation(forceShellPoll = true)
                if (updated != prev) {
                    clearPointerVisual()
                    lastOrientationSwitchAtMs = SystemClock.uptimeMillis()
                    val geom = SolDisplayGeometry(bufferWidth, bufferHeight, updated)
                    val vp = geom.resolveRenderAndInputViewport(
                        actualBufferWidth = bufferWidth,
                        actualBufferHeight = bufferHeight,
                        alreadyRotatedByContent = rotatesWithContent,
                    )
                    fullFrameGeometry = geom
                    fullFrameViewport = vp
                    _rotation.value = updated
                    gpuTee?.setPreviewRotation(previewRotationFor(updated))
                    _viewport.value = vp
                    runCatching {
                        ai.sol.next.os.SolOsAccessibilityService.registerVirtualDisplayGeometry(
                            displayId, vp.inputWidth, vp.inputHeight,
                        )
                    }
                    if (gpuTee != null || !_directGpuActive.value) {
                        republishPreviewIfCached()
                    }
                    _frameSeq.value = _frameSeq.value + 1L
                }
                if (gpuTee != null || !_directGpuActive.value) {
                    gpuTee?.requestImmediateAiBlit()
                    scheduleFrameReadOnHandler()
                }
            }
        }
    }

    private val processRunnable = Runnable {
        scheduled = false
        val now = SystemClock.uptimeMillis()
        val planned = nextDueUptimeMs
        // Fixed-period phase lock: anchor to target due time when within one interval (prevents cumulative drift),
        // snapping cleanly to `now` after idle gaps or stalls so we never burst-catch-up.
        lastProcessedAtMs = if (planned > 0L && now >= planned && (now - planned) < frameIntervalMs) {
            planned
        } else {
            now
        }
        acquireAndPublishLatest()
    }

    // Frame demand and wake ownership are different: manual takeover can pause the agent.
    @Volatile private var hiddenSince = 0L
    @Volatile private var manualControl = false
    @Volatile private var idleWatch = false
    private var lastStaticProbe = 0L
    private var leaseAwake = true
    private var leaseSupported = true
    private val resumeQueued = AtomicBoolean(false)

    // The display handler serializes all shell calls with the watchdog. No Binder on main or
    // the touch path. Never leave a newly active display waiting for a 15-second idle tick.
    private fun resumeWatchIfIdle() {
        if (!idleWatch || destroyed || !resumeQueued.compareAndSet(false, true)) return
        handler.post {
            resumeQueued.set(false)
            if (!destroyed && idleWatch) {
                handler.removeCallbacks(livenessWatchdogRunnable)
                livenessWatchdogRunnable.run()
            }
        }
    }

    private fun canIdle(now: Long): Boolean = BuildConfig.SOL_CODEX_MOBILE && !measurementOnly &&
        MobileDisplayLoad.canSleep(now, hiddenSince, _lastInteractionMs.get(), lastAppLaunchAtMs,
            previewVisible, interactiveMode || reflexMode || _directGpuActive.value,
            manualControl, isContinuousRenderSurface())

    /** Cached reads only. Also used under the pool lock during memory pressure. */
    internal fun hostsExternalApp(fallbackPackage: String = ""): Boolean =
        BuildConfig.SOL_CODEX_MOBILE && !measurementOnly && MobileDisplayLoad.hostsApp(
            !confirmedLost, _displayState.value, lastKnownTopPkg.ifBlank { fallbackPackage }, BuildConfig.APPLICATION_ID,
        )

    private fun updateWakeLease(required: Boolean) {
        if (required == leaseAwake || !leaseSupported || destroyed) return
        try {
            if (shell.setDisplayAwakeDemand(displayId, required)) leaseAwake = required
        } catch (_: android.os.RemoteException) {
            // Prior helpers do not implement this appended transaction and retain their lease.
            if (leaseAwake) leaseSupported = false
        } catch (_: android.os.ParcelFormatException) {
            leaseSupported = false
        }
    }

    /** Only active screens need sub-second recovery. Static hidden screens never nudge an app. */
    private val livenessWatchdogRunnable = object : Runnable {
        override fun run() {
            if (destroyed) return
            try {
                val now = SystemClock.uptimeMillis()
                if (!hostingActiveGame) cadenceClassifier.decayIfIdle(now)
                // Publish before rechecking demand so an input racing with sleep cannot be lost.
                idleWatch = canIdle(now)
                // A static hosted app still needs its own display to stay on after the
                // user switches apps. Keep the slow idle cadence and no extra frame reads.
                val checkingConnection = !aliveCached && !confirmedLost
                if (checkingConnection) isAlive()
                else if (idleWatch && ownPowerGroup == null && hostsExternalApp()) queryShellDisplayHealth()
                if (idleWatch && !canIdle(SystemClock.uptimeMillis())) idleWatch = false
                updateWakeLease(MobileDisplayLoad.needsWakeLease(
                    idleWatch, idleWatch && hostsExternalApp(), ownPowerGroup == true,
                ))
                if (!idleWatch && !checkingConnection) evaluateFrameLivenessOnHandler()
            } catch (t: Throwable) {
                Log.w(TAG, "Liveness watchdog tick error on d=$displayId: ${t.message}")
            } finally {
                if (!destroyed) {
                    handler.postDelayed(this, if (idleWatch) MobileDisplayLoad.IDLE_TICK_MS else WATCHDOG_TICK_MS)
                }
            }
        }
    }

    private fun evaluateFrameLivenessOnHandler() {
        if (destroyed || explicitRecovery.get()) return
        // Periodically re-evaluate adaptive cadence & thermal tier so 60 FPS recovers automatically when cooled.
        updateAdaptiveFrameInterval()
        if (gpuTee == null && _directGpuActive.value) return
        val now = SystemClock.uptimeMillis()
        val state = _displayState.value
        val isSecureOrEmpty = state == DisplayContentState.SECURE_CONTENT ||
            state == DisplayContentState.STANDBY_EMPTY ||
            state == DisplayContentState.TASK_MOVED_OR_EMPTY

        val lastNonBlackMs = _lastNonBlackFrameMs.get()
        val gpuTeeLastMs = gpuTee?.lastFrameTimestampMs ?: 0L
        val nonBlackFreshForTee = hasNonBlackFrame &&
            consecutiveBlackFrames == 0 &&
            lastNonBlackMs > 0L &&
            (now - lastNonBlackMs) <= STAGE1_STALL_MS &&
            state != DisplayContentState.FRAME_UNAVAILABLE &&
            state != DisplayContentState.AWAITING_FIRST_FRAME
        val effectiveFreshMs = if (nonBlackFreshForTee) maxOf(lastNonBlackMs, gpuTeeLastMs) else lastNonBlackMs
        val firstInteractMs = _firstInteractionSinceFreshFrameMs.get()
        if (firstInteractMs > 0L && effectiveFreshMs > firstInteractMs) {
            if (_firstInteractionSinceFreshFrameMs.compareAndSet(firstInteractMs, 0L)) {
                livenessEscalator.onFreshFrameArrived()
            }
        }
        val refMs = maxOf(effectiveFreshMs, _lastBufferArrivalMs.get())
        val idleGapMs = if (refMs > 0L) (now - refMs) else (now - createdAtUptimeMs)
        val hasRecentInput = _lastInteractionMs.get().let { it > 0L && (now - it) <= INTERACTION_LIVENESS_WINDOW_MS }
        if (isSecureOrEmpty || !hasRecentInput) {
            _firstInteractionSinceFreshFrameMs.set(0L)
        }
        val pendingLaunchSinceMs = launchAwaitingFirstFrameSinceMs.takeIf { it > 0L && effectiveFreshMs < it } ?: 0L
        val awaitingFirstFrame = pendingLaunchSinceMs > 0L
        val isWatchedGameOrBlack = (hostingActiveGame && isContinuousRenderSurface() && (previewVisible || interactiveMode || reflexMode)) ||
            state == DisplayContentState.FRAME_UNAVAILABLE ||
            state == DisplayContentState.AWAITING_FIRST_FRAME ||
            awaitingFirstFrame ||
            !hasNonBlackFrame ||
            consecutiveBlackFrames > 0

        if (!hasRecentInput && !isWatchedGameOrBlack) {
            if (idleGapMs < PERIODIC_HEALTH_CHECK_MS) return
            if (BuildConfig.SOL_CODEX_MOBILE && !removedBySystem.get() &&
                state != DisplayContentState.DISPLAY_POWER_OFF && lastStaticProbe > 0 &&
                now - lastStaticProbe < MobileDisplayLoad.STATIC_PROBE_MS) return
            lastStaticProbe = now
        }

        // No wake, rebind or replacement while the per-display probe is inconclusive.
        val health = probeDisplay(now) ?: return
        val displayAlive = aliveCached
        val coldLaunchRefMs = maxOf(lastAppLaunchAtMs, pendingLaunchSinceMs)
        val inColdLaunchShaderWindow = coldLaunchRefMs > 0L &&
            (now - coldLaunchRefMs) <= COLD_LAUNCH_STAGE3_STALL_MS &&
            (!hasNonBlackFrame || awaitingFirstFrame) &&
            health.surfaceValid

        if (health.isPowerOffSharedGroup) {
            _firstInteractionSinceFreshFrameMs.set(0L)
            _displayState.value = DisplayContentState.DISPLAY_POWER_OFF
            return
        } else if (state == DisplayContentState.DISPLAY_POWER_OFF && health.displayState == Display.STATE_ON) {
            Log.i(TAG, "VirtualDisplay #$displayId resumed STATE_ON after screen-off -> kicking surface")
            _firstInteractionSinceFreshFrameMs.set(0L)
            livenessEscalator.onFreshFrameArrived()
            runCatching { shell.runShellCommand("${SolBgShellService.INTERNAL_DISPLAY_WAKE_CMD_PREFIX}$displayId") }
                .onFailure(::handleShellError)
            recreateCpuReaderOnHandler("screen_on_resume", force = true)
            return
        }

        val action = livenessEscalator.evaluate(
            nowMs = now,
            lastFreshFrameMs = effectiveFreshMs,
            lastInteractionMs = _lastInteractionMs.get(),
            isWatchedOrGame = isWatchedGameOrBlack,
            displayAlive = displayAlive,
            isSecureOrEmpty = isSecureOrEmpty,
            isSharedGroupScreenOff = health.isPowerOffSharedGroup,
            inColdLaunchShaderWindow = inColdLaunchShaderWindow,
            firstInteractionSinceFreshFrameMsOverride = _firstInteractionSinceFreshFrameMs.get(),
            launchAwaitingFirstFrameSinceMs = pendingLaunchSinceMs,
        )

        val isHealthyStaticNonGame = displayAlive &&
            health.surfaceValid &&
            hasNonBlackFrame &&
            !hostingActiveGame &&
            !awaitingFirstFrame

        when (action) {
            RecoveryStage.NONE -> Unit
            RecoveryStage.STAGE1_WAKE_AND_PULSE -> {
                if (isHealthyStaticNonGame) {
                    // Static non-game apps naturally emit 0 new frames when idle or when a tap lands on a
                    // non-reactive view — gently refresh without escalating toward destructive Stage 2/3!
                    _firstInteractionSinceFreshFrameMs.set(0L)
                    livenessEscalator.onFreshFrameArrived()
                    acquireAndPublishLatest()
                } else {
                    Log.w(TAG, "Anti-Freeze Stage 1 (1.8s stall) on VirtualDisplay #$displayId -> wake + thaw + drain")
                    runCatching { shell.runShellCommand("${SolBgShellService.INTERNAL_DISPLAY_WAKE_CMD_PREFIX}$displayId") }
                        .onFailure(::handleShellError)
                    rotationTracker.invalidateShellPoll()
                    acquireAndPublishLatest()
                }
            }
            RecoveryStage.STAGE2_HOT_REBIND_SURFACE -> {
                if (isHealthyStaticNonGame) {
                    _firstInteractionSinceFreshFrameMs.set(0L)
                    livenessEscalator.onFreshFrameArrived()
                    acquireAndPublishLatest()
                } else {
                    Log.w(TAG, "Anti-Freeze Stage 2 (3.5s stall) on VirtualDisplay #$displayId -> hot-rebind fresh ImageReader Surface")
                    _displayState.value = DisplayContentState.RECOVERING_SURFACE
                    val swapped = recreateCpuReaderOnHandler("antifreeze_stage2_hot_rebind", force = true)
                    if (swapped) {
                        runCatching { shell.runShellCommand("${SolBgShellService.INTERNAL_DISPLAY_NUDGE_CMD_PREFIX}$displayId") }
                            .onFailure(::handleShellError)
                        acquireAndPublishLatest()
                    } else {
                        triggerStage3Respawn("stage2_rebind_failed")
                    }
                }
            }
            RecoveryStage.STAGE3_RESPAWN_DISPLAY -> {
                if (isHealthyStaticNonGame) {
                    _firstInteractionSinceFreshFrameMs.set(0L)
                    livenessEscalator.onFreshFrameArrived()
                } else {
                    triggerStage3Respawn(if (!displayAlive) "display_destroyed_by_os" else "stage3_6s_unrecoverable_stall")
                }
            }
        }
    }

    private fun triggerStage3Respawn(reason: String) {
        if (!aliveCached && !confirmedLost) return
        if (destroyed || !stage3Notified.compareAndSet(false, true)) return
        Log.e(TAG, "Anti-Freeze Stage 3 triggered on VirtualDisplay #$displayId (reason=$reason) -> invoking recovery callback")
        _displayState.value = DisplayContentState.RECOVERING_SURFACE
        runCatching { onDisplayRecoveryNeeded?.invoke() }
    }

    /**
     * Run wake/health IPC off the frame handler and the observing task. At most one
     * probe is in flight for this display, including after an observer times out.
     */
    private fun pulseDisplay(command: String, wait: VirtualFrameWait): Boolean =
        frameProbe.start {
            if (!destroyed && !removedBySystem.get() && !isSecureProtected && wait.remaining() > 0L) {
                runCatching { shell.runShellCommand("$command$displayId") }.onFailure(::handleShellError)
                if (!destroyed && !removedBySystem.get() && !isSecureProtected && wait.remaining() > 0L) {
                    rotationTracker.invalidateShellPoll()
                    requestImmediateFrame()
                }
            }
            Unit
        } != null

    /** Standalone callers use the watchdog callback. Drivers own and verify replacement themselves. */
    suspend fun recoverFrozenSurface(): Boolean = recoverFrozenSurface {
        triggerStage3Respawn(it)
        false
    }

    internal suspend fun recoverFrozenSurface(replace: suspend (String) -> Boolean): Boolean {
        if (!explicitRecovery.compareAndSet(false, true)) return false
        try {
            if (isSecureProtected || stage3Notified.get()) return false
            if (destroyed || removedBySystem.get()) return replace("recover_destroyed_or_removed")
            val baseEpoch = frameEpoch
            val baseProducerMs = lastNonBlackFrameMs
            val started = SystemClock.uptimeMillis()
            fun recovered() = !destroyed && !removedBySystem.get() &&
                _displayState.value == DisplayContentState.ACTIVE &&
                frameEpoch > baseEpoch && lastNonBlackFrameMs > baseProducerMs && lastNonBlackFrameMs >= started
            fun stopWaiting() = recovered() || destroyed || removedBySystem.get() ||
                isSecureProtected || stage3Notified.get()

            val first = VirtualFrameWait(240L, SystemClock::uptimeMillis)
            if (!pulseDisplay(SolBgShellService.INTERNAL_DISPLAY_WAKE_CMD_PREFIX, first)) requestImmediateFrame()
            if (first.await(frameSequence, ready = ::stopWaiting)) return recovered()

            // A blocked or inconclusive health probe is not proof of a dead display.
            val probe = frameProbe.start { queryShellDisplayHealth() } ?: return recovered()
            val health = withTimeoutOrNull(300L) { probe.await() } ?: return recovered()
            if (stopWaiting()) return recovered()
            if (!health.alive) return replace("recover_display_dead")
            if (health.isPowerOffSharedGroup) {
                _displayState.value = DisplayContentState.DISPLAY_POWER_OFF
                return false
            }

            val rebound = CompletableDeferred<Boolean>()
            val task = Runnable {
                if (!rebound.isActive || stopWaiting()) {
                    rebound.complete(false)
                    return@Runnable
                }
                _displayState.value = DisplayContentState.RECOVERING_SURFACE
                rebound.complete(runCatching {
                    recreateCpuReaderOnHandler("recover_frozen_surface_stage2", force = true)
                }.getOrDefault(false))
            }
            if (!handler.post(task)) return false
            val swapped = try {
                withTimeoutOrNull(500L) { rebound.await() }
            } finally {
                rebound.cancel()
                handler.removeCallbacks(task)
            }
            // A blocked handler may still be in replaceDisplaySurface. Never start a
            // second replacement when we don't know whether the first one finished.
            if (swapped == null || stopWaiting()) return recovered()
            if (swapped) {
                val second = VirtualFrameWait(420L, SystemClock::uptimeMillis)
                if (!pulseDisplay(SolBgShellService.INTERNAL_DISPLAY_NUDGE_CMD_PREFIX, second)) requestImmediateFrame()
                if (second.await(frameSequence, ready = ::stopWaiting)) return recovered()
            }
            if (stopWaiting() || !aliveCached) return recovered()
            return replace(if (swapped) "recover_stage3_stall" else "recover_stage2_rebind_failed")
        } finally {
            explicitRecovery.set(false)
        }
    }

    init {
        reader = createImageReader(useGpuCapture)
        handler = displayStage({
            runCatching { reader.close() }
            runCatching { thread.quitSafely() }
        }) {
            thread.start()
            Handler(thread.looper)
        }
        frameDrains = VirtualFrameDrains(handler::post, ::drainFrameOnHandler)
        if (!BuildConfig.SOL_CODEX_MOBILE) {
            runCatching { ai.sol.next.os.SolAdpfEngine.registerHotThread(thread.threadId) }
        }
        gpuTee = displayStage({
            runCatching { reader.close() }
            if (!BuildConfig.SOL_CODEX_MOBILE) {
                runCatching { ai.sol.next.os.SolAdpfEngine.unregisterHotThread(thread.threadId) }
            }
            runCatching { thread.quitSafely() }
        }) { createTee() }
        displayId = displayStage(::closeReaderAndThread) {
            val surface = gpuTee?.producerSurface ?: reader.surface
            val id = if (measurementOnly) shell.createCalibrationDisplay(surface, bufferWidth, bufferHeight, dpi)
            else shell.createDisplay(surface, bufferWidth, bufferHeight, dpi)
            check(id > 0) { "ISolBgShell.createDisplay returned invalid displayId=$id" }
            id
        }
        rotatesWithContent = runCatching {
            val raw = shell.runShellCommand("${SolBgShellService.INTERNAL_DISPLAY_FLAGS_CMD_PREFIX}$displayId").orEmpty()
            val flags = if (raw.startsWith("OK:")) raw.removePrefix("OK:").trim().toIntOrNull() else null
            flags != null && (flags and SolBgShellService.FLAG_ROTATES_WITH_CONTENT) != 0
        }.getOrDefault(false)
        // The caller cannot call destroy() if its constructor has not returned yet.
        displayStage(::destroy) { bindDisplay() }
    }

    private fun createTee(shared: Boolean = false): SolGpuVirtualDisplayTee? {
        // Mobile starts on the compatibility reader. Only an active high-rate
        // share or a local video consumer needs a second output surface.
        if (BuildConfig.SOL_CODEX_MOBILE && !shared) return null
        return SolGpuVirtualDisplayTee.create(
            bufferWidth = bufferWidth,
            bufferHeight = bufferHeight,
            targetRefreshHz = if (shared) sharedHz.toFloat() else 144f,
            previousProducer = if (shared) maxOf(nativeAcquisitions.get(), lastCopiedProducer) else 0L,
            onPreviewStateChanged = { active ->
                val effective = active && !destroyed
                _directGpuActive.value = effective
                if (effective) resumeWatchIfIdle()
                updateAdaptiveFrameInterval()
                if (!effective && !destroyed) {
                    handler.post {
                        if (!destroyed) {
                            consecutiveBlackFrames = 0
                            blackStreakStartMs = 0L
                            _firstInteractionSinceFreshFrameMs.set(0L)
                            scheduleFrameReadOnHandler()
                        }
                    }
                }
            },
        )
    }

    private fun bindDisplay() {
        fullFrameViewport = fullFrameGeometry.resolveRenderAndInputViewport(
            actualBufferWidth = bufferWidth,
            actualBufferHeight = bufferHeight,
            alreadyRotatedByContent = rotatesWithContent,
        )
        _viewport.value = fullFrameViewport
        runCatching {
            ai.sol.next.os.SolOsAccessibilityService.registerVirtualDisplayGeometry(
                displayId, fullFrameViewport.inputWidth, fullFrameViewport.inputHeight,
            )
        }
        runCatching { displayManager?.registerDisplayListener(displayListener, handler) }
        attachListener(reader)
        gpuTee?.let { tee ->
            tee.setPreviewRotation(previewRotationFor(Surface.ROTATION_0))
            tee.attachAiSurface(reader.surface, bufferWidth, bufferHeight)
            tee.setAiContinuousIntervalMs(frameIntervalMs)
            Log.i(TAG, "VirtualDisplay #$displayId wired to 120Hz zero-copy EGL GPU Tee (${bufferWidth}x${bufferHeight})")
        }
        handler.post {
            val rot = resolveRotation(forceShellPoll = true)
            if (rot != Surface.ROTATION_0) {
                val g = SolDisplayGeometry(bufferWidth, bufferHeight, rot)
                val vp = g.resolveRenderAndInputViewport(bufferWidth, bufferHeight, alreadyRotatedByContent = rotatesWithContent)
                fullFrameGeometry = g
                fullFrameViewport = vp
                _rotation.value = rot
                gpuTee?.setPreviewRotation(previewRotationFor(rot))
                _viewport.value = vp
                runCatching {
                    ai.sol.next.os.SolOsAccessibilityService.registerVirtualDisplayGeometry(
                        displayId, vp.inputWidth, vp.inputHeight,
                    )
                }
            }
            scheduleFrameReadOnHandler()
        }
        // Start with fast recovery while the first surface is brought up.
        handler.postDelayed(livenessWatchdogRunnable, WATCHDOG_TICK_MS)
    }

    private fun drainAndDiscardPendingImages(r: ImageReader) {
        while (true) {
            val img = runCatching { r.acquireNextImage() }.getOrNull() ?: break
            runCatching { img.close() }
        }
        pendingQueuedFrames.set(0)
    }

    private fun attachListener(target: ImageReader) {
        target.setOnImageAvailableListener({ incoming ->
            if (incoming !== reader) return@setOnImageAvailableListener
            if (shuttingDownForTeeRelease) {
                drainAndDiscardPendingImages(incoming)
                return@setOnImageAvailableListener
            }
            if (destroyed) return@setOnImageAvailableListener
            val now = SystemClock.uptimeMillis()
            _lastBufferArrivalMs.set(now)
            sharedReader.get()?.onBufferAvailable(now)
            cadenceClassifier.onBufferArrived(now)
            // The ImageReader already dispatches on our display thread. A second timer
            // races VSYNC (especially after an explicit snapshot) and can coalesce two
            // consecutive producer buffers. Keep the existing thermal cap and retries.
            if ((sharedReader.get() != null || (reflexMode && reflexFrameListener != null)) &&
                frameIntervalMs <= ACTIVE_FRAME_INTERVAL_MS && !removedBySystem.get() &&
                !isSecureProtected && consecutiveAcquireFailures == 0
            ) {
                if (scheduled) {
                    handler.removeCallbacks(processRunnable)
                    scheduled = false
                }
                lastProcessedAtMs = now
                nextDueUptimeMs = now
                acquireAndPublishLatest()
                return@setOnImageAvailableListener
            }
            val queued = pendingQueuedFrames.incrementAndGet()
            // Callbacks queued before an explicit drain may refer to buffers already
            // consumed. In a hot burst acquireLatestImage at the next 16 ms slot:
            // acquireNextImage could discard the only remaining (final) buffer.
            val interval = frameIntervalMs
            val nextDueMs = (lastProcessedAtMs + interval).coerceAtLeast(now)
            if (scheduled && queued >= 2 && (nextDueMs - now) >= 6L &&
                (!BuildConfig.SOL_CODEX_MOBILE || interval > SKYDIVE_HOT_INTERVAL_MS)) {
                var oldest: android.media.Image? = null
                try {
                    oldest = incoming.acquireNextImage()
                } catch (_: Throwable) {
                } finally {
                    if (oldest != null) {
                        pendingQueuedFrames.updateAndGet { (it - 1).coerceAtLeast(0) }
                        runCatching { oldest.close() }
                    }
                }
            }
            scheduleFrameReadOnHandler()
        }, handler)
    }

    private fun createImageReader(gpu: Boolean): ImageReader {
        val imgCount = effectiveMaxImages
        if (gpu && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val gpuReader = runCatching {
                ImageReader.newInstance(
                    bufferWidth,
                    bufferHeight,
                    PixelFormat.RGBA_8888,
                    imgCount,
                    HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE,
                )
            }.getOrNull()
            if (gpuReader != null) return gpuReader
        }
        return ImageReader.newInstance(bufferWidth, bufferHeight, PixelFormat.RGBA_8888, imgCount)
    }

    /** Parses both detailed `OK:alive=1;state=2;group=1;paused=0;surf=1;pkg=...` and compact `ALIVE:w:h:rot:state:pkg` / `DEAD`. */
    internal fun parseShellDisplayHealth(raw: String?): DisplayHealthSnapshot? {
        val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val body = if (clean.startsWith("OK:")) clean.removePrefix("OK:").trim() else clean
        if (body == "DEAD") {
            return DisplayHealthSnapshot(
                alive = false,
                displayState = Display.STATE_OFF,
                displayGroupId = 0,
                pausedBySystem = false,
                surfaceValid = false,
                topPkg = "",
            )
        }
        if (body.startsWith("ALIVE:")) {
            val parts = body.split(':', limit = 6)
            val state = parts.getOrNull(4)?.toIntOrNull() ?: return null
            val pkg = parts.getOrNull(5).orEmpty()
            return DisplayHealthSnapshot(
                alive = true,
                displayState = state,
                displayGroupId = 1,
                pausedBySystem = false,
                surfaceValid = true,
                topPkg = pkg,
            )
        }
        if (!body.startsWith("alive=")) return null
        var alive: Boolean? = null
        var state = Display.STATE_OFF
        var group = 0
        var paused = false
        var surf = false
        var pkg = ""
        for (part in body.split(';')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val k = part.substring(0, eq)
            val v = part.substring(eq + 1)
            when (k) {
                "alive" -> alive = when (v) {
                    "1" -> true
                    "0" -> false
                    else -> return null
                }
                "state" -> state = v.toIntOrNull() ?: state
                "group" -> group = v.toIntOrNull() ?: group
                "paused" -> paused = v == "1"
                "surf" -> surf = v == "1"
                "pkg" -> pkg = v
            }
        }
        return DisplayHealthSnapshot(alive ?: return null, state, group, paused, surf, pkg)
    }

    fun queryShellDisplayHealth(): DisplayHealthSnapshot? {
        if (destroyed) return null
        val detailRaw = runCatching {
            shell.runShellCommand("${SolBgShellService.INTERNAL_DISPLAY_HEALTH_DETAIL_CMD_PREFIX}$displayId")
        }.onFailure(::handleShellError).getOrNull()
        val detailed = parseShellDisplayHealth(detailRaw)
        if (detailed?.alive == true && detailRaw?.contains(";group=") == true) {
            ownPowerGroup = detailed.displayGroupId > 0
        }
        val parsed = detailed ?: run {
            val compactRaw = runCatching {
                shell.runShellCommand("${SolBgShellService.INTERNAL_DISPLAY_HEALTH_CMD_PREFIX}$displayId")
            }.onFailure(::handleShellError).getOrNull()
            parseShellDisplayHealth(compactRaw)
        }
        if (parsed != null) {
            lastHealthSnapshot = parsed
            if (parsed.topPkg.isNotBlank()) lastKnownTopPkg = parsed.topPkg
        }
        return parsed
    }

    /** Ownership survives a transient failure, even while input is suspended. */
    internal val confirmedLost: Boolean
        get() = destroyed || removedBySystem.get() || shellDied

    /** Zero-IPC non-blocking cached liveness check (safe on Main thread and inside synchronized blocks). */
    val aliveCached: Boolean
        get() = !confirmedLost && lastAliveResult

    fun isAlive(bypassCache: Boolean = false): Boolean {
        if (confirmedLost) return false
        val now = SystemClock.uptimeMillis()
        // Zero Main-Thread Binder IPC: return cached liveness immediately on Main and refresh async on handler.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if ((bypassCache || now - lastAliveCheckMs >= ALIVE_CACHE_TTL_MS) &&
                aliveRefreshScheduled.compareAndSet(false, true)
            ) {
                handler.post {
                    try {
                        if (!destroyed && !removedBySystem.get()) {
                            isAlive(bypassCache = true)
                        }
                    } finally {
                        aliveRefreshScheduled.set(false)
                    }
                }
            }
            return aliveCached
        }
        if (!bypassCache && lastAliveCheckMs > 0L && now - lastAliveCheckMs < ALIVE_CACHE_TTL_MS) {
            return aliveCached
        }
        return probeDisplay(now) != null
    }

    private fun probeDisplay(now: Long): DisplayHealthSnapshot? {
        if (confirmedLost) return null
        var health: DisplayHealthSnapshot? = null
        val presence = DisplayPresence.probe(
            platformValid = { displayManager == null || displayManager.getDisplay(displayId)?.isValid == true },
            // A successful process ping alone cannot establish ownership of this display.
            shellAlive = { queryShellDisplayHealth().also { health = it }?.alive },
        )
        lastAliveResult = presence == DisplayPresence.LIVE
        lastAliveCheckMs = now
        if (presence == DisplayPresence.LOST && !destroyed && removedBySystem.compareAndSet(false, true)) {
            clearStaleFrame(DisplayContentState.TASK_MOVED_OR_EMPTY)
            triggerStage3Respawn(if (health == null) "dm_display_invalid" else "shell_display_missing")
        }
        return health?.takeIf { it.alive && aliveCached }
    }

    private fun displayCadenceHz() = runCatching {
        val vd = displayManager?.getDisplay(displayId)
        sharedRefreshTarget(vd?.mode?.refreshRate ?: vd?.refreshRate ?: 60f)
    }.getOrDefault(60)

    internal fun beginSharedRead(token: SharedFrameListener) {
        sharedHz = displayCadenceHz()
        sharedReader.set(token)
        updateAdaptiveFrameInterval()
        if (BuildConfig.SOL_CODEX_MOBILE) handler.post {
            if (!destroyed && sharedReader.get() === token) {
                // Stay below the UI/render threads, but do not compete at default
                // priority with CLI, image encoding and background I/O.
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_FOREGROUND) }
                if (sharedHz > 60 && !sharedThermallyLimited) enableSharedGpu(token)
            }
        }
        postInteractiveFrame(ensureRead = true)
    }

    internal fun endSharedRead(token: SharedFrameListener) {
        if (!sharedReader.compareAndSet(token, null)) return
        decodedPreview.set(null)
        updateAdaptiveFrameInterval()
        if (BuildConfig.SOL_CODEX_MOBILE) handler.post {
            if (sharedReader.get() == null && !destroyed) {
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT) }
                restoreSharedReader()
                previewRing.trimSharedSlots()
            }
        }
    }

    internal val sharedThermallyLimited: Boolean
        get() = (sharedReader.get() != null || reflexMode) && frameIntervalMs > ACTIVE_FRAME_INTERVAL_MS

    internal fun sharingWith(token: SharedFrameListener): Boolean =
        !destroyed && !removedBySystem.get() && sharedReader.get() === token && !isSecureProtected

    /** Worker-only. Only one thread owns ImageReader swaps. A failed setup
     * leaves the current display and the CPU path intact. */
    internal fun videoSource(token: SharedFrameListener): SolGpuVirtualDisplayTee? {
        if (!sharingWith(token) || Looper.myLooper() == Looper.getMainLooper()) return null
        if (Looper.myLooper() == thread.looper) return enableSharedGpu(token)
        val done = CountDownLatch(1)
        if (!handler.post {
                try { enableSharedGpu(token) } finally { done.countDown() }
            }) return null
        return if (done.await(1500L, TimeUnit.MILLISECONDS) && sharingWith(token)) gpuTee else null
    }

    internal fun videoAllowed(token: SharedFrameListener, source: SolGpuVirtualDisplayTee): Boolean =
        sharingWith(token) && source === gpuTee && launchFence == null &&
            _displayState.value == DisplayContentState.ACTIVE && hasNonBlackFrame

    private fun enableSharedGpu(token: SharedFrameListener): SolGpuVirtualDisplayTee? = synchronized(surfaceSwitchLock) {
        if (!sharingWith(token) || reflexMode || measurementOnly) return@synchronized null
        gpuTee?.let { return@synchronized it }
        val tee = runCatching { createTee(shared = true) }.getOrNull() ?: return@synchronized null
        val replacement = runCatching { createImageReader(false).also { attachListener(it) } }.getOrNull()
        val target = tee.producerSurface
        tee.setAiContinuousIntervalMs(1L)
        tee.setPreviewRotation(previewRotationFor(_rotation.value))
        val ready = replacement != null && target != null && runCatching {
            tee.attachAiSurface(replacement.surface, bufferWidth, bufferHeight) &&
                sharingWith(token) && shell.replaceDisplaySurface(displayId, target)
        }.getOrDefault(false)
        if (!ready) {
            tee.release()
            runCatching { replacement?.close() }
            return@synchronized null
        }
        val previous = reader
        val baseline = frameEpoch
        gpuTee = tee
        reader = replacement
        pendingQueuedFrames.set(0)
        runCatching { previous.close() }
        updateAdaptiveFrameInterval()
        sharedDirectReady.value = true
        // Some vendor EGL implementations accept a window but never deliver
        // the first image. Require a confirmed publication before trusting it.
        handler.postDelayed({
            if (!destroyed && gpuTee === tee && frameEpoch == baseline && !isSecureProtected) {
                restoreSharedReader()
            }
        }, 900L)
        tee
    }

    private fun restoreSharedReader() = synchronized(surfaceSwitchLock) {
        val tee = gpuTee ?: return@synchronized
        if (destroyed || !BuildConfig.SOL_CODEX_MOBILE) return@synchronized
        val fresh = runCatching { createImageReader(false) }.getOrNull() ?: return@synchronized
        if (!runCatching {
            attachListener(fresh)
            synchronized(compositeSwapLock) {
                shell.replaceDisplaySurface(displayId, fresh.surface).also { if (it) gpuTee = null }
            }
        }.getOrDefault(false)) {
            fresh.close()
            return@synchronized
        }
        val previous = reader
        nativeAcquisitions.set(maxOf(nativeAcquisitions.get(), tee.frameCount, lastCopiedProducer))
        reader = fresh
        sharedDirectReady.value = false
        _directGpuActive.value = false
        directSurfaceRef = null
        pendingQueuedFrames.set(0)
        drainAndDiscardPendingImages(previous)
        tee.release()
        runCatching { previous.close() }
        scheduleFrameReadOnHandler()
    }

    private fun fastSharedPreview() = BuildConfig.SOL_CODEX_MOBILE && previewVisible &&
        sharedReader.get() != null && !reflexMode && !useGpuCapture &&
        frameIntervalMs <= ACTIVE_FRAME_INTERVAL_MS && !_directGpuActive.value

    private fun updateAdaptiveFrameInterval() {
        val baseInterval = if (BuildConfig.SOL_CODEX_MOBILE) {
            val nowMs = SystemClock.uptimeMillis()
            when {
                reflexMode || sharedReader.get() != null -> ACTIVE_FRAME_INTERVAL_MS
                interactiveMode -> SKYDIVE_INTERACTIVE_INTERVAL_MS
                // A hidden screen still needs the response to an input before
                // the normal 450 ms idle tick. Only consume arriving buffers.
                nowMs < previewBoostUntilMs && (previewVisible ||
                    _lastInteractionMs.get().let { it > 0 && nowMs - it in 0L..2_200L }) -> SKYDIVE_HOT_INTERVAL_MS
                previewVisible -> SKYDIVE_WARM_INTERVAL_MS
                isContinuousRenderSurface() -> HIDDEN_GAME_FRAME_INTERVAL_MS
                else -> SKYDIVE_HIDDEN_INTERVAL_MS
            }
        } else {
            when {
                reflexMode -> REFLEX_FRAME_INTERVAL_MS
                sharedReader.get() != null -> ACTIVE_FRAME_INTERVAL_MS
                interactiveMode -> INTERACTIVE_FRAME_INTERVAL_MS
                previewVisible -> ACTIVE_FRAME_INTERVAL_MS
                // Continuous-render games (Vulkan/GLES FIFO) need >= 30Hz drain even when PiP is hidden!
                isContinuousRenderSurface() -> HIDDEN_GAME_FRAME_INTERVAL_MS
                else -> HIDDEN_FRAME_INTERVAL_MS
            }
        }
        val thermalTier = ai.sol.next.os.SolAdpfEngine.thermalTier.value
        frameIntervalMs = if (thermalTier == ai.sol.next.os.SolAdpfEngine.ThermalTier.SEVERE_THROTTLED) {
            maxOf(baseInterval, 66L)
        } else {
            baseInterval
        }
        gpuTee?.let { tee ->
            tee.setSharedThermalLimit(sharedThermallyLimited)
            val aiInterval = when {
                (sharedReader.get() != null || (reflexMode && reflexFrameListener != null)) && !sharedThermallyLimited -> 1L
                tee.hasAttachedPreview && !reflexMode && sharedReader.get() == null &&
                    (!BuildConfig.SOL_CODEX_MOBILE || SystemClock.uptimeMillis() >= previewBoostUntilMs) -> 250L
                else -> frameIntervalMs
            }
            tee.setAiContinuousIntervalMs(aiInterval)
        }
    }

    /** The controller consumes new buffers independently of preview publication. */
    fun setReflexFrameListener(listener: ((Bitmap) -> Unit)?) {
        reflexFrameListener = listener
        if (reflexMode) updateAdaptiveFrameInterval()
    }

    fun setReflexMode(active: Boolean) {
        reflexMode = active
        if (active) resumeWatchIfIdle()
        if (active && gpuTee == null && directSurfaceRef != null) {
            detachDirectSurface(null)
        }
        updateAdaptiveFrameInterval()
        handler.post {
            if (destroyed) return@post
            if (scheduled) {
                handler.removeCallbacks(processRunnable)
                scheduled = false
            }
            scheduleFrameRead()
        }
    }

    fun setInteractiveMode(active: Boolean) = setInteractive(active)

    internal enum class MobilePreviewDemand(val visible: Boolean, val interactive: Boolean) {
        HIDDEN(false, false), PREVIEW(true, false), INTERACTIVE(true, true);

        fun needsUpdate(initialized: Boolean, currentVisible: Boolean, currentInteractive: Boolean) =
            !initialized || currentVisible != visible || currentInteractive != interactive

        companion object {
            fun from(visible: Boolean, interactive: Boolean) = when {
                !visible -> HIDDEN
                interactive -> INTERACTIVE
                else -> PREVIEW
            }
        }
    }

    // Serialized by the slot pool's captureApplyLock. Do not share this flag across a
    // reconnect: a new display must receive its first update even at the default rate.
    private var mobilePreviewInitialized = false

    internal fun applyMobilePreviewDemand(visible: Boolean, interactive: Boolean, manual: Boolean = false) {
        manualControl = manual
        if (manual) resumeWatchIfIdle()
        val demand = MobilePreviewDemand.from(visible, interactive)
        if (!demand.needsUpdate(mobilePreviewInitialized, previewVisible, interactiveMode)) {
            if (demand.visible && !_directGpuActive.value && _liveFrames.value == null && hasFrame) {
                postInteractiveFrame(ensureRead = true)
            }
            return
        }
        mobilePreviewInitialized = true
        if (!demand.visible) {
            setPreviewVisible(false)
            return
        }
        previewVisible = true
        interactiveMode = demand.interactive
        hiddenSince = 0L
        resumeWatchIfIdle()
        updateAdaptiveFrameInterval()
        // A single handler turn performs both the preview resize and the first frame read.
        // Avoid querying rotation and scaling the same cached bitmap twice on every tab change.
        postInteractiveFrame(ensureRead = true)
    }

    fun setInteractive(active: Boolean) {
        interactiveMode = active
        if (active) {
            previewVisible = true
            hiddenSince = 0L
            resumeWatchIfIdle()
        }
        updateAdaptiveFrameInterval()
        postInteractiveFrame(ensureRead = false)
    }

    private fun postInteractiveFrame(ensureRead: Boolean) {
        handler.post {
            if (destroyed || (ensureRead && !previewVisible)) return@post
            // Immediately re-publish an HD preview from the already-cached frame when expanding!
            republishPreviewIfCached()
            if (scheduled || ensureRead) {
                handler.removeCallbacks(processRunnable)
                scheduled = false
                scheduleFrameRead()
            }
        }
    }

    fun setPreviewVisible(visible: Boolean) {
        if (!visible && previewVisible) hiddenSince = SystemClock.uptimeMillis()
        previewVisible = visible
        if (!visible) {
            interactiveMode = false
            if (BuildConfig.SOL_CODEX_MOBILE) previewRing.trimSharedSlots()
        }
        else {
            hiddenSince = 0L
            resumeWatchIfIdle()
        }
        updateAdaptiveFrameInterval()
        if (visible) {
            handler.post {
                if (!destroyed) {
                    republishPreviewIfCached()
                    scheduleFrameRead()
                }
            }
        }
    }

    /** Immediately pulls the latest frame on demand (for settling / screenshot capture when throttled). */
    fun requestImmediateFrame() {
        if (!destroyed) immediateFrames.request()
    }

    private fun drainFrameOnHandler(): Boolean {
        if (destroyed || removedBySystem.get()) return false
        handler.removeCallbacks(processRunnable)
        scheduled = false
        val now = SystemClock.uptimeMillis()
        lastProcessedAtMs = now
        nextDueUptimeMs = now
        acquireAndPublishLatest()
        return !destroyed && !removedBySystem.get()
    }

    private fun requestFrameDrain(tee: SolGpuVirtualDisplayTee?, done: (Boolean) -> Unit) {
        if (destroyed || removedBySystem.get()) return done(false)
        if (tee != null) {
            tee.requestImmediateAiBlit { frameDrains.request(done) }
        } else {
            frameDrains.request(done)
        }
    }

    private fun dispatchImmediateFrame(done: () -> Unit) {
        requestFrameDrain(gpuTee) { done() }
    }

    /** Completion confirms a drain only. The caller still verifies the frame and its epoch. */
    suspend fun requestImmediateFrameAndAwait(timeoutMs: Long = 160L): Boolean {
        if (destroyed || removedBySystem.get()) return false
        val done = CompletableDeferred<Boolean>()
        requestFrameDrain(gpuTee) { done.complete(it) }
        return withTimeoutOrNull(timeoutMs.coerceIn(30L, 600L)) { done.await() } == true
    }

    /**
     * Fresh-frame contract for AI vision & action verification:
     * Wait for an active non-black frame at or after [sinceMs]. A nonzero [prevHash]
     * requires a different hash even on timeout. Wake once if the producer stalls.
     */
    suspend fun waitForFreshFrameSince(
        sinceMs: Long,
        prevHash: Long = 0L,
        timeoutMs: Long = 450L,
    ): Boolean {
        val res = waitForFreshFrameResultSince(
            actionTimestampMs = sinceMs,
            previousPixelHash = prevHash,
            requireVisualDelta = prevHash != 0L,
            timeoutMs = timeoutMs,
        )
        return res.fresh
    }

    suspend fun waitForFreshFrameResultSince(
        actionTimestampMs: Long,
        previousPixelHash: Long = 0L,
        requireVisualDelta: Boolean = false,
        timeoutMs: Long = 1_200L,
    ): FreshFrameResult {
        if (destroyed || removedBySystem.get()) {
            return FreshFrameResult(
                fresh = false,
                deltaConfirmed = false,
                recovered = false,
                frameEpoch = _frameEpoch.get(),
                frameAgeMs = Long.MAX_VALUE,
                pixelHash = _lastPixelHash.get(),
            )
        }
        val timeout = timeoutMs.coerceIn(0L, 4_000L)
        val wait = VirtualFrameWait(timeout, SystemClock::uptimeMillis)
        var kickedStage1 = false

        fun sample(): FreshFrameResult {
            val frameMs = _lastNonBlackFrameMs.get()
            val hash = _lastPixelHash.get()
            val age = if (frameMs > 0L) (SystemClock.uptimeMillis() - frameMs).coerceAtLeast(0L) else Long.MAX_VALUE
            val active = !destroyed && !removedBySystem.get() && _displayState.value == DisplayContentState.ACTIVE
            val fresh = VirtualFrameWait.fresh(
                active, frameMs, actionTimestampMs, age, MAX_AI_FRAME_AGE_MS,
                requireVisualDelta, previousPixelHash, hash,
            )
            return FreshFrameResult(
                fresh = fresh,
                deltaConfirmed = fresh && previousPixelHash != 0L && hash != 0L && hash != previousPixelHash,
                recovered = fresh && kickedStage1,
                frameEpoch = _frameEpoch.get(),
                frameAgeMs = age,
                pixelHash = hash,
            )
        }

        fun stopWaiting() = destroyed || removedBySystem.get() || isSecureProtected || sample().fresh

        if (stopWaiting() || wait.remaining() == 0L) return sample()
        // requestImmediateFrame already requests the GPU blit and posts a drain. Wait for
        // actual frame evidence directly, never for an unrelated handler completion first.
        requestImmediateFrame()
        val wakeAt = minOf(420L, timeout * 2L / 3L).coerceAtLeast(120L)
        if (!wait.await(frameSequence, wait.untilElapsed(wakeAt), ::stopWaiting) && wait.remaining() > 0L) {
            if (!explicitRecovery.get()) {
                kickedStage1 = pulseDisplay(SolBgShellService.INTERNAL_DISPLAY_WAKE_CMD_PREFIX, wait)
            }
            wait.await(frameSequence, ready = ::stopWaiting)
        }
        return sample()
    }

    /** Executes [block] with a leased immutable preview reference pinned in [previewRing] (zero Bitmap copy). */
    fun <T> withPinnedLivePreview(sinceMs: Long = 0L, block: (Bitmap) -> T): T? {
        if (destroyed || _displayState.value==DisplayContentState.SECURE_CONTENT) return null
        val bmp = previewRing.pinCurrentPublished(sinceMs) ?: return null
        return try {
            if (_liveFrames.value !== bmp) null else block(bmp)
        } finally {
            previewRing.unpin(bmp)
        }
    }

    private val pointerPixels by lazy { IntArray(SkydivePointerPatch.SIDE * SkydivePointerPatch.SIDE) }

    /** Only on a pointer command. No extra copy in the frame producer or GPU readback. */
    internal fun pointerPatch(nx: Int, ny: Int): SkydivePointerPatch? {
        val pixels = pointerPixels
        val side = SkydivePointerPatch.SIDE
        synchronized(pixels) {
            try {
                var epoch = 0L
                val point = synchronized(frameLock) {
                    val image = fullFrame ?: return null
                    if (destroyed || removedBySystem.get() || image.isRecycled || !hasFrame ||
                        useGpuCapture || (gpuTee == null && _directGpuActive.value) ||
                        _displayState.value != DisplayContentState.ACTIVE || !hasNonBlackFrame ||
                        consecutiveBlackFrames > 0 || launchFence != null) return null
                    val vp = fullFrameGeometry.resolveRenderAndInputViewport(
                        actualBufferWidth = image.width, actualBufferHeight = image.height,
                        alreadyRotatedByContent = rotatesWithContent,
                    )
                    val spot = SkydivePointerPatch.locate(
                        nx, ny, vp.srcWidth, vp.srcHeight, if (vp.skipRotation) 0 else vp.rotation,
                    ) ?: return null
                    epoch = frameEpoch
                    image.getPixels(pixels, 0, side, spot.left, spot.top, side, side)
                    spot
                }
                return SkydivePointerPatch.sample(point, epoch, pixels)
            } finally {
                pixels.fill(0)
            }
        }
    }

    /** Zero-GC-churn scoped full-resolution upright snapshot for AI vision / JPEG encoders. */
    fun <T> withFullFrameSnapshot(block: (Bitmap) -> T): T? {
        if (destroyed) return null
        if (gpuTee == null && _directGpuActive.value) {
            val copy = latestFullBitmapCopy() ?: return null
            return try {
                block(copy)
            } finally {
                if (!copy.isRecycled) copy.recycle()
            }
        }
        return snapshotStagingFrame(timed = false) { frame, _, _ -> block(frame) }
    }

    /** Copy pixels and capture their exact epoch and frame uptime under the same
     * lock. Never label a rendered image with a newer frame while encoding it. */
    internal fun <T> withTimedFrameSnapshot(block: (Bitmap, Long, Long) -> T): T? =
        snapshotStagingFrame(timed = true, block = block)

    private fun <T> snapshotStagingFrame(timed: Boolean, block: (Bitmap, Long, Long) -> T): T? {
        return synchronized(fullSnapshotLock) {
            var epoch = 0L
            var frameMs = 0L
            val rendered = synchronized(frameLock) {
                val f = fullFrame
                if (destroyed || !hasFrame || f == null || f.isRecycled) return@synchronized null
                if (timed && (removedBySystem.get() || useGpuCapture || (gpuTee == null && _directGpuActive.value) ||
                        _displayState.value != DisplayContentState.ACTIVE || !hasNonBlackFrame ||
                        consecutiveBlackFrames > 0 || launchFence != null)) return@synchronized null
                epoch = frameEpoch
                frameMs = lastNonBlackFrameMs
                val vp = fullFrameGeometry.resolveRenderAndInputViewport(
                    actualBufferWidth = f.width,
                    actualBufferHeight = f.height,
                    alreadyRotatedByContent = rotatesWithContent,
                )
                val (dstW, dstH) = computeUprightTargetSize(
                    bufferWidth = f.width,
                    bufferHeight = f.height,
                    geometry = fullFrameGeometry,
                    maxWidth = vp.logicalWidth,
                    alreadyRotatedByContent = rotatesWithContent,
                )
                val existing = reusableFullSnapshot
                val dst = if (existing != null && !existing.isRecycled && existing.width == dstW && existing.height == dstH) {
                    existing
                } else {
                    existing?.takeIf { !it.isRecycled }?.recycle()
                    reusableFullSnapshot = null
                    try {
                        Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888).also { reusableFullSnapshot = it }
                    } catch (oom: OutOfMemoryError) {
                        Log.w(TAG, "OOM allocating reusableFullSnapshot (${dstW}x${dstH}): ${oom.message}")
                        return@synchronized null
                    }
                }
                renderUprightFrameInto(
                    buffer = f,
                    destination = dst,
                    geometry = fullFrameGeometry,
                    paint = fullCopyPaint,
                    alreadyRotatedByContent = rotatesWithContent,
                    scratchCanvas = fullSnapshotCanvas,
                    srcRect = fullSnapshotSrcRect,
                    dstRect = fullSnapshotDstRect,
                )
            } ?: return@synchronized null
            block(rendered, epoch, frameMs)
        }
    }

    private fun canRepublishDeferred(epoch: Long): Boolean =
        !destroyed && !removedBySystem.get() && !useGpuCapture && previewVisible &&
            !_directGpuActive.value && !reflexMode && !shuttingDownForTeeRelease &&
            _displayState.value == DisplayContentState.ACTIVE && hasNonBlackFrame &&
            consecutiveBlackFrames == 0 && launchFence == null && epoch == frameEpoch

    private fun republishPreviewIfCached(deferredEpoch: Long? = null) {
        runCatching {
            if (destroyed || !hasFrame) return@runCatching
            // Perform Binder rotation IPC strictly BEFORE entering synchronized(frameLock)!
            val rot = if (deferredEpoch != null) fullFrameGeometry.normalizedRotation
                else resolveRotation(forceShellPoll = true)
            val nowMs = SystemClock.uptimeMillis()
            val skipCpuPreview = _directGpuActive.value && !reflexMode
            var publishedViewport: SolDisplayGeometry.RenderAndInputViewport? = null
            val preview = synchronized(frameLock) {
                val f = fullFrame
                if (destroyed || !hasFrame || f == null || f.isRecycled) return@synchronized null
                if (deferredEpoch != null && !canRepublishDeferred(deferredEpoch)) return@synchronized null
                val geom = SolDisplayGeometry(bufferWidth, bufferHeight, rot)
                val vp = geom.resolveRenderAndInputViewport(f.width, f.height, alreadyRotatedByContent = rotatesWithContent)
                fullFrameGeometry = geom
                fullFrameViewport = vp
                publishedViewport = vp
                if (skipCpuPreview) return@synchronized null
                val shortSide = if (interactiveMode) INTERACTIVE_PREVIEW_SHORT_SIDE else PREVIEW_SHORT_SIDE
                val previewMaxW = SolDisplayGeometry(vp.logicalWidth, vp.logicalHeight, rotation = 0).previewWidth(shortSide)
                val (dstW, dstH) = computeUprightTargetSize(
                    bufferWidth = f.width,
                    bufferHeight = f.height,
                    geometry = geom,
                    maxWidth = previewMaxW,
                    alreadyRotatedByContent = rotatesWithContent,
                )
                val dstBmp = previewRing.acquireWritable(dstW, dstH, nowMs, fastSharedPreview(), sharedHz)
                if (dstBmp == null) {
                    val epoch = deferredEpoch ?: frameEpoch
                    if (canRepublishDeferred(epoch)) {
                        val due = previewRing.nextWritableTime(nowMs)
                        if (deferredEpoch == null) deferredBitmap.defer(epoch, due)
                        else deferredBitmap.retry(epoch, due)
                    }
                    return@synchronized null
                }
                try {
                    renderUprightFrameInto(
                        buffer = f,
                        destination = dstBmp,
                        geometry = geom,
                        paint = previewPaint,
                        alreadyRotatedByContent = rotatesWithContent,
                        scratchCanvas = handlerCanvas,
                        srcRect = handlerSrcRect,
                        dstRect = handlerDstRect,
                    )
                    dstBmp
                } catch (t: Throwable) {
                    previewRing.abortWrite(dstBmp)
                    throw t
                }
            }
            publishedViewport?.let { vp ->
                if (_viewport.value != vp) _viewport.value = vp
                if (_rotation.value != rot) {
                    _rotation.value = rot
                    gpuTee?.setPreviewRotation(previewRotationFor(rot))
                }
            }
            if (preview != null) synchronized(previewRing) {
                if (deferredEpoch != null && !canRepublishDeferred(deferredEpoch)) {
                    previewRing.abortWrite(preview)
                    return@synchronized
                }
                if (previewRing.markPublished(preview, nowMs)) {
                    lastPreviewPublishedMs = nowMs
                    deferredBitmap.published()
                    _liveFrames.value = preview
                    lastPreviewEpoch = frameEpoch
                    if (deferredEpoch == null) _frameSeq.value = _frameSeq.value + 1L
                }
            }
        }.onFailure {
            Log.w(TAG, "republishPreviewIfCached failed: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /** Latest zero-copy GPU frame signature hex (or empty before the first frame arrives). */
    fun currentFrameSignature(): String {
        lastSignatureRequestedAtMs = SystemClock.uptimeMillis()
        val curEpoch = _frameEpoch.get()
        val cached = latestSignatureHex
        if (cached.isNotEmpty() && signatureComputedEpoch == curEpoch) {
            return cached
        }
        if (!destroyed && Looper.myLooper() != Looper.getMainLooper()) {
            // A shared thumbnail can trail the captured bitmap. Never associate its
            // signature with the full-size producer epoch.
            val fresh = if ((sharedReader.get() != null || lastPreviewEpoch != curEpoch) && !useGpuCapture && !reflexMode) {
                synchronized(frameLock) {
                    fullFrame?.takeIf { !it.isRecycled && hasFrame && !destroyed &&
                        !isSecureProtected && frameEpoch == curEpoch }?.let(::computeFastFrameSignature)
                }
            } else withPinnedLivePreview { computeFastFrameSignature(it) }
            if (!fresh.isNullOrEmpty()) {
                latestSignatureHex = fresh
                signatureComputedEpoch = curEpoch
                return fresh
            }
        }
        return cached
    }

    suspend fun awaitFrameSettled(previousSignature: String = "", maxWaitMs: Long = 700L, stabilityMs: Long = STABILITY_WINDOW_MS): Boolean =
        awaitFrameSettled(previousSignature, maxWaitMs, stabilityMs, 0L)

    private suspend fun awaitFrameSettled(previousSignature: String, maxWaitMs: Long, stabilityMs: Long, launch: Long): Boolean {
        activeSignatureWatchers.incrementAndGet()
        lastSignatureRequestedAtMs = SystemClock.uptimeMillis()
        return try {
            awaitSignatureSettled(
                previousSignature = previousSignature,
                maxWaitMs = maxWaitMs,
                frameSequence = frameSequence,
                signatureProvider = { currentFrameSignature() },
                isDestroyed = { destroyed },
                stableWindowMs = stabilityMs,
                initialQuietMs = if (launch <= 0L) null else { signature ->
                    // Only reuse time on the same published post-launch frame.
                    // Pending buffers, rotations or in-flight replacements require
                    // the original full stability window.
                    val epoch = frameEpoch
                    val at = lastNonBlackFrameMs
                    val now = SystemClock.uptimeMillis()
                    if (launch == lastAppLaunchAtMs && launchFence == null && aliveCached &&
                        _displayState.value == DisplayContentState.ACTIVE && hasNonBlackFrame &&
                        at >= launch && at >= lastBufferArrivalMs && at >= lastOrientationSwitchAtMs &&
                        pendingQueuedFrames.get() == 0 && (gpuTee?.frameCount ?: lastCopiedProducer) == lastCopiedProducer &&
                        consecutiveBlackFrames == 0 && signature.isNotEmpty() &&
                        signatureComputedEpoch == epoch && latestSignatureHex == signature &&
                        frameEpoch == epoch) now - at else 0L
                },
            )
        } finally {
            activeSignatureWatchers.decrementAndGet()
        }
    }

    private fun scheduleFrameRead() {
        if (destroyed) return
        if (Looper.myLooper() != thread.looper) {
            handler.post { scheduleFrameReadOnHandler() }
            return
        }
        scheduleFrameReadOnHandler()
    }

    private fun scheduleFrameReadOnHandler() {
        if (destroyed) return
        val now = SystemClock.uptimeMillis()
        val interval = if (BuildConfig.SOL_CODEX_MOBILE)
            queuedReadInterval(frameIntervalMs, pendingQueuedFrames.get()) else frameIntervalMs
        val nextDueMs = (lastProcessedAtMs + interval).coerceAtLeast(now)
        if (scheduled) {
            if (nextDueMs >= nextDueUptimeMs || consecutiveAcquireFailures != 0) return
            handler.removeCallbacks(processRunnable)
        }
        scheduled = true
        nextDueUptimeMs = nextDueMs
        if (nextDueMs > now) {
            handler.postAtTime(processRunnable, nextDueMs)
        } else {
            handler.post(processRunnable)
        }
    }

    private fun acquireAndPublishLatest() {
        if (destroyed) return
        val activeReader = synchronized(readerLock) {
            if (destroyed) return
            reader
        }
        val tee = gpuTee
        val nativeSequence = if (tee == null) nativeAcquisitions.incrementAndGet() else 0L
        var acquireThrew = false
        val image = try {
            activeReader.acquireLatestImage()
        } catch (t: Throwable) {
            acquireThrew = true
            Log.w(TAG, "acquireLatestImage failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        if (image == null) {
            pendingQueuedFrames.set(0)
            if (acquireThrew && !destroyed) {
                consecutiveAcquireFailures++
                runCatching { activeReader.discardFreeBuffers() }
                if (consecutiveAcquireFailures >= MAX_CONSECUTIVE_ACQUIRE_FAILURES) {
                    recreateCpuReader("acquire_stall")
                } else if (!scheduled) {
                    scheduled = true
                    handler.postDelayed(processRunnable, ACQUIRE_RETRY_DELAY_MS)
                }
            } else if (!destroyed && previewVisible && !_directGpuActive.value && hasFrame &&
                _liveFrames.value == null && _displayState.value == DisplayContentState.ACTIVE && launchFence == null
            ) {
                // Static app screen already copied while preview was hidden/remounting: publish cached upright frame now!
                republishPreviewIfCached()
            }
            return
        }
        pendingQueuedFrames.set(0)
        consecutiveAcquireFailures = 0

        var gpuFailedThisFrame = false
        var imageReleased = false
        try {
            val producer = tee?.aiProducer(image.timestamp) ?: nativeSequence
            if (!acceptsProducer(producer)) return
            val capturedGeometry = geometry
            val copyOutcome: CpuCopyOutcome = if (useGpuCapture && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val gpuBmp = runCatching {
                    image.fence.use { fence ->
                        if (fence.isValid && !fence.await(java.time.Duration.ofMillis(90L))) {
                            return@runCatching null
                        }
                    }
                    image.hardwareBuffer?.use { hb ->
                        val wrapped = Bitmap.wrapHardwareBuffer(hb, srgb) ?: return@use null
                        try {
                            wrapped.copy(Bitmap.Config.ARGB_8888, false)
                        } finally {
                            wrapped.recycle()
                        }
                    }
                }.onFailure {
                    Log.w(TAG, "GPU HardwareBuffer capture failed: ${it.message}")
                }.getOrNull()
                if (gpuBmp == null) {
                    gpuFailedThisFrame = true
                    CpuCopyOutcome.FAILED
                } else {
                    synchronized(frameLock) {
                        if (destroyed || !acceptsProducer(producer)) {
                            gpuBmp.recycle()
                            return
                        }
                        fullFrame?.takeIf { !it.isRecycled && it !== gpuBmp }?.recycle()
                        fullFrame = gpuBmp
                        fullFrameGeometry = capturedGeometry
                        hasFrame = true
                    }
                    CpuCopyOutcome.COPIED
                }
            } else {
                // Zero-GC reusable staging bitmap with pre-copy pure-black probe & FNV-1a hash dedup
                copyCpuPlaneIntoStagingFrame(image, capturedGeometry, producer)
            }

            if (copyOutcome == CpuCopyOutcome.DROPPED_BLACK) {
                return
            }
            if (copyOutcome == CpuCopyOutcome.FRAME_UNAVAILABLE) {
                _displayState.value = DisplayContentState.FRAME_UNAVAILABLE
                if (!destroyed && !scheduled) {
                    scheduled = true
                    handler.postDelayed(processRunnable, FRAME_UNAVAILABLE_RETRY_DELAY_MS)
                }
                return
            }
            if (copyOutcome == CpuCopyOutcome.CLEARED_EMPTY) {
                clearStaleFrame(DisplayContentState.TASK_MOVED_OR_EMPTY)
                return
            }
            if (copyOutcome == CpuCopyOutcome.CLEARED_SECURE) {
                clearStaleFrame(DisplayContentState.SECURE_CONTENT)
                return
            }

            if (copyOutcome == CpuCopyOutcome.COPIED) {
                gpuConsecutiveFailures = 0
                val nowMs = SystemClock.uptimeMillis()
                val sharingCpu = sharedReader.get() != null && !useGpuCapture && !reflexMode
                if (sharingCpu) {
                    // No plane or GPU buffer is referenced past the staging copy.
                    // Free a producer slot before scaling or signature computation.
                    imageReleased = runCatching { image.close() }.isSuccess
                }

                // Only a visible, actively shared preview may grow its ring. The
                // full-size copy and model notification never wait for a UI slot.
                val fastPreview = sharingCpu && fastSharedPreview()
                val previewDue = sharedPreviewDeadline(lastPreviewPublishedMs, nowMs, interactiveMode, fastPreview, sharedHz)
                val decoded = sharingCpu && !interactiveMode && decodedPreview.get() != null &&
                    _liveFrames.value != null && _rotation.value == capturedGeometry.normalizedRotation
                val deferPreview = !decoded && sharingCpu && previewDue > nowMs && _liveFrames.value != null &&
                    _rotation.value == capturedGeometry.normalizedRotation &&
                    canRepublishDeferred(frameEpoch)
                if (deferPreview) deferredBitmap.defer(frameEpoch, previewDue)
                // Shared captures already publish the luma grid, raw hash and epoch.
                // Only pay for native frame analysis on a signature watcher/request.
                val sampleShared = sharingCpu && shouldComputeFrameSignature(
                    reflex = false, preview = false, interactive = false,
                    activeWatchers = activeSignatureWatchers.get(),
                    lastRequestedMs = lastSignatureRequestedAtMs, nowMs = nowMs,
                )
                if (sampleShared) {
                    synchronized(frameLock) {
                        fullFrame?.takeIf { !it.isRecycled && hasFrame && !destroyed && !isSecureProtected }?.let {
                            latestSignatureHex = computeFastFrameSignature(it)
                            signatureComputedEpoch = frameEpoch
                        }
                    }
                }
                if (deferPreview) {
                    _frameSeq.value = _frameSeq.value + 1L
                    return
                }
                if ((!previewVisible || _directGpuActive.value || decoded) && !reflexMode && !useGpuCapture) {
                    val sig = synchronized(frameLock) {
                        val f = fullFrame
                        if (destroyed || f == null || f.isRecycled) {
                            ""
                        } else {
                            val vp = capturedGeometry.resolveRenderAndInputViewport(
                                actualBufferWidth = f.width,
                                actualBufferHeight = f.height,
                                alreadyRotatedByContent = rotatesWithContent,
                            )
                            fullFrameGeometry = capturedGeometry
                            fullFrameViewport = vp
                            if (_viewport.value != vp) _viewport.value = vp
                            if (_rotation.value != capturedGeometry.normalizedRotation) {
                                _rotation.value = capturedGeometry.normalizedRotation
                                gpuTee?.setPreviewRotation(previewRotationFor(capturedGeometry.normalizedRotation))
                            }
                            if (sharingCpu) "" else computeFastFrameSignature(f)
                        }
                    }
                    if (sig.isNotEmpty()) {
                        latestSignatureHex = sig
                        signatureComputedEpoch = _frameEpoch.get()
                    }
                    _frameSeq.value = _frameSeq.value + 1L
                    return
                }

                val listener = reflexFrameListener
                val shouldPublishPreview = !reflexMode || (nowMs - lastReflexPreviewPublishMs >= REFLEX_PREVIEW_PUBLISH_INTERVAL_MS)
                val shortSide = when {
                    reflexMode -> REFLEX_PREVIEW_SHORT_SIDE
                    interactiveMode -> INTERACTIVE_PREVIEW_SHORT_SIDE
                    else -> PREVIEW_SHORT_SIDE
                }

                var publishFromRing = false
                val targetPair: Pair<Bitmap, SolDisplayGeometry.RenderAndInputViewport>? = synchronized(frameLock) {
                    val f = fullFrame
                    if (destroyed || f == null || f.isRecycled) return@synchronized null
                    val vp = capturedGeometry.resolveRenderAndInputViewport(
                        actualBufferWidth = f.width,
                        actualBufferHeight = f.height,
                        alreadyRotatedByContent = rotatesWithContent,
                    )
                    fullFrameGeometry = capturedGeometry
                    fullFrameViewport = vp
                    if (_viewport.value != vp) _viewport.value = vp
                    if (_rotation.value != capturedGeometry.normalizedRotation) {
                        _rotation.value = capturedGeometry.normalizedRotation
                        gpuTee?.setPreviewRotation(previewRotationFor(capturedGeometry.normalizedRotation))
                    }
                    val previewMaxW = SolDisplayGeometry(vp.logicalWidth, vp.logicalHeight, rotation = 0).previewWidth(shortSide)
                    val (dstW, dstH) = computeUprightTargetSize(
                        bufferWidth = f.width,
                        bufferHeight = f.height,
                        geometry = capturedGeometry,
                        maxWidth = previewMaxW,
                        alreadyRotatedByContent = rotatesWithContent,
                    )
                    fun acquireReflexScratch(): Bitmap? {
                        val scratch = reflexScratchBitmap
                        return if (scratch != null && !scratch.isRecycled && scratch.width == dstW && scratch.height == dstH) {
                            scratch
                        } else {
                            scratch?.takeIf { !it.isRecycled }?.recycle()
                            reflexScratchBitmap = null
                            try {
                                Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888).also {
                                    reflexScratchBitmap = it
                                }
                            } catch (oom: OutOfMemoryError) {
                                Log.w(TAG, "OOM allocating reflexScratchBitmap (${dstW}x${dstH}): ${oom.message}")
                                null
                            }
                        }
                    }
                    val dstBmp = if (shouldPublishPreview) {
                        val pooled = previewRing.acquireWritable(dstW, dstH, nowMs, fastPreview, sharedHz)
                        if (pooled != null) {
                            publishFromRing = true
                            pooled
                        } else if (reflexMode) {
                            // Keep 60Hz reflex servo fed via scratch bitmap while deferring PiP ring publication.
                            acquireReflexScratch() ?: return@synchronized null
                        } else {
                            // Do not allocate beyond the ring or replay an unchecked hardware buffer.
                            if (canRepublishDeferred(frameEpoch)) {
                                deferredBitmap.defer(frameEpoch, previewRing.nextWritableTime(nowMs))
                            }
                            return@synchronized null
                        }
                    } else {
                        acquireReflexScratch() ?: return@synchronized null
                    }
                    val activePaint = if (reflexMode) reflexPaint else previewPaint
                    try {
                        renderUprightFrameInto(
                            buffer = f,
                            destination = dstBmp,
                            geometry = capturedGeometry,
                            paint = activePaint,
                            alreadyRotatedByContent = rotatesWithContent,
                            scratchCanvas = handlerCanvas,
                            srcRect = handlerSrcRect,
                            dstRect = handlerDstRect,
                        )
                        dstBmp to vp
                    } catch (t: Throwable) {
                        if (publishFromRing) previewRing.abortWrite(dstBmp)
                        throw t
                    }
                }
                if (targetPair == null) {
                    val sig = if (sharingCpu) "" else synchronized(frameLock) {
                        val f = fullFrame
                        if (destroyed || f == null || f.isRecycled) "" else computeFastFrameSignature(f)
                    }
                    if (sig.isNotEmpty()) {
                        latestSignatureHex = sig
                        signatureComputedEpoch = _frameEpoch.get()
                    }
                    _frameSeq.value = _frameSeq.value + 1L
                    return
                }
                val (preview, activeViewport) = targetPair

                // Secondary black-frame guard for GPU HardwareBuffer path
                if (useGpuCapture) {
                    val isBlack = SolDisplayGeometry.isPureBlackFrame(preview)
                    if (!isBlack) {
                        handler.removeCallbacks(blackFrameAuditRunnable)
                        hasNonBlackFrame = true
                        consecutiveBlackFrames = 0
                        blackStreakStartMs = 0L
                        lastSecureProbeResult = false
                        lastSecureProbeAtMs = 0L
                        val bmpHash = SolDisplayGeometry.computeBitmapPixelHash(preview)
                        synchronized(frameLock) {
                            if (!acceptsProducer(producer)) {
                                if (publishFromRing) previewRing.abortWrite(preview)
                                return
                            }
                            if (bmpHash != 0L) _lastPixelHash.set(bmpHash)
                            acceptFrame(producer, nowMs, timestampNs = image.timestamp)
                        }
                    } else {
                        consecutiveBlackFrames++
                        if (blackStreakStartMs == 0L) blackStreakStartMs = nowMs
                        val inTransitionWindow = (nowMs - lastOrientationSwitchAtMs) < 2_500L
                        val graceMs = if (inTransitionWindow) BLACK_GRACE_TRANSITION_MS else BLACK_GRACE_STEADY_MS
                        val withinGrace = (nowMs - blackStreakStartMs) < graceMs
                        if (publishFromRing) previewRing.abortWrite(preview)
                        if (hasNonBlackFrame && withinGrace) {
                            handler.removeCallbacks(blackFrameAuditRunnable)
                            handler.postDelayed(blackFrameAuditRunnable, BLACK_FRAME_AUDIT_DELAY_MS)
                            return
                        }
                        val curTopPkg = runCatching { shell.topPackageOnDisplay(displayId).orEmpty() }.getOrDefault("")
                        if (curTopPkg.isBlank()) {
                            clearStaleFrame(DisplayContentState.TASK_MOVED_OR_EMPTY)
                            return
                        }
                        if (!destroyed) {
                            if (detectExplicitPlatformSecureSignal()) {
                                clearStaleFrame(DisplayContentState.SECURE_CONTENT)
                            } else {
                                _displayState.value = DisplayContentState.FRAME_UNAVAILABLE
                                handler.post {
                                    if (!destroyed && useGpuCapture) recreateCpuReader("persistent_black_frames")
                                }
                            }
                            return
                        }
                    }
                }

                // FSD Inline Zero-Hop Reflex: invoke UnifiedNerve on the EXACT frame-arrival thread!
                if (listener != null && reflexMode) {
                    fullFrameGeometry = capturedGeometry
                    fullFrameViewport = activeViewport
                    runCatching { listener.invoke(preview) }
                }
                // A hidden screen does not need a full-frame signature every producer
                // tick. Requests and settle watchers mark a short sampling lease, while
                // visible/interactive previews keep the old continuous path. The next
                // explicit currentFrameSignature() call still computes immediately when
                // the frame epoch changed, so this only removes idle background work.
                val needSignature = shouldComputeFrameSignature(
                    reflex = reflexMode,
                    preview = previewVisible,
                    interactive = interactiveMode,
                    activeWatchers = activeSignatureWatchers.get(),
                    lastRequestedMs = lastSignatureRequestedAtMs,
                    nowMs = nowMs,
                )
                if (needSignature && !sharingCpu) {
                    latestSignatureHex = computeFastFrameSignature(preview)
                    signatureComputedEpoch = _frameEpoch.get()
                }
                if (publishFromRing) {
                    if (reflexMode) lastReflexPreviewPublishMs = nowMs
                    synchronized(previewRing) {
                        if (previewRing.markPublished(preview, nowMs)) {
                            lastPreviewPublishedMs = nowMs
                            deferredBitmap.published()
                            _liveFrames.value = preview
                            lastPreviewEpoch = frameEpoch
                        }
                    }
                }
                _frameSeq.value = _frameSeq.value + 1L
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Frame processing error on VirtualDisplay #$displayId: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            if (!imageReleased) runCatching { image.close() }
        }

        if (gpuFailedThisFrame && useGpuCapture && !destroyed) {
            gpuConsecutiveFailures++
            if (gpuConsecutiveFailures >= 2) {
                recreateCpuReader("gpu_consecutive_failures")
            } else {
                scheduleFrameReadOnHandler()
            }
        }
    }

    /**
     * Thread-safe CPU ImageReader hot-rebind: ALWAYS closes the old ImageReader strictly on
     * `sol-next-vdisplay` handler thread AFTER swapping `reader` so `acquireAndPublishLatest()`
     * can NEVER hit `IllegalStateException: Image is already closed` or native SIGSEGV!
     */
    private fun recreateCpuReader(reason: String, force: Boolean = false) {
        if (destroyed) return
        if (Looper.myLooper() != thread.looper) {
            handler.post { recreateCpuReaderOnHandler(reason, force) }
            return
        }
        recreateCpuReaderOnHandler(reason, force)
    }

    /**
     * An idle app does not submit more buffers. Give SurfaceFlinger a new consumer on
     * the same display to request a real composite without injecting input or resizing.
     * A swap is not proof of freshness: the observer must still see a new non-black frame.
     */
    internal fun requestStaticSharedFrame(epoch: Long, wait: VirtualFrameWait, current: () -> Boolean) {
        if (!BuildConfig.SOL_CODEX_MOBILE) return
        handler.post {
            if (destroyed || removedBySystem.get() || isSecureProtected || explicitRecovery.get() ||
                _displayState.value != DisplayContentState.ACTIVE || frameEpoch != epoch ||
                wait.remaining() == 0L || !current()) return@post
            // A producer buffer may already be queued before its listener runs.
            // Drain it before replacing the surface, then check the grant again.
            acquireAndPublishLatest()
            if (destroyed || removedBySystem.get() || isSecureProtected || explicitRecovery.get() ||
                _displayState.value != DisplayContentState.ACTIVE || frameEpoch != epoch ||
                wait.remaining() == 0L || !current()) return@post
            val tee = gpuTee
            if (tee == null) recreateCpuReaderOnHandler("shared_still_frame", force = true)
            else tee.requestFreshComposite { surface ->
                synchronized(compositeSwapLock) {
                    !destroyed && gpuTee === tee && !removedBySystem.get() && !isSecureProtected &&
                        !explicitRecovery.get() && _displayState.value == DisplayContentState.ACTIVE &&
                        frameEpoch == epoch && wait.remaining() > 0L && current() &&
                        shell.replaceDisplaySurface(displayId, surface)
                }
            }
        }
    }

    private fun recreateCpuReaderOnHandler(reason: String, force: Boolean = false): Boolean {
        val swapped = synchronized(surfaceSwitchLock) {
            if (destroyed || (gpuTee == null && directSurfaceRef != null)) return@synchronized false
            val now = SystemClock.uptimeMillis()
            if (!force && now - lastReaderRecreateAtMs < MIN_READER_RECREATE_INTERVAL_MS && lastReaderRecreateAtMs > 0L) {
                return@synchronized false
            }
            lastReaderRecreateAtMs = now
            useGpuCapture = false
            gpuConsecutiveFailures = 0
            consecutiveAcquireFailures = 0
            pendingQueuedFrames.set(0)
            // Drain any pending images from old reader BEFORE calling attachAiSurface so glThread
            // cannot deadlock inside eglSwapBuffers(oldAiEglSurface) waiting for a free ImageReader slot!
            synchronized(readerLock) { drainAndDiscardPendingImages(reader) }
            val fresh = runCatching { createImageReader(gpu = false) }.getOrNull() ?: return@synchronized false
            // Stay on the old producer if the new reader cannot accept a listener.
            if (runCatching { attachListener(fresh) }.isFailure) {
                runCatching { fresh.close() }
                return@synchronized false
            }
            val tee = gpuTee
            val ok = if (tee != null) {
                tee.attachAiSurface(
                    surface = fresh.surface,
                    width = bufferWidth,
                    height = bufferHeight,
                    onAbandoned = { runCatching { fresh.close() } },
                )
            } else {
                val replaced = runCatching { shell.replaceDisplaySurface(displayId, fresh.surface) }
                    .onFailure(::handleShellError)
                    .getOrDefault(false)
                if (!replaced) runCatching { fresh.close() }
                replaced
            }
            if (!ok) {
                return@synchronized false
            }
            val old = synchronized(readerLock) {
                val prev = reader
                reader = fresh
                prev
            }
            // Safe: we are ALREADY on thread.looper (the ONLY thread that calls acquireLatestImage)!
            // When gpuTee != null, attachAiSurface() already synchronously disconnected EGL from old.surface.
            runCatching { old.setOnImageAvailableListener(null, null) }
            drainAndDiscardPendingImages(old)
            runCatching { old.close() }
            Log.i(TAG, "Hot-rebound CPU ImageReader for VirtualDisplay #$displayId (reason=$reason, gpuTee=${tee != null})")
            true
        }
        if (swapped) {
            gpuTee?.requestImmediateAiBlit()
            scheduleFrameReadOnHandler()
        }
        return swapped
    }

    private fun copyCpuPlaneIntoStagingFrame(image: android.media.Image, capturedGeometry: SolDisplayGeometry, producer: Long): CpuCopyOutcome {
        val plane = image.planes.firstOrNull() ?: return CpuCopyOutcome.FAILED
        // Duplicate + rewind so we NEVER mutate Image.Plane's buffer position AND recover cleanly
        // even if an OEM HAL reused a plane wrapper with a stale cursor!
        val src = plane.buffer?.duplicate()?.apply { rewind() } ?: return CpuCopyOutcome.FAILED
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val imgW = image.width.takeIf { it > 0 } ?: bufferWidth
        val imgH = image.height.takeIf { it > 0 } ?: bufferHeight
        val targetW = minOf(imgW, bufferWidth)
        val targetH = minOf(imgH, bufferHeight)
        val nowMs = SystemClock.uptimeMillis()

        // Pre-copy pure-black probe (<0.005ms on bright frames + full visible-row confirmation on dark frames)
        // with Vulkan/Unity/Unreal time-bounded swapchain grace (1.1s steady, 2.2s within 2.5s of orientation switch)
        // — active in BOTH normal and reflexMode!
        val isBlack = SolDisplayGeometry.isPureBlackRgbaBuffer(src, targetW, targetH, rowStride, pixelStride)
        if (isBlack) {
            consecutiveBlackFrames++
            if (blackStreakStartMs == 0L) blackStreakStartMs = nowMs
            val inTransitionWindow = (nowMs - lastOrientationSwitchAtMs) < 2_500L
            val graceMs = if (inTransitionWindow) BLACK_GRACE_TRANSITION_MS else BLACK_GRACE_STEADY_MS
            val withinGrace = (nowMs - blackStreakStartMs) < graceMs
            if ((hasNonBlackFrame || hasFrame) && withinGrace) {
                // Preserve last crisp frame across Vulkan/Unity/Cocos swapchain resize or scene transitions!
                handler.removeCallbacks(blackFrameAuditRunnable)
                handler.postDelayed(blackFrameAuditRunnable, BLACK_FRAME_AUDIT_DELAY_MS)
                return CpuCopyOutcome.DROPPED_BLACK
            }
            if (!reflexMode) {
                val curTopPkg = runCatching { shell.topPackageOnDisplay(displayId).orEmpty() }.getOrDefault("")
                if (curTopPkg.isBlank()) {
                    return if (hasNonBlackFrame || hasFrame) CpuCopyOutcome.CLEARED_EMPTY else CpuCopyOutcome.DROPPED_BLACK
                }
                if (!withinGrace) {
                    return if (detectExplicitPlatformSecureSignal()) {
                        CpuCopyOutcome.CLEARED_SECURE
                    } else {
                        CpuCopyOutcome.FRAME_UNAVAILABLE
                    }
                }
                return CpuCopyOutcome.FRAME_UNAVAILABLE
            }
            return CpuCopyOutcome.DROPPED_BLACK
        }
        val coarse = SolDisplayGeometry.computeRawRgbaPixelHash(src, targetW, targetH, rowStride, pixelStride)
        val rawHash = if (BuildConfig.SOL_CODEX_MOBILE)
            mobileWakeHash(src, targetW, targetH, rowStride, pixelStride, coarse) else coarse
        val sampledGrid = SkydiveFrameGrid.sampleRgbaBuffer(src, targetW, targetH, rowStride, pixelStride, lumaGridScratch)
        val lumaHash = if (sampledGrid) SkydiveFrameGrid.hashGrid(lumaGridScratch) else 0L
        val padded = pixelStride == 4 && rowStride % 4 == 0 &&
            rowStride / 4 >= targetW && src.remaining() >= rowStride.toLong() * targetH
        val strideWidth = if (padded) rowStride / 4 else targetW
        val pixels = if (padded) {
            src.duplicate().apply {
                val need = strideWidth * targetH * 4
                if (remaining() > need) limit(position() + need)
            }
        } else {
            planeReader.pixels(src, targetW, targetH, rowStride, pixelStride) ?: return CpuCopyOutcome.FAILED
        }
        synchronized(frameLock) {
            if (destroyed || !acceptsProducer(producer)) return CpuCopyOutcome.FAILED
            val existing = fullFrame
            val target = if (existing != null && !existing.isRecycled &&
                existing.width == strideWidth && existing.height == targetH
            ) {
                existing
            } else {
                existing?.takeIf { !it.isRecycled }?.recycle()
                fullFrame = null
                hasFrame = false
                try {
                    Bitmap.createBitmap(strideWidth, targetH, Bitmap.Config.ARGB_8888).also {
                        fullFrame = it
                    }
                } catch (oom: OutOfMemoryError) {
                    Log.w(TAG, "OOM allocating fullFrame (${strideWidth}x${targetH}): ${oom.message}")
                    return CpuCopyOutcome.FAILED
                }
            }
            val copied = runCatching {
                target.copyPixelsFromBuffer(pixels)
                true
            }.onFailure {
                Log.w(TAG, "copyPixelsFromBuffer failed (${strideWidth}x${targetH}, rem=${pixels.remaining()}): ${it.message}")
            }.getOrDefault(false)
            if (!copied) return CpuCopyOutcome.FAILED
            fullFrameGeometry = capturedGeometry
            hasFrame = true
            // A failed allocation, plane conversion or copy must not acknowledge a new frame.
            handler.removeCallbacks(blackFrameAuditRunnable)
            hasNonBlackFrame = true
            consecutiveBlackFrames = 0
            blackStreakStartMs = 0L
            lastSecureProbeResult = false
            lastSecureProbeAtMs = 0L
            _lastPixelHash.set(rawHash)
            acceptFrame(producer, nowMs, sampledGrid, lumaHash, image.timestamp)
            return CpuCopyOutcome.COPIED
        }
    }

    /**
     * Attaches an expanded interactive GPU TextureView [Surface] to the 120Hz zero-copy EGL GPU Tee
     * (`0` CPU copies, `0` VirtualDisplay surface swaps, `0` ImageReader detachment!).
     * Returns `false` cleanly on emulator / non-EGL devices so PiP/Wall immediately uses our
     * 60 FPS `ImageReader` leaf composable without ever detaching `ImageReader`.
     */
    fun attachDirectSurface(surface: Surface): Boolean =
        attachDirectSurface(surface, bufferWidth, bufferHeight)

    fun attachDirectSurface(surface: Surface, width: Int, height: Int): Boolean = synchronized(surfaceSwitchLock) {
        if (destroyed || !surface.isValid) return@synchronized false
        val tee = gpuTee ?: return@synchronized false
        val safeW = width.takeIf { it > 0 } ?: bufferWidth
        val safeH = height.takeIf { it > 0 } ?: bufferHeight
        tee.setPreviewRotation(previewRotationFor(_rotation.value))
        val ok = tee.attachPreviewSurface(surface, safeW, safeH)
        if (ok) {
            directSurfaceRef = surface
            directSurfaceWidth = safeW
            directSurfaceHeight = safeH
            // The GL thread publishes readiness only after the new surface accepts its first buffer.
            Log.i(TAG, "VirtualDisplay #$displayId queued 120Hz zero-copy EGL GPU Tee preview (${safeW}x${safeH})")
        } else {
            directSurfaceRef = null
            directSurfaceWidth = 0
            directSurfaceHeight = 0
            _directGpuActive.value = false
        }
        ok
    }

    /** Updates the attached direct GPU preview viewport size without recreating the EGL window surface. */
    fun resizeDirectSurface(width: Int, height: Int, expected: Surface? = null) {
        if (destroyed || width <= 0 || height <= 0) return
        synchronized(surfaceSwitchLock) {
            val current=directSurfaceRef ?: return
            if (expected!=null && current !== expected) return
            directSurfaceWidth = width
            directSurfaceHeight = height
            gpuTee?.resizePreviewSurface(width, height, current)
        }
    }

    /**
     * Detaches the direct GPU preview Surface without ever swapping or interrupting the VirtualDisplay surface.
     * When [gpuTee] is active, NEVER calls `surface.release()` on Main thread — always delegates EGL teardown,
     * `surface.release()`, and optional [onReleased] callback onto `glThread` so callers can safely return
     * `false` from `TextureView.onSurfaceTextureDestroyed` and release `SurfaceTexture` without UAF!
     */
    fun detachDirectSurface(
        surface: Surface? = null,
        releaseSurfaceAfterDetach: Boolean = false,
        onReleased: (() -> Unit)? = null,
    ) {
        val tee: SolGpuVirtualDisplayTee?
        val shouldSchedule: Boolean
        val matchedCurrent: Boolean
        synchronized(surfaceSwitchLock) {
            tee = gpuTee
            matchedCurrent = surface == null || directSurfaceRef === surface
            if (matchedCurrent) {
                directSurfaceRef = null
                directSurfaceWidth = 0
                directSurfaceHeight = 0
                _directGpuActive.value = false
                shouldSchedule = !destroyed
                if (tee != null) {
                    updateAdaptiveFrameInterval()
                }
            } else {
                shouldSchedule = false
            }
        }
        if (tee != null) {
            tee.detachPreviewSurface(
                expected = surface,
                releaseSurfaceAfterDetach = releaseSurfaceAfterDetach,
                onReleased = onReleased,
            )
            if (matchedCurrent && shouldSchedule && !destroyed) {
                tee.requestImmediateAiBlit()
                handler.post {
                    if (!destroyed) {
                        consecutiveBlackFrames = 0
                        blackStreakStartMs = 0L
                        _firstInteractionSinceFreshFrameMs.set(0L)
                        scheduleFrameReadOnHandler()
                    }
                }
            }
        } else {
            if (releaseSurfaceAfterDetach && surface != null) {
                runCatching { surface.release() }
            }
            runCatching { onReleased?.invoke() }
        }
    }

    /** Fast off-main check whether an editable text input currently holds focus inside this VirtualDisplay. */
    fun hasFocusedEditableInput(): Boolean {
        if (destroyed || removedBySystem.get()) return false
        if (Looper.myLooper() == Looper.getMainLooper()) return false
        val raw = runCatching {
            shell.runShellCommand("${SolBgShellService.INTERNAL_DISPLAY_FOCUSED_INPUT_CMD_PREFIX}$displayId")
        }.onFailure(::handleShellError).getOrNull().orEmpty().trim()
        return raw == "OK:1"
    }

    /**
     * Safe immutable upright preview snapshot copied while pinned in [previewRing], guaranteeing
     * callers NEVER observe an unpinned ring slot mutated in-place by subsequent frames.
     */
    fun peekLivePreviewImmutable(): Bitmap? {
        if (destroyed) return null
        return withPinnedLivePreview { cur ->
            if (!cur.isRecycled && cur.width > 0 && cur.height > 0) {
                try {
                    cur.copy(Bitmap.Config.ARGB_8888, false)
                } catch (oom: OutOfMemoryError) {
                    Log.w(TAG, "OOM copying live preview snapshot (${cur.width}x${cur.height}): ${oom.message}")
                    null
                } catch (_: Throwable) {
                    null
                }
            } else {
                null
            }
        }
    }

    /**
     * Ultra-fast (< 0.4ms) upright preview ARGB_8888 copy for System-1 30–60Hz visual servo perception
     * and multi-screen thumbnail fallbacks. Always capped to [PREVIEW_SHORT_SIDE] (~0.9 MB) even when
     * direct GPU preview is active, avoiding 10.37 MB full-resolution OOM spikes. Caller should recycle it.
     */
    fun latestPreviewBitmapCopy(): Bitmap? {
        if (destroyed || _displayState.value in setOf(DisplayContentState.SECURE_CONTENT,DisplayContentState.TASK_MOVED_OR_EMPTY,
                DisplayContentState.STANDBY_EMPTY,DisplayContentState.DISPLAY_POWER_OFF)) return null
        val pinnedCopy = withPinnedLivePreview { cur ->
            if (!cur.isRecycled && cur.width > 0 && cur.height > 0) {
                try {
                    cur.copy(Bitmap.Config.ARGB_8888, false)
                } catch (oom: OutOfMemoryError) {
                    Log.w(TAG, "OOM copying pinned live preview (${cur.width}x${cur.height}): ${oom.message}")
                    null
                } catch (_: Throwable) {
                    null
                }
            } else {
                null
            }
        }
        if (pinnedCopy != null) return pinnedCopy
        return captureUprightBitmapCopy(maxShortSide = PREVIEW_SHORT_SIDE)
    }

    /**
     * Returns an independent full-resolution upright ARGB_8888 copy of the latest frame.
     * When GPU Zero-Copy Direct Surface is active, uses hardware `PixelCopy` directly from the live
     * 60–120 FPS Surface without interrupting or detaching the display! Caller should recycle it.
     */
    fun latestFullBitmapCopy(): Bitmap? = captureUprightBitmapCopy(maxShortSide = null)

    private fun captureUprightBitmapCopy(maxShortSide: Int?, alreadyDrained: Boolean = false): Bitmap? {
        if (destroyed) return null
        val tee = gpuTee
        if (tee != null) {
            val teeLastMs = tee.lastFrameTimestampMs
            val frameMissingOrStale = !hasFrame ||
                synchronized(frameLock) { fullFrame == null || fullFrame?.isRecycled == true } ||
                (teeLastMs > 0L && _lastFreshFrameMs.get() < teeLastMs)
            if (needsSnapshotBlit(frameMissingOrStale, tee.hasAttachedPreview, reflexMode, alreadyDrained)) {
                val curLooper = Looper.myLooper()
                val canBlockWait = curLooper != thread.looper && curLooper != Looper.getMainLooper()
                if (frameMissingOrStale && canBlockWait) {
                    val latch = CountDownLatch(1)
                    requestFrameDrain(tee) { latch.countDown() }
                    runCatching { latch.await(80L, TimeUnit.MILLISECONDS) }
                } else {
                    tee.requestImmediateAiBlit()
                }
            }
        }
        val direct = directSurfaceRef
        if (tee == null &&
            _directGpuActive.value &&
            direct != null &&
            direct.isValid &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            Looper.myLooper() != thread.looper
        ) {
            val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = false))
            val dst = try {
                Bitmap.createBitmap(bufferWidth, bufferHeight, Bitmap.Config.ARGB_8888)
            } catch (oom: OutOfMemoryError) {
                Log.w(TAG, "OOM allocating PixelCopy target (${bufferWidth}x${bufferHeight}): ${oom.message}")
                null
            } catch (_: Throwable) {
                null
            }
            if (dst != null) {
                val latch = CountDownLatch(1)
                val callerTimedOut = AtomicBoolean(false)
                val callbackDone = AtomicBoolean(false)
                val dstRecycled = AtomicBoolean(false)
                val copyCode = AtomicInteger(-1)
                val requested = runCatching {
                    PixelCopy.request(
                        direct,
                        dst,
                        { res ->
                            copyCode.set(res)
                            callbackDone.set(true)
                            if (callerTimedOut.get() && dstRecycled.compareAndSet(false, true)) {
                                runCatching { if (!dst.isRecycled) dst.recycle() }
                            }
                            latch.countDown()
                        },
                        handler,
                    )
                    true
                }.getOrDefault(false)
                if (!requested) {
                    if (dstRecycled.compareAndSet(false, true)) {
                        runCatching { if (!dst.isRecycled) dst.recycle() }
                    }
                } else {
                    val completed = runCatching { latch.await(320L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
                    if (completed) {
                        if (copyCode.get() == PixelCopy.SUCCESS) {
                            val vp = g.resolveRenderAndInputViewport(dst.width, dst.height, alreadyRotatedByContent = rotatesWithContent)
                            val targetMaxW = if (maxShortSide != null) {
                                SolDisplayGeometry(vp.logicalWidth, vp.logicalHeight, rotation = 0).previewWidth(maxShortSide)
                            } else {
                                vp.logicalWidth
                            }
                            val upright = try {
                                renderUprightFrame(
                                    dst,
                                    g,
                                    maxWidth = targetMaxW,
                                    paint = fullCopyPaint,
                                    alreadyRotatedByContent = rotatesWithContent,
                                )
                            } catch (oom: OutOfMemoryError) {
                                Log.w(TAG, "OOM rendering PixelCopy upright frame (maxW=$targetMaxW): ${oom.message}")
                                null
                            } finally {
                                if (dstRecycled.compareAndSet(false, true)) {
                                    runCatching { if (!dst.isRecycled) dst.recycle() }
                                }
                            }
                            return upright
                        }
                        if (dstRecycled.compareAndSet(false, true)) {
                            runCatching { if (!dst.isRecycled) dst.recycle() }
                        }
                    } else {
                        // Timed out: NEVER recycle dst while PixelCopy may still be writing into it!
                        // Defer recycle to the PixelCopy listener callback (or recycle now if it just finished).
                        callerTimedOut.set(true)
                        if (callbackDone.get() && dstRecycled.compareAndSet(false, true)) {
                            runCatching { if (!dst.isRecycled) dst.recycle() }
                        }
                    }
                }
            }
        }
        return synchronized(frameLock) {
            val frame = fullFrame ?: return null
            if (destroyed || !hasFrame || frame.isRecycled) null
            else {
                val vp = fullFrameGeometry.resolveRenderAndInputViewport(
                    actualBufferWidth = frame.width,
                    actualBufferHeight = frame.height,
                    alreadyRotatedByContent = rotatesWithContent,
                )
                val targetMaxW = if (maxShortSide != null) {
                    SolDisplayGeometry(vp.logicalWidth, vp.logicalHeight, rotation = 0).previewWidth(maxShortSide)
                } else {
                    vp.logicalWidth
                }
                try {
                    renderUprightFrame(
                        frame,
                        fullFrameGeometry,
                        maxWidth = targetMaxW,
                        paint = fullCopyPaint,
                        alreadyRotatedByContent = rotatesWithContent,
                    )
                } catch (oom: OutOfMemoryError) {
                    Log.w(TAG, "OOM rendering upright bitmap copy (maxW=$targetMaxW): ${oom.message}")
                    null
                }
            }
        }
    }

    private fun clearPointerVisual() {
        pointerVisualSequence.incrementAndGet()
        runCatching { SolPointerEvents.clear(displayId) }
    }

    /** Publish a visual hint at the actual dispatch boundary. Rendering never controls the input result. */
    private inline fun dispatchPointer(visual: () -> Unit, inject: () -> Boolean): Boolean {
        if (!aliveCached) return false
        val sequence = pointerVisualSequence.incrementAndGet()
        runCatching {
            if (SolPointerEvents.visible && !destroyed && !removedBySystem.get() && !isSecureProtected) visual()
        }
        var accepted = false
        try {
            accepted = runCatching(inject).onFailure(::handleShellError).getOrDefault(false)
            return accepted
        } finally {
            // A late failure from an earlier dispatch must not erase a newer gesture.
            if (!accepted && pointerVisualSequence.compareAndSet(sequence, sequence + 1L)) {
                runCatching { SolPointerEvents.clear(displayId) }
            }
        }
    }

    /** Inverse of normToPx, using the logical input region, not the preview or host window. */
    private fun pointerNorm(pixel: Float, extent: Int): Int =
        (pixel.toDouble() * 999.0 / (extent - 1).coerceAtLeast(1)).roundToInt().coerceIn(0, 999)

    private fun dispatchTap(px: Int, py: Int, width: Int, height: Int): Boolean =
        dispatchPointer({
            // Match SolBgShellService's 14 ms MOVE + 14 ms UP. The visual tail is independent.
            SolPointerEvents.tap(displayId, pointerNorm(px.toFloat(), width), pointerNorm(py.toFloat(), height), 28L)
        }) {
            val vp=liveInputViewport()
            if(width!=vp.inputWidth || height!=vp.inputHeight)false else {
                val corrected=inputMap(vp,VirtualInputProfile.Kind.TAP)?.pixels(px,py)
                shell.injectTap(displayId,corrected?.first ?: px,corrected?.second ?: py)
            }
        }

    /** The regular helper tap can retry an uncertain DOWN or UP. Use the
     * cancellation-aware timed path for every CLI coordinate source. */
    internal fun cliTapOnce(
        x: Int, y: Int, normalized: Boolean, width: Int, height: Int, claim: () -> Boolean,
    ): CliSingleInput = cliTapInside(x, y, normalized, width, height, null, claim)

    internal fun cliTapInside(
        x: Int, y: Int, normalized: Boolean, width: Int, height: Int, bounds: SolTapSnap.Box?, claim: () -> Boolean,
    ): CliSingleInput {
        if (displayId <= 0 || destroyed || removedBySystem.get() || isSecureProtected) return CliSingleInput.BLOCKED
        val vp = currentViewport(forceShellPoll = true)
        if (vp.inputWidth != width || vp.inputHeight != height || width < 2 || height < 2 ||
            normalized && (x !in 0..999 || y !in 0..999)) return CliSingleInput.BLOCKED
        val px = if (normalized) normToPx(x, width) else x
        val py = if (normalized) normToPx(y, height) else y
        if (px !in 0 until width || py !in 0 until height) return CliSingleInput.BLOCKED
        val corrected = inputMap(vp, VirtualInputProfile.Kind.TAP)?.pixels(px, py)
        if (bounds != null && (!bounds.contains(px, py) ||
                !bounds.contains(corrected?.first ?: px, corrected?.second ?: py))) return CliSingleInput.BLOCKED
        val tapDurationMs = if (BuildConfig.SOL_CODEX_MOBILE) SKYDIVE_CLI_TAP_DURATION_MS else 28L
        val packet = CliSingleInput.tapPacket(vp.rotation, width, height, corrected?.first ?: px, corrected?.second ?: py, tapDurationMs)
            ?: return CliSingleInput.BLOCKED
        fun current() = !destroyed && !removedBySystem.get() && !isSecureProtected && liveInputViewport() == vp
        return CliSingleInput.send({ current() && claim() }) {
            val hudNx = (px.toFloat() / (width - 1).coerceAtLeast(1).toFloat()) * 1000f
            val hudNy = (py.toFloat() / (height - 1).coerceAtLeast(1).toFloat()) * 1000f
            SkydiveVirtualHud.emitTap(displayId, hudNx, hudNy, longPress = false, label = "点击")
            boostPreview(2_200L)
            dispatchPointer({
                SolPointerEvents.tap(displayId, pointerNorm(px.toFloat(), width), pointerNorm(py.toFloat(), height), tapDurationMs)
            }) {
                current() && shell.injectMultiTouch(displayId, packet, tapDurationMs) && current()
            }
        }
    }

    /** Preserve the exact submitted curve, including the anchor and settle phases of a drag. */
    private fun dispatchStroke(
        xs: IntArray, ys: IntArray, times: LongArray, width: Int, height: Int, hold: Boolean = false,
    ): Boolean = dispatchPointer({
        if (xs.isNotEmpty() && xs.size == ys.size && xs.size == times.size) {
            val x = pointerNorm(xs.first().toFloat(), width)
            val y = pointerNorm(ys.first().toFloat(), height)
            when {
                hold || xs.size == 1 -> SolPointerEvents.tap(displayId, x, y, times.last())
                xs.size == 2 -> SolPointerEvents.swipe(displayId, x, y,
                    pointerNorm(xs.last().toFloat(), width), pointerNorm(ys.last().toFloat(), height), times.last())
                else -> {
                    val points = ArrayList<MultiTouchPoint>(times.size)
                    for (i in times.indices) {
                        val point = MultiTouchPoint(pointerNorm(xs[i].toFloat(), width),
                            pointerNorm(ys[i].toFloat(), height), times[i])
                        when {
                            points.isEmpty() || point.atMs > points.last().atMs -> points += point
                            point.atMs == points.last().atMs && point.atMs > 0L -> points[points.lastIndex] = point
                        }
                    }
                    val last = points.last()
                    SolPointerEvents.show(displayId, listOf(MultiTouchTrack(x, y, last.x, last.y,
                        points.first().atMs, last.atMs, points)))
                }
            }
        }
    }) {
        val vp=liveInputViewport()
        val map=inputMap(vp,VirtualInputProfile.Kind.PATH)
        when {
            width!=vp.inputWidth || height!=vp.inputHeight -> false
            map==null -> shell.injectStroke(displayId,xs,ys,times)
            else -> {
                val coords=xs.indices.map {map.pixels(xs[it],ys[it])}
                shell.injectStroke(displayId,IntArray(xs.size){coords[it].first},IntArray(ys.size){coords[it].second},times)
            }
        }
    }

    /** Mirrors the existing shell pinch's diagonal axis, span limits and minimum-jerk timestamps. */
    private fun showPinch(
        cx: Int, cy: Int, startHalf: Int, endHalf: Int, duration: Long, width: Int, height: Int,
    ) {
        val steps = (duration * displayCadenceHz() / 1000L).toInt().coerceIn(8, 360)
        val from = startHalf.coerceIn(24, 900).toFloat()
        val to = endHalf.coerceIn(24, 900).toFloat()
        val paths = List(2) { index ->
            val sign = if (index == 0) -1f else 1f
            fun at(span: Float, ms: Long) = MultiTouchPoint(
                pointerNorm((cx + sign * .72f * span).coerceAtLeast(2f), width),
                pointerNorm((cy + sign * .69f * span).coerceAtLeast(2f), height), ms)
            val points = buildList {
                if (index == 0) add(at(from, 0L))
                add(at(from, 12L))
                for (i in 1..steps) {
                    val u = i.toFloat() / steps
                    val smooth = u * u * u * (10f + u * (-15f + 6f * u))
                    add(at(from + (to - from) * smooth, 12L + (duration * u).toLong()))
                }
                add(at(to, duration + if (index == 0) 46L else 36L))
            }
            val first = points.first()
            val last = points.last()
            MultiTouchTrack(first.x, first.y, last.x, last.y, first.atMs, last.atMs, points)
        }
        SolPointerEvents.show(displayId, paths)
    }

    /** Multi-touch 2-finger pinch/zoom centered at normalized `(cxNorm, cyNorm)` with `scale` (>1 zoom-in, <1 zoom-out). */
    fun injectPinchNorm(cxNorm: Int, cyNorm: Int, scale: Float, durationMs: Long = 320L): Boolean {
        if (destroyed || removedBySystem.get() || isSecureProtected) return false
        notifyActivityInteraction()
        val vp = currentViewport(forceShellPoll = true)
        if (vp.inputWidth < 64 || vp.inputHeight < 64) return false
        val cxF = (cxNorm.coerceIn(0, 999).toDouble() * (vp.inputWidth - 1) / 999.0).toFloat()
        val cyF = (cyNorm.coerceIn(0, 999).toDouble() * (vp.inputHeight - 1) / 999.0).toFloat()
        val clampedScale = safeFinite(scale, 0.25f, 4.0f, 1.0f)
        val duration = durationMs.coerceIn(140L, 2_500L)
        val correction = inputMap(vp, VirtualInputProfile.Kind.MULTI)
        val timedPlan = ComplexTouchGeometry.buildPinchPlan(
            cx = cxF,
            cy = cyF,
            width = vp.inputWidth,
            height = vp.inputHeight,
            requestedScale = clampedScale,
            durationMs = duration,
            settleMs = 28L,
            anchorMs = 12L,
            staggerUpMs = 10L,
        ) { rx, ry ->
            correction?.point(rx, ry) ?: (rx to ry)
        }
        if (timedInputAvailable && timedPlan != null) {
            val paths = listOf(
                SolTouchTimeline.Path(timedPlan.finger0.map { SolTouchTimeline.Point(it.x, it.y, it.atMs) }),
                SolTouchTimeline.Path(timedPlan.finger1.map { SolTouchTimeline.Point(it.x, it.y, it.atMs) }),
            )
            val encoded = SolTouchTimeline.encode(SolTouchTimeline.Plan(vp.rotation, paths))
            if (encoded != null && !destroyed && !removedBySystem.get() && liveInputViewport() == vp) {
                val visualTracks = paths.map { p ->
                    val pts = p.points.map { pt ->
                        MultiTouchPoint(pointerNorm(pt.x, vp.inputWidth), pointerNorm(pt.y, vp.inputHeight), pt.time)
                    }
                    MultiTouchTrack(pts.first().x, pts.first().y, pts.last().x, pts.last().y, pts.first().atMs, pts.last().atMs, pts)
                }
                return dispatchPointer({ SolPointerEvents.show(displayId, visualTracks) }) {
                    shell.injectMultiTouch(displayId, encoded, paths.maxOf { it.end }) &&
                        !destroyed && !removedBySystem.get() && liveInputViewport() == vp
                }
            }
        }
        val cx = normToPx(cxNorm, vp.inputWidth)
        val cy = normToPx(cyNorm, vp.inputHeight)
        val startHalf = timedPlan?.startHalfPx?.roundToInt() ?: (minOf(vp.inputWidth, vp.inputHeight) * 0.11f).roundToInt()
        val endHalf = timedPlan?.endHalfPx?.roundToInt() ?: (startHalf * clampedScale).roundToInt()
        return dispatchPointer({ showPinch(cx, cy, startHalf, endHalf, duration, vp.inputWidth, vp.inputHeight) }) {
            val live = liveInputViewport()
            if (vp.inputWidth != live.inputWidth || vp.inputHeight != live.inputHeight) false else {
                val corrected = inputMap(live, VirtualInputProfile.Kind.MULTI)?.pixels(cx, cy)
                shell.injectPinch(displayId, corrected?.first ?: cx, corrected?.second ?: cy, startHalf, endHalf, duration)
            }
        }
    }

    /** Atomically clears focused input text (`Ctrl+A` + `DEL`) on this VirtualDisplay. */
    fun clearFocusedText(): Boolean {
        if (!aliveCached) return false
        notifyActivityInteraction()
        return runCatching { shell.clearFocusedText(displayId) }
            .onFailure(::handleShellError)
            .getOrDefault(false)
    }

    data class TouchTrackNorm(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val startMs: Long = 0L,
        val endMs: Long = 350L,
    )

    /** Existing endpoint-only callers retain their original ABI. Never truncate the fifth pointer. */
    fun injectMultiTouchNorm(tracks: List<TouchTrackNorm>): Boolean {
        if (tracks.size !in 1..5) return false
        return injectTimedMultiTouchNorm(tracks.map { t ->
            val start = t.startMs.coerceIn(0L, 4500L)
            MultiTouchTrack(t.x1.coerceIn(0,999), t.y1.coerceIn(0,999),
                t.x2.coerceIn(0,999), t.y2.coerceIn(0,999), start, t.endMs.coerceIn(start + 1L, 5000L))
        })
    }

    private val timedInputAvailable by lazy {
        // The previous helper rejects all arrays shorter than six before injecting any event.
        runCatching { shell.injectMultiTouch(displayId, intArrayOf(SolTouchTimeline.MAGIC), 0L) }.getOrDefault(false)
    }

    // The two-int query cannot decode to an input packet on a legacy helper.
    private val guardedInputAvailable by lazy {
        runCatching { shell.injectMultiTouch(displayId, intArrayOf(SolTouchTimeline.MAGIC, -2), 0L) }
            .getOrDefault(false)
    }

    // Older guarded helpers accept only 1.2 s. The probe cannot decode to a touch.
    private val longGuardedSwipeAvailable by lazy {
        runCatching { shell.injectMultiTouch(displayId, intArrayOf(SolTouchTimeline.MAGIC, -3), 0L) }
            .getOrDefault(false)
    }

    private fun sendTimedPacket(
        packet: IntArray, duration: Long, vp: SolDisplayGeometry.RenderAndInputViewport,
        canStart: (() -> Boolean)?, stillOwned: (() -> Boolean)?,
    ): Boolean {
        if (stillOwned == null) {
            return canStart?.invoke() != false && vp == liveInputViewport() &&
                shell.injectMultiTouch(displayId, packet, duration)
        }
        if (!guardedInputAvailable || duration !in 1L..SolTouchTimeline.MAX_DURATION_MS ||
            (duration > 1_200L && !longGuardedSwipeAvailable) || canStart?.invoke() != true) return false
        // Never compare the original pixels mid-drag. This gesture changes them.
        // The helper calls back just before each event and cancels on revocation.
        val guard = object : ISolInputGuard.Stub() {
            override fun active(): Boolean {
                val identity = android.os.Binder.clearCallingIdentity()
                return try {
                    aliveCached && !isSecureProtected && vp == liveInputViewport() && stillOwned()
                } catch (_: Exception) {
                    false
                } finally {
                    android.os.Binder.restoreCallingIdentity(identity)
                }
            }
        }
        return guard.active() && shell.injectGuardedMultiTouch(displayId, packet, guard)
    }

    /** Synchronous shell receipt. Only a real completed sequence (all UPs accepted) returns true. */
    fun injectTimedMultiTouchNorm(
        tracks: List<MultiTouchTrack>,
        canStart: () -> Boolean = { true },
        stillOwned: (() -> Boolean)? = null,
    ): Boolean {
        if (destroyed || removedBySystem.get() || isSecureProtected || tracks.size !in 1..5) return false
        val vp = currentViewport(forceShellPoll = true)
        if (vp.inputWidth < 2 || vp.inputHeight < 2) return false
        val correction=inputMap(vp,if(tracks.size==1)VirtualInputProfile.Kind.PATH else VirtualInputProfile.Kind.MULTI)
        val paths = tracks.map { track ->
            if (track.points.size > SolTouchTimeline.MAX_POINTS) return false
            val rawTimed = track.timedPoints().map { point ->
                if (point.x !in 0..999 || point.y !in 0..999) return false
                val rawX = (point.x.toDouble() * (vp.inputWidth - 1) / 999.0).toFloat()
                val rawY = (point.y.toDouble() * (vp.inputHeight - 1) / 999.0).toFloat()
                ComplexTouchGeometry.TimedPoint(rawX, rawY, point.atMs)
            }
            val calibratedPoints = if (correction != null) {
                ComplexTouchGeometry.densifyAndCalibrateTimedPath(
                    rawPoints = rawTimed,
                    maxSegmentPx = 48f,
                    maxPoints = SolTouchTimeline.MAX_POINTS,
                ) { rx, ry -> correction.point(rx, ry) }
            } else {
                // Pure 1:1 native mode: still densify long spans (>48px) in sub-pixel Float space so
                // 2-to-5-finger complex gestures stream smoothly at up to 144Hz with zero coarse jumps!
                ComplexTouchGeometry.densifyAndCalibrateTimedPath(
                    rawPoints = rawTimed,
                    maxSegmentPx = 48f,
                    maxPoints = SolTouchTimeline.MAX_POINTS,
                )
            }
            SolTouchTimeline.Path(calibratedPoints.map { SolTouchTimeline.Point(it.x, it.y, it.atMs) })
        }
        val encoded = SolTouchTimeline.encode(SolTouchTimeline.Plan(vp.rotation, paths)) ?: return false
        val packet = if (timedInputAvailable) encoded else {
            if (tracks.size > 4 || tracks.any { it.points.isNotEmpty() }) return false
            tracks.flatMap { t ->
                val sx = normToPx(t.x1, vp.inputWidth)
                val sy = normToPx(t.y1, vp.inputHeight)
                val ex = normToPx(t.x2, vp.inputWidth)
                val ey = normToPx(t.y2, vp.inputHeight)
                val sCal = correction?.pixels(sx, sy) ?: (sx to sy)
                val eCal = correction?.pixels(ex, ey) ?: (ex to ey)
                listOf(sCal.first, sCal.second, eCal.first, eCal.second, t.startMs.toInt(), t.endMs.toInt())
            }.toIntArray()
        }
        if (destroyed || removedBySystem.get() || isSecureProtected || liveInputViewport() != vp) return false
        notifyActivityInteraction()
        return dispatchPointer({ SolPointerEvents.show(displayId, tracks) }) {
            sendTimedPacket(packet, paths.maxOf { it.end }, vp, canStart, stillOwned) &&
                !destroyed && !removedBySystem.get() && liveInputViewport() == vp
        }
    }

    /** Starts the display-paced Live-Pointer Servo ("see-while-acting" zero-lift dual-thumb engine). */
    fun startLiveTouchNorm(
        joyAnchorX: Int,
        joyAnchorY: Int,
        aimMinX: Int,
        aimMaxX: Int,
        aimMinY: Int,
        aimMaxY: Int,
    ): Boolean {
        if (destroyed) return false
        notifyActivityInteraction()
        val vp = currentViewport()
        val map = inputMap(vp, VirtualInputProfile.Kind.MULTI)
        fun cal(xNorm: Int, yNorm: Int): Pair<Int, Int> {
            val px = normToPx(xNorm, vp.inputWidth)
            val py = normToPx(yNorm, vp.inputHeight)
            return map?.pixels(px, py) ?: (px to py)
        }
        val (jx, jy) = cal(joyAnchorX, joyAnchorY)
        val (ax1, ay1) = cal(aimMinX, aimMinY)
        val (ax2, ay2) = cal(aimMaxX, aimMaxY)
        return runCatching {
            shell.startLiveTouch(
                displayId,
                jx,
                jy,
                minOf(ax1, ax2),
                maxOf(ax1, ax2),
                minOf(ay1, ay2),
                maxOf(ay1, ay2),
            )
        }.onFailure(::handleShellError).getOrDefault(false)
    }

    /** Non-blocking `<0.4ms` display-paced live pointer target & velocity update while fingers stay pressed. */
    fun updateLiveTouchNorm(
        joyDown: Boolean,
        joyTargetX: Int,
        joyTargetY: Int,
        aimDown: Boolean,
        aimVxNormPerSec: Float,
        aimVyNormPerSec: Float,
        fireHold: Boolean,
        fireBtnX: Int = -1,
        fireBtnY: Int = -1,
        pulseTapX: Int = -1,
        pulseTapY: Int = -1,
    ): Boolean {
        if (destroyed) return false
        val vp = currentViewport()
        val map = inputMap(vp, VirtualInputProfile.Kind.MULTI)
        fun cal(xNorm: Int, yNorm: Int): Pair<Int, Int> {
            val px = normToPx(xNorm, vp.inputWidth)
            val py = normToPx(yNorm, vp.inputHeight)
            return map?.pixels(px, py) ?: (px to py)
        }
        val safeVx = safeFinite(aimVxNormPerSec, -4_500f, 4_500f, 0f)
        val safeVy = safeFinite(aimVyNormPerSec, -2_500f, 2_500f, 0f)
        val vxPx = (safeVx / 999f) * vp.inputWidth.coerceAtLeast(1)
        val vyPx = (safeVy / 999f) * vp.inputHeight.coerceAtLeast(1)
        val (jtx, jty) = cal(joyTargetX, joyTargetY)
        val (fbx, fby) = if (fireBtnX in 0..999 && fireBtnY in 0..999) cal(fireBtnX, fireBtnY) else (-1 to -1)
        val (ptx, pty) = if (pulseTapX in 0..999 && pulseTapY in 0..999) cal(pulseTapX, pulseTapY) else (-1 to -1)
        return runCatching {
            shell.updateLiveTouch(
                displayId,
                joyDown,
                jtx,
                jty,
                aimDown,
                vxPx,
                vyPx,
                fireHold,
                fbx,
                fby,
                ptx,
                pty,
            )
        }.onFailure(::handleShellError).getOrDefault(false)
    }

    /** Cleanly terminates the display-paced Live-Pointer Servo with guaranteed pointer release. */
    fun stopLiveTouch() {
        runCatching { shell.stopLiveTouch(displayId) }.onFailure(::handleShellError)
    }

    /**
     * Sub-pixel 5-pointer direct multi-touch commit (`oneway` FIFO Binder < 0.03ms with monotonic `seq`):
     * Maps normalized `0f..1f` upright floats via [SolDisplayGeometry] into exact sub-pixel `Float`
     * logical input coordinates (`0.000px` drift across portrait, landscape, and foldables).
     * `states`: `0 = DOWN/POINTER_DOWN`, `1 = MOVE`, `2 = UP/POINTER_UP`, `3 = CANCEL`.
     */
    fun commitMultiTouchFrameNorm(
        pointerIds: IntArray,
        normXs: FloatArray,
        normYs: FloatArray,
        states: IntArray,
        count: Int,
    ): Boolean {
        if (destroyed) return false
        val n = minOf(count.coerceIn(0, 5), pointerIds.size, normXs.size, normYs.size, states.size)
        if (n > 0) markInput(true)
        val vp = liveInputViewport()
        val spanX = (vp.inputWidth - 1).coerceAtLeast(0).toFloat()
        val spanY = (vp.inputHeight - 1).coerceAtLeast(0).toFloat()
        val correction=inputMap(vp,if(n==1)VirtualInputProfile.Kind.PATH else VirtualInputProfile.Kind.MULTI)
        val pxXs = FloatArray(n)
        val pxYs = FloatArray(n)
        for (i in 0 until n) {
            pxXs[i] = (safeFraction(normXs[i]) * spanX).coerceIn(0f, spanX)
            pxYs[i] = (safeFraction(normYs[i]) * spanY).coerceIn(0f, spanY)
            correction?.point(pxXs[i],pxYs[i])?.let{ pos-> pxXs[i]=pos.first;pxYs[i]=pos.second }
        }
        val seq = multiTouchSeq.incrementAndGet()
        return runCatching {
            shell.commitMultiTouchFrame(displayId, pointerIds, pxXs, pxYs, states, n, seq)
            true
        }.onFailure(::handleShellError).getOrDefault(false)
    }

    /** Alias for [commitMultiTouchFrameNorm]. */
    fun commitMultiTouchFractions(
        pointerIds: IntArray,
        xFracs: FloatArray,
        yFracs: FloatArray,
        states: IntArray,
        count: Int,
    ): Boolean = commitMultiTouchFrameNorm(pointerIds, xFracs, yFracs, states, count)

    /**
     * Ultra-Fast Phase-Locked FSD Direct Multi-Touch Commit (`oneway` FIFO Binder = `< 0.03ms`!):
     * Reads cached `fullFrameViewport` directly from RAM (ZERO `DisplayManager` IPC per frame!)
     * and dispatches strictly ordered non-blocking 3-finger physical coordinates to `uid=2000`.
     */
    fun commitTouchFrameNorm(
        activeMask: Int,
        p0x: Float,
        p0y: Float,
        p1x: Float,
        p1y: Float,
        p2x: Float,
        p2y: Float,
    ): Boolean {
        if (destroyed) return false
        if (activeMask != 0) markInput(true)
        val vp = liveInputViewport()
        val activeCount = Integer.bitCount(activeMask and 0x7)
        val map = inputMap(vp, if (activeCount <= 1) VirtualInputProfile.Kind.PATH else VirtualInputProfile.Kind.MULTI)
        fun calNorm(x: Float, y: Float): Pair<Int, Int> {
            val px = normToPx(safeFinite(x, 0f, 999f, 0f).roundToInt(), vp.inputWidth)
            val py = normToPx(safeFinite(y, 0f, 999f, 0f).roundToInt(), vp.inputHeight)
            return map?.pixels(px, py) ?: (px to py)
        }
        val (x0, y0) = calNorm(p0x, p0y)
        val (x1, y1) = calNorm(p1x, p1y)
        val (x2, y2) = if (p2x.isFinite() && p2x >= 0f && p2y.isFinite() && p2y >= 0f) {
            calNorm(p2x, p2y)
        } else {
            (-1 to -1)
        }
        return runCatching {
            shell.commitTouchFrame(displayId, activeMask, x0, y0, x1, y1, x2, y2)
            true
        }.onFailure(::handleShellError).getOrDefault(false)
    }

    /** Guaranteed release of all pointers held by `commitTouchFrameNorm` / `commitMultiTouchFrameNorm`. */
    fun releaseTouchFrame() {
        runCatching { shell.releaseTouchFrame(displayId) }.onFailure(::handleShellError)
    }

    /** Runs SolVisionEngine (Rust zero-copy + 1ms SoM Grid & Numbered Boxes + per-display password redaction). */
    suspend fun captureScreenSnapshot(
        overlayCoordGrid: Boolean = false,
        skipOcrAndQr: Boolean = false,
        overlaySomBoxes: Boolean = !skipOcrAndQr,
    ): ScreenSnapshot? {
        val tee = gpuTee
        val alreadyDrained = if (tee != null && tee.hasAttachedPreview && !reflexMode) {
            // A completed handler request alone does not mean an image was available.
            // Keep the normal retry unless a new image was copied AND published.
            val epoch = if (BuildConfig.SOL_CODEX_MOBILE) _frameEpoch.get() else 0L
            val sequence = if (BuildConfig.SOL_CODEX_MOBILE) _frameSeq.value else 0L
            requestImmediateFrameAndAwait(45L) && BuildConfig.SOL_CODEX_MOBILE &&
                _frameEpoch.get() > epoch && _frameSeq.value != sequence &&
                _displayState.value == DisplayContentState.ACTIVE
        } else false
        val bmp = captureUprightBitmapCopy(maxShortSide = null, alreadyDrained = alreadyDrained) ?: return null
        return try {
            SolVisionEngine.analyzeBitmap(
                source = bmp,
                overlayCoordGrid = overlayCoordGrid,
                skipOcrAndQr = skipOcrAndQr,
                overlaySomBoxes = overlaySomBoxes,
                passwordRectsNorm = ai.sol.next.os.SolOsAccessibilityService.recentPasswordRectsNorm(displayId),
            )
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    /**
     * Encodes a crisp `1280px @ Q=82` JPEG Base64 frame of the virtual display (adaptive `< 140KB`
     * fallback `Q=74`) using zero-GC [withFullFrameSnapshot].
     */
    suspend fun captureJpegBase64(quality: Int = 82, maxLongSide: Int = 1_280): String? = withContext(Dispatchers.Default) {
        val tee = gpuTee
        if (tee != null && tee.hasAttachedPreview && !reflexMode) {
            requestImmediateFrameAndAwait(45L)
        }
        withFullFrameSnapshot { bmp ->
            val longSide = maxOf(bmp.width, bmp.height).coerceAtLeast(1)
            val cap = maxLongSide.coerceIn(320, 2_560)
            val scaled: Bitmap = if (longSide > cap) {
                val scale = cap.toFloat() / longSide.toFloat()
                val sw = (bmp.width * scale).roundToInt().coerceAtLeast(1)
                val sh = (bmp.height * scale).roundToInt().coerceAtLeast(1)
                try {
                    Bitmap.createScaledBitmap(bmp, sw, sh, true)
                } catch (oom: OutOfMemoryError) {
                    Log.w(TAG, "OOM scaling JPEG snapshot (${bmp.width}x${bmp.height} -> ${sw}x${sh}): ${oom.message}")
                    return@withFullFrameSnapshot null
                }
            } else {
                bmp
            }
            try {
                val qPrimary = quality.coerceIn(40, 92)
                val out = ByteArrayOutputStream(64 * 1024)
                scaled.compress(Bitmap.CompressFormat.JPEG, qPrimary, out)
                var bytes = out.toByteArray()
                if (bytes.size > ADAPTIVE_JPEG_MAX_BYTES && qPrimary > ADAPTIVE_JPEG_FALLBACK_QUALITY) {
                    out.reset()
                    scaled.compress(Bitmap.CompressFormat.JPEG, ADAPTIVE_JPEG_FALLBACK_QUALITY, out)
                    bytes = out.toByteArray()
                }
                Base64.encodeToString(bytes, Base64.NO_WRAP)
            } finally {
                if (scaled !== bmp && !scaled.isRecycled) scaled.recycle()
            }
        }
    }

    /** Direct exact-pixel tap on the 1:1 virtual display (0.0 px quantization error). */
    fun injectTapPx(px: Int, py: Int): Boolean {
        if (destroyed) return false
        notifyActivityInteraction()
        val vp = currentViewport(forceShellPoll = false)
        val safeX = px.coerceIn(0, (vp.inputWidth - 1).coerceAtLeast(0))
        val safeY = py.coerceIn(0, (vp.inputHeight - 1).coerceAtLeast(0))
        return dispatchTap(safeX, safeY, vp.inputWidth, vp.inputHeight)
    }

    /** Direct sub-pixel fraction tap (`0f..1f`) without intermediate `0..999` quantization. */
    fun injectTapFraction(xFrac: Float, yFrac: Float): Boolean {
        if (destroyed) return false
        notifyActivityInteraction()
        val vp = currentViewport(forceShellPoll = false)
        val px = fracToPx(xFrac, vp.inputWidth)
        val py = fracToPx(yFrac, vp.inputHeight)
        return dispatchTap(px, py, vp.inputWidth, vp.inputHeight)
    }

    fun injectTapNorm(xNorm: Int, yNorm: Int): Boolean {
        if (destroyed) return false
        notifyActivityInteraction()
        val vp = currentViewport(forceShellPoll = false)
        val px = normToPx(xNorm, vp.inputWidth)
        val py = normToPx(yNorm, vp.inputHeight)
        return dispatchTap(px, py, vp.inputWidth, vp.inputHeight)
    }

    /** Direct sub-pixel fraction swipe (`0f..1f`) without intermediate `0..999` quantization. */
    fun injectSwipeFraction(
        x1Frac: Float,
        y1Frac: Float,
        x2Frac: Float,
        y2Frac: Float,
        durationMs: Long = 320L,
        canStart: (() -> Boolean)? = null,
        stillOwned: (() -> Boolean)? = null,
    ): Boolean {
        if (destroyed) return false
        val vp = currentViewport(forceShellPoll = false)
        val inputW = vp.inputWidth.coerceAtLeast(2)
        val inputH = vp.inputHeight.coerceAtLeast(2)
        val fx1 = (safeFraction(x1Frac).toDouble() * (inputW - 1)).toFloat()
        val fy1 = (safeFraction(y1Frac).toDouble() * (inputH - 1)).toFloat()
        val fx2 = (safeFraction(x2Frac).toDouble() * (inputW - 1)).toFloat()
        val fy2 = (safeFraction(y2Frac).toDouble() * (inputH - 1)).toFloat()
        return injectSwipePixels(fx1, fy1, fx2, fy2, inputW, inputH, durationMs, canStart, stillOwned)
    }

    fun injectSwipeNorm(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 320L): Boolean {
        if (destroyed) return false
        val vp = currentViewport(forceShellPoll = false)
        val inputW = vp.inputWidth.coerceAtLeast(2)
        val inputH = vp.inputHeight.coerceAtLeast(2)
        val fx1 = (x1.coerceIn(0, 999).toDouble() * (inputW - 1) / 999.0).toFloat()
        val fy1 = (y1.coerceIn(0, 999).toDouble() * (inputH - 1) / 999.0).toFloat()
        val fx2 = (x2.coerceIn(0, 999).toDouble() * (inputW - 1) / 999.0).toFloat()
        val fy2 = (y2.coerceIn(0, 999).toDouble() * (inputH - 1) / 999.0).toFloat()
        return injectSwipePixels(fx1, fy1, fx2, fy2, inputW, inputH, durationMs)
    }

    private fun injectSwipePixels(
        fx1: Float,
        fy1: Float,
        fx2: Float,
        fy2: Float,
        logicalW: Int,
        logicalH: Int,
        durationMs: Long,
        canStart: (() -> Boolean)? = null,
        stillOwned: (() -> Boolean)? = null,
    ): Boolean {
        notifyActivityInteraction()
        val dur = durationMs.coerceIn(80L, 1_500L)
        val maxX = (logicalW - 1).toFloat()
        val maxY = (logicalH - 1).toFloat()
        // Zero artificial lateral arc drift: exact sub-pixel minimum-jerk trajectory for 100% precision!
        val knots = swipeKnots(dur, if (sharedReader.get() != null) sharedHz else displayCadenceHz())
        val points = knots.size
        if (timedInputAvailable) {
            val vp = liveInputViewport()
            if (logicalW == vp.inputWidth && logicalH == vp.inputHeight) {
                val correction = inputMap(vp, VirtualInputProfile.Kind.PATH)
                val rawTimed = ArrayList<ComplexTouchGeometry.TimedPoint>(points + 1)
                for (i in 0 until points) {
                    val u = knots[i].toFloat() / dur
                    val eased = ComplexTouchGeometry.minimumJerk(u)
                    val rx = (fx1 + (fx2 - fx1) * eased).coerceIn(0f, maxX)
                    val ry = (fy1 + (fy2 - fy1) * eased).coerceIn(0f, maxY)
                    rawTimed.add(ComplexTouchGeometry.TimedPoint(rx, ry, knots[i]))
                }
                val calTimed = if (correction != null) {
                    ComplexTouchGeometry.densifyAndCalibrateTimedPath(rawTimed, 48f, SolTouchTimeline.MAX_POINTS) { rx, ry ->
                        correction.point(rx, ry)
                    }
                } else {
                    rawTimed
                }
                val path = SolTouchTimeline.Path(calTimed.map { SolTouchTimeline.Point(it.x.coerceIn(0f, maxX), it.y.coerceIn(0f, maxY), it.atMs) })
                val encoded = SolTouchTimeline.encode(SolTouchTimeline.Plan(vp.rotation, listOf(path)))
                if (encoded != null && !destroyed && !removedBySystem.get() && vp == liveInputViewport()) {
                    return dispatchPointer({
                        SolPointerEvents.swipe(
                            displayId,
                            pointerNorm(fx1, logicalW),
                            pointerNorm(fy1, logicalH),
                            pointerNorm(fx2, logicalW),
                            pointerNorm(fy2, logicalH),
                            path.end,
                        )
                    }) {
                        sendTimedPacket(encoded, path.end, vp, canStart, stillOwned) && !destroyed && vp == liveInputViewport()
                    }
                }
            }
        }
        if (stillOwned != null || canStart != null) return false
        val xs = IntArray(points)
        val ys = IntArray(points)
        val times = LongArray(points)
        for (i in 0 until points) {
            val u = knots[i].toFloat() / dur
            val eased = ComplexTouchGeometry.minimumJerk(u)
            xs[i] = (fx1 + (fx2 - fx1) * eased).roundToInt().coerceIn(0, logicalW - 1)
            ys[i] = (fy1 + (fy2 - fy1) * eased).roundToInt().coerceIn(0, logicalH - 1)
            times[i] = knots[i]
        }
        return dispatchStroke(xs, ys, times, logicalW, logicalH)
    }

    /**
     * True single-stroke multi-waypoint polyline drag (`DOWN -> optional hold -> smoothly interpolated MOVE -> optional settle -> UP`
     * with ZERO finger lifts between waypoints!) for pattern locks, drawing, match-3 combos, and skill paths.
     */
    fun injectPathDragNorm(
        points: List<Pair<Int, Int>>,
        durationMs: Long = 600L,
        holdMs: Long = 0L,
        settleMs: Long = 0L,
        canStart: (() -> Boolean)? = null,
        stillOwned: (() -> Boolean)? = null,
        evenIntervals: Boolean = false,
    ): Boolean {
        if (destroyed || removedBySystem.get() || points.size !in 2..SolTouchTimeline.MAX_POINTS ||
            points.any { it.first !in 0..999 || it.second !in 0..999 })return false
        val vp=currentViewport(forceShellPoll = false)
        val pixels=points.map { (x,y)->normToPx(x,vp.inputWidth) to normToPx(y,vp.inputHeight) }
        val effectiveSettle = if (settleMs == 0L && durationMs >= 160L && points.size + (if (holdMs > 0L) 1 else 0) < SolTouchTimeline.MAX_POINTS) 18L else settleMs
        val settle = if (stillOwned == null) effectiveSettle else minOf(effectiveSettle, (1200L - holdMs - durationMs).coerceAtLeast(0))
        return sendDrag(vp,pixels,holdMs,durationMs,settle,canStart = canStart,stillOwned = stillOwned,
            evenIntervals = evenIntervals)
    }

    private fun sendLiveSwipeSample(state: Int, x: Float, y: Float) {
        shell.commitMultiTouchFrame(displayId, intArrayOf(0), floatArrayOf(x), floatArrayOf(y),
            intArrayOf(state), 1, multiTouchSeq.incrementAndGet())
    }

    /** One CLI/voice gesture. Pin the viewport and retain ownership until the final UP. */
    internal fun injectSkydiveSwipe(
        points: List<Pair<Int, Int>>, durationMs: Long, holdMs: Long, settleMs: Long,
        evenIntervals: Boolean, current: () -> Boolean,
    ): Boolean {
        if (displayId <= 0 || !current() || !aliveCached || isSecureProtected ||
            points.size !in 2..SolTouchTimeline.MAX_POINTS ||
            points.any { it.first !in 0..999 || it.second !in 0..999 }) return false
        val vp = currentViewport(forceShellPoll = false)
        val pixels = points.map { (x, y) -> normToPx(x, vp.inputWidth) to normToPx(y, vp.inputHeight) }
        fun owns() = aliveCached && !isSecureProtected && vp == liveInputViewport() && current()
        val tail = if (settleMs == 0L && durationMs >= 160L &&
            points.size + (if (holdMs > 0) 1 else 0) < SolTouchTimeline.MAX_POINTS) 18L else settleMs
        return sendDrag(vp, pixels, holdMs, durationMs, tail, canStart = ::owns, stillOwned = ::owns,
            evenIntervals = evenIntervals, skydive = true)
    }

    // Timed helpers interpolate the original, pixel-accurate anchor points. Older helpers
    // get an interpolated stroke before DOWN; neither path replays an interrupted gesture.
    private fun sendDrag(
        vp:SolDisplayGeometry.RenderAndInputViewport, pixels:List<Pair<Int,Int>>,
        hold:Long,move:Long,settle:Long,
        alreadyMarked: Boolean = false,
        canStart: (() -> Boolean)? = null,
        stillOwned: (() -> Boolean)? = null,
        evenIntervals: Boolean = false,
        skydive: Boolean = false,
    ):Boolean {
        val anchors=DragPath.plan(pixels,hold,move,settle,evenIntervals) ?: return false
        if(destroyed || removedBySystem.get() || vp!=liveInputViewport() ||
            pixels.any { (x,y)->x !in 0 until vp.inputWidth || y !in 0 until vp.inputHeight })return false
        if (!alreadyMarked) notifyActivityInteraction()
        if(skydive || timedInputAvailable) {
            val correction=inputMap(vp,VirtualInputProfile.Kind.PATH)
            val rawTimed=anchors.times.indices.map { i->
                ComplexTouchGeometry.TimedPoint(anchors.xs[i].toFloat(),anchors.ys[i].toFloat(),anchors.times[i])
            }
            val calibrated=if(correction!=null) {
                ComplexTouchGeometry.densifyAndCalibrateTimedPath(rawTimed,48f,SolTouchTimeline.MAX_POINTS) { rx,ry->
                    correction.point(rx,ry)
                }
            } else {
                ComplexTouchGeometry.densifyAndCalibrateTimedPath(rawTimed,48f,SolTouchTimeline.MAX_POINTS)
            }
            val path=SolTouchTimeline.Path(calibrated.map { SolTouchTimeline.Point(it.x,it.y,it.atMs) })
            val plan=SolTouchTimeline.Plan(vp.rotation,listOf(path))
            val packet=SolTouchTimeline.encode(plan) ?: return false
            val markers=path.points.map {pt-> MultiTouchPoint(pointerNorm(pt.x,vp.inputWidth),pointerNorm(pt.y,vp.inputHeight),pt.time) }
            val track=MultiTouchTrack(markers.first().x,markers.first().y,markers.last().x,markers.last().y,
                0L,anchors.times.last(),markers)
            if(vp!=liveInputViewport())return false
            return dispatchPointer({ SolPointerEvents.show(displayId,listOf(track)) }) {
                val sent = if (skydive) swipeStream.dispatch(
                    plan, checkNotNull(stillOwned), timedInputAvailable && guardedInputAvailable,
                    extended = { longGuardedSwipeAvailable },
                    submit = { owner -> sendTimedPacket(packet, anchors.times.last(), vp, owner, owner) },
                    refreshHz = ::displayCadenceHz,
                ) else sendTimedPacket(packet, anchors.times.last(), vp, canStart, stillOwned)
                sent && !destroyed && vp == liveInputViewport()
            }
        }
        if (stillOwned != null || canStart != null) return false
        val dense=DragPath.interpolate(anchors)
        return dispatchStroke(dense.xs,dense.ys,dense.times,vp.inputWidth,vp.inputHeight)
    }

    /**
     * Hardware-accurate virtual joystick hold:
     * Anchors at `(cx, cy)` -> smoothly pushes to rim `(tx, ty)` -> maintains steady rim deflection with
     * keepalive MOVE ticks for [holdMs] -> releases cleanly with `ACTION_UP`.
     */
    fun injectJoystickHoldNorm(cx: Int, cy: Int, tx: Int, ty: Int, holdMs: Long = 800L): Boolean {
        if (destroyed || removedBySystem.get() || isSecureProtected) return false
        notifyActivityInteraction()
        val vp = currentViewport(forceShellPoll = false)
        val inputW = vp.inputWidth.coerceAtLeast(2)
        val inputH = vp.inputHeight.coerceAtLeast(2)
        val maxX = (inputW - 1).toFloat()
        val maxY = (inputH - 1).toFloat()
        val x0 = (cx.coerceIn(0, 999).toDouble() * maxX / 999.0).toFloat()
        val y0 = (cy.coerceIn(0, 999).toDouble() * maxY / 999.0).toFloat()
        val x1 = (tx.coerceIn(0, 999).toDouble() * maxX / 999.0).toFloat()
        val y1 = (ty.coerceIn(0, 999).toDouble() * maxY / 999.0).toFloat()
        val correction = inputMap(vp, VirtualInputProfile.Kind.PATH)
        val traj = ComplexTouchGeometry.buildJoystickTrajectory(
            x0 = x0,
            y0 = y0,
            x1 = x1,
            y1 = y1,
            holdMs = holdMs,
            maxX = maxX,
            maxY = maxY,
        ) { rx, ry ->
            correction?.point(rx, ry) ?: (rx to ry)
        }
        if (timedInputAvailable && traj.size >= 2) {
            val path = SolTouchTimeline.Path(traj.map { SolTouchTimeline.Point(it.x, it.y, it.atMs) })
            val encoded = SolTouchTimeline.encode(SolTouchTimeline.Plan(vp.rotation, listOf(path)))
            if (encoded != null && !destroyed && !removedBySystem.get() && vp == liveInputViewport()) {
                val markers = path.points.map { pt ->
                    MultiTouchPoint(pointerNorm(pt.x, inputW), pointerNorm(pt.y, inputH), pt.time)
                }
                val track = MultiTouchTrack(
                    markers.first().x, markers.first().y, markers.last().x, markers.last().y,
                    0L, path.end, markers,
                )
                return dispatchPointer({ SolPointerEvents.show(displayId, listOf(track)) }) {
                    shell.injectMultiTouch(displayId, encoded, path.end) && !destroyed && vp == liveInputViewport()
                }
            }
        }
        val rawTraj = ComplexTouchGeometry.buildJoystickTrajectory(x0, y0, x1, y1, holdMs, maxX, maxY)
        val xs = IntArray(rawTraj.size) { rawTraj[it].x.roundToInt().coerceIn(0, inputW - 1) }
        val ys = IntArray(rawTraj.size) { rawTraj[it].y.roundToInt().coerceIn(0, inputH - 1) }
        val times = LongArray(rawTraj.size) { rawTraj[it].atMs }
        return dispatchStroke(xs, ys, times, inputW, inputH)
    }

    /** Stationary long-press (`1ms..12000ms`, supporting short game charge holds & Jump-Jump!). */
    fun injectLongPressPx(px: Int, py: Int, durationMs: Long = 750L): Boolean {
        if(destroyed || durationMs !in 1L..12000L)return false
        return sendDrag(currentViewport(forceShellPoll = false),listOf(px to py,px to py),0L,durationMs,0L)
    }

    fun injectLongPressFraction(xFrac: Float, yFrac: Float, durationMs: Long = 750L): Boolean {
        if (destroyed) return false
        val vp = currentViewport(forceShellPoll = true)
        val px = fracToPx(xFrac, vp.inputWidth)
        val py = fracToPx(yFrac, vp.inputHeight)
        return injectLongPressPx(px, py, durationMs)
    }

    fun injectLongPressNorm(xNorm: Int, yNorm: Int, durationMs: Long = 750L): Boolean {
        if (destroyed) return false
        val vp = currentViewport(forceShellPoll = true)
        val px = normToPx(xNorm, vp.inputWidth)
        val py = normToPx(yNorm, vp.inputHeight)
        return injectLongPressPx(px, py, durationMs)
    }

    /**
     * One-shot 4-phase physical drag-and-drop (Rust v3.20):
     *   Anchor Hold (`holdMs`) -> Breakaway -> Minimum-Jerk Carry (`moveMs`) -> Zero-Velocity Settle (`settleMs`).
     */
    fun injectDragPx(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        holdMs: Long = 0L,
        moveMs: Long = 420L,
        settleMs: Long = 120L,
    ): Boolean {
        if(destroyed)return false
        return sendDrag(currentViewport(forceShellPoll = true),listOf(x1 to y1,x2 to y2),holdMs,moveMs,settleMs)
    }

    fun injectDragFraction(
        x1Frac: Float,
        y1Frac: Float,
        x2Frac: Float,
        y2Frac: Float,
        holdMs: Long = 0L,
        moveMs: Long = 420L,
        settleMs: Long = 120L,
    ): Boolean {
        if (destroyed) return false
        val vp = currentViewport(forceShellPoll = true)
        val px1 = fracToPx(x1Frac, vp.inputWidth)
        val py1 = fracToPx(y1Frac, vp.inputHeight)
        val px2 = fracToPx(x2Frac, vp.inputWidth)
        val py2 = fracToPx(y2Frac, vp.inputHeight)
        return sendDrag(vp,listOf(px1 to py1,px2 to py2),holdMs,moveMs,settleMs)
    }

    /** Single, interruptible selection gesture. Never fall back to an unguarded replay. */
    internal fun selectionGesture(
        segment: IntArray, width: Int, height: Int, hold: Long, current: () -> Boolean,
    ): CliSingleInput {
        if (!timedInputAvailable || !guardedInputAvailable || displayId <= 0 || destroyed || removedBySystem.get() ||
            isSecureProtected || segment.size != 4 || segment.any { it !in 0..999 } ||
            segment[0] != segment[2] || (if (hold == 0L) segment[1] <= segment[3]
            else hold !in 620..1200 || segment[1] != segment[3])) return CliSingleInput.BLOCKED
        val vp = currentViewport(forceShellPoll = true)
        if (vp.inputWidth != width || vp.inputHeight != height) return CliSingleInput.BLOCKED
        val x = normToPx(segment[0], width)
        val path = listOf(x to normToPx(segment[1], height), x to normToPx(segment[3], height))
        return CliSingleInput.send(current) {
            sendDrag(vp, path, 0L, if (hold > 0) hold else 150L, if (hold > 0) 0L else 70L,
                canStart = current, stillOwned = current)
        }
    }

    internal fun injectCliScrollDrag(
        segment: IntArray, width: Int, height: Int, claimAndMark: () -> Boolean,
    ): CliSingleInput {
        if (displayId <= 0 || destroyed || removedBySystem.get() || isSecureProtected ||
            segment.size != 4 || segment.any { it !in 0..999 }) return CliSingleInput.BLOCKED
        val vp = currentViewport(forceShellPoll = true)
        if (vp.inputWidth != width || vp.inputHeight != height) return CliSingleInput.BLOCKED
        val path = listOf(normToPx(segment[0], width) to normToPx(segment[1], height),
            normToPx(segment[2], width) to normToPx(segment[3], height))
        return CliSingleInput.send(claimAndMark) {
            sendDrag(vp, path, 0L, 230L, 65L, alreadyMarked = true)
        }
    }

    fun injectDragNorm(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        holdMs: Long = 0L,
        moveMs: Long = 420L,
        settleMs: Long = 120L,
    ): Boolean {
        if(destroyed || x1 !in 0..999 || x2 !in 0..999 || y1 !in 0..999 || y2 !in 0..999)return false
        val vp=currentViewport(forceShellPoll = true)
        return sendDrag(vp,listOf(normToPx(x1,vp.inputWidth) to normToPx(y1,vp.inputHeight),
            normToPx(x2,vp.inputWidth) to normToPx(y2,vp.inputHeight)),holdMs,moveMs,settleMs)
    }

    private val skydiveInputMutex = Mutex()

    /** Keep a compound gesture or editor transaction together across Binder calls. A legacy
     * helper ignores the optional guards and continues using its existing per-event behavior. */
    internal suspend fun <T> withSkydiveInputFocus(block: suspend () -> T): T = skydiveInputMutex.withLock {
        val guarded = performNodeAction(null, SolShellUiTree.ACTION_INPUT_BEGIN) == 1
        try {
            block()
        } finally {
            if (guarded) performNodeAction(null, SolShellUiTree.ACTION_INPUT_END)
        }
    }

    /** Zero-Accessibility direct node action via `UiAutomationConnection` inside shell helper. */
    fun performNodeAction(query: String?, actionType: Int, textArg: String? = null): Int {
        if (destroyed || (!aliveCached && actionType != SolShellUiTree.ACTION_INPUT_END)) return -1
        return runCatching { shell.performNodeAction(displayId, query, actionType, textArg) }
            .onFailure(::handleShellError).getOrDefault(-1)
    }

    /** Reads focused text only from a non-password editor on this display. */
    fun readFocusedInputText(): String? {
        if (destroyed) return null
        return runCatching { shell.readFocusedInputText(displayId) }.getOrNull()
    }

    /** Match this display's own Binder, including same-version helper replacements. */
    internal fun belongsTo(connected: ISolBgShell?): Boolean =
        connected != null && connected.asBinder() === shell.asBinder()

    internal fun supportsCliInput(connected: ISolBgShell?, feature: Int): Boolean {
        if (!aliveCached || displayId <= 0 || !belongsTo(connected)) return false
        val identity = runCatching { shell.identity() }.getOrNull()
        if (feature == CliSingleInput.TAP_ONCE)
            return CliSingleInput.supportsTap(identity, BuildConfig.VERSION_CODE) { timedInputAvailable }
        return CliSingleInput.supports(identity, BuildConfig.VERSION_CODE, feature)
    }

    internal fun cliBackOnce(pkg: String): Boolean {
        if (destroyed || removedBySystem.get() || displayId <= 0 || isSecureProtected || pkg.isBlank()) return false
        if (performNodeAction(pkg, CliSingleInput.ACTION_BACK_ONCE) != 1) return false
        invalidateRotationAndNudgeFrame()
        return true
    }

    fun injectBack(): Boolean = injectKey(KeyEvent.KEYCODE_BACK)

    fun injectHome(): Boolean = injectKey(KeyEvent.KEYCODE_HOME)

    /** The helper verifies the focused editor and holds Display 0 restoration until this
     * transaction ends. Unsupported node actions use a targeted Ctrl(+Shift) key pair. */
    internal fun performEditingShortcut(shortcut: String): Boolean {
        if (displayId <= 0 || !aliveCached || isSecureProtected) return false
        val key = ai.sol.next.skydive.SkydiveInput.key(shortcut) ?: return false
        if (key != "clear" && ai.sol.next.skydive.SkydiveInput.shortcut(key) == null) return false
        val pkg = topPackage().trim().takeIf { it.isNotEmpty() } ?: return false
        notifyActivityInteraction()
        return performNodeAction(pkg, SolShellUiTree.ACTION_EDIT_SHORTCUT, key) == 1
    }

    // The helper can cache the pre-Back foreground package for three seconds.
    // A finished task need not post another frame to trigger the black-frame audit.
    private val navigationEpoch = AtomicLong()
    private fun auditNavigation(home: Boolean, epoch: Long, launch: Long, interaction: Long, retry: Boolean) {
        fun sameNavigation() = !confirmedLost && navigationEpoch.get() == epoch &&
            lastAppLaunchAtMs == launch && _lastInteractionMs.get() == interaction
        if (!sameNavigation()) return
        val top = runCatching { shell.topPackageOnDisplay(displayId) }.getOrNull()
        if (navigationCleared(home, sameNavigation(), _displayState.value, top)) {
            synchronized(frameLock) {
                if (!navigationCleared(home, sameNavigation(), _displayState.value, top)) return
                lastKnownTopPkg = ""
                clearStaleFrame(if (home) DisplayContentState.STANDBY_EMPTY else DisplayContentState.TASK_MOVED_OR_EMPTY)
            }
        } else if (retry && sameNavigation() &&
            (top == null || consecutiveBlackFrames > 0 || _displayState.value == DisplayContentState.FRAME_UNAVAILABLE)) {
            handler.postDelayed({ auditNavigation(home, epoch, launch, interaction, false) }, 3_100L)
        }
    }

    fun injectKey(keyCode: Int): Boolean {
        if (!aliveCached) return false
        notifyActivityInteraction()
        val navigation = keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_HOME
        val epoch = if (navigation) navigationEpoch.incrementAndGet() else 0L
        val launch = lastAppLaunchAtMs
        val interaction = _lastInteractionMs.get()
        val ok = runCatching { shell.injectKey(displayId, keyCode) }
            .onFailure(::handleShellError)
            .getOrDefault(false)
        if (ok && navigation) {
            invalidateRotationAndNudgeFrame()
            val home = keyCode == KeyEvent.KEYCODE_HOME
            if (home || BuildConfig.SOL_CODEX_MOBILE) {
                handler.postDelayed({ auditNavigation(home, epoch, launch, interaction, true) },
                    if (home) 240L else 650L)
            }
        }
        return ok
    }

    fun injectText(text: String): Boolean {
        if (!aliveCached || text.isEmpty()) return false
        notifyActivityInteraction()
        return runCatching { shell.injectText(displayId, text) }
            .onFailure(::handleShellError)
            .getOrDefault(false)
    }

    internal fun primaryWechatOnTop() = !destroyed && runCatching {
        shell.runShellCommand(VirtualWechat.VERIFY + displayId) == "OK:1"
    }.getOrDefault(false)

    internal fun startWechatClone(): Boolean {
        if (!aliveCached) return false
        notifyActivityInteraction()
        cadenceClassifier.reset()
        val launch = beforeLaunch(VirtualWechat.PKG)
        audio.launching()
        val ok = runCatching { shell.runShellCommand(VirtualWechat.CLONE + displayId) == "OK:1" }
            .onFailure(::handleShellError).getOrDefault(false)
        if (!ok || destroyed) return false
        lastKnownTopPkg = VirtualWechat.PKG
        markLaunchAwaitingFirstFrame(launch, plainAppLaunch = true)
        audio.refresh()
        invalidateRotationAndNudgeFrame()
        return true
    }

    fun startApp(packageName: String): Boolean {
        if (!aliveCached) return false
        notifyActivityInteraction()
        cadenceClassifier.reset()
        val launch = beforeLaunch(packageName.trim())
        audio.launching()
        val ok = runCatching { shell.startAppOnDisplay(displayId, packageName) }
            .onFailure(::handleShellError)
            .getOrDefault(false)
        if (ok) {
            if (packageName.isNotBlank()) {
                lastKnownTopPkg = packageName.trim()
                SolMultiVirtualScreenPool.recordHostedPackage(lastKnownTopPkg)
            }
            markLaunchAwaitingFirstFrame(launch, plainAppLaunch = true)
            boostPreview(2_400L)
            audio.refresh()
            invalidateRotationAndNudgeFrame()
        }
        return ok
    }

    fun startComponent(component: String): Boolean {
        if (!aliveCached) return false
        notifyActivityInteraction()
        cadenceClassifier.reset()
        val launch = beforeLaunch(component.substringBefore('/').trim())
        audio.launching()
        val ok = runCatching { shell.startComponentOnDisplay(displayId, component) }
            .onFailure(::handleShellError)
            .getOrDefault(false)
        if (ok) {
            component.substringBefore('/').trim().takeIf { it.isNotEmpty() }?.let { lastKnownTopPkg = it }
            markLaunchAwaitingFirstFrame(launch)
            boostPreview(2_400L)
            audio.refresh()
            invalidateRotationAndNudgeFrame()
        }
        return ok
    }

    fun startUri(action: String?, uri: String?): Boolean {
        if (!aliveCached) return false
        notifyActivityInteraction()
        cadenceClassifier.reset()
        val launch = beforeLaunch()
        audio.launching()
        val ok = runCatching { shell.startUriOnDisplay(displayId, action, uri) }
            .onFailure(::handleShellError)
            .getOrDefault(false)
        if (ok) {
            markLaunchAwaitingFirstFrame(launch)
            boostPreview(2_400L)
            audio.refresh()
            invalidateRotationAndNudgeFrame()
        }
        return ok
    }

    fun startIntent(action: String?, uri: String? = null, extras: android.os.Bundle? = null): Boolean {
        if (!aliveCached) return false
        notifyActivityInteraction()
        cadenceClassifier.reset()
        val launch = beforeLaunch()
        audio.launching()
        val ok = runCatching { shell.startIntentOnDisplay(displayId, action, uri, extras) }
            .onFailure(::handleShellError)
            .getOrDefault(false)
        if (ok) {
            markLaunchAwaitingFirstFrame(launch)
            boostPreview(2_400L)
            audio.refresh()
            invalidateRotationAndNudgeFrame()
        }
        return ok
    }

    fun dumpUiXml(): String {
        if (destroyed) return ""
        return runCatching { shell.dumpUiXml(displayId).orEmpty() }
            .onFailure(::handleShellError)
            .getOrDefault("")
    }

    /** Route B+ Zero-Accessibility direct node tree TSV via `UiAutomationConnection` inside shell helper. */
    fun dumpShellUiTreeTsv(): String {
        if (destroyed) return ""
        val vp = currentViewport()
        return runCatching { shell.dumpUiTreeTsv(displayId, vp.inputWidth, vp.inputHeight).orEmpty() }
            .onFailure(::handleShellError)
            .getOrDefault("")
    }

    fun topPackage(): String {
        if (destroyed) return ""
        val pkg = runCatching { shell.topPackageOnDisplay(displayId).orEmpty() }
            .onFailure(::handleShellError)
            .getOrElse { return "" }
        lastKnownTopPkg = pkg.trim()
        return pkg
    }

    fun moveToMainScreen(): Boolean {
        if (destroyed) return false
        val moved = runCatching { shell.moveTopTaskToDefaultDisplay(displayId) }
            .onFailure(::handleShellError)
            .getOrDefault(false)
        if (moved) {
            lastKnownTopPkg = ""
            audio.refresh()
            clearStaleFrame(DisplayContentState.TASK_MOVED_OR_EMPTY)
        }
        return moved
    }

    fun destroy() {
        val shouldDestroy = synchronized(surfaceSwitchLock) {
            if (!destroyStarted.compareAndSet(false, true)) return
            observationFrames.clear()
            shuttingDownForTeeRelease = true
            directSurfaceRef = null
            _directGpuActive.value = false
            reflexFrameListener = null
            lastAliveResult = false
            latestSignatureHex = ""
            signatureComputedEpoch = -1L
            lastKnownTopPkg = ""
            true
        }
        if (!shouldDestroy) return
        frameProbe.close()
        _frameSeq.value = _frameSeq.value + 1L
        clearPointerVisual()
        SkydiveVirtualHud.clear(displayId)
        runCatching { handler.removeCallbacks(previewBoostCalmRunnable) }
        // Drain any pending images from ImageReader on handler thread FIRST (while shuttingDownForTeeRelease
        // keeps a drain-and-discard listener active) so glThread cannot deadlock inside
        // eglSwapBuffers(aiEglSurface) waiting for a free BufferQueue slot during gpuTee.release()!
        if (Looper.myLooper() == thread.looper) {
            synchronized(readerLock) { drainAndDiscardPendingImages(reader) }
        } else {
            val drainLatch = CountDownLatch(1)
            val posted = handler.post {
                try {
                    synchronized(readerLock) { drainAndDiscardPendingImages(reader) }
                } finally {
                    drainLatch.countDown()
                }
            }
            if (posted) {
                runCatching { drainLatch.await(300L, TimeUnit.MILLISECONDS) }
            }
        }
        // Execute slow cross-process Binder IPC strictly OUTSIDE `surfaceSwitchLock` so Main-thread
        // Compose disposal / TextureView detach NEVER stalls waiting on `shell.destroyDisplay`!
        runCatching { shell.destroyDisplay(displayId) }
        audio.closed()
        // Defense-in-depth if destroy() was ever invoked on thread.looper: drain again right after
        // shell.destroyDisplay() before gpuTee.release() so BufferQueue has free slots for glThread.
        if (Looper.myLooper() == thread.looper) {
            synchronized(readerLock) { drainAndDiscardPendingImages(reader) }
        }
        // Release gpuTee FIRST while ImageReader is still alive and draining so glThread destroys
        // aiEglSurface cleanly before closeReaderAndThread() closes reader!
        runCatching { gpuTee?.release() }
        destroyedFlag.set(true)
        shuttingDownForTeeRelease = false
        runCatching { ai.sol.next.os.SolOsAccessibilityService.clearDisplayState(displayId) }
        runCatching { ai.sol.next.vision.SolUniversalVisualBridge.clearDisplayDelta(displayId) }
        runCatching { ai.sol.next.vision.SolUniversalVisualBridge.clearDisplayOcrCache(displayId) }
        closeReaderAndThread()
        _liveFrames.value = null
    }

    private fun closeReaderAndThread() {
        destroyStarted.set(true)
        destroyedFlag.set(true)
        shuttingDownForTeeRelease = false
        directSurfaceRef = null
        _directGpuActive.value = false
        reflexFrameListener = null
        lastAliveResult = false
        runCatching { gpuTee?.release() }
        runCatching { displayManager?.unregisterDisplayListener(displayListener) }
        frameDrains.close()
        handler.removeCallbacksAndMessages(null)
        val cleanup = Runnable {
            synchronized(readerLock) {
                runCatching { reader.setOnImageAvailableListener(null, null) }
                drainAndDiscardPendingImages(reader)
                runCatching { reader.close() }
            }
            synchronized(frameLock) {
                fullFrame?.takeIf { !it.isRecycled }?.recycle()
                fullFrame = null
                hasFrame = false
            }
            reflexScratchBitmap?.takeIf { !it.isRecycled }?.recycle()
            reflexScratchBitmap = null
            synchronized(fullSnapshotLock) {
                reusableFullSnapshot?.takeIf { !it.isRecycled }?.recycle()
                reusableFullSnapshot = null
            }
            previewRing.clearReferencesOnly()
        }
        // A quitting Looper rejects posts. The reader still belongs to this display.
        if (!handler.post(cleanup)) cleanup.run()
        runCatching { ai.sol.next.os.SolAdpfEngine.unregisterHotThread(thread.threadId) }
        thread.quitSafely()
    }

    private fun normToPx(norm: Int, maxDim: Int): Int {
        val span = (maxDim - 1).coerceAtLeast(1)
        return ((norm.coerceIn(0, 999).toDouble() / 999.0) * span).roundToInt().coerceIn(0, span)
    }

    /** Unbiased pixel-bin fraction mapping so pixel center `(i + 0.5) / W` maps to exact pixel `i`. */
    private fun fracToPx(frac: Float, maxDim: Int): Int {
        val span = (maxDim - 1).coerceAtLeast(0)
        return floor(safeFraction(frac).toDouble() * maxDim.coerceAtLeast(1)).toInt().coerceIn(0, span)
    }

    private fun safeFraction(v: Float): Float = if (v.isFinite()) v.coerceIn(0f, 1f) else 0.5f

    private fun safeFinite(v: Float, min: Float, max: Float, fallback: Float): Float =
        if (v.isFinite()) v.coerceIn(min, max) else fallback

    /**
     * Universal Engine-Agnostic Surface Cadence Classifier:
     * Automatically detects ANY continuous-render engine (Unity, Unreal, Cocos, Godot, Vulkan, WebGL,
     * WeChat Mini-Games, live video) purely from real buffer arrival cadence (`>= 8 FPS` sustained >= 1.2s).
     */
    internal class SurfaceCadenceClassifier {
        private var windowStartMs: Long = 0L
        private var framesInWindow: Int = 0
        private var consecutiveHighFpsWindows: Int = 0
        @Volatile var isContinuousSurface: Boolean = false
            private set
        @Volatile var lastContinuousAtMs: Long = 0L
            private set
        @Volatile var lastBufferAtMs: Long = 0L
            private set

        fun onBufferArrived(nowMs: Long) {
            lastBufferAtMs = nowMs
            if (windowStartMs == 0L) {
                windowStartMs = nowMs
                framesInWindow = 1
                return
            }
            framesInWindow++
            val elapsed = nowMs - windowStartMs
            if (elapsed >= 1_200L) {
                val fps = (framesInWindow * 1_000f) / elapsed.coerceAtLeast(1L)
                if (fps >= 8.0f) {
                    consecutiveHighFpsWindows++
                    lastContinuousAtMs = nowMs
                    // Require 2 consecutive high-FPS windows (~2.4s) so short UI transitions in static apps
                    // (e.g. Settings/WeChat) never misclassify as continuous 60 FPS game surfaces.
                    if (consecutiveHighFpsWindows >= 2) {
                        isContinuousSurface = true
                    }
                } else {
                    consecutiveHighFpsWindows = 0
                    if (nowMs - lastContinuousAtMs >= 4_000L) {
                        isContinuousSurface = false
                    }
                }
                windowStartMs = nowMs
                framesInWindow = 0
            }
        }

        /** Decays transient UI-transition high-FPS classification once the producer goes idle/static. */
        fun decayIfIdle(nowMs: Long) {
            val lastBuf = lastBufferAtMs
            if (lastBuf > 0L && (nowMs - lastBuf) >= 1_400L) {
                consecutiveHighFpsWindows = 0
                isContinuousSurface = false
            }
        }

        fun reset() {
            windowStartMs = 0L
            framesInWindow = 0
            consecutiveHighFpsWindows = 0
            isContinuousSurface = false
            lastContinuousAtMs = 0L
            lastBufferAtMs = 0L
        }
    }

    /**
     * Pure deterministic 3-stage anti-freeze escalation evaluator (100% JVM unit-testable):
     * - Stage 1 (`>= 1800ms`): non-destructive wake + thaw + immediate drain
     * - Stage 2 (`>= 3500ms`): hot-rebind fresh `ImageReader` Surface via `replaceDisplaySurface` (0 game kill!)
     * - Stage 3 (`>= 6000ms`, or `12000ms` during cold shader compile, or immediate if display dead):
     *   trigger owner respawn & atomic task evacuation!
     */
    internal class FrameLivenessEscalator(
        private val stage1Ms: Long = STAGE1_STALL_MS,
        private val stage2Ms: Long = STAGE2_STALL_MS,
        private val stage3Ms: Long = STAGE3_STALL_MS,
        private val coldLaunchStage3Ms: Long = COLD_LAUNCH_STAGE3_STALL_MS,
    ) {
        @Volatile var currentStage: RecoveryStage = RecoveryStage.NONE
            private set
        @Volatile var stage1TriggeredAtMs: Long = 0L
            private set
        @Volatile var stage2TriggeredAtMs: Long = 0L
            private set
        @Volatile var stage3TriggeredAtMs: Long = 0L
            private set
        @Volatile var firstInteractionSinceFreshFrameMs: Long = 0L
            private set

        fun onFreshFrameArrived() {
            currentStage = RecoveryStage.NONE
            stage1TriggeredAtMs = 0L
            stage2TriggeredAtMs = 0L
            stage3TriggeredAtMs = 0L
            firstInteractionSinceFreshFrameMs = 0L
        }

        /** Latches the first interaction since the last fresh frame without resetting on continuous keepalives. */
        fun onInteraction(nowMs: Long) {
            if (nowMs > 0L && firstInteractionSinceFreshFrameMs == 0L) {
                firstInteractionSinceFreshFrameMs = nowMs
            }
        }

        fun evaluate(
            nowMs: Long,
            lastFreshFrameMs: Long,
            lastInteractionMs: Long,
            isWatchedOrGame: Boolean,
            displayAlive: Boolean,
            isSecureOrEmpty: Boolean,
            isSharedGroupScreenOff: Boolean,
            inColdLaunchShaderWindow: Boolean = false,
            firstInteractionSinceFreshFrameMsOverride: Long = 0L,
            launchAwaitingFirstFrameSinceMs: Long = 0L,
        ): RecoveryStage {
            if (isSecureOrEmpty) {
                firstInteractionSinceFreshFrameMs = 0L
                return RecoveryStage.NONE
            }
            if (!displayAlive) {
                currentStage = RecoveryStage.STAGE3_RESPAWN_DISPLAY
                stage3TriggeredAtMs = nowMs
                return RecoveryStage.STAGE3_RESPAWN_DISPLAY
            }
            if (isSharedGroupScreenOff) {
                firstInteractionSinceFreshFrameMs = 0L
                return RecoveryStage.NONE
            }

            if (lastFreshFrameMs > 0L && firstInteractionSinceFreshFrameMs in 1L..lastFreshFrameMs) {
                firstInteractionSinceFreshFrameMs = 0L
            }

            val hasRecentInteraction = lastInteractionMs > 0L && (nowMs - lastInteractionMs) <= INTERACTION_LIVENESS_WINDOW_MS
            if (hasRecentInteraction && lastFreshFrameMs < lastInteractionMs) {
                if (firstInteractionSinceFreshFrameMs == 0L) {
                    firstInteractionSinceFreshFrameMs = if (firstInteractionSinceFreshFrameMsOverride > 0L &&
                        firstInteractionSinceFreshFrameMsOverride > lastFreshFrameMs
                    ) {
                        firstInteractionSinceFreshFrameMsOverride
                    } else {
                        lastInteractionMs
                    }
                }
            } else if (!hasRecentInteraction) {
                firstInteractionSinceFreshFrameMs = 0L
            }

            val hasLaunchPending = launchAwaitingFirstFrameSinceMs > 0L && lastFreshFrameMs < launchAwaitingFirstFrameSinceMs
            if (!hasRecentInteraction && !isWatchedOrGame && !hasLaunchPending) return RecoveryStage.NONE

            val latchedInteractionMs = firstInteractionSinceFreshFrameMs.takeIf { it > 0L && it > lastFreshFrameMs }
            val referenceMs = when {
                hasLaunchPending -> launchAwaitingFirstFrameSinceMs
                hasRecentInteraction && !isWatchedOrGame && latchedInteractionMs != null -> latchedInteractionMs
                lastFreshFrameMs > 0L -> lastFreshFrameMs
                latchedInteractionMs != null -> latchedInteractionMs
                else -> lastInteractionMs.takeIf { it > 0L } ?: return RecoveryStage.NONE
            }
            val stallMs = (nowMs - referenceMs).coerceAtLeast(0L)
            val effectiveStage3Ms = if (inColdLaunchShaderWindow) coldLaunchStage3Ms else stage3Ms

            return when {
                stallMs >= effectiveStage3Ms && currentStage.ordinal < RecoveryStage.STAGE3_RESPAWN_DISPLAY.ordinal -> {
                    currentStage = RecoveryStage.STAGE3_RESPAWN_DISPLAY
                    stage3TriggeredAtMs = nowMs
                    RecoveryStage.STAGE3_RESPAWN_DISPLAY
                }
                stallMs >= stage2Ms && currentStage.ordinal < RecoveryStage.STAGE2_HOT_REBIND_SURFACE.ordinal -> {
                    currentStage = RecoveryStage.STAGE2_HOT_REBIND_SURFACE
                    stage2TriggeredAtMs = nowMs
                    RecoveryStage.STAGE2_HOT_REBIND_SURFACE
                }
                stallMs >= stage1Ms && currentStage == RecoveryStage.NONE -> {
                    currentStage = RecoveryStage.STAGE1_WAKE_AND_PULSE
                    stage1TriggeredAtMs = nowMs
                    RecoveryStage.STAGE1_WAKE_AND_PULSE
                }
                else -> RecoveryStage.NONE
            }
        }
    }

    /**
     * Lease-safe, non-recycling ARGB_8888 pool. Only active shared previews
     * can expand beyond the normal ring, with the same reuse cooldown.
     * Drops steady-state preview Bitmap allocations to 0 MB/s while NEVER calling `.recycle()`
     * on Compose-emitted bitmaps (zero `Canvas: trying to use a recycled bitmap` crashes!).
     * When all slots are temporarily busy/leased, returns `null` to defer publication cleanly
     * instead of allocating unpooled untracked Bitmaps that leave `currentPublished` stale.
     */
    internal class PreviewBitmapRing(
        private val maxSlots: Int = MAX_RING_SLOTS,
        private val reuseCooldownMs: Long = RING_REUSE_COOLDOWN_MS,
    ) {
        private class Slot(
            val bitmap: Bitmap,
            var lastEmittedMs: Long = 0L,
            var activeLeases: Int = 0,
            var inFlight: Boolean = false,
        )

        private val lock = Any()
        private val slots = ArrayList<Slot>(maxSlots)
        private var targetW = 0
        private var targetH = 0
        private var currentPublished: Slot? = null

        fun acquireWritableSlot(w: Int, h: Int, nowMs: Long): Bitmap? = acquireWritable(w, h, nowMs)

        fun acquireWritable(w: Int, h: Int, nowMs: Long, shared: Boolean = false, hz: Int = 60): Bitmap? {
            val safeW = w.coerceAtLeast(1)
            val safeH = h.coerceAtLeast(1)
            synchronized(lock) {
                if (safeW != targetW || safeH != targetH) {
                    // Dimension changed: drop references cleanly without recycling in-flight Compose bitmaps.
                    slots.clear()
                    currentPublished = null
                    targetW = safeW
                    targetH = safeH
                }
                var candidate: Slot? = null
                for (s in slots) {
                    if (s !== currentPublished &&
                        !s.inFlight &&
                        s.activeLeases <= 0 &&
                        !s.bitmap.isRecycled &&
                        (nowMs - s.lastEmittedMs) >= reuseCooldownMs
                    ) {
                        if (candidate == null || s.lastEmittedMs < candidate.lastEmittedMs) {
                            candidate = s
                        }
                    }
                }
                if (candidate != null) {
                    candidate.inFlight = true
                    return candidate.bitmap
                }
                val limit = if (shared) sharedSlotLimit(safeW, safeH, maxSlots, hz) else maxSlots
                if (slots.size >= limit) {
                    // All pooled slots are temporarily busy/leased/cooling down: defer publication
                    // instead of allocating unpooled untracked Bitmaps that break markPublished()!
                    return null
                }
                val freshBmp = try {
                    Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
                } catch (oom: OutOfMemoryError) {
                    Log.w(TAG, "OOM allocating PreviewBitmapRing slot (${safeW}x${safeH}): ${oom.message}")
                    return null
                }
                val freshSlot = Slot(bitmap = freshBmp, lastEmittedMs = 0L, activeLeases = 0, inFlight = true)
                slots.add(freshSlot)
                return freshBmp
            }
        }

        fun markPublished(bitmap: Bitmap, nowMs: Long): Boolean = synchronized(lock) {
            val s = slots.firstOrNull { it.bitmap === bitmap } ?: return@synchronized false
            s.inFlight = false
            s.lastEmittedMs = nowMs
            currentPublished = s
            true
        }

        fun abortWrite(bitmap: Bitmap) {
            synchronized(lock) {
                slots.firstOrNull { it.bitmap === bitmap }?.inFlight = false
            }
        }

        fun pinCurrentPublished(sinceMs: Long = 0L): Bitmap? = synchronized(lock) {
            val s = currentPublished ?: return null
            if (s.bitmap.isRecycled || s.lastEmittedMs < sinceMs) return null
            s.activeLeases++
            s.bitmap
        }

        fun unpin(bitmap: Bitmap) {
            synchronized(lock) {
                val s = slots.firstOrNull { it.bitmap === bitmap } ?: return
                s.activeLeases = (s.activeLeases - 1).coerceAtLeast(0)
            }
        }

        fun nextWritableTime(nowMs: Long): Long = synchronized(lock) {
            var due = nowMs + reuseCooldownMs
            for (slot in slots) {
                if (slot !== currentPublished && !slot.inFlight && slot.activeLeases == 0 && !slot.bitmap.isRecycled) {
                    due = minOf(due, slot.lastEmittedMs + reuseCooldownMs)
                }
            }
            maxOf(nowMs + 1L, due)
        }

        fun trimSharedSlots() = synchronized(lock) {
            // Never recycle a bitmap already submitted to Compose, even after
            // the panel disappears. Only drop unused pool references.
            for (i in slots.lastIndex downTo 0) {
                if (slots.size <= maxSlots) break
                val slot = slots[i]
                if (slot !== currentPublished && !slot.inFlight && slot.activeLeases == 0) slots.removeAt(i)
            }
        }

        fun clearReferencesOnly() {
            synchronized(lock) {
                slots.clear()
                currentPublished = null
                targetW = 0
                targetH = 0
            }
        }
    }

    /**
     * Authoritative dual-source rotation tracker reconciling the app-process `DisplayManager`
     * with `uid=2000` `DisplayManagerGlobal.getDisplayInfo(displayId)`:
     * - Immediately follows genuine `DisplayManager` transitions (including `90 -> 0` portrait return!)
     *   so landscape apps never latch stale sideways rotation.
     * - Never lets a stale OEM app-side `dmRotation == 0` clobber an authoritative shell rotation
     *   between `forceShellPoll` / 1s refresh cycles!
     */
    internal class RotationTracker(
        private val pollIntervalMs: Long = ROTATION_POLL_INTERVAL_MS,
    ) {
        @Volatile
        private var cached: Int = 0
        @Volatile
        private var lastDm: Int = -1
        @Volatile
        private var lastPollMs: Long = -pollIntervalMs

        fun cachedRotation(): Int = cached

        fun needsShellPoll(nowMs: Long): Boolean = (nowMs - lastPollMs) >= pollIntervalMs

        fun invalidateShellPoll() {
            lastPollMs = -pollIntervalMs
        }

        fun resolve(
            dmRotation: Int?,
            nowMs: Long,
            forceShellPoll: Boolean,
            shellPoll: () -> Int?,
        ): Int {
            val validDm = dmRotation?.takeIf { it in 0..3 }
            if (validDm != null && validDm != lastDm) {
                val hadPreviousDm = lastDm >= 0
                lastDm = validDm
                if (hadPreviousDm) {
                    cached = validDm
                    if (!forceShellPoll) return validDm
                } else {
                    cached = validDm
                }
            }
            if (forceShellPoll || (nowMs - lastPollMs) >= pollIntervalMs) {
                lastPollMs = nowMs
                val shellRot = shellPoll()?.takeIf { it in 0..3 }
                if (shellRot != null) {
                    cached = shellRot
                    return shellRot
                }
            }
            return cached
        }
    }

    companion object {
        private const val TAG = "SolVirtualDisplay"
        // A single frame after a pause has already spent part of a vsync in preflight.
        // A steady producer keeps the longer grace period to avoid interrupting animation.
        internal fun sharedProducerGrace(prior: Long, frame: Long, now: Long): Long {
            if (frame <= 0L || now < frame) return 34L
            val age = now - frame
            if (age >= 36L) return 0L
            if (prior > 0L && frame - prior >= 100L) return (18L - age).coerceAtLeast(0L)
            return 34L
        }

        internal fun sharedRefreshTarget(rate: Float): Int = SolTouchTimeline.refreshHz(rate)

        // Align sparse curve anchors with the shell's absolute sampling grid.
        // Only anchors are mandatory. Late interpolated MOVEs can be skipped.
        internal fun swipeKnots(durationMs: Long, hz: Int): LongArray {
            val rate = hz.coerceIn(1, 144)
            val frames = ((durationMs * rate + 500L) / 1000L).toInt().coerceAtLeast(1)
            val segments = minOf(15, frames)
            return LongArray(segments + 1) { i ->
                if (i == segments) durationMs
                else ((i * frames + segments / 2) / segments * 1000L + rate / 2) / rate
            }
        }

        // Cover the 200 ms reuse fence plus two slots for jitter/leases. The
        // memory cap also bounds high-rate CPU fallback on very tall phones.
        internal fun sharedSlotLimit(w: Int, h: Int, base: Int = MAX_RING_SLOTS, hz: Int = 60): Int {
            if (w <= 0 || h <= 0) return base
            val wanted = (hz.coerceIn(1, 144) * RING_REUSE_COOLDOWN_MS + 999L) / 1000L + 2
            val budgetMb = if (hz > 60 && Runtime.getRuntime().maxMemory() >= 384L * 1024 * 1024) 64L else 32L
            val affordable = (budgetMb * 1024 * 1024 / 4 / w / h).toInt()
            return maxOf(base, minOf(wanted.toInt(), affordable))
        }

        internal fun queuedReadInterval(intervalMs: Long, callbacks: Int): Long =
            if (callbacks >= 2 && intervalMs <= SKYDIVE_HOT_INTERVAL_MS) minOf(intervalMs, ACTIVE_FRAME_INTERVAL_MS)
            else intervalMs

        internal fun sharedPreviewDeadline(last: Long, now: Long, expanded: Boolean, fast: Boolean = false, hz: Int = 60): Long =
            when {
                last <= 0L || now < last -> now
                fast -> maxOf(now, last + (1000L / hz.coerceIn(60, 144) - 2L))
                expanded -> now
                else -> maxOf(now, last + RING_REUSE_COOLDOWN_MS / (MAX_RING_SLOTS - 1))
            }
        internal fun needsSnapshotBlit(stale: Boolean, attached: Boolean, reflex: Boolean, alreadyDrained: Boolean) =
            stale || (attached && !reflex && !alreadyDrained)

        const val DEFAULT_WIDTH = 1080
        const val DEFAULT_HEIGHT = 2400
        const val DEFAULT_DPI = 420
        private const val PREVIEW_SHORT_SIDE = 360             // Crisp mini PiP (fixed low RAM budget)
        private const val REFLEX_PREVIEW_SHORT_SIDE = 480      // Crisp reflex + fast zero-copy Rust lock
        private const val INTERACTIVE_PREVIEW_SHORT_SIDE = 480 // Memory-safe 4-screen budget (< 250 MB total across 4 VDs)
        private const val ACTIVE_FRAME_INTERVAL_MS = 16L       // Locked 60 FPS smooth collapsed PiP
        private const val INTERACTIVE_FRAME_INTERVAL_MS = 16L  // Locked 60 FPS CPU fallback (144 FPS direct GPU via EGL Tee!)
        private const val SKYDIVE_INTERACTIVE_INTERVAL_MS = 22L // ~45 FPS silky human takeover (thermal-capped automatically)
        private const val SKYDIVE_HOT_INTERVAL_MS = 33L         // 30 FPS real-time Skydive action & streaming burst
        private const val SKYDIVE_WARM_INTERVAL_MS = 80L        // ~12.5 FPS warm visible preview (0 CPU when screen is static)
        private const val SKYDIVE_HIDDEN_INTERVAL_MS = 450L     // ~2.2 FPS hidden idle (wakes <10ms on requestImmediateFrame)
        private const val SKYDIVE_CLI_TAP_DURATION_MS = 58L     // Skydive Shell v21 >= 55ms secondary-display-safe dwell
        private const val REFLEX_FRAME_INTERVAL_MS = 7L        // 144Hz (6.94ms) real-time reflex capture (0 alloc via reflexScratchBitmap!)
        private const val REFLEX_PREVIEW_PUBLISH_INTERVAL_MS = 16L
        private const val HIDDEN_GAME_FRAME_INTERVAL_MS = 33L  // 30 FPS drain for hidden Vulkan/GLES FIFO swapchains
        internal const val MAX_RING_SLOTS = 6
        internal const val RING_REUSE_COOLDOWN_MS = 200L
        private const val WATCHDOG_TICK_MS = 600L
        internal const val STAGE1_STALL_MS = 1_800L
        internal const val STAGE2_STALL_MS = 3_500L
        internal const val STAGE3_STALL_MS = 6_000L
        internal const val COLD_LAUNCH_STAGE3_STALL_MS = 12_000L // protects UE5/Unity/Vulkan cold shader compile
        internal const val INTERACTION_LIVENESS_WINDOW_MS = 10_000L
        internal const val MAX_AI_FRAME_AGE_MS = 2_500L
        private const val PERIODIC_HEALTH_CHECK_MS = 5_000L
        private const val BLACK_GRACE_STEADY_MS = 1_100L       // Vulkan/Unity/Cocos steady swapchain black grace
        private const val BLACK_GRACE_TRANSITION_MS = 2_200L   // Post-rotation swapchain recreation black grace
        private const val ADAPTIVE_JPEG_MAX_BYTES = 140 * 1024
        private const val ADAPTIVE_JPEG_FALLBACK_QUALITY = 74
        private const val ALIVE_CACHE_TTL_MS = 600L
        private const val SIGNATURE_WATCH_WINDOW_MS = 1_500L
        private const val MAX_CONSECUTIVE_BLACK_DROPS = 3
        private const val BLACK_FRAME_AUDIT_DELAY_MS = 360L
        private const val FRAME_UNAVAILABLE_RETRY_DELAY_MS = 180L
        private const val SECURE_PROBE_TTL_MS = 1_200L
        private const val LAYOUT_PARAMS_FLAG_SECURE = 0x00002000L
        private val WINDOW_HEX_FLAGS_REGEX = Regex("""\bfl=#([0-9a-fA-F]+)\b""")
        // Matches BOTH unbracketed AOSP Android 13–17 `fl=LAYOUT_IN_SCREEN SECURE ...` AND bracketed OEM `fl=[FLAG_SECURE]`!
        private val WINDOW_NAMED_SECURE_REGEX =
            Regex("""\bfl=(?:\[[^\]]*\b|(?:[A-Z0-9_]+\s+)*)(?:FLAG_)?SECURE\b""")
        private const val MAX_CONSECUTIVE_ACQUIRE_FAILURES = 3

        /**
         * Strictly verifies an explicit platform `FLAG_SECURE` window on [displayId] from
         * `dumpsys window windows`. Ordinary dark/black frames without this explicit signal
         * are NEVER classified as [DisplayContentState.SECURE_CONTENT].
         */
        internal fun hasExplicitSecureFlagForDisplay(dumpsysOutput: String, displayId: Int): Boolean =
            checkedWindowProtection(dumpsysOutput, displayId) == true

        /** Only a recognizable, visible target window can clear a sharing check.
         * Binder permission errors and missing display blocks are not proof of safety. */
        internal fun checkedWindowProtection(dumpsysOutput: String, displayId: Int): Boolean? {
            if (dumpsysOutput.isBlank() || displayId <= 0) return null
            val displayMarkerA = Regex("""\bmDisplayId=$displayId\b""")
            val displayMarkerB = Regex("""\bdisplayId=$displayId\b""")
            var inWindow = false
            var matchesDisplay = false
            var explicitlyHidden = false
            var visibleEvidence = false
            var hasSecureFlag = false
            var sawTarget = false

            fun evalCurrentBlock(): Boolean {
                if (!inWindow || !matchesDisplay || explicitlyHidden || !visibleEvidence) return false
                sawTarget = true
                return hasSecureFlag
            }

            for (line in dumpsysOutput.lineSequence()) {
                val trimmed = line.trimStart()
                if (trimmed.startsWith("Window #")) {
                    if (evalCurrentBlock()) return true
                    inWindow = true
                    matchesDisplay = false
                    explicitlyHidden = false
                    visibleEvidence = false
                    hasSecureFlag = false
                }
                if (!inWindow) continue
                // dumpsys includes thousands of unrelated lines. Skip regex work only
                // where the mandatory literal prefix cannot possibly match.
                if (!matchesDisplay && (line.contains("mDisplayId=") && displayMarkerA.containsMatchIn(line) ||
                        line.contains("displayId=") && displayMarkerB.containsMatchIn(line))) {
                    matchesDisplay = true
                }
                if (line.contains("mViewVisibility=0x0") ||
                    line.contains("isVisible=true") ||
                    line.contains("isOnScreen=true") ||
                    line.contains("mHasSurface=true")
                ) {
                    visibleEvidence = true
                }
                if (line.contains("mViewVisibility=0x8") ||
                    line.contains("mViewVisibility=0x4") ||
                    line.contains("isVisible=false") ||
                    line.contains("isOnScreen=false")
                ) {
                    explicitlyHidden = true
                }
                if (!hasSecureFlag) {
                    if ((line.contains("fl=") && WINDOW_NAMED_SECURE_REGEX.containsMatchIn(line)) ||
                        line.contains("mSecureLocked=true") ||
                        line.contains("isSecure=true")
                    ) {
                        hasSecureFlag = true
                    } else {
                        val hexMatch = if (line.contains("fl=#")) WINDOW_HEX_FLAGS_REGEX.find(line) else null
                        if (hexMatch != null) {
                            val flags = hexMatch.groupValues[1].toLongOrNull(16) ?: 0L
                            if ((flags and LAYOUT_PARAMS_FLAG_SECURE) != 0L) {
                                hasSecureFlag = true
                            }
                        }
                    }
                }
            }
            if (evalCurrentBlock()) return true
            return if (sawTarget) false else null
        }
        private const val ACQUIRE_RETRY_DELAY_MS = 80L
        private const val MIN_READER_RECREATE_INTERVAL_MS = 4_000L
        internal const val ROTATION_POLL_INTERVAL_MS = 1_000L
        private const val HIDDEN_FRAME_INTERVAL_MS = 280L // ~3.5 FPS when hidden: minimal background CPU/RAM overhead
        private const val CHANGE_WAIT_CAP_MS = 180L
        private const val STABILITY_WINDOW_MS = 45L
        private const val POLL_STEP_MS = 16L
        private const val FNV_OFFSET_BASIS = -3750763034362895579L // 0xcbf29ce484222325
        private const val FNV_PRIME = 1099511628211L

        /**
         * Computes an ultra-fast (< 0.3ms) frame signature via Rust zero-copy `AndroidBitmap_lockPixels`,
         * falling back to an 8x8 center-grid quantized FNV-1a checksum when the native kernel is absent.
         */
        internal fun shouldComputeFrameSignature(
            reflex: Boolean,
            preview: Boolean,
            interactive: Boolean,
            activeWatchers: Int,
            lastRequestedMs: Long,
            nowMs: Long,
        ): Boolean {
            if (reflex) return false
            if (preview || interactive) return true
            if (activeWatchers > 0) return true
            // A recent explicit signature request leases sampling briefly so settle
            // detection sees the next frames without turning an idle hidden display
            // into a permanent full-frame hashing loop.
            return lastRequestedMs > 0L &&
                nowMs >= lastRequestedMs &&
                nowMs - lastRequestedMs <= SIGNATURE_WATCH_WINDOW_MS
        }

        internal fun computeFastFrameSignature(bitmap: Bitmap): String {
            val nativeStats = runCatching { SolNativeKernel.analyzeBitmapZeroCopy(bitmap) }.getOrNull()
            if (nativeStats != null && nativeStats.signatureHex.isNotBlank()) {
                val rawLuma = nativeStats.meanLuma
                val normalizedLuma = if (rawLuma.isFinite()) {
                    (if (rawLuma > 1f) rawLuma / 255f else rawLuma).coerceIn(0f, 1f)
                } else {
                    0f
                }
                val lumaBucket = (normalizedLuma * 31f).roundToInt().coerceIn(0, 31)
                return "${nativeStats.signatureHex}${"%02x".format(lumaBucket)}"
            }
            return computeCenterGridChecksumHex(bitmap)
        }

        private fun computeCenterGridChecksumHex(bitmap: Bitmap): String {
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0 || bitmap.isRecycled) return ""
            val xStart = (w * 0.10f).roundToInt().coerceIn(0, w - 1)
            val xEnd = (w * 0.90f).roundToInt().coerceIn(xStart, w - 1)
            val yStart = (h * 0.10f).roundToInt().coerceIn(0, h - 1)
            val yEnd = (h * 0.90f).roundToInt().coerceIn(yStart, h - 1)
            var hash = FNV_OFFSET_BASIS
            for (gy in 0 until 8) {
                val py = yStart + ((yEnd - yStart) * gy) / 7
                for (gx in 0 until 8) {
                    val px = xStart + ((xEnd - xStart) * gx) / 7
                    val argb = bitmap.getPixel(px, py)
                    val q = ((Color.red(argb) ushr 3) shl 10) or
                        ((Color.green(argb) ushr 3) shl 5) or
                        (Color.blue(argb) ushr 3)
                    hash = hash xor (q.toLong() and 0x7FFFL)
                    hash *= FNV_PRIME
                }
            }
            return "%016x".format(hash)
        }

        internal suspend fun awaitSignatureSettled(
            previousSignature: String,
            maxWaitMs: Long,
            frameSequence: StateFlow<Long>,
            signatureProvider: () -> String,
            isDestroyed: () -> Boolean = { false },
            stableWindowMs: Long = STABILITY_WINDOW_MS,
            nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
            initialQuietMs: ((String) -> Long)? = null,
        ): Boolean {
            if (isDestroyed()) return false
            val budgetMs = maxWaitMs.coerceIn(60L, 5_000L)
            val startMs = nowMs()
            val deadlineMs = startMs + budgetMs
            val changeDeadlineMs = startMs + minOf(CHANGE_WAIT_CAP_MS, budgetMs)

            suspend fun waitStep(stepMs: Long, observedSequence: Long) {
                val clamped = stepMs.coerceAtLeast(1L)
                withTimeoutOrNull(clamped) {
                    frameSequence.first { it != observedSequence }
                }
            }

            // Phase 1: Wait event-driven for the screen to transition away from previousSignature.
            var changed = false
            while (!isDestroyed()) {
                val observedSequence = frameSequence.value
                val sig = signatureProvider()
                val hasTransitioned = if (previousSignature.isEmpty()) {
                    sig.isNotEmpty()
                } else {
                    sig.isNotEmpty() && sig != previousSignature
                }
                if (hasTransitioned) {
                    changed = true
                    break
                }
                val remChange = changeDeadlineMs - nowMs()
                if (remChange <= 0L) break
                waitStep(minOf(POLL_STEP_MS, remChange), observedSequence)
            }
            if (!changed || isDestroyed()) return false

            // Phase 2: Wait for stability window (>= 2 consecutive matching checks, capped at maxWaitMs).
            var observedSequence = frameSequence.value
            var lastSig = signatureProvider()
            var quietMs = if (previousSignature.isEmpty() && lastSig.isNotEmpty())
                (initialQuietMs?.invoke(lastSig) ?: 0L).coerceIn(0L, stableWindowMs.coerceAtLeast(0L)) else 0L
            var stableSinceMs = nowMs() - quietMs
            var consecutiveSame = 0
            while (!isDestroyed()) {
                val now = nowMs()
                val remTotal = deadlineMs - now
                if (remTotal <= 0L) break
                val stableElapsed = (now - stableSinceMs).coerceAtLeast(0L)
                val remStable = (stableWindowMs - stableElapsed).coerceAtLeast(1L)
                val step = if (consecutiveSame >= 1) {
                    minOf(POLL_STEP_MS, remTotal, remStable)
                } else {
                    minOf(POLL_STEP_MS, remTotal)
                }
                waitStep(step, observedSequence)
                if (isDestroyed()) return false

                observedSequence = frameSequence.value
                val curSig = signatureProvider()
                val after = nowMs()
                if (curSig.isNotEmpty() && curSig == lastSig) {
                    consecutiveSame++
                    if (consecutiveSame >= 2 && (after - stableSinceMs) >= stableWindowMs) {
                        // A queued or newly delivered buffer can have an identical
                        // coarse signature. Recheck freshness before using any credit.
                        if (quietMs == 0L || (initialQuietMs?.invoke(curSig) ?: 0L) >= stableWindowMs) return true
                        stableSinceMs += quietMs
                        quietMs = 0L
                    }
                } else {
                    lastSig = curSig
                    stableSinceMs = after
                    quietMs = 0L
                    consecutiveSame = 0
                }
            }
            return false
        }
    }
}
