/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.net

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.util.concurrent.TimeUnit

/**
 * Process-wide shared OkHttpClient pool so mesh chat, OTA, release updater, Zero-GUI MCP,
 * Brave Search, and realtime call sockets reuse a single thread pool and connection pool instead
 * of spawning independent OkHttp dispatchers & thread pools.
 */
object SolSharedHttp {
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
