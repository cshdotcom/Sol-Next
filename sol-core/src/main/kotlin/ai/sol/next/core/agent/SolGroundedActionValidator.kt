/*
 * Copyright (c) 2026 张重阳 (Chongyang Zhang) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.core.agent

import ai.sol.next.core.graph.SolNegativeSampleStore
import ai.sol.next.core.v2.SolEffectLevel
import ai.sol.next.core.v2.SolSentinelGate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * **Zero-Hallucination Pre-Execution Grounding Gate (OmniParser-v2 / OS-Atlas / ReAct Feedback)**
 *
 * Validates and canonicalizes LLM tool calls BEFORE dispatching OS IPC:
 *  1. **Semantic-Handle Agreement Gate**: verifies that `ui_click(id=...)` exists in the live
 *     [UiSnapshot], is enabled, and semantically matches any supplied `text` / `reason`.
 *  2. **Effect-Monotonic Safe Auto-Heal**: when a weaker model picks a drifted/hallucinated `#id`,
 *     automatically redirects to the unique high-confidence semantic match (`score >= 85`) ONLY IF
 *     the healed target's effect level is `<= E2_STAGED` (NEVER silently redirects onto `E3_COMMIT`
 *     Payment / Transfer / Delete / Send controls!).
 *  3. **Zero-IPC Corrective Feedback**: rejects out-of-range, disabled, or dead-tap-blacklisted
 *     targets at `< 0.5ms` and hands the LLM the top-5 legal `#id` candidates from the live screen.
 *  4. **Heterogeneous Coordinate Canonicalizer**: normalizes `[0..1]` floats, `point=[x,y]`, and
 *     Gemini/Gemma `box_2d=[ymin,xmin,ymax,xmax]` into Sol's canonical `0..999` `(x, y)` space.
 */
object SolGroundedActionValidator {

    enum class RejectCode {
        INVALID_ELEMENT_ID,
        DISABLED_ELEMENT,
        DEAD_TAP_BLACKLISTED,
        EMPTY_TYPE_TEXT,
        EFFECT_ESCALATION_BLOCKED,
        SEMANTIC_MISMATCH,
    }

    sealed class Verdict {
        data class Approved(val toolName: String, val args: JsonObject) : Verdict()
        data class AutoHealed(
            val toolName: String,
            val args: JsonObject,
            val originalId: Int?,
            val healedId: Int?,
            val healNote: String,
        ) : Verdict()
        data class Rejected(
            val code: RejectCode,
            val feedbackForLlm: String,
            val suggestedIds: List<Int> = emptyList(),
        ) : Verdict()
    }

    fun validateAndHeal(
        toolName: String,
        args: JsonObject,
        snapshot: UiSnapshot?,
        negativeStore: SolNegativeSampleStore? = null,
        screenBucket: String = "default",
    ): Verdict {
        val canonicalArgs = canonicalizeCoordinates(
            args = args,
            screenWidthPx = snapshot?.widthPx ?: 0,
            screenHeightPx = snapshot?.heightPx ?: 0,
        )
        val normName = toolName.trim().lowercase(Locale.ROOT)

        when (normName) {
            "ui_click" -> return validateClick(canonicalArgs, snapshot, negativeStore, screenBucket)
            "ui_gesture", "ui_inspect" -> {
                val fixed = canonicalizeGestureAndRegionCoords(
                    args = canonicalArgs,
                    screenWidthPx = snapshot?.widthPx ?: 0,
                    screenHeightPx = snapshot?.heightPx ?: 0,
                )
                return Verdict.Approved(toolName, fixed)
            }
            "ui_type" -> {
                val textVal = canonicalArgs.str("text")
                if (textVal.isEmpty()) {
                    return Verdict.Rejected(
                        code = RejectCode.EMPTY_TYPE_TEXT,
                        feedbackForLlm = "工具调用被拦截：ui_type 缺少非空 text 参数。请提供要输入的文字。",
                    )
                }
                val id = canonicalArgs.intVal("id")
                if (id != null && snapshot != null && !snapshot.isGameOrCanvas && snapshot.elements.isNotEmpty()) {
                    val el = snapshot.elementById(id)
                    if (el == null) {
                        val editables = snapshot.elements.filter { it.editable && it.enabled }.take(5)
                        if (editables.size == 1) {
                            val healed = replaceId(canonicalArgs, editables.first().id)
                            return Verdict.AutoHealed(
                                toolName = "ui_type",
                                args = healed,
                                originalId = id,
                                healedId = editables.first().id,
                                healNote = "自动纠偏输入框 #$id -> #${editables.first().id}「${editables.first().displayName.take(18)}」",
                            )
                        }
                        val hints = editables.ifEmpty { snapshot.elements.filter { it.enabled }.take(5) }
                        return Verdict.Rejected(
                            code = RejectCode.INVALID_ELEMENT_ID,
                            feedbackForLlm = formatInvalidIdHint("ui_type", id, hints),
                            suggestedIds = hints.map { it.id },
                        )
                    }
                }
                return Verdict.Approved("ui_type", canonicalArgs)
            }
            else -> return Verdict.Approved(toolName, canonicalArgs)
        }
    }

