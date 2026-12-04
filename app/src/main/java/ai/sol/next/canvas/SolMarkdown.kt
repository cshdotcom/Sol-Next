/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.canvas

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp

/**
 * Zero-dependency Markdown renderer calibrated for Dawn Orbit & Material 3 surfaces.
 *
 * Features:
 * - Strict fenced code-block state machine (` ``` ` and `~~~`): `#`, `-`, `*`, `>` inside
 *   code blocks are NEVER misparsed as headings, lists, or blockquotes!
 * - Dedicated clean formatting for `mermaid` diagram blocks and `latex`/`math` (`$$...$$` / `$...$`) formulas.
 * - Full Markdown pipe-table alignment with bold header row and crisp Unicode grid dividers.
 * - Rich inline styles: inline code, clickable `[label](https://...)` links, `![alt](url)` badges,
 *   `***bold italic***`, `**bold**`, `__bold__`, `*italic*`, `_italic_`, `~~strikethrough~~`, and task checkboxes.
 */
@Composable
fun rememberSolMarkdown(
    raw: String,
    accentColor: Color = Color(0xFF3E78E0),
    inkColor: Color = Color(0xFF1C222D),
    codeBgColor: Color = Color(0xFFEFF2F7),
): AnnotatedString {
    val lang = ai.sol.next.i18n.LocalSolLanguage.current
    return remember(raw, accentColor, inkColor, codeBgColor, lang) {
        renderSolMarkdown(
            raw = raw,
            accentColor = accentColor,
            inkColor = inkColor,
            codeBgColor = codeBgColor,
            lang = lang,
        )
    }
}

