/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.chat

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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Permanent, searchable on-device Task Report Archive for Sol Next (`v9.0.5+`).
 *
 * Solves two critical multi-round complex-task pain points:
 *  1. Earlier rounds' full reports are NEVER overwritten or truncated when a complex task spans
 *     multiple rounds or when conversation windows slide/compact.
 *  2. Both the user (via Screen 2 Round Switcher & Report Archive Sheet) and the AI agent
 *     (via the `task_report_query` native tool + pinned `[历史任务报告档案索引]`) can search,
 *     inspect verbatim, or merge ANY earlier round's complete report across threads & restarts.
 */
class SolTaskReportStore(private val storeFile: File) {
    private val json = Json {
        prettyPrint = false
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Serializable
    data class TaskReportRecord(
        val id: String,
        val threadId: String,
        val roundIndex: Int,
        val title: String,
        val reportText: String,
        val summaryExcerpt: String = "",
        val stepCount: Int = 0,
        val keySteps: List<String> = emptyList(),
        val verified: Boolean = true,
        val partial: Boolean = false,
        val totalMs: Long? = null,
        val createdAtMs: Long = System.currentTimeMillis(),
        val updatedAtMs: Long = createdAtMs,
    )

    @Serializable
    private data class ArchiveEnvelope(
        val version: Int = 1,
        val reports: List<TaskReportRecord> = emptyList(),
    )

    private val lock = Any()
    private val ioLock = Any()
    private var writeSeq = 0L
    @Volatile
    private var persistedSeq = 0L
    private val _reports = MutableStateFlow<List<TaskReportRecord>>(emptyList())
    val reports: StateFlow<List<TaskReportRecord>> = _reports.asStateFlow()

    init {
        load()
    }

    /**
     * Inserts or updates a task report record cleanly while preserving its stable 1-based [roundIndex]
     * inside [threadId]. Blank or stop-stub replies are ignored so the archive stays high-signal.
     */
    fun upsertReport(
        id: String,
        threadId: String,
        title: String,
        reportText: String,
        logs: List<String> = emptyList(),
        verified: Boolean = true,
        partial: Boolean = false,
        totalMs: Long? = null,
        createdAtMs: Long = System.currentTimeMillis(),
    ): TaskReportRecord? {
        val cleanId = id.trim()
        val cleanThread = threadId.trim().ifBlank { "default" }
        val cleanReport = reportText.trim()
        if (cleanId.isEmpty() || cleanReport.isEmpty() || cleanReport == "已停止本次执行。") return null
        val cleanTitle = title.replace('\n', ' ').trim().ifBlank { "任务报告" }.take(120)
        val cleanSteps = logs
            .map { it.trim() }
            .filter { it.startsWith("✓ ") || it.startsWith("✕ ") }
            .takeLast(24)
        val excerpt = buildExcerpt(cleanReport)

        val (record, pendingWrite) = synchronized(lock) {
            val cur = _reports.value
            val existingIdx = cur.indexOfFirst { it.id == cleanId }
            val roundIndex = if (existingIdx >= 0) {
                cur[existingIdx].roundIndex
            } else {
                val maxRound = cur.asSequence()
                    .filter { it.threadId == cleanThread }
                    .maxOfOrNull { it.roundIndex } ?: 0
                maxRound + 1
            }
            val rec = TaskReportRecord(
                id = cleanId,
                threadId = cleanThread,
                roundIndex = roundIndex,
                title = cleanTitle,
                reportText = cleanReport,
                summaryExcerpt = excerpt,
                stepCount = cleanSteps.size,
                keySteps = cleanSteps,
                verified = verified,
                partial = partial,
                totalMs = totalMs,
                createdAtMs = if (existingIdx >= 0) cur[existingIdx].createdAtMs else createdAtMs,
                updatedAtMs = if (existingIdx >= 0) System.currentTimeMillis() else createdAtMs,
            )
            val next = if (existingIdx >= 0) {
                cur.toMutableList().apply { this[existingIdx] = rec }
            } else {
                (cur + rec).sortedByDescending { it.createdAtMs }.take(MAX_ARCHIVED_REPORTS)
            }
            _reports.value = next.sortedByDescending { it.createdAtMs }
            rec to snapshotLocked()
        }
        writeSnapshotToDisk(pendingWrite.first, pendingWrite.second)
        return record
    }

    /**
     * One-time / idempotent recovery backfill from existing [SolConversationStore] threads so
     * reports generated in earlier app versions (e.g. v9.0.4) immediately appear in the archive!
     */
    fun backfillFromConversations(threads: List<SolConversationStore.ConversationThread>): Int {
        var added = 0
        val pendingWrite: Pair<Long, ByteArray>? = synchronized(lock) {
            val existingIds = _reports.value.mapTo(HashSet()) { it.id }
            val nextList = _reports.value.toMutableList()
            for (th in threads) {
                var nextRound = (nextList.asSequence()
                    .filter { it.threadId == th.id }
                    .maxOfOrNull { it.roundIndex } ?: 0) + 1
                for (turn in th.turns) {
                    if (turn.id in existingIds) continue
                    val rep = turn.replyText.trim()
                    if (rep.isBlank() || rep == "已停止本次执行。") continue
                    // Skip tiny casual 1-sentence chat replies (<20 chars with no logs) unless task-like.
                    val isCasualTiny = turn.routeInfo.startsWith("对话") && turn.logs.isEmpty() && rep.length < 40
                    if (isCasualTiny) continue
                    val cleanSteps = turn.logs
                        .map { it.trim() }
                        .filter { it.startsWith("✓ ") || it.startsWith("✕ ") }
                        .takeLast(24)
                    val rec = TaskReportRecord(
                        id = turn.id,
                        threadId = th.id,
                        roundIndex = nextRound++,
                        title = turn.intentText.replace('\n', ' ').trim().ifBlank { "历史任务" }.take(120),
                        reportText = rep,
                        summaryExcerpt = buildExcerpt(rep),
                        stepCount = cleanSteps.size,
                        keySteps = cleanSteps,
                        verified = turn.errorMsg.isNullOrBlank(),
                        partial = rep.contains("步数上限") || rep.contains("继续往下查"),
                        totalMs = turn.totalMs,
                        createdAtMs = turn.createdAtMs,
                    )
                    nextList += rec
                    existingIds += turn.id
                    added++
                }
            }
            if (added > 0) {
                _reports.value = nextList
                    .sortedByDescending { it.createdAtMs }
                    .take(MAX_ARCHIVED_REPORTS)
                snapshotLocked()
            } else {
                null
            }
        }
        pendingWrite?.let { (seq, payload) -> writeSnapshotToDisk(seq, payload) }
        return added
    }

    fun reportsForThread(threadId: String): List<TaskReportRecord> = synchronized(lock) {
        _reports.value
            .filter { it.threadId == threadId }
            .sortedBy { it.roundIndex }
    }

    fun allReports(): List<TaskReportRecord> = synchronized(lock) {
        _reports.value.sortedByDescending { it.createdAtMs }
    }

    fun getById(id: String): TaskReportRecord? = synchronized(lock) {
        _reports.value.firstOrNull { it.id == id }
    }

    fun getByThreadAndRound(threadId: String, roundIndex: Int): TaskReportRecord? = synchronized(lock) {
        _reports.value.firstOrNull { it.threadId == threadId && it.roundIndex == roundIndex }
    }

    /** Updates an archived report's title and/or full Markdown content cleanly, persisting immediately. */
    fun updateReport(
        id: String,
        newTitle: String,
        newReportText: String,
    ): TaskReportRecord? {
        val cleanId = id.trim()
        val cleanBody = newReportText.trim()
        if (cleanId.isEmpty() || cleanBody.isEmpty()) return null
        val pair: Pair<TaskReportRecord, Pair<Long, ByteArray>>? = synchronized(lock) {
            val cur = _reports.value
            val idx = cur.indexOfFirst { it.id == cleanId }
            if (idx < 0) return@synchronized null
            val old = cur[idx]
            val cleanTitle = newTitle.replace('\n', ' ').trim().ifBlank { old.title }.take(120)
            val updated = old.copy(
                title = cleanTitle,
                reportText = cleanBody,
                summaryExcerpt = buildExcerpt(cleanBody),
                updatedAtMs = System.currentTimeMillis(),
            )
            val next = cur.toMutableList().apply { this[idx] = updated }
            _reports.value = next
            updated to snapshotLocked()
        }
        if (pair == null) return null
        writeSnapshotToDisk(pair.second.first, pair.second.second)
        return pair.first
    }

    fun deleteById(id: String): Boolean {
        val pendingWrite: Pair<Long, ByteArray>? = synchronized(lock) {
            val next = _reports.value.filterNot { it.id == id }
            val removed = next.size != _reports.value.size
            if (removed) {
                _reports.value = next
                snapshotLocked()
            } else {
                null
            }
        }
        pendingWrite?.let { (seq, payload) -> writeSnapshotToDisk(seq, payload) }
        return pendingWrite != null
    }

    fun deleteMany(ids: Set<String>): Int {
        if (ids.isEmpty()) return 0
        var removed = 0
        val pendingWrite: Pair<Long, ByteArray>? = synchronized(lock) {
            val before = _reports.value.size
            val next = _reports.value.filterNot { it.id in ids }
            removed = before - next.size
            if (removed > 0) {
                _reports.value = next
                snapshotLocked()
            } else {
                null
            }
        }
        pendingWrite?.let { (seq, payload) -> writeSnapshotToDisk(seq, payload) }
        return removed
    }

    fun deleteForThread(threadId: String) {
        val pendingWrite: Pair<Long, ByteArray>? = synchronized(lock) {
            val next = _reports.value.filterNot { it.threadId == threadId }
            if (next.size != _reports.value.size) {
                _reports.value = next
                snapshotLocked()
            } else {
                null
            }
        }
        pendingWrite?.let { (seq, payload) -> writeSnapshotToDisk(seq, payload) }
    }

    /**
     * Searches archived reports by optional [threadId], optional explicit [roundIndex], and optional
     * free-text [query] (which also understands Chinese round references like "第1轮", "前2轮", "第一轮").
     */
    fun search(
        query: String = "",
        threadId: String? = null,
        roundIndex: Int? = null,
        limit: Int = 10,
    ): List<TaskReportRecord> = synchronized(lock) {
        val safeLimit = limit.coerceAtLeast(1)
        val isThreadScoped = !threadId.isNullOrBlank()
        val pool = if (isThreadScoped) {
            _reports.value.filter { it.threadId == threadId }.sortedBy { it.roundIndex }
        } else {
            _reports.value.sortedByDescending { it.createdAtMs }
        }
        if (roundIndex != null) {
            return@synchronized pool.filter { it.roundIndex == roundIndex }.take(safeLimit)
        }
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            // Thread-scoped pool is ascending by roundIndex -> latest are at tail;
            // global pool is descending by createdAtMs -> newest are at head!
            return@synchronized if (isThreadScoped) pool.takeLast(safeLimit) else pool.take(safeLimit)
        }
        val parsedRounds = parseRequestedRounds(cleanQuery, maxRound = pool.maxOfOrNull { it.roundIndex } ?: 0)
        if (parsedRounds.isNotEmpty()) {
            val threadScoped = if (isThreadScoped) pool else {
                val latestThread = _reports.value.maxByOrNull { it.createdAtMs }?.threadId
                if (latestThread != null) _reports.value.filter { it.threadId == latestThread }.sortedBy { it.roundIndex } else pool
            }
            val matched = threadScoped.filter { it.roundIndex in parsedRounds }
            if (matched.isNotEmpty()) return@synchronized matched.take(safeLimit)
        }
        val keywords = extractSearchKeywords(cleanQuery)
        if (keywords.isEmpty()) {
            return@synchronized if (isThreadScoped) pool.takeLast(safeLimit) else pool.take(safeLimit)
        }
        val scored = pool.mapNotNull { rec ->
            val titleLower = rec.title.lowercase(Locale.ROOT)
            val bodyLower = rec.reportText.lowercase(Locale.ROOT)
            var score = 0
            for (kw in keywords) {
                if (kw in titleLower) score += 4
                if (kw in bodyLower) score += 2
            }
            if (score > 0) rec to score else null
        }.sortedWith(compareByDescending<Pair<TaskReportRecord, Int>> { it.second }.thenByDescending { it.first.createdAtMs })
        scored.map { it.first }.take(safeLimit)
    }

