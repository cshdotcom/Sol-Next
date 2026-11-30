/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.os

import ai.sol.next.bg.SolBgHelperHub
import android.content.Context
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
 * HyperOS 3 & HarmonyOS Anti-Kill Permission Guardian (Event-Driven + 5-min Backoff):
 *
 * Replaces aggressive polling with zero-drain event-driven recovery:
 *  - Reacts immediately when `helperHub.connected` becomes true
 *  - Coalesces concurrent callers (`onCreate`, `onResume`, `watchJob`) via [healLock] so OEM self-healing
 *    never triggers duplicate shell writes or retry storms
 *  - Only runs a gentle 5-minute periodic health verification while the helper is actually connected
 *  - Zero CPU/battery wakeups while helper is offline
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

    @Volatile
    private var lastFailedA11yHealUptimeMs: Long = 0L

    fun start() {
        if (watchJob?.isActive == true) return
        val rom = SolRomAdapter.detect()
        _state.value = _state.value.copy(
            romLabel = rom.displayName,
            active = true,
            lastStatus = if (rom.isHyperOs) {
                "HyperOS 3 权限守护待命"
            } else if (rom.isHarmonyOs) {
                "鸿蒙后台守护待命"
            } else {
                "权限自愈守护待命"
            },
        )
        watchJob = scope.launch(Dispatchers.IO) {
            var periodicJob: Job? = null
            helperHub.connected.collect { connected ->
                periodicJob?.cancel()
                periodicJob = null
                if (connected) {
                    // Fast silent auto-heal right after reconnect (200ms), then calm 5-minute backoff.
                    periodicJob = launch(Dispatchers.IO) {
                        delay(200L)
                        while (isActive && helperHub.connected.value) {
                            runCatching { checkAndHealOnce() }
                            delay(GUARD_BACKOFF_INTERVAL_MS)
                        }
                    }
                }
            }
        }
    }

    fun checkAndHealOnce(force: Boolean = false): Boolean = synchronized(healLock) {
        if (!helperHub.connected.value) return false
        val now = SystemClock.uptimeMillis()
        if (!force && lastCheckUptimeMs > 0L && (now - lastCheckUptimeMs) in 0L until MIN_CHECK_INTERVAL_MS) {
            return false
        }
        lastCheckUptimeMs = now

        var healed = false
        if (!SolPermissionBootstrap.hasAccessibilityEnabled(app)) {
            val inFailureCooldown = !force &&
                lastFailedA11yHealUptimeMs > 0L &&
                (now - lastFailedA11yHealUptimeMs) in 0L until FAILED_HEAL_COOLDOWN_MS
            if (!inFailureCooldown) {
                val ok = SolRomAdapter.ensureAccessibilityEnabledViaShell(app) { cmd ->
                    helperHub.runShellCommand(cmd)
                }
                if (ok) {
                    healed = true
                    lastFailedA11yHealUptimeMs = 0L
                    val nextCount = _state.value.restoreCount + 1
                    _state.value = _state.value.copy(
                        restoreCount = nextCount,
                        lastStatus = "已自动自愈被系统关闭的无障碍服务（累计 $nextCount 次）",
                    )
                    Log.i(TAG, "Auto-restored AccessibilityService after OEM kill (count=$nextCount)")
                } else {
                    lastFailedA11yHealUptimeMs = now
                }
            }
        } else {
            lastFailedA11yHealUptimeMs = 0L
        }
        if (!SolPermissionBootstrap.hasBatteryOptimizationIgnored(app)) {
            runCatching {
                helperHub.runShellCommand("dumpsys deviceidle whitelist +${app.packageName}")
            }
        }
        // Keep system Wireless Debugging toggle enabled when Wi-Fi is connected so Wi-Fi toggles never leave it off
        runCatching {
            (app as? ai.sol.next.SolNextApp)?.wirelessAdb?.restoreWirelessDebuggingToggleViaHelper()
        }
        healed
    }

    companion object {
        private const val TAG = "SolPermGuardian"
        private const val GUARD_BACKOFF_INTERVAL_MS = 5L * 60L * 1_000L
        private const val MIN_CHECK_INTERVAL_MS = 2_500L
        private const val FAILED_HEAL_COOLDOWN_MS = 30_000L
    }
}