internal fun renderSolMarkdown(
    raw: String,
    accentColor: Color = Color(0xFF3E78E0),
    inkColor: Color = Color(0xFF1C222D),
    codeBgColor: Color = Color(0xFFEFF2F7),
    lang: ai.sol.next.i18n.SolLanguage = ai.sol.next.i18n.SolLanguage.ZH_CN,
): AnnotatedString = buildAnnotatedString {
    fun mdTr(zh: String, en: String): String = ai.sol.next.i18n.SolZeroBlindspotLocalizer.tr(lang, zh, en)
    val lines = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    var idx = 0
    val total = lines.size

    var inFence = false
    var fenceChar = '`'
    var fenceLen = 3
    var fenceLang = ""
    val fenceLines = ArrayList<String>()

    var inDisplayMath = false
    val mathLines = ArrayList<String>()

    fun appendBlockNewlineIfNeeded(hasMore: Boolean) {
        if (hasMore && length > 0) append('\n')
    }

    fun flushFencedBlock() {
        val langLower = fenceLang.lowercase()
        when {
            langLower == "mermaid" -> {
                withStyle(
                    SpanStyle(
                        color = accentColor,
                        background = codeBgColor,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp,
                    ),
                ) {
                    append(" ◈ ${mdTr("Mermaid 图表", "Mermaid Diagram")} ")
                }
                append('\n')
                val preview = formatMermaidPreview(fenceLines, emptyLabel = " (${mdTr("空图表", "Empty diagram")})")
                withStyle(
                    SpanStyle(
                        color = inkColor.copy(alpha = 0.90f),
                        background = codeBgColor.copy(alpha = 0.72f),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.5.sp,
                    ),
                ) {
                    append(preview)
                }
            }
            langLower == "latex" || langLower == "tex" || langLower == "math" -> {
                withStyle(
                    SpanStyle(
                        color = accentColor,
                        background = codeBgColor,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp,
                    ),
                ) {
                    append(" ∑ ${mdTr("数学公式", "Math Formula")} ")
                }
                append('\n')
                val pretty = prettifyLatexMath(fenceLines.joinToString("\n"))
                withStyle(
                    SpanStyle(
                        color = inkColor,
                        background = codeBgColor.copy(alpha = 0.75f),
                        fontFamily = FontFamily.Serif,
                        fontStyle = FontStyle.Italic,
                        fontSize = 14.sp,
                    ),
                ) {
                    append(" $pretty ")
                }
            }
            else -> {
                val badge = if (fenceLang.isNotBlank()) " ⟨ $fenceLang ⟩ " else " ⟨ ${mdTr("代码", "Code")} ⟩ "
                withStyle(
                    SpanStyle(
                        color = accentColor,
                        background = codeBgColor,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 11.5.sp,
                    ),
                ) {
                    append(badge)
                }
                if (fenceLines.isNotEmpty()) {
                    append('\n')
                    withStyle(
                        SpanStyle(
                            color = inkColor.copy(alpha = 0.92f),
                            background = codeBgColor.copy(alpha = 0.80f),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.5.sp,
                        ),
                    ) {
                        fenceLines.forEachIndexed { cIdx, codeLine ->
                            append(" ")
                            append(codeLine)
                            if (cIdx < fenceLines.lastIndex) append('\n')
                        }
                    }
                }
            }
        }
        fenceLines.clear()
        fenceLang = ""
    }

    fun flushDisplayMath() {
        val pretty = prettifyLatexMath(mathLines.joinToString("\n").trim())
        if (pretty.isNotEmpty()) {
            withStyle(
                SpanStyle(
                    color = accentColor,
                    background = codeBgColor.copy(alpha = 0.75f),
                    fontFamily = FontFamily.Serif,
                    fontStyle = FontStyle.Italic,
                    fontWeight = FontWeight.Medium,
                    fontSize = 14.sp,
                ),
            ) {
                append(" ∑  $pretty ")
            }
        }
        mathLines.clear()
    }

    while (idx < total) {
        val original = lines[idx]
        val trimmed = original.trimStart()

        // 1. Inside fenced code block: ONLY look for matching closing fence; NEVER parse markdown syntax!
        if (inFence) {
            if (isClosingFence(trimmed, fenceChar, fenceLen)) {
                inFence = false
                flushFencedBlock()
                appendBlockNewlineIfNeeded(idx < total - 1)
            } else {
                fenceLines.add(original)
            }
            idx++
            continue
        }

        // 2. Inside multi-line $$ ... $$ display math block
        if (inDisplayMath) {
            if (trimmed == "$$" || trimmed.endsWith("$$")) {
                val beforeEnd = trimmed.removeSuffix("$$").trim()
                if (beforeEnd.isNotEmpty()) mathLines.add(beforeEnd)
                inDisplayMath = false
                flushDisplayMath()
                appendBlockNewlineIfNeeded(idx < total - 1)
            } else {
                mathLines.add(original)
            }
            idx++
            continue
        }

        // 3. Opening fenced code block (` ```lang ` or ` ~~~lang `)
        val openingFence = parseOpeningFence(trimmed)
        if (openingFence != null) {
            inFence = true
            fenceChar = openingFence.first
            fenceLen = openingFence.second
            fenceLang = openingFence.third
            fenceLines.clear()
            idx++
            continue
        }

        // 4. Display math block (`$$...$$` single line or `$$` multiline opener)
        if (trimmed.startsWith("$$")) {
            val rest = trimmed.removePrefix("$$")
            val closeIdx = rest.indexOf("$$")
            if (closeIdx >= 0) {
                mathLines.clear()
                mathLines.add(rest.substring(0, closeIdx))
                flushDisplayMath()
                appendBlockNewlineIfNeeded(idx < total - 1)
            } else {
                inDisplayMath = true
                mathLines.clear()
                if (rest.isNotBlank()) mathLines.add(rest.trim())
            }
            idx++
            continue
        }

        // 5. Markdown pipe table (`| col1 | col2 |` followed by `| --- | --- |`)
        if (idx + 1 < total && looksLikeTableRow(trimmed) && isTableSeparatorRow(lines[idx + 1].trim())) {
            val tableRows = ArrayList<List<String>>()
            tableRows.add(splitTableCells(trimmed))
            var tIdx = idx + 2
            while (tIdx < total && looksLikeTableRow(lines[tIdx].trim()) && !isTableSeparatorRow(lines[tIdx].trim())) {
                tableRows.add(splitTableCells(lines[tIdx].trim()))
                tIdx++
            }
            appendMarkdownTable(tableRows, accentColor, inkColor, codeBgColor)
            idx = tIdx
            appendBlockNewlineIfNeeded(idx < total)
            continue
        }

        // 6. Standard block-level Markdown elements
        val headingMatch = HEADING_REGEX.matchEntire(trimmed)
        when {
            headingMatch != null -> {
                val level = headingMatch.groupValues[1].length
                val headingText = headingMatch.groupValues[2].trim()
                val fontSize = when (level) {
                    1 -> 17.5.sp
                    2 -> 16.sp
                    3 -> 15.sp
                    else -> 14.5.sp
                }
                val weight = if (level <= 2) FontWeight.Bold else FontWeight.SemiBold
                withStyle(SpanStyle(color = inkColor, fontWeight = weight, fontSize = fontSize)) {
                    appendInlineMarkdown(headingText, accentColor, inkColor, codeBgColor, boldDefault = true)
                }
            }
            trimmed.startsWith("- [x] ", ignoreCase = true) || trimmed.startsWith("* [x] ", ignoreCase = true) -> {
                val indent = original.length - trimmed.length
                if (indent >= 2) append("  ")
                withStyle(SpanStyle(color = accentColor, fontWeight = FontWeight.Bold)) {
                    append("☑ ")
                }
                withStyle(SpanStyle(color = inkColor.copy(alpha = 0.78f), textDecoration = TextDecoration.LineThrough)) {
                    appendInlineMarkdown(trimmed.substring(6), accentColor, inkColor.copy(alpha = 0.78f), codeBgColor)
                }
            }
            trimmed.startsWith("- [ ] ") || trimmed.startsWith("* [ ] ") -> {
                val indent = original.length - trimmed.length
                if (indent >= 2) append("  ")
                withStyle(SpanStyle(color = accentColor, fontWeight = FontWeight.Bold)) {
                    append("☐ ")
                }
                appendInlineMarkdown(trimmed.substring(6), accentColor, inkColor, codeBgColor)
            }
            trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("+ ") -> {
                val indent = original.length - trimmed.length
                val levels = (indent / 2).coerceIn(0, 3)
                if (levels > 0) append("  ".repeat(levels))
                withStyle(SpanStyle(color = accentColor, fontWeight = FontWeight.Bold)) {
                    append(if (levels == 0) "• " else "◦ ")
                }
                appendInlineMarkdown(trimmed.substring(2), accentColor, inkColor, codeBgColor)
            }
            ORDERED_LIST_REGEX.matches(trimmed) -> {
                val numMatch = ORDERED_LIST_REGEX.find(trimmed)
                if (numMatch != null) {
                    val indent = original.length - trimmed.length
                    if (indent >= 2) append("  ")
                    withStyle(SpanStyle(color = accentColor, fontWeight = FontWeight.SemiBold)) {
                        append("${numMatch.groupValues[1]} ")
                    }
                    appendInlineMarkdown(numMatch.groupValues[2], accentColor, inkColor, codeBgColor)
                } else {
                    appendInlineMarkdown(original, accentColor, inkColor, codeBgColor)
                }
            }
            trimmed.startsWith(">") && (trimmed.length == 1 || trimmed[1] == ' ') -> {
                withStyle(SpanStyle(color = accentColor, fontWeight = FontWeight.Bold)) {
                    append("▍ ")
                }
                withStyle(SpanStyle(color = inkColor.copy(alpha = 0.85f), fontStyle = FontStyle.Italic)) {
                    appendInlineMarkdown(trimmed.removePrefix(">").trimStart(), accentColor, inkColor.copy(alpha = 0.85f), codeBgColor)
                }
            }
            HR_REGEX.matches(trimmed) -> {
                withStyle(SpanStyle(color = inkColor.copy(alpha = 0.25f))) {
                    append("──────────────")
                }
            }
            else -> {
                appendInlineMarkdown(original, accentColor, inkColor, codeBgColor)
            }
        }
        if (idx < total - 1) append('\n')
        idx++
    }

    // Gracefully flush unclosed streaming code / math blocks
    if (inFence) {
        flushFencedBlock()
    } else if (inDisplayMath) {
        flushDisplayMath()
    }
}

