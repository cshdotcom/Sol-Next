package ai.sol.next.bg

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

/** One monotonic budget per observation, including time spent asking the producer for a frame. */
internal class VirtualFrameWait(
    timeoutMs: Long,
    private val nowMs: () -> Long,
) {
    private val start = nowMs()
    private val deadline = start + timeoutMs.coerceIn(0L, 5_000L)

    fun remaining(limitMs: Long = Long.MAX_VALUE): Long =
        (deadline - nowMs()).coerceAtLeast(0L).coerceAtMost(limitMs.coerceAtLeast(0L))

    fun untilElapsed(elapsedMs: Long): Long = remaining(start + elapsedMs - nowMs())

    /** StateFlow checks the current value on subscription, including a frame published during the drain. */
    suspend fun await(
        sequence: StateFlow<Long>,
        limitMs: Long = Long.MAX_VALUE,
        ready: () -> Boolean,
    ): Boolean {
        if (ready()) return true
        val timeout = remaining(limitMs)
        if (timeout == 0L) return false
        return withTimeoutOrNull(timeout) { sequence.first { ready() } } != null || ready()
    }

    // Frames are wakeups only. Limit rapid animation bursts and retain
    // a fallback for static windows that never post another frame.
    suspend fun awaitForegroundRetry(sequence: StateFlow<Long>, observed: Long) {
        kotlinx.coroutines.delay(untilElapsed(40L))
        await(sequence, untilElapsed(100L)) { sequence.value != observed }
    }

    /** Frames wake the caller for a new check, never authorize a launch on their own. */
    suspend fun awaitPaintRetry(sequence: StateFlow<Long>, observed: Long, splashMs: Long) {
        val budget = remaining(32L)
        if (splashMs > 0L) {
            // Nothing can pass the splash check yet. A static first frame may be the last.
            kotlinx.coroutines.delay(minOf(splashMs, budget))
            return
        }
        // Bound retries when the GPU republishes an unchanged texture after a drain.
        val debounce = minOf(8L, budget)
        kotlinx.coroutines.delay(debounce)
        await(sequence, budget - debounce) { sequence.value != observed }
    }

    companion object {
        fun fresh(
            active: Boolean, frameMs: Long, actionMs: Long, ageMs: Long, maxAgeMs: Long,
            requireDelta: Boolean, previousHash: Long, hash: Long,
        ): Boolean = active && frameMs > 0L && frameMs >= actionMs && ageMs <= maxAgeMs &&
            (!requireDelta || (previousHash != 0L && hash != 0L && hash != previousHash))
    }
}

/** A stuck Binder probe must neither pin an observing coroutine nor enqueue more probes. */
internal class VirtualFrameProbe(dispatcher: CoroutineDispatcher) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var pending: Deferred<*>? = null

    @Synchronized
    fun <T> start(probe: () -> T): Deferred<T>? {
        if (!scope.isActive || pending?.isCompleted == false) return null
        return scope.async { probe() }.also { pending = it }
    }

    fun close() = scope.cancel()
}
