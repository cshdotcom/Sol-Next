package ai.sol.next.core.swarm

import java.math.BigDecimal
import java.math.MathContext

/** Decimal arithmetic only. No scripts, exponent literals or platform evaluators. */
internal class LocalArithmetic(input: String) {
    private val text = input.replace('×', '*').replace('÷', '/')
    private val context = MathContext.DECIMAL128
    private var pos = 0

    fun evaluate(): BigDecimal {
        require(text.length <= 512)
        val result = expression(0)
        require(pos == text.length)
        return result
    }

    private fun accept(char: Char): Boolean {
        while (text.getOrNull(pos)?.isWhitespace() == true) pos++
        if (text.getOrNull(pos) != char) return false
        pos++
        return true
    }

    private fun expression(depth: Int): BigDecimal {
        var value = term(depth)
        while (true) {
            value = when {
                accept('+') -> value.add(term(depth), context)
                accept('-') -> value.subtract(term(depth), context)
                else -> return value
            }
        }
    }

    private fun term(depth: Int): BigDecimal {
        var value = factor(depth)
        while (true) {
            value = when {
                accept('*') -> value.multiply(factor(depth), context)
                accept('/') -> value.divide(factor(depth), context)
                else -> return value
            }
        }
    }

    private fun factor(depth: Int): BigDecimal {
        require(depth < 32)
        if (accept('-')) return factor(depth + 1).negate()
        if (accept('+')) return factor(depth + 1)
        if (accept('(')) return expression(depth + 1).also { require(accept(')')) }
        val start = pos
        while (text.getOrNull(pos)?.let { it in '0'..'9' || it == '.' } == true) pos++
        require(pos - start in 1..34)
        return text.substring(start, pos).toBigDecimal()
    }

    companion object {
        fun compute(task: Assignment, parents: List<Record>): String {
            val number = when (task.role) {
                Role.CALCULATE -> LocalArithmetic(task.instruction).evaluate()
                Role.SUM -> parents.fold(BigDecimal.ZERO) { sum, item ->
                    require(item.task.role in setOf(Role.CALCULATE, Role.SUM) && item.phase == Phase.VERIFIED)
                    sum + item.result.toBigDecimal()
                }
                else -> error("Expected arithmetic")
            }
            return number.stripTrailingZeros().toPlainString().also {
                require(it.length <= 1024 && it.toBigDecimal().compareTo(number) == 0)
            }
        }
    }
}
