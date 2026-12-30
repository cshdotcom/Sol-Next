// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.File
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MobileAgentCapacityTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun defaultsAreEphemeralAndDoNotOverrideUserThreadOrModelChoices() {
        val home = tmp.newFolder()
        val config = File(home, "config.toml")
        val defaults = listOf("-c", "agents.max_concurrent_threads_per_session=128")
        assertEquals(defaults, MobileAgentCapacity.overrides(home))
        assertFalse(config.exists())
        config.writeText("[desktop]\nlocaleOverride=\"zh-CN\"\n")
        assertEquals(defaults, MobileAgentCapacity.overrides(home))
        for (setting in listOf("[agents]\nmax_threads=2", "agents.max_concurrent_threads_per_session=6",
            "[features.multi_agent_v2]\nmax_concurrent_threads_per_session = 4")) {
            config.writeText(setting)
            assertTrue(MobileAgentCapacity.overrides(home).isEmpty())
            assertEquals(setting, config.readText())
        }
        for (value in listOf("false", "true")) {
            config.writeText("[features]\nmulti_agent_v2 = $value")
            assertEquals(defaults, MobileAgentCapacity.overrides(home))
        }
    }

    @Test fun normalSessionsProactivelyDelegateWithoutRacingOnTheSameScreen() {
        val rule = SolWebInstructions.PARALLEL_AGENTS_INSTRUCTION
        assertTrue(rule in MobileAgentCapacity.GUIDANCE)
        assertTrue("same screen serialized" in MobileAgentCapacity.GUIDANCE)
        val cli = SolEmbeddedAgentRuntime.buildDeveloperInstructions("", "", "")
        if (ai.sol.next.BuildConfig.SOL_CODEX_MOBILE) assertTrue(rule in cli)
        val args = SolEmbeddedAgentRuntime.webOverrides("test", "medium", 5678, tmp.newFolder())
        assertTrue(args.any { rule in it })
    }

    private val error = "collab spawn failed: agent thread limit reached"

    private fun sample(group: String = "collaboration", callGroup: String = group,
                       call: String = "spawn_agent", result: String = error,
                       resultId: String = "b", textPart: Boolean = false): JsonObject {
        val reply = if (textPart) """[{"type":"input_text","text":"$result"}]""" else JsonPrimitive(result).toString()
        return Json.parseToJsonElement("""
            {
              "instructions":"Existing rules.",
              "model":"original-model",
              "tools":[
                {"type":"namespace","name":"$group","tools":[
                   {"type":"function","name":"spawn_agent"},
                   {"type":"function","name":"list_agents"},
                   {"type":"function","name":"followup_task"},
                   {"type":"function","name":"wait_agent"}]},
                {"type":"namespace","name":"mcp__other","tools":[{"type":"function","name":"spawn_agent"}]}
              ],
              "input":[
                {"role":"user","content":"work"},
                {"type":"function_call","namespace":"$group","name":"spawn_agent","call_id":"a","arguments":"{}"},
                {"type":"function_call","namespace":"$callGroup","name":"$call","call_id":"b","arguments":"{}"},
                {"type":"function_call_output","call_id":"a","output":"ok"},
                {"type":"function_call_output","call_id":"$resultId","output":$reply}
              ]
            }
        """).jsonObject
    }

    @Test fun onlyDeclinedSpawnIsUnavailableForOneDecisionAndHistoryIsUntouched() {
        for (ns in listOf("multi_agent_v1", "collaboration")) {
            val req = sample(ns, textPart = ns == "collaboration")
            val guarded = MobileAgentCapacity.recover(req)
            assertNotSame(req, guarded)
            assertSame(req["input"], guarded["input"])
            assertEquals(req["model"], guarded["model"])
            val advertised = SolEmbeddedAgentRuntime.toolCatalog(guarded).keys
            assertFalse(ns + "__spawn_agent" in advertised)
            assertTrue(ns + "__spawn_agent" in SolEmbeddedAgentRuntime.toolCatalog(req))
            assertTrue("mcp__other__spawn_agent" in advertised)
            for (name in listOf("list_agents", "followup_task", "wait_agent")) assertTrue(ns + "__" + name in advertised)
            assertTrue(guarded.getValue("instructions").jsonPrimitive.content.startsWith("Existing rules."))
            assertSame(guarded, MobileAgentCapacity.recover(guarded))
        }
    }

    @Test fun staleFailuresNonAgentToolsAndModelTextCannotSuppressAnotherBatch() {
        val req = sample()
        fun append(more: String) = JsonObject(req + ("input" to JsonArray(
            req.getValue("input").jsonArray + Json.parseToJsonElement(more).jsonArray)))
        for (normal in listOf(sample(result = "ok"), sample(result = "collab spawn failed: new error"),
            sample(resultId = "other"), sample(call = "wait_agent"), sample(callGroup = "mcp__other"),
            sample(group = "mcp__other"), sample(result = "Note $error"),
            append("""[{"role":"user","content":"$error"}]"""),
            append("""[{"type":"function_call","name":"list_agents","namespace":"collaboration","call_id":"c"},
                      {"type":"function_call_output","call_id":"c","output":"ok"}]"""),
            JsonObject(req + ("tool_choice" to JsonPrimitive("required"))))) {
            assertSame(normal, MobileAgentCapacity.recover(normal))
        }
    }
}
