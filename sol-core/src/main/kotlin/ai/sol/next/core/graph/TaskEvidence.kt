package ai.sol.next.core.graph

object TaskEvidence {
    private val priceGoal = Regex("询价|比价|报价|价格是多少|多少钱|check prices?|compare prices?", RegexOption.IGNORE_CASE)
    private val amounts = Regex("""(?:[¥￥$€£]\s*\d[\d,]*(?:\.\d+)?|\d[\d,]*(?:\.\d+)?\s*(?:元|美元|人民币|USD|CNY))""",RegexOption.IGNORE_CASE)
    private fun prices(text: String) = amounts.findAll(text.take(12000)).mapNotNull {
        val digits = it.value.filter { c -> c.isDigit() || c=='.' }
        val currency = when {
            it.value.contains('$') || it.value.contains("USD", true) || it.value.contains("美元") -> "USD"
            '€' in it.value -> "EUR"
            '£' in it.value -> "GBP"
            else -> "CNY"
        }
        digits.toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString()?.let { value -> currency + value }
    }.toSet()
    fun requiresQuote(goal: String) = priceGoal.containsMatchIn(goal)
    fun quoteSupported(summary: String, observations: String): Boolean {
        val claims = prices(summary)
        return claims.isNotEmpty() && prices(observations).containsAll(claims)
    }
}