    /**
     * Compact index injected into LLM prompts so the agent ALWAYS knows all earlier rounds exist
     * and can call `task_report_query` to fetch verbatim details without saying "查不到".
     */
    fun buildCompactIndexForPrompt(
        threadId: String,
        maxReports: Int = 12,
    ): String {
        val threadReports = reportsForThread(threadId)
        val otherRecent = allReports()
            .filter { it.threadId != threadId }
            .take(4)
        if (threadReports.isEmpty() && otherRecent.isEmpty()) return ""
        return buildString {
            appendLine("[历史任务报告档案索引 · 如需查阅前几轮完整报告，请直接调用 task_report_query 工具]")
            if (threadReports.isNotEmpty()) {
                appendLine("当前会话已归档 ${threadReports.size} 轮完整报告：")
                threadReports.takeLast(maxReports).forEach { r ->
                    val tag = if (r.partial) "阶段报告" else if (r.verified) "已完成" else "待核验"
                    appendLine("- 第${r.roundIndex}轮 (id=${r.id}, ${formatShortTime(r.createdAtMs)}, $tag, ${r.reportText.length}字)「${r.title.take(32)}」：${r.summaryExcerpt.take(100)}")
                }
            }
            if (otherRecent.isNotEmpty()) {
                appendLine("其他会话最近归档报告：")
                otherRecent.forEach { r ->
                    appendLine("- [${r.id}] (${formatShortTime(r.createdAtMs)}, ${r.reportText.length}字)「${r.title.take(28)}」：${r.summaryExcerpt.take(80)}")
                }
            }
        }.trim()
    }