private val HEADING_REGEX = Regex("""^(#{1,6})\s+(.+)$""")
private val ORDERED_LIST_REGEX = Regex("""^(\d+[.)、])\s+(.+)$""")
private val HR_REGEX = Regex("""^([-*_])(\s*\1){2,}$""")
private val TABLE_SEP_CELL_REGEX = Regex("""^:?-{2,}:?$""")

private fun parseOpeningFence(trimmed: String): Triple<Char, Int, String>? {
    if (trimmed.length < 3) return null
    val ch = trimmed[0]
    if (ch != '`' && ch != '~') return null
    var count = 0
    while (count < trimmed.length && trimmed[count] == ch) count++
    if (count < 3) return null
    val info = trimmed.substring(count).trim()
    // Backtick info strings cannot contain backticks (prevents inline ````code```` false positives)
    if (ch == '`' && info.contains('`')) return null
    val lang = info.substringBefore(' ').trim()
    return Triple(ch, count, lang)
}

private fun isClosingFence(trimmed: String, fenceChar: Char, minLen: Int): Boolean {
    if (trimmed.length < minLen) return false
    var count = 0
    while (count < trimmed.length && trimmed[count] == fenceChar) count++
    if (count < minLen) return false
    return trimmed.substring(count).isBlank()
}

