// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import kotlinx.coroutines.*
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class ManagedAdmissionTest {
    @Test fun burstOf129IsPacedAndCancelledWaitersDoNotLeak() = runBlocking {
        var clock = 0L
        val limiter = ManagedAdmission({ clock }) { ms -> yield(); clock += ms }
        val times = mutableListOf<Long>()
        val jobs = List(129) { id -> async(start = CoroutineStart.UNDISPATCHED) {
            limiter.run({ true }) { times.add(clock); id }
        } }
        assertEquals((0..128).toList(), jobs.awaitAll())
        assertEquals(List(12) { 0L }, times.take(12))
        assertEquals((1L..117L).map { 500L * it }, times.drop(12))
        val waiting = CompletableDeferred<Unit>()
        val wait = ManagedAdmission({ 0L }) { waiting.await() }
        repeat(12) { wait.run({ true }) { } }
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { wait.run({ true }) { error("cancelled") } }
        cancelled.cancelAndJoin()
        waiting.complete(Unit)
        assertEquals(42, wait.run({ true }) { 42 })
    }

    @Test fun retriesOnlyExactPreInferenceThrottleOrUnsentLocalQueue() = runBlocking {
        val envelope = """{"error":{"code":"too_many_requests","message":"too_many_requests"}}"""
        fun rejection(body: String, managed: Boolean = true, retry: Boolean = false): ModelServiceUnavailable {
            val wire = SolModelServiceProtocol
            val url = if (managed) wire.chatUrl else wire.statusUrl
            val request = Request.Builder().url(url).post("{}".toRequestBody()).build()
            return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(429)
                .message("").apply { if (retry) header("Retry-After", "90") }
                .body(body.toResponseBody()).build().use { ModelServiceUnavailable.http(it) }
        }
        for (error in listOf(rejection(envelope), ModelServiceUnavailable(stage = ManagedFailureStage.QUEUE))) {
            var clock = 0L
            var calls = 0
            val limiter = ManagedAdmission({ clock }) { clock += it }
            assertEquals("ok", limiter.run({ true }) { if (++calls == 1) throw error else "ok" })
            assertEquals(2, calls)
            if (error.httpStatus == 429) assertTrue(clock >= 600L)
            calls = 0
            assertSame(error, runCatching { limiter.run<Unit>({ true }) { calls++; throw error } }.exceptionOrNull())
            assertEquals(2, calls)
        }
        for (error in listOf(
            rejection(envelope, managed = false), rejection(envelope, retry = true),
            rejection(envelope.replace("too_many_requests", "rate_limited")),
            rejection("""{"error":{"code":"too_many_requests"}}"""),
            ModelServiceUnavailable(stage = ManagedFailureStage.FAILED),
            ModelServiceUnavailable(stage = ManagedFailureStage.INTERRUPTED),
            ModelServiceUnavailable(stage = ManagedFailureStage.TIMED_OUT),
            ModelServiceUnavailable(stage = ManagedFailureStage.TRUNCATED),
            ModelServiceUnavailable.http(502), ModelServiceUnavailable.http(503),
        )) {
            var calls = 0
            val failure = runCatching { ManagedAdmission().run<Unit>({ true }) { calls++; throw error } }
            assertSame(error, failure.exceptionOrNull())
            assertEquals(1, calls)
        }
    }
}
