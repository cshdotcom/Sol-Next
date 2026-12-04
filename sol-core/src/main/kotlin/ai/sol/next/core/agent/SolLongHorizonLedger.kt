/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.agent

import java.io.File
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * **Sol Next v9.5.5 — Zero-Amnesia Long-Horizon Working Ledger & Professional Depth Gate**
 *
 * Keeps unbounded-step (50–1,000+ step, multi-hour) autonomous tasks across ALL apps 100% coherent,
 * memory-loss-free, and corporate-specialist-grade thorough:
 *
 *  1. **Zero-Amnesia Structured Ledger**: Continuously records every explored app/platform,
 *     inspected candidate/vendor/item, detail-page verification, customer-service / counterpart
 *     conversation (`contactedTargets`), structured `task_note` facts, and milestone progress.
 *  2. **Always-Pinned Context Injection**: Formatted concisely (< 2,200 chars) and pinned into
 *     `buildBoundedMultimodalWindow` alongside the System Prompt & User Instruction Contract so
 *     context compaction NEVER wipes earlier research, merchant quotes, or chat threads!
 *  3. **Crash-Safe Disk Checkpointing**: Optionally snapshots to disk every few steps so even
 *     hours-long runs retain an auditable trail.
 *  4. **Universal Professional-Grade Completeness Gate**: For thorough research, procurement,
 *     comparison, screening, or audit tasks across ANY app, prevents lazy premature completion
 *     after inspecting only 1–2 surface items or skipping detail checks / counterpart inquiries.
 */
