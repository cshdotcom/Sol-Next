/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Zero-Bloat Native Super Toolkit Engine)
 */

package ai.sol.next.core.hyper

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.Period
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * **Sol Next v9.5.0 — Zero-Dependency Clean-Room Native Super Toolkit Engine (`SolSuperToolkitEngine`)**
 *
 * Unifies 54+ high-frequency developer, SQL, data, crypto, time/cron, network, unit, finance,
 * Chinese compliance/numerals, color/WCAG, Markdown/HTML, Knowledge-Vault, and creator utilities
 * in pure JVM Kotlin with zero third-party jars and zero Android framework dependencies.
 */
object SolSuperToolkitEngine {

    private val compactJson = Json { ignoreUnknownKeys = true }
    private val prettyJson = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private val rng = SecureRandom()

    private const val ULID_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private val ISO_DISPLAY_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z", Locale.US)
    private val CRON_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm (EEE)", Locale.US)

    // Pre-compiled regexes for HTML, Markdown, extraction, and creator analysis
    private val HTML_COMMENT_RE = Regex("""<!--[\s\S]*?-->""")
    private val HTML_STRIP_BLOCK_RE = Regex(
        """<(script|style|noscript|svg|nav|footer|iframe|template)\b[^>]*>[\s\S]*?</\1>""",
        RegexOption.IGNORE_CASE,
    )
    private val HTML_HEAD_RE = Regex("""<head\b[^>]*>[\s\S]*?</head>""", RegexOption.IGNORE_CASE)
    private val HTML_PRE_CODE_RE = Regex("""<pre\b[^>]*>\s*(?:<code\b[^>]*>)?([\s\S]*?)(?:</code>)?\s*</pre>""", RegexOption.IGNORE_CASE)
    private val HTML_TABLE_RE = Regex("""<table\b[^>]*>([\s\S]*?)</table>""", RegexOption.IGNORE_CASE)
    private val HTML_TR_RE = Regex("""<tr\b[^>]*>([\s\S]*?)</tr>""", RegexOption.IGNORE_CASE)
    private val HTML_CELL_RE = Regex("""<t[hd]\b[^>]*>([\s\S]*?)</t[hd]>""", RegexOption.IGNORE_CASE)
    private val HTML_HEADING_RE = Regex("""<h([1-6])\b[^>]*>([\s\S]*?)</h\1>""", RegexOption.IGNORE_CASE)
    private val HTML_LINK_RE = Regex("""<a\b[^>]*href\s*=\s*["']([^"']+)["'][^>]*>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE)
    private val HTML_IMG_RE = Regex("""<img\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val HTML_ATTR_SRC_RE = Regex("""\bsrc\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val HTML_ATTR_ALT_RE = Regex("""\balt\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)
    private val HTML_STRONG_RE = Regex("""<(?:strong|b)\b[^>]*>([\s\S]*?)</(?:strong|b)>""", RegexOption.IGNORE_CASE)
    private val HTML_EM_RE = Regex("""<(?:em|i)\b[^>]*>([\s\S]*?)</(?:em|i)>""", RegexOption.IGNORE_CASE)
    private val HTML_CODE_RE = Regex("""<code\b[^>]*>([\s\S]*?)</code>""", RegexOption.IGNORE_CASE)
    private val HTML_DEL_RE = Regex("""<(?:del|s)\b[^>]*>([\s\S]*?)</(?:del|s)>""", RegexOption.IGNORE_CASE)
    private val HTML_OL_RE = Regex("""<ol\b[^>]*>([\s\S]*?)</ol>""", RegexOption.IGNORE_CASE)
    private val HTML_UL_RE = Regex("""<ul\b[^>]*>([\s\S]*?)</ul>""", RegexOption.IGNORE_CASE)
    private val HTML_LI_RE = Regex("""<li\b[^>]*>([\s\S]*?)</li>""", RegexOption.IGNORE_CASE)
    private val HTML_BLOCKQUOTE_RE = Regex("""<blockquote\b[^>]*>([\s\S]*?)</blockquote>""", RegexOption.IGNORE_CASE)
    private val HTML_HR_RE = Regex("""<hr\b[^>]*/?>""", RegexOption.IGNORE_CASE)
    private val HTML_BR_RE = Regex("""<br\b[^>]*/?>""", RegexOption.IGNORE_CASE)
    private val HTML_BLOCK_BREAK_RE = Regex("""</?(?:p|div|section|article|main|aside|header|dl|dt|dd)\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val HTML_ANY_TAG_RE = Regex("""<[^>]+>""")
    private val HTML_ENTITY_RE = Regex("""&(?:#x([0-9a-fA-F]+)|#(\d+)|([a-zA-Z]+));""")

    private val FENCED_CODE_RE = Regex("""```[\s\S]*?```""")
    private val INLINE_CODE_RE = Regex("""`[^`\n]+`""")
    private val WIKILINK_RE = Regex("""\[\[([^\]\n]+)]]""")
    private val MD_TAG_RE = Regex("""(?<![A-Za-z0-9_/#])#([\u4e00-\u9fffA-Za-z0-9][\u4e00-\u9fffA-Za-z0-9_\-/]{0,31})""")
    private val HEX_COLOR_6_8_RE = Regex("""^[0-9a-fA-F]{6}$|^[0-9a-fA-F]{8}$""")
    private val HEX_COLOR_3_RE = Regex("""^[0-9a-fA-F]{3}$""")

    private val URL_RE = Regex("""https?://[^\s<>"')\]}，。；、]+""", RegexOption.IGNORE_CASE)
    private val EMAIL_RE = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val PHONE_RE = Regex("""(?<!\d)(?:\+\d{1,3}[- ]?\d{2,4}[- ]?\d{3,4}[- ]?\d{3,4}|1[3-9]\d{9}|\(?\d{3}\)?[-.\s]\d{3}[-.\s]\d{4})(?!\d)""")
    private val DATE_RE = Regex("""\b\d{4}[-/.]\d{1,2}[-/.]\d{1,2}\b|\d{4}年\d{1,2}月\d{1,2}日|\b\d{1,2}/\d{1,2}/\d{4}\b""")
    private val NUMBER_RE = Regex("""(?<![A-Za-z0-9_])[-+]?\d+(?:,\d{3})*(?:\.\d+)?%?(?![A-Za-z0-9_])""")
    private val IPV4_RE = Regex("""\b(?:(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.){3}(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\b""")
    private val WORD_RE = Regex("""[A-Za-z0-9]+(?:['’\-][A-Za-z0-9]+)*""")
    private val UNIT_INLINE_RE = Regex("""^\s*([-+]?\d+(?:\.\d+)?)\s*([a-zA-Z°℃℉²µ/斤亩]+)\s*(?:to|in|->|=>|转|换算成?)\s*([a-zA-Z°℃℉²µ/斤亩]+)\s*$""", RegexOption.IGNORE_CASE)
    private val COMBINING_MARKS_RE = Regex("""\p{InCombiningDiacriticalMarks}+""")
    private val WINDOWS_RESERVED_NAMES = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )

    /**
     * Unified dispatcher for all 54+ native Sol Next toolkit operations.
     * Never throws uncaught exceptions — invalid arguments produce clear, actionable error strings.
     */
    fun execute(op: String, input: String, arg1: String = "", arg2: String = ""): String {
        val normOp = op.trim().lowercase(Locale.ROOT).replace('-', '_')
        return runCatching {
            when (normOp) {
                // ── Domain 1: Structured Data, SQL & Markdown Processing ──
                "json_format", "json_pretty" -> jsonFormat(input)
                "json_minify", "json_compact" -> jsonMinify(input)
                "json_query", "json_path" -> jsonQuery(input, arg1)
                "json_flatten" -> jsonFlatten(input)
                "json_diff" -> jsonDiff(input, arg1)
                "json_to_csv" -> jsonToCsv(input, arg1.ifBlank { "," })
                "csv_to_markdown", "csv_to_md" -> csvToMarkdown(input, arg1)
                "json_to_markdown_table", "json_to_md" -> jsonToMarkdownTable(input)
                "markdown_table", "md_table" -> markdownTable(input, arg1)
                "sql_format", "sql_pretty", "sql" -> sqlFormat(input)
                "html_to_markdown", "html_to_md" -> htmlToMarkdown(input)
                "html_escape" -> htmlEscape(input)
                "html_unescape" -> htmlUnescape(input)
                "text_diff", "diff" -> textDiff(input, arg1, arg2.toIntOrNull() ?: 3)
                "text_stats", "word_count" -> textStats(input)
                "text_extract", "extract" -> textExtract(input, arg1)
                "text_dedup_sort", "dedup_sort" -> textDedupSort(input, arg1)
                "case_convert", "case" -> caseConvert(input, arg1)
                "slugify", "slug" -> slugify(input, arg1)
                "markdown_links_tags", "wikilinks" -> formatMarkdownLinksAndTags(input)

                // ── Domain 2: Cryptography, Encoding & Developer Utilities ──
                "base64_encode", "b64_encode" -> base64Encode(input, urlSafe = arg1.equals("url", ignoreCase = true))
                "base64_decode", "b64_decode" -> base64Decode(input)
                "url_encode" -> urlEncode(input, formStyle = arg1.equals("form", ignoreCase = true))
                "url_decode" -> urlDecode(input)
                "url_parse", "parse_url" -> urlParse(input)
                "hex_encode" -> hexEncode(input, uppercase = arg1.equals("upper", ignoreCase = true), separator = arg2)
                "hex_decode" -> hexDecode(input)
                "hash_sha256", "sha256" -> hashHex(input, "SHA-256")
                "hash_sha512", "sha512" -> hashHex(input, "SHA-512")
                "hash_sha1", "sha1" -> hashHex(input, "SHA-1")
                "hash_md5", "md5" -> hashHex(input, "MD5")
                "hmac_sha256" -> hmacSha256(input, arg1, asBase64 = arg2.equals("base64", ignoreCase = true))
                "jwt_decode", "jwt" -> jwtDecode(input)
                "uuid_gen", "uuid" -> uuidGen(arg1.ifBlank { input }.toIntOrNull() ?: 1)
                "ulid_gen", "ulid" -> ulidGen(arg1.ifBlank { input }.toIntOrNull() ?: 1)
                "password_gen", "pass_gen" -> dispatchPasswordGen(input, arg1, arg2)
                "password_strength", "pass_strength" -> passwordStrength(input)
                "regex_test", "regex" -> regexTest(input, arg1, arg2)
                "number_base", "base_convert" -> numberBaseConvert(input, arg1, arg2)
                "chmod_calc", "chmod" -> chmodCalc(input)
                "semver_compare", "semver" -> semverCompare(input, arg1)

                // ── Domain 3: Schedule, Timezone & Network Utilities ──
                "cron_explain", "cron" -> cronExplain(input, arg1, arg2)
                "timestamp_convert", "timestamp", "epoch" -> timestampConvert(input, arg1)
                "timezone_convert", "tz_convert" -> timezoneConvert(input, arg1, arg2)
                "cidr_calc", "cidr", "ip_calc" -> cidrCalc(input, arg1)
                "http_status", "http" -> httpStatusExplain(input)

                // ── Domain 4: Units, Finance, Compliance, Color & Creator Tools ──
                "unit_convert", "convert" -> unitConvert(input, arg1, arg2)
                "byte_size" -> byteSizeBreakdown(input)
                "finance_calc", "finance" -> financeCalc(input, arg1, arg2)
                "chinese_num", "rmb_upper", "cn_amount" -> chineseNum(input, arg1)
                "id_card_check", "id_card", "cn_id" -> idCardCheck(input)
                "luhn_check", "luhn" -> luhnCheck(input)
                "color_convert", "color", "wcag" -> colorConvert(input, arg1.ifBlank { arg2 })
                "creator_score", "seo_score" -> creatorScore(input, arg1.ifBlank { arg2 })
                "list_ops", "help", "ops" -> listOps()

                else -> "✗ Unknown operation '$op'. Call execute(\"list_ops\", \"\") to inspect all supported capabilities."
            }
        }.getOrElse { e ->
            "✗ Error in '$op': ${e.message ?: e::class.simpleName}"
        }
    }

    // =========================================================================
    // Domain 1: Structured Data, SQL & Markdown Processing
    // =========================================================================

    fun jsonFormat(input: String): String {
        val elem = compactJson.parseToJsonElement(input.trim())
        return prettyJson.encodeToString(JsonElement.serializer(), elem)
    }

    fun jsonMinify(input: String): String {
        val elem = compactJson.parseToJsonElement(input.trim())
        return compactJson.encodeToString(JsonElement.serializer(), elem)
    }

    private sealed class PathStep {
        data class Key(val name: String) : PathStep()
        data class Index(val index: Int) : PathStep()
        data object Wildcard : PathStep()
    }

    fun queryJsonElement(root: JsonElement, path: String): JsonElement? {
        val trimmed = path.trim()
        if (trimmed.isEmpty() || trimmed == "." || trimmed == "$") return root
        val steps = parseJsonPath(trimmed)
        var current: List<JsonElement> = listOf(root)
        var projectedList = false

        for (step in steps) {
            if (current.isEmpty()) break
            val next = ArrayList<JsonElement>(current.size)
            when (step) {
                is PathStep.Key -> {
                    for (el in current) {
                        when {
                            el is JsonObject && step.name in el -> next.add(el[step.name]!!)
                            step.name == "length" && el is JsonArray -> next.add(JsonPrimitive(el.size))
                            step.name == "length" && el is JsonObject -> next.add(JsonPrimitive(el.size))
                            step.name == "length" && el is JsonPrimitive && el.isString -> next.add(JsonPrimitive(el.content.length))
                        }
                    }
                }
                is PathStep.Index -> {
                    for (el in current) {
                        if (el is JsonArray && el.isNotEmpty()) {
                            val idx = if (step.index < 0) el.size + step.index else step.index
                            if (idx in el.indices) next.add(el[idx])
                        }
                    }
                }
                PathStep.Wildcard -> {
                    projectedList = true
                    for (el in current) {
                        when (el) {
                            is JsonArray -> next.addAll(el)
                            is JsonObject -> next.addAll(el.values)
                            else -> Unit
                        }
                    }
                }
            }
            current = next
        }

        return if (projectedList) JsonArray(current) else current.firstOrNull()
    }

    fun jsonQuery(input: String, path: String): String {
        val root = compactJson.parseToJsonElement(input.trim())
        val result = queryJsonElement(root, path) ?: return "null"
        return when (result) {
            is JsonNull -> "null"
            is JsonPrimitive -> result.content
            else -> prettyJson.encodeToString(JsonElement.serializer(), result)
        }
    }

    private fun parseJsonPath(rawPath: String): List<PathStep> {
        var s = rawPath.trim()
        if (s.startsWith("$")) s = s.substring(1)
        if (s.startsWith(".")) s = s.substring(1)
        val steps = ArrayList<PathStep>()
        var i = 0
        while (i < s.length) {
            when (s[i]) {
                '.' -> i++
                '[' -> {
                    var j = i + 1
                    var inQuote: Char? = null
                    while (j < s.length) {
                        val c = s[j]
                        if (inQuote != null) {
                            if (c == '\\' && j + 1 < s.length) {
                                j += 2
                                continue
                            }
                            if (c == inQuote) inQuote = null
                        } else {
                            if (c == '\'' || c == '"') inQuote = c
                            else if (c == ']') break
                        }
                        j++
                    }
                    require(j < s.length && s[j] == ']') { "Unclosed '[' in path: $rawPath" }
                    val inner = s.substring(i + 1, j).trim()
                    when {
                        inner.isEmpty() || inner == "*" -> steps.add(PathStep.Wildcard)
                        (inner.startsWith("'") && inner.endsWith("'")) ||
                            (inner.startsWith("\"") && inner.endsWith("\"")) -> {
                            steps.add(PathStep.Key(inner.substring(1, inner.length - 1).replace("\\\"", "\"").replace("\\'", "'")))
                        }
                        else -> {
                            val idx = inner.toIntOrNull()
                                ?: throw IllegalArgumentException("Invalid array index '[$inner]' in path: $rawPath")
                            steps.add(PathStep.Index(idx))
                        }
                    }
                    i = j + 1
                }
                else -> {
                    var j = i
                    while (j < s.length && s[j] != '.' && s[j] != '[') j++
                    val token = s.substring(i, j).trim()
                    if (token == "*") steps.add(PathStep.Wildcard)
                    else if (token.isNotEmpty()) steps.add(PathStep.Key(token))
                    i = j
                }
            }
        }
        return steps
    }

    fun jsonFlatten(input: String): String {
        val root = compactJson.parseToJsonElement(input.trim())
        val out = LinkedHashMap<String, JsonElement>()
        fun walk(prefix: String, el: JsonElement) {
            when (el) {
                is JsonObject -> {
                    if (el.isEmpty() && prefix.isNotEmpty()) out[prefix] = el
                    for ((k, v) in el) {
                        val nextKey = if (prefix.isEmpty()) k else "$prefix.$k"
                        walk(nextKey, v)
                    }
                }
                is JsonArray -> {
                    if (el.isEmpty() && prefix.isNotEmpty()) out[prefix] = el
                    el.forEachIndexed { idx, v -> walk("$prefix[$idx]", v) }
                }
                else -> out[prefix.ifEmpty { "$" }] = el
            }
        }
        walk("", root)
        return prettyJson.encodeToString(JsonElement.serializer(), JsonObject(out))
    }

    fun jsonDiff(leftJson: String, rightJson: String): String {
        require(leftJson.isNotBlank() && rightJson.isNotBlank()) {
            "Both left JSON (input) and right JSON (arg1) are required"
        }
        val left = compactJson.parseToJsonElement(leftJson.trim())
        val right = compactJson.parseToJsonElement(rightJson.trim())
        val diffs = ArrayList<String>()

        fun walk(path: String, a: JsonElement?, b: JsonElement?) {
            val label = path.ifEmpty { "$" }
            if (a == b) return
            when {
                a == null -> diffs.add("+ $label: ${jsonScalarText(b)}")
                b == null -> diffs.add("- $label: ${jsonScalarText(a)}")
                a is JsonObject && b is JsonObject -> {
                    val keys = LinkedHashSet<String>().apply { addAll(a.keys); addAll(b.keys) }
                    for (k in keys) {
                        val nextPath = if (path.isEmpty()) k else "$path.$k"
                        walk(nextPath, a[k], b[k])
                    }
                }
                a is JsonArray && b is JsonArray -> {
                    val n = max(a.size, b.size)
                    for (i in 0 until n) {
                        walk("$label[$i]", a.getOrNull(i), b.getOrNull(i))
                    }
                }
                else -> diffs.add("~ $label: ${jsonScalarText(a)} -> ${jsonScalarText(b)}")
            }
        }

        walk("", left, right)
        if (diffs.isEmpty()) return "No structural differences (JSON payloads are equal)."
        val added = diffs.count { it.startsWith("+ ") }
        val removed = diffs.count { it.startsWith("- ") }
        val changed = diffs.count { it.startsWith("~ ") }
        return buildString {
            appendLine("JSON Diff: +$added added | -$removed removed | ~$changed changed")
            diffs.forEachIndexed { idx, line ->
                append(line)
                if (idx < diffs.lastIndex) appendLine()
            }
        }
    }

    fun jsonToCsv(input: String, delimiter: String = ","): String {
        val delim = delimiter.ifEmpty { "," }
        val elem = compactJson.parseToJsonElement(input.trim())
        val rows: List<JsonObject> = when (elem) {
            is JsonArray -> elem.mapIndexed { idx, item ->
                item as? JsonObject ?: throw IllegalArgumentException("Row $idx is not a JSON object")
            }
            is JsonObject -> listOf(elem)
            else -> throw IllegalArgumentException("Expected JSON array of objects or a JSON object")
        }
        if (rows.isEmpty()) return ""
        val headers = LinkedHashSet<String>()
        rows.forEach { headers.addAll(it.keys) }
        val cols = headers.toList()
        val sb = StringBuilder()
        sb.appendLine(cols.joinToString(delim) { escapeCsvCell(it, delim) })
        for (row in rows) {
            sb.appendLine(cols.joinToString(delim) { col ->
                escapeCsvCell(jsonScalarText(row[col]), delim)
            })
        }
        return sb.toString().trimEnd()
    }

    fun csvToMarkdown(input: String, customDelimiter: String = ""): String {
        val raw = input.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (raw.isEmpty()) return ""
        val delimChar = when {
            customDelimiter.isNotEmpty() -> customDelimiter[0]
            raw.lineSequence().first().let { it.count { c -> c == '\t' } > it.count { c -> c == ',' } } -> '\t'
            else -> ','
        }
        val rows = parseCsvRows(raw, delimChar)
        if (rows.isEmpty()) return ""
        val colCount = rows.maxOf { it.size }.coerceAtLeast(1)
        val header = rows.first()
        val body = rows.drop(1)
        return buildMarkdownTable(
            headers = List(colCount) { i -> header.getOrElse(i) { "" } },
            rows = body.map { r -> List(colCount) { i -> r.getOrElse(i) { "" } } },
        )
    }

    fun jsonToMarkdownTable(input: String): String {
        val elem = compactJson.parseToJsonElement(input.trim())
        return when (elem) {
            is JsonObject -> {
                val rows = elem.entries.map { (k, v) -> listOf(k, jsonScalarText(v)) }
                buildMarkdownTable(listOf("Key", "Value"), rows)
            }
            is JsonArray -> {
                if (elem.isEmpty()) return "(empty array)"
                if (elem.all { it is JsonObject }) {
                    val objs = elem.map { it as JsonObject }
                    val cols = LinkedHashSet<String>().apply { objs.forEach { addAll(it.keys) } }.toList()
                    val rows = objs.map { obj -> cols.map { c -> jsonScalarText(obj[c]) } }
                    buildMarkdownTable(cols, rows)
                } else {
                    val rows = elem.mapIndexed { idx, v -> listOf(idx.toString(), jsonScalarText(v)) }
                    buildMarkdownTable(listOf("Index", "Value"), rows)
                }
            }
            else -> jsonScalarText(elem)
        }
    }

    private enum class TableAlign { LEFT, CENTER, RIGHT }

    fun markdownTable(input: String, options: String = ""): String {
        val raw = input.replace("\r\n", "\n").replace('\r', '\n').trim()
        require(raw.isNotEmpty()) { "Table input must not be empty" }

        val optTrim = options.trim()
        val explicitDelim: Char? = when (optTrim) {
            ",", "|", ";", "\t" -> optTrim[0]
            "tab" -> '\t'
            "pipe" -> '|'
            "csv" -> ','
            else -> null
        }

        val nonEmptyLines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val firstLine = nonEmptyLines.first()
        val delimChar: Char = explicitDelim ?: when {
            firstLine.contains('|') -> '|'
            firstLine.count { it == '\t' } > firstLine.count { it == ',' } -> '\t'
            firstLine.count { it == ';' } > firstLine.count { it == ',' } && !firstLine.contains(',') -> ';'
            else -> ','
        }

        val sepRowRe = Regex("""^\|?\s*:?-{2,}:?\s*(?:\|\s*:?-{2,}:?\s*)*\|?$""")
        val parsedRows: List<List<String>> = if (delimChar == '|') {
            nonEmptyLines
                .filterNot { sepRowRe.matches(it) }
                .map { line ->
                    val stripped = line.removePrefix("|").removeSuffix("|")
                    splitPipeRow(stripped)
                }
                .filter { row -> row.any { it.isNotEmpty() } }
        } else {
            parseCsvRows(raw, delimChar)
        }
        require(parsedRows.isNotEmpty()) { "No tabular rows could be parsed from input" }

        val colCount = parsedRows.maxOf { it.size }.coerceAtLeast(1)
        val alignTokens = if (explicitDelim != null || optTrim.isEmpty()) {
            emptyList()
        } else {
            optTrim.lowercase(Locale.ROOT).split(Regex("""[\s,;]+""")).filter { it.isNotEmpty() }
        }
        val aligns = List(colCount) { idx ->
            val tok = alignTokens.getOrElse(idx) { if (alignTokens.size == 1) alignTokens[0] else "l" }
            when (tok) {
                "r", "right" -> TableAlign.RIGHT
                "c", "center", "centre" -> TableAlign.CENTER
                else -> TableAlign.LEFT
            }
        }

        fun escCell(s: String) = s.replace("|", "\\|").replace("\n", "<br>").trim()
        val normalized = parsedRows.map { row ->
            List(colCount) { c -> escCell(row.getOrElse(c) { "" }) }
        }
        val widths = IntArray(colCount) { 3 }
        for (row in normalized) {
            for (c in 0 until colCount) {
                val w = cellDisplayWidth(row[c])
                if (w > widths[c]) widths[c] = w
            }
        }

        fun padCell(text: String, width: Int, align: TableAlign): String {
            val pad = (width - cellDisplayWidth(text)).coerceAtLeast(0)
            return when (align) {
                TableAlign.LEFT -> text + " ".repeat(pad)
                TableAlign.RIGHT -> " ".repeat(pad) + text
                TableAlign.CENTER -> {
                    val left = pad / 2
                    " ".repeat(left) + text + " ".repeat(pad - left)
                }
            }
        }

        fun formatRow(cells: List<String>): String =
            "| " + cells.mapIndexed { idx, cell -> padCell(cell, widths[idx], aligns[idx]) }.joinToString(" | ") + " |"

        val sepLine = "| " + (0 until colCount).joinToString(" | ") { idx ->
            val w = widths[idx]
            when (aligns[idx]) {
                TableAlign.LEFT -> "-".repeat(w)
                TableAlign.RIGHT -> "-".repeat(w - 1) + ":"
                TableAlign.CENTER -> ":" + "-".repeat(w - 2) + ":"
            }
        } + " |"

        val header = normalized.first()
        val body = normalized.drop(1)
        return buildString {
            appendLine(formatRow(header))
            append(sepLine)
            for (row in body) {
                appendLine()
                append(formatRow(row))
            }
        }
    }

    private enum class SqlTokKind { WORD, NUMBER, STRING, QUOTED_IDENT, LINE_COMMENT, BLOCK_COMMENT, OP, PUNCT }
    private data class SqlTok(val kind: SqlTokKind, val text: String)

    private val SQL_KEYWORDS: Set<String> = setOf(
        "SELECT", "FROM", "WHERE", "JOIN", "INNER", "LEFT", "RIGHT", "FULL", "OUTER", "CROSS", "NATURAL",
        "ON", "USING", "GROUP", "ORDER", "BY", "HAVING", "LIMIT", "OFFSET", "FETCH", "NEXT", "ROWS", "ONLY",
        "UNION", "INTERSECT", "EXCEPT", "ALL", "DISTINCT", "AS", "AND", "OR", "NOT", "IN", "IS", "NULL",
        "TRUE", "FALSE", "LIKE", "ILIKE", "BETWEEN", "EXISTS", "ANY", "SOME", "CASE", "WHEN", "THEN", "ELSE",
        "END", "ASC", "DESC", "NULLS", "FIRST", "LAST", "WITH", "RECURSIVE", "INSERT", "INTO", "VALUES",
        "UPDATE", "SET", "DELETE", "MERGE", "REPLACE", "RETURNING", "CREATE", "ALTER", "DROP", "TRUNCATE",
        "TABLE", "VIEW", "INDEX", "DATABASE", "SCHEMA", "IF", "PRIMARY", "FOREIGN", "KEY", "REFERENCES",
        "UNIQUE", "CHECK", "DEFAULT", "CONSTRAINT", "AUTO_INCREMENT", "ADD", "COLUMN", "MODIFY", "PARTITION",
        "OVER", "WINDOW", "COUNT", "SUM", "AVG", "MIN", "MAX", "COALESCE", "CAST", "CONVERT", "EXPLAIN",
        "ANALYZE", "BEGIN", "COMMIT", "ROLLBACK", "TRANSACTION", "TOP", "FOR", "DUPLICATE", "DO", "NOTHING",
        "CONFLICT", "VARCHAR", "CHAR", "INT", "INTEGER", "BIGINT", "SMALLINT", "DECIMAL", "NUMERIC", "FLOAT",
        "DOUBLE", "BOOLEAN", "BOOL", "TEXT", "BLOB", "DATE", "TIME", "TIMESTAMP", "JSON", "JSONB", "UUID",
    )

    private val SQL_MAJOR_CLAUSES: Set<String> = setOf(
        "SELECT", "FROM", "WHERE", "JOIN", "LEFT JOIN", "RIGHT JOIN", "INNER JOIN", "OUTER JOIN",
        "CROSS JOIN", "FULL JOIN", "NATURAL JOIN", "LEFT OUTER JOIN", "RIGHT OUTER JOIN", "FULL OUTER JOIN",
        "GROUP BY", "ORDER BY", "HAVING", "LIMIT", "OFFSET", "UNION", "UNION ALL", "INTERSECT", "EXCEPT",
        "INSERT INTO", "VALUES", "UPDATE", "SET", "DELETE FROM", "RETURNING", "WITH", "CREATE TABLE",
        "ALTER TABLE", "DROP TABLE", "CREATE INDEX", "REPLACE INTO", "MERGE INTO",
    )

    private val SQL_INDENT_CLAUSES: Set<String> = setOf("AND", "OR", "ON", "WHEN", "ELSE", "END")

    private val SQL_SPACE_BEFORE_PAREN: Set<String> = setOf(
        "IN", "NOT IN", "EXISTS", "NOT EXISTS", "WHERE", "AND", "OR", "ON", "VALUES", "SET", "AS",
        "SELECT", "FROM", "HAVING", "WHEN", "THEN", "ELSE", "CASE", "NOT", "JOIN", "USING", "OVER",
    )

    fun sqlFormat(sql: String): String {
        val raw = sql.trim()
        require(raw.isNotEmpty()) { "SQL input must not be empty" }

        val rawTokens = tokenizeSql(raw)
        if (rawTokens.isEmpty()) return ""

        // Combine multi-word SQL clause tokens while preserving string literals & comments untouched
        val tokens = ArrayList<SqlTok>(rawTokens.size)
        var idx = 0
        while (idx < rawTokens.size) {
            val t0 = rawTokens[idx]
            if (t0.kind == SqlTokKind.WORD) {
                val u0 = t0.text.uppercase(Locale.ROOT)
                val u1 = rawTokens.getOrNull(idx + 1)?.takeIf { it.kind == SqlTokKind.WORD }?.text?.uppercase(Locale.ROOT)
                val u2 = rawTokens.getOrNull(idx + 2)?.takeIf { it.kind == SqlTokKind.WORD }?.text?.uppercase(Locale.ROOT)
                val tri = if (u1 != null && u2 != null) "$u0 $u1 $u2" else ""
                val bi = if (u1 != null) "$u0 $u1" else ""
                when {
                    tri in setOf("LEFT OUTER JOIN", "RIGHT OUTER JOIN", "FULL OUTER JOIN", "IS NOT NULL") -> {
                        tokens.add(SqlTok(SqlTokKind.WORD, tri))
                        idx += 3
                    }
                    bi in setOf(
                        "LEFT JOIN", "RIGHT JOIN", "INNER JOIN", "OUTER JOIN", "CROSS JOIN", "FULL JOIN",
                        "NATURAL JOIN", "GROUP BY", "ORDER BY", "PARTITION BY", "INSERT INTO", "DELETE FROM",
                        "UNION ALL", "CREATE TABLE", "ALTER TABLE", "DROP TABLE", "CREATE INDEX",
                        "REPLACE INTO", "MERGE INTO", "IS NULL", "NOT IN", "NOT LIKE", "NOT EXISTS",
                        "NOT BETWEEN", "PRIMARY KEY", "FOREIGN KEY", "IF EXISTS", "IF NOT",
                    ) -> {
                        tokens.add(SqlTok(SqlTokKind.WORD, bi))
                        idx += 2
                    }
                    else -> {
                        val normalizedWord = if (u0 in SQL_KEYWORDS) u0 else t0.text
                        tokens.add(SqlTok(SqlTokKind.WORD, normalizedWord))
                        idx++
                    }
                }
            } else {
                tokens.add(t0)
                idx++
            }
        }

        val sb = StringBuilder(raw.length + 64)
        var indent = 0
        var parenDepth = 0
        val subqueryStack = ArrayDeque<Boolean>()
        var selectParenDepth = -1
        var awaitingSelectFirst = false
        var inBetween = false
        var justSawTableTarget = false
        var unaryTight = false
        var atLineStart = true
        var prev: SqlTok? = null

        fun appendIndent(level: Int) {
            repeat(level.coerceAtLeast(0)) { sb.append("  ") }
        }

        fun newline(level: Int) {
            while (sb.isNotEmpty() && sb[sb.length - 1] == ' ') sb.setLength(sb.length - 1)
            if (sb.isNotEmpty() && sb[sb.length - 1] != '\n') sb.append('\n')
            appendIndent(level)
            atLineStart = true
        }

        for (i in tokens.indices) {
            val tok = tokens[i]
            val next = tokens.getOrNull(i + 1)
            val upper = if (tok.kind == SqlTokKind.WORD) tok.text.uppercase(Locale.ROOT) else ""

            when (tok.kind) {
                SqlTokKind.LINE_COMMENT -> {
                    if (!atLineStart) sb.append(' ')
                    sb.append(tok.text.trimEnd())
                    newline(indent)
                }
                SqlTokKind.BLOCK_COMMENT -> {
                    if (!atLineStart) sb.append(' ')
                    sb.append(tok.text)
                    atLineStart = false
                }
                SqlTokKind.PUNCT -> {
                    when (tok.text) {
                        "(" -> {
                            val isSubquery = next?.kind == SqlTokKind.WORD && next.text.equals("SELECT", ignoreCase = true)
                            val needSpace = !atLineStart && prev != null && (
                                prev.kind == SqlTokKind.OP ||
                                    (prev.kind == SqlTokKind.WORD && (prev.text.uppercase(Locale.ROOT) in SQL_SPACE_BEFORE_PAREN || justSawTableTarget)) ||
                                    prev.text == ","
                                )
                            if (needSpace) sb.append(' ')
                            sb.append('(')
                            parenDepth++
                            justSawTableTarget = false
                            if (isSubquery) {
                                subqueryStack.addLast(true)
                                indent++
                                newline(indent)
                            } else {
                                subqueryStack.addLast(false)
                                atLineStart = false
                            }
                        }
                        ")" -> {
                            parenDepth = (parenDepth - 1).coerceAtLeast(0)
                            val wasSubquery = if (subqueryStack.isNotEmpty()) subqueryStack.removeLast() else false
                            if (wasSubquery) {
                                indent = (indent - 1).coerceAtLeast(0)
                                if (selectParenDepth > parenDepth) selectParenDepth = -1
                                newline(indent)
                            }
                            sb.append(')')
                            atLineStart = false
                        }
                        "," -> {
                            sb.append(',')
                            if (selectParenDepth == parenDepth) {
                                newline(indent + 1)
                            } else {
                                atLineStart = false
                            }
                        }
                        "." -> {
                            sb.append('.')
                            atLineStart = false
                        }
                        ";" -> {
                            sb.append(';')
                            selectParenDepth = -1
                            awaitingSelectFirst = false
                            inBetween = false
                            justSawTableTarget = false
                            if (next != null) {
                                sb.append('\n')
                                newline(0)
                            }
                        }
                    }
                    unaryTight = false
                }
                SqlTokKind.OP -> {
                    val isUnarySign = (tok.text == "-" || tok.text == "+") && (
                        prev == null || prev.kind == SqlTokKind.OP || prev.text == "(" || prev.text == "," ||
                            (prev.kind == SqlTokKind.WORD && prev.text.uppercase(Locale.ROOT) in SQL_KEYWORDS)
                        )
                    val isStarInsideParens = tok.text == "*" && prev?.text == "(" && next?.text == ")"
                    if (awaitingSelectFirst) {
                        newline(indent + 1)
                        awaitingSelectFirst = false
                    }
                    if (isStarInsideParens) {
                        sb.append('*')
                        atLineStart = false
                    } else if (isUnarySign) {
                        if (!atLineStart && prev?.text != "(") sb.append(' ')
                        sb.append(tok.text)
                        unaryTight = true
                        atLineStart = false
                    } else {
                        if (!atLineStart && prev?.text != "(" && prev?.text != ".") sb.append(' ')
                        sb.append(tok.text)
                        atLineStart = false
                        unaryTight = false
                    }
                }
                else -> {
                    if (tok.kind == SqlTokKind.WORD && upper == "BETWEEN") {
                        inBetween = true
                    }
                    val isBetweenAnd = tok.kind == SqlTokKind.WORD && upper == "AND" && inBetween
                    if (isBetweenAnd) {
                        inBetween = false
                    }

                    val isMajorClause = tok.kind == SqlTokKind.WORD && upper in SQL_MAJOR_CLAUSES
                    val isIndentClause = tok.kind == SqlTokKind.WORD && upper in SQL_INDENT_CLAUSES && !isBetweenAnd

                    if (isMajorClause) {
                        if (sb.isNotEmpty() && !atLineStart) newline(indent)
                        sb.append(tok.text)
                        atLineStart = false
                        if (upper == "SELECT") {
                            selectParenDepth = parenDepth
                            awaitingSelectFirst = true
                        } else {
                            if (selectParenDepth == parenDepth) selectParenDepth = -1
                            awaitingSelectFirst = false
                        }
                        justSawTableTarget = upper in setOf("INSERT INTO", "CREATE TABLE", "REPLACE INTO")
                    } else if (isIndentClause) {
                        if (sb.isNotEmpty() && !atLineStart) newline(indent + 1)
                        sb.append(tok.text)
                        atLineStart = false
                        justSawTableTarget = false
                    } else {
                        if (awaitingSelectFirst && !(tok.kind == SqlTokKind.WORD && upper in setOf("DISTINCT", "ALL", "TOP"))) {
                            newline(indent + 1)
                            awaitingSelectFirst = false
                        } else if (!atLineStart && !unaryTight && prev?.text != "(" && prev?.text != ".") {
                            sb.append(' ')
                        }
                        sb.append(tok.text)
                        atLineStart = false
                        if (justSawTableTarget && tok.kind != SqlTokKind.WORD && tok.kind != SqlTokKind.QUOTED_IDENT) {
                            justSawTableTarget = false
                        }
                    }
                    unaryTight = false
                }
            }
            prev = tok
        }

        return sb.toString().lines().joinToString("\n") { it.trimEnd() }.trim()
    }

    private fun tokenizeSql(sql: String): List<SqlTok> {
        val out = ArrayList<SqlTok>()
        val n = sql.length
        var i = 0
        while (i < n) {
            val c = sql[i]
            when {
                c.isWhitespace() -> i++
                c == '-' && i + 1 < n && sql[i + 1] == '-' -> {
                    val start = i
                    while (i < n && sql[i] != '\n') i++
                    out.add(SqlTok(SqlTokKind.LINE_COMMENT, sql.substring(start, i)))
                }
                c == '/' && i + 1 < n && sql[i + 1] == '*' -> {
                    val start = i
                    i += 2
                    while (i + 1 < n && !(sql[i] == '*' && sql[i + 1] == '/')) i++
                    i = (i + 2).coerceAtMost(n)
                    out.add(SqlTok(SqlTokKind.BLOCK_COMMENT, sql.substring(start, i)))
                }
                c == '\'' || c == '"' -> {
                    val quote = c
                    val start = i++
                    while (i < n) {
                        if (sql[i] == '\\' && i + 1 < n) {
                            i += 2
                            continue
                        }
                        if (sql[i] == quote) {
                            if (i + 1 < n && sql[i + 1] == quote) {
                                i += 2
                                continue
                            }
                            i++
                            break
                        }
                        i++
                    }
                    out.add(SqlTok(SqlTokKind.STRING, sql.substring(start, i)))
                }
                c == '`' -> {
                    val start = i++
                    while (i < n) {
                        if (sql[i] == '`') {
                            if (i + 1 < n && sql[i + 1] == '`') { i += 2; continue }
                            i++
                            break
                        }
                        i++
                    }
                    out.add(SqlTok(SqlTokKind.QUOTED_IDENT, sql.substring(start, i)))
                }
                c == '[' -> {
                    val start = i++
                    while (i < n && sql[i] != ']') i++
                    if (i < n) i++
                    out.add(SqlTok(SqlTokKind.QUOTED_IDENT, sql.substring(start, i)))
                }
                c in listOf('(', ')', ',', ';', '.') -> {
                    out.add(SqlTok(SqlTokKind.PUNCT, c.toString()))
                    i++
                }
                c.isDigit() -> {
                    val start = i
                    while (i < n && (sql[i].isDigit() || (sql[i] == '.' && i + 1 < n && sql[i + 1].isDigit()))) i++
                    out.add(SqlTok(SqlTokKind.NUMBER, sql.substring(start, i)))
                }
                c.isLetter() || c == '_' || c.code >= 0x4E00 -> {
                    val start = i
                    while (i < n && (sql[i].isLetterOrDigit() || sql[i] == '_' || sql[i] == '$' || sql[i].code >= 0x4E00)) i++
                    out.add(SqlTok(SqlTokKind.WORD, sql.substring(start, i)))
                }
                else -> {
                    val two = if (i + 1 < n) sql.substring(i, i + 2) else ""
                    val three = if (i + 2 < n) sql.substring(i, i + 3) else ""
                    when {
                        three == "->>" -> { out.add(SqlTok(SqlTokKind.OP, three)); i += 3 }
                        two in setOf("<>", "!=", "<=", ">=", "||", "::", "->") -> {
                            out.add(SqlTok(SqlTokKind.OP, two)); i += 2
                        }
                        else -> { out.add(SqlTok(SqlTokKind.OP, c.toString())); i++ }
                    }
                }
            }
        }
        return out
    }

    fun htmlToMarkdown(html: String): String {
        if (html.isBlank()) return ""
        var s = html.replace("\r\n", "\n").replace('\r', '\n')
        s = HTML_COMMENT_RE.replace(s, "")
        s = HTML_STRIP_BLOCK_RE.replace(s, "")
        if (s.contains("<body", ignoreCase = true)) {
            s = HTML_HEAD_RE.replace(s, "")
        }

        // Preserve fenced code blocks via placeholders
        val codeBlocks = ArrayList<String>()
        s = HTML_PRE_CODE_RE.replace(s) { m ->
            val rawCode = htmlUnescape(HTML_ANY_TAG_RE.replace(m.groupValues[1], "")).trim('\n')
            val token = "SOLCODEBLOCK${codeBlocks.size}END"
            codeBlocks.add("\n\n```\n$rawCode\n```\n\n")
            token
        }

        // Convert HTML tables
        s = HTML_TABLE_RE.replace(s) { tm ->
            val rows = HTML_TR_RE.findAll(tm.groupValues[1]).map { tr ->
                HTML_CELL_RE.findAll(tr.groupValues[1]).map { td ->
                    cleanHtmlInline(td.groupValues[1])
                }.toList()
            }.filter { it.isNotEmpty() }.toList()
            if (rows.isEmpty()) "" else {
                val cols = rows.maxOf { it.size }
                val hdr = List(cols) { i -> rows.first().getOrElse(i) { "" } }
                val body = rows.drop(1).map { r -> List(cols) { i -> r.getOrElse(i) { "" } } }
                "\n\n" + buildMarkdownTable(hdr, body) + "\n\n"
            }
        }

        // Headings
        s = HTML_HEADING_RE.replace(s) { m ->
            val level = m.groupValues[1].toInt().coerceIn(1, 6)
            val text = cleanHtmlInline(m.groupValues[2])
            if (text.isEmpty()) "" else "\n\n${"#".repeat(level)} $text\n\n"
        }

        // Links & Images
        s = HTML_IMG_RE.replace(s) { m ->
            val tag = m.value
            val src = HTML_ATTR_SRC_RE.find(tag)?.groupValues?.get(1)?.trim().orEmpty()
            val alt = htmlUnescape(HTML_ATTR_ALT_RE.find(tag)?.groupValues?.get(1)?.trim().orEmpty())
            if (src.isEmpty() || src.startsWith("data:", ignoreCase = true)) alt else "![$alt]($src)"
        }
        s = HTML_LINK_RE.replace(s) { m ->
            val href = m.groupValues[1].trim()
            val label = cleanHtmlInline(m.groupValues[2])
            when {
                label.isEmpty() -> ""
                href.startsWith("javascript:", ignoreCase = true) || href == "#" -> label
                else -> "[$label]($href)"
            }
        }

        // Ordered & Unordered lists
        s = HTML_OL_RE.replace(s) { m ->
            var idx = 0
            val items = HTML_LI_RE.findAll(m.groupValues[1]).mapNotNull { li ->
                val text = cleanHtmlInline(li.groupValues[1])
                if (text.isEmpty()) null else "${++idx}. $text"
            }.toList()
            if (items.isEmpty()) "" else "\n\n" + items.joinToString("\n") + "\n\n"
        }
        s = HTML_UL_RE.replace(s) { m ->
            val items = HTML_LI_RE.findAll(m.groupValues[1]).mapNotNull { li ->
                val text = cleanHtmlInline(li.groupValues[1])
                if (text.isEmpty()) null else "- $text"
            }.toList()
            if (items.isEmpty()) "" else "\n\n" + items.joinToString("\n") + "\n\n"
        }
        s = HTML_LI_RE.replace(s) { li ->
            val text = cleanHtmlInline(li.groupValues[1])
            if (text.isEmpty()) "" else "\n- $text"
        }

        // Blockquotes
        s = HTML_BLOCKQUOTE_RE.replace(s) { m ->
            val inner = cleanHtmlInline(m.groupValues[1])
            if (inner.isEmpty()) "" else "\n\n" + inner.lines().joinToString("\n") { "> $it" } + "\n\n"
        }

        // Inline emphasis & code
        s = HTML_STRONG_RE.replace(s) { m ->
            val t = cleanHtmlInline(m.groupValues[1])
            if (t.isEmpty()) "" else "**$t**"
        }
        s = HTML_EM_RE.replace(s) { m ->
            val t = cleanHtmlInline(m.groupValues[1])
            if (t.isEmpty()) "" else "*$t*"
        }
        s = HTML_CODE_RE.replace(s) { m ->
            val t = htmlUnescape(HTML_ANY_TAG_RE.replace(m.groupValues[1], "")).trim()
            if (t.isEmpty()) "" else "`$t`"
        }
        s = HTML_DEL_RE.replace(s) { m ->
            val t = cleanHtmlInline(m.groupValues[1])
            if (t.isEmpty()) "" else "~~$t~~"
        }

        // Structural breaks & remaining tags
        s = HTML_HR_RE.replace(s, "\n\n---\n\n")
        s = HTML_BR_RE.replace(s, "\n")
        s = HTML_BLOCK_BREAK_RE.replace(s, "\n\n")
        s = HTML_ANY_TAG_RE.replace(s, "")
        s = htmlUnescape(s)

        // Normalize whitespace cleanly
        var normalized = s.lines()
            .map { line -> line.replace(Regex("""[ \t]+"""), " ").trim() }
            .joinToString("\n")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()

        codeBlocks.forEachIndexed { idx, block ->
            normalized = normalized.replace("SOLCODEBLOCK${idx}END", block.trim())
        }
        return normalized.replace(Regex("""\n{3,}"""), "\n\n").trim()
    }

    fun htmlEscape(input: String): String = buildString(input.length + 16) {
        for (c in input) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(c)
            }
        }
    }

