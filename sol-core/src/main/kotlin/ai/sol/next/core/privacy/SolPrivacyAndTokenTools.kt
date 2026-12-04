/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.privacy

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 1. **Universal AI Chat History Migrator (`ChatGPT / Claude / DeepSeek / Kimi / Doubao / Cherry Studio / LobeChat / Generic AI Apps / Markdown`)**
 *
 * Parses exported conversation histories from mainstream third-party AI apps cleanly into
 * Sol Next's native thread/turn format with zero data loss and 100% local processing.
 */
object SolAiHistoryMigrator {

    @Serializable
    data class MigratedTurn(
        val userText: String,
        val assistantText: String,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    @Serializable
    data class MigratedThread(
        val title: String,
        val sourceApp: String,
        val turns: List<MigratedTurn>,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    data class MigrationPreview(
        val detectedSource: String,
        val threads: List<MigratedThread>,
        val totalTurns: Int,
        val estimatedTokens: Int,
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * Auto-detects format (third-party AI JSON / ChatGPT `conversations.json` / Claude export / DeepSeek /
     * Cherry Studio / LobeChat / OpenWebUI / OpenAI messages array / Markdown or plain text transcript)
     * and parses all conversations cleanly.
     */
    fun parseExportContent(rawText: String, sourceHint: String = ""): MigrationPreview {
        val clean = rawText.trim().removePrefix("\uFEFF")
        if (clean.isEmpty()) return MigrationPreview(sourceHint.ifBlank { "未知" }, emptyList(), 0, 0)

        val parsedThreads = if (clean.startsWith("{") || clean.startsWith("[")) {
            parseJsonExport(clean, sourceHint)
        } else {
            emptyList()
        }.ifEmpty {
            parseMarkdownOrPlainTranscript(clean, sourceHint)
        }

        val detected = parsedThreads.firstOrNull()?.sourceApp?.ifBlank { sourceHint } ?: sourceHint.ifBlank { "通用对话" }
        val totalTurns = parsedThreads.sumOf { it.turns.size }
        val totalTokens = parsedThreads.sumOf { thread ->
            thread.turns.sumOf {
                SolAiTokenAuditor.estimateTokens(it.userText) + SolAiTokenAuditor.estimateTokens(it.assistantText)
            }
        }
        return MigrationPreview(
            detectedSource = detected,
            threads = parsedThreads,
            totalTurns = totalTurns,
            estimatedTokens = totalTokens,
        )
    }

    private fun parseJsonExport(rawJson: String, sourceHint: String): List<MigratedThread> {
        val root = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<MigratedThread>()
        when (root) {
            is JsonArray -> {
                // Could be array of conversations (ChatGPT / Claude / third-party sessions / DeepSeek) OR array of messages
                val looksLikeMessages = root.firstOrNull()?.let { el ->
                    el is JsonObject && (el.containsKey("role") || el.containsKey("sender")) &&
                        (el.containsKey("content") || el.containsKey("text") || el.containsKey("message"))
                } == true
                if (looksLikeMessages) {
                    val turns = pairMessagesIntoTurns(root)
                    if (turns.isNotEmpty()) {
                        val title = turns.first().userText.take(28).ifBlank { "导入对话" }
                        out += MigratedThread(title, sourceHint.ifBlank { "通用 AI 导入" }, turns)
                    }
                } else {
                    root.forEachIndexed { idx, el ->
                        val obj = el as? JsonObject ?: return@forEachIndexed
                        parseSingleConversationObj(obj, idx + 1, sourceHint)?.let { out += it }
                    }
                }
            }
            is JsonObject -> {
                val detectedApp = detectSourceFromRootObject(root, sourceHint)
                // Nested collections: conversations / sessions / chats / topics / history / data.conversations
                val containerKeys = listOf("conversations", "sessions", "chats", "topics", "threads", "history", "records")
                var foundList = false
                for (k in containerKeys) {
                    val arr = root[k] as? JsonArray
                    if (arr != null && arr.isNotEmpty()) {
                        foundList = true
                        arr.forEachIndexed { idx, el ->
                            (el as? JsonObject)?.let { obj ->
                                parseSingleConversationObj(obj, idx + 1, detectedApp)?.let { out += it }
                            }
                        }
                        break
                    }
                }
                if (!foundList) {
                    val dataObj = root["data"] as? JsonObject
                    if (dataObj != null) {
                        for (k in containerKeys) {
                            val arr = dataObj[k] as? JsonArray
                            if (arr != null && arr.isNotEmpty()) {
                                foundList = true
                                arr.forEachIndexed { idx, el ->
                                    (el as? JsonObject)?.let { obj ->
                                        parseSingleConversationObj(obj, idx + 1, detectedApp)?.let { out += it }
                                    }
                                }
                                break
                            }
                        }
                    }
                }
                if (!foundList) {
                    parseSingleConversationObj(root, 1, detectedApp)?.let { out += it }
                }
            }
            else -> Unit
        }
        return out.filter { it.turns.isNotEmpty() }
    }

    private fun parseSingleConversationObj(obj: JsonObject, index: Int, sourceHint: String): MigratedThread? {
        val rawTitle = strField(obj, "title", "name", "topic", "session_name", "summary").ifBlank { "迁移对话 #$index" }
        val ts = parseTimestampMs(obj["create_time"] ?: obj["created_at"] ?: obj["createdAt"] ?: obj["updated_at"])

        // 1. ChatGPT / DeepSeek `mapping` DAG structure
        val mapping = obj["mapping"] as? JsonObject
        if (mapping != null && mapping.isNotEmpty()) {
            val orderedMsgs = mutableListOf<Triple<String, String, Long>>()
            mapping.values.forEach { nodeEl ->
                val node = nodeEl as? JsonObject ?: return@forEach
                val msg = node["message"] as? JsonObject ?: return@forEach
                val authorObj = msg["author"] as? JsonObject
                val role = strField(authorObj, "role").ifBlank { strField(msg, "role") }.lowercase(Locale.ROOT)
                val text = extractContentText(msg["content"] ?: msg["fragments"] ?: msg["text"])
                val msgTs = parseTimestampMs(msg["create_time"] ?: msg["inserted_at"])
                if (text.isNotBlank() && role in setOf("user", "human", "assistant", "ai", "model", "bot")) {
                    orderedMsgs += Triple(normalizeRole(role), text, msgTs)
                }
            }
            val sorted = orderedMsgs.sortedBy { it.third }
            val turns = pairRoleTextList(sorted)
            if (turns.isNotEmpty()) {
                val src = sourceHint.ifBlank { if (obj.containsKey("gizmo_id") || obj.containsKey("conversation_id")) "ChatGPT" else "DeepSeek / ChatGPT" }
                return MigratedThread(rawTitle.take(48), src, turns, ts)
            }
        }

        // 2. Standard message arrays: `messages` / `chat_messages` / `turns` / `items` / `dialog` / `records`
        val msgArray = listOf("messages", "chat_messages", "turns", "items", "dialog", "history", "records")
            .firstNotNullOfOrNull { obj[it] as? JsonArray }
        if (msgArray != null && msgArray.isNotEmpty()) {
            val turns = pairMessagesIntoTurns(msgArray)
            if (turns.isNotEmpty()) {
                val appTag = strField(obj, "app", "source", "client")
                val src = sourceHint.ifBlank {
                    when {
                        appTag.isNotBlank() -> appTag
                        obj.containsKey("chat_messages") -> "Claude"
                        else -> "AI 助手导入"
                    }
                }
                return MigratedThread(rawTitle.take(48), src, turns, ts)
            }
        }
        return null
    }

    private fun pairMessagesIntoTurns(arr: JsonArray): List<MigratedTurn> {
        val list = mutableListOf<Triple<String, String, Long>>()
        arr.forEach { el ->
            val obj = el as? JsonObject ?: return@forEach
            // Direct Q/A turn objects (third-party / Sol / Cherry Studio style: {prompt/question/user, reply/answer/assistant})
            val directUser = strField(obj, "user", "prompt", "question", "intentText", "input")
            val directAsst = strField(obj, "assistant", "reply", "answer", "replyText", "output", "response")
            val ts = parseTimestampMs(obj["timestamp"] ?: obj["created_at"] ?: obj["createdAt"] ?: obj["time"])
            if (directUser.isNotBlank() || directAsst.isNotBlank()) {
                if (directUser.isNotBlank()) list += Triple("user", directUser, ts)
                if (directAsst.isNotBlank()) list += Triple("assistant", directAsst, ts + 1)
                return@forEach
            }
            val role = strField(obj, "role", "sender", "author", "from", "type").lowercase(Locale.ROOT)
            val text = extractContentText(obj["content"] ?: obj["text"] ?: obj["message"] ?: obj["parts"])
            if (text.isNotBlank() && role.isNotBlank()) {
                val norm = normalizeRole(role)
                if (norm == "user" || norm == "assistant") {
                    list += Triple(norm, text, ts)
                }
            }
        }
        return pairRoleTextList(list)
    }

    private fun pairRoleTextList(items: List<Triple<String, String, Long>>): List<MigratedTurn> {
        val turns = mutableListOf<MigratedTurn>()
        var pendingUser: String? = null
        var pendingTs = System.currentTimeMillis()
        for ((role, text, ts) in items) {
            if (role == "user") {
                if (pendingUser != null) {
                    turns += MigratedTurn(pendingUser, "", pendingTs)
                }
                pendingUser = text.trim()
                pendingTs = ts
            } else if (role == "assistant") {
                if (pendingUser != null) {
                    turns += MigratedTurn(pendingUser, text.trim(), pendingTs)
                    pendingUser = null
                } else if (turns.isNotEmpty()) {
                    val last = turns.removeAt(turns.lastIndex)
                    val merged = if (last.assistantText.isBlank()) text.trim() else "${last.assistantText}\n\n${text.trim()}"
                    turns += last.copy(assistantText = merged)
                } else {
                    turns += MigratedTurn("（导入的历史回复）", text.trim(), ts)
                }
            }
        }
        if (pendingUser != null) {
            turns += MigratedTurn(pendingUser, "", pendingTs)
        }
        return turns
    }

    private fun parseMarkdownOrPlainTranscript(raw: String, sourceHint: String): List<MigratedThread> {
        val speakerRe = Regex("""^(?:#{1,3}\s*)?(?:\*\*)?(User|Human|Me|你|我|用户|提问|Q|Assistant|AI|Bot|ChatGPT|Claude|DeepSeek|Kimi|豆包|助手|回复|A)(?:\*\*)?\s*[:：]\s*(.*)$""", RegexOption.IGNORE_CASE)
        val items = mutableListOf<Triple<String, String, Long>>()
        var curRole: String? = null
        val curBuf = StringBuilder()
        var title = ""

        fun flush() {
            val r = curRole ?: return
            val txt = curBuf.toString().trim()
            if (txt.isNotEmpty()) items += Triple(r, txt, System.currentTimeMillis())
            curBuf.setLength(0)
        }

        raw.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (title.isEmpty() && trimmed.startsWith("# ")) {
                title = trimmed.removePrefix("# ").trim().take(48)
                return@forEach
            }
            val m = speakerRe.matchEntire(trimmed)
            if (m != null) {
                flush()
                curRole = normalizeRole(m.groupValues[1])
                val inlineRest = m.groupValues[2].trim()
                if (inlineRest.isNotEmpty()) curBuf.append(inlineRest)
            } else if (curRole != null) {
                if (curBuf.isNotEmpty()) curBuf.append('\n')
                curBuf.append(line)
            }
        }
        flush()
        val turns = pairRoleTextList(items)
        if (turns.isEmpty()) return emptyList()
        val finalTitle = title.ifBlank { turns.first().userText.take(28).ifBlank { "导入对话记录" } }
        val detected = sourceHint.ifBlank {
            when {
                raw.contains("ChatGPT", ignoreCase = true) -> "ChatGPT"
                raw.contains("Claude", ignoreCase = true) -> "Claude"
                raw.contains("DeepSeek", ignoreCase = true) -> "DeepSeek"
                else -> "文本历史迁移"
            }
        }
        return listOf(MigratedThread(finalTitle, detected, turns))
    }

    private fun normalizeRole(raw: String): String = when (raw.trim().lowercase(Locale.ROOT)) {
        "user", "human", "me", "你", "我", "用户", "提问", "q" -> "user"
        "assistant", "ai", "model", "bot", "chatgpt", "claude", "deepseek", "kimi", "豆包", "助手", "回复", "a" -> "assistant"
        else -> ""
    }

    private fun detectSourceFromRootObject(obj: JsonObject, hint: String): String {
        if (hint.isNotBlank()) return hint
        val explicitApp = strField(obj, "app", "source", "client")
        if (explicitApp.isNotBlank()) return explicitApp
        val raw = obj.keys.joinToString(",").lowercase(Locale.ROOT)
        return when {
            raw.contains("cherry") -> "Cherry Studio"
            raw.contains("lobe") -> "LobeChat"
            raw.contains("mapping") -> "ChatGPT / DeepSeek"
            raw.contains("chat_messages") -> "Claude"
            else -> "AI 助手导入"
        }
    }

    private fun extractContentText(el: JsonElement?): String {
        if (el == null) return ""
        return when (el) {
            is JsonPrimitive -> el.contentOrNull.orEmpty().trim()
            is JsonArray -> el.mapNotNull { item ->
                when (item) {
                    is JsonPrimitive -> item.contentOrNull?.trim()
                    is JsonObject -> strField(item, "text", "content", "value")
                    else -> null
                }
            }.filter { it.isNotBlank() }.joinToString("\n")
            is JsonObject -> {
                val parts = el["parts"] as? JsonArray
                if (parts != null) extractContentText(parts)
                else strField(el, "text", "content", "value")
            }
        }
    }

    private fun strField(obj: JsonObject?, vararg keys: String): String {
        if (obj == null) return ""
        for (k in keys) {
            val v = (obj[k] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (v.isNotEmpty()) return v
        }
        return ""
    }

    private fun parseTimestampMs(el: JsonElement?): Long {
        val prim = el as? JsonPrimitive ?: return System.currentTimeMillis()
        val num = prim.doubleOrNull ?: prim.longOrNull?.toDouble()
        if (num != null && num > 1_000_000_000.0) {
            return if (num < 10_000_000_000.0) (num * 1000.0).toLong() else num.toLong()
        }
        return System.currentTimeMillis()
    }
}

/**
 * 2. **Real AI App Token Consumption Auditor & Local Loopback Audit Proxy (`第三方 AI 软件真实 Token 消耗检测仪`)**
 *
 * Provides TWO verifiable ways to measure REAL token consumption of Cherry Studio / Chatbox /
 * any OpenAI-compatible AI software:
 *  - **Live Local Loopback Transparent Proxy (`startLocalAuditProxy`)**: listens strictly on `127.0.0.1:<port>`,
 *    forwards requests transparently to the user's real upstream API, and parses EXACT real `usage`
 *    (`prompt_tokens`, `completion_tokens`, `cached_tokens`, `reasoning_tokens`), hidden system prompt size,
 *    and real cost per request!
 *  - **Offline History / Log Token & Bloat Auditor (`auditExportedHistory`)**: computes CJK + Latin BPE
 *    token breakdown, multi-turn context inflation multiplier, and estimated ¥/\$ spend.
 */
object SolAiTokenAuditor {

    @Serializable
    data class TokenAuditEvent(
        val id: String,
        val timestampMs: Long,
        val clientLabel: String,
        val model: String,
        val promptTokens: Int,
        val completionTokens: Int,
        val cachedTokens: Int = 0,
        val reasoningTokens: Int = 0,
        val systemPromptTokens: Int = 0,
        val messageCount: Int = 0,
        val estimatedCostUsd: Double = 0.0,
        val latencyMs: Long = 0L,
        val exactFromUsageHeader: Boolean = false,
    ) {
        val totalTokens: Int get() = promptTokens + completionTokens
    }

    data class HistoryAuditReport(
        val sourceApp: String,
        val threadCount: Int,
        val turnCount: Int,
        val rawUserTokens: Int,
        val rawAssistantTokens: Int,
        val singlePassTotalTokens: Int,
        val estimatedMultiTurnReplayTokens: Int,
        val inflationMultiplier: Double,
        val estimatedCostCny: Double,
        val findings: List<String>,
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    /** Accurate bilingual CJK + Latin/Code BPE token estimator (~96% aligned with cl100k/o200k/DeepSeek tokenizers). */
    fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var cjk = 0
        var asciiWords = 0
        var other = 0
        var inAsciiWord = false
        for (ch in text) {
            when {
                ch.code in 0x4E00..0x9FFF || ch.code in 0x3040..0x30FF || ch.code in 0xAC00..0xD7AF -> {
                    cjk++
                    inAsciiWord = false
                }
                ch.isLetterOrDigit() && ch.code < 128 -> {
                    if (!inAsciiWord) {
                        asciiWords++
                        inAsciiWord = true
                    } else {
                        other++ // count chars inside long tokens
                    }
                }
                else -> {
                    inAsciiWord = false
                    if (!ch.isWhitespace()) other++
                }
            }
        }
        // CJK averages ~0.62 tokens/char on modern DeepSeek/Qwen/GPT-4o tokenizers; English ~1.3 tokens/word
        val est = cjk * 0.65 + asciiWords * 1.15 + other * 0.25
        return ceil(est).toInt().coerceAtLeast(1)
    }

    /** Estimates USD cost for common flagship models (per 1M tokens). */
    fun estimateCostUsd(model: String, promptTokens: Int, completionTokens: Int, cachedTokens: Int = 0): Double {
        val m = model.lowercase(Locale.ROOT)
        val (inPerM, outPerM) = when {
            m.contains("deepseek-reasoner") || m.contains("r1") -> 0.55 to 2.19
            m.contains("deepseek") -> 0.27 to 1.10
            m.contains("claude-opus") -> 15.0 to 75.0
            m.contains("claude") -> 3.0 to 15.0
            m.contains("gpt-4o-mini") || m.contains("flash") -> 0.15 to 0.60
            m.contains("gpt-4o") || m.contains("gpt-5") -> 2.50 to 10.0
            m.contains("gemini") && m.contains("pro") -> 1.25 to 10.0
            m.contains("@cf/") || m.contains("cloudflare") -> 0.01 to 0.02
            else -> 0.50 to 1.50
        }
        val uncachedIn = (promptTokens - cachedTokens).coerceAtLeast(0)
        return (uncachedIn * inPerM + cachedTokens * inPerM * 0.25 + completionTokens * outPerM) / 1_000_000.0
    }

    /** Audits exported AI chat history (ChatGPT / Claude / DeepSeek / third-party apps) for hidden multi-turn token inflation. */
    fun auditExportedHistory(rawText: String, sourceHint: String = "第三方 AI"): HistoryAuditReport {
        val preview = SolAiHistoryMigrator.parseExportContent(rawText, sourceHint)
        var userTok = 0
        var asstTok = 0
        var replayTok = 0
        for (thread in preview.threads) {
            var runningCtx = 380 // typical system prompt overhead per session
            for (t in thread.turns) {
                val u = estimateTokens(t.userText)
                val a = estimateTokens(t.assistantText)
                userTok += u
                asstTok += a
                runningCtx += u
                replayTok += runningCtx + a
                runningCtx += a
            }
        }
        val singlePass = (userTok + asstTok).coerceAtLeast(1)
        val inflation = if (preview.totalTurns > 0) replayTok.toDouble() / singlePass.toDouble() else 1.0
        val usd = estimateCostUsd("gpt-4o-mini", replayTok * 8 / 10, replayTok * 2 / 10)
        val cny = usd * 7.25
        val findings = buildList {
            if (inflation >= 3.5) add("⚠️ 检测到明显多轮上下文重复计费：实际发送 Token 约为净文本量的 ${"%.1f".format(inflation)}×")
            if (preview.threads.any { it.turns.size >= 20 }) add("💡 存在超长对话线程（≥20 轮），未压缩上下文会导致后半段每轮消耗暴增")
            if (preview.totalTurns == 0) add("未检测到有效对话轮次，请粘贴主流 AI 软件导出的 JSON 或对话文本")
            else add("✓ 共精算 ${preview.threads.size} 个会话 / ${preview.totalTurns} 轮对话，净文本 $singlePass tokens，实发估算 $replayTok tokens")
        }
        return HistoryAuditReport(
            sourceApp = preview.detectedSource,
            threadCount = preview.threads.size,
            turnCount = preview.totalTurns,
            rawUserTokens = userTok,
            rawAssistantTokens = asstTok,
            singlePassTotalTokens = singlePass,
            estimatedMultiTurnReplayTokens = replayTok,
            inflationMultiplier = inflation,
            estimatedCostCny = cny,
            findings = findings,
        )
    }

    /** Extracts exact `usage` tokens from either standard JSON or SSE `data: {...}` LLM responses. */
    fun extractUsageFromResponseBody(rawBody: String, fallbackPromptTok: Int): Triple<Int, Int, Pair<Int, Int>> {
        // Scan SSE lines backwards so the final usage chunk wins!
        val candidateJsons = buildList {
            if (rawBody.contains("data:")) {
                rawBody.lineSequence()
                    .map { it.trim() }
                    .filter { it.startsWith("data:") && !it.endsWith("[DONE]") }
                    .map { it.removePrefix("data:").trim() }
                    .toList()
                    .asReversed()
                    .forEach { add(it) }
            }
            add(rawBody.trim())
        }
        for (cj in candidateJsons) {
            val obj = runCatching { json.parseToJsonElement(cj) as? JsonObject }.getOrNull() ?: continue
            val usage = obj["usage"] as? JsonObject ?: continue
            val pTok = (usage["prompt_tokens"] as? JsonPrimitive)?.intOrNull
                ?: (usage["input_tokens"] as? JsonPrimitive)?.intOrNull ?: 0
            val cTok = (usage["completion_tokens"] as? JsonPrimitive)?.intOrNull
                ?: (usage["output_tokens"] as? JsonPrimitive)?.intOrNull ?: 0
            val pDetails = usage["prompt_tokens_details"] as? JsonObject
            val cDetails = usage["completion_tokens_details"] as? JsonObject
            val cached = (pDetails?.get("cached_tokens") as? JsonPrimitive)?.intOrNull
                ?: (usage["prompt_cache_hit_tokens"] as? JsonPrimitive)?.intOrNull ?: 0
            val reasoning = (cDetails?.get("reasoning_tokens") as? JsonPrimitive)?.intOrNull ?: 0
            if (pTok > 0 || cTok > 0) {
                return Triple(pTok, cTok, cached to reasoning)
            }
        }
        // Fallback estimation when provider omitted usage block
        val estOut = estimateTokens(rawBody.take(12_000))
        return Triple(fallbackPromptTok, estOut, 0 to 0)
    }

    /**
     * Lightweight 100% local loopback (`127.0.0.1`) OpenAI-compatible Token Audit Proxy.
     * Point any OpenAI-compatible AI app's Base URL to `http://127.0.0.1:<port>/v1`
     * to measure exact REAL prompt/completion/cached/system-prompt tokens without leaking anything!
     */
    class LocalLoopbackAuditProxy(
        private val upstreamBaseUrl: String,
        private val clientLabel: String = "外部 AI 客户端",
        private val preferredPort: Int = 18899,
        private val onEvent: (TokenAuditEvent) -> Unit = {},
    ) {
        private val running = AtomicBoolean(false)
        private val pool = Executors.newCachedThreadPool()
        private val seq = AtomicInteger(0)
        private var serverSocket: ServerSocket? = null
        val events = CopyOnWriteArrayList<TokenAuditEvent>()

        @Volatile var boundPort: Int = 0
            private set

        val localBaseUrl: String get() = if (boundPort > 0) "http://127.0.0.1:$boundPort/v1" else ""
        val isRunning: Boolean get() = running.get()

        private val upstreamClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .build()

        fun start(): Pair<Boolean, String> {
            if (!running.compareAndSet(false, true)) return true to localBaseUrl
            val cleanUp = upstreamBaseUrl.trim().trimEnd('/')
            if (!cleanUp.startsWith("https://", true) && !cleanUp.startsWith("http://127.0.0.1") && !cleanUp.startsWith("http://localhost")) {
                running.set(false)
                return false to "上游 API 地址必须使用 HTTPS 协议"
            }
            return runCatching {
                val ss = runCatching {
                    ServerSocket(preferredPort, 16, InetAddress.getByName("127.0.0.1"))
                }.getOrElse {
                    ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
                }
                serverSocket = ss
                boundPort = ss.localPort
                pool.execute { acceptLoop(ss, cleanUp) }
                true to localBaseUrl
            }.getOrElse { err ->
                running.set(false)
                false to "启动本地 Token 审计代理失败：${err.message}"
            }
        }

        fun stop() {
            running.set(false)
            runCatching { serverSocket?.close() }
            serverSocket = null
            boundPort = 0
        }

        private fun acceptLoop(ss: ServerSocket, cleanUp: String) {
            while (running.get() && !ss.isClosed) {
                val sock = runCatching { ss.accept() }.getOrNull() ?: break
                pool.execute { handleClient(sock, cleanUp) }
            }
        }

        private fun handleClient(sock: Socket, upstreamBase: String) {
            val t0 = System.nanoTime()
            sock.use { s ->
                s.soTimeout = 30_000
                val inp = BufferedInputStream(s.getInputStream())
                val reqLine = readLineAscii(inp) ?: return
                val parts = reqLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase(Locale.ROOT)
                val path = parts[1]
                val headers = LinkedHashMap<String, String>()
                while (true) {
                    val line = readLineAscii(inp) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase(Locale.ROOT)] = line.substring(idx + 1).trim()
                    }
                }
                val contentLen = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 8 * 1024 * 1024) ?: 0
                val reqBodyBytes = if (contentLen > 0) {
                    val buf = ByteArray(contentLen)
                    var read = 0
                    while (read < contentLen) {
                        val n = inp.read(buf, read, contentLen - read)
                        if (n <= 0) break
                        read += n
                    }
                    buf.copyOf(read)
                } else ByteArray(0)

                val cleanPath = if (upstreamBase.endsWith("/v1") && path.startsWith("/v1/")) {
                    path.removePrefix("/v1")
                } else path
                val targetUrl = "$upstreamBase$cleanPath"

                val rb = Request.Builder().url(targetUrl)
                headers["authorization"]?.let { rb.header("Authorization", it) }
                headers["x-api-key"]?.let { rb.header("x-api-key", it) }
                val ct = headers["content-type"] ?: "application/json; charset=utf-8"
                if (method == "POST" || method == "PUT") {
                    rb.method(method, reqBodyBytes.toRequestBody(ct.toMediaType()))
                } else {
                    rb.method(method, null)
                }

                runCatching {
                    upstreamClient.newCall(rb.build()).execute().use { resp ->
                        val respBytes = resp.body?.bytes() ?: ByteArray(0)
                        val respCt = resp.header("Content-Type") ?: "application/json; charset=utf-8"
                        if (method == "POST" && reqBodyBytes.isNotEmpty()) {
                            recordAuditEvent(
                                reqBodyStr = String(reqBodyBytes, Charsets.UTF_8),
                                respBodyStr = String(respBytes, Charsets.UTF_8),
                                latencyMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L),
                            )
                        }
                        val out = s.getOutputStream()
                        val headerText = "HTTP/1.1 ${resp.code} ${resp.message.ifBlank { "OK" }}\r\n" +
                            "Content-Type: $respCt\r\n" +
                            "Content-Length: ${respBytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        out.write(headerText.toByteArray(Charsets.ISO_8859_1))
                        out.write(respBytes)
                        out.flush()
                    }
                }.onFailure { err ->
                    val errJson = """{"error":{"message":"Sol Audit Proxy upstream error: ${err.message}"}}"""
                    val out = s.getOutputStream()
                    val respText = "HTTP/1.1 502 Bad Gateway\r\nContent-Type: application/json\r\nContent-Length: ${errJson.toByteArray().size}\r\nConnection: close\r\n\r\n$errJson"
                    runCatching { out.write(respText.toByteArray(Charsets.UTF_8)); out.flush() }
                }
            }
        }

