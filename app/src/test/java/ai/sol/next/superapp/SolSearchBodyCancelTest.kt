// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.superapp

import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SolSearchBodyCancelTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun cancellingAfterHeadersInterruptsTheBodyWithoutCloudRetry() = runBlocking {
        MockWebServer().use { server ->
            // Two bytes with a gap. The first makes responseBodyStart observable before cancellation.
            server.enqueue(MockResponse().setBody("ab").throttleBody(1L, 3L, TimeUnit.SECONDS))
            server.start()
            val reading = CompletableDeferred<Call>()
            val client = OkHttpClient.Builder().eventListener(object : EventListener() {
                override fun responseBodyStart(call: Call) {
                    reading.complete(call)
                }
            }).build()
            val engine = SolSearchEngine.createForTest(
                storeFile = File(temp.root, "slow-page.enc"),
                cloudBaseUrlProvider = { server.url("/").toString() },
                cloudSessionTokenProvider = { "test" },
                fetchHttpClient = client,
            )
            val page = async { engine.fetch(server.url("/room").toString()) }
            val call = withTimeout(2_000L) { reading.await() }
            withTimeout(1_000L) { page.cancelAndJoin() }
            assertTrue(call.isCanceled())
            assertEquals(1, server.requestCount)
        }
    }
}
