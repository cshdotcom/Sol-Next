// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.core.json

/**
 * Reusable, single-reader decoder for the common scalar-only frames. Complex frames stay with
 * the provider adapter for tool assembly, accounting and terminal/error validation. Reasoning
 * has a separate sink and must never be forwarded to the user or to speech synthesis.
 */
class SseTextDeltaDecoder(private val protocol: Protocol) {
    enum class Protocol { CHAT, RESPONSES, ANTHROPIC, GEMINI }

    private val spec = when (protocol) {
        Protocol.CHAT -> chat
        Protocol.RESPONSES -> responses
        Protocol.ANTHROPIC -> anthropic
        Protocol.GEMINI -> gemini
    }
    private val fields = SseJsonDeltaFastPath.Cursor(spec.plan)

    var text: String? = null
        private set
    var reasoning: String? = null
        private set
    var model: String? = null
        private set
    var outputIndex: Int = 0
        private set
    var contentIndex: Int = 0
        private set
    var summary: Boolean = false
        private set

    /** [from] can skip the SSE prefix without creating a substring. */
    fun decode(raw: String, from: Int = 0): Boolean {
        text = null
        reasoning = null
        model = null
        outputIndex = 0
        contentIndex = 0
        summary = false
        if (!fields.scan(raw, from)) return false
        if (fields.anyFrom(spec.model + 2, ignoreNull = true)) return false
        if (!fields[spec.model].stringOrNull || !fields[spec.model + 1].stringOrNull) return false
        val accepted = when (protocol) {
            Protocol.CHAT -> decodeChat()
            Protocol.RESPONSES -> decodeResponses()
            Protocol.ANTHROPIC -> decodeAnthropic()
            Protocol.GEMINI -> decodeGemini()
        }
        if (accepted) model = fields[spec.model].string ?: fields[spec.model + 1].string
        return accepted
    }

    private fun decodeChat(): Boolean {
        if (!fields[0].stringOrNull || (!fields[1].absentOrNull && (fields[1].isString || fields[1].scalar != "0")) ||
            (!fields[2].absentOrNull && fields[2].string != "assistant")) return false
        var thought: String? = null
        for (i in 3..6) {
            if (!fields[i].stringOrNull) return false
            if (thought.isNullOrEmpty()) thought = fields[i].string
        }
        text = fields[0].string
        reasoning = thought
        return text != null || thought != null
    }

    private fun decodeResponses(): Boolean {
        val delta = fields[0].string ?: return false
        val kind = fields[1].string
        val isSummary = kind == "response.reasoning_summary_text.delta"
        if (kind != "response.output_text.delta" && !isSummary && kind != "response.reasoning_text.delta" &&
            kind != "response.reasoning.delta") return false
        val item = index(2) ?: return false
        val part = index(if (isSummary) 4 else 3) ?: return false
        outputIndex = item
        contentIndex = part
        summary = isSummary
        if (kind == "response.output_text.delta") text = delta else reasoning = delta
        return true
    }

    private fun index(i: Int): Int? {
        val slot = fields[i]
        if (!slot.present) return 0
        if (slot.isString) return null
        return slot.scalar?.toIntOrNull()?.takeIf { it >= 0 }
    }

    private fun decodeAnthropic(): Boolean {
        if (fields[0].string != "content_block_delta" || !fields[1].present || index(1) == null) return false
        when (fields[2].string) {
            "text_delta" -> text = fields[3].string ?: return false
            "thinking_delta" -> reasoning = fields[4].string ?: return false
            else -> return false
        }
        return true
    }

    private fun decodeGemini(): Boolean {
        val delta = fields[0].string ?: return false
        val thought = fields[1]
        if (fields[2].present || fields[3].present || thought.isString) return false
        when {
            thought.absentOrNull || thought.scalar == "false" -> text = delta
            thought.scalar == "true" -> reasoning = delta
            else -> return false
        }
        return true
    }

    companion object {
        /** Locate payload on an already framed SSE data line. Comments and event names have no payload. */
        fun dataStart(line: String): Int {
            var offset = 0
            while (offset < line.length && line[offset].isWhitespace()) offset++
            if (!line.startsWith("data:", offset)) return -1
            offset += 5
            while (offset < line.length && line[offset].isWhitespace()) offset++
            return if (offset < line.length) offset else -1
        }

        // Capture only fields the caller consumes. Validate and skip unrelated metadata in place.
        private class Spec(val plan: SseJsonDeltaFastPath.Plan, val model: Int)
        private val common = listOf("model", "modelVersion", "error", "usage", "usageMetadata", "message", "response",
            "result", "prompt_tokens", "completion_tokens", "input_tokens", "output_tokens", "total_tokens",
            "promptTokenCount", "candidatesTokenCount", "totalTokenCount", "prompt_tokens_details",
            "input_tokens_details", "cache_read_input_tokens", "prompt_cache_hit_tokens", "cached_input_tokens",
            "cache_creation_input_tokens", "prompt_cache_miss_tokens")

        private fun plan(hot: List<String>, vararg guard: String) =
            Spec(SseJsonDeltaFastPath.compile(hot + common + guard), hot.size)

        private val chat = plan(listOf("choices.0.delta.content", "choices.0.index", "choices.0.delta.role",
            "choices.0.delta.reasoning_content", "choices.0.delta.reasoning", "choices.0.delta.reasoning_details",
            "choices.0.delta.thinking"), "choices.0.delta.tool_calls", "choices.0.delta.function_call",
            "choices.0.delta.error", "choices.0.error", "choices.0.finish_reason", "choices.1")
        private val responses = plan(listOf("delta", "type", "output_index", "content_index", "summary_index"), "item", "status")
        private val anthropic = plan(listOf("type", "index", "delta.type", "delta.text", "delta.thinking"), "delta.error", "delta.signature", "delta.partial_json", "delta.stop_reason")
        private val gemini = plan(listOf("candidates.0.content.parts.0.text", "candidates.0.content.parts.0.thought",
            "candidates.0.content.parts.1", "candidates.1"), "candidates.0.error", "candidates.0.finishReason", "candidates.0.content.parts.0.functionCall",
            "candidates.0.content.parts.0.thoughtSignature", "candidates.0.content.parts.0.thought_signature", "promptFeedback")
    }
}
