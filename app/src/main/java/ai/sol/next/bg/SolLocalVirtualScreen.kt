/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.bg

import ai.sol.next.R
import ai.sol.next.SolNextApp
import ai.sol.next.canvas.SolCanvasActivity
import ai.sol.next.core.graph.ScreenSnapshot
import ai.sol.next.kernel.SolNativeKernel
import ai.sol.next.vision.SolVisionEngine
import android.app.Activity
import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * ============================================================================
 * Zero-Wireless-Debugging / Zero-ADB Local Virtual Screen Engine (HarmonyOS & Restricted ROMs)
 * ============================================================================
 *
 * Delivers a real 60Hz Virtual Screen & Full-Blood Sol Next FSD experience WITHOUT wireless
 * debugging, WITHOUT 6-digit pairing codes, and WITHOUT a PC:
 *
 *  - **Mode A (`MEDIA_PROJECTION`)**: Uses official Android/HarmonyOS `MediaProjection` to create a
 *    real `VirtualDisplay` (`sol-next-local-vd`) feeding live 30–60Hz `ImageReader` frames directly
 *    into `SolSessionHub.virtualPhoneFrames` PiP, Rust v4.00 `UnifiedNerve`, 480p ML Kit OCR, and
 *    `JccSkillPack` — paired with HarmonyOS/HyperOS Multi-Window Freeform app launch + Accessibility
 *    full-blood gesture/drag/multi-touch execution!
 *  - **Mode B (`SANDBOX_VIRTUAL`)**: Even when `MediaProjection` AND `Accessibility` are unavailable
 *    or blocked by OEM restrictions, activates the zero-permission full-blood workspace (System APIs,
 *    Parameterized Semantic Intents, Top-30 Domestic App Deep-Links, In-App Web Portal, Offline
 *    `JccSkillPack` Tactical Advisor) so the user is NEVER locked out!
 */