    fun htmlUnescape(input: String): String = HTML_ENTITY_RE.replace(input) { m ->
        val hex = m.groupValues[1]
        val dec = m.groupValues[2]
        val named = m.groupValues[3]
        when {
            hex.isNotEmpty() -> hex.toIntOrNull(16)?.let { codePointToString(it) } ?: m.value
            dec.isNotEmpty() -> dec.toIntOrNull()?.let { codePointToString(it) } ?: m.value
            else -> when (named.lowercase(Locale.ROOT)) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                "nbsp" -> " "
                "mdash" -> "—"
                "ndash" -> "–"
                "hellip" -> "…"
                "copy" -> "©"
                "reg" -> "®"
                "trade" -> "™"
                "times" -> "×"
                "divide" -> "÷"
                "laquo" -> "«"
                "raquo" -> "»"
                else -> m.value
            }
        }
    }

    private const val MAX_DIFF_DP_CELLS = 4_000_000L

    private enum class DiffOpKind { EQUAL, DELETE, INSERT }
    private data class DiffEdit(val kind: DiffOpKind, val line: String, val oldLineNo: Int, val newLineNo: Int)

    fun textDiff(original: String, modified: String, contextLines: Int = 3): String {
        val ctx = contextLines.coerceIn(0, 10)
        val aAll = if (original.isEmpty()) emptyList() else original.replace("\r\n", "\n").split('\n')
        val bAll = if (modified.isEmpty()) emptyList() else modified.replace("\r\n", "\n").split('\n')
        if (aAll == bAll) return "No differences (identical, ${aAll.size} lines)"

        var prefix = 0
        while (prefix < aAll.size && prefix < bAll.size && aAll[prefix] == bAll[prefix]) prefix++
        var suffix = 0
        while (suffix < aAll.size - prefix && suffix < bAll.size - prefix &&
            aAll[aAll.size - 1 - suffix] == bAll[bAll.size - 1 - suffix]
        ) {
            suffix++
        }

        val aMid = aAll.subList(prefix, aAll.size - suffix)
        val bMid = bAll.subList(prefix, bAll.size - suffix)

        val edits = ArrayList<DiffEdit>(aAll.size + bAll.size)
        for (i in 0 until prefix) {
            edits.add(DiffEdit(DiffOpKind.EQUAL, aAll[i], i + 1, i + 1))
        }

        val m = aMid.size
        val n = bMid.size
        if (m == 0) {
            for (j in 0 until n) edits.add(DiffEdit(DiffOpKind.INSERT, bMid[j], prefix + 1, prefix + j + 1))
        } else if (n == 0) {
            for (i in 0 until m) edits.add(DiffEdit(DiffOpKind.DELETE, aMid[i], prefix + i + 1, prefix + 1))
        } else if ((m + 1L) * (n + 1L) <= MAX_DIFF_DP_CELLS) {
            val dp = Array(m + 1) { IntArray(n + 1) }
            for (i in m - 1 downTo 0) {
                for (j in n - 1 downTo 0) {
                    dp[i][j] = if (aMid[i] == bMid[j]) dp[i + 1][j + 1] + 1 else max(dp[i + 1][j], dp[i][j + 1])
                }
            }
            var i = 0
            var j = 0
            while (i < m || j < n) {
                when {
                    i < m && j < n && aMid[i] == bMid[j] -> {
                        edits.add(DiffEdit(DiffOpKind.EQUAL, aMid[i], prefix + i + 1, prefix + j + 1))
                        i++; j++
                    }
                    i < m && (j == n || dp[i + 1][j] >= dp[i][j + 1]) -> {
                        edits.add(DiffEdit(DiffOpKind.DELETE, aMid[i], prefix + i + 1, prefix + j + 1))
                        i++
                    }
                    else -> {
                        edits.add(DiffEdit(DiffOpKind.INSERT, bMid[j], prefix + i + 1, prefix + j + 1))
                        j++
                    }
                }
            }
        } else {
            for (i in 0 until m) edits.add(DiffEdit(DiffOpKind.DELETE, aMid[i], prefix + i + 1, prefix + 1))
            for (j in 0 until n) edits.add(DiffEdit(DiffOpKind.INSERT, bMid[j], prefix + m + 1, prefix + j + 1))
        }

        for (k in 0 until suffix) {
            val oldIdx = aAll.size - suffix + k
            val newIdx = bAll.size - suffix + k
            edits.add(DiffEdit(DiffOpKind.EQUAL, aAll[oldIdx], oldIdx + 1, newIdx + 1))
        }

        // Build unified diff hunks
        val changeIndices = edits.indices.filter { edits[it].kind != DiffOpKind.EQUAL }
        if (changeIndices.isEmpty()) return "No differences (identical, ${aAll.size} lines)"

        val hunkRanges = ArrayList<IntRange>()
        var hStart = (changeIndices.first() - ctx).coerceAtLeast(0)
        var hEnd = (changeIndices.first() + ctx).coerceAtMost(edits.lastIndex)
        for (idx in changeIndices.drop(1)) {
            val nextStart = (idx - ctx).coerceAtLeast(0)
            val nextEnd = (idx + ctx).coerceAtMost(edits.lastIndex)
            if (nextStart <= hEnd + 1) {
                hEnd = max(hEnd, nextEnd)
            } else {
                hunkRanges.add(hStart..hEnd)
                hStart = nextStart
                hEnd = nextEnd
            }
        }
        hunkRanges.add(hStart..hEnd)

        val added = edits.count { it.kind == DiffOpKind.INSERT }
        val removed = edits.count { it.kind == DiffOpKind.DELETE }

        return buildString {
            appendLine("--- original")
            appendLine("+++ modified")
            for (range in hunkRanges) {
                val slice = range.map { edits[it] }
                val oldCount = slice.count { it.kind != DiffOpKind.INSERT }
                val newCount = slice.count { it.kind != DiffOpKind.DELETE }
                val oldStart = slice.firstOrNull { it.kind != DiffOpKind.INSERT }?.oldLineNo ?: 0
                val newStart = slice.firstOrNull { it.kind != DiffOpKind.DELETE }?.newLineNo ?: 0
                appendLine("@@ -$oldStart,$oldCount +$newStart,$newCount @@")
                for (e in slice) {
                    val sym = when (e.kind) {
                        DiffOpKind.EQUAL -> ' '
                        DiffOpKind.DELETE -> '-'
                        DiffOpKind.INSERT -> '+'
                    }
                    append(sym).appendLine(e.line)
                }
            }
            append("# Summary: +$added / -$removed lines")
        }.trimEnd()
    }

    fun textStats(input: String): String {
        val totalChars = input.length
        val nonWsChars = input.count { !it.isWhitespace() }
        val cjkChars = input.count { isCjkChar(it) }
        val latinWords = WORD_RE.findAll(input).count()
        val linesList = if (input.isEmpty()) emptyList() else input.replace("\r\n", "\n").split('\n')
        val nonEmptyLines = linesList.count { it.isNotBlank() }
        val paragraphs = if (input.isBlank()) 0 else input.trim().split(Regex("""\n\s*\n+""")).count { it.isNotBlank() }
        val symbolChars = (nonWsChars - cjkChars - WORD_RE.findAll(input).sumOf { it.value.length }).coerceAtLeast(0)
        val estTokens = ceil(latinWords * 1.33 + cjkChars * 1.2 + symbolChars * 0.5).toInt()
        val readMinutes = (latinWords / 250.0) + (cjkChars / 400.0)
        val readSeconds = ceil(readMinutes * 60.0).toInt()
        val readLabel = if (readSeconds < 60) "${readSeconds}s" else "${readSeconds / 60}m ${readSeconds % 60}s"
        val utf8Bytes = input.toByteArray(Charsets.UTF_8).size

        return buildString {
            appendLine("Characters: $totalChars (no whitespace: $nonWsChars)")
            appendLine("CJK Characters: $cjkChars")
            appendLine("Latin/Numeric Words: $latinWords (total word-equiv: ${latinWords + cjkChars})")
            appendLine("Lines: ${linesList.size} (non-empty: $nonEmptyLines)")
            appendLine("Paragraphs: $paragraphs")
            appendLine("Estimated Tokens: ~$estTokens")
            appendLine("Estimated Reading Time: ~$readLabel")
            append("UTF-8 Size: $utf8Bytes bytes")
        }
    }

    fun textExtract(input: String, kind: String = "all"): String {
        val target = kind.trim().lowercase(Locale.ROOT).ifBlank { "all" }
        val sections = LinkedHashMap<String, List<String>>()

        fun addIf(key: String, label: String, extractor: () -> List<String>) {
            if (target == "all" || target == key || target == "${key}s") {
                val items = extractor().distinct()
                if (items.isNotEmpty() || target != "all") sections[label] = items
            }
        }

        addIf("url", "URLs") { URL_RE.findAll(input).map { it.value.trimEnd('.', ',', ';', ')', ']') }.toList() }
        addIf("email", "Emails") { EMAIL_RE.findAll(input).map { it.value }.toList() }
        addIf("phone", "Phones") { PHONE_RE.findAll(input).map { it.value.trim() }.toList() }
        addIf("date", "Dates") { DATE_RE.findAll(input).map { it.value }.toList() }
        addIf("hashtag", "Hashtags") { extractMarkdownLinksAndTags(input).second.map { "#$it" } }
        addIf("wikilink", "Wikilinks") { extractMarkdownLinksAndTags(input).first }
        addIf("ip", "IPv4 Addresses") { IPV4_RE.findAll(input).map { it.value }.toList() }
        addIf("number", "Numbers") { NUMBER_RE.findAll(input).map { it.value }.toList() }

        if (sections.isEmpty()) return "No matching entities found."
        return sections.entries.joinToString("\n\n") { (label, list) ->
            if (list.isEmpty()) "$label (0): (none)"
            else "$label (${list.size}):\n" + list.joinToString("\n") { "- $it" }
        }
    }

    fun textDedupSort(input: String, mode: String = "asc"): String {
        val opts = mode.trim().lowercase(Locale.ROOT)
        val keepEmpty = opts.contains("keep_empty")
        val ignoreCase = opts.contains("ignore_case") || opts.contains("ci")
        val wantFreq = opts.contains("freq") || opts.contains("count")
        val wantStats = opts.contains("stats")
        val lines = input.replace("\r\n", "\n").split('\n')
            .map { it.trim() }
            .filter { keepEmpty || it.isNotEmpty() }

        val counts = LinkedHashMap<String, Pair<String, Int>>()
        for (line in lines) {
            val key = if (ignoreCase) line.lowercase(Locale.ROOT) else line
            val prev = counts[key]
            if (prev == null) {
                counts[key] = line to 1
            } else {
                counts[key] = prev.first to (prev.second + 1)
            }
        }

        if (wantFreq) {
            val entries = counts.values.toList()
            val sortedEntries = when {
                opts.contains("keep_order") || opts.contains("nosort") -> entries
                opts.contains("freq_asc") -> entries.sortedWith(
                    compareBy<Pair<String, Int>> { it.second }.thenBy { it.first.lowercase(Locale.ROOT) },
                )
                else -> entries.sortedWith(
                    compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first.lowercase(Locale.ROOT) },
                )
            }
            val body = sortedEntries.joinToString("\n") { (text, cnt) -> "$text ($cnt)" }
            return if (wantStats) {
                val removed = (lines.size - entries.size).coerceAtLeast(0)
                "$body\n# Total: ${lines.size} lines | Unique: ${entries.size} | Duplicates removed: $removed"
            } else {
                body
            }
        }

        val deduped = counts.values.map { it.first }
        val result = when {
            opts.contains("keep_order") || opts.contains("nosort") -> deduped
            opts.contains("numeric") -> deduped.sortedBy { it.toDoubleOrNull() ?: Double.MAX_VALUE }
            opts.contains("length") -> deduped.sortedWith(compareBy<String> { it.length }.thenBy { it })
            opts.contains("desc") -> if (ignoreCase) {
                deduped.sortedWith(compareByDescending<String> { it.lowercase(Locale.ROOT) })
            } else {
                deduped.sortedDescending()
            }
            else -> if (ignoreCase) {
                deduped.sortedWith(compareBy<String> { it.lowercase(Locale.ROOT) })
            } else {
                deduped.sorted()
            }
        }
        val body = result.joinToString("\n")
        return if (wantStats) {
            val removed = (lines.size - deduped.size).coerceAtLeast(0)
            "$body\n# Total: ${lines.size} lines | Unique: ${deduped.size} | Duplicates removed: $removed"
        } else {
            body
        }
    }

    fun slugify(input: String, modeOrSep: String = ""): String {
        val raw = input.trim()
        if (raw.isEmpty()) return ""
        val mode = modeOrSep.trim().lowercase(Locale.ROOT)

        fun foldAccents(s: String): String {
            val nfkc = Normalizer.normalize(s, Normalizer.Form.NFKC)
            val nfd = Normalizer.normalize(nfkc, Normalizer.Form.NFD)
            return COMBINING_MARKS_RE.replace(nfd, "")
        }

        if (mode in setOf("filename", "file", "safe_filename")) {
            val folded = foldAccents(raw)
            val dotIdx = folded.lastIndexOf('.')
            val hasExt = dotIdx in 1 until (folded.length - 1) &&
                folded.substring(dotIdx + 1).matches(Regex("""^[A-Za-z0-9]{1,12}$"""))
            val rawBase = if (hasExt) folded.substring(0, dotIdx) else folded
            val ext = if (hasExt) folded.substring(dotIdx + 1).lowercase(Locale.ROOT) else ""

            var safeBase = rawBase.lowercase(Locale.ROOT)
                .replace(Regex("""[\\/:*?"<>|\u0000-\u001F]+"""), "-")
                .replace(Regex("""[^\u4e00-\u9fff\u3040-\u30ff\uac00-\ud7afa-z0-9._-]+"""), "-")
                .replace(Regex("""-{2,}"""), "-")
                .trim('-', '.', '_', ' ')
            if (safeBase.isEmpty()) safeBase = "untitled"
            if (safeBase.uppercase(Locale.ROOT) in WINDOWS_RESERVED_NAMES) {
                safeBase = "${safeBase}_file"
            }
            if (safeBase.length > 120) safeBase = safeBase.take(120).trimEnd('-', '.')
            return if (ext.isNotEmpty()) "$safeBase.$ext" else safeBase
        }

        val sep = when (mode) {
            "_", "underscore" -> "_"
            else -> "-"
        }
        val folded = foldAccents(raw).lowercase(Locale.ROOT)
        val cleaned = if (mode == "ascii") {
            folded.replace(Regex("""[^a-z0-9]+"""), sep)
        } else {
            folded.replace(Regex("""[^\u4e00-\u9fff\u3040-\u30ff\uac00-\ud7afa-z0-9]+"""), sep)
        }
        return cleaned.trim(sep[0])
    }

    fun caseConvert(input: String, targetStyle: String = ""): String {
        val tokens = splitIdentifierWords(input)
        val style = targetStyle.trim().lowercase(Locale.ROOT)

        fun toCamel(): String = tokens.mapIndexed { idx, w ->
            if (idx == 0) w.lowercase(Locale.ROOT)
            else w.lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }
        }.joinToString("")

        fun toPascal(): String = tokens.joinToString("") { w ->
            w.lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }
        }

        fun toSnake(): String = tokens.joinToString("_") { it.lowercase(Locale.ROOT) }
        fun toKebab(): String = tokens.joinToString("-") { it.lowercase(Locale.ROOT) }
        fun toConstant(): String = tokens.joinToString("_") { it.uppercase(Locale.ROOT) }
        fun toTitle(): String = tokens.joinToString(" ") { w ->
            w.lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }
        }
        fun toSlug(): String = slugify(input)

        return when (style) {
            "camel", "camelcase" -> toCamel()
            "pascal", "pascalcase" -> toPascal()
            "snake", "snake_case" -> toSnake()
            "kebab", "kebab-case", "param" -> toKebab()
            "constant", "screaming_snake", "upper_snake" -> toConstant()
            "title", "titlecase" -> toTitle()
            "upper", "uppercase" -> input.uppercase(Locale.ROOT)
            "lower", "lowercase" -> input.lowercase(Locale.ROOT)
            "dot", "dot.case" -> tokens.joinToString(".") { it.lowercase(Locale.ROOT) }
            "slug" -> toSlug()
            else -> buildString {
                appendLine("camelCase: ${toCamel()}")
                appendLine("PascalCase: ${toPascal()}")
                appendLine("snake_case: ${toSnake()}")
                appendLine("kebab-case: ${toKebab()}")
                appendLine("CONSTANT_CASE: ${toConstant()}")
                appendLine("Title Case: ${toTitle()}")
                appendLine("UPPER: ${input.uppercase(Locale.ROOT)}")
                appendLine("lower: ${input.lowercase(Locale.ROOT)}")
                append("slug: ${toSlug()}")
            }
        }
    }

    /**
     * Native Sol Next bidirectional `[[wikilink]]` and `#tag` extractor for Sol Knowledge Vault & Notes.
     * Strips code blocks, normalizes `[[Target#Heading|Alias]] -> Target`, and ignores hex colors (`#fff`, `#ff00aa`).
     *
     * @return `Pair(links, tags)` where both lists preserve encounter order and are deduplicated.
     */
    fun extractMarkdownLinksAndTags(raw: String): Pair<List<String>, List<String>> {
        if (raw.isBlank()) return emptyList<String>() to emptyList()
        val noCode = INLINE_CODE_RE.replace(FENCED_CODE_RE.replace(raw, " "), " ")

        val links = LinkedHashSet<String>()
        WIKILINK_RE.findAll(noCode).forEach { m ->
            val target = m.groupValues[1]
                .substringBefore('|')
                .substringBefore('#')
                .trim()
            if (target.isNotEmpty()) links.add(target)
        }

        // Remove wikilinks & URLs before scanning #tags so [[Doc#Heading]] and https://a.com#sec don't pollute tags
        val forTags = URL_RE.replace(WIKILINK_RE.replace(noCode, " "), " ")
        val tags = LinkedHashSet<String>()
        MD_TAG_RE.findAll(forTags).forEach { m ->
            val tag = m.groupValues[1].trimEnd('/', '-', '_')
            val isPureNum = tag.all { it.isDigit() }
            val isHexColor = HEX_COLOR_6_8_RE.matches(tag) ||
                (HEX_COLOR_3_RE.matches(tag) && (tag.any { it.isDigit() } || (tag[0].equals(tag[1], ignoreCase = true) && tag[1].equals(tag[2], ignoreCase = true))))
            if (tag.isNotEmpty() && !isPureNum && !isHexColor) {
                tags.add(tag)
            }
        }
        return links.toList() to tags.toList()
    }

    private fun formatMarkdownLinksAndTags(raw: String): String {
        val (links, tags) = extractMarkdownLinksAndTags(raw)
        return buildString {
            appendLine("Wikilinks (${links.size}): ${if (links.isEmpty()) "(none)" else links.joinToString(", ") { "[[$it]]" }}")
            append("Tags (${tags.size}): ${if (tags.isEmpty()) "(none)" else tags.joinToString(", ") { "#$it" }}")
        }
    }

    // =========================================================================
    // Domain 2: Cryptography, Encoding & Developer Utilities
    // =========================================================================

    fun base64Encode(input: String, urlSafe: Boolean = false): String {
        val bytes = input.toByteArray(Charsets.UTF_8)
        return if (urlSafe) {
            Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        } else {
            Base64.getEncoder().encodeToString(bytes)
        }
    }

    fun base64Decode(input: String): String {
        val cleaned = input.trim().replace(Regex("""\s+"""), "")
        val normalized = cleaned.replace('-', '+').replace('_', '/')
        val padded = when (normalized.length % 4) {
            2 -> "$normalized=="
            3 -> "$normalized="
            else -> normalized
        }
        return String(Base64.getDecoder().decode(padded), Charsets.UTF_8)
    }

    fun urlEncode(input: String, formStyle: Boolean = false): String {
        val encoded = URLEncoder.encode(input, "UTF-8")
        return if (formStyle) encoded else encoded.replace("+", "%20")
    }

    fun urlDecode(input: String): String = URLDecoder.decode(input, "UTF-8")

    fun urlParse(rawUrl: String): String {
        val clean = rawUrl.trim()
        require(clean.isNotEmpty()) { "URL input must not be empty" }
        val uri = URI(clean)
        val rawQuery = uri.rawQuery.orEmpty()
        val params = if (rawQuery.isEmpty()) {
            emptyList()
        } else {
            rawQuery.split('&').filter { it.isNotEmpty() }.map { pair ->
                val eq = pair.indexOf('=')
                if (eq >= 0) {
                    URLDecoder.decode(pair.substring(0, eq), "UTF-8") to
                        URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                } else {
                    URLDecoder.decode(pair, "UTF-8") to ""
                }
            }
        }
        return buildString {
            appendLine("Scheme:   ${uri.scheme ?: "(none)"}")
            appendLine("Host:     ${uri.host ?: "(none)"}")
            appendLine("Port:     ${if (uri.port >= 0) uri.port.toString() else "(default)"}")
            appendLine("Path:     ${uri.path?.ifEmpty { "/" } ?: "/"}")
            if (!uri.fragment.isNullOrEmpty()) appendLine("Fragment: #${uri.fragment}")
            if (params.isEmpty()) {
                append("Query Params: (none)")
            } else {
                appendLine("Query Params (${params.size}):")
                params.forEachIndexed { idx, (k, v) ->
                    append("  $k = $v")
                    if (idx < params.lastIndex) appendLine()
                }
            }
        }
    }

    fun hexEncode(input: String, uppercase: Boolean = false, separator: String = ""): String {
        val bytes = input.toByteArray(Charsets.UTF_8)
        val hex = bytes.joinToString(separator) { b ->
            val v = b.toInt() and 0xFF
            if (uppercase) String.format(Locale.US, "%02X", v) else String.format(Locale.US, "%02x", v)
        }
        return hex
    }

    fun hexDecode(input: String): String {
        val clean = input.trim()
            .replace("0x", "", ignoreCase = true)
            .replace(Regex("""[\s:\-,]+"""), "")
        require(clean.length % 2 == 0) { "Hex string must have an even number of characters" }
        val bytes = ByteArray(clean.length / 2)
        for (i in bytes.indices) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex byte at offset ${i * 2}" }
            bytes[i] = ((hi shl 4) or lo).toByte()
        }
        return String(bytes, Charsets.UTF_8)
    }

    fun hashHex(input: String, algorithm: String): String {
        val digest = MessageDigest.getInstance(algorithm).digest(input.toByteArray(Charsets.UTF_8))
        return bytesToHex(digest)
    }

    fun hmacSha256(message: String, secretKey: String, asBase64: Boolean = false): String {
        require(secretKey.isNotEmpty()) { "HMAC secret key (arg1) must not be empty" }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secretKey.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val raw = mac.doFinal(message.toByteArray(Charsets.UTF_8))
        return if (asBase64) Base64.getEncoder().encodeToString(raw) else bytesToHex(raw)
    }

    fun jwtDecode(rawToken: String): String {
        val token = rawToken.trim().removePrefix("Bearer ").removePrefix("bearer ").trim()
        val parts = token.split('.')
        require(parts.size == 2 || parts.size == 3) { "Invalid JWT format (expected 3 dot-separated segments)" }

        val headerStr = base64Decode(parts[0])
        val payloadStr = base64Decode(parts[1])
        val headerEl = compactJson.parseToJsonElement(headerStr)
        val payloadEl = compactJson.parseToJsonElement(payloadStr)

        val nowSec = Instant.now().epochSecond
        val statusLines = ArrayList<String>()
        if (payloadEl is JsonObject) {
            payloadEl["iss"]?.let { statusLines.add("Issuer (iss): ${(it as? JsonPrimitive)?.contentOrNull ?: it}") }
            payloadEl["sub"]?.let { statusLines.add("Subject (sub): ${(it as? JsonPrimitive)?.contentOrNull ?: it}") }
            (payloadEl["iat"] as? JsonPrimitive)?.longOrNull?.let { iat ->
                statusLines.add("Issued At (iat): ${Instant.ofEpochSecond(iat)}")
            }
            (payloadEl["nbf"] as? JsonPrimitive)?.longOrNull?.let { nbf ->
                val state = if (nowSec < nbf) "NOT YET VALID" else "ACTIVE"
                statusLines.add("Not Before (nbf): ${Instant.ofEpochSecond(nbf)} [$state]")
            }
            (payloadEl["exp"] as? JsonPrimitive)?.longOrNull?.let { exp ->
                val diff = exp - nowSec
                val status = if (diff < 0) "EXPIRED (${formatHumanDuration(-diff)} ago)" else "VALID (expires in ${formatHumanDuration(diff)})"
                statusLines.add("Expiration (exp): ${Instant.ofEpochSecond(exp)} — $status")
            } ?: statusLines.add("Expiration (exp): none")
        }

        val hasSig = parts.size == 3 && parts[2].isNotBlank()
        return buildString {
            appendLine("=== JWT Header ===")
            appendLine(prettyJson.encodeToString(JsonElement.serializer(), headerEl))
            appendLine("=== JWT Payload ===")
            appendLine(prettyJson.encodeToString(JsonElement.serializer(), payloadEl))
            appendLine("=== Claims & Status ===")
            statusLines.forEach { appendLine(it) }
            append("Signature: ${if (hasSig) "present (not verified offline)" else "unsigned"}")
        }
    }

    fun uuidGen(count: Int = 1): String {
        val n = count.coerceIn(1, 20)
        return (1..n).joinToString("\n") { UUID.randomUUID().toString() }
    }

    fun ulidGen(count: Int = 1): String {
        val n = count.coerceIn(1, 20)
        return (1..n).joinToString("\n") { generateSingleUlid() }
    }

    private fun generateSingleUlid(timestampMs: Long = System.currentTimeMillis()): String {
        val chars = CharArray(26)
        var ts = timestampMs
        for (i in 9 downTo 0) {
            chars[i] = ULID_ALPHABET[(ts and 0x1FL).toInt()]
            ts = ts ushr 5
        }
        val rand = ByteArray(10).also { rng.nextBytes(it) }
        var bitBuf = 0
        var bitsInBuf = 0
        var outIdx = 10
        for (b in rand) {
            bitBuf = (bitBuf shl 8) or (b.toInt() and 0xFF)
            bitsInBuf += 8
            while (bitsInBuf >= 5) {
                bitsInBuf -= 5
                chars[outIdx++] = ULID_ALPHABET[(bitBuf ushr bitsInBuf) and 0x1F]
            }
        }
        return String(chars)
    }

    private val PASSPHRASE_WORDS: List<String> = listOf(
        "acorn", "agate", "alder", "amber", "anchor", "anise", "anvil", "apex", "apple", "apron", "arbor", "arrow", "aspen", "atlas", "audio", "azure",
        "badge", "baker", "bamboo", "banjo", "barge", "basil", "basin", "beacon", "beech", "berry", "birch", "bison", "blade", "blaze", "bloom", "bluff",
        "board", "boulder", "branch", "brass", "breeze", "brick", "bridge", "brook", "brush", "cabin", "cable", "cactus", "cairn", "camel", "canal", "candle",
        "canyon", "caper", "carbon", "cargo", "carve", "cedar", "cello", "chalk", "charm", "chasm", "cherry", "chime", "cider", "citrus", "cliff", "cloak",
        "clock", "cloud", "clover", "cobalt", "cocoa", "comet", "compass", "copper", "coral", "cornet", "cotton", "crane", "crater", "creek", "crest", "crisp",
        "crown", "crystal", "cypress", "dagger", "daisy", "dawn", "delta", "desert", "diode", "dolphin", "domino", "drake", "drift", "drum", "dune", "eagle",
        "earth", "ebony", "echo", "eclipse", "elder", "elm", "ember", "emerald", "engine", "epoch", "equinox", "falcon", "fable", "fern", "ferry", "fiber",
        "field", "finch", "fjord", "flame", "flint", "flora", "flute", "focus", "forest", "forge", "fossil", "fox", "frame", "frost", "fungi", "fusion",
        "galaxy", "garden", "garnet", "geyser", "ginger", "glacier", "glade", "glider", "globe", "granite", "grape", "grove", "harbor", "harvest", "haven", "hazel",
        "hearth", "helium", "heron", "hickory", "horizon", "husk", "ibis", "icicle", "indigo", "inlet", "ion", "iris", "iron", "island", "ivory", "jade",
        "jasper", "juniper", "kayak", "kelp", "kernel", "kestrel", "kettle", "kinetic", "kiwi", "koala", "lagoon", "lantern", "larch", "laser", "lattice", "laurel",
        "lava", "lemon", "lemur", "lens", "lichen", "lilac", "linden", "linen", "lotus", "lunar", "lynx", "magnet", "magpie", "mango", "mantle", "maple",
        "marble", "marsh", "matrix", "meadow", "melon", "mercury", "mesa", "meteor", "mica", "millet", "mineral", "mint", "mirror", "mist", "mocha", "monarch",
        "monsoon", "moose", "mosaic", "moss", "nebula", "nectar", "needle", "neon", "nettle", "nexus", "nickel", "nimbus", "nomad", "north", "nova", "nutmeg",
        "oak", "oasis", "quartz", "ocean", "ochre", "octave", "olive", "omega", "onyx", "opal", "optic", "orbit", "orchid", "oriole", "osprey", "otter",
        "ozone", "paddle", "palm", "panda", "papaya", "parrot", "path", "pebble", "pelican", "pepper", "photon", "pine", "planet", "plaza", "plum", "polar",
    )

    private fun dispatchPasswordGen(input: String, arg1: String, arg2: String): String {
        val inLow = input.trim().lowercase(Locale.ROOT)
        val a1Low = arg1.trim().lowercase(Locale.ROOT)
        val phraseModes = setOf("passphrase", "passphrase_space", "words", "phrase")
        val modeSet = phraseModes + setOf("pin", "digits", "alnum", "nosymbols", "readable")
        return when {
            inLow in modeSet -> {
                val defaultCount = if (inLow in phraseModes) 5 else 16
                passwordGen(arg1.trim().toIntOrNull() ?: arg2.trim().toIntOrNull() ?: defaultCount, inLow)
            }
            a1Low in modeSet -> {
                val defaultCount = if (a1Low in phraseModes) 5 else 16
                passwordGen(input.trim().toIntOrNull() ?: arg2.trim().toIntOrNull() ?: defaultCount, a1Low)
            }
            else -> {
                val m = arg2.trim().lowercase(Locale.ROOT)
                val defaultCount = if (m in phraseModes) 5 else 16
                passwordGen(arg1.ifBlank { input }.trim().toIntOrNull() ?: defaultCount, m)
            }
        }
    }

    fun shannonEntropyBitsPerChar(text: String): Double {
        if (text.isEmpty()) return 0.0
        val freq = HashMap<Char, Int>()
        for (c in text) freq[c] = (freq[c] ?: 0) + 1
        val n = text.length.toDouble()
        var h = 0.0
        for (cnt in freq.values) {
            val p = cnt / n
            h -= p * (ln(p) / ln(2.0))
        }
        return h
    }

    fun passwordGen(length: Int = 16, mode: String = ""): String {
        val m = mode.trim().lowercase(Locale.ROOT)
        if (m in setOf("passphrase", "passphrase_space", "words", "phrase")) {
            val wordCount = length.coerceIn(3, 12)
            val sep = if (m == "passphrase_space") " " else "-"
            val chosen = List(wordCount) { PASSPHRASE_WORDS[rng.nextInt(PASSPHRASE_WORDS.size)] }
            val phrase = chosen.joinToString(sep)
            val poolEntropyBits = wordCount * (ln(PASSPHRASE_WORDS.size.toDouble()) / ln(2.0))
            val shannonPerChar = shannonEntropyBitsPerChar(phrase)
            val shannonTotal = shannonPerChar * phrase.length
            val rating = when {
                poolEntropyBits >= 64 -> "Very Strong"
                poolEntropyBits >= 48 -> "Strong"
                poolEntropyBits >= 40 -> "Good"
                poolEntropyBits >= 32 -> "Fair"
                else -> "Weak"
            }
            return buildString {
                appendLine("Passphrase: $phrase")
                append(
                    "Words: $wordCount | Dictionary: ${PASSPHRASE_WORDS.size} words | " +
                        "Entropy: ${formatNum(poolEntropyBits, 1)} bits ($rating) | " +
                        "Shannon: ${formatNum(shannonPerChar, 2)} bits/char (${formatNum(shannonTotal, 1)} bits)",
                )
            }
        }

        val len = length.coerceIn(6, 128)
        val lower = "abcdefghijkmnopqrstuvwxyz"
        val upper = "ABCDEFGHJKLMNPQRSTUVWXYZ"
        val digits = "23456789"
        val fullLower = "abcdefghijklmnopqrstuvwxyz"
        val fullUpper = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
        val fullDigits = "0123456789"
        val symbols = "!@#\$%^&*()-_=+[]{}?"

        val groups = when (m) {
            "pin", "digits" -> listOf(fullDigits)
            "alnum", "nosymbols" -> listOf(fullLower, fullUpper, fullDigits)
            "readable" -> listOf(lower, upper, digits)
            else -> listOf(fullLower, fullUpper, fullDigits, symbols)
        }
        val pool = groups.joinToString("")
        val chars = CharArray(len)
        var idx = 0
        for (g in groups) {
            if (idx < len) chars[idx++] = g[rng.nextInt(g.length)]
        }
        while (idx < len) {
            chars[idx++] = pool[rng.nextInt(pool.length)]
        }
        // Fisher-Yates shuffle with SecureRandom
        for (i in len - 1 downTo 1) {
            val j = rng.nextInt(i + 1)
            val tmp = chars[i]
            chars[i] = chars[j]
            chars[j] = tmp
        }
        val pwd = String(chars)
        val entropyBits = len * (ln(pool.length.toDouble()) / ln(2.0))
        val shannonPerChar = shannonEntropyBitsPerChar(pwd)
        val shannonTotal = shannonPerChar * len
        val rating = when {
            entropyBits >= 90 -> "Very Strong"
            entropyBits >= 65 -> "Strong"
            entropyBits >= 45 -> "Good"
            entropyBits >= 30 -> "Fair"
            else -> "Weak"
        }
        return buildString {
            appendLine("Password: $pwd")
            append(
                "Length: $len | Pool: ${pool.length} chars | " +
                    "Entropy: ${formatNum(entropyBits, 1)} bits ($rating) | " +
                    "Shannon: ${formatNum(shannonPerChar, 2)} bits/char (${formatNum(shannonTotal, 1)} bits)",
            )
        }
    }

    fun passwordStrength(password: String): String {
        val len = password.length
        if (len == 0) return "Score: 0/100 (Empty)\nAdvice: Enter a non-empty password."
        val hasLower = password.any { it in 'a'..'z' }
        val hasUpper = password.any { it in 'A'..'Z' }
        val hasDigit = password.any { it in '0'..'9' }
        val hasSymbol = password.any { !it.isLetterOrDigit() }
        val hasUnicode = password.any { it.code > 127 }
        var pool = 0
        if (hasLower) pool += 26
        if (hasUpper) pool += 26
        if (hasDigit) pool += 10
        if (hasSymbol) pool += 32
        if (hasUnicode) pool += 64
        pool = pool.coerceAtLeast(1)

        var entropy = len * (ln(pool.toDouble()) / ln(2.0))
        val penalties = ArrayList<String>()
        val lowerPwd = password.lowercase(Locale.ROOT)
        val common = listOf("password", "123456", "qwerty", "admin", "letmein", "welcome", "abc123", "iloveyou", "000000")
        if (common.any { lowerPwd.contains(it) }) {
            entropy *= 0.45
            penalties.add("Contains a common weak pattern")
        }
        if (Regex("""(.)\1{2,}""").containsMatchIn(password)) {
            entropy *= 0.8
            penalties.add("Has 3+ repeated consecutive characters")
        }
        val uniqueRatio = password.toSet().size.toDouble() / len
        if (len >= 6 && uniqueRatio < 0.5) {
            entropy *= 0.75
            penalties.add("Low character diversity")
        }

        val score = ((entropy / 96.0) * 100.0).roundToInt().coerceIn(0, 100)
        val rating = when {
            score >= 85 -> "Very Strong"
            score >= 65 -> "Strong"
            score >= 45 -> "Good"
            score >= 25 -> "Fair"
            else -> "Weak"
        }
        val advice = ArrayList<String>(penalties)
        if (len < 12) advice.add("Use at least 12–16 characters")
        if (!hasUpper || !hasLower) advice.add("Mix uppercase and lowercase letters")
        if (!hasDigit) advice.add("Add digits")
        if (!hasSymbol) advice.add("Add symbols (e.g. !@#\$%)")

        return buildString {
            appendLine("Score: $score/100 ($rating)")
            appendLine("Length: $len | Effective Entropy: ${formatNum(entropy, 1)} bits | Classes: ${listOfNotNull(
                "lower".takeIf { hasLower },
                "upper".takeIf { hasUpper },
                "digit".takeIf { hasDigit },
                "symbol".takeIf { hasSymbol },
                "unicode".takeIf { hasUnicode },
            ).joinToString(", ")}")
            append("Advice: ${if (advice.isEmpty()) "Great password hygiene!" else advice.joinToString("; ")}")
        }
    }

    private const val MAX_REGEX_PATTERN_LEN = 256
    private const val MAX_REGEX_INPUT_LEN = 32_768
    private const val MAX_REGEX_STEP_OPS = 250_000

    /** Rejects classic exponential nested-quantifier ReDoS shapes (e.g. `(a+)+`, `([a-z]*)*`, `(a|aa)+`) upfront. */
    private val NESTED_QUANTIFIER_REDOS_REGEX = Regex(
        """\((?:[^()\\]|\\.)*[+*](?:[^()\\]|\\.)*\)\s*(?:[+*]|\{\d+,\d*\})""",
    )

    private class RegexStepLimitExceededException : RuntimeException("catastrophic backtracking step limit exceeded")

    private class StepLimitedCharSequence(
        private val delegate: CharSequence,
        private val maxOps: Int,
        private val counter: IntArray = IntArray(1),
    ) : CharSequence {
        override val length: Int get() = delegate.length
        override fun get(index: Int): Char {
            if (++counter[0] > maxOps) throw RegexStepLimitExceededException()
            return delegate[index]
        }
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
            StepLimitedCharSequence(delegate.subSequence(startIndex, endIndex), maxOps, counter)
        override fun toString(): String = delegate.toString()
    }

    fun regexTest(text: String, pattern: String, flags: String = ""): String {
        val effectivePattern = pattern.ifBlank { flags }
        val effectiveFlags = if (pattern.isNotBlank()) flags else ""
        require(effectivePattern.isNotEmpty()) { "Regex pattern (arg1) must not be empty" }
        require(effectivePattern.length <= MAX_REGEX_PATTERN_LEN) {
            "Regex pattern too long (${effectivePattern.length} > $MAX_REGEX_PATTERN_LEN)"
        }
        require(text.length <= MAX_REGEX_INPUT_LEN) {
            "Regex input too long (${text.length} > $MAX_REGEX_INPUT_LEN)"
        }
        if (NESTED_QUANTIFIER_REDOS_REGEX.containsMatchIn(effectivePattern)) {
            return "✗ Error in 'regex_test': catastrophic backtracking pattern rejected by ReDoS guard (/$effectivePattern/)"
        }
        val opts = HashSet<RegexOption>()
        val f = effectiveFlags.lowercase(Locale.ROOT)
        if ('i' in f) opts.add(RegexOption.IGNORE_CASE)
        if ('m' in f) opts.add(RegexOption.MULTILINE)
        if ('s' in f) opts.add(RegexOption.DOT_MATCHES_ALL)
        val regex = Regex(effectivePattern, opts)
        val guardedText = StepLimitedCharSequence(text, MAX_REGEX_STEP_OPS)
        val matches = try {
            regex.findAll(guardedText).take(50).toList()
        } catch (_: RegexStepLimitExceededException) {
            return "✗ Error in 'regex_test': catastrophic backtracking detected (ReDoS guard aborted after $MAX_REGEX_STEP_OPS steps)"
        }
        if (matches.isEmpty()) return "Matches: 0 (no match for /$effectivePattern/$f)"

        return buildString {
            appendLine("Matches: ${matches.size} (pattern: /$effectivePattern/$f)")
            matches.forEachIndexed { idx, m ->
                append("#${idx + 1} [${m.range.first}..${m.range.last}] \"${m.value}\"")
                if (m.groupValues.size > 1) {
                    val groups = m.groupValues.drop(1).mapIndexed { gi, gv -> "\$${gi + 1}=\"$gv\"" }.joinToString(", ")
                    append(" | groups: $groups")
                }
                if (idx < matches.lastIndex) appendLine()
            }
        }
    }

    fun numberBaseConvert(input: String, fromBaseRaw: String = "", toBaseRaw: String = ""): String {
        val raw = input.trim()
        val (cleanNum, inferredBase) = when {
            raw.startsWith("0x", ignoreCase = true) -> raw.substring(2) to 16
            raw.startsWith("0b", ignoreCase = true) -> raw.substring(2) to 2
            raw.startsWith("0o", ignoreCase = true) -> raw.substring(2) to 8
            else -> raw to 10
        }
        val fromBase = fromBaseRaw.trim().toIntOrNull()?.coerceIn(2, 36) ?: inferredBase
        val value = cleanNum.replace("_", "").toLong(fromBase)
        val toBase = toBaseRaw.trim().toIntOrNull()?.coerceIn(2, 36)
        if (toBase != null) {
            return value.toString(toBase).uppercase(Locale.ROOT)
        }
        return buildString {
            appendLine("DEC (10): $value")
            appendLine("HEX (16): 0x${value.toString(16).uppercase(Locale.ROOT)}")
            appendLine("BIN (2):  0b${value.toString(2)}")
            append("OCT (8):  0o${value.toString(8)}")
        }
    }

    fun chmodCalc(input: String): String {
        val clean = input.trim()
        val mode = if (clean.matches(Regex("""^[0-7]{3,4}$"""))) {
            clean.takeLast(3).toInt(8)
        } else if (clean.matches(Regex("""^[r-][w-][x-][r-][w-][x-][r-][w-][x-]$"""))) {
            var bits = 0
            clean.forEachIndexed { i, c ->
                val expected = "rwx"[i % 3]
                if (c == expected) bits = bits or (1 shl (8 - i))
            }
            bits
        } else {
            throw IllegalArgumentException("Expected octal (e.g. 755) or symbolic (e.g. rwxr-xr-x)")
        }
        val u = (mode shr 6) and 7
        val g = (mode shr 3) and 7
        val o = mode and 7
        fun triad(v: Int) = buildString {
            append(if (v and 4 != 0) 'r' else '-')
            append(if (v and 2 != 0) 'w' else '-')
            append(if (v and 1 != 0) 'x' else '-')
        }
        val sym = "${triad(u)}${triad(g)}${triad(o)}"
        return "Octal: $u$g$o | Symbolic: $sym | Owner: ${triad(u)} | Group: ${triad(g)} | Others: ${triad(o)}"
    }

    private data class ParsedSemVer(
        val major: Long,
        val minor: Long,
        val patch: Long,
        val prerelease: List<String>,
        val build: String,
    ) : Comparable<ParsedSemVer> {
        override fun compareTo(other: ParsedSemVer): Int {
            if (major != other.major) return major.compareTo(other.major)
            if (minor != other.minor) return minor.compareTo(other.minor)
            if (patch != other.patch) return patch.compareTo(other.patch)
            if (prerelease.isEmpty() && other.prerelease.isEmpty()) return 0
            if (prerelease.isEmpty()) return 1 // stable > prerelease
            if (other.prerelease.isEmpty()) return -1
            val n = min(prerelease.size, other.prerelease.size)
            for (i in 0 until n) {
                val a = prerelease[i]
                val b = other.prerelease[i]
                if (a == b) continue
                val aNum = a.toLongOrNull()
                val bNum = b.toLongOrNull()
                return when {
                    aNum != null && bNum != null -> aNum.compareTo(bNum)
                    aNum != null -> -1 // numeric < non-numeric per SemVer 2.0.0
                    bNum != null -> 1
                    else -> a.compareTo(b)
                }
            }
            return prerelease.size.compareTo(other.prerelease.size)
        }

        fun canonical(): String = buildString {
            append("$major.$minor.$patch")
            if (prerelease.isNotEmpty()) append("-").append(prerelease.joinToString("."))
            if (build.isNotEmpty()) append("+").append(build)
        }
    }

    private fun parseSemVer(raw: String): ParsedSemVer {
        val clean = raw.trim().removePrefix("v").removePrefix("V")
        val m = Regex("""^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+([0-9A-Za-z.-]+))?$""").matchEntire(clean)
            ?: throw IllegalArgumentException("Invalid SemVer 2.0.0 string: '$raw'")
        val pre = m.groupValues[4].takeIf { it.isNotEmpty() }?.split('.') ?: emptyList()
        return ParsedSemVer(
            major = m.groupValues[1].toLong(),
            minor = m.groupValues[2].toLong(),
            patch = m.groupValues[3].toLong(),
            prerelease = pre,
            build = m.groupValues[5],
        )
    }

    fun semverCompare(v1Raw: String, v2Raw: String = ""): String {
        val v1 = parseSemVer(v1Raw)
        if (v2Raw.isBlank()) {
            return buildString {
                appendLine("SemVer: ${v1.canonical()} (${if (v1.prerelease.isEmpty()) "stable" else "pre-release"})")
                appendLine("Next Patch: ${v1.major}.${v1.minor}.${v1.patch + 1}")
                appendLine("Next Minor: ${v1.major}.${v1.minor + 1}.0")
                append("Next Major: ${v1.major + 1}.0.0")
            }
        }
        val v2 = parseSemVer(v2Raw)
        val cmp = v1.compareTo(v2)
        val sym = when {
            cmp < 0 -> "<"
            cmp > 0 -> ">"
            else -> "="
        }
        val relation = when {
            cmp < 0 -> "${v2.canonical()} is newer"
            cmp > 0 -> "${v1.canonical()} is newer"
            else -> "versions have equal precedence"
        }
        return "${v1.canonical()} $sym ${v2.canonical()} ($relation)"
    }

    // =========================================================================
    // Domain 3: Schedule, Timezone & Network Utilities
    // =========================================================================

    private val MONTH_ALIASES = mapOf(
        "JAN" to 1, "FEB" to 2, "MAR" to 3, "APR" to 4, "MAY" to 5, "JUN" to 6,
        "JUL" to 7, "AUG" to 8, "SEP" to 9, "OCT" to 10, "NOV" to 11, "DEC" to 12,
    )
    private val DOW_ALIASES = mapOf(
        "SUN" to 0, "MON" to 1, "TUE" to 2, "WED" to 3, "THU" to 4, "FRI" to 5, "SAT" to 6,
    )
    private val DOW_ZH = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")
    private val DOW_EN = arrayOf("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")

    fun cronExplain(expr: String, referenceTimeRaw: String = "", zoneRaw: String = ""): String {
        val raw = expr.trim()
        val expanded = when (raw.lowercase(Locale.ROOT)) {
            "@yearly", "@annually" -> "0 0 1 1 *"
            "@monthly" -> "0 0 1 * *"
            "@weekly" -> "0 0 * * 0"
            "@daily", "@midnight" -> "0 0 * * *"
            "@hourly" -> "0 * * * *"
            else -> raw
        }
        val parts = expanded.split(Regex("""\s+""")).filter { it.isNotEmpty() }
        require(parts.size == 5) { "Standard cron expression requires 5 fields (min hour dom mon dow), got ${parts.size}" }

        val minField = parts[0]
        val hourField = parts[1]
        val domField = parts[2]
        val monField = parts[3]
        val dowField = parts[4]

        val minutes = parseCronField(minField, 0, 59, emptyMap())
        val hours = parseCronField(hourField, 0, 23, emptyMap())
        val doms = parseCronField(domField, 1, 31, emptyMap())
        val months = parseCronField(monField, 1, 12, MONTH_ALIASES)
        val dows = parseCronField(dowField, 0, 7, DOW_ALIASES).map { if (it == 7) 0 else it }.toSortedSet()

        val zone = resolveZone(zoneRaw.ifBlank { "Asia/Shanghai" })
        val refZdt = if (referenceTimeRaw.isBlank()) {
            ZonedDateTime.now(zone)
        } else {
            parseToInstant(referenceTimeRaw, zone).atZone(zone)
        }

        val nextRuns = computeNextCronRuns(
            startFrom = refZdt,
            minutes = minutes,
            hours = hours,
            doms = doms,
            months = months,
            dows = dows,
            domWild = domField == "*",
            dowWild = dowField == "*",
            count = 5,
        )

        val (zhSummary, enSummary) = buildCronDescriptions(minField, hourField, domField, monField, dowField, minutes, hours, doms, months, dows)

        return buildString {
            appendLine("Cron: $expanded ($zone)")
            appendLine("中文说明: $zhSummary")
            appendLine("English: $enSummary")
            appendLine("Fields: min=$minField | hour=$hourField | dom=$domField | mon=$monField | dow=$dowField")
            appendLine("Next 5 Runs:")
            if (nextRuns.isEmpty()) {
                append("  (no upcoming run found within 8 years)")
            } else {
                nextRuns.forEachIndexed { idx, dt ->
                    append("  ${idx + 1}. ${dt.format(CRON_TIME_FMT)}")
                    if (idx < nextRuns.lastIndex) appendLine()
                }
            }
        }
    }

    private fun parseCronField(expr: String, minVal: Int, maxVal: Int, aliases: Map<String, Int>): Set<Int> {
        val out = sortedSetOf<Int>()
        for (segment in expr.split(',')) {
            val seg = segment.trim().uppercase(Locale.ROOT)
            require(seg.isNotEmpty()) { "Empty token in cron field '$expr'" }
            val stepSplit = seg.split('/')
            require(stepSplit.size <= 2) { "Invalid step syntax in '$seg'" }
            val rangePart = stepSplit[0]
            val step = if (stepSplit.size == 2) {
                val st = stepSplit[1].toIntOrNull() ?: throw IllegalArgumentException("Invalid step '${stepSplit[1]}'")
                require(st > 0) { "Cron step must be > 0" }
                st
            } else 1

            fun resolveAtom(tok: String): Int {
                val v = aliases[tok] ?: tok.toIntOrNull()
                    ?: throw IllegalArgumentException("Invalid cron value '$tok' in '$expr'")
                require(v in minVal..maxVal) { "Cron value $v out of range $minVal..$maxVal" }
                return v
            }

            when {
                rangePart == "*" -> {
                    var v = minVal
                    while (v <= maxVal) {
                        out.add(v); v += step
                    }
                }
                rangePart.contains('-') -> {
                    val bounds = rangePart.split('-')
                    require(bounds.size == 2) { "Invalid range '$rangePart'" }
                    val lo = resolveAtom(bounds[0])
                    val hi = resolveAtom(bounds[1])
                    require(lo <= hi) { "Range start $lo > end $hi in '$rangePart'" }
                    var v = lo
                    while (v <= hi) {
                        out.add(v); v += step
                    }
                }
                else -> {
                    val single = resolveAtom(rangePart)
                    if (stepSplit.size == 2) {
                        var v = single
                        while (v <= maxVal) {
                            out.add(v); v += step
                        }
                    } else {
                        out.add(single)
                    }
                }
            }
        }
        require(out.isNotEmpty()) { "Cron field '$expr' matched no values" }
        return out
    }

    private fun computeNextCronRuns(
        startFrom: ZonedDateTime,
        minutes: Set<Int>,
        hours: Set<Int>,
        doms: Set<Int>,
        months: Set<Int>,
        dows: Set<Int>,
        domWild: Boolean,
        dowWild: Boolean,
        count: Int,
    ): List<ZonedDateTime> {
        val results = ArrayList<ZonedDateTime>(count)
        var cur = startFrom.truncatedTo(ChronoUnit.MINUTES).plusMinutes(1)
        val deadline = startFrom.plusYears(8)
        var guard = 0

        while (results.size < count && !cur.isAfter(deadline) && guard++ < 500_000) {
            if (cur.monthValue !in months) {
                cur = cur.toLocalDate().plusMonths(1).withDayOfMonth(1).atStartOfDay(cur.zone)
                continue
            }
            val domOk = cur.dayOfMonth in doms
            val dowOk = (cur.dayOfWeek.value % 7) in dows
            val dayMatch = when {
                domWild && dowWild -> true
                domWild -> dowOk
                dowWild -> domOk
                else -> domOk || dowOk
            }
            if (!dayMatch) {
                cur = cur.toLocalDate().plusDays(1).atStartOfDay(cur.zone)
                continue
            }
            if (cur.hour !in hours) {
                cur = cur.truncatedTo(ChronoUnit.HOURS).plusHours(1)
                continue
            }
            if (cur.minute !in minutes) {
                cur = cur.plusMinutes(1)
                continue
            }
            results.add(cur)
            cur = cur.plusMinutes(1)
        }
        return results
    }

    private fun buildCronDescriptions(
        minF: String,
        hourF: String,
        domF: String,
        monF: String,
        dowF: String,
        minutes: Set<Int>,
        hours: Set<Int>,
        doms: Set<Int>,
        months: Set<Int>,
        dows: Set<Int>,
    ): Pair<String, String> {
        val timeZh: String
        val timeEn: String
        when {
            minF == "*" && hourF == "*" -> {
                timeZh = "每分钟"
                timeEn = "Every minute"
            }
            minF.startsWith("*/") && hourF == "*" -> {
                val st = minF.removePrefix("*/")
                timeZh = "每 $st 分钟"
                timeEn = "Every $st minutes"
            }
            hourF.startsWith("*/") && minutes.size == 1 -> {
                val st = hourF.removePrefix("*/")
                val m = minutes.first()
                timeZh = "每 $st 小时的第 ${String.format(Locale.US, "%02d", m)} 分"
                timeEn = "At minute $m past every $st hours"
            }
            minutes.size == 1 && hours.size == 1 -> {
                val hhmm = String.format(Locale.US, "%02d:%02d", hours.first(), minutes.first())
                timeZh = hhmm
                timeEn = "At $hhmm"
            }
            else -> {
                val hDescZh = if (hourF == "*") "每小时" else "${hours.joinToString(",")}点"
                val mDescZh = if (minF == "*") "每分" else "${minutes.joinToString(",")}分"
                timeZh = "$hDescZh $mDescZh"
                val hDescEn = if (hourF == "*") "every hour" else "hour ${hours.joinToString(",")}"
                val mDescEn = if (minF == "*") "every minute" else "minute ${minutes.joinToString(",")}"
                timeEn = "At $mDescEn of $hDescEn"
            }
        }

        val dayPartsZh = ArrayList<String>()
        val dayPartsEn = ArrayList<String>()
        if (monF != "*") {
            dayPartsZh.add("${months.joinToString(",")}月")
            dayPartsEn.add("in month ${months.joinToString(",")}")
        }
        if (domF != "*") {
            dayPartsZh.add("每月 ${doms.joinToString(",")} 日")
            dayPartsEn.add("on day ${doms.joinToString(",")} of the month")
        }
        if (dowF != "*") {
            val isWeekdays = dows == sortedSetOf(1, 2, 3, 4, 5)
            val isWeekend = dows == sortedSetOf(0, 6)
            if (isWeekdays) {
                dayPartsZh.add("每周一至周五")
                dayPartsEn.add("Monday through Friday")
            } else if (isWeekend) {
                dayPartsZh.add("每周末（周六、周日）")
                dayPartsEn.add("on weekends (Saturday and Sunday)")
            } else {
                dayPartsZh.add("每" + dows.joinToString("、") { DOW_ZH[it] })
                dayPartsEn.add("on " + dows.joinToString(", ") { DOW_EN[it] })
            }
        }

        val zh = if (dayPartsZh.isEmpty()) {
            if (minF == "*" || minF.startsWith("*/") || hourF == "*" || hourF.startsWith("*/")) "${timeZh}执行一次"
            else "每天 $timeZh 执行"
        } else {
            "${dayPartsZh.joinToString(" ")} $timeZh 执行"
        }
        val en = if (dayPartsEn.isEmpty()) {
            if (minF == "*" || minF.startsWith("*/") || hourF == "*" || hourF.startsWith("*/")) timeEn
            else "$timeEn every day"
        } else {
            "$timeEn, ${dayPartsEn.joinToString(", ")}"
        }
        return zh to en
    }

    fun timestampConvert(input: String, zoneRaw: String = ""): String {
        val defaultZone = if (zoneRaw.isBlank()) ZoneId.of("UTC") else resolveZone(zoneRaw)
        val instant = parseToInstant(input.ifBlank { "now" }, defaultZone)
        val shanghai = instant.atZone(ZoneId.of("Asia/Shanghai"))
        val utc = instant.atZone(ZoneId.of("UTC"))
        val ny = instant.atZone(ZoneId.of("America/New_York"))
        val deltaSec = Duration.between(instant, Instant.now()).seconds
        val rel = when {
            abs(deltaSec) < 2 -> "just now"
            deltaSec > 0 -> "${formatHumanDuration(deltaSec)} ago"
            else -> "in ${formatHumanDuration(-deltaSec)}"
        }
        return buildString {
            appendLine("Epoch (sec): ${instant.epochSecond}")
            appendLine("Epoch (ms):  ${instant.toEpochMilli()}")
            appendLine("ISO-8601:    $instant")
            appendLine("Asia/Shanghai:    ${shanghai.format(ISO_DISPLAY_FMT)}")
            appendLine("UTC:              ${utc.format(ISO_DISPLAY_FMT)}")
            appendLine("America/New_York: ${ny.format(ISO_DISPLAY_FMT)}")
            append("Relative: $rel")
        }
    }

    fun timezoneConvert(input: String, fromZoneRaw: String = "", toZoneRaw: String = ""): String {
        val fromZone = resolveZone(fromZoneRaw.ifBlank { "UTC" })
        val instant = parseToInstant(input.ifBlank { "now" }, fromZone)
        val sourceZdt = instant.atZone(fromZone)
        if (toZoneRaw.isBlank() || toZoneRaw.equals("all", ignoreCase = true)) {
            val zones = listOf("Asia/Shanghai", "UTC", "America/New_York", "America/Los_Angeles", "Europe/London", "Asia/Tokyo")
            return buildString {
                appendLine("Source ($fromZone): ${sourceZdt.format(ISO_DISPLAY_FMT)}")
                zones.forEachIndexed { idx, z ->
                    append("  $z: ${instant.atZone(ZoneId.of(z)).format(ISO_DISPLAY_FMT)}")
                    if (idx < zones.lastIndex) appendLine()
                }
            }
        }
        val targetZone = resolveZone(toZoneRaw)
        val targetZdt = instant.atZone(targetZone)
        return buildString {
            appendLine("From ($fromZone): ${sourceZdt.format(ISO_DISPLAY_FMT)}")
            append("To   ($targetZone): ${targetZdt.format(ISO_DISPLAY_FMT)}")
        }
    }

    fun cidrCalc(cidrInput: String, extraIpOrMask: String = ""): String {
        val trimmed = cidrInput.trim()
        val ipStr: String
        val prefix: Int
        if ('/' in trimmed) {
            val parts = trimmed.split('/')
            require(parts.size == 2) { "Invalid CIDR notation: $trimmed" }
            ipStr = parts[0].trim()
            prefix = parts[1].trim().toIntOrNull() ?: throw IllegalArgumentException("Invalid prefix length: ${parts[1]}")
            require(prefix in 0..32) { "CIDR prefix must be 0..32, got $prefix" }
        } else if (extraIpOrMask.contains('.')) {
            ipStr = trimmed
            val maskLong = parseIpv4(extraIpOrMask)
            val inv = maskLong.inv() and 0xFFFFFFFFL
            require((inv and (inv + 1L)) == 0L) { "Non-contiguous subnet mask: $extraIpOrMask" }
            prefix = java.lang.Long.bitCount(maskLong)
        } else {
            throw IllegalArgumentException("Expected IPv4 CIDR like 192.168.1.0/24")
        }

        val ipVal = parseIpv4(ipStr)
        val mask = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        val wildcard = mask.inv() and 0xFFFFFFFFL
        val network = ipVal and mask
        val broadcast = network or wildcard
        val totalIps = 1L shl (32 - prefix)
        val (firstHost, lastHost, usableHosts) = when (prefix) {
            32 -> Triple(network, network, 1L)
            31 -> Triple(network, broadcast, 2L)
            else -> Triple(network + 1L, broadcast - 1L, totalIps - 2L)
        }

        val scope = classifyIpv4(network)
        val containsCheck = if ('/' in trimmed && extraIpOrMask.isNotBlank() && extraIpOrMask.contains('.')) {
            val probe = parseIpv4(extraIpOrMask)
            val inside = (probe and mask) == network
            "\nContains $extraIpOrMask: ${if (inside) "YES (in subnet)" else "NO (outside subnet)"}"
        } else ""

        return buildString {
            appendLine("CIDR: ${formatIpv4(network)}/$prefix")
            appendLine("Network:   ${formatIpv4(network)}")
            appendLine("Broadcast: ${formatIpv4(broadcast)}")
            appendLine("Netmask:   ${formatIpv4(mask)}")
            appendLine("Wildcard:  ${formatIpv4(wildcard)}")
            appendLine("First Host: ${formatIpv4(firstHost)}")
            appendLine("Last Host:  ${formatIpv4(lastHost)}")
            appendLine("Total IPs: $totalIps | Usable Hosts: $usableHosts")
            append("Scope: $scope$containsCheck")
        }
    }

    private val HTTP_STATUS_MAP: Map<Int, Triple<String, String, String>> = mapOf(
        100 to Triple("Continue", "继续请求", "客户端可继续发送请求体"),
        101 to Triple("Switching Protocols", "切换协议", "常用于升级到 WebSocket"),
        103 to Triple("Early Hints", "提前提示", "预加载关键 CSS/JS 资源"),
        200 to Triple("OK", "请求成功", "标准成功响应"),
        201 to Triple("Created", "已创建", "POST 创建资源成功"),
        202 to Triple("Accepted", "已接收异步处理", "任务已入队但尚未执行完毕"),
        204 to Triple("No Content", "无响应内容", "常用于 DELETE 或无需返回体的更新"),
        206 to Triple("Partial Content", "部分内容", "断点续传或分段 Range 下载"),
        301 to Triple("Moved Permanently", "永久重定向", "SEO 权重转移，浏览器会强缓存"),
        302 to Triple("Found", "临时重定向", "临时跳转，不改变原 URL 收录"),
        304 to Triple("Not Modified", "未修改", "命中 ETag / If-Modified-Since 本地缓存"),
        307 to Triple("Temporary Redirect", "临时重定向（保持方法）", "保持原 POST/PUT 方法不变"),
        308 to Triple("Permanent Redirect", "永久重定向（保持方法）", "永久跳转且保持 HTTP 方法"),
        400 to Triple("Bad Request", "错误请求", "参数校验失败、JSON 语法错误或缺少必填字段"),
        401 to Triple("Unauthorized", "未认证", "缺少或无效的 Token / API Key，需先登录认证"),
        402 to Triple("Payment Required", "需付费 / 额度不足", "常见于 API 账单余额耗尽"),
        403 to Triple("Forbidden", "禁止访问", "已识别身份但无权限，或触发 WAF/地域拦截"),
        404 to Triple("Not Found", "资源不存在", "检查路由路径、ID 是否拼写错误"),
        405 to Triple("Method Not Allowed", "请求方法不允许", "如接口仅支持 POST 却发送了 GET"),
        408 to Triple("Request Timeout", "请求超时", "客户端发送过慢，服务端主动断开"),
        409 to Triple("Conflict", "状态冲突", "常见于唯一键重复、乐观锁版本冲突"),
        410 to Triple("Gone", "已永久移除", "资源曾存在但已下线"),
        413 to Triple("Content Too Large", "请求体过大", "上传文件或 JSON 超过网关限制"),
        415 to Triple("Unsupported Media Type", "不支持的媒体类型", "检查 Content-Type 请求头是否正确"),
        418 to Triple("I'm a Teapot", "我是茶壶", "RFC 2324 彩蛋状态码"),
        422 to Triple("Unprocessable Content", "语义校验失败", "JSON 格式正确但业务字段校验不通过"),
        429 to Triple("Too Many Requests", "触发限流", "超出 QPS/RPM 速率限制，请指数退避重试并检查 Retry-After"),
        451 to Triple("Unavailable For Legal Reasons", "因法律原因不可用", "内容受法律/版权合规限制"),
        500 to Triple("Internal Server Error", "服务器内部错误", "服务端未捕获异常，需排查服务端日志"),
        501 to Triple("Not Implemented", "未实现", "服务端不支持当前请求能力"),
        502 to Triple("Bad Gateway", "网关错误", "上游服务崩溃或返回非法响应"),
        503 to Triple("Service Unavailable", "服务暂不可用", "服务过载、维护中或冷启动，稍后重试"),
        504 to Triple("Gateway Timeout", "网关超时", "上游服务响应超时，需排查慢查询或调大超时"),
    )

    fun httpStatusExplain(query: String): String {
        val clean = query.trim()
        val code = clean.toIntOrNull()
        if (code != null) {
            val info = HTTP_STATUS_MAP[code]
            if (info != null) {
                val cat = when (code / 100) {
                    1 -> "1xx Informational"
                    2 -> "2xx Success"
                    3 -> "3xx Redirection"
                    4 -> "4xx Client Error"
                    5 -> "5xx Server Error"
                    else -> "Non-standard"
                }
                return "HTTP $code ${info.first} ($cat)\n中文: ${info.second}\n排查建议: ${info.third}"
            }
            return "HTTP $code: Unknown/non-standard status code."
        }
        val low = clean.lowercase(Locale.ROOT)
        val hits = HTTP_STATUS_MAP.entries.filter { (k, v) ->
            k.toString().contains(low) || v.first.lowercase(Locale.ROOT).contains(low) ||
                v.second.contains(clean) || v.third.contains(clean)
        }.take(8)
        if (hits.isEmpty()) return "No HTTP status codes matching '$query'."
        return hits.joinToString("\n") { (k, v) -> "HTTP $k ${v.first} — ${v.second}（${v.third}）" }
    }

    // =========================================================================
    // Domain 4: Units, Finance, Color/WCAG & Creator Tools
    // =========================================================================

    private enum class UnitFamily { LENGTH, MASS, TEMP, DATA, SPEED, AREA, TIME }
    private data class UnitSpec(val family: UnitFamily, val canonical: String, val toBase: Double)

    private val UNIT_TABLE: Map<String, UnitSpec> = mapOf(
        // Length (base: meter)
        "m" to UnitSpec(UnitFamily.LENGTH, "m", 1.0),
        "meter" to UnitSpec(UnitFamily.LENGTH, "m", 1.0),
        "meters" to UnitSpec(UnitFamily.LENGTH, "m", 1.0),
        "km" to UnitSpec(UnitFamily.LENGTH, "km", 1000.0),
        "cm" to UnitSpec(UnitFamily.LENGTH, "cm", 0.01),
        "mm" to UnitSpec(UnitFamily.LENGTH, "mm", 0.001),
        "um" to UnitSpec(UnitFamily.LENGTH, "µm", 1e-6),
        "µm" to UnitSpec(UnitFamily.LENGTH, "µm", 1e-6),
        "nm" to UnitSpec(UnitFamily.LENGTH, "nm", 1e-9),
        "mi" to UnitSpec(UnitFamily.LENGTH, "mi", 1609.344),
        "mile" to UnitSpec(UnitFamily.LENGTH, "mi", 1609.344),
        "miles" to UnitSpec(UnitFamily.LENGTH, "mi", 1609.344),
        "yd" to UnitSpec(UnitFamily.LENGTH, "yd", 0.9144),
        "ft" to UnitSpec(UnitFamily.LENGTH, "ft", 0.3048),
        "foot" to UnitSpec(UnitFamily.LENGTH, "ft", 0.3048),
        "feet" to UnitSpec(UnitFamily.LENGTH, "ft", 0.3048),
        "in" to UnitSpec(UnitFamily.LENGTH, "in", 0.0254),
        "inch" to UnitSpec(UnitFamily.LENGTH, "in", 0.0254),
        "inches" to UnitSpec(UnitFamily.LENGTH, "in", 0.0254),
        "nmi" to UnitSpec(UnitFamily.LENGTH, "nmi", 1852.0),

        // Mass (base: kilogram)
        "kg" to UnitSpec(UnitFamily.MASS, "kg", 1.0),
        "g" to UnitSpec(UnitFamily.MASS, "g", 0.001),
        "mg" to UnitSpec(UnitFamily.MASS, "mg", 1e-6),
        "t" to UnitSpec(UnitFamily.MASS, "t", 1000.0),
        "ton" to UnitSpec(UnitFamily.MASS, "t", 1000.0),
        "tonne" to UnitSpec(UnitFamily.MASS, "t", 1000.0),
        "lb" to UnitSpec(UnitFamily.MASS, "lb", 0.45359237),
        "lbs" to UnitSpec(UnitFamily.MASS, "lb", 0.45359237),
        "oz" to UnitSpec(UnitFamily.MASS, "oz", 0.028349523125),
        "jin" to UnitSpec(UnitFamily.MASS, "斤", 0.5),
        "斤" to UnitSpec(UnitFamily.MASS, "斤", 0.5),

        // Temperature (handled specially)
        "c" to UnitSpec(UnitFamily.TEMP, "°C", 1.0),
        "°c" to UnitSpec(UnitFamily.TEMP, "°C", 1.0),
        "℃" to UnitSpec(UnitFamily.TEMP, "°C", 1.0),
        "celsius" to UnitSpec(UnitFamily.TEMP, "°C", 1.0),
        "f" to UnitSpec(UnitFamily.TEMP, "°F", 1.0),
        "°f" to UnitSpec(UnitFamily.TEMP, "°F", 1.0),
        "℉" to UnitSpec(UnitFamily.TEMP, "°F", 1.0),
        "fahrenheit" to UnitSpec(UnitFamily.TEMP, "°F", 1.0),
        "k" to UnitSpec(UnitFamily.TEMP, "K", 1.0),
        "kelvin" to UnitSpec(UnitFamily.TEMP, "K", 1.0),

        // Data (base: byte; SI decimal 1000^n & IEC binary 1024^n)
        "bit" to UnitSpec(UnitFamily.DATA, "bit", 0.125),
        "b" to UnitSpec(UnitFamily.DATA, "B", 1.0),
        "byte" to UnitSpec(UnitFamily.DATA, "B", 1.0),
        "bytes" to UnitSpec(UnitFamily.DATA, "B", 1.0),
        "kb" to UnitSpec(UnitFamily.DATA, "KB", 1e3),
        "mb" to UnitSpec(UnitFamily.DATA, "MB", 1e6),
        "gb" to UnitSpec(UnitFamily.DATA, "GB", 1e9),
        "tb" to UnitSpec(UnitFamily.DATA, "TB", 1e12),
        "pb" to UnitSpec(UnitFamily.DATA, "PB", 1e15),
        "kib" to UnitSpec(UnitFamily.DATA, "KiB", 1024.0),
        "mib" to UnitSpec(UnitFamily.DATA, "MiB", 1024.0 * 1024.0),
        "gib" to UnitSpec(UnitFamily.DATA, "GiB", 1024.0 * 1024.0 * 1024.0),
        "tib" to UnitSpec(UnitFamily.DATA, "TiB", 1024.0.pow(4)),

        // Speed (base: m/s)
        "ms" to UnitSpec(UnitFamily.SPEED, "m/s", 1.0),
        "m/s" to UnitSpec(UnitFamily.SPEED, "m/s", 1.0),
        "kmh" to UnitSpec(UnitFamily.SPEED, "km/h", 1.0 / 3.6),
        "km/h" to UnitSpec(UnitFamily.SPEED, "km/h", 1.0 / 3.6),
        "kph" to UnitSpec(UnitFamily.SPEED, "km/h", 1.0 / 3.6),
        "mph" to UnitSpec(UnitFamily.SPEED, "mph", 0.44704),
        "knot" to UnitSpec(UnitFamily.SPEED, "kn", 1852.0 / 3600.0),
        "kn" to UnitSpec(UnitFamily.SPEED, "kn", 1852.0 / 3600.0),

        // Area (base: square meter)
        "sqm" to UnitSpec(UnitFamily.AREA, "m²", 1.0),
        "m2" to UnitSpec(UnitFamily.AREA, "m²", 1.0),
        "㎡" to UnitSpec(UnitFamily.AREA, "m²", 1.0),
        "sqkm" to UnitSpec(UnitFamily.AREA, "km²", 1e6),
        "km2" to UnitSpec(UnitFamily.AREA, "km²", 1e6),
        "sqft" to UnitSpec(UnitFamily.AREA, "ft²", 0.09290304),
        "ft2" to UnitSpec(UnitFamily.AREA, "ft²", 0.09290304),
        "ha" to UnitSpec(UnitFamily.AREA, "ha", 10_000.0),
        "hectare" to UnitSpec(UnitFamily.AREA, "ha", 10_000.0),
        "acre" to UnitSpec(UnitFamily.AREA, "acre", 4046.8564224),
        "acres" to UnitSpec(UnitFamily.AREA, "acre", 4046.8564224),
        "mu" to UnitSpec(UnitFamily.AREA, "亩", 2000.0 / 3.0),
        "亩" to UnitSpec(UnitFamily.AREA, "亩", 2000.0 / 3.0),

        // Time (base: second)
        "s" to UnitSpec(UnitFamily.TIME, "s", 1.0),
        "sec" to UnitSpec(UnitFamily.TIME, "s", 1.0),
        "min" to UnitSpec(UnitFamily.TIME, "min", 60.0),
        "h" to UnitSpec(UnitFamily.TIME, "h", 3600.0),
        "hr" to UnitSpec(UnitFamily.TIME, "h", 3600.0),
        "day" to UnitSpec(UnitFamily.TIME, "day", 86_400.0),
        "week" to UnitSpec(UnitFamily.TIME, "week", 604_800.0),
    )

    fun convertUnitValue(value: Double, fromUnit: String, toUnit: String): Pair<Double, Pair<String, String>> {
        val fromSpec = UNIT_TABLE[fromUnit.trim().lowercase(Locale.ROOT)]
            ?: throw IllegalArgumentException("Unsupported source unit '$fromUnit'")
        val toSpec = UNIT_TABLE[toUnit.trim().lowercase(Locale.ROOT)]
            ?: throw IllegalArgumentException("Unsupported target unit '$toUnit'")
        require(fromSpec.family == toSpec.family) {
            "Incompatible unit categories: ${fromSpec.canonical} (${fromSpec.family}) -> ${toSpec.canonical} (${toSpec.family})"
        }
        val result = if (fromSpec.family == UnitFamily.TEMP) {
            val c = when (fromSpec.canonical) {
                "°C" -> value
                "°F" -> (value - 32.0) * 5.0 / 9.0
                "K" -> value - 273.15
                else -> value
            }
            when (toSpec.canonical) {
                "°C" -> c
                "°F" -> c * 9.0 / 5.0 + 32.0
                "K" -> c + 273.15
                else -> c
            }
        } else {
            (value * fromSpec.toBase) / toSpec.toBase
        }
        return result to (fromSpec.canonical to toSpec.canonical)
    }

    fun unitConvert(input: String, fromUnit: String = "", toUnit: String = ""): String {
        val value: Double
        val from: String
        val to: String
        val valueWithUnit = Regex("""^\s*([+-]?\d+(?:\.\d+)?)\s*([A-Za-z\u4e00-\u9fa5°℃℉/%²³]+)\s*$""").matchEntire(input.trim())
        if (fromUnit.isNotBlank() && toUnit.isNotBlank()) {
            value = input.trim().toDoubleOrNull() ?: throw IllegalArgumentException("Invalid numeric value: '$input'")
            from = fromUnit
            to = toUnit
        } else if (valueWithUnit != null && (fromUnit.isNotBlank() || toUnit.isNotBlank())) {
            // Handles schema variant where `input = "100 km"` and target unit is passed in `arg1` or `arg2`.
            value = valueWithUnit.groupValues[1].toDouble()
            from = valueWithUnit.groupValues[2]
            to = toUnit.ifBlank { fromUnit }
        } else {
            val m = UNIT_INLINE_RE.matchEntire(input)
                ?: throw IllegalArgumentException("Provide (value, fromUnit, toUnit) or inline syntax like '100 c to f'")
            value = m.groupValues[1].toDouble()
            from = m.groupValues[2]
            to = m.groupValues[3]
        }
        val (converted, labels) = convertUnitValue(value, from, to)
        return "${formatNum(value)} ${labels.first} = ${formatNum(converted)} ${labels.second}"
    }

    fun byteSizeBreakdown(input: String): String {
        val bytes = input.trim().toDoubleOrNull() ?: throw IllegalArgumentException("Expected byte count number")
        return buildString {
            appendLine("Bytes: ${formatNum(bytes, 0)} B")
            appendLine("Decimal (SI):  ${formatNum(bytes / 1e3, 3)} KB | ${formatNum(bytes / 1e6, 3)} MB | ${formatNum(bytes / 1e9, 4)} GB")
            append("Binary (IEC):  ${formatNum(bytes / 1024.0, 3)} KiB | ${formatNum(bytes / (1024.0 * 1024.0), 3)} MiB | ${formatNum(bytes / 1024.0.pow(3), 4)} GiB")
        }
    }

    fun financeCalc(input: String, modeArg: String = "", extraArg: String = ""): String {
        val tokens = input.trim().split(Regex("""[\s,;，；]+""")).filter { it.isNotEmpty() }
        val inferredMode = when {
            modeArg.isNotBlank() -> modeArg.trim().lowercase(Locale.ROOT)
            tokens.firstOrNull()?.lowercase(Locale.ROOT) in setOf("compound", "mortgage", "pmt", "roi", "discount", "margin") ->
                tokens.first().lowercase(Locale.ROOT)
            else -> "compound"
        }
        val paramTokens = if (modeArg.isBlank() && tokens.firstOrNull()?.lowercase(Locale.ROOT) == inferredMode) {
            tokens.drop(1)
        } else {
            tokens
        }
        val kv = HashMap<String, String>()
        val positional = ArrayList<String>()
        for (tok in paramTokens) {
            val eq = tok.indexOf('=')
            if (eq > 0) kv[tok.substring(0, eq).lowercase(Locale.ROOT)] = tok.substring(eq + 1)
            else positional.add(tok)
        }
        if (extraArg.isNotBlank()) positional.add(extraArg.trim())

        fun num(key: String, pos: Int, default: Double? = null): Double {
            val raw = kv[key] ?: positional.getOrNull(pos)
                ?: return default ?: throw IllegalArgumentException("Missing parameter '$key' (arg #${pos + 1})")
            return raw.replace(",", "").removeSuffix("%").toDoubleOrNull()
                ?: throw IllegalArgumentException("Invalid number '$raw'")
        }

        fun rate(key: String, pos: Int): Double {
            val raw = (kv[key] ?: positional.getOrNull(pos)
                ?: throw IllegalArgumentException("Missing rate parameter '$key'")).trim()
            val v = raw.removeSuffix("%").toDoubleOrNull()
                ?: throw IllegalArgumentException("Invalid rate '$raw'")
            return if (raw.endsWith("%") || v >= 1.0) v / 100.0 else v
        }

        return when (inferredMode) {
            "compound" -> {
                val principal = num("principal", 0)
                val annualRate = rate("rate", 1)
                val years = num("years", 2)
                val n = num("n", 3, default = 1.0).coerceAtLeast(1.0)
                val finalAmt = principal * (1.0 + annualRate / n).pow(n * years)
                val interest = finalAmt - principal
                val apy = ((1.0 + annualRate / n).pow(n) - 1.0) * 100.0
                buildString {
                    appendLine("Mode: Compound Interest (n=${formatNum(n, 0)}/yr)")
                    appendLine("Principal: ${formatNum(principal, 2)} | Annual Rate: ${formatNum(annualRate * 100, 2)}% | Years: ${formatNum(years, 2)}")
                    appendLine("Final Amount: ${formatNum(finalAmt, 2)}")
                    append("Total Interest: ${formatNum(interest, 2)} | Effective APY: ${formatNum(apy, 2)}%")
                }
            }
            "mortgage", "pmt", "loan" -> {
                val loan = num("principal", 0)
                val annualRate = rate("rate", 1)
                val years = num("years", 2)
                val months = (years * 12.0).roundToInt().coerceAtLeast(1)
                val r = annualRate / 12.0
                val pmt = if (r == 0.0) {
                    loan / months
                } else {
                    val f = (1.0 + r).pow(months)
                    loan * r * f / (f - 1.0)
                }
                val totalPaid = pmt * months
                val totalInterest = totalPaid - loan
                val equalPrincipalMonth1 = (loan / months) + (loan * r)
                buildString {
                    appendLine("Mode: Mortgage / Loan PMT ($months months)")
                    appendLine("Loan: ${formatNum(loan, 2)} | Annual Rate: ${formatNum(annualRate * 100, 2)}% | Term: ${formatNum(years, 1)} yrs")
                    appendLine("Monthly Payment (等额本息 PMT): ${formatNum(pmt, 2)}")
                    appendLine("Total Payment: ${formatNum(totalPaid, 2)} | Total Interest: ${formatNum(totalInterest, 2)}")
                    append("Equal-Principal Month 1 (等额本金首月): ${formatNum(equalPrincipalMonth1, 2)}")
                }
            }
            "roi" -> {
                val cost = num("cost", 0)
                val finalVal = num("value", 1)
                require(cost != 0.0) { "Initial cost must not be 0" }
                val years = kv["years"]?.toDoubleOrNull() ?: positional.getOrNull(2)?.toDoubleOrNull()
                val profit = finalVal - cost
                val roiPct = (profit / cost) * 100.0
                val cagrLine = if (years != null && years > 0.0 && finalVal > 0.0 && cost > 0.0) {
                    val cagr = ((finalVal / cost).pow(1.0 / years) - 1.0) * 100.0
                    "\nAnnualized CAGR (${formatNum(years, 1)} yrs): ${formatNum(cagr, 2)}%"
                } else ""
                buildString {
                    appendLine("Mode: ROI")
                    appendLine("Initial Cost: ${formatNum(cost, 2)} | Final Value: ${formatNum(finalVal, 2)}")
                    append("Net Profit: ${formatNum(profit, 2)} | ROI: ${formatNum(roiPct, 2)}%$cagrLine")
                }
            }
            "discount" -> {
                val price = num("price", 0)
                val discRaw = (kv["discount"] ?: positional.getOrNull(1)
                    ?: throw IllegalArgumentException("Missing discount value")).trim()
                val finalPrice = when {
                    discRaw.contains("折") -> {
                        val fold = discRaw.replace("折", "").trim().toDouble()
                        val mult = if (fold >= 10.0) fold / 100.0 else fold / 10.0
                        price * mult
                    }
                    discRaw.endsWith("%") -> {
                        val pctOff = discRaw.removeSuffix("%").toDouble()
                        price * (1.0 - pctOff / 100.0)
                    }
                    else -> {
                        val v = discRaw.toDouble()
                        val pctOff = if (v in 0.0..1.0) v else v / 100.0
                        price * (1.0 - pctOff)
                    }
                }
                val saved = price - finalPrice
                val pctSaved = if (price == 0.0) 0.0 else (saved / price) * 100.0
                buildString {
                    appendLine("Mode: Discount")
                    appendLine("Original Price: ${formatNum(price, 2)} | Discount: $discRaw")
                    append("Final Price: ${formatNum(finalPrice, 2)} | Saved: ${formatNum(saved, 2)} (${formatNum(pctSaved, 1)}% off)")
                }
            }
            "margin" -> {
                val cost = num("cost", 0)
                val revenue = num("revenue", 1)
                require(revenue != 0.0) { "Revenue must not be 0" }
                val profit = revenue - cost
                val marginPct = (profit / revenue) * 100.0
                val markupPct = if (cost == 0.0) 0.0 else (profit / cost) * 100.0
                buildString {
                    appendLine("Mode: Gross Margin & Markup")
                    appendLine("Cost: ${formatNum(cost, 2)} | Revenue: ${formatNum(revenue, 2)}")
                    append("Gross Profit: ${formatNum(profit, 2)} | Margin: ${formatNum(marginPct, 2)}% | Markup: ${formatNum(markupPct, 2)}%")
                }
            }
            else -> throw IllegalArgumentException("Unsupported finance mode '$inferredMode' (use compound|mortgage|roi|discount|margin)")
        }
    }

    private val CN_UPPER_DIGITS = charArrayOf('零', '壹', '贰', '叁', '肆', '伍', '陆', '柒', '捌', '玖')
    private val CN_SMALL_UNITS = arrayOf("", "拾", "佰", "仟")
    private val CN_SECTION_UNITS = arrayOf("", "万", "亿", "兆")

    /**
     * Converts Arabic amounts (e.g. `12345.67`) into formal Chinese financial uppercase numerals
     * (`壹万贰仟叁佰肆拾伍元陆角柒分`) using exact `BigDecimal` arithmetic.
     */
    fun chineseNum(input: String, mode: String = ""): String {
        val cleaned = input.trim()
            .replace(",", "")
            .replace("_", "")
            .replace("¥", "")
            .replace("￥", "")
            .replace("\$", "")
            .replace(Regex("""^(?:RMB|CNY)\s*""", RegexOption.IGNORE_CASE), "")
            .trim()
        require(cleaned.isNotEmpty()) { "Amount input must not be empty" }
        val amount = runCatching { BigDecimal(cleaned) }.getOrNull()
            ?: throw IllegalArgumentException("Invalid numeric amount: '$input'")
        val negative = amount < BigDecimal.ZERO
        val absAmount = amount.abs()
        require(absAmount < BigDecimal("10000000000000000")) {
            "Amount out of supported range (must be < 10^16)"
        }

        val prefix = if (negative && absAmount.compareTo(BigDecimal.ZERO) > 0) "负" else ""
        if (mode.trim().equals("plain", ignoreCase = true)) {
            val intPart = absAmount.toBigInteger()
            val intStr = if (intPart == BigInteger.ZERO) "零" else convertChineseInteger(intPart)
            val frac = absAmount.subtract(BigDecimal(intPart)).stripTrailingZeros()
            return if (frac.compareTo(BigDecimal.ZERO) == 0) {
                "$prefix$intStr"
            } else {
                val fracDigits = frac.toPlainString().substringAfter('.').map { CN_UPPER_DIGITS[it - '0'] }.joinToString("")
                "$prefix${intStr}点$fracDigits"
            }
        }

        val rounded = absAmount.setScale(2, RoundingMode.HALF_UP)
        if (rounded.compareTo(BigDecimal.ZERO) == 0) return "零元整"

        val intPart = rounded.toBigInteger()
        val cents = rounded.subtract(BigDecimal(intPart)).movePointRight(2).intValueExact()
        val jiao = cents / 10
        val fen = cents % 10

        val sb = StringBuilder(prefix)
        if (intPart > BigInteger.ZERO) {
            sb.append(convertChineseInteger(intPart)).append('元')
            when {
                jiao == 0 && fen == 0 -> sb.append('整')
                jiao > 0 && fen == 0 -> sb.append(CN_UPPER_DIGITS[jiao]).append("角整")
                jiao == 0 && fen > 0 -> sb.append('零').append(CN_UPPER_DIGITS[fen]).append('分')
                else -> sb.append(CN_UPPER_DIGITS[jiao]).append('角').append(CN_UPPER_DIGITS[fen]).append('分')
            }
        } else {
            when {
                jiao > 0 && fen == 0 -> sb.append(CN_UPPER_DIGITS[jiao]).append("角整")
                jiao == 0 && fen > 0 -> sb.append(CN_UPPER_DIGITS[fen]).append('分')
                else -> sb.append(CN_UPPER_DIGITS[jiao]).append('角').append(CN_UPPER_DIGITS[fen]).append('分')
            }
        }
        return sb.toString()
    }

    private fun convertChineseInteger(value: BigInteger): String {
        if (value == BigInteger.ZERO) return "零"
        val groups = ArrayList<Int>(4)
        var rem = value
        val tenThousand = BigInteger.valueOf(10_000L)
        while (rem > BigInteger.ZERO) {
            val dr = rem.divideAndRemainder(tenThousand)
            groups.add(dr[1].toInt())
            rem = dr[0]
        }

        val sb = StringBuilder()
        var needZero = false
        var emittedAny = false
        for (secIdx in groups.lastIndex downTo 0) {
            val sec = groups[secIdx]
            if (sec == 0) {
                if (emittedAny) needZero = true
                continue
            }
            val digits = intArrayOf(sec / 1000, (sec / 100) % 10, (sec / 10) % 10, sec % 10)
            for (pos in 0..3) {
                val d = digits[pos]
                val unitIdx = 3 - pos
                if (d == 0) {
                    if (emittedAny) needZero = true
                } else {
                    if (needZero) {
                        sb.append('零')
                        needZero = false
                    }
                    sb.append(CN_UPPER_DIGITS[d]).append(CN_SMALL_UNITS[unitIdx])
                    emittedAny = true
                }
            }
            sb.append(CN_SECTION_UNITS[secIdx])
            needZero = false
        }
        return sb.toString()
    }

    private val CN_PROVINCE_CODES: Map<String, String> = mapOf(
        "11" to "北京市", "12" to "天津市", "13" to "河北省", "14" to "山西省", "15" to "内蒙古自治区",
        "21" to "辽宁省", "22" to "吉林省", "23" to "黑龙江省",
        "31" to "上海市", "32" to "江苏省", "33" to "浙江省", "34" to "安徽省", "35" to "福建省", "36" to "江西省", "37" to "山东省",
        "41" to "河南省", "42" to "湖北省", "43" to "湖南省", "44" to "广东省", "45" to "广西壮族自治区", "46" to "海南省",
        "50" to "重庆市", "51" to "四川省", "52" to "贵州省", "53" to "云南省", "54" to "西藏自治区",
        "61" to "陕西省", "62" to "甘肃省", "63" to "青海省", "64" to "宁夏回族自治区", "65" to "新疆维吾尔自治区",
        "71" to "台湾省", "81" to "香港特别行政区", "82" to "澳门特别行政区",
    )
    private val ID_CARD_WEIGHTS = intArrayOf(7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2)
    private val ID_CARD_CHECK_CHARS = charArrayOf('1', '0', 'X', '9', '8', '7', '6', '5', '4', '3', '2')

    /**
     * Validates an 18-digit Chinese Citizen ID Card according to GB 11643-1999 & ISO 7064:1983.MOD 11-2,
     * including province code (GB/T 2260), calendar birth date validity, gender bit, and checksum. Pure local math.
     */
    fun idCardCheck(input: String): String {
        val clean = input.trim().replace(Regex("""[\s-]+"""), "").uppercase(Locale.ROOT)
        if (clean.length == 17 && clean.all { it in '0'..'9' }) {
            var sum = 0
            for (i in 0 until 17) sum += (clean[i] - '0') * ID_CARD_WEIGHTS[i]
            val expected = ID_CARD_CHECK_CHARS[sum % 11]
            return "Status: INVALID (length is 17, expected 18 digits)\nComputed 18th Check Digit (ISO 7064 MOD 11-2): $expected"
        }
        if (clean.length != 18 || !Regex("""^\d{17}[\dX]$""").matches(clean)) {
            return "Status: INVALID (must be 18 characters: 17 digits + check digit 0-9 or X)"
        }

        val issues = ArrayList<String>()
        val provinceCode = clean.substring(0, 2)
        val areaCode = clean.substring(0, 6)
        val provinceName = CN_PROVINCE_CODES[provinceCode]
        if (provinceName == null) {
            issues.add("Unknown province code '$provinceCode'")
        }

        val year = clean.substring(6, 10).toInt()
        val month = clean.substring(10, 12).toInt()
        val day = clean.substring(12, 14).toInt()
        val today = LocalDate.now()
        val birthDate = runCatching { LocalDate.of(year, month, day) }.getOrNull()
        when {
            birthDate == null -> issues.add("Invalid calendar birth date ${clean.substring(6, 14)}")
            year < 1900 || birthDate.isAfter(today) -> issues.add("Birth date $birthDate out of valid range (1900..$today)")
        }

        var sum = 0
        for (i in 0 until 17) {
            sum += (clean[i] - '0') * ID_CARD_WEIGHTS[i]
        }
        val expectedCheck = ID_CARD_CHECK_CHARS[sum % 11]
        val actualCheck = clean[17]
        val checksumOk = actualCheck == expectedCheck
        if (!checksumOk) {
            issues.add("Checksum mismatch (expected '$expectedCheck', actual '$actualCheck')")
        }

        val genderDigit = clean[16] - '0'
        val gender = if (genderDigit % 2 == 1) "男 (Male)" else "女 (Female)"
        val masked = "${clean.substring(0, 6)}********${clean.substring(14)}"
        val valid = issues.isEmpty()

        return buildString {
            appendLine(if (valid) "Status: VALID (GB 11643-1999)" else "Status: INVALID (${issues.joinToString("; ")})")
            appendLine("Masked ID: $masked")
            appendLine("Province:  ${provinceName ?: "Unknown"} (code $provinceCode, area $areaCode)")
            if (birthDate != null) {
                val age = Period.between(birthDate, today).years.coerceAtLeast(0)
                appendLine("BirthDate: $birthDate (age ~$age)")
            } else {
                appendLine("BirthDate: INVALID (${clean.substring(6, 14)})")
            }
            appendLine("Gender:    $gender")
            append("Checksum:  Expected '$expectedCheck' | Actual '$actualCheck' | ${if (checksumOk) "PASS" else "FAIL"} (ISO 7064 MOD 11-2, offline)")
        }
    }

    /**
     * ISO/IEC 7812 Luhn mod-10 checksum validator for payment cards, IMEI, and account identifiers (offline).
     */
    fun luhnCheck(rawNumber: String): String {
        val digits = rawNumber.trim().replace(Regex("""[\s-]+"""), "")
        require(digits.length >= 2 && digits.all { it in '0'..'9' }) {
            "Expected numeric string (>= 2 digits)"
        }
        var sum = 0
        var dbl = false
        for (i in digits.lastIndex downTo 0) {
            var d = digits[i] - '0'
            if (dbl) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
            dbl = !dbl
        }
        val valid = (sum % 10) == 0
        val network = when {
            digits.length in 16..19 && digits.startsWith("62") -> "UnionPay (银联)"
            digits.length in listOf(13, 16, 19) && digits.startsWith("4") -> "Visa"
            digits.length == 16 && (digits.take(2).toInt() in 51..55 || digits.take(4).toInt() in 2221..2720) -> "Mastercard"
            digits.length == 15 && (digits.startsWith("34") || digits.startsWith("37")) -> "American Express"
            digits.length == 15 -> "15-digit Identifier / IMEI"
            else -> "Generic Luhn Identifier"
        }
        val masked = if (digits.length > 8) "${digits.take(4)}${"*".repeat(digits.length - 8)}${digits.takeLast(4)}" else digits
        return buildString {
            appendLine("Status: ${if (valid) "VALID (Luhn mod-10 PASS)" else "INVALID (Luhn mod-10 FAIL)"}")
            appendLine("Number: $masked (${digits.length} digits)")
            append("Detected Type: $network | Mod-10 Remainder: ${sum % 10}")
        }
    }

    data class RgbColor(val r: Int, val g: Int, val b: Int) {
        fun toHex(): String = String.format(Locale.US, "#%02X%02X%02X", r, g, b)

        fun relativeLuminance(): Double {
            fun lin(c: Int): Double {
                val s = c / 255.0
                return if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
            }
            return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)
        }

        fun toHsl(): Triple<Double, Double, Double> {
            val rf = r / 255.0
            val gf = g / 255.0
            val bf = b / 255.0
            val cMax = maxOf(rf, gf, bf)
            val cMin = minOf(rf, gf, bf)
            val d = cMax - cMin
            val l = (cMax + cMin) / 2.0
            val s = if (d == 0.0) 0.0 else d / (1.0 - abs(2.0 * l - 1.0))
            val h = when {
                d == 0.0 -> 0.0
                cMax == rf -> 60.0 * (((gf - bf) / d) % 6.0)
                cMax == gf -> 60.0 * (((bf - rf) / d) + 2.0)
                else -> 60.0 * (((rf - gf) / d) + 4.0)
            }.let { if (it < 0.0) it + 360.0 else it }
            return Triple(h, s * 100.0, l * 100.0)
        }
    }

    fun parseColor(raw: String): RgbColor {
        val s = raw.trim()
        val hexMatch = Regex("""^#?([0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$""").matchEntire(s)
        if (hexMatch != null) {
            val h = hexMatch.groupValues[1]
            return when (h.length) {
                3 -> RgbColor(
                    h.substring(0, 1).toInt(16) * 17,
                    h.substring(1, 2).toInt(16) * 17,
                    h.substring(2, 3).toInt(16) * 17,
                )
                else -> RgbColor(
                    h.substring(0, 2).toInt(16),
                    h.substring(2, 4).toInt(16),
                    h.substring(4, 6).toInt(16),
                )
            }
        }
        val rgbMatch = Regex("""^(?:rgba?\s*\()?\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})(?:\s*,\s*[\d.]+)?\s*\)?$""", RegexOption.IGNORE_CASE).matchEntire(s)
        if (rgbMatch != null) {
            val r = rgbMatch.groupValues[1].toInt()
            val g = rgbMatch.groupValues[2].toInt()
            val b = rgbMatch.groupValues[3].toInt()
            require(r in 0..255 && g in 0..255 && b in 0..255) { "RGB channels must be in 0..255" }
            return RgbColor(r, g, b)
        }
        val hslMatch = Regex("""^hsla?\s*\(\s*([-+]?\d+(?:\.\d+)?)\s*,\s*(\d+(?:\.\d+)?)%?\s*,\s*(\d+(?:\.\d+)?)%?(?:\s*,\s*[\d.]+)?\s*\)$""", RegexOption.IGNORE_CASE).matchEntire(s)
        if (hslMatch != null) {
            val h = ((hslMatch.groupValues[1].toDouble() % 360.0) + 360.0) % 360.0
            val sat = (hslMatch.groupValues[2].toDouble() / 100.0).coerceIn(0.0, 1.0)
            val lit = (hslMatch.groupValues[3].toDouble() / 100.0).coerceIn(0.0, 1.0)
            val c = (1.0 - abs(2.0 * lit - 1.0)) * sat
            val x = c * (1.0 - abs((h / 60.0) % 2.0 - 1.0))
            val m = lit - c / 2.0
            val (r1, g1, b1) = when {
                h < 60.0 -> Triple(c, x, 0.0)
                h < 120.0 -> Triple(x, c, 0.0)
                h < 180.0 -> Triple(0.0, c, x)
                h < 240.0 -> Triple(0.0, x, c)
                h < 300.0 -> Triple(x, 0.0, c)
                else -> Triple(c, 0.0, x)
            }
            return RgbColor(
                ((r1 + m) * 255.0).roundToInt().coerceIn(0, 255),
                ((g1 + m) * 255.0).roundToInt().coerceIn(0, 255),
                ((b1 + m) * 255.0).roundToInt().coerceIn(0, 255),
            )
        }
        throw IllegalArgumentException("Unsupported color format '$raw' (use #HEX, rgb(r,g,b), or hsl(h,s%,l%))")
    }

    fun wcagContrastRatio(colorA: String, colorB: String): Double {
        val l1 = parseColor(colorA).relativeLuminance()
        val l2 = parseColor(colorB).relativeLuminance()
        val hi = max(l1, l2)
        val lo = min(l1, l2)
        return (hi + 0.05) / (lo + 0.05)
    }

    fun colorConvert(input: String, compareAgainst: String = ""): String {
        val c = parseColor(input)
        val (h, s, l) = c.toHsl()
        val lum = c.relativeLuminance()
        return buildString {
            appendLine("HEX: ${c.toHex()}")
            appendLine("RGB: rgb(${c.r}, ${c.g}, ${c.b})")
            appendLine("HSL: hsl(${formatNum(h, 1)}, ${formatNum(s, 1)}%, ${formatNum(l, 1)}%)")
            append("Luminance (WCAG 2.1): ${formatNum(lum, 4)}")
            if (compareAgainst.isNotBlank()) {
                val bg = parseColor(compareAgainst)
                val ratio = wcagContrastRatio(c.toHex(), bg.toHex())
                val aaNormal = if (ratio >= 4.5) "PASS" else "FAIL"
                val aaLarge = if (ratio >= 3.0) "PASS" else "FAIL"
                val aaaNormal = if (ratio >= 7.0) "PASS" else "FAIL"
                val aaaLarge = if (ratio >= 4.5) "PASS" else "FAIL"
                appendLine()
                appendLine("WCAG 2.1 Contrast vs ${bg.toHex()}: ${formatNum(ratio, 2)}:1")
                append("AA Normal (>=4.5): $aaNormal | AA Large (>=3.0): $aaLarge | AAA Normal (>=7.0): $aaaNormal | AAA Large (>=4.5): $aaaLarge")
            } else {
                val vsWhite = wcagContrastRatio(c.toHex(), "#FFFFFF")
                val vsBlack = wcagContrastRatio(c.toHex(), "#000000")
                val bestFg = if (vsBlack >= vsWhite) "#000000" else "#FFFFFF"
                appendLine()
                append("Contrast vs White: ${formatNum(vsWhite, 2)}:1 | vs Black: ${formatNum(vsBlack, 2)}:1 | Recommended Text: $bestFg")
            }
        }
    }

    fun creatorScore(content: String, platformRaw: String = "general"): String {
        val text = content.trim()
        require(text.isNotEmpty()) { "Content must not be empty" }
        val platform = when (platformRaw.trim().lowercase(Locale.ROOT)) {
            "xhs", "xiaohongshu", "小红书" -> "Xiaohongshu"
            "douyin", "tiktok", "抖音" -> "Douyin"
            "youtube", "yt", "油管" -> "YouTube"
            "x", "twitter", "推特" -> "X"
            else -> "General"
        }

        val lines = text.lines().filter { it.isNotBlank() }
        val firstLine = lines.firstOrNull().orEmpty()
        val hookSample = firstLine.take(45)
        val len = text.length
        val tips = ArrayList<String>()

        // 1. Hook Strength (0..20)
        var hookScore = 6
        if (Regex("""\d+""").containsMatchIn(hookSample)) hookScore += 4
        if (Regex("""[?？!！]""").containsMatchIn(hookSample)) hookScore += 3
        if (Regex("""(为什么|居然|千万别|真相|秘诀|避坑|实测|亲测|血亏|后悔|神器|天花板|保姆级|3秒|干货|攻略|how|why|stop|secret|mistake|tested|best|\d+个|\d+步)""", RegexOption.IGNORE_CASE).containsMatchIn(hookSample)) {
            hookScore += 5
        }
        if (hookSample.length in 10..38) hookScore += 2
        hookScore = hookScore.coerceIn(0, 20)
        if (hookScore < 14) tips.add("强化开头钩子：在前 25 字内加入具体数字、反常识痛点或明确收益（如“实测 3 招…”）。")

        // 2. Readability & Structure (0..20)
        var readScore = 6
        if (lines.size >= 3) readScore += 5
        if (Regex("""(?m)^(?:\d+[.、)）]|[-*•✅🔥👉①②③])\s*""").containsMatchIn(text)) readScore += 5
        val maxLineLen = lines.maxOfOrNull { it.length } ?: 0
        if (maxLineLen <= 90) readScore += 4 else if (maxLineLen <= 160) readScore += 2
        readScore = readScore.coerceIn(0, 20)
        if (readScore < 14) tips.add("优化排版呼吸感：拆分长段落，使用分点清单或小标题降低阅读阻力。")

        // 3. Emoji & Hashtag Balance (0..20)
        val emojiCount = countEmojis(text)
        val tagsCount = extractMarkdownLinksAndTags(text).second.size
        var visualScore = 10
        when (platform) {
            "Xiaohongshu" -> {
                visualScore = 4 +
                    (if (emojiCount in 2..12) 8 else if (emojiCount == 1 || emojiCount in 13..20) 5 else 2) +
                    (if (tagsCount in 3..8) 8 else if (tagsCount in 1..2 || tagsCount in 9..12) 5 else 1)
                if (emojiCount < 2) tips.add("小红书建议点缀 3–6 个语义 Emoji 提升视觉停留。")
                if (tagsCount < 3) tips.add("补充 3–6 个精准 #话题标签（大词+长尾词组合）提升搜索推荐。")
            }
            "X" -> {
                visualScore = 8 +
                    (if (emojiCount <= 4) 6 else 2) +
                    (if (tagsCount in 0..3) 6 else 2)
                if (tagsCount > 3) tips.add("X/Twitter 话题标签不宜过多，建议控制在 1–2 个核心标签。")
            }
            else -> {
                visualScore = 8 +
                    (if (emojiCount in 1..8) 6 else if (emojiCount == 0) 4 else 2) +
                    (if (tagsCount in 1..6) 6 else if (tagsCount == 0) 4 else 2)
            }
        }
        visualScore = visualScore.coerceIn(0, 20)

        // 4. CTA & Engagement (0..20)
        var ctaScore = 4
        if (Regex("""(评论区|留言|点赞|收藏|转发|关注|点赞收藏|你怎么看|你觉得|欢迎讨论|扣1|领资料|comment|subscribe|like|share|bookmark|reply|thoughts)""", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            ctaScore += 11
        }
        if (text.takeLast(80).contains('?') || text.takeLast(80).contains('？')) ctaScore += 5
        ctaScore = ctaScore.coerceIn(0, 20)
        if (ctaScore < 14) tips.add("补充结尾互动 CTA：抛一个低门槛问题引导评论，或提醒“先收藏防走丢”。")

        // 5. Platform Length Fit (0..20)
        val (minIdeal, maxIdeal, rangeHint) = when (platform) {
            "Xiaohongshu" -> Triple(80, 900, "80–900 字")
            "Douyin" -> Triple(100, 600, "100–600 字（约 30–90 秒口播）")
            "YouTube" -> Triple(40, 2500, "标题 35–70 字符 / 脚本 300–2500 字")
            "X" -> Triple(50, 280, "50–280 字符")
            else -> Triple(60, 1200, "60–1200 字")
        }
        val lengthScore = when {
            len in minIdeal..maxIdeal -> 20
            len in (minIdeal / 2)..(maxIdeal * 3 / 2) -> 13
            else -> 6
        }
        if (lengthScore < 18) tips.add("篇幅适配（$platform）：当前 $len 字，建议调整至 $rangeHint 黄金区间。")

        val total = hookScore + readScore + visualScore + ctaScore + lengthScore
        val grade = when {
            total >= 88 -> "S (爆款潜质)"
            total >= 75 -> "A (优质可发)"
            total >= 60 -> "B (尚可，建议微调)"
            total >= 45 -> "C (偏平淡，需优化)"
            else -> "D (建议重写钩子与结构)"
        }
        if (tips.isEmpty()) tips.add("整体钩子、排版与互动引导非常扎实，可直接发布并准备评论区置顶互动！")

        return buildString {
            appendLine("Creator Score ($platform): $total/100 — $grade")
            appendLine("Breakdown: Hook $hookScore/20 | Structure $readScore/20 | Visual/Tags $visualScore/20 | CTA $ctaScore/20 | LengthFit $lengthScore/20")
            appendLine("Metrics: $len chars | ${lines.size} lines | $emojiCount emojis | $tagsCount hashtags")
            appendLine("Improvements:")
            tips.forEachIndexed { idx, tip ->
                append("  ${idx + 1}. $tip")
                if (idx < tips.lastIndex) appendLine()
            }
        }
    }

    fun listOps(): String = """
        |=== Sol Next Native Super Toolkit (54+ Zero-Dependency Ops) ===
        |[Structured Data, SQL & Markdown]
        |  json_format, json_minify, json_query (arg1=path e.g. items[*].price), json_flatten,
        |  json_diff (arg1=rightJson), json_to_csv, csv_to_markdown, json_to_markdown_table,
        |  markdown_table (arg1=align e.g. l,r,c), sql_format, html_to_markdown,
        |  html_escape, html_unescape, text_diff (arg1=modified), text_stats,
        |  text_extract (arg1=all|urls|emails|phones|dates|hashtags|numbers|ips),
        |  text_dedup_sort (arg1=asc|desc|freq|count|numeric|length|ignore_case|stats),
        |  case_convert (arg1=camel|snake|kebab|pascal|title|upper|lower|slug),
        |  slugify (arg1=url|filename|ascii|_), markdown_links_tags
        |[Cryptography, Encoding & Dev]
        |  base64_encode, base64_decode, url_encode, url_decode, url_parse, hex_encode, hex_decode,
        |  hash_sha256, hash_sha512, hash_sha1, hash_md5, hmac_sha256 (arg1=key),
        |  jwt_decode, uuid_gen, ulid_gen, password_gen (arg1=len|passphrase, arg2=mode),
        |  password_strength, regex_test (arg1=pattern, arg2=flags), number_base, chmod_calc,
        |  semver_compare (arg1=otherVersion)
        |[Schedule, Timezone & Network]
        |  cron_explain, timestamp_convert (arg1=optionalZone),
        |  timezone_convert (arg1=fromZone, arg2=toZone),
        |  cidr_calc (arg1=optionalIpOrMask), http_status
        |[Units, Finance, Compliance, Color & Creator]
        |  unit_convert (arg1=from, arg2=to), byte_size,
        |  finance_calc (arg1=compound|mortgage|roi|discount|margin),
        |  chinese_num (arg1=rmb|plain), id_card_check, luhn_check,
        |  color_convert (arg1=optionalContrastBg), creator_score (arg1=xiaohongshu|douyin|youtube|x)
    """.trimMargin()

    // =========================================================================
    // Internal Pure-JVM Helpers
    // =========================================================================

    private fun jsonScalarText(el: JsonElement?): String = when (el) {
        null, is JsonNull -> ""
        is JsonPrimitive -> el.content
        else -> compactJson.encodeToString(JsonElement.serializer(), el)
    }

    private fun escapeCsvCell(value: String, delim: String): String {
        val needsQuotes = value.contains(delim) || value.contains('"') || value.contains('\n') || value.contains('\r')
        return if (needsQuotes) "\"${value.replace("\"", "\"\"")}\"" else value
    }

    private fun parseCsvRows(raw: String, delim: Char): List<List<String>> {
        val rows = ArrayList<List<String>>()
        val currentRow = ArrayList<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < raw.length && raw[i + 1] == '"') {
                        cell.append('"')
                        i += 2
                        continue
                    } else {
                        inQuotes = false
                    }
                } else {
                    cell.append(c)
                }
            } else {
                when (c) {
                    '"' -> inQuotes = true
                    delim -> {
                        currentRow.add(cell.toString().trim())
                        cell.clear()
                    }
                    '\n' -> {
                        currentRow.add(cell.toString().trim())
                        cell.clear()
                        if (currentRow.any { it.isNotEmpty() }) rows.add(currentRow.toList())
                        currentRow.clear()
                    }
                    else -> cell.append(c)
                }
            }
            i++
        }
        if (cell.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(cell.toString().trim())
            if (currentRow.any { it.isNotEmpty() }) rows.add(currentRow.toList())
        }
        return rows
    }

    private fun buildMarkdownTable(headers: List<String>, rows: List<List<String>>): String {
        fun esc(s: String) = s.replace("|", "\\|").replace("\n", "<br>").trim()
        return buildString {
            appendLine("| " + headers.joinToString(" | ") { esc(it) } + " |")
            appendLine("| " + headers.joinToString(" | ") { "---" } + " |")
            rows.forEachIndexed { idx, row ->
                append("| " + row.joinToString(" | ") { esc(it) } + " |")
                if (idx < rows.lastIndex) appendLine()
            }
        }
    }

    private fun splitPipeRow(line: String): List<String> {
        val cells = ArrayList<String>()
        val cur = StringBuilder()
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (c == '\\' && i + 1 < line.length && line[i + 1] == '|') {
                cur.append('|')
                i += 2
                continue
            }
            if (c == '|') {
                cells.add(cur.toString().trim())
                cur.clear()
            } else {
                cur.append(c)
            }
            i++
        }
        cells.add(cur.toString().trim())
        return cells
    }

    private fun cellDisplayWidth(text: String): Int {
        var w = 0
        for (c in text) {
            val code = c.code
            w += if (
                code in 0x3000..0x303F ||
                code in 0x3040..0x30FF ||
                code in 0x3400..0x4DBF ||
                code in 0x4E00..0x9FFF ||
                code in 0xAC00..0xD7AF ||
                code in 0xFF00..0xFF60 ||
                code in 0xFFE0..0xFFE6
            ) 2 else 1
        }
        return w
    }

    private fun cleanHtmlInline(raw: String): String {
        var s = HTML_STRONG_RE.replace(raw) { "**${HTML_ANY_TAG_RE.replace(it.groupValues[1], "").trim()}**" }
        s = HTML_EM_RE.replace(s) { "*${HTML_ANY_TAG_RE.replace(it.groupValues[1], "").trim()}*" }
        s = HTML_CODE_RE.replace(s) { "`${HTML_ANY_TAG_RE.replace(it.groupValues[1], "").trim()}`" }
        s = HTML_LINK_RE.replace(s) { m ->
            val href = m.groupValues[1].trim()
            val lbl = HTML_ANY_TAG_RE.replace(m.groupValues[2], "").trim()
            if (lbl.isEmpty() || href.startsWith("javascript:", ignoreCase = true)) lbl else "[$lbl]($href)"
        }
        s = HTML_ANY_TAG_RE.replace(s, "")
        return htmlUnescape(s).replace(Regex("""\s+"""), " ").trim()
    }

    private fun codePointToString(cp: Int): String =
        if (Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else ""

    private fun splitIdentifierWords(input: String): List<String> {
        val cleaned = input.trim()
            .replace(Regex("""([A-Z]+)([A-Z][a-z])"""), "$1 $2")
            .replace(Regex("""([a-z0-9])([A-Z])"""), "$1 $2")
        return Regex("""[\u4e00-\u9fff]+|[A-Za-z0-9]+""").findAll(cleaned).map { it.value }.toList()
    }

    private fun isCjkChar(c: Char): Boolean {
        val code = c.code
        return (code in 0x4E00..0x9FFF) || (code in 0x3400..0x4DBF) ||
            (code in 0x3040..0x30FF) || (code in 0xAC00..0xD7AF)
    }

    private fun countEmojis(text: String): Int {
        var count = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (cp in 0x1F300..0x1FAFF || cp in 0x2600..0x27BF) count++
            i += Character.charCount(cp)
        }
        return count
    }

    private fun bytesToHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        val digits = "0123456789abcdef"
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append(digits[v ushr 4])
            append(digits[v and 0x0F])
        }
    }

    private fun parseToInstant(raw: String, defaultZone: ZoneId): Instant {
        val s = raw.trim()
        if (s.isEmpty() || s.equals("now", ignoreCase = true)) return Instant.now()
        val num = s.toLongOrNull()
        if (num != null) {
            return if (abs(num) >= 100_000_000_000L) Instant.ofEpochMilli(num) else Instant.ofEpochSecond(num)
        }
        runCatching { return Instant.parse(s) }
        runCatching { return OffsetDateTime.parse(s).toInstant() }
        runCatching { return ZonedDateTime.parse(s).toInstant() }
        val normalized = s.replace('/', '-').replace(' ', 'T')
        runCatching { return LocalDateTime.parse(normalized).atZone(defaultZone).toInstant() }
        runCatching {
            val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm", Locale.US)
            return LocalDateTime.parse(normalized, fmt).atZone(defaultZone).toInstant()
        }
        runCatching { return LocalDate.parse(s.replace('/', '-')).atStartOfDay(defaultZone).toInstant() }
        throw IllegalArgumentException("Unrecognized timestamp/date '$raw' (use epoch sec/ms or ISO-8601)")
    }

    private fun resolveZone(raw: String): ZoneId {
        val clean = raw.trim()
        val mapped = when (clean.lowercase(Locale.ROOT)) {
            "utc", "gmt", "z" -> "UTC"
            "beijing", "shanghai", "china", "cst", "cn", "bj", "sh", "asia/beijing" -> "Asia/Shanghai"
            "tokyo", "jst", "jp" -> "Asia/Tokyo"
            "seoul", "kst", "kr" -> "Asia/Seoul"
            "singapore", "sgt", "sg" -> "Asia/Singapore"
            "hongkong", "hk", "hkt" -> "Asia/Hong_Kong"
            "london", "uk", "bst" -> "Europe/London"
            "berlin", "paris", "cet", "eu" -> "Europe/Berlin"
            "nyc", "ny", "new_york", "est", "edt", "eastern" -> "America/New_York"
            "la", "sf", "pst", "pdt", "pacific", "los_angeles" -> "America/Los_Angeles"
            "chicago", "cdt" -> "America/Chicago"
            "sydney", "aest" -> "Australia/Sydney"
            else -> clean
        }
        return ZoneId.of(mapped)
    }

    private fun parseIpv4(ip: String): Long {
        val parts = ip.trim().split('.')
        require(parts.size == 4) { "Invalid IPv4 address: $ip" }
        var acc = 0L
        for (p in parts) {
            val v = p.toIntOrNull() ?: throw IllegalArgumentException("Invalid IPv4 octet: $p")
            require(v in 0..255) { "IPv4 octet out of range 0..255: $v" }
            acc = (acc shl 8) or v.toLong()
        }
        return acc
    }

    private fun formatIpv4(v: Long): String =
        "${(v ushr 24) and 0xFF}.${(v ushr 16) and 0xFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"

    private fun classifyIpv4(ip: Long): String {
        val o1 = ((ip ushr 24) and 0xFF).toInt()
        val o2 = ((ip ushr 16) and 0xFF).toInt()
        return when {
            o1 == 10 -> "Private (RFC 1918 — 10.0.0.0/8)"
            o1 == 172 && o2 in 16..31 -> "Private (RFC 1918 — 172.16.0.0/12)"
            o1 == 192 && o2 == 168 -> "Private (RFC 1918 — 192.168.0.0/16)"
            o1 == 127 -> "Loopback (127.0.0.0/8)"
            o1 == 169 && o2 == 254 -> "Link-Local (169.254.0.0/16)"
            o1 == 100 && o2 in 64..127 -> "Carrier-Grade NAT (RFC 6598 — 100.64.0.0/10)"
            o1 in 224..239 -> "Multicast (224.0.0.0/4)"
            o1 >= 240 -> "Reserved (240.0.0.0/4)"
            o1 == 0 -> "This-Network (0.0.0.0/8)"
            else -> "Public Routable IPv4"
        }
    }

    private fun formatHumanDuration(totalSeconds: Long): String {
        val s = abs(totalSeconds)
        val d = s / 86_400
        val h = (s % 86_400) / 3_600
        val m = (s % 3_600) / 60
        val sec = s % 60
        return buildList {
            if (d > 0) add("${d}d")
            if (h > 0) add("${h}h")
            if (m > 0) add("${m}m")
            if (sec > 0 || isEmpty()) add("${sec}s")
        }.joinToString(" ")
    }

    private fun formatNum(value: Double, maxDecimals: Int = 6): String {
        if (value.isNaN() || value.isInfinite()) return value.toString()
        val clean = if (abs(value) < 1e-12) 0.0 else value
        val raw = String.format(Locale.US, "%.${maxDecimals}f", clean)
        return if (raw.contains('.')) raw.trimEnd('0').trimEnd('.') else raw
    }
}
