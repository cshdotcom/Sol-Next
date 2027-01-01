// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next

import ai.sol.next.bg.ISolBgShell
import ai.sol.next.bg.SharedFrameStream
import ai.sol.next.bg.SharedVideoEncoder
import ai.sol.next.bg.SolVirtualDisplay
import ai.sol.next.bridge.LiveScreenWake
import ai.sol.next.canvas.SolCanvasActivity
import ai.sol.next.canvas.rememberMobilePreviewFrames
import android.app.Activity
import android.app.Instrumentation
import android.app.Presentation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.compose.foundation.Image
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

private const val TAG = "SolFpsProbe"

// A real private display owned by the test process. No shell commands, screen
// mirroring, permissions, accessibility service or user activity are required.
private class PrivateOutput(private val dm: DisplayManager, private val pkg: String, private val hz: Int) {
    @Volatile var controls: SharedControlProbe? = null
    var swipeStart = 0L
    var swipeEnd = 0L
    private val current = AtomicReference<VirtualDisplay?>()
    private val binder = Binder()
    fun release() = current.getAndSet(null)?.release()
    val shell = Proxy.newProxyInstance(
        ISolBgShell::class.java.classLoader, arrayOf(ISolBgShell::class.java)
    ) { proxy, method, args ->
        val vd = current.get()
        when (method.name) {
            "asBinder" -> binder
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args[0]
            "toString" -> "PrivateOutput"
            "createDisplay" -> {
                check(vd == null)
                val name = "Codex Go frame test"
                val surface = args[0] as Surface
                val w = args[1] as Int
                val h = args[2] as Int
                val dpi = args[3] as Int
                val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                val created = checkNotNull(if (hz > 0 && Build.VERSION.SDK_INT >= 34) {
                    val config = VirtualDisplayConfig.Builder(name, w, h, dpi)
                        .setSurface(surface).setFlags(flags).setRequestedRefreshRate(hz.toFloat()).build()
                    dm.createVirtualDisplay(config)
                } else dm.createVirtualDisplay(name, w, h, dpi, surface, flags))
                current.set(created)
                created.display.displayId
            }
            "replaceDisplaySurface" -> {
                check(vd != null && args[0] == vd.display.displayId)
                vd.surface = args[1] as Surface?
                true
            }
            "injectMultiTouch" -> {
                val active = controls
                if (active == null || vd == null || args[0] != vd.display.displayId || !vd.display.isValid) false
                else {
                    val start = SystemClock.uptimeMillis()
                    val played = active.play(args[1] as IntArray, args[2] as Long)
                    val end = SystemClock.uptimeMillis()
                    if (played && end - start > swipeEnd - swipeStart) {
                        swipeStart = start
                        swipeEnd = end
                    }
                    played
                }
            }
            "destroyDisplay" -> {
                if (args[0] == vd?.display?.displayId) release()
                null
            }
            "getDisplayRotation" -> vd?.display?.rotation ?: 0
            "topPackageOnDisplay" -> if (vd != null) pkg else ""
            "ping" -> binder.isBinderAlive
            "runShellCommand" -> {
                val cmd = args[0].toString()
                when {
                    cmd.startsWith("__sol_display_health") -> {
                        val display = vd?.display
                        if (display?.isValid != true) "DEAD" else
                            "alive=1;state=${display.state};surf=${if (vd.surface?.isValid == true) 1 else 0};pkg=$pkg"
                    }
                    else -> ""
                }
            }
            else -> when (method.returnType) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 0L
                String::class.java -> ""
                else -> null
            }
        }
    } as ISolBgShell
}

// A single writer per trace. Never take a screenshot, lock, allocate or log
// on the publication thread. Timestamps from separate streams share uptime.
private class Trace {
    private val times = LongArray(24576)
    @Volatile var size = 0
        private set
    fun add(at: Long = SystemClock.uptimeMillis()) {
        val i = size
        if (i < times.size) {
            times[i] = at
            size = i + 1
        }
    }
    fun count(start: Long, end: Long) = (0 until size).count { times[it] in start until end }
    fun latest() = times[size - 1]
    fun minimum(start: Long, end: Long): Int {
        // Sliding half-open windows of exactly one second, including the
        // edges. Counts can only decrease just after an existing timestamp.
        val n = size
        var left = 0
        var right = 0
        var lowest = n
        var cursor = start
        while (cursor <= end - 1000) {
            while (left < n && times[left] < cursor) left++
            while (right < n && times[right] < cursor + 1000) right++
            lowest = minOf(lowest, right - left)
            if (left == n) break
            cursor = times[left] + 1
        }
        return lowest
    }
}