    /**
     * Executes `task_report_query` native tool calls (`list` | `read` | `search` | `merge_thread`)
     * returning complete verbatim report content (never truncated to 480 chars!).
     */
    fun handleToolQuery(
        op: String,
        threadId: String,
        reportId: String = "",
        round: Int? = null,
        roundsCsv: String = "",
        query: String = "",
    ): String {
        val cleanOp = op.trim().lowercase(Locale.ROOT).ifBlank { "list" }
        return when (cleanOp) {
            "list" -> {
                val curList = reportsForThread(threadId)
                val otherList = allReports().filter { it.threadId != threadId }.take(8)
                if (curList.isEmpty() && otherList.isEmpty()) {
                    "当前暂无已归档的历史任务报告。"
                } else {
                    buildString {
                        if (curList.isNotEmpty()) {
                            appendLine("当前会话共 ${curList.size} 轮已归档报告：")
                            curList.forEach { r ->
                                appendLine("• 第 ${r.roundIndex} 轮 | id=${r.id} | ${formatShortTime(r.createdAtMs)} | ${r.reportText.length}字 | 标题：${r.title}")
                                appendLine("  摘要：${r.summaryExcerpt}")
                            }
                        }
                        if (otherList.isNotEmpty()) {
                            appendLine("\n其他会话最近归档报告（共 ${otherList.size} 份）：")
                            otherList.forEach { r ->
                                appendLine("• id=${r.id} | ${formatShortTime(r.createdAtMs)} | 标题：${r.title}")
                                appendLine("  摘要：${r.summaryExcerpt}")
                            }
                        }
                    }.trim()
                }
            }
            "read" -> {
                val targets = mutableListOf<TaskReportRecord>()
                if (reportId.isNotBlank()) {
                    getById(reportId.trim())?.let { targets += it }
                }
                if (targets.isEmpty() && roundsCsv.isNotBlank()) {
                    val nums = Regex("""\d+""").findAll(roundsCsv).mapNotNull { it.value.toIntOrNull() }.toSet()
                    if (nums.isNotEmpty()) {
                        targets += reportsForThread(threadId).filter { it.roundIndex in nums }
                    }
                }
                if (targets.isEmpty() && round != null) {
                    getByThreadAndRound(threadId, round)?.let { targets += it }
                }
                if (targets.isEmpty() && query.isNotBlank()) {
                    targets += search(query = query, threadId = threadId, limit = 3)
                        .ifEmpty { search(query = query, threadId = null, limit = 3) }
                }
                if (targets.isEmpty()) {
                    val available = reportsForThread(threadId).joinToString("、") { "第${it.roundIndex}轮(${it.id})" }
                    "未找到指定报告。当前会话可查阅的轮次：${available.ifBlank { "暂无" }}"
                } else {
                    formatVerbatimReports(targets, maxTotalChars = 14_000)
                }
            }
            "merge_thread" -> {
                val curList = reportsForThread(threadId)
                if (curList.isEmpty()) {
                    "当前会话暂无已归档的多轮报告。"
                } else {
                    formatVerbatimReports(curList, maxTotalChars = 16_000)
                }
            }
            "search" -> {
                val hits = search(query = query, threadId = threadId, limit = 6)
                    .ifEmpty { search(query = query, threadId = null, limit = 6) }
                if (hits.isEmpty()) {
                    "未在历史报告档案中搜到与「$query」匹配的记录。"
                } else {
                    formatVerbatimReports(hits, maxTotalChars = 12_000)
                }
            }
            else -> "不支持的 task_report_query 操作：$cleanOp（支持 list|read|search|merge_thread）"
        }
    }