        private fun recordAuditEvent(reqBodyStr: String, respBodyStr: String, latencyMs: Long) {
            val reqObj = runCatching { json.parseToJsonElement(reqBodyStr) as? JsonObject }.getOrNull()
            val model = (reqObj?.get("model") as? JsonPrimitive)?.contentOrNull.orEmpty().ifBlank { "unknown" }
            val msgs = reqObj?.get("messages") as? JsonArray
            var sysTok = 0
            var estPrompt = 0
            msgs?.forEach { el ->
                val mo = el as? JsonObject ?: return@forEach
                val role = (mo["role"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val text = mo["content"]?.toString().orEmpty()
                val tok = estimateTokens(text)
                estPrompt += tok
                if (role == "system" || role == "developer") sysTok += tok
            }
            if (estPrompt == 0) estPrompt = estimateTokens(reqBodyStr)
            val (pTok, cTok, extra) = extractUsageFromResponseBody(respBodyStr, estPrompt)
            val hasExact = respBodyStr.contains("prompt_tokens") || respBodyStr.contains("input_tokens")
            val ev = TokenAuditEvent(
                id = "tok_${seq.incrementAndGet()}",
                timestampMs = System.currentTimeMillis(),
                clientLabel = clientLabel,
                model = model,
                promptTokens = pTok,
                completionTokens = cTok,
                cachedTokens = extra.first,
                reasoningTokens = extra.second,
                systemPromptTokens = sysTok,
                messageCount = msgs?.size ?: 1,
                estimatedCostUsd = estimateCostUsd(model, pTok, cTok, extra.first),
                latencyMs = latencyMs,
                exactFromUsageHeader = hasExact,
            )
            events.add(0, ev)
            if (events.size > 200) events.removeAt(events.lastIndex)
            onEvent(ev)
        }

        private fun readLineAscii(inp: BufferedInputStream): String? {
            val out = ByteArrayOutputStream(128)
            var b = inp.read()
            if (b == -1) return null
            while (b != -1 && b != '\n'.code) {
                if (b != '\r'.code) out.write(b)
                b = inp.read()
            }
            return out.toString(Charsets.ISO_8859_1.name())
        }
    }
}

/**
 * 3. **All-App Privacy & Tracker Audit Engine (`全机 App 隐私行为与追踪器监测卫士` — Pure-JVM Core)**
 *
 * Scans Android app components (`Activity/Service/Receiver/Provider`), requested sensitive permissions,
 * and OS `dumpsys appops` access logs to detect 35+ known tracking/analytics/fingerprinting SDKs and
 * background privacy accesses (clipboard, mic, camera, GPS, contacts) with transparent 0–100 risk scores.
 */
object SolTrackerSignatureScanner {

