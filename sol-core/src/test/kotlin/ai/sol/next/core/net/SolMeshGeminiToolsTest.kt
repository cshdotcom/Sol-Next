// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.core.net

import ai.sol.next.core.net.SolMeshClient.ChatMessage
import ai.sol.next.core.net.SolMeshClient.ToolCall
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class SolMeshGeminiToolsTest {
    private fun client(server: MockWebServer? = null) = SolMeshClient(
        routerBaseUrl = "", publicEngineUrl = "", worldPublicUrl = "", deepseekBaseUrl = "",
        hedgedRacingEnabledProvider = { false },
        primaryRouteSnapshotProvider = server?.let { local ->
            { SolMeshClient.PrimaryRouteSnapshot(local.url("/v1beta").toString(), "fixture", "gemini",
                protocol = SolProviderGateway.PROTO_GEMINI, suppressCloudFallback = true) }
        },
    )
    private val tools = Json.parseToJsonElement("""
        [{"type":"function","function":{"name":"lookup","parameters":{
          "type":"object","title":"header","additionalProperties":false,
          "properties":{"title":{"type":"string","default":"none"},"id":{"type":"string"},
            "group":{"type":"object","properties":{"default":{"type":"integer","title":"field"}}}},
          "required":["title"]}}}]
    """).jsonArray
    private val user = ChatMessage("user", "check")
    private val first = ToolCall("one", "lookup", """{"title":"first"}""")
    private val second = ToolCall("two", "lookup", """{"title":"second"}""")
    private fun response(id: String, text: String) = ChatMessage("tool", text, toolCallId = id)
    private fun request(vararg history: ChatMessage) = Json.parseToJsonElement(
        client().buildGeminiRequestJson("gemini", listOf(user) + history, tools, true),
    ).jsonObject
    private fun JsonObject.parts(index: Int) =
        getValue("contents").jsonArray[index].jsonObject.getValue("parts").jsonArray.map { it.jsonObject }

    @Test fun schemaKeywordsAreRemovedOnlyFromSchemas() {
        val schema = request().getValue("tools").jsonArray.single().jsonObject
            .getValue("functionDeclarations").jsonArray.single().jsonObject.getValue("parameters").jsonObject
        assertFalse("title" in schema || "additionalProperties" in schema)
        val fields = schema.getValue("properties").jsonObject
        assertEquals("""{"type":"string"}""", fields.getValue("title").toString())
        val nested = fields.getValue("group").jsonObject.getValue("properties").jsonObject
        assertEquals("""{"type":"integer"}""", nested.getValue("default").toString())
    }

    @Test fun nativeGeminiRoundTripPreservesOnlyTheOwningSignatureAndCorrelatesReversedResults() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                """data: {"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"id":"one","name":"lookup","args":{"title":"first","id":"#12"}},"thoughtSignature":"one-only"}]}}]}""" +
                    "\n\n" + """data: {"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[{"functionCall":{"id":"two","name":"lookup","args":{"title":"second"}}}]}}]}""" +
                    "\n\n",
            ))
            val mesh = client(server)
            val turn = mesh.streamChat(messages = listOf(user), toolsJson = tools)
            val calls = turn.toolCalls
            assertEquals(listOf("one", "two"), calls.map { it.id })
            assertEquals(JsonPrimitive("#12"), Json.parseToJsonElement(calls[0].argumentsJson).jsonObject["id"])
            assertNull(calls[1].extraContent)
            // A relay may serialize the calls without their opaque provider metadata.
            val history = listOf(user, ChatMessage("assistant", toolCalls = calls.map { it.copy(extraContent = null) }),
                response("two", "result-b"), ChatMessage("user", "image", imageBase64Png = "photo"),
                response("one", "result-a"))
            val body = Json.parseToJsonElement(mesh.buildGeminiRequestJson("gemini", history, tools, true)).jsonObject
            val model = body.parts(1)
            assertEquals(JsonPrimitive("one-only"), model[0]["thoughtSignature"])
            assertNull(model[1]["thoughtSignature"])
            val ids = model.map { it.getValue("functionCall").jsonObject.getValue("id").jsonPrimitive.content }
            assertEquals(listOf("one", "two"), ids)
            val parts = body.parts(2)
            val results = parts.take(2).map { it.getValue("functionResponse").jsonObject }
            assertEquals(ids, results.map { it.getValue("id").jsonPrimitive.content })
            assertEquals(listOf("result-a", "result-b"), results.map {
                it.getValue("response").jsonObject.getValue("result").jsonPrimitive.content
            })
            assertEquals(JsonPrimitive("photo"), parts.last().getValue("inlineData").jsonObject["data"])
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun completeGeminiCallsAcceptExplicitDefaultsAndKeepIndependentReceipts() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""
                {"candidates":[{"finishReason":"STOP","content":{"role":"model","parts":[
                  {"functionCall":{"name":"lookup","id":null,"args":{"title":"a"},"willContinue":false,"partialArgs":[]}},
                  {"functionCall":{"name":"lookup","id":"","args":{"title":"b"},"willContinue":false}},
                  {"functionCall":{"name":"lookup","args":{"title":"c"},"partialArgs":[]}},
                  {"functionCall":{"name":"lookup","id":"known:4","args":{"title":"d"}}}
                ]}}]}
            """.trimIndent()))
            val calls = client(server).streamChat(messages = listOf(user), toolsJson = tools).toolCalls
            assertEquals(4, calls.size)
            assertEquals(4, calls.map { it.id }.distinct().size)
            assertTrue(calls.all { it.id.isNotBlank() })
            assertEquals("known:4", calls.last().id)
            val replies = calls.asReversed().map { response(it.id, it.argumentsJson) }
            val next = request(ChatMessage("assistant", toolCalls = calls), *replies.toTypedArray())
            assertEquals(calls.map { it.id }, next.parts(2).map {
                it.getValue("functionResponse").jsonObject.getValue("id").jsonPrimitive.content
            })
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun incompleteGeminiCallsAndInvalidNonemptyIdsAreStillRejected() {
        for (invalid in listOf(
            """{"willContinue":true}""", """{"willContinue":"false"}""", """{"partialArgs":[{}]}""",
            """{"partialArgs":{}}""", """{"partialArgs":null}""", """{"id":42}""",
            """{"id":" "}""", """{"id":"wrong id"}""", """{"id":"${"a".repeat(193)}"}""",
        )) {
            val call = Json.parseToJsonElement(invalid).jsonObject
            assertTrue(invalid, runCatching { SolMeshClient.completeGeminiCallId(call) }.isFailure)
        }
    }

    @Test fun orphanDoesNotBecomeAReceiptForAnotherToolOrANewUserInstruction() {
        val body = request(ChatMessage("assistant", toolCalls = listOf(first, second)),
            response("unknown", "unrelated"), response("two", "good"), response("two", "good"))
        assertFalse("unrelated" in body.toString())
        val replies = body.parts(2).map { it.getValue("functionResponse").jsonObject }
        assertEquals(2, replies.size)
        assertEquals(JsonPrimitive("one"), replies.first()["id"])
        assertNotNull(replies.first().getValue("response").jsonObject["error"])
        assertEquals(JsonPrimitive("good"), replies.last().getValue("response").jsonObject["result"])
    }

    @Test fun conflictingIdentifiersOrArgumentsFailWithoutGuessing() {
        assertTrue(runCatching { request(ChatMessage("assistant", toolCalls = listOf(first, second.copy(id = "one")))) }.isFailure)
        assertTrue(runCatching { request(ChatMessage("assistant", toolCalls = listOf(first)),
            response("one", "a"), response("one", "b")) }.isFailure)
        assertTrue(runCatching { request(ChatMessage("assistant", toolCalls = listOf(first.copy(argumentsJson = "{")))) }.isFailure)
    }
}
