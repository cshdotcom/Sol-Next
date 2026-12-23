/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.core.net.SolProviderGateway
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.core.v2.LocalizedText
import ai.sol.next.core.v2.RunStepView
import ai.sol.next.core.v2.SolLocalFrontendPort
import ai.sol.next.core.v2.ThreadMediaView
import ai.sol.next.personal.SolLocalCipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * **Sol Work & Monetization Productivity Engine (`SolWorkMoneyEngine`)**
 *
 * 100% original Apache-2.0 clean-room engine focused on helping users **handle real work
 * and make money** directly on their phone via pure natural voice/text conversation:
 *  1. **Encrypted Business Ledger & Unit-Economics Calculator**: log income/expenses, compute
 *     exact monthly net profit & gross margin (deterministic math, zero hallucination), export `.xlsx`.
 *  2. **Encrypted Mobile CRM & Formal PDF Quotation Generator**: track client leads, deal stages,
 *     budgets, follow-ups, and generate send-ready `.pdf` quotations in 1 sentence.
 *  3. **Meeting Minutes & Weekly Report Synthesizer**: turns raw notes or live audio transcripts
 *     into structured action-item tables, weekly reports (auto-pulling from daily logs & deals), and `.docx`.
 *  4. **Monetization & E-Commerce Content Factory**: Xiaohongshu high-CTR posts, second-by-second
 *     60s Douyin sales scripts, Xianyu/WeChat high-conversion copy, and live competitor pricing matrices.
 */
class SolWorkMoneyEngine(private val app: SolNextApp) {

