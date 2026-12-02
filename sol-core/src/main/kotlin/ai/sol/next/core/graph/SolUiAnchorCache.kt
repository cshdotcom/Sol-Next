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
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Foldable-Aware Self-Healing UI Coordinate Anchor Cache + Negative Dead-Tap Immunity Mask (`< 1ms`).
 *
 * Key guarantees:
 * 1. **Foldable Screen-Bucket Isolation**: anchors are keyed by `(pkg, screenBucket, queryNorm)`
 *    where `screenBucket = "w${w/120}x${h/120}_${orient}_${foldState}_d$displayId"` — inner/outer
 *    screen fold switches and orientation flips NEVER collide or produce drifted clicks!
 * 2. **Strict Accuracy & Version Discipline**: only returns an anchor after `hitCount >= 2 && failCount == 0`,
 *    rejects stale anchors when `appVersion` or `layoutSignature` changes across major UI updates,
 *    and evicts immediately on the first zero-delta failure.
 * 3. **Negative Coordinate Immunity Mask**: after 2 zero-delta taps near `(xNorm, yNorm)`, masks that
 *    `(x±24, y±24)` zone for 10 minutes; verified successes automatically heal overlapping masks.
 */
class SolUiAnchorCache(
    private val backingFile: File? = null,
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
) {
    @Serializable
    data class UiAnchor(
        val pkg: String,
        val screenBucket: String = "default",
        val queryNorm: String,
        val xNorm: Int,
        val yNorm: Int,
        val hitCount: Int = 1,
        val failCount: Int = 0,
        val lastVerifiedMs: Long = 0L,
        val appVersion: String = "",
        val layoutSignature: String = "",
        val activity: String = "",
        val totalAttempts: Int = 1,
    )

    data class DeadZoneMask(
        val xNorm: Int,
        val yNorm: Int,
        val hits: Int,
        val lastMs: Long,
    )

    @Serializable
    private data class Snapshot(
        val version: Int = 3,
        val appVersions: Map<String, String> = emptyMap(),
        val anchors: List<UiAnchor> = emptyList(),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val ioLock = Any()
    private val anchors = ConcurrentHashMap<String, UiAnchor>()
    private val deadZones = ConcurrentHashMap<String, MutableList<DeadZoneMask>>()
    private val knownAppVersions = ConcurrentHashMap<String, String>()

    init {
        loadFromDisk()
    }

    fun screenBucketOf(
        width: Int,
        height: Int,
        displayId: Int = 0,
        foldState: String = "UNKNOWN",
    ): String {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val wb = w / 120
        val hb = h / 120
        val orient = if (w > h) "L" else "P"
        val fs = foldState.trim().uppercase().ifEmpty { "UNKNOWN" }
        return "w${wb}x${hb}_${orient}_${fs}_d$displayId"
    }

    /**
     * Checks whether [pkg] has been updated to a new [appVersion]. Whenever the version changes,
     * all cached anchors & dead-zones for [pkg] are immediately invalidated so stale coordinates
     * from an older UI release are NEVER trusted.
     */
    fun verifyAppVersion(pkg: String, appVersion: String): Boolean {
        val p = pkg.trim().lowercase()
        val v = appVersion.trim()
        if (p.isEmpty() || p == "unknown" || v.isEmpty()) return false
        val prev = knownAppVersions.put(p, v)
        if (prev != null && prev != v) {
            invalidatePackage(p)
            return true
        }
        return false
    }

    /** Looks up a proven high-confidence anchor (`< 0.1ms`), rejecting stale versions, layout shifts, low Wilson LCB, or dead-zone masks. */
    fun lookupTrusted(
        pkg: String,
        query: String,
        screenBucket: String = "default",
        appVersion: String = "",
        layoutSignature: String = "",
        activity: String = "",
    ): UiAnchor? {
        val cleanVer = appVersion.trim()
        if (cleanVer.isNotEmpty() && verifyAppVersion(pkg, cleanVer)) return null
        val key = buildKey(pkg, screenBucket, query, activity) ?: return null
        val fallbackKey = if (activity.isNotBlank()) buildKey(pkg, screenBucket, query, "") else null
        val entry = anchors[key]
            ?: fallbackKey?.let { anchors[it] }
            ?: return null
        val now = nowMsProvider()
        val effectiveAttempts = maxOf(entry.hitCount + entry.failCount, entry.totalAttempts)
        if (entry.failCount > 0 || entry.hitCount < MIN_TRUSTED_HITS) return null
        if (entry.hitCount >= 3 && wilsonLowerBound(entry.hitCount, effectiveAttempts) < MIN_WILSON_LCB) return null
        if (now - entry.lastVerifiedMs > MAX_AGE_MS) {
            anchors.remove(key)
            return null
        }
        if (cleanVer.isNotEmpty() && entry.appVersion.isNotEmpty() && entry.appVersion != cleanVer) {
            anchors.remove(key)
            return null
        }
        val cleanLayout = layoutSignature.trim()
        if (cleanLayout.isNotEmpty() && entry.layoutSignature.isNotEmpty() && entry.layoutSignature != cleanLayout) {
            return null
        }
        if (isDeadTapMasked(pkg, screenBucket, entry.xNorm, entry.yNorm)) return null
        return entry
    }

    /** Records a verified visual hit; EMA-smooths nearby coordinates or resets on layout/version shift. */
    fun recordSuccess(
        pkg: String,
        query: String,
        xNorm: Int,
        yNorm: Int,
        screenBucket: String = "default",
        appVersion: String = "",
        layoutSignature: String = "",
        activity: String = "",
    ) {
        val cleanVer = appVersion.trim()
        if (cleanVer.isNotEmpty()) verifyAppVersion(pkg, cleanVer)
        val key = buildKey(pkg, screenBucket, query, activity) ?: return
        val x = xNorm.coerceIn(0, 999)
        val y = yNorm.coerceIn(0, 999)
        val now = nowMsProvider()
        val pNorm = pkg.trim().lowercase()
        val bNorm = screenBucket.trim().ifEmpty { "default" }
        val actNorm = normalizeActivity(activity)
        val qNorm = normalizeCacheableQuery(query) ?: return
        val cleanLayout = layoutSignature.trim()

        anchors.compute(key) { _, old ->
            val majorDrift = old == null ||
                abs(old.xNorm - x) > DRIFT_RESET_THRESHOLD ||
                abs(old.yNorm - y) > DRIFT_RESET_THRESHOLD ||
                (cleanVer.isNotEmpty() && old.appVersion.isNotEmpty() && old.appVersion != cleanVer) ||
                (cleanLayout.isNotEmpty() && old.layoutSignature.isNotEmpty() && old.layoutSignature != cleanLayout)
            if (majorDrift) {
                UiAnchor(
                    pkg = pNorm,
                    screenBucket = bNorm,
                    queryNorm = qNorm,
                    xNorm = x,
                    yNorm = y,
                    hitCount = 1,
                    failCount = 0,
                    lastVerifiedMs = now,
                    appVersion = cleanVer,
                    layoutSignature = cleanLayout,
                    activity = actNorm,
                    totalAttempts = 1,
                )
            } else {
                val smoothX = (old.xNorm * 0.65 + x * 0.35).roundToInt().coerceIn(0, 999)
                val smoothY = (old.yNorm * 0.65 + y * 0.35).roundToInt().coerceIn(0, 999)
                old.copy(
                    xNorm = smoothX,
                    yNorm = smoothY,
                    hitCount = (old.hitCount + 1).coerceAtMost(99),
                    failCount = 0,
                    lastVerifiedMs = now,
                    appVersion = cleanVer.ifEmpty { old.appVersion },
                    layoutSignature = cleanLayout.ifEmpty { old.layoutSignature },
                    activity = actNorm.ifEmpty { old.activity },
                    totalAttempts = (maxOf(old.totalAttempts, old.hitCount + old.failCount) + 1).coerceAtMost(999),
                )
            }
        }
        // Self-heal any stale dead-tap mask covering this verified coordinate
        clearDeadTapNear(pNorm, bNorm, x, y)
        trimIfOversized()
        persistAtomically()
    }

    /** Immediately evicts a cached anchor when tapping it produces zero pixel delta. */
    fun recordFailure(
        pkg: String,
        query: String,
        screenBucket: String = "default",
        activity: String = "",
    ) {
        val key = buildKey(pkg, screenBucket, query, activity) ?: return
        var changed = anchors.remove(key) != null
        if (activity.isNotBlank()) {
            val fallbackKey = buildKey(pkg, screenBucket, query, "")
            if (fallbackKey != null && anchors.remove(fallbackKey) != null) changed = true
        }
        if (changed) persistAtomically()
    }

    /** Records a zero-delta tap coordinate; masks the `(x±24, y±24)` zone after 2 consecutive misses. */
    fun recordDeadTap(pkg: String, xNorm: Int, yNorm: Int, screenBucket: String = "default"): Boolean {
        val p = pkg.trim().lowercase()
        if (p.isEmpty() || p == "unknown") return false
        val bucketKey = "$p::${screenBucket.trim().ifEmpty { "default" }}"
        val x = xNorm.coerceIn(0, 999)
        val y = yNorm.coerceIn(0, 999)
        val now = nowMsProvider()
        if (deadZones.size >= MAX_DEAD_ZONE_BUCKETS && !deadZones.containsKey(bucketKey)) {
            pruneDeadZoneBuckets(now)
        }
        val list = deadZones.computeIfAbsent(bucketKey) { ArrayList(8) }
        synchronized(list) {
            list.removeAll { now - it.lastMs > DEAD_MASK_TTL_MS }
            val idx = list.indexOfFirst { abs(it.xNorm - x) <= DEAD_MASK_RADIUS && abs(it.yNorm - y) <= DEAD_MASK_RADIUS }
            return if (idx >= 0) {
                val cur = list[idx]
                val updated = cur.copy(hits = (cur.hits + 1).coerceAtMost(99), lastMs = now)
                list[idx] = updated
                updated.hits >= 2
            } else {
                if (list.size >= 16) list.removeAt(0)
                list.add(DeadZoneMask(x, y, hits = 1, lastMs = now))
                false
            }
        }
    }

    /** Returns `true` if `(xNorm, yNorm)` sits inside an active negative dead-tap mask for `(pkg, screenBucket)`. */
    fun isDeadTapMasked(pkg: String, screenBucket: String, xNorm: Int, yNorm: Int): Boolean {
        val p = pkg.trim().lowercase()
        val bucketKey = "$p::${screenBucket.trim().ifEmpty { "default" }}"
        val list = deadZones[bucketKey] ?: return false
        val now = nowMsProvider()
        synchronized(list) {
            list.removeAll { now - it.lastMs > DEAD_MASK_TTL_MS }
            if (list.isEmpty()) {
                deadZones.remove(bucketKey, list)
                return false
            }
            return list.any { it.hits >= 2 && abs(it.xNorm - xNorm) <= DEAD_MASK_RADIUS && abs(it.yNorm - yNorm) <= DEAD_MASK_RADIUS }
        }
    }

    fun invalidatePackage(pkg: String) {
        val pNorm = pkg.trim().lowercase()
        if (pNorm.isEmpty()) return
        val prefix = "$pNorm::"
        val keys = anchors.keys.filter { it.startsWith(prefix) }
        val dzKeys = deadZones.keys.filter { it.startsWith(prefix) }
        dzKeys.forEach { deadZones.remove(it) }
        if (keys.isNotEmpty()) {
            keys.forEach { anchors.remove(it) }
            persistAtomically()
        }
    }

    fun size(): Int = anchors.size

    private fun clearDeadTapNear(pkgLower: String, bucketNorm: String, xNorm: Int, yNorm: Int) {
        val bucketKey = "$pkgLower::$bucketNorm"
        val list = deadZones[bucketKey] ?: return
        synchronized(list) {
            list.removeAll { abs(it.xNorm - xNorm) <= DEAD_MASK_RADIUS && abs(it.yNorm - yNorm) <= DEAD_MASK_RADIUS }
            if (list.isEmpty()) deadZones.remove(bucketKey, list)
        }
    }

    private fun pruneDeadZoneBuckets(now: Long) {
        for ((k, list) in deadZones.entries) {
            synchronized(list) {
                list.removeAll { now - it.lastMs > DEAD_MASK_TTL_MS }
                if (list.isEmpty()) deadZones.remove(k, list)
            }
        }
        if (deadZones.size >= MAX_DEAD_ZONE_BUCKETS) {
            deadZones.keys.take(deadZones.size - MAX_DEAD_ZONE_BUCKETS + 16).forEach { deadZones.remove(it) }
        }
    }

    private fun normalizeActivity(raw: String): String =
        raw.trim().substringAfterLast('.').lowercase().take(48)

    private fun buildKey(pkg: String, screenBucket: String, query: String, activity: String = ""): String? {
        val p = pkg.trim().lowercase()
        if (p.isEmpty() || p == "unknown") return null
        val q = normalizeCacheableQuery(query) ?: return null
        val b = screenBucket.trim().ifEmpty { "default" }
        val act = normalizeActivity(activity)
        return if (act.isNotBlank()) "$p::$act::$b::$q" else "$p::$b::$q"
    }

    private fun normalizeCacheableQuery(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_QUERY_LEN) return null
        if (trimmed.startsWith("#") || trimmed.startsWith("[")) return null
        if (trimmed.all { it.isDigit() || it == '.' || it == ':' || it == '-' }) return null
        val norm = SolHybridPerceptionFusion.compactNormalize(trimmed)
        if (norm.length < 2 || norm.length > MAX_QUERY_LEN) return null
        return norm
    }

    private fun trimIfOversized() {
        if (anchors.size <= MAX_ENTRIES) return
        val evict = anchors.entries
            .sortedWith(compareBy<Map.Entry<String, UiAnchor>> { it.value.hitCount }.thenBy { it.value.lastVerifiedMs })
            .take(anchors.size - MAX_ENTRIES)
        for (e in evict) anchors.remove(e.key)
    }

    private fun loadFromDisk() {
        val file = backingFile ?: return
        synchronized(ioLock) {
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
            knownAppVersions.putAll(snap.appVersions)
            for (a in snap.anchors) {
                val expectedVer = knownAppVersions[a.pkg]
                val versionMismatch = !expectedVer.isNullOrEmpty() && a.appVersion.isNotEmpty() && a.appVersion != expectedVer
                if (!versionMismatch && a.failCount == 0 && now - a.lastVerifiedMs <= MAX_AGE_MS) {
                    val key = if (a.activity.isNotBlank()) {
                        "${a.pkg}::${a.activity}::${a.screenBucket}::${a.queryNorm}"
                    } else {
                        "${a.pkg}::${a.screenBucket}::${a.queryNorm}"
                    }
                    anchors[key] = a
                }
            }
        }
    }

    private fun persistAtomically() {
        val file = backingFile ?: return
        synchronized(ioLock) {
            runCatching {
                file.parentFile?.mkdirs()
                val snap = Snapshot(
                    appVersions = HashMap(knownAppVersions),
                    anchors = anchors.values.sortedByDescending { it.lastVerifiedMs }.take(MAX_ENTRIES),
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
    }

    companion object {
        const val MIN_TRUSTED_HITS = 2
        const val MIN_WILSON_LCB = 0.55
        const val MAX_ENTRIES = 320
        const val MAX_QUERY_LEN = 12
        const val DRIFT_RESET_THRESHOLD = 48
        const val DEAD_MASK_RADIUS = 24
        const val DEAD_MASK_TTL_MS = 10L * 60L * 1000L
        const val MAX_AGE_MS = 14L * 24L * 60L * 60L * 1000L
        private const val MAX_DEAD_ZONE_BUCKETS = 128

        /** Wilson score 95% lower confidence bound (z=1.96) for statistically rigorous anchor promotion. */
        fun wilsonLowerBound(successes: Int, total: Int, z: Double = 1.96): Double {
            if (total <= 0 || successes <= 0) return 0.0
            val n = total.toDouble()
            val p = successes.coerceAtMost(total).toDouble() / n
            val z2 = z * z
            val denom = 1.0 + z2 / n
            val center = p + z2 / (2.0 * n)
            val spread = z * sqrt((p * (1.0 - p) + z2 / (4.0 * n)) / n)
            return ((center - spread) / denom).coerceIn(0.0, 1.0)
        }
    }
}