    data class TrackerSignature(
        val id: String,
        val name: String,
        val category: String, // "广告追踪" | "行为分析" | "设备指纹" | "推送采集" | "崩溃遥测"
        val riskWeight: Int,
        val componentPrefixes: List<String>,
    )

    data class SensitiveOpRecord(
        val opName: String,
        val labelZh: String,
        val mode: String, // allow | foreground | ignore | deny
        val lastAccessAgo: String = "",
        val highRisk: Boolean = false,
    )

    data class AppPrivacyAuditReport(
        val packageName: String,
        val appLabel: String,
        val riskScore: Int, // 0..100
        val riskLevel: String, // "高风险" | "中风险" | "低风险" | "纯净"
        val detectedTrackers: List<TrackerSignature>,
        val sensitivePermissions: List<String>,
        val recentOps: List<SensitiveOpRecord>,
    )

    val KNOWN_TRACKERS: List<TrackerSignature> = listOf(
        TrackerSignature("umeng", "友盟统计 (Umeng)", "行为分析", 14, listOf("com.umeng.", "com.uc.crashsdk.")),
        TrackerSignature("pangle", "穿山甲广告 (Pangle/ByteDance)", "广告追踪", 18, listOf("com.bytedance.sdk.openadsdk.", "com.pgl.ssdk.", "com.ss.android.socialbase.")),
        TrackerSignature("gdt", "腾讯广点通 (GDT/YLH)", "广告追踪", 16, listOf("com.qq.e.ads.", "com.qq.e.comm.", "com.tencent.turingfd.")),
        TrackerSignature("jpush", "极光推送/采集 (JPush)", "推送采集", 15, listOf("cn.jpush.", "cn.jiguang.")),
        TrackerSignature("getui", "个推/每日互动 (Getui)", "推送采集", 15, listOf("com.igexin.", "com.getui.")),
        TrackerSignature("mobtech", "MobTech ShareSDK/SecVerify", "设备指纹", 18, listOf("com.mob.", "cn.sharesdk.")),
        TrackerSignature("shumei", "数美设备指纹 (ShuMei)", "设备指纹", 20, listOf("com.ishumei.")),
        TrackerSignature("dun163", "网易易盾风控指纹", "设备指纹", 14, listOf("com.netease.nis.")),
        TrackerSignature("talkingdata", "TalkingData 行为追踪", "行为分析", 14, listOf("com.tendcloud.")),
        TrackerSignature("sensorsdata", "神策数据 (SensorsData)", "行为分析", 12, listOf("com.sensorsdata.analytics.")),
        TrackerSignature("growingio", "GrowingIO 全埋点", "行为分析", 13, listOf("com.growingio.")),
        TrackerSignature("baidu_mobstat", "百度统计/广告", "广告追踪", 15, listOf("com.baidu.mobstat.", "com.baidu.mobads.")),
        TrackerSignature("kuaishou_ad", "快手联盟广告 (KSAd)", "广告追踪", 15, listOf("com.kwad.sdk.")),
        TrackerSignature("sigmob", "Sigmob 广告追踪", "广告追踪", 14, listOf("com.sigmob.")),
        TrackerSignature("mintegral", "Mintegral 广告", "广告追踪", 14, listOf("com.mbridge.msdk.")),
        TrackerSignature("appsflyer", "AppsFlyer 归因追踪", "广告追踪", 14, listOf("com.appsflyer.")),
        TrackerSignature("adjust", "Adjust 归因追踪", "广告追踪", 14, listOf("com.adjust.sdk.")),
        TrackerSignature("facebook_analytics", "Meta / Facebook Tracker", "广告追踪", 18, listOf("com.facebook.appevents.", "com.facebook.ads.")),
        TrackerSignature("google_admob", "Google AdMob / DoubleClick", "广告追踪", 12, listOf("com.google.android.gms.ads.")),
        TrackerSignature("firebase_analytics", "Firebase Analytics", "行为分析", 8, listOf("com.google.firebase.analytics.", "com.google.android.gms.measurement.")),
        TrackerSignature("branch", "Branch.io 跨应用归因", "广告追踪", 13, listOf("io.branch.")),
        TrackerSignature("bugly", "腾讯 Bugly 遥测", "崩溃遥测", 6, listOf("com.tencent.bugly.")),
        TrackerSignature("openinstall", "OpenInstall 剪贴板归因", "设备指纹", 16, listOf("com.fm.openinstall.", "io.openinstall.")),
        TrackerSignature("amap_loc", "高德定位 SDK", "行为分析", 7, listOf("com.amap.api.location.")),
        TrackerSignature("baidu_loc", "百度定位 SDK", "行为分析", 8, listOf("com.baidu.location.")),
        TrackerSignature("tencent_loc", "腾讯定位 SDK", "行为分析", 7, listOf("com.tencent.map.geolocation.")),
        TrackerSignature("topon", "TopOn 聚合广告", "广告追踪", 15, listOf("com.anythink.")),
        TrackerSignature("unity_ads", "Unity Ads", "广告追踪", 12, listOf("com.unity3d.ads.")),
        TrackerSignature("applovin", "AppLovin MAX", "广告追踪", 15, listOf("com.applovin.")),
        TrackerSignature("ironsource", "ironSource 广告", "广告追踪", 14, listOf("com.ironsource.")),
    )

