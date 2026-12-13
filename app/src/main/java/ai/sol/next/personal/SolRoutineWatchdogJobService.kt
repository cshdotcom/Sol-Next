/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Multi-Year Autonomous Goal Watchdog)
 */

package ai.sol.next.personal

import ai.sol.next.SolNextApp
import android.app.job.JobParameters
import android.app.job.JobService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * OS-persisted (`setPersisted(true)`) periodic self-healing watchdog for Multi-Year Goals & Automations.
 *
 * Android OEMs (HyperOS / ColorOS / OriginOS / HarmonyOS / Doze) can silently drop AlarmManager alarms
 * after reboots, app updates, or deep idle. This zero-dependency native `JobService` wakes up every
 * 6 hours to:
 *  1. Re-arm ALL enabled [SolRoutine] AlarmManager schedules via [SolRoutineScheduler.rescheduleAll].
 *  2. Detect any Goal/Routine that silently missed its scheduled window (`SolRoutineScheduler.isMissed`)
 *     and automatically dispatch a recovery run so multi-year autonomous tasks run for years without interruption!
 */
class SolRoutineWatchdogJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        val app = applicationContext as? SolNextApp ?: return false
        app.appScope.launch(Dispatchers.IO) {
            try {
                val now = System.currentTimeMillis()
                val routines = app.routineStore.routines.value
                for (r in routines) {
                    if (!r.enabled || SolRoutineStore.isHighRiskPrompt(r.prompt)) continue
                    if (SolRoutineScheduler.isMissed(r, now)) {
                        SolRoutineReceiver.dispatchRoutineRun(app, r, triggeredByWatchdog = true)
                    }
                }
                SolRoutineScheduler.rescheduleAll(app, app.routineStore.routines.value)
                runCatching { AssistantMemory.refresh(app) }
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true
}