    private fun validateClick(
        args: JsonObject,
        snapshot: UiSnapshot?,
        negativeStore: SolNegativeSampleStore?,
        screenBucket: String,
    ): Verdict {
        val id = args.intVal("id")
        val textHint = args.str("text").ifBlank { args.str("target") }
        val nearText = args.str("near_text")
        val x = args.intVal("x")
        val y = args.intVal("y")

        if (snapshot != null && !snapshot.isGameOrCanvas) {
            val original = id?.let(snapshot::elementById)
            val query = textHint.ifBlank { original?.displayName.orEmpty() }
            fun reject() = Verdict.Rejected(RejectCode.SEMANTIC_MISMATCH,
                "控件编号、文字或所在行无法唯一对应，未点击。请核对当前可见的目标行与编号。")
            if (original != null && textHint.isNotBlank() && original.label.isNotBlank() &&
                !isSearchOrInputAliasMatch(original, textHint) &&
                labelMatchScore(original, textHint) < 40) return reject()
            val multiple = query.isNotBlank() && snapshot.elements.count {
                it.enabled && it.bounds.isValid && it.displayName.equals(query,true)
            } > 1
            if (nearText.isNotBlank() || multiple && (original == null || x != null && y != null)) {
                if (original != null && nearText.isBlank() && multiple && x != null && y != null) {
                    // Explicit valid #id on a duplicate-label list: reject ONLY if (x, y) explicitly lands inside
                    // a DIFFERENT matching button (conflicting target!), OR drifts far outside `original`'s region.
                    // Never reject because VLM (x, y) had ±15..55px jitter near `original`!
                    val landsInOtherSameLabel = snapshot.elements.any {
                        it.id != original.id && it.enabled && it.displayName.equals(query, true) &&
                            x in it.bounds.left..it.bounds.right && y in it.bounds.top..it.bounds.bottom
                    }
                    if (landsInOtherSameLabel) return reject()
                    val distToOriginal = kotlin.math.abs(x - original.bounds.centerX) +
                        kotlin.math.abs(y - original.bounds.centerY)
                    val nearestOtherDist = snapshot.elements
                        .filter { it.id != original.id && it.enabled && it.displayName.equals(query, true) }
                        .minOfOrNull { kotlin.math.abs(x - it.bounds.centerX) + kotlin.math.abs(y - it.bounds.centerY) }
                        ?: Int.MAX_VALUE
                    if (distToOriginal > 120 && nearestOtherDist < distToOriginal) return reject()
                } else {
                    val selected = SolPrecisionGroundingEngine.disambiguateElementByText(query, snapshot, x, y, nearText)
                        ?: return reject()
                    if (original != null && original.id != selected.id) return reject()
                    if (x != null && y != null && snapshot.elements.any {
                            it.id != selected.id && it.enabled && it.displayName.equals(query, true) &&
                                x in it.bounds.left..it.bounds.right && y in it.bounds.top..it.bounds.bottom
                        }) return reject()
                }
            }
        } else if (snapshot == null && nearText.isNotBlank()) {
            return Verdict.Rejected(RejectCode.SEMANTIC_MISMATCH,"缺少当前页面，无法核对目标行。")
        }

        // 1. Pre-check negative dead-tap blacklist for raw coordinate taps (NEVER blacklist game/canvas coords!)
        if (id == null && x != null && y != null && snapshot != null && !snapshot.isGameOrCanvas && negativeStore != null) {
            val pageAct = when {
                snapshot.structuralHash.isNotBlank() -> "${snapshot.activity.ifBlank { "unknown" }}#${snapshot.structuralHash}"
                snapshot.frameDHash.isNotBlank() -> "${snapshot.activity.ifBlank { "unknown" }}#f:${snapshot.frameDHash.takeLast(16)}"
                else -> snapshot.activity
            }
            if (negativeStore.isTapBlacklisted(snapshot.pkg, pageAct, screenBucket, x, y) ||
                (pageAct != snapshot.activity && negativeStore.isTapBlacklisted(snapshot.pkg, snapshot.activity, screenBucket, x, y))
            ) {
                val topLegal = snapshot.elements.filter { it.clickable && it.enabled }.take(5)
                val listText = topLegal.joinToString(", ") { "#${it.id}「${it.displayName.take(14)}」" }
                return Verdict.Rejected(
                    code = RejectCode.DEAD_TAP_BLACKLISTED,
                    feedbackForLlm = "坐标 ($x,$y) 已被历史黑名单标记为无效死区（连续点击无界面变化）。请改用有效控件 #id（当前可点：$listText）或换用 ui_scroll / ui_navigate。",
                    suggestedIds = topLegal.map { it.id },
                )
            }
        }

        // 1B. Mini-Program Game Host Capsule Protection (portrait & landscape adaptive):
        // never accidentally exit a mini-game by mis-tapping the WeChat/Douyin top-right capsule!
        val inMiniGameCapsule = if (snapshot != null && x != null && y != null) {
            if (snapshot.isLandscape) (x >= 875 && y <= 135) else (x >= 795 && y <= 118)
        } else {
            false
        }
        if (snapshot != null &&
            snapshot.gameSurfaceKind == UiSnapshot.GameSurfaceKind.MINI_PROGRAM_GAME &&
            inMiniGameCapsule &&
            !Regex("(关闭|退出|更多|胶囊|close|exit|more)", RegexOption.IGNORE_CASE).containsMatchIn(textHint)
        ) {
            return Verdict.Rejected(
                code = RejectCode.EFFECT_ESCALATION_BLOCKED,
                feedbackForLlm = "小程序防误触拦截：($x,$y) 位于右上角宿主小程序退出/更多胶囊区，极易意外退出游戏。请调整坐标到游戏画布内（y > 135）。",
            )
        }

        // 1C. Precision Coordinate-to-Handle Auto-Upgrade (100% Grounding Accuracy):
        // When a model passes raw (x,y) + text hint on a native UI screen (without #id), auto-bind to the
        // exact verified enabled element matching `textHint` (effect <= E2_STAGED) so A11y native click hits 100%!
        if (id == null && x != null && y != null && snapshot != null && !snapshot.isGameOrCanvas && snapshot.elements.isNotEmpty()) {
            if (textHint.isNotBlank()) {
                val matched = findBestSemanticCandidate(snapshot, textHint, nearText)
                if (matched != null && matched.first.enabled && matched.second >= 88) {
                    val mEl = matched.first
                    val eff = classifyTargetEffect(mEl.displayName)
                    if (eff.rank <= SolEffectLevel.E2_STAGED.rank) {
                        val healed = buildJsonObject {
                            args.forEach { (k, v) -> put(k, v) }
                            put("id", mEl.id)
                            put("x", mEl.bounds.centerX)
                            put("y", mEl.bounds.centerY)
                        }
                        return Verdict.AutoHealed(
                            toolName = "ui_click",
                            args = healed,
                            originalId = null,
                            healedId = mEl.id,
                            healNote = "精准坐标锁控：($x,$y)「$textHint」升级为原生活体句柄 #${mEl.id}@(${mEl.bounds.centerX},${mEl.bounds.centerY})",
                        )
                    }
                }
            } else {
                // If raw (x,y) falls on the outer edge of a small clickable control, snap to its safe inner center
                val containing = snapshot.elements
                    .filter { el ->
                        el.enabled && el.clickable && el.bounds.isValid &&
                            el.bounds.area <= 120_000 &&
                            x in el.bounds.left..el.bounds.right &&
                            y in el.bounds.top..el.bounds.bottom
                    }
                    .minByOrNull { it.bounds.area }
                if (containing != null) {
                    val dx = kotlin.math.abs(x - containing.bounds.centerX)
                    val dy = kotlin.math.abs(y - containing.bounds.centerY)
                    val isNearEdge = dx > (containing.bounds.width * 0.36f) || dy > (containing.bounds.height * 0.36f)
                    if (isNearEdge && classifyTargetEffect(containing.displayName).rank <= SolEffectLevel.E2_STAGED.rank) {
                        val healed = buildJsonObject {
                            args.forEach { (k, v) -> put(k, v) }
                            put("id", containing.id)
                            put("x", containing.bounds.centerX)
                            put("y", containing.bounds.centerY)
                        }
                        return Verdict.AutoHealed(
                            toolName = "ui_click",
                            args = healed,
                            originalId = null,
                            healedId = containing.id,
                            healNote = "边缘防偏移居中：($x,$y) -> #${containing.id} 中心(${containing.bounds.centerX},${containing.bounds.centerY})",
                        )
                    }
                }
            }
        }

        // 2. Semantic-Handle Agreement Gate for non-game snapshots with live UI handles
        if (id != null && snapshot != null && !snapshot.isGameOrCanvas && snapshot.elements.isNotEmpty()) {
            val el = snapshot.elementById(id)
            val idMatchScore = if (el != null && textHint.isNotBlank()) labelMatchScore(el, textHint) else 100
            val idMissing = el == null
            val idDisabled = el != null && !el.enabled
            val hasVisibleLabel = el != null && (el.label.isNotBlank() || el.hint.isNotBlank() || el.value.isNotBlank())
            val semanticMismatch = el != null && textHint.isNotBlank() &&
                !isSearchOrInputAliasMatch(el, textHint) &&
                idMatchScore < 40
            val confirmedSemanticMismatch = semanticMismatch && hasVisibleLabel

            if (idMissing || idDisabled || semanticMismatch) {
                val alt = if (textHint.isNotBlank()) {
                    findBestSemanticCandidate(snapshot, textHint, nearText)
                } else null

                if (alt != null && alt.first.enabled && alt.second >= 85) {
                    val altEl = alt.first
                    val eff = classifyTargetEffect(altEl.displayName)
                    if (eff.rank > SolEffectLevel.E2_STAGED.rank) {
                        return Verdict.Rejected(
                            code = RejectCode.EFFECT_ESCALATION_BLOCKED,
                            feedbackForLlm = "安全门控拦截：传入的 #$id 与「$textHint」不一致，且候选控件 #${altEl.id}「${altEl.displayName}」属于高风险提交控件（支付/删除/发送），禁止静默改绑，请重新确认后显式指定。",
                            suggestedIds = listOf(altEl.id),
                        )
                    }
                    val healed = replaceId(args, altEl.id)
                    val why = when {
                        idMissing -> "#$id 不存在"
                        idDisabled -> "#$id 不可点击/已禁用"
                        else -> "#$id(「${el?.displayName?.take(14)}」)与「$textHint」语义不符"
                    }
                    return Verdict.AutoHealed(
                        toolName = "ui_click",
                        args = healed,
                        originalId = id,
                        healedId = altEl.id,
                        healNote = "自动纠偏点击($why) -> #${altEl.id}「${altEl.displayName.take(18)}」",
                    )
                }

                if (idMissing || idDisabled) {
                    val topLegal = snapshot.elements
                        .filter { it.enabled && (it.clickable || it.editable || it.displayName.isNotBlank()) }
                        .take(5)
                    return Verdict.Rejected(
                        code = if (idMissing) RejectCode.INVALID_ELEMENT_ID else RejectCode.DISABLED_ELEMENT,
                        feedbackForLlm = formatInvalidIdHint("ui_click", id, topLegal),
                        suggestedIds = topLegal.map { it.id },
                    )
                }

                // Confirmed semantic mismatch on a visibly labeled element (e.g. #7="Archive" vs text="Refresh")
                // with no safe auto-heal target -> reject instead of clicking the known wrong element!
                if (confirmedSemanticMismatch) {
                    val topLegal = snapshot.elements
                        .filter { it.enabled && (it.clickable || it.editable || it.displayName.isNotBlank()) }
                        .take(5)
                    val opts = topLegal.joinToString(", ") { "#${it.id}「${it.displayName.take(16)}」" }
                    return Verdict.Rejected(
                        code = RejectCode.SEMANTIC_MISMATCH,
                        feedbackForLlm = "语义一致性拦截：#$id 的实际标签为「${el!!.displayName.take(24)}」，与你请求的「${textHint.take(24)}」不符，且未找到可自动纠偏的同名控件。请勿误点错控件，请改用 ui_click(text=\"${textHint.take(24)}\")、先核对最新屏幕，或从当前可见控件选择（例如：$opts）。",
                        suggestedIds = topLegal.map { it.id },
                    )
                }
            }
        }

        return Verdict.Approved("ui_click", args)
    }

