/*
 * Copyright (c) 2026 codex go — Sol Next Project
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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
    enum class AccessibilityHealth { CHECKING, OFF, CONNECTING, DISCONNECTED, READY }

    data class GuardState(
        val romLabel: String = "",
        val active: Boolean = false,
        /** The Android Settings switch is on for this app's service. */
        val inspected: Boolean = false,
        val accessibilityConfigured: Boolean = false,
        /** The service has an active Binder connection in this process. */
        val accessibilityConnected: Boolean = false,
        val accessibilityConnecting: Boolean = false,
        val batteryOptimizationIgnored: Boolean = false,
        val restoreCount: Int = 0,
        val lastStatus: String = "守护待命",
    ) {
        val accessibilityHealth: AccessibilityHealth get() = when {
            !inspected -> AccessibilityHealth.CHECKING
            !accessibilityConfigured -> AccessibilityHealth.OFF
            accessibilityConnected -> AccessibilityHealth.READY
            accessibilityConnecting -> AccessibilityHealth.CONNECTING
            else -> AccessibilityHealth.DISCONNECTED
        }
        val requiresAccessibilitySetup: Boolean get() = when (accessibilityHealth) {
            AccessibilityHealth.OFF, AccessibilityHealth.DISCONNECTED -> true
            else -> false
        }

        /** Unrelated refreshes must neither extend binding grace nor restart an expired grace. */
        internal fun observeAccessibility(configured: Boolean, connected: Boolean, expired: Boolean = false) =
            copy(
                inspected = true,
                accessibilityConfigured = configured,
                accessibilityConnected = connected,
                accessibilityConnecting = configured && !connected && !expired &&
                    accessibilityHealth != AccessibilityHealth.DISCONNECTED,
            )

        internal fun healthWithLiveConnection(connected: Boolean): AccessibilityHealth =
            if (!inspected || connected == accessibilityConnected) accessibilityHealth
            else observeAccessibility(accessibilityConfigured, connected).accessibilityHealth
    }

    private val app = context.applicationContext
    private val _state = MutableStateFlow(GuardState())
    val state: StateFlow<GuardState> = _state.asStateFlow()
    private val healLock = Any()

    @Volatile
    private var watchJob: Job? = null
    private var bindingCheck: Job? = null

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
            val observer = object : android.database.ContentObserver(null) {
                override fun onChange(selfChange: Boolean) {
                    scope.launch(Dispatchers.IO) { runCatching { inspectStatusLocked(force = true) } }
                }
            }
            runCatching {
                val setting = android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                app.contentResolver.registerContentObserver(android.provider.Settings.Secure.getUriFor(setting), false, observer)
                coroutineContext[Job]?.invokeOnCompletion { runCatching { app.contentResolver.unregisterContentObserver(observer) } }
            }
            var periodicJob: Job? = null

            combine(helperHub.connected, SolOsAccessibilityService.connected) { helper, accessibility ->
                helper to accessibility
            }.distinctUntilChanged().collect { (connected, _) ->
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

    private fun inspectStatusLocked(force: Boolean, expiredCheck: Job? = null): Boolean = synchronized(healLock) {
        if (expiredCheck != null && bindingCheck !== expiredCheck) return false
        val now = SystemClock.uptimeMillis()
        if (!force && lastCheckUptimeMs > 0L && (now - lastCheckUptimeMs) in 0L until MIN_CHECK_INTERVAL_MS) {
            return false
        }
        lastCheckUptimeMs = now

        val configured = SolPermissionBootstrap.isAccessibilityConfigured(app)
        val hasBattery = SolPermissionBootstrap.hasBatteryOptimizationIgnored(app)
        val helperConnected = helperHub.connected.value
        val next = _state.value.observeAccessibility(
            configured, SolOsAccessibilityService.connected.value, expired = expiredCheck != null,
        )
        if (next.accessibilityConnecting) {
            if (bindingCheck?.isActive != true) bindingCheck = scope.launch(Dispatchers.IO) {
                delay(BIND_GRACE_MS)
                runCatching { inspectStatusLocked(force = true, expiredCheck = coroutineContext[Job]) }
            }
        } else {
            if (bindingCheck !== expiredCheck) bindingCheck?.cancel()
            bindingCheck = null
        }

        val statusMsg = when {
            !configured -> {
                Log.i(TAG, "Observed AccessibilityService disabled by user or system; respecting user choice (no silent shell re-enable)")
                "无障碍服务未开启，请在系统设置中手动启用"
            }
            next.accessibilityConnecting -> "无障碍服务正在连接，请稍候"
            !next.accessibilityConnected -> "无障碍服务已断开，请在系统无障碍设置中关闭再开启本应用的服务"
            !hasBattery -> "无障碍已就绪 · 建议在系统设置中允许后台无限制运行"
            helperConnected -> "无障碍与后台引擎状态正常"
            else -> "无障碍权限状态正常"
        }
        _state.value = next.copy(
            batteryOptimizationIgnored = hasBattery,
            lastStatus = statusMsg,
        )
        false
    }

    companion object {
        private const val TAG = "SolPermGuardian"
        private const val BIND_GRACE_MS = 2_500L
        private const val GUARD_BACKOFF_INTERVAL_MS = 5L * 60L * 1_000L
        private const val MIN_CHECK_INTERVAL_MS = 2_500L
    }
}
