// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import android.view.MotionEvent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Use only a native rate at the current resolution. Zero hands the choice back to Android. */
internal class MobileRefreshPolicy(private val capHz: Float) {
    var displayHz = 0f
    var saving = true
    var thermal: Int? = null
    var gesture = false
    var sharing = false

    fun candidate(width: Int, height: Int, modeWidth: Int, modeHeight: Int, hz: Float): Float =
        if (width > 0 && height > 0 && modeWidth == width && modeHeight == height &&
            hz > 60f && hz <= capHz + 0.01f) hz.coerceAtMost(capHz) else 0f

    fun targetHz(): Float {
        val status = thermal ?: return 0f
        val cool = status in PowerManager.THERMAL_STATUS_NONE until PowerManager.THERMAL_STATUS_MODERATE
        return if ((gesture || sharing) && !saving && cool) displayHz else 0f
    }
}

/** Main-thread coordinator. A vendor can report a burst of display changes while a
 * supportedModes lookup is already running. Read the newest mode once after that
 * lookup instead of cancelling and dispatching another Binder call for each event. */
internal class MobileModeReads(
    private val scope: CoroutineScope,
    private val read: suspend (Int) -> Float,
    private val publish: (Int, Float) -> Unit,
) {
    private var current: Int? = null
    private var worker: Job? = null
    private var dirty = false

    fun request(id: Int) {
        if (current == id && worker?.isActive == true) {
            dirty = true
            return
        }
        worker?.cancel()
        current = id
        worker = scope.launch {
            do {
                dirty = false
                val hz = read(id)
                ensureActive()
                if (!dirty) publish(id, hz)
            } while (dirty)
        }
    }

    fun cancel() {
        worker?.cancel()
        worker = null
        current = null
    }
}