    /**
     * Builds a complete, direct 0ms user-facing Markdown recall reply when the user simply asks
     * to view/retrieve earlier rounds' reports (e.g. "把第1轮的报告查给我看", "前几轮的报告在哪看").
     * Returns `null` if the user wants LLM analysis/comparison/merging or a new phone action.
     */
    fun tryBuildDirectRecallReply(userText: String, threadId: String): Pair<String, List<TaskReportRecord>>? {
        val clean = userText.trim()
        if (!isDirectReportRecallIntent(clean)) return null
        val curReports = reportsForThread(threadId)
        val all = allReports()
        if (curReports.isEmpty() && all.isEmpty()) {
            return "当前还没有已保存的历史任务报告。完成任意任务后，每一轮的完整报告都会自动永久归档，你可以在任务执行页顶部的「轮次切换条」或「历史报告档案」随时回查。" to emptyList()
        }
        val parsedRounds = parseRequestedRounds(clean, maxRound = curReports.maxOfOrNull { it.roundIndex } ?: 0)
        val matched = when {
            parsedRounds.isNotEmpty() && curReports.isNotEmpty() ->
                curReports.filter { it.roundIndex in parsedRounds }
            ALL_PRIOR_ROUNDS_REGEX.containsMatchIn(clean) && curReports.isNotEmpty() ->
                curReports
            else -> {
                val byKw = search(query = clean, threadId = threadId, limit = 5)
                    .ifEmpty { search(query = clean, threadId = null, limit = 5) }
                byKw.ifEmpty { curReports.ifEmpty { all.take(5) } }
            }
        }
        if (matched.isEmpty()) return null
        val header = if (matched.size == 1) {
            val r = matched.first()
            "已为你从本地报告档案中找回 **第 ${r.roundIndex} 轮** 完整报告（${formatShortTime(r.createdAtMs)}）："
        } else {
            "已为你从本地报告档案中找回 **共 ${matched.size} 轮** 完整历史报告（也可点击页面顶部「轮次切换条」或「全部报告」随时检索）："
        }
        val body = buildString {
            appendLine(header)
            matched.forEach { r ->
                appendLine()
                appendLine("### 第 ${r.roundIndex} 轮 · ${r.title.take(40)}（${formatShortTime(r.createdAtMs)}）")
                appendLine(r.reportText)
            }
        }.trim()
        return body to matched
    }

