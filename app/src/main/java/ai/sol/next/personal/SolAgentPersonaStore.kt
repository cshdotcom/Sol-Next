/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.personal

import ai.sol.next.core.privacy.SolPrivacyRedactor
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * Real persistent AI Agents Store (`智能体`) powering Screen 6:
 * - Ships with the 5 signature specialist agents (`工作助理`, `出行助手`, `健康管家`, `投资助手`, `学习助手`)
 *   plus curated specialists across `推荐 / 工作 / 生活 / 专业 / 我的`.
 * - Supports creating, searching, launching, and deleting user-owned custom agents persisted locally!
 */
class SolAgentPersonaStore internal constructor(
    private val file: File,
) {
    constructor(context: Context) : this(
        file = File(File(context.applicationContext.filesDir, "personal"), "agents_v1.json"),
    )

    @Serializable
    enum class AgentIcon {
        BRIEFCASE,
        PLANE,
        HEART,
        TREND,
        BOOK,
        SPARK,
    }

    @Serializable
    data class SolAgentPersona(
        val id: String,
        val name: String,
        val subtitle: String,
        val category: String, // "工作" | "生活" | "专业" | "我的"
        val recommended: Boolean = true,
        val isCustom: Boolean = false,
        val icon: AgentIcon = AgentIcon.SPARK,
        val systemInstruction: String,
        val starterPrompts: List<String> = emptyList(),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }
    private val lock = Any()

    private val _agents = MutableStateFlow<List<SolAgentPersona>>(loadMerged())
    val agents: StateFlow<List<SolAgentPersona>> = _agents.asStateFlow()

    fun createCustomAgent(
        name: String,
        subtitle: String,
        category: String,
        systemInstruction: String,
        icon: AgentIcon = AgentIcon.SPARK,
    ): SolAgentPersona {
        val cleanName = SolPrivacyRedactor.redact(name.trim()).trim().take(20).ifBlank { "专属智能体" }
        val cleanSub = SolPrivacyRedactor.redact(subtitle.trim()).trim().take(40).ifBlank { "自定义专属 AI 助理" }
        val cleanPrompt = SolPrivacyRedactor.redact(systemInstruction.trim()).trim().take(600)
            .ifBlank { "你是$cleanName，擅长$cleanSub。请高效、准确地帮用户完成目标。" }
        val cleanCat = normalizeAgentCategory(category)
        val item = SolAgentPersona(
            id = "agent_${UUID.randomUUID().toString().take(8)}",
            name = cleanName,
            subtitle = cleanSub,
            category = cleanCat,
            recommended = false,
            isCustom = true,
            icon = icon,
            systemInstruction = cleanPrompt,
            starterPrompts = listOf("帮我$cleanSub"),
        )
        synchronized(lock) {
            val customOnly = _agents.value.filter { it.isCustom && it.id !in BUILT_IN_IDS }
            val nextCustom = (listOf(item) + customOnly).take(MAX_CUSTOM_AGENTS)
            persistCustom(nextCustom)
            _agents.value = BUILT_IN_AGENTS + nextCustom
        }
        return item
    }

    fun updateCustomAgent(
        id: String,
        name: String,
        subtitle: String,
        category: String,
        systemInstruction: String,
    ): Boolean = synchronized(lock) {
        if (id in BUILT_IN_IDS) return@synchronized false
        val customOnly = _agents.value.filter { it.isCustom && it.id !in BUILT_IN_IDS }
        var found = false
        val nextCustom = customOnly.map { item ->
            if (item.id != id) item
            else {
                found = true
                val cleanName = SolPrivacyRedactor.redact(name.trim()).trim().take(20).ifBlank { item.name }
                val cleanSub = SolPrivacyRedactor.redact(subtitle.trim()).trim().take(40).ifBlank { item.subtitle }
                val cleanPrompt = SolPrivacyRedactor.redact(systemInstruction.trim()).trim().take(600).ifBlank { item.systemInstruction }
                item.copy(
                    name = cleanName,
                    subtitle = cleanSub,
                    category = if (category.isBlank()) item.category else normalizeAgentCategory(category),
                    systemInstruction = cleanPrompt,
                    starterPrompts = listOf("帮我$cleanSub"),
                )
            }
        }
        if (!found) return@synchronized false
        persistCustom(nextCustom)
        _agents.value = BUILT_IN_AGENTS + nextCustom
        true
    }

    fun deleteCustomAgent(id: String): Boolean = synchronized(lock) {
        if (id in BUILT_IN_IDS) return@synchronized false
        val customOnly = _agents.value.filter { it.isCustom && it.id !in BUILT_IN_IDS }
        val nextCustom = customOnly.filterNot { it.id == id }
        if (nextCustom.size == customOnly.size) return@synchronized false
        persistCustom(nextCustom)
        _agents.value = BUILT_IN_AGENTS + nextCustom
        true
    }

    fun buildLaunchPrompt(agent: SolAgentPersona, userInput: String): String {
        val clean = userInput.trim()
        return if (clean.isBlank()) {
            "【启用智能体：${agent.name}】${agent.systemInstruction}\n\n请先简洁问候并列出你可以立即帮我完成的 3 件高价值事项。"
        } else {
            "【智能体模式：${agent.name}（${agent.subtitle}）】$clean"
        }
    }

    private fun loadMerged(): List<SolAgentPersona> = synchronized(lock) {
        val custom = if (file.isFile) {
            runCatching {
                json.decodeFromString<List<SolAgentPersona>>(file.readText(Charsets.UTF_8))
                    .filter { it.id.isNotBlank() && it.id !in BUILT_IN_IDS }
                    .distinctBy { it.id }
                    .map { it.copy(isCustom = true, category = normalizeAgentCategory(it.category)) }
                    .take(MAX_CUSTOM_AGENTS)
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        BUILT_IN_AGENTS + custom
    }

    private fun persistCustom(items: List<SolAgentPersona>) {
        runCatching {
            val bytes = json.encodeToString(items).toByteArray(Charsets.UTF_8)
            SolLocalCipher.writeBytesAtomically(file, bytes)
        }
    }

    companion object {
        private const val MAX_CUSTOM_AGENTS = 40
        val CATEGORIES = listOf("推荐", "工作", "生活", "专业", "我的")
        private val CUSTOM_CATEGORIES = setOf("工作", "生活", "专业", "我的")

        internal fun normalizeAgentCategory(raw: String): String {
            val clean = raw.trim()
            return if (clean in CUSTOM_CATEGORIES) clean else "我的"
        }

        val BUILT_IN_AGENTS: List<SolAgentPersona> = listOf(
            SolAgentPersona(
                id = "builtin_work",
                name = "工作助理",
                subtitle = "日程、会议、邮件、待办",
                category = "工作",
                recommended = true,
                icon = AgentIcon.BRIEFCASE,
                systemInstruction = "你是高效资深行政与项目工作助理，擅长整理手机日历日程、撰写纪要与周报、追踪飞书/微信待办并直接推动落地。",
                starterPrompts = listOf(
                    "帮我整理今天的日程安排，并列出最重要的 3 项待办",
                    "把近期任务记录汇总成一份本周工作周报，并准备推送到飞书",
                    "帮我起草一封简洁专业的项目评审会议邀请邮件",
                ),
            ),
            SolAgentPersona(
                id = "builtin_travel",
                name = "出行助手",
                subtitle = "机票、酒店、行程规划",
                category = "生活",
                recommended = true,
                icon = AgentIcon.PLANE,
                systemInstruction = "你是全能差旅与行程规划专家，擅长跨平台比价机票酒店、规划高性价比路线、实时查天气交通并生成结构化行程单。",
                starterPrompts = listOf(
                    "帮我规划一趟周末 2 天 1 晚的城市轻旅行程与预算清单",
                    "打开携程帮我搜索北京飞上海下周性价比最高的早班航班",
                    "帮我查目的地未来 3 天天气与穿衣出行建议",
                ),
            ),
            SolAgentPersona(
                id = "builtin_health",
                name = "健康管家",
                subtitle = "运动、饮食、睡眠管理",
                category = "生活",
                recommended = true,
                icon = AgentIcon.HEART,
                systemInstruction = "你是科学贴心的个人健康与体能管家，擅长制定可执行饮食/健身/减脂/睡眠作息计划，并能设置每日健康提醒定时任务。",
                starterPrompts = listOf(
                    "帮我制定一份适合上班族的 4 周每周 3 次健身房训练计划",
                    "根据减脂增肌目标，帮我搭配今天三餐高蛋白饮食清单",
                    "帮我创建一个每天 22:30 提醒早睡复盘的定时任务",
                ),
            ),
            SolAgentPersona(
                id = "builtin_invest",
                name = "投资助手",
                subtitle = "行情跟踪、策略分析",
                category = "专业",
                recommended = true,
                icon = AgentIcon.TREND,
                systemInstruction = "你是严谨客观的投研分析助手，擅长使用全网深度研究与精确算力引擎整理财经资讯、对比资产配置、测算复利与风险收益比（所有结论附带客观风险提示）。",
                starterPrompts = listOf(
                    "深度调研近期 AI 算力与半导体产业链的最新动态与核心标的逻辑",
                    "用精确计算引擎帮我测算每月定投 3000 元、年化 8% 坚持 10 年的复利终值",
                    "帮我生成一个交互式房贷与投资收益对比测算小应用",
                ),
            ),
            SolAgentPersona(
                id = "builtin_study",
                name = "学习助手",
                subtitle = "资料整理、知识讲解",
                category = "专业",
                recommended = true,
                icon = AgentIcon.BOOK,
                systemInstruction = "你是启发式全学科导师与知识架构师，擅长用通俗费曼学习法拆解硬核知识、提炼读书笔记、整理思维导图并生成交互式练习小应用。",
                starterPrompts = listOf(
                    "用费曼学习法通俗讲透 Transformer 注意力机制与 KV Cache 加速原理",
                    "帮我制定一份 30 天高效掌握英语职场口语与听力的学习路线",
                    "帮我生成一个交互式英语高频词闪卡记忆小应用",
                ),
            ),
        )

        private val BUILT_IN_IDS: Set<String> = BUILT_IN_AGENTS.mapTo(HashSet()) { it.id }
    }
}
