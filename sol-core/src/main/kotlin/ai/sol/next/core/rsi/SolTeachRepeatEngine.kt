/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.rsi

import ai.sol.next.core.privacy.SolPrivacyRedactor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Sol Next System-0 Parameterized Workflow Crystallizer
 * Parameterized Reusable Workflow Macro Engine.
 *
 * Turns any multi-step goal or completed task into a clean parameterized skill macro with
 * `{{slot}}` inputs, deterministic sub-goal checkpoints, and 1-tap replay — plus ships with
 * 10 curated everyday Pro Workflow Macros ready out of the box with zero setup.
 */
class SolTeachRepeatEngine(
    private val storeFile: File,
) {
    @Serializable
    data class WorkflowMacro(
        val id: String,
        val title: String,
        val subtitle: String,
        val category: String = "自建技能",
        val promptTemplate: String,
        val slots: List<String> = emptyList(),
        val defaultValues: Map<String, String> = emptyMap(),
        val stepHints: List<String> = emptyList(),
        val builtIn: Boolean = false,
        val runCount: Int = 0,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    @Serializable
    private data class StoreBlob(
        val version: Int = 1,
        val customMacros: List<WorkflowMacro> = emptyList(),
        val builtInRunCounts: Map<String, Int> = emptyMap(),
    )

    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private val customMacros = mutableListOf<WorkflowMacro>()
    private val builtInCounts = LinkedHashMap<String, Int>()
    private val _macros = MutableStateFlow<List<WorkflowMacro>>(emptyList())
    val macros: StateFlow<List<WorkflowMacro>> = _macros.asStateFlow()

    init {
        loadFromDisk()
        publishLocked()
    }

    fun allMacros(): List<WorkflowMacro> = _macros.value

    /** Saves or updates a user-authored "Teach & Repeat" workflow macro. */
    fun saveMacro(
        title: String,
        promptTemplate: String,
        subtitle: String = "Teach & Repeat 可复用技能",
        category: String = "自建技能",
        defaultValues: Map<String, String> = emptyMap(),
        stepHints: List<String> = emptyList(),
        existingId: String = "",
    ): WorkflowMacro = synchronized(lock) {
        val cleanTemplate = promptTemplate.trim().take(1_200)
        val cleanTitle = title.trim().ifBlank { cleanTemplate.take(18) }.take(40)
        val extractedSlots = extractSlots(cleanTemplate)
        val now = System.currentTimeMillis()
        val existingIdx = if (existingId.isNotBlank()) customMacros.indexOfFirst { it.id == existingId } else -1
        val saved = if (existingIdx >= 0) {
            customMacros[existingIdx].copy(
                title = cleanTitle,
                subtitle = subtitle.trim().ifBlank { "Teach & Repeat 可复用技能" }.take(60),
                category = category.trim().ifBlank { "自建技能" }.take(16),
                promptTemplate = cleanTemplate,
                slots = extractedSlots,
                defaultValues = defaultValues,
                stepHints = stepHints.take(10),
            ).also { customMacros[existingIdx] = it }
        } else {
            WorkflowMacro(
                id = "tr_" + UUID.randomUUID().toString().replace("-", "").take(10),
                title = cleanTitle,
                subtitle = subtitle.trim().ifBlank { "Teach & Repeat 可复用技能" }.take(60),
                category = category.trim().ifBlank { "自建技能" }.take(16),
                promptTemplate = cleanTemplate,
                slots = extractedSlots,
                defaultValues = defaultValues,
                stepHints = stepHints.take(10),
                builtIn = false,
                runCount = 0,
                createdAtMs = now,
            ).also { customMacros.add(0, it) }
        }
        while (customMacros.size > MAX_CUSTOM_MACROS) customMacros.removeAt(customMacros.lastIndex)
        persistLocked()
        publishLocked()
        saved
    }

    /**
     * One-tap **Teach & Repeat Capture**: captures a completed task's intent + verified step trail
     * into a reusable parameterized macro that replays the full workflow reliably next time.
     */
    fun captureFromCompletedTask(
        title: String,
        intent: String,
        stepLogs: List<String> = emptyList(),
    ): WorkflowMacro {
        val hints = stepLogs
            .map { SolPrivacyRedactor.redact(it.trim()) }
            .filter { it.length >= 4 && !it.startsWith("[") }
            .distinct()
            .take(6)
        val cleanSubtitle = if (hints.isNotEmpty()) "录制于真实任务 · ${hints.size} 步示范路径" else "从已完成任务一键保存"
        val safeIntent = SolPrivacyRedactor.redact(intent.trim())
        return saveMacro(
            title = SolPrivacyRedactor.redact(title.trim()).ifBlank { safeIntent.take(18) },
            promptTemplate = safeIntent,
            subtitle = cleanSubtitle,
            category = "录制技能",
            stepHints = hints,
        )
    }

    fun deleteMacro(id: String): Boolean = synchronized(lock) {
        val removed = customMacros.removeAll { it.id == id && !it.builtIn }
        if (removed) {
            persistLocked()
            publishLocked()
        }
        removed
    }

    fun recordRun(id: String) = synchronized(lock) {
        val idx = customMacros.indexOfFirst { it.id == id }
        if (idx >= 0) {
            val prev = customMacros[idx]
            customMacros[idx] = prev.copy(runCount = prev.runCount + 1)
        } else if (BUILT_IN_MACROS.any { it.id == id }) {
            builtInCounts[id] = (builtInCounts[id] ?: 0) + 1
        } else {
            return
        }
        persistLocked()
        publishLocked()
    }

    private fun loadFromDisk() {
        synchronized(lock) {
            val candidates = listOf(
                storeFile,
                File(storeFile.parentFile, "${storeFile.name}.bak"),
                File(storeFile.parentFile, "${storeFile.name}.tmp"),
            )
            var blob: StoreBlob? = null
            for (cand in candidates) {
                if (!cand.isFile) continue
                blob = runCatching { json.decodeFromString<StoreBlob>(cand.readText(Charsets.UTF_8)) }.getOrNull()
                if (blob != null) break
            }
            if (blob != null) {
                customMacros.clear()
                customMacros.addAll(blob.customMacros.take(MAX_CUSTOM_MACROS))
                builtInCounts.clear()
                builtInCounts.putAll(blob.builtInRunCounts)
            }
        }
    }

    private fun persistLocked() {
        runCatching {
            storeFile.parentFile?.mkdirs()
            val payload = json.encodeToString(
                StoreBlob(
                    customMacros = customMacros.toList(),
                    builtInRunCounts = builtInCounts.toMap(),
                ),
            ).toByteArray(Charsets.UTF_8)
            val tmp = File(storeFile.parentFile, "${storeFile.name}.tmp")
            val bak = File(storeFile.parentFile, "${storeFile.name}.bak")
            FileOutputStream(tmp).use { fos ->
                fos.write(payload)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (storeFile.isFile && storeFile.length() > 2L) {
                runCatching {
                    Files.copy(storeFile.toPath(), bak.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
            val moved = runCatching {
                Files.move(tmp.toPath(), storeFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                true
            }.getOrElse {
                runCatching {
                    Files.move(tmp.toPath(), storeFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    true
                }.getOrDefault(false)
            }
            if (!moved && !tmp.renameTo(storeFile)) {
                storeFile.writeBytes(payload)
                tmp.delete()
            }
        }
    }

    private fun publishLocked() {
        val builtins = BUILT_IN_MACROS.map { b ->
            b.copy(runCount = builtInCounts[b.id] ?: 0)
        }
        _macros.value = customMacros.toList() + builtins
    }

    companion object {
        private const val MAX_CUSTOM_MACROS = 80
        private val SLOT_REGEX = Regex("""\{\{([^{}]{1,20})\}\}""")

        /** Extracts distinct `{{slot}}` parameter names in order of appearance. */
        fun extractSlots(template: String): List<String> =
            SLOT_REGEX.findAll(template)
                .map { it.groupValues[1].trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .toList()

        /** Renders a macro prompt by substituting user values (falling back to defaults) + step hints. */
        fun renderPrompt(macro: WorkflowMacro, values: Map<String, String> = emptyMap()): String {
            var rendered = SLOT_REGEX.replace(macro.promptTemplate) { m ->
                val slot = m.groupValues[1].trim()
                values[slot]?.trim()?.takeIf { it.isNotEmpty() }
                    ?: macro.defaultValues[slot]?.trim()?.takeIf { it.isNotEmpty() }
                    ?: slot
            }.trim()
            if (macro.stepHints.isNotEmpty()) {
                rendered += "\n[Teach & Repeat 示范路径参考：${macro.stepHints.take(5).joinToString(" -> ")}]"
            }
            return rendered
        }

        val BUILT_IN_MACROS: List<WorkflowMacro> = listOf(
            WorkflowMacro(
                id = "builtin_price_compare",
                title = "全网三平台比价调研",
                subtitle = "淘宝 · 京东 · 拼多多同款比价并生成对比表",
                category = "购物比价",
                promptTemplate = "帮我在淘宝、京东和拼多多依次搜索「{{商品名称}}」，对比各平台前 3 个高销量正规店铺的价格、规格与优惠后实付价，最后整理成一份结构化比价报告并给出最划算购买建议",
                slots = listOf("商品名称"),
                defaultValues = mapOf("商品名称" to "AirPods Pro 2"),
                builtIn = true,
            ),
            WorkflowMacro(
                id = "builtin_order_audit",
                title = "消费账单分类汇总",
                subtitle = "自动翻阅订单明细，按月/品类汇总支出",
                category = "财务对账",
                promptTemplate = "帮我打开{{购物平台}}查看{{时间范围}}的所有订单明细，把所有订单完整翻阅核对后，按月份与商品品类分类统计笔数与总金额，生成详细消费对账报告",
                slots = listOf("购物平台", "时间范围"),
                defaultValues = mapOf("购物平台" to "拼多多", "时间范围" to "今年"),
                builtIn = true,
            ),
            WorkflowMacro(
                id = "builtin_travel_plan",
                title = "差旅机酒比价规划",
                subtitle = "携程/飞猪查直飞航班与酒店，输出行程单",
                category = "差旅出行",
                promptTemplate = "帮我打开携程查询{{出发日期}}从{{出发城市}}飞往{{目的城市}}的直飞航班价格，并筛选市中心高评分舒适酒店，整理成一份含航班时间、价格与酒店推荐的出行方案报告",
                slots = listOf("出发日期", "出发城市", "目的城市"),
                defaultValues = mapOf("出发日期" to "下周五", "出发城市" to "上海", "目的城市" to "北京"),
                builtIn = true,
            ),
            WorkflowMacro(
                id = "builtin_morning_brief",
                title = "早安设备与待办速览",
                subtitle = "零打扰读取电量/存储/今日日程并推送简报",
                category = "效率办公",
                promptTemplate = "帮我读取手机当前电量、剩余存储、内存和今日日历日程安排，顺便总结最近重要通知，整理成一份清爽的今日早安简报",
                slots = emptyList(),
                builtIn = true,
            ),
            WorkflowMacro(
                id = "builtin_phone_checkup",
                title = "手机深度体检与广告清理",
                subtitle = "全面检查电池/存储/内存并安全关闭弹窗",
                category = "系统管家",
                promptTemplate = "帮我全面检查手机当前的电量健康、剩余存储空间、运行内存与网络状态，排查屏幕是否有烦人弹窗并安全关闭，最后给出一份优化建议报告",
                slots = emptyList(),
                builtIn = true,
            ),
            WorkflowMacro(
                id = "builtin_parcel_tracker",
                title = "快递物流全进度追踪",
                subtitle = "自动打开菜鸟/购物平台汇总在途包裹",
                category = "生活服务",
                promptTemplate = "帮我打开菜鸟裹裹或淘宝查看所有待收货快递的最新物流节点、预计送达时间和取件码，整理成一份清晰的快递进度清单",
                slots = emptyList(),
                builtIn = true,
            ),
            WorkflowMacro(
                id = "builtin_food_picker",
                title = "外卖高分美食筛选",
                subtitle = "按口味与预算自动筛选高评分高优惠店铺",
                category = "生活服务",
                promptTemplate = "帮我打开美团外卖搜索「{{想吃什么}}」，筛选评分 4.7 以上且配送费低的热门店铺前 5 家，对比满减后人均价格与招牌菜，整理推荐清单供我拍板（不要下单付款）",
                slots = listOf("想吃什么"),
                defaultValues = mapOf("想吃什么" to "轻食沙拉"),
                builtIn = true,
            ),
            WorkflowMacro(
                id = "builtin_bilingual_digest",
                title = "当前页面双语精读提炼",
                subtitle = "识别外语屏幕内容并生成中文结构化笔记",
                category = "跨语精读",
                promptTemplate = "请识别当前屏幕的全部内容，如果是外语请准确翻译为中文，并提炼出核心观点、关键数据和可执行的待办清单",
                slots = emptyList(),
                builtIn = true,
            ),
            WorkflowMacro(
                id = "builtin_report_sync_feishu",
                title = "汇总历史报告并同步飞书",
                subtitle = "自动检索本会话历史报告合并并推送飞书",
                category = "效率办公",
                promptTemplate = "请调用 task_report_query 查询本会话之前的全部历史任务报告，整合成一份完整总结报告，然后通过 connector_plugin 推送到飞书",
                slots = emptyList(),
                builtIn = true,
            ),
            WorkflowMacro(
                id = "builtin_game_autopilot",
                title = "后台虚拟屏游戏托管",
                subtitle = "独立后台屏实时运行，完全不打扰主屏使用",
                category = "游戏托管",
                promptTemplate = "帮我在后台独立虚拟屏打开{{游戏名称}}并开启实时视觉伺服操作，帮我稳健运营争取胜利",
                slots = listOf("游戏名称"),
                defaultValues = mapOf("游戏名称" to "金铲铲之战"),
                builtIn = true,
            ),
        )
    }
}
