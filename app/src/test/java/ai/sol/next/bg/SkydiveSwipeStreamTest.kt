// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SolTouchTimeline.Path
import ai.sol.next.bg.SolTouchTimeline.Plan
import ai.sol.next.bg.SolTouchTimeline.Point
import org.junit.Assert.*
import org.junit.Test

class SkydiveSwipeStreamTest {
    private fun path(end: Long = 8L) = Plan(0, listOf(Path(listOf(
        Point(0f, 0f, 0L), Point(50f, 80f, 4L), Point(100f, 10f, end),
    ))))

    @Test fun noReplayOnRejectedOrLostGuardedReceipt() {
        var attempts = 0
        val stream = SkydiveSwipeStream({ fail() }) { _, _, _ -> fail("unexpected legacy replay") }
        assertFalse(stream.dispatch(path(), { true }, true, { error("unexpected probe") }, {
            attempts++
            false
        }, { error("unexpected clock") }))
        assertEquals(1, attempts)
    }

    @Test fun longStrokeNegotiatesBeforeDownAndChecksOwnershipAgain() {
        var current = true
        var attempts = 0
        val stream = SkydiveSwipeStream({ fail() }) { _, _, _ -> fail("unexpected fallback") }
        assertFalse(stream.dispatch(path(4_518), { current }, true, { current = false; true },
            { attempts++; true }, { 120 }))
        assertTrue(stream.dispatch(path(4_518), { true }, true, { true }, { attempts++; true }, { 120 }))
        assertEquals(1, attempts)
    }

    @Test fun oldHelperDeliversEachCornerAndOnlyOneUp() {
        val sent = mutableListOf<Triple<Int, Float, Float>>()
        val stream = SkydiveSwipeStream({ fail() }) { state, x, y -> sent += Triple(state, x, y) }
        assertTrue(stream.dispatch(path(), { true }, false, { error("old helper") },
            { error("guarded route") }, { 60 }))
        assertEquals(listOf(Triple(0, 0f, 0f), Triple(1, 50f, 80f), Triple(2, 100f, 10f)), sent)
    }

    @Test fun oldGuardWithShortLimitCancelsDuringLongDragWithoutUp() {
        var current = true
        val sent = mutableListOf<Int>()
        val stream = SkydiveSwipeStream({ fail() }) { state, _, _ ->
            sent += state
            if (state == 1) current = false
        }
        assertFalse(stream.dispatch(path(4_518), { current }, true, { false },
            { error("old guard must not receive overlong packets") }, { 60 }))
        assertEquals(listOf(0, 1, 3), sent)
    }

    @Test fun manualHandoffCancelsOldFingerBeforeNewDownAndDoesNotCancelSuccessor() {
        val sent = mutableListOf<Int>()
        var drain: (() -> Unit)? = null
        lateinit var stream: SkydiveSwipeStream
        stream = SkydiveSwipeStream({ sent += 5 }) { state, _, _ ->
            sent += state
            if (state == 0) assertTrue(stream.input.handoff { drain = it; true })
        }
        assertFalse(stream.dispatch(path(), { true }, false, { false }, { false }, { 60 }))
        assertNull(stream.input.start())
        checkNotNull(drain).invoke()
        sent += 4
        assertEquals(listOf(0, 3, 4), sent)
        val next = checkNotNull(stream.input.start())
        assertTrue(next.send { true })
        next.close()
        assertEquals(listOf(0, 3, 4, 5), sent)
    }

    @Test fun failedDownAndCancelDoNotStrandTheDisplayLease() {
        val sent = mutableListOf<Int>()
        val stream = SkydiveSwipeStream({ fail() }) { state, _, _ ->
            sent += state
            error("lost transport")
        }
        assertTrue(runCatching { stream.dispatch(path(), { true }, false, { false }, { false }, { 60 }) }.isFailure)
        assertEquals(listOf(0, 3), sent)
        checkNotNull(stream.input.start()).close()
    }

    @Test fun invalidOrAlreadyRevokedInputDoesNotStart() {
        val stream = SkydiveSwipeStream({ fail() }) { _, _, _ -> fail() }
        assertFalse(stream.dispatch(path(), { false }, true, { true }, { error("unexpected send") }, { 60 }))
        assertFalse(stream.dispatch(path(12_001), { true }, true, { true }, { error("unexpected send") }, { 60 }))
        val other = checkNotNull(stream.input.start())
        assertFalse(stream.dispatch(path(), { true }, false, { false }, { false }, { 60 }))
        other.close()
    }

    @Test fun fastHandbackCannotReviveARevokedGuardedSequence() {
        val stream = SkydiveSwipeStream({ fail() }) { _, _, _ -> fail() }
        var calls = 0
        assertFalse(stream.dispatch(path(), { true }, true, { false }, { valid ->
            calls++
            assertTrue(valid())
            var drain: (() -> Unit)? = null
            assertTrue(stream.input.handoff { drain = it; true })
            checkNotNull(drain).invoke()
            assertFalse(valid())
            valid()
        }, { 60 }))
        assertEquals(1, calls)
        checkNotNull(stream.input.start()).close()
    }
}