private fun looksLikeTableRow(trimmed: String): Boolean {
    if (!trimmed.contains('|')) return false
    val stripped = trimmed.trim('|')
    return stripped.isNotBlank()
}

private fun splitTableCells(row: String): List<String> {
    val clean = row.trim().removePrefix("|").removeSuffix("|")
    val out = ArrayList<String>()
    val cur = StringBuilder()
    var i = 0
    while (i < clean.length) {
        if (clean[i] == '\\' && i + 1 < clean.length && clean[i + 1] == '|') {
            cur.append('|')
            i += 2
        } else if (clean[i] == '|') {
            out.add(cur.toString().trim())
            cur.setLength(0)
            i++
        } else {
            cur.append(clean[i])
            i++
        }
    }
    out.add(cur.toString().trim())
    return out
}

private fun isTableSeparatorRow(trimmed: String): Boolean {
    if (!trimmed.contains('|') && !trimmed.contains('-')) return false
    val cells = splitTableCells(trimmed)
    return cells.isNotEmpty() && cells.all { it.isNotEmpty() && TABLE_SEP_CELL_REGEX.matches(it) }
}

private fun displayWidth(s: String): Int {
    var w = 0
    for (ch in s) {
        w += if (ch.code in 0x1100..0xFFFF && ch !in '\u2000'..'\u206F') 2 else 1
    }
    return w
}

private fun padDisplayWidth(s: String, target: Int): String {
    val diff = (target - displayWidth(s)).coerceAtLeast(0)
    return if (diff == 0) s else s + " ".repeat(diff)
}

private fun stripInlineMarkersForWidth(s: String): String = s
    .replace(Regex("""`([^`]+)`"""), "$1")
    .replace(Regex("""\*\*([^*]+)\*\*"""), "$1")
    .replace(Regex("""~~([^~]+)~~"""), "$1")
    .replace(Regex("""\[([^\]]+)]\([^)]+\)"""), "$1")

private fun AnnotatedString.Builder.appendMarkdownTable(
    rows: List<List<String>>,
    accentColor: Color,
    inkColor: Color,
    codeBgColor: Color,
) {
    val colCount = rows.maxOfOrNull { it.size } ?: return
    if (colCount == 0) return
    val widths = IntArray(colCount) { 3 }
    rows.forEach { row ->
        for (c in 0 until colCount) {
            val plain = stripInlineMarkersForWidth(row.getOrNull(c).orEmpty())
            widths[c] = maxOf(widths[c], displayWidth(plain).coerceAtMost(24))
        }
    }
    val monoBase = SpanStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 12.sp,
        background = codeBgColor.copy(alpha = 0.55f),
    )
    rows.forEachIndexed { rIdx, row ->
        val isHeader = rIdx == 0
        withStyle(
            monoBase.copy(
                color = if (isHeader) accentColor else inkColor,
                fontWeight = if (isHeader) FontWeight.Bold else FontWeight.Normal,
                background = if (isHeader) codeBgColor else codeBgColor.copy(alpha = 0.40f),
            ),
        ) {
            append(" ")
            for (c in 0 until colCount) {
                val cell = stripInlineMarkersForWidth(row.getOrNull(c).orEmpty())
                val clipped = if (displayWidth(cell) > 24) cell.take(14) + "…" else cell
                append(padDisplayWidth(clipped, widths[c]))
                if (c < colCount - 1) append(" │ ")
            }
            append(" ")
        }
        if (isHeader) {
            append('\n')
            withStyle(monoBase.copy(color = inkColor.copy(alpha = 0.35f))) {
                append(" ")
                for (c in 0 until colCount) {
                    append("─".repeat(widths[c].coerceAtMost(24)))
                    if (c < colCount - 1) append("─┼─")
                }
                append(" ")
            }
        }
        if (rIdx < rows.lastIndex) append('\n')
    }
}