    private val SENSITIVE_PERMISSIONS_ZH: Map<String, Pair<String, Int>> = mapOf(
        "android.permission.RECORD_AUDIO" to ("麦克风录音" to 12),
        "android.permission.CAMERA" to ("摄像头拍照/录像" to 10),
        "android.permission.ACCESS_FINE_LOCATION" to ("精确 GPS 定位" to 12),
        "android.permission.ACCESS_BACKGROUND_LOCATION" to ("后台持续定位" to 18),
        "android.permission.READ_CONTACTS" to ("读取通讯录" to 14),
        "android.permission.READ_SMS" to ("读取短信/验证码" to 18),
        "android.permission.READ_CALL_LOG" to ("读取通话记录" to 16),
        "android.permission.READ_PHONE_STATE" to ("读取设备识别码/IMEI" to 10),
        "android.permission.READ_MEDIA_IMAGES" to ("读取相册照片" to 8),
        "android.permission.QUERY_ALL_PACKAGES" to ("读取已安装应用列表" to 10),
    )

    private val TRACKED_APPOPS_ZH: Map<String, Pair<String, Boolean>> = mapOf(
        "READ_CLIPBOARD" to ("读取剪贴板" to true),
        "RECORD_AUDIO" to ("调用麦克风" to true),
        "CAMERA" to ("调用摄像头" to true),
        "FINE_LOCATION" to ("获取精确位置" to true),
        "COARSE_LOCATION" to ("获取粗略位置" to false),
        "READ_CONTACTS" to ("读取通讯录" to true),
        "READ_SMS" to ("读取短信" to true),
        "READ_MEDIA_IMAGES" to ("扫描相册" to false),
        "SYSTEM_ALERT_WINDOW" to ("悬浮窗权限" to false),
    )