class SolLocalVirtualScreen(
    context: Context,
) {
    enum class Mode {
        INACTIVE,
        SANDBOX_VIRTUAL,
        INDEPENDENT_VIRTUAL,
        MEDIA_PROJECTION,
    }

    enum class LaunchChannel {
        INDEPENDENT_OFFSCREEN,
        HARMONY_MINI_FREEFORM,
        MAIN_DISPLAY_FALLBACK,
    }

    data class State(
        val mode: Mode = Mode.INACTIVE,
        val displayId: Int = Display.DEFAULT_DISPLAY,
        val width: Int = 720,
        val height: Int = 1600,
        val dpi: Int = 320,
        val statusLabel: String = "未开启免无线调试本地虚拟屏",
    ) {
        val active: Boolean get() = mode != Mode.INACTIVE
        val hasLiveFrames: Boolean get() = mode == Mode.INDEPENDENT_VIRTUAL || mode == Mode.MEDIA_PROJECTION
        val hasLiveCapture: Boolean get() = hasLiveFrames
        val isTrueOffscreen: Boolean get() = mode == Mode.INDEPENDENT_VIRTUAL && displayId > Display.DEFAULT_DISPLAY
    }

    private val app = context.applicationContext
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val _liveFrames = MutableStateFlow<Bitmap?>(null)
    val liveFrames: StateFlow<Bitmap?> = _liveFrames.asStateFlow()

    private val lifecycleLock = Any()
    private val frameLock = Any()
    private var stagingFrame: Bitmap? = null
    private var stagingGeometry: SolDisplayGeometry = SolDisplayGeometry(720, 1600, Surface.ROTATION_0)
    private var hasStagingFrame = false
    private var hasNonBlackFrame = false
    private var consecutiveBlackFrames = 0
    @Volatile
    private var latestSig: String = ""
    @Volatile
    private var reflexListener: ((Bitmap) -> Unit)? = null
    @Volatile
    private var lastFrameAtMs: Long = 0L
    @Volatile
    private var lastPreviewEmitAtMs: Long = 0L

    @Volatile
    private var projection: MediaProjection? = null
    @Volatile
    private var projectionCallback: MediaProjection.Callback? = null
    @Volatile
    private var displayListener: DisplayManager.DisplayListener? = null
    @Volatile
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile
    private var reader: ImageReader? = null
    @Volatile
    private var thread: HandlerThread? = null
    @Volatile
    private var handler: Handler? = null
    private val planeReader = SolRgbaPlaneReader()
    private val previewPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    @Volatile
    private var localDisplayId: Int = Display.DEFAULT_DISPLAY
    @Volatile
    private var independentLaunchBlocked: Boolean = false
    @Volatile
    private var capWStored: Int = 720
    @Volatile
    private var capHStored: Int = 1600
    @Volatile
    private var capDpiStored: Int = 320

    fun isActive(): Boolean = _state.value.active
    fun hasLiveCapture(): Boolean = (_state.value.mode == Mode.INDEPENDENT_VIRTUAL || _state.value.mode == Mode.MEDIA_PROJECTION) && virtualDisplay != null
    fun activeIndependentDisplayId(): Int =
        if (!independentLaunchBlocked && _state.value.mode == Mode.INDEPENDENT_VIRTUAL && localDisplayId > Display.DEFAULT_DISPLAY && virtualDisplay != null) {
            localDisplayId
        } else {
            Display.DEFAULT_DISPLAY
        }
    fun currentFrameSignature(): String = latestSig

    fun setReflexFrameListener(listener: ((Bitmap) -> Unit)?) {
        reflexListener = listener
    }

    /** Activates Zero-Permission Full-Blood Sandbox mode immediately (0 ADB, 0 MediaProjection, 0 A11y required!). */
    fun activateSandboxMode() {
        if (_state.value.mode == Mode.INDEPENDENT_VIRTUAL || _state.value.mode == Mode.MEDIA_PROJECTION) return
        val (w, h, dpi) = resolveDisplaySpec()
        _state.value = State(
            mode = Mode.SANDBOX_VIRTUAL,
            width = w,
            height = h,
            dpi = dpi,
            statusLabel = "本地智能工作台已就绪 · 可直接执行常见任务",
        )
    }

    /**
     * Zero-Consent Independent Off-Screen VirtualDisplay (HarmonyOS / Android 10–16):
     * Uses `DisplayManager.createVirtualDisplay` with `OWN_CONTENT_ONLY | PRESENTATION` (NO `PUBLIC`, NO
     * `AUTO_MIRROR`, ZERO system consent dialog required!) to bring up a real private virtual display with
     * live 60Hz `ImageReader` PiP frames immediately!
     */
    fun startHeadlessIndependentDisplay(): Boolean = synchronized(lifecycleLock) {
        if (hasLiveCapture()) return@synchronized true
        val dm = app.getSystemService(DisplayManager::class.java) ?: return@synchronized false
        val (rawW, rawH, rawDpi) = resolveDisplaySpec()
        val (capW, capH, capDpi) = SolDisplayGeometry.computeOptimalVirtualDisplaySpec(rawW, rawH, rawDpi)

        val ht = HandlerThread("sol-harmony-bg-vd", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        val h = Handler(ht.looper)
        val imgReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3)
        // NOTE: Do NOT set VIRTUAL_DISPLAY_FLAG_PRESENTATION — Android 12–16 / HarmonyOS sets `canHostTasks=false`
        // on PRESENTATION displays! Using OWN_CONTENT_ONLY alone keeps task-hosting enabled whenever allowed!
        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        val vd = runCatching {
            dm.createVirtualDisplay(
                "sol-next-harmony-offscreen",
                capW,
                capH,
                capDpi,
                imgReader.surface,
                flags,
                null,
                h,
            )
        }.onFailure {
            Log.w(TAG, "Headless independent VirtualDisplay creation failed: ${it.message}")
        }.getOrNull()

        if (vd == null) {
            runCatching { imgReader.close() }
            runCatching { ht.quitSafely() }
            return@synchronized false
        }

        val createdId = runCatching { vd.display?.displayId ?: Display.DEFAULT_DISPLAY }.getOrDefault(Display.DEFAULT_DISPLAY)
        if (createdId <= Display.DEFAULT_DISPLAY) {
            // Never leak a headless display/reader/thread when the ROM returned an invalid displayId!
            runCatching { vd.release() }
            runCatching { imgReader.close() }
            runCatching { ht.quitSafely() }
            return@synchronized false
        }

        independentLaunchBlocked = false
        capWStored = capW
        capHStored = capH
        capDpiStored = capDpi
        hasNonBlackFrame = false
        consecutiveBlackFrames = 0
        virtualDisplay = vd
        reader = imgReader
        thread = ht
        handler = h
        localDisplayId = createdId
        registerDisplayRotationListener(dm, h)
        attachFrameListener(imgReader, h)
        _state.value = State(
            mode = Mode.INDEPENDENT_VIRTUAL,
            displayId = createdId,
            width = capW,
            height = capH,
            dpi = capDpi,
            statusLabel = "后台独立屏幕 #$createdId 运行中 · 不打扰主屏",
        )
        true
    }

    /** Starts real 60Hz `MediaProjection` VirtualDisplay using the user-consented system token. */
    fun startProjection(resultCode: Int, data: Intent): Boolean = synchronized(lifecycleLock) {
        stopProjectionOnlyUnlocked()
        val mgr = app.getSystemService(MediaProjectionManager::class.java) ?: return@synchronized false
        val mp = runCatching { mgr.getMediaProjection(resultCode, data) }.getOrNull() ?: return@synchronized false
        val (rawW, rawH, rawDpi) = resolveDisplaySpec()
        // Hardware-aligned 720px short-side capture preserves exact aspect ratio in BOTH portrait & landscape!
        val (capW, capH, capDpi) = SolDisplayGeometry.computeOptimalVirtualDisplaySpec(rawW, rawH, rawDpi)

        val ht = HandlerThread("sol-local-vscreen", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        val h = Handler(ht.looper)
        val imgReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3)

        val mpCb = object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "MediaProjection stopped by system/user")
                synchronized(lifecycleLock) {
                    if (projection === mp) {
                        stopProjectionOnlyUnlocked()
                    }
                }
            }
        }
        mp.registerCallback(mpCb, h)

        // Step 1: 3-tier HarmonyOS VirtualDisplay Flag Ladder (NEVER set PRESENTATION — it disables canHostTasks!):
        //   Tier A: PUBLIC | OWN_CONTENT_ONLY (true off-screen independent display, NO AUTO_MIRROR!)
        //   Tier B: OWN_CONTENT_ONLY (private independent off-screen display for strict OEMs)
        //   Tier C: AUTO_MIRROR (visual capture fallback + HarmonyOS Corner Mini-Freeform windowing)
        independentLaunchBlocked = false
        capWStored = capW
        capHStored = capH
        capDpiStored = capDpi
        val publicIndependentFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        val privateIndependentFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        var isIndependent = true
        val vd = runCatching {
            mp.createVirtualDisplay(
                "sol-next-harmony-bg",
                capW,
                capH,
                capDpi,
                publicIndependentFlags,
                imgReader.surface,
                null,
                h,
            )
        }.getOrNull() ?: runCatching {
            mp.createVirtualDisplay(
                "sol-next-harmony-bg-priv",
                capW,
                capH,
                capDpi,
                privateIndependentFlags,
                imgReader.surface,
                null,
                h,
            )
        }.getOrNull() ?: run {
            isIndependent = false
            runCatching {
                mp.createVirtualDisplay(
                    "sol-next-local-vd",
                    capW,
                    capH,
                    capDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imgReader.surface,
                    null,
                    h,
                )
            }.onFailure {
                Log.w(TAG, "MediaProjection.createVirtualDisplay failed", it)
            }.getOrNull()
        }

        if (vd == null) {
            runCatching { mp.unregisterCallback(mpCb) }
            runCatching { imgReader.close() }
            runCatching { mp.stop() }
            runCatching { ht.quitSafely() }
            return@synchronized false
        }

        hasNonBlackFrame = false
        consecutiveBlackFrames = 0
        projection = mp
        projectionCallback = mpCb
        virtualDisplay = vd
        reader = imgReader
        thread = ht
        handler = h
        localDisplayId = runCatching { vd.display?.displayId ?: Display.DEFAULT_DISPLAY }.getOrDefault(Display.DEFAULT_DISPLAY)
        val trueBg = isIndependent && localDisplayId > Display.DEFAULT_DISPLAY
        val dm = app.getSystemService(DisplayManager::class.java)
        if (dm != null) {
            registerDisplayRotationListener(dm, h)
        }
        attachFrameListener(imgReader, h)
        _state.value = State(
            mode = if (trueBg) Mode.INDEPENDENT_VIRTUAL else Mode.MEDIA_PROJECTION,
            displayId = if (trueBg) localDisplayId else Display.DEFAULT_DISPLAY,
            width = capW,
            height = capH,
            dpi = capDpi,
            statusLabel = if (trueBg) {
                "后台独立屏幕 #$localDisplayId 运行中 · 不打扰主屏"
            } else {
                "后台独立屏幕运行中 · 不打扰主屏"
            },
        )
        true
    }

    private fun registerDisplayRotationListener(dm: DisplayManager, h: Handler) {
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (_state.value.mode == Mode.MEDIA_PROJECTION && displayId == Display.DEFAULT_DISPLAY) {
                    handleMirrorDisplayResize()
                }
            }
        }
        displayListener = listener
        runCatching { dm.registerDisplayListener(listener, h) }
    }

    /** Cleanly resizes `AUTO_MIRROR` VirtualDisplay + ImageReader when Display 0 rotates between portrait & landscape. */
    private fun handleMirrorDisplayResize() = synchronized(lifecycleLock) {
        if (_state.value.mode != Mode.MEDIA_PROJECTION) return@synchronized
        val vd = virtualDisplay ?: return@synchronized
        val h = handler ?: return@synchronized
        val (rawW, rawH, rawDpi) = resolveDisplaySpec()
        val (newW, newH, newDpi) = SolDisplayGeometry.computeOptimalVirtualDisplaySpec(rawW, rawH, rawDpi)
        if (newW == capWStored && newH == capHStored && newDpi == capDpiStored) return@synchronized
        val freshReader = runCatching { ImageReader.newInstance(newW, newH, PixelFormat.RGBA_8888, 3) }.getOrNull()
            ?: return@synchronized
        val resized = runCatching {
            vd.resize(newW, newH, newDpi)
            vd.surface = freshReader.surface
            true
        }.onFailure {
            Log.w(TAG, "MediaProjection VirtualDisplay resize (${newW}x${newH}) failed: ${it.message}")
        }.getOrDefault(false)
        if (!resized) {
            runCatching { freshReader.close() }
            return@synchronized
        }
        val oldReader = reader
        reader = freshReader
        capWStored = newW
        capHStored = newH
        capDpiStored = newDpi
        consecutiveBlackFrames = 0
        runCatching { oldReader?.setOnImageAvailableListener(null, null) }
        runCatching { oldReader?.close() }
        attachFrameListener(freshReader, h)
        _state.value = _state.value.copy(width = newW, height = newH, dpi = newDpi)
    }

    private fun currentCaptureRotation(): Int {
        if (_state.value.mode != Mode.INDEPENDENT_VIRTUAL) return Surface.ROTATION_0
        return runCatching { virtualDisplay?.display?.rotation ?: Surface.ROTATION_0 }
            .getOrDefault(Surface.ROTATION_0)
            .takeIf { it in Surface.ROTATION_0..Surface.ROTATION_270 }
            ?: Surface.ROTATION_0
    }

    private fun attachFrameListener(imgReader: ImageReader, h: Handler) {
        imgReader.setOnImageAvailableListener({ r ->
            if (r !== reader) return@setOnImageAvailableListener
            val now = SystemClock.uptimeMillis()
            val minInterval = if (reflexListener != null) 16L else 48L
            if (now - lastFrameAtMs < minInterval) {
                runCatching { r.acquireLatestImage()?.close() }
                return@setOnImageAvailableListener
            }
            val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            lastFrameAtMs = now
            try {
                val plane = img.planes.firstOrNull() ?: return@setOnImageAvailableListener
                val src = plane.buffer?.duplicate()?.apply { rewind() } ?: return@setOnImageAvailableListener
                val w = img.width.coerceAtLeast(1)
                val hPx = img.height.coerceAtLeast(1)
                val rowStride = plane.rowStride
                val pixelStride = plane.pixelStride

                val isBlack = SolDisplayGeometry.isPureBlackRgbaBuffer(src, w, hPx, rowStride, pixelStride)
                if (isBlack && hasNonBlackFrame && reflexListener == null) {
                    consecutiveBlackFrames++
                    if (consecutiveBlackFrames <= MAX_CONSECUTIVE_BLACK_DROPS) {
                        return@setOnImageAvailableListener
                    }
                } else if (!isBlack) {
                    hasNonBlackFrame = true
                    consecutiveBlackFrames = 0
                }

                val padded = pixelStride == 4 && rowStride % 4 == 0 &&
                    rowStride / 4 >= w && src.remaining() >= rowStride.toLong() * hPx
                val strideW = if (padded) rowStride / 4 else w
                val pixels = if (padded) {
                    src.duplicate().apply {
                        val need = strideW * hPx * 4
                        if (remaining() > need) limit(position() + need)
                    }
                } else {
                    planeReader.pixels(src, w, hPx, rowStride, pixelStride) ?: return@setOnImageAvailableListener
                }
                val geom = SolDisplayGeometry(bufferWidth = w, bufferHeight = hPx, rotation = currentCaptureRotation())
                val cb = reflexListener
                val shouldEmitPreview = cb == null || (now - lastPreviewEmitAtMs >= 50L)
                val previewOrReflex = synchronized(frameLock) {
                    val existing = stagingFrame
                    val target = if (existing != null && !existing.isRecycled &&
                        existing.width == strideW && existing.height == hPx
                    ) {
                        existing
                    } else {
                        existing?.takeIf { !it.isRecycled }?.recycle()
                        Bitmap.createBitmap(strideW, hPx, Bitmap.Config.ARGB_8888).also {
                            stagingFrame = it
                        }
                    }
                    target.copyPixelsFromBuffer(pixels)
                    stagingGeometry = geom
                    hasStagingFrame = true
                    if (cb != null || shouldEmitPreview) {
                        val shortSide = if (cb != null) 480 else 360
                        renderUprightFrame(target, geom, maxWidth = geom.previewWidth(shortSide), paint = previewPaint)
                    } else {
                        null
                    }
                }
                if (previewOrReflex != null) {
                    if (cb != null) {
                        runCatching { cb(previewOrReflex) }
                    } else {
                        val sig = runCatching { SolNativeKernel.analyzeBitmapZeroCopy(previewOrReflex)?.signatureHex }.getOrNull()
                        if (!sig.isNullOrBlank()) latestSig = sig
                    }
                    if (shouldEmitPreview) {
                        lastPreviewEmitAtMs = now
                        _liveFrames.value = previewOrReflex
                    } else if (!previewOrReflex.isRecycled) {
                        previewOrReflex.recycle()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Local virtual screen frame error: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                runCatching { img.close() }
            }
        }, h)
    }

    fun stop() {
        stopProjectionOnly()
        _state.value = State(mode = Mode.INACTIVE)
        SolMediaProjectionService.stop(app)
    }

    internal fun stopProjectionOnly() = synchronized(lifecycleLock) {
        stopProjectionOnlyUnlocked()
    }

    private fun stopProjectionOnlyUnlocked() {
        val oldDl = displayListener.also { displayListener = null }
        val oldCb = projectionCallback.also { projectionCallback = null }
        val oldVd = virtualDisplay.also { virtualDisplay = null }
        val oldMp = projection.also { projection = null }
        val oldR = reader.also { reader = null }
        val oldT = thread.also { thread = null }
        handler = null
        if (oldDl != null) {
            runCatching { app.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(oldDl) }
        }
        if (oldMp != null && oldCb != null) {
            runCatching { oldMp.unregisterCallback(oldCb) }
        }
        runCatching { oldR?.setOnImageAvailableListener(null, null) }
        runCatching { oldVd?.release() }
        runCatching { oldR?.close() }
        runCatching { oldMp?.stop() }
        runCatching { oldT?.quitSafely() }
        synchronized(frameLock) {
            stagingFrame?.takeIf { !it.isRecycled }?.recycle()
            stagingFrame = null
            hasStagingFrame = false
        }
        hasNonBlackFrame = false
        consecutiveBlackFrames = 0
        _liveFrames.value = null
        if (_state.value.mode == Mode.INDEPENDENT_VIRTUAL || _state.value.mode == Mode.MEDIA_PROJECTION) {
            localDisplayId = Display.DEFAULT_DISPLAY
            _state.value = _state.value.copy(
                mode = Mode.SANDBOX_VIRTUAL,
                displayId = Display.DEFAULT_DISPLAY,
                statusLabel = "本地虚拟屏采集已暂停（满血直达模式仍在线）",
            )
        }
    }

    /** Downgrades `INDEPENDENT_VIRTUAL` to `AUTO_MIRROR` cleanly if the OEM ROM blocks untrusted `setLaunchDisplayId`. */
    private fun switchProjectionToMirrorFallback() = synchronized(lifecycleLock) {
        independentLaunchBlocked = true
        val mp = projection ?: return@synchronized
        val surf = reader?.surface?.takeIf { it.isValid } ?: return@synchronized
        val h = handler ?: return@synchronized
        runCatching { virtualDisplay?.release() }
        val mirrorVd = runCatching {
            mp.createVirtualDisplay(
                "sol-next-local-mirror",
                capWStored,
                capHStored,
                capDpiStored,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surf,
                null,
                h,
            )
        }.getOrNull()
        if (mirrorVd == null) {
            stopProjectionOnlyUnlocked()
            return@synchronized
        }
        virtualDisplay = mirrorVd
        localDisplayId = Display.DEFAULT_DISPLAY
        _state.value = _state.value.copy(
            mode = Mode.MEDIA_PROJECTION,
            displayId = Display.DEFAULT_DISPLAY,
            statusLabel = "后台小窗模式运行中 · 不打扰主屏",
        )
    }

    /** Brings Sol Next smoothly back to foreground without jarring transitions after a Display-0 fallback step. */
    fun bringSolBackToForeground() {
        runCatching {
            val back = Intent(app, ai.sol.next.canvas.SolCanvasActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION,
                )
            }
            app.startActivity(back)
        }
    }

    fun peekLatestFrameCopy(): Bitmap? = synchronized(frameLock) {
        val f = stagingFrame ?: return null
        if (!hasStagingFrame || f.isRecycled) null
        else renderUprightFrame(
            buffer = f,
            geometry = stagingGeometry,
            maxWidth = stagingGeometry.width,
            paint = Paint(Paint.FILTER_BITMAP_FLAG),
        )
    }

    /** Captures a full [ScreenSnapshot] with Rust luma/edge + ML Kit OCR + `#V` Set-of-Mark from the live local virtual display. */
    suspend fun captureScreenSnapshot(): ScreenSnapshot? = withContext(Dispatchers.IO) {
        val bmp = peekLatestFrameCopy() ?: return@withContext null
        val t0 = SystemClock.uptimeMillis()
        try {
            val analysis = SolNativeKernel.analyzeBitmapZeroCopy(bmp)
            val ocrBoxes = withTimeoutOrNull(600L) { SolVisionEngine.analyzeOcrBoxes(bmp).first }.orEmpty()
            val ocrText = SolVisionEngine.formatOcrBoxesForSummary(ocrBoxes, maxLines = 36)
            val somMarks = ocrBoxes.take(28).mapIndexed { idx, box ->
                ai.sol.next.core.graph.SomElement(
                    id = idx + 1,
                    label = box.text.trim().take(24),
                    xNorm = box.xNorm,
                    yNorm = box.yNorm,
                )
            }
            // Render crisp Set-of-Mark `#V1..#VN` badges on a mutable copy for accurate visual clicking!
            val marked = bmp.copy(Bitmap.Config.ARGB_8888, true)
            val canvas = android.graphics.Canvas(marked)
            val bgPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xCC06B6D4.toInt()
                style = android.graphics.Paint.Style.FILL
            }
            val txtPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.BLACK
                textSize = (bmp.width * 0.026f).coerceIn(16f, 28f)
                isFakeBoldText = true
            }
            for (m in somMarks) {
                val px = (m.xNorm / 999f) * (bmp.width - 1)
                val py = (m.yNorm / 999f) * (bmp.height - 1)
                val badge = "#V${m.id}"
                val tw = txtPaint.measureText(badge)
                val th = txtPaint.textSize
                val left = (px - tw * 0.5f - 5f).coerceIn(2f, (bmp.width - tw - 12f).coerceAtLeast(2f))
                val top = (py - th - 4f).coerceIn(2f, (bmp.height - th - 10f).coerceAtLeast(2f))
                canvas.drawRoundRect(left, top, left + tw + 10f, top + th + 6f, 6f, 6f, bgPaint)
                canvas.drawText(badge, left + 5f, top + th, txtPaint)
            }
            val baos = ByteArrayOutputStream()
            marked.compress(Bitmap.CompressFormat.JPEG, 76, baos)
            marked.recycle()
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            ScreenSnapshot(
                imageBase64 = b64,
                imageMime = "image/jpeg",
                ocrText = ocrText,
                qrCodes = emptyList(),
                rustLuma = analysis?.meanLuma ?: 0.5f,
                rustEdge = analysis?.edgeEnergy ?: 0.1f,
                width = bmp.width,
                height = bmp.height,
                captureMs = (SystemClock.uptimeMillis() - t0).coerceAtLeast(1L),
                somMarks = somMarks,
            )
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    /**
     * HarmonyOS & HyperOS True Background Launch Engine:
     *  1. If `INDEPENDENT_VIRTUAL` (`displayId > 0`, NO `AUTO_MIRROR`) is active AND allowed by ROM
     *     (`ActivityManager.isActivityStartAllowedOnDisplay`), launches directly onto `setLaunchDisplayId(bgDispId)`
     *     — 100% off-screen background execution without touching Display 0!
     *  2. If the OEM ROM restricts untrusted `setLaunchDisplayId`, automatically downgrades to Huawei HarmonyOS
     *     native Corner Mini-Freeform (`HW_WINDOWING_MODE_FREEFORM = 102` -> AOSP `5`, compact top-right corner
     *     bounds + `FLAG_ACTIVITY_NO_ANIMATION`) so it stays unobtrusive!
     */
    fun launchIntentInBackground(intent: Intent, preferFreeform: Boolean = true): LaunchChannel {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)

        // Tier 1: True Off-Screen Independent VirtualDisplay (`displayId > 0`)!
        val bgDispId = activeIndependentDisplayId()
        if (bgDispId > Display.DEFAULT_DISPLAY) {
            val bgIntent = Intent(intent).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            val allowedBySystem = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    val am = app.getSystemService(android.app.ActivityManager::class.java)
                    am?.isActivityStartAllowedOnDisplay(app, bgDispId, bgIntent) ?: true
                }.getOrDefault(true)
            } else {
                true
            }
            if (!allowedBySystem) {
                Log.i(TAG, "ROM reported isActivityStartAllowedOnDisplay=false for #$bgDispId; switching to HarmonyOS Mini-Freeform")
                switchProjectionToMirrorFallback()
            } else {
                val offscreenOk = try {
                    val ao = ActivityOptions.makeBasic().setLaunchDisplayId(bgDispId)
                    runCatching {
                        ao.javaClass.getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType).invoke(ao, 1)
                    }
                    app.startActivity(bgIntent, ao.toBundle())
                    true
                } catch (se: SecurityException) {
                    Log.w(TAG, "ROM restricted untrusted setLaunchDisplayId($bgDispId); switching to HarmonyOS Mini-Freeform", se)
                    switchProjectionToMirrorFallback()
                    false
                } catch (t: Throwable) {
                    Log.w(TAG, "Off-screen launch on display #$bgDispId failed: ${t.message}")
                    false
                }
                if (offscreenOk) return LaunchChannel.INDEPENDENT_OFFSCREEN
            }
        }

        // Tier 2: Huawei HarmonyOS Native Multi-Window Corner Mini-Freeform (102 -> 5, non-intrusive corner bounds!)
        if (preferFreeform) {
            val (w, h, _) = resolveDisplaySpec()
            val miniBounds = Rect(
                (w * 0.44f).roundToInt(),
                (h * 0.08f).roundToInt(),
                (w * 0.96f).roundToInt(),
                (h * 0.48f).roundToInt(),
            )
            val isHarmony = ai.sol.next.os.SolRomAdapter.detect().isHarmonyOs
            val modesToTry = if (isHarmony) intArrayOf(102, 5) else intArrayOf(5, 102)
            for (winMode in modesToTry) {
                val opts = runCatching {
                    val ao = ActivityOptions.makeBasic()
                    ao.launchBounds = miniBounds
                    runCatching {
                        ao.javaClass.getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType).invoke(ao, winMode)
                    }
                    ao.toBundle().apply {
                        if (isHarmony) {
                            putInt("android.activity.windowingMode", winMode)
                            putBoolean("huawei.intent.extra.FREEFORM_WINDOW", true)
                        }
                    }
                }.getOrNull()
                if (opts != null) {
                    val ffIntent = Intent(intent).apply {
                        addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)
                    }
                    val ok = runCatching {
                        app.startActivity(ffIntent, opts)
                        true
                    }.getOrDefault(false)
                    if (ok) return LaunchChannel.HARMONY_MINI_FREEFORM
                }
            }
        }

        runCatching {
            app.startActivity(intent)
        }
        return LaunchChannel.MAIN_DISPLAY_FALLBACK
    }

    fun launchIntentInVirtualWindow(intent: Intent, preferFreeform: Boolean = true): Boolean {
        val ch = launchIntentInBackground(intent, preferFreeform)
        return ch == LaunchChannel.INDEPENDENT_OFFSCREEN || ch == LaunchChannel.HARMONY_MINI_FREEFORM
    }

    private fun resolveDisplaySpec(): Triple<Int, Int, Int> {
        val dm = app.getSystemService(DisplayManager::class.java)
        val disp = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        if (disp != null) {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            disp.getRealMetrics(m)
            if (m.widthPixels > 0 && m.heightPixels > 0) {
                return Triple(m.widthPixels, m.heightPixels, m.densityDpi.coerceIn(160, 640))
            }
        }
        val wm = app.getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val b = wm.currentWindowMetrics.bounds
            if (b.width() > 0 && b.height() > 0) {
                return Triple(b.width(), b.height(), app.resources.displayMetrics.densityDpi.coerceIn(160, 640))
            }
        }
        return Triple(1080, 2400, 420)
    }

    companion object {
        private const val TAG = "SolLocalVScreen"
        private const val MAX_CONSECUTIVE_BLACK_DROPS = 3

        fun requestUserConsent(context: Context) {
            val intent = Intent(context, SolMediaProjectionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }
}

/** Transparent Activity requesting official user consent for `MediaProjection` Local Virtual Screen. */
class SolMediaProjectionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mgr = getSystemService(MediaProjectionManager::class.java)
        if (mgr == null) {
            (application as? SolNextApp)?.localVirtualScreen?.activateSandboxMode()
            finish()
            return
        }
        runCatching {
            @Suppress("DEPRECATION")
            startActivityForResult(mgr.createScreenCaptureIntent(), REQ_PROJECTION)
        }.onFailure {
            (application as? SolNextApp)?.localVirtualScreen?.activateSandboxMode()
            finish()
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val app = application as? SolNextApp
        if (requestCode == REQ_PROJECTION && resultCode == RESULT_OK && data != null && app != null) {
            SolMediaProjectionService.startWithConsent(app, resultCode, data)
        } else {
            // Even if user cancels screen capture, zero-permission sandbox workspace still activates cleanly!
            app?.localVirtualScreen?.activateSandboxMode()
        }
        finish()
    }

    companion object {
        private const val REQ_PROJECTION = 6610
    }
}

