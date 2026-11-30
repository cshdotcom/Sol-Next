/*
 * Copyright (c) 2026 重阳 (Chongyang) — Sol Next Project
 * Licensed under the Sol Next Source-Available License v1.0 (see LICENSE).
 * PERMITTED: Reading, learning, and security/privacy auditing & analysis.
 * PROHIBITED WITHOUT WRITTEN CONSENT (chongyangzhang92@gmail.com): Copying, porting,
 * re-implementing, or generating derivative works (including via AI coding assistants).
 */

package ai.sol.next.core.frontier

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
 * On-Device Personal Knowledge Graph + 2-Hop GraphRAG Engine.
 *
 * Inspired by Microsoft GraphRAG & HippoRAG (NeurIPS):
 *  - Extracts and persists structured `(subject, relation, object)` triples from user instructions,
 *    completed task reports, and manual pins.
 *  - Performs 2-hop graph neighborhood traversal so querying any entity recalls connected
 *    preferences, prices, places, contacts, and historical facts in `< 1ms`.
 */
class SolKnowledgeGraphEngine(
    private val storeFile: File,
) {
    @Serializable
    data class TripleEdge(
        val id: String,
        val subject: String,
        val relation: String,
        val obj: String,
        val source: String = "自动抽取",
        val confidence: Float = 0.85f,
        val updatedAtMs: Long = System.currentTimeMillis(),
    )

    @Serializable
    private data class StoreBlob(
        val version: Int = 1,
        val triples: List<TripleEdge> = emptyList(),
    )

    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }
    private val triples = mutableListOf<TripleEdge>()
    private val _edges = MutableStateFlow<List<TripleEdge>>(emptyList())
    val edges: StateFlow<List<TripleEdge>> = _edges.asStateFlow()

    init {
        loadFromDisk()
    }

    fun upsertTriple(
        subject: String,
        relation: String,
        obj: String,
        source: String = "手动写入",
        confidence: Float = 0.9f,
    ): TripleEdge? = synchronized(lock) {
        val s = SolPrivacyRedactor.redact(subject.trim()).trim().take(36)
        val r = relation.trim().take(24)
        val o = SolPrivacyRedactor.redact(obj.trim()).trim().take(80)
        if (s.isEmpty() || r.isEmpty() || o.isEmpty()) return null
        val now = System.currentTimeMillis()
        val existingIdx = triples.indexOfFirst {
            it.subject.equals(s, true) && it.relation.equals(r, true) && it.obj.equals(o, true)
        }
        val saved = if (existingIdx >= 0) {
            val updated = triples[existingIdx].copy(
                confidence = maxOf(triples[existingIdx].confidence, confidence.coerceIn(0.1f, 1.0f)),
                updatedAtMs = now,
            )
            // Promote reinforced triple to MRU head so frequently confirmed facts resist eviction
            triples.removeAt(existingIdx)
            triples.add(0, updated)
            updated
        } else {
            TripleEdge(
                id = "kg_" + UUID.randomUUID().toString().replace("-", "").take(10),
                subject = s,
                relation = r,
                obj = o,
                source = source.take(24),
                confidence = confidence.coerceIn(0.1f, 1.0f),
                updatedAtMs = now,
            ).also { triples.add(0, it) }
        }
        while (triples.size > MAX_TRIPLES) triples.removeAt(triples.lastIndex)
        persistLocked()
        publishLocked()
        saved
    }

    /** Automatically extracts structured entity-relation triples from Chinese/English reports & notes. */
    fun ingestFromText(text: String, source: String = "任务报告"): List<TripleEdge> {
        val clean = SolPrivacyRedactor.redact(text.trim())
        if (clean.length < 8) return emptyList()
        val added = mutableListOf<TripleEdge>()

        // Pattern 1: "A 最低价/实付/价格 ¥1399"
        PRICE_TRIPLE_REGEX.findAll(clean).take(4).forEach { m ->
            val item = m.groupValues[1].trim().trim('「', '」', '《', '》', '*', ' ', '：', ':')
            val price = m.groupValues[2].trim()
            if (item.length in 2..28) {
                upsertTriple(item, "参考价格", price, source, 0.85f)?.let(added::add)
            }
        }
        // Pattern 2: "偏好/喜欢/常用/默认/地址/公司/住在 + value"
        PREF_TRIPLE_REGEX.findAll(clean).take(4).forEach { m ->
            val rel = m.groupValues[1].trim()
            val value = m.groupValues[2].trim().trim('。', '，', ',', ';', '；', ' ')
            if (value.length in 2..40) {
                upsertTriple("用户", rel, value, source, 0.88f)?.let(added::add)
            }
        }
        // Pattern 3: Markdown "Key：Value" factual bullets
        BULLET_KV_REGEX.findAll(clean).take(4).forEach { m ->
            val k = m.groupValues[1].trim().trim('*', '`', ' ')
            val v = m.groupValues[2].trim().trim('*', '`', ' ')
            if (k.length in 2..16 && v.length in 2..48 && !k.contains("步骤") && !k.contains("进度")) {
                upsertTriple(k, "记录值", v, source, 0.78f)?.let(added::add)
            }
        }
        return added
    }

    /**
     * 2-Hop GraphRAG neighborhood search: finds seed nodes matching [query] ranked by specificity & confidence,
     * then expands 2-hop neighbors through specific entities BEFORE generic hubs (`用户`/`user`) to prevent
     * hub-explosion noise while preserving rich associative recall.
     */
    fun queryGraph(query: String, maxHops: Int = 2, limit: Int = 8): List<TripleEdge> = synchronized(lock) {
        if (triples.isEmpty() || query.isBlank()) return emptyList()
        val safeLimit = limit.coerceIn(1, 32)
        val qLower = query.trim().lowercase()
        val qPrefix = qLower.take(12)
        val hop1Scored = ArrayList<Pair<TripleEdge, Float>>()

        // Hop 1: direct entity/relation match scored by specificity + confidence
        for (e in triples) {
            val sLow = e.subject.lowercase()
            val oLow = e.obj.lowercase()
            var matchScore = 0f
            if (sLow.isNotEmpty() && qLower.contains(sLow)) {
                matchScore += if (sLow in GENERIC_HUB_ENTITIES) 0.55f else 1.2f + (sLow.length.coerceAtMost(12) * 0.04f)
            }
            if (oLow.isNotEmpty() && qLower.contains(oLow)) {
                matchScore += if (oLow in GENERIC_HUB_ENTITIES) 0.55f else 1.2f + (oLow.length.coerceAtMost(12) * 0.04f)
            }
            if (matchScore == 0f && qPrefix.length >= 2) {
                if (e.subject.length >= 2 && sLow.contains(qPrefix)) matchScore += 0.9f
                if (e.obj.length >= 2 && oLow.contains(qPrefix)) matchScore += 0.9f
            }
            if (matchScore > 0f) {
                hop1Scored += e to (matchScore + e.confidence * 0.35f)
            }
        }
        hop1Scored.sortByDescending { it.second }

        val result = LinkedHashSet<TripleEdge>(safeLimit)
        val specificSeeds = LinkedHashSet<String>()
        val genericSeeds = LinkedHashSet<String>()
        for ((e, _) in hop1Scored) {
            result += e
            val sLow = e.subject.lowercase()
            val oLow = e.obj.lowercase()
            if (sLow in GENERIC_HUB_ENTITIES) genericSeeds += sLow else specificSeeds += sLow
            if (oLow in GENERIC_HUB_ENTITIES) genericSeeds += oLow else specificSeeds += oLow
            if (result.size >= safeLimit) break
        }

        // Hop 2a: expand specific entity neighbors FIRST (high-signal associative bridge)
        if (maxHops >= 2 && specificSeeds.isNotEmpty() && result.size < safeLimit) {
            for (e in triples) {
                if (e in result) continue
                if (e.subject.lowercase() in specificSeeds || e.obj.lowercase() in specificSeeds) {
                    result += e
                    if (result.size >= safeLimit) break
                }
            }
        }
        // Hop 2b: only expand generic hub ("用户") if slots remain and no specific edges filled them
        if (maxHops >= 2 && genericSeeds.isNotEmpty() && specificSeeds.isEmpty() && result.size < safeLimit) {
            for (e in triples) {
                if (e in result) continue
                if (e.subject.lowercase() in genericSeeds || e.obj.lowercase() in genericSeeds) {
                    result += e
                    if (result.size >= safeLimit) break
                }
            }
        }
        result.take(safeLimit)
    }

    fun formatPromptContext(query: String, limit: Int = 5, maxChars: Int = 900): String {
        val hits = queryGraph(query, maxHops = 2, limit = limit)
        if (hits.isEmpty()) return ""
        val sb = StringBuilder(minOf(maxChars, 900))
        sb.append("[GraphRAG 个人知识图谱 · 2跳关联召回 ").append(hits.size).append(" 条]\n")
        for (e in hits) {
            val line = "- (${e.subject}) --[${e.relation}]--> (${e.obj})\n"
            if (sb.length + line.length > maxChars && sb.length > 48) break
            sb.append(line)
        }
        return sb.toString().trim()
    }

    fun deleteById(id: String): Boolean = synchronized(lock) {
        val ok = triples.removeAll { it.id == id }
        if (ok) {
            persistLocked()
            publishLocked()
        }
        ok
    }

    fun clearAll() {
        synchronized(lock) {
            triples.clear()
            persistLocked()
            publishLocked()
        }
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
                triples.clear()
                triples.addAll(blob.triples.take(MAX_TRIPLES))
                publishLocked()
            }
        }
    }

    private fun persistLocked() {
        runCatching {
            storeFile.parentFile?.mkdirs()
            val payload = json.encodeToString(StoreBlob(triples = triples.toList())).toByteArray(Charsets.UTF_8)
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
        _edges.value = triples.toList()
    }

    companion object {
        private const val MAX_TRIPLES = 400
        private val GENERIC_HUB_ENTITIES = setOf("用户", "user", "我", "本人")
        private val PRICE_TRIPLE_REGEX = Regex("""([\u4e00-\u9fa5A-Za-z0-9\s]{2,24}?)(?:最低价|实付|售价|均价|总计|花费)[^\d¥￥$]{0,6}([¥￥$€£]?\s?\d+(?:[.,]\d+)?\s?元?)""")
        private val PREF_TRIPLE_REGEX = Regex("""(偏好|喜欢|习惯|常用地址|公司地址|收货地址|预算|住在|常去)(?:是|为|在|：|:)?\s*([^\n，,。；;]{2,36})""")
        private val BULLET_KV_REGEX = Regex("""(?m)^[-*•]\s*\*{0,2}([\u4e00-\u9fa5A-Za-z0-9]{2,14})\*{0,2}\s*[：:]\s*([^\n]{2,48})$""")
    }
}
