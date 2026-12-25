// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SolModelStatusTest {
    private val wire = SolModelServiceProtocol
    private val enabled = buildJsonObject {
        put("enabled", true)
        put("model", wire.MODEL)
        put("linked", false)
        put("payment_enabled", false)
    }

    @Test fun onlyExactBodylessStatusGetsCanUseRecoveryTransport() {
        fun get(url: String) = Request.Builder().url(url).build()
        assertTrue(SolModelStatus.accepts(get(wire.statusUrl.toString())))
        for (url in listOf(wire.activateUrl, wire.portalUrl, wire.ticketUrl, wire.chatUrl, wire.statusUrl)) {
            assertFalse(SolModelStatus.accepts(Request.Builder().url(url).post("{}".toRequestBody()).build()))
        }
        for (url in listOf(wire.portalUrl.toString(), wire.chatUrl.toString(),
            wire.statusUrl.toString() + "?mode=full", "https://example.invalid/v1/models-service/status",
            "https://api.solnext.app/v1/models-service/external-keys")) {
            assertFalse(SolModelStatus.accepts(get(url)))
        }
    }

    @Test fun handoffWaitsForValidationWithoutWastingRecoveryOnStaleWifi() {
        val networks = ModelNetworkRecovery("wifi", true)
        assertFalse(networks.changed("wifi", true))
        networks.available("cellular")
        assertFalse(networks.changed("cellular", false))
        networks.lost("wifi")
        assertFalse(networks.changed("wifi", true))
        assertTrue(networks.changed("cellular", true))
        assertFalse(networks.changed("cellular", true))
        assertFalse(networks.changed("cellular", false))
        assertTrue(networks.changed("cellular", true))
        networks.lost("cellular")
        assertFalse(networks.changed("cellular", true))
    }

    @Test fun firstVisibleCheckAndRecoveriesAreBoundedPerFailure() {
        val recovery = ModelStatusRecovery()
        assertTrue(recovery.onResume())
        assertFalse(recovery.onResume())
        assertFalse(recovery.onReconnect())
        recovery.onFailure(StatusProblem.NETWORK)
        assertTrue(recovery.onReconnect())
        recovery.onFailure(StatusProblem.TIMEOUT)
        assertFalse(recovery.onReconnect())
        assertTrue(recovery.onResume())
        repeat(50) {
            recovery.onFailure(StatusProblem.NETWORK)
            assertFalse(recovery.onResume())
            assertFalse(recovery.onReconnect())
        }
        recovery.reset()
        assertFalse(recovery.onResume())
        recovery.afterPortal()
        assertTrue(recovery.onResume())
        assertFalse(recovery.onResume())
    }

    @Test fun rateLimitBadResponseAndTlsNeverStartAutomaticRefresh() {
        for (problem in listOf(StatusProblem.SECURE_CONNECTION, StatusProblem.RATE_LIMIT, StatusProblem.RESPONSE)) {
            val recovery = ModelStatusRecovery()
            recovery.onResume()
            recovery.onFailure(StatusProblem.TIMEOUT)
            recovery.onFailure(problem)
            assertFalse(recovery.onResume())
            assertFalse(recovery.onReconnect())
        }
    }

    @Test fun disabledOfferAuthRejectionAndMalformedReplyRemainDistinct() {
        val off = buildJsonObject { put("enabled", false) }
        assertFalse(assertThrows(ModelServiceDenied::class.java) { SolModelStatus.parse(off) }.needsLogin)
        assertTrue((SolModelStatus.http(401, false) as ModelServiceDenied).needsLogin)
        assertTrue((SolModelStatus.http(403, false) as ModelServiceDenied).needsLogin)
        val malformed = assertThrows(ModelStatusFailure::class.java) {
            SolModelStatus.parse(buildJsonObject { put("enabled", "true") })
        }
        assertEquals(StatusProblem.RESPONSE, malformed.problem)
        assertFalse(malformed.retryable)
        assertNull(malformed.cause)
        assertThrows(ModelServiceOfferChanged::class.java) {
            SolModelStatus.parse(buildJsonObject { put("enabled", true); put("model", "other") })
        }
        assertFalse(SolModelStatus.parse(enabled).linked)
    }

    @Test fun transientReadsRecoverOnceAndNeverRetainNetworkDetails() = runTest {
        val marker = "synthetic-sensitive-response"
        for ((failure, expected) in listOf(
            SolModelStatus.transport(UnknownHostException(marker)) to StatusProblem.NETWORK,
            SolModelStatus.transport(SocketTimeoutException(marker)) to StatusProblem.TIMEOUT,
            SolModelStatus.http(408, false) as ModelStatusFailure to StatusProblem.TIMEOUT,
            SolModelStatus.http(503, false) as ModelStatusFailure to StatusProblem.SERVER,
        )) {
            assertEquals(expected, failure.problem)
            assertNull(failure.cause)
            assertFalse(failure.toString().contains(marker))
            var count = 0
            val result = SolModelStatus.read(Any(), { true }) {
                if (++count == 1) throw failure
                SolModelStatus.parse(enabled)
            }
            assertFalse(result.linked)
            assertEquals(2, count)
            count = 0
            val repeated = runCatching { SolModelStatus.read(Any(), { true }) { count++; throw failure } }
            assertEquals(expected, (repeated.exceptionOrNull() as ModelStatusFailure).problem)
            assertEquals(2, count)
        }
    }

    @Test fun permanentFailuresAndRetryAfterDoNotLoop() = runTest {
        for (failure in listOf(
            SolModelStatus.http(401, false), SolModelStatus.http(403, false), SolModelStatus.http(429, false),
            SolModelStatus.http(503, true), SolModelStatus.http(404, false),
            SolModelStatus.transport(SSLHandshakeException("test")), ModelServiceOfferChanged(),
        )) {
            var count = 0
            val result = runCatching { SolModelStatus.read(Any(), { true }) { count++; throw failure } }
            assertEquals(failure.javaClass, result.exceptionOrNull()?.javaClass)
            if (failure is ModelServiceDenied) assertTrue((result.exceptionOrNull() as ModelServiceDenied).needsLogin)
            assertEquals(1, count)
        }
    }

    @Test fun changingAccountOrLeavingCancelsRetryAndRejectsStaleResponses() = runTest {
        var current = true
        var count = 0
        val job = async {
            runCatching {
                SolModelStatus.read(Any(), { current }) { count++; throw ModelStatusFailure(StatusProblem.NETWORK, true) }
            }
        }
        runCurrent()
        current = false
        assertTrue(job.await().exceptionOrNull() is ModelServiceDenied)
        assertEquals(1, count)
        current = true
        val slow = launch {
            SolModelStatus.read(Any(), { current }) { count++; throw ModelStatusFailure(StatusProblem.TIMEOUT, true) }
        }
        runCurrent()
        slow.cancelAndJoin()
        assertEquals(2, count)
        val late = runCatching { SolModelStatus.read(Any(), { current }) { current = false; SolModelStatus.parse(enabled) } }
        assertTrue(late.exceptionOrNull() is ModelServiceDenied)
    }

    @Test fun hungReadHasFiniteDeadline() = runTest {
        val result = runCatching { SolModelStatus.read(Any(), { true }) { delay(120_000); SolModelStatus.parse(enabled) } }
        assertEquals(StatusProblem.TIMEOUT, (result.exceptionOrNull() as ModelStatusFailure).problem)
        assertEquals(18_000L, currentTime)

        val owner = Any()
        val blocker = launch { SolModelStatus.serialized(owner) { delay(120_000) } }
        runCurrent()
        val queued = runCatching { SolModelStatus.read(owner, { true }) { error("must not run after deadline") } }
        assertEquals(StatusProblem.TIMEOUT, (queued.exceptionOrNull() as ModelStatusFailure).problem)
        assertEquals(36_000L, currentTime)
        blocker.cancelAndJoin()
    }

    @Test fun sameLoginReadsAndActivationSerializeWithoutBlockingOtherLogins() = runTest {
        val owner = Any()
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        launch { SolModelStatus.serialized(owner) { events.add("read"); release.await() } }
        launch { SolModelStatus.serialized(owner) { events.add("activate") } }
        val cancelled = launch { SolModelStatus.serialized(owner) { events.add("stale") } }
        launch { SolModelStatus.serialized(Any()) { events.add("other") } }
        runCurrent()
        assertEquals(listOf("read","other"), events)
        cancelled.cancelAndJoin()
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf("read","other","activate"), events)
        assertEquals("next", SolModelStatus.serialized(owner) { "next" })
    }
}
