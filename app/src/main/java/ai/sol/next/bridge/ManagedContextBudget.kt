// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bridge

import kotlinx.serialization.json.*
import okio.utf8Size

/** Limit the outgoing managed request only. Never mutate the stored Responses history. */
internal object ManagedContextBudget {
    // Leave room for the gateway to resolve the model alias and add stream options.
    const val MAX_BYTES = 1_048_576L - 1024L
    private const val NOTICE = "部分旧对话、工具回执和截图已省略。请按原任务继续，核对当前屏幕或文件，勿重复执行状态不明的操作。"
    private const val GAP = "\n[仅保留首尾摘录，省略内容不表示任务已完成]\n"
    private fun JsonObject.str(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.with(key: String, value: JsonElement) = JsonObject(this + (key to value))
    // Count compact JSON directly. Do not allocate a serialized copy of every screenshot,
    // tool result and historical message before constructing the real request body.
    private fun quoted(value: String): Long {
        var bytes = 2L
        var i = 0
        while (i < value.length) {
            val c = value[i++]
            bytes += when {
                c == '"' || c == '\\' -> 2
                c < ' ' -> when (c) {
                    '\b', '\t', '\n', '\u000c', '\r' -> 2
                    else -> 6
                }
                c.code < 128 -> 1
                c.code < 2048 -> 2
                !c.isSurrogate() -> 3
                c.isHighSurrogate() && i < value.length && value[i].isLowSurrogate() -> { i++; 4 }
                else -> 1 // UTF-8 replacement for a lone surrogate in String.toByteArray()
            }
        }
        return bytes
    }

    internal fun encodedSize(value: JsonElement): Long = when (value) {
        is JsonPrimitive -> if (value.isString) quoted(value.content) else value.content.utf8Size()
        is JsonObject -> 2L + (value.size - 1).coerceAtLeast(0) +
            value.entries.sumOf { (k, v) -> quoted(k) + 1L + encodedSize(v) }
        is JsonArray -> 2L + (value.size - 1).coerceAtLeast(0) + value.sumOf(::encodedSize)
    }

    private fun cost(value: JsonElement) = encodedSize(value) + 1L // include a separator

    // A single user turn can take many screenshots. Reserve the converter's finite image slots
    // for the newest frames before it decodes the oldest. Never evict a current user upload.
    fun prioritizeScreens(request: JsonObject): JsonObject {
        val input = request["input"] as? JsonArray ?: return request
        val lastUser = input.indexOfLast(ChatAttachments::isUserTurn)
        val start = lastUser.coerceAtLeast(0)
        var bytes = 660_000
        var slots = 6
        fun length(part: JsonObject): Int {
            if (part.str("type") !in setOf("input_image", "image_url")) return 0
            val raw = (part["image_url"] as? JsonObject)?.str("url") ?: part.str("image_url")
            return raw?.length?.coerceAtMost(410_000) ?: 0
        }
        fun images(value: JsonElement?): List<JsonObject> = when (value) {
            is JsonArray -> value.filterIsInstance<JsonObject>()
            is JsonObject -> listOf(value)
            else -> emptyList()
        }
        for (i in start..input.lastIndex) {
            val msg = input[i] as? JsonObject ?: continue
            if (msg.str("type") == "function_call_output") continue
            for (part in images(msg["content"] ?: msg)) {
                val n = length(part)
                if (n > 0) { bytes -= n; slots-- }
            }
        }
        var edited: MutableList<JsonElement>? = null
        var newest = true
        for (i in input.lastIndex downTo start) {
            val msg = input[i] as? JsonObject ?: continue
            if (msg.str("type") != "function_call_output") continue
            val output = msg["output"]
            val parts = images(output)
            var revised: MutableList<JsonElement>? = null
            for (j in parts.indices.reversed()) {
                val n = length(parts[j])
                if (n == 0) continue
                // Only the newest frame may rely on compression to fit. Otherwise decoding an
                // older frame first could consume bytes already reserved for the latest frame.
                if (slots > 0 && bytes > 0 && (newest || n <= bytes)) {
                    newest = false
                    slots--
                    bytes -= n
                    continue
                }
                // Leave a media marker so ChatAttachments still handles this as tool output.
                if (revised == null) revised = parts.toMutableList()
                revised[j] = buildJsonObject { put("type", "input_image") }
            }
            if (revised != null) {
                if (edited == null) edited = input.toMutableList()
                edited[i] = msg.with("output", JsonArray(revised))
            }
        }
        return edited?.let { request.with("input", JsonArray(it)) } ?: request
    }

    private data class Group(val first: Int, val end: Int)
    private fun groups(messages: List<JsonObject>): List<Group> = buildList {
        var i = 0
        while (i < messages.size) {
            val start = i++
            val m = messages[start]
            if (m.str("role") == "tool") continue // a previous compaction may have lost the call
            val calls = m["tool_calls"] as? JsonArray
            if (calls != null) {
                val ids = calls.mapNotNull { (it as? JsonObject)?.str("id") }.toMutableSet()
                if (ids.size != calls.size) continue
                while (i < messages.size && messages[i].str("role") == "tool") {
                    val id = messages[i].str("tool_call_id") ?: break
                    if (!ids.remove(id)) break
                    i++
                }
                if (ids.isNotEmpty()) continue // no orphan calls or fabricated results
            }
            add(Group(start, i))
        }
    }

    fun fit(wire: JsonObject): JsonObject? {
        val messages = wire.getValue("messages").jsonArray.map { it.jsonObject }
        val base = wire.with("messages", JsonArray(emptyList()))
        val budget = MAX_BYTES - encodedSize(base) + 1L
        if (budget < 1L) return null
        var full = 0L
        for (message in messages) {
            full += cost(message)
            if (full > budget) break
        }
        if (full <= budget) return wire

        val groups = groups(messages)
        val users = groups.filter { messages[it.first].str("role") == "user" }
        val latest = users.lastOrNull()
        val lastTool = groups.lastOrNull { it.end > it.first + 1 }
        val currentTool = lastTool?.takeIf { it.first > (latest?.first ?: -1) }
        val notice = buildJsonObject { put("role", "system"); put("content", NOTICE) }
        val kept = arrayOfNulls<JsonObject>(messages.size)
        var left = budget - cost(notice)
        fun keep(group: Group, limit: Int, keepFrame: Boolean = false, reserve: Long = 0): Boolean {
            if (kept[group.first] != null) return true
            val block = (group.first until group.end).map { i ->
                val msg = messages[i]
                if (limit == 0 || "tool_calls" in msg) msg
                else excerpt(msg, limit, keepFrame)
            }
            val size = block.sumOf(::cost)
            if (size > left - reserve) return false
            left -= size
            block.forEachIndexed { offset, msg -> kept[group.first + offset] = msg }
            return true
        }

        // Do not rewrite instructions, the new user turn, tool schemas, or active call arguments.
        for (g in groups) {
            if ((messages[g.first].str("role") == "system" || g == latest) && !keep(g, 0)) return null
        }
        // Make room for the task and recent corrections even when the last turn just says "continue".
        val task = listOfNotNull(users.firstOrNull(), users.getOrNull(users.size - 2)).distinct().filter { it != latest }
        val reserve = task.sumOf { cost(excerpt(messages[it.first], 1024, false)) }
        if (currentTool != null && !keep(currentTool, 32_768, true, reserve) &&
            !keep(currentTool, 8_192, true, reserve) && !keep(currentTool, 8_192, reserve = reserve) &&
            !keep(currentTool, 512)) return null
        var remainingTask = reserve
        for (g in task) {
            remainingTask -= cost(excerpt(messages[g.first], 1024, false))
            if (!keep(g, 32_768, reserve = remainingTask)) keep(g, 1024)
        }
        if (lastTool != null && lastTool != currentTool) {
            val g = lastTool
            if (!keep(g, 32_768)) keep(g, 1024)
        }
        for (g in groups.asReversed()) {
            if (left < 32) break
            if (g.end > g.first + 1 && g.first > (latest?.first ?: -1) && keep(g, 16_384, true)) continue
            if (!keep(g, 16_384) && g.end > g.first + 1) keep(g, 512)
        }
        return wire.with("messages", JsonArray(listOf(notice) + kept.filterNotNull()))
    }

    private fun excerpt(message: JsonObject, limit: Int, keepFrame: Boolean): JsonObject {
        val value = message["content"] ?: return message
        if (value is JsonPrimitive) {
            val text = value.contentOrNull ?: return message
            if (text.length <= limit) return message
            val status = if (message.str("role") == "tool") receipt(text) else ""
            return message.with("content", JsonPrimitive(status + shorten(text, limit)))
        }
        if (value !is JsonArray) return message
        val texts = value.mapNotNull { (it as? JsonObject)?.str("text") }
        val raw = texts.joinToString("\n")
        val status = if (raw.length > limit && message.str("role") == "tool") receipt(raw) else ""
        val text = status + shorten(raw, limit)
        val frame = value.lastOrNull { (it as? JsonObject)?.str("type") == "image_url" }
        val result = if (keepFrame && frame != null) buildJsonArray {
            if (text.isNotEmpty()) add(buildJsonObject { put("type", "text"); put("text", text) })
            add(frame)
        } else JsonPrimitive(text + "\n[历史图片已省略]")
        return message.with("content", result)
    }

    // Keep top-level success/failure fields even if they occur between two long values. Never
    // infer a status by matching fragments of a document or nested user-provided text.
    private fun receipt(raw: String): String {
        if (raw.length > 2_097_152 || raw.firstOrNull { !it.isWhitespace() } != '{') return ""
        val obj = try { Json.parseToJsonElement(raw) as? JsonObject } catch (_: Exception) { null } ?: return ""
        val fields = obj.filter { (key, value) ->
            key in setOf("ok", "verified", "completed", "success", "status", "state", "exitCode", "error") &&
                value is JsonPrimitive && value.content.length <= 128
        }
        return if (fields.isEmpty()) "" else "[工具回执字段] " + JsonObject(fields) + "\n"
    }

    private fun shorten(value: String, limit: Int): String {
        if (value.length <= limit) return value
        val half = limit / 2
        val start = if (value[half - 1].isHighSurrogate()) half - 1 else half
        val end = if (value[value.length - half].isLowSurrogate()) half - 1 else half
        return value.take(start) + GAP + value.takeLast(end)
    }
}