/** Observe only accepted, system-delivered touches on the private Presentation.
 * Delegation preserves the original callback, focus checks and dispatch behavior. */
private class TouchTimes(private val actual: Window.Callback) : Window.Callback by actual {
    val moves = Trace()
    private var down = 0L
    var start = 0L
    var end = 0L
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val now = SystemClock.uptimeMillis()
        val action = event.actionMasked
        val accepted = actual.dispatchTouchEvent(event)
        if (accepted) when (action) {
            MotionEvent.ACTION_DOWN -> down = now
            MotionEvent.ACTION_MOVE -> moves.add(now)
            MotionEvent.ACTION_UP -> {
                if (down > 0 && now - down > end - start) {
                    start = down
                    end = now
                }
                down = 0L
            }
            MotionEvent.ACTION_CANCEL -> down = 0L
        }
        return accepted
    }
}

private fun Window.requestHz(hz: Int) {
    if (hz <= 0) return
    attributes = attributes.apply {
        preferredRefreshRate = hz.toFloat()
        val display = windowManager?.defaultDisplay ?: return@apply
        val current = display.mode
        val exact = display.supportedModes.firstOrNull {
            it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight &&
                kotlin.math.abs(it.refreshRate - hz) < 0.5f
        }
        if (exact != null) preferredDisplayModeId = exact.modeId
    }
}

private fun View.requestHz(hz: Int) {
    if (hz > 0 && Build.VERSION.SDK_INT >= 35) requestedFrameRate = hz.toFloat()
}

// Count only new buffers actually latched by TextureView. The bitmap flow
// can stop entirely while a direct EGL preview is attached.
private class GpuPreview(
    private val vd: SolVirtualDisplay,
    val frames: Trace,
) : TextureView.SurfaceTextureListener {
    private var surface: Surface? = null
    private var latest = Long.MIN_VALUE
    @Volatile var attached = false
        private set

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        val target = Surface(texture)
        surface = target
        attached = vd.attachDirectSurface(target, width, height)
    }
    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
        if (attached) vd.resizeDirectSurface(width, height, surface)
    }
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
        val stamp = texture.timestamp
        if (attached && stamp > latest) {
            latest = stamp
            frames.add()
        }
    }
    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        val target = surface ?: return true
        surface = null
        if (!attached) {
            target.release()
            return true
        }
        attached = false
        vd.detachDirectSurface(target, releaseSurfaceAfterDetach = true) { texture.release() }
        return false
    }
}

// Inspect H.264 NAL types and presentation times on the serial codec callback.
// Keep only scalar counters and local output timestamps, never the bitstream.
private class VideoTrace {
    val frames = Trace()
    val error = AtomicReference<Throwable?>()
    private var lastPts = Long.MIN_VALUE
    private var badPts = 0
    private var bytes = 0L
    private var configs = 0
    private var keys = 0
    private var nalMask = 0

    @Synchronized fun record(packet: SharedVideoEncoder.Packet) {
        val data = packet.bytes
        if (data.isEmpty()) return
        bytes += data.size
        // Android AVC CSD and access units use three- or four-byte start codes.
        var zeros = 0
        for (i in 0 until data.lastIndex) {
            val value = data[i].toInt()
            if (value == 1 && zeros >= 2) nalMask = nalMask or (1 shl (data[i + 1].toInt() and 31))
            zeros = if (value == 0) zeros + 1 else 0
        }
        if (packet.config) {
            configs++
            return
        }
        if (packet.ptsUs <= lastPts) badPts++
        lastPts = packet.ptsUs
        if (packet.keyFrame) keys++
        frames.add()
    }

    @Synchronized fun verify(result: Bundle) {
        // SPS, PPS, IDR. A nonempty file or just CSD is not a video stream.
        val avc = listOf(7, 8, 5).all { nalMask and (1 shl it) != 0 }
        val status = "frames=${frames.size} bytes=$bytes configs=$configs keys=$keys " +
            "non_increasing_pts=$badPts sps_pps_idr=$avc"
        result.putString("video", status)
        Log.i(TAG, "video $status")
        error.get()?.let { throw it }
        check(frames.size > 1 && badPts == 0 && configs > 0 && keys > 0 && avc) { status }
    }
}

