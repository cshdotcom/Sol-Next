// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Real OkHttp async queue, synthetic responses. No socket, DNS, login or inference. */
class SolModelTransportTest {
    private val wire = SolModelServiceProtocol
    private val chat = Request.Builder().url(wire.chatUrl).post("{}".toRequestBody()).build()
    private val ticket = Request.Builder().url(wire.ticketUrl).post("{}".toRequestBody()).build()
    private val status = Request.Builder().url(wire.statusUrl).build()
    private val transport = SolModelTransport(queueMs = 450)

    @After fun closeTestDispatchers() {
        for (request in listOf(chat, status, ticket)) transport.client(request).dispatcher.executorService.shutdown()
    }

    // Block in onResponse just like the SSE consumer, after the dispatch deadline is disarmed.
    private suspend fun simulate(
        request: Request, ready: CountDownLatch? = null, release: CountDownLatch? = null,
        attempts: AtomicInteger = AtomicInteger(), fail: Boolean = false,
    ): Int = transport.dispatch(request) { builder ->
        val http = builder.proxy(Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = error("DNS must not run")
            })
            .addInterceptor { chain ->
                attempts.incrementAndGet()
                if (fail) throw IOException("synthetic disconnect")
                Response.Builder().request(chain.request()).code(200).message("OK")
                    .protocol(Protocol.HTTP_1_1).body("data: [DONE]\n\n".toResponseBody()).build()
            }
            .build()
        suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        ready?.countDown()
                        if (release != null && !release.await(8, TimeUnit.SECONDS))
                            continuation.resumeWithException(IOException("test gate timed out"))
                        else continuation.resume(if (call.isCanceled()) -1 else it.code)
                    }
                }
            })
        }
    }

    @Test fun sharedTlsPoolIndependentDispatchersAndFiniteTimeouts() {
        val stream = transport.client(chat)
        val control = transport.client(ticket)
        val check = transport.client(status)
        assertSame(control.connectionPool, stream.connectionPool)
        assertSame(control.connectionPool, check.connectionPool)
        assertSame(control.sslSocketFactory, stream.sslSocketFactory)
        assertNotSame(control.dispatcher, stream.dispatcher)
        assertNotSame(check.dispatcher, stream.dispatcher)
        assertNotSame(check.dispatcher, control.dispatcher)
        assertEquals(96, stream.dispatcher.maxRequests)
        assertEquals(16, stream.dispatcher.maxRequestsPerHost)
        assertEquals(240_000, stream.readTimeoutMillis)
        assertEquals(1_800_000, stream.callTimeoutMillis)
        assertEquals(11_000, check.readTimeoutMillis)
        assertEquals(14_000, check.callTimeoutMillis)
        for (client in listOf(stream, check, control)) {
            assertFalse(client.retryOnConnectionFailure)
            assertFalse(client.followRedirects)
            assertFalse(client.followSslRedirects)
            assertEquals(25_000, client.pingIntervalMillis)
        }
    }

    @Test fun sixteenBlockedStreamsLeaveControlAndStatusFreeAndSeventeenthTimesOutUnsent() = runBlocking {
        val entered = CountDownLatch(16)
        val release = CountDownLatch(1)
        val attempts = AtomicInteger()
        val blocked = List(16) { async(start = CoroutineStart.UNDISPATCHED) { simulate(chat, entered, release) } }
        try {
            assertTrue(entered.await(4, TimeUnit.SECONDS))
            assertEquals(16, transport.client(chat).dispatcher.runningCallsCount())
            withTimeout(3_000) {
                assertEquals(200, simulate(ticket))
                assertEquals(200, simulate(status))
                val failed = runCatching { simulate(chat, attempts = attempts) }
                assertTrue(failed.exceptionOrNull() is ModelServiceUnavailable)
            }
        } finally {
            release.countDown()
        }
        assertTrue(blocked.awaitAll().all { it == 200 })
        assertEquals(200, simulate(chat))
        assertEquals(0, attempts.get())
    }

    @Test fun handoffRetiresOnlyTheOldPoolWithoutInterruptingCallbacks() = runBlocking {
        val original = transport.client(chat)
        val live = CountDownLatch(1)
        val release = CountDownLatch(1)
        transport.available("wifi")
        val existing = async(start = CoroutineStart.UNDISPATCHED) { simulate(chat, live, release) }
        try {
            assertTrue(live.await(4, TimeUnit.SECONDS))
            transport.available("wifi")
            assertSame(original, transport.client(chat))
            transport.available("cellular")
            val moved = transport.client(chat)
            assertNotSame(original.connectionPool, moved.connectionPool)
            assertSame(original.dispatcher, moved.dispatcher)
            assertSame(moved.connectionPool, transport.client(ticket).connectionPool)
            transport.disconnected("wifi")
            transport.available("cellular")
            assertSame(moved, transport.client(chat))
            assertEquals(200, simulate(chat))
            transport.disconnected("cellular")
            transport.available("cellular")
            assertNotSame(moved.connectionPool, transport.client(chat).connectionPool)
        } finally {
            release.countDown()
        }
        assertEquals(200, existing.await())
    }

    @Test fun loginChangeAndFreshStatusKeepUnrelatedHealthyConnectionsIntact() = runBlocking {
        val first = Any()
        transport.bindLogin(first)
        val initial = transport.client(chat).connectionPool
        transport.bindLogin(first)
        assertSame(initial, transport.client(chat).connectionPool)
        val retry = transport.dispatch(status, freshStatus = true) { it.build().connectionPool }
        assertNotSame(initial, retry)
        assertSame(initial, transport.client(status).connectionPool)
        val normal = transport.dispatch(chat, freshStatus = true) { it.build().connectionPool }
        assertSame(initial, normal)
        transport.bindLogin(Any())
        assertNotSame(initial, transport.client(chat).connectionPool)
    }

    @Test fun failedChatAndControlPostsAreNeverReplayed() = runBlocking {
        for (request in listOf(chat, ticket)) {
            val attempts = AtomicInteger()
            val result = runCatching { simulate(request, attempts = attempts, fail = true) }
            assertTrue(result.exceptionOrNull() is IOException)
            assertEquals(1, attempts.get())
        }
    }

    @Test fun vpnCapabilitiesOrLinkPropertiesChangeRotatesPoolImmediately() {
        transport.available("wifi")
        val base = transport.client(chat).connectionPool
        // Initial observation establishes baseline without churning healthy pool.
        transport.capabilitiesChanged("wifi", false)
        assertSame(base, transport.client(chat).connectionPool)
        // Turning VPN on rotates the pool immediately.
        transport.capabilitiesChanged("wifi", true)
        val afterVpn = transport.client(chat).connectionPool
        assertNotSame(base, afterVpn)
        // Identical VPN state does not churn the healthy pool.
        transport.capabilitiesChanged("wifi", true)
        assertSame(afterVpn, transport.client(chat).connectionPool)
        // Initial link baseline does not churn, then DNS/proxy change rotates immediately.
        transport.linkChanged("wlan0|8.8.8.8|192.168.1.5|")
        assertSame(afterVpn, transport.client(chat).connectionPool)
        transport.linkChanged("wlan0|1.1.1.1|192.168.1.5|127.0.0.1:7890")
        val afterDns = transport.client(chat).connectionPool
        assertNotSame(afterVpn, afterDns)
        transport.onNetworkChanged()
        assertNotSame(afterDns, transport.client(chat).connectionPool)
    }

    @Test fun lateOldNetworkCallbacksCannotReplaceTheNewPool() {
        transport.available("wifi")
        transport.capabilitiesChanged("wifi", false)
        transport.linkChanged("wifi", "a")
        val previous = transport.client(chat)
        transport.disconnected("wifi")
        val retired = transport.client(chat)
        assertNotSame(previous.connectionPool, retired.connectionPool)
        transport.available("cell")
        transport.capabilitiesChanged("cell", true)
        transport.linkChanged("cell", "b")
        transport.capabilitiesChanged("wifi", false)
        transport.linkChanged("wifi", "late")
        transport.disconnected("wifi")
        assertSame(retired, transport.client(chat))
        transport.linkChanged("cell", "changed")
        assertNotSame(retired, transport.client(chat))
    }
}
