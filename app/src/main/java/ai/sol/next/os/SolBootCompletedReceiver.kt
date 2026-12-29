/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.BuildConfig
import ai.sol.next.SolNextApp
import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.UserManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Restores user-enabled background perception / proactive assistant & standby checks on device boot
 * (after credential-encrypted storage is unlocked), in-place app upgrade (`MY_PACKAGE_REPLACED`),
 * date/timezone changes, or exact-alarm permission grants.
 *
 * Android 12–17 (API 31–37+) compliance:
 *  - Guards `startForegroundService` strictly against non-exempt broadcasts (`TIME_CHANGED`,
 *    `TIMEZONE_CHANGED`, `DATE_CHANGED`, `SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED`) on Android 12+
 *    and defers boot FGS starts on Android 15+ (API 35+) to avoid `ForegroundServiceStartNotAllowedException`.
 *  - Bounds `goAsync()` strictly with [ASYNC_RECEIVER_TIMEOUT_MS] and single-shot `pending.finish()`
 *    so `BroadcastReceiver` never risks a 10-second ANR.
 */
class SolBootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val isExactAlarmGrant = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            action == AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != Intent.ACTION_TIME_CHANGED &&
            action != Intent.ACTION_TIMEZONE_CHANGED &&
            action != Intent.ACTION_DATE_CHANGED &&
            !isExactAlarmGrant
        ) {
            return
        }
        val um = runCatching { context.getSystemService(UserManager::class.java) }.getOrNull()
        if (um != null && !um.isUserUnlocked) return
        val app = context.applicationContext as? SolNextApp ?: return
        val pending = goAsync()
        val finished = AtomicBoolean(false)
        fun finishOnce() {
            if (finished.compareAndSet(false, true)) {
                runCatching { pending.finish() }
            }
        }
        try {
            app.appScope.launch(Dispatchers.IO) {
                try {
                    val completedInTime = withTimeoutOrNull(ASYNC_RECEIVER_TIMEOUT_MS) {
                        // Only observe an existing pairing, after Android unlocks the user.
                        // Time changes and alarm broadcasts must not restart connection work.
                        if (BuildConfig.SOL_CODEX_MOBILE && restoresPairing(action)) {
                            runCatching {
                                if (ai.sol.next.bg.SolWirelessAdb.hasSavedPairing(app)) {
                                    app.wirelessAdb.resumeSavedMonitoring()
                                }
                            }.onFailure { Log.w(TAG, "Saved connection check deferred to foreground") }
                        }
                        if (!BuildConfig.SOL_CODEX_MOBILE) {
                            runCatching { app.personalPerception.refreshLivePerceptionAsync() }
                            runCatching {
                                val routines = app.routineStore.routines.value
                                ai.sol.next.personal.SolRoutineScheduler.rescheduleAll(app, routines)
                            }
                        }
                        runCatching {
                            val callCfg = app.calls.settings.state.value
                            if (callCfg.enabled && callCfg.autoAnswer && callCfg.backgroundStandbyEnabled) {
                                if (canStartStandbyFgsFromBroadcast(action, Build.VERSION.SDK_INT)) {
                                    ai.sol.next.calls.SolCallStandbyService.start(app)
                                } else {
                                    Log.i(
                                        TAG,
                                        "Deferred SolCallStandbyService FGS start for non-exempt/restricted broadcast ($action, sdk=${Build.VERSION.SDK_INT})",
                                    )
                                }
                            }
                        }
                        true
                    }
                    if (completedInTime == null) {
                        Log.w(TAG, "Timed out after ${ASYNC_RECEIVER_TIMEOUT_MS}ms handling $action; finishing goAsync cleanly")
                    }
                } finally {
                    finishOnce()
                }
            }
        } catch (_: Throwable) {
            finishOnce()
        }
    }

    companion object {
        private const val TAG = "SolBootCompletedReceiver"
        internal const val ASYNC_RECEIVER_TIMEOUT_MS = 7_500L

        internal fun restoresPairing(action: String?): Boolean =
            action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED

        /**
         * Determines whether starting [ai.sol.next.calls.SolCallStandbyService] via `startForegroundService()`
         * is legally exempt from Android background FGS start restrictions for [action] on [sdkInt].
         */
        internal fun canStartStandbyFgsFromBroadcast(action: String, sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
            if (sdkInt < Build.VERSION_CODES.S) return true
            // Android 15+ (API 35+) tightened BOOT_COMPLETED FGS restrictions across types; defer safely.
            if (sdkInt >= Build.VERSION_CODES.VANILLA_ICE_CREAM) return false
            // Android 12–14 (API 31–34): only BOOT_COMPLETED / MY_PACKAGE_REPLACED are exempt;
            // TIME_CHANGED / DATE_CHANGED / TIMEZONE_CHANGED / SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED are NOT exempt!
            return action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED
        }
    }
}
