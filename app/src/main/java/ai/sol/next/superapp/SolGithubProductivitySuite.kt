/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.superapp

import ai.sol.next.SolNextApp
import ai.sol.next.core.net.SolSharedHttp
import ai.sol.next.core.v2.LocalizedText
import ai.sol.next.core.v2.RunStepView
import ai.sol.next.core.v2.SolLocalFrontendPort
import ai.sol.next.core.v2.ThreadMediaView
import ai.sol.next.plugins.SolQrCodeUtil
import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringReader
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * **Sol Clean-Room GitHub Top-Trending Productivity Suite (`SolGithubProductivitySuite`)**
 *
 * 100% original Apache-2.0 Kotlin implementations inspired by the highest-starred open-source
 * productivity tools on GitHub — zero copied code, zero third-party GPL dependencies, and
 * triggered PURELY via effortless natural voice & text conversation:
 *  1. **Bi-Directional `[[WikiLink]]` Notes & Mermaid Knowledge Graph** (Obsidian / Logseq / Memos class)
 *  2. **SM-2 Spaced-Repetition Flashcard Engine** (Anki / SuperMemo class)
 *  3. **Multi-Step Automation Workflows & Webhook Pipelines** (n8n / Activepieces / Dify class)
 *  4. **Web-to-Clean-Markdown Extractor & Native RSS/Atom Feed Aggregator** (MarkItDown / FreshRSS class)
 *  5. **Offline Developer & Office Swiss-Army Utilities + QR PNG Generator** (IT-Tools / DevToys class)
 */
class SolGithubProductivitySuite(private val app: SolNextApp) {

    @Serializable
    data class WikiNote(
        val id: String,
        val title: String,
        val content: String,
        val tags: List<String> = emptyList(),
        val links: List<String> = emptyList(),
        val updatedAtMs: Long = System.currentTimeMillis(),
    )

    @Serializable
    data class Flashcard(
        val id: String,
        val question: String,
        val answer: String,
        val repetitions: Int = 0,
        val intervalDays: Int = 1,
        val easeFactor: Double = 2.5,
        val nextReviewAtMs: Long = System.currentTimeMillis(),
    )

    @Serializable
    data class WorkflowPipeline(
        val id: String,
        val name: String,
        val steps: List<String>,
        val webhookUrl: String = "",
        val lastRunAtMs: Long = 0L,
    )

    @Serializable
    data class RssFeedSub(
        val id: String,
        val title: String,
        val url: String,
        val addedAtMs: Long = System.currentTimeMillis(),
    )

