// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.kernel

import java.nio.ByteBuffer

/** No exception message, trace, Android exit description or account data is retained. */
internal object MobileExitPolicy {
    enum class Cause {
        UNKNOWN, LOW_MEMORY, MEMORY_LIMIT, JAVA_CRASH, NATIVE_CRASH, NOT_RESPONDING,
        USER_REQUESTED, USER_STOPPED, UPDATED,
    }
    enum class Protection { NONE, MEMORY_PRESSURE, CRASH_LOOP }
    data class Decision(val cause: Cause = Cause.UNKNOWN, val protection: Protection = Protection.NONE)
    data class Start(val version: Int, val atMs: Long)
    data class Exit(val cause: Cause, val atMs: Long, val start: Start?)

    private const val MARK = 0x43474731
    private const val RECENT_MS = 180_000L
    private const val EARLY_MS = 45_000L
    private val limiter = Regex("""(?:^|[^A-Za-z0-9_])MemoryLimiter:AnonSwap(?:$|[^A-Za-z0-9_])""")

    // Stable platform reason codes. API 37.2 added 17 after the project's compile SDK.
    fun classify(reason: Int, description: String? = null): Cause = when (reason) {
        3 -> Cause.LOW_MEMORY
        4 -> Cause.JAVA_CRASH
        5 -> Cause.NATIVE_CRASH
        6 -> Cause.NOT_RESPONDING
        10 -> Cause.USER_REQUESTED
        11 -> Cause.USER_STOPPED
        13 -> if (description != null && limiter.containsMatchIn(description)) Cause.MEMORY_LIMIT else Cause.UNKNOWN
        16 -> Cause.UPDATED
        17 -> Cause.MEMORY_LIMIT
        else -> Cause.UNKNOWN // Includes SIGKILL, which has multiple possible causes.
    }

    // 16 bytes in Android's own process state, with no disk or network write by the app.
    fun marker(version: Int, atMs: Long): ByteArray =
        ByteBuffer.allocate(16).putInt(MARK).putInt(version).putLong(atMs).array()

    fun readMarker(value: ByteArray?): Start? {
        if (value == null || value.size != 16) return null
        val input = ByteBuffer.wrap(value)
        if (input.int != MARK) return null
        return Start(input.int, input.long).takeIf { it.version > 0 && it.atMs > 0L }
    }

    fun currentPressure(lowMemory: Boolean, available: Long, threshold: Long): Boolean =
        lowMemory && available > 0 && available <= threshold

    // Android trim constants RUNNING_LOW and RUNNING_CRITICAL. Other callbacks
    // include ordinary app backgrounding and cannot establish pressure alone.
    fun lowMemorySignal(level: Int, lowMemory: Boolean): Boolean = lowMemory || level == 10 || level == 15

    fun decide(records: List<Exit>, version: Int, startMs: Long, pressure: Boolean): Decision {
        val ordered = records.sortedByDescending { it.atMs }
        val latest = ordered.firstOrNull()
        if (pressure) return Decision(latest?.cause ?: Cause.UNKNOWN, Protection.MEMORY_PRESSURE)
        if (latest == null) return Decision()
        val normal = Decision(latest.cause)
        if (ordered.getOrNull(1)?.atMs == latest.atMs) return Decision()
        if (startMs <= 0 || version <= 0) return normal
        fun confirmed(exit: Exit): Boolean = exit.start?.let { stamp ->
            stamp.atMs > 0 && stamp.version == version && stamp.atMs <= exit.atMs && exit.atMs <= startMs &&
                startMs - exit.atMs <= RECENT_MS
        } == true
        if (!confirmed(latest)) return normal
        if (latest.cause == Cause.LOW_MEMORY || latest.cause == Cause.MEMORY_LIMIT)
            return Decision(latest.cause, Protection.MEMORY_PRESSURE)

        fun earlyCrash(exit: Exit): Boolean {
            val stamp = exit.start ?: return false
            return (exit.cause == Cause.JAVA_CRASH || exit.cause == Cause.NATIVE_CRASH) &&
                confirmed(exit) && exit.atMs - stamp.atMs <= EARLY_MS
        }
        val previous = ordered.getOrNull(1) ?: return normal
        if (!earlyCrash(latest) || !earlyCrash(previous)) return normal
        // Distinct, consecutive main-process starts. Never skip an intervening manual stop.
        if (previous.atMs >= (latest.start?.atMs ?: return normal)) return normal
        return Decision(latest.cause, Protection.CRASH_LOOP)
    }
}