private val MERMAID_REPLACEMENTS: List<Pair<String, String>> = listOf(
    "-.->" to " ╌╌▶ ",
    "-->" to " ──▶ ",
    "==>" to " ══▶ ",
    "---" to " ─── ",
).sortedByDescending { it.first.length }

private val LATEX_REPLACEMENTS: List<Pair<String, String>> = listOf(
    "\\alpha" to "α", "\\beta" to "β", "\\gamma" to "γ", "\\delta" to "δ",
    "\\epsilon" to "ε", "\\theta" to "θ", "\\lambda" to "λ", "\\mu" to "μ",
    "\\pi" to "π", "\\sigma" to "σ", "\\phi" to "φ", "\\omega" to "ω",
    "\\Delta" to "Δ", "\\Sigma" to "Σ", "\\Omega" to "Ω",
    "\\sum" to "∑", "\\prod" to "∏", "\\int" to "∫", "\\infty" to "∞",
    "\\times" to "×", "\\cdot" to "·", "\\div" to "÷", "\\pm" to "±",
    "\\leq" to "≤", "\\le" to "≤", "\\geq" to "≥", "\\ge" to "≥",
    "\\neq" to "≠", "\\ne" to "≠", "\\approx" to "≈", "\\equiv" to "≡",
    "\\rightarrow" to "→", "\\to" to "→", "\\leftarrow" to "←", "\\Rightarrow" to "⇒",
    "\\in" to "∈", "\\notin" to "∉", "\\subset" to "⊂", "\\forall" to "∀", "\\exists" to "∃",
    "\\partial" to "∂", "\\nabla" to "∇",
    "\\left" to "", "\\right" to "", "\\," to " ", "\\;" to " ", "\\quad" to "  ",
).sortedByDescending { it.first.length }

private fun formatMermaidPreview(lines: List<String>, emptyLabel: String = " (Empty diagram)"): String {
    if (lines.isEmpty()) return emptyLabel
    return lines.joinToString("\n") { line ->
        var clean = line.trimEnd()
        for ((k, v) in MERMAID_REPLACEMENTS) {
            if (clean.contains(k)) clean = clean.replace(k, v)
        }
        " $clean"
    }
}

private fun prettifyLatexMath(raw: String): String {
    var s = raw
    // Convert simple \frac{a}{b} -> (a)/(b)
    val fracRegex = Regex("""\\frac\{([^{}]+)}\{([^{}]+)}""")
    repeat(3) {
        s = fracRegex.replace(s) { m -> "(${m.groupValues[1]})/(${m.groupValues[2]})" }
    }
    val sqrtRegex = Regex("""\\sqrt\{([^{}]+)}""")
    s = sqrtRegex.replace(s) { m -> "√(${m.groupValues[1]})" }
    for ((k, v) in LATEX_REPLACEMENTS) {
        if (s.contains(k)) s = s.replace(k, v)
    }
    return s.replace("{", "").replace("}", "")
}

