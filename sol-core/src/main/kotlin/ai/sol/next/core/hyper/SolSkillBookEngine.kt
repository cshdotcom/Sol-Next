/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project (v9.5.0 Private Hyper-Agent)
 */

package ai.sol.next.core.hyper

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

/**
 * **Sol Next v9.5.0 — Antigravity-Style Progressive-Disclosure Skill Engine (`skill_hub`)**
 *
 * Replicates Antigravity's exact `SKILL.md` operational architecture:
 *  1. **Zero Context Bloat**: keeps a tiny catalog (name + 1-line trigger); injects ONLY the
 *     top 1–2 matched operational SOP playbooks on demand at Turn 0 (`~250` tokens vs `5,000+`).
 *  2. **8 Built-In Antigravity Operational Skills**:
 *     - `web_batch_operator` (1-shot headless browser DOM batching & React/Vue event fill)
 *     - `parallel_price_compare` (multi-subagent parallel fan-out + compute + comparison table)
 *     - `protocol_zero_gui_first` (DeepLink / System API / HTTP-first decision tree)
 *     - `inspect_once_act_once` (lightweight structural probe before batch execution + verification)
 *     - `blocker_graceful_handoff` (instant CAPTCHA / 429 / login / payment handoff with zero blind loops)
 *     - `multi_step_form_filler` (atomic multi-field fill + readback + sensitive submit guard)
 *     - `deep_research_dossier` (parallel multi-source synthesis + citation + Markdown export)
 *     - `self_learning_skill_capture` (`/learn`-style persistent custom skill distillation)
 *  3. **Live Self-Learning (`learnSkill`)**: users or the agent can persist new reusable SOP skills
 *     atomically to disk (`custom_skills_v1.json`) and invoke them automatically on future tasks.
 */
