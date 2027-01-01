/*
 * Copyright (c) 2026 codex go — Sol Next Project (v9.5.0 Universal Model Accelerator & Wire Healer)
 */

package ai.sol.next.core.net

import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * **Sol Next v9.5.0 — Model-Agnostic Accelerator & Output Self-Healer**
 *
 * Ensures ANY connected model (DeepSeek, Claude, GPT, Gemini, Qwen, Kimi, GLM, Grok, OpenRouter,
 * Sub2API, New-API, or local Ollama) runs with flagship speed, CLI-grade stability, and tool-call accuracy:
 * 1. **Tool JSON Self-Healer (`repairToolArgsJson`)**: Fixes common third-party model tool-arg quirks
 *    (markdown fences, Python single-quoted keys/strings, unquoted keys, `True`/`False`/`None`,
 *    trailing commas, concatenated JSON objects, unclosed braces/brackets, `#12` element IDs) before JSON parsing.
 * 2. **Reasoning Tag Cleaner (`stripThinkingTags`) & Live Stream Splitter (`ThinkTagStreamSplitter`)**:
 *    Cleanly removes leaked `<think>`, `<thought>`, `<reasoning>`, and `<reflection>` blocks
 *    (including unclosed trailing tags and prompt-prefilled orphan closing tags) without damaging real content.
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

    private val CODE_FENCE_REGEX = Regex("""^```(?:json|jsonl|python|py)?\s*([\s\S]*?)\s*```$""", RegexOption.IGNORE_CASE)
    private val TRAILING_COMMA_REGEX = Regex(""",\s*([}\]])""")
    private val THINK_BLOCK_REGEX = Regex(
        """<(think|thought|reasoning|reflection)\b[^>]*>[\s\S]*?</\1>\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val PIPE_THOUGHT_BLOCK_REGEX = Regex(
        """<\|thought\|>[\s\S]*?<\|/thought\|>\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val UNCLOSED_THINK_REGEX = Regex(
        """<(?:think|thought|reasoning|reflection|\|thought\|)\b[^>]*>[\s\S]*$""",
        RegexOption.IGNORE_CASE,
    )
    private val ORPHAN_CLOSE_THINK_REGEX = Regex(
        """^[\s\S]*?</(?:think|thought|reasoning|reflection)>\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val HASH_ID_VALUE_REGEX = Regex("""("(?:id|from_id|to_id|element_id|node_id)"\s*:\s*)"#(\d+)"""")

    /**
     * Stateful streaming splitter that separates inline `<think>...</think>`, `<thought>...</thought>`,
     * `<reasoning>...</reasoning>`, and `<reflection>...</reflection>` blocks into `onThinking`
     * in real time so raw thinking tags NEVER leak into visible `onToken` / `textBuf` output.
     */
    class ThinkTagStreamSplitter {
        private val pending = StringBuilder()
        private var activeCloseTag: String? = null
        private var emittedAnyVisible = false

        private val openTagNames = listOf("think", "thought", "reasoning", "reflection")

        fun feed(
            chunk: String,
            onVisible: (String) -> Unit,
            onThinking: (String) -> Unit,
        ) {
            if (chunk.isEmpty()) return
            // Keep ordinary deltas intact. Only potential or split tags need the pending buffer.
            if (pending.isEmpty() && '<' !in chunk) {
                if (activeCloseTag == null) {
                    emittedAnyVisible = true
                    onVisible(chunk)
                } else onThinking(chunk)
                return
            }
            pending.append(chunk)
            drain(onVisible = onVisible, onThinking = onThinking)
        }

        fun flush(
            onVisible: (String) -> Unit,
            onThinking: (String) -> Unit,
        ) {
            if (pending.isEmpty()) return
            val rem = pending.toString()
            pending.setLength(0)
            if (activeCloseTag != null) {
                // Unclosed thinking tag at EOF: keep strictly inside reasoningBuf, NEVER leak to visible output!
                onThinking(rem)
            } else {
                // Avoid emitting a dangling partial opening tag like "<think" if it matches an exact tag prefix
                val trimmed = rem.trimStart()
                val isPartialOpenTag = trimmed.startsWith("<") &&
                    !trimmed.contains(">") &&
                    openTagNames.any { "<$it".startsWith(trimmed.lowercase()) }
                if (isPartialOpenTag) {
                    onThinking(rem)
                } else {
                    if (rem.isNotEmpty()) {
                        emittedAnyVisible = true
                        onVisible(rem)
                    }
                }
            }
        }

        private fun drain(
            onVisible: (String) -> Unit,
            onThinking: (String) -> Unit,
        ) {
            while (pending.isNotEmpty()) {
                val closeTag = activeCloseTag
                if (closeTag == null) {
                    val lt = pending.indexOf("<")
                    if (lt < 0) {
                        val out = pending.toString()
                        pending.setLength(0)
                        if (out.isNotEmpty()) {
                            emittedAnyVisible = true
                            onVisible(out)
                        }
                        return
                    }
                    if (lt > 0) {
                        val safe = pending.substring(0, lt)
                        pending.delete(0, lt)
                        if (safe.isNotEmpty()) {
                            emittedAnyVisible = true
                            onVisible(safe)
                        }
                    }
                    // Now pending starts with '<'
                    val matchedOpen = matchOpeningTagAtStart(pending)
                    if (matchedOpen != null) {
                        val (tagName, endExclusive) = matchedOpen
                        pending.delete(0, endExclusive)
                        activeCloseTag = "</$tagName>"
                        continue
                    }
                    // Strip stray orphan closing tags (`</think>` / `</thought>`) so they never render raw
                    val matchedOrphanClose = matchOrphanClosingTagAtStart(pending)
                    if (matchedOrphanClose > 0) {
                        pending.delete(0, matchedOrphanClose)
                        if (!emittedAnyVisible) trimLeadingNewlines(pending)
                        continue
                    }
                    if (couldBeTagPrefix(pending)) {
                        // Wait for more characters before deciding whether this '<' starts a think tag
                        return
                    }
                    // Literal '<' (e.g. "a < b" or "<div>"): emit single char and keep scanning
                    pending.deleteCharAt(0)
                    emittedAnyVisible = true
                    onVisible("<")
                } else {
                    val closeIdx = indexOfIgnoreCase(pending, closeTag)
                    if (closeIdx >= 0) {
                        if (closeIdx > 0) {
                            onThinking(pending.substring(0, closeIdx))
                        }
                        pending.delete(0, closeIdx + closeTag.length)
                        activeCloseTag = null
                        if (!emittedAnyVisible) {
                            trimLeadingNewlines(pending)
                        }
                        continue
                    }
                    // Flush everything strictly before the tail that could hold a partial closing tag
                    val keepTail = closeTag.length - 1
                    val lastLt = pending.lastIndexOf("<")
                    val safeLen = when {
                        lastLt < 0 -> pending.length
                        pending.length - lastLt <= keepTail -> lastLt
                        else -> pending.length
                    }
                    if (safeLen > 0) {
                        onThinking(pending.substring(0, safeLen))
                        pending.delete(0, safeLen)
                    }
                    return
                }
            }
        }

        private fun matchOpeningTagAtStart(buf: StringBuilder): Pair<String, Int>? {
            val gt = buf.indexOf(">")
            if (gt < 0 || gt > 48) return null
            val inside = buf.substring(1, gt).trim()
            if (inside.isEmpty() || inside.startsWith("/")) return null
            val spaceIdx = inside.indexOfFirst { it.isWhitespace() }
            val name = (if (spaceIdx >= 0) inside.substring(0, spaceIdx) else inside).lowercase()
            return if (name in openTagNames) name to (gt + 1) else null
        }

        private fun matchOrphanClosingTagAtStart(buf: StringBuilder): Int {
            val gt = buf.indexOf(">")
            if (gt < 0 || gt > 20) return -1
            if (buf.length < 2 || buf[1] != '/') return -1
            val name = buf.substring(2, gt).trim().lowercase()
            return if (name in openTagNames) gt + 1 else -1
        }

        private fun couldBeTagPrefix(buf: StringBuilder): Boolean {
            if (buf.length > 48) return false
            val gt = buf.indexOf(">")
            if (gt >= 0) return false
            val lower = buf.toString().lowercase()
            for (name in openTagNames) {
                val fullOpen = "<$name"
                val fullClose = "</$name>"
                if (fullOpen.startsWith(lower) || lower.startsWith("$fullOpen ")) return true
                if (fullClose.startsWith(lower)) return true
            }
            return false
        }

        private fun trimLeadingNewlines(buf: StringBuilder) {
            while (buf.isNotEmpty() && (buf[0] == '\n' || buf[0] == '\r')) {
                buf.deleteCharAt(0)
            }
        }

        private fun indexOfIgnoreCase(haystack: CharSequence, needle: String): Int {
            val limit = haystack.length - needle.length
            if (limit < 0) return -1
            for (i in 0..limit) {
                var matched = true
                for (j in needle.indices) {
                    if (haystack[i + j].lowercaseChar() != needle[j].lowercaseChar()) {
                        matched = false
                        break
                    }
                }
                if (matched) return i
            }
            return -1
        }
    }

    /**
     * Extracts the first quote-aware balanced `{...}` JSON object from arbitrary narration or
     * concatenated JSON text (public API contract).
     */
    fun extractFirstJsonObject(raw: String): String? = extractFirstBalancedJsonObject(raw)

    /** Extracts the first quote-aware balanced `{...}` object from arbitrary narration/concatenated text. */
    fun extractFirstBalancedJsonObject(raw: String): String? {
        val start = raw.indexOf('{')
        if (start < 0) return null
        var inDoubleStr = false
        var inSingleStr = false
        var esc = false
        var depth = 0
        for (i in start until raw.length) {
            val ch = raw[i]
            if (inDoubleStr) {
                if (esc) esc = false
                else if (ch == '\\') esc = true
                else if (ch == '"') inDoubleStr = false
                continue
            }
            if (inSingleStr) {
                if (esc) esc = false
                else if (ch == '\\') esc = true
                else if (ch == '\'') inSingleStr = false
                continue
            }
            when (ch) {
                '"' -> inDoubleStr = true
                '\'' -> inSingleStr = true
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
     * Converts Python-dict / JS-object quirks inside a JSON-like object starting at `{`:
     * - Single-quoted keys and string literals (`'key': 'val'`) -> valid double-quoted JSON strings
     *   (never touching apostrophes inside double-quoted strings!)
     * - Unquoted simple keys (`{id: 3, text: "hi"}`) -> `{"id": 3, "text": "hi"}`
     * - Python `True` / `False` / `None` literals outside strings -> `true` / `false` / `null`
     * Stops cleanly once the outermost `{...}` balances back to depth 0.
     */
    private fun normalizePythonicJsonObject(input: String): String {
        val out = StringBuilder(input.length + 16)
        var i = 0
        val n = input.length
        var depth = 0
        var prevNonWs = '\u0000'

        while (i < n) {
            val ch = input[i]
            when {
                ch == '"' -> {
                    out.append('"')
                    i++
                    var esc = false
                    while (i < n) {
                        val c = input[i]
                        out.append(c)
                        i++
                        if (esc) {
                            esc = false
                        } else if (c == '\\') {
                            esc = true
                        } else if (c == '"') {
                            break
                        }
                    }
                    prevNonWs = '"'
                }
                ch == '\'' -> {
                    out.append('"')
                    i++
                    var esc = false
                    while (i < n) {
                        val c = input[i]
                        i++
                        if (esc) {
                            when (c) {
                                '\'' -> out.append('\'')
                                '"' -> out.append("\\\"")
                                else -> out.append('\\').append(c)
                            }
                            esc = false
                        } else if (c == '\\') {
                            esc = true
                        } else if (c == '\'') {
                            break
                        } else if (c == '"') {
                            out.append("\\\"")
                        } else if (c == '\n') {
                            out.append("\\n")
                        } else if (c == '\r') {
                            out.append("\\r")
                        } else if (c == '\t') {
                            out.append("\\t")
                        } else {
                            out.append(c)
                        }
                    }
                    out.append('"')
                    prevNonWs = '"'
                }
                ch == '{' -> {
                    depth++
                    out.append(ch)
                    prevNonWs = ch
                    i++
                }
                ch == '}' -> {
                    depth--
                    out.append(ch)
                    prevNonWs = ch
                    i++
                    if (depth == 0) break
                }
                ch.isLetter() || ch == '_' -> {
                    val start = i
                    while (i < n && (input[i].isLetterOrDigit() || input[i] == '_')) {
                        i++
                    }
                    val word = input.substring(start, i)
                    var look = i
                    while (look < n && input[look].isWhitespace()) look++
                    val isObjectKey = look < n && input[look] == ':' && (prevNonWs == '{' || prevNonWs == ',')
                    if (isObjectKey) {
                        out.append('"').append(word).append('"')
                        prevNonWs = '"'
                    } else {
                        when (word) {
                            "True" -> out.append("true")
                            "False" -> out.append("false")
                            "None" -> out.append("null")
                            else -> out.append(word)
                        }
                        prevNonWs = word.last()
                    }
                }
                else -> {
                    out.append(ch)
                    if (!ch.isWhitespace()) prevNonWs = ch
                    i++
                }
            }
        }
        return out.toString()
    }

    private val elementKeys = setOf("id", "element_id", "node_id", "target_id")
    private val gestureKeys = elementKeys + setOf("from_id", "to_id")
    private val elementNumber = Regex("#[0-9]+")

    /** Only fields in the phone-action schema describe numeric screen handles. */
    internal fun normalizeUiIds(toolName: String, args: JsonObject): JsonObject {
        val keys = when (toolName.trim().lowercase()) {
            "ui_click", "ui_type", "ui_scroll", "os_tap", "os_click", "os_type", "os_scroll" -> elementKeys
            "ui_gesture", "ui_drag", "os_drag" -> gestureKeys
            "ui_action_chain", "os_batch_actions" -> {
                val steps = args["steps"] as? JsonArray ?: return args
                val fixed = steps.map { item ->
                    val step = item as? JsonObject ?: return@map item
                    val op = (step["op"] as? JsonPrimitive)?.contentOrNull?.lowercase()
                    when (op) {
                        "click", "tap", "type", "scroll", "ui_click", "ui_type", "ui_scroll" -> normalizeUiIds("ui_click", step)
                        "gesture", "drag", "ui_gesture" -> normalizeUiIds("ui_gesture", step)
                        else -> step
                    }
                }
                return if (fixed == steps) args else JsonObject(args + ("steps" to JsonArray(fixed)))
            }
            else -> return args
        }
        var updated: MutableMap<String, JsonElement>? = null
        for (key in keys) {
            val value = args[key] as? JsonPrimitive ?: continue
            if (!value.isString || !elementNumber.matches(value.content)) continue
            val number = value.content.substring(1).toIntOrNull() ?: continue
            if (updated == null) updated = args.toMutableMap()
            updated[key] = JsonPrimitive(number)
        }
        return updated?.let { JsonObject(it) } ?: args
    }

    /** Keep the single-argument entry point for older callers repairing malformed phone actions. */
    fun repairToolArgsJson(raw: String): String = repairToolArgsJson(raw, toolName = null)

    fun repairToolArgsJson(raw: String, toolName: String?): String {
        var s = raw.trim()
        if (s.isEmpty()) return "{}"

        fun preserveObject(text: String, original: String = text): String? {
            if (!text.startsWith('{') || !text.endsWith('}')) return null
            val obj = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
            if (toolName.isNullOrEmpty()) return original
            val fixed = normalizeUiIds(toolName, obj)
            return if (fixed === obj) original else fixed.toString()
        }

        // Never run regex repairs over valid JSON. Tags and comma/bracket pairs inside
        // strings may be literal tool input and external identifiers are opaque.
        preserveObject(s, raw)?.let { return it }
        s = stripThinkingTagsOutsideJson(s).trim()
        if (s.isEmpty()) return "{}"

        // Unwrap double-encoded JSON string literals (e.g. Gemini/New-API `"{\"id\": 3}"`)
        if (s.length >= 4 && s.startsWith("\"") && s.endsWith("\"") && s.contains("\\\"")) {
            val unwrapped = runCatching { (Json.parseToJsonElement(s) as? JsonPrimitive)?.contentOrNull }
                .getOrNull()?.trim() ?: s.substring(1, s.length - 1)
                .replace("\\\"", "\"").replace("\\\\", "\\").trim()
            if (unwrapped.startsWith("{")) s = unwrapped
        }

        // Strip markdown ```json ... ``` wrapper
        CODE_FENCE_REGEX.matchEntire(s)?.let { m ->
            s = m.groupValues[1].trim()
        }
        preserveObject(s)?.let { return it }

        // Slice to the first `{` and extract/normalize Pythonic single-quoted/unquoted keys/True/False/None
        val firstBrace = s.indexOf('{')
        if (firstBrace >= 0) {
            val sliced = s.substring(firstBrace)
            val normalized = normalizePythonicJsonObject(sliced)
            val balanced = extractFirstJsonObject(normalized)
            s = balanced ?: normalized
        }

        // Only the legacy malformed-action API inferred a phone action without a name.
        if (toolName == null) s = HASH_ID_VALUE_REGEX.replace(s, "$1$2")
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

        return preserveObject(s) ?: s.ifBlank { "{}" }
    }

    /** Escape literal '<' in JSON strings before removing reasoning around tool envelopes. */
    internal fun stripThinkingTagsOutsideJson(raw: String): String {
        if ('<' !in raw || '"' !in raw) return stripThinkingTags(raw)
        var depth = 0
        var quoted = false
        var escaped = false
        val safe = StringBuilder(raw.length)
        for (ch in raw) {
            if (quoted) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') quoted = false
                else if (ch == '<') {
                    safe.append("\\u003c")
                    continue
                }
            } else when (ch) {
                '{', '[' -> depth++
                '}', ']' -> if (depth > 0) depth--
                '"' -> quoted = depth > 0
            }
            safe.append(ch)
        }
        return stripThinkingTags(safe.toString())
    }

    /**
     * Strips leaked `<think>/<thought>/<reasoning>/<reflection>` (and `<|thought|>`) blocks
     * emitted by reasoning models/relays, including unclosed trailing tags and prompt-prefilled
     * orphan closing `</think>` tags.
     */
    fun stripThinkingTags(raw: String): String {
        if (!raw.contains("<", ignoreCase = false)) return raw
        var cleaned = THINK_BLOCK_REGEX.replace(raw, "")
        cleaned = PIPE_THOUGHT_BLOCK_REGEX.replace(cleaned, "")
        // Handle chat-template prefilled reasoning where output starts directly with thought text and ends with `</think>`
        if (ORPHAN_CLOSE_THINK_REGEX.containsMatchIn(cleaned) &&
            !Regex("""<(?:think|thought|reasoning|reflection)\b""", RegexOption.IGNORE_CASE).containsMatchIn(cleaned)
        ) {
            cleaned = ORPHAN_CLOSE_THINK_REGEX.replace(cleaned, "")
        }
        cleaned = UNCLOSED_THINK_REGEX.replace(cleaned, "")
        return cleaned.trim()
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
