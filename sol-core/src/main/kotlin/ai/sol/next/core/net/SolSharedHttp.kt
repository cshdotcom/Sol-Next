/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.net

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okio.Buffer
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

/**
 * Process-wide shared OkHttpClient pool & mobile low-latency network core so mesh chat,
 * Codex CLI proxy, Dot, Termux proxy, OTA, and MCP reuse one tuned thread pool, connection pool,
 * soft-refreshing DNS cache, empirically ranked IP order, and low-latency TCP sockets.
 */
object SolSharedHttp {
    private const val DNS_CACHE_TTL_NS = 60_000_000_000L
    private const val DNS_SOFT_REFRESH_NS = 45_000_000_000L
    private const val DNS_CACHE_MAX_HOSTS = 128
    private const val IP_SCORE_TTL_NS = 5L * 60_000_000_000L
    private const val IP_SCORE_MAX_ENTRIES = 256
    private const val TCP_SOCKET_BUFFER_BYTES = 262_144 // 256 KiB for high-BDP 5G / Wi-Fi 6 streams

    private data class CachedDnsEntry(
        val addresses: List<InetAddress>,
        val cachedAtNs: Long,
        val expiresAtNs: Long,
        val refreshing: AtomicBoolean = AtomicBoolean(false),
    )

    private data class IpHealth(
        val ewmaRttMs: Double,
        val failures: Int,
        val updatedAtNs: Long,
    )

    private val dnsCache = ConcurrentHashMap<String, CachedDnsEntry>()
    private val ipHealth = ConcurrentHashMap<String, IpHealth>()
    private val dnsRefreshExecutor: ExecutorService by lazy {
        Executors.newFixedThreadPool(2) { r ->
            Thread(r, "sol-dns-refresh").apply { isDaemon = true }
        }
    }

    private fun isCacheableHostname(hostname: String): Boolean {
        val h = hostname.trim().lowercase(Locale.ROOT)
        if (h.isEmpty() || h == "localhost" || h.endsWith(".local")) return false
        if (':' in h) return false // IPv6 literal
        // Skip IPv4 literals (digits & dots only)
        var allIpChars = true
        for (c in h) {
            if (c !in '0'..'9' && c != '.') {
                allIpChars = false
                break
            }
        }
        return !allIpChars
    }

    /** Clears DNS cache and empirical IP health scores (invoked on Wi-Fi <-> 5G / VPN / DNS handoffs). */
    fun clearDnsCache() {
        dnsCache.clear()
        ipHealth.clear()
    }

    /** Records a fast successful TCP connect RTT for [address] so future turns prefer the fastest CDN edge IP. */
    fun recordConnectSuccess(address: InetAddress, rttMs: Long, nanoTime: () -> Long = System::nanoTime) {
        val key = address.hostAddress ?: return
        if (address.isLoopbackAddress) return
        val now = nanoTime()
        val clamped = rttMs.coerceIn(1L, 15_000L).toDouble()
        if (ipHealth.size >= IP_SCORE_MAX_ENTRIES && !ipHealth.containsKey(key)) {
            ipHealth.clear()
        }
        ipHealth.compute(key) { _, prev ->
            val nextRtt = if (prev != null && now - prev.updatedAtNs < IP_SCORE_TTL_NS && prev.failures == 0) {
                prev.ewmaRttMs * 0.65 + clamped * 0.35
            } else {
                clamped
            }
            IpHealth(ewmaRttMs = nextRtt, failures = 0, updatedAtNs = now)
        }
    }

    /** Demotes an IP address that failed/timed out on TCP connect so retries and future turns route around it immediately. */
    fun recordConnectFailure(address: InetAddress, nanoTime: () -> Long = System::nanoTime) {
        val key = address.hostAddress ?: return
        if (address.isLoopbackAddress) return
        val now = nanoTime()
        if (ipHealth.size >= IP_SCORE_MAX_ENTRIES && !ipHealth.containsKey(key)) {
            ipHealth.clear()
        }
        ipHealth.compute(key) { _, prev ->
            val nextFails = ((prev?.takeIf { now - it.updatedAtNs < IP_SCORE_TTL_NS }?.failures ?: 0) + 1).coerceAtMost(8)
            IpHealth(ewmaRttMs = prev?.ewmaRttMs ?: 5_000.0, failures = nextFails, updatedAtNs = now)
        }
    }

