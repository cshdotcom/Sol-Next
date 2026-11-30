/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.canvas

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp

/**
 * Zero-dependency Markdown renderer calibrated for Dawn Orbit pearl surfaces.
 * Uses explicit high-contrast Dawn Orbit ink and soft code tint by default so bold text and
 * headings NEVER render invisible white-on-white regardless of system dark mode.
 */
@Composable
fun rememberSolMarkdown(
    raw: String,
    accentColor: Color = Color(0xFF3E78E0),
    inkColor: Color = Color(0xFF1C222D),
    codeBgColor: Color = Color(0xFFEFF2F7),
): AnnotatedString = remember(raw, accentColor, inkColor, codeBgColor) {
    renderSolMarkdown(
        raw = raw,
        accentColor = accentColor,
        inkColor = inkColor,
        codeBgColor = codeBgColor,
    )
}

internal fun renderSolMarkdown(
    raw: String,
    accentColor: Color = Color(0xFF3E78E0),
    inkColor: Color = Color(0xFF1C222D),
    codeBgColor: Color = Color(0xFFEFF2F7),
): AnnotatedString = buildAnnotatedString {
    val lines = raw.replace("\r\n", "\n").split('\n')
    lines.forEachIndexed { idx, original ->
        val trimmed = original.trimStart()
        when {
            trimmed.startsWith("### ") -> {
                withStyle(SpanStyle(color = inkColor, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)) {
                    appendInlineMarkdown(trimmed.removePrefix("### ").trim(), accentColor, inkColor, codeBgColor, boldDefault = true)
                }
            }
            trimmed.startsWith("## ") -> {
                withStyle(SpanStyle(color = inkColor, fontWeight = FontWeight.Bold, fontSize = 16.sp)) {
                    appendInlineMarkdown(trimmed.removePrefix("## ").trim(), accentColor, inkColor, codeBgColor, boldDefault = true)
                }
            }
            trimmed.startsWith("# ") -> {
                withStyle(SpanStyle(color = inkColor, fontWeight = FontWeight.Bold, fontSize = 17.sp)) {
                    appendInlineMarkdown(trimmed.removePrefix("# ").trim(), accentColor, inkColor, codeBgColor, boldDefault = true)
                }
            }
            trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                val indent = original.length - trimmed.length
                if (indent >= 2) append("  ")
                withStyle(SpanStyle(color = accentColor, fontWeight = FontWeight.Bold)) {
                    append("• ")
                }
                appendInlineMarkdown(trimmed.substring(2), accentColor, inkColor, codeBgColor)
            }
            trimmed.matches(Regex("""^\d+[.)、]\s+.+""")) -> {
                val numMatch = Regex("""^(\d+[.)、])\s+(.+)$""").find(trimmed)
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
            trimmed.startsWith("> ") -> {
                withStyle(SpanStyle(color = accentColor, fontWeight = FontWeight.Bold)) {
                    append("▍ ")
                }
                withStyle(SpanStyle(color = inkColor.copy(alpha = 0.85f))) {
                    appendInlineMarkdown(trimmed.removePrefix("> ").trim(), accentColor, inkColor, codeBgColor)
                }
            }
            trimmed == "---" || trimmed == "***" -> {
                withStyle(SpanStyle(color = inkColor.copy(alpha = 0.22f))) {
                    append("──────────")
                }
            }
            else -> {
                appendInlineMarkdown(original, accentColor, inkColor, codeBgColor)
            }
        }
        if (idx < lines.lastIndex) append('\n')
    }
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
        if (i + 1 < n && text[i] == '*' && text[i + 1] == '*') {
            val end = text.indexOf("**", startIndex = i + 2)
            if (end > i + 2) {
                withStyle(SpanStyle(color = inkColor, fontWeight = FontWeight.SemiBold)) {
                    append(text.substring(i + 2, end).trim())
                }
                i = end + 2
                continue
            }
        }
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
        append(text[i])
        i++
    }
}