    /**
     * Retrieves relevant full reports to inject directly into Screen 1 `converse()` context when the user
     * asks to summarize, compare, or ask follow-up questions about earlier rounds' reports!
     */
    fun buildRelevantReportsContext(userText: String, threadId: String, maxTotalChars: Int = 8_000): String {
        val curReports = reportsForThread(threadId)
        if (curReports.isEmpty() && allReports().isEmpty()) return ""
        val mentionsHistory = !NON_TASK_REPORT_TOPIC_REGEX.containsMatchIn(userText) &&
            REPORT_REFERENCE_REGEX.containsMatchIn(userText)
        if (!mentionsHistory) {
            return buildCompactIndexForPrompt(threadId, maxReports = 6)
        }
        val parsedRounds = parseRequestedRounds(userText, maxRound = curReports.maxOfOrNull { it.roundIndex } ?: 0)
        val picked = when {
            parsedRounds.isNotEmpty() -> curReports.filter { it.roundIndex in parsedRounds }
            curReports.isNotEmpty() -> curReports.takeLast(6)
            else -> allReports().take(4)
        }
        return buildString {
            appendLine("【本地永久任务报告档案（可直接引用以下完整内容准确回答或汇总）】")
            append(formatVerbatimReports(picked, maxTotalChars = maxTotalChars))
        }.trim()
    }

    private fun formatVerbatimReports(records: List<TaskReportRecord>, maxTotalChars: Int): String {
        if (records.isEmpty()) return ""
        val perCap = (maxTotalChars / records.size.coerceAtLeast(1)).coerceAtLeast(1_500)
        return buildString {
            var remaining = maxTotalChars
            for (r in records) {
                if (remaining <= 160) break
                val text = if (r.reportText.length > perCap) {
                    "${r.reportText.take(perCap)}\n…（本轮报告共 ${r.reportText.length} 字，如需查看完整全文可单独读取 id=${r.id}）"
                } else {
                    r.reportText
                }
                val block = buildString {
                    appendLine("=== 第 ${r.roundIndex} 轮报告 | id=${r.id} | ${formatShortTime(r.createdAtMs)} ===")
                    appendLine("任务目标：${r.title}")
                    appendLine("报告正文：")
                    appendLine(text)
                }
                append(block.take(remaining))
                appendLine()
                remaining -= block.length
            }
        }.trim()
    }