class SolSkillBookEngine(
    private val backingFile: File? = null,
    rsiCompiler: ai.sol.next.core.rsi.RsiSkillCompiler? = null,
) {
    @Serializable
    data class OperationalSkill(
        val id: String,
        val title: String,
        val triggerKeywords: List<String>,
        val summary: String,
        val playbook: String,
        val builtIn: Boolean = false,
        val usageCount: Int = 0,
        val updatedAtMs: Long = System.currentTimeMillis(),
    )

    @Serializable
    private data class SkillStoreBlob(
        val version: Int = 1,
        val customSkills: List<OperationalSkill> = emptyList(),
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private val _skills = MutableStateFlow<List<OperationalSkill>>(BUILT_IN_SKILLS)
    val skills: StateFlow<List<OperationalSkill>> = _skills.asStateFlow()
    @Volatile
    private var boundRsiCompiler: ai.sol.next.core.rsi.RsiSkillCompiler? = rsiCompiler

    init {
        loadFromDisk()
    }

    /** Optional runtime binding to [RsiSkillCompiler] so Turn-0 automatically surfaces compact CRSI-SIM lessons. */
    fun attachRsiCompiler(compiler: ai.sol.next.core.rsi.RsiSkillCompiler?) {
        boundRsiCompiler = compiler
    }

    fun allSkills(): List<OperationalSkill> = _skills.value

    fun getSkill(id: String): OperationalSkill? {
        val q = id.trim().lowercase(Locale.ROOT)
        return _skills.value.firstOrNull { it.id.lowercase(Locale.ROOT) == q || it.title.lowercase(Locale.ROOT).contains(q) }
    }

    /** Matches top-K relevant skills in < 0.3ms for progressive disclosure at Turn 0. */
    fun matchSkillsForIntent(intent: String, topK: Int = 2): List<OperationalSkill> {
        val lower = intent.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return emptyList()
        return _skills.value
            .map { sk ->
                var score = 0
                for (kw in sk.triggerKeywords) {
                    val k = kw.lowercase(Locale.ROOT)
                    if (k.isNotEmpty() && lower.contains(k)) score += if (k.length >= 4) 3 else 2
                }
                if (lower.contains(sk.id.lowercase(Locale.ROOT))) score += 5
                sk to score
            }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<OperationalSkill, Int>> { it.second }.thenBy { it.first.builtIn })
            .take(topK.coerceIn(1, 3))
            .map { it.first }
    }

    /** Runtime self-learning per-app landmark memory (complements 460+ built-in pre-parsed apps). */
    val learnedAppPlaybooks: SolLearnedAppPlaybookStore = SolLearnedAppPlaybookStore(
        storageFile = backingFile?.parentFile?.let { java.io.File(it, "learned_app_playbooks.json") },
    )

    /**
     * Formats compact progressive-disclosure skill + mainstream App full-lifecycle + adaptive RSI
     * + optional CRSI-SIM cross-model memory block for Turn-0 within a tight character budget.
     */
    fun formatMatchedPlaybookBlock(
        intent: String,
        currentPkg: String = "",
        maxChars: Int = 1_850,
        rsiCompiler: ai.sol.next.core.rsi.RsiSkillCompiler? = null,
        targetModelFamily: String = "",
    ): String {
        val matched = matchSkillsForIntent(intent, topK = 2)
        // When invoked from Sol Next Home (`ai.sol.next`), resolve the target app mentioned in `intent`
        // so Turn 0 immediately loads that app's learned local shortcuts, failure pitfalls, AND CRSI-SIM lessons!
        val isOwnOrBlankPkg = currentPkg.isBlank() ||
            currentPkg.equals("ai.sol.next", ignoreCase = true) ||
            currentPkg.startsWith("ai.sol.next.", ignoreCase = true)
        val effectivePkg = if (!isOwnOrBlankPkg) {
            currentPkg
        } else {
            ai.sol.next.core.graph.SolInstantIntentLauncher.leadingApp(intent, requireVerb = false)?.pkg
                ?: SolAppPlaybookAtlas.match(intent, "", maxApps = 1).firstOrNull()?.packageHints?.firstOrNull()
                ?: currentPkg
        }
        val appBlock = SolAppPlaybookAtlas.formatPlaybookBlock(intent, effectivePkg)
        val learnedBlock = if (effectivePkg.isNotBlank()) learnedAppPlaybooks.formatLearnedTipsFor(effectivePkg) else ""
        val activeRsi = rsiCompiler ?: boundRsiCompiler
        val simBlock = activeRsi?.formatSimGuidanceBlock(
            intent = intent,
            currentPkg = effectivePkg,
            targetModelFamily = targetModelFamily,
            maxChars = 280,
        ).orEmpty()
        val rsiBlock = ai.sol.next.core.rsi.SolUniversalRsiSkillAtlas.formatAdaptiveRsiBlock(
            intent = intent,
            currentPkg = effectivePkg,
            maxChars = if (simBlock.isNotBlank()) 480 else 540,
        )
        if (matched.isEmpty() && appBlock.isBlank() && rsiBlock.isBlank() && simBlock.isBlank() && learnedBlock.isBlank()) return ""
        return buildString {
            if (rsiBlock.isNotBlank()) {
                append(rsiBlock)
                if (simBlock.isNotBlank() || appBlock.isNotBlank() || learnedBlock.isNotBlank() || matched.isNotEmpty()) append("\n\n")
            }
            if (simBlock.isNotBlank()) {
                append(simBlock)
                if (appBlock.isNotBlank() || learnedBlock.isNotBlank() || matched.isNotEmpty()) append("\n\n")
            }
            if (appBlock.isNotBlank()) {
                append(appBlock)
                if (learnedBlock.isNotBlank() || matched.isNotEmpty()) append("\n\n")
            }
            if (learnedBlock.isNotBlank()) {
                append(learnedBlock)
                if (matched.isNotEmpty()) append("\n\n")
            }
            if (matched.isNotEmpty()) {
                append("[🧩 自动激活操作技能 (${matched.joinToString(" + ") { it.id }})]\n")
                matched.forEach { sk ->
                    append("• **${sk.title}** (`${sk.id}`): ${sk.playbook}\n")
                }
            }
        }.trim().take(maxChars)
    }

    fun formatCatalog(): String = _skills.value.joinToString("\n") { sk ->
        val badge = if (sk.builtIn) "内置" else "自学习"
        "- [$badge] `${sk.id}` · ${sk.title}：${sk.summary}"
    }

    /** `/learn`-style persistent skill capture: stores a new reusable SOP playbook to disk. */
    fun learnSkill(
        id: String,
        title: String,
        triggerKeywords: List<String>,
        summary: String,
        playbook: String,
    ): OperationalSkill = synchronized(lock) {
        val safeId = id.trim().lowercase(Locale.ROOT).replace(Regex("[^a-z0-9_\\-]"), "_").ifBlank { "custom_${System.currentTimeMillis() % 10000}" }
        val cleanSkill = OperationalSkill(
            id = safeId,
            title = title.trim().ifBlank { safeId },
            triggerKeywords = triggerKeywords.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            summary = summary.trim().take(120),
            playbook = playbook.trim().take(600),
            builtIn = false,
            updatedAtMs = System.currentTimeMillis(),
        )
        val customs = _skills.value.filter { !it.builtIn && it.id != safeId } + cleanSkill
        _skills.value = BUILT_IN_SKILLS + customs.takeLast(32)
        persistLocked(customs.takeLast(32))
        cleanSkill
    }

    fun deleteCustomSkill(id: String): Boolean = synchronized(lock) {
        val before = _skills.value.filter { !it.builtIn }
        val after = before.filterNot { it.id.equals(id.trim(), ignoreCase = true) }
        if (after.size == before.size) return false
        _skills.value = BUILT_IN_SKILLS + after
        persistLocked(after)
        true
    }

    fun handleToolCall(
        op: String,
        skillId: String = "",
        title: String = "",
        triggersCsv: String = "",
        summary: String = "",
        playbook: String = "",
    ): String = when (op.trim().lowercase(Locale.ROOT)) {
        "list" -> "当前技能库共 ${_skills.value.size} 项（内置 ${BUILT_IN_SKILLS.size} + 自学习 ${_skills.value.count { !it.builtIn }}）：\n${formatCatalog()}"
        "load", "get" -> {
            val sk = getSkill(skillId)
            if (sk == null) "未找到技能 `$skillId`，可先调用 skill_hub(op=\"list\") 查看目录。"
            else "### 技能 [${sk.id}] ${sk.title}\n触发词：${sk.triggerKeywords.joinToString(", ")}\nSOP 操作规范：\n${sk.playbook}"
        }
        "learn", "save" -> {
            if (playbook.isBlank()) "执行失败：learn 需要提供 playbook 操作步骤。"
            else {
                val triggers = triggersCsv.split(',', '，', ';', '；', '|').map { it.trim() }.filter { it.isNotEmpty() }
                val saved = learnSkill(skillId.ifBlank { title }, title.ifBlank { skillId }, triggers, summary.ifBlank { title }, playbook)
                "✓ 已将新技能「${saved.title}」(`id=${saved.id}`) 持久化写入技能库，后续同类任务将自动按需激活！"
            }
        }
        "delete", "remove" -> {
            if (deleteCustomSkill(skillId)) "✓ 已删除自定义技能 `$skillId`" else "未找到可删除的自定义技能 `$skillId`（内置核心技能不可删除）"
        }
        else -> "不支持的 skill_hub op：$op（支持 list|load|learn|delete）"
    }

    private fun loadFromDisk() {
        val f = backingFile ?: return
        if (!f.isFile) return
        runCatching {
            val blob = json.decodeFromString<SkillStoreBlob>(f.readText(Charsets.UTF_8))
            val customs = blob.customSkills.map { it.copy(builtIn = false) }.takeLast(32)
            _skills.value = BUILT_IN_SKILLS + customs
        }
    }

    private fun persistLocked(customs: List<OperationalSkill>) {
        val f = backingFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            f.writeText(json.encodeToString(SkillStoreBlob(customSkills = customs)), Charsets.UTF_8)
        }
    }

    companion object {
        val BUILT_IN_SKILLS: List<OperationalSkill> = listOf(
            OperationalSkill(
                id = "web_batch_operator",
                title = "无头浏览器单轮批处理操作技",
                triggerKeywords = listOf("http://", "https://", "网页", "网站", "抓取", "爬取", "发布文章", "浏览器", "表单"),
                summary = "跳过系统浏览器，用 browser_agent 单轮完成打开、填表、点击与 DOM 结构化提取",
                playbook = "静态网页/API 优先 browser_agent(op=\"http_fetch\") <150ms 直读；动态交互页面用 browser_agent(op=\"batch\", steps_json=[open, wait_selector, fill, click, dom_snapshot]) 1 轮完成，绝不逐字往返；遇 CAPTCHA/滑块/支付页立即停止交用户。",
                builtIn = true,
            ),
            OperationalSkill(
                id = "parallel_price_compare",
                title = "多平台并发比价与选品技",
                triggerKeywords = listOf("比价", "对比", "同时", "分别", "哪个便宜", "多家", "筛选", "汇总"),
                summary = "用 parallel_subagents 并发多路抓价 + compute_engine 算账 + 结构化对比表输出",
                playbook = "立即调用 parallel_subagents 同时启动 2–4 个 research/browser/protocol 子智能体并行采样，再用 compute_engine 核算实付总价/单价，最后输出清晰 Markdown 对比表格与最优推荐。",
                builtIn = true,
            ),
            OperationalSkill(
                id = "protocol_zero_gui_first",
                title = "协议优先零点击直达技",
                triggerKeywords = listOf("电量", "亮度", "音量", "蓝牙", "wifi", "闹钟", "验证码", "回复", "日历", "mcp", "直达"),
                summary = "凡是 System API / DeepLink / 通知直回 / HTTP / MCP 能 1 步直达的，绝不走多步 GUI 点击",
                playbook = "优先检查 sys_action、app_open(app, query)、ui_compound_action(op=\"app_search\")、mcp_a2a_call 与 browser_agent(op=\"http_fetch\")；仅在无协议入口时才回退屏幕点击。",
                builtIn = true,
            ),
            OperationalSkill(
                id = "inspect_once_act_once",
                title = "先侦察结构、一次做对零返工技",
                triggerKeywords = listOf("提交", "修改", "批量", "配置", "设置", "整理", "发布", "更新"),
                summary = "先 1 次轻量探测页面/表单字段与约束，再一次性精确批量执行并做确定性结果验收",
                playbook = "执行写入前先读取当前页面全部可见字段/按钮状态，用 ui_action_chain 或 ui_compound_action 一次性精准完成，执行后立即核对 [DIFF] 状态变化与目标是否达成，杜绝盲点试错。",
                builtIn = true,
            ),
            OperationalSkill(
                id = "blocker_graceful_handoff",
                title = "遇障秒级识别与优雅人工交接技",
                triggerKeywords = listOf("验证", "滑块", "登录", "密码", "支付", "转账", "下单", "限流"),
                summary = "遇到滑块、验证码、支付密码、登录过期或 429 频控时 0 犹豫停止重试并请用户接管",
                playbook = "绝不对滑块/验证码/支付密码反复重试；检测到阻断立即调用 task_finish(status=\"need_user\") 说明具体卡点及人工接管步骤，保护账号安全且不浪费 Token。",
                builtIn = true,
            ),
            OperationalSkill(
                id = "multi_step_form_filler",
                title = "表单批量原子填写与回读校验技",
                triggerKeywords = listOf("填表", "填写", "报名", "登记", "地址", "信息", "提交表单"),
                summary = "同一页面多个字段用 ui_compound_action(op=\"fill_form\") 或 browser_agent(batch) 1 轮填完",
                playbook = "将同页全部输入框打包成 fields_json 一次调用 ui_compound_action(op=\"fill_form\") 顺序写入；若含敏感提交按钮，先填完所有字段再安全暂停等待用户确认点击提交。",
                builtIn = true,
            ),
            OperationalSkill(
                id = "deep_research_dossier",
                title = "多源并行深度研报与归档技",
                triggerKeywords = listOf("深度研究", "调研", "研报", "分析报告", "查资料", "综述", "论文", "导出"),
                summary = "并发调研 + 交叉核验 + 结构化报告 + 一键保存 Markdown 文件",
                playbook = "用 parallel_subagents 并发启动多路 research 子智能体覆盖不同维度，交叉验证关键数字与来源链接，必要时用 device_clipboard_file(op=\"save_file\") 将完整 Markdown 报告导出到下载目录。",
                builtIn = true,
            ),
            OperationalSkill(
                id = "self_learning_skill_capture",
                title = "经验沉淀与技能持久化技 (/learn)",
                triggerKeywords = listOf("记住", "以后都", "保存技能", "学一下", "固化流程", "下次直接"),
                summary = "将用户偏好或复杂任务的最优流程通过 skill_hub(op=\"learn\") 持久化成专属技能",
                playbook = "当用户要求记住某种固定流程或纠正操作方式时，调用 skill_hub(op=\"learn\", skill_id=..., title=..., triggers_csv=..., playbook=...) 固化成可复用技能，下次命中触发词即自动激活。",
                builtIn = true,
            ),
            OperationalSkill(
                id = "reward_coin_routine",
                title = "领金币/签到/看广告/刷视频持续执行技",
                triggerKeywords = listOf("撸金币", "领金币", "赚金币", "刷金币", "淘金币", "领京豆", "签到", "领红包", "开宝箱", "看广告", "刷视频", "神券", "领券", "做任务"),
                summary = "多步连续完成签到、开宝箱、倒计时看广告、刷视频领金币并自动防广告逃逸",
                playbook = "1) 直达 App「赚钱/福利/签到/领金币」中心；2) 先领签到与开宝箱，再逐项执行浏览/看广告任务；3) 看到广告或浏览倒计时（如 15s/30s）必须用 wait 耐心等待结束再去点关闭×领取，严禁中途退出；4) 若广告跳转第三方应用/落地页立刻 back 或 relaunch 返回原 App；5) 遇滑块验证码/付款弹窗立即停下交由用户。",
                builtIn = true,
            ),
        )
    }
}
