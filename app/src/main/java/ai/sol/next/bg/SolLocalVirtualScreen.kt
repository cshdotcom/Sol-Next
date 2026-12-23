/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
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
import android.graphics.Canvas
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
        val isReadOnlyMirror: Boolean get() = mode == Mode.MEDIA_PROJECTION
    }

    private val app = context.applicationContext
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val _liveFrames = MutableStateFlow<Bitmap?>(null)
    val liveFrames: StateFlow<Bitmap?> = _liveFrames.asStateFlow()

    private val lifecycleLock = Any()
    private val projectionOwner = ProjectionOwner()
    private val frameLock = Any()
    private var stagingFrame: Bitmap? = null
    private var reflexScratchBitmap: Bitmap? = null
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
    private val copyPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val previewRing = SolVirtualDisplay.PreviewBitmapRing()
    private val localCanvas = Canvas()
    private val localSrcRect = Rect()
    private val localDstRect = Rect()
    private val _frameEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    val frameEpoch: Long get() = _frameEpoch.get()
    private val _lastNonBlackFrameMs = java.util.concurrent.atomic.AtomicLong(0L)
    val lastNonBlackFrameMs: Long get() = _lastNonBlackFrameMs.get()
    private val _lastPixelHash = java.util.concurrent.atomic.AtomicLong(0L)
    val lastPixelHash: Long get() = _lastPixelHash.get()
    private val _frameSeq = MutableStateFlow(0L)
    val frameSequence: StateFlow<Long> = _frameSeq.asStateFlow()
    private val trailingReadScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val pendingQueuedFrames = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var localDisplayId: Int = Display.DEFAULT_DISPLAY
    @Volatile
    private var independentLaunchBlocked: Boolean = false
    @Volatile
    private var romIndependentLaunchUnsupported: Boolean = false
    @Volatile
    private var capWStored: Int = 720
    @Volatile
    private var capHStored: Int = 1600
    @Volatile
    private var capDpiStored: Int = 320

    fun isActive(): Boolean = _state.value.active

    fun isAlive(): Boolean {
        val mode = _state.value.mode
        val vd = virtualDisplay ?: return false
        if (mode != Mode.INDEPENDENT_VIRTUAL && mode != Mode.MEDIA_PROJECTION) return false
        val d = runCatching { vd.display }.getOrNull() ?: return false
        if (!d.isValid) return false
        if (mode == Mode.INDEPENDENT_VIRTUAL && localDisplayId > Display.DEFAULT_DISPLAY) {
            val dm = app.getSystemService(DisplayManager::class.java)
            val live = runCatching { dm?.getDisplay(localDisplayId)?.isValid == true }.getOrDefault(true)
            if (!live) {
                synchronized(lifecycleLock) {
                    if (virtualDisplay === vd) stopProjectionOnlyUnlocked()
                }
                return false
            }
        }
        return true
    }

    fun hasLiveCapture(): Boolean = isAlive()
    fun isReadOnlyMirrorMode(): Boolean = _state.value.mode == Mode.MEDIA_PROJECTION
    /** Returns a strictly isolated virtual display ID (`> 0`) or `null` — NEVER returns Display 0 for PiP touch dispatch! */
    fun isolatedVirtualDisplayIdOrNull(): Int? =
        if (!independentLaunchBlocked && _state.value.mode == Mode.INDEPENDENT_VIRTUAL && localDisplayId > Display.DEFAULT_DISPLAY && virtualDisplay != null) {
            localDisplayId
        } else {
            null
        }
    fun activeIndependentDisplayId(): Int = isolatedVirtualDisplayIdOrNull() ?: Display.DEFAULT_DISPLAY
    fun currentFrameSignature(): String = latestSig

    fun refreshPreviewFrame() {
        val snap = peekLatestFrameCopy() ?: return
        val solInFg = runCatching { (app as? SolNextApp)?.session?.appInForeground?.value == true }.getOrDefault(false)
        if (_state.value.mode == Mode.MEDIA_PROJECTION && solInFg) {
            if (!snap.isRecycled) snap.recycle()
            return
        }
        _liveFrames.value = snap
    }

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
     * Zero-Consent Independent Off-Screen VirtualDisplay (HarmonyOS / Android 10–17):
     * Uses `DisplayManager.createVirtualDisplay` with `OWN_CONTENT_ONLY | PRESENTATION` (NO `PUBLIC`, NO
     * `AUTO_MIRROR`, ZERO system consent dialog required!) to bring up a real private virtual display with
     * live 60Hz `ImageReader` PiP frames immediately!
     */
    fun startHeadlessIndependentDisplay(): Boolean = synchronized(lifecycleLock) {
        if (hasLiveCapture()) return@synchronized true
        // Tear down any stale/invalidated previous display, ImageReader, or rotation listener before creating a fresh one!
        stopProjectionOnlyUnlocked()
        val dm = app.getSystemService(DisplayManager::class.java) ?: return@synchronized false
        val (rawW, rawH, rawDpi) = resolveDisplaySpec()
        val (capW, capH, capDpi) = SolDisplayGeometry.computeOptimalVirtualDisplaySpec(rawW, rawH, rawDpi)

        val (ht, h, imgReader) = openReader("sol-harmony-bg-vd", capW, capH) ?: return@synchronized false
        // NOTE: Do NOT set VIRTUAL_DISPLAY_FLAG_PRESENTATION — Android 12–17 / HarmonyOS sets `canHostTasks=false`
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

        // Probe whether this ROM actually allows launching 3rd-party activities onto an untrusted headless display.
        // If blocked up front, tear down immediately instead of trapping the user on a dead blank screen!
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val probeIntent = Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val allowed = runCatching {
                val am = app.getSystemService(android.app.ActivityManager::class.java)
                am?.isActivityStartAllowedOnDisplay(app, createdId, probeIntent) ?: true
            }.getOrDefault(true)
            if (!allowed) {
                Log.i(TAG, "Headless independent VirtualDisplay #$createdId blocked by ROM policy; cleaning up cleanly")
                romIndependentLaunchUnsupported = true
                runCatching { vd.release() }
                runCatching { imgReader.close() }
                runCatching { ht.quitSafely() }
                return@synchronized false
            }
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
        if (!bindCaptureListeners(imgReader, h)) return@synchronized false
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
    fun startProjection(resultCode: Int, data: Intent): Boolean =
        startProjection(resultCode, data, Any()) { SolMediaProjectionService.stop(app) }

    internal fun startProjection(
        resultCode: Int, data: Intent, ticket: Any, stopHost: () -> Unit,
    ): Boolean = synchronized(lifecycleLock) {
        // The new start already owns the foreground service. A previous start cannot stop it.
        stopProjectionOnlyUnlocked(stopService = false)
        val mgr = app.getSystemService(MediaProjectionManager::class.java) ?: run {
            runCatching { stopHost() }
            return@synchronized false
        }
        val mp = try {
            mgr.getMediaProjection(resultCode, data)
        } catch (err: Throwable) {
            Log.w(TAG, "getMediaProjection failed (${err.javaClass.simpleName}: ${err.message})")
            runCatching { stopHost() }
            if (err is SecurityException || err is IllegalStateException) {
                localDisplayId = Display.DEFAULT_DISPLAY
                _state.value = _state.value.copy(
                    mode = if (_state.value.mode == Mode.INACTIVE) Mode.INACTIVE else Mode.SANDBOX_VIRTUAL,
                    displayId = Display.DEFAULT_DISPLAY,
                    statusLabel = "投屏授权已失效，请重新点击开启",
                )
            }
            return@synchronized false
        } ?: run {
            runCatching { stopHost() }
            return@synchronized false
        }
        val (capW, capH, capDpi) = runCatching {
            val (width, height, dpi) = resolveDisplaySpec()
            SolDisplayGeometry.computeOptimalVirtualDisplaySpec(width, height, dpi)
        }.getOrNull() ?: run {
            runCatching { mp.stop() }
            runCatching { stopHost() }
            return@synchronized false
        }
        val (ht, h, imgReader) = openReader("sol-local-vscreen", capW, capH) ?: run {
            runCatching { mp.stop() }
            runCatching { stopHost() }
            return@synchronized false
        }

        val mpCb = object : MediaProjection.Callback() {
            override fun onStop() {
                synchronized(lifecycleLock) {
                    // unregisterCallback does not withdraw an onStop already queued by Android.
                    if (projection !== mp || !projectionOwner.owns(ticket)) return
                    stopProjectionOnlyUnlocked(revokedBySystem = true)
                }
            }
        }
        val callbackRegistered = try {
            mp.registerCallback(mpCb, h)
            true
        } catch (err: Throwable) {
            Log.w(TAG, "MediaProjection.registerCallback failed (${err.javaClass.simpleName}: ${err.message})")
            runCatching { imgReader.close() }
            runCatching { mp.stop() }
            runCatching { ht.quitSafely() }
            runCatching { stopHost() }
            if (err is SecurityException || err is IllegalStateException) {
                localDisplayId = Display.DEFAULT_DISPLAY
                _state.value = _state.value.copy(
                    mode = if (_state.value.mode == Mode.INACTIVE) Mode.INACTIVE else Mode.SANDBOX_VIRTUAL,
                    displayId = Display.DEFAULT_DISPLAY,
                    statusLabel = "投屏授权已失效，请重新点击开启",
                )
            }
            false
        }
        if (!callbackRegistered) return@synchronized false

        // Step 1: 3-tier HarmonyOS/Android VirtualDisplay Flag Ladder (NEVER set PRESENTATION — it disables canHostTasks!):
        //   Tier A: PUBLIC | OWN_CONTENT_ONLY (true off-screen independent display, NO AUTO_MIRROR!)
        //   Tier B: OWN_CONTENT_ONLY (private independent off-screen display for strict OEMs)
        //   Tier C: AUTO_MIRROR (visual capture fallback + HarmonyOS Corner Mini-Freeform windowing)
        // Android 17 session integrity guard: if createVirtualDisplay throws SecurityException or
        // IllegalStateException (lock screen / revoked or single-use token terminated), stop immediately
        // instead of hammering remaining tiers, clean up all resources, and publish an honest status!
        independentLaunchBlocked = false
        capWStored = capW
        capHStored = capH
        capDpiStored = capDpi
        val publicIndependentFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        val privateIndependentFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        val isSingleUseTokenApi = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        // On Android 14–17 (API >= 34), a MediaProjection token is strictly single-use: once independent launch
        // is known unsupported on this ROM, jump directly to AUTO_MIRROR instead of burning the token!
        val tiers = if (romIndependentLaunchUnsupported) {
            listOf(Triple("sol-next-local-vd", DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, false))
        } else {
            listOf(
                Triple("sol-next-harmony-bg", publicIndependentFlags, true),
                Triple("sol-next-harmony-bg-priv", privateIndependentFlags, true),
                Triple("sol-next-local-vd", DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, false),
            )
        }
        var vd: VirtualDisplay? = null
        var isIndependent = true
        var sessionTerminated = false
        for ((vdName, vdFlags, independentTier) in tiers) {
            try {
                val created = mp.createVirtualDisplay(
                    vdName,
                    capW,
                    capH,
                    capDpi,
                    vdFlags,
                    imgReader.surface,
                    null,
                    h,
                )
                if (created != null) {
                    vd = created
                    isIndependent = independentTier
                    break
                }
            } catch (err: Throwable) {
                if (err is SecurityException || err is IllegalStateException) {
                    Log.w(
                        TAG,
                        "MediaProjection session terminated during createVirtualDisplay($vdName): ${err.javaClass.simpleName}: ${err.message}",
                    )
                    if (independentTier) romIndependentLaunchUnsupported = true
                    sessionTerminated = true
                    break
                }
                Log.w(TAG, "MediaProjection.createVirtualDisplay($vdName) failed", err)
            }
            // Android 14–17 (API >= 34): NEVER call mp.createVirtualDisplay() a second time on the same token!
            if (isSingleUseTokenApi) {
                if (independentTier) romIndependentLaunchUnsupported = true
                sessionTerminated = true
                break
            }
        }

        if (vd == null) {
            runCatching { mp.unregisterCallback(mpCb) }
            runCatching { imgReader.close() }
            runCatching { mp.stop() }
            runCatching { ht.quitSafely() }
            runCatching { stopHost() }
            if (sessionTerminated) {
                localDisplayId = Display.DEFAULT_DISPLAY
                _state.value = _state.value.copy(
                    mode = if (_state.value.mode == Mode.INACTIVE) Mode.INACTIVE else Mode.SANDBOX_VIRTUAL,
                    displayId = Display.DEFAULT_DISPLAY,
                    statusLabel = "投屏授权已失效，请重新点击开启",
                )
            }
            return@synchronized false
        }

        hasNonBlackFrame = false
        consecutiveBlackFrames = 0
        projectionOwner.bind(ticket, stopHost)
        projection = mp
        projectionCallback = mpCb
        virtualDisplay = vd
        reader = imgReader
        thread = ht
        handler = h
        runCatching { (app as? SolNextApp)?.liveMediaCompanion?.attachMediaProjection(mp) }
        localDisplayId = runCatching { vd.display?.displayId ?: Display.DEFAULT_DISPLAY }.getOrDefault(Display.DEFAULT_DISPLAY)
        val trueBg = isIndependent && localDisplayId > Display.DEFAULT_DISPLAY
        if (!bindCaptureListeners(imgReader, h)) return@synchronized false
        _state.value = State(
            mode = if (trueBg) Mode.INDEPENDENT_VIRTUAL else Mode.MEDIA_PROJECTION,
            displayId = if (trueBg) localDisplayId else Display.DEFAULT_DISPLAY,
            width = capW,
            height = capH,
            dpi = capDpi,
            statusLabel = if (trueBg) {
                "后台独立屏幕 #$localDisplayId 运行中 · 不打扰主屏"
            } else {
                "只读屏幕镜像已开启 · 切至目标应用自动采集（防镜中镜）"
            },
        )
        true
    }

    private fun openReader(name: String, width: Int, height: Int): Triple<HandlerThread, Handler, ImageReader>? =
        runCatching {
            val input = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 4)
            displayStage(input::close) {
                val worker = HandlerThread(name, android.os.Process.THREAD_PRIORITY_DISPLAY)
                displayStage({ worker.quitSafely() }) {
                    worker.start()
                    Triple(worker, Handler(worker.looper), input)
                }
            }
        }.onFailure { Log.w(TAG, "Cannot open capture reader: ${it.javaClass.simpleName}") }.getOrNull()

    /** Called only after ownership of all capture resources has moved into this instance. */
    private fun bindCaptureListeners(input: ImageReader, worker: Handler): Boolean = try {
        app.getSystemService(DisplayManager::class.java)?.let { registerDisplayRotationListener(it, worker) }
        attachFrameListener(input, worker)
        true
    } catch (failure: Throwable) {
        stopProjectionOnlyUnlocked()
        Log.w(TAG, "Cannot attach capture listeners: ${failure.javaClass.simpleName}")
        false
    }

    private fun registerDisplayRotationListener(dm: DisplayManager, h: Handler) {
        displayListener?.let { prev ->
            displayListener = null
            runCatching { dm.unregisterDisplayListener(prev) }
        }
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {
                if (_state.value.mode == Mode.INDEPENDENT_VIRTUAL &&
                    localDisplayId > Display.DEFAULT_DISPLAY &&
                    displayId == localDisplayId
                ) {
                    Log.w(TAG, "Local independent VirtualDisplay #$displayId removed by OS; tearing down cleanly")
                    synchronized(lifecycleLock) {
                        if (displayListener === this && localDisplayId == displayId) {
                            stopProjectionOnlyUnlocked(revokedBySystem = true)
                        }
                    }
                }
            }
            override fun onDisplayChanged(displayId: Int) {
                if (_state.value.mode == Mode.MEDIA_PROJECTION && displayId == Display.DEFAULT_DISPLAY) {
                    handleMirrorDisplayResize(this)
                }
            }
        }
        displayListener = listener
        runCatching { dm.registerDisplayListener(listener, h) }
    }

    /** Cleanly resizes `AUTO_MIRROR` VirtualDisplay + ImageReader when Display 0 rotates between portrait & landscape. */
    private fun handleMirrorDisplayResize(source: DisplayManager.DisplayListener) = synchronized(lifecycleLock) {
        if (displayListener !== source || _state.value.mode != Mode.MEDIA_PROJECTION) return@synchronized
        val vd = virtualDisplay ?: return@synchronized
        val h = handler ?: return@synchronized
        val (rawW, rawH, rawDpi) = resolveDisplaySpec()
        val (newW, newH, newDpi) = SolDisplayGeometry.computeOptimalVirtualDisplaySpec(rawW, rawH, rawDpi)
        if (newW == capWStored && newH == capHStored && newDpi == capDpiStored) return@synchronized
        val freshReader = runCatching { ImageReader.newInstance(newW, newH, PixelFormat.RGBA_8888, 4) }.getOrNull()
            ?: return@synchronized
        val resized = runCatching {
            // Both listeners run on h, so no new frame is consumed before this swap finishes.
            attachFrameListener(freshReader, h)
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
        pendingQueuedFrames.set(0)
        trailingReadScheduled.set(false)
        // Close oldReader on its own handler thread (we are already on h for onDisplayChanged).
        runCatching { oldReader?.setOnImageAvailableListener(null, null) }
        runCatching { oldReader?.close() }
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
            val minInterval = 16L
            val queued = pendingQueuedFrames.incrementAndGet()
            val elapsed = now - lastFrameAtMs
            if (elapsed < minInterval) {
                // Only discard the oldest queued slot when >= 2 buffers are buffered (keeps maxImages=4 non-starving!)
                if (queued >= 2) {
                    var oldest: android.media.Image? = null
                    try {
                        oldest = r.acquireNextImage()
                    } catch (_: Throwable) {
                    } finally {
                        if (oldest != null) {
                            pendingQueuedFrames.updateAndGet { (it - 1).coerceAtLeast(0) }
                            runCatching { oldest.close() }
                        }
                    }
                }
                // Schedule ONE trailing read so the final settled frame is NEVER silently dropped!
                if (trailingReadScheduled.compareAndSet(false, true)) {
                    val delayMs = (minInterval - elapsed).coerceIn(4L, minInterval)
                    h.postDelayed(
                        {
                            trailingReadScheduled.set(false)
                            if (r === reader) {
                                drainLatestFrameOnHandler(r)
                            }
                        },
                        delayMs,
                    )
                }
                return@setOnImageAvailableListener
            }
            drainLatestFrameOnHandler(r)
        }, h)
    }

    private fun drainLatestFrameOnHandler(r: ImageReader) {
        if (r !== reader) return
        val now = SystemClock.uptimeMillis()
        val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: run {
            pendingQueuedFrames.set(0)
            return
        }
        pendingQueuedFrames.set(0)
        lastFrameAtMs = now
        try {
            val plane = img.planes.firstOrNull() ?: return
            val src = plane.buffer?.duplicate()?.apply { rewind() } ?: return
            val w = img.width.coerceAtLeast(1)
            val hPx = img.height.coerceAtLeast(1)
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride

            val isBlack = SolDisplayGeometry.isPureBlackRgbaBuffer(src, w, hPx, rowStride, pixelStride)
            if (isBlack && hasNonBlackFrame && reflexListener == null) {
                consecutiveBlackFrames++
                if (consecutiveBlackFrames <= MAX_CONSECUTIVE_BLACK_DROPS) {
                    return
                }
            } else if (!isBlack) {
                hasNonBlackFrame = true
                consecutiveBlackFrames = 0
                val rawHash = SolDisplayGeometry.computeRawRgbaPixelHash(src, w, hPx, rowStride, pixelStride)
                _lastNonBlackFrameMs.set(now)
                if (rawHash != 0L) _lastPixelHash.set(rawHash)
                _frameEpoch.incrementAndGet()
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
                planeReader.pixels(src, w, hPx, rowStride, pixelStride) ?: return
            }
            val geom = SolDisplayGeometry(bufferWidth = w, bufferHeight = hPx, rotation = currentCaptureRotation())
            val cb = reflexListener
            val shouldEmitPreview = cb == null || (now - lastPreviewEmitAtMs >= 16L)
            var publishFromRing = false
            val previewOrReflex = synchronized(frameLock) {
                if (r !== reader) return@synchronized null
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
                    // App-owned local VirtualDisplays do NOT set FLAG_ROTATES_WITH_CONTENT (receive upright
                    // letterboxed frames even on API 34+): pass alreadyRotatedByContent = false consistently!
                    val vp = geom.resolveRenderAndInputViewport(
                        actualBufferWidth = target.width,
                        actualBufferHeight = target.height,
                        alreadyRotatedByContent = false,
                    )
                    val maxW = SolDisplayGeometry(vp.logicalWidth, vp.logicalHeight, rotation = 0).previewWidth(shortSide)
                    val (dstW, dstH) = computeUprightTargetSize(
                        bufferWidth = target.width,
                        bufferHeight = target.height,
                        geometry = geom,
                        maxWidth = maxW,
                        alreadyRotatedByContent = false,
                    )
                    fun acquireReflexScratch(): Bitmap {
                        val scratch = reflexScratchBitmap
                        return if (scratch != null && !scratch.isRecycled && scratch.width == dstW && scratch.height == dstH) {
                            scratch
                        } else {
                            scratch?.takeIf { !it.isRecycled }?.recycle()
                            Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888).also {
                                reflexScratchBitmap = it
                            }
                        }
                    }
                    val dstBmp = if (shouldEmitPreview) {
                        val pooled = previewRing.acquireWritable(dstW, dstH, now)
                        if (pooled != null) {
                            publishFromRing = true
                            pooled
                        } else if (cb != null) {
                            // Zero-GC reflex scratch buffer when all preview ring slots are momentarily cooling down
                            acquireReflexScratch()
                        } else {
                            // All pooled ring slots temporarily busy/leased -> defer preview publication cleanly!
                            null
                        }
                    } else {
                        // Zero-GC reflex scratch buffer (eliminates 72 MB/s Bitmap allocation/recycle churn!)
                        acquireReflexScratch()
                    }
                    if (dstBmp != null) {
                        try {
                            renderUprightFrameInto(
                                buffer = target,
                                destination = dstBmp,
                                geometry = geom,
                                paint = previewPaint,
                                alreadyRotatedByContent = false,
                                scratchCanvas = localCanvas,
                                srcRect = localSrcRect,
                                dstRect = localDstRect,
                            )
                        } catch (t: Throwable) {
                            if (publishFromRing) previewRing.abortWrite(dstBmp)
                            throw t
                        }
                    } else {
                        null
                    }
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
                if (publishFromRing) {
                    // Prevent Tier C AUTO_MIRROR Hall-of-Mirrors loop when Sol Next + PiP is in foreground on Display 0!
                    val isSelfMirrorLoop = _state.value.mode == Mode.MEDIA_PROJECTION &&
                        runCatching { (app as? SolNextApp)?.session?.appInForeground?.value == true }.getOrDefault(false)
                    if (isSelfMirrorLoop) {
                        previewRing.abortWrite(previewOrReflex)
                        if (_liveFrames.value != null) _liveFrames.value = null
                    } else {
                        lastPreviewEmitAtMs = now
                        if (previewRing.markPublished(previewOrReflex, now)) {
                            _liveFrames.value = previewOrReflex
                        }
                    }
                }
            }
            _frameSeq.value = _frameSeq.value + 1L
        } catch (t: Throwable) {
            Log.w(TAG, "Local virtual screen frame error: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            runCatching { img.close() }
        }
    }

    fun stop() = synchronized(lifecycleLock) {
        stopProjectionOnlyUnlocked()
        _state.value = State(mode = Mode.INACTIVE)
    }

    internal fun onProjectionServiceDestroyed(ticket: Any) = synchronized(lifecycleLock) {
        if (projectionOwner.owns(ticket)) stopProjectionOnlyUnlocked(stopService = false)
    }

    private fun stopProjectionOnlyUnlocked(revokedBySystem: Boolean = false, stopService: Boolean = true) {
        val wasCaptureActive = _state.value.mode == Mode.INDEPENDENT_VIRTUAL || _state.value.mode == Mode.MEDIA_PROJECTION
        val oldDl = displayListener.also { displayListener = null }
        val oldCb = projectionCallback.also { projectionCallback = null }
        val oldVd = virtualDisplay.also { virtualDisplay = null }
        val oldMp = projection.also { projection = null }
        val oldR = reader.also { reader = null }
        val oldT = thread.also { thread = null }
        val oldH = handler.also { handler = null }
        trailingReadScheduled.set(false)
        pendingQueuedFrames.set(0)
        if (oldMp != null) {
            runCatching { (app as? SolNextApp)?.liveMediaCompanion?.attachMediaProjection(null) }
        }
        if (oldDl != null) {
            runCatching { app.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(oldDl) }
        }
        if (oldMp != null && oldCb != null) {
            runCatching { oldMp.unregisterCallback(oldCb) }
        }
        runCatching { oldVd?.release() }
        // Detach stagingFrame & reflexScratchBitmap references immediately so rapid restarts or readers
        // never see stale bitmaps, then recycle them strictly on sol-local-vscreen thread BEFORE quitSafely()
        // so recycling NEVER races cb(previewOrReflex) or native Rust AndroidBitmap_lockPixels!
        val oldStaging: Bitmap?
        val oldReflexScratch: Bitmap?
        synchronized(frameLock) {
            oldStaging = stagingFrame
            stagingFrame = null
            oldReflexScratch = reflexScratchBitmap
            reflexScratchBitmap = null
            hasStagingFrame = false
        }
        val cleanupOnOldThread = {
            if (oldR != null) {
                runCatching { oldR.setOnImageAvailableListener(null, null) }
                runCatching { oldR.close() }
            }
            oldStaging?.takeIf { !it.isRecycled }?.recycle()
            oldReflexScratch?.takeIf { !it.isRecycled }?.recycle()
        }
        val postedCleanup = if (oldH != null && oldT != null && oldT.isAlive && Thread.currentThread() !== oldT) {
            oldH.post { cleanupOnOldThread() }
        } else {
            false
        }
        if (!postedCleanup) {
            cleanupOnOldThread()
        }
        runCatching { oldMp?.stop() }
        projectionOwner.clear(stopService)
        runCatching { oldT?.quitSafely() }
        localDisplayId = Display.DEFAULT_DISPLAY
        previewRing.clearReferencesOnly()
        hasNonBlackFrame = false
        consecutiveBlackFrames = 0
        _liveFrames.value = null
        if (wasCaptureActive) {
            _state.value = _state.value.copy(
                mode = Mode.SANDBOX_VIRTUAL,
                displayId = Display.DEFAULT_DISPLAY,
                statusLabel = if (revokedBySystem) {
                    "系统已停止投屏授权 · 虚拟屏已自动收起"
                } else {
                    "本地虚拟屏采集已暂停（满血直达模式仍在线）"
                },
            )
            // Automatically tear down zombie PiP whenever MediaProjection is revoked or headless display collapses
            // (unless a uid=2000 Shell VirtualDisplay is actively driving the PiP!).
            if (revokedBySystem) {
                runCatching {
                    val solApp = app as? SolNextApp
                    if (solApp != null && solApp.dualDriver.activeVirtualDisplay() == null) {
                        solApp.session.bindVirtualFrameSource(null)
                        solApp.session.setVirtualPhoneExpanded(false)
                        solApp.session.updateVirtualDisplayState(false, "")
                        ai.sol.next.core.brain.SolDualMindTelemetry.global.setBackgroundDisplayActive(false, "")
                    }
                }
            }
        }
    }

    /** Downgrades `INDEPENDENT_VIRTUAL` to `AUTO_MIRROR` cleanly if the OEM ROM blocks untrusted `setLaunchDisplayId`. */
    private fun switchProjectionToMirrorFallback(expected: VirtualDisplay) = synchronized(lifecycleLock) {
        if (virtualDisplay !== expected) return@synchronized
        independentLaunchBlocked = true
        romIndependentLaunchUnsupported = true
        val mp = projection
        if (mp == null) {
            // Headless VirtualDisplay has no MediaProjection backing: tear it down cleanly so no blank screen lingers!
            stopProjectionOnlyUnlocked(revokedBySystem = true)
            return@synchronized
        }
        // Android 14–17 (API >= 34): MediaProjection tokens are strictly single-use — NEVER call
        // mp.createVirtualDisplay() a second time! Tear down cleanly so the next consent opens mirror directly.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Log.i(TAG, "API >= 34 single-use MediaProjection: tearing down independent VD for clean mirror re-consent")
            stopProjectionOnlyUnlocked(revokedBySystem = true)
            _state.value = _state.value.copy(
                statusLabel = "系统限制独立后台投屏，请重新点击开启镜像模式",
            )
            return@synchronized
        }
        val surf = reader?.surface?.takeIf { it.isValid }
        val h = handler
        if (surf == null || h == null) {
            stopProjectionOnlyUnlocked(revokedBySystem = true)
            return@synchronized
        }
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
            stopProjectionOnlyUnlocked(revokedBySystem = true)
            return@synchronized
        }
        virtualDisplay = mirrorVd
        localDisplayId = Display.DEFAULT_DISPLAY
        _state.value = _state.value.copy(
            mode = Mode.MEDIA_PROJECTION,
            displayId = Display.DEFAULT_DISPLAY,
            statusLabel = "只读镜像模式 · 切至目标应用自动采集（防镜中镜）",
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
        else {
            val vp = stagingGeometry.resolveRenderAndInputViewport(
                actualBufferWidth = f.width,
                actualBufferHeight = f.height,
                alreadyRotatedByContent = false,
            )
            renderUprightFrame(
                buffer = f,
                geometry = stagingGeometry,
                maxWidth = vp.logicalWidth,
                paint = copyPaint,
                alreadyRotatedByContent = false,
            )
        }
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
            // Render crisp Set-of-Mark `#V1..#VN` badges on a mutable copy with guaranteed recycle in finally!
            val marked = bmp.copy(Bitmap.Config.ARGB_8888, true) ?: return@withContext null
            val b64 = try {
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
                Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            } finally {
                if (!marked.isRecycled) marked.recycle()
            }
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
        val (bgDispId, expected) = synchronized(lifecycleLock) { activeIndependentDisplayId() to virtualDisplay }
        if (expected != null && bgDispId > Display.DEFAULT_DISPLAY) {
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
                switchProjectionToMirrorFallback(expected)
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
                    switchProjectionToMirrorFallback(expected)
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
    private var foregroundPromoted = false
    private var projectionTicket: Any? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            if (!foregroundPromoted && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // On Android 8–13, satisfy any pending startForegroundService() contract cleanly
                // before stopping so ForegroundServiceDidNotStartInTimeException can never fire.
                runCatching {
                    startForeground(NOTIF_ID, buildNotification())
                    foregroundPromoted = true
                }
            }
            if (foregroundPromoted) {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                foregroundPromoted = false
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val code = intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED)
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DATA)
        }
        val hasValidConsent = code == Activity.RESULT_OK && data != null
        val notif = buildNotification()

        // Android 10–16 (API 29+) MediaProjection FGS contract:
        // Explicitly pass ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION BEFORE calling
        // MediaProjectionManager.getMediaProjection() and synchronously inside onStartCommand()
        // so neither MissingForegroundServiceTypeException nor ForegroundServiceDidNotStartInTimeException
        // can occur.
        var mediaProjectionPromoted = false
        if (hasValidConsent) {
            mediaProjectionPromoted = promoteForegroundForMediaProjection(notif)
        }

        if (mediaProjectionPromoted) {
            foregroundPromoted = true
        } else {
            // Only invoke the untyped fallback on Android < 14 (API < 34); on API 34+, calling
            // 2-arg startForeground() on a mediaProjection-only service without consent throws
            // SecurityException/MissingForegroundServiceTypeException.
            if (!foregroundPromoted && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val fallbackPromoted = runCatching {
                    startForeground(NOTIF_ID, notif)
                    true
                }.onFailure { err ->
                    Log.w(TAG_SVC, "fallback startForeground failed: ${err.message}")
                }.getOrDefault(false)
                foregroundPromoted = fallbackPromoted
            }
            runCatching { (application as? SolNextApp)?.localVirtualScreen?.activateSandboxMode() }
            if (foregroundPromoted) {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                foregroundPromoted = false
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val app = application as? SolNextApp
        if (app != null && hasValidConsent) {
            val ticket = Any()
            projectionTicket = ticket
            val ok = app.localVirtualScreen.startProjection(code, data, ticket) {
                // A newer start may already be enqueued even before its callback reaches Main.
                stopSelfResult(startId)
            }
            if (ok) {
                val snap = app.localVirtualScreen.state.value
                val isDedicated = snap.isTrueOffscreen
                app.session.bindVirtualFrameSource(app.localVirtualScreen.liveFrames)
                app.session.updateVirtualDisplayState(
                    snap.hasLiveCapture,
                    if (isDedicated) "本地免ADB独立虚拟屏" else "本地免ADB只读镜像",
                )
            } else {
                runCatching { app.localVirtualScreen.activateSandboxMode() }
                if (foregroundPromoted) {
                    runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    foregroundPromoted = false
                }
                stopSelf(startId)
            }
        } else {
            runCatching { app?.localVirtualScreen?.activateSandboxMode() }
            if (foregroundPromoted) {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                foregroundPromoted = false
            }
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun promoteForegroundForMediaProjection(notif: Notification): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        }.onFailure { err ->
            Log.w(TAG_SVC, "mediaProjection startForeground failed: ${err.message}")
        }.getOrDefault(false)
    }

    override fun onDestroy() {
        if (foregroundPromoted) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            foregroundPromoted = false
        }
        projectionTicket?.let { ticket ->
            runCatching { (application as? SolNextApp)?.localVirtualScreen?.onProjectionServiceDestroyed(ticket) }
        }
        projectionTicket = null
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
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
        return Notification.Builder(this, CHANNEL_ID).apply {
            setSmallIcon(R.drawable.ic_sol_next)
            setContentTitle("Sol Next 后台独立屏运行中")
            setContentText("后台独立屏幕运行中 · 不打扰主屏")
            setOngoing(true)
            setContentIntent(openPi)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }
        }.build()
    }

    companion object {
        private const val TAG_SVC = "SolMediaProjectionSvc"
        private const val CHANNEL_ID = "sol_next_local_vscreen_v1"
        private const val NOTIF_ID = 6611
        private const val ACTION_START = "ai.sol.next.LOCAL_VSCREEN_START"
        private const val ACTION_STOP = "ai.sol.next.LOCAL_VSCREEN_STOP"
        private const val EXTRA_CODE = "result_code"
        private const val EXTRA_DATA = "result_data"

        fun startWithConsent(context: Context, resultCode: Int, data: Intent) {
            if (resultCode != Activity.RESULT_OK) {
                runCatching { (context.applicationContext as? SolNextApp)?.localVirtualScreen?.activateSandboxMode() }
                return
            }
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
            }.onFailure { err ->
                Log.w(TAG_SVC, "startWithConsent failed: ${err.message}")
                runCatching { (context.applicationContext as? SolNextApp)?.localVirtualScreen?.activateSandboxMode() }
            }
        }

        fun stop(context: Context) {
            // Use stopService instead of startService(ACTION_STOP) so stopping from background
            // never triggers BackgroundServiceStartNotAllowedException or FGS timeout crashes.
            runCatching { context.stopService(Intent(context, SolMediaProjectionService::class.java)) }
        }
    }
}
