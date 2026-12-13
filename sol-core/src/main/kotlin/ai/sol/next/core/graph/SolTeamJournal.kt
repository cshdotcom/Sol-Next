package ai.sol.next.core.graph

import kotlinx.serialization.Serializable

@Serializable
data class TeamEntry(
    val thread: String, val batch: String, val worker: String, val goal: String,
    val at: Long, val state: String = "running", val step: Int = 0,
    val progress: String = "", val result: String = "", val notes: Map<String, String> = emptyMap(),
    val corrections: List<String> = emptyList(),
    val independent: Boolean = true,
)

object SolTeamJournal {
    const val TTL = 7 * 86_400_000L
    private val sensitive = Regex(
        """密码|验证码|口令|银行卡|支付|身份证|私钥|病历|手机号|联系人|授权码|(?:pass(?:word|code)|token|secret|bearer|otp|cookie|api[_ -]?key)|\d{11,}|[\w.+-]+@[\w.-]+""",
        RegexOption.IGNORE_CASE,
    )
    private val control = Regex("[\\p{Cc}]+")
    fun clean(value: String, limit: Int): String =
        if (sensitive.containsMatchIn(value)) "" else value.replace(control, " ").trim().take(limit)

    fun merge(entries: List<TeamEntry>, next: TeamEntry): List<TeamEntry> =
        listOf(next) + entries.asSequence().filter {
            (it.worker != next.worker || it.batch != next.batch) && it.at >= next.at - TTL
        }.take(47).toList()

    fun verified(expected: Int, states: List<String>) =
        expected > 0 && states.size == expected && states.all { it == "done" }

    fun agentState(verified: Boolean, pending: Boolean, failure: String): String = when {
        failure.isNotBlank() -> "error"
        verified && !pending -> "done"
        else -> "incomplete"
    }

    private val terms = Regex("""[a-z0-9]{2,}|[\p{IsHan}]+""")
    private val noise = setOf("打开", "搜索", "查找", "询价", "查看", "帮我", "查询")
    private fun tokens(text: String) = terms.findAll(text.lowercase()).flatMap {
        if (it.value.first().code < 128) listOf(it.value) else it.value.windowed(2)
    }.filterNot { it in noise }.toSet()

    fun recall(entries: List<TeamEntry>, thread: String, batch: String, goal: String, now: Long): String {
        val query = tokens(clean(goal, 240))
        if (query.isEmpty()) return ""
        return entries.asSequence().filter {
            it.thread == thread && it.batch != batch && it.state == "done" &&
                now - it.at in 0..TTL && it.result.isNotBlank()
        }.map { it to tokens(it.goal).intersect(query).size }
            .filter { it.second >= 2 || (it.second == 1 && tokens(it.first.goal) == query) }
            .sortedByDescending { it.second }.take(2)
            .joinToString("\n") { (item, _) ->
                "历史资料（${java.time.Instant.ofEpochMilli(item.at)}，须重新核验）${item.goal.take(60)}：${item.result.take(180)}"
            }
    }
}
