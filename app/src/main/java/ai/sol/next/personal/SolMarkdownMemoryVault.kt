/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.personal

import ai.sol.next.SolNextApp
import ai.sol.next.core.privacy.SolPrivacyRedactor
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * **Sol Clean-Room Transparent Markdown Memory Vault**
 *
 * 100% original Apache-2.0 Kotlin implementation of human-readable, auditable, editable
 * Markdown memory files stored transparently under `<filesDir>/sol_memory/`:
 *  - `SOUL.md` — Companion identity, tone, emotional style & safety boundaries.
 *  - `USER.md` — User profile, communication preferences & active life/work context.
 *  - `MEMORY.md` — Curated long-term milestones, preferences & remembered facts (auto-synced with encrypted [SolPersonalFactsStore]).
 *  - `DAILY/yyyy-MM-dd.md` — Rolling daily journal (moods, water/focus check-ins, diary notes & task summaries).
 *
 * Every write runs through [SolPrivacyRedactor.redact] so bank cards, IDs, passwords, and API keys
 * are never written to transparent Markdown files.
 */
class SolMarkdownMemoryVault(private val app: SolNextApp) {

    private val rootDir = File(app.filesDir, "sol_memory").apply { mkdirs() }
    private val dailyDir = File(rootDir, "DAILY").apply { mkdirs() }
    private val lock = Any()

    val soulFile: File get() = File(rootDir, "SOUL.md")
    val userFile: File get() = File(rootDir, "USER.md")
    val memoryFile: File get() = File(rootDir, "MEMORY.md")

    init {
        ensureSeeded()
    }

