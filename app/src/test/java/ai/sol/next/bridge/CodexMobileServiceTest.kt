// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CodexMobileServiceTest {
    private val login = "alice@1"

    // Retain callbacks after shutdown to simulate a late reader on an old pipe.
    private class Host(
        index: Int,
        val status: (String) -> Unit,
        val ready: (CodexMobileHost.Endpoint) -> Unit,
        val busy: (Boolean) -> Unit,
    ) {
        val endpoint = CodexMobileHost.Endpoint(12300 + index, "test", "local", File("."), byteArrayOf())
        val exit = CompletableDeferred<Unit>()
        var shutdownMs = 0L
        var closing = false
        var closed = false

        suspend fun run() {
            try {
                ready(endpoint)
                exit.await()
            } finally {
                closing = true
                if (shutdownMs > 0) withContext(NonCancellable) { delay(shutdownMs) }
                closed = true
            }
        }
    }

    private inner class Fixture(private val test: TestScope) {
        var owner: String? = login
        val hosts = mutableListOf<Host>()
        val leases = mutableListOf<Pair<String, Boolean>>()
        val service = CodexMobileService(
            test.backgroundScope,
            { owner },
            { key, active -> leases.add(key to active) },
            { status, ready, busy ->
                val host = Host(hosts.size, status, ready, busy)
                hosts.add(host)
                host.run()
            },
        )
        val state get() = service.state.value

        fun attach(user: String = login): Host {
            service.attach(user)
            test.runCurrent()
            return hosts.last()
        }
    }

    @Test fun activeTurnOutlivesLastWindowAndReattachesWithoutASecondProcess() = runTest {
        val f = Fixture(this)
        val host = f.attach()
        host.busy(true)
        host.busy(true)
        val token = f.leases.single().first
        assertTrue(f.state.busy)
        assertFalse(f.service.reconnect(login))
        f.service.detach(login)
        advanceTimeBy(3_600_000)
        runCurrent()
        assertSame(host, f.attach())
        assertSame(host.endpoint, f.state.endpoint)
        assertFalse(host.closing)
        assertEquals(1, f.hosts.size)
        host.busy(false)
        host.busy(false)
        assertEquals(listOf(token to true, token to false), f.leases)
        assertFalse(f.state.busy)
        assertTrue(f.service.reconnect(login))
        runCurrent()
        assertTrue(host.closed)
        assertEquals(2, f.hosts.size)
        assertSame(f.hosts.last().endpoint, f.state.endpoint)
    }

    @Test fun onlyTheLastDetachedClientStartsTheFifteenSecondIdleWindow() = runTest {
        val f = Fixture(this)
        val host = f.attach()
        f.attach()
        f.service.detach(login)
        advanceTimeBy(60_000)
        runCurrent()
        assertFalse(host.closing)
        f.service.detach(login)
        advanceTimeBy(14_999)
        runCurrent()
        assertFalse(host.closing)
        assertSame(host, f.attach())
        advanceTimeBy(1)
        runCurrent()
        assertFalse(host.closing)
        f.service.detach(login)
        advanceTimeBy(15_000)
        runCurrent()
        assertTrue(host.closed)
        assertNull(f.state.endpoint)
        assertTrue(f.leases.isEmpty())
        assertNotSame(host, f.attach())
    }

    @Test fun delayedTurnStartCancelsExpiryAndCompletionStartsAFreshGracePeriod() = runTest {
        val f = Fixture(this)
        val host = f.attach()
        f.service.detach(login)
        advanceTimeBy(14_999)
        host.busy(true)
        advanceTimeBy(90_000)
        runCurrent()
        assertFalse(host.closing)
        host.busy(false)
        advanceTimeBy(14_999)
        runCurrent()
        assertFalse(host.closing)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(host.closed)
        assertNull(f.state.endpoint)
        assertEquals(listOf(true, false), f.leases.map { it.second })
    }

    @Test fun explicitStopReleasesExactlyTheHeldTokenAndLateCallbacksCannotAffectAReconnect() = runTest {
        val f = Fixture(this)
        val old = f.attach()
        old.busy(true)
        val token = f.leases.single().first
        f.service.stop()
        f.service.stop()
        runCurrent()
        assertTrue(old.closed)
        assertFalse(f.state.busy)
        assertNull(f.state.endpoint)
        assertNotNull(f.state.failure)
        assertEquals(listOf(token to true, token to false), f.leases)
        assertTrue(f.service.reconnect(login))
        runCurrent()
        val replacement = f.hosts.last()
        replacement.status("ready")
        replacement.busy(true)
        val freshToken = f.leases.last().first
        assertNotEquals(token, freshToken)
        val stable = f.state
        old.status("stale")
        old.ready(old.endpoint)
        old.busy(false)
        old.busy(true)
        assertEquals(stable, f.state)
        assertSame(replacement.endpoint, f.state.endpoint)
        assertEquals(3, f.leases.size)
        replacement.busy(false)
        assertEquals(freshToken to false, f.leases.last())
    }

    @Test fun sameUidNewLoginRejectsThePreviousEndpointAndDetach() = runTest {
        val f = Fixture(this)
        val old = f.attach()
        old.busy(true)
        f.owner = "alice@2"
        f.service.attach(login)
        assertFalse(f.service.reconnect(login))
        val replacement = f.attach("alice@2")
        assertTrue(old.closed)
        assertNotSame(old, replacement)
        assertEquals("alice@2", f.state.owner)
        assertEquals(listOf(true, false), f.leases.map { it.second })
        old.busy(true)
        old.ready(old.endpoint)
        f.service.detach(login)
        advanceTimeBy(60_000)
        runCurrent()
        assertFalse(replacement.closing)
        assertSame(replacement.endpoint, f.state.endpoint)
        assertFalse(f.state.busy)
        f.owner = null
        // The host's session owner observer closes the local process at logout.
        replacement.exit.complete(Unit)
        runCurrent()
        assertNull(f.state.owner)
        assertNull(f.state.endpoint)
        assertFalse(f.service.reconnect("alice@2"))
    }

    @Test fun aDisconnectedReaderCannotReviveItsEndpointOrTakeAnotherLease() = runTest {
        val f = Fixture(this)
        val host = f.attach()
        host.busy(true)
        host.exit.complete(Unit)
        runCurrent()
        val disconnected = f.state
        assertNull(disconnected.endpoint)
        assertNotNull(disconnected.failure)
        host.status("late")
        host.ready(host.endpoint)
        host.busy(false)
        host.busy(true)
        assertEquals(disconnected, f.state)
        assertEquals(listOf(true, false), f.leases.map { it.second })
    }

    @Test fun reconnectDuringTeardownCannotOvertakeTheOldProcess() = runTest {
        val f = Fixture(this)
        val first = f.attach()
        first.shutdownMs = 2_000
        assertTrue(f.service.reconnect(login))
        runCurrent()
        assertTrue(first.closing)
        f.service.reconnect(login)
        advanceTimeBy(1_999)
        runCurrent()
        assertEquals(1, f.hosts.size)
        assertNull(f.state.endpoint)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(first.closed)
        assertEquals(2, f.hosts.size)
        assertSame(f.hosts.last().endpoint, f.state.endpoint)
    }

    @Test fun reconnectAfterTheLastWindowClosesCannotLeaveAnIdleHostRunning() = runTest {
        val f = Fixture(this)
        f.attach()
        f.service.detach(login)
        assertFalse(f.service.reconnect(login))
        advanceTimeBy(15_000)
        runCurrent()
        assertEquals(1, f.hosts.size)
        assertTrue(f.hosts.all { it.closed })
        assertNull(f.state.endpoint)
    }
}
