// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

/**
 * Local monotonic times only. Retain neither screen data nor task/session identifiers.
 * One timer per job. A repeated inspect must not move the start of its first wait.
 */
internal class MobileScreenTiming(
    private val nowNs: () -> Long = System::nanoTime,
    private val emit: (String) -> Unit = { android.util.Log.i("SolScreenTiming", it) },
) {
    enum class Path { SINGLE, BATCH, PINNED }
    private var sentAt: Long? = null
    private var path: Path? = null
    @Volatile private var finished = false

    fun delivered(via: Path) {
        if (finished) return
        synchronized(this) {
            if (finished || sentAt != null) return
            sentAt = nowNs()
            path = via
        }
    }

    fun accepted() {
        if (finished) return
        val line = synchronized(this) {
            if (finished) return
            finished = true
            val start = sentAt ?: return
            "path=${path?.name} cli_first_command_ms=${millis(nowNs() - start)}"
        }
        write(line)
    }

    // Measure from the IO worker requesting the allocation lock through admission.
    // Includes display setup or restoration, but never the model's next decision.
    private var queuedAt = 0L
    private var lockedAt: Long? = null
    fun queued() { queuedAt = nowNs() }
    fun acquired() { lockedAt = nowNs() }
    fun allocated() {
        val lock = lockedAt ?: return
        write("allocation_queue_ms=${millis(lock - queuedAt)} allocation_ms=${millis(nowNs() - lock)}")
    }

    private fun millis(ns: Long) = ns.coerceAtLeast(0L) / 1_000_000L

    private fun write(line: String) {
        try { emit(line) } catch (_: RuntimeException) { /* Diagnostics cannot fail an accepted command. */ }
    }
}
