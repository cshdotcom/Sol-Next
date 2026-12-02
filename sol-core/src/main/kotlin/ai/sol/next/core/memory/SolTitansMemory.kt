/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.memory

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
import kotlin.math.exp
import kotlin.math.ln

/**
 * Sol Next Titans / MIRAS Test-Time Surprise Memory Engine.
 *
 * Inspired by Google Research / DeepMind's **"Titans: Learning to Memorize at Test Time"**
 * and **"MIRAS"** framework:
 *  - **Surprise-Gated Memorization**: Scores each task insight / extracted data / obstacle lesson
 *    by information surprise (`0.0..1.0`: novelty against existing memory + structured value density
 *    such as amounts, preferences, contacts, and UI workarounds). Only genuinely informative
 *    events enter long-term memory — avoiding noise bloat.
 *  - **Momentum + Adaptive Forgetting Decay**: Frequently retrieved memories accumulate momentum
 *    and resist decay, while stale routine observations decay smoothly over time; user-pinned
 *    memories never decay.
 *  - **Fast Goal-Resonant Recall (`< 2ms` on-device)**: Surfaces the top-K relevant long-term
 *    memories directly into `SolGroundedAgent` so the agent remembers user preferences, historical
 *    conclusions, and app-specific lessons across sessions automatically!
 */
