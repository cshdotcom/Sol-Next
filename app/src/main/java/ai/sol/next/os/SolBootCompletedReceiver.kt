/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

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

/**
 * Restores user-enabled background perception / proactive assistant & standby checks on device boot
 * (after credential-encrypted storage is unlocked), in-place app upgrade (`MY_PACKAGE_REPLACED`),
 * date/timezone changes, or exact-alarm permission grants.
 *
 * Android 17 (API 37+) compliance: NEVER starts foreground services directly from `BOOT_COMPLETED`
 * or background broadcast receivers (defers standby activation cleanly to avoid
 * `ForegroundServiceStartNotAllowedException`).
 *
 * Offloads all lazy store / KeyStore / disk restoration work via `goAsync()` onto `Dispatchers.IO`
 * so `onReceive()` returns immediately without risking Main-thread ANR.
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
        try {
            app.appScope.launch(Dispatchers.IO) {
                try {
                    runCatching { app.personalPerception.refreshLivePerceptionAsync() }
                    runCatching {
                        val routines = app.routineStore.routines.value
                        ai.sol.next.personal.SolRoutineScheduler.rescheduleAll(app, routines)
                    }
                    runCatching {
                        val callCfg = app.calls.settings.state.value
                        if (callCfg.enabled && callCfg.autoAnswer && callCfg.backgroundStandbyEnabled) {
                            if (Build.VERSION.SDK_INT < SolAndroid17Compat.ANDROID_17_API) {
                                ai.sol.next.calls.SolCallStandbyService.start(app)
                            } else {
                                Log.i(
                                    TAG,
                                    "Deferred SolCallStandbyService FGS start on Android 17+ receiver ($action) to avoid FGS boot restriction",
                                )
                            }
                        }
                    }
                } finally {
                    runCatching { pending.finish() }
                }
            }
        } catch (_: Throwable) {
            runCatching { pending.finish() }
        }
    }

    companion object {
        private const val TAG = "SolBootCompletedReceiver"
    }
}
