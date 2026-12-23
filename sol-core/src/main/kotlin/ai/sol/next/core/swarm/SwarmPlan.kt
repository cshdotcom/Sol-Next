package ai.sol.next.core.swarm

import ai.sol.next.core.graph.ExecutionPolicy
import ai.sol.next.core.graph.PlanDependencies
import ai.sol.next.core.graph.SolMultiTaskSplitter
import ai.sol.next.core.privacy.SolPrivacyRedactor
import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
enum class Role(val title: String, val model: Boolean = false) {
    PHONE("手机"), CALCULATE("计算"), SUM("合计"),
    ANALYST("分析", true), CRITIC("复核", true), EDITOR("合成", true)
}

@Serializable
enum class Phase(val title: String) {
    READY("待执行"), RUNNING("执行中"), REVIEW("待审阅"), VERIFIED("已核验"),
    FAILED("未通过"), UNKNOWN("结果未知")
}

@Serializable
data class Assignment(val id: Int, val role: Role, val instruction: String, val after: List<Int>)

@Serializable
data class Record(
    val task: Assignment,
    val phase: Phase = Phase.READY,
    val attempts: Int = 0,
    val result: String = "",
    val note: String = "",
    val source: String = "",
    val at: Long = 0,
    val tokens: Long? = null,
)

@Serializable
data class Limits(val workers: Int = 3, val requests: Int = 6, val outputTokens: Int = 1024) {
    init {
        require(workers in 1..8 && requests in 0..256 && outputTokens in 128..4096)
    }
}

/** One approved graph. Source IDs are one-based and always refer backwards. */
@Serializable
data class Work(
    val input: String,
    val rows: List<Record>,
    val limits: Limits,
    val id: String = UUID.randomUUID().toString(),
    val reserved: Int = 0,
    val approved: Boolean = false,
    val stopped: Boolean = false,
    val delivered: Boolean = false,
    val revision: Int = 1,
    val archiving: Boolean = false,
    val archive: String = "",
) {
    init {
        require(rows.size in 1..128 && reserved in 0..limits.requests && revision >= 1)
        rows.forEachIndexed { index, row ->
            val item = row.task
            require(item.id == index + 1 && item.after.all { it in 1..index } &&
                item.after.distinct() == item.after && item.instruction.isNotBlank())
            if (row.phase == Phase.VERIFIED || row.phase == Phase.REVIEW) {
                require(row.result.isNotBlank() && row.at > 0 && row.source.isNotBlank())
                require(item.after.all { rows[it - 1].phase == Phase.VERIFIED })
            }
        }
        require(!delivered || complete)
    }

    val complete get() = rows.all { it.phase == Phase.VERIFIED }
    val active get() = rows.count { it.phase == Phase.RUNNING }
    val modelCount get() = rows.count { it.task.role.model }
    val verified get() = rows.count { it.phase == Phase.VERIFIED }
    val reviewedContext get() = rows.any { it.task.role.model && it.task.after.isNotEmpty() }
    val requiredCalls get() = rows.count { it.phase == Phase.READY && it.task.role.model }
    val canRun get() = rows.any { it.phase == Phase.READY && eligible(it.task) }
    fun predecessors(task: Assignment) = task.after.map { rows[it - 1] }
    fun eligible(task: Assignment) = predecessors(task).all { it.phase == Phase.VERIFIED }
    fun replace(row: Record) = copy(rows = rows.toMutableList().also { it[row.task.id - 1] = row })

    /** A change invalidates the dependent suffix of the graph, not unrelated completed branches. */
    fun revise(raw: String, budget: Limits): Work {
        require(active == 0)
        val next = SwarmPlan.draft(raw, budget)
        val reused = mutableSetOf<Int>()
        val updated = next.rows.map { fresh ->
            val task = fresh.task
            val previous = rows.getOrNull(task.id - 1)
            if (previous != null && previous.task == task && task.after.all { it in reused }) {
                reused += task.id
                previous
            } else fresh
        }
        require(budget.requests >= reserved) { "新预算不得低于已预留的 $reserved 次。" }
        return next.copy(rows = updated, revision = revision + 1, reserved = reserved, id = id)
    }

    fun review(id: Int, accept: Boolean): Work {
        val row = rows[id - 1]
        require(active == 0 && row.phase == Phase.REVIEW)
        return replace(row.copy(
            phase = if (accept) Phase.VERIFIED else Phase.FAILED,
            note = if (accept) "用户已审阅" else "未采纳，可修改后重算",
        ))
    }

    fun retry(id: Int): Work {
        val row = rows[id - 1]
        require(active == 0 && row.phase == Phase.FAILED)
        return replace(Record(row.task, attempts = row.attempts)).copy(approved = false)
    }

    /** Never infer success from an interrupted request or silently replay it on launch. */
    fun interrupted(): Work = copy(stopped = true, rows = rows.map {
        if (it.phase != Phase.RUNNING) it else it.copy(
            phase = if (it.task.role == Role.PHONE) Phase.UNKNOWN else Phase.FAILED,
            note = if (it.task.role == Role.PHONE) "请回到会话核对，未自动重发。" else "执行中断，未自动重试。",
        )
    })

    fun report(): String = buildString {
        appendLine("Sol Next · 协作记录  $id · v$revision")
        appendLine("已核验 $verified / " + rows.size + when {
            delivered -> " · 已审阅交付"
            complete -> " · 待最终审阅"
            else -> " · 未完成"
        })
        appendLine("模型步骤已预留 $reserved / " + limits.requests + " 次 · 单次请求上限 " + limits.outputTokens + " 输出 token")
        rows.forEach { row ->
            val task = row.task
            appendLine()
            appendLine("#" + task.id + " · " + task.role.title + " · " + row.phase.title + " · 尝试 " + row.attempts)
            appendLine(task.instruction)
            if (task.after.isNotEmpty()) appendLine("来自：" + task.after.joinToString { "#$it" })
            if (row.source.isNotBlank()) appendLine("来源：" + row.source + " · " + java.util.Date(row.at))
            if (task.role.model && row.attempts > 0) appendLine("本次模型 Token：" + (row.tokens?.toString() ?: "未知"))
            if (row.note.isNotEmpty()) appendLine(row.note)
            if (row.result.isNotEmpty()) appendLine(row.result)
        }
    }
}