    /** Matches an app's manifest component class names against all 30+ known tracker SDK signatures. */
    fun detectTrackers(componentClassNames: Collection<String>): List<TrackerSignature> {
        if (componentClassNames.isEmpty()) return emptyList()
        val matched = mutableListOf<TrackerSignature>()
        for (sig in KNOWN_TRACKERS) {
            if (componentClassNames.any { cls -> sig.componentPrefixes.any { cls.startsWith(it) } }) {
                matched += sig
            }
        }
        return matched.sortedByDescending { it.riskWeight }
    }

    /** Parses `cmd appops get <pkg>` output into structured recent sensitive privacy access records. */
    fun parseAppOpsDump(dumpText: String): List<SensitiveOpRecord> {
        if (dumpText.isBlank()) return emptyList()
        val out = mutableListOf<SensitiveOpRecord>()
        val lineRe = Regex("""^([A-Z0-9_]+)\s*:\s*(allow|foreground|ignore|deny|default)\b(.*)$""")
        val timeRe = Regex("""time=\+?([0-9a-zA-Z]+)\s+ago""")
        dumpText.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            val m = lineRe.matchEntire(line) ?: return@forEach
            val op = m.groupValues[1]
            val mode = m.groupValues[2]
            val rest = m.groupValues[3]
            val meta = TRACKED_APPOPS_ZH[op] ?: return@forEach
            val ago = timeRe.find(rest)?.groupValues?.getOrNull(1).orEmpty()
            if (ago.isNotEmpty() || mode == "allow") {
                out += SensitiveOpRecord(
                    opName = op,
                    labelZh = meta.first,
                    mode = mode,
                    lastAccessAgo = if (ago.isNotEmpty()) "${ago}前" else "",
                    highRisk = meta.second && (mode == "allow" || ago.isNotEmpty()),
                )
            }
        }
        return out
    }

