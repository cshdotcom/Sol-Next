/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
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
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.PersistableBundle
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.lang.reflect.Method
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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
    private val mutedPkgsByDisplay = ConcurrentHashMap<Int, MutableSet<String>>()
    private val shellPartialWakeLockLock = Any()
    private var shellPartialWakeLockToken: IBinder? = null
    private val legacyFocusSnapLock = Any()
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
    @Volatile
    private var antiFreezeFuture: ScheduledFuture<*>? = null
    private val clipLock = Any()
    private val selfOtaInstallInFlight = AtomicBoolean(false)
    private val myUser: Int = allowedUid / PER_USER_RANGE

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

    override fun createDisplay(surface: Surface, width: Int, height: Int, dpi: Int): Int {
        // True 1:1 native physical screen support (supports 2K/4K/Foldables/Xiaomi HyperOS 3/HarmonyOS)
        val safeW = width.coerceIn(320, 4096)
        val safeH = height.coerceIn(320, 4096)
        val safeDpi = dpi.coerceIn(120, 840)
        // 5-Tier Progressive Flag Ladder across Android 11–17 (HyperOS, HarmonyOS, ColorOS, OriginOS, OneUI, Pixel/AOSP):
        val ladder = selectDisplayFlagLadder(isHyperOsShellDevice() || isHarmonyOsShellDevice())
        for (tier in ladder) {
            try {
                val id = createVirtualDisplayInternal(surface, safeW, safeH, safeDpi, tier)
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
    ): Int {
        val flags = buildDisplayFlagsForTier(Build.VERSION.SDK_INT, tier)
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
        ensureShellPartialWakeLockHeld()
        if (groupId > DEFAULT_DISPLAY_GROUP) {
            acquirePerDisplayAwakeWakeLock(displayId, wakeIfAsleep = true)
        }
        // Android 17 VirtualDisplays initialize in STATE_UNKNOWN (0); wake immediately via wakeUpWithDisplayId
        // (without waking Display 0!) so the first Activity launch lands on an active STATE_ON display.
        pulseDisplayAwake(displayId, wakeIfAsleep = true)
        startKeepAwake(displayId)
        ensureAntiFreezeLoopRunning()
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
        stopLiveTouch(displayId)
        releaseTouchFrame(displayId)
        stopKeepAwake(displayId)
        releasePerDisplayWakeLock(displayId)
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
        restoreMutedAudioForDisplay(displayId)
        releaseShellPartialWakeLockIfIdle()
    }

    override fun destroyDisplay(displayId: Int) {
        stopLiveTouch(displayId)
        releaseTouchFrame(displayId)
        stopKeepAwake(displayId)
        releasePerDisplayWakeLock(displayId)
        displayFlagsByDisplay.remove(displayId)
        displaySpecsByDisplay.remove(displayId)
        displayPausedBySystem.remove(displayId)
        displayGroupByDisplay.remove(displayId)
        lastTopPkgByDisplay.remove(displayId)
        lastDumpsysAtByDisplay.remove(displayId)
        val (vd, trackedSurface) = synchronized(displays) {
            displays.remove(displayId) to displaySurfaces.remove(displayId)
        }
        restoreMutedAudioForDisplay(displayId)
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
        restoreAllMutedAudio()
        liveTouchSessions.keys.toList().forEach(::stopLiveTouch)
        directTouchSessions.keys.toList().forEach(::releaseTouchFrame)
        runCatching { callAudio.stopAll() }
        runCatching { shellUiTree.destroy() }
        awakeTasks.keys.toList().forEach(::stopKeepAwake)
        perDisplayWakeLockTokens.keys.toList().forEach(::releasePerDisplayWakeLock)
        antiFreezeFuture?.cancel(false)
        antiFreezeFuture = null
        displayFlagsByDisplay.clear()
        displaySpecsByDisplay.clear()
        displayPausedBySystem.clear()
        displayGroupByDisplay.clear()
        lastTopPkgByDisplay.clear()
        lastDumpsysAtByDisplay.clear()
        val (allDisplays, allSurfaces) = synchronized(displays) {
            val d = displays.values.toList()
            val s = displaySurfaces.values.toList()
            displays.clear()
            displaySurfaces.clear()
            d to s
        }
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

    override fun startAppOnDisplay(displayId: Int, packageName: String): Boolean {
        if (!ownDisplay(displayId) || packageName.isBlank()) return false
        pulseDisplayAwake(displayId, wakeIfAsleep = true)
        val pkg = packageName.trim()
        val d0FgPkg = foregroundPackageOnDisplay0()
        if (d0FgPkg != null && d0FgPkg.equals(pkg, ignoreCase = true)) {
            Log.w(TAG, "Refusing to steal active Display 0 foreground app '$pkg' onto VirtualDisplay #$displayId")
            return false
        }
        invalidateTopPackageCache(displayId)
        val intent = runCatching {
            context.packageManager.getLaunchIntentForPackage(pkg)
        }.getOrNull() ?: resolveLauncherIntentFallback(pkg)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (startActivityAsShell(displayId, intent, explicitTargetPkg = pkg)) {
                enqueueAntiFreezeKeepalive(pkg)
                return true
            }
            if (foregroundPackageOnDisplay0()?.equals(pkg, ignoreCase = true) == true) return false
            val comp = intent.component?.flattenToShortString()
            if (!comp.isNullOrBlank()) {
                val (d0TaskId, d0ImeVisible) = captureLegacyDisplay0FocusGuard()
                val ok = exec("am", "start", "--user", "$myUser", "--display", "$displayId", "-n", comp) == 0
                if (ok) {
                    setIsolatedHideImePolicy(displayId, allowShellFallback = false)
                    val pinned = enforceTaskPinnedToDisplay(displayId, pkg, d0ForegroundPkg = d0FgPkg)
                    if (pinned) enqueueAntiFreezeKeepalive(pkg)
                    restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 45L)
                    return pinned
                }
                return false
            }
        }
        val resolved = resolveLauncherComponent(pkg)
        if (resolved != null) {
            val cn = ComponentName.unflattenFromString(resolved)
            if (cn != null) {
                val compIntent = Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(cn)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (startActivityAsShell(displayId, compIntent, explicitTargetPkg = pkg)) {
                    enqueueAntiFreezeKeepalive(pkg)
                    return true
                }
                if (foregroundPackageOnDisplay0()?.equals(pkg, ignoreCase = true) == true) return false
            }
            val (d0TaskId, d0ImeVisible) = captureLegacyDisplay0FocusGuard()
            val ok = exec("am", "start", "--user", "$myUser", "--display", "$displayId", "-n", resolved) == 0
            if (ok) {
                setIsolatedHideImePolicy(displayId, allowShellFallback = false)
                val pinned = enforceTaskPinnedToDisplay(displayId, pkg, d0ForegroundPkg = d0FgPkg)
                if (pinned) enqueueAntiFreezeKeepalive(pkg)
                restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 45L)
                return pinned
            }
            return false
        }
        val (d0TaskId, d0ImeVisible) = captureLegacyDisplay0FocusGuard()
        val ok = exec(
            "am", "start", "--user", "$myUser", "--display", "$displayId",
            "-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER, "-p", pkg,
        ) == 0
        if (ok) {
            setIsolatedHideImePolicy(displayId, allowShellFallback = false)
            val pinned = enforceTaskPinnedToDisplay(displayId, pkg, d0ForegroundPkg = d0FgPkg)
            if (pinned) enqueueAntiFreezeKeepalive(pkg)
            restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 45L)
            return pinned
        }
        return false
    }

    override fun startComponentOnDisplay(displayId: Int, component: String): Boolean {
        if (!ownDisplay(displayId) || component.isBlank()) return false
        pulseDisplayAwake(displayId, wakeIfAsleep = true)
        val cn = ComponentName.unflattenFromString(component.trim()) ?: return false
        val d0FgPkg = foregroundPackageOnDisplay0()
        invalidateTopPackageCache(displayId)
        val intent = Intent().setComponent(cn).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (startActivityAsShell(displayId, intent, explicitTargetPkg = cn.packageName)) return true
        val (d0TaskId, d0ImeVisible) = captureLegacyDisplay0FocusGuard()
        val ok = exec("am", "start", "--user", "$myUser", "--display", "$displayId", "-n", cn.flattenToShortString()) == 0
        if (ok) {
            setIsolatedHideImePolicy(displayId, allowShellFallback = false)
            val pinned = enforceTaskPinnedToDisplay(displayId, cn.packageName, d0ForegroundPkg = d0FgPkg)
            restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 45L)
            return pinned
        }
        return false
    }

    override fun startUriOnDisplay(displayId: Int, action: String?, uri: String?): Boolean {
        return startIntentOnDisplay(displayId, action, uri, null)
    }

    override fun startIntentOnDisplay(displayId: Int, action: String?, uri: String?, extras: Bundle?): Boolean {
        if (!ownDisplay(displayId)) return false
        pulseDisplayAwake(displayId, wakeIfAsleep = true)
        val d0FgPkg = foregroundPackageOnDisplay0()
        invalidateTopPackageCache(displayId)
        val act = action?.takeIf { it.isNotBlank() } ?: Intent.ACTION_VIEW
        val intent = Intent(act).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (act == android.provider.Settings.ACTION_SETTINGS) {
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val mime = extras?.getString("__sol_mime_type__")?.takeIf { it.isNotBlank() }
        val cleanExtras = extras?.let { Bundle(it).apply { remove("__sol_mime_type__") } }
        when {
            !uri.isNullOrBlank() && mime != null -> intent.setDataAndType(Uri.parse(uri.trim()), mime)
            !uri.isNullOrBlank() -> intent.data = Uri.parse(uri.trim())
            mime != null -> intent.type = mime
        }
        if (cleanExtras != null && !cleanExtras.isEmpty) {
            intent.putExtras(cleanExtras)
        }
        val resolvedPkg = resolveTargetPackageForIntent(intent)
        if (startActivityAsShell(displayId, intent, explicitTargetPkg = resolvedPkg)) return true
        val args = mutableListOf("am", "start", "--user", "$myUser", "--display", "$displayId", "-a", act)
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
        val (d0TaskId, d0ImeVisible) = captureLegacyDisplay0FocusGuard()
        val ok = exec(*args.toTypedArray()) == 0
        if (ok) {
            setIsolatedHideImePolicy(displayId, allowShellFallback = false)
            val verified = if (!resolvedPkg.isNullOrBlank()) {
                enforceTaskPinnedToDisplay(displayId, resolvedPkg, d0ForegroundPkg = d0FgPkg)
            } else {
                verifyAnyFreshTaskOnDisplay(displayId)
            }
            restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 45L)
            return verified
        }
        return false
    }

    override fun injectTap(displayId: Int, x: Int, y: Int): Boolean {
        if (!ownDisplay(displayId)) return false
        pulseDisplayAwake(displayId, wakeIfAsleep = true)
        val (d0TaskId, d0ImeVisible) = captureLegacyDisplay0FocusGuard()
        val downTime = SystemClock.uptimeMillis()
        fun fingerEvent(eventTime: Long, action: Int): MotionEvent {
            val props = MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
            val coords = MotionEvent.PointerCoords().apply {
                this.x = x.toFloat()
                this.y = y.toFloat()
                pressure = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) 0f else 1f
                size = 0.12f
                touchMajor = 18f
                touchMinor = 18f
            }
            return MotionEvent.obtain(
                downTime,
                eventTime,
                action,
                1,
                arrayOf(props),
                arrayOf(coords),
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0,
            )
        }
        val down = fingerEvent(downTime, MotionEvent.ACTION_DOWN)
        val downOk = try {
            injectInput(down, displayId, waitForResult = false)
        } finally {
            down.recycle()
        }
        if (!downOk) {
            val fbOk = exec("input", "-d", "$displayId", "tap", "$x", "$y") == 0
            if (fbOk) restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 10L)
            return fbOk
        }
        var released = false
        var lastEvTime = downTime
        val ok = try {
            // Game-grade 28ms tap (async ACTION_DOWN -> 14ms -> ACTION_MOVE -> 14ms -> sync ACTION_UP)
            // cuts per-tap Binder blocking in half while preserving Unity/Cocos/SurfaceView click registration!
            SystemClock.sleep(TAP_MID_MOVE_DELAY_MS)
            val moveTime = maxOf(SystemClock.uptimeMillis(), lastEvTime)
            lastEvTime = moveTime
            val move = fingerEvent(moveTime, MotionEvent.ACTION_MOVE)
            try {
                injectInput(move, displayId, waitForResult = false)
            } finally {
                move.recycle()
            }
            SystemClock.sleep(TAP_RELEASE_DELAY_MS)
            val upTime = maxOf(SystemClock.uptimeMillis(), lastEvTime)
            lastEvTime = upTime
            val up = fingerEvent(upTime, MotionEvent.ACTION_UP)
            val upOk = try {
                injectInput(up, displayId, waitForResult = true) ||
                    injectInput(up, displayId, waitForResult = true)
            } finally {
                up.recycle()
            }
            released = upOk
            upOk
        } finally {
            if (!released) {
                val cancel = fingerEvent(maxOf(SystemClock.uptimeMillis(), lastEvTime), MotionEvent.ACTION_CANCEL)
                try {
                    runCatching { injectInput(cancel, displayId, waitForResult = false) }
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
        if (!ownDisplay(displayId)) return false
        pulseDisplayAwake(displayId, wakeIfAsleep = true)
        val (d0TaskId, d0ImeVisible) = captureLegacyDisplay0FocusGuard()
        val n = times.size
        if (n < 2 || n > MAX_STROKE_POINTS || xs.size != n || ys.size != n || times[0] != 0L ||
            times.last() > MAX_STROKE_MS || (1 until n).any { times[it] < times[it - 1] }
        ) {
            return false
        }
        val downTime = SystemClock.uptimeMillis()
        var lastEventTime = downTime
        fun makeEvent(i: Int, action: Int, eventTime: Long): MotionEvent {
            val props = MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
            val coords = MotionEvent.PointerCoords().apply {
                x = xs[i].toFloat()
                y = ys[i].toFloat()
                pressure = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) 0f else 1f
                size = 0.12f
                touchMajor = 18f
                touchMinor = 18f
            }
            return MotionEvent.obtain(
                downTime,
                eventTime,
                action,
                1,
                arrayOf(props),
                arrayOf(coords),
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0,
            )
        }
        fun send(i: Int, action: Int, waitResult: Boolean): Boolean {
            val targetTime = downTime + times[i]
            val wait = targetTime - SystemClock.uptimeMillis()
            if (wait > 0L) SystemClock.sleep(wait)
            val nowMs = SystemClock.uptimeMillis()
            val evTime = maxOf(targetTime, nowMs, lastEventTime)
            lastEventTime = evTime
            val ev = makeEvent(i, action, evTime)
            return try {
                injectInput(ev, displayId, waitForResult = waitResult)
            } finally {
                ev.recycle()
            }
        }
        // Guaranteed ordered ACTION_DOWN (waitForResult=true) so long-press & drag start on the exact pixel & ms
        if (!send(0, MotionEvent.ACTION_DOWN, waitResult = true)) {
            val fbOk = exec(
                "input", "-d", "$displayId", "swipe",
                "${xs.first()}", "${ys.first()}", "${xs.last()}", "${ys.last()}",
                "${times.last().coerceIn(80L, 4_000L)}",
            ) == 0
            if (fbOk) restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 10L)
            return fbOk
        }
        var released = false
        val ok = try {
            // Stream intermediate points strictly up to n - 2 (no duplicate MOVE at ACTION_UP timestamp!)
            for (i in 1 until (n - 1)) {
                send(i, MotionEvent.ACTION_MOVE, waitResult = false)
            }
            // If only 2 points were passed (start & end), sleep cleanly until times[n-1] before ACTION_UP
            val upOk = send(n - 1, MotionEvent.ACTION_UP, waitResult = true) ||
                send(n - 1, MotionEvent.ACTION_UP, waitResult = true)
            released = upOk
            upOk
        } finally {
            // Safety invariant: NEVER leave a ghost finger stuck down on the VirtualDisplay!
            if (!released) {
                runCatching { send(n - 1, MotionEvent.ACTION_CANCEL, waitResult = false) }
            }
        }
        if (ok) {
            restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 10L)
        }
        return ok
    }

    override fun injectKey(displayId: Int, keyCode: Int): Boolean {
        if (!ownDisplay(displayId)) return false
        if (keyCode in BLOCKED_KEYCODES) return false
        // Android <= 13 Anti-IME-Theft: submit Enter via pure Accessibility ACTION_IME_ENTER
        // without injecting any KeyEvent into InputDispatcher (zero focus steal on Display 0!).
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU && keyCode == KeyEvent.KEYCODE_ENTER) {
            if (runCatching { shellUiTree.performNodeAction(displayId, null, SolShellUiTree.ACTION_IME_ENTER, null) == 1 }.getOrDefault(false)) {
                return true
            }
        }
        val (d0TaskId, d0ImeVisible) = captureLegacyDisplay0FocusGuard()
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0, VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val up = KeyEvent(now, now + 12L, KeyEvent.ACTION_UP, keyCode, 0, 0, VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val targetUid = topTaskUid(displayId)
        val ok = sendInputPair(
            down = { sendKeyEventTargeted(down, displayId, targetUid, waitForResult = true) },
            up = { sendKeyEventTargeted(up, displayId, targetUid, waitForResult = true) },
            fallback = { exec("input", "-d", "$displayId", "keyevent", "$keyCode") == 0 },
        )
        if (ok && (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_HOME)) {
            invalidateTopPackageCache(displayId)
        }
        if (ok) {
            restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 18L)
        }
        return ok
    }

    override fun injectText(displayId: Int, text: String): Boolean {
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
                val directOk = runCatching {
                    shellUiTree.performNodeAction(displayId, null, SolShellUiTree.ACTION_SET_TEXT, targetText) == 1
                }.getOrDefault(false)
                if (directOk) {
                    var readback = runCatching { shellUiTree.readFocusedInputText(displayId) }.getOrNull()
                    if (readback == null || !matchesCombinedText(readback, targetText)) {
                        SystemClock.sleep(20L)
                        readback = runCatching { shellUiTree.readFocusedInputText(displayId) }.getOrNull()
                    }
                    if (readback != null && matchesCombinedText(readback, targetText)) {
                        return true
                    }
                }
            }
        }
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
        val ok = injectUnicodeViaClipboard(displayId, text)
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

    /**
     * Multi-Touch 2-Pointer Hardware Pinch / Zoom Gesture (`ACTION_DOWN` -> `ACTION_POINTER_DOWN` ->
     * 18-frame minimum-jerk simultaneous 2-finger `ACTION_MOVE` -> `ACTION_POINTER_UP` -> `ACTION_UP`).
     */
    override fun injectPinch(
        displayId: Int,
        cx: Int,
        cy: Int,
        startHalfSpanPx: Int,
        endHalfSpanPx: Int,
        durationMs: Long,
    ): Boolean {
        if (!ownDisplay(displayId)) return false
        pulseDisplayAwake(displayId, wakeIfAsleep = false)
        val (d0TaskId, d0ImeVisible) = captureLegacyDisplay0FocusGuard()
        val dur = durationMs.coerceIn(140L, 2_500L)
        val steps = (dur / 16L).toInt().coerceIn(8, 36)
        val s0 = startHalfSpanPx.coerceIn(24, 900).toFloat()
        val s1 = endHalfSpanPx.coerceIn(24, 900).toFloat()
        val downTime = SystemClock.uptimeMillis()
        var lastEventTime = downTime
        fun nextMonotonicTime(candidate: Long = SystemClock.uptimeMillis()): Long {
            val t = maxOf(candidate, downTime, lastEventTime)
            lastEventTime = t
            return t
        }

        fun makeTwoFingerEvent(
            eventTime: Long,
            action: Int,
            count: Int,
            halfSpan: Float,
            p0Up: Boolean = false,
            p1Up: Boolean = false,
        ): MotionEvent {
            // Diagonal 35-deg axis avoids edge system back gestures on both portrait & landscape!
            val dx = halfSpan * 0.72f
            val dy = halfSpan * 0.69f
            val props = Array(count) { idx ->
                MotionEvent.PointerProperties().apply {
                    id = idx
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            }
            val coords = Array(count) { idx ->
                MotionEvent.PointerCoords().apply {
                    x = if (idx == 0) (cx - dx).coerceAtLeast(2f) else (cx + dx).coerceAtLeast(2f)
                    y = if (idx == 0) (cy - dy).coerceAtLeast(2f) else (cy + dy).coerceAtLeast(2f)
                    val up = if (idx == 0) p0Up else p1Up
                    pressure = if (up) 0f else 1f
                    size = 0.12f
                    touchMajor = 18f
                    touchMinor = 18f
                }
            }
            return MotionEvent.obtain(
                downTime,
                eventTime,
                action,
                count,
                props,
                coords,
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0,
            )
        }

        fun sendEv(ev: MotionEvent, wait: Boolean): Boolean = try {
            injectInput(ev, displayId, waitForResult = wait)
        } finally {
            ev.recycle()
        }

        if (!sendEv(makeTwoFingerEvent(downTime, MotionEvent.ACTION_DOWN, 1, s0), wait = true)) {
            return false
        }
        var released = false
        return try {
            SystemClock.sleep(12L)
            val tPtrDown = nextMonotonicTime(maxOf(downTime + 12L, SystemClock.uptimeMillis()))
            val ptrDownAction = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            if (!sendEv(makeTwoFingerEvent(tPtrDown, ptrDownAction, 2, s0), wait = true)) {
                return false
            }
            val moveStart = tPtrDown
            for (i in 1..steps) {
                val u = i.toFloat() / steps.toFloat()
                // Minimum-jerk smooth S-curve: 10u^3 - 15u^4 + 6u^5
                val smooth = u * u * u * (10f + u * (-15f + 6f * u))
                val span = s0 + (s1 - s0) * smooth
                val targetMs = moveStart + (dur * u).toLong()
                val sleep = targetMs - SystemClock.uptimeMillis()
                if (sleep > 1L) SystemClock.sleep(sleep)
                sendEv(makeTwoFingerEvent(nextMonotonicTime(), MotionEvent.ACTION_MOVE, 2, span), wait = false)
            }
            SystemClock.sleep(24L)
            val tPtrUp = nextMonotonicTime()
            val ptrUpAction = MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            sendEv(makeTwoFingerEvent(tPtrUp, ptrUpAction, 2, s1, p1Up = true), wait = true)
            SystemClock.sleep(10L)
            val upOk = sendEv(makeTwoFingerEvent(nextMonotonicTime(), MotionEvent.ACTION_UP, 1, s1, p0Up = true), wait = true)
            released = upOk
            upOk
        } finally {
            if (!released) {
                runCatching {
                    sendEv(makeTwoFingerEvent(nextMonotonicTime(), MotionEvent.ACTION_CANCEL, 2, s1), wait = false)
                }
            }
            restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 12L)
        }
    }

    /**
     * Real-Time 60Hz Multi-Touch Concurrent Gesture Engine (up to 4 simultaneous fingers!).
     *
     * `tracksFlat` packs 6 ints per pointer track: `[x1, y1, x2, y2, startMs, endMs]`.
     * Runs a true 60Hz (`16ms`) multi-pointer state machine emitting strictly valid Android
     * `ACTION_DOWN` / `ACTION_POINTER_DOWN` / simultaneous `ACTION_MOVE` / `ACTION_POINTER_UP` / `ACTION_UP`
     * events so virtual joystick + camera pan + jump/action buttons can fire concurrently with zero ghost fingers!
     */
    override fun injectMultiTouch(displayId: Int, tracksFlat: IntArray, totalDurationMs: Long): Boolean {
        if (!ownDisplay(displayId) || tracksFlat.size < 6) return false
        pulseDisplayAwake(displayId, wakeIfAsleep = false)
        val (d0TaskId, d0ImeVisible) = captureLegacyDisplay0FocusGuard()
        val trackCount = (tracksFlat.size / 6).coerceAtMost(4)
        data class Track(
            val id: Int,
            val x1: Float,
            val y1: Float,
            val x2: Float,
            val y2: Float,
            val startMs: Long,
            val endMs: Long,
        ) {
            fun posAt(tMs: Long): Pair<Float, Float> {
                val span = (endMs - startMs).coerceAtLeast(1L)
                val u = ((tMs - startMs).toFloat() / span.toFloat()).coerceIn(0f, 1f)
                val smooth = u * u * u * (10f + u * (-15f + 6f * u))
                return (x1 + (x2 - x1) * smooth) to (y1 + (y2 - y1) * smooth)
            }
        }

        val tracks = (0 until trackCount).map { i ->
            val b = i * 6
            val s = tracksFlat[b + 4].toLong().coerceIn(0L, 4_500L)
            val e = tracksFlat[b + 5].toLong().coerceIn(s + 16L, 5_000L)
            Track(
                id = i,
                x1 = tracksFlat[b].coerceAtLeast(1).toFloat(),
                y1 = tracksFlat[b + 1].coerceAtLeast(1).toFloat(),
                x2 = tracksFlat[b + 2].coerceAtLeast(1).toFloat(),
                y2 = tracksFlat[b + 3].coerceAtLeast(1).toFloat(),
                startMs = s,
                endMs = e,
            )
        }
        val maxEndMs = maxOf(totalDurationMs.coerceIn(32L, 5_000L), tracks.maxOf { it.endMs })
        // Track index -> assigned hardware pointer slot (reuses lowest freed pointer ID 0..3 like real digitizers!)
        val activeTrackIndices = mutableListOf<Int>()
        val pointerSlotByTrack = IntArray(trackCount) { -1 }
        val slotUsed = BooleanArray(4)
        val started = BooleanArray(trackCount)
        val finished = BooleanArray(trackCount)
        val scheduleStartMs = SystemClock.uptimeMillis()
        var currentDownTime = scheduleStartMs
        var lastEventTime = scheduleStartMs
        fun nextMultiTouchTime(refreshDown: Boolean = false): Long {
            val now = SystemClock.uptimeMillis()
            return if (refreshDown) {
                val t = maxOf(now, lastEventTime)
                currentDownTime = t
                lastEventTime = t
                t
            } else {
                val t = maxOf(now, currentDownTime, lastEventTime)
                lastEventTime = t
                t
            }
        }

        fun allocPointerSlot(): Int {
            for (s in 0 until 4) {
                if (!slotUsed[s]) {
                    slotUsed[s] = true
                    return s
                }
            }
            return 0
        }

        fun buildEvent(eventTime: Long, action: Int, tMs: Long, releasingTrackIdx: Int = -1): MotionEvent {
            val count = activeTrackIndices.size
            val props = Array(count) { idx ->
                val trIdx = activeTrackIndices[idx]
                MotionEvent.PointerProperties().apply {
                    id = pointerSlotByTrack[trIdx].coerceAtLeast(0)
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            }
            val coords = Array(count) { idx ->
                val trIdx = activeTrackIndices[idx]
                val tr = tracks[trIdx]
                val (px, py) = tr.posAt(tMs)
                MotionEvent.PointerCoords().apply {
                    x = px
                    y = py
                    pressure = if (trIdx == releasingTrackIdx) 0f else 1f
                    size = 0.12f
                    touchMajor = 18f
                    touchMinor = 18f
                }
            }
            return MotionEvent.obtain(
                currentDownTime,
                eventTime,
                action,
                count,
                props,
                coords,
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0,
            )
        }

        fun dispatch(ev: MotionEvent, wait: Boolean): Boolean = try {
            injectInput(ev, displayId, waitForResult = wait)
        } finally {
            ev.recycle()
        }

        var anySent = false
        return try {
            var tMs = 0L
            while (tMs <= maxEndMs + 16L) {
                val nowTarget = scheduleStartMs + tMs
                val sleep = nowTarget - SystemClock.uptimeMillis()
                if (sleep > 1L) SystemClock.sleep(sleep)

                // 1. Release pointers reaching endMs BEFORE activating overlapping tracks so pointer IDs reuse cleanly!
                for (tr in tracks) {
                    if (started[tr.id] && !finished[tr.id] && tMs >= tr.endMs) {
                        finished[tr.id] = true
                        val idx = activeTrackIndices.indexOf(tr.id)
                        if (idx >= 0) {
                            val act = if (activeTrackIndices.size == 1) {
                                MotionEvent.ACTION_UP
                            } else {
                                MotionEvent.ACTION_POINTER_UP or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                            }
                            dispatch(buildEvent(nextMultiTouchTime(), act, tMs, releasingTrackIdx = tr.id), wait = true)
                            activeTrackIndices.removeAt(idx)
                            val slot = pointerSlotByTrack[tr.id]
                            if (slot in 0 until 4) slotUsed[slot] = false
                            pointerSlotByTrack[tr.id] = -1
                        }
                    }
                }

                // 2. Activate newly starting pointers (refreshes currentDownTime whenever finger count goes 0 -> 1!)
                for (tr in tracks) {
                    if (!started[tr.id] && tMs >= tr.startMs) {
                        started[tr.id] = true
                        val slot = allocPointerSlot()
                        pointerSlotByTrack[tr.id] = slot
                        activeTrackIndices += tr.id
                        val idx = activeTrackIndices.lastIndex
                        val isFirstDown = activeTrackIndices.size == 1
                        val evTime = nextMultiTouchTime(refreshDown = isFirstDown)
                        val act = if (isFirstDown) {
                            MotionEvent.ACTION_DOWN
                        } else {
                            MotionEvent.ACTION_POINTER_DOWN or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                        }
                        if (dispatch(buildEvent(evTime, act, tMs), wait = true)) {
                            anySent = true
                        }
                    }
                }

                // 3. Emit 144Hz simultaneous ACTION_MOVE for all active pointers
                if (activeTrackIndices.isNotEmpty()) {
                    dispatch(buildEvent(nextMultiTouchTime(), MotionEvent.ACTION_MOVE, tMs), wait = false)
                }

                if (finished.all { it }) break
                tMs += 7L // True 144Hz multi-touch control tick
            }
            anySent
        } finally {
            // Guaranteed cleanup: NEVER leave any pointer stuck down on the VirtualDisplay!
            if (activeTrackIndices.isNotEmpty()) {
                runCatching {
                    dispatch(buildEvent(nextMultiTouchTime(), MotionEvent.ACTION_CANCEL, maxEndMs), wait = false)
                }
                activeTrackIndices.clear()
            }
            restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 12L)
        }
    }

    /** Clears existing text in the focused field via zero-flicker `ACTION_SET_TEXT("")` with `Ctrl+A` + `DEL` fallback. */
    override fun clearFocusedText(displayId: Int): Boolean {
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
     * Persistent 60Hz Live-Pointer Servo ("See-While-Acting" continuous multi-touch digitizer):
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
        if (!ownDisplay(displayId)) return false
        stopLiveTouch(displayId)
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
        val s = liveTouchSessions[displayId] ?: return false
        if (!s.running) return false
        val prevFire = s.fireHold
        val prevVxSign = if (s.aimVx > 40f) 1 else if (s.aimVx < -40f) -1 else 0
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
        val newVxSign = if (s.aimVx > 40f) 1 else if (s.aimVx < -40f) -1 else 0
        // Phase-locked <0.1ms wakeup whenever trigger, pulse, or aim direction flips!
        if (fireHold != prevFire || newVxSign != prevVxSign || hasPulse) {
            synchronized(s.tickWakeLock) {
                s.tickWakeLock.notifyAll()
            }
        }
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

        fun buildMotion(eventTime: Long, action: Int, releasingId: Int = -1): MotionEvent {
            val count = active.size
            val props = Array(count) { i ->
                MotionEvent.PointerProperties().apply {
                    id = active[i].id
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            }
            val coords = Array(count) { i ->
                val p = active[i]
                MotionEvent.PointerCoords().apply {
                    x = p.x
                    y = p.y
                    pressure = if (p.id == releasingId) 0f else 1f
                    size = 0.12f
                    touchMajor = 18f
                    touchMinor = 18f
                }
            }
            return MotionEvent.obtain(
                downTime,
                eventTime,
                action,
                count,
                props,
                coords,
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0,
            )
        }

        fun sendEv(ev: MotionEvent, wait: Boolean) {
            try {
                injectInput(ev, s.displayId, waitForResult = wait)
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

        try {
            while (s.running && ownDisplay(s.displayId)) {
                val tickStart = SystemClock.uptimeMillis()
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

                // 4. Emit unified 144Hz ACTION_MOVE for all active fingers
                if (active.isNotEmpty()) {
                    sendEv(buildMotion(SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE), wait = false)
                }

                val elapsed = SystemClock.uptimeMillis() - tickStart
                val sleepMs = 7L - elapsed
                if (sleepMs > 1L) {
                    synchronized(s.tickWakeLock) {
                        runCatching { s.tickWakeLock.wait(sleepMs) }
                    }
                }
            }
        } finally {
            if (active.isNotEmpty()) {
                runCatching {
                    sendEv(buildMotion(SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL), wait = false)
                }
                active.clear()
            }
        }
    }

    /**
     * Phase-Locked FSD Direct Multi-Touch Commit State (`commitTouchFrame` / `releaseTouchFrame`):
     * Zero secondary timer thread, zero velocity drift! Every frame from `UnifiedNerve` commits exact
     * 3-finger physical coordinates synchronously on the visual frame clock (`< 0.2ms`), with a
     * lightweight 1.8s deadman auto-cancel watchdog guaranteeing zero stuck fingers.
     */
    private class DirectTouchSession(val displayId: Int) {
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
        val count = s.active.size
        val safeEventTime = maxOf(eventTime, s.downTime)
        val props = Array(count) { i ->
            MotionEvent.PointerProperties().apply {
                id = s.active[i].id
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(count) { i ->
            val p = s.active[i]
            MotionEvent.PointerCoords().apply {
                x = p.x
                y = p.y
                pressure = if (p.id == releasingId) 0f else 1f
                size = 0.12f
                touchMajor = 18f
                touchMinor = 18f
            }
        }
        return MotionEvent.obtain(
            s.downTime,
            safeEventTime,
            action,
            count,
            props,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0,
        )
    }

    private fun dispatchDirectEv(displayId: Int, ev: MotionEvent) {
        try {
            injectInput(ev, displayId, waitForResult = false)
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
        if (!ownDisplay(displayId)) return
        val s = directTouchSessions.computeIfAbsent(displayId) { DirectTouchSession(it) }
        val tx = floatArrayOf(p0x.coerceAtLeast(1).toFloat(), p1x.coerceAtLeast(1).toFloat(), p2x.coerceAtLeast(1).toFloat())
        val ty = floatArrayOf(p0y.coerceAtLeast(1).toFloat(), p1y.coerceAtLeast(1).toFloat(), p2y.coerceAtLeast(1).toFloat())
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
                if (want && s.active.none { it.id == id }) {
                    s.active += DirectTouchSession.Ptr(id, tx[id], ty[id], now)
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

            // 3. Update active pointer coordinates & emit ONE unified phase-locked ACTION_MOVE
            if (s.active.isNotEmpty()) {
                for (p in s.active) {
                    if (p.id in 0..2) {
                        p.x = tx[p.id]
                        p.y = ty[p.id]
                    }
                }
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
        if (!ownDisplay(displayId)) return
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
        if (!ownDisplay(displayId)) return ""
        runCatching {
            val topTask = tasksOnDisplay(displayId).firstOrNull() ?: return@runCatching null
            val top = taskInfoClass.getField("topActivity").get(topTask) as? ComponentName
            val base = taskInfoClass.getField("baseActivity").get(topTask) as? ComponentName
            top?.packageName ?: base?.packageName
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
        // Restore any Sol-muted PLAY_AUDIO on this display BEFORE moving the app back to Display 0!
        restoreMutedAudioForDisplay(displayId)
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
            lastTopPkgByDisplay.remove(displayId)
            lastDumpsysAtByDisplay.remove(displayId)
        }
        return moved
    }

    override fun ping(): Boolean = true

    override fun identity(): IntArray = intArrayOf(Process.myUid(), Process.myPid())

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
            val (code, out) = sh("dumpsys", "window", "windows")
            if (code != 0 || out.isBlank()) return "OK:0"
            val isSecure = SolVirtualDisplay.hasExplicitSecureFlagForDisplay(out, id)
            return if (isSecure) "OK:1" else "OK:0"
        }
        // Contracted zero-fork health probe: returns exact "ALIVE:<w>:<h>:<rot>:<state>:<topPkg>" or "DEAD".
        if (clean.startsWith(INTERNAL_DISPLAY_HEALTH_CMD_PREFIX)) {
            val id = clean.removePrefix(INTERNAL_DISPLAY_HEALTH_CMD_PREFIX).trim().toIntOrNull()
                ?: return "DEAD"
            val owned = ownDisplay(id)
            val dmDisp = runCatching { displayManager.getDisplay(id) }.getOrNull()
            val valid = owned && dmDisp != null && dmDisp.isValid
            if (!valid) {
                if (owned) cleanupDisplayStateOnly(id)
                return "DEAD"
            }
            val spec = displaySpecsByDisplay[id]
            val rot = getDisplayRotation(id)
            val sideways = rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270
            val baseW = spec?.first ?: 0
            val baseH = spec?.second ?: 0
            val logicalW = if (sideways) baseH else baseW
            val logicalH = if (sideways) baseW else baseH
            val state = dmDisp?.state ?: Display.STATE_OFF
            val topPkg = lastTopPkgByDisplay[id].orEmpty().ifBlank {
                runCatching { topPackageOnDisplay(id) }.getOrDefault("")
            }
            return "ALIVE:$logicalW:$logicalH:$rot:$state:$topPkg"
        }
        if (clean.startsWith(INTERNAL_DISPLAY_HEALTH_DETAIL_CMD_PREFIX)) {
            val id = clean.removePrefix(INTERNAL_DISPLAY_HEALTH_DETAIL_CMD_PREFIX).trim().toIntOrNull()
                ?: return "ERR:1:invalid_display"
            val owned = ownDisplay(id)
            val dmDisp = runCatching { displayManager.getDisplay(id) }.getOrNull()
            val vdSurfValid = synchronized(displays) { runCatching { displays[id]?.surface?.isValid == true }.getOrDefault(false) }
            val valid = owned && dmDisp != null && dmDisp.isValid
            if (owned && !valid) {
                cleanupDisplayStateOnly(id)
            }
            val state = dmDisp?.state ?: Display.STATE_OFF
            val group = displayGroupByDisplay[id] ?: DEFAULT_DISPLAY_GROUP
            val paused = if (displayPausedBySystem[id] == true) 1 else 0
            val pkg = if (valid) lastTopPkgByDisplay[id].orEmpty() else ""
            return "OK:alive=${if (valid) 1 else 0};state=$state;group=$group;paused=$paused;surf=${if (vdSurfValid) 1 else 0};pkg=$pkg"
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
        if (clean.startsWith(INTERNAL_AUDIO_MUTE_CMD_PREFIX)) {
            val parts = clean.removePrefix(INTERNAL_AUDIO_MUTE_CMD_PREFIX).split(':')
            val id = parts.getOrNull(0)?.toIntOrNull() ?: return "ERR:1:bad_display"
            val pkg = parts.getOrNull(1).orEmpty().trim()
            val ok = setPackageAudioMutedInternal(id, pkg, muted = true)
            return if (ok) "OK:1" else "ERR:1:audio_mute_failed"
        }
        if (clean.startsWith(INTERNAL_AUDIO_UNMUTE_CMD_PREFIX)) {
            val parts = clean.removePrefix(INTERNAL_AUDIO_UNMUTE_CMD_PREFIX).split(':')
            val id = parts.getOrNull(0)?.toIntOrNull() ?: return "ERR:1:bad_display"
            val pkg = parts.getOrNull(1).orEmpty().trim()
            val ok = setPackageAudioMutedInternal(id, pkg, muted = false)
            return if (ok) "OK:1" else "ERR:1:audio_unmute_failed"
        }
        if (clean == INTERNAL_AUDIO_RESTORE_ALL_CMD) {
            restoreAllMutedAudio()
            return "OK:1"
        }
        if (clean.startsWith(INTERNAL_DISPLAY_REHOME_BOUNCE_CMD_PREFIX)) {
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
            val ok = restoreDisplay0TopFocusNow(settleMs = 0L)
            return if (ok) "OK:1" else "OK:0"
        }
        if (clean.startsWith(INTERNAL_DISPLAY_FOCUSED_INPUT_CMD_PREFIX)) {
            val id = clean.removePrefix(INTERNAL_DISPLAY_FOCUSED_INPUT_CMD_PREFIX).trim().toIntOrNull()
                ?: return "ERR:1:invalid_display"
            if (!ownDisplay(id)) return "OK:0"
            val focused = runCatching { shellUiTree.readFocusedInputText(id) != null }.getOrDefault(false)
            return if (focused) "OK:1" else "OK:0"
        }
        val (code, out) = sh("/system/bin/sh", "-c", clean)
        val trimmed = out.trim().take(2_000)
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
        shellUiTree.dumpUiTreeTsv(displayId, width, height)

    override fun isUiAutomationReady(): Boolean = shellUiTree.isReady()

    override fun readFocusedInputText(displayId: Int): String? =
        shellUiTree.readFocusedInputText(displayId)

    override fun performNodeAction(displayId: Int, query: String?, actionType: Int, textArg: String?): Int =
        shellUiTree.performNodeAction(displayId, query, actionType, textArg)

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
        val topTask = tasksOnDisplay(Display.DEFAULT_DISPLAY).firstOrNull() ?: return@runCatching null
        val topAct = runCatching { taskInfoClass.getField("topActivity").get(topTask) as? ComponentName }.getOrNull()
        val baseAct = runCatching { taskInfoClass.getField("baseActivity").get(topTask) as? ComponentName }.getOrNull()
        (topAct?.packageName ?: baseAct?.packageName)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    @SuppressLint("PrivateApi")
    private fun startActivityAsShell(
        displayId: Int,
        intent: Intent,
        explicitTargetPkg: String? = null,
    ): Boolean {
        val tm = taskManager ?: return false
        val (d0TaskId, d0ImeVisible) = captureLegacyDisplay0FocusGuard()
        val d0FgPkg = foregroundPackageOnDisplay0()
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
            val targetPkgHint = explicitTargetPkg?.takeIf { it.isNotBlank() } ?: resolveTargetPackageForIntent(intent)
            val existingTasks = tasksOnDisplay(displayId)
            val hasOtherTaskOnVd = existingTasks.any { t ->
                val topAct = runCatching { taskInfoClass.getField("topActivity").get(t) as? ComponentName }.getOrNull()
                targetPkgHint != null && topAct != null && !topAct.packageName.equals(targetPkgHint, ignoreCase = true)
            }
            if (shouldUseAvoidMoveToFrontOnLegacy(Build.VERSION.SDK_INT, hasOtherTaskOnVd, d0ImeVisible)) {
                runCatching {
                    optsObj.javaClass.getMethod("setAvoidMoveToFront").invoke(optsObj)
                }
            }
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION)
        if (isHyperOsShellDevice() || isHarmonyOsShellDevice()) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        }
        val options = optsObj.toBundle()
        val launched = runCatching {
            val methods = tm.javaClass.methods.filter { it.name == "startActivityAsUser" }
            val method12 = methods.firstOrNull { it.parameterTypes.size == 12 }
            val method11 = methods.firstOrNull { it.parameterTypes.size == 11 }
            val res = when {
                // API 30+ (12 args, includes callingFeatureId = null)
                method12 != null -> method12.invoke(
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
                method11 != null -> method11.invoke(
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
        // Universal Android 10–17 Display-Pin Enforcement & IME policy persistence:
        // Re-assert DISPLAY_IME_POLICY_HIDE (OEMs can reset it on launch) and relocate any task
        // that Android / OEM ActivityTaskManager reused on Display 0 back onto our VirtualDisplay,
        // returning true ONLY when a fresh target-display foreground match is confirmed!
        if (launched) {
            setIsolatedHideImePolicy(displayId, retryForDisplayReady = false)
            val targetPkg = explicitTargetPkg?.takeIf { it.isNotBlank() }
                ?: resolveTargetPackageForIntent(intent)
            val verifiedOnDisplay = if (!targetPkg.isNullOrBlank()) {
                enforceTaskPinnedToDisplay(displayId, targetPkg, d0ForegroundPkg = d0FgPkg)
            } else {
                verifyAnyFreshTaskOnDisplay(displayId)
            }
            restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, d0ImeVisible, settleMs = 45L)
            return verifiedOnDisplay
        }
        return false
    }

    @SuppressLint("PrivateApi")
    private fun isPackageActiveOnDisplay(displayId: Int, targetPkg: String): Boolean =
        tasksOnDisplay(displayId).any { t ->
            val topAct = runCatching { taskInfoClass.getField("topActivity").get(t) as? ComponentName }.getOrNull()
            val baseAct = runCatching { taskInfoClass.getField("baseActivity").get(t) as? ComponentName }.getOrNull()
            topAct?.packageName.equals(targetPkg, ignoreCase = true) ||
                baseAct?.packageName.equals(targetPkg, ignoreCase = true)
        }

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
                val topTask = tasksOnDisplay(displayId).firstOrNull() ?: return@runCatching null
                val top = taskInfoClass.getField("topActivity").get(topTask) as? ComponentName
                val base = taskInfoClass.getField("baseActivity").get(topTask) as? ComponentName
                top?.packageName ?: base?.packageName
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

    private fun isDisplay0ImeVisibleIfLegacy(): Boolean =
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU) {
            runCatching { shellUiTree.isImeVisibleOnDisplay(Display.DEFAULT_DISPLAY) }.getOrDefault(false)
        } else {
            false
        }

    private fun captureLegacyDisplay0FocusGuard(): Pair<Int?, Boolean> {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.TIRAMISU) return null to false
        val imeVisible = isDisplay0ImeVisibleIfLegacy()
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
        if (!shouldRestoreDisplay0TopFocusOnOwnFocusDisplay(Build.VERSION.SDK_INT, displayId, flags)) return
        restoreDisplay0TopFocusNow(settleMs = settleMs)
    }

    @SuppressLint("PrivateApi")
    private fun restoreDisplay0TopFocusNow(settleMs: Long = 0L): Boolean {
        val tm = taskManager ?: return false
        val d0Tid = topTaskId(Display.DEFAULT_DISPLAY)?.takeIf { it > 0 } ?: return false
        return synchronized(legacyFocusSnapLock) {
            fun snapOnce(): Boolean {
                val liveTid = topTaskId(Display.DEFAULT_DISPLAY)?.takeIf { it > 0 } ?: d0Tid
                val restored = cachedSetFocusedRootTaskMethod?.let { m ->
                    runCatching {
                        m.invoke(tm, liveTid)
                        true
                    }.getOrDefault(false)
                } == true
                if (restored) return true
                return cachedSetFocusedTaskMethod?.let { m ->
                    runCatching {
                        m.invoke(tm, liveTid)
                        true
                    }.getOrDefault(false)
                } == true
            }
            val ok = snapOnce()
            if (settleMs > 0L) {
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
                if (attempt > 0) SystemClock.sleep(35L)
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

    /** Holds a global CPU PARTIAL_WAKE_LOCK inside uid=2000 while ANY VirtualDisplay exists so Doze never suspends games or awakeScheduler! */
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
        val isEmpty = synchronized(displays) { displays.isEmpty() }
        if (!isEmpty) return
        synchronized(shellPartialWakeLockLock) {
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
            acquirePerDisplayAwakeWakeLock(displayId, wakeIfAsleep = isAsleep || wakeIfAsleep)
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
            0L,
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
        if (!isSystemDisplayValid(toDisplayId)) return false
        val tm = taskManager
        val cleanHint = pkgHint.trim()
        val taskIdsToMove = LinkedHashSet<Int>()
        if (fromDisplayId > Display.DEFAULT_DISPLAY) {
            val fromTasks = runCatching { tasksOnDisplay(fromDisplayId) }.getOrDefault(emptyList())
            // Move bottom-to-top so stack z-order is preserved on toDisplayId.
            for (t in fromTasks.asReversed()) {
                val tid = runCatching { taskInfoClass.getField("taskId").getInt(t) }
                    .getOrElse { runCatching { taskInfoClass.getField("id").getInt(t) }.getOrDefault(-1) }
                if (tid > 0) taskIdsToMove += tid
            }
        }
        if (taskIdsToMove.isEmpty() && cleanHint.isNotBlank() && tm != null) {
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
                // Transfer any crash-proof audio mute ledger entries to the replacement display.
                mutedPkgsByDisplay.remove(fromDisplayId)?.let { movedPkgs ->
                    mutedPkgsByDisplay.computeIfAbsent(toDisplayId) { ConcurrentHashMap.newKeySet() }.addAll(movedPkgs)
                }
                invalidateTopPackageCache(fromDisplayId)
                invalidateTopPackageCache(toDisplayId)
                Log.i(TAG, "Stage-3 evacuated ${taskIdsToMove.size} task(s) ($cleanHint) d=$fromDisplayId -> d=$toDisplayId")
                return true
            }
        }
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

    /** Crash-proof uid=2000 PLAY_AUDIO AppOps ledger: every muted pkg is guaranteed restored on display teardown or app death! */
    private fun setPackageAudioMutedInternal(displayId: Int, rawPkg: String, muted: Boolean): Boolean {
        val pkg = rawPkg.trim()
        if (pkg.isEmpty() || !SAFE_SHELL_PKG_REGEX.matches(pkg)) return false
        val mode = if (muted) "ignore" else "allow"
        if (!muted) {
            mutedPkgsByDisplay[displayId]?.remove(pkg)
            // Keep muted only if ANOTHER active VirtualDisplay still explicitly has this pkg muted.
            val stillMutedElsewhere = mutedPkgsByDisplay.any { (d, set) -> d != displayId && pkg in set }
            if (stillMutedElsewhere) return true
        }
        val ok = exec("appops", "set", "--user", "$myUser", pkg, "PLAY_AUDIO", mode) == 0 ||
            exec("appops", "set", pkg, "PLAY_AUDIO", mode) == 0
        if (ok && muted) {
            mutedPkgsByDisplay.computeIfAbsent(displayId) { ConcurrentHashMap.newKeySet() }.add(pkg)
        }
        return ok
    }

    private fun restoreMutedAudioForDisplay(displayId: Int) {
        val pkgs = mutedPkgsByDisplay.remove(displayId) ?: return
        for (pkg in pkgs) {
            val stillMutedElsewhere = mutedPkgsByDisplay.any { (d, set) -> d != displayId && pkg in set }
            if (!stillMutedElsewhere) {
                runCatching {
                    if (exec("appops", "set", "--user", "$myUser", pkg, "PLAY_AUDIO", "allow") != 0) {
                        exec("appops", "set", pkg, "PLAY_AUDIO", "allow")
                    }
                }
            }
        }
    }

    private fun restoreAllMutedAudio() {
        val allPkgs = LinkedHashSet<String>()
        val keys = mutedPkgsByDisplay.keys.toList()
        for (k in keys) {
            mutedPkgsByDisplay.remove(k)?.let(allPkgs::addAll)
        }
        for (pkg in allPkgs) {
            runCatching {
                if (exec("appops", "set", "--user", "$myUser", pkg, "PLAY_AUDIO", "allow") != 0) {
                    exec("appops", "set", pkg, "PLAY_AUDIO", "allow")
                }
            }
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

    @SuppressLint("PrivateApi")
    private fun injectInput(event: InputEvent, displayId: Int, waitForResult: Boolean): Boolean = runCatching {
        cachedSetDisplayIdMethod.invoke(event, displayId)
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
    private fun clearPrimaryClipViaDirectBinder(): Boolean = runCatching {
        val iClipboard = getIClipboardService() ?: return@runCatching false
        val methods = iClipboard.javaClass.methods.filter { it.name == "clearPrimaryClip" }
        val pkg = SolShellContext.SHELL_PACKAGE
        for (m in methods.sortedByDescending { it.parameterCount }) {
            val args: Array<Any?> = when (m.parameterCount) {
                4 -> arrayOf(pkg, null, myUser, 0)
                3 -> arrayOf(pkg, null, myUser)
                2 -> arrayOf(pkg, myUser)
                1 -> arrayOf(pkg)
                else -> continue
            }
            if (runCatching { m.invoke(iClipboard, *args); true }.getOrDefault(false)) {
                return@runCatching true
            }
        }
        false
    }.getOrDefault(false)

    @SuppressLint("PrivateApi")
    private fun setClipboardViaDirectBinder(text: String): Boolean {
        val clip = ClipData.newPlainText(SOL_CLIP_LABEL, text).apply {
            description.extras = PersistableBundle().apply {
                putBoolean(EXTRA_SUPPRESS_CLIPBOARD_OVERLAY, true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    putBoolean(EXTRA_IS_SENSITIVE, true)
                }
            }
        }
        return setPrimaryClipViaDirectBinder(clip)
    }

    private fun setClipboardViaCachedManager(text: String): Boolean {
        val cm = cachedClipboardManager ?: return false
        return runCatching {
            val clip = ClipData.newPlainText(SOL_CLIP_LABEL, text)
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

    @SuppressLint("PrivateApi")
    private fun injectUnicodeViaClipboard(displayId: Int, text: String): Boolean = synchronized(clipLock) {
        val cm = cachedClipboardManager
        val savedClip = runCatching { cm?.primaryClip }.getOrNull() ?: getPrimaryClipViaDirectBinder()
        val preReadback = if (shellUiTree.isReady()) {
            runCatching { shellUiTree.readFocusedInputText(displayId) }.getOrNull()
        } else {
            null
        }
        // Prefer direct uid=2000 IClipboard Binder FIRST (works on Android 10–17 with IS_SENSITIVE=true!).
        val effectiveSet = setClipboardViaDirectBinder(text) || setClipboardViaCachedManager(text)
        if (!effectiveSet) return false

        // Allow Android 13–17 ClipboardService Binder commit to settle before injecting paste.
        SystemClock.sleep(CLIPBOARD_PRE_PASTE_SETTLE_MS)
        val targetUid = topTaskUid(displayId)
        val keyPasteOk = injectKey(displayId, KeyEvent.KEYCODE_PASTE)
        var confirmedUnchanged = false
        if (keyPasteOk && preReadback != null && shellUiTree.isReady()) {
            SystemClock.sleep(35L)
            val after = runCatching { shellUiTree.readFocusedInputText(displayId) }.getOrNull()
            if (after != null && after == preReadback) {
                confirmedUnchanged = true
            }
        }
        // Only fall back to Ctrl+V if KEYCODE_PASTE injection returned false OR reliable UI-tree
        // readback confirms the field text did NOT change (never fire both blindly on null readback!).
        val ctrlVOk = if (!keyPasteOk || confirmedUnchanged) {
            injectCtrlShortcut(displayId, KeyEvent.KEYCODE_V, targetUid)
        } else {
            false
        }
        val pasted = keyPasteOk || ctrlVOk
        // Give heavy WebView / Flutter / WeChat editors enough time to read ClipboardService.getPrimaryClip()
        // before restoring the user's original clipboard!
        SystemClock.sleep(CLIPBOARD_POST_PASTE_HOLD_MS)
        val currentLabel = runCatching { cm?.primaryClip?.description?.label?.toString() }.getOrNull()
            ?: getPrimaryClipViaDirectBinder()?.description?.label?.toString()
        if (currentLabel == SOL_CLIP_LABEL || (currentLabel == null && cm == null)) {
            val restoredViaCm = if (cm != null) {
                runCatching {
                    if (savedClip != null) cm.setPrimaryClip(savedClip) else cm.clearPrimaryClip()
                    true
                }.getOrDefault(false)
            } else {
                false
            }
            if (!restoredViaCm) {
                if (savedClip != null) {
                    setPrimaryClipViaDirectBinder(savedClip)
                } else {
                    clearPrimaryClipViaDirectBinder()
                }
            }
        }
        pasted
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

    @SuppressLint("PrivateApi")
    private fun tasksOnDisplay(displayId: Int): List<Any> {
        val tm = taskManager ?: return emptyList()
        val methods = tm.javaClass.methods.filter { it.name == "getTasks" }
        val fourArg = methods.firstOrNull { it.parameterTypes.size == 4 }
        if (fourArg != null) {
            val list = runCatching {
                @Suppress("UNCHECKED_CAST")
                fourArg.invoke(tm, 32, false, false, displayId) as? List<Any>
            }.getOrNull()
            if (list != null) return list
        }
        val fallback = methods.minByOrNull { it.parameterTypes.size } ?: return emptyList()
        val all = runCatching {
            val args = when (fallback.parameterTypes.size) {
                1 -> arrayOf<Any>(50)
                2 -> arrayOf<Any>(50, false)
                else -> arrayOf<Any>(50, false, false)
            }
            @Suppress("UNCHECKED_CAST")
            fallback.invoke(tm, *args) as? List<Any>
        }.getOrNull().orEmpty()
        val displayField = runCatching { taskInfoClass.getField("displayId") }.getOrNull() ?: return emptyList()
        return all.filter { runCatching { displayField.getInt(it) == displayId }.getOrDefault(false) }
    }

    private fun topTaskId(displayId: Int): Int? = runCatching {
        val top = tasksOnDisplay(displayId).firstOrNull() ?: return@runCatching null
        taskInfoClass.getField("taskId").getInt(top)
    }.getOrNull()

    @SuppressLint("DiscouragedPrivateApi")
    private fun topTaskUid(displayId: Int): Int? {
        if (Build.VERSION.SDK_INT < 33) return null
        return runCatching {
            val top = tasksOnDisplay(displayId).firstOrNull() ?: return@runCatching null
            val cn = taskInfoClass.getField("topActivity").get(top) as? ComponentName ?: return@runCatching null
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
        private const val TAP_DURATION_MS = 28L
        private const val TAP_MID_MOVE_DELAY_MS = 14L
        private const val TAP_RELEASE_DELAY_MS = TAP_DURATION_MS - TAP_MID_MOVE_DELAY_MS
        private const val MAX_STROKE_POINTS = 1_024
        private const val MAX_STROKE_MS = 10_000L
        private const val CMD_TIMEOUT_SEC = 4L
        private const val KEEP_AWAKE_PERIOD_MS = 4_000L
        private const val USER_ACTIVITY_EVENT_OTHER = 0
        private const val USER_ACTIVITY_FLAG_NO_CHANGE_LIGHTS = 1
        private const val WAKE_REASON_APPLICATION = 2
        private const val DEFAULT_DISPLAY_GROUP = 0
        private const val WINDOWING_MODE_FULLSCREEN = 1
        internal const val DISPLAY_IME_POLICY_HIDE = 2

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
        internal const val INTERNAL_AUDIO_MUTE_CMD_PREFIX = "__sol_audio_mute__:"
        internal const val INTERNAL_AUDIO_UNMUTE_CMD_PREFIX = "__sol_audio_unmute__:"
        internal const val INTERNAL_AUDIO_RESTORE_ALL_CMD = "__sol_audio_restore_all__"
        internal const val INTERNAL_DISPLAY_REHOME_BOUNCE_CMD_PREFIX = "__sol_display_rehome_bounce__:"
        internal const val INTERNAL_SELF_OTA_INSTALL_CMD_PREFIX = "__sol_self_ota_install__:"
        internal const val INTERNAL_FOCUS_DISPLAY0_CMD = "__sol_focus_display0__"
        internal const val INTERNAL_DISPLAY_FOCUSED_INPUT_CMD_PREFIX = "__sol_display_focused_input__:"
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

        /**
         * Pure parser for `dumpsys activity activities` across Android 11–16 & all OEM ROMs
         * (`topResumedActivity=`, `mResumedActivity:`, `ResumedActivity:`).
         * Returns `(foundDisplaySection, topPackageOrNull)`.
         */
        internal fun parseTopPackageFromDumpsys(output: String, displayId: Int): Pair<Boolean, String?> {
            var foundSection = false
            var onTargetDisplay = false
            val headerPrefixSpace = "Display #$displayId "
            val headerPrefixColon = "Display #$displayId:"
            val headerSuffix = "Display #$displayId"
            for (line in output.lineSequence()) {
                if (line.contains("Display #")) {
                    val trimmed = line.trimEnd()
                    onTargetDisplay = line.contains(headerPrefixSpace) ||
                        line.contains(headerPrefixColon) ||
                        trimmed.endsWith(headerSuffix)
                    if (onTargetDisplay) foundSection = true
                    continue
                }
                if (onTargetDisplay && (
                        line.contains("topResumedActivity=") ||
                            line.contains("mResumedActivity:") ||
                            line.contains("ResumedActivity:") ||
                            line.contains("Resumed:")
                    )
                ) {
                    val m = DUMPSYS_COMPONENT_REGEX.find(line)
                    if (m != null) return true to m.groupValues[1]
                }
            }
            return foundSection to null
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
                    FLAG_ROTATES_WITH_CONTENT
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
