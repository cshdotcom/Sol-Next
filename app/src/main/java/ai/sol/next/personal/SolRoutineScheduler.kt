/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.personal

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.Calendar
import java.util.TimeZone

/**
 * Multi-Year Self-Healing Scheduler for persisted [SolRoutine] Goals & Automations.
 *
 * Dual-layer reliability for multi-year uninterrupted operation:
 * 1. `AlarmManager` exact/inexact wakeup triggers (never throws `SecurityException` on Android 12–16).
 * 2. OS-persisted `JobScheduler` Watchdog (`SolRoutineWatchdogJobService`, every 6h, `setPersisted(true)`)
 *    that automatically re-arms schedules and recovers any window dropped by OEM Doze or reboots.
 */
object SolRoutineScheduler {
    const val ACTION_RUN_ROUTINE = "ai.sol.next.action.RUN_ROUTINE"
    const val EXTRA_ROUTINE_ID = "sol_routine_id"
    const val WATCHDOG_JOB_ID = 0x501950
    private const val WATCHDOG_PERIOD_MS = 6L * 60L * 60L * 1000L

    /**
     * Pure deterministic check for whether an enabled continuous routine silently missed a trigger
     * (e.g. device was powered off or OEM killed alarms) so the multi-year watchdog can recover it.
     */
    fun isMissed(routine: SolRoutine, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!routine.enabled) return false
        if (routine.lastRunMs <= 0L) return false
        val expectedPeriodMs = when {
            routine.intervalMinutes > 0 -> routine.intervalMinutes.coerceIn(15, 1440) * 60_000L
            routine.repeatDaily || routine.isGoalMode -> 24L * 60L * 60L * 1000L
            else -> return false
        }
        val elapsed = nowMs - routine.lastRunMs
        return elapsed > (expectedPeriodMs * 1.35).toLong()
    }

    /** Ensures the OS-persisted 6-hour self-healing watchdog is armed whenever any goal/routine is enabled. */
    fun ensureWatchdogScheduled(context: Context, anyEnabled: Boolean = true) {
        val appCtx = context.applicationContext
        val js = runCatching { appCtx.getSystemService(JobScheduler::class.java) }.getOrNull() ?: return
        if (!anyEnabled) {
            runCatching { js.cancel(WATCHDOG_JOB_ID) }
            return
        }
        val existing = runCatching { js.getPendingJob(WATCHDOG_JOB_ID) }.getOrNull()
        if (existing != null) return
        val job = JobInfo.Builder(
            WATCHDOG_JOB_ID,
            ComponentName(appCtx, SolRoutineWatchdogJobService::class.java),
        )
            .setPeriodic(WATCHDOG_PERIOD_MS)
            .setPersisted(true)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .build()
        runCatching { js.schedule(job) }
    }

    /**
     * Computes the next wall-clock epoch millisecond at `hour:minute:00.000` strictly after [nowMs].
     * Pure & deterministic for unit tests with explicit [nowMs] and [timeZone].
     */
    fun computeNextTriggerAtMs(
        hour: Int,
        minute: Int,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Long {
        val h = hour.coerceIn(0, 23)
        val m = minute.coerceIn(0, 59)
        val cal = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, h)
            set(Calendar.MINUTE, m)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= nowMs) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return cal.timeInMillis
    }

    fun requestCodeFor(routineId: String): Int =
        (routineId.hashCode() and 0x0FFF_FFFF) or 0x1000_0000

    fun schedule(
        context: Context,
        routine: SolRoutine,
        nowMs: Long = System.currentTimeMillis(),
    ): Long? {
        val appCtx = context.applicationContext
        if (!routine.enabled || SolRoutineStore.isHighRiskPrompt(routine.prompt)) {
            cancel(appCtx, routine.id)
            return null
        }
        val am = appCtx.getSystemService(AlarmManager::class.java) ?: return null
        val triggerAtMs = if (routine.intervalMinutes > 0) {
            nowMs + routine.intervalMinutes.coerceIn(15, 1440) * 60_000L
        } else {
            computeNextTriggerAtMs(routine.hour, routine.minute, nowMs)
        }
        val pending = buildPendingIntent(appCtx, routine.id)
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)

        val exactOk = if (canExact) {
            runCatching {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pending)
                true
            }.getOrDefault(false)
        } else {
            false
        }
        if (!exactOk) {
            runCatching {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pending)
            }
        }
        ensureWatchdogScheduled(appCtx, anyEnabled = true)
        return triggerAtMs
    }

    fun cancel(context: Context, routineId: String) {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(AlarmManager::class.java) ?: return
        val intent = Intent(appCtx, SolRoutineReceiver::class.java).apply {
            action = ACTION_RUN_ROUTINE
            putExtra(EXTRA_ROUTINE_ID, routineId)
        }
        val existing = PendingIntent.getBroadcast(
            appCtx,
            requestCodeFor(routineId),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        if (existing != null) {
            runCatching { am.cancel(existing) }
            runCatching { existing.cancel() }
        }
    }

    fun rescheduleAll(context: Context, routines: List<SolRoutine>) {
        val appCtx = context.applicationContext
        var enabledCount = 0
        for (r in routines) {
            if (r.enabled) {
                enabledCount++
                schedule(appCtx, r)
            } else {
                cancel(appCtx, r.id)
            }
        }
        ensureWatchdogScheduled(appCtx, anyEnabled = enabledCount > 0)
    }

    private fun buildPendingIntent(context: Context, routineId: String): PendingIntent {
        val intent = Intent(context, SolRoutineReceiver::class.java).apply {
            action = ACTION_RUN_ROUTINE
            putExtra(EXTRA_ROUTINE_ID, routineId)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCodeFor(routineId),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
