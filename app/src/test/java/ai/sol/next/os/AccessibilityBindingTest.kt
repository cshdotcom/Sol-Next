// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.os

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AccessibilityBindingTest {
    @Test fun lateDestructionDoesNotDisconnectReplacement() {
        val b = AccessibilityBinding<Any>()
        val old = Any()
        val fresh = Any()
        b.bind(old)
        val ticket = checkNotNull(b.ticket(old))
        b.bind(fresh)
        assertFalse(b.unbind(old))
        assertFalse(b.current(ticket))
        assertTrue(b.connected.value)
        assertSame(fresh, b.service)
        assertTrue(b.unbind(fresh))
        assertFalse(b.unbind(fresh))
        assertFalse(b.connected.value)
        assertNull(b.service)
    }

    @Test fun sameServiceReconnectInvalidatesPendingGestureWithoutReplay() = runBlocking {
        val b = AccessibilityBinding<Any>()
        val owner = Any()
        b.bind(owner)
        val ticket = checkNotNull(b.ticket(owner))
        var sends = 0
        val result = AccessibilityTouchPlan.awaitPhase(40L, { 1L }, { b.current(ticket) },
            send = { accepted ->
                sends++
                accepted()
                b.bind(owner)
                true
            }, wait = { fail("stale gesture") })
        assertFalse(result)
        assertEquals(1, sends)
        assertTrue(b.current(checkNotNull(b.ticket(owner))))
    }

    @Test fun waitersWakeOnConnectAndCancellationDoesNotOwnTheBinding() = runBlocking {
        val b = AccessibilityBinding<Any>()
        val owner = Any()
        assertNull(b.await(1))
        val waits = List(12) { async(start = CoroutineStart.UNDISPATCHED) { b.await(2000) } }
        waits.first().cancelAndJoin()
        b.bind(owner)
        waits.drop(1).forEach { assertSame(owner, it.await()) }
        assertSame(owner, b.await(0))
        assertTrue(b.unbind(owner))
        assertNull(b.await(0))
    }

    @Test fun samePackageOnTwoScreensNeverNeedsACrossProcessLookupWhenDisplayIsKnown() {
        assertTrue(onPhoneDisplay(0) { error("known display") })
        assertFalse(onPhoneDisplay(9) { error("known display") })
        assertFalse(onPhoneDisplay(-1) { true })
        assertTrue(onPhoneDisplay(-1) { false })
    }
}
