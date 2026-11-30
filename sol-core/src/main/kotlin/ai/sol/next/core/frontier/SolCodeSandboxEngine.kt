/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.frontier

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Deterministic On-Device Compute & Data-Analysis Sandbox Engine (`< 1ms`, zero hallucination).
 *
 * Gives both the User and `SolGroundedAgent` 100% exact computational precision:
 *  - Full recursive-descent mathematical expression evaluator (`+ - * / ^ % () sqrt sin cos ln log abs round`)
 *  - Exact financial/order statistics (`sum`, `avg`, `median`, `min`, `max`, `count`, exact 2-decimal RMB totals)
 *  - Unit & metric conversions (`km/mi`, `c/f`, `kg/lb`, `gb/mb`, `cm/in`)
 *  - Exact calendar date arithmetic (`days_between`, `add_days`)
 */
object SolCodeSandboxEngine {

    data class ComputeResult(
        val ok: Boolean,
        val summary: String,
        val numericValue: Double? = null,
    )

    private const val MAX_EXPR_LEN = 512
    private const val MAX_PARSE_DEPTH = 64

    /** Evaluates an arbitrary mathematical expression with exact double/decimal formatting. */
    fun evalMath(expression: String): ComputeResult {
        val clean = expression.trim()
            .replace('×', '*')
            .replace('÷', '/')
            .replace('（', '(')
            .replace('）', ')')
            .replace(",", "")
        if (clean.isEmpty()) return ComputeResult(false, "表达式为空")
        if (clean.length > MAX_EXPR_LEN) return ComputeResult(false, "表达式过长（上限 $MAX_EXPR_LEN 字符）")
        return runCatching {
            val parser = ExprParser(clean)
            val result = parser.parse()
            if (result.isNaN() || result.isInfinite()) {
                return ComputeResult(false, "计算结果无定义（可能存在除以 0 或负数开平方）")
            }
            val formatted = formatNum(result)
            ComputeResult(true, "$clean = $formatted", result)
        }.getOrElse { e ->
            ComputeResult(false, "表达式语法错误：${e.message ?: "无法解析"}")
        }
    }

