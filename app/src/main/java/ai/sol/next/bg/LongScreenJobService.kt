// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.SolNextApp
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Only wake-up times go to Android. The account, checkpoints and claims belong to longScreenTasks. */
class LongScreenJobService : JobService() {
    // All lifecycle callbacks and completion decisions run on the main thread.
    private val workers = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val id = params.jobId
        if (!plans.begin(id)) return false
        val app = application as SolNextApp
        val worker = app.appScope.launch(Dispatchers.Main.immediate, start = CoroutineStart.LAZY) {
            var retry = true
            try {
                withContext(Dispatchers.IO) { app.longScreenTasks.runDue() }
                retry = false
            } catch (_: Exception) {
                // An OS stop removes this worker first. Other failures use platform backoff.
            } finally {
                if (workers[id] === coroutineContext[Job]) {
                    workers.remove(id)
                    try {
                        jobFinished(params, retry)
                    } finally {
                        release(id)
                    }
                }
            }
        }
        workers[id] = worker
        worker.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val worker = workers.remove(params.jobId) ?: return false
        worker.cancel()
        return release(params.jobId)
    }

    override fun onDestroy() {
        val unfinished = workers.toMap()
        workers.clear()
        for ((id, worker) in unfinished) {
            worker.cancel()
            release(id)
        }
        super.onDestroy()
    }

    private fun release(id: Int): Boolean {
        if (!plans.end(id)) return true
        val app = application as SolNextApp
        app.appScope.launch(Dispatchers.IO) {
            plans.flush(id) { jobId, next -> applyJob(app, jobId, next) }
        }
        return false
    }

    companion object {
        private const val PERIOD_MS = 15L * 60_000L
        private const val NEXT_AT = "nextAtMs"
        private val plans = LongScreenJobPlan()

        /** Call after committing the next due time. Null disarms both jobs. */
        fun schedule(context: Context, nextAtMs: Long?): Boolean =
            plans.update(nextAtMs) { id, next -> applyJob(context.applicationContext, id, next) }

        private fun applyJob(context: Context, id: Int, next: Long?): Boolean = runCatching {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
            val component = ComponentName(context, LongScreenJobService::class.java)
            val previous = scheduler.getPendingJob(id)
            if (previous != null && previous.service != component) return false
            if (next == null) {
                if (previous != null) scheduler.cancel(id)
                true
            } else {
                val periodic = id == LongScreenJobPlan.WATCHDOG
                if (previous != null && previous.isPersisted && previous.isPeriodic == periodic &&
                    (if (periodic) previous.intervalMillis == PERIOD_MS else previous.extras.getLong(NEXT_AT, -1L) == next)
                ) return true
                val job = JobInfo.Builder(id, component).setPersisted(true)
                if (periodic) {
                    job.setPeriodic(PERIOD_MS)
                } else {
                    val delay = (next - System.currentTimeMillis()).coerceAtLeast(0L)
                    job.setExtras(PersistableBundle().apply { putLong(NEXT_AT, next) })
                        .setMinimumLatency(delay)
                        .setOverrideDeadline(delay + 30_000L)
                }
                scheduler.schedule(job.build()) == JobScheduler.RESULT_SUCCESS
            }
        }.getOrDefault(false)
    }
}

/** Replacing the ID currently running would cancel runDue before it can commit its receipt.
 * Keep the last request per running job. A newer update supersedes a queued flush. */
internal class LongScreenJobPlan {
    private val running = mutableSetOf<Int>()
    private val pending = mutableMapOf<Int, Long?>()

    @Synchronized fun begin(id: Int): Boolean = (id == WATCHDOG || id == NEXT) && running.add(id)

    @Synchronized fun update(next: Long?, submit: (Int, Long?) -> Boolean): Boolean {
        var accepted = true
        for (id in intArrayOf(WATCHDOG, NEXT)) {
            if (id in running) {
                pending[id] = next
            } else {
                pending.remove(id)
                if (!submit(id, next)) accepted = false
            }
        }
        return accepted
    }

    @Synchronized fun end(id: Int): Boolean = running.remove(id) && id in pending

    @Synchronized fun flush(id: Int, submit: (Int, Long?) -> Boolean) {
        if (id !in running && id in pending) submit(id, pending.remove(id))
    }

    companion object {
        const val WATCHDOG = 0x501951
        const val NEXT = 0x501952
    }
}
