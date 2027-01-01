// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bridge.ResponsesRelayPolicy.Refusal
import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class RelayRefusalDiagnosisTest {
    private val json = "application/json".toMediaType()
    private val request = Request.Builder().url("https://relay.invalid/v1/responses")
        .post("{}".toRequestBody(json)).build()
    private val billing = """{"error":{"type":"billing_error","message":"Insufficient balance"}}"""

    private fun reply(raw: String, status: Int = 403, chunked: Boolean = false): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Rejected")
            .body(if (chunked) Buffer().writeUtf8(raw).asResponseBody(json, -1L) else raw.toResponseBody(json))
            .build()

    @Test fun recognizesOnlyExplicitServiceErrorsAndLeavesTheBodyIntact() {
        for ((expected, raw) in listOf(
            Refusal.QUOTA to billing,
            Refusal.QUOTA to """{"code":"INSUFFICIENT_BALANCE","message":"restricted"}""",
            Refusal.QUOTA to """{"error":{"type":"new_api_error","error":{"code":"insufficient_user_quota"}}}""",
            Refusal.LIMIT to """{"error":{"code":"rate_limited","type":"rate_limit_error"}}""",
            Refusal.LIMIT to """{"error":{"reason":"CONCURRENCY_LIMIT_EXCEEDED"}}""",
            Refusal.MODEL to """{"error":{"inner_error":{"code":"model_permission_denied"}}}""",
            Refusal.AUTH to """{"error":{"code":403,"status":"PERMISSION_DENIED","details":[
                {"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"API_KEY_INVALID"}]}}""",
            Refusal.SIZE to """{"error":{"type":"context_length_exceeded"}}""",
            Refusal.REGION to """{"error":{"code":"unsupported_country_region_territory"}}""",
            Refusal.POLICY to """{"error":{"innererror":{"code":"content_policy_violation"}}}""",
            Refusal.CHANNEL to """{"error":{"code":"no_available_channel"}}""",
        )) {
            for (chunked in listOf(false, true)) reply(raw, chunked = chunked).use { response ->
                val checked = ResponsesRelayPolicy.probeOnce(response)
                assertEquals(raw, expected, ResponsesRelayPolicy.refusal(checked))
                assertEquals(raw, expected, ResponsesRelayPolicy.refusal(checked))
                assertEquals(raw, checked.body!!.string())
            }
        }
        reply("""{"error":{"code":"quota_exhausted"}}""", 429).use {
            assertEquals(Refusal.QUOTA, ResponsesRelayPolicy.refusal(it))
        }
    }

    @Test fun unrelatedTextMalformedFieldsAndContradictionsStayUnclassified() {
        for (raw in listOf(
            """{"error":{"message":"insufficient balance"}}""",
            """{"error":{"type":"billing_error","message":"not an insufficient balance error"}}""",
            """{"error":{"type":"billing_error","message":"insufficient balance","code":"invalid_api_key"}}""",
            """{"code":"invalid_token","error":{"code":"insufficient_quota"}}""",
            """{"error":{"code":"model_not_allowed","innererror":{"code":"rate_limited"}}}""",
            """{"error":{"code":"model_not_allowed","code":"rate_limited"}}""",
            """{"error":{"type":"permission_error","status":"PERMISSION_DENIED"}}""",
            """{"error":{"message":"model_not_allowed","metadata":{"code":"insufficient_balance"}}}""",
            """{"error":{"details":[{"reason":"API_KEY_INVALID"}]}}""",
            """{"error":{"details":[{"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"API_KEY_INVALID"}],
                "type":"rate_limit_error"}}""",
            """{"error":{"code":["invalid_api_key"]}}""",
            "<html>insufficient_quota</html>",
            billing.padEnd(16_385),
        )) reply(raw).use { assertNull(raw, ResponsesRelayPolicy.refusal(it)) }
        for (status in listOf(200, 401, 404, 503)) reply(billing, status).use {
            assertNull(ResponsesRelayPolicy.refusal(it))
        }
    }

    @Test fun diagnosisNeverChangesProtocolOrRetriesAnInferenceOrLeaksDetails() {
        val input = Json.parseToJsonElement("""{"stream":true,"store":false,"input":"hello"}""").jsonObject
        for (raw in listOf(billing,
            """{"error":{"code":"model_permission_denied","message":"private-content"}}""",
            """{"error":{"code":"no_available_channel","message":"private-content"}}""",
            """{"error":{"type":"unsupported_country_region_territory","message":"private-content"}}""",
            """{"error":{"code":"policy_denied","message":"private-content"}}""")) {
            var sends = 0
            val out = ByteArrayOutputStream()
            assertTrue(SolEmbeddedAgentRuntime.forwardNativeResponse(out, request = input) {
                sends++
                val checked = CcSwitchChatFailover.checkRejection(reply(raw), hasNext = true)
                assertEquals(ResponsesRelayPolicy.Decision.KEEP, ResponsesRelayPolicy.classify(checked))
                assertFalse(ResponsesRelayPolicy.missingChatEndpoint(checked))
                checked
            })
            assertEquals(1, sends)
            val wire = out.toString("UTF-8")
            assertTrue(wire.startsWith("HTTP/1.1 403"))
            assertFalse(wire.contains("private-content"))
            assertFalse(wire.contains("Insufficient balance"))
            assertFalse(wire.contains("relay.invalid"))
        }
    }
}