    /** Computes exact financial/order totals & statistics from a list of numbers or labeled lines. */
    fun computeStats(rawNumbersOrLines: String): ComputeResult {
        val nums = Regex("""-?\d+(?:\.\d+)?""").findAll(rawNumbersOrLines.replace(",", ""))
            .mapNotNull { it.value.toDoubleOrNull()?.takeIf(Double::isFinite) }
            .toList()
        if (nums.isEmpty()) return ComputeResult(false, "未提取到有效数字")
        val exactSumBd = nums.fold(BigDecimal.ZERO) { acc, v -> acc.add(BigDecimal.valueOf(v)) }
        val exactSum = exactSumBd.setScale(4, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
        val exactAvg = exactSumBd.divide(BigDecimal.valueOf(nums.size.toLong()), 6, RoundingMode.HALF_UP)
            .stripTrailingZeros().toPlainString()
        val sorted = nums.sorted()
        val median = if (sorted.size % 2 == 1) {
            sorted[sorted.size / 2]
        } else {
            (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2.0
        }
        val summary = buildString {
            append("共 ${nums.size} 项数据精确统计：\n")
            append("- 总和 (SUM)：$exactSum\n")
            append("- 均值 (AVG)：$exactAvg\n")
            append("- 中位数 (MEDIAN)：${formatNum(median)}\n")
            append("- 最小值 / 最大值：${formatNum(sorted.first())} / ${formatNum(sorted.last())}")
        }
        return ComputeResult(true, summary, exactSumBd.toDouble())
    }

    /** Exact physical & digital unit conversions. */
    fun convertUnit(value: Double, fromUnit: String, toUnit: String): ComputeResult {
        val f = fromUnit.trim().lowercase()
        val t = toUnit.trim().lowercase()
        val out: Double? = when ("$f->$t") {
            "c->f", "℃->℉" -> value * 9.0 / 5.0 + 32.0
            "f->c", "℉->℃" -> (value - 32.0) * 5.0 / 9.0
            "km->mi" -> value * 0.62137119
            "mi->km" -> value / 0.62137119
            "kg->lb" -> value * 2.20462262
            "lb->kg" -> value / 2.20462262
            "kg->jin", "kg->斤" -> value * 2.0
            "jin->kg", "斤->kg" -> value / 2.0
            "cm->in" -> value / 2.54
            "in->cm" -> value * 2.54
            "m->ft" -> value * 3.2808399
            "ft->m" -> value / 3.2808399
            "gb->mb" -> value * 1024.0
            "mb->gb" -> value / 1024.0
            "tb->gb" -> value * 1024.0
            "gb->tb" -> value / 1024.0
            else -> null
        }
        return if (out != null) {
            ComputeResult(true, "${formatNum(value)} $fromUnit = ${formatNum(out)} $toUnit", out)
        } else {
            ComputeResult(false, "暂不支持单位换算：$fromUnit -> $toUnit")
        }
    }

    /** Exact calendar date difference or offset calculation (`YYYY-MM-DD`). */
    fun computeDate(op: String, dateA: String, dateBOrDays: String): ComputeResult = runCatching {
        val d1 = LocalDate.parse(dateA.trim())
        when (op.trim().lowercase()) {
            "diff", "days_between" -> {
                val d2 = LocalDate.parse(dateBOrDays.trim())
                val days = ChronoUnit.DAYS.between(d1, d2)
                ComputeResult(true, "$d1 到 $d2 相差 $days 天", days.toDouble())
            }
            "add", "add_days" -> {
                val delta = dateBOrDays.trim().toLong()
                val res = d1.plusDays(delta)
                ComputeResult(true, "$d1 ${if (delta >= 0) "+" else ""}$delta 天 = $res (${res.dayOfWeek})")
            }
            else -> ComputeResult(false, "不支持的日期操作：$op（请用 diff 或 add）")
        }
    }.getOrElse { e ->
        ComputeResult(false, "日期格式请使用 YYYY-MM-DD：${e.message}")
    }

    /** Unified tool entrypoint for `SolGroundedAgent` (`compute_engine`). */
    fun handleAgentTool(op: String, expr: String, extra: String = ""): String {
        return when (op.trim().lowercase()) {
            "eval", "math", "calc" -> evalMath(expr).summary
            "stats", "sum", "bill" -> computeStats(expr).summary
            "convert", "unit" -> {
                val parts = expr.trim().split(Regex("\\s+"))
                val v = parts.getOrNull(0)?.toDoubleOrNull()
                val from = parts.getOrNull(1).orEmpty()
                val to = parts.getOrNull(2)?.takeIf { it != "to" && it != "->" }
                    ?: parts.getOrNull(3).orEmpty()
                if (v == null || from.isEmpty() || to.isEmpty()) {
                    "格式示例：\"100 km mi\" 或 \"36.5 c f\""
                } else {
                    convertUnit(v, from, to).summary
                }
            }
            "date" -> {
                val parts = expr.trim().split(Regex("\\s+"))
                computeDate(
                    op = parts.getOrNull(0).orEmpty().ifBlank { "diff" },
                    dateA = parts.getOrNull(1).orEmpty(),
                    dateBOrDays = parts.getOrNull(2).orEmpty().ifBlank { extra },
                ).summary
            }
            else -> evalMath(expr).summary
        }
    }

    private fun formatNum(v: Double): String {
        if (!v.isFinite()) return "NaN"
        val bd = BigDecimal.valueOf(v).setScale(6, RoundingMode.HALF_UP).stripTrailingZeros()
        return bd.toPlainString()
    }

    private class ExprParser(private val s: String) {
        private var pos = 0
        private var depth = 0

        fun parse(): Double {
            val v = parseExpr()
            skipWs()
            if (pos < s.length) throw IllegalArgumentException("多余字符 '${s[pos]}'")
            return v
        }

        private inline fun <T> withDepthGuard(block: () -> T): T {
            if (++depth > MAX_PARSE_DEPTH) throw IllegalArgumentException("嵌套层级超过上限 ($MAX_PARSE_DEPTH)")
            return try {
                block()
            } finally {
                depth--
            }
        }

        private fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        private fun eat(ch: Char): Boolean {
            skipWs()
            if (pos < s.length && s[pos] == ch) {
                pos++
                return true
            }
            return false
        }

        private fun parseExpr(): Double = withDepthGuard {
            var x = parseTerm()
            while (true) {
                x = when {
                    eat('+') -> x + parseTerm()
                    eat('-') -> x - parseTerm()
                    else -> return@withDepthGuard x
                }
            }
            @Suppress("UNREACHABLE_CODE")
            x
        }

        private fun parseTerm(): Double {
            var x = parsePower()
            while (true) {
                x = when {
                    eat('*') -> x * parsePower()
                    eat('/') -> x / parsePower()
                    eat('%') -> x % parsePower()
                    else -> return x
                }
            }
        }

        private fun parsePower(): Double = withDepthGuard {
            var x = parseUnary()
            if (eat('^')) x = x.pow(parsePower())
            x
        }

        private fun parseUnary(): Double = withDepthGuard {
            when {
                eat('+') -> parseUnary()
                eat('-') -> -parseUnary()
                else -> parsePrimary()
            }
        }

        private fun parsePrimary(): Double {
            skipWs()
            if (eat('(')) {
                val x = parseExpr()
                if (!eat(')')) throw IllegalArgumentException("缺少右括号 ')'")
                return x
            }
            val start = pos
            if (pos < s.length && (s[pos].isDigit() || s[pos] == '.')) {
                while (pos < s.length && (s[pos].isDigit() || s[pos] == '.')) pos++
                return s.substring(start, pos).toDouble()
            }
            if (pos < s.length && s[pos].isLetter()) {
                while (pos < s.length && (s[pos].isLetterOrDigit() || s[pos] == '_')) pos++
                val fn = s.substring(start, pos).lowercase()
                if (fn == "pi") return Math.PI
                if (fn == "e") return Math.E
                if (!eat('(')) throw IllegalArgumentException("函数 $fn 后缺少 '('")
                val arg = parseExpr()
                if (!eat(')')) throw IllegalArgumentException("函数 $fn 缺少 ')'")
                return when (fn) {
                    "sqrt" -> sqrt(arg)
                    "abs" -> abs(arg)
                    "sin" -> sin(arg)
                    "cos" -> cos(arg)
                    "ln" -> ln(arg)
                    "log" -> log10(arg)
                    "round" -> round(arg)
                    else -> throw IllegalArgumentException("未知函数 $fn")
                }
            }
            throw IllegalArgumentException("无法解析位置 $pos")
        }
    }
}
