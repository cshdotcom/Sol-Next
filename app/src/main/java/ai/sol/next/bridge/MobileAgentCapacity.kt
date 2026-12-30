// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import java.io.File
import kotlinx.serialization.json.*

/** Capacity belongs to the native thread tree. Never count old notifications as live workers. */
internal object MobileAgentCapacity {
    private const val LIMIT = 128
    private const val KEY = "max_concurrent_threads_per_session"
    const val GUIDANCE = SolWebInstructions.PARALLEL_AGENTS_INSTRUCTION + " " +
        "Proactively parallelize independent work when it improves time to a verified answer. " +
        "Use only the workers needed and available. Keep dependent actions and writes to the same screen serialized. " +
        "For successive batches, keep the same compact worker pool. Collect prior results, " +
        "then reuse verified idle workers from this task via followup_task or send_input with interrupt=false. " +
        "Never reassign running workers, change model, or close active work to free capacity. " +
        "If a spawn is refused, preserve accepted jobs, queue only unassigned work and continue it yourself if needed. "

    /** Apply startup defaults to normal interactive sessions only. Leave explicit account
     * limits (including legacy settings) and boolean V2 feature flags untouched. */
    fun overrides(codexHome: File): List<String> {
        val file = File(codexHome, "config.toml")
        val config = try {
            if (!file.exists()) ""
            else if (file.isFile && file.length() <= 512 * 1024 &&
                !java.nio.file.Files.isSymbolicLink(file.toPath()) &&
                file.canonicalFile.parentFile == codexHome.canonicalFile)
                file.readText()
            else return emptyList()
        } catch (_: Exception) { return emptyList() }
        if (KEY in config || "max_threads" in config) return emptyList()
        // The native agents setting counts children. V2/V3 reserve their coordinator
        // separately when deriving their total from this key. Leave feature flags alone.
        return listOf("-c", "agents.$KEY=$LIMIT")
    }

    private fun JsonObject.string(key: String) =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun output(item: JsonObject): String? {
        val value = item["output"]
        if (value is JsonPrimitive && value.isString) return value.content
        val part = (value as? JsonArray)?.singleOrNull() as? JsonObject ?: return null
        if (part.string("type") !in setOf("input_text", "output_text", "text")) return null
        return part.string("text")
    }

    private val groups = setOf("collaboration", "multi_agent_v1")
    private const val FAILED = "collab spawn failed: agent thread limit reached"

    /** Remove only the rejected spawn function for the next decision. Do not rewrite calls
     * into close/interrupt, invent target IDs, alter the transcript or persist any state.
     * The CLI's next result, new user input or another conversation gets its ordinary tools. */
    fun recover(request: JsonObject): JsonObject {
        val input = request["input"] as? JsonArray ?: return request
        val tools = request["tools"] as? JsonArray ?: return request
        if ("tool_choice" in request && request.string("tool_choice") != "auto") return request
        val failed = mutableSetOf<String>()
        var at = input.lastIndex
        while (at >= 0) {
            val result = input[at] as? JsonObject ?: break
            if (result.string("type") != "function_call_output") break
            if (output(result)?.trim() == FAILED)
                result.string("call_id")?.takeIf { it.isNotBlank() }?.let(failed::add)
            at--
        }
        if (failed.isEmpty()) return request
        val blocked = mutableSetOf<String>()
        while (at >= 0) {
            val call = input[at--] as? JsonObject ?: break
            if (call.string("type") != "function_call") break
            if (call.string("call_id") !in failed || call.string("name") != "spawn_agent") continue
            val group = call.string("namespace") ?: continue
            if (group in groups) blocked.add(group)
        }
        if (blocked.isEmpty()) return request
        var removed = false
        val updated = tools.mapNotNull { element ->
            val ns = element as? JsonObject ?: return@mapNotNull element
            if (ns.string("type") != "namespace" || ns.string("name") !in blocked) return@mapNotNull element
            val members = ns["tools"] as? JsonArray ?: return@mapNotNull element
            val available = members.filterNot {
                it is JsonObject && it.string("type") == "function" && it.string("name") == "spawn_agent"
            }
            if (available.size == members.size) return@mapNotNull element
            removed = true
            if (available.isEmpty()) null else JsonObject(ns + ("tools" to JsonArray(available)))
        }
        if (!removed) return request
        val guidance = "The last worker batch hit the thread limit. Do not resend accepted tasks. " +
            "Inspect available workers with list_agents if offered, collect their results and reuse idle workers " +
            "on this task. If all are busy, wait for results or perform the pending work yourself. " +
            "A refused spawn alone does not end the user's task."
        if ("instructions" in request && request.string("instructions") == null) return request
        return JsonObject(request + mapOf(
            "tools" to JsonArray(updated),
            "instructions" to JsonPrimitive(request.string("instructions").orEmpty() + "\n\n" + guidance),
        ))
    }
}
