// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.core.net.SolSharedHttp
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import javax.net.SocketFactory
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.BufferedSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class MobileInferenceTransportTest {
    @get:Rule val server = MockWebServer()

    private fun client() = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
        .connectTimeout(2, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS)

    private fun request(path: String = "/v1/responses") = Request.Builder().url(server.url(path))
        .post("""{"input":"你好"}""".toRequestBody()).build()

    private fun fails(block: () -> Unit) {
        val failure = runCatching(block).exceptionOrNull()
        assertTrue("Expected an IO failure, got $failure", failure is IOException)
    }

    @Test fun http10WithoutExplicitKeepAliveGetsANewSocketBeforeSendingTheNextPost() {
        server.enqueue(MockResponse().setStatus("HTTP/1.0 500 Error").setBody("unsupported"))
        server.enqueue(MockResponse().setBody("first"))
        server.enqueue(MockResponse().setBody("second"))
        val transport = MobileInferenceTransport(client().build())
        transport.execute(request()) { true }.use { assertEquals("unsupported", it.body!!.string()) }
        for (msg in listOf("first", "second")) {
            transport.execute(request("/v1/chat/completions")) { true }.use { assertEquals(msg, it.body!!.string()) }
        }
        assertEquals(3, server.requestCount)
        repeat(3) { assertEquals(0,server.takeRequest().sequenceNumber) }
    }

    @Test fun explicitlyPersistentHttp10KeepsTheWarmSocket() {
        server.enqueue(MockResponse().setStatus("HTTP/1.0 200 OK").setHeader("Connection","keep-alive").setBody("a"))
        server.enqueue(MockResponse().setBody("b"))
        val transport = MobileInferenceTransport(client().build())
        for (msg in listOf("a","b")) transport.execute(request()) { true }.use { assertEquals(msg,it.body!!.string()) }
        assertEquals(0,server.takeRequest().sequenceNumber)
        assertEquals(1,server.takeRequest().sequenceNumber)
    }

    @Test fun failureBeforeHeadersGetsOneFreshConnectionWithoutEvictingOtherCalls() {
        repeat(3) { server.enqueue(MockResponse().setBody("ok")) }
        val base = client().build()
        val warm = Request.Builder().url(server.url("/warm")).build()
        base.newCall(warm).execute().use { it.body!!.string() }
        var attempts = 0
        val transport = MobileInferenceTransport(base.newBuilder().addInterceptor { chain ->
            if (++attempts == 1) throw IOException("connection closed")
            chain.proceed(chain.request())
        }.build())
        transport.execute(request()) { true }.use { assertEquals("ok", it.body!!.string()) }
        base.newCall(warm).execute().use { it.body!!.string() }
        assertEquals(2, attempts)
        assertEquals(3, server.requestCount)
        assertEquals(0, server.takeRequest().sequenceNumber)
        val inference = server.takeRequest()
        assertEquals(0, inference.sequenceNumber)
        assertEquals("/v1/responses", inference.path)
        assertEquals("""{"input":"你好"}""", inference.body.readUtf8())
        assertEquals(1, server.takeRequest().sequenceNumber)
    }

    @Test fun transientFailuresStopAfterTwoAttemptsAndOtherFailuresNeverRetry() {
        for ((error, expected) in listOf(
            SocketException("reset") to 2,
            InterruptedIOException("interrupted") to 1,
            SSLHandshakeException("handshake") to 1,
            SSLPeerUnverifiedException("certificate") to 1,
            ProtocolException("invalid") to 1,
            IOException("unclassified") to 1,
        )) {
            var attempts = 0
            val transport = MobileInferenceTransport(client().addInterceptor {
                attempts++
                throw error
            }.build())
            fails { transport.execute(request()) { true }.close() }
            assertEquals(error.javaClass.name, expected, attempts)
        }
        assertEquals(0, server.requestCount)
    }

    private fun rejectAddresses(blocked: Set<InetAddress>): SocketFactory = object : SocketFactory() {
        private val delegate = getDefault()
        override fun createSocket(): Socket = object : Socket() {
            override fun connect(endpoint: SocketAddress?, timeout: Int) {
                val addr = (endpoint as? InetSocketAddress)?.address
                if (addr != null && addr in blocked) throw ConnectException("Network is unreachable")
                super.connect(endpoint, timeout)
            }
        }
        override fun createSocket(host: String, port: Int): Socket = delegate.createSocket(host, port)
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            delegate.createSocket(host, port, localHost, localPort)
        override fun createSocket(host: InetAddress, port: Int): Socket = delegate.createSocket(host, port)
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            delegate.createSocket(address, port, localAddress, localPort)
    }

    @Test fun aFailedAddressIsDeprioritizedOnTheSameHostsFreshDnsAnswer() {
        val good = InetAddress.getByName(server.hostName)
        // The opposite loopback family may have a live listener on the same ephemeral port.
        // Fail before sending, independently of the host network and concurrently running tests.
        val bad = InetAddress.getByName(if (good is Inet4Address) "192.0.2.17" else "2001:db8::17")
        val tried = mutableListOf<InetAddress>()
        val post = request().newBuilder().url("http://model.invalid:${server.port}/v1/responses").build()
        var lookups = 0
        val transport = MobileInferenceTransport(client().socketFactory(rejectAddresses(setOf(bad)))
            .eventListener(object : EventListener() {
                override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                    tried += inetSocketAddress.address
                }
            }).dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                assertEquals("model.invalid", hostname)
                lookups++
                return listOf(bad, good)
            }
        }).build())
        server.enqueue(MockResponse().setBody("ok"))
        transport.execute(post) { true }.use { assertEquals("ok", it.body!!.string()) }
        assertEquals(2, lookups)
        assertEquals(listOf(bad, good), tried)
        assertEquals(1, server.requestCount)
        assertEquals("model.invalid:${server.port}", server.takeRequest().getHeader("Host"))
    }

    @Test fun cancellationOrChangedAccountStopsRecovery() {
        for (cancel in listOf(false, true)) {
            var attempts = 0
            var current = true
            val transport = MobileInferenceTransport(client().addInterceptor { chain ->
                attempts++
                if (cancel) chain.call().cancel() else current = false
                throw SocketException("reset")
            }.build())
            fails { transport.execute(request()) { current }.close() }
            assertEquals(1, attempts)
        }
        assertEquals(0, server.requestCount)
    }

    @Test fun routeIsCheckedAgainAfterConnectingAndBeforeHeaders() {
        var current = true
        server.enqueue(MockResponse())
        val transport = MobileInferenceTransport(client().addNetworkInterceptor { chain ->
            current = false
            chain.proceed(chain.request())
        }.build())
        fails { transport.execute(request()) { current }.close() }
        assertEquals(0, server.requestCount)
    }

    @Test fun failureAfterHeadersAndBeforeFirstBodyByteCannotReplay() {
        var started = 0
        val transport = MobileInferenceTransport(client().eventListener(object : EventListener() {
            override fun requestHeadersStart(call: Call) { started++ }
        }).build())
        val body = object : RequestBody() {
            override fun contentType() = null
            override fun writeTo(sink: BufferedSink) { throw SocketException("connection closed") }
        }
        fails { transport.execute(request().newBuilder().post(body).build()) { true }.close() }
        assertEquals(1, started)
    }

    @Test fun slowReasoningBudgetAppliesOnlyToThatCallAndNeverReplaysALostResponse() {
        val readTimeouts = mutableListOf<Int>()
        // Count actual network exchanges. A dead pooled connection can require
        // another application interceptor entry before any bytes are sent.
        val base = client().addNetworkInterceptor { chain ->
            readTimeouts += chain.readTimeoutMillis()
            chain.proceed(chain.request())
        }.build()
        val transport = MobileInferenceTransport(base)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(MockResponse().setBody("ok"))
        fails { transport.execute(request(), longReasoning = true) { true }.use { it.body!!.string() } }
        assertEquals(1, server.requestCount)
        transport.execute(request()) { true }.use { assertEquals("ok", it.body!!.string()) }
        assertEquals(listOf(240_000, 2_000), readTimeouts)
        assertEquals(2_000, base.readTimeoutMillis)
        assertEquals(2, server.requestCount)
    }

    @Test fun lostReceiptAndTruncatedStreamCannotReplay() {
        val transport = MobileInferenceTransport(client().build())
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(MockResponse().setBody("data: partial\n\n")
            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        server.enqueue(MockResponse().setBody("unexpected replay"))
        for ((index, path) in listOf("/v1/chat/completions", "/v1/responses").withIndex()) {
            fails { transport.execute(request(path)) { true }.use { it.body!!.string() } }
            assertEquals(index + 1, server.requestCount)
            assertEquals(path, server.takeRequest().path)
        }
    }

    @Test fun serverErrorsAndRedirectsAreReturnedWithoutFollowUps() {
        val transport = MobileInferenceTransport(client().build())
        for ((i, code) in listOf(503, 502, 307, 408).withIndex()) {
            server.enqueue(MockResponse().setResponseCode(code).addHeader("Retry-After", "0")
                .addHeader("Location", server.url("/different")))
            transport.execute(request()) { true }.use { assertEquals(code, it.code) }
            assertEquals(i + 1, server.requestCount)
        }
    }

    @Test fun eventStreamRequestsForceIdentityEncoding() {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody("data: {\"delta\":\"ok\"}\n\ndata: [DONE]\n\n"))
        val transport = MobileInferenceTransport(client().build())
        val streamRequest = request().newBuilder()
            .header("Accept", "application/json, text/event-stream")
            .header("Accept-Encoding", "gzip")
            .build()

        transport.execute(streamRequest) { true }.use { response ->
            assertEquals("text/event-stream", response.header("Content-Type"))
            assertTrue(response.body!!.string().contains("[DONE]"))
        }
        assertEquals("identity", server.takeRequest().getHeader("Accept-Encoding"))
    }

    @Test fun multipleBrokenIpv6AddressesJumpImmediatelyToIpv4OnSecondAttempt() {
        val good = InetAddress.getByName(server.hostName)
        // Two distinct unreachable IPv6 addresses before the working IPv4 (classic Cloudflare/CDN dual-stack layout).
        val badV6First = InetAddress.getByName("2001:db8::1")
        val badV6Second = InetAddress.getByName("2001:db8::2")
        val blocked = setOf(badV6First, badV6Second)
        val post = request().newBuilder().url("http://dualstack.invalid:${server.port}/v1/responses").build()
        var lookups = 0
        val tried = mutableListOf<InetAddress>()
        val transport = MobileInferenceTransport(
            client()
                .socketFactory(rejectAddresses(blocked))
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        lookups++
                        return listOf(badV6First, badV6Second, good)
                    }
                })
                .eventListener(object : EventListener() {
                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        tried += inetSocketAddress.address
                    }
                })
                .build(),
        )
        server.enqueue(MockResponse().setBody("dualstack-ok"))
        transport.execute(post) { true }.use { assertEquals("dualstack-ok", it.body!!.string()) }
        assertEquals(2, lookups)
        assertEquals(listOf(badV6First, good), tried)
        assertEquals(1, server.requestCount)
    }

    @Test fun lostReceiptOnWarmConnectionNeverReplaysSubmittedPost() {
        server.enqueue(MockResponse().setBody("warm"))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(MockResponse().setBody("unexpected replay"))
        val base = client().build()
        base.newCall(Request.Builder().url(server.url("/warm")).build()).execute().use {
            assertEquals("warm", it.body!!.string())
        }
        val transport = MobileInferenceTransport(base)
        val oneShotReq = Request.Builder()
            .url(server.url("/v1/responses"))
            .post(SolEmbeddedAgentRuntime.modelRequestBody("""{"input":"你好"}""", oneShot = true))
            .build()
        fails { transport.execute(oneShotReq) { true }.close() }
        assertEquals(2, server.requestCount)
        assertEquals(0, server.takeRequest().sequenceNumber)
        val received = server.takeRequest()
        assertEquals(1, received.sequenceNumber) // the warmed connection was actually reused
        assertEquals("/v1/responses", received.path)
        assertEquals("""{"input":"你好"}""", received.body.readUtf8())
    }

    @Test fun onlyExplicitHttp2RefusalRetriesAfterRequestHeaders() {
        server.protocols = listOf(Protocol.H2_PRIOR_KNOWLEDGE)
        val transport = MobileInferenceTransport(client().protocols(server.protocols).build())
        fun reset(error: ErrorCode) = MockResponse()
            .setSocketPolicy(SocketPolicy.RESET_STREAM_AT_START).setHttp2ErrorCode(error.httpCode)
        server.enqueue(reset(ErrorCode.REFUSED_STREAM))
        server.enqueue(MockResponse().setBody("accepted"))
        transport.execute(request()) { true }.use { assertEquals("accepted", it.body!!.string()) }
        assertEquals(2, server.requestCount)
        server.enqueue(reset(ErrorCode.INTERNAL_ERROR))
        server.enqueue(MockResponse().setBody("unexpected replay"))
        fails { transport.execute(request()) { true }.close() }
        assertEquals(3, server.requestCount)
    }

    @Test fun http2FailureBeforeWritingRecoversAndDowngradesToHttp1() {
        for (h2Error in listOf(
            ConnectionShutdownException(),
            StreamResetException(ErrorCode.REFUSED_STREAM),
            StreamResetException(ErrorCode.PROTOCOL_ERROR),
            StreamResetException(ErrorCode.INTERNAL_ERROR),
        )) {
            server.enqueue(MockResponse().setBody("h1-ok"))
            var calls = 0
            val transport = MobileInferenceTransport(
                client()
                    .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                    .addNetworkInterceptor { chain ->
                        calls++
                        if (calls == 1) throw h2Error
                        chain.proceed(chain.request())
                    }
                    .build(),
            )
            transport.execute(request()) { true }.use {
                assertEquals("h1-ok", it.body!!.string())
                assertEquals(Protocol.HTTP_1_1, it.protocol)
            }
            assertEquals(h2Error.toString(), 2, calls)
        }
    }

    @Test fun transientSslTransportResetBeforeHeadersRecoversWithoutRetryingCertOrHandshakeFailures() {
        for (transientSsl in listOf(
            SSLException("Read error: I/O error during system call, Connection reset by peer", SocketException("reset")),
            SSLHandshakeException("Connection closed by peer"),
        )) {
            server.enqueue(MockResponse().setBody("ssl-reset-ok"))
            var attempts = 0
            val transport = MobileInferenceTransport(
                client().addInterceptor { chain ->
                    if (++attempts == 1) throw transientSsl
                    chain.proceed(chain.request())
                }.build(),
            )
            transport.execute(request()) { true }.use { assertEquals("ssl-reset-ok", it.body!!.string()) }
            assertEquals(transientSsl.toString(), 2, attempts)
        }
        // Real certificate failures wrapped in SSLHandshakeException must NEVER retry.
        var certAttempts = 0
        val certTransport = MobileInferenceTransport(
            client().addInterceptor {
                certAttempts++
                throw SSLHandshakeException("Connection closed by peer").apply {
                    initCause(java.security.cert.CertificateException("untrusted"))
                }
            }.build(),
        )
        fails { certTransport.execute(request()) { true }.close() }
        assertEquals(1, certAttempts)
    }

    @Test fun deadSystemProxyFallsBackToDirectConnection() {
        val deadPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val deadProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", deadPort))
        server.enqueue(MockResponse().setBody("direct-ok"))
        val usedProxies = mutableListOf<Proxy>()
        val transport = MobileInferenceTransport(
            OkHttpClient.Builder()
                .proxy(deadProxy)
                .eventListener(object : EventListener() {
                    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                        usedProxies += proxy
                    }
                })
                .connectTimeout(1, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .build(),
        )
        transport.execute(request()) { true }.use { assertEquals("direct-ok", it.body!!.string()) }
        assertEquals(1, server.requestCount)
        // Round-2 audit: ConnectException to dead proxy must bypass immediately on attempt #2 (not waste attempt #2 on dead proxy).
        assertEquals(listOf(deadProxy, Proxy.NO_PROXY), usedProxies)
    }

    @Test fun earlyHttp2FailureBeforeRequestHeadersStartedSafelyDowngradesToHttp1() {
        server.enqueue(MockResponse().setBody("h1-recovered"))
        var calls = 0
        val seenProtocols = mutableListOf<List<Protocol>>()
        val transport = MobileInferenceTransport(
            client()
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .addInterceptor { chain ->
                    calls++
                    if (calls == 1) {
                        // Simulate H2 preface/SETTINGS EOF before requestHeadersStart ever ran.
                        throw java.io.EOFException("unexpected end of stream on h2 preface")
                    }
                    chain.proceed(chain.request())
                }
                .addNetworkInterceptor { chain ->
                    seenProtocols += listOf(chain.connection()!!.protocol())
                    chain.proceed(chain.request())
                }
                .build(),
        )
        transport.execute(request()) { true }.use { assertEquals("h1-recovered", it.body!!.string()) }
        assertEquals(2, calls)
        assertEquals(listOf(listOf(Protocol.HTTP_1_1)), seenProtocols)
    }

    @Test fun sharedHttpResilientDnsPrefersIpv4OnDualStackAndPreservesIpv6Only() {
        val v6a = InetAddress.getByName("2606:4700::1") as Inet6Address
        val v6b = InetAddress.getByName("2606:4700::2") as Inet6Address
        val v4a = InetAddress.getByName("104.21.0.1") as Inet4Address
        val v4b = InetAddress.getByName("104.21.0.2") as Inet4Address
        assertEquals(
            listOf(v4a, v4b, v6a, v6b),
            SolSharedHttp.orderAddressesPreferIpv4(listOf(v6a, v6b, v4a, v4b)),
        )
        assertEquals(
            listOf(v6a, v6b),
            SolSharedHttp.orderAddressesPreferIpv4(listOf(v6a, v6b)),
        )
    }
}
