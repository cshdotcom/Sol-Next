/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.graph

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Sol Micro-DSL v1.0 Compiler & Streaming Extractor (Sol Next v6.5.0).
 *
 * Cuts multi-step action output tokens by **75–82%** (~38 tokens vs ~185 JSON tokens) and enables
 * microsecond `;`-delimited SSE prefire + inline local micro-control-flow (`?` optional, `||` fallback, `*N` repeat).
 *
 * Syntax (one statement per `;` or newline):
 *   o <app>                     -> os_open_app
 *   u <app|uri>[|<query>]       -> os_deep_link (Top-30 App URI instant teleport)
 *   a <kind>[|<target>]         -> os_semantic_action
 *   c <query>                   -> os_click_text
 *   c? <query>                  -> optional os_click_text (skips silently if absent!)
 *   sc <query>[|<maxScrolls>]   -> os_scroll_find_click
 *   ct <query>|<text>[|1]       -> os_click_and_type (|1 or |true = submit)
 *   t <text>                    -> os_type_text
 *   p <x>,<y>                   -> os_tap
 *   lp <query|x,y>[|<ms>][|phys]-> os_long_press (phys => nativeFirst=false)
 *   d <from>><to>[|<ms>][|lp]   -> os_drag (from/to = x,y or query; |lp => longPressFirst=true)
 *   sw <x1>,<y1>><x2>,<y2>[|<ms>]-> os_swipe
 *   wf <text>[|<ms>]            -> os_wait_for
 *   w <ms>                      -> os_wait
 *   k <back|home|recents>       -> os_global_action
 *   api <op>|<domain>[|<val>]   -> os_system_api
 *   sh <cmd>                    -> os_sys_shell
 *   r                           -> os_read_screen
 *
 * Control flow modifiers:
 *   - Optional: append `?` to verb (`c? 跳过`, `wf? 广告|1000`) -> failure does NOT abort batch.
 *   - Fallback: `alt1 || alt2` (`c 确定 || p 500,850`) -> tries left, falls back right locally.
 *   - Repeat: trailing `*N` (`p 825,875 *3`, capped 1..8) -> executes statement N times.
 */
object SolMicroDsl {

    data class CompiledStatement(
        val raw: String,
        val alternatives: List<JsonObject>,
        val optional: Boolean = false,
        val repeat: Int = 1,
    )

    private val COORD_PAIR = Regex("^\\s*(\\d{1,4})\\s*[,，]\\s*(\\d{1,4})\\s*$")
    private val REPEAT_SUFFIX = Regex("^(.*?)\\s*\\*\\s*(\\d+)\\s*$")

    /** Compiles an entire multi-statement Micro-DSL script into ordered [CompiledStatement]s. */
    fun compile(dsl: String): List<CompiledStatement> {
        if (dsl.isBlank()) return emptyList()
        val rawStatements = splitStatements(dsl)
        val out = ArrayList<CompiledStatement>(rawStatements.size)
        for (stmt in rawStatements) {
            parseStatement(stmt)?.let { out += it }
        }
        return out
    }

    /** Compiles a single Micro-DSL statement (used by both full batch execution and mid-SSE streaming prefire). */
    fun parseStatement(rawStatement: String): CompiledStatement? {
        val trimmed = rawStatement.trim()
        if (trimmed.isEmpty()) return null

        // Check trailing repeat `*N` (e.g. "p 825,875 *3"), avoiding shell commands containing globs
        var body = trimmed
        var repeat = 1
        val lowerPrefix = body.lowercase()
        val isShell = lowerPrefix.startsWith("sh ") || lowerPrefix.startsWith("shell ")
        if (!isShell) {
            val repMatch = REPEAT_SUFFIX.matchEntire(body)
            if (repMatch != null) {
                body = repMatch.groupValues[1].trim()
                repeat = (repMatch.groupValues[2].toIntOrNull() ?: 1).coerceIn(1, 8)
            }
        }

        // Split inline fallback alternatives `alt1 || alt2` (except inside shell `sh` commands!)
        val rawAlts = if (isShell) listOf(body) else body.split("||").map(String::trim).filter(String::isNotEmpty)
        if (rawAlts.isEmpty()) return null

        var optional = false
        val alts = ArrayList<JsonObject>(rawAlts.size)
        for (alt in rawAlts) {
            val (stepObj, isOpt) = parseAtomic(alt) ?: continue
            if (isOpt) optional = true
            alts += stepObj
        }
        if (alts.isEmpty()) return null
        return CompiledStatement(raw = trimmed, alternatives = alts, optional = optional, repeat = repeat)
    }