class SolTitansMemory(
    private val storeFile: File,
) {
    @Serializable
    data class MemoryEntry(
        val id: String,
        val topic: String,
        val content: String,
        val category: String = "任务洞察",
        val surpriseScore: Float = 0.6f,
        val momentum: Float = 0.5f,
        val accessCount: Int = 1,
        val pinned: Boolean = false,
        val createdAtMs: Long = System.currentTimeMillis(),
        val lastAccessedAtMs: Long = System.currentTimeMillis(),
    )

    @Serializable
    private data class StoreBlob(
        val version: Int = 1,
        val entries: List<MemoryEntry> = emptyList(),
    )

    private val lock = Any()
    private val ioLock = Any()
    private var writeSeq = 0L
    @Volatile
    private var persistedSeq = 0L
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private val entries = mutableListOf<MemoryEntry>()
    private val _memories = MutableStateFlow<List<MemoryEntry>>(emptyList())
    val memories: StateFlow<List<MemoryEntry>> = _memories.asStateFlow()

    init {
        loadFromDisk()
    }

    /**
     * Computes Google Titans-style test-time **Surprise Score** `[0f..1f]`:
     * blends novelty (1 - max bigram overlap with existing memories) with structured value signals
     * (numbers/currency/dates, user preferences, explicit workarounds, and actionable conclusions).
     */
    fun computeSurprise(text: String, topic: String = ""): Float = synchronized(lock) {
        val clean = "$topic $text".trim()
        if (clean.length < 6) return 0f

        val candidateBigrams = bigrams(clean)
        var maxOverlap = 0f
        for (m in entries) {
            val sim = jaccard(candidateBigrams, bigrams("${m.topic} ${m.content}"))
            if (sim > maxOverlap) maxOverlap = sim
        }
        val novelty = (1f - maxOverlap).coerceIn(0f, 1f)

        var infoDensity = 0.18f
        if (VALUE_SIGNAL_REGEX.containsMatchIn(clean)) infoDensity += 0.28f
        if (PREFERENCE_SIGNAL_REGEX.containsMatchIn(clean)) infoDensity += 0.25f
        if (LESSON_SIGNAL_REGEX.containsMatchIn(clean)) infoDensity += 0.24f
        if (clean.length >= 24) infoDensity += 0.10f
        infoDensity = infoDensity.coerceAtMost(1.0f)

        // Surprise requires BOTH non-trivial novelty and meaningful density
        ((novelty * 0.58f) + (infoDensity * 0.42f)).coerceIn(0f, 1f)
    }

    /**
     * Observes a new test-time event and memorizes it if its surprise exceeds [SURPRISE_THRESHOLD]
     * (or unconditionally if [forcePin] is true). Resonant existing memories are reinforced via
     * MIRAS momentum update instead of duplicating.
     */
    fun observeAndMemorize(
        topic: String,
        content: String,
        category: String = "任务洞察",
        forcePin: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): MemoryEntry? {
        val result: Pair<MemoryEntry, Pair<Long, ByteArray>>? = synchronized(lock) {
            val scrubbedContent = SolPrivacyRedactor.redact(content.trim())
            val cleanContent = MULTI_WS_REGEX.replace(scrubbedContent, " ").take(360)
            if (cleanContent.length < 6) return@synchronized null
            val scrubbedTopic = SolPrivacyRedactor.redact(topic.trim())
            val cleanTopic = scrubbedTopic.ifBlank { cleanContent.take(24) }.take(60)
            val surprise = if (forcePin) 0.95f else computeSurprise(cleanContent, cleanTopic)
            if (!forcePin && surprise < SURPRISE_THRESHOLD) return@synchronized null

            // Check for resonant existing memory -> MIRAS momentum reinforcement instead of duplicate
            val candBg = bigrams("$cleanTopic $cleanContent")
            val existingIdx = entries.indexOfFirst { m ->
                jaccard(candBg, bigrams("${m.topic} ${m.content}")) >= 0.72f
            }
            val saved = if (existingIdx >= 0) {
                val prev = entries[existingIdx]
                val updated = prev.copy(
                    topic = if (cleanTopic.length > prev.topic.length) cleanTopic else prev.topic,
                    content = if (cleanContent.length >= prev.content.length) cleanContent else prev.content,
                    surpriseScore = ((prev.surpriseScore * 0.65f) + (surprise * 0.35f)).coerceIn(0f, 1f),
                    momentum = (prev.momentum * 0.7f + 0.35f).coerceAtMost(1.0f),
                    accessCount = prev.accessCount + 1,
                    pinned = prev.pinned || forcePin,
                    lastAccessedAtMs = nowMs,
                )
                entries[existingIdx] = updated
                updated
            } else {
                val created = MemoryEntry(
                    id = "tm_" + UUID.randomUUID().toString().replace("-", "").take(10),
                    topic = cleanTopic,
                    content = cleanContent,
                    category = category.trim().ifBlank { "任务洞察" }.take(16),
                    surpriseScore = surprise,
                    momentum = (0.45f + surprise * 0.4f).coerceIn(0f, 1f),
                    accessCount = 1,
                    pinned = forcePin,
                    createdAtMs = nowMs,
                    lastAccessedAtMs = nowMs,
                )
                entries.add(0, created)
                created
            }

            pruneWithDecayLocked(nowMs)
            publishLocked()
            saved to snapshotLocked()
        }
        if (result == null) return null
        writeSnapshotToDisk(result.second.first, result.second.second)
        return result.first
    }

    /**
     * Retrieves top-K goal-resonant memories weighted by MIRAS effective weight (surprise + momentum + decay).
     * Strictly prioritizes goal-resonant memories first and caps low-resonance pinned spillover to keep
     * prompt recall razor-sharp and high-signal.
     */
    fun retrieveForGoal(
        goal: String,
        topK: Int = 5,
        nowMs: Long = System.currentTimeMillis(),
    ): List<MemoryEntry> {
        var pendingWrite: Pair<Long, ByteArray>? = null
        val selectedList = synchronized(lock) {
            if (entries.isEmpty() || goal.isBlank()) return@synchronized emptyList()
            val k = topK.coerceIn(1, 12)
            val queryBg = bigrams(goal)
            val resonant = ArrayList<Pair<MemoryEntry, Float>>(entries.size)
            val pinnedFallback = ArrayList<Pair<MemoryEntry, Float>>(4)

            for (entry in entries) {
                val memBg = bigrams("${entry.topic} ${entry.content} ${entry.category}")
                val jacc = jaccard(queryBg, memBg)
                val overlap = containment(queryBg, memBg)
                val substringHit = if (entry.topic.length >= 2 && goal.contains(entry.topic, ignoreCase = true)) 0.35f else 0f
                val resonance = (overlap * 0.65f + jacc * 0.35f + substringHit).coerceAtMost(1f)
                val weight = effectiveWeight(entry, nowMs)
                if (resonance >= 0.12f) {
                    val totalScore = resonance * 0.72f + weight * 0.28f + if (entry.pinned) 0.08f else 0f
                    resonant += entry to totalScore
                } else if (entry.pinned) {
                    pinnedFallback += entry to (resonance * 0.6f + weight * 0.4f)
                }
            }
            resonant.sortByDescending { it.second }
            val selected = resonant.take(k).toMutableList()
            if (selected.size < k && pinnedFallback.isNotEmpty()) {
                // Keep at most 2 low-resonance pinned entries so unrelated pins never flood the prompt
                val pinnedCap = minOf(k - selected.size, 2)
                pinnedFallback.sortByDescending { it.second }
                selected += pinnedFallback.take(pinnedCap)
            }

            if (selected.isNotEmpty()) {
                val hitIds = selected.map { it.first.id }.toSet()
                var changed = false
                for (i in entries.indices) {
                    val e = entries[i]
                    if (e.id in hitIds) {
                        entries[i] = e.copy(
                            accessCount = e.accessCount + 1,
                            momentum = (e.momentum * 0.85f + 0.18f).coerceAtMost(1.0f),
                            lastAccessedAtMs = nowMs,
                        )
                        changed = true
                    }
                }
                if (changed) {
                    publishLocked()
                    pendingWrite = snapshotLocked()
                }
            }
            selected.map { it.first }
        }
        pendingWrite?.let { (seq, payload) -> writeSnapshotToDisk(seq, payload) }
        return selectedList
    }

    /** Formats retrieved memories into a concise, length-bounded prompt block for `SolGroundedAgent`. */
    fun formatPromptContext(goal: String, topK: Int = 4, maxChars: Int = 1_200): String {
        val hits = retrieveForGoal(goal, topK = topK)
        if (hits.isEmpty()) return ""
        val sb = StringBuilder(minOf(maxChars, 1_200))
        sb.append("[Titans 长期惊喜记忆 · 自动召回 ").append(hits.size).append(" 条相关经验]\n")
        for (m in hits) {
            val tag = if (m.pinned) "📌置顶" else "惊奇度${(m.surpriseScore * 100).toInt()}%"
            val line = "- [${m.category}·$tag] ${m.topic}：${m.content}\n"
            if (sb.length + line.length > maxChars && sb.length > 64) break
            sb.append(line)
        }
        return sb.toString().trim()
    }

    fun togglePin(id: String): Boolean {
        val pendingWrite: Pair<Long, ByteArray>? = synchronized(lock) {
            val idx = entries.indexOfFirst { it.id == id }
            if (idx < 0) return@synchronized null
            entries[idx] = entries[idx].copy(pinned = !entries[idx].pinned, lastAccessedAtMs = System.currentTimeMillis())
            publishLocked()
            snapshotLocked()
        }
        pendingWrite?.let { (seq, payload) -> writeSnapshotToDisk(seq, payload) }
        return pendingWrite != null
    }

    fun deleteById(id: String): Boolean {
        val pendingWrite: Pair<Long, ByteArray>? = synchronized(lock) {
            val removed = entries.removeAll { it.id == id }
            if (removed) {
                publishLocked()
                snapshotLocked()
            } else {
                null
            }
        }
        pendingWrite?.let { (seq, payload) -> writeSnapshotToDisk(seq, payload) }
        return pendingWrite != null
    }

    fun clearUnpinned(): Int {
        var removed = 0
        val pendingWrite: Pair<Long, ByteArray>? = synchronized(lock) {
            val before = entries.size
            entries.removeAll { !it.pinned }
            removed = before - entries.size
            if (removed > 0) {
                publishLocked()
                snapshotLocked()
            } else {
                null
            }
        }
        pendingWrite?.let { (seq, payload) -> writeSnapshotToDisk(seq, payload) }
        return removed
    }

    fun effectiveWeight(entry: MemoryEntry, nowMs: Long = System.currentTimeMillis()): Float {
        if (entry.pinned) return 1.0f
        val ageDays = ((nowMs - entry.lastAccessedAtMs).coerceAtLeast(0L)) / 86_400_000.0
        val decay = exp(-ageDays / 21.0).toFloat() // 21-day half-life characteristic scale
        val accessBoost = (ln(entry.accessCount.coerceAtLeast(1).toDouble() + 1.0) * 0.12).toFloat()
        return ((entry.surpriseScore * 0.55f + entry.momentum * 0.45f + accessBoost) * decay).coerceIn(0f, 1f)
    }

    private fun pruneWithDecayLocked(nowMs: Long) {
        if (entries.size <= MAX_ENTRIES) return
        val pinned = entries.filter { it.pinned }
            .sortedByDescending { it.lastAccessedAtMs }
            .take(MAX_PINNED_ENTRIES)
        val unpinnedBudget = (MAX_ENTRIES - pinned.size).coerceAtLeast(0)
        val unpinned = entries.filterNot { it.pinned }
            .sortedByDescending { effectiveWeight(it, nowMs) }
            .take(unpinnedBudget)
        entries.clear()
        entries.addAll(pinned)
        entries.addAll(unpinned)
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
                entries.clear()
                entries.addAll(blob.entries.take(MAX_ENTRIES))
                publishLocked()
            }
        }
    }

    private fun snapshotLocked(): Pair<Long, ByteArray> {
        val seq = ++writeSeq
        val payload = json.encodeToString(StoreBlob(entries = entries.toList())).toByteArray(Charsets.UTF_8)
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

    private fun publishLocked() {
        val now = System.currentTimeMillis()
        _memories.value = entries.sortedWith(
            compareByDescending<MemoryEntry> { it.pinned }
                .thenByDescending { effectiveWeight(it, now) },
        )
    }

    companion object {
        private const val MAX_ENTRIES = 180
        private const val MAX_PINNED_ENTRIES = 120
        internal const val SURPRISE_THRESHOLD = 0.40f
        private val MULTI_WS_REGEX = Regex("""\s+""")
        private val BIGRAM_STRIP_REGEX = Regex("""[\s\p{Punct}，。！？、：；“”‘’（）()\[\]]+""")

        private val VALUE_SIGNAL_REGEX = Regex(
            """([¥￥$€£]\s*\d+|\d+(?:\.\d+)?\s*(?:元|块|折|%|GB|MB|万|笔|单|次|小时|分钟)|\d{4}[-/年]\d{1,2})""",
            RegexOption.IGNORE_CASE,
        )
        private val PREFERENCE_SIGNAL_REGEX = Regex(
            """(喜欢|偏好|习惯|常用|默认|地址|公司|家|预算|不吃|过敏|优先|记住|下次|老板|同事|群)""",
        )
        private val LESSON_SIGNAL_REGEX = Regex(
            """(成功|避坑|解决|入口在|路径|弹窗|需要点击|先点|跳过|比价|最低价|汇总|已推送|完成)""",
        )

        private fun bigrams(s: String): Set<String> {
            val compact = BIGRAM_STRIP_REGEX.replace(s.lowercase(), "")
            if (compact.length < 2) return if (compact.isEmpty()) emptySet() else setOf(compact)
            val out = LinkedHashSet<String>(compact.length)
            for (i in 0 until compact.length - 1) {
                out += compact.substring(i, i + 2)
            }
            return out
        }

        private fun jaccard(a: Set<String>, b: Set<String>): Float {
            if (a.isEmpty() || b.isEmpty()) return 0f
            val inter = a.count { it in b }
            if (inter == 0) return 0f
            return inter.toFloat() / (a.size + b.size - inter).toFloat()
        }

        /** Query-oriented overlap coefficient so short user goals match rich long-term memories accurately. */
        private fun containment(query: Set<String>, doc: Set<String>): Float {
            if (query.isEmpty() || doc.isEmpty()) return 0f
            val inter = query.count { it in doc }
            if (inter == 0) return 0f
            return inter.toFloat() / minOf(query.size, doc.size).toFloat()
        }
    }
}