// Local age of the newest publication at READ. Consumers can skip old epochs.
// No model, network or accessibility action runs in this measurement.
private class WakeTrace {
    private val ages = LongArray(16384)
    private var count = 0
    suspend fun watch(stream: SharedFrameStream) {
        val wake = LiveScreenWake(true, SystemClock::uptimeMillis,
            { stream.frameEpoch }, { stream.lastUiUptimeMs }, stream::awaitUpdate)
        var previous = stream.frameEpoch
        var cursor = stream.lastUiUptimeMs
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            if (wake.next(previous, cursor) != LiveScreenWake.Trigger.READ) continue
            cursor = stream.lastUiUptimeMs
            val epoch = stream.frameEpoch
            if (epoch <= previous) continue
            previous = epoch
            val published = stream.lastPublicationMs
            val now = SystemClock.uptimeMillis()
            if (published in 1L..now && count < ages.size) ages[count++] = now - published
        }
    }
    fun report(result: Bundle) {
        check(count > 0) { "No live frame woke the local monitor" }
        val sorted = ages.copyOf(count).apply { sort() }
        val status = "reads=$count p50_ms=${sorted[(count - 1) / 2]} " +
            "p95_ms=${sorted[(95 * count - 1) / 100]} max_ms=${sorted.last()}"
        Log.i(TAG, "wake $status")
        result.putString("wake", status)
    }
}

private class Motion(context: Context) : View(context), Choreographer.FrameCallback {
    private val vsync = Choreographer.getInstance()
    private val paint = Paint().apply { color = 0xfffaf074.toInt() }
    val draws = Trace()
    private var interval = -1L
    private var step = 0

    fun change(delayMs: Long) {
        vsync.removeFrameCallback(this)
        interval = delayMs
        if (interval >= 0) vsync.postFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (interval < 0) return
        step++
        invalidate()
        if (interval == 0L) vsync.postFrameCallback(this)
        else vsync.postFrameCallbackDelayed(this, interval)
    }

    fun pulse() {
        check(interval < 0)
        step++
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xff164a86.toInt())
        val x = ((step * 17) % width.coerceAtLeast(1)).toFloat()
        canvas.drawRect(x, 0f, x + width / 6f, height.toFloat(), paint)
        draws.add()
    }
}

