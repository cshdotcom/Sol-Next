/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.IInterface
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.PersistableBundle
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.lang.reflect.Method
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** One asynchronous display clock sample per drag. Never block the first
 * DOWN on a frame callback, including when the host display is asleep. */
internal fun playDisplayTouch(
    handler: Handler, plan: SolTouchTimeline.Plan, owns: () -> Boolean,
    hz: Int, smooth: Boolean = false, dispatch: (SolTouchTimeline.Event) -> Boolean,
): Boolean {
    val hint = AtomicLong()
    if (plan.paths.any { it.points.size >= 2 && it.end - it.start >= 100L }) {
        handler.post {
            runCatching {
                android.view.Choreographer.getInstance().postFrameCallback { hint.set(it) }
            }
        }
    }
    return SolTouchTimeline.playRealtime(plan, owns, hz, smooth, hint::get, dispatch)
}

/** Bind the target in the framework constructor. Never create a default-display
 * event if a virtual display cannot be addressed. */
@androidx.annotation.RequiresApi(34)
internal fun obtainDisplayTouch(
    displayId: Int, downTime: Long, eventTime: Long, action: Int, count: Int,
    properties: Array<MotionEvent.PointerProperties>, coords: Array<MotionEvent.PointerCoords>,
): MotionEvent? {
    if (displayId <= Display.DEFAULT_DISPLAY || count !in 1..5 ||
        count > properties.size || count > coords.size) return null
    return MotionEvent.obtain(downTime, eventTime, action, count, properties, coords,
        0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, displayId, 0, MotionEvent.CLASSIFICATION_NONE)
}

/** One scratch buffer per gesture or locked session. MotionEvent copies the
 * first count entries. Never share these arrays between displays or senders. */
private class TouchBuffer(private val displayId: Int, capacity: Int, size: Float, diameter: Float) {
    private val properties = Array(capacity) {
        MotionEvent.PointerProperties().apply { toolType = MotionEvent.TOOL_TYPE_FINGER }
    }
    private val coords = Array(capacity) {
        MotionEvent.PointerCoords().also { it.size = size; it.touchMajor = diameter; it.touchMinor = diameter }
    }

    fun set(index: Int, id: Int, x: Float, y: Float, pressure: Float) {
        properties[index].id = id
        val point = coords[index]
        point.x = x
        point.y = y
        point.pressure = pressure
    }

    fun event(downTime: Long, eventTime: Long, action: Int, count: Int): MotionEvent {
        check(displayId > Display.DEFAULT_DISPLAY && count in 1..properties.size)
        return if (Build.VERSION.SDK_INT >= 34) {
            checkNotNull(obtainDisplayTouch(displayId, downTime, eventTime, action, count, properties, coords))
        } else {
            // injectTouch binds the legacy event immediately before dispatch.
            MotionEvent.obtain(downTime, eventTime, action, count, properties, coords,
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        }
    }
}

/** The timed Process.waitFor on some devices polls at ~100 ms. Drain the pipe and wait
 * for exit together, with one deadline on the caller. Never parse a partial dump. */
internal fun readWindowDump(proc: java.lang.Process, timeoutMs: Long): Pair<Int, String> {
    val read = FutureTask<Pair<Int, String>> {
        val dump = proc.inputStream.bufferedReader().use { it.readText() }
        proc.waitFor() to dump
    }
    return try {
        proc.outputStream.close()
        Thread(read, "SolWindowDump").apply { isDaemon = true }.start()
        read.get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        -1 to ""
    } catch (_: Exception) {
        -1 to ""
    } finally {
        read.cancel(true)
        runCatching { if (proc.isAlive) proc.destroyForcibly() }
        runCatching { proc.inputStream.close() }
        runCatching { proc.errorStream.close() }
    }
}

/**
 * Request the same "window windows" dump as dumpsys, without forking twice per
 * frame. Only the system service handle is reused. Each probe requires a new
 * complete dump, including EOF and successful completion of the Binder call.
 */
private object WindowSnapshot {
    // A wedged system service must not create an unbounded queue of stale probes.
    private val writers = ThreadPoolExecutor(0, 4, 15, TimeUnit.SECONDS, SynchronousQueue<Runnable>(),
        java.util.concurrent.ThreadFactory { job -> Thread(job, "SolWindowProbe").apply { isDaemon = true } })

