// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One short connection burst, followed by low-frequency readiness checks while eligible. */
internal class WirelessRecovery(
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    private val eligible: () -> Boolean,
    private val connect: suspend (isCurrent: () -> Boolean) -> Boolean,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val exhausted: () -> Unit = {},
    private val onActiveChanged: (Boolean) -> Unit = {},
    private val serviceReady: suspend (allowDiscovery: Boolean) -> Boolean,
    private val canWait: () -> Boolean = { true },
) {
    private var worker: Job? = null
    private var lastForegroundCheck: Long? = null
    private var active: CompletableDeferred<Unit>? = null
    @Volatile private var generation = 0L

    fun request(skipCooldown: Boolean = false) {
        val job = synchronized(this) {
            if (!eligible() || active != null) return
            // Ordinary network callbacks cannot reset backoff. A Settings return may replace
            // a sleeping worker or a slow readiness check, never an active connection.
            if (worker != null && !skipCooldown) return
            startLocked(burst = true)
        }
        job.start()
    }

    /** Wake a long passive wait after the user comes back. Repeated activity
     * resumes must neither interrupt a connection nor keep restarting its backoff. */
    fun onForeground() {
        val job = synchronized(this) {
            if (!eligible() || active != null) return
            val now = nowMs()
            val last = lastForegroundCheck
            if (worker != null && last != null && now - last in 0L until FOREGROUND_GAP_MS) return
            lastForegroundCheck = now
            startLocked(burst = worker == null, earlyProbe = true)
        }
        job.start()
    }

    /** Pairing succeeded but the local TLS service may still be starting. Do not
     * keep the pairing UI busy or try a second pairing. Only probe for readiness. */
    fun awaitService() {
        val job = synchronized(this) {
            if (!eligible() || active != null || worker != null) return
            startLocked(burst = false, earlyProbe = true)
        }
        job.start()
    }

    private fun startLocked(burst: Boolean, earlyProbe: Boolean = false): Job {
        val ticket = ++generation
        worker?.cancel()
        return scope.launch(start = CoroutineStart.LAZY) {
            val current = { isActive && generation == ticket }
            suspend fun tryConnect(): Boolean = try {
                connect(current)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (burst) {
                for (waitMs in RETRY_DELAYS_MS) {
                    sleep(waitMs)
                    if (!current() || !eligible()) return@launch
                    if (tryConnect() || !current() || !eligible()) return@launch
                }
            }
            var interval = if (earlyProbe) POST_PAIR_CHECK_MS else INITIAL_CHECK_MS
            var nextDiscovery = 0L
            while (current()) {
                synchronized(this@WirelessRecovery) {
                    if (!current() || !eligible()) return@launch
                    if (active != null) {
                        exhausted()
                        setActiveLocked(false)
                    }
                }
                if (!canWait()) return@launch
                sleep(interval)
                interval = (interval * 2).coerceAtMost(MAX_CHECK_MS)
                if (!current() || !eligible() || !canWait()) return@launch
                val allowDiscovery = nowMs() >= nextDiscovery
                if (allowDiscovery) {
                    // Some ROMs advertise the TLS endpoint after pairing has closed.
                    // Permit a small readiness window before returning to normal backoff.
                    nextDiscovery = nowMs() + if (earlyProbe && interval <= 16_000L) interval else DISCOVERY_INTERVAL_MS
                }
                val ready = try {
                    serviceReady(allowDiscovery)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (!ready) continue
                synchronized(this@WirelessRecovery) {
                    if (!current() || !eligible() || !canWait()) return@launch
                    setActiveLocked(true)
                }
                // A later service announcement warrants one attempt, not another burst.
                if (tryConnect()) return@launch
            }
        }.also { started ->
            worker = started
            if (burst) setActiveLocked(true)
            started.invokeOnCompletion {
                synchronized(this@WirelessRecovery) {
                    if (worker === started) {
                        worker = null
                        setActiveLocked(false)
                    }
                }
            }
        }
    }

    private fun setActiveLocked(value: Boolean) {
        if (value == (active != null)) return
        val previous = active
        active = if (value) CompletableDeferred() else null
        onActiveChanged(value)
        previous?.complete(Unit)
    }

    /** Join only the connection, never the subsequent passive wait. */
    suspend fun joinIfActive(): Boolean {
        val attempt = synchronized(this) { active } ?: return false
        attempt.await()
        return true
    }

    /** Manual work takes priority even when a readiness check is already in progress. */
    @Synchronized
    fun pauseWaiting(): Long? {
        if (worker == null || active != null) return null
        invalidate()
        return generation
    }

    fun resumeWaiting(ticket: Long) {
        val job = synchronized(this) {
            if (generation != ticket || worker != null || !eligible()) return
            startLocked(burst = false)
        }
        job.start()
    }

    fun invalidate() {
        val previous = synchronized(this) {
            generation++
            val old = worker
            worker = null
            setActiveLocked(false)
            old
        }
        previous?.cancel()
    }

    private companion object {
        val RETRY_DELAYS_MS = longArrayOf(600L, 1_800L, 4_500L)
        const val FOREGROUND_GAP_MS = 20_000L
        const val POST_PAIR_CHECK_MS = 2_000L
        const val INITIAL_CHECK_MS = 30_000L
        const val MAX_CHECK_MS = 15 * 60_000L
        const val DISCOVERY_INTERVAL_MS = 5 * 60_000L
    }
}