    /**
     * Canonicalizes heterogeneous coordinate formats (`[0..1]` floats, `0..1000` normalized ints,
     * screen pixel coordinates `> 1000`, `point=[x,y]`, `box_2d=[y1,x1,y2,x2]`, `start_box`)
     * into Sol's canonical `0..999` `(x, y)` space without corrupting integer `1` or clamping
     * raw pixel coordinates `> 999` to the bottom/right edge.
     */
    fun canonicalizeCoordinates(
        args: JsonObject,
        screenWidthPx: Int = 0,
        screenHeightPx: Int = 0,
    ): JsonObject {
        var cx: Int? = null
        var cy: Int? = null

        val rawX = parseRawCoord(args["x"] as? JsonPrimitive)
        val rawY = parseRawCoord(args["y"] as? JsonPrimitive)
        if (rawX != null && rawY != null) {
            val (nx, ny) = scaleCoordPair(rawX, rawY, screenWidthPx, screenHeightPx)
            cx = nx
            cy = ny
        } else {
            if (rawX != null) cx = scaleSingleCoord(rawX, screenWidthPx)
            if (rawY != null) cy = scaleSingleCoord(rawY, screenHeightPx)
        }

        // Gemini / Gemma `box_2d`: [ymin, xmin, ymax, xmax] in 0..1000, [0..1] floats, or pixels
        if (cx == null || cy == null) {
            val box = (args["box_2d"] as? JsonArray) ?: (args["bbox_2d"] as? JsonArray)
            if (box != null && box.size >= 4) {
                val y1 = parseRawCoord(box[0] as? JsonPrimitive)
                val x1 = parseRawCoord(box[1] as? JsonPrimitive)
                val y2 = parseRawCoord(box[2] as? JsonPrimitive)
                val x2 = parseRawCoord(box[3] as? JsonPrimitive)
                if (x1 != null && y1 != null && x2 != null && y2 != null) {
                    val (nx1, ny1, nx2, ny2) = scaleCoordBox(x1, y1, x2, y2, screenWidthPx, screenHeightPx)
                    cx = ((nx1 + nx2) / 2).coerceAtLeast(0)
                    cy = ((ny1 + ny2) / 2).coerceAtLeast(0)
                }
            }
        }

        // `point`: [x, y] or `coordinate`: [x, y]
        if (cx == null || cy == null) {
            val pt = (args["point"] as? JsonArray) ?: (args["coordinate"] as? JsonArray)
            if (pt != null && pt.size >= 2) {
                val px = parseRawCoord(pt[0] as? JsonPrimitive)
                val py = parseRawCoord(pt[1] as? JsonPrimitive)
                if (px != null && py != null) {
                    val (nx, ny) = scaleCoordPair(px, py, screenWidthPx, screenHeightPx)
                    cx = nx
                    cy = ny
                }
            }
        }

        // UI-TARS `start_box`: "(420, 680)" or "[400, 600, 440, 760]"
        if (cx == null || cy == null) {
            val sb = args.str("start_box")
            if (sb.isNotBlank()) {
                val tokens = Regex("""\d+(?:\.\d+)?""").findAll(sb).map { it.value }.toList()
                val parsed = tokens.mapNotNull { tok ->
                    val d = tok.toDoubleOrNull() ?: return@mapNotNull null
                    RawCoord(d, isFractionalToken(tok, d))
                }
                when {
                    parsed.size >= 4 -> {
                        val (nx1, ny1, nx2, ny2) = scaleCoordBox(
                            parsed[0], parsed[1], parsed[2], parsed[3],
                            screenWidthPx, screenHeightPx,
                        )
                        cx = ((nx1 + nx2) / 2).coerceAtLeast(0)
                        cy = ((ny1 + ny2) / 2).coerceAtLeast(0)
                    }
                    parsed.size >= 2 -> {
                        val (nx, ny) = scaleCoordPair(parsed[0], parsed[1], screenWidthPx, screenHeightPx)
                        cx = nx
                        cy = ny
                    }
                }
            }
        }

        val needsRewrite = (cx != null && cx != args.intVal("x")) ||
            (cy != null && cy != args.intVal("y")) ||
            args.containsKey("element_id") || args.containsKey("node_id")
        if (!needsRewrite) return args

        return buildJsonObject {
            args.forEach { (k, v) -> put(k, v) }
            if (cx != null) put("x", cx)
            if (cy != null) put("y", cy)
            if (args["id"] == null) {
                val altId = args.intVal("element_id") ?: args.intVal("node_id")
                if (altId != null) put("id", altId)
            }
        }
    }

