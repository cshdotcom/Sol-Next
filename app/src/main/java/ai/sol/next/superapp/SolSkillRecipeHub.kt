/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import android.content.Context
import android.net.Uri
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * **4-Team Consensus Killer Feature #2 — 社区 Skill 配方广场 (`.sol.md` 一键运行 & 导入导出)**
 *
 * Pre-loads the 6 highest-demand everyday + geek recipes voted by Antigravity + Carbon + Opus 5.5 + Codex,
 * supports `.sol.md` export/import and `sol://skill/import?title=...&prompt=...&mode=...` deep links!
 * All payment-related recipes are strictly READ-ONLY audit by default and enforce the manual
 * Slide-to-Confirm payment safety guardrail.
 */
class SolSkillRecipeHub(context: Context) {

    @Serializable
    data class SkillRecipe(
        val id: String,
        val icon: String,
        val title: String,
        val subtitle: String,
        val category: String, // "daily" | "vscreen" | "geek" | "custom"
        val badge: String,
        val recommendedMode: String, // "auto" | "chat_only" | "device" | "browser"
        val usesVirtualScreen: Boolean = false,
        val readOnlySafe: Boolean = true,
        val promptTemplate: String,
        val author: String = "Sol Official",
        val builtIn: Boolean = true,
    )

    private val appContext = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val customFile = File(File(appContext.filesDir, "skills"), "custom_recipes_v1.json")
    private val lock = Any()

    fun listRecipes(): List<SkillRecipe> = synchronized(lock) {
        builtInRecipes() + loadCustomLocked()
    }

    fun listRecipesJson(): String = json.encodeToString(listRecipes())

    fun upsertCustomRecipe(recipe: SkillRecipe): Boolean {
        val cleanTitle = recipe.title.trim().take(36)
        val cleanPrompt = recipe.promptTemplate.trim().take(2000)
        if (cleanTitle.isBlank() || cleanPrompt.isBlank()) return false
        val normalized = recipe.copy(
            id = recipe.id.trim().ifBlank { "custom_" + UUID.randomUUID().toString().take(8) },
            title = cleanTitle,
            subtitle = recipe.subtitle.trim().take(64).ifBlank { "自定义配方" },
            promptTemplate = cleanPrompt,
            builtIn = false,
        )
        synchronized(lock) {
            val cur = loadCustomLocked().toMutableList()
            cur.removeAll { it.id == normalized.id || it.title.equals(normalized.title, ignoreCase = true) }
            cur.add(0, normalized)
            saveCustomLocked(cur.take(50))
        }
        return true
    }