/** Official Android 14–16 `foregroundServiceType="mediaProjection"` host for Zero-ADB Local Virtual Screen. */
class SolMediaProjectionService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return START_NOT_STICKY
        }
        // ForegroundServiceStartNotAllowedException / SecurityException (e.g. missing projection
        // consent) must never crash: fall back to the zero-permission sandbox instead.
        val promoted = runCatching {
            val notif = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }.isSuccess
        if (!promoted) {
            runCatching { (application as? SolNextApp)?.localVirtualScreen?.activateSandboxMode() }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val code = intent?.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA)
        val app = application as? SolNextApp
        if (app != null && code == Activity.RESULT_OK && data != null) {
            val ok = app.localVirtualScreen.startProjection(code, data)
            if (ok) {
                app.session.bindVirtualFrameSource(app.localVirtualScreen.liveFrames)
                app.session.updateVirtualDisplayState(true, "本地免ADB虚拟屏")
            } else {
                app.localVirtualScreen.activateSandboxMode()
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                stopSelf(startId)
            }
        } else {
            runCatching { app?.localVirtualScreen?.activateSandboxMode() }
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { (application as? SolNextApp)?.localVirtualScreen?.stopProjectionOnly() }
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Sol Next 免无线调试本地虚拟屏", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val openPi = PendingIntent.getActivity(
            this,
            21,
            Intent(this, SolCanvasActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sol_next)
            .setContentTitle("Sol Next 后台独立屏运行中")
            .setContentText("后台独立屏幕运行中 · 不打扰主屏")
            .setOngoing(true)
            .setContentIntent(openPi)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "sol_next_local_vscreen_v1"
        private const val NOTIF_ID = 6611
        private const val ACTION_START = "ai.sol.next.LOCAL_VSCREEN_START"
        private const val ACTION_STOP = "ai.sol.next.LOCAL_VSCREEN_STOP"
        private const val EXTRA_CODE = "result_code"
        private const val EXTRA_DATA = "result_data"

        fun startWithConsent(context: Context, resultCode: Int, data: Intent) {
            val i = Intent(context, SolMediaProjectionService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_CODE, resultCode)
                putExtra(EXTRA_DATA, data)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(i)
                } else {
                    context.startService(i)
                }
            }
        }

        fun stop(context: Context) {
            val i = Intent(context, SolMediaProjectionService::class.java).apply { action = ACTION_STOP }
            runCatching { context.startService(i) }
        }
    }
}