    fun read(window: IBinder, timeoutMs: Long): String {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        val (input, output) = ParcelFileDescriptor.createPipe()
        input.use {
            val writer = try {
                writers.submit(Runnable { output.use { window.dump(it.fileDescriptor, arrayOf("windows")) } })
            } catch (e: Exception) {
                output.close()
                throw e
            }
            // The worker owns the write end even after timeout. Closing only the
            // read end unblocks a late producer without racing Binder's use of the fd.
            val poll = arrayOf(StructPollfd().apply {
                fd = input.fileDescriptor
                events = OsConstants.POLLIN.toShort()
            })
            val bytes = ByteArrayOutputStream(64 * 1024)
            val chunk = ByteArray(16 * 1024)
            while (true) {
                val remaining = deadline - SystemClock.uptimeMillis()
                check(remaining > 0 && Os.poll(poll, remaining.toInt()) > 0)
                val n = Os.read(input.fileDescriptor, chunk, 0, chunk.size)
                if (n == 0) break
                check(n > 0 && bytes.size() + n <= 8 * 1024 * 1024)
                bytes.write(chunk, 0, n)
            }
            writer.get((deadline - SystemClock.uptimeMillis()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            return bytes.toString("UTF-8")
        }
    }
}

/**
 * Clean-slate Android 16/17 Background Virtual Display Shell Service running inside `app_process` (`uid 2000`).
 *
 * Capabilities:
 * - Creates isolated `"sol-next-bg"` VirtualDisplays with full Android 16/17 trusted/own-focus/no-steal flags
 *   (and automatic retry without trusted flags if `SecurityException` occurs).
 * - Keeps the virtual display awake via per-display `IPowerManager.userActivity` without touching Display 0.
 * - Sets isolated hide-IME policy (`DISPLAY_IME_POLICY_HIDE = 2`) and fullscreen windowing mode so
 *   operating the virtual display NEVER steals, moves, or collapses Display 0's soft keyboard!
 * - Launches apps, components, and URIs directly onto the virtual display without stealing Display 0.
 * - Injects touch taps, curved strokes, targeted keys, and ASCII/Unicode text cleanly onto the virtual display.
 * - Dumps live UI hierarchy / top package and moves the running background task onto Display 0 on demand.
 */
class SolBgShellService(
    private val allowedUid: Int,
) : ISolBgShell.Stub() {
    private val context: Context = SolShellContext.create()
    private val callAudio: SolShellCallAudio = SolShellCallAudio(context)
    private val shellUiTree: SolShellUiTree = SolShellUiTree()
    private val displays = HashMap<Int, VirtualDisplay>()
    private val displaySurfaces = HashMap<Int, Surface>()
    private val virtualDisplaySeq = AtomicInteger(0)
    private val createDisplayLock = Any()
    private val displayFlagsByDisplay = ConcurrentHashMap<Int, Int>()
    private val displaySpecsByDisplay = ConcurrentHashMap<Int, Triple<Int, Int, Int>>()
    private val displayPausedBySystem = ConcurrentHashMap<Int, Boolean>()
    private val displayGroupByDisplay = ConcurrentHashMap<Int, Int>()
    private val perDisplayWakeLockTokens = ConcurrentHashMap<Int, IBinder>()
    private val virtualAudio by lazy {
        SolShellVirtualAudio(context, allowedUid, ::ownDisplay, ::audioTasks) { shWithTimeout(1L, *it) }
    }
    private val shellPartialWakeLockLock = Any()
    private val wakeLeases = DisplayWakeLeases()
    private var shellPartialWakeLockToken: IBinder? = null
    private val legacyFocusSnapLock = Any()
    private val displayFocusRecovery = DisplayFocusRecovery()
    // A process death or lost Binder reply cannot suppress Display-0 recovery indefinitely.
    private data class SkydiveInputGuard(val untilMs: Long, val taskId: Int?, val imeVisible: Boolean)
    private val skydiveInputUntil = ConcurrentHashMap<Int, SkydiveInputGuard>()
    private fun skydiveInputActive(): Boolean {
        val now = SystemClock.uptimeMillis()
        return skydiveInputUntil.values.any { it.untilMs > now }
    }
    private val lastAntiFreezeAtByPkg = ConcurrentHashMap<String, Long>()
    private val vdCallbackThread = HandlerThread("sol-next-vd-cb").apply { start() }
    private val vdCallbackHandler = Handler(vdCallbackThread.looper)
    private val liveTouchSessions = ConcurrentHashMap<Int, LiveTouchSession>()
    private val directTouchSessions = ConcurrentHashMap<Int, DirectTouchSession>()
    private val lastTopPkgByDisplay = ConcurrentHashMap<Int, String>()
    private val lastDumpsysAtByDisplay = ConcurrentHashMap<Int, Long>()
    private val awakeTasks = ConcurrentHashMap<Int, ScheduledFuture<*>>()
    private val awakeScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "sol-next-bg-awake").apply { isDaemon = true }
    }
    // Dedicated scheduler strictly for OEM anti-freeze shell keepalives (never blocks DirectTouchSession or awakeScheduler!)
    private val antiFreezeScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "sol-next-bg-antifreeze").apply { isDaemon = true }
    }
    private val postLaunchFocusGuardTasks = ConcurrentHashMap<Int, List<ScheduledFuture<*>>>()
    @Volatile
    private var antiFreezeFuture: ScheduledFuture<*>? = null
    private val clipLock = Any()
    private val selfOtaInstallInFlight = AtomicBoolean(false)
    private val myUser: Int = allowedUid / PER_USER_RANGE
    // Mobile tasks own only their explicitly created surfaces. A launch on another
    // display is a failed launch, never consent to move an existing Android task.
    private val mobileIsolation = ai.sol.next.BuildConfig.SOL_CODEX_MOBILE

    @SuppressLint("PrivateApi")
    private val displayManager: DisplayManager =
        DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
            .apply { isAccessible = true }
            .newInstance(context)

    @get:SuppressLint("PrivateApi")
    private val taskManager: Any? by lazy {
        runCatching {
            Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
        }.getOrNull()
    }

    // Retain reflection metadata only. Foreground tasks, users and displays
    // are always resolved with a fresh system query, including before input.
    private val displayTasks by lazy { taskManager?.let { DisplayTaskReader(it, taskInfoClass) } }
    private val taskTopActivity by lazy { taskInfoClass.getField("topActivity") }
    private val taskBaseActivity by lazy { taskInfoClass.getField("baseActivity") }

    @get:SuppressLint("PrivateApi")
    private val powerManagerService: Any? by lazy {
        runCatching {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "power") as IBinder
            Class.forName("android.os.IPowerManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val powerUserActivity4Arg: Method? by lazy {
        runCatching {
            powerManagerService?.javaClass?.methods?.firstOrNull { m ->
                m.name == "userActivity" &&
                    m.parameterTypes.size == 4 &&
                    m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    m.parameterTypes[1] == Long::class.javaPrimitiveType &&
                    m.parameterTypes[2] == Int::class.javaPrimitiveType &&
                    m.parameterTypes[3] == Int::class.javaPrimitiveType
            }
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val powerUserActivity3Arg: Method? by lazy {
        runCatching {
            powerManagerService?.javaClass?.methods?.firstOrNull { m ->
                m.name == "userActivity" &&
                    m.parameterTypes.size == 3 &&
                    m.parameterTypes[0] == Long::class.javaPrimitiveType &&
                    m.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    m.parameterTypes[2] == Int::class.javaPrimitiveType
            }
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val powerWakeUpMethod: Method? by lazy {
        runCatching {
            val methods = powerManagerService?.javaClass?.methods ?: return@runCatching null
            methods.firstOrNull { m ->
                m.name == "wakeUp" &&
                    m.parameterTypes.size == 4 &&
                    m.parameterTypes[0] == Long::class.javaPrimitiveType &&
                    m.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    m.parameterTypes[2] == String::class.java &&
                    m.parameterTypes[3] == String::class.java
            } ?: methods.firstOrNull { m ->
                m.name == "wakeUp" &&
                    m.parameterTypes.size == 3 &&
                    m.parameterTypes[0] == Long::class.javaPrimitiveType &&
                    m.parameterTypes[1] == String::class.java &&
                    m.parameterTypes[2] == String::class.java
            }
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val powerWakeUpWithDisplayIdMethod: Method? by lazy {
        runCatching {
            powerManagerService?.javaClass?.methods?.firstOrNull { m ->
                m.name == "wakeUpWithDisplayId" &&
                    m.parameterTypes.size == 5 &&
                    m.parameterTypes[0] == Long::class.javaPrimitiveType &&
                    m.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    m.parameterTypes[2] == String::class.java &&
                    m.parameterTypes[3] == String::class.java &&
                    m.parameterTypes[4] == Int::class.javaPrimitiveType
            }
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val powerAcquireWakeLock8Arg: Method? by lazy {
        runCatching {
            powerManagerService?.javaClass?.methods?.firstOrNull { m ->
                m.name == "acquireWakeLock" &&
                    m.parameterTypes.size == 8 &&
                    m.parameterTypes[0] == IBinder::class.java &&
                    m.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    m.parameterTypes[6] == Int::class.javaPrimitiveType
            }
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val powerAcquireWakeLock7Arg: Method? by lazy {
        runCatching {
            powerManagerService?.javaClass?.methods?.firstOrNull { m ->
                m.name == "acquireWakeLock" &&
                    m.parameterTypes.size == 7 &&
                    m.parameterTypes[0] == IBinder::class.java &&
                    m.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    m.parameterTypes[6] == Int::class.javaPrimitiveType
            }
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val powerAcquireWakeLock6Arg: Method? by lazy {
        runCatching {
            powerManagerService?.javaClass?.methods?.firstOrNull { m ->
                m.name == "acquireWakeLock" &&
                    m.parameterTypes.size == 6 &&
                    m.parameterTypes[0] == IBinder::class.java &&
                    m.parameterTypes[1] == Int::class.javaPrimitiveType
            }
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val powerReleaseWakeLock2Arg: Method? by lazy {
        runCatching {
            powerManagerService?.javaClass?.methods?.firstOrNull { m ->
                m.name == "releaseWakeLock" &&
                    m.parameterTypes.size == 2 &&
                    m.parameterTypes[0] == IBinder::class.java &&
                    m.parameterTypes[1] == Int::class.javaPrimitiveType
            }
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val cachedMoveTaskToFrontMethod: Method? by lazy {
        runCatching {
            taskManager?.javaClass?.methods?.firstOrNull { m ->
                m.name == "moveTaskToFront" && m.parameterTypes.size >= 4
            }
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val cachedMoveRootTaskToDisplayOnTopOrBottomMethod: Method? by lazy {
        runCatching {
            taskManager?.javaClass?.methods?.firstOrNull { m ->
                m.name == "moveRootTaskToDisplayOnTopOrBottom" &&
                    m.parameterTypes.size == 3 &&
                    m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    m.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    m.parameterTypes[2] == Boolean::class.javaPrimitiveType
            }
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val cachedSetIgnoreActivitySizeRestrictionsMethod: Method? by lazy {
        if (Build.VERSION.SDK_INT < ai.sol.next.os.SolAndroid17Compat.ANDROID_16_API) return@lazy null
        runCatching {
            android.hardware.display.VirtualDisplayConfig.Builder::class.java.getMethod(
                "setIgnoreActivitySizeRestrictions",
                Boolean::class.javaPrimitiveType,
            )
        }.getOrNull()
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code in FIRST_CALL_TRANSACTION..LAST_CALL_TRANSACTION &&
            Binder.getCallingUid() != allowedUid
        ) {
            throw SecurityException("Caller UID ${Binder.getCallingUid()} is not authorized for SolBgShellService")
        }
        return super.onTransact(code, data, reply, flags)
    }

    override fun createDisplay(surface: Surface, width: Int, height: Int, dpi: Int): Int =
        allocateDisplay(surface,width,height,dpi,false)

    override fun createCalibrationDisplay(surface: Surface, width: Int, height: Int, dpi: Int): Int =
        allocateDisplay(surface,width,height,dpi,true)

    @Synchronized
    private fun allocateDisplay(surface:Surface,width:Int,height:Int,dpi:Int,measurementOnly:Boolean):Int {
        if (mobileIsolation && synchronized(displays) { displays.size >= 6 }) {
            runCatching { surface.release() }
            return -1
        }
        // True 1:1 native physical screen support (supports 2K/4K/Foldables/Xiaomi HyperOS 3/HarmonyOS)
        val safeW = width.coerceIn(320, 4096)
        val safeH = height.coerceIn(320, 4096)
        val safeDpi = dpi.coerceIn(120, 840)
        // 5-Tier Progressive Flag Ladder across Android 11–17 (HyperOS, HarmonyOS, ColorOS, OriginOS, OneUI, Pixel/AOSP):
        val ladder = selectDisplayFlagLadder(isHyperOsShellDevice() || isHarmonyOsShellDevice())
        for (tier in ladder) {
            try {
                val id = createVirtualDisplayInternal(surface, safeW, safeH, safeDpi, tier,measurementOnly)
                if (id > 0) return id
            } catch (se: SecurityException) {
                Log.w(TAG, "VirtualDisplay tier=$tier denied by OEM SecurityException, stepping down", se)
            } catch (t: Throwable) {
                Log.w(TAG, "VirtualDisplay tier=$tier failed (${t.javaClass.simpleName}: ${t.message}), stepping down")
            }
        }
        // Release Binder-parceled cross-process Surface on failure to prevent BpGraphicBufferProducer leaks.
        runCatching { surface.release() }
        Log.e(TAG, "All ${ladder.size} VirtualDisplay flag tiers failed")
        return -1
    }

    private fun createVirtualDisplayInternal(
        surface: Surface,
        width: Int,
        height: Int,
        dpi: Int,
        tier: DisplayFlagTier,
        measurementOnly:Boolean,
    ): Int {
        // The test pad uses Presentation. Android rejects it unless this specific display
        // advertises presentation capability. Normal task displays retain their original flags.
        val flags = buildDisplayFlagsForTier(Build.VERSION.SDK_INT, tier) or
            (if(measurementOnly) DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION else 0)
        // Drive VirtualDisplay at native 60–144Hz fluidity (preventing LTPO 1Hz VSYNC starvation while
        // letting 90/120/144Hz panels render smoothly!).
        val nativeRefreshHz = readNativeRefreshRateHz().coerceIn(60f, 144f)
        val boundDisplayId = AtomicInteger(-1)
        val vdCallback = object : VirtualDisplay.Callback() {
            override fun onPaused() {
                val id = boundDisplayId.get()
                if (id > Display.DEFAULT_DISPLAY) {
                    displayPausedBySystem[id] = true
                    Log.w(TAG, "VirtualDisplay #$id paused by system (onPaused)")
                }
            }

            override fun onResumed() {
                val id = boundDisplayId.get()
                if (id > Display.DEFAULT_DISPLAY) {
                    displayPausedBySystem[id] = false
                }
            }

            override fun onStopped() {
                val id = boundDisplayId.get()
                if (id > Display.DEFAULT_DISPLAY) {
                    Log.w(TAG, "VirtualDisplay #$id stopped by system (onStopped); purging stale shell handle")
                    cleanupDisplayStateOnly(id)
                }
            }
        }
        // Android 13 P1 Fix: 1-arg / 3-arg DisplayManager.createVirtualDisplay(VirtualDisplayConfig) was
        // introduced in API 34 (UPSIDE_DOWN_CAKE), NOT API 33 (TIRAMISU)! Gate strictly on API >= 34.
        val displayName = formatVirtualDisplayName(virtualDisplaySeq.incrementAndGet())
        val vd = synchronized(createDisplayLock) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val viaConfig = runCatching {
                    val builder = android.hardware.display.VirtualDisplayConfig.Builder(displayName, width, height, dpi)
                        .setSurface(surface)
                        .setFlags(flags)
                    if (nativeRefreshHz in 30f..144f) {
                        runCatching { builder.setRequestedRefreshRate(nativeRefreshHz) }
                    }
                    // CRITICAL (empirically verified live on Android 17 / API 37):
                    // NEVER call setIgnoreActivitySizeRestrictions(true) on a phone VirtualDisplay!
                    // Doing so makes Android 16/17 WindowManager forcibly ignore `screenOrientation="sensorLandscape"`,
                    // crushing landscape games (《问道》, MOBA, FPS, ARPG) into portrait 1080x2400!
                    val cfg = builder.build()
                    runCatching {
                        displayManager.createVirtualDisplay(cfg, vdCallbackHandler, vdCallback)
                    }.getOrElse { firstErr ->
                        if (Build.VERSION.SDK_INT >= ai.sol.next.os.SolAndroid17Compat.ANDROID_17_API && firstErr is SecurityException) {
                            throw firstErr
                        }
                        displayManager.createVirtualDisplay(cfg)
                    }
                }
                val cfgVd = viaConfig.getOrNull()
                if (cfgVd != null) {
                    cfgVd
                } else {
                    // On Android 17 (API 37+), if VirtualDisplayConfig rejected a flag tier with SecurityException,
                    // propagate cleanly so createDisplay() steps down through DisplayFlagTier immediately.
                    val cfgErr = viaConfig.exceptionOrNull()
                    if (Build.VERSION.SDK_INT >= ai.sol.next.os.SolAndroid17Compat.ANDROID_17_API && cfgErr is SecurityException) {
                        throw cfgErr
                    }
                    displayManager.createVirtualDisplay(
                        displayName, width, height, dpi, surface, flags, vdCallback, vdCallbackHandler,
                    )
                }
            } else {
                displayManager.createVirtualDisplay(
                    displayName, width, height, dpi, surface, flags, vdCallback, vdCallbackHandler,
                )
            }
        } ?: return -1
        val displayId = vd.display.displayId
        boundDisplayId.set(displayId)
        synchronized(displays) {
            displays[displayId] = vd
            displaySurfaces[displayId] = surface
        }
        displayFlagsByDisplay[displayId] = flags
        displaySpecsByDisplay[displayId] = Triple(width, height, dpi)
        displayPausedBySystem[displayId] = false
        val groupId = displayGroupId(displayId) ?: DEFAULT_DISPLAY_GROUP
        displayGroupByDisplay[displayId] = groupId
        setFullscreenWindowingMode(displayId)
        enforceVirtualDisplayDensity(displayId, dpi)
        setIsolatedHideImePolicy(displayId, retryForDisplayReady = true)
        synchronized(shellPartialWakeLockLock) {
            if (!ownDisplay(displayId)) return -1
            wakeLeases.add(displayId)
            applyWakeDemandLocked(displayId, true)
        }
        if (!mobileIsolation) ensureAntiFreezeLoopRunning()
        Log.i(
            TAG,
            "Created VirtualDisplay id=$displayId (${width}x${height}@${dpi}dpi/${nativeRefreshHz.toInt()}Hz, tier=$tier, group=$groupId)",
        )
        return displayId
    }

    /**
     * Explicitly locks WindowManagerService's display density for [displayId] so OEM ROMs
     * (HyperOS / HarmonyOS / ColorOS / OriginOS) never silently override our VirtualDisplay's DPI
     * with a larger physical DPI that causes giant oversized fonts inside apps!
     */
    @SuppressLint("PrivateApi")
    private fun enforceVirtualDisplayDensity(displayId: Int, dpi: Int) {
        runCatching {
            val wm = cachedWindowManagerService ?: return
            val m = wm.javaClass.methods.firstOrNull {
                it.name == "setForcedDisplayDensityForUser" && it.parameterCount == 3
            }
            if (m != null) {
                val userId = if (myUser >= 0) myUser else 0
                val applied = runCatching {
                    m.invoke(wm, displayId, dpi, userId)
                    true
                }.getOrDefault(false)
                if (!applied && userId != 0) {
                    m.invoke(wm, displayId, dpi, 0)
                }
            } else {
                val m2 = wm.javaClass.methods.firstOrNull {
                    it.name == "setForcedDisplayDensity" && it.parameterCount == 2
                }
                m2?.invoke(wm, displayId, dpi)
            }
        }
    }

    @SuppressLint("PrivateApi")
    private fun readNativeRefreshRateHz(): Float = runCatching {
        val disp = displayManager.getDisplay(Display.DEFAULT_DISPLAY) ?: return@runCatching 60f
        val cur = disp.mode
        val maxMatchingHz = disp.supportedModes
            .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
            .maxOfOrNull { it.refreshRate }
        (maxMatchingHz ?: disp.refreshRate).takeIf { it in 30f..240f } ?: 60f
    }.getOrDefault(60f)

    private fun cleanupDisplayStateOnly(displayId: Int) {
        skydiveInputUntil.remove(displayId)
        wechatUsers.remove(displayId)
        stopLiveTouch(displayId)
        releaseTouchFrame(displayId)
        forgetWakeDemand(displayId)
        displayFlagsByDisplay.remove(displayId)
        displaySpecsByDisplay.remove(displayId)
        displayPausedBySystem.remove(displayId)
        displayGroupByDisplay.remove(displayId)
        lastTopPkgByDisplay.remove(displayId)
        lastDumpsysAtByDisplay.remove(displayId)
        val trackedSurface = synchronized(displays) {
            displays.remove(displayId)
            displaySurfaces.remove(displayId)
        }
        runCatching { trackedSurface?.release() }
        virtualAudio.remove(displayId)
        releaseShellPartialWakeLockIfIdle()
    }

    override fun destroyDisplay(displayId: Int) {
        skydiveInputUntil.remove(displayId)
        // ColorOS / OEM anti-reparenting guard: explicitly finish & remove VirtualDisplay tasks and
        // clear forced display density BEFORE vd.release() so Android/ColorOS NEVER reparents a
        // 720x1600 virtual-screen task onto Display 0 with half-screen clipped bounds in Recents!
        removeTasksAndResetDensityForDisplay(displayId)
        wechatUsers.remove(displayId)
        stopLiveTouch(displayId)
        releaseTouchFrame(displayId)
        forgetWakeDemand(displayId)
        displayFlagsByDisplay.remove(displayId)
        displaySpecsByDisplay.remove(displayId)
        displayPausedBySystem.remove(displayId)
        displayGroupByDisplay.remove(displayId)
        lastTopPkgByDisplay.remove(displayId)
        lastDumpsysAtByDisplay.remove(displayId)
        val (vd, trackedSurface) = synchronized(displays) {
            displays.remove(displayId) to displaySurfaces.remove(displayId)
        }
        virtualAudio.remove(displayId)
        val vdSurface = runCatching { vd?.surface }.getOrNull()
        runCatching { vd?.surface = null }
        runCatching { vd?.release() }
        runCatching { trackedSurface?.release() }
        if (vdSurface != null && vdSurface !== trackedSurface) {
            runCatching { vdSurface.release() }
        }
        releaseShellPartialWakeLockIfIdle()
    }

    override fun replaceDisplaySurface(displayId: Int, surface: Surface): Boolean {
        val swapped = synchronized(displays) {
            val display = displays[displayId]
            if (display == null || !surface.isValid) {
                runCatching { surface.release() }
                return@synchronized false
            }
            // Authoritative DisplayManager check: NEVER silently attach to a zombie VirtualDisplay!
            val sysDisp = runCatching { displayManager.getDisplay(displayId) }.getOrNull()
            val vdDisp = runCatching { display.display }.getOrNull()
            if (sysDisp == null || !sysDisp.isValid || vdDisp == null || !vdDisp.isValid) {
                runCatching { surface.release() }
                return@synchronized false
            }
            val trackedPrev = displaySurfaces[displayId]
            val displayPrev = runCatching { display.surface }.getOrNull()
            if (trackedPrev === surface || displayPrev === surface) return@synchronized true
            try {
                // Direct swap keeps mSurface != null continuously -> ZERO STATE_OFF -> ZERO game onPause()!
                display.surface = surface
            } catch (t: Throwable) {
                Log.w(TAG, "replaceDisplaySurface(d=$displayId) failed: ${t.javaClass.simpleName}: ${t.message}")
                runCatching { surface.release() }
                return@synchronized false
            }
            displaySurfaces[displayId] = surface
            displayPausedBySystem[displayId] = false
            if (trackedPrev != null && trackedPrev !== surface) {
                runCatching { trackedPrev.release() }
            }
            if (displayPrev != null && displayPrev !== surface && displayPrev !== trackedPrev) {
                runCatching { displayPrev.release() }
            }
            true
        }
        if (swapped) {
            pulseDisplayAwake(displayId, wakeIfAsleep = true)
        } else if (!isSystemDisplayValid(displayId)) {
            cleanupDisplayStateOnly(displayId)
        }
        return swapped
    }

    override fun destroyAll() {
        synchronized(legacyFocusSnapLock) {
            displayFocusRecovery.cancel()
            lastDisplay0UserInputRequestAtMs = 0L
            skydiveInputUntil.clear()
        }
        wechatUsers.clear()
        liveTouchSessions.keys.toList().forEach(::stopLiveTouch)
        directTouchSessions.keys.toList().forEach(::releaseTouchFrame)
        runCatching { callAudio.stopAll() }
        runCatching { shellUiTree.destroy() }
        synchronized(shellPartialWakeLockLock) {
            wakeLeases.clear()
            awakeTasks.keys.toList().forEach(::stopKeepAwake)
            perDisplayWakeLockTokens.keys.toList().forEach(::releasePerDisplayWakeLock)
        }
        antiFreezeFuture?.cancel(false)
        antiFreezeFuture = null
        displayFlagsByDisplay.clear()
        displaySpecsByDisplay.clear()
        displayPausedBySystem.clear()
        displayGroupByDisplay.clear()
        lastTopPkgByDisplay.clear()
        lastDumpsysAtByDisplay.clear()
        val (allDisplayIds, allDisplays, allSurfaces) = synchronized(displays) {
            val ids = displays.keys.toList()
            val d = displays.values.toList()
            val s = displaySurfaces.values.toList()
            displays.clear()
            displaySurfaces.clear()
            Triple(ids, d, s)
        }
        // Cleanly remove hosted VirtualDisplay tasks & forced density BEFORE releasing displays so
        // ColorOS / OEM task organizers never reparent smaller-bounds tasks onto Display 0.
        allDisplayIds.forEach { id -> removeTasksAndResetDensityForDisplay(id) }
        // Remove display ownership before restoring, so a racing poll cannot acquire another lease.
        virtualAudio.clear()
        val releasedSurfaces = HashSet<Surface>()
        allDisplays.forEach { vd ->
            val vdSurface = runCatching { vd.surface }.getOrNull()
            runCatching { vd.surface = null }
            runCatching { vd.release() }
            if (vdSurface != null && releasedSurfaces.add(vdSurface)) {
                runCatching { vdSurface.release() }
            }
        }
        allSurfaces.forEach { surf ->
            if (releasedSurfaces.add(surf)) {
                runCatching { surf.release() }
            }
        }
        releaseShellPartialWakeLockIfIdle()
    }

    private val wechatUsers = ConcurrentHashMap<Int, Int>()
    private val hostedPackagesOnVirtualDisplay = ConcurrentHashMap.newKeySet<String>()

    /**
     * Removes every task currently hosted on VirtualDisplay [displayId] from ActivityTaskManager /
     * Recents AND clears its forced density BEFORE `vd.release()` so OEMs (especially OPPO ColorOS
     * `OplusFlexibleWindow` / `OplusTaskOrganizer`) never reparent or cache a 720p virtual-display
     * task onto Display 0 with half-screen clipped bounds.
     */
    @SuppressLint("PrivateApi")
    private fun removeTasksAndResetDensityForDisplay(displayId: Int) {
        if (displayId <= Display.DEFAULT_DISPLAY) return
        val tm = taskManager
        if (tm != null) {
            val removeMethod = tm.javaClass.methods.firstOrNull {
                it.name == "removeTask" && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            }
            if (removeMethod != null) {
                val hostedTasks = runCatching { tasksOnDisplay(displayId) }.getOrDefault(emptyList())
                for (t in hostedTasks) {
                    val tid = runCatching { taskInfoClass.getField("taskId").getInt(t) }
                        .getOrElse { runCatching { taskInfoClass.getField("id").getInt(t) }.getOrDefault(-1) }
                    if (tid > 0) {
                        runCatching { removeMethod.invoke(tm, tid) }
                    }
                }
            }
        }
        runCatching {
            val wm = cachedWindowManagerService ?: return@runCatching
            val clearForUser = wm.javaClass.methods.firstOrNull {
                it.name == "clearForcedDisplayDensityForUser" && it.parameterCount == 2
            }
            if (clearForUser != null) {
                val userId = if (myUser >= 0) myUser else 0
                runCatching { clearForUser.invoke(wm, displayId, userId) }
            }
        }
    }

    /**
     * Strips any stale VirtualDisplay override bounds / freeform windowing mode from [taskId]
     * after it lands on Display 0 so apps (e.g. WeChat on OPPO ColorOS) render crisp fullscreen.
     */
    @SuppressLint("PrivateApi")
    private fun resetTaskBoundsForDefaultDisplay(taskId: Int, fullW: Int = 0, fullH: Int = 0): Boolean {
        if (taskId <= 0) return false
        val tm = taskManager
        var touched = false
        if (tm != null) {
            // Switch windowing mode to FULLSCREEN first so WM accepts clearing override bounds cleanly.
            runCatching {
                val setMode3 = tm.javaClass.methods.firstOrNull {
                    it.name == "setTaskWindowingMode" && it.parameterTypes.size == 3 &&
                        it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                        it.parameterTypes[2] == Boolean::class.javaPrimitiveType
                }
                val setMode2 = tm.javaClass.methods.firstOrNull {
                    it.name == "setTaskWindowingMode" && it.parameterTypes.size == 2 &&
                        it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        it.parameterTypes[1] == Int::class.javaPrimitiveType
                }
                when {
                    setMode3 != null -> {
                        setMode3.invoke(tm, taskId, WINDOWING_MODE_FULLSCREEN, true)
                        touched = true
                    }
                    setMode2 != null -> {
                        setMode2.invoke(tm, taskId, WINDOWING_MODE_FULLSCREEN)
                        touched = true
                    }
                }
            }
            runCatching {
                val resize = tm.javaClass.methods.firstOrNull {
                    it.name == "resizeTask" && it.parameterTypes.size == 3 &&
                        it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        it.parameterTypes[1] == android.graphics.Rect::class.java &&
                        it.parameterTypes[2] == Int::class.javaPrimitiveType
                }
                if (resize != null) {
                    // Empty Rect() tells ATMS/WindowManager to clear explicit override bounds & match Display 0!
                    resize.invoke(tm, taskId, android.graphics.Rect(), 0)
                    touched = true
                }
            }
        }
        if (!touched && fullW > 0 && fullH > 0) {
            touched = exec("am", "task", "resize", "$taskId", "0", "0", "$fullW", "$fullH") == 0
        }
        return touched
    }

    /**
     * Silent fast Display-0 task healer: whenever an app previously hosted on a VirtualDisplay
     * returns to Display 0 (e.g. user tapped WeChat in OPPO ColorOS Recents), clears any leftover
     * 720p override bounds or non-fullscreen windowing mode in <5ms.
     */
    @SuppressLint("PrivateApi")
    private fun healDisplay0Tasks(healAllNonFullscreen: Boolean = false): Int {
        val hosted = hostedPackagesOnVirtualDisplay
        if (!healAllNonFullscreen && hosted.isEmpty()) return 0
        val d0Tasks = runCatching { tasksOnDisplay(Display.DEFAULT_DISPLAY) }.getOrDefault(emptyList())
        if (d0Tasks.isEmpty()) return 0
        val d0Disp = runCatching { displayManager.getDisplay(Display.DEFAULT_DISPLAY) }.getOrNull()
        val d0W = d0Disp?.mode?.physicalWidth ?: 0
        val d0H = d0Disp?.mode?.physicalHeight ?: 0
        val d0Short = minOf(d0W, d0H)
        val d0Long = maxOf(d0W, d0H)
        var healed = 0
        for (t in d0Tasks.take(6)) {
            if (t == null) continue
            val topAct = runCatching { taskInfoClass.getField("topActivity").get(t) as? ComponentName }.getOrNull()
            val baseAct = runCatching { taskInfoClass.getField("baseActivity").get(t) as? ComponentName }.getOrNull()
            val pkg = (topAct?.packageName ?: baseAct?.packageName).orEmpty().trim()
            if (pkg.isBlank() || pkg == "com.android.systemui" || pkg.contains("launcher", ignoreCase = true)) continue
            val isHosted = hosted.contains(pkg)
            if (!healAllNonFullscreen && !isHosted) continue
            val tid = runCatching { taskInfoClass.getField("taskId").getInt(t) }
                .getOrElse { runCatching { taskInfoClass.getField("id").getInt(t) }.getOrDefault(-1) }
            if (tid <= 0) continue
            val cfg = runCatching { taskInfoClass.getField("configuration").get(t) }.getOrNull()
            val winCfg = cfg?.let { runCatching { it.javaClass.getField("windowConfiguration").get(it) }.getOrNull() }
            val winMode = winCfg?.let {
                runCatching { it.javaClass.getMethod("getWindowingMode").invoke(it) as? Int }.getOrNull()
            } ?: WINDOWING_MODE_FULLSCREEN
            val bounds = winCfg?.let {
                runCatching { it.javaClass.getMethod("getBounds").invoke(it) as? android.graphics.Rect }.getOrNull()
            }
            // Rotation-invariant bounds check so landscape fullscreen video/games on Display 0 are never misclassified as clipped.
            val clippedOnD0 = bounds != null && d0Short > 0 && d0Long > 0 &&
                !bounds.isEmpty &&
                (minOf(bounds.width(), bounds.height()) < (d0Short * 0.94f) ||
                    maxOf(bounds.width(), bounds.height()) < (d0Long * 0.92f))
            if (winMode != WINDOWING_MODE_FULLSCREEN || clippedOnD0) {
                if (resetTaskBoundsForDefaultDisplay(tid, d0W, d0H)) {
                    healed++
                    Log.i(TAG, "Healed Display-0 task #$tid ($pkg, winMode=$winMode, bounds=$bounds)")
                }
            }
        }
        return healed
    }

    /** Explicit user-triggered 1-tap system display & Display-0 window rescue (zero reboot required). */
    private fun rescueSystemDisplayDefaults(): String {
        val ids = synchronized(displays) { displays.keys.toList() }
        ids.forEach { removeTasksAndResetDensityForDisplay(it) }
        val healed = healDisplay0Tasks(healAllNonFullscreen = true)
        runCatching { exec("wm", "size", "reset") }
        runCatching { exec("wm", "density", "reset") }
        runCatching { exec("settings", "put", "global", "window_animation_scale", "1.0") }
        runCatching { exec("settings", "put", "global", "transition_animation_scale", "1.0") }
        runCatching { exec("settings", "put", "global", "animator_duration_scale", "1.0") }
        runCatching { exec("settings", "delete", "system", "peak_refresh_rate") }
        runCatching { exec("settings", "delete", "system", "min_refresh_rate") }
        runCatching { exec("settings", "delete", "system", "user_refresh_rate") }
        return "OK:healed=$healed"
    }

    @SuppressLint("PrivateApi")
    private fun cloneUser(): Int? = runCatching {
        val manager = context.getSystemService(android.os.UserManager::class.java)
        val profiles = manager.javaClass.getMethod("getProfiles", Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType).invoke(manager, myUser, true) as? List<*> ?: return null
        VirtualWechat.select(myUser, profiles.filterNotNull().map { item ->
            val c = item.javaClass
            VirtualWechat.Profile(c.getField("id").getInt(item), c.getField("profileGroupId").getInt(item),
                c.getField("userType").get(item)?.toString().orEmpty(),
                c.getMethod("isEnabled").invoke(item) == true)
        })
    }.getOrNull()

    private fun wechatTop(displayId:Int, profile:Int) = runCatching {
        val task = displayTasks?.top(displayId) ?: return false
        val top = taskTopActivity.get(task) as? ComponentName
        VirtualWechat.validTop(displayId, taskInfoClass.getField("displayId").getInt(task),
            profile, taskInfoClass.getField("userId").getInt(task), top?.packageName)
    }.getOrDefault(false)

    private fun permitsInput(displayId: Int): Boolean {
        val profile = wechatUsers[displayId] ?: return true
        return ownDisplay(displayId) && wechatTop(displayId, profile) && wechatUsers[displayId] == profile
    }

    private fun bindingOn(displayId: Int): VirtualWechat.Binding? {
        if (!ownDisplay(displayId)) return null
        val profile = wechatUsers[displayId] ?: return VirtualWechat.Binding.NONE
        if (!permitsInput(displayId) || wechatUsers[displayId] != profile) return null
        return if (profile == myUser) VirtualWechat.Binding.PRIMARY else VirtualWechat.Binding.CLONE
    }

    private fun launchWechat(displayId: Int, clone: Boolean): Boolean {
        if (!ownDisplay(displayId)) return false
        // Keep the screen blocked if profile resolution or launch fails. Only a confirmed
        // foreground change or a fresh, explicit launch can release it.
        wechatUsers[displayId] = -1
        val profile = if (clone) cloneUser() ?: return false else myUser
        if (wechatTop(displayId, profile)) {
            wechatUsers[displayId] = profile
            return permitsInput(displayId)
        }
        if (!VirtualLaunchIsolation.allows(VirtualWechat.PKG, foregroundPackageOnDisplay0(), mobileIsolation)) return false
        val (status, result) = sh("cmd","package","resolve-activity","--brief","--user",profile.toString(),
            "-a",Intent.ACTION_MAIN,"-c",Intent.CATEGORY_LAUNCHER,"-p",VirtualWechat.PKG)
        if (status != 0) return false
        val component = result.lineSequence().mapNotNull { ComponentName.unflattenFromString(it.trim()) }
            .singleOrNull { it.packageName == VirtualWechat.PKG } ?: return false
        if (!ownDisplay(displayId) || !VirtualLaunchIsolation.allows(VirtualWechat.PKG, foregroundPackageOnDisplay0(), mobileIsolation)) return false
        invalidateTopPackageCache(displayId)
        hostedPackagesOnVirtualDisplay.add(VirtualWechat.PKG)
        if (exec("am","start","--user",profile.toString(),"--display",displayId.toString(),
                "--windowingMode","$WINDOWING_MODE_FULLSCREEN","--activity-exclude-from-recents",
                "-a",Intent.ACTION_MAIN,"-c",Intent.CATEGORY_LAUNCHER,"-n",component.flattenToShortString()) != 0) return false
        for (delay in longArrayOf(0,45,90,160,260,400,550)) {
            if (delay > 0) SystemClock.sleep(delay)
            if (!ownDisplay(displayId) || wechatUsers[displayId] != -1) return false
            if (wechatTop(displayId, profile) && wechatUsers.replace(displayId, -1, profile)) {
                lastTopPkgByDisplay[displayId] = VirtualWechat.PKG
                return permitsInput(displayId)
            }
        }
        return false
    }

    override fun startAppOnDisplay(displayId: Int, packageName: String): Boolean {
        if (!ownDisplay(displayId) || packageName.isBlank()) return false
        if (packageName.trim() == VirtualWechat.PKG && (mobileIsolation || wechatUsers.containsKey(displayId))) {
            return launchWechat(displayId, false)
        }
        pulseDisplayAwake(displayId, wakeIfAsleep = true)
        val pkg = packageName.trim()
        val intent = runCatching {
            context.packageManager.getLaunchIntentForPackage(pkg)
        }.getOrNull() ?: resolveLauncherIntentFallback(pkg) ?: run {
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
            resolveLauncherComponent(pkg)?.let { ComponentName.unflattenFromString(it) }
                ?.takeIf { it.packageName == pkg }?.let { launcher.component = it }
            launcher
        }
        if (intent.component?.packageName?.let { it != pkg } == true) return false
        if (intent.component == null) intent.setPackage(pkg)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val ok = startActivityAsShell(displayId, intent, pkg) {
            val component = intent.component
            if (component != null) {
                exec("am", "start", "--user", "$myUser", "--display", "$displayId",
                    "--windowingMode", "$WINDOWING_MODE_FULLSCREEN",
                    "--activity-no-user-action", "--activity-exclude-from-recents", "-n", component.flattenToShortString()) == 0
            } else {
                exec("am", "start", "--user", "$myUser", "--display", "$displayId",
                    "--windowingMode", "$WINDOWING_MODE_FULLSCREEN",
                    "--activity-no-user-action", "--activity-exclude-from-recents", "-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER, "-p", pkg) == 0
            }
        }
        if (ok) enqueueAntiFreezeKeepalive(pkg)
        return ok
    }

    override fun startComponentOnDisplay(displayId: Int, component: String): Boolean {
        if (!ownDisplay(displayId) || component.isBlank()) return false
        pulseDisplayAwake(displayId, wakeIfAsleep = true)
        val cn = ComponentName.unflattenFromString(component.trim()) ?: return false
        if (cn.packageName == VirtualWechat.PKG && (mobileIsolation || wechatUsers.containsKey(displayId))) return false
        val intent = Intent().setComponent(cn).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (cn.flattenToShortString() == VirtualLaunchIsolation.HOME) {
            if (component != VirtualLaunchIsolation.HOME) return false
            // A standard, separate, ephemeral task. Never reparent the main app,
            // a previously launched home task, or a home on another display.
            intent.addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NO_HISTORY)
            return startActivityAsShell(displayId, intent, cn.packageName, virtualHome = true) {
                exec("am", "start", "--user", "$myUser", "--display", "$displayId",
                    "--windowingMode", "$WINDOWING_MODE_FULLSCREEN", "-f", "0x" + intent.flags.toString(16),
                    "-n", VirtualLaunchIsolation.HOME) == 0
            }
        }
        return startActivityAsShell(displayId, intent, cn.packageName) {
            exec("am", "start", "--user", "$myUser", "--display", "$displayId",
                "-n", cn.flattenToShortString()) == 0
        }
    }

    override fun startUriOnDisplay(displayId: Int, action: String?, uri: String?): Boolean {
        return startIntentOnDisplay(displayId, action, uri, null)
    }

    override fun startIntentOnDisplay(displayId: Int, action: String?, uri: String?, extras: Bundle?): Boolean {
        if (!ownDisplay(displayId)) return false
        pulseDisplayAwake(displayId, wakeIfAsleep = true)
        val act = action?.takeIf { it.isNotBlank() } ?: Intent.ACTION_VIEW
        val intent = Intent(act).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (act == android.provider.Settings.ACTION_SETTINGS) {
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val mime = extras?.getString("__sol_mime_type__")?.takeIf { it.isNotBlank() }
        val searchPackage=extras?.getString(SolSearchLaunch.PACKAGE_EXTRA)
        if(searchPackage!=null) {
            if(act!=Intent.ACTION_VIEW || uri.isNullOrBlank() || !searchPackage.matches(Regex("[a-zA-Z0-9_.]+")))return false
            intent.setPackage(searchPackage)
        }
        val cleanExtras = extras?.let { Bundle(it).apply {
            remove("__sol_mime_type__")
            remove(SolSearchLaunch.PACKAGE_EXTRA)
        } }
        when {
            !uri.isNullOrBlank() && mime != null -> intent.setDataAndType(Uri.parse(uri.trim()), mime)
            !uri.isNullOrBlank() -> intent.data = Uri.parse(uri.trim())
            mime != null -> intent.type = mime
        }
        if (cleanExtras != null && !cleanExtras.isEmpty) {
            intent.putExtras(cleanExtras)
        }
        val resolvedPkg = resolveTargetPackageForIntent(intent)
        if ((mobileIsolation || wechatUsers.containsKey(displayId)) &&
            (resolvedPkg == VirtualWechat.PKG || searchPackage == VirtualWechat.PKG)) return false
        if ((mobileIsolation || wechatUsers.containsKey(displayId)) && resolvedPkg.isNullOrBlank()) return false
        // Keep the handler checked against Display 0 even if the default changes during dispatch.
        val handler = if (mobileIsolation) resolvedPkg else searchPackage
        if (handler != null) intent.setPackage(handler)
        return startActivityAsShell(displayId, intent, resolvedPkg) {
            val args = mutableListOf("am", "start", "--user", "$myUser", "--display", "$displayId", "-a", act)
            if (handler != null) args += listOf("-p", handler)
            if (!uri.isNullOrBlank()) {
                args += listOf("-d", uri.trim())
            }
            if (mime != null) {
                args += listOf("-t", mime)
            }
            if (cleanExtras != null) {
                for (k in cleanExtras.keySet()) {
                    @Suppress("DEPRECATION")
                    when (val v = cleanExtras.get(k)) {
                        is String -> args += listOf("--es", k, v)
                        is Int -> args += listOf("--ei", k, v.toString())
                        is Boolean -> args += listOf("--ez", k, v.toString())
                        is Long -> args += listOf("--el", k, v.toString())
                    }
                }
            }
            exec(*args.toTypedArray()) == 0
        }
    }

    override fun injectTap(displayId: Int, x: Int, y: Int): Boolean {
        if (!permitsInput(displayId)) return false
        if (!ownDisplay(displayId)) return false
        pulseDisplayAwake(displayId, wakeIfAsleep = true)
        val (d0TaskId, d0ImeVisible) = captureLegacyDisplay0FocusGuard()
        var downTime = SystemClock.uptimeMillis()
        val touch = TouchBuffer(displayId, 1, 0.18f, 36f)
        fun fingerEvent(baseDown: Long, eventTime: Long, action: Int): MotionEvent {
            val release = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
            touch.set(0, 0, x.toFloat(), y.toFloat(), if (release) 0f else 0.85f)
            return touch.event(baseDown, eventTime, action, 1)
        }
        // Skydive Shell v21 secondary-display-safe DOWN: up to 3 sync attempts with ACTION_CANCEL
        // recovery so secondary-display focus handoffs never silently swallow the first tap!
        var downOk = false
        for (attempt in 0 until 3) {
            downTime = SystemClock.uptimeMillis()
            val down = fingerEvent(downTime, downTime, MotionEvent.ACTION_DOWN)
            downOk = try {
                injectTouch(down, displayId, waitForResult = true)
            } finally {
                down.recycle()
            }
            if (downOk) break
            val cancel = fingerEvent(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL)
            try {
                runCatching { injectTouch(cancel, displayId, waitForResult = false) }
            } finally {
                cancel.recycle()
            }
            if (attempt < 2) SystemClock.sleep(18L)
        }
        if (!downOk) {
            val fbOk = exec("/system/bin/input", "-d", "$displayId", "tap", "$x", "$y") == 0
            if (fbOk) restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 10L)
            return fbOk
        }
        var released = false
        var lastEvTime = downTime
        val ok = try {
            // Skydive Shell v21 >= 55ms post-DOWN dwell (22ms -> midpoint MOVE -> 36ms -> sync UP):
            // ensures Flutter, WebView, Compose, HyperOS, ColorOS and OriginOS always register the click.
            SystemClock.sleep(TAP_MID_MOVE_DELAY_MS)
            val moveTime = maxOf(SystemClock.uptimeMillis(), lastEvTime)
            lastEvTime = moveTime
            val move = fingerEvent(downTime, moveTime, MotionEvent.ACTION_MOVE)
            try {
                injectTouch(move, displayId, waitForResult = false)
            } finally {
                move.recycle()
            }
            SystemClock.sleep(TAP_RELEASE_DELAY_MS)
            val upTime = maxOf(SystemClock.uptimeMillis(), lastEvTime)
            lastEvTime = upTime
            val up = fingerEvent(downTime, upTime, MotionEvent.ACTION_UP)
            val upOk = try {
                injectTouch(up, displayId, waitForResult = true) ||
                    injectTouch(up, displayId, waitForResult = true)
            } finally {
                up.recycle()
            }
            released = upOk
            upOk
        } finally {
            if (!released) {
                val cancel = fingerEvent(downTime, maxOf(SystemClock.uptimeMillis(), lastEvTime), MotionEvent.ACTION_CANCEL)
                try {
                    runCatching { injectTouch(cancel, displayId, waitForResult = false) }
                } finally {
                    cancel.recycle()
                }
            }
        }
        if (ok) {
            restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 10L)
        }
        return ok
    }

    override fun injectStroke(displayId: Int, xs: IntArray, ys: IntArray, times: LongArray): Boolean {
        if (!permitsInput(displayId)) return false
        val plan = SolTouchTimeline.stroke(xs, ys, times) ?: return false
        return playTimedTouch(displayId, plan)
    }

    override fun injectKey(displayId: Int, keyCode: Int): Boolean = sendKey(displayId, keyCode, null)

    private fun sendKey(displayId: Int, keyCode: Int, cliPackage: String?): Boolean {
        if (!permitsInput(displayId)) return false
        if (!ownDisplay(displayId)) return false
        if (keyCode in BLOCKED_KEYCODES) return false
        // Android <= 13 Anti-IME-Theft: submit Enter via pure Accessibility ACTION_IME_ENTER
        // without injecting any KeyEvent into InputDispatcher (zero focus steal on Display 0!).
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU && keyCode == KeyEvent.KEYCODE_ENTER) {
            var dispatched = false
            val handled = runCatching {
                shellUiTree.performNodeAction(displayId, null, SolShellUiTree.ACTION_IME_ENTER, null) {
                    dispatched = true
                } == 1
            }.getOrDefault(false)
            if (handled || dispatched) return handled
        }
        val (d0TaskId, d0ImeVisible) = captureLegacyDisplay0FocusGuard()
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0, VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val up = KeyEvent(now, now + 12L, KeyEvent.ACTION_UP, keyCode, 0, 0, VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val targetUid = topTaskUid(displayId)
        val singlePair = cliPackage != null || keyCode == KeyEvent.KEYCODE_ENTER
        val ok = if (singlePair) {
            if (cliPackage != null) {
                if (keyCode != KeyEvent.KEYCODE_BACK || cliPackage.isBlank()) return false
                invalidateTopPackageCache(displayId)
                if (topPackageOnDisplay(displayId) != cliPackage) return false
            }
            // Pick the available route before DOWN. Do not retry an ambiguous
            // DOWN/UP through another input API or the shell command fallback.
            val targeted = targetUid != null && cachedInjectToUidMethod != null
            fun once(event: KeyEvent) = if (targeted) injectInputToUid(event, displayId, requireNotNull(targetUid))
                else injectInput(event, displayId, waitForResult = true)
            CliSingleInput.backPair({ once(down) }) { cancel ->
                once(if (cancel) KeyEvent.changeFlags(up, up.flags or KeyEvent.FLAG_CANCELED) else up)
            }
        } else sendInputPair(
            down = { sendKeyEventTargeted(down, displayId, targetUid, waitForResult = true) },
            up = { sendKeyEventTargeted(up, displayId, targetUid, waitForResult = true) },
            fallback = { exec("input", "-d", "$displayId", "keyevent", "$keyCode") == 0 },
        )
        if (ok && (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_HOME)) {
            invalidateTopPackageCache(displayId)
        }
        if (ok || singlePair) {
            restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 18L)
        }
        return ok
    }

    override fun injectText(displayId: Int, text: String): Boolean {
        if (!permitsInput(displayId)) return false
        if (!ownDisplay(displayId) || text.isEmpty()) return false
        // Android 10–17 Zero-Focus-Theft Fast Path: try pure shell UiAutomation ACTION_SET_TEXT FIRST!
        // Bypasses InputDispatcher + Clipboard + KeyEvents completely -> 0ms IME/focus disruption on Display 0!
        // Because injectText appends without clearing (clearFirst=false), read existing text first and
        // construct the combined text (existing + incoming) so ACTION_SET_TEXT NEVER wipes existing content!
        if (shellUiTree.isReady()) {
            val existing = runCatching { shellUiTree.readFocusedInputText(displayId) }.getOrNull()
            // Never overwrite a non-empty masked password field with literal mask bullets ("••••" + text);
            // when empty, ACTION_SET_TEXT works cleanly and matches masked readback by length!
            val existingIsMasked = existing != null && existing.isNotEmpty() && isMaskedPasswordReadback(existing, existing.length)
            if (existing != null && !existingIsMasked) {
                val targetText = if (existing.isEmpty()) text else existing + text
                if (!permitsInput(displayId)) return false
                val directOk = runCatching {
                    shellUiTree.performNodeAction(displayId, null, SolShellUiTree.ACTION_SET_TEXT, targetText) == 1
                }.getOrDefault(false)
                if (directOk) {
                    var readback = runCatching { shellUiTree.readFocusedInputText(displayId) }.getOrNull()
                    if (readback == null || !matchesCombinedText(readback, targetText)) {
                        SystemClock.sleep(20L)
                        readback = runCatching { shellUiTree.readFocusedInputText(displayId) }.getOrNull()
                    }
                    // The editor already accepted the replacement. A stale readback is not
                    // permission to append the same content via key events or the clipboard.
                    return readback != null && matchesCombinedText(readback, targetText) && permitsInput(displayId)
                }
            }
        }
        // A clone must never receive text via the primary Android user's clipboard or IME.
        if (wechatUsers[displayId]?.let { it != myUser } == true || !permitsInput(displayId)) return false
        val (d0TaskId, d0ImeVisible) = captureLegacyDisplay0FocusGuard()
        // Fast path: short printable ASCII (<= 14 chars) via KeyCharacterMap; longer ASCII & Unicode go straight to instant clipboard paste!
        val isPureSimpleAscii = text.length <= 14 && text.all { it.code in 0x20..0x7E }
        if (isPureSimpleAscii) {
            if (injectAsciiKeyEvents(displayId, text)) {
                restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 18L)
                return true
            }
            if (SAFE_INPUT_TEXT_REGEX.matches(text)) {
                val escaped = text.replace(" ", "%s")
                if (exec("input", "-d", "$displayId", "text", escaped) == 0) {
                    restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 18L)
                    return true
                }
            }
        }
        // Fast Unicode / long-text path: silent clipboard write + Ctrl+V / PASTE on target display, then restore clipboard
        val focusedIdentity = shellUiTree.captureFocusedEditorIdentity(displayId)
        if (text.length > 20_000 && focusedIdentity == null) return false
        val ok = injectUnicodeViaClipboard(
            displayId = displayId,
            text = text,
            revalidateTarget = focusedIdentity?.let { id -> { shellUiTree.verifyFocusedEditorIdentity(displayId, id) } },
        )
        if (ok) {
            restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 18L)
        }
        return ok
    }

    private fun isMaskedPasswordReadback(actual: String, expectedLen: Int): Boolean {
        val trimmed = actual.trim()
        if (trimmed.isEmpty() || expectedLen <= 0) return false
        val allMaskChars = trimmed.all {
            it == '•' || it == '*' || it == '●' || it == '·' || it == '\u2022' || it == '\u25CF'
        }
        return allMaskChars && trimmed.length == expectedLen
    }

    private fun matchesCombinedText(actual: String, expected: String): Boolean {
        if (actual == expected) return true
        if (isMaskedPasswordReadback(actual, expected.length)) return true
        val normActual = java.text.Normalizer.normalize(actual, java.text.Normalizer.Form.NFC)
            .replace('\u00A0', ' ')
        val normExpected = java.text.Normalizer.normalize(expected, java.text.Normalizer.Form.NFC)
            .replace('\u00A0', ' ')
        if (normActual == normExpected) return true
        if (isMaskedPasswordReadback(normActual, normExpected.length)) return true
        return normExpected == normExpected.trim() && normActual.trim() == normExpected
    }

    /** Both fingers use the same display clock, cancellation and owner as a timed stroke. */
    override fun injectPinch(
        displayId: Int,
        cx: Int,
        cy: Int,
        startHalfSpanPx: Int,
        endHalfSpanPx: Int,
        durationMs: Long,
    ): Boolean {
        if (!permitsInput(displayId) || !ownDisplay(displayId)) return false
        val target = synchronized(displays) { displays[displayId] } ?: return false
        val bounds = android.graphics.Point()
        val rotation = runCatching {
            target.display.getRealSize(bounds)
            target.display.rotation
        }.getOrNull() ?: return false
        if (bounds.x < 4 || bounds.y < 4) return false
        val start = startHalfSpanPx.coerceIn(24, 900)
        val end = endHalfSpanPx.coerceIn(24, 900)
        val moveEnd = 12L + durationMs.coerceIn(140L, 2_500L)
        fun finger(sign: Int, down: Long, up: Long): SolTouchTimeline.Path {
            fun point(span: Int, at: Long) = SolTouchTimeline.Point(
                (cx + sign * span * 0.72f).coerceIn(2f, bounds.x - 2f),
                (cy + sign * span * 0.69f).coerceIn(2f, bounds.y - 2f), at,
            )
            return SolTouchTimeline.Path(buildList {
                if (down == 0L) add(point(start, down))
                add(point(start, 12L))
                add(point(end, moveEnd))
                add(point(end, up))
            })
        }
        val plan = SolTouchTimeline.Plan(rotation, listOf(
            finger(-1, 0L, moveEnd + 34L), finger(1, 12L, moveEnd + 24L),
        ))
        return playTimedTouch(displayId, plan, smooth = true)
    }

    private fun touchRefreshHz(displayId: Int): Int {
        val target = synchronized(displays) { displays[displayId] } ?: return 60
        return SolTouchTimeline.refreshHz(runCatching { target.display.refreshRate }.getOrDefault(60f))
    }

    private class TimedOwner {
        @Volatile var cancelled = false
        var cancelPointers: (() -> Unit)? = null

        @Synchronized fun cancel() {
            cancelled = true
            val release = cancelPointers
            cancelPointers = null
            // Consume before dispatch, even if InputDispatcher fails to acknowledge.
            release?.invoke()
        }
    }
    private val timedOwners = ConcurrentHashMap<Int, TimedOwner>()

    /** A manual stream has priority. End its predecessor before the first live DOWN is sent. */
    private fun interruptTimedTouch(displayId: Int) {
        timedOwners[displayId]?.cancel()
    }

    /** Retain the six-int track ABI. A one-int capability query produces no input on any helper. */
    override fun injectMultiTouch(displayId: Int, tracksFlat: IntArray, totalDurationMs: Long): Boolean {
        if (!permitsInput(displayId)) return false
        if (!ownDisplay(displayId)) return false
        if (tracksFlat.size == 1 && tracksFlat[0] == SolTouchTimeline.MAGIC && totalDurationMs == 0L) return true
        if (totalDurationMs == 0L && tracksFlat.size == 2 && tracksFlat[0] == SolTouchTimeline.MAGIC &&
            (tracksFlat[1] == -2 || tracksFlat[1] == -3)) return true
        val plan = SolTouchTimeline.decode(tracksFlat) ?: return false
        return playTimedTouch(displayId, plan)
    }

    override fun injectGuardedMultiTouch(
        displayId: Int, tracksFlat: IntArray, guard: ISolInputGuard?,
    ): Boolean {
        if (guard == null || !ownDisplay(displayId) || !permitsInput(displayId)) return false
        val plan = SolTouchTimeline.decode(tracksFlat) ?: return false
        // A single continuous swipe may include a long press and several seconds of
        // movement. Keep the existing limit for multi-finger and delayed starts.
        val limit = if (plan.paths.singleOrNull()?.start == 0L) SolTouchTimeline.MAX_DURATION_MS else 1_200L
        if (plan.rotation !in 0..3 || plan.paths.any { it.end > limit }) return false
        return playTimedTouch(displayId, plan, guard = guard)
    }

    /** One input owner per display; full trajectories never fall back to a shortened swipe. */
    private fun playTimedTouch(
        displayId: Int, plan: SolTouchTimeline.Plan, smooth: Boolean = false, guard: ISolInputGuard? = null,
    ): Boolean {
        if (!ownDisplay(displayId)) return false
        val display = synchronized(displays) { displays[displayId] } ?: return false
        val rotation = display.display.rotation
        if (plan.rotation >= 0 && plan.rotation != rotation) return false
        val owner = TimedOwner()
        val binder = guard?.asBinder()
        if (guard != null && binder == null) return false
        // Bind death to this particular gesture, never a successor on the same display.
        val death = IBinder.DeathRecipient { runCatching { owner.cancel() } }
        val touch = TouchBuffer(displayId, plan.paths.size, 0.18f, 36f)
        if (timedOwners.putIfAbsent(displayId, owner) != null) return false
        fun bound() = synchronized(displays) { displays[displayId] === display }
        fun owns() = !owner.cancelled && bound() && display.display.isValid && display.display.rotation == rotation
        var lastCheck = 0L
        fun authorized(): Boolean {
            if (guard == null) return true
            lastCheck = SystemClock.uptimeMillis()
            return !owner.cancelled && guard.active()
        }
        // A stationary hold produces no MOVE events. Poll while parked too.
        fun stillActive() = owns() && (guard == null ||
            SystemClock.uptimeMillis() - lastCheck < 12L || authorized())
        var downTime = 0L
        var lastEventTime = 0L
        fun send(frame: SolTouchTimeline.Event): Boolean {
            val count = frame.fingers.size
            val index = frame.index
            val action = when (frame.kind) {
                SolTouchTimeline.Kind.DOWN -> if (count == 1) MotionEvent.ACTION_DOWN else
                    MotionEvent.ACTION_POINTER_DOWN or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                SolTouchTimeline.Kind.UP -> if (count == 1) MotionEvent.ACTION_UP else
                    MotionEvent.ACTION_POINTER_UP or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                SolTouchTimeline.Kind.MOVE -> MotionEvent.ACTION_MOVE
                SolTouchTimeline.Kind.CANCEL -> MotionEvent.ACTION_CANCEL
            }
            for (i in 0 until count) {
                val finger = frame.fingers[i]
                val release = action == MotionEvent.ACTION_CANCEL ||
                    (frame.kind == SolTouchTimeline.Kind.UP && i == index)
                touch.set(i, finger.id, finger.point.x, finger.point.y, if (release) 0f else 0.85f)
            }
            lastEventTime = maxOf(lastEventTime, SystemClock.uptimeMillis())
            if (action == MotionEvent.ACTION_DOWN) downTime = lastEventTime
            val event = touch.event(downTime, lastEventTime, action, count)
            return try {
                bound() && injectTouch(event, displayId, waitForResult = action != MotionEvent.ACTION_MOVE)
            } finally { event.recycle() }
        }
        var focus: Pair<Int?, Boolean>? = null
        return try {
            binder?.linkToDeath(death, 0)
            val live = directTouchSessions[displayId]
            if (liveTouchSessions[displayId]?.running == true ||
                (live != null && synchronized(live.lock) { live.active.isNotEmpty() })) return false
            pulseDisplayAwake(displayId, wakeIfAsleep = false)
            focus = captureLegacyDisplay0FocusGuard()
            playDisplayTouch(vdCallbackHandler, plan, ::stillActive,
                hz = touchRefreshHz(displayId), smooth = smooth) { frame ->
                // Never call back into the app under the owner lock. A manual
                // takeover may cancel us during the callback, so recheck below.
                if (frame.kind != SolTouchTimeline.Kind.CANCEL && !authorized()) return@playDisplayTouch false
                synchronized(owner) {
                    if (frame.kind == SolTouchTimeline.Kind.CANCEL) {
                        owner.cancel()
                        true
                    } else if (!owns() || !permitsInput(displayId)) false
                    else {
                        // A DOWN may reach InputDispatcher even when its acknowledgement fails.
                        // Arm cancellation before dispatch so an uncertain result cannot strand it.
                        if (frame.kind == SolTouchTimeline.Kind.DOWN) {
                            owner.cancelPointers = {
                                if (bound()) send(SolTouchTimeline.Event(SolTouchTimeline.Kind.CANCEL, -1, frame.fingers, frame.at))
                                Unit
                            }
                        }
                        if (!send(frame)) return@synchronized false
                        val fingers = if (frame.kind == SolTouchTimeline.Kind.UP)
                            frame.fingers.filterIndexed { i, _ -> i != frame.index } else frame.fingers
                        owner.cancelPointers = if (fingers.isEmpty()) null else ({
                            if (bound()) send(SolTouchTimeline.Event(SolTouchTimeline.Kind.CANCEL, -1, fingers, frame.at))
                            Unit
                        })
                        true
                    }
                }
            }
        } catch (_: Exception) { false }
        finally {
            runCatching { binder?.unlinkToDeath(death, 0) }
            try { owner.cancel() } finally { timedOwners.remove(displayId, owner) }
            focus?.let { restoreDefaultDisplayFocusIfLegacy(displayId, it.first, it.second, settleMs = if (smooth) 12L else 0L) }
        }
    }

    /** Clears existing text in the focused field via zero-flicker `ACTION_SET_TEXT("")` with `Ctrl+A` + `DEL` fallback. */
    override fun clearFocusedText(displayId: Int): Boolean {
        if (!permitsInput(displayId)) return false
        if (!ownDisplay(displayId)) return false
        // Fast path (~3ms): atomic AccessibilityNodeInfo.ACTION_SET_TEXT("") verified empty on native EditText.
        val clearedDirect = runCatching {
            shellUiTree.performNodeAction(displayId, null, SolShellUiTree.ACTION_SET_TEXT, "") == 1
        }.getOrDefault(false)
        if (clearedDirect) {
            val remaining = runCatching { shellUiTree.readFocusedInputText(displayId) }.getOrNull()
            if (remaining != null && remaining.isEmpty()) return true
        }
        // Universal fallback (WebView / Flutter / custom canvas editors): explicit CTRL_LEFT + A + DEL!
        val (d0TaskId, d0ImeVisible) = captureLegacyDisplay0FocusGuard()
        val targetUid = topTaskUid(displayId)
        val okSelect = injectCtrlShortcut(displayId, KeyEvent.KEYCODE_A, targetUid)
        SystemClock.sleep(30L)
        val okDel = injectKey(displayId, KeyEvent.KEYCODE_DEL)
        restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 15L)
        return clearedDirect || okSelect || okDel
    }

    /**
     * Persistent multi-touch loop paced by the virtual display refresh rate.
     * - Pointer `id=1`: Perpetual left virtual joystick (stays pressed continuously, zero motion gaps!)
     * - Pointer `id=0`: Continuous right aim + double-tap-hold fire with automatic 32ms mousepad clutch-recenter
     * - Pointer `id=2`: Dedicated fire button (`tap_button` mode) OR transient 32ms reload/weapon/resume tap
     * - Automatic 2.5s deadman watchdog emits `ACTION_CANCEL` if caller stops updating — zero stuck fingers!
     */
    private class LiveTouchSession(
        val displayId: Int,
        val joyAnchorX: Float,
        val joyAnchorY: Float,
        val aimMinX: Float,
        val aimMaxX: Float,
        val aimMinY: Float,
        val aimMaxY: Float,
    ) {
        @Volatile var running = true
        @Volatile var lastUpdateMs = SystemClock.uptimeMillis()
        @Volatile var joyDown = false
        @Volatile var joyTargetX = joyAnchorX
        @Volatile var joyTargetY = joyAnchorY
        @Volatile var aimDown = false
        @Volatile var aimVx = 0f
        @Volatile var aimVy = 0f
        @Volatile var fireHold = false
        @Volatile var fireBtnX = -1
        @Volatile var fireBtnY = -1
        val pendingPulseLock = Any()
        var pendingPulseX = -1
        var pendingPulseY = -1
        val tickWakeLock = Object()
        var worker: Thread? = null
    }

    override fun startLiveTouch(
        displayId: Int,
        joyAnchorX: Int,
        joyAnchorY: Int,
        aimMinX: Int,
        aimMaxX: Int,
        aimMinY: Int,
        aimMaxY: Int,
    ): Boolean {
        if (!permitsInput(displayId)) return false
        if (!ownDisplay(displayId)) return false
        stopLiveTouch(displayId)
        interruptTimedTouch(displayId)
        val minX = aimMinX.coerceAtLeast(10).toFloat()
        val maxX = aimMaxX.coerceAtLeast(aimMinX + 80).toFloat()
        val minY = aimMinY.coerceAtLeast(10).toFloat()
        val maxY = aimMaxY.coerceAtLeast(aimMinY + 60).toFloat()
        val session = LiveTouchSession(
            displayId = displayId,
            joyAnchorX = joyAnchorX.coerceAtLeast(4).toFloat(),
            joyAnchorY = joyAnchorY.coerceAtLeast(4).toFloat(),
            aimMinX = minX,
            aimMaxX = maxX,
            aimMinY = minY,
            aimMaxY = maxY,
        )
        val t = Thread({ runLiveTouchLoop(session) }, "sol-live-touch-$displayId").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
        }
        session.worker = t
        liveTouchSessions[displayId] = session
        t.start()
        return true
    }

    override fun updateLiveTouch(
        displayId: Int,
        joyDown: Boolean,
        joyTargetX: Int,
        joyTargetY: Int,
        aimDown: Boolean,
        aimVxPxPerSec: Float,
        aimVyPxPerSec: Float,
        fireHold: Boolean,
        fireBtnX: Int,
        fireBtnY: Int,
        pulseTapX: Int,
        pulseTapY: Int,
    ): Boolean {
        if (!permitsInput(displayId)) return false
        val s = liveTouchSessions[displayId] ?: return false
        if (!s.running) return false
        s.joyDown = joyDown
        s.joyTargetX = joyTargetX.coerceAtLeast(2).toFloat()
        s.joyTargetY = joyTargetY.coerceAtLeast(2).toFloat()
        s.aimDown = aimDown
        s.aimVx = aimVxPxPerSec.coerceIn(-4_500f, 4_500f)
        s.aimVy = aimVyPxPerSec.coerceIn(-2_500f, 2_500f)
        s.fireHold = fireHold
        s.fireBtnX = fireBtnX
        s.fireBtnY = fireBtnY
        val hasPulse = pulseTapX >= 0 && pulseTapY >= 0
        if (hasPulse) {
            synchronized(s.pendingPulseLock) {
                s.pendingPulseX = pulseTapX
                s.pendingPulseY = pulseTapY
            }
        }
        s.lastUpdateMs = SystemClock.uptimeMillis()
        // Coalesce updates until the next frame. STOP bypasses the clock immediately.
        return true
    }

    override fun stopLiveTouch(displayId: Int) {
        val s = liveTouchSessions.remove(displayId) ?: return
        s.running = false
        synchronized(s.tickWakeLock) {
            s.tickWakeLock.notifyAll()
        }
        runCatching { s.worker?.join(450L) }
    }

    private fun runLiveTouchLoop(s: LiveTouchSession) {
        data class ActivePtr(val id: Int, var x: Float, var y: Float)
        val active = mutableListOf<ActivePtr>()
        var downTime = SystemClock.uptimeMillis()

        val touch = TouchBuffer(s.displayId, MAX_DIRECT_POINTERS, 0.12f, 18f)
        fun buildMotion(eventTime: Long, action: Int, releasingId: Int = -1): MotionEvent {
            for (i in active.indices) {
                val p = active[i]
                touch.set(i, p.id, p.x, p.y, if (p.id == releasingId) 0f else 1f)
            }
            return touch.event(downTime, eventTime, action, active.size)
        }

        fun sendEv(ev: MotionEvent, wait: Boolean) {
            try {
                val cancel = ev.actionMasked == MotionEvent.ACTION_CANCEL
                if (!cancel && (!s.running || liveTouchSessions[s.displayId] !== s)) {
                    throw java.util.concurrent.CancellationException()
                }
                if (!injectTouch(ev, s.displayId, waitForResult = wait) && !cancel) {
                    throw java.util.concurrent.CancellationException()
                }
            } finally {
                ev.recycle()
            }
        }

        fun findPtr(id: Int): ActivePtr? = active.firstOrNull { it.id == id }

        fun pointerDown(id: Int, x: Float, y: Float) {
            if (findPtr(id) != null) return
            val now = SystemClock.uptimeMillis()
            active += ActivePtr(id, x, y)
            val idx = active.lastIndex
            val act = if (active.size == 1) {
                downTime = now
                MotionEvent.ACTION_DOWN
            } else {
                MotionEvent.ACTION_POINTER_DOWN or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            }
            sendEv(buildMotion(now, act), wait = true)
        }

        fun pointerUp(id: Int) {
            val idx = active.indexOfFirst { it.id == id }
            if (idx < 0) return
            val now = SystemClock.uptimeMillis()
            val act = if (active.size == 1) {
                MotionEvent.ACTION_UP
            } else {
                MotionEvent.ACTION_POINTER_UP or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            }
            sendEv(buildMotion(now, act, releasingId = id), wait = true)
            active.removeAt(idx)
        }

        fun pickRecenterX(vx: Float): Float {
            val span = s.aimMaxX - s.aimMinX
            val mid = (s.aimMinX + s.aimMaxX) * 0.5f
            return when {
                vx < -140f -> (s.aimMaxX - span * 0.14f).coerceIn(s.aimMinX + 24f, s.aimMaxX - 24f)
                vx > 140f -> (s.aimMinX + span * 0.14f).coerceIn(s.aimMinX + 24f, s.aimMaxX - 24f)
                else -> mid
            }
        }

        fun pickRecenterY(): Float = (s.aimMinY + s.aimMaxY) * 0.5f

        // Right-thumb (id=0) phase machine: 0=IDLE, 1=LOOK_HOLD, 2=DTAP_PRE_GAP, 3=DTAP_TAP1, 4=DTAP_MID_GAP, 5=FIRE_HOLD, 6=CLUTCH_GAP
        var aimPhase = 0
        var aimPhaseTicks = 0
        var aimCurX = pickRecenterX(0f)
        var aimCurY = pickRecenterY()
        var pulseTicksLeft = 0
        var prevTickStart = SystemClock.uptimeMillis()
        var cadence = SolTouchTimeline.Cadence(touchRefreshHz(s.displayId))
        var origin = prevTickStart
        var refreshAt = origin + 1000L

        try {
            while (s.running && ownDisplay(s.displayId) && permitsInput(s.displayId)) {
                val tickStart = SystemClock.uptimeMillis()
                if (tickStart >= refreshAt) {
                    val actual = touchRefreshHz(s.displayId)
                    if (actual != cadence.rate) {
                        cadence = SolTouchTimeline.Cadence(actual)
                        origin = tickStart
                    }
                    refreshAt = tickStart + 1000L
                }
                val stepSec = ((tickStart - prevTickStart).coerceIn(4L, 32L)) / 1000f
                prevTickStart = tickStart
                // Deadman watchdog: auto-release after 2.5s of no updates from caller
                if (tickStart - s.lastUpdateMs > 2_500L) {
                    s.running = false
                    break
                }

                // 1. Pointer id=1: Perpetual Left Joystick (NEVER lifts while joyDown == true!)
                val joyPtr = findPtr(1)
                if (s.joyDown) {
                    if (joyPtr == null) {
                        pointerDown(1, s.joyAnchorX, s.joyAnchorY)
                    } else {
                        joyPtr.x += (s.joyTargetX - joyPtr.x) * 0.45f
                        joyPtr.y += (s.joyTargetY - joyPtr.y) * 0.45f
                    }
                } else if (joyPtr != null) {
                    pointerUp(1)
                }

                // 2. Pointer id=2: Transient Pulse Tap (Reload/Switch/Resume) OR Dedicated Fire Button
                var newPulseX = -1
                var newPulseY = -1
                synchronized(s.pendingPulseLock) {
                    if (s.pendingPulseX >= 0 && s.pendingPulseY >= 0) {
                        newPulseX = s.pendingPulseX
                        newPulseY = s.pendingPulseY
                        s.pendingPulseX = -1
                        s.pendingPulseY = -1
                    }
                }
                if (pulseTicksLeft > 0) {
                    pulseTicksLeft--
                    if (pulseTicksLeft == 0) pointerUp(2)
                } else if (newPulseX >= 0 && newPulseY >= 0) {
                    if (findPtr(2) != null) pointerUp(2)
                    pointerDown(2, newPulseX.toFloat(), newPulseY.toFloat())
                    pulseTicksLeft = 2 // 32ms crisp tap without disturbing left joystick!
                } else if (s.fireBtnX >= 0 && s.fireBtnY >= 0) {
                    val firePtr = findPtr(2)
                    if (s.fireHold && firePtr == null) {
                        pointerDown(2, s.fireBtnX.toFloat(), s.fireBtnY.toFloat())
                    } else if (!s.fireHold && firePtr != null) {
                        pointerUp(2)
                    }
                } else if (findPtr(2) != null) {
                    pointerUp(2)
                }

                // 3. Pointer id=0: Continuous Right Aim + Double-Tap-Hold Fire + Auto-Mousepad-Clutch
                val wantDoubleTapFire = s.aimDown && s.fireHold && s.fireBtnX < 0
                if (!s.aimDown) {
                    if (findPtr(0) != null) pointerUp(0)
                    aimPhase = 0
                    aimPhaseTicks = 0
                } else {
                    when (aimPhase) {
                        0 -> { // IDLE -> start either LOOK_HOLD or double-tap-hold FIRE
                            aimCurX = pickRecenterX(s.aimVx)
                            aimCurY = pickRecenterY()
                            pointerDown(0, aimCurX, aimCurY)
                            if (wantDoubleTapFire) {
                                aimPhase = 3 // DTAP_TAP1
                                aimPhaseTicks = 2
                            } else {
                                aimPhase = 1 // LOOK_HOLD
                                aimPhaseTicks = 0
                            }
                        }
                        1 -> { // LOOK_HOLD
                            if (wantDoubleTapFire) {
                                pointerUp(0)
                                aimPhase = 2 // DTAP_PRE_GAP
                                aimPhaseTicks = 1
                            } else {
                                aimCurX += s.aimVx * stepSec
                                aimCurY += s.aimVy * stepSec
                                val hitEdge = aimCurX <= s.aimMinX + 14f || aimCurX >= s.aimMaxX - 14f ||
                                    aimCurY <= s.aimMinY + 14f || aimCurY >= s.aimMaxY - 14f
                                if (hitEdge) {
                                    pointerUp(0)
                                    aimPhase = 6 // CLUTCH_GAP
                                    aimPhaseTicks = 2
                                } else {
                                    findPtr(0)?.let { p -> p.x = aimCurX; p.y = aimCurY }
                                }
                            }
                        }
                        2 -> { // DTAP_PRE_GAP (1 tick after lifting look before tap 1)
                            aimPhaseTicks--
                            if (aimPhaseTicks <= 0) {
                                aimCurX = pickRecenterX(s.aimVx)
                                aimCurY = pickRecenterY()
                                pointerDown(0, aimCurX, aimCurY)
                                aimPhase = 3 // DTAP_TAP1
                                aimPhaseTicks = 2
                            }
                        }
                        3 -> { // DTAP_TAP1 (32ms down)
                            aimPhaseTicks--
                            if (aimPhaseTicks <= 0) {
                                pointerUp(0)
                                aimPhase = 4 // DTAP_MID_GAP
                                aimPhaseTicks = 2
                            }
                        }
                        4 -> { // DTAP_MID_GAP (32ms up between tap 1 & tap 2 -> crisp double-tap!)
                            aimPhaseTicks--
                            if (aimPhaseTicks <= 0) {
                                pointerDown(0, aimCurX, aimCurY)
                                aimPhase = if (wantDoubleTapFire) 5 else 1
                                aimPhaseTicks = 0
                            }
                        }
                        5 -> { // FIRE_HOLD (continuous live aiming WHILE holding fire!)
                            if (!wantDoubleTapFire) {
                                pointerUp(0)
                                aimPhase = 6 // brief lift to stop firing cleanly, then resume LOOK_HOLD
                                aimPhaseTicks = 2
                            } else {
                                aimCurX += s.aimVx * stepSec
                                aimCurY += s.aimVy * stepSec
                                val hitEdge = aimCurX <= s.aimMinX + 14f || aimCurX >= s.aimMaxX - 14f ||
                                    aimCurY <= s.aimMinY + 14f || aimCurY >= s.aimMaxY - 14f
                                if (hitEdge) {
                                    pointerUp(0)
                                    aimPhase = 6 // 32ms clutch recenter + instant re-fire while left thumb keeps moving!
                                    aimPhaseTicks = 2
                                } else {
                                    findPtr(0)?.let { p -> p.x = aimCurX; p.y = aimCurY }
                                }
                            }
                        }
                        6 -> { // CLUTCH_GAP (32ms right-thumb recenter while left joystick stays down!)
                            aimPhaseTicks--
                            if (aimPhaseTicks <= 0) {
                                aimCurX = pickRecenterX(s.aimVx)
                                aimCurY = pickRecenterY()
                                pointerDown(0, aimCurX, aimCurY)
                                if (wantDoubleTapFire) {
                                    aimPhase = 3 // double-tap tap 1
                                    aimPhaseTicks = 2
                                } else {
                                    aimPhase = 1 // LOOK_HOLD
                                    aimPhaseTicks = 0
                                }
                            }
                        }
                    }
                }

                // All active fingers move in one event at the current display cadence.
                if (s.running && active.isNotEmpty()) {
                    sendEv(buildMotion(SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE), wait = false)
                }

                val earliest = maxOf(SystemClock.uptimeMillis(), tickStart + cadence.minGapMs - 1L)
                val deadline = origin + cadence.nextAfter(earliest - origin)
                synchronized(s.tickWakeLock) {
                    while (s.running) {
                        val remaining = deadline - SystemClock.uptimeMillis()
                        if (remaining <= 0) break
                        s.tickWakeLock.wait(remaining)
                    }
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: java.util.concurrent.CancellationException) {
            // STOP and a rejected event both end the whole active pointer set.
        } finally {
            s.running = false
            if (active.isNotEmpty() && ownDisplay(s.displayId) &&
                liveTouchSessions[s.displayId].let { it == null || it === s }) {
                runCatching {
                    sendEv(buildMotion(SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL), wait = false)
                }
                active.clear()
            }
            liveTouchSessions.remove(s.displayId, s)
        }
    }

    /**
     * Phase-Locked FSD Direct Multi-Touch Commit State (`commitTouchFrame` / `releaseTouchFrame`):
     * Zero secondary timer thread, zero velocity drift! Every frame from `UnifiedNerve` commits exact
     * 3-finger physical coordinates synchronously on the visual frame clock (`< 0.2ms`), with a
     * lightweight 1.8s deadman auto-cancel watchdog guaranteeing zero stuck fingers.
     */
    private class DirectTouchSession(val displayId: Int) {
        val touch = TouchBuffer(displayId, MAX_DIRECT_POINTERS, 0.12f, 18f)
        data class Ptr(val id: Int, var x: Float, var y: Float, val downAtMs: Long = 0L)
        val lock = Any()
        val active = mutableListOf<Ptr>()
        var downTime = 0L
        var lastEventTime = 0L
        var lastWakePulseMs = 0L
        var lastSeq = 0L
        @Volatile var lastCommitMs = 0L
        var watchdogFuture: ScheduledFuture<*>? = null
        // Non-blocking <28ms min-tap-pulse guard for ultra-brief solitary taps on 30fps Unity/Cocos games;
        // flushed synchronously on the next event so rapid double-taps keep exact order.
        var pendingMicroUpPtrId: Int = -1
        var pendingMicroUpX: Float = 0f
        var pendingMicroUpY: Float = 0f
        var pendingMicroUpGen: Long = 0L
        var pendingMicroUpFuture: ScheduledFuture<*>? = null
    }

    /** Flushes a pending micro-tap UP event under `s.lock`; returns `true` when the final pointer was released (`s.active.isEmpty()`). */
    private fun flushPendingMicroUpLocked(displayId: Int, s: DirectTouchSession): Boolean {
        val pid = s.pendingMicroUpPtrId
        if (pid < 0) return false
        s.pendingMicroUpFuture?.cancel(false)
        s.pendingMicroUpFuture = null
        s.pendingMicroUpPtrId = -1
        s.pendingMicroUpGen++
        val idx = s.active.indexOfFirst { it.id == pid }
        if (idx >= 0) {
            s.active[idx].x = s.pendingMicroUpX
            s.active[idx].y = s.pendingMicroUpY
            val act = if (s.active.size == 1) {
                MotionEvent.ACTION_UP
            } else {
                MotionEvent.ACTION_POINTER_UP or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            }
            dispatchDirectEv(displayId, buildDirectMotion(s, nextDirectEventTimeLocked(s), act, releasingId = pid))
            s.active.removeAt(idx)
            return s.active.isEmpty()
        }
        return false
    }

    private fun armDirectTouchWatchdogLocked(displayId: Int, s: DirectTouchSession) {
        if (s.active.isEmpty()) return
        if (s.watchdogFuture != null && s.watchdogFuture?.isDone != true) return
        s.watchdogFuture = awakeScheduler.scheduleWithFixedDelay(
            {
                synchronized(s.lock) {
                    if (s.active.isEmpty()) {
                        s.watchdogFuture?.cancel(false)
                        s.watchdogFuture = null
                    } else if (SystemClock.uptimeMillis() - s.lastCommitMs > DIRECT_DEADMAN_MS) {
                        s.pendingMicroUpFuture?.cancel(false)
                        s.pendingMicroUpFuture = null
                        s.pendingMicroUpPtrId = -1
                        runCatching {
                            dispatchDirectEv(
                                displayId,
                                buildDirectMotion(s, nextDirectEventTimeLocked(s), MotionEvent.ACTION_CANCEL),
                            )
                        }
                        s.active.clear()
                        s.watchdogFuture?.cancel(false)
                        s.watchdogFuture = null
                    }
                }
            },
            500L,
            500L,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun nextDirectEventTimeLocked(s: DirectTouchSession, refreshDown: Boolean = false): Long {
        val now = SystemClock.uptimeMillis()
        return if (refreshDown) {
            val t = maxOf(now, s.lastEventTime)
            s.downTime = t
            s.lastEventTime = t
            t
        } else {
            val t = maxOf(now, s.downTime, s.lastEventTime)
            s.lastEventTime = t
            t
        }
    }

    private fun buildDirectMotion(
        s: DirectTouchSession,
        eventTime: Long,
        action: Int,
        releasingId: Int = -1,
    ): MotionEvent {
        for (i in s.active.indices) {
            val p = s.active[i]
            s.touch.set(i, p.id, p.x, p.y, if (p.id == releasingId) 0f else 1f)
        }
        return s.touch.event(s.downTime, maxOf(eventTime, s.downTime), action, s.active.size)
    }

    private fun dispatchDirectEv(displayId: Int, ev: MotionEvent) {
        try {
            injectTouch(ev, displayId, waitForResult = false)
        } finally {
            ev.recycle()
        }
    }

    override fun commitTouchFrame(
        displayId: Int,
        activeMask: Int,
        p0x: Int,
        p0y: Int,
        p1x: Int,
        p1y: Int,
        p2x: Int,
        p2y: Int,
    ) {
        if (!permitsInput(displayId)) return
        if (!ownDisplay(displayId)) return
        interruptTimedTouch(displayId)
        val s = directTouchSessions.computeIfAbsent(displayId) { DirectTouchSession(it) }
        fun tx(id: Int) = when (id) { 0 -> p0x; 1 -> p1x; else -> p2x }.coerceAtLeast(1).toFloat()
        fun ty(id: Int) = when (id) { 0 -> p0y; 1 -> p1y; else -> p2y }.coerceAtLeast(1).toFloat()
        var shouldPulseAwake = false
        var allReleased = false

        synchronized(s.lock) {
            val now = SystemClock.uptimeMillis()
            s.lastCommitMs = now
            flushPendingMicroUpLocked(displayId, s)
            if (activeMask != 0 && (s.active.isEmpty() || now - s.lastWakePulseMs >= 1_000L)) {
                s.lastWakePulseMs = now
                shouldPulseAwake = true
            }

            // The final sample belongs to the release too. Apply it before POINTER_UP,
            // including pointers whose active bit just became zero.
            for (pointer in s.active) if (pointer.id in 0..2) {
                pointer.x = tx(pointer.id)
                pointer.y = ty(pointer.id)
            }

            // 1. Release pointers whose bit flipped 1 -> 0 FIRST (strict Android multi-touch order!)
            for (id in 0..2) {
                val want = (activeMask and (1 shl id)) != 0
                if (!want) {
                    val idx = s.active.indexOfFirst { it.id == id }
                    if (idx >= 0) {
                        val act = if (s.active.size == 1) {
                            MotionEvent.ACTION_UP
                        } else {
                            MotionEvent.ACTION_POINTER_UP or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                        }
                        val evTime = nextDirectEventTimeLocked(s)
                        dispatchDirectEv(displayId, buildDirectMotion(s, evTime, act, releasingId = id))
                        s.active.removeAt(idx)
                    }
                }
            }

            // 2. Press pointers whose bit flipped 0 -> 1
            for (id in 0..2) {
                val want = (activeMask and (1 shl id)) != 0
                // The three- and five-pointer APIs share this session.
                if (want && s.active.size < MAX_DIRECT_POINTERS && s.active.none { it.id == id }) {
                    s.active += DirectTouchSession.Ptr(id, tx(id), ty(id), now)
                    val idx = s.active.lastIndex
                    val isFirstDown = s.active.size == 1
                    val evTime = nextDirectEventTimeLocked(s, refreshDown = isFirstDown)
                    val act = if (isFirstDown) {
                        MotionEvent.ACTION_DOWN
                    } else {
                        MotionEvent.ACTION_POINTER_DOWN or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                    }
                    dispatchDirectEv(displayId, buildDirectMotion(s, evTime, act))
                }
            }

            // Existing pointers were updated before release. New pointers already
            // have this frame's coordinates, so only a single dispatch remains.
            if (s.active.isNotEmpty()) {
                dispatchDirectEv(displayId, buildDirectMotion(s, nextDirectEventTimeLocked(s), MotionEvent.ACTION_MOVE))
                armDirectTouchWatchdogLocked(displayId, s)
            } else if (activeMask == 0) {
                allReleased = true
            }
        }
        if (shouldPulseAwake) {
            pulseDisplayAwake(displayId, wakeIfAsleep = false)
        }
        if (allReleased) {
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU) {
                val (d0Task, d0Ime) = captureLegacyDisplay0FocusGuard()
                if (d0Ime) restoreDefaultDisplayFocusIfLegacy(displayId, d0Task, true, settleMs = 0L)
            } else {
                restoreDisplay0TopFocusForOwnFocusVd(displayId, settleMs = 0L)
            }
        }
    }

    /**
     * Sub-pixel 5-pointer real-time multi-touch commit with per-display monotonic `seq` guard,
     * exact release coordinates, non-blocking 28ms min-tap-pulse guard, and 2.5s crash watchdog.
     * `states`: `0 = DOWN/POINTER_DOWN`, `1 = MOVE`, `2 = UP/POINTER_UP`, `3 = CANCEL`.
     */
    override fun commitMultiTouchFrame(
        displayId: Int,
        pointerIds: IntArray?,
        xs: FloatArray?,
        ys: FloatArray?,
        states: IntArray?,
        count: Int,
        seq: Long,
    ) {
        if (!permitsInput(displayId)) return
        if (!ownDisplay(displayId)) return
        interruptTimedTouch(displayId)
        val s = directTouchSessions.computeIfAbsent(displayId) { DirectTouchSession(it) }
        val safeN = minOf(
            count.coerceIn(0, MAX_DIRECT_POINTERS),
            pointerIds?.size ?: 0,
            xs?.size ?: 0,
            ys?.size ?: 0,
            states?.size ?: 0,
        )
        var shouldPulseAwake = false
        var allReleased = false

        synchronized(s.lock) {
            val now = SystemClock.uptimeMillis()
            // Strict per-display monotonic seq guard for out-of-order oneway Binder frames.
            if (seq > 0L) {
                val resetAfterIdle = s.active.isEmpty() && seq == 1L && (now - s.lastCommitMs) >= 150L
                if (!resetAfterIdle && seq <= s.lastSeq) return
                s.lastSeq = seq
            }
            s.lastCommitMs = now
            // Synchronously flush any pending <28ms single-tap UP before processing next event!
            flushPendingMicroUpLocked(displayId, s)

            // 0. Explicit CANCEL cancels the active multi-touch stream cleanly.
            var hasCancel = false
            for (i in 0 until safeN) {
                if (states!![i] == MULTI_TOUCH_STATE_CANCEL) {
                    hasCancel = true
                    break
                }
            }
            if (hasCancel) {
                if (s.active.isNotEmpty()) {
                    dispatchDirectEv(displayId, buildDirectMotion(s, nextDirectEventTimeLocked(s), MotionEvent.ACTION_CANCEL))
                    s.active.clear()
                    allReleased = true
                }
                return@synchronized
            }

            // Empty snapshot cleanly releases all remaining active pointers.
            if (safeN == 0) {
                if (s.active.isNotEmpty()) {
                    while (s.active.isNotEmpty()) {
                        val idx = s.active.lastIndex
                        val pid = s.active[idx].id
                        val act = if (s.active.size == 1) {
                            MotionEvent.ACTION_UP
                        } else {
                            MotionEvent.ACTION_POINTER_UP or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                        }
                        dispatchDirectEv(displayId, buildDirectMotion(s, nextDirectEventTimeLocked(s), act, releasingId = pid))
                        s.active.removeAt(idx)
                    }
                    allReleased = true
                }
                return@synchronized
            }

            if (s.active.isEmpty() || now - s.lastWakePulseMs >= 1_000L) {
                s.lastWakePulseMs = now
                shouldPulseAwake = true
            }

            // 1. Update already-active pointers' sub-pixel coordinates FIRST so POINTER_UP & POINTER_DOWN carry fresh coords.
            var movedAny = false
            for (i in 0 until safeN) {
                val st = states!![i]
                if (st != MULTI_TOUCH_STATE_DOWN && st != MULTI_TOUCH_STATE_MOVE) continue
                val pid = pointerIds!![i].coerceAtLeast(0)
                val nx = xs!![i].takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: continue
                val ny = ys!![i].takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: continue
                val existing = s.active.firstOrNull { it.id == pid }
                if (existing != null) {
                    if (kotlin.math.abs(nx - existing.x) >= DIRECT_MOVE_EPSILON_PX ||
                        kotlin.math.abs(ny - existing.y) >= DIRECT_MOVE_EPSILON_PX
                    ) {
                        existing.x = nx
                        existing.y = ny
                        movedAny = true
                    }
                }
            }

            // 2. Release pointers marked UP (state == 2) using their EXACT final sub-pixel release coordinates.
            var releasedAny = false
            for (i in 0 until safeN) {
                if (states!![i] != MULTI_TOUCH_STATE_UP) continue
                val pid = pointerIds!![i].coerceAtLeast(0)
                val rx = xs!![i].takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
                val ry = ys!![i].takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
                val idx = s.active.indexOfFirst { it.id == pid }
                if (idx >= 0) {
                    val ptr = s.active[idx]
                    ptr.x = rx
                    ptr.y = ry
                    val heldMs = now - ptr.downAtMs
                    // Non-blocking 28ms min-tap-pulse ONLY for ultra-brief solitary taps on 30fps games!
                    if (s.active.size == 1 && safeN == 1 && heldMs in 0L until MIN_SINGLE_TAP_PULSE_MS) {
                        val delayMs = MIN_SINGLE_TAP_PULSE_MS - heldMs
                        val gen = ++s.pendingMicroUpGen
                        s.pendingMicroUpPtrId = pid
                        s.pendingMicroUpX = rx
                        s.pendingMicroUpY = ry
                        s.pendingMicroUpFuture = awakeScheduler.schedule(
                            {
                                val flushedFinalUp = synchronized(s.lock) {
                                    if (s.pendingMicroUpGen == gen && s.pendingMicroUpPtrId == pid) {
                                        flushPendingMicroUpLocked(displayId, s)
                                    } else {
                                        false
                                    }
                                }
                                if (flushedFinalUp) {
                                    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU) {
                                        val (d0Task, d0Ime) = captureLegacyDisplay0FocusGuard()
                                        if (d0Ime) restoreDefaultDisplayFocusIfLegacy(displayId, d0Task, true, settleMs = 0L)
                                    } else {
                                        restoreDisplay0TopFocusForOwnFocusVd(displayId, settleMs = 0L)
                                    }
                                }
                            },
                            delayMs,
                            TimeUnit.MILLISECONDS,
                        )
                        releasedAny = true
                        continue
                    }
                    val act = if (s.active.size == 1) {
                        MotionEvent.ACTION_UP
                    } else {
                        MotionEvent.ACTION_POINTER_UP or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                    }
                    dispatchDirectEv(displayId, buildDirectMotion(s, nextDirectEventTimeLocked(s), act, releasingId = pid))
                    s.active.removeAt(idx)
                    releasedAny = true
                }
            }

            // 3. Press newly active pointers (ACTION_DOWN on 0->1, ACTION_POINTER_DOWN on k->k+1).
            var pressedAny = false
            for (i in 0 until safeN) {
                val st = states!![i]
                if (st != MULTI_TOUCH_STATE_DOWN && st != MULTI_TOUCH_STATE_MOVE) continue
                val pid = pointerIds!![i].coerceAtLeast(0)
                if (s.active.any { it.id == pid } || s.active.size >= MAX_DIRECT_POINTERS) continue
                val nx = xs!![i].takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: continue
                val ny = ys!![i].takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: continue
                s.active += DirectTouchSession.Ptr(pid, nx, ny, now)
                val idx = s.active.lastIndex
                val isFirstDown = s.active.size == 1
                val evTime = nextDirectEventTimeLocked(s, refreshDown = isFirstDown)
                val act = if (isFirstDown) {
                    MotionEvent.ACTION_DOWN
                } else {
                    MotionEvent.ACTION_POINTER_DOWN or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                }
                dispatchDirectEv(displayId, buildDirectMotion(s, evTime, act))
                pressedAny = true
            }

            // 4. Emit ONE unified ACTION_MOVE only when an existing pointer actually moved (zero redundant spam).
            if (s.active.isNotEmpty() && movedAny && !pressedAny && !releasedAny) {
                dispatchDirectEv(displayId, buildDirectMotion(s, nextDirectEventTimeLocked(s), MotionEvent.ACTION_MOVE))
            }

            // 5. Arm 2.5s crash watchdog while any pointer remains active.
            if (s.active.isNotEmpty()) {
                armDirectTouchWatchdogLocked(displayId, s)
            } else if (releasedAny) {
                allReleased = true
            }
        }
        if (shouldPulseAwake) {
            pulseDisplayAwake(displayId, wakeIfAsleep = false)
        }
        if (allReleased) {
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU) {
                val (d0Task, d0Ime) = captureLegacyDisplay0FocusGuard()
                if (d0Ime) restoreDefaultDisplayFocusIfLegacy(displayId, d0Task, true, settleMs = 0L)
            } else {
                restoreDisplay0TopFocusForOwnFocusVd(displayId, settleMs = 0L)
            }
        }
    }

    override fun releaseTouchFrame(displayId: Int) {
        interruptTimedTouch(displayId)
        val s = directTouchSessions.remove(displayId) ?: return
        synchronized(s.lock) {
            s.watchdogFuture?.cancel(false)
            s.watchdogFuture = null
            s.pendingMicroUpFuture?.cancel(false)
            s.pendingMicroUpFuture = null
            s.pendingMicroUpPtrId = -1
            if (s.active.isNotEmpty()) {
                runCatching {
                    dispatchDirectEv(
                        displayId,
                        buildDirectMotion(s, nextDirectEventTimeLocked(s), MotionEvent.ACTION_CANCEL),
                    )
                }
                s.active.clear()
            }
        }
    }

    override fun dumpUiXml(displayId: Int): String {
        if (!ownDisplay(displayId)) return ""
        val topPkg = topPackageOnDisplay(displayId)
        // Android's `uiautomator dump` only dumps Display 0 and takes 1.5–6s per invocation.
        // Never stall background VirtualDisplay steps on Display-0 uiautomator; return fast metadata.
        if (displayId == 0) {
            val tmpPath = "/data/local/tmp/sol_next_ui_$displayId.xml"
            val (code, _) = sh("uiautomator", "dump", tmpPath)
            if (code == 0) {
                val file = File(tmpPath)
                val xml = runCatching { file.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
                runCatching { file.delete() }
                if (xml.contains("<hierarchy") && (topPkg.isBlank() || xml.contains("package=\"$topPkg\""))) {
                    return xml
                }
            }
        }
        // Fast structured XML metadata for displayId
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<hierarchy displayId=\"").append(displayId).append("\" package=\"").append(escapeXml(topPkg)).append("\">\n")
        if (topPkg.isNotBlank()) {
            sb.append("  <node index=\"0\" package=\"").append(escapeXml(topPkg))
                .append("\" text=\"").append(escapeXml(topPkg))
                .append("\" bounds=\"[0,0][720,1600]\" />\n")
        }
        sb.append("</hierarchy>")
        return sb.toString()
    }

    override fun topPackageOnDisplay(displayId: Int): String {
        if (!permitsInput(displayId)) return ""
        if (!ownDisplay(displayId)) return ""
        runCatching {
            val topTask = displayTasks?.top(displayId) ?: return@runCatching null
            (taskTopActivity.get(topTask) as? ComponentName)?.packageName
                ?: (taskBaseActivity.get(topTask) as? ComponentName)?.packageName
        }.getOrNull()?.takeIf { it.isNotBlank() }?.let {
            lastTopPkgByDisplay[displayId] = it
            return it
        }

        // Throttle heavy `dumpsys activity activities` fallback to at most once every 3s so rapid
        // virtual-screen taps/swipes NEVER stall Binder threads!
        val now = SystemClock.uptimeMillis()
        val lastRun = lastDumpsysAtByDisplay[displayId] ?: 0L
        if (now - lastRun < 3_000L) {
            return lastTopPkgByDisplay[displayId].orEmpty()
        }
        lastDumpsysAtByDisplay[displayId] = now
        val (_, out) = sh("dumpsys", "activity", "activities")
        val (foundSection, parsedPkg) = parseTopPackageFromDumpsys(out, displayId)
        if (!parsedPkg.isNullOrBlank()) {
            lastTopPkgByDisplay[displayId] = parsedPkg
            return parsedPkg
        }
        if (foundSection) {
            // Authoritative confirmation that this display currently has no resumed activity.
            lastTopPkgByDisplay.remove(displayId)
            return ""
        }
        return lastTopPkgByDisplay[displayId].orEmpty()
    }

    override fun moveTopTaskToDefaultDisplay(displayId: Int): Boolean {
        if (!ownDisplay(displayId)) return false
        val taskId = topTaskId(displayId) ?: return false
        if (!virtualAudio.beforeMove(displayId)) return false
        return try {
            moveAfterRestoringAudio(displayId, taskId)
        } finally {
            virtualAudio.afterMove(displayId)
        }
    }

    private fun moveAfterRestoringAudio(displayId: Int, taskId: Int): Boolean {
        val moved = runCatching {
            val tm = taskManager ?: return@runCatching false
            val api37Move = cachedMoveRootTaskToDisplayOnTopOrBottomMethod
            if (api37Move != null) {
                api37Move.invoke(tm, taskId, Display.DEFAULT_DISPLAY, true)
                true
            } else {
                tm.javaClass.getMethod("moveRootTaskToDisplay", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                    .invoke(tm, taskId, Display.DEFAULT_DISPLAY)
                true
            }
        }.getOrElse {
            exec("am", "display", "move-stack", "$taskId", "${Display.DEFAULT_DISPLAY}") == 0
        }
        if (moved) {
            resetTaskBoundsForDefaultDisplay(taskId)
            lastTopPkgByDisplay.remove(displayId)
            lastDumpsysAtByDisplay.remove(displayId)
        }
        return moved
    }

    override fun ping(): Boolean = true

    override fun identity(): IntArray = intArrayOf(Process.myUid(), Process.myPid(), ai.sol.next.BuildConfig.VERSION_CODE,
        CliSingleInput.HELPER_FEATURES)

    override fun runShellCommand(command: String): String {
        val clean = command.trim()
        if (clean.isEmpty()) return "ERR:-1:empty command"
        if (clean.startsWith(INTERNAL_DISPLAY_FLAGS_CMD_PREFIX)) {
            val id = clean.removePrefix(INTERNAL_DISPLAY_FLAGS_CMD_PREFIX).trim().toIntOrNull()
            val flags = if (id != null) displayFlagsByDisplay[id] else null
            return if (flags != null) "OK:$flags" else "ERR:1:unknown_display"
        }
        if (clean.startsWith(INTERNAL_DISPLAY_SECURE_CMD_PREFIX)) {
            val id = clean.removePrefix(INTERNAL_DISPLAY_SECURE_CMD_PREFIX).trim().toIntOrNull()
                ?: return "ERR:1:invalid_display"
            val timeout = TimeUnit.SECONDS.toMillis(CMD_TIMEOUT_SEC)
            val out = try {
                val window = (cachedWindowManagerService as? IInterface)?.asBinder()
                if (window != null) WindowSnapshot.read(window, timeout) else {
                    // Some OEM versions expose dumpsys but no IWindowManager proxy.
                    val proc = ProcessBuilder("dumpsys", "window", "windows").redirectErrorStream(true).start()
                    val (code, dump) = readWindowDump(proc, timeout)
                    if (code != 0) return "ERR:1:secure_probe_unavailable"
                    dump
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return "ERR:1:secure_probe_unavailable"
            } catch (_: Exception) {
                return "ERR:1:secure_probe_unavailable"
            }
            val isSecure = SolVirtualDisplay.checkedWindowProtection(out, id)
                ?: return "ERR:1:secure_probe_unavailable"
            return if (isSecure) "OK:1" else "OK:0"
        }
        val detailed = clean.startsWith(INTERNAL_DISPLAY_HEALTH_DETAIL_CMD_PREFIX)
        if (detailed || clean.startsWith(INTERNAL_DISPLAY_HEALTH_CMD_PREFIX)) {
            val id = clean.substringAfter(':').trim().toIntOrNull()
                ?: return if (detailed) "ERR:1:invalid_display" else "DEAD"
            return displayHealthReply(
                detailed, ownDisplay(id),
                readState = { displayManager.getDisplay(id)?.takeIf { it.isValid }?.state },
                cleanup = { cleanupDisplayStateOnly(id) },
            ) { state ->
                if (detailed) {
                    val surfaceValid = synchronized(displays) { displays[id]?.surface?.isValid == true }
                    val group = displayGroupByDisplay[id] ?: DEFAULT_DISPLAY_GROUP
                    val paused = if (displayPausedBySystem[id] == true) 1 else 0
                    val pkg = lastTopPkgByDisplay[id].orEmpty()
                    return@displayHealthReply "OK:alive=1;state=$state;group=$group;paused=$paused;surf=${if (surfaceValid) 1 else 0};pkg=$pkg"
                }
                val spec = displaySpecsByDisplay[id]
                val rot = getDisplayRotation(id)
                val sideways = rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270
                val baseW = spec?.first ?: 0
                val baseH = spec?.second ?: 0
                val logicalW = if (sideways) baseH else baseW
                val logicalH = if (sideways) baseW else baseH
                val topPkg = lastTopPkgByDisplay[id].orEmpty().ifBlank {
                    runCatching { topPackageOnDisplay(id) }.getOrDefault("")
                }
                "ALIVE:$logicalW:$logicalH:$rot:$state:$topPkg"
            }
        }
        if (clean.startsWith(INTERNAL_DISPLAY_WAKE_CMD_PREFIX)) {
            val id = clean.removePrefix(INTERNAL_DISPLAY_WAKE_CMD_PREFIX).trim().toIntOrNull()
                ?: return "ERR:1:invalid_display"
            val ok = thawAndNudgeDisplay(id, nudgeResize = false)
            return if (ok) "OK:1" else "ERR:1:display_dead"
        }
        if (clean.startsWith(INTERNAL_DISPLAY_NUDGE_CMD_PREFIX)) {
            val id = clean.removePrefix(INTERNAL_DISPLAY_NUDGE_CMD_PREFIX).trim().toIntOrNull()
                ?: return "ERR:1:invalid_display"
            val ok = thawAndNudgeDisplay(id, nudgeResize = true)
            return if (ok) "OK:1" else "ERR:1:display_dead"
        }
        if (clean.startsWith(INTERNAL_DISPLAY_EVACUATE_CMD_PREFIX)) {
            val parts = clean.removePrefix(INTERNAL_DISPLAY_EVACUATE_CMD_PREFIX).split(':')
            val fromId = parts.getOrNull(0)?.toIntOrNull() ?: return "ERR:1:bad_from"
            val toId = parts.getOrNull(1)?.toIntOrNull() ?: return "ERR:1:bad_to"
            val pkgHint = parts.getOrNull(2).orEmpty()
            val ok = evacuateTaskBetweenDisplays(fromId, toId, pkgHint)
            return if (ok) "OK:1" else "ERR:1:evacuate_failed"
        }
        if (clean.startsWith(INTERNAL_CLIPBOARD_SET_CMD_PREFIX)) {
            if (mobileIsolation) return "ERR:1:use_scoped_input"
            val b64 = clean.removePrefix(INTERNAL_CLIPBOARD_SET_CMD_PREFIX).trim()
            val decoded = runCatching {
                String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull() ?: return "ERR:1:bad_base64"
            val ok = synchronized(clipLock) {
                setClipboardViaDirectBinder(decoded) || setClipboardViaCachedManager(decoded)
            }
            return if (ok) "OK:1" else "ERR:1:clipboard_set_failed"
        }
        if (clean.startsWith(INTERNAL_ANTIFREEZE_KEEPALIVE_CMD_PREFIX)) {
            val pkg = clean.removePrefix(INTERNAL_ANTIFREEZE_KEEPALIVE_CMD_PREFIX).trim()
            enqueueAntiFreezeKeepalive(pkg)
            return "OK:1"
        }
        if (clean.startsWith(INTERNAL_KEEPALIVE_PKG_CMD_PREFIX)) {
            val pkg = clean.removePrefix(INTERNAL_KEEPALIVE_PKG_CMD_PREFIX).trim()
            enqueueAntiFreezeKeepalive(pkg)
            return "OK:1"
        }
        if (clean.startsWith(VirtualWechat.CLONE)) {
            val id = clean.removePrefix(VirtualWechat.CLONE).toIntOrNull() ?: return "ERR:1:display"
            return if (launchWechat(id, true)) "OK:1" else "ERR:1:profile"
        }
        if (clean.startsWith(VirtualWechat.VERIFY)) {
            val id = clean.removePrefix(VirtualWechat.VERIFY).toIntOrNull() ?: return "ERR:1:display"
            if (!ownDisplay(id) || !wechatTop(id, myUser)) return "ERR:1:profile"
            wechatUsers.putIfAbsent(id, myUser)
            return if (bindingOn(id) == VirtualWechat.Binding.PRIMARY) "OK:1" else "ERR:1:profile"
        }
        if (clean.startsWith(VirtualWechat.STATE)) {
            val id = clean.removePrefix(VirtualWechat.STATE).toIntOrNull() ?: return "ERR:1:display"
            val binding = bindingOn(id) ?: return "ERR:1:profile"
            return "OK:" + binding.name
        }
        if (clean.startsWith(VirtualAudioGuard.PREFIX)) {
            return virtualAudio.execute(clean.removePrefix(VirtualAudioGuard.PREFIX))
        }
        if (clean == INTERNAL_HEAL_DISPLAY0_TASKS_CMD) {
            val healed = healDisplay0Tasks(healAllNonFullscreen = false)
            return "OK:$healed"
        }
        if (clean == INTERNAL_RESCUE_SYSTEM_DISPLAY_CMD) {
            return rescueSystemDisplayDefaults()
        }
        if (clean.startsWith(INTERNAL_DISPLAY_REHOME_BOUNCE_CMD_PREFIX)) {
            if (mobileIsolation) return "OK:"
            val parts = clean.removePrefix(INTERNAL_DISPLAY_REHOME_BOUNCE_CMD_PREFIX).split(':')
            val id = parts.getOrNull(0)?.toIntOrNull() ?: return "ERR:1:bad_display"
            val prevD0Tid = parts.getOrNull(1)?.toIntOrNull() ?: -1
            val prevD0Pkg = parts.getOrNull(2).orEmpty().trim()
            val selfPkg = parts.getOrNull(3).orEmpty().trim()
            val pulled = pullBouncedTaskToVirtualDisplay(id, prevD0Tid, prevD0Pkg, selfPkg)
            return if (!pulled.isNullOrBlank()) "OK:$pulled" else "OK:"
        }
        if (clean.startsWith(INTERNAL_SELF_OTA_INSTALL_CMD_PREFIX)) {
            return handleVerifiedSelfOtaInstall(clean.removePrefix(INTERNAL_SELF_OTA_INSTALL_CMD_PREFIX))
        }
        if (clean == INTERNAL_FOCUS_DISPLAY0_CMD) {
            val ok = synchronized(legacyFocusSnapLock) {
                val now = SystemClock.uptimeMillis()
                lastDisplay0UserInputRequestAtMs = now
                displayFocusRecovery.request(now, skydiveInputActive()) && restoreDisplay0TopFocusNow()
            }
            return if (ok) "OK:1" else "OK:0"
        }
        if (clean.startsWith(INTERNAL_FOCUS_DISPLAY0_IF_SAFE_CMD_PREFIX)) {
            val id = clean.removePrefix(INTERNAL_FOCUS_DISPLAY0_IF_SAFE_CMD_PREFIX).trim().toIntOrNull()
                ?: return "ERR:1:invalid_display"
            if (!ownDisplay(id) || skydiveInputActive() || timedOwners.containsKey(id) ||
                liveTouchSessions[id]?.running == true || directTouchSessions[id]?.let { synchronized(it.lock) { it.active.isNotEmpty() } } == true
            ) return "OK:0"
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU) {
                val (d0Task, d0Ime) = captureLegacyDisplay0FocusGuard()
                if (d0Ime) restoreDefaultDisplayFocusIfLegacy(id, d0Task, true, settleMs = 0L)
            } else {
                restoreDisplay0TopFocusForOwnFocusVd(id, settleMs = 0L)
            }
            return "OK:1"
        }
        if (clean.startsWith(INTERNAL_DISPLAY_FOCUSED_INPUT_CMD_PREFIX)) {
            val id = clean.removePrefix(INTERNAL_DISPLAY_FOCUSED_INPUT_CMD_PREFIX).trim().toIntOrNull()
                ?: return "ERR:1:invalid_display"
            if (!ownDisplay(id) || !permitsInput(id)) return "OK:0"
            val focused = runCatching { shellUiTree.readFocusedInputText(id) != null }.getOrDefault(false)
            return if (focused) "OK:1" else "OK:0"
        }
        val (code, out) = sh("/system/bin/sh", "-c", clean)
        val trimmed = out.trim().take(16_384)
        return if (code == 0) "OK:$trimmed" else "ERR:$code:$trimmed"
    }

    override fun probeCallAudio(mode: Int): Bundle = callAudio.probe(mode)

    override fun openCallAudio(mode: Int, owner: IBinder): Bundle = callAudio.open(mode, owner)

    override fun stopCallAudio(owner: IBinder) {
        callAudio.stop(owner)
    }

    override fun flushCallAudio(owner: IBinder): Boolean = callAudio.flush(owner)

    override fun callAudioStats(owner: IBinder): Bundle = callAudio.stats(owner)

    @SuppressLint("PrivateApi")
    override fun getDisplayRotation(displayId: Int): Int {
        // Query system_server DisplayManagerGlobal FIRST — always reflects live orientation immediately
        // (including ROTATION_90 -> ROTATION_0 transitions where the local Display cache can lag!).
        val globalRot = runCatching {
            val global = Class.forName("android.hardware.display.DisplayManagerGlobal")
                .getMethod("getInstance").invoke(null)!!
            val info = global.javaClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
                .invoke(global, displayId)!!
            info.javaClass.getField("rotation").getInt(info)
        }.getOrNull()
        if (globalRot != null && globalRot in Surface.ROTATION_0..Surface.ROTATION_270) {
            return globalRot
        }
        val localRot = synchronized(displays) { displays[displayId]?.display?.rotation }
        if (localRot != null && localRot in Surface.ROTATION_0..Surface.ROTATION_270) {
            return localRot
        }
        return Surface.ROTATION_0
    }

    override fun dumpUiTreeTsv(displayId: Int, width: Int, height: Int): String =
        if (permitsInput(displayId)) shellUiTree.dumpUiTreeTsv(displayId, width, height) else ""

    override fun dumpFreshUiTreeTsv(displayId: Int, width: Int, height: Int): String =
        if (displayId > 0 && permitsInput(displayId)) shellUiTree.dumpUiTreeTsv(displayId, width, height, fresh = true) else ""

    override fun isUiAutomationReady(): Boolean = shellUiTree.isReady()

    override fun readFocusedInputText(displayId: Int): String? =
        if (permitsInput(displayId)) shellUiTree.readFocusedInputText(displayId) else null

    override fun performNodeAction(displayId: Int, query: String?, actionType: Int, textArg: String?): Int {
        if (actionType == SolShellUiTree.ACTION_INPUT_BEGIN) {
            if (!ownDisplay(displayId) || !permitsInput(displayId) || displayId <= 0) return 0
            val (task, ime) = captureLegacyDisplay0FocusGuard()
            synchronized(legacyFocusSnapLock) {
                skydiveInputUntil[displayId] = SkydiveInputGuard(SystemClock.uptimeMillis() + 5_000L, task, ime)
            }
            return 1
        }
        if (actionType == SolShellUiTree.ACTION_INPUT_END) {
            val guard = skydiveInputUntil[displayId] ?: return 0
            val canRestore = ownDisplay(displayId) && !timedOwners.containsKey(displayId) && liveTouchSessions[displayId]?.running != true &&
                directTouchSessions[displayId]?.let { synchronized(it.lock) { it.active.isNotEmpty() } } != true
            // Don't drop the guard of a newer begin while checking active touch sessions.
            val restored = synchronized(legacyFocusSnapLock) {
                if (skydiveInputUntil[displayId] !== guard) return 0
                skydiveInputUntil.remove(displayId)
                canRestore && displayFocusRecovery.take(SystemClock.uptimeMillis(), skydiveInputActive()) &&
                    restoreDisplay0TopFocusNow()
            }
            if (canRestore) {
                if (restored) {
                    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU)
                        setIsolatedHideImePolicy(displayId, allowShellFallback = false, retryForDisplayReady = false)
                    return 1
                }
                val (task, ime) = captureLegacyDisplay0FocusGuard()
                restoreDefaultDisplayFocusIfLegacy(displayId, task ?: guard.taskId, ime || guard.imeVisible, settleMs = 0L)
            }
            return 1
        }
        if (actionType == SolShellUiTree.ACTION_INPUT_PASTE) {
            if (displayId <= 0 || !ownDisplay(displayId) || !permitsInput(displayId) || query == null ||
                textArg.isNullOrEmpty() || skydiveInputUntil[displayId]?.untilMs?.let { it > SystemClock.uptimeMillis() } != true
            ) return 0
            val key = shellUiTree.preparePaste(displayId, query, null) ?: return 0
            val editorIdentity = shellUiTree.captureFocusedEditorIdentity(displayId) ?: return 0
            return if (injectUnicodeViaClipboard(
                    displayId = displayId,
                    text = textArg,
                    prepare = { shellUiTree.preparePaste(displayId, query, key) == key },
                    revalidateTarget = { shellUiTree.verifyFocusedEditorIdentity(displayId, editorIdentity) },
                )
            ) 1 else 0
        }
        if (actionType == SolShellUiTree.ACTION_EDIT_SHORTCUT) {
            if (displayId <= 0 || !ownDisplay(displayId) || !permitsInput(displayId) || query.isNullOrBlank() ||
                textArg == null || wechatUsers[displayId]?.let { it != myUser } == true ||
                skydiveInputUntil[displayId]?.untilMs?.let { it > SystemClock.uptimeMillis() } != true
            ) return 0
            val stroke = ai.sol.next.skydive.SkydiveInput.shortcut(textArg)
            if (stroke == null && textArg != "clear") return 0
            val uid = topTaskUid(displayId)
            val ok = shellUiTree.performEditorShortcut(displayId, query, textArg) {
                if (stroke == null || !ownDisplay(displayId) || !permitsInput(displayId)) return@performEditorShortcut false
                // Pick the route before DOWN. Never replay a cut, paste or undo on an ambiguous receipt.
                val targeted = uid != null && cachedInjectToUidMethod != null
                val now = SystemClock.uptimeMillis()
                fun send(action: Int, flags: Int = 0): Boolean {
                    val event = KeyEvent(now, SystemClock.uptimeMillis(), action, stroke.code, 0,
                        stroke.meta, VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD)
                    return if (targeted) injectInputToUid(event, displayId, requireNotNull(uid))
                        else injectInput(event, displayId, waitForResult = true)
                }
                val down = send(KeyEvent.ACTION_DOWN)
                send(KeyEvent.ACTION_UP, if (down) 0 else KeyEvent.FLAG_CANCELED) && down
            }
            return if (ok) 1 else 0
        }
        if (actionType == CliSingleInput.ACTION_BACK_ONCE) {
            if (query.isNullOrBlank() || textArg != null) return 0
            return if (sendKey(displayId, KeyEvent.KEYCODE_BACK, query)) 1 else 0
        }
        return if (permitsInput(displayId)) shellUiTree.performNodeAction(displayId, query, actionType, textArg) else -1
    }

    /**
     * Authoritative 1:1 Display 0 hardware geometry directly from `DisplayManagerGlobal.getDisplayInfo(0)`.
     * Returns `[naturalWidth, naturalHeight, logicalDensityDpi, refreshRateX100, currentRotation]`.
     */
    @SuppressLint("PrivateApi")
    override fun getDefaultDisplaySpec(): IntArray {
        val fromGlobal = runCatching {
            val global = Class.forName("android.hardware.display.DisplayManagerGlobal")
                .getMethod("getInstance").invoke(null)!!
            val info = global.javaClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
                .invoke(global, Display.DEFAULT_DISPLAY)!!
            val cls = info.javaClass
            val lw = cls.getField("logicalWidth").getInt(info)
            val lh = cls.getField("logicalHeight").getInt(info)
            val rot = cls.getField("rotation").getInt(info)
            val dpi = cls.getField("logicalDensityDpi").getInt(info)
            val hz = runCatching { (cls.getMethod("getRefreshRate").invoke(info) as? Float) ?: 60f }
                .getOrDefault(60f)
            val sideways = rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270
            val natW = if (sideways) lh else lw
            val natH = if (sideways) lw else lh
            if (natW > 0 && natH > 0 && dpi > 0) {
                intArrayOf(natW, natH, dpi, (hz * 100f).toInt().coerceIn(3000, 24000), rot)
            } else null
        }.getOrNull()
        if (fromGlobal != null) return fromGlobal

        val main = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        if (main != null) {
            val mode = main.mode
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            main.getRealMetrics(dm)
            val rot = main.rotation
            val sideways = rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270
            val w = if (dm.widthPixels > 0) dm.widthPixels else mode.physicalWidth
            val h = if (dm.heightPixels > 0) dm.heightPixels else mode.physicalHeight
            val natW = if (sideways) h else w
            val natH = if (sideways) w else h
            val dpi = dm.densityDpi.takeIf { it > 0 } ?: 420
            val hz = (main.refreshRate * 100f).toInt().coerceIn(3000, 24000)
            if (natW > 0 && natH > 0) return intArrayOf(natW, natH, dpi, hz, rot)
        }
        return intArrayOf(0, 0, 0, 6000, Surface.ROTATION_0)
    }

    private fun ownDisplay(displayId: Int): Boolean =
        displayId > Display.DEFAULT_DISPLAY && synchronized(displays) { displayId in displays }

    private fun invalidateTopPackageCache(displayId: Int) {
        lastTopPkgByDisplay.remove(displayId)
        lastDumpsysAtByDisplay.remove(displayId)
    }

    private fun resolveLauncherIntentFallback(pkg: String): Intent? = runCatching {
        val query = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(pkg)
        @Suppress("DEPRECATION")
        val resolved = context.packageManager.queryIntentActivities(query, 0)
            .firstOrNull { it.activityInfo != null }
            ?: return@runCatching null
        val cn = ComponentName(resolved.activityInfo.packageName, resolved.activityInfo.name)
        Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(cn)
    }.getOrNull()

    private fun resolveTargetPackageForIntent(intent: Intent): String? {
        intent.component?.packageName?.takeIf { it.isNotBlank() }?.let { return it }
        intent.`package`?.takeIf { it.isNotBlank() }?.let { return it }
        val resolvedPkg = runCatching {
            @Suppress("DEPRECATION")
            val ri = context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ri?.activityInfo?.packageName
        }.getOrNull()?.takeIf { it.isNotBlank() && it != "android" }
        if (resolvedPkg != null) return resolvedPkg
        if (intent.action == android.provider.Settings.ACTION_SETTINGS) return "com.android.settings"
        return null
    }

    @SuppressLint("PrivateApi")
    private fun foregroundPackageOnDisplay0(): String? = runCatching {
        val topTask = displayTasks?.top(Display.DEFAULT_DISPLAY) ?: return@runCatching null
        if (mobileIsolation && taskInfoClass.getField("displayId").getInt(topTask) != Display.DEFAULT_DISPLAY) {
            return@runCatching null
        }
        val topAct = runCatching { taskInfoClass.getField("topActivity").get(topTask) as? ComponentName }.getOrNull()
        // A task's root can belong to another package. Mobile launches need the live top.
        if (mobileIsolation || topAct != null) return@runCatching topAct?.packageName?.takeIf { it.isNotBlank() }
        (taskInfoClass.getField("baseActivity").get(topTask) as? ComponentName)?.packageName?.takeIf { it.isNotBlank() }
    }.getOrNull()

    @get:SuppressLint("PrivateApi")
    private val startActivityAsUserMethod: Method? by lazy {
        runCatching {
            val methods = taskManager?.javaClass?.methods?.filter { it.name == "startActivityAsUser" }.orEmpty()
            methods.firstOrNull { it.parameterTypes.size == 12 }
                ?: methods.firstOrNull { it.parameterTypes.size == 11 }
        }.getOrNull()
    }

    @SuppressLint("PrivateApi")
    private fun startActivityAsShell(
        displayId: Int,
        intent: Intent,
        targetPkg: String?,
        virtualHome: Boolean = false,
        command: () -> Boolean,
    ): Boolean {
        val home = if (virtualHome) VirtualLaunchIsolation.Home(displayId, myUser,
            intent.component?.flattenToShortString(), topTaskId(Display.DEFAULT_DISPLAY) ?: return false) else null
        val surface = synchronized(displays) { displays[displayId] } ?: return false
        fun stillOwned() = ownDisplay(displayId) && synchronized(displays) { displays[displayId] === surface } &&
            (home == null || topTaskId(Display.DEFAULT_DISPLAY) == home.mainTask)
        val tm = taskManager
        val (d0TaskId, d0ImeVisible) = captureLegacyDisplay0FocusGuard()
        val optsObj = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
        // HyperOS 3 / Android 15-16 Display Pinning: explicitly enforce FULLSCREEN windowing mode &
        // caller display so MIUI Freeform/ActivityStarter doesn't hijack an existing Display-0 task!
        runCatching {
            optsObj.javaClass.getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType)
                .invoke(optsObj, WINDOWING_MODE_FULLSCREEN)
        }
        runCatching {
            optsObj.javaClass.getMethod("setCallerDisplayId", Int::class.javaPrimitiveType)
                .invoke(optsObj, displayId)
        }
        // On Android 14–16 we have FLAG_OWN_FOCUS + FLAG_STEAL_TOP_FOCUS_DISABLED so we never need
        // `setAvoidMoveToFront()` (which could keep a reused task behind another task on our VD).
        // On Android <= 13 (TIRAMISU), those flags DO NOT EXIST: calling `setAvoidMoveToFront()` ONLY when
        // Display 0's IME is actively open stops `ActivityStarter` from calling `setFocusedDisplay(displayId)`
        // and ripping Display 0's soft keyboard away without starving VD games like 《问道》 of focus!
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU) {
            val existingTasks = tasksOnDisplay(displayId)
            val hasOtherTaskOnVd = existingTasks.any { t ->
                val topAct = runCatching { taskInfoClass.getField("topActivity").get(t) as? ComponentName }.getOrNull()
                targetPkg != null && topAct != null && !topAct.packageName.equals(targetPkg, ignoreCase = true)
            }
            if (shouldUseAvoidMoveToFrontOnLegacy(Build.VERSION.SDK_INT, hasOtherTaskOnVd, d0ImeVisible)) {
                runCatching {
                    optsObj.javaClass.getMethod("setAvoidMoveToFront").invoke(optsObj)
                }
            }
        }
        if (home == null && !targetPkg.isNullOrBlank()) {
            hostedPackagesOnVirtualDisplay.add(targetPkg)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
        if (isHyperOsShellDevice() || isHarmonyOsShellDevice() || isColorOsShellDevice()) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        }
        val options = optsObj.toBundle()
        val method = startActivityAsUserMethod
        // Resolve the transport first. Once submitted, even an exception or a slow first
        // frame may mean the activity started. Only observe the target from then on.
        val d0FgPkg = foregroundPackageOnDisplay0()
        return VirtualLaunchIsolation.launch(
            targetPkg, d0FgPkg, mobileIsolation, owned = ::stillOwned,
            home = home, binderAvailable = method != null,
            binder = {
                invalidateTopPackageCache(displayId)
                runCatching {
                    val res = when (requireNotNull(method).parameterTypes.size) {
                        // API 30+ (12 args, includes callingFeatureId = null)
                        12 -> method.invoke(
                            tm,
                            null,
                            SolShellContext.SHELL_PACKAGE,
                            null,
                            intent,
                            intent.type,
                            null,
                            null,
                            0,
                            0,
                            null,
                            options,
                            myUser,
                        ) as Int
                        // Android 10 / API 29 (11 args, omits callingFeatureId)
                        11 -> method.invoke(
                            tm,
                            null,
                            SolShellContext.SHELL_PACKAGE,
                            intent,
                            intent.type,
                            null,
                            null,
                            0,
                            0,
                            null,
                            options,
                            myUser,
                        ) as Int
                        else -> -1
                    }
                    res >= 0
                }.onFailure {
                    Log.w(TAG, "startActivityAsUser failed for ${intent.action}/${intent.component}", it)
                }.getOrDefault(false)
            },
            command = {
                invalidateTopPackageCache(displayId)
                command()
            },
            verify = {
                try {
                    if (method != null) setIsolatedHideImePolicy(displayId, retryForDisplayReady = false)
                    else setIsolatedHideImePolicy(displayId, allowShellFallback = false)
                    if (home != null) {
                        verifyVirtualHome(home, ::stillOwned)
                    } else if (!targetPkg.isNullOrBlank()) {
                        enforceTaskPinnedToDisplay(displayId, targetPkg, d0ForegroundPkg = d0FgPkg)
                    } else {
                        !mobileIsolation && verifyAnyFreshTaskOnDisplay(displayId)
                    }
                } finally {
                    restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 45L)
                    schedulePostLaunchDisplay0FocusGuard(displayId)
                }
            },
        )
    }

    @SuppressLint("PrivateApi")
    private fun isPackageActiveOnDisplay(displayId: Int, targetPkg: String): Boolean =
        tasksOnDisplay(displayId).any { t ->
            val topAct = runCatching { taskInfoClass.getField("topActivity").get(t) as? ComponentName }.getOrNull()
            val baseAct = runCatching { taskInfoClass.getField("baseActivity").get(t) as? ComponentName }.getOrNull()
            topAct?.packageName.equals(targetPkg, ignoreCase = true) ||
                baseAct?.packageName.equals(targetPkg, ignoreCase = true)
        }

    // Observation only. The generic package fallback can relocate activities on
    // older editions and cannot distinguish this component from the main chat.
    private fun verifyVirtualHome(home: VirtualLaunchIsolation.Home, owned: () -> Boolean): Boolean {
        for (delay in longArrayOf(0, 20, 40, 80, 120, 160)) {
            if (delay > 0) SystemClock.sleep(delay)
            if (!owned()) return false
            val verified = runCatching {
                val top = displayTasks?.top(home.display) ?: return@runCatching false
                val component = taskTopActivity.get(top) as? ComponentName ?: return@runCatching false
                home.matches(taskInfoClass.getField("displayId").getInt(top),
                    taskInfoClass.getField("userId").getInt(top), component.flattenToShortString(),
                    taskInfoClass.getField("taskId").getInt(top))
            }.getOrDefault(false)
            if (verified && owned()) {
                wechatUsers.remove(home.display)
                lastTopPkgByDisplay[home.display] = VirtualLaunchIsolation.HOME_PACKAGE
                return true
            }
        }
        invalidateTopPackageCache(home.display)
        return false
    }

    private fun verifiedTop(task: Any, displayId: Int, pkg: String, profile: Int): Boolean = runCatching {
        val component = taskInfoClass.getField("topActivity").get(task) as? ComponentName
        VirtualLaunchIsolation.matchesTop(
            displayId, profile, pkg, taskInfoClass.getField("displayId").getInt(task),
            taskInfoClass.getField("userId").getInt(task), component?.packageName,
        )
    }.getOrDefault(false)

    private fun freshTopPackageFromDumpsys(displayId: Int): String {
        val now = SystemClock.uptimeMillis()
        lastDumpsysAtByDisplay[displayId] = now
        val (_, out) = sh("dumpsys", "activity", "activities")
        val (foundSection, parsedPkg) = parseTopPackageFromDumpsys(out, displayId)
        if (!parsedPkg.isNullOrBlank()) {
            lastTopPkgByDisplay[displayId] = parsedPkg
            return parsedPkg
        }
        if (foundSection) {
            lastTopPkgByDisplay.remove(displayId)
        }
        return ""
    }

    private fun verifyAnyFreshTaskOnDisplay(displayId: Int): Boolean {
        if (!ownDisplay(displayId)) return false
        val pollDelaysMs = longArrayOf(0L, 90L, 160L)
        for (delayMs in pollDelaysMs) {
            if (delayMs > 0L) SystemClock.sleep(delayMs)
            val topTaskPkg = runCatching {
                val topTask = displayTasks?.top(displayId) ?: return@runCatching null
                (taskTopActivity.get(topTask) as? ComponentName)?.packageName
                    ?: (taskBaseActivity.get(topTask) as? ComponentName)?.packageName
            }.getOrNull()?.takeIf { it.isNotBlank() }
            if (topTaskPkg != null) {
                lastTopPkgByDisplay[displayId] = topTaskPkg
                return true
            }
        }
        val freshPkg = freshTopPackageFromDumpsys(displayId)
        return freshPkg.isNotBlank()
    }

    @SuppressLint("PrivateApi")
    private fun enforceTaskPinnedToDisplay(
        displayId: Int,
        targetPkg: String,
        d0ForegroundPkg: String? = null,
    ): Boolean {
        if (targetPkg.isBlank() || !ownDisplay(displayId)) return false
        if (mobileIsolation) {
            // Do not match a background task, another Android profile or another display.
            for (delay in longArrayOf(0, 20, 40, 60, 80)) {
                if (delay > 0) SystemClock.sleep(delay)
                if (!ownDisplay(displayId)) return false
                val top = runCatching { displayTasks?.top(displayId) }.getOrNull() ?: continue
                if (verifiedTop(top, displayId, targetPkg, myUser) && ownDisplay(displayId)) {
                    if (targetPkg != VirtualWechat.PKG) wechatUsers.remove(displayId)
                    lastTopPkgByDisplay[displayId] = targetPkg
                    return true
                }
            }
            invalidateTopPackageCache(displayId)
            return false
        }
        val tm = taskManager
            ?: return freshTopPackageFromDumpsys(displayId).equals(targetPkg, ignoreCase = true)
        val pollDelaysMs = longArrayOf(0L, 70L, 130L, 180L)
        for (delayMs in pollDelaysMs) {
            if (delayMs > 0L) SystemClock.sleep(delayMs)
            // 1. Check live tasks directly on our VirtualDisplay (never trust stale dumpsys cache!).
            if (isPackageActiveOnDisplay(displayId, targetPkg)) {
                lastTopPkgByDisplay[displayId] = targetPkg
                return true
            }
            // 2. Scan tasks across ALL displays (INVALID_DISPLAY -> DEFAULT_DISPLAY -> legacy getTasks)
            //    and relocate any bounced task onto our isolated VirtualDisplay, NEVER stealing an app
            //    that was already actively in the foreground on Display 0!
            var skippedForDisplay0 = false
            val relocated = runCatching {
                val getTasksMethods = tm.javaClass.methods.filter {
                    it.name == "getTasks" && it.parameterTypes.isNotEmpty() && it.parameterTypes[0] == Int::class.javaPrimitiveType
                }
                val fourArg = getTasksMethods.firstOrNull { it.parameterTypes.size == 4 }
                val rawTasks: List<*> = if (fourArg != null) {
                    (runCatching { fourArg.invoke(tm, 16, false, false, Display.INVALID_DISPLAY) as? List<*> }.getOrNull()
                        ?.takeIf { it.isNotEmpty() })
                        ?: (runCatching { fourArg.invoke(tm, 16, false, false, Display.DEFAULT_DISPLAY) as? List<*> }.getOrNull().orEmpty())
                } else {
                    val fallback = getTasksMethods.minByOrNull { it.parameterTypes.size } ?: return@runCatching false
                    when (fallback.parameterTypes.size) {
                        1 -> fallback.invoke(tm, 16)
                        2 -> fallback.invoke(tm, 16, false)
                        else -> fallback.invoke(tm, 16, false, false)
                    } as? List<*> ?: emptyList<Any>()
                }
                val moveMethod = tm.javaClass.methods.firstOrNull {
                    (it.name == "moveRootTaskToDisplay" || it.name == "moveStackToDisplay") &&
                        it.parameterTypes.size == 2 &&
                        it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        it.parameterTypes[1] == Int::class.javaPrimitiveType
                }
                val otherOwnedDisplays = synchronized(displays) { displays.keys - displayId }
                for (t in rawTasks) {
                    if (t == null) continue
                    val topAct = runCatching { taskInfoClass.getField("topActivity").get(t) as? ComponentName }.getOrNull()
                    val baseAct = runCatching { taskInfoClass.getField("baseActivity").get(t) as? ComponentName }.getOrNull()
                    val matchesPkg = topAct?.packageName.equals(targetPkg, ignoreCase = true) ||
                        baseAct?.packageName.equals(targetPkg, ignoreCase = true)
                    if (!matchesPkg) continue
                    val tDisp = runCatching { taskInfoClass.getField("displayId").getInt(t) }.getOrDefault(-1)
                    if (tDisp == displayId) {
                        lastTopPkgByDisplay[displayId] = targetPkg
                        return@runCatching true
                    }
                    if (tDisp != displayId && (tDisp in otherOwnedDisplays || ownDisplay(tDisp))) {
                        Log.w(TAG, "Skipping relocation of '$targetPkg' already owned by active Sol VirtualDisplay #$tDisp (target d=$displayId)")
                        continue
                    }
                    if (tDisp == Display.DEFAULT_DISPLAY &&
                        d0ForegroundPkg != null &&
                        d0ForegroundPkg.equals(targetPkg, ignoreCase = true)
                    ) {
                        Log.w(TAG, "Skipping relocation of active Display 0 foreground app '$targetPkg' to d=$displayId")
                        skippedForDisplay0 = true
                        return@runCatching false
                    }
                    val taskId = runCatching { taskInfoClass.getField("taskId").getInt(t) }
                        .getOrElse { runCatching { taskInfoClass.getField("id").getInt(t) }.getOrDefault(-1) }
                    if (taskId > 0) {
                        val api37Move = cachedMoveRootTaskToDisplayOnTopOrBottomMethod
                        val movedViaApi37 = api37Move != null && runCatching {
                            api37Move.invoke(tm, taskId, displayId, true)
                            true
                        }.getOrDefault(false)
                        if (!movedViaApi37) {
                            if (moveMethod != null) {
                                moveMethod.invoke(tm, taskId, displayId)
                            } else {
                                exec("am", "display", "move-stack", "$taskId", "$displayId")
                            }
                        }
                        if (tDisp > Display.DEFAULT_DISPLAY && tDisp != displayId && ownDisplay(tDisp)) {
                            lastTopPkgByDisplay.remove(tDisp)
                            lastDumpsysAtByDisplay.remove(tDisp)
                        }
                        invalidateTopPackageCache(displayId)
                        setFullscreenWindowingMode(displayId)
                        setIsolatedHideImePolicy(displayId, allowShellFallback = false)
                        SystemClock.sleep(45L)
                        val verified = isPackageActiveOnDisplay(displayId, targetPkg) ||
                            freshTopPackageFromDumpsys(displayId).equals(targetPkg, ignoreCase = true)
                        if (verified) {
                            lastTopPkgByDisplay[displayId] = targetPkg
                            Log.i(TAG, "Display-pin relocated & verified task#$taskId ($targetPkg) from d=$tDisp -> d=$displayId")
                            return@runCatching true
                        }
                        Log.w(TAG, "Display-pin move of task#$taskId ($targetPkg) to d=$displayId did not verify on target display")
                        return@runCatching false
                    }
                }
                false
            }.getOrDefault(false)
            if (skippedForDisplay0) {
                invalidateTopPackageCache(displayId)
                return false
            }
            if (relocated) return true
        }
        val freshPkg = freshTopPackageFromDumpsys(displayId)
        if (freshPkg.equals(targetPkg, ignoreCase = true)) {
            lastTopPkgByDisplay[displayId] = freshPkg
            return true
        }
        invalidateTopPackageCache(displayId)
        Log.w(TAG, "VirtualDisplay #$displayId launch verification failed for '$targetPkg' (observed='${freshPkg.ifBlank { "<empty>" }}')")
        return false
    }

    private fun resolveLauncherComponent(pkg: String): String? {
        val (code, out) = sh("cmd", "package", "resolve-activity", "--brief", "--user", "$myUser", pkg)
        if (code != 0) return null
        return out.lineSequence()
            .map { it.trim() }
            .lastOrNull { it.contains("/") && !it.startsWith("priority=") }
    }

    // Android 17 P0 Fix: WindowManagerGlobal.getWindowManagerService() crashes in app_process on API 37
    // with IllegalStateException("ApplicationSharedMemory not initialized"). Resolve IWindowManager directly
    // via ServiceManager.getService("window") + IWindowManager$Stub.asInterface(binder) FIRST!
    @get:SuppressLint("PrivateApi")
    private val cachedWindowManagerService: Any? by lazy {
        runCatching {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "window") as? IBinder ?: return@runCatching null
            Class.forName("android.view.IWindowManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
        }.getOrNull() ?: runCatching {
            Class.forName("android.view.WindowManagerGlobal")
                .getMethod("getWindowManagerService")
                .invoke(null)
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val cachedSetWindowingModeMethod: Method? by lazy {
        runCatching {
            cachedWindowManagerService?.javaClass?.getMethod(
                "setWindowingMode",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val cachedSetDisplayImePolicyMethod: Method? by lazy {
        runCatching {
            cachedWindowManagerService?.javaClass?.getMethod(
                "setDisplayImePolicy",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val cachedGetDisplayImePolicyMethod: Method? by lazy {
        runCatching {
            cachedWindowManagerService?.javaClass?.getMethod(
                "getDisplayImePolicy",
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val cachedSetShouldShowImeMethod: Method? by lazy {
        runCatching {
            cachedWindowManagerService?.javaClass?.getMethod(
                "setShouldShowIme",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            )
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val cachedSetFocusedRootTaskMethod: Method? by lazy {
        runCatching {
            taskManager?.javaClass?.getMethod(
                "setFocusedRootTask",
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val cachedSetFocusedTaskMethod: Method? by lazy {
        runCatching {
            taskManager?.javaClass?.getMethod(
                "setFocusedTask",
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val cachedSetFocusedDisplayMethod: Method? by lazy {
        runCatching {
            cachedWindowManagerService?.javaClass?.getMethod(
                "setFocusedDisplay",
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
    }

    @Volatile
    private var lastDisplay0UserInputRequestAtMs: Long = 0L

    private fun isDisplay0UserInputGraceActive(): Boolean =
        withinDisplay0UserInputGrace(SystemClock.uptimeMillis(), lastDisplay0UserInputRequestAtMs)

    private fun isDisplay0ImeVisibleIfLegacy(): Boolean =
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU) {
            runCatching { shellUiTree.isImeVisibleOnDisplay(Display.DEFAULT_DISPLAY) }.getOrDefault(false)
        } else {
            false
        }

    private fun captureLegacyDisplay0FocusGuard(): Pair<Int?, Boolean> {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.TIRAMISU) return null to false
        val imeVisible = isDisplay0ImeVisibleIfLegacy() || isDisplay0UserInputGraceActive()
        if (!imeVisible) return null to false
        return topTaskId(Display.DEFAULT_DISPLAY)?.takeIf { it > 0 } to true
    }

    /**
     * Android 10–13 (`SDK_INT <= 33`) Zero-Latency Dual-Pass Display-0 Focus Snapback:
     * Android 10–13 lack `VIRTUAL_DISPLAY_FLAG_OWN_FOCUS` (API 34+) and `FLAG_STEAL_TOP_FOCUS_DISABLED` (API 35+),
     * so any unavoidable `startActivity` / `MotionEvent` / `KeyEvent` on a VirtualDisplay temporarily moves
     * `mTopFocusedDisplayId` away from Display 0.
     *
     * Strictly gated on [display0ImeVisible] so we protect Display 0's active soft keyboard WITHOUT
     * ripping window focus away from virtual display games (such as 《问道》) when Display 0 has no IME open!
     */
    @SuppressLint("PrivateApi")
    private fun restoreDefaultDisplayFocusIfLegacy(
        displayId: Int,
        d0TaskId: Int?,
        display0ImeVisible: Boolean,
        settleMs: Long = 0L,
    ) {
        if (!shouldRestoreDefaultDisplayFocusAfterVdOp(Build.VERSION.SDK_INT, displayId, d0TaskId, display0ImeVisible)) {
            restoreDisplay0TopFocusForOwnFocusVd(displayId, settleMs = settleMs)
            return
        }
        val tm = taskManager ?: return
        val fallbackTid = d0TaskId ?: return
        synchronized(legacyFocusSnapLock) {
            fun snapOnce() {
                if (skydiveInputActive()) return
                // Re-verify live Display 0 top task so we never clobber an app the user switched to mid-gesture.
                val liveTid = topTaskId(Display.DEFAULT_DISPLAY)?.takeIf { it > 0 } ?: fallbackTid
                val restored = cachedSetFocusedRootTaskMethod?.let { m ->
                    runCatching {
                        m.invoke(tm, liveTid)
                        true
                    }.getOrDefault(false)
                } == true
                if (!restored) {
                    cachedSetFocusedTaskMethod?.let { m ->
                        runCatching { m.invoke(tm, liveTid) }
                    }
                }
                cachedWindowManagerService?.let { wm ->
                    cachedSetFocusedDisplayMethod?.let { m ->
                        runCatching { m.invoke(wm, Display.DEFAULT_DISPLAY) }
                    }
                }
            }
            // Pass 1: Immediate 0ms snapback so Display 0 retains mTopFocusedDisplayId before IMMS collapses IME!
            snapOnce()
            setIsolatedHideImePolicy(displayId, allowShellFallback = false, retryForDisplayReady = false)
            // Pass 2: Confirmation snapback after async Activity/Window transition settles
            if (settleMs > 0L) {
                SystemClock.sleep(settleMs)
                snapOnce()
                if (runCatching { shellUiTree.isImeVisibleOnDisplay(displayId) }.getOrDefault(false)) {
                    setIsolatedHideImePolicy(displayId, allowShellFallback = true, retryForDisplayReady = false)
                    snapOnce()
                }
            }
        }
    }

    /**
     * Android 14–17 (`API 34+`) Zero-Interference Display-0 Top-Focus Snapback:
     * Our VirtualDisplays carry `FLAG_OWN_FOCUS` (independent per-display focus + landscape auto-rotation)
     * and omit `FLAG_STEAL_TOP_FOCUS_DISABLED` so games rotate properly. Returning `mTopFocusedDisplayId`
     * to Display 0 immediately after VD launches/gestures keeps Doubao IME / iFlytek IME / Gboard 100%
     * bound to Display 0 on the very first tap while EVERY VirtualDisplay keeps its own independent focus!
     */
    @SuppressLint("PrivateApi")
    private fun restoreDisplay0TopFocusForOwnFocusVd(
        displayId: Int,
        settleMs: Long = 0L,
    ) {
        val flags = displayFlagsByDisplay[displayId] ?: 0
        val userGrace = isDisplay0UserInputGraceActive()
        if (!shouldRestoreDisplay0TopFocusOnOwnFocusDisplay(Build.VERSION.SDK_INT, displayId, flags) &&
            !userGrace
        ) return
        val restored = restoreDisplay0TopFocusNow(settleMs = settleMs)
        if (!userGrace || !restored) return
        val ticket = synchronized(legacyFocusSnapLock) { displayFocusRecovery.schedule() } ?: return
        runCatching {
            antiFreezeScheduler.schedule({
                val alive = ownDisplay(displayId)
                synchronized(legacyFocusSnapLock) {
                    if (displayFocusRecovery.consume(ticket) && alive && isDisplay0UserInputGraceActive()) {
                        restoreDisplay0TopFocusNow()
                    }
                }
            }, 90L, TimeUnit.MILLISECONDS)
        }.onFailure { synchronized(legacyFocusSnapLock) { displayFocusRecovery.consume(ticket) } }
    }

    /**
     * Non-blocking post-launch Display-0 focus guard: catches late SplashActivity -> MainActivity
     * transitions (150ms–2200ms after `startActivity`) on Android 14–16 that would otherwise steal
     * `mTopFocusedDisplayId` onto the `DISPLAY_IME_POLICY_HIDE` VirtualDisplay and trigger
     * `HIDE_DISPLAY_IME_POLICY_HIDE` against Display 0's active soft keyboard.
     */
    private fun schedulePostLaunchDisplay0FocusGuard(displayId: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || !ownDisplay(displayId)) return
        val flags = displayFlagsByDisplay[displayId] ?: 0
        if (!shouldRestoreDisplay0TopFocusOnOwnFocusDisplay(Build.VERSION.SDK_INT, displayId, flags) &&
            !isDisplay0UserInputGraceActive()
        ) return
        postLaunchFocusGuardTasks.remove(displayId)?.forEach { runCatching { it.cancel(false) } }
        val delays = listOf(220L, 650L, 1_350L, 2_200L)
        val futures = delays.mapNotNull { delayMs ->
            runCatching {
                antiFreezeScheduler.schedule(
                    {
                        if (ownDisplay(displayId)) {
                            restoreDisplay0TopFocusNow(settleMs = 0L)
                        }
                    },
                    delayMs,
                    TimeUnit.MILLISECONDS,
                )
            }.getOrNull()
        }
        if (futures.isNotEmpty()) {
            postLaunchFocusGuardTasks[displayId] = futures
        }
    }

    @SuppressLint("PrivateApi")
    private fun restoreDisplay0TopFocusNow(settleMs: Long = 0L): Boolean {
        val tm = taskManager
        val wm = cachedWindowManagerService
        if (tm == null && wm == null) return false
        return synchronized(legacyFocusSnapLock) {
            fun snapOnce(): Boolean {
                if (skydiveInputActive()) return false
                var restored = false
                val liveTid = if (tm != null) topTaskId(Display.DEFAULT_DISPLAY)?.takeIf { it > 0 } else null
                if (tm != null && liveTid != null) {
                    restored = cachedSetFocusedRootTaskMethod?.let { m ->
                        runCatching {
                            m.invoke(tm, liveTid)
                            true
                        }.getOrDefault(false)
                    } == true
                    if (!restored) {
                        restored = cachedSetFocusedTaskMethod?.let { m ->
                            runCatching {
                                m.invoke(tm, liveTid)
                                true
                            }.getOrDefault(false)
                        } == true
                    }
                }
                if (wm != null) {
                    val wmRestored = cachedSetFocusedDisplayMethod?.let { m ->
                        runCatching {
                            m.invoke(wm, Display.DEFAULT_DISPLAY)
                            true
                        }.getOrDefault(false)
                    } == true
                    if (wmRestored) restored = true
                }
                return restored
            }
            val ok = snapOnce()
            if (ok && settleMs > 0L) {
                SystemClock.sleep(settleMs.coerceAtMost(60L))
                snapOnce()
            }
            ok
        }
    }

    @SuppressLint("PrivateApi")
    private fun setFullscreenWindowingMode(displayId: Int) {
        val wm = cachedWindowManagerService
        val m = cachedSetWindowingModeMethod
        val ok = if (wm != null && m != null) {
            runCatching {
                m.invoke(wm, displayId, WINDOWING_MODE_FULLSCREEN)
                true
            }.getOrDefault(false)
        } else {
            false
        }
        if (!ok) {
            runCatching { exec("wm", "set-display-windowing-mode", "-d", "$displayId", "$WINDOWING_MODE_FULLSCREEN") }
        }
    }

    /**
     * Configures and verifies `DISPLAY_IME_POLICY_HIDE (2)` (API 31+) or `setShouldShowIme(false)` (API 30)
     * on the background VirtualDisplay so Android's single system `InputMethodManagerService` NEVER renders
     * iFlytek / Gboard / Sogou inside the virtual screen or detaches Display 0's active soft keyboard!
     */
    @SuppressLint("PrivateApi")
    private fun setIsolatedHideImePolicy(
        displayId: Int,
        allowShellFallback: Boolean = true,
        retryForDisplayReady: Boolean = false,
    ) {
        val wm = cachedWindowManagerService
        var verifiedHide = false
        if (wm != null) {
            val attempts = if (retryForDisplayReady) 3 else 1
            for (attempt in 0 until attempts) {
                if (attempt > 0) SystemClock.sleep(15L)
                val setOk = cachedSetDisplayImePolicyMethod?.let { m ->
                    runCatching {
                        m.invoke(wm, displayId, DISPLAY_IME_POLICY_HIDE)
                        true
                    }.onFailure { err ->
                        if (attempt == attempts - 1) {
                            Log.w(TAG, "setDisplayImePolicy(d=$displayId, HIDE) failed: ${err.cause?.message ?: err.message}")
                        }
                    }.getOrDefault(false)
                } == true
                if (setOk) {
                    val readback = cachedGetDisplayImePolicyMethod?.let { gm ->
                        runCatching { gm.invoke(wm, displayId) as? Int }.getOrNull()
                    }
                    if (readback == null || readback == DISPLAY_IME_POLICY_HIDE) {
                        verifiedHide = true
                        break
                    }
                }
            }
        }
        if (!verifiedHide) {
            val okLegacy = if (wm != null) {
                cachedSetShouldShowImeMethod?.let { m ->
                    runCatching {
                        m.invoke(wm, displayId, false)
                        true
                    }.getOrDefault(false)
                } == true
            } else {
                false
            }
            if (!okLegacy && allowShellFallback) {
                // Multi-channel OEM Android 10–17 shell fallback when Binder is unavailable or reset by ROM!
                val okCmd = exec("cmd", "window", "set-display-ime-policy", "$displayId", "$DISPLAY_IME_POLICY_HIDE") == 0 ||
                    exec("wm", "set-display-ime-policy", "-d", "$displayId", "$DISPLAY_IME_POLICY_HIDE") == 0
                if (!okCmd) {
                    Log.w(TAG, "DISPLAY_IME_POLICY_HIDE could not be verified on VirtualDisplay #$displayId (SDK=${Build.VERSION.SDK_INT})")
                }
            }
        }
    }

    /** Note: on Android 17 (API 37), non-VDM shell VirtualDisplays can report displayGroupId == 0 even with FLAG_OWN_DISPLAY_GROUP. */
    @SuppressLint("PrivateApi")
    private fun displayGroupId(displayId: Int): Int? = runCatching {
        val global = Class.forName("android.hardware.display.DisplayManagerGlobal")
            .getMethod("getInstance").invoke(null)!!
        val info = global.javaClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
            .invoke(global, displayId)!!
        info.javaClass.getField("displayGroupId").getInt(info)
    }.getOrNull()

    private fun isSystemDisplayValid(displayId: Int): Boolean {
        if (!ownDisplay(displayId)) return false
        val dmDisp = runCatching { displayManager.getDisplay(displayId) }.getOrNull()
        if (dmDisp != null) return dmDisp.isValid
        val localDisp = synchronized(displays) { runCatching { displays[displayId]?.display }.getOrNull() }
        return localDisp != null && localDisp.isValid
    }

    @SuppressLint("PrivateApi")
    private fun acquirePowerManagerWakeLock(token: IBinder, flags: Int, tag: String, displayId: Int): Boolean {
        val pm = powerManagerService ?: return false
        powerAcquireWakeLock8Arg?.let { m ->
            val ok = runCatching {
                m.invoke(pm, token, flags, tag, SolShellContext.SHELL_PACKAGE, null, null, displayId, null)
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        powerAcquireWakeLock7Arg?.let { m ->
            val ok = runCatching {
                m.invoke(pm, token, flags, tag, SolShellContext.SHELL_PACKAGE, null, null, displayId)
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        // Only fall back to 6-arg (non-display-scoped) for PARTIAL_WAKE_LOCK — NEVER for SCREEN_* locks!
        if ((flags and WAKE_LOCK_LEVEL_MASK) == PARTIAL_WAKE_LOCK_LEVEL) {
            powerAcquireWakeLock6Arg?.let { m ->
                return runCatching {
                    m.invoke(pm, token, flags, tag, SolShellContext.SHELL_PACKAGE, null, null)
                    true
                }.getOrDefault(false)
            }
        }
        return false
    }

    private fun releasePowerManagerWakeLock(token: IBinder) {
        val pm = powerManagerService ?: return
        powerReleaseWakeLock2Arg?.let { m ->
            runCatching { m.invoke(pm, token, 0) }
        }
    }

    // Older clients never send this call, so keep their initial lease until destruction.
    override fun setDisplayAwakeDemand(displayId: Int, required: Boolean): Boolean =
        synchronized(shellPartialWakeLockLock) {
            if (!mobileIsolation || !ownDisplay(displayId)) return@synchronized false
            applyWakeDemandLocked(displayId, required)
            wakeLeases.isAwake(displayId) == required
        }

    private fun applyWakeDemandLocked(displayId: Int, required: Boolean) {
        if (!wakeLeases.change(displayId, required)) return
        if (required) {
            ensureShellPartialWakeLockHeld()
            // Android 17 may initially return STATE_UNKNOWN. Wake only this display.
            pulseDisplayAwake(displayId, wakeIfAsleep = true)
            startKeepAwake(displayId)
        } else {
            stopKeepAwake(displayId)
            releasePerDisplayWakeLock(displayId)
            releaseShellPartialWakeLockIfIdle()
        }
    }

    private fun forgetWakeDemand(displayId: Int) {
        synchronized(shellPartialWakeLockLock) {
            wakeLeases.remove(displayId)
            stopKeepAwake(displayId)
            releasePerDisplayWakeLock(displayId)
        }
    }

    /** A single CPU lock covers all displays that still need frames or interaction. */
    private fun ensureShellPartialWakeLockHeld() {
        synchronized(shellPartialWakeLockLock) {
            if (shellPartialWakeLockToken != null) return
            val tok = Binder()
            if (acquirePowerManagerWakeLock(tok, PARTIAL_WAKE_LOCK_LEVEL, "SolNext:ShellVdPartial", Display.INVALID_DISPLAY)) {
                shellPartialWakeLockToken = tok
            }
        }
    }

    private fun releaseShellPartialWakeLockIfIdle() {
        synchronized(shellPartialWakeLockLock) {
            if (wakeLeases.anyAwake) return
            val tok = shellPartialWakeLockToken ?: return
            shellPartialWakeLockToken = null
            releasePowerManagerWakeLock(tok)
        }
        antiFreezeFuture?.cancel(false)
        antiFreezeFuture = null
    }

    /**
     * Acquires a display-scoped `SCREEN_DIM_WAKE_LOCK` ONLY for VirtualDisplays with their own
     * DisplayGroup (`groupId > 0`). Keeps that VirtualDisplay permanently `Display.STATE_ON` even
     * when physical Display 0 is completely turned OFF and locked — ZERO Display 0 wakeups!
     */
    private fun acquirePerDisplayAwakeWakeLock(displayId: Int, wakeIfAsleep: Boolean) {
        val groupId = displayGroupByDisplay[displayId] ?: (displayGroupId(displayId) ?: DEFAULT_DISPLAY_GROUP)
        if (groupId <= DEFAULT_DISPLAY_GROUP) return
        val existing = perDisplayWakeLockTokens[displayId]
        if (existing != null && !wakeIfAsleep) return
        val fresh = Binder()
        val flags = if (wakeIfAsleep) {
            SCREEN_DIM_WAKE_LOCK_LEVEL or ACQUIRE_CAUSES_WAKEUP_FLAG
        } else {
            SCREEN_DIM_WAKE_LOCK_LEVEL
        }
        if (acquirePowerManagerWakeLock(fresh, flags, "SolNext:VdAwake#$displayId", displayId)) {
            val prev = perDisplayWakeLockTokens.put(displayId, fresh)
            if (prev != null && prev !== fresh) {
                releasePowerManagerWakeLock(prev)
            }
        }
    }

    private fun releasePerDisplayWakeLock(displayId: Int) {
        perDisplayWakeLockTokens.remove(displayId)?.let(::releasePowerManagerWakeLock)
    }

    /** Best-effort legacy Android 10–13 SurfaceControl display power mode normalizer (no-op on API 34+). */
    @SuppressLint("PrivateApi")
    private fun trySetVirtualDisplayPowerModeNormal(displayId: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        runCatching {
            val scCls = Class.forName("android.view.SurfaceControl")
            val vd = synchronized(displays) { displays[displayId] } ?: return
            val token = runCatching {
                val f = vd.javaClass.getDeclaredField("mToken").apply { isAccessible = true }
                f.get(vd) as? IBinder
            }.getOrNull() ?: return
            val m = scCls.methods.firstOrNull {
                it.name == "setDisplayPowerMode" && it.parameterTypes.size == 2 &&
                    it.parameterTypes[0] == IBinder::class.java &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType
            } ?: return
            m.invoke(null, token, SURFACE_CONTROL_POWER_MODE_NORMAL)
        }
    }

    private fun pulseDisplayAwake(displayId: Int, wakeIfAsleep: Boolean = false) {
        // A cancelled tick or a late Surface callback must never reacquire a retired lease.
        if (mobileIsolation && !synchronized(shellPartialWakeLockLock) { wakeLeases.isAwake(displayId) }) return
        val pm = powerManagerService ?: return
        val displayState = runCatching {
            displayManager.getDisplay(displayId)?.state
                ?: synchronized(displays) { displays[displayId]?.display?.state }
        }.getOrNull()
        val isAsleep = displayState != Display.STATE_ON
        val groupId = displayGroupByDisplay[displayId] ?: (displayGroupId(displayId) ?: DEFAULT_DISPLAY_GROUP)
        val hasOwnGroup = groupId > DEFAULT_DISPLAY_GROUP
        val now = SystemClock.uptimeMillis()

        // Android 15–17 superpower: IPowerManager.wakeUpWithDisplayId wakes ONLY displayId (even when
        // Android 17 leaves non-VDM displays in displayGroupId=0 with initial STATE_UNKNOWN) without
        // lighting up physical Display 0!
        if (isAsleep || wakeIfAsleep) {
            powerWakeUpWithDisplayIdMethod?.let { mWakeId ->
                val d0State = runCatching { displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.state }.getOrNull()
                if (hasOwnGroup || d0State == Display.STATE_ON || displayState == Display.STATE_UNKNOWN) {
                    runCatching {
                        mWakeId.invoke(
                            pm,
                            now,
                            WAKE_REASON_APPLICATION,
                            "sol-vdisplay-$displayId",
                            SolShellContext.SHELL_PACKAGE,
                            displayId,
                        )
                    }
                }
            }
        }

        // On an own-group VirtualDisplay (groupId > 0), IPowerManager.userActivity() is ignored once the
        // PowerGroup sleeps; refreshing SCREEN_DIM_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP wakes ONLY displayId.
        if (hasOwnGroup && (isAsleep || perDisplayWakeLockTokens[displayId] == null)) {
            synchronized(shellPartialWakeLockLock) {
                if (wakeLeases.isAwake(displayId)) {
                    acquirePerDisplayAwakeWakeLock(displayId, wakeIfAsleep = isAsleep || wakeIfAsleep)
                }
            }
        }
        if (isAsleep && !hasOwnGroup) {
            trySetVirtualDisplayPowerModeNormal(displayId)
        }

        val flags = if (isAsleep || wakeIfAsleep) 0 else USER_ACTIVITY_FLAG_NO_CHANGE_LIGHTS
        val m4 = powerUserActivity4Arg
        if (m4 != null) {
            val d0State = if (!hasOwnGroup) {
                runCatching { displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.state }.getOrNull()
            } else {
                Display.STATE_ON
            }
            if (hasOwnGroup || d0State == Display.STATE_ON) {
                val ok4 = runCatching {
                    m4.invoke(pm, displayId, now, USER_ACTIVITY_EVENT_OTHER, flags)
                    true
                }.getOrDefault(false)
                if (ok4) return
            } else {
                // Shared group & Display 0 is intentionally OFF: never wake Display 0 in user's pocket!
                return
            }
        }
        if (!wakeIfAsleep) return
        // Android 10–11 pocket-wake guard: NEVER call global 3-arg userActivity/wakeUp when Display 0 is OFF/DOZE!
        val d0StateLegacy = runCatching { displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.state }.getOrNull()
        if (d0StateLegacy == Display.STATE_OFF || d0StateLegacy == Display.STATE_DOZE) return

        val m3 = powerUserActivity3Arg
        if (m3 != null) {
            runCatching { m3.invoke(pm, now, USER_ACTIVITY_EVENT_OTHER, flags) }
        }
        if (isAsleep && hasOwnGroup) {
            val afterState = runCatching {
                displayManager.getDisplay(displayId)?.state
                    ?: synchronized(displays) { displays[displayId]?.display?.state }
            }.getOrNull()
            if (afterState != Display.STATE_ON) {
                val wake = powerWakeUpMethod
                if (wake != null) {
                    runCatching {
                        when (wake.parameterTypes.size) {
                            4 -> wake.invoke(pm, now, WAKE_REASON_APPLICATION, "sol-vdisplay-$displayId", SolShellContext.SHELL_PACKAGE)
                            3 -> wake.invoke(pm, now, "sol-vdisplay-$displayId", SolShellContext.SHELL_PACKAGE)
                        }
                    }
                }
            }
        }
    }

    private fun startKeepAwake(displayId: Int) {
        stopKeepAwake(displayId)
        val future = awakeScheduler.scheduleWithFixedDelay(
            {
                if (!ownDisplay(displayId)) {
                    stopKeepAwake(displayId)
                    return@scheduleWithFixedDelay
                }
                pulseDisplayAwake(displayId, wakeIfAsleep = false)
                // Android 10–17 IME-Policy Drift Watchdog:
                // OEM ROMs (MIUI/HyperOS 1–3, ColorOS 14–15, OneUI 6–7) occasionally reset DisplayWindowSettings
                // IME policy after landscape game rotation or Activity relaunch. Verify readback == HIDE (2) every 4s!
                val curPolicy = cachedWindowManagerService?.let { wm ->
                    cachedGetDisplayImePolicyMethod?.let { gm ->
                        runCatching { gm.invoke(wm, displayId) as? Int }.getOrNull()
                    }
                }
                val isLegacyOrApi34 = Build.VERSION.SDK_INT <= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                val leakedIme = if (isLegacyOrApi34) {
                    runCatching { shellUiTree.isImeVisibleOnDisplay(displayId) }.getOrDefault(false)
                } else {
                    false
                }
                if ((curPolicy != null && curPolicy != DISPLAY_IME_POLICY_HIDE) || leakedIme) {
                    val (d0Task, d0ImeVisible) = captureLegacyDisplay0FocusGuard()
                    setIsolatedHideImePolicy(displayId, allowShellFallback = true, retryForDisplayReady = false)
                    restoreDefaultDisplayFocusIfLegacy(displayId, d0Task, d0ImeVisible, settleMs = 0L)
                }
            },
            KEEP_AWAKE_PERIOD_MS,
            KEEP_AWAKE_PERIOD_MS,
            TimeUnit.MILLISECONDS,
        )
        awakeTasks[displayId] = future
    }

    private fun stopKeepAwake(displayId: Int) {
        awakeTasks.remove(displayId)?.cancel(false)
    }

    private fun ensureAntiFreezeLoopRunning() {
        val cur = antiFreezeFuture
        if (cur != null && !cur.isDone) return
        antiFreezeFuture = antiFreezeScheduler.scheduleWithFixedDelay(
            { runCatching { runAntiFreezeKeepalivePass() } },
            5_000L,
            ANTI_FREEZE_PERIOD_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun enqueueAntiFreezeKeepalive(pkg: String) {
        if (mobileIsolation) return
        val clean = pkg.trim()
        if (clean.isEmpty() || !SAFE_SHELL_PKG_REGEX.matches(clean)) return
        antiFreezeScheduler.execute { runCatching { keepPackageUnfrozen(clean, force = true) } }
    }

    private fun runAntiFreezeKeepalivePass() {
        val activeIds = synchronized(displays) { displays.keys.toList() }
        if (activeIds.isEmpty()) return
        val pkgs = LinkedHashSet<String>()
        runCatching {
            context.packageManager.getPackagesForUid(allowedUid)?.firstOrNull()?.let { pkgs += it }
        }
        // Protect EVERY task in the VirtualDisplay's task stack (both underlying game/app and OAuth overlays).
        for (id in activeIds) {
            val stackTasks = runCatching { tasksOnDisplay(id) }.getOrDefault(emptyList())
            for (t in stackTasks) {
                val topAct = runCatching { taskInfoClass.getField("topActivity").get(t) as? ComponentName }.getOrNull()
                val baseAct = runCatching { taskInfoClass.getField("baseActivity").get(t) as? ComponentName }.getOrNull()
                topAct?.packageName?.trim()?.takeIf { SAFE_SHELL_PKG_REGEX.matches(it) }?.let { pkgs += it }
                baseAct?.packageName?.trim()?.takeIf { SAFE_SHELL_PKG_REGEX.matches(it) }?.let { pkgs += it }
            }
            val topPkg = runCatching { topPackageOnDisplay(id).trim() }.getOrDefault("")
            if (topPkg.isNotBlank() && SAFE_SHELL_PKG_REGEX.matches(topPkg)) {
                pkgs += topPkg
            }
        }
        for (pkg in pkgs) {
            keepPackageUnfrozen(pkg, force = false)
        }
    }

    /**
     * Reversible, self-expiring `uid=2000` anti-freeze keepalive across Android 10–17 & OEM ROMs:
     *  1. `dumpsys deviceidle tempwhitelist -d 180000 -r sol_vd <pkg>`
     *  2. `am set-standby-bucket --user <myUser> <pkg> active`
     *  3. `am set-inactive --user <myUser> <pkg> false`
     */
    private fun keepPackageUnfrozen(rawPkg: String, force: Boolean = false) {
        if (mobileIsolation) return
        val pkg = rawPkg.trim()
        if (pkg.isEmpty() || !SAFE_SHELL_PKG_REGEX.matches(pkg)) return
        val now = SystemClock.uptimeMillis()
        val last = lastAntiFreezeAtByPkg[pkg] ?: 0L
        if (!force && now - last < ANTI_FREEZE_MIN_GAP_MS) return
        lastAntiFreezeAtByPkg[pkg] = now
        val script = "dumpsys deviceidle tempwhitelist -d 180000 -r sol_vd $pkg >/dev/null 2>&1 || " +
            "cmd deviceidle tempwhitelist -d 180000 $pkg >/dev/null 2>&1; " +
            "am set-standby-bucket --user $myUser $pkg active >/dev/null 2>&1 || true; " +
            "am set-inactive --user $myUser $pkg false >/dev/null 2>&1 || true"
        sh("/system/bin/sh", "-c", script)
    }

    /** Detects cgroup v2 freezer / OEM demotion and performs non-destructive wake + thaw + surface nudge. */
    @SuppressLint("PrivateApi")
    private fun thawAndNudgeDisplay(displayId: Int, nudgeResize: Boolean = false): Boolean {
        if (!isSystemDisplayValid(displayId)) return false
        val (d0TaskId, d0ImeVisible) = captureLegacyDisplay0FocusGuard()
        pulseDisplayAwake(displayId, wakeIfAsleep = true)
        val pkg = runCatching { topPackageOnDisplay(displayId).trim() }.getOrDefault("")
        var touchedFocus = false
        if (pkg.isNotBlank() && SAFE_SHELL_PKG_REGEX.matches(pkg)) {
            keepPackageUnfrozen(pkg, force = true)
            val uid = topTaskUid(displayId)
            val uidStateOut = if (uid != null && uid > 10_000) {
                sh("cmd", "activity", "get-uid-state", "$uid").second
            } else {
                ""
            }
            val looksDemotedOrFrozen = uidStateOut.contains("CACHED", ignoreCase = true) ||
                uidStateOut.contains("LAST", ignoreCase = true) ||
                uidStateOut.contains("FROZEN", ignoreCase = true) ||
                displayPausedBySystem[displayId] == true
            if (looksDemotedOrFrozen) {
                touchedFocus = true
                Log.w(TAG, "Detected demoted/frozen process for $pkg on d=$displayId ($uidStateOut); thawing non-destructively")
                val tid = topTaskId(displayId)
                if (tid != null && tid > 0) {
                    val tm = taskManager
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && tm != null) {
                        runCatching { cachedSetFocusedRootTaskMethod?.invoke(tm, tid) }
                    }
                    runCatching {
                        val m = cachedMoveTaskToFrontMethod
                        if (tm != null && m != null) {
                            val opts = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
                            when (m.parameterTypes.size) {
                                5 -> m.invoke(tm, null, SolShellContext.SHELL_PACKAGE, tid, 0, opts)
                                4 -> m.invoke(tm, SolShellContext.SHELL_PACKAGE, tid, 0, opts)
                            }
                        }
                    }
                }
            }
        }
        if (nudgeResize) {
            val (vd, spec) = synchronized(displays) { displays[displayId] to displaySpecsByDisplay[displayId] }
            if (vd != null && spec != null) {
                runCatching { vd.resize(spec.first, spec.second, spec.third) }
            }
        }
        restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = if (touchedFocus) 35L else 10L)
        return true
    }

    /**
     * Stage-3 Atomic Task Evacuation: moves active tasks from [fromDisplayId] to [toDisplayId] via
     * `IActivityTaskManager.moveRootTaskToDisplay` BEFORE destroying [fromDisplayId] so
     * `FLAG_DESTROY_CONTENT_ON_REMOVAL` NEVER kills the hosted app or game!
     */
    @SuppressLint("PrivateApi")
    private fun evacuateTaskBetweenDisplays(fromDisplayId: Int, toDisplayId: Int, pkgHint: String): Boolean {
        if (mobileIsolation && (fromDisplayId == toDisplayId || !ownDisplay(fromDisplayId) || !ownDisplay(toDisplayId))) return false
        if (!isSystemDisplayValid(toDisplayId)) return false
        val tm = taskManager
        val cleanHint = pkgHint.trim()
        val taskIdsToMove = LinkedHashSet<Int>()
        if (fromDisplayId > Display.DEFAULT_DISPLAY) {
            val fromTasks = runCatching { tasksOnDisplay(fromDisplayId) }.getOrDefault(emptyList())
            // Move bottom-to-top so stack z-order is preserved on toDisplayId.
            for (t in fromTasks.asReversed()) {
                if (mobileIsolation && !runCatching {
                        taskInfoClass.getField("displayId").getInt(t) == fromDisplayId &&
                            taskInfoClass.getField("userId").getInt(t) == myUser
                    }.getOrDefault(false)) continue
                val tid = runCatching { taskInfoClass.getField("taskId").getInt(t) }
                    .getOrElse { runCatching { taskInfoClass.getField("id").getInt(t) }.getOrDefault(-1) }
                if (tid > 0) taskIdsToMove += tid
            }
        }
        if (!mobileIsolation && taskIdsToMove.isEmpty() && cleanHint.isNotBlank() && tm != null) {
            findTaskIdByPackageAcrossDisplays(cleanHint, excludeDisplayId = Display.DEFAULT_DISPLAY)?.let {
                taskIdsToMove += it
            }
        }
        if (taskIdsToMove.isNotEmpty()) {
            val moveMethod = tm?.javaClass?.methods?.firstOrNull {
                (it.name == "moveRootTaskToDisplay" || it.name == "moveStackToDisplay") &&
                    it.parameterTypes.size == 2 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType
            }
            var movedAny = false
            for (taskId in taskIdsToMove) {
                val moved = runCatching {
                    val api37Move = cachedMoveRootTaskToDisplayOnTopOrBottomMethod
                    when {
                        tm != null && api37Move != null -> {
                            api37Move.invoke(tm, taskId, toDisplayId, true)
                            true
                        }
                        tm != null && moveMethod != null -> {
                            moveMethod.invoke(tm, taskId, toDisplayId)
                            true
                        }
                        else -> exec("am", "display", "move-stack", "$taskId", "$toDisplayId") == 0
                    }
                }.getOrDefault(false)
                if (moved) movedAny = true
            }
            if (movedAny) {
                setFullscreenWindowingMode(toDisplayId)
                setIsolatedHideImePolicy(toDisplayId, allowShellFallback = false)
                pulseDisplayAwake(toDisplayId, wakeIfAsleep = true)
                if (cleanHint.isNotBlank()) enqueueAntiFreezeKeepalive(cleanHint)
                virtualAudio.transfer(fromDisplayId, toDisplayId)
                invalidateTopPackageCache(fromDisplayId)
                invalidateTopPackageCache(toDisplayId)
                Log.i(TAG, "Stage-3 evacuated ${taskIdsToMove.size} task(s) ($cleanHint) d=$fromDisplayId -> d=$toDisplayId")
                return true
            }
        }
        if (mobileIsolation) return false
        if (cleanHint.isNotBlank() && SAFE_SHELL_PKG_REGEX.matches(cleanHint)) {
            return startAppOnDisplay(toDisplayId, cleanHint)
        }
        return false
    }

    @SuppressLint("PrivateApi")
    private fun findTaskIdByPackageAcrossDisplays(targetPkg: String, excludeDisplayId: Int): Int? {
        val tm = taskManager ?: return null
        val d0Fg = foregroundPackageOnDisplay0()
        return runCatching {
            val getTasksMethods = tm.javaClass.methods.filter {
                it.name == "getTasks" && it.parameterTypes.isNotEmpty() && it.parameterTypes[0] == Int::class.javaPrimitiveType
            }
            val fourArg = getTasksMethods.firstOrNull { it.parameterTypes.size == 4 }
            val rawTasks: List<*> = if (fourArg != null) {
                fourArg.invoke(tm, 24, false, false, Display.INVALID_DISPLAY) as? List<*> ?: emptyList<Any>()
            } else {
                emptyList<Any>()
            }
            for (t in rawTasks) {
                if (t == null) continue
                val topAct = runCatching { taskInfoClass.getField("topActivity").get(t) as? ComponentName }.getOrNull()
                val baseAct = runCatching { taskInfoClass.getField("baseActivity").get(t) as? ComponentName }.getOrNull()
                val matches = topAct?.packageName.equals(targetPkg, ignoreCase = true) ||
                    baseAct?.packageName.equals(targetPkg, ignoreCase = true)
                if (!matches) continue
                val tDisp = runCatching { taskInfoClass.getField("displayId").getInt(t) }.getOrDefault(-1)
                if (tDisp == excludeDisplayId && d0Fg.equals(targetPkg, ignoreCase = true)) continue
                val tid = runCatching { taskInfoClass.getField("taskId").getInt(t) }
                    .getOrElse { runCatching { taskInfoClass.getField("id").getInt(t) }.getOrDefault(-1) }
                if (tid > 0) return@runCatching tid
            }
            null
        }.getOrNull()
    }

    /** Fresh task data only. A cached package name must never authorize audio changes. */
    private fun audioTasks(displayId: Int): List<SolShellVirtualAudio.Task> {
        val entries = tasksOnDisplay(displayId)
        if (entries.isEmpty()) return emptyList()
        val top = taskInfoClass.getField("topActivity")
        val base = taskInfoClass.getField("baseActivity")
        val user = taskInfoClass.getField("userId")
        return entries.map { entry ->
            val activity = top.get(entry) as? ComponentName
            SolShellVirtualAudio.Task(
                activity?.packageName.orEmpty(), (base.get(entry) as? ComponentName)?.packageName.orEmpty(),
                activity?.className.orEmpty(), user.getInt(entry),
            )
        }
    }

    /**
     * Cross-app bounce re-home: detects when an in-app click on VirtualDisplay [displayId] spawned an
     * implicit cross-app Activity onto Display 0 and seamlessly moves it back onto [displayId] — NEVER
     * stealing pre-existing Display 0 apps, SystemUI, Launcher, Sol Next, Dialer, or FLAG_SECURE screens!
     */
    @SuppressLint("PrivateApi")
    private fun pullBouncedTaskToVirtualDisplay(
        displayId: Int,
        prevD0TaskId: Int,
        prevD0Pkg: String,
        selfPkg: String,
    ): String? {
        if (!ownDisplay(displayId)) return null
        val d0Tasks = runCatching { tasksOnDisplay(Display.DEFAULT_DISPLAY) }.getOrDefault(emptyList())
        val top = d0Tasks.firstOrNull() ?: return null
        val curTaskId = runCatching { taskInfoClass.getField("taskId").getInt(top) }
            .getOrElse { runCatching { taskInfoClass.getField("id").getInt(top) }.getOrDefault(-1) }
        val topAct = runCatching { taskInfoClass.getField("topActivity").get(top) as? ComponentName }.getOrNull()
        val baseAct = runCatching { taskInfoClass.getField("baseActivity").get(top) as? ComponentName }.getOrNull()
        val curPkg = (topAct?.packageName ?: baseAct?.packageName).orEmpty().trim()
        if (curTaskId <= 0 || curTaskId == prevD0TaskId || curPkg.isBlank()) return null
        if (curPkg.equals(prevD0Pkg, ignoreCase = true) || curPkg.equals(selfPkg, ignoreCase = true)) return null
        val low = curPkg.lowercase()
        if (low == "com.android.systemui" || low.contains("launcher") || low.contains("incallui") ||
            low.contains("dialer") || low.contains("keyguard") || low.contains("biometric")
        ) {
            return null
        }
        // Never move FLAG_SECURE payment / biometric screens to a VirtualDisplay!
        val (_, winOut) = sh("dumpsys", "window", "windows")
        if (winOut.isNotBlank() && SolVirtualDisplay.hasExplicitSecureFlagForDisplay(winOut, Display.DEFAULT_DISPLAY)) {
            return null
        }
        val tm = taskManager ?: return null
        val moved = runCatching {
            val api37Move = cachedMoveRootTaskToDisplayOnTopOrBottomMethod
            if (api37Move != null) {
                api37Move.invoke(tm, curTaskId, displayId, true)
                true
            } else {
                val m = tm.javaClass.methods.firstOrNull {
                    (it.name == "moveRootTaskToDisplay" || it.name == "moveStackToDisplay") &&
                        it.parameterTypes.size == 2 &&
                        it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        it.parameterTypes[1] == Int::class.javaPrimitiveType
                }
                if (m != null) {
                    m.invoke(tm, curTaskId, displayId)
                    true
                } else {
                    exec("am", "display", "move-stack", "$curTaskId", "$displayId") == 0
                }
            }
        }.getOrDefault(false)
        if (!moved) return null
        // Restore user's previous Display 0 task cleanly.
        if (prevD0TaskId > 0) {
            runCatching { cachedSetFocusedRootTaskMethod?.invoke(tm, prevD0TaskId) }
        }
        setFullscreenWindowingMode(displayId)
        setIsolatedHideImePolicy(displayId, allowShellFallback = false)
        invalidateTopPackageCache(displayId)
        enqueueAntiFreezeKeepalive(curPkg)
        Log.i(TAG, "Cross-app bounce re-homed $curPkg (task#$curTaskId) from Display 0 -> VD#$displayId")
        return curPkg
    }

    @get:SuppressLint("PrivateApi")
    private val cachedInputManager: Any by lazy {
        runCatching {
            Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null)
        }.getOrNull() ?: Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null)!!
    }

    @get:SuppressLint("PrivateApi")
    private val cachedSetDisplayIdMethod: Method by lazy {
        InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
    }

    @get:SuppressLint("PrivateApi")
    private val cachedInjectMethod: Method by lazy {
        cachedInputManager.javaClass.getMethod(
            "injectInputEvent",
            InputEvent::class.java,
            Int::class.javaPrimitiveType,
        )
    }

    @get:SuppressLint("PrivateApi")
    private val cachedInjectToUidMethod: Method? by lazy {
        runCatching {
            cachedInputManager.javaClass.getMethod(
                "injectInputEvent",
                InputEvent::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
    }

    @get:SuppressLint("PrivateApi")
    private val cachedClipboardManager: ClipboardManager? by lazy {
        runCatching {
            val looper = Looper.getMainLooper() ?: Looper.myLooper() ?: return@runCatching null
            ClipboardManager::class.java.getDeclaredConstructor(Context::class.java, Handler::class.java)
                .apply { isAccessible = true }
                .newInstance(context, Handler(looper))
        }.getOrNull()
    }

    /** Only for events built by TouchBuffer. Key events keep their original binding. */
    private fun injectTouch(event: MotionEvent, displayId: Int, waitForResult: Boolean): Boolean {
        if (displayId <= Display.DEFAULT_DISPLAY) return false
        if (Build.VERSION.SDK_INT < 34) return injectInput(event, displayId, waitForResult)
        return dispatchBoundInput(event, waitForResult)
    }

    @SuppressLint("PrivateApi")
    private fun injectInput(event: InputEvent, displayId: Int, waitForResult: Boolean): Boolean = runCatching {
        cachedSetDisplayIdMethod.invoke(event, displayId)
        dispatchBoundInput(event, waitForResult)
    }.getOrDefault(false)

    private fun dispatchBoundInput(event: InputEvent, waitForResult: Boolean): Boolean = runCatching {
        val mode = if (waitForResult) INJECT_MODE_WAIT_FOR_RESULT else INJECT_MODE_ASYNC
        cachedInjectMethod.invoke(cachedInputManager, event, mode) as Boolean
    }.getOrDefault(false)

    @SuppressLint("PrivateApi")
    private fun injectInputToUid(event: InputEvent, displayId: Int, targetUid: Int): Boolean {
        val method = cachedInjectToUidMethod ?: return false
        return runCatching {
            cachedSetDisplayIdMethod.invoke(event, displayId)
            method.invoke(cachedInputManager, event, INJECT_MODE_WAIT_FOR_RESULT, targetUid) as Boolean
        }.getOrDefault(false)
    }

    private fun sendKeyEventTargeted(
        event: KeyEvent,
        displayId: Int,
        targetUid: Int?,
        waitForResult: Boolean = true,
    ): Boolean = if (targetUid != null) {
        injectInputToUid(event, displayId, targetUid) || injectInput(event, displayId, waitForResult)
    } else {
        injectInput(event, displayId, waitForResult)
    }

    private fun injectAsciiKeyEvents(displayId: Int, text: String): Boolean {
        val events = runCatching {
            KeyCharacterMap.load(VIRTUAL_KEYBOARD).getEvents(text.toCharArray())
        }.getOrNull() ?: return false
        if (events.isEmpty()) return false
        val targetUid = topTaskUid(displayId)
        for (ev in events) {
            ev.source = InputDevice.SOURCE_KEYBOARD
            if (!sendKeyEventTargeted(ev, displayId, targetUid, waitForResult = true)) return false
        }
        return true
    }

    @SuppressLint("PrivateApi")
    private fun getIClipboardService(): Any? = runCatching {
        val smClass = Class.forName("android.os.ServiceManager")
        val binder = smClass.getMethod("getService", String::class.java).invoke(null, "clipboard") as? IBinder
            ?: return@runCatching null
        val stubClass = Class.forName("android.content.IClipboard\$Stub")
        stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
    }.getOrNull()

    @SuppressLint("PrivateApi")
    private fun setPrimaryClipViaDirectBinder(clip: ClipData): Boolean = runCatching {
        val iClipboard = getIClipboardService() ?: return@runCatching false
        val methods = iClipboard.javaClass.methods.filter { it.name == "setPrimaryClip" }
        val pkg = SolShellContext.SHELL_PACKAGE
        for (m in methods.sortedByDescending { it.parameterCount }) {
            val args: Array<Any?> = when (m.parameterCount) {
                5 -> arrayOf(clip, pkg, null, myUser, 0) // Android 14–17 (clip, pkg, attributionTag, userId, deviceId)
                4 -> arrayOf(clip, pkg, null, myUser)    // Android 12–13 (clip, pkg, attributionTag, userId)
                3 -> arrayOf(clip, pkg, myUser)          // Android 10–11 (clip, pkg, userId)
                2 -> arrayOf(clip, pkg)
                else -> continue
            }
            if (runCatching { m.invoke(iClipboard, *args); true }.getOrDefault(false)) {
                return@runCatching true
            }
        }
        false
    }.getOrDefault(false)

    @SuppressLint("PrivateApi")
    private fun getPrimaryClipViaDirectBinder(): ClipData? = runCatching {
        val iClipboard = getIClipboardService() ?: return@runCatching null
        val methods = iClipboard.javaClass.methods.filter { it.name == "getPrimaryClip" }
        val pkg = SolShellContext.SHELL_PACKAGE
        for (m in methods.sortedByDescending { it.parameterCount }) {
            val args: Array<Any?> = when (m.parameterCount) {
                4 -> arrayOf(pkg, null, myUser, 0) // Android 14–17 (pkg, attributionTag, userId, deviceId)
                3 -> arrayOf(pkg, null, myUser)    // Android 12–13 (pkg, attributionTag, userId)
                2 -> arrayOf(pkg, myUser)          // Android 10–11 (pkg, userId)
                1 -> arrayOf(pkg)
                else -> continue
            }
            val res = runCatching { m.invoke(iClipboard, *args) as? ClipData }.getOrNull()
            if (res != null) return@runCatching res
        }
        null
    }.getOrNull()

    @SuppressLint("PrivateApi")
    private fun setClipboardViaDirectBinder(text: String, label: String = SOL_CLIP_LABEL): Boolean {
        val clip = ClipData.newPlainText(label, text).apply {
            description.extras = PersistableBundle().apply {
                putBoolean(EXTRA_SUPPRESS_CLIPBOARD_OVERLAY, true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    putBoolean(EXTRA_IS_SENSITIVE, true)
                }
            }
        }
        return setPrimaryClipViaDirectBinder(clip)
    }

    private fun setClipboardViaCachedManager(text: String, label: String = SOL_CLIP_LABEL): Boolean {
        val cm = cachedClipboardManager ?: return false
        return runCatching {
            val clip = ClipData.newPlainText(label, text)
            clip.description.extras = PersistableBundle().apply {
                putBoolean(EXTRA_SUPPRESS_CLIPBOARD_OVERLAY, true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    putBoolean(EXTRA_IS_SENSITIVE, true)
                }
            }
            cm.setPrimaryClip(clip)
            true
        }.getOrDefault(false)
    }

    private fun isSolInternalClipLabel(label: String?): Boolean {
        val s = label ?: return false
        return s == SOL_CLIP_LABEL || s.startsWith("sol-next-clip:") || s.startsWith("sol-next-input-")
    }

    private fun isActiveCrossProcessSolLease(label: String?): Boolean {
        val s = label ?: return false
        if (!s.startsWith("sol-next-clip:")) return false
        val ts = s.removePrefix("sol-next-clip:").substringBefore(':').toLongOrNull() ?: return false
        val age = System.currentTimeMillis() - ts
        return age in -5_000L..6_000L
    }

    @SuppressLint("PrivateApi")
    private fun injectUnicodeViaClipboard(
        displayId: Int,
        text: String,
        prepare: (() -> Boolean)? = null,
        revalidateTarget: (() -> Boolean)? = null,
    ): Boolean = synchronized(clipLock) {
        if (!permitsInput(displayId) || wechatUsers[displayId]?.let { it != myUser } == true) return false
        val cm = cachedClipboardManager
        fun hasPrimaryClipViaDirectBinder(): Boolean? = runCatching {
            val iClipboard = getIClipboardService() ?: return@runCatching null
            val methods = iClipboard.javaClass.methods.filter { it.name == "hasPrimaryClip" }
            val pkg = SolShellContext.SHELL_PACKAGE
            for (m in methods.sortedByDescending { it.parameterCount }) {
                val args: Array<Any?> = when (m.parameterCount) {
                    4 -> arrayOf(pkg, null, myUser, 0)
                    3 -> arrayOf(pkg, null, myUser)
                    2 -> arrayOf(pkg, myUser)
                    1 -> arrayOf(pkg)
                    else -> continue
                }
                val res = runCatching { m.invoke(iClipboard, *args) as? Boolean }.getOrNull()
                if (res != null) return@runCatching res
            }
            null
        }.getOrNull()
        fun readClipChecked(): Pair<ClipData?, Boolean> {
            val viaBinder = getPrimaryClipViaDirectBinder()
            if (viaBinder != null) return viaBinder to false
            if (cm != null) {
                return try {
                    val has = cm.hasPrimaryClip()
                    val clip = cm.primaryClip
                    if (has && clip == null) null to true else clip to false
                } catch (_: Throwable) {
                    null to true
                }
            }
            // Without ClipboardManager, require explicit Binder confirmation that clipboard is empty;
            // never treat an unreadable/unavailable Binder service as an empty clipboard!
            val binderHasClip = hasPrimaryClipViaDirectBinder()
            return if (binderHasClip == false) null to false else null to true
        }
        fun readClip(): ClipData? = readClipChecked().first
        // Cross-process lease coordination: wait briefly if Accessibility paste currently owns the clipboard.
        val waitDeadline = SystemClock.uptimeMillis() + 1_500L
        while (true) {
            val (probeClip, readDenied) = readClipChecked()
            if (readDenied) return false
            val probeLabel = probeClip?.description?.label?.toString()
            if (!isActiveCrossProcessSolLease(probeLabel)) break
            if (SystemClock.uptimeMillis() >= waitDeadline) return false
            SystemClock.sleep(50L)
        }
        val (rawClip0, readDenied0) = readClipChecked()
        if (readDenied0) return false
        val rawOriginal = rawClip0?.takeIf { it.itemCount > 0 }
        val rawLabel = rawOriginal?.description?.label?.toString()
        if (isActiveCrossProcessSolLease(rawLabel)) return false
        val original = rawOriginal?.takeUnless { isSolInternalClipLabel(it.description.label?.toString()) }
        val leaseLabel = "sol-next-clip:${System.currentTimeMillis()}:sh:${System.nanoTime() and 0xFFFF}"
        val chunks = if (text.length <= 20_000) listOf(text) else text.chunked(16_000)
        var lastWritten = ""
        fun stillOurs(expected: String): Boolean {
            val live = readClip() ?: return false
            val lbl = live.description.label?.toString()
            return live.itemCount == 1 && lbl == leaseLabel &&
                live.getItemAt(0).text?.toString() == expected
        }
        try {
            for ((idx, chunk) in chunks.withIndex()) {
                // Before writing any subsequent chunk, verify user did not copy something else AND
                // verify focus is still on the exact same editor identity!
                if (idx > 0 && (!stillOurs(lastWritten) || revalidateTarget?.invoke() == false)) return false
                val wrote = setClipboardViaCachedManager(chunk, leaseLabel) || setClipboardViaDirectBinder(chunk, leaseLabel)
                if (!wrote) return false
                lastWritten = chunk
                val preSettleMs = CLIPBOARD_PRE_PASTE_SETTLE_MS + (chunk.length / 80L).coerceAtMost(120L)
                SystemClock.sleep(preSettleMs)
                val targetReady = if (idx == 0 && prepare != null) {
                    prepare.invoke() && revalidateTarget?.invoke() != false
                } else {
                    revalidateTarget?.invoke() != false
                }
                if (!stillOurs(chunk) || !permitsInput(displayId) || !targetReady) return false
                val pasted = injectKey(displayId, KeyEvent.KEYCODE_PASTE) ||
                    (permitsInput(displayId) && stillOurs(chunk) &&
                        (if (idx == 0 && prepare != null) prepare.invoke() && revalidateTarget?.invoke() != false else revalidateTarget?.invoke() != false) &&
                        injectCtrlShortcut(displayId, KeyEvent.KEYCODE_V, topTaskUid(displayId)))
                val postHoldMs = CLIPBOARD_POST_PASTE_HOLD_MS + (chunk.length / 10L).coerceAtMost(1_200L)
                SystemClock.sleep(postHoldMs)
                if (!pasted) return false
            }
            true
        } finally {
            // Never replace another user's newer copy, including another clip with a different lease.
            if (lastWritten.isNotEmpty() && stillOurs(lastWritten)) {
                if (original != null) {
                    if (!setPrimaryClipViaDirectBinder(original)) {
                        runCatching { cm?.setPrimaryClip(original) }
                    }
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    runCatching { cm?.clearPrimaryClip() }
                }
            }
        }
    }

    private fun injectCtrlShortcut(displayId: Int, keyCode: Int, targetUid: Int? = topTaskUid(displayId)): Boolean {
        val now = SystemClock.uptimeMillis()
        val meta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        fun key(code: Int, action: Int, modifiers: Int) = KeyEvent(
            now,
            SystemClock.uptimeMillis(),
            action,
            code,
            0,
            modifiers,
            VIRTUAL_KEYBOARD,
            0,
            0,
            InputDevice.SOURCE_KEYBOARD,
        )
        var ctrlDown = false
        return try {
            if (!sendKeyEventTargeted(key(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.ACTION_DOWN, 0), displayId, targetUid, waitForResult = true)) {
                return false
            }
            ctrlDown = true
            if (!sendKeyEventTargeted(key(keyCode, KeyEvent.ACTION_DOWN, meta), displayId, targetUid, waitForResult = true)) {
                return false
            }
            sendKeyEventTargeted(key(keyCode, KeyEvent.ACTION_UP, meta), displayId, targetUid, waitForResult = true)
        } finally {
            if (ctrlDown) {
                sendKeyEventTargeted(key(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.ACTION_UP, 0), displayId, targetUid, waitForResult = false)
            }
        }
    }

    private fun tasksOnDisplay(displayId: Int): List<Any> = displayTasks?.all(displayId).orEmpty()

    private fun topTaskId(displayId: Int): Int? = runCatching {
        val top = displayTasks?.top(displayId) ?: return@runCatching null
        taskInfoClass.getField("taskId").getInt(top)
    }.getOrNull()

    @SuppressLint("DiscouragedPrivateApi")
    private fun topTaskUid(displayId: Int): Int? {
        if (Build.VERSION.SDK_INT < 33) return null
        return runCatching {
            val top = displayTasks?.top(displayId) ?: return@runCatching null
            val cn = taskTopActivity.get(top) as? ComponentName ?: return@runCatching null
            val user = taskInfoClass.getField("userId").getInt(top)
            val pm = context.packageManager
            val uid = pm.javaClass.getMethod(
                "getPackageUidAsUser",
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            ).invoke(pm, cn.packageName, 0, user) as Int
            uid.takeIf { it >= 0 }
        }.getOrNull()
    }

    private inline fun sendInputPair(
        down: () -> Boolean,
        up: () -> Boolean,
        fallback: () -> Boolean,
    ): Boolean {
        if (!down()) return fallback()
        return up() || up()
    }

    /**
     * Verified shell-assisted silent self-OTA install gate (uid=2000):
     * - Strictly validates `<64-hex-sha256>:<apkPath>` inside `ai.sol.next`'s external `ota/` directory.
     * - Anti-TOCTOU: copies the APK into shell-private `/data/local/tmp/sol_self_ota_verified.apk`,
     *   re-hashes the private copy with SHA-256, and aborts on any mismatch.
     * - Invokes `pm install -r -i ai.sol.next` via direct `ProcessBuilder` array (zero shell interpolation),
     *   always deletes the private temp APK in `finally`, and relaunches `SolCanvasActivity` on success.
     */
    private fun handleVerifiedSelfOtaInstall(payload: String): String {
        if (!selfOtaInstallInFlight.compareAndSet(false, true)) {
            return "ERR:busy"
        }
        val privateCopy = File(SELF_OTA_PRIVATE_TMP_PATH)
        try {
            val allowedPackages = setOf("ai.sol.next", "ai.sol.next.dev")
            val callerPkg = runCatching {
                context.packageManager.getPackagesForUid(allowedUid)
                    ?.firstOrNull { it in allowedPackages }
            }.getOrNull() ?: return "ERR:unauthorized_pkg"

            val sep = payload.indexOf(':')
            if (sep != 64) return "ERR:invalid_format"
            val expectedSha = payload.substring(0, 64).lowercase()
            if (!SHA256_HEX_REGEX.matches(expectedSha)) return "ERR:invalid_sha256"
            val apkPath = payload.substring(65)
            val allowedPrefix = apkPath.startsWith("/storage/emulated/0/Android/data/$callerPkg/files/ota/") ||
                apkPath.startsWith("/sdcard/Android/data/$callerPkg/files/ota/") ||
                (myUser > 0 && apkPath.startsWith("/storage/emulated/$myUser/Android/data/$callerPkg/files/ota/"))
            val hasUnsafeChars = apkPath.contains("..") ||
                apkPath.contains('\\') ||
                apkPath.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }
            if (!allowedPrefix || !apkPath.endsWith(".apk") || hasUnsafeChars) {
                return "ERR:invalid_apk_path"
            }

            val srcFile = File(apkPath)
            val canonicalPath = runCatching { srcFile.canonicalPath }.getOrNull().orEmpty()
            if (!canonicalPath.endsWith(".apk") || !canonicalPath.contains("/Android/data/$callerPkg/files/ota/")) {
                return "ERR:invalid_canonical_path"
            }
            if (!srcFile.isFile || !srcFile.canRead()) {
                return "ERR:apk_unreadable"
            }
            val srcLen = srcFile.length()
            if (srcLen < SELF_OTA_MIN_APK_BYTES || srcLen > SELF_OTA_MAX_APK_BYTES) {
                return "ERR:invalid_apk_size"
            }

            if (privateCopy.exists()) {
                runCatching { privateCopy.delete() }
            }
            val copiedBytes = try {
                FileInputStream(srcFile).use { input ->
                    FileOutputStream(privateCopy).use { output ->
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > SELF_OTA_MAX_APK_BYTES) {
                                return "ERR:invalid_apk_size"
                            }
                            output.write(buf, 0, n)
                        }
                        output.fd.sync()
                        total
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Self-OTA copy failed: ${t.message}")
                return "ERR:copy_failed"
            }
            if (copiedBytes < SELF_OTA_MIN_APK_BYTES) {
                return "ERR:invalid_apk_size"
            }
            runCatching {
                privateCopy.setWritable(false, false)
                privateCopy.setWritable(true, true)
            }

            // Re-read the shell-private copy to compute its exact SHA-256 (anti-TOCTOU verification).
            val actualSha = try {
                val md = MessageDigest.getInstance("SHA-256")
                FileInputStream(privateCopy).use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        md.update(buf, 0, n)
                    }
                }
                md.digest().joinToString("") { "%02x".format(it) }
            } catch (t: Throwable) {
                Log.w(TAG, "Self-OTA sha256 verification failed: ${t.message}")
                return "ERR:sha256_read_failed"
            }
            if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                Log.e(TAG, "Self-OTA SHA-256 mismatch: expected=$expectedSha actual=$actualSha")
                return "ERR:sha256_mismatch"
            }

            // Re-verify APK manifest packageName on the shell-private copy BEFORE running `pm install -r`
            // so a compromised caller or spoofed APK can NEVER install an arbitrary third-party package!
            val archiveInfo = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.packageManager.getPackageArchiveInfo(
                        privateCopy.absolutePath,
                        PackageManager.PackageInfoFlags.of(0L),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageArchiveInfo(privateCopy.absolutePath, 0)
                }
            }.getOrNull()
            if (archiveInfo == null || archiveInfo.packageName != callerPkg) {
                Log.e(TAG, "Self-OTA packageName mismatch: expected=$callerPkg actual=${archiveInfo?.packageName}")
                return "ERR:package_mismatch"
            }

            val (code, out) = shWithTimeout(
                SELF_OTA_INSTALL_TIMEOUT_SEC,
                "pm", "install", "-r", "-i", callerPkg, privateCopy.absolutePath,
            )
            val trimmed = out.trim().take(500)
            if (code == 0 && out.contains("Success")) {
                Log.i(TAG, "Self-OTA pm install succeeded for $callerPkg; relaunching SolCanvasActivity")
                if (myUser > 0) {
                    shWithTimeout(
                        10L,
                        "am", "start", "--user", "$myUser", "-n", "$callerPkg/.canvas.SolCanvasActivity",
                    )
                } else {
                    shWithTimeout(
                        10L,
                        "am", "start", "-n", "$callerPkg/.canvas.SolCanvasActivity",
                    )
                }
                return "OK:installed"
            }
            Log.w(TAG, "Self-OTA pm install failed (code=$code): $trimmed")
            return "ERR:$code:$trimmed"
        } finally {
            runCatching { if (privateCopy.exists()) privateCopy.delete() }
            selfOtaInstallInFlight.set(false)
        }
    }

    private fun exec(vararg cmd: String): Int = sh(*cmd).first

    private fun sh(vararg cmd: String): Pair<Int, String> = shWithTimeout(CMD_TIMEOUT_SEC, *cmd)

    private fun shWithTimeout(timeoutSec: Long, vararg cmd: String): Pair<Int, String> {
        val proc = try {
            ProcessBuilder(*cmd).redirectErrorStream(true).start()
        } catch (t: Throwable) {
            Log.w(TAG, "Command failed to start: ${cmd.joinToString(" ")}", t)
            return -1 to ""
        }
        runCatching { proc.outputStream.close() }
        val out = AtomicReference("")
        val reader = Thread {
            out.set(runCatching { proc.inputStream.bufferedReader().use { it.readText() } }.getOrDefault(""))
        }.apply {
            isDaemon = true
            start()
        }
        try {
            if (!proc.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                runCatching { proc.destroyForcibly() }
                runCatching { proc.inputStream.close() }
                runCatching { reader.join(250L) }
                return -1 to "timeout"
            }
            reader.join(1_000L)
            return proc.exitValue() to out.get()
        } finally {
            runCatching { proc.outputStream.close() }
            runCatching { proc.inputStream.close() }
            runCatching { proc.errorStream.close() }
            runCatching { if (proc.isAlive) proc.destroyForcibly() }
        }
    }

    private fun escapeXml(s: String): String =
        s.replace("&", "&amp;")
            .replace("\"", "&quot;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    companion object {
        private const val TAG = "SolBgShell"
        const val VIRTUAL_DISPLAY_NAME = "sol-next-bg"

        /** Generates unique per-instance virtual display names (`sol-next-bg-<seq>`) matching [isSolInternalVirtualDisplayName]. */
        internal fun formatVirtualDisplayName(seq: Int): String = "$VIRTUAL_DISPLAY_NAME-$seq"

        /** Identifies Sol Next's own virtual displays so external car/HDMI projectors never hijack them. */
        fun isSolInternalVirtualDisplayName(name: String?): Boolean {
            val clean = name?.trim()?.lowercase().orEmpty()
            return clean == VIRTUAL_DISPLAY_NAME ||
                clean == "sol-next-harmony-bg" ||
                clean.startsWith("sol-next-")
        }

        private const val PER_USER_RANGE = 100_000
        private const val TAP_DURATION_MS = 58L
        private const val TAP_MID_MOVE_DELAY_MS = 22L
        private const val TAP_RELEASE_DELAY_MS = TAP_DURATION_MS - TAP_MID_MOVE_DELAY_MS
        private const val CMD_TIMEOUT_SEC = 4L
        private const val KEEP_AWAKE_PERIOD_MS = 4_000L
        private const val USER_ACTIVITY_EVENT_OTHER = 0
        private const val USER_ACTIVITY_FLAG_NO_CHANGE_LIGHTS = 1
        private const val WAKE_REASON_APPLICATION = 2
        private const val DEFAULT_DISPLAY_GROUP = 0

        /** Both generations of clients treat an ERR without an alive field as inconclusive. */
        internal inline fun displayHealthReply(
            detailed: Boolean, owned: Boolean, readState: () -> Int?, cleanup: () -> Unit,
            live: (Int) -> String,
        ): String {
            if (owned) {
                try {
                    val state = readState()
                    if (state != null) return live(state)
                } catch (_: Exception) {
                    return "ERR:1:display_probe_unavailable"
                }
                cleanup()
            }
            return if (detailed) "OK:alive=0;state=${Display.STATE_OFF};group=$DEFAULT_DISPLAY_GROUP;paused=0;surf=0;pkg="
            else "DEAD"
        }

        private const val WINDOWING_MODE_FULLSCREEN = 1
        internal const val DISPLAY_IME_POLICY_HIDE = 2
        internal const val DISPLAY0_USER_INPUT_GRACE_MS = 3_000L

        /**
         * Returns true while Display 0 recently requested IME focus (e.g. user tapped the chat input box
         * during a running virtual-screen task), protecting the opening keyboard from VirtualDisplay focus
         * theft before `WindowInsets.ime` reports visible across Android 10–17 & fallback display tiers.
         */
        internal fun withinDisplay0UserInputGrace(
            nowMs: Long,
            lastRequestMs: Long,
            graceMs: Long = DISPLAY0_USER_INPUT_GRACE_MS,
        ): Boolean = lastRequestMs > 0L && (nowMs - lastRequestMs) in 0L..graceMs

        /** Pure gate for Android <= 13 Display-0 focus restoration after unavoidable VirtualDisplay operations (ONLY when Display 0 IME is open). */
        internal fun shouldRestoreDefaultDisplayFocusAfterVdOp(
            sdkInt: Int,
            displayId: Int,
            d0TaskId: Int?,
            display0ImeVisible: Boolean,
        ): Boolean = sdkInt <= Build.VERSION_CODES.TIRAMISU &&
            displayId > Display.DEFAULT_DISPLAY &&
            d0TaskId != null &&
            d0TaskId > 0 &&
            display0ImeVisible

        /**
         * Pure gate for Android 14–17 (`API 34+`) Display-0 top-focus snapback when a VirtualDisplay
         * owns independent per-display focus (`FLAG_OWN_FOCUS`) without `FLAG_STEAL_TOP_FOCUS_DISABLED`:
         * guarantees Display 0 retains `mTopFocusedDisplayId` for Doubao/iFlytek/system IME while each
         * VirtualDisplay retains its own independent `mFocusedApp` and landscape orientation!
         */
        internal fun shouldRestoreDisplay0TopFocusOnOwnFocusDisplay(
            sdkInt: Int,
            displayId: Int,
            displayFlags: Int,
        ): Boolean = sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            displayId > Display.DEFAULT_DISPLAY &&
            (displayFlags and FLAG_OWN_FOCUS) != 0 &&
            (displayFlags and FLAG_STEAL_TOP_FOCUS_DISABLED) == 0

        /**
         * Pure gate for Android <= 13 `ActivityOptions.setAvoidMoveToFront()`:
         * - Disabled on API 34+ (which has native `FLAG_OWN_FOCUS` + `FLAG_STEAL_TOP_FOCUS_DISABLED`).
         * - Enabled on API <= 33 ONLY while Display 0's soft keyboard is actively open (`display0ImeVisible`),
         *   preventing `ActivityStarter` from collapsing the user's IME while NEVER starving newly launched
         *   games/apps (such as `《问道》`) on an idle VirtualDisplay of window focus / top-resumed state!
         */
        internal fun shouldUseAvoidMoveToFrontOnLegacy(
            sdkInt: Int,
            hasExistingOtherTaskOnVd: Boolean,
            display0ImeVisible: Boolean,
        ): Boolean = sdkInt <= Build.VERSION_CODES.TIRAMISU && display0ImeVisible

        private const val INJECT_MODE_ASYNC = 0
        private const val INJECT_MODE_WAIT_FOR_RESULT = 1
        private const val INJECT_MODE_WAIT_FOR_FINISH = 2
        private const val VIRTUAL_KEYBOARD = -1

        private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"
        private const val EXTRA_SUPPRESS_CLIPBOARD_OVERLAY = "com.android.systemui.SUPPRESS_CLIPBOARD_OVERLAY"
        private const val SOL_CLIP_LABEL = "SolNext"
        private const val CLIPBOARD_PRE_PASTE_SETTLE_MS = 45L
        private const val CLIPBOARD_POST_PASTE_HOLD_MS = 160L
        private val SAFE_INPUT_TEXT_REGEX = Regex("""^[A-Za-z0-9._:@/+\- ]+$""")
        private val DUMPSYS_COMPONENT_REGEX = Regex("""([a-zA-Z0-9_.]+)/[a-zA-Z0-9_.$]+""")

        // Proven Android 11–17 DisplayManager VirtualDisplay flags & zero-fork shell commands
        internal const val INTERNAL_DISPLAY_FLAGS_CMD_PREFIX = "__sol_display_flags__:"
        internal const val INTERNAL_DISPLAY_SECURE_CMD_PREFIX = "__sol_display_secure__:"
        internal const val INTERNAL_DISPLAY_HEALTH_CMD_PREFIX = "__sol_display_health__:"
        internal const val INTERNAL_DISPLAY_HEALTH_DETAIL_CMD_PREFIX = "__sol_display_health_detail__:"
        internal const val INTERNAL_DISPLAY_WAKE_CMD_PREFIX = "__sol_display_wake__:"
        internal const val INTERNAL_DISPLAY_NUDGE_CMD_PREFIX = "__sol_display_nudge__:"
        internal const val INTERNAL_DISPLAY_EVACUATE_CMD_PREFIX = "__sol_display_evacuate__:"
        internal const val INTERNAL_CLIPBOARD_SET_CMD_PREFIX = "__sol_clipboard_set__:"
        internal const val INTERNAL_ANTIFREEZE_KEEPALIVE_CMD_PREFIX = "__sol_antifreeze_keepalive__:"
        internal const val INTERNAL_KEEPALIVE_PKG_CMD_PREFIX = "__sol_keepalive_pkg__:"
        internal const val INTERNAL_DISPLAY_REHOME_BOUNCE_CMD_PREFIX = "__sol_display_rehome_bounce__:"
        internal const val INTERNAL_SELF_OTA_INSTALL_CMD_PREFIX = "__sol_self_ota_install__:"
        internal const val INTERNAL_FOCUS_DISPLAY0_CMD = "__sol_focus_display0__"
        internal const val INTERNAL_FOCUS_DISPLAY0_IF_SAFE_CMD_PREFIX = "__sol_focus_display0_if_safe__:"
        internal const val INTERNAL_DISPLAY_FOCUSED_INPUT_CMD_PREFIX = "__sol_display_focused_input__:"
        internal const val INTERNAL_HEAL_DISPLAY0_TASKS_CMD = "__sol_heal_display0_tasks__"
        internal const val INTERNAL_RESCUE_SYSTEM_DISPLAY_CMD = "__sol_rescue_system_display__"
        private const val SELF_OTA_PRIVATE_TMP_PATH = "/data/local/tmp/sol_self_ota_verified.apk"
        private const val SELF_OTA_INSTALL_TIMEOUT_SEC = 90L
        private const val SELF_OTA_MIN_APK_BYTES = 1_000_000L
        private const val SELF_OTA_MAX_APK_BYTES = 512L * 1024L * 1024L
        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")

        // Multi-touch commit states (0=DOWN/POINTER_DOWN, 1=MOVE, 2=UP/POINTER_UP, 3=CANCEL)
        internal const val MULTI_TOUCH_STATE_DOWN = 0
        internal const val MULTI_TOUCH_STATE_MOVE = 1
        internal const val MULTI_TOUCH_STATE_UP = 2
        internal const val MULTI_TOUCH_STATE_CANCEL = 3
        private const val MAX_DIRECT_POINTERS = 5
        private const val DIRECT_MOVE_EPSILON_PX = 0.25f
        private const val MIN_SINGLE_TAP_PULSE_MS = 28L
        private const val DIRECT_DEADMAN_MS = 2_500L

        private const val ANTI_FREEZE_PERIOD_MS = 90_000L
        private const val ANTI_FREEZE_MIN_GAP_MS = 45_000L
        private const val WAKE_LOCK_LEVEL_MASK = 0x0000ffff
        private const val PARTIAL_WAKE_LOCK_LEVEL = 0x00000001
        private const val SCREEN_DIM_WAKE_LOCK_LEVEL = 0x00000006
        private const val ACQUIRE_CAUSES_WAKEUP_FLAG = 0x10000000
        private const val SURFACE_CONTROL_POWER_MODE_NORMAL = 2
        private val SAFE_SHELL_PKG_REGEX = Regex("^[A-Za-z0-9_.]+$")

        internal const val FLAG_PUBLIC = 1 shl 0
        internal const val FLAG_OWN_CONTENT_ONLY = 1 shl 3
        internal const val FLAG_SUPPORTS_TOUCH = 1 shl 6
        internal const val FLAG_ROTATES_WITH_CONTENT = 1 shl 7
        internal const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        internal const val FLAG_TRUSTED = 1 shl 10
        internal const val FLAG_OWN_DISPLAY_GROUP = 1 shl 11
        internal const val FLAG_ALWAYS_UNLOCKED = 1 shl 12
        internal const val FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13
        internal const val FLAG_OWN_FOCUS = 1 shl 14
        internal const val FLAG_STEAL_TOP_FOCUS_DISABLED = 1 shl 16
        internal const val FLAG_ALLOWS_CONTENT_MODE_SWITCH = 1 shl 17

        private val BLOCKED_KEYCODES = setOf(
            KeyEvent.KEYCODE_POWER,
            KeyEvent.KEYCODE_SLEEP,
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE,
        )

        private val taskInfoClass: Class<*> by lazy { Class.forName("android.app.TaskInfo") }

        enum class DisplayFlagTier {
            FULL_A16,
            HYPEROS_NO_STEAL_TRUSTED,
            HYPEROS_SAFE_TRUSTED,
            MINIMAL_TRUSTED,
            UNTRUSTED_FALLBACK,
        }

        /** Selects the 5-tier progressive VirtualDisplay flag ladder for the host OEM ROM. */
        internal fun selectDisplayFlagLadder(isHyperOrHarmony: Boolean): List<DisplayFlagTier> =
            if (isHyperOrHarmony) {
                listOf(
                    DisplayFlagTier.HYPEROS_NO_STEAL_TRUSTED,
                    DisplayFlagTier.HYPEROS_SAFE_TRUSTED,
                    DisplayFlagTier.MINIMAL_TRUSTED,
                    DisplayFlagTier.FULL_A16,
                    DisplayFlagTier.UNTRUSTED_FALLBACK,
                )
            } else {
                listOf(
                    DisplayFlagTier.FULL_A16,
                    DisplayFlagTier.HYPEROS_NO_STEAL_TRUSTED,
                    DisplayFlagTier.HYPEROS_SAFE_TRUSTED,
                    DisplayFlagTier.MINIMAL_TRUSTED,
                    DisplayFlagTier.UNTRUSTED_FALLBACK,
                )
            }

        /** Only activity records in this display's section may identify its foreground app. */
        internal fun parseTopPackageFromDumpsys(output: String, displayId: Int): Pair<Boolean, String?> {
            val header = "Display #$displayId"
            var inSection = false
            var activityList = false
            for (line in output.lineSequence()) {
                val row = line.trimStart()
                if (row.startsWith("Display #")) {
                    if (inSection) break
                    if (row.startsWith(header) && (row.length == header.length ||
                            row[header.length] == ':' || row[header.length].isWhitespace())) {
                        inSection = true
                        activityList = row.contains("(activities from top to bottom)")
                    }
                    continue
                }
                if (!inSection) continue
                if (row.startsWith("ActivityTaskSupervisor") || row.startsWith("RootWindowContainer")) break
                // Android 17 appends the globally focused activity after the final display,
                // even if that display is empty. Older short headers use this field locally.
                if (activityList && row.startsWith("ResumedActivity:") && line.length - row.length <= 2) break
                if (row.startsWith("topResumedActivity=") || row.startsWith("mResumedActivity:") ||
                    row.startsWith("ResumedActivity:") || row.startsWith("Resumed:")) {
                    DUMPSYS_COMPONENT_REGEX.find(row)?.let { return true to it.groupValues[1] }
                }
            }
            return inSection to null
        }

        private fun isHyperOsShellDevice(): Boolean {
            val mfg = Build.MANUFACTURER.orEmpty().lowercase()
            val brand = Build.BRAND.orEmpty().lowercase()
            if (mfg.contains("xiaomi") || mfg.contains("redmi") || mfg.contains("poco") ||
                brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco")
            ) {
                return true
            }
            val miui = runCatching {
                Class.forName("android.os.SystemProperties")
                    .getMethod("get", String::class.java, String::class.java)
                    .invoke(null, "ro.miui.ui.version.name", "") as? String
            }.getOrNull().orEmpty()
            return miui.isNotBlank()
        }

        private fun isHarmonyOsShellDevice(): Boolean {
            val mfg = Build.MANUFACTURER.orEmpty().lowercase()
            val brand = Build.BRAND.orEmpty().lowercase()
            if (mfg.contains("huawei") || brand.contains("huawei") || mfg.contains("honor") || brand.contains("honor")) {
                return true
            }
            fun prop(key: String): String = runCatching {
                Class.forName("android.os.SystemProperties")
                    .getMethod("get", String::class.java, String::class.java)
                    .invoke(null, key, "") as? String
            }.getOrNull().orEmpty()
            return prop("hw_sc.build.platform.version").isNotBlank() ||
                prop("ro.build.version.harmony").isNotBlank() ||
                prop("ro.build.hw_emui_api_level").isNotBlank()
        }

        private fun isColorOsShellDevice(): Boolean {
            val mfg = Build.MANUFACTURER.orEmpty().lowercase()
            val brand = Build.BRAND.orEmpty().lowercase()
            if (mfg.contains("oppo") || mfg.contains("oneplus") || mfg.contains("realme") ||
                brand.contains("oppo") || brand.contains("oneplus") || brand.contains("realme")
            ) {
                return true
            }
            fun prop(key: String): String = runCatching {
                Class.forName("android.os.SystemProperties")
                    .getMethod("get", String::class.java, String::class.java)
                    .invoke(null, key, "") as? String
            }.getOrNull().orEmpty()
            return prop("ro.build.version.oplusrom").isNotBlank() ||
                prop("ro.build.version.opporom").isNotBlank()
        }

        /** Returns true iff [tier] sets `FLAG_ROTATES_WITH_CONTENT` for [sdkInt]. */
        internal fun tierRotatesWithContent(sdkInt: Int, tier: DisplayFlagTier): Boolean =
            (buildDisplayFlagsForTier(sdkInt, tier) and FLAG_ROTATES_WITH_CONTENT) != 0

        fun buildDisplayFlagsForTier(sdkInt: Int, tier: DisplayFlagTier): Int = when (tier) {
            DisplayFlagTier.FULL_A16 -> buildDisplayFlags(sdkInt, trusted = true)
            DisplayFlagTier.HYPEROS_NO_STEAL_TRUSTED -> {
                var flags = FLAG_PUBLIC or
                    FLAG_OWN_CONTENT_ONLY or
                    FLAG_SUPPORTS_TOUCH or
                    FLAG_ROTATES_WITH_CONTENT or
                    FLAG_DESTROY_CONTENT_ON_REMOVAL
                if (sdkInt >= Build.VERSION_CODES.R) {
                    flags = flags or FLAG_TRUSTED
                }
                if (sdkInt >= Build.VERSION_CODES.S) {
                    flags = flags or FLAG_TOUCH_FEEDBACK_DISABLED or FLAG_ALWAYS_UNLOCKED
                }
                if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    // FLAG_OWN_FOCUS gives this VirtualDisplay its own focus + preserves Display 0 IME on VD taps.
                    // Deliberately OMIT FLAG_STEAL_TOP_FOCUS_DISABLED: on AOSP Android 15–17 it sets mDontMoveToTop=true,
                    // causing DisplayContent.mFocusedApp & mOrientationRequestingTaskDisplayArea to stay null forever
                    // so TaskDisplayArea.canSpecifyOrientation() returns false and EVERY landscape game gets stuck in a
                    // tiny 1080x810 4:3 letterbox at ROTATION_0 instead of rotating cleanly to 2400x1080 ROTATION_90!
                    flags = flags or FLAG_OWN_FOCUS
                }
                flags
            }
            DisplayFlagTier.HYPEROS_SAFE_TRUSTED -> {
                var flags = FLAG_PUBLIC or
                    FLAG_OWN_CONTENT_ONLY or
                    FLAG_SUPPORTS_TOUCH or
                    FLAG_ROTATES_WITH_CONTENT or
                    FLAG_DESTROY_CONTENT_ON_REMOVAL
                if (sdkInt >= Build.VERSION_CODES.R) {
                    flags = flags or FLAG_TRUSTED
                }
                if (sdkInt >= Build.VERSION_CODES.S) {
                    flags = flags or FLAG_TOUCH_FEEDBACK_DISABLED or FLAG_ALWAYS_UNLOCKED
                }
                flags
            }
            DisplayFlagTier.MINIMAL_TRUSTED -> {
                var flags = FLAG_PUBLIC or
                    FLAG_OWN_CONTENT_ONLY or
                    FLAG_SUPPORTS_TOUCH or
                    FLAG_ROTATES_WITH_CONTENT or
                    FLAG_DESTROY_CONTENT_ON_REMOVAL
                if (sdkInt >= Build.VERSION_CODES.R) {
                    flags = flags or FLAG_TRUSTED
                }
                flags
            }
            DisplayFlagTier.UNTRUSTED_FALLBACK -> buildDisplayFlags(sdkInt, trusted = false)
        }

        fun buildDisplayFlags(sdkInt: Int, trusted: Boolean): Int {
            var flags = FLAG_PUBLIC or
                FLAG_OWN_CONTENT_ONLY or
                FLAG_SUPPORTS_TOUCH or
                FLAG_ROTATES_WITH_CONTENT or
                FLAG_DESTROY_CONTENT_ON_REMOVAL
            if (sdkInt >= Build.VERSION_CODES.R && trusted) {
                flags = flags or FLAG_TRUSTED
            }
            if (sdkInt >= Build.VERSION_CODES.S) {
                flags = flags or FLAG_TOUCH_FEEDBACK_DISABLED
                if (trusted) {
                    flags = flags or FLAG_OWN_DISPLAY_GROUP or FLAG_ALWAYS_UNLOCKED
                }
            }
            if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && trusted) {
                // Keep FLAG_OWN_FOCUS (independent VD focus & zero Display 0 IME theft on VD touches) while
                // deliberately omitting FLAG_STEAL_TOP_FOCUS_DISABLED so Android 15–17 DisplayContent.setFocusedApp
                // populates mOrientationRequestingTaskDisplayArea and full-screen landscape games auto-rotate!
                flags = flags or FLAG_OWN_FOCUS
            }
            if (sdkInt >= ai.sol.next.os.SolAndroid17Compat.ANDROID_17_API && trusted) {
                flags = flags or FLAG_ALLOWS_CONTENT_MODE_SWITCH
            }
            return flags
        }
    }
}