/** One instance per STARTED lifetime. No frame callback, polling or display lookup on touch. */
internal class MobileTouchRefresh(
    private val activity: Activity, private val main: Handler, capHz: Float, private val holdMs: Long,
) {
    private val policy = MobileRefreshPolicy(capHz)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val power = activity.getSystemService(PowerManager::class.java)
    private val displays = activity.getSystemService(DisplayManager::class.java)
    private var displayId: Int? = null
    private val modes = MobileModeReads(scope, ::readMode) { id, hz ->
        if (displayId == id && policy.displayHz != hz) {
            policy.displayHz = hz
            updateWindow()
        }
    }
    private var saverJob: Job? = null
    private var closed = false
    private var listensToPower = false
    private var listensToThermal = false
    private var listensToDisplay = false
    private val apply = Runnable { if (!closed && policy.gesture) updateWindow() }
    private val release = Runnable { cancelGesture() }
    private val thermal = PowerManager.OnThermalStatusChangedListener { status ->
        if (!closed) {
            policy.thermal = status
            updateWindow()
        }
    }
    private val saver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!closed && intent.action == PowerManager.ACTION_POWER_SAVE_MODE_CHANGED) refreshPower()
        }
    }
    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(id: Int) {
            // Ignore all virtual displays. Our own refresh hint may also cause this callback:
            // never clear and reapply a rate just because the active refresh rate changed.
            if (!closed && id == displayId) modes.request(id)
        }
        override fun onDisplayAdded(id: Int) {
            if (!closed && displayId == null) refreshDisplay()
        }
        override fun onDisplayRemoved(id: Int) {
            if (!closed && id == displayId) {
                displayId = null
                modes.cancel()
                policy.displayHz = 0f
                updateWindow()
            }
        }
    }

    fun start() {
        updateWindow()
        (activity.application as? ai.sol.next.SolNextApp)?.let { app ->
            scope.launch {
                app.computerUseShare.state.collect { active ->
                    policy.sharing = active != null
                    updateWindow()
                }
            }
        }
        val pm = power ?: return
        val manager = displays ?: return
        listensToThermal = runCatching { pm.addThermalStatusListener(activity.mainExecutor, thermal) }.isSuccess
        listensToPower = runCatching {
            ContextCompat.registerReceiver(activity, saver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED)
        }.isSuccess
        listensToDisplay = runCatching { manager.registerDisplayListener(listener, main) }.isSuccess
        // If a vendor blocks monitoring, leave refresh selection to Android.
        refreshPower()
        refreshDisplay()
    }

    private fun refreshPower() {
        if (closed || !listensToPower || !listensToThermal) return
        val pm = power ?: return
        saverJob?.cancel()
        saverJob = scope.launch {
            val needInitialThermal = policy.thermal == null
            val (saving, initialThermal) = withContext(Dispatchers.IO) {
                runCatching { pm.isPowerSaveMode }.getOrDefault(true) to
                    if (needInitialThermal) runCatching { pm.currentThermalStatus }.getOrNull() else null
            }
            policy.saving = saving
            // A listener update delivered during the initial read takes precedence.
            if (policy.thermal == null) policy.thermal = initialThermal
            updateWindow()
        }
    }

    @Suppress("DEPRECATION")
    fun refreshDisplay() {
        if (closed || !listensToDisplay) return
        val id = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) activity.display?.displayId
            else activity.windowManager.defaultDisplay.displayId
        }.getOrNull()
        if (displayId != id) {
            displayId = id
            modes.cancel()
            policy.displayHz = 0f
            updateWindow()
        }
        if (id != null) modes.request(id)
    }

    private suspend fun readMode(id: Int) = withContext(Dispatchers.IO) {
        runCatching {
            val display = displays?.getDisplay(id) ?: return@runCatching 0f
            val current = display.mode
            display.supportedModes.maxOfOrNull { mode ->
                policy.candidate(current.physicalWidth, current.physicalHeight,
                    mode.physicalWidth, mode.physicalHeight, mode.refreshRate)
            } ?: 0f
        }.getOrDefault(0f)
    }

    fun onTouch(action: Int) {
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                if (policy.gesture) main.removeCallbacks(release)
                else {
                    policy.gesture = true
                    // Let the original pointer reach the WebView before changing window hints.
                    main.post(apply)
                }
            }
            MotionEvent.ACTION_UP -> if (policy.gesture) main.postDelayed(release, holdMs)
            MotionEvent.ACTION_CANCEL -> cancelGesture()
        }
    }

    fun cancelGesture() {
        if (!policy.gesture) return
        main.removeCallbacks(apply)
        main.removeCallbacks(release)
        policy.gesture = false
        updateWindow()
    }

    private fun updateWindow() {
        val hz = policy.targetHz()
        runCatching {
            val window = activity.window
            val params = window.attributes
            if (params.preferredDisplayModeId == 0 && kotlin.math.abs(params.preferredRefreshRate - hz) < .5f) return
            params.preferredDisplayModeId = 0
            params.preferredRefreshRate = hz
            window.attributes = params
        }
    }

    fun close() {
        if (closed) return
        closed = true
        main.removeCallbacks(apply)
        main.removeCallbacks(release)
        policy.sharing = false
        policy.gesture = false
        updateWindow()
        scope.cancel()
        if (listensToDisplay) runCatching { displays?.unregisterDisplayListener(listener) }
        if (listensToPower) runCatching { activity.unregisterReceiver(saver) }
        if (listensToThermal) runCatching { power?.removeThermalStatusListener(thermal) }
    }

    companion object {
        /**
         * OPPO / OnePlus / Realme (ColorOS) LTPO panels manage high-refresh transitions natively via
         * OplusDisplayModeManager; mutating `window.attributes.preferredRefreshRate` on every
         * `ACTION_DOWN` / `onResume` causes visible 60Hz<->120Hz flicker over WebView + TextureView.
         */
        internal fun shouldSkipDynamicTouchHint(manufacturer: String, brand: String): Boolean {
            val m = manufacturer.lowercase()
            val b = brand.lowercase()
            return "oppo" in m || "oneplus" in m || "realme" in m ||
                "oppo" in b || "oneplus" in b || "realme" in b
        }
    }
}