    /**
     * Dual-stack mobile networks (especially 5G cellular & home routers) frequently advertise
     * broken or blackholed IPv6 routes alongside working IPv4 addresses. Ordering healthy,
     * lowest-RTT IPv4 addresses ahead of IPv6 avoids single-shot IPv6 connection stalls while
     * preserving full IPv6 support on IPv6-only / NAT64 networks and steering away from failed edge IPs.
     */
    fun orderAddressesPreferIpv4(
        addresses: List<InetAddress>,
        nanoTime: () -> Long = System::nanoTime,
    ): List<InetAddress> {
        if (addresses.size <= 1) return addresses
        val now = nanoTime()
        // Fast path when no empirical scores exist for any address in this batch.
        var hasScores = false
        for (addr in addresses) {
            val h = addr.hostAddress?.let { ipHealth[it] }
            if (h != null && now - h.updatedAtNs < IP_SCORE_TTL_NS) {
                hasScores = true
                break
            }
        }
        if (!hasScores) {
            var hasV4 = false
            var hasOther = false
            for (addr in addresses) {
                if (addr is Inet4Address) hasV4 = true else hasOther = true
                if (hasV4 && hasOther) break
            }
            if (!hasV4 || !hasOther) return addresses
            val ipv4 = ArrayList<InetAddress>(addresses.size)
            val other = ArrayList<InetAddress>(addresses.size)
            for (addr in addresses) {
                if (addr is Inet4Address) ipv4.add(addr) else other.add(addr)
            }
            ipv4.addAll(other)
            return ipv4
        }
        return addresses.sortedWith(
            compareBy<InetAddress> { addr ->
                val h = addr.hostAddress?.let { ipHealth[it] }?.takeIf { now - it.updatedAtNs < IP_SCORE_TTL_NS }
                // Healthy IPs first (tier 0), unknown IPs next (tier 0), failed IPs demoted (tier 1..8)
                h?.failures ?: 0
            }.thenBy { addr ->
                if (addr is Inet4Address) 0 else 1
            }.thenBy { addr ->
                val h = addr.hostAddress?.let { ipHealth[it] }?.takeIf { now - it.updatedAtNs < IP_SCORE_TTL_NS }
                if (h != null && h.failures == 0) h.ewmaRttMs else 1_000_000.0
            },
        )
    }

    /**
     * Applies low-latency mobile socket options (`TCP_NODELAY`, `SO_KEEPALIVE`, `IPTOS_LOWDELAY`
     * DSCP hint for Wi-Fi WMM priority queues, and 256 KiB high-BDP buffers) safely.
     */
    fun tuneLowLatencySocket(socket: Socket) {
        runCatching { socket.tcpNoDelay = true }
        runCatching { socket.keepAlive = true }
        runCatching { socket.trafficClass = 0x10 } // IPTOS_LOWDELAY -> Wi-Fi WMM priority / QoS
        runCatching { socket.sendBufferSize = TCP_SOCKET_BUFFER_BYTES }
        runCatching { socket.receiveBufferSize = TCP_SOCKET_BUFFER_BYTES }
    }

    /**
     * SocketFactory that applies low-latency TCP options to every outgoing connection and
     * continuously tracks per-IP TCP connect RTT / failure telemetry for fastest-edge ranking.
     */
    val lowLatencySocketFactory: SocketFactory = object : SocketFactory() {
        private fun trackedSocket(): Socket = object : Socket() {
            override fun connect(endpoint: SocketAddress?, timeout: Int) {
                tuneLowLatencySocket(this)
                val inet = (endpoint as? InetSocketAddress)?.address
                val t0 = System.nanoTime()
                try {
                    super.connect(endpoint, timeout)
                    tuneLowLatencySocket(this)
                    if (inet != null) {
                        val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                        recordConnectSuccess(inet, ms)
                    }
                } catch (io: IOException) {
                    if (inet != null) recordConnectFailure(inet)
                    throw io
                }
            }
        }

        override fun createSocket(): Socket = trackedSocket().also(::tuneLowLatencySocket)

        override fun createSocket(host: String?, port: Int): Socket =
            Socket(host, port).also(::tuneLowLatencySocket)

        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            Socket(host, port, localHost, localPort).also(::tuneLowLatencySocket)

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            Socket(host, port).also(::tuneLowLatencySocket)

        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            Socket(address, port, localAddress, localPort).also(::tuneLowLatencySocket)
    }