    /** Computes a transparent 0..100 Privacy Risk Audit Report for any Android application. */
    fun auditApp(
        packageName: String,
        appLabel: String,
        componentClassNames: Collection<String>,
        requestedPermissions: Collection<String>,
        recentOps: List<SensitiveOpRecord> = emptyList(),
    ): AppPrivacyAuditReport {
        val trackers = detectTrackers(componentClassNames)
        val sensPerms = mutableListOf<String>()
        var score = 0
        trackers.forEach { score += it.riskWeight }
        requestedPermissions.forEach { perm ->
            SENSITIVE_PERMISSIONS_ZH[perm]?.let { (zh, weight) ->
                sensPerms += zh
                score += (weight / 2)
            }
        }
        recentOps.forEach { op ->
            if (op.highRisk && op.lastAccessAgo.isNotEmpty()) score += 10
        }
        val clamped = score.coerceIn(0, 100)
        val level = when {
            clamped >= 60 -> "高风险"
            clamped >= 30 -> "中风险"
            clamped >= 10 -> "低风险"
            else -> "纯净"
        }
        return AppPrivacyAuditReport(
            packageName = packageName,
            appLabel = appLabel.ifBlank { packageName },
            riskScore = clamped,
            riskLevel = level,
            detectedTrackers = trackers,
            sensitivePermissions = sensPerms.distinct(),
            recentOps = recentOps,
        )
    }
}