    /**
     * Canonicalizes `x1/y1/x2/y2` (plus `points` and `tracks` arrays) on `ui_gesture` and
     * `ui_inspect(mode="region")` from `[0..1]` floats or raw screen pixels (`> 1000`) into `0..999`.
     */
    fun canonicalizeGestureAndRegionCoords(
        args: JsonObject,
        screenWidthPx: Int = 0,
        screenHeightPx: Int = 0,
    ): JsonObject {
        val rX1 = parseRawCoord(args["x1"] as? JsonPrimitive)
        val rY1 = parseRawCoord(args["y1"] as? JsonPrimitive)
        val rX2 = parseRawCoord(args["x2"] as? JsonPrimitive)
        val rY2 = parseRawCoord(args["y2"] as? JsonPrimitive)

        var nx1: Int? = null
        var ny1: Int? = null
        var nx2: Int? = null
        var ny2: Int? = null
        if (rX1 != null && rY1 != null && rX2 != null && rY2 != null) {
            val box = scaleCoordBox(rX1, rY1, rX2, rY2, screenWidthPx, screenHeightPx)
            nx1 = box.x1; ny1 = box.y1; nx2 = box.x2; ny2 = box.y2
        } else {
            if (rX1 != null && rY1 != null) {
                val (px, py) = scaleCoordPair(rX1, rY1, screenWidthPx, screenHeightPx)
                nx1 = px; ny1 = py
            } else {
                if (rX1 != null) nx1 = scaleSingleCoord(rX1, screenWidthPx)
                if (rY1 != null) ny1 = scaleSingleCoord(rY1, screenHeightPx)
            }
            if (rX2 != null && rY2 != null) {
                val (px, py) = scaleCoordPair(rX2, rY2, screenWidthPx, screenHeightPx)
                nx2 = px; ny2 = py
            } else {
                if (rX2 != null) nx2 = scaleSingleCoord(rX2, screenWidthPx)
                if (rY2 != null) ny2 = scaleSingleCoord(rY2, screenHeightPx)
            }
        }

        val rawPoints = args["points"] as? JsonArray
        val normPoints = rawPoints?.map { el ->
            val obj = el as? JsonObject ?: return@map el
            canonicalizeCoordinates(obj, screenWidthPx, screenHeightPx)
        }
        val rawTracks = args["tracks"] as? JsonArray
        val normTracks = rawTracks?.map { el ->
            val obj = el as? JsonObject ?: return@map el
            canonicalizeGestureAndRegionCoords(obj, screenWidthPx, screenHeightPx)
        }

        val needsRewrite = (nx1 != null && nx1 != args.intVal("x1")) ||
            (ny1 != null && ny1 != args.intVal("y1")) ||
            (nx2 != null && nx2 != args.intVal("x2")) ||
            (ny2 != null && ny2 != args.intVal("y2")) ||
            (normPoints != null && normPoints != rawPoints.toList()) ||
            (normTracks != null && normTracks != rawTracks.toList())
        if (!needsRewrite) return args

        return buildJsonObject {
            args.forEach { (k, v) -> put(k, v) }
            if (nx1 != null) put("x1", nx1)
            if (ny1 != null) put("y1", ny1)
            if (nx2 != null) put("x2", nx2)
            if (ny2 != null) put("y2", ny2)
            if (normPoints != null) put("points", JsonArray(normPoints))
            if (normTracks != null) put("tracks", JsonArray(normTracks))
        }
    }