private fun AnnotatedString.Builder.appendInlineMarkdown(
    text: String,
    accentColor: Color,
    inkColor: Color,
    codeBgColor: Color,
    boldDefault: Boolean = false,
) {
    var i = 0
    val n = text.length
    while (i < n) {
        // 1. Escaped markdown punctuation (`\*`, `\_`, `` \` ``, `\[`, `\\`, `\~`)
        if (text[i] == '\\' && i + 1 < n && text[i + 1] in "\\`*_~[]()#$") {
            append(text[i + 1])
            i += 2
            continue
        }

        // 2. Inline code (`...`) — takes highest precedence so inner syntax is literal
        if (text[i] == '`') {
            val end = text.indexOf('`', startIndex = i + 1)
            if (end > i + 1) {
                withStyle(
                    SpanStyle(
                        color = accentColor,
                        background = codeBgColor,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = if (boldDefault) FontWeight.SemiBold else FontWeight.Medium,
                        fontSize = 13.sp,
                    ),
                ) {
                    append(" ${text.substring(i + 1, end)} ")
                }
                i = end + 1
                continue
            }
        }

        // 3. Inline image badge `![alt](url)`
        if (text[i] == '!' && i + 1 < n && text[i + 1] == '[') {
            val closeBracket = text.indexOf(']', startIndex = i + 2)
            if (closeBracket > i + 1 && closeBracket + 1 < n && text[closeBracket + 1] == '(') {
                val closeParen = text.indexOf(')', startIndex = closeBracket + 2)
                if (closeParen > closeBracket + 2) {
                    val alt = text.substring(i + 2, closeBracket).trim().ifBlank { "Image" }
                    withStyle(
                        SpanStyle(
                            color = accentColor,
                            background = codeBgColor,
                            fontWeight = FontWeight.Medium,
                            fontSize = 12.5.sp,
                        ),
                    ) {
                        append(" 🖼 $alt ")
                    }
                    i = closeParen + 1
                    continue
                }
            }
        }

        // 4. Markdown link `[label](url)`
        if (text[i] == '[') {
            val closeBracket = text.indexOf(']', startIndex = i + 1)
            if (closeBracket > i + 1 && closeBracket + 1 < n && text[closeBracket + 1] == '(') {
                val closeParen = text.indexOf(')', startIndex = closeBracket + 2)
                if (closeParen > closeBracket + 2) {
                    val label = text.substring(i + 1, closeBracket)
                    val url = text.substring(closeBracket + 2, closeParen).trim()
                    val linkStyle = SpanStyle(
                        color = accentColor,
                        fontWeight = FontWeight.Medium,
                        textDecoration = TextDecoration.Underline,
                    )
                    if (url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)) {
                        withLink(
                            LinkAnnotation.Url(
                                url = url,
                                styles = TextLinkStyles(style = linkStyle),
                            ),
                        ) {
                            append(label)
                        }
                    } else {
                        withStyle(linkStyle) {
                            append(label)
                        }
                    }
                    i = closeParen + 1
                    continue
                }
            }
        }

        // 5. Bold + Italic `***text***`
        if (i + 2 < n && text[i] == '*' && text[i + 1] == '*' && text[i + 2] == '*') {
            val end = text.indexOf("***", startIndex = i + 3)
            if (end > i + 3) {
                withStyle(SpanStyle(color = inkColor, fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic)) {
                    appendInlineMarkdown(text.substring(i + 3, end), accentColor, inkColor, codeBgColor, boldDefault = true)
                }
                i = end + 3
                continue
            }
        }

        // 6. Bold `**text**` or `__text__`
        if (i + 1 < n && ((text[i] == '*' && text[i + 1] == '*') || (text[i] == '_' && text[i + 1] == '_'))) {
            val delim = if (text[i] == '*') "**" else "__"
            val end = text.indexOf(delim, startIndex = i + 2)
            if (end > i + 2) {
                withStyle(SpanStyle(color = inkColor, fontWeight = FontWeight.SemiBold)) {
                    appendInlineMarkdown(text.substring(i + 2, end), accentColor, inkColor, codeBgColor, boldDefault = true)
                }
                i = end + 2
                continue
            }
        }

        // 7. Strikethrough `~~text~~`
        if (i + 1 < n && text[i] == '~' && text[i + 1] == '~') {
            val end = text.indexOf("~~", startIndex = i + 2)
            if (end > i + 2) {
                withStyle(
                    SpanStyle(
                        color = inkColor.copy(alpha = 0.65f),
                        textDecoration = TextDecoration.LineThrough,
                    ),
                ) {
                    appendInlineMarkdown(text.substring(i + 2, end), accentColor, inkColor.copy(alpha = 0.65f), codeBgColor, boldDefault)
                }
                i = end + 2
                continue
            }
        }

        // 8. Italic `*text*` (or `_text_` only at word boundary so snake_case_ids stay untouched)
        if (text[i] == '*' && (i + 1 < n && text[i + 1] != ' ' && text[i + 1] != '*')) {
            val end = text.indexOf('*', startIndex = i + 1)
            if (end > i + 1 && text[end - 1] != ' ') {
                withStyle(SpanStyle(color = inkColor, fontStyle = FontStyle.Italic)) {
                    appendInlineMarkdown(text.substring(i + 1, end), accentColor, inkColor, codeBgColor, boldDefault)
                }
                i = end + 1
                continue
            }
        }
        if (text[i] == '_' && (i == 0 || !text[i - 1].isLetterOrDigit()) && (i + 1 < n && text[i + 1] != ' ' && text[i + 1] != '_')) {
            val end = text.indexOf('_', startIndex = i + 1)
            if (end > i + 1 && text[end - 1] != ' ' && (end + 1 == n || !text[end + 1].isLetterOrDigit())) {
                withStyle(SpanStyle(color = inkColor, fontStyle = FontStyle.Italic)) {
                    appendInlineMarkdown(text.substring(i + 1, end), accentColor, inkColor, codeBgColor, boldDefault)
                }
                i = end + 1
                continue
            }
        }

        // 9. Inline LaTeX math `$...$` (strictly reject currency prose like `$100 and $200` or `$50 to $80`)
        if (text[i] == '$' && (i + 1 < n && text[i + 1] != '$' && text[i + 1] != ' ')) {
            val end = text.indexOf('$', startIndex = i + 1)
            if (end > i + 1 && text[end - 1] != ' ') {
                val inner = text.substring(i + 1, end)
                val followedByDigit = end + 1 < n && text[end + 1].isDigit()
                val hasLatexOrMathOps = inner.any { it in "\\^_=<>±×÷∑∫√∞≈≠≤≥" } ||
                    (inner.any { it in "+*/" } && !inner.startsWithDigitCurrencyProse())
                val looksLikeCurrencyProse = followedByDigit ||
                    inner.startsWithDigitCurrencyProse() ||
                    (!hasLatexOrMathOps && hasPlainEnglishProseWords(inner))
                val looksLikeMath = !looksLikeCurrencyProse &&
                    (hasLatexOrMathOps || (inner.length in 1..24 && inner.any { it.isLetter() } && !inner.first().isDigit()))
                if (looksLikeMath) {
                    withStyle(
                        SpanStyle(
                            color = accentColor,
                            background = codeBgColor.copy(alpha = 0.6f),
                            fontFamily = FontFamily.Serif,
                            fontStyle = FontStyle.Italic,
                        ),
                    ) {
                        append(" ${prettifyLatexMath(inner)} ")
                    }
                    i = end + 1
                    continue
                }
            }
        }

        append(text[i])
        i++
    }
}

private val CURRENCY_PROSE_REGEX = Regex(
    """^\d[\d,.\s]*(?:\b(?:and|or|to|per|for|from|in|of|at|by|vs|plus|minus|usd|eur|gbp|cad|aud|cny|rmb|jpy)\b|[,;])""",
    RegexOption.IGNORE_CASE,
)

private val PLAIN_PROSE_WORDS_REGEX = Regex("""\b[A-Za-z]{2,}\s+[A-Za-z]{2,}\b""")

private fun String.startsWithDigitCurrencyProse(): Boolean {
    if (isEmpty() || !this[0].isDigit()) return false
    if (CURRENCY_PROSE_REGEX.containsMatchIn(this)) return true
    // Leading number followed by space and letters without LaTeX commands/relations (e.g. "100 bucks and ")
    return Regex("""^\d[\d,.]*\s+[A-Za-z]""").containsMatchIn(this)
}

private fun hasPlainEnglishProseWords(inner: String): Boolean =
    PLAIN_PROSE_WORDS_REGEX.containsMatchIn(inner)
