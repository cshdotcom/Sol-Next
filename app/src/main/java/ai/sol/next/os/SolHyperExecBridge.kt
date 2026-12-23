/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.os

import ai.sol.next.kernel.SolNativeKernel
import android.graphics.Bitmap
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * **Black Tech #1 — Kotlin <-> Rust Bare-Metal Hyper-Execution Bridge (`SolHyperExecBridge`)**
 *
 * Bridges Sol Next's Virtual Screen driver (`SolDualDisplayDriver`) to the `< 80 µs` Rust
 * `hyper_exec.rs` bare-metal perception, deterministic UI ranking, and causal verification
 * primitives compiled inside `libsol_kernel.so`, with an identical pure-Kotlin fallback when
 * running under host JVM unit tests.
 */
object SolHyperExecBridge {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    @Serializable
    data class TileDeltaReport(
        val classification: String = "STATIC",
        @SerialName("global_delta") val globalDelta: Float = 0f,
        @SerialName("max_tile_delta") val maxTileDelta: Float = 0f,
        @SerialName("changed_tiles") val changedTiles: Int = 0,
        @SerialName("dirty_box_norm") val dirtyBoxNorm: List<Int> = listOf(0, 0, 0, 0),
        @SerialName("outer_dim_ratio") val outerDimRatio: Float = 0f,
        @SerialName("scroll_dy_tiles") val scrollDyTiles: Int = 0,
        @SerialName("settled_ready") val settledReady: Boolean = true,
    ) {
        fun formatTagZh(): String = when (classification) {
            "POPUP_MODAL" -> {
                val box = if (dirtyBoxNorm.size == 4) dirtyBoxNorm.joinToString(",") else "0,0,999,999"
                " [⚠️ 弹窗拦截 dirty=[$box]]"
            }
            "LOADING_SHIMMER" -> " [⏳ 局部加载中]"
            "SCROLL_SHIFT" -> " [📜 列表滚动 dy=${scrollDyTiles}]"
            "FULL_TRANSITION" -> " [⚡ 页面跳转]"
            else -> ""
        }
    }

    @Serializable
    data class UiCandidate(
        val id: Int,
        val label: String,
        val desc: String = "",
        val role: String = "",
        val l: Int,
        val t: Int,
        val r: Int,
        val b: Int,
        val clickable: Boolean = false,
        val editable: Boolean = false,
        val enabled: Boolean = true,
    )

    @Serializable
    private data class UiRankSpecWire(
        val query: String,
        @SerialName("near_text") val nearText: String = "",
        @SerialName("region_hint") val regionHint: String = "",
        @SerialName("prefer_editable") val preferEditable: Boolean = false,
        val candidates: List<UiCandidate>,
    )

    @Serializable
    data class UiRankedHit(
        val id: Int,
        val score: Float,
        @SerialName("safe_x") val safeX: Int,
        @SerialName("safe_y") val safeY: Int,
        val reason: String = "",
    )

    @Serializable
    data class UiRankReport(
        @SerialName("best_id") val bestId: Int = -1,
        @SerialName("best_score") val bestScore: Float = 0f,
        val margin: Float = 0f,
        val deterministic: Boolean = false,
        val hits: List<UiRankedHit> = emptyList(),
    )

    @Serializable
    private data class CausalVerifySpecWire(
        val action: String,
        @SerialName("tile_delta") val tileDelta: TileDeltaReport,
        @SerialName("pre_tree_hash") val preTreeHash: Long,
        @SerialName("post_tree_hash") val postTreeHash: Long,
        @SerialName("pre_pkg") val prePkg: String = "",
        @SerialName("post_pkg") val postPkg: String = "",
        @SerialName("expected_pkg") val expectedPkg: String = "",
    )

    @Serializable
    data class CausalVerdict(
        val verdict: String = "CAUSAL_CONFIRMED",
        val confidence: Float = 0.85f,
        @SerialName("recommended_wait_ms") val recommendedWaitMs: Int = 60,
        @SerialName("next_hint") val nextHint: String = "",
    )

