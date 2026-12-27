// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.superapp.SolCcSwitchStore.CcSwitchState
import ai.sol.next.superapp.SolCcSwitchStore.ProviderProfile
import kotlinx.serialization.json.*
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
        for (key in listOf("previous_response_id", "conversation", "prompt", "background"))
            assertFalse(eligible("""{"input":"text","$key":"state"}"""))
        for (item in listOf("""{"role":"assistant","content":"hello"}""", """{"type":"reasoning"}""",
            """{"type":"function_call_output"}""", """{"role":"user","content":[{"type":"input_image"}]}"""))
            assertFalse(eligible("""{"input":[$item,{"role":"user","content":"more"}]}"""))
    }

    @Test fun onlyAnExplicitRejectionCanChangeRouteAndRebuildsTheRequest() {
        fun reply(req: Request, status: Int) = Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
            .code(status).message("test").body("{}".toResponseBody()).build()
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
