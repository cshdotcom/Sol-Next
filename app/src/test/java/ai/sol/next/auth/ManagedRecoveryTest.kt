// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ManagedRecoveryTest {
    @Test fun aSlowPhoneAndAClockChangeCannotInvalidateOrExtendTheGrant() {
        val server = 1_800_000_000_000L
        val phone = server - 8 * 60_000
        var ticks = 20_021L
        val now = ManagedTicketClock(server, 20_000, phone) { ticks }
        val reply = buildJsonObject {
            put("ticket", "go_mt_" + "cd".repeat(32))
            put("model", "go-assistant")
            put("expires_at_ms", server + 300_800)
        }
        val wire = SolModelServiceProtocol
        assertThrows(ModelServiceUnavailable::class.java) { wire.ticket(reply, phone) { true } }
        val ticket = wire.ticket(reply, now(), now) { true }
        assertTrue(ticket.canStart())
        ticks += 190_000
        assertTrue(ticket.shouldProactivelyRefresh())
        ticks += 90_000
        assertFalse(ticket.canStart())
        ticket.close()
    }

    @Test fun retryOnlyWhenNothingWasSentAndConsentIsCurrent() = runBlocking {
        var n = 0
        val result = beforeManagedSend(true, { true }) { fresh ->
            n++
            if (!fresh) throw UnsentManagedRequest()
            "connected"
        }
        assertEquals("connected", result)
        assertEquals(2, n)
        for (error in listOf(ModelServiceUnavailable.http(503), ModelServiceUnavailable.http(429),
            java.io.EOFException(), ModelServiceDenied(), UnsentManagedRequest(true))) {
            n = 0
            val failed = runCatching { beforeManagedSend<Unit>(true, { true }) { n++; throw error } }
            assertSame(error, failed.exceptionOrNull())
            assertEquals(1, n)
        }
        n = 0
        val changed = runCatching { beforeManagedSend<Unit>(true, { false }) { n++; throw UnsentManagedRequest() } }
        assertTrue(changed.exceptionOrNull() is ModelServiceDenied)
        assertEquals(1, n)
    }

    @Test fun errorsDoNotCollapseTo503OrExposeProviderData() {
        for (code in listOf(400,402,413,429,500,502,503,504)) {
            assertEquals(code, managedFailure(ModelServiceUnavailable.http(code)).code)
        }
        val broken = ModelServiceUnavailable.stream(java.net.SocketException("private address"))
        assertEquals("connection_interrupted", managedFailure(broken).type)
        assertFalse(managedFailure(broken).message.contains("private address"))
        assertEquals("ticket_unavailable", managedFailure(ModelServiceUnavailable(
            stage = ManagedFailureStage.TICKET)).type)
    }
}