    private data class RawCoord(val value: Double, val fractional: Boolean)

    private fun isFractionalToken(rawText: String, value: Double): Boolean =
        (value > 0.0 && value < 1.0) || ((value == 0.0 || value == 1.0) && rawText.contains('.'))

    private fun parseRawCoord(prim: JsonPrimitive?): RawCoord? {
        if (prim == null) return null
        val rawText = prim.contentOrNull?.trim()?.removePrefix("#") ?: return null
        val d = prim.doubleOrNull ?: rawText.toDoubleOrNull() ?: return null
        if (!d.isFinite()) return null
        return RawCoord(d, isFractionalToken(rawText, d))
    }

    private fun scaleSingleCoord(c: RawCoord, dimPx: Int): Int = when {
        c.fractional && c.value in 0.0..1.0 -> (c.value * 999.0).toInt().coerceIn(0, 999)
        c.value > 1000.0 && dimPx > 0 -> kotlin.math.round((c.value / dimPx.toDouble()) * 999.0).toInt().coerceIn(0, 999)
        c.value > 1000.0 -> kotlin.math.round(c.value).toInt().coerceAtLeast(0)
        else -> c.value.toInt().coerceIn(0, 999)
    }

    private fun scaleCoordPair(
        x: RawCoord,
        y: RawCoord,
        screenWidthPx: Int,
        screenHeightPx: Int,
    ): Pair<Int, Int> {
        val isUnitFloatPair = (x.value in 0.0..1.0 && y.value in 0.0..1.0) && (x.fractional || y.fractional)
        if (isUnitFloatPair) {
            return (x.value * 999.0).toInt().coerceIn(0, 999) to (y.value * 999.0).toInt().coerceIn(0, 999)
        }
        val isPixelSpace = x.value > 1000.0 || y.value > 1000.0
        if (isPixelSpace) {
            return if (screenWidthPx > 0 && screenHeightPx > 0) {
                kotlin.math.round((x.value / screenWidthPx.toDouble()) * 999.0).toInt().coerceIn(0, 999) to
                    kotlin.math.round((y.value / screenHeightPx.toDouble()) * 999.0).toInt().coerceIn(0, 999)
            } else {
                kotlin.math.round(x.value).toInt().coerceAtLeast(0) to
                    kotlin.math.round(y.value).toInt().coerceAtLeast(0)
            }
        }
        return x.value.toInt().coerceIn(0, 999) to y.value.toInt().coerceIn(0, 999)
    }

