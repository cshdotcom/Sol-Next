/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.agent

import ai.sol.next.core.graph.SolInstantIntentLauncher
import java.util.Locale

/**
 * Sol Next v9.1.0 — **Autonomous Goal-Graph DAG Planner & Self-Verifying Completion Engine**.
 *
 * Transforms complex multi-step, cross-app, or research+delivery user goals into an explicit
 * ordered milestone DAG tracked across the entire unbounded agent lifecycle:
 *  - Automatically marks milestones `DONE` as soon as concrete screen/tool evidence confirms them.
 *  - Pinpoints the exact `ACTIVE` milestone and escalates strategy (`L1..L4`) whenever stalled.
 *  - Enforces a zero-premature-finish Critic Gate before `task_finish(status="done")` is allowed.
 */
class SolGoalGraphEngine(
    val rootGoal: String,
    clauses: List<String>,
) {
    enum class MilestoneStatus { PENDING, ACTIVE, DONE, BLOCKED }

    data class Milestone(
        val index: Int,
        val description: String,
        val targetApp: String = "",
        val targetPkg: String = "",
        val requiredKeywords: List<String> = emptyList(),
        var status: MilestoneStatus = MilestoneStatus.PENDING,
        var evidence: String = "",
        var roundsSpent: Int = 0,
        val triedRecoveryBranches: MutableList<String> = mutableListOf(),
    )

    val milestones: List<Milestone> = buildMilestones(rootGoal, clauses)

    init {
        milestones.firstOrNull()?.let { it.status = MilestoneStatus.ACTIVE }
    }

    /** Only resume unambiguous milestones recorded by this turn. Notes and proposed
     * steps alone are not evidence of completion. */
    internal fun restoreCompleted(completed: List<String>) {
        if (completed.isEmpty() || !isMultiMilestone()) return
        for (description in completed) {
            val match = milestones.singleOrNull { it.description == description } ?: continue
            match.status = MilestoneStatus.DONE
        }
        activeMilestone()
    }

    fun isMultiMilestone(): Boolean = milestones.size >= 2

    fun completedCount(): Int = milestones.count { it.status == MilestoneStatus.DONE }

    fun activeMilestone(): Milestone? =
        milestones.firstOrNull { it.status == MilestoneStatus.ACTIVE }
            ?: milestones.firstOrNull { it.status == MilestoneStatus.PENDING }?.also { it.status = MilestoneStatus.ACTIVE }

    /**
     * Advances the DAG using live tool outputs, notes, and screen observations.
     * Separates static pre-existing `screenText` from real post-action delta (`diffChanged` +
     * `diffAddedLabels` + `diffStateChanges`) so static keywords on screen NEVER trigger
     * false-positive milestone completion without actual UI mutation or tool confirmation.
     */
    fun observeProgress(
        toolName: String,
        toolArgs: String,
        toolOutput: String,
        toolOk: Boolean,
        currentPkg: String,
        screenText: String,
        notesText: String,
        diffChanged: Boolean = true,
        diffAddedLabels: List<String> = emptyList(),
        diffStateChanges: List<String> = emptyList(),
    ): List<String> {
        if (milestones.isEmpty()) return emptyList()
        val newlyDone = mutableListOf<String>()
        val deltaBlock = buildString {
            if (diffAddedLabels.isNotEmpty()) append(diffAddedLabels.joinToString(" ")).append(' ')
            if (diffStateChanges.isNotEmpty()) append(diffStateChanges.joinToString(" "))
        }
        val actionAndDeltaProof = "$toolName $toolArgs $toolOutput $currentPkg $deltaBlock $notesText".lowercase(Locale.ROOT)
        val fullCombined = "$actionAndDeltaProof $screenText".lowercase(Locale.ROOT)
        val allowMultiAdvance = toolName == "ui_action_chain" || toolName == "sys_action" || toolName == "ui_scroll_collect"
        var nonDeliveryMarkedThisCall = false

        for (m in milestones) {
            if (m.status == MilestoneStatus.DONE) continue
            val isDelivery = isDeliveryMilestone(m.description)
            // Prevent a single UI action (e.g. toggling dark mode ON) from prematurely marking a later
            // sequential milestone (e.g. reverting dark mode OFF) DONE in the very same tool call!
            if (!allowMultiAdvance && nonDeliveryMarkedThisCall && !isDelivery) break

            val isUiMutationTool = toolName in UI_MUTATION_TOOLS
            val satisfied = when {
                !toolOk -> false
                isDelivery -> isDeliverySatisfied(m.description, toolName, toolArgs, toolOutput)
                m.targetPkg.isNotBlank() && m.requiredKeywords.isEmpty() -> {
                    currentPkg.equals(m.targetPkg, ignoreCase = true) ||
                        (toolName == "app_open" && actionAndDeltaProof.contains(m.targetApp.lowercase(Locale.ROOT)))
                }
                else -> {
                    val appOk = m.targetPkg.isBlank() ||
                        currentPkg.equals(m.targetPkg, ignoreCase = true) ||
                        actionAndDeltaProof.contains(m.targetApp.lowercase(Locale.ROOT)) ||
                        actionAndDeltaProof.contains(m.targetPkg.lowercase(Locale.ROOT))
                    // For UI-mutation actions (`ui_click`/`ui_type`/`ui_scroll`...), require an actual
                    // post-action UI diff (`diffChanged`) so zero-change taps never falsely complete milestones;
                    // once `diffChanged == true`, include visible/added `screenText` in `proofSource` so
                    // achieved milestones reliably transition to `DONE` instead of triggering bogus rejections!
                    val proofSource = if (isUiMutationTool && !diffChanged) {
                        ""
                    } else {
                        fullCombined
                    }
                    val kwOk = if (proofSource.isEmpty()) {
                        false
                    } else {
                        m.requiredKeywords.isEmpty() ||
                            m.requiredKeywords.any { matchesKeywordWithSynonyms(it, proofSource) }
                    }
                    val realToolAction = toolName in VERIFYING_TOOLS
                    appOk && kwOk && realToolAction
                }
            }
            if (satisfied) {
                m.status = MilestoneStatus.DONE
                m.evidence = "$toolName(${toolArgs.take(24)}) -> ${toolOutput.lineSequence().firstOrNull().orEmpty().take(48)}"
                newlyDone += m.description
                if (!isDelivery) nonDeliveryMarkedThisCall = true
            }
        }

        // Advance active pointer to first remaining pending milestone
        val next = milestones.firstOrNull { it.status != MilestoneStatus.DONE }
        if (next != null) {
            if (next.status == MilestoneStatus.PENDING) {
                next.status = MilestoneStatus.ACTIVE
            } else if (next.status == MilestoneStatus.ACTIVE && newlyDone.isEmpty()) {
                next.roundsSpent++
            }
        }
        return newlyDone
    }

    /** Records an attempted recovery branch for the active milestone so ToT escalation never repeats failed strategies. */
    fun markRecoveryBranchTried(branchId: String) {
        val active = activeMilestone() ?: return
        if (branchId.isNotBlank() && branchId !in active.triedRecoveryBranches) {
            active.triedRecoveryBranches += branchId
        }
    }

    /** Picks the next untried Tree-of-Thought recovery branch for the active milestone. */
    fun nextUntriedRecoveryBranch(): String {
        val active = activeMilestone() ?: return RECOVERY_BRANCH_ORDER.first()
        return RECOVERY_BRANCH_ORDER.firstOrNull { it !in active.triedRecoveryBranches } ?: "NEED_USER_OR_REPLAN"
    }

    /**
     * Critic Gate invoked right before `task_finish(status="done")`.
     * Returns the first genuinely unverified milestone if any remain, or `null` when all milestones have proof.
     */
    fun findFirstUnverifiedMilestone(finalSummary: String, finalEvidence: String, notesText: String): Milestone? {
        if (milestones.size < 2) return null
        val proof = "$finalSummary $finalEvidence $notesText".lowercase(Locale.ROOT)
        val observedProof = "$finalEvidence $notesText".lowercase(Locale.ROOT)
        for (m in milestones) {
            if (m.status == MilestoneStatus.DONE) continue
            // Never allow summary text alone to bypass an unexecuted delivery milestone (Feishu/WeChat/Export/Schedule)
            if (isDeliveryMilestone(m.description)) return m
            // Allow final summary/evidence to satisfy pure aggregation/summary/comparison clauses
            val isSynthesisClause = SYNTHESIS_CLAUSE_REGEX.containsMatchIn(m.description)
            if (isSynthesisClause && proof.length >= 32) {
                val kwHit = m.requiredKeywords.isEmpty() || m.requiredKeywords.any { matchesKeywordWithSynonyms(it, proof) }
                if (kwHit) {
                    m.status = MilestoneStatus.DONE
                    m.evidence = "final_report_verified"
                    continue
                }
            }
            // Also avoid false-positive verification loops when a non-app UI modifier clause (e.g. "按销量排序")
            // is explicitly corroborated in observed evidence/notes (using synonym matching, e.g. "销量" for "排序")!
            if (m.targetPkg.isBlank() && m.requiredKeywords.isNotEmpty() &&
                observedProof.length >= 6 &&
                m.requiredKeywords.any { matchesKeywordWithSynonyms(it, observedProof) }
            ) {
                m.status = MilestoneStatus.DONE
                m.evidence = "observed_evidence_verified"
                continue
            }
            // Descriptive narrative clauses without an app target or tracked action keyword
            // (e.g. "去北京天安门玩", "然后在那住一晚", "无锡到太湖") must not deadlock final report delivery
            // once the final summary/evidence/notes substantively covers their entity bigrams!
            if (m.targetPkg.isBlank() && m.requiredKeywords.isEmpty() && proof.length >= 36) {
                val normalizedProof = normalizeChineseDigits(proof)
                val normalizedDesc = normalizeChineseDigits(m.description.lowercase(Locale.ROOT))
                val contentTokens = buildList {
                    Regex("""[\p{IsHan}0-9]+""").findAll(normalizedDesc).forEach { run ->
                        val s = run.value
                        if (s.length == 2) {
                            if (s !in DESCRIPTIVE_STOP_TOKENS) add(s)
                        } else if (s.length > 2) {
                            for (i in 0..(s.length - 2)) {
                                val bg = s.substring(i, i + 2)
                                if (bg !in DESCRIPTIVE_STOP_TOKENS) add(bg)
                            }
                        }
                    }
                    Regex("""[a-z]{3,}""").findAll(normalizedDesc).forEach { run ->
                        if (run.value !in DESCRIPTIVE_STOP_TOKENS) add(run.value)
                    }
                }
                val coveredByProof = contentTokens.isEmpty() || contentTokens.any { normalizedProof.contains(it) }
                if (coveredByProof) {
                    m.status = MilestoneStatus.DONE
                    m.evidence = "narrative_clause_covered"
                    continue
                }
            }
            return m
        }
        return null
    }

    /** Compact live status block pinned into the agent's sliding context window. */
    fun formatLiveProgressBlock(): String {
        if (milestones.isEmpty()) return ""
        val done = completedCount()
        val active = activeMilestone()
        return buildString {
            append("[🗺️ 目标执行图 ").append(done).append('/').append(milestones.size).appendLine(" 完成]")
            for (m in milestones) {
                val box = when (m.status) {
                    MilestoneStatus.DONE -> "[✓]"
                    MilestoneStatus.ACTIVE -> "[▶]"
                    MilestoneStatus.BLOCKED -> "[!]"
                    MilestoneStatus.PENDING -> "[ ]"
                }
                append("  ").append(m.index).append(". ").append(box).append(' ').append(m.description)
                if (m.status == MilestoneStatus.DONE && m.evidence.isNotBlank()) {
                    append(" (已证)")
                }
                append('\n')
            }
            if (active != null && active.roundsSpent >= 3) {
                val strategy = escalationAdviceFor(active.roundsSpent)
                val nextBranch = nextUntriedRecoveryBranch()
                append("⚡ [阶段升级策略 · 子目标#").append(active.index).append(" · 下一步分支=").append(nextBranch).append("] ").append(strategy)
            }
        }.trimEnd()
    }

    internal fun escalationAdviceFor(roundsSpent: Int): String = when {
        roundsSpent <= 4 ->
            "优先用顶部搜索框、`ui_scroll(find_text=...)` 或 `ui_action_chain` 一次连贯推进，避免单步原地反复点击。"
        roundsSpent <= 7 ->
            "当前界面入口较隐蔽：请立刻尝试 `app_open(query=...)` Deep-Link 直达、`sys_action` 系统直通、`web_deep_research` 免开浏览器直查，或 `ui_inspect(mode=\"crop\")` 局部放大精校！"
        else ->
            "已多轮尝试同一子目标：请先退回上级/主页重进目标页，或核对是否遇到登录/验证码拦截（如确需人工介入立即调用 task_finish(status=\"need_user\")）。"
    }

    companion object {
        private val UI_MUTATION_TOOLS = setOf(
            "ui_click", "ui_action_chain", "ui_tap_sequence", "ui_type", "ui_scroll", "ui_gesture",
        )

        private val RECOVERY_BRANCH_ORDER = listOf(
            "SEARCH_BAR",
            "SCROLL_FIND",
            "DEEP_LINK",
            "BACK_REROUTE",
            "CROP_REFINE",
        )

        private val VERIFYING_TOOLS = setOf(
            "ui_click", "ui_action_chain", "ui_tap_sequence", "ui_type", "ui_scroll", "ui_scroll_collect", "ui_gesture",
            "app_open", "sys_action", "ui_render_card", "connector_plugin", "mcp_a2a_call",
            "web_deep_research", "compute_engine", "frontier_council",
            "schedule_automation", "generate_mini_app", "device_clipboard_file",
            "task_report_query", "task_note", "phone_call", "jcc_skill_plan", "realtime_play",
        )

        private val DELIVERY_CLAUSE_REGEX = Regex(
            """(发到飞书|推到飞书|推送到飞书|推给飞书|发到企微|推到企微|发送给|发微信|发给|转发给|导出|保存文件|设为定时|每天.*自动|定时任务)""",
        )

        private val DELIVERY_PUSH_FEISHU_REGEX = Regex("""(飞书|lark)""", RegexOption.IGNORE_CASE)
        private val DELIVERY_PUSH_CHAT_REGEX = Regex("""(发送给|发微信|发给|转发给|企微|企业微信|微信)""")
        private val DELIVERY_EXPORT_REGEX = Regex("""(导出|保存文件)""")
        private val DELIVERY_SCHEDULE_REGEX = Regex("""(设为定时|每天.*自动|定时任务)""")

        private val SYNTHESIS_CLAUSE_REGEX = Regex(
            """(对比|比价|汇总|统计|分类|总结|整理|计算|求总|总计|分析)""",
        )

        private val DESCRIPTIVE_STOP_TOKENS = setOf(
            "然后", "再去", "回到", "出发", "帮我", "规划", "一下", "一个", "那里", "地方", "晚上", "当天",
            "来回", "不是", "也要", "都要", "的话", "这个", "那个", "在那", "再从", "然后", "and", "the", "then",
        )

        private fun normalizeChineseDigits(raw: String): String = raw
            .replace('一', '1')
            .replace('两', '2')
            .replace('二', '2')
            .replace('三', '3')
            .replace('四', '4')
            .replace('五', '5')
            .replace('六', '6')
            .replace('七', '7')
            .replace('八', '8')
            .replace('九', '9')

        private val TRACKED_KEYWORDS = listOf(
            "电量", "电池", "存储", "内存", "蓝牙", "深色", "亮度", "音量", "闹钟", "倒计时",
            "日程", "联系人", "搜索", "发送", "恢复", "飞书", "微信", "企微", "对比", "比价", "汇总",
            "统计", "分类", "筛选", "排序", "收藏", "点赞", "评论", "关注", "加购", "下单",
            "预约", "订座", "翻译", "保存", "导出", "删除", "定时", "小应用", "剪贴板", "研究", "调研",
        )

        private val KEYWORD_SYNONYMS: Map<String, List<String>> = mapOf(
            "排序" to listOf("排序", "销量", "综合", "价格", "好评", "由低到高", "由高到低", "升序", "降序"),
            "深色" to listOf("深色", "暗黑", "夜间", "dark"),
            "电量" to listOf("电量", "电池", "%", "续航", "充电", "battery"),
            "电池" to listOf("电池", "电量", "%", "续航", "battery"),
            "存储" to listOf("存储", "空间", "容量", "gb", "tb", "storage"),
            "内存" to listOf("内存", "ram", "运行内存", "memory"),
            "加购" to listOf("加购", "加入购物车", "购物车"),
            "恢复" to listOf("恢复", "还原", "改回", "切回", "已关闭", "已还原"),
            "比价" to listOf("比价", "对比", "便宜", "最低", "¥", "元"),
            "对比" to listOf("对比", "比价", "差异", "更便宜", "价格"),
            "汇总" to listOf("汇总", "总计", "合计", "共计", "一共", "总结"),
            "统计" to listOf("统计", "总计", "合计", "共计", "一共", "笔", "件"),
            "筛选" to listOf("筛选", "过滤", "条件", "只看"),
            "点赞" to listOf("点赞", "已赞", "赞"),
            "收藏" to listOf("收藏", "已收藏"),
            "关注" to listOf("关注", "已关注"),
            "预约" to listOf("预约", "订座", "排队", "已预约"),
            "订座" to listOf("订座", "预约", "已订座"),
        )

        internal fun matchesKeywordWithSynonyms(keyword: String, lowerProof: String): Boolean {
            val k = keyword.lowercase(Locale.ROOT)
            if (lowerProof.contains(k)) return true
            val syns = KEYWORD_SYNONYMS[keyword] ?: return false
            return syns.any { lowerProof.contains(it.lowercase(Locale.ROOT)) }
        }

        private fun isDeliveryMilestone(desc: String): Boolean =
            DELIVERY_CLAUSE_REGEX.containsMatchIn(desc)

        private fun isDeliverySatisfied(
            desc: String,
            toolName: String,
            toolArgs: String,
            toolOutput: String,
        ): Boolean {
            val okPrefix = toolOutput.startsWith("✓") || toolOutput.startsWith("⚡")
            val argsLower = toolArgs.lowercase(Locale.ROOT)
            val outLower = toolOutput.lowercase(Locale.ROOT)
            return when {
                DELIVERY_PUSH_FEISHU_REGEX.containsMatchIn(desc) ->
                    toolName == "connector_plugin" && okPrefix &&
                        (argsLower.contains("飞书") || argsLower.contains("feishu") || argsLower.contains("lark") || argsLower.contains("all") || outLower.contains("飞书"))
                DELIVERY_EXPORT_REGEX.containsMatchIn(desc) ->
                    toolName == "device_clipboard_file" && okPrefix
                DELIVERY_SCHEDULE_REGEX.containsMatchIn(desc) ->
                    toolName == "schedule_automation" && okPrefix
                DELIVERY_PUSH_CHAT_REGEX.containsMatchIn(desc) -> {
                    val pushedPlugin = toolName == "connector_plugin" && okPrefix
                    val sentUi = toolName in setOf("ui_click", "ui_action_chain") &&
                        (toolArgs.contains("发送") || toolOutput.contains("发送") || toolOutput.contains("已核对新消息"))
                    val sentType = toolName == "ui_type" && toolArgs.contains("↵") && okPrefix
                    pushedPlugin || sentUi || sentType
                }
                else -> {
                    (toolName == "connector_plugin" && okPrefix) ||
                        (toolName == "device_clipboard_file" && okPrefix) ||
                        (toolName == "schedule_automation" && okPrefix)
                }
            }
        }

        private fun buildMilestones(rootGoal: String, clauses: List<String>): List<Milestone> {
            val rawList = if (clauses.size >= 2) clauses.take(8) else listOf(rootGoal.trim()).filter { it.isNotBlank() }
            return rawList.mapIndexed { idx, text ->
                val app = SolInstantIntentLauncher.leadingApp(text, requireVerb = false)
                val kws = TRACKED_KEYWORDS.filter { text.contains(it) }
                Milestone(
                    index = idx + 1,
                    description = text.take(64),
                    targetApp = app?.canonical.orEmpty(),
                    targetPkg = app?.pkg.orEmpty(),
                    requiredKeywords = kws,
                )
            }
        }
    }
}
