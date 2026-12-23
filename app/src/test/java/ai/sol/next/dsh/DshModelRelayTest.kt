package ai.sol.next.dsh

import ai.sol.next.core.net.SolMeshClient
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class DshModelRelayTest {
    private val browser = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .callTimeout(4, TimeUnit.SECONDS).build()

    private fun request(
        relay: DshModelRelay,
        token: String = relay.capability,
        model: String = relay.model,
    ): Request {
        val payload = buildJsonObject {
            put("stream", true)
            put("model", model)
            putJsonArray("messages") {
                addJsonObject { put("role", "user"); put("content", "A test prompt") }
            }
        }
        return Request.Builder().url(relay.url + "/chat/completions")
            .header("Authorization", "Bearer $token")
            .post(payload.toString().toRequestBody("application/json".toMediaType())).build()
    }

    @Test fun deniesInvalidOrExpiredAccessAndRequestsForAnotherModel() {
        var calls = 0
        val bridge = DshModelRelay { _, _ -> calls++ }
        val expired = request(bridge)
        bridge.use {
            browser.newCall(request(it, token = "unrelated")).execute().use { response ->
                assertEquals(403, response.code)
            }
            browser.newCall(request(it, model = "other")).execute().use { response ->
                assertEquals(400, response.code)
            }
        }
        val call = runCatching { browser.newCall(expired).execute().close() }
        assertTrue(call.exceptionOrNull() is IOException)
        assertEquals(0, calls)
    }

    @Test fun preservesToolCorrelationAndRejectsUnsupportedMedia() {
        val input = Json.parseToJsonElement("""{"messages":[
            {"role":"developer","content":"scope"},
            {"role":"user","content":[{"type":"text","text":"task"}]},
            {"role":"assistant","content":null,"tool_calls":[{"id":"k","type":"function","function":{"name":"todo","arguments":"{}"}}]},
            {"role":"tool","tool_call_id":"k","content":"ok"}
        ]}""").jsonObject
        val messages = dshMessages(input)
        assertEquals(listOf("system", "user", "assistant", "tool"), messages.map { it.role })
        assertEquals("task", messages[1].content)
        assertEquals("todo", messages[2].toolCalls.single().name)
        assertEquals(messages[2].toolCalls.single().id, messages[3].toolCallId)
        val unsupported = Json.parseToJsonElement("""{"messages":[
            {"role":"user","content":[{"type":"image_url","image_url":{"url":"untrusted"}}]}
        ]}""").jsonObject
        assertThrows(IllegalArgumentException::class.java) { dshMessages(unsupported) }
    }

    @Test fun selectedRouteStreamsThroughSolAndFailsClosedOnChange() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"Hello\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"))
            val mesh = SolMeshClient(routerBaseUrl = "", deepseekBaseUrl = "", worldDirectUrl = "",
                worldPublicUrl = "", publicEngineUrl = "", hedgedRacingEnabledProvider = { false })
            var selected = SolMeshClient.PrimaryRouteSnapshot(
                server.url("/v1").toString(), "fixture-only", "selected-fixture", "openai"
            )
            solModelRelay(mesh) { selected }.use { relay ->
                browser.newCall(request(relay)).execute().use { response ->
                    val events = response.body!!.string()
                    assertTrue(events.contains("\"content\":\"Hello\""))
                    assertTrue(events.endsWith("data: [DONE]\n\n"))
                    assertFalse(events.contains(selected.apiKey))
                }
                val received = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
                assertEquals("/v1/chat/completions", received.path)
                assertEquals("Bearer fixture-only", received.getHeader("Authorization"))
                val body = received.body.readUtf8()
                assertFalse(body.contains(relay.capability))
                assertTrue(body.contains("selected-fixture"))
                assertTrue(body.contains("A test prompt"))
                selected = selected.copy(model = "changed-fixture")
                browser.newCall(request(relay)).execute().use { response ->
                    val events = response.body!!.string()
                    assertTrue(events.contains("\"error\""))
                    assertFalse(events.contains("[DONE]"))
                }
                assertEquals(1, server.requestCount)
            }
        }
    }
}