    @Serializable
    data class LedgerEntry(
        val id: String,
        val kind: String, // "income" | "expense"
        val amountCny: Double,
        val category: String,
        val note: String,
        val monthKey: String, // yyyy-MM
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    @Serializable
    data class CrmClient(
        val id: String,
        val name: String,
        val stage: String = "意向跟进", // 线索 | 意向跟进 | 报价中 | 已成交 | 待回款
        val dealAmountCny: Double = 0.0,
        val nextFollowUp: String = "",
        val notes: String = "",
        val updatedAtMs: Long = System.currentTimeMillis(),
    )

    @Serializable
    data class WorkTodo(
        val id: String,
        val title: String,
        val priority: String = "P1", // P0 | P1 | P2
        val deadline: String = "",
        val done: Boolean = false,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    private val workDir = File(app.filesDir, "sol_work").apply { mkdirs() }
    private val ledgerFile = File(workDir, "ledger_v1.enc")
    private val crmFile = File(workDir, "crm_v1.enc")
    private val todoFile = File(workDir, "todos_v1.enc")
    private val cipher = SolLocalCipher("sol_work_money_v1")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; isLenient = true }
    private val lock = Any()
    private val http by lazy {
        SolSharedHttp.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(28, TimeUnit.SECONDS)
            .build()
    }

    private var ledger: MutableList<LedgerEntry> = mutableListOf()
    private var clients: MutableList<CrmClient> = mutableListOf()
    private var todos: MutableList<WorkTodo> = mutableListOf()

    init {
        loadAll()
    }

    suspend fun tryHandle(
        task: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        val clean = task.trim()
        val low = clean.lowercase(Locale.ROOT)
        if (clean.isEmpty()) return false

        // 1. Unit-Economics / Profit Margin / Tax / Commission Deterministic Calculators
        if (tryHandleProfitMarginMath(clean, controller, t0)) return true
        if (tryHandleTaxAndSplitMath(clean, controller, t0)) return true

        // 1.5. Encrypted Project & Work To-Do Kanban
        if (tryHandleWorkTodos(clean, controller, t0)) return true

        // 2. Encrypted Business Bookkeeping Ledger & Excel Export
        if (tryHandleLedger(clean, low, controller, t0)) return true

        // 3. Mobile CRM Pipeline & Formal PDF Quotation Generator
        if (tryHandleCrmAndQuotation(clean, low, controller, t0)) return true

        // 3.5. Formal Contract Draft (.docx) / Risk Audit / Business Email / Resume STAR Coach
        if (tryHandleContractEmailResume(clean, low, controller, t0)) return true

        // 4. Meeting Minutes & Auto-Synthesized Weekly Work Report
        if (tryHandleMeetingAndWeeklyReport(clean, low, controller, t0)) return true

        // 5. E-Commerce / Self-Media Monetization Copy & Competitor Pricing Research
        if (tryHandleMonetizationContent(clean, low, controller, t0)) return true

        return false
    }

    // =========================================================================
    // 1. DETERMINISTIC UNIT-ECONOMICS & PROFIT MARGIN CALCULATOR
    // =========================================================================

    private fun tryHandleProfitMarginMath(
        clean: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        if (!Regex("""(算一下?毛利|毛利率|算利润|净利润|定价利润|保本roi|盈亏平衡)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            return false
        }
        val cost = Regex("""(?:进价|成本|拿货价?)\s*[:：=]?\s*(\d+(?:\.\d+)?)""").find(clean)?.groupValues?.get(1)?.toDoubleOrNull()
        val price = Regex("""(?:售价|卖价|客单价|标价|价格)\s*[:：=]?\s*(\d+(?:\.\d+)?)""").find(clean)?.groupValues?.get(1)?.toDoubleOrNull()
        if (cost == null || price == null || price <= 0.0) return false

        val shipping = Regex("""(?:运费|快递|物流)\s*[:：=]?\s*(\d+(?:\.\d+)?)""").find(clean)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
        val commissionPct = Regex("""(?:抽佣|佣金|扣点|平台费)\s*[:：=]?\s*(\d+(?:\.\d+)?)%?""").find(clean)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
        val refundPct = Regex("""(?:退货率?|退款率?)\s*[:：=]?\s*(\d+(?:\.\d+)?)%?""").find(clean)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0

        val commissionFee = price * (commissionPct / 100.0)
        val grossProfit = price - cost - shipping - commissionFee
        val marginPct = (grossProfit / price) * 100.0
        val breakEvenRoi = if (grossProfit > 0) price / grossProfit else Double.POSITIVE_INFINITY
        val effectiveMarginAfterRefund = if (refundPct in 0.1..90.0) {
            val netRev = price * (1.0 - refundPct / 100.0)
            val lossOnRefundShip = shipping * (refundPct / 100.0)
            ((netRev - cost * (1.0 - refundPct / 100.0) - shipping - commissionFee * (1.0 - refundPct / 100.0) - lossOnRefundShip) / price) * 100.0
        } else {
            marginPct
        }

        val body = buildString {
            append("### 💰 精确单品利润与投流保本测算\n\n")
            append("| 指标 | 数值 |\n| --- | --- |\n")
            append("| 售价 | ¥${fmtMoney(price)} |\n")
            append("| 进货成本 | ¥${fmtMoney(cost)} |\n")
            if (shipping > 0) append("| 物流运费 | ¥${fmtMoney(shipping)} |\n")
            if (commissionPct > 0) append("| 平台扣点 (${fmtMoney(commissionPct)}%) | ¥${fmtMoney(commissionFee)} |\n")
            append("| **单单毛利** | **¥${fmtMoney(grossProfit)}** |\n")
            append("| **毛利率** | **${fmtMoney(marginPct)}%** |\n")
            append("| **投流保本 ROI** | **${if (breakEvenRoi.isFinite()) fmtMoney(breakEvenRoi) else "亏损不可投流"}** |\n")
            if (refundPct > 0) append("| 计入 ${fmtMoney(refundPct)}% 退货后净利率 | ${fmtMoney(effectiveMarginAfterRefund)}% |\n")
            append("\n> 💡 建议：")
            append(
                when {
                    grossProfit <= 0 -> "当前定价已亏损，建议至少提价至 **¥${fmtMoney((cost + shipping) / (1.0 - commissionPct / 100.0) * 1.35)}** 以上。"
                    marginPct < 25.0 -> "毛利率偏薄（<25%），难以承受付费投流，适合靠自然流量或组合装拉高客单价。"
                    marginPct < 45.0 -> "毛利健康（${fmtMoney(marginPct)}%），千川/薯条投流 ROI 控制在 **${fmtMoney(breakEvenRoi * 1.25)}** 以上即可稳定盈利。"
                    else -> "高毛利优质品（${fmtMoney(marginPct)}%），保本 ROI 仅 **${fmtMoney(breakEvenRoi)}**，具备放大投流与达人分销空间！"
                },
            )
        }
        finishInstant(controller, t0, "finance", "💰 毛利 ¥${fmtMoney(grossProfit)} · ${fmtMoney(marginPct)}%", body)
        return true
    }

    // =========================================================================
    // 1B. DETERMINISTIC FREELANCE TAX / VAT / COMMISSION SPLIT CALCULATOR
    // =========================================================================

    private fun tryHandleTaxAndSplitMath(
        clean: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        if (!Regex("""(劳务报酬|算个税|算税后|税后到手|算分佣|提成计算|增值税)""").containsMatchIn(clean)) {
            return false
        }
        val gross = parseAmountYuan(clean)
            ?: Regex("""(\d+(?:\.\d+)?)\s*(?:元|块)?""").find(clean)?.groupValues?.get(1)?.toDoubleOrNull()
            ?: return false
        if (gross <= 0.0) return false

        // Commission split mode ("算分佣 50000 比例15%")
        val pctMatch = Regex("""(?:比例|抽成|提成|税率|分佣)\s*[:：=]?\s*(\d+(?:\.\d+)?)%""").find(clean)
        if (clean.contains("分佣") || clean.contains("提成") || clean.contains("增值税")) {
            val pct = pctMatch?.groupValues?.get(1)?.toDoubleOrNull() ?: if (clean.contains("增值税")) 3.0 else 10.0
            val part = gross * (pct / 100.0)
            val rest = gross - part
            val body = buildString {
                append("### 🧮 精确比例核算\n\n")
                append("| 项目 | 金额 |\n| --- | --- |\n")
                append("| 基准总额 | ¥${fmtMoney(gross)} |\n")
                append("| 比例 (${fmtMoney(pct)}%) | **¥${fmtMoney(part)}** |\n")
                append("| 扣除后净额 | **¥${fmtMoney(rest)}** |\n")
            }
            finishInstant(controller, t0, "finance", "🧮 净额 ¥${fmtMoney(rest)}", body)
            return true
        }

        // Standard PRC Labor Remuneration Withholding Tax (劳务报酬预扣预缴公式)
        val taxable = if (gross <= 4000.0) (gross - 800.0).coerceAtLeast(0.0) else gross * 0.8
        val (rate, quickDeduct) = when {
            taxable <= 20_000.0 -> 0.20 to 0.0
            taxable <= 50_000.0 -> 0.30 to 2000.0
            else -> 0.40 to 7000.0
        }
        val tax = (taxable * rate - quickDeduct).coerceAtLeast(0.0)
        val net = gross - tax
        val body = buildString {
            append("### 🧮 劳务报酬预扣个税精确试算\n\n")
            append("| 项目 | 数值 |\n| --- | --- |\n")
            append("| 税前劳务收入 | ¥${fmtMoney(gross)} |\n")
            append("| 减除费用后应纳税所得额 | ¥${fmtMoney(taxable)} |\n")
            append("| 预扣率 / 速算扣除 | ${(rate * 100).toInt()}% / ¥${fmtMoney(quickDeduct)} |\n")
            append("| **预扣个税** | **¥${fmtMoney(tax)}** |\n")
            append("| **税后到手金额** | **¥${fmtMoney(net)}** |\n\n")
            append("> 注：按现行个人所得税劳务报酬预扣规则计算；次年综合所得汇算清缴时可能进一步退税。")
        }
        finishInstant(controller, t0, "tax", "🧮 到手 ¥${fmtMoney(net)}", body)
        return true
    }

    // =========================================================================
    // 1C. ENCRYPTED WORK & PROJECT TO-DO KANBAN
    // =========================================================================

    private fun tryHandleWorkTodos(
        clean: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        // List todos
        if (Regex("""(看看|查看)(我的)?(待办|工作待办|任务清单|todo)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val list = synchronized(lock) { todos.toList() }
            if (list.isEmpty()) {
                finishInstant(controller, t0, "todo", "待办清单为空", "目前没有待办任务。直接说「加个待办 明天下午3点前给张总发原型 高优先级」即可记录并同步进每周周报。")
                return true
            }
            val pending = list.filterNot { it.done }.sortedBy { it.priority }
            val doneList = list.filter { it.done }.take(5)
            val body = buildString {
                append("### ✅ 工作待办清单（进行中 ${pending.size} · 已完成 ${list.count { it.done }}）\n\n")
                if (pending.isNotEmpty()) {
                    pending.forEach { td ->
                        val dl = if (td.deadline.isNotBlank()) " · ⏰ ${td.deadline}" else ""
                        append("- `[${td.priority}]` **${td.title}**$dl\n")
                    }
                }
                if (doneList.isNotEmpty()) {
                    append("\n**近期已完成**：\n")
                    doneList.forEach { td -> append("- ~~${td.title}~~ ✓\n") }
                }
                append("\n> 直接说「完成待办 关键词」即可打勾并自动记入今日日志。")
            }
            finishInstant(controller, t0, "todo", "✅ 待办 ${pending.size} 项进行中", body)
            return true
        }

        // Complete a todo
        Regex("""^(?:完成待办|做完了|搞定了待办|划掉待办)\s*[:：]?\s*(.+)$""").find(clean)?.let { m ->
            val q = m.groupValues[1].trim()
            val hit = synchronized(lock) {
                val idx = todos.indexOfFirst { !it.done && it.title.contains(q, true) }
                if (idx < 0) return@synchronized null
                val doneItem = todos[idx].copy(done = true)
                todos[idx] = doneItem
                persistTodosLocked()
                doneItem
            }
            if (hit != null) {
                app.markdownMemory.appendDailyEntry("已完成", hit.title)
                finishInstant(controller, t0, "todo", "✓ 已完成：${hit.title}", "漂亮！已将 **${hit.title}** 标为已完成，并自动同步至今日工作日志（生成周报时会自动带上）。")
                return true
            }
        }

        // Add a new todo
        Regex("""^(?:加个待办|新增待办|添加待办|记个待办|todo)\s*[:：]?\s*(.+)$""", RegexOption.IGNORE_CASE).find(clean)?.let { m ->
            val raw = m.groupValues[1].trim()
            val prio = when {
                raw.contains("紧急") || raw.contains("高优") || raw.contains("p0", true) -> "P0"
                raw.contains("低优") || raw.contains("不急") || raw.contains("p2", true) -> "P2"
                else -> "P1"
            }
            val deadline = Regex("""((?:今天|明天|后天|本周[一二三四五六日天]|下周[一二三四五六日天]|\d+月\d+日)[^，,。]{0,12})""").find(raw)?.groupValues?.get(1).orEmpty()
            val title = raw.replace(Regex("""(高优先级|低优先级|紧急|p0|p1|p2)""", RegexOption.IGNORE_CASE), "").trim().ifBlank { raw }
            val item = WorkTodo(
                id = "td_${UUID.randomUUID().toString().take(8)}",
                title = title.take(80),
                priority = prio,
                deadline = deadline,
            )
            synchronized(lock) {
                todos.add(0, item)
                persistTodosLocked()
            }
            app.markdownMemory.appendDailyEntry("待办", "[${item.priority}] ${item.title}")
            finishInstant(
                controller, t0, "todo", "✅ 已加待办 [$prio]",
                "已记入加密待办清单：**[${item.priority}] ${item.title}**${if (deadline.isNotBlank()) "（截止：$deadline）" else ""}。",
            )
            return true
        }
        return false
    }

    // =========================================================================
    // 3B. FORMAL CONTRACT DRAFT (.docx) / AUDIT / BUSINESS EMAIL / RESUME STAR
    // =========================================================================

    private suspend fun tryHandleContractEmailResume(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        // Formal Contract Draft -> real .docx!
        if (Regex("""(起草|生成|写)(一份?)?(正式)?(合作协议|服务合同|外包合同|保密协议|采购合同|销售合同)""").containsMatchIn(clean)) {
            controller.updateStep(RunStepView(index = 0, state = "active", op = "contract_docx", target = "⚖️ 正在起草标准合同并生成 Word…"), totalEstimate = 2)
            val draft = callWorkLlm(
                """请起草一份专业、条款完备、保护交付方收款与知识产权的正式中文合同正文（纯文本分条，不要 Markdown 星号，包含：甲乙双方信息占位、服务范围与交付标准、费用与 50%+50% 里程碑付款条款、逾期付款违约金、验收期限默认 5 个工作日未异议视为通过、知识产权归属全款付清后转移、保密与争议解决条款）：
                |$clean""".trimMargin(),
            ) ?: "合作服务协议（标准框架）\n\n甲方（委托方）：______________\n乙方（服务方）：______________\n\n一、服务内容与交付物\n按双方确认的需求说明执行（背景：$clean）。\n\n二、费用与付款方式\n1. 签约后 3 个工作日内支付合同总额 50% 作为启动预付款；\n2. 交付验收通过后 5 个工作日内支付剩余 50% 尾款。\n\n三、验收机制\n甲方应在收到交付物后 5 个工作日内完成验收；逾期未提出书面异议的，视为验收合格。\n\n四、知识产权与保密\n项目成果知识产权自甲方付清全部合同款项之日起转移至甲方。双方对合作中获悉的商业信息承担保密义务。"

            val docx = withContext(Dispatchers.IO) {
                app.openOffice.exportDocx(title = "商业合作合同_${SimpleDateFormat("MMdd_HHmm", Locale.US).format(Date())}", bodyText = draft).getOrNull()
            }
            if (docx != null && docx.file.exists()) {
                val entry = app.fileAssistant.saveBytes(
                    folder = "docs",
                    prefix = "contract",
                    ext = "docx",
                    bytes = docx.file.readBytes(),
                    mime = "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    caption = "商业合作合同草稿",
                    autoSaveToGallery = false,
                )
                val card = ThreadMediaView(kind = "document", fileId = entry.id, url = entry.localUrl, title = entry.name, locationGuide = entry.displayLocation)
                controller.updateStep(RunStepView(index = 0, state = "ok", op = "contract_docx", target = "✓ 合同 Word 已生成", durationMs = elapsedMs(t0)))
                controller.finishWithMedia(
                    "done",
                    LocalizedText.literal("### ⚖️ 标准合同草稿已生成（Word 可直接编辑）\n\n${draft.take(900)}\n\n> 已保存至 `${entry.displayLocation}`（含回款与默认验收保护条款；重大金额签约前建议再请执业律师复核）。"),
                    listOf(card),
                )
                return true
            }
        }

        // Business Email / Payment Reminder / Resume STAR polish
        val bizKind = when {
            Regex("""(写一?封|帮我写|起草).*(催款|商务邮件|合作邮件|跟进邮件|涨薪|离职|道歉信)""").containsMatchIn(clean) -> "email"
            Regex("""(优化|改写|润色).*(简历|自我介绍|项目经历)""").containsMatchIn(clean) -> "resume"
            else -> return false
        }
        controller.updateStep(RunStepView(index = 0, state = "active", op = "biz_$bizKind", target = if (bizKind == "email") "✉️ 正在撰写得体高效的商务邮件…" else "💼 正在用 STAR 量化法重写简历…"), totalEstimate = 1)
        val prompt = if (bizKind == "email") {
            "请撰写一封专业、不卑不亢、高回复率的中文商务邮件（包含：高打开率主题行 + 简练正文 + 明确下一步时间节点），可直接复制发送：\n$clean"
        } else {
            "你是资深招聘官与职业顾问。请用 STAR 量化法则重写以下简历/项目经历，突出可量化的业务结果与 ROI，给出「优化版」与「3条面试追问应对建议」：\n$clean"
        }
        val out = callWorkLlm(prompt) ?: "已收到需求，请在「模型与多路路由中心」配置任意云端或本地模型后即可一键生成定制版${if (bizKind == "email") "商务邮件" else "STAR 量化简历"}。"
        controller.updateStep(RunStepView(index = 0, state = "ok", op = "biz_$bizKind", target = "✓ 已生成", durationMs = elapsedMs(t0)))
        app.omniCompetitor.rememberLastReply(out)
        controller.finish("done", LocalizedText.literal(out))
        return true
    }

    // =========================================================================
    // 2. ENCRYPTED BUSINESS LEDGER & EXCEL EXPORT
    // =========================================================================

    private suspend fun tryHandleLedger(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        val curMonth = SimpleDateFormat("yyyy-MM", Locale.US).format(Date())

        // Export ledger to real .xlsx
        if (Regex("""(导出.*账单|账本导出|收支导出|生成.*账单excel|导出.*excel)""", RegexOption.IGNORE_CASE).containsMatchIn(clean) &&
            Regex("""(账单|账本|收支|财务|报销)""").containsMatchIn(clean)
        ) {
            val rows = synchronized(lock) { ledger.toList() }
            if (rows.isEmpty()) {
                finishInstant(controller, t0, "ledger", "账本暂无记录", "账本目前是空的。直接说「记一笔收入 3800 客户尾款」或「花了 128 打车见客户」即可记账并随时导出 Excel。")
                return true
            }
            val grid = mutableListOf(listOf("日期", "类型", "金额(元)", "分类", "备注"))
            val df = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            rows.forEach { e ->
                grid.add(listOf(
                    df.format(Date(e.createdAtMs)),
                    if (e.kind == "income") "收入" else "支出",
                    fmtMoney(e.amountCny),
                    e.category,
                    e.note,
                ))
            }
            val res = withContext(Dispatchers.IO) { app.openOffice.exportXlsx("收支账本_$curMonth", grid).getOrNull() }
            if (res != null && res.file.exists()) {
                val entry = app.fileAssistant.saveBytes(
                    folder = "docs",
                    prefix = "ledger_$curMonth",
                    ext = "xlsx",
                    bytes = res.file.readBytes(),
                    mime = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    caption = "财务收支账本 $curMonth",
                    autoSaveToGallery = false,
                )
                val card = ThreadMediaView(
                    kind = "document",
                    fileId = entry.id,
                    url = entry.localUrl,
                    title = entry.name,
                    locationGuide = entry.displayLocation,
                    savedToGallery = false,
                )
                controller.updateStep(RunStepView(index = 0, state = "ok", op = "ledger_xlsx", target = "✓ 已导出 ${entry.name}", durationMs = elapsedMs(t0)))
                controller.finishWithMedia(
                    status = "done",
                    summary = LocalizedText.literal("已将 **${rows.size} 笔**加密收支记录导出为标准 Excel（`${entry.displayLocation}`），可直接发财务或报销归档。"),
                    media = listOf(card),
                )
                return true
            }
        }

        // View monthly revenue / profit summary
        if (Regex("""(这个月赚了多少|本月收支|本月利润|看看账本|查一下账单|财务汇总|我的收入|收支统计)""").containsMatchIn(clean)) {
            val all = synchronized(lock) { ledger.toList() }
            val monthItems = all.filter { it.monthKey == curMonth }
            val inc = monthItems.filter { it.kind == "income" }.sumOf { it.amountCny }
            val exp = monthItems.filter { it.kind == "expense" }.sumOf { it.amountCny }
            val net = inc - exp
            val body = buildString {
                append("### 📊 $curMonth 经营收支总览\n\n")
                append("| 项目 | 金额 |\n| --- | --- |\n")
                append("| 总收入 / 回款 | **+¥${fmtMoney(inc)}** |\n")
                append("| 总支出 / 成本 | **-¥${fmtMoney(exp)}** |\n")
                append("| **本月净结余 / 利润** | **${if (net >= 0) "+" else ""}¥${fmtMoney(net)}** |\n\n")
                if (monthItems.isNotEmpty()) {
                    append("**最近明细**：\n")
                    monthItems.take(8).forEach { e ->
                        val sign = if (e.kind == "income") "+" else "-"
                        append("- `${sign}¥${fmtMoney(e.amountCny)}` · **${e.category}** · ${e.note}\n")
                    }
                    append("\n> 直接说「导出账单 Excel」即可一键生成可报销/对账的 `.xlsx` 表格。")
                } else {
                    append("本月还没有记账记录。直接对我说「记一笔收入 5000 客户项目款」或「花了 85 请客户喝咖啡」即可自动记账。")
                }
            }
            finishInstant(controller, t0, "ledger", "📊 本月净结余 ¥${fmtMoney(net)}", body)
            return true
        }

        // Record Income — tightened so non-money messages (e.g. "收到 12306 短信") are NEVER logged as +¥12306!
        val incMatch = Regex(
            """^(?:帮我)?(?:记一笔收入|记收入|收入|收款|进账|回款|赚了|收到(?:货款|尾款|预付款|转账|红包|报酬|稿费|工资|奖金)?)\s*([¥￥$])?\s*(\d+(?:\.\d+)?)\s*(元|块|rmb|人民币|美金|美元)?\s*(.*)$""",
            RegexOption.IGNORE_CASE,
        ).find(clean)
        if (incMatch != null && !clean.contains("怎么") && !clean.contains("如何")) {
            val prefixSym = incMatch.groupValues[1]
            val amt = incMatch.groupValues[2].toDoubleOrNull()
            val unitSym = incMatch.groupValues[3]
            val noteRaw = incMatch.groupValues[4].trim()
            val startsWithNonMoney = Regex("""^(短信|验证码|通知|消息|电话|邮件|快递|包裹|提醒|报警|条|个|件|次|张|本|份|台|辆|套|瓶|盒|小时|分钟|天|周|月|年|号|位)""").containsMatchIn(noteRaw)
            val isExplicitLedgerVerb = Regex("""^(?:帮我)?(?:记一笔收入|记收入|进账|回款|收款|赚了|收入)""").containsMatchIn(clean)
            val hasMoneyMarker = prefixSym.isNotBlank() || unitSym.isNotBlank()
            if (amt != null && amt > 0 && !startsWithNonMoney && (isExplicitLedgerVerb || hasMoneyMarker)) {
                val note = noteRaw.ifBlank { "项目/业务收入" }
                val cat = inferLedgerCategory(note, isIncome = true)
                val item = LedgerEntry(
                    id = "lg_${UUID.randomUUID().toString().take(8)}",
                    kind = "income",
                    amountCny = amt,
                    category = cat,
                    note = note,
                    monthKey = curMonth,
                )
                synchronized(lock) {
                    ledger.add(0, item)
                    persistLedgerLocked()
                }
                val monthNet = synchronized(lock) {
                    ledger.filter { it.monthKey == curMonth }.sumOf { if (it.kind == "income") it.amountCny else -it.amountCny }
                }
                app.markdownMemory.appendDailyEntry("收入", "+¥${fmtMoney(amt)}（$cat · $note）")
                finishInstant(
                    controller, t0, "ledger", "💰 已入账 +¥${fmtMoney(amt)}",
                    "✓ 已加密记入账本：**+¥${fmtMoney(amt)}**（$cat · $note）。\n本月累计净结余：**¥${fmtMoney(monthNet)}**。",
                )
                return true
            }
        }

        // Record Expense — tightened so quantity phrases (e.g. "拼多多买了2件衣服") are NEVER logged as -¥2!
        val expMatch = Regex(
            """^(?:帮我)?(?:记一笔支出|记支出|支出|花了|花费|消费|报销|买了)\s*([¥￥$])?\s*(\d+(?:\.\d+)?)\s*(元|块|rmb|人民币|美金|美元)?\s*(.*)$""",
            RegexOption.IGNORE_CASE,
        ).find(clean)
        if (expMatch != null && !clean.contains("怎么") && !clean.contains("多少钱")) {
            val prefixSym = expMatch.groupValues[1]
            val amt = expMatch.groupValues[2].toDoubleOrNull()
            val unitSym = expMatch.groupValues[3]
            val noteRaw = expMatch.groupValues[4].trim()
            val startsWithClassifier = Regex("""^(件|个|条|次|张|本|份|台|辆|套|瓶|盒|双|只|把|支|斤|公斤|克|箱|包|袋|小时|分钟|天|周|月|年|号|位|颗|朵|块(?:蛋糕|肉|表|砖))""").containsMatchIn(noteRaw)
            val isExplicitMoneyVerb = Regex("""^(?:帮我)?(?:记一笔支出|记支出|支出|花了|花费|消费|报销)""").containsMatchIn(clean)
            val hasMoneyMarker = prefixSym.isNotBlank() || unitSym.isNotBlank()
            if (amt != null && amt > 0 && !startsWithClassifier && (isExplicitMoneyVerb || hasMoneyMarker)) {
                val note = noteRaw.ifBlank { "日常/办公支出" }
                val cat = inferLedgerCategory(note, isIncome = false)
                val item = LedgerEntry(
                    id = "lg_${UUID.randomUUID().toString().take(8)}",
                    kind = "expense",
                    amountCny = amt,
                    category = cat,
                    note = note,
                    monthKey = curMonth,
                )
                synchronized(lock) {
                    ledger.add(0, item)
                    persistLedgerLocked()
                }
                app.markdownMemory.appendDailyEntry("支出", "-¥${fmtMoney(amt)}（$cat · $note）")
                finishInstant(
                    controller, t0, "ledger", "🧾 已记支出 -¥${fmtMoney(amt)}",
                    "✓ 已记入账本：**-¥${fmtMoney(amt)}**（$cat · $note）。随时说「本月收支」查看利润汇总，或说「导出账单 Excel」。",
                )
                return true
            }
        }

        return false
    }

    // =========================================================================
    // 3. MOBILE CRM PIPELINE & FORMAL PDF QUOTATION GENERATOR
    // =========================================================================

    private suspend fun tryHandleCrmAndQuotation(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        // Generate Formal Send-Ready Quotation PDF ("给张总出一份报价单...")
        if (Regex("""(出|生成|写|做)(一份?)?(正式)?(报价单|合同报价|费用清单|收据单)""").containsMatchIn(clean)) {
            controller.updateStep(RunStepView(index = 0, state = "active", op = "quote_pdf", target = "📄 正在生成正式 PDF 报价单…"), totalEstimate = 2)
            val clientMatch = Regex("""给([^\s，,出生成写做]{1,10})(?:出|做|写|生成)""").find(clean)?.groupValues?.get(1)
            val matchedClient = clientMatch?.let { name -> synchronized(lock) { clients.firstOrNull { it.name.contains(name) } } }
            val clientName = matchedClient?.name ?: clientMatch ?: "尊敬的客户"
            val dateStr = SimpleDateFormat("yyyy年MM月dd日", Locale.CHINA).format(Date())
            val quoteNo = "QT-${SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())}"

            val llmDraft = callWorkLlm(
                """请根据需求生成一份正式、可直接发送给客户的商业报价单正文（纯文本分段，不要 Markdown 符号，包含：报价单号 $quoteNo、客户名称 $clientName、日期 $dateStr、分项报价明细含单价与小计、总计金额、交付周期、付款节点建议 50% 预付款 + 50% 验收尾款、有效期 15 天）：
                |$clean
                |${if (matchedClient != null) "CRM 客户备注：预算 ¥${fmtMoney(matchedClient.dealAmountCny)}，备注：${matchedClient.notes}" else ""}""".trimMargin(),
            )
            val docBody = llmDraft ?: buildString {
                append("商业服务报价单\n")
                append("报价单号：$quoteNo    日期：$dateStr\n")
                append("客户名称：$clientName\n\n")
                append("一、项目与服务明细\n")
                append("1. 核心方案设计与交付实施 — 按需核算（详见补充需求：$clean）\n")
                if (matchedClient != null && matchedClient.dealAmountCny > 0) {
                    append("预计项目总额：人民币 ¥${fmtMoney(matchedClient.dealAmountCny)} 元\n")
                }
                append("\n二、付款方式与有效期\n")
                append("1. 签约启动支付 50% 预付款，成果验收通过后支付 50% 尾款。\n")
                append("2. 本报价单自出具之日起 15 个自然日内有效。\n")
            }
            val pdfRes = withContext(Dispatchers.IO) {
                app.openOffice.exportPdf(title = "报价单_${clientName}_$quoteNo", bodyText = docBody).getOrNull()
            }
            if (pdfRes != null && pdfRes.file.exists()) {
                val entry = app.fileAssistant.saveBytes(
                    folder = "docs",
                    prefix = "quote_${clientName.take(8)}",
                    ext = "pdf",
                    bytes = pdfRes.file.readBytes(),
                    mime = "application/pdf",
                    caption = "正式报价单 · $clientName",
                    autoSaveToGallery = false,
                )
                val card = ThreadMediaView(
                    kind = "document",
                    fileId = entry.id,
                    url = entry.localUrl,
                    title = entry.name,
                    locationGuide = entry.displayLocation,
                    savedToGallery = false,
                )
                controller.updateStep(RunStepView(index = 0, state = "ok", op = "quote_pdf", target = "✓ 报价单 PDF 已生成", durationMs = elapsedMs(t0)))
                controller.finishWithMedia(
                    status = "done",
                    summary = LocalizedText.literal("### 📄 正式报价单已就绪（`$quoteNo`）\n\n$docBody\n\n- **PDF 位置**：`${entry.displayLocation}`（可直接点击下方「分享」发到微信给客户）。"),
                    media = listOf(card),
                )
                return true
            }
        }

        // List CRM clients / pipeline
        if (Regex("""(看看|查看)(我的)?(客户列表|所有客户|客户管道|待跟进客户|crm)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val list = synchronized(lock) { clients.toList() }
            if (list.isEmpty()) {
                finishInstant(
                    controller, t0, "crm", "客户库为空",
                    "还没有录入客户。直接对我说：`记录客户 张总 预算20000 下周二要方案 备注小程序定制`，我就帮你管好客户管道与回款进度。",
                )
                return true
            }
            val totalPipe = list.filter { it.stage != "已成交" }.sumOf { it.dealAmountCny }
            val closedAmt = list.filter { it.stage == "已成交" }.sumOf { it.dealAmountCny }
            val body = buildString {
                append("### 🤝 客户管道 CRM（共 ${list.size} 位 · 跟进中 ¥${fmtMoney(totalPipe)} · 已成交 ¥${fmtMoney(closedAmt)}）\n\n")
                append("| 客户 | 阶段 | 预算/金额 | 下次跟进 / 备注 |\n| --- | --- | --- | --- |\n")
                list.forEach { c ->
                    append("| **${c.name}** | `${c.stage}` | ¥${fmtMoney(c.dealAmountCny)} | ${listOf(c.nextFollowUp, c.notes).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "-" }} |\n")
                }
                append("\n> 直接说「给 张总 出一份报价单」或「把 张总 改成已成交 金额22000」即可跟进成交。")
            }
            finishInstant(controller, t0, "crm", "🤝 CRM 客户 ${list.size} 位", body)
            return true
        }

        // Update existing client stage ("把张总改成已成交 金额22000")
        Regex("""(?:把|将)?客户?([^\s，,状改]{1,10})(?:状态)?(?:改成|更新为|推进到)(线索|意向跟进|意向|报价中|已成交|待回款)(.*)""").find(clean)?.let { m ->
            val nameQ = m.groupValues[1].trim()
            val stage = if (m.groupValues[2] == "意向") "意向跟进" else m.groupValues[2]
            val rest = m.groupValues[3].trim()
            val amt = parseAmountYuan(rest)
            val updated = synchronized(lock) {
                val idx = clients.indexOfFirst { it.name.contains(nameQ, true) }
                if (idx < 0) return@synchronized null
                val cur = clients[idx]
                val next = cur.copy(
                    stage = stage,
                    dealAmountCny = amt ?: cur.dealAmountCny,
                    notes = if (rest.isNotBlank()) "${cur.notes}；$rest".trim('；') else cur.notes,
                    updatedAtMs = System.currentTimeMillis(),
                )
                clients[idx] = next
                persistCrmLocked()
                next
            }
            if (updated != null) {
                if (stage == "已成交" && updated.dealAmountCny > 0) {
                    val curMonth = SimpleDateFormat("yyyy-MM", Locale.US).format(Date())
                    synchronized(lock) {
                        ledger.add(0, LedgerEntry(
                            id = "lg_${UUID.randomUUID().toString().take(8)}",
                            kind = "income",
                            amountCny = updated.dealAmountCny,
                            category = "客户成交",
                            note = "${updated.name} 成交入账",
                            monthKey = curMonth,
                        ))
                        persistLedgerLocked()
                    }
                }
                finishInstant(
                    controller, t0, "crm", "✓ ${updated.name} → $stage",
                    "已更新客户 **${updated.name}** 为 **`$stage`**（金额 ¥${fmtMoney(updated.dealAmountCny)}）${if (stage == "已成交" && updated.dealAmountCny > 0) "，并已自动计入本月收入账本！" else "。"}",
                )
                return true
            }
        }

        // Add new CRM client ("记录客户 张总 预算2万 下周二要方案 备注小程序")
        Regex("""^(?:记录|新增|添加|录入)客户\s*[:：]?\s*([^\s，,]{1,12})(.*)$""").find(clean)?.let { m ->
            val name = m.groupValues[1].trim()
            val rest = m.groupValues[2].trim()
            val amt = parseAmountYuan(rest) ?: 0.0
            val follow = Regex("""((?:明天|后天|下周[一二三四五六日天]|周[一二三四五六日天]|\d+月\d+日)[^，,。]*)""").find(rest)?.groupValues?.get(1).orEmpty()
            val client = CrmClient(
                id = "cli_${UUID.randomUUID().toString().take(8)}",
                name = name,
                stage = if (rest.contains("报价")) "报价中" else "意向跟进",
                dealAmountCny = amt,
                nextFollowUp = follow,
                notes = rest,
            )
            synchronized(lock) {
                clients.removeAll { it.name.equals(name, true) }
                clients.add(0, client)
                persistCrmLocked()
            }
            app.markdownMemory.appendDailyEntry("客户", "录入客户 $name（预算 ¥${fmtMoney(amt)} · $rest）")
            finishInstant(
                controller, t0, "crm", "🤝 已录入客户 $name",
                "已将客户 **${client.name}** 存入加密 CRM（阶段：`${client.stage}` · 预算：¥${fmtMoney(client.dealAmountCny)}）。\n随时说「给 ${client.name} 出一份报价单」即可一键生成正式 PDF 报价单发给对方。",
            )
            return true
        }

        return false
    }

    // =========================================================================
    // 4. MEETING MINUTES & AUTO-SYNTHESIZED WEEKLY REPORT
    // =========================================================================

    private suspend fun tryHandleMeetingAndWeeklyReport(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        // Meeting Minutes ("整理会议纪要：..." or from live audio transcript!)
        if (Regex("""(整理|生成|写)(一份?)?(会议纪要|纪要)""").containsMatchIn(clean)) {
            val rawNotes = clean.replace(Regex("""^.*?(?:会议纪要|纪要)\s*[:：]?\s*"""), "").trim()
            val liveTranscript = app.liveMediaCompanion.recentTranscriptSummary(20)
            val sourceText = rawNotes.ifBlank { liveTranscript }
            if (sourceText.isBlank()) {
                finishInstant(controller, t0, "meeting", "等待会议内容", "请直接把会议记录发给我（或在开会时先说「陪我听写」开启实时录音转写），我立刻帮你整理成带责任人与截止时间的正式会议纪要和 Word 文档。")
                return true
            }
            controller.updateStep(RunStepView(index = 0, state = "active", op = "meeting", target = "📝 正在提炼会议结论与待办清单…"), totalEstimate = 2)
            val prompt = """请将以下原始会议记录整理成清晰、可直接发群/归档的「正式会议纪要」，包含：
1. 核心结论（3 条以内）
2. 行动待办表（Markdown 表格：待办事项 | 负责人 | 截止时间 | 优先级）
3. 遗留风险与需跟进项
原始记录：
$sourceText"""
            val minutes = callWorkLlm(prompt) ?: buildString {
                append("### 📝 会议纪要（${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())}）\n\n")
                append("**原始记录要点**：\n$sourceText\n\n")
                append("**建议待办**：\n| 待办事项 | 负责人 | 截止时间 |\n| --- | --- | --- |\n| 确认核心方案与排期 | 待指派 | 本周内 |\n")
            }
            val saved = app.fileAssistant.saveBytes(
                folder = "docs",
                prefix = "meeting_${SimpleDateFormat("MMdd_HHmm", Locale.US).format(Date())}",
                ext = "md",
                bytes = minutes.toByteArray(Charsets.UTF_8),
                mime = "text/markdown",
                caption = "会议纪要",
                autoSaveToGallery = false,
            )
            val card = ThreadMediaView(kind = "artifact", fileId = saved.id, url = saved.localUrl, title = saved.name, locationGuide = saved.displayLocation)
            controller.updateStep(RunStepView(index = 0, state = "ok", op = "meeting", target = "✓ 会议纪要已归档", durationMs = elapsedMs(t0)))
            controller.finishWithMedia("done", LocalizedText.literal(minutes), listOf(card))
            return true
        }

        // Auto-Synthesized Weekly Work Report ("帮我生成本周工作周报")
        if (Regex("""(生成|写|汇总)(一份?)?(本周|这周)?(工作)?(周报|日报)""").containsMatchIn(clean) && !low.contains("word") && !low.contains("docx")) {
            controller.updateStep(RunStepView(index = 0, state = "active", op = "weekly", target = "📈 正在汇总日志、客户与成果生成周报…"), totalEstimate = 2)
            val dailyLog = app.markdownMemory.readTodayDaily()
            val curMonth = SimpleDateFormat("yyyy-MM", Locale.US).format(Date())
            val monthInc = synchronized(lock) { ledger.filter { it.monthKey == curMonth && it.kind == "income" }.sumOf { it.amountCny } }
            val activeClients = synchronized(lock) { clients.take(4).joinToString("、") { "${it.name}(${it.stage})" } }
            val extra = clean.replace(Regex("""^.*?(?:周报|日报)\s*[:：]?\s*"""), "").trim()

            val prompt = """请根据以下真实工作痕迹与用户补充，写一份向上级汇报或个人复盘用的高水准「结构化工作周报」（量化成果 + 推进中 + 下周重点 + 需协调资源，言简意赅、拒绝空话）：
- 今日/近期日志：${dailyLog.take(800)}
- 客户跟进：${activeClients.ifBlank { "无" }}
- 本月回款/收入：¥${fmtMoney(monthInc)}
- 用户补充：$extra"""
            val report = callWorkLlm(prompt) ?: buildString {
                append("### 📈 工作周报（${SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())}）\n\n")
                append("**一、本周核心产出**\n")
                if (extra.isNotBlank()) append("- $extra\n")
                if (monthInc > 0) append("- 业务回款 / 收入入账：¥${fmtMoney(monthInc)}\n")
                if (activeClients.isNotBlank()) append("- 重点客户推进：$activeClients\n")
                append("\n**二、下周核心计划**\n- 持续推进高意向客户成交转化与关键里程碑交付。\n\n")
                append("> 需要导出 Word 版发老板？直接说「把这份周报生成 Word」。")
            }
            controller.updateStep(RunStepView(index = 0, state = "ok", op = "weekly", target = "✓ 周报已生成", durationMs = elapsedMs(t0)))
            controller.finish("done", LocalizedText.literal(report))
            return true
        }

        return false
    }

    // =========================================================================
    // 5. MONETIZATION & E-COMMERCE GROWTH FACTORY
    // =========================================================================

    private suspend fun tryHandleMonetizationContent(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        if (Regex("""^(?:记一条?笔记|记个?备忘|闪念|memo|制作闪卡|新建工作流|运行工作流)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            return false
        }
        val kind = when {
            Regex("""(小红书|种草笔记|图文带货).*(写|生成|文案|爆款|笔记)|(写|生成).*小红书""").containsMatchIn(clean) -> "xhs"
            Regex("""(抖音|短视频|带货).*(口播|脚本|文案)|(写|生成).*(口播脚本|带货脚本)""").containsMatchIn(clean) -> "douyin_script"
            Regex("""(闲鱼|朋友圈|私域).*(卖货|出二手|文案|转化)""").containsMatchIn(clean) -> "xianyu"
            Regex("""(竞品卖点|竞品定价|市场选品|赚钱思路|变现方案|副业变现)""").containsMatchIn(clean) -> "market"
            else -> return false
        }

        controller.updateStep(
            RunStepView(
                index = 0,
                state = "active",
                op = "growth_$kind",
                target = when (kind) {
                    "xhs" -> "🔥 正在生成高点击小红书爆款图文方案…"
                    "douyin_script" -> "🎬 正在编写逐秒黄金3秒抖音带货口播脚本…"
                    "xianyu" -> "💸 正在撰写去AI味高信任闲鱼/私域成交文案…"
                    else -> "📈 正在全网检索并分析竞品卖点与定价策略…"
                },
            ),
            totalEstimate = 2,
        )

        val liveWeb = if (kind == "market") {
            val res = runCatching { app.searchEngine.search(clean.take(48)) }.getOrNull()
            res?.hits?.take(4)?.joinToString("\n") { "- ${it.title}：${it.snippet}" }.orEmpty()
        } else ""

        val prompt = when (kind) {
            "xhs" -> """你是百万粉小红书商业变现操盘手。针对以下需求，直接输出可直接发布的高转化笔记（拒绝空泛 AI 味）：
1. 5 个高点击率爆款标题（含情绪钩子与具体数字）
2. 封面大字文案建议
3. 正文结构（痛点代入 → 实测对比 → 利益点 → 评论区引导词）
4. 8 个精准长尾流量标签
需求：$clean"""
            "douyin_script" -> """你是头部抖音千川带货编导。针对以下产品/主题，输出可直接开拍的 60 秒高转化口播脚本（Markdown 表格：时间段 | 画面动作 | 逐字口播词）：
- 0-3s 黄金留人钩子（反常识/痛点直击）
- 4-20s 痛点放大 + 场景演示
- 21-45s 核心卖点对比 + 信任背书
- 46-60s 价格锚点 + 限时逼单话术
需求：$clean"""
            "xianyu" -> """你是闲鱼与微信私域高转化卖家。请写一段极其自然、像真人实拍转手/推荐的成交文案（去 AI 味、不浮夸、建立信任、包含价格锚点与防鸽子话术），并给出 3 句常见砍价回复模板：
需求：$clean"""
            else -> """你是务实的商业增长与电商选品顾问。结合以下实时网络信息，给出可落地赚钱的执行拆解（目标人群 → 竞品定价带表格 → 差异化切入卖点 → 低成本冷启动获客动作）：
需求：$clean
实时资料：
$liveWeb"""
        }

        val result = callWorkLlm(prompt) ?: buildString {
            append("### 🚀 商业变现执行模板\n\n")
            if (liveWeb.isNotBlank()) append("**实时市场参考**：\n$liveWeb\n\n")
            append("1. **黄金开头钩子**：用具体价格/痛点数字在 3 秒内抓住精准买家。\n")
            append("2. **信任证据**：展示真实实拍/前后对比/成本拆解，消除下单顾虑。\n")
            append("3. **明确成交指令**：给出单一低门槛动作（评论关键词/领券/加微领清单）。\n\n")
            append("> 在模型设置中接入云端模型后，即可生成完整逐字稿和竞品定价表。")
        }

        controller.updateStep(RunStepView(index = 0, state = "ok", op = "growth_$kind", target = "✓ 变现方案已生成", durationMs = elapsedMs(t0)))
        app.omniCompetitor.rememberLastReply(result)
        controller.finish("done", LocalizedText.literal(result))
        return true
    }

    // =========================================================================
    // HELPERS & ENCRYPTED PERSISTENCE
    // =========================================================================

    private suspend fun callWorkLlm(prompt: String): String? = withContext(Dispatchers.IO) {
        val systemPrompt = "你是顶级商业生产力与实战赚钱顾问，回答直接给出可复制使用的成品文案、表格、报价单或精确数据，拒绝空话套话。"
        val cfg = app.settings.primaryRouteConfig.value
        val activeId = cfg.activeProfileId.trim()
        val primary = runCatching { app.resolvePrimaryRouteSnapshot() }.getOrNull()
        val isCharityActive = cfg.isBuiltInCharity ||
            activeId == ai.sol.next.settings.SolSettingsStore.BUILTIN_CHARITY_QUOTA ||
            activeId == ai.sol.next.settings.SolSettingsStore.BUILTIN_DEEPSEEK_FLASH ||
            activeId == ai.sol.next.settings.SolSettingsStore.BUILTIN_DEEPSEEK_PRO ||
            primary?.isBuiltInCharity == true
        val isLocalActive = cfg.allowKeylessLocal ||
            (cfg.baseUrl.isNotBlank() && SolCcSwitchStore.isLocalEndpoint(cfg.baseUrl)) ||
            primary?.allowKeylessLocal == true
        val isExplicitCustomActive = activeId.isNotBlank() &&
            activeId != ai.sol.next.settings.SolSettingsStore.CCSWITCH_ACTIVE_PROFILE_ID &&
            activeId != "legacy_custom"

        // Always resolve through app.resolvePrimaryRouteSnapshot() / app.mesh FIRST so ¥5.00 charity quota,
        // local endpoints, and explicit custom profiles NEVER cross-spend saved BYOK CC-Switch keys!
        if (app.hasConfiguredModelApi()) {
            val viaMesh = runCatching {
                app.mesh.quickChat(
                    systemPrompt = systemPrompt,
                    userText = prompt,
                    history = emptyList(),
                ).trim().takeIf { it.isNotBlank() }
            }.getOrNull()
            if (!viaMesh.isNullOrBlank()) return@withContext viaMesh
        }
        if (isCharityActive || isLocalActive || isExplicitCustomActive) {
            return@withContext null
        }

        val candidates = app.ccSwitch.failoverCandidates("chat")
        for ((idx, active) in candidates.withIndex()) {
            val apiKey = active.apiKey.trim()
            val baseUrl = active.baseUrl.trim()
            val model = ai.sol.next.core.net.SolProviderGateway.enforceDeepSeekV41Flash(active.chatModel.trim().ifBlank { "deepseek-flash" }, active.baseUrl)
            if (!app.ccSwitch.isProfileConfigured(active)) continue
            val normBase = SolProviderGateway.normalizeGatewayBaseUrl(baseUrl).ifBlank { baseUrl.trimEnd('/') }
            val endpoint = if (normBase.endsWith("/chat/completions")) normBase else "$normBase/chat/completions"
            val payload = buildJsonObject {
                put("model", model)
                put("temperature", 0.45)
                put("max_tokens", 1600)
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "system")
                        put("content", systemPrompt)
                    })
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", prompt)
                    })
                })
            }
            val reqBuilder = Request.Builder()
                .url(endpoint)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            if (apiKey.isNotBlank()) reqBuilder.header("Authorization", "Bearer $apiKey")
            app.ccSwitch.recordUsage(active.id, failoverTriggered = idx > 0)
            val ans = runCatching {
                http.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                    root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
                        ?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull?.trim()
                }
            }.getOrNull()
            if (!ans.isNullOrBlank()) return@withContext ans
        }
        null
    }

    private fun parseAmountYuan(text: String): Double? {
        Regex("""(\d+(?:\.\d+)?)\s*万""").find(text)?.groupValues?.get(1)?.toDoubleOrNull()?.let { return it * 10_000.0 }
        Regex("""(?:预算|金额|报价|大概|约|¥)\s*(\d+(?:\.\d+)?)""").find(text)?.groupValues?.get(1)?.toDoubleOrNull()?.let { return it }
        return null
    }

    private fun inferLedgerCategory(note: String, isIncome: Boolean): String = if (isIncome) {
        when {
            Regex("""(尾款|首款|项目|开发|外包|咨询|服务)""").containsMatchIn(note) -> "项目接单"
            Regex("""(带货|佣金|广告|商单|小红书|抖音|流量)""").containsMatchIn(note) -> "内容变现"
            Regex("""(卖|订单|闲鱼|店铺|货款)""").containsMatchIn(note) -> "电商销售"
            else -> "业务收入"
        }
    } else {
        when {
            Regex("""(打车|高铁|机票|加油|差旅|酒店)""").containsMatchIn(note) -> "差旅交通"
            Regex("""(咖啡|请客|吃饭|餐|招待)""").containsMatchIn(note) -> "商务招待"
            Regex("""(投流|广告|千川|薯条|推广|样品|进货)""").containsMatchIn(note) -> "推广与进货"
            Regex("""(软件|服务器|域名|办公|耗材)""").containsMatchIn(note) -> "办公软件"
            else -> "经营支出"
        }
    }

    private fun fmtMoney(v: Double): String {
        val rounded = (v * 100.0).roundToInt() / 100.0
        return if (rounded % 1.0 == 0.0) String.format(Locale.US, "%.0f", rounded) else String.format(Locale.US, "%.2f", rounded)
    }

    private fun elapsedMs(t0: Long): Long = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)

    private fun finishInstant(
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
        op: String,
        target: String,
        body: String,
    ) {
        controller.updateStep(RunStepView(index = 0, state = "ok", op = op, target = target, durationMs = elapsedMs(t0)), totalEstimate = 1)
        app.omniCompetitor.rememberLastReply(body)
        controller.finish("done", LocalizedText.literal(body))
    }

    private fun loadAll() {
        synchronized(lock) {
            if (ledgerFile.isFile) {
                runCatching {
                    val plain = cipher.decrypt(ledgerFile.readBytes()).toString(Charsets.UTF_8)
                    ledger = json.decodeFromString<List<LedgerEntry>>(plain).toMutableList()
                }
            }
            if (crmFile.isFile) {
                runCatching {
                    val plain = cipher.decrypt(crmFile.readBytes()).toString(Charsets.UTF_8)
                    clients = json.decodeFromString<List<CrmClient>>(plain).toMutableList()
                }
            }
            if (todoFile.isFile) {
                runCatching {
                    val plain = cipher.decrypt(todoFile.readBytes()).toString(Charsets.UTF_8)
                    todos = json.decodeFromString<List<WorkTodo>>(plain).toMutableList()
                }
            }
        }
    }

    private fun persistTodosLocked() {
        runCatching {
            val enc = cipher.encrypt(json.encodeToString(todos.take(200)).toByteArray(Charsets.UTF_8))
            SolLocalCipher.writeBytesAtomically(todoFile, enc)
        }
    }

    private fun persistLedgerLocked() {
        runCatching {
            val enc = cipher.encrypt(json.encodeToString(ledger.take(500)).toByteArray(Charsets.UTF_8))
            SolLocalCipher.writeBytesAtomically(ledgerFile, enc)
        }
    }

    private fun persistCrmLocked() {
        runCatching {
            val enc = cipher.encrypt(json.encodeToString(clients.take(200)).toByteArray(Charsets.UTF_8))
            SolLocalCipher.writeBytesAtomically(crmFile, enc)
        }
    }
}