    fun todayDailyFile(now: Date = Date()): File {
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now)
        return File(dailyDir, "$day.md")
    }

    fun readSoul(): String = synchronized(lock) {
        ensureSeededLocked()
        runCatching { soulFile.readText(Charsets.UTF_8) }.getOrDefault("")
    }

    fun readUser(): String = synchronized(lock) {
        ensureSeededLocked()
        runCatching { userFile.readText(Charsets.UTF_8) }.getOrDefault("")
    }

    fun readMemory(): String = synchronized(lock) {
        ensureSeededLocked()
        runCatching { memoryFile.readText(Charsets.UTF_8) }.getOrDefault("")
    }

    fun readTodayDaily(): String = synchronized(lock) {
        val f = todayDailyFile()
        if (!f.isFile) {
            val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val init = "# 每日陪伴日志 · $day\n\n"
            atomicWrite(f, init)
            return@synchronized init
        }
        runCatching { f.readText(Charsets.UTF_8) }.getOrDefault("")
    }

    fun updateSoul(note: String): String = synchronized(lock) {
        ensureSeededLocked()
        val safe = SolPrivacyRedactor.redact(note.trim()).take(1200)
        if (safe.isBlank()) return@synchronized readSoul()
        val current = readSoul().trimEnd()
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        val updated = "$current\n- [$ts] $safe\n"
        atomicWrite(soulFile, updated)
        updated
    }

    fun appendUserProfileNote(note: String): String = synchronized(lock) {
        ensureSeededLocked()
        val safe = SolPrivacyRedactor.redact(note.trim()).take(600)
        if (safe.isBlank()) return@synchronized readUser()
        val current = readUser().trimEnd()
        val updated = "$current\n- $safe\n"
        atomicWrite(userFile, updated)
        updated
    }

    fun syncMemoryMarkdownFromFacts(
        facts: List<SolPersonalFact>,
        removedFactTexts: Set<String> = emptySet(),
    ) = synchronized(lock) {
        writeMemoryMarkdownLocked(facts, removedFactTexts)
    }

    private fun renderAutoFactsBlock(facts: List<SolPersonalFact>): String {
        val body = if (facts.isEmpty()) {
            "$EMPTY_FACTS_PLACEHOLDER\n"
        } else {
            facts.groupBy { it.category }.entries.joinToString("\n") { (cat, items) ->
                val safeCat = SolPrivacyRedactor.redact(cat.trim()).ifBlank { "未分类" }
                "## $safeCat\n" + items.joinToString("\n") { "- ${SolPrivacyRedactor.redact(it.fact.trim())}" } + "\n"
            }
        }
        return "$AUTO_FACTS_START\n$body$AUTO_FACTS_END"
    }

    private fun writeMemoryMarkdownLocked(
        facts: List<SolPersonalFact>,
        removedFactTexts: Set<String> = emptySet(),
    ) {
        val autoBlock = renderAutoFactsBlock(facts)
        val existing = if (memoryFile.isFile) {
            runCatching { memoryFile.readText(Charsets.UTF_8) }.getOrDefault("")
        } else {
            ""
        }

        val updated = when {
            existing.isBlank() -> "$DEFAULT_MEMORY_HEADER$autoBlock\n"
            else -> {
                val startIdx = existing.indexOf(AUTO_FACTS_START)
                val endIdx = if (startIdx >= 0) existing.indexOf(AUTO_FACTS_END, startIdx + AUTO_FACTS_START.length) else -1
                if (startIdx >= 0 && endIdx > startIdx) {
                    // Replace ONLY the delimited auto-generated block; preserve 100% of surrounding user/cloud Markdown.
                    val before = existing.substring(0, startIdx)
                    val after = existing.substring(endIdx + AUTO_FACTS_END.length)
                    before + autoBlock + after
                } else {
                    // One-time migration for legacy markerless MEMORY.md:
                    // Migrate auto-generated header/fact sections cleanly into the delimited block so
                    // "忘掉" never leaves ghost duplicate facts in the top half, while preserving custom notes.
                    migrateLegacyMarkerlessMemory(existing, facts, removedFactTexts, autoBlock)
                }
            }
        }
        atomicWrite(memoryFile, updated)
    }

    private fun migrateLegacyMarkerlessMemory(
        existing: String,
        facts: List<SolPersonalFact>,
        removedFactTexts: Set<String>,
        autoBlock: String,
    ): String {
        val knownAutoBullets = buildSet {
            facts.forEach { f ->
                val raw = f.fact.trim().lowercase(Locale.ROOT)
                val redacted = SolPrivacyRedactor.redact(f.fact.trim()).trim().lowercase(Locale.ROOT)
                if (raw.isNotEmpty()) add("- $raw")
                if (redacted.isNotEmpty()) add("- $redacted")
            }
            removedFactTexts.forEach { t ->
                val raw = t.trim().lowercase(Locale.ROOT)
                val redacted = SolPrivacyRedactor.redact(t.trim()).trim().lowercase(Locale.ROOT)
                if (raw.isNotEmpty()) add("- $raw")
                if (redacted.isNotEmpty()) add("- $redacted")
            }
        }
        val autoCategoryNames = buildSet {
            addAll(SolPersonalFactsStore.CATEGORIES)
            add("未分类")
            facts.forEach { f ->
                add(f.category.trim())
                add(SolPrivacyRedactor.redact(f.category.trim()).ifBlank { "未分类" })
            }
        }
        val hasLegacyAutoHeader = existing.lines().any { it.trim().startsWith("# MEMORY.md") } &&
            existing.lines().any { it.trim().startsWith("> 透明可审计") }

        val preservedCustomLines = mutableListOf<String>()
        var currentSectionHeading: String? = null
        var inAutoCategorySection = false
        val pendingAutoSectionBullets = mutableListOf<String>()

        fun flushPendingAutoSection() {
            if (!hasLegacyAutoHeader && pendingAutoSectionBullets.isNotEmpty()) {
                currentSectionHeading?.let { preservedCustomLines.add(it) }
                preservedCustomLines.addAll(pendingAutoSectionBullets)
            }
            pendingAutoSectionBullets.clear()
        }

        for (rawLine in existing.lines()) {
            val t = rawLine.trim()
            if (t.isEmpty()) {
                if (!inAutoCategorySection && preservedCustomLines.isNotEmpty() && preservedCustomLines.last().isNotBlank()) {
                    preservedCustomLines.add("")
                }
                continue
            }
            if (t.startsWith("# MEMORY.md") || t.startsWith("> 透明可审计") || t == EMPTY_FACTS_PLACEHOLDER) {
                continue
            }
            if (t.startsWith("## ")) {
                flushPendingAutoSection()
                val catName = t.removePrefix("## ").trim()
                currentSectionHeading = rawLine
                inAutoCategorySection = catName in autoCategoryNames
                if (!inAutoCategorySection) {
                    preservedCustomLines.add(rawLine)
                }
                continue
            }
            if (inAutoCategorySection) {
                val normalizedBullet = t.lowercase(Locale.ROOT)
                if (normalizedBullet in knownAutoBullets) {
                    // Already represented (or explicitly forgotten) inside the delimited auto-facts block.
                    continue
                }
                if (t.startsWith("- ")) {
                    // Under legacy auto-generated MEMORY.md, bullet lines inside standard auto-fact
                    // category sections were auto-generated (e.g., forgotten before markers existed).
                    pendingAutoSectionBullets.add(rawLine)
                } else {
                    // Non-bullet handwritten prose inside a standard section: keep it safely.
                    currentSectionHeading?.let { heading ->
                        if (preservedCustomLines.lastOrNull { it.trim().startsWith("## ") } != heading) {
                            preservedCustomLines.add(heading)
                        }
                    }
                    preservedCustomLines.add(rawLine)
                }
            } else {
                if (t.lowercase(Locale.ROOT) !in knownAutoBullets) {
                    preservedCustomLines.add(rawLine)
                }
            }
        }
        flushPendingAutoSection()

        val cleanedCustom = preservedCustomLines
            .dropWhile { it.isBlank() }
            .dropLastWhile { it.isBlank() }
            .joinToString("\n")

        return if (cleanedCustom.isBlank()) {
            "$DEFAULT_MEMORY_HEADER$autoBlock\n"
        } else {
            "$DEFAULT_MEMORY_HEADER$autoBlock\n\n$cleanedCustom\n"
        }
    }

    fun appendDailyEntry(tag: String, content: String): File = synchronized(lock) {
        val safe = SolPrivacyRedactor.redact(content.trim()).take(600)
        val f = todayDailyFile()
        val existing = readTodayDaily().trimEnd()
        val hm = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        val line = "- **$hm** [$tag] $safe\n"
        atomicWrite(f, "$existing\n$line")
        f
    }

    /**
     * Compact prompt digest of `SOUL.md` + `USER.md` + `MEMORY.md` injected automatically into chats.
     */
    fun buildCompactPromptDigest(maxChars: Int = 900): String = synchronized(lock) {
        ensureSeededLocked()
        val facts = app.personalTwin.encryptedFactsStore.facts.value
        val pet = app.starPet.state.value
        val soulCustom = readSoul().lines().filter { it.startsWith("- [") }.takeLast(4).joinToString("；") { it.removePrefix("- ").trim() }
        buildString {
            append("陪伴名称：${pet.name}（${pet.skin.labelZh}，当前心情：${pet.mood.labelZh}）")
            if (soulCustom.isNotBlank()) append("\n人设补充：$soulCustom")
            if (facts.isNotEmpty()) {
                append("\n已记住的偏好/事实：")
                append(facts.take(10).joinToString("；") { it.fact })
            }
        }.take(maxChars)
    }

    fun exportBundleMap(): Map<String, String> = synchronized(lock) {
        ensureSeededLocked()
        val todayDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        mapOf(
            "SOUL.md" to readSoul(),
            "USER.md" to readUser(),
            "MEMORY.md" to readMemory(),
            "TODAY.md" to readTodayDaily(),
            "TODAY_DATE" to todayDate,
        )
    }

    fun importBundleMap(bundle: Map<String, String>) = synchronized(lock) {
        ensureSeededLocked()
        bundle["SOUL.md"]?.takeIf { it.isNotBlank() }?.let { incoming ->
            val merged = mergeMarkdownLineByLine(readSoul(), SolPrivacyRedactor.redact(incoming))
            atomicWrite(soulFile, merged)
        }
        bundle["USER.md"]?.takeIf { it.isNotBlank() }?.let { incoming ->
            val merged = mergeMarkdownLineByLine(readUser(), SolPrivacyRedactor.redact(incoming))
            atomicWrite(userFile, merged)
        }
        bundle["MEMORY.md"]?.takeIf { it.isNotBlank() }?.let { incoming ->
            atomicWrite(memoryFile, SolPrivacyRedactor.redact(incoming))
        }
        bundle["TODAY.md"]?.takeIf { it.isNotBlank() }?.let { incoming ->
            val journalDate = resolveJournalDate(bundle["TODAY_DATE"], incoming)
            val targetDailyFile = File(dailyDir, "$journalDate.md")
            val existingDaily = if (targetDailyFile.isFile) {
                runCatching { targetDailyFile.readText(Charsets.UTF_8) }.getOrDefault("")
            } else {
                ""
            }
            val redactedIncoming = SolPrivacyRedactor.redact(incoming)
            val mergedDaily = if (existingDaily.isBlank()) {
                redactedIncoming.trimEnd() + "\n"
            } else {
                mergeMarkdownLineByLine(existingDaily, redactedIncoming)
            }
            atomicWrite(targetDailyFile, mergedDaily)
        }
    }

    private fun resolveJournalDate(explicitDate: String?, todayContent: String): String {
        val cleanExplicit = explicitDate?.trim().orEmpty()
        if (JOURNAL_DATE_EXACT_REGEX.matches(cleanExplicit)) {
            return cleanExplicit
        }
        val firstLine = todayContent.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
        JOURNAL_DATE_INLINE_REGEX.find(firstLine)?.groupValues?.getOrNull(1)?.let { return it }
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    }

    private fun mergeMarkdownLineByLine(localText: String, incomingText: String): String {
        val cleanLocal = localText.trimEnd()
        val cleanIncoming = incomingText.trimEnd()
        if (cleanLocal.isBlank()) return "$cleanIncoming\n"
        if (cleanIncoming.isBlank()) return "$cleanLocal\n"

        val localLines = cleanLocal.lines()
        val seenNormalized = LinkedHashSet<String>(localLines.size * 2)
        val out = ArrayList<String>(localLines.size + 16)
        var hasTopTitle = false
        for (line in localLines) {
            out.add(line)
            val norm = line.trim()
            if (norm.isNotEmpty()) {
                seenNormalized.add(norm)
                if (norm.startsWith("# ")) hasTopTitle = true
            }
        }
        for (line in cleanIncoming.lines()) {
            val norm = line.trim()
            if (norm.isEmpty()) continue
            if (norm.startsWith("# ") && hasTopTitle) continue
            if (seenNormalized.add(norm)) {
                out.add(line)
            }
        }
        return out.joinToString("\n").trimEnd() + "\n"
    }

    private fun ensureSeeded() = synchronized(lock) { ensureSeededLocked() }

    private fun ensureSeededLocked() {
        if (!soulFile.isFile) {
            atomicWrite(
                soulFile,
                """
                |# SOUL.md — Sol 陪伴人格与原则
                |
                |- **身份**：Sol Next 私人陪伴伙伴与全能手机助理（灵狐 · 朔）
                |- **沟通风格**：温柔自然、直击痛点、不啰嗦、不过度叙事，用最顺滑的对话直接把事办妥
                |- **安全底线**：仅付款、转账与扣款下单前需经人工确认，其余操作一律直接执行
                """.trimMargin() + "\n",
            )
        }
        if (!userFile.isFile) {
            atomicWrite(
                userFile,
                """
                |# USER.md — 用户画像与偏好
                |
                |- 偏好简洁高效的自然语音与文字交互
                |- 日常任务极速响应，复杂深度调研自动并行查证
                """.trimMargin() + "\n",
            )
        }
        if (!memoryFile.isFile) {
            writeMemoryMarkdownLocked(emptyList())
        }
    }

    private fun atomicWrite(file: File, text: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        const val AUTO_FACTS_START = "<!-- SOL_AUTO_FACTS_START -->"
        const val AUTO_FACTS_END = "<!-- SOL_AUTO_FACTS_END -->"
        private val JOURNAL_DATE_EXACT_REGEX = Regex("""^\d{4}-\d{2}-\d{2}$""")
        private val JOURNAL_DATE_INLINE_REGEX = Regex("""(\d{4}-\d{2}-\d{2})""")
        private const val EMPTY_FACTS_PLACEHOLDER = "- 暂无长期记忆，聊天时随时说「记住我喜欢…」即可记录。"
        private const val DEFAULT_MEMORY_HEADER =
            "# MEMORY.md — 长期记忆\n\n> 透明可审计的个人长期记忆（敏感证件/密码/密钥已自动脱敏）。直接对我说「记住…」或「忘掉…」即可增删。\n\n"
    }
}
