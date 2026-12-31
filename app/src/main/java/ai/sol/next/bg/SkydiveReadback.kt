// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A frame/event can advance a read, never an input. Keep the original timer
 * checkpoint when the early read is inconclusive. At most one extra read per
 * interval, even if the foreground app is animating at 144 Hz.
 */
internal class SkydiveReadback(
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val changed: suspend (Long) -> Boolean,
) {
    suspend fun <T : Any> checkAfter(intervalMs: Long, read: () -> T?): T? {
        currentCoroutineContext().ensureActive()
        val started = now()
        val deadline = started + intervalMs
        if (intervalMs >= 16L && changed(intervalMs)) {
            val coalesce = started + 8L - now()
            if (coalesce > 0L) sleep(coalesce)
            if (deadline - now() >= 8L) {
                currentCoroutineContext().ensureActive()
                read()?.let { return it }
            }
        }
        val rest = deadline - now()
        if (rest > 0L) sleep(rest)
        currentCoroutineContext().ensureActive()
        return read()
    }

    companion object {
        fun frames(sequence: StateFlow<Long>): SkydiveReadback {
            var previous = sequence.value
            return SkydiveReadback { budget ->
                val next = withTimeoutOrNull(budget) { sequence.first { it != previous } }
                if (next != null) previous = next
                next != null
            }
        }

        fun mainWindow(pkg: String) = SkydiveReadback { budget ->
            pkg.isNotBlank() && withTimeoutOrNull(budget) {
                ai.sol.next.os.SolOsAccessibilityService.uiEvents.first {
                    it.displayId == 0 && it.pkg == pkg
                }
            } != null
        }
    }
}