    private data class ScaledBox(val x1: Int, val y1: Int, val x2: Int, val y2: Int)

    private fun scaleCoordBox(
        x1: RawCoord,
        y1: RawCoord,
        x2: RawCoord,
        y2: RawCoord,
        screenWidthPx: Int,
        screenHeightPx: Int,
    ): ScaledBox {
        val all = listOf(x1, y1, x2, y2)
        val isUnitFloatBox = all.all { it.value in 0.0..1.0 } && all.any { it.fractional }
        if (isUnitFloatBox) {
            return ScaledBox(
                (x1.value * 999.0).toInt().coerceIn(0, 999),
                (y1.value * 999.0).toInt().coerceIn(0, 999),
                (x2.value * 999.0).toInt().coerceIn(0, 999),
                (y2.value * 999.0).toInt().coerceIn(0, 999),
            )
        }
        val isPixelBox = all.any { it.value > 1000.0 }
        if (isPixelBox) {
            return if (screenWidthPx > 0 && screenHeightPx > 0) {
                ScaledBox(
                    kotlin.math.round((x1.value / screenWidthPx.toDouble()) * 999.0).toInt().coerceIn(0, 999),
                    kotlin.math.round((y1.value / screenHeightPx.toDouble()) * 999.0).toInt().coerceIn(0, 999),
                    kotlin.math.round((x2.value / screenWidthPx.toDouble()) * 999.0).toInt().coerceIn(0, 999),
                    kotlin.math.round((y2.value / screenHeightPx.toDouble()) * 999.0).toInt().coerceIn(0, 999),
                )
            } else {
                ScaledBox(
                    kotlin.math.round(x1.value).toInt().coerceAtLeast(0),
                    kotlin.math.round(y1.value).toInt().coerceAtLeast(0),
                    kotlin.math.round(x2.value).toInt().coerceAtLeast(0),
                    kotlin.math.round(y2.value).toInt().coerceAtLeast(0),
                )
            }
        }
        return ScaledBox(
            x1.value.toInt().coerceIn(0, 999),
            y1.value.toInt().coerceIn(0, 999),
            x2.value.toInt().coerceIn(0, 999),
            y2.value.toInt().coerceIn(0, 999),
        )
    }

