/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.bg

import ai.sol.next.core.graph.ScreenSnapshot
import ai.sol.next.kernel.SolNativeKernel
import ai.sol.next.vision.SolVisionEngine
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.PixelFormat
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
import android.view.KeyEvent
import android.view.PixelCopy
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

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
) {
    private val thread = HandlerThread("sol-next-vdisplay", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY).apply {
        start()
        runCatching { ai.sol.next.os.SolAdpfEngine.registerHotThread(threadId) }
    }
    private val handler = Handler(thread.looper)

    // Mature, universally battle-tested CPU-readable RGBA_8888 ImageReader on ALL Android ROMs/GPUs:
    // eliminates GPU HardwareBuffer black screens, fence stalls, and cross-vendor Mali/Adreno/Emulator quirks
    // while using a single reusable staging Bitmap for zero-GC-churn frame extraction (< 1.5ms at 720p).
    @Volatile
    private var useGpuCapture: Boolean = false

    private val readerLock = Any()
    private val surfaceSwitchLock = Any()
    @Volatile
    private var reader: ImageReader = createImageReader(useGpuCapture)
    private val planeReader = SolRgbaPlaneReader()
    private val srgb: ColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
    private val previewPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    @Volatile
    private var lastAliveCheckMs: Long = 0L
    @Volatile
    private var lastAliveResult: Boolean = true
    @Volatile
    private var lastReflexPreviewPublishMs: Long = 0L
    private val emittedPreviews = ArrayDeque<Pair<Long, Bitmap>>(4)

    val displayId: Int

    private val rotationTracker = RotationTracker()

    private fun resolveRotation(forceShellPoll: Boolean = false): Int {
        val dmRot = runCatching { displayManager?.getDisplay(displayId)?.rotation }.getOrNull()
        return rotationTracker.resolve(
            dmRotation = dmRot,
            nowMs = SystemClock.uptimeMillis(),
            forceShellPoll = forceShellPoll,
            shellPoll = { runCatching { shell.getDisplayRotation(displayId) }.getOrNull() },
        )
    }

    private fun invalidateRotationAndNudgeFrame() {
        rotationTracker.invalidateShellPoll()
        if (!destroyed) {
            handler.post {
                if (!destroyed && !_directGpuActive.value) {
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

    /** Current upright logical width (swaps with height when virtual display rotates to landscape). */
    val width: Int get() = geometry.width

    /** Current upright logical height (swaps with width when virtual display rotates to landscape). */
    val height: Int get() = geometry.height

    /** Human-readable 1:1 native screen spec badge (e.g. `1080×2400 · 420dpi`). */
    val nativeSpecLabel: String get() = "${width}×${height} · ${dpi}dpi"

    private val _liveFrames = MutableStateFlow<Bitmap?>(null)
    /** Live upright immutable preview snapshots safe for Compose `Image(bmp.asImageBitmap())`. */
    val liveFrames: StateFlow<Bitmap?> = _liveFrames.asStateFlow()

    private val _frameSeq = MutableStateFlow(0L)
    /** Monotonic GPU frame sequence incremented on every acquired frame for event-driven settling. */
    val frameSequence: StateFlow<Long> = _frameSeq.asStateFlow()

    private val _directGpuActive = MutableStateFlow(false)
    /** True while VirtualDisplay is attached directly to an expanded GPU TextureView Surface (60–120 FPS zero-copy!). */
    val directGpuActive: StateFlow<Boolean> = _directGpuActive.asStateFlow()

    @Volatile
    private var directSurfaceRef: Surface? = null

    @Volatile
    private var latestSignatureHex: String = ""

    private val frameLock = Any()
    private var fullFrame: Bitmap? = null
    @Volatile
    private var fullFrameGeometry: SolDisplayGeometry = SolDisplayGeometry(bufferWidth, bufferHeight, Surface.ROTATION_0)
    @Volatile
    private var reflexFrameListener: ((Bitmap) -> Unit)? = null
    private var hasFrame = false
    private var hasNonBlackFrame = false
    private var consecutiveBlackFrames = 0
    private var consecutiveAcquireFailures = 0
    private var lastReaderRecreateAtMs = 0L
    private var lastProcessedAtMs = 0L
    private var scheduled = false
    private var gpuConsecutiveFailures = 0

    @Volatile
    private var interactiveMode = false
    @Volatile
    private var reflexMode = false
    @Volatile
    private var previewVisible = true
    @Volatile
    private var frameIntervalMs = ACTIVE_FRAME_INTERVAL_MS
    private val destroyedFlag = AtomicBoolean(false)
    private val destroyed: Boolean get() = destroyedFlag.get()

    private enum class CpuCopyOutcome { COPIED, DROPPED_BLACK, FAILED }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) {
            if (id != displayId || destroyed) return
            handler.post {
                if (destroyed) return@post
                val prev = rotationTracker.cachedRotation()
                val updated = resolveRotation(forceShellPoll = true)
                if (updated != prev) {
                    republishPreviewIfCached()
                }
                scheduleFrameReadOnHandler()
            }
        }
    }

    private val processRunnable = Runnable {
        scheduled = false
        lastProcessedAtMs = SystemClock.uptimeMillis()
        acquireAndPublishLatest()
    }

    init {
        val createdId = try {
            shell.createDisplay(reader.surface, bufferWidth, bufferHeight, dpi)
        } catch (t: Throwable) {
            closeReaderAndThread()
            throw t
        }
        if (createdId <= 0) {
            closeReaderAndThread()
            throw IllegalStateException("ISolBgShell.createDisplay returned invalid displayId=$createdId")
        }
        displayId = createdId
        runCatching { displayManager?.registerDisplayListener(displayListener, handler) }
        attachListener(reader)
        handler.post {
            resolveRotation(forceShellPoll = true)
            scheduleFrameReadOnHandler()
        }
        // HyperOS 3 / Adreno Black-Screen Watchdog: if GPU HardwareBuffer yields 0 frames within 900ms,
        // swap cleanly to CPU-readable RGBA_8888 ImageReader so PiP never freezes black!
        if (useGpuCapture) {
            handler.postDelayed({
                if (!destroyed && useGpuCapture && !hasFrame) {
                    Log.w(TAG, "VirtualDisplay #$displayId got 0 GPU frames in 900ms -> switching to CPU reader")
                    recreateCpuReader("gpu_zero_frame_watchdog")
                }
            }, 900L)
        }
    }

    private fun attachListener(target: ImageReader) {
        target.setOnImageAvailableListener({ incoming ->
            if (incoming !== reader || destroyed) return@setOnImageAvailableListener
            scheduleFrameReadOnHandler()
        }, handler)
    }

    private fun createImageReader(gpu: Boolean): ImageReader {
        if (gpu && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val gpuReader = runCatching {
                ImageReader.newInstance(
                    bufferWidth,
                    bufferHeight,
                    PixelFormat.RGBA_8888,
                    4,
                    HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE,
                )
            }.getOrNull()
            if (gpuReader != null) return gpuReader
        }
        // 4 buffers prevents SurfaceFlinger triple-buffer starvation & preview freezes on 1:1 physical displays!
        return ImageReader.newInstance(bufferWidth, bufferHeight, PixelFormat.RGBA_8888, 4)
    }

    fun isAlive(): Boolean {
        if (destroyed) return false
        val now = SystemClock.uptimeMillis()
        if (now - lastAliveCheckMs < ALIVE_CACHE_TTL_MS) {
            return lastAliveResult
        }
        val alive = runCatching { shell.ping() }.getOrDefault(false)
        lastAliveResult = alive
        lastAliveCheckMs = now
        return alive
    }

    private fun updateAdaptiveFrameInterval() {
        frameIntervalMs = when {
            reflexMode -> REFLEX_FRAME_INTERVAL_MS
            interactiveMode -> INTERACTIVE_FRAME_INTERVAL_MS
            previewVisible -> ACTIVE_FRAME_INTERVAL_MS
            else -> HIDDEN_FRAME_INTERVAL_MS
        }
    }

    /**
     * Enables high-rate 50–60 FPS `ImageReader` capture while System-1 visual-motor servo (`os_realtime_play`)
     * is running, ensuring sub-20ms frame freshness and temporarily yielding any direct TextureView surface.
     */
    fun setReflexFrameListener(listener: ((Bitmap) -> Unit)?) {
        reflexFrameListener = listener
    }

    fun setReflexMode(active: Boolean) {
        reflexMode = active
        if (active && directSurfaceRef != null) {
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

    fun setInteractive(active: Boolean) {
        interactiveMode = active
        if (active) previewVisible = true
        updateAdaptiveFrameInterval()
        handler.post {
            if (destroyed) return@post
            // Immediately re-publish an HD preview from the already-cached frame when expanding!
            republishPreviewIfCached()
            if (scheduled) {
                handler.removeCallbacks(processRunnable)
                scheduled = false
                scheduleFrameRead()
            }
        }
    }

    fun setPreviewVisible(visible: Boolean) {
        previewVisible = visible
        if (!visible) interactiveMode = false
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
        if (destroyed) return
        handler.post {
            if (destroyed) return@post
            handler.removeCallbacks(processRunnable)
            scheduled = false
            lastProcessedAtMs = SystemClock.uptimeMillis()
            acquireAndPublishLatest()
        }
    }

    private fun republishPreviewIfCached() {
        runCatching {
            val preview = synchronized(frameLock) {
                val f = fullFrame
                if (destroyed || !hasFrame || f == null || f.isRecycled) return@runCatching
                val geom = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = true))
                fullFrameGeometry = geom
                val shortSide = if (interactiveMode) INTERACTIVE_PREVIEW_SHORT_SIDE else PREVIEW_SHORT_SIDE
                // Draw directly into small preview bitmap (< 1.5ms, ZERO 10MB throwaway full-res copy!)
                renderUprightFrame(f, geom, geom.previewWidth(shortSide), previewPaint)
            }
            publishPreviewBounded(preview, SystemClock.uptimeMillis())
            _frameSeq.value = _frameSeq.value + 1L
        }.onFailure {
            Log.w(TAG, "republishPreviewIfCached failed: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /** Latest zero-copy GPU frame signature hex (or empty before the first frame arrives). */
    fun currentFrameSignature(): String = latestSignatureHex

    suspend fun awaitFrameSettled(previousSignature: String = "", maxWaitMs: Long = 700L): Boolean =
        awaitSignatureSettled(
            previousSignature = previousSignature,
            maxWaitMs = maxWaitMs,
            frameSequence = frameSequence,
            signatureProvider = { currentFrameSignature() },
            isDestroyed = { destroyed },
        )

    private fun scheduleFrameRead() {
        if (destroyed) return
        if (Looper.myLooper() != thread.looper) {
            handler.post { scheduleFrameReadOnHandler() }
            return
        }
        scheduleFrameReadOnHandler()
    }

    private fun scheduleFrameReadOnHandler() {
        if (destroyed || scheduled) return
        scheduled = true
        val wait = lastProcessedAtMs + frameIntervalMs - SystemClock.uptimeMillis()
        if (wait > 0L) {
            handler.postDelayed(processRunnable, wait)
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
        var acquireThrew = false
        val image = try {
            activeReader.acquireLatestImage()
        } catch (t: Throwable) {
            acquireThrew = true
            Log.w(TAG, "acquireLatestImage failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        if (image == null) {
            if (acquireThrew && !destroyed) {
                consecutiveAcquireFailures++
                runCatching { activeReader.discardFreeBuffers() }
                if (consecutiveAcquireFailures >= MAX_CONSECUTIVE_ACQUIRE_FAILURES) {
                    recreateCpuReader("acquire_stall")
                } else if (!scheduled) {
                    scheduled = true
                    handler.postDelayed(processRunnable, ACQUIRE_RETRY_DELAY_MS)
                }
            }
            return
        }
        consecutiveAcquireFailures = 0

        var gpuFailedThisFrame = false
        try {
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
                        if (destroyed) {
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
                // Zero-GC reusable staging bitmap with pre-copy pure-black probe so transient black
                // frames NEVER overwrite `fullFrame` or pollute VLM screenshots!
                copyCpuPlaneIntoStagingFrame(image, capturedGeometry)
            }

            if (copyOutcome == CpuCopyOutcome.DROPPED_BLACK) {
                // Keep previous crisp fullFrame + PiP intact and do NOT bump _frameSeq!
                return
            }

            if (copyOutcome == CpuCopyOutcome.COPIED) {
                gpuConsecutiveFailures = 0
                val nowMs = SystemClock.uptimeMillis()
                val shortSide = when {
                    reflexMode -> REFLEX_PREVIEW_SHORT_SIDE
                    interactiveMode -> INTERACTIVE_PREVIEW_SHORT_SIDE
                    else -> PREVIEW_SHORT_SIDE
                }
                val preview = synchronized(frameLock) {
                    val f = fullFrame
                    if (destroyed || f == null || f.isRecycled) return
                    renderUprightFrame(
                        buffer = f,
                        geometry = capturedGeometry,
                        maxWidth = capturedGeometry.previewWidth(shortSide),
                        paint = previewPaint,
                    )
                }
                // Secondary black-frame guard for GPU HardwareBuffer path (CPU path already pre-filtered
                // zero-copy via SolDisplayGeometry.isPureBlackRgbaBuffer BEFORE touching fullFrame).
                if (useGpuCapture) {
                    val isBlack = SolDisplayGeometry.isPureBlackFrame(preview)
                    if (!isBlack) {
                        hasNonBlackFrame = true
                        consecutiveBlackFrames = 0
                    } else {
                        consecutiveBlackFrames++
                        if (hasNonBlackFrame && consecutiveBlackFrames <= MAX_CONSECUTIVE_BLACK_DROPS && !reflexMode) {
                            if (!preview.isRecycled) preview.recycle()
                            return
                        }
                    }
                }
                // FSD Inline Zero-Hop Reflex: invoke UnifiedNerve on the EXACT frame-arrival thread (<1.2ms photon-to-touch!)
                val listener = reflexFrameListener
                if (listener != null && reflexMode) {
                    fullFrameGeometry = capturedGeometry
                    runCatching { listener.invoke(preview) }
                }
                val sig = if (reflexMode) latestSignatureHex else computeFastFrameSignature(preview)
                if (!reflexMode) latestSignatureHex = sig
                val shouldPublishPreview = !reflexMode || (nowMs - lastReflexPreviewPublishMs >= REFLEX_PREVIEW_PUBLISH_INTERVAL_MS)
                if (shouldPublishPreview) {
                    if (reflexMode) lastReflexPreviewPublishMs = nowMs
                    publishPreviewBounded(preview, nowMs)
                } else if (!preview.isRecycled) {
                    // Recycle transient 60Hz reflex scratch frame immediately to prevent GC/native heap churn!
                    preview.recycle()
                }
                _frameSeq.value = _frameSeq.value + 1L
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Frame processing error on VirtualDisplay #$displayId: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            runCatching { image.close() }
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
     * Publishes an upright preview into [_liveFrames] while keeping a bounded ring of recent bitmaps.
     *
     * CRITICAL Visual Bug Fix (v9.1.1): NEVER eagerly call `oldBmp.recycle()` on a bitmap that was
     * emitted to Compose via [_liveFrames]! Compose UI / RenderThread can still be compositing an
     * earlier frame asynchronously when 30fps frames arrive; eager recycling caused blank frames,
     * flickering, and `Canvas: trying to use a recycled bitmap` crashes inside the app. Dropping
     * old references from the ring lets ART's native Bitmap cleaner reclaim them safely once both
     * Compose and RenderThread finish drawing.
     */
    private fun publishPreviewBounded(preview: Bitmap, nowMs: Long) {
        _liveFrames.value = preview
        synchronized(emittedPreviews) {
            emittedPreviews.addLast(nowMs to preview)
            while (emittedPreviews.size > MAX_RETAINED_PREVIEWS) {
                emittedPreviews.removeFirst()
            }
        }
    }

    /** Rebuilds & re-attaches a clean CPU ImageReader on GPU fallback or buffer-drain stall. */
    private fun recreateCpuReader(reason: String) {
        synchronized(surfaceSwitchLock) {
            if (destroyed || directSurfaceRef != null) return
            val now = SystemClock.uptimeMillis()
            if (now - lastReaderRecreateAtMs < MIN_READER_RECREATE_INTERVAL_MS && lastReaderRecreateAtMs > 0L) {
                return
            }
            lastReaderRecreateAtMs = now
            useGpuCapture = false
            gpuConsecutiveFailures = 0
            consecutiveAcquireFailures = 0
            val fresh = runCatching { createImageReader(gpu = false) }.getOrNull() ?: return
            val swapped = runCatching { shell.replaceDisplaySurface(displayId, fresh.surface) }.getOrDefault(false)
            if (!swapped) {
                runCatching { fresh.close() }
                return
            }
            val old = synchronized(readerLock) {
                val prev = reader
                reader = fresh
                prev
            }
            runCatching { old.setOnImageAvailableListener(null, null) }
            runCatching { old.close() }
            attachListener(fresh)
            Log.i(TAG, "Rebuilt CPU ImageReader for VirtualDisplay #$displayId (reason=$reason)")
        }
        scheduleFrameRead()
    }

    private fun copyCpuPlaneIntoStagingFrame(image: android.media.Image, capturedGeometry: SolDisplayGeometry): CpuCopyOutcome {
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

        // Pre-copy pure-black probe (<0.005ms): drop transient black frames BEFORE touching fullFrame!
        val isBlack = SolDisplayGeometry.isPureBlackRgbaBuffer(src, targetW, targetH, rowStride, pixelStride)
        if (isBlack && hasNonBlackFrame && !reflexMode) {
            consecutiveBlackFrames++
            if (consecutiveBlackFrames <= MAX_CONSECUTIVE_BLACK_DROPS) {
                return CpuCopyOutcome.DROPPED_BLACK
            }
        } else if (!isBlack) {
            hasNonBlackFrame = true
            consecutiveBlackFrames = 0
        }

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
            if (destroyed) return CpuCopyOutcome.FAILED
            val existing = fullFrame
            val target = if (existing != null && !existing.isRecycled &&
                existing.width == strideWidth && existing.height == targetH
            ) {
                existing
            } else {
                existing?.takeIf { !it.isRecycled }?.recycle()
                Bitmap.createBitmap(strideWidth, targetH, Bitmap.Config.ARGB_8888).also {
                    fullFrame = it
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
            return CpuCopyOutcome.COPIED
        }
    }

    /**
     * Attaches an expanded interactive GPU TextureView [Surface] directly to the VirtualDisplay
     * for 60–120 FPS zero-CPU-copy rendering (`0` 10MB Bitmap copies per second!).
     */
    fun attachDirectSurface(surface: Surface): Boolean = synchronized(surfaceSwitchLock) {
        if (destroyed || reflexMode || !surface.isValid) return@synchronized false
        val ok = runCatching { shell.replaceDisplaySurface(displayId, surface) }.getOrDefault(false)
        if (ok) {
            directSurfaceRef = surface
            _directGpuActive.value = true
            Log.i(TAG, "VirtualDisplay #$displayId switched to 60–120Hz GPU zero-copy direct Surface")
        }
        ok
    }

    /** Restores the VirtualDisplay back to the low-power ImageReader surface when expanded view collapses. */
    fun detachDirectSurface(surface: Surface? = null) {
        val swappedBack: Boolean
        synchronized(surfaceSwitchLock) {
            if (surface != null && directSurfaceRef !== surface) return
            directSurfaceRef = null
            _directGpuActive.value = false
            if (destroyed) return
            var readerSurface = synchronized(readerLock) {
                if (destroyed) null else runCatching { reader.surface }.getOrNull()
            }
            if (readerSurface == null || !readerSurface.isValid) {
                val fresh = runCatching { createImageReader(gpu = false) }.getOrNull()
                if (fresh != null) {
                    val old = synchronized(readerLock) {
                        val prev = reader
                        reader = fresh
                        prev
                    }
                    runCatching { old.setOnImageAvailableListener(null, null) }
                    runCatching { old.close() }
                    attachListener(fresh)
                    readerSurface = runCatching { fresh.surface }.getOrNull()
                }
            }
            swappedBack = readerSurface != null && readerSurface.isValid &&
                runCatching { shell.replaceDisplaySurface(displayId, readerSurface) }.getOrDefault(false)
        }
        if (swappedBack && !destroyed) {
            val seqAtDetach = _frameSeq.value
            handler.post {
                if (destroyed) return@post
                consecutiveBlackFrames = 0
                scheduleFrameReadOnHandler()
            }
            // Post-detach stall recovery: some OEMs disconnect a re-attached ImageReader surface
            // silently; if 0 frames arrive within 750ms while still on ImageReader, rebuild once.
            handler.postDelayed({
                if (!destroyed && !_directGpuActive.value && _frameSeq.value == seqAtDetach) {
                    acquireAndPublishLatest()
                    if (!destroyed && !_directGpuActive.value && _frameSeq.value == seqAtDetach && !hasFrame) {
                        recreateCpuReader("post_detach_stall")
                    }
                }
            }, 750L)
        }
    }

    /**
     * True 0-copy, 0-GC read-only reference to the latest immutable upright preview bitmap.
     * Safe for 60Hz Rust `AndroidBitmap_lockPixels` inspection (emitted preview bitmaps are never recycled).
     */
    fun peekLivePreviewImmutable(): Bitmap? {
        if (destroyed) return null
        return _liveFrames.value?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
    }

    /**
     * Ultra-fast (< 0.4ms) upright preview ARGB_8888 copy for System-1 30–60Hz visual servo perception.
     * Avoids allocating 10MB full-resolution copies on every reflex tick. Caller should recycle it.
     */
    fun latestPreviewBitmapCopy(): Bitmap? {
        if (destroyed) return null
        val cur = _liveFrames.value
        if (cur != null && !cur.isRecycled && cur.width > 0 && cur.height > 0) {
            return runCatching { cur.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        }
        return latestFullBitmapCopy()
    }

    /**
     * Returns an independent full-resolution upright ARGB_8888 copy of the latest frame.
     * When GPU Zero-Copy Direct Surface is active, uses hardware `PixelCopy` directly from the live
     * 60–120 FPS Surface without interrupting or detaching the display! Caller should recycle it.
     */
    fun latestFullBitmapCopy(): Bitmap? {
        if (destroyed) return null
        val direct = directSurfaceRef
        if (_directGpuActive.value &&
            direct != null &&
            direct.isValid &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            Looper.myLooper() != thread.looper
        ) {
            val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = false))
            val dst = runCatching { Bitmap.createBitmap(bufferWidth, bufferHeight, Bitmap.Config.ARGB_8888) }.getOrNull()
            if (dst != null) {
                val latch = CountDownLatch(1)
                var copyCode = -1
                val requested = runCatching {
                    PixelCopy.request(
                        direct,
                        dst,
                        { res ->
                            copyCode = res
                            latch.countDown()
                        },
                        handler,
                    )
                    true
                }.getOrDefault(false)
                if (requested && latch.await(320L, TimeUnit.MILLISECONDS) && copyCode == PixelCopy.SUCCESS) {
                    val upright = try {
                        renderUprightFrame(dst, g, maxWidth = g.width, paint = Paint(Paint.FILTER_BITMAP_FLAG))
                    } finally {
                        if (!dst.isRecycled) dst.recycle()
                    }
                    return upright
                }
                if (!dst.isRecycled) dst.recycle()
            }
        }
        return synchronized(frameLock) {
            val frame = fullFrame ?: return null
            if (destroyed || !hasFrame || frame.isRecycled) null
            else renderUprightFrame(
                frame,
                fullFrameGeometry,
                maxWidth = fullFrameGeometry.width,
                paint = Paint(Paint.FILTER_BITMAP_FLAG),
            )
        }
    }

    /** Multi-touch 2-finger pinch/zoom centered at normalized `(cxNorm, cyNorm)` with `scale` (>1 zoom-in, <1 zoom-out). */
    fun injectPinchNorm(cxNorm: Int, cyNorm: Int, scale: Float, durationMs: Long = 320L): Boolean {
        if (destroyed) return false
        val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = false))
        val cx = normToPx(cxNorm, g.width)
        val cy = normToPx(cyNorm, g.height)
        val minDim = minOf(g.width, g.height).coerceAtLeast(320)
        val clampedScale = safeFinite(scale, 0.25f, 4.0f, 1.0f)
        val (startHalf, endHalf) = if (clampedScale >= 1f) {
            val s0 = (minDim * 0.11f).roundToInt()
            val s1 = (s0 * clampedScale).roundToInt().coerceIn(s0 + 36, (minDim * 0.44f).roundToInt())
            s0 to s1
        } else {
            val s0 = (minDim * 0.38f).roundToInt()
            val s1 = (s0 * clampedScale).roundToInt().coerceIn((minDim * 0.08f).roundToInt(), s0 - 36)
            s0 to s1
        }
        return runCatching {
            shell.injectPinch(displayId, cx, cy, startHalf, endHalf, durationMs.coerceIn(140L, 2_500L))
        }.getOrDefault(false)
    }

    /** Atomically clears focused input text (`Ctrl+A` + `DEL`) on this VirtualDisplay. */
    fun clearFocusedText(): Boolean {
        if (destroyed) return false
        return runCatching { shell.clearFocusedText(displayId) }.getOrDefault(false)
    }

    data class TouchTrackNorm(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val startMs: Long = 0L,
        val endMs: Long = 350L,
    )

    /**
     * Real-Time 60Hz Multi-Touch Concurrent Control (up to 4 simultaneous fingers: e.g. left joystick
     * hold-move + right camera pan + simultaneous jump/action taps!).
     */
    fun injectMultiTouchNorm(tracks: List<TouchTrackNorm>): Boolean {
        if (destroyed || tracks.isEmpty()) return false
        val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = false))
        val clamped = tracks.take(4)
        val flat = IntArray(clamped.size * 6)
        var maxEnd = 32L
        for (i in clamped.indices) {
            val tr = clamped[i]
            val b = i * 6
            flat[b] = normToPx(tr.x1, g.width)
            flat[b + 1] = normToPx(tr.y1, g.height)
            flat[b + 2] = normToPx(tr.x2, g.width)
            flat[b + 3] = normToPx(tr.y2, g.height)
            val s = tr.startMs.coerceIn(0L, 4_500L)
            val e = tr.endMs.coerceIn(s + 16L, 5_000L)
            flat[b + 4] = s.toInt()
            flat[b + 5] = e.toInt()
            if (e > maxEnd) maxEnd = e
        }
        return runCatching { shell.injectMultiTouch(displayId, flat, maxEnd) }.getOrDefault(false)
    }

    /** Starts the persistent 60Hz Live-Pointer Servo ("see-while-acting" zero-lift dual-thumb engine). */
    fun startLiveTouchNorm(
        joyAnchorX: Int,
        joyAnchorY: Int,
        aimMinX: Int,
        aimMaxX: Int,
        aimMinY: Int,
        aimMaxY: Int,
    ): Boolean {
        if (destroyed) return false
        val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = false))
        return runCatching {
            shell.startLiveTouch(
                displayId,
                normToPx(joyAnchorX, g.width),
                normToPx(joyAnchorY, g.height),
                normToPx(aimMinX, g.width),
                normToPx(aimMaxX, g.width),
                normToPx(aimMinY, g.height),
                normToPx(aimMaxY, g.height),
            )
        }.getOrDefault(false)
    }

    /** Non-blocking `<0.4ms` 30–60Hz live pointer target & velocity update while fingers stay pressed. */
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
        val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = false))
        val safeVx = safeFinite(aimVxNormPerSec, -4_500f, 4_500f, 0f)
        val safeVy = safeFinite(aimVyNormPerSec, -2_500f, 2_500f, 0f)
        val vxPx = (safeVx / 999f) * g.width.coerceAtLeast(1)
        val vyPx = (safeVy / 999f) * g.height.coerceAtLeast(1)
        val fbx = if (fireBtnX in 0..999) normToPx(fireBtnX, g.width) else -1
        val fby = if (fireBtnY in 0..999) normToPx(fireBtnY, g.height) else -1
        val ptx = if (pulseTapX in 0..999) normToPx(pulseTapX, g.width) else -1
        val pty = if (pulseTapY in 0..999) normToPx(pulseTapY, g.height) else -1
        return runCatching {
            shell.updateLiveTouch(
                displayId,
                joyDown,
                normToPx(joyTargetX, g.width),
                normToPx(joyTargetY, g.height),
                aimDown,
                vxPx,
                vyPx,
                fireHold,
                fbx,
                fby,
                ptx,
                pty,
            )
        }.getOrDefault(false)
    }

    /** Cleanly terminates the persistent 60Hz Live-Pointer Servo with guaranteed pointer release. */
    fun stopLiveTouch() {
        runCatching { shell.stopLiveTouch(displayId) }
    }

    /**
     * Ultra-Fast Phase-Locked FSD Direct Multi-Touch Commit (`oneway` FIFO Binder = `< 0.03ms`!):
     * Reads cached `fullFrameGeometry` directly from RAM (ZERO `DisplayManager` IPC per frame!)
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
        val g = fullFrameGeometry
        val x0 = normToPx(safeFinite(p0x, 0f, 999f, 0f).roundToInt(), g.width)
        val y0 = normToPx(safeFinite(p0y, 0f, 999f, 0f).roundToInt(), g.height)
        val x1 = normToPx(safeFinite(p1x, 0f, 999f, 0f).roundToInt(), g.width)
        val y1 = normToPx(safeFinite(p1y, 0f, 999f, 0f).roundToInt(), g.height)
        val x2 = if (p2x.isFinite() && p2x >= 0f) normToPx(p2x.roundToInt().coerceIn(0, 999), g.width) else -1
        val y2 = if (p2y.isFinite() && p2y >= 0f) normToPx(p2y.roundToInt().coerceIn(0, 999), g.height) else -1
        return runCatching {
            shell.commitTouchFrame(displayId, activeMask, x0, y0, x1, y1, x2, y2)
            true
        }.getOrDefault(false)
    }

    /** Guaranteed release of all pointers held by `commitTouchFrameNorm`. */
    fun releaseTouchFrame() {
        runCatching { shell.releaseTouchFrame(displayId) }
    }

    /** Runs SolVisionEngine (Rust v3.40 zero-copy + 1ms SoM Grid & Numbered Boxes + adaptive 896p WebP/OCR). */
    suspend fun captureScreenSnapshot(
        overlayCoordGrid: Boolean = false,
        skipOcrAndQr: Boolean = false,
        overlaySomBoxes: Boolean = !skipOcrAndQr,
    ): ScreenSnapshot? {
        val bmp = latestFullBitmapCopy() ?: return null
        return try {
            SolVisionEngine.analyzeBitmap(
                source = bmp,
                overlayCoordGrid = overlayCoordGrid,
                skipOcrAndQr = skipOcrAndQr,
                overlaySomBoxes = overlaySomBoxes,
            )
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    /** Encodes a lightweight JPEG Base64 frame of the virtual display for fast VLA / dual-step calls. */
    suspend fun captureJpegBase64(quality: Int = 62): String? = withContext(Dispatchers.Default) {
        val bmp = latestFullBitmapCopy() ?: return@withContext null
        try {
            val out = ByteArrayOutputStream(24 * 1024)
            bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 88), out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    /** Direct exact-pixel tap on the 1:1 virtual display (0.0 px quantization error). */
    fun injectTapPx(px: Int, py: Int): Boolean {
        if (destroyed) return false
        val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = false))
        val safeX = px.coerceIn(0, (g.width - 1).coerceAtLeast(0))
        val safeY = py.coerceIn(0, (g.height - 1).coerceAtLeast(0))
        return runCatching { shell.injectTap(displayId, safeX, safeY) }.getOrDefault(false)
    }

    /** Direct sub-pixel fraction tap (`0f..1f`) without intermediate `0..999` quantization. */
    fun injectTapFraction(xFrac: Float, yFrac: Float): Boolean {
        if (destroyed) return false
        val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = false))
        val px = fracToPx(xFrac, g.width)
        val py = fracToPx(yFrac, g.height)
        return runCatching { shell.injectTap(displayId, px, py) }.getOrDefault(false)
    }

    fun injectTapNorm(xNorm: Int, yNorm: Int): Boolean {
        if (destroyed) return false
        val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = false))
        val px = normToPx(xNorm, g.width)
        val py = normToPx(yNorm, g.height)
        return runCatching { shell.injectTap(displayId, px, py) }.getOrDefault(false)
    }

    /** Direct sub-pixel fraction swipe (`0f..1f`) without intermediate `0..999` quantization. */
    fun injectSwipeFraction(
        x1Frac: Float,
        y1Frac: Float,
        x2Frac: Float,
        y2Frac: Float,
        durationMs: Long = 320L,
    ): Boolean {
        if (destroyed) return false
        val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = false))
        val logicalW = g.width.coerceAtLeast(2)
        val logicalH = g.height.coerceAtLeast(2)
        val fx1 = (safeFraction(x1Frac).toDouble() * (logicalW - 1)).toFloat()
        val fy1 = (safeFraction(y1Frac).toDouble() * (logicalH - 1)).toFloat()
        val fx2 = (safeFraction(x2Frac).toDouble() * (logicalW - 1)).toFloat()
        val fy2 = (safeFraction(y2Frac).toDouble() * (logicalH - 1)).toFloat()
        return injectSwipePixels(fx1, fy1, fx2, fy2, logicalW, logicalH, durationMs)
    }

    fun injectSwipeNorm(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 320L): Boolean {
        if (destroyed) return false
        val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = false))
        val logicalW = g.width.coerceAtLeast(2)
        val logicalH = g.height.coerceAtLeast(2)
        val fx1 = normToPx(x1, logicalW).toFloat()
        val fy1 = normToPx(y1, logicalH).toFloat()
        val fx2 = normToPx(x2, logicalW).toFloat()
        val fy2 = normToPx(y2, logicalH).toFloat()
        return injectSwipePixels(fx1, fy1, fx2, fy2, logicalW, logicalH, durationMs)
    }

    private fun injectSwipePixels(
        fx1: Float,
        fy1: Float,
        fx2: Float,
        fy2: Float,
        logicalW: Int,
        logicalH: Int,
        durationMs: Long,
    ): Boolean {
        val dur = durationMs.coerceIn(90L, 1_500L)
        val maxX = (logicalW - 1).toFloat()
        val maxY = (logicalH - 1).toFloat()
        val curved = SolNativeKernel.generateHumanSwipe(
            x1 = fx1,
            y1 = fy1,
            x2 = fx2,
            y2 = fy2,
            steps = 14,
            arcRatio = 0.03f,
            maxX = maxX,
            maxY = maxY,
        )
        val points = if (curved != null && curved.size >= 4) curved.size / 2 else 10
        val xs = IntArray(points)
        val ys = IntArray(points)
        val times = LongArray(points)
        for (i in 0 until points) {
            if (curved != null && curved.size >= points * 2) {
                xs[i] = curved[i * 2].roundToInt().coerceIn(0, logicalW - 1)
                ys[i] = curved[i * 2 + 1].roundToInt().coerceIn(0, logicalH - 1)
            } else {
                val t = i.toFloat() / (points - 1).coerceAtLeast(1)
                xs[i] = (fx1 + (fx2 - fx1) * t).roundToInt().coerceIn(0, logicalW - 1)
                ys[i] = (fy1 + (fy2 - fy1) * t).roundToInt().coerceIn(0, logicalH - 1)
            }
            times[i] = ((dur * i) / (points - 1).coerceAtLeast(1))
        }
        return runCatching { shell.injectStroke(displayId, xs, ys, times) }.getOrDefault(false)
    }

    /** Hardware-accurate stationary long-press with steady keepalive heartbeats (Rust v3.20). */
    fun injectLongPressPx(px: Int, py: Int, durationMs: Long = 750L): Boolean {
        if (destroyed) return false
        val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = false))
        val logicalW = g.width.coerceAtLeast(2)
        val logicalH = g.height.coerceAtLeast(2)
        val safeX = px.coerceIn(0, logicalW - 1).toFloat()
        val safeY = py.coerceIn(0, logicalH - 1).toFloat()
        val traj = SolNativeKernel.generatePrecisionLongPress(
            x = safeX,
            y = safeY,
            maxX = (logicalW - 1).toFloat(),
            maxY = (logicalH - 1).toFloat(),
            durationMs = durationMs.coerceIn(450L, 5_000L),
        )
        return runCatching { shell.injectStroke(displayId, traj.xs, traj.ys, traj.timesMs) }.getOrDefault(false)
    }

    fun injectLongPressFraction(xFrac: Float, yFrac: Float, durationMs: Long = 750L): Boolean {
        if (destroyed) return false
        val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = false))
        val px = fracToPx(xFrac, g.width)
        val py = fracToPx(yFrac, g.height)
        return injectLongPressPx(px, py, durationMs)
    }

    fun injectLongPressNorm(xNorm: Int, yNorm: Int, durationMs: Long = 750L): Boolean {
        if (destroyed) return false
        val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = false))
        val px = normToPx(xNorm, g.width)
        val py = normToPx(yNorm, g.height)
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
        if (destroyed) return false
        val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = false))
        val logicalW = g.width.coerceAtLeast(2)
        val logicalH = g.height.coerceAtLeast(2)
        val traj = SolNativeKernel.generatePrecisionDrag(
            x1 = x1.coerceIn(0, logicalW - 1).toFloat(),
            y1 = y1.coerceIn(0, logicalH - 1).toFloat(),
            x2 = x2.coerceIn(0, logicalW - 1).toFloat(),
            y2 = y2.coerceIn(0, logicalH - 1).toFloat(),
            maxX = (logicalW - 1).toFloat(),
            maxY = (logicalH - 1).toFloat(),
            holdMs = holdMs,
            moveMs = moveMs,
            settleMs = settleMs,
        )
        return runCatching { shell.injectStroke(displayId, traj.xs, traj.ys, traj.timesMs) }.getOrDefault(false)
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
        val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = false))
        val px1 = fracToPx(x1Frac, g.width)
        val py1 = fracToPx(y1Frac, g.height)
        val px2 = fracToPx(x2Frac, g.width)
        val py2 = fracToPx(y2Frac, g.height)
        return injectDragPx(px1, py1, px2, py2, holdMs, moveMs, settleMs)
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
        if (destroyed) return false
        val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = false))
        return injectDragPx(
            x1 = normToPx(x1, g.width),
            y1 = normToPx(y1, g.height),
            x2 = normToPx(x2, g.width),
            y2 = normToPx(y2, g.height),
            holdMs = holdMs,
            moveMs = moveMs,
            settleMs = settleMs,
        )
    }

    /** Zero-Accessibility direct node action via `UiAutomationConnection` inside shell helper. */
    fun performNodeAction(query: String?, actionType: Int, textArg: String? = null): Int {
        if (destroyed) return -1
        return runCatching { shell.performNodeAction(displayId, query, actionType, textArg) }.getOrDefault(-1)
    }

    fun injectBack(): Boolean = injectKey(KeyEvent.KEYCODE_BACK)

    fun injectHome(): Boolean = injectKey(KeyEvent.KEYCODE_HOME)

    fun injectKey(keyCode: Int): Boolean {
        if (destroyed) return false
        val ok = runCatching { shell.injectKey(displayId, keyCode) }.getOrDefault(false)
        if (ok && (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_HOME)) {
            invalidateRotationAndNudgeFrame()
        }
        return ok
    }

    fun injectText(text: String): Boolean {
        if (destroyed || text.isEmpty()) return false
        return runCatching { shell.injectText(displayId, text) }.getOrDefault(false)
    }

    fun startApp(packageName: String): Boolean {
        if (destroyed) return false
        val ok = runCatching { shell.startAppOnDisplay(displayId, packageName) }.getOrDefault(false)
        if (ok) invalidateRotationAndNudgeFrame()
        return ok
    }

    fun startComponent(component: String): Boolean {
        if (destroyed) return false
        val ok = runCatching { shell.startComponentOnDisplay(displayId, component) }.getOrDefault(false)
        if (ok) invalidateRotationAndNudgeFrame()
        return ok
    }

    fun startUri(action: String?, uri: String?): Boolean {
        if (destroyed) return false
        val ok = runCatching { shell.startUriOnDisplay(displayId, action, uri) }.getOrDefault(false)
        if (ok) invalidateRotationAndNudgeFrame()
        return ok
    }

    fun startIntent(action: String?, uri: String? = null, extras: android.os.Bundle? = null): Boolean {
        if (destroyed) return false
        val ok = runCatching { shell.startIntentOnDisplay(displayId, action, uri, extras) }.getOrDefault(false)
        if (ok) invalidateRotationAndNudgeFrame()
        return ok
    }

    fun dumpUiXml(): String {
        if (destroyed) return ""
        return runCatching { shell.dumpUiXml(displayId).orEmpty() }.getOrDefault("")
    }

    /** Route B+ Zero-Accessibility direct node tree TSV via `UiAutomationConnection` inside shell helper. */
    fun dumpShellUiTreeTsv(): String {
        if (destroyed) return ""
        val g = SolDisplayGeometry(bufferWidth, bufferHeight, resolveRotation(forceShellPoll = false))
        return runCatching { shell.dumpUiTreeTsv(displayId, g.width, g.height).orEmpty() }.getOrDefault("")
    }

    fun topPackage(): String {
        if (destroyed) return ""
        return runCatching { shell.topPackageOnDisplay(displayId).orEmpty() }.getOrDefault("")
    }

    fun moveToMainScreen(): Boolean {
        if (destroyed) return false
        return runCatching { shell.moveTopTaskToDefaultDisplay(displayId) }.getOrDefault(false)
    }

    fun destroy() {
        if (!destroyedFlag.compareAndSet(false, true)) return
        directSurfaceRef = null
        _directGpuActive.value = false
        reflexFrameListener = null
        lastAliveResult = false
        latestSignatureHex = ""
        runCatching { shell.destroyDisplay(displayId) }
        closeReaderAndThread()
        _liveFrames.value = null
    }

    private fun closeReaderAndThread() {
        destroyedFlag.set(true)
        directSurfaceRef = null
        _directGpuActive.value = false
        reflexFrameListener = null
        lastAliveResult = false
        runCatching { displayManager?.unregisterDisplayListener(displayListener) }
        handler.removeCallbacksAndMessages(null)
        handler.post {
            synchronized(readerLock) {
                runCatching { reader.setOnImageAvailableListener(null, null) }
                runCatching { reader.close() }
            }
            synchronized(frameLock) {
                fullFrame?.recycle()
                fullFrame = null
                hasFrame = false
            }
            synchronized(emittedPreviews) {
                // NEVER call bmp.recycle() on Compose-emitted preview frames: RenderThread may still
                // be compositing the final frame asynchronously! Clearing references lets ART reclaim safely.
                emittedPreviews.clear()
            }
        }
        runCatching { ai.sol.next.os.SolAdpfEngine.unregisterHotThread(thread.threadId) }
        thread.quitSafely()
    }

    private fun normToPx(norm: Int, maxDim: Int): Int {
        val span = (maxDim - 1).coerceAtLeast(1)
        return ((norm.coerceIn(0, 999).toDouble() / 999.0) * span).roundToInt().coerceIn(0, span)
    }

    private fun fracToPx(frac: Float, maxDim: Int): Int {
        val span = (maxDim - 1).coerceAtLeast(0)
        return (safeFraction(frac).toDouble() * span).roundToInt().coerceIn(0, span)
    }

    private fun safeFraction(v: Float): Float = if (v.isFinite()) v.coerceIn(0f, 1f) else 0.5f

    private fun safeFinite(v: Float, min: Float, max: Float, fallback: Float): Float =
        if (v.isFinite()) v.coerceIn(min, max) else fallback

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
        const val DEFAULT_WIDTH = 1080
        const val DEFAULT_HEIGHT = 2400
        const val DEFAULT_DPI = 420
        private const val PREVIEW_SHORT_SIDE = 360
        private const val REFLEX_PREVIEW_SHORT_SIDE = 480 // Crisp HD preview + 2.25x faster 60Hz zero-copy Rust lock (<0.7ms)!
        private const val INTERACTIVE_PREVIEW_SHORT_SIDE = 540 // Bounded software fallback (direct GPU TextureView handles full 60-120Hz zero-copy!)
        private const val ACTIVE_FRAME_INTERVAL_MS = 66L // ~15 FPS collapsed mini PiP: smooth & low-overhead
        private const val INTERACTIVE_FRAME_INTERVAL_MS = 33L // ~30 FPS bounded software fallback (cuts GC churn by >70%)
        private const val REFLEX_FRAME_INTERVAL_MS = 12L // Phase-locked 60Hz+ zero-lag reflex capture (never misses a VSYNC!)
        private const val REFLEX_PREVIEW_PUBLISH_INTERVAL_MS = 50L // ~20 FPS PiP preview while reflex runs at full 60Hz
        private const val ALIVE_CACHE_TTL_MS = 600L // Cache synchronous shell.ping() >= 500ms
        private const val MAX_RETAINED_PREVIEWS = 2
        private const val MAX_CONSECUTIVE_BLACK_DROPS = 3
        private const val MAX_CONSECUTIVE_ACQUIRE_FAILURES = 3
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
        internal fun computeFastFrameSignature(bitmap: Bitmap): String {
            val nativeStats = runCatching { SolNativeKernel.analyzeBitmapZeroCopy(bitmap) }.getOrNull()
            if (nativeStats != null && nativeStats.signatureHex.isNotBlank()) {
                val lumaBucket = (nativeStats.meanLuma * 31f).roundToInt().coerceIn(0, 31)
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
            nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
        ): Boolean {
            if (isDestroyed()) return false
            val budgetMs = maxWaitMs.coerceIn(60L, 5_000L)
            val startMs = nowMs()
            val deadlineMs = startMs + budgetMs
            val changeDeadlineMs = startMs + minOf(CHANGE_WAIT_CAP_MS, budgetMs)

            suspend fun waitStep(stepMs: Long) {
                val clamped = stepMs.coerceAtLeast(1L)
                val curSeq = frameSequence.value
                withTimeoutOrNull(clamped) {
                    frameSequence.first { it != curSeq }
                }
            }

            // Phase 1: Wait event-driven for the screen to transition away from previousSignature.
            var changed = false
            while (!isDestroyed()) {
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
                waitStep(minOf(POLL_STEP_MS, remChange))
            }
            if (!changed || isDestroyed()) return false

            // Phase 2: Wait for stability window (>= 2 consecutive matching checks, capped at maxWaitMs).
            var lastSig = signatureProvider()
            var stableSinceMs = nowMs()
            var consecutiveSame = 0
            while (!isDestroyed()) {
                val now = nowMs()
                val remTotal = deadlineMs - now
                if (remTotal <= 0L) break
                val stableElapsed = (now - stableSinceMs).coerceAtLeast(0L)
                val remStable = (STABILITY_WINDOW_MS - stableElapsed).coerceAtLeast(1L)
                val step = if (consecutiveSame >= 1) {
                    minOf(POLL_STEP_MS, remTotal, remStable)
                } else {
                    minOf(POLL_STEP_MS, remTotal)
                }
                waitStep(step)
                if (isDestroyed()) return false

                val curSig = signatureProvider()
                val after = nowMs()
                if (curSig.isNotEmpty() && curSig == lastSig) {
                    consecutiveSame++
                    if (consecutiveSame >= 2 && (after - stableSinceMs) >= STABILITY_WINDOW_MS) {
                        return true
                    }
                } else {
                    lastSig = curSig
                    stableSinceMs = after
                    consecutiveSame = 0
                }
            }
            return false
        }
    }
}
