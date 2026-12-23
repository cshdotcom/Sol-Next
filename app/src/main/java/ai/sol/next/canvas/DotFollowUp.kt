// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** A suggestion for the editor, never a command to schedule work. */
internal data class DotFollowUp(val weekdays: Boolean, val hour: Int, val minute: Int) {
    companion object {
        private val ask = Regex("""提醒|提醒我|\bremind(?:er)?\b""", RegexOption.IGNORE_CASE)
        private val repeat = Regex("""工作日|周一[至到]周五|每天|每日|\bweekdays?\b|\bdaily\b|\bevery day\b""", RegexOption.IGNORE_CASE)
        private val clock = Regex(
            """(?<![\d:：])(?:(上午|早上|中午|下午|晚上|凌晨)\s*)?(\d{1,2}|[零一二两三四五六七八九十]{1,3})\s*(?:(?:[:：](\d{2})|[点时](半|\d{1,2}分?)?|(?=am\b|pm\b))\s*(am\b|pm\b)?)(?![\d:：])""",
            RegexOption.IGNORE_CASE)
        private val negative = Regex("""别提醒|不要|不用|取消|暂停|关闭|不再|停止|不要再|cancel|don['’]t|stop|pause|disable""", RegexOption.IGNORE_CASE)
        private fun hour(raw: String): Int? {
            raw.toIntOrNull()?.let { return it }
            val t = raw.replace('两', '二')
            fun digit(v: String) = v.singleOrNull()?.let { "零一二三四五六七八九".indexOf(it) }?.takeIf { it >= 0 }
            if ('十' !in t) return digit(t)
            val a = t.substringBefore('十')
            val b = t.substringAfter('十')
            val tens = if (a.isEmpty()) 1 else digit(a) ?: return null
            val units = if (b.isEmpty()) 0 else digit(b) ?: return null
            return 10 * tens + units
        }

        fun suggest(text: String): DotFollowUp? {
            if (text.length !in 4..320 || !ask.containsMatchIn(text) || negative.containsMatchIn(text) ||
                text.trimStart().startsWith(">")) return null
            val cycle = repeat.findAll(text).singleOrNull()?.value?.lowercase() ?: return null
            val (prefix, raw, colon, minutePart, suffix) = clock.findAll(text).singleOrNull()?.destructured ?: return null
            if (prefix.isNotEmpty() && suffix.isNotEmpty()) return null
            var hour = hour(raw) ?: return null
            val minute = when {
                colon.isNotEmpty() -> colon.toIntOrNull() ?: return null
                minutePart == "半" -> 30
                minutePart.isEmpty() -> 0
                else -> minutePart.removeSuffix("分").toIntOrNull() ?: return null
            }
            val period = prefix + suffix.lowercase()
            if (period.isNotEmpty()) {
                if (hour !in 1..12) return null
                hour = (hour % 12) + if (period in setOf("下午", "晚上", "中午", "pm")) 12 else 0
            }
            if (hour !in 0..23 || minute !in 0..59) return null
            return DotFollowUp(cycle !in setOf("每天", "每日", "every day", "daily"), hour, minute)
        }
    }
}

/** Export only the selected exchange. Omit local notifications, task IDs, preferences and model settings. */
internal fun dotTranscript(item: DotItem, name: String, user: String, zone: ZoneId): String = buildString {
    appendLine(DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.ofEpochMilli(item.createdMs).atZone(zone)))
    appendLine()
    appendLine(user)
    appendLine(item.text)
    if (item.answer.isNotBlank()) {
        appendLine()
        appendLine(name)
        appendLine(item.answer)
    }
}
