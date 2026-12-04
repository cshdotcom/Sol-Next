/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.bg.SolBgHelperHub
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Permission Health Observer & Status Guardian (Event-Driven + 5-min Backoff):
 *
 * Strictly respects user choices and OS security boundaries:
 *  - NEVER silently re-enables a user-disabled AccessibilityService via shell or ADB!
 *  - Observes and reports Accessibility, battery-exemption, and helper status honestly in [state].
 *  - Never blocks the Main thread with shell IPC (offloads any inspection onto [Dispatchers.IO]).
 */
class SolPermissionGuardian(
    context: Context,
    private val helperHub: SolBgHelperHub,
    private val scope: CoroutineScope,
) {
    data class GuardState(
        val romLabel: String = "",
        val active: Boolean = false,
        val restoreCount: Int = 0,
        val lastStatus: String = "守护待命",
    )

    private val app = context.applicationContext
    private val _state = MutableStateFlow(GuardState())
    val state: StateFlow<GuardState> = _state.asStateFlow()
    private val healLock = Any()

    @Volatile
    private var watchJob: Job? = null

    @Volatile
    private var lastCheckUptimeMs: Long = 0L

    fun start() {
        if (watchJob?.isActive == true) return
        val rom = SolRomAdapter.detect()
        _state.value = _state.value.copy(
            romLabel = rom.displayName,
            active = true,
            lastStatus = if (rom.isHyperOs) {
                "HyperOS 3 权限状态监测已就绪"
            } else if (rom.isHarmonyOs) {
                "鸿蒙权限状态监测已就绪"
            } else {
                "权限状态监测已就绪"
            },
        )
        watchJob = scope.launch(Dispatchers.IO) {
            var periodicJob: Job? = null
            helperHub.connected.collect { connected ->
                periodicJob?.cancel()
                periodicJob = null
                runCatching { inspectStatusLocked(force = true) }
                if (connected) {
                    periodicJob = launch(Dispatchers.IO) {
                        delay(200L)
                        while (isActive && helperHub.connected.value) {
                            runCatching { inspectStatusLocked(force = false) }
                            delay(GUARD_BACKOFF_INTERVAL_MS)
                        }
                    }
                }
            }
        }
    }

    /**
     * Observes current Accessibility / battery / helper permission health honestly without ever
     * silently re-enabling user-disabled AccessibilityService via shell.
     * Safe to invoke from the Main thread (never blocks Main with shell IPC).
     */
    fun checkAndHealOnce(force: Boolean = false): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            scope.launch(Dispatchers.IO) {
                runCatching { inspectStatusLocked(force = force) }
            }
            return false
        }
        return inspectStatusLocked(force = force)
    }

    private fun inspectStatusLocked(force: Boolean): Boolean = synchronized(healLock) {
        val now = SystemClock.uptimeMillis()
        if (!force && lastCheckUptimeMs > 0L && (now - lastCheckUptimeMs) in 0L until MIN_CHECK_INTERVAL_MS) {
            return false
        }
        lastCheckUptimeMs = now

        val hasA11y = SolPermissionBootstrap.hasAccessibilityEnabled(app)
        val hasBattery = SolPermissionBootstrap.hasBatteryOptimizationIgnored(app)
        val helperConnected = helperHub.connected.value

        val statusMsg = when {
            !hasA11y -> {
                Log.i(TAG, "Observed AccessibilityService disabled by user or system; respecting user choice (no silent shell re-enable)")
                "无障碍服务未开启（请按需在系统设置中手动启用）"
            }
            !hasBattery -> "无障碍已就绪 · 建议在系统设置中允许后台无限制运行"
            helperConnected -> "无障碍与后台引擎状态正常"
            else -> "无障碍权限状态正常"
        }
        _state.value = _state.value.copy(lastStatus = statusMsg)
        false
    }

    companion object {
        private const val TAG = "SolPermGuardian"
        private const val GUARD_BACKOFF_INTERVAL_MS = 5L * 60L * 1_000L
        private const val MIN_CHECK_INTERVAL_MS = 2_500L
    }
}