    fun cachedDns(
        delegate: Dns = Dns.SYSTEM,
        softRefresh: Boolean = false,
        nanoTime: () -> Long = System::nanoTime,
    ): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val cacheable = isCacheableHostname(hostname)
            val key = if (cacheable) hostname.trim().lowercase(Locale.ROOT) else ""
            if (cacheable) {
                val now = nanoTime()
                val hit = dnsCache[key]
                if (hit != null) {
                    if (now < hit.expiresAtNs) {
                        if (softRefresh && now - hit.cachedAtNs >= DNS_SOFT_REFRESH_NS &&
                            hit.refreshing.compareAndSet(false, true)
                        ) {
                            runCatching {
                                dnsRefreshExecutor.execute {
                                    try {
                                        val refreshed = delegate.lookup(hostname)
                                        if (refreshed.isNotEmpty() && dnsCache[key] === hit) {
                                            val ts = nanoTime()
                                            dnsCache[key] = CachedDnsEntry(
                                                addresses = refreshed,
                                                cachedAtNs = ts,
                                                expiresAtNs = ts + DNS_CACHE_TTL_NS,
                                            )
                                        }
                                    } catch (_: Throwable) {
                                        hit.refreshing.set(false)
                                    }
                                }
                            }.onFailure { hit.refreshing.set(false) }
                        }
                        return orderAddressesPreferIpv4(hit.addresses, nanoTime)
                    }
                    dnsCache.remove(key, hit)
                }
            }
            val raw = delegate.lookup(hostname)
            val ordered = orderAddressesPreferIpv4(raw, nanoTime)
            if (cacheable && raw.isNotEmpty()) {
                val now = nanoTime()
                if (dnsCache.size >= DNS_CACHE_MAX_HOSTS && !dnsCache.containsKey(key)) {
                    dnsCache.clear()
                }
                dnsCache[key] = CachedDnsEntry(
                    addresses = raw,
                    cachedAtNs = now,
                    expiresAtNs = now + DNS_CACHE_TTL_NS,
                )
            }
            return ordered
        }
    }

    val resilientDns: Dns = cachedDns(softRefresh = true)

    /**
     * Pluggable per-request ECDSA Proof-of-Possession signer bound by `SolNextApp` for requests
     * targeting `/v2/trial/v1/` (4-Team Council anti-abuse design: prevents exporting trial tokens).
     */
    @Volatile
    var trialPoPHeadersProvider: ((method: String, path: String, bodyBytes: ByteArray) -> Map<String, String>)? = null

    // Exact origin of SolTrialGatewayClient.DEFAULT_TRIAL_GATEWAY_URL. A model provider's
    // base URL (including its path) must never grant it access to the device signer.
    private const val TRIAL_HOST = "webui.67-230-181-51.sslip.io"

    /** Null for ordinary traffic, empty for a trusted trial request that could not be signed. */
    internal fun trialPoPHeaders(url: HttpUrl, method: String, body: () -> ByteArray): Map<String, String>? {
        if (!url.isHttps || url.host != TRIAL_HOST || url.port != 443 ||
            url.username.isNotEmpty() || url.password.isNotEmpty() ||
            !url.encodedPath.startsWith("/v2/trial/v1/")
        ) return null
        val provider = trialPoPHeadersProvider ?: return emptyMap()
        return runCatching { provider(method, url.encodedPath, body()) }.getOrDefault(emptyMap())
    }

    private val trialPoPInterceptor = Interceptor { chain ->
        val req = chain.request()
        val host = req.header("Host")
        if (host != null && !host.equals(TRIAL_HOST, true) && !host.equals("$TRIAL_HOST:443", true)) {
            return@Interceptor chain.proceed(req)
        }
        val headers = trialPoPHeaders(req.url, req.method) {
            val buffer = Buffer()
            req.body?.writeTo(buffer)
            buffer.readByteArray()
        }
        if (headers.isNullOrEmpty()) return@Interceptor chain.proceed(req)
        val signed = req.newBuilder()
        headers.forEach { (k, v) -> if (v.isNotBlank()) signed.header(k, v) }
        // Keep proofs local to this exchange. Redirects and retries must start from
        // the unsigned request and re-evaluate the destination before signing.
        chain.proceed(signed.build()).newBuilder().request(req).build()
    }

    val baseClient: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            // Avoid starving parallel model turns, streaming tool calls, OTA, and search on default caps.
            maxRequests = 96
            maxRequestsPerHost = 16
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .socketFactory(lowLatencySocketFactory)
            // Keep warm TLS 1.3 + HTTP/2 sockets across multi-minute reading/thinking pauses while
            // 25s HTTP/2 PING frames keep mobile carrier NAT alive and detect dead sockets proactively.
            .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
            .pingInterval(25, TimeUnit.SECONDS)
            .dns(resilientDns)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .addNetworkInterceptor(trialPoPInterceptor)
            .connectTimeout(12_000, TimeUnit.MILLISECONDS)
            .writeTimeout(30_000, TimeUnit.MILLISECONDS)
            .readTimeout(90_000, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun newBuilder(): OkHttpClient.Builder = baseClient.newBuilder()

    fun evictIdleConnections() {
        clearDnsCache()
        runCatching { baseClient.connectionPool.evictAll() }
    }
}
