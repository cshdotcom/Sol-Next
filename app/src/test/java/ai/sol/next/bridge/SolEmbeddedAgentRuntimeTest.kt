package ai.sol.next.bridge

import ai.sol.next.core.net.SolMeshClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SolEmbeddedAgentRuntimeTest {
    @Test
    fun customRelayHostingGpt5UsesChatCompletionsInsteadOfResponsesPassThrough() {
        val customRelay = SolMeshClient.PrimaryRouteSnapshot(
            baseUrl = "https://relay.example.com/v1",
            model = "gpt-5.4",
            apiKey = "sk-test",
            protocol = "",
        )
        assertFalse(
            "Custom OpenAI-compatible relays hosting gpt-5 must default to /chat/completions",
            SolEmbeddedAgentRuntime.shouldTryNativeResponsesPassThrough(customRelay),
        )

        val officialOpenAi = customRelay.copy(baseUrl = "https://api.openai.com/v1")
        assertTrue(SolEmbeddedAgentRuntime.shouldTryNativeResponsesPassThrough(officialOpenAi))

        val explicitResponses = customRelay.copy(protocol = "openai_responses")
        assertTrue(SolEmbeddedAgentRuntime.shouldTryNativeResponsesPassThrough(explicitResponses))
    }

    @Test
    fun buildResponsesSseFromChatHandlesArrayContentParts() {
        val payload = Json.parseToJsonElement(
            """
            {
              "choices": [
                {
                  "message": {
                    "role": "assistant",
                    "content": [
                      { "type": "text", "text": "最终行程报告：" },
                      { "type": "text", "text": "南通到北京 G888 ￥520" }
                    ]
                  }
                }
              ],
              "usage": { "prompt_tokens": 120, "completion_tokens": 45 }
            }
            """.trimIndent(),
        ).jsonObject
        val sse = SolEmbeddedAgentRuntime.buildResponsesSseFromChat(payload)
        assertTrue("Array content parts must be extracted into SSE output", sse.contains("最终行程报告："))
        assertTrue("Second text part must also be preserved", sse.contains("G888"))
    }
}
