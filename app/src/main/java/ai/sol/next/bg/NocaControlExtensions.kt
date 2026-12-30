/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 *
 * Portions adapted from NVIDIA-Labs Open Computer Agent (NOCA)
 * (https://github.com/NVIDIA/NOCA), Copyright (c) 2026 NVIDIA CORPORATION & AFFILIATES,
 * licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.bg

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure JVM local visual zoom + exact affine coordinate mapping adapted from NVIDIA NOCA
 * (`agent/src/noca_agent/visual_tools.py` and `controllers/computer_controller/contracts/targets.py`
 * `ZoomPointTarget`), tailored for Android normalized `0..1000` virtual-screen space.
 */
internal object NocaVisualGrounder {

    const val MIN_CROP_SPAN_NORM = 24
    const val DEFAULT_OUTPUT_WIDTH = 720
    const val MIN_OUTPUT_WIDTH = 240
    const val MAX_OUTPUT_DIM = 1080

    data class ZoomMapping(
        val zoomId: String,
        val displayId: Int,
        val sourceStateId: String,
        val sourcePkg: String,
        val sourceWindowSig: String,
        val sourceFrameHash: Long,
        val originNl: Int,
        val originNt: Int,
        val spanNw: Int,
        val spanNh: Int,
        val cropWidthPx: Int,
        val cropHeightPx: Int,
        val outputWidthPx: Int,
        val outputHeightPx: Int,
        val createdAtMs: Long,
    )

    /**
     * Resolves a normalized `0..1000` crop rectangle `[nl, nt, nr, nb]` from either:
     * 1. explicit `(nx, ny, nw, nh)` (top-left + span),
     * 2. explicit `(nx1, ny1, nx2, ny2)` (bounding box), or
     * 3. a target element's `[nl, nt, nr, nb]` bounds (auto-padded by 30% with minimum `140x120` window).
     *
     * Returns `null` if no valid region was specified or bounds are out of range/degenerate.
     */
    fun resolveCropBoundsNorm(
        nx: Int?,
        ny: Int?,
        nw: Int?,
        nh: Int?,
        nx1: Int?,
        ny1: Int?,
        nx2: Int?,
        ny2: Int?,
        elementBounds: IntArray?,
    ): IntArray? {
        val raw: IntArray = when {
            nx != null && ny != null && nw != null && nh != null -> {
                if (nw <= 0 || nh <= 0) return null
                intArrayOf(nx, ny, nx + nw, ny + nh)
            }
            nx1 != null && ny1 != null && nx2 != null && ny2 != null -> {
                intArrayOf(min(nx1, nx2), min(ny1, ny2), max(nx1, nx2), max(ny1, ny2))
            }
            elementBounds != null && elementBounds.size >= 4 -> {
                val elL = elementBounds[0].coerceIn(0, 1000)
                val elT = elementBounds[1].coerceIn(0, 1000)
                val elR = elementBounds[2].coerceIn(elL, 1000)
                val elB = elementBounds[3].coerceIn(elT, 1000)
                val cx = (elL + elR) / 2
                val cy = (elT + elB) / 2
                val halfW = max(((elR - elL) * 0.85).roundToInt(), 90)
                val halfH = max(((elB - elT) * 0.85).roundToInt(), 75)
                intArrayOf(
                    (cx - halfW).coerceIn(0, 1000 - MIN_CROP_SPAN_NORM),
                    (cy - halfH).coerceIn(0, 1000 - MIN_CROP_SPAN_NORM),
                    (cx + halfW).coerceIn(MIN_CROP_SPAN_NORM, 1000),
                    (cy + halfH).coerceIn(MIN_CROP_SPAN_NORM, 1000),
                )
            }
            else -> return null
        }

        val l = raw[0].coerceIn(0, 1000 - MIN_CROP_SPAN_NORM)
        val t = raw[1].coerceIn(0, 1000 - MIN_CROP_SPAN_NORM)
        val r = raw[2].coerceIn(0, 1000)
        val b = raw[3].coerceIn(0, 1000)
        if (r - l < MIN_CROP_SPAN_NORM || b - t < MIN_CROP_SPAN_NORM) return null
        return intArrayOf(l, t, r, b)
    }

    /** Computes aspect-preserving zoom output pixel dimensions capped at [maxDim] on both axes. */
    fun computeOutputDimensions(
        cropWidthPx: Int,
        cropHeightPx: Int,
        requestedOutputWidth: Int = DEFAULT_OUTPUT_WIDTH,
        maxDim: Int = MAX_OUTPUT_DIM,
    ): Pair<Int, Int> {
        val cw = cropWidthPx.coerceAtLeast(1)
        val ch = cropHeightPx.coerceAtLeast(1)
        var outW = requestedOutputWidth.coerceIn(MIN_OUTPUT_WIDTH, maxDim)
        var outH = max(1, (ch.toDouble() * outW.toDouble() / cw.toDouble()).roundToInt())
        if (outH > maxDim) {
            outH = maxDim
            outW = max(1, (cw.toDouble() * outH.toDouble() / ch.toDouble()).roundToInt())
        }
        return outW to outH
    }

    /** Maps a normalized `0..1000` point inside a zoomed crop back to full-screen `0..999` coordinates. */
    fun mapZoomNormToScreenNorm(mapping: ZoomMapping, zoomNx: Int, zoomNy: Int): Pair<Int, Int> {
        val zx = zoomNx.coerceIn(0, 1000)
        val zy = zoomNy.coerceIn(0, 1000)
        val fullX = (mapping.originNl + (zx * mapping.spanNw) / 1000.0).roundToInt().coerceIn(0, 999)
        val fullY = (mapping.originNt + (zy * mapping.spanNh) / 1000.0).roundToInt().coerceIn(0, 999)
        return fullX to fullY
    }

    /**
     * Maps a normalized `0..999` OCR bounding box detected on a zoomed crop back to full-screen
     * normalized coordinates: returns `[nl, nt, nr, nb, cx, cy]`.
     */
    fun mapCropRectNormToScreenNorm(
        mapping: ZoomMapping,
        cropNl: Int,
        cropNt: Int,
        cropNr: Int,
        cropNb: Int,
    ): IntArray {
        val (nl, nt) = mapZoomNormToScreenNorm(mapping, cropNl, cropNt)
        val (nr, nb) = mapZoomNormToScreenNorm(mapping, cropNr, cropNb)
        val cl = min(nl, nr)
        val ct = min(nt, nb)
        val cr = max(nl, nr)
        val cb = max(nt, nb)
        val cx = ((cl + cr) / 2).coerceIn(0, 999)
        val cy = ((ct + cb) / 2).coerceIn(0, 999)
        return intArrayOf(cl, ct, cr, cb, cx, cy)
    }
}

/**
 * Observation-bound action freshness checker adapted from NVIDIA NOCA's `StateId` contract.
 *
 * Catches BOTH cross-app switches AND same-app sudden overlays/popups/page jumps before a pointer
 * action fires, using zero-allocation 8x8 luminance grid diff + fast window signatures.
 */
internal object NocaObservationLedger {

    /** Strict drift threshold when caller explicitly pins `expected_state` or taps via `zoom_id`. */
    const val STALE_EXPLICIT_DRIFT_CELLS = 18

    /** Passive drift threshold for real-time voice loops (immune to videos/carousels/blinking cursors). */
    const val STALE_VOICE_DRIFT_CELLS = 26

    data class Observation(
        val stateId: String,
        val displayId: Int,
        val pkg: String,
        val windowSig: String,
        val structureSig: String = "",
        val frameHash: Long,
        val lumaGrid: ByteArray?,
        val width: Int,
        val height: Int,
        val capturedAtMs: Long,
    )

    data class FreshnessVerdict(
        val fresh: Boolean,
        val reason: String = "",
    )

    fun evaluateFreshness(
        expected: Observation?,
        latestStateId: String = "",
        expectedPkg: String = "",
        expectedStateId: String = "",
        livePkg: String = "",
        liveWindowSig: String = "",
        liveStructureSig: String = "",
        liveLumaGrid: ByteArray? = null,
        driftThresholdCells: Int = STALE_EXPLICIT_DRIFT_CELLS,
        liveDisplayId: Int? = null,
    ): FreshnessVerdict {
        if (expected != null && liveDisplayId != null && expected.displayId != liveDisplayId) {
            return FreshnessVerdict(false, "observation belongs to a different display")
        }
        if (expectedStateId.isNotBlank() && expected?.stateId != expectedStateId.trim()) {
            return FreshnessVerdict(false, "explicit observation expired or mismatched")
        }
        val expPkg = expectedPkg.trim()
        val curPkg = livePkg.trim()
        if (expPkg.isNotEmpty() && curPkg.isNotEmpty() && !curPkg.equals(expPkg, ignoreCase = true)) {
            return FreshnessVerdict(
                fresh = false,
                reason = "expected pkg=$expPkg but live screen is now pkg=$curPkg",
            )
        }

        val expState = expectedStateId.trim()
        if (expState.isNotEmpty() && latestStateId.isNotEmpty() && expState != latestStateId) {
            return FreshnessVerdict(
                fresh = false,
                reason = "expected state=$expState is superseded by live state=$latestStateId",
            )
        }

        if (expected != null) {
            if (expected.pkg.isNotEmpty() && curPkg.isNotEmpty() && !curPkg.equals(expected.pkg, ignoreCase = true)) {
                return FreshnessVerdict(
                    fresh = false,
                    reason = "observation ${expected.stateId} belonged to ${expected.pkg}, but screen switched to $curPkg",
                )
            }
            val expWin = expected.windowSig.trim()
            val curWin = liveWindowSig.trim()
            if (expWin.isNotEmpty() && curWin.isNotEmpty() && expWin != curWin) {
                return FreshnessVerdict(
                    fresh = false,
                    reason = "same-app window/overlay changed since ${expected.stateId} ($expWin -> $curWin)",
                )
            }
            if (driftThresholdCells in 1..SkydiveFrameGrid.GRID_SIZE &&
                expected.lumaGrid != null && liveLumaGrid != null
            ) {
                val drifted = SkydiveFrameGrid.gridDiff(expected.lumaGrid, liveLumaGrid)
                val structureChanged = expected.structureSig.isNotEmpty() && liveStructureSig.isNotEmpty() &&
                    expected.structureSig != liveStructureSig
                // Luma drift alone is normal for video, animation, carousels, and blinking
                // cursors. A strict lock rejects only when the accessible structure also changed.
                if (drifted >= driftThresholdCells && structureChanged) {
                    return FreshnessVerdict(
                        fresh = false,
                        reason = "screen structure and visuals changed since ${expected.stateId} ($drifted/64 cells drifted >= $driftThresholdCells)",
                    )
                }
            }
        }
        return FreshnessVerdict(fresh = true)
    }
}

/**
 * Lightweight action-transaction validation and post-action verification adapted from NVIDIA NOCA
 * (`controllers/computer_controller/contracts/verification.py` & `actions.py` `find_unsupported_requirements`).
 */
internal object NocaStepExpectation {

    data class RegionBox(
        val nx1: Int,
        val ny1: Int,
        val nx2: Int,
        val ny2: Int,
    )

    data class Spec(
        val changed: Boolean? = null,
        val regionChanged: RegionBox? = null,
        val text: String = "",
        val anyText: List<String> = emptyList(),
        val gone: String = "",
        val pkg: String = "",
        val focused: Boolean? = null,
        val timeoutMs: Long = 0L,
    ) {
        val hasTextAssertion: Boolean
            get() = text.isNotEmpty() || anyText.isNotEmpty() || gone.isNotEmpty()

        val hasSemanticAssertion: Boolean
            get() = hasTextAssertion || pkg.isNotEmpty() || focused != null

        val hasAnyAssertion: Boolean
            get() = changed != null || regionChanged != null || hasSemanticAssertion
    }

    data class EvalOutcome(
        val passed: Boolean,
        val detail: String,
    )

    fun parse(obj: JsonObject?): Spec? {
        if (obj == null || obj.isEmpty()) return null
        val changed = (obj["changed"] as? JsonPrimitive)?.booleanOrNull
        val regionObj = obj["region_changed"] as? JsonObject
        val regionBox = if (regionObj != null) {
            val x1 = (regionObj["nx1"] as? JsonPrimitive)?.intOrNull
                ?: (regionObj["x1"] as? JsonPrimitive)?.intOrNull
                ?: (regionObj["nx"] as? JsonPrimitive)?.intOrNull
            val y1 = (regionObj["ny1"] as? JsonPrimitive)?.intOrNull
                ?: (regionObj["y1"] as? JsonPrimitive)?.intOrNull
                ?: (regionObj["ny"] as? JsonPrimitive)?.intOrNull
            val x2 = (regionObj["nx2"] as? JsonPrimitive)?.intOrNull
                ?: (regionObj["x2"] as? JsonPrimitive)?.intOrNull
                ?: ((regionObj["nw"] as? JsonPrimitive)?.intOrNull?.let { w -> x1?.plus(w) })
            val y2 = (regionObj["ny2"] as? JsonPrimitive)?.intOrNull
                ?: (regionObj["y2"] as? JsonPrimitive)?.intOrNull
                ?: ((regionObj["nh"] as? JsonPrimitive)?.intOrNull?.let { h -> y1?.plus(h) })
            if (x1 != null && y1 != null && x2 != null && y2 != null) {
                RegionBox(
                    nx1 = min(x1, x2).coerceIn(0, 1000),
                    ny1 = min(y1, y2).coerceIn(0, 1000),
                    nx2 = max(x1, x2).coerceIn(0, 1000),
                    ny2 = max(y1, y2).coerceIn(0, 1000),
                )
            } else null
        } else null
        val text = (obj["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        val anyText = (obj["any_text"] as? JsonArray)?.mapNotNull { el ->
            (el as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
        }.orEmpty().take(8)
        val gone = (obj["gone"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        val pkg = (obj["pkg"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            ?: (obj["app"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        val focused = (obj["focused"] as? JsonPrimitive)?.booleanOrNull
        val rawTimeout = (obj["timeout_ms"] as? JsonPrimitive)?.intOrNull?.toLong()
        val timeoutMs = (rawTimeout ?: if (text.isNotEmpty() || anyText.isNotEmpty() || gone.isNotEmpty() || pkg.isNotEmpty() || focused != null) 800L else 0L)
            .coerceIn(0L, 4_000L)
        val spec = Spec(
            changed = changed,
            regionChanged = regionBox,
            text = text,
            anyText = anyText,
            gone = gone,
            pkg = pkg,
            focused = focused,
            timeoutMs = timeoutMs,
        )
        return spec.takeIf { it.hasAnyAssertion }
    }

    fun evaluate(
        spec: Spec,
        changed: Boolean,
        beforeGrid: ByteArray?,
        afterGrid: ByteArray?,
        pkg: String,
        items: List<SkydiveVirtualCore.UiItem>,
    ): EvalOutcome {
        val failures = ArrayList<String>(3)
        if (spec.changed != null && changed != spec.changed) {
            failures += "changed=$changed (expected ${spec.changed})"
        }
        if (spec.regionChanged != null) {
            val r = spec.regionChanged
            val diff = SkydiveFrameGrid.regionGridDiff(beforeGrid, afterGrid, r.nx1, r.ny1, r.nx2, r.ny2)
            if (diff <= 0) {
                failures += "region_changed(${r.nx1},${r.ny1}..${r.nx2},${r.ny2}) had 0 changed cells"
            }
        }
        if (spec.pkg.isNotEmpty() && !pkg.equals(spec.pkg, ignoreCase = true) && !pkg.contains(spec.pkg, ignoreCase = true)) {
            failures += "pkg='$pkg' (expected '${spec.pkg}')"
        }
        if (spec.text.isNotEmpty()) {
            val hit = items.any {
                it.label.contains(spec.text, ignoreCase = true) || it.hint.contains(spec.text, ignoreCase = true)
            }
            if (!hit) failures += "text=\"${spec.text}\" not visible"
        }
        if (spec.anyText.isNotEmpty()) {
            val hit = spec.anyText.any { needle ->
                items.any { it.label.contains(needle, ignoreCase = true) || it.hint.contains(needle, ignoreCase = true) }
            }
            if (!hit) failures += "none of any_text=${spec.anyText.joinToString("/")} visible"
        }
        if (items.isEmpty() && (spec.gone.isNotEmpty() || spec.focused == false)) {
            failures += "empty tree cannot verify absence"
        }
        if (spec.gone.isNotEmpty()) {
            val stillThere = items.any {
                it.label.contains(spec.gone, ignoreCase = true) || it.hint.contains(spec.gone, ignoreCase = true)
            }
            if (stillThere) failures += "gone=\"${spec.gone}\" still visible"
        }
        if (spec.focused != null) {
            val anyFocused = items.any { it.editable && it.focused }
            if (anyFocused != spec.focused) {
                failures += "focused=$anyFocused (expected ${spec.focused})"
            }
        }
        return if (failures.isEmpty()) {
            EvalOutcome(passed = true, detail = "EXPECT_OK")
        } else {
            EvalOutcome(passed = false, detail = "EXPECT_FAILED: ${failures.joinToString("; ")}")
        }
    }

    // parse() also serves permissive single-action clients. A batch must not
    // silently discard a misspelled or malformed guard and proceed to step two.
    private fun validAssertions(obj: JsonObject, spec: Spec): Boolean = obj.keys.all { key ->
        when (key) {
            "changed" -> spec.changed != null
            "focused" -> spec.focused != null
            "text" -> spec.text.isNotEmpty()
            "gone" -> spec.gone.isNotEmpty()
            "any_text" -> spec.anyText.isNotEmpty() && spec.anyText.size == (obj[key] as? JsonArray)?.size
            "pkg", "app" -> spec.pkg.isNotEmpty() && !("pkg" in obj && "app" in obj)
            "region_changed" -> spec.regionChanged != null
            "timeout_ms" -> (obj[key] as? JsonPrimitive)?.intOrNull?.let { it in 0..4_000 } == true
            else -> false
        }
    }

    /**
     * Pre-dispatch transaction admission validator (adapted from NOCA `find_unsupported_requirements`):
     * catches malformed steps BEFORE step 1 mutates the virtual display.
     */
    fun validateBatchSteps(steps: JsonArray, allowedOps: Set<String>): String? {
        for (i in steps.indices) {
            val step = steps[i] as? JsonObject
                ?: return "do_steps validation failed at step ${i + 1}: entry is not a JSON object."
            val op = (step["op"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (op.isEmpty() || op == "do_steps" || op !in allowedOps) {
                return "do_steps validation failed at step ${i + 1}: unsupported op '$op'."
            }
            val expectation = step["expect"] as? JsonObject
            val spec = parse(expectation)
            if ("expect" in step && (expectation == null || spec == null ||
                    op !in SkydiveScreenGuard.guardedOps && op !in setOf("open_app", "open_url") ||
                    !validAssertions(expectation, spec))) {
                return "do_steps validation failed at step ${i + 1}: invalid or unsupported expect."
            }
            when (op) {
                "open_app" -> {
                    val q = listOf("app", "package", "target").firstNotNullOfOrNull { k ->
                        (step[k] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
                    }
                    if (q == null) return "do_steps validation failed at step ${i + 1}: open_app requires 'app'."
                }
                "open_url" -> {
                    val u = listOf("url", "uri").firstNotNullOfOrNull { k ->
                        (step[k] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
                    }
                    if (u == null) return "do_steps validation failed at step ${i + 1}: open_url requires 'url'."
                }
                "tap", "double_tap", "long_press" -> {
                    if ("text" in step) {
                        val label = (step["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
                        if (op != "tap" || label.length !in 1..95 ||
                            step.keys.any { it in SkydiveVirtualCore.TEXT_TAP_CONFLICTS } ||
                            !SkydiveActionPolicy.allowsReplay(label, false, false)) {
                            return "do_steps validation failed at step ${i + 1}: use one safe exact tap label without coordinates or element."
                        }
                        if (i != steps.lastIndex && spec?.hasTextAssertion != true) {
                            return "do_steps validation failed at step ${i + 1}: intermediate text tap requires a text, any_text or gone expectation."
                        }
                        val previous = steps.getOrNull(i - 1) as? JsonObject
                        if ((previous?.get("op") as? JsonPrimitive)?.content?.trim().equals("tap", true) &&
                            (previous?.get("text") as? JsonPrimitive)?.content?.trim().equals(label, true)) {
                            return "do_steps validation failed at step ${i + 1}: repeated text tap. Verify the previous result first."
                        }
                        continue
                    }
                    val hasElem = (step["element"] as? JsonPrimitive)?.intOrNull != null ||
                        (step["id"] as? JsonPrimitive)?.intOrNull != null
                    val hasCoords = ((step["nx"] as? JsonPrimitive)?.intOrNull != null || (step["x"] as? JsonPrimitive)?.intOrNull != null || (step["zx"] as? JsonPrimitive)?.intOrNull != null) &&
                        ((step["ny"] as? JsonPrimitive)?.intOrNull != null || (step["y"] as? JsonPrimitive)?.intOrNull != null || (step["zy"] as? JsonPrimitive)?.intOrNull != null)
                    if (!hasElem && !hasCoords) {
                        return "do_steps validation failed at step ${i + 1}: $op requires 'element' or coordinates ('nx','ny')."
                    }
                }
                "type_text" -> {
                    val txt = (step["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                    if (txt.isEmpty()) return "do_steps validation failed at step ${i + 1}: type_text requires non-empty 'text'."
                }
                "swipe" -> {
                    val hasAll = listOf("nx1" to "x1", "ny1" to "y1", "nx2" to "x2", "ny2" to "y2").all { (a, b) ->
                        (step[a] as? JsonPrimitive)?.intOrNull != null || (step[b] as? JsonPrimitive)?.intOrNull != null
                    }
                    if (!hasAll) return "do_steps validation failed at step ${i + 1}: swipe requires nx1, ny1, nx2, ny2."
                }
                "path_drag" -> {
                    if (SkydiveVirtualCore.parseNormalizedPoints(step["points"]).size < 2) {
                        return "do_steps validation failed at step ${i + 1}: path_drag requires at least 2 points."
                    }
                }
                "find" -> {
                    val q = listOf("query", "text").firstNotNullOfOrNull { k ->
                        (step[k] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
                    }
                    if (q == null) return "do_steps validation failed at step ${i + 1}: find requires 'query'."
                }
            }
        }
        return null
    }
}

/**
 * Evidence-preserving step history compactor adapted from NVIDIA NOCA (`agent/src/noca_agent/compaction.py`).
 *
 * Keeps the most recent steps verbatim while distilling older steps into a compact structured
 * ledger (apps opened, text entered, failures/stale skips, and milestone count) so long 10-22 step
 * voice/virtual-screen tasks never lose continuity and never bloat prompt tokens.
 */
internal object NocaHistoryCompactor {

    private val OPEN_APP_RE = Regex("""open_app\(([^)]+)\)""")
    private val TYPE_TEXT_RE = Regex("""type_text\(([^)]+)\)""")

    fun compact(
        history: List<String>,
        recentKeep: Int = 6,
        maxSummaryChars: Int = 420,
    ): Pair<String, List<String>> {
        if (history.size <= recentKeep) return "" to history
        val older = history.subList(0, history.size - recentKeep)
        val recent = history.takeLast(recentKeep)
        val opened = LinkedHashSet<String>()
        val typed = LinkedHashSet<String>()
        val issues = ArrayList<String>(4)

        for (entry in older) {
            OPEN_APP_RE.find(entry)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                opened += it.take(24)
            }
            TYPE_TEXT_RE.find(entry)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                typed += it.take(24)
            }
            val lower = entry.lowercase(Locale.ROOT)
            if ("failed" in lower || "skipped" in lower || "parse_error" in lower || "expect_failed" in lower) {
                if (issues.size < 3) issues += entry.take(64)
            }
        }

        val summary = buildString {
            append("steps 1..").append(older.size)
            if (opened.isNotEmpty()) append(" | opened=").append(opened.take(4).joinToString(","))
            if (typed.isNotEmpty()) append(" | typed=").append(typed.take(4).joinToString(","))
            if (issues.isNotEmpty()) append(" | issues=").append(issues.joinToString("; "))
            val lastOlder = older.lastOrNull()?.take(80)
            if (!lastOlder.isNullOrBlank()) append(" | last=").append(lastOlder)
        }.take(maxSummaryChars)

        return summary to recent
    }
}
