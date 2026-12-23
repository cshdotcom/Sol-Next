// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.kernel

import ai.sol.next.kernel.MobileExitPolicy.Cause
import ai.sol.next.kernel.MobileExitPolicy.Exit
import ai.sol.next.kernel.MobileExitPolicy.Protection
import ai.sol.next.kernel.MobileExitPolicy.Start
import org.junit.Assert.*
import org.junit.Test

class MobileExitPolicyTest {
    private val policy = MobileExitPolicy
    private val version = 1068
    private val now = 1_000_000L

    private fun exit(cause: Cause, age: Long = 2_000L, lifetime: Long = 1_000L, build: Int = version) =
        Exit(cause, now - age, Start(build, now - age - lifetime))
    private fun protect(vararg records: Exit) =
        policy.decide(records.toList(), version, now, false).protection

    @Test fun recognizesOnlyExplicitAndroidMemoryLimiterSignals() {
        assertEquals(Cause.LOW_MEMORY, policy.classify(3))
        assertEquals(Cause.MEMORY_LIMIT, policy.classify(17))
        assertEquals(Cause.MEMORY_LIMIT, policy.classify(13, "Killed [MemoryLimiter:AnonSwap]"))
        for (other in listOf(null, "MemoryLimiter", "MemoryLimiter:AnonSwapExtra", "otherMemoryLimiter:AnonSwap"))
            assertEquals(Cause.UNKNOWN, policy.classify(13, other))
        for (other in listOf(0, 2, 7, 14, 99))
            assertEquals(Cause.UNKNOWN, policy.classify(other, "MemoryLimiter:AnonSwap"))
    }

    @Test fun separatesCrashesFromAnrUserAndUpdate() {
        val expected = mapOf(4 to Cause.JAVA_CRASH, 5 to Cause.NATIVE_CRASH, 6 to Cause.NOT_RESPONDING,
            10 to Cause.USER_REQUESTED, 11 to Cause.USER_STOPPED, 16 to Cause.UPDATED)
        for ((code, cause) in expected) {
            assertEquals(cause, policy.classify(code))
            assertEquals(Protection.NONE, protect(exit(cause)))
        }
    }

    @Test fun validatesSummarySizeMagicVersionAndTime() {
        val bytes = policy.marker(version, now)
        assertEquals(16, bytes.size)
        assertEquals(Start(version, now), policy.readMarker(bytes))
        for (bad in listOf(null, ByteArray(16), bytes.drop(1).toByteArray(), bytes + 0.toByte(),
            policy.marker(0, now), policy.marker(version, -1), bytes.clone().apply { this[0] = 0 }))
            assertNull(policy.readMarker(bad))
    }

    @Test fun onlyRecentSameBuildMemoryExitSuppressesWarmup() {
        for (cause in listOf(Cause.LOW_MEMORY, Cause.MEMORY_LIMIT)) {
            assertEquals(Protection.MEMORY_PRESSURE, protect(exit(cause, age = 180_000L)))
            assertEquals(Protection.NONE, protect(exit(cause, age = 180_001L)))
            assertEquals(Protection.NONE, protect(exit(cause, age = -10L)))
            assertEquals(Protection.NONE, protect(exit(cause, lifetime = -10L)))
            assertEquals(Protection.NONE, protect(exit(cause, build = version - 1)))
            assertEquals(Protection.NONE, protect(exit(cause).copy(start = null)))
            assertEquals(Protection.NONE, protect(exit(cause), exit(Cause.UPDATED, age = 500L)))
        }
    }

    @Test fun twoConsecutiveColdStartCrashesInEitherOrderEnableProtection() {
        val last = exit(Cause.JAVA_CRASH, lifetime = 45_000L)
        val before = exit(Cause.NATIVE_CRASH, age = 100_000L, lifetime = 45_000L)
        assertEquals(Protection.CRASH_LOOP, protect(last, before))
        assertEquals(Protection.CRASH_LOOP, protect(before, last))
        assertEquals(Protection.NONE, protect(last, last))
        assertEquals(Protection.NONE, protect(last, exit(Cause.NATIVE_CRASH, age = 30_000L)))
        assertEquals(Protection.NONE, protect(last.copy(start = null), before))
        assertEquals(Protection.NONE, protect(exit(Cause.JAVA_CRASH, lifetime = 45_001L), before))
        assertEquals(Protection.NONE, protect(last, exit(Cause.JAVA_CRASH, age = 190_000L)))
        assertEquals(Protection.NONE, protect(last, exit(Cause.JAVA_CRASH, age = 100_000L, build = version - 1)))
    }

    @Test fun unknownOrManualOrAnrBreaksCrashStreak() {
        for (cause in listOf(Cause.UPDATED, Cause.NOT_RESPONDING, Cause.USER_REQUESTED,
            Cause.USER_STOPPED, Cause.UNKNOWN)) {
            val older = exit(Cause.NATIVE_CRASH, age = 40_000L)
            val middle = exit(cause, age = 15_000L)
            assertEquals(Protection.NONE, protect(exit(Cause.JAVA_CRASH), older, middle))
            assertEquals(Protection.NONE, protect(middle, older))
        }
    }

    @Test fun livePressureIsIndependentOfHistory() {
        assertFalse(policy.currentPressure(false, 1, 20))
        assertFalse(policy.currentPressure(true, 21, 20))
        assertFalse(policy.currentPressure(true, 0, 20))
        assertTrue(policy.currentPressure(true, 20, 20))
        assertEquals(Protection.NONE, protect())
        assertEquals(Protection.MEMORY_PRESSURE, policy.decide(emptyList(), version, now, true).protection)
        val decision = policy.decide(listOf(exit(Cause.UPDATED)), version, now, true)
        assertEquals(Cause.UPDATED, decision.cause)
        assertEquals(Protection.MEMORY_PRESSURE, decision.protection)
    }

    @Test fun backgroundingAndConflictingHistoryDoNotEnableProtection() {
        for (level in listOf(0, 5, 20, 40, 60, 80, 99)) assertFalse(policy.lowMemorySignal(level, false))
        assertTrue(policy.lowMemorySignal(10, false))
        assertTrue(policy.lowMemorySignal(15, false))
        assertTrue(policy.lowMemorySignal(80, true))
        assertEquals(Protection.NONE, protect(exit(Cause.LOW_MEMORY), exit(Cause.USER_REQUESTED)))
    }
}
