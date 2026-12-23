/*
 * Copyright (c) 2026 codex go — Sol Next Project (v9.5.0 Native Productivity SuperHub)
 */

package ai.sol.next.core.hyper

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.util.UUID

/**
 * **Sol Next v9.5.0 — Unified Native Productivity SuperHub (`SolSuperHubEngine`)**
 *
 * Unifies Sol Next's core everyday productivity capabilities into ONE zero-bloat native engine:
 * 1. **Persistent Long-Horizon Goal Tracker** (multi-step milestone tracking & persistent local checkpoints)
 * 2. **Local Spark Notes Vault** (instant zero-token offline capture with `#tag` search)
 * 3. **Native Smart Clipboard Intelligence** (zero-token instant URL / Express Tracking / OTP / Translation / Price analyzer)
 * 4. **12 Curated 1-Tap Super Workflows** (Circle-to-Ask Screen Radar, Cross-Platform Price Compare, Deep Research, Morning Brief, etc.)
 */
class SolSuperHubEngine(
    private val dataDir: File? = null,
) {
    @Serializable
    data class GoalItem(
        val id: String,
        val title: String,
        val steps: List<String> = emptyList(),
        val doneSteps: Int = 0,
        val completed: Boolean = false,
        val updatedAtMs: Long = System.currentTimeMillis(),
    )

    @Serializable
    data class SparkNote(
        val id: String,
        val content: String,
        val tags: List<String> = emptyList(),
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    data class SuperWorkflow(
        val id: String,
        val title: String,
        val badge: String,
        val prompt: String,
        val zeroTokenHint: Boolean = false,
        /** "screen_summary" | "screen_translate" | "chat" | "task" | "prefill" */
        val routeKind: String = "task",
    )

    data class ClipboardSuggestion(
        val kind: String,
        val badge: String,
        val summary: String,
        val actionLabel: String,
        val actionPrompt: String,
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    private val _goals = MutableStateFlow(loadGoals())
    val goals: StateFlow<List<GoalItem>> = _goals.asStateFlow()

    private val _notes = MutableStateFlow(loadNotes())
    val notes: StateFlow<List<SparkNote>> = _notes.asStateFlow()

    // ------------------------------------------------------------------ 1. Zero-Token Quick Spark Note Capture

    /**
     * Captures instant spark notes locally with **0 LLM tokens** (e.g. `"记一下：明天3点评审 #工作"`).
     * Returns a confirmation reply if matched, or `null` if the text is not a note capture command.
     */
    fun tryQuickCaptureNote(rawText: String): String? {
        val t = rawText.trim()
        val m = QUICK_NOTE_REGEX.find(t) ?: return null
        val body = m.groupValues[1].trim()
        if (body.length < 2) return null
        val note = addNote(body)
        val tagStr = if (note.tags.isNotEmpty()) "（标签：${note.tags.joinToString(" ")}）" else ""
        return "已极速存入本地灵感闪念盒$tagStr：\n「${note.content}」（离线本地保存）"
    }

    fun deleteNote(noteId: String): Boolean {
        synchronized(lock) {
            val before = _notes.value
            val next = before.filterNot { it.id == noteId }
            if (next.size == before.size) return false
            _notes.value = next
            saveNotesLocked(next)
            return true
        }
    }

    fun addNote(rawContent: String): SparkNote {
        val clean = rawContent.trim().take(1_200)
        val tags = TAG_REGEX.findAll(clean).map { it.value }.distinct().take(6).toList()
        val note = SparkNote(
            id = "n_${UUID.randomUUID().toString().take(8)}",
            content = clean,
            tags = tags,
            createdAtMs = System.currentTimeMillis(),
        )
        synchronized(lock) {
            val next = (listOf(note) + _notes.value).take(200)
            _notes.value = next
            saveNotesLocked(next)
        }
        return note
    }

    fun searchNotes(query: String, limit: Int = 8): List<SparkNote> {
        val q = query.trim().lowercase()
        val all = _notes.value
        if (q.isEmpty()) return all.take(limit)
        return all.filter { n ->
            n.content.lowercase().contains(q) || n.tags.any { it.lowercase().contains(q) }
        }.take(limit)
    }

    // ------------------------------------------------------------------ 2. Persistent Long-Horizon Goals

    fun addGoal(title: String, steps: List<String> = emptyList()): GoalItem {
        val goal = GoalItem(
            id = "g_${UUID.randomUUID().toString().take(8)}",
            title = title.trim().take(120),
            steps = steps.map { it.trim() }.filter { it.isNotEmpty() }.take(12),
            doneSteps = 0,
            completed = false,
            updatedAtMs = System.currentTimeMillis(),
        )
        synchronized(lock) {
            val next = (listOf(goal) + _goals.value).take(40)
            _goals.value = next
            saveGoalsLocked(next)
        }
        return goal
    }

    fun advanceGoal(goalId: String, completed: Boolean? = null): GoalItem? {
        synchronized(lock) {
            var updatedItem: GoalItem? = null
            val next = _goals.value.map { g ->
                if (g.id == goalId || g.title.equals(goalId, ignoreCase = true)) {
                    val nextDone = if (completed == true) g.steps.size.coerceAtLeast(1) else (g.doneSteps + 1).coerceAtMost(g.steps.size.coerceAtLeast(1))
                    val isDone = completed ?: (g.steps.isEmpty() || nextDone >= g.steps.size)
                    g.copy(doneSteps = nextDone, completed = isDone, updatedAtMs = System.currentTimeMillis()).also { updatedItem = it }
                } else g
            }
            if (updatedItem != null) {
                _goals.value = next
                saveGoalsLocked(next)
            }
            return updatedItem
        }
    }

    fun deleteGoal(goalId: String): Boolean {
        synchronized(lock) {
            val before = _goals.value.size
            val next = _goals.value.filterNot { it.id == goalId }
            if (next.size != before) {
                _goals.value = next
                saveGoalsLocked(next)
                return true
            }
            return false
        }
    }

    /** Unified tool handler for `goal_hub` and `spark_notes` inside `SolGroundedAgent`. */
    fun handleGoalTool(args: JsonObject): String {
        val action = (args["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty().ifBlank { "list" }
        val title = (args["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val id = (args["id"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val stepsRaw = (args["steps"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        return when (action) {
            "create", "add" -> {
                if (title.isBlank()) return "ERROR: create 需要 title"
                val steps = stepsRaw.split('|', '\n', ';', '；').map { it.trim() }.filter { it.isNotEmpty() }
                val g = addGoal(title, steps)
                "已创建长期目标 [${g.id}]：${g.title}（子步骤 ${g.steps.size} 项）"
            }
            "advance", "complete", "done" -> {
                val target = id.ifBlank { title }
                val updated = advanceGoal(target, completed = if (action == "complete" || action == "done") true else null)
                    ?: return "未找到目标：$target"
                "目标进度已更新：[${updated.id}] ${updated.title}（${updated.doneSteps}/${updated.steps.size.coerceAtLeast(1)} · ${if (updated.completed) "已完成" else "进行中"}）"
            }
            "delete", "remove" -> if (deleteGoal(id)) "已删除目标 $id" else "未找到目标 $id"
            else -> {
                val list = _goals.value
                if (list.isEmpty()) "当前没有进行中的长期目标。"
                else buildString {
                    appendLine("当前长期目标（共 ${list.size} 项）：")
                    list.take(12).forEach { g ->
                        val mark = if (g.completed) "✓" else "○"
                        appendLine("- $mark [${g.id}] ${g.title} (${g.doneSteps}/${g.steps.size.coerceAtLeast(1)})")
                    }
                }.trim()
            }
        }
    }

    fun handleSparkNotesTool(args: JsonObject): String {
        val action = (args["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty().ifBlank { "search" }
        val content = (args["content"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val query = (args["query"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        return when (action) {
            "add", "save", "capture" -> {
                if (content.isBlank()) return "ERROR: add 需要 content"
                val n = addNote(content)
                "已保存灵感闪念 [${n.id}]：${n.content.take(80)}"
            }
            else -> {
                val hits = searchNotes(query.ifBlank { content })
                if (hits.isEmpty()) "灵感闪念盒暂无匹配记录。"
                else buildString {
                    appendLine("命中 ${hits.size} 条本地闪念：")
                    hits.forEach { n ->
                        val tags = if (n.tags.isNotEmpty()) " ${n.tags.joinToString(" ")}" else ""
                        appendLine("- [${n.id}] ${n.content.take(140)}$tags")
                    }
                }.trim()
            }
        }
    }

    // ------------------------------------------------------------------ Persistence

    private fun goalsFile(): File? = dataDir?.apply { mkdirs() }?.let { File(it, "sol_goals_v1.json") }
    private fun notesFile(): File? = dataDir?.apply { mkdirs() }?.let { File(it, "sol_spark_notes_v1.json") }

    private fun loadGoals(): List<GoalItem> = runCatching {
        val f = goalsFile() ?: return emptyList()
        if (!f.isFile) return emptyList()
        json.decodeFromString<List<GoalItem>>(f.readText())
    }.getOrDefault(emptyList())

    private fun saveGoalsLocked(list: List<GoalItem>) {
        runCatching {
            val f = goalsFile() ?: return
            f.writeText(json.encodeToString(list))
        }
    }

    private fun loadNotes(): List<SparkNote> = runCatching {
        val f = notesFile() ?: return emptyList()
        if (!f.isFile) return emptyList()
        json.decodeFromString<List<SparkNote>>(f.readText())
    }.getOrDefault(emptyList())

    private fun saveNotesLocked(list: List<SparkNote>) {
        runCatching {
            val f = notesFile() ?: return
            f.writeText(json.encodeToString(list))
        }
    }

    companion object {
        private val QUICK_NOTE_REGEX = Regex("""^(?:帮我)?(?:记一下|记个笔记|记一条|存为闪念|写闪念|备忘一下|记个灵感)\s*[:：，,\s]*(.+)$""")
        private val TAG_REGEX = Regex("""#[\u4E00-\u9FFFA-Za-z0-9_]{1,18}""")
        private val URL_REGEX = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)
        private val EXPRESS_REGEX = Regex("""\b(?:SF|YT|ZT|YD|JD|STO|JT|EMS)\d{10,16}\b""", RegexOption.IGNORE_CASE)
        private val OTP_REGEX = Regex("""(?:验证码|校验码|动态码|code)[^\d]{0,8}(\d{4,8})""", RegexOption.IGNORE_CASE)

        /** Zero-token native smart clipboard analyzer. */
        fun analyzeClipboard(rawClipboard: String): ClipboardSuggestion? {
            val text = rawClipboard.trim()
            if (text.length < 4 || text.length > 4_000) return null

            URL_REGEX.find(text)?.let { m ->
                val url = m.value.trimEnd(')', ']', '。', '，', ',')
                return ClipboardSuggestion(
                    kind = "url",
                    badge = "网页链接",
                    summary = url.take(44),
                    actionLabel = "极速精读总结",
                    actionPrompt = "请用无头浏览器极速读取并结构化总结这个网页的核心要点（不要打开手机浏览器 App）：$url",
                )
            }
            EXPRESS_REGEX.find(text)?.let { m ->
                val trackNo = m.value.uppercase()
                return ClipboardSuggestion(
                    kind = "tracking",
                    badge = "快递单号",
                    summary = trackNo,
                    actionLabel = "一键查物流",
                    actionPrompt = "请帮我查询快递单号 $trackNo 的最新物流进度。",
                )
            }
            OTP_REGEX.find(text)?.let { m ->
                val code = m.groupValues[1]
                return ClipboardSuggestion(
                    kind = "otp",
                    badge = "验证码",
                    summary = "验证码 $code",
                    actionLabel = "填入当前页",
                    actionPrompt = "帮我把验证码 $code 填入当前屏幕的验证码输入框。",
                )
            }
            val latinCount = text.count { it in 'a'..'z' || it in 'A'..'Z' }
            if (text.length >= 24 && latinCount * 100 / text.length >= 65) {
                return ClipboardSuggestion(
                    kind = "translate",
                    badge = "英文片段",
                    summary = text.take(44),
                    actionLabel = "精准翻译",
                    actionPrompt = "请将以下内容精准自然地翻译成简体中文：\n$text",
                )
            }
            return ClipboardSuggestion(
                kind = "note",
                badge = "灵感片段",
                summary = text.take(44),
                actionLabel = "存为闪念",
                actionPrompt = "记一下：$text",
            )
        }

        /** 12 Curated 1-Tap Sol Next Native Super Workflows (100% consumer-friendly Chinese, clean routing!). */
        val SUPER_WORKFLOWS: List<SuperWorkflow> = listOf(
            SuperWorkflow("screen_summary", "灵动识屏总结", "极速读屏", "请极速总结当前屏幕重点内容并给出下一步建议。", routeKind = "screen_summary"),
            SuperWorkflow("screen_translate", "一键识屏翻译", "原排版直译", "请识别当前屏幕上的外语内容并精准翻译成简体中文。", routeKind = "screen_translate"),
            SuperWorkflow("screen_todo", "识屏提取待办", "直存长期目标", "请从当前屏幕提取所有日程、截止时间与待办事项，并存入我的长期目标列表。", routeKind = "task"),
            SuperWorkflow("price_compare", "全网多源比价", "多路协同", "请帮我多平台对比当前商品的最低价、优惠券与避坑要点：", routeKind = "prefill"),
            SuperWorkflow("deep_research", "并行深度调研", "多维并发", "请从多维度同步调研并输出带结论的结构化报告：", routeKind = "prefill"),
            SuperWorkflow("web_digest", "网页极速精读", "毫秒直读", "请直接读取并输出 3 句核心结论与关键数据：", routeKind = "prefill"),
            SuperWorkflow("takeout_save", "外卖找最省", "智能选店", "帮我对比美团和饿了么附近评分最高、券后最划算的外卖并整理推荐。", routeKind = "task"),
            SuperWorkflow("morning_brief", "早安极速简报", "一键总览", "请帮我汇总今天的待办目标、最近灵感闪念与当前手机状态，输出 30 秒极速早报。", routeKind = "chat"),
            SuperWorkflow("meeting_minutes", "会议纪要整理", "结构化输出", "请帮我把刚记录的内容整理为标准会议纪要（结论 / 负责人 / 行动项）：", routeKind = "prefill"),
            SuperWorkflow("fact_check", "防坑真伪核查", "多源核验", "请帮我核查当前屏幕内容或商品宣传的真实性、常见避坑点与真实口碑。", routeKind = "task"),
            SuperWorkflow("popup_clean", "一键清屏弹窗", "秒级自愈", "立即帮我清理当前屏幕上的广告、升级和促销弹窗。", zeroTokenHint = true, routeKind = "task"),
            SuperWorkflow("spark_capture", "速记灵感闪念", "离线速记", "记一下：", zeroTokenHint = true, routeKind = "prefill"),
        )
    }
}
