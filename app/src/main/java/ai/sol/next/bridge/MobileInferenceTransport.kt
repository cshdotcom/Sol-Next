// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import okhttp3.Call
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException
import okio.BufferedSink

/**
 * Resilient mobile inference transport.
 *
 * Reconnect before the first request write or after an explicit HTTP/2 refusal.
 * Losing a response on an idle pooled connection does not prove non-delivery.
 * - Dual-stack broken IPv6 (switches IP family immediately instead of stalling on a 2nd AAAA record)
 * - HTTP/2 GOAWAY (`ConnectionShutdownException`), `REFUSED_STREAM`, and middlebox H2 resets
 *   (downgrades cleanly to a fresh HTTP/1.1 connection and caches H1.1 preference per host)
 * - Transient Conscrypt TCP-reset/Broken-pipe `SSLException`s (excluding handshake/cert errors)
 * - Dead/stale Wi-Fi or stopped-VPN system HTTP proxies (falls back to direct after proxy failure)
 *
 * The caller owns the returned [Response].
 */
internal class MobileInferenceTransport(
    private val base: OkHttpClient,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    /** Marker for an in-memory [RequestBody] that sets `isOneShot() = true` to suppress OkHttp's
     * internal follow-up retries yet can safely re-emit its exact bytes on a transport-approved retry. */
    internal interface RepeatableOneShotBody

    private val http1FallbackUntilNs = ConcurrentHashMap<String, Long>()
    private val nonPersistentUntilNs = ConcurrentHashMap<String, Long>()

    fun clearProtocolFallbacks() {
        http1FallbackUntilNs.clear()
        nonPersistentUntilNs.clear()
    }

    @Throws(IOException::class)
    fun execute(
        request: Request,
        onCallCreated: ((Call) -> Unit)? = null,
        longReasoning: Boolean = false,
        current: () -> Boolean,
    ): Response {
        val wireRequest = if (request.headers.values("Accept").any(::acceptsEventStream)) {
            request.newBuilder().header("Accept-Encoding", "identity").build()
        } else {
            request
        }
        val originalBody = wireRequest.body
        val bodyRepeatable = originalBody == null || !originalBody.isOneShot() || originalBody is RepeatableOneShotBody
        val post = wireRequest.oneShot()
        val hostKey = "${wireRequest.url.host.lowercase(Locale.ROOT)}:${wireRequest.url.port}"
        val supportsHttp1 = base.protocols.contains(Protocol.HTTP_1_1)

        val failedAddresses = LinkedHashSet<InetAddress>()
        val failedFamilies = LinkedHashSet<Class<out InetAddress>>()
        var failedProxyAttempts = 0
        var bypassSystemProxy = false
        var forceHttp1 = supportsHttp1 && isActive(http1FallbackUntilNs, hostKey)
        // HTTP/1.0 defaults to closing the socket even when a Content-Length is present.
        // A second POST on that socket may be lost after the write and cannot safely be replayed.
        val origin = "${wireRequest.url.scheme}://$hostKey"
        var useFreshPool = isActive(nonPersistentUntilNs, origin)
        var genericRetriesUsed = 0
        var strategyRetriesUsed = 0

        fun checkCurrent(call: Call) {
            if (call.isCanceled() || Thread.currentThread().isInterrupted || !current()) {
                throw InterruptedIOException("Model session closed")
            }
        }

        var attempt = 0
        while (true) {
            attempt++
            val committed = AtomicBoolean(false)
            var probe = AttemptProbe(EventListener.NONE)
            val builder = base.newBuilder()
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .eventListenerFactory { call ->
                    val delegate = base.eventListenerFactory.create(call)
                    AttemptProbe(delegate).also { probe = it }
                }
                .addNetworkInterceptor { chain ->
                    // Last interceptor, immediately BEFORE CallServerInterceptor.requestHeadersStart.
                    // Fence off even a follow-up inside the same Call.
                    checkCurrent(chain.call())
                    if (!committed.compareAndSet(false, true)) throw ProtocolException("Inference already sent")
                    chain.proceed(chain.request())
                }

            // Slow reasoning may leave a quiet interval before the first valid SSE frame.
            // Only extend this call's read-idle budget. Keep connect, write, cancellation
            // and all pre-send retry gates unchanged, including after a pool switch.
            if (longReasoning && base.readTimeoutMillis in 1 until 240_000) {
                builder.readTimeout(240, TimeUnit.SECONDS)
            }
            if (useFreshPool) {
                // Keep the same dispatcher, TLS settings and credentials without evicting other live calls.
                builder.connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            }
            if (forceHttp1 && supportsHttp1) {
                builder.protocols(listOf(Protocol.HTTP_1_1))
            }
            if (bypassSystemProxy) {
                builder.proxy(Proxy.NO_PROXY)
            }
            if (failedAddresses.isNotEmpty() || failedFamilies.isNotEmpty()) {
                val failedSet = failedAddresses.toSet()
                val familySet = failedFamilies.toSet()
                builder.dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        val addresses = base.dns.lookup(hostname)
                        if (hostname != request.url.host || addresses.size <= 1) return addresses
                        return addresses.sortedBy { addr ->
                            when {
                                addr in failedSet -> 2
                                addr.javaClass in familySet -> 1
                                else -> 0
                            }
                        }
                    }
                })
            }

            val call = builder.build().newCall(post)
            onCallCreated?.invoke(call)
            try {
                checkCurrent(call)
                val response = call.execute()
                try {
                    checkCurrent(call)
                    if (response.protocol == Protocol.HTTP_1_0 &&
                        response.headers.values("Connection").none { it.equals("keep-alive", true) }) {
                        remember(nonPersistentUntilNs, origin)
                    }
                    return response
                } catch (failure: Exception) {
                    response.close()
                    throw failure
                }
            } catch (failure: IOException) {
                if (call.isCanceled() || Thread.currentThread().isInterrupted || !current()) {
                    throw failure
                }
                if (attempt >= MAX_TOTAL_ATTEMPTS) throw failure

                val wasCommitted = committed.get()
                val h2Unprocessed = isRfcUnprocessedHttp2(failure)
                val h2ResetBeforeHeaders = !probe.responseHeadersReceived &&
                    !forceHttp1 && supportsHttp1 && isHttp2ProtocolReset(failure)
                val stalePoolFailure = wasCommitted && probe.reusedConnection &&
                    !probe.responseHeadersReceived && isStalePoolRecoverable(failure)
                // If CallServerInterceptor never even started writing request headers (e.g. a fresh H2
                // connection dropped during preface/SETTINGS or a proxy died immediately after TCP connect),
                // zero bytes of the HTTP request left the phone, so retry is 100% duplicate-free.
                val preHeaderFailure = !probe.requestHeadersStarted && !probe.requestBodyStarted &&
                    isPreHeaderRecoverable(failure)

                // A repeatable body is not an idempotent operation. Once writing starts,
                // only REFUSED_STREAM or a shutdown before stream creation is conclusive.
                // Pool reuse, EOF and generic H2 resets do not prove rejection.
                val canRetry = !probe.responseHeadersReceived && when {
                    preHeaderFailure -> true
                    !h2Unprocessed -> false
                    !probe.requestBodyStarted -> true
                    else -> failure is StreamResetException && bodyRepeatable
                }
                if (!canRetry) throw failure
                checkCurrent(call)

                // Determine whether this failure unlocks a concrete new recovery strategy
                // (distinct IP/family, H2->H1.1 downgrade, stale pool -> fresh socket, or dead proxy -> direct).
                var strategyUnlocked = false

                probe.failedDirectAddress?.let { badAddr ->
                    if (failedAddresses.add(badAddr)) strategyUnlocked = true
                    failedFamilies.add(badAddr.javaClass)
                }

                val proxyFailed = probe.failedProxy != null ||
                    (probe.lastUsedProxy != null && !probe.requestHeadersStarted)
                if (proxyFailed && !bypassSystemProxy) {
                    failedProxyAttempts++
                    val unambiguouslyDeadProxy = failure is java.net.ConnectException ||
                        failure is UnknownHostException
                    if (unambiguouslyDeadProxy || failedProxyAttempts >= 2) {
                        bypassSystemProxy = true
                    }
                    strategyUnlocked = true
                }

                val h2Involved = probe.negotiatedProtocol == Protocol.HTTP_2 ||
                    h2Unprocessed || h2ResetBeforeHeaders
                if (supportsHttp1 && !forceHttp1 && h2Involved &&
                    (h2Unprocessed || h2ResetBeforeHeaders || stalePoolFailure ||
                        !probe.requestHeadersStarted || failure is ProtocolException)) {
                    forceHttp1 = true
                    if (h2ResetBeforeHeaders || failure is ConnectionShutdownException ||
                        (!probe.requestHeadersStarted && probe.negotiatedProtocol == Protocol.HTTP_2)) {
                        remember(http1FallbackUntilNs, hostKey)
                    }
                    strategyUnlocked = true
                }

                if (stalePoolFailure && !useFreshPool) {
                    strategyUnlocked = true
                }

                if (strategyUnlocked) {
                    if (strategyRetriesUsed >= MAX_STRATEGY_RETRIES) throw failure
                    strategyRetriesUsed++
                } else {
                    if (genericRetriesUsed >= MAX_GENERIC_RETRIES) throw failure
                    genericRetriesUsed++
                }

                useFreshPool = true
            }
        }
    }

    private fun acceptsEventStream(value: String): Boolean = value.split(',').any { mediaType ->
        mediaType.substringBefore(';').trim().equals("text/event-stream", ignoreCase = true)
    }

    private fun isActive(cache: ConcurrentHashMap<String, Long>, hostKey: String): Boolean {
        val until = cache[hostKey] ?: return false
        if (nanoTime() < until) return true
        cache.remove(hostKey, until)
        return false
    }

    private fun remember(cache: ConcurrentHashMap<String, Long>, hostKey: String) {
        if (cache.size >= MAX_FALLBACK_HOSTS && !cache.containsKey(hostKey)) cache.clear()
        cache[hostKey] = nanoTime() + HTTP1_FALLBACK_TTL_NS
    }

    private fun isPreHeaderRecoverable(failure: IOException): Boolean =
        failure is SocketException ||
            failure is SocketTimeoutException ||
            failure is UnknownHostException ||
            failure is EOFException ||
            failure is ConnectionShutdownException ||
            failure is StreamResetException ||
            isTransientSslTransportDrop(failure) ||
            (failure.javaClass == IOException::class.java && isKnownTransientMessage(failure.message))

    private fun isStalePoolRecoverable(failure: IOException): Boolean =
        failure is EOFException ||
            failure is SocketException ||
            failure is ConnectionShutdownException ||
            failure is StreamResetException ||
            isTransientSslTransportDrop(failure) ||
            (failure.javaClass == IOException::class.java && isKnownTransientMessage(failure.message))

    private fun isRfcUnprocessedHttp2(failure: IOException): Boolean =
        failure is ConnectionShutdownException ||
            (failure is StreamResetException && failure.errorCode == ErrorCode.REFUSED_STREAM)

    private fun isHttp2ProtocolReset(failure: IOException): Boolean =
        failure is StreamResetException && failure.errorCode in RECOVERABLE_H2_RESET_CODES

    /**
     * Conscrypt / BoringSSL wraps OS-level TCP resets and broken pipes on dead pooled sockets or
     * mid-handshake cellular/VPN drops as [SSLException] or [SSLHandshakeException] with a socket
     * reset / EOF cause or message. Never retry certificate verification failures
     * ([SSLPeerUnverifiedException], [java.security.cert.CertificateException],
     * [java.security.cert.CertPathValidatorException]) or generic TLS handshake rejections.
     */
    private fun isTransientSslTransportDrop(failure: IOException): Boolean {
        if (failure !is SSLException) return false
        if (failure is SSLPeerUnverifiedException) return false
        var c: Throwable? = failure
        while (c != null) {
            if (c is java.security.cert.CertificateException ||
                c is java.security.cert.CertPathValidatorException) {
                return false
            }
            c = c.cause
        }
        val cause = failure.cause
        if (cause is SocketException || cause is EOFException) return true
        val msg = failure.message.orEmpty().lowercase(Locale.ROOT)
        return "connection reset" in msg ||
            "broken pipe" in msg ||
            "connection closed by peer" in msg ||
            "software caused connection abort" in msg ||
            "unexpected end of stream" in msg
    }

    private fun isKnownTransientMessage(message: String?): Boolean {
        val msg = message?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return msg == "connection closed" ||
            msg.startsWith("unexpected end of stream") ||
            msg == "connection reset" ||
            msg == "broken pipe"
    }

    // OkHttp can still follow a 503 + Retry-After: 0 when connection retries are disabled.
    private fun Request.oneShot(): Request {
        val payload = body ?: return this
        if (payload.isOneShot()) return this
        return newBuilder().method(method, object : RequestBody(), RepeatableOneShotBody {
            override fun contentType() = payload.contentType()
            override fun contentLength() = payload.contentLength()
            override fun isDuplex() = payload.isDuplex()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) = payload.writeTo(sink)
        }).build()
    }

    private class AttemptProbe(
        private val delegate: EventListener,
    ) : EventListener() {
        @Volatile var connectStarted = false
        @Volatile var connectionAcquired = false
        @Volatile var reusedConnection = false
        @Volatile var negotiatedProtocol: Protocol? = null
        @Volatile var requestHeadersStarted = false
        @Volatile var requestBodyStarted = false
        @Volatile var responseHeadersReceived = false
        @Volatile var failedDirectAddress: InetAddress? = null
        @Volatile var failedProxy: Proxy? = null
        @Volatile var lastUsedProxy: Proxy? = null

        override fun callStart(call: Call) = delegate.callStart(call)
        override fun proxySelectStart(call: Call, url: HttpUrl) = delegate.proxySelectStart(call, url)
        override fun proxySelectEnd(call: Call, url: HttpUrl, proxies: List<Proxy>) =
            delegate.proxySelectEnd(call, url, proxies)
        override fun dnsStart(call: Call, domainName: String) = delegate.dnsStart(call, domainName)
        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) =
            delegate.dnsEnd(call, domainName, inetAddressList)

        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            connectStarted = true
            if (proxy.type() != Proxy.Type.DIRECT) lastUsedProxy = proxy
            delegate.connectStart(call, inetSocketAddress, proxy)
        }

        override fun secureConnectStart(call: Call) = delegate.secureConnectStart(call)
        override fun secureConnectEnd(call: Call, handshake: Handshake?) = delegate.secureConnectEnd(call, handshake)

        override fun connectEnd(
            call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?,
        ) {
            if (protocol != null) negotiatedProtocol = protocol
            delegate.connectEnd(call, inetSocketAddress, proxy, protocol)
        }

        override fun connectFailed(
            call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy,
            protocol: Protocol?, ioe: IOException,
        ) {
            if (proxy.type() == Proxy.Type.DIRECT) {
                failedDirectAddress = inetSocketAddress.address
            } else {
                failedProxy = proxy
            }
            delegate.connectFailed(call, inetSocketAddress, proxy, protocol, ioe)
        }

        override fun connectionAcquired(call: Call, connection: Connection) {
            connectionAcquired = true
            if (!connectStarted) reusedConnection = true
            negotiatedProtocol = connection.protocol()
            delegate.connectionAcquired(call, connection)
        }

        override fun connectionReleased(call: Call, connection: Connection) =
            delegate.connectionReleased(call, connection)
        override fun requestHeadersStart(call: Call) {
            requestHeadersStarted = true
            delegate.requestHeadersStart(call)
        }
        override fun requestHeadersEnd(call: Call, request: Request) = delegate.requestHeadersEnd(call, request)

        override fun requestBodyStart(call: Call) {
            requestBodyStarted = true
            delegate.requestBodyStart(call)
        }

        override fun requestBodyEnd(call: Call, byteCount: Long) = delegate.requestBodyEnd(call, byteCount)
        override fun requestFailed(call: Call, ioe: IOException) = delegate.requestFailed(call, ioe)
        override fun responseHeadersStart(call: Call) = delegate.responseHeadersStart(call)

        override fun responseHeadersEnd(call: Call, response: Response) {
            responseHeadersReceived = true
            delegate.responseHeadersEnd(call, response)
        }

        override fun responseBodyStart(call: Call) = delegate.responseBodyStart(call)
        override fun responseBodyEnd(call: Call, byteCount: Long) = delegate.responseBodyEnd(call, byteCount)
        override fun responseFailed(call: Call, ioe: IOException) = delegate.responseFailed(call, ioe)
        override fun callEnd(call: Call) = delegate.callEnd(call)
        override fun callFailed(call: Call, ioe: IOException) = delegate.callFailed(call, ioe)
        override fun canceled(call: Call) = delegate.canceled(call)
    }

    private companion object {
        const val MAX_GENERIC_RETRIES = 1
        const val MAX_STRATEGY_RETRIES = 4
        const val MAX_TOTAL_ATTEMPTS = 5
        const val MAX_FALLBACK_HOSTS = 64
        val HTTP1_FALLBACK_TTL_NS = TimeUnit.MINUTES.toNanos(10)

        val RECOVERABLE_H2_RESET_CODES = setOf(
            ErrorCode.REFUSED_STREAM,
            ErrorCode.PROTOCOL_ERROR,
            ErrorCode.INTERNAL_ERROR,
            ErrorCode.ENHANCE_YOUR_CALM,
            ErrorCode.COMPRESSION_ERROR,
            ErrorCode.FLOW_CONTROL_ERROR,
            ErrorCode.SETTINGS_TIMEOUT,
            ErrorCode.FRAME_SIZE_ERROR,
        )
    }
}