object SwarmPlan {
    private val command = Regex("""^(手机|计算|分析|复核|合成|phone|calc|analyze|review|synthesize)[:：]\s*(.+)$""", RegexOption.IGNORE_CASE)
    private val sequence = Regex("""[，,。；;]\s*(?:然后|接着|最后|再(?=计算|合成|汇总|复核|打开)|then\b)\s*""", RegexOption.IGNORE_CASE)
    private val phone = Regex("""^(?:请帮我|请|帮我|please\s+)?(?:打开|启动|读屏|读取页面|open\s+|launch\s+|read screen)""", RegexOption.IGNORE_CASE)
    private val arithmetic = Regex("""[0-9.+\-×*/÷() \t]+""")
    private val summary = Regex("""^(?:汇总|合并|总结|整理成|综合|synthesize|summari[sz]e)""", RegexOption.IGNORE_CASE)

    /** No model calls, device actions, or hidden prompts during planning. */
    fun draft(raw: String, limits: Limits = Limits()): Work {
        val input = raw.trim()
        require(input.length in 1..32768) { "请输入任务，总长度不超过 32768 字。" }
        require(SolPrivacyRedactor.redact(input) == input) { "请先移除密码、密钥或验证码等敏感信息。" }
        val lines = input.lines().filter { it.isNotBlank() }.flatMap { line ->
            sequence.split(line).mapIndexed { i, part ->
                if (i == 0 || part.trimStart().startsWith("[after:", true)) part
                else "[after:all] $part"
            }
        }
        require(lines.size <= 128) { "本次超过 128 项，请分批执行。没有截断任务。" }
        val draft = PlanDependencies.compile(lines, independent = true)
        require(draft.valid) { "检查第 " + draft.invalidLine + " 项的前置编号，只能引用已有的步骤。" }
        val tasks = draft.steps.mapIndexed { index, step ->
            val text = step.instruction
            val match = command.matchEntire(text)
            val content = match?.groupValues?.get(2)?.trim() ?: text
            require(content.isNotBlank() && content.length <= 4096) { "单项内容应为 1 至 4096 字。" }
            val role = when (match?.groupValues?.get(1)?.lowercase()) {
                "手机", "phone" -> Role.PHONE
                "计算", "calc" -> Role.CALCULATE
                "复核", "review" -> Role.CRITIC
                "分析", "analyze" -> Role.ANALYST
                "合成", "synthesize" -> Role.EDITOR
                else -> when {
                    text == "合计" || text.equals("sum", true) -> Role.SUM
                    arithmetic.matches(text) && text.any(Char::isDigit) -> Role.CALCULATE
                    phone.containsMatchIn(text) || SolMultiTaskSplitter.concurrentLaunches(text).isNotEmpty() -> Role.PHONE
                    summary.containsMatchIn(text) -> Role.EDITOR
                    else -> Role.ANALYST
                }
            }
            val refs = if (role in setOf(Role.SUM, Role.CRITIC, Role.EDITOR) &&
                !lines[index].trimStart().startsWith("[after:", true)) (1..index).toList()
                else draft.sources(step)
            if (role == Role.SUM) require(refs.isNotEmpty()) { "合计需要至少一个前置计算。" }
            if (role == Role.PHONE) require(!ExecutionPolicy.risky(content)) {
                "涉及提交、外发或购买等操作，请在原会话单独确认。"
            }
            Assignment(index + 1, role, content, refs)
        }.toMutableList()
        // A single unstructured research question gets a draft, an adversarial read and a final edit.
        if (tasks.size == 1 && tasks.first().role == Role.ANALYST && !command.matches(input)) {
            tasks += Assignment(2, Role.CRITIC, "针对原目标复核分析中的假设、缺漏与反例：$input", listOf(1))
            tasks += Assignment(3, Role.EDITOR, "综合分析和复核意见，直接回答：$input", listOf(1, 2))
        }
        return Work(input, tasks.map { Record(it) }, limits)
    }
}