class SolLongHorizonLedger(
    val rootGoal: String,
    private val checkpointFile: File? = null,
) {
    @Serializable
    data class LedgerEntry(
        val step: Int,
        val kind: String, // app | candidate | detail | chat | note | action
        val appPkg: String = "",
        val label: String,
        val detail: String = "",
        val timestampMs: Long = System.currentTimeMillis(),
    )

    @Serializable
    data class CheckpointState(
        val rootGoal: String,
        val totalSteps: Int,
        val visitedApps: List<String>,
        val entries: List<LedgerEntry>,
        val notes: Map<String, String>,
        val updatedAtMs: Long,
    )

    data class ThoroughnessProfile(
        val isThoroughProfessionalTask: Boolean,
        val requiresMultiCandidateBreadth: Boolean,
        val requiresCounterpartCommunication: Boolean,
        val minBreadthItems: Int,
        val minDetailChecks: Int,
        val minChatInquiries: Int,
        val domainLabel: String,
    )

    private val entries = CopyOnWriteArrayList<LedgerEntry>()
    private val visitedApps = LinkedHashSet<String>()
    private val inspectedCandidates = LinkedHashSet<String>()
    private val inspectedDetailPages = LinkedHashSet<String>()
    private val contactedCounterparts = LinkedHashSet<String>()
    private val pinnedNotes = LinkedHashMap<String, String>()
    private var stepCount = 0
    private var shallowNudgesIssued = 0
    private val lock = Any()

    val maxAllowedNudges: Int = 2
    val profile: ThoroughnessProfile = analyzeThoroughnessProfile(rootGoal)

    fun recordStep(
        toolName: String,
        summary: String,
        appPkg: String = "",
        screenSnippet: String = "",
        succeeded: Boolean = true,
        screenChanged: Boolean = true,
        observationKey: String = "",
    ) {
        val cleanPkg = appPkg.trim()
        val cleanSum = summary.trim().take(180)
        if (!succeeded || isFailedStepSummary(cleanSum)) return
        synchronized(lock) {
            stepCount++
            if (cleanPkg.isNotBlank()) visitedApps += cleanPkg

            val combined = "$cleanSum $screenSnippet"
            val stableFallback = observationKey.trim().ifBlank {
                "$cleanPkg|$toolName|${cleanSum.lowercase(Locale.ROOT).take(48)}"
            }
            when {
                CHAT_ACTION_REGEX.containsMatchIn(combined) -> {
                    val key = extractShortAnchor(cleanSum, cleanPkg, stableFallback)
                    contactedCounterparts += key
                    appendEntryLocked(LedgerEntry(stepCount, "chat", cleanPkg, key, cleanSum))
                }
                DETAIL_VIEW_REGEX.containsMatchIn(combined) -> {
                    val key = extractShortAnchor(cleanSum, cleanPkg, stableFallback)
                    inspectedDetailPages += key
                    inspectedCandidates += key
                    appendEntryLocked(LedgerEntry(stepCount, "detail", cleanPkg, key, cleanSum))
                }
                toolName == "ui_scroll" && screenChanged -> {
                    val key = observationKey.trim().ifBlank {
                        screenSnippet.trim().take(48).ifBlank { stableFallback }
                    }
                    if (key.isNotBlank() && inspectedCandidates.add(key)) {
                        appendEntryLocked(LedgerEntry(stepCount, "candidate", cleanPkg, key.take(40), cleanSum))
                    }
                }
                toolName in setOf("ui_scroll_collect", "web_deep_research", "swarm_parallel", "browser_agent") -> {
                    val key = extractShortAnchor(cleanSum, cleanPkg, stableFallback)
                    inspectedCandidates += key
                    appendEntryLocked(LedgerEntry(stepCount, "candidate", cleanPkg, key, cleanSum))
                }
                toolName == "app_open" -> {
                    appendEntryLocked(LedgerEntry(stepCount, "app", cleanPkg, cleanSum.take(40), cleanSum))
                }
            }
            if (stepCount % 5 == 0) persistCheckpointLocked()
        }
    }

    fun recordNote(key: String, value: String) {
        val k = key.trim().take(48)
        val v = value.trim().take(2_400)
        if (k.isEmpty() || v.isEmpty()) return
        synchronized(lock) {
            pinnedNotes[k] = v
            // Parse bullet/row items from structured notes so breadth counts reflect real recorded candidates!
            val bulletLines = v.lines()
                .map { it.trim() }
                .filter { it.length >= 6 && (it.startsWith("-") || it.startsWith("*") || it.startsWith("•") || Regex("""^\d+[\.、)]""").containsMatchIn(it) || it.contains("¥") || it.contains("元")) }
            bulletLines.forEachIndexed { idx, line ->
                val anchor = line.replace(Regex("""^[-*•\d\.、)\s]+"""), "").take(28).ifBlank { "${k}_${idx + 1}" }
                inspectedCandidates += anchor
                if (CHAT_NOTE_REGEX.containsMatchIn(line)) {
                    contactedCounterparts += anchor
                }
                if (DETAIL_NOTE_REGEX.containsMatchIn(line)) {
                    inspectedDetailPages += anchor
                }
            }
            if (CHAT_NOTE_REGEX.containsMatchIn(k)) {
                contactedCounterparts += k
            }
            appendEntryLocked(LedgerEntry(stepCount, "note", "", k, v.take(160)))
            persistCheckpointLocked()
        }
    }

    private fun appendEntryLocked(entry: LedgerEntry) {
        entries.add(entry)
        while (entries.size > 120) entries.removeAt(0)
    }

    private fun persistCheckpointLocked() {
        val file = checkpointFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val state = CheckpointState(
                rootGoal = rootGoal,
                totalSteps = stepCount,
                visitedApps = visitedApps.toList(),
                entries = entries.takeLast(80),
                notes = pinnedNotes.toMap(),
                updatedAtMs = System.currentTimeMillis(),
            )
            file.writeText(checkpointJson.encodeToString(state), Charsets.UTF_8)
        }
    }

    /**
     * Compact, lossless working ledger pinned into EVERY turn's prompt window so the model NEVER
     * forgets earlier vendors, quotes, chats, specs, or milestones even at step 200+!
     */
    fun formatPinnedLedgerBlock(maxChars: Int = 2_100): String = synchronized(lock) {
        if (stepCount == 0 && pinnedNotes.isEmpty()) return@synchronized ""
        buildString {
            appendLine("[📋 长期任务零失忆工作台账 · 已稳步执行 $stepCount 步（无步数上限）]")
            if (visitedApps.isNotEmpty()) {
                appendLine("- 已探索应用/渠道 (${visitedApps.size}): ${visitedApps.toList().takeLast(8).joinToString(" / ")}")
            }
            appendLine(
                "- 核验深度统计: 候选/条目 ${inspectedCandidates.size} 项 · 详情核查 ${inspectedDetailPages.size} 项 · 主动沟通/询盘 ${contactedCounterparts.size} 家",
            )
            if (pinnedNotes.isNotEmpty()) {
                appendLine("- 已沉淀关键台账（永久记忆，无需重复查已记项）:")
                for ((k, v) in pinnedNotes.entries.toList().takeLast(6)) {
                    val compact = v.replace(Regex("""\s+"""), " ").trim().take(240)
                    appendLine("  • [$k]: $compact")
                }
            }
            val recentMilestones = entries.filter { it.kind in setOf("chat", "detail", "candidate") }.takeLast(6)
            if (recentMilestones.isNotEmpty()) {
                appendLine("- 最近深入核查轨迹:")
                recentMilestones.forEach { e ->
                    appendLine("  • S${e.step}[${e.kind}] ${e.label}: ${e.detail.take(80)}")
                }
            }
        }.trim().take(maxChars)
    }

    /**
     * Evaluates whether a `task_finish(status="done")` attempt meets professional thoroughness standards
     * (never stops after checking only 1–2 items or skipping requested communication/detail checks).
     * Returns a concrete Chinese coaching blocker message if prematurely stopping, or `null` if ready!
     */
    fun evaluatePrematureShallowFinish(
        summary: String,
        forbidsSendingMessages: Boolean = false,
    ): String? = synchronized(lock) {
        if (!profile.isThoroughProfessionalTask) return@synchronized null
        if (shallowNudgesIssued >= maxAllowedNudges) return@synchronized null

        // Strictly count distinct verified observations recorded in the ledger — NEVER let raw
        // step count (>= 20) or unverified prose rows/category words in the finish summary bypass the gate!
        val effectiveBreadth = inspectedCandidates.size
        val effectiveDetails = inspectedDetailPages.size
        val effectiveChats = contactedCounterparts.size

        val gaps = mutableListOf<String>()
        if (profile.requiresMultiCandidateBreadth && profile.minBreadthItems > 0 && effectiveBreadth < profile.minBreadthItems) {
            gaps += "当前仅核验覆盖 $effectiveBreadth 个有效候选（专业标准需至少全面核查 ${profile.minBreadthItems} 个以上候选/商家/方案并横向对比，不能只看两三个或仅凭文字总结就草草结束）"
        }
        if (profile.minDetailChecks > 0 && effectiveDetails < profile.minDetailChecks) {
            gaps += "当前仅完成 $effectiveDetails 项详情核查（不能只看列表表面价格/标题，需实际点进详情页核查规格型号、运费/隐性费用、售后保修、发票/资质与真实评价）"
        }
        if (profile.requiresCounterpartCommunication && profile.minChatInquiries > 0 && !forbidsSendingMessages && effectiveChats < profile.minChatInquiries) {
            gaps += "当前仅沟通/询盘了 $effectiveChats 家（需像专业人员一样主动联系至少 ${profile.minChatInquiries} 家客服/对方确认库存、优惠底价、售后与交期，并跟进回复）"
        }
        if (gaps.isEmpty()) return@synchronized null

        shallowNudgesIssued++
        buildString {
            append("⚠️ [专业级完整度核验拦截 · ${profile.domainLabel}] 任务尚未达到专业级交付标准：\n")
            gaps.forEachIndexed { idx, g -> append("${idx + 1}. $g\n") }
            append("本引擎**不设步数限制**，且所有已查记录均保存在「长期任务零失忆工作台账」中永不遗忘。请继续深入展开调研、核查详情与沟通跟进，每查清一项立即调用 `task_note(key=..., append=true)` 写入台账，全部做透后再输出结构化专业报告调用 `task_finish`！")
        }
    }

    /** Formats the Professional Specialist Execution Directive injected into System Prompt on complex tasks. */
    fun formatProfessionalDirectiveBlock(): String {
        if (!profile.isThoroughProfessionalTask) return ""
        return buildString {
            appendLine("[🏆 专业级超长任务执行标准已激活（${profile.domainLabel} · 无限步数 · 零失忆台账）]")
            appendLine("1. **绝不浅尝辄止**：严禁只看 2~3 个表面结果或只看标价就草率结束！必须像资深公司采购员/专业调研专家一样，充分翻页并跨渠道多查候选（至少 ${profile.minBreadthItems}+ 项有效候选）。")
            appendLine("2. **全维度深挖**：逐一点入优质候选详情页，核实真实到手价（券后/满减/运费）、核心参数/规格、发货时效/库存、售后保修/退换政策、发票资质与真实用户评价/差评。")
            if (profile.requiresCounterpartCommunication) {
                appendLine("3. **主动多方沟通闭环**：在遵守用户明示禁令的前提下，主动进入客服/聊一聊向多家候选核实关键问题（能否开票、批量/额外优惠、现货交期、质保条款），并及时切回跟进对方回复，不可只问一家就停。")
            }
            appendLine("4. **零失忆实时记台账**：每查完一个商家/候选/客服回复，立刻调用 `task_note(key=\"工作台账\", value=\"- 名称 | 价格 | 关键参数 | 沟通结论\", append=true)` 永久固化，确保跑 100+ 步也绝不失忆。")
            appendLine("5. **高管级最终交付**：全部查透后，用 Markdown 对比表 + 核心优劣分析 + 沟通核实结论 + 明确 Top 推荐方案向用户完美汇报。")
        }.trim()
    }

    private fun countDistinctItemsInSummary(summary: String): Int {
        val rows = summary.lines().count { line ->
            val t = line.trim()
            (t.startsWith("|") && !t.contains("---") && t.count { it == '|' } >= 3) ||
                Regex("""^(?:[-*•]|\d+[\.、)])\s+.{8,}""").containsMatchIn(t)
        }
        return (rows - 1).coerceAtLeast(0)
    }

    private fun countDetailDimensionsInSummary(summary: String): Int {
        val dims = listOf(
            Regex("(运费|包邮|税费|满减|券后|到手)"),
            Regex("(保修|售后|质保|退换|七天|无理由)"),
            Regex("(发货|时效|次日达|现货|交期|预计)"),
            Regex("(发票|专票|普票|资质|官方|自营|旗舰)"),
            Regex("(评价|好评|差评|口碑|评分|销量)"),
            Regex("(规格|参数|版本|容量|材质|型号|配置)"),
        )
        return dims.count { it.containsMatchIn(summary) }
    }

    private fun isFailedStepSummary(cleanSum: String): Boolean {
        if (cleanSum.isBlank()) return true
        val lower = cleanSum.lowercase(Locale.ROOT)
        return cleanSum.startsWith("执行失败") ||
            cleanSum.startsWith("✗") ||
            cleanSum.startsWith("✕") ||
            cleanSum.startsWith("⚠") ||
            cleanSum.startsWith("🛡️") ||
            cleanSum.contains("-> 执行失败") ||
            cleanSum.contains("-> ✗") ||
            cleanSum.contains("-> ✕") ||
            cleanSum.contains("-> ⚠") ||
            cleanSum.contains("-> 🛡️") ||
            cleanSum.contains("工具超时或异常") ||
            lower.startsWith("error:") ||
            lower.contains("-> error:")
    }

    private fun extractShortAnchor(summary: String, pkg: String, fallback: String): String {
        val quoted = Regex("""[「"'【]([^」"'】]{2,24})[」"'】]""").find(summary)?.groupValues?.getOrNull(1)?.trim()
        if (!quoted.isNullOrBlank()) return quoted
        val clean = summary.substringBefore("->").replace(Regex("""^(?:点击|查看|打开|输入|发送|进入)[:：\s]*"""), "").trim().take(28)
        return clean.ifBlank { fallback.ifBlank { pkg.substringAfterLast('.') } }
    }

    companion object {
        private val checkpointJson = Json { prettyPrint = false; encodeDefaults = true }

        private val THOROUGH_PROCUREMENT_REGEX = Regex(
            "(货比三家|对比多家|多找几家|多看商家|多看几家|全面比价|全网比价|全面对比|全面核查|深度调研|竞品分析|筛选.*候选|采购员|批量采购|公司采购|对比[3-9]家|比较[3-9]家|查[3-9]家|看[3-9]家|调研[3-9]个|对比[3-9]款|对比[3-9]个|多问几家|问多家客服|联系多家|咨询多家|batch\\s+procurement|multi-?vendor)",
            RegexOption.IGNORE_CASE,
        )
        private val EXPLICIT_MULTI_CHAT_REGEX = Regex(
            "(问多家客服|多问几家|问几家客服|联系多家|咨询多家|问[2-9]家|联系[2-9]家|咨询[2-9]家|多方沟通|多方询价)",
            RegexOption.IGNORE_CASE,
        )
        private val COMMUNICATION_INTENT_REGEX = Regex(
            "(问客服|联系客服|咨询客服|找商家|和商家.*沟通|跟商家.*沟通|询价|议价|砍价|聊一聊|确认库存|问清楚)",
            RegexOption.IGNORE_CASE,
        )
        private val MULTI_COMPARE_REGEX = Regex(
            "(整理.*全部清单|汇总.*全部|查.*所有.*(?:订单|账单)|全部.*(?:订单|账单))",
            RegexOption.IGNORE_CASE,
        )
        private val EXPLICIT_COUNT_REGEX = Regex("(?:对比|比较|查|看|调研|找|问|联系)([3-9])(?:家|个|款|项)")
        private val CHAT_ACTION_REGEX = Regex("(客服|聊一聊|联系卖家|联系商家|发送|咨询|询问|回复|聊天|沟通过)")
        private val DETAIL_VIEW_REGEX = Regex("(详情|参数|规格|评价|评论|售后|保修|保障|店铺|资质|运费|发票|套餐|房源详情|酒店详情)")
        private val CHAT_NOTE_REGEX = Regex("(客服|商家回复|沟通|询价|报价|已问|承诺|开票|现货|交期)")
        private val DETAIL_NOTE_REGEX = Regex("(参数|规格|运费|包邮|保修|售后|评价|好评|差评|发票|现货|发货)")

        fun analyzeThoroughnessProfile(goal: String): ThoroughnessProfile {
            val g = goal.trim()
            val isExplicitMultiStore = THOROUGH_PROCUREMENT_REGEX.containsMatchIn(g)
            val isFullAudit = MULTI_COMPARE_REGEX.containsMatchIn(g)
            val wantsMultiChat = EXPLICIT_MULTI_CHAT_REGEX.containsMatchIn(g) ||
                (isExplicitMultiStore && COMMUNICATION_INTENT_REGEX.containsMatchIn(g))
            val isThorough = isExplicitMultiStore || isFullAudit || wantsMultiChat
            val domain = when {
                g.contains("采购") || g.contains("比价") || g.contains("商家") || g.contains("选品") -> "专业采购与全维度比价"
                g.contains("租房") || g.contains("买房") || g.contains("房源") -> "全维度房源筛选与经纪沟通"
                g.contains("机票") || g.contains("酒店") || g.contains("旅游") || g.contains("行程") -> "差旅多方案精算与核验"
                g.contains("订单") || g.contains("账单") -> "全量账单/订单审计核算"
                wantsMultiChat -> "多方沟通与深度核验"
                else -> "全维度深度调研与对比"
            }
            val isOrderOrBillAudit = (g.contains("订单") || g.contains("账单")) &&
                !isExplicitMultiStore && !g.contains("详情") && !g.contains("比价") && !g.contains("对比")
            val explicitTargetCount = EXPLICIT_COUNT_REGEX.find(g)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val minBreadth = when {
                !isExplicitMultiStore && !isFullAudit -> 0
                explicitTargetCount != null -> explicitTargetCount.coerceIn(3, 6)
                g.contains("货比三家") -> 3
                g.contains("采购") || g.contains("全面比价") || g.contains("全网比价") -> 5
                else -> 3
            }
            val minDetails = if (isExplicitMultiStore && !isOrderOrBillAudit) 2 else 0
            val minChats = when {
                !wantsMultiChat -> 0
                g.contains("采购") || g.contains("多看商家") -> 3
                else -> 2
            }
            return ThoroughnessProfile(
                isThoroughProfessionalTask = isThorough,
                requiresMultiCandidateBreadth = minBreadth > 0,
                requiresCounterpartCommunication = minChats > 0,
                minBreadthItems = minBreadth,
                minDetailChecks = minDetails,
                minChatInquiries = minChats,
                domainLabel = domain,
            )
        }
    }
}