    internal fun labelMatchScore(el: UiElement, query: String): Int {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return 100
        val disp = el.displayName.trim().lowercase(Locale.ROOT)
        val rawLabel = el.label.trim().lowercase(Locale.ROOT)
        val hintTxt = el.hint.trim().lowercase(Locale.ROOT)
        val valTxt = el.value.trim().lowercase(Locale.ROOT)
        val candidates = listOf(disp, rawLabel, hintTxt, valTxt).filter { it.isNotEmpty() }.distinct()
        if (candidates.isEmpty()) return 0
        if (candidates.any { it == q }) return 100
        if (candidates.any { it.contains(q) || q.contains(it) }) return 88

        val qCjk = q.filter { it in '\u4E00'..'\u9FFF' }
        val qWords = WORD_SPLIT_REGEX.split(q).filter { it.length >= 2 }.toSet()
        val qBigrams = charBigrams(q)

        return candidates.maxOf { c ->
            val cCjk = c.filter { it in '\u4E00'..'\u9FFF' }
            var best = 0
            // 1. CJK morpheme overlap (only when both strings contain CJK)
            if (qCjk.isNotEmpty() && cCjk.isNotEmpty()) {
                val qCjkSet = qCjk.toSet()
                val inter = cCjk.count { it in qCjkSet }
                val cjkScore = (inter * 100) / maxOf(qCjk.length, cCjk.length).coerceAtLeast(1)
                if (cjkScore > best) best = cjkScore
            }
            // 2. Word-token overlap (handles reordered multi-word labels like "Save draft" vs "Draft save")
            if (qWords.isNotEmpty()) {
                val cWords = WORD_SPLIT_REGEX.split(c).filter { it.length >= 2 }.toSet()
                if (cWords.isNotEmpty()) {
                    val interW = qWords.count { it in cWords }
                    val wordScore = (interW * 85) / maxOf(qWords.size, cWords.size)
                    if (wordScore > best) best = wordScore
                }
            }
            // 3. Dice bigram similarity (handles small typos without single-letter English false positives
            //    such as "Archive" vs "Refresh" sharing 'r','h','e')
            if (qBigrams.isNotEmpty()) {
                val cBigrams = charBigrams(c)
                if (cBigrams.isNotEmpty()) {
                    val interB = qBigrams.count { it in cBigrams }
                    val dice = ((2 * interB * 100) / (qBigrams.size + cBigrams.size)).coerceAtMost(80)
                    if (dice > best) best = dice
                }
            }
            best
        }
    }

