// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.auth

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request

/** Process-scoped clients with independent scheduling and shared, credential-free TLS connections. */
internal class SolModelTransport(private val queueMs: Long = 12_000L) {
    private val streams = Dispatcher().apply {
        maxRequests = 96
        maxRequestsPerHost = 16
    }
    private val checks = Dispatcher()
    private val observing = AtomicBoolean()
    private val cleanup = CoroutineScope(Dispatchers.IO)
    private var login: WeakReference<Any>? = null
    private var network: Any? = null
    private var lost = false
    private var vpnActive: Boolean? = null
    private var linkSig: String = ""

    private inner class Clients(val control: OkHttpClient) {
        // A chat may keep its callback occupied for minutes. Heartbeats do not reset
        // the overall deadline. Never replay a request after an ambiguous disconnect.
        val chat = control.newBuilder().dispatcher(streams)
            .readTimeout(4, TimeUnit.MINUTES).callTimeout(30, TimeUnit.MINUTES).build()
        // Allow both server-side account lookups plus network latency.
        val status = control.newBuilder().dispatcher(checks)
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(11, TimeUnit.SECONDS)
            .callTimeout(14, TimeUnit.SECONDS).build()
    }

    @Volatile private var clients = Clients(
        OkHttpClient.Builder()
            .socketFactory(ai.sol.next.core.net.SolSharedHttp.lowLatencySocketFactory)
            .dns(ai.sol.next.core.net.SolSharedHttp.resilientDns)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .pingInterval(25, TimeUnit.SECONDS)
            .connectTimeout(6, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(18, TimeUnit.SECONDS).connectionPool(newPool()).build()
    )

    private fun newPool() = ConnectionPool(8, 5, TimeUnit.MINUTES)

    // One callback per process, registered on the application service. A login object
    // is never captured by the callback and is only compared by identity.
    fun attach(context: Context, owner: Any) {
        bindLogin(owner)
        if (!observing.compareAndSet(false, true)) return
        try {
            val cm = checkNotNull(context.applicationContext.getSystemService(ConnectivityManager::class.java))
            cm.activeNetwork?.let { active ->
                available(active)
                runCatching { cm.getNetworkCapabilities(active) }.getOrNull()?.let { caps ->
                    vpnActive = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                }
                runCatching { cm.getLinkProperties(active) }.getOrNull()?.let { lp ->
                    linkSig = linkSignature(lp)
                }
            }
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = available(network)
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                    capabilitiesChanged(network, caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                    linkChanged(network, linkSignature(linkProperties))
                override fun onLost(network: Network) = disconnected(network)
            })
        } catch (_: RuntimeException) {
            // A restricted network manager does not disable ordinary authenticated calls.
            observing.set(false)
        }
    }

    @Synchronized internal fun bindLogin(owner: Any) {
        val previous = login
        if (previous?.get() === owner) return
        login = WeakReference(owner)
        if (previous != null) rotate()
    }

    @Synchronized internal fun available(next: Any) {
        if (network == next && !lost) return
        if (network != null && !lost) rotate()
        network = next
        lost = false
        vpnActive = null
        linkSig = ""
    }

    @Synchronized internal fun disconnected(previous: Any) {
        if (network != previous || lost) return
        lost = true
        // Retire idle connections immediately. An in-flight stream keeps its socket.
        rotate()
    }

    @Synchronized internal fun capabilitiesChanged(currentNet: Any, vpn: Boolean) {
        if (network == null) available(currentNet)
        if (currentNet != network || lost) return
        val previous = vpnActive
        vpnActive = vpn
        if (previous != null && previous != vpn) rotate()
    }

    @Synchronized internal fun linkChanged(currentNet: Any, signature: String) {
        if (currentNet == network && !lost) linkChanged(signature)
    }

    @Synchronized internal fun linkChanged(signature: String) {
        val previous = linkSig
        linkSig = signature
        if (previous.isNotEmpty() && previous != signature) rotate()
    }

    @Synchronized internal fun onNetworkChanged() {
        rotate()
    }

    private fun linkSignature(lp: LinkProperties): String = buildString {
        append(lp.interfaceName.orEmpty()).append('|')
        append(lp.dnsServers.joinToString(",") { it.hostAddress.orEmpty() }).append('|')
        append(lp.linkAddresses.joinToString(",") { it.address?.hostAddress.orEmpty() }).append('|')
        append(lp.httpProxy?.let { "${it.host}:${it.port}" }.orEmpty())
    }

    private fun rotate() {
        val old = clients.control
        clients = Clients(old.newBuilder().connectionPool(newPool()).build())
        // An active HTTP/2 stream keeps its old connection. No dispatcher is cancelled.
        cleanup.launch { old.connectionPool.evictAll() }
    }

    internal fun client(request: Request): OkHttpClient {
        val snapshot = clients
        return when {
            SolModelStatus.accepts(request) -> snapshot.status
            request.method == "POST" && request.url == SolModelServiceProtocol.chatUrl -> snapshot.chat
            else -> snapshot.control
        }
    }

    // OkHttp 4 starts the call timeout only after leaving its async queue.
    // Complete this separate guard at dispatcher entry, before DNS or TLS work.
    suspend fun <T> dispatch(
        request: Request,
        freshStatus: Boolean = false,
        exchange: suspend (OkHttpClient.Builder) -> T,
    ): T = supervisorScope {
        val started = CompletableDeferred<Boolean>()
        val builder = client(request).newBuilder().addInterceptor { chain ->
            // Claim dispatch before proceeding. A timeout and a newly free slot
            // can race, but only one can complete the gate.
            if (!started.complete(true) || chain.call().isCanceled()) throw ModelServiceUnavailable()
            chain.proceed(chain.request())
        }
        if (freshStatus && SolModelStatus.accepts(request)) {
            // A suspect socket should not force unrelated healthy connections to close.
            builder.connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        }
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            try { exchange(builder) } finally { started.complete(true) }
        }
        if (withTimeoutOrNull(queueMs) { started.await() } == null && started.complete(false)) {
            result.cancel()
            if (SolModelStatus.accepts(request)) throw ModelStatusFailure(StatusProblem.TIMEOUT)
            throw ModelServiceUnavailable(stage = ManagedFailureStage.QUEUE)
        }
        result.await()
    }
}
