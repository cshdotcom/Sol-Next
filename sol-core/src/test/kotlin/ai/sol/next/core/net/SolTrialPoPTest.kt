/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.net

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SolTrialPoPTest {
    private val host = "webui.67-230-181-51.sslip.io"
    private val path = "/v2/trial/v1/chat/completions"

    @Test
    fun thirdPartyAndLookalikeEndpointsDoNotReadBodyOrInvokeSigner() {
        val previous = SolSharedHttp.trialPoPHeadersProvider
        var calls = 0
        var reads = 0
        try {
            SolSharedHttp.trialPoPHeadersProvider = { _, _, _ ->
                calls++
                mapOf("X-Sol-Sig" to "unit-proof")
            }
            for (url in listOf(
                "https://provider.example/v2/trial/v1/models",
                "https://$host.example$path",
                "https://$host@provider.example$path",
                "https://user@$host$path",
                "http://$host$path",
                "https://$host:8443$path",
                "https://$host/proxy$path",
                "https://$host/?route=$path",
                "https://$host/v2/trial/v10/chat/completions",
            )) {
                assertNull(url, SolSharedHttp.trialPoPHeaders(url.toHttpUrl(), "POST") {
                    reads++
                    byteArrayOf()
                })
            }
            assertEquals(0, calls)
            assertEquals(0, reads)
        } finally {
            SolSharedHttp.trialPoPHeadersProvider = previous
        }
    }

    @Test
    fun proofIsBoundToOneExchangeAndNotInheritedByRedirects() {
        val previous = SolSharedHttp.trialPoPHeadersProvider
        val signed = mutableListOf<String>()
        val sent = mutableListOf<Request>()
        try {
            SolSharedHttp.trialPoPHeadersProvider = { method, requestPath, body ->
                signed += "$method $requestPath ${body.decodeToString()}"
                mapOf("X-Sol-Sig" to "unit-proof", "Idempotency-Key" to "unit-nonce")
            }
            // Exercise the real per-exchange interceptor in memory, without DNS, TLS or a server.
            val client = OkHttpClient.Builder()
                .addInterceptor(SolSharedHttp.baseClient.networkInterceptors.single())
                .addInterceptor { chain ->
                    sent += chain.request()
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "https://provider.example$path")
                        .body("".toResponseBody())
                        .build()
                }.build()
            val trial = Request.Builder().url("https://$host:443$path")
                .header("Host", host)
                .post("sample".toRequestBody())
                .build()
            val followUp = client.newCall(trial).execute().use { response ->
                assertNull(response.request.header("X-Sol-Sig"))
                assertNull(response.request.header("Idempotency-Key"))
                response.request.newBuilder().url(response.header("Location")!!).removeHeader("Host").build()
            }
            client.newCall(followUp).execute().close()
            client.newCall(trial.newBuilder().header("Host", "provider.example").build()).execute().close()
            assertEquals(listOf("POST $path sample"), signed)
            assertEquals("unit-proof", sent.first().header("X-Sol-Sig"))
            assertTrue(sent.drop(1).all { it.header("X-Sol-Sig") == null && it.header("Idempotency-Key") == null })
        } finally {
            SolSharedHttp.trialPoPHeadersProvider = previous
        }
    }

    @Test
    fun unavailableSignerKeepsTrustedTrialOnOkHttpFallback() {
        val previous = SolSharedHttp.trialPoPHeadersProvider
        try {
            SolSharedHttp.trialPoPHeadersProvider = null
            val url = "https://$host$path".toHttpUrl()
            assertEquals(emptyMap<String, String>(), SolSharedHttp.trialPoPHeaders(url, "POST") { byteArrayOf() })
        } finally {
            SolSharedHttp.trialPoPHeadersProvider = previous
        }
    }
}
