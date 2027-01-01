// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.superapp.SolCcSwitchStore.CcSwitchState
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class CcSwitchChatFailoverTest {
    private val main = ProviderProfile("one", "First", "custom", baseUrl = "https://one.test/v1",
        apiKey = "fixture-one", chatModel = "one-model", protocol = "openai_responses")
    private val backup = main.copy(id = "two", baseUrl = "https://two.test/v1", apiKey = "fixture-two",
        chatModel = "two-model", inFailoverQueue = true)
    private val snapshot = CcSwitchChatFailover.snapshot(main)
    private val state = CcSwitchState(activeChatProfileId = main.id, profiles = listOf(main, backup))
    private fun plan(s: CcSwitchState) = CcSwitchChatFailover.backups(s, snapshot).map { it.id }

    @Test fun queueHonorsEligibilityOrderAndDistinctCredentials() {
        val third = backup.copy(id = "third", apiKey = "fixture-three", failoverPriority = 2)
        val degraded = third.copy(id = "slow", apiKey = "fixture-slow", status = "degraded", failoverPriority = 1)
        assertEquals(listOf("third", "two", "slow"), plan(state.copy(profiles = listOf(
            main, backup, third, degraded, backup.copy(id = "alias"), backup.copy(id = "private", inFailoverQueue = false),
            third.copy(id = "media", category = "image"), third.copy(id = "local", baseUrl = "https://localhost/v1"),
            third.copy(id = "official", baseUrl = "https://api.openai.com/v1"),
            third.copy(id = "missing", apiKey = ""), third.copy(id = "relay", builtInRelay = true),
        ))))
        assertFalse(main.inFailoverQueue)
        assertTrue(plan(state.copy(failoverEnabled = false)).isEmpty())
        assertTrue(plan(state.copy(routingMode = "direct")).isEmpty())
        assertTrue(plan(state.copy(activeChatProfileId = backup.id)).isEmpty())
        assertTrue(plan(state.copy(profiles = listOf(main.copy(apiKey = "changed"), backup))).isEmpty())
        assertTrue(CcSwitchChatFailover.backups(state, snapshot.copy(allowKeylessLocal = true)).isEmpty())
        assertTrue(CcSwitchChatFailover.backups(state, OfficialCodex.subscription().routeSnapshot).isEmpty())
        assertTrue(plan(state.copy(routingMode = "aggregation")).isEmpty())
        assertEquals(emptyList<String>(), plan(state.copy(routingMode = "aggregation",
            profiles = listOf(main, backup.copy(chatModel = main.chatModel)))))
    }

    @Test fun excludesContinuationsToolsHistoryAndAttachments() {
        fun eligible(json: String) = CcSwitchChatFailover.eligible(Json.parseToJsonElement(json).jsonObject)
        assertTrue(eligible("""{"input":"Hello"}"""))
        assertTrue(eligible("""{"input":[{"role":"user","content":[{"type":"input_text","text":"yes"}]}]}"""))
        assertTrue(eligible("""{"input":"hello","store":false,"tools":[{"type":"function","name":"lookup"}]}"""))
        assertFalse(eligible("""{"input":"hello","store":true}"""))
        assertFalse(eligible("""{"input":"hello","tools":[{"type":"mcp","authorization":"private"}]}"""))
        for (key in listOf("previous_response_id", "conversation", "prompt", "background", "mcp_servers", "attachments",
            "actions", "tool_outputs", "plugins", "web_search_options", "payment", "billing"))
            assertFalse(eligible("""{"input":"text","$key":"state"}"""))
        for (item in listOf("""{"role":"assistant","content":"hello"}""", """{"type":"reasoning"}""",
            """{"type":"function_call_output"}""", """{"role":"user","content":[{"type":"input_image"}]}"""))
            assertFalse(eligible("""{"input":[$item,{"role":"user","content":"more"}]}"""))
    }

    @Test fun onlyExplicitUnsubmittedModelOrQuotaRefusalsCanUseAConfiguredBackup() {
        val req = Request.Builder().url(main.baseUrl + "/chat/completions").post("{}".toRequestBody()).build()
        fun reply(raw: String, code: Int = 403, header: String? = null) = Response.Builder()
            .request(req).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
            .apply { if (header != null) header(header, "false") }
            .body(raw.toResponseBody("application/json".toMediaType())).build()
        val explicit = """{"error":{"code":"insufficient_quota","submitted":false}}"""
        for (name in listOf("model_not_found", "insufficient_quota")) {
            assertThrows(CcSwitchChatFailover.RejectedBeforeStream::class.java) {
                CcSwitchChatFailover.checkRejection(reply(explicit.replace("insufficient_quota", name)), true)
            }
        }
        fun keep(response: Response, next: Boolean = true) {
            CcSwitchChatFailover.checkRejection(response, next).use {
                assertEquals(response.code, it.code)
                assertTrue(it.body!!.string().isNotBlank())
            }
        }
        keep(reply(explicit), false)
        for (status in listOf(401, 408, 502, 503, 504, 524)) keep(reply(explicit, status))
        for (key in listOf("Retry-After", "x-should-retry", "X-Request-ID")) keep(reply(explicit, header = key))
        keep(reply(explicit, 429, "x-should-retry"))
        for (code in listOf("invalid_api_key", "unauthorized", "model_not_allowed", "policy_denied", "unknown"))
            keep(reply(explicit.replace("insufficient_quota", code)))
        for (field in listOf("charged", "accepted", "usage", "id", "content", "choices", "type", "submitted"))
            keep(reply(explicit.replace("false", """false,"$field":true""")))
        keep(reply(explicit.replace("false", "true")))
        keep(reply("""{"error":{"code":"insufficient_quota"}}"""))
        keep(reply("""{"error":{"code":"model_not_found","submitted":false},"usage":{}}"""))
    }

    @Test fun ambiguousRefusalsCannotSwitchProfilesAndRemainReadable() {
        val request = Request.Builder().url(main.baseUrl + "/responses").post("{}".toRequestBody()).build()
        for ((status, code) in listOf(403 to "model_not_found", 429 to "rate_limit_exceeded")) {
            val valid = """{"error":{"code":"$code","submitted":false}}"""
            fun reply(raw: String = valid) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(status).message("fixture").body(raw.toResponseBody("application/json".toMediaType()))
            fun keep(builder: Response.Builder, expected: String = valid) {
                CcSwitchChatFailover.checkRejection(builder.build(), true).use {
                    assertEquals(expected, it.body!!.string())
                }
            }
            for (text in listOf("", "{}", "data: [DONE]", valid.dropLast(1),
                """{"error":{"code":"$code"}}""", valid.replace("false", "true"),
                valid.replace("false", """true,"submitted":false"""),
                valid.replace("false", """false,"metadata":{"cost":1}"""),
                valid.replace("false", """false,"retryable":false"""),
                valid.replace("false", """false,"type":"authentication_error""""),
                valid.replace("false", """false,"accepted":true"""),
                valid.replace("false", """false,"charged":true"""))) keep(reply(text), text)
            keep(reply().request(request.newBuilder().get().build()))
            keep(reply().addHeader("X-Should-Retry", "false").addHeader("X-Should-Retry", "true"))
            for ((name, value) in listOf("X-Charged" to "true", "X-Request-ID" to "started",
                "Content-Length" to "8", "Content-Type" to "text/event-stream", "Content-Encoding" to "gzip",
                "Transfer-Encoding" to "chunked", "Retry-After" to "3")) keep(reply().header(name, value))
            keep(reply().body(valid.toResponseBody("text/event-stream".toMediaType())))
        }
    }

    @Test fun onlyAnExplicitRejectionCanChangeRouteAndRebuildsTheRequest() {
        fun reply(req: Request, status: Int) = Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
            .code(status).message("test").body(
                (if (status == 429) """{"error":{"code":"rate_limit_exceeded","submitted":false}}""" else "{}")
                    .toResponseBody("application/json".toMediaType())
            ).build()
        val out = ByteArrayOutputStream()
        val body = Json.parseToJsonElement("""{"input":"hello","model":"source"}""").jsonObject
        val seen = mutableListOf<String>()
        fun forward(p: ProviderProfile, status: Int, more: Boolean) {
            val route = CcSwitchChatFailover.snapshot(p)
            SolEmbeddedAgentRuntime.ResponsesSession(route).forward(body, route, out, false) { request ->
                seen += request.url.host + "/" + request.header("Authorization")
                CcSwitchChatFailover.checkRejection(reply(request, status), more)
            }
        }
        assertThrows(CcSwitchChatFailover.RejectedBeforeStream::class.java) { forward(main, 429, true) }
        assertEquals(0, out.size())
        forward(backup, 200, false)
        assertEquals(listOf("one.test/Bearer fixture-one", "two.test/Bearer fixture-two"), seen)
        assertTrue(out.toString().contains("200 OK"))
        for (code in listOf(200, 401, 403, 408, 429, 500, 502, 503, 504)) {
            val response = reply(Request.Builder().url(main.baseUrl).build(), code)
            response.use { assertSame(it, CcSwitchChatFailover.checkRejection(it, code != 429)) }
        }
    }
}