    /**
     * Pure-JVM streaming extractor matching Rust `extract_completed_dsl_statements`:
     * extracts `;`-terminated statements from `"dsl":"..."` in a partial JSON tool call.
     */
    fun extractStreamedDsl(partialJson: String): List<String> {
        val keyIdx = partialJson.indexOf("\"dsl\"")
        if (keyIdx < 0) return emptyList()
        var i = keyIdx + 5
        while (i < partialJson.length && partialJson[i].isWhitespace()) i++
        if (i >= partialJson.length || partialJson[i] != ':') return emptyList()
        i++
        while (i < partialJson.length && partialJson[i].isWhitespace()) i++
        if (i >= partialJson.length || partialJson[i] != '"') return emptyList()
        i++

        val out = ArrayList<String>()
        val cur = StringBuilder()
        var escaped = false
        while (i < partialJson.length) {
            val ch = partialJson[i]
            if (escaped) {
                when (ch) {
                    '"' -> cur.append('"')
                    '\\' -> cur.append('\\')
                    'n', 'r' -> {
                        val s = cur.toString().trim()
                        if (s.isNotEmpty()) out += "DSL:$s"
                        cur.clear()
                    }
                    't' -> cur.append(' ')
                    else -> cur.append('\\').append(ch)
                }
                escaped = false
                i++
                continue
            }
            when (ch) {
                '\\' -> escaped = true
                '"' -> {
                    val s = cur.toString().trim()
                    if (s.isNotEmpty()) out += "DSL:$s"
                    break
                }
                ';', '；' -> {
                    val s = cur.toString().trim()
                    if (s.isNotEmpty()) out += "DSL:$s"
                    cur.clear()
                }
                else -> cur.append(ch)
            }
            i++
        }
        return out
    }

    private fun splitStatements(dsl: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        for (ch in dsl) {
            if (ch == ';' || ch == '；' || ch == '\n' || ch == '\r') {
                val s = cur.toString().trim()
                if (s.isNotEmpty()) out += s
                cur.clear()
            } else {
                cur.append(ch)
            }
        }
        val tail = cur.toString().trim()
        if (tail.isNotEmpty()) out += tail
        return out
    }

