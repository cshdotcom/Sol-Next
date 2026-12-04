/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.hyper

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * **Sol Runtime Self-Learning App Playbook Store (`SolLearnedAppPlaybookStore`)**
 *
 * Complements the 460+ built-in pre-parsed apps in [SolAppPlaybookAtlas] + [SolExtendedAppAtlas]
 * by crystallizing real verified navigation landmarks, popup dismissals, and successful step
 * shortcuts discovered at runtime on ANY app installed on the user's phone (including niche,
 * regional, enterprise, or newly redesigned apps).
 *
 * Thread-safe, bounded (max 120 apps, max 5 concise tips per app), atomic disk persistence.
 */
class SolLearnedAppPlaybookStore(private val storageFile: File? = null) {

    @Serializable
    data class LearnedAppEntry(
        val packageName: String,
        val appName: String = "",
        val tips: List<String> = emptyList(),
        val pitfalls: List<String> = emptyList(),
        val successCount: Int = 0,
        val updatedAtMs: Long = 0L,
    )

    @Serializable
    private data class StoreBlob(
        val entries: List<LearnedAppEntry> = emptyList(),
    )

    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val entries = LinkedHashMap<String, LearnedAppEntry>()

    init {
        loadFromDisk()
    }

    /** Records a verified successful navigation tip/landmark for [packageName]. */
    fun recordSuccessTip(
        packageName: String,
        tip: String,
        appName: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val pkg = packageName.trim().lowercase()
        val cleanTip = tip.trim().replace(Regex("""\s+"""), " ").take(96)
        if (pkg.isEmpty() || cleanTip.length < 4) return
        synchronized(lock) {
            val existing = entries[pkg]
            val mergedTips = buildList {
                add(cleanTip)
                existing?.tips?.forEach { old ->
                    if (!old.equals(cleanTip, ignoreCase = true) && size < MAX_TIPS_PER_APP) {
                        add(old)
                    }
                }
            }
            entries[pkg] = LearnedAppEntry(
                packageName = pkg,
                appName = appName.trim().ifBlank { existing?.appName.orEmpty() },
                tips = mergedTips,
                pitfalls = existing?.pitfalls.orEmpty(),
                successCount = (existing?.successCount ?: 0) + 1,
                updatedAtMs = nowMs,
            )
            // Evict least-recently-updated when over capacity
            while (entries.size > MAX_APPS) {
                val oldestKey = entries.values.minByOrNull { it.updatedAtMs }?.packageName ?: break
                entries.remove(oldestKey)
            }
            persistToDiskLocked()
        }
    }

    /** Persists a real failure/pitfall avoidance rule discovered via Reflexion so Sol NEVER repeats it across sessions. */
    fun recordPitfall(
        packageName: String,
        pitfall: String,
        appName: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val pkg = packageName.trim().lowercase()
        val cleanPitfall = pitfall.trim().replace(Regex("""\s+"""), " ").take(96)
        if (pkg.isEmpty() || cleanPitfall.length < 4) return
        synchronized(lock) {
            val existing = entries[pkg]
            val mergedPitfalls = buildList {
                add(cleanPitfall)
                existing?.pitfalls?.forEach { old ->
                    if (!old.equals(cleanPitfall, ignoreCase = true) && size < MAX_PITFALLS_PER_APP) {
                        add(old)
                    }
                }
            }
            entries[pkg] = LearnedAppEntry(
                packageName = pkg,
                appName = appName.trim().ifBlank { existing?.appName.orEmpty() },
                tips = existing?.tips.orEmpty(),
                pitfalls = mergedPitfalls,
                successCount = existing?.successCount ?: 0,
                updatedAtMs = nowMs,
            )
            while (entries.size > MAX_APPS) {
                val oldestKey = entries.values.minByOrNull { it.updatedAtMs }?.packageName ?: break
                entries.remove(oldestKey)
            }
            persistToDiskLocked()
        }
    }

    fun formatLearnedTipsFor(packageName: String): String {
        val pkg = packageName.trim().lowercase()
        if (pkg.isEmpty()) return ""
        val entry = synchronized(lock) { entries[pkg] } ?: return ""
        if (entry.tips.isEmpty() && entry.pitfalls.isEmpty()) return ""
        val label = entry.appName.ifBlank { pkg }
        return buildString {
            append("[🧠 本机实战记忆 · $label（已成功 ${entry.successCount} 次）]\n")
            entry.tips.take(4).forEach { append("- ✓ ").append(it).append('\n') }
            entry.pitfalls.take(3).forEach { append("- ⚠ 避坑：").append(it).append('\n') }
        }.trim()
    }

    fun size(): Int = synchronized(lock) { entries.size }

    private fun loadFromDisk() {
        val file = storageFile ?: return
        if (!file.isFile) return
        runCatching {
            val blob = json.decodeFromString<StoreBlob>(file.readText(Charsets.UTF_8))
            synchronized(lock) {
                entries.clear()
                blob.entries.take(MAX_APPS).forEach { e ->
                    if (e.packageName.isNotBlank()) entries[e.packageName.lowercase()] = e
                }
            }
        }
    }

    private fun persistToDiskLocked() {
        val file = storageFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(json.encodeToString(StoreBlob(entries.values.toList())), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    companion object {
        private const val MAX_APPS = 160
        private const val MAX_TIPS_PER_APP = 6
        private const val MAX_PITFALLS_PER_APP = 4
    }
}