    fun importFromMarkdownOrDeepLink(raw: String): Pair<Boolean, String> {
        val text = raw.trim()
        if (text.isBlank()) return false to "请粘贴 .sol.md 配方内容或 sol://skill/import 链接"

        val embeddedDeepLink = Regex("""sol://skill/import\?[^\s`"'<>]+""", RegexOption.IGNORE_CASE).find(text)?.value
        val deepLinkSource = when {
            text.startsWith("sol://", ignoreCase = true) -> text
            embeddedDeepLink != null -> embeddedDeepLink
            else -> null
        }

        val recipe = if (deepLinkSource != null) {
            val uri = Uri.parse(deepLinkSource)
            val title = uri.getQueryParameter("title")?.trim().orEmpty()
            val prompt = uri.getQueryParameter("prompt")?.trim().orEmpty()
            if (title.isBlank() || prompt.isBlank()) {
                return false to "配方深链缺少 title 或 prompt 参数"
            }
            val authorFromMd = Regex("""^-\s*\*\*作者\*\*[：:]\s*(.+)$""", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)?.trim()
            SkillRecipe(
                id = "custom_" + UUID.randomUUID().toString().take(8),
                icon = uri.getQueryParameter("icon")?.ifBlank { "✨" } ?: "✨",
                title = title.take(36),
                subtitle = uri.getQueryParameter("subtitle")?.take(64) ?: "社区分享配方",
                category = "custom",
                badge = if (text.startsWith("sol://", ignoreCase = true)) "社区导入" else ".sol.md",
                recommendedMode = uri.getQueryParameter("mode")?.ifBlank { "auto" } ?: "auto",
                usesVirtualScreen = uri.getQueryParameter("vscreen") == "1",
                promptTemplate = prompt.take(2000),
                author = uri.getQueryParameter("author")?.ifBlank { authorFromMd ?: "Community" } ?: (authorFromMd ?: "Community"),
                builtIn = false,
            )
        } else {
            // Parse `.sol.md` format cleanly: extract `# Title`, `> Subtitle`, metadata fields, and `## 配方执行指令` body without mangling headers
            val lines = text.lines()
            val title = lines.firstOrNull { it.trim().startsWith("# ") }?.trim()?.removePrefix("# ")?.trim()
                ?: lines.firstOrNull { it.trim().isNotEmpty() }?.trim()?.take(32)
                ?: "自定义 Skill 配方"
            val subtitle = lines.firstOrNull { it.trim().startsWith("> ") }?.trim()?.removePrefix("> ")?.trim()
                ?: "从 .sol.md 导入的自动化配方"
            val author = Regex("""^-\s*\*\*作者\*\*[：:]\s*(.+)$""", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)?.trim().orEmpty().ifBlank { "User" }
            val mode = Regex("""^-\s*\*\*推荐模式\*\*[：:]\s*`?([a-z_]+)`?""", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)?.trim().orEmpty().ifBlank { "auto" }
            val usesVScreen = text.contains("0.3 后台虚拟屏") || text.contains("vscreen=1")
            val promptSectionIdx = lines.indexOfFirst { it.trim().startsWith("## 配方执行指令") }
            val body = if (promptSectionIdx >= 0) {
                lines.drop(promptSectionIdx + 1)
                    .takeWhile { it.trim() != "---" && !it.trim().startsWith("一键导入 Sol Next") }
                    .joinToString("\n").trim()
            } else {
                lines.filterNot { line ->
                    val t = line.trim()
                    t.startsWith("# ") || t.startsWith("> ") || t.startsWith("- **作者**") ||
                        t.startsWith("- **推荐模式**") || t.startsWith("- **安全边界**") ||
                        t == "---" || t.startsWith("一键导入 Sol Next")
                }.joinToString("\n").trim()
            }.ifBlank { text }
            SkillRecipe(
                id = "custom_" + UUID.randomUUID().toString().take(8),
                icon = "🧩",
                title = title.take(36),
                subtitle = subtitle.take(64),
                category = "custom",
                badge = ".sol.md",
                recommendedMode = mode,
                usesVirtualScreen = usesVScreen,
                promptTemplate = body.take(2000),
                author = author,
                builtIn = false,
            )
        }

        upsertCustomRecipe(recipe)
        return true to "✓ 已导入社区配方「${recipe.title}」"
    }

    fun exportRecipeMarkdown(id: String): Pair<String, String>? {
        val r = listRecipes().firstOrNull { it.id == id } ?: return null
        val deepLink = "sol://skill/import?title=${Uri.encode(r.title)}&subtitle=${Uri.encode(r.subtitle)}&mode=${Uri.encode(r.recommendedMode)}&vscreen=${if (r.usesVirtualScreen) "1" else "0"}&prompt=${Uri.encode(r.promptTemplate)}"
        val md = buildString {
            append("# ${r.title}\n\n")
            append("> ${r.subtitle}\n\n")
            append("- **作者**：${r.author}\n")
            append("- **推荐模式**：`${r.recommendedMode}`${if (r.usesVirtualScreen) " + `0.3 后台虚拟屏`" else ""}\n")
            append("- **安全边界**：${if (r.readOnlySafe) "只读/人工确认安全红线" else "执行需人工确认"}\n\n")
            append("## 配方执行指令\n\n")
            append("${r.promptTemplate}\n\n")
            append("---\n")
            append("一键导入 Sol Next：`").append(deepLink).append("`\n")
        }
        return "${r.id}.sol.md" to md
    }