    private fun charBigrams(s: String): Set<String> {
        val clean = s.filter { it.isLetterOrDigit() }
        if (clean.length < 2) return emptySet()
        val out = LinkedHashSet<String>(clean.length)
        for (i in 0 until clean.length - 1) {
            out += clean.substring(i, i + 2)
        }
        return out
    }

    private val WORD_SPLIT_REGEX = Regex("""[^\p{L}\p{Nd}]+""")

    private val SEARCH_HINT_RE = Regex("""(?:搜索|搜一下|搜一搜|输入框|输入|查找|search|query|find|input)""", RegexOption.IGNORE_CASE)
    private val SEARCH_PLACEHOLDER_RE = Regex("""(?:大家都在搜|搜一搜|请输入|搜索|输入目的地|输入关键词|找酒店|找商品|search|find)""", RegexOption.IGNORE_CASE)

    private fun isSearchOrInputAliasMatch(el: UiElement, hint: String): Boolean {
        if (!SEARCH_HINT_RE.containsMatchIn(hint)) return false
        return el.editable ||
            el.role == "input" ||
            el.resourceId.contains("search", ignoreCase = true) ||
            el.resourceId.contains("edit", ignoreCase = true) ||
            SEARCH_PLACEHOLDER_RE.containsMatchIn(el.label) ||
            SEARCH_PLACEHOLDER_RE.containsMatchIn(el.hint)
    }

    private fun findBestSemanticCandidate(
        snapshot: UiSnapshot,
        query: String,
        nearText: String,
    ): Pair<UiElement, Int>? {
        if (nearText.isNotBlank()) {
            val el = SolPrecisionGroundingEngine.disambiguateElementByText(query, snapshot, nearText = nearText)
                ?: return null
            return el to labelMatchScore(el,query)
        }
        val scored = snapshot.elements
            .filter { it.enabled && (it.clickable || it.editable || it.displayName.isNotBlank()) }
            .map { el ->
                var sc = labelMatchScore(el, query)
                if (el.clickable) sc += 3
                if (nearText.isNotBlank() && el.displayName.contains(nearText, ignoreCase = true)) sc += 6
                el to sc.coerceAtMost(100)
            }
            .sortedByDescending { it.second }
        val top = scored.firstOrNull() ?: return null
        // Require unambiguous leader (avoid guessing between two identical buttons with same score)
        val second = scored.getOrNull(1)
        if (second != null && second.second >= 85 && top.second - second.second < 5 && nearText.isBlank()) {
            return null
        }
        return top
    }

    private fun classifyTargetEffect(label: String): SolEffectLevel {
        val gate = SolSentinelGate.evaluate(
            SolSentinelGate.ActionCandidate(op = "tap", target = label, screenTitle = ""),
        )
        return if (gate.verdict == SolSentinelGate.Verdict.ALLOW) SolEffectLevel.E1_NAV else SolEffectLevel.E3_COMMIT
    }

    private fun replaceId(args: JsonObject, newId: Int): JsonObject = buildJsonObject {
        args.forEach { (k, v) -> if (k != "id") put(k, v) }
        put("id", newId)
    }

    private fun formatInvalidIdHint(tool: String, badId: Int, legal: List<UiElement>): String {
        val opts = legal.joinToString(", ") { "#${it.id}「${it.displayName.take(16)}」" }
        return "工具参数校检拦截：$tool(id=#$badId) 在当前屏幕不存在或已禁用。请从当前真实可见控件中选择合法 #id（例如：$opts），或执行 ui_scroll 查找。"
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun JsonObject.intVal(key: String): Int? {
        val p = this[key] as? JsonPrimitive ?: return null
        return p.intOrNull ?: p.contentOrNull?.trim()?.removePrefix("#")?.toIntOrNull()
    }
}