    private fun parseAtomic(expr: String): Pair<JsonObject, Boolean>? {
        val clean = expr.trim()
        if (clean.isEmpty()) return null
        val firstSpace = clean.indexOfFirst { it.isWhitespace() }
        var rawVerb = (if (firstSpace < 0) clean else clean.substring(0, firstSpace)).trim().lowercase()
        val rest = if (firstSpace < 0) "" else clean.substring(firstSpace + 1).trim()

        var optional = false
        if (rawVerb.endsWith("?") || rawVerb.endsWith("？")) {
            optional = true
            rawVerb = rawVerb.dropLast(1)
        }

        val args = rest.split('|', '｜').map(String::trim)

        val obj: JsonObject = when (rawVerb) {
            "o", "open", "app", "open_app", "os_open_app" -> {
                val q = rest.trim()
                if (q.isEmpty()) return null
                buildJsonObject { put("tool", "os_open_app"); put("query", q) }
            }
            "u", "uri", "url", "dl", "deeplink", "deep_link", "os_deep_link" -> {
                val target = args.getOrNull(0).orEmpty()
                val query = args.getOrNull(1).orEmpty()
                if (target.isEmpty()) return null
                buildJsonObject {
                    put("tool", "os_deep_link")
                    put("target", target)
                    if (query.isNotEmpty()) put("query", query)
                }
            }
            "a", "sem", "semantic", "semantic_action", "os_semantic_action" -> {
                val kind = args.getOrNull(0).orEmpty()
                val target = args.drop(1).joinToString("|").trim()
                if (kind.isEmpty()) return null
                buildJsonObject {
                    put("tool", "os_semantic_action")
                    put("kind", kind)
                    if (target.isNotEmpty()) put("target", target)
                }
            }
            "c", "click", "click_text", "os_click_text" -> {
                val q = rest.trim()
                if (q.isEmpty()) return null
                buildJsonObject { put("tool", "os_click_text"); put("query", q) }
            }
            "sc", "scroll", "scroll_click", "scroll_find_click", "os_scroll_find_click" -> {
                val q = args.getOrNull(0).orEmpty()
                if (q.isEmpty()) return null
                val maxS = args.getOrNull(1)?.toIntOrNull()?.coerceIn(1, 8)
                buildJsonObject {
                    put("tool", "os_scroll_find_click")
                    put("query", q)
                    if (maxS != null) put("maxScrolls", maxS)
                }
            }
            "ct", "click_type", "click_and_type", "os_click_and_type" -> {
                val q = args.getOrNull(0).orEmpty()
                val txt = args.getOrNull(1).orEmpty()
                if (q.isEmpty() || txt.isEmpty()) return null
                var submit = false
                var clearFirst = false
                for (flag in args.drop(2)) {
                    val low = flag.lowercase()
                    if (low in setOf("1", "true", "yes", "submit", "enter")) submit = true
                    if (low in setOf("clear", "cls", "replace", "overwrite", "清空")) clearFirst = true
                }
                buildJsonObject {
                    put("tool", "os_click_and_type")
                    put("query", q)
                    put("text", txt)
                    put("submit", submit)
                    if (clearFirst) put("clearFirst", true)
                }
            }
            "t", "type", "input", "type_text", "os_type_text" -> {
                val hasClearFlag = args.size >= 2 && args.last().lowercase() in setOf("clear", "cls", "replace", "清空")
                val txt = if (hasClearFlag) args.dropLast(1).joinToString("|") else rest
                if (txt.isEmpty()) return null
                buildJsonObject {
                    put("tool", "os_type_text")
                    put("text", txt)
                    if (hasClearFlag) put("clearFirst", true)
                }
            }
            "p", "tap", "os_tap" -> {
                val m = COORD_PAIR.matchEntire(rest) ?: return null
                val x = m.groupValues[1].toInt().coerceIn(0, 999)
                val y = m.groupValues[2].toInt().coerceIn(0, 999)
                buildJsonObject { put("tool", "os_tap"); put("x", x); put("y", y) }
            }
            "lp", "long", "longpress", "long_press", "os_long_press" -> {
                val target = args.getOrNull(0).orEmpty()
                if (target.isEmpty()) return null
                var dur = 750L
                var nativeFirst = true
                for (extra in args.drop(1)) {
                    val low = extra.lowercase()
                    when {
                        low == "phys" || low == "physical" || low == "false" -> nativeFirst = false
                        low == "native" || low == "true" -> nativeFirst = true
                        extra.toLongOrNull() != null -> dur = extra.toLong().coerceIn(450L, 5_000L)
                    }
                }
                val coord = COORD_PAIR.matchEntire(target)
                buildJsonObject {
                    put("tool", "os_long_press")
                    if (coord != null) {
                        put("x", coord.groupValues[1].toInt().coerceIn(0, 999))
                        put("y", coord.groupValues[2].toInt().coerceIn(0, 999))
                    } else {
                        put("query", target)
                    }
                    put("durationMs", dur)
                    put("nativeFirst", nativeFirst)
                }
            }
            "d", "drag", "os_drag" -> {
                val span = args.getOrNull(0).orEmpty()
                val arrowIdx = span.indexOfFirst { it == '>' || it == '＞' || it == '→' }
                if (arrowIdx <= 0 || arrowIdx >= span.length - 1) return null
                val fromRaw = span.substring(0, arrowIdx).trim().removeSuffix("-")
                val toRaw = span.substring(arrowIdx + 1).trim()
                if (fromRaw.isEmpty() || toRaw.isEmpty()) return null
                var dur = 420L
                var lpFirst = false
                var settle = 120L
                for (extra in args.drop(1)) {
                    val low = extra.lowercase()
                    when {
                        low == "lp" || low == "hold" || low == "true" -> lpFirst = true
                        low.startsWith("s") && low.drop(1).toLongOrNull() != null -> settle = low.drop(1).toLong().coerceIn(60L, 400L)
                        extra.toLongOrNull() != null -> dur = extra.toLong().coerceIn(140L, 3_000L)
                    }
                }
                val fromC = COORD_PAIR.matchEntire(fromRaw)
                val toC = COORD_PAIR.matchEntire(toRaw)
                buildJsonObject {
                    put("tool", "os_drag")
                    if (fromC != null) {
                        put("x1", fromC.groupValues[1].toInt().coerceIn(0, 999))
                        put("y1", fromC.groupValues[2].toInt().coerceIn(0, 999))
                    } else {
                        put("fromQuery", fromRaw)
                    }
                    if (toC != null) {
                        put("x2", toC.groupValues[1].toInt().coerceIn(0, 999))
                        put("y2", toC.groupValues[2].toInt().coerceIn(0, 999))
                    } else {
                        put("toQuery", toRaw)
                    }
                    put("longPressFirst", lpFirst)
                    put("durationMs", dur)
                    put("settleMs", settle)
                }
            }
            "sw", "swipe", "os_swipe" -> {
                val span = args.getOrNull(0).orEmpty()
                val arrowIdx = span.indexOfFirst { it == '>' || it == '＞' || it == '→' }
                if (arrowIdx <= 0 || arrowIdx >= span.length - 1) return null
                val fromC = COORD_PAIR.matchEntire(span.substring(0, arrowIdx).trim().removeSuffix("-")) ?: return null
                val toC = COORD_PAIR.matchEntire(span.substring(arrowIdx + 1).trim()) ?: return null
                val dur = args.getOrNull(1)?.toLongOrNull()?.coerceIn(80L, 2_000L) ?: 200L
                buildJsonObject {
                    put("tool", "os_swipe")
                    put("x1", fromC.groupValues[1].toInt().coerceIn(0, 999))
                    put("y1", fromC.groupValues[2].toInt().coerceIn(0, 999))
                    put("x2", toC.groupValues[1].toInt().coerceIn(0, 999))
                    put("y2", toC.groupValues[2].toInt().coerceIn(0, 999))
                    put("durationMs", dur)
                }
            }
            "wf", "waitfor", "wait_for", "os_wait_for" -> {
                val txt = args.getOrNull(0).orEmpty()
                if (txt.isEmpty()) return null
                val ms = args.getOrNull(1)?.toLongOrNull()?.coerceIn(200L, 4_000L) ?: 2_500L
                buildJsonObject { put("tool", "os_wait_for"); put("text", txt); put("ms", ms) }
            }
            "w", "wait", "sleep", "os_wait" -> {
                val ms = rest.toLongOrNull()?.coerceIn(40L, 5_000L) ?: 400L
                buildJsonObject { put("tool", "os_wait"); put("ms", ms) }
            }
            "k", "key", "nav", "global", "global_action", "os_global_action" -> {
                val act = rest.trim().lowercase().ifEmpty { "back" }
                buildJsonObject { put("tool", "os_global_action"); put("action", act) }
            }
            "back", "home", "recents" -> {
                buildJsonObject { put("tool", "os_global_action"); put("action", rawVerb) }
            }
            "api", "sys", "system_api", "os_system_api" -> {
                val parts = if ('|' in rest || '｜' in rest) args else rest.split(Regex("\\s+")).filter(String::isNotEmpty)
                val op = parts.getOrNull(0).orEmpty().ifEmpty { "query" }
                val domain = parts.getOrNull(1).orEmpty()
                val value = parts.getOrNull(2)?.toIntOrNull()
                if (domain.isEmpty()) return null
                buildJsonObject {
                    put("tool", "os_system_api")
                    put("op", op)
                    put("domain", domain)
                    if (value != null) put("value", value)
                }
            }
            "sh", "shell", "sys_shell", "os_sys_shell" -> {
                if (rest.isEmpty()) return null
                buildJsonObject { put("tool", "os_sys_shell"); put("command", rest) }
            }
            "r", "read", "read_screen", "os_read_screen" -> {
                buildJsonObject { put("tool", "os_read_screen") }
            }
            "z", "pinch", "zoom", "os_pinch" -> {
                // Formats: `z 2.0` | `z 500,500|2.0` | `z 500,500|0.5|350`
                val firstCoord = COORD_PAIR.matchEntire(args.getOrNull(0).orEmpty())
                val (cx, cy, scaleStr, durStr) = if (firstCoord != null) {
                    listOf(
                        firstCoord.groupValues[1],
                        firstCoord.groupValues[2],
                        args.getOrNull(1).orEmpty(),
                        args.getOrNull(2).orEmpty(),
                    )
                } else {
                    listOf("500", "500", args.getOrNull(0).orEmpty(), args.getOrNull(1).orEmpty())
                }
                val scale = scaleStr.toDoubleOrNull()?.coerceIn(0.25, 4.0) ?: return null
                val dur = durStr.toLongOrNull()?.coerceIn(140L, 2_500L) ?: 320L
                buildJsonObject {
                    put("tool", "os_pinch")
                    put("cx", cx.toInt().coerceIn(0, 999))
                    put("cy", cy.toInt().coerceIn(0, 999))
                    put("scale", scale)
                    put("durationMs", dur)
                }
            }
            "mt", "multi", "multitouch", "multi_touch", "os_multi_touch" -> {
                // Format: `mt x1,y1>x2,y2@s-e + x1,y1>x2,y2@s-e` (up to 4 concurrent 60Hz pointers!)
                if (rest.isBlank()) return null
                buildJsonObject {
                    put("tool", "os_multi_touch")
                    put("tracks", rest.trim())
                }
            }
            "m", "memo", "note", "scratch", "os_memo" -> {
                // Format: `m key=value` or `m del|key` or `m list`
                if (rest.equals("list", ignoreCase = true)) {
                    buildJsonObject { put("tool", "os_memo"); put("op", "list") }
                } else if (args.size >= 2 && args[0].lowercase() in setOf("set", "append", "del", "delete", "get")) {
                    val op = if (args[0].lowercase() == "delete") "del" else args[0].lowercase()
                    buildJsonObject {
                        put("tool", "os_memo")
                        put("op", op)
                        put("key", args[1])
                        if (args.size >= 3) put("value", args.drop(2).joinToString("|"))
                    }
                } else {
                    val eqIdx = rest.indexOf('=').takeIf { it > 0 } ?: rest.indexOf('：').takeIf { it > 0 }
                    if (eqIdx == null) return null
                    val k = rest.substring(0, eqIdx).trim()
                    val v = rest.substring(eqIdx + 1).trim()
                    if (k.isEmpty()) return null
                    buildJsonObject {
                        put("tool", "os_memo")
                        put("op", "set")
                        put("key", k)
                        put("value", v)
                    }
                }
            }
            else -> return null
        }
        return obj to optional
    }
}
