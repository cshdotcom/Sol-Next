/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.net

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okio.Buffer
import java.util.concurrent.TimeUnit

/**
 * Process-wide shared OkHttpClient pool so mesh chat, OTA, release updater, Zero-GUI MCP,
 * Brave Search, and realtime call sockets reuse a single thread pool and connection pool instead
 * of spawning independent OkHttp dispatchers & thread pools.
 */
object SolSharedHttp {
    /**
     * Pluggable per-request ECDSA Proof-of-Possession signer bound by `SolNextApp` for requests
     * targeting `/v2/trial/v1/` (4-Team Council anti-abuse design: prevents exporting trial tokens).
     */
    @Volatile
    var trialPoPHeadersProvider: ((method: String, path: String, bodyBytes: ByteArray) -> Map<String, String>)? = null

    private val trialPoPInterceptor = Interceptor { chain ->
        val req = chain.request()
        val provider = trialPoPHeadersProvider
        if (provider == null || !req.url.encodedPath.contains("/v2/trial/v1/")) {
            return@Interceptor chain.proceed(req)
        }
        val bodyBytes = runCatching {
            val body = req.body ?: return@runCatching ByteArray(0)
            val buf = Buffer()
            body.writeTo(buf)
            buf.readByteArray()
        }.getOrDefault(ByteArray(0))
        val headers = runCatching {
            provider(req.method, req.url.encodedPath, bodyBytes)
        }.getOrDefault(emptyMap())
        if (headers.isEmpty()) return@Interceptor chain.proceed(req)
        val b = req.newBuilder()
        headers.forEach { (k, v) -> if (v.isNotBlank()) b.header(k, v) }
        chain.proceed(b.build())
    }

    val baseClient: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            // Avoid starving 6-stream OTA / parallel Brave Search / hedged LLM calls on default 5-per-host cap.
            maxRequests = 64
            maxRequestsPerHost = 12
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(12, 180, TimeUnit.SECONDS))
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .addInterceptor(trialPoPInterceptor)
            .connectTimeout(12_000, TimeUnit.MILLISECONDS)
            .writeTimeout(30_000, TimeUnit.MILLISECONDS)
            .readTimeout(90_000, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun newBuilder(): OkHttpClient.Builder = baseClient.newBuilder()

    fun evictIdleConnections() {
        runCatching { baseClient.connectionPool.evictAll() }
    }
}