    private fun loadCustomLocked(): List<SkillRecipe> {
        if (!customFile.isFile) return emptyList()
        return runCatching { json.decodeFromString<List<SkillRecipe>>(customFile.readText()) }.getOrDefault(emptyList())
    }

    private fun saveCustomLocked(list: List<SkillRecipe>) {
        runCatching {
            customFile.parentFile?.mkdirs()
            customFile.writeText(json.encodeToString(list))
        }
    }

    companion object {
        fun builtInRecipes(): List<SkillRecipe> = listOf(
            SkillRecipe(
                id = "snap_calendar",
                icon = "📅",
                title = "群通知一眼转系统日历",
                subtitle = "粘贴/分享家长群或工作群通知，提取时间地点携带物并免权限直开日历草稿",
                category = "daily",
                badge = "每日刚需",
                recommendedMode = "chat_only",
                promptTemplate = "请帮我把以下通知提取为清晰的日程（时间、地点、需携带物品），并准备好可直接存入系统日历的草稿：",
            ),
            SkillRecipe(
                id = "snap_pickup",
                icon = "📦",
                title = "快递取件码大字核销板",
                subtitle = "汇总多条快递短信，自动过滤银行/登录验证码，生成到站可逐个勾掉的大字清单",
                category = "daily",
                badge = "每日刚需",
                recommendedMode = "chat_only",
                promptTemplate = "请帮我提取以下短信里的快递取件码和对应驿站（严格忽略验证码），整理成核销清单：",
            ),
            SkillRecipe(
                id = "voice_polish",
                icon = "💬",
                title = "长语音秒变高情商回复",
                subtitle = "口语碎念一键整理成得体、保留精确日期数字、可直接发微信/邮件的回复",
                category = "daily",
                badge = "高频实用",
                recommendedMode = "chat_only",
                promptTemplate = "请把下面这段口语整理成礼貌、简洁、保留全部日期数字与问题的微信回复（给出 1 条最可直接发送的版本）：",
            ),
            SkillRecipe(
                id = "sub_audit_vscreen",
                icon = "🛡️",
                title = "自动续费 / 免密支付只读体检",
                subtitle = "在 0.3 后台虚拟屏只读巡检免密扣款项并汇总年度支出报告（绝不自动扣款或擅自点击）",
                category = "vscreen",
                badge = "0.3 虚拟屏",
                recommendedMode = "device",
                usesVirtualScreen = true,
                readOnlySafe = true,
                promptTemplate = "/plan 帮我制定并执行手机「自动续费与免密支付只读体检」清单：严格只读查看订阅与扣款项，绝不自动点击支付或解约，最终输出一份含年度总费用估算的 Markdown 体检报告工件。",
            ),
            SkillRecipe(
                id = "price_compare_vscreen",
                icon = "⚖️",
                title = "多平台同款比价助手",
                subtitle = "用极速内置浏览器或 0.3 后台虚拟屏并行查价，汇总真实到手价与避坑点，结算前锁定人工确认",
                category = "vscreen",
                badge = "不抢主屏",
                recommendedMode = "browser",
                usesVirtualScreen = true,
                readOnlySafe = true,
                promptTemplate = "/teamwork 帮我并行对比多平台同款商品的真实到手价、优缺点与避坑点，生成清晰比价表 Markdown 工件（绝不自动下单）：",
            ),
            SkillRecipe(
                id = "oncall_triage",
                icon = "🚨",
                title = "通勤 30 秒 On-Call 救火台",
                subtitle = "串联 GitHub / 飞书 / TG 连接器，自动拉取报错并输出可折叠诊断报告与修复草案",
                category = "geek",
                badge = "极客爆款",
                recommendedMode = "chat_only",
                promptTemplate = "/teamwork 结合我的 GitHub/飞书连接器排查最新线上报错，输出结构化根因分析与最小化修复方案 Markdown 工件：",
            ),
        )
    }
}