    private fun load() {
        val pendingWrite: Pair<Long, ByteArray>? = synchronized(lock) {
            val bakFile = File(storeFile.parentFile, "${storeFile.name}.bak")
            val tmpFile = File(storeFile.parentFile, "${storeFile.name}.tmp")
            val primary = parseArchive(storeFile)
            val loaded = primary ?: parseArchive(bakFile) ?: parseArchive(tmpFile)
            _reports.value = loaded?.reports.orEmpty()
                .sortedByDescending { it.createdAtMs }
                .take(MAX_ARCHIVED_REPORTS)
            if (primary == null && storeFile.isFile && storeFile.length() > 0L) {
                runCatching {
                    val corrupt = File(storeFile.parentFile, "${storeFile.name}.corrupt")
                    Files.copy(storeFile.toPath(), corrupt.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                if (loaded != null) snapshotLocked() else null
            } else {
                null
            }
        }
        pendingWrite?.let { (seq, payload) -> writeSnapshotToDisk(seq, payload) }
    }

    private fun parseArchive(file: File): ArchiveEnvelope? {
        if (!file.isFile || file.length() <= 0L) return null
        return runCatching {
            json.decodeFromString<ArchiveEnvelope>(file.readText(Charsets.UTF_8))
        }.getOrNull()
    }

    private fun snapshotLocked(): Pair<Long, ByteArray> {
        val seq = ++writeSeq
        val env = ArchiveEnvelope(version = 1, reports = _reports.value)
        val payload = json.encodeToString(env).toByteArray(Charsets.UTF_8)
        return seq to payload
    }

    private fun writeSnapshotToDisk(seq: Long, payload: ByteArray) {
        synchronized(ioLock) {
            if (seq <= persistedSeq) return
            runCatching {
                storeFile.parentFile?.mkdirs()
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
                persistedSeq = seq
            }
        }
    }

    companion object {
        private const val MAX_ARCHIVED_REPORTS = 300

        // Topics that mention "第N轮" / "上一轮" / "报告" in normal daily chat (sports, finance, medical, academic, HR)
        // and must NEVER be hijacked as a local task-report archive recall!
        private val NON_TASK_REPORT_TOPIC_REGEX = Regex(
            "(欧冠|英超|西甲|意甲|德甲|法甲|nba|cba|世界杯|中超|亚冠|球赛|联赛|小组赛|淘汰赛|季后赛|比赛|竞赛|对决|" +
                "牛市|熊市|融资|a轮|b轮|c轮|d轮|天使轮|估值|股市|行情|楼市|" +
                "面试|笔试|复试|初试|考核|评审|" +
                "体检|化验|血常规|ct报告|病理|诊断|医检|超声|心电图|" +
                "财报|年报|季报|研报|审计报告|征信报告|实验报告|读书报告|实习报告|开题报告|调查报告|可行性报告|工作报告|述职报告)",
            RegexOption.IGNORE_CASE,
        )

        private val REPORT_REFERENCE_REGEX = Regex(
            "(?:(?:第\\s*[0-9一二三四五六七八九十两]+\\s*轮|前[0-9一二三四五六七八九十两几]+轮|上一轮|上轮|刚才那一轮).{0,10}(?:报告|汇报|任务|结果|记录|总结|档案|明细|清单|查的|查到|找的|给我看|发给我|在哪看|看看|查一下)|" +
                "(?:把|查看|查一下|看看|找一下|找到|调出|汇总|合并|对比|比较).{0,6}(?:第\\s*[0-9一二三四五六七八九十两]+\\s*轮|前[0-9一二三四五六七八九十两几]+轮|上一轮|上轮|刚才那一轮)|" +
                "历史报告|任务报告|报告档案|汇报记录|所有报告|全部报告|全部轮次|所有轮次|" +
                "(?:之前|前面|刚才|上次|那次).{0,8}(?:那份|那个|生成的|查的|任务的|的)?报告|" +
                "(?:查一下|看看|找一下|打开|查看).{0,4}(?:历史|任务|之前的|前面的|刚才的|那份|所有|全部)报告|" +
                "汇总.{0,6}轮)",
            RegexOption.IGNORE_CASE,
        )
        private val ALL_PRIOR_ROUNDS_REGEX = Regex("(前几轮|前面几轮|全部轮次|所有轮次|全部报告|所有报告|历史报告)")
        private val SYNTHESIS_OR_ACTION_REGEX = Regex("(汇总|合并|总结成|对比|比较|分析|继续|往下查|重新|打开|帮我做|发送|导出|翻译|修改)")
        private val ROUND_NUM_REGEX = Regex("""第\s*([0-9]+|[一二三四五六七八九十两]+)\s*轮""")
        private val FIRST_N_ROUNDS_REGEX = Regex("""前\s*([0-9]+|[一二三四五六七八九十两]+)\s*轮""")
        private val LAST_ROUND_REGEX = Regex("""(上一轮|上轮|刚才那一轮)""")

        fun isDirectReportRecallIntent(userText: String): Boolean {
            val clean = userText.trim()
            if (clean.length < 3 || clean.length > 60) return false
            if (NON_TASK_REPORT_TOPIC_REGEX.containsMatchIn(clean)) return false
            if (!REPORT_REFERENCE_REGEX.containsMatchIn(clean)) return false
            // If user wants AI to merge/compare/continue/operate, let the LLM handle it with full reports injected!
            if (SYNTHESIS_OR_ACTION_REGEX.containsMatchIn(clean)) return false
            return true
        }

        fun parseRequestedRounds(text: String, maxRound: Int): Set<Int> {
            val out = LinkedHashSet<Int>()
            ROUND_NUM_REGEX.findAll(text).forEach { m ->
                parseCnOrArabicInt(m.groupValues[1])?.takeIf { it > 0 }?.let { out += it }
            }
            FIRST_N_ROUNDS_REGEX.find(text)?.let { m ->
                val n = parseCnOrArabicInt(m.groupValues[1]) ?: 0
                for (i in 1..n.coerceAtMost(20)) out += i
            }
            if (LAST_ROUND_REGEX.containsMatchIn(text) && maxRound >= 1) {
                out += maxRound
            }
            return out
        }

        private fun parseCnOrArabicInt(raw: String): Int? {
            raw.toIntOrNull()?.let { return it }
            val map = mapOf('一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
            return when {
                raw == "十" -> 10
                raw.length == 1 -> map[raw[0]]
                raw.startsWith("十") && raw.length == 2 -> map[raw[1]]?.let { 10 + it }
                raw.endsWith("十") && raw.length == 2 -> map[raw[0]]?.let { it * 10 }
                raw.length == 3 && raw[1] == '十' -> {
                    val tens = map[raw[0]] ?: return null
                    val ones = map[raw[2]] ?: return null
                    tens * 10 + ones
                }
                else -> null
            }
        }

        private fun extractSearchKeywords(query: String): List<String> {
            val stripped = query
                .replace(Regex("(查一下|查询|看看|查看|找一下|找到|给我看|把|的|报告|历史|之前|前面|刚才|轮次|记录|结果)"), " ")
                .lowercase(Locale.ROOT)
            return stripped.split(Regex("[\\s,，。？！?!、:：;；]+"))
                .map { it.trim() }
                .filter { it.length >= 2 }
                .distinct()
        }

        private fun buildExcerpt(reportText: String): String =
            reportText
                .replace(Regex("""[*#`_>]+"""), "")
                .replace(Regex("""\s+"""), " ")
                .trim()
                .take(180)

        private fun formatShortTime(tsMs: Long): String =
            runCatching { SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(tsMs)) }.getOrDefault("")

        private fun formatFullTime(tsMs: Long): String =
            runCatching { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(tsMs)) }.getOrDefault("")

        /** Sanitizes a report title into a safe cross-platform export filename (`SolNext_<title>_<ts>.<ext>`). */
        fun suggestedExportFileName(title: String, ext: String): String {
            val cleanExt = ext.trim().trimStart('.').lowercase(Locale.ROOT).ifBlank { "md" }
            val safeBase = title.trim()
                .replace(Regex("""[\\/:*?"<>|\r\n\t]+"""), "_")
                .replace(Regex("""\s+"""), "_")
                .trim('_')
                .take(28)
                .ifBlank { "任务报告" }
            val stamp = runCatching { SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date()) }.getOrDefault("export")
            return "SolNext_${safeBase}_$stamp.$cleanExt"
        }

        /** Exports a single report record as clean, self-contained GitHub-Flavored Markdown. */
        fun formatMarkdownSingle(record: TaskReportRecord): String = buildString {
            appendLine("# ${record.title}")
            appendLine()
            appendLine("> 轮次：第 ${record.roundIndex} 轮 · 生成时间：${formatFullTime(record.createdAtMs)} · 字数：${record.reportText.length}")
            if (record.updatedAtMs > record.createdAtMs + 1_000L) {
                appendLine("> 最近修改：${formatFullTime(record.updatedAtMs)}")
            }
            appendLine()
            appendLine(record.reportText.trim())
            if (record.keySteps.isNotEmpty()) {
                appendLine()
                appendLine("---")
                appendLine("### 执行步骤记录")
                record.keySteps.forEach { s -> appendLine("- $s") }
            }
            appendLine()
            appendLine("---")
            append("_由 Sol Next 导出_")
        }

        /** Exports a single report record as readable plain text (Markdown symbols stripped). */
        fun formatPlainTextSingle(record: TaskReportRecord): String {
            val cleanBody = record.reportText
                .replace(Regex("""^#{1,6}\s*""", RegexOption.MULTILINE), "")
                .replace(Regex("""\*\*(.+?)\*\*"""), "$1")
                .replace(Regex("""`([^`]+)`"""), "$1")
                .trim()
            return buildString {
                appendLine(record.title)
                appendLine("第 ${record.roundIndex} 轮 | ${formatFullTime(record.createdAtMs)}")
                appendLine("========================================")
                appendLine()
                appendLine(cleanBody)
                if (record.keySteps.isNotEmpty()) {
                    appendLine()
                    appendLine("执行步骤：")
                    record.keySteps.forEach { appendLine("  $it") }
                }
            }.trim()
        }

        /** Exports a single report record as a clean standalone HTML document (ready to print / save as PDF). */
        fun formatHtmlSingle(record: TaskReportRecord): String {
            fun esc(s: String) = s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;")
            val bodyHtml = record.reportText.trim().lineSequence().joinToString("\n") { line ->
                val t = line.trim()
                when {
                    t.isEmpty() -> "<div class=\"sp\"></div>"
                    t.startsWith("### ") -> "<h3>${esc(t.removePrefix("### "))}</h3>"
                    t.startsWith("## ") -> "<h2>${esc(t.removePrefix("## "))}</h2>"
                    t.startsWith("# ") -> "<h1>${esc(t.removePrefix("# "))}</h1>"
                    t.startsWith("- ") || t.startsWith("* ") -> "<li>${esc(t.drop(2)).replace(Regex("""\*\*(.+?)\*\*"""), "<strong>$1</strong>")}</li>"
                    else -> "<p>${esc(t).replace(Regex("""\*\*(.+?)\*\*"""), "<strong>$1</strong>")}</p>"
                }
            }
            return """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<title>${esc(record.title)} - Sol Next 报告</title>
<style>
body{font-family:-apple-system,BlinkMacSystemFont,"PingFang SC","Microsoft YaHei",sans-serif;max-width:780px;margin:28px auto;padding:0 18px;color:#111827;line-height:1.75;background:#f8fafc}
.card{background:#fff;border-radius:16px;padding:24px;box-shadow:0 4px 20px rgba(15,23,42,.06);border:1px solid #e2e8f0}
.meta{color:#64748b;font-size:13px;margin-bottom:16px;padding-bottom:12px;border-bottom:1px solid #e2e8f0}
h1{font-size:22px;margin:0 0 8px}h2{font-size:18px;margin-top:20px}h3{font-size:16px;color:#2563eb;margin-top:16px}
p{margin:8px 0}li{margin:4px 0 4px 18px}.sp{height:8px}.foot{margin-top:24px;font-size:12px;color:#94a3b8;text-align:right}
</style>
</head>
<body><div class="card">
<h1>${esc(record.title)}</h1>
<div class="meta">第 ${record.roundIndex} 轮 · 生成于 ${formatFullTime(record.createdAtMs)} · 共 ${record.reportText.length} 字</div>
$bodyHtml
<div class="foot">Exported by Sol Next</div>
</div></body></html>
""".trimIndent()
        }

        /** Exports multiple archived reports into a single well-structured Markdown anthology. */
        fun formatMarkdownBatch(records: List<TaskReportRecord>, heading: String = "Sol Next 历史任务报告合集"): String = buildString {
            appendLine("# $heading")
            appendLine()
            appendLine("> 导出时间：${formatFullTime(System.currentTimeMillis())} · 共 ${records.size} 份报告")
            appendLine()
            records.forEachIndexed { idx, r ->
                if (idx > 0) appendLine("\n---\n")
                appendLine("## ${idx + 1}. 第 ${r.roundIndex} 轮 · ${r.title}")
                appendLine("_时间：${formatFullTime(r.createdAtMs)} · 字数：${r.reportText.length}_")
                appendLine()
                appendLine(r.reportText.trim())
            }
        }.trim()
    }
}
