/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Universal Model Accelerator & Wire Healer)
 */

package ai.sol.next.core.net

import java.util.concurrent.ConcurrentHashMap

/**
 * **Sol Next v9.5.0 — Model-Agnostic Accelerator & Output Self-Healer**
 *
 * Ensures ANY connected model (DeepSeek, Claude, GPT, Gemini, Qwen, Kimi, GLM, Grok, OpenRouter,
 * Sub2API, New-API, or local Ollama) runs with flagship speed, CLI-grade stability, and tool-call accuracy:
 * 1. **Tool JSON Self-Healer (`repairToolArgsJson`)**: Fixes common third-party model tool-arg quirks
 *    (markdown fences, trailing commas, single unclosed brace/bracket, `#12` element IDs) before JSON parsing.
 * 2. **Reasoning Tag Cleaner (`stripThinkingTags`)**: Cleanly removes leaked `<think>`, `<thought>`,
 *    `<reasoning>`, and `<reflection>` blocks (including unclosed trailing tags) without damaging real content.
 * 3. **Per-Endpoint Rolling TTFT & Health Telemetry**: Tracks live latency across any configured
 *    provider so adaptive routing & warmup stay calibrated without hardcoding any single vendor.
 */
object SolUniversalModelAdapter {

    data class EndpointMetrics(
        val host: String,
        val ewmaTtftMs: Long,
        val samples: Int,
        val recentFailures: Int,
    )

    private val metricsByHost = ConcurrentHashMap<String, EndpointMetrics>()

    private val CODE_FENCE_REGEX = Regex("""^```(?:json|jsonl)?\s*([\s\S]*?)\s*```$""", RegexOption.IGNORE_CASE)
    private val TRAILING_COMMA_REGEX = Regex(""",\s*([}\]])""")
    private val THINK_BLOCK_REGEX = Regex(
        """<(think|thought|reasoning|reflection)\b[^>]*>[\s\S]*?</\1>\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val UNCLOSED_THINK_REGEX = Regex(
        """<(?:think|thought|reasoning|reflection)\b[^>]*>[\s\S]*$""",
        RegexOption.IGNORE_CASE,
    )
    private val HASH_ID_VALUE_REGEX = Regex("""("(?:id|from_id|to_id|element_id|node_id)"\s*:\s*)"#(\d+)"""")

    /** Extracts the first quote-aware balanced `{...}` object from arbitrary narration/concatenated text. */
    fun extractFirstBalancedJsonObject(raw: String): String? {
        val start = raw.indexOf('{')
        if (start < 0) return null
        var inStr = false
        var esc = false
        var depth = 0
        for (i in start until raw.length) {
            val ch = raw[i]
            if (inStr) {
                if (esc) esc = false
                else if (ch == '\\') esc = true
                else if (ch == '"') inStr = false
                continue
            }
            when (ch) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return raw.substring(start, i + 1)
                }
            }
        }
        return null
    }

    /**
     * Repairs malformed JSON tool arguments emitted by diverse LLM providers/relays
     * so `SolGroundedAgent` achieves CLI-grade tool execution reliability on ANY model.
     */
    fun repairToolArgsJson(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return "{}"

        // Unwrap double-encoded JSON string literals (e.g. Gemini/New-API `"{\"id\": 3}"`)
        if (s.length >= 4 && s.startsWith("\"") && s.endsWith("\"") && s.contains("\\\"")) {
            val unwrapped = s.substring(1, s.length - 1)
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
                .trim()
            if (unwrapped.startsWith("{")) s = unwrapped
        }

        // Strip markdown ```json ... ``` wrapper
        CODE_FENCE_REGEX.matchEntire(s)?.let { m ->
            s = m.groupValues[1].trim()
        }

        // Quote-aware first balanced JSON object extraction (fixes concatenated `{"id":3}{"id":3}` from Qwen/Ollama/SSE!)
        val balanced = extractFirstBalancedJsonObject(s)
        if (balanced != null) {
            s = balanced
        } else {
            val firstBrace = s.indexOf('{')
            if (firstBrace >= 0) {
                s = s.substring(firstBrace)
            }
        }

        // Convert `"id": "#12"` / `"from_id": "#4"` -> numeric id and remove trailing commas before `}` or `]`
        s = HASH_ID_VALUE_REGEX.replace(s, "$1$2")
        s = TRAILING_COMMA_REGEX.replace(s, "$1")

        // Close up to depth 6 unclosed `{` or `[` (including a dangling unclosed string quote) on truncated chains
        var inStr = false
        var esc = false
        val openStack = ArrayDeque<Char>()
        for (ch in s) {
            if (inStr) {
                if (esc) esc = false
                else if (ch == '\\') esc = true
                else if (ch == '"') inStr = false
                continue
            }
            when (ch) {
                '"' -> inStr = true
                '{', '[' -> openStack.addLast(ch)
                '}' -> if (openStack.lastOrNull() == '{') openStack.removeLast()
                ']' -> if (openStack.lastOrNull() == '[') openStack.removeLast()
            }
        }
        if (openStack.size in 1..6) {
            val sb = StringBuilder(s)
            if (inStr) {
                if (esc) sb.append('\\')
                sb.append('"')
            }
            while (openStack.isNotEmpty()) {
                sb.append(if (openStack.removeLast() == '{') '}' else ']')
            }
            s = TRAILING_COMMA_REGEX.replace(sb.toString(), "$1")
        }

        return s.ifBlank { "{}" }
    }

    /** Strips leaked `<think>/<thought>/<reasoning>/<reflection>` blocks emitted by reasoning models/relays. */
    fun stripThinkingTags(raw: String): String {
        if (!raw.contains("<", ignoreCase = false)) return raw
        val withoutClosed = THINK_BLOCK_REGEX.replace(raw, "")
        val withoutUnclosed = UNCLOSED_THINK_REGEX.replace(withoutClosed, "")
        return withoutUnclosed.trim()
    }

    fun recordEndpointResult(host: String, ttftMs: Long, ok: Boolean) {
        val cleanHost = host.trim().lowercase()
        if (cleanHost.isEmpty()) return
        metricsByHost.compute(cleanHost) { _, prev ->
            val safeTtft = ttftMs.coerceIn(20L, 30_000L)
            if (prev == null) {
                EndpointMetrics(cleanHost, safeTtft, samples = 1, recentFailures = if (ok) 0 else 1)
            } else {
                val nextEwma = if (ok) ((prev.ewmaTtftMs * 7 + safeTtft * 3) / 10) else prev.ewmaTtftMs
                val nextFail = if (ok) (prev.recentFailures - 1).coerceAtLeast(0) else (prev.recentFailures + 1).coerceAtMost(10)
                prev.copy(ewmaTtftMs = nextEwma, samples = prev.samples + 1, recentFailures = nextFail)
            }
        }
    }

    fun metricsFor(host: String): EndpointMetrics? = metricsByHost[host.trim().lowercase()]
}
