/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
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
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.PersistableBundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import java.io.File
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Clean-slate Android 16 Background Virtual Display Shell Service running inside `app_process` (`uid 2000`).
 *
 * Capabilities:
 * - Creates isolated `"sol-next-bg"` VirtualDisplays with full Android 16 trusted/own-focus/no-steal flags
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
    private val liveTouchSessions = ConcurrentHashMap<Int, LiveTouchSession>()
    private val directTouchSessions = ConcurrentHashMap<Int, DirectTouchSession>()
    private val lastTopPkgByDisplay = ConcurrentHashMap<Int, String>()
    private val lastDumpsysAtByDisplay = ConcurrentHashMap<Int, Long>()
    private val awakeTasks = ConcurrentHashMap<Int, ScheduledFuture<*>>()
    private val awakeScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "sol-next-bg-awake").apply { isDaemon = true }
    }
    private val clipLock = Any()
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
    private val powerUserActivity: Pair<Any, Method>? by lazy {
        runCatching {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "power") as IBinder
            val power = Class.forName("android.os.IPowerManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)!!
            val method = power.javaClass.methods.firstOrNull { m ->
                m.name == "userActivity" &&
                    m.parameterTypes.size == 4 &&
                    m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    m.parameterTypes[1] == Long::class.javaPrimitiveType &&
                    m.parameterTypes[2] == Int::class.javaPrimitiveType &&
                    m.parameterTypes[3] == Int::class.javaPrimitiveType
            } ?: return@runCatching null
            power to method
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
        // 5-Tier Progressive Flag Ladder across Android 11–16 (HyperOS, HarmonyOS, ColorOS, OriginOS, OneUI, Pixel/AOSP):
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
        val nativeRefreshHz = readNativeRefreshRateHz()
        val vd = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val cfg = android.hardware.display.VirtualDisplayConfig.Builder(VIRTUAL_DISPLAY_NAME, width, height, dpi)
                    .setSurface(surface)
                    .setFlags(flags)
                    .apply {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && nativeRefreshHz in 30f..240f) {
                            runCatching { setRequestedRefreshRate(nativeRefreshHz) }
                        }
                    }
                    .build()
                displayManager.createVirtualDisplay(cfg)
            }.getOrNull() ?: displayManager.createVirtualDisplay(VIRTUAL_DISPLAY_NAME, width, height, dpi, surface, flags)
        } else {
            displayManager.createVirtualDisplay(VIRTUAL_DISPLAY_NAME, width, height, dpi, surface, flags)
        } ?: return -1
        val displayId = vd.display.displayId
        synchronized(displays) {
            displays[displayId] = vd
        }
        setFullscreenWindowingMode(displayId)
        setIsolatedHideImePolicy(displayId, retryForDisplayReady = true)
        // Always keep EVERY owned VirtualDisplay awake across all Android 11–16 ROMs & flag tiers
        // so background tasks & live previews never go black due to virtual display sleep!
        startKeepAwake(displayId)
        Log.i(TAG, "Created VirtualDisplay id=$displayId (${width}x${height}@${dpi}dpi/${nativeRefreshHz.toInt()}Hz, tier=$tier)")
        return displayId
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

    override fun destroyDisplay(displayId: Int) {
        stopLiveTouch(displayId)
        releaseTouchFrame(displayId)
        stopKeepAwake(displayId)
        lastTopPkgByDisplay.remove(displayId)
        lastDumpsysAtByDisplay.remove(displayId)
        val vd = synchronized(displays) { displays.remove(displayId) }
        runCatching { vd?.release() }
    }

    override fun replaceDisplaySurface(displayId: Int, surface: Surface): Boolean = synchronized(displays) {
        val display = displays[displayId] ?: return@synchronized false
        if (!surface.isValid) return@synchronized false
        val previous = display.surface
        if (previous === surface) return@synchronized true
        try {
            display.surface = surface
        } catch (_: RuntimeException) {
            return@synchronized false
        }
        if (previous != null && previous !== surface) {
            runCatching { previous.release() }
        }
        true
    }

    override fun destroyAll() {
        liveTouchSessions.keys.toList().forEach(::stopLiveTouch)
        directTouchSessions.keys.toList().forEach(::releaseTouchFrame)
        runCatching { callAudio.stopAll() }
        runCatching { shellUiTree.destroy() }
        awakeTasks.keys.toList().forEach(::stopKeepAwake)
        lastTopPkgByDisplay.clear()
        lastDumpsysAtByDisplay.clear()
        val all = synchronized(displays) {
            displays.values.toList().also { displays.clear() }
        }
        all.forEach { runCatching { it.release() } }
    }

    override fun startAppOnDisplay(displayId: Int, packageName: String): Boolean {
        if (!ownDisplay(displayId) || packageName.isBlank()) return false
        val pkg = packageName.trim()
        invalidateTopPackageCache(displayId)
        val intent = runCatching {
            context.packageManager.getLaunchIntentForPackage(pkg)
        }.getOrNull() ?: resolveLauncherIntentFallback(pkg)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (startActivityAsShell(displayId, intent, explicitTargetPkg = pkg)) return true
            val comp = intent.component?.flattenToShortString()
            if (!comp.isNullOrBlank()) {
                val ok = exec("am", "start", "--user", "$myUser", "--display", "$displayId", "-n", comp) == 0
                if (ok) {
                    setIsolatedHideImePolicy(displayId, allowShellFallback = false)
                    enforceTaskPinnedToDisplay(displayId, pkg)
                }
                return ok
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
                if (startActivityAsShell(displayId, compIntent, explicitTargetPkg = pkg)) return true
            }
            val ok = exec("am", "start", "--user", "$myUser", "--display", "$displayId", "-n", resolved) == 0
            if (ok) {
                setIsolatedHideImePolicy(displayId, allowShellFallback = false)
                enforceTaskPinnedToDisplay(displayId, pkg)
            }
            return ok
        }
        val ok = exec(
            "am", "start", "--user", "$myUser", "--display", "$displayId",
            "-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER, "-p", pkg,
        ) == 0
        if (ok) {
            setIsolatedHideImePolicy(displayId, allowShellFallback = false)
            enforceTaskPinnedToDisplay(displayId, pkg)
        }
        return ok
    }

    override fun startComponentOnDisplay(displayId: Int, component: String): Boolean {
        if (!ownDisplay(displayId) || component.isBlank()) return false
        val cn = ComponentName.unflattenFromString(component.trim()) ?: return false
        invalidateTopPackageCache(displayId)
        val intent = Intent().setComponent(cn).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (startActivityAsShell(displayId, intent, explicitTargetPkg = cn.packageName)) return true
        val ok = exec("am", "start", "--user", "$myUser", "--display", "$displayId", "-n", cn.flattenToShortString()) == 0
        if (ok) {
            setIsolatedHideImePolicy(displayId, allowShellFallback = false)
            enforceTaskPinnedToDisplay(displayId, cn.packageName)
        }
        return ok
    }

    override fun startUriOnDisplay(displayId: Int, action: String?, uri: String?): Boolean {
        return startIntentOnDisplay(displayId, action, uri, null)
    }

    override fun startIntentOnDisplay(displayId: Int, action: String?, uri: String?, extras: Bundle?): Boolean {
        if (!ownDisplay(displayId)) return false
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
        val ok = exec(*args.toTypedArray()) == 0
        if (ok) {
            setIsolatedHideImePolicy(displayId, allowShellFallback = false)
            if (!resolvedPkg.isNullOrBlank()) {
                enforceTaskPinnedToDisplay(displayId, resolvedPkg)
            }
        }
        return ok
    }

    override fun injectTap(displayId: Int, x: Int, y: Int): Boolean {
        if (!ownDisplay(displayId)) return false
        val d0TaskId = captureDefaultDisplayTaskIdIfLegacy()
        val now = SystemClock.uptimeMillis()
        fun fingerEvent(eventTime: Long, action: Int): MotionEvent {
            val props = MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
            val coords = MotionEvent.PointerCoords().apply {
                this.x = x.toFloat()
                this.y = y.toFloat()
                pressure = if (action == MotionEvent.ACTION_UP) 0f else 1f
                size = 0.12f
                touchMajor = 18f
                touchMinor = 18f
            }
            return MotionEvent.obtain(
                now,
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
        val down = fingerEvent(now, MotionEvent.ACTION_DOWN)
        val up = fingerEvent(now + TAP_DURATION_MS, MotionEvent.ACTION_UP)
        val ok = try {
            sendInputPair(
                down = { injectInput(down, displayId, waitForResult = true) },
                up = {
                    SystemClock.sleep(TAP_DURATION_MS)
                    injectInput(up, displayId, waitForResult = true)
                },
                fallback = { exec("input", "-d", "$displayId", "tap", "$x", "$y") == 0 },
            )
        } finally {
            down.recycle()
            up.recycle()
        }
        if (ok) {
            restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, settleMs = 10L)
        }
        return ok
    }

    override fun injectStroke(displayId: Int, xs: IntArray, ys: IntArray, times: LongArray): Boolean {
        if (!ownDisplay(displayId)) return false
        val d0TaskId = captureDefaultDisplayTaskIdIfLegacy()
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
            return exec(
                "input", "-d", "$displayId", "swipe",
                "${xs.first()}", "${ys.first()}", "${xs.last()}", "${ys.last()}",
                "${times.last().coerceIn(80L, 4_000L)}",
            ) == 0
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
            restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, settleMs = 10L)
        }
        return ok
    }

    override fun injectKey(displayId: Int, keyCode: Int): Boolean {
        if (!ownDisplay(displayId)) return false
        if (keyCode in BLOCKED_KEYCODES) return false
        val d0TaskId = captureDefaultDisplayTaskIdIfLegacy()
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0, VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val up = KeyEvent(now, now + 12L, KeyEvent.ACTION_UP, keyCode, 0, 0, VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val targetUid = topTaskUid(displayId)
        val ok = if (targetUid != null) {
            sendInputPair(
                down = { injectInputToUid(down, displayId, targetUid) },
                up = { injectInputToUid(up, displayId, targetUid) },
                fallback = {
                    sendInputPair(
                        down = { injectInput(down, displayId, waitForResult = true) },
                        up = { injectInput(up, displayId, waitForResult = true) },
                        fallback = { exec("input", "-d", "$displayId", "keyevent", "$keyCode") == 0 },
                    )
                },
            )
        } else {
            sendInputPair(
                down = { injectInput(down, displayId, waitForResult = true) },
                up = { injectInput(up, displayId, waitForResult = true) },
                fallback = { exec("input", "-d", "$displayId", "keyevent", "$keyCode") == 0 },
            )
        }
        if (ok && (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_HOME)) {
            invalidateTopPackageCache(displayId)
        }
        if (ok) {
            restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, settleMs = 10L)
        }
        return ok
    }

    override fun injectText(displayId: Int, text: String): Boolean {
        if (!ownDisplay(displayId) || text.isEmpty()) return false
        val d0TaskId = captureDefaultDisplayTaskIdIfLegacy()
        // Fast path: short printable ASCII (<= 14 chars) via KeyCharacterMap; longer ASCII & Unicode go straight to instant clipboard paste!
        val isPureSimpleAscii = text.length <= 14 && text.all { it.code in 0x20..0x7E }
        if (isPureSimpleAscii) {
            if (injectAsciiKeyEvents(displayId, text)) {
                restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, settleMs = 12L)
                return true
            }
            if (SAFE_INPUT_TEXT_REGEX.matches(text)) {
                val escaped = text.replace(" ", "%s")
                if (exec("input", "-d", "$displayId", "text", escaped) == 0) {
                    restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, settleMs = 12L)
                    return true
                }
            }
        }
        // Fast Unicode / long-text path: silent clipboard write + Ctrl+V / PASTE on target display, then restore clipboard
        val ok = injectUnicodeViaClipboard(displayId, text)
        if (ok) {
            restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, settleMs = 12L)
        }
        return ok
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
        val dur = durationMs.coerceIn(140L, 2_500L)
        val steps = (dur / 16L).toInt().coerceIn(8, 36)
        val s0 = startHalfSpanPx.coerceIn(24, 900).toFloat()
        val s1 = endHalfSpanPx.coerceIn(24, 900).toFloat()
        val downTime = SystemClock.uptimeMillis()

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
            val tPtrDown = downTime + 12L
            SystemClock.sleep(12L)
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
                sendEv(makeTwoFingerEvent(SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, 2, span), wait = false)
            }
            SystemClock.sleep(24L)
            val tPtrUp = SystemClock.uptimeMillis()
            val ptrUpAction = MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            sendEv(makeTwoFingerEvent(tPtrUp, ptrUpAction, 2, s1, p1Up = true), wait = true)
            SystemClock.sleep(10L)
            val upOk = sendEv(makeTwoFingerEvent(SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 1, s1, p0Up = true), wait = true)
            released = upOk
            upOk
        } finally {
            if (!released) {
                runCatching {
                    sendEv(makeTwoFingerEvent(SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, 2, s1), wait = false)
                }
            }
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
                val evNow = SystemClock.uptimeMillis()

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
                            dispatch(buildEvent(SystemClock.uptimeMillis(), act, tMs, releasingTrackIdx = tr.id), wait = true)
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
                        val evTime = SystemClock.uptimeMillis()
                        val act = if (activeTrackIndices.size == 1) {
                            currentDownTime = evTime
                            MotionEvent.ACTION_DOWN
                        } else {
                            MotionEvent.ACTION_POINTER_DOWN or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                        }
                        if (dispatch(buildEvent(evTime, act, tMs), wait = true)) {
                            anySent = true
                        }
                    }
                }

                // 3. Emit 60Hz simultaneous ACTION_MOVE for all active pointers
                if (activeTrackIndices.isNotEmpty()) {
                    dispatch(buildEvent(evNow, MotionEvent.ACTION_MOVE, tMs), wait = false)
                }

                if (finished.all { it }) break
                tMs += 16L // True 60Hz multi-touch control tick
            }
            anySent
        } finally {
            // Guaranteed cleanup: NEVER leave any pointer stuck down on the VirtualDisplay!
            if (activeTrackIndices.isNotEmpty()) {
                runCatching {
                    dispatch(buildEvent(SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, maxEndMs), wait = false)
                }
                activeTrackIndices.clear()
            }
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
        val targetUid = topTaskUid(displayId)
        val okSelect = injectCtrlShortcut(displayId, KeyEvent.KEYCODE_A, targetUid)
        SystemClock.sleep(30L)
        val okDel = injectKey(displayId, KeyEvent.KEYCODE_DEL)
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

                // 4. Emit unified 60Hz ACTION_MOVE for all active fingers
                if (active.isNotEmpty()) {
                    sendEv(buildMotion(SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE), wait = false)
                }

                val elapsed = SystemClock.uptimeMillis() - tickStart
                val sleepMs = 15L - elapsed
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
        data class Ptr(val id: Int, var x: Float, var y: Float)
        val lock = Any()
        val active = mutableListOf<Ptr>()
        var downTime = 0L
        @Volatile var lastCommitMs = 0L
        var watchdogFuture: ScheduledFuture<*>? = null
    }

    private fun buildDirectMotion(
        s: DirectTouchSession,
        eventTime: Long,
        action: Int,
        releasingId: Int = -1,
    ): MotionEvent {
        val count = s.active.size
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

        synchronized(s.lock) {
            val now = SystemClock.uptimeMillis()
            s.lastCommitMs = now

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
                        dispatchDirectEv(displayId, buildDirectMotion(s, now, act, releasingId = id))
                        s.active.removeAt(idx)
                    }
                }
            }

            // 2. Press pointers whose bit flipped 0 -> 1
            for (id in 0..2) {
                val want = (activeMask and (1 shl id)) != 0
                if (want && s.active.none { it.id == id }) {
                    s.active += DirectTouchSession.Ptr(id, tx[id], ty[id])
                    val idx = s.active.lastIndex
                    val act = if (s.active.size == 1) {
                        s.downTime = now
                        MotionEvent.ACTION_DOWN
                    } else {
                        MotionEvent.ACTION_POINTER_DOWN or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                    }
                    dispatchDirectEv(displayId, buildDirectMotion(s, now, act))
                }
            }

            // 3. Update active pointer coordinates & emit ONE unified phase-locked ACTION_MOVE
            if (s.active.isNotEmpty()) {
                for (p in s.active) {
                    p.x = tx[p.id]
                    p.y = ty[p.id]
                }
                dispatchDirectEv(displayId, buildDirectMotion(s, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE))

                if (s.watchdogFuture == null || s.watchdogFuture?.isDone == true) {
                    s.watchdogFuture = awakeScheduler.scheduleWithFixedDelay(
                        {
                            synchronized(s.lock) {
                                if (s.active.isEmpty()) {
                                    s.watchdogFuture?.cancel(false)
                                    s.watchdogFuture = null
                                } else if (SystemClock.uptimeMillis() - s.lastCommitMs > 1_800L) {
                                    runCatching {
                                        dispatchDirectEv(
                                            displayId,
                                            buildDirectMotion(s, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL),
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
            }
        }
    }

    override fun releaseTouchFrame(displayId: Int) {
        val s = directTouchSessions.remove(displayId) ?: return
        synchronized(s.lock) {
            s.watchdogFuture?.cancel(false)
            s.watchdogFuture = null
            if (s.active.isNotEmpty()) {
                runCatching {
                    dispatchDirectEv(
                        displayId,
                        buildDirectMotion(s, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL),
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
        val moved = runCatching {
            val tm = taskManager ?: return@runCatching false
            tm.javaClass.getMethod("moveRootTaskToDisplay", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(tm, taskId, Display.DEFAULT_DISPLAY)
            true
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
    private fun startActivityAsShell(
        displayId: Int,
        intent: Intent,
        explicitTargetPkg: String? = null,
    ): Boolean {
        val tm = taskManager ?: return false
        val d0TaskId = captureDefaultDisplayTaskIdIfLegacy()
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
        // NOTE: Do NOT call `setAvoidMoveToFront()`! On Android 14–16 it prevents bringing an already-running
        // app to the top of OUR VirtualDisplay, leaving the newly requested app hidden behind an older task!
        // Display 0 focus & IME are cleanly protected by FLAG_OWN_FOCUS | FLAG_STEAL_TOP_FOCUS_DISABLED |
        // DISPLAY_IME_POLICY_HIDE | FLAG_ACTIVITY_NO_USER_ACTION without breaking VirtualDisplay Z-order.
        intent.addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION)
        if (isHyperOsShellDevice() || isHarmonyOsShellDevice()) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        }
        val options = optsObj.toBundle()
        val launched = runCatching {
            val method = tm.javaClass.methods.first {
                it.name == "startActivityAsUser" && it.parameterTypes.size == 12
            }
            val res = method.invoke(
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
            res >= 0
        }.onFailure {
            Log.w(TAG, "startActivityAsUser failed for ${intent.action}/${intent.component}", it)
        }.getOrDefault(false)
        // Universal Android 11–16 Display-Pin Enforcement & IME policy persistence:
        // Re-assert DISPLAY_IME_POLICY_HIDE (OEMs can reset it on launch) and relocate any task
        // that Android / OEM ActivityTaskManager reused on Display 0 back onto our VirtualDisplay!
        if (launched) {
            setIsolatedHideImePolicy(displayId, retryForDisplayReady = false)
            val targetPkg = explicitTargetPkg?.takeIf { it.isNotBlank() }
                ?: resolveTargetPackageForIntent(intent)
            if (!targetPkg.isNullOrBlank()) {
                enforceTaskPinnedToDisplay(displayId, targetPkg)
            }
            restoreDefaultDisplayFocusIfLegacy(displayId, d0TaskId, settleMs = 45L)
        }
        return launched
    }

    @SuppressLint("PrivateApi")
    private fun enforceTaskPinnedToDisplay(displayId: Int, targetPkg: String) {
        if (targetPkg.isBlank() || !ownDisplay(displayId)) return
        val tm = taskManager ?: return
        val pollDelaysMs = longArrayOf(0L, 70L, 130L)
        for (delayMs in pollDelaysMs) {
            if (delayMs > 0L) SystemClock.sleep(delayMs)
            // 1. Check live tasks directly on our VirtualDisplay (never trust stale dumpsys cache!).
            val onTarget = tasksOnDisplay(displayId).any { t ->
                val topAct = runCatching { taskInfoClass.getField("topActivity").get(t) as? ComponentName }.getOrNull()
                val baseAct = runCatching { taskInfoClass.getField("baseActivity").get(t) as? ComponentName }.getOrNull()
                topAct?.packageName.equals(targetPkg, ignoreCase = true) ||
                    baseAct?.packageName.equals(targetPkg, ignoreCase = true)
            }
            if (onTarget) {
                lastTopPkgByDisplay[displayId] = targetPkg
                return
            }
            // 2. Scan tasks across ALL displays (INVALID_DISPLAY -> DEFAULT_DISPLAY -> legacy getTasks)
            //    and immediately relocate any bounced task onto our isolated VirtualDisplay!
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
                    val taskId = runCatching { taskInfoClass.getField("taskId").getInt(t) }
                        .getOrElse { runCatching { taskInfoClass.getField("id").getInt(t) }.getOrDefault(-1) }
                    if (taskId > 0) {
                        if (moveMethod != null) {
                            moveMethod.invoke(tm, taskId, displayId)
                        } else {
                            exec("am", "display", "move-stack", "$taskId", "$displayId")
                        }
                        invalidateTopPackageCache(displayId)
                        lastTopPkgByDisplay[displayId] = targetPkg
                        setFullscreenWindowingMode(displayId)
                        setIsolatedHideImePolicy(displayId, allowShellFallback = false)
                        Log.i(TAG, "Display-pin relocated bounced task#$taskId ($targetPkg) from d=$tDisp -> d=$displayId")
                        return@runCatching true
                    }
                }
                false
            }.getOrDefault(false)
            if (relocated) return
        }
    }

    private fun resolveLauncherComponent(pkg: String): String? {
        val (code, out) = sh("cmd", "package", "resolve-activity", "--brief", "--user", "$myUser", pkg)
        if (code != 0) return null
        return out.lineSequence()
            .map { it.trim() }
            .lastOrNull { it.contains("/") && !it.startsWith("priority=") }
    }

    @get:SuppressLint("PrivateApi")
    private val cachedWindowManagerService: Any? by lazy {
        runCatching {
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

    private fun captureDefaultDisplayTaskIdIfLegacy(): Int? =
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU) {
            topTaskId(Display.DEFAULT_DISPLAY)?.takeIf { it > 0 }
        } else {
            null
        }

    /**
     * Android 13 (`SDK_INT <= 33`) Display-0 Focus Snapback:
     * Android 13 lacks `VIRTUAL_DISPLAY_FLAG_OWN_FOCUS` (API 34+) and `FLAG_STEAL_TOP_FOCUS_DISABLED` (API 35+),
     * so any unavoidable `startActivity` / `MotionEvent` / `KeyEvent` on a VirtualDisplay temporarily moves
     * `mTopFocusedDisplayId` away from Display 0. Immediately re-asserting `DISPLAY_IME_POLICY_HIDE` and
     * returning top focus to Display 0's active task keeps Display 0 focused so iFlytek / third-party IMEs
     * never stay trapped on the virtual screen while multi-resume keeps the virtual display app running!
     */
    @SuppressLint("PrivateApi")
    private fun restoreDefaultDisplayFocusIfLegacy(
        displayId: Int,
        d0TaskId: Int?,
        settleMs: Long = 0L,
    ) {
        if (!shouldRestoreDefaultDisplayFocusAfterVdOp(Build.VERSION.SDK_INT, displayId, d0TaskId)) return
        setIsolatedHideImePolicy(displayId, retryForDisplayReady = false)
        if (settleMs > 0L) SystemClock.sleep(settleMs)
        val tm = taskManager ?: return
        val tid = d0TaskId ?: return
        val restored = cachedSetFocusedRootTaskMethod?.let { m ->
            runCatching {
                m.invoke(tm, tid)
                true
            }.getOrDefault(false)
        } == true
        if (!restored) {
            cachedSetFocusedTaskMethod?.let { m ->
                runCatching { m.invoke(tm, tid) }
            }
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
        val wm = cachedWindowManagerService ?: return
        val attempts = if (retryForDisplayReady) 3 else 1
        var verifiedHide = false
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
        if (!verifiedHide) {
            val okLegacy = cachedSetShouldShowImeMethod?.let { m ->
                runCatching {
                    m.invoke(wm, displayId, false)
                    true
                }.getOrDefault(false)
            } == true
            if (!okLegacy && allowShellFallback) {
                Log.w(TAG, "DISPLAY_IME_POLICY_HIDE could not be verified on VirtualDisplay #$displayId (SDK=${Build.VERSION.SDK_INT})")
            }
        }
    }

    @SuppressLint("PrivateApi")
    private fun displayGroupId(displayId: Int): Int? = runCatching {
        val global = Class.forName("android.hardware.display.DisplayManagerGlobal")
            .getMethod("getInstance").invoke(null)!!
        val info = global.javaClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
            .invoke(global, displayId)!!
        info.javaClass.getField("displayGroupId").getInt(info)
    }.getOrNull()

    private fun startKeepAwake(displayId: Int) {
        val pair = powerUserActivity ?: return
        stopKeepAwake(displayId)
        val future = awakeScheduler.scheduleWithFixedDelay(
            {
                if (!ownDisplay(displayId)) {
                    stopKeepAwake(displayId)
                    return@scheduleWithFixedDelay
                }
                runCatching {
                    pair.second.invoke(
                        pair.first,
                        displayId,
                        SystemClock.uptimeMillis(),
                        USER_ACTIVITY_EVENT_OTHER,
                        USER_ACTIVITY_FLAG_NO_CHANGE_LIGHTS,
                    )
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
            method.invoke(cachedInputManager, event, INJECT_MODE_WAIT_FOR_FINISH, targetUid) as Boolean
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
    private fun injectUnicodeViaClipboard(displayId: Int, text: String): Boolean = synchronized(clipLock) {
        val cm = cachedClipboardManager
        val savedClip = runCatching { cm?.primaryClip }.getOrNull()
        val setOk = if (cm != null) {
            runCatching {
                val clip = ClipData.newPlainText(SOL_CLIP_LABEL, text)
                val extras = PersistableBundle().apply {
                    putBoolean(EXTRA_SUPPRESS_CLIPBOARD_OVERLAY, true)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        putBoolean(EXTRA_IS_SENSITIVE, true)
                    }
                }
                clip.description.extras = extras
                cm.setPrimaryClip(clip)
                true
            }.getOrDefault(false)
        } else {
            false
        }
        val effectiveSet = setOk || (exec("cmd", "clipboard", "set", text) == 0)
        if (!effectiveSet) return false

        // Allow Android 13–16 ClipboardService Binder commit to settle before injecting Ctrl+V.
        SystemClock.sleep(CLIPBOARD_PRE_PASTE_SETTLE_MS)
        val targetUid = topTaskUid(displayId)
        val pasted = injectCtrlShortcut(displayId, KeyEvent.KEYCODE_V, targetUid) ||
            injectKey(displayId, KeyEvent.KEYCODE_PASTE)
        // Give heavy WebView / Flutter / WeChat editors enough time to read ClipboardService.getPrimaryClip()
        // before restoring the user's original clipboard!
        SystemClock.sleep(CLIPBOARD_POST_PASTE_HOLD_MS)
        if (cm != null) {
            runCatching {
                val currentLabel = cm.primaryClip?.description?.label?.toString()
                if (currentLabel == SOL_CLIP_LABEL) {
                    if (savedClip != null) cm.setPrimaryClip(savedClip) else cm.clearPrimaryClip()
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

    private fun exec(vararg cmd: String): Int = sh(*cmd).first

    private fun sh(vararg cmd: String): Pair<Int, String> {
        val proc = try {
            ProcessBuilder(*cmd).redirectErrorStream(true).start()
        } catch (t: Throwable) {
            Log.w(TAG, "Command failed to start: ${cmd.joinToString(" ")}", t)
            return -1 to ""
        }
        val out = AtomicReference("")
        val reader = Thread {
            out.set(runCatching { proc.inputStream.bufferedReader().readText() }.getOrDefault(""))
        }.apply {
            isDaemon = true
            start()
        }
        if (!proc.waitFor(CMD_TIMEOUT_SEC, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            return -1 to ""
        }
        reader.join(1_000L)
        return proc.exitValue() to out.get()
    }

    private fun escapeXml(s: String): String =
        s.replace("&", "&amp;")
            .replace("\"", "&quot;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    companion object {
        private const val TAG = "SolBgShell"
        const val VIRTUAL_DISPLAY_NAME = "sol-next-bg"

        private const val PER_USER_RANGE = 100_000
        private const val TAP_DURATION_MS = 18L
        private const val MAX_STROKE_POINTS = 1_024
        private const val MAX_STROKE_MS = 10_000L
        private const val CMD_TIMEOUT_SEC = 4L
        private const val KEEP_AWAKE_PERIOD_MS = 4_000L
        private const val USER_ACTIVITY_EVENT_OTHER = 0
        private const val USER_ACTIVITY_FLAG_NO_CHANGE_LIGHTS = 1
        private const val DEFAULT_DISPLAY_GROUP = 0
        private const val WINDOWING_MODE_FULLSCREEN = 1
        internal const val DISPLAY_IME_POLICY_HIDE = 2

        /** Pure gate for Android <= 13 Display-0 focus restoration after unavoidable VirtualDisplay operations. */
        internal fun shouldRestoreDefaultDisplayFocusAfterVdOp(
            sdkInt: Int,
            displayId: Int,
            d0TaskId: Int?,
        ): Boolean = sdkInt <= Build.VERSION_CODES.TIRAMISU &&
            displayId > Display.DEFAULT_DISPLAY &&
            d0TaskId != null &&
            d0TaskId > 0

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

        // Proven Android 11–16 DisplayManager VirtualDisplay flags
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
                            line.contains("ResumedActivity:")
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
                    flags = flags or FLAG_OWN_FOCUS
                }
                if (sdkInt >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    flags = flags or FLAG_STEAL_TOP_FOCUS_DISABLED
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
                var flags = FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH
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
                flags = flags or FLAG_OWN_FOCUS
            }
            if (sdkInt >= Build.VERSION_CODES.VANILLA_ICE_CREAM && trusted) {
                flags = flags or FLAG_STEAL_TOP_FOCUS_DISABLED
            }
            return flags
        }
    }
}
