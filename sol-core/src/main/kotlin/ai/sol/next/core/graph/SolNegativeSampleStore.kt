/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.graph

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Persistent Local Negative Sample Store & Dead-Tap Blacklist (`同一坑只踩一次`).
 *
 * Keyed by 3D foldable-isolated context `(pkg, activity, screenBucket)` where
 * `screenBucket = "w<widthBucket>_<foldState>_d<displayId>"`.
 *
 * Records:
 * 1. **Dead-Tap Coordinate Blacklist**: coordinates producing >= 2 consecutive zero-dHash-delta taps
 *    are blacklisted (`x±24, y±24`) so neither cache nor LLM retries repeat blind dead clicks.
 * 2. **Failed Action Method Memory**: remembers which write/submit/click tier failed on a given
 *    `(pkg, activity, screenBucket, actionKind, targetKey)` so subsequent runs skip broken tiers
 *    immediately (< 0.1ms) instead of wasting escalation budgets!
 * 3. **Assertion Telemetry History**: rolling log of verified/failed formal post-action contracts.
 */
class SolNegativeSampleStore(
    private val backingFile: File? = null,
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
) {
    @Serializable
    data class BlacklistedCoordinate(
        val pkg: String,
        val activity: String = "",
        val screenBucket: String = "default",
        val xNorm: Int,
        val yNorm: Int,
        val hits: Int = 1,
        val blacklisted: Boolean = false,
        val reason: String = "dhash_zero_delta",
        val updatedAtMs: Long = 0L,
    )

    @Serializable
    data class MethodFailureRecord(
        val pkg: String,
        val activity: String = "",
        val screenBucket: String = "default",
        val actionKind: String, // TYPE | SEND_CLICK | TAP | CLICK_TEXT
        val methodTag: String,  // ACTION_SET_TEXT | SOL_IME | CLIPBOARD_PASTE | IME_SEND | KEY_ENTER | VISUAL_TAP
        val targetKey: String = "",
        val failCount: Int = 1,
        val lastReason: String = "",
        val updatedAtMs: Long = 0L,
        val cooldownUntilMs: Long = 0L,
    )

    @Serializable
    data class AssertionRecord(
        val tsMs: Long,
        val pkg: String,
        val activity: String,
        val screenBucket: String,
        val actionKind: String,
        val methodTag: String,
        val verified: Boolean,
        val elapsedMs: Long,
        val detail: String = "",
    )

    @Serializable
    private data class Snapshot(
        val version: Int = 1,
        val deadCoords: List<BlacklistedCoordinate> = emptyList(),
        val methodFailures: List<MethodFailureRecord> = emptyList(),
        val recentAssertions: List<AssertionRecord> = emptyList(),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val lock = Any()
    private val deadCoordsByContext = ConcurrentHashMap<String, MutableList<BlacklistedCoordinate>>()
    private val methodFailures = ConcurrentHashMap<String, MethodFailureRecord>()
    private val recentAssertions = ArrayDeque<AssertionRecord>(MAX_ASSERTION_HISTORY)

    init {
        loadFromDisk()
    }

    private fun contextKey(pkg: String, activity: String, screenBucket: String): String {
        val p = pkg.trim().lowercase().ifEmpty { "unknown" }
        val a = activity.trim().lowercase().substringAfterLast('.').ifEmpty { "*" }
        val b = screenBucket.trim().ifEmpty { "default" }
        return "$p::$a::$b"
    }

    private fun methodKey(
        pkg: String,
        activity: String,
        screenBucket: String,
        actionKind: String,
        methodTag: String,
        targetKey: String,
    ): String {
        val ctx = contextKey(pkg, activity, screenBucket)
        val ak = actionKind.trim().uppercase()
        val mt = methodTag.trim().uppercase()
        val tk = targetKey.trim().lowercase().take(40).ifEmpty { "*" }
        return "$ctx::$ak::$mt::$tk"
    }

    /**
     * Records a zero-dHash-delta tap coordinate. Returns `true` once the zone `(x±24, y±24)`
     * enters active blacklist (`hits >= 2` or `forceBlacklist = true`).
     */
    fun recordDeadTap(
        pkg: String,
        activity: String,
        screenBucket: String,
        xNorm: Int,
        yNorm: Int,
        reason: String = "dhash_zero_delta",
        forceBlacklist: Boolean = false,
    ): Boolean {
        val p = pkg.trim().lowercase()
        if (p.isEmpty() || p == "unknown") return false
        val ctxKey = contextKey(p, activity, screenBucket)
        val x = xNorm.coerceIn(0, 999)
        val y = yNorm.coerceIn(0, 999)
        val now = nowMsProvider()
        val nowBlacklisted: Boolean
        synchronized(lock) {
            pruneExpiredLocked(now)
            val list = deadCoordsByContext.computeIfAbsent(ctxKey) { ArrayList(8) }
            val idx = list.indexOfFirst {
                abs(it.xNorm - x) <= DEAD_ZONE_RADIUS && abs(it.yNorm - y) <= DEAD_ZONE_RADIUS
            }
            if (idx >= 0) {
                val prev = list[idx]
                val nextHits = (prev.hits + 1).coerceAtMost(99)
                val blk = forceBlacklist || prev.blacklisted || nextHits >= BLACKLIST_HIT_THRESHOLD
                list[idx] = prev.copy(
                    hits = nextHits,
                    blacklisted = blk,
                    reason = reason.take(64),
                    updatedAtMs = now,
                )
                nowBlacklisted = blk
            } else {
                if (list.size >= MAX_DEAD_ZONES_PER_CONTEXT) {
                    val oldestIdx = list.indices.minByOrNull { list[it].updatedAtMs } ?: 0
                    list.removeAt(oldestIdx)
                }
                val blk = forceBlacklist
                list.add(
                    BlacklistedCoordinate(
                        pkg = p,
                        activity = activity.trim().substringAfterLast('.'),
                        screenBucket = screenBucket.trim().ifEmpty { "default" },
                        xNorm = x,
                        yNorm = y,
                        hits = if (forceBlacklist) 2 else 1,
                        blacklisted = blk,
                        reason = reason.take(64),
                        updatedAtMs = now,
                    ),
                )
                nowBlacklisted = blk
            }
            trimDeadCoordsLocked()
            persistAtomicallyLocked()
        }
        return nowBlacklisted
    }

    /** Removes any blacklisted dead-zone covering `(xNorm, yNorm)` once a real tap succeeds there. */
    fun clearDeadTap(
        pkg: String,
        activity: String,
        screenBucket: String,
        xNorm: Int,
        yNorm: Int,
    ): Boolean {
        val p = pkg.trim().lowercase()
        if (p.isEmpty() || p == "unknown") return false
        val keysToCheck = listOfNotNull(
            contextKey(p, activity, screenBucket),
            if (activity.isNotBlank()) contextKey(p, "", screenBucket) else null,
        ).distinct()
        var removed = false
        synchronized(lock) {
            for (k in keysToCheck) {
                val list = deadCoordsByContext[k] ?: continue
                if (list.removeAll { abs(it.xNorm - xNorm) <= DEAD_ZONE_RADIUS && abs(it.yNorm - yNorm) <= DEAD_ZONE_RADIUS }) {
                    removed = true
                }
                if (list.isEmpty()) deadCoordsByContext.remove(k)
            }
            if (removed) persistAtomicallyLocked()
        }
        return removed
    }

    /** Clears all negative samples (dead zones + method failures) for [pkg], e.g. after app upgrade. */
    fun invalidatePackage(pkg: String): Int {
        val p = pkg.trim().lowercase()
        if (p.isEmpty() || p == "unknown") return 0
        val prefix = "$p::"
        var removed = 0
        synchronized(lock) {
            val deadKeys = deadCoordsByContext.keys.filter { it.startsWith(prefix) }
            for (k in deadKeys) {
                removed += deadCoordsByContext.remove(k)?.size ?: 0
            }
            val methodKeys = methodFailures.keys.filter { it.startsWith(prefix) }
            for (k in methodKeys) {
                if (methodFailures.remove(k) != null) removed++
            }
            if (removed > 0) persistAtomicallyLocked()
        }
        return removed
    }

    /** Returns `true` if `(xNorm, yNorm)` sits inside an active blacklisted dead zone. */
    fun isTapBlacklisted(
        pkg: String,
        activity: String,
        screenBucket: String,
        xNorm: Int,
        yNorm: Int,
    ): Boolean {
        val p = pkg.trim().lowercase()
        if (p.isEmpty() || p == "unknown") return false
        val now = nowMsProvider()
        val keysToCheck = listOfNotNull(
            contextKey(p, activity, screenBucket),
            if (activity.isNotBlank()) contextKey(p, "", screenBucket) else null,
        ).distinct()
        synchronized(lock) {
            for (k in keysToCheck) {
                val list = deadCoordsByContext[k] ?: continue
                list.removeAll { now - it.updatedAtMs > BLACKLIST_TTL_MS }
                if (list.isEmpty()) {
                    deadCoordsByContext.remove(k)
                    continue
                }
                if (list.any {
                        it.blacklisted &&
                            abs(it.xNorm - xNorm) <= DEAD_ZONE_RADIUS &&
                            abs(it.yNorm - yNorm) <= DEAD_ZONE_RADIUS
                    }
                ) {
                    return true
                }
            }
            return false
        }
    }

    /** Records that [methodTag] failed its post-action contract on this target so future runs bypass it. */
    fun recordMethodFailure(
        pkg: String,
        activity: String,
        screenBucket: String,
        actionKind: String,
        methodTag: String,
        targetKey: String = "",
        reason: String = "",
    ) {
        val p = pkg.trim().lowercase()
        if (p.isEmpty() || p == "unknown") return
        val now = nowMsProvider()
        val k = methodKey(p, activity, screenBucket, actionKind, methodTag, targetKey)
        synchronized(lock) {
            pruneExpiredLocked(now)
            val prev = methodFailures[k]
            val nextFailCount = if (prev == null) 1 else (prev.failCount + 1).coerceAtMost(99)
            // Exponential cooldown: 1st transient miss = 30s probe (prevents 6h ban on 1-off animation glitch!),
            // 2nd = 2m, 3rd = 4m, 4th = 8m ... capped at METHOD_SKIP_TTL_MS (6h).
            val cooldownMs = if (nextFailCount == 1) {
                FIRST_MISS_COOLDOWN_MS
            } else {
                (60_000L shl (nextFailCount - 1).coerceAtMost(9)).coerceAtMost(METHOD_SKIP_TTL_MS)
            }
            methodFailures[k] = if (prev == null) {
                MethodFailureRecord(
                    pkg = p,
                    activity = activity.trim().substringAfterLast('.'),
                    screenBucket = screenBucket.trim().ifEmpty { "default" },
                    actionKind = actionKind.trim().uppercase(),
                    methodTag = methodTag.trim().uppercase(),
                    targetKey = targetKey.trim().lowercase().take(40),
                    failCount = nextFailCount,
                    lastReason = reason.take(80),
                    updatedAtMs = now,
                    cooldownUntilMs = now + cooldownMs,
                )
            } else {
                prev.copy(
                    failCount = nextFailCount,
                    lastReason = reason.take(80),
                    updatedAtMs = now,
                    cooldownUntilMs = now + cooldownMs,
                )
            }
            trimMethodFailuresLocked()
            persistAtomicallyLocked()
        }
    }

    /** Clears a previously recorded method failure once that method succeeds cleanly. */
    fun recordMethodSuccess(
        pkg: String,
        activity: String,
        screenBucket: String,
        actionKind: String,
        methodTag: String,
        targetKey: String = "",
    ) {
        val k = methodKey(pkg, activity, screenBucket, actionKind, methodTag, targetKey)
        synchronized(lock) {
            if (methodFailures.remove(k) != null) {
                persistAtomicallyLocked()
            }
        }
    }

    /**
     * Returns `true` if [methodTag] has already failed on this `(pkg, activity, screenBucket, targetKey)`
     * within the negative-memory TTL — ensuring we never step into the same trap twice!
     */
    fun shouldSkipMethod(
        pkg: String,
        activity: String,
        screenBucket: String,
        actionKind: String,
        methodTag: String,
        targetKey: String = "",
    ): Boolean {
        val p = pkg.trim().lowercase()
        if (p.isEmpty() || p == "unknown") return false
        val now = nowMsProvider()
        val k = methodKey(p, activity, screenBucket, actionKind, methodTag, targetKey)
        synchronized(lock) {
            val rec = methodFailures[k] ?: return false
            if (now - rec.updatedAtMs > METHOD_SKIP_TTL_MS) {
                methodFailures.remove(k)
                return false
            }
            val effectiveUntil = if (rec.cooldownUntilMs > 0L) rec.cooldownUntilMs else (rec.updatedAtMs + METHOD_SKIP_TTL_MS)
            return rec.failCount >= 1 && now < effectiveUntil
        }
    }

    /** Records an assertion verification pass/fail into the rolling audit trail. */
    fun recordAssertion(
        pkg: String,
        activity: String,
        screenBucket: String,
        actionKind: String,
        methodTag: String,
        verified: Boolean,
        elapsedMs: Long,
        detail: String = "",
    ) {
        synchronized(lock) {
            if (recentAssertions.size >= MAX_ASSERTION_HISTORY) {
                recentAssertions.removeFirst()
            }
            recentAssertions.addLast(
                AssertionRecord(
                    tsMs = nowMsProvider(),
                    pkg = pkg.trim().lowercase(),
                    activity = activity.trim().substringAfterLast('.'),
                    screenBucket = screenBucket.trim().ifEmpty { "default" },
                    actionKind = actionKind.trim().uppercase(),
                    methodTag = methodTag.trim().uppercase(),
                    verified = verified,
                    elapsedMs = elapsedMs.coerceAtLeast(0L),
                    detail = detail.take(100),
                ),
            )
            persistAtomicallyLocked()
        }
    }

    /** Actively sweeps expired dead zones and method failures and returns count of pruned records. */
    fun pruneExpired(): Int = synchronized(lock) {
        val pruned = pruneExpiredLocked(nowMsProvider())
        if (pruned > 0) persistAtomicallyLocked()
        pruned
    }

    fun blacklistedCoordinateCount(): Int = synchronized(lock) {
        pruneExpiredLocked(nowMsProvider())
        deadCoordsByContext.values.sumOf { list -> list.count { it.blacklisted } }
    }

    fun methodFailureCount(): Int = synchronized(lock) {
        pruneExpiredLocked(nowMsProvider())
        methodFailures.size
    }

    fun recentAssertions(limit: Int = 20): List<AssertionRecord> = synchronized(lock) {
        recentAssertions.takeLast(limit.coerceAtLeast(1))
    }

    fun summaryLine(): String = synchronized(lock) {
        pruneExpiredLocked(nowMsProvider())
        val blk = deadCoordsByContext.values.sumOf { list -> list.count { it.blacklisted } }
        val fails = methodFailures.size
        val passed = recentAssertions.count { it.verified }
        val total = recentAssertions.size
        "负样本库: 黑名单盲点=$blk · 已规避失效方式=$fails · 契约通过=$passed/$total"
    }

    private fun pruneExpiredLocked(now: Long): Int {
        var pruned = 0
        val emptyDeadKeys = mutableListOf<String>()
        for ((k, list) in deadCoordsByContext.entries) {
            val before = list.size
            list.removeAll { now - it.updatedAtMs > BLACKLIST_TTL_MS }
            pruned += before - list.size
            if (list.isEmpty()) emptyDeadKeys += k
        }
        emptyDeadKeys.forEach { deadCoordsByContext.remove(it) }

        val expiredMethods = methodFailures.entries
            .filter { now - it.value.updatedAtMs > METHOD_SKIP_TTL_MS }
            .map { it.key }
        for (k in expiredMethods) {
            if (methodFailures.remove(k) != null) pruned++
        }
        return pruned
    }

    private fun trimDeadCoordsLocked() {
        var total = deadCoordsByContext.values.sumOf { it.size }
        if (total <= MAX_TOTAL_DEAD_ZONES) return
        // Evict globally oldest dead-zone records first across all contexts
        val flat = ArrayList<Pair<String, BlacklistedCoordinate>>(total)
        for ((k, list) in deadCoordsByContext.entries) {
            for (c in list) flat += k to c
        }
        flat.sortBy { it.second.updatedAtMs }
        val toRemove = total - MAX_TOTAL_DEAD_ZONES
        for (i in 0 until toRemove) {
            val (k, victim) = flat[i]
            val list = deadCoordsByContext[k] ?: continue
            list.remove(victim)
            if (list.isEmpty()) deadCoordsByContext.remove(k)
        }
    }

    private fun trimMethodFailuresLocked() {
        if (methodFailures.size <= MAX_METHOD_FAILURES) return
        val victims = methodFailures.entries
            .sortedBy { it.value.updatedAtMs }
            .take(methodFailures.size - MAX_METHOD_FAILURES)
        victims.forEach { methodFailures.remove(it.key) }
    }

    private fun loadFromDisk() {
        val file = backingFile ?: return
        val candidates = listOf(
            file,
            File(file.parentFile, "${file.name}.bak"),
            File(file.parentFile, "${file.name}.tmp"),
        )
        var snap: Snapshot? = null
        for (cand in candidates) {
            if (!cand.isFile) continue
            snap = runCatching { json.decodeFromString<Snapshot>(cand.readText(Charsets.UTF_8)) }.getOrNull()
            if (snap != null) break
        }
        if (snap == null) return
        val now = nowMsProvider()
        synchronized(lock) {
            for (c in snap.deadCoords) {
                if (now - c.updatedAtMs <= BLACKLIST_TTL_MS) {
                    val k = contextKey(c.pkg, c.activity, c.screenBucket)
                    val list = deadCoordsByContext.computeIfAbsent(k) { ArrayList() }
                    if (list.size < MAX_DEAD_ZONES_PER_CONTEXT) list.add(c)
                }
            }
            trimDeadCoordsLocked()
            for (m in snap.methodFailures) {
                if (now - m.updatedAtMs <= METHOD_SKIP_TTL_MS) {
                    val k = methodKey(m.pkg, m.activity, m.screenBucket, m.actionKind, m.methodTag, m.targetKey)
                    methodFailures[k] = m
                }
            }
            trimMethodFailuresLocked()
            snap.recentAssertions.takeLast(MAX_ASSERTION_HISTORY).forEach { recentAssertions.addLast(it) }
        }
    }

    private fun persistAtomicallyLocked() {
        val file = backingFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val allDead = deadCoordsByContext.values.flatten()
                .sortedByDescending { it.updatedAtMs }
                .take(MAX_TOTAL_DEAD_ZONES)
            val snap = Snapshot(
                version = 1,
                deadCoords = allDead,
                methodFailures = methodFailures.values
                    .sortedByDescending { it.updatedAtMs }
                    .take(MAX_METHOD_FAILURES),
                recentAssertions = recentAssertions.toList(),
            )
            val payload = json.encodeToString(snap).toByteArray(Charsets.UTF_8)
            val tmp = File(file.parentFile, "${file.name}.tmp")
            val bak = File(file.parentFile, "${file.name}.bak")
            FileOutputStream(tmp).use { fos ->
                fos.write(payload)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (file.isFile && file.length() > 2L) {
                runCatching {
                    Files.copy(file.toPath(), bak.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
            val moved = runCatching {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                true
            }.getOrElse {
                runCatching {
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    true
                }.getOrDefault(false)
            }
            if (!moved && !tmp.renameTo(file)) {
                file.writeBytes(payload)
                tmp.delete()
            }
        }
    }

    companion object {
        const val DEAD_ZONE_RADIUS = 24
        const val BLACKLIST_HIT_THRESHOLD = 2
        const val FIRST_MISS_COOLDOWN_MS = 30_000L // 30s initial cooldown -> 2m -> 4m -> ... -> 6h backoff
        const val BLACKLIST_TTL_MS = 24L * 60L * 60L * 1000L // 24h persistent immunity
        const val METHOD_SKIP_TTL_MS = 6L * 60L * 60L * 1000L // 6h skip broken write/submit tier
        const val MAX_DEAD_ZONES_PER_CONTEXT = 24
        const val MAX_TOTAL_DEAD_ZONES = 240
        const val MAX_METHOD_FAILURES = 200
        const val MAX_ASSERTION_HISTORY = 200
    }
}