// am instrument -w -e sharedFps true ai.sol.next.aurora.test/ai.sol.next.MobileBrowserProbe
// Optional: -e sharedWidth 720 -e sharedHz 144 -e sharedSeconds 12
//           -e sharedGpu true -e sharedVideo true -e sharedWake true -e sharedPulse true
//           -e sharedControl true -e sharedControlTrials 20 [-e sharedSystemInput true]
//           -e sharedPlayer true [-e sharedVideo true -e sharedDecode true]
internal fun Instrumentation.verifySharedFps(options: Bundle, result: Bundle) {
    val width = options.getString("sharedWidth", "1080").toInt()
    val hz = options.getString("sharedHz", "0").toInt()
    val seconds = options.getString("sharedSeconds", "30").toInt()
    val expanded = options.getString("sharedCollapsed") != "true"
    val player = options.getString("sharedPlayer") == "true"
    val gpu = player || options.getString("sharedGpu") == "true"
    val render = !gpu && options.getString("sharedRender") == "true"
    val encode = options.getString("sharedEncode") == "true"
    val video = options.getString("sharedVideo") == "true"
    val decode = options.getString("sharedDecode") == "true"
    require(!decode || video) { "sharedDecode requires sharedVideo" }
    val wake = options.getString("sharedWake") != "false"
    val push = options.getString("sharedPush") == "true"
    require(width in setOf(360, 540, 720, 1080))
    require(hz in setOf(0, 60, 90, 120, 144) && seconds in 2..90)
    val dm = checkNotNull(targetContext.getSystemService(DisplayManager::class.java))
    val output = PrivateOutput(dm, targetContext.packageName, hz)
    val height = width * 20 / 9
    val sourceSize = "${width}x$height"
    var screen: SolVirtualDisplay? = null
    var feed: SharedFrameStream? = null
    var presentation: Presentation? = null
    var drawing: Motion? = null
    var host: Activity? = null
    val painted = Trace()
    val decoded = Trace()
    var receiver: SharedVideoReceiver? = null
    var mini: ai.sol.next.canvas.SharedVideoView? = null
    val miniVisible = java.util.concurrent.atomic.AtomicBoolean()

    // Propagate failures to Instrumentation instead of crashing the UI thread.
    fun main(block: () -> Unit) {
        var failure: Throwable? = null
        runOnMainSync { runCatching(block).exceptionOrNull()?.let { failure = it } }
        failure?.let { throw it }
    }
    try {
        val vd = SolVirtualDisplay(output.shell, width, height, width * 7 / 18, dm)
        screen = vd
        val display = checkNotNull(dm.getDisplay(vd.displayId))
        check(vd.bufferWidth == width && vd.bufferHeight == height) { "Capture size changed from $sourceSize" }
        val stream = SharedFrameStream(vd, targetContext.packageName)
        feed = stream
        vd.applyMobilePreviewDemand(visible = true, interactive = expanded)
        if (render || gpu || encode || video || push) {
            val app = targetContext.applicationContext as SolNextApp
            check(android.os.Build.MODEL.startsWith("sdk_gphone") && app.auth.account.value == null)
        }
        if (render || gpu) {
            val app = targetContext.applicationContext as SolNextApp
            val activity = startActivitySync(Intent(app, SolCanvasActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            host = activity
            main {
                activity.window.requestHz(hz)
                if (gpu) return@main // Attach the Surface only after the first full capture.
                // Exercise the production Compose painter on the main display.
                // Count new bitmaps drawn, not recompositions or repeated vsyncs.
                var last: Bitmap? = null
                val panel = ComposeView(activity)
                panel.requestHz(hz)
                panel.setContent {
                    val frames = rememberMobilePreviewFrames(vd.liveFrames)
                    if (frames.dimensions.width > 0) {
                        // An outer draw modifier can stay cached while Image's
                        // inner graphics layer redraws. Observe the painter itself.
                        val delegate = frames.painter()
                        val observed = remember(delegate) {
                            object : Painter() {
                                override val intrinsicSize = delegate.intrinsicSize
                                override fun DrawScope.onDraw() {
                                    val bitmap = vd.liveFrames.value
                                    val destination = size
                                    with(delegate) { draw(destination) }
                                    if (bitmap != null && bitmap !== last) {
                                        last = bitmap
                                        painted.add()
                                    }
                                }
                            }
                        }
                        Image(painter = observed, contentDescription = null, contentScale = ContentScale.Fit)
                    }
                }
                val w = if (expanded) activity.resources.displayMetrics.widthPixels else 240
                activity.addContentView(panel, ViewGroup.LayoutParams(w, w * 20 / 9))
            }
        }
        val previews = if (gpu) painted else Trace()
        val arrivals = Trace()
        val regressions = mutableListOf<String>()
        runBlocking {
            val show = launch(Dispatchers.Unconfined) {
                if (!gpu) vd.liveFrames.collect { if (it != null) previews.add() }
            }
            val capture = launch(Dispatchers.Unconfined) {
                var previous = stream.frameEpoch
                vd.frameSequence.collect {
                    val epoch = stream.frameEpoch
                    if (epoch > previous) arrivals.add()
                    previous = epoch
                }
            }
            try {
                main {
                    val dialog = Presentation(targetContext, display)
                    presentation = dialog
                    val view = Motion(dialog.context)
                    view.requestHz(hz)
                    drawing = view
                    dialog.setContentView(view)
                    dialog.window?.requestHz(hz)
                    dialog.show()
                }
                val view = checkNotNull(drawing)
                val deadline = SystemClock.uptimeMillis() + 8_000
                while ((stream.lastPublicationMs == 0L || (!gpu && previews.size == 0) || (render && painted.size == 0)) &&
                    SystemClock.uptimeMillis() < deadline) {
                    // Promotion may have happened after a static Presentation's first draw.
                    if (player) main { view.pulse() }
                    SystemClock.sleep(if (player) 60L else 20L)
                }
                check(stream.lastPublicationMs > 0 && (gpu || previews.size > 0) && view.draws.size > 0 && (!render || painted.size > 0)) {
                    "First frame missing draws=${view.draws.size} epoch=${stream.frameEpoch} previews=${previews.size}"
                }
                val packets = VideoTrace()
                if (video) {
                    if (decode) {
                        receiver = SharedVideoReceiver(width, height) { decoded.add() }
                    }
                    val encoder = checkNotNull(stream.openVideo(
                        allowSoftware = true,
                        onError = { failure -> packets.error.compareAndSet(null, failure) },
                        onPacket = { packets.record(it); receiver?.offer(it) },
                    )) { "No AVC encoder could be opened for the test display" }
                    check(encoder.width == width && encoder.height == height) {
                        "AVC size mismatch: source=$sourceSize encoded=${encoder.width}x${encoder.height}"
                    }
                    val description = "codec=${encoder.codecName} hardware=${encoder.hardware} " +
                        "size=${encoder.width}x${encoder.height} target_fps=${encoder.fps} source=$sourceSize"
                    result.putString("encoder", description)
                    Log.i(TAG, description)
                    encoder.requestKeyFrame()
                }
                if (player) {
                    val activity = checkNotNull(host)
                    main {
                        val clip = ai.sol.next.canvas.SharedVideoView(activity, stream, true, miniVisible::set)
                        // The observer reports successful GPU swaps, not panel scan-out.
                        var latest = Long.MIN_VALUE
                        clip.frameObserver = { nano ->
                            if (nano > latest && nano <= System.nanoTime()) {
                                val ageMs = (System.nanoTime() - nano) / 1_000_000L
                                painted.add(SystemClock.uptimeMillis() - ageMs)
                                latest = nano
                            }
                        }
                        clip.requestHz(hz)
                        mini = clip
                        activity.addContentView(clip, ViewGroup.LayoutParams(240, 533))
                    }
                    val end = SystemClock.uptimeMillis() + 4000L
                    while ((!miniVisible.get() || painted.size == 0) && SystemClock.uptimeMillis() < end) {
                        main { view.pulse() }
                        SystemClock.sleep(60)
                    }
                    check(miniVisible.get() && painted.size > 0) { "No native preview swap" }
                    main {
                        val clip = checkNotNull(mini)
                        val size = clip.holder.surfaceFrame
                        check(clip.nativeStream && size.width() == width && size.height() == height) {
                            "Native surface mismatch: source=$sourceSize surface=$size direct=${clip.nativeStream}"
                        }
                    }
                } else if (gpu) {
                    // A 60 Hz device normally stays on the CPU path until a GPU
                    // sink is requested. Exercise the same on-demand promotion.
                    if (!vd.supportsDirectGpuSurface()) checkNotNull(vd.videoSource(stream))
                    val preview = GpuPreview(vd, painted)
                    val activity = checkNotNull(host)
                    main {
                        val w = if (expanded) activity.resources.displayMetrics.widthPixels else 240
                        val surfaceView = TextureView(activity).apply { surfaceTextureListener = preview }
                        surfaceView.requestHz(hz)
                        activity.addContentView(surfaceView, ViewGroup.LayoutParams(w, w * 20 / 9))
                    }
                    val attachDeadline = SystemClock.uptimeMillis() + 4000L
                    while (!preview.attached && SystemClock.uptimeMillis() < attachDeadline) SystemClock.sleep(20)
                    check(preview.attached) { "Direct GPU surface unavailable, tee=${vd.supportsDirectGpuSurface()}" }
                    // Give the new consumer one actual frame before the idle segment.
                    main { view.invalidate() }
                    while (painted.size == 0 && SystemClock.uptimeMillis() < attachDeadline) SystemClock.sleep(20)
                    check(painted.size > 0) { "No GPU buffer latched after preview attachment" }
                }
                val refresh = "requested_hz=$hz display_hz=${display.refreshRate} target_hz=${vd.sharedTargetHz} " +
                    "host_hz=${dm.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.refreshRate}"
                result.putString("refresh", refresh)
                Log.i(TAG, "display=${vd.displayId} width=$width hz=${display.refreshRate} " +
                    "first_publish_ms=${stream.lastPublicationMs} expanded=$expanded render=${render || gpu} " +
                    "encode=$encode gpu=$gpu video=$video $refresh")
                fun phase(label: String, seconds: Int, interval: Long) {
                    var start = 0L
                    main { start = SystemClock.uptimeMillis(); view.change(interval) }
                    var last = start
                    val initial = stream.frameEpoch
                    var epoch = initial
                    var draws = view.draws.size
                    var visible = previews.size
                    var renders = painted.size
                    var emitted = packets.frames.size
                    var received = decoded.size
                    Log.i(TAG, "phase=$label start_ms=$start seconds=$seconds")
                    for (i in 1..seconds) {
                        val next = start + i * 1000L
                        SystemClock.sleep((next - SystemClock.uptimeMillis()).coerceAtLeast(0L))
                        val now = SystemClock.uptimeMillis()
                        val actual = stream.frameEpoch
                        val drawn = view.draws.size
                        val shown = previews.size
                        val rendered = painted.size
                        val out = packets.frames.size
                        val rx = decoded.size
                        Log.i(TAG, "phase=$label sec=$i uptime_ms=$now duration_ms=${now-last} " +
                            "draws=${drawn-draws} captured=${actual-epoch} previews=${shown-visible} " +
                            "fps=${stream.fps.value} publish_ms=${stream.lastPublicationMs} " +
                            "painted=${rendered-renders} pace=${stream.rate.value.pace} video=${out-emitted} " +
                            "decoded=${rx-received} player_fps=${stream.videoFps.value}")
                        received = rx
                        packets.error.get()?.let { throw it }
                        emitted = out
                        renders = rendered
                        check(vd.aliveCached && display.isValid && !vd.isSecureProtected) { "Invalid test display" }
                        epoch = actual
                        draws = drawn
                        visible = shown
                        last = now
                    }
                    val stop = start + seconds * 1000L
                    val sourceMin = view.draws.minimum(start, stop)
                    val captureMin = arrivals.minimum(start, stop)
                    val previewMin = previews.minimum(start, stop)
                    val paintMin = if (render || gpu) painted.minimum(start, stop) else -1
                    val videoMin = if (video) packets.frames.minimum(start, stop) else -1
                    val videoCount = packets.frames.count(start, stop)
                    val status = "min_draw=$sourceMin min_observed=$captureMin min_preview=$previewMin min_painted=$paintMin " +
                        "epochs=${epoch-initial} start_ms=$start end_ms=$stop min_video=$videoMin video_frames=$videoCount " +
                        "video_fps=${videoCount.toDouble()/seconds} preview_frames=${previews.count(start, stop)} " +
                        "source_frames=${view.draws.count(start, stop)} painted_frames=${painted.count(start, stop)} " +
                        "decoded=${decoded.count(start, stop)} min_decoded=${decoded.minimum(start, stop)} " +
                        "gpu_swaps=${if (player) painted.count(start, stop) else -1}"
                    result.putString(label, status)
                    Log.i(TAG, "phase=$label $status")
                    // This is a stall check, not certification of the requested rate.
                    if (interval == 0L && minOf(sourceMin, captureMin, previewMin) < 10) regressions += label
                    if (render && interval == 0L && paintMin < 10) regressions += "paint-$label"
                    if (video && interval == 0L && videoMin < 10) regressions += "video-$label"
                    if (decode && interval == 0L && decoded.minimum(start, stop) == 0) regressions += "decode-$label"
                    if (interval > 0L && (epoch == initial || previewMin == 0)) regressions += label
                }
                phase("still", 3, -1)
                // While the synthetic scene moves, optionally exercise the local
                // full-resolution copy and JPEG path. Discard every encoding.
                val encoded = Trace()
                val reader = if (encode) launch(Dispatchers.Default) {
                    while (isActive) {
                        val start = SystemClock.uptimeMillis()
                        check(!vd.captureJpegBase64(76, 960).isNullOrEmpty())
                        encoded.add()
                        delay((start + 100L - SystemClock.uptimeMillis()).coerceAtLeast(1))
                    }
                } else null
                val wakeTrace = WakeTrace()
                val monitor = if (wake) launch(Dispatchers.IO) { wakeTrace.watch(stream) } else null
                val notifications = if (push) SharedSignalProbe() else null
                val consumer = notifications?.let { probe -> launch(Dispatchers.Default) { probe.run(vd, stream) } }
                try {
                    phase("motion", seconds, 0)
                } finally {
                    monitor?.cancelAndJoin()
                    reader?.cancelAndJoin()
                    consumer?.cancelAndJoin()
                }
                notifications?.report(result)
                if (wake) wakeTrace.report(result)
                if (encode) {
                    check(encoded.size > 0)
                    result.putInt("encoded", encoded.size)
                }
                phase("slow", 4, 200)
                phase("resume", 5, 0)
                main { view.change(-1) }
                // Allow the production logger to drain its last interval.
                SystemClock.sleep(1200)
                if (options.getString("sharedPulse") == "true") {
                    // With continuous motion stopped, an isolated redraw can be paired
                    // to one publication. Discard ambiguous pairs instead of guessing.
                    val samples = mutableListOf<Long>()
                    repeat(20) {
                        val epoch = stream.frameEpoch
                        val drawn = view.draws.size
                        main { view.pulse() }
                        val until = SystemClock.uptimeMillis() + 250L
                        while (SystemClock.uptimeMillis() < until &&
                            (view.draws.size <= drawn || stream.frameEpoch <= epoch ||
                                stream.lastPublicationMs < view.draws.latest())) SystemClock.sleep(1L)
                        val age = stream.lastPublicationMs - view.draws.latest()
                        if (view.draws.size == drawn + 1 && stream.frameEpoch == epoch + 1 && age >= 0) {
                            samples += age
                        }
                        SystemClock.sleep(60)
                    }
                    check(samples.isNotEmpty()) { "Could not isolate a redraw and publication" }
                    samples.sort()
                    val n = samples.size
                    val status = "pairs=$n rejected=${20 - n} p50_ms=${samples[(n - 1) / 2]} " +
                        "p95_ms=${samples[(95 * n - 1) / 100]} max_ms=${samples.last()}"
                    result.putString("drawToPublish", status)
                    Log.i(TAG, "drawToPublish $status")
                }
                if (options.getString("sharedControl") == "true") {
                    val dialog = checkNotNull(presentation)
                    val system = options.getString("sharedSystemInput") == "true"
                    val probe = SharedControlProbe(this@verifySharedFps, dialog, vd, stream, system,
                        animated = options.getString("sharedControlMotion") == "true",
                        dragMs = options.getString("sharedDragMs", "4000").toLong())
                    val window = checkNotNull(dialog.window)
                    val previous = checkNotNull(window.callback)
                    val touches = if (system) TouchTimes(previous) else null
                    if (touches != null) main { window.callback = touches }
                    output.controls = probe
                    val start = SystemClock.uptimeMillis()
                    val stop: Long
                    try {
                        probe.run(options.getString("sharedControlTrials", "20").toInt(), result,
                            sustained = options.getString("sharedControlMinute") == "true")
                        stop = SystemClock.uptimeMillis()
                    } finally {
                        output.controls = null
                        main {
                            if (touches != null && window.callback === touches) window.callback = previous
                            dialog.setContentView(view)
                            view.pulse()
                        }
                    }
                    // The whole control phase contains quiet waits between taps. Report
                    // continuous dragging separately. Never attribute a MOVE to playback.
                    fun reportInterval(key: String, begin: Long, end: Long, clock: String) {
                        val span = end - begin
                        check(span >= 1000L) { "$key has no continuous interval" }
                        fun counts(a: Long, b: Long): String =
                            "captured=${arrivals.count(a,b)} preview=${previews.count(a,b)} " +
                                "gpu_swaps=${if (player) painted.count(a,b) else -1} " +
                                "video=${packets.frames.count(a,b)} decoded=${decoded.count(a,b)} " +
                                "system_moves=${touches?.moves?.count(a,b) ?: -1}"
                        val summary = "clock=$clock start_ms=$begin end_ms=$end duration_ms=$span " +
                            counts(begin, end) + " min_preview=${previews.minimum(begin, end)} " +
                            "min_video=${packets.frames.minimum(begin, end)} min_decoded=${decoded.minimum(begin, end)}"
                        result.putString(key, summary)
                        Log.i(TAG, "$key $summary")
                        var a = begin
                        var tick = 0
                        while (a < end) {
                            val b = minOf(a + 1000L, end)
                            Log.i(TAG, "$key sec=${++tick} duration_ms=${b-a} ${counts(a,b)}")
                            a = b
                        }
                    }
                    reportInterval("controlVideo", start, stop, "all_actions")
                    val received = touches != null && touches.end - touches.start >= 1000L
                    val swipeStart = if (received) checkNotNull(touches).start else output.swipeStart
                    val swipeEnd = if (received) checkNotNull(touches).end else output.swipeEnd
                    reportInterval("controlSwipeVideo", swipeStart, swipeEnd, if (received) "window" else "dispatch")
                    if (player) check(painted.count(swipeStart, swipeEnd) > 0) { "No GPU swaps during control" }
                    if (video) check(packets.frames.count(swipeStart, swipeEnd) > 0) { "No AVC frames during control" }
                    if (decode) check(decoded.count(swipeStart, swipeEnd) > 0) { "No decoded frames during control" }
                    if (options.getString("sharedCycle") == "true") {
                        val beforeRestore = stream.frameEpoch
                        val deadline = SystemClock.uptimeMillis() + 1500L
                        var restored = false
                        while (SystemClock.uptimeMillis() < deadline) {
                            main {
                                restored = view.isAttachedToWindow && view.isLaidOut
                                if (restored) view.pulse()
                            }
                            if (restored && stream.frameEpoch > beforeRestore) break
                            SystemClock.sleep(30)
                        }
                        check(restored && stream.frameEpoch > beforeRestore) { "Animation view not restored after control" }
                    }
                }
                if (video) packets.verify(result)
                if (player) {
                    main {
                        val clip = checkNotNull(mini)
                        val size = clip.holder.surfaceFrame
                        check(miniVisible.get() && clip.nativeStream &&
                            size.width() == width && size.height() == height) { "Native surface dropped out or resized" }
                    }
                    result.putString("player", "real_view=true native=true surface=$sourceSize " +
                        "measurement=egl_swap gpu_swaps=${painted.size}")
                }
                if (options.getString("sharedCycle") == "true") {
                    SystemClock.sleep(100)
                    val initial = stream.frameEpoch
                    val started = SystemClock.uptimeMillis()
                    val wait = ai.sol.next.bg.VirtualFrameWait(1100L, SystemClock::uptimeMillis)
                    vd.requestStaticSharedFrame(initial, wait) { true }
                    while (stream.frameEpoch == initial && wait.remaining() > 0) SystemClock.sleep(2)
                    check(stream.frameEpoch > initial) { "Static screen failed to recompose" }
                    val refreshMs = SystemClock.uptimeMillis() - started
                    stream.close()
                    val deadline = SystemClock.uptimeMillis() + 1800
                    while (vd.supportsDirectGpuSurface() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(5)
                    check(!vd.supportsDirectGpuSurface()) { "GPU share did not detach" }
                    SystemClock.sleep(180)
                    val before = vd.frameEpoch
                    val lastPacket = packets.frames.size
                    main { view.pulse() }
                    SystemClock.sleep(450)
                    check(vd.frameEpoch > before) { "CPU reader did not resume" }
                    check(packets.frames.size == lastPacket) { "Encoder delivered after close" }
                    result.putString("cycle", "refresh_ms=$refreshMs reader_restored=true after_close_packets=0")
                }
                receiver?.let { rx ->
                    stream.close()
                    val r = rx.finish()
                    result.putString("decoded", "frames=${r.frames} changes=${r.changes} dropped=${r.dropped} " +
                        "bad_pts=${r.badPts} first_ms=${r.firstMs} p95_ms=${r.p95Ms} " +
                        "visible=${r.width}x${r.height} ${r.layout} error=${r.error}")
                    check(r.error == null && r.frames > 1 && r.changes > 0 && r.badPts == 0 &&
                        r.width == width && r.height == height) { "Invalid decoded picture sequence: $r" }
                }
                check(regressions.isEmpty()) { "Insufficient frames in $regressions. Compare draws and publications." }
                result.putString("sharedFps", "OK")
            } finally {
                show.cancelAndJoin()
                capture.cancelAndJoin()
            }
        }
    } finally {
        try {
            main { drawing?.change(-1); mini?.dispose(); presentation?.dismiss(); host?.finish() }
        } finally {
            feed?.close()
            receiver?.close()
            try { screen?.destroy() } finally { output.release() }
        }
    }
}