    /** Downsamples any ARGB_8888 bitmap into a compact 64×128 (8 KB) BT.601 luma plane. */
    fun extractDownscaledLuma(bmp: Bitmap, targetW: Int = 64, targetH: Int = 128): ByteArray {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0 || bmp.isRecycled) return ByteArray(0)
        val outW = targetW.coerceIn(16, w)
        val outH = targetH.coerceIn(16, h)
        val out = ByteArray(outW * outH)
        val rowBuf = IntArray(w)
        var dst = 0
        for (oy in 0 until outH) {
            val sy = ((oy * h) / outH).coerceIn(0, h - 1)
            bmp.getPixels(rowBuf, 0, w, 0, sy, w, 1)
            for (ox in 0 until outW) {
                val sx = ((ox * w) / outW).coerceIn(0, w - 1)
                val px = rowBuf[sx]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val yLuma = ((77 * r + 150 * g + 29 * b) ushr 8).coerceIn(0, 255)
                out[dst++] = yLuma.toByte()
            }
        }
        return out
    }

    /**
     * Runs 16×16 spatial dirty-tile diff & modal/shimmer/scroll classification in `< 80 µs`
     * via Rust `libsol_kernel.so` (with exact JVM parity fallback when JNI is absent).
     */
    fun analyzeLumaTileDelta(
        prevLuma: ByteArray,
        currLuma: ByteArray,
        width: Int,
        height: Int,
    ): TileDeltaReport {
        val nativeRaw = SolNativeKernel.hyperTileDeltaJson(prevLuma, currLuma, width, height)
        if (!nativeRaw.isNullOrBlank()) {
            runCatching { json.decodeFromString(TileDeltaReport.serializer(), nativeRaw) }
                .getOrNull()
                ?.let { return it }
        }
        return analyzeLumaTileDeltaJvmFallback(prevLuma, currLuma, width, height)
    }

    fun analyzeBitmapsTileDelta(before: Bitmap, after: Bitmap): TileDeltaReport {
        val bw = before.width
        val bh = before.height
        if (bw <= 0 || bh <= 0 || before.isRecycled || after.isRecycled) return TileDeltaReport()
        val w = min(64, min(bw, after.width)).coerceAtLeast(16)
        val h = min(128, min(bh, after.height)).coerceAtLeast(16)
        val prev = extractDownscaledLuma(before, w, h)
        val curr = extractDownscaledLuma(after, w, h)
        if (prev.size != w * h || curr.size != w * h) return TileDeltaReport()
        return analyzeLumaTileDelta(prev, curr, w, h)
    }

    /** Deterministic `< 25 µs` CJK/Latin UI candidate ranker (Rust JNI + JVM fallback). */
    fun rankUiTargets(
        query: String,
        candidates: List<UiCandidate>,
        nearText: String = "",
        regionHint: String = "",
        preferEditable: Boolean = false,
    ): UiRankReport {
        if (query.isBlank() || candidates.isEmpty()) return UiRankReport()
        val specJson = json.encodeToString(
            UiRankSpecWire(
                query = query,
                nearText = nearText,
                regionHint = regionHint,
                preferEditable = preferEditable,
                candidates = candidates,
            ),
        )
        val nativeRaw = SolNativeKernel.hyperRankUiJson(specJson)
        if (!nativeRaw.isNullOrBlank()) {
            runCatching { json.decodeFromString(UiRankReport.serializer(), nativeRaw) }
                .getOrNull()
                ?.let { return it }
        }
        return rankUiTargetsJvmFallback(query, candidates, nearText, regionHint, preferEditable)
    }

    /** Zero-LLM `< 15 µs` causal outcome verifier (Rust JNI + JVM fallback). */
    fun verifyActionCausality(
        action: String,
        tileDelta: TileDeltaReport,
        preTreeHash: Long,
        postTreeHash: Long,
        prePkg: String = "",
        postPkg: String = "",
        expectedPkg: String = "",
    ): CausalVerdict {
        val specJson = json.encodeToString(
            CausalVerifySpecWire(
                action = action,
                tileDelta = tileDelta,
                preTreeHash = preTreeHash,
                postTreeHash = postTreeHash,
                prePkg = prePkg,
                postPkg = postPkg,
                expectedPkg = expectedPkg,
            ),
        )
        val nativeRaw = SolNativeKernel.hyperVerifyCausalJson(specJson)
        if (!nativeRaw.isNullOrBlank()) {
            runCatching { json.decodeFromString(CausalVerdict.serializer(), nativeRaw) }
                .getOrNull()
                ?.let { return it }
        }
        return verifyActionCausalityJvmFallback(
            action = action,
            tileDelta = tileDelta,
            preTreeHash = preTreeHash,
            postTreeHash = postTreeHash,
            prePkg = prePkg,
            postPkg = postPkg,
            expectedPkg = expectedPkg,
        )
    }

    private fun analyzeLumaTileDeltaJvmFallback(
        prev: ByteArray,
        curr: ByteArray,
        width: Int,
        height: Int,
    ): TileDeltaReport {
        val grid = 16
        val expected = width * height
        if (width < grid || height < grid || prev.size < expected || curr.size < expected) {
            return TileDeltaReport()
        }
        val tileW = width / grid
        val tileH = height / grid
        val tileMad = FloatArray(grid * grid)
        val prevMeans = FloatArray(grid * grid)
        val currMeans = FloatArray(grid * grid)
        var globalSum = 0L
        var globalCnt = 0L
        var maxTile = 0f

        for (gy in 0 until grid) {
            val y0 = gy * tileH
            val y1 = if (gy + 1 == grid) height else y0 + tileH
            for (gx in 0 until grid) {
                val x0 = gx * tileW
                val x1 = if (gx + 1 == grid) width else x0 + tileW
                var diffAcc = 0L
                var pAcc = 0L
                var cAcc = 0L
                var cnt = 0L
                var y = y0
                while (y < y1) {
                    val row = y * width
                    var x = x0
                    while (x < x1) {
                        val p = prev[row + x].toInt() and 0xFF
                        val c = curr[row + x].toInt() and 0xFF
                        diffAcc += abs(p - c)
                        pAcc += p
                        cAcc += c
                        cnt++
                        x += 2
                    }
                    y += 2
                }
                val safeCnt = max(cnt, 1L)
                val mad = diffAcc.toFloat() / (safeCnt * 255f)
                val idx = gy * grid + gx
                tileMad[idx] = mad
                prevMeans[idx] = pAcc.toFloat() / (safeCnt * 255f)
                currMeans[idx] = cAcc.toFloat() / (safeCnt * 255f)
                if (mad > maxTile) maxTile = mad
                globalSum += diffAcc
                globalCnt += cnt
            }
        }
        val globalDelta = globalSum.toFloat() / (max(globalCnt, 1L) * 255f)
        var changed = 0
        var minGx = grid
        var maxGx = 0
        var minGy = grid
        var maxGy = 0
        var outerDim = 0
        var outerTotal = 0
        var centerChanged = 0
        for (gy in 0 until grid) {
            for (gx in 0 until grid) {
                val idx = gy * grid + gx
                val isOuter = gx <= 1 || gx >= grid - 2 || gy <= 1 || gy >= grid - 2
                val isCenter = gx in 4..11 && gy in 4..11
                if (isOuter) {
                    outerTotal++
                    if (prevMeans[idx] - currMeans[idx] >= 0.075f) outerDim++
                }
                if (tileMad[idx] >= 0.035f) {
                    changed++
                    if (isCenter) centerChanged++
                    minGx = min(minGx, gx)
                    maxGx = max(maxGx, gx)
                    minGy = min(minGy, gy)
                    maxGy = max(maxGy, gy)
                }
            }
        }
        val outerDimRatio = outerDim.toFloat() / max(outerTotal, 1)
        val prevRow = FloatArray(grid)
        val currRow = FloatArray(grid)
        for (gy in 0 until grid) {
            var ps = 0f
            var cs = 0f
            for (gx in 1 until grid - 1) {
                ps += prevMeans[gy * grid + gx]
                cs += currMeans[gy * grid + gx]
            }
            prevRow[gy] = ps / (grid - 2)
            currRow[gy] = cs / (grid - 2)
        }
        var bestShift = 0
        var bestErr = Float.MAX_VALUE
        var zeroErr = 0f
        for (shift in -4..4) {
            var err = 0f
            var pairs = 0
            for (gy in 2 until grid - 2) {
                val ny = gy + shift
                if (ny in 2 until grid - 2) {
                    err += abs(prevRow[gy] - currRow[ny])
                    pairs++
                }
            }
            val avg = err / max(pairs, 1)
            if (shift == 0) zeroErr = avg
            if (avg < bestErr) {
                bestErr = avg
                bestShift = shift
            }
        }
        val scrollDy = if (bestShift != 0 && zeroErr > 0.025f && bestErr < zeroErr * 0.55f) bestShift else 0
        val dirtyBox = if (changed == 0) {
            listOf(0, 0, 0, 0)
        } else {
            listOf(
                ((minGx * 1000) / grid).coerceAtMost(999),
                ((minGy * 1000) / grid).coerceAtMost(999),
                (((maxGx + 1) * 1000) / grid - 1).coerceIn(0, 999),
                (((maxGy + 1) * 1000) / grid - 1).coerceIn(0, 999),
            )
        }
        val cls = when {
            changed == 0 || globalDelta < 0.005f -> "STATIC"
            outerDimRatio >= 0.42f && centerChanged >= 4 -> "POPUP_MODAL"
            scrollDy != 0 && changed >= 40 -> "SCROLL_SHIFT"
            changed <= 12 && centerChanged >= (changed - 2).coerceAtLeast(0) && globalDelta < 0.04f -> "LOADING_SHIMMER"
            changed >= 120 || globalDelta >= 0.14f -> "FULL_TRANSITION"
            else -> "LOCAL_UPDATE"
        }
        return TileDeltaReport(
            classification = cls,
            globalDelta = globalDelta,
            maxTileDelta = maxTile,
            changedTiles = changed,
            dirtyBoxNorm = dirtyBox,
            outerDimRatio = outerDimRatio,
            scrollDyTiles = scrollDy,
            settledReady = cls != "LOADING_SHIMMER",
        )
    }

    private fun normalizeText(raw: String): String = buildString {
        for (c in raw) {
            if (!c.isWhitespace() && c !in "·|：:,，。!！?？") append(c.lowercaseChar())
        }
    }

    private fun bigrams(s: String): Set<String> {
        if (s.length < 2) return if (s.isEmpty()) emptySet() else setOf(s)
        val out = HashSet<String>(s.length)
        for (i in 0 until s.length - 1) out += s.substring(i, i + 2)
        return out
    }

    private fun textSim(q: String, cand: String): Float {
        if (q.isEmpty() || cand.isEmpty()) return 0f
        if (q == cand) return 1f
        if (cand.contains(q)) return 0.78f + 0.20f * (q.length.toFloat() / cand.length.coerceAtLeast(1))
        if (q.contains(cand)) return 0.65f + 0.22f * (cand.length.toFloat() / q.length.coerceAtLeast(1))
        val a = bigrams(q)
        val b = bigrams(cand)
        val inter = a.count { it in b }.toFloat()
        return (2f * inter / max(a.size + b.size, 1)).coerceIn(0f, 0.95f)
    }

    private val AD_TRAPS = listOf("广告", "推广", "赞助", "领红包", "立即下载", "打开app", "买一送一", "sponsored")

    private fun rankUiTargetsJvmFallback(
        query: String,
        candidates: List<UiCandidate>,
        nearText: String,
        regionHint: String,
        preferEditable: Boolean,
    ): UiRankReport {
        val q = normalizeText(query)
        val nearQ = normalizeText(nearText)
        if (q.isEmpty() || candidates.isEmpty()) return UiRankReport()
        val anchor = if (nearQ.isNotEmpty()) {
            candidates.mapNotNull { c ->
                val sim = textSim(nearQ, normalizeText(c.label + c.desc))
                if (sim >= 0.55f) Triple(sim, (c.l + c.r) * 0.5f, (c.t + c.b) * 0.5f) else null
            }.maxByOrNull { it.first }?.let { it.second to it.third }
        } else null

        val scored = mutableListOf<UiRankedHit>()
        for (c in candidates) {
            val lbl = normalizeText(c.label)
            val dsc = normalizeText(c.desc)
            var score = max(textSim(q, lbl), textSim(q, dsc) * 0.92f)
            val notes = mutableListOf<String>()
            if (score < 0.15f && !preferEditable) continue
            if (c.enabled) score += 0.05f else { score -= 0.25f; notes += "disabled" }
            if (c.clickable) { score += 0.07f; notes += "clickable" }
            if (preferEditable && c.editable) { score += 0.28f; notes += "editable" }
            if (c.role.contains("button", true) || c.role.contains("tab", true)) score += 0.04f
            if (AD_TRAPS.any { (lbl.contains(it) || dsc.contains(it)) && !q.contains(it) }) {
                score -= 0.45f
                notes += "ad_trap_penalized"
            }
            val cx = (c.l + c.r) * 0.5f
            val cy = (c.t + c.b) * 0.5f
            when (regionHint.trim().lowercase()) {
                "top" -> if (cy <= 330f) { score += 0.09f; notes += "top_region" }
                "bottom" -> if (cy >= 680f) { score += 0.09f; notes += "bottom_region" }
                "center" -> if (cy in 260f..740f) { score += 0.06f; notes += "center_region" }
            }
            if (anchor != null) {
                val dy = abs(cy - anchor.second)
                val dx = abs(cx - anchor.first)
                val dist = sqrt(dx * dx + dy * dy)
                when {
                    dy <= 95f -> {
                        score += 0.22f * (1f - dy / 95f).coerceIn(0f, 1f)
                        notes += "same_row_anchor"
                    }
                    dist <= 260f -> {
                        score += 0.10f * (1f - dist / 260f).coerceIn(0f, 1f)
                        notes += "near_anchor"
                    }
                    else -> score -= 0.08f
                }
            }
            val safeL = c.l.coerceIn(14, 985)
            val safeR = c.r.coerceIn(safeL, 985)
            val safeT = c.t.coerceIn(14, 985)
            val safeB = c.b.coerceIn(safeT, 985)
            scored += UiRankedHit(
                id = c.id,
                score = score.coerceIn(0f, 1.5f),
                safeX = (safeL + safeR) / 2,
                safeY = (safeT + safeB) / 2,
                reason = notes.joinToString(","),
            )
        }
        scored.sortByDescending { it.score }
        val top = scored.take(5)
        val first = top.firstOrNull() ?: return UiRankReport()
        val margin = (first.score - (top.getOrNull(1)?.score ?: 0f)).coerceAtLeast(0f)
        return UiRankReport(
            bestId = first.id,
            bestScore = first.score,
            margin = margin,
            deterministic = first.score >= 0.85f && margin >= 0.14f,
            hits = top,
        )
    }

    private fun verifyActionCausalityJvmFallback(
        action: String,
        tileDelta: TileDeltaReport,
        preTreeHash: Long,
        postTreeHash: Long,
        prePkg: String,
        postPkg: String,
        expectedPkg: String,
    ): CausalVerdict {
        val treeChanged = preTreeHash != postTreeHash
        val pkgChanged = prePkg.isNotEmpty() && postPkg.isNotEmpty() && prePkg != postPkg
        val cls = tileDelta.classification
        if (expectedPkg.isNotEmpty() && postPkg.isNotEmpty() && postPkg != expectedPkg && pkgChanged) {
            return CausalVerdict("NAVIGATED_AWAY", 0.92f, 0, "foreground shifted to $postPkg instead of $expectedPkg")
        }
        if (cls == "POPUP_MODAL") {
            return CausalVerdict("POPUP_INTERCEPTED", (0.70f + tileDelta.outerDimRatio * 0.28f).coerceIn(0f, 0.99f), 120, "modal/dialog dimmed outer screen")
        }
        if (cls == "LOADING_SHIMMER" && !treeChanged) {
            return CausalVerdict("LOADING_IN_PROGRESS", 0.86f, 320, "localized spinner/shimmer detected")
        }
        if (cls == "STATIC" && !treeChanged && !pkgChanged) {
            return CausalVerdict("DEAD_TAP_NO_EFFECT", 0.94f, 0, "zero visual and tree delta")
        }
        val conf = when {
            treeChanged && cls != "STATIC" -> 0.96f
            pkgChanged || cls == "FULL_TRANSITION" || cls == "SCROLL_SHIFT" -> 0.93f
            else -> 0.82f
        }
        return CausalVerdict("CAUSAL_CONFIRMED", conf, if (cls == "FULL_TRANSITION") 140 else 60, "action '$action' causally confirmed ($cls)")
    }
}
