// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class MobileScreenOwnerTest {
    private val a = MobileScreenOwner("alice@1", "thread-a")
    private val b = a.copy(thread = "thread-b")

    @Test fun otherConversationAndAnonymousReadCannotStealOrRenew() {
        var changes = 0
        val lease = MobileScreenLease { changes++ }
        assertTrue(lease.bind(a, 1, false, a.account))
        assertTrue(lease.bind(a.copy(), 2, false, a.account))
        assertFalse(lease.bind(b, 3, false, a.account))
        assertFalse(lease.available(null, 4, false, a.account))
        assertEquals(2L, lease.lastUse)
        assertEquals(1, changes)
        assertEquals(a, lease.current(5, false, a.account))
        lease.clear()
        assertEquals(2, changes)
        assertTrue(lease.bind(b, 6, false, a.account))
    }

    @Test fun leaseExpiresOnlyAfterIdleWithNoJobOrFrameTicket() {
        val lease = MobileScreenLease()
        assertTrue(lease.bind(a, 0, false, a.account))
        assertFalse(lease.bind(b, MobileScreenLease.IDLE_MS - 1, false, a.account))
        assertFalse(lease.bind(b, MobileScreenLease.IDLE_MS, true, a.account))
        assertTrue(lease.bind(b, MobileScreenLease.IDLE_MS + 1, false, a.account))
    }

    @Test fun lateJobCompletionCannotRenewOrReviveAfterTakeover() {
        val lease = MobileScreenLease()
        assertTrue(lease.bind(a, 0, false, a.account))
        lease.finish(a, MobileScreenLease.IDLE_MS, a.account)
        assertEquals(a, lease.current(MobileScreenLease.IDLE_MS + 1, false, a.account))
        lease.clear()
        lease.finish(a, MobileScreenLease.IDLE_MS + 2, a.account)
        assertNull(lease.current(MobileScreenLease.IDLE_MS + 3, false, a.account))
    }

    @Test fun accountSwitchInvalidatesEvenBusyLeaseAndRejectsStaleCaller() {
        val lease = MobileScreenLease()
        val next = a.copy(account = "alice@2")
        assertTrue(lease.bind(a, 1, false, a.account))
        assertNull(lease.current(2, true, next.account))
        assertTrue(lease.bind(next, 3, false, next.account))
        assertFalse(lease.bind(a, 4, false, next.account))
        assertEquals(next, lease.current(5, false, next.account))
    }
}