    private val suiteDir = File(app.filesDir, "sol_productivity_suite").apply { mkdirs() }
    private val notesFile = File(suiteDir, "wiki_notes_v1.json")
    private val cardsFile = File(suiteDir, "flashcards_sm2_v1.json")
    private val flowsFile = File(suiteDir, "workflows_v1.json")
    private val rssFile = File(suiteDir, "rss_feeds_v1.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    private val lock = Any()
    private val secureRand = SecureRandom()
    private val http by lazy {
        SolSharedHttp.newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(24, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    if (isBlockedHostLiteral(hostname)) {
                        throw UnknownHostException("SSRF 安全策略已拦截内网或本机主机：$hostname")
                    }
                    val addrs = Dns.SYSTEM.lookup(hostname)
                    if (addrs.isEmpty() || addrs.any { isBlockedInetAddress(it) }) {
                        throw UnknownHostException("SSRF 安全策略已拦截解析到内网/环回段的域名：$hostname")
                    }
                    return addrs
                }
            })
            .build()
    }

    private var notes: MutableList<WikiNote> = mutableListOf()
    private var cards: MutableList<Flashcard> = mutableListOf()
    private var workflows: MutableList<WorkflowPipeline> = mutableListOf()
    private var feeds: MutableList<RssFeedSub> = mutableListOf()
    @Volatile private var activeQuizCardId: String = ""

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

        // 1. Offline Swiss-Army Utilities & QR PNG Generator (IT-Tools / DevToys — <10ms, 0 Token!)
        if (tryHandleSwissArmyUtils(clean, low, controller, t0)) return true

        // 2. Bi-Directional [[WikiLink]] Notes & Live Mermaid Knowledge Graph (Obsidian / Memos)
        if (tryHandleWikiNotes(clean, low, controller, t0)) return true

        // 3. SM-2 Spaced-Repetition Flashcards (Anki)
        if (tryHandleFlashcards(clean, low, controller, t0)) return true

        // 4. Multi-Step Workflow & Webhook Pipelines (n8n / Activepieces)
        if (tryHandleWorkflows(clean, low, controller, t0)) return true

        // 5. MarkItDown Web-to-Markdown + Native RSS/Atom Feed Reader (MarkItDown / FreshRSS)
        if (tryHandleWebMarkdownAndRss(clean, low, controller, t0)) return true

        return false
    }

    // =========================================================================
    // 1. OFFLINE SWISS-ARMY UTILITIES & QR GENERATOR (IT-Tools / DevToys)
    // =========================================================================

    private fun tryHandleSwissArmyUtils(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        // Real PNG QR Code Generator (require explicit generation intent; never hijack conceptual questions like "qr code 原理是什么")
        val wantsQrGen = Regex(
            """(?:生成|做个|转为|转成|变成|制作|画个).{0,8}二维码|(?:generate|create|make|turn\s+into).{0,20}qr\s*code|qr\s*code\s*(?:generator|生成)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(clean)
        val isQrQuestion = Regex(
            """(原理|是什么|怎么扫|如何扫|如何识别|为什么|介绍|解释|区别|what\s+is|how\s+does|scan\s+qr)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(clean)
        if (wantsQrGen && !isQrQuestion) {
            val payload = extractHttpUrl(clean)
                ?: clean.replace(Regex("""^(?:把|将|帮我)?|(?:生成|做个|转为|变成)?二维码[:：]?\s*"""), "").trim()
            if (payload.isNotBlank()) {
                val bmp = SolQrCodeUtil.generateQrBitmap(payload, 640)
                if (bmp != null) {
                    val bos = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
                    val entry = app.fileAssistant.saveBytes(
                        folder = "images",
                        prefix = "qr_${System.currentTimeMillis() % 10000}",
                        ext = "png",
                        bytes = bos.toByteArray(),
                        mime = "image/png",
                        caption = "二维码：${payload.take(48)}",
                        autoSaveToGallery = true,
                    )
                    val card = ThreadMediaView(
                        kind = "image",
                        fileId = entry.id,
                        url = entry.localUrl,
                        title = entry.name,
                        locationGuide = entry.displayLocation,
                        savedToGallery = entry.savedToGallery,
                    )
                    controller.updateStep(RunStepView(index = 0, state = "ok", op = "qr_gen", target = "✓ 已生成高清二维码", durationMs = elapsedMs(t0)))
                    controller.finishWithMedia("done", LocalizedText.literal("已为 `$payload` 生成高清二维码并同步保存至相册与 `Sol 文件助手`。"), listOf(card))
                    return true
                }
            }
        }

        // Strong Password Generator
        if (Regex("""(生成|来个|随机).{0,8}(强密码|密码|password)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val len = Regex("""(\d{1,2})\s*位""").find(clean)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(8, 48) ?: 16
            val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#$%&*_-"
            val pwd = (1..len).map { alphabet[secureRand.nextInt(alphabet.length)] }.joinToString("")
            finishInstant(controller, t0, "util_pwd", "🔐 已本地生成 ${len} 位强密码", "本地安全随机生成的 **$len 位强密码**（零云端传输）：\n\n```\n$pwd\n```")
            return true
        }

        // UUID Generator
        if (Regex("""^(生成\s*uuid|来个\s*uuid|uuid)$""", RegexOption.IGNORE_CASE).matches(clean)) {
            val u = UUID.randomUUID().toString()
            finishInstant(controller, t0, "util_uuid", "✓ UUID v4", "`$u`")
            return true
        }

        // Base64 Encode / Decode
        Regex("""^base64\s*(编码|encode)\s*[:：]?\s*([\s\S]+)$""", RegexOption.IGNORE_CASE).find(clean)?.let { m ->
            val enc = Base64.encodeToString(m.groupValues[2].trim().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            finishInstant(controller, t0, "util_b64", "✓ Base64 编码", "```\n$enc\n```")
            return true
        }
        Regex("""^base64\s*(解码|decode)\s*[:：]?\s*([\s\S]+)$""", RegexOption.IGNORE_CASE).find(clean)?.let { m ->
            val dec = runCatching { String(Base64.decode(m.groupValues[2].trim(), Base64.DEFAULT), Charsets.UTF_8) }.getOrElse { "Base64 格式无效" }
            finishInstant(controller, t0, "util_b64", "✓ Base64 解码", "```\n$dec\n```")
            return true
        }

        // SHA-256 Hash
        Regex("""^(?:计算|求)?\s*sha256\s*[:：]?\s*([\s\S]+)$""", RegexOption.IGNORE_CASE).find(clean)?.let { m ->
            val digest = MessageDigest.getInstance("SHA-256").digest(m.groupValues[1].trim().toByteArray(Charsets.UTF_8))
            val hex = digest.joinToString("") { "%02x".format(it) }
            finishInstant(controller, t0, "util_hash", "✓ SHA-256 摘要", "`$hex`")
            return true
        }

        // Unix Timestamp Converter
        if (Regex("""^(当前时间戳|现在时间戳|unix\s*timestamp)$""", RegexOption.IGNORE_CASE).matches(clean)) {
            val ms = System.currentTimeMillis()
            val sec = ms / 1000L
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.getDefault()).format(Date(ms))
            finishInstant(controller, t0, "util_ts", "⏱️ 当前时间戳", "- 秒级：`$sec`\n- 毫秒级：`$ms`\n- 本地时间：`$fmt`")
            return true
        }
        Regex("""(?:时间戳转换|转换时间戳|timestamp)\s*[:：]?\s*(\d{10,13})""", RegexOption.IGNORE_CASE).find(clean)?.let { m ->
            val rawNum = m.groupValues[1].toLongOrNull() ?: return false
            val ms = if (m.groupValues[1].length == 10) rawNum * 1000L else rawNum
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss EEEE z", Locale.getDefault()).format(Date(ms))
            finishInstant(controller, t0, "util_ts", "⏱️ 时间戳转换", "`${m.groupValues[1]}` → **$fmt**")
            return true
        }

        // JSON Formatter / Validator
        Regex("""^(?:格式化|校验|美化)\s*json\s*[:：]?\s*([\s\S]+)$""", RegexOption.IGNORE_CASE).find(clean)?.let { m ->
            val rawJson = m.groupValues[1].trim()
            val formatted = runCatching {
                val elem = json.parseToJsonElement(rawJson)
                json.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), elem)
            }.getOrElse { err -> return finishInstant(controller, t0, "util_json", "JSON 语法有误", "JSON 校验失败：`${err.message}`").let { true } }
            finishInstant(controller, t0, "util_json", "✓ JSON 校验通过", "```json\n$formatted\n```")
            return true
        }

        return false
    }

    // =========================================================================
    // 2. BI-DIRECTIONAL [[WIKILINK]] NOTES & MERMAID KNOWLEDGE GRAPH (Obsidian)
    // =========================================================================

    private fun tryHandleWikiNotes(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        // Render Live Mermaid Knowledge Graph of user's notes!
        if (Regex("""(画出|生成|看看)(我的)?(知识图谱|双链图谱|笔记关系图)""").containsMatchIn(clean)) {
            val all = synchronized(lock) { notes.toList() }
            if (all.isEmpty()) {
                finishInstant(controller, t0, "graph", "知识图谱为空", "还没有双链笔记。直接说 `记一条笔记 #增长 [[抖音脚本]] 配合 [[投流ROI]] 提升转化`，我立刻为你织出可视化知识图谱。")
                return true
            }
            val lines = mutableListOf("flowchart LR")
            val edgeSet = LinkedHashSet<String>()
            all.take(15).forEachIndexed { idx, n ->
                val srcId = "N$idx"
                val safeTitle = n.title.replace("\"", "").take(14)
                if (n.links.isEmpty()) {
                    edgeSet.add("  $srcId[\"$safeTitle\"]")
                } else {
                    n.links.forEachIndexed { j, target ->
                        val tid = "L_${target.hashCode().toUInt().toString(16).take(5)}"
                        edgeSet.add("  $srcId[\"$safeTitle\"] --> $tid(\"${target.replace("\"", "").take(14)}\")")
                    }
                }
            }
            lines.addAll(edgeSet.take(24))
            val body = "### 🕸️ 你的双链知识图谱（共 ${all.size} 条笔记）\n\n```mermaid\n${lines.joinToString("\n")}\n```"
            finishInstant(controller, t0, "graph", "🕸️ 知识图谱已绘制", body)
            return true
        }

        // Query Backlinks for [[Topic]]
        Regex("""(?:查看|查)\s*\[\[([^\]]+)\]\]\s*(?:的)?(?:反向链接|反链|关联笔记)""").find(clean)?.let { m ->
            val topic = m.groupValues[1].trim()
            val hits = synchronized(lock) {
                notes.filter { n -> n.links.any { it.equals(topic, true) } || n.content.contains(topic, true) }
            }
            val body = if (hits.isEmpty()) {
                "暂时还没有笔记链接到 `[[$topic]]`。"
            } else {
                "### 🔗 `[[$topic]]` 反向链接（${hits.size} 条）\n" +
                    hits.joinToString("\n") { "- **${it.title}**（${it.tags.joinToString(" ")}）：${it.content.take(90)}" }
            }
            finishInstant(controller, t0, "wikilink", "🔗 命中 ${hits.size} 条反链", body)
            return true
        }

        // List / Search Notes
        if (Regex("""(看看|查看)(我的)?(双链笔记|所有笔记|笔记列表|memos)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val all = synchronized(lock) { notes.toList() }
            val body = if (all.isEmpty()) {
                "暂无双链笔记。直接说 `记一条笔记 #复盘 本周 [[客户CRM]] 成交提升，同步进 [[知识库]]` 即可记录。"
            } else {
                "### 🗒️ 双链笔记库（共 ${all.size} 条）\n" +
                    all.take(12).joinToString("\n") { n ->
                        val tStr = if (n.tags.isNotEmpty()) " `${n.tags.joinToString(" ")}`" else ""
                        "- **${n.title}**$tStr：${n.content.take(80)}"
                    } + "\n\n> 说「画出我的知识图谱」可一键生成可视化 Mermaid 关系图。"
            }
            finishInstant(controller, t0, "notes", "🗒️ 共 ${all.size} 条笔记", body)
            return true
        }

        // Quick-Capture Note / Memo with #tags & [[WikiLinks]]
        Regex("""^(?:记一条?笔记|记个?备忘|闪念|memo)\s*[:：]?\s*([\s\S]+)$""", RegexOption.IGNORE_CASE).find(clean)?.let { m ->
            val content = m.groupValues[1].trim()
            if (content.length >= 2) {
                val tags = Regex("""#([\u4e00-\u9fffA-Za-z0-9_\-]+)""").findAll(content).map { "#${it.groupValues[1]}" }.distinct().toList()
                val links = Regex("""\[\[([^\]]+)\]\]""").findAll(content).map { it.groupValues[1].trim() }.filter { it.isNotBlank() }.distinct().toList()
                val title = content.replace(Regex("""#[\u4e00-\u9fffA-Za-z0-9_\-]+"""), "").replace("[[", "").replace("]]", "").trim().take(18).ifBlank { "笔记" }
                val note = WikiNote(
                    id = "nt_${UUID.randomUUID().toString().take(8)}",
                    title = title,
                    content = content,
                    tags = tags,
                    links = links,
                )
                synchronized(lock) {
                    notes.add(0, note)
                    persistNotesLocked()
                }
                // Auto-index into Local RAG Vault for instant chat grounding!
                runCatching { app.localRag.addNote(title = "笔记·$title", rawText = content, sourceKind = "note") }
                finishInstant(
                    controller, t0, "notes", "🗒️ 已存入双链笔记与知识库",
                    "✓ 已存入双链笔记 **${note.title}**${if (tags.isNotEmpty()) " · 标签：`${tags.joinToString(" ")}`" else ""}${if (links.isNotEmpty()) " · 关联：${links.joinToString("、") { "`[[$it]]`" }}" else ""}（已同步索引至本机 RAG 知识库）。",
                )
                return true
            }
        }

        return false
    }

    // =========================================================================
    // 3. SM-2 SPACED-REPETITION FLASHCARDS (Anki)
    // =========================================================================

    private fun tryHandleFlashcards(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        // Create a flashcard ("制作闪卡：问 ... 答 ...")
        Regex("""(?:制作|新建|添加|记一张?)(?:闪卡|记忆卡片)\s*[:：]?\s*问[:：]?\s*(.+?)\s+答[:：]?\s*(.+)""").find(clean)?.let { m ->
            val q = m.groupValues[1].trim()
            val a = m.groupValues[2].trim()
            val card = Flashcard(id = "fc_${UUID.randomUUID().toString().take(8)}", question = q, answer = a)
            synchronized(lock) {
                cards.add(0, card)
                persistCardsLocked()
            }
            finishInstant(
                controller, t0, "anki", "🃏 已创建 SM-2 闪卡",
                "✓ 已录入间隔重复记忆卡片（SM-2 算法）：\n- **问题**：$q\n- **答案**：$a\n\n随时说「复习闪卡」开始今日抽查。",
            )
            return true
        }

        // Grade active flashcard ("闪卡记住了" / "闪卡一般" / "闪卡忘了" / "没记住" / "forgot" / "hard" ...)
        val gradeRegex = Regex(
            """^(?:闪卡\s*)?(?:记住了?|答对了?|太简单|简单|一般|模糊|不太记得|忘了|忘记了?|没记住|不记得了?|easy|good|hard|again|forgot)$""",
            RegexOption.IGNORE_CASE,
        )
        if (activeQuizCardId.isNotBlank() && gradeRegex.matches(clean)) {
            val quality = when {
                // Check negative / forgotten responses FIRST so "没记住" never matches positive "记住"!
                low.contains("没记住") ||
                    low.contains("不记得") ||
                    low.contains("忘了") ||
                    low.contains("忘记") ||
                    low.contains("forgot") ||
                    low.contains("again") -> 1
                low.contains("不太记得") ||
                    low.contains("模糊") ||
                    low.contains("一般") ||
                    low.contains("hard") -> 3
                low.contains("简单") ||
                    low.contains("记住") ||
                    low.contains("答对") ||
                    low.contains("easy") ||
                    low.contains("good") -> 5
                else -> 1
            }
            val updated = synchronized(lock) {
                val idx = cards.indexOfFirst { it.id == activeQuizCardId }
                if (idx < 0) return@synchronized null
                val c = applySm2(cards[idx], quality)
                cards[idx] = c
                persistCardsLocked()
                c
            }
            activeQuizCardId = ""
            if (updated != null) {
                finishInstant(
                    controller, t0, "anki", "✓ SM-2 记忆曲线已更新",
                    "**标准答案**：${updated.answer}\n\n已按 SM-2 遗忘曲线排期：下次复习间隔 **${updated.intervalDays} 天**（难度系数 `EF = ${String.format(Locale.US, "%.2f", updated.easeFactor)}`）。说「复习闪卡」继续下一张。",
                )
                return true
            }
        }

        // Start reviewing due flashcards
        if (Regex("""(复习闪卡|抽查.*卡片|开始背卡片|今日闪卡)""").containsMatchIn(clean)) {
            val now = System.currentTimeMillis()
            val due = synchronized(lock) { cards.filter { it.nextReviewAtMs <= now } }
            val next = due.firstOrNull() ?: synchronized(lock) { cards.firstOrNull() }
            if (next == null) {
                finishInstant(controller, t0, "anki", "闪卡库为空", "还没有制作记忆卡片。直接说：`制作闪卡：问 投流保本ROI怎么算 答 售价除以单单毛利` 即可开始 SM-2 科学记忆。")
                return true
            }
            activeQuizCardId = next.id
            finishInstant(
                controller, t0, "anki", "🃏 闪卡抽查（待复习 ${due.size} 张）",
                "### 🃏 请回忆这道题：\n\n**问题**：${next.question}\n\n想好后告诉我「**记住了**」「**一般**」或「**忘了**」，我来核对答案并自动按 SM-2 算法排下次复习时间。",
            )
            return true
        }

        return false
    }

    /** Authentic SuperMemo-2 (SM-2) spaced-repetition interval update. */
    private fun applySm2(card: Flashcard, quality: Int): Flashcard {
        val q = quality.coerceIn(0, 5)
        val nextReps: Int
        val nextInterval: Int
        if (q < 3) {
            nextReps = 0
            nextInterval = 1
        } else {
            nextReps = card.repetitions + 1
            nextInterval = when (nextReps) {
                1 -> 1
                2 -> 6
                else -> (card.intervalDays * card.easeFactor).roundToInt().coerceAtLeast(1)
            }
        }
        val nextEf = (card.easeFactor + (0.1 - (5 - q) * (0.08 + (5 - q) * 0.02))).coerceAtLeast(1.3)
        return card.copy(
            repetitions = nextReps,
            intervalDays = nextInterval,
            easeFactor = nextEf,
            nextReviewAtMs = System.currentTimeMillis() + nextInterval * 86_400_000L,
        )
    }

    // =========================================================================
    // 4. MULTI-STEP AUTOMATION WORKFLOWS & WEBHOOK PIPELINES (n8n / Dify)
    // =========================================================================

    private suspend fun tryHandleWorkflows(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        // Direct Webhook JSON POST ("推送 Webhook https://... 内容 ...")
        if (low.contains("webhook") && Regex("""https?://\S+""", RegexOption.IGNORE_CASE).containsMatchIn(clean) && Regex("""(推送|发送|调用|触发)""").containsMatchIn(clean)) {
            val rawUrl = Regex("""https?://\S+""", RegexOption.IGNORE_CASE).find(clean)?.value.orEmpty()
            val url = sanitizeUrl(rawUrl)
            val msg = clean.replace(rawUrl, "").replace(Regex("""(推送|发送|调用|触发|webhook|内容)[:：]?\s*""", RegexOption.IGNORE_CASE), "").trim().ifBlank { "Sol Next 自动化通知" }
            controller.updateStep(RunStepView(index = 0, state = "active", op = "webhook", target = "⚡ 正在推送 Webhook…"), totalEstimate = 1)
            val (ok, detail) = postWebhookJson(url, msg)
            controller.updateStep(RunStepView(index = 0, state = if (ok) "ok" else "failed", op = "webhook", target = detail, durationMs = elapsedMs(t0)))
            controller.finish(if (ok) "done" else "failed", LocalizedText.literal(detail))
            return true
        }

        // List workflows
        if (Regex("""(看看|查看)(我的)?(工作流|自动化流|workflow)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val all = synchronized(lock) { workflows.toList() }
            val body = if (all.isEmpty()) {
                "当前还没有保存多步工作流。直接说：`新建工作流 每日AI商机：搜索今日AI融资 -> 存入文件`，随后随时说「运行工作流 每日AI商机」一键串行执行。"
            } else {
                "### ⚙️ 自动化工作流（${all.size} 条）\n" +
                    all.joinToString("\n") { w -> "- **${w.name}**：${w.steps.joinToString(" → ")}" }
            }
            finishInstant(controller, t0, "workflow", "⚙️ 工作流列表", body)
            return true
        }

        // Create workflow ("新建工作流 名称：步骤1 -> 步骤2 -> 步骤3")
        Regex("""^(?:新建|创建)工作流\s+([^：:\s]{2,24})\s*[:：]\s*(.+)$""").find(clean)?.let { m ->
            val name = m.groupValues[1].trim()
            val rawSteps = m.groupValues[2].split(Regex("""\s*(?:->|→|然后|再)\s*""")).map { it.trim() }.filter { it.isNotBlank() }
            val webhook = extractHttpUrl(m.groupValues[2]).orEmpty()
            if (rawSteps.isNotEmpty()) {
                val wf = WorkflowPipeline(id = "wf_${UUID.randomUUID().toString().take(8)}", name = name, steps = rawSteps, webhookUrl = webhook)
                synchronized(lock) {
                    workflows.removeAll { it.name.equals(name, true) }
                    workflows.add(0, wf)
                    persistFlowsLocked()
                }
                finishInstant(
                    controller, t0, "workflow", "⚙️ 工作流已创建 · $name",
                    "✓ 已创建多步自动化工作流 **${wf.name}**（共 ${wf.steps.size} 步）：\n" +
                        wf.steps.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n") +
                        "\n\n直接说「运行工作流 ${wf.name}」即可自动串行跑通。",
                )
                return true
            }
        }

        // Run saved workflow
        Regex("""^(?:运行|执行|启动)工作流\s*[:：]?\s*(.+)$""").find(clean)?.let { m ->
            val q = m.groupValues[1].trim()
            val wf = synchronized(lock) { workflows.firstOrNull { it.name.contains(q, true) } }
            if (wf == null) {
                finishInstant(controller, t0, "workflow", "未找到工作流", "没有找到名为「$q」的工作流，说「看看我的工作流」查看已有列表。")
                return true
            }
            var pipeData = ""
            val logs = mutableListOf<String>()
            var anyFailed = false
            wf.steps.forEachIndexed { idx, step ->
                controller.updateStep(RunStepView(index = idx, state = "active", op = "wf_step", target = "步骤 ${idx + 1}/${wf.steps.size}：$step"), totalEstimate = wf.steps.size)
                val stepT0 = System.nanoTime()
                var stepOk = true
                when {
                    step.contains("搜") || step.contains("查") -> {
                        val query = step.replace(Regex("""^(?:搜索|搜一下|查一下|网上查)\s*"""), "").ifBlank { wf.name }
                        val res = runCatching { app.searchEngine.search(query) }
                            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                            .getOrNull()
                        if (res != null && res.ok && res.hits.isNotEmpty()) {
                            pipeData = res.hits.take(4).joinToString("\n") { "- **${it.title}**：${it.snippet}" }
                            logs.add("✓ 检索「$query」获得 ${res.hits.size} 条")
                        } else {
                            stepOk = false
                            val reason = res?.hits?.firstOrNull()?.snippet?.take(80)
                                ?: "未检索到有效结果（网络不可达或搜索后端未配置）"
                            logs.add("✗ 检索「$query」失败：$reason")
                        }
                    }
                    step.contains("http://") || step.contains("https://") || step.contains("推送") || step.contains("webhook", true) -> {
                        val url = extractHttpUrl(step) ?: sanitizeUrl(wf.webhookUrl)
                        if (url.isBlank()) {
                            stepOk = false
                            logs.add("✗ Webhook 推送失败：步骤和工作流均未提供有效的 Webhook URL")
                        } else {
                            val (ok, msg) = postWebhookJson(url, pipeData.ifBlank { step })
                            stepOk = ok
                            logs.add(if (ok) msg else "✗ $msg")
                        }
                    }
                    Regex("""(保存|归档|导出|写入|输出|存成|存为|markdown|md|文件|文档)""", RegexOption.IGNORE_CASE).containsMatchIn(step) -> {
                        if (pipeData.isBlank()) {
                            stepOk = false
                            logs.add("✗ 归档跳过：上游步骤未产生可写入的有效数据")
                        } else {
                            val saved = app.fileAssistant.saveBytes(
                                folder = "docs",
                                prefix = "wf_${wf.name.take(10)}",
                                ext = "md",
                                bytes = "# ${wf.name}\n\n$pipeData\n".toByteArray(Charsets.UTF_8),
                                mime = "text/markdown",
                                caption = "工作流输出：${wf.name}",
                                autoSaveToGallery = false,
                            )
                            logs.add("✓ 已归档至 ${saved.displayLocation}")
                        }
                    }
                    else -> {
                        stepOk = false
                        logs.add("✗ 工作流暂不支持自动执行该步骤：「$step」（目前支持检索、Webhook 推送与归档导出）")
                    }
                }
                if (!stepOk) anyFailed = true
                controller.updateStep(
                    RunStepView(
                        index = idx,
                        state = if (stepOk) "ok" else "failed",
                        op = "wf_step",
                        target = "${if (stepOk) "✓" else "✗"} $step",
                        durationMs = ((System.nanoTime() - stepT0) / 1_000_000L).coerceAtLeast(1L),
                    ),
                )
            }
            val statusStr = if (anyFailed) "failed" else "done"
            val heading = if (anyFailed) "### ⚠️ 工作流「${wf.name}」部分步骤执行失败" else "### ⚙️ 工作流「${wf.name}」执行完毕"
            val summary = "$heading\n\n${logs.joinToString("\n")}${if (pipeData.isNotBlank()) "\n\n${pipeData.take(1500)}" else ""}"
            app.omniCompetitor.rememberLastReply(summary)
            controller.finish(statusStr, LocalizedText.literal(summary))
            return true
        }

        return false
    }

    // =========================================================================
    // 5. MARKITDOWN WEB-TO-MARKDOWN & NATIVE RSS/ATOM READER
    // =========================================================================

    private suspend fun tryHandleWebMarkdownAndRss(
        clean: String,
        low: String,
        controller: SolLocalFrontendPort.RunController,
        t0: Long,
    ): Boolean {
        // Subscribe RSS/Atom feed
        if (low.contains("rss") && Regex("""(订阅|添加|关注)""").containsMatchIn(clean)) {
            val url = extractHttpUrl(clean)
            if (url != null) {
                controller.updateStep(RunStepView(index = 0, state = "active", op = "rss", target = "📡 正在解析 RSS/Atom 订阅源…"), totalEstimate = 1)
                val res = fetchRssFeedDetailed(url)
                if (!res.ok || res.items.isEmpty()) {
                    val reason = res.error.ifBlank { "未解析到有效的 RSS/Atom 条目（链接可能不是有效订阅源）" }
                    controller.updateStep(RunStepView(index = 0, state = "failed", op = "rss", target = "✗ 订阅源无效", durationMs = elapsedMs(t0)))
                    controller.finish("failed", LocalizedText.literal("RSS 订阅失败，未保存无效源：`$url`\n原因：$reason"))
                    return true
                }
                val sub = RssFeedSub(id = "rss_${UUID.randomUUID().toString().take(8)}", title = res.title.ifBlank { url }, url = url)
                synchronized(lock) {
                    feeds.removeAll { it.url.equals(url, true) }
                    feeds.add(0, sub)
                    persistFeedsLocked()
                }
                val preview = res.items.take(5).joinToString("\n") { "- **${it.first}**\n  `${it.second}`" }
                controller.updateStep(RunStepView(index = 0, state = "ok", op = "rss", target = "✓ 已订阅 ${sub.title}", durationMs = elapsedMs(t0)))
                controller.finish("done", LocalizedText.literal("### 📡 已订阅 RSS：**${sub.title}**（最新 ${res.items.size} 篇）\n\n$preview\n\n> 随时说「刷一下我的 RSS」拉取全部订阅更新。"))
                return true
            }
        }

        // Refresh all RSS feeds
        if (Regex("""(刷一下.*rss|看看.*rss|更新.*订阅|rss.*更新)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val subs = synchronized(lock) { feeds.toList() }
            if (subs.isEmpty()) {
                finishInstant(controller, t0, "rss", "尚未订阅 RSS", "还没有 RSS 订阅源。直接说：`订阅 RSS https://hnrss.org/frontpage` 即可开始离线无广告聚合阅读。")
                return true
            }
            controller.updateStep(RunStepView(index = 0, state = "active", op = "rss", target = "📡 正在拉取 ${subs.size} 个 RSS 订阅…"), totalEstimate = 1)
            val sb = StringBuilder("### 📡 RSS 聚合速览\n\n")
            var okCount = 0
            var failCount = 0
            subs.take(5).forEach { sub ->
                val res = fetchRssFeedDetailed(sub.url)
                sb.append("**${sub.title}**\n")
                if (!res.ok || res.items.isEmpty()) {
                    failCount++
                    sb.append("- ⚠️ 拉取失败：${res.error.ifBlank { "无有效条目" }}\n\n")
                } else {
                    okCount++
                    res.items.take(3).forEach { (title, link) -> sb.append("- $title (`$link`)\n") }
                    sb.append("\n")
                }
            }
            val allFailed = okCount == 0 && failCount > 0
            controller.updateStep(
                RunStepView(
                    index = 0,
                    state = if (allFailed) "failed" else "ok",
                    op = "rss",
                    target = if (allFailed) "✗ RSS 拉取全部失败" else "✓ 已刷新 $okCount 个订阅${if (failCount > 0) "（$failCount 个失败）" else ""}",
                    durationMs = elapsedMs(t0),
                ),
            )
            controller.finish(if (allFailed) "failed" else "done", LocalizedText.literal(sb.toString()))
            return true
        }

        // MarkItDown: Web URL -> Clean Markdown + Auto-RAG Ingestion!
        if (Regex("""(转成\s*markdown|提取\s*markdown|精读.*链接|抓成\s*md|markitdown)""", RegexOption.IGNORE_CASE).containsMatchIn(clean)) {
            val url = extractHttpUrl(clean) ?: return false
            val urlErr = validateExternalHttpUrl(url, requireHttps = false, blockCleartextTokens = true)
            if (urlErr != null) {
                controller.updateStep(RunStepView(index = 0, state = "failed", op = "markitdown", target = "🛡️ 安全策略已拦截", durationMs = elapsedMs(t0)))
                controller.finish("failed", LocalizedText.literal(urlErr))
                return true
            }
            controller.updateStep(RunStepView(index = 0, state = "active", op = "markitdown", target = "📑 正在净化提取网页 Markdown…"), totalEstimate = 1)
            val (title, md) = fetchCleanMarkdownFromUrl(url)
            if (md.isBlank()) {
                controller.updateStep(RunStepView(index = 0, state = "failed", op = "markitdown", target = "提取失败", durationMs = elapsedMs(t0)))
                controller.finish("failed", LocalizedText.literal("未能读取该网页内容（可能被安全策略拦截、需登录或受站方防爬限制）：`$url`"))
                return true
            }
            val saved = app.fileAssistant.saveBytes(
                folder = "docs",
                prefix = "web_${title.take(12)}",
                ext = "md",
                bytes = md.toByteArray(Charsets.UTF_8),
                mime = "text/markdown",
                caption = "MarkItDown：$title",
                autoSaveToGallery = false,
            )
            runCatching { app.localRag.addNote(title = title.ifBlank { url }, rawText = md, sourceKind = "md") }
            val card = ThreadMediaView(kind = "artifact", fileId = saved.id, url = saved.localUrl, title = saved.name, locationGuide = saved.displayLocation)
            controller.updateStep(RunStepView(index = 0, state = "ok", op = "markitdown", target = "✓ 已转为纯净 Markdown 并入库 RAG", durationMs = elapsedMs(t0)))
            controller.finishWithMedia("done", LocalizedText.literal("### 📑 已净化提取并入库知识库\n\n${md.take(1600)}"), listOf(card))
            return true
        }

        return false
    }

    private fun extractHttpUrl(text: String): String? {
        val raw = Regex("""https?://\S+""", RegexOption.IGNORE_CASE).find(text)?.value ?: return null
        return sanitizeUrl(raw).takeIf { it.isNotBlank() }
    }

    private fun sanitizeUrl(raw: String): String {
        var s = raw.trim()
        while (s.isNotEmpty() && s.last() in TRAILING_URL_PUNCT) {
            s = s.dropLast(1)
        }
        return s
    }

    private fun readBoundedResponseText(resp: Response, maxBytes: Int): String {
        val body = resp.body ?: return ""
        val out = ByteArrayOutputStream()
        body.byteStream().use { input ->
            val buf = ByteArray(8 * 1024)
            var total = 0
            while (total < maxBytes) {
                val toRead = minOf(buf.size, maxBytes - total)
                val n = input.read(buf, 0, toRead)
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    /**
     * Enforces SSRF IP/private-network/DNS protection and HTTPS requirements across Webhook,
     * MarkItDown, RSS, and Connector HTTP fetches (never transmits tokens over cleartext HTTP!).
     */
    private fun validateExternalHttpUrl(
        rawUrl: String,
        requireHttps: Boolean,
        blockCleartextTokens: Boolean = true,
    ): String? {
        val cleanUrl = sanitizeUrl(rawUrl)
        val httpUrl = cleanUrl.toHttpUrlOrNull() ?: return "URL 格式无效：$cleanUrl"
        val scheme = httpUrl.scheme.lowercase(Locale.ROOT)
        if (scheme != "https" && scheme != "http") {
            return "安全策略仅允许公开 HTTPS/HTTP 链接，已拦截：$scheme"
        }
        if (requireHttps && scheme != "https") {
            return "安全策略要求 Webhook/令牌接口必须使用 HTTPS 加密传输，已拦截明文 HTTP：$cleanUrl"
        }
        if (blockCleartextTokens && scheme == "http" && hasCredentialOrTokenInUrl(httpUrl)) {
            return "安全策略禁止通过明文 HTTP 传输令牌或认证参数，请改用 HTTPS：$cleanUrl"
        }
        val host = httpUrl.host.trim().lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]")
        if (host.isEmpty() || isBlockedHostLiteral(host)) {
            return "SSRF 安全策略已拦截内网或本机地址：$host"
        }
        return null
    }

    private fun validateResolvedExternalUrl(
        httpUrl: HttpUrl,
        requireHttps: Boolean,
        blockCleartextTokens: Boolean = true,
    ): String? {
        val pre = validateExternalHttpUrl(httpUrl.toString(), requireHttps, blockCleartextTokens)
        if (pre != null) return pre
        val host = httpUrl.host.trim().lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]")
        val addrs = runCatching { InetAddress.getAllByName(host) }.getOrNull()
        if (addrs == null || addrs.isEmpty()) {
            return "无法解析目标域名：$host"
        }
        if (addrs.any { isBlockedInetAddress(it) }) {
            return "SSRF 安全策略已拦截解析到内网/环回段的域名：$host"
        }
        return null
    }

    private fun hasCredentialOrTokenInUrl(httpUrl: HttpUrl): Boolean {
        if (httpUrl.username.isNotBlank() || httpUrl.password.isNotBlank()) return true
        val query = httpUrl.query.orEmpty().lowercase(Locale.ROOT)
        if (query.isNotBlank() && TOKEN_PARAM_REGEX.containsMatchIn(query)) return true
        val path = httpUrl.encodedPath.lowercase(Locale.ROOT)
        if (path.contains("/webhook/") || path.contains("/hook/") || path.contains("/bot")) return true
        return false
    }

    private fun executeValidatedGet(
        rawUrl: String,
        userAgent: String,
        maxBytes: Int,
        requireHttps: Boolean = false,
    ): Triple<Boolean, String, String> {
        var currentUrl = sanitizeUrl(rawUrl).toHttpUrlOrNull()
            ?: return Triple(false, "", "URL 格式无效：$rawUrl")
        var enforceHttps = requireHttps || currentUrl.scheme.equals("https", ignoreCase = true)

        for (hop in 0..MAX_REDIRECTS) {
            val err = validateResolvedExternalUrl(
                httpUrl = currentUrl,
                requireHttps = enforceHttps,
                blockCleartextTokens = true,
            )
            if (err != null) return Triple(false, "", err)

            val req = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", userAgent)
                .get()
                .build()
            val outcome = runCatching {
                http.newCall(req).execute().use { resp ->
                    if (resp.code in 300..399) {
                        val loc = resp.header("Location")?.trim().orEmpty()
                        if (loc.isBlank() || hop >= MAX_REDIRECTS) {
                            return@use Triple<Boolean, String, HttpUrl?>(false, "重定向异常或次数超限", null)
                        }
                        val next = currentUrl.resolve(loc)
                            ?: return@use Triple<Boolean, String, HttpUrl?>(false, "SSRF 安全策略已拦截无效重定向目标", null)
                        return@use Triple<Boolean, String, HttpUrl?>(true, "", next)
                    }
                    val body = readBoundedResponseText(resp, maxBytes)
                    if (!resp.isSuccessful) {
                        return@use Triple<Boolean, String, HttpUrl?>(false, "HTTP ${resp.code}", null)
                    }
                    Triple<Boolean, String, HttpUrl?>(true, body, null)
                }
            }.getOrElse { ex ->
                if (ex is kotlinx.coroutines.CancellationException) throw ex
                return Triple(false, "", ex.message ?: "网络请求失败")
            }
            if (outcome.third != null) {
                currentUrl = outcome.third!!
                if (currentUrl.scheme.equals("https", ignoreCase = true)) {
                    enforceHttps = true
                }
                continue
            }
            return if (outcome.first) {
                Triple(true, outcome.second, "")
            } else {
                Triple(false, "", outcome.second)
            }
        }
        return Triple(false, "", "重定向次数过多，已拦截")
    }

    private suspend fun postWebhookJson(url: String, text: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cleanUrl = sanitizeUrl(url)
        val httpUrl = cleanUrl.toHttpUrlOrNull()
            ?: return@withContext false to "Webhook URL 格式无效：$cleanUrl"
        // Webhook URLs frequently embed bearer/signing tokens in path or query: strictly require HTTPS + public IP!
        val validationErr = validateResolvedExternalUrl(httpUrl, requireHttps = true, blockCleartextTokens = true)
        if (validationErr != null) {
            return@withContext false to validationErr
        }
        val body = buildJsonObject {
            put("msg_type", "text")
            put("text", text.take(2000))
            put("content", buildJsonObject { put("text", text.take(2000)) })
        }.toString()
        runCatching {
            val req = Request.Builder()
                .url(httpUrl)
                .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    true to "✓ Webhook 推送成功（HTTP ${resp.code}）"
                } else {
                    val snippet = readBoundedResponseText(resp, MAX_WEBHOOK_RESP_BYTES).take(120)
                    false to "Webhook 返回 HTTP ${resp.code}${if (snippet.isNotBlank()) "：$snippet" else ""}"
                }
            }
        }.getOrElse { err ->
            if (err is kotlinx.coroutines.CancellationException) throw err
            false to "Webhook 推送失败：${err.message}"
        }
    }

    private suspend fun fetchCleanMarkdownFromUrl(url: String): Pair<String, String> = withContext(Dispatchers.IO) {
        val cleanUrl = sanitizeUrl(url)
        val (ok, html, _) = executeValidatedGet(
            rawUrl = cleanUrl,
            userAgent = "Mozilla/5.0 SolNext-MarkItDown/0.3",
            maxBytes = MAX_HTML_BYTES,
            requireHttps = false,
        )
        if (!ok || html.isBlank()) return@withContext "" to ""

        val title = Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
            ?.replace(Regex("""\s+"""), " ")?.trim().orEmpty().ifBlank { "网页摘录" }
        var body = html
            .replace(Regex("""<(script|style|noscript|nav|footer|header|aside)[\s\S]*?</\1>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""<h1[^>]*>([\s\S]*?)</h1>""", RegexOption.IGNORE_CASE), "\n# $1\n")
            .replace(Regex("""<h2[^>]*>([\s\S]*?)</h2>""", RegexOption.IGNORE_CASE), "\n## $1\n")
            .replace(Regex("""<h3[^>]*>([\s\S]*?)</h3>""", RegexOption.IGNORE_CASE), "\n### $1\n")
            .replace(Regex("""<li[^>]*>([\s\S]*?)</li>""", RegexOption.IGNORE_CASE), "\n- $1")
            .replace(Regex("""<(?:p|br|div|tr)[^>]*>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""<[^>]+>"""), "")
            .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
        body = "# $title\n\n> 来源：$cleanUrl\n\n${body.take(18_000)}"
        title to body
    }

    private data class RssFetchResult(
        val ok: Boolean,
        val title: String,
        val items: List<Pair<String, String>>,
        val error: String = "",
    )

    private suspend fun fetchRssFeedDetailed(url: String): RssFetchResult = withContext(Dispatchers.IO) {
        val fetched = executeValidatedGet(
            rawUrl = url,
            userAgent = "SolNext-RSS/0.3",
            maxBytes = MAX_RSS_BYTES,
            requireHttps = false,
        )
        if (!fetched.first) {
            return@withContext RssFetchResult(false, "", emptyList(), fetched.third)
        }
        val xml = fetched.second.trim()
        if (xml.isBlank()) {
            return@withContext RssFetchResult(false, "", emptyList(), "响应内容为空")
        }
        val lowerHead = xml.take(512).lowercase(Locale.ROOT)
        if (!lowerHead.contains("<rss") && !lowerHead.contains("<feed") && !lowerHead.contains("<rdf:rdf") && !lowerHead.contains("<channel")) {
            return@withContext RssFetchResult(false, "", emptyList(), "返回内容不是标准 RSS/Atom XML")
        }

        val items = mutableListOf<Pair<String, String>>()
        var feedTitle = ""
        var parseErr = ""
        runCatching {
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            parser.setInput(StringReader(xml))
            var inEntry = false
            var curTitle = ""
            var curLink = ""
            var curTag = ""
            var ev = parser.eventType
            while (ev != XmlPullParser.END_DOCUMENT && items.size < 12) {
                when (ev) {
                    XmlPullParser.START_TAG -> {
                        curTag = parser.name.lowercase(Locale.ROOT)
                        if (curTag == "item" || curTag == "entry") {
                            inEntry = true; curTitle = ""; curLink = ""
                        } else if (inEntry && curTag == "link") {
                            val href = parser.getAttributeValue(null, "href")
                            if (!href.isNullOrBlank()) curLink = href
                        }
                    }
                    XmlPullParser.TEXT -> {
                        val txt = parser.text?.trim().orEmpty()
                        if (txt.isNotBlank()) {
                            if (!inEntry && curTag == "title" && feedTitle.isBlank()) feedTitle = txt
                            if (inEntry && curTag == "title" && curTitle.isBlank()) curTitle = txt
                            if (inEntry && curTag == "link" && curLink.isBlank()) curLink = txt
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val endTag = parser.name.lowercase(Locale.ROOT)
                        if (endTag == "item" || endTag == "entry") {
                            if (curTitle.isNotBlank()) items.add(curTitle to curLink)
                            inEntry = false
                        }
                        curTag = ""
                    }
                }
                ev = parser.next()
            }
        }.onFailure { err ->
            parseErr = "XML 解析失败：${err.message}"
        }
        if (items.isEmpty()) {
            RssFetchResult(false, feedTitle, emptyList(), parseErr.ifBlank { "RSS 源中未解析出任何文章条目" })
        } else {
            RssFetchResult(true, feedTitle, items, "")
        }
    }

    private suspend fun fetchRssFeed(url: String): Pair<String, List<Pair<String, String>>> {
        val res = fetchRssFeedDetailed(url)
        return res.title to res.items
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
            if (notesFile.isFile) runCatching { notes = json.decodeFromString<List<WikiNote>>(notesFile.readText()).toMutableList() }
            if (cardsFile.isFile) runCatching { cards = json.decodeFromString<List<Flashcard>>(cardsFile.readText()).toMutableList() }
            if (flowsFile.isFile) runCatching { workflows = json.decodeFromString<List<WorkflowPipeline>>(flowsFile.readText()).toMutableList() }
            if (rssFile.isFile) runCatching { feeds = json.decodeFromString<List<RssFeedSub>>(rssFile.readText()).toMutableList() }
        }
    }

    private fun persistNotesLocked() { runCatching { notesFile.writeText(json.encodeToString(notes.take(200))) } }
    private fun persistCardsLocked() { runCatching { cardsFile.writeText(json.encodeToString(cards.take(300))) } }
    private fun persistFlowsLocked() { runCatching { flowsFile.writeText(json.encodeToString(workflows.take(50))) } }
    private fun persistFeedsLocked() { runCatching { rssFile.writeText(json.encodeToString(feeds.take(50))) } }

    companion object {
        private const val TRAILING_URL_PUNCT = ",，。；;）)】》」\"'、！？”’"
        private const val MAX_HTML_BYTES = 1_500_000
        private const val MAX_RSS_BYTES = 1_500_000
        private const val MAX_WEBHOOK_RESP_BYTES = 64 * 1024
        private const val MAX_REDIRECTS = 4
        private val TOKEN_PARAM_REGEX = Regex("""(?:^|&)(?:access_token|api_?key|token|secret|auth|password|sig|signature|key)=""")

        private fun isBlockedHostLiteral(host: String): Boolean {
            val h = host.trim().lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]").substringBefore('%')
            if (h.isEmpty()) return true
            if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".internal")) return true
            if (h == "0.0.0.0" || h == "::1" || h == "::" || h == "0:0:0:0:0:0:0:1") return true
            if (h.startsWith("127.") || h.startsWith("10.") || h.startsWith("192.168.") || h.startsWith("169.254.") || h.startsWith("0.")) {
                return true
            }
            val ipv4 = h.split('.')
            if (ipv4.size == 4 && ipv4.all { it.toIntOrNull() in 0..255 }) {
                val a = ipv4[0].toInt()
                val b = ipv4[1].toInt()
                if (a == 172 && b in 16..31) return true
                if (a == 100 && b in 64..127) return true
            }
            if (h.contains(':')) {
                if (h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80") ||
                    h.startsWith("fe9") || h.startsWith("fea") || h.startsWith("feb")
                ) {
                    return true
                }
                if (h.startsWith("::ffff:")) {
                    val mapped = h.removePrefix("::ffff:")
                    if (isBlockedHostLiteral(mapped)) return true
                    val hexParts = mapped.split(':')
                    if (hexParts.size == 2) {
                        val hi = hexParts[0].toIntOrNull(16)
                        val lo = hexParts[1].toIntOrNull(16)
                        if (hi != null && lo != null) {
                            val o1 = (hi ushr 8) and 0xFF
                            val o2 = hi and 0xFF
                            val o3 = (lo ushr 8) and 0xFF
                            val o4 = lo and 0xFF
                            if (isBlockedHostLiteral("$o1.$o2.$o3.$o4")) return true
                        }
                    }
                }
            }
            return false
        }

        private fun isBlockedInetAddress(addr: InetAddress): Boolean {
            if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress ||
                addr.isAnyLocalAddress || addr.isMulticastAddress
            ) {
                return true
            }
            when (addr) {
                is Inet4Address -> {
                    val b = addr.address
                    val o1 = b[0].toInt() and 0xFF
                    val o2 = b[1].toInt() and 0xFF
                    if (o1 == 0 || o1 == 10 || o1 == 127) return true
                    if (o1 == 169 && o2 == 254) return true
                    if (o1 == 192 && o2 == 168) return true
                    if (o1 == 172 && o2 in 16..31) return true
                    if (o1 == 100 && o2 in 64..127) return true
                }
                is Inet6Address -> {
                    val b = addr.address
                    val first = b[0].toInt() and 0xFF
                    if ((first and 0xFE) == 0xFC) return true
                    val isV4Mapped = (0 until 10).all { b[it].toInt() == 0 } &&
                        (b[10].toInt() and 0xFF) == 0xFF &&
                        (b[11].toInt() and 0xFF) == 0xFF
                    if (isV4Mapped) {
                        val o1 = b[12].toInt() and 0xFF
                        val o2 = b[13].toInt() and 0xFF
                        if (o1 == 0 || o1 == 10 || o1 == 127) return true
                        if (o1 == 169 && o2 == 254) return true
                        if (o1 == 192 && o2 == 168) return true
                        if (o1 == 172 && o2 in 16..31) return true
                        if (o1 == 100 && o2 in 64..127) return true
                    }
                }
            }
            return false
        }
    }
}
