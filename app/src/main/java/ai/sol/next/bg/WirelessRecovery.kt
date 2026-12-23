// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One short recovery burst per outage. No timer remains running during cooldown. */
internal class WirelessRecovery(
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    private val eligible: () -> Boolean,
    private val connect: suspend (isCurrent: () -> Boolean) -> Boolean,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val exhausted: () -> Unit = {},
) {
    private var worker: Job? = null
    @Volatile private var generation = 0L
    private var nextAttemptMs = 0L

    fun request() {
        if (!eligible()) return
        val job = synchronized(this) {
            if (worker?.isCompleted == false || nowMs() < nextAttemptMs) return
            val ticket = ++generation
            scope.launch(start = CoroutineStart.LAZY) {
                // A blocking platform call may return after cancellation. The owner also
                // checks this ticket while holding the connection mutex and before launch.
                val current = { isActive && generation == ticket }
                for (waitMs in RETRY_DELAYS_MS) {
                    sleep(waitMs)
                    if (!current() || !eligible()) return@launch
                    val connected = try {
                        connect(current)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                    if (connected || !current() || !eligible()) return@launch
                }
                synchronized(this@WirelessRecovery) {
                    if (!current()) return@launch
                    nextAttemptMs = nowMs() + 30_000L
                }
                if (current() && eligible()) exhausted()
            }.also { worker = it }
        }
        job.start()
    }

    fun invalidate() {
        val previous = synchronized(this) {
            generation++
            nextAttemptMs = 0L
            worker.also { worker = null }
        }
        previous?.cancel()
    }

    private companion object {
        val RETRY_DELAYS_MS = longArrayOf(600L, 1_800L, 4_500L)
    }
}
