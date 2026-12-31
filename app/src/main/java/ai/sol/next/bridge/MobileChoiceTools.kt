// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import ai.sol.next.bg.SkydiveChoice
import ai.sol.next.bg.SkydiveReadNavigation
import ai.sol.next.bg.SkydiveListSelection
import kotlinx.serialization.json.*

/** Scope only the first inference of an explicit one-app matching order.
 * Retain automatic tool selection, original instructions and the registered goal parameter.
 * The model must still request phone execution. Never dispatch from the prompt. */
internal object MobileChoiceTools {
    fun appFor(order: String?): String? = SkydiveChoice.parse(order)?.app
        ?: SkydiveReadNavigation.parse(order)?.app ?: SkydiveListSelection.parse(order)?.app

    fun localReceipt(order: String?): Boolean =
        SkydiveChoice.parse(order) != null || SkydiveListSelection.parse(order) != null ||
            SkydiveReadNavigation.parse(order)?.receipt != null

    fun single(order: String?, proposal: String, keys: Set<String>): Boolean {
        if (ai.sol.next.bg.SkydiveSequenceHint.singleOrder(order, proposal, keys)) return true
        if (order == null || "goal" !in keys || keys.any { it != "goal" && it != "await_result" }) return false
        val app = SkydiveReadNavigation.parse(order)?.app ?: SkydiveListSelection.parse(order)?.app ?: return false
        return proposal.trim() == order.trim() || proposal.trim() == "打开$app"
    }

    // Validate before any asynchronous routing, screen read or fallback dispatch.
    // An unverified model goal must never be resolved against the previous app.
    fun allowed(name: String?, args: JsonObject?, order: String, external: Boolean): Boolean {
        if (args == null) return false
        if (external) return name == "stop" || (name == "computer" && args["op"] == JsonPrimitive("stop"))
        if (name != "sol_vscreen_exec") return false
        val proposal = (args["goal"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return false
        if ("screen" in args || "request_id" in args || args["await_result"]?.let { it != JsonPrimitive(true) } == true) return false
        return single(order, proposal, args.keys)
    }

    fun forOrder(request: JsonObject, order: String?): JsonObject {
        val app = appFor(order) ?: return request
        val view = SkydiveReadNavigation.parse(order)?.let { it.receipt == null } == true
        if (request["tool_choice"]?.let { it != JsonPrimitive("auto") } == true) return request
        val last = (request["input"] as? JsonArray)?.lastOrNull() as? JsonObject ?: return request
        val reading = view && last["type"] == JsonPrimitive("function_call_output")
        if (!reading && (last["role"] != JsonPrimitive("user") || ChatAttachments.contextOnly(last))) return request
        val tools = request["tools"] as? JsonArray ?: return request
        val matches = mutableListOf<JsonObject>()
        fun execution(tool: JsonObject, name: String): Boolean =
            tool["type"] == JsonPrimitive("function") && tool["name"] == JsonPrimitive(name)
        fun singleGoal(tool: JsonObject): JsonObject {
            // The user specified one app, no screen, checkpoints or secondary job.
            // Do not invite the model to invent a missing display or an async job ID.
            val params = tool["parameters"] as? JsonObject ?: return tool
            val properties = params["properties"] as? JsonObject ?: return tool
            val goal = properties["goal"] as? JsonObject ?: return tool
            // Keep the full mapping on the device, keyed to this account, thread
            // and turn. The CLI selects the application without re-generating the
            // potentially long mapping, counts or verification conditions.
            val selector = JsonObject(goal + mapOf(
                "enum" to JsonArray(listOf(JsonPrimitive("打开" + app))),
                "description" to JsonPrimitive("只填枚举中的应用启动指令。完整规则由手机按本轮用户原文核验。"),
            ))
            val schema = buildJsonObject {
                put("type", "object")
                put("properties", JsonObject(mapOf("goal" to selector)))
                put("required", JsonArray(listOf(JsonPrimitive("goal"))))
                put("additionalProperties", false)
            }
            return JsonObject(tool + ("parameters" to schema) + ("description" to JsonPrimitive(
                if (view) "一次调用即可打开指定应用、进入用户要求的页面并返回最新画面。收到结果后直接根据画面回答，禁止重复操作。"
                else "在手机上执行用户刚指定的任务。选择指定应用，手机使用原始规则逐步核验。"
            )))
        }
        for (tool in tools.filterIsInstance<JsonObject>()) {
            if (execution(tool, "mcp__sol_bridge__sol_vscreen_exec")) matches.add(singleGoal(tool))
            if (tool["type"] != JsonPrimitive("namespace") || tool["name"] != JsonPrimitive("mcp__sol_bridge")) continue
            for (item in (tool["tools"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()) {
                if (execution(item, "sol_vscreen_exec")) matches.add(JsonObject(tool + ("tools" to JsonArray(listOf(singleGoal(item))))))
            }
        }
        val tool = matches.singleOrNull() ?: return request
        return SolEmbeddedAgentRuntime.eagerizePhoneBridgeTools(JsonObject(request + ("tools" to JsonArray(listOf(tool)))))
    }
}
