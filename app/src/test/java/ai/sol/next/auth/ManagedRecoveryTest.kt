// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ManagedRecoveryTest {
    private fun classify(status: Int, body: String, url: HttpUrl = SolModelServiceProtocol.chatUrl) =
        Response.Builder().request(Request.Builder().url(url).build())
            .code(status).protocol(Protocol.HTTP_1_1).message("").body(body.toResponseBody()).build()
            .use { ModelServiceUnavailable.http(it) }

    @Test fun onlyTheManagedServiceCanConfirmSharedCapacityFailure() {
        val body = """{"error":{"code":"managed_capacity_unavailable","message":"private unsupported image"}}"""
        val error = classify(503, body)
        val failure = managedFailure(error)
        assertEquals(503, failure.code)
        assertEquals("managed_capacity_unavailable", failure.type)
        assertTrue(failure.message.contains("无需个人充值"))
        assertFalse(failure.message.contains("private"))
        assertNull(error.message)
        assertFalse(error.transientStream)
        assertFalse(error.rejectedPayload)
        assertEquals("insufficient_credit", managedFailure(classify(402, body)).type)
        assertEquals("rate_limit", managedFailure(classify(429, body)).type)
        val otherEndpoint = classify(503, body, SolModelServiceProtocol.statusUrl)
        assertNotEquals(ManagedFailureStage.CAPACITY, otherEndpoint.stage)
        assertTrue(otherEndpoint.rejectedPayload)
    }

    @Test fun unknownManagedGatewayFailuresNeverInferCapacityFromFreeText() {
        for ((code, body) in listOf(
            502 to """{"error":{"code":"managed_capacity_unavailable"}}""",
            502 to "<html>Bad Gateway</html>",
            503 to """{"error":{"message":"managed_capacity_unavailable"}}""",
            503 to """{"error":"managed_capacity_unavailable"}""",
            503 to """{"error":""",
        )) {
            val error = classify(code, body)
            val failure = managedFailure(error)
            assertEquals(code, failure.code)
            assertEquals("upstream_error", failure.type)
            assertTrue(failure.message.contains("核对"))
            assertFalse(error.transientStream)
            assertFalse(error.rejectedPayload)
        }
    }

    @Test fun exactGatewayCodesPreserveFailuresAndOnlyAllowExplicitImageDowngrade() {
        for (status in listOf(502, 503, 504)) {
            for (code in listOf("completion_failed", "completion_timeout", "completion_truncated")) {
                val error = classify(status, """{"error":{"code":"$code","message":"private unsupported image"}}""")
                assertEquals(code, managedFailure(error).type)
                assertEquals(status, managedFailure(error).code)
                assertFalse(error.transientStream)
                assertFalse(error.rejectedPayload)
                assertFalse(managedFailure(error).message.contains("private"))
            }
            val image = classify(status, """{"error":{"code":"unsupported_image_input"}}""")
            assertTrue(image.rejectedPayload)
            assertFalse(image.transientStream)
            val unknown = classify(status, """{"error":{"message":"unsupported image"}}""")
            assertFalse(unknown.rejectedPayload)
            assertFalse(unknown.transientStream)
        }
    }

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
            classify(503, """{"error":{"code":"managed_capacity_unavailable"}}"""),
            classify(502, "Bad Gateway"), classify(503, "Service Unavailable"),
            java.io.EOFException(), ModelServiceDenied(), UnsentManagedRequest(true))) {
            n = 0
            val failed = runCatching { beforeManagedSend<Unit>(true, { true }) { n++; throw error } }
            assertSame(error, failed.exceptionOrNull())
            assertEquals(1, n)
        }
        n = 0
        val changed = runCatching { beforeManagedSend<Unit>(true, { false }) { n++; throw UnsentManagedRequest() } }
        assertTrue(changed.exceptionOrNull() is ManagedContextChanged)
        assertEquals(0, n)
    }

    @Test fun staleTaskNeverClearsConsentSharedByOtherTurns() {
        val changed = ManagedContextChanged()
        for (failure in listOf(
            managedFailure(changed),
            managedFailure(ModelServiceUnavailable.stream(changed)),
            managedFailure(ModelServiceDenied(), contextCurrent = false),
            managedFailure(ModelServiceDenied(needsLogin = true), contextCurrent = false),
            managedFailure(ModelServiceOfferChanged(), contextCurrent = false),
            managedFailure(ModelServiceUnavailable.http(503), contextCurrent = false),
        )) {
            assertEquals(409, failure.code)
            assertEquals("turn_ended", failure.type)
            assertFalse(failure.clearConsent)
        }
        for ((error, expected) in listOf(
            ModelServiceDenied() to 403, ModelServiceDenied(needsLogin = true) to 401,
            ModelServiceOfferChanged() to 403,
        )) {
            val failure = managedFailure(error, contextCurrent = true)
            assertEquals(expected, failure.code)
            assertTrue(failure.clearConsent)
        }
        assertFalse(managedFailure(ModelServiceUnavailable.http(503)).clearConsent)
    }

    @Test fun changedContextStopsBeforeOrDuringAdmissionAndBeforeReconnect() = runTest {
        var current = false
        var sends = 0
        val queue = ManagedAdmission({ currentTime }) { wait -> delay(wait); current = false }
        suspend fun enqueue() = runCatching { queue.run({ current }) { sends++ } }
        assertTrue(enqueue().exceptionOrNull() is ManagedContextChanged)
        current = true
        repeat(12) { enqueue().getOrThrow() }
        assertTrue(enqueue().exceptionOrNull() is ManagedContextChanged)
        assertEquals(12, sends)

        current = true
        val failed = runCatching {
            beforeManagedSend<Unit>(true, { current }) {
                sends++
                current = false
                throw UnsentManagedRequest()
            }
        }
        assertTrue(failed.exceptionOrNull() is ManagedContextChanged)
        assertEquals(13, sends)
        // Status and key management keep their original login error handling.
        val status = runCatching { beforeManagedSend(false, { false }) { fail() } }
        assertTrue(status.exceptionOrNull() is ModelServiceDenied)
    }

    @Test fun slowReconnectOrSchedulerPauseUsesTheSameBudget() {
        var now = 0L
        val budget = ManagedReconnectWindow { now }
        assertTrue(budget.nextDelay()!! in 140L..186L)
        now += 4_800L
        assertNull(budget.nextDelay())
        now += 200L
        assertFalse(budget.open())
        assertNull(budget.nextDelay())
    }

    @Test fun reconnectAfterBriefOfflinePeriodWithoutTimingOutTheReply() = runTest {
        val visits = mutableListOf<Pair<Long, Boolean>>()
        var sent = 0
        val result = beforeManagedSend(true, { true }) { fresh ->
            visits += currentTime to fresh
            if (currentTime < 1_400L) throw UnsentManagedRequest()
            sent++
            // Once connected the stream keeps its own lifetime.
            delay(60_000L)
            "delivered"
        }
        assertEquals("delivered", result)
        assertEquals(1, sent)
        assertEquals(0L to false, visits.first())
        assertTrue(visits.drop(1).all { it.second })
        assertTrue(visits.last().first in 1_400L..5_000L)
    }

    @Test fun persistentOfflineBurstsStopWithinTheRecoveryBudget() = runTest {
        val jobs = List(128) {
            async {
                val attempts = mutableListOf<Long>()
                val final = UnsentManagedRequest()
                val failure = runCatching {
                    beforeManagedSend<Unit>(true, { true }) { fresh ->
                        assertEquals(attempts.isNotEmpty(), fresh)
                        attempts += currentTime
                        throw final
                    }
                }.exceptionOrNull()
                assertSame(final, failure)
                attempts
            }
        }
        val results = jobs.awaitAll()
        assertTrue(results.all { it.size == 5 && it.last() in 3_000L..5_000L })
        assertTrue(results.all { calls -> calls.zipWithNext().all { (a, b) -> b > a } })
        assertTrue(results.map { it[1] }.distinct().size > 1)
    }

    @Test fun neverReconnectAfterAnyAmbiguousOrAcceptedAttempt() = runTest {
        for (err in listOf(
            java.net.SocketException("unconfirmed"), java.net.UnknownHostException(),
            java.net.SocketTimeoutException(), java.io.EOFException(), ModelServiceDenied(),
            UnsentManagedRequest(expired = true), ModelServiceUnavailable.http(402),
            ModelServiceUnavailable.http(429), ModelServiceUnavailable.http(502),
            ModelServiceUnavailable(stage = ManagedFailureStage.MISSING_USAGE),
            ModelServiceUnavailable(stage = ManagedFailureStage.INVALID_TOOLS),
            ModelServiceUnavailable(stage = ManagedFailureStage.INTERRUPTED),
        )) {
            var n = 0
            val failure = runCatching {
                beforeManagedSend<Unit>(true, { true }) {
                    if (++n == 1) throw UnsentManagedRequest()
                    throw err
                }
            }
            assertSame(err, failure.exceptionOrNull())
            assertEquals(2, n)
        }
        var n = 0
        val failure = runCatching {
            beforeManagedSend<Unit>(false, { true }) { n++; throw UnsentManagedRequest() }
        }
        assertTrue(failure.exceptionOrNull() is UnsentManagedRequest)
        assertEquals(1, n)
    }

    @Test fun cancellationAndRevokedConsentDuringBackoffBlockTheNextAttempt() = runTest {
        var n = 0
        val pending = launch { beforeManagedSend<Unit>(true, { true }) { n++; throw UnsentManagedRequest() } }
        runCurrent()
        pending.cancelAndJoin()
        assertEquals(1, n)

        n = 0
        var active = true
        val changed = async {
            runCatching { beforeManagedSend<Unit>(true, { active }) { n++; throw UnsentManagedRequest() } }
        }
        runCurrent()
        active = false
        assertTrue(changed.await().exceptionOrNull() is ManagedContextChanged)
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
