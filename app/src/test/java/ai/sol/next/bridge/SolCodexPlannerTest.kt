package ai.sol.next.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class SolCodexPlannerTest {
    @Test fun readOnlyConfigHasNoMcpAndDisablesActionProviders() {
        val config=SolEmbeddedAgentRuntime.buildReadOnlyConfig(12345,"a".repeat(64),true)
        assertTrue("sandbox_mode = \"read-only\"" in config)
        assertTrue("web_search = \"disabled\"" in config)
        assertTrue("shell_tool = false" in config)
        assertTrue("unified_exec = false" in config)
        assertTrue("apps = false" in config)
        assertTrue("multi_agent = false" in config)
        assertFalse("mcp_servers" in config)
        assertFalse("danger-full-access" in config)
        assertFalse("dangerously-bypass" in config)
    }

    @Test fun toolResponsesAndArgumentsAreNotForwardedIntoTheTextOnlyModelRequest() {
        val wire=Json.parseToJsonElement("""{
          "model":"synthetic","instructions":"Only plan",
          "tools":[{"type":"function","name":"shell","parameters":{}}],
          "input":[
            {"type":"message","role":"user","content":[{"type":"input_text","text":"Make a plan"}]},
            {"type":"function_call","name":"shell","call_id":"c1","arguments":"secret tool arguments"},
            {"type":"function_call_output","call_id":"c1","output":"secret tool result"}
          ]}""").jsonObject
        val messages=SolEmbeddedAgentRuntime.readOnlyMessages(wire)
        assertTrue(messages.any {it.role=="user" && it.content=="Make a plan"})
        assertTrue(messages.all {it.toolCalls.isEmpty() && it.toolCallId==null})
        assertFalse(messages.any {"secret tool" in it.content})
    }

    @Test fun currentRequirementsAndAppLanguageFollowHistoryWithoutLosingIt() {
        val prompt=SolCodexPlanner.buildPrompt("每个城市住两晚",
            listOf("user" to "旧要求每城住一晚","assistant" to "旧答复"),true,"Reply in French.")
        assertTrue("旧要求每城住一晚" in prompt)
        assertTrue("每行只写一条可执行步骤" in prompt)
        assertTrue("不要标题、序号、Markdown" in prompt)
        assertTrue(prompt.indexOf("Reply in French.")>prompt.indexOf("旧答复"))
        assertTrue(prompt.endsWith("每个城市住两晚"))
        assertFalse("最后标明等待用户审阅" in prompt)
    }

    @Test fun chatModeDoesNotClaimToExecuteAPlan() {
        val prompt=SolCodexPlanner.buildPrompt("你好",listOf("user" to "早上好"),false)
        assertTrue("纯文字连续对话" in prompt)
        assertTrue("不要调用工具" in prompt)
        assertFalse("每行只写一条" in prompt)
    }
}
